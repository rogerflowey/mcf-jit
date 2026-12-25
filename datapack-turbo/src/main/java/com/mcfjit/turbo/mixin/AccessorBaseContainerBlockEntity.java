package com.mcfjit.turbo.mixin;

import net.minecraft.network.chat.Component;
import net.minecraft.world.LockCode;
import net.minecraft.world.level.block.entity.BaseContainerBlockEntity;
import org.jetbrains.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/**
 * Exposes {@link BaseContainerBlockEntity}'s {@code lockKey} and {@code name} fields across
 * MC 1.20.4–1.21.11 for zero-serialization {@code lock}/{@code Lock} and {@code CustomName}
 * NBT queries and direct in-place updates.
 */
@Mixin(BaseContainerBlockEntity.class)
public interface AccessorBaseContainerBlockEntity {

    @Accessor("lockKey")
    LockCode dpturbo$getLockKey();

    @Accessor("lockKey")
    void dpturbo$setLockKey(LockCode lockKey);

    @Accessor("name")
    @Nullable Component dpturbo$getName();

    @Accessor("name")
    void dpturbo$setName(@Nullable Component name);
}
