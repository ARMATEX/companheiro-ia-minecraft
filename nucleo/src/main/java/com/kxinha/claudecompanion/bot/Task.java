package com.kxinha.claudecompanion.bot;

import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.UUID;

import com.google.gson.JsonObject;

/** One requested piece of work. The live Action is deliberately not persisted here. */
public final class Task {
    public enum State { PENDENTE, FAZENDO, PAUSADA, BLOQUEADA, AGUARDANDO, CONCLUIDA }
    /** Authority controls exceptions; changing priority never changes it. */
    public enum Authority { HOST, TRUSTED, HELPER, SYSTEM }

    private long id;
    private final UUID solicitante;
    private final long ordemOrigem;
    private final long revisao;
    private int prioridade;
    private final Authority autoridade;
    private State estado = State.PENDENTE;
    private final String tipo;
    private final JsonObject argumentos;
    private String progresso = "";
    /** The live action, owned by the game side (opaque here, so the core has no Minecraft type). Not persisted. */
    public Object acao;

    public Task(UUID solicitante, long ordemOrigem, long revisao, int prioridade, Authority autoridade,
            String tipo, JsonObject argumentos) {
        this.solicitante = Objects.requireNonNull(solicitante, "solicitante");
        this.ordemOrigem = ordemOrigem;
        this.revisao = revisao;
        this.prioridade = prioridade;
        this.autoridade = Objects.requireNonNull(autoridade, "autoridade");
        this.tipo = Objects.requireNonNull(tipo, "tipo");
        this.argumentos = argumentos == null ? new JsonObject() : argumentos.deepCopy();
    }

    public long id() { return id; }
    public UUID solicitante() { return solicitante; }
    public long ordemOrigem() { return ordemOrigem; }
    public long revisao() { return revisao; }
    public int prioridade() { return prioridade; }
    public Authority autoridade() { return autoridade; }
    public State estado() { return estado; }
    public String tipo() { return tipo; }
    public JsonObject argumentos() { return argumentos.deepCopy(); }
    public String progresso() { return progresso; }

    private String motivo = "";
    private boolean segurar;

    /** Why it is paused or blocked (reflex, death, owner order...). */
    public String motivo() { return motivo; }
    /** Held: not resumed by itself (after a death) until the owner says continue. */
    public boolean segurar() { return segurar; }
    void motivo(String m) { motivo = m == null ? "" : m; }
    void segurar(boolean on) { segurar = on; }

    public void setPrioridade(int prioridade) {
        if (prioridade < 0 || prioridade > 5) throw new IllegalArgumentException("priority must be 0..5");
        this.prioridade = prioridade;
    }

    // Progress by the backpack: item deltas while the task ran, summed over every stretch (pauses excluded).
    private final Map<String, Integer> acumulado = new TreeMap<>();
    private Map<String, Integer> inicio;

    /** A stretch of work starts: remember the backpack now. Pure. */
    public void abrirContagem(Map<String, Integer> agora) {
        if (inicio == null) inicio = new TreeMap<>(agora);
    }

    /** A stretch ends (pause, finish, stop): add what changed during it. Pure. */
    public void fecharContagem(Map<String, Integer> agora) {
        if (inicio == null) return;
        posse = posse(agora);
        delta(inicio, agora).forEach((k, v) -> acumulado.merge(k, v, Integer::sum));
        acumulado.values().removeIf(v -> v == 0);
        inicio = null;
    }

    /** What it holds in the backpack at the last look; null before the first. */
    private Map<String, Integer> posse;

    /**
     * What it brought in and is still there, for telling whose the things in the backpack are. Unlike saldo, what was lost
     * stays lost: after a death the stone another task digs is not taken for the 65 this one once had. Pure.
     */
    public Map<String, Integer> posse(Map<String, Integer> agora) {
        Map<String, Integer> r = new TreeMap<>(posse == null ? acumulado : posse);
        if (inicio != null) delta(inicio, agora).forEach((k, v) -> r.merge(k, v, Integer::sum));
        r.replaceAll((k, v) -> Math.min(v, agora.getOrDefault(k, 0)));
        r.values().removeIf(v -> v <= 0);
        return r;
    }

