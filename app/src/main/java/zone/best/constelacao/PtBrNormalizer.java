package zone.best.constelacao;

import java.text.Normalizer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Normalização de texto em português brasileiro para a voz falada
 *  (MOSS-TTS-Nano). O normalizador do projeto original só cobre
 *  chinês/inglês e manglaria o português, então números, datas,
 *  horas, dinheiro e símbolos viram palavras aqui, antes de
 *  tokenizar. Também limpa markdown/emoji/links da resposta do
 *  modelo, que não devem ser lidos em voz alta. */
public final class PtBrNormalizer {
    private PtBrNormalizer() {}

    private static final String[] UNITS = {
            "zero", "um", "dois", "três", "quatro", "cinco", "seis",
            "sete", "oito", "nove", "dez", "onze", "doze", "treze",
            "quatorze", "quinze", "dezesseis", "dezessete", "dezoito",
            "dezenove"};
    private static final String[] TENS = {
            "", "", "vinte", "trinta", "quarenta", "cinquenta",
            "sessenta", "setenta", "oitenta", "noventa"};
    private static final String[] HUNDREDS = {
            "", "cento", "duzentos", "trezentos", "quatrocentos",
            "quinhentos", "seiscentos", "setecentos", "oitocentos",
            "novecentos"};
    private static final String[] MONTHS = {
            "janeiro", "fevereiro", "março", "abril", "maio", "junho",
            "julho", "agosto", "setembro", "outubro", "novembro",
            "dezembro"};
    private static final String[] ORDINAL_M = {
            "", "primeiro", "segundo", "terceiro", "quarto", "quinto",
            "sexto", "sétimo", "oitavo", "nono", "décimo"};
    private static final String[] ORDINAL_F = {
            "", "primeira", "segunda", "terceira", "quarta", "quinta",
            "sexta", "sétima", "oitava", "nona", "décima"};

    /** Número inteiro por extenso (0 até bilhões); fora disso,
     *  dígito a dígito. */
    public static String numberWords(long n) {
        if (n < 0) return "menos " + numberWords(-n);
        if (n < 20) return UNITS[(int) n];
        if (n < 100) {
            long r = n % 10;
            return TENS[(int) (n / 10)] + (r > 0 ? " e " + UNITS[(int) r] : "");
        }
        if (n == 100) return "cem";
        if (n < 1000) {
            long r = n % 100;
            return HUNDREDS[(int) (n / 100)] + (r > 0 ? " e " + numberWords(r) : "");
        }
        if (n < 1000000) {
            long mil = n / 1000, r = n % 1000;
            String head = mil == 1 ? "mil" : numberWords(mil) + " mil";
            if (r == 0) return head;
            // "mil e cem" / "mil duzentos": e antes de centena redonda
            // ou dezena/unidade; sem e antes de cento e poucos.
            return head + (r < 100 || r % 100 == 0 ? " e " : " ") + numberWords(r);
        }
        if (n < 1000000000L) {
            long mi = n / 1000000, r = n % 1000000;
            String head = mi == 1 ? "um milhão" : numberWords(mi) + " milhões";
            if (r == 0) return head;
            return head + (r < 1000 ? " e " : ", ") + numberWords(r);
        }
        if (n < 1000000000000L) {
            long bi = n / 1000000000L, r = n % 1000000000L;
            String head = bi == 1 ? "um bilhão" : numberWords(bi) + " bilhões";
            if (r == 0) return head;
            return head + (r < 1000 ? " e " : ", ") + numberWords(r);
        }
        StringBuilder sb = new StringBuilder();
        for (char c : String.valueOf(n).toCharArray()) {
            if (sb.length() > 0) sb.append(' ');
            sb.append(UNITS[c - '0']);
        }
        return sb.toString();
    }

    private static String digitsWords(String digits) {
        StringBuilder sb = new StringBuilder();
        for (char c : digits.toCharArray()) {
            if (c < '0' || c > '9') continue;
            if (sb.length() > 0) sb.append(' ');
            sb.append(UNITS[c - '0']);
        }
        return sb.toString();
    }

