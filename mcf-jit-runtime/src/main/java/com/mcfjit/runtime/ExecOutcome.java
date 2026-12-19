package com.mcfjit.runtime;

/**
 * Three-state execution outcome distinguishing safe pre-execution fallbacks from
 * mid-execution failures (which MUST NEVER be re-executed in Tier-0 / Vanilla).
 */
public enum ExecOutcome {
    /** Compiled JIT function ran to completion (or halted cleanly on exhausted quota). */
    EXECUTED_OK,
    /** Rejected before any compiled bytecode ran; safe to execute Tier-0 fallback. */
    PRE_EXEC_FALLBACK,
    /** Exception thrown after compiled bytecode began executing; slot invalidated, NEVER re-run in Tier-0. */
    MID_EXEC_FAILED
}
