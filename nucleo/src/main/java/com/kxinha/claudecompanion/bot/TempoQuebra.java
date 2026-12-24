package com.kxinha.claudecompanion.bot;

/**
 * Time to break a block, by the game's own steps (Player.getDestroySpeed and Block.getDestroyProgress). Being in the air
 * (5 times slower) is left out: this is for plans, and a plan breaks standing. Pure.
 */
public final class TempoQuebra {
    private TempoQuebra() {}

    /** Mining fatigue I, II, III and above. */
    private static final float[] FADIGA = {0.3f, 0.09f, 0.0027f, 8.1e-4f};

    /**
     * Speed on the block. ferramenta: the tool's own speed on it (1 by hand); eficiencia: what Efficiency adds, only for
     * a tool that fits; pressa and fadiga: level of the effect from 0, -1 without it; geral: the block break speed
     * attribute; agua: the submerged mining speed attribute, 1 with the head out of the water.
     */
    public static float velocidade(float ferramenta, float eficiencia, int pressa, int fadiga, float geral, float agua) {
        float v = ferramenta;
        if (v > 1) v += eficiencia;
        if (pressa >= 0) v *= 1 + (pressa + 1) * 0.2f;
        if (fadiga >= 0) v *= FADIGA[Math.min(fadiga, FADIGA.length - 1)];
        return v * geral * agua;
    }

    /** serve: the tool gives the drop, or the block needs none. */
    public static int ticks(float velocidade, float dureza, boolean serve) {
        if (dureza < 0) return Integer.MAX_VALUE;
        if (dureza == 0) return 1;
        return (int) Math.ceil(1.0 / Math.max(velocidade / dureza / (serve ? 30f : 100f), 1e-4));
    }
}
