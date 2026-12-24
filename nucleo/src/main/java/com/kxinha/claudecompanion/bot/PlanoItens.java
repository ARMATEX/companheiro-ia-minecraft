package com.kxinha.claudecompanion.bot;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The next step towards a list of finished items. It keeps no script: each time it adds
 * up everything still missing from what there is now, so a death, a pause or a reopened world need no repair. Pure.
 */
public final class PlanoItens {
    private PlanoItens() {}

    /** Any wood; the game side turns recipes and stock into these. */
    public static final String TABUA = "#planks", TORA = "#logs", GRAVETO = "minecraft:stick", PEDRA = "minecraft:cobblestone", CARVAO = "minecraft:coal", COMIDA = "#food", CARNE = "#carne";
    /** What it knows how to smelt, and from what. */
    public static final Map<String, String> BRUTO = new LinkedHashMap<>();

    static {
        BRUTO.put("minecraft:iron_ingot", "minecraft:raw_iron");
        BRUTO.put("minecraft:copper_ingot", "minecraft:raw_copper");
        for (String c : new String[]{"beef", "porkchop", "mutton", "chicken", "rabbit"}) BRUTO.put("minecraft:cooked_" + c, "minecraft:" + c);
        BRUTO.put(COMIDA, CARNE); // any food; any raw meat
    }

    /** Taken as it is, by hand: from wild animals, and plants that grow by themselves. */
    public static final Set<String> COLHIDO = Set.of("minecraft:leather", "minecraft:feather", "minecraft:white_wool", "minecraft:sugar_cane", "minecraft:cactus", "minecraft:pumpkin",
            "minecraft:melon_slice", "minecraft:brown_mushroom", "minecraft:red_mushroom");

    /** Comes out of the rock, with a pickaxe; the others of BRUTO come from animals. */
    public static boolean cava(String barra) {
        return barra.equals("minecraft:iron_ingot") || barra.equals("minecraft:copper_ingot");
    }

    /** Is a walk of dist blocks to a chest, and back, quicker than getting n of this? Rough ticks for each one. Pure. */
    public static boolean valeBau(double dist, String item, int n) {
        int cada = item.endsWith("_pickaxe") ? 250 : item.equals("minecraft:furnace") ? 400 : switch (item) {
            case PEDRA -> 30;
            case TORA -> 60;
            case CARVAO -> 80;
            default -> 150;
        };
        return 2 * dist * CustoRota.ANDAR + 60 < (double) cada * n;
    }

    /** At most this many furnaces lit at once, and this many items in each. */
    public static final int FORNALHAS = 6, LOTE = 64;
    /** Blocks a stone pickaxe breaks before it is put away. */
    static final int PICARETA_DE_PEDRA = 129;
    /** Stone pickaxes to break this many blocks, beyond what the ones there are still break. Pure. */
    public static int picaretasAMais(int blocos, int usos) {
        return teto(Math.max(0, blocos - usos), PICARETA_DE_PEDRA);
    }

    /** Ticks to smelt one item; to load and collect one more furnace; to put it down; to craft it; to dig its 8 stones. */
    static final int FUNDIR = 200, ATENDER = 35, COLOCAR = 20, FABRICAR = 5, CAVAR = 160;

    /** One craft: how many come out, what goes in, and whether it takes a crafting table. */
    public record Receita(int rende, Map<String, Integer> leva, boolean mesa) {}

    /**
     * What there is now. itens: free stock by the names above (ingots, raw ore, sticks, planks, logs, cobblestone, coal).
     * noForno: ingots on their way in its own furnaces. picareta: 0 none, 1 wood, 2 stone or better. usos: blocks the ones
     * good for ore still break. perto: raw ore, and TORA, that can be seen from where it stands.
     */
    public record Estoque(Map<String, Integer> itens, Map<String, Integer> noForno, int picareta, boolean mesa, int fornalhasLivres,
                          int fornalhasNaMochila, int acesas, boolean carvaoPerto, int usos, Set<String> perto) {
        public Estoque(Map<String, Integer> itens, Map<String, Integer> noForno, int picareta, boolean mesa, int fornalhasLivres,
                       int fornalhasNaMochila, int acesas, boolean carvaoPerto, int usos) {
            this(itens, noForno, picareta, mesa, fornalhasLivres, fornalhasNaMochila, acesas, carvaoPerto, usos, Set.of());
        }

        public Estoque(Map<String, Integer> itens, Map<String, Integer> noForno, int picareta, boolean mesa, int fornalhasLivres,
                       int fornalhasNaMochila, int acesas, boolean carvaoPerto) {
            this(itens, noForno, picareta, mesa, fornalhasLivres, fornalhasNaMochila, acesas, carvaoPerto, Integer.MAX_VALUE);
        }

        /** The pickaxe ends before n ores are out (two blocks for each, up to a whole stone pickaxe): another one first. */
        boolean gasta(int n) {
            return picareta >= 2 && usos < Math.min(2 * n, PICARETA_DE_PEDRA);
        }

        /** Pickaxes n ores will take besides the ones it has: their handles go down with it. */
        int cabosPara(int n) {
            return picareta < 2 ? 0 : Math.max(gasta(n) ? 1 : 0, picaretasAMais(2 * n, usos));
        }

        int tem(String id) {
            return itens.getOrDefault(id, 0);
        }
    }

