package com.kxinha.claudecompanion.bot;

import java.util.Arrays;
import java.util.PriorityQueue;

/**
 * Keeps the max nearest of the blocks offered, and tells what need not be looked at any more. Looking for stone within
 * 48 blocks found hundreds of thousands of blocks, kept them all and sorted them to use 24. Pure.
 */
public final class MaisPerto {
    private final int max;
    /** {distance, order, block}, the farthest first. */
    private final PriorityQueue<long[]> fila = new PriorityQueue<>((a, b) -> a[0] != b[0] ? Long.compare(b[0], a[0]) : Long.compare(b[1], a[1]));

    public MaisPerto(int max) {
        this.max = max;
    }

    /** Something this far may still get in. Equal is not enough to say no: the order decides ties. */
    public boolean cabe(long dist) {
        return max > 0 && (fila.size() < max || dist <= fila.peek()[0]);
    }

    /** ordem: which one goes first when they are as far. */
    public void poe(long dist, long ordem, long bloco) {
        if (!cabe(dist)) return;
        if (fila.size() == max) {
            long[] pior = fila.peek();
            if (dist == pior[0] && ordem > pior[1]) return;
            fila.poll();
        }
        fila.add(new long[]{dist, ordem, bloco});
    }

    /** The blocks, nearest first. */
    public long[] lista() {
        long[][] l = fila.toArray(new long[0][]);
        Arrays.sort(l, (a, b) -> a[0] != b[0] ? Long.compare(a[0], b[0]) : Long.compare(a[1], b[1]));
        long[] out = new long[l.length];
        for (int i = 0; i < l.length; i++) out[i] = l[i][2];
        return out;
    }

    /** How far x is from the stretch from a to b, 0 inside. */
    public static long fora(int x, int a, int b) {
        return x < a ? a - x : x > b ? x - b : 0;
    }
}
