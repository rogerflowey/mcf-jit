package com.mcfjit.turbo.mixin;

import net.minecraft.advancements.critereon.InventoryChangeTrigger;
import net.minecraft.advancements.critereon.ItemPredicate;
import net.minecraft.advancements.critereon.MinMaxBounds;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(InventoryChangeTrigger.TriggerInstance.class)
public interface AccessorInventoryChangeInstance {
    @Accessor("slotsOccupied")
    MinMaxBounds.Ints dpturbo$getSlotsOccupied();

    @Accessor("slotsFull")
    MinMaxBounds.Ints dpturbo$getSlotsFull();

    @Accessor("slotsEmpty")
    MinMaxBounds.Ints dpturbo$getSlotsEmpty();

    @Accessor("predicates")
    ItemPredicate[] dpturbo$getPredicates();
}
