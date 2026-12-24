package com.kxinha.claudecompanion.bot;

/**
 * What to do next in a tree cut in a group, up a tower or not. One rule above all: while there is a log left above, the
 * tower only grows. Taking it down to pick up drops means building it again, one higher each time. Pure.
 */
public final class ArvoreAlta {
    private ArvoreAlta() {}

    public enum Passo { CORTAR, SUBIR, RECOLHER, DESCER, DESMONTAR, OUTRA_ARVORE }

    /**
     * torre: blocks of its own it stands on. alcanca: a log is in reach from here. restam: logs of this tree left, on its list
     * or just seen above. alta: the lowest of them is out of reach from the ground. noPe: drops at the foot. material: blocks
     * it can climb with. subir: blocks the climb still takes. sumindo: the drops below are about to disappear and are worth a
     * new tower. semVia: no way up was found. desceu: it already came down once for material in this tree.
     */
    public record Vista(int torre, boolean alcanca, int restam, boolean alta, int noPe, int material, int subir, boolean sumindo, boolean semVia, boolean desceu) {}

    /** Farthest a leaf of a tree is from its logs. */
    static final double FOLHA = 7;

    /**
     * A leaf of the tree it is cutting: near one of its logs (cut or not) and nearer to it than to any other log around, a
     * neighbour's or a cabin's. In doubt it is not. Distances in blocks; alheia: infinite when there is none.
     */
    public static boolean folhaDaArvore(double propria, double alheia) {
        return propria <= FOLHA && propria < alheia;
    }

    /**
     * A log lies on leaves within reach: drop it by breaking them, or walk over for it? It is wanted up here only while the
     * climb lacks blocks, and only until a walk to it failed.
     */
    public static boolean derruba(boolean emCimaDaTorre, int restam, int material, int subir, boolean caminhoFalhou) {
        return !emCimaDaTorre || restam == 0 || material >= subir || caminhoFalhou;
    }

    public static Passo decidir(Vista v) {
        if (v.alcanca()) return Passo.CORTAR;
        if (v.restam() == 0) return v.torre() > 0 ? Passo.DESMONTAR : Passo.OUTRA_ARVORE;
        if (v.torre() == 0) return v.alta() && v.noPe() > 0 && (v.material() < v.subir() || v.semVia()) ? Passo.RECOLHER : Passo.SUBIR;
        if (v.noPe() > 0 && (v.sumindo() || v.semVia() && v.material() == 0 && !v.desceu())) return Passo.DESCER;
        return Passo.SUBIR;
    }
}