    /** Looked at while it does not run: what left the backpack is not its any more. */
    void aparar(Map<String, Integer> agora) {
        if (inicio == null) posse = posse(agora);
    }

    /** Net item change attributed to this task so far, including the open stretch. Pure. */
    public Map<String, Integer> ganhos(Map<String, Integer> agora) {
        Map<String, Integer> r = new TreeMap<>(acumulado);
        if (inicio != null) delta(inicio, agora).forEach((k, v) -> r.merge(k, v, Integer::sum));
        r.values().removeIf(v -> v == 0);
        return r;
    }

    public int ganho(String item, Map<String, Integer> agora) {
        return ganhos(agora).getOrDefault(item, 0);
    }

    /**
     * What the task really has to show now: what it gained, but never more than what is in the backpack. Lost in a
     * death, thrown away, crafted away: the count goes down; found again: it goes back up. Pure.
     */
    public Map<String, Integer> saldo(Map<String, Integer> agora) {
        Map<String, Integer> r = ganhos(agora);
        r.replaceAll((k, v) -> v > 0 ? Math.min(v, agora.getOrDefault(k, 0) + entregueAoDono.getOrDefault(k, 0)) : v);
        r.values().removeIf(v -> v == 0);
        return r;
    }

    /** Of what this task collected, what the bot already handed to the owner: counts as done. Saved. */
    private final Map<String, Integer> entregueAoDono = new TreeMap<>();
    public Map<String, Integer> entregueAoDono() { return java.util.Collections.unmodifiableMap(entregueAoDono); }

    /**
     * The bot gave items to the owner and its backpack went from antes to depois: what this task would lose by that is
     * credited instead. Items it had besides the task's are taken first. True when something was credited. Pure.
     */
    public boolean deuAoDono(Map<String, Integer> antes, Map<String, Integer> depois) {
        Map<String, Integer> era = saldo(antes), ficou = saldo(depois);
        boolean creditou = false;
        for (var e : era.entrySet()) {
            int saiu = antes.getOrDefault(e.getKey(), 0) - depois.getOrDefault(e.getKey(), 0);
            int falta = Math.min(saiu, e.getValue() - ficou.getOrDefault(e.getKey(), 0));
            if (e.getValue() <= 0 || falta <= 0) continue;
            entregueAoDono.merge(e.getKey(), falta, Integer::sum);
            creditou = true;
        }
        return creditou;
    }

    /** Its own things another task brought back: of these, "mais" it had broken but not picked up before. Counts as gained by it. */
    public void creditar(String item, int mais) {
        if (mais <= 0) return;
        acumulado.merge(item, mais, Integer::sum);
        if (posse != null) posse.merge(item, mais, Integer::sum); // and it is its, for the other tasks
    }

    /** It ran at least once and changed the backpack. */
    boolean temContagem() { return !acumulado.isEmpty(); }

    /** Item ids that count for a mine task given as a tag or loose name (filled by the game side; not persisted). */
    java.util.Set<String> alvos;
    /** Items counted at the last check, -1 before the first one; and units (blocks) per counted item, for the losses. */
    int contado = -1;
    double unidadesPorItem = 1;
    /** While it runs: target items at the last look (-1 none), blocks of them it put down since, units lost so far. */
    int naMochila = -1, postos, perdidas;
    /** Logs of trunks this task already judged a tree (positions): they stay one when the crown is gone. Not persisted. */
    final transient java.util.Set<Long> troncos = new java.util.HashSet<>();
    /** Where it stood when it broke blocks whose drops it then could not get, and how many times. Not persisted. */
    final transient java.util.Map<Long, Integer> semColeta = new java.util.HashMap<>();
    /** Items counted at the last backpack check at the end of an action: another try only counts as wasted without progress. */
    int conferido;
    /** Fraction of a unit left over from the last losses (one block, many drops). */
    double resto;

