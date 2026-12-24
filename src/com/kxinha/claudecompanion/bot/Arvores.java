package com.kxinha.claudecompanion.bot;

import java.util.Set;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.block.LeavesBlock;
import net.minecraft.world.level.block.RotatedPillarBlock;
import net.minecraft.world.level.block.state.BlockState;

/** Game side of ArvoreRegra: reads the facts of a log in the world. Server thread. */
final class Arvores {
    private Arvores() {}

    /** May the bot cut this log as part of a tree? colocadosTarefa: positions this task itself put down. */
    static boolean cortar(ServerLevel lvl, BlockPos pos, Set<Long> colocadosTarefa) {
        return ArvoreRegra.cortar(fatos(lvl, pos, colocadosTarefa));
    }

    /** How far "is there wood around" looks; mining it looks as far. */
    static final int PERTO = 48;

    /** THE answer to "is there wood around": a log it may cut, within raio (two parts of the mod used to disagree). */
    static boolean madeira(net.minecraft.server.level.ServerPlayer p, int raio) {
        return madeira(p, raio, c -> true);
    }

    static boolean madeira(net.minecraft.server.level.ServerPlayer p, int raio, java.util.function.Predicate<BlockPos> serve) {
        return Actions.findBlocks(p, s -> s.is(BlockTags.LOGS), raio, 64, null).stream().anyMatch(c -> serve.test(c) && cortar(p.level(), c, Set.of()));
    }

    /** Nothing says somebody built with this log: not placed, not stripped, nothing built touching it or the logs joined to it. */
    static boolean semObra(ServerLevel lvl, BlockPos pos, Set<Long> colocadosTarefa) {
        return !colocadosTarefa.contains(pos.asLong()) && !Construcoes26.registrado(lvl, pos)
                && !descascada(Inv.id(lvl.getBlockState(pos).getBlock())) && !encostaConstrucao(lvl, pos, colocadosTarefa);
    }

    private static boolean descascada(String id) {
        return id.contains("stripped_") || id.endsWith("_wood") || id.endsWith("_hyphae");
    }

    /**
     * Same, remembering the trunks this task already judged a tree (troncos): once the foot is cut and the leaves have
     * decayed, what is left of the trunk looks like a construction, but it is still that tree. It only stands in for the lost
     * crown and foot: every log is still checked for signs of construction, when remembered and again when used.
     */
    static boolean cortar(ServerLevel lvl, BlockPos pos, Set<Long> colocadosTarefa, Set<Long> troncos) {
        if (troncos.contains(pos.asLong()) && semObra(lvl, pos, colocadosTarefa)) return true;
        if (!cortar(lvl, pos, colocadosTarefa)) return false;
        troncos.add(pos.asLong());
        for (int dir = -1; dir <= 1; dir += 2) {
            BlockPos c = pos;
            for (int i = 0; i < 40; i++) {
                c = c.above(dir);
                if (!lvl.getBlockState(c).is(BlockTags.LOGS) || !semObra(lvl, c, colocadosTarefa)) break;
                troncos.add(c.asLong());
            }
        }
        return true;
    }

    static ArvoreRegra.Fatos fatos(ServerLevel lvl, BlockPos pos, Set<Long> colocadosTarefa) {
        BlockState s = lvl.getBlockState(pos);
        String id = Inv.id(s.getBlock());
        boolean registrado = colocadosTarefa.contains(pos.asLong()) || Construcoes26.registrado(lvl, pos);
        boolean descascada = descascada(id);
        boolean eixoY = !s.hasProperty(RotatedPillarBlock.AXIS) || s.getValue(RotatedPillarBlock.AXIS) == net.minecraft.core.Direction.Axis.Y;
        boolean copa = false, chao = false, linha = false;
        if (eixoY) {
            // Follow the trunk up to its crown (big trees: the crown can be far above the lowest log).
            BlockPos top = pos;
            for (int i = 0; i < 40 && lvl.getBlockState(top.above()).is(BlockTags.LOGS); i++) top = top.above();
            copa = copaNatural(lvl, top);
            BlockPos base = pos;
            for (int i = 0; i < 40 && lvl.getBlockState(base.below()).is(BlockTags.LOGS); i++) base = base.below();
            chao = natural(lvl.getBlockState(base.below()));
        } else {
            var ax = s.getValue(RotatedPillarBlock.AXIS);
            BlockPos a = ax == net.minecraft.core.Direction.Axis.X ? pos.east() : pos.south();
            BlockPos b = ax == net.minecraft.core.Direction.Axis.X ? pos.west() : pos.north();
            boolean vizinho = lvl.getBlockState(a).is(BlockTags.LOGS) || lvl.getBlockState(b).is(BlockTags.LOGS);
            linha = vizinho && natural(lvl.getBlockState(pos.below()));
        }
        return new ArvoreRegra.Fatos(registrado, descascada, eixoY, copa, chao, linha, encostaConstrucao(lvl, pos, colocadosTarefa));
    }

    /** Natural leaves (or nether wart) around the top of the trunk: a box of 4 sideways, 1 below to 3 above. */
    private static boolean copaNatural(ServerLevel lvl, BlockPos top) {
        BlockPos.MutableBlockPos m = new BlockPos.MutableBlockPos();
        for (int dy = -1; dy <= 3; dy++)
            for (int dx = -4; dx <= 4; dx++)
                for (int dz = -4; dz <= 4; dz++) {
                    BlockState s = lvl.getBlockState(m.set(top.getX() + dx, top.getY() + dy, top.getZ() + dz));
                    if (s.is(BlockTags.WART_BLOCKS)) return true;
                    if (s.is(BlockTags.LEAVES) && (!s.hasProperty(LeavesBlock.PERSISTENT) || !s.getValue(LeavesBlock.PERSISTENT))) return true;
                }
        return false;
    }

