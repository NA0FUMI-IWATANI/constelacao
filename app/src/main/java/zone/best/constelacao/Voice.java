package zone.best.constelacao;

import ai.onnxruntime.OnnxTensor;
import ai.onnxruntime.OnnxTensorLike;
import ai.onnxruntime.OnnxValue;
import ai.onnxruntime.OrtEnvironment;
import ai.onnxruntime.OrtSession;
import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioTrack;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.nio.IntBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.function.Consumer;
import java.util.function.IntSupplier;
import org.json.JSONArray;
import org.json.JSONObject;

/** Voz falada 100% offline embutida: MOSS-TTS-Nano (Apache-2.0)
 *  rodando no ONNX Runtime dentro do app, voz Adam. Motor e modelos
 *  quantizados vão dentro do APK (assets/voz) — nada baixa depois.
 *
 *  Na primeira utilização os arquivos são extraídos para a pasta
 *  interna do app (o ONNX Runtime precisa de arquivos de verdade
 *  para os pesos externos .data). A geração roda na CPU; a
 *  velocidade no celular só o teste dele confirma — a interface
 *  mostra o andamento e permite parar. */
public final class Voice {
    public interface Listener {
        /** phase: gerando | falando | fim | erro | parada */
        void onPhase(String id, String phase, String error);
    }

    private static final String ASSET_DIR = "voz";
    private static final int N_VQ = 16;
    private static final int ROW_WIDTH = N_VQ + 1;
    private static final int AUDIO_PAD = 1024;
    private static final int AUDIO_START = 6;
    private static final int AUDIO_END = 7;
    private static final int AUDIO_USER_SLOT = 8;
    private static final int AUDIO_ASSISTANT_SLOT = 9;
    private static final int CODEBOOK = 1024;
    private static final int MAX_FRAMES = 375;      // 375 × 80 ms = 30 s por trecho
    private static final int MAX_CHUNK_TOKENS = 75; // igual ao runtime oficial
    private static final int SAMPLE_RATE = 48000;

    private final Context ctx;
    private final Consumer<String> log;
    private final IntSupplier threads;

    private Boolean hasAssets;           // cache da checagem de assets
    private volatile String state = "pronta";
    private volatile boolean stopRequested = false;
    private volatile boolean busy = false;
    private volatile AudioTrack track;

    // Carregados uma vez, na primeira utilização.
    private MossTokenizer tokenizer;
    private int[] userPrefix, afterReference, assistantPrefix;
    private int[][] adamCodes;
    private OrtEnvironment env;
    private OrtSession prefill, decodeStep, localFrame, codecDecode;

    public Voice(Context ctx, Consumer<String> log, IntSupplier threads) {
        this.ctx = ctx.getApplicationContext();
        this.log = log;
        this.threads = threads;
    }

    public boolean hasEmbeddedAssets() {
        if (hasAssets == null) {
            try {
                String[] list = ctx.getAssets().list(ASSET_DIR);
                boolean ok = false;
                if (list != null) for (String f : list)
                    if (f.equals("voz.json")) ok = true;
                hasAssets = ok;
            } catch (Exception e) {
                hasAssets = false;
            }
        }
        return hasAssets;
    }

    public String stateLabel() {
        if (!hasEmbeddedAssets()) return "não embutida nesta versão";
        switch (state) {
            case "gerando": return "gerando voz na CPU deste aparelho…";
            case "falando": return "falando (Adam, offline)";
            case "erro": return "erro na última geração — toque em Ouvir para tentar de novo";
            default: return "pronta (Adam, 100% offline, dentro do app)";
        }
    }

    public boolean isBusy() { return busy; }

    /** Para a geração/reprodução atual (app e web). */
    public void stop() {
        stopRequested = true;
        AudioTrack t = track;
        if (t != null) {
            try { t.pause(); t.flush(); } catch (Exception ignored) {}
        }
    }

