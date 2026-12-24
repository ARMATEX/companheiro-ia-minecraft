package com.kxinha.claudecompanion.bot;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Predicate;

import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.tags.TagKey;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;

/** Inventory helpers. Slots follow Inventory numbering, 0 to 8 hotbar, 9 to 35 main. */
final class Inv {
    static final EquipmentSlot[] ARMOR = {EquipmentSlot.HEAD, EquipmentSlot.CHEST, EquipmentSlot.LEGS, EquipmentSlot.FEET};

    private Inv() {}

    static final java.util.Set<String> JUNK_IDS = TaskQueueCore.ENTULHO;

    /** Which junk to put down first (bridges, pillars, towers): what no task wants, cobblestone and stone last. */
    static final List<String> PREFERENCIA_ENTULHO = List.of("minecraft:dirt", "minecraft:coarse_dirt", "minecraft:andesite", "minecraft:diorite",
            "minecraft:granite", "minecraft:tuff", "minecraft:netherrack", "minecraft:basalt", "minecraft:blackstone", "minecraft:cobbled_deepslate",
            "minecraft:deepslate", "minecraft:cobblestone", "minecraft:stone");

    /**
     * User rule: material that takes part in ANY open task (what it collects, the ingredients of what it crafts, planks
     * of any wood while a craft holds a reservation) has the highest protection: it is put down as a bridge, tower or
     * pillar only when there is no other way.
     */
    static Predicate<ItemStack> protegido(ServerPlayer p) {
        return protegido(p, 0);
    }

    /** Same, counting only what tasks other than "exceto" need (another task's material is not recovered). */
    static Predicate<ItemStack> protegido(ServerPlayer p, long exceto) {
        Bot b = p == null ? null : BotManager.botDe(p.getUUID());
        if (b == null) return s -> false;
        java.util.Set<String> ids = b.tasks.itensProtegidos(exceto);
        boolean tabuas = b.tasks.temReserva(exceto);
        List<net.minecraft.tags.TagKey<Item>> tags = new java.util.ArrayList<>();
        for (String t : b.tasks.tagsProtegidas(exceto)) {
            try {
                tags.add(net.minecraft.tags.TagKey.create(net.minecraft.core.registries.Registries.ITEM, net.minecraft.resources.Identifier.parse(t)));
            } catch (RuntimeException e) {
                // not a valid tag name: nothing to protect for it
            }
        }
        List<net.minecraft.world.item.crafting.Ingredient> ings = new java.util.ArrayList<>();
        for (String item : b.tasks.itensAFabricar(exceto)) {
            Item it = exactItem(item);
            if (it == null) continue;
            List<List<net.minecraft.world.item.crafting.Ingredient>> grids = BotCompat.recipeGrids(p, it, true);
            if (!grids.isEmpty()) ings.addAll(grids.get(0));
        }
        return s -> {
            if (s.isEmpty()) return false;
            if (ids.contains(id(s.getItem()))) return true;
            if (tabuas && s.is(net.minecraft.tags.ItemTags.PLANKS)) return true;
            for (var t : tags) if (s.is(t)) return true;
            for (var ing : ings) if (ing != null && ing.test(s)) return true;
            return false;
        };
    }

    /** Junk that may be put down now (takes part in no open task). */
    static Predicate<ItemStack> entulhoLivre(ServerPlayer p) {
        Predicate<ItemStack> prot = protegido(p);
        return s -> JUNK.test(s) && !prot.test(s);
    }

    /** What may go down as a bridge, tower or pillar at all: junk, and as a last resort a task's own blocks (logs, planks). */
    static Predicate<ItemStack> colocavel(ServerPlayer p) {
        Predicate<ItemStack> prot = protegido(p);
        return s -> JUNK.test(s) || prot.test(s) && (s.is(net.minecraft.tags.ItemTags.LOGS) || s.is(net.minecraft.tags.ItemTags.PLANKS) || JUNK.test(s));
    }

