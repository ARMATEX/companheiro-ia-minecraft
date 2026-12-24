package com.kxinha.claudecompanion.bot;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

import com.google.gson.JsonObject;
import com.kxinha.claudecompanion.ClaudeCompanion;

import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;

/**
 * Game side of PlanoItens: a plan task never moves the body, it makes one ordinary child task after the
 * other. Two kinds: "plano" (a list of finished items) and a big smelt split over several furnaces ("dividir"). All its
 * memory is in the task's arguments, so it is saved with the world. Server thread.
 */
final class Planejador {
    private final TaskQueue fila;
    private final Bot bot;

    Planejador(TaskQueue fila, Bot bot) {
        this.fila = fila;
        this.bot = bot;
    }

    private static final int PERTO = 16, VER = 48, LONGE = 96, FALHAS = 3, EXPLORA = 3, PASSOS = 40;
    private static final String FORNALHA = "minecraft:furnace", LENHA = "lenha";
    /** Where each material comes from. */
    private static final Map<String, List<Block>> DE_ONDE = Map.of(PlanoItens.PEDRA, List.of(Blocks.STONE, Blocks.DEEPSLATE),
            PlanoItens.CARVAO, List.of(Blocks.COAL_ORE, Blocks.DEEPSLATE_COAL_ORE),
            "minecraft:raw_iron", List.of(Blocks.IRON_ORE, Blocks.DEEPSLATE_IRON_ORE),
            "minecraft:raw_copper", List.of(Blocks.COPPER_ORE, Blocks.DEEPSLATE_COPPER_ORE));

    /** Holds the plan's place in the queue; started only when there is nothing left to do. */
    static final class Marcador extends Action {
        String fim = "done";

        Marcador() {
            super("plano");
        }

        @Override
        void tick(Bot b, ServerPlayer p) {
            ok(fim);
        }
    }

    static boolean itens(Task t) {
        return t != null && t.tipo().equals("plano");
    }

    static boolean ehPlano(Task t) {
        return itens(t) || t != null && t.argumentos().has("dividir");
    }

    static boolean lote(Task t) {
        return t != null && t.argumentos().has("lote");
    }

    /** The plan this task belongs to (itself, when it is one); null for the rest. */
    Task raiz(Task t) {
        for (int i = 0; t != null && i < 16; i++) {
            if (ehPlano(t)) return t;
            t = t.pai() == 0 ? null : fila.byId(t.pai());
        }
        return null;
    }

    boolean mesmaFamilia(Task a, Task b) {
        Task r = raiz(a);
        return r != null && r == raiz(b);
    }

    private List<Task> familia(Task r) {
        return fila.todas().stream().filter(t -> t != r && TaskQueue.open(t) && raiz(t) == r).toList();
    }

    private static boolean noForno(Task t) {
        return t.acao instanceof Actions.Smelt sm && sm.temLote();
    }

    // ---- get_items

    /** Counted as material, not as a finished thing: "#logs" (any wood) and what is dug or smelt. */
    private static boolean base(String id) {
        return DIRETOS.contains(id) || id.equals(PlanoItens.TORA) || id.equals(PlanoItens.COMIDA);
    }

    /**
     * The recipes to make id, in PlanoItens' names, added to rec. False when some ingredient is beyond what it knows.
     * evita: materials given up on: another recipe goes first, when there is one.
     */
    private static boolean receita(ServerPlayer p, String id, Map<String, PlanoItens.Receita> rec, Set<String> abertos, Set<String> evita) {
        if (rec.containsKey(id)) return true;
        PlanoItens.Receita reserva = null;
        Item it = BuiltInRegistries.ITEM.getOptional(Identifier.parse(id)).orElse(null);
        if (it == null || abertos.size() > 32 || !abertos.add(id)) return false;
        for (var h : com.kxinha.claudecompanion.Mc.craftingFor(p.level(), it)) {
            BotCompat.Grade g = BotCompat.grade(h.value(), p.level());
            if (g == null) continue;
            Map<String, Integer> leva = new LinkedHashMap<>();
            boolean da = true;
            for (var ing : g.ingredientes()) {
                if (ing == null || ing.isEmpty()) continue;
                String k = material(ing);
                if (!k.startsWith("#") && !DIRETOS.contains(k) && !receita(p, k, rec, abertos, evita)) da = false;
                if (!da) break;
                leva.merge(k, 1, Integer::sum);
            }
            if (!da || leva.isEmpty()) continue;
            var r = new PlanoItens.Receita(g.rende(), leva, g.mesa());
            if (java.util.Collections.disjoint(leva.keySet(), evita)) {
                rec.put(id, r);
                return true;
            }
            if (reserva == null) reserva = r;
        }
        if (reserva != null) rec.put(id, reserva);
        return reserva != null;
    }

    private static final Set<String> DIRETOS = new HashSet<>(List.of(PlanoItens.GRAVETO, PlanoItens.PEDRA, PlanoItens.CARVAO));

    static {
        DIRETOS.addAll(PlanoItens.COLHIDO);
        for (String b : PlanoItens.BRUTO.keySet()) if (!b.startsWith("#")) DIRETOS.add(b);
    }

    private static final String SABE = "only wood, stone, coal, iron, copper, meat, leather, feathers, white wool and plants that grow by themselves";

    private static String material(net.minecraft.world.item.crafting.Ingredient ing) {
        ItemStack[] ops = com.kxinha.claudecompanion.Mc.options(ing);
        for (ItemStack s : ops) {
            if (s.is(net.minecraft.tags.ItemTags.PLANKS)) return PlanoItens.TABUA;
            if (s.is(net.minecraft.tags.ItemTags.LOGS)) return PlanoItens.TORA;
        }
        for (ItemStack s : ops) if (DIRETOS.contains(Inv.id(s.getItem()))) return Inv.id(s.getItem());
        return ops.length == 0 ? "minecraft:air" : Inv.id(ops[0].getItem());
    }

    /** What the AI asked for: the arguments of the plan (null when nothing can be planned), and the items refused. */
    record Pedido(JsonObject args, String recusados) {}

