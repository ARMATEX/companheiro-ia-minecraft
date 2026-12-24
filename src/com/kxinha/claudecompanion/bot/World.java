package com.kxinha.claudecompanion.bot;

import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Set;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.BlockTags;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.level.block.BaseFireBlock;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.CactusBlock;
import net.minecraft.world.level.block.CampfireBlock;
import net.minecraft.world.level.block.DoorBlock;
import net.minecraft.world.level.block.FallingBlock;
import net.minecraft.world.level.block.FenceGateBlock;
import net.minecraft.world.level.block.LadderBlock;
import net.minecraft.world.level.block.MagmaBlock;
import net.minecraft.world.level.block.PowderSnowBlock;
import net.minecraft.world.level.block.SweetBerryBushBlock;
import net.minecraft.world.level.block.TrapDoorBlock;
import net.minecraft.world.level.block.WebBlock;
import net.minecraft.world.level.block.WitherRoseBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.phys.shapes.VoxelShape;

/** Block classification for walking, standing and digging. Never loads chunks. */
final class World {
    /** Tags of terrain the bot may dig through on its own to make a path. Player builds are never in these. */
    private static final Set<String> NATURAL_TAGS = Set.of(
            "minecraft:base_stone_overworld", "minecraft:base_stone_nether", "minecraft:dirt", "minecraft:sand",
            "minecraft:leaves", "minecraft:terracotta", "minecraft:nylium", "minecraft:coal_ores", "minecraft:iron_ores",
            "minecraft:copper_ores", "minecraft:gold_ores", "minecraft:redstone_ores", "minecraft:lapis_ores",
            "minecraft:emerald_ores", "minecraft:diamond_ores", "minecraft:snow", "minecraft:moss_replaceable",
            "minecraft:sculk_replaceable", "c:ores", "forge:ores", "c:stones", "forge:stone", "c:sands", "forge:sand",
            "c:gravels", "forge:gravel", "c:netherracks", "forge:netherrack", "c:end_stones", "forge:end_stones");
    private static final Set<String> NATURAL_IDS = Set.of(
            "minecraft:gravel", "minecraft:clay", "minecraft:snow", "minecraft:snow_block", "minecraft:soul_sand",
            "minecraft:soul_soil", "minecraft:end_stone", "minecraft:calcite", "minecraft:dripstone_block",
            "minecraft:sandstone", "minecraft:red_sandstone", "minecraft:mud", "minecraft:smooth_basalt",
            "minecraft:amethyst_block", "minecraft:magma_block", "minecraft:packed_mud", "minecraft:sculk",
            "minecraft:mycelium", "minecraft:podzol", "minecraft:coarse_dirt", "minecraft:rooted_dirt");

    private static final Map<Block, Boolean> NATURAL = new IdentityHashMap<>();
    private static final Map<Block, Boolean> DANGER = new IdentityHashMap<>();

    final ServerLevel level;
    private final BlockPos.MutableBlockPos m = new BlockPos.MutableBlockPos();
    private long lastChunkKey = Long.MIN_VALUE;
    private LevelChunk lastChunk;

    /** Blocks that are not natural ground but may be dug on this trip (generated structure, on the owner's order). */
    java.util.function.Predicate<BlockPos> liberado;

    World(ServerLevel level) {
        this.level = level;
    }

    /** Cells to see as they were, not as they are now (the search that measures a detour while the bot already builds). */
    Map<Long, BlockState> comoEra;

    /** Null when the chunk is not loaded. */
    BlockState state(int x, int y, int z) {
        if (comoEra != null && !comoEra.isEmpty()) {
            BlockState antes = comoEra.get(BlockPos.asLong(x, y, z));
            if (antes != null) return antes;
        }
        if (y < level.getMinY() || y >= (level.getMaxY() + 1)) return y < level.getMinY() ? null : Blocks.AIR.defaultBlockState();
        int cx = x >> 4, cz = z >> 4;
        long key = ((long) cx << 32) ^ (cz & 0xffffffffL);
        LevelChunk c;
        if (key == lastChunkKey) {
            c = lastChunk;
        } else {
            c = level.getChunkSource().getChunkNow(cx, cz);
            lastChunk = c;
            lastChunkKey = key;
        }
        return c == null ? null : c.getBlockState(m.set(x, y, z));
    }

