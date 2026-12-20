package com.mcfjit.fabric12111;

import org.jetbrains.annotations.Nullable;

/**
 * Duck interface applied to {@link net.minecraft.commands.arguments.selector.EntitySelector}
 * capturing the exact validated raw selector text parsed by Vanilla {@code EntitySelectorParser}
 * for lossless {@code Mc26ArgUnpacker} lifting (ADR-1).
 */
public interface RawSelectorAccess {
    /**
     * Thread-local gate keeping {@code MixinEntitySelectorParser} disabled during normal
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