    /** Fala o texto no aparelho. Retorna "ok" ou o erro em português
     *  (nunca clique sem resposta). Tocar em Ouvir de novo para a
     *  fala anterior e começa a nova. */
    public String speakAsync(String id, String text, Listener listener) {
        if (!hasEmbeddedAssets())
            return "A voz falada não está embutida nesta versão do app.";
        final List<String> chunks;
        try {
            chunks = prepareChunks(text);
        } catch (Exception e) {
            return e.getMessage();
        }
        if (chunks.isEmpty())
            return "Não há texto para falar nesta resposta.";
        stop();
        Thread worker = new Thread(() -> speakChunks(id, chunks, listener),
                "constelacao-voz");
        worker.setDaemon(true);
        worker.start();
        return "ok";
    }

    /** Gera o WAV completo (interface web). Bloqueante; cancelável
     *  com stop(). Erros em português com próximo passo. */
    public byte[] synthesizeWav(String text) throws Exception {
        if (!hasEmbeddedAssets())
            throw new Exception("A voz falada não está embutida nesta versão do app.");
        List<String> chunks = prepareChunks(text);
        if (chunks.isEmpty())
            throw new Exception("Não há texto para falar nesta resposta.");
        synchronized (this) {
            if (busy) throw new Exception(
                    "A voz já está gerando outro áudio. Espere terminar ou toque em parar e tente de novo.");
            busy = true;
            stopRequested = false;
            state = "gerando";
        }
        try {
            ensureLoaded();
            ByteArrayOutputStream pcm = new ByteArrayOutputStream();
            Random random = new Random(System.nanoTime());
            for (String chunk : chunks) {
                if (stopRequested) throw new Exception("Geração de voz parada.");
                short[] samples = synthesizeChunk(chunk, random);
                ByteBuffer bb = ByteBuffer.allocate(samples.length * 2)
                        .order(ByteOrder.LITTLE_ENDIAN);
                bb.asShortBuffer().put(samples);
                pcm.write(bb.array());
            }
            state = "pronta";
            return wavBytes(pcm.toByteArray());
        } catch (Exception e) {
            state = stopRequested ? "pronta" : "erro";
            throw friendly(e);
        } finally {
            busy = false;
        }
    }

    // ---------- reprodução no aparelho (pipeline gerar → tocar) ----------

    private void speakChunks(String id, List<String> chunks, Listener listener) {
        // Espera a fala anterior soltar (stop() já foi chamado).
        long deadline = System.currentTimeMillis() + 15000;
        synchronized (this) {
            while (busy && System.currentTimeMillis() < deadline) {
                try { wait(100); } catch (InterruptedException e) { break; }
            }
            busy = true;
            stopRequested = false;
            state = "gerando";
        }
        listener.onPhase(id, "gerando", null);
        BlockingQueue<short[]> queue = new ArrayBlockingQueue<>(2);
        short[] endMarker = new short[0];
        Thread player = new Thread(() -> playQueue(id, queue, endMarker, listener),
                "constelacao-voz-play");
        player.setDaemon(true);
        try {
            ensureLoaded();
            player.start();
            Random random = new Random(System.nanoTime());
            for (String chunk : chunks) {
                if (stopRequested) break;
                short[] samples = synthesizeChunk(chunk, random);
                // Entrega para tocar enquanto gera o próximo trecho.
                while (!stopRequested && !queue.offer(samples, 200,
                        java.util.concurrent.TimeUnit.MILLISECONDS)) {
                    // fila cheia: o tocador está consumindo
                }
            }
        } catch (Exception e) {
            if (!stopRequested) {
                state = "erro";
                log.accept("voz: " + e);
                listener.onPhase(id, "erro", friendly(e).getMessage());
            }
        } finally {
            queue.offer(endMarker);
            try { player.join(30000); } catch (InterruptedException ignored) {}
            synchronized (this) {
                busy = false;
                if (!"erro".equals(state)) state = "pronta";
                notifyAll();
            }
            if (stopRequested) listener.onPhase(id, "parada", null);
            else if (!"erro".equals(state)) listener.onPhase(id, "fim", null);
        }
    }