    BlockState state(BlockPos p) {
        return state(p.getX(), p.getY(), p.getZ());
    }

    private VoxelShape shape(BlockState s, int x, int y, int z) {
        return s.getCollisionShape(level, m.set(x, y, z));
    }

    static boolean isLava(BlockState s) {
        return s.getFluidState().is(FluidTags.LAVA);
    }

    static boolean isWater(BlockState s) {
        return s.getFluidState().is(FluidTags.WATER);
    }

    static boolean dangerous(BlockState s) {
        if (isLava(s)) return true;
        Block b = s.getBlock();
        return DANGER.computeIfAbsent(b, k -> k instanceof BaseFireBlock || k instanceof MagmaBlock || k instanceof CampfireBlock
                || k instanceof CactusBlock || k instanceof SweetBerryBushBlock || k instanceof WitherRoseBlock
                || k instanceof PowderSnowBlock || k instanceof WebBlock);
    }

    /** Doors and fence gates a player can open by hand. */
    static boolean openable(BlockState s) {
        Block b = s.getBlock();
        return (b instanceof DoorBlock && b != Blocks.IRON_DOOR) || b instanceof FenceGateBlock;
    }

    static boolean isOpen(BlockState s) {
        return s.hasProperty(DoorBlock.OPEN) && s.getValue(DoorBlock.OPEN);
    }

    /** The body can be inside this block. */
    boolean passable(int x, int y, int z) {
        BlockState s = state(x, y, z);
        if (s == null || dangerous(s)) return false;
        if (openable(s)) return true;
        return shape(s, x, y, z).isEmpty() || cabeNaEscada(s, x, y, z);
    }

    /** Height of the collision box inside the block, 0 when empty. */
    double height(BlockState s, int x, int y, int z) {
        VoxelShape v = shape(s, x, y, z);
        return v.isEmpty() ? 0 : v.max(Direction.Axis.Y);
    }

    /** Something to stand on: full or half height, not a fence or wall, not hurting. */
    boolean floor(int x, int y, int z) {
        BlockState s = state(x, y, z);
        if (s == null || dangerous(s) || openable(s)) return false;
        double h = height(s, x, y, z);
        // On top of a ladder there is only the edge of its board: the body slides down into it.
        return h >= 0.5 && h <= 1.0 && (s.is(Blocks.SCAFFOLDING) || !cabeNaEscada(s, x, y, z));
    }

    /** Plain air: a block can be placed there to bridge or pillar. */
    boolean air(int x, int y, int z) {
        BlockState s = state(x, y, z);
        return s != null && s.isAir();
    }

    /** Ladders, vines, scaffolding, and an open trapdoor right over a ladder and in line with it: the game climbs them all. */
    boolean climbable(int x, int y, int z) {
        BlockState s = state(x, y, z);
        if (s == null) return false;
        if (s.is(BlockTags.CLIMBABLE)) return true;
        if (!(s.getBlock() instanceof TrapDoorBlock) || !s.getValue(TrapDoorBlock.OPEN)) return false;
        BlockState b = state(x, y - 1, z);
        return b != null && b.is(Blocks.LADDER) && b.getValue(LadderBlock.FACING) == s.getValue(TrapDoorBlock.FACING);
    }

