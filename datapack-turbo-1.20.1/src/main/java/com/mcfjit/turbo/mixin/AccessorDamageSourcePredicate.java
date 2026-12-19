package com.mcfjit.turbo.mixin;

import net.minecraft.advancements.critereon.DamageSourcePredicate;
import net.minecraft.advancements.critereon.EntityPredicate;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(DamageSourcePredicate.class)
public interface AccessorDamageSourcePredicate {
    @Accessor("directEntity")
    EntityPredicate dpturbo$getDirectEntity();

    @Accessor("sourceEntity")
    EntityPredicate dpturbo$getSourceEntity();
}
