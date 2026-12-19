package com.mcfjit.turbo.mixin;

import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.storage.loot.predicates.ConditionReference;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(ConditionReference.class)
public interface AccessorConditionReference {
    @Accessor("name")
    ResourceLocation dpturbo$getName();
}
