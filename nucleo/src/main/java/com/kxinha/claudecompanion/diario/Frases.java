package com.kxinha.claudecompanion.diario;

import java.util.Map;
import java.util.Set;

/** Frases em portugues para cada tipo de evento do diario. Pure. */
public final class Frases {
    private Frases() {}

    /** Tipos que contam como "acao" no painel (ultimas 3) e em /claude log. */
    public static final Set<String> ACOES = Set.of("QUEBRA", "COLOCA", "ITEM", "ACAO", "ENTREGA_TRANSFERIU", "TAREFA");

    /** So os eventos marcados com este bot (/claude log de cada jogador). Sem marca = nao aparece. */
    public static java.util.function.Predicate<DiarioAtividade.Evento> doBot(String bot) {
        return e -> bot != null && bot.equals(e.s("bot"));
    }

    public static boolean acao(DiarioAtividade.Evento e) {
        return ACOES.contains(e.tipo());
    }

    /** Linha curta (cabe nas 40 colunas do painel na maioria dos casos). */
    public static String curta(DiarioAtividade.Evento e) {
        switch (e.tipo()) {
            case "QUEBRA":
                return "quebrou " + id(e.s("bloco")) + ("coletar".equals(e.s("motivo")) ? "" : " (passagem)");
            case "COLOCA":
                return "colocou " + id(e.s("bloco"));
            case "ITEM":
                return delta(e.get("delta"));
            case "ACAO":
                return e.s("acao") + ("ok".equals(e.s("fim")) ? " terminou" : " falhou");
            case "TAREFA":
                return "#" + e.s("id") + " " + e.s("para") + (e.s("motivo").isEmpty() ? "" : ": " + e.s("motivo"));
            case "IA":
                return "IA: " + e.s("tokens") + " tokens";
            default:
                return e.tipo().toLowerCase(java.util.Locale.ROOT);
        }
    }

    /** Linha completa para o .txt e para /claude log. */
    public static String longa(DiarioAtividade.Evento e) {
        String bot = e.s("bot").isEmpty() ? "" : "[" + e.s("bot") + "] ";
        String tarefa = e.s("tarefa").isEmpty() || "0".equals(e.s("tarefa")) ? "" : ", tarefa #" + e.s("tarefa");
        switch (e.tipo()) {
            case "QUEBRA":
                return bot + "quebrou " + id(e.s("bloco")) + pos(e) + " com " + id(e.s("ferramenta")) + " (" + e.s("motivo") + ")" + tarefa;
            case "IDLE":
                return bot + "modo de espera: " + e.s("de") + " -> " + e.s("para") + " (" + e.s("via") + ")";
            case "COLOCA":
                return bot + "colocou " + id(e.s("bloco")) + pos(e) + motivoColoca(e) + tarefa;
            case "ITEM":
                return bot + "mochila " + delta(e.get("delta")) + tarefa;
            case "ACAO":
                return bot + "acao " + e.s("acao") + " " + ("ok".equals(e.s("fim")) ? "terminou" : "falhou") + (e.s("resultado").isEmpty() ? "" : ": " + e.s("resultado")) + tarefa;
            case "TAREFA":
                return bot + "tarefa #" + e.s("id") + " " + e.s("tarefaTipo") + " " + (e.s("de").isEmpty() ? "" : e.s("de") + " -> ") + e.s("para")
                        + (e.s("motivo").isEmpty() ? "" : " (" + e.s("motivo") + ")") + (e.s("pedido").isEmpty() ? "" : ", pedida por " + e.s("pedido"));
            case "IA":
                return bot + "IA turno: " + e.s("tokens") + " tokens (entrada " + e.s("entrada") + ", saida " + e.s("saida") + ", cache " + e.s("cache") + "), "
                        + e.s("duracaoMs") + " ms" + (e.s("propos").isEmpty() || "[]".equals(e.s("propos")) ? "" : ", propos " + e.s("propos"));
            default:
                if (!e.s("texto").isEmpty()) return bot + e.tipo() + " " + e.s("texto");
                StringBuilder b = new StringBuilder(bot).append(e.tipo());
                for (var c : e.campos().entrySet()) if (!c.getKey().equals("bot")) b.append(' ').append(c.getKey()).append('=').append(c.getValue());
                return b.toString();
        }
    }

    /** " (ponte, item reservado)": motivo e item_reservado do COLOCA; vazio nos eventos antigos, sem esses campos. */
    private static String motivoColoca(DiarioAtividade.Evento e) {
        boolean reservado = "true".equals(e.s("item_reservado"));
        String m = e.s("motivo");
        if (m.isEmpty() && !reservado) return "";
        return " (" + (m.isEmpty() ? "" : m) + (reservado ? (m.isEmpty() ? "" : ", ") + "item reservado" : "") + ")";
    }

    private static String pos(DiarioAtividade.Evento e) {
        return e.get("x") == null ? "" : " em " + e.s("x") + " " + e.s("y") + " " + e.s("z");
    }

    static String id(String s) {
        if (s == null || s.isEmpty()) return "?";
        return s.startsWith("minecraft:") ? s.substring(10) : s;
    }

    /** {"minecraft:raw_iron":3,"minecraft:coal":-1} -> "+3 raw_iron, -1 coal". */
    @SuppressWarnings("unchecked")
    static String delta(Object o) {
        if (!(o instanceof Map)) return o == null ? "" : String.valueOf(o);
        StringBuilder b = new StringBuilder();
        for (var c : ((Map<String, Object>) o).entrySet()) {
            Object v = c.getValue();
            long n = v instanceof Number num ? num.longValue() : 0;
            b.append(b.length() == 0 ? "" : ", ").append(n > 0 ? "+" : "").append(n).append(' ').append(id(c.getKey()));
        }
        return b.toString();
    }
}