    /** Something to climb whose board leaves the middle of the cell, 0.6 wide, to the body. A climbable block that is solid does not. */
    private boolean cabeNaEscada(BlockState s, int x, int y, int z) {
        if (!climbable(x, y, z)) return false;
        if (s.is(Blocks.SCAFFOLDING)) return true;
        VoxelShape v = shape(s, x, y, z);
        return v.isEmpty() || v.min(Direction.Axis.X) >= 0.8 || v.max(Direction.Axis.X) <= 0.2 || v.min(Direction.Axis.Z) >= 0.8 || v.max(Direction.Axis.Z) <= 0.2;
    }

    /** How far down the deepest ladder that starts around here goes: the feet height at its bottom, or null without one of 3 or more. */
    Integer fundoDaEscada(BlockPos de, int raio) {
        Integer fundo = null;
        for (int dx = -raio; dx <= raio; dx++) for (int dz = -raio; dz <= raio; dz++) for (int dy = 1; dy >= -2; dy--) {
            int x = de.getX() + dx, y = de.getY() + dy, z = de.getZ() + dz;
            if (!climbable(x, y, z)) continue;
            while (climbable(x, y - 1, z)) y--;
            if (de.getY() - y >= 3 && (fundo == null || y < fundo)) fundo = y;
            break;
        }
        return fundo;
    }

    /** Scaffolding holds the feet up unless the body sneaks. */
    boolean andaime(int x, int y, int z) {
        BlockState s = state(x, y, z);
        return s != null && s.is(Blocks.SCAFFOLDING);
    }

    /** The feet here are held by a ladder, a vine or scaffolding, not by the ground: beside it there may be a drop. */
    boolean pendurado(int x, int y, int z) {
        return andaime(x, y - 1, z) || climbable(x, y, z) && !floor(x, y - 1, z);
    }

    /**
     * The board of a ladder (or trapdoor) in this cell stands on the side the body would go through, or on any side when
     * dx and dz are 0. It leaves room for the body in the middle of the cell, but not through it.
     */
    boolean placa(int x, int y, int z, int dx, int dz) {
        BlockState s = state(x, y, z);
        if (s == null || s.isAir() || !climbable(x, y, z) || s.is(Blocks.SCAFFOLDING)) return false;
        VoxelShape v = shape(s, x, y, z);
        if (v.isEmpty()) return false;
        if (dx == 0 && dz == 0) return true;
        Direction.Axis e = dx != 0 ? Direction.Axis.X : Direction.Axis.Z;
        return dx + dz > 0 ? v.min(e) > 0.5 : v.max(e) < 0.5;
    }

    boolean water(int x, int y, int z) {
        BlockState s = state(x, y, z);
        return s != null && isWater(s);
    }

    /** How many times slower it walks in this cell (soul sand, honey, and any block that says so). */
    double lento(int x, int y, int z) {
        BlockState s = state(x, y, z), b = state(x, y - 1, z);
        float f = s == null ? 1 : s.getBlock().getSpeedFactor();
        if (f == 1 && b != null) f = b.getBlock().getSpeedFactor();
        return CustoRota.lento(f);
    }

    /** The floor here holds the feet down (honey): no jump from it reaches one block up. */
    boolean pulaMal(int x, int y, int z) {
        BlockState s = state(x, y, z), b = state(x, y - 1, z);
        return s != null && s.getBlock().getJumpFactor() < 1 || b != null && b.getBlock().getJumpFactor() < 1;
    }

    /** How much the current in this cell helps to go that way, from -1 (against it) to 1; 0 in still water. */
    double corrente(int x, int y, int z, double dx, double dz) {
        BlockState s = state(x, y, z);
        double len = Math.sqrt(dx * dx + dz * dz);
        if (s == null || !isWater(s) || s.getFluidState().isSource() || len < 1e-3) return 0;
        for (Direction d : Direction.Plane.HORIZONTAL) if (state(x + d.getStepX(), y, z + d.getStepZ()) == null) return 0;
        var f = s.getFluidState().getFlow(level, new BlockPos(x, y, z));
        return (f.x * dx + f.z * dz) / len;
    }

