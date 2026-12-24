package com.kxinha.claudecompanion.bot;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Set;

/**
 * Regras puras da lava (Java 17, sem net.minecraft): a lava que escorre leva ate a fonte, onde e seguro ficar em pe
 * e onde a agua transforma a fonte em obsidiana.
 */
public final class LavaRegra {
    private LavaRegra() {}

    public static final int FONTE = 9, CAINDO = 8, NADA = 0;
    private static final int[][] LADOS = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}};

    /** O mundo visto por estas regras. Celula nao carregada: lava NADA e nao vazia. */
    public interface Mundo {
        /** NADA, 1 a 7 (escorrendo, mais alto = mais perto da fonte), CAINDO ou FONTE. */
        int lava(int x, int y, int z);

        /** A agua pode ocupar: ar, planta fina ou lava que escorre. */
        boolean vazia(int x, int y, int z);

        /** A lava pode entrar: ar ou planta fina, sem nenhum fluido (agua segura a lava). */
        default boolean escorre(int x, int y, int z) {
            return vazia(x, y, z) && lava(x, y, z) == NADA;
        }
    }

    /** O mundo com o que o corpo precisa para andar. */
    public interface Terreno extends Mundo {
        /** O corpo cabe na celula (ar, agua ou lava). */
        boolean corpo(int x, int y, int z);

        /** Ha onde pisar embaixo da celula. */
        boolean chao(int x, int y, int z);
    }

    public record Pos(int x, int y, int z) {}

    /**
     * Do ponto (com lava) ate a fonte: sobe quando ha lava em cima, senao vai ao vizinho de nivel maior. A lista comeca no
     * ponto e termina na fonte; vazia quando o rastro se perde (lava secando, ou parte nao carregada).
     */
    public static List<Pos> seguir(Mundo m, int x, int y, int z, int maxPassos) {
        List<Pos> r = new ArrayList<>();
        for (int i = 0; i <= maxPassos; i++) {
            int aqui = m.lava(x, y, z);
            if (aqui == NADA) return List.of();
            r.add(new Pos(x, y, z));
            if (aqui == FONTE) return r;
            if (m.lava(x, y + 1, z) != NADA) {
                y++;
                continue;
            }
            int melhor = aqui, nx = x, nz = z;
            for (int[] d : LADOS) {
                int v = m.lava(x + d[0], y, z + d[1]);
                if (v > melhor) {
                    melhor = v;
                    nx = x + d[0];
                    nz = z + d[1];
                }
            }
            if (melhor == aqui) return List.of();
            x = nx;
            z = nz;
        }
        return List.of();
    }

    /** Pes e cabeca sem lava dentro, ao lado ou em cima: ela nao escorre para onde ele pisa. O chao e conferido a parte. */
    public static boolean segura(Mundo m, int x, int y, int z) {
        for (int dy = 0; dy <= 1; dy++) {
            if (m.lava(x, y + dy, z) != NADA) return false;
            for (int[] d : LADOS) if (m.lava(x + d[0], y + dy, z + d[1]) != NADA) return false;
        }
        return m.lava(x, y + 2, z) == NADA;
    }

    /**
     * Celulas de onde a agua transforma a fonte, da melhor para a pior: em cima, aos lados, e na margem um acima (a agua
     * escorre para cima da fonte). So geometria: quem chama confere se a celula esta vazia e se da para clicar.
     */
    public static List<Pos> ondeAgua(Mundo m, int x, int y, int z) {
        List<Pos> r = new ArrayList<>();
        r.add(new Pos(x, y + 1, z));
        for (int[] d : LADOS) if (m.lava(x + d[0], y, z + d[1]) != FONTE) r.add(new Pos(x + d[0], y, z + d[1]));
        if (m.vazia(x, y + 1, z)) for (int[] d : LADOS) if (m.lava(x + d[0], y, z + d[1]) == NADA) r.add(new Pos(x + d[0], y + 1, z + d[1]));
        return r;
    }

    /**
     * Celulas onde a lava de agora ainda pode chegar, com o terreno como esta: cai enquanto puder e, no chao, anda para
     * todos os lados perdendo "queda" de nivel por bloco (2 no mundo normal, 1 no Nether). O jogo prefere o buraco mais
     * perto; aqui conta todos os lados, entao sobra, nunca falta.
     */
    public static Set<Pos> alcance(Mundo m, Iterable<Pos> lava, int queda, int max) {
        Map<Pos, Integer> forca = new HashMap<>();
        Set<Pos> novas = new HashSet<>();
        PriorityQueue<Object[]> fila = new PriorityQueue<>((a, b) -> Integer.compare((Integer) b[1], (Integer) a[1]));
        for (Pos p : lava) {
            int v = m.lava(p.x(), p.y(), p.z());
            if (v == NADA) continue;
            forca.put(p, Math.min(8, v));
            fila.add(new Object[]{p, Math.min(8, v)});
        }
        while (!fila.isEmpty() && novas.size() < max) {
            Object[] e = fila.poll();
            Pos p = (Pos) e[0];
            int f = (Integer) e[1];
            if (f < forca.get(p)) continue;
            Pos b = new Pos(p.x(), p.y() - 1, p.z());
            boolean caiu = m.escorre(b.x(), b.y(), b.z());
            if (caiu) chega(b, 8, forca, novas, fila);
            boolean fonte = m.lava(p.x(), p.y(), p.z()) == FONTE;
            if (!fonte && (caiu || m.lava(b.x(), b.y(), b.z()) != NADA)) continue;
            int n = f - queda;
            if (n <= 0) continue;
            for (int[] d : LADOS) {
                Pos q = new Pos(p.x() + d[0], p.y(), p.z() + d[1]);
                int v = m.lava(q.x(), q.y(), q.z());
                if (v == NADA ? m.escorre(q.x(), q.y(), q.z()) : v < CAINDO) chega(q, n, forca, novas, fila);
            }
        }
        return novas;
    }

    private static void chega(Pos q, int n, Map<Pos, Integer> forca, Set<Pos> novas, PriorityQueue<Object[]> fila) {
        if (forca.getOrDefault(q, 0) >= n) return;
        if (!forca.containsKey(q)) novas.add(q);
        forca.put(q, n);
        fila.add(new Object[]{q, n});
    }

    /** O mesmo mundo, contando como lava tambem as celulas onde ela ainda vai chegar. */
    public static Mundo comAlcance(Mundo m, Set<Pos> alcance) {
        return new Mundo() {
            @Override public int lava(int x, int y, int z) {
                int v = m.lava(x, y, z);
                return v != NADA ? v : alcance.contains(new Pos(x, y, z)) ? 1 : NADA;
            }

            @Override public boolean vazia(int x, int y, int z) {
                return m.vazia(x, y, z);
            }
        };
    }

    /** Lava nos pes ou na cabeca. */
    public static boolean noCorpo(Mundo m, int x, int y, int z) {
        return m.lava(x, y, z) != NADA || m.lava(x, y + 1, z) != NADA;
    }

    /**
     * Saida a pe de verdade (parede conta, degrau de 1 sobe, queda de ate 3): do ponto ate a celula firme mais barata onde
     * a lava nao esta, nao encosta e nao vai chegar. Lava no meio custa caro; o caminho por onde ele veio custa menos.
     * Um bloco que ele mesmo pos no meio da lava (ilha) so vale se nao houver terra. Sem nenhuma, a celula firme mais
     * barata sem lava agora. Vazia se nem isso. A lista comeca no ponto.
     */
    public static List<Pos> fuga(Terreno t, Set<Pos> alcance, Pos de, Set<Pos> trilha, Set<Pos> ilha, int raio, int max) {
        Mundo m2 = comAlcance(t, alcance);
        Map<Pos, Double> custo = new HashMap<>();
        Map<Pos, Pos> pai = new HashMap<>();
        Set<Pos> fechadas = new HashSet<>();
        PriorityQueue<Object[]> fila = new PriorityQueue<>((a, b) -> Double.compare((Double) a[1], (Double) b[1]));
        custo.put(de, 0.0);
        fila.add(new Object[]{de, 0.0});
        Pos reserva = null, naIlha = null;
        while (!fila.isEmpty() && fechadas.size() < max) {
            Pos p = (Pos) fila.poll()[0];
            if (!fechadas.add(p)) continue;
            int x = p.x(), y = p.y(), z = p.z();
            if (t.chao(x, y, z)) {
                if (segura(m2, x, y, z)) {
                    if (!ilha.contains(p)) return volta(pai, p);
                    if (naIlha == null) naIlha = p;
                }
                if (reserva == null && !noCorpo(t, x, y, z) && !p.equals(de)) reserva = p;
            }
            List<Pos> viz = new ArrayList<>();
            if (t.lava(x, y, z) != NADA && cabe(t, x, y + 1, z) && t.lava(x, y + 1, z) != NADA) viz.add(new Pos(x, y + 1, z));
            for (int[] d : LADOS) {
                int nx = x + d[0], nz = z + d[1];
                if (cabe(t, nx, y, nz)) {
                    int ny = y;
                    while (ny > y - 3 && !t.chao(nx, ny, nz) && t.lava(nx, ny, nz) == NADA && t.corpo(nx, ny - 1, nz)) ny--;
                    if (t.chao(nx, ny, nz) || t.lava(nx, ny, nz) != NADA) viz.add(new Pos(nx, ny, nz));
                } else if (t.corpo(x, y + 2, z) && cabe(t, nx, y + 1, nz) && t.chao(nx, y + 1, nz)) viz.add(new Pos(nx, y + 1, nz));
            }
            for (Pos n : viz) {
                if (Math.abs(n.x() - de.x()) > raio || Math.abs(n.y() - de.y()) > raio || Math.abs(n.z() - de.z()) > raio) continue;
                double c = custo.get(p) + (trilha.contains(n) ? 0.8 : 1) + (n.y() > y ? 1 : 0) + (noCorpo(t, n.x(), n.y(), n.z()) ? 6 : noCorpo(m2, n.x(), n.y(), n.z()) ? 1 : 0);
                if (c >= custo.getOrDefault(n, Double.MAX_VALUE)) continue;
                custo.put(n, c);
                pai.put(n, p);
                fila.add(new Object[]{n, c});
            }
        }
        if (naIlha != null) return volta(pai, naIlha);
        return reserva == null ? List.of() : volta(pai, reserva);
    }

    private static boolean cabe(Terreno t, int x, int y, int z) {
        return t.corpo(x, y, z) && t.corpo(x, y + 1, z);
    }

    private static List<Pos> volta(Map<Pos, Pos> pai, Pos fim) {
        LinkedList<Pos> r = new LinkedList<>();
        for (Pos p = fim; p != null; p = pai.get(p)) r.addFirst(p);
        return r;
    }

    /** Trechos que escorrem no caminho ate a fonte, do mais perto dela para o mais longe: tapar um seca o resto. */
    public static List<Pos> ondeCortar(Mundo m, List<Pos> caminho) {
        List<Pos> r = new ArrayList<>();
        for (int i = caminho.size() - 1; i >= 0; i--) {
            Pos p = caminho.get(i);
            int v = m.lava(p.x(), p.y(), p.z());
            if (v != NADA && v != FONTE) r.add(p);
        }
        return r;
    }
}