    static Pedido pedido(ServerPlayer p, String lista) {
        Map<String, Integer> quero = new LinkedHashMap<>();
        List<String> nao = new ArrayList<>(), semReceita = new ArrayList<>();
        Map<String, Integer> depois = new LinkedHashMap<>();
        for (String parte : lista.split("[,;]")) {
            String s = parte.trim();
            if (s.isEmpty()) continue;
            int i = s.lastIndexOf(' '), n = 1;
            if (i > 0 && s.substring(i + 1).chars().allMatch(Character::isDigit) && s.length() - i <= 5) {
                n = Math.max(1, Math.min(256, Integer.parseInt(s.substring(i + 1))));
                s = s.substring(0, i).trim();
            }
            if (s.equalsIgnoreCase("food") || s.equalsIgnoreCase("comida")) s = PlanoItens.COMIDA;
            if (s.equals(PlanoItens.TORA) || s.equals(PlanoItens.COMIDA)) {
                quero.merge(s, n, Integer::sum);
                continue;
            }
            Item it = Inv.exactItem(s);
            if (it == null) {
                nao.add(s + " (unknown id; write each as \"id count\")");
                continue;
            }
            String id = Inv.id(it);
            if (!DIRETOS.contains(id) && !receita(p, id, new HashMap<>(), new HashSet<>(), Set.of())) {
                depois.merge(id, n, Integer::sum);
                semReceita.add(id.replace("minecraft:", ""));
                continue;
            }
            quero.merge(id, n, Integer::sum);
        }
        // One it cannot get does not hold back the others: it stays on the list, and the owner is asked about it at the end.
        if (!semReceita.isEmpty()) nao.add(String.join(", ", semReceita) + " (it takes something this plan does not know how to get: " + SABE
                + (quero.isEmpty() ? ")" : "; the rest is made first, then your owner is asked about it)"));
        if (!quero.isEmpty()) quero.putAll(depois);
        JsonObject a = null;
        if (!quero.isEmpty()) {
            a = new JsonObject();
            StringBuilder s = new StringBuilder();
            quero.forEach((k, v) -> s.append(s.length() == 0 ? "" : ",").append(k).append('=').append(v));
            a.addProperty("itens", s.toString());
            // Kept from other tasks; not cobblestone, it climbs and bridges with that.
            a.addProperty("protege", "minecraft:raw_iron,minecraft:iron_ingot,minecraft:raw_copper,minecraft:copper_ingot,minecraft:stick,minecraft:coal,minecraft:charcoal,"
                    + "#minecraft:logs,#minecraft:planks");
        }
        return new Pedido(a, String.join("; ", nao));
    }

    static Map<String, Integer> ler(Task t) {
        return itens(t) ? ler(t.argumentos().get("itens").getAsString()) : new LinkedHashMap<>();
    }

    /**
     * Does this list count and get it by itself on the way to its finished items (an id, a tag or a block)? Wood, stone, coal
     * and what they make, always; iron, leather and the like only when something on the list takes them.
     */
    boolean conta(Task t, String id) {
        String i = id.contains(":") || id.startsWith("#") ? id : "minecraft:" + id;
        if (i.equals("#minecraft:logs") || i.equals(PlanoItens.TORA) || i.endsWith("_log") || i.endsWith("_planks") || i.equals("minecraft:crafting_table") || i.equals(FORNALHA)
                || i.equals(PlanoItens.GRAVETO) || i.equals(PlanoItens.PEDRA) || i.equals(PlanoItens.CARVAO)) return true;
        String mat = i;
        for (var e : DE_ONDE.entrySet()) if (e.getValue().stream().anyMatch(b -> Inv.id(b).equals(i))) mat = e.getKey();
        if (mat.equals(PlanoItens.PEDRA) || mat.equals(PlanoItens.CARVAO)) return true;
        for (var e : PlanoItens.BRUTO.entrySet()) if (e.getValue().equals(mat)) mat = e.getKey();
        ServerPlayer p = bot.player();
        if (p == null) return base(mat);
        Map<String, PlanoItens.Receita> rec = new HashMap<>();
        Map<String, Integer> lista = ler(t);
        for (String x : lista.keySet()) if (!base(x)) receita(p, x, rec, new HashSet<>(), Set.of());
        return PlanoItens.somar(lista, rec).bases().containsKey(mat);
    }

    /** More finished items for this list; false when it had them all. */
    boolean juntar(Task t, Map<String, Integer> pedido) {
        Map<String, Integer> era = ler(t), agora = ListaObjetivo.juntar(era, pedido, id -> conta(t, id));
        if (agora.equals(era)) return false;
        t.putArg("itens", escrever(agora));
        return true;
    }

    private static String escrever(Map<String, Integer> m) {
        return m.entrySet().stream().map(e -> e.getKey() + "=" + e.getValue()).collect(java.util.stream.Collectors.joining(","));
    }

    /** Of what the owner asked for (not what the AI added), what is still missing. */
    Map<String, Integer> faltaDoDono(Task t, ServerPlayer p) {
        Map<String, Integer> dono = ler(t.argumentos().has("donoPediu") ? t.argumentos().get("donoPediu").getAsString() : ""), r = falta(dono, t, p);
        r.entrySet().removeIf(e -> base(e.getKey()) && temPara(t, e.getKey(), p) >= e.getValue());
        return r;
    }

    static Map<String, Integer> ler(String itens) {
        Map<String, Integer> m = new LinkedHashMap<>();
        for (String x : itens.split(",")) {
            int i = x.lastIndexOf('=');
            if (i > 0) m.put(x.substring(0, i), Integer.parseInt(x.substring(i + 1)));
        }
        return m;
    }

    private static int num(Task t, String k) {
        var a = t.argumentos();
        return a.has(k) ? a.get(k).getAsInt() : 0;
    }

    private static Set<String> largados(Task t) {
        var a = t.argumentos();
        return a.has("largados") ? new HashSet<>(List.of(a.get("largados").getAsString().split(","))) : new HashSet<>();
    }

    /** Of a thing it gave up on: how long until it looks again, while the rest of the list goes on. */
    private static final int DE_NOVO = 6000, AQUI = 24;

    private long agora() {
        return bot.server.overworld().getGameTime();
    }

    private static long hora(Task t, String k) {
        return t.argumentos().has(k) ? t.argumentos().get(k).getAsLong() : 0;
    }

    private boolean aVista(ServerPlayer p, String mat) {
        if (Caca.caca(mat)) return Caca.quantos(bot, p, mat, AQUI) > 0;
        if (Caca.SOLTO.containsKey(mat)) return planta(p, mat, AQUI);
        return mat.equals(PlanoItens.TORA) ? Arvores.madeira(p, AQUI) : DE_ONDE.containsKey(mat) && achar(p, mat, AQUI) != null;
    }

    private boolean planta(ServerPlayer p, String mat, int raio) {
        Block b = Caca.SOLTO.get(mat);
        return Actions.findBlocks(p, s -> s.is(b), raio, 200, null).stream().anyMatch(Caca.solta(bot));
    }

