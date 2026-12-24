package com.kxinha.claudecompanion.bot;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.PriorityQueue;
import java.util.Set;

/**
 * Mining in groups: break everything in reach first, then pick the drops up together from the spot that
 * takes the most of them. Tells when that must not wait. Distances in blocks, times in ticks. Pure.
 */
public final class GrupoMina {
    private GrupoMina() {}

    /** Targets handed to the path search: the real way there picks one of them, not the straight line. */
    public static final int CANDIDATOS = 12;
    /** Lava, fire, cactus or the void this close to a drop: pick it up now. */
    public static final int PERIGO = 4;
    /** A monster this close to the bot. */
    public static final double INIMIGO = 12;
    /** Fewer free slots than this. */
    public static final int ESPACOS = 3;
    /** A drop disappears after 6000 ticks; from 2400 (2 min) on it does not wait any longer. */
    public static final int IDADE = 2400;
    /** Going on would leave a drop farther behind than this. */
    public static final double LONGE = 6;
    /**
     * Pickup from the middle of a cell. The game's box reaches 1.3 blocks to each side of the body; the walk may stop 0.3
     * off the middle, so only 1 is counted. Up and down: half a block below the feet to the top of the head.
     */
    static final double LADO = 1.0, ABAIXO = 0.5, ACIMA = 2.0;

    /** A drop on the ground: where, how long it has been there, and what is around it. */
    public record Item(double x, double y, double z, int idade, boolean corrente, boolean perigo) {}

    /** A cell where the feet can be. */
    public record Cel(int x, int y, int z) {}

    /** What the bot could walk or dig through around it, without putting anything down. */
    public interface Terreno {
        /** Nothing solid there. */
        boolean aberto(int x, int y, int z);
        /** Not open, but it may dig it away. */
        boolean cavavel(int x, int y, int z);
        /** Feet there do not fall: ground under them, water or a ladder. */
        boolean apoio(int x, int y, int z);
        /** Lava, fire and the like: what lands there is lost. */
        boolean perigo(int x, int y, int z);
        /** A ladder or water: up and down in place. */
        boolean sobe(int x, int y, int z);
    }

    /** A drop that falls farther than this is not worth the trip, or never lands. */
    static final int QUEDA = 5;

    /** Height of the cell where something let go at x y z comes to rest, or null when it falls too far or onto something that burns it. */
    static Integer pouso(Terreno t, int x, int y, int z) {
        for (int i = 0; i <= QUEDA; i++) if (!t.aberto(x, y - i - 1, z)) return t.perigo(x, y - i - 1, z) ? null : y - i;
        return null;
    }

