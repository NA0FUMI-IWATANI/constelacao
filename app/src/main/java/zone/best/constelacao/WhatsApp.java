package zone.best.constelacao;

import android.content.Context;
import android.content.SharedPreferences;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.text.SimpleDateFormat;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Consumer;
import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/** Conector WhatsApp da Constelação (fase 2, aprovada pelo Naofumi).
 *
 *  Motor nativo embutido (whatsmeow, MPL-2.0, compilado de
 *  whatsapp/main.go como libwhatsapp.so) falando JSON-lines com esta
 *  classe. Pareamento por QR estilo WhatsApp Web; sessão e histórico
 *  de texto só neste aparelho (filesDir/whatsapp), cifrados em repouso
 *  com chave do Android Keystore quando o motor para. Nada de nuvem
 *  nossa: o motor conecta direto nos servidores do WhatsApp como
 *  aparelho companheiro. Não é caminho oficial da Meta e automação
 *  pesada pode restringir o número — por isso: envio pelo chat sempre
 *  com aprovação do texto exato, bot nasce desligado e o modo
 *  automático é escolha explícita dele, com registro auditável. */
public class WhatsApp {
    /** Gera a resposta do bot com o modelo local (Engine). */
    public interface ReplyGenerator {
        String generate(String chatName, String transcript, String incoming) throws Exception;
    }
    /** Avisa o Engine para manter o serviço em primeiro plano. */
    public interface StateListener { void onState(boolean active, String label); }

    public static final String MODE_OFF = "off";           // só ferramentas no chat
    public static final String MODE_APPROVAL = "approval"; // bot prepara, ele aprova
    public static final String MODE_AUTO = "auto";         // bot responde sozinho

    private static final long BOT_COOLDOWN_MS = 20000;
    private static final long BOT_APPROVAL_TTL_MS = 10 * 60 * 1000;
    private static final int AUDIT_CAP = 50;

    private final Context ctx;
    private final Consumer<String> log;
    private final SharedPreferences prefs;
    private final File dir;
    private ReplyGenerator generator;
    private StateListener stateListener;

    private volatile boolean enabled;
    private volatile String status = "desconectado"; // desconectado|conectando|aguardando_qr|conectado|erro
    private volatile String statusDetail = "";
    private volatile String qrPngBase64 = "";
    private volatile String phoneMasked = "";
    private volatile String botMode = MODE_OFF;
    private final Map<String, String> chatModes = new ConcurrentHashMap<>(); // jid -> modo
    private final JSONArray audit = new JSONArray();       // registro do bot (persistido)
    private final JSONArray pendingBot = new JSONArray();  // respostas aguardando aprovação
    private final JSONArray chatsCache = new JSONArray();  // conversas recentes conhecidas
    private final Map<String, Long> lastBotReplyAt = new ConcurrentHashMap<>();
    private final ExecutorService botQueue = Executors.newSingleThreadExecutor();

    private Process proc;
    private BufferedWriter procIn;
    private final Map<Long, CompletableFuture<JSONObject>> waiting = new ConcurrentHashMap<>();
    private long nextId = 1;

    public WhatsApp(Context ctx, Consumer<String> log) {
        this.ctx = ctx.getApplicationContext();
        this.log = log;
        prefs = ctx.getSharedPreferences("constelacao", Context.MODE_PRIVATE);
        dir = new File(ctx.getFilesDir(), "whatsapp");
        enabled = prefs.getBoolean("whatsappEnabled", false);
        botMode = prefs.getString("whatsappBotMode", MODE_OFF);
        if (!MODE_APPROVAL.equals(botMode) && !MODE_AUTO.equals(botMode)) botMode = MODE_OFF;
        try {
            JSONObject modes = new JSONObject(prefs.getString("whatsappChatModes", "{}"));
            Iterator<String> keys = modes.keys();
            while (keys.hasNext()) {
                String k = keys.next();
                chatModes.put(k, modes.optString(k, MODE_OFF));
            }
            JSONArray savedAudit = new JSONArray(prefs.getString("whatsappAudit", "[]"));
            for (int i = 0; i < savedAudit.length(); i++) audit.put(savedAudit.get(i));
        } catch (Exception ignored) {}
        if (hasSession()) statusDetail = "sessão guardada neste aparelho";
    }

