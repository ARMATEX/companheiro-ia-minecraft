package com.kxinha.claudecompanion.bot;

import java.util.HashSet;
import java.util.Set;
import java.util.function.Predicate;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

/**
 * Blocks used from close by: crafting table, furnace, chest. One rule says whether the bot can use one from where it is,
 * and walking, arriving and using all ask it (arriving measured from the eyes and crafting from the feet, so it
 * arrived and could not craft, over and over).
 */
final class Posto {
    private Posto() {}

    /** From the eyes to the nearest point of the block, like a player's hand. */
    static final double BRACO = 4.5;
    /**
     * Where to walk to: from the eyes in the middle of the cell to the middle of the block. Shorter than BRACO by more
     * than the body can be off the middle of its cell when it arrives, so arriving means it can use the block.
     */
    static final double CHEGADA = 4.0;

    /** The bot can use the block from here: close enough and not through a wall. */
    static boolean usa(ServerPlayer p, BlockPos b) {
        Vec3 o = p.getEyePosition();
        if (Visada.ateBloco(o.x, o.y, o.z, b.getX(), b.getY(), b.getZ()) > BRACO) return false;
        World w = new World(p.level());
        BlockPos f = Nav.feet(w, p);
        return PathSearch.acerta(w, f.getX(), f.getY(), f.getZ(), b);
    }

    /** The trip to a place from where usa is true. */
    static PathSearch.Goal ate(World w, BlockPos b) {
        return PathSearch.reach(w, b, CHEGADA);
    }

    private static final int[][] EM_VOLTA = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}, {1, 1}, {-1, -1}, {1, -1}, {-1, 1}, {2, 0}, {0, 2}, {-2, 0}, {0, -2}};

    /**
     * A cell near the feet at f where a block can go and be used afterwards, or null. corpo: the body, that must not be
     * in it (null: only the cell counts). chao: only on solid ground; else against any solid block, also in water.
     */
    static BlockPos vaga(World w, BlockPos f, AABB corpo, boolean chao, Set<Long> menos) {
        for (int dy : new int[]{0, 1, -1}) for (int[] o : EM_VOLTA) {
            BlockPos b = f.offset(o[0], dy, o[1]);
            BlockState s = w.state(b);
            if (s == null || !s.canBeReplaced() || World.isLava(s) || chao && !s.getFluidState().isEmpty() || menos.contains(b.asLong())) continue;
            if (chao ? !w.floor(b.getX(), b.getY() - 1, b.getZ()) : !encosta(w, b)) continue;
            if (corpo != null && corpo.intersects(new AABB(b))) continue;
            if (!PathSearch.bate(w, f.getX(), f.getY(), f.getZ(), b)) continue; // not behind a wall
            return b;
        }
        return null;
    }

    /** Something solid beside it to click on (Body.place). */
    private static boolean encosta(World w, BlockPos b) {
        for (Direction d : Direction.values()) {
            BlockPos n = b.relative(d);
            BlockState s = w.state(n);
            if (s != null && !s.canBeReplaced() && !s.getCollisionShape(w.level, n).isEmpty()) return true;
        }
        return false;
    }

    /**
     * Puts down a block it carries (table, furnace) where it can use it. With no room here it walks to where there is,
     * digging when it has to: the cell it leaves behind is room enough. Always ends: each cell is tried once.
     */
    static final class Colocar {
        private final Predicate<ItemStack> item;
        private final Set<Long> ruins = new HashSet<>();
        private PathSearch.Goal indo;
        private int centrando;
        private String ultimo = "no free spot to place it";
        /** Where it went, or why it could not. */
        BlockPos posto;
        String erro;

        private static final int MAX_LUGARES = 16;

        Colocar(Predicate<ItemStack> item) {
            this.item = item;
        }

        private static BlockPos vaga(World w, BlockPos f, AABB corpo, Set<Long> menos) {
            BlockPos b = Posto.vaga(w, f, corpo, true, menos);
            return b != null ? b : Posto.vaga(w, f, corpo, false, menos);
        }

        private boolean naoDeu(BlockPos b, String why) {
            ultimo = why;
            ruins.add(b.asLong());
            centrando = 0;
            if (ruins.size() >= MAX_LUGARES) erro = why;
            return erro != null;
        }

        /** True when it is over: posto or erro is set. */
        boolean tick(Bot b, ServerPlayer p) {
            if (posto != null || erro != null) return true;
            if (Inv.find(p, item) < 0) {
                erro = "I do not have it";
                return true;
            }
            World w = new World(p.level());
            if (indo == null) {
                BlockPos f = Nav.feet(w, p);
                BlockPos v = vaga(w, f, p.getBoundingBox(), ruins);
                if (v != null) {
                    Inv.hold(p, item);
                    String e = Body.place(p, v);
                    if (e != null) return naoDeu(v, e);
                    posto = v;
                    return true;
                }
                v = vaga(w, f, null, ruins);
                if (v != null) {
                    // Only the body is in the way: to the middle of its own cell.
                    if (centrando++ >= 20) return naoDeu(v, "I am standing there");
                    double dx = f.getX() + 0.5 - p.getX(), dz = f.getZ() + 0.5 - p.getZ(), d = Math.hypot(dx, dz);
                    if (d > 0.1) Body.anda(p, dx / d * 0.5, dz / d * 0.5);
                    return false;
                }
                indo = new PathSearch.Goal() {
                    @Override public boolean reached(int x, int y, int z) {
                        // Also a cell it still has to dig: the search only offers cells it can stand in by then.
                        return vaga(w, new BlockPos(x, y, z), null, ruins) != null;
                    }

                    @Override public double h(int x, int y, int z) {
                        return 0;
                    }
                };
            }
            if (!b.nav.indoPara(indo)) b.nav.go(indo, true);
            Nav.St st = b.nav.tick(p);
            if (st == Nav.St.WORKING) return false;
            b.nav.stop(p);
            indo = null;
            if (st == Nav.St.FAILED) erro = ultimo + ", and there is no room I can get to (" + b.nav.error + ")";
            else if (++chegadas > MAX_LUGARES) erro = ultimo;
            return erro != null;
        }

        private int chegadas;
    }
}
