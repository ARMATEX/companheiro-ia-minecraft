package com.kxinha.claudecompanion.bot;

/**
 * What to climb a high tree on: its own logs, or dirt fetched next to it. Every block of the tower is broken again on the
 * way down, so what counts is how long that takes against the trip for the dirt. Times in ticks, distances in blocks. Pure.
 */
public final class TorreTerra {
    private TorreTerra() {}

    /** Between two blocks: turning to the next one and starting on it (measured: 61 to break a log, 64 from one to the next). */
    static final double INTERVALO = 4;
    /** Drops taken from one spot of the patch, and what each spot costs: the drop's own delay and 3 steps. */
    static final double POR_PARADA = 6, PARADA = 10 + 3 * CustoRota.ANDAR;
    /** From the feet to the middle of the highest log it reaches beside the trunk. */
    static final double BRACO = 1.62 + 4.0;
    /** A drop is gone after 5 minutes: this much before that it has to be on its way to it. */
    static final int FOLGA = 600;

    /** Blocks to put under the feet, standing at yPes, to reach the log at yTora. */
    public static int altura(int yTora, int yPes) {
        return Math.max(0, (int) Math.ceil(yTora + 0.5 - BRACO - yPes));
    }

    public record Conta(int terra, int toras) {
        public boolean valeTerra() {
            return terra < toras;
        }
    }

    /**
     * The whole job for n blocks of the tower. ida: walk to the dirt; volta: from there to the tree; the other two: time to
     * break one of each.
     */
    public static Conta conta(int n, double ida, double volta, int quebraTerra, int quebraTora) {
        double subir = n * (CustoRota.SUBIR + CustoRota.COLOCAR);
        double terra = (ida + volta) * CustoRota.ANDAR + n * (quebraTerra + INTERVALO) + Math.ceil(n / POR_PARADA) * PARADA;
        return new Conta((int) Math.round(terra + subir + n * (quebraTerra + INTERVALO)), (int) Math.round(subir + n * (quebraTora + INTERVALO)));
    }

    /**
     * Up a tower, with drops at its foot about to disappear: come down for them? Only when breaking as many logs again would
     * take longer than building the tower once more. resta: ticks the oldest has left.
     */
    public static boolean desceAntes(int itens, int resta, int torre, int quebraTorre, int quebraTora) {
        double descer = torre * (quebraTorre + INTERVALO);
        return itens > 0 && resta > 0 && resta <= descer + FOLGA
                && itens * (quebraTora + INTERVALO) > descer + torre * (CustoRota.SUBIR + CustoRota.COLOCAR);
    }
}