    public void setGenerator(ReplyGenerator g) { generator = g; }
    public void setStateListener(StateListener l) { stateListener = l; }
    public boolean isEnabled() { return enabled; }
    public boolean isConnected() { return "conectado".equals(status); }
    public boolean isActive() { return proc != null && proc.isAlive(); }
    public boolean hasSession() {
        return new File(dir, "session.db").isFile()
                || new File(dir, "session.db.enc").isFile();
    }

    private void notifyState() {
        if (stateListener != null)
            stateListener.onState(isActive(),
                    isConnected() ? "WhatsApp conectado — Constelação"
                            : "WhatsApp ligando — Constelação");
    }

    private synchronized void savePrefs() {
        try {
            JSONObject modes = new JSONObject();
            for (Map.Entry<String, String> e : chatModes.entrySet())
                modes.put(e.getKey(), e.getValue());
            prefs.edit()
                    .putBoolean("whatsappEnabled", enabled)
                    .putString("whatsappBotMode", botMode)
                    .putString("whatsappChatModes", modes.toString())
                    .putString("whatsappAudit", audit.toString())
                    .apply();
        } catch (Exception e) {
            log.accept("erro whatsapp: salvar preferências (" + e.getMessage() + ")");
        }
    }

    // ---------- Estado para a tela ----------
    public synchronized JSONObject stateJson() throws Exception {
        expirePendingBot();
        JSONObject o = new JSONObject();
        o.put("enabled", enabled);
        o.put("status", status);
        o.put("statusDetail", statusDetail);
        o.put("hasSession", hasSession());
        o.put("phoneMasked", phoneMasked);
        o.put("qrPng", "aguardando_qr".equals(status) ? qrPngBase64 : "");
        o.put("botMode", botMode);
        JSONObject modes = new JSONObject();
        for (Map.Entry<String, String> e : chatModes.entrySet())
            modes.put(e.getKey(), e.getValue());
        o.put("chatModes", modes);
        o.put("chats", new JSONArray(chatsCache.toString()));
        o.put("pendingBot", new JSONArray(pendingBot.toString()));
        o.put("audit", new JSONArray(audit.toString()));
        o.put("engineEmbedded", engineFile().isFile());
        return o;
    }

    public String diagSummary() {
        return "WhatsApp " + (enabled ? status : "desligado")
                + (phoneMasked.isEmpty() ? "" : " (" + phoneMasked + ")")
                + ", bot " + modeLabel(botMode);
    }

    static String modeLabel(String mode) {
        switch (mode) {
            case MODE_APPROVAL: return "com aprovação";
            case MODE_AUTO: return "automático";
            default: return "desligado";
        }
    }

    // ---------- Liga/desliga, conectar, apagar ----------
    public synchronized String setEnabled(boolean on) {
        enabled = on;
        savePrefs();
        log.accept("conector WhatsApp " + (on ? "ligado" : "desligado"));
        if (!on) disconnectInternal();
        return "ok";
    }

    /** Conectar (ou parear pelo QR na primeira vez). Assíncrono: o QR e
     *  o estado chegam pela leitura de estado da tela. */
    public String connect() {
        if (!enabled) return "Ligue o conector WhatsApp primeiro.";
        if (!engineFile().isFile())
            return "Motor WhatsApp não embutido neste APK. Instale o APK completo da Constelação.";
        new Thread(() -> {
            try {
                startProcess();
                setStatus(hasSession() ? "conectando" : "aguardando_qr",
                        hasSession() ? "reconectando com a sessão guardada…"
                                : "escaneie o QR com o WhatsApp do seu celular");
                JSONObject r = request("connect", new JSONObject(), 30000);
                if (!r.optBoolean("ok"))
                    setStatus("erro", r.optString("error", "falha ao conectar"));
            } catch (Exception e) {
                setStatus("erro", e.getMessage());
                log.accept("erro whatsapp conectar: " + e.getMessage());
            }
        }, "whatsapp-connect").start();
        return "ok";
    }

    public String disconnect() {
        disconnectInternal();
        return "ok";
    }

    private synchronized void disconnectInternal() {
        if (proc != null && proc.isAlive()) {
            try { request("shutdown", new JSONObject(), 5000); } catch (Exception ignored) {}
            try { proc.waitFor(3, TimeUnit.SECONDS); } catch (Exception ignored) {}
            if (proc.isAlive()) proc.destroy();
        }
        proc = null;
        procIn = null;
        encryptSessionFiles();
        qrPngBase64 = "";
        if (!"erro".equals(status))
            setStatus("desconectado", hasSession()
                    ? "sessão guardada neste aparelho (cifrada)" : "");
        notifyState();
    }