    private void playQueue(String id, BlockingQueue<short[]> queue,
                           short[] endMarker, Listener listener) {
        AudioTrack t = null;
        boolean announced = false;
        try {
            int minBuf = AudioTrack.getMinBufferSize(SAMPLE_RATE,
                    AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT);
            t = new AudioTrack.Builder()
                    .setAudioAttributes(new AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build())
                    .setAudioFormat(new AudioFormat.Builder()
                            .setSampleRate(SAMPLE_RATE)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .build())
                    .setBufferSizeInBytes(Math.max(minBuf, SAMPLE_RATE)) // ~0,5 s
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .build();
            track = t;
            t.play();
            while (true) {
                short[] samples = queue.poll(500,
                        java.util.concurrent.TimeUnit.MILLISECONDS);
                if (samples == null) {
                    if (stopRequested) break;
                    continue;
                }
                if (samples == endMarker) break;
                if (!announced) {
                    announced = true;
                    state = "falando";
                    listener.onPhase(id, "falando", null);
                }
                int written = 0;
                while (written < samples.length && !stopRequested) {
                    int n = t.write(samples, written,
                            Math.min(samples.length - written, SAMPLE_RATE / 4));
                    if (n < 0) break;
                    written += n;
                }
                if (stopRequested) break;
            }
            if (!stopRequested) {
                // Espera o buffer drenar antes de declarar fim.
                long frames = t.getPlaybackHeadPosition();
                Thread.sleep(150);
                while (!stopRequested && t.getPlaybackHeadPosition() != frames) {
                    frames = t.getPlaybackHeadPosition();
                    Thread.sleep(150);
                }
            }
        } catch (Exception e) {
            log.accept("voz (reprodução): " + e);
        } finally {
            if (t != null) {
                try { t.stop(); } catch (Exception ignored) {}
                t.release();
                if (track == t) track = null;
            }
        }
    }

    // ---------- texto: normalizar, quebrar em trechos ----------

    /** Normalização pt-BR + trechos de até 75 tokens, espelhando o
     *  runtime oficial (capitaliza, garante pontuação final). */
    private List<String> prepareChunks(String text) throws Exception {
        ensureTokenizer();
        String spoken = PtBrNormalizer.forSpeech(text == null ? "" : text);
        List<String> sentences = new ArrayList<>();
        for (String s : spoken.split("(?<=[.!?…])\\s+")) {
            s = s.trim();
            if (!s.isEmpty()) sentences.add(s);
        }
        List<String> chunks = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        for (String sentence : sentences) {
            for (String piece : splitLong(sentence)) {
                String candidate = current.length() == 0 ? piece
                        : current + " " + piece;
                if (tokenizer.encode(prepare(candidate)).length <= MAX_CHUNK_TOKENS) {
                    current.setLength(0);
                    current.append(candidate);
                } else {
                    if (current.length() > 0) chunks.add(prepare(current.toString()));
                    current.setLength(0);
                    current.append(piece);
                }
            }
        }
        if (current.length() > 0) chunks.add(prepare(current.toString()));
        return chunks;
    }

    /** Frase longa demais: quebra por cláusulas e, se precisar,
     *  por palavras, sempre dentro do teto de tokens. */
    private List<String> splitLong(String sentence) {
        List<String> out = new ArrayList<>();
        if (tokenizer.encode(prepare(sentence)).length <= MAX_CHUNK_TOKENS) {
            out.add(sentence);
            return out;
        }
        StringBuilder current = new StringBuilder();
        for (String clause : sentence.split("(?<=[,;:])\\s+")) {
            String candidate = current.length() == 0 ? clause
                    : current + " " + clause;
            if (tokenizer.encode(prepare(candidate)).length <= MAX_CHUNK_TOKENS) {
                current.setLength(0);
                current.append(candidate);
            } else {
                if (current.length() > 0) out.add(current.toString());
                current.setLength(0);
                if (tokenizer.encode(prepare(clause)).length <= MAX_CHUNK_TOKENS) {
                    current.append(clause);
                } else {
                    StringBuilder words = new StringBuilder();
                    for (String word : clause.split("\\s+")) {
                        String cand = words.length() == 0 ? word : words + " " + word;
                        if (tokenizer.encode(prepare(cand)).length <= MAX_CHUNK_TOKENS) {
                            words.setLength(0);
                            words.append(cand);
                        } else {
                            if (words.length() > 0) out.add(words.toString());
                            words.setLength(0);
                            words.append(word);
                        }
                    }
                    if (words.length() > 0) current.append(words);
                }
            }
        }
        if (current.length() > 0) out.add(current.toString());
        return out;
    }

