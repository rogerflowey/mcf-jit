package com.mcfjit.ir.model;

/**
 * Mode for {@code execute store result|success ...}.
 */
public enum StoreMode {
    RESULT,
    SUCCESS,
    /**
     * Command-block success counter accumulation: increments {@code JitExecState.successCount}
     * by 1 whenever {@code lastSuccess} is true (matching Vanilla {@code BaseCommandBlock}'s
     * {@code (success, result) -> { if (success) ++this.successCount; }} callback).
     */
    COUNT_SUCCESS
}
