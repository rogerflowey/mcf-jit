package com.mcfjit.turbo.mixin;

import net.minecraft.advancements.critereon.EntityPredicate;
import net.minecraft.advancements.critereon.EntitySubPredicate;
import net.minecraft.advancements.critereon.EntityTypePredicate;
import net.minecraft.advancements.critereon.LocationPredicate;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(EntityPredicate.class)
public interface AccessorEntityPredicate {
    @Accessor("entityType")
    EntityTypePredicate dpturbo$getEntityType();

    @Accessor("location")
    LocationPredicate dpturbo$getLocation();

    @Accessor("steppingOnLocation")
    LocationPredicate dpturbo$getSteppingOnLocation();

    @Accessor("subPredicate")
    EntitySubPredicate dpturbo$getSubPredicate();
}
