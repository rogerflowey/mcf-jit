package com.mcfjit.turbo.common;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Per-server zero-CAS observability counter collector for entity selector indices,
 * advancement trigger indices, and selective entity NBT serialization (ADR-7, TURBO-H3).
 * <p>
 * Owned by a {@link TurboServerContext} so stats never leak across server/world lifecycles.
 * Counters use plain {@code long} fields (single-writer on the server tick thread — zero
 * {@code LOCK CMPXCHG} atomic barriers on hot paths) and per-trigger dispatch telemetry uses
 * a compact ordinal-indexed flat {@code long[]} array (zero {@code ConcurrentHashMap.get}
 * lookups per tick).
 */
public final class TurboStatsCollector {

    private static final int MAX_TRACKED_TRIGGERS = 256;
    private static final int MAX_GLOBAL_SLOTS = 512;
    private static final int STRIDE = 3; // [calls, totalListeners, candidateListeners]
    private static final VarHandle STRING_ARRAY_VH = MethodHandles.arrayElementVarHandle(String[].class);

    private static final ConcurrentHashMap<String, Integer> NAME_TO_SLOT = new ConcurrentHashMap<>(32);
    private static final String[] SLOT_NAMES = new String[MAX_GLOBAL_SLOTS];
    private static final AtomicInteger NEXT_SLOT = new AtomicInteger(0);

    // Entity selector metrics (plain long: single-writer on server tick thread, zero CAS)
    private long entityLookups;
    private long entityIndexHits;
    private long entityEmptyShortCircuits;
    private long entitySpatialFallbacks;
    private long entityCandidatesScanned;

    // Advancement trigger metrics
    private long advTriggerCalls;
    private long advTotalListeners;
    private long advCandidateListeners;
    private long advParkedSkips;
    private long advGateSkips;
    private long advEvalCacheHits;

    // Selective entity NBT serialization metrics
    private long nbtFilteredReads;
    private long nbtFilteredPredicates;
    private long nbtUnfilteredFallbacks;

    // Ordinal-indexed flat [calls, totalListeners, candidateListeners] table for zero-map hot-path recording
    private volatile long[] slotStats = new long[32 * STRIDE];
    private volatile int maxWrittenSlot = -1;

    // Overflow fallback only if >MAX_GLOBAL_SLOTS distinct trigger names are created in one JVM
    private volatile ConcurrentHashMap<String, TriggerStat> overflowPerTrigger;

    public static final class TriggerStat {
        public volatile long calls;
        public volatile long totalListeners;
        public volatile long candidateListeners;
    }

    /**
     * Registers (or retrieves) a dense ordinal slot for {@code triggerName} so trigger indices
     * can record per-trigger dispatch counts in {@code O(1)} via a flat array without hashing
     * or map lookups on the tick thread.
     *
     * @return dense slot ordinal in {@code [0, 512)}, or {@code -1} if the global slot table is full
     */
    public static int registerTriggerSlot(String triggerName) {
        if (triggerName == null) {
            return -1;
        }
        Integer existing = NAME_TO_SLOT.get(triggerName);
        if (existing != null) {
            return existing;
        }
        synchronized (SLOT_NAMES) {
            existing = NAME_TO_SLOT.get(triggerName);
            if (existing != null) {
                return existing;
            }
            int slot = NEXT_SLOT.get();
            if (slot >= MAX_GLOBAL_SLOTS) {
                return -1;
            }
            STRING_ARRAY_VH.setRelease(SLOT_NAMES, slot, triggerName);
            NEXT_SLOT.set(slot + 1);
            NAME_TO_SLOT.put(triggerName, slot);
            return slot;
        }
    }

    public void recordEntityLookup() {
        entityLookups++;
    }

    public void recordEntityIndexHit(int candidatesScanned) {
        entityIndexHits++;
        entityCandidatesScanned += candidatesScanned;
    }

    public void recordEntityEmptyShortCircuit() {
        entityEmptyShortCircuits++;
    }

    public void recordEntitySpatialFallback() {
        entitySpatialFallbacks++;
    }

    /**
     * Zero-lookup ordinal fast path for per-trigger dispatch telemetry.
     */
    public void recordTriggerDispatch(int triggerSlot, int totalListeners, int candidateListeners) {
        advTriggerCalls++;
        advTotalListeners += totalListeners;
        advCandidateListeners += candidateListeners;
        if (triggerSlot >= 0 && triggerSlot < MAX_GLOBAL_SLOTS) {
            recordSlot(triggerSlot, totalListeners, candidateListeners);
        }
    }

    /**
     * Zero-lookup ordinal fast path with automatic fallback to {@code triggerName} if
     * {@code triggerSlot} is outside {@code [0, 512)}.
     */
    public void recordTriggerDispatch(int triggerSlot, String triggerName, int totalListeners, int candidateListeners) {
        advTriggerCalls++;
        advTotalListeners += totalListeners;
        advCandidateListeners += candidateListeners;
        if (triggerSlot >= 0 && triggerSlot < MAX_GLOBAL_SLOTS) {
            recordSlot(triggerSlot, totalListeners, candidateListeners);
        } else if (triggerName != null) {
            recordOverflow(triggerName, totalListeners, candidateListeners);
        }
    }

    public void recordTriggerDispatch(String triggerName, int totalListeners, int candidateListeners) {
        advTriggerCalls++;
        advTotalListeners += totalListeners;
        advCandidateListeners += candidateListeners;
        if (triggerName != null) {
            int slot = registerTriggerSlot(triggerName);
            if (slot >= 0 && slot < MAX_GLOBAL_SLOTS) {
                recordSlot(slot, totalListeners, candidateListeners);
            } else {
                recordOverflow(triggerName, totalListeners, candidateListeners);
            }
        }
    }

