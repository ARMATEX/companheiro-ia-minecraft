package com.kxinha.claudecompanion.bot;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.block.state.BlockState;

/**
 * Incremental A* over block positions where the bot's feet can be. Runs a budget of nodes per server tick.
 * Moves: walk, diagonal, step up, drop down, swim, climb ladders, and when allowed dig through natural terrain
 * (sideways, stairs up and down, and straight down only as a last resort). Going deep it digs a straight staircase like
 * a player does, never a shaft it cannot see the bottom of and cannot walk back up. With dirt or cobblestone in the bag
 * it also bridges gaps and pillars up one block at a time, like a player crossing a ravine or climbing out of a hole.
 * Gaps of one or two blocks are jumped. Costs are ticks (CustoRota): the time of the move plus a separate part for risk.
 */
final class PathSearch {
    static final byte WALK = 0, UP = 1, DOWN = 2, SWIM = 3, CLIMB = 4, DIG_DOWN = 5, BRIDGE = 6, PILLAR = 7, JUMP = 8;

    interface Goal {
        boolean reached(int x, int y, int z);

        double h(int x, int y, int z);

        /** The spot it heads for, or null when the height is open. Lets a deep target pull the search down. */
        default double[] target() {
            return null;
        }

        /** The target is under the open sky: the way down to it is a slope to walk, not rock to dig. */
        default boolean aberto(World w) {
            double[] t = target();
            return t != null && w.aberto((int) Math.floor(t[0]), (int) Math.floor(t[1]), (int) Math.floor(t[2]));
        }

        /** The targets it is made of when any one of them will do (reachAny), else null. */
        default List<Goal> partes() {
            return null;
        }

        /** The block this cell is good for: the one hit from here, else the nearest one. Null for goals without blocks. */
        default BlockPos alvo(int x, int y, int z) {
            return null;
        }
    }

    record Step(int x, int y, int z, byte move) {
        BlockPos pos() {
            return new BlockPos(x, y, z);
        }
    }

    /** custo is in steps, the unit of the user's rules; tempo and risco, its two parts, in ticks. naMao: blocks that ask for a tool it digs by hand, and how long they take, up to and with each step. nos: cells searched. alvo: the block it leads to, or got nearest to. */
    record Result(List<Step> steps, boolean partial, String error, double custo, int protegidos, double tempo, double risco, int nos, BlockPos alvo,
                  int[] naMao, double[] ticksNaMao) {

        boolean ok() {
            return error == null;
        }
    }

    private static final class N {
        final int x, y, z;
        double g, f, h;
        /** The part of g that is risk, not time. */
        double risco;
        N parent;
        byte move;
        boolean closed;
        /** Blocks placed on the way here, bridging or pillaring. */
        int used;
        /** Blocks dug on the way here that need the right tool, and whether this very step dug. */
        int gasto;
        int naMao;
        double ticksNaMao;
        boolean cavou;
        /** Junk blocks dug on the way here, and steps since the last one it dug (9: none near). */
        int ganho;
        byte semCavar;
        /** Reached by digging a stair step down, in this direction. */
        boolean stair;
        byte sdx, sdz;
        /** Steps in a row with the head under water, the air it has used up. */
        byte under;
        /** Water here, or water will flow in once it is dug. */
        boolean wet;

        N(int x, int y, int z) {
            this.x = x;
            this.y = y;
            this.z = z;
        }
    }

