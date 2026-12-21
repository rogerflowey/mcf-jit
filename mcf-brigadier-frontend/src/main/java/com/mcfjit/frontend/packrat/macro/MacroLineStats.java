package com.mcfjit.frontend.packrat.macro;

/**
 * Aggregated execution, tier-distribution, spine, and reuse statistics for an
 * {@link IncrementalMacroLine}.
 */
public record MacroLineStats(
        long exactCacheHits,
        long asmSpineHits,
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

    /** Backwards-compatible 12-argument constructor (sets {@code asmSpineHits = 0}). */
    public MacroLineStats(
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
        this(
                exactCacheHits,
                0L,
                frontierSeededParses,
                incrementalShiftParses,
                fullInitialParses,
                missingVariableFailures,
                spineHits,
                spineDeopts,
                compiledShapeCount,
                invariantFrontierSize,
                totalRuleExecutions,
                totalCrossEditReuseHits,
                baselineInitialRuleExecutions
        );
    }

    public long totalEvaluations() {
        return exactCacheHits
                + asmSpineHits
                + frontierSeededParses
                + incrementalShiftParses
                + fullInitialParses
                + missingVariableFailures;
    }

    /**
     * Conservative estimate of rule executions avoided across cached/compiled/incremental/frontier
     * calls compared to re-running the baseline full initial parse each time.
     */
    public long estimatedRuleExecutionsSaved() {
        if (baselineInitialRuleExecutions <= 0) {
            return 0L;
        }
        long nonInitialSuccessfulCalls = exactCacheHits + asmSpineHits + frontierSeededParses + incrementalShiftParses;
        long totalNonInitialExecs = Math.max(0L, totalRuleExecutions - baselineInitialRuleExecutions);
        long baselineEquivalent = nonInitialSuccessfulCalls * (long) baselineInitialRuleExecutions;
        return Math.max(0L, baselineEquivalent - totalNonInitialExecs);
    }
}
