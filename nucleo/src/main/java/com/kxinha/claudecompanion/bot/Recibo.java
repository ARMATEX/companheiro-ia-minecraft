package com.kxinha.claudecompanion.bot;

/**
 * Delivery receipt (2nd Codex review §2): written to the world data before items move, checked when the task picks up
 * again. Saved with the world, so after a crash it matches the chest and backpack of the same save. Pure logic.
 */
public final class Recibo {
    public enum Resultado { CONFIRMADA, NAO_FEITA, PARCIAL, INCONSISTENTE, INCERTA }

    public record Avaliacao(Resultado resultado, int faltam, String texto) {}

    public long tarefa;
    public String item;
    public String dimensao;
    public int x, y, z;
    public int bauInicial, mochilaInicial, entregar;
    public long tick;

    public Recibo() {}

    public Recibo(long tarefa, String item, String dimensao, int x, int y, int z, int bauInicial, int mochilaInicial, int entregar) {
        this.tarefa = tarefa;
        this.item = item;
        this.dimensao = dimensao;
        this.x = x;
        this.y = y;
        this.z = z;
        this.bauInicial = bauInicial;
        this.mochilaInicial = mochilaInicial;
        this.entregar = entregar;
    }

    public int bauEsperado() { return bauInicial + entregar; }
    public int mochilaEsperada() { return mochilaInicial - entregar; }

    /** What the chest and the backpack say now about this delivery. Shared chest: never confirm by the numbers alone. */
    public Avaliacao avaliar(int bau, int mochila, boolean compartilhado) {
        String nums = "baú " + bau + " (antes " + bauInicial + ", esperado " + bauEsperado() + "), mochila " + mochila
                + " (antes " + mochilaInicial + ", esperado " + mochilaEsperada() + ")";
        if (compartilhado) return new Avaliacao(Resultado.INCERTA, 0, "entrega incerta, baú compartilhado: " + nums);
        if (bau == bauEsperado() && mochila == mochilaEsperada()) return new Avaliacao(Resultado.CONFIRMADA, 0, "entrega confirmada: " + nums);
        if (bau == bauInicial && mochila == mochilaInicial) return new Avaliacao(Resultado.NAO_FEITA, entregar, "entrega não feita: " + nums);
        if (bau + mochila == bauInicial + mochilaInicial && bau > bauInicial && bau < bauEsperado()) {
            int f = bauEsperado() - bau;
            return new Avaliacao(Resultado.PARCIAL, f, "entrega parcial, faltam " + f + ": " + nums);
        }
        return new Avaliacao(Resultado.INCONSISTENTE, 0, "entrega inconsistente, não repito sem confirmação: " + nums);
    }
}
