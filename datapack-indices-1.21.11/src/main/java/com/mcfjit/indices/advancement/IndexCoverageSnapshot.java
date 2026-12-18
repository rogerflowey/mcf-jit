package com.mcfjit.indices.advancement;

/**
 * Snapshot of listener indexing coverage for a single {@link net.minecraft.advancements.CriterionTrigger}.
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