    /** What was given up on gets one more try when it comes into view, or every 5 minutes; without walking about for it again. */
    private void tentarDeNovo(Task t, ServerPlayer p) {
        Set<String> l = largados(t);
        boolean mudou = false;
        for (String m : List.copyOf(l)) {
            String mat = PlanoItens.BRUTO.getOrDefault(m, m);
            boolean ve = num(t, "sumiu:" + mat) > 0 && aVista(p, mat);
            if (!ve && agora() - hora(t, "largou:" + m) < DE_NOVO) continue;
            l.remove(m);
            mudou = true;
            t.putArg("falhou:" + mat, FALHAS - 1);
            t.putArg("explorou:" + mat, EXPLORA);
            t.putArg("evita:" + mat, 0);
            t.putArg("sumiu:" + mat, 0);
            ClaudeCompanion.LOG.info("PLANO_RETOMA tarefa={} material={} motivo={}", t.id(), m, ve ? "a vista" : "5 min");
        }
        if (!mudou) return;
        if (l.isEmpty()) t.tiraArg("largados");
        else t.putArg("largados", String.join(",", l));
    }

    private void largar(Task t, String que, String por) {
        Set<String> l = largados(t);
        t.putArg("largou:" + que, String.valueOf(agora()));
        if (!l.add(que)) return;
        t.putArg("largados", String.join(",", l));
        ClaudeCompanion.LOG.info("PLANO_LARGA tarefa={} material={} motivo={}", t.id(), que, por);
    }

    // ---- What there is

    /** Finished items still missing; for a base material, the whole amount asked for. */
    private Map<String, Integer> falta(Task t, ServerPlayer p) {
        return falta(ler(t), t, p);
    }

    private static Map<String, Integer> falta(Map<String, Integer> lista, Task t, ServerPlayer p) {
        Map<String, Integer> falta = new TreeMap<>();
        for (var e : lista.entrySet()) {
            int resta = e.getValue() - num(t, "dado:" + e.getKey());
            // What it wears or holds in the other hand counts too.
            if (!base(e.getKey())) resta -= p.getInventory().countItem(BuiltInRegistries.ITEM.getValue(Identifier.parse(e.getKey())));
            if (resta > 0) falta.put(e.getKey(), resta);
        }
        return falta;
    }

    /** Its batch waits in a furnace it does not go back to yet (TaskQueue.guardarLotes). */
    static boolean guardado(Task t) {
        return num(t, "guardado") > 0;
    }

    /** Loaded furnaces, with what is still to come out of each. Any open smelt task counts, but not another plan's. */
    private Map<BlockPos, Integer> lotes(Task t, String produto, ServerPlayer p) {
        Map<BlockPos, Integer> m = new HashMap<>();
        for (Task o : fila.todas()) {
            if (!TaskQueue.open(o) || !noForno(o) || guardado(o)) continue; // kept where it died: not on its way, the plan gets it elsewhere
            Task r = raiz(o);
            if (r != null && r != t && itens(r)) continue;
            Actions.Smelt sm = (Actions.Smelt) o.acao;
            String in = o.argumentos().has("item") ? o.argumentos().get("item").getAsString() : "";
            if (!in.contains(":")) in = "minecraft:" + in;
            if (produto == null || produto.equals(PlanoItens.COMIDA) && Caca.CARNES.contains(in) || produto.equals(RequisitosJogo.produtoDoJogo(p.level(), in))) m.put(sm.fornalha(), sm.falta());
        }
        return m;
    }

    /** Furnaces a batch of an open task is in or on its way to. */
    Set<Long> ocupadas(long menos) {
        Set<Long> s = new HashSet<>();
        for (Task o : fila.todas()) if (o.id() != menos && TaskQueue.open(o) && o.acao instanceof Actions.Smelt sm && sm.fornalha() != null) s.add(sm.fornalha().asLong());
        return s;
    }

    private int livres(Task t, ServerPlayer p, ItemStack bruto) {
        if (num(t, "so_novas") > 0) return 0;
        Set<Long> oc = ocupadas(0);
        int n = 0;
        for (BlockPos f : Actions.findBlocks(p, Actions.furnaces(), PERTO, 64, null)) if (!oc.contains(f.asLong()) && bot.viver.barrado(p, f) == null && Actions.Smelt.serve(p, f, bruto, 0)) n++;
        return n;
    }

    /** What a furnace and a stone pickaxe are made of. */
    private static int pedras(Map<String, Integer> bag) {
        return bag.getOrDefault(PlanoItens.PEDRA, 0) + bag.getOrDefault("minecraft:cobbled_deepslate", 0);
    }

    private PlanoItens.Estoque estoque(Task t, ServerPlayer p, Map<String, Integer> bag) {
        Map<String, Integer> m = new HashMap<>(), forno = new HashMap<>();
        for (var b : PlanoItens.BRUTO.entrySet()) {
            m.put(b.getKey(), conta(bag, b.getKey()));
            m.put(b.getValue(), conta(bag, b.getValue()));
            forno.put(b.getKey(), lotes(t, b.getKey(), p).values().stream().mapToInt(Integer::intValue).sum());
        }
        for (String c : PlanoItens.COLHIDO) m.put(c, conta(bag, c));
        m.put(PlanoItens.GRAVETO, bag.getOrDefault(PlanoItens.GRAVETO, 0));
        m.put(PlanoItens.TABUA, Requisitos.soTabuas(bag));
        m.put(PlanoItens.TORA, Requisitos.soToras(bag));
        m.put(PlanoItens.PEDRA, pedras(bag));
        m.put(PlanoItens.CARVAO, bag.getOrDefault(brasa(bag), 0));
        int pic = RequisitosJogo.temFerramenta(p, Blocks.IRON_ORE.defaultBlockState()) ? 2 : RequisitosJogo.temFerramenta(p, Blocks.STONE.defaultBlockState()) ? 1 : 0;
        boolean mesa = bag.getOrDefault("minecraft:crafting_table", 0) > 0 || Actions.nearestTable(p, PERTO) != null;
        return new PlanoItens.Estoque(m, forno, pic, mesa, livres(t, p, new ItemStack(net.minecraft.world.item.Items.RAW_IRON)), bag.getOrDefault(FORNALHA, 0),
                lotes(t, null, p).size(), achar(p, PlanoItens.CARVAO, VER) != null, pic < 2 || num(t, "semNova") > 0 ? Integer.MAX_VALUE : RequisitosJogo.usos(p, Blocks.IRON_ORE.defaultBlockState()), perto(p));
    }

