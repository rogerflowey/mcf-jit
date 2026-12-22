package com.mcfjit.frontend.packrat.core;

import java.util.Objects;

/**
 * Immutable outcome of a parse pass executed via {@link IncrementalSession} or
 * {@link IncrementalParseState}.
 *
 * @param <T> parsed root value type ({@code null} when the parse failed)
 */
public record ParseResult<T>(
        T value,
        int consumedLength,
        ParseStats stats,
        MemoTable memoTable,
        DerivationNode trace
) {

    public ParseResult {
        Objects.requireNonNull(stats, "stats");
        Objects.requireNonNull(memoTable, "memoTable");
    }

    public boolean succeeded() {
        return value != null;
    }
}
