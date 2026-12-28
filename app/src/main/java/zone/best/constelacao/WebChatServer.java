package zone.best.constelacao;

import android.content.Context;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.*;
import java.util.zip.GZIPOutputStream;

/** Interface web de chat da Constelação: servidor HTTP leve embutido no
 *  coordenador (sem dependência externa), servindo a página azul glass
 *  e fazendo ponte com streaming para o llama-server em :8080.
 *
 *  Anexos: foto viaja como data URL em content[].image_url (formato que
 *  o llama-server aceita; só é vista com modelo de visão), documento de
 *  texto entra embutido na mensagem e vídeo/PDF/binário sobe para
 *  /api/anexo e fica guardado em filesDir/anexos — o modelo não lê esse
 *  conteúdo, e a página diz isso em vez de fingir.
 *
 *  Segurança: a página (HTML/mascote) abre sem chave, mas /api/status,
 *  /api/chat e /api/anexo exigem a mesma chave da API (código de
 *  pareamento do coordenador). Tentativas erradas são registradas e
 *  travadas por IP. Mesmo assim é só rede de casa — nunca expor a
 *  porta na internet. */
public class WebChatServer {
    private final Context ctx;
    private final Engine engine;
    private final ExecutorService pool = Executors.newCachedThreadPool();
    private volatile ServerSocket server;
    private volatile Thread acceptThread;
    private volatile String lastError = "";
    /** Último pedido que chegou (hora, IP, método, caminho): o print do
     *  Diagnóstico separa "navegador nem chegou" de "chegou e quebrou". */
    private volatile String lastAccess = "nenhum acesso ainda";
    public String lastAccess() { return lastAccess; }

    // Trava simples contra chute de chave na rede local.
    private static class Attempts { int fails; long blockedUntil; }
    private final Map<String, Attempts> attempts = new ConcurrentHashMap<>();

    /** Recurso estático guardado em memória (página, mascote, favicon):
     *  lido do APK uma vez só, com ETag para o navegador revalidar com
     *  304 em vez de rebaixar tudo a cada atualização. Antes era
     *  Cache-Control: no-store + Connection: close em tudo: cada
     *  abertura/atualização rebaixava ~731 KB (página + GIF de 351 KB
     *  + favicon servido como o mesmo GIF de 351 KB), sem compressão
     *  e com uma conexão nova por pedido — o Naofumi relatou a página
     *  demorando muito para carregar/atualizar. */
    private static class CachedAsset {
        byte[] data;      // como está no APK
        byte[] gz;        // gzip pré-calculado (só texto, ex.: a página)
        String etag;      // "\"<hash>\""
    }
    private final Map<String, CachedAsset> assetCache = new ConcurrentHashMap<>();

