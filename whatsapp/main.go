// Motor WhatsApp da Constelação: sidecar nativo (whatsmeow, MPL-2.0)
// embutido no APK como libwhatsapp.so, no mesmo espírito dos motores
// llama.cpp/sd.cpp. Fala JSON-lines com o app Java por stdin/stdout:
// comandos {id,cmd,...} -> respostas {id,ok,result|error} e eventos
// espontâneos {event,...} (qr, connected, message, ...).
//
// Sessão e histórico vivem só na pasta que o app passa em -dir
// (filesDir/whatsapp do aparelho). Nada de servidor nosso no meio:
// o sidecar conecta direto nos servidores do WhatsApp como aparelho
// companheiro (multi-device), igual ao WhatsApp Web. Não é caminho
// oficial da Meta — quem decide ligar é o usuário, no app.
package main

import (
	"bufio"
	"context"
	"database/sql"
	"encoding/base64"
	"encoding/json"
	"flag"
	"fmt"
	"os"
	"path/filepath"
	"sort"
	"strings"
	"sync"
	"time"

	_ "github.com/mattn/go-sqlite3"
	qrcode "github.com/skip2/go-qrcode"
	"go.mau.fi/whatsmeow"
	"go.mau.fi/whatsmeow/proto/waE2E"
	"go.mau.fi/whatsmeow/store"
	"go.mau.fi/whatsmeow/store/sqlstore"
	"go.mau.fi/whatsmeow/types"
	"go.mau.fi/whatsmeow/types/events"
	waLog "go.mau.fi/whatsmeow/util/log"
)

var (
	outMu sync.Mutex
	enc   = json.NewEncoder(os.Stdout)
)

func emit(v map[string]any) {
	outMu.Lock()
	defer outMu.Unlock()
	_ = enc.Encode(v)
}

func event(name string, extra map[string]any) {
	m := map[string]any{"event": name}
	for k, v := range extra {
		m[k] = v
	}
	emit(m)
}

type Bot struct {
	dir    string
	client *whatsmeow.Client
	db     *sql.DB // histórico local (conversas/mensagens de texto)
	mu     sync.Mutex
}

func main() {
	dir := flag.String("dir", ".", "pasta da sessão/histórico")
	flag.Parse()
	if err := os.MkdirAll(*dir, 0o700); err != nil {
		event("fatal", map[string]any{"error": "não consegui criar a pasta da sessão: " + err.Error()})
		os.Exit(1)
	}
	b := &Bot{dir: *dir}
	if err := b.openHistory(); err != nil {
		event("fatal", map[string]any{"error": "histórico local: " + err.Error()})
		os.Exit(1)
	}
	event("ready", map[string]any{"hasSession": b.hasSessionFile()})

	sc := bufio.NewScanner(os.Stdin)
	sc.Buffer(make([]byte, 64*1024), 4*1024*1024)
	for sc.Scan() {
		line := strings.TrimSpace(sc.Text())
		if line == "" {
			continue
		}
		var cmd map[string]any
		if err := json.Unmarshal([]byte(line), &cmd); err != nil {
			continue
		}
		id, _ := cmd["id"].(float64)
		name, _ := cmd["cmd"].(string)
		// Síncrono de propósito: comandos são pedido/resposta do app e
		// a ordem importa (ex.: shutdown não pode passar na frente).
		// Eventos do WhatsApp chegam por outras goroutines.
		b.handle(int64(id), name, cmd)
	}
	// stdin fechou: app morreu ou mandou parar.
	b.disconnect()
}

func (b *Bot) reply(id int64, result any, err error) {
	if err != nil {
		emit(map[string]any{"id": id, "ok": false, "error": err.Error()})
	} else {
		emit(map[string]any{"id": id, "ok": true, "result": result})
	}
}

