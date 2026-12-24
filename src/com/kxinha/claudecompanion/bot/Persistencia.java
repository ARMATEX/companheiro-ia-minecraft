package com.kxinha.claudecompanion.bot;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import com.google.gson.JsonObject;
import com.kxinha.claudecompanion.ClaudeCompanion;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerPlayer;

/**
 * He goes on to the end by himself. The one place where a task that failed or was cut off by a
 * death is given another way, and the only one where it stops by itself: a doubt or a fear (duvidar). What it remembers is
 * in the task's arguments, saved with the world. Server thread.
 */
final class Persistencia {
    private final TaskQueue fila;
    private final Bot bot;

    Persistencia(TaskQueue fila, Bot bot) {
        this.fila = fila;
        this.bot = bot;
    }

    /** Recent deaths, kept in the queue's save. */
    final List<Insistencia.Morte> mortes = new ArrayList<>();
    /** Places it stays out of after dying there twice, until when (game time). Not after "continue". */
    private final Map<Insistencia.Morte, Long> evitados = new java.util.HashMap<>();
    private static final int EVITA_POR = 24000;

    private long agora() {
        return bot.server.overworld().getGameTime();
    }

    private static int num(Task t, String k) {
        var a = t.argumentos();
        return a.has(k) ? a.get(k).getAsInt() : 0;
    }

    // ---- Doubt and fear

    static boolean emDuvida(Task t) {
        return t.argumentos().has("duvida");
    }

    static boolean comMedo(Task t) {
        return emDuvida(t) && t.argumentos().get("duvida").getAsString().equals("medo");
    }

    /**
     * THE place where a task stops by itself: it is asked about once, the rest of the list
     * goes on, and it comes back by itself: a doubt when something changes or every 5 minutes, a fear when the owner says
     * "continue" or when what it lacked is there again (medoPassou). pergunta: what to tell the owner, null when that was said already.
     */
    void duvidar(Task t, boolean medo, String pergunta) {
        String chave = medo ? "perguntou_medo" : "perguntou";
        boolean jaDisse = t.argumentos().has(chave);
        t.putArg("duvida", medo ? "medo" : "duvida");
        t.putArg("desde", String.valueOf(agora()));
        t.putArg("visto", assinatura());
        if (t.estado() != Task.State.AGUARDANDO) t.estado(Task.State.BLOQUEADA);
        t.segurar(false);
        t.esperaPor = 0;
        ClaudeCompanion.LOG.info("{} tarefa={} {} motivo={}", medo ? "MEDO" : "DUVIDA", t.id(), t.tipo(), t.motivo());
        if (!jaDisse && pergunta != null) bot.say(bot.rec.ownerName + ", " + pergunta);
        t.putArg(chave, 1);
        if (medo) fila.avisou(t.id()); // what "continue mesmo assim" now answers to
        fila.persist();
    }

    /** What may make a doubt worth another try: kinds of things in the bag, the area, day or night. */
    private String assinatura() {
        ServerPlayer p = bot.player();
        if (p == null) return "";
        long hora = p.level().getOverworldClockTime() % 24000;
        return new java.util.TreeSet<>(Inv.summary(p).keySet()).hashCode() + " " + (p.getBlockX() >> 6) + " " + (p.getBlockZ() >> 6) + " " + p.level().dimension().identifier() + " " + (hora < 12500);
    }

    /** Back in the list, as it was asked for. limpo: with all the ways open again (the owner said so). */
    void retomar(Task t, boolean limpo) {
        if (limpo || emDuvida(t)) t.putArg("supridaDesde", String.valueOf(fila.ultimoId())); // what it lacks may be had by now
        for (String k : new String[]{"duvida", "desde", "visto", "esgotou", "tentarEm", "fogo", "medoDe", "medoPrecisa"}) t.tiraArg(k);
        if (!loteDentro(t)) t.tiraArg("forno"); // with its batch still in there, back to that furnace
        if (limpo) {
            for (String k : new String[]{"jeitos", "perguntou", "perguntou_medo", "voltou"}) t.tiraArg(k);
            mortes.removeIf(m -> m.tarefa() == t.id());
            evitados.clear();
        }
        if (Planejador.ehPlano(t)) for (String k : t.argumentos().keySet())
            if (k.equals("largados") || k.equals("passos") || k.equals("semNova") || k.startsWith("falhou:") || k.startsWith("evita:") || limpo && k.startsWith("explorou:")) t.tiraArg(k);
        if (num(t, "quer") > 0) {
            t.putArg("count", num(t, "quer"));
            t.tiraArg("quer");
        }
        t.fornalhaConferida = false;
        t.tentativas = 0;
        t.acao = null;
        t.esperaPor = 0;
        t.segurar(false);
        t.motivo("");
        t.estado(Task.State.PAUSADA);
    }

