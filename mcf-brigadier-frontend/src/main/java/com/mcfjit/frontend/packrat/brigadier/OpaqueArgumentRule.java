package com.mcfjit.frontend.packrat.brigadier;

import com.mcfjit.frontend.packrat.core.ParseState;
import com.mcfjit.frontend.packrat.core.Rule;
import com.mojang.brigadier.arguments.ArgumentType;
import com.mojang.brigadier.exceptions.CommandSyntaxException;

import java.util.Objects;

/**
 * Universal Packrat {@link Rule} fallback for any Brigadier or modded {@link ArgumentType} not
 * handled by a dedicated grammar rule in {@link ArgumentGrammarRegistry}.
 * <p>
 * Runs {@link ArgumentType#parse(com.mojang.brigadier.StringReader, Object)} against a
 * {@link ScopedBrigadierReader} and enforces Brigadier's post-argument delimiter check (EOF or
 * {@code ' '}) inside the rule so {@code examinedLength} always covers the terminating delimiter.
 *
 * @param <S> Brigadier command source type
 */
public final class OpaqueArgumentRule<S> implements Rule<CommandTrackedInput<S>, Object> {

    /**
     * Sentinel representing a legitimate {@code null} return value from
     * {@link ArgumentType#parse(com.mojang.brigadier.StringReader, Object)} (for example, MC 1.21.11
     * {@code ResourceOrIdArgument} when an optional registry lookup is absent). Packrat rules reserve
     * raw Java {@code null} exclusively for parse failure; this sentinel is unwrapped back to
     * {@code null} at Brigadier {@link com.mojang.brigadier.context.ParsedArgument} materialization.
     */
    public static final Object NULL_PARSED_VALUE = new Object() {
        @Override
        public String toString() {
            return "<NULL_PARSED_VALUE>";
        }
    };

    /** Unwraps {@link #NULL_PARSED_VALUE} back to raw {@code null} for Brigadier contexts. */
    public static Object unwrapNullSentinel(Object value) {
        return value == NULL_PARSED_VALUE ? null : value;
    }

    private final ArgumentType<?> argumentType;
    private final boolean strictGetStringTaint;

    public OpaqueArgumentRule(ArgumentType<?> argumentType) {
        this(argumentType, false);
    }

    public OpaqueArgumentRule(ArgumentType<?> argumentType, boolean strictGetStringTaint) {
        this.argumentType = Objects.requireNonNull(argumentType, "argumentType");
        this.strictGetStringTaint = strictGetStringTaint;
    }

    public ArgumentType<?> argumentType() {
        return argumentType;
    }

    public boolean isStrictGetStringTaint() {
        return strictGetStringTaint;
    }

    @Override
    public Object parse(ParseState<CommandTrackedInput<S>> state) {
        CommandTrackedInput<S> input = state.input();
        int start = input.cursor();
        ScopedBrigadierReader reader = new ScopedBrigadierReader(input, strictGetStringTaint);
        Object value;
        try {
            value = BrigadierCompat.parseArgument(argumentType, reader, input.source());
        } catch (CommandSyntaxException | RuntimeException e) {
            input.setCursor(start);
            return null;
        }
        // Verify Brigadier argument delimiter (EOF or ' ') so examinedLength always covers it.
        if (input.canRead() && input.peek() != ' ') {
            input.setCursor(start);
            return null;
        }
        return value != null ? value : NULL_PARSED_VALUE;
    }
}