func (b *Bot) handle(id int64, name string, cmd map[string]any) {
	switch name {
	case "connect":
		b.reply(id, nil, b.connect())
	case "disconnect":
		b.disconnect()
		b.reply(id, map[string]any{"state": b.state()}, nil)
	case "logout":
		b.reply(id, nil, b.logout())
	case "status":
		b.reply(id, b.status(), nil)
	case "list_chats":
		limit := intOf(cmd, "limit", 30)
		chats, err := b.listChats(limit)
		b.reply(id, chats, err)
	case "read_chat":
		jid, _ := cmd["jid"].(string)
		limit := intOf(cmd, "limit", 30)
		msgs, err := b.readChat(jid, limit)
		b.reply(id, msgs, err)
	case "send":
		jid, _ := cmd["jid"].(string)
		phone, _ := cmd["phone"].(string)
		text, _ := cmd["text"].(string)
		res, err := b.send(jid, phone, text)
		b.reply(id, res, err)
	case "shutdown":
		b.reply(id, nil, nil)
		b.disconnect()
		os.Exit(0)
	default:
		b.reply(id, nil, fmt.Errorf("comando desconhecido: %s", name))
	}
}

func intOf(cmd map[string]any, key string, def int) int {
	if v, ok := cmd[key].(float64); ok && v > 0 {
		return int(v)
	}
	return def
}

func (b *Bot) sessionPath() string { return filepath.Join(b.dir, "session.db") }
func (b *Bot) hasSessionFile() bool {
	st, err := os.Stat(b.sessionPath())
	return err == nil && st.Size() > 0
}

func (b *Bot) state() string {
	b.mu.Lock()
	defer b.mu.Unlock()
	if b.client == nil {
		return "desconectado"
	}
	if b.client.IsLoggedIn() && b.client.IsConnected() {
		return "conectado"
	}
	if b.client.Store.ID == nil {
		return "aguardando_qr"
	}
	return "conectando"
}

func (b *Bot) status() map[string]any {
	st := map[string]any{"state": b.state(), "hasSession": b.hasSessionFile()}
	b.mu.Lock()
	if b.client != nil && b.client.Store.ID != nil {
		st["jid"] = b.client.Store.ID.ToNonAD().String()
		st["phone"] = b.client.Store.ID.User
	}
	b.mu.Unlock()
	return st
}

func (b *Bot) connect() error {
	b.mu.Lock()
	if b.client != nil && b.client.IsConnected() {
		b.mu.Unlock()
		return nil
	}
	b.mu.Unlock()

	ctx := context.Background()
	// Nome que aparece em "Aparelhos conectados" no celular dele.
	store.SetOSInfo("Constelação", [3]uint32{0, 7, 0})
	dsn := "file:" + b.sessionPath() + "?_foreign_keys=on&_journal_mode=DELETE&_busy_timeout=5000"
	container, err := sqlstore.New(ctx, "sqlite3", dsn, waLog.Noop)
	if err != nil {
		return fmt.Errorf("sessão local: %w", err)
	}
	device, err := container.GetFirstDevice(ctx)
	if err != nil {
		return fmt.Errorf("sessão local: %w", err)
	}
	client := whatsmeow.NewClient(device, waLog.Noop)
	client.AddEventHandler(b.onEvent)

	b.mu.Lock()
	b.client = client
	b.mu.Unlock()

	if client.Store.ID == nil {
		qrChan, err := client.GetQRChannel(ctx)
		if err != nil {
			return fmt.Errorf("pareamento: %w", err)
		}
		go func() {
			for item := range qrChan {
				switch item.Event {
				case "code":
					png, err := qrcode.Encode(item.Code, qrcode.Medium, 512)
					if err != nil {
						event("error", map[string]any{"error": "gerar QR: " + err.Error()})
						continue
					}
					event("qr", map[string]any{
						"png":        base64.StdEncoding.EncodeToString(png),
						"timeoutSec": int(item.Timeout.Seconds()),
					})
				case "success":
					event("paired", map[string]any{})
				case "timeout":
					event("qr_timeout", map[string]any{
						"error": "o QR expirou sem ser escaneado; toque em Conectar de novo"})
				case "error":
					msg := "erro no pareamento"
					if item.Error != nil {
						msg = item.Error.Error()
					}
					event("error", map[string]any{"error": msg})
				}
			}
		}()
	}
	if err := client.Connect(); err != nil {
		return fmt.Errorf("conectar no WhatsApp: %w", err)
	}
	return nil
}

