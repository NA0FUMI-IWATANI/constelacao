package zone.best.constelacao;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Tokenizador SentencePiece BPE do MOSS-TTS-Nano em Java puro.
 *
 *  O tokenizer.model original tem 471 KB, metade disso é o
 *  precompiled_charsmap do normalizador nmt_nfkc. Para compactar o
 *  APK ao máximo, embutimos só o vocabulário exportado
 *  (assets/voz/vocab.txt: peças normais em ordem de id, a partir do
 *  id 271; ~99 KB crus, ~55 KB comprimidos no APK) e reproduzimos
 *  o algoritmo: normalização NFKC simplificada + merges BPE por
 *  menor id (= maior score; neste modelo score = -(id-271)) +
 *  byte fallback (ids 15..270). Conferido contra o sentencepiece
 *  oficial: 27/27 frases e 3000/3000 fuzz pt-BR idênticos; só
 *  diverge em Unicode exótico fora do português.
 *
 *  Sem BOS/EOS: os templates do prompt cercam os ids do texto. */
public final class MossTokenizer {
    private static final int FIRST_NORMAL_ID = 271;
    private static final int BYTE_ID_BASE = 15;
    // Símbolos user-defined do modelo (ids 4..14), do maior para o
    // menor para o longest-match. Texto do usuário passa antes pelo
    // PtBrNormalizer, que remove < > — literal de controle digitado
    // na resposta não vira token de controle.
    private static final String[] USER_DEFINED = {
            "<|vision_start|>", "<|vision_end|>", "<|audio_start|>",
            "<|audio_end|>", "<|vision_pad|>", "<|video_pad|>",
            "<|audio_pad|>", "<|im_start|>", "<|im_end|>",
            "</user_inst>", "<user_inst>"};
    private static final int[] USER_DEFINED_IDS = {
            10, 11, 6, 7, 8, 9, 12, 4, 5, 14, 13};

    private final Map<String, Integer> vocab = new HashMap<>(32768);

    /** vocabStream: uma peça normal por linha, em ordem de id
     *  (primeira linha = id 271). */
    public MossTokenizer(InputStream vocabStream) throws IOException {
        try (BufferedReader r = new BufferedReader(
                new InputStreamReader(vocabStream, StandardCharsets.UTF_8))) {
            String line;
            int id = FIRST_NORMAL_ID;
            while ((line = r.readLine()) != null) {
                if (!line.isEmpty()) vocab.put(line, id);
                id++;
            }
        }
        if (vocab.size() < 1000)
            throw new IOException("vocabulário da voz incompleto ("
                    + vocab.size() + " peças)");
    }

    public int vocabSize() { return vocab.size(); }

    /** Normalização simplificada do nmt_nfkc para texto limpo:
     *  NFKC, controles fora, espaços colapsados, prefixo ▁ e
     *  espaços escapados como ▁ (U+2581). */
    static String normalize(String text) {
        String t = Normalizer.normalize(text, Normalizer.Form.NFKC);
        StringBuilder out = new StringBuilder(t.length());
        for (int i = 0; i < t.length();) {
            int cp = t.codePointAt(i);
            i += Character.charCount(cp);
            if (cp == 0x200B || cp == 0x200C || cp == 0x200E || cp == 0x200F
                    || cp == 0xFEFF || cp == 0xFFFD) {
                out.append(' ');
            } else if (cp < 0x20 && cp != '\t' && cp != '\n' && cp != '\r'
                    && cp != '\f' && cp != 0) {
                // C0 descartado (tab/quebra/form-feed viram espaço abaixo)
            } else if (cp == 0x7F) {
                // DEL descartado
            } else if (cp == ' ' || cp == '\t' || cp == '\n' || cp == '\r'
                    || cp == '\f' || cp == 0x2028 || cp == 0x2029) {
                out.append(' ');
            } else {
                out.appendCodePoint(cp);
            }
        }
        String collapsed = out.toString().replaceAll(" +", " ").trim();
        if (collapsed.isEmpty()) return "";
        return "▁" + collapsed.replace(' ', '▁');
    }

    public int[] encode(String text) {
        String s = normalize(text == null ? "" : text);
        if (s.isEmpty()) return new int[0];
        List<Integer> ids = new ArrayList<>();
        int i = 0, bufStart = 0;
        while (i < s.length()) {
            int hit = -1;
            for (int u = 0; u < USER_DEFINED.length; u++) {
                if (s.startsWith(USER_DEFINED[u], i)) { hit = u; break; }
            }
            if (hit >= 0) {
                if (i > bufStart) bpe(s.substring(bufStart, i), ids);
                ids.add(USER_DEFINED_IDS[hit]);
                i += USER_DEFINED[hit].length();
                bufStart = i;
            } else {
                i += Character.charCount(s.codePointAt(i));
            }
        }
        if (bufStart < s.length()) bpe(s.substring(bufStart), ids);
        int[] out = new int[ids.size()];
        for (int k = 0; k < ids.size(); k++) out[k] = ids.get(k);
        return out;
    }

    private void bpe(String s, List<Integer> ids) {
        // Símbolos = code points (não chars UTF-16: emoji não pode
        // quebrar em surrogates antes do byte fallback).
        List<String> syms = new ArrayList<>();
        for (int i = 0; i < s.length();) {
            int cp = s.codePointAt(i);
            syms.add(new String(Character.toChars(cp)));
            i += Character.charCount(cp);
        }
        while (syms.size() > 1) {
            int bestId = Integer.MAX_VALUE, bestIdx = -1;
            for (int i = 0; i < syms.size() - 1; i++) {
                Integer id = vocab.get(syms.get(i) + syms.get(i + 1));
                if (id != null && id < bestId) {
                    bestId = id;
                    bestIdx = i;
                }
            }
            if (bestIdx < 0) break;
            syms.set(bestIdx, syms.get(bestIdx) + syms.get(bestIdx + 1));
            syms.remove(bestIdx + 1);
        }
        for (String sym : syms) {
            Integer id = vocab.get(sym);
            if (id != null) {
                ids.add(id);
            } else {
                for (byte b : sym.getBytes(StandardCharsets.UTF_8))
                    ids.add(BYTE_ID_BASE + (b & 0xFF));
            }
        }
    }
}
