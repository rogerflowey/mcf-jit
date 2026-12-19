package com.mcfjit.turbo.mixin;

import net.minecraft.advancements.critereon.DamagePredicate;
import net.minecraft.advancements.critereon.DamageSourcePredicate;
import net.minecraft.advancements.critereon.EntityPredicate;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(DamagePredicate.class)
public interface AccessorDamagePredicate {
    @Accessor("sourceEntity")
    EntityPredicate dpturbo$getSourceEntity();

    @Accessor("type")
    DamageSourcePredicate dpturbo$getType();
}
