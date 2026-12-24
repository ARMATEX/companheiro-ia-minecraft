package com.kxinha.claudecompanion.diario;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Le as linhas de log "CHAVE k=v k=v ..." que o mod ja escreve (REQUISITO, RESERVA, IA_DESCARTADA, TAREFA_*, ...)
 * e as transforma em eventos do diario. Ponte da migracao: os pontos que ainda nao chamam o diario direto
 * entram por aqui sem mexer nos arquivos. Pure.
 */
public final class LinhaChave {
    private LinhaChave() {}

    private static final Pattern CHAVE = Pattern.compile("^([A-Z][A-Z0-9_]{3,})(?:\\s|$)");
    private static final Pattern PAR = Pattern.compile("(?:^|\\s)([a-z_][a-z0-9_]*)=");

    /** Prefixos aceitos; o resto do log do mod nao vai para o diario. */
    public static final String[] PREFIXOS = { "REQUISITO", "RESERVA", "IA_", "TAREFA", "TAREFAS_", "CONTROLE", "RECIBO_", "ENTREGA_",
            "MINERACAO_", "SAIDA_", "AVISO_ORGANIZADOR", "VEM_CA_", "PARA_IA", "COMANDO_RECUSADO", "CALC", "VIGIA", "ANOMALIA" };

    public record Lida(String tipo, Map<String, Object> campos) {}

    /**
     * Campos que carregam fala livre de jogador (PARA_IA texto=..., CONTROLE_RECUSADO frase=...). A fala vai sempre ate o
     * fim da linha (pode conter "x=3"); sem opt-in (diarioChat) so fica o tamanho: campo "texto_tam"/"frase_tam".
     */
    public static final java.util.Set<String> FALA = java.util.Set.of("texto", "frase");

    /** Sem a fala dos jogadores (padrao). */
    public static Lida ler(String linha) {
        return ler(linha, false);
    }

    /** null se a linha nao comeca com uma chave aceita. comFala = gravar a fala livre (opt-in diarioChat). */
    public static Lida ler(String linha, boolean comFala) {
        if (linha == null) return null;
        Matcher m = CHAVE.matcher(linha);
        if (!m.find()) return null;
        String tipo = m.group(1);
        boolean ok = false;
        for (String p : PREFIXOS) if (tipo.startsWith(p)) ok = true;
        if (!ok) return null;
        String resto = linha.substring(m.end()).strip();
        Map<String, Object> campos = new LinkedHashMap<>();
        Matcher pm = PAR.matcher(resto);
        String chave = null;
        int ini = 0;
        StringBuilder solto = new StringBuilder();
        String fala = null;
        String falaChave = null;
        while (pm.find()) {
            if (chave == null) solto.append(resto, 0, pm.start());
            else campos.put(chave, valor(resto.substring(ini, pm.start()).strip()));
            chave = pm.group(1);
            ini = pm.end();
            if (FALA.contains(chave)) { // fala livre: vai ate o fim da linha, nada depois vira campo
                falaChave = chave;
                fala = resto.substring(ini).strip();
                chave = null;
                break;
            }
        }
        if (chave != null) campos.put(chave, valor(resto.substring(ini).strip()));
        else if (falaChave == null && campos.isEmpty()) solto.append(resto);
        String s = solto.toString().strip();
        if (!s.isEmpty()) campos.put("nota", s);
        if (falaChave != null) {
            if (comFala) campos.put(falaChave, fala);
            else campos.put(falaChave + "_tam", (long) fala.codePointCount(0, fala.length()));
        }
        // "texto" = a linha legivel; sem a fala, refeita so com os campos que ficaram.
        if (falaChave == null) campos.putIfAbsent("texto", resto);
        else if (!comFala || !falaChave.equals("texto")) {
            StringBuilder t = new StringBuilder();
            campos.forEach((k, v) -> t.append(t.length() == 0 ? "" : " ").append(k).append('=').append(v));
            campos.put("texto", t.toString());
        }
        return new Lida(tipo, campos);
    }

    /** Numero inteiro vira Long; o resto fica texto. */
    static Object valor(String v) {
        if (v.matches("-?\\d{1,18}")) return Long.parseLong(v);
        return v;
    }
}
