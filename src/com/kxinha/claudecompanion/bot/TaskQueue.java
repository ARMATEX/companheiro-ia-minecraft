package com.kxinha.claudecompanion.bot;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.function.Supplier;

import com.google.gson.JsonObject;
import net.minecraft.core.BlockPos;
import com.kxinha.claudecompanion.ClaudeCompanion;
import com.kxinha.claudecompanion.Config;
import com.kxinha.claudecompanion.memoria.Permissoes;

import net.minecraft.server.level.ServerPlayer;

/**
 * The only coordinator of requested work and immediate owner controls for one bot. Every change runs on the server
 * thread: callers from other threads (MCP, the probe) are moved there and wait.
 */
public final class TaskQueue {
    private enum Control { NONE, COME, FOLLOW, WAIT }

    /** "vem cá" ends as soon as the bot arrived next to the owner: the paused task resumes on the next tick. */
    static final int COME_QUIET_TICKS = 400; // "vem cá": 20 s for the owner to say something, then back to work

    private final Bot bot;
    private final List<Task> tasks = new ArrayList<>();
    private long nextId, nextOrder;
    private volatile long revision;
    private volatile boolean paused;
    private volatile Control control = Control.NONE;
    private Task active;
    private Action controlAction;
    private int arrivedTick = -1;

    private final java.util.Map<Long, Recibo> recibos = new java.util.TreeMap<>();
    /** Planks each open craft task holds: another task does not count them as free. */
    private final java.util.Map<Long, Integer> reservas = new java.util.TreeMap<>();

    public java.util.Map<Long, Integer> reservas() { return java.util.Map.copyOf(reservas); }

    private int tabuasLivres(ServerPlayer p, long exceto) {
        int tem = Requisitos.planks(Inv.summary(p));
        for (var e : reservas.entrySet()) if (!daCasa(byId(e.getKey()), e.getKey(), exceto) && !parada(byId(e.getKey()))) tem -= e.getValue();
        return tem;
    }

    /** Held: it keeps no material from those that go on, and works out what it lacks when it is back. Waiting for a step or a furnace is not that. */
    private static boolean parada(Task t) {
        return t != null && t.segurar();
    }

    /** Task t is "exceto" itself, or a step of the same plan: what one of them holds is for the others too. */
    private boolean daCasa(Task t, long id, long exceto) {
        return id == exceto || exceto != 0 && t != null && plano.mesmaFamilia(t, byId(exceto));
    }

    private void reservar(Task t, ServerPlayer p) {
        if (!t.tipo().equals("craft") || p == null || reservas.containsKey(t.id())) return;
        var a = t.argumentos();
        int need = Requisitos.tabuasParaFabricar(a.has("item") ? a.get("item").getAsString() : "", a.has("count") ? a.get("count").getAsInt() : 1);
        if (need <= 0) return;
        int pega = Math.max(0, Math.min(need, tabuasLivres(p, t.id())));
        reservas.put(t.id(), pega);
        ClaudeCompanion.LOG.info("RESERVA tarefa={} item=planks qtd={} de {}", t.id(), pega, need);
    }

    private void liberar(Task t) {
        Integer r = reservas.remove(t.id());
        if (r != null) ClaudeCompanion.LOG.info("LIBERA tarefa={} item=planks qtd={}", t.id(), r);
    }
    private static final com.google.gson.Gson GSON = new com.google.gson.Gson();

    /** Plain copy of the whole queue for the world save. */
    static final class Snap {
        int versao = TarefasData.VERSAO;
        long nextId, nextOrder, revision, ordemDesde;
        boolean paused, soOrdem, paradoAntes, seguirDepois;
        List<Task.Snap> tasks = new ArrayList<>();
        List<Recibo> recibos = new ArrayList<>();
        List<Insistencia.Morte> mortes = new ArrayList<>();
        /** Who stopped it; null for the owner. */
        String quemMandou;
        /** "me segue" was on: the owner's order outlives the world being closed. */
        boolean seguindo;
    }

    /**
     * Items open tasks collect (their drop, item or block) and what they reserved: never put down as a bridge, tower
     * or pillar (collecting cobblestone, it bridged with the cobblestone it had just collected). Server thread.
     */
    java.util.Set<String> itensProtegidos() {
        return itensProtegidos(0);
    }

    /** Same, leaving task "exceto" out (what OTHER open tasks need). */
    java.util.Set<String> itensProtegidos(long exceto) {
        java.util.Set<String> out = new java.util.HashSet<>();
        for (Task t : tasks) {
            if (!open(t) || daCasa(t, t.id(), exceto) || exceto != 0 && parada(t)) continue;
            var a = t.argumentos();
            for (String k : new String[]{"drop", "item", "block", "protege"}) {
                if (!a.has(k)) continue;
                for (String id : a.get(k).getAsString().split(",")) {
                    id = id.trim();
                    if (id.isEmpty() || id.startsWith("#")) continue;
                    out.add(id.contains(":") ? id : "minecraft:" + id);
                }
            }
        }
        return out;
    }

    /** Tags open tasks collect ("#minecraft:logs"): every item in them takes part in the task. */
    java.util.List<String> tagsProtegidas() {
        return tagsProtegidas(0);
    }

    java.util.List<String> tagsProtegidas(long exceto) {
        java.util.List<String> out = new java.util.ArrayList<>();
        for (Task t : tasks) {
            if (!open(t) || daCasa(t, t.id(), exceto) || exceto != 0 && parada(t)) continue;
            var a = t.argumentos();
            for (String k : new String[]{"block", "item"}) if (a.has(k) && a.get(k).getAsString().startsWith("#")) out.add(a.get(k).getAsString().substring(1));
            if (a.has("protege")) for (String s : a.get("protege").getAsString().split(",")) if (s.startsWith("#")) out.add(s.substring(1));
        }
        return out;
    }

    /** A block this bot put down while running task id (bridge, tower, pillar). */
    void colocado(long taskId, long pos) {
        Task t = byId(taskId);
        if (t != null) {
            boolean nova = t.colocados.add(pos);
            ServerPlayer p = bot.player();
            // Every time, also on a spot it already used (put, taken down, put again): else it reads as a loss.
            if (p != null && t == active && alvos(t).contains(Inv.id(p.level().getBlockState(BlockPos.of(pos)).getBlock().asItem()))) t.postos++;
            if (nova) persist();
        }
    }

    /** What stands there now, if anything, is not what a task put down. In whatever dimension: in doubt it stays. */
    void semCredito(long pos) {
        boolean mudou = false;
        for (Task t : tasks) mudou |= t.colocados.remove(pos);
        if (mudou) persist();
    }

    /** What task id put down (empty for none). */
    java.util.Set<Long> colocadosDe(long taskId) {
        Task t = byId(taskId);
        return t == null ? java.util.Set.of() : t.colocados();
    }

    /** A craft task holds planks (any wood is then protected). */
    boolean temReserva() {
        return temReserva(0);
    }

    boolean temReserva(long exceto) {
        return reservas.entrySet().stream().anyMatch(e -> !daCasa(byId(e.getKey()), e.getKey(), exceto) && !(exceto != 0 && parada(byId(e.getKey()))) && e.getValue() > 0);
    }

    /** What open craft tasks will make (their ingredients take part in a task). */
    java.util.List<String> itensAFabricar() {
        return itensAFabricar(0);
    }

    java.util.List<String> itensAFabricar(long exceto) {
        java.util.List<String> out = new java.util.ArrayList<>();
        for (Task t : tasks) if (open(t) && !daCasa(t, t.id(), exceto) && !(exceto != 0 && parada(t)) && t.tipo().equals("craft") && t.argumentos().has("item")) out.add(t.argumentos().get("item").getAsString());
        return out;
    }

    /** The live action of a task (the core keeps it opaque). */
    static Action acao(Task t) {
        return (Action) t.acao;
    }

    TaskQueue(Bot bot) {
        this.bot = bot;
        this.plano = new Planejador(this, bot);
        this.insiste = new Persistencia(this, bot);
        this.armazem = new Armazem26(bot.server);
        restore();
        if (bot.rec.goalActive) lerLista = bot.rec.goalFala;
    }

    /** Where the list is kept (port; 26.1: TarefasData in the world's SavedData). */
    private final com.kxinha.claudecompanion.portas.Armazem armazem;

    /** Back from the world save: tasks without live actions (made again when they run), receipts kept as they were. */
    private void restore() {
        String json;
        try {
            json = armazem.lerDoMundo(bot.rec.uuid.toString());
        } catch (RuntimeException e) {
            ClaudeCompanion.LOG.warn("Task list storage unavailable", e);
            return;
        }
        if (json == null) return;
        try {
            Snap s = GSON.fromJson(json, Snap.class);
            nextId = s.nextId;
            nextOrder = s.nextOrder;
            revision = s.revision;
            paused = s.paused;
            soOrdem = s.soOrdem;
            ordemDesde = s.ordemDesde;
            paradoAntes = s.paradoAntes;
            seguirDepois = s.seguirDepois;
            for (Task.Snap t : s.tasks) tasks.add(Task.fromSnap(t));
            for (Recibo r : s.recibos) recibos.put(r.tarefa, r);
            if (s.mortes != null) insiste.mortes.addAll(s.mortes);
            for (Task t : tasks) if (t.deObjetivo && t.objetivo == null && !t.segurar()) t.objetivo = bot.rec.goal; // from before tasks knew their goal
            // Held by a death, from before the bot went on by itself: free. Not those of a goal the owner took back.
            if (s.versao < 2) for (Task t : tasks) {
                if (t.estado() == Task.State.BLOQUEADA) t.putArg("fim", 1);
                if (!Persistencia.presaPelaRegraAntiga(t)) continue;
                t.segurar(false);
                t.motivo("");
            }
            if (s.seguindo) control = Control.FOLLOW;
            if (s.quemMandou != null) quemMandou = UUID.fromString(s.quemMandou);
            for (Task t : List.copyOf(tasks)) if ((open(t) || t.estado() == Task.State.AGUARDANDO || Persistencia.emDuvida(t)) && !bot.acesso.vale(t)) cancelar(t, REVOGADA);
            insiste.aguardar(100); // a moment for the world, the chests and the furnaces around it to load
            ClaudeCompanion.LOG.info("TAREFAS_RESTAURADAS {} tarefas, {} recibos, revisao={} pausado={}", tasks.size(), recibos.size(), revision, paused);
        } catch (RuntimeException e) {
            ClaudeCompanion.LOG.warn("AVISO lista de tarefas ilegivel no save, comecando vazia", e);
        }
    }

    /** Copy the queue into the world data; it reaches the disk with the next world save, together with chunks and players. */
    void persist() {
        Snap s = new Snap();
        s.nextId = nextId;
        s.nextOrder = nextOrder;
        s.revision = revision;
        s.paused = paused;
        s.soOrdem = soOrdem;
        s.ordemDesde = ordemDesde;
        s.paradoAntes = paradoAntes;
        s.seguirDepois = seguirDepois;
        java.util.Map<String, Integer> bag = backpack();
        for (Task t : tasks) s.tasks.add(t.snap(t == active ? bag : null));
        s.recibos.addAll(recibos.values());
        s.mortes.addAll(insiste.mortes);
        s.seguindo = control == Control.FOLLOW && alvoDoControle().equals(bot.rec.owner);
        s.quemMandou = quemMandou == null ? null : quemMandou.toString();
        try {
            armazem.gravarComOMundo(bot.rec.uuid.toString(), GSON.toJson(s));
        } catch (RuntimeException e) {
            ClaudeCompanion.LOG.warn("Task list storage unavailable", e);
        }
    }

    /** The backpack now, or the last one seen while the bot was in the world (it is leaving, dead or gone). */
    private java.util.Map<String, Integer> backpack() {
        ServerPlayer p = bot.player();
        if (!gone && p != null && !p.isRemoved() && p.isAlive()) return Inv.summary(p);
        return lastBackpack;
    }

    private boolean gone;

    /** The bot leaves the world (owner left, despawn, server stopping): save the queue with the backpack it still has. */
    void leaving() {
        ServerPlayer p = bot.player();
        if (!gone && p != null && p.isAlive()) lastBackpack = Inv.summary(p);
        if (active != null && acao(active) instanceof Actions.Smelt sm) marcarForno(active, sm);
        persist();
        gone = true;
    }

    Recibo recibo(long taskId) { return recibos.get(taskId); }

    void registrarRecibo(Recibo r) {
        r.tick = bot.tickCount;
        recibos.put(r.tarefa, r);
        ClaudeCompanion.LOG.info("RECIBO_REGISTRADO tarefa={} bau={} mochila={} entregar={}", r.tarefa, r.bauInicial, r.mochilaInicial, r.entregar);
        persist();
    }

    void fecharRecibo(long taskId) {
        if (recibos.remove(taskId) != null) persist();
    }

    public java.util.Map<Long, Recibo> recibos() { return java.util.Map.copyOf(recibos); }

    // Commands: /claude tarefas, /claude tarefa prioridade <n> <nivel>, /claude tarefa remover <n>

    public List<String> listar(java.util.function.Function<UUID, String> nome) {
        return onServer(() -> {
            List<String> out = new ArrayList<>();
            if (tasks.isEmpty()) {
                out.add("No tasks." + (paused ? " Paused (say continue)." : ""));
                return out;
            }
            out.add("Tasks of " + bot.name() + (paused ? " (paused, say continue)" : "") + ":");
            int shown = 0;
            for (int i = tasks.size() - 1; i >= 0 && shown < 9; i--, shown++) {
                Task t = tasks.get(i);
                out.add("#" + t.id() + " " + t.tipo() + " " + t.estado().name().toLowerCase(Locale.ROOT) + ", priority " + t.prioridade()
                        + ", by " + nome.apply(t.solicitante()) + (t.progresso().isEmpty() ? "" : ", " + t.progresso())
                        + (t.motivo().isEmpty() ? "" : " (" + t.motivo() + ")"));
            }
            if (tasks.size() > 9) out.add("... and " + (tasks.size() - 9) + " older.");
            return out;
        });
    }

    /** Item plans and split smelts. */
    private final Planejador plano;

    Planejador plano() { return plano; }

    /** Goes on by itself after a failure or a death, and the one place where a task stops for a doubt or a fear. */
    private final Persistencia insiste;

    Persistencia insiste() { return insiste; }

    /** A task of the mod's own (fetching what it dropped): not from the AI nor reported to it. */
    void porInterna(Task t) {
        t.id(++nextId);
        t.acao = BotTools.actionForTask(bot, t.tipo(), t.argumentos());
        if (t.acao == null) return;
        tasks.add(t);
        persist();
    }

    /** Every open step under this task ends. */
    void encerrarDescendentes(Task raiz, String por, boolean poupaLotes) {
        for (Task f : tasks) if (f != raiz && open(f) && TaskQueueCore.raiz(f, tasks) == raiz) {
            if (poupaLotes && acao(f) instanceof Actions.Smelt sm && sm.temLote()) continue; // it collects by itself
            largarSeAtiva(f);
            f.estado(Task.State.BLOQUEADA);
            f.motivo(por);
            f.segurar(false);
            f.esperaPor = 0;
            f.esperaForno = false;
        }
        raiz.esperaPor = 0;
    }

    List<Task> todas() {
        return tasks;
    }

    /** Which furnaces a task may use: 0 only those this companion put down, 1 also one nobody is known to have put there, 2 also a player's. */
    int regraForno(long taskId) {
        Task t = byId(taskId);
        if (t == null || t.pai() != 0 || t.daIA()) return 0;
        var a = t.argumentos();
        return a.has("owner_furnace") && a.get("owner_furnace").getAsBoolean() ? 2 : 1;
    }

    java.util.Set<Long> ocupadas(long taskId) {
        return plano.ocupadas(taskId);
    }

    // ---- The goal as one list of finished items: a plan of the owner's, saved with the world

    /** The goal to look at when the bot is in the world: just given, or active in a save (then once, if it never had a list). */
    private String lerLista;
    private boolean listaNova;

    private static boolean doObjetivo(Task t, String goal) {
        return Planejador.itens(t) && t.argumentos().has("doObjetivo") && goal.equals(t.objetivo);
    }

    /** The plan with the active goal's list, the newest one, also when it is over; null when there is none. */
    Task planoDoObjetivo() {
        Task r = null;
        if (bot.rec.goalActive) for (Task t : tasks) if (doObjetivo(t, bot.rec.goal)) r = t;
        return r;
    }

    private static boolean vivo(Task t) {
        return t != null && (open(t) || Persistencia.emDuvida(t)) && !t.argumentos().has("fim");
    }

    /** The goal's plan is still at it (or in doubt): nothing of the goal for the AI to hand over. */
    boolean planoDoObjetivoVivo() { return vivo(planoDoObjetivo()); }

    /** The goal's plan is open and nobody holds it: it goes on by itself. Server thread. */
    boolean planoDoObjetivoAnda() {
        Task g = planoDoObjetivo();
        return g != null && open(g) && !g.segurar() && !g.argumentos().has("fim");
    }

    /**
     * Whose move it is for the active goal. FILA: there is work in the queue, also between two steps or waiting for a
     * furnace; when it does not start, Olheiro sees to it. DUVIDA: only the goal's doubt is left and the owner was asked.
     * IA: nothing left to do.
     */
    enum Vez { IA, FILA, DUVIDA }

    /** One value, so the session thread never sees half of a change. Looked at once a tick: the end of a list and of its goal are the same tick. */
    private volatile Vez aVez = Vez.FILA; // not the AI's before the first look at a reopened world

    Vez vez() { return aVez; }

    /** On its way to what it dropped when it died, or about to go: not while something else runs or the owner holds it. */
    boolean buscandoItens() {
        if (active != null) return active.tipo().equals("buscar_itens");
        return !paused && control == Control.NONE && tasks.stream().anyMatch(t -> t.tipo().equals("buscar_itens") && open(t) && !t.segurar());
    }

    private void olharVez() {
        Task g = planoDoObjetivo();
        // A list that is not the whole goal leaves more of it for the AI.
        // A batch left in a furnace of another dimension, with its plan in doubt for that, is nothing the queue can move.
        aVez = tasks.stream().anyMatch(t -> open(t) && !t.segurar() && !(t.esperaForno && Persistencia.emDuvida(TaskQueueCore.raiz(t, tasks)))) ? Vez.FILA : g != null && Persistencia.emDuvida(g) && g.argumentos().has("inteiro") ? Vez.DUVIDA : Vez.IA;
    }

    /** The owner's own words for the active goal: when the mod understands all of them, it makes the plan by itself. */
    boolean lerObjetivo(String fala, boolean nova) {
        lerLista = null;
        Task g = planoDoObjetivo();
        if (vivo(g)) return true;
        if (g != null && !nova) return false;
        var m = ListaObjetivo.ler(fala);
        if (m == null) return false;
        ServerPlayer p = bot.player();
        if (p == null || p.isDeadOrDying()) {
            lerLista = fala;
            listaNova = nova;
            return true;
        }
        var ped = Planejador.pedido(p, m.entrySet().stream().map(e -> e.getKey() + " " + e.getValue()).collect(java.util.stream.Collectors.joining(", ")));
        if (ped.args() == null || !ped.recusados().isEmpty()) return false; // diamond and the like: the AI knows a way
        planoDoObjetivo(ped.args(), true);
        return true;
    }