func (b *Bot) disconnect() {
	b.mu.Lock()
	c := b.client
	b.client = nil
	b.mu.Unlock()
	if c != nil {
		c.Disconnect()
	}
}

func (b *Bot) logout() error {
	b.mu.Lock()
	c := b.client
	b.mu.Unlock()
	if c != nil && c.IsLoggedIn() {
		ctx, cancel := context.WithTimeout(context.Background(), 15*time.Second)
		defer cancel()
		// Desvincula do celular dele; se falhar, ainda apagamos local.
		_ = c.Logout(ctx)
	}
	b.disconnect()
	// Apaga sessão e histórico locais (o app também apaga a cópia cifrada).
	for _, f := range []string{"session.db", "session.db-journal", "chats.db", "chats.db-journal"} {
		_ = os.Remove(filepath.Join(b.dir, f))
	}
	if b.db != nil {
		_, _ = b.db.Exec("DELETE FROM messages")
		_, _ = b.db.Exec("DELETE FROM chats")
	}
	event("logged_out", map[string]any{"reason": "sessão apagada neste aparelho"})
	return nil
}

// ---------- Eventos do WhatsApp ----------

func (b *Bot) onEvent(evt any) {
	switch v := evt.(type) {
	case *events.Connected:
		st := b.status()
		event("connected", st)
	case *events.Disconnected:
		event("disconnected", map[string]any{})
	case *events.LoggedOut:
		event("logged_out", map[string]any{
			"reason": "desvinculado pelo celular ou sessão encerrada; conecte de novo pelo QR"})
	case *events.PairSuccess:
		event("paired", map[string]any{"jid": v.ID.ToNonAD().String(), "phone": v.ID.User})
	case *events.HistorySync:
		n := b.ingestHistory(v)
		event("history", map[string]any{"chats": n})
	case *events.Message:
		b.ingestMessage(v, true)
	case *events.TemporaryBan:
		event("error", map[string]any{"error": "WhatsApp aplicou restrição temporária neste número: " + v.String()})
	case *events.StreamReplaced:
		event("error", map[string]any{"error": "outra sessão com as mesmas chaves conectou; esta foi substituída"})
	case *events.ClientOutdated:
		event("error", map[string]any{"error": "o WhatsApp recusou esta versão do cliente (desatualizada); atualize o app"})
	}
}

func extractText(m *waE2E.Message) string {
	if m == nil {
		return ""
	}
	// Desembrulha containers comuns.
	for i := 0; i < 4; i++ {
		switch {
		case m.GetEphemeralMessage().GetMessage() != nil:
			m = m.GetEphemeralMessage().GetMessage()
		case m.GetViewOnceMessage().GetMessage() != nil:
			m = m.GetViewOnceMessage().GetMessage()
		case m.GetViewOnceMessageV2().GetMessage() != nil:
			m = m.GetViewOnceMessageV2().GetMessage()
		case m.GetDeviceSentMessage().GetMessage() != nil:
			m = m.GetDeviceSentMessage().GetMessage()
		case m.GetDocumentWithCaptionMessage().GetMessage() != nil:
			m = m.GetDocumentWithCaptionMessage().GetMessage()
		default:
			i = 4
		}
	}
	switch {
	case m.GetConversation() != "":
		return m.GetConversation()
	case m.GetExtendedTextMessage().GetText() != "":
		return m.GetExtendedTextMessage().GetText()
	case m.GetImageMessage() != nil:
		return captionOr(m.GetImageMessage().GetCaption(), "[foto]")
	case m.GetVideoMessage() != nil:
		return captionOr(m.GetVideoMessage().GetCaption(), "[vídeo]")
	case m.GetAudioMessage() != nil:
		return "[áudio]"
	case m.GetDocumentMessage() != nil:
		name := m.GetDocumentMessage().GetFileName()
		if name == "" {
			name = "documento"
		}
		return captionOr(m.GetDocumentMessage().GetCaption(), "[documento: "+name+"]")
	case m.GetStickerMessage() != nil:
		return "[figurinha]"
	case m.GetLocationMessage() != nil:
		return "[localização]"
	case m.GetContactMessage() != nil:
		return "[contato: " + m.GetContactMessage().GetDisplayName() + "]"
	case m.GetReactionMessage() != nil:
		return "[reação " + m.GetReactionMessage().GetText() + "]"
	case m.GetPollCreationMessage() != nil:
		return "[enquete: " + m.GetPollCreationMessage().GetName() + "]"
	}
	return ""
}