    public enum Tipo { PRONTO, MINERAR, PICARETA, FABRICAR, FUNDIR, ESPERAR, LARGAR, SEM_JEITO, CACAR, COLHER }

    /** LARGAR: give this material up and ask again. item and qtd of the step; fornalhas: of how many this batch is the first; por: why, for the log and the messages. */
    public record Passo(Tipo tipo, String item, int qtd, int fornalhas, String por) {
        /** Only for the log and the panel: it is in a chest the owner freed. */
        public static Passo doBau(String item, int qtd) {
            return new Passo(Tipo.COLHER, item, qtd, 0, "from a free chest");
        }

        static Passo de(Tipo t, String item, int qtd, String por) {
            return new Passo(t, item, qtd, 0, por);
        }
    }

    /** Base materials of the pieces still missing, crafts added up; sem: what nobody taught it to get. */
    public record Soma(Map<String, Integer> bases, boolean mesa, Set<String> sem) {}

    public static Soma somar(Map<String, Integer> falta, Map<String, Receita> receitas) {
        Map<String, Integer> bases = new LinkedHashMap<>();
        Set<String> sem = new LinkedHashSet<>();
        boolean mesa = false;
        for (var e : falta.entrySet()) mesa |= abrir(e.getKey(), e.getValue(), receitas, bases, sem, 0);
        return new Soma(bases, mesa, sem);
    }

    private static boolean base(String id) {
        return BRUTO.containsKey(id) || id.equals(TABUA) || id.equals(TORA) || id.equals(GRAVETO) || id.equals(PEDRA) || id.equals(CARVAO) || COLHIDO.contains(id);
    }

    private static boolean abrir(String id, int n, Map<String, Receita> receitas, Map<String, Integer> bases, Set<String> sem, int prof) {
        if (base(id)) {
            bases.merge(id, n, Integer::sum);
            return false;
        }
        Receita r = receitas.get(id);
        if (r == null || prof >= Requisitos.PROFUNDIDADE_MAX) {
            sem.add(id);
            return false;
        }
        int vezes = teto(n, r.rende());
        boolean mesa = r.mesa();
        for (var e : r.leva().entrySet()) mesa |= abrir(e.getKey(), e.getValue() * vezes, receitas, bases, sem, prof + 1);
        return mesa;
    }