    /** Something of its batch may still be in the furnace on its receipt (also when that cannot be seen from here). */
    private boolean loteDentro(Task t) {
        if (!t.argumentos().has("forno")) return false;
        ServerPlayer p = bot.player();
        String[] f = t.argumentos().get("forno").getAsString().split(" ");
        BlockPos c = new BlockPos(Integer.parseInt(f[0]), Integer.parseInt(f[1]), Integer.parseInt(f[2]));
        if (p == null || !p.level().dimension().identifier().toString().equals(f[3]) || !p.level().isLoaded(c)) return true;
        return p.level().getBlockEntity(c) instanceof net.minecraft.world.level.block.entity.AbstractFurnaceBlockEntity fe && (!fe.getItem(0).isEmpty() || !fe.getItem(2).isEmpty());
    }

    /** Another task brought what this one is in doubt about: then it is done too. */
    void entregou(Task feita) {
        String f = " " + (feita.argumentos().has("itens") ? feita.argumentos().get("itens").getAsString().replace("=", " ").replace(",", " ")
                : feita.tipo().equals("craft") && feita.argumentos().has("item") ? id(feita) : "") + " ";
        for (Task t : fila.todas()) if (t != feita && emDuvida(t) && t.tipo().equals("craft") && t.argumentos().has("item") && f.contains(" " + id(t) + " ")) {
            for (String k : new String[]{"duvida", "desde", "visto"}) t.tiraArg(k);
            t.estado(Task.State.CONCLUIDA);
            t.motivo("made by task #" + feita.id());
            ClaudeCompanion.LOG.info("DUVIDA_RESOLVIDA tarefa={} por #{}", t.id(), feita.id());
        }
    }

    private static String id(Task t) {
        String i = t.argumentos().get("item").getAsString();
        return i.contains(":") ? i : "minecraft:" + i;
    }

    /** "continue" (or the owner's word for it): fear and doubt are over, every way is open again. */
    void dono() {
        for (Task t : fila.todas()) if (emDuvida(t)) retomar(t, true);
        evitados.clear();
        mortes.clear();
    }

    // ---- Failures

    /** Made by this class, or ended by somebody's word: not to be tried again. */
    private static boolean fim(Task t) {
        return t.pai() != 0 || t.argumentos().has("fim") || t.argumentos().has("interno");
    }

    /** Ends in less than asked: does it go on for the rest? Not for what has no other way. */
    boolean insisteNoResto(Task t) {
        return !fim(t) && java.util.Set.of("mine", "attack", "smelt", "craft").contains(t.tipo());
    }

    /** The risk it stopped for is gone (it healed, ate, somebody gave it a pickaxe). */
    private static boolean medoPassou(Task t, ServerPlayer p) {
        var a = t.argumentos();
        if (!comMedo(t) || !a.has("medoDe")) return false;
        String de = a.get("medoDe").getAsString();
        return Insistencia.medoPassou(de, Double.parseDouble(a.get("medoPrecisa").getAsString()), de.equals("vida") ? p.getHealth() : Cuidado.usosDePicareta(p));
    }

