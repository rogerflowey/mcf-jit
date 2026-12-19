package com.mcfjit.turbo.mixin;

import net.minecraft.advancements.critereon.ConsumeItemTrigger;
import net.minecraft.advancements.critereon.ItemPredicate;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(ConsumeItemTrigger.TriggerInstance.class)
public interface AccessorConsumeItemInstance {
    @Accessor("item")
    ItemPredicate dpturbo$getItem();
}
