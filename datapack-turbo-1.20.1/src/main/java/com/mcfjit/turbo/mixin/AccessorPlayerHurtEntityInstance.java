package com.mcfjit.turbo.mixin;

import net.minecraft.advancements.critereon.ContextAwarePredicate;
import net.minecraft.advancements.critereon.PlayerHurtEntityTrigger;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(PlayerHurtEntityTrigger.TriggerInstance.class)
public interface AccessorPlayerHurtEntityInstance {
    @Accessor("entity")
    ContextAwarePredicate dpturbo$getEntity();
}
