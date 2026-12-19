package com.mcfjit.fabric12111.mixin;

import net.minecraft.commands.arguments.blocks.BlockInput;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.Property;
import org.jetbrains.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

import java.util.Set;

/**
 * Exposes {@link BlockInput} internals so {@code Mc121ArgUnpacker} reads block state, defined
 * properties, and block-entity NBT tag via Fabric-remapped accessors without Mojmap reflection
 * and strictly fails closed on NBT-filtered block inputs (ADR-1).
 */
@Mixin(BlockInput.class)
public interface AccessorBlockInput {

    @Accessor("state")
    BlockState mcfjit$getState();

    @Accessor("properties")
    Set<Property<?>> mcfjit$getProperties();

    @Accessor("tag")
    @Nullable
    CompoundTag mcfjit$getTag();
}