    /**
     * Order to put blocks down: free junk first (by PREFERENCIA_ENTULHO, then the one there is most of), then what a
     * task needs (the one there is most of first). The only place that decides it. Rarity = quantity + this fixed
     * list.
     */
    static List<Integer> ordemEntulho(ServerPlayer p) {
        Predicate<ItemStack> prot = protegido(p), ok = colocavel(p);
        Map<String, Integer> qtd = summary(p);
        List<Integer> slots = new java.util.ArrayList<>();
        for (int i = 0; i < 36; i++) if (ok.test(p.getInventory().getItem(i))) slots.add(i);
        slots.sort(java.util.Comparator.comparingInt((Integer i) -> prot.test(p.getInventory().getItem(i)) ? 1 : 0)
                .thenComparingInt(i -> {
                    int k = PREFERENCIA_ENTULHO.indexOf(id(p.getInventory().getItem(i).getItem()));
                    return k < 0 ? PREFERENCIA_ENTULHO.size() : k;
                })
                .thenComparingInt(i -> -qtd.getOrDefault(id(p.getInventory().getItem(i).getItem()), 0)));
        return slots;
    }

    /** Holds the next block to put down by ordemEntulho. False: free junk; true: a task's material; null: nothing. */
    static Boolean holdEntulho(ServerPlayer p) {
        List<Integer> ordem = ordemEntulho(p);
        if (ordem.isEmpty()) return null;
        int slot = ordem.get(0);
        boolean reservado = protegido(p).test(p.getInventory().getItem(slot));
        select(p, slot);
        return reservado;
    }

    /** Why the next Body.place puts a block down, for the COLOCA line (cleared by it). Server thread. */
    static String colocaMotivo;
    static boolean colocaReservado;

    static void prepararColoca(String motivo, Boolean reservado) {
        colocaMotivo = motivo;
        colocaReservado = Boolean.TRUE.equals(reservado);
    }

    /** Cheap full blocks good for pillars and filling holes. */
    static final Predicate<ItemStack> JUNK = s -> !s.isEmpty() && JUNK_IDS.contains(id(s.getItem()));

    /** The junk block that digging this one gives, or nothing. */
    static ItemStack entulhoDe(BlockState s) {
        String b = id(s.getBlock());
        String i = switch (b) {
            case "minecraft:grass_block", "minecraft:podzol", "minecraft:mycelium", "minecraft:dirt_path", "minecraft:farmland" -> "minecraft:dirt";
            case "minecraft:stone" -> "minecraft:cobblestone";
            case "minecraft:deepslate" -> "minecraft:cobbled_deepslate";
            default -> b;
        };
        return JUNK_IDS.contains(i) ? new ItemStack(exactItem(i)) : ItemStack.EMPTY;
    }

    static String id(Item i) {
        return BuiltInRegistries.ITEM.getKey(i).toString();
    }

    static String id(Block b) {
        return BuiltInRegistries.BLOCK.getKey(b).toString();
    }

    /** Item filter: #tag, exact id, bare path (any namespace) or a substring of the id or display name. */
    static Predicate<ItemStack> itemFilter(String q) {
        if (q == null || q.isBlank() || q.equals("*") || q.equalsIgnoreCase("any")) return s -> !s.isEmpty();
        String f = q.trim().toLowerCase(Locale.ROOT);
        if (f.startsWith("#")) {
            Identifier rl = Identifier.tryParse(f.substring(1));
            if (rl == null) return s -> false;
            TagKey<Item> tag = TagKey.create(Registries.ITEM, rl);
            return s -> !s.isEmpty() && s.is(tag);
        }
        Item exact = exactItem(f);
        if (exact != null) return s -> !s.isEmpty() && s.getItem() == exact;
        return s -> !s.isEmpty() && (id(s.getItem()).contains(f) || s.getHoverName().getString().toLowerCase(Locale.ROOT).contains(f));
    }

    /** Resolves minecraft:iron_ingot or iron_ingot (vanilla first, then any namespace). Null when unknown. */
    static Item exactItem(String q) {
        String f = q.trim().toLowerCase(Locale.ROOT).replace(' ', '_');
        if (f.contains(":")) {
            Identifier rl = Identifier.tryParse(f);
            return rl == null ? null : BuiltInRegistries.ITEM.getOptional(rl).orElse(null);
        }
        Identifier v = Identifier.tryParse("minecraft:" + f);
        if (v != null) {
            Item i = BuiltInRegistries.ITEM.getOptional(v).orElse(null);
            if (i != null) return i;
        }
        for (Identifier rl : BuiltInRegistries.ITEM.keySet()) {
            if (rl.getPath().equals(f)) return BuiltInRegistries.ITEM.getValue(rl);
        }
        return null;
    }

