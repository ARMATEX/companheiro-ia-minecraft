package com.kxinha.claudecompanion.bot;

import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/** Pure rules of the organizer: short phrases, which task runs next, preemption, progress by backpack. */
public final class TaskQueueCore {
    private TaskQueueCore() {}

    /** Digging junk: not counted as what a mining task collects unless it is the only thing that came in. */
    public static final Set<String> ENTULHO = Set.of("minecraft:dirt", "minecraft:cobblestone", "minecraft:cobbled_deepslate",
            "minecraft:netherrack", "minecraft:andesite", "minecraft:diorite", "minecraft:granite", "minecraft:tuff", "minecraft:blackstone",
            "minecraft:coarse_dirt", "minecraft:stone", "minecraft:deepslate", "minecraft:basalt");

    /** Return null unless the entire addressed phrase is a built-in control. Pure, see teste/unit. */
    public static String exactControl(String text) {
        if (text == null) return null;
        String s = text.strip().toLowerCase(Locale.ROOT);
        while (s.endsWith("!") || s.endsWith(".")) s = s.substring(0, s.length() - 1).stripTrailing();
        return switch (s) {
            case "pare", "me segue", "espera", "continue", "continue mesmo assim", "troca" -> s;
            case "vem cá", "vem ca" -> "vem cá";
            default -> null;
        };
    }
    /** How long the owner has to repeat an order after a warning, for that to mean "go on anyway". */
    public static final long REPETE_MS = 60_000;

    /** The owner says the very order a warning was about again, within a minute of it. Pure. */
    public static boolean repetiu(String ordem, String fala, long avisoMs, long agoraMs) {
        return ordem != null && fala != null && agoraMs >= avisoMs && agoraMs - avisoMs <= REPETE_MS && !simples(ordem).isEmpty() && simples(ordem).equals(simples(fala));
    }

    private static String simples(String s) {
        return s.toLowerCase(Locale.ROOT).replaceAll("[^\\p{L}\\d]+", " ").strip();
    }

    /**
     * Which task runs next: work of the owner already started comes before anything a helper asked for (a pause for a reflex
     * is no opening for it); then lower priority number, on a tie the helper's last, then the newest order. A subtask has the
     * order of the task it is for: of the same order, the one made last goes first.
     * Pure, see teste/unit.
     */
    public static Task pickNext(List<Task> list) {
        return list.stream()
                .filter(t -> t.acao != null && esperandoVez(t))
                .filter(t -> !deAjudante(t) || list.stream().noneMatch(o -> o.acao != null && esperandoVez(o) && comecadaDoDono(o)))
                .min(Comparator.comparingInt(Task::prioridade).thenComparing(TaskQueueCore::deAjudante)
                        .thenComparing(Comparator.comparingLong(Task::ordemOrigem).reversed())
                        .thenComparing(Comparator.comparingLong((Task t) -> t.id()).reversed()))
                .orElse(null);
    }
    /** Only waiting for its turn: not held, not waiting for a requirement or a furnace (its action may not be built yet). Pure. */
    public static boolean esperandoVez(Task t) {
        return !t.segurar() && t.esperaPor() == 0 && !t.esperaForno && (t.estado() == Task.State.PENDENTE || t.estado() == Task.State.PAUSADA);
    }
    private static boolean deAjudante(Task t) {
        return t.autoridade() != Task.Authority.HOST && t.autoridade() != Task.Authority.TRUSTED;
    }
    /**
     * Started, also when it goes back for what the backpack still misses; a step made for one that is; or a plan between
     * two of its steps ("passos" goes back to 0 when it gets on, but stays there from the first step on).
     */
    private static boolean comecadaDoDono(Task t) {
        return !deAjudante(t) && (t.estado() == Task.State.PAUSADA || t.pai() != 0 || t.tentativas > 0 || t.feito > 0 || t.argumentos().has("passos"));
    }
    /** Should next take the place of the running task? Same rule as pickNext; a helper's never cuts off the owner's. Pure. */
    public static boolean preempts(Task next, Task running) {
        if (running == null) return true;
        if (deAjudante(next) && !deAjudante(running)) return false;
        if (deAjudante(running) && comecadaDoDono(next)) return true;
        if (next.prioridade() != running.prioridade()) return next.prioridade() < running.prioridade();
        if (deAjudante(next) != deAjudante(running)) return deAjudante(running);
        if (next.ordemOrigem() != running.ordemOrigem()) return next.ordemOrigem() > running.ordemOrigem();
        return next.id() > running.id();
    }
    /**
     * Mining done so far, by the backpack (the action's own counter missed blocks: 28 for 32 in BASE32). The drop is
     * the largest gain that is not digging junk (cobblestone, dirt...), unless only junk came in (mining stone itself).
     * Counts only what is still in the backpack now.
     */
    public static int feitoPelaMochila(Task t, java.util.Map<String, Integer> agora) {
        var a = t.argumentos();
        var saldo = t.saldo(agora);
        if (a.has("drop")) return Math.max(0, saldo.getOrDefault(a.get("drop").getAsString(), 0));
        // Only when it ever gained one of them (gained, not still has: after losing all it is 0, not some other item).
        var ganhos = t.ganhos(agora);
        if (t.alvos != null && t.alvos.stream().anyMatch(id -> ganhos.getOrDefault(id, 0) > 0)) return t.alvos.stream().mapToInt(id -> Math.max(0, saldo.getOrDefault(id, 0))).sum();
        int best = 0, junk = 0;
        for (var e : saldo.entrySet()) {
            if (e.getValue() <= 0) continue;
            if (ENTULHO.contains(e.getKey())) junk = Math.max(junk, e.getValue());
            else best = Math.max(best, e.getValue());
        }
        return best > 0 ? best : junk;
    }

