package com.kxinha.claudecompanion;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.crafting.CraftingRecipe;
import net.minecraft.world.item.crafting.Ingredient;
import net.minecraft.world.item.crafting.Recipe;
import net.minecraft.world.item.crafting.RecipeHolder;
import net.minecraft.world.item.crafting.RecipeMap;
import net.minecraft.world.item.crafting.RecipeType;
import net.minecraft.world.item.crafting.ShapedRecipe;
import net.minecraft.world.item.crafting.display.SlotDisplayContext;

/** What Minecraft 26.1 does differently from 1.21.1, in one place. */
public final class Mc {
    private Mc() {}

    private static RecipeMap indexed;
    private static Map<Item, List<RecipeHolder<CraftingRecipe>>> crafting = Map.of();

    /** What a recipe makes, from its recipe book display. Empty for special and machine recipes without one. */
    public static ItemStack result(Recipe<?> r, ServerLevel lvl) {
        for (var d : r.display()) {
            ItemStack s = d.result().resolveForFirstStack(SlotDisplayContext.fromLevel(lvl));
            if (!s.isEmpty()) return s;
        }
        return ItemStack.EMPTY;
    }

    /** Ingredients in grid order; null marks an empty cell of a shaped recipe. */
    public static List<Ingredient> ingredients(Recipe<?> r) {
        List<Ingredient> out = new ArrayList<>();
        if (r instanceof ShapedRecipe s) for (var i : s.getIngredients()) out.add(i.orElse(null));
        else out.addAll(r.placementInfo().ingredients());
        return out;
    }

    public static ItemStack[] options(Ingredient i) {
        return i == null ? new ItemStack[0] : i.items().map(ItemStack::new).toArray(ItemStack[]::new);
    }

    /** Crafting recipes by result. Indexed once per recipe reload: asking every recipe for its display is slow in a big pack. */
    public static synchronized List<RecipeHolder<CraftingRecipe>> craftingFor(ServerLevel lvl, Item target) {
        RecipeMap now = lvl.getServer().getRecipeManager().recipeMap();
        if (now != indexed) {
            Map<Item, List<RecipeHolder<CraftingRecipe>>> m = new IdentityHashMap<>();
            for (RecipeHolder<CraftingRecipe> h : now.byType(RecipeType.CRAFTING)) {
                try {
                    if (h.value().isSpecial()) continue;
                    ItemStack s = result(h.value(), lvl);
                    if (!s.isEmpty()) m.computeIfAbsent(s.getItem(), k -> new ArrayList<>()).add(h);
                } catch (RuntimeException e) {
                    ClaudeCompanion.LOG.debug("Skipped recipe {}", h.id(), e);
                }
            }
            crafting = m;
            indexed = now;
        }
        return crafting.getOrDefault(target, List.of());
    }

    public static List<ItemStack> armor(ServerPlayer p) {
        return List.of(p.getItemBySlot(EquipmentSlot.FEET), p.getItemBySlot(EquipmentSlot.LEGS),
                p.getItemBySlot(EquipmentSlot.CHEST), p.getItemBySlot(EquipmentSlot.HEAD));
    }

    public static void teleport(ServerPlayer p, ServerLevel lvl, double x, double y, double z, float yaw, float pitch) {
        p.teleportTo(lvl, x, y, z, Set.of(), yaw, pitch, true);
    }

    public static String describe(InteractionResult r) {
        return r.consumesAction() ? "SUCCESS" : r == InteractionResult.FAIL ? "FAIL" : "PASS";
    }

    /** The recipe index belongs to a world: dropped when its server stops. */
    static synchronized void forget() {
        indexed = null;
        crafting = Map.of();
    }

    public static MinecraftServer server(ServerPlayer p) {
        return p.level().getServer();
    }
}
