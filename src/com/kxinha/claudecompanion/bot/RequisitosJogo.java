package com.kxinha.claudecompanion.bot;

import java.util.List;
import java.util.Map;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.block.Blocks;

/** The game side of Requisitos: reads the world, the game's fuel table, recipes and loot. Server thread. */
final class RequisitosJogo {
    private RequisitosJogo() {}

    /** Reads the world for the goal. Server thread. */
    public static Requisitos.Mundo ler(ServerPlayer p) {
        Map<String, Integer> bag = Inv.summary(p);
        boolean pedra = Inv.canHarvest(p, Blocks.IRON_ORE.defaultBlockState());
        boolean qualquer = Inv.canHarvest(p, Blocks.STONE.defaultBlockState());
        String pic = "none";
        for (String id : bag.keySet()) if (id.endsWith("_pickaxe")) pic = id.replace("minecraft:", "");
        boolean fornalhaPerto = Actions.findBlocks(p, Actions.furnaces(), 24, 64, null).stream().anyMatch(f -> Construcoes26.fornalhaDele(p.getUUID(), p.level(), f));
        List<BlockPos> ores = Actions.findBlocks(p, s -> s.is(Blocks.IRON_ORE) || s.is(Blocks.DEEPSLATE_IRON_ORE), 24, 64, null);
        int dMin = Integer.MAX_VALUE, dMax = 0;
        for (BlockPos b : ores) {
            int d = (int) Math.round(Math.sqrt(b.distSqr(p.blockPosition())));
            dMin = Math.min(dMin, d);
            dMax = Math.max(dMax, d);
        }
        int stone = Actions.findBlocks(p, s -> s.is(Blocks.STONE), 24, 1, null).size();
        int entrada = 0, saida = 0;
        boolean acesa = false;
        double comb = 0;
        for (BlockPos f : Actions.findBlocks(p, Actions.furnaces(), 24, 16, null)) {
            if (!Construcoes26.temLote(p.getUUID(), p.level(), f) || !(p.level().getBlockEntity(f) instanceof net.minecraft.world.level.block.entity.AbstractFurnaceBlockEntity fe)) continue;
            var in = fe.getItem(0);
            var fuel = fe.getItem(1);
            var out = fe.getItem(2);
            if (!in.isEmpty() && Inv.id(in.getItem()).equals("minecraft:raw_iron")) entrada += in.getCount();
            if (!out.isEmpty() && Inv.id(out.getItem()).equals("minecraft:iron_ingot")) saida += out.getCount();
            if (!fuel.isEmpty()) comb += fuel.getCount() * combustivelDoJogo(p.level()).applyAsDouble(Inv.id(fuel.getItem()));
            var bs = p.level().getBlockState(f);
            acesa |= bs.hasProperty(net.minecraft.world.level.block.AbstractFurnaceBlock.LIT) && bs.getValue(net.minecraft.world.level.block.AbstractFurnaceBlock.LIT);
        }
        return new Requisitos.Mundo(bag, pedra, qualquer, pic, bag.containsKey("minecraft:furnace"), fornalhaPerto, ores.size(),
                ores.isEmpty() ? 0 : dMin, dMax, stone, entrada, saida, acesa, comb, combustivelDoJogo(p.level()));
    }
    /** The game's own fuel table (vanilla and mods): burn ticks / 200 per item. Server thread. */
    static java.util.function.ToDoubleFunction<String> combustivelDoJogo(net.minecraft.server.level.ServerLevel lvl) {
        var fv = lvl.fuelValues();
        return id -> {
            var it = net.minecraft.core.registries.BuiltInRegistries.ITEM.getOptional(net.minecraft.resources.Identifier.parse(id));
            if (it.isEmpty()) return 0;
            return fv.burnDuration(new net.minecraft.world.item.ItemStack(it.get())) / 200.0;
        };
    }
    /** What a furnace makes from this item, by the game's smelting recipes (mods included). Server thread. */
    static String produtoDoJogo(net.minecraft.server.level.ServerLevel lvl, String id) {
        var it = net.minecraft.core.registries.BuiltInRegistries.ITEM.getOptional(net.minecraft.resources.Identifier.parse(id));
        if (it.isEmpty()) return null;
        var r = BotCompat.smeltResult(lvl, new net.minecraft.world.item.ItemStack(it.get()));
        return r.isEmpty() ? null : Inv.id(r.getItem());
    }
    /** What breaking this block drops with the bot's best tool, by the loot table (mods included). Server thread. */
    static String dropDe(ServerPlayer p, net.minecraft.world.level.block.state.BlockState st) {
        int slot = Inv.bestTool(p, st);
        var tool = slot < 0 ? net.minecraft.world.item.ItemStack.EMPTY : p.getInventory().getItem(slot);
        String proprio = Inv.id(st.getBlock().asItem()), primeiro = null;
        try {
            // Loot is a draw (gravel gives flint 1 time in 10): the block's own item wins when it comes in any of 8 draws.
            for (int i = 0; i < 8; i++) {
                for (var d : net.minecraft.world.level.block.Block.getDrops(st, p.level(), p.blockPosition(), null, p, tool)) {
                    if (d.isEmpty()) continue;
                    String id = Inv.id(d.getItem());
                    if (id.equals(proprio)) return id;
                    if (primeiro == null) primeiro = id;
                }
            }
        } catch (RuntimeException | LinkageError e) {
            // A mod's loot table that throws must not take the server tick down (this runs outside Bot.tick's try).
            com.kxinha.claudecompanion.ClaudeCompanion.LOG.warn("AVISO tabela de itens de {} falhou: {}", Inv.id(st.getBlock()), e.toString());
            return null;
        }
        return primeiro;
    }
    /** Every item the blocks of a mine task drop ("#minecraft:logs": all the logs), to count them together. Server thread. */
    static java.util.Set<String> dropsDe(ServerPlayer p, com.google.gson.JsonObject a) {
        java.util.Set<String> out = new java.util.HashSet<>();
        var f = a.has("block") ? Inv.blockFilter(a.get("block").getAsString()) : null;
        if (f == null) return out;
        for (var b : net.minecraft.core.registries.BuiltInRegistries.BLOCK) {
            // A crop's default state is just planted and drops only seeds: left to the largest gain rule.
            if (b instanceof net.minecraft.world.level.block.CropBlock || !f.test(b.defaultBlockState())) continue;
            String d = dropDe(p, b.defaultBlockState());
            if (d != null) out.add(d);
        }
        return out;
    }
    /**
     * The blocks of this mine task practically always drop one of these items (10 of 16 draws): then having fewer in the
     * backpack means drops were lost, and mining on gets there. False for leaves, crops and other chance drops. Blocks
     * that never drop anything (infested stone) do not make it uncertain. With an exact "drop", only the block asked for
     * is judged, not every name the loose filter also takes ("stone": end_stone, infested_stone...).
     */
    static boolean dropCerto(ServerPlayer p, com.google.gson.JsonObject a, java.util.Set<String> alvos) {
        var f = a.has("block") ? Inv.blockFilter(a.get("block").getAsString()) : null;
        if (f == null || alvos.isEmpty()) return false;
        String exato = a.has("drop") ? a.get("block").getAsString().trim().toLowerCase(java.util.Locale.ROOT) : null;
        if (exato != null && !exato.contains(":")) exato = "minecraft:" + exato;
        boolean algum = false;
        try {
            for (var b : net.minecraft.core.registries.BuiltInRegistries.BLOCK) {
                var st = b.defaultBlockState();
                if (!f.test(st) || exato != null && !Inv.id(b).equals(exato)) continue;
                if (b instanceof net.minecraft.world.level.block.CropBlock) return false;
                int slot = Inv.bestTool(p, st), sim = 0, algo = 0;
                var tool = slot < 0 ? net.minecraft.world.item.ItemStack.EMPTY : p.getInventory().getItem(slot);
                for (int i = 0; i < 16; i++) {
                    var drops = net.minecraft.world.level.block.Block.getDrops(st, p.level(), p.blockPosition(), null, p, tool);
                    if (drops.stream().anyMatch(d -> !d.isEmpty())) algo++;
                    if (drops.stream().anyMatch(d -> !d.isEmpty() && alvos.contains(Inv.id(d.getItem())))) sim++;
                }
                if (algo == 0) continue;
                if (sim < 10) return false;
                algum = true;
            }
        } catch (RuntimeException | LinkageError e) {
            return false;
        }
        return algum;
    }
    /** This block, broken with the best tool here, practically always drops something (10 of 16 draws). Not leaves, nor glass. Server thread. */
    static boolean quaseSempreSolta(ServerPlayer p, net.minecraft.world.level.block.state.BlockState st) {
        int slot = Inv.bestTool(p, st), algo = 0;
        var tool = slot < 0 ? net.minecraft.world.item.ItemStack.EMPTY : p.getInventory().getItem(slot);
        try {
            for (int i = 0; i < 16; i++)
                if (net.minecraft.world.level.block.Block.getDrops(st, p.level(), p.blockPosition(), null, p, tool).stream().anyMatch(d -> !d.isEmpty())) algo++;
        } catch (RuntimeException | LinkageError e) {
            return false; // a mod's table that throws says nothing
        }
        return algo >= 10;
    }
    /** Weakest pickaxe that drops this block, or null when no pickaxe is needed. Server thread (item components). */
    static String picaretaPara(net.minecraft.world.level.block.state.BlockState st) {
        if (!st.requiresCorrectToolForDrops()) return null;
        for (String id : Requisitos.PICARETAS) {
            var it = net.minecraft.core.registries.BuiltInRegistries.ITEM.getValue(net.minecraft.resources.Identifier.parse(id));
            if (new net.minecraft.world.item.ItemStack(it).isCorrectToolForDrops(st)) return id;
        }
        return null;
    }
    /** A pickaxe in the backpack that drops this block and has more than 1 use left. Server thread. */
    /** The backpack without the pickaxes that are worn out: one with no use left is no pickaxe to get anything with. */
    static Map<String, Integer> mochilaUtil(ServerPlayer p) {
        Map<String, Integer> m = new java.util.HashMap<>(Inv.summary(p));
        for (int i = 0; i < p.getInventory().getContainerSize(); i++) {
            var s = p.getInventory().getItem(i);
            if (!s.isEmpty() && s.isDamageableItem() && s.getMaxDamage() - s.getDamageValue() <= 2 && Inv.id(s.getItem()).endsWith("_pickaxe"))
                m.computeIfPresent(Inv.id(s.getItem()), (k, n) -> n > 1 ? n - 1 : null);
        }
        return m;
    }

    /** Blocks like this one that the tools it carries still break, all of them together. */
    static int usos(ServerPlayer p, net.minecraft.world.level.block.state.BlockState st) {
        long n = 0;
        for (int i = 0; i < p.getInventory().getContainerSize(); i++) {
            var s = p.getInventory().getItem(i);
            if (s.isEmpty() || !s.isCorrectToolForDrops(st)) continue;
            if (!s.isDamageableItem()) return Integer.MAX_VALUE;
            n += Math.max(0, s.getMaxDamage() - s.getDamageValue() - 2);
        }
        return (int) Math.min(Integer.MAX_VALUE, n);
    }

    static boolean temFerramenta(ServerPlayer p, net.minecraft.world.level.block.state.BlockState st) {
        var inv = p.getInventory();
        for (int i = 0; i < inv.getContainerSize(); i++) {
            var s = inv.getItem(i);
            if (s.isEmpty() || !s.isCorrectToolForDrops(st)) continue;
            if (!s.isDamageableItem() || s.getMaxDamage() - s.getDamageValue() > 2) return true;
        }
        return false;
    }
}
