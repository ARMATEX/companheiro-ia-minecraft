package com.kxinha.claudecompanion.bot;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.google.gson.JsonObject;


/**
 * the mod works out what the goal needs (ingot <- raw iron <- ore + stone pickaxe; smelting <- furnace +
 * fuel for N) and tells the AI what is already met and what is missing, so it does not go looking for wood with a
 * pickaxe and a furnace in hand. Pure parts (parse, fuel, evaluate, helps) are tested in teste/unit.
 */
public final class Requisitos {
    private Requisitos() {}

    /** What the goal asks for, when the mod understands it. */
    public record Objetivo(String item, int qtd) {}

    /** What the world and the backpack look like for that goal. */
    public record Mundo(Map<String, Integer> mochila, boolean picaretaPedra, boolean picaretaQualquer, String picareta,
                        boolean fornalhaNaMochila, boolean fornalhaPerto, int minerioPerto, int dMin, int dMax, int pedraPerto,
                        int fornalhaEntrada, int fornalhaSaida, boolean fornalhaAcesa, double fornalhaCombustivel,
                        java.util.function.ToDoubleFunction<String> fuel) {
        public Mundo(Map<String, Integer> mochila, boolean picaretaPedra, boolean picaretaQualquer, String picareta, boolean fornalhaNaMochila,
                     boolean fornalhaPerto, int minerioPerto, int dMin, int dMax, int pedraPerto, int fornalhaEntrada, int fornalhaSaida,
                     boolean fornalhaAcesa, double fornalhaCombustivel) {
            this(mochila, picaretaPedra, picaretaQualquer, picareta, fornalhaNaMochila, fornalhaPerto, minerioPerto, dMin, dMax, pedraPerto,
                    fornalhaEntrada, fornalhaSaida, fornalhaAcesa, fornalhaCombustivel, Requisitos::porItem);
        }
        /** Without a furnace in use (tests and goals that do not smelt). */
        public Mundo(Map<String, Integer> mochila, boolean picaretaPedra, boolean picaretaQualquer, String picareta, boolean fornalhaNaMochila,
                     boolean fornalhaPerto, int minerioPerto, int dMin, int dMax, int pedraPerto) {
            this(mochila, picaretaPedra, picaretaQualquer, picareta, fornalhaNaMochila, fornalhaPerto, minerioPerto, dMin, dMax, pedraPerto, 0, 0, false, 0,
                    Requisitos::porItem);
        }
    }

    public record Avaliacao(String linha, Set<String> abertos) {}

    private static final Pattern NUM = Pattern.compile("(\\d+)");

    /** Things made of the material: a goal that names one is about that, not about "1 iron". */
    private static final Set<String> FABRICADO = Set.of("picareta", "picaretas", "machado", "machados", "pá", "pás", "enxada", "enxadas", "espada", "espadas",
            "capacete", "capacetes", "elmo", "peitoral", "calça", "calças", "calca", "calcas", "bota", "botas", "armadura", "armaduras", "ferramenta", "ferramentas",
            "conjunto", "equipamento", "equipamentos", "balde", "baldes", "escudo", "tesoura", "isqueiro", "bigorna", "trilho", "trilhos", "funil", "pickaxe", "pickaxes",
            "axe", "axes", "shovel", "shovels", "hoe", "hoes", "sword", "swords", "helmet", "chestplate", "leggings", "boots", "armor", "armour", "tool", "tools", "gear",
            "set", "bucket", "buckets", "shield", "shears", "anvil", "rail", "rails", "hopper", "hoppers", "bloco", "blocos",
            "block", "blocks", "porta", "portas", "door", "doors", "grade", "grades", "bars", "alçapão", "trapdoor", "corrente", "lanterna", "carrinho", "minecart");

    private static boolean pedeFabricado(String g) {
        for (String t : g.split("[^\\p{L}]+")) if (FABRICADO.contains(t)) return true;
        return false;
    }

    /** "pegue 8 ferros e funda" -> 8 iron_ingot. Null when the goal is not one of the modelled ones. Pure. */
    public static Objetivo interpretar(String goal) {
        if (goal == null || goal.isBlank()) return null;
        String g = goal.toLowerCase(Locale.ROOT);
        if (pedeFabricado(g)) return null;
        Matcher m = NUM.matcher(g);
        int n = m.find() ? Math.max(1, Math.min(4096, Integer.parseInt(m.group(1)))) : 1;
        boolean ferro = g.contains("ferro") || g.contains("iron");
        boolean fundir = g.contains("fund") || g.contains("smelt") || g.contains("lingote") || g.contains("ingot") || g.contains("barra");
        if (ferro && fundir) return new Objetivo("minecraft:iron_ingot", n);
        if (ferro) return new Objetivo("minecraft:raw_iron", n);
        if (g.contains("pedregulho") || g.contains("cobble") || g.contains("pedra") || g.contains("stone")) return new Objetivo("minecraft:cobblestone", n);
        return null;
    }