    private static long parseLongSafe(String s) {
        try { return Long.parseLong(s); } catch (Exception e) { return -1; }
    }

    /** Texto da resposta -> texto falável em pt-BR. */
    public static String forSpeech(String raw) {
        if (raw == null) return "";
        String t = raw;

        // Blocos de código não se leem: vira aviso curto.
        t = t.replaceAll("(?s)```.*?```", " trecho de código omitido. ");
        t = t.replaceAll("(?s)~~~.*?~~~", " trecho de código omitido. ");
        // Imagens markdown somem; links viram só o texto visível.
        t = t.replaceAll("!\\[[^\\]]*\\]\\([^)]*\\)", " ");
        t = t.replaceAll("\\[([^\\]]+)\\]\\([^)]*\\)", "$1");
        // URLs soltas e e-mails não se leem letra a letra.
        t = t.replaceAll("https?://\\S+", " link ");
        t = t.replaceAll("www\\.\\S+", " link ");
        t = t.replaceAll("[\\w.+-]+@[\\w-]+\\.[\\w.]+", " e-mail ");
        // Markdown de ênfase/título/citação/lista/tabela.
        t = t.replaceAll("(?m)^\\s{0,3}#{1,6}\\s*", "");
        t = t.replaceAll("(?m)^\\s*>\\s?", "");
        t = t.replaceAll("(?m)^\\s*[-*+]\\s+", "");
        t = t.replaceAll("(?m)^\\s*\\|?[-: |]+\\|?\\s*$", " ");
        t = t.replace('|', ',');
        t = t.replaceAll("\\*\\*([^*]+)\\*\\*", "$1");
        t = t.replaceAll("__([^_]+)__", "$1");
        t = t.replaceAll("\\*([^*\\n]+)\\*", "$1");
        t = t.replaceAll("`([^`\\n]+)`", "$1");
        t = t.replaceAll("~~([^~]+)~~", "$1");
        // °C vira marcador antes da limpeza de símbolos: o ° é da
        // categoria So e seria removido junto com os emoji.
        t = t.replace("°C", "\u0001C").replace("°", "\u0001");
        // Emoji e símbolos decorativos fora (mantém acentos latinos).
        t = t.replaceAll("[\\p{So}\\p{Sk}\\uFE0F\\u200D]", " ");
        t = Normalizer.normalize(t, Normalizer.Form.NFC);

        // Datas dd/mm/aaaa e dd/mm (antes de fração/divisão).
        t = replaceAll(t, Pattern.compile("\\b(\\d{1,2})/(\\d{1,2})/(\\d{4})\\b"), m -> {
            int d = Integer.parseInt(m.group(1)), mo = Integer.parseInt(m.group(2));
            long y = parseLongSafe(m.group(3));
            if (d < 1 || d > 31 || mo < 1 || mo > 12) return m.group();
            return numberWords(d) + " de " + MONTHS[mo - 1] + " de " + yearWords(y);
        });
        t = replaceAll(t, Pattern.compile("\\b(\\d{1,2})/(\\d{1,2})\\b"), m -> {
            int d = Integer.parseInt(m.group(1)), mo = Integer.parseInt(m.group(2));
            if (d < 1 || d > 31 || mo < 1 || mo > 12) return m.group();
            return numberWords(d) + " de " + MONTHS[mo - 1];
        });
        // Horas: 14h30, 14:30, 9h.
        t = replaceAll(t, Pattern.compile("\\b(\\d{1,2})h(\\d{2})\\b"), m -> {
            int h = Integer.parseInt(m.group(1)), min = Integer.parseInt(m.group(2));
            if (h > 23 || min > 59) return m.group();
            return hourWords(h, min);
        });
        t = replaceAll(t, Pattern.compile("\\b(\\d{1,2}):(\\d{2})(?::(\\d{2}))?\\b"), m -> {
            int h = Integer.parseInt(m.group(1)), min = Integer.parseInt(m.group(2));
            if (h > 23 || min > 59) return m.group();
            String s = hourWords(h, min);
            if (m.group(3) != null) {
                int sec = Integer.parseInt(m.group(3));
                if (sec <= 59 && sec > 0)
                    s += " e " + numberWords(sec) + (sec == 1 ? " segundo" : " segundos");
            }
            return s;
        });
        t = replaceAll(t, Pattern.compile("\\b(\\d{1,2})h\\b"), m -> {
            int h = Integer.parseInt(m.group(1));
            if (h > 23) return m.group();
            return hourWords(h, 0);
        });
        // Dinheiro: R$ 1.234,56 / R$ 50 / US$ 10.
        t = replaceAll(t, Pattern.compile("(R\\$|US\\$)\\s*(\\d{1,3}(?:\\.\\d{3})*|\\d+)(?:,(\\d{1,2}))?"), m -> {
            boolean real = m.group(1).equals("R$");
            long v = parseLongSafe(m.group(2).replace(".", ""));
            if (v < 0) return m.group();
            String unit = real ? (v == 1 ? "real" : "reais")
                    : (v == 1 ? "dólar" : "dólares");
            String s = numberWords(v) + " " + unit;
            if (m.group(3) != null) {
                String cents = (m.group(3) + "0").substring(0, 2);
                long c = parseLongSafe(cents);
                if (c > 0)
                    s += " e " + numberWords(c) + (real
                            ? (c == 1 ? " centavo" : " centavos")
                            : (c == 1 ? " cent" : " cents"));
            }
            return s;
        });
        // Porcentagem.
        t = replaceAll(t, Pattern.compile("(\\d+(?:,\\d+)?)\\s*%"), m ->
                decimalWords(m.group(1)) + " por cento");
        // Ordinais 1º 2ª (até décimo por extenso; acima, cardinal).
        t = replaceAll(t, Pattern.compile("\\b(\\d{1,2})([ºª])"), m -> {
            int n = Integer.parseInt(m.group(1));
            boolean fem = m.group(2).equals("ª");
            if (n >= 1 && n <= 10) return fem ? ORDINAL_F[n] : ORDINAL_M[n];
            return numberWords(n);
        });
        // Temperatura e unidades comuns.
        t = replaceAll(t, Pattern.compile("(-?\\d+(?:,\\d+)?)\\s*\u0001C\\b"), m ->
                signedDecimalWords(m.group(1)) + " graus Celsius");
        t = t.replace("\u0001", " graus ");
        t = replaceAll(t, Pattern.compile("(\\d+(?:,\\d+)?)\\s*tokens/s\\b"), m ->
                decimalWords(m.group(1)) + " tokens por segundo");
        t = replaceAll(t, Pattern.compile("(\\d+(?:,\\d+)?)\\s*km/h\\b"), m ->
                decimalWords(m.group(1)) + " quilômetros por hora");
        t = replaceAll(t, Pattern.compile("(\\d+(?:,\\d+)?)\\s*(GB|MB|KB|TB)\\b"), m -> {
            String u = m.group(2);
            String unit = u.equals("GB") ? "gigabytes" : u.equals("MB") ? "megabytes"
                    : u.equals("KB") ? "kilobytes" : "terabytes";
            return decimalWords(m.group(1)) + " " + unit;
        });
        t = replaceAll(t, Pattern.compile("(\\d+(?:,\\d+)?)\\s*(km|cm|mm|kg|mg)\\b"), m -> {
            String u = m.group(2);
            String unit = u.equals("km") ? "quilômetros" : u.equals("cm") ? "centímetros"
                    : u.equals("mm") ? "milímetros" : u.equals("kg") ? "quilos" : "miligramas";
            return decimalWords(m.group(1)) + " " + unit;
        });
        // Frações simples restantes (1/2, 3/4...).
        t = replaceAll(t, Pattern.compile("\\b(\\d{1,2})/(\\d{1,2})\\b"), m -> {
            long a = parseLongSafe(m.group(1)), b = parseLongSafe(m.group(2));
            if (b == 0) return m.group();
            if (a == 1 && b == 2) return "meio";
            String den = b == 2 ? "meios" : b == 3 ? "terços" : b == 4 ? "quartos"
                    : b == 5 ? "quintos" : "sobre " + numberWords(b);
            return numberWords(a) + " " + den;
        });
        // Milhares com ponto: 1.234.567 e decimais com vírgula.
        t = replaceAll(t, Pattern.compile("\\b\\d{1,3}(?:\\.\\d{3})+(?:,\\d+)?\\b"), m ->
                decimalWords(m.group().replace(".", "")));
        t = replaceAll(t, Pattern.compile("-?\\b\\d+,\\d+\\b"), m ->
                signedDecimalWords(m.group()));
        // Inteiros restantes (com sinal quando colado).
        t = replaceAll(t, Pattern.compile("(?<![\\w])-\\d+\\b"), m ->
                "menos " + numberWords(parseLongSafe(m.group().substring(1))));
        t = replaceAll(t, Pattern.compile("\\b\\d+\\b"), m -> {
            String g = m.group();
            // Sequência longa (telefone/código): dígito a dígito.
            if (g.length() > 9) return digitsWords(g);
            return numberWords(parseLongSafe(g));
        });
        // Símbolos matemáticos e abreviações frequentes.
        t = t.replaceAll("\\s*\\+\\s*", " mais ");
        t = t.replaceAll("\\s*=\\s*", " igual a ");
        t = t.replace("×", " vezes ");
        t = t.replaceAll("\\betc\\.", "etcétera");
        t = t.replaceAll("\\bex\\.", "exemplo");
        t = t.replaceAll("\\bSr\\.", "senhor");
        t = t.replaceAll("\\bSra\\.", "senhora");
        t = t.replaceAll("\\bDr\\.", "doutor");
        t = t.replaceAll("\\bDra\\.", "doutora");
        t = t.replace("&", " e ");
        t = t.replaceAll("[#<>\\\\^~`]", " ");
        // Espaços e pontuação órfã.
        t = t.replaceAll("[ \\t]+", " ");
        t = t.replaceAll("\\s+([,.!?;:])", "$1");
        t = t.replaceAll("([,.!?;:]){2,}", "$1");
        t = t.replaceAll("\\n{2,}", ". ");
        t = t.replace('\n', ' ');
        t = t.replaceAll("\\s+", " ").trim();
        return t;
    }

