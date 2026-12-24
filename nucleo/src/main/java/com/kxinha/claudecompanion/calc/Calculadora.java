package com.kxinha.claudecompanion.calc;

import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

import com.kxinha.claudecompanion.bot.CustoRota;
import com.kxinha.claudecompanion.bot.Ferramenta;

/** Contas puras de tempo, vida, rota e decisão de retorno de uma tarefa. */
public final class Calculadora {
    public enum AcaoVida { CONTINUAR, PROTEGER, COMER_E_CURAR, BUSCAR_PROTECAO_OU_ROTA }
    public enum AcaoTarefa { CONTINUAR, VOLTAR_AGORA, NAO_FAZER_PASSO }

    public record Vida(double projetada, double maxima, double fome, int comidas,
            double fomePorComida, double danoPorMinutoNaIda, double mediaDoAmbiente,
            double minutosDaVolta, double golpeEfetivo) {
        public Vida {
            if (!Double.isFinite(projetada)) throw new IllegalArgumentException("vida projetada deve ser finita");
            numero("vida máxima", maxima);
            numero("fome", fome);
            numero("fome por comida", fomePorComida);
            numero("dano na ida", danoPorMinutoNaIda);
            numero("dano do ambiente", mediaDoAmbiente);
            numero("minutos da volta", minutosDaVolta);
            numero("golpe efetivo", golpeEfetivo);
            if (maxima <= 0 || projetada > maxima || fome > 20 || comidas < 0)
                throw new IllegalArgumentException("vida, fome ou comida fora do intervalo");
        }
    }

    public record ResultadoVida(AcaoVida acao, double danoPrevisto, double vidaMinima,
            double curaPossivel) {}

    public record Rota(String nome, double segundos, boolean viavel) {
        public Rota {
            Objects.requireNonNull(nome);
            numero("tempo da rota", segundos);
        }
    }

    /** A autorização pertence a uma tarefa e cobre todos os riscos até ela terminar. */
    public static final class Autorizacao {
        private final long tarefaId;
        private boolean ativa = true;
        private double ultimoIndiceAvisado = Double.NaN;

        public Autorizacao(long tarefaId) {
            if (tarefaId < 0) throw new IllegalArgumentException("id da tarefa");
            this.tarefaId = tarefaId;
        }

        public boolean valePara(long id) {
            return ativa && tarefaId == id;
        }

        public void encerrar() {
            ativa = false;
        }

        boolean avisar(double indice) {
            if (Double.isNaN(ultimoIndiceAvisado) || indice >= ultimoIndiceAvisado * 1.20) {
                ultimoIndiceAvisado = indice;
                return true;
            }
            return false;
        }
    }

    public record RiscoNumerico(String nome, double disponivel, double necessario,
            double danoPrevisto, double golpeEfetivo) {
        public RiscoNumerico {
            Objects.requireNonNull(nome);
            numero("disponível", disponivel);
            numero("necessário", necessario);
            numero("dano previsto", danoPrevisto);
            numero("golpe efetivo", golpeEfetivo);
        }

        double indice() {
            return necessario / Math.max(0.001, disponivel);
        }
    }

    public record ResultadoTarefa(AcaoTarefa acao, boolean pausar, String motivo, String aviso) {}

    private Calculadora() {}

    public static double tempoAndar(double blocos, boolean correndo) {
        numero("blocos", blocos);
        return blocos * CustoRota.passo(correndo) / 20;
    }

    public static double tempoFundir(int itens) {
        if (itens < 0) throw new IllegalArgumentException("itens");
        return itens * Ferramenta.FUNDIR / 20.0;
    }

    /** Usa a taxa mais alta entre a ida e o ambiente, sem dividir pelo dano do inimigo. */
    public static ResultadoVida avaliarVida(Vida v) {
        Objects.requireNonNull(v);
        double dano = Math.max(v.danoPorMinutoNaIda(), v.mediaDoAmbiente()) * v.minutosDaVolta();
        double minimo = dano + v.golpeEfetivo();
        if (!Double.isFinite(dano) || !Double.isFinite(minimo))
            throw new IllegalArgumentException("dano previsto fora do intervalo finito");
        if (minimo > v.maxima())
            return new ResultadoVida(AcaoVida.BUSCAR_PROTECAO_OU_ROTA, dano, minimo, 0);
        if (v.projetada() <= 0)
            return new ResultadoVida(AcaoVida.BUSCAR_PROTECAO_OU_ROTA, dano, minimo, 0);
        if (v.projetada() > minimo)
            return new ResultadoVida(AcaoVida.CONTINUAR, dano, minimo, 0);
        // Conservador: mesmo com fome 19–20, sem comida não presumimos que a regeneração natural
        // ocorrerá a tempo da volta; ela depende de saturação, tempo e dano durante o percurso.
        double fomeParaCura = Math.max(0, v.fome() - 18) + v.comidas() * v.fomePorComida();
        double cura = v.comidas() > 0 ? Math.min(v.maxima() - v.projetada(), fomeParaCura / 1.5) : 0;
        if (cura > 0 && v.projetada() + cura > minimo)
            return new ResultadoVida(AcaoVida.COMER_E_CURAR, dano, minimo, cura);
        return new ResultadoVida(AcaoVida.PROTEGER, dano, minimo, cura);
    }

