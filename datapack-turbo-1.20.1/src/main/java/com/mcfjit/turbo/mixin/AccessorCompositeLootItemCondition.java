package com.mcfjit.turbo.mixin;

import net.minecraft.world.level.storage.loot.predicates.CompositeLootItemCondition;
import net.minecraft.world.level.storage.loot.predicates.LootItemCondition;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(CompositeLootItemCondition.class)
public interface AccessorCompositeLootItemCondition {
    @Accessor("terms")
    LootItemCondition[] dpturbo$getTerms();
}