    static Map<String, Integer> delta(Map<String, Integer> antes, Map<String, Integer> agora) {
        Map<String, Integer> d = new TreeMap<>();
        agora.forEach((k, v) -> d.merge(k, v, Integer::sum));
        antes.forEach((k, v) -> d.merge(k, -v, Integer::sum));
        d.values().removeIf(v -> v == 0);
        return d;
    }

    /** "+16 raw_iron, -1 coal". Pure. */
    public static String describe(Map<String, Integer> g) {
        StringBuilder b = new StringBuilder();
        g.forEach((k, v) -> b.append(b.length() == 0 ? "" : ", ").append(v > 0 ? "+" : "").append(v).append(' ').append(k.replace("minecraft:", "")));
        return b.toString();
    }

    /** Units (blocks mined, items smelted or delivered) done by earlier action instances, before a restart or reload. */
    int feito;
    public int feito() { return feito; }
    /** Everything done so far, counting the live action. */
    public int feitoTotal() { return feito + (acao instanceof Unidades u ? u.unidades() : 0); }

    /** What a live action reports as done (blocks mined, items smelted or delivered). */
    public interface Unidades {
        int unidades();
    }

    /** Plain copy for the world save (Gson). */
    static final class Snap {
        long id, ordemOrigem, revisao;
        String solicitante, autoridade, estado, tipo, argumentos, progresso, motivo;
        int prioridade, feito;
        long pai, esperaPor;
        boolean segurar, deObjetivo, daIA;
        String objetivo;
        java.util.List<Long> colocados;
        String partida;
        boolean autorizada;
        long epoca;
        Map<String, Integer> acumulado, entregueAoDono, posse;
    }

    Snap snap(Map<String, Integer> agora) {
        Snap s = new Snap();
        s.id = id;
        s.ordemOrigem = ordemOrigem;
        s.revisao = revisao;
        s.solicitante = solicitante.toString();
        s.autoridade = autoridade.name();
        s.estado = estado.name();
        s.tipo = tipo;
        s.argumentos = argumentos.toString();
        s.progresso = progresso;
        s.motivo = motivo;
        s.prioridade = prioridade;
        s.feito = feitoTotal();
        s.segurar = segurar;
        s.pai = pai;
        s.esperaPor = esperaPor;
        s.deObjetivo = deObjetivo;
        s.objetivo = objetivo;
        s.daIA = daIA;
        s.partida = partida;
        s.autorizada = autorizada;
        s.epoca = epoca;
        s.colocados = new java.util.ArrayList<>(colocados);
        s.entregueAoDono = new TreeMap<>(entregueAoDono);
        s.acumulado = new TreeMap<>(agora == null ? acumulado : ganhos(agora));
        s.posse = agora != null ? posse(agora) : posse;
        return s;
    }

    /** Back from the world save: no live action yet; one that was running is paused (it continues by itself). */
    static Task fromSnap(Snap s) {
        Task t = new Task(java.util.UUID.fromString(s.solicitante), s.ordemOrigem, s.revisao, s.prioridade,
                Authority.valueOf(s.autoridade), s.tipo, com.google.gson.JsonParser.parseString(s.argumentos == null ? "{}" : s.argumentos).getAsJsonObject());
        t.id = s.id;
        t.estadoSalvo = State.valueOf(s.estado);
        t.estado = t.estadoSalvo == State.FAZENDO ? State.PAUSADA : t.estadoSalvo;
        t.progresso = s.progresso == null ? "" : s.progresso;
        t.motivo = s.motivo == null ? "" : semNota(s.motivo);
        if (t.estadoSalvo == State.FAZENDO) t.motivo = "world reopened";
        t.feito = s.feito;
        t.segurar = s.segurar;
        t.pai = s.pai;
        t.esperaPor = s.esperaPor;
        t.deObjetivo = s.deObjetivo;
        t.objetivo = s.objetivo;
        t.daIA = s.daIA;
        t.partida = s.partida;
        t.autorizada = s.autorizada;
        t.epoca = s.epoca;
        if (s.colocados != null) t.colocados.addAll(s.colocados);
        if (s.entregueAoDono != null) t.entregueAoDono.putAll(s.entregueAoDono);
        if (s.acumulado != null) t.acumulado.putAll(s.acumulado);
        t.posse = s.posse;
        return t;
    }