    void tick() {
        ServerPlayer p = bot.player();
        if (p == null || p.isDeadOrDying() || !bot.firme() || fila.paradoAgora() || bot.tickCount % 5 != 0) return;
        for (Task t : List.copyOf(fila.todas())) {
            if (t.estado() != Task.State.BLOQUEADA && t.estado() != Task.State.AGUARDANDO || fim(t) || fila.antesDaOrdem(t) || fila.objetivoParado(t)) continue;
            if (t.argumentos().has("tentarEm")) {
                if (agora() >= Long.parseLong(t.argumentos().get("tentarEm").getAsString())) retomar(t, false);
            } else if (medoPassou(t, p)) {
                ClaudeCompanion.LOG.info("MEDO_PASSOU tarefa={} de={} vida={}", t.id(), t.argumentos().get("medoDe").getAsString(), Math.round(p.getHealth()));
                retomar(t, false);
            } else if (emDuvida(t)) {
                long desde = agora() - Long.parseLong(t.argumentos().get("desde").getAsString());
                if (Insistencia.tentaDeNovo(t.argumentos().get("duvida").getAsString().equals("medo"), desde, desde >= Insistencia.MUDOU && !assinatura().equals(t.argumentos().get("visto").getAsString()))) {
                    ClaudeCompanion.LOG.info("TENTA_DE_NOVO tarefa={} {} depois de {} s", t.id(), t.tipo(), desde / 20);
                    retomar(t, false);
                }
            } else if (t.estado() == Task.State.AGUARDANDO) {
                duvidar(t, false, null); // the delivery said why already; its receipt is checked again before anything moves
            } else if (!t.argumentos().has("esgotou")) {
                boolean jaDisse = t.argumentos().has("perguntou");
                if (!tratar(t) && !jaDisse) bot.session.urgent("Task #" + t.id() + " " + t.tipo() + " failed after every way I know: " + t.motivo(), t.solicitante());
            }
        }
        evitados.values().removeIf(ate -> ate < agora());
        foraDaqui(p);
    }

    /** All that is left is a furnace in another dimension: it does not say so by itself, and nobody would come for it. */
    private void foraDaqui(ServerPlayer p) {
        if (fila.currentTask() != null || bot.tickCount % 100 != 0 || fila.todas().stream().anyMatch(TaskQueueCore::esperandoVez)) return;
        for (Task t : List.copyOf(fila.todas())) {
            if (!TaskQueue.open(t) || !t.esperaForno || !(t.acao instanceof Actions.Smelt sm) || sm.naDimensao(p)) continue;
            Task r = TaskQueueCore.raiz(t, fila.todas());
            if (fim(r) || emDuvida(r)) continue;
            r.motivo("its furnace is in " + sm.dimensao().identifier());
            duvidar(r, false, "a tarefa #" + r.id() + " tem coisa numa fornalha em outra dimensão (" + sm.dimensao().identifier().getPath() + "). Me leve lá que eu termino.");
        }
    }

