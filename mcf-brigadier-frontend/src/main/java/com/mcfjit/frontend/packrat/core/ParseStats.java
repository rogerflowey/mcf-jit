package com.mcfjit.frontend.packrat.core;

/**
 * Execution and reuse counters collected during a single {@link IncrementalParseState} pass.
 */
public record ParseStats(
        int ruleExecutions,
        int sameParseMemoHits,
        int crossEditReuseHits,
        int shiftedEntries,
        int invalidatedEntries
) {

    public int totalMemoHits() {
        return sameParseMemoHits + crossEditReuseHits;
    }

    public int totalLookups() {
        return ruleExecutions + sameParseMemoHits + crossEditReuseHits;
    }
}