    /**
     * Block filter. #tag, exact namespaced id, or a bare name: iron_ore matches every block whose path is iron_ore or
     * ends with _iron_ore (deepslate and modded variants), log matches every log. Stripped logs only when asked.
     * Anything else falls back to a substring of the id.
     */
    static Predicate<BlockState> blockFilter(String q) {
        String f = q.trim().toLowerCase(Locale.ROOT).replace(' ', '_');
        if (f.startsWith("#")) {
            Identifier rl = Identifier.tryParse(f.substring(1));
            if (rl == null) return s -> false;
            TagKey<Block> tag = TagKey.create(Registries.BLOCK, rl);
            return s -> s.is(tag);
        }
        if (f.contains(":")) {
            Identifier rl = Identifier.tryParse(f);
            Block exact = rl == null ? null : BuiltInRegistries.BLOCK.getOptional(rl).orElse(null);
            return s -> exact != null && s.getBlock() == exact;
        }
        boolean stripped = f.contains("stripped");
        Predicate<String> byPath = id -> {
            String path = id.substring(id.indexOf(':') + 1);
            return path.equals(f) || (path.endsWith("_" + f) && (stripped || !path.startsWith("stripped_")));
        };
        boolean any = false;
        for (Identifier rl : BuiltInRegistries.BLOCK.keySet()) {
            if (byPath.test(rl.toString())) { any = true; break; }
        }
        if (any) return cached(s -> byPath.test(id(s.getBlock())));
        return cached(s -> !s.isAir() && id(s.getBlock()).contains(f));
    }

    /** The answer only depends on the block, so remember it per block (chunk scans test thousands of states). */
    private static Predicate<BlockState> cached(Predicate<BlockState> f) {
        java.util.Map<Block, Boolean> m = new java.util.IdentityHashMap<>();
        return s -> m.computeIfAbsent(s.getBlock(), b -> f.test(s));
    }

    static int count(ServerPlayer p, Predicate<ItemStack> f) {
        Inventory inv = p.getInventory();
        int n = 0;
        for (int i = 0; i < 36; i++) {
            ItemStack s = inv.getItem(i);
            if (f.test(s)) n += s.getCount();
        }
        if (f.test(p.getOffhandItem())) n += p.getOffhandItem().getCount();
        return n;
    }

    /** Changes whenever an item, a count or a tool's wear changes anywhere in the inventory. */
    static int fingerprint(ServerPlayer p) {
        Inventory inv = p.getInventory();
        int h = 1;
        for (int i = 0; i < inv.getContainerSize(); i++) {
            ItemStack s = inv.getItem(i);
            if (s.isEmpty()) continue;
            h = h * 31 + i;
            h = h * 31 + System.identityHashCode(s.getItem());
            h = h * 31 + s.getCount();
            h = h * 31 + s.getDamageValue();
        }
        return h;
    }

    static int find(ServerPlayer p, Predicate<ItemStack> f) {
        Inventory inv = p.getInventory();
        if (f.test(inv.getItem(inv.getSelectedSlot()))) return inv.getSelectedSlot();
        for (int i = 0; i < 36; i++) if (f.test(inv.getItem(i))) return i;
        return -1;
    }

    /** Puts the stack in slot into the main hand by moving it to the hotbar. */
    static void select(ServerPlayer p, int slot) {
        Inventory inv = p.getInventory();
        if (slot < 0) return;
        if (slot < 9) {
            inv.setSelectedSlot(slot);
            return;
        }
        int hot = -1;
        for (int i = 0; i < 9; i++) if (inv.getItem(i).isEmpty()) { hot = i; break; }
        if (hot < 0) hot = inv.getSelectedSlot();
        ItemStack a = inv.getItem(hot);
        inv.setItem(hot, inv.getItem(slot));
        inv.setItem(slot, a);
        inv.setSelectedSlot(hot);
    }

    static boolean hold(ServerPlayer p, Predicate<ItemStack> f) {
        int s = find(p, f);
        if (s < 0) return false;
        select(p, s);
        return true;
    }

