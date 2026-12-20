package com.mcfjit.fabric12111.mixin;

import net.minecraft.commands.arguments.blocks.BlockInput;
import net.minecraft.nbt.CompoundTag;
import org.jetbrains.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/**
 * Exposes {@link BlockInput#tag} so {@code Mc26ArgUnpacker} strictly fails closed on NBT-filtered
 * block matchers without losing NBT fidelity (ADR-1).
 */
@Mixin(BlockInput.class)
public interface AccessorBlockInput {

    @Accessor("tag")
    @Nullable
    CompoundTag mcfjit$getTag();
}
