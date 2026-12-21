package com.mcfjit.frontend.packrat.macro;

/**
 * Execution tier selected by {@link IncrementalMacroLine} for a single Packrat macro evaluation.
 */
public enum ExecutionTier {

    /**
     * All macro variable values (or the expanded command text) matched the immediately preceding
     * evaluation; returned the cached parse outcome in O(k) with zero rule executions.
     */
    EXACT_CACHE_HIT,

    /**
     * Tier 2 fast path: seeded a reusable {@link com.mcfjit.frontend.packrat.core.MemoTable} using
     * only the unconditionally sound {@link TemplateInvariantFrontier} in O(frontier) without
     * scanning or shifting the full previous memo table.
     */
    FRONTIER_SPINE_FAST_PATH,

    /**
     * Tier 1 incremental path: shifted surviving pure memo entries from the previous parse via
     * {@link com.mcfjit.frontend.packrat.core.MemoTable#shiftInto}, reusing both static
     * template segments and subtrees inside unchanged variable slots.
     */
    INCREMENTAL_EDIT_SHIFT,

    /**
     * Tier 0 cold path: initial from-scratch Packrat parse with derivation tracing enabled to
     * populate the initial memo table and extract the initial {@link TemplateInvariantFrontier}.
     */
    INITIAL_FULL_PARSE
}
