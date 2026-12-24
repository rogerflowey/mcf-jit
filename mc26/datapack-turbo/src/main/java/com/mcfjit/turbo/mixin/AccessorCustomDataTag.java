package com.mcfjit.turbo.mixin;

import net.minecraft.nbt.CompoundTag;
import net.minecraft.world.item.component.CustomData;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/**
 * Exposes {@link CustomData}'s backing {@link CompoundTag} for strictly read-only NBT checks
 * without paying a full {@link CustomData#copyTag()} deep-copy.
 * Callers MUST NEVER mutate the returned tag or leak mutable children without {@code .copy()}.
 */
@Mixin(CustomData.class)
public interface AccessorCustomDataTag {

    @Accessor("tag")
    CompoundTag dpturbo$getTag();
}
