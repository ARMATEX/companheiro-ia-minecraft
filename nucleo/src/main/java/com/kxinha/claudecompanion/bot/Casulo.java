package com.kxinha.claudecompanion.bot;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Which blocks close the four sides and the roof around a player, in the order they can be put up. A block only goes against
 * another one: beside a ledge the side has nothing under it, and over the head there is nothing at all, so what holds them
 * goes first. On flat ground it closed; on a real slope one side never did, and it was killed in there (world 1, 8b). Pure.
 */
public final class Casulo {
    private Casulo() {}

    /** Is there something to put a block against, or to keep a monster out, in this cell? From its feet: x and z beside, y up. */
    public interface Solido {
        boolean em(int x, int y, int z);
    }

    /** Blocks it may take to hold one cell. */
    private static final int LONGE = 3;
    private static final int[][] VIZINHOS = {{0, -1, 0}, {1, 0, 0}, {-1, 0, 0}, {0, 0, 1}, {0, 0, -1}, {0, 1, 0}};

    /** lados: the four sides {x, z}, the one to close first in front. Empty when it is closed; null when some cell cannot be. */
    public static List<int[]> plano(Solido s, int[][] lados) {
        List<int[]> l = new ArrayList<>(), fazer = new ArrayList<>();
        Set<Long> postos = new HashSet<>();
        for (int[] d : lados) {
            fazer.add(new int[]{d[0], 0, d[1]});
            fazer.add(new int[]{d[0], 1, d[1]});
        }
        fazer.add(new int[]{0, 2, 0});
        for (int[] c : fazer) {
            if (tem(s, postos, c[0], c[1], c[2])) continue;
            List<int[]> caminho = caminho(s, postos, c);
            if (caminho == null) return null;
            for (int[] q : caminho) {
                postos.add(chave(q[0], q[1], q[2]));
                l.add(q);
            }
        }
        return l;
    }

    /** From something solid to this cell, the cell last. */
    private static List<int[]> caminho(Solido s, Set<Long> postos, int[] c) {
        ArrayDeque<int[]> fila = new ArrayDeque<>();
        Map<Long, int[]> veio = new HashMap<>();
        fila.add(c);
        veio.put(chave(c[0], c[1], c[2]), null);
        while (!fila.isEmpty()) {
            int[] q = fila.poll();
            for (int[] v : VIZINHOS) if (tem(s, postos, q[0] + v[0], q[1] + v[1], q[2] + v[2])) {
                List<int[]> r = new ArrayList<>();
                for (int[] a = q; a != null; a = veio.get(chave(a[0], a[1], a[2]))) r.add(a);
                return r;
            }
            int longe = Math.abs(q[0] - c[0]) + Math.abs(q[1] - c[1]) + Math.abs(q[2] - c[2]);
            if (longe >= LONGE) continue;
            for (int[] v : VIZINHOS) {
                int[] n = {q[0] + v[0], q[1] + v[1], q[2] + v[2]};
                boolean corpo = n[0] == 0 && n[2] == 0 && (n[1] == 0 || n[1] == 1);
                if (corpo || veio.containsKey(chave(n[0], n[1], n[2]))) continue;
                veio.put(chave(n[0], n[1], n[2]), q);
                fila.add(n);
            }
        }
        return null;
    }

    private static boolean tem(Solido s, Set<Long> postos, int x, int y, int z) {
        return postos.contains(chave(x, y, z)) || s.em(x, y, z);
    }

    private static long chave(int x, int y, int z) {
        return (x + 512L) << 40 | (y + 512L) << 20 | z + 512L;
    }
}
