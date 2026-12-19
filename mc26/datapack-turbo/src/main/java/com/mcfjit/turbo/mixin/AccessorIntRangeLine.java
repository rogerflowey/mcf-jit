package com.mcfjit.turbo.mixin;

import net.minecraft.core.Holder;
import net.minecraft.world.level.storage.loot.IntRangePredicate;
import net.minecraft.world.level.storage.loot.providers.number.ints.ContextIntProvider;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

import java.util.Optional;

@Mixin(IntRangePredicate.Line.class)
public interface AccessorIntRangeLine {
    @Accessor("min")
    Optional<Holder<ContextIntProvider>> dpturbo$getMin();

    @Accessor("max")
    Optional<Holder<ContextIntProvider>> dpturbo$getMax();
}
