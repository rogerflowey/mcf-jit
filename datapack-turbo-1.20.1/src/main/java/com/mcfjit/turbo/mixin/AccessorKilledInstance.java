package com.mcfjit.turbo.mixin;

import net.minecraft.advancements.critereon.ContextAwarePredicate;
import net.minecraft.advancements.critereon.KilledTrigger;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(KilledTrigger.TriggerInstance.class)
public interface AccessorKilledInstance {
    @Accessor("entityPredicate")
    ContextAwarePredicate dpturbo$getEntityPredicate();
}
