package com.mcfjit.turbo.common;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;

/**
 * Per-server low-overhead observability counter collector for entity selector indices,
 * advancement trigger indices, and selective entity NBT serialization (ADR-7).
 * <p>
 * Owned by a {@link TurboServerContext} so stats never leak across server/world lifecycles.
 */
public final class TurboStatsCollector {

    private static final int MAX_TRACKED_TRIGGERS = 256;

    // Entity selector metrics
    private final LongAdder entityLookups = new LongAdder();
    private final LongAdder entityIndexHits = new LongAdder();
    private final LongAdder entityEmptyShortCircuits = new LongAdder();
    private final LongAdder entitySpatialFallbacks = new LongAdder();
    private final LongAdder entityCandidatesScanned = new LongAdder();

    // Advancement trigger metrics
    private final LongAdder advTriggerCalls = new LongAdder();
    private final LongAdder advTotalListeners = new LongAdder();
    private final LongAdder advCandidateListeners = new LongAdder();
    private final LongAdder advParkedSkips = new LongAdder();
    private final LongAdder advGateSkips = new LongAdder();
    private final LongAdder advEvalCacheHits = new LongAdder();

    // Selective entity NBT serialization metrics
    private final LongAdder nbtFilteredReads = new LongAdder();
    private final LongAdder nbtFilteredPredicates = new LongAdder();
    private final LongAdder nbtUnfilteredFallbacks = new LongAdder();

    private final ConcurrentHashMap<String, TriggerStat> perTrigger = new ConcurrentHashMap<>();

    public static final class TriggerStat {
        public final LongAdder calls = new LongAdder();
        public final LongAdder totalListeners = new LongAdder();
        public final LongAdder candidateListeners = new LongAdder();
    }

    public void recordEntityLookup() {
        entityLookups.increment();
    }

    public void recordEntityIndexHit(int candidatesScanned) {
        entityIndexHits.increment();
        entityCandidatesScanned.add(candidatesScanned);
    }

    public void recordEntityEmptyShortCircuit() {
        entityEmptyShortCircuits.increment();
    }

    public void recordEntitySpatialFallback() {
        entitySpatialFallbacks.increment();
    }

    public void recordTriggerDispatch(String triggerName, int totalListeners, int candidateListeners) {
        advTriggerCalls.increment();
        advTotalListeners.add(totalListeners);
        advCandidateListeners.add(candidateListeners);
        if (triggerName != null) {
            TriggerStat stat = perTrigger.get(triggerName);
            if (stat == null && perTrigger.size() < MAX_TRACKED_TRIGGERS) {
                stat = perTrigger.computeIfAbsent(triggerName, k -> new TriggerStat());
            }
            if (stat != null) {
                stat.calls.increment();
                stat.totalListeners.add(totalListeners);
                stat.candidateListeners.add(candidateListeners);
            }
        }
    }

    public void recordParkedSkips(int count) {
        if (count > 0) advParkedSkips.add(count);
    }

    public void recordGateSkips(int count) {
        if (count > 0) advGateSkips.add(count);
    }

    public void recordEvalCacheHit() {
        advEvalCacheHits.increment();
    }

    public void recordNbtFilteredRead() {
        nbtFilteredReads.increment();
    }

    public void recordNbtFilteredPredicate() {
        nbtFilteredPredicates.increment();
    }

    public void recordNbtUnfilteredFallback() {
        nbtUnfilteredFallbacks.increment();
    }

    public long entityLookups() { return entityLookups.sum(); }
    public long entityIndexHits() { return entityIndexHits.sum(); }
    public long entityEmptyShortCircuits() { return entityEmptyShortCircuits.sum(); }
    public long entitySpatialFallbacks() { return entitySpatialFallbacks.sum(); }
    public long entityCandidatesScanned() { return entityCandidatesScanned.sum(); }

    public long advTriggerCalls() { return advTriggerCalls.sum(); }
    public long advTotalListeners() { return advTotalListeners.sum(); }
    public long advCandidateListeners() { return advCandidateListeners.sum(); }
    public long advParkedSkips() { return advParkedSkips.sum(); }
    public long advGateSkips() { return advGateSkips.sum(); }
    public long advEvalCacheHits() { return advEvalCacheHits.sum(); }

    public long nbtFilteredReads() { return nbtFilteredReads.sum(); }
    public long nbtFilteredPredicates() { return nbtFilteredPredicates.sum(); }
    public long nbtUnfilteredFallbacks() { return nbtUnfilteredFallbacks.sum(); }

    public Map<String, long[]> perTriggerSnapshot() {
        Map<String, long[]> out = new LinkedHashMap<>();
        perTrigger.entrySet().stream()
                .sorted(Map.Entry.comparingByKey())
                .forEach(e -> out.put(e.getKey(), new long[]{
                        e.getValue().calls.sum(),
                        e.getValue().totalListeners.sum(),
                        e.getValue().candidateListeners.sum()
                }));
        return out;
    }

    public void resetNbt() {
        nbtFilteredReads.reset();
        nbtFilteredPredicates.reset();
        nbtUnfilteredFallbacks.reset();
    }

    public void reset() {
        entityLookups.reset();
        entityIndexHits.reset();
        entityEmptyShortCircuits.reset();
        entitySpatialFallbacks.reset();
        entityCandidatesScanned.reset();
        advTriggerCalls.reset();
        advTotalListeners.reset();
        advCandidateListeners.reset();
        advParkedSkips.reset();
        advGateSkips.reset();
        advEvalCacheHits.reset();
        resetNbt();
        perTrigger.clear();
    }
}
