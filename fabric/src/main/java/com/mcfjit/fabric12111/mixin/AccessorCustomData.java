package com.mcfjit.fabric12111.mixin;

import net.minecraft.nbt.CompoundTag;
import net.minecraft.world.item.component.CustomData;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/**
 * Exposes {@link CustomData}'s backing {@link CompoundTag} for strictly read-only NBT path queries
 * across MC 1.21.1–1.21.11 without paying a full {@link CustomData#copyTag()} deep-copy per check.
 * Callers MUST NEVER mutate the returned tag or return mutable children without {@code .copy()}.
 */
@Mixin(CustomData.class)
public interface AccessorCustomData {

    @Accessor("tag")
    CompoundTag mcfjit$getTag();
}
