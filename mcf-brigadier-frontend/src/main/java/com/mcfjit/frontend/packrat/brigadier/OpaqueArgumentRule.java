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
            value = argumentType.parse(reader, input.source());
        } catch (CommandSyntaxException | RuntimeException e) {
            input.setCursor(start);
            return null;
        }
        if (value == null) {
            input.setCursor(start);
            return null;
        }
        // Verify Brigadier argument delimiter (EOF or ' ') so examinedLength always covers it.
        if (input.canRead() && input.peek() != ' ') {
            input.setCursor(start);
            return null;
        }
        return value;
    }
}
