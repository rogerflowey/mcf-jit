package com.mcfjit.turbo.mixin;

import net.minecraft.world.level.storage.loot.predicates.CompositeLootItemCondition;
import net.minecraft.world.level.storage.loot.predicates.LootItemCondition;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;
//? if >=26.3 {
import net.minecraft.core.HolderSet;
//? } else {
//import java.util.List;
//? }

@Mixin(CompositeLootItemCondition.class)
public interface AccessorCompositeLootItemCondition {
    //? if >=26.3 {
    @Accessor("terms")
    HolderSet<LootItemCondition> dpturbo$getTerms();
    //? } else {
    //@Accessor("terms")
    //List<LootItemCondition> dpturbo$getTerms();
    //? }
}
