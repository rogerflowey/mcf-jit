package com.mcfjit.fabric12111.mixin;

import com.mcfjit.fabric12111.RawSelectorAccess;
import net.minecraft.commands.arguments.selector.EntitySelector;
import org.jetbrains.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;

/**
 * Stores the exact validated raw selector string on {@link EntitySelector} instances produced
 * by {@link net.minecraft.commands.arguments.selector.EntitySelectorParser#parse()} (ADR-1).
 */
@Mixin(EntitySelector.class)
public abstract class MixinEntitySelector implements RawSelectorAccess {

    @Unique
    @Nullable
    private String mcfjit$rawSelector;

    @Override
    @Nullable
    public String mcfjit$getRawSelector() {
        return this.mcfjit$rawSelector;
    }

    @Override
    public void mcfjit$setRawSelector(@Nullable String rawSelector) {
        this.mcfjit$rawSelector = rawSelector;
    }
}
