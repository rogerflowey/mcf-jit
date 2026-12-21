package com.mcfjit.frontend.packrat.core;

/**
 * Reference to a registered rule in a {@link Dictionary}, carrying a dense {@link #ruleId()} for
 * O(1) memo-table lookup without hashing.
 *
 * @param <S> input stream type
 * @param <T> parsed value type
 */
public interface NamedRule<S, T> {

    Atom<T> name();

    int ruleId();

    Rule<S, T> value();
}
