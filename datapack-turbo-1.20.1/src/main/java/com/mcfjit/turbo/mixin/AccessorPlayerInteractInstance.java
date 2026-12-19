package com.mcfjit.turbo.mixin;

import net.minecraft.advancements.critereon.ContextAwarePredicate;
import net.minecraft.advancements.critereon.ItemPredicate;
import net.minecraft.advancements.critereon.PlayerInteractTrigger;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(PlayerInteractTrigger.TriggerInstance.class)
public interface AccessorPlayerInteractInstance {
    @Accessor("item")
    ItemPredicate dpturbo$getItem();

    @Accessor("entity")
    ContextAwarePredicate dpturbo$getEntity();
}
