//? if >=26.4 {
package com.mcfjit.fabric12111.mixin;

import net.minecraft.commands.arguments.ValidationWrapper;
import net.minecraft.core.Holder;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/**
 * Exposes the wrapped {@link Holder} inside MC 26.4+ {@link ValidationWrapper} (used by
 * {@code LootPredicateArgument}) for zero-reparse predicate lifting (ADR-1 &amp; ADR-8).
 */
@Mixin(ValidationWrapper.class)
public interface AccessorValidationWrapper {

    @Accessor("result")
    Holder<?> mcfjit$getResult();
}
//? }