    /** Apaga a sessão neste aparelho (e desvincula, se estiver conectado). */
    public String logout() {
        new Thread(() -> {
            try {
                if (proc != null && proc.isAlive()) {
                    try { request("logout", new JSONObject(), 20000); }
                    catch (Exception ignored) {}
                }
            } finally {
                synchronized (WhatsApp.this) {
                    if (proc != null && proc.isAlive()) proc.destroy();
                    proc = null;
                    procIn = null;
                    String[] files = dir.list();
                    if (files != null)
                        for (String f : files) new File(dir, f).delete();
                    phoneMasked = "";
                    qrPngBase64 = "";
                    synchronized (chatsCache) { clearArray(chatsCache); }
                    setStatus("desconectado", "sessão apagada neste aparelho");
                    log.accept("whatsapp: sessão apagada neste aparelho");
                    notifyState();
                }
            }
        }, "whatsapp-logout").start();
        return "ok";
    }

    // ---------- Modo do bot (alternável, persistido) ----------
    public synchronized String setBotMode(String mode) {
        if (!MODE_OFF.equals(mode) && !MODE_APPROVAL.equals(mode) && !MODE_AUTO.equals(mode))
            return "Modo desconhecido: " + mode;
        botMode = mode;
        if (MODE_OFF.equals(mode)) clearPendingBot("bot desligado");
        savePrefs();
        log.accept("whatsapp: modo do bot = " + modeLabel(mode));
        return "ok";
    }

    public synchronized String setChatMode(String jid, String mode) {
        if (jid == null || jid.isEmpty()) return "Conversa não informada.";
        if ("padrao".equals(mode)) chatModes.remove(jid);
        else if (MODE_OFF.equals(mode) || MODE_APPROVAL.equals(mode) || MODE_AUTO.equals(mode))
            chatModes.put(jid, mode);
        else return "Modo desconhecido: " + mode;
        savePrefs();
        return "ok";
    }

    /** Parar o bot na hora: modo desligado + pendências descartadas. */
    public synchronized String stopBot() {
        botMode = MODE_OFF;
        clearPendingBot("bot parado por você");
        savePrefs();
        log.accept("whatsapp: bot parado na hora");
        return "ok";
    }

    private String effectiveMode(String jid, boolean isGroup) {
        String override = chatModes.get(jid);
        if (override != null) return override;
        // Grupo só entra com escolha explícita naquela conversa:
        // responder em grupo sem querer é o caminho mais rápido para
        // restrição do número e para constrangimento.
        if (isGroup) return MODE_OFF;
        return botMode;
    }

    // ---------- Ferramentas para o modelo (via Connectors) ----------
    public JSONArray listChats(int limit) throws Exception {
        ensureConnected();
        JSONObject r = request("list_chats", new JSONObject().put("limit", limit), 15000);
        if (!r.optBoolean("ok")) throw new Exception(r.optString("error"));
        JSONArray chats = r.optJSONArray("result");
        updateChatsCache(chats);
        return chats == null ? new JSONArray() : chats;
    }

    public JSONArray readChat(String jid, int limit) throws Exception {
        ensureConnected();
        JSONObject r = request("read_chat",
                new JSONObject().put("jid", jid).put("limit", limit), 15000);
        if (!r.optBoolean("ok")) throw new Exception(r.optString("error"));
        JSONArray msgs = r.optJSONArray("result");
        return msgs == null ? new JSONArray() : msgs;
    }

    public JSONObject sendMessage(String jid, String phone, String text) throws Exception {
        ensureConnected();
        JSONObject cmd = new JSONObject().put("text", text);
        if (jid != null && !jid.isEmpty()) cmd.put("jid", jid);
        if (phone != null && !phone.isEmpty()) cmd.put("phone", phone);
        JSONObject r = request("send", cmd, 45000);
        if (!r.optBoolean("ok")) throw new Exception(r.optString("error"));
        return r.optJSONObject("result");
    }

