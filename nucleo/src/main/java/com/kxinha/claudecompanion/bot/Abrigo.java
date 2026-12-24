package com.kxinha.claudecompanion.bot;

/**
 * What to do in the walls it put up around itself. Asked again every tick, so nothing it began, the way
 * out least of all, goes on once there is danger: it was killed taking its own walls down with zombies at them. Pure.
 */
public final class Abrigo {
    private Abrigo() {}

    /** FECHAR: put up what is missing; FICAR: wait in there; ABRIR: a way out; LARGAR: these walls are no use, fight or run. */
    public enum Faz { FECHAR, FICAR, ABRIR, LARGAR }

    /** Ticks without danger before it opens; and with no block going up for a second, and nobody in the way, this spot does not close. */
    public static final int CALMA = 40, SEM_FECHAR = 20;
    /** The same with a monster in the gap: they may take turns there for ever. */
    public static final int SEM_VENCER = 100;

    /** Armor points that make a night outside a fight it can take (a full set of iron is 15, of leather 7). */
    static final int ARMADO = 7;
    /** Ticks without seeing any of them that count as gone. */
    static final int SUMIRAM = 600;

    /**
     * Full health is not enough to go out (nine deaths, one after the other, at night with bare hands). Nobody can hurt it
     * right there already (that is asked apart). noite: dark, under the open sky. vistosHa: ticks since it last saw one of
     * them. morreuAqui: it died around here not long ago.
     */
    public static boolean sairAgora(boolean noite, boolean arma, int armadura, int vistosHa, boolean morreuAqui) {
        boolean sumiram = vistosHa >= SUMIRAM;
        if (!noite) return morreuAqui && !arma ? sumiram : vistosHa >= CALMA;
        if (!arma) return false;
        return armadura >= ARMADO ? vistosHa >= CALMA : sumiram && !morreuAqui;
    }

    public enum Qual { BURACO, CASULO, NENHUM }

    /** A cocoon with this few blocks to put up (a wall, a corner) is worth more than a hole; and this many ticks more is too long for a hole. */
    static final int POUCOS = 4, DEMORA = 60;

    /**
     * The one choice of shelter. Digging down comes first, it takes one block and gives some; walls when it cannot dig,
     * has no time to, or they close much sooner. buraco: ticks until it is closed in there; some: until its eyes are under the
     * edge; casulo: until all its walls stand (-1 for none of it); blocos: how many it has to put up; aguenta: ticks it can
     * take out here.
     */
    public static Qual escolher(int buraco, int some, int casulo, int blocos, int aguenta) {
        boolean cava = buraco >= 0 && some <= aguenta;
        if (casulo < 0) return cava ? Qual.BURACO : Qual.NENHUM;
        if (!cava) return Qual.CASULO;
        return casulo < buraco && blocos <= POUCOS || buraco - casulo > DEMORA ? Qual.CASULO : Qual.BURACO;
    }

    /**
     * fechado: the four sides and the roof stand. blocos: it has some to put up. seguro: nobody can reach it or shoot at it out
     * there, or it can take them. pronto: healed, or healing is not to be had, or it was called. calma: ticks in a row it has
     * been safe. brecha: what keeps it open is a monster in the gap: it hits him out and closes, walls on the other sides are
     * better than none, for a while. paradoHa: ticks in danger with a side open and no block going up. teto: the limit of the whole wait is over.
     */
    public static Faz decidir(boolean fechado, boolean blocos, boolean seguro, boolean pronto, int calma, boolean brecha, int paradoHa, boolean teto) {
        if (teto) return Faz.ABRIR;
        if (seguro) return pronto && calma >= CALMA ? Faz.ABRIR : fechado || !blocos ? Faz.FICAR : Faz.FECHAR;
        if (fechado) return Faz.FICAR;
        return !blocos || paradoHa > (brecha ? SEM_VENCER : SEM_FECHAR) ? Faz.LARGAR : Faz.FECHAR;
    }
}
