package com.kxinha.claudecompanion.vigia;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Detecta desvios apenas em expectativas ativas e observações novas do servidor.
 * Recebe números e fatos do adaptador; não consulta o mundo nem executa ações.
 */
public final class Vigia {
    public enum Categoria { DETERMINISTICA, DURACAO_PREVISTA, VARIAVEL }
    public enum Origem { REGRA_DO_JOGO, CALCULADORA, COSTUME_DO_MUNDO }
    public enum EstadoIncidente { ABERTO, RESOLVIDO, AGUARDANDO }
    public enum TipoLeitura { INATIVA, REPETIDA, INTERVALO, NORMAL, DESVIO, INCIDENTE }

    /** A rechecagem lê uma condição; este núcleo nunca consome material para testá-la. */
    public record PlanoResolucao(String condicao, long intervaloMs, String alternativa,
            String causaProvavel, List<String> opcoes) {
        public PlanoResolucao {
            condicao = texto(condicao);
            alternativa = texto(alternativa);
            causaProvavel = texto(causaProvavel);
            opcoes = List.copyOf(Objects.requireNonNull(opcoes, "opcoes"));
            if (condicao.isBlank() || intervaloMs <= 0)
                throw new IllegalArgumentException("incidente precisa de condição e prazo de rechecagem");
        }
    }

    public record Expectativa(String id, String alvo, String medida, String sintoma,
            double esperado, double toleranciaInicial, double toleranciaMinima,
            boolean ativa, Origem origem, Categoria categoria, long intervaloAmostraMs,
            PlanoResolucao plano) {
        public Expectativa {
            id = obrigatorio(id, "id");
            alvo = obrigatorio(alvo, "alvo");
            medida = obrigatorio(medida, "medida");
            sintoma = obrigatorio(sintoma, "sintoma");
            Objects.requireNonNull(origem, "origem");
            Objects.requireNonNull(categoria, "categoria");
            if (!Double.isFinite(esperado) || !Double.isFinite(toleranciaInicial)
                    || toleranciaInicial < 0 || !Double.isFinite(toleranciaMinima)
                    || toleranciaMinima <= 0 || intervaloAmostraMs < 0)
                throw new IllegalArgumentException("números da expectativa inválidos");
            if (plano == null) plano = new PlanoResolucao("observação normal novamente", 60_000,
                    "", "causa ainda incerta", List.of("esperar", "pedir ajuda"));
        }
    }

    public record Observacao(long tickServidor, long instanteRealMs, double valor, String prova) {
        public Observacao {
            if (!Double.isFinite(valor)) throw new IllegalArgumentException("observação não finita");
            prova = texto(prova);
        }
    }

    public record Incidente(long id, String alvo, List<String> sintomas, long abertoEm,
            String condicaoResolvido, long proximaRechecagem, long intervaloRechecagemMs,
            String alternativaEmUso,
            EstadoIncidente estado, int rechecagensSemResolver, String causaProvavel,
            List<String> provas, List<String> opcoes, String aviso) {
        public Incidente {
            sintomas = List.copyOf(sintomas);
            provas = List.copyOf(provas);
            opcoes = List.copyOf(opcoes);
        }
    }

    public record Resultado(TipoLeitura tipo, double desvio, boolean alarmeNovo, Incidente incidente) {}

    private static final int AMOSTRAS_P99 = 100;
    private static final int LIMITE_P99 = 2_048;
    private static final int LIMITE_PROVAS = 8;
    private final Map<String, EstadoExpectativa> expectativas = new HashMap<>();
    private final Map<String, List<EstadoExpectativa>> expectativasPorAlvo = new HashMap<>();
    private final Map<String, Incidente> incidentes = new HashMap<>();
    private final Map<String, Long> ultimoFalsoMarcado = new HashMap<>();
    private long inicioReal = Long.MIN_VALUE;
    private long ultimoReal = Long.MIN_VALUE;
    private int alarmes;
    private int falsosConfirmados;
    private long proximoIncidenteId = 1;

    private static final class EstadoExpectativa {
        final Expectativa definicao;
        final ToleranciaP99 tolerancia;
        boolean ativa;
        int desviosSeguidos;
        String primeiraProva = "";
        long ultimoTick = Long.MIN_VALUE;
        long ultimaAmostraMs = Long.MIN_VALUE;

