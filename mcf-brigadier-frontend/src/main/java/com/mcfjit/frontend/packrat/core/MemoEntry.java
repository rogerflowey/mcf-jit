package com.mcfjit.frontend.packrat.core;

/**
 * Immutable memoization record for a single {@code (ruleId, startPos)} evaluation.
 * <p>
 * {@code value == null} represents a cached negative (failed) match with {@code consumedLength == 0}.
 * {@code examinedLength} is the half-open high-water mark extent relative to {@code startPos}
 * ({@code [startPos, startPos + examinedLength)}). Impure entries ({@code pure == false}) are
 * retained within the current parse only and are never carried across edits.
 */
public record MemoEntry(
        int ruleId,
        int startPos,
        Object value,
        int consumedLength,
        int examinedLength,
        boolean pure,
        int generation
) {

    public MemoEntry(
            int ruleId,
            int startPos,
            Object value,
            int consumedLength,
            int examinedLength,
            boolean pure
    ) {
        this(ruleId, startPos, value, consumedLength, examinedLength, pure, 0);
    }

    public boolean succeeded() {
        return value != null;
    }

    public int endPos() {
        return startPos + consumedLength;
    }

    public int maxExaminedExclusive() {
        return startPos + examinedLength;
    }

    /**
     * Returns an entry representing this cached result at {@code newStartPos}, reusing {@code this}
     * directly with zero allocation when the position did not change and sharing {@code value}
     * without cloning when shifted.
     */
    public MemoEntry shiftedTo(int newStartPos) {
        if (newStartPos == this.startPos) {
            return this;
        }
        return new MemoEntry(ruleId, newStartPos, value, consumedLength, examinedLength, pure, generation);
    }
}