    /** inteiro: the list is the whole goal, so with it the goal is done. An open plan the AI had made for the goal becomes this one. */
    private Task planoDoObjetivo(JsonObject a, boolean inteiro) {
        Task t = tasks.stream().filter(x -> open(x) && x.pai() == 0 && Planejador.itens(x) && x.deObjetivo && bot.rec.goal.equals(x.objetivo)).findFirst().orElse(null);
        String pedido = a.get("itens").getAsString();
        if (t == null) {
            t = new Task(bot.rec.owner, nextOrder(), revision, 3, Task.Authority.HOST, "plano", a);
            t.id(++nextId);
            t.deObjetivo = true;
            t.objetivo = bot.rec.goal;
            t.acao = new Planejador.Marcador();
            tasks.add(t);
        } else plano.juntar(t, Planejador.ler(pedido));
        t.daIA = false;
        t.putArg("doObjetivo", 1);
        t.putArg("donoPediu", pedido);
        if (inteiro) t.putArg("inteiro", 1);
        olharVez();
        ClaudeCompanion.LOG.info("LISTA_DO_OBJETIVO tarefa={} inteiro={} itens={}", t.id(), inteiro, t.argumentos().get("itens").getAsString());
        persist();
        if (!paused && control == Control.NONE) startNext();
        return t;
    }

    /** What the AI hands over for the goal goes into its one list. Null when there is no such list any more: an ordinary task. */
    String juntarAoObjetivo(JsonObject pedido) {
        return onServer(() -> {
            Task g = planoDoObjetivo();
            if (g == null) {
                g = planoDoObjetivo(pedido, false);
                return "Task #" + g.id() + " has the goal's list and gets all of it. If the goal needs other finished items, add them with get_items; do not send its steps.";
            }
            if (!vivo(g)) return null;
            if (!plano.juntar(g, Planejador.ler(pedido.get("itens").getAsString())))
                return "Task #" + g.id() + " is already getting these for the goal (materials are counted by itself). End this turn; it reports when done.";
            if (Persistencia.emDuvida(g)) insiste.retomar(g, false);
            ClaudeCompanion.LOG.info("LISTA_DO_OBJETIVO tarefa={} cresceu itens={}", g.id(), g.argumentos().get("itens").getAsString());
            persist();
            return "Added to task #" + g.id() + ", the list of the goal: " + Planejador.nomes(Planejador.ler(g)) + ".";
        });
    }

    /** A step the AI proposes in a goal turn, while the goal's plan is at it: part of the plan. Null when it is not. */
    String noPlano(String tipo, JsonObject a) {
        return onServer(() -> {
            Task g = planoDoObjetivo();
            ServerPlayer p = bot.player();
            if (g == null || !open(g) || p == null) return null;
            if (tipo.equals("craft") && a.has("item")) {
                var ped = Planejador.pedido(p, a.get("item").getAsString() + " " + (a.has("count") ? a.get("count").getAsInt() : 1));
                return ped.args() == null ? null : juntarAoObjetivo(ped.args());
            }
            boolean dele = tipo.equals("mine") && a.has("block") && plano.conta(g, a.get("block").getAsString()) || tipo.equals("smelt") && a.has("item") && plano.conta(g, a.get("item").getAsString());
            return dele ? "Task #" + g.id() + " (the goal's list) already gets that material by itself. End this turn; it reports when done." : null;
        });
    }

    /** What the owner's list for the goal still lacks, empty when nothing: the AI may not call it done. What the AI added does not count. */
    String faltaDoObjetivo() {
        return onServer(() -> {
            Task g = planoDoObjetivo();
            ServerPlayer p = bot.player();
            return !vivo(g) || p == null ? "" : Planejador.nomes(plano.faltaDoDono(g, p));
        });
    }

    /** The goal is over: its list too, whatever the AI had added. */
    void encerrarLista() {
        Task g = planoDoObjetivo();
        if (!vivo(g)) return;
        plano.encerrarFilhas(g, "goal finished");
        for (String k : new String[]{"duvida", "desde", "visto"}) g.tiraArg(k);
        g.putArg("fim", 1);
        g.estado(Task.State.CONCLUIDA);
        g.esperaPor = 0;
    }

    /** The list was the whole goal: done, without a turn of the AI to say so. */
    private void objetivoPronto(Task g) {
        bot.say(bot.rec.ownerName + ", terminei o objetivo: " + bot.rec.goal);
        bot.manager.terminarObjetivo(bot, Planejador.nomes(Planejador.ler(g.argumentos().get("donoPediu").getAsString())));
    }

    /** A doubt about a goal that is not active nor waiting its turn (taken back, paused) is not tried again. */
    boolean objetivoParado(Task t) {
        return t.deObjetivo && t.objetivo != null && !(bot.rec.goalActive && bot.rec.goal.equals(t.objetivo)) && !bot.rec.esperando(t.objetivo);
    }

    private void cuidarDoObjetivo() {
        if (lerLista != null && bot.player() != null && !bot.player().isDeadOrDying()) {
            if (bot.rec.goalActive && lerLista.equals(bot.rec.goalFala)) lerObjetivo(lerLista, listaNova);
            lerLista = null;
        }
        Task g = planoDoObjetivo();
        boolean duvida = g != null && Persistencia.emDuvida(g) && g.argumentos().has("inteiro"); // otherwise the goal has more to it than the list
        if (duvida && bot.player() != null && !bot.player().isDeadOrDying() && plano.faltaDoDono(g, bot.player()).isEmpty()) {
            objetivoPronto(g); // only something the AI had added is missing
            return;
        }
        olharVez();
        if (aVez != Vez.DUVIDA || paused() || control != Control.NONE) return;
        // Another goal waits behind this one: on with that, or it would stand still without anybody having said so.
        String outro = bot.rec.outroObjetivo(q -> tasks.stream().noneMatch(t -> doObjetivo(t, q) && Persistencia.emDuvida(t)));
        if (outro == null) return;
        ClaudeCompanion.LOG.info("OBJETIVO_EM_DUVIDA segue com o que esperava: {}", outro);
        soltarDoObjetivo(outro);
        persist();
        bot.manager.save();
        if (!planoDoObjetivoVivo()) bot.session.doDono("The goal you were at waits for an answer from " + bot.rec.ownerName + ". Meanwhile, back to the goal from before: " + outro);
    }

    /** An open plan for exactly this list, or null. */
    Task planoAberto(String itens) {
        return onServer(() -> tasks.stream().filter(t -> open(t) && Planejador.itens(t) && t.argumentos().get("itens").getAsString().equals(itens)).findFirst().orElse(null));
    }

    /** A subtask has the order, priority and author of the task it is for: a newer order of the owner goes before it. */
    Task criarFilha(Task mae, String tipo, JsonObject a, Action acao) {
        Task f = new Task(mae.solicitante(), mae.ordemOrigem(), mae.revisao(), mae.prioridade(), mae.autoridade(), tipo, a);
        f.id(++nextId);
        f.pai = mae.id();
        f.acao = acao;
        f.deObjetivo = mae.deObjetivo;
        f.objetivo = mae.objetivo;
        f.daIA = mae.daIA;
        f.epoca = mae.epoca;
        f.ordemDoDono = mae.ordemDoDono;
        if (mae.estado() == Task.State.FAZENDO) mae.estado(Task.State.PAUSADA);
        tasks.add(f);
        return f;
    }

    void largarSeAtiva(Task t) {
        if (t == active) pauseActive();
    }

    /**
     * The backpack without what tasks outside this plan collected. reservado: also without the kinds they are going to use.
     * Not for a list of items: another task about iron, even a held one, would hide all of its own iron for ever.
     */
    java.util.Map<String, Integer> livreDaFamilia(Task t, ServerPlayer p, boolean reservado) {
        java.util.Map<String, Integer> bag = Inv.summary(p), out = new java.util.HashMap<>(bag);
        for (Task o : tasks) if (open(o) && !parada(o) && !daCasa(o, o.id(), t.id()) && !acimaDe(o, t)) dela(o, bag).forEach((k, v) -> out.merge(k, -v, Integer::sum));
        out.values().removeIf(v -> v <= 0);
        if (!reservado) return out;
        var deOutra = Inv.protegido(p, t.id());
        out.entrySet().removeIf(e -> net.minecraft.core.registries.BuiltInRegistries.ITEM
                .getOptional(net.minecraft.resources.Identifier.parse(e.getKey())).map(it -> deOutra.test(new net.minecraft.world.item.ItemStack(it))).orElse(false));
        return out;
    }

    /** The task a step is for, at any height: what that one has is there for the step too. */
    private boolean acimaDe(Task o, Task passo) {
        for (int i = 0; passo != null && passo.pai() != 0 && i < 16; i++) if ((passo = byId(passo.pai())) == o) return true;
        return false;
    }

    long ultimoId() { return nextId; }

    /** What in the backpack belongs to this task: of a mine, only what it was asked for, not the stone dug on the way. */
    private java.util.Map<String, Integer> dela(Task t, java.util.Map<String, Integer> bag) {
        var m = t.posse(bag);
        if (t.tipo().equals("mine")) m.keySet().retainAll(alvos(t));
        return m;
    }

    /** A batch went into its furnace: from here on that furnace is its receipt, also after the world is closed. */
    void carregou(long taskId, Actions.Smelt sm) {
        Task t = byId(taskId);
        if (t != null && t.tipo().equals("smelt")) marcarForno(t, sm);
    }

    Task byId(long id) {
        for (Task t : tasks) if (t.id() == id) return t;
        return null;
    }

    /** Changes when, never which exceptions (6.8). */
    public String prioridade(UUID sender, long id, int nivel) {
        return onServer(() -> {
            if (!bot.rec.owner.equals(sender)) {
                ClaudeCompanion.LOG.info("COMANDO_RECUSADO solicitante={} prioridade #{}", sender, id);
                return "Only " + bot.rec.ownerName + " can change these tasks.";
            }
            Task t = byId(id);
            if (t == null) return "There is no task #" + id + ". /claude tarefas lists them.";
            if (nivel < 0 || nivel > 5) return "Priority goes from 0 (most urgent) to 5.";
            t.setPrioridade(nivel);
            if (Planejador.ehPlano(t)) for (Task f : tasks) if (f != t && plano.raiz(f) == t) f.setPrioridade(nivel);
            persist();
            if (!paused && control == Control.NONE) startNext();
            return "Task #" + id + " now has priority " + nivel + " (its authority is unchanged).";
        });
    }

    public String remover(UUID sender, long id) {
        return onServer(() -> {
            if (!bot.rec.owner.equals(sender)) {
                ClaudeCompanion.LOG.info("COMANDO_RECUSADO solicitante={} remover #{}", sender, id);
                return "Only " + bot.rec.ownerName + " can change these tasks.";
            }
            Task t = byId(id);
            if (t == null) return "There is no task #" + id + ". /claude tarefas lists them.";
            if (t == active) {
                active = null;
                if (bot.action == acao(t)) bot.stopCurrent(bot.player(), "task removed by the owner");
            }
            String ficou = Planejador.ehPlano(t) ? plano.encerrarFilhas(t, "task removed by the owner") : "";
            tasks.remove(t);
            recibos.remove(t.id());
            liberar(t);
            persist();
            ClaudeCompanion.LOG.info("TAREFA_REMOVIDA #{}", id);
            return "Task #" + id + " removed" + ficou + ".";
        });
    }

    public long revision() { return revision; }
    /** Stopped by the owner, also while only their newest order runs: no goal turns and no idle walking then. */
    public boolean paused() { return paused || soOrdem; }
    /** Nothing at all runs until the owner says so (for the panel). */
    public boolean paradoAgora() { return paused; }

    /**
     * the owner said "pare" (or espera, or paused the goal) and then gave a new order. Only that order runs; what
     * was stopped stays held until "continue", and when the order is over the bot is stopped again.
     */
    private volatile boolean soOrdem;
    private int quietoDesde = -1;
    /** What it goes back to when the order is over: stopped, and/or walking behind the owner ("me segue" was on). */
    private boolean paradoAntes, seguirDepois;
    static final String SEGUINDO = "seguindo o dono";
    /** Id of the first task of that order: tells whether it was really finished. */
    private long ordemDesde;
    static final int ORDEM_QUIETA_TICKS = 40;
    static final String PARADO_PELO_DONO = "parado pelo dono";

    boolean soOrdem() { return soOrdem; }

    /** Only the owner's newest order runs, and this task is from before it. */
    boolean antesDaOrdem(Task t) { return soOrdem && TaskQueueCore.raiz(t, tasks).id() < ordemDesde; }

    private boolean paradoAteContinue() { return paused || soOrdem; }

    private void retomarPorOrdem(long primeira) {
        paradoAntes = paused || soOrdem && paradoAntes;
        seguirDepois = control == Control.FOLLOW && alvoDoControle().equals(bot.rec.owner) || soOrdem && seguirDepois;
        quemMandou = null; // from here on the stop is the owner's, whoever began it
        guardarParadas(paradoAntes ? PARADO_PELO_DONO : SEGUINDO);
        paused = false;
        if (control == Control.FOLLOW) detachControl();
        if (control == Control.WAIT) control = Control.NONE; // a "vem cá" on the way finishes first
        soOrdem = true;
        ordemDesde = primeira;
        quietoDesde = -1;
        ClaudeCompanion.LOG.info("ORDEM_APOS_{} so a ordem nova roda; guardadas={}", seguirDepois ? "SEGUIR" : "PARE",
                tasks.stream().filter(t -> guardada(t)).count());
    }

    private static boolean guardada(Task t) {
        return open(t) && t.segurar() && (PARADO_PELO_DONO.equals(t.motivo()) || SEGUINDO.equals(t.motivo()));
    }

    /** "me segue" is over (or on again): the tasks it kept waiting go back to waiting only for the control itself. */
    private void soltarDoSeguir() {
        seguirDepois = false;
        for (Task t : tasks) if (SEGUINDO.equals(t.motivo())) {
            t.segurar(false);
            t.motivo("");
        }
        if (soOrdem && !paradoAntes) soOrdem = false;
    }

    private void guardarParadas(String motivo) {
        for (Task t : tasks) {
            if (!open(t) || t.segurar()) continue;
            t.segurar(true);
            t.motivo(motivo);
        }
    }

    /** The new order is over (nothing of it open, and the AI has no next step for it): stopped again, said once. */
    private void ordemTerminou() {
        if (!soOrdem || paused) return;
        if (active != null || control != Control.NONE || !TaskQueueCore.ordemAcabou(tasks) || !bot.session.quieta()) {
            quietoDesde = -1;
            return;
        }
        if (quietoDesde < 0) quietoDesde = bot.tickCount;
        if (bot.tickCount - quietoDesde < ORDEM_QUIETA_TICKS) return;
        List<String> guardadas = tasks.stream().filter(TaskQueue::guardada).map(t -> "#" + t.id() + " " + t.tipo()).toList();
        String falhou = TaskQueueCore.porQueNaoTerminou(tasks, ordemDesde);
        if (falhou == null && !bot.session.erroDoTurno().isEmpty()) falhou = bot.session.erroDoTurno();
        boolean seguir = seguirDepois;
        soltarDoSeguir();
        soOrdem = false;
        paused = paradoAntes;
        if (seguir) {
            control = Control.FOLLOW;
            controlAction = new Actions.Follow(bot.rec.owner, Config.botFollowDistance);
            bot.start(controlAction);
        }
        ClaudeCompanion.LOG.info("ORDEM_{} volta a {}; motivo={} guardadas={}", falhou == null ? "TERMINADA" : "NAO_TERMINADA", seguir ? "seguir" : "ficar parado", falhou, guardadas);
        ServerPlayer o = bot.owner();
        if (o != null && (falhou != null || !guardadas.isEmpty())) o.sendSystemMessage(net.minecraft.network.chat.Component.literal("[" + bot.name() + "] "
                + (falhou == null ? "Terminei o que você pediu e " + (seguir ? "volto a seguir você." : "continuo parado.")
                        : "Parei: não terminei o que você pediu (" + falhou + ")." + (seguir ? " Volto a seguir você." : ""))
                + (guardadas.isEmpty() ? "" : (guardadas.size() == 1 ? " Está guardada a tarefa " : " Estão guardadas as tarefas ") + String.join(", ", guardadas)
                        + ". Diga \"continue\" para eu voltar.")));
        persist();
    }
    public boolean hasControl() { return control != Control.NONE; }
    public String controlName() { return control.name(); }
    public Task currentTask() { return active; }
    public List<Task> list() { return onServer(() -> List.copyOf(tasks)); }
    public boolean isCurrent(long expected) { return expected == revision; }
    /** True while the model is inside a turn (the AI hands off and leaves). */
    public boolean aiTurnOpen() { return bot.session.turnStartedAt() != 0; }
    long nextOrder() { return ++nextOrder; }

    /** Nothing queued or running: the bot may walk back to its owner quickly. */
    boolean idle() {
        return active == null && control == Control.NONE && tasks.stream().noneMatch(t -> open(t) && !t.segurar());
    }

    static boolean open(Task t) {
        return t.estado() == Task.State.PENDENTE || t.estado() == Task.State.PAUSADA || t.estado() == Task.State.FAZENDO;
    }

    /** Requirements of the active goal, when the mod understands it. Server thread. */
    Requisitos.Avaliacao requisitos() {
        if (!bot.rec.goalActive) return null;
        Requisitos.Objetivo o = Requisitos.interpretar(bot.rec.goal);
        ServerPlayer p = bot.player();
        if (o == null || p == null) return null;
        try {
            return Requisitos.avaliar(o, RequisitosJogo.ler(p));
        } catch (RuntimeException e) {
            ClaudeCompanion.LOG.debug("requirements failed", e);
            return null;
        }
    }

    /** A warning for the AI when the task it handed over helps no open requirement of the goal. Server thread. */
    String aviso(Task t) {
        if (Planejador.itens(t)) return "";
        Requisitos.Avaliacao a = requisitos();
        if (a == null || a.abertos().isEmpty()) return "";
        ServerPlayer p = bot.player();
        if (Requisitos.ajuda(t.tipo(), t.argumentos(), a.abertos(), RequisitosJogo.ler(p))) return "";
        ClaudeCompanion.LOG.info("AVISO_ORGANIZADOR tarefa=#{} {} {} nao ajuda: {}", t.id(), t.tipo(), t.argumentos(), a.abertos());
        return " Organizer warning: this task helps none of the open requirements of the goal (" + String.join(", ", a.abertos())
                + "). " + a.linha() + " Prefer a task that does one of those.";
    }

    String summary() {
        Requisitos.Avaliacao req = requisitos();
        return summary0() + (req == null ? "" : "\n" + req.linha());
    }

    private String summary0() {
        Task t = active;
        return "[Organizer: revision " + revision + ", " + (paused ? "paused" : soOrdem ? "only the owner's newest order runs" : control != Control.NONE ? "control " + control : "working")
                + ", current task " + (t == null ? "none" : "#" + t.id() + " " + t.tipo() + " " + t.estado() + (t.progresso().isEmpty() ? "" : " (" + t.progresso() + ")"))
                + ", queued " + tasks.stream().filter(x -> x.estado() == Task.State.PENDENTE || x.estado() == Task.State.PAUSADA).count()
                + tasks.stream().filter(x -> x.esperaForno && !x.segurar()).map(x -> ", task #" + x.id() + " " + x.tipo() + " is cooking in a furnace and collects by itself when ready, do not ask for it again")
                        .collect(java.util.stream.Collectors.joining())
                + tasks.stream().filter(x -> open(x) && Planejador.itens(x)).map(x -> ", task #" + x.id() + " (get_items) works out and does every step for: "
                        + x.argumentos().get("itens").getAsString().replace("minecraft:", "") + "; do not hand over its steps").collect(java.util.stream.Collectors.joining()) + "]";
    }

