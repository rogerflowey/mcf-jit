package com.mcfjit.frontend;

import java.util.Objects;

/**
 * Compile-time payload embedded via {@code ConstantDynamic} on fail-closed Vanilla and
 * Packrat command fallbacks.
 * <p>
 * Preserves the exact Vanilla parsed artifact ({@code UnboundEntryAction} / {@code ContextChain})
 * so fallback execution never re-parses static commands and never drops modifiers or
 * version-specific trailing arguments.
 *
 * @param originalUnboundAction  optional Vanilla {@code UnboundEntryAction} (from {@code PlainTextFunction}), or {@code null}
 * @param contextChainOrTemplate the {@code ContextChain<S>} (for plain commands) or template payload, or {@code null}
 * @param rawCommand             original command source text (for diagnostics &amp; single-call Vanilla fallback)
 * @param isTemplate             {@code true} when backed by a macro template rather than a static command
 */
public record VanillaCommandPayload(
        Object originalUnboundAction,
        Object contextChainOrTemplate,
        String rawCommand,
        boolean isTemplate
) {
    public VanillaCommandPayload {
        Objects.requireNonNull(rawCommand, "rawCommand");
    }

    public static VanillaCommandPayload forPlain(Object originalUnboundAction, Object contextChain, String rawCommand) {
        return new VanillaCommandPayload(originalUnboundAction, contextChain, rawCommand, false);
    }

    public static VanillaCommandPayload forTemplate(Object templateContextChain, String rawCommand) {
        return new VanillaCommandPayload(null, templateContextChain, rawCommand, true);
    }
}
