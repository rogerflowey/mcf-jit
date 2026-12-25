package com.mcfjit.turbo.mixin;

import net.minecraft.world.entity.Entity;
import net.minecraft.world.item.component.CustomData;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/**
 * Exposes {@link Entity#customData} for strictly read-only {@code data} NBT checks without
 * running {@code saveWithoutId} or {@code CompoundTag.copy()}.
 */
@Mixin(Entity.class)
public interface AccessorEntityCustomData {

    @Accessor("customData")
    CustomData dpturbo$getCustomData();

    @Accessor("customData")
    void dpturbo$setCustomData(CustomData customData);
}