        EstadoExpectativa(Expectativa e) {
            definicao = e;
            ativa = e.ativa();
            tolerancia = new ToleranciaP99(e.toleranciaInicial(), e.toleranciaMinima(),
                    AMOSTRAS_P99, LIMITE_P99);
        }
    }

    public void cadastrar(Expectativa e) {
        Objects.requireNonNull(e, "expectativa");
        EstadoExpectativa estado = new EstadoExpectativa(e);
        if (expectativas.putIfAbsent(e.id(), estado) != null)
            throw new IllegalArgumentException("expectativa repetida: " + e.id());
        expectativasPorAlvo.computeIfAbsent(e.alvo(), ignorado -> new ArrayList<>()).add(estado);
    }

    /** A ação encerrou: solta também o P99 deste canal. */
    public boolean removerExpectativa(String id) {
        EstadoExpectativa estado = expectativas.remove(id);
        if (estado == null) return false;
        String alvo = estado.definicao.alvo();
        List<EstadoExpectativa> canais = expectativasPorAlvo.get(alvo);
        canais.remove(estado);
        if (canais.isEmpty()) {
            expectativasPorAlvo.remove(alvo);
            Incidente incidente = incidentes.get(alvo);
            if (incidente != null && incidente.estado() == EstadoIncidente.RESOLVIDO)
                arquivarIncidente(alvo);
        }
        return true;
    }

    /** O histórico resolvido é persistido pelo adaptador antes de ser retirado da memória curta. */
    public boolean arquivarIncidente(String alvo) {
        Incidente incidente = incidentes.get(alvo);
        if (incidente == null) return false;
        if (incidente.estado() != EstadoIncidente.RESOLVIDO)
            throw new IllegalStateException("incidente ainda aberto: " + alvo);
        incidentes.remove(alvo);
        ultimoFalsoMarcado.remove(alvo);
        return true;
    }

    public void definirAtiva(String id, boolean ativa) {
        EstadoExpectativa estado = estado(id);
        estado.ativa = ativa;
        estado.desviosSeguidos = 0;
        estado.primeiraProva = "";
        estado.ultimoTick = Long.MIN_VALUE;
        estado.ultimaAmostraMs = Long.MIN_VALUE;
    }

    public Resultado observar(String id, Observacao obs) {
        EstadoExpectativa estado = estado(id);
        Objects.requireNonNull(obs, "observação");
        long agora = marcarTempo(obs.instanteRealMs());
        if (!estado.ativa) return new Resultado(TipoLeitura.INATIVA, 0, false, incidente(estado.definicao.alvo()));
        if (obs.tickServidor() <= estado.ultimoTick)
            return new Resultado(TipoLeitura.REPETIDA, 0, false, incidente(estado.definicao.alvo()));
        estado.ultimoTick = obs.tickServidor();
        if (estado.ultimaAmostraMs != Long.MIN_VALUE
                && agora - estado.ultimaAmostraMs < estado.definicao.intervaloAmostraMs()) {
            // Uma leitura intermediária normal quebra a sequência, mesmo quando a cadência
            // impede usá-la como nova amostra estatística ou segunda confirmação.
            if (Math.abs(obs.valor() - estado.definicao.esperado()) <= estado.tolerancia.valor()) {
                estado.desviosSeguidos = 0;
                estado.primeiraProva = "";
            }
            return new Resultado(TipoLeitura.INTERVALO, 0, false, incidente(estado.definicao.alvo()));
        }
        estado.ultimaAmostraMs = agora;
        double erro = Math.abs(obs.valor() - estado.definicao.esperado());
        double desvio = erro / estado.tolerancia.valor();
        if (desvio <= 1) {
            estado.desviosSeguidos = 0;
            estado.primeiraProva = "";
            if (!aprendizadoSuspenso(estado.definicao.alvo())) estado.tolerancia.registrarErroNormal(erro);
            return new Resultado(TipoLeitura.NORMAL, desvio, false, incidente(estado.definicao.alvo()));
        }
        estado.desviosSeguidos++;
        if (estado.desviosSeguidos < 2) {
            estado.primeiraProva = obs.prova();
            return new Resultado(TipoLeitura.DESVIO, desvio, false, incidente(estado.definicao.alvo()));
        }
        String alvo = estado.definicao.alvo();
        Incidente anterior = incidentes.get(alvo);
        boolean novo = anterior == null || anterior.estado() == EstadoIncidente.RESOLVIDO;
        Incidente atualizado = novo ? abrir(estado.definicao, estado.primeiraProva, obs.prova(), agora)
                : acrescentar(anterior, estado.definicao.sintoma(), obs.prova());
        incidentes.put(alvo, atualizado);
        if (novo) alarmes++;
        return new Resultado(TipoLeitura.INCIDENTE, desvio, novo, atualizado);
    }

