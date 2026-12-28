package zone.best.constelacao;

import android.app.Activity;
import android.app.AlertDialog;
import android.Manifest;
import android.content.ClipData;
import android.content.ContentValues;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.provider.MediaStore;
import android.provider.OpenableColumns;
import android.util.Base64;
import android.webkit.ConsoleMessage;
import android.webkit.JavascriptInterface;
import android.webkit.ValueCallback;
import android.webkit.JsResult;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.concurrent.Executors;

public class MainActivity extends Activity {
    private WebView web;
    private Engine engine;
    private static final int PICK_MODEL = 42;
    private static final int PICK_IMAGE_MODEL = 43;
    private static final int SAVE_PERMISSION = 44;
    private static final int PICK_CHAT_FILES = 45;
    private static final int TAKE_CHAT_PHOTO = 46;
    private static final int CAMERA_PERMISSION = 47;
    private boolean pendingSaveImage = false;
    private ValueCallback<Uri[]> filePathCallback;
    private File pendingCameraFile;
    private Uri pendingCameraUri;

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        engine = Engine.get(this);
        if (Build.VERSION.SDK_INT >= 33) {
            requestPermissions(new String[]{"android.permission.POST_NOTIFICATIONS"}, 1);
        }
        web = new WebView(this);
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setAllowFileAccess(true);
        web.setWebViewClient(new WebViewClient());
        // Sem WebChromeClient, o alert()/confirm() do JavaScript NÃO
        // aparece no Android: o erro existia e o clique parecia não
        // fazer nada (bug relatado no botão "Iniciar cluster").
        // Aqui os diálogos JS viram AlertDialog nativo, e erro de
        // console JS vai para o log do Diagnóstico.
        web.setWebChromeClient(new WebChromeClient() {
            @Override public boolean onJsAlert(WebView view, String url,
                                               String message, final JsResult result) {
                new AlertDialog.Builder(MainActivity.this)
                        .setTitle("Constelação")
                        .setMessage(message)
                        .setPositiveButton("OK", (d, w) -> result.confirm())
                        .setOnCancelListener(d -> result.confirm())
                        .show();
                return true;
            }
            @Override public boolean onJsConfirm(WebView view, String url,
                                                 String message, final JsResult result) {
                new AlertDialog.Builder(MainActivity.this)
                        .setTitle("Constelação")
                        .setMessage(message)
                        .setPositiveButton("OK", (d, w) -> result.confirm())
                        .setNegativeButton("Cancelar", (d, w) -> result.cancel())
                        .setOnCancelListener(d -> result.cancel())
                        .show();
                return true;
            }
            // Seletor de anexos da aba Chat: o menu expansível do
            // botão + (Câmera/Fotos/Vídeos/Arquivos, como no app do
            // Muse) usa um <input type=file> por opção, e aqui cada
            // um abre o seletor certo do Android:
            //  - capture (Câmera): app de câmera do aparelho, foto
            //    gravada em filesDir/camera e devolvida como anexo;
            //  - image/* (Fotos): seletor de fotos (photo picker no
            //    Android 13+, documentos filtrado antes), múltiplo;
            //  - video/* (Vídeos): documentos filtrado, múltiplo;
            //  - */* (Arquivos): documentos, qualquer tipo, múltiplo.
            // NÃO usar params.createIntent(): com o accept contendo
            // image/* e video/* juntos, o Android abria só o seletor
            // de fotos e PDF/documento ficava inalcançável (bug da
            // 0.7.1). Separado por opção, cada seletor é o certo.
            @Override public boolean onShowFileChooser(WebView view,
                    ValueCallback<Uri[]> callback, FileChooserParams params) {
                if (filePathCallback != null) filePathCallback.onReceiveValue(null);
                filePathCallback = callback;
                try {
                    if (params.isCaptureEnabled()) {
                        launchChatCamera();
                        return true;
                    }
                    String[] accept = params.getAcceptTypes();
                    boolean images = accept != null && accept.length > 0;
                    boolean videos = images;
                    if (accept != null) {
                        for (String a : accept) {
                            String s = a == null ? "" : a.trim().toLowerCase(java.util.Locale.ROOT);
                            if (!s.startsWith("image/")) images = false;
                            if (!s.startsWith("video/")) videos = false;
                        }
                    }
                    Intent i;
                    if (images && Build.VERSION.SDK_INT >= 33) {
                        i = new Intent(MediaStore.ACTION_PICK_IMAGES);
                        i.setType("image/*");
                        i.putExtra(MediaStore.EXTRA_PICK_IMAGES_MAX, 5);
                    } else {
                        i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                        i.setType(images ? "image/*" : videos ? "video/*" : "*/*");
                        i.addCategory(Intent.CATEGORY_OPENABLE);
                        i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
                    }
                    startActivityForResult(i, PICK_CHAT_FILES);
                    return true;
                } catch (Exception e) {
                    filePathCallback = null;
                    callback.onReceiveValue(null);
                    engine.log("erro ao abrir o seletor de anexos: " + e.getMessage());
                    new AlertDialog.Builder(MainActivity.this)
                            .setTitle("Constelação")
                            .setMessage("Não consegui abrir o seletor de anexos "
                                    + "deste aparelho (" + e.getMessage() + ").")
                            .setPositiveButton("OK", null)
                            .show();
                    return false;
                }
            }
            @Override public boolean onConsoleMessage(ConsoleMessage cm) {
                if (cm.messageLevel() == ConsoleMessage.MessageLevel.ERROR)
                    engine.log("erro na página: " + cm.message()
                            + " (linha " + cm.lineNumber() + ")");
                return true;
            }
        });
        web.addJavascriptInterface(new Bridge(), "Android");
        web.setBackgroundColor(0xFF04102A);
        setContentView(web);
        web.loadUrl("file:///android_asset/www/index.html");
    }

    // Voltar fecha o menu lateral se ele estiver aberto; só sai do
    // app com a gaveta fechada (comportamento do app do Muse).
    @Override public void onBackPressed() {
        if (web == null) { super.onBackPressed(); return; }
        web.evaluateJavascript(
                "window.onAndroidBack ? window.onAndroidBack() : ''",
                value -> {
                    if (!"\"handled\"".equals(value)) super.onBackPressed();
                });
    }

    /** Câmera do menu de anexos: delega ao app de câmera do aparelho
     *  (ACTION_IMAGE_CAPTURE) gravando em filesDir/camera, exposto ao
     *  app de câmera pela URI do ImageProvider com concessão de
     *  leitura/escrita só para ele. A foto volta como anexo pelo
     *  mesmo callback do seletor de arquivos. */
    private void launchChatCamera() throws Exception {
        File dir = new File(getFilesDir(), "camera");
        if (!dir.exists()) dir.mkdirs();
        String name = "foto-" + new java.text.SimpleDateFormat("yyyyMMdd-HHmmss",
                java.util.Locale.ROOT).format(new java.util.Date()) + ".jpg";
        pendingCameraFile = new File(dir, name);
        pendingCameraUri = Uri.parse("content://zone.best.constelacao.images/camera/"
                + Uri.encode(name));
        Intent i = new Intent(MediaStore.ACTION_IMAGE_CAPTURE);
        i.putExtra(MediaStore.EXTRA_OUTPUT, pendingCameraUri);
        i.setClipData(ClipData.newUri(getContentResolver(), "foto", pendingCameraUri));
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
        java.util.List<android.content.pm.ResolveInfo> apps = getPackageManager()
                .queryIntentActivities(i, PackageManager.MATCH_DEFAULT_ONLY);
        if (apps.isEmpty())
            throw new IllegalStateException("nenhum app de câmera neste aparelho");
        for (android.content.pm.ResolveInfo app : apps) {
            grantUriPermission(app.activityInfo.packageName, pendingCameraUri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION
                            | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
        }
        startActivityForResult(i, TAKE_CHAT_PHOTO);
    }

    public class Bridge {
        @JavascriptInterface public String state() { return engine.stateJson(); }
        @JavascriptInterface public String startWorker(int gb) { return engine.startWorker(gb); }
        @JavascriptInterface public String discover() { return engine.discover(); }
        @JavascriptInterface public String pairWorker(String ip, String code) { return engine.pairWorker(ip, code); }
        @JavascriptInterface public String setRequirePairCode(boolean require) {
            return engine.setRequirePairCode(require);
        }
        @JavascriptInterface public String startCoordinator() { return engine.startCoordinator(); }
        @JavascriptInterface public String stopAll() { return engine.stopAll(); }
        @JavascriptInterface public String restartWeb() { return engine.restartWebServer(); }
        // Conectores: ferramentas locais + MCP na rede de casa.
        @JavascriptInterface public String setConnector(String id, boolean enabled) {
            return engine.setConnectorEnabled(id, enabled);
        }
        @JavascriptInterface public String addMcpServer(String name, String url) {
            return engine.addMcpServer(name, url);
        }
        @JavascriptInterface public String refreshMcp(String id) {
            return engine.refreshMcp(id);
        }
        @JavascriptInterface public String setMcpEnabled(String id, boolean enabled) {
            return engine.setMcpEnabled(id, enabled);
        }
        @JavascriptInterface public String removeMcp(String id) {
            return engine.removeMcp(id);
        }
        // Conector WhatsApp + bot (modo alternável).
        @JavascriptInterface public String setWhatsappEnabled(boolean on) {
            return engine.setWhatsappEnabled(on);
        }
        @JavascriptInterface public String whatsappConnect() { return engine.whatsappConnect(); }
        @JavascriptInterface public String whatsappDisconnect() { return engine.whatsappDisconnect(); }
        @JavascriptInterface public String whatsappLogout() { return engine.whatsappLogout(); }
        @JavascriptInterface public String setWhatsappBotMode(String mode) {
            return engine.setWhatsappBotMode(mode);
        }
        @JavascriptInterface public String setWhatsappChatMode(String jid, String mode) {
            return engine.setWhatsappChatMode(jid, mode);
        }
        @JavascriptInterface public String decideWhatsappBot(String id, boolean approved) {
            return engine.decideWhatsappBot(id, approved);
        }
        @JavascriptInterface public String stopWhatsappBot() { return engine.stopWhatsappBot(); }
        @JavascriptInterface public String refreshWhatsappChats() {
            return engine.refreshWhatsappChats();
        }
        @JavascriptInterface public String approveTool(String id, boolean approved) {
            return engine.decideToolApproval(id, approved) ? "ok"
                    : "Pedido de aprovação não encontrado (já decidido ou expirado).";
        }
        @JavascriptInterface public String copyText(final String text) {
            runOnUiThread(() -> {
                android.content.ClipboardManager cm = (android.content.ClipboardManager)
                        getSystemService(CLIPBOARD_SERVICE);
                if (cm != null) cm.setPrimaryClip(
                        android.content.ClipData.newPlainText("Constelação", text));
            });
            return "ok";
        }
        @JavascriptInterface public String requestBatteryUnrestricted() {
            if (engine.batteryUnrestricted()) return "ja-liberado";
            final String[] result = {"ok"};
            final java.util.concurrent.CountDownLatch done =
                    new java.util.concurrent.CountDownLatch(1);
            runOnUiThread(() -> {
                // Fluxo oficial do Android: diálogo de isenção da
                // otimização de bateria para este app, sem root.
                try {
                    Intent i = new Intent(
                            android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                            Uri.parse("package:" + getPackageName()));
                    startActivity(i);
                    engine.log("bateria: pedido de liberação da otimização aberto");
                } catch (Exception e1) {
                    try {
                        // Alguns fabricantes não têm o diálogo direto:
                        // cai para a lista de otimização de bateria.
                        startActivity(new Intent(
                                android.provider.Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
                        engine.log("bateria: aberta a lista de otimização do sistema");
                    } catch (Exception e2) {
                        try {
                            Intent i = new Intent(
                                    android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                    Uri.parse("package:" + getPackageName()));
                            startActivity(i);
                            engine.log("bateria: abertas as informações do app");
                        } catch (Exception e3) {
                            result[0] = "Não consegui abrir a tela de bateria deste aparelho. "
                                    + "Libere manualmente em Configurações → Apps → Constelação "
                                    + "→ Bateria → Sem restrições.";
                            engine.log("erro bateria: " + e3.getMessage());
                        }
                    }
                } finally {
                    done.countDown();
                }
            });
            try { done.await(2, java.util.concurrent.TimeUnit.SECONDS); }
            catch (InterruptedException ignored) {}
            return result[0];
        }
        // Voz falada offline embutida: Ouvir na resposta + automático.
        @JavascriptInterface public String setVoiceAuto(boolean on) {
            return engine.setVoiceAutoSpeak(on);
        }
        @JavascriptInterface public String speak(final String id, final String text) {
            return engine.speak(id, text, (vid, phase, error) -> {
                try {
                    org.json.JSONObject o = new org.json.JSONObject()
                            .put("id", vid).put("phase", phase)
                            .put("error", error == null ? "" : error);
                    final String js = "window.onVoiceEvent && window.onVoiceEvent("
                            + org.json.JSONObject.quote(o.toString()) + ")";
                    runOnUiThread(() -> web.evaluateJavascript(js, null));
                } catch (Exception ignored) {}
            });
        }
        @JavascriptInterface public String stopVoice() {
            engine.stopVoice();
            return "ok";
        }
        @JavascriptInterface public String setPerf(String threadsMode, int threads,
                                                   String backend, String gpuLayers) {
            return engine.setPerf(threadsMode, threads, backend, gpuLayers);
        }
        @JavascriptInterface public void pickModel() { pickFile(PICK_MODEL); }
        @JavascriptInterface public void pickImageModel() { pickFile(PICK_IMAGE_MODEL); }
        private void pickFile(int requestCode) {
            runOnUiThread(() -> {
                try {
                    Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                    i.setType("*/*");
                    i.addCategory(Intent.CATEGORY_OPENABLE);
                    startActivityForResult(i, requestCode);
                } catch (Exception e) {
                    engine.log("erro ao abrir o seletor de arquivos: " + e.getMessage());
                    new AlertDialog.Builder(MainActivity.this)
                            .setTitle("Constelação")
                            .setMessage("Não consegui abrir o seletor de arquivos "
                                    + "deste aparelho (" + e.getMessage() + ").")
                            .setPositiveButton("OK", null)
                            .show();
                }
            });
        }
        @JavascriptInterface public String downloadImageModel() { return engine.downloadImageModel(); }
        @JavascriptInterface public String cancelImageDownload() { return engine.cancelImageDownload(); }
        @JavascriptInterface public String generateImage(String prompt, String negative, String preset, int side) {
            return engine.generateImage(prompt, negative, preset, side);
        }
        @JavascriptInterface public String cancelImage() { return engine.cancelImage(); }
        @JavascriptInterface public String imageDataUri() { return engine.imageDataUri(); }
        @JavascriptInterface public String saveImage() { return saveGeneratedImage(); }
        @JavascriptInterface public String shareImage() { return shareGeneratedImage(); }
        /** Aba Chat do app: mesma conversa da página web, pelo caminho
         *  único do Engine (limpeza de mensagens e regras iguais).
         *  Pedaços chegam em window.onAppChatChunk(texto) e o fim em
         *  window.onAppChatDone(json) com tokens/s ou o erro. */
        @JavascriptInterface public String chatStream(final String messagesJson) {
            Executors.newSingleThreadExecutor().execute(() -> {
                try {
                    WebChatServer.CleanChat clean =
                            WebChatServer.cleanChatMessages(messagesJson);
                    double tps = engine.streamChat(clean.messages, clean.hasImages,
                            piece -> {
                                final String js = "window.onAppChatChunk && "
                                        + "window.onAppChatChunk("
                                        + org.json.JSONObject.quote(piece) + ")";
                                runOnUiThread(() -> web.evaluateJavascript(js, null));
                            },
                            event -> {
                                // Cartão de ferramenta/aprovação na conversa.
                                final String js = "window.onAppChatTool && "
                                        + "window.onAppChatTool("
                                        + org.json.JSONObject.quote(event.toString()) + ")";
                                runOnUiThread(() -> web.evaluateJavascript(js, null));
                            });
                    chatDone(true, tps, "");
                } catch (Exception e) {
                    chatDone(false, 0, e.getMessage() != null
                            ? e.getMessage() : "erro desconhecido no chat");
                }
            });
            return "ok";
        }
        private void chatDone(boolean ok, double tps, String error) {
            try {
                org.json.JSONObject o = new org.json.JSONObject()
                        .put("ok", ok).put("tps", tps).put("error", error);
                final String js = "window.onAppChatDone && window.onAppChatDone("
                        + org.json.JSONObject.quote(o.toString()) + ")";
                runOnUiThread(() -> web.evaluateJavascript(js, null));
            } catch (Exception ignored) {}
        }
        /** Anexo binário da aba Chat (vídeo/PDF/etc.): guarda em
         *  anexos/ pelo mesmo caminho da página web. O modelo não lê
         *  esse conteúdo — a conversa avisa. Devolve JSON. */
        /** Menu de anexos → Câmera: permissão pedida na hora. Devolve
         *  "ok" se já pode abrir a câmera; senão pede a permissão e o
         *  retorno chega em window.onCameraPermission(true/false). */
        @JavascriptInterface public String prepareCamera() {
            if (checkSelfPermission(Manifest.permission.CAMERA)
                    == PackageManager.PERMISSION_GRANTED) return "ok";
            runOnUiThread(() -> requestPermissions(
                    new String[]{Manifest.permission.CAMERA}, CAMERA_PERMISSION));
            return "ask";
        }
        @JavascriptInterface public String saveChatAttachment(String name, String base64) {
            try {
                byte[] bytes = Base64.decode(base64, Base64.DEFAULT);
                return engine.saveAttachment(name, bytes, "aba Chat").toString();
            } catch (Exception e) {
                try {
                    return new org.json.JSONObject().put("ok", false)
                            .put("error", e.getMessage()).toString();
                } catch (Exception e2) {
                    return "{\"ok\":false,\"error\":\"erro ao guardar o anexo\"}";
                }
            }
        }
    }

    @Override protected void onResume() {
        super.onResume();
        // Voltando da tela de bateria do sistema (ou de qualquer outra),
        // atualiza o estado na hora em vez de esperar o ciclo da página.
        if (web != null) {
            try { web.evaluateJavascript("if (window.refresh) refresh();", null); }
            catch (Exception ignored) {}
        }
    }

    @Override protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == TAKE_CHAT_PHOTO) {
            Uri[] result = null;
            if (resultCode == RESULT_OK && pendingCameraFile != null
                    && pendingCameraFile.isFile() && pendingCameraFile.length() > 0) {
                result = new Uri[]{pendingCameraUri};
                engine.log("anexos: foto tirada pela câmera ("
                        + (pendingCameraFile.length() / 1024) + " KB)");
            } else if (pendingCameraFile != null && pendingCameraFile.isFile()
                    && pendingCameraFile.length() == 0) {
                pendingCameraFile.delete();
            }
            pendingCameraFile = null;
            pendingCameraUri = null;
            if (filePathCallback != null) {
                filePathCallback.onReceiveValue(result);
                filePathCallback = null;
            }
            return;
        }
        if (requestCode == PICK_CHAT_FILES) {
            // Anexos da aba Chat: um ou vários arquivos do seletor.
            Uri[] result = null;
            if (resultCode == RESULT_OK && data != null) {
                if (data.getClipData() != null) {
                    int n = data.getClipData().getItemCount();
                    result = new Uri[n];
                    for (int i = 0; i < n; i++)
                        result[i] = data.getClipData().getItemAt(i).getUri();
                } else if (data.getData() != null) {
                    result = new Uri[]{data.getData()};
                }
            }
            if (filePathCallback != null) {
                filePathCallback.onReceiveValue(result);
                filePathCallback = null;
            }
            return;
        }
        if ((requestCode != PICK_MODEL && requestCode != PICK_IMAGE_MODEL)
                || resultCode != RESULT_OK || data == null) return;
        Uri uri = data.getData();
        if (uri == null) return;
        boolean image = requestCode == PICK_IMAGE_MODEL;
        String name = image ? "modelo-imagem.gguf" : "modelo.gguf";
        try (Cursor c = getContentResolver().query(uri, null, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                int idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (idx >= 0 && c.getString(idx) != null) name = c.getString(idx);
            }
        } catch (Exception ignored) {}
        // Nome vindo do seletor nunca pode virar caminho.
        name = new File(name).getName();
        final String fname = name;
        if (image) {
            String low = fname.toLowerCase(java.util.Locale.ROOT);
            if (!(low.endsWith(".gguf") || low.endsWith(".safetensors") || low.endsWith(".ckpt"))) {
                engine.failModelCopy(
                        "escolha um modelo de imagem .gguf, .safetensors ou .ckpt", true);
                return;
            }
        }
        // Feedback imediato na tela: sem isso, clicar em Iniciar
        // cluster durante a cópia parecia não fazer nada.
        engine.beginModelCopy(fname, image);
        engine.log((image ? "imagem: copiando modelo " : "coordenador: copiando modelo ")
                + fname + " para o app…");
        Executors.newSingleThreadExecutor().execute(() -> {
            File out = null;
            try {
                File dir = new File(getFilesDir(), image ? "modelos-imagem" : "modelos");
                if (!dir.exists()) dir.mkdirs();
                out = new File(dir, fname);
                File part = new File(dir, fname + ".part");
                try (InputStream in = getContentResolver().openInputStream(uri);
                     FileOutputStream fos = new FileOutputStream(part)) {
                    if (in == null) throw new java.io.IOException("não consegui abrir o arquivo escolhido");
                    byte[] buf = new byte[1 << 20];
                    int n;
                    while ((n = in.read(buf)) > 0) fos.write(buf, 0, n);
                }
                if (image && part.length() < 100_000_000L) {
                    part.delete();
                    throw new java.io.IOException("arquivo pequeno demais para ser um modelo de imagem");
                }
                if (!image && !Engine.isGguf(part)) {
                    part.delete();
                    throw new java.io.IOException("este arquivo não é um modelo GGUF "
                            + "(assinatura GGUF não encontrada). Escolha o .gguf do modelo.");
                }
                if (out.exists()) out.delete();
                if (!part.renameTo(out)) throw new java.io.IOException("não consegui finalizar a cópia");
                if (image) engine.setImageModel(fname, out.getAbsolutePath());
                else {
                    String err = engine.setModel(fname, out.getAbsolutePath());
                    if (!"ok".equals(err)) throw new java.io.IOException(err);
                }
                engine.log((image ? "imagem: modelo pronto (" : "coordenador: modelo pronto (")
                        + (out.length() / 1048576) + " MB)");
            } catch (Exception e) {
                engine.failModelCopy(e.getMessage(), image);
                engine.log("erro ao copiar modelo: " + e.getMessage());
            }
        });
    }

    private String saveGeneratedImage() {
        File src = new File(engine.imageOutputPath());
        if (!src.isFile()) return "gere uma imagem primeiro";
        if (Build.VERSION.SDK_INT < 29
                && checkSelfPermission("android.permission.WRITE_EXTERNAL_STORAGE") != PackageManager.PERMISSION_GRANTED) {
            pendingSaveImage = true;
            runOnUiThread(() -> requestPermissions(
                    new String[]{"android.permission.WRITE_EXTERNAL_STORAGE"}, SAVE_PERMISSION));
            return "autorize salvar na galeria e toque em Salvar de novo";
        }
        try {
            String name = engine.imageOutputName();
            if (Build.VERSION.SDK_INT >= 29) {
                ContentValues values = new ContentValues();
                values.put(MediaStore.Images.Media.DISPLAY_NAME, name);
                values.put(MediaStore.Images.Media.MIME_TYPE, "image/png");
                values.put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/Constelação");
                values.put(MediaStore.Images.Media.IS_PENDING, 1);
                Uri uri = getContentResolver().insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values);
                if (uri == null) return "não consegui criar a imagem na galeria";
                try (InputStream in = new java.io.FileInputStream(src);
                     OutputStream out = getContentResolver().openOutputStream(uri)) {
                    if (out == null) throw new java.io.IOException("galeria não abriu para escrita");
                    byte[] buf = new byte[65536];
                    int n;
                    while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                }
                values.clear();
                values.put(MediaStore.Images.Media.IS_PENDING, 0);
                getContentResolver().update(uri, values, null, null);
            } else {
                File dir = new File(Environment.getExternalStoragePublicDirectory(
                        Environment.DIRECTORY_PICTURES), "Constelação");
                if (!dir.exists()) dir.mkdirs();
                File dst = new File(dir, name);
                try (InputStream in = new java.io.FileInputStream(src);
                     FileOutputStream out = new FileOutputStream(dst)) {
                    byte[] buf = new byte[65536];
                    int n;
                    while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                }
                sendBroadcast(new Intent(Intent.ACTION_MEDIA_SCANNER_SCAN_FILE, Uri.fromFile(dst)));
            }
            engine.log("imagem: salva na galeria (Pictures/Constelação)");
            return "ok";
        } catch (Exception e) {
            engine.log("erro imagem salvar: " + e.getMessage());
            return "Erro ao salvar: " + e.getMessage();
        }
    }

    private String shareGeneratedImage() {
        File src = new File(engine.imageOutputPath());
        if (!src.isFile()) return "gere uma imagem primeiro";
        Uri uri = Uri.parse("content://zone.best.constelacao.images/" + Uri.encode(src.getName()));
        Intent send = new Intent(Intent.ACTION_SEND);
        send.setType("image/png");
        send.putExtra(Intent.EXTRA_STREAM, uri);
        send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        runOnUiThread(() -> startActivity(Intent.createChooser(send, "Compartilhar imagem")));
        return "ok";
    }

    @Override public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == CAMERA_PERMISSION) {
            boolean granted = grantResults.length > 0
                    && grantResults[0] == PackageManager.PERMISSION_GRANTED;
            engine.log("anexos: permissão de câmera " + (granted ? "concedida" : "negada"));
            if (web != null) web.evaluateJavascript(
                    "window.onCameraPermission && window.onCameraPermission("
                            + granted + ")", null);
            return;
        }
        if (requestCode == SAVE_PERMISSION && pendingSaveImage) {
            pendingSaveImage = false;
            if (grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED)
                Executors.newSingleThreadExecutor().execute(this::saveGeneratedImage);
        }
    }
}