    /** How many of it the bag has: any raw meat, and any food ready to eat, go by one name each. */
    private static int conta(Map<String, Integer> bag, String id) {
        if (id.equals(PlanoItens.CARNE)) return Caca.CARNES.stream().mapToInt(c -> bag.getOrDefault(c, 0)).sum();
        if (!id.equals(PlanoItens.COMIDA)) return bag.getOrDefault(id, 0);
        int n = 0;
        for (var e : bag.entrySet()) {
            Item it = Caca.CARNES.contains(e.getKey()) ? null : BuiltInRegistries.ITEM.getOptional(Identifier.parse(e.getKey())).orElse(null);
            if (it != null && BotCompat.nutrition(new ItemStack(it)) > 0 && !BotCompat.harmfulFood(new ItemStack(it))) n += e.getValue();
        }
        return n;
    }

    // ---- From a chest the owner freed

    private static final int BAU_VEZES = 3;

    /** What in a chest would do for this material, best first in no order: the one there is most of is taken. */
    private static List<String> serveNoLugarDe(String mat) {
        List<String> l = new ArrayList<>();
        if (mat.equals(PlanoItens.TORA)) for (Item it : BuiltInRegistries.ITEM) {
            var s = new ItemStack(it);
            if (s.is(net.minecraft.tags.ItemTags.LOGS)) l.add(Inv.id(it));
        } else if (mat.equals(PlanoItens.CARNE)) l.addAll(Caca.CARNES);
        else {
            l.add(mat);
            if (mat.equals(PlanoItens.PEDRA)) l.add("minecraft:cobbled_deepslate");
            if (mat.equals(PlanoItens.CARVAO)) l.add("minecraft:charcoal");
            for (var b : PlanoItens.BRUTO.entrySet()) if (b.getValue().equals(mat)) l.add(b.getKey());
        }
        return l;
    }

    /**
     * Material, a plain tool, a table or a furnace from a chest the owner freed, when that is quicker (sempre: whatever it
     * takes, there is none in sight). Never a piece of the list itself: his own set would pass for the one he asked for.
     */
    private boolean doBau(Task t, ServerPlayer p, String mat, int qtd, boolean sempre) {
        List<String> ids = serveNoLugarDe(mat);
        ids.removeAll(TaskQueueCore.pedidos(t, fila.todas()));
        if (ids.isEmpty() || qtd <= 0) return false;
        var a = Bau.achar(bot, p, ids, c -> num(t, "bau:" + c.asLong() + ":" + mat) < BAU_VEZES);
        if (a == null || !sempre && !PlanoItens.valeBau(Math.sqrt(a.onde().distSqr(p.blockPosition())), mat, Math.min(qtd, a.tem()))) return false;
        String k = "bau:" + a.onde().asLong() + ":" + mat;
        JsonObject arg = args("item", a.item(), "count", Math.min(qtd, a.tem()), "x", a.onde().getX(), "y", a.onde().getY(), "z", a.onde().getZ());
        if (!filha(t, "do_bau", arg, k, PlanoItens.Passo.doBau(mat, qtd))) return false;
        t.putArg(k, num(t, k) + 1);
        return true;
    }

    private Set<String> perto(ServerPlayer p) {
        Set<String> s = new HashSet<>();
        for (var b : PlanoItens.BRUTO.entrySet()) if (PlanoItens.cava(b.getKey()) && aVista(p, b.getValue())) s.add(b.getValue());
        if (!s.isEmpty() && aVista(p, PlanoItens.TORA)) s.add(PlanoItens.TORA);
        return s;
    }

    /** How many of it there are already that a plan made for this task would count. */
    int temPara(Task t, String item, ServerPlayer p) {
        if (!base(item)) {
            Item it = Inv.exactItem(item);
            return it == null ? 0 : p.getInventory().countItem(it);
        }
        Map<String, Integer> bag = fila.livreDaFamilia(t, p, false);
        return item.equals(PlanoItens.TORA) ? Requisitos.soToras(bag) : item.equals(PlanoItens.PEDRA) ? pedras(bag) : item.equals(PlanoItens.CARVAO) ? bag.getOrDefault(brasa(bag), 0) : conta(bag, item);
    }

    /** An open plan that makes this already. */
    boolean aumentavel(Task s, String item) {
        return itens(s) && ler(s).containsKey(item);
    }

    void aumentar(Task s, String item, int mais) {
        Map<String, Integer> m = ler(s);
        m.merge(item, mais, Integer::sum);
        s.putArg("itens", escrever(m));
    }

    /** Coal or charcoal, whichever there is more of: a furnace takes one kind at a time. */
    private static String brasa(Map<String, Integer> bag) {
        return bag.getOrDefault("minecraft:charcoal", 0) > bag.getOrDefault(PlanoItens.CARVAO, 0) ? "minecraft:charcoal" : PlanoItens.CARVAO;
    }

    /** Only where it died twice (Persistencia): the one there, when there is no other. */
    private String soOndeMorreu(ServerPlayer p, String material) {
        if (!fila.insiste().evitaAlgo()) return null;
        if (material.equals(PlanoItens.TORA)) return Arvores.madeira(p, LONGE, c -> bot.viver.barrado(p, c) == null) ? "#minecraft:logs" : null;
        List<Block> l = DE_ONDE.get(material);
        if (l == null) return null; // animals and plants: seen above, wherever they are
        return Actions.findBlocks(p, s -> l.contains(s.getBlock()), LONGE, 400, null).stream().filter(c -> bot.viver.barrado(p, c) == null).findFirst().map(c -> Inv.id(p.level().getBlockState(c).getBlock())).orElse(null);
    }

    private BlockPos achar(ServerPlayer p, String material, int raio) {
        List<Block> l = DE_ONDE.get(material);
        return Actions.findBlocks(p, s -> l.contains(s.getBlock()), raio, fila.insiste().evitaAlgo() ? 400 : 1, null).stream()
                .filter(c -> !fila.insiste().evita(c.getX(), c.getY(), c.getZ())).findFirst().orElse(null);
    }

    // ---- The next step

    /** Makes the plan's next child (and the plan waits for it). True only when the plan is over and may end. */
    boolean proximo(Task t, ServerPlayer p) {
        return itens(t) ? proximoItem(t, p) : proximoLote(t, p);
    }