    /** Recebe uma detecção que já exigiu duas observações novas, como HoraMundo. */
    public Resultado registrarConfirmado(String alvo, String sintoma, long instanteRealMs,
            String prova, PlanoResolucao plano) {
        alvo = obrigatorio(alvo, "alvo");
        sintoma = obrigatorio(sintoma, "sintoma");
        Objects.requireNonNull(plano, "plano");
        long agora = marcarTempo(instanteRealMs);
        Incidente anterior = incidentes.get(alvo);
        boolean novo = anterior == null || anterior.estado() == EstadoIncidente.RESOLVIDO;
        Incidente atualizado = novo ? abrir(alvo, sintoma, plano, texto(prova), agora)
                : acrescentar(anterior, sintoma, texto(prova));
        incidentes.put(alvo, atualizado);
        if (novo) alarmes++;
        return new Resultado(TipoLeitura.INCIDENTE, Double.NaN, novo, atualizado);
    }

    /** A sondagem da hora já confirmou duas leituras; sua primeira confirmação abre o incidente. */
    public Resultado registrarHora(String alvo, long instanteRealMs,
            HoraMundo.Resultado leitura, PlanoResolucao plano) {
        Objects.requireNonNull(leitura, "leitura da hora");
        if (!leitura.disparouAgora())
            return new Resultado(leitura.estado() == HoraMundo.Estado.HORA_PARADA
                    ? TipoLeitura.INCIDENTE : TipoLeitura.NORMAL, 0, false, incidente(alvo));
        return registrarConfirmado(alvo, "hora parada", instanteRealMs, leitura.pista(), plano);
    }

    public Incidente incidente(String alvo) {
        return incidentes.get(alvo);
    }

    public List<Incidente> incidentes() {
        return List.copyOf(incidentes.values());
    }

    public boolean aprendizadoSuspenso(String alvo) {
        Incidente i = incidentes.get(alvo);
        if (i != null && i.estado() != EstadoIncidente.RESOLVIDO) return true;
        for (EstadoExpectativa e : expectativasPorAlvo.getOrDefault(alvo, List.of()))
            if (e.ativa && e.desviosSeguidos > 0) return true;
        return false;
    }

    public double tolerancia(String id) {
        return estado(id).tolerancia.valor();
    }

    public int amostrasNormais(String id) {
        return estado(id).tolerancia.amostras();
    }

    /** O adaptador fornece o resultado da condição, sem que a rechecagem gaste recursos. */
    public Incidente rechecar(String alvo, long instanteRealMs, boolean condicaoAtendida) {
        Incidente atual = Objects.requireNonNull(incidentes.get(alvo), "incidente ausente");
        long agora = marcarTempo(instanteRealMs);
        if (atual.estado() == EstadoIncidente.RESOLVIDO || agora < atual.proximaRechecagem()) return atual;
        if (condicaoAtendida) {
            Incidente resolvido = new Incidente(atual.id(), atual.alvo(), atual.sintomas(), atual.abertoEm(),
                    atual.condicaoResolvido(), Long.MAX_VALUE, atual.intervaloRechecagemMs(),
                    atual.alternativaEmUso(),
                    EstadoIncidente.RESOLVIDO, atual.rechecagensSemResolver(), atual.causaProvavel(),
                    atual.provas(), atual.opcoes(), "");
            incidentes.put(alvo, resolvido);
            for (EstadoExpectativa e : expectativasPorAlvo.getOrDefault(alvo, List.of())) {
                e.desviosSeguidos = 0;
                e.primeiraProva = "";
            }
            return resolvido;
        }
        int tentativas = atual.rechecagensSemResolver() + 1;
        boolean aguardar = tentativas >= 3 && atual.alternativaEmUso().isBlank();
        String aviso = aguardar && atual.estado() != EstadoIncidente.AGUARDANDO
                ? "Causa provável: " + atual.causaProvavel()
                + "; prova: " + String.join("; ", atual.provas())
                + "; opções: " + String.join(", ", atual.opcoes()) : "";
        long proxima = somarSaturado(agora, atual.intervaloRechecagemMs());
        Incidente mantido = new Incidente(atual.id(), atual.alvo(), atual.sintomas(), atual.abertoEm(),
                atual.condicaoResolvido(), proxima, atual.intervaloRechecagemMs(),
                atual.alternativaEmUso(),
                aguardar ? EstadoIncidente.AGUARDANDO : EstadoIncidente.ABERTO, tentativas,
                atual.causaProvavel(), atual.provas(), atual.opcoes(), aviso);
        incidentes.put(alvo, mantido);
        return mantido;
    }