    /**
     * Tries used after a backpack check. With a certain drop, a try that brought something does not count (2, 3 of 4
     * and closed); with chance drops every try counts. Pure.
     */
    public static int tentativasUsadas(int usadas, int antes, int agora, boolean dropCerto) {
        return dropCerto && agora > antes ? 0 : usadas;
    }

    /** "peguei 18 de 20 gravel" when a task ends as done with less than asked, null when it has all of it. Pure. */
    public static String faltou(String tipo, int feito, int pedido, String item) {
        if (feito >= pedido) return null;
        String verbo = switch (tipo) {
            case "attack" -> "matei";
            case "smelt" -> "fundi";
            case "craft" -> "fabriquei";
            case "give" -> "entreguei";
            case "fish" -> "pesquei";
            default -> "peguei";
        };
        return verbo + " " + feito + " de " + pedido + (item == null || item.isEmpty() ? "" : " " + item.replace("minecraft:", ""));
    }

    /** Kinds of task whose action counts what it did, so "done with less" can be told (mining goes by the backpack). */
    public static boolean contaUnidades(String tipo) {
        return Set.of("smelt", "craft", "attack", "give", "fish").contains(tipo);
    }

    /** Still missing when its own blocks come back and the drops on the ground are picked up. Pure. */
    public static int faltaAntesDeDescer(int pedido, int mochila, int dePe, int noChao) {
        return Math.max(0, pedido - mochila - dePe - noChao);
    }

    /** Items that left the backpack while the task ran, without the blocks of its own it put down (still standing). Pure. */
    public static int perdaRodando(int antes, int agora, int postos) {
        return Math.max(0, antes - agora - postos);
    }

    /** Whole units in x (either sign); the rest is kept by the caller. Pure. */
    public static int inteiro(double x) {
        return (int) (x + Math.signum(x) * 1e-6);
    }

    /** The first task that waits, step after step, for itself: none of them would ever move. Null when there is none. Pure. */
    public static Task emCirculo(List<Task> list) {
        for (Task t : list) {
            if (t.segurar() || t.esperaPor() == 0 || t.estado() != Task.State.PENDENTE && t.estado() != Task.State.PAUSADA) continue;
            Task f = t;
            for (int i = 0; f != null && f.esperaPor() != 0 && i < 32; i++) {
                long id = f.esperaPor();
                f = list.stream().filter(x -> x.id() == id).findFirst().orElse(null);
                if (f == t) return t;
            }
        }
        return null;
    }

    /** It waits for a requirement that is held: it will not move by itself either. */
    private static boolean esperaSegurada(Task t, List<Task> list) {
        return t.esperaPor() != 0 && list.stream().anyMatch(f -> f.id() == t.esperaPor() && f.segurar());
    }

    /** The task a requirement was made for, up to the one somebody asked for. Pure. */
    public static Task raiz(Task t, List<Task> list) {
        Task r = t;
        for (int i = 0; r != null && r.pai() != 0 && i < 16; i++) {
            long pai = r.pai();
            Task m = list.stream().filter(x -> x.id() == pai).findFirst().orElse(null);
            if (m == null) break;
            r = m;
        }
        return r;
    }

    /** After "pare", only the owner's new order runs: is there nothing of it left (held tasks do not count)? Pure. */
    public static boolean ordemAcabou(List<Task> list) {
        return list.stream().noneMatch(t -> !t.segurar() && !esperaSegurada(t, list) && switch (t.estado()) {
            case PENDENTE, FAZENDO, PAUSADA -> true;
            default -> t.argumentos().has("tentarEm"); // failed for now, tried again in a moment
        });
    }

