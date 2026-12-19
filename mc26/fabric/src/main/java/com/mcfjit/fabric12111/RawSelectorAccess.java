package com.mcfjit.fabric12111;

import org.jetbrains.annotations.Nullable;

/**
 * Duck interface applied to {@link net.minecraft.commands.arguments.selector.EntitySelector}
 * capturing the exact validated raw selector text parsed by Vanilla {@code EntitySelectorParser}
 * for lossless {@code Mc26ArgUnpacker} lifting (ADR-1).
 */
public interface RawSelectorAccess {

    @Nullable
    String mcfjit$getRawSelector();

    void mcfjit$setRawSelector(@Nullable String rawSelector);
}