    /** A root task has just failed: gives it another way. False when there is none left; then the owner is asked, if it was his. */
    boolean tratar(Task t) {
        if (fim(t)) return false;
        ServerPlayer p = bot.player();
        String motivo = t.motivo();
        if (t.tipo().equals("smelt") && loteDentro(t)) {
            // Its things are in that furnace: twice back to it, and never the same all over again from the ground.
            int voltas = num(t, "voltou");
            if (voltas < 2) {
                retomar(t, false);
                t.putArg("voltou", voltas + 1);
                ClaudeCompanion.LOG.info("OUTRO_JEITO tarefa={} smelt jeito=VOLTA_A_FORNALHA vez={} motivo={}", t.id(), voltas + 1, motivo);
                fila.persist();
                return true;
            }
            t.putArg("jeitos", 99);
        }
        if (p != null && faltouMaterial(t, motivo, p)) return true;
        int usados = num(t, "jeitos");
        boolean avancou = t.feito > num(t, "feitoAntes");
        if (avancou) {
            usados = 0;
            t.tiraArg("jeitos");
            t.putArg("feitoAntes", t.feito);
        }
        JsonObject plano = p == null ? null : porPlano(t, p);
        var j = Insistencia.proximo(t.tipo(), motivo, usados, avancou, num(t, "radius") >= 96, plano != null);
        boolean deu = p != null && switch (j) {
            case DE_NOVO -> true;
            case RAIO -> {
                t.putArg("radius", 96);
                yield true;
            }
            case EXPLORAR, PLANO, MAIS_TARDE -> true;
            case NENHUM -> false;
        };
        if (deu) {
            retomar(t, false);
            if (j != Insistencia.Jeito.DE_NOVO && j != Insistencia.Jeito.RAIO) t.putArg("jeitos", usados + 1);
            if (j == Insistencia.Jeito.MAIS_TARDE) {
                t.estado(Task.State.BLOQUEADA);
                t.motivo(motivo);
                t.putArg("tentarEm", String.valueOf(agora() + 600));
            } else if (j == Insistencia.Jeito.PLANO) deu = filha(t, "plano", plano);
            else if (j == Insistencia.Jeito.EXPLORAR) deu = explorar(t, motivo, usados);
        }
        if (deu) {
            ClaudeCompanion.LOG.info("OUTRO_JEITO tarefa={} {} jeito={} vez={} motivo={}", t.id(), t.tipo(), j, usados + 1, motivo);
            fila.persist();
            return true;
        }
        t.estado(Task.State.BLOQUEADA);
        t.motivo(motivo);
        t.putArg("esgotou", 1);
        // What the AI came up with goes back to the AI; what the owner asked for stays until it is done or he says otherwise.
        Task material = Planejador.itens(t) ? null : falhou(t, null);
        if (!t.daIA()) duvidar(t, false, Planejador.itens(t) ? fila.plano().pergunta(t) + " O resto da lista já está pronto, e tento de novo de vez em quando."
                : material != null ? "parei na tarefa #" + t.id() + " (" + t.tipo() + "): " + fila.plano().pergunta(material) + " Tento de novo de vez em quando." : "não consegui terminar a tarefa #" + t.id() + " (" + t.tipo() + "): " + curto(motivo) + ". Vou tentando de vez em quando; se souber um jeito, me diga.");
        return false;
    }

    private static String curto(String s) {
        int i = s.indexOf(". ");
        String c = i > 0 ? s.substring(0, i) : s;
        return c.length() > 160 ? c.substring(0, 160) : c;
    }

    /**
     * What a task lacks and can be had from the world is a step of it, never a reason to stop. THE one
     * answer to "have it, or can I get it?", for tools, fuel, furnaces and material: a step already open that makes it
     * makes more; else a new one, a plan that goes as far as it takes, and the task waits for it where it was. False when
     * nothing it knows makes it, or it did not work out (TaskQueueCore.aindaSupre).
     */
    boolean consegue(Task t, String item, int quanto, String porque, ServerPlayer p) {
        JsonObject a = Planejador.pedido(p, item + " " + (fila.plano().temPara(t, item, p) + quanto)).args();
        if (a == null) return false;
        String supre = item;
        if (!suprir(t, supre)) return false;
        Task dona = TaskQueueCore.raiz(t, fila.todas());
        for (Task s : fila.todas()) {
            if (s == t || !TaskQueue.open(s) || s.segurar() || !fila.plano().aumentavel(s, item) || TaskQueueCore.raiz(s, fila.todas()) != dona || TaskQueueCore.esperaPorEla(s, t, fila.todas())) continue;
            fila.plano().aumentar(s, item, quanto);
            t.esperaPor = s.id();
            ClaudeCompanion.LOG.info("PASSO_AUMENTADO tarefa={} passo=#{} item={} mais={} porque={}", t.id(), s.id(), item, quanto, porque);
            fila.persist();
            return true;
        }
        return passo(t, supre, a, porque);
    }

    /** The same for the whole of what a craft or smelt task makes: then that is the task. */
    boolean fazPorPlano(Task t, ServerPlayer p) {
        JsonObject a = porPlano(t, p);
        return a != null && suprir(t, "tudo") && passo(t, "tudo", a, "falta material para a tarefa #" + t.id());
    }

    private boolean suprir(Task t, String supre) {
        var a = t.argumentos();
        if (TaskQueueCore.aindaSupre(t, supre, a.has("supridaDesde") ? a.get("supridaDesde").getAsLong() : 0, fila.todas())) return true;
        t.putArg("jeitos", 99); // those plans went looking as far as it goes: walking about for the same thing is no other way
        return false;
    }