    /** A chat request gets a new generation before it goes to the model. */
    long ownerMessage() {
        freio.donoFalou();
        return ordemDoDono = ++revision;
    }

    // ---- Going on in spite of a risk, and getting what a task lacks (Cuidado)

    /** The owner's last orders by revision: a task knows the revision it came from. Not saved. */
    private final java.util.Map<Long, String> falas = new java.util.LinkedHashMap<>();
    /** The task the last warning was about, and when. */
    private long avisada;
    private long avisadaMs;

    long ownerMessage(String texto) {
        long r = ownerMessage();
        falas.put(r, texto);
        if (falas.size() > 32) falas.remove(falas.keySet().iterator().next());
        return r;
    }

    void avisou(long raiz) {
        avisada = raiz;
        avisadaMs = System.currentTimeMillis();
    }

    /** Still to be finished, also when it stopped for a fear or a doubt. */
    private static boolean viva(Task t) {
        return t != null && (open(t) || Persistencia.emDuvida(t));
    }

    /** The owner repeats the order a warning was about: the same as "continue mesmo assim", and nothing for the AI to do. */
    boolean repetiuOrdem(UUID quem, String texto) {
        Task t = byId(avisada);
        if (!bot.rec.owner.equals(quem) || !viva(t) || t.autorizada
                || !TaskQueueCore.repetiu(falas.get(t.revisao()), texto, avisadaMs, System.currentTimeMillis())) return false;
        if (paused || control != Control.NONE) return false; // stopped: what they say now is a new order, for the AI
        autorizar();
        freio.donoFalou();
        if (Persistencia.emDuvida(t)) insiste.retomar(t, true); // only this one: nothing else the owner stopped comes back
        startNext();
        persist();
        return true;
    }

    /** Only from the owner's own words (a control or the repeated order), never from the AI. */
    private void autorizar() {
        Task t = byId(avisada);
        // The world was reopened since the warning: the last one that stopped for a fear, else what it is at.
        if (!viva(t)) t = tasks.stream().filter(Persistencia::comMedo).max(java.util.Comparator.comparingLong(Task::id)).orElse(null);
        if (t == null && active != null) t = TaskQueueCore.raiz(active, tasks);
        if (t == null) return;
        t.autorizada = true;
        ClaudeCompanion.LOG.info("RISCO_AUTORIZADO tarefa={}", t.id());
    }

    boolean autorizada(long raiz) {
        Task t = byId(raiz);
        return t != null && t.autorizada;
    }

    /** When the owner was last asked about lacking this. */
    private final java.util.Map<String, Integer> medoDito = new java.util.HashMap<>();

    /** This task would go on at a risk the owner did not take: a fear, like any other (Persistencia.duvidar), but over by itself with this much health, or more uses than this. */
    void medo(long raiz, String falta, double precisa, String motivo, String pergunta) {
        Task r = byId(raiz);
        if (r == null) return;
        // The AI may hand over the same risky work again and again, as another task each time: the owner hears of it once.
        Integer dito = medoDito.get(falta);
        if (r.daIA() && dito != null && bot.tickCount - dito < 6000) pergunta = null;
        else medoDito.put(falta, bot.tickCount);
        largarSeAtiva(r);
        encerrarDescendentes(r, motivo, true);
        r.motivo(motivo);
        bot.session.event("Task #" + r.id() + " " + r.tipo() + " is stopped: " + motivo + ". It goes on by itself when that is over, or when " + bot.rec.ownerName + " says so; do not hand over the same work again.", false, r.solicitante());
        r.putArg("medoDe", falta);
        r.putArg("medoPrecisa", String.valueOf(precisa));
        insiste.duvidar(r, true, pergunta);
        startNext();
    }

    /** The pickaxe a mine task needs for its block; null when it needs none, or when it is itself a step to get something that lacks. */
    String picaretaDe(Task t) {
        var st = blocoDe(t);
        if (st == null) return null;
        Task m = t;
        for (int i = 0; m != null && i < 16; i++) {
            if (m.argumentos().has("supre")) return null;
            m = m.pai() == 0 ? null : byId(m.pai());
        }
        return RequisitosJogo.picaretaPara(st);
    }

    /** Another one can be made right here from the backpack (and the stone around it). */
    boolean refazPicareta(String id, ServerPlayer p) {
        return Requisitos.planoPicareta(id, RequisitosJogo.mochilaUtil(p), false, true, false).ok();
    }

    /** Another pickaxe while this one still digs the way out, as a step of the running task. False when there is no way left to get one. */
    boolean reporPicareta(ServerPlayer p) {
        Task t = active;
        String id = t == null ? null : picaretaDe(t);
        if (id == null) return false;
        pauseActive();
        if (!insiste.consegue(t, id, 1, "a que tenho só dá para sair daqui (tarefa #" + t.id() + ")", p)) return false; // the caller says what then
        startNext();
        return true;
    }

    /** The running task steps aside for a step made now. fazer: null when made, or what failed. */
    private String passoNoMeio(Task t, Supplier<String> fazer) {
        pauseActive();
        String falhou = fazer.get();
        startNext();
        return falhou;
    }

    /**
     * The route of the running task digs n blocks of rock by hand (ticks in all): makes a pickaxe first when that is
     * quicker in total (the same sum as for mining). Wood counts from trees it can walk to without digging; chests are
     * left alone, whose they are is not known yet.
     */
    boolean picaretaParaPassar(ServerPlayer p, int n, double ticks) {
        Task t = active;
        if (t == null || t.ferramentaTentada) return false;
        var pedra = net.minecraft.world.level.block.Blocks.STONE.defaultBlockState();
        int mao = Inv.breakTicks(p, net.minecraft.world.item.ItemStack.EMPTY, pedra, 1.5f, false), media = (int) Math.ceil(ticks / n);
        List<Ferramenta.Opcao> opcoes = new ArrayList<>();
        for (String mat : new String[]{"wooden", "stone"}) {
            String id = "minecraft:" + mat + "_pickaxe";
            var item = net.minecraft.core.registries.BuiltInRegistries.ITEM.getOptional(net.minecraft.resources.Identifier.parse(id)).orElse(null);
            if (item == null || BotCompat.recipeGrids(p, item, true).isEmpty()) continue;
            var s = new net.minecraft.world.item.ItemStack(item);
            opcoes.add(new Ferramenta.Opcao(id, 3, mat.equals("stone"), Math.max(1, media * Inv.breakTicks(p, s, pedra, 1.5f, false) / mao), Math.max(1, s.getMaxDamage() - 2)));
        }
        java.util.Map<String, Integer> livre = livre(Inv.summary(p), p, t.id());
        var lvl = p.level();
        World w = new World(lvl);
        BlockPos tora = Actions.findBlocks(p, s -> s.is(net.minecraft.tags.BlockTags.LOGS), 24, 8, null).stream()
                .filter(c -> Arvores.cortar(lvl, c, t.colocados())).findFirst().orElse(null);
        double longe = 0;
        if (tora != null) {
            var r = new PathSearch(w, p, Nav.feet(w, p), PathSearch.reach(w, tora, 4), false, 1500, true, CustoBloco.NAO_RECUPERAVEL).step(1500, System.nanoTime() + 5_000_000);
            if (r == null || !r.ok() || r.partial()) tora = null;
            else longe = r.tempo() / Ferramenta.PASSO;
        }
        boolean mesa = livre.getOrDefault("minecraft:crafting_table", 0) > 0
                || !Actions.findBlocks(p, s -> s.is(net.minecraft.world.level.block.Blocks.CRAFTING_TABLE), 5, 1, null).isEmpty();
        int reservadas = reservas.entrySet().stream().filter(e -> !parada(byId(e.getKey()))).mapToInt(java.util.Map.Entry::getValue).sum();
        var m = new Ferramenta.Material(Math.max(0, Requisitos.soTabuas(livre) - reservadas), Requisitos.soToras(livre), livre.getOrDefault("minecraft:stick", 0),
                livre.getOrDefault("minecraft:cobblestone", 0), mesa, tora == null ? -1 : Inv.breakTicks(p, lvl.getBlockState(tora), lvl.getBlockState(tora).getDestroySpeed(lvl, tora)), longe, -1, 0);
        var e = Ferramenta.escolher(new Ferramenta.Bloco(n, media, Integer.MAX_VALUE, media), opcoes, m);
        if (e == null) return false;
        ClaudeCompanion.LOG.info("PASSAGEM_COM_PICARETA tarefa={} blocos={} faz={} com={}t sem={}t", t.id(), n, e.item().replace("minecraft:", ""), e.com(), e.sem());
        return passoNoMeio(t, () -> {
            String falhou = criarFilho(t, e.item(), e.passos(), true);
            t.ferramentaTentada = falhou != null;
            return falhou;
        }) == null;
    }

    private final FreioIA freio = new FreioIA();

    /** Cells this task turned from lava into obsidian, null when there is no such task. */
    java.util.Set<Long> eramLava(long id) {
        Task t = byId(id);
        return t == null ? null : t.eramLava;
    }

    /** This task came out of a turn where the owner spoke. */
    boolean ordemDoDono(long id) {
        Task t = byId(id);
        return t != null && t.ordemDoDono;
    }

    /** Revision of the owner's last order (a chat line or a short control). */
    private volatile long ordemDoDono = -1;

    /** The owner while their last order is still the current one, null otherwise: what runs outside the queue came from it. */
    UUID donoDaUltimaOrdem() {
        return ordemDoDono == revision ? bot.rec.owner : null;
    }

    /** A test or local planner may enqueue the same concrete action the AI would propose. */
    public Task enqueueOwnerTask(UUID requester, String type, JsonObject arguments, int priority) {
        return onServer(() -> {
            if (!bot.rec.owner.equals(requester)) throw new IllegalArgumentException("Only the owner may request tasks");
            long rev = ownerMessage();
            Task t = new Task(requester, nextOrder(), rev, priority, Task.Authority.HOST, type, arguments);
            return proposeNow(rev, t) ? t : null;
        });
    }

    /** Real MCP action calls and test proposals meet here. A stale reply cannot change the world. */
    public boolean proposeFromAi(long expectedRevision, Task task) {
        return onServer(() -> proposeNow(expectedRevision, task));
    }

    /** Alias kept for the Portuguese design notes and probe reflection. */
    public boolean proporDaIa(long expectedRevision, Task task) {
        return proposeFromAi(expectedRevision, task);
    }

    private boolean proposeNow(long expectedRevision, Task task) {
        if (!isCurrent(expectedRevision) || task.revisao() != expectedRevision) {
            ClaudeCompanion.LOG.info("IA_DESCARTADA revisao={} atual={}", expectedRevision, revision);
            return false;
        }
        if (!bot.acesso.vale(task)) {
            ClaudeCompanion.LOG.info("IA_RECUSADA solicitante={} dono={}", task.solicitante(), bot.rec.owner);
            return false;
        }
        if (task.id() != 0) return false;
        task.id(++nextId);
        if (task.tipo().equals("entregar") && !task.argumentos().has("dim") && bot.player() != null)
            task.putArg("dim", bot.player().level().dimension().identifier().toString());
        if (acao(task) == null) task.acao = BotTools.actionForTask(bot, task.tipo(), task.argumentos());
        if (acao(task) == null) {
            task.estado(Task.State.BLOQUEADA);
            task.motivo("could not build the action");
            ClaudeCompanion.LOG.info("TAREFA_BLOQUEADA #{} {} motivo={}", task.id(), task.tipo(), task.motivo());
        }
        if (acao(task) != null) plano.dividir(task, bot.player());
        if (task.ordemDoDono && (paused || control == Control.FOLLOW)) retomarPorOrdem(task.id());
        if (soOrdem && !bot.rec.owner.equals(task.solicitante())) {
            task.segurar(true); // only the owner's order runs now, and only he takes his "pare" back
            task.motivo(paradoAntes ? PARADO_PELO_DONO : SEGUINDO);
        }
        tasks.add(task);
        reservar(task, bot.player());
        ClaudeCompanion.LOG.info("TAREFA_ACEITA #{} {} revisao={} pausado={}", task.id(), task.tipo(), task.revisao(), paused);
        // It came when called and waits for exactly this.
        if (control == Control.COME && arrivedTick >= 0 && task.ordemDoDono) {
            control = Control.NONE;
            arrivedTick = -1;
        }
        if (!paused && control == Control.NONE && acao(task) != null) startNext();
        persist();
        return true;
    }

    /**
     * A new or cleared goal: the task list stays (by priority, paused ones stay paused); only the revision moves, so
     * an AI reply planned for the old goal is discarded.
     */
    void novoObjetivo() {
        freio.donoFalou();
        revision++;
        bot.session.cancel();
        // A new goal goes first (its tasks are newer) and those of the ones waiting behind it come back by themselves after it.
        // Only a goal the owner took back or paused stops the tasks the AI made for it (held, kept in the list); the owner's
        // own go on, and so do those of this very goal, given again.
        if (bot.rec.goalActive) soltarDoObjetivo(bot.rec.goal);
        for (Task t : tasks) {
            if (!t.deObjetivo || !open(t) || t.segurar() || bot.rec.goalActive && bot.rec.goal.equals(t.objetivo)) continue;
            if (t == active) pauseActive();
            t.estado(Task.State.PAUSADA);
            t.segurar(true);
            t.motivo(bot.rec.esperando(t.objetivo) ? OBJETIVO_ANTERIOR : OBJETIVO_TROCADO);
            ClaudeCompanion.LOG.info("TAREFA_DO_OBJETIVO_PAUSADA #{} {} motivo={}", t.id(), t.tipo(), t.motivo());
        }
        boolean seguia = control == Control.FOLLOW || seguirDepois;
        if (bot.rec.goalActive && (paradoAteContinue() || seguia)) {
            // A new goal from the owner is an order too: it ends "pare" and "me segue" (a goal is long, he does not go back
            // to following by himself). What waited stays held until "continue"; an order already running goes on.
            // What waited only for "me segue" goes on after the goal; what a "pare" stopped waits for "continue".
            if (paradoAteContinue() && (paused || paradoAntes)) {
                for (Task t : tasks) if (SEGUINDO.equals(t.motivo())) t.motivo(PARADO_PELO_DONO);
                if (paused) guardarParadas(PARADO_PELO_DONO);
            } else for (Task t : tasks) if (SEGUINDO.equals(t.motivo())) {
                t.segurar(false);
                t.motivo("");
            }
            if (control == Control.FOLLOW) detachControl();
            if (control == Control.WAIT) control = Control.NONE;
            paused = soOrdem = paradoAntes = seguirDepois = false;
            ClaudeCompanion.LOG.info("OBJETIVO_APOS_{} retoma; guardadas={}", seguia ? "SEGUIR" : "PARE", tasks.stream().filter(TaskQueue::guardada).count());
        }
        if (active == null && !paused && control == Control.NONE) startNext();
        ClaudeCompanion.LOG.info("OBJETIVO_NOVO revisao={} tarefas mantidas={}", revision, tasks.stream().filter(TaskQueue::open).count());
        persist();
    }

    /** Forget unfinished work, for a fresh test scenario. */
    public void clear() {
        onServer(() -> {
            revision++;
            bot.session.cancel();
            detachCurrent();
            tasks.clear();
            active = null;
            control = Control.NONE;
            controlAction = null;
            arrivedTick = -1;
            paused = false;
            soOrdem = paradoAntes = seguirDepois = false;
            bot.setFollow(true);
            recibos.clear();
            insiste.esquecer();
            persist();
            return null;
        });
    }

    void pauseForGoal() {
        revision++;
        bot.session.cancel();
        pauseActive();
        detachControl();
        soltarDoSeguir();
        quemMandou = null;
        paused = true;
        soOrdem = false;
    }

    static final String OBJETIVO_TROCADO = "objetivo trocado";
    /** Its goal waits for a newer one to be finished (it would run in between that one's steps otherwise). */
    static final String OBJETIVO_ANTERIOR = "objetivo anterior";

    /** The goal's own tasks wait for a newer goal; the owner's orders do not. */
    void segurarObjetivoAnterior() {
        prenderDoObjetivo(OBJETIVO_ANTERIOR);
        persist();
    }

    /** The owner took the newest goal back: its tasks stop, the ones of the goal before go on. */
    void objetivoApagado() {
        prenderDoObjetivo(OBJETIVO_TROCADO);
        objetivoDeVolta(bot.rec.goal);
    }

    private void prenderDoObjetivo(String motivo) {
        for (Task t : tasks) {
            if (!t.deObjetivo || !open(t) || t.segurar()) continue;
            if (t == active) pauseActive();
            t.estado(Task.State.PAUSADA);
            t.segurar(true);
            t.motivo(motivo);
        }
    }

    /** The newer goal is over, finished or taken back: this one before it, and its tasks only, go on. Empty: none is left. */
    void objetivoDeVolta(String qual) {
        soltarDoObjetivo(qual);
        persist();
    }

    private void soltarDoObjetivo(String qual) {
        for (Task t : tasks) if (t.segurar() && (OBJETIVO_ANTERIOR.equals(t.motivo()) || OBJETIVO_TROCADO.equals(t.motivo())) && qual.equals(t.objetivo)) {
            t.segurar(false);
            t.motivo("");
        }
    }

    /** The AI put the goal in other words: its tasks are still about it. */
    void objetivoReescrito(String era, String agora) {
        for (Task t : tasks) if (era.equals(t.objetivo)) t.objetivo = agora;
        persist();
    }

    void resumeForGoal() {
        freio.donoFalou();
        revision++;
        soltarDoSeguir();
        soOrdem = false;
        soltarDoObjetivo(bot.rec.goal);
        for (Task t : tasks) if (PARADO_PELO_DONO.equals(t.motivo()) && t.segurar()) {
            t.segurar(false);
            t.motivo("");
        }
        paused = false;
        startNext();
    }




    /**
     * A parent waits for a child only while that child can still finish. A child removed, blocked ("troca") or done
     * without passing through actionFinished left the parent waiting forever (queue with tasks and nothing running).
     * Returns true when something was released.
     */
    private boolean destravar() {
        boolean solto = destravarPlanos();
        for (Task t : tasks) {
            if (t.esperaPor() == 0 || t.estado() == Task.State.AGUARDANDO) continue;
            Task filho = byId(t.esperaPor());
            if (TaskQueueCore.esperaValida(filho)) continue;
            ClaudeCompanion.LOG.info("FILA_DESTRAVADA tarefa={} esperava #{} ({})", t.id(), t.esperaPor(), filho == null ? "removida" : filho.estado());
            long era = t.esperaPor();
            if (!TaskQueueCore.filhoAguarda(filho)) t.esperaPor = 0;
            if (TaskQueueCore.filhoAguarda(filho)) {
                // Waiting for the owner is not a failure: the parent waits too and comes back with "continue".
                t.estado(Task.State.AGUARDANDO);
                t.motivo("requirement #" + era + " waits for the owner" + (filho.motivo().isEmpty() ? "" : ": " + filho.motivo()));
                ClaudeCompanion.LOG.info("TAREFA_AGUARDANDO #{} motivo={}", t.id(), t.motivo());
            } else if (TaskQueueCore.filhoFalhou(filho) && !filho.opcional()) {
                // The requirement can no longer be met this way: the parent stops with the reason (it does not wait forever).
                t.estado(Task.State.BLOQUEADA);
                t.motivo("requirement #" + era + " " + filho.estado().name().toLowerCase(java.util.Locale.ROOT)
                        + (filho.motivo().isEmpty() ? "" : ": " + filho.motivo()));
                ClaudeCompanion.LOG.info("TAREFA_BLOQUEADA #{} motivo={}", t.id(), t.motivo());
            }
            solto = true;
        }
        if (solto) persist();
        return solto;
    }