    /**
     * The pieces that can still be made when these materials (or pieces) were given up: one unit after the other, each
     * taking from the stock what is not to be had any more, so two pieces never count on the same last ingot.
     */
    public static Map<String, Integer> possiveis(Map<String, Integer> falta, Map<String, Receita> receitas, Set<String> semJeito, Estoque e) {
        Map<String, Integer> out = new LinkedHashMap<>(), livre = new LinkedHashMap<>();
        for (String b : BRUTO.keySet()) livre.put(b, e.tem(b) + e.tem(BRUTO.get(b)) + e.noForno().getOrDefault(b, 0));
        for (String b : COLHIDO) livre.put(b, e.tem(b));
        livre.put(PEDRA, e.tem(PEDRA));
        livre.put(CARVAO, e.tem(CARVAO));
        livre.put(GRAVETO, e.tem(GRAVETO));
        livre.put(TABUA, e.tem(TABUA) + 4 * e.tem(TORA));
        boolean[] mesa = {e.mesa()};
        int[] picareta = {e.picareta()};
        for (String id : ordem(falta)) for (int n = 0; n < falta.get(id); n++) {
            if (semJeito.contains(id) && !base(id)) break;
            Soma s = somar(Map.of(id, 1), receitas);
            if (!s.sem().isEmpty()) break;
            Map<String, Integer> gasta = new LinkedHashMap<>();
            for (var b : s.bases().entrySet()) if (!b.getKey().equals(TORA) && !b.getKey().equals(TABUA) && !b.getKey().equals(GRAVETO)) gasta.put(b.getKey(), b.getValue());
            boolean minera = false;
            for (var g : gasta.entrySet()) minera |= cava(g.getKey()) && livre.get(g.getKey()) < g.getValue();
            int gravetos = s.bases().getOrDefault(GRAVETO, 0), tabuas = s.bases().getOrDefault(TABUA, 0) + 4 * s.bases().getOrDefault(TORA, 0), pic = picareta[0];
            boolean usaMesa = s.mesa();
            if (minera && pic < 2) { // the pickaxe for it, once
                if (pic < 1) {
                    tabuas += 3;
                    gravetos += 2;
                }
                gravetos += 2;
                gasta.merge(PEDRA, 3, Integer::sum);
                usaMesa = true;
                pic = 2;
            }
            if (usaMesa && !mesa[0]) tabuas += 4;
            int usa = Math.min(gravetos, livre.get(GRAVETO));
            tabuas += 2 * teto(gravetos - usa, 4);
            boolean da = !semJeito.contains(TORA) || livre.get(TABUA) >= tabuas;
            for (var g : gasta.entrySet()) da &= !semJeito.contains(g.getKey()) || livre.get(g.getKey()) >= g.getValue();
            if (!da) break;
            for (var g : gasta.entrySet()) livre.merge(g.getKey(), -g.getValue(), Integer::sum);
            livre.merge(GRAVETO, -usa + (gravetos > usa ? 4 * teto(gravetos - usa, 4) - (gravetos - usa) : 0), Integer::sum);
            livre.merge(TABUA, -tabuas, Integer::sum);
            mesa[0] |= usaMesa;
            picareta[0] = pic;
            out.merge(id, 1, Integer::sum);
        }
        return out;
    }

    /** Pickaxes first: they speed up the rest. */
    private static List<String> ordem(Map<String, Integer> falta) {
        List<String> l = new ArrayList<>(falta.keySet());
        l.sort((a, b) -> Boolean.compare(b.endsWith("_pickaxe"), a.endsWith("_pickaxe")));
        return l;
    }

    private static int tem(Estoque e, String id) {
        return BRUTO.containsKey(id) ? e.tem(id) + e.tem(BRUTO.get(id)) + e.noForno().getOrDefault(id, 0) : e.tem(id);
    }

    /** Ingots still to come out of a furnace that no furnace has yet. */
    private static int fundirAinda(Soma s, Estoque e) {
        int n = 0;
        for (String b : BRUTO.keySet()) n += Math.max(0, s.bases().getOrDefault(b, 0) - e.tem(b) - e.noForno().getOrDefault(b, 0));
        return n;
    }

    private static boolean fazFornalha(Soma s, Estoque e) {
        return fundirAinda(s, e) > 0 && e.fornalhasLivres() + e.fornalhasNaMochila() + e.acesas() == 0;
    }

    /** Logs to fetch now for everything that is left: handles, planks, pickaxes, tables, and fuel where there is no coal. */
    static int torasQueFaltam(Soma s, Estoque e) {
        int minerar = 0, fundir = fundirAinda(s, e), brutos = 0;
        for (var b : BRUTO.entrySet()) {
            if (cava(b.getKey())) minerar += Math.max(0, s.bases().getOrDefault(b.getKey(), 0) - tem(e, b.getKey()));
            brutos += e.tem(b.getValue());
        }
        boolean cava = minerar > 0 || s.bases().getOrDefault(PEDRA, 0) > e.tem(PEDRA), fabrica = s.mesa() || fazFornalha(s, e);
        int gravetos = s.bases().getOrDefault(GRAVETO, 0), tabuas = s.bases().getOrDefault(TABUA, 0), mesas = 0;
        if (cava && e.picareta() < 1) {
            tabuas += 3;
            gravetos += 2;
        }
        boolean nova = minerar > 0 && e.gasta(minerar);
        if (minerar > 0) gravetos += e.picareta() < 2 ? 2 : 2 * e.cabosPara(minerar);
        boolean la = fabrica && minerar > 0; // one table by the ore, always: the one here stays here
        if (la) mesas++;
        if (!e.mesa() && (cava && e.picareta() < 2 || nova && !la || fabrica && !la)) mesas++;
        tabuas += 4 * mesas + 2 * teto(Math.max(0, gravetos - e.tem(GRAVETO)), 4);
        // Logs to spare, asked for only at the start, so there is no second trip for them: one, and the handles of another
        // pickaxe for each 24 ores, because the stone on the way wears one out.
        if (minerar > 0 && e.picareta() < 1) tabuas += 4 * (1 + minerar / 24);
        // Firewood only before going down: with ore in hand, fundir() sees to the fuel where it is.
        if (fundir > 0 && !e.carvaoPerto() && brutos == 0 && e.acesas() == 0) tabuas += (int) Math.ceil(Math.max(0, fundir - 8 * e.tem(CARVAO)) / LENHA);
        int faltam = tabuas + 4 * s.bases().getOrDefault(TORA, 0) - e.tem(TABUA) - 4 * e.tem(TORA);
        // Going for wood anyway: also the table to make more furnaces by the ore, when they pay off.
        if (faltam > 0 && !fabrica && fundir > 0 && e.picareta() >= 1
                && fornalhas(fundir, e.fornalhasLivres(), e.fornalhasNaMochila(), e.tem(PEDRA), true, -1, BRASA, e.acesas()) > e.fornalhasLivres() + e.fornalhasNaMochila()) faltam += 4;
        return teto(Math.max(0, faltam), 4);
    }

