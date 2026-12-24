package com.kxinha.claudecompanion.bot;

import net.minecraft.core.component.DataComponents;
import net.minecraft.tags.ItemTags;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;

/** Armor and tools by component and tag: since 1.21.5 they no longer have item classes of their own. */
final class Gear {
    private static final EquipmentSlot[] WORN = {EquipmentSlot.HEAD, EquipmentSlot.CHEST, EquipmentSlot.LEGS, EquipmentSlot.FEET};

    private Gear() {
    }

    /** Where a player wears it, or null when it is not something a player wears. */
    static EquipmentSlot slot(ItemStack s) {
        var e = s.get(DataComponents.EQUIPPABLE);
        return e != null && e.slot().getType() == EquipmentSlot.Type.HUMANOID_ARMOR ? e.slot() : null;
    }

    static double defense(ItemStack s, EquipmentSlot slot) {
        var m = s.get(DataComponents.ATTRIBUTE_MODIFIERS);
        return m == null || slot(s) != slot ? 0 : m.compute(Attributes.ARMOR, 0, slot);
    }

    static boolean calmsPiglins(ItemStack s) {
        return slot(s) != null && s.is(ItemTags.PIGLIN_SAFE_ARMOR);
    }

    static boolean wearsGold(Player p) {
        for (EquipmentSlot e : WORN) if (calmsPiglins(p.getItemBySlot(e))) return true;
        return false;
    }

    static boolean tool(ItemStack s) {
        return s.is(ItemTags.PICKAXES) || s.is(ItemTags.AXES) || s.is(ItemTags.SHOVELS) || s.is(ItemTags.HOES) || s.is(ItemTags.SWORDS);
    }
}