    private void recordSlot(int slot, int totalListeners, int candidateListeners) {
        if (slot < 0 || slot >= MAX_GLOBAL_SLOTS) {
            return;
        }
        int base = slot * STRIDE;
        long[] arr = this.slotStats;
        if (base + 2 >= arr.length) {
            arr = growSlotStats(base + STRIDE);
        }
        arr[base]++;
        arr[base + 1] += totalListeners;
        arr[base + 2] += candidateListeners;
        if (slot > this.maxWrittenSlot) {
            this.maxWrittenSlot = slot;
        }
    }

    private long[] growSlotStats(int minLength) {
        int capLimit = MAX_GLOBAL_SLOTS * STRIDE;
        int newLen = this.slotStats.length;
        while (newLen < minLength && newLen < capLimit) {
            newLen <<= 1;
        }
        newLen = Math.min(Math.max(newLen, minLength), capLimit);
        long[] grown = Arrays.copyOf(this.slotStats, newLen);
        this.slotStats = grown;
        return grown;
    }

    private void recordOverflow(String triggerName, int totalListeners, int candidateListeners) {
        ConcurrentHashMap<String, TriggerStat> map = this.overflowPerTrigger;
        if (map == null) {
            synchronized (this) {
                map = this.overflowPerTrigger;
                if (map == null) {
                    map = new ConcurrentHashMap<>();
                    this.overflowPerTrigger = map;
                }
            }
        }
        TriggerStat stat = map.get(triggerName);
        if (stat == null && map.size() < MAX_TRACKED_TRIGGERS) {
            stat = map.computeIfAbsent(triggerName, k -> new TriggerStat());
        }
        if (stat != null) {
            stat.calls++;
            stat.totalListeners += totalListeners;
            stat.candidateListeners += candidateListeners;
        }
    }

    public void recordParkedSkips(int count) {
        if (count > 0) advParkedSkips += count;
    }

    public void recordGateSkips(int count) {
        if (count > 0) advGateSkips += count;
    }

    public void recordEvalCacheHit() {
        advEvalCacheHits++;
    }

    public void recordNbtFilteredRead() {
        nbtFilteredReads++;
    }

    public void recordNbtFilteredPredicate() {
        nbtFilteredPredicates++;
    }

    public void recordNbtUnfilteredFallback() {
        nbtUnfilteredFallbacks++;
    }

    public long entityLookups() { return entityLookups; }
    public long entityIndexHits() { return entityIndexHits; }
    public long entityEmptyShortCircuits() { return entityEmptyShortCircuits; }
    public long entitySpatialFallbacks() { return entitySpatialFallbacks; }
    public long entityCandidatesScanned() { return entityCandidatesScanned; }

    public long advTriggerCalls() { return advTriggerCalls; }
    public long advTotalListeners() { return advTotalListeners; }
    public long advCandidateListeners() { return advCandidateListeners; }
    public long advParkedSkips() { return advParkedSkips; }
    public long advGateSkips() { return advGateSkips; }
    public long advEvalCacheHits() { return advEvalCacheHits; }

    public long nbtFilteredReads() { return nbtFilteredReads; }
    public long nbtFilteredPredicates() { return nbtFilteredPredicates; }
    public long nbtUnfilteredFallbacks() { return nbtUnfilteredFallbacks; }

    public Map<String, long[]> perTriggerSnapshot() {
        TreeMap<String, long[]> sorted = new TreeMap<>();
        int maxSlot = this.maxWrittenSlot;
        long[] arr = this.slotStats;
        int limit = Math.min(Math.min(maxSlot, (arr.length / STRIDE) - 1), SLOT_NAMES.length - 1);
        for (int slot = 0; slot <= limit; slot++) {
            int base = slot * STRIDE;
            long calls = arr[base];
            if (calls > 0) {
                String name = (String) STRING_ARRAY_VH.getAcquire(SLOT_NAMES, slot);
                if (name != null) {
                    sorted.put(name, new long[]{calls, arr[base + 1], arr[base + 2]});
                }
            }
        }
        ConcurrentHashMap<String, TriggerStat> overflow = this.overflowPerTrigger;
        if (overflow != null && !overflow.isEmpty()) {
            for (Map.Entry<String, TriggerStat> e : overflow.entrySet()) {
                TriggerStat s = e.getValue();
                if (s != null && s.calls > 0) {
                    sorted.put(e.getKey(), new long[]{s.calls, s.totalListeners, s.candidateListeners});
                }
            }
        }
        return new LinkedHashMap<>(sorted);
    }

    public void resetNbt() {
        nbtFilteredReads = 0L;
        nbtFilteredPredicates = 0L;
        nbtUnfilteredFallbacks = 0L;
    }

    public void reset() {
        entityLookups = 0L;
        entityIndexHits = 0L;
        entityEmptyShortCircuits = 0L;
        entitySpatialFallbacks = 0L;
        entityCandidatesScanned = 0L;
        advTriggerCalls = 0L;
        advTotalListeners = 0L;
        advCandidateListeners = 0L;
        advParkedSkips = 0L;
        advGateSkips = 0L;
        advEvalCacheHits = 0L;
        resetNbt();
        int limit = this.maxWrittenSlot;
        if (limit >= 0) {
            long[] arr = this.slotStats;
            int end = Math.min((limit + 1) * STRIDE, arr.length);
            Arrays.fill(arr, 0, end, 0L);
            this.maxWrittenSlot = -1;
        }
        ConcurrentHashMap<String, TriggerStat> overflow = this.overflowPerTrigger;
        if (overflow != null) {
            overflow.clear();
        }
    }
}
