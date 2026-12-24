package com.kxinha.claudecompanion.vigia;

/**
 * Sonda pura da regra de avanço da hora do mundo. O adaptador fornece relógio real monotônico,
 * contador de ticks processados e hora total do mundo, sem consultar o jogo nesta classe.
 */
public final class HoraMundo {
    public static final long INTERVALO_REAL_MS = 20_000;
    public static final double FRACAO_MINIMA_PADRAO = 0.10;

    public enum Estado { AGUARDANDO, NORMAL, SUSPEITA, ESPERADO_PARADO, HORA_PARADA }

    public record Sonda(long instanteRealMs, long tickServidor, long horaMundo,
            boolean advanceTime, boolean botDormindo, boolean eventoAguardandoJogador) {}

    public record Resultado(Estado estado, boolean sondagemNova, boolean disparouAgora,
            int leiturasSemAvanco, long avancoHora, long avancoTicks, String pista) {}

    private final double fracaoMinimaAvanco;
    private boolean inicializada;
    private boolean regraLigada;
    private boolean incidenteJaDisparou;
    private long ultimoInstanteRealMs;
    private long ultimoTickServidor;
    private long ultimaHoraMundo;
    private int leiturasSemAvanco;

    public HoraMundo() {
        this(FRACAO_MINIMA_PADRAO);
    }

    /** Menor fração aceitável entre avanço da hora e ticks processados; cobre /time set repetido. */
    public HoraMundo(double fracaoMinimaAvanco) {
        if (!Double.isFinite(fracaoMinimaAvanco) || fracaoMinimaAvanco <= 0 || fracaoMinimaAvanco > 1)
            throw new IllegalArgumentException("fracaoMinimaAvanco deve estar em (0, 1]");
        this.fracaoMinimaAvanco = fracaoMinimaAvanco;
    }

    public Resultado observar(Sonda s) {
        if (s == null) throw new NullPointerException("sonda");
        long instante = inicializada ? Math.max(s.instanteRealMs(), ultimoInstanteRealMs) : s.instanteRealMs();

        // A regra desligada torna a hora imóvel uma expectativa correta, inclusive se a sonda
        // ainda não venceu. Ao religar, começamos uma nova sequência de duas observações.
        if (!s.advanceTime()) {
            atualizarBase(instante, s);
            regraLigada = false;
            zerarSequencia();
            return resultado(Estado.ESPERADO_PARADO, false, false, 0, 0, "esperado parado: avanço da hora desligado");
        }
        if (!inicializada || !regraLigada) {
            atualizarBase(instante, s);
            regraLigada = true;
            zerarSequencia();
            return resultado(Estado.AGUARDANDO, false, false, 0, 0, "");
        }
        if (s.tickServidor() < ultimoTickServidor) {
            atualizarBase(instante, s);
            zerarSequencia();
            return resultado(Estado.AGUARDANDO, false, false, 0, 0, "");
        }
        if (instante - ultimoInstanteRealMs < INTERVALO_REAL_MS || s.tickServidor() == ultimoTickServidor)
            return resultado(Estado.AGUARDANDO, false, false, 0, 0, "");

        long avancoTicks = s.tickServidor() - ultimoTickServidor;
        long avancoHora = s.horaMundo() - ultimaHoraMundo;
        atualizarBase(instante, s);
        if (avancoHora < avancoTicks * fracaoMinimaAvanco) {
            if (leiturasSemAvanco < 2) leiturasSemAvanco++;
        } else {
            zerarSequencia();
        }
        if (leiturasSemAvanco >= 2) {
            boolean novo = !incidenteJaDisparou;
            incidenteJaDisparou = true;
            String pista = "hora parada: esperar amanhecer não adianta enquanto a hora não avança";
            if (s.botDormindo() || s.eventoAguardandoJogador())
                pista += "; você conta como jogador; um evento pode estar esperando por você";
            return resultado(Estado.HORA_PARADA, true, novo, avancoHora, avancoTicks, pista);
        }
        return resultado(leiturasSemAvanco == 1 ? Estado.SUSPEITA : Estado.NORMAL,
                true, false, avancoHora, avancoTicks, "");
    }

    private void atualizarBase(long instante, Sonda s) {
        inicializada = true;
        ultimoInstanteRealMs = instante;
        ultimoTickServidor = s.tickServidor();
        ultimaHoraMundo = s.horaMundo();
    }

    private void zerarSequencia() {
        leiturasSemAvanco = 0;
        incidenteJaDisparou = false;
    }

    private Resultado resultado(Estado estado, boolean nova, boolean disparou,
            long avancoHora, long avancoTicks, String pista) {
        return new Resultado(estado, nova, disparou, leiturasSemAvanco, avancoHora, avancoTicks, pista);
    }
}
