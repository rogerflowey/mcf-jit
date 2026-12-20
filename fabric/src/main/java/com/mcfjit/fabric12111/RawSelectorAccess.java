package com.mcfjit.fabric12111;

import org.jetbrains.annotations.Nullable;

/**
 * Duck interface injected onto {@link net.minecraft.commands.arguments.selector.EntitySelector}
 * capturing the exact raw selector text parsed by {@code EntitySelectorParser} so
 * {@link Mc121ArgUnpacker} can lift Brigadier-parsed selectors with zero shadow parsing (ADR-1).
 */
public interface RawSelectorAccess {
    /**
     * Thread-local gate keeping {@code MixinEntitySelectorParserRaw} disabled during normal
     * Vanilla datapack loading so cold uncompiled functions retain zero extra selector Strings.
     * Hot functions slice lazily from Brigadier {@code ParsedCommandNode.getRange()} at lift time.
     */
    ThreadLocal<Boolean> CAPTURE_ENABLED = ThreadLocal.withInitial(() -> Boolean.FALSE);

    static boolean isCaptureEnabled() {
        return Boolean.TRUE.equals(CAPTURE_ENABLED.get());
    }

    @Nullable
    String mcfjit$getRawSelector();

    void mcfjit$setRawSelector(@Nullable String rawSelector);
}