    /** Items one piece of coal, and one plank, smelt. */
    static final double BRASA = 8, LENHA = 1.5;

    /**
     * How many furnaces for n items: the number that ends first, counting what the ones not there yet cost. pedra: free
     * cobblestone; cavar: it may dig stone for more; combustivel: pieces of fuel there are (-1: no limit), each smelting
     * "rende" items of one and the same furnace.
     */
    public static int fornalhas(int n, int livres, int naMochila, int pedra, boolean cavar, int combustivel, double rende, int acesas) {
        int melhor = 1;
        long menor = Long.MAX_VALUE;
        for (int k = 1; k <= Math.min(FORNALHAS - acesas, n); k++) {
            if (k > 1 && combustivel >= 0 && fogo(n, k, rende) > combustivel) continue;
            int postas = Math.max(0, k - livres), feitas = Math.max(0, postas - naMochila), cavadas = Math.max(0, feitas - pedra / 8);
            if (k > 1 && cavadas > 0 && !cavar) break;
            long t = (long) Math.min(LOTE, teto(n, k)) * FUNDIR + (long) k * ATENDER + (long) postas * COLOCAR + (long) feitas * FABRICAR + (long) cavadas * CAVAR;
            if (n > (long) LOTE * k) t += (long) (n - LOTE * k) * FUNDIR; // what does not fit waits for a second turn
            if (t < menor) {
                menor = t;
                melhor = k;
            }
        }
        return melhor;
    }

    /** Pieces of fuel to light k furnaces with n items split evenly. */
    static int fogo(int n, int k, double rende) {
        return k * (int) Math.ceil(teto(n, k) / rende);
    }