    /** Preparo do trecho igual ao runtime oficial: primeira letra
     *  maiúscula e pontuação final. */
    private static String prepare(String s) {
        s = s.trim().replaceAll("\\s+", " ");
        if (s.isEmpty()) return s;
        int first = s.codePointAt(0);
        if (Character.isLowerCase(first))
            s = new String(Character.toChars(Character.toUpperCase(first)))
                    + s.substring(Character.charCount(first));
        char last = s.charAt(s.length() - 1);
        if (Character.isLetterOrDigit(last)) s = s + ".";
        return s;
    }

    // ---------- carregamento (extração + sessões) ----------

    private synchronized void ensureTokenizer() throws Exception {
        if (tokenizer != null) return;
        try (InputStream in = ctx.getAssets().open(ASSET_DIR + "/vocab.txt")) {
            tokenizer = new MossTokenizer(in);
        }
    }

    private synchronized void ensureLoaded() throws Exception {
        ensureTokenizer();
        if (prefill != null) return;
        long started = System.currentTimeMillis();
        JSONObject meta;
        try (InputStream in = ctx.getAssets().open(ASSET_DIR + "/voz.json")) {
            meta = new JSONObject(new String(readAll(in), StandardCharsets.UTF_8));
        }
        userPrefix = jsonInts(meta.getJSONArray("user_prefix"));
        afterReference = jsonInts(meta.getJSONArray("after_reference"));
        assistantPrefix = jsonInts(meta.getJSONArray("assistant_prefix"));
        JSONArray codes = meta.getJSONArray("adam_codes");
        adamCodes = new int[codes.length()][];
        for (int i = 0; i < codes.length(); i++)
            adamCodes[i] = jsonInts(codes.getJSONArray(i));

        // Extrai os modelos para a pasta interna (pesos externos
        // .data precisam ser arquivos). Só na primeira vez ou se o
        // pacote mudar (nome da pasta leva o id do pacote).
        File dir = new File(ctx.getFilesDir(),
                "voz-" + meta.optString("pacote", "v1"));
        JSONArray files = meta.getJSONArray("arquivos");
        for (int i = 0; i < files.length(); i++) {
            JSONObject f = files.getJSONObject(i);
            String name = f.getString("nome");
            long size = f.getLong("tamanho");
            File dst = new File(dir, name);
            if (dst.isFile() && dst.length() == size) continue;
            dir.mkdirs();
            File tmp = new File(dir, name + ".tmp");
            try (InputStream in = ctx.getAssets().open(ASSET_DIR + "/" + name);
                 FileOutputStream out = new FileOutputStream(tmp)) {
                byte[] buf = new byte[1 << 16];
                int n;
                while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            }
            if (tmp.length() != size)
                throw new Exception("arquivo da voz incompleto: " + name);
            if (!tmp.renameTo(dst))
                throw new Exception("não consegui preparar o arquivo da voz: " + name);
        }

        env = OrtEnvironment.getEnvironment();
        int intra = Math.max(1, Math.min(6, threads.getAsInt()));
        OrtSession.SessionOptions opts = new OrtSession.SessionOptions();
        opts.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT);
        opts.setIntraOpNumThreads(intra);
        opts.setInterOpNumThreads(1);
        prefill = env.createSession(new File(dir, "prefill.onnx").getAbsolutePath(), opts);
        decodeStep = env.createSession(new File(dir, "decode_step.onnx").getAbsolutePath(), opts);
        localFrame = env.createSession(new File(dir, "local_fixed_sampled_frame.onnx").getAbsolutePath(), opts);
        codecDecode = env.createSession(new File(dir, "codec_decode_full.onnx").getAbsolutePath(), opts);
        log.accept("voz: motor carregado em "
                + (System.currentTimeMillis() - started) + " ms ("
                + intra + " threads)");
    }

    // ---------- inferência (espelha o exemplo oficial Android) ----------

    private short[] synthesizeChunk(String chunk, Random random) throws Exception {
        int[] textIds = tokenizer.encode(chunk);
        if (textIds.length == 0) return new short[0];
        List<int[]> rows = buildRows(textIds);
        int seqLen = rows.size();
        int[] flat = new int[seqLen * ROW_WIDTH];
        for (int i = 0; i < seqLen; i++)
            System.arraycopy(rows.get(i), 0, flat, i * ROW_WIDTH, ROW_WIDTH);
        int[] mask = new int[seqLen];
        java.util.Arrays.fill(mask, 1);

        OrtSession.Result past;
        OnnxTensor globalHidden;
        try (OnnxTensor inputIds = OnnxTensor.createTensor(env,
                     IntBuffer.wrap(flat), new long[]{1, seqLen, ROW_WIDTH});
             OnnxTensor attention = OnnxTensor.createTensor(env,
                     IntBuffer.wrap(mask), new long[]{1, seqLen})) {
            past = prefill.run(mapOf("input_ids", inputIds,
                    "attention_mask", attention));
            globalHidden = lastHidden(tensor(past, "global_hidden"));
        }

        List<int[]> frames = new ArrayList<>();
        List<HashSet<Integer>> seen = new ArrayList<>();
        for (int i = 0; i < N_VQ; i++) seen.add(new HashSet<>());
        int pastValidLengths = seqLen;
        try {
            for (int step = 0; step < MAX_FRAMES; step++) {
                if (stopRequested) break;
                FrameResult fr = runLocalFrame(globalHidden, seen, random);
                if (!fr.shouldContinue) break;
                int[] audioRow = new int[ROW_WIDTH];
                audioRow[0] = AUDIO_ASSISTANT_SLOT;
                for (int q = 0; q < N_VQ; q++) {
                    audioRow[q + 1] = fr.frame[q];
                    seen.get(q).add(fr.frame[q]);
                }
                frames.add(fr.frame);
                Map<String, OnnxTensorLike> feeds = new LinkedHashMap<>();
                OnnxTensor inputIds = OnnxTensor.createTensor(env,
                        IntBuffer.wrap(audioRow), new long[]{1, 1, ROW_WIDTH});
                OnnxTensor pastLen = OnnxTensor.createTensor(env,
                        IntBuffer.wrap(new int[]{pastValidLengths}), new long[]{1});
                feeds.put("input_ids", inputIds);
                feeds.put("past_valid_lengths", pastLen);
                for (int layer = 0; layer < 12; layer++) {
                    feeds.put("past_key_" + layer,
                            tensor(past, "present_key_" + layer));
                    feeds.put("past_value_" + layer,
                            tensor(past, "present_value_" + layer));
                }
                OrtSession.Result out = decodeStep.run(feeds);
                OnnxTensor nextHidden = lastHidden(tensor(out, "global_hidden"));
                inputIds.close();
                pastLen.close();
                globalHidden.close();
                past.close();
                past = out;
                globalHidden = nextHidden;
                pastValidLengths++;
            }
        } finally {
            globalHidden.close();
            past.close();
        }
        if (frames.isEmpty()) {
            if (stopRequested) return new short[0];
            throw new Exception("o modelo de voz não gerou áudio para este trecho");
        }
        return decodeFrames(frames);
    }

    private List<int[]> buildRows(int[] textIds) {
        List<int[]> rows = new ArrayList<>();
        for (int t : userPrefix) rows.add(textRow(t));
        rows.add(textRow(AUDIO_START));
        for (int[] codeRow : adamCodes) {
            int[] row = new int[ROW_WIDTH];
            row[0] = AUDIO_USER_SLOT;
            for (int q = 0; q < N_VQ; q++)
                row[q + 1] = q < codeRow.length ? codeRow[q] : AUDIO_PAD;
            rows.add(row);
        }
        rows.add(textRow(AUDIO_END));
        for (int t : afterReference) rows.add(textRow(t));
        for (int t : textIds) rows.add(textRow(t));
        for (int t : assistantPrefix) rows.add(textRow(t));
        rows.add(textRow(AUDIO_START));
        return rows;
    }

    private static int[] textRow(int token) {
        int[] row = new int[ROW_WIDTH];
        row[0] = token;
        for (int i = 1; i < ROW_WIDTH; i++) row[i] = AUDIO_PAD;
        return row;
    }

    private static final class FrameResult {
        boolean shouldContinue;
        int[] frame;
    }

    private FrameResult runLocalFrame(OnnxTensor globalHidden,
                                      List<HashSet<Integer>> seen,
                                      Random random) throws Exception {
        int[] seenMask = new int[N_VQ * CODEBOOK];
        for (int q = 0; q < N_VQ; q++)
            for (int token : seen.get(q))
                if (token >= 0 && token < CODEBOOK)
                    seenMask[q * CODEBOOK + token] = 1;
        float[] assistantRandom = {clampUnit(random.nextDouble())};
        float[] audioRandom = new float[N_VQ];
        for (int i = 0; i < N_VQ; i++) audioRandom[i] = clampUnit(random.nextDouble());
        try (OnnxTensor seenT = OnnxTensor.createTensor(env,
                     IntBuffer.wrap(seenMask), new long[]{1, N_VQ, CODEBOOK});
             OnnxTensor assistantT = OnnxTensor.createTensor(env,
                     FloatBuffer.wrap(assistantRandom), new long[]{1});
             OnnxTensor audioT = OnnxTensor.createTensor(env,
                     FloatBuffer.wrap(audioRandom), new long[]{1, N_VQ});
             OrtSession.Result out = localFrame.run(mapOf(
                     "global_hidden", globalHidden,
                     "repetition_seen_mask", seenT,
                     "assistant_random_u", assistantT,
                     "audio_random_u", audioT))) {
            FrameResult fr = new FrameResult();
            fr.shouldContinue = scalarInt(tensor(out, "should_continue")) > 0;
            fr.frame = flattenInts(tensor(out, "frame_token_ids").getValue());
            if (fr.frame.length < N_VQ)
                throw new Exception("quadro de áudio incompleto do modelo de voz");
            return fr;
        }
    }

    private short[] decodeFrames(List<int[]> frames) throws Exception {
        int numFrames = frames.size();
        int[] flat = new int[numFrames * N_VQ];
        for (int i = 0; i < numFrames; i++)
            System.arraycopy(frames.get(i), 0, flat, i * N_VQ, N_VQ);
        try (OnnxTensor codes = OnnxTensor.createTensor(env,
                     IntBuffer.wrap(flat), new long[]{1, numFrames, N_VQ});
             OnnxTensor lengths = OnnxTensor.createTensor(env,
                     IntBuffer.wrap(new int[]{numFrames}), new long[]{1});
             OrtSession.Result out = codecDecode.run(mapOf(
                     "audio_codes", codes, "audio_code_lengths", lengths))) {
            Object audio = tensor(out, "audio").getValue();
            Object[] batch = (Object[]) audio;
            Object[] channels = (Object[]) batch[0];
            int reported = scalarInt(tensor(out, "audio_lengths"));
            int length = reported;
            for (Object ch : channels)
                length = Math.min(length, ((float[]) ch).length);
            short[] pcm = new short[Math.max(0, length)];
            for (int i = 0; i < pcm.length; i++) {
                double sum = 0;
                for (Object ch : channels) sum += ((float[]) ch)[i];
                double mono = sum / channels.length;
                pcm[i] = (short) (Math.max(-1, Math.min(1, mono)) * 32767);
            }
            return pcm;
        }
    }

    // ---------- utilidades ----------

    private static float clampUnit(double d) {
        return (float) Math.max(1e-6, Math.min(1 - 1e-6, d));
    }

    private static Map<String, OnnxTensorLike> mapOf(Object... kv) {
        Map<String, OnnxTensorLike> map = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2)
            map.put((String) kv[i], (OnnxTensorLike) kv[i + 1]);
        return map;
    }

    private static OnnxTensor tensor(OrtSession.Result result, String name)
            throws Exception {
        OnnxValue v = result.get(name).orElseThrow(
                () -> new Exception("saída ausente do modelo de voz: " + name));
        return (OnnxTensor) v;
    }

    /** Última posição do global_hidden como tensor [1, hidden]. */
    private OnnxTensor lastHidden(OnnxTensor tensor) throws Exception {
        long[] shape = tensor.getInfo().getShape();
        float[] hidden;
        if (shape.length == 2) {
            hidden = ((float[][]) tensor.getValue())[0];
        } else if (shape.length == 3) {
            float[][][] v = (float[][][]) tensor.getValue();
            hidden = v[0][v[0].length - 1];
        } else {
            throw new Exception("global_hidden inesperado (rank " + shape.length + ")");
        }
        return OnnxTensor.createTensor(env,
                FloatBuffer.wrap(hidden.clone()), new long[]{1, hidden.length});
    }

    private static int scalarInt(OnnxTensor tensor) throws Exception {
        int[] values = flattenInts(tensor.getValue());
        if (values.length == 0)
            throw new Exception("saída vazia do modelo de voz");
        return values[0];
    }

    private static int[] flattenInts(Object raw) {
        List<Integer> values = new ArrayList<>();
        flattenInto(raw, values);
        int[] out = new int[values.size()];
        for (int i = 0; i < out.length; i++) out[i] = values.get(i);
        return out;
    }

    private static void flattenInto(Object raw, List<Integer> values) {
        if (raw instanceof Number) {
            values.add(((Number) raw).intValue());
        } else if (raw instanceof int[]) {
            for (int v : (int[]) raw) values.add(v);
        } else if (raw instanceof long[]) {
            for (long v : (long[]) raw) values.add((int) v);
        } else if (raw instanceof Object[]) {
            for (Object v : (Object[]) raw) flattenInto(v, values);
        }
    }

    private static int[] jsonInts(JSONArray arr) {
        int[] out = new int[arr.length()];
        for (int i = 0; i < out.length; i++) out[i] = arr.optInt(i);
        return out;
    }

    private static byte[] readAll(InputStream in) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        return out.toByteArray();
    }

    private static byte[] wavBytes(byte[] pcm) {
        ByteBuffer buffer = ByteBuffer.allocate(44 + pcm.length)
                .order(ByteOrder.LITTLE_ENDIAN);
        buffer.put("RIFF".getBytes(StandardCharsets.US_ASCII));
        buffer.putInt(36 + pcm.length);
        buffer.put("WAVE".getBytes(StandardCharsets.US_ASCII));
        buffer.put("fmt ".getBytes(StandardCharsets.US_ASCII));
        buffer.putInt(16);
        buffer.putShort((short) 1);
        buffer.putShort((short) 1);
        buffer.putInt(SAMPLE_RATE);
        buffer.putInt(SAMPLE_RATE * 2);
        buffer.putShort((short) 2);
        buffer.putShort((short) 16);
        buffer.put("data".getBytes(StandardCharsets.US_ASCII));
        buffer.putInt(pcm.length);
        buffer.put(pcm);
        return buffer.array();
    }

    private static Exception friendly(Exception e) {
        String msg = e.getMessage();
        if (msg != null && (msg.contains("parada") || msg.contains("Não há")
                || msg.contains("já está gerando") || msg.contains("não está embutida")))
            return e;
        // A interface já prefixa "Não consegui gerar a voz:" e dá o
        // próximo passo; aqui vai só o detalhe.
        return new Exception(msg == null || msg.isEmpty()
                ? "erro desconhecido no motor de voz" : msg);
    }
}