    /** Still water at least two blocks deep, safe to land in from high up. Streams and waterfalls are not. */
    boolean deepStillWater(int x, int y, int z) {
        BlockState a = state(x, y, z), b = state(x, y - 1, z);
        return a != null && b != null && isWater(a) && isWater(b) && a.getFluidState().isSource() && b.getFluidState().isSource();
    }

    /** Feet may also be inside very thin blocks like carpets or a snow layer. */
    boolean feetOk(int x, int y, int z) {
        BlockState s = state(x, y, z);
        if (s == null || dangerous(s)) return false;
        if (openable(s)) return true;
        VoxelShape v = shape(s, x, y, z);
        return v.isEmpty() || v.max(Direction.Axis.Y) <= 0.2 || cabeNaEscada(s, x, y, z);
    }

    /** A position where the feet can rest: body fits and there is ground, water or a ladder. */
    boolean standable(int x, int y, int z) {
        if (!feetOk(x, y, z) || !passable(x, y + 1, z)) return false;
        return floor(x, y - 1, z) || water(x, y, z) || climbable(x, y, z) || !passable(x, y, z);
    }

    boolean natural(BlockState s) {
        return NATURAL.computeIfAbsent(s.getBlock(), b -> {
            if (NATURAL_IDS.contains(BuiltInRegistries.BLOCK.getKey(b).toString())) return true;
            return b.defaultBlockState().typeHolder().tags().anyMatch(t -> NATURAL_TAGS.contains(t.location().toString()));
        });
    }

    /** Lava next to a block means digging it would let the lava in. */
    boolean touchesLava(int x, int y, int z) {
        for (Direction d : Direction.values()) {
            BlockState s = state(x + d.getStepX(), y + d.getStepY(), z + d.getStepZ());
            if (s != null && isLava(s)) return true;
        }
        return false;
    }

    boolean fallingAbove(int x, int y, int z) {
        BlockState s = state(x, y + 1, z);
        return s != null && s.getBlock() instanceof FallingBlock;
    }

    /** True when the block can be dug out to clear a path. */
    boolean diggable(int x, int y, int z, boolean allowAnySolid) {
        BlockState s = state(x, y, z);
        if (s == null || s.isAir() || dangerous(s) || !s.getFluidState().isEmpty()) return false;
        if (s.hasBlockEntity() || s.getDestroySpeed(level, m.set(x, y, z)) < 0) return false;
        if (!allowAnySolid && !natural(s) && (liberado == null || !liberado.test(new BlockPos(x, y, z)))) return false;
        return !touchesLava(x, y, z) && (allowAnySolid || !seguraEscada(x, y, z));
    }

    /** A ladder hangs on this block: without it the ladder drops. */
    private boolean seguraEscada(int x, int y, int z) {
        for (Direction d : Direction.Plane.HORIZONTAL) {
            BlockState s = state(x + d.getStepX(), y, z + d.getStepZ());
            if (s != null && s.is(Blocks.LADDER) && s.getValue(LadderBlock.FACING) == d) return true;
        }
        return false;
    }

    /** Nothing solid (leaves aside) or liquid above this cell. False when not loaded. */
    boolean aberto(int x, int y, int z) {
        LevelChunk c = level.getChunkSource().getChunkNow(x >> 4, z >> 4);
        return c != null && c.getHeight(net.minecraft.world.level.levelgen.Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, x & 15, z & 15) <= y;
    }

    /** At least one face of the block touches air or a passable block, so a player could see and hit it. */
    boolean exposed(int x, int y, int z) {
        for (Direction d : Direction.values()) {
            int ax = x + d.getStepX(), ay = y + d.getStepY(), az = z + d.getStepZ();
            BlockState s = state(ax, ay, az);
            if (s != null && (s.isAir() || shape(s, ax, ay, az).isEmpty())) return true;
        }
        return false;
    }

    /** Some part of the block at b can be hit by a body standing at x, y, z (Visada), once the leaves of a tree in between are cleared. */
    boolean ve(int x, int y, int z, BlockPos b) {
        return Visada.ve(x, y, z, b.getX(), b.getY(), b.getZ(), this::tapa);
    }

