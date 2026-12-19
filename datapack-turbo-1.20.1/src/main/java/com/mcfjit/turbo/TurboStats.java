package com.mcfjit.turbo;

import java.util.concurrent.atomic.AtomicLong;

/**
 * Lightweight telemetry counters for Datapack Turbo across all three optimization pillars:
 * <ol>
 *   <li>Entity secondary index (Pillar 1)</li>
 *   <li>Advancement trigger inverted indices (Pillar 2)</li>
 *   <li>Selective entity NBT serialization via FilteringCompoundTag (Pillar 3)</li>
 * </ol>
 */
public final class TurboStats {

    // Pillar 1: Entity Index
    private static final AtomicLong entityIndexHits = new AtomicLong();
    private static final AtomicLong entityIndexFallbacks = new AtomicLong();
    private static final AtomicLong entityCandidatesExamined = new AtomicLong();
    private static final AtomicLong entityEntitiesAvoided = new AtomicLong();

    // Pillar 2: Advancement Trigger Indices
    private static final AtomicLong advDispatches = new AtomicLong();
    private static final AtomicLong advListenersTotal = new AtomicLong();
    private static final AtomicLong advListenersEvaluated = new AtomicLong();
    private static final AtomicLong advListenersParked = new AtomicLong();
    private static final AtomicLong advGateSkips = new AtomicLong();
    private static final AtomicLong advFastRejects = new AtomicLong();
    private static final AtomicLong advGrants = new AtomicLong();
    private static final AtomicLong advConditionRefCacheHits = new AtomicLong();
    private static final AtomicLong advLocationCacheHits = new AtomicLong();

    // Pillar 3: Selective Entity NBT Filtering
    private static final AtomicLong nbtFilteredReads = new AtomicLong();
    private static final AtomicLong nbtFilteredPredicates = new AtomicLong();
    private static final AtomicLong nbtUnfilteredFallbacks = new AtomicLong();

    private TurboStats() {}

    public static void recordEntityIndexHit(int examined, int totalTracked) {
        entityIndexHits.incrementAndGet();
        entityCandidatesExamined.addAndGet(examined);
        int avoided = totalTracked - examined;
        if (avoided > 0) {
            entityEntitiesAvoided.addAndGet(avoided);
        }
    }

    public static void recordEntityIndexFallback() {
        entityIndexFallbacks.incrementAndGet();
    }

    public static void recordAdvDispatch(int totalListeners, int evaluatedListeners, int grants) {
        advDispatches.incrementAndGet();
        advListenersTotal.addAndGet(totalListeners);
        advListenersEvaluated.addAndGet(evaluatedListeners);
        if (grants > 0) {
            advGrants.addAndGet(grants);
        }
    }

    public static void recordAdvParkedSkips(int count) {
        if (count > 0) advListenersParked.addAndGet(count);
    }

    public static void recordAdvGateSkips(int count) {
        if (count > 0) advGateSkips.addAndGet(count);
    }

    public static void recordAdvFastReject() {
        advFastRejects.incrementAndGet();
    }

    public static void recordAdvConditionRefCacheHit() {
        advConditionRefCacheHits.incrementAndGet();
    }

    public static void recordAdvLocationCacheHit() {
        advLocationCacheHits.incrementAndGet();
    }

    public static void recordNbtFilteredRead() {
        nbtFilteredReads.incrementAndGet();
    }

    public static void recordNbtFilteredPredicate() {
        nbtFilteredPredicates.incrementAndGet();
    }

    public static void recordNbtUnfilteredFallback() {
        nbtUnfilteredFallbacks.incrementAndGet();
    }

    public static long entityIndexHits() { return entityIndexHits.get(); }
    public static long entityIndexFallbacks() { return entityIndexFallbacks.get(); }
    public static long entityCandidatesExamined() { return entityCandidatesExamined.get(); }
    public static long entityEntitiesAvoided() { return entityEntitiesAvoided.get(); }

    public static long advDispatches() { return advDispatches.get(); }
    public static long advListenersTotal() { return advListenersTotal.get(); }
    public static long advListenersEvaluated() { return advListenersEvaluated.get(); }
    public static long advListenersParked() { return advListenersParked.get(); }
    public static long advGateSkips() { return advGateSkips.get(); }
    public static long advFastRejects() { return advFastRejects.get(); }
    public static long advGrants() { return advGrants.get(); }
    public static long advConditionRefCacheHits() { return advConditionRefCacheHits.get(); }
    public static long advLocationCacheHits() { return advLocationCacheHits.get(); }

    public static long nbtFilteredReads() { return nbtFilteredReads.get(); }
    public static long nbtFilteredPredicates() { return nbtFilteredPredicates.get(); }
    public static long nbtUnfilteredFallbacks() { return nbtUnfilteredFallbacks.get(); }

    public static void reset() {
        entityIndexHits.set(0);
        entityIndexFallbacks.set(0);
        entityCandidatesExamined.set(0);
        entityEntitiesAvoided.set(0);
        advDispatches.set(0);
        advListenersTotal.set(0);
        advListenersEvaluated.set(0);
        advListenersParked.set(0);
        advGateSkips.set(0);
        advFastRejects.set(0);
        advGrants.set(0);
        advConditionRefCacheHits.set(0);
        advLocationCacheHits.set(0);
        nbtFilteredReads.set(0);
        nbtFilteredPredicates.set(0);
        nbtUnfilteredFallbacks.set(0);
    }
}