    public String chatNameFor(String jid) {
        synchronized (chatsCache) {
            for (int i = 0; i < chatsCache.length(); i++) {
                JSONObject c = chatsCache.optJSONObject(i);
                if (c != null && jid.equals(c.optString("jid")))
                    return c.optString("name", jid);
            }
        }
        return jid;
    }

    public void refreshChats() {
        if (!isConnected()) return;
        new Thread(() -> {
            try { listChats(30); } catch (Exception e) {
                log.accept("whatsapp: listar conversas (" + e.getMessage() + ")");
            }
        }, "whatsapp-chats").start();
    }

    private void ensureConnected() throws Exception {
        if (!enabled) throw new Exception("o conector WhatsApp está desligado "
                + "(menu lateral → Conectores → WhatsApp)");
        if (!isConnected()) throw new Exception("o WhatsApp não está conectado "
                + "neste aparelho (estado: " + status + "). Conecte em "
                + "Conectores → WhatsApp, escaneando o QR se pedir.");
    }

    // ---------- Bot: mensagem que chega ----------
    private void onIncomingMessage(JSONObject ev) {
        String jid = ev.optString("chatJid");
        String chatName = ev.optString("chatName", jid);
        String sender = ev.optString("senderName");
        String text = ev.optString("text");
        boolean fromMe = ev.optBoolean("fromMe");
        boolean isGroup = ev.optBoolean("isGroup");
        rememberChat(jid, chatName, isGroup, text);
        if (fromMe || text.trim().isEmpty()) return;
        // Mídia sem legenda vira placeholder no histórico; o bot não
        // enxerga foto/áudio e não deve responder no escuro.
        if (text.matches("^\\[(foto|vídeo|áudio|figurinha|localização|documento.*|contato.*|reação.*|enquete.*)\\]$"))
            return;
        String mode = effectiveMode(jid, isGroup);
        if (MODE_OFF.equals(mode)) return;
        long now = System.currentTimeMillis();
        Long last = lastBotReplyAt.get(jid);
        if (last != null && now - last < BOT_COOLDOWN_MS) {
            addAudit(chatName, jid, text, "", mode,
                    "não respondi (intervalo mínimo entre respostas nesta conversa)");
            return;
        }
        lastBotReplyAt.put(jid, now);
        botQueue.execute(() -> botReply(jid, chatName, sender, text, mode));
    }

    private void botReply(String jid, String chatName, String sender,
                          String incoming, String mode) {
        // O modo pode ter mudado enquanto esperava na fila: vale o atual.
        String current = effectiveMode(jid, jid.endsWith("@g.us"));
        if (MODE_OFF.equals(current)) {
            addAudit(chatName, jid, incoming, "", current, "não respondi (bot desligado)");
            return;
        }
        mode = current;
        if (generator == null) {
            addAudit(chatName, jid, incoming, "", mode, "não respondi (sem modelo)");
            return;
        }
        String reply;
        try {
            String transcript = transcriptFor(jid);
            reply = generator.generate(chatName, transcript, incoming);
        } catch (Exception e) {
            addAudit(chatName, jid, incoming, "", mode,
                    "não respondi (" + e.getMessage() + ")");
            log.accept("whatsapp bot: " + e.getMessage());
            return;
        }
        reply = reply == null ? "" : reply.trim();
        if (reply.isEmpty()) {
            addAudit(chatName, jid, incoming, "", mode, "não respondi (modelo devolveu vazio)");
            return;
        }
        if (reply.length() > 1500) reply = reply.substring(0, 1500).trim();
        if (MODE_AUTO.equals(mode)) {
            try {
                sendMessage(jid, "", reply);
                addAudit(chatName, jid, incoming, reply, mode, "enviada automaticamente");
                log.accept("whatsapp bot: resposta automática enviada para " + chatName);
            } catch (Exception e) {
                addAudit(chatName, jid, incoming, reply, mode, "erro ao enviar: " + e.getMessage());
            }
        } else { // MODE_APPROVAL
            synchronized (pendingBot) {
                try {
                    pendingBot.put(new JSONObject()
                            .put("id", UUID.randomUUID().toString())
                            .put("jid", jid).put("chatName", chatName)
                            .put("sender", sender)
                            .put("question", incoming)
                            .put("reply", reply)
                            .put("ts", System.currentTimeMillis()));
                } catch (Exception ignored) {}
            }
            addAudit(chatName, jid, incoming, reply, mode, "aguardando sua aprovação");
            log.accept("whatsapp bot: resposta preparada para " + chatName
                    + ", aguardando aprovação em Conectores → WhatsApp");
        }
    }

