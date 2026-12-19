package com.mcfjit.turbo.advancement;

/**
 * Snapshot of listener indexing coverage for a single trigger index.
 */
public record IndexCoverageSnapshot(
        String triggerName,
        int playersTracked,
        int totalListeners,
        int indexedListeners,
        int wildcardListeners,
        int parkedListeners,
        int sharedGates
) {}
