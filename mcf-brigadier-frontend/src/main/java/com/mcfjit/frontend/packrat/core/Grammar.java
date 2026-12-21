package com.mcfjit.frontend.packrat.core;

import java.util.Objects;

/**
 * Validated Packrat grammar pairing a completely bound {@link Dictionary} with a top-level entry
 * {@link NamedRule}.
 *
 * @param <S> input stream type
 * @param <T> root AST / value type
 */
public record Grammar<S, T>(Dictionary<S> rules, NamedRule<S, T> top) {

    public Grammar {
        Objects.requireNonNull(rules, "rules");
        Objects.requireNonNull(top, "top");
        rules.checkAllBound();
        if (top.ruleId() < 0 || top.ruleId() >= rules.ruleCount() || rules.ruleById(top.ruleId()) != top) {
            throw new IllegalArgumentException("Top rule " + top + " does not belong to the provided Dictionary");
        }
    }

    public T parse(ParseState<S> state) {
        return state.parseTopRule(top);
    }
}