    private static boolean natural(BlockState s) {
        return s.is(BlockTags.DIRT) || s.is(BlockTags.NYLIUM) || s.is(BlockTags.LOGS);
    }

    /** Built things next to this log, or to any log joined to it: a post holding up a cabin is as much of it as its top log. */
    private static boolean encostaConstrucao(ServerLevel lvl, BlockPos pos, Set<Long> colocadosTarefa) {
        if (!lvl.getBlockState(pos).is(BlockTags.LOGS)) return obraAoLado(lvl, pos, colocadosTarefa); // a leaf
        // The logs of one trunk are asked about one after the other: one answer for all of them within the tick.
        if (sabeLvl != lvl || sabeEm != lvl.getGameTime() || !colocadosTarefa.equals(sabeDe)) {
            sabe.clear();
            sabeLvl = lvl;
            sabeEm = lvl.getGameTime();
            sabeDe = Set.copyOf(colocadosTarefa);
        }
        Boolean ja = sabe.get(pos.asLong());
        if (ja != null) return ja;
        var l = ArvoreRegra.ligadas(new GrupoMina.Cel(pos.getX(), pos.getY(), pos.getZ()), c -> {
            BlockPos q = new BlockPos(c.x(), c.y(), c.z());
            // What is known to be built is no part of the tree, and leaning on it does not make the tree a building.
            return lvl.getBlockState(q).is(BlockTags.LOGS) && !colocadosTarefa.contains(q.asLong()) && !Construcoes26.registrado(lvl, q)
                    && !descascada(Inv.id(lvl.getBlockState(q).getBlock()));
        }, c -> obraAoLado(lvl, new BlockPos(c.x(), c.y(), c.z()), colocadosTarefa));
        for (var c : l.toras()) sabe.put(BlockPos.asLong(c.x(), c.y(), c.z()), l.obra());
        return l.obra();
    }

    private static final java.util.Map<Long, Boolean> sabe = new java.util.HashMap<>();
    private static ServerLevel sabeLvl;
    private static long sabeEm;
    private static Set<Long> sabeDe = Set.of();

    /** The last dirt and stone the bot put down (towers, bridges, shelters), of any task: no sign that somebody built there. */
    private static final Set<Long> entulhoDoBot = java.util.Collections.newSetFromMap(new java.util.LinkedHashMap<>() {
        @Override
        protected boolean removeEldestEntry(java.util.Map.Entry<Long, Boolean> e) {
            return size() > 2000;
        }
    });

    static void posto(BlockPos pos, BlockState s) {
        if (Inv.JUNK_IDS.contains(Inv.id(s.getBlock()))) entulhoDoBot.add(pos.asLong());
        else entulhoDoBot.remove(pos.asLong());
    }

    private static boolean obraAoLado(ServerLevel lvl, BlockPos pos, Set<Long> colocadosTarefa) {
        for (var d : net.minecraft.core.Direction.values()) {
            BlockPos q = pos.relative(d);
            BlockState n = lvl.getBlockState(q);
            if (n.isAir() || colocadosTarefa.contains(q.asLong()) || entulhoDoBot.contains(q.asLong())) continue;
            boolean registrado = Construcoes26.registrado(lvl, q);
            if (!registrado && construido(n)) return true;
            // It holds up something that no tree holds up.
            if (d == net.minecraft.core.Direction.UP && lvl.getBlockState(pos).is(BlockTags.LOGS)
                    && (registrado || !n.getCollisionShape(lvl, q).isEmpty() && !daMata(n))) return true;
        }
        return false;
    }

    /** Only somebody makes these. Not the workbench, furnace, chest or torch: people put those down next to living trees. */
    static boolean construido(BlockState n) {
        if (n.is(BlockTags.PLANKS) || n.is(BlockTags.STAIRS) || n.is(BlockTags.SLABS) || n.is(BlockTags.FENCES) || n.is(BlockTags.FENCE_GATES)
                || n.is(BlockTags.DOORS) || n.is(BlockTags.WALLS) || n.is(BlockTags.TRAPDOORS) || n.is(BlockTags.WOOL) || n.is(BlockTags.BEDS)
                || n.is(BlockTags.ALL_SIGNS) || n.is(BlockTags.BANNERS)) return true;
        String id = Inv.id(n.getBlock());
        // Mossy cobblestone alone is a boulder of the old taiga.
        return n.is(BlockTags.LOGS) && descascada(id) || id.endsWith(":cobblestone") || id.contains("glass") || id.contains("bricks") || id.contains("concrete")
                || id.contains("polished_") || id.contains("bookshelf") || id.endsWith("ladder") || id.contains("lantern") && !id.endsWith("jack_o_lantern") || id.endsWith("iron_bars");
    }

    private static boolean daMata(BlockState n) {
        if (n.is(BlockTags.LOGS) || n.is(BlockTags.LEAVES) || n.is(BlockTags.WART_BLOCKS) || n.is(BlockTags.DIRT) || n.is(BlockTags.NYLIUM)
                || n.is(BlockTags.BASE_STONE_OVERWORLD) || n.is(BlockTags.SAND) || n.is(BlockTags.SNOW)) return true;
        String id = Inv.id(n.getBlock());
        return id.contains("moss") || id.contains("mushroom") || id.contains("shroomlight") || id.contains("nest") || id.contains("creaking_heart")
                || id.contains("roots") || id.contains("gravel") || id.contains("vine");
    }
}