    private CachedAsset loadAsset(String asset) throws IOException {
        CachedAsset hit = assetCache.get(asset);
        if (hit != null) return hit;
        byte[] data;
        try (InputStream in = ctx.getAssets().open(asset)) {
            ByteArrayOutputStream b = new ByteArrayOutputStream();
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) > 0) b.write(buf, 0, n);
            data = b.toByteArray();
        }
        CachedAsset c = new CachedAsset();
        c.data = data;
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(data);
            StringBuilder hex = new StringBuilder();
            for (int i = 0; i < 8; i++) hex.append(String.format("%02x", hash[i]));
            c.etag = "\"" + hex + "\"";
        } catch (Exception e) {
            c.etag = "\"" + data.length + "\"";
        }
        if (asset.endsWith(".html")) {
            ByteArrayOutputStream b = new ByteArrayOutputStream();
            try (GZIPOutputStream gz = new GZIPOutputStream(b)) { gz.write(data); }
            c.gz = b.toByteArray();
        }
        assetCache.put(asset, c);
        return c;
    }

    public WebChatServer(Context ctx, Engine engine) {
        this.ctx = ctx.getApplicationContext();
        this.engine = engine;
    }

    /** "No ar" só se o socket está aberto E a thread que aceita
     *  conexões está viva — antes, um erro transitório no accept()
     *  matava o loop em silêncio e a tela continuava dizendo "no ar"
     *  com a página sem abrir no navegador. */
    public boolean isRunning() {
        Thread t = acceptThread;
        return server != null && !server.isClosed() && t != null && t.isAlive();
    }
    public String lastError() { return lastError; }
    /** Onde o servidor está escutando, para o Diagnóstico. */
    public String bindInfo() {
        ServerSocket s = server;
        if (s == null || s.isClosed()) return "parada (porta " + Engine.WEB_PORT + ")";
        return "escutando em " + s.getInetAddress().getHostAddress()
                + ":" + s.getLocalPort() + " (todas as interfaces)";
    }

    public synchronized String start() {
        if (isRunning()) return null;
        // Fecha resíduo de uma subida anterior que tenha morrido.
        try { if (server != null) server.close(); } catch (Exception ignored) {}
        server = null;
        Exception failure = null;
        for (int attempt = 0; attempt < 3; attempt++) {
            try {
                ServerSocket s = new ServerSocket();
                s.setReuseAddress(true);
                // Sem endereço = 0.0.0.0: escuta em Wi-Fi, cabo, hotspot
                // e VPN — nunca só localhost.
                s.bind(new InetSocketAddress(Engine.WEB_PORT));
                server = s;
                lastError = "";
                Thread t = new Thread(() -> acceptLoop(s), "constelacao-web-accept");
                t.setDaemon(true);
                acceptThread = t;
                t.start();
                // Aquece o cache em segundo plano: a primeira abertura
                // da página não espera leitura/descompressão do APK.
                pool.execute(() -> {
                    for (String a : new String[] {"www/web.html", "www/ocioso.gif",
                            "www/trabalhando.gif", "www/favicon.png"}) {
                        try { loadAsset(a); } catch (Exception ignored) {}
                    }
                });
                engine.log("web: interface de chat escutando em 0.0.0.0:"
                        + Engine.WEB_PORT + " (pede a chave do coordenador)");
                return null;
            } catch (Exception e) {
                failure = e;
                // Porta ainda soltando de uma parada recente: tenta de novo.
                try { Thread.sleep(300); } catch (InterruptedException ignored) {}
            }
        }
        if (failure instanceof BindException) {
            lastError = "interface web NÃO subiu: a porta " + Engine.WEB_PORT
                    + " está ocupada (outro app ou uma instância antiga da "
                    + "Constelação). Pare o cluster, feche o app por completo, "
                    + "abra de novo e inicie o cluster.";
        } else {
            lastError = "interface web NÃO subiu: "
                    + (failure != null ? failure.getMessage() : "erro desconhecido")
                    + ". Pare o cluster e inicie de novo; se repetir, print do Diagnóstico.";
        }
        engine.log("erro " + lastError);
        return lastError;
    }

    private void acceptLoop(ServerSocket s) {
        while (server == s && !s.isClosed()) {
            try {
                Socket client = s.accept();
                pool.execute(() -> handle(client));
            } catch (IOException e) {
                if (s.isClosed() || server != s) break; // parada normal
                // Erro transitório (ex.: falta momentânea de descritores)
                // não pode matar o servidor em silêncio: registra e segue.
                lastError = "interface web: erro aceitando conexão (" + e.getMessage()
                        + ") — servidor continua no ar";
                engine.log("erro " + lastError);
                try { Thread.sleep(200); } catch (InterruptedException ignored) {}
            }
        }
        if (server == s && !s.isClosed()) {
            lastError = "interface web parou de aceitar conexões — pare o "
                    + "cluster e inicie de novo";
            engine.log("erro " + lastError);
        }
    }

    public synchronized void stop() {
        ServerSocket s = server;
        server = null;
        try { if (s != null) s.close(); } catch (Exception ignored) {}
    }

    // ---------- HTTP mínimo ----------
    private void handle(Socket client) {
        String ip = client.getInetAddress() != null
                ? client.getInetAddress().getHostAddress() : "?";
        try {
            // Sem Nagle: resposta pequena (status, 304, primeiro pedaço
            // do streaming) não espera o ACK atrasado do navegador.
            client.setTcpNoDelay(true);
            // 30 s de inatividade basta: conexão especulativa do
            // navegador e keep-alive ocioso não seguram thread por
            // 5 minutos como antes. Upload/anexo é inatividade entre
            // pedaços, não tempo total.
            client.setSoTimeout(30000);
            PushbackInputStream in = new PushbackInputStream(
                    new BufferedInputStream(client.getInputStream(), 16384), 1);
            OutputStream out = new BufferedOutputStream(client.getOutputStream(), 32768);
            // Keep-alive de verdade: página, mascote, favicon, status
            // e chat reaproveitam a mesma conexão em vez de abrir uma
            // nova (handshake + janela TCP do zero) para cada pedido.
            while (handleOne(in, out, ip)) {
                out.flush();
            }
        } catch (Exception e) {
            // Broken pipe / reset = o navegador fechou antes da resposta
            // terminar (desistiu, recarregou, trocou para https). É
            // benigno e NÃO derruba o listener: só registra, sem virar
            // "último erro" assustador nem estado mentiroso.
            String m = String.valueOf(e.getMessage());
            if (m.contains("Broken pipe") || m.contains("Connection reset")) {
                engine.log("web: " + ip + " fechou a conexão antes da resposta "
                        + "terminar (" + m + ") — servidor continua escutando; "
                        + "se o navegador mostrou erro, confira http:// sem o \"s\"");
            } else if (e instanceof SocketTimeoutException) {
                // Keep-alive ocioso/especulativo expirou: fechamento normal.
            } else {
                lastError = "interface web: erro atendendo " + ip + ": " + m;
                engine.log("erro " + lastError);
            }
        } finally {
            // Fechamento gracioso: sinaliza fim da resposta antes de
            // fechar, para o navegador não perder o fim da página com
            // um RST (fechar com dado não lido na entrada faz isso).
            try { client.shutdownOutput(); } catch (Exception ignored) {}
            try { client.close(); } catch (IOException ignored) {}
        }
    }

    /** Um pedido HTTP na conexão. Devolve true se a conexão pode ser
     *  reaproveitada (keep-alive) para o próximo pedido. */
    private boolean handleOne(PushbackInputStream in, OutputStream out, String ip)
            throws IOException {
        // Navegador tentando HTTPS num servidor HTTP (Chrome com
        // "sempre usar conexões seguras" faz isso): o primeiro byte
        // é 0x16 (TLS ClientHello). Sem detectar, o servidor lê o
        // binário como pedido, responde texto puro, o navegador
        // derruba a conexão e o log mostra "Broken pipe" — foi o
        // que apareceu no teste do Naofumi. Detecta, registra com
        // a orientação e fecha sem fingir que é erro do servidor.
        int first = in.read();
        if (first < 0) return false; // conexão especulativa do navegador
        if (first == 0x16) {
            lastAccess = timeNow() + " · " + ip
                    + " tentou HTTPS (a página é http://, sem o \"s\")";
            engine.log("web: " + ip + " tentou HTTPS na porta "
                    + Engine.WEB_PORT + " — a página é http:// (sem o \"s\"); "
                    + "se o navegador forçar https, apague o \"s\" do endereço");
            return false;
        }
        in.unread(first);

        String requestLine = readLine(in);
        if (requestLine == null || requestLine.isEmpty()) return false;
        String[] parts = requestLine.split("\\s+");
        if (parts.length < 2) { sendText(out, 400, "text/plain", "pedido inválido", false); return false; }
        String method = parts[0].toUpperCase(Locale.ROOT);
        String path = parts[1];
        String version = parts.length > 2 ? parts[2] : "HTTP/1.0";
        int q = path.indexOf('?');
        if (q >= 0) path = path.substring(0, q);
        lastAccess = timeNow() + " · " + method + " " + path + " de " + ip;

        Map<String, String> headers = new HashMap<>();
        String line;
        int headerBytes = 0;
        while ((line = readLine(in)) != null && !line.isEmpty()) {
            headerBytes += line.length();
            if (headerBytes > 32768) { sendText(out, 431, "text/plain", "cabeçalhos grandes demais", false); return false; }
            int colon = line.indexOf(':');
            if (colon > 0)
                headers.put(line.substring(0, colon).trim().toLowerCase(Locale.ROOT),
                        line.substring(colon + 1).trim());
        }

        // HTTP/1.1 reaproveita a conexão por padrão; HTTP/1.0 só se pedir.
        String connHeader = headers.getOrDefault("connection", "").toLowerCase(Locale.ROOT);
        boolean keepAlive = "HTTP/1.1".equals(version)
                ? !connHeader.contains("close")
                : connHeader.contains("keep-alive");

        // Chave conferida antes de ler o corpo: anexo e foto são
        // grandes, e corpo sem chave nem entra na memória. Sem ler o
        // corpo não dá para reaproveitar a conexão: fecha.
        boolean apiPath = path.equals("/api/status") || path.equals("/api/chat")
                || path.equals("/api/anexo") || path.equals("/api/ferramenta/aprovar")
                || path.equals("/api/voz") || path.equals("/api/voz/parar")
                || path.equals("/api/voz/auto");
        if (apiPath && !authorized(ip, headers)) {
            sendJson(out, 401, errorJson("chave errada ou ausente"), false);
            return false;
        }

        int len = 0;
        try { len = Integer.parseInt(headers.getOrDefault("content-length", "0")); }
        catch (Exception ignored) {}
        // Chat carrega foto em base64 + documento embutido; anexo é
        // um arquivo só (limite da página: 10 MB).
        int limit = path.equals("/api/chat") ? 16 * 1024 * 1024
                : path.equals("/api/anexo") ? 10 * 1024 * 1024
                : 262144;
        if (len < 0 || len > limit) { sendText(out, 413, "text/plain", "corpo grande demais", false); return false; }
        if (len > 0 && headers.getOrDefault("expect", "").toLowerCase(Locale.ROOT)
                .contains("100-continue")) {
            out.write("HTTP/1.1 100 Continue\r\n\r\n".getBytes(StandardCharsets.UTF_8));
            out.flush();
        }
        byte[] body = len > 0 ? readFully(in, len) : new byte[0];

        switch (path) {
            case "/":
            case "/index.html":
                if (!"GET".equals(method)) { sendText(out, 405, "text/plain", "use GET", keepAlive); return keepAlive; }
                // Página sempre revalidada (ETag): atualização vira um
                // 304 de poucos bytes se nada mudou, e versão nova do
                // app nunca fica presa em cache velho.
                sendAsset(out, "www/web.html", "text/html; charset=utf-8",
                        headers, keepAlive, "no-cache");
                return keepAlive;
            case "/ocioso.gif":
            case "/trabalhando.gif":
                if (!"GET".equals(method)) { sendText(out, 405, "text/plain", "use GET", keepAlive); return keepAlive; }
                // Mascote muda raramente: 1 dia de cache + ETag depois.
                sendAsset(out, "www" + path, "image/gif",
                        headers, keepAlive, "public, max-age=86400");
                return keepAlive;
            case "/favicon.ico":
            case "/favicon.png":
                // Favicon pequeno de verdade (antes era o GIF de 351 KB
                // do mascote, rebaixado a cada abertura sem cache).
                sendAsset(out, "www/favicon.png", "image/png",
                        headers, keepAlive, "public, max-age=86400");
                return keepAlive;
            case "/api/status":
                sendJson(out, 200, engine.webStatusJson(), keepAlive);
                return keepAlive;
            case "/api/chat":
                if (!"POST".equals(method)) { sendText(out, 405, "text/plain", "use POST", keepAlive); return keepAlive; }
                chat(out, body, ip, keepAlive);
                return keepAlive;
            case "/api/anexo":
                if (!"POST".equals(method)) { sendText(out, 405, "text/plain", "use POST", keepAlive); return keepAlive; }
                anexo(out, headers, body, ip, keepAlive);
                return keepAlive;
            case "/api/voz":
                if (!"POST".equals(method)) { sendText(out, 405, "text/plain", "use POST", keepAlive); return keepAlive; }
                voz(out, body, ip, keepAlive);
                return keepAlive;
            case "/api/voz/parar":
                if (!"POST".equals(method)) { sendText(out, 405, "text/plain", "use POST", keepAlive); return keepAlive; }
                engine.stopVoice();
                sendJson(out, 200, "{\"ok\":true}", keepAlive);
                return keepAlive;
            case "/api/voz/auto":
                if (!"POST".equals(method)) { sendText(out, 405, "text/plain", "use POST", keepAlive); return keepAlive; }
                vozAuto(out, body, keepAlive);
                return keepAlive;
            case "/api/ferramenta/aprovar":
                if (!"POST".equals(method)) { sendText(out, 405, "text/plain", "use POST", keepAlive); return keepAlive; }
                approveTool(out, body, ip, keepAlive);
                return keepAlive;
            default:
                sendText(out, 404, "text/plain", "não encontrado", keepAlive);
                return keepAlive;
        }
    }
    private String timeNow() {
        return new java.text.SimpleDateFormat("HH:mm:ss", Locale.ROOT)
                .format(new java.util.Date());
    }

    /** Voz falada da página web: gera no coordenador (offline,
     *  embutida) e devolve WAV para o navegador tocar. Atrás da
     *  mesma chave; texto com teto para não travar o aparelho. */
    private void voz(OutputStream out, byte[] body, String ip, boolean keepAlive)
            throws IOException {
        String text;
        try {
            text = new JSONObject(new String(body, StandardCharsets.UTF_8))
                    .optString("text", "");
        } catch (Exception e) {
            sendJson(out, 400, errorJson("pedido de voz inválido"), keepAlive);
            return;
        }
        if (text.trim().isEmpty()) {
            sendJson(out, 400, errorJson("nada para falar (texto vazio)"), keepAlive);
            return;
        }
        if (text.length() > 6000) text = text.substring(0, 6000);
        try {
            byte[] wav = engine.synthesizeVoiceWav(text);
            engine.log("web: voz gerada para " + ip + " (" + (wav.length / 1024) + " KB)");
            sendBytes(out, 200, "audio/wav", wav, keepAlive);
        } catch (Exception e) {
            String m = e.getMessage() != null ? e.getMessage() : "erro desconhecido";
            engine.log("erro voz web: " + m);
            sendJson(out, 500, errorJson(m), keepAlive);
        }
    }

    private void vozAuto(OutputStream out, byte[] body, boolean keepAlive)
            throws IOException {
        try {
            boolean enabled = new JSONObject(new String(body, StandardCharsets.UTF_8))
                    .optBoolean("enabled", false);
            engine.setVoiceAutoSpeak(enabled);
            sendJson(out, 200, "{\"ok\":true}", keepAlive);
        } catch (Exception e) {
            sendJson(out, 400, errorJson("pedido inválido"), keepAlive);
        }
    }

    private boolean authorized(String ip, Map<String, String> headers) {
        Attempts a = attempts.computeIfAbsent(ip, k -> new Attempts());
        long now = System.currentTimeMillis();
        synchronized (a) {
            if (now < a.blockedUntil) return false;
        }
        String given = "";
        String auth = headers.getOrDefault("authorization", "");
        if (auth.toLowerCase(Locale.ROOT).startsWith("bearer "))
            given = auth.substring(7).trim();
        if (given.isEmpty()) given = headers.getOrDefault("x-api-key", "").trim();
        boolean ok = !given.isEmpty() && MessageDigest.isEqual(
                given.getBytes(StandardCharsets.UTF_8),
                engine.pairingCode().getBytes(StandardCharsets.UTF_8));
        synchronized (a) {
            if (ok) {
                a.fails = 0;
            } else {
                a.fails++;
                engine.log("web: chave errada de " + ip + " (tentativa " + a.fails + ")");
                if (a.fails >= 10) {
                    a.blockedUntil = now + 60000;
                    a.fails = 0;
                    engine.log("web: " + ip + " travado por 1 minuto (chaves erradas demais)");
                }
            }
        }
        if (!ok) {
            try { Thread.sleep(300); } catch (InterruptedException ignored) {}
        }
        return ok;
    }

    // ---------- Chat: ponte com streaming para o llama-server ----------
    /** Mensagens limpas para o motor: só role/content, com teto — nada
     *  além do necessário atravessa. Content pode ser texto ou partes
     *  (texto + foto em data URL, formato image_url que o llama-server
     *  aceita). URL http(s) de imagem não atravessa: só data:image/
     *  embutida, sem SSRF. Caminho único da página web e da aba Chat
     *  do app — mesma regra nos dois lugares. */
    public static class CleanChat {
        public JSONArray messages;
        public boolean hasImages;
    }

    public static CleanChat cleanChatMessages(String bodyJson) throws Exception {
        JSONObject req = new JSONObject(bodyJson);
        JSONArray messages = req.optJSONArray("messages");
        if (messages == null || messages.length() == 0)
            throw new Exception("sem mensagens");
        CleanChat result = new CleanChat();
        JSONArray clean = new JSONArray();
        for (int i = Math.max(0, messages.length() - 40); i < messages.length(); i++) {
            JSONObject m = messages.optJSONObject(i);
            if (m == null) continue;
            String role = m.optString("role", "user");
            if (!role.equals("user") && !role.equals("assistant") && !role.equals("system"))
                role = "user";
            Object raw = m.opt("content");
            if (raw instanceof JSONArray) {
                JSONArray partsIn = (JSONArray) raw;
                JSONArray parts = new JSONArray();
                int imgs = 0;
                for (int j = 0; j < partsIn.length() && parts.length() < 8; j++) {
                    JSONObject p = partsIn.optJSONObject(j);
                    if (p == null) continue;
                    String type = p.optString("type", "");
                    if (type.equals("text")) {
                        String t = p.optString("text", "");
                        // Documento de texto embutido pode ter 60 mil.
                        if (t.length() > 70000) t = t.substring(0, 70000);
                        parts.put(new JSONObject().put("type", "text").put("text", t));
                    } else if (type.equals("image_url") && imgs < 5) {
                        JSONObject iu = p.optJSONObject("image_url");
                        String url = iu != null ? iu.optString("url", "") : "";
                        if (url.startsWith("data:image/") && url.length() <= 2600000) {
                            parts.put(new JSONObject().put("type", "image_url")
                                    .put("image_url", new JSONObject().put("url", url)));
                            imgs++;
                            result.hasImages = true;
                        }
                    }
                }
                if (parts.length() == 0) continue;
                clean.put(new JSONObject().put("role", role).put("content", parts));
            } else {
                String content = m.optString("content", "");
                if (content.length() > 70000) content = content.substring(0, 70000);
                clean.put(new JSONObject().put("role", role).put("content", content));
            }
        }
        if (clean.length() == 0) throw new Exception("sem mensagens válidas");
        result.messages = clean;
        return result;
    }

    private void chat(OutputStream out, byte[] body, String ip, boolean keepAlive) throws IOException {
        CleanChat clean;
        try {
            clean = cleanChatMessages(new String(body, StandardCharsets.UTF_8));
        } catch (Exception e) {
            sendJson(out, 400, errorJson("pedido de chat inválido"), keepAlive);
            return;
        }
        if (!engine.llamaRunning()) {
            sendJson(out, 503, errorJson(Engine.NO_MODEL_MESSAGE), keepAlive);
            return;
        }
        boolean headSent = false;
        try {
            // Streaming pelo caminho único do Engine (mesmo da aba
            // Chat do app); aqui cada pedaço vira um evento SSE, e
            // cada cartão de ferramenta/aprovação vira um evento
            // constelacao_tool no mesmo fluxo.
            final boolean[] started = {false};
            double tps = engine.streamChat(clean.messages, clean.hasImages, piece -> {
                if (!started[0]) {
                    started[0] = true;
                    writeHead(out, 200, "text/event-stream; charset=utf-8",
                            true, keepAlive, null);
                }
                JSONObject chunk;
                try {
                    chunk = new JSONObject().put("choices",
                            new JSONArray().put(new JSONObject().put("delta",
                                    new JSONObject().put("content", piece))));
                } catch (Exception e) {
                    throw new IOException("erro montando o pedaço da resposta", e);
                }
                byte[] data = ("data: " + chunk + "\n\n").getBytes(StandardCharsets.UTF_8);
                writeChunk(out, data, data.length);
            }, event -> {
                if (!started[0]) {
                    started[0] = true;
                    writeHead(out, 200, "text/event-stream; charset=utf-8",
                            true, keepAlive, null);
                }
                JSONObject chunk;
                try {
                    chunk = new JSONObject()
                            .put("choices", new JSONArray())
                            .put("constelacao_tool", event);
                } catch (Exception e) {
                    throw new IOException("erro montando o cartão de ferramenta", e);
                }
                byte[] data = ("data: " + chunk + "\n\n").getBytes(StandardCharsets.UTF_8);
                writeChunk(out, data, data.length);
            });
            headSent = started[0];
            if (!headSent) {
                writeHead(out, 200, "text/event-stream; charset=utf-8",
                        true, keepAlive, null);
                headSent = true;
            }
            if (tps > 0) {
                JSONObject chunk = new JSONObject()
                        .put("choices", new JSONArray())
                        .put("timings", new JSONObject()
                                .put("predicted_per_second", tps));
                byte[] data = ("data: " + chunk + "\n\n").getBytes(StandardCharsets.UTF_8);
                writeChunk(out, data, data.length);
            }
            byte[] done = "data: [DONE]\n\n".getBytes(StandardCharsets.UTF_8);
            writeChunk(out, done, done.length);
            writeLastChunk(out);
            engine.log("web: resposta entregue para " + ip);
        } catch (Exception e) {
            engine.log("web: erro no chat de " + ip + ": " + e.getMessage());
            if (!headSent) {
                try {
                    sendJson(out, 502, errorJson(e.getMessage()), keepAlive);
                } catch (Exception ignored) {}
            }
            // Cabeçalho já foi: encerra o stream sem fingir resposta.
            else {
                try { writeLastChunk(out); } catch (Exception ignored) {}
            }
        }
    }

    /** Decisão no cartão de aprovação de ferramenta (atrás da mesma
     *  chave, conferida antes do corpo). O chat em streaming fica
     *  esperando esta resposta em outra conexão. */
    private void approveTool(OutputStream out, byte[] body, String ip, boolean keepAlive)
            throws IOException {
        try {
            JSONObject req = new JSONObject(new String(body, StandardCharsets.UTF_8));
            String id = req.optString("id");
            boolean approved = req.optBoolean("approved");
            boolean found = !id.isEmpty() && engine.decideToolApproval(id, approved);
            engine.log("web: aprovação de ferramenta de " + ip + ": "
                    + (approved ? "aprovado" : "não aprovado")
                    + (found ? "" : " (pedido não encontrado)"));
            if (found) {
                sendJson(out, 200, new JSONObject().put("ok", true).toString(), keepAlive);
            } else {
                sendJson(out, 404, errorJson(
                        "pedido de aprovação não encontrado (já decidido ou expirado)"),
                        keepAlive);
            }
        } catch (Exception e) {
            sendJson(out, 400, errorJson("pedido de aprovação inválido"), keepAlive);
        }
    }

    // ---------- Anexo binário (vídeo/PDF/etc.): guarda, não lê ----------
    /** Recebe o arquivo cru (atrás da chave, conferida antes do corpo) e
     *  guarda em filesDir/anexos pelo caminho único do Engine. O modelo
     *  não lê vídeo nem binário — a página avisa isso na conversa. */
    private void anexo(OutputStream out, Map<String, String> headers, byte[] body, String ip, boolean keepAlive)
            throws IOException {
        String rawName = headers.getOrDefault("x-file-name", "");
        try { rawName = URLDecoder.decode(rawName, "UTF-8"); } catch (Exception ignored) {}
        try {
            JSONObject saved = engine.saveAttachment(rawName, body, "web " + ip);
            sendJson(out, 200, saved.toString(), keepAlive);
        } catch (Exception e) {
            int status = e.getMessage() != null && e.getMessage().contains("passa de 10 MB")
                    ? 413 : e.getMessage() != null && e.getMessage().contains("vazio") ? 400 : 500;
            sendJson(out, status, errorJson(e.getMessage()), keepAlive);
        }
    }

    // ---------- Utilidades HTTP ----------
    private String readLine(InputStream in) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        int c;
        boolean any = false;
        while ((c = in.read()) >= 0) {
            any = true;
            if (c == '\n') break;
            if (c != '\r') b.write(c);
            if (b.size() > 8192) throw new IOException("linha longa demais");
        }
        if (!any && b.size() == 0) return null;
        return new String(b.toByteArray(), StandardCharsets.UTF_8);
    }

    private byte[] readFully(InputStream in, int len) throws IOException {
        byte[] buf = new byte[len];
        int done = 0;
        while (done < len) {
            int n = in.read(buf, done, len - done);
            if (n < 0) break;
            done += n;
        }
        return done == len ? buf : Arrays.copyOf(buf, done);
    }

    private String reason(int status) {
        return status == 200 ? "OK" : status == 304 ? "Not Modified"
                : status == 400 ? "Bad Request"
                : status == 401 ? "Unauthorized"
                : status == 404 ? "Not Found" : status == 405 ? "Method Not Allowed"
                : status == 413 ? "Payload Too Large" : status == 431 ? "Headers Too Large"
                : status == 500 ? "Internal Server Error"
                : status == 502 ? "Bad Gateway" : status == 503 ? "Service Unavailable"
                : "Error";
    }

    /** Cabeçalho de resposta. extra = linhas adicionais já formatadas
     *  (ETag, Cache-Control de recurso estático, Content-Encoding) ou
     *  null para o padrão de API/erro (no-store). */
    private void writeHead(OutputStream out, int status, String type, boolean chunked,
                           boolean keepAlive, String extra) throws IOException {
        StringBuilder h = new StringBuilder();
        h.append("HTTP/1.1 ").append(status).append(' ').append(reason(status)).append("\r\n");
        if (type != null) h.append("Content-Type: ").append(type).append("\r\n");
        if (chunked) h.append("Transfer-Encoding: chunked\r\n");
        if (extra != null) h.append(extra);
        else h.append("Cache-Control: no-store\r\n");
        h.append("X-Content-Type-Options: nosniff\r\n");
        h.append("Connection: ").append(keepAlive ? "keep-alive" : "close").append("\r\n\r\n");
        out.write(h.toString().getBytes(StandardCharsets.UTF_8));
        out.flush();
    }

    private void sendText(OutputStream out, int status, String type, String text,
                          boolean keepAlive) throws IOException {
        byte[] data = text.getBytes(StandardCharsets.UTF_8);
        writeHeadWithLength(out, status, type, data.length, keepAlive, null);
        out.write(data);
        out.flush();
    }

    private void sendJson(OutputStream out, int status, String json,
                          boolean keepAlive) throws IOException {
        sendText(out, status, "application/json; charset=utf-8", json, keepAlive);
    }

    private void sendBytes(OutputStream out, int status, String type, byte[] data,
                           boolean keepAlive) throws IOException {
        writeHeadWithLength(out, status, type, data.length, keepAlive, null);
        out.write(data);
        out.flush();
    }

    private void writeHeadWithLength(OutputStream out, int status, String type, int length,
                                     boolean keepAlive, String extra) throws IOException {
        String h = "HTTP/1.1 " + status + " " + reason(status) + "\r\n"
                + "Content-Type: " + type + "\r\n"
                + "Content-Length: " + length + "\r\n"
                + (extra != null ? extra : "Cache-Control: no-store\r\n")
                + "X-Content-Type-Options: nosniff\r\n"
                + "Connection: " + (keepAlive ? "keep-alive" : "close") + "\r\n\r\n";
        out.write(h.getBytes(StandardCharsets.UTF_8));
    }

    /** Recurso estático do APK, da memória, com ETag e cache: se o
     *  navegador já tem a mesma versão (If-None-Match), responde 304
     *  sem corpo; a página vai em gzip quando o navegador aceita
     *  (28 KB -> ~9 KB). Era aqui que cada atualização rebaixava
     *  página + mascote + favicon inteiros, sem compressão. */
    private void sendAsset(OutputStream out, String asset, String type,
                           Map<String, String> headers, boolean keepAlive,
                           String cacheControl) throws IOException {
        CachedAsset c;
        try {
            c = loadAsset(asset);
        } catch (IOException e) {
            sendText(out, 404, "text/plain", "arquivo não encontrado no app", keepAlive);
            return;
        }
        boolean gzip = c.gz != null && headers.getOrDefault("accept-encoding", "")
                .toLowerCase(Locale.ROOT).contains("gzip");
        String etag = gzip
                ? "\"" + c.etag.substring(1, c.etag.length() - 1) + "-gz\""
                : c.etag;
        String extra = "Cache-Control: " + cacheControl + "\r\n"
                + "ETag: " + etag + "\r\n"
                + (c.gz != null ? "Vary: Accept-Encoding\r\n" : "")
                + (gzip ? "Content-Encoding: gzip\r\n" : "");
        String ifNoneMatch = headers.getOrDefault("if-none-match", "");
        if (ifNoneMatch.equals(etag) || ifNoneMatch.equals("*")) {
            // 304 sem corpo: o navegador usa a cópia que já tem.
            writeHead(out, 304, null, false, keepAlive, extra);
            return;
        }
        byte[] data = gzip ? c.gz : c.data;
        writeHeadWithLength(out, 200, type, data.length, keepAlive, extra);
        out.write(data);
        out.flush();
    }

    private void writeChunk(OutputStream out, byte[] data, int len) throws IOException {
        out.write((Integer.toHexString(len) + "\r\n").getBytes(StandardCharsets.UTF_8));
        out.write(data, 0, len);
        out.write("\r\n".getBytes(StandardCharsets.UTF_8));
        out.flush();
    }

    private void writeLastChunk(OutputStream out) throws IOException {
        out.write("0\r\n\r\n".getBytes(StandardCharsets.UTF_8));
        out.flush();
    }

    private String errorJson(String msg) {
        try {
            return new JSONObject().put("error", msg).toString();
        } catch (Exception e) {
            return "{\"error\":\"erro\"}";
        }
    }
}
