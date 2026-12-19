package com.mcfjit.turbo.mixin;

import net.minecraft.advancements.critereon.BlockPredicate;
import net.minecraft.advancements.critereon.LocationPredicate;
import net.minecraft.advancements.critereon.MinMaxBounds;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.levelgen.structure.Structure;
import org.jetbrains.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(LocationPredicate.class)
public interface AccessorLocationPredicate {
    @Accessor("x")
    MinMaxBounds.Doubles dpturbo$getX();

    @Accessor("y")
    MinMaxBounds.Doubles dpturbo$getY();

    @Accessor("z")
    MinMaxBounds.Doubles dpturbo$getZ();

    @Accessor("biome")
    @Nullable ResourceKey<Biome> dpturbo$getBiome();

    @Accessor("structure")
    @Nullable ResourceKey<Structure> dpturbo$getStructure();

    @Accessor("dimension")
    @Nullable ResourceKey<Level> dpturbo$getDimension();

    @Accessor("block")
    BlockPredicate dpturbo$getBlock();
}
