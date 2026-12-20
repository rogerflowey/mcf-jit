package com.mcfjit.frontend;

import java.util.Objects;

/**
 * Compile-time payload embedded via {@code ConstantDynamic} on fail-closed Vanilla and
 * parametric-template command fallbacks (ADR-1 &amp; ADR-2).
 * <p>
 * Preserves the exact Vanilla parsed artifact ({@code UnboundEntryAction} / {@code ContextChain} /
 * {@code TemplateContextChain}) so fallback execution never re-parses static commands and
 * never drops modifiers or version-specific trailing arguments.
 *
 * @param originalUnboundAction  optional Vanilla {@code UnboundEntryAction} (from {@code PlainTextFunction}), or {@code null}
 * @param contextChainOrTemplate the {@code ContextChain<S>} (for plain commands) or {@code TemplateContextChain<S>}
 *                               (for parametric macro commands), or {@code null} for raw string fallback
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