    private boolean proximoItem(Task t, ServerPlayer p) {
        Map<String, Integer> bag = fila.livreDaFamilia(t, p, false), falta = falta(t, p);
        tentarDeNovo(t, p);
        // A tool or a furnace some other task lacks may be there ready made.
        if (t.argumentos().has("supre")) for (var f : falta.entrySet()) if (!base(f.getKey()) && doBau(t, p, f.getKey(), f.getValue(), false)) return false;
        for (int volta = 0; volta < 12; volta++) {
            // Again each time round: what was just given up on changes the recipes and the pickaxe that will do.
            Map<String, PlanoItens.Receita> rec = new HashMap<>();
            for (String id : falta.keySet()) if (!base(id)) receita(p, id, rec, new HashSet<>(), largados(t));
            PlanoItens.Estoque e = estoque(t, p, bag);
            PlanoItens.Passo x = PlanoItens.proximo(falta, rec, e, largados(t));
            if (repetido(t, x)) continue;
            if (switch (x.tipo()) {
                case MINERAR, CACAR, COLHER, PICARETA -> true;
                case FABRICAR -> x.item().equals(FORNALHA) || x.item().equals(PlanoItens.GRAVETO);
                default -> false;
            } && doBau(t, p, x.item(), x.qtd(), false)) return false;
            switch (x.tipo()) {
                case PRONTO -> {
                    ((Marcador) t.acao).fim = "made everything on the list: " + nomes(ler(t));
                    return true;
                }
                case LARGAR -> largar(t, x.item(), x.por());
                case SEM_JEITO -> {
                    // What is still in the fire may change that.
                    if (!esperar(t)) bloquear(t, x.por() + ". Still missing: " + nomes(falta));
                    return false;
                }
                case ESPERAR -> {
                    if (!esperar(t)) bloquear(t, "the furnace it was waiting for is gone");
                    return false;
                }
                case MINERAR, CACAR, COLHER -> {
                    if (minerar(t, p, x)) return false;
                }
                case PICARETA, FABRICAR -> {
                    if (filha(t, "craft", args("item", x.item(), "count", Math.max(1, x.qtd())), x.item(), x)) return false;
                    desiste(t, x.item(), "could not plan it");
                }
                case FUNDIR -> {
                    if (fundir(t, x, bag, p)) return false;
                    desiste(t, FORNALHA, "could not plan the smelting");
                }
            }
        }
        bloquear(t, "found no next step for " + nomes(falta));
        return false;
    }

    /** The same thing to fetch, as many of it as before, for the third time: what it brings does not count, so no more of it. */
    private boolean repetido(Task t, PlanoItens.Passo x) {
        if (x.tipo() != PlanoItens.Tipo.MINERAR && x.tipo() != PlanoItens.Tipo.PICARETA) return false;
        String este = x.tipo() + " " + x.item() + " " + x.qtd();
        var a = t.argumentos();
        int vezes = a.has("ultimo") && a.get("ultimo").getAsString().equals(este) ? num(t, "iguais") + 1 : 1;
        if (vezes >= FALHAS) {
            t.putArg("iguais", 0);
            t.putArg("ultimo", "");
            desiste(t, x.item(), "fetched " + x.qtd() + " of it " + (FALHAS - 1) + " times and still lacks as many");
            return true;
        }
        t.putArg("ultimo", este);
        t.putArg("iguais", vezes);
        return false;
    }

    private static final Map<String, String> EM_PORTUGUES = new HashMap<>(Map.of(PlanoItens.TORA, "madeira", PlanoItens.PEDRA, "pedra", PlanoItens.CARVAO, "carvão",
            "minecraft:iron_ingot", "ferro", "minecraft:copper_ingot", "cobre", FORNALHA, "fornalha", PlanoItens.COMIDA, "bicho solto para caçar", "minecraft:leather", "vaca solta para o couro",
            "minecraft:feather", "galinha solta para as penas", "minecraft:white_wool", "ovelha branca solta para a lã"));

    static {
        String[][] l = {{"cooked_beef", "vaca solta"}, {"cooked_porkchop", "porco solto"}, {"cooked_mutton", "ovelha solta"}, {"cooked_chicken", "galinha solta"}, {"cooked_rabbit", "coelho solto"},
                {"sugar_cane", "cana solta"}, {"cactus", "cacto solto"}, {"pumpkin", "abóbora solta"}, {"melon_slice", "melancia solta"}, {"brown_mushroom", "cogumelo marrom"}, {"red_mushroom", "cogumelo vermelho"}};
        for (String[] e : l) EM_PORTUGUES.put("minecraft:" + e[0], e[1]);
    }

    /** The one question of a plan that found no way, for the owner. */
    String pergunta(Task t) {
        ServerPlayer p = bot.player();
        String faltam = nomes(p == null ? ler(t) : falta(t, p)).replace('_', ' ');
        String sem = largados(t).stream().map(EM_PORTUGUES::get).filter(java.util.Objects::nonNull).distinct().collect(java.util.stream.Collectors.joining(" nem "));
        return (sem.isEmpty() ? "não sei conseguir sozinho tudo o que falta" : "não achei " + sem + " por aqui") + ". Ainda falta: " + faltam
                + ". Sabe onde tem?";
    }

    static String nomes(Map<String, Integer> m) {
        return m.entrySet().stream().map(e -> e.getValue() + " " + e.getKey().replace("minecraft:", "").replace("#", "")).collect(java.util.stream.Collectors.joining(", "));
    }

    private static JsonObject args(Object... kv) {
        JsonObject a = new JsonObject();
        for (int i = 0; i < kv.length; i += 2) {
            if (kv[i + 1] instanceof Number n) a.addProperty((String) kv[i], n);
            else a.addProperty((String) kv[i], (String) kv[i + 1]);
        }
        return a;
    }

