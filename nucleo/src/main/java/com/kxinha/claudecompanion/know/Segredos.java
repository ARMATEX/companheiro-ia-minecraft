package com.kxinha.claudecompanion.know;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** What read_config must not show: values of keys named like a secret, and the companion's own config. Pure. */
public final class Segredos {
    private Segredos() {}

    static final String OCULTO = "<hidden>";
    private static final String NOME = "[\\w.\\-]*(?:token|secret|segredo|passw(?:or)?d|passphrase|senha|credential|webhook|"
            + "(?:api|private|access|auth|encryption)[_\\-. ]?key)[\\w.\\-]*";
    /** key = value, "key": value, key: value, also several on one line; an unquoted value runs to , } ] or the end. */
    private static final Pattern PAR = Pattern.compile("((?<![\\w.\\-])[\"']?" + NOME + "[\"']?\\s*[=:]\\s*)"
            + "(\"\"\"|'''|\"(?:\\\\.|[^\"\\\\])*\"|'(?:\\\\.|[^'\\\\])*'|[\\[{]|[^,}\\]\\s][^,}\\]]*)?", Pattern.CASE_INSENSITIVE);
    /** YAML: the value is the more indented text of the next lines. */
    private static final Pattern BLOCO = Pattern.compile("[|>][+\\-\\d]*\\s*");

    /** The companion's own files: its settings are none of the model's business. */
    public static boolean doCompanheiro(String caminho) {
        String c = caminho.replace('\\', '/').toLowerCase(Locale.ROOT).replaceAll("[_\\-]", "");
        for (String parte : c.split("/")) if (parte.startsWith("claudecompanion")) return true;
        return false;
    }

    private static int recuo(String l) {
        int n = 0;
        while (n < l.length() && Character.isWhitespace(l.charAt(n))) n++;
        return n;
    }

    /** The same lines, in the same number, with the values of secret keys hidden (also lists and blocks over many lines). */
    public static List<String> esconder(List<String> linhas) {
        List<String> out = new ArrayList<>(linhas.size());
        String fecha = null; // a hidden value still open: the text that ends it, or "" while counting brackets
        int nivel = 0;
        int bloco = -1; // indentation of a YAML key whose value is on the next lines, -1 when none
        boolean itens = false; // that value may be a "- item" list, not more indented than the key
        for (String l : linhas) {
            if (bloco >= 0) {
                int r = recuo(l);
                if (l.isBlank() || r > bloco || itens && r == bloco && l.startsWith("-", r)) {
                    out.add("");
                    continue;
                }
                bloco = -1;
            }
            // In JSON other fields may follow on the line; anywhere else an unquoted value goes to the end of it.
            String s = l.strip();
            boolean json = !s.isEmpty() && "\"'{[}]".indexOf(s.charAt(0)) >= 0;
            StringBuilder o = new StringBuilder();
            int i = 0;
            while (i <= l.length()) {
                if (fecha != null) {
                    int fim = -1;
                    if (fecha.isEmpty()) {
                        for (int k = i; k < l.length() && fim < 0; k++) {
                            char c = l.charAt(k);
                            if (c == '"' || c == '\'') {
                                for (k++; k < l.length() && l.charAt(k) != c; k++) if (l.charAt(k) == '\\') k++;
                            } else if (c == '[' || c == '{') nivel++;
                            else if ((c == ']' || c == '}') && --nivel == 0) fim = k + 1;
                        }
                    } else {
                        int k = l.indexOf(fecha, i);
                        if (k >= 0) fim = k + fecha.length();
                    }
                    if (fim < 0) break;
                    fecha = null;
                    i = fim;
                }
                Matcher m = PAR.matcher(l);
                if (!m.find(i)) {
                    o.append(l, i, l.length());
                    break;
                }
                o.append(l, i, m.end(1)).append(OCULTO);
                String v = m.group(2);
                i = m.end();
                if (v == null) {
                    if (!json && i == l.length() && m.group(1).strip().endsWith(":")) {
                        bloco = recuo(l);
                        itens = true;
                    }
                    continue;
                }
                if (v.equals("\"\"\"") || v.equals("'''")) fecha = v;
                else if (v.equals("[") || v.equals("{")) {
                    fecha = "";
                    nivel = 1;
                } else if (!json && v.charAt(0) != '"' && v.charAt(0) != '\'') {
                    if (BLOCO.matcher(v).matches()) {
                        bloco = recuo(l);
                        itens = false;
                    }
                    break;
                }
            }
            out.add(o.toString());
        }
        return out;
    }
}