    /** Why the order that began with task "desde" did not finish: its last step is not CONCLUIDA. Null when it did. Pure. */
    public static String porQueNaoTerminou(List<Task> list, long desde) {
        Task ultima = list.stream().filter(t -> t.id() >= desde && t.pai() == 0).max(Comparator.comparingLong(Task::id)).orElse(null);
        if (ultima == null) return "nenhuma tarefa nova";
        if (ultima.estado() == Task.State.CONCLUIDA) return null;
        return "#" + ultima.id() + " " + ultima.tipo() + (ultima.motivo().isEmpty() ? "" : ": " + ultima.motivo());
    }

    /** Counters of a mining task: done by earlier actions, by the live action, and what the live action was asked for. */
    public record Conta(int antes, int aqui, int pedido) {}

    /**
     * n units were lost (n > 0) or came back (n < 0) while the task did not run. The live action loses first; what
     * earlier actions had done and is gone is asked of the live one again. Left to do = pedido - aqui. Pure.
     */
    public static Conta ajustar(Conta c, int n) {
        if (n <= 0) return new Conta(c.antes(), c.aqui() - n, c.pedido());
        int daqui = Math.min(n, Math.max(0, c.aqui()));
        int deAntes = Math.min(n - daqui, Math.max(0, c.antes()));
        return new Conta(c.antes() - deAntes, c.aqui() - daqui, c.pedido() + deAntes);
    }

    /** The child ended without delivering (blocked, cancelled): the parent cannot go on this way. Pure. */
    /** Does s wait, step after step, for "quem"? Then more of what s makes is no use to it: each would wait for the other. Pure. */
    public static boolean esperaPorEla(Task s, Task quem, List<Task> list) {
        for (int i = 0; s != null && i < 32; i++) {
            if (s == quem) return true;
            long id = s.esperaPor();
            if (id == 0) return false;
            s = list.stream().filter(x -> x.id() == id).findFirst().orElse(null);
        }
        return s != null;
    }

    /**
     * What somebody asked for, from this task up to the one that was asked: the finished items of its lists, what is to be
     * crafted or delivered. Made or fetched, never taken from the owner's chest and handed back to him as done. The list of a
     * step (supre) is material of the task it is for. Pure.
     */
    public static Set<String> pedidos(Task t, List<Task> list) {
        Set<String> r = new java.util.HashSet<>();
        for (int i = 0; t != null && i < 16; i++) {
            var a = t.argumentos();
            boolean passo = a.has("supre") && !a.get("supre").getAsString().equals("tudo");
            if (!passo && a.has("itens")) for (String x : a.get("itens").getAsString().split(",")) r.add(x.substring(0, Math.max(0, x.lastIndexOf('='))));
            if (Set.of("entregar", "craft").contains(t.tipo()) && a.has("item")) {
                String item = a.get("item").getAsString();
                r.add(item.contains(":") ? item : "minecraft:" + item);
            }
            long pai = t.pai();
            t = pai == 0 ? null : list.stream().filter(x -> x.id() == pai).findFirst().orElse(null);
        }
        return r;
    }

    /** Failures in a row for one thing a task lacks, and steps for it without the task itself getting any further. */
    static final int SUPRIR_FALHAS = 2, SUPRIR_SEM_AVANCO = 5;

    /**
     * May one more step be made for what this task lacks? Its steps for it so far carry "supre" (the item) and
     * "maeFeito" (how far the task was). Two failures in a row, or five steps with the task where it was: no. A step a
     * death cut off did not fail. desde: only steps made after this one count. Pure.
     */
    public static boolean aindaSupre(Task mae, String item, long desde, List<Task> list) {
        int falhas = 0, parada = 0;
        boolean seguidas = true;
        for (Task f : list.stream().filter(x -> x.pai() == mae.id() && x.id() > desde && x.argumentos().has("supre") && x.argumentos().get("supre").getAsString().equals(item))
                .sorted(Comparator.comparingLong((Task x) -> x.id()).reversed()).toList()) {
            if (f.argumentos().get("maeFeito").getAsInt() >= mae.feitoTotal()) parada++;
            if (filhoFalhou(f)) {
                if (seguidas && !f.motivo().startsWith("I died")) falhas++;
            } else seguidas = false;
        }
        return falhas < SUPRIR_FALHAS && parada < SUPRIR_SEM_AVANCO;
    }

    public static boolean filhoFalhou(Task filho) {
        return filho != null && filho.estado() == Task.State.BLOQUEADA;
    }

    /** The child waits for the owner (inconsistent delivery, a question): the parent waits with it. Pure. */
    public static boolean filhoAguarda(Task filho) {
        return filho != null && filho.estado() == Task.State.AGUARDANDO;
    }

    /** A parent may keep waiting for this child only while the child is still in the list and can still run. Pure. */
    public static boolean esperaValida(Task filho) {
        if (filho == null) return false;
        return switch (filho.estado()) {
            case PENDENTE, FAZENDO, PAUSADA -> true;
            default -> false;
        };
    }
}