    /** Mines it where it is seen, or goes looking for it, at most 3 times in a row. False when the material was given up. */
    private boolean minerar(Task t, ServerPlayer p, PlanoItens.Passo x) {
        String mat = x.item(), bloco = null;
        boolean madeira = mat.equals(PlanoItens.TORA), bicho = Caca.caca(mat), planta = Caca.SOLTO.containsKey(mat);
        int raio = VER;
        if (bicho && num(t, "evita:" + mat) == 0) {
            int ha = Caca.quantos(bot, p, mat, VER), rende = mat.equals("minecraft:beef") || mat.equals("minecraft:porkchop") || mat.equals(PlanoItens.CARNE) ? 2 : 1;
            if (ha > 0) return filha(t, "attack", args("target", "food", "so_selvagem", mat, "count", Math.max(1, Math.min(Math.min(ha, 8), (x.qtd() + rende - 1) / rende))), mat, x)
                    || desiste(t, mat, "could not plan it");
        } else if (num(t, "evita:" + mat) == 0) for (int r : new int[]{VER, LONGE}) {
            if (madeira) {
                if (Arvores.madeira(p, r, c -> !fila.insiste().evita(c.getX(), c.getY(), c.getZ()))) bloco = "#minecraft:logs";
            } else if (planta) {
                if (planta(p, mat, r)) bloco = Inv.id(Caca.SOLTO.get(mat));
            } else {
                BlockPos c = achar(p, mat, r);
                if (c != null) bloco = Inv.id(p.level().getBlockState(c).getBlock());
            }
            raio = r;
            if (bloco != null) break;
        }
        if (bloco == null && num(t, "evita:" + mat) == 0 && (bloco = soOndeMorreu(p, mat)) != null) {
            raio = LONGE;
            ClaudeCompanion.LOG.info("PLANO_PASSA_ONDE_MORREU tarefa={} material={}", t.id(), mat);
        }
        if (bloco != null) {
            JsonObject a = args("block", bloco, "count", Math.min(256, x.qtd()), "radius", raio);
            if (planta) {
                a.addProperty("so_solto", 1);
                a.addProperty("drop", mat);
            }
            if (filha(t, "mine", a, mat, x)) return true;
            return desiste(t, mat, "could not plan it");
        }
        if (doBau(t, p, mat, x.qtd(), true)) return true; // far, but surer than looking for it
        int vezes = num(t, "explorou:" + mat);
        if (vezes >= EXPLORA || num(t, "naoExplora") > 0) {
            t.putArg("sumiu:" + mat, 1);
            return desiste(t, mat, "looked for it " + vezes + " times and found none");
        }
        String que = madeira ? "#minecraft:logs" : bicho ? "food" : Inv.id(planta ? Caca.SOLTO.get(mat) : DE_ONDE.get(mat).get(0));
        if (!filha(t, "explore", args(bicho ? "so_selvagem" : "por", bicho ? mat : "plano", "looking_for", que, "distance", 128, "direction", Persistencia.RUMOS[(int) ((t.id() + vezes) % 4)]), mat, x)) return desiste(t, mat, "could not go looking for it");
        if (num(t, "avisou:" + mat) == 0) { // the one step that takes minutes: said once
            t.putArg("avisou:" + mat, 1);
            String nome = EM_PORTUGUES.getOrDefault(PlanoItens.BRUTO.entrySet().stream().filter(e -> e.getValue().equals(mat)).map(Map.Entry::getKey).findFirst().orElse(mat), mat);
            bot.say(bot.rec.ownerName + ", não vejo " + nome + " por perto; vou procurar" + (t.argumentos().has("porque") ? ", " + t.argumentos().get("porque").getAsString() : "") + " e volto.");
        }
        t.putArg("explorou:" + mat, vezes + 1);
        t.putArg("ultimo", ""); // looking for it is not fetching it: three tries at that, counted by themselves
        t.putArg("evita:" + mat, 0);
        return true;
    }

    /** Gives it up, by the name the pure side knows it by. Always false. */
    private boolean desiste(Task t, String que, String por) {
        if (que.endsWith("_pickaxe") && num(t, "semNova") == 0 && bot.player() != null && RequisitosJogo.temFerramenta(bot.player(), Blocks.IRON_ORE.defaultBlockState())) {
            t.putArg("semNova", 1); // the one it has still digs: on with that
            return false;
        }
        if (que.equals("minecraft:stone_pickaxe") || que.equals("minecraft:wooden_pickaxe")) {
            // Without it there is no ore; without the first one, no stone either.
            if (que.contains("wooden")) largar(t, PlanoItens.PEDRA, por);
            for (String b : PlanoItens.BRUTO.keySet()) if (PlanoItens.cava(b)) largar(t, b, por);
            if (!ler(t).containsKey(que)) return false;
        }
        String m = que.equals(LENHA) ? FORNALHA : que;
        for (var b : PlanoItens.BRUTO.entrySet()) if (b.getValue().equals(que)) m = b.getKey();
        largar(t, m, por);
        return false;
    }

    private boolean fundir(Task t, PlanoItens.Passo x, Map<String, Integer> bag, ServerPlayer p) {
        String fogo = brasa(bag);
        // Any raw meat: the kind there is most of, a furnace takes one at a time.
        String cru = x.item().equals(PlanoItens.CARNE) ? Caca.CARNES.stream().max(java.util.Comparator.comparingInt(c -> bag.getOrDefault(c, 0))).orElseThrow() : x.item();
        if (!x.por().equals(PlanoItens.CARVAO)) {
            int tabuas = (int) Math.ceil(x.qtd() / PlanoItens.LENHA);
            var fuel = RequisitosJogo.combustivelDoJogo(p.level());
            var maior = bag.entrySet().stream().filter(e -> e.getKey().endsWith("_planks") && fuel.applyAsDouble(e.getKey()) > 0).max(Map.Entry.comparingByValue()).orElse(null);
            if (maior == null || maior.getValue() < tabuas) {
                String tora = bag.entrySet().stream().filter(e -> (e.getKey().endsWith("_log") || e.getKey().endsWith("_stem")) && fuel.applyAsDouble(Requisitos.tabuasDe(e.getKey())) > 0)
                        .max(Map.Entry.comparingByValue()).map(Map.Entry::getKey).orElse(null);
                if (tora != null) return filha(t, "craft", args("item", Requisitos.tabuasDe(tora), "count", tabuas), LENHA, x);
                // Planks of several woods: a furnace takes one kind, so a smaller batch for each.
                int cabe = maior == null ? 0 : (int) (maior.getValue() * PlanoItens.LENHA);
                return cabe > 0 && filha(t, "smelt", args("item", cru, "count", Math.min(cabe, bag.getOrDefault(cru, cabe)), "fuel", maior.getKey(), "lote", 1), x.item(), x);
            }
            fogo = maior.getKey();
        }
        return filha(t, "smelt", args("item", cru, "count", Math.min(x.qtd(), bag.getOrDefault(cru, x.qtd())), "fuel", fogo, "lote", 1), x.item(), x);
    }

    /** Only the furnaces are left: the plan steps back until one of them is done. */
    private boolean esperar(Task t) {
        Task qual = null, guardada = null;
        for (Task f : fila.todas()) {
            if (f == t || !TaskQueue.open(f) || !noForno(f)) continue;
            Task r = raiz(f);
            if (guardado(f)) { // only when there is nothing else left to do for it
                if (r == t) guardada = f;
                continue;
            }
            if (r == t) qual = f;
            else if (qual == null && r == null && itens(t)) qual = f; // a batch from outside, counted as on its way
        }
        if (qual == null && (qual = guardada) == null) return false;
        t.esperaPor = qual.id();
        if (!itens(t)) soEsperando(t);
        fila.persist();
        return true;
    }

