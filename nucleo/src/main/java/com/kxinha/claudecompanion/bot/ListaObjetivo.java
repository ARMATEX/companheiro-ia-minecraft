package com.kxinha.claudecompanion.bot;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * The owner's goal as a list of finished items, read once from his own words. Only when every word is understood:
 * with one it does not know ("sem", "ou", "até"... never are filler) it answers null and the AI makes the list. Pure.
 */
public final class ListaObjetivo {
    private ListaObjetivo() {}

    private static final String ARMADURA = "armadura", FERRAMENTAS = "ferramentas", SET = "set", BARRA = "barra", GRADE = "grade";
    private static final List<String> PECAS_ARMADURA = List.of("helmet", "chestplate", "leggings", "boots"),
            PECAS_FERRAMENTA = List.of("pickaxe", "sword", "axe", "shovel", "hoe");

    private static final Map<String, String> PECA = new LinkedHashMap<>(), MATERIAL = new LinkedHashMap<>();
    /** One word for several, or for one: no number needed. */
    private static final Set<String> SEM_PLURAL = Set.of("calca", "calcas", "perneiras", "bota", "botas", "leggings", "boots", "shears", "tesoura", "tools", "ferramentas", "armor", "armour");
    private static final Set<String> PLURAL = Set.of("capacetes", "elmos", "peitorais", "espadas", "picaretas", "machados", "pas", "enxadas", "helmets", "chestplates", "swords", "pickaxes", "axes",
            "shovels", "hoes", "baldes", "buckets", "tesouras", "escudos", "shields", "tochas", "torches", "fornalhas", "furnaces", "baus", "chests", "sets", "conjuntos", "armaduras",
            "barras", "lingotes", "ingots", "grades", "bars");
    private static final Map<String, Integer> NUMERO = new LinkedHashMap<>();
    private static final Set<String> COMPLETO = Set.of("completo", "completa", "completos", "completas", "full", "complete");
    private static final Set<String> DE = Set.of("de", "do", "da", "of", "em");
    private static final Set<String> ENCHIMENTO = Set.of("eu", "quero", "queria", "preciso", "me", "faca", "faz", "fazer", "faze", "pegue", "pega", "pegar", "consiga", "consegue", "conseguir",
            "make", "craft", "get", "i", "want", "need", "for", "para", "pra", "mim", "nos", "us", "the", "as", "os", "o", "e", "and", "objetivo", "meu", "seu", "goal", "my", "your", "is", "por", "favor", "please");

    static {
        String[][] p = {{"helmet", "capacete capacetes elmo elmos helmet helmets"}, {"chestplate", "peitoral peitorais chestplate chestplates"},
                {"leggings", "calca calcas perneiras leggings"}, {"boots", "bota botas boots"}, {"sword", "espada espadas sword swords"},
                {"pickaxe", "picareta picaretas pickaxe pickaxes"}, {"axe", "machado machados axe axes"}, {"shovel", "pa pas shovel shovels"}, {"hoe", "enxada enxadas hoe hoes"},
                {"=bucket", "balde baldes bucket buckets"}, {"=shears", "tesoura tesouras shears"}, {"=shield", "escudo escudos shield shields"}, {"=#food", "comida food"}, {"=torch", "tocha tochas torch torches"},
                {"=furnace", "fornalha fornalhas furnace furnaces"}, {"=chest", "bau baus chest chests"}, {SET, "set sets conjunto conjuntos"},
                {ARMADURA, "armadura armaduras armor armour"}, {FERRAMENTAS, "ferramentas tools"}, {BARRA, "barra barras lingote lingotes ingot ingots"}, {GRADE, "grade grades bars"}};
        for (String[] l : p) for (String w : l[1].split(" ")) PECA.put(w, l[0]);
        String[][] m = {{"iron", "ferro iron"}, {"stone", "pedra stone"}, {"wooden", "madeira wood wooden"}, {"diamond", "diamante diamond"}, {"golden", "ouro gold golden"},
                {"copper", "cobre copper"}, {"leather", "couro leather"}};
        for (String[] l : m) for (String w : l[1].split(" ")) MATERIAL.put(w, l[0]);
        String[] n = {"um uma one a an", "dois duas two", "tres three", "quatro four", "cinco five", "seis six", "sete seven", "oito eight", "nove nine", "dez ten"};
        for (int i = 0; i < n.length; i++) for (String w : n[i].split(" ")) NUMERO.put(w, i + 1);
    }

    private static final class Item {
        String peca, material;
        final int n;
        boolean completo;

        Item(String peca, int n, boolean completo) {
            this.peca = peca;
            this.n = n;
            this.completo = completo;
        }

        boolean precisa() {
            return !peca.startsWith("=");
        }
    }

