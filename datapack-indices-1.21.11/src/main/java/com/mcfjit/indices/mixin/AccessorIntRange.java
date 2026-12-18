package com.mcfjit.indices.mixin;

import net.minecraft.world.level.storage.loot.IntRange;
import net.minecraft.world.level.storage.loot.providers.number.NumberProvider;
import org.jetbrains.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(IntRange.class)
public interface AccessorIntRange {
    @Accessor("min")
    @Nullable
    NumberProvider dpindex$getMin();

    @Accessor("max")
    @Nullable
    NumberProvider dpindex$getMax();
}
