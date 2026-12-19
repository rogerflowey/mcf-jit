package com.mcfjit.fabric12111;

import org.jetbrains.annotations.Nullable;

/**
 * Duck interface injected onto {@link net.minecraft.commands.arguments.selector.EntitySelector}
 * capturing the exact raw selector text parsed by {@code EntitySelectorParser} so
 * {@link Mc121ArgUnpacker} can lift Brigadier-parsed selectors with zero shadow parsing (ADR-1).
 */
public interface RawSelectorAccess {
    @Nullable
    String mcfjit$getRawSelector();

    void mcfjit$setRawSelector(@Nullable String rawSelector);
}
