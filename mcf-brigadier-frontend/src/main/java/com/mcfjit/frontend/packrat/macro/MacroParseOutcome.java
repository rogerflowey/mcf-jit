package com.mcfjit.frontend.packrat.macro;

import com.mcfjit.frontend.packrat.core.ParseStats;

import java.util.Objects;

/**
 * Immutable outcome of a single {@link IncrementalMacroLine} evaluation.
 *
 * @param value        parsed AST / command value, or {@code null} when parsing failed or a variable was missing
 * @param expandedText expanded command text, or {@code null} when a required macro variable resolved to {@code null}
 * @param succeeded    {@code true} iff all required variables resolved and the grammar returned a non-null value
 * @param tier         execution tier used to produce this outcome
 * @param stats        per-pass Packrat execution and reuse statistics
 * @param <T>          root parsed value type
 */
public record MacroParseOutcome<T>(
        T value,
        String expandedText,
        boolean succeeded,
        ExecutionTier tier,
        ParseStats stats
) {

    public static final ParseStats ZERO_STATS = new ParseStats(0, 0, 0, 0, 0);

    public MacroParseOutcome {
        Objects.requireNonNull(tier, "tier");
        Objects.requireNonNull(stats, "stats");
    }

    /** Returns {@code true} when evaluation failed closed because a required variable resolved to {@code null}. */
    public boolean missingVariable() {
        return expandedText == null && !succeeded;
    }

    public static <T> MacroParseOutcome<T> missingVariable(ExecutionTier tier) {
        return new MacroParseOutcome<>(null, null, false, tier, ZERO_STATS);
    }
}