    /** Item id to count, or null when any of it is not understood. */
    public static Map<String, Integer> ler(String texto) {
        if (texto == null) return null;
        String limpo = Normalizer.normalize(texto.toLowerCase(Locale.ROOT), Normalizer.Form.NFD).replaceAll("\\p{M}+", "");
        if (limpo.matches("(?s).*[^\\p{L}\\p{N}\\s,.;!+&].*")) return null; // "-2", "1/2", "(...)", "?"
        List<String> t = new ArrayList<>();
        for (String w : limpo.replace("+", " e ").replace("&", " e ").replace(",", " e ").split("[\\s.;!]+")) if (!w.isEmpty()) t.add(w);
        List<Item> l = new ArrayList<>();
        String antes = null; // "iron" of "iron sword and pickaxe"
        int num = 0;
        boolean completo = false, ligado = false; // ligado: nothing but "de" and a material since the last piece
        for (int i = 0; i < t.size(); i++) {
            String w = t.get(i), prox = i + 1 < t.size() ? t.get(i + 1) : "";
            Integer n = NUMERO.get(w);
            if (w.matches("\\d{1,3}x?")) n = Integer.parseInt(w.replace("x", ""));
            // "a espada", "a full set": an article before a piece is not a number of its own.
            if (n != null) {
                if (num != 0 || n == 0) return null;
                num = n;
                ligado = false;
            } else if (COMPLETO.contains(w)) {
                if (!l.isEmpty() && ligado && num == 0 && !PECA.containsKey(prox)) l.get(l.size() - 1).completo = true;
                else completo = true;
            } else if (MATERIAL.containsKey(w)) {
                String m = MATERIAL.get(w), ant = i == 0 ? "" : t.get(i - 1);
                boolean peca = PECA.containsKey(prox) || COMPLETO.contains(prox) && i + 2 < t.size() && PECA.containsKey(t.get(i + 2));
                if (DE.contains(ant) && !l.isEmpty() && ligado) {
                    Item u = l.get(l.size() - 1);
                    if (u.material != null || !u.precisa() && !deFerro(u.peca, m)) return null; // "bau de cobre" is another thing
                    u.material = m;
                    for (Item x : l) if (x.material == null && x.precisa()) x.material = m;
                } else if (peca) {
                    for (Item x : l) if (x.material == null && x.precisa()) return null; // "espada e iron pickaxe": of what is the first?
                    antes = m;
                } else return null; // "8 ferros": raw or bars? the AI knows the talk
            } else if (PECA.containsKey(w)) {
                String p = PECA.get(w);
                if ((p.equals(ARMADURA) || p.equals(FERRAMENTAS)) && ligado && num == 0 && l.get(l.size() - 1).peca.equals(SET)) {
                    Item u = l.get(l.size() - 1); // "set de armadura", "full set of iron armor"
                    u.peca = p;
                    if (u.material == null) u.material = antes;
                    continue;
                }
                if (num == 0 && (PLURAL.contains(w) || p.equals("=#food"))) return null; // how many?
                String mat = i == 0 ? null : MATERIAL.get(t.get(i - 1));
                if (p.startsWith("=") && mat != null && !deFerro(p, mat)) return null; // "copper torch" is not a torch
                Item x = new Item(p, num == 0 ? 1 : num, completo);
                if (antes != null && x.precisa()) x.material = antes;
                l.add(x);
                num = 0;
                completo = false;
                ligado = true;
                continue;
            } else if (DE.contains(w)) {
                continue;
            } else if (ENCHIMENTO.contains(w)) {
                ligado = false;
            } else return null;
        }
        if (l.isEmpty() || num != 0 || completo) return null;
        Map<String, Integer> r = new LinkedHashMap<>();
        for (Item x : l) if (!somar(x, r)) return null;
        for (int v : r.values()) if (v > 256) return null;
        return r;
    }

    /** Always of iron, so saying it changes nothing. */
    private static boolean deFerro(String peca, String material) {
        return material.equals("iron") && (peca.equals("=bucket") || peca.equals("=shears"));
    }

    private static boolean somar(Item x, Map<String, Integer> r) {
        if (!x.precisa()) return por(r, x.peca.substring(1), x.n);
        if (x.material == null) return false;
        return switch (x.peca) {
            case SET -> varias(x, PECAS_ARMADURA, r) && (!x.completo || varias(x, PECAS_FERRAMENTA, r));
            case ARMADURA -> varias(x, PECAS_ARMADURA, r);
            case FERRAMENTAS -> varias(x, PECAS_FERRAMENTA, r);
            case BARRA -> Set.of("iron", "copper").contains(x.material) && por(r, x.material + "_ingot", x.n);
            case GRADE -> x.material.equals("iron") && por(r, "iron_bars", x.n);
            default -> varias(x, List.of(x.peca), r);
        };
    }

    private static boolean varias(Item x, List<String> pecas, Map<String, Integer> r) {
        for (String p : pecas) {
            boolean armadura = PECAS_ARMADURA.contains(p);
            if (armadura ? Set.of("stone", "wooden").contains(x.material) : x.material.equals("leather")) return false;
            por(r, x.material + "_" + p, x.n);
        }
        return true;
    }

    private static boolean por(Map<String, Integer> r, String id, int n) {
        r.merge(id.startsWith("#") ? id : "minecraft:" + id, n, Integer::sum);
        return true;
    }

    /**
     * What the AI asks for on top of the goal's list: never less than there was, never added up (it asks for the same again),
     * and no material (material: what the plan counts by itself), or the bars of two sets would be made twice. Pure.
     */
    public static Map<String, Integer> juntar(Map<String, Integer> lista, Map<String, Integer> pedido, java.util.function.Predicate<String> material) {
        Map<String, Integer> r = new LinkedHashMap<>(lista);
        pedido.forEach((k, v) -> {
            if (!material.test(k) || lista.containsKey(k)) r.merge(k, v, Math::max);
        });
        return r;
    }
}
