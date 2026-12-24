package com.kxinha.claudecompanion.bot;

import java.util.List;

/**
 * Where to go and how deep to dig when it is shot at with no chance in a fight (V1: with bare hands on stone it ran from
 * one open spot to the next until it died). Pure.
 */
public final class Esconderijo {
    private Esconderijo() {}

    /** Slower than this a block (stone by hand is 150 ticks), and nothing dug comes back as a lid. */
    public static final int LENTO = 60;
    /** An archer loses sight of it past this. */
    public static final double LONGE = 17;
    /** Health it must still have when it is out of sight. */
    static final double SOBRA = 6;

    /** Ticks it can stay where they see it. 0: not one more. */
    public static int aguenta(Combate.Eu eu, List<Combate.Inimigo> veem) {
        double passa = 1 - 0.032 * Math.max(0, Math.min(20, eu.armadura())), porSegundo = 0;
        for (Combate.Inimigo i : veem) {
            if (i.atira()) porSegundo += i.golpe() / Combate.TIRO_S * (eu.escudo() ? Combate.ACERTO_ESCUDO : Combate.ACERTO_TIRO);
            else if (i.dist() < 5) porSegundo += i.golpe() / Combate.GOLPE_S * Combate.ACERTO_OUTRO;
        }
        if (porSegundo <= 0) return 600;
        return (int) Math.min(600, Math.max(0, (eu.vida() - SOBRA) / (porSegundo * passa) * 20));
    }

    /** Can this one, that sees it, hurt it from there? alcance: how far an archer reaches; levou: something hit it a moment ago (mods shoot farther). */
    public static boolean alcanca(boolean atira, double dist, double alcance, boolean levou) {
        return atira ? levou || dist < alcance : dist < 5;
    }

    /** Three deep with a lid when there is something for the lid; else two, enough for the eyes to be under the edge, and quicker to leave. */
    public static int fundo(int porBloco, boolean temTampa) {
        return temTampa || porBloco <= LENTO ? 3 : 2;
    }

    /**
     * The same, knowing how long each of the three takes (-1: the third may not be dug) and how many blocks it has. A slow third
     * one with two in hand is not worth it: two deep, closed at once. It dug on for 150 ticks in an open hole, and a skeleton
     * came in with it.
     */
    public static int fundo(int um, int dois, int tres, int blocos) {
        int tem = blocos + (um <= LENTO ? 1 : 0) + (dois <= LENTO ? 1 : 0);
        if (tres < 0 || tres > LENTO && tem >= 2) return 2;
        return fundo(Math.max(um, dois), blocos > 0);
    }

    /**
     * How good a place to run to is. maisPerto: blocks from there to the nearest of them; escondido: none of them sees it;
     * anda: blocks to get there; passa: how close the way goes by one of them.
     */
    public static double nota(double maisPerto, boolean escondido, double anda, double passa) {
        return Math.min(maisPerto, 20) * 2 + (maisPerto >= LONGE ? 10 : 0) + (escondido ? 12 : 0) - anda * 0.4 - Math.max(0, 8 - passa) * 2;
    }

    /** Distance from a point to the straight way from a to b, seen from above. */
    public static double desvio(double ax, double az, double bx, double bz, double px, double pz) {
        double dx = bx - ax, dz = bz - az, l = dx * dx + dz * dz;
        double t = l == 0 ? 0 : Math.max(0, Math.min(1, ((px - ax) * dx + (pz - az) * dz) / l));
        return Math.hypot(ax + t * dx - px, az + t * dz - pz);
    }
}