    /**
     * falta: finished items still missing (what it wears counts as there); for a base material (ingots, sticks...) the whole
     * amount asked for. semJeito: materials and pieces given up on: no step is ever for one of these.
     */
    public static Passo proximo(Map<String, Integer> falta, Map<String, Receita> receitas, Estoque e, Set<String> semJeito) {
        if (falta.keySet().stream().allMatch(id -> base(id) && e.tem(id) >= falta.get(id))) return Passo.de(Tipo.PRONTO, "", 0, "");
        Map<String, Integer> alvo = possiveis(falta, receitas, semJeito, e);
        if (alvo.keySet().stream().allMatch(id -> base(id) && e.tem(id) >= alvo.get(id)))
            return Passo.de(Tipo.SEM_JEITO, String.join(", ", falta.keySet()), 0, "no way to get " + semJeitoDe(falta, receitas, semJeito));
        Soma s = somar(alvo, receitas);

        int toras = torasQueFaltam(s, e);
        if (toras > 0 && !semJeito.contains(TORA)) {
            // Down where the ore is, with no tree in sight: first what the pickaxe still does here, then up, once.
            if (e.picareta() >= 2 && !e.perto().contains(TORA)) for (var b : BRUTO.entrySet()) {
                int n = Math.min(s.bases().getOrDefault(b.getKey(), 0) - tem(e, b.getKey()), e.usos() / 2);
                if (n > 0 && e.perto().contains(b.getValue())) return Passo.de(Tipo.MINERAR, b.getValue(), n, "it is right here, before going for wood");
            }
            return Passo.de(Tipo.MINERAR, TORA, toras, "all the wood at once");
        }

        // A piece it can make right now, without taking what a base material asked for needs.
        for (String id : ordem(alvo)) if (!base(id) && daAgora(somar(Map.of(id, 1), receitas), e)) return Passo.de(Tipo.FABRICAR, id, 1, "everything for it is here");

        int pedra = s.bases().getOrDefault(PEDRA, 0) - e.tem(PEDRA);
        List<Map.Entry<String, String>> minerios = new ArrayList<>(BRUTO.entrySet());
        minerios.sort((a, b) -> Boolean.compare(e.perto().contains(b.getValue()), e.perto().contains(a.getValue()))); // what is here before what is far
        for (var b : minerios) {
            int n = s.bases().getOrDefault(b.getKey(), 0) - tem(e, b.getKey());
            if (n <= 0) continue;
            if (!cava(b.getKey())) return Passo.de(Tipo.CACAR, b.getValue(), n, "meat for the list");
            if (e.picareta() < 1) return Passo.de(Tipo.PICARETA, "minecraft:wooden_pickaxe", 1, "for the stone");
            if (e.picareta() < 2) return e.tem(PEDRA) >= 3 ? Passo.de(Tipo.PICARETA, "minecraft:stone_pickaxe", 1, "for the ore")
                    : semJeito.contains(PEDRA) ? Passo.de(Tipo.LARGAR, b.getKey(), 0, "no stone for the pickaxe") : Passo.de(Tipo.MINERAR, PEDRA, 3 - e.tem(PEDRA), "for the stone pickaxe");
            if (e.gasta(n) && (e.tem(GRAVETO) >= 2 ? 0 : 2) + (e.mesa() ? 0 : 4) <= madeira(e)) {
                // It would break down there, away from any wood.
                if (e.tem(PEDRA) >= 3) return Passo.de(Tipo.PICARETA, "minecraft:stone_pickaxe", 1, "the pickaxe has " + e.usos() + " blocks left for " + n + " ores");
                if (!semJeito.contains(PEDRA)) return Passo.de(Tipo.MINERAR, PEDRA, 3 - e.tem(PEDRA), "for another stone pickaxe");
                if (e.tem("minecraft:iron_ingot") >= 3) return Passo.de(Tipo.PICARETA, "minecraft:iron_pickaxe", 1, "the pickaxe has " + e.usos() + " blocks left for " + n + " ores");
            }
            return Passo.de(Tipo.MINERAR, b.getValue(), n, "all of it at once");
        }
        if (pedra > 0) return e.picareta() < 1 ? Passo.de(Tipo.PICARETA, "minecraft:wooden_pickaxe", 1, "for the stone") : Passo.de(Tipo.MINERAR, PEDRA, pedra, "for the pieces");

        for (String id : s.bases().keySet()) {
            int n = COLHIDO.contains(id) ? s.bases().get(id) - e.tem(id) : 0;
            if (n > 0) return Passo.de(Tipo.COLHER, id, n, "for the pieces");
        }

        // Loading a furnace comes before anything that can be done while it burns.
        for (var b : BRUTO.entrySet()) {
            int n = Math.min(e.tem(b.getValue()), s.bases().getOrDefault(b.getKey(), 0) - e.tem(b.getKey()) - e.noForno().getOrDefault(b.getKey(), 0));
            if (n > 0 && e.acesas() < FORNALHAS) return fundir(b.getKey(), n, s, e, semJeito);
        }
        int carvao = s.bases().getOrDefault(CARVAO, 0) - e.tem(CARVAO);
        if (carvao > 0) return Passo.de(Tipo.MINERAR, CARVAO, carvao, "for the pieces");
        int gravetos = s.bases().getOrDefault(GRAVETO, 0) - e.tem(GRAVETO);
        if (gravetos > 0 && !semJeito.contains(GRAVETO) && madeira(e) >= 2 * teto(gravetos, 4)) return Passo.de(Tipo.FABRICAR, GRAVETO, 4 * teto(gravetos, 4), "while the furnace works");
        if (e.acesas() > 0) return Passo.de(Tipo.ESPERAR, "", 0, "only the furnace is left");
        return Passo.de(Tipo.SEM_JEITO, String.join(", ", alvo.keySet()), 0, "missing " + s.bases());
    }

    private static int madeira(Estoque e) {
        return e.tem(TABUA) + 4 * e.tem(TORA);
    }