    /** The last plan that could not get this (anything, when null) for the task; null when none failed. */
    private Task falhou(Task t, String supre) {
        Task r = null;
        for (Task f : fila.todas()) if (f.pai() == t.id() && f.argumentos().has("supre") && TaskQueueCore.filhoFalhou(f) && !f.motivo().startsWith("I died")
                && (supre == null || supre.equals(f.argumentos().get("supre").getAsString()))) r = f;
        return r;
    }

    private boolean passo(Task t, String supre, JsonObject a, String porque) {
        a.addProperty("supre", supre);
        a.addProperty("maeFeito", t.feitoTotal());
        a.addProperty("porque", porque);
        // A doubt tried again now and then, or a second go at it: the walking about was done, only what it can see now.
        if (t.argumentos().has("perguntou") || falhou(t, supre) != null) a.addProperty("naoExplora", 1);
        if (!filha(t, "plano", a)) return false;
        ClaudeCompanion.LOG.info("PASSO_ACRESCENTADO tarefa={} cria=#{} itens={} porque={}", t.id(), t.esperaPor(), a.get("itens").getAsString(), porque);
        fila.persist();
        return true;
    }

    private static final java.util.regex.Pattern SOBRAM = java.util.regex.Pattern.compile(", (\\d+) left"), TENHO = java.util.regex.Pattern.compile("^I have (\\d+) \\S+ and need (\\d+)");

    /** Building or delivering ran out of the item itself: fetches the rest, and goes on from there. */
    private boolean faltouMaterial(Task t, String motivo, ServerPlayer p) {
        boolean obra = t.tipo().equals("build") && motivo.startsWith("ran out of "), entrega = t.tipo().equals("entregar");
        if (!obra && !entrega || !t.argumentos().has("item")) return false;
        var m = (obra ? SOBRAM : TENHO).matcher(motivo);
        var it = Inv.exactItem(t.argumentos().get("item").getAsString());
        if (it == null || !m.find()) return false;
        int quanto = obra ? Integer.parseInt(m.group(1)) : Integer.parseInt(m.group(2)) - Integer.parseInt(m.group(1));
        retomar(t, false);
        if (quanto > 0 && consegue(t, Inv.id(it), quanto, (obra ? "para acabar a obra da tarefa #" : "para a entrega da tarefa #") + t.id(), p)) return true;
        t.estado(Task.State.BLOQUEADA);
        t.motivo(motivo);
        return false;
    }

    private boolean filha(Task t, String tipo, JsonObject a) {
        Action act = BotTools.actionForTask(bot, tipo, a);
        if (act == null) return false;
        Task f = fila.criarFilha(t, tipo, a, act);
        t.esperaPor = f.id();
        return true;
    }

    static final String[] RUMOS = {"north", "east", "south", "west"};

    /** Another place: 128 blocks another way each time. An explore task goes that way itself. */
    private boolean explorar(Task t, String motivo, int usados) {
        String rumo = RUMOS[(int) ((t.id() + usados) % 4)];
        if (t.tipo().equals("explore")) {
            t.putArg("direction", rumo);
            return true;
        }
        var a = t.argumentos();
        String que = motivo.contains("no wood") || motivo.contains("no pickaxe and no wood") ? "#minecraft:logs" : motivo.contains("no stone") ? "minecraft:stone"
                : a.has("block") ? a.get("block").getAsString() : a.has("target") ? a.get("target").getAsString() : "";
        JsonObject e = new JsonObject();
        e.addProperty("direction", rumo);
        e.addProperty("distance", 128);
        if (!que.isEmpty()) e.addProperty("looking_for", que);
        e.addProperty("opcional", 1); // finding nothing there is an answer too: the task looks for itself again
        return filha(t, "explore", e);
    }

    /** A craft or a smelt that lacks something, as a list for PlanoItens; null when it cannot be planned. */
    JsonObject porPlano(Task t, ServerPlayer p) {
        var a = t.argumentos();
        if (!t.tipo().equals("craft") && !t.tipo().equals("smelt") || !a.has("item") || a.has("dividir")) return null;
        String id = a.get("item").getAsString();
        if (!id.contains(":")) id = "minecraft:" + id;
        if (t.tipo().equals("smelt")) id = RequisitosJogo.produtoDoJogo(p.level(), id);
        if (id == null) return null;
        int quer = Math.max(num(t, "quer"), a.has("count") ? num(t, "count") : 1) - t.feito;
        var item = net.minecraft.core.registries.BuiltInRegistries.ITEM.getOptional(net.minecraft.resources.Identifier.parse(id)).orElse(null);
        if (item == null || quer <= 0) return null;
        JsonObject pl = Planejador.pedido(p, id + " " + Math.min(256, quer + p.getInventory().countItem(item))).args();
        if (pl != null) pl.addProperty("substitui", quer);
        return pl;
    }