    /**
     * A plan goes on without the child that is over (blocked before it even started, removed): it looks at what there is and
     * chooses again. Asked each time something is about to start, or an older task would take the body and the plan wait for it.
     */
    private boolean destravarPlanos() {
        boolean solto = false;
        for (Task t : List.copyOf(tasks)) {
            if (t.esperaPor() == 0 || !open(t) || !Planejador.ehPlano(t)) continue;
            Task filho = byId(t.esperaPor());
            if (TaskQueueCore.esperaValida(filho)) continue;
            if (filho != null && plano.raiz(filho) == t) plano.acabou(t, filho, TaskQueueCore.filhoFalhou(filho), 0);
            else t.esperaPor = 0;
            solto = true;
        }
        return solto;
    }

    // Pure rules live in the core (nucleo/TaskQueueCore); these keep the old names for callers.
    public static String exactControl(String text) { return TaskQueueCore.exactControl(text); }
    public static Task pickNext(List<Task> list) { return TaskQueueCore.pickNext(list); }
    public static boolean preempts(Task next, Task running) { return TaskQueueCore.preempts(next, running); }

    /** Mining done and still in the backpack "agora". Server thread. */
    private int feitoPelaMochila(Task t, java.util.Map<String, Integer> agora) {
        alvos(t);
        return TaskQueueCore.feitoPelaMochila(t, agora);
    }

    /** Short orders are outside the task list and win as soon as the chat reaches the server. */
    public void control(UUID requester, String phrase) {
        onServer(() -> {
            controlNow(requester, phrase);
            return null;
        });
    }

    private void controlNow(UUID requester, String phrase) {
        try {
            controlNow0(requester, phrase);
        } finally {
            persist();
        }
    }

    private void controlNow0(UUID requester, String phrase) {
        boolean dono = bot.rec.owner.equals(requester);
        if (!dono) {
            boolean dele = Permissoes.tarefasDe(requester, tasks).stream().anyMatch(TaskQueue::viva);
            if (!bot.acesso.controle(requester, phrase, paradoPeloDono(), dele)) {
                ClaudeCompanion.LOG.info("CONTROLE_RECUSADO solicitante={} frase={}", requester, phrase);
                return;
            }
            ClaudeCompanion.LOG.info("CONTROLE {} solicitante={}", phrase, requester);
            if (phrase.equals("troca") || bot.acesso.nivel(requester) == Permissoes.Nivel.AJUDANTE) {
                controleDoAjudante(requester, phrase);
                return;
            }
        } else {
            // Somebody else's word does not throw away what the owner has just said and the AI has not answered yet.
            freio.donoFalou();
            bot.session.progrediu();
            ordemDoDono = ++revision;
            ClaudeCompanion.LOG.info("CONTROLE {} revisao={}", phrase, revision);
            bot.session.cancel();
        }
        if (!phrase.equals("continue") && !phrase.equals("continue mesmo assim") && !phrase.equals("troca")) quemMandou = dono ? null : requester;
        if (phrase.equals("continue mesmo assim")) {
            autorizar();
            phrase = "continue";
        }
        if (!phrase.equals("troca")) soltarDoSeguir(); // "troca" is about the order itself, he still wants to be followed after it
        if (phrase.equals("continue")) {
            for (Task t : tasks) {
                // Held by a goal change: their own goal brings those back, not a plain continue.
                if (OBJETIVO_TROCADO.equals(t.motivo()) || OBJETIVO_ANTERIOR.equals(t.motivo())) continue;
                if (!dono && (guardada(t) || t.estado() == Task.State.AGUARDANDO && bot.rec.owner.equals(t.solicitante()))) continue; // the owner's "pare", or his answer
                t.segurar(false);
                if (PARADO_PELO_DONO.equals(t.motivo())) t.motivo("");
                // A task waiting for the owner tries again: a delivery checks its receipt at the chest, never repeats blindly.
                if (t.estado() == Task.State.AGUARDANDO) {
                    t.estado(Task.State.PAUSADA);
                    t.acao = null;
                }
            }
            if (dono) insiste.dono();
            detachControl();
            paused = false;
            soOrdem = false;
            control = Control.NONE;
            bot.setFollow(true);
            startNext();
            return;
        }
        if (phrase.equals("troca")) {
            // After "pare" only the new way runs; the old tasks stay held until "continue", like any order after "pare".
            if (paused) retomarPorOrdem(nextId + 1);
            detachControl();
            paused = false;
            Task t = active;
            if (t != null) {
                pauseActive();
                t.estado(Task.State.BLOQUEADA);
                t.motivo("owner requested another way");
                t.putArg("fim", 1);
                Task pedida = TaskQueueCore.raiz(t, tasks);
                if (pedida != t) {
                    encerrarDescendentes(pedida, "owner requested another way", false);
                    pedida.estado(Task.State.BLOQUEADA);
                    pedida.motivo("owner requested another way");
                    pedida.putArg("fim", 1);
                    // A plan says it below, with where its furnaces were left.
                    if (pedida != plano.raiz(t)) ClaudeCompanion.LOG.info("TAREFA_BLOQUEADA #{} {} motivo={}", pedida.id(), pedida.tipo(), pedida.motivo());
                }
                ClaudeCompanion.LOG.info("TAREFA_BLOQUEADA #{} {} motivo={}", t.id(), t.tipo(), t.motivo());
            }
            // Also with the body free, standing next to its furnaces.
            Task r = t != null ? plano.raiz(t) : tasks.stream().filter(x -> open(x) && !x.segurar() && Planejador.ehPlano(x)).max(java.util.Comparator.comparingLong(Task::ordemOrigem)).orElse(null);
            if (r != null) {
                r.motivo("owner requested another way" + plano.encerrarFilhas(r, "owner requested another way"));
                r.estado(Task.State.BLOQUEADA);
                r.putArg("fim", 1);
                r.esperaPor = 0;
                ClaudeCompanion.LOG.info("TAREFA_BLOQUEADA #{} {} motivo={}", r.id(), r.tipo(), r.motivo());
            }
            bot.session.palavra(bot.rec.ownerName + " asked you to try another way. Propose one concrete next action and end your turn.", requester);
            return;
        }
        pauseActive();
        detachControl();
        switch (phrase) {
            case "pare" -> {
                paused = true;
                soOrdem = false;
                control = Control.NONE;
                if (dono) bot.setGuard(false);
                bot.setFollow(false);
            }
            case "espera" -> {
                paused = true;
                soOrdem = false;
                control = Control.WAIT;
                bot.setFollow(false);
            }
            // After "pare" these two are obeyed but do not end it: the old tasks wait for "continue" (paused stays as it is).
            case "me segue" -> {
                control = Control.FOLLOW;
                if (dono) bot.setFollow(true);
                controlAction = new Actions.Follow(alvoDoControle(), Config.botFollowDistance);
                bot.start(controlAction);
            }
            case "vem cá", "vem ca" -> {
                control = Control.COME;
                arrivedTick = -1;
                controlAction = new Actions.GoTo(null, alvoDoControle(), 2.5);
                bot.start(controlAction);
            }
            default -> throw new IllegalArgumentException("Unknown control " + phrase);
        }
    }

    /** Who said the last "pare", "espera", "vem cá" or "me segue"; null for the owner. */
    private UUID quemMandou;

    private UUID alvoDoControle() { return quemMandou == null ? bot.rec.owner : quemMandou; }

    /** It is stopped, called or following by the owner's word: only his takes that back. */
    private boolean paradoPeloDono() { return quemMandou == null && (paused || soOrdem || control != Control.NONE); }

    private static final String PAROU_QUEM_PEDIU = "parado por quem pediu";
    private static final String REVOGADA = "permissão revogada";

    /** A helper's short phrase, and "troca" of anybody but the owner, touches only what they asked for. */
    private void controleDoAjudante(UUID quem, String phrase) {
        for (Task t : Permissoes.tarefasDe(quem, tasks)) {
            if (!viva(t)) continue;
            switch (phrase) {
                case "pare" -> {
                    if (t.segurar()) continue;
                    largarSeAtiva(t);
                    t.segurar(true);
                    t.motivo(PAROU_QUEM_PEDIU);
                }
                case "continue" -> {
                    if (!PAROU_QUEM_PEDIU.equals(t.motivo())) continue;
                    t.segurar(false);
                    t.motivo("");
                }
                default -> cancelar(t, "requester wanted another way");
            }
        }
        if (phrase.equals("troca")) bot.session.palavra("They asked you to try another way. Propose one concrete next action and end your turn.", quem);
        startNext();
    }

    /** Over for good, wherever it was: nothing brings it back. */
    private void cancelar(Task t, String por) {
        largarSeAtiva(t);
        t.estado(Task.State.BLOQUEADA);
        t.motivo(por);
        t.putArg("fim", 1);
        for (String k : new String[]{"duvida", "desde", "visto", "tentarEm"}) t.tiraArg(k);
        t.segurar(false);
        t.esperaPor = 0;
        t.esperaForno = false;
        t.acao = null;
        liberar(t);
        ClaudeCompanion.LOG.info("TAREFA_CANCELADA #{} {} motivo={}", t.id(), t.tipo(), por);
    }

    /** Stopped, and by this player. */
    boolean paradoPor(UUID quem) { return paused && quem.equals(quemMandou); }

    /** The owner took a permission back: all they asked for ends in this very tick, steps too. How many tasks that was. */
    int revogar(UUID quem) {
        int n = 0;
        for (Task t : Permissoes.tarefasDe(quem, tasks)) {
            if (!viva(t) && t.estado() != Task.State.AGUARDANDO) continue;
            if (t.pai() == 0) n++;
            cancelar(t, REVOGADA);
        }
        if (quem.equals(quemMandou)) {
            if (control != Control.NONE) detachControl();
            quemMandou = null; // still stopped, when they had stopped it: now for the owner to say
        }
        startNext();
        persist();
        return n;
    }

    /**
     * How many of this item a helper may be given: not what a task needs or makes, not what was got for somebody else (also
     * by a task that is over), and never the last tool or armor of a kind, unless it was made for them.
     */
    int sobraPara(UUID quem, String item, ServerPlayer p) {
        var it = Inv.exactItem(item);
        if (it == null || Inv.protegido(p, active == null ? 0 : active.id()).test(new net.minecraft.world.item.ItemStack(it))) return 0;
        java.util.Map<String, Integer> bag = Inv.summary(p);
        int livre = bag.getOrDefault(item, 0), dele = 0;
        for (Task t : tasks) {
            int n = t.posse(bag).getOrDefault(item, 0);
            // Picked up from the ground is not theirs: it may be what somebody lost.
            if (t.solicitante().equals(quem) && !t.tipo().equals("collect_items")) dele += n;
            else livre -= n;
            if (open(t) && Planejador.itens(t) && plano.aumentavel(t, item)) return 0;
        }
        return new net.minecraft.world.item.ItemStack(it).isDamageableItem() ? Math.max(Math.min(livre, dele), livre - 1) : livre;
    }

    /** Right before each tick of a task's action. False when the permission it was asked for with is gone: then it is over. */
    boolean aindaVale(Action a) {
        if (active == null || acao(active) != a || bot.acesso.vale(active)) return true;
        revogar(active.solicitante());
        return false;
    }

    void tick() {
        observeBackpack();
        observarParadas();
        reissueControl();
        if (bot.tickCount % 20 == 0) destravar();
        olharVez();
        if (bot.tickCount % 20 == 5) cuidarDoObjetivo();
        insiste.tick();
        if (control == Control.COME && arrivedTick >= 0 && bot.tickCount - arrivedTick >= COME_QUIET_TICKS) {
            control = Control.NONE;
            arrivedTick = -1;
            if (!paused()) bot.setFollow(true); // stopped before: it stays here, next to the owner
            ClaudeCompanion.LOG.info("VEM_CA_TERMINOU tick={} parado={}", bot.tickCount, paused);
            startNext();
        }
        // A batch of a plan steps aside as soon as its furnace is lit: with 6 of them a second each would add up.
        if (bot.tickCount % 20 == 0 || active != null && Planejador.lote(active)) fornoEnquantoTrabalha();
        if (!paused && control == Control.NONE && active == null) startNext();
        else if (trocaPendente && !paused && control == Control.NONE && !bot.reflexBusy()) {
            // something more urgent (or newer) came in during a reflex: now that it is over, it goes first.
            Task vez = pickNext(tasks);
            if (vez != null && active != null && preempts(vez, active)) {
                Task antes = active;
                startNext();
                if (active != antes && active != null) ClaudeCompanion.LOG.info("TROCA_APOS_REFLEXO tarefa={} passou na frente de #{}", active.id(), antes.id());
            } else trocaPendente = false;
        }
        registrarEspera();
        ordemTerminou();
        if (!paused && control == Control.NONE) ferroNoMeio();
        if (active != null && bot.tickCount % 20 == 0) persist();
        if (active != null && bot.tickCount % 4 == 0) {
            var st = blocoDe(active);
            ServerPlayer p = bot.player();
            if (st != null && p != null && RequisitosJogo.picaretaPara(st) != null && !RequisitosJogo.temFerramenta(p, st)) {
                // The pickaxe is about to break (or broke): stop before digging by hand, the check above makes another.
                Task t = active;
                ClaudeCompanion.LOG.info("REQUISITO_RECONFERIDO tarefa={} ferramenta no fim", t.id());
                pauseActive();
                t.motivo("pickaxe worn out");
                startNext();
            }
        }
    }

    /** Next time the iron pickaxe may be worked out for the running task (the scan is not for every tick). */
    private int ferroEm;
    /** The task that wait is for: one task's answer never holds back another's. 0: ask at the next chance. */
    private long ferroDe;

    /**
     * The task itself may bring in the iron for a better pickaxe: worked out once, between two targets, when there is
     * enough of it. Decided, the task pauses, the furnace is loaded and it mines on while the iron smelts.
     */
    private void ferroNoMeio() {
        if (active == null || active.ferro != 0 || active.id() == ferroDe && bot.tickCount < ferroEm || !(acao(active) instanceof Actions.Mine m) || !m.entreAlvos()
                || bot.action != m || bot.reflexBusy()) return;
        ServerPlayer p = bot.player();
        if (p == null || Inv.count(p, s -> s.is(net.minecraft.world.item.Items.RAW_IRON) || s.is(net.minecraft.world.item.Items.IRON_INGOT)) < Ferramenta.FERROS) return;
        ferroEm = bot.tickCount + 400;
        ferroDe = active.id();
        if (!decidirFerro(active, p)) return;
        pauseActive();
        startNext();
    }

    /** startNext was asked for with a task running, but a reflex had the body. */
    private boolean trocaPendente;

    private final EsperaFila espera = new EsperaFila();

    /** A task could run but a reflex or an action from outside the queue holds the body: say so in the log. */
    private void registrarEspera() {
        String causa = "";
        Task vez = null;
        if (!paused && active == null) {
            // The one that would really start; one whose action is not built yet only when there is no other.
            vez = pickNext(tasks);
            if (vez == null) vez = tasks.stream().filter(TaskQueueCore::esperandoVez).findFirst().orElse(null);
        }
        if (vez != null) {
            causa = control != Control.NONE ? "controle_" + control.name().toLowerCase(Locale.ROOT) : bot.reflexo();
            Action a = bot.action;
            if (causa.isEmpty() && a != null) causa = "acao_" + a.kind;
            if (causa.isEmpty()) causa = "nada"; // the body is free and it still does not start: a defect, never silent
        }
        semComecar = causa.isEmpty() ? null : new SemComecar(vez.id(), causa);
        int ticks = espera.observar(causa, bot.tickCount);
        if (ticks >= 0) ClaudeCompanion.LOG.info("FILA_ESPERA tarefa={} {} corpo_com={} ha={}t", vez.id(), vez.tipo(), causa, ticks);
    }

    /** A task that should run and does not. causa: "nada", "acao_...", "reflexo_..." or "circulo". */
    record SemComecar(long tarefa, String causa) {}

    private SemComecar semComecar;

    /** What there is to do and does not start, for Olheiro; null when all is well, or it waits for the owner's word or an action that is looked after. */
    SemComecar semComecar() {
        if (paused || active != null || control != Control.NONE) return null;
        if (semComecar == null) {
            Task t = TaskQueueCore.emCirculo(tasks);
            return t == null ? null : new SemComecar(t.id(), "circulo");
        }
        String c = semComecar.causa();
        if (c.startsWith("acao_")) return bot.action != null && bot.action.endless() ? semComecar : null;
        if (c.equals("esconder") || c.equals("recuperar") || c.equals("abrigo")) return null; // Viver has its own limits; walls are not let go of with monsters at them
        return c.equals("nada") ? semComecar : new SemComecar(semComecar.tarefa(), "reflexo_" + c);
    }

    /** Another way to get it going, a different one each time (Olheiro). What it did, for the log and the panel. */
    String sacudir(long id, int degrau, String causa) {
        Task t = byId(id);
        ServerPlayer p = bot.player();
        if (t == null || p == null) return "a tarefa já saiu";
        if (causa.startsWith("reflexo_")) {
            // Not the task's fault: only the reflex is let go.
            bot.soltarReflexo(p, degrau > 1);
            if (degrau < 3) return "larguei o reflexo";
            bot.say(bot.rec.ownerName + ", estou preso em " + Actions.fmt(p.blockPosition()) + " (" + causa.substring(8).replace('_', ' ') + ") e não consigo sair sozinho.");
            return "larguei o reflexo de novo e avisei o dono";
        }
        Task r = TaskQueueCore.raiz(t, tasks);
        if (degrau == 1 && !causa.equals("circulo")) {
            if (causa.startsWith("acao_")) {
                bot.stopCurrent(p, "it kept the queue waiting");
                return "larguei o que estava na frente";
            }
            t.acao = null;
            t.ferramentaTentada = true; // without what is only an extra
            t.ferro = 3;
            startNext();
            return "refiz a tarefa";
        }
        if (degrau <= 2) {
            encerrarDescendentes(r, "it did not start", true);
            insiste.retomar(r, false);
            startNext();
            persist();
            return "refiz o plano dela desde o começo";
        }
        encerrarDescendentes(r, "it did not start", true);
        r.motivo("it does not start (" + causa + ")");
        if (r.argumentos().has("interno") || r.daIA()) {
            cancelar(r, r.motivo());
            if (r.argumentos().has("interno")) return "desisti dela";
            bot.session.urgent("Task #" + r.id() + " " + r.tipo() + " does not start, whatever I try. Hand over another way to do it.", r.solicitante());
            return "pedi outro jeito à IA";
        }
        insiste.duvidar(r, false, "não consigo começar a tarefa #" + r.id() + " (" + r.tipo() + "). Tento de novo de vez em quando; se souber um jeito, me diga.");
        startNext();
        return "perguntei ao dono";
    }