    /** Items a furnace can smelt with what is in the backpack (coal 8, planks/logs 1.5, sticks 0.5...). Pure. */
    public static double combustivel(Map<String, Integer> mochila) {
        return combustivel(mochila, Requisitos::porItem);
    }

    /** Same with a fuel table: items smelted per item (the game's fuelValues in play, a stand-in in tests). Pure. */
    public static double combustivel(Map<String, Integer> mochila, java.util.function.ToDoubleFunction<String> fuel) {
        double u = 0;
        for (var e : mochila.entrySet()) u += e.getValue() * fuel.applyAsDouble(e.getKey());
        return u;
    }


    /** Stand-in for the game's table in pure tests: Nether stems, hyphae and planks do not burn. */
    static double porItem(String id) {
        if (id.contains("crimson") || id.contains("warped")) return 0;
        if (id.equals("minecraft:coal") || id.equals("minecraft:charcoal")) return 8;
        if (id.equals("minecraft:coal_block")) return 80;
        if (id.equals("minecraft:lava_bucket")) return 100;
        if (id.equals("minecraft:blaze_rod")) return 12;
        if (id.equals("minecraft:stick")) return 0.5;
        if (id.endsWith("_planks") || id.endsWith("_log") || id.endsWith("_wood") || id.endsWith("_stem")) return 1.5;
        return 0;
    }

    private static String fmt(double d) {
        return d == Math.floor(d) ? String.valueOf((long) d) : String.format(Locale.ROOT, "%.1f", d);
    }

    /** The summary line for the AI and the open requirements the next task should help. Pure. */
    public static Avaliacao avaliar(Objetivo o, Mundo w) {
        Set<String> abertos = new LinkedHashSet<>();
        List<String> ok = new ArrayList<>(), falta = new ArrayList<>();
        Map<String, Integer> bag = w.mochila();
        boolean lingote = o.item().equals("minecraft:iron_ingot");
        // What is already in the furnace counts: ingots ready, raw iron cooking, its fuel (the batch it carries).
        int tem = bag.getOrDefault(o.item(), 0) + (lingote ? w.fornalhaSaida() : 0);
        String nome = o.item().replace("minecraft:", "");
        if (tem >= o.qtd()) {
            return new Avaliacao("Requirements for " + o.qtd() + " " + nome + ": done, " + tem + " in the backpack.", abertos);
        }
        int resto = o.qtd() - tem;
        switch (o.item()) {
            case "minecraft:iron_ingot" -> {
                int rawBag = bag.getOrDefault("minecraft:raw_iron", 0);
                int raw = rawBag + w.fornalhaEntrada();
                int minerar = Math.max(0, resto - raw);
                int coberto = w.fornalhaAcesa() || w.fornalhaCombustivel() > 0 ? w.fornalhaEntrada() : 0;
                if (minerar > 0) {
                    if (w.picaretaPedra()) ok.add("pickaxe ok (" + w.picareta() + ")");
                    else {
                        falta.add("a stone pickaxe or better (iron ore drops nothing without it)");
                        abertos.add("pickaxe");
                    }
                }
                if (w.fornalhaNaMochila() || w.fornalhaPerto()) ok.add("furnace ok (" + (w.fornalhaPerto() ? "nearby" : "in the backpack") + ")");
                else {
                    falta.add("a furnace (8 cobblestone at a crafting table)");
                    abertos.add("furnace");
                }
                double fuel = combustivel(bag, w.fuel()) + w.fornalhaCombustivel();
                int precisaFuel = resto - coberto;
                if (fuel >= precisaFuel) ok.add("fuel ok for " + fmt(fuel + coberto) + " items" + (coberto > 0 ? " (" + coberto + " already burning in the furnace)" : ""));
                else {
                    falta.add("fuel for " + fmt(precisaFuel - fuel) + " more items (has fuel for " + fmt(fuel + coberto) + ")");
                    abertos.add("fuel");
                }
                if (minerar > 0) {
                    falta.add(minerar + " raw_iron (" + minerio(w) + ")");
                    abertos.add("raw_iron");
                } else ok.add("raw_iron ok (" + raw + ")");
                abertos.add("smelt");
                if (w.fornalhaEntrada() > 0 && coberto > 0) falta.add(w.fornalhaEntrada() + " raw_iron cooking in the furnace (collect them with smelt, stay near)"
                        + (resto > w.fornalhaEntrada() ? ", then smelt " + (resto - w.fornalhaEntrada()) + " more" : ""));
                else falta.add("smelt " + resto + " raw_iron");
            }
            case "minecraft:raw_iron" -> {
                if (w.picaretaPedra()) ok.add("pickaxe ok (" + w.picareta() + ")");
                else {
                    falta.add("a stone pickaxe or better");
                    abertos.add("pickaxe");
                }
                falta.add(resto + " raw_iron (" + minerio(w) + ")");
                abertos.add("raw_iron");
            }
            case "minecraft:cobblestone" -> {
                if (w.picaretaQualquer()) ok.add("pickaxe ok (" + w.picareta() + ")");
                else {
                    falta.add("any pickaxe (stone drops nothing by hand)");
                    abertos.add("pickaxe");
                }
                falta.add(resto + " cobblestone (" + (w.pedraPerto() > 0 ? "stone within 24 blocks" : "no stone within 24 blocks") + ")");
                abertos.add("cobblestone");
            }
            default -> {
                return null;
            }
        }
        String linha = "Requirements for " + o.qtd() + " " + nome + " (the mod checked them): " + (ok.isEmpty() ? "" : String.join(", ", ok) + "; ")
                + "missing: " + String.join(", ", falta) + ".";
        return new Avaliacao(linha, abertos);
    }

