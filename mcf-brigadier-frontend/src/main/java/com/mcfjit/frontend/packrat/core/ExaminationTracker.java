package com.mcfjit.frontend.packrat.core;

/**
 * Callback receiver used by {@link TrackedInput} to report character-examination high-water marks
 * and full-input taints to {@link IncrementalParseState}.
 */
public interface ExaminationTracker {

    ExaminationTracker NO_OP = new ExaminationTracker() {
        @Override
        public void noteExamined(int exclusiveEndPos) {
        }

        @Override
        public void noteExaminedRange(int startInclusive, int endExclusive) {
        }

        @Override
        public void noteFullInputExamined() {
        }
    };

    /**
     * Records that input up to {@code exclusiveEndPos} (half-open {@code [startPos, exclusiveEndPos)})
     * was examined. Passing {@code input.rawLength() + 1} records an EOF probe.
     */
    void noteExamined(int exclusiveEndPos);

    /**
     * Records that input in {@code [startInclusive, endExclusive)} was examined. If
     * {@code startInclusive} precedes the active rule's {@code startPos}, the active rule is
     * conservatively tainted (marked impure).
     */
    void noteExaminedRange(int startInclusive, int endExclusive);

    /**
     * Conservatively taints the active rule as having inspected arbitrary positions across the
     * entire input (e.g. via {@code getString()} or {@code getRead()}), preventing unsafe reuse
     * across edits.
     */
    void noteFullInputExamined();
}
