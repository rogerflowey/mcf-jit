package com.mcfjit.turbo.mixin;

import net.minecraft.advancements.critereon.BlockPredicate;
import net.minecraft.tags.TagKey;
import net.minecraft.world.level.block.Block;
import org.jetbrains.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

import java.util.Set;

@Mixin(BlockPredicate.class)
public interface AccessorBlockPredicate {
    @Accessor("tag")
    @Nullable TagKey<Block> dpturbo$getTag();

    @Accessor("blocks")
    @Nullable Set<Block> dpturbo$getBlocks();
}