    /** Also called by Bot at the end of its tick: keeps the last backpack seen alive, so a death does not lose the last items. */
    void observeBackpack() {
        if (active == null || active.estado() != Task.State.FAZENDO) return;
        ServerPlayer p = bot.player();
        if (p == null || p.isDeadOrDying()) return;
        int fp = Inv.fingerprint(p);
        if (fp != lastFingerprint || bot.tickCount % 20 == 0) {
            boolean changed = fp != lastFingerprint;
            lastFingerprint = fp;
            if (changed) recontarRodando(active, Inv.summary(p));
            countProgress(active);
            // Progress alone also goes into the world data, so the next world save has it.
            if (changed) persist();
        }
    }

    /** Progress is what reached the backpack, not the action's own counter (BASE32: mine said 28, backpack had 32). */
    private void countProgress(Task t) {
        ServerPlayer p = bot.player();
        if (p == null) return;
        lastBackpack = Inv.summary(p);
        t.progresso(Task.describe(t.saldo(lastBackpack)));
    }

    private int fpParadas;

    /** Tasks that are not running lose count too when their items leave the backpack (death, thrown, crafted). */
    private void observarParadas() {
        ServerPlayer p = bot.player();
        if (p == null || p.isDeadOrDying() || bot.tickCount % 10 != 0) return;
        int fp = Inv.fingerprint(p);
        if (fp == fpParadas) return;
        fpParadas = fp;
        java.util.Map<String, Integer> bag = Inv.summary(p);
        boolean mudou = false;
        for (Task t : tasks) if (t != active && (open(t) || t.estado() == Task.State.AGUARDANDO)) {
            t.aparar(bag);
            mudou |= reconferir(t, bag);
        }
        if (mudou) persist();
    }

    /** Counts a stopped task again from the backpack; a mine task then asks for what was lost. True when it changed. */
    private boolean reconferir(Task t, java.util.Map<String, Integer> bag) {
        if (!t.temContagem()) return false;
        String antes = t.progresso();
        t.progresso(Task.describe(t.saldo(bag)));
        if (t.tipo().equals("mine")) {
            int agora = feitoPelaMochila(t, bag), era = t.contado;
            t.contado = agora;
            if (era >= 0) perder(t, (era - agora) * t.unidadesPorItem);
            if (era >= 0 && era != agora) ClaudeCompanion.LOG.info("PROGRESSO_{} tarefa={} de={} para={}", agora < era ? "DESCEU" : "SUBIU", t.id(), era, agora);
        }
        return !antes.equals(t.progresso());
    }

    /** The bot just gave items to the owner: collecting tasks keep them counted. */
    void deuAoDono(java.util.Map<String, Integer> antes, java.util.Map<String, Integer> depois) {
        plano.deu(antes, depois);
        for (Task t : tasks) {
            if (t == active || !open(t) && t.estado() != Task.State.AGUARDANDO || !t.deuAoDono(antes, depois)) continue;
            ClaudeCompanion.LOG.info("ENTREGUE_AO_DONO tarefa={} conta como feito: {}", t.id(), Task.describe(t.entregueAoDono()));
        }
        persist();
    }

    /** Back from where it died: what the task it was at had broken and not picked up yet lay there too, and counts for it. */
    private void creditarBusca(Task busca) {
        var a = busca.argumentos();
        Task era = a.has("por") ? byId(a.get("por").getAsLong()) : null;
        if (era == null || !open(era)) return;
        for (Task t : tasks) {
            // The one that was digging: that task, or the step of it that was at it.
            if (!open(t) || !t.tipo().equals("mine") || TaskQueueCore.raiz(t, tasks) != era) continue;
            for (String item : alvos(t)) {
                int mais = busca.saldo(backpack()).getOrDefault(item, 0) - (a.has("caiu:" + item) ? a.get("caiu:" + item).getAsInt() : 0);
                if (mais <= 0) continue;
                t.creditar(item, mais);
                ClaudeCompanion.LOG.info("BUSCA_CONTA_PARA tarefa={} item={} mais={}", t.id(), item, mais);
            }
            return;
        }
    }

    /** Units lost (or back, when negative) by a mine task: its counters go back and it mines them again. */
    private void perder(Task t, double unidades) {
        t.resto += unidades;
        int n = TaskQueueCore.inteiro(t.resto);
        if (n == 0) return;
        t.resto -= n;
        t.perdidas = Math.max(0, t.perdidas + n);
        Action.Recontavel m = acao(t) instanceof Action.Recontavel x ? x : null;
        var c = TaskQueueCore.ajustar(new TaskQueueCore.Conta(t.feito, m == null ? 0 : m.unidades(), m == null ? 0 : m.pedido()), n);
        t.feito = c.antes();
        if (m != null) m.recontar(c.aqui(), c.pedido());
    }

    /** The items a mine task counts, empty when they are not known. */
    private java.util.Set<String> alvos(Task t) {
        ServerPlayer p = bot.player();
        if (!t.tipo().equals("mine")) return java.util.Set.of();
        if (t.argumentos().has("drop")) return java.util.Set.of(t.argumentos().get("drop").getAsString());
        if (t.alvos == null && p != null) t.alvos = RequisitosJogo.dropsDe(p, t.argumentos());
        return t.alvos == null ? java.util.Set.of() : t.alvos;
    }

    /** What a finished task lacks of its "count", null when nothing or when that kind of task is not counted. */
    private String faltou(Task t) {
        var a = t.argumentos();
        if (!a.has("count")) return null;
        int pedido = Math.max(a.get("count").getAsInt(), a.has("quer") ? a.get("quer").getAsInt() : 0), feito;
        // A block that drops nothing is counted by the blocks broken, the others by the backpack.
        // feito already includes the action that just ended (feitoTotal() here would count it twice).
        if (t.tipo().equals("mine")) feito = alvos(t).isEmpty() ? t.feito : feitoPelaMochila(t, backpack());
        else if (TaskQueueCore.contaUnidades(t.tipo())) feito = t.feito;
        else return null;
        String item = a.has("item") ? a.get("item").getAsString() : a.has("block") ? a.get("block").getAsString() : a.has("target") ? a.get("target").getAsString() : "";
        return TaskQueueCore.faltou(t.tipo(), feito, pedido, item);
    }

    /**
     * The AI called stop in a turn the owner did not speak in: ends the running task when the AI itself proposed it.
     * Returns why not otherwise. Never the owner's "pare" (the queue is not paused).
     */
    String pararDaIA() {
        if (control != Control.NONE) return "Refused: " + bot.rec.ownerName + " told you to " + (control == Control.FOLLOW ? "follow them" : control == Control.COME ? "come" : "wait")
                + " and did not take it back. End this turn.";
        Task t = active;
        if (t == null) return "Nothing is running. End this turn.";
        Task raiz = TaskQueueCore.raiz(t, tasks);
        if (!raiz.daIA()) {
            ClaudeCompanion.LOG.info("STOP_IA_RECUSADO tarefa=#{} {} pedida pelo dono", raiz.id(), raiz.tipo());
            return "Refused: task #" + raiz.id() + " " + raiz.tipo() + " was asked by " + bot.rec.ownerName + ", who did not tell you to stop it. Let it run and end this turn.";
        }
        pauseActive();
        for (Task f = t; f != null; f = f.pai() == 0 ? null : byId(f.pai())) {
            f.estado(Task.State.BLOQUEADA);
            f.motivo("stopped by the AI, it had proposed it");
            f.putArg("fim", 1);
            f.esperaPor = 0;
            liberar(f);
        }
        Task doPlano = plano.raiz(t);
        if (doPlano != null) plano.encerrarFilhas(doPlano, "stopped by the AI, it had proposed it");
        ClaudeCompanion.LOG.info("STOP_IA tarefa=#{} {} (proposta da propria IA)", raiz.id(), raiz.tipo());
        startNext();
        persist();
        return null;
    }

    /** Trunks task id already judged a tree (kept between its actions); a throwaway set for none. */
    java.util.Set<Long> troncosDe(long taskId) {
        Task t = byId(taskId);
        return t == null ? new java.util.HashSet<>() : t.troncos;
    }

    /** Spots of this task from where it broke blocks and lost the drops (kept between its actions). */
    java.util.Map<Long, Integer> semColetaDe(long taskId) {
        Task t = byId(taskId);
        return t == null ? new java.util.HashMap<>() : t.semColeta;
    }

    /** This item counts for the running mine task. */
    boolean contaPara(long taskId, String item) {
        return active != null && active.id() == taskId && alvos(active).contains(item);
    }

    /** What the running mine task will still lack after taking its own blocks down; 0 when that cannot be told. */
    int faltaAntesDeDescer(long taskId, int dePe, int noChao) {
        ServerPlayer p = bot.player();
        if (p == null || active == null || active.id() != taskId || !active.tipo().equals("mine") || !active.argumentos().has("count")) return 0;
        var alvos = alvos(active);
        // Not floored at 0: its own blocks of that kind that it put down count as minus here and as plus in dePe.
        var saldo = active.saldo(Inv.summary(p));
        int tem = alvos.stream().mapToInt(id -> saldo.getOrDefault(id, 0)).sum();
        int falta = TaskQueueCore.faltaAntesDeDescer(active.argumentos().get("count").getAsInt(), tem, dePe, noChao);
        return falta > 0 && RequisitosJogo.dropCerto(p, active.argumentos(), alvos) ? falta : 0;
    }

    /**
     * the running mine task loses (or finds again) items right when it happens. Blocks of its own that it puts
     * down are not a loss: they still stand and come back when it takes them down.
     */
    private void recontarRodando(Task t, java.util.Map<String, Integer> bag) {
        var alvos = alvos(t);
        if (alvos.isEmpty()) return;
        int agora = alvos.stream().mapToInt(id -> bag.getOrDefault(id, 0)).sum(), antes = t.naMochila, postos = t.postos;
        t.naMochila = agora;
        t.postos = 0;
        if (antes < 0) return;
        int perda = TaskQueueCore.perdaRodando(antes, agora, postos);
        int feito = feitoPelaMochila(t, bag);
        if (perda > 0) {
            perder(t, perda * t.unidadesPorItem);
            ClaudeCompanion.LOG.info("PROGRESSO_DESCEU tarefa={} rodando, perdeu={} na_mochila={}", t.id(), perda, agora);
        } else if (agora > antes && t.perdidas > 0) {
            // Picked up what it had lost (its own death drop): the backpack shows more than the counter.
            int volta = Math.min((int) (feito * t.unidadesPorItem) - t.feitoTotal(), t.perdidas);
            if (volta > 0) {
                perder(t, -volta);
                ClaudeCompanion.LOG.info("PROGRESSO_SUBIU tarefa={} rodando, recuperou={} na_mochila={}", t.id(), volta, agora);
            }
        } else marcarRazao(t, feito);
    }

    /** Blocks per counted item: below 1 when a block drops many; never above 1 (drops still on the ground). */
    private static void marcarRazao(Task t, int itens) {
        if (itens > 0 && t.feitoTotal() > 0) t.unidadesPorItem = Math.min(1, t.feitoTotal() / (double) itens);
    }

    /** A stretch just closed with this backpack: from here on, losses are measured against it. */
    private void marcarContado(Task t, java.util.Map<String, Integer> bag) {
        if (!t.tipo().equals("mine")) return;
        t.contado = feitoPelaMochila(t, bag);
        marcarRazao(t, t.contado);
    }

    private void closeCount(Task t) {
        ServerPlayer p = bot.player();
        if (p == null) return;
        java.util.Map<String, Integer> bag = Inv.summary(p);
        t.fecharContagem(bag);
        t.progresso(Task.describe(t.saldo(bag)));
        marcarContado(t, bag);
    }

    /** Called before Bot removes a completed action. */
    void actionFinished(Action action) {
        if (action == controlAction) {
            action.reported.set(true);
            controlAction = null;
            if (control == Control.COME) arrivedTick = bot.tickCount;
            else if (control == Control.FOLLOW) control = Control.NONE;
            return;
        }
        if (active == null || acao(active) != action) return;
        action.reported.set(true);
        closeCount(active);
        if (action.failed && !action.aguardando && active.tipo().equals("mine") && active.argumentos().has("count")) {
            int want = active.argumentos().get("count").getAsInt(), got = feitoPelaMochila(active, backpack());
            if (got >= want) action.aprovar("got " + got + " of " + want + " after sweeping up and taking its own blocks down (" + action.result() + ")");
        }
        // Mining is checked by the backpack: drops it missed are fetched with another try for the rest (BASE32: 28 vs 32).
        if (!action.failed && active.tipo().equals("mine") && active.argumentos().has("count")) {
            int want = active.argumentos().get("count").getAsInt(), got = feitoPelaMochila(active, backpack());
            ServerPlayer pc = bot.player();
            boolean certo = got < want && pc != null && RequisitosJogo.dropCerto(pc, active.argumentos(), alvos(active));
            active.tentativas = TaskQueueCore.tentativasUsadas(active.tentativas, active.conferido, got, certo);
            active.conferido = got;
            if (got < want && active.tentativas >= 2 && certo)
                action.reprovar("only " + got + " of " + want + " reached the backpack, the other drops were lost (" + action.result() + ")");
            else if (got < want && active.tentativas < 2) {
                active.tentativas++;
                active.feito = got;
                active.unidadesPorItem = 1;
                active.acao = BotTools.actionForTask(bot, "mine", active.argumentos(), got);
                if (acao(active) != null) {
                    acao(active).taskId = active.id();
                    active.estado(Task.State.PENDENTE);
                    ClaudeCompanion.LOG.info("MINERACAO_CONFERIDA tarefa={} mochila={} pedido={} busca o resto", active.id(), got, want);
                    active = null;
                    persist();
                    return;
                }
            }
        }
        active.feito = active.feitoTotal();
        String faltou = action.failed || action.aguardando ? null : faltou(active);
        if (faltou != null && insiste.insisteNoResto(active)) action.reprovar(faltou + ". " + action.result()); // goes on for the rest, another way
        else if (faltou != null) {
            // Never "done" in silence with less than asked.
            action.aprovar(faltou + ". " + action.result());
            active.motivo(faltou);
            ServerPlayer dono = bot.owner();
            if (active.pai() == 0 && dono != null) dono.sendSystemMessage(net.minecraft.network.chat.Component.literal(
                    "[" + bot.name() + "] A tarefa #" + active.id() + " terminou com menos do que o pedido: " + faltou + "."));
        }
        if (active.tipo().equals("buscar_itens")) creditarBusca(active);
        active.acao = null;
        active.estado(action.aguardando ? Task.State.AGUARDANDO : action.failed ? Task.State.BLOQUEADA : Task.State.CONCLUIDA);
        if (action.failed) active.motivo(action.result());
        Task finished = active;
        active = null;
        liberar(finished);
        if (!action.failed && !action.aguardando && bot.rec.owner.equals(finished.solicitante())) bot.session.progrediu();
        if (!action.failed && !action.aguardando && finished.pai() == 0) bot.licoes.terminou(finished.id());
        ClaudeCompanion.LOG.info("TAREFA_{} #{} {} motivo={}", finished.estado() == Task.State.CONCLUIDA ? "CONCLUIDA"
                : finished.estado() == Task.State.AGUARDANDO ? "AGUARDANDO" : "BLOQUEADA", finished.id(), finished.tipo(),
                action.result() == null ? "" : action.result().replace('\n', ' '));
        if (action.aguardando && !finished.argumentos().has("perguntou")) bot.say(bot.rec.ownerName + ", task #" + finished.id() + " waits for you: " + action.result());
        if (Planejador.ehPlano(byId(finished.pai))) {
            plano.acabou(byId(finished.pai), finished, action.failed, finished.tipo().equals("mine") ? feitoPelaMochila(finished, backpack()) : 0);
            persist();
            return; // the AI hears of the plan, not of each step
        }
        boolean passo = plano.raiz(finished) != null && plano.raiz(finished) != finished;
        if (finished.pai != 0) {
            Task parent = byId(finished.pai);
            if (parent != null && parent.esperaPor == finished.id() && action.aguardando) {
                // The requirement waits for the owner: the parent waits with it and keeps waiting for this child, so
                // "continue" resumes the child and never plans a duplicate requirement.
                parent.estado(Task.State.AGUARDANDO);
                parent.motivo("requirement #" + finished.id() + " waits for the owner: " + action.result());
                ClaudeCompanion.LOG.info("TAREFA_AGUARDANDO #{} motivo={}", parent.id(), parent.motivo());
            } else if (parent != null && parent.esperaPor == finished.id() && !action.failed && finished.argumentos().has("substitui")) {
                // It lacked materials and the whole thing was made as a list of items: that was the task.
                parent.esperaPor = 0;
                parent.acao = null;
                parent.feito += finished.argumentos().get("substitui").getAsInt();
                parent.estado(Task.State.CONCLUIDA);
                parent.motivo("");
                liberar(parent);
                ClaudeCompanion.LOG.info("TAREFA_CONCLUIDA #{} {} motivo=by #{}: {}", parent.id(), parent.tipo(), finished.id(), action.result());
                finished = parent;
                insiste.entregou(parent);
            } else if (parent != null && parent.esperaPor == finished.id()) {
                parent.esperaPor = 0;
                boolean dispensavel = finished.opcional();
                if (action.failed && dispensavel && finished.tipo().equals("requisito")) parent.ferramentaTentada = true;
                if (action.failed && dispensavel) ClaudeCompanion.LOG.info("FERRAMENTA_FALHOU tarefa={} requisito=#{}: segue sem ela", parent.id(), finished.id());
                // The requirement may be met anyway (another task's requirement brought enough): check before blocking.
                ServerPlayer pp = bot.player();
                boolean jaTem = false;
                if (action.failed && !dispensavel && pp != null && parent.tipo().equals("craft")) {
                    var pa = parent.argumentos();
                    int need = Requisitos.tabuasParaFabricar(pa.has("item") ? pa.get("item").getAsString() : "", pa.has("count") ? pa.get("count").getAsInt() : 1);
                    jaTem = need > 0 && tabuasLivres(pp, parent.id()) >= need;
                    if (jaTem) ClaudeCompanion.LOG.info("REQUISITO_ATENDIDO tarefa={} o requisito #{} falhou, mas o material ja esta na mochila", parent.id(), finished.id());
                }
                if (action.failed && !jaTem && !dispensavel) {
                    parent.estado(Task.State.BLOQUEADA);
                    parent.motivo("requirement #" + finished.id() + " failed: " + action.result());
                    ClaudeCompanion.LOG.info("TAREFA_BLOQUEADA #{} {} motivo={}", parent.id(), parent.tipo(), parent.motivo());
                }
            }
        }
        persist();
        // The AI hears of the task somebody asked for, not of its steps.
        if (passo || finished.pai() != 0 || finished.argumentos().has("interno")) return;
        if (!action.failed) insiste.entregou(finished);
        if (action.failed) {
            // The mod tries the other ways first; the AI hears of it only when there is none left.
            boolean jaDisse = finished.argumentos().has("perguntou");
            if (insiste.tratar(finished) || jaDisse) return; // a doubt tried again now and then is not news
        }
        String counted = finished.progresso().isEmpty() ? "" : " Counted in the backpack: " + finished.progresso() + ".";
        if (!action.failed && finished.argumentos().has("inteiro") && finished == planoDoObjetivo()) {
            objetivoPronto(finished);
            return;
        }
        String fim = "Task #" + finished.id() + " " + (action.failed ? "failed: " : "finished: ") + action.result() + counted;
        if (freio.terminou(bot.rec.goalActive && !bot.rec.goal.isBlank())) bot.session.urgent(fim, finished.solicitante());
        else {
            bot.session.event(fim, false, finished.solicitante()); // told in the next turn, but opens none
            if (freio.avisar()) {
                ClaudeCompanion.LOG.info("FREIO_IA {} tarefas seguidas sem fala do dono e sem objetivo: a IA nao e mais chamada", FreioIA.LIMITE);
                ServerPlayer o = bot.owner();
                if (o != null) o.sendSystemMessage(net.minecraft.network.chat.Component.literal("[" + bot.name() + "] Fiz " + FreioIA.LIMITE
                        + " tarefas seguidas sem você falar comigo e parei de planejar, para não gastar à toa. Fale comigo para eu continuar."));
            }
        }
    }

