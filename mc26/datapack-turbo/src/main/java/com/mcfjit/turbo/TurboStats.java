package com.mcfjit.turbo;

import com.mcfjit.turbo.common.TurboServerContext;
import com.mcfjit.turbo.common.TurboStatsCollector;

import java.util.Map;

/**
 * Facade over the active server's {@link TurboStatsCollector} (ADR-7).
 * <p>
 * Holds ZERO mutable static counters: all telemetry lives on the active
 * {@link TurboServerContext} so singleplayer world switches start with clean stats.
 */
public final class TurboStats {

    private TurboStats() {
    }

    public static TurboStatsCollector activeCollector() {
        return TurboServerContext.active().stats();
    }

    public static void recordEntityLookup() {
        activeCollector().recordEntityLookup();
    }

    public static void recordEntityIndexHit(int candidatesScanned) {
        activeCollector().recordEntityIndexHit(candidatesScanned);
    }

    public static void recordEntityEmptyShortCircuit() {
        activeCollector().recordEntityEmptyShortCircuit();
    }

    public static void recordEntitySpatialFallback() {
        activeCollector().recordEntitySpatialFallback();
    }

    public static void recordTriggerDispatch(String triggerName, int totalListeners, int candidateListeners) {
        activeCollector().recordTriggerDispatch(triggerName, totalListeners, candidateListeners);
    }

    public static void recordParkedSkips(int count) {
        activeCollector().recordParkedSkips(count);
    }

    public static void recordGateSkips(int count) {
        activeCollector().recordGateSkips(count);
    }

    public static void recordEvalCacheHit() {
        activeCollector().recordEvalCacheHit();
    }

    public static void recordNbtFilteredRead() {
        activeCollector().recordNbtFilteredRead();
    }

    public static void recordNbtFilteredPredicate() {
        activeCollector().recordNbtFilteredPredicate();
    }

    public static void recordNbtUnfilteredFallback() {
        activeCollector().recordNbtUnfilteredFallback();
    }

    public static long entityLookups() { return activeCollector().entityLookups(); }
    public static long entityIndexHits() { return activeCollector().entityIndexHits(); }
    public static long entityEmptyShortCircuits() { return activeCollector().entityEmptyShortCircuits(); }
    public static long entitySpatialFallbacks() { return activeCollector().entitySpatialFallbacks(); }
    public static long entityCandidatesScanned() { return activeCollector().entityCandidatesScanned(); }

    public static long advTriggerCalls() { return activeCollector().advTriggerCalls(); }
    public static long advTotalListeners() { return activeCollector().advTotalListeners(); }
    public static long advCandidateListeners() { return activeCollector().advCandidateListeners(); }
    public static long advParkedSkips() { return activeCollector().advParkedSkips(); }
    public static long advGateSkips() { return activeCollector().advGateSkips(); }
    public static long advEvalCacheHits() { return activeCollector().advEvalCacheHits(); }

    public static long nbtFilteredReads() { return activeCollector().nbtFilteredReads(); }
    public static long nbtFilteredPredicates() { return activeCollector().nbtFilteredPredicates(); }
    public static long nbtUnfilteredFallbacks() { return activeCollector().nbtUnfilteredFallbacks(); }

    public static Map<String, long[]> perTriggerSnapshot() {
        return activeCollector().perTriggerSnapshot();
    }

    public static void resetNbt() {
        activeCollector().resetNbt();
    }

    public static void reset() {
        activeCollector().reset();
    }
}
