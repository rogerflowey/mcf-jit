package com.mcfjit.turbo.mixin;

import net.minecraft.advancements.critereon.EnchantmentPredicate;
import net.minecraft.advancements.critereon.ItemPredicate;
import net.minecraft.tags.TagKey;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.alchemy.Potion;
import org.jetbrains.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

import java.util.Set;

@Mixin(ItemPredicate.class)
public interface AccessorItemPredicate {
    @Accessor("tag")
    @Nullable TagKey<Item> dpturbo$getTag();

    @Accessor("items")
    @Nullable Set<Item> dpturbo$getItems();

    @Accessor("enchantments")
    EnchantmentPredicate[] dpturbo$getEnchantments();

    @Accessor("storedEnchantments")
    EnchantmentPredicate[] dpturbo$getStoredEnchantments();

    @Accessor("potion")
    @Nullable Potion dpturbo$getPotion();
}