    /** Removes up to count matching items and returns them. */
    static List<ItemStack> take(ServerPlayer p, Predicate<ItemStack> f, int count) {
        List<ItemStack> out = new ArrayList<>();
        Inventory inv = p.getInventory();
        int left = count;
        for (int i = 0; i < 36 && left > 0; i++) {
            ItemStack s = inv.getItem(i);
            if (!f.test(s)) continue;
            ItemStack part = s.split(Math.min(left, s.getCount()));
            left -= part.getCount();
            out.add(part);
        }
        return out;
    }

    static void give(ServerPlayer p, ItemStack s) {
        if (s.isEmpty()) return;
        if (!p.getInventory().add(s) && !s.isEmpty()) p.drop(s, false);
    }

    /** Best tool in the inventory for the block, slot or -1 for the empty hand. */
    static int bestTool(ServerPlayer p, BlockState st) {
        Inventory inv = p.getInventory();
        if (Tfc.loaded() && Tfc.strawGrass(st)) {
            // TerraFirmaCraft: grass cut with a knife or scythe drops straw.
            for (int i = 0; i < 36; i++) if (Tfc.SHARP.test(inv.getItem(i))) return i;
        }
        int best = -1;
        float bestSpeed = 1.0f;
        boolean bestCorrect = !st.requiresCorrectToolForDrops();
        for (int i = 0; i < 36; i++) {
            ItemStack s = inv.getItem(i);
            if (s.isEmpty()) continue;
            if (s.isDamageableItem() && s.getMaxDamage() - s.getDamageValue() <= 2) continue;
            boolean correct = !st.requiresCorrectToolForDrops() || s.isCorrectToolForDrops(st);
            float speed = s.getDestroySpeed(st);
            if ((correct && !bestCorrect) || (correct == bestCorrect && speed > bestSpeed + 0.01f)) {
                best = i;
                bestSpeed = speed;
                bestCorrect = correct;
            }
        }
        return best;
    }

    static boolean canHarvest(ServerPlayer p, BlockState st) {
        if (!st.requiresCorrectToolForDrops()) return true;
        Inventory inv = p.getInventory();
        // Same rule as bestTool: a tool with 2 uses or less is kept, not used, so it does not count here either
        // (otherwise the bot "could" mine and then dug by hand).
        for (int i = 0; i < 36; i++) {
            ItemStack s = inv.getItem(i);
            if (!s.isCorrectToolForDrops(st)) continue;
            if (s.isDamageableItem() && s.getMaxDamage() - s.getDamageValue() <= 2) continue;
            return true;
        }
        return false;
    }

    /** Ticks to break the block with the best tool the bot carries, with its head out of the water. */
    static int breakTicks(ServerPlayer p, BlockState st, float hardness) {
        return breakTicks(p, st, hardness, false);
    }

    /** submerso: the head will be under water there. Where it is now says nothing about where it will dig. */
    static int breakTicks(ServerPlayer p, BlockState st, float hardness, boolean submerso) {
        int slot = bestTool(p, st);
        return breakTicks(p, slot < 0 ? ItemStack.EMPTY : p.getInventory().getItem(slot), st, hardness, submerso);
    }

    /**
     * Ticks to break the block with this tool in the hand (empty = by hand), carried or not: its Efficiency, and the
     * effects and attributes the bot has now, as the game counts them when the Digger breaks it.
     */
    static int breakTicks(ServerPlayer p, ItemStack tool, BlockState st, float hardness, boolean submerso) {
        if (hardness <= 0) return TempoQuebra.ticks(1, hardness, true);
        var fadiga = p.getEffect(net.minecraft.world.effect.MobEffects.MINING_FATIGUE);
        float v = TempoQuebra.velocidade(tool.isEmpty() ? 1.0f : tool.getDestroySpeed(st), atributo(p, tool, Attributes.MINING_EFFICIENCY),
                net.minecraft.world.effect.MobEffectUtil.hasDigSpeed(p) ? net.minecraft.world.effect.MobEffectUtil.getDigSpeedAmplification(p) : -1,
                fadiga == null ? -1 : fadiga.getAmplifier(), atributo(p, tool, Attributes.BLOCK_BREAK_SPEED),
                submerso ? atributo(p, tool, Attributes.SUBMERGED_MINING_SPEED) : 1);
        return TempoQuebra.ticks(v, hardness, !st.requiresCorrectToolForDrops() || !tool.isEmpty() && tool.isCorrectToolForDrops(st));
    }

