package com.kxinha.claudecompanion.bot;

import java.util.ArrayDeque;
import java.util.HashSet;
import java.util.Set;
import java.util.function.Predicate;

/**
 * Tree or construction. Order of authority: a block registered as placed is
 * construction, always; then the heuristic; when in doubt it is not cut (cutting a house is the costly mistake).
 * The owner's "force" passes over this (decided by the caller). Pure: the facts come from the game side.
 */
public final class ArvoreRegra {
    private ArvoreRegra() {}

    public enum Decisao { ARVORE, CONSTRUCAO, DUVIDA }

    /**
     * registrado: someone (a player or the bot) placed it, by the placement registry or this task's own list;
     * descascada: stripped log or a 6-sided bark block (_wood/_hyphae), which nature practically never makes;
     * eixoY: the log stands upright; copaNatural: following the trunk up, natural leaves (or nether wart) at the top;
     * chaoNatural: the lowest log of the trunk stands on dirt, grass, podzol, moss, mud or nylium;
     * deitadaEmLinha: lying log (X/Z) in a line of at least 2 on natural ground (a fallen tree);
     * encostaConstrucao: something built touches it, or any log joined to it face to face (ligadas).
     */
    public record Fatos(boolean registrado, boolean descascada, boolean eixoY, boolean copaNatural, boolean chaoNatural,
                        boolean deitadaEmLinha, boolean encostaConstrucao) {}

    public static Decisao decidir(Fatos f) {
        if (f.registrado() || f.descascada()) return Decisao.CONSTRUCAO;
        if (f.eixoY()) {
            if (f.copaNatural()) return f.encostaConstrucao() ? Decisao.DUVIDA : Decisao.ARVORE;
            // A trunk on natural ground without its crown (leaves decayed, burnt): maybe a tree, not sure.
            return f.chaoNatural() && !f.encostaConstrucao() ? Decisao.DUVIDA : Decisao.CONSTRUCAO;
        }
        // Lying log: a natural fallen tree only in a line on natural ground with nothing built touching it.
        return f.deitadaEmLinha() && !f.encostaConstrucao() ? Decisao.ARVORE : Decisao.CONSTRUCAO;
    }

    public record Ligadas(Set<GrupoMina.Cel> toras, boolean obra) {}

    /** More logs than this in one piece: no tree of the game, so in doubt. */
    public static final int MAIOR = 2000;

    /**
     * The logs joined face to face to this one, and whether something built touches any of them (N51: of a cabin's post only
     * the top log touches the planks, and all of it holds the cabin up). obra: judged on each of those logs.
     */
    public static Ligadas ligadas(GrupoMina.Cel de, Predicate<GrupoMina.Cel> tora, Predicate<GrupoMina.Cel> obra) {
        Set<GrupoMina.Cel> vistas = new HashSet<>();
        ArrayDeque<GrupoMina.Cel> fila = new ArrayDeque<>();
        vistas.add(de);
        fila.add(de);
        boolean achou = false;
        while (!fila.isEmpty()) {
            if (vistas.size() > MAIOR) return new Ligadas(vistas, true);
            GrupoMina.Cel c = fila.poll();
            achou = achou || obra.test(c);
            for (int i = 0; i < 6; i++) {
                int s = i % 2 == 0 ? 1 : -1;
                var n = new GrupoMina.Cel(c.x() + (i / 2 == 0 ? s : 0), c.y() + (i / 2 == 1 ? s : 0), c.z() + (i / 2 == 2 ? s : 0));
                if (!vistas.contains(n) && tora.test(n)) {
                    vistas.add(n);
                    fila.add(n);
                }
            }
        }
        return new Ligadas(vistas, achou);
    }

    /** It cuts only what is clearly a tree. */
    public static boolean cortar(Fatos f) {
        return decidir(f) == Decisao.ARVORE;
    }
}
