package com.kxinha.claudecompanion.bot;

/**
 * Cost of putting down a block that takes part in a task, in steps of walking: efficiency, not a ban.
 * A block it will take back (a tower it climbs down, a bridge it breaks on the way back) costs only the time to put
 * it down and break it again; one left behind costs up to 100 steps of detour. Pure.
 */
public final class CustoBloco {
    private CustoBloco() {}

    /** A block left behind for good: worth going up to this many blocks around instead. */
    public static final double NAO_RECUPERAVEL = 100;
    /** Ticks to walk one block (about 4.3 blocks/s). */
    static final double TICKS_POR_PASSO = 20 / 4.3;
    /** Ticks to put one block down. */
    static final double TICKS_COLOCAR = 5;

    /** recuperavel: it will break it back and collect it; ticksQuebrar: time to break it with its best tool. */
    public static double protegido(boolean recuperavel, double ticksQuebrar) {
        if (!recuperavel) return NAO_RECUPERAVEL;
        return (TICKS_COLOCAR + Math.max(0, ticksQuebrar)) / TICKS_POR_PASSO;
    }
}
