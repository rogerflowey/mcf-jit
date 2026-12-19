package com.mcfjit.turbo.mixin;

import net.minecraft.advancements.critereon.ContextAwarePredicate;
import net.minecraft.advancements.critereon.ItemUsedOnLocationTrigger;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(ItemUsedOnLocationTrigger.TriggerInstance.class)
public interface AccessorItemUsedOnLocationInstance {
    @Accessor("location")
    ContextAwarePredicate dpturbo$getLocation();
}
