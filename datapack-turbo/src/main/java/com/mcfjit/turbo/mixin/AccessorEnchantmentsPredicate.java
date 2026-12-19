package com.mcfjit.turbo.mixin;

import net.minecraft.advancements.criterion.EnchantmentPredicate;
//? if >=1.21.5 {
import net.minecraft.core.component.predicates.EnchantmentsPredicate;
//? } else {
//import net.minecraft.advancements.criterion.ItemEnchantmentsPredicate;
//? }
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

import java.util.List;

//? if >=1.21.5 {
@Mixin(EnchantmentsPredicate.class)
//? } else {
//@Mixin(ItemEnchantmentsPredicate.class)
//? }
public interface AccessorEnchantmentsPredicate {
    @Accessor("enchantments")
    List<EnchantmentPredicate> dpturbo$getEnchantments();
}
