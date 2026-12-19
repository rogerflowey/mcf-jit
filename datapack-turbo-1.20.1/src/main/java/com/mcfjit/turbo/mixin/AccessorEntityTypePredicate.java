package com.mcfjit.turbo.mixin;

import net.minecraft.world.entity.EntityType;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(targets = "net.minecraft.advancements.critereon.EntityTypePredicate$TypePredicate")
public interface AccessorEntityTypePredicate {
    @Accessor("type")
    EntityType<?> dpturbo$getType();
}
