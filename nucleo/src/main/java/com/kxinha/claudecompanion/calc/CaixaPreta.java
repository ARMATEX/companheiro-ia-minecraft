package com.kxinha.claudecompanion.calc;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

/**
 * Histórico curto para investigar uma morte. Recebe fatos já observados pelo adaptador do jogo;
 * nunca transforma o último ponto seguro em prova de culpa.
 *
 * <p>Usar na thread do servidor. Horários fora de ordem são ajustados ao último instante
 * e registrados como aviso, sem interromper o tick. Fatos atrasados não entram na inferência
 * causal. A janela tem duração e número de
 * entradas limitados; a última decisão segura e a mudança externa relevante ficam fora do anel.
 */
public final class CaixaPreta {
    public static final long JANELA_MS = 60_000;
    public static final int MAX_EVENTOS = 1_200;

    public enum Tipo { DECISAO_SEGURA, ESCOLHA_ROTA, DANO, MUDANCA_EXTERNA, AMBIENTE, OUTRO, MORTE, AVISO }
    public enum Classificacao { HIPOTESE }
    public enum Confianca { BAIXA, MEDIA, ALTA }

    public record Evento(long instanteMs, Tipo tipo, String alvo, String descricao, boolean foraDeOrdem) {
        public Evento {
            Objects.requireNonNull(tipo, "tipo");
            alvo = curto(alvo);
            descricao = curto(descricao);
        }

        public Evento(long instanteMs, Tipo tipo, String alvo, String descricao) {
            this(instanteMs, tipo, alvo, descricao, false);
        }
    }

    public record DecisaoSegura(long instanteMs, String alvo, String descricao) {
        public DecisaoSegura {
            alvo = curto(alvo);
            descricao = curto(descricao);
        }
    }

    public record RegistroMorte(long instanteMs, List<Evento> janela,
            DecisaoSegura ultimaDecisaoSegura, Classificacao classificacao,
            Confianca confianca, String causa, List<String> evidencias,
            boolean decisaoMarcadaComoErro, boolean regraCriada) {
        public RegistroMorte {
            janela = List.copyOf(janela);
            evidencias = List.copyOf(evidencias);
        }

        public String texto() {
            String texto = classificacao + " (confiança " + confianca + "): " + causa;
            if (!evidencias.isEmpty()) texto += "; evidência: " + String.join("; ", evidencias);
            return texto;
        }

        /** Só a hipótese, curta: vai em todo turno da IA, uma por morte lembrada. */
        public String resumo() {
            String s = "likely cause (a guess): " + causa;
            return s.length() > 200 ? s.substring(0, 200) : s;
        }

        /** Uma morte, para ler: a hipótese, a última decisão segura e o último minuto. */
        public String relatorio(String onde) {
            StringBuilder b = new StringBuilder("## Morte em ").append(DIA.format(Instant.ofEpochMilli(instanteMs))).append(", ").append(onde)
                    .append("\n\n").append(texto()).append("\n\n");
            if (ultimaDecisaoSegura != null) b.append("Última decisão segura: ").append(DIA.format(Instant.ofEpochMilli(ultimaDecisaoSegura.instanteMs())))
                    .append(", ").append(ultimaDecisaoSegura.descricao()).append("\n\n");
            for (Evento e : janela) b.append("- ").append(SEGUNDO.format(Instant.ofEpochMilli(e.instanteMs()))).append(' ')
                    .append(e.tipo().name().toLowerCase(Locale.ROOT)).append(e.alvo().isEmpty() ? "" : " " + e.alvo()).append(": ").append(e.descricao()).append('\n');
            return b.append('\n').toString();
        }
    }

    private static final DateTimeFormatter HORA = DateTimeFormatter.ofPattern("HH:mm", Locale.ROOT)
            .withZone(ZoneId.systemDefault());
    private static final DateTimeFormatter DIA = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss", Locale.ROOT).withZone(ZoneId.systemDefault());
    private static final DateTimeFormatter SEGUNDO = DateTimeFormatter.ofPattern("HH:mm:ss", Locale.ROOT).withZone(ZoneId.systemDefault());
    private final ArrayDeque<Evento> eventos = new ArrayDeque<>(MAX_EVENTOS);
    private DecisaoSegura ultimaDecisaoSegura;
    private Evento ultimaMudancaExternaRelevante;
    private long ultimoInstante = Long.MIN_VALUE;

    public void registrar(long instanteMs, Tipo tipo, String alvo, String descricao) {
        Objects.requireNonNull(tipo, "tipo");
        boolean foraDeOrdem = instanteMs < ultimoInstante;
        long instanteNormalizado = prepararInstante(instanteMs);
        Evento evento = new Evento(instanteNormalizado, tipo, alvo, descricao, foraDeOrdem);
        adicionar(evento);
        if (!foraDeOrdem && tipo == Tipo.MUDANCA_EXTERNA && mudancaNoAlvoSeguro(evento))
            ultimaMudancaExternaRelevante = evento;
    }

    public void registrarDecisaoSegura(long instanteMs, String alvo, String descricao) {
        boolean foraDeOrdem = instanteMs < ultimoInstante;
        registrar(instanteMs, Tipo.DECISAO_SEGURA, alvo, descricao);
        if (!foraDeOrdem) {
            ultimaDecisaoSegura = new DecisaoSegura(instanteMs, alvo, descricao);
            ultimaMudancaExternaRelevante = null;
        }
    }