    private static String yearWords(long y) {
        // 2026 -> "dois mil e vinte e seis" (numberWords já faz isso).
        return numberWords(y);
    }

    private static String hourWords(int h, int min) {
        String s = numberWords(h) + (h == 1 ? " hora" : " horas");
        if (min > 0)
            s += " e " + numberWords(min) + (min == 1 ? " minuto" : " minutos");
        return s;
    }

    /** "1234,56" -> "mil duzentos e trinta e quatro vírgula
     *  cinquenta e seis"; parte fracionária curta lê como número,
     *  longa (3+ dígitos) dígito a dígito. */
    static String decimalWords(String s) {
        int comma = s.indexOf(',');
        if (comma < 0) return numberWords(parseLongSafe(s));
        long whole = parseLongSafe(s.substring(0, comma));
        String frac = s.substring(comma + 1);
        String f = frac.length() <= 2
                ? numberWords(parseLongSafe(frac))
                : digitsWords(frac);
        return numberWords(whole) + " vírgula " + f;
    }

    private static String signedDecimalWords(String s) {
        if (s.startsWith("-")) return "menos " + decimalWords(s.substring(1));
        return decimalWords(s);
    }

    private interface Replacer { String apply(Matcher m); }

    private static String replaceAll(String t, Pattern p, Replacer r) {
        Matcher m = p.matcher(t);
        StringBuffer sb = new StringBuffer();
        while (m.find()) {
            String rep;
            try { rep = r.apply(m); } catch (Exception e) { rep = m.group(); }
            m.appendReplacement(sb, Matcher.quoteReplacement(rep));
        }
        m.appendTail(sb);
        return sb.toString();
    }
}
