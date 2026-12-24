package com.kxinha.claudecompanion.bot;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Predicate;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.TamableAnimal;
import net.minecraft.world.entity.animal.Animal;
import net.minecraft.world.entity.animal.sheep.Sheep;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;

/**
 * What is surely nobody's: the animals it may hunt and the plants it may pick (in doubt it leaves them
 * alone). The one place that decides it, for plans, meals and what helpers ask for. Server thread.
 */
final class Caca {
    private Caca() {}

    /** Nothing taken this near anything that says somebody lives here. */
    private static final int LONGE_DE_CASA = 32;

    /**
     * A food animal that is surely nobody's. Never one that is named, a baby, tamed, on a leash, with a fence, a door,
     * planks or anything else built within 8 blocks, or within 32 of a registered building, a bed, or any place it
     * remembers or the owner marked. Looks again when the animal has moved.
     */
    static Predicate<Entity> selvagem(Bot b) {
        record Visto(BlockPos onde, boolean livre) {}
        Map<UUID, Visto> vistos = new HashMap<>();
        Camas camas = new Camas();
        return e -> {
            if (!Actions.foodAnimal(e) || ((Animal) e).isLeashed() || e instanceof TamableAnimal t && t.isTame()) return false;
            Visto v = vistos.get(e.getUUID());
            if (v == null || !v.onde().closerThan(e.blockPosition(), 4)) vistos.put(e.getUUID(), v = new Visto(e.blockPosition(), semDono(b, e.blockPosition(), camas) && e.level() == b.player().level()));
            return v.livre();
        };
    }

    /** The beds around, looked up once for a whole herd and again only when the hunt has moved on. */
    private static final class Camas {
        private BlockPos de;
        private List<BlockPos> onde;

        boolean perto(ServerPlayer p, BlockPos c) {
            if (de == null || !de.closerThan(p.blockPosition(), 16)) {
                de = p.blockPosition();
                onde = Actions.findBlocks(p, s -> s.is(BlockTags.BEDS), 96, 64, null);
            }
            return onde.stream().anyMatch(q -> q.closerThan(c, LONGE_DE_CASA));
        }
    }

    private static boolean semDono(Bot b, BlockPos c, Camas camas) {
        ServerPlayer p = b.player();
        if (p == null) return false;
        String dim = p.level().dimension().identifier().toString();
        var r = b.rec;
        if (dim.equals(r.casaDim) && c.closerThan(new BlockPos(r.casaX, r.casaY, r.casaZ), LONGE_DE_CASA)
                || dim.equals(r.postoDim) && c.closerThan(new BlockPos(r.postoX, r.postoY, r.postoZ), LONGE_DE_CASA) || Construcoes26.perto(p.level(), c, LONGE_DE_CASA)) return false;
        synchronized (r) {
            if (r.places != null) for (var l : r.places) if (l.dim.equals(dim) && c.closerThan(new BlockPos(l.x, l.y, l.z), LONGE_DE_CASA)) return false;
        }
        for (BlockPos q : BlockPos.betweenClosed(c.offset(-8, -2, -8), c.offset(8, 3, 8)))
            if (Arvores.construido(p.level().getBlockState(q))) return false;
        return !camas.perto(p, c); // also beds it never walked by
    }

    // ---- What each one gives

    private static final Map<String, Set<String>> DE_QUEM = Map.of("minecraft:beef", Set.of("cow", "mooshroom"), "minecraft:porkchop", Set.of("pig"), "minecraft:mutton", Set.of("sheep"),
            "minecraft:chicken", Set.of("chicken"), "minecraft:rabbit", Set.of("rabbit"), "minecraft:leather", Set.of("cow", "mooshroom"), "minecraft:feather", Set.of("chicken"),
            "minecraft:white_wool", Set.of("sheep"));
    static final Set<String> CARNES = Set.of("minecraft:beef", "minecraft:porkchop", "minecraft:mutton", "minecraft:chicken", "minecraft:rabbit");

