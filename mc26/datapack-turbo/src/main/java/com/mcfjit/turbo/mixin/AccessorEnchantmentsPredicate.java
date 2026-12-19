package com.mcfjit.turbo.mixin;

//? if >=26.3 {
import net.minecraft.advancements.predicates.EnchantmentPredicate;
//? } else {
//import net.minecraft.advancements.criterion.EnchantmentPredicate;
//? }
import net.minecraft.core.component.predicates.EnchantmentsPredicate;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

import java.util.List;

@Mixin(EnchantmentsPredicate.class)
public interface AccessorEnchantmentsPredicate {
    @Accessor("enchantments")
    List<EnchantmentPredicate> dpturbo$getEnchantments();
}
