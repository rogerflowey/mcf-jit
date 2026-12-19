package com.mcfjit.turbo;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;

/**
 * Low-overhead observability counters for entity selector indices, advancement trigger indices,
 * and selective entity NBT serialization.
 */
public final class TurboStats {

    // Entity selector metrics
    private static final LongAdder ENTITY_LOOKUPS = new LongAdder();
    private static final LongAdder ENTITY_INDEX_HITS = new LongAdder();
    private static final LongAdder ENTITY_EMPTY_SHORT_CIRCUITS = new LongAdder();
    private static final LongAdder ENTITY_SPATIAL_FALLBACKS = new LongAdder();
    private static final LongAdder ENTITY_CANDIDATES_SCANNED = new LongAdder();

    // Advancement trigger metrics
    private static final LongAdder ADV_TRIGGER_CALLS = new LongAdder();
    private static final LongAdder ADV_TOTAL_LISTENERS = new LongAdder();
    private static final LongAdder ADV_CANDIDATE_LISTENERS = new LongAdder();
    private static final LongAdder ADV_PARKED_SKIPS = new LongAdder();
    private static final LongAdder ADV_GATE_SKIPS = new LongAdder();
    private static final LongAdder ADV_EVAL_CACHE_HITS = new LongAdder();

    // Selective entity NBT serialization metrics
    private static final LongAdder NBT_FILTERED_READS = new LongAdder();
    private static final LongAdder NBT_FILTERED_PREDICATES = new LongAdder();
    private static final LongAdder NBT_UNFILTERED_FALLBACKS = new LongAdder();

    private static final ConcurrentHashMap<String, TriggerStat> PER_TRIGGER = new ConcurrentHashMap<>();

    public static final class TriggerStat {
        public final LongAdder calls = new LongAdder();
        public final LongAdder totalListeners = new LongAdder();
        public final LongAdder candidateListeners = new LongAdder();
    }

    private TurboStats() {
    }

    public static void recordEntityLookup() {
        ENTITY_LOOKUPS.increment();
    }

    public static void recordEntityIndexHit(int candidatesScanned) {
        ENTITY_INDEX_HITS.increment();
        ENTITY_CANDIDATES_SCANNED.add(candidatesScanned);
    }

    public static void recordEntityEmptyShortCircuit() {
        ENTITY_EMPTY_SHORT_CIRCUITS.increment();
    }

    public static void recordEntitySpatialFallback() {
        ENTITY_SPATIAL_FALLBACKS.increment();
    }

    public static void recordTriggerDispatch(String triggerName, int totalListeners, int candidateListeners) {
        ADV_TRIGGER_CALLS.increment();
        ADV_TOTAL_LISTENERS.add(totalListeners);
        ADV_CANDIDATE_LISTENERS.add(candidateListeners);
        TriggerStat stat = PER_TRIGGER.computeIfAbsent(triggerName, k -> new TriggerStat());
        stat.calls.increment();
        stat.totalListeners.add(totalListeners);
        stat.candidateListeners.add(candidateListeners);
    }

    public static void recordParkedSkips(int count) {
        if (count > 0) ADV_PARKED_SKIPS.add(count);
    }

    public static void recordGateSkips(int count) {
        if (count > 0) ADV_GATE_SKIPS.add(count);
    }

    public static void recordEvalCacheHit() {
        ADV_EVAL_CACHE_HITS.increment();
    }

    public static void recordNbtFilteredRead() {
        NBT_FILTERED_READS.increment();
    }

    public static void recordNbtFilteredPredicate() {
        NBT_FILTERED_PREDICATES.increment();
    }

    public static void recordNbtUnfilteredFallback() {
        NBT_UNFILTERED_FALLBACKS.increment();
    }

    public static long entityLookups() { return ENTITY_LOOKUPS.sum(); }
    public static long entityIndexHits() { return ENTITY_INDEX_HITS.sum(); }
    public static long entityEmptyShortCircuits() { return ENTITY_EMPTY_SHORT_CIRCUITS.sum(); }
    public static long entitySpatialFallbacks() { return ENTITY_SPATIAL_FALLBACKS.sum(); }
    public static long entityCandidatesScanned() { return ENTITY_CANDIDATES_SCANNED.sum(); }

    public static long advTriggerCalls() { return ADV_TRIGGER_CALLS.sum(); }
    public static long advTotalListeners() { return ADV_TOTAL_LISTENERS.sum(); }
    public static long advCandidateListeners() { return ADV_CANDIDATE_LISTENERS.sum(); }
    public static long advParkedSkips() { return ADV_PARKED_SKIPS.sum(); }
    public static long advGateSkips() { return ADV_GATE_SKIPS.sum(); }
    public static long advEvalCacheHits() { return ADV_EVAL_CACHE_HITS.sum(); }

    public static long nbtFilteredReads() { return NBT_FILTERED_READS.sum(); }
    public static long nbtFilteredPredicates() { return NBT_FILTERED_PREDICATES.sum(); }
    public static long nbtUnfilteredFallbacks() { return NBT_UNFILTERED_FALLBACKS.sum(); }

    public static Map<String, long[]> perTriggerSnapshot() {
        Map<String, long[]> out = new LinkedHashMap<>();
        PER_TRIGGER.entrySet().stream()
                .sorted(Map.Entry.comparingByKey())
                .forEach(e -> out.put(e.getKey(), new long[]{
                        e.getValue().calls.sum(),
                        e.getValue().totalListeners.sum(),
                        e.getValue().candidateListeners.sum()
                }));
        return out;
    }

    public static void resetNbt() {
        NBT_FILTERED_READS.reset();
        NBT_FILTERED_PREDICATES.reset();
        NBT_UNFILTERED_FALLBACKS.reset();
    }

    public static void reset() {
        ENTITY_LOOKUPS.reset();
        ENTITY_INDEX_HITS.reset();
        ENTITY_EMPTY_SHORT_CIRCUITS.reset();
        ENTITY_SPATIAL_FALLBACKS.reset();
        ENTITY_CANDIDATES_SCANNED.reset();
        ADV_TRIGGER_CALLS.reset();
        ADV_TOTAL_LISTENERS.reset();
        ADV_CANDIDATE_LISTENERS.reset();
        ADV_PARKED_SKIPS.reset();
        ADV_GATE_SKIPS.reset();
        ADV_EVAL_CACHE_HITS.reset();
        resetNbt();
        PER_TRIGGER.clear();
    }
}
