package com.kxinha.claudecompanion.bot;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Is this fight worth starting? Weapon, health and armor against what stands there, and whether they shoot (four
 * deaths to a skeleton, three of them bare handed). A rough sum, on purpose: it only has to tell a good chance from none,
 * and one common monster met in good health is always a good chance. Pure.
 */
public final class Combate {
    private Combate() {}

    /** golpe: damage of one hit before armor; atira: hurts from afar; dist: blocks away. */
    public record Inimigo(double vida, double golpe, boolean atira, double dist) {}

    /** dps: damage a second of the weapon in hand; armadura: armor points, 0 to 20. */
    public record Eu(double vida, double dps, double armadura, boolean escudo) {}

    /** Health it wants to have left. */
    static final double FOLGA = 3;
    /** Seconds between two hits of a monster and between two arrows, and how many of them land. */
    static final double GOLPE_S = 1, TIRO_S = 2.5, ACERTO_ALVO = 0.35, ACERTO_OUTRO = 0.5, ACERTO_TIRO = 0.75, ACERTO_ESCUDO = 0.25;
    /** Blocks a second it closes in at. */
    static final double PASSO = 4.5;
    static final double ALCANCE = 3;
    /** Who shoots walks backwards and sideways: getting to him and hitting him takes this many times longer. */
    static final double RECUA = 1.5;

    /** Damage it will take until all of them are dead, one after the other, the nearest first. */
    public static double danoEsperado(Eu eu, List<Inimigo> l) {
        List<Inimigo> vivos = new ArrayList<>(l);
        vivos.sort(Comparator.comparingDouble(Inimigo::dist));
        double passa = 1 - 0.032 * Math.max(0, Math.min(20, eu.armadura())), dano = 0;
        while (!vivos.isEmpty()) {
            Inimigo alvo = vivos.get(0);
            // The others come to it; who shoots stays where it is.
            double anda = Math.max(0, alvo.dist() - ALCANCE) / PASSO, bate = alvo.vida() / Math.max(0.5, eu.dps());
            if (alvo.atira()) {
                anda *= RECUA;
                bate *= RECUA;
            }
            for (Inimigo i : vivos) {
                double porSegundo = i.atira() ? i.golpe() / TIRO_S * (eu.escudo() ? ACERTO_ESCUDO : ACERTO_TIRO)
                        : i.golpe() / GOLPE_S * (i == alvo ? ACERTO_ALVO : ACERTO_OUTRO);
                dano += porSegundo * passa * (i.atira() ? anda + bate : bate);
            }
            vivos.remove(0);
        }
        return dano;
    }

    public static boolean temChance(Eu eu, List<Inimigo> l) {
        return l.isEmpty() || danoEsperado(eu, l) <= eu.vida() - FOLGA;
    }

    private static final String LUTA = "(?:mat[ae]|atac|ataqu|lut[ae]|derrot|elimin|kill|attack|fight|slay)";
    private static final Pattern PEDE = Pattern.compile("\\b" + LUTA + "\\w*");
    private static final Pattern NEGA = Pattern.compile("\\b(?:nao|sem|don'?t|not|nunca|never|pare de|para de|stop)\\b[^.!?]{0,12}\\b" + LUTA);

    /** Did the owner himself ask for a fight in this line? Then it goes, after a warning. */
    public static boolean pedeLuta(String fala) {
        if (fala == null) return false;
        String f = java.text.Normalizer.normalize(fala, java.text.Normalizer.Form.NFD).replaceAll("\\p{M}", "").toLowerCase(Locale.ROOT);
        return PEDE.matcher(f).find() && !NEGA.matcher(f).find();
    }
}
