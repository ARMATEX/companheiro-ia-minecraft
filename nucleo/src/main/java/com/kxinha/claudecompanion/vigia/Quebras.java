package com.kxinha.claudecompanion.vigia;

/**
 * O que veio dos últimos blocos que ele minerou. Terreno protegido devolve o bloco; regra ou mod sem itens não deixa cair
 * nada. A conferência da mochila só vê isso no fim do pedido; aqui, em poucos blocos.
 */
public final class Quebras {
    public enum Achado { NADA, VOLTAM, SEM_ITEM }

    /** Seguidos, sem nenhum ganho entre eles. */
    static final int VOLTAM = 2, SEM_ITEM = 3;

    private int voltaram, vazias;

    /** Uma quebra conferida pouco depois. ganhou: algo entrou na mochila ou está caído por perto. deviaCair: pela tabela de itens. */
    public Achado conferir(boolean voltou, boolean ganhou, boolean deviaCair) {
        if (ganhou) { // também o gerador de pedra: volta, mas rende
            voltaram = vazias = 0;
            return Achado.NADA;
        }
        if (voltou) voltaram++;
        else if (deviaCair) vazias++;
        if (voltaram >= VOLTAM || vazias >= SEM_ITEM) {
            Achado a = voltaram >= VOLTAM ? Achado.VOLTAM : Achado.SEM_ITEM;
            voltaram = vazias = 0;
            return a;
        }
        return Achado.NADA;
    }

    public void zerar() {
        voltaram = vazias = 0;
    }
}