    private static Passo fundir(String barra, int n, Soma s, Estoque e, Set<String> semJeito) {
        String bruto = BRUTO.get(barra);
        // Wood beyond what the pieces take may burn; handles never do.
        int pecas = s.bases().getOrDefault(TABUA, 0) + 4 * s.bases().getOrDefault(TORA, 0) + 2 * teto(Math.max(0, s.bases().getOrDefault(GRAVETO, 0) - e.tem(GRAVETO)), 4);
        int guardar = pecas + ((s.mesa() || fazFornalha(s, e)) && !e.mesa() ? 4 : 0);
        int carvao = Math.max(0, e.tem(CARVAO) - s.bases().getOrDefault(CARVAO, 0)), lenha = Math.max(0, madeira(e) - guardar);
        boolean brasa = fogo(n, 1, BRASA) <= carvao;
        // More furnaces only save time: never a trip for the table or the pickaxe they take. The first one is worth it.
        boolean primeira = e.fornalhasLivres() + e.fornalhasNaMochila() + e.acesas() == 0;
        boolean faz = !semJeito.contains("minecraft:furnace") && (primeira || e.mesa() || madeira(e) - pecas >= 4), cavar = faz && !semJeito.contains(PEDRA) && (primeira || e.picareta() >= 1);
        int pedra = faz ? e.tem(PEDRA) : 0;
        if (!brasa && fogo(n, 1, LENHA) > lenha) {
            // Coal for as many furnaces as pay off, not just for the items: a few more pieces of it save minutes.
            int ideal = fornalhas(n, e.fornalhasLivres(), e.fornalhasNaMochila(), pedra, cavar, -1, BRASA, e.acesas());
            if (e.carvaoPerto() && !semJeito.contains(CARVAO)) return Passo.de(Tipo.MINERAR, CARVAO, fogo(n, ideal, BRASA) - carvao, "fuel");
            if (!semJeito.contains(TORA)) return Passo.de(Tipo.MINERAR, TORA, teto(fogo(n, 1, LENHA) - lenha, 4), "fuel");
            // No more fuel to be had: what there is smelts what it can.
            brasa = carvao * BRASA >= lenha * LENHA;
            n = Math.min(n, (int) (brasa ? carvao * BRASA : lenha * LENHA));
            if (n == 0) return e.acesas() > 0 ? Passo.de(Tipo.ESPERAR, "", 0, "no fuel for more") : Passo.de(Tipo.LARGAR, barra, 0, "no fuel");
        }
        int k = fornalhas(n, e.fornalhasLivres(), e.fornalhasNaMochila(), pedra, cavar, brasa ? carvao : lenha, brasa ? BRASA : LENHA, e.acesas());
        if (e.fornalhasLivres() + e.fornalhasNaMochila() == 0) {
            if (faz && pedra >= 8) return Passo.de(Tipo.FABRICAR, "minecraft:furnace", Math.max(1, Math.min(k, pedra / 8)), "furnaces for " + n);
            if (cavar) return Passo.de(Tipo.MINERAR, PEDRA, 8 * k - e.tem(PEDRA), "stone for the furnaces");
            return e.acesas() > 0 ? Passo.de(Tipo.ESPERAR, "", 0, "no more furnaces to be had") : Passo.de(Tipo.LARGAR, barra, 0, "no furnace to be had");
        }
        return new Passo(Tipo.FUNDIR, bruto, Math.min(LOTE, teto(n, k)), k, brasa ? CARVAO : TABUA);
    }

    private static boolean daAgora(Soma s, Estoque e) {
        int madeira = s.bases().getOrDefault(TABUA, 0) + 2 * teto(Math.max(0, s.bases().getOrDefault(GRAVETO, 0) - e.tem(GRAVETO)), 4) + (s.mesa() && !e.mesa() ? 4 : 0);
        for (var b : s.bases().entrySet()) if (!b.getKey().equals(TABUA) && !b.getKey().equals(GRAVETO) && e.tem(b.getKey()) < b.getValue()) return false;
        return madeira <= madeira(e) - 4 * s.bases().getOrDefault(TORA, 0);
    }

    private static String semJeitoDe(Map<String, Integer> falta, Map<String, Receita> receitas, Set<String> semJeito) {
        Soma s = somar(falta, receitas);
        Set<String> quais = new LinkedHashSet<>(s.sem());
        for (String b : semJeito) if (s.bases().containsKey(b) || falta.containsKey(b) || b.equals(TORA) || b.equals(PEDRA)) quais.add(b);
        return String.join(", ", quais);
    }

    private static int teto(int a, int b) {
        return (a + b - 1) / b;
    }
}