func captionOr(caption, placeholder string) string {
	if strings.TrimSpace(caption) != "" {
		return placeholder + " " + caption
	}
	return placeholder
}

func (b *Bot) chatName(jid types.JID, pushName string) string {
	if jid.Server == types.GroupServer {
		if name := b.storedChatName(jid.String()); name != "" {
			return name
		}
		b.mu.Lock()
		c := b.client
		b.mu.Unlock()
		if c != nil && c.IsConnected() {
			ctx, cancel := context.WithTimeout(context.Background(), 8*time.Second)
			defer cancel()
			if info, err := c.GetGroupInfo(ctx, jid); err == nil && info.Name != "" {
				return info.Name
			}
		}
		return "Grupo " + jid.User
	}
	b.mu.Lock()
	c := b.client
	b.mu.Unlock()
	if c != nil {
		ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
		defer cancel()
		if info, err := c.Store.Contacts.GetContact(ctx, jid.ToNonAD()); err == nil {
			if info.FullName != "" {
				return info.FullName
			}
			if info.PushName != "" {
				return info.PushName
			}
		}
	}
	if pushName != "" {
		return pushName
	}
	if name := b.storedChatName(jid.String()); name != "" {
		return name
	}
	if jid.Server == types.HiddenUserServer {
		return "Contato (número oculto)"
	}
	return "+" + jid.User
}

func (b *Bot) ingestMessage(v *events.Message, live bool) {
	info := v.Info
	chat := info.Chat.ToNonAD()
	// Status, canais e listas de transmissão ficam fora: bot e
	// ferramentas são para conversas de verdade.
	if chat.Server == types.BroadcastServer || chat.Server == types.NewsletterServer {
		return
	}
	text := extractText(v.Message)
	if text == "" {
		return
	}
	name := b.chatName(chat, info.PushName)
	sender := info.PushName
	if info.IsFromMe {
		sender = "Você"
	} else if sender == "" {
		sender = b.chatName(info.Sender.ToNonAD(), "")
	}
	ts := info.Timestamp.Unix()
	b.storeMessage(chat.String(), name, info.IsGroup, info.ID, sender, text, ts, info.IsFromMe)
	if live {
		event("message", map[string]any{
			"chatJid": chat.String(), "chatName": name,
			"senderName": sender, "text": text, "ts": ts,
			"fromMe": info.IsFromMe, "isGroup": info.IsGroup,
		})
	}
}

func (b *Bot) ingestHistory(v *events.HistorySync) int {
	if v.Data == nil {
		return 0
	}
	count := 0
	for _, conv := range v.Data.GetConversations() {
		jidStr := conv.GetID()
		jid, err := types.ParseJID(jidStr)
		if err != nil || jid.Server == types.BroadcastServer || jid.Server == types.NewsletterServer {
			continue
		}
		name := conv.GetName()
		isGroup := jid.Server == types.GroupServer
		if name == "" {
			name = b.chatName(jid.ToNonAD(), "")
		}
		msgs := conv.GetMessages()
		// Só as últimas 50 por conversa: histórico é contexto, não backup.
		if len(msgs) > 50 {
			msgs = msgs[len(msgs)-50:]
		}
		for _, hm := range msgs {
			wm := hm.GetMessage()
			if wm == nil || wm.GetKey() == nil {
				continue
			}
			text := extractText(wm.GetMessage())
			if text == "" {
				continue
			}
			fromMe := wm.GetKey().GetFromMe()
			sender := wm.GetPushName()
			if fromMe {
				sender = "Você"
			} else if sender == "" {
				sender = name
			}
			b.storeMessage(jid.ToNonAD().String(), name, isGroup,
				wm.GetKey().GetID(), sender, text,
				int64(wm.GetMessageTimestamp()), fromMe)
		}
		// Conversa sem mensagem de texto ainda entra na lista.
		b.touchChat(jid.ToNonAD().String(), name, isGroup,
			int64(conv.GetConversationTimestamp()), int(conv.GetUnreadCount()))
		count++
	}
	return count
}

