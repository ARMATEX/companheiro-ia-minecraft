package com.kxinha.claudecompanion.painel;

/**
 * O que o /claude painel faz. Puro (Java 17, sem net.minecraft).
 * <ul>
 * <li>so host (singleplayer/LAN) ou op;</li>
 * <li>painel desligado (devPainel=false): liga so nesta sessao (nao grava no config) e abre;</li>
 * <li>abre o navegador so quando o servidor e o integrado do mesmo PC e quem pediu e o dono do mundo; o link
 * clicavel no chat vai sempre, como plano B; servidor dedicado = so o link.</li>
 * </ul>
 */
public final class AbrirPainel {
    private AbrirPainel() {}

    public enum Como {
        /** nao e host nem op */
        NEGADO,
        /** so o link clicavel no chat (servidor dedicado, ou quem pediu nao e o dono do mundo integrado) */
        LINK,
        /** abre o navegador neste PC e manda o link tambem */
        NAVEGADOR_E_LINK
    }

    /** O que fazer, e se e preciso ligar o servidor nesta sessao. */
    public record Plano(Como como, boolean ligarNaSessao) {}

    /**
     * @param hostOuOp        dono do mundo (singleplayer/LAN) ou op nivel 2
     * @param dedicado        servidor dedicado (o navegador do jogador esta em outro PC)
     * @param donoDoIntegrado quem pediu e o dono do mundo do servidor integrado (o jogo dele roda neste PC)
     * @param servidorAberto  o servidor HTTP do painel ja esta de pe
     */
    public static Plano decidir(boolean hostOuOp, boolean dedicado, boolean donoDoIntegrado, boolean servidorAberto) {
        if (!hostOuOp) return new Plano(Como.NEGADO, false);
        Como c = !dedicado && donoDoIntegrado ? Como.NAVEGADOR_E_LINK : Como.LINK;
        return new Plano(c, !servidorAberto);
    }
}
