package com.kxinha.claudecompanion.bot;

/**
 * Can some part of a block be seen, and so hit, from a cell the bot would stand in? Tries the middle and the corners of
 * every face turned to the eyes, from the middle of the cell and leaning a little towards the block, as a player at the
 * rim of a hole does. Pure: what is in the way comes from outside.
 */
public final class Visada {
    private Visada() {}

    static final double OLHOS = 1.62;
    /** How far the body can lean without leaving its cell, 0.6 wide in 1. */
    static final double INCLINA = 0.2;
    private static final double CANTO = 0.4;

    /** What stands in this cell cuts the line from a to b. */
    public interface Corta {
        boolean corta(int x, int y, int z, double[] a, double[] b);
    }

    /** x, y, z: the feet; bx, by, bz: the block. The two cells of the body never count as in the way: it digs them to get there. */
    public static boolean ve(int x, int y, int z, int bx, int by, int bz, Corta c) {
        return linha(x, y, z, bx, by, bz, c, null) != null;
    }

    /** The first cell of what is soft (leaves) on a line that nothing hard cuts: clearing it opens the view. Null when some line is free already, or none can be. */
    public static int[] primeiroMole(int x, int y, int z, int bx, int by, int bz, Corta duro, Corta mole) {
        if (ve(x, y, z, bx, by, bz, (cx, cy, cz, a, b) -> duro.corta(cx, cy, cz, a, b) || mole.corta(cx, cy, cz, a, b))) return null;
        int[] r = linha(x, y, z, bx, by, bz, duro, mole);
        return r == null || r.length == 0 ? null : r;
    }

    /** From the eyes to the nearest point of the block at bx, by, bz. */
    public static double ateBloco(double ox, double oy, double oz, int bx, int by, int bz) {
        double dx = Math.max(0, Math.max(bx - ox, ox - bx - 1)), dy = Math.max(0, Math.max(by - oy, oy - by - 1)), dz = Math.max(0, Math.max(bz - oz, oz - bz - 1));
        return Math.sqrt(dx * dx + dy * dy + dz * dz);
    }

    private static final int[] NADA = {};

    /** Tries every line; on the first that c does not cut, the first cell of mole on it (NADA when there is none). Null when all are cut. */
    private static int[] linha(int x, int y, int z, int bx, int by, int bz, Corta c, Corta mole) {
        double dx = bx - x, dz = bz - z;
        for (int i = 0; i < (dx == 0 && dz == 0 ? 1 : 2); i++) {
            double[] olho = {x + 0.5 + i * INCLINA * Math.signum(dx), y + OLHOS, z + 0.5 + i * INCLINA * Math.signum(dz)};
            double[] meio = {bx + 0.5, by + 0.5, bz + 0.5};
            for (int e = 0; e < 3; e++) {
                double lado = olho[e] - meio[e];
                if (Math.abs(lado) <= 0.5) continue; // neither face of this axis is turned to the eyes
                int u = (e + 1) % 3, v = (e + 2) % 3;
                for (int k = 0; k < 5; k++) {
                    double[] p = meio.clone();
                    p[e] += 0.499 * Math.signum(lado);
                    if (k > 0) {
                        p[u] += (k & 1) == 0 ? -CANTO : CANTO;
                        p[v] += k <= 2 ? -CANTO : CANTO;
                    }
                    if (corte(olho, p, x, y, z, bx, by, bz, c) != null) continue;
                    int[] m = mole == null ? null : corte(olho, p, x, y, z, bx, by, bz, mole);
                    return m == null ? NADA : m;
                }
            }
        }
        return null;
    }

    /** Walks the cells of the line one by one, up to the block: the first that c cuts, or null. */
    private static int[] corte(double[] a, double[] b, int x, int y, int z, int bx, int by, int bz, Corta c) {
        int[] n = new int[3], passo = new int[3];
        double[] t = new double[3], dt = new double[3];
        for (int e = 0; e < 3; e++) {
            double d = b[e] - a[e];
            n[e] = (int) Math.floor(a[e]);
            passo[e] = (int) Math.signum(d);
            dt[e] = d == 0 ? Double.POSITIVE_INFINITY : 1 / Math.abs(d);
            t[e] = d == 0 ? Double.POSITIVE_INFINITY : (d > 0 ? n[e] + 1 - a[e] : a[e] - n[e]) * dt[e];
        }
        for (int i = 0; i < 64; i++) {
            if (n[0] == bx && n[1] == by && n[2] == bz) return null;
            boolean corpo = n[0] == x && n[2] == z && (n[1] == y || n[1] == y + 1);
            if (!corpo && c.corta(n[0], n[1], n[2], a, b)) return n;
            int e = t[0] < t[1] ? t[0] < t[2] ? 0 : 2 : t[1] < t[2] ? 1 : 2;
            if (t[e] > 1) return null;
            n[e] += passo[e];
            t[e] += dt[e];
        }
        return n;
    }

    /** Room a blow needs around the look: with none, it went through the seam where two walls meet at a corner. More than this and it no longer fits the gap under a slab at head height. */
    public static final double FOLGA = 0.04;

    /** The look from a to b, and four beside it (left, right, over, under), FOLGA away: each one {ax, ay, az, bx, by, bz}. */
    public static double[][] comFolga(double ax, double ay, double az, double bx, double by, double bz) {
        double dx = bx - ax, dy = by - ay, dz = bz - az, plano = Math.hypot(dx, dz), todo = Math.sqrt(dx * dx + dy * dy + dz * dz);
        double lx = 1, lz = 0; // straight up or down: any side
        if (plano > 1e-6) {
            lx = -dz / plano;
            lz = dx / plano;
        }
        double cx = 0, cy = 1, cz = 0;
        if (todo > 1e-6) { // side x look
            cx = -lz * dy / todo;
            cy = (lz * dx - lx * dz) / todo;
            cz = lx * dy / todo;
        }
        double[][] r = new double[5][];
        double[][] o = {{0, 0, 0}, {lx, 0, lz}, {-lx, 0, -lz}, {cx, cy, cz}, {-cx, -cy, -cz}};
        for (int i = 0; i < 5; i++) {
            double x = o[i][0] * FOLGA, y = o[i][1] * FOLGA, z = o[i][2] * FOLGA;
            r[i] = new double[]{ax + x, ay + y, az + z, bx + x, by + y, bz + z};
        }
        return r;
    }
}
