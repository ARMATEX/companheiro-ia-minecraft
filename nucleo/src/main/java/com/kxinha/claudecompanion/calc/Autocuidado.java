package com.kxinha.claudecompanion.calc;

import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Uma vez por segundo, com a tarefa rodando: segue, para um pouco para se curar, volta para onde ela começou,
 * repõe a picareta enquanto ainda tem como sair ou, sem saída, tem medo. Só decide; quem anda é o jogo, e os reflexos (luta, lava, fome) mandam antes. Para não largar tarefa boa por
 * alarme falso, a falta precisa aparecer em 3 olhadas seguidas.
 */
public final class Autocuidado {
    public enum Ordem { SEGUIR, DESCANSAR, VOLTAR, REPOR, SEGURAR }

    static final int CONFIRMACOES = 3;
    /**
     * Acima desta parte da vida cheia ele sempre segue. A conta olha o passado (uma luta já curada) e o que pode vir (um
     * monstro só à vista): com vida de sobra, parar a tarefa por isso custa mais do que protege.
     */
    static final double VIDA_DE_SOBRA = 0.6;
    /** Cura além do mínimo antes de seguir, para não parar de novo logo em seguida. */
    static final double SOBRA_DE_VIDA = 2;

    /**
     * volta: ticks até o começo da tarefa, já contando o próximo passo; niveis: subidas nela que pedem bloco ou escada
     * cavada. usosPicareta: -1 quando a tarefa não gasta picareta. refaz: dá para fazer outra aqui mesmo. progresso: muda
     * quando a tarefa anda.
     */
    public record Quadro(long tarefa, double vida, double vidaMaxima, double danoPorMinuto, double golpe, double volta, int niveis,
            int blocos, int usosPicareta, int gastoPicareta, boolean podeCurar, boolean refaz, long progresso) {}

    /** falta: "vida", "picareta" ou vazio. conta: o risco em números, numa frase. segura: nada falta, é um bom ponto para a caixa-preta lembrar. */
    public record Decisao(Ordem ordem, String falta, String conta, String aviso, boolean segura) {}

    private long tarefa = -1;
    private String vista = "";
    private int seguidas;
    /** A última volta: por qual falta e com quanto feito. */
    private String voltou = "";
    private long progressoNaVolta;
    private final Set<String> avisadas = new HashSet<>();

    private static Calculadora.ResultadoVida vida(Quadro q) {
        return Calculadora.avaliarVida(new Calculadora.Vida(Math.min(q.vida(), q.vidaMaxima()), q.vidaMaxima(), 0, 0, 0,
                q.danoPorMinuto(), 0, q.volta() / 1200, q.golpe()));
    }

    public Decisao avaliar(Quadro q, Calculadora.Autorizacao autorizacao) {
        if (q.tarefa() != tarefa) {
            tarefa = q.tarefa();
            vista = voltou = "";
            seguidas = 0;
            avisadas.clear();
        }
        var v = vida(q);
        PontoRetorno.Avaliacao retorno = null;
        if (v.acao() != Calculadora.AcaoVida.CONTINUAR && q.vida() <= VIDA_DE_SOBRA * q.vidaMaxima())
            retorno = new PontoRetorno.Avaliacao(PontoRetorno.Decisao.VOLTAR_AGORA, "vida", q.vida(), v.vidaMinima(), "limite da volta: vida");
        else if (q.usosPicareta() >= 0 && !q.refaz()) {
            // Sem bloco para subir onde caiu, sobe cavando escada: 3 blocos por nível.
            var r = PontoRetorno.avaliar(Map.of("picareta",
                    new PontoRetorno.Recurso(q.usosPicareta(), 0, 3.0 * Math.max(0, q.niveis() - q.blocos()) + q.gastoPicareta())));
            if (q.niveis() > q.blocos() && r.decisao() != PontoRetorno.Decisao.CONTINUAR) retorno = r;
        }
        if (retorno == null) {
            seguidas = 0;
            vista = "";
            return new Decisao(Ordem.SEGUIR, "", "", "", true);
        }
        String falta = retorno.recurso();
        seguidas = falta.equals(vista) ? seguidas + 1 : 1;
        vista = falta;
        if (seguidas < CONFIRMACOES) return new Decisao(Ordem.SEGUIR, falta, "", "", false);
        boolean porVida = falta.equals("vida");
        var risco = new Calculadora.RiscoNumerico(porVida ? "Vida" : "Picareta", Math.max(0, retorno.disponivelDepois()), retorno.minimoComFolga(),
                porVida ? v.danoPrevisto() : 0, porVida ? q.golpe() : 0);
        if (autorizacao != null && autorizacao.valePara(q.tarefa()))
            return new Decisao(Ordem.SEGUIR, falta, "", Calculadora.avaliarRetorno(q.tarefa(), "tarefa", retorno, autorizacao, risco).aviso(), false);
        // Comendo ou com fome cheia ele se cura parado, sem perder a viagem.
        if (porVida && q.podeCurar()) return new Decisao(Ordem.DESCANSAR, falta, "", "", false);
        seguidas = 0;
        if (falta.equals(voltou) && q.progresso() == progressoNaVolta) {
            voltou = "";
            return new Decisao(Ordem.SEGURAR, falta, conta(risco, porVida), "", false);
        }
        voltou = falta;
        progressoNaVolta = q.progresso();
        String conta = conta(risco, porVida);
        if (!porVida) return new Decisao(Ordem.REPOR, falta, conta, "", false);
        return new Decisao(Ordem.VOLTAR, falta, conta, avisadas.add(falta) ? conta + " Vou voltar para onde comecei. Se quiser que eu siga, diga 'continue mesmo assim'." : "", false);
    }

    /** Já dá para parar de descansar. */
    public static boolean descansou(Quadro q) {
        return q.vida() >= vidaParaSeguir(q);
    }

    /** Vida com que o medo passa: a que basta para a volta, ou a de sobra, com que ele sempre segue. */
    public static double vidaSemMedo(Quadro q) {
        return Math.min(vidaParaSeguir(q), VIDA_DE_SOBRA * q.vidaMaxima() + 1);
    }

    /** Até onde curar antes de seguir. */
    public static double vidaParaSeguir(Quadro q) {
        return Math.min(q.vidaMaxima(), vida(q).vidaMinima() + SOBRA_DE_VIDA);
    }

    private static String conta(Calculadora.RiscoNumerico r, boolean porVida) {
        return String.format(Locale.ROOT, porVida ? "Vida %.1f; a volta pede %.1f (%.1f de dano previsto + golpe de %.1f)." : "%5$s com %.0f usos; a volta pede %.0f.",
                r.disponivel(), r.necessario(), r.danoPrevisto(), r.golpeEfetivo(), r.nome());
    }
}