// ---------- Histórico local (SQLite próprio, texto apenas) ----------

func (b *Bot) openHistory() error {
	dsn := "file:" + filepath.Join(b.dir, "chats.db") +
		"?_journal_mode=DELETE&_busy_timeout=5000"
	db, err := sql.Open("sqlite3", dsn)
	if err != nil {
		return err
	}
	db.SetMaxOpenConns(1)
	_, err = db.Exec(`
CREATE TABLE IF NOT EXISTS chats(
  jid TEXT PRIMARY KEY, name TEXT, is_group INTEGER,
  last_ts INTEGER, last_text TEXT, unread INTEGER DEFAULT 0);
CREATE TABLE IF NOT EXISTS messages(
  chat_jid TEXT, msg_id TEXT, sender TEXT, text TEXT,
  ts INTEGER, from_me INTEGER,
  PRIMARY KEY(chat_jid, msg_id));
CREATE INDEX IF NOT EXISTS idx_messages_chat_ts ON messages(chat_jid, ts);`)
	if err != nil {
		return err
	}
	b.db = db
	return nil
}

func (b *Bot) touchChat(jid, name string, isGroup bool, ts int64, unread int) {
	_, _ = b.db.Exec(`INSERT INTO chats(jid,name,is_group,last_ts,last_text,unread)
VALUES(?,?,?,?,COALESCE((SELECT last_text FROM chats WHERE jid=?),''),?)
ON CONFLICT(jid) DO UPDATE SET
  name=CASE WHEN excluded.name<>'' THEN excluded.name ELSE chats.name END,
  is_group=excluded.is_group,
  last_ts=MAX(chats.last_ts, excluded.last_ts),
  unread=excluded.unread`,
		jid, name, boolInt(isGroup), ts, jid, unread)
}

func (b *Bot) storeMessage(chatJid, chatName string, isGroup bool, msgID, sender, text string, ts int64, fromMe bool) {
	if msgID == "" {
		msgID = fmt.Sprintf("local-%d-%s", ts, sender)
	}
	_, _ = b.db.Exec(`INSERT OR IGNORE INTO messages(chat_jid,msg_id,sender,text,ts,from_me)
VALUES(?,?,?,?,?,?)`, chatJid, msgID, sender, text, ts, boolInt(fromMe))
	_, _ = b.db.Exec(`INSERT INTO chats(jid,name,is_group,last_ts,last_text,unread)
VALUES(?,?,?,?,?,0)
ON CONFLICT(jid) DO UPDATE SET
  name=CASE WHEN excluded.name<>'' THEN excluded.name ELSE chats.name END,
  is_group=excluded.is_group,
  last_text=CASE WHEN excluded.last_ts>=chats.last_ts THEN excluded.last_text ELSE chats.last_text END,
  last_ts=MAX(chats.last_ts, excluded.last_ts)`,
		chatJid, chatName, boolInt(isGroup), ts, truncate(text, 120))
	// Teto por conversa para o histórico não virar backup infinito.
	_, _ = b.db.Exec(`DELETE FROM messages WHERE chat_jid=? AND msg_id NOT IN
(SELECT msg_id FROM messages WHERE chat_jid=? ORDER BY ts DESC LIMIT 200)`, chatJid, chatJid)
}

func (b *Bot) storedChatName(jid string) string {
	var name string
	_ = b.db.QueryRow("SELECT name FROM chats WHERE jid=?", jid).Scan(&name)
	return name
}

func boolInt(v bool) int {
	if v {
		return 1
	}
	return 0
}

func truncate(s string, n int) string {
	r := []rune(s)
	if len(r) <= n {
		return s
	}
	return string(r[:n]) + "…"
}