    /**
     * Something outside the action cut it off (a reflex, death, another order). The task is paused with the reason
     * and picks up again later; BLOQUEADA is only for an action that failed by itself. Returns true when the queue
     * keeps the action (do not fail it). A cut off control is started again once the reflex is over.
     */
    boolean interrupted(Action action, String why, boolean death) {
        if (action == controlAction) {
            controlAction = null;
            controlInterruptions++;
            ClaudeCompanion.LOG.info("CONTROLE_INTERROMPIDO {} motivo={}", control, why);
            return false;
        }
        if (active == null || acao(active) != action) return false;
        Task t = active;
        if (action instanceof Actions.Smelt sm) marcarForno(t, sm);
        ServerPlayer p = bot.player();
        // At death the items are already on the ground: close with the last backpack seen alive.
        java.util.Map<String, Integer> bag = death && lastBackpack != null ? lastBackpack : p != null ? Inv.summary(p) : null;
        if (bag != null) {
            t.fecharContagem(bag);
            t.progresso(Task.describe(t.saldo(bag)));
            marcarContado(t, bag);
        }
        t.estado(Task.State.PAUSADA);
        t.motivo(why);
        if (death) {
            raizNaMorte = TaskQueueCore.raiz(t, tasks);
            if (raizNaMorte.daIA() && raizNaMorte.tipo().equals("attack")) {
                // A fight the AI picked dies with it: going back unarmed to what killed it is no plan. The owner's order stands.
                raizNaMorte.putArg("fim", 1);
                raizNaMorte.estado(Task.State.BLOQUEADA);
            }
            t.ferramentaTentada = false; // the tool was lost too
            t.ferro = 0;
            // Nothing is held: the iron it left smelting is collected when it is ready, also when it died next to that furnace.
            if (t.pai() == 0 || !t.opcional() || !t.tipo().equals("smelt")) soltarMaes(t, why);
        }
        active = null;
        ClaudeCompanion.LOG.info("TAREFA_INTERROMPIDA #{} motivo={} progresso={}", t.id(), why, t.progresso());
        persist();
        return true;
    }

    /**
     * Death in the middle of a requirement: its half done plan counted on items that are gone, so it ends here, and the
     * tasks above it check what they need again when it is back (they stayed open for ever).
     */
    private void soltarMaes(Task filho, String why) {
        if (Planejador.lote(filho) && acao(filho) instanceof Actions.Smelt sm && sm.temLote()) return; // its iron is safe in the furnace: Planejador.morreu holds it
        for (Task f = filho; f.pai() != 0; ) {
            Task mae = byId(f.pai());
            if (mae == null || mae.esperaPor() != f.id()) return;
            f.estado(Task.State.BLOQUEADA);
            f.segurar(false);
            f.motivo(why);
            mae.esperaPor = 0;
            mae.motivo(why);
            mae.ferramentaTentada = false;
            mae.ferro = 0;
            mae.fornalhaConferida = false;
            ClaudeCompanion.LOG.info("REQUISITO_PERDIDO tarefa={} requisito=#{} motivo={}: refaz o plano ao voltar", mae.id(), f.id(), why);
            if (Planejador.ehPlano(mae)) return; // it works out the rest by itself
            f = mae;
        }
    }

    /** LivingDeathEvent, before the drops: remember the backpack as it was. */
    void beforeDeath(ServerPlayer p) {
        insiste.antesDeMorrer(p);
        bot.licoes.antesDeMorrer(p);
        if (active != null && active.estado() == Task.State.FAZENDO) lastBackpack = Inv.summary(p);
    }

    /** The block a mine task asks for, when it is one block id (tags are not judged). */
    private static net.minecraft.world.level.block.state.BlockState blocoDe(Task t) {
        var a = t.argumentos();
        if (!t.tipo().equals("mine") || !a.has("block")) return null;
        String id = a.get("block").getAsString();
        if (id.startsWith("#")) return null;
        if (!id.contains(":")) id = "minecraft:" + id;
        var b = net.minecraft.core.registries.BuiltInRegistries.BLOCK.getOptional(net.minecraft.resources.Identifier.parse(id));
        return b.map(net.minecraft.world.level.block.Block::defaultBlockState).orElse(null);
    }

    /**
     * Checked right before a task starts or resumes: a mine task without the pickaxe its block needs gets a
     * requirement subtask first (the parent waits), or is blocked with the reason and one message to the owner.
     * True when next may start now.
     */
    private boolean requisitosOk(Task next, ServerPlayer p) {
        if (Planejador.ehPlano(next)) return plano.proximo(next, p);
        return obrigatoriosOk(next, p) && (next.esperaPor() != 0 || !picaretaDeFerro(next, p) && (next.ferro == 2 || !fazFerramenta(next, p)));
    }

    private static final String[] TIPOS = {"pickaxe", "axe", "shovel", "hoe"};

    /** The backpack without what open tasks collected or will use: only this may go into an optional tool of task "exceto". */
    private java.util.Map<String, Integer> livre(java.util.Map<String, Integer> bag, ServerPlayer p, long exceto) {
        java.util.Map<String, Integer> out = new java.util.HashMap<>(bag);
        for (Task t : tasks) if (open(t) && !parada(t)) dela(t, bag).forEach((k, v) -> out.merge(k, -v, Integer::sum));
        // Ingredients another open task is going to use, even when no open task collected them (the furnace's 8).
        var deOutra = Inv.protegido(p, exceto);
        out.entrySet().removeIf(e -> e.getValue() <= 0 || net.minecraft.core.registries.BuiltInRegistries.ITEM
                .getOptional(net.minecraft.resources.Identifier.parse(e.getKey())).map(it -> deOutra.test(new net.minecraft.world.item.ItemStack(it))).orElse(false));
        return out;
    }

    /**
     * before mining, is it faster in total to make a better tool (wood or stone; pickaxe, axe, shovel or hoe) and
     * then mine? If so, an optional subtask makes it and the task waits. True when that subtask was created.
     */
    private boolean fazFerramenta(Task next, ServerPlayer p) {
        if (next.ferramentaTentada) return false;
        ContaFerramenta c = conta(next, p);
        if (c == null || c.opcoes().isEmpty()) return false;
        int n = c.b().n();
        var e = Ferramenta.escolher(c.b(), c.opcoes(), c.m());
        if (e == null) {
            ClaudeCompanion.LOG.info("FERRAMENTA_DISPENSADA tarefa={} blocos={} bloco={}t: nenhuma compensa", next.id(), n, c.b().tAtual());
            return false;
        }
        next.ferramentaTentada = true;
        if (criarFilho(next, e.item(), e.passos(), true) != null) return false;
        ClaudeCompanion.LOG.info("FERRAMENTA_OPCIONAL tarefa={} blocos={} faz={} com={}t sem={}t", next.id(), n, e.item().replace("minecraft:", ""), e.com(), e.sem());
        return true;
    }

    /** What the tool math needs about a mine task: its blocks, wood and stone tools that fit, free material, the nearest target. */
    private record ContaFerramenta(Ferramenta.Bloco b, List<Ferramenta.Opcao> opcoes, Ferramenta.Material m, java.util.Map<String, Integer> livre,
                                   net.minecraft.world.level.block.state.BlockState st, BlockPos alvo) {}

    private static boolean submerso(ServerPlayer p, BlockPos alvo) {
        return p.level().getFluidState(alvo.above()).is(net.minecraft.tags.FluidTags.WATER);
    }

    /** Null when the task mines nothing that can be worked out now. */
    private ContaFerramenta conta(Task next, ServerPlayer p) {
        var a = next.argumentos();
        if (!next.tipo().equals("mine") || !a.has("block") || Inv.freeSlots(p) < 2) return null;
        java.util.Map<String, Integer> bag = Inv.summary(p);
        int n = (a.has("count") ? a.get("count").getAsInt() : 1) - feitoPelaMochila(next, bag);
        var filtro = Inv.blockFilter(a.get("block").getAsString());
        if (n <= 0 || filtro == null) return null;
        var lvl = p.level();
        int raio = a.has("radius") ? Math.max(4, Math.min(96, a.get("radius").getAsInt())) : 48;
        List<BlockPos> alvo = Actions.findBlocks(p, filtro, raio, 1, next.colocados());
        if (alvo.isEmpty()) return null;
        var st = lvl.getBlockState(alvo.get(0));
        float dureza = st.getDestroySpeed(lvl, alvo.get(0));
        if (dureza <= 0) return null;
        int slot = Inv.bestTool(p, st);
        var atual = slot < 0 ? net.minecraft.world.item.ItemStack.EMPTY : p.getInventory().getItem(slot);
        // Water over the block: it will dig there with its head under water.
        boolean submerso = submerso(p, alvo.get(0));
        int tAtual = Inv.breakTicks(p, st, dureza, submerso);
        // A block that needs a tool is never mined by hand: a worn out one is made again by the required pickaxe rule.
        int tMao = st.requiresCorrectToolForDrops() ? tAtual : Inv.breakTicks(p, net.minecraft.world.item.ItemStack.EMPTY, st, dureza, submerso);
        int usos = atual.isDamageableItem() ? Math.max(0, atual.getMaxDamage() - atual.getDamageValue() - 2) : Integer.MAX_VALUE;
        List<Ferramenta.Opcao> opcoes = new ArrayList<>();
        for (String tipo : TIPOS) for (String mat : new String[]{"wooden", "stone"}) {
            String id = "minecraft:" + mat + "_" + tipo;
            var item = net.minecraft.core.registries.BuiltInRegistries.ITEM.getOptional(net.minecraft.resources.Identifier.parse(id)).orElse(null);
            if (item == null) continue;
            var s = new net.minecraft.world.item.ItemStack(item);
            if (s.getDestroySpeed(st) <= 1 || st.requiresCorrectToolForDrops() && !s.isCorrectToolForDrops(st)) continue;
            if (BotCompat.recipeGrids(p, item, true).isEmpty()) continue; // the modpack removed the recipe
            int cabeca = tipo.equals("shovel") ? 1 : tipo.equals("hoe") ? 2 : 3;
            opcoes.add(new Ferramenta.Opcao(id, cabeca, mat.equals("stone"), Inv.breakTicks(p, s, st, dureza, submerso), Math.max(1, s.getMaxDamage() - 2)));
        }
        java.util.Map<String, Integer> livre = livre(bag, p, next.id());
        BlockPos tora = Actions.findBlocks(p, s -> s.is(net.minecraft.tags.BlockTags.LOGS), 24, 8, null).stream()
                .filter(c -> Arvores.cortar(lvl, c, next.colocados())).findFirst().orElse(null);
        var pedraSt = net.minecraft.world.level.block.Blocks.STONE.defaultBlockState();
        BlockPos pedra = !RequisitosJogo.temFerramenta(p, pedraSt) ? null
                : Actions.findBlocks(p, s -> s.is(net.minecraft.world.level.block.Blocks.STONE), 24, 1, null).stream().findFirst().orElse(null);
        boolean mesa = livre.getOrDefault("minecraft:crafting_table", 0) > 0
                || !Actions.findBlocks(p, s -> s.is(net.minecraft.world.level.block.Blocks.CRAFTING_TABLE), 5, 1, null).isEmpty();
        int reservadas = reservas.entrySet().stream().filter(e -> !parada(byId(e.getKey()))).mapToInt(java.util.Map.Entry::getValue).sum();
        var m = new Ferramenta.Material(Math.max(0, Requisitos.soTabuas(livre) - reservadas), Requisitos.soToras(livre), livre.getOrDefault("minecraft:stick", 0),
                livre.getOrDefault("minecraft:cobblestone", 0), mesa,
                tora == null ? -1 : Inv.breakTicks(p, lvl.getBlockState(tora), lvl.getBlockState(tora).getDestroySpeed(lvl, tora)),
                tora == null || filtro.test(lvl.getBlockState(tora)) ? 0 : Math.sqrt(tora.distSqr(p.blockPosition())),
                pedra == null ? -1 : Inv.breakTicks(p, pedraSt, 1.5f),
                pedra == null || filtro.test(pedraSt) ? 0 : Math.sqrt(pedra.distSqr(p.blockPosition())));
        // Material that is what the task mines: only what is left over in reach after the request (3 logs less).
        // Logs of a cabin are not wood: Mine does not cut them. 4 to spare is enough, no tool takes more than 3.
        int sobra = (int) Actions.findBlocks(p, filtro, raio, n + 64, next.colocados()).stream()
                .filter(c -> !lvl.getBlockState(c).is(net.minecraft.tags.BlockTags.LOGS) || Arvores.cortar(lvl, c, next.colocados())).limit(n + 4L).count() - n;
        m = m.comSobra(tora != null && filtro.test(lvl.getBlockState(tora)) ? sobra : Integer.MAX_VALUE, filtro.test(pedraSt) ? sobra : Integer.MAX_VALUE);
        // A block that needs a pickaxe: the others it carries are used up first, then it makes the required one again each time.
        Ferramenta.Refazer refazer = null;
        String precisa = RequisitosJogo.picaretaPara(st);
        if (precisa != null) {
            for (int i = 0; i < 36; i++) {
                var s = p.getInventory().getItem(i);
                if (i == slot || s.isEmpty() || !s.isCorrectToolForDrops(st) || usos == Integer.MAX_VALUE) continue;
                usos = s.isDamageableItem() ? usos + Math.max(0, s.getMaxDamage() - s.getDamageValue() - 2) : Integer.MAX_VALUE;
            }
            if (precisa.equals("minecraft:wooden_pickaxe") || precisa.equals("minecraft:stone_pickaxe")) {
                var s = new net.minecraft.world.item.ItemStack(net.minecraft.core.registries.BuiltInRegistries.ITEM.getValue(net.minecraft.resources.Identifier.parse(precisa)));
                refazer = new Ferramenta.Refazer(new Ferramenta.Opcao(precisa, 3, precisa.equals("minecraft:stone_pickaxe"), Inv.breakTicks(p, s, st, dureza, submerso),
                        Math.max(1, s.getMaxDamage() - 2)), m);
            }
        }
        return new ContaFerramenta(new Ferramenta.Bloco(n, tAtual, usos, tMao, refazer), opcoes, m, livre, st, alvo.get(0));
    }

    private static final String FERRO_BRUTO = "minecraft:raw_iron", BARRA = "minecraft:iron_ingot", PICARETA_FERRO = "minecraft:iron_pickaxe";

    /** Blocks around the bot that count as work next to the furnace while it smelts. */
    private static final int PERTO_DA_FORNALHA = 16;

    /** How the iron would be smelted: ingots there, raw iron to smelt, with what, and which steps make the pickaxe. */
    private record PlanoFerro(Ferramenta.Decisao d, int blocos, int fundir, int repor, String combustivel, boolean fazFornalha) {}

    /**
     * Iron pickaxe for this task, only with iron that is free in the backpack or that the task itself mined, and a free
     * furnace and fuel. Null when any of it is missing (it never goes looking for it nor takes another task's).
     */
    private PlanoFerro planoFerro(Task next, ServerPlayer p) {
        return planoFerro(next, p, 0);
    }

    /**
     * The drops of the running task on the ground, picked up now, would be enough iron for a pickaxe that pays off: the
     * sooner it is made, the more blocks it serves. Asked by Mine now and then; on a yes it picks everything up, and the
     * decision is made right after that, without waiting for the next time.
     */
    boolean ferroNoChaoVale(long taskId, int noChao, ServerPlayer p) {
        if (active == null || active.id() != taskId || active.ferro != 0) return false;
        PlanoFerro f = planoFerro(active, p, noChao);
        if (f == null || !f.d().vale()) return false;
        ferroDe = 0;
        return true;
    }

    /** noChao: raw iron of this task on the ground, counted as if already picked up. */
    private PlanoFerro planoFerro(Task next, ServerPlayer p, int noChao) {
        java.util.Map<String, Integer> bag = Inv.summary(p);
        if (noChao + bag.getOrDefault(FERRO_BRUTO, 0) + bag.getOrDefault(BARRA, 0) < Ferramenta.FERROS) return null;
        ContaFerramenta c = conta(next, p);
        if (c == null) return null;
        var picareta = new net.minecraft.world.item.ItemStack(net.minecraft.world.item.Items.IRON_PICKAXE);
        var st = c.st();
        if (picareta.getDestroySpeed(st) <= 1 || st.requiresCorrectToolForDrops() && !picareta.isCorrectToolForDrops(st)) return null;
        if (BotCompat.recipeGrids(p, picareta.getItem(), true).isEmpty()) return null; // the modpack removed the recipe
        int ticks = Inv.breakTicks(p, picareta, st, st.getDestroySpeed(p.level(), c.alvo()), submerso(p, c.alvo()));
        if (ticks >= c.b().tAtual()) return null;
        java.util.Map<String, Integer> livre = c.livre();
        int barras = Math.min(Ferramenta.FERROS, livre.getOrDefault(BARRA, 0)), fundir = Ferramenta.FERROS - barras;
        int soltos = livre.getOrDefault(FERRO_BRUTO, 0), brutos = soltos;
        if (!Inv.protegido(p, next.id()).test(new net.minecraft.world.item.ItemStack(net.minecraft.world.item.Items.RAW_IRON)))
            brutos += Math.max(0, Math.min(next.saldo(bag).getOrDefault(FERRO_BRUTO, 0), bag.getOrDefault(FERRO_BRUTO, 0) - soltos)) + noChao;
        int repor = alvos(next).contains(FERRO_BRUTO) ? Math.max(0, fundir - soltos) : 0;
        var m = c.m();
        String fogo = null;
        boolean faz = false;
        double longe = 0;
        if (fundir > 0) {
            if (!BARRA.equals(RequisitosJogo.produtoDoJogo(p.level(), FERRO_BRUTO))) return null;
            fogo = combustivelLivre(livre, fundir, RequisitosJogo.combustivelDoJogo(p.level()), m);
            if (fogo == null) return null;
            if (fogo.endsWith("_planks")) m = semMadeira(m, 2, 0);
            else if (fogo.endsWith("_log")) m = semMadeira(m, 0, 2);
            BlockPos posta = null;
            var bruto = new net.minecraft.world.item.ItemStack(net.minecraft.world.item.Items.RAW_IRON);
            for (BlockPos f : Actions.findBlocks(p, Actions.furnaces(), 24, 64, null)) {
                if (!Actions.Smelt.serve(p, f, bruto, 0) || plano.ocupadas(0).contains(f.asLong())) continue;
                posta = f;
                break;
            }
            if (posta != null) longe = Math.sqrt(posta.distSqr(c.alvo()));
            else {
                longe = GrupoMina.LONGE; // put down here, next to where it is mining
                faz = livre.getOrDefault("minecraft:furnace", 0) == 0;
                if (faz && livre.getOrDefault("minecraft:cobblestone", 0) < 8) return null;
            }
        }
        var d = Ferramenta.ferro(c.b(), new Ferramenta.Opcao(PICARETA_FERRO, Ferramenta.FERROS, false, ticks, picareta.getMaxDamage() - 2), m,
                new Ferramenta.Ferro(barras, brutos, repor, faz, longe, fundir == 0 ? 0 : Actions.findBlocks(p,
                        Inv.blockFilter(next.argumentos().get("block").getAsString()), PERTO_DA_FORNALHA, 64, next.colocados()).size()));
        if (d == null) return null;
        // "Without it" is the best way without it: also a wooden or stone tool, when that one was not tried yet.
        var outra = next.ferramentaTentada ? null : Ferramenta.escolher(c.b(), c.opcoes(), c.m());
        if (outra != null && outra.com() < d.sem()) d = new Ferramenta.Decisao(d.passos(), d.com(), outra.com(), d.espera(), d.comAtual(), d.paralelo());
        return new PlanoFerro(d, c.b().n(), fundir, repor, fogo, faz);
    }