    private static String minerio(Mundo w) {
        if (w.minerioPerto() <= 0) return "no iron_ore within 24 blocks, look underground or in caves";
        return w.minerioPerto() + " iron_ore at " + w.dMin() + (w.dMax() != w.dMin() ? "-" + w.dMax() : "") + " blocks, mine them";
    }

    /**
     * Does this proposed task help an open requirement? Only judged for kinds the model covers; anything else passes.
     * Pure.
     */
    public static boolean ajuda(String tipo, JsonObject args, Set<String> abertos, Mundo w) {
        if (abertos.isEmpty()) return true;
        String alvo = (args.has("block") ? args.get("block").getAsString() : args.has("looking_for") ? args.get("looking_for").getAsString()
                : args.has("item") ? args.get("item").getAsString() : "").toLowerCase(Locale.ROOT);
        boolean madeira = alvo.contains("log") || alvo.contains("wood") || alvo.contains("plank") || alvo.contains("stem");
        boolean precisaMadeira = abertos.contains("pickaxe") || abertos.contains("fuel");
        switch (tipo) {
            case "mine" -> {
                if (alvo.contains("iron_ore") || alvo.contains("ores/iron")) return abertos.contains("raw_iron");
                if (alvo.contains("stone") || alvo.contains("cobble")) return abertos.contains("cobblestone") || abertos.contains("furnace") || abertos.contains("pickaxe");
                if (alvo.contains("coal")) return abertos.contains("fuel");
                if (madeira) return precisaMadeira;
                return false;
            }
            case "explore" -> {
                if (alvo.contains("iron")) return abertos.contains("raw_iron") && w.minerioPerto() == 0;
                if (madeira) return precisaMadeira;
                return false;
            }
            case "smelt" -> {
                return abertos.contains("smelt");
            }
            case "craft" -> {
                return abertos.contains("pickaxe") || abertos.contains("furnace") || abertos.contains("fuel");
            }
            default -> {
                return true;
            }
        }
    }


    // ---- Tool requirements of a task

    public static final List<String> PICARETAS = List.of("minecraft:wooden_pickaxe", "minecraft:stone_pickaxe", "minecraft:iron_pickaxe", "minecraft:diamond_pickaxe");
    static final int PROFUNDIDADE_MAX = 8;

    /** One step of a plan: a task kind and its arguments. */
    public record Passo(String tipo, String item, int qtd) {}

    /** Steps in order, or why it cannot be done. */
    public record Plano(List<Passo> passos, String impossivel) {
        public boolean ok() { return impossivel == null; }
    }

    /**
     * Single rule (Claude Code decision, Forja's fact): a wooden pickaxe from scratch = table 4 planks + sticks 2 +
     * head 3 = 9 planks = 3 logs; 5 when a table is in the backpack or already placed in reach; sticks already
     * there take off 2. Logs still to fetch = ceil(max(0, needed - planks - 4 x logs) / 4). Pure; the calculator
     * (calc/) calls this same function.
     */
    public static int torasFaltantesParaPicareta(int tabuas, int toras, int gravetos, boolean mesa) {
        int precisa = (mesa ? 5 : 9) - (gravetos >= 2 ? 2 : 0);
        return (int) Math.ceil(Math.max(0, precisa - tabuas - 4 * toras) / 4.0);
    }

