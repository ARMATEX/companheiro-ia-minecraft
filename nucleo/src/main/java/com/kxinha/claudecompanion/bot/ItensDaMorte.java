package com.kxinha.claudecompanion.bot;

import java.util.List;
import java.util.Map;

/**
 * Go back for what it dropped when it died? What it takes to get all that again, against the trip and what may kill it
 * there (the normal thing is to arm itself and go). In ticks. Pure.
 */
public final class ItensDaMorte {
    private ItensDaMorte() {}

    /** Drops last this long with their place loaded; less a margin to pick everything up. */
    public static final int DURA = 6000, FOLGA = 400;
    public static final int TENTATIVAS = 2;
    /** Dying there once more: coming back to life and arming itself again. */
    static final double MORRER = 2400;
    static final double PEGAR = 100;

    /** Ticks for one unit of the material a tool or a piece of armor is made of. */
    private static double material(String i) {
        if (i.startsWith("netherite_")) return 4000;
        if (i.startsWith("diamond_")) return 1200;
        if (i.startsWith("golden_")) return 300;
        if (i.startsWith("iron_") || i.startsWith("chainmail_")) return 160;
        if (i.startsWith("leather_")) return 200;
        if (i.startsWith("stone_") || i.startsWith("copper_")) return 20;
        return i.startsWith("wooden_") ? 25 : 0;
    }

    private static int unidades(String i) {
        if (i.endsWith("_chestplate")) return 8;
        if (i.endsWith("_leggings")) return 7;
        if (i.endsWith("_helmet")) return 5;
        if (i.endsWith("_boots")) return 4;
        if (i.endsWith("_pickaxe") || i.endsWith("_axe")) return 3;
        if (i.endsWith("_sword") || i.endsWith("_hoe")) return 2;
        return i.endsWith("_shovel") ? 1 : 0;
    }

    /** Ticks to get one of these again: finding it, breaking it (stone pickaxe) and picking it up. */
    static double refazer(String id) {
        String i = id.substring(id.indexOf(':') + 1);
        double m = material(i);
        int n = unidades(i);
        if (m > 0 && n > 0) return m * n + 40; // the sticks and the table
        return switch (i) {
            case "elytra", "totem_of_undying", "beacon", "shulker_box", "enchanted_golden_apple" -> 12000;
            case "netherite_ingot", "netherite_scrap", "ancient_debris" -> 6000;
            case "diamond", "emerald" -> 1200;
            case "golden_apple" -> 2600;
            case "bow", "crossbow" -> 900;
            case "ender_pearl", "blaze_rod", "obsidian" -> 600;
            case "gold_ingot", "raw_gold" -> 300;
            case "bucket", "water_bucket", "lava_bucket" -> 330;
            case "shield" -> 250;
            case "furnace" -> 130;
            case "iron_ingot", "copper_ingot" -> 110;
            case "raw_iron", "raw_copper" -> 90;
            case "bread" -> 80;
            case "crafting_table" -> 45;
            case "coal", "charcoal" -> 40;
            case "rotten_flesh", "stick", "poisonous_potato", "spider_eye" -> 2;
            default -> i.startsWith("cooked_") ? 80 : i.endsWith("_log") || i.endsWith("_stem") ? 45 : i.endsWith("_planks") ? 11
                    : i.endsWith("_seeds") || i.endsWith("_sapling") ? 2 : 15;
        };
    }

    /** Only what it would really get again: more than two stacks of a plain block are not missed. */
    public static double valor(Map<String, Integer> perdidos) {
        double v = 0;
        for (var e : perdidos.entrySet()) {
            double um = refazer(e.getKey());
            v += um * (um <= 15 ? Math.min(128, e.getValue()) : e.getValue());
        }
        return v;
    }

    /**
     * Back to a place where it died not long ago, for something that does not vanish (a loaded furnace, a table, a mine): so
     * there is no hurry, and only armed, protected and with a chance against what stood there. Empty: it may go; else why
     * not, for the owner. noite: now; repetiu: it died there more than once, or on its way for its things.
     */
    public static String voltar(Combate.Eu eu, boolean arma, List<Combate.Inimigo> inimigos, boolean noite, boolean repetiu) {
        if (!arma) return "estou sem arma";
        if (!eu.escudo() && eu.armadura() < Abrigo.ARMADO) return "estou sem armadura nem escudo";
        if (repetiu && noite) return "já morri lá mais de uma vez e é noite";
        return Combate.temChance(eu, inimigos) ? "" : "não venço o que me matou lá";
    }

    /** porque: read to the owner after the place it left them at. */
    public record Conta(boolean vale, String porque, double refazer, double tempo, double risco, double resta) {}

    /**
     * dist: blocks to the place in a straight line; iaLa: its task is there anyway, so the way costs nothing extra; idade:
     * ticks the drops have been there with the place loaded; queima: they fell in lava, fire or the void; eu: with what it
     * carries now; inimigos: what stood there when it died; tentativa: 1 for the first trip.
     */
    public static Conta decidir(Map<String, Integer> perdidos, double dist, boolean iaLa, long idade, boolean mesmaDimensao, boolean queima,
            Combate.Eu eu, List<Combate.Inimigo> inimigos, int tentativa) {
        return decidir(perdidos, dist, iaLa, idade, mesmaDimensao, queima, eu, inimigos, tentativa, false, false, false);
    }

    /**
     * Before any sum (world 1, three times the stone kit was ready, three times it went for its things, three times it
     * died there). noite: now; fundo: the place is under the ground; morreuBuscando: it died on such a trip not long ago.
     */
    public static Conta decidir(Map<String, Integer> perdidos, double dist, boolean iaLa, long idade, boolean mesmaDimensao, boolean queima,
            Combate.Eu eu, List<Combate.Inimigo> inimigos, int tentativa, boolean noite, boolean fundo, boolean morreuBuscando) {
        boolean protegido = eu.escudo() || eu.armadura() >= Abrigo.ARMADO;
        double ida = dist * 1.5 * CustoRota.ANDAR, refazer = valor(perdidos), tempo = iaLa ? PEGAR : 2 * ida + PEGAR, resta = DURA - FOLGA - idade - ida;
        double dano = Combate.danoEsperado(eu, inimigos) * (tentativa > 1 ? 1.5 : 1);
        double perigo = Math.max(0, Math.min(1, dano / Math.max(1, eu.vida()) - 0.4));
        double risco = perigo * (MORRER + 0.25 * refazer);
        String nao = "";
        if (perdidos.isEmpty()) nao = "não perdi nada";
        else if (tentativa > TENTATIVAS) nao = "já tentei duas vezes";
        else if (queima) nao = "queimou ou caiu para fora do mundo";
        else if (!mesmaDimensao) nao = "ficou em outra dimensão";
        else if (resta <= 0) nao = "some antes de eu chegar";
        else if ((morreuBuscando || tentativa > 1) && (noite || !protegido)) nao = "já morri ou desisti no caminho uma vez; só voltaria de dia e com armadura ou escudo";
        else if (!protegido && (noite || fundo) && !inimigos.isEmpty()) nao = "é escuro, o que me matou continua lá e estou sem armadura";
        else if (refazer <= tempo + risco) nao = risco > tempo ? "conseguir de novo é mais seguro do que enfrentar o que está lá" : "conseguir de novo é mais rápido";
        return new Conta(nao.isEmpty(), nao, refazer, tempo, risco, resta);
    }
}