    private static Ferramenta.Material semMadeira(Ferramenta.Material m, int tabuas, int toras) {
        return new Ferramenta.Material(m.tabuas() - tabuas, m.toras() - toras, m.gravetos(), m.pedregulho(), m.mesa(), m.tTora(), m.dTora(), m.tPedra(), m.dPedra(),
                m.sobraToras(), m.sobraPedras());
    }

    /** Free fuel for n items: coal first; planks or logs only when 2 of the same are free. Nothing else is burnt for this. */
    private static String combustivelLivre(java.util.Map<String, Integer> livre, int n, java.util.function.ToDoubleFunction<String> fuel, Ferramenta.Material m) {
        for (String id : new String[]{"minecraft:coal", "minecraft:charcoal"}) if (livre.getOrDefault(id, 0) * fuel.applyAsDouble(id) >= n) return id;
        for (var e : livre.entrySet()) {
            String id = e.getKey();
            boolean serve = id.endsWith("_planks") && m.tabuas() >= 2 || id.endsWith("_log") && m.toras() >= 2;
            if (serve && e.getValue() >= 2 && 2 * fuel.applyAsDouble(id) >= n) return id;
        }
        return null;
    }

    /** Works it out once and writes both times down. True when the pickaxe is worth it: from then on it is not reconsidered. */
    private boolean decidirFerro(Task t, ServerPlayer p) {
        PlanoFerro f = planoFerro(t, p);
        if (f == null) return false;
        var d = f.d();
        t.ferro = d.vale() ? 1 : 3;
        ClaudeCompanion.LOG.info("DECISAO_FERRAMENTA tarefa={} blocos={} ferramenta=iron_pickaxe com={}t sem={}t espera={}t enquanto_funde={} fundir={} repor={} escolha={}",
                t.id(), f.blocos(), d.com(), d.sem(), d.espera(), d.comAtual(), f.fundir(), f.repor(), d.vale() ? "fazer" : "seguir_sem");
        return d.vale();
    }

    /** Next step of the iron pickaxe: furnace, smelting (the task mines on meanwhile), crafting. True when a subtask was made and goes first. */
    private boolean picaretaDeFerro(Task next, ServerPlayer p) {
        if (!next.tipo().equals("mine") || next.ferro == 3) return false;
        if (tasks.stream().anyMatch(t -> t.pai() == next.id() && t.tipo().equals("smelt") && t.opcional() && open(t))) {
            next.ferro = 2;
            return false;
        }
        if (next.ferro == 0 && !decidirFerro(next, p)) return false;
        PlanoFerro f = planoFerro(next, p);
        if (f == null || f.fundir() > 0 && next.ferro == 2) {
            ClaudeCompanion.LOG.info("FERRAMENTA_FALHOU tarefa={} iron_pickaxe: falta material, segue sem ela", next.id());
            next.ferro = 3;
            return false;
        }
        if (f.fundir() == 0) {
            next.ferro = 3;
            return criarFilho(next, PICARETA_FERRO, f.d().passos(), true) == null;
        }
        if (f.fazFornalha()) {
            if (next.fornalhaPedida) {
                next.ferro = 3; // it was tried and there is still none
                return false;
            }
            next.fornalhaPedida = true;
            List<Requisitos.Passo> passos = new ArrayList<>(f.d().passos());
            passos.set(passos.size() - 1, new Requisitos.Passo("craft", "minecraft:furnace", 1));
            return criarFilho(next, "minecraft:furnace", passos, true) == null;
        }
        next.ferro = 2;
        JsonObject a = new JsonObject();
        a.addProperty("item", FERRO_BRUTO);
        a.addProperty("count", f.fundir());
        a.addProperty("fuel", f.combustivel());
        a.addProperty("opcional", 1);
        Action act = BotTools.actionForTask(bot, "smelt", a);
        if (act == null) return false;
        // Not a requirement the task waits for (unless there is too little to mine nearby): once the furnace is lit it steps aside and the task goes on.
        Task fundir = criarFilha(next, "smelt", a, act);
        if (!f.d().paralelo()) next.esperaPor = fundir.id();
        ClaudeCompanion.LOG.info("REQUISITO tarefa={} falta=iron_ingot cria=#{} passos=smelt {} raw_iron com {}", next.id(), fundir.id(), f.fundir(), f.combustivel());
        persist();
        return true;
    }

    /** Creates the subtask that does these steps and makes the task wait for it. Null when done, or the step that failed. */
    private String criarFilho(Task next, String need, List<Requisitos.Passo> plano, boolean opcional) {
        String nome = need.replace("minecraft:", "");
        Plans.Seq seq = new Plans.Seq("requisito", "made " + nome);
        StringBuilder passos = new StringBuilder(), prot = new StringBuilder();
        for (Requisitos.Passo ps : plano) {
            JsonObject a = new JsonObject();
            a.addProperty(ps.tipo().equals("mine") ? "block" : "item", ps.item());
            a.addProperty("count", ps.qtd());
            if (ps.tipo().equals("mine")) a.addProperty("radius", ps.item().equals("#minecraft:logs") ? Arvores.PERTO : 24);
            Action act = BotTools.actionForTask(bot, ps.tipo(), a);
            if (act == null) return ps.tipo() + " " + ps.item();
            // The next step needs the items, not the broken blocks: this mining checks the backpack by itself.
            if (act instanceof Actions.Mine m && bot.player() != null) m.conferindo(RequisitosJogo.dropsDe(bot.player(), a));
            seq.step(ps.tipo() + " " + ps.item().replace("minecraft:", ""), act, false);
            passos.append(passos.length() == 0 ? "" : " -> ").append(ps.tipo()).append(' ').append(ps.qtd()).append(' ').append(ps.item().replace("minecraft:", ""));
            // What the plan mines is kept too (cobblestone for the stone pickaxe), not put down on the way.
            if (ps.tipo().equals("mine") && ps.item().equals("minecraft:stone")) prot.append(prot.length() == 0 ? "" : ",").append("minecraft:cobblestone");
        }
        JsonObject ca = new JsonObject();
        ca.addProperty("item", need);
        if (prot.length() > 0) ca.addProperty("protege", prot.toString());
        if (opcional) ca.addProperty("opcional", 1);
        Task child = criarFilha(next, "requisito", ca, seq);
        next.esperaPor = child.id();
        ClaudeCompanion.LOG.info("REQUISITO tarefa={} falta={} cria=#{} profundidade={} passos={}", next.id(), nome, child.id(), plano.size(), passos);
        persist();
        return null;
    }

    private boolean obrigatoriosOk(Task next, ServerPlayer p) {
        if (next.tipo().equals("smelt")) return fundirOk(next, p);
        if (next.tipo().equals("craft")) return fabricarOk(next, p);
        var st = blocoDe(next);
        if (st == null) return true;
        if (!next.argumentos().has("drop")) {
            // What this block really drops (loot table, mods included), so the backpack check counts the right item.
            String drop = RequisitosJogo.dropDe(p, st);
            // Not for crops: the plain state drops only seeds, the largest gain rule counts those.
            if (drop != null && !(st.getBlock() instanceof net.minecraft.world.level.block.CropBlock) && RequisitosJogo.temFerramenta(p, st)) next.putArg("drop", drop);
        }
        String need = RequisitosJogo.picaretaPara(st);
        if (need == null) return true;
        if (RequisitosJogo.temFerramenta(p, st)) return !levarCabos(next, p, st, need);
        boolean madeira = Arvores.madeira(p, Arvores.PERTO);
        boolean pedra = !Actions.findBlocks(p, s -> s.is(net.minecraft.world.level.block.Blocks.STONE), 24, 1, null).isEmpty();
        boolean mesa = !Actions.findBlocks(p, s -> s.is(net.minecraft.world.level.block.Blocks.CRAFTING_TABLE), 5, 1, null).isEmpty();
        Requisitos.Plano plano = Requisitos.planoPicareta(need, RequisitosJogo.mochilaUtil(p), madeira, pedra, mesa);
        String nome = need.replace("minecraft:", "");
        // The short way near here failed already: the same again is no other way, the plan that goes as far as it takes is.
        boolean falhou1 = tasks.stream().anyMatch(f -> f.pai() == next.id() && f.tipo().equals("requisito") && !f.opcional() && TaskQueueCore.filhoFalhou(f) && !f.motivo().startsWith("I died"));
        if (falhou1 && insiste.consegue(next, need, 1, "para minerar " + next.argumentos().get("block").getAsString().replace("minecraft:", "") + " (tarefa #" + next.id() + ")", p)) return false;
        if (!plano.ok()) {
            if (insiste.consegue(next, need, 1, "para minerar " + next.argumentos().get("block").getAsString().replace("minecraft:", "") + " (tarefa #" + next.id() + ")", p)) return false; // farther away, or in more steps
            next.estado(Task.State.BLOQUEADA);
            next.motivo("missing " + nome + ": " + plano.impossivel());
            ClaudeCompanion.LOG.info("TAREFA_BLOQUEADA #{} {} motivo={}", next.id(), next.tipo(), next.motivo());
            ClaudeCompanion.LOG.info("REQUISITO tarefa={} falta={} cria=nenhuma profundidade={} motivo={}", next.id(), nome, plano.passos().size(), plano.impossivel());
            persist();
            return false;
        }
        String falhou = criarFilho(next, need, plano.passos(), false);
        if (falhou != null && !insiste.consegue(next, need, 1, "para a tarefa #" + next.id(), p)) {
            next.estado(Task.State.BLOQUEADA);
            next.motivo("missing " + nome + ": could not plan the step " + falhou);
            ClaudeCompanion.LOG.info("TAREFA_BLOQUEADA #{} {} motivo={}", next.id(), next.tipo(), next.motivo());
            persist();
        }
        return false;
    }

    /**
     * Before going down: the wood for the handles of the pickaxes this mine is going to wear out, and for a table there.
     * Once for each task, and only with a tree in sight: nobody goes looking for wood just in case. True when it went for it.
     */
    private boolean levarCabos(Task next, ServerPlayer p, net.minecraft.world.level.block.state.BlockState st, String need) {
        var a = next.argumentos();
        if (next.pai() != 0 || a.has("cabos") || !a.has("count") || !need.equals("minecraft:wooden_pickaxe") && !need.equals("minecraft:stone_pickaxe")) return false;
        next.putArg("cabos", 1);
        int n = a.get("count").getAsInt() - next.feitoTotal();
        // An ore takes about one more block to get to; stone is the way itself.
        int k = PlanoItens.picaretasAMais(need.equals("minecraft:wooden_pickaxe") ? n : 2 * n, RequisitosJogo.usos(p, st));
        if (k <= 0) return false;
        java.util.Map<String, Integer> bag = livreDaFamilia(next, p, true);
        int gravetos = Math.max(0, 2 * k - bag.getOrDefault("minecraft:stick", 0)), tabuas = 2 * ((gravetos + 3) / 4) + (bag.getOrDefault("minecraft:crafting_table", 0) > 0 ? 0 : 4);
        int toras = (Math.max(0, tabuas - Requisitos.soTabuas(bag)) + 3) / 4 - Requisitos.soToras(bag);
        if (toras <= 0 || !Arvores.madeira(p, 48) || !insiste.consegue(next, PlanoItens.TORA, toras, "cabos para " + k + (k == 1 ? " picareta" : " picaretas") + " da tarefa #" + next.id(), p)) return false;
        Task passo = byId(next.esperaPor());
        if (passo != null && passo.pai() == next.id()) passo.putArg("opcional", 1); // only a precaution: the mine goes on without it
        return true;
    }

    /** A craft task counts only planks nobody else reserved; when short, it fetches logs first. */
    private boolean fabricarOk(Task next, ServerPlayer p) {
        if (next.esperaPor() != 0 || next.fornalhaConferida) return true;
        var a = next.argumentos();
        int need = Requisitos.tabuasParaFabricar(a.has("item") ? a.get("item").getAsString() : "", a.has("count") ? a.get("count").getAsInt() : 1);
        if (need <= 0) return true;
        next.fornalhaConferida = true;
        int livres = tabuasLivres(p, next.id());
        if (livres >= need) return true;
        int toras = (int) Math.ceil((need - livres) / 4.0);
        boolean madeira = Arvores.madeira(p, Arvores.PERTO);
        if (!madeira) {
            if (insiste.fazPorPlano(next, p)) return false;
            next.estado(Task.State.BLOQUEADA);
            next.motivo("missing " + (need - livres) + " planks (others are reserved) and no wood nearby");
            ClaudeCompanion.LOG.info("TAREFA_BLOQUEADA #{} {} motivo={}", next.id(), next.tipo(), next.motivo());
            ClaudeCompanion.LOG.info("REQUISITO tarefa={} falta=planks {} cria=nenhuma motivo=sem madeira", next.id(), need - livres);
            persist();
            return false;
        }
        JsonObject ca = new JsonObject();
        ca.addProperty("block", "#minecraft:logs");
        ca.addProperty("count", toras);
        ca.addProperty("radius", Arvores.PERTO);
        Action act = BotTools.actionForTask(bot, "mine", ca);
        if (act == null) return true;
        Task child = criarFilha(next, "requisito", ca, act);
        next.esperaPor = child.id();
        ClaudeCompanion.LOG.info("REQUISITO tarefa={} falta=planks {} (livres {} de {}) cria=#{} profundidade=1 passos=mine {} logs", next.id(), need - livres,
                livres, need, child.id(), toras);
        persist();
        return false;
    }

    /** Fuel for n items, fetched before anything goes in: coal that is near and it can mine, else logs. Once for each try. False when none is near. */
    private boolean buscarFogo(Task next, ServerPlayer p, int n) {
        next.putArg("fogo", 1);
        boolean picareta = RequisitosJogo.temFerramenta(p, net.minecraft.world.level.block.Blocks.COAL_ORE.defaultBlockState());
        BlockPos carvao = !picareta ? null : Actions.findBlocks(p, s -> s.is(net.minecraft.world.level.block.Blocks.COAL_ORE) || s.is(net.minecraft.world.level.block.Blocks.DEEPSLATE_COAL_ORE), 32, 1, null)
                .stream().findFirst().orElse(null);
        boolean tora = carvao == null && Arvores.madeira(p, Arvores.PERTO);
        if (carvao == null && !tora) return false;
        JsonObject a = new JsonObject();
        a.addProperty("block", carvao != null ? Inv.id(p.level().getBlockState(carvao).getBlock()) : "#minecraft:logs");
        a.addProperty("count", carvao != null ? (n + 7) / 8 : (int) Math.ceil(n / 6.0)); // 4 planks to a log, 1.5 items each
        a.addProperty("radius", 48);
        a.addProperty("opcional", 1);
        Action act = BotTools.actionForTask(bot, "mine", a);
        if (act == null) return false;
        Task f = criarFilha(next, "mine", a, act);
        next.esperaPor = f.id();
        ClaudeCompanion.LOG.info("REQUISITO tarefa={} falta=combustivel para {} cria=#{} passos=mine {} {}", next.id(), n, f.id(), a.get("count").getAsInt(), a.get("block").getAsString());
        persist();
        return true;
    }