    public void marcarFalso(String alvo) {
        Incidente i = Objects.requireNonNull(incidentes.get(alvo), "incidente ausente");
        Long anterior = ultimoFalsoMarcado.put(alvo, i.id());
        if (anterior == null || anterior.longValue() != i.id()) falsosConfirmados++;
    }

    public double falsosPorHora() {
        if (inicioReal == Long.MIN_VALUE || ultimoReal <= inicioReal) return 0;
        return falsosConfirmados * 3_600_000.0 / (ultimoReal - inicioReal);
    }

    public int alarmes() { return alarmes; }

    private EstadoExpectativa estado(String id) {
        EstadoExpectativa e = expectativas.get(id);
        if (e == null) throw new IllegalArgumentException("expectativa desconhecida: " + id);
        return e;
    }

    private long marcarTempo(long instanteRealMs) {
        if (inicioReal == Long.MIN_VALUE) inicioReal = instanteRealMs;
        ultimoReal = Math.max(ultimoReal, instanteRealMs);
        return ultimoReal;
    }

    private Incidente abrir(Expectativa e, String primeiraProva, String prova, long agora) {
        var provas = new LinkedHashSet<String>();
        if (!primeiraProva.isBlank()) provas.add(primeiraProva);
        if (!prova.isBlank()) provas.add(prova);
        return abrir(e.alvo(), e.sintoma(), e.plano(), List.copyOf(provas), agora);
    }

    private Incidente abrir(String alvo, String sintoma, PlanoResolucao plano,
            String prova, long agora) {
        return abrir(alvo, sintoma, plano, prova.isBlank() ? List.of() : List.of(prova), agora);
    }

    private Incidente abrir(String alvo, String sintoma, PlanoResolucao plano,
            List<String> provas, long agora) {
        return new Incidente(proximoIncidenteId++, alvo, List.of(sintoma), agora, plano.condicao(),
                somarSaturado(agora, plano.intervaloMs()), plano.intervaloMs(),
                plano.alternativa(), EstadoIncidente.ABERTO, 0, plano.causaProvavel(),
                provas, plano.opcoes(), "");
    }

    private static Incidente acrescentar(Incidente atual, String sintoma, String prova) {
        var sintomas = new LinkedHashSet<>(atual.sintomas());
        sintomas.add(sintoma);
        var provas = new ArrayList<>(atual.provas());
        if (!prova.isBlank() && !provas.contains(prova) && provas.size() < LIMITE_PROVAS) provas.add(prova);
        return new Incidente(atual.id(), atual.alvo(), List.copyOf(sintomas), atual.abertoEm(),
                atual.condicaoResolvido(), atual.proximaRechecagem(), atual.intervaloRechecagemMs(),
                atual.alternativaEmUso(),
                atual.estado(), atual.rechecagensSemResolver(), atual.causaProvavel(), provas,
                atual.opcoes(), atual.aviso());
    }

    private static long somarSaturado(long a, long b) {
        return a > Long.MAX_VALUE - b ? Long.MAX_VALUE : a + b;
    }

    private static String obrigatorio(String texto, String nome) {
        String valor = texto(texto);
        if (valor.isBlank()) throw new IllegalArgumentException(nome + " vazio");
        return valor;
    }

    private static String texto(String texto) {
        return texto == null ? "" : texto.strip();
    }
}