    static int soTabuas(Map<String, Integer> bag) {
        int n = 0;
        for (var e : bag.entrySet()) if (e.getKey().endsWith("_planks")) n += e.getValue();
        return n;
    }

    static int soToras(Map<String, Integer> bag) {
        int n = 0;
        for (var e : bag.entrySet()) if (e.getKey().endsWith("_log") || e.getKey().endsWith("_stem")) n += e.getValue();
        return n;
    }

    static int planks(Map<String, Integer> bag) {
        int n = 0;
        for (var e : bag.entrySet()) {
            if (e.getKey().endsWith("_planks")) n += e.getValue();
            else if (e.getKey().endsWith("_log") || e.getKey().endsWith("_stem")) n += 4 * e.getValue();
        }
        return n;
    }

    /**
     * How to get the pickaxe "precisa" from this backpack: wooden from wood (8 planks with the table), stone from 3
     * cobblestone, which needs a wooden pickaxe and stone nearby. Cycles and depth over 8 end the plan. Pure.
     */
    public static Plano planoPicareta(String precisa, Map<String, Integer> bag, boolean madeiraPerto, boolean pedraPerto) {
        return planoPicareta(precisa, bag, madeiraPerto, pedraPerto, false);
    }

    /** mesaPerto: a crafting table already placed in reach (one in the backpack is seen in bag). */
    public static Plano planoPicareta(String precisa, Map<String, Integer> bag, boolean madeiraPerto, boolean pedraPerto, boolean mesaPerto) {
        List<Passo> out = new ArrayList<>();
        String r = planejar(precisa, new java.util.HashMap<>(bag), madeiraPerto, pedraPerto, mesaPerto, out, new ArrayList<>(), 1);
        return new Plano(out, r);
    }

    private static String planejar(String item, Map<String, Integer> bag, boolean madeira, boolean pedra, boolean mesaPerto, List<Passo> out,
                                   List<String> cadeia, int prof) {
        if (cadeia.contains(item)) return "circular requirement: " + String.join(" -> ", cadeia) + " -> " + item;
        if (prof > PROFUNDIDADE_MAX) return "requirement chain deeper than " + PROFUNDIDADE_MAX + " (" + String.join(" -> ", cadeia) + ")";
        cadeia.add(item);
        try {
            switch (item) {
                case "minecraft:wooden_pickaxe" -> {
                    boolean mesa = mesaPerto || bag.getOrDefault("minecraft:crafting_table", 0) > 0;
                    int faltam = torasFaltantesParaPicareta(soTabuas(bag), soToras(bag), bag.getOrDefault("minecraft:stick", 0), mesa);
                    if (faltam > 0) {
                        if (!madeira) return "no pickaxe and no wood nearby (needs " + faltam + " more log" + (faltam > 1 ? "s" : "") + ")";
                        out.add(new Passo("mine", "#minecraft:logs", faltam));
                        bag.merge("minecraft:oak_log", faltam, Integer::sum);
                    }
                    out.add(new Passo("craft", item, 1));
                    bag.put(item, 1);
                    return null;
                }
                case "minecraft:stone_pickaxe" -> {
                    if (bag.getOrDefault("minecraft:cobblestone", 0) < 3) {
                        String r = planejar("minecraft:cobblestone", bag, madeira, pedra, mesaPerto, out, cadeia, prof + 1);
                        if (r != null) return r;
                    }
                    if (planks(bag) < 6 && !madeira) return "no wood for the sticks and the table";
                    out.add(new Passo("craft", item, 1));
                    return null;
                }
                case "minecraft:cobblestone" -> {
                    if (!pedra) return "no stone nearby for cobblestone";
                    if (!temPicarecaMadeiraOuMelhor(bag)) {
                        String r = planejar("minecraft:wooden_pickaxe", bag, madeira, pedra, mesaPerto, out, cadeia, prof + 1);
                        if (r != null) return r;
                    }
                    // 1 extra: the bot also climbs on cobblestone (pillar), and a drop can be lost (case 3).
                    int falta = 3 - bag.getOrDefault("minecraft:cobblestone", 0);
                    out.add(new Passo("mine", "minecraft:stone", falta + 1));
                    bag.merge("minecraft:cobblestone", falta + 1, Integer::sum);
                    return null;
                }
                default -> {
                    return "do not know how to get " + item;
                }
            }
        } finally {
            cadeia.remove(cadeia.size() - 1);
        }
    }

