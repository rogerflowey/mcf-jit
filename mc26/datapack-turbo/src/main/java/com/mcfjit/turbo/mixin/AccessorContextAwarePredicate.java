package com.mcfjit.turbo.mixin;

import net.minecraft.advancements.criterion.ContextAwarePredicate;
import net.minecraft.world.level.storage.loot.predicates.LootItemCondition;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

import java.util.List;

@Mixin(ContextAwarePredicate.class)
public interface AccessorContextAwarePredicate {
    @Accessor("conditions")
    List<LootItemCondition> dpturbo$getConditions();
}
