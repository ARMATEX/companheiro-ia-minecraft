package com.kxinha.claudecompanion.calc;

import java.util.Comparator;
import java.util.Map;
import java.util.Objects;

/** Calcula a viabilidade da volta no estado que existiria depois do próximo passo. */
public final class PontoRetorno {
    public static final double FOLGA = 1.30;

    public enum Decisao { CONTINUAR, VOLTAR_AGORA, NAO_FAZER_PASSO }

    /** Quantidades na mesma unidade, por exemplo usos de picareta ou blocos. */
    public record Recurso(double disponivel, double gastoNoPasso, double custoDaVoltaDepois,
            boolean passoFechaVolta) {
        public Recurso {
            numero("disponivel", disponivel);
            numero("gastoNoPasso", gastoNoPasso);
            numero("custoDaVoltaDepois", custoDaVoltaDepois);
        }

        public Recurso(double disponivel, double gastoNoPasso, double custoDaVoltaDepois) {
            this(disponivel, gastoNoPasso, custoDaVoltaDepois, false);
        }

        public double depoisDoPasso() {
            return disponivel - gastoNoPasso;
        }
    }

    public record Avaliacao(Decisao decisao, String recurso, double disponivelDepois,
            double minimoComFolga, String motivo) {
        public Avaliacao {
            Objects.requireNonNull(decisao);
            Objects.requireNonNull(motivo);
        }
    }

    private PontoRetorno() {}

    public static Avaliacao avaliar(Map<String, Recurso> recursos) {
        Objects.requireNonNull(recursos, "recursos");
        var ordenados = recursos.entrySet().stream().sorted(Comparator.comparing(Map.Entry::getKey)).toList();
        // Falta para executar o próprio passo prevalece sobre qualquer risco de volta.
        // Caso contrário, um recurso anterior na ordem poderia esconder a falta de ferramenta.
        for (var entry : ordenados) {
            String nome = Objects.requireNonNull(entry.getKey(), "nome do recurso");
            Recurso r = Objects.requireNonNull(entry.getValue(), nome);
            double apos = r.depoisDoPasso();
            if (apos < 0) {
                return new Avaliacao(Decisao.NAO_FAZER_PASSO, nome, apos, r.custoDaVoltaDepois() * FOLGA,
                        "falta " + nome + " para executar o próximo passo");
            }
        }
        for (var entry : ordenados) {
            String nome = entry.getKey();
            Recurso r = entry.getValue();
            double apos = r.depoisDoPasso();
            double minimo = r.custoDaVoltaDepois() * FOLGA;
            if (r.passoFechaVolta() && r.custoDaVoltaDepois() > 0 && apos <= minimo)
                return new Avaliacao(Decisao.NAO_FAZER_PASSO, nome, apos, minimo,
                        "o passo fecha a volta: falta " + nome);
        }
        for (var entry : ordenados) {
            String nome = entry.getKey();
            Recurso r = entry.getValue();
            double apos = r.depoisDoPasso();
            double minimo = r.custoDaVoltaDepois() * FOLGA;
            // Um recurso que a rota não exige não pode disparar 0 <= 0.
            if (r.custoDaVoltaDepois() > 0 && apos <= minimo) {
                return new Avaliacao(Decisao.VOLTAR_AGORA, nome, apos, minimo,
                        "limite da volta: " + nome);
            }
        }
        return new Avaliacao(Decisao.CONTINUAR, "", 0, 0, "recursos suficientes depois do passo");
    }

    private static void numero(String nome, double valor) {
        if (!Double.isFinite(valor) || valor < 0) throw new IllegalArgumentException(nome + " deve ser finito e >= 0");
    }
}