    /** Cópia imutável da janela corrente, inclusive para persistir imediatamente após uma morte. */
    public List<Evento> janela(long instanteMs) {
        prepararInstante(instanteMs);
        return List.copyOf(eventos);
    }

    private long prepararInstante(long instanteMs) {
        boolean foraDeOrdem = instanteMs < ultimoInstante;
        long normalizado = Math.max(instanteMs, ultimoInstante);
        ultimoInstante = normalizado;
        long inicio = normalizado - JANELA_MS;
        while (!eventos.isEmpty() && eventos.peekFirst().instanteMs() < inicio) eventos.removeFirst();
        if (foraDeOrdem)
            adicionar(new Evento(normalizado, Tipo.AVISO, "", "AVISO fora de ordem"));
        return normalizado;
    }

    private void adicionar(Evento evento) {
        if (eventos.size() == MAX_EVENTOS) eventos.removeFirst();
        eventos.addLast(evento);
    }

    private boolean mudancaNoAlvoSeguro(Evento evento) {
        return ultimaDecisaoSegura != null
                && evento.instanteMs() >= ultimaDecisaoSegura.instanteMs()
                && (ultimaDecisaoSegura.alvo().isEmpty()
                || ultimaDecisaoSegura.alvo().equals(evento.alvo()));
    }

    public DecisaoSegura ultimaDecisaoSegura() {
        return ultimaDecisaoSegura;
    }

    /** Cria evidências e uma hipótese; nenhuma decisão é marcada como erro por inferência temporal. */
    public RegistroMorte morte(long instanteMs, String causaInformada) {
        registrar(instanteMs, Tipo.MORTE, "", causaInformada);
        long instanteNormalizado = ultimoInstante;
        List<Evento> janela = janela(instanteNormalizado);
        Evento mudanca = ultimaMudancaExternaRelevante;
        Evento rotaLava = null;
        int danosLava = 0;
        for (Evento evento : janela) {
            if (evento.foraDeOrdem()) continue;
            if (evento.tipo() == Tipo.MUDANCA_EXTERNA
                    && (ultimaDecisaoSegura == null || mudancaNoAlvoSeguro(evento))
                    && (mudanca == null || evento.instanteMs() > mudanca.instanteMs())) mudanca = evento;
            if (evento.tipo() == Tipo.ESCOLHA_ROTA) {
                rotaLava = contemLava(evento) ? evento : null;
                danosLava = 0;
            }
            if (evento.tipo() == Tipo.DANO && rotaLava != null && contemLava(evento)) danosLava++;
        }

        String causa;
        Confianca confianca;
        List<String> evidencias = new ArrayList<>();
        if (rotaLava != null && danosLava >= 2) {
            causa = "lava após rota escolhida com lava";
            evidencias.add("rota em " + hora(rotaLava.instanteMs()) + ": " + rotaLava.descricao());
            evidencias.add(danosLava + " danos de lava na janela de 60 s");
            confianca = Confianca.ALTA;
        } else if (mudanca != null) {
            String seguro = ultimaDecisaoSegura == null ? "sem decisão segura registrada"
                    : "decisão segura em " + hora(ultimaDecisaoSegura.instanteMs());
            causa = seguro + "; mudança externa no " + mostrarAlvo(mudanca.alvo())
                    + " às " + hora(mudanca.instanteMs());
            evidencias.add(mudanca.descricao());
            confianca = Confianca.MEDIA;
        } else {
            causa = "causa ainda incerta";
            if (ultimaDecisaoSegura != null)
                evidencias.add("última decisão segura em " + hora(ultimaDecisaoSegura.instanteMs()));
            if (causaInformada != null && !causaInformada.isBlank())
                evidencias.add("morte informada: " + curto(causaInformada));
            confianca = Confianca.BAIXA;
        }
        return new RegistroMorte(instanteNormalizado, janela, ultimaDecisaoSegura,
                Classificacao.HIPOTESE, confianca, causa, evidencias, false, false);
    }

    /** O arquivo com a morte nova na frente e no máximo esta quantidade delas. */
    public static String juntar(String antigo, String nova, int maximo) {
        String[] l = (nova + (antigo == null ? "" : antigo)).split("(?m)^(?=## Morte em )");
        StringBuilder b = new StringBuilder();
        int n = 0;
        for (String m : l) if (m.startsWith("## Morte em ") && n++ < maximo) b.append(m);
        return b.toString();
    }

    private static boolean contemLava(Evento evento) {
        return (evento.alvo() + " " + evento.descricao()).toLowerCase(Locale.ROOT).contains("lava");
    }

    private static String mostrarAlvo(String alvo) {
        return alvo.isBlank() ? "local afetado" : alvo;
    }

    private static String hora(long instanteMs) {
        return HORA.format(Instant.ofEpochMilli(instanteMs));
    }

    private static String curto(String texto) {
        if (texto == null) return "";
        String limpo = texto.strip().replace('\n', ' ').replace('\r', ' ');
        return limpo.length() > 200 ? limpo.substring(0, 200) : limpo;
    }
}
