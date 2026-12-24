package com.kxinha.claudecompanion.painel;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

import com.kxinha.claudecompanion.diario.DiarioAtividade.Evento;

/**
 * Analise geral das tarefas a partir dos eventos do diario de atividade. Pura (Java 17, sem net.minecraft).
 * A mesma conta existe em JavaScript em painel.html (para o visualizador offline); mudou aqui, mude la.
 * <ul>
 * <li>tempo ativo (estado fazendo) x pausado (pausada, bloqueada, aguardando), recortado no periodo;</li>
 * <li>rendimento: itens ganhos na mochila durante a tarefa por minuto ativo;</li>
 * <li>falhas e causas: acoes que falharam e bloqueios, com o motivo;</li>
 * <li>blocos quebrados por motivo (coletar/passagem);</li>
 * <li>IA: turnos, tokens, tokens por objetivo cumprido (tarefa de topo concluida), propostas aceitas/descartadas;</li>
 * <li>alarmes do vigia (VIGIA*, ANOMALIA*).</li>
 * </ul>
 */
public final class Analise {
    private Analise() {}

    static final Set<String> PAUSADO = Set.of("pausada", "bloqueada", "aguardando");

    /** Filtro: periodo [desde, ate] em ms (0 = sem limite) e estados finais aceitos (vazio = todos). */
    public record Filtro(long desde, long ate, Set<String> estados) {
        public Filtro {
            estados = estados == null ? Set.of() : Set.copyOf(estados);
        }

        public static Filtro tudo() {
            return new Filtro(0, 0, Set.of());
        }

        boolean dentro(long ms) {
            return (desde == 0 || ms >= desde) && (ate == 0 || ms <= ate);
        }
    }

    public static final class PorTarefa {
        public long id, pai;
        public String tipo = "", args = "", estado = "", pedido = "";
        public long criadaMs, ativoMs, pausadoMs;
        public int uteis, falhas, coletar, passagem, retomadas;
        public double porMin;
        public Map<String, Integer> causas = new TreeMap<>();
        private String est = "";
        private long desdeMs;
    }

    public static final class Total {
        public int tarefas, concluidas, objetivosCumpridos, bloqueadas;
        public long ativoMs, pausadoMs;
        public int uteis, falhas, coletar, passagem;
        public double porMin;
        public Map<String, Integer> causas = new TreeMap<>();
        public int iaTurnos, iaErros;
        public long iaTokens, iaMs;
        public double iaCustoUsd;
        public long tokensPorObjetivo;
        public int iaAceitas, iaDescartadas;
        public int alarmes;
        public Map<String, Integer> alarmesPorTipo = new TreeMap<>();
        public int eventos;
        public long primeiroMs, ultimoMs;
    }

    public record Resultado(Total total, List<PorTarefa> tarefas) {}

