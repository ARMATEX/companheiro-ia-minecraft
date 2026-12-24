package com.kxinha.claudecompanion.bot;

/**
 * When to write in the log that the queue has work but something else holds the body (it waited in silence for
 * minutes). First line after 1 s, again when the cause changes (5 s apart at least) and every 30 s. Pure.
 */
public final class EsperaFila {
    public static final int PRIMEIRO = 20, TROCA = 100, REPETE = 600;

    private String causa = "";
    private int desde = -1, ultimo = -1;

    /** Called every tick; cause empty = not waiting. Returns the ticks waited when a line is due now, -1 otherwise. */
    public int observar(String agora, int tick) {
        if (agora == null || agora.isEmpty()) {
            desde = ultimo = -1;
            causa = "";
            return -1;
        }
        if (desde < 0) desde = tick;
        if (tick - desde < PRIMEIRO) return -1;
        boolean devido = ultimo < 0 || tick - ultimo >= REPETE || !agora.equals(causa) && tick - ultimo >= TROCA;
        if (!devido) return -1;
        ultimo = tick;
        causa = agora;
        return tick - desde;
    }
}