    /** The leaf to clear first to see b from there; null when it is in sight, or when leaves are not what hides it. */
    BlockPos folhaNaFrente(int x, int y, int z, BlockPos b) {
        int[] f = Visada.primeiroMole(x, y, z, b.getX(), b.getY(), b.getZ(), this::tapa, (cx, cy, cz, de, ate) -> folha(state(cx, cy, cz)));
        return f == null ? null : new BlockPos(f[0], f[1], f[2]);
    }

    /** Leaves that grew on a tree, not the ones a player put there. */
    private static boolean folha(BlockState s) {
        var fixa = net.minecraft.world.level.block.LeavesBlock.PERSISTENT;
        return s != null && s.is(BlockTags.LEAVES) && s.hasProperty(fixa) && !s.getValue(fixa);
    }

    private boolean tapa(int x, int y, int z, double[] de, double[] ate) {
        BlockState s = state(x, y, z);
        if (s == null) return true;
        if (s.isAir() || folha(s)) return false;
        VoxelShape v = shape(s, x, y, z);
        return !v.isEmpty() && v.clip(new net.minecraft.world.phys.Vec3(de[0], de[1], de[2]), new net.minecraft.world.phys.Vec3(ate[0], ate[1], ate[2]), new BlockPos(x, y, z)) != null;
    }

    /** An empty spot, a liquid or grass: something goes there, nothing is hit there. */
    boolean vago(BlockPos b) {
        BlockState s = state(b);
        return s != null && s.canBeReplaced();
    }

    /**
     * Nearest spot (feet position) where the head is in open air, reached by swimming through water and empty cells
     * from where the bot is. Null when there is none within the limits.
     */
    static BlockPos nearestAir(net.minecraft.server.level.ServerPlayer p, int radius, int maxNodes) {
        int[] r = nearestAirDist(p, radius, maxNodes);
        return r == null ? null : new BlockPos(r[0], r[1], r[2]);
    }

    /** Same as nearestAir, as x, y, z and the number of cells to swim there. */
    static int[] nearestAirDist(net.minecraft.server.level.ServerPlayer p, int radius, int maxNodes) {
        World w = new World(p.level());
        BlockPos start = BlockPos.containing(p.getX(), p.getY() + 0.1, p.getZ());
        java.util.ArrayDeque<BlockPos> q = new java.util.ArrayDeque<>();
        java.util.HashMap<Long, Integer> seen = new java.util.HashMap<>();
        q.add(start);
        seen.put(start.asLong(), 0);
        Direction[] order = {Direction.UP, Direction.NORTH, Direction.SOUTH, Direction.EAST, Direction.WEST, Direction.DOWN};
        while (!q.isEmpty() && seen.size() < maxNodes) {
            BlockPos c = q.poll();
            int x = c.getX(), y = c.getY(), z = c.getZ();
            BlockState head = w.state(x, y + 1, z);
            if (head != null && head.getFluidState().isEmpty() && w.passable(x, y + 1, z) && w.feetOk(x, y, z)
                    && (w.water(x, y, z) || w.floor(x, y - 1, z))) {
                return new int[]{x, y, z, seen.get(c.asLong())};
            }
            int dist = seen.get(c.asLong()) + 1;
            for (Direction d : order) {
                BlockPos n = c.relative(d);
                if (Math.abs(n.getX() - start.getX()) > radius || Math.abs(n.getY() - start.getY()) > radius || Math.abs(n.getZ() - start.getZ()) > radius) continue;
                if (seen.containsKey(n.asLong())) continue;
                seen.put(n.asLong(), dist);
                BlockState s = w.state(n);
                if (s == null || isLava(s)) continue;
                if (isWater(s) || w.passable(n.getX(), n.getY(), n.getZ())) q.add(n);
            }
        }
        return null;
    }
}
