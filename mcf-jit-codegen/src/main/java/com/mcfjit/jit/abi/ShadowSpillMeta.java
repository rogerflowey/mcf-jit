package com.mcfjit.jit.abi;

import com.mcfjit.ir.lower.PromotedSlot;

import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Immutable compile-time {@code ConstPool} descriptor for a Stage 3B Shadow Spill Frame barrier
 * window ({@code [SlotFlush*(F)] -> [CtxMaterialize?] -> barrierInst -> [SlotLoad*(R)]}).
 * <p>
 * Allocated ONCE at compile time and shared via {@code ConstantDynamic}, achieving zero runtime
 * allocation per barrier invocation. Adapters (e.g. {@code ScoreRuntimeOps}) may optionally link
 * this object at class-load time into a server-scoped wrapper caching live objective criteria
 * against {@code mcfjit$objectiveGeneration}.
 */
public final class ShadowSpillMeta {

    /**
     * Formal return-code protocol for {@link RuntimeBridgeContract#BEGIN_SHADOW_SPILL}:
     * <ul>
     *   <li>{@code >= 0}: frame pushed; base offset in {@code state.spillVals[]} to populate dirty slots</li>
     *   <li>{@link #STATUS_PUSHED_NO_DIRTY} ({@code -1}): frame pushed with 0 dirty slots (reload guard active)</li>
     *   <li>{@link #STATUS_FALLBACK_NO_FLUSH} ({@code -2}): fallback path with no dirty flush needed/possible (e.g. {@code level == null})</li>
     *   <li>{@link #STATUS_NOOP} ({@code -3}): fast no-op (0 dirty &amp; 0 reloads)</li>
     *   <li>{@link #STATUS_EAGER_FLUSH} ({@code -4}): depth overflow or non-mixin scoreboard with dirty slots; caller populates {@code spillVals[0..k)} and invokes {@code spill$eager}</li>
     * </ul>
     */
    public static final int STATUS_PUSHED_NO_DIRTY = -1;
    public static final int STATUS_FALLBACK_NO_FLUSH = -2;
    public static final int STATUS_NOOP = -3;
    public static final int STATUS_EAGER_FLUSH = -4;

    private final PromotedSlot[] flushSlots;
    private final int[] flushSlotIndices;
    private final String[] allObjectives;
    private final long flushMask;
    private final long reloadMask;
    private final boolean staticHasNonDummy;
    private final int cachedHashCode;

    /** Adapter-private per-server objective criteria cache (populated only after ConstPool linking). */
    public Object cachedBoard;
    public long cachedObjGen = Long.MIN_VALUE;
    public boolean cachedHasNonDummy;
    /** Adapter-private direct-linked flush slot handles parallel to {@link #flushSlots()}. */
    public Object[] linkedFlushSlots;

    private ShadowSpillMeta(
            PromotedSlot[] flushSlots,
            int[] flushSlotIndices,
            String[] allObjectives,
            long flushMask,
            long reloadMask,
            boolean staticHasNonDummy,
            Object[] defaultLinkedFlushSlots
    ) {
        this.flushSlots = flushSlots;
        this.flushSlotIndices = flushSlotIndices;
        this.allObjectives = allObjectives;
        this.flushMask = flushMask;
        this.reloadMask = reloadMask;
        this.staticHasNonDummy = staticHasNonDummy;
        this.linkedFlushSlots = defaultLinkedFlushSlots;
        int h = Long.hashCode(flushMask);
        h = 31 * h + Long.hashCode(reloadMask);
        h = 31 * h + Boolean.hashCode(staticHasNonDummy);
        h = 31 * h + Arrays.hashCode(flushSlots);
        h = 31 * h + Arrays.hashCode(allObjectives);
        this.cachedHashCode = h;
    }

