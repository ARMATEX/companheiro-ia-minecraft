package com.kxinha.claudecompanion.idle;

import java.util.Locale;

/**
 * Modo de espera (idle) do companheiro: o que ele faz quando nao tem tarefa nem acao. Puro (Java 17, sem
 * net.minecraft); a cola de cada versao so executa a decisao. Regras:
 * <ul>
 * <li>modos da fase 1: seguir (padrao), ficar, casa, guarda (o antigo /claude bot guard virou modo);</li>
 * <li>com objetivo ativo o idle NAO vale: ele corre atras do objetivo (fica onde esta esperando a IA);</li>
 * <li>pausa ou controle curto (pare, espera, vem ca, me segue) mandam mais que o modo;</li>
 * <li>depois de um vem ca/me segue, nos modos ficar/casa, segue o dono por {@link #VOLTA_MS} antes de voltar ao posto;</li>
 * <li>caminho que falhou: avisa uma vez e fica (a cola avisa);</li>
 * <li>casa em outra dimensao: fica onde esta;</li>
 * <li>enquanto a fornalha de uma tarefa dele cozinha, a espera ao lado dela vale acima do modo escolhido (e do
 * objetivo, como a tarefa de fundir ja valia); acaba sozinha quando a tarefa volta para recolher.</li>
 * </ul>
 */
public final class ModoIdle {
    private ModoIdle() {}

    public enum Modo {
        SEGUIR, FICAR, CASA, GUARDA;

        public String nome() {
            return name().toLowerCase(Locale.ROOT);
        }

        /** "seguir", "ficar", "casa", "guarda" (com ou sem acento/maiuscula); null se nao for um modo. */
        public static Modo de(String s) {
            if (s == null) return null;
            return switch (s.strip().toLowerCase(Locale.ROOT)) {
                case "seguir", "segue" -> SEGUIR;
                case "ficar", "fica" -> FICAR;
                case "casa" -> CASA;
                case "guarda", "guardar" -> GUARDA;
                default -> null;
            };
        }
    }

    /** O que fazer agora. */
    public enum Decisao {
        /** nao mexer (pausa, controle, objetivo ativo, turno da IA, ainda no atraso, ou o follow foi desligado por "stop stay"). */
        NADA,
        /** andar atras do dono (seguir, guarda, ou a janela depois de um vem ca). */
        SEGUIR_DONO,
        /** ir ate o ponto (posto do ficar, ou a casa) porque esta fora do raio. */
        IR_PARA_PONTO,
        /** ja esta dentro do raio do ponto (ou nao da para ir): ficar parado. */
        FICAR,
        /** esperar perto da fornalha que esta cozinhando. */
        ESPERAR_PROCESSO
    }

    /** Atraso para voltar quando a fila esta vazia e nao ha turno da IA (ou no modo guarda). */
    public static final long ATRASO_CURTO_MS = 2_000;
    /** Atraso nos outros casos (pode haver um plano da IA chegando). */
    public static final long ATRASO_LONGO_MS = 15_000;
    /** Depois de um vem ca/me segue, nos modos ficar/casa: fica com o dono este tempo antes de voltar ao posto. */
    public static final long VOLTA_MS = 60_000;
    public static final int RAIO_PADRAO = 6, RAIO_MIN = 2, RAIO_MAX = 32;
    /** Casa mais longe que isto do dono: avisa (mantem chunks carregados sozinho, caminho longo). */
    public static final int AVISO_DISTANCIA = 500;

