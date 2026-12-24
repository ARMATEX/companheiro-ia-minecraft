package com.kxinha.claudecompanion.idle;

/**
 * Espera temporaria por um processo: a fornalha carregada por uma tarefa de fundir trabalha sozinha. Puro (Java 17,
 * sem net.minecraft): a cola le o bloco e monta a {@link Foto}; aqui ficam as contas e a frase do painel.
 */
public final class EsperaProcesso {
    private EsperaProcesso() {}

    /** Tempo de um item na fornalha comum, quando o bloco nao diz. */
    public static final int TICKS_POR_ITEM = 200;

    /**
     * O bloco agora, em tipos simples.
     *
     * @param nome        "fornalha", "alto-forno", "defumador"
     * @param feitos      itens prontos deste lote (ja recolhidos + na saida)
     * @param alvo        itens pedidos
     * @param naEntrada   itens ainda na entrada
     * @param progresso   ticks ja gastos no item atual
     * @param porItem     ticks por item (0 = nao informado)
     * @param combustivel ticks de fogo que restam: o que queima agora + o que esta no espaco de combustivel
     */
    public record Foto(String nome, int feitos, int alvo, int naEntrada, int progresso, int porItem, long combustivel) {}

    /** Itens que ainda vao sair: o que falta do pedido, sem passar do que esta na entrada. */
    public static int faltamItens(Foto f) {
        return Math.max(0, Math.min(f.alvo() - f.feitos(), f.naEntrada()));
    }

    /** Ticks ate o ultimo item do lote, se o combustivel der. */
    public static long faltamTicks(Foto f) {
        int n = faltamItens(f);
        if (n == 0) return 0;
        int por = f.porItem() <= 0 ? TICKS_POR_ITEM : f.porItem();
        return Math.max(0, (long) n * por - Math.max(0, Math.min(f.progresso(), por)));
    }

    /** O fogo acaba antes do lote: ele volta quando a fornalha apagar. */
    public static boolean faltaCombustivel(Foto f) {
        return f.combustivel() < faltamTicks(f);
    }

    /** "esperando fornalha: 3/8, faltam 40 s". */
    public static String frase(Foto f) {
        long t = faltamTicks(f);
        boolean pouco = faltaCombustivel(f);
        long s = (Math.max(0, pouco ? f.combustivel() : t) + 19) / 20;
        String tempo = s < 60 ? s + " s" : s / 60 + " min" + (s % 60 == 0 ? "" : " " + s % 60 + " s");
        return "esperando " + f.nome() + ": " + Math.min(f.feitos(), f.alvo()) + "/" + f.alvo() + (t == 0 ? ", pronto"
                : pouco ? ", o combustível acaba em " + tempo : ", faltam " + tempo);
    }
}