    private String transcriptFor(String jid) {
        try {
            JSONArray msgs = readChat(jid, 12);
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < msgs.length(); i++) {
                JSONObject m = msgs.optJSONObject(i);
                if (m == null) continue;
                sb.append(m.optBoolean("fromMe") ? "Você" : m.optString("sender"))
                        .append(": ").append(m.optString("text")).append('\n');
            }
            return sb.toString();
        } catch (Exception e) {
            return "";
        }
    }

    /** Aprovação/recusa da resposta preparada pelo bot. */
    public String decideBot(String id, boolean approved) {
        JSONObject found = null;
        synchronized (pendingBot) {
            for (int i = 0; i < pendingBot.length(); i++) {
                JSONObject p = pendingBot.optJSONObject(i);
                if (p != null && id.equals(p.optString("id"))) {
                    found = p;
                    pendingBot.remove(i);
                    break;
                }
            }
        }
        if (found == null) return "Essa resposta não está mais aguardando aprovação.";
        String chatName = found.optString("chatName");
        String jid = found.optString("jid");
        String question = found.optString("question");
        String reply = found.optString("reply");
        if (!approved) {
            addAudit(chatName, jid, question, reply, MODE_APPROVAL, "recusada por você");
            return "ok";
        }
        new Thread(() -> {
            try {
                sendMessage(jid, "", reply);
                addAudit(chatName, jid, question, reply, MODE_APPROVAL, "enviada após sua aprovação");
                log.accept("whatsapp bot: resposta aprovada e enviada para " + chatName);
            } catch (Exception e) {
                addAudit(chatName, jid, question, reply, MODE_APPROVAL,
                        "erro ao enviar: " + e.getMessage());
            }
        }, "whatsapp-bot-send").start();
        return "ok";
    }

    private void expirePendingBot() {
        long now = System.currentTimeMillis();
        synchronized (pendingBot) {
            for (int i = pendingBot.length() - 1; i >= 0; i--) {
                JSONObject p = pendingBot.optJSONObject(i);
                if (p != null && now - p.optLong("ts") > BOT_APPROVAL_TTL_MS) {
                    pendingBot.remove(i);
                    addAudit(p.optString("chatName"), p.optString("jid"),
                            p.optString("question"), p.optString("reply"),
                            MODE_APPROVAL, "expirou sem aprovação — não enviei");
                }
            }
        }
    }

    private void clearPendingBot(String why) {
        synchronized (pendingBot) {
            for (int i = 0; i < pendingBot.length(); i++) {
                JSONObject p = pendingBot.optJSONObject(i);
                if (p != null) addAudit(p.optString("chatName"), p.optString("jid"),
                        p.optString("question"), p.optString("reply"),
                        MODE_APPROVAL, "descartada (" + why + ")");
            }
            clearArray(pendingBot);
        }
    }

    private synchronized void addAudit(String chatName, String jid, String question,
                                       String reply, String mode, String outcome) {
        try {
            JSONObject entry = new JSONObject()
                    .put("ts", System.currentTimeMillis())
                    .put("chatName", chatName).put("jid", jid)
                    .put("question", truncate(question, 300))
                    .put("reply", truncate(reply, 600))
                    .put("mode", modeLabel(mode))
                    .put("outcome", outcome);
            JSONArray next = new JSONArray();
            next.put(entry);
            for (int i = 0; i < audit.length() && next.length() < AUDIT_CAP; i++)
                next.put(audit.get(i));
            clearArray(audit);
            for (int i = 0; i < next.length(); i++) audit.put(next.get(i));
            savePrefs();
        } catch (Exception ignored) {}
    }

    private static String truncate(String s, int n) {
        if (s == null) return "";
        return s.length() <= n ? s : s.substring(0, n) + "…";
    }

    private static void clearArray(JSONArray a) {
        while (a.length() > 0) a.remove(0);
    }

    // ---------- Processo do motor ----------
    private File engineFile() {
        return new File(ctx.getApplicationInfo().nativeLibraryDir, "libwhatsapp.so");
    }

    private synchronized void startProcess() throws Exception {
        if (proc != null && proc.isAlive()) return;
        if (!dir.exists()) dir.mkdirs();
        decryptSessionFiles();
        ProcessBuilder pb = new ProcessBuilder(
                engineFile().getAbsolutePath(), "-dir", dir.getAbsolutePath());
        pb.directory(dir);
        pb.redirectErrorStream(true);
        proc = pb.start();
        procIn = new BufferedWriter(new OutputStreamWriter(
                proc.getOutputStream(), StandardCharsets.UTF_8));
        Process p = proc;
        new Thread(() -> readLoop(p), "whatsapp-reader").start();
        notifyState();
    }

    private void readLoop(Process p) {
        try (BufferedReader r = new BufferedReader(new InputStreamReader(
                p.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = r.readLine()) != null) {
                line = line.trim();
                if (!line.startsWith("{")) {
                    if (!line.isEmpty()) log.accept("whatsapp motor: " + truncate(line, 200));
                    continue;
                }
                JSONObject msg;
                try { msg = new JSONObject(line); } catch (Exception e) { continue; }
                if (msg.has("event")) onEngineEvent(msg);
                else {
                    CompletableFuture<JSONObject> f = waiting.remove(msg.optLong("id"));
                    if (f != null) f.complete(msg);
                }
            }
        } catch (Exception ignored) {}
        synchronized (this) {
            if (proc == p) {
                proc = null;
                procIn = null;
                for (CompletableFuture<JSONObject> f : waiting.values())
                    f.completeExceptionally(new Exception("motor WhatsApp parou"));
                waiting.clear();
                encryptSessionFiles();
                if (!"desconectado".equals(status) && !"erro".equals(status))
                    setStatus("desconectado", "motor parado; sessão guardada (cifrada)");
                notifyState();
            }
        }
    }

    private JSONObject request(String cmd, JSONObject extra, int timeoutMs) throws Exception {
        BufferedWriter in;
        long id;
        synchronized (this) {
            if (proc == null || !proc.isAlive() || procIn == null)
                throw new Exception("motor WhatsApp não está rodando");
            in = procIn;
            id = nextId++;
        }
        JSONObject req = new JSONObject(extra.toString());
        req.put("id", id).put("cmd", cmd);
        CompletableFuture<JSONObject> f = new CompletableFuture<>();
        waiting.put(id, f);
        synchronized (in) {
            in.write(req.toString());
            in.newLine();
            in.flush();
        }
        try {
            return f.get(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            waiting.remove(id);
            throw new Exception("motor WhatsApp não respondeu em " + (timeoutMs / 1000) + "s");
        }
    }

    private void onEngineEvent(JSONObject ev) {
        switch (ev.optString("event")) {
            case "ready":
                break;
            case "qr":
                qrPngBase64 = ev.optString("png");
                setStatus("aguardando_qr",
                        "escaneie o QR com o WhatsApp do seu celular "
                                + "(Configurações → Aparelhos conectados → Conectar aparelho)");
                break;
            case "paired":
                qrPngBase64 = "";
                setPhone(ev.optString("phone"));
                setStatus("conectando", "pareado; conectando…");
                break;
            case "connected":
                qrPngBase64 = "";
                setPhone(ev.optString("phone"));
                setStatus("conectado", "conectado como aparelho companheiro");
                log.accept("whatsapp: conectado" + (phoneMasked.isEmpty() ? "" : " (" + phoneMasked + ")"));
                refreshChats();
                notifyState();
                break;
            case "disconnected":
                if ("conectado".equals(status))
                    setStatus("conectando", "conexão caiu; o motor tenta reconectar sozinho");
                break;
            case "logged_out":
                qrPngBase64 = "";
                phoneMasked = "";
                setStatus("desconectado", ev.optString("reason"));
                log.accept("whatsapp: " + ev.optString("reason"));
                break;
            case "qr_timeout":
                qrPngBase64 = "";
                setStatus("erro", ev.optString("error"));
                break;
            case "history":
                refreshChats();
                break;
            case "message":
                onIncomingMessage(ev);
                break;
            case "error":
            case "fatal":
                setStatus("erro", ev.optString("error"));
                log.accept("erro whatsapp: " + ev.optString("error"));
                break;
        }
    }

    private void setStatus(String s, String detail) {
        status = s;
        statusDetail = detail == null ? "" : detail;
    }

    private void setPhone(String phone) {
        if (phone == null || phone.isEmpty()) return;
        // Mascara o miolo: +55 11 9****-**34
        if (phone.length() >= 8)
            phoneMasked = "+" + phone.substring(0, phone.length() - 6)
                    + "****" + phone.substring(phone.length() - 2);
        else phoneMasked = "+" + phone;
    }

    private void rememberChat(String jid, String name, boolean isGroup, String lastText) {
        synchronized (chatsCache) {
            JSONArray next = new JSONArray();
            try {
                next.put(new JSONObject().put("jid", jid).put("name", name)
                        .put("isGroup", isGroup).put("lastText", truncate(lastText, 80))
                        .put("lastTs", System.currentTimeMillis() / 1000));
                for (int i = 0; i < chatsCache.length() && next.length() < 30; i++) {
                    JSONObject c = chatsCache.optJSONObject(i);
                    if (c != null && !jid.equals(c.optString("jid"))) next.put(c);
                }
                clearArray(chatsCache);
                for (int i = 0; i < next.length(); i++) chatsCache.put(next.get(i));
            } catch (Exception ignored) {}
        }
    }

    private void updateChatsCache(JSONArray chats) {
        if (chats == null) return;
        synchronized (chatsCache) {
            clearArray(chatsCache);
            for (int i = 0; i < chats.length() && i < 30; i++) {
                JSONObject c = chats.optJSONObject(i);
                if (c != null) chatsCache.put(c);
            }
        }
    }

    // ---------- Sessão cifrada em repouso (Keystore) ----------
    private SecretKey keystoreKey() throws Exception {
        KeyStore ks = KeyStore.getInstance("AndroidKeyStore");
        ks.load(null);
        String alias = "constelacao_whatsapp";
        if (ks.containsAlias(alias)) return (SecretKey) ks.getKey(alias, null);
        KeyGenerator gen = KeyGenerator.getInstance(
                KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
        gen.init(new KeyGenParameterSpec.Builder(alias,
                KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .build());
        return gen.generateKey();
    }

    private void encryptSessionFiles() {
        for (String name : new String[]{"session.db", "chats.db"}) {
            File plain = new File(dir, name);
            if (!plain.isFile()) continue;
            try {
                Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
                cipher.init(Cipher.ENCRYPT_MODE, keystoreKey());
                byte[] iv = cipher.getIV();
                byte[] data = readAll(plain);
                byte[] encrypted = cipher.doFinal(data);
                File enc = new File(dir, name + ".enc");
                try (FileOutputStream out = new FileOutputStream(enc)) {
                    out.write(iv.length);
                    out.write(iv);
                    out.write(encrypted);
                }
                plain.delete();
                new File(dir, name + "-journal").delete();
            } catch (Exception e) {
                // Sem cifrar é melhor que perder a sessão: fica na pasta
                // privada do app e o erro vai para o log/Diagnóstico.
                log.accept("erro whatsapp: cifrar sessão (" + e.getMessage()
                        + "); sessão ficou na pasta privada do app");
            }
        }
    }

    private void decryptSessionFiles() {
        for (String name : new String[]{"session.db", "chats.db"}) {
            File enc = new File(dir, name + ".enc");
            File plain = new File(dir, name);
            if (!enc.isFile() || plain.isFile()) continue;
            try {
                byte[] all = readAll(enc);
                int ivLen = all[0] & 0xff;
                byte[] iv = Arrays.copyOfRange(all, 1, 1 + ivLen);
                byte[] data = Arrays.copyOfRange(all, 1 + ivLen, all.length);
                Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
                cipher.init(Cipher.DECRYPT_MODE, keystoreKey(),
                        new GCMParameterSpec(128, iv));
                try (FileOutputStream out = new FileOutputStream(plain)) {
                    out.write(cipher.doFinal(data));
                }
                enc.delete();
            } catch (Exception e) {
                log.accept("erro whatsapp: decifrar sessão (" + e.getMessage()
                        + "); pode ser preciso parear de novo pelo QR");
            }
        }
    }

    private static byte[] readAll(File f) throws IOException {
        try (FileInputStream in = new FileInputStream(f);
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            return out.toByteArray();
        }
    }

    static String formatTs(long tsMs) {
        return new SimpleDateFormat("dd/MM HH:mm", Locale.forLanguageTag("pt-BR"))
                .format(new Date(tsMs));
    }
}