    // ---- Death

    /** Until when nothing starts: it just came back to life, or the world was just reopened. */
    private int soDepoisDe;
    private final MortesComItens caidos = new MortesComItens();
    private int vezDaUltima;
    private Map<String, Integer> tinha = Map.of();

    void antesDeMorrer(ServerPlayer p) {
        tinha = Inv.summary(p);
    }

    /** raiz: the task it was at, null when none. Called once, after the queue closed what was running. */
    void morreu(ServerPlayer p, Task raiz, String causa, boolean queima) {
        BlockPos c = p.blockPosition();
        var ultima = new Insistencia.Morte(p.level().dimension().identifier().toString(), c.getX(), c.getY(), c.getZ(), agora(), causa, raiz == null ? 0 : raiz.id());
        vezDaUltima = Insistencia.vez(mortes, ultima);
        caidos.morreu(ultima, tinha, queima || c.getY() < p.level().getMinY(), buscando);
        buscando = 0;
        mortes.removeIf(m -> agora() - m.quando() > Insistencia.JANELA);
        mortes.add(ultima);
        var depois = Insistencia.depoisDaMorte(vezDaUltima);
        ClaudeCompanion.LOG.info("MORTE tarefa={} vez={} causa={} em={} depois={}", ultima.tarefa(), vezDaUltima, causa, Actions.fmt(c), depois);
        if (depois != Insistencia.Depois.VOLTA) evitados.put(ultima, agora() + EVITA_POR);
        if (depois == Insistencia.Depois.MEDO && raiz != null) {
            fila.encerrarDescendentes(raiz, "I died", true);
            raiz.motivo("I died " + vezDaUltima + " times (" + causa + ")");
            duvidar(raiz, true, "morri " + vezDaUltima + " vezes na tarefa #" + raiz.id() + " (" + raiz.tipo() + "), a última em " + Actions.fmt(c)
                    + ". Volto lá? Diga continue que eu vou; enquanto isso faço o resto.");
            bot.session.urgent("Task #" + raiz.id() + " " + raiz.tipo() + " is stopped: I died " + vezDaUltima + " times (" + causa + ") near " + Actions.fmt(c)
                    + ". It waits for " + bot.rec.ownerName + ". If the goal has parts that do not go near there, hand over one of those.", raiz.solicitante());
        }
        aguardar(60);
    }

    private long buscando;

    /** It died on its way to the things of the death at that time: they are still where they fell. */
    void semBusca(long quando) {
        buscando = quando;
    }

    /** Nothing starts before that many ticks from now. */
    void aguardar(int ticks) {
        soDepoisDe = Math.max(soDepoisDe, bot.tickCount + ticks);
    }

    /**
     * Who looks after its life (bot.viver) answers these two; until it is there, the plain rule. pronto: safe,
     * healed and armed, asked before anything starts, and it always ends. valeItens: worth going for what it dropped.
     */
    interface Cuida {
        default boolean pronto(ServerPlayer p) {
            return true;
        }

        default boolean valeItens(ServerPlayer p, BlockPos lugar, String dim, long quando, Map<String, Integer> perdidos, int tentativa, boolean queimou) {
            return Insistencia.valeBuscar(perdidos.values().stream().mapToInt(Integer::intValue).sum(), Math.sqrt(p.distanceToSqr(lugar.getCenter())),
                    p.level().getServer().overworld().getGameTime() - quando, tentativa, dim.equals(p.level().dimension().identifier().toString()), queimou);
        }
    }

    Cuida cuida = new Cuida() {};