    private static final Map<String, String> PORQUE = Map.ofEntries(Map.entry("all the wood at once", "a madeira toda de uma vez: cabos, mesa e lenha"),
            Map.entry("it is right here, before going for wood", "já está aqui, antes de subir para buscar madeira"), Map.entry("everything for it is here", "já tem tudo para fazer"),
            Map.entry("for the stone", "para cavar pedra"), Map.entry("for the ore", "para minerar"), Map.entry("for the stone pickaxe", "para a picareta de pedra"),
            Map.entry("for another stone pickaxe", "para outra picareta de pedra"), Map.entry("all of it at once", "o minério todo de uma vez"), Map.entry("for the pieces", "para as peças da lista"),
            Map.entry("while the furnace works", "enquanto a fornalha trabalha"), Map.entry("fuel", "combustível"), Map.entry("meat for the list", "carne para a lista"),
            Map.entry("from a free chest", "está num baú que você liberou"));

    /** Why this step was put in, for the panel. */
    private static String porque(PlanoItens.Passo x) {
        if (x == null) return "fundição dividida em várias fornalhas";
        if (x.tipo() == PlanoItens.Tipo.FUNDIR) return "para as barras da lista, " + x.fornalhas() + (x.fornalhas() == 1 ? " fornalha" : " fornalhas") + " ao mesmo tempo";
        if (x.por().startsWith("the pickaxe has")) return "a picareta acaba antes do minério";
        if (x.por().startsWith("furnaces for") || x.por().startsWith("stone for the furnaces")) return "fornalhas para fundir";
        return PORQUE.getOrDefault(x.por(), x.por());
    }

    private boolean filha(Task t, String tipo, JsonObject a, String para, PlanoItens.Passo x) {
        a.addProperty("para", para);
        a.addProperty("porque", porque(x));
        Action act = BotTools.actionForTask(bot, tipo, a);
        if (act == null) return false;
        Task f = fila.criarFilha(t, tipo, a, act);
        t.esperaPor = f.id();
        t.putArg("passos", num(t, "passos") + 1);
        ClaudeCompanion.LOG.info("PLANO_PASSO tarefa={} cria=#{} passo={} {} {} motivo={}", t.id(), f.id(), tipo, a.has("count") ? a.get("count").getAsInt() : 1,
                para.replace("minecraft:", ""), x == null ? "fundicao dividida" : x.fornalhas() > 0 ? "de " + x.fornalhas() + " fornalhas" : x.por());
        fila.persist();
        return true;
    }

    // ---- What became of a child

    /** ganho: what a mine child brought. Called when a child of the plan is over, however it ended. */
    void acabou(Task t, Task f, boolean falhou, int ganho) {
        // Another furnace being done is news for a plan that only waits; a step under way is not cut short.
        Task espera = fila.byId(t.esperaPor());
        if (espera == null || espera == f || noForno(espera)) t.esperaPor = 0;
        String para = f.argumentos().has("para") ? f.argumentos().get("para").getAsString() : f.tipo();
        if (f.tipo().equals("smelt") && !itens(t)) t.feito += f.feito;
        if (f.tipo().equals("do_bau")) {
            if (falhou) t.putArg(para, BAU_VEZES); // not that chest again, for this
            return;
        }
        if (f.tipo().equals("explore")) return; // counted when it was sent
        boolean avancou = f.tipo().equals("mine") ? ganho > 0 : f.tipo().equals("smelt") ? f.feito > 0 : !falhou;
        if (avancou) {
            if (num(t, "falhou:" + para) > 0) t.putArg("falhou:" + para, 0);
            if (num(t, "explorou:" + para) > 0) t.putArg("explorou:" + para, 0);
            if (f.tipo().equals("smelt") || ler(t).containsKey(para) || PlanoItens.BRUTO.containsValue(para)) t.putArg("passos", 0);
        } else {
            int n = num(t, "falhou:" + para) + 1;
            t.putArg("falhou:" + para, n);
            ClaudeCompanion.LOG.info("PLANO_FALHOU tarefa={} filha=#{} {} vez={} motivo={}", t.id(), f.id(), para, n, f.motivo());
            // An empty furnace it cannot get to (or that is not for it) would be chosen again and again: from now on, its own.
            if (f.tipo().equals("smelt")) t.putArg("so_novas", 1);
            // Seen but not to be had: look somewhere else next time.
            if (f.tipo().equals("mine")) t.putArg("evita:" + para, 1);
            if (n >= FALHAS) desiste(t, f.tipo().equals("smelt") ? FORNALHA : para, "failed " + n + " times: " + f.motivo());
        }
        if (num(t, "passos") > PASSOS) bloquear(t, "went through " + PASSOS + " steps without getting any closer");
    }

    /** The plan found no way, and its open children end: Persistencia takes it from here (a doubt, or back to the AI). */
    void bloquear(Task t, String por) {
        por += encerrarFilhas(t, por);
        t.estado(Task.State.BLOQUEADA);
        t.motivo(por);
        t.esperaPor = 0;
        ClaudeCompanion.LOG.info("TAREFA_BLOQUEADA #{} {} motivo={}", t.id(), t.tipo(), por);
        fila.persist();
    }

    /** Its children end with it. A batch in a furnace stays there: says where. */
    String encerrarFilhas(Task t, String por) {
        List<String> onde = new ArrayList<>();
        for (Task f : familia(t)) {
            if (noForno(f)) onde.add(Actions.fmt(((Actions.Smelt) f.acao).fornalha()));
            fila.largarSeAtiva(f);
            f.estado(Task.State.BLOQUEADA);
            f.motivo(por);
            f.segurar(false);
            f.esperaPor = 0;
            f.esperaForno = false;
        }
        if (onde.isEmpty()) return "";
        ClaudeCompanion.LOG.info("PLANO_DEIXOU tarefa={} fornalhas={}", t.id(), onde);
        return ". Something of it is still in the furnace at " + String.join(", ", onde);
    }

    /** It died: the step it was at counted on items that are gone, so it ends here; the plan and its lit furnaces go on. */
    void morreu(String por) {
        boolean mudou = false;
        for (Task t : List.copyOf(fila.todas())) {
            if (!ehPlano(t) || !TaskQueue.open(t)) continue;
            mudou = true;
            for (Task f : familia(t)) {
                if (!noForno(f) && !f.argumentos().has("forno")) f.estado(Task.State.BLOQUEADA);
                f.motivo(por);
            }
            t.esperaPor = 0;
            t.motivo(por);
            for (String k : t.argumentos().keySet()) if (k.equals("passos") || k.startsWith("falhou:")) t.putArg(k, 0);
        }
        if (mudou) fila.persist();
    }

    // ---- A big smelt over several furnaces

    private record Fogo(String id, int tem, double rende) {}