    public static Resultado analisar(List<Evento> eventos, long agoraMs, Filtro f) {
        Map<Long, PorTarefa> por = new LinkedHashMap<>();
        Total t = new Total();
        for (Evento e : eventos) {
            boolean no = f.dentro(e.ms());
            if (no) {
                t.eventos++;
                if (t.primeiroMs == 0) t.primeiroMs = e.ms();
                t.ultimoMs = e.ms();
            }
            String tipo = e.tipo();
            switch (tipo) {
                case "TAREFA" -> {
                    long id = num(e.get("id"));
                    if (id == 0) continue;
                    PorTarefa p = por.computeIfAbsent(id, k -> nova(k, e));
                    if (!e.s("tarefaTipo").isEmpty()) p.tipo = e.s("tarefaTipo");
                    if (!e.s("args").isEmpty()) p.args = e.s("args");
                    if (!e.s("pedido").isEmpty()) p.pedido = e.s("pedido");
                    if (e.get("pai") != null) p.pai = num(e.get("pai"));
                    fechar(p, e.ms(), f);
                    String para = e.s("para");
                    if (no && para.equals("fazendo") && PAUSADO.contains(p.est)) p.retomadas++;
                    if (no && para.equals("bloqueada")) p.causas.merge("bloqueada: " + curto(e.s("motivo")), 1, Integer::sum);
                    p.est = para;
                    p.estado = para;
                    p.desdeMs = e.ms();
                }
                case "ITEM" -> {
                    if (!no) continue;
                    PorTarefa p = por.get(num(e.get("tarefa")));
                    if (p == null) continue;
                    Object d = e.get("delta");
                    if (d instanceof Map<?, ?> m) for (Object v : m.values()) if (num(v) > 0) p.uteis += num(v);
                }
                case "QUEBRA" -> {
                    if (!no) continue;
                    boolean col = "coletar".equals(e.s("motivo"));
                    if (col) t.coletar++;
                    else t.passagem++;
                    PorTarefa p = por.get(num(e.get("tarefa")));
                    if (p != null) {
                        if (col) p.coletar++;
                        else p.passagem++;
                    }
                }
                case "ACAO" -> {
                    if (!no || !"falhou".equals(e.s("fim"))) continue;
                    String c = e.s("acao") + ": " + curto(e.s("resultado"));
                    PorTarefa p = por.get(num(e.get("tarefa")));
                    if (p != null) {
                        p.falhas++;
                        p.causas.merge(c, 1, Integer::sum);
                    } else {
                        t.falhas++;
                        t.causas.merge(c, 1, Integer::sum);
                    }
                }
                case "IA" -> {
                    if (!no) continue;
                    t.iaTurnos++;
                    t.iaTokens += num(e.get("tokens"));
                    t.iaMs += num(e.get("duracaoMs"));
                    Object c = e.get("custo_usd");
                    if (c instanceof Number n) t.iaCustoUsd += n.doubleValue();
                    if (Boolean.TRUE.equals(e.get("erro")) || "true".equals(e.s("erro"))) t.iaErros++;
                }
                case "TAREFA_ACEITA" -> {
                    if (no) t.iaAceitas++;
                }
                case "IA_DESCARTADA", "IA_RECUSADA" -> {
                    if (no) t.iaDescartadas++;
                }
                default -> {
                    if (no && (tipo.startsWith("VIGIA") || tipo.startsWith("ANOMALIA"))) {
                        t.alarmes++;
                        t.alarmesPorTipo.merge(tipo, 1, Integer::sum);
                    }
                }
            }
        }
        long fim = f.ate() == 0 ? agoraMs : Math.min(agoraMs, f.ate());
        List<PorTarefa> lista = new ArrayList<>();
        for (PorTarefa p : por.values()) {
            fechar(p, fim, f);
            if (!f.estados().isEmpty() && !f.estados().contains(p.estado)) continue;
            p.porMin = p.ativoMs > 0 ? round(p.uteis / (p.ativoMs / 60000.0)) : 0;
            lista.add(p);
            t.tarefas++;
            if (p.estado.equals("concluida")) {
                t.concluidas++;
                if (p.pai == 0) t.objetivosCumpridos++;
            }
            if (p.estado.equals("bloqueada")) t.bloqueadas++;
            t.ativoMs += p.ativoMs;
            t.pausadoMs += p.pausadoMs;
            t.uteis += p.uteis;
            t.falhas += p.falhas;
            p.causas.forEach((k, v) -> t.causas.merge(k, v, Integer::sum));
        }
        t.porMin = t.ativoMs > 0 ? round(t.uteis / (t.ativoMs / 60000.0)) : 0;
        t.tokensPorObjetivo = t.objetivosCumpridos > 0 ? t.iaTokens / t.objetivosCumpridos : 0;
        t.iaCustoUsd = Math.round(t.iaCustoUsd * 10000) / 10000.0;
        return new Resultado(t, lista);
    }

    private static PorTarefa nova(long id, Evento e) {
        PorTarefa p = new PorTarefa();
        p.id = id;
        p.criadaMs = e.ms();
        p.desdeMs = e.ms();
        return p;
    }

    /** Soma o trecho [desdeMs, ate] do estado atual, recortado no periodo do filtro. */
    private static void fechar(PorTarefa p, long ate, Filtro f) {
        long a = p.desdeMs, b = ate;
        if (f.desde() != 0) a = Math.max(a, f.desde());
        if (f.ate() != 0) b = Math.min(b, f.ate());
        if (b > a) {
            if (p.est.equals("fazendo")) p.ativoMs += b - a;
            else if (PAUSADO.contains(p.est)) p.pausadoMs += b - a;
        }
        p.desdeMs = Math.max(p.desdeMs, ate);
    }

    static long num(Object o) {
        if (o instanceof Number n) return n.longValue();
        if (o == null) return 0;
        try {
            return Long.parseLong(String.valueOf(o).replace("#", "").trim());
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    static String curto(String s) {
        return s.length() <= 80 ? s : s.substring(0, 79) + "…";
    }

    private static double round(double v) {
        return Math.round(v * 10) / 10.0;
    }
}