    /** Asked by the queue right before it starts something: false while it is coming back. Then, first of all, its things. */
    boolean pode(ServerPlayer p) {
        if (p.isDeadOrDying() || bot.tickCount < soDepoisDe || !bot.firme()) return false;
        if (!caidos.ha()) return true;
        if (!cuida.pronto(p)) return false;
        // The newest first: the last task made goes first, and that is the one that vanishes sooner.
        for (var c : caidos.aDecidir()) {
            Insistencia.Morte m = c.onde;
            BlockPos onde = new BlockPos(m.x(), m.y(), m.z());
            Map<String, Integer> perdidos = c.perdidos(Inv.summary(p));
            boolean vale = !perdidos.isEmpty() && cuida.valeItens(p, onde, m.dim(), m.quando(), perdidos, c.viagens(), c.queimou);
            ClaudeCompanion.LOG.info("BUSCA_ITENS vale={} tipos={} em={} tentativa={} vez={} queimou={}", vale, perdidos.size(), Actions.fmt(onde), c.viagens(), vezDaUltima, c.queimou);
            if (!vale) continue;
            JsonObject a = new JsonObject();
            a.addProperty("x", m.x());
            a.addProperty("y", m.y());
            a.addProperty("z", m.z());
            a.addProperty("quando", m.quando());
            a.addProperty("ate", m.quando() + Insistencia.DURA);
            a.addProperty("interno", 1);
            if (m.tarefa() > 0) {
                a.addProperty("por", m.tarefa());
                perdidos.forEach((k, v) -> a.addProperty("caiu:" + k, v));
            }
            // In the place of the task it was at: anything the owner said since goes first.
            Task era = fila.byId(m.tarefa());
            Task t = new Task(bot.rec.owner, era == null ? 0 : era.ordemOrigem(), fila.revision(), 3, Task.Authority.HOST, "buscar_itens", a);
            t.daIA = true;
            fila.porInterna(t);
        }
        return true;
    }

    /** A fresh test scenario: the deaths of the last one are not about this one. */
    void esquecer() {
        mortes.clear();
        evitados.clear();
        caidos.esquecer();
    }

    /**
     * For one search: the places to keep away from (dearer, not closed), worked out once; null when there is none around, or
     * when the way there is what was asked for: the owner's order to go somewhere, and its own things.
     */
    PathSearch.Evita rota() {
        ServerPlayer p = bot.player();
        Task t = fila.currentTask();
        if (evitados.isEmpty() || p == null || t != null && (t.tipo().equals("buscar_itens") || t.tipo().equals("go_to") && !TaskQueueCore.raiz(t, fila.todas()).daIA())) return null;
        String dim = p.level().dimension().identifier().toString();
        var l = evitados.keySet().stream().filter(m -> m.dim().equals(dim) && !Insistencia.perto(m, dim, p.getBlockX(), p.getBlockY(), p.getBlockZ())).toList();
        return l.isEmpty() ? null : (x, y, z) -> {
            for (var m : l) if (Insistencia.perto(m, dim, x, y, z)) return true;
            return false;
        };
    }

    /** Another one first, away from here: it died here twice. Only a preference: with no other, this one will do. */
    boolean evita(int x, int y, int z) {
        ServerPlayer p = bot.player();
        if (p == null) return false;
        if (bot.viver.barrado(p, new net.minecraft.core.BlockPos(x, y, z)) != null) return true;
        if (evitados.isEmpty()) return false;
        String dim = p.level().dimension().identifier().toString();
        for (var m : evitados.keySet())
            if (Insistencia.perto(m, dim, x, y, z) && !Insistencia.perto(m, dim, p.getBlockX(), p.getBlockY(), p.getBlockZ())) return true;
        return false;
    }

    boolean evitaAlgo() {
        return !evitados.isEmpty() || bot.player() != null && bot.viver.barraAlgo(bot.player());
    }

    /** For old saves: before this rule, a death held tasks for a "continue". A goal the owner changed keeps holding its own. */
    static boolean presaPelaRegraAntiga(Task t) {
        return t.segurar() && !TaskQueue.PARADO_PELO_DONO.equals(t.motivo()) && !TaskQueue.SEGUINDO.equals(t.motivo())
                && !TaskQueue.OBJETIVO_TROCADO.equals(t.motivo());
    }
}