    /** The player's attribute as it would be with this tool in the main hand instead of the one there now. */
    private static float atributo(ServerPlayer p, ItemStack tool, net.minecraft.core.Holder<net.minecraft.world.entity.ai.attributes.Attribute> qual) {
        var atual = p.getAttribute(qual);
        if (atual == null) return (float) qual.value().getDefaultValue();
        var conta = new net.minecraft.world.entity.ai.attributes.AttributeInstance(qual, x -> {});
        conta.replaceFrom(atual);
        ItemStack mao = p.getMainHandItem();
        if (!mao.isEmpty()) mao.forEachModifier(EquipmentSlot.MAINHAND, (a, m) -> {
            if (a.equals(qual)) conta.removeModifier(m.id());
        });
        if (!tool.isEmpty()) tool.forEachModifier(EquipmentSlot.MAINHAND, (a, m) -> {
            if (a.equals(qual)) conta.addOrUpdateTransientModifier(m);
        });
        return (float) conta.getValue();
    }

    /** Compact inventory listing, item id to count. */
    static Map<String, Integer> summary(ServerPlayer p) {
        Map<String, Integer> m = new LinkedHashMap<>();
        Inventory inv = p.getInventory();
        for (int i = 0; i < 36; i++) {
            ItemStack s = inv.getItem(i);
            if (!s.isEmpty()) m.merge(id(s.getItem()), s.getCount(), Integer::sum);
        }
        return m;
    }

    static int freeSlots(ServerPlayer p) {
        int n = 0;
        for (int i = 0; i < 36; i++) if (p.getInventory().getItem(i).isEmpty()) n++;
        return n;
    }

    /** Wears better armor found in the inventory. Returns what was put on, or null. */
    private static boolean isGold(ItemStack s) {
        return Gear.calmsPiglins(s);
    }

    static String equipBestArmor(ServerPlayer p) {
        String changed = null;
        // In the Nether one gold piece keeps the piglins calm: never swap the last one off, and put one on if carried.
        boolean nether = p.level().dimension() == net.minecraft.world.level.Level.NETHER;
        EquipmentSlot keepGold = null;
        if (nether) {
            for (EquipmentSlot slot : ARMOR) if (isGold(p.getItemBySlot(slot))) keepGold = slot;
            if (keepGold == null) {
                for (int i = 0; i < 36 && keepGold == null; i++) {
                    ItemStack s = p.getInventory().getItem(i);
                    if (isGold(s)) {
                        EquipmentSlot slot = Gear.slot(s);
                        p.getInventory().setItem(i, p.getItemBySlot(slot).copy());
                        p.setItemSlot(slot, s.copy());
                        keepGold = slot;
                        changed = id(s.getItem());
                    }
                }
            }
        }
        for (EquipmentSlot slot : ARMOR) {
            if (slot == keepGold) continue;
            ItemStack worn = p.getItemBySlot(slot);
            // A carved pumpkin is worn on purpose in the End (endermen stay calm): leave it there.
            if (slot == EquipmentSlot.HEAD && worn.is(net.minecraft.world.item.Items.CARVED_PUMPKIN)
                    && p.level().dimension() == net.minecraft.world.level.Level.END) continue;
            int best = -1;
            double bestDef = Gear.defense(worn, slot);
            for (int i = 0; i < 36; i++) {
                ItemStack s = p.getInventory().getItem(i);
                if (Gear.defense(s, slot) > bestDef) {
                    best = i;
                    bestDef = Gear.defense(s, slot);
                }
            }
            if (best >= 0) {
                ItemStack s = p.getInventory().getItem(best);
                p.getInventory().setItem(best, worn.copy());
                p.setItemSlot(slot, s.copy());
                changed = id(s.getItem());
            }
        }
        return changed;
    }

    /** Moves a shield from the inventory to an empty off hand. True when it did. */
    static boolean equipShield(ServerPlayer p) {
        if (!p.getOffhandItem().isEmpty()) return false;
        for (int i = 0; i < 36; i++) {
            ItemStack s = p.getInventory().getItem(i);
            if (s.getItem() instanceof net.minecraft.world.item.ShieldItem) {
                p.setItemSlot(EquipmentSlot.OFFHAND, s.copy());
                p.getInventory().setItem(i, ItemStack.EMPTY);
                return true;
            }
        }
        return false;
    }
}
