package com.mcfjit.turbo.mixin;

import net.minecraft.advancements.critereon.EnchantmentPredicate;
import net.minecraft.world.item.enchantment.Enchantment;
import org.jetbrains.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(EnchantmentPredicate.class)
public interface AccessorEnchantmentPredicate {
    @Accessor("enchantment")
    @Nullable Enchantment dpturbo$getEnchantment();
}