    private static boolean temPicarecaMadeiraOuMelhor(Map<String, Integer> bag) {
        for (String id : PICARETAS) if (bag.getOrDefault(id, 0) > 0) return true;
        return false;
    }



    // ---- fuel for a smelt task, decided before any ore goes in

    /** What to do about fuel: craft planks from logs first (4 planks = 6 items, a log burnt = 1.5), how much it covers. */
    public record Combustivel(int tabuasDeToras, double cobre, double falta) {}

    /** Fuel for n items from this backpack, turning logs into planks when that is needed. Pure. */
    public static Combustivel combustivelPara(int n, Map<String, Integer> bag) {
        return combustivelPara(n, bag, Requisitos::porItem);
    }

    /** Planks a log makes (oak_log -> oak_planks). Pure. */
    static String tabuasDe(String log) {
        return log.replace("stripped_", "").replace("_log", "_planks").replace("_stem", "_planks");
    }

    /**
     * Fuel for n items, turning logs into planks only when that helps (planks that burn: 4 x their value against the
     * log burnt as it is), by the given fuel table. Pure.
     */
    public static Combustivel combustivelPara(int n, Map<String, Integer> bag, java.util.function.ToDoubleFunction<String> fuel) {
        double direto = combustivel(bag, fuel);
        if (direto >= n) return new Combustivel(0, direto, 0);
        int usar = 0;
        double cobre = direto;
        for (var e : bag.entrySet()) {
            String k = e.getKey();
            if (!k.endsWith("_log") && !k.endsWith("_stem")) continue;
            double ganho = 4 * fuel.applyAsDouble(tabuasDe(k)) - fuel.applyAsDouble(k);
            for (int i = 0; i < e.getValue() && cobre < n && ganho > 0; i++) {
                usar++;
                cobre += ganho;
            }
        }
        return new Combustivel(usar * 4, cobre, Math.max(0, n - cobre));
    }



    /** What a furnace makes from this input, for the common cases (null when unknown: not judged). Pure. */
    public static String produto(String entrada) {
        return switch (entrada) {
            case "minecraft:raw_iron", "minecraft:iron_ore", "minecraft:deepslate_iron_ore" -> "minecraft:iron_ingot";
            case "minecraft:raw_gold", "minecraft:gold_ore" -> "minecraft:gold_ingot";
            case "minecraft:raw_copper", "minecraft:copper_ore" -> "minecraft:copper_ingot";
            case "minecraft:cobblestone" -> "minecraft:stone";
            case "minecraft:sand" -> "minecraft:glass";
            default -> null;
        };
    }

    // ---- any requirement chain, with the same cycle and depth-8 rules

    /**
     * Orders what to get for item from a "needs" map (item -> what it needs), skipping what is already there.
     * A repeated item in the chain is a circular requirement; more than 8 levels stops and asks. Pure.
     */
    public static Plano cadeia(String item, Map<String, List<String>> precisa, Set<String> tem) {
        List<Passo> out = new ArrayList<>();
        String r = cadeia0(item, precisa, tem, out, new ArrayList<>());
        return new Plano(out, r);
    }

    private static String cadeia0(String item, Map<String, List<String>> precisa, Set<String> tem, List<Passo> out, List<String> pilha) {
        if (tem.contains(item)) return null;
        if (pilha.contains(item)) return "circular requirement: " + String.join(" -> ", pilha) + " -> " + item;
        if (pilha.size() >= PROFUNDIDADE_MAX) return "requirement chain deeper than " + PROFUNDIDADE_MAX + " (" + String.join(" -> ", pilha) + " -> " + item + "), asking";
        pilha.add(item);
        try {
            for (String dep : precisa.getOrDefault(item, List.of())) {
                String r = cadeia0(dep, precisa, tem, out, pilha);
                if (r != null) return r;
            }
            out.add(new Passo("obter", item, 1));
            return null;
        } finally {
            pilha.remove(pilha.size() - 1);
        }
    }

    // ---- materials of a craft task (planks-based recipes), for reservations

    /** Planks a craft of count items takes, counting sticks as half a plank each (2 planks -> 4 sticks). Pure. */
    public static int tabuasParaFabricar(String item, int count) {
        return switch (item.replace("minecraft:", "")) {
            case "crafting_table" -> 4 * count;
            case "stick" -> 2 * (int) Math.ceil(count / 4.0);
            case "chest" -> 8 * count;
            case "wooden_pickaxe", "wooden_axe" -> 5 * count;
            case "wooden_shovel" -> 3 * count;
            case "wooden_sword", "wooden_hoe" -> 3 * count;
            default -> 0;
        };
    }
}