func (b *Bot) listChats(limit int) ([]map[string]any, error) {
	if limit <= 0 || limit > 100 {
		limit = 30
	}
	rows, err := b.db.Query(`SELECT jid,name,is_group,last_ts,last_text,unread
FROM chats ORDER BY last_ts DESC LIMIT ?`, limit)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	chats := []map[string]any{}
	for rows.Next() {
		var jid, name, lastText string
		var isGroup, unread int
		var lastTs int64
		if err := rows.Scan(&jid, &name, &isGroup, &lastTs, &lastText, &unread); err != nil {
			continue
		}
		chats = append(chats, map[string]any{
			"jid": jid, "name": name, "isGroup": isGroup == 1,
			"lastTs": lastTs, "lastText": lastText, "unread": unread,
		})
	}
	return chats, nil
}

func (b *Bot) readChat(jid string, limit int) ([]map[string]any, error) {
	if jid == "" {
		return nil, fmt.Errorf("conversa não informada")
	}
	if limit <= 0 || limit > 100 {
		limit = 30
	}
	rows, err := b.db.Query(`SELECT sender,text,ts,from_me FROM messages
WHERE chat_jid=? ORDER BY ts DESC LIMIT ?`, jid, limit)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	msgs := []map[string]any{}
	for rows.Next() {
		var sender, text string
		var ts int64
		var fromMe int
		if err := rows.Scan(&sender, &text, &ts, &fromMe); err != nil {
			continue
		}
		msgs = append(msgs, map[string]any{
			"sender": sender, "text": text, "ts": ts, "fromMe": fromMe == 1,
		})
	}
	sort.Slice(msgs, func(i, j int) bool {
		return msgs[i]["ts"].(int64) < msgs[j]["ts"].(int64)
	})
	return msgs, nil
}

// ---------- Enviar (só chamado após aprovação no app) ----------

func (b *Bot) send(jidStr, phone, text string) (map[string]any, error) {
	text = strings.TrimSpace(text)
	if text == "" {
		return nil, fmt.Errorf("mensagem vazia")
	}
	if len([]rune(text)) > 4000 {
		return nil, fmt.Errorf("mensagem longa demais (máx. 4000 caracteres)")
	}
	b.mu.Lock()
	c := b.client
	b.mu.Unlock()
	if c == nil || !c.IsLoggedIn() || !c.IsConnected() {
		return nil, fmt.Errorf("WhatsApp não está conectado neste aparelho")
	}
	var jid types.JID
	var err error
	if jidStr != "" {
		jid, err = types.ParseJID(jidStr)
		if err != nil {
			return nil, fmt.Errorf("conversa inválida: %s", jidStr)
		}
		jid = jid.ToNonAD()
	} else {
		digits := onlyDigits(phone)
		if len(digits) < 10 || len(digits) > 15 {
			return nil, fmt.Errorf("número inválido: informe com DDI e DDD, só dígitos")
		}
		ctx, cancel := context.WithTimeout(context.Background(), 15*time.Second)
		defer cancel()
		resp, err := c.IsOnWhatsApp(ctx, []string{"+" + digits})
		if err != nil {
			return nil, fmt.Errorf("conferir número no WhatsApp: %w", err)
		}
		if len(resp) == 0 || !resp[0].IsIn {
			return nil, fmt.Errorf("o número +%s não tem WhatsApp", digits)
		}
		jid = resp[0].JID.ToNonAD()
	}
	if jid.Server == types.BroadcastServer || jid.Server == types.NewsletterServer {
		return nil, fmt.Errorf("não envio para status, canal ou lista de transmissão")
	}
	ctx, cancel := context.WithTimeout(context.Background(), 30*time.Second)
	defer cancel()
	resp, err := c.SendMessage(ctx, jid, &waE2E.Message{Conversation: &text})
	if err != nil {
		return nil, fmt.Errorf("enviar pelo WhatsApp: %w", err)
	}
	name := b.chatName(jid, "")
	b.storeMessage(jid.String(), name, jid.Server == types.GroupServer,
		resp.ID, "Você", text, time.Now().Unix(), true)
	return map[string]any{"jid": jid.String(), "name": name, "messageId": resp.ID}, nil
}

func onlyDigits(s string) string {
	var b strings.Builder
	for _, r := range s {
		if r >= '0' && r <= '9' {
			b.WriteRune(r)
		}
	}
	return b.String()
}