    /** The fuel for it: the kind asked for, else coal, else the planks or logs there are most of; never the item itself. */
    private Fogo fogo(Task t, Map<String, Integer> bag, String in, ServerPlayer p) {
        var a = t.argumentos();
        var fuel = RequisitosJogo.combustivelDoJogo(p.level());
        var pedido = a.has("fuel") && !a.get("fuel").getAsString().isEmpty() ? Inv.itemFilter(a.get("fuel").getAsString()) : null;
        Fogo melhor = null;
        for (var e : bag.entrySet()) {
            String k = e.getKey();
            double r = fuel.applyAsDouble(k);
            if (k.equals(in) || r <= 0) continue;
            boolean serve = pedido != null ? pedido.test(new ItemStack(BuiltInRegistries.ITEM.getValue(Identifier.parse(k))))
                    : k.equals(PlanoItens.CARVAO) || k.equals("minecraft:charcoal") || k.endsWith("_planks") || k.endsWith("_log") || k.endsWith("_stem");
            if (!serve) continue;
            boolean brasa = r >= PlanoItens.BRASA, era = melhor != null && melhor.rende() >= PlanoItens.BRASA;
            if (melhor == null || brasa && !era || brasa == era && r * e.getValue() > melhor.rende() * melhor.tem()) melhor = new Fogo(k, e.getValue(), r);
        }
        return melhor;
    }

    /** Asked when a smelt task is accepted: from now on it is a plan when two furnaces or more end sooner than one. */
    boolean dividir(Task t, ServerPlayer p) {
        var a = t.argumentos();
        if (!t.tipo().equals("smelt") || t.pai() != 0 || a.has("owner_furnace") || p == null || !a.has("item") || a.has("lote") || a.has("opcional") || a.has("forno")
                || a.has("collect_only") && a.get("collect_only").getAsBoolean()) return false;
        int slot = Inv.find(p, Inv.itemFilter(a.get("item").getAsString()));
        if (slot < 0) return false;
        ItemStack bruto = p.getInventory().getItem(slot).copyWithCount(1);
        String in = Inv.id(bruto.getItem());
        Map<String, Integer> bag = fila.livreDaFamilia(t, p, true);
        int tem = Inv.count(p, s -> s.is(bruto.getItem())), n = Math.min(tem, a.has("count") ? a.get("count").getAsInt() : 64);
        Fogo f = fogo(t, bag, in, p);
        if (n < 2 || f == null || PlanoItens.fogo(n, 1, f.rende()) > f.tem()) return false; // short of fuel: smelts what it covers and says so, as always
        int k = PlanoItens.fornalhas(n, livres(t, p, bruto), bag.getOrDefault(FORNALHA, 0), pedras(bag), false, f.tem(), f.rende(), 0);
        if (k < 2) return false;
        t.putArg("dividir", 1);
        t.putArg("item", in);
        t.putArg("count", n);
        t.acao = new Marcador();
        ClaudeCompanion.LOG.info("FUNDICAO_DIVIDIDA tarefa={} itens={} fornalhas={} combustivel={}", t.id(), n, k, f.id());
        return true;
    }

    private boolean proximoLote(Task t, ServerPlayer p) {
        String in = t.argumentos().get("item").getAsString();
        int noFogo = 0, acesas = 0, quer = num(t, "count");
        for (Task f : familia(t)) if (noForno(f)) {
            noFogo += f.feitoTotal() + ((Actions.Smelt) f.acao).falta(); // what it already took out goes to the total only at its end
            acesas++;
        }
        Map<String, Integer> bag = fila.livreDaFamilia(t, p, true);
        // Its own material is not "of another task", even when that task is itself.
        int n = Math.min(quer - t.feito - noFogo, Inv.summary(p).getOrDefault(in, 0));
        Fogo f = fogo(t, bag, in, p);
        if (f != null) n = Math.min(n, (int) (f.tem() * f.rende()));
        if (n > 0 && f != null && acesas < PlanoItens.FORNALHAS && !largados(t).contains(FORNALHA)) {
            ItemStack bruto = new ItemStack(BuiltInRegistries.ITEM.getValue(Identifier.parse(in)));
            int vagas = livres(t, p, bruto), tem = vagas + bag.getOrDefault(FORNALHA, 0), pedra = pedras(bag);
            int k = PlanoItens.fornalhas(n, vagas, bag.getOrDefault(FORNALHA, 0), pedra, false, f.tem(), f.rende(), acesas);
            if (tem > 0) {
                if (filha(t, "smelt", args("item", in, "count", Math.min(PlanoItens.LOTE, (n + k - 1) / k), "fuel", f.id(), "lote", 1), in, null)) return false;
            } else if (pedra >= 8 && filha(t, "craft", args("item", FORNALHA, "count", Math.max(1, Math.min(k, pedra / 8))), FORNALHA, null)) return false;
        }
        if (noFogo > 0 && esperar(t)) return false;
        ((Marcador) t.acao).fim = "smelted and collected " + t.feito + " of " + quer + (t.feito < quer ? " (no more of it, no fuel or no furnace for the rest)" : "") + ", in several furnaces";
        return true;
    }

    // ---- The AI, once for each wait

    private final Set<Long> avisados = new HashSet<>();

    /** Nothing to do but wait for this furnace, with a goal that may need more: the AI is asked once for the whole list. */
    void soEsperando(Task smelt) {
        // After "pare", or with only the owner's newest order running, the goal stays stopped.
        if (fila.paused() || !bot.rec.goalActive || bot.rec.goal.isBlank() || fila.todas().stream().anyMatch(o -> itens(o) && TaskQueue.open(o)) || !avisados.add(smelt.id())) return;
        ClaudeCompanion.LOG.info("ESPERA_CHAMA_IA tarefa={} so resta a fornalha: pede a lista do objetivo", smelt.id());
        bot.session.urgent("Task #" + smelt.id() + (guardado(smelt) ? " waits in a furnace near where I died; I go back for it by myself when I am armed and protected, and have nothing else to do. "
                : " is cooking and I am standing next to the furnace with nothing else to do; it collects by itself. ")
                + "If the goal still needs items, hand over all of them now in one get_items call, or one other useful task. Do not ask for this smelting again.", smelt.solicitante());
    }

    /** Things the bot handed to its owner count as made. */
    void deu(Map<String, Integer> antes, Map<String, Integer> depois) {
        for (Task t : fila.todas()) if (TaskQueue.open(t)) for (String id : ler(t).keySet()) {
            int saiu = antes.getOrDefault(id, 0) - depois.getOrDefault(id, 0);
            if (saiu > 0) t.putArg("dado:" + id, num(t, "dado:" + id) + saiu);
        }
    }
}
