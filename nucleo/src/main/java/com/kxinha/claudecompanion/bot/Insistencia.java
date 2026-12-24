package com.kxinha.claudecompanion.bot;

import java.util.List;
import java.util.Locale;

/**
 * Going on to the end by itself: what a failure or a death turns into.
 * Only the owner's "pare", "espera" and "me segue" stop it, and a doubt or a fear, which are asked about once. Pure.
 */
public final class Insistencia {
    private Insistencia() {}

    /** Two deaths this close together (blocks, ticks) are about the same thing. */
    public static final int LUGAR = 16, JANELA = 12000;
    /** A doubt is tried again after this long, or this long at least after something changed. */
    public static final int DE_NOVO = 6000, MUDOU = 1200;
    /** Drops last 6000 ticks. */
    static final int DURA = 6000, FOLGA = 400;
    static final int EXPLORA = 3;

    public record Morte(String dim, int x, int y, int z, long quando, String causa, long tarefa) {}

    /** Which death this one is, within 10 minutes: in the same place, whatever it was doing, or of the same cause at the same task. 1 for the first. */
    public static int vez(List<Morte> antes, Morte m) {
        int n = 1;
        for (Morte a : antes) {
            if (m.quando() - a.quando() > JANELA) continue;
            if (perto(a, m.dim(), m.x(), m.y(), m.z()) || m.tarefa() != 0 && a.tarefa() == m.tarefa() && a.causa().equals(m.causa())) n++;
        }
        return n;
    }

    public static boolean perto(Morte a, String dim, int x, int y, int z) {
        long dx = a.x() - x, dy = a.y() - y, dz = a.z() - z;
        return a.dim().equals(dim) && dx * dx + dy * dy + dz * dz <= (long) LUGAR * LUGAR;
    }

    public enum Depois { VOLTA, EVITA, MEDO }

    public static Depois depoisDaMorte(int vez) {
        return vez <= 1 ? Depois.VOLTA : vez == 2 ? Depois.EVITA : Depois.MEDO;
    }

    /** Go back for what it dropped? perdidos: items; dist: blocks to walk; idade: ticks since the death; queima: they fell in lava, fire or the void. */
    public static boolean valeBuscar(int perdidos, double dist, long idade, int vez, boolean mesmaDimensao, boolean queima) {
        return perdidos > 0 && vez == 1 && mesmaDimensao && !queima && dist * 1.5 * CustoRota.ANDAR + FOLGA < DURA - idade;
    }

    public enum Jeito { DE_NOVO, RAIO, EXPLORAR, PLANO, MAIS_TARDE, NENHUM }

    /**
     * The next way to try a task that failed; never the same thing twice in the same place. usados: ways already tried since
     * the last progress. avancou: it got something this time, so going on is not a repetition. planejavel: PlanoItens can
     * make it. raioMax: it already looks as far as it can.
     */
    public static Jeito proximo(String tipo, String motivo, int usados, boolean avancou, boolean raioMax, boolean planejavel) {
        String m = motivo == null ? "" : motivo.toLowerCase(Locale.ROOT);
        if (m.contains("too dangerous")) return Jeito.NENHUM; // a fight it cannot win stays lost the second time
        if (m.contains("inventory full")) return Jeito.NENHUM; // making room is a decision about somebody's things
        if (m.contains("block_drops is off")) return Jeito.NENHUM; // the same everywhere: the owner's to say
        if (avancou && usados == 0) return Jeito.DE_NOVO;
        return switch (tipo) {
            case "mine" -> {
                if (!raioMax && !m.contains("missing ") && !m.contains("come back") && !m.contains("nothing dropped")) yield Jeito.RAIO; // once: from then on it is at its most
                yield usados < EXPLORA ? Jeito.EXPLORAR : Jeito.NENHUM;
            }
            case "attack", "explore" -> usados < EXPLORA ? Jeito.EXPLORAR : Jeito.NENHUM;
            case "craft", "smelt" -> usados == 0 && planejavel ? Jeito.PLANO : usados <= 1 && avancou ? Jeito.DE_NOVO : Jeito.NENHUM;
            case "go_to", "collect_items", "entregar" -> usados == 0 ? Jeito.MAIS_TARDE : Jeito.NENHUM;
            default -> Jeito.NENHUM;
        };
    }

    /** A task in doubt: is it time to try again? desde: ticks since it was last tried; mudou: bag, place or time of day differ. Fear waits for the owner. */
    public static boolean tentaDeNovo(boolean medo, long desde, boolean mudou) {
        return !medo && (desde >= DE_NOVO || mudou && desde >= MUDOU);
    }

    /**
     * Is what it was afraid of over, so that it goes on by itself? de: "vida" (precisa: the health that is enough) or
     * "picareta" (precisa: the uses it had then); a fear of anything else, like dying there again, waits for the owner.
     */
    public static boolean medoPassou(String de, double precisa, double tem) {
        return "vida".equals(de) && tem >= precisa || "picareta".equals(de) && tem > precisa;
    }
}