    /**
     * Tudo o que a regra precisa, em tipos simples.
     *
     * @param seguirLigado     rec.follow: false depois de um "stop stay true" (fica onde esta ate outra ordem)
     * @param turnoComAcao     ha um turno da IA aberto que ja comecou uma acao (esperar o plano)
     * @param msDesdeAcao      desde a ultima acao propria
     * @param filaVazia        nada aberto na fila de tarefas
     * @param turnoAberto      ha um turno da IA aberto
     * @param msDesdeChamada   desde o fim do ultimo vem ca/me segue (Long.MAX_VALUE se nunca)
     * @param temPonto         o modo tem um ponto (posto do ficar ou casa) conhecido
     * @param pontoNaDimensao  o ponto esta na dimensao do bot
     * @param distAoPonto      distancia do bot ao ponto (blocos)
     * @param caminhoFalhou    a ultima ida ao ponto falhou (avisado; fica ate o modo/ponto mudar)
     * @param processo         a fornalha de uma tarefa dele esta cozinhando (nesta dimensao) e nao ha outra acao
     * @param chamadoNaEspera  o dono disse vem ca/me segue durante essa espera: fica com ele ate ficar pronto
     */
    public record Entrada(Modo modo, boolean pausado, boolean controle, boolean objetivoAtivo, boolean seguirLigado,
            boolean turnoComAcao, long msDesdeAcao, boolean filaVazia, boolean turnoAberto, long msDesdeChamada,
            boolean temPonto, boolean pontoNaDimensao, double distAoPonto, int raio, boolean caminhoFalhou, boolean processo, boolean chamadoNaEspera) {

        /** Sem processo em andamento. */
        public Entrada(Modo modo, boolean pausado, boolean controle, boolean objetivoAtivo, boolean seguirLigado,
                boolean turnoComAcao, long msDesdeAcao, boolean filaVazia, boolean turnoAberto, long msDesdeChamada,
                boolean temPonto, boolean pontoNaDimensao, double distAoPonto, int raio, boolean caminhoFalhou) {
            this(modo, pausado, controle, objetivoAtivo, seguirLigado, turnoComAcao, msDesdeAcao, filaVazia, turnoAberto,
                    msDesdeChamada, temPonto, pontoNaDimensao, distAoPonto, raio, caminhoFalhou, false, false);
        }
    }

    public static Decisao decidir(Entrada e) {
        if (e.pausado() || e.controle()) return Decisao.NADA;
        if (e.processo()) return e.chamadoNaEspera() ? Decisao.SEGUIR_DONO : Decisao.ESPERAR_PROCESSO;
        if (e.objetivoAtivo()) return Decisao.NADA; // com objetivo ativo, o idle nao vale
        if (!e.seguirLigado()) return Decisao.NADA;
        if (e.turnoComAcao()) return Decisao.NADA;
        Modo m = e.modo() == null ? Modo.SEGUIR : e.modo();
        long atraso = m == Modo.GUARDA || e.filaVazia() && !e.turnoAberto() ? ATRASO_CURTO_MS : ATRASO_LONGO_MS;
        if (e.msDesdeAcao() < atraso) return Decisao.NADA;
        if (m == Modo.SEGUIR || m == Modo.GUARDA) return Decisao.SEGUIR_DONO;
        // ficar / casa
        if (e.msDesdeChamada() < VOLTA_MS) return Decisao.SEGUIR_DONO;
        if (!e.temPonto()) return m == Modo.CASA ? Decisao.SEGUIR_DONO : Decisao.FICAR; // casa sem ponto: segue (e avisa)
        if (!e.pontoNaDimensao() || e.caminhoFalhou()) return Decisao.FICAR;
        return e.distAoPonto() > raio(e.raio()) ? Decisao.IR_PARA_PONTO : Decisao.FICAR;
    }

    public static int raio(int r) {
        return r <= 0 ? RAIO_PADRAO : Math.max(RAIO_MIN, Math.min(RAIO_MAX, r));
    }

    /**
     * Frase exata do dono no chat, tratada pelo mod sem a IA: "modo casa", "modo seguir", "modo ficar", "modo guarda"
     * (maiusculas, ! e . no fim nao importam). Qualquer outra coisa (inclusive "modo casa?") e null e vai para a IA.
     */
    public static Modo frase(String texto) {
        if (texto == null) return null;
        String s = texto.strip().toLowerCase(Locale.ROOT);
        while (s.endsWith("!") || s.endsWith(".")) s = s.substring(0, s.length() - 1).stripTrailing();
        if (!s.startsWith("modo ")) return null;
        String resto = s.substring(5).strip();
        return switch (resto) {
            case "seguir", "ficar", "casa", "guarda" -> Modo.de(resto);
            default -> null;
        };
    }

    /** Linha para a IA e para o painel: "casa (12 64 -30, raio 6)". */
    public static String descrever(Modo m, String ponto, int raio) {
        Modo mm = m == null ? Modo.SEGUIR : m;
        return switch (mm) {
            case SEGUIR -> "seguir";
            case GUARDA -> "guarda";
            case FICAR, CASA -> mm.nome() + (ponto == null || ponto.isEmpty() ? "" : " (" + ponto + ", raio " + raio(raio) + ")");
        };
    }
}