    public static double danoEmSegundos(double danoPorSegundo, double segundos) {
        numero("dano por segundo", danoPorSegundo);
        numero("segundos", segundos);
        double produto = danoPorSegundo * segundos;
        return Double.isFinite(produto) ? produto : Double.MAX_VALUE;
    }

    /** O que um golpe tira de verdade, pela conta de armadura do jogo (CombatRules). */
    public static double golpe(double dano, double armadura, double dureza) {
        double protege = Math.max(armadura / 5, Math.min(20, armadura - dano / (2 + dureza / 4)));
        return dano * (1 - Math.max(0, Math.min(20, protege)) / 25);
    }

    /** Troca só se a outra rota viável economizar pelo menos 20%; rota atual inviável não tem histerese. */
    public static Rota escolherRota(Rota atual, List<Rota> alternativas) {
        Objects.requireNonNull(alternativas);
        Rota melhor = alternativas.stream().filter(Rota::viavel).min(Comparator.comparingDouble(Rota::segundos)).orElse(null);
        if (atual == null || !atual.viavel()) return melhor;
        if (melhor == null || melhor.segundos() > atual.segundos() * 0.80) return atual;
        return melhor;
    }

    /** A tarefa atual decide voltar por si; nenhuma tarefa de retorno disputa a fila. */
    public static ResultadoTarefa avaliarRetorno(long tarefaId, String tipo,
            PontoRetorno.Avaliacao retorno, Autorizacao autorizacao, RiscoNumerico risco) {
        Objects.requireNonNull(tipo);
        Objects.requireNonNull(retorno);
        // Aceitar risco não cria a ferramenta ou o bloco necessário para executar o passo.
        if (retorno.disponivelDepois() < 0)
            return new ResultadoTarefa(AcaoTarefa.NAO_FAZER_PASSO, true,
                    tipo + " bloqueada: " + retorno.motivo(), "");
        if (retorno.decisao() == PontoRetorno.Decisao.CONTINUAR)
            return new ResultadoTarefa(AcaoTarefa.CONTINUAR, false, "", "");
        if (autorizacao == null || !autorizacao.valePara(tarefaId))
            return new ResultadoTarefa(retorno.decisao() == PontoRetorno.Decisao.NAO_FAZER_PASSO
                    ? AcaoTarefa.NAO_FAZER_PASSO : AcaoTarefa.VOLTAR_AGORA, true,
                    tipo + " pausada: " + retorno.motivo(), "");
        RiscoNumerico dados = risco == null
                ? new RiscoNumerico(retorno.recurso(), Math.max(0, retorno.disponivelDepois()),
                        retorno.minimoComFolga(), 0, 0) : risco;
        String aviso = autorizacao.avisar(dados.indice()) ? aviso(dados) : "";
        return new ResultadoTarefa(AcaoTarefa.CONTINUAR, false,
                "continue mesmo assim autorizado para esta tarefa", aviso);
    }

    private static String aviso(RiscoNumerico r) {
        String s = r.nome().equalsIgnoreCase("vida")
                ? String.format(Locale.ROOT, "Vida %.1f; a volta pede %.1f (%.1f de dano previsto + golpe de %.1f). Sigo porque você mandou.",
                        r.disponivel(), r.necessario(), r.danoPrevisto(), r.golpeEfetivo())
                : String.format(Locale.ROOT, "%s %.1f; a volta pede %.1f. Sigo porque você mandou.",
                        r.nome(), r.disponivel(), r.necessario());
        return s.length() <= 200 ? s : s.substring(0, 200);
    }

    private static void numero(String nome, double valor) {
        if (!Double.isFinite(valor) || valor < 0) throw new IllegalArgumentException(nome + " deve ser finito e >= 0");
    }
}