    /** Before ore goes into a furnace: the output slot and the fuel for the whole batch (cases 5 and 6). */
    private boolean fundirOk(Task next, ServerPlayer p) {
        if (next.fornalhaConferida || next.esperaPor() != 0) return true;
        if (Planejador.lote(next)) return next.fornalhaConferida = true; // the plan saw to the fuel and the furnace
        // Its batch is in the furnace already, the fuel too (burning, so no slot shows it): nothing to check, only to collect.
        if (acao(next) instanceof Actions.Smelt sm && sm.temLote()) return next.fornalhaConferida = true;
        var a = next.argumentos();
        String in = a.has("item") ? a.get("item").getAsString() : "";
        if (!in.contains(":")) in = "minecraft:" + in;
        int n = Math.max(1, (a.has("count") ? a.get("count").getAsInt() : Inv.count(p, Inv.itemFilter(in))) - next.feito);
        var fuelFn = RequisitosJogo.combustivelDoJogo(p.level());
        double noForno = 0;
        int regra = regraForno(next.id());
        boolean achou = false;
        var bruto = net.minecraft.core.registries.BuiltInRegistries.ITEM.getOptional(net.minecraft.resources.Identifier.parse(in)).map(net.minecraft.world.item.ItemStack::new)
                .orElse(net.minecraft.world.item.ItemStack.EMPTY);
        // The one it is going to use: with somebody else's things in it, or not for it to use, a furnace does not count.
        for (BlockPos f : Actions.findBlocks(p, Actions.furnaces(), 24, 64, null)) {
            if (!(p.level().getBlockEntity(f) instanceof net.minecraft.world.level.block.entity.AbstractFurnaceBlockEntity fe) || !Actions.Smelt.serve(p, f, bruto, regra)) continue;
            achou = true;
            var out = fe.getItem(2);
            if (!out.isEmpty() && out.getCount() + n > out.getMaxStackSize())
                ClaudeCompanion.LOG.info("SAIDA_CHEIA tarefa={} saida={} cabem={}: recolho a saida antes", next.id(), out.getCount(), out.getMaxStackSize() - out.getCount());
            var fuel = fe.getItem(1);
            if (!fuel.isEmpty()) noForno += fuel.getCount() * fuelFn.applyAsDouble(Inv.id(fuel.getItem()));
            break;
        }
        java.util.Map<String, Integer> bag = new java.util.HashMap<>(Inv.summary(p));
        bag.remove(in);
        int precisa = (int) Math.max(0, Math.ceil(n - noForno));
        // A furnace takes one kind at a time: 1 plank and 3 sticks are not fuel for 3 items. The whole batch, before it goes in.
        double melhorTipo = bag.entrySet().stream().mapToDouble(e -> e.getValue() * fuelFn.applyAsDouble(e.getKey())).max().orElse(0);
        double deToras = bag.entrySet().stream().filter(e -> e.getKey().endsWith("_log") || e.getKey().endsWith("_stem"))
                .mapToDouble(e -> 4 * e.getValue() * fuelFn.applyAsDouble(Requisitos.tabuasDe(e.getKey()))).max().orElse(0);
        if (precisa > Math.max(melhorTipo, deToras) && (!a.has("fogo") && buscarFogo(next, p, precisa)
                || insiste.consegue(next, PlanoItens.TORA, (int) Math.ceil(precisa / 6.0), "lenha para fundir " + precisa + " (tarefa #" + next.id() + ")", p))) return false;
        if (!achou && Inv.count(p, Inv.itemFilter(in)) > 0 && bag.getOrDefault("minecraft:furnace", 0) == 0
                && insiste.consegue(next, "minecraft:furnace", 1, "para fundir (tarefa #" + next.id() + ")", p)) return false;
        if (precisa > melhorTipo) bag.entrySet().removeIf(e -> !e.getKey().endsWith("_log") && !e.getKey().endsWith("_stem") && e.getValue() * fuelFn.applyAsDouble(e.getKey()) < melhorTipo);
        Requisitos.Combustivel c = Requisitos.combustivelPara(precisa, bag, fuelFn);
        next.fornalhaConferida = true;
        if (c.falta() > 0) {
            int cobre = (int) Math.floor(c.cobre() + noForno);
            ClaudeCompanion.LOG.info("REQUISITO tarefa={} falta=combustivel para {} cria=nenhuma cobre={}", next.id(), (int) Math.ceil(c.falta()), cobre);
            if (cobre <= 0) {
                next.estado(Task.State.BLOQUEADA);
                next.motivo("no fuel for any of the " + n + " items");
                ClaudeCompanion.LOG.info("TAREFA_BLOQUEADA #{} {} motivo={}", next.id(), next.tipo(), next.motivo());
                persist();
                return false;
            }
            // Smelt only what the fuel covers: never leave ore in a furnace without fuel and call it done. The rest comes after.
            next.putArg("quer", n + next.feito);
            next.putArg("count", cobre + next.feito);
            next.motivo("fuel only for " + cobre + " of " + n + ", smelting those");
            next.acao = BotTools.actionForTask(bot, "smelt", next.argumentos(), next.feito);
            if (acao(next) != null) acao(next).taskId = next.id();
        }
        if (c.tabuasDeToras() > 0) {
            String log = bag.keySet().stream().filter(k -> (k.endsWith("_log") || k.endsWith("_stem")) && fuelFn.applyAsDouble(Requisitos.tabuasDe(k)) > 0)
                    .findFirst().orElse("minecraft:oak_log");
            String planks = Requisitos.tabuasDe(log);
            JsonObject ca = new JsonObject();
            ca.addProperty("item", planks);
            ca.addProperty("count", c.tabuasDeToras());
            Action act = BotTools.actionForTask(bot, "craft", ca);
            if (act != null) {
                Task child = criarFilha(next, "requisito", ca, act);
                next.esperaPor = child.id();
                ClaudeCompanion.LOG.info("REQUISITO tarefa={} falta=combustivel cria=#{} profundidade=1 passos=craft {} {} (tora queimada = 1,5; 4 tabuas = 6)",
                        next.id(), child.id(), c.tabuasDeToras(), planks.replace("minecraft:", ""));
                persist();
                return false;
            }
        }
        persist();
        return true;
    }

    /**
     * while a loaded furnace cooks, another queued task runs. With nothing else to do the body is free
     * too: Idle waits near the furnace. Either way the smelt comes back to collect when the batch is ready, not before.
     */
    private void fornoEnquantoTrabalha() {
        ServerPlayer p = bot.player();
        if (p == null) return;
        // a furnace in an unloaded chunk does not cook; note it (also during a pause), never trust the clock.
        for (Task t : tasks) {
            // Its batch is in a furnace of another dimension: it waits there until the bot is back, it is not gone.
            if (!t.esperaForno && t.estado() == Task.State.PAUSADA && acao(t) instanceof Actions.Smelt fora && fora.temLote() && !fora.naDimensao(p)) t.esperaForno = true;
            if (!t.esperaForno || !(acao(t) instanceof Actions.Smelt sm) || sm.fornalha() == null) continue;
            var onde = sm.dimensao() == null ? p.level() : bot.server.getLevel(sm.dimensao());
            boolean anda = onde != null && onde.shouldTickBlocksAt(net.minecraft.world.level.ChunkPos.containing(sm.fornalha()).pack());
            if (!anda && t.paradoDesde < 0) t.paradoDesde = bot.tickCount;
            if (anda && t.paradoDesde >= 0) {
                ClaudeCompanion.LOG.info("FORNALHA_PARADA tarefa={} chunk descarregado de t{} a t{} ({} s sem cozinhar)", t.id(), t.paradoDesde, bot.tickCount,
                        (bot.tickCount - t.paradoDesde) / 20);
                t.paradoDesde = -1;
            }
        }
        guardarLotes(p);
        if (paused || control != Control.NONE) return;
        for (Task t : tasks) {
            if (!t.esperaForno || Planejador.guardado(t) || !(acao(t) instanceof Actions.Smelt sm)) continue;
            if (t.paradoDesde >= 0 || !sm.naDimensao(p)) continue; // in another dimension: collected when it comes back
            if (sm.prontoParaColetar(p)) {
                t.fornoPronto();
                if (t.pai() != 0 && t.opcional() || Planejador.lote(t)) trocaPendente = true; // the iron for the task's own pickaxe: collect it now, not when the task ends
                ClaudeCompanion.LOG.info("FORNO_PRONTO tarefa={} volta para recolher", t.id());
            }
        }
        if (active != null && acao(active) instanceof Actions.Smelt sm && sm.esperandoForno(p)) {
            Task smelt = active;
            // Its furnace is lit: the plan may choose what to do meanwhile.
            Task mae = smelt.pai() == 0 ? null : byId(smelt.pai());
            if (Planejador.ehPlano(mae) && mae.esperaPor() == smelt.id()) mae.esperaPor = 0;
            boolean outra = tasks.stream().anyMatch(o -> o != smelt && acao(o) != null && !o.esperaForno && o.esperaPor() == 0
                    && (o.estado() == Task.State.PENDENTE || o.estado() == Task.State.PAUSADA));
            pauseActive();
            marcarForno(smelt, sm);
            smelt.esperarForno(outra ? "working nearby meanwhile" : "waiting for it");
            if (outra) ClaudeCompanion.LOG.info("TRABALHO_PARALELO tarefa={} fornalha={} cozinhando, faco outra tarefa perto", smelt.id(), Actions.fmt(sm.fornalha()));
            else {
                ClaudeCompanion.LOG.info("ESPERA_PROCESSO tarefa={} fornalha={} cozinhando, espero perto dela", smelt.id(), Actions.fmt(sm.fornalha()));
                if (plano.raiz(smelt) == null) plano.soEsperando(smelt);
            }
            startNext();
        }
    }

    /**
     * A loaded furnace near where it died not long ago (three deaths in a row on the way back to one). What is in it does
     * not vanish: the batch is kept there, its task open, and no longer counts as on its way, so the plan gets the rest
     * elsewhere; when it may go back (Viver.barrado) it counts and is collected again. guardado: 1 still cooking, 2 was ready.
     */
    private void guardarLotes(ServerPlayer p) {
        List<String> onde = new ArrayList<>();
        String porque = null;
        boolean mudou = false;
        for (Task t : tasks) {
            if (t == active || !open(t) || !(acao(t) instanceof Actions.Smelt sm) || !sm.temLote() || !sm.naDimensao(p)) continue;
            String nao = bot.viver.barrado(p, sm.fornalha());
            if (nao != null && !Planejador.guardado(t)) {
                marcarForno(t, sm);
                t.putArg("guardado", t.esperaForno ? 1 : 2);
                t.esperaForno = true;
                Task mae = byId(t.pai());
                if (mae != null && mae.esperaPor() == t.id()) mae.esperaPor = 0;
                if (!t.argumentos().has("avisou_guardado")) { // once for each, not every time it steps away from it
                    t.putArg("avisou_guardado", 1);
                    onde.add(Actions.fmt(sm.fornalha()));
                    porque = nao;
                }
                mudou = true;
                ClaudeCompanion.LOG.info("LOTE_GUARDADO tarefa={} fornalha={} motivo={}", t.id(), Actions.fmt(sm.fornalha()), nao);
            } else if (nao == null && Planejador.guardado(t)) {
                boolean pronto = t.argumentos().get("guardado").getAsInt() == 2;
                t.putArg("guardado", 0);
                if (pronto) t.fornoPronto();
                mudou = true;
                ClaudeCompanion.LOG.info("LOTE_LIBERADO tarefa={} fornalha={} pronto={}", t.id(), Actions.fmt(sm.fornalha()), pronto);
            }
        }
        if (mudou) persist();
        if (!onde.isEmpty()) bot.say(bot.rec.ownerName + ", deixei coisas na fornalha em " + String.join(" e em ", onde) + ": morri ali perto e " + porque + ". Lá dentro não some; volto quando der e sigo por outro lado.");
    }

    /** This task is a step some plan made, not something somebody asked for as it is. */
    boolean passoDePlano(long id) {
        Task t = id == 0 ? null : byId(id);
        return t != null && plano.raiz(t) != null;
    }

    /** Which furnace holds its batch, kept in the save: never a second one of the same, also with more of it in the bag. */
    private void marcarForno(Task t, Actions.Smelt sm) {
        if (!sm.temLote() || t.argumentos().has("forno") || sm.fornalha() == null || sm.dimensao() == null) return;
        t.putArg("forno", sm.fornalha().getX() + " " + sm.fornalha().getY() + " " + sm.fornalha().getZ() + " " + sm.dimensao().identifier());
        persist();
    }

    private boolean esperaAqui(Task t, ServerPlayer p) {
        return t.esperaForno && !Planejador.guardado(t) && !t.segurar() && t.estado() == Task.State.PAUSADA && acao(t) instanceof Actions.Smelt sm && sm.fornalha() != null && sm.naDimensao(p);
    }

    /** The smelt whose furnace is cooking while the body is free, the one that ends first; null when none. */
    Actions.Smelt esperandoProcesso() {
        ServerPlayer p = bot.player();
        if (p == null || active != null) return null;
        Actions.Smelt melhor = null;
        long menor = Long.MAX_VALUE;
        for (Task t : tasks) {
            if (!esperaAqui(t, p)) continue;
            Actions.Smelt sm = (Actions.Smelt) acao(t);
            // Far away with the chunk unloaded: still the place to go back to, without loading it from here.
            var f = t.paradoDesde >= 0 ? null : sm.processo(p);
            long falta = f == null ? Long.MAX_VALUE - 1 : com.kxinha.claudecompanion.idle.EsperaProcesso.faltamTicks(f);
            if (falta < menor) {
                menor = falta;
                melhor = sm;
            }
        }
        return melhor;
    }

    /** Ticks since every furnace it waits for stopped because its chunk is not loaded, 0 while one still cooks. */
    int esperaParadaHa() {
        ServerPlayer p = bot.player();
        int menor = Integer.MAX_VALUE;
        if (p != null) for (Task t : tasks) if (esperaAqui(t, p)) menor = Math.min(menor, t.paradoDesde < 0 ? 0 : bot.tickCount - t.paradoDesde);
        return menor == Integer.MAX_VALUE ? 0 : menor;
    }

    /** It died waiting by the furnace: the batch goes on, and it comes back for it. */
    void morreuEsperando() {
        for (Task t : tasks) {
            if (!t.esperaForno) continue;
            raizNaMorte = TaskQueueCore.raiz(t, tasks);
            ClaudeCompanion.LOG.info("TAREFA_INTERROMPIDA #{} motivo=I died progresso={}", t.id(), t.progresso());
        }
        persist();
    }

    /** The task it was at when it died, null when none. */
    private Task raizNaMorte;

    /** Death stops nothing by itself: a short order of the owner goes on after it, and so do the tasks. */
    void died(ServerPlayer p, String causa, boolean queima) {
        controlAction = null;
        arrivedTick = -1;
        plano.morreu("I died");
        Task r = raizNaMorte;
        raizNaMorte = null;
        if (r != null && r.argumentos().has("interno")) {
            // On its way to fetch what it dropped the last time: about the task it was at then, and no third trip.
            r.estado(Task.State.BLOQUEADA);
            long quando = r.argumentos().has("quando") ? r.argumentos().get("quando").getAsLong() : 0;
            r = r.argumentos().has("por") ? byId(r.argumentos().get("por").getAsLong()) : null;
            insiste.semBusca(quando);
        }
        insiste.morreu(p, r != null && open(r) ? r : null, causa, queima);
        persist();
    }

    private int controlInterruptions;
    private java.util.Map<String, Integer> lastBackpack;
    private int lastFingerprint;

    public int controlInterruptions() { return controlInterruptions; }


    /** A control cut off by a reflex comes back when the body is free again. */
    private void reissueControl() {
        if (control != Control.COME && control != Control.FOLLOW) return;
        if (controlAction != null || arrivedTick >= 0 || bot.action != null || bot.reflexBusy()) return;
        ServerPlayer p = bot.player();
        ServerPlayer o = p == null ? null : bot.server.getPlayerList().getPlayer(alvoDoControle());
        if (p == null) return;
        if (control == Control.COME && o != null && o.level() == p.level() && p.distanceTo(o) <= 3.0) {
            arrivedTick = bot.tickCount;
            ClaudeCompanion.LOG.info("CONTROLE_RETOMADO COME ja_perto");
            return;
        }
        controlAction = control == Control.COME ? new Actions.GoTo(null, alvoDoControle(), 2.5) : new Actions.Follow(alvoDoControle(), Config.botFollowDistance);
        bot.start(controlAction);
        ClaudeCompanion.LOG.info("CONTROLE_RETOMADO {}", control);
    }

    private void pauseActive() {
        if (active == null || active.estado() != Task.State.FAZENDO) return;
        if (bot.action == acao(active)) {
            ServerPlayer p = bot.player();
            if (p != null) {
                acao(active).cleanup(bot, p);
                bot.nav.stop(p);
            }
            bot.action = null;
        }
        if (acao(active) instanceof Actions.Smelt sm) marcarForno(active, sm);
        closeCount(active);
        active.estado(Task.State.PAUSADA);
        ClaudeCompanion.LOG.info("TAREFA_PAUSADA #{} progresso={}", active.id(), active.progresso());
        active = null;
    }

    private void detachControl() {
        if (controlAction != null) {
            Action c = controlAction;
            controlAction = null;
            if (bot.action == c) bot.stopCurrent(bot.player(), "new owner control");
        }
        arrivedTick = -1;
        control = Control.NONE;
    }

    private void detachCurrent() {
        if (active != null && bot.action == acao(active)) bot.stopCurrent(bot.player(), "task list cleared");
        detachControl();
    }

    private void startNext() {
        ServerPlayer p = bot.player();
        if (paused || control != Control.NONE || p == null || !insiste.pode(p)) return;
        // A reflex, or another action (loot, a direct tool) owns the body: wait for it, unless it is our own task.
        if (bot.reflexBusy() || bot.action != null && (active == null || bot.action != acao(active))) {
            trocaPendente = active != null;
            return;
        }
        trocaPendente = false;
        for (Task t : tasks) {
            if (acao(t) != null || t.segurar() || t.esperaPor() != 0 || t.estado() != Task.State.PENDENTE && t.estado() != Task.State.PAUSADA) continue;
            if (t.tipo().equals("mine")) {
                t.feito = t.contado = feitoPelaMochila(t, Inv.summary(p));
                t.unidadesPorItem = 1;
            }
            t.acao = BotTools.actionForTask(bot, t.tipo(), t.argumentos(), t.feito);
            if (acao(t) == null) {
                t.estado(Task.State.BLOQUEADA);
                t.motivo("could not rebuild the action after reopening");
                ClaudeCompanion.LOG.info("TAREFA_BLOQUEADA #{} {} motivo={}", t.id(), t.tipo(), t.motivo());
            } else {
                acao(t).taskId = t.id();
                if (acao(t) instanceof Actions.Smelt sm && sm.temLote() && !sm.naDimensao(p)) t.esperaForno = true;
                // A batch of a plan still cooking after the world was reopened: no need to walk to it now, and the plan goes on.
                if (Planejador.lote(t) && acao(t) instanceof Actions.Smelt sm && sm.temLote() && (!p.level().isLoaded(sm.fornalha()) || !sm.prontoParaColetar(p))) {
                    t.esperaForno = true;
                    Task mae = byId(t.pai());
                    if (mae != null && mae.esperaPor() == t.id()) mae.esperaPor = 0;
                }
                ClaudeCompanion.LOG.info("TAREFA_RECONSTRUIDA #{} {} feito={}", t.id(), t.tipo(), t.feito);
            }
        }
        guardarLotes(p); // before it chooses: right after a death the ready one would be next
        destravarPlanos();
        Task next = pickNext(tasks);
        if (next == null && destravar()) next = pickNext(tasks);
        for (int guard = 0; next != null && guard < 8 && !requisitosOk(next, p); guard++) {
            destravarPlanos();
            next = pickNext(tasks);
        }
        if (next == null) return;
        if (active != null && active.estado() == Task.State.FAZENDO) {
            if (!preempts(next, active)) return;
            // A smelt is not cut off before its batch is in the furnace (it yields by itself once loaded, case 8).
            if (acao(active) instanceof Actions.Smelt sm && !sm.carregou()) return;
            Task cut = active;
            boolean forno = acao(cut) instanceof Actions.Smelt sm2 && sm2.esperandoForno(p);
            pauseActive();
            if (forno) {
                // The furnace keeps cooking: same rule as yielding by itself (case 8), it comes back to collect.
                marcarForno(cut, (Actions.Smelt) acao(cut));
                cut.esperarForno("working nearby meanwhile");
                ClaudeCompanion.LOG.info("TRABALHO_PARALELO tarefa={} fornalha={} cozinhando, faco outra tarefa perto", cut.id(),
                        Actions.fmt(((Actions.Smelt) acao(cut)).fornalha()));
            }
        }
        boolean resumed = next.estado() == Task.State.PAUSADA;
        reconferir(next, Inv.summary(p));
        active = next;
        next.estado(Task.State.FAZENDO);
        next.abrirContagem(Inv.summary(p));
        next.naMochila = -1;
        next.postos = 0;
        recontarRodando(next, Inv.summary(p));
        acao(next).taskId = next.id();
        if (resumed) acao(next).resumed();
        bot.cuidado.comecou(TaskQueueCore.raiz(next, tasks), p);
        bot.start(acao(next));
        ClaudeCompanion.LOG.info("TAREFA_FAZENDO #{} {} retomada={}", next.id(), next.tipo(), resumed);
    }

    private <T> T onServer(Supplier<T> s) {
        if (bot.server.isSameThread()) return s.get();
        return bot.server.submit(s).orTimeout(5, java.util.concurrent.TimeUnit.SECONDS).join();
    }
}
