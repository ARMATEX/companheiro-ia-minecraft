package com.kxinha.claudecompanion.vigia;

/**
 * Degraus para algo que está parado: cada um é um jeito diferente, com tempo entre eles para ver se adiantou. Só começa
 * de novo quando a causa muda ou some.
 */
public final class Escada {
    private final long intervalo;
    private final int degraus;
    private String causa = "";
    private long desde;
    private int dados;

    public Escada(long intervalo, int degraus) {
        if (intervalo <= 0 || degraus <= 0) throw new IllegalArgumentException("escada inválida");
        this.intervalo = intervalo;
        this.degraus = degraus;
    }

    /** causa vazia: não está parado. O degrau a subir agora (1 em diante), ou 0. */
    public int observar(String agora, long tick) {
        String c = agora == null ? "" : agora;
        if (!c.equals(causa)) {
            causa = c;
            desde = tick;
            dados = 0;
            return 0;
        }
        if (c.isEmpty() || dados >= degraus || tick - desde < intervalo * (dados + 1L)) return 0;
        return ++dados;
    }

    public boolean parado() {
        return dados > 0;
    }
}