    /**
     * Builds an immutable {@link ShadowSpillMeta} for a barrier window over {@code promotedSlots}.
     *
     * @param promotedSlots function's promoted slot list (indexed by {@code promotedIdx})
     * @param flushMask     64-bit mask {@code F} of slots in {@code SlotFlush*} before barrier
     * @param reloadMask    64-bit mask {@code R} of slots in {@code SlotLoad*} after barrier
     */
    public static ShadowSpillMeta create(
            List<PromotedSlot> promotedSlots,
            long flushMask,
            long reloadMask
    ) {
        int flushCount = Long.bitCount(flushMask);
        PromotedSlot[] flushSlots = new PromotedSlot[flushCount];
        int[] flushIndices = new int[flushCount];
        Set<String> objSet = new LinkedHashSet<>();
        boolean nonDummy = false;

        int pos = 0;
        long fm = flushMask;
        while (fm != 0L) {
            int idx = Long.numberOfTrailingZeros(fm);
            fm &= (fm - 1L);
            PromotedSlot ps = promotedSlots.get(idx);
            flushSlots[pos] = ps;
            flushIndices[pos] = idx;
            pos++;
            objSet.add(ps.objective());
            if (!ps.slot().isDummy()) {
                nonDummy = true;
            }
        }

        long rm = reloadMask & ~flushMask;
        while (rm != 0L) {
            int idx = Long.numberOfTrailingZeros(rm);
            rm &= (rm - 1L);
            PromotedSlot ps = promotedSlots.get(idx);
            objSet.add(ps.objective());
            if (!ps.slot().isDummy()) {
                nonDummy = true;
            }
        }

        Object[] defaultLinked = new Object[flushCount];
        for (int i = 0; i < flushCount; i++) {
            defaultLinked[i] = new NamedScoreRef(flushSlots[i].holderName(), flushSlots[i].objective());
        }

        return new ShadowSpillMeta(
                flushSlots,
                flushIndices,
                objSet.toArray(new String[0]),
                flushMask,
                reloadMask,
                nonDummy,
                defaultLinked
        );
    }

    /** Promoted slots belonging to {@code flushMask}, in ascending {@code promotedIdx} order. */
    public PromotedSlot[] flushSlots() {
        return flushSlots;
    }

    /** Exact {@code promotedIdx} for each entry in {@link #flushSlots()}. */
    public int[] flushSlotIndices() {
        return flushSlotIndices;
    }

    /** Number of slots in {@link #flushSlots()} (i.e. {@code Long.bitCount(flushMask)}). */
    public int flushSlotCount() {
        return flushSlots.length;
    }

    /** Deduplicated objective names referenced by ANY slot in {@code flushMask | reloadMask}. */
    public String[] allObjectives() {
        return allObjectives;
    }

    public long flushMask() {
        return flushMask;
    }

    public long reloadMask() {
        return reloadMask;
    }

    public boolean hasReloads() {
        return reloadMask != 0L;
    }

    /** {@code true} if any slot in {@code flushMask | reloadMask} was statically known non-DUMMY. */
    public boolean staticHasNonDummy() {
        return staticHasNonDummy;
    }

    /**
     * Returns a lightweight per-server copy sharing all immutable slot/objective arrays while
     * isolating {@link #cachedBoard}/{@link #cachedObjGen}/{@link #cachedHasNonDummy} to one server.
     */
    public ShadowSpillMeta copyForLinking() {
        return new ShadowSpillMeta(
                flushSlots, flushSlotIndices, allObjectives, flushMask, reloadMask, staticHasNonDummy,
                linkedFlushSlots);
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof ShadowSpillMeta that)) return false;
        return flushMask == that.flushMask
                && reloadMask == that.reloadMask
                && staticHasNonDummy == that.staticHasNonDummy
                && Arrays.equals(flushSlotIndices, that.flushSlotIndices)
                && Arrays.equals(flushSlots, that.flushSlots)
                && Arrays.equals(allObjectives, that.allObjectives);
    }

    @Override
    public int hashCode() {
        return cachedHashCode;
    }
}
