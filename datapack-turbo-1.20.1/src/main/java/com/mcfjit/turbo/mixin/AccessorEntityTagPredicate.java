package com.mcfjit.turbo.mixin;

import net.minecraft.tags.TagKey;
import net.minecraft.world.entity.EntityType;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(targets = "net.minecraft.advancements.critereon.EntityTypePredicate$TagPredicate")
public interface AccessorEntityTagPredicate {
    @Accessor("tag")
    TagKey<EntityType<?>> dpturbo$getTag();
}
