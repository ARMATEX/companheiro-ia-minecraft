package com.kxinha.claudecompanion.bot;

/**
 * A creeper is coming and there is nowhere to run (P31f: a tunnel with no way out; it stood there for 67 of 68 ticks). Asked
 * every tick, and there is always something to do. Pure.
 */
public final class Acuado {
    private Acuado() {}

    /** PAREDE: a block between them; BATE: a hit pushes him off; CAVA: out by the far side; RECUA: back against the wall. */
    public enum Faz { PAREDE, BATE, CAVA, RECUA }

    /**
     * cabe: it has a block and a free cell on his side for it: he does not light, or go on burning, for somebody he does not see.
     * alcanca: it can hit him from here; pronto: the blow is charged; cava: there is ground it may dig on the other sides.
     */
    public static Faz decidir(boolean cabe, boolean alcanca, boolean pronto, boolean cava) {
        if (cabe) return Faz.PAREDE;
        if (alcanca && pronto) return Faz.BATE;
        return cava ? Faz.CAVA : Faz.RECUA;
    }
}
