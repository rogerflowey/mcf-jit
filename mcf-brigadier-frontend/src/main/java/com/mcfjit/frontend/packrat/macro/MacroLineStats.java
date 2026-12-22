package com.mcfjit.frontend.packrat.macro;

/**
 * Aggregated execution, tier-distribution, spine, and reuse statistics for an
 * {@link IncrementalMacroLine}.
 */
public record MacroLineStats(
        long exactCacheHits,
        long frontierSeededParses,
        long incrementalShiftParses,
        long fullInitialParses,
        long missingVariableFailures,
        long spineHits,
        long spineDeopts,
        int compiledShapeCount,
        int invariantFrontierSize,
        long totalRuleExecutions,
        long totalCrossEditReuseHits,
        int baselineInitialRuleExecutions
) {

    public long totalEvaluations() {
        return exactCacheHits
                + frontierSeededParses
                + incrementalShiftParses
                + fullInitialParses
                + missingVariableFailures;
    }

    /**
     * Conservative estimate of rule executions avoided across cached/incremental/frontier
     * calls compared to re-running the baseline full initial parse each time.
     */
    public long estimatedRuleExecutionsSaved() {
        if (baselineInitialRuleExecutions <= 0) {
            return 0L;
        }
        long nonInitialSuccessfulCalls = exactCacheHits + frontierSeededParses + incrementalShiftParses;
        long totalNonInitialExecs = Math.max(0L, totalRuleExecutions - baselineInitialRuleExecutions);
        long baselineEquivalent = nonInitialSuccessfulCalls * (long) baselineInitialRuleExecutions;
        return Math.max(0L, baselineEquivalent - totalNonInitialExecs);
    }
}