    private static final int[][] LADOS = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}};

    /** The block has an open side over a deep fall: its drop may jump out there and be lost. */
    public static boolean beira(Terreno t, int x, int y, int z) {
        for (int[] d : LADOS) if (t.aberto(x + d[0], y, z + d[1]) && pouso(t, x + d[0], y, z + d[1]) == null) return true;
        return false;
    }

    /**
     * Where the bot could go to pick a drop up, from where it stands and without putting blocks down. Each question goes
     * on from the cells already looked at, the nearest to the drop first, so a yes takes a handful of them.
     * It is an estimate: jumps over gaps are not in it, so a no means "get closer first", not "impossible".
     */
    public static final class Alcance {
        /** How far around it looks; cells for one question; cells in all. */
        static final int RAIO = 7, POR_PERGUNTA = 300, MAXIMO = 900;
        private final Terreno t;
        private final Cel de;
        private final Set<Cel> vistos = new HashSet<>();
        private final List<Cel> prontos = new ArrayList<>();
        /** Cells it can stand in, not looked around from yet. */
        private List<Cel> borda = new ArrayList<>();

        public Alcance(Terreno t, Cel de) {
            this.t = t;
            this.de = de;
            vistos.add(de);
            borda.add(de);
        }

        private boolean livre(int x, int y, int z) {
            return t.aberto(x, y, z) || t.cavavel(x, y, z);
        }

        private boolean corpo(int x, int y, int z) {
            return livre(x, y, z) && livre(x, y + 1, z);
        }

        private void vai(Collection<Cel> fila, int x, int y, int z) {
            if (Math.abs(x - de.x()) > RAIO || Math.abs(y - de.y()) > RAIO || Math.abs(z - de.z()) > RAIO || !t.apoio(x, y, z)) return;
            Cel c = new Cel(x, y, z);
            if (vistos.add(c)) fila.add(c);
        }

        /** Adds the cells one step away from c. */
        private void abre(Cel c, Collection<Cel> fila) {
            prontos.add(c);
            int x = c.x(), y = c.y(), z = c.z();
            for (int[] d : LADOS) {
                int nx = x + d[0], nz = z + d[1];
                if (livre(x, y + 2, z) && corpo(nx, y + 1, nz)) vai(fila, nx, y + 1, nz);
                if (!corpo(nx, y, nz)) continue;
                vai(fila, nx, y, nz);
                for (int q = 1; q <= 3 && livre(nx, y - q, nz); q++) vai(fila, nx, y - q, nz);
            }
            if (t.sobe(x, y, z)) {
                if (corpo(x, y + 1, z)) vai(fila, x, y + 1, z);
                if (corpo(x, y - 1, z)) vai(fila, x, y - 1, z);
            }
        }

        /** From this cell the body takes an item lying at the bottom of x y z. */
        private static boolean pega(Cel c, int x, int y, int z) {
            int dy = y - c.y();
            return Math.abs(c.x() - x) + Math.abs(c.z() - z) <= 1 && dy >= -1 && dy <= 2;
        }

        private boolean chega(int x, int y, int z) {
            for (Cel c : prontos) if (pega(c, x, y, z)) return true;
            PriorityQueue<Cel> fila = new PriorityQueue<>(Comparator.comparingInt(
                    c -> 2 * (Math.abs(c.x() - x) + Math.abs(c.y() - y) + Math.abs(c.z() - z)) + (t.aberto(c.x(), c.y(), c.z()) ? 0 : 1)));
            fila.addAll(borda);
            boolean achou = false;
            for (int n = 0; !achou && n < POR_PERGUNTA && prontos.size() < MAXIMO && !fila.isEmpty(); n++) {
                Cel c = fila.poll();
                achou = pega(c, x, y, z);
                abre(c, fila);
            }
            borda = new ArrayList<>(fila);
            return achou;
        }

        /** The drop of the block at x y z can be picked up, where it falls straight down once the block is gone. */
        public boolean recolhe(int x, int y, int z) {
            Integer chao = pouso(t, x, y, z);
            return chao != null && chega(x, chao, z);
        }

        /** The same, also when it jumps out to an open side. */
        public boolean recolheCerto(int x, int y, int z) {
            if (!recolhe(x, y, z)) return false;
            for (int[] d : LADOS) if (t.aberto(x + d[0], y, z + d[1]) && !recolhe(x + d[0], y, z + d[1])) return false;
            return true;
        }
    }

    /** What falls when the block at x y z is dug lands on who stands at c: the block is above the feet, in the same column. */
    public static boolean caiNele(Cel c, int x, int y, int z) {
        return c.x() == x && c.z() == z && y > c.y();
    }

    /**
     * Why these drops must be picked up now instead of in a group; null when they may wait. inimigo: distance to the
     * nearest monster (infinite for none). parada: where the bot would stand next, null when it is not leaving.
     */
    public static String motivoJa(List<Item> itens, double inimigo, int espacos, double[] parada) {
        if (itens.isEmpty()) return null;
        for (Item i : itens) {
            if (i.perigo()) return "perigo";
            if (i.corrente()) return "corrente";
        }
        if (inimigo <= INIMIGO) return "inimigo";
        if (espacos < ESPACOS) return "mochila";
        for (Item i : itens) if (i.idade() > IDADE) return "tempo";
        if (parada != null) for (Item i : itens) if (dist(i, parada[0], parada[1], parada[2]) > LONGE) return "afasta";
        return null;
    }

    /** About where the bot stops to break alvo coming straight from de: it needs to get only within alcance of it. */
    public static double[] parada(double[] de, double[] alvo, double alcance) {
        double dx = alvo[0] - de[0], dy = alvo[1] - de[1], dz = alvo[2] - de[2];
        double d = Math.sqrt(dx * dx + dy * dy + dz * dz);
        double f = d <= alcance ? 0 : (d - alcance) / d;
        return new double[]{de[0] + dx * f, de[1] + dy * f, de[2] + dz * f};
    }

    /** Drops the body touches standing in this cell. */
    public static int cobertos(List<Item> itens, Cel c) {
        int n = 0;
        for (Item i : itens) if (pega(i, c)) n++;
        return n;
    }

    private static boolean pega(Item i, Cel c) {
        double dy = i.y() - c.y();
        return Math.abs(i.x() - c.x() - 0.5) <= LADO && Math.abs(i.z() - c.z() - 0.5) <= LADO && dy >= -ABAIXO && dy <= ACIMA;
    }

    /** The cell that takes the most drops, the nearest one when several do. Null when none takes two: one drop is fetched as before. */
    public static Cel melhorPosicao(List<Item> itens, Collection<Cel> celulas, double px, double py, double pz) {
        Cel melhor = null;
        int mais = 1;
        double perto = Double.MAX_VALUE;
        for (Cel c : celulas) {
            int n = cobertos(itens, c);
            if (n < 2 || n < mais) continue;
            double d = Math.sqrt(sq(c.x() + 0.5 - px) + sq(c.y() - py) + sq(c.z() + 0.5 - pz));
            if (n > mais || d < perto) {
                melhor = c;
                mais = n;
                perto = d;
            }
        }
        return melhor;
    }

    static double dist(Item i, double x, double y, double z) {
        return Math.sqrt(sq(i.x() - x) + sq(i.y() - y) + sq(i.z() - z));
    }

    private static double sq(double v) {
        return v * v;
    }
}
