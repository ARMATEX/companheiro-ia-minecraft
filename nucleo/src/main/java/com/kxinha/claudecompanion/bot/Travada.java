package com.kxinha.claudecompanion.bot;

/**
 * Tells when a walk got stuck. Two layers, each with its own clock: the immediate one compares the
 * advance towards the next cell with what that move should give; the reserve one only looks at the net advance along the
 * route, so it also catches going back and forth. Pure: Nav calls it once per tick of walking.
 */
public final class Travada {
    public enum Acao { NADA, SOLTAR, SOLTANDO, SOLTOU, TROCAR, FORCAR }

    /** Ticks compared, the part of the expected advance that is too little, and the ticks to come loose. */
    static final int JANELA = 6, SOLTAR_TICKS = 6;
    static final double MINIMO = 0.25;
    /** After a stop or a turn it still has to pick up speed. */
    static final int ARRANQUE = 2;
    /** Farther than this in one tick is a push, not the walk. */
    static final double EMPURRAO = 0.3;
    static final int RESERVA_SOLTA = 20, RESERVA_FORCA = 40;

    private final double[] antes = new double[JANELA];
    private int n, arranque = ARRANQUE, soltando, limite = SOLTAR_TICKS;
    private double ultimo, travouEm;

    private double melhor;
    private double limiar = 1;
    private boolean nova = true;
    private int relogio;

    /** Another cell to walk to: the advance starts over. */
    public void passo() {
        n = 0;
        arranque = ARRANQUE;
        soltando = 0;
    }

    /** Another route: the reserve clock goes on until the new one brings it a block further. */
    public void novaRota() {
        passo();
        nova = true;
    }

    /** Digging, placing, or a long time away: real work, both start over. */
    public void trabalhou() {
        passo();
        nova = true;
        relogio = 0;
    }

    public boolean soltando() {
        return soltando > 0;
    }

    /** It steps back this many ticks to come loose: the ticks to get further only count after that. */
    public void recuo(int ticks) {
        limite = SOLTAR_TICKS + ticks;
    }

    /**
     * dist: to the next cell; esperado: blocks a tick this move gives; isento: falling, climbing a step and other
     * moments when no advance is normal. TROCAR is said again every tick until the route changes.
     */
    public Acao imediata(double dist, double esperado, boolean isento) {
        if (soltando > 0) {
            if (dist < travouEm - 0.1) {
                passo();
                return Acao.SOLTOU;
            }
            return ++soltando > limite ? Acao.TROCAR : Acao.SOLTANDO;
        }
        if (isento || n > 0 && dist - ultimo > EMPURRAO) {
            passo();
            return Acao.NADA;
        }
        if (arranque > 0) {
            arranque--;
            return Acao.NADA;
        }
        ultimo = dist;
        double velho = antes[n % JANELA];
        antes[n % JANELA] = dist;
        if (n++ < JANELA || velho - dist >= MINIMO * JANELA * esperado) return Acao.NADA;
        soltando = 1;
        limite = SOLTAR_TICKS;
        travouEm = dist;
        return Acao.SOLTAR;
    }

    /** restante: blocks left along the route; esperado: as in imediata, so a slow swim is not taken for being stuck. SOLTAR once at 20 ticks without net advance, FORCAR at 40. */
    public Acao reserva(double restante, double esperado) {
        if (nova) {
            nova = false;
            melhor = restante;
            limiar = Math.min(1, 15 * esperado);
        }
        if (restante < melhor - limiar) {
            melhor = restante;
            limiar = 0.3;
            relogio = 0;
            return Acao.NADA;
        }
        if (++relogio >= RESERVA_FORCA) {
            relogio = 0;
            return Acao.FORCAR;
        }
        return relogio == RESERVA_SOLTA ? Acao.SOLTAR : Acao.NADA;
    }
}
