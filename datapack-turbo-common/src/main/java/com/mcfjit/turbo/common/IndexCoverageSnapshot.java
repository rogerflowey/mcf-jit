package com.mcfjit.turbo.common;

/**
 * Snapshot of listener indexing coverage for a single advancement criterion trigger (ADR-6).
 */
public record IndexCoverageSnapshot(
        String triggerName,
        int playerCount,
        int totalListeners,
        int indexedListeners,
        int parkedListeners,
        int gatedListeners,
        int wildcardListeners,
        int pendingTagListeners
) {
    public double indexedRatioPercent() {
        if (totalListeners <= 0) return 100.0;
        return 100.0 * (totalListeners - wildcardListeners) / totalListeners;
    }
}