    private static final int[][] DIRS = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}, {1, 1}, {1, -1}, {-1, 1}, {-1, -1}};
    /** Cells in a row it may plan with the head under water: a breath lasts 15 seconds and swimming down is slow. */
    private static final int AIR_STEPS = 8;

    private final World w;
    private final ServerPlayer p;
    private final Goal goal;
    private final boolean dig;
    private final int maxNodes;
    /** Throwaway blocks it may place on this path (free junk first, then the task's or reserved ones). */
    private final int blocks;
    /** Of those, the free junk; the rest is what a task collects or reserved: allowed only at a much higher cost. */
    private final int livres;
    /**
     * Extra ticks of putting down a block a task needs, worked out by Nav: cheap when it is
     * put back (the task collects that very item at the destination) or taken back (the mining sweep takes down what
     * it pillared or bridged with), up to 100 steps of detour when it is left behind.
     */
    private final double custoProtegido;
    /** Free junk: what it digs on the way counts as material too. */
    private final java.util.function.Predicate<net.minecraft.world.item.ItemStack> livre;
    /** Some target is higher up: only then the blocks it digs are worth counting. */
    private boolean sobe;
    /** Sprinting needs food above 6; a two block gap needs a sprint jump. */
    private final boolean sprint;
    private final Map<Long, N> nodes = new HashMap<>();
    private final PriorityQueue<N> open = new PriorityQueue<>((a, b) -> Double.compare(a.f, b.f));
    private final Map<BlockState, Quebra> digCost = new IdentityHashMap<>();
    /** Ticks per block of the straight line still to go (the fastest pace it has, times the weight). */
    private final double porBloco;
    /** The goal, or each of its targets; the height of each and the ticks per level down to it. */
    private final Goal[] metas;
    private final double[] metaY, porNivel;
    /** Same, the ticks per level up to it from under the ground. */
    private final double[] subida;
    /** Digging time under water. */
    private final double submerso;
    private final List<double[]> inimigos = new ArrayList<>();
    private final N start;
    private N best;
    private int expanded;

    PathSearch(World w, ServerPlayer p, BlockPos from, Goal goal, boolean dig, int maxNodes) {
        this(w, p, from, goal, dig, maxNodes, false, CustoBloco.NAO_RECUPERAVEL);
    }

    /** semProtegido: only free junk may go down (picking up drops, and the 2nd search that measures the detour). */
    PathSearch(World w, ServerPlayer p, BlockPos from, Goal goal, boolean dig, int maxNodes, boolean semProtegido, double custoProtegido) {
        this.w = w;
        this.p = p;
        this.goal = goal;
        this.dig = dig;
        this.maxNodes = maxNodes;
        // Only free junk counts for bridges and pillars: without it the search prefers walking and climbing down.
        this.livre = Inv.entulhoLivre(p);
        this.livres = dig ? Math.min(64, Inv.count(p, livre)) : 0;
        this.blocks = !dig ? 0 : semProtegido ? livres : Math.min(64, Inv.count(p, Inv.colocavel(p)));
        this.sprint = podeCorrer(p);
        // Left behind: steps of detour, at the pace it would walk them. Taken back: real time, counted at walking pace.
        this.custoProtegido = CustoRota.ticks(custoProtegido, sprint && custoProtegido >= CustoBloco.NAO_RECUPERAVEL);
        this.submerso = p.getAttributeValue(net.minecraft.world.entity.ai.attributes.Attributes.SUBMERGED_MINING_SPEED) >= 1 ? 1 : CustoRota.SUBMERSO;
        List<Goal> partes = goal.partes();
        this.metas = partes == null ? new Goal[]{goal} : partes.toArray(new Goal[0]);
        this.metaY = new double[metas.length];
        this.porNivel = new double[metas.length];
        this.subida = new double[metas.length];
        int pedra = dig ? Inv.breakTicks(p, net.minecraft.world.level.block.Blocks.STONE.defaultBlockState(), 1.5f) : 0;
        // Under the ground, and with no ladder at hand to climb out by.
        boolean soterrado = dig && !w.aberto(from.getX(), from.getY() + 1, from.getZ()) && !escadaPerto(from);
        for (int i = 0; i < metas.length; i++) {
            double[] t = dig ? metas[i].target() : null;
            if (t == null) continue;
            sobe |= t[1] > from.getY() + 1;
            if (t[1] > from.getY() + 1 && soterrado) {
                // A block is hit from up to 5 levels below; anything else it has to get to.
                metaY[i] = t[1] - (metas[i].alvo(from.getX(), from.getY(), from.getZ()) != null ? 5 : 1);
                subida[i] = CustoRota.subida(pedra, metaY[i] - from.getY());
                continue;
            }
            if (metas[i].aberto(w)) continue;
            metaY[i] = t[1];
            porNivel[i] = CustoRota.descida(pedra, from.getY() - t[1]);
        }
        for (var m : p.level().getEntitiesOfClass(net.minecraft.world.entity.Mob.class, new net.minecraft.world.phys.AABB(from).inflate(24),
                m -> m.isAlive() && m instanceof net.minecraft.world.entity.monster.Enemy))
            inimigos.add(new double[]{m.getX(), m.getY(), m.getZ(), m instanceof net.minecraft.world.entity.monster.Creeper ? 1 : 0});
        start = node(from.getX(), from.getY(), from.getZ());
        start.g = 0;
        start.semCavar = 9;
        start.wet = w.water(start.x, start.y, start.z) || w.water(start.x, start.y + 1, start.z);
        start.h = goal.h(start.x, start.y, start.z);
        this.porBloco = CustoRota.passo(sprint) * CustoRota.peso(start.h);
        start.f = resta(start.x, start.y, start.z);
        best = start;
        open.add(start);
    }

    private boolean escadaPerto(BlockPos c) {
        for (int dx = -4; dx <= 4; dx++) for (int dz = -4; dz <= 4; dz++) for (int dy = 0; dy <= 3; dy++)
            if (w.climbable(c.getX() + dx, c.getY() + dy, c.getZ() + dz)) return true;
        return false;
    }

    /** Cells this trip stays out of (lava there, beside it or still to come). Leaving them from inside is allowed. */
    interface Evita {
        boolean em(int x, int y, int z);
    }

    Evita evita;

    /** Where it died twice: dearer, never closed. */
    private Evita mortes;

    /** Nothing to weigh when all it is going to is in there: every way ends there, and the search would look everywhere else first. */
    void mortes(Evita e) {
        boolean fora = false;
        if (e != null) for (Goal m : metas) {
            double[] t = m.target();
            fora |= t == null || !e.em((int) Math.floor(t[0]), (int) Math.floor(t[1]), (int) Math.floor(t[2]));
        }
        mortes = fora ? e : null;
    }

    /** Extra ticks for a step that failed a while ago (Nav remembers them). */
    interface Falhas {
        double extra(int x, int y, int z, int nx, int ny, int nz, byte move);
    }

    Falhas falhas;

    static boolean podeCorrer(ServerPlayer p) {
        return com.kxinha.claudecompanion.Config.botSprint && p.getFoodData().getFoodLevel() > 6;
    }

    /** What it takes to dig one kind of block: with the best tool, by hand once the tools are worn, and their uses left. */
    private record Quebra(int ticks, int mao, boolean exige, int usos, boolean rende) {}

    private Quebra quebra(BlockState s, int x, int y, int z) {
        Quebra q = digCost.get(s);
        if (q != null) return q;
        float dureza = s.getDestroySpeed(w.level, new BlockPos(x, y, z));
        int t = Inv.breakTicks(p, s, dureza);
        boolean exige = s.requiresCorrectToolForDrops();
        long usos = 0;
        if (exige) for (int i = 0; i < 36; i++) {
            var it = p.getInventory().getItem(i);
            if (it.isEmpty() || !it.isCorrectToolForDrops(s)) continue;
            // Inv.bestTool keeps the last 2 uses of a tool
            usos += it.isDamageableItem() ? Math.max(0, it.getMaxDamage() - it.getDamageValue() - 2) : Integer.MAX_VALUE;
        }
        q = new Quebra(t, usos == 0 ? t : Inv.breakTicks(p, net.minecraft.world.item.ItemStack.EMPTY, s, dureza, false), exige, (int) Math.min(Integer.MAX_VALUE, usos),
                !(s.getBlock() instanceof net.minecraft.world.level.block.FallingBlock) && livre.test(Inv.entulhoDe(s)));
        digCost.put(s, q);
        return q;
    }

    /** The blocks one step has to dig, added up as they are asked for. ok turns false when one of them cannot be dug. */
    private final class Obra {
        boolean ok = true;
        double ticks, risco;
        int gasto, ganho, naMao;
        double ticksNaMao;
        final double vezes;

        Obra(N de) {
            gasto = de.gasto;
            ganho = de.ganho;
            vezes = dig && w.water(de.x, de.y + 1, de.z) ? submerso : 1;
        }

        Obra cava(int x, int y, int z, boolean top) {
            if (!ok || w.passable(x, y, z)) return this;
            if (!dig || !w.diggable(x, y, z, false) || top && w.fallingAbove(x, y, z)) return nao();
            Quebra q = quebra(w.state(x, y, z), x, y, z);
            int t = q.exige && gasto >= q.usos ? q.mao : q.ticks;
            if (t > CustoRota.LIMITE_QUEBRA) return nao();
            ticks += t * vezes;
            if (q.exige && gasto >= q.usos) {
                naMao++;
                ticksNaMao += t * vezes;
            }
            if (sobe && q.rende && (!q.exige || gasto < q.usos)) ganho++;
            if (q.exige) gasto++;
            if (wetSide(x, y, z)) risco += CustoRota.RISCO_ENCHARCAR;
            return this;
        }

        Obra cavaPes(int x, int y, int z) {
            return w.feetOk(x, y, z) ? this : cava(x, y, z, false);
        }

        private Obra nao() {
            ok = false;
            return this;
        }
    }

    /** Only for a 2nd look down a ladder: no digging is expected above its bottom, and ways that cannot beat limite are left out. */
    private int fundo = Integer.MAX_VALUE;
    private double limite = Double.MAX_VALUE;
    private int maximo;

    /**
     * Looks for a way down the ladder that ends at this height, better than r. The usual estimate expects to dig every
     * level, so it digs beside a ladder instead of trying it. Few cells: when the ladder leads nowhere, r is good.
     */
    PathSearch pelaEscada(int ate, Result r) {
        fundo = ate;
        limite = r.tempo() + r.risco();
        maximo = Math.min(maxNodes, NOS_ESCADA);
        return this;
    }

    private static final int NOS_ESCADA = 6000;

    private static long key(int x, int y, int z) {
        return BlockPos.asLong(x, y, z);
    }

    private N node(int x, int y, int z) {
        return nodes.computeIfAbsent(key(x, y, z), k -> new N(x, y, z));
    }

    /** However late it is, a search gets this many cells a tick: a slow computer still finds the way. */
    private static final int MINIMO = 400;

    /**
     * Runs up to budget expansions, or until System.nanoTime() passes prazo. Null while still searching: the next call
     * goes on from there, so the time only spreads the work over more ticks and never changes the way it finds.
     */
    Result step(int budget, long prazo) {
        for (int i = 0; i < budget; i++) {
            if (i >= MINIMO && (i & 63) == 0 && System.nanoTime() - prazo > 0) return null;
            N c = open.poll();
            if (c == null) return finish("no path");
            if (c.closed) continue;
            c.closed = true;
            if (goal.reached(c.x, c.y, c.z)) return build(c, false);
            if (c.h < best.h) best = c;
            if (++expanded >= (maximo > 0 ? maximo : maxNodes)) return finish("too far or blocked");
            expand(c);
        }
        return null;
    }

    private Result finish(String why) {
        if (Boolean.getBoolean("claudecompanion.debugPath")) {
            int deeper = 0;
            for (N n : nodes.values()) if (n.y < start.y) deeper++;
            com.kxinha.claudecompanion.ClaudeCompanion.LOG.info("path {}: start {} {} {} h {} best {} {} {} h {} expanded {} nodes {} deeper {} open {}", why,
                    start.x, start.y, start.z, start.h, best.x, best.y, best.z, best.h, expanded, nodes.size(), deeper, open.size());
        }
        if (best != start && best.h < start.h - 2) return build(best, true);
        return new Result(List.of(), false, why, 0, 0, 0, 0, expanded, goal.alvo(best.x, best.y, best.z), new int[0], new double[0]);
    }

    private Result build(N end, boolean partial) {
        List<Step> out = new ArrayList<>();
        for (N n = end; n != null && n != start; n = n.parent) out.add(new Step(n.x, n.y, n.z, n.move));
        java.util.Collections.reverse(out);
        if (Boolean.getBoolean("claudecompanion.debugPath")) {
            StringBuilder b = new StringBuilder();
            for (Step st : out) b.append(st.x()).append(',').append(st.y()).append(',').append(st.z()).append(':').append(st.move()).append(' ');
            com.kxinha.claudecompanion.ClaudeCompanion.LOG.info("path built partial {} g {} expanded {}: {}", partial, end.g, expanded, b);
        }
        int[] naMao = new int[out.size()];
        double[] ticksNaMao = new double[out.size()];
        int k = out.size();
        for (N n = end; n != null && n != start; n = n.parent) {
            naMao[--k] = n.naMao;
            ticksNaMao[k] = n.ticksNaMao;
        }
        int prot = 0;
        for (N n = end; n != null && n != start; n = n.parent) if ((n.move == BRIDGE || n.move == PILLAR) && n.used > livres + n.parent.ganho / 2) prot++;
        return new Result(out, partial, null, CustoRota.passos(end.g, sprint), prot, end.g - end.risco, end.risco, expanded, goal.alvo(end.x, end.y, end.z), naMao, ticksNaMao);
    }

    /**
     * Estimated cost still to go. With several targets, each with its own depth: the cheapest one. A buried target below
     * adds the staircase of three blocks a level that leads down to it: the straight line counts a level as one block of
     * walking, and the search would comb the whole surface first. Walking down a cave still wins, it lowers the height
     * for less. Above the start nothing is added: it only comes down again what it climbed, over the hill, without
     * digging (with it, going over a hill looked dearer than digging through).
     */
    private double resta(int x, int y, int z) {
        double m = Double.MAX_VALUE;
        for (int i = 0; i < metas.length; i++) {
            double v = metas[i].h(x, y, z) * porBloco;
            if (porNivel[i] > 0) v += porNivel[i] * Math.max(0, Math.min(Math.min(y, fundo), start.y) - metaY[i] - 1);
            if (subida[i] > 0) v += subida[i] * Math.max(0, metaY[i] - Math.max(y, start.y));
            m = Math.min(m, v);
        }
        return m;
    }

    private N offer(N from, int x, int y, int z, double tempo, double risco, byte move) {
        return offer(from, x, y, z, tempo, risco, null, move);
    }

    private N offer(N from, int x, int y, int z, double tempo, double risco, Obra obra, byte move) {
        if (obra != null) {
            if (!obra.ok) return null;
            tempo += CustoRota.cavar(obra.ticks);
            risco += obra.risco;
        }
        // Half of what it dug: some of it stays behind.
        int achou = from.ganho / 2;
        if ((move == BRIDGE || move == PILLAR) && from.used >= blocks + achou) return null;
        if ((move == BRIDGE || move == PILLAR) && from.used >= livres + achou) tempo += custoProtegido;
        if (move != BRIDGE && move != PILLAR && from.semCavar < 9 && w.floor(x, y - 1, z) && !w.passable(x, y - 1, z) && tirou(from, x, y - 1, z)) return null;
        if (evita != null && (evita.em(x, y, z) || y < from.y && evita.em(x, from.y, z)
                || move == JUMP && evita.em(from.x + Integer.signum(x - from.x), y, from.z + Integer.signum(z - from.z)))) {
            if (!evita.em(from.x, from.y, from.z)) return null;
            risco += CustoRota.RISCO_EVITADO;
        }
        if (mortes != null && mortes.em(x, y, z)) risco += CustoRota.RISCO_ONDE_MORREU;
        N n = node(x, y, z);
        if (n.closed) return null;
        risco += danger(x, y, z);
        if (falhas != null) risco += falhas.extra(from.x, from.y, from.z, x, y, z, move);
        double g = from.g + tempo + risco;
        if (n.parent != null && g >= n.g) return null;
        if (limite < Double.MAX_VALUE && g + goal.h(x, y, z) * CustoRota.passo(sprint) >= limite) return null;
        if (n == start) return null;
        // Water follows it into everything it digs open from a wet cell, and digging under water is five times slower
        boolean dug = dig && (!w.passable(x, y, z) || !w.passable(x, y + 1, z));
        boolean wet = w.water(x, y, z) || w.water(x, y + 1, z) || dug && (from.wet || wetSide(x, y, z) || wetSide(x, y + 1, z));
        int under = w.water(x, y + 1, z) || dug && wet ? from.under + (dug ? 4 : 1) : 0;
        if (under > AIR_STEPS) return null;
        n.g = g;
        n.risco = from.risco + risco;
        n.gasto = obra == null ? from.gasto : obra.gasto;
        n.naMao = from.naMao + (obra == null ? 0 : obra.naMao);
        n.ticksNaMao = from.ticksNaMao + (obra == null ? 0 : obra.ticksNaMao);
        n.cavou = obra != null && obra.ticks > 0;
        n.ganho = obra == null ? from.ganho : obra.ganho;
        n.semCavar = (byte) (n.cavou ? 0 : Math.min(9, from.semCavar + 1));
        n.h = goal.h(x, y, z);
        n.f = g + resta(x, y, z);
        n.parent = from;
        n.move = move;
        n.used = from.used + (move == BRIDGE || move == PILLAR ? 1 : 0);
        n.stair = false;
        n.under = (byte) under;
        n.wet = wet;
        open.add(n);
        return n;
    }

    /**
     * The way here dug this block out: nothing to stand on any more. The world still shows it, and a staircase that
     * turns over itself was planned on steps that would be gone ("the ground ahead is gone", then another whole search).
     */
    private static boolean tirou(N n, int x, int y, int z) {
        for (int i = 0; i < 12 && n != null; i++, n = n.parent) {
            N a = n.parent;
            if (n.x == x && n.z == z) {
                // It put a block there itself since.
                if ((n.move == BRIDGE || n.move == PILLAR) && n.y - 1 == y) return false;
                int topo = a != null && a.y > n.y ? a.y + 1 : n.y + 1;
                if (y >= n.y && y <= topo) return true;
            }
            if (a != null && n.y > a.y && a.x == x && a.z == z && y == a.y + 2) return true;
        }
        return false;
    }

    /** Water beside or above a block floods the hole once it is dug, and digging under a lake drowns. */
    private boolean wetSide(int x, int y, int z) {
        return w.water(x, y + 1, z) || w.water(x + 1, y, z) || w.water(x - 1, y, z) || w.water(x, y, z + 1) || w.water(x, y, z - 1);
    }

    private double danger(int x, int y, int z) {
        double d = 0;
        for (int[] dir : DIRS) {
            if (dir[0] != 0 && dir[1] != 0) continue;
            var s = w.state(x + dir[0], y, z + dir[1]);
            var b = w.state(x + dir[0], y - 1, z + dir[1]);
            if ((s != null && World.dangerous(s)) || (b != null && World.isLava(b))) d += CustoRota.RISCO_PERIGO;
        }
        for (double[] e : inimigos) {
            double dx = x + 0.5 - e[0], dy = y - e[1], dz = z + 0.5 - e[2];
            d += CustoRota.inimigo(Math.sqrt(dx * dx + dy * dy + dz * dz), e[3] > 0);
        }
        return d;
    }

    /** Diving costs extra, so paths keep the head above water when they can. */
    private double drown(int x, int y, int z) {
        return w.water(x, y + 1, z) ? CustoRota.RISCO_MERGULHO : 0;
    }

    private boolean door(int x, int y, int z) {
        BlockState s = w.state(x, y, z), t = w.state(x, y + 1, z);
        return s != null && World.openable(s) || t != null && World.openable(t);
    }

    /**
     * A ladder's board stands between this cell and the one beside it, for a body with the feet at this height.
     * aqui: there is a board in this cell at all (asked once for all the sides).
     */
    private boolean barrado(boolean aqui, int x, int y, int z, int[] d) {
        return aqui && (w.placa(x, y, z, d[0], d[1]) || w.placa(x, y + 1, z, d[0], d[1]))
                || w.placa(x + d[0], y, z + d[1], -d[0], -d[1]) || w.placa(x + d[0], y + 1, z + d[1], -d[0], -d[1]);
    }

    /** A ladder's board in the way of cutting across this cell. */
    private boolean placa(int x, int y, int z) {
        return w.placa(x, y, z, 0, 0) || w.placa(x, y + 1, z, 0, 0);
    }

    /** Standing on something solid, or on a block it will have placed by then. */
    private boolean onFloor(N c) {
        return c.move == BRIDGE || c.move == PILLAR || w.floor(c.x, c.y - 1, c.z);
    }

    /** An open hole: room for the body and the jump, and nothing to stand on below. */
    private boolean gap(int x, int y, int z) {
        return w.passable(x, y, z) && w.passable(x, y + 1, z) && w.passable(x, y + 2, z) && w.passable(x, y - 1, z)
                && !w.floor(x, y - 1, z) && !w.water(x, y, z) && !w.water(x, y - 1, z)
                && !w.climbable(x, y, z) && !w.climbable(x, y + 1, z);
    }

    /** It walked into this cell in the same direction, so it has speed for a long jump. */
    private static boolean runUp(N c, int[] d) {
        N a = c.parent;
        return a != null && c.move == WALK && a.y == c.y && a.x == c.x - d[0] && a.z == c.z - d[1];
    }

    /** Ticks to walk or swim from c to the cell beside it. It sprints once it has gone one step the same way. */
    private double andar(N c, int[] d, boolean inWater) {
        int nx = c.x + d[0], nz = c.z + d[1];
        double len = d[0] != 0 && d[1] != 0 ? 1.414 : 1;
        if (inWater) return len * CustoRota.nadar(w.corrente(c.x, c.y, c.z, d[0], d[1]));
        if (w.water(nx, c.y, nz)) return len * CustoRota.nadar(0);
        return len * CustoRota.passo(sprint && !c.cavou && runUp(c, d)) * w.lento(nx, c.y, nz);
    }

    private void expand(N c) {
        int x = c.x, y = c.y, z = c.z;
        boolean inWater = w.water(x, y, z);
        // From honey it cannot jump a whole block.
        boolean pula = inWater || !w.pulaMal(x, y, z);
        boolean placaAqui = placa(x, y, z), placaAcima = placa(x, y + 1, z);

        for (int[] d : DIRS) {
            int nx = x + d[0], nz = z + d[1];
            boolean diag = d[0] != 0 && d[1] != 0;
            if (diag) {
                // Doors count as passable, but their panel blocks a corner: go through doors straight only.
                if (w.passable(x + d[0], y, z) && w.passable(x + d[0], y + 1, z)
                        && w.passable(x, y, z + d[1]) && w.passable(x, y + 1, z + d[1])
                        && w.standable(nx, y, nz) && !door(x, y, z) && !door(nx, y, nz)
                        && !door(x + d[0], y, z) && !door(x, y, z + d[1])
                        && !placaAqui && !placa(nx, y, nz) && !placa(x + d[0], y, z) && !placa(x, y, z + d[1])) {
                    offer(c, nx, y, nz, andar(c, d, inWater), drown(nx, y, nz), inWater ? SWIM : WALK);
                }
                continue;
            }

            // The board of a ladder, and the wall that holds it, are not a way out: only over its top.
            boolean livre = !barrado(placaAqui, x, y, z, d);

            // Same level
            if (!livre) {
                // nothing at this height
            } else if (w.standable(nx, y, nz)) {
                offer(c, nx, y, nz, andar(c, d, inWater), drown(nx, y, nz), w.water(nx, y, nz) ? SWIM : WALK);
            } else if (dig && w.floor(nx, y - 1, nz)) {
                offer(c, nx, y, nz, andar(c, d, inWater), 0, new Obra(c).cavaPes(nx, y, nz).cava(nx, y + 1, nz, true), WALK);
            } else if (blocks + c.ganho > 0 && !inWater && onFloor(c) && w.air(nx, y - 1, nz) && w.passable(nx, y, nz) && w.passable(nx, y + 1, nz)
                    && !w.water(nx, y, nz)) {
                // Bridge: put a block where the floor is missing and walk on. Dearer than walking around a small hole.
                offer(c, nx, y, nz, CustoRota.PONTE, 0, BRIDGE);
            }

            // Jump a gap of one or two blocks, no blocks needed. Two need a sprint and a straight run up.
            if (livre && !inWater && pula && c.move != BRIDGE && c.move != PILLAR && w.floor(x, y - 1, z) && w.passable(x, y + 2, z) && gap(nx, y, nz)) {
                for (int g = 2; g <= 3; g++) {
                    int lx = x + d[0] * g, lz = z + d[1] * g;
                    if (g == 3 && !(sprint && runUp(c, d))) break;
                    if (w.standable(lx, y, lz) && w.floor(lx, y - 1, lz) && w.passable(lx, y + 2, lz) && !w.water(lx, y, lz)) {
                        offer(c, lx, y, lz, CustoRota.PULO_PLANO, g == 3 ? CustoRota.RISCO_SALTO_LONGO : 0, JUMP);
                        break;
                    }
                    if (!gap(x + d[0] * g, y, z + d[1] * g)) break;
                }
            }

            // One up
            if (pula && !barrado(placaAcima, x, y + 1, z, d)) {
                if (w.standable(nx, y + 1, nz)) {
                    offer(c, nx, y + 1, nz, CustoRota.SUBIR, 0, new Obra(c).cava(x, y + 2, z, true), UP);
                } else if (dig && w.floor(nx, y, nz)) {
                    offer(c, nx, y + 1, nz, CustoRota.SUBIR, 0, new Obra(c).cava(x, y + 2, z, true).cavaPes(nx, y + 1, nz).cava(nx, y + 2, nz, true), UP);
                }
            }

            // Down: walk off an edge and fall (digging into the edge first when allowed, like breaking into a cave from
            // the side), or dig a stair step down
            if (!livre) continue;
            boolean open = w.passable(nx, y, nz) && w.passable(nx, y + 1, nz);
            Obra beira = open ? null : new Obra(c).cava(nx, y, nz, false).cava(nx, y + 1, nz, true);
            if ((open || beira.ok) && !w.floor(nx, y - 1, nz)) {
                for (int k = 1; k <= 24; k++) {
                    int ty = y - k;
                    if (!w.feetOk(nx, ty, nz)) break;
                    if (w.standable(nx, ty, nz)) {
                        boolean wet = w.water(nx, ty, nz);
                        // Off a ladder or scaffolding it may leave most of a block higher than the cell: 3 would hurt.
                        if (k <= 2 || k == 3 && !w.pendurado(x, y, z) || open && wet && w.deepStillWater(nx, ty, nz)) {
                            offer(c, nx, ty, nz, CustoRota.descer(k), 0, beira, wet ? SWIM : DOWN);
                        }
                        break;
                    }
                }
            } else if (dig && w.floor(nx, y - 2, nz)) {
                Obra o = new Obra(c).cava(nx, y + 1, nz, true).cava(nx, y, nz, false).cavaPes(nx, y - 1, nz);
                if (o.ok && o.ticks > 0) {
                    double curva = !c.stair || c.sdx == d[0] && c.sdz == d[1] ? 0
                            : c.sdx == -d[0] && c.sdz == -d[1] ? CustoRota.RISCO_VOLTA_ESCADA : CustoRota.RISCO_CURVA_ESCADA;
                    N s = offer(c, nx, y - 1, nz, CustoRota.descer(1), curva, o, DOWN);
                    if (s != null) {
                        s.stair = true;
                        s.sdx = (byte) d[0];
                        s.sdz = (byte) d[1];
                    }
                }
            }
        }

        // Pillar: jump and put a block under the feet, to climb out of holes and up walls it may not dig.
        // Not where it can just step up (1 block hole with firm floor beside): it walks out instead.
        if (blocks + c.ganho > 0 && !inWater && pula && onFloor(c) && !w.climbable(x, y, z) && w.passable(x, y + 2, z) && w.air(x, y, z) && !sobeAndando(c)) {
            offer(c, x, y + 1, z, CustoRota.TORRE, 0, PILLAR);
        }

        // Ladders and vines
        if (w.climbable(x, y, z) && w.passable(x, y + 2, z) && (w.climbable(x, y + 1, z) || w.standable(x, y + 1, z))) {
            offer(c, x, y + 1, z, CustoRota.ESCADA_SUBIR, 0, CLIMB);
        }
        if (w.climbable(x, y - 1, z) && w.passable(x, y - 1, z)) offer(c, x, y - 1, z, CustoRota.ESCADA_DESCER, 0, CLIMB);

        // Swimming up and down
        if (inWater) {
            if (w.passable(x, y + 2, z) && (w.water(x, y + 1, z) || w.standable(x, y + 1, z))) offer(c, x, y + 1, z, CustoRota.NADAR_SUBIR, 0, SWIM);
            if (w.water(x, y - 1, z) && w.passable(x, y - 1, z)) offer(c, x, y - 1, z, CustoRota.NADAR_DESCER, drown(x, y - 1, z), SWIM);
        }

        // Dig straight down onto solid ground: only when no staircase fits (tight spots, a block or two)
        if (dig && !inWater && w.diggable(x, y - 1, z, false) && w.floor(x, y - 2, z)) {
            Obra o = new Obra(c).cava(x, y - 1, z, false);
            if (o.ticks > 0) offer(c, x, y - 1, z, CustoRota.queda(1), CustoRota.RISCO_POCO, o, DIG_DOWN);
        }
    }

    // Goals

    static Goal near(double tx, double ty, double tz, double r) {
        return new Goal() {
            @Override public boolean reached(int x, int y, int z) {
                double dx = x + 0.5 - tx, dy = y - ty, dz = z + 0.5 - tz;
                return dx * dx + dz * dz + dy * dy * 0.5 <= r * r;
            }

            @Override public double h(int x, int y, int z) {
                double dx = x + 0.5 - tx, dy = y - ty, dz = z + 0.5 - tz;
                return Math.max(0, Math.sqrt(dx * dx + dy * dy + dz * dz) - r);
            }

            @Override public double[] target() {
                return new double[]{tx, ty, tz};
            }
        };
    }

    /** At least r blocks from a spot, for running away from something that cannot be fought. */
    static Goal away(double fx, double fy, double fz, double r) {
        return new Goal() {
            @Override public boolean reached(int x, int y, int z) {
                double dx = x + 0.5 - fx, dy = y - fy, dz = z + 0.5 - fz;
                return dx * dx + dy * dy + dz * dz >= r * r;
            }

            @Override public double h(int x, int y, int z) {
                double dx = x + 0.5 - fx, dy = y - fy, dz = z + 0.5 - fz;
                return Math.max(0, r - Math.sqrt(dx * dx + dy * dy + dz * dz));
            }
        };
    }

    /** Any height within r blocks horizontally, for far places where the ground height is not known yet. */
    static Goal nearXZ(double tx, double tz, double r) {
        return new Goal() {
            @Override public boolean reached(int x, int y, int z) {
                double dx = x + 0.5 - tx, dz = z + 0.5 - tz;
                return dx * dx + dz * dz <= r * r;
            }

            @Override public double h(int x, int y, int z) {
                double dx = x + 0.5 - tx, dz = z + 0.5 - tz;
                return Math.max(0, Math.sqrt(dx * dx + dz * dz) - r);
            }
        };
    }

    /** A plain step up to a neighbour is possible from here (head room above and a standable cell one up beside). */
    private boolean sobeAndando(N c) {
        int x = c.x, y = c.y, z = c.z;
        if (!new Obra(c).cava(x, y + 2, z, true).ok) return false;
        for (int[] dir : DIRS) {
            if (dir[0] != 0 && dir[1] != 0) continue;
            if (w.standable(x + dir[0], y + 1, z + dir[1])) return true;
        }
        return false;
    }

    /**
     * Picking up an item: the feet within 1.3 blocks sideways and 1 up or down (the pickup box of a player is 1 block
     * around plus its half width), not standing on the item's cell (it kept trying to stand on top of the item).
     */
    static Goal pegar(double tx, double ty, double tz) {
        return new Goal() {
            @Override public boolean reached(int x, int y, int z) {
                double dx = x + 0.5 - tx, dz = z + 0.5 - tz;
                return dx * dx + dz * dz <= 1.3 * 1.3 && Math.abs(y - ty) <= 1.0;
            }

            @Override public double h(int x, int y, int z) {
                double dx = x + 0.5 - tx, dy = y - ty, dz = z + 0.5 - tz;
                return Math.max(0, Math.sqrt(dx * dx + dy * dy + dz * dz) - 1.3);
            }

            @Override public double[] target() {
                return new double[]{tx, ty, tz};
            }
        };
    }

    /**
     * A body standing at x, y, z can hit the block, distance aside: right beside or above and below the body, or in sight.
     * Never through a wall. A spot to put something in is not hit, so there it is only the distance, as always.
     */
    static boolean acerta(World w, int x, int y, int z, BlockPos b) {
        return w.vago(b) || bate(w, x, y, z, b);
    }

    /** Same, also for an empty spot: what will stand there could be hit. */
    static boolean bate(World w, int x, int y, int z, BlockPos b) {
        int lado = Math.abs(x - b.getX()) + Math.abs(z - b.getZ()), dy = b.getY() - y;
        return lado == 1 && (dy == 0 || dy == 1) || lado == 0 && (dy == -1 || dy == 2) || w.ve(x, y, z, b);
    }

    /** The bot can act on the block from where it is: at most d from the eyes and not through a wall. */
    static boolean alcanca(ServerPlayer p, BlockPos b, double d) {
        if (Body.eyeDist(p, b) > d) return false;
        World w = new World(p.level());
        BlockPos f = Nav.feet(w, p);
        return acerta(w, f.getX(), f.getY(), f.getZ(), b);
    }

    /** Stand where the eyes are within reach of the block and the block can be hit (acerta). */
    static Goal reach(World w, BlockPos b, double reach) {
        return reach(w, b, reach, true);
    }

    /**
     * emCima: on top of a buried block counts. Not for a group: Mine never digs what it stands on. Hitting
     * through a wall never counts: an ore drops on the other side.
     */
    private static Goal reach(World w, BlockPos b, double reach, boolean emCima) {
        boolean exposed = w.exposed(b.getX(), b.getY(), b.getZ());
        double cx = b.getX() + 0.5, cy = b.getY() + 0.5, cz = b.getZ() + 0.5;
        return new Goal() {
            @Override public boolean reached(int x, int y, int z) {
                if (x == b.getX() && z == b.getZ() && (y == b.getY() || y + 1 == b.getY())) return false;
                // Never stand on an exposed block it is about to break (no hole where it stands). A buried
                // target (ore under the floor) is still reached from above, as before.
                if ((exposed || !emCima) && x == b.getX() && z == b.getZ() && y == b.getY() + 1) return false;
                double dx = x + 0.5 - cx, dy = y + 1.62 - cy, dz = z + 0.5 - cz;
                if (dx * dx + dy * dy + dz * dz > reach * reach) return false;
                if (exposed) return acerta(w, x, y, z, b);
                int ax = Math.abs(x - b.getX()), az = Math.abs(z - b.getZ());
                int dyFeet = b.getY() - y;
                return (ax + az == 1 && (dyFeet == 0 || dyFeet == 1)) || (ax == 0 && az == 0 && (dyFeet == -1 || dyFeet == 2));
            }

            @Override public double h(int x, int y, int z) {
                double dx = x + 0.5 - cx, dy = y + 1.62 - cy, dz = z + 0.5 - cz;
                return Math.max(0, Math.sqrt(dx * dx + dy * dy + dz * dz) - reach + 0.5);
            }

            @Override public double[] target() {
                // The height to come down to is one above this: on top of it, or beside it when on top does not count.
                return new double[]{cx, exposed || emCima ? b.getY() : b.getY() - 1, cz};
            }

            /** A trunk has more trunk on top, a chest or an ore may have a block: open to one side is enough. */
            @Override public boolean aberto(World w) {
                if (!exposed) return false;
                int x = b.getX(), y = b.getY(), z = b.getZ();
                return w.aberto(x, y, z) || w.aberto(x + 1, y, z) || w.aberto(x - 1, y, z) || w.aberto(x, y, z + 1) || w.aberto(x, y, z - 1);
            }

            @Override public BlockPos alvo(int x, int y, int z) {
                return b;
            }
        };
    }

    /**
     * Stand where ANY of the targets is within reach and can be hit, by the same rule as reach, but never on top of the
     * one it is for: the search picks the one that is cheapest to get to by the real way, not the nearest in a straight
     * line. alcancado tells which one it was.
     * The list must not be empty.
     */
    static Goal reachAny(World w, List<BlockPos> alvos, double r) {
        if (alvos.isEmpty()) throw new IllegalArgumentException("reachAny sem alvos");
        List<Goal> partes = new ArrayList<>(alvos.size());
        for (BlockPos b : alvos) partes.add(reach(w, b.immutable(), r, false));
        if (partes.size() == 1) return partes.get(0);
        return new Goal() {
            @Override public boolean reached(int x, int y, int z) {
                for (Goal g : partes) if (g.reached(x, y, z)) return true;
                return false;
            }

            @Override public double h(int x, int y, int z) {
                double m = Double.MAX_VALUE;
                for (Goal g : partes) m = Math.min(m, g.h(x, y, z));
                return m;
            }

            @Override public List<Goal> partes() {
                return partes;
            }

            @Override public BlockPos alvo(int x, int y, int z) {
                BlockPos perto = null;
                double m = Double.MAX_VALUE;
                boolean acerta = false;
                for (Goal g : partes) {
                    boolean r = g.reached(x, y, z);
                    BlockPos b = g.alvo(x, y, z);
                    double d = b.distToCenterSqr(x + 0.5, y + 1.62, z + 0.5);
                    if (acerta && !r || acerta == r && d >= m) continue;
                    acerta = r;
                    m = d;
                    perto = b;
                }
                return perto;
            }
        };
    }

    /** The nearest of the targets that can be hit standing at pes (same rule as reach), or null. */
    static BlockPos alcancado(World w, List<BlockPos> alvos, double r, BlockPos pes) {
        BlockPos melhor = null;
        for (BlockPos b : alvos)
            if (reach(w, b, r, false).reached(pes.getX(), pes.getY(), pes.getZ()) && (melhor == null || b.distSqr(pes) < melhor.distSqr(pes))) melhor = b.immutable();
        return melhor;
    }
}