    static boolean caca(String item) {
        return item.equals(PlanoItens.CARNE) || DE_QUEM.containsKey(item);
    }

    /** Wild animals that drop this item; any of them for meat, or for an item it does not know. */
    static Predicate<Entity> para(Bot b, String item) {
        Predicate<Entity> livre = selvagem(b);
        Set<String> quem = DE_QUEM.get(item);
        return quem == null ? livre : e -> quem.contains(BuiltInRegistries.ENTITY_TYPE.getKey(e.getType()).getPath())
                && (!item.equals("minecraft:white_wool") || e instanceof Sheep s && !s.isSheared() && s.getColor() == net.minecraft.world.item.DyeColor.WHITE) && livre.test(e);
    }

    static int quantos(Bot b, ServerPlayer p, String item, int raio) {
        return p.level().getEntitiesOfClass(Animal.class, p.getBoundingBox().inflate(raio, 16, raio), para(b, item)).size();
    }

    // ---- Plants

    /** What grows by itself. Wheat, carrots, potatoes and beetroot are always somebody's field. */
    static final Map<String, Block> SOLTO = Map.of("minecraft:sugar_cane", Blocks.SUGAR_CANE, "minecraft:cactus", Blocks.CACTUS, "minecraft:pumpkin", Blocks.PUMPKIN,
            "minecraft:melon_slice", Blocks.MELON, "minecraft:brown_mushroom", Blocks.BROWN_MUSHROOM, "minecraft:red_mushroom", Blocks.RED_MUSHROOM);

    private static final int LUGARES = 8;

    /** A plant nobody put there, as far as can be told; of cane and cactus never the lowest block, so they grow back. */
    static Predicate<BlockPos> solta(Bot b) {
        Map<BlockPos, Boolean> lugares = new HashMap<>();
        Camas camas = new Camas();
        int[] neste = {0, 0}; // tick, places looked at in it: each one is some 10 000 blocks
        return c -> {
            ServerPlayer p = b.player();
            if (p == null) return false;
            BlockState s = p.level().getBlockState(c);
            if ((s.is(Blocks.SUGAR_CANE) || s.is(Blocks.CACTUS)) && !p.level().getBlockState(c.below()).is(s.getBlock())) return false;
            if (s.is(Blocks.PUMPKIN) || s.is(Blocks.MELON)) for (Direction d : Direction.Plane.HORIZONTAL) {
                String v = Inv.id(p.level().getBlockState(c.relative(d)).getBlock());
                if (v.endsWith("_stem")) return false;
            }
            BlockPos q = new BlockPos(c.getX() >> 2 << 2, c.getY() >> 2 << 2, c.getZ() >> 2 << 2);
            Boolean ja = lugares.get(q);
            if (ja != null) return ja;
            if (neste[0] != b.tickCount) {
                neste[0] = b.tickCount;
                neste[1] = 0;
            }
            if (++neste[1] > LUGARES) return false; // the nearest are enough
            return lugares.computeIfAbsent(q, k -> semDono(b, c, camas) && !cultivado(p, c));
        };
    }

    /** A row of cane or cactus often has no fence: anything a farm has within 16 blocks says no. */
    private static boolean cultivado(ServerPlayer p, BlockPos c) {
        for (BlockPos q : BlockPos.betweenClosed(c.offset(-16, -4, -16), c.offset(16, 4, 16))) {
            BlockState s = p.level().getBlockState(q);
            if (s.isAir()) continue;
            String id = Inv.id(s.getBlock());
            if (s.is(Blocks.FARMLAND) || id.endsWith("torch") || s.is(Blocks.HOPPER) || s.is(Blocks.PISTON) || s.is(Blocks.STICKY_PISTON) || s.is(Blocks.OBSERVER) || Arvores.construido(s)) return true;
        }
        return false;
    }
}
