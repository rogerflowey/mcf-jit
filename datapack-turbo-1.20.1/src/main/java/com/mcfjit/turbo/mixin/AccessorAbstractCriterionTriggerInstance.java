package com.mcfjit.turbo.mixin;

import net.minecraft.advancements.critereon.AbstractCriterionTriggerInstance;
import net.minecraft.advancements.critereon.ContextAwarePredicate;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(AbstractCriterionTriggerInstance.class)
public interface AccessorAbstractCriterionTriggerInstance {
    @Accessor("player")
    ContextAwarePredicate dpturbo$getPlayerPredicate();
}
