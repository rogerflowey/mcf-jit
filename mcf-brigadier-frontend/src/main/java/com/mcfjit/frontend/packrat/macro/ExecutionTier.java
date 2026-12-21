package com.mcfjit.frontend.packrat.macro;

/**
 * Execution tier selected by {@link IncrementalMacroLine} for a single macro evaluation.
 */
public enum ExecutionTier {

    /**
     * All macro variable values (or the expanded command text) matched the immediately preceding
     * evaluation; returned the cached parse outcome in O(k) with zero rule executions.
     */
    EXACT_CACHE_HIT,

    /**
     * Tier 3 fast path: executes a compiled flat-bytecode {@link CompiledSpineExecutor} generated
     * by a {@link SpineCompiler} directly over the expanded input and static segment coordinates,
     * with zero {@link com.mcfjit.frontend.packrat.core.MemoTable} or Packrat memo overhead.
     * Returning {@code null} triggers a clean, sound deopt to Tier 2/Tier 1.
     */
    ASM_COMPILED_SPINE,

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