    /** State written in the save this task came from (null for a task made in this session). */
    State estadoSalvo;
    public State estadoSalvo() { return estadoSalvo; }

    /** Parent task when this one was created as a requirement of it; the child it waits for. */
    long pai, esperaPor;
    /** Made by the AI in an autonomous goal turn (not asked by the owner): paused when the goal changes (item D). */
    boolean deObjetivo;
    /** Which goal that was, in the words it had; null when none (or from an old save). */
    String objetivo;
    public boolean deObjetivo() { return deObjetivo; }
    /** The AI came up with it in a turn nobody spoke in (a next step, a goal turn): it may also stop it by itself. */
    boolean daIA;
    /** Where the task began, "x y z dimension": it comes back here when it lacks something. */
    String partida;
    /** The owner said to go on in spite of the risk ("continue mesmo assim"): holds for every risk of this task until it ends. */
    boolean autorizada;
    public boolean autorizada() { return autorizada; }
    /** Which permission it was asked for with (Permissoes.Selo): taken back since, the task is worth nothing. 0 for the owner's. */
    long epoca;
    public boolean daIA() { return daIA; }
    /** Positions (BlockPos.asLong) this task put down (bridges, towers, pillars): never collected, taken down at the end, credited. */
    final java.util.Set<Long> colocados = new java.util.LinkedHashSet<>();
    public java.util.Set<Long> colocados() { return java.util.Collections.unmodifiableSet(colocados); }
    /** Extra tries for what the backpack shows missing at the end. */
    int tentativas;
    public long pai() { return pai; }
    public long esperaPor() { return esperaPor; }

    /** Fix an argument once, when the task is accepted (the chest's dimension of a delivery). */
    void putArg(String k, String v) { argumentos.addProperty(k, v); }
    void putArg(String k, int v) { argumentos.addProperty(k, v); }
    void tiraArg(String k) { argumentos.remove(k); }
    /** Fuel and furnace already checked for this task (cases 5 and 6). */
    transient boolean fornalhaConferida;
    /** Came out of a turn where the owner spoke: a new order, which works even after "pare". */
    transient boolean ordemDoDono;
    /** Cells that were lava when this task poured its water: the obsidian there now is its own. */
    transient final java.util.Set<Long> eramLava = new java.util.HashSet<>();
    /** An optional tool was already tried for this task: not again until it dies or the world reopens. */
    transient boolean ferramentaTentada;
    /** Iron pickaxe for this task: 0 not worked out, 1 decided (never worked out again), 2 its iron is smelting, 3 over (made, or not worth it). */
    transient int ferro;
    /** A furnace was already crafted (or tried) for that iron. */
    transient boolean fornalhaPedida;
    /** A requirement the parent can do without (an optional tool): if it fails, the parent goes on. */
    boolean opcional() { return argumentos.has("opcional"); }
    /** A smelt task that left its furnace working to do another task nearby. */
    transient boolean esperaForno;
    private static final String COZINHANDO = "furnace cooking, ";

    /** The reason without the furnace note ("fuel only for 6 of 8; furnace cooking, ..." -> "fuel only for 6 of 8"). */
    private static String semNota(String m) {
        int i = m.indexOf(COZINHANDO);
        return i < 0 ? m : i == 0 ? "" : m.substring(0, i - 2);
    }

    /** Waits for its furnace, with this note next to the reason it already had. */
    void esperarForno(String nota) {
        esperaForno = true;
        String antes = semNota(motivo);
        motivo((antes.isEmpty() ? "" : antes + "; ") + COZINHANDO + nota);
    }

    /** The furnace is ready: the note goes, the earlier reason stays. */
    void fornoPronto() {
        esperaForno = false;
        motivo(semNota(motivo));
    }

    /** Tick its furnace's chunk stopped being processed, -1 while it runs (case 7). */
    transient int paradoDesde = -1;

    void id(long id) { this.id = id; }
    void estado(State estado) { this.estado = estado; }
    void progresso(String progresso) { this.progresso = progresso == null ? "" : progresso; }
}
