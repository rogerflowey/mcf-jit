package com.mcfjit.fabric12111;

//? if >=26.3 {
import net.minecraft.advancements.predicates.MinMaxBounds;
//? } else {
//import net.minecraft.advancements.criterion.MinMaxBounds;
//? }
import com.mcfjit.fabric12111.mixin.AccessorScoreHolderSelectorResult;
import com.mcfjit.ir.lower.PromotedSlot;
import com.mcfjit.ir.model.CompareOp;
import com.mcfjit.ir.model.DoubleRange;
import com.mcfjit.ir.model.Expr;
import com.mcfjit.ir.model.ResourceId;
import com.mcfjit.ir.model.ScoreArithKind;
import com.mcfjit.ir.model.ScoreRange;
import com.mcfjit.ir.model.ScoreSlot;
import com.mcfjit.ir.model.SelectorPlan;
import com.mcfjit.ir.model.StateLoc;
import com.mcfjit.jit.abi.JitExecState;
import com.mcfjit.jit.abi.NamedScoreRef;
import com.mcfjit.jit.abi.ObjectiveRef;
import com.mcfjit.jit.abi.ShadowSpillMeta;
import com.mcfjit.runtime.ScoreSlotTable;
import com.mojang.brigadier.StringReader;
import net.minecraft.commands.CommandResultCallback;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.arguments.ScoreHolderArgument;
import net.minecraft.commands.arguments.selector.EntitySelector;
import net.minecraft.commands.arguments.selector.EntitySelectorParser;
import net.minecraft.network.chat.Component;
import net.minecraft.server.ServerScoreboard;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.scores.Objective;
import net.minecraft.world.scores.ReadOnlyScoreInfo;
import net.minecraft.world.scores.Score;
import net.minecraft.world.scores.ScoreAccess;
import net.minecraft.world.scores.ScoreHolder;
import net.minecraft.world.scores.Scoreboard;
import net.minecraft.world.scores.criteria.ObjectiveCriteria;
import org.jetbrains.annotations.Nullable;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Domain-partitioned {@link com.mcfjit.jit.abi.BridgeDomain#SCORE} runtime bridge for MC 26.x
 * (ADR-4, ADR-7, Battle C1).
 * <p>
 * Combines:
 * <ul>
 *   <li>Entity-first O(1) direct {@link TrackablePlayerScores} lookup &amp; negative-epoch caching on
 *       {@link Entity} with zero {@code HashMap.get} and zero {@code new ScoreAccess()} on existing scores.</li>
 *   <li>Zero-wipe fake-player {@link ScoreSlotTable} validated strictly against {@code objectiveGeneration}
 *       with object-level {@link TrackableScore#mcfjit$isRemoved()} single-slot invalidation.</li>
 * </ul>
 */
public final class ScoreRuntimeOps {

    private static final ScoreArithKind[] SCORE_ARITH_VALUES = ScoreArithKind.values();
    private static final CompareOp[] COMPARE_OP_VALUES = CompareOp.values();

    /** Stride of 2^32 ensures distinct Scoreboard instances never collide on {@code newHolderEpoch}. */
    private static final AtomicLong NEXT_BOARD_EPOCH_BASE = new AtomicLong(1L);

    private static final long SCORE_LOOKUP_INVALID = -1L;
    private static final long SCORE_LOOKUP_ABSENT = 0L;

    private static final JitExecState.SpillDrainHook SCORE_DRAIN_HOOK = ScoreRuntimeOps::drainPendingSpillsForState;

    private ScoreRuntimeOps() {}

    /** Immutable per-slot binding snapshot for lock-free/JMM-safe direct {@link Score} access. */
    private record ScoreBinding(
            ServerScoreboard board,
            long objGen,
            long absentEpoch,
            @Nullable Objective obj,
            boolean objTracked,
            boolean objReadOnly,
            @Nullable ScoreHolder holder,
            @Nullable Score score,
            boolean objAbsent,
            boolean scoreAbsent
    ) {}

    /**
     * Direct-linked static named score slot stored inside hidden-class {@code classData}:
     * bypasses the 16K-slot {@link ScoreSlotTable} Murmur3 hash and string equality entirely on hit,
     * validated strictly against scoreboard identity, {@code objectiveGeneration},
     * {@link TrackableScore#mcfjit$isRemoved()}, and {@code nonUuidScoreInsertEpoch}.
     */
    static final class LinkedNamedScoreSlot {
        final String holderName;
        final String objectiveName;
        final boolean trackAbsentEpoch;
        volatile ScoreBinding binding;

        LinkedNamedScoreSlot(String holderName, String objectiveName) {
            this.holderName = holderName;
            this.objectiveName = objectiveName;
            this.trackAbsentEpoch = holderName.length() != 36;
        }
    }

    /** Immutable per-slot binding snapshot for lock-free/JMM-safe direct {@link Objective} access. */
    private record ObjectiveBinding(
            ServerScoreboard board,
            long objGen,
            @Nullable Objective obj,
            boolean tracked,
            boolean readOnly
    ) {}

    /**
     * Direct-linked static {@link ObjectiveRef} slot stored inside hidden-class {@code classData}:
     * caches {@code (ServerScoreboard, objGen, Objective, tracked, readOnly)} in a single volatile
     * snapshot, completely eliminating {@link ScoreSlotTable#findObjectiveSlotOrAbsent} hashing and
     * string equality on every static-objective entity/selector score operation.
     */
    static final class LinkedObjectiveSlot {
        final String objectiveName;
        volatile ObjectiveBinding binding;

        LinkedObjectiveSlot(String objectiveName) {
            this.objectiveName = objectiveName;
        }
    }

    /**
     * Links {@link NamedScoreRef}, {@link ObjectiveRef}, {@link ShadowSpillMeta}, and static
     * non-selector {@link ScoreSlot} / {@link Expr.Load} ({@link StateLoc.Score}) ConstPool entries
     * into direct-linked slot handles.
     */
    public static Object linkConstPoolEntry(Object entry) {
        if (entry instanceof NamedScoreRef ref) {
            return new LinkedNamedScoreSlot(ref.holder(), ref.objective());
        }
        if (entry instanceof ObjectiveRef ref) {
            return new LinkedObjectiveSlot(ref.objective());
        }
        if (entry instanceof ShadowSpillMeta meta) {
            ShadowSpillMeta copy = meta.copyForLinking();
            PromotedSlot[] flush = copy.flushSlots();
            Object[] linked = new Object[flush.length];
            for (int i = 0; i < flush.length; i++) {
                linked[i] = new LinkedNamedScoreSlot(flush[i].holderName(), flush[i].objective());
            }
            copy.linkedFlushSlots = linked;
            return copy;
        }
        if (entry instanceof ScoreSlot slot
                && slot.objectiveParamName() == null
                && !(slot.holder() instanceof com.mcfjit.ir.model.ScoreHolder.Selected)) {
            return new SelectorRuntimeOps.LinkedScoreSlot(slot, null);
        }
        if (entry instanceof Expr.Load ld
                && ld.loc() instanceof StateLoc.Score sr
                && sr.slot().objectiveParamName() == null
                && !(sr.slot().holder() instanceof com.mcfjit.ir.model.ScoreHolder.Selected)) {
            return new SelectorRuntimeOps.LinkedScoreLoadExpr(
                    ld, new SelectorRuntimeOps.LinkedScoreSlot(sr.slot(), null));
        }
        return entry;
    }

    // ---- Stage 3B: Shadow Spill Frame + callbackSeq Optimistic Reload Guard ----

    private static boolean hasNonDummyObjective(ServerScoreboard sb, ShadowSpillMeta meta) {
        if (meta.staticHasNonDummy()) {
            return true;
        }
        if (sb instanceof CachedServerScoreboard csb) {
            long gen = csb.mcfjit$getObjectiveGeneration();
            if (meta.cachedBoard == sb && meta.cachedObjGen == gen) {
                return meta.cachedHasNonDummy;
            }
            boolean nonDummy = computeHasNonDummy(sb, meta);
            meta.cachedBoard = sb;
            meta.cachedObjGen = gen;
            meta.cachedHasNonDummy = nonDummy;
            return nonDummy;
        }
        return computeHasNonDummy(sb, meta);
    }

    private static boolean computeHasNonDummy(Scoreboard sb, ShadowSpillMeta meta) {
        String[] objs = meta.allObjectives();
        for (int i = 0; i < objs.length; i++) {
            Objective obj = sb.getObjective(objs[i]);
            if (obj == null || obj.getCriteria() != ObjectiveCriteria.DUMMY) {
                return true;
            }
        }
        return false;
    }

    public static int beginShadowSpill(
            JitExecState state,
            ServerLevel level,
            Object spillMetaObj,
            long dirtyMaskF,
            long presentMask
    ) {
        if (state == null || level == null || !(spillMetaObj instanceof ShadowSpillMeta meta)) {
            return ShadowSpillMeta.STATUS_FALLBACK_NO_FLUSH;
        }
        if (dirtyMaskF == 0L && !meta.hasReloads()) {
            return ShadowSpillMeta.STATUS_NOOP;
        }
        ServerScoreboard sb = level.getScoreboard();
        if (!(sb instanceof ShadowSpillScoreboardAccess acc)) {
            if (dirtyMaskF != 0L) {
                state.ensureSpillValsCapacity(meta.flushSlotCount());
                return ShadowSpillMeta.STATUS_EAGER_FLUSH;
            }
            return ShadowSpillMeta.STATUS_FALLBACK_NO_FLUSH;
        }
        JitExecState prev = acc.mcfjit$getActiveSpillState();
        if (prev != null && prev != state) {
            drainPendingSpills(sb);
            prev = null;
        }
        int d = state.spillDepth;
        if (d >= JitExecState.MAX_SHADOW_SPILL_DEPTH) {
            drainPendingSpills(sb);
            if (dirtyMaskF != 0L) {
                state.ensureSpillValsCapacity(meta.flushSlotCount());
                return ShadowSpillMeta.STATUS_EAGER_FLUSH;
            }
            return ShadowSpillMeta.STATUS_FALLBACK_NO_FLUSH;
        }
        int k = (dirtyMaskF != 0L) ? meta.flushSlotCount() : 0;
        int base = (d == 0) ? 0 : (state.spillBases[d - 1] + state.spillCounts[d - 1]);
        if (k > 0) {
            state.ensureSpillValsCapacity(base + k);
        }
        boolean nonDummy = hasNonDummyObjective(sb, meta);
        state.spillSlotsMeta[d] = meta;
        state.spillDirtyMasks[d] = dirtyMaskF;
        state.spillPresentMasks[d] = presentMask;
        state.spillBases[d] = base;
        state.spillCounts[d] = k;
        state.spillLevels[d] = level;
        state.spillLevel = level;
        state.spillPrevSentinels[d] = prev;
        state.spillHasNonDummy[d] = nonDummy;
        if (nonDummy) {
            state.nonDummyActiveCount++;
        }
        state.spillDepth = d + 1;
        state.spillDrainHook = SCORE_DRAIN_HOOK;
        acc.mcfjit$setActiveSpillState(state);
        return (dirtyMaskF != 0L) ? base : -1;
    }

    public static boolean endShadowSpill(
            JitExecState state,
            ServerLevel level,
            int seqBefore,
            int base
    ) {
        if (base == -3) {
            return false;
        }
        if (base == -2 || base == -4 || state == null) {
            return true;
        }
        if (state.callbackSeq == seqBefore) {
            int d = state.spillDepth - 1;
            if (d >= 0) {
                Object prev = state.spillPrevSentinels[d];
                if (state.spillHasNonDummy[d]) {
                    state.nonDummyActiveCount--;
                }
                state.spillSlotsMeta[d] = null;
                state.spillDirtyMasks[d] = 0L;
                state.spillPresentMasks[d] = 0L;
                state.spillBases[d] = 0;
                state.spillCounts[d] = 0;
                state.spillPrevSentinels[d] = null;
                state.spillLevels[d] = null;
                state.spillHasNonDummy[d] = false;
                state.spillDepth = d;
                state.spillLevel = (d > 0) ? state.spillLevels[d - 1] : null;
                if (level != null && level.getScoreboard() instanceof ShadowSpillScoreboardAccess acc) {
                    acc.mcfjit$setActiveSpillState(prev instanceof JitExecState ps ? ps : null);
                }
            }
            return false;
        }
        if (state.spillDepth > 0) {
            drainPendingSpillsForState(state);
        }
        return true;
    }

    /** Fast-path criterion-filtered drain helper matching {@code MixinScoreboard} single-objective hooks. */
    public static void onScoreboardObjectiveAccess(@Nullable Scoreboard sb, @Nullable Objective objective) {
        if (sb instanceof ShadowSpillScoreboardAccess acc) {
            JitExecState active = acc.mcfjit$getActiveSpillState();
            if (active != null && (active.nonDummyActiveCount > 0
                    || objective == null
                    || objective.getCriteria() == ObjectiveCriteria.DUMMY)) {
                drainPendingSpills(sb);
            }
        }
    }

    /** Fast-path criterion-filtered drain helper matching {@code MixinScoreboard.forAllObjectives}. */
    public static void onScoreboardCriteriaAccess(@Nullable Scoreboard sb, @Nullable ObjectiveCriteria criteria) {
        if (sb instanceof ShadowSpillScoreboardAccess acc) {
            JitExecState active = acc.mcfjit$getActiveSpillState();
            if (active != null && (active.nonDummyActiveCount > 0
                    || criteria == null
                    || criteria == ObjectiveCriteria.DUMMY)) {
                drainPendingSpills(sb);
            }
        }
    }

    /** Unconditional fast-check drain when any shadow spill frame is active on {@code sb}. */
    public static void drainIfActive(@Nullable Scoreboard sb) {
        if (sb instanceof ShadowSpillScoreboardAccess acc && acc.mcfjit$getActiveSpillState() != null) {
            drainPendingSpills(sb);
        }
    }

    /**
     * Reentrancy-safe drain of all active Shadow Spill Frames attached to {@code sb} in exact
     * outer-to-inner WAW order, clearing {@code activeSpillState} and bumping {@code callbackSeq}
     * BEFORE invoking any {@link Scoreboard} mutation.
     */
    public static void drainPendingSpills(@Nullable Scoreboard sb) {
        if (!(sb instanceof ShadowSpillScoreboardAccess acc)) {
            return;
        }
        JitExecState st = acc.mcfjit$getActiveSpillState();
        if (st == null) {
            return;
        }
        drainStateFrames(acc, st);
    }

    /** Exception-unwind drain for a specific {@link JitExecState} (called from {@code releaseState} / {@code scrub}). */
    public static void drainPendingSpillsForState(@Nullable JitExecState st) {
        if (st == null || st.spillDepth <= 0) {
            return;
        }
        Object lvlObj = st.spillLevel;
        if (lvlObj == null) {
            for (int d = st.spillDepth - 1; d >= 0; d--) {
                if (st.spillLevels[d] != null) {
                    lvlObj = st.spillLevels[d];
                    break;
                }
            }
        }
        ServerScoreboard sb = (lvlObj instanceof ServerLevel sl) ? sl.getScoreboard() : null;
        ShadowSpillScoreboardAccess acc = (sb instanceof ShadowSpillScoreboardAccess a) ? a : null;
        drainStateFrames(acc, st);
    }

    private static void drainStateFrames(@Nullable ShadowSpillScoreboardAccess acc, JitExecState st) {
        int savedDepth = st.spillDepth;
        // CRITICAL: Detach sentinel, zero depth/nonDummyActiveCount, and bump callbackSeq FIRST!
        if (acc != null && acc.mcfjit$getActiveSpillState() == st) {
            acc.mcfjit$setActiveSpillState(null);
        }
        st.spillDepth = 0;
        st.nonDummyActiveCount = 0;
        st.callbackSeq++;

        if (savedDepth <= 0) {
            st.spillLevel = null;
            return;
        }

        // Stack-local zero-alloc fast path for the overwhelmingly common single-frame shadow spill case
        if (savedDepth == 1) {
            Object metaObj0 = st.spillSlotsMeta[0];
            long dirty0 = st.spillDirtyMasks[0];
            long present0 = st.spillPresentMasks[0];
            int base0 = st.spillBases[0];
            int count0 = st.spillCounts[0];
            Object levelObj0 = st.spillLevels[0];
            Object fallbackLevel = st.spillLevel;

            st.spillSlotsMeta[0] = null;
            st.spillDirtyMasks[0] = 0L;
            st.spillPresentMasks[0] = 0L;
            st.spillBases[0] = 0;
            st.spillCounts[0] = 0;
            st.spillPrevSentinels[0] = null;
            st.spillLevels[0] = null;
            st.spillHasNonDummy[0] = false;
            st.spillLevel = null;

            if (dirty0 == 0L || !(metaObj0 instanceof ShadowSpillMeta meta)) {
                return;
            }
            ServerLevel level = (levelObj0 instanceof ServerLevel sl)
                    ? sl
                    : (fallbackLevel instanceof ServerLevel sl2 ? sl2 : null);
            if (level == null) {
                return;
            }
            int[] valsCopy = null;
            if ((dirty0 & present0) != 0L && count0 > 0) {
                valsCopy = new int[count0];
                System.arraycopy(st.spillVals, base0, valsCopy, 0, count0);
            }
            PromotedSlot[] slots = meta.flushSlots();
            int[] slotIndices = meta.flushSlotIndices();
            Object[] linkedSlots = meta.linkedFlushSlots;
            for (int j = 0; j < slots.length; j++) {
                long bit = 1L << slotIndices[j];
                if ((dirty0 & bit) == 0L) continue;
                Object ls = (linkedSlots != null && j < linkedSlots.length) ? linkedSlots[j] : null;
                if ((present0 & bit) != 0L) {
                    int val = (valsCopy != null && j < valsCopy.length) ? valsCopy[j] : 0;
                    if (ls != null) {
                        setNamedScoreSlot(level, ls, val);
                    } else {
                        PromotedSlot ps = slots[j];
                        setNamedScore(level, ps.holderName(), ps.objective(), val);
                    }
                } else {
                    if (ls != null) {
                        resetNamedScoreSlot(level, ls);
                    } else {
                        PromotedSlot ps = slots[j];
                        resetNamedScore(level, ps.holderName(), ps.objective());
                    }
                }
            }
            return;
        }

        // Skip all snapshot array allocations when every active nested frame is clean (dirty == 0L)
        boolean anyDirty = false;
        for (int d = 0; d < savedDepth; d++) {
            if (st.spillDirtyMasks[d] != 0L) {
                anyDirty = true;
                break;
            }
        }
        if (!anyDirty) {
            for (int d = 0; d < savedDepth; d++) {
                st.spillSlotsMeta[d] = null;
                st.spillDirtyMasks[d] = 0L;
                st.spillPresentMasks[d] = 0L;
                st.spillBases[d] = 0;
                st.spillCounts[d] = 0;
                st.spillPrevSentinels[d] = null;
                st.spillLevels[d] = null;
                st.spillHasNonDummy[d] = false;
            }
            st.spillLevel = null;
            return;
        }

        Object[] metas = new Object[savedDepth];
        long[] dirtyMasks = new long[savedDepth];
        long[] presentMasks = new long[savedDepth];
        int[] bases = new int[savedDepth];
        Object[] levels = new Object[savedDepth];
        int maxValEnd = 0;
        boolean anyPresentDirty = false;
        for (int d = 0; d < savedDepth; d++) {
            metas[d] = st.spillSlotsMeta[d];
            dirtyMasks[d] = st.spillDirtyMasks[d];
            presentMasks[d] = st.spillPresentMasks[d];
            bases[d] = st.spillBases[d];
            levels[d] = st.spillLevels[d];
            if ((dirtyMasks[d] & presentMasks[d]) != 0L) {
                anyPresentDirty = true;
                int end = bases[d] + st.spillCounts[d];
                if (end > maxValEnd) maxValEnd = end;
            }

            st.spillSlotsMeta[d] = null;
            st.spillDirtyMasks[d] = 0L;
            st.spillPresentMasks[d] = 0L;
            st.spillBases[d] = 0;
            st.spillCounts[d] = 0;
            st.spillPrevSentinels[d] = null;
            st.spillLevels[d] = null;
            st.spillHasNonDummy[d] = false;
        }
        Object fallbackLevel = st.spillLevel;
        st.spillLevel = null;

        int[] valsCopy = null;
        if (anyPresentDirty && maxValEnd > 0) {
            valsCopy = new int[maxValEnd];
            System.arraycopy(st.spillVals, 0, valsCopy, 0, maxValEnd);
        }

        // Flush outer-to-inner (d = 0 .. savedDepth - 1) for exact WAW ordering!
        for (int d = 0; d < savedDepth; d++) {
            long dirty = dirtyMasks[d];
            if (dirty == 0L) continue;
            if (!(metas[d] instanceof ShadowSpillMeta meta)) continue;
            ServerLevel level = (levels[d] instanceof ServerLevel sl)
                    ? sl
                    : (fallbackLevel instanceof ServerLevel sl2 ? sl2 : null);
            if (level == null) continue;

            long present = presentMasks[d];
            int base = bases[d];
            PromotedSlot[] slots = meta.flushSlots();
            int[] slotIndices = meta.flushSlotIndices();
            Object[] linkedSlots = meta.linkedFlushSlots;
            for (int j = 0; j < slots.length; j++) {
                long bit = 1L << slotIndices[j];
                if ((dirty & bit) == 0L) continue;
                Object ls = (linkedSlots != null && j < linkedSlots.length) ? linkedSlots[j] : null;
                if ((present & bit) != 0L) {
                    int val = (valsCopy != null && base + j < valsCopy.length) ? valsCopy[base + j] : 0;
                    if (ls != null) {
                        setNamedScoreSlot(level, ls, val);
                    } else {
                        PromotedSlot ps = slots[j];
                        setNamedScore(level, ps.holderName(), ps.objective(), val);
                    }
                } else {
                    if (ls != null) {
                        resetNamedScoreSlot(level, ls);
                    } else {
                        PromotedSlot ps = slots[j];
                        resetNamedScore(level, ps.holderName(), ps.objective());
                    }
                }
            }
        }
    }

    /** Allocates a disjoint 64-bit initial {@code newHolderEpoch} range for a newly constructed scoreboard. */
    public static long nextInitialHolderEpoch() {
        return NEXT_BOARD_EPOCH_BASE.getAndAdd(1L << 32);
    }

    /**
     * Resolves an objective and its {@code tracked}/{@code readOnly} flags in ONE 4-way probed
     * cache lookup (with O(1) negative caching for missing objectives), populating metadata on miss.
     * Returns the objective cache slot index or {@code -1} if absent.
     */
    static int resolveObjectiveSlot(
            ServerScoreboard sb,
            CachedServerScoreboard csb,
            ScoreSlotTable<ServerScoreboard, ScoreHolder, Objective, Score> cache,
            String objName
    ) {
        int objIdx = cache.findObjectiveSlotOrAbsent(objName);
        if (objIdx >= 0) return objIdx;
        if (objIdx == ScoreSlotTable.OBJ_ABSENT) return -1;
        Objective obj = sb.getObjective(objName);
        if (obj == null) {
            cache.putAbsentObjective(objName);
            return -1;
        }
        return cache.putObjective(objName, obj, csb.mcfjit$isTracked(obj), obj.getCriteria().isReadOnly());
    }

    /**
     * O(1) read-only entity-first {@link TrackablePlayerScores} lookup assuming active shadow spills
     * on {@code sb} have already been drained once at selector/loop entry (P2-4).
     */
    static TrackablePlayerScores resolveEntityPlayerScoresDrained(
            ServerScoreboard sb,
            Entity entity
    ) {
        if (!(sb instanceof TrackableScoreboard tsb)) {
            return null;
        }
        return resolveEntityPlayerScoresDrained(sb, tsb, entity);
    }

    static TrackablePlayerScores resolveEntityPlayerScoresDrained(
            ServerScoreboard sb,
            TrackableScoreboard tsb,
            Entity entity
    ) {
        if (entity instanceof CachedScoreEntity cse) {
            Object raw = cse.mcfjit$getCachedScores();
            if (raw instanceof TrackablePlayerScores ps) {
                if (!ps.mcfjit$isDetached() && ps.mcfjit$getOwner() == sb) {
                    return ps;
                }
            } else if (raw == CachedScoreEntity.NO_SCORES) {
                if (cse.mcfjit$getNoScoreEpoch() == tsb.mcfjit$getNewHolderEpoch()) {
                    return null;
                }
            }
            TrackablePlayerScores found = tsb.mcfjit$lookupPlayerScores(entity.getScoreboardName());
            if (found != null) {
                if (found.mcfjit$getOwner() == null) {
                    found.mcfjit$setOwner(sb);
                }
                cse.mcfjit$setCachedScores(found);
                return found;
            }
            cse.mcfjit$setNoScoreEpoch(tsb.mcfjit$getNewHolderEpoch());
            cse.mcfjit$setCachedScores(CachedScoreEntity.NO_SCORES);
            return null;
        }
        return tsb.mcfjit$lookupPlayerScores(entity.getScoreboardName());
    }

    /**
     * O(1) read-only entity-first {@link TrackablePlayerScores} lookup with epoch-validated negative
     * caching for scoreless entities. Returns {@code null} when the entity has no scores on {@code sb}.
     */
    static TrackablePlayerScores resolveEntityPlayerScores(
            ServerScoreboard sb,
            TrackableScoreboard tsb,
            Entity entity
    ) {
        drainIfActive(sb);
        return resolveEntityPlayerScoresDrained(sb, tsb, entity);
    }

    /**
     * Binds an entity's live {@link TrackablePlayerScores} after a Vanilla {@code getOrCreatePlayerScore}
     * creation path so subsequent reads and writes hit the direct entity cache immediately.
     */
    static TrackablePlayerScores getOrCreateEntityPlayerScores(
            ServerScoreboard sb,
            TrackableScoreboard tsb,
            Entity entity
    ) {
        TrackablePlayerScores ps = resolveEntityPlayerScores(sb, tsb, entity);
        if (ps != null) return ps;
        TrackablePlayerScores created = tsb.mcfjit$lookupPlayerScores(entity.getScoreboardName());
        if (created != null) {
            if (created.mcfjit$getOwner() == null) {
                created.mcfjit$setOwner(sb);
            }
            if (entity instanceof CachedScoreEntity cse) {
                cse.mcfjit$setCachedScores(created);
            }
        }
        return created;
    }

    /**
     * Writes {@code value} to an existing {@link Score} directly without allocating a
     * {@link ScoreAccess} or {@code MutableBoolean}, preserving exact Vanilla {@code displayAutoUpdate}
     * and client-tracking notification semantics.
     */
    private static void writeExistingScoreDirect(
            CachedServerScoreboard csb,
            ScoreHolder holder,
            Objective obj,
            boolean tracked,
            Score s,
            int value
    ) {
        if (!obj.displayAutoUpdate()) {
            if (s.value() != value) {
                s.value(value);
                if (tracked) {
                    csb.mcfjit$notifyScoreChanged(holder, obj, s);
                } else {
                    csb.mcfjit$markDirty();
                }
            }
            return;
        }
        boolean dirty = false;
        Component displayName = holder.getDisplayName();
        if (displayName != null && !displayName.equals(s.display())) {
            s.display(displayName);
            dirty = true;
        }
        if (s.value() != value) {
            s.value(value);
            dirty = true;
        }
        if (dirty) {
            if (tracked) {
                csb.mcfjit$notifyScoreChanged(holder, obj, s);
            } else {
                csb.mcfjit$markDirty();
            }
        }
    }

    private static boolean setEntityScoreDirect(
            ServerScoreboard sb,
            CachedServerScoreboard csb,
            Entity entity,
            Objective obj,
            boolean tracked,
            int value
    ) {
        TrackablePlayerScores ps = resolveEntityPlayerScores(sb, csb, entity);
        if (ps != null) {
            Score s = ps.mcfjit$getScores().get(obj);
            if (s != null) {
                writeExistingScoreDirect(csb, entity, obj, tracked, s, value);
                return true;
            }
        }
        // First-time creation of (entity, obj): exact Vanilla creation semantics (TRIGGER lock,
        // requiresSync notification, newHolderEpoch bump) + cache newly created PlayerScores on entity.
        sb.getOrCreatePlayerScore(entity, obj).set(value);
        if (ps == null && entity instanceof CachedScoreEntity cse) {
            TrackablePlayerScores created = csb.mcfjit$lookupPlayerScores(entity.getScoreboardName());
            if (created != null) {
                if (created.mcfjit$getOwner() == null) {
                    created.mcfjit$setOwner(sb);
                }
                cse.mcfjit$setCachedScores(created);
            }
        }
        return true;
    }

    /**
     * Resolves an existing live {@link Score} via the entity-first cache (for {@link Entity}) or
     * zero-wipe {@link ScoreSlotTable} (for fake players / named holders). Returns {@code null} if
     * the holder currently has no score on {@code obj}.
     */
    private static Score resolveExistingScoreFast(
            ServerScoreboard sb,
            CachedServerScoreboard csb,
            ScoreSlotTable<ServerScoreboard, ScoreHolder, Objective, Score> cache,
            ScoreHolder holder,
            String objName,
            Objective obj,
            boolean objTracked,
            boolean objReadOnly
    ) {
        if (holder instanceof Entity ent) {
            TrackablePlayerScores ps = resolveEntityPlayerScores(sb, csb, ent);
            return ps == null ? null : ps.mcfjit$getScores().get(obj);
        }
        String holderName = holder.getScoreboardName();
        long absentEpoch = holderName.length() != 36 ? csb.mcfjit$getNonUuidScoreInsertEpoch() : 0L;
        int idx = absentEpoch != 0L
                ? cache.findSlotWithAbsent(holderName, objName, absentEpoch)
                : cache.findSlot(holderName, objName);
        if (idx == ScoreSlotTable.SLOT_ABSENT) {
            return null;
        }
        if (idx >= 0) {
            Score s = cache.scoreAt(idx);
            if (s instanceof TrackableScore ts && ts.mcfjit$isRemoved()) {
                cache.invalidateSlotAt(idx);
            } else {
                return s;
            }
        }
        TrackablePlayerScores ps = csb.mcfjit$lookupPlayerScores(holderName);
        if (ps == null) {
            if (absentEpoch != 0L) {
                cache.putAbsent(holderName, objName, absentEpoch);
            }
            return null;
        }
        Score s = ps.mcfjit$getScores().get(obj);
        if (s != null) {
            cache.put(holderName, objName, holder, obj, s, objTracked, objReadOnly);
        } else if (absentEpoch != 0L) {
            cache.putAbsent(holderName, objName, absentEpoch);
        }
        return s;
    }

    static Objective getObjectiveCached(ServerLevel level, ServerScoreboard sb, String objName) {
        if (sb instanceof CachedServerScoreboard csb) {
            ScoreSlotTable<ServerScoreboard, ScoreHolder, Objective, Score> cache =
                    ServerRuntimeCaches.forLevel(level).scoreCache();
            cache.ensureValid(sb, csb.mcfjit$getObjectiveGeneration());
            int objIdx = resolveObjectiveSlot(sb, csb, cache, objName);
            return objIdx < 0 ? null : cache.objectiveCacheAt(objIdx);
        }
        return sb.getObjective(objName);
    }

    static List<ScoreHolder> resolveScoreHolders(
            com.mcfjit.ir.model.ScoreHolder holder,
            ServerLevel level,
            Entity exec,
            double x, double y, double z,
            Object[] macroArgs,
            List<String> paramNames
    ) {
        ServerRuntimeCaches caches = ServerRuntimeCaches.forLevel(level);
        return switch (holder) {
            case com.mcfjit.ir.model.ScoreHolder.Named n -> {
                if ("*".equals(n.name())) {
                    ServerScoreboard sb = level != null ? level.getScoreboard() : null;
                    yield sb == null ? List.of() : new ArrayList<>(sb.getTrackedPlayers());
                }
                yield List.of(caches.holderForName(n.name()));
            }
            case com.mcfjit.ir.model.ScoreHolder.SelfEntity ignored -> exec == null ? List.of() : List.of(exec);
            case com.mcfjit.ir.model.ScoreHolder.Selected sel -> {
                List<Entity> ents = SelectorRuntimeOps.selectEntitiesTyped(level, exec, x, y, z, sel.selector(), true);
                if (ents.isEmpty()) yield List.of();
                @SuppressWarnings("unchecked")
                List<ScoreHolder> out = (List<ScoreHolder>) (List<?>) ents;
                yield out;
            }
            case com.mcfjit.ir.model.ScoreHolder.MacroHolder mh -> {
                int idx = paramNames != null ? paramNames.indexOf(mh.paramName()) : -1;
                if (macroArgs == null || idx < 0 || idx >= macroArgs.length || macroArgs[idx] == null) {
                    yield List.of();
                }
                String name = NbtRuntimeOps.stringifyMacroArg(macroArgs[idx]);
                if (name == null || name.isEmpty()) {
                    yield List.of();
                }
                if ("*".equals(name)) {
                    ServerScoreboard sb = level != null ? level.getScoreboard() : null;
                    yield sb == null ? List.of() : new ArrayList<>(sb.getTrackedPlayers());
                }
                if ("@s".equals(name)) {
                    yield exec == null ? List.of() : List.of(exec);
                }
                if (name.startsWith("@")) {
                    // Reject line breaks/control chars; parse as Vanilla entity selector with strict full-token check
                    // (and NEVER cache high-cardinality dynamic macro selectors in ServerRuntimeCaches.selectors!)
                    for (int i = 0; i < name.length(); i++) {
                        char c = name.charAt(i);
                        if (c == '\n' || c == '\r' || c == '\0') yield List.of();
                    }
                    try {
                        StringReader reader = new StringReader(name);
                        EntitySelector es = new EntitySelectorParser(reader, true).parse();
                        if (reader.canRead()) yield List.of();
                        CommandSourceStack css = CommandDispatchRuntimeOps.materializeSource(
                                level, exec, x, y, z, 0f, 0f, 0, CommandResultCallback.EMPTY);
                        List<? extends Entity> found = es.findEntities(css);
                        if (found.isEmpty()) yield List.of();
                        List<ScoreHolder> out = new ArrayList<>(found.size());
                        out.addAll(found);
                        yield out;
                    } catch (Exception ignored) {
                        yield List.of();
                    }
                }
                // Reject whitespace injection in fake-player / player holder names (matches Vanilla ScoreHolderArgument)
                for (int i = 0; i < name.length(); i++) {
                    if (name.charAt(i) <= ' ') {
                        yield List.of();
                    }
                }
                yield List.of(caches.holderForName(name));
            }
        };
    }

    /**
     * Resolves a {@link ScoreSlot}'s objective name, supporting both static objectives and Layer-1
     * dynamic macro objectives ({@code $(obj)}). Validates that dynamic objective names contain no
     * whitespace/control characters (fail-closed injection guard).
     */
    @Nullable
    static String resolveSlotObjective(ScoreSlot slot, Object[] macroArgs, List<String> paramNames) {
        if (!slot.hasDynamicObjective()) {
            return slot.objective();
        }
        int idx = paramNames != null ? paramNames.indexOf(slot.objectiveParamName()) : -1;
        if (macroArgs == null || idx < 0 || idx >= macroArgs.length || macroArgs[idx] == null) {
            return null;
        }
        String objName = NbtRuntimeOps.stringifyMacroArg(macroArgs[idx]);
        if (objName == null || objName.isEmpty()) return null;
        for (int i = 0; i < objName.length(); i++) {
            if (objName.charAt(i) <= ' ') return null;
        }
        return objName;
    }

    // ---- BridgeDomain.SCORE Public Static ABI Methods ----

    public static int getNamedScore(ServerLevel level, String holder, String objective) {
        ServerScoreboard sb = level.getScoreboard();
        drainIfActive(sb);
        ServerRuntimeCaches caches = ServerRuntimeCaches.forLevel(level);
        if (sb instanceof CachedServerScoreboard csb) {
            ScoreSlotTable<ServerScoreboard, ScoreHolder, Objective, Score> cache = caches.scoreCache();
            cache.ensureValid(sb, csb.mcfjit$getObjectiveGeneration());
            long absentEpoch = holder.length() != 36 ? csb.mcfjit$getNonUuidScoreInsertEpoch() : 0L;
            int idx = absentEpoch != 0L
                    ? cache.findSlotWithAbsent(holder, objective, absentEpoch)
                    : cache.findSlot(holder, objective);
            if (idx == ScoreSlotTable.SLOT_ABSENT) {
                return 0;
            }
            if (idx >= 0) {
                Score s = cache.scoreAt(idx);
                if (s instanceof TrackableScore ts && ts.mcfjit$isRemoved()) {
                    cache.invalidateSlotAt(idx);
                } else {
                    return s.value();
                }
            }
            int objIdx = resolveObjectiveSlot(sb, csb, cache, objective);
            if (objIdx < 0) return 0;
            Objective obj = cache.objectiveCacheAt(objIdx);
            TrackablePlayerScores ps = csb.mcfjit$lookupPlayerScores(holder);
            Score score = ps == null ? null : ps.mcfjit$getScores().get(obj);
            if (score == null) {
                if (absentEpoch != 0L) {
                    cache.putAbsent(holder, objective, absentEpoch);
                }
                return 0;
            }
            cache.put(holder, objective, caches.holderForName(holder), obj, score,
                    cache.isObjectiveTrackedAt(objIdx), cache.isObjectiveReadOnlyAt(objIdx));
            return score.value();
        }
        Objective obj = sb.getObjective(objective);
        if (obj == null) return 0;
        ReadOnlyScoreInfo info = sb.getPlayerScoreInfo(caches.holderForName(holder), obj);
        return info == null ? 0 : info.value();
    }

    public static boolean hasNamedScore(ServerLevel level, String holder, String objective) {
        ServerScoreboard sb = level.getScoreboard();
        drainIfActive(sb);
        ServerRuntimeCaches caches = ServerRuntimeCaches.forLevel(level);
        if (sb instanceof CachedServerScoreboard csb) {
            ScoreSlotTable<ServerScoreboard, ScoreHolder, Objective, Score> cache = caches.scoreCache();
            cache.ensureValid(sb, csb.mcfjit$getObjectiveGeneration());
            long absentEpoch = holder.length() != 36 ? csb.mcfjit$getNonUuidScoreInsertEpoch() : 0L;
            int idx = absentEpoch != 0L
                    ? cache.findSlotWithAbsent(holder, objective, absentEpoch)
                    : cache.findSlot(holder, objective);
            if (idx == ScoreSlotTable.SLOT_ABSENT) {
                return false;
            }
            if (idx >= 0) {
                Score s = cache.scoreAt(idx);
                if (s instanceof TrackableScore ts && ts.mcfjit$isRemoved()) {
                    cache.invalidateSlotAt(idx);
                } else {
                    return true;
                }
            }
            int objIdx = resolveObjectiveSlot(sb, csb, cache, objective);
            if (objIdx < 0) return false;
            Objective obj = cache.objectiveCacheAt(objIdx);
            TrackablePlayerScores ps = csb.mcfjit$lookupPlayerScores(holder);
            Score score = ps == null ? null : ps.mcfjit$getScores().get(obj);
            if (score == null) {
                if (absentEpoch != 0L) {
                    cache.putAbsent(holder, objective, absentEpoch);
                }
                return false;
            }
            cache.put(holder, objective, caches.holderForName(holder), obj, score,
                    cache.isObjectiveTrackedAt(objIdx), cache.isObjectiveReadOnlyAt(objIdx));
            return true;
        }
        Objective obj = sb.getObjective(objective);
        return obj != null && sb.getPlayerScoreInfo(caches.holderForName(holder), obj) != null;
    }

    public static long getNamedScorePacked(ServerLevel level, String holder, String objective) {
        ServerScoreboard sb = level.getScoreboard();
        drainIfActive(sb);
        ServerRuntimeCaches caches = ServerRuntimeCaches.forLevel(level);
        if (sb instanceof CachedServerScoreboard csb) {
            ScoreSlotTable<ServerScoreboard, ScoreHolder, Objective, Score> cache = caches.scoreCache();
            cache.ensureValid(sb, csb.mcfjit$getObjectiveGeneration());
            long absentEpoch = holder.length() != 36 ? csb.mcfjit$getNonUuidScoreInsertEpoch() : 0L;
            int idx = absentEpoch != 0L
                    ? cache.findSlotWithAbsent(holder, objective, absentEpoch)
                    : cache.findSlot(holder, objective);
            if (idx == ScoreSlotTable.SLOT_ABSENT) {
                return 0L;
            }
            if (idx >= 0) {
                Score s = cache.scoreAt(idx);
                if (s instanceof TrackableScore ts && ts.mcfjit$isRemoved()) {
                    cache.invalidateSlotAt(idx);
                } else {
                    return (1L << 32) | (s.value() & 0xFFFFFFFFL);
                }
            }
            int objIdx = resolveObjectiveSlot(sb, csb, cache, objective);
            if (objIdx < 0) return 0L;
            Objective obj = cache.objectiveCacheAt(objIdx);
            TrackablePlayerScores ps = csb.mcfjit$lookupPlayerScores(holder);
            Score score = ps == null ? null : ps.mcfjit$getScores().get(obj);
            if (score == null) {
                if (absentEpoch != 0L) {
                    cache.putAbsent(holder, objective, absentEpoch);
                }
                return 0L;
            }
            cache.put(holder, objective, caches.holderForName(holder), obj, score,
                    cache.isObjectiveTrackedAt(objIdx), cache.isObjectiveReadOnlyAt(objIdx));
            return (1L << 32) | (score.value() & 0xFFFFFFFFL);
        }
        Objective obj = sb.getObjective(objective);
        if (obj == null) return 0L;
        ReadOnlyScoreInfo info = sb.getPlayerScoreInfo(caches.holderForName(holder), obj);
        return info == null ? 0L : ((1L << 32) | (info.value() & 0xFFFFFFFFL));
    }

    public static boolean isObjectiveWritable(ServerLevel level, String objective) {
        ServerScoreboard sb = level.getScoreboard();
        if (sb instanceof CachedServerScoreboard csb) {
            ScoreSlotTable<ServerScoreboard, ScoreHolder, Objective, Score> cache =
                    ServerRuntimeCaches.forLevel(level).scoreCache();
            cache.ensureValid(sb, csb.mcfjit$getObjectiveGeneration());
            int objIdx = resolveObjectiveSlot(sb, csb, cache, objective);
            return objIdx >= 0 && !cache.isObjectiveReadOnlyAt(objIdx);
        }
        Objective obj = sb.getObjective(objective);
        return obj != null && !obj.getCriteria().isReadOnly();
    }

    public static void setNamedScore(ServerLevel level, String holder, String objective, int value) {
        setNamedScoreChecked(level, holder, objective, value);
    }

    public static boolean setNamedScoreChecked(ServerLevel level, String holder, String objective, int value) {
        ServerScoreboard sb = level.getScoreboard();
        drainIfActive(sb);
        ServerRuntimeCaches caches = ServerRuntimeCaches.forLevel(level);
        if (sb instanceof CachedServerScoreboard csb) {
            ScoreSlotTable<ServerScoreboard, ScoreHolder, Objective, Score> cache = caches.scoreCache();
            cache.ensureValid(sb, csb.mcfjit$getObjectiveGeneration());
            int idx = cache.findSlot(holder, objective);
            if (idx >= 0) {
                Score s = cache.scoreAt(idx);
                if (s instanceof TrackableScore ts && ts.mcfjit$isRemoved()) {
                    cache.invalidateSlotAt(idx);
                } else {
                    if (cache.isReadOnlyAt(idx)) return false;
                    if (s.value() != value) {
                        s.value(value);
                        if (cache.isTrackedAt(idx)) {
                            csb.mcfjit$notifyScoreChanged(cache.holderAt(idx), cache.objectiveAt(idx), s);
                        } else {
                            csb.mcfjit$markDirty();
                        }
                    }
                    return true;
                }
            }
            int objIdx = resolveObjectiveSlot(sb, csb, cache, objective);
            if (objIdx < 0 || cache.isObjectiveReadOnlyAt(objIdx)) return false;
            Objective obj = cache.objectiveCacheAt(objIdx);
            ScoreHolder sh = caches.holderForName(holder);
            sb.getOrCreatePlayerScore(sh, obj).set(value);
            ReadOnlyScoreInfo info = sb.getPlayerScoreInfo(sh, obj);
            if (info instanceof Score score) {
                cache.put(holder, objective, sh, obj, score, cache.isObjectiveTrackedAt(objIdx), false);
            }
            return true;
        }
        Objective obj = sb.getObjective(objective);
        if (obj == null || obj.getCriteria().isReadOnly()) return false;
        sb.getOrCreatePlayerScore(caches.holderForName(holder), obj).set(value);
        return true;
    }

    public static void ensureNamedScorePresent(ServerLevel level, String holder, String objective) {
        ServerScoreboard sb = level.getScoreboard();
        drainIfActive(sb);
        ServerRuntimeCaches caches = ServerRuntimeCaches.forLevel(level);
        if (sb instanceof CachedServerScoreboard csb) {
            ScoreSlotTable<ServerScoreboard, ScoreHolder, Objective, Score> cache = caches.scoreCache();
            cache.ensureValid(sb, csb.mcfjit$getObjectiveGeneration());
            int idx = cache.findSlot(holder, objective);
            if (idx >= 0) {
                Score s = cache.scoreAt(idx);
                if (s instanceof TrackableScore ts && ts.mcfjit$isRemoved()) {
                    cache.invalidateSlotAt(idx);
                } else {
                    return;
                }
            }
            int objIdx = resolveObjectiveSlot(sb, csb, cache, objective);
            if (objIdx < 0) return;
            Objective obj = cache.objectiveCacheAt(objIdx);
            TrackablePlayerScores ps = csb.mcfjit$lookupPlayerScores(holder);
            Score existing = ps == null ? null : ps.mcfjit$getScores().get(obj);
            ScoreHolder sh = caches.holderForName(holder);
            if (existing != null) {
                cache.put(holder, objective, sh, obj, existing,
                        cache.isObjectiveTrackedAt(objIdx), cache.isObjectiveReadOnlyAt(objIdx));
                return;
            }
            sb.getOrCreatePlayerScore(sh, obj, false);
            TrackablePlayerScores createdPs = csb.mcfjit$lookupPlayerScores(holder);
            Score created = createdPs == null ? null : createdPs.mcfjit$getScores().get(obj);
            if (created != null) {
                cache.put(holder, objective, sh, obj, created,
                        cache.isObjectiveTrackedAt(objIdx), cache.isObjectiveReadOnlyAt(objIdx));
            }
            return;
        }
        Objective obj = getObjectiveCached(level, sb, objective);
        if (obj == null) return;
        ScoreHolder sh = caches.holderForName(holder);
        if (sb.getPlayerScoreInfo(sh, obj) == null) {
            sb.getOrCreatePlayerScore(sh, obj, false);
        }
    }

    public static int resetNamedScore(ServerLevel level, String holder, String objective) {
        ServerScoreboard sb = level.getScoreboard();
        drainIfActive(sb);
        Objective obj = getObjectiveCached(level, sb, objective);
        if (obj == null) return 0;
        sb.resetSinglePlayerScore(ServerRuntimeCaches.forLevel(level).holderForName(holder), obj);
        return 1;
    }

    // ---- Direct-linked static NamedScoreRef slot entrypoints (zero ScoreSlotTable hash on hit!) ----

    private static long absentEpochForObjective(@Nullable Objective obj, CachedServerScoreboard csb) {
        if (obj instanceof TrackableObjective to) {
            return to.mcfjit$getNonUuidInsertEpoch();
        }
        return csb.mcfjit$getNonUuidScoreInsertEpoch();
    }

    private static ScoreBinding resolveNamedScoreBinding(
            ServerLevel level, ServerScoreboard sb, CachedServerScoreboard csb,
            LinkedNamedScoreSlot slot, long objGen
    ) {
        ScoreBinding prev = slot.binding;
        Objective obj;
        boolean objTracked;
        boolean objReadOnly;
        ScoreHolder sh;
        if (prev != null && prev.board == sb && prev.objGen == objGen) {
            if (prev.objAbsent) return prev;
            obj = prev.obj;
            objTracked = prev.objTracked;
            objReadOnly = prev.objReadOnly;
            sh = prev.holder != null ? prev.holder : ServerRuntimeCaches.forLevel(level).holderForName(slot.holderName);
        } else {
            obj = sb.getObjective(slot.objectiveName);
            if (obj == null) {
                ScoreBinding abs = new ScoreBinding(sb, objGen, 0L, null, false, false, null, null, true, false);
                slot.binding = abs;
                return abs;
            }
            objTracked = csb.mcfjit$isTracked(obj);
            objReadOnly = obj.getCriteria().isReadOnly();
            sh = ServerRuntimeCaches.forLevel(level).holderForName(slot.holderName);
        }
        long absentEpoch = slot.trackAbsentEpoch ? absentEpochForObjective(obj, csb) : 0L;
        ReadOnlyScoreInfo info = sb.getPlayerScoreInfo(sh, obj);
        if (info == null) {
            ScoreBinding abs = new ScoreBinding(
                    sb, objGen, absentEpoch, obj, objTracked, objReadOnly, sh, null, false, slot.trackAbsentEpoch);
            slot.binding = abs;
            return abs;
        }
        Score score = info instanceof Score s ? s : null;
        ScoreBinding bound = new ScoreBinding(
                sb, objGen, 0L, obj, objTracked, objReadOnly, sh, score, false, false);
        if (score != null) {
            slot.binding = bound;
        }
        return bound;
    }

    public static int getNamedScoreSlot(ServerLevel level, Object slotObj) {
        if (slotObj instanceof LinkedNamedScoreSlot slot) {
            ServerScoreboard sb = level.getScoreboard();
            drainIfActive(sb);
            if (sb instanceof CachedServerScoreboard csb) {
                long objGen = csb.mcfjit$getObjectiveGeneration();
                ScoreBinding b = slot.binding;
                if (b != null && b.board == sb && b.objGen == objGen) {
                    if (b.objAbsent) return 0;
                    Score s = b.score;
                    if (s != null && (!(s instanceof TrackableScore ts) || !ts.mcfjit$isRemoved())) {
                        return s.value();
                    }
                    if (b.scoreAbsent && slot.trackAbsentEpoch
                            && b.absentEpoch == absentEpochForObjective(b.obj, csb)) {
                        return 0;
                    }
                }
                ScoreBinding r = resolveNamedScoreBinding(level, sb, csb, slot, objGen);
                return r.score != null ? r.score.value() : 0;
            }
            return getNamedScore(level, slot.holderName, slot.objectiveName);
        }
        NamedScoreRef ref = (NamedScoreRef) slotObj;
        return getNamedScore(level, ref.holder(), ref.objective());
    }

    public static boolean hasNamedScoreSlot(ServerLevel level, Object slotObj) {
        if (slotObj instanceof LinkedNamedScoreSlot slot) {
            ServerScoreboard sb = level.getScoreboard();
            drainIfActive(sb);
            if (sb instanceof CachedServerScoreboard csb) {
                long objGen = csb.mcfjit$getObjectiveGeneration();
                ScoreBinding b = slot.binding;
                if (b != null && b.board == sb && b.objGen == objGen) {
                    if (b.objAbsent) return false;
                    Score s = b.score;
                    if (s != null && (!(s instanceof TrackableScore ts) || !ts.mcfjit$isRemoved())) {
                        return true;
                    }
                    if (b.scoreAbsent && slot.trackAbsentEpoch
                            && b.absentEpoch == absentEpochForObjective(b.obj, csb)) {
                        return false;
                    }
                }
                ScoreBinding r = resolveNamedScoreBinding(level, sb, csb, slot, objGen);
                return r.score != null;
            }
            return hasNamedScore(level, slot.holderName, slot.objectiveName);
        }
        NamedScoreRef ref = (NamedScoreRef) slotObj;
        return hasNamedScore(level, ref.holder(), ref.objective());
    }

    public static long getNamedScorePackedSlot(ServerLevel level, Object slotObj) {
        if (slotObj instanceof LinkedNamedScoreSlot slot) {
            ServerScoreboard sb = level.getScoreboard();
            drainIfActive(sb);
            if (sb instanceof CachedServerScoreboard csb) {
                long objGen = csb.mcfjit$getObjectiveGeneration();
                ScoreBinding b = slot.binding;
                if (b != null && b.board == sb && b.objGen == objGen) {
                    if (b.objAbsent) return 0L;
                    Score s = b.score;
                    if (s != null && (!(s instanceof TrackableScore ts) || !ts.mcfjit$isRemoved())) {
                        return (1L << 32) | (s.value() & 0xFFFFFFFFL);
                    }
                    if (b.scoreAbsent && slot.trackAbsentEpoch
                            && b.absentEpoch == absentEpochForObjective(b.obj, csb)) {
                        return 0L;
                    }
                }
                ScoreBinding r = resolveNamedScoreBinding(level, sb, csb, slot, objGen);
                return r.score != null ? ((1L << 32) | (r.score.value() & 0xFFFFFFFFL)) : 0L;
            }
            return getNamedScorePacked(level, slot.holderName, slot.objectiveName);
        }
        NamedScoreRef ref = (NamedScoreRef) slotObj;
        return getNamedScorePacked(level, ref.holder(), ref.objective());
    }

    public static void setNamedScoreSlot(ServerLevel level, Object slotObj, int value) {
        setNamedScoreCheckedSlot(level, slotObj, value);
    }

    public static boolean setNamedScoreCheckedSlot(ServerLevel level, Object slotObj, int value) {
        if (slotObj instanceof LinkedNamedScoreSlot slot) {
            ServerScoreboard sb = level.getScoreboard();
            drainIfActive(sb);
            if (sb instanceof CachedServerScoreboard csb) {
                long objGen = csb.mcfjit$getObjectiveGeneration();
                ScoreBinding b = slot.binding;
                if (b != null && b.board == sb && b.objGen == objGen) {
                    if (b.objAbsent || b.objReadOnly) return false;
                    Score s = b.score;
                    if (s != null && (!(s instanceof TrackableScore ts) || !ts.mcfjit$isRemoved())) {
                        if (s.value() != value) {
                            s.value(value);
                            if (b.objTracked) {
                                csb.mcfjit$notifyScoreChanged(b.holder, b.obj, s);
                            } else {
                                csb.mcfjit$markDirty();
                            }
                        }
                        return true;
                    }
                }
                Objective obj;
                boolean objTracked;
                boolean objReadOnly;
                ScoreHolder sh;
                if (b != null && b.board == sb && b.objGen == objGen && b.obj != null) {
                    obj = b.obj;
                    objTracked = b.objTracked;
                    objReadOnly = b.objReadOnly;
                    sh = b.holder != null ? b.holder : ServerRuntimeCaches.forLevel(level).holderForName(slot.holderName);
                } else {
                    obj = sb.getObjective(slot.objectiveName);
                    if (obj == null) {
                        slot.binding = new ScoreBinding(sb, objGen, 0L, null, false, false, null, null, true, false);
                        return false;
                    }
                    objTracked = csb.mcfjit$isTracked(obj);
                    objReadOnly = obj.getCriteria().isReadOnly();
                    sh = ServerRuntimeCaches.forLevel(level).holderForName(slot.holderName);
                    if (objReadOnly) {
                        slot.binding = new ScoreBinding(sb, objGen, 0L, obj, objTracked, true, sh, null, false, false);
                        return false;
                    }
                }
                sb.getOrCreatePlayerScore(sh, obj).set(value);
                ReadOnlyScoreInfo info = sb.getPlayerScoreInfo(sh, obj);
                if (info instanceof Score score) {
                    slot.binding = new ScoreBinding(sb, objGen, 0L, obj, objTracked, false, sh, score, false, false);
                }
                return true;
            }
            return setNamedScoreChecked(level, slot.holderName, slot.objectiveName, value);
        }
        NamedScoreRef ref = (NamedScoreRef) slotObj;
        return setNamedScoreChecked(level, ref.holder(), ref.objective(), value);
    }

    public static void ensureNamedScorePresentSlot(ServerLevel level, Object slotObj) {
        if (slotObj instanceof LinkedNamedScoreSlot slot) {
            ServerScoreboard sb = level.getScoreboard();
            drainIfActive(sb);
            if (sb instanceof CachedServerScoreboard csb) {
                long objGen = csb.mcfjit$getObjectiveGeneration();
                ScoreBinding b = slot.binding;
                if (b != null && b.board == sb && b.objGen == objGen) {
                    if (b.objAbsent) return;
                    Score s = b.score;
                    if (s != null && (!(s instanceof TrackableScore ts) || !ts.mcfjit$isRemoved())) {
                        return;
                    }
                }
                Objective obj;
                boolean objTracked;
                boolean objReadOnly;
                ScoreHolder sh;
                if (b != null && b.board == sb && b.objGen == objGen && b.obj != null) {
                    obj = b.obj;
                    objTracked = b.objTracked;
                    objReadOnly = b.objReadOnly;
                    sh = b.holder != null ? b.holder : ServerRuntimeCaches.forLevel(level).holderForName(slot.holderName);
                } else {
                    obj = sb.getObjective(slot.objectiveName);
                    if (obj == null) {
                        slot.binding = new ScoreBinding(sb, objGen, 0L, null, false, false, null, null, true, false);
                        return;
                    }
                    objTracked = csb.mcfjit$isTracked(obj);
                    objReadOnly = obj.getCriteria().isReadOnly();
                    sh = ServerRuntimeCaches.forLevel(level).holderForName(slot.holderName);
                }
                if (sb.getPlayerScoreInfo(sh, obj) == null) {
                    sb.getOrCreatePlayerScore(sh, obj, false);
                }
                ReadOnlyScoreInfo info = sb.getPlayerScoreInfo(sh, obj);
                if (info instanceof Score score) {
                    slot.binding = new ScoreBinding(sb, objGen, 0L, obj, objTracked, objReadOnly, sh, score, false, false);
                }
                return;
            }
            ensureNamedScorePresent(level, slot.holderName, slot.objectiveName);
            return;
        }
        NamedScoreRef ref = (NamedScoreRef) slotObj;
        ensureNamedScorePresent(level, ref.holder(), ref.objective());
    }

    public static int resetNamedScoreSlot(ServerLevel level, Object slotObj) {
        if (slotObj instanceof LinkedNamedScoreSlot slot) {
            ServerScoreboard sb = level.getScoreboard();
            drainIfActive(sb);
            if (sb instanceof CachedServerScoreboard csb) {
                long objGen = csb.mcfjit$getObjectiveGeneration();
                ScoreBinding b = slot.binding;
                Objective obj;
                boolean objTracked;
                boolean objReadOnly;
                ScoreHolder sh;
                if (b != null && b.board == sb && b.objGen == objGen) {
                    if (b.objAbsent) return 0;
                    obj = b.obj;
                    objTracked = b.objTracked;
                    objReadOnly = b.objReadOnly;
                    sh = b.holder != null ? b.holder : ServerRuntimeCaches.forLevel(level).holderForName(slot.holderName);
                } else {
                    obj = sb.getObjective(slot.objectiveName);
                    if (obj == null) {
                        slot.binding = new ScoreBinding(sb, objGen, 0L, null, false, false, null, null, true, false);
                        return 0;
                    }
                    objTracked = csb.mcfjit$isTracked(obj);
                    objReadOnly = obj.getCriteria().isReadOnly();
                    sh = ServerRuntimeCaches.forLevel(level).holderForName(slot.holderName);
                }
                sb.resetSinglePlayerScore(sh, obj);
                long postEpoch = slot.trackAbsentEpoch ? absentEpochForObjective(obj, csb) : 0L;
                slot.binding = new ScoreBinding(
                        sb, objGen, postEpoch, obj, objTracked, objReadOnly, sh, null, false, slot.trackAbsentEpoch);
                return 1;
            }
            return resetNamedScore(level, slot.holderName, slot.objectiveName);
        }
        NamedScoreRef ref = (NamedScoreRef) slotObj;
        return resetNamedScore(level, ref.holder(), ref.objective());
    }

    public static int getEntityScore(ServerLevel level, Entity entity, String objective) {
        if (entity == null) return 0;
        ServerScoreboard sb = level.getScoreboard();
        drainIfActive(sb);
        if (sb instanceof CachedServerScoreboard csb) {
            TrackablePlayerScores ps = resolveEntityPlayerScores(sb, csb, entity);
            if (ps == null) return 0;
            ScoreSlotTable<ServerScoreboard, ScoreHolder, Objective, Score> cache =
                    ServerRuntimeCaches.forLevel(level).scoreCache();
            cache.ensureValid(sb, csb.mcfjit$getObjectiveGeneration());
            int objIdx = resolveObjectiveSlot(sb, csb, cache, objective);
            if (objIdx < 0) return 0;
            Score s = ps.mcfjit$getScores().get(cache.objectiveCacheAt(objIdx));
            return s == null ? 0 : s.value();
        }
        Objective obj = sb.getObjective(objective);
        if (obj == null) return 0;
        ReadOnlyScoreInfo info = sb.getPlayerScoreInfo(entity, obj);
        return info == null ? 0 : info.value();
    }

    public static boolean hasEntityScore(ServerLevel level, Entity entity, String objective) {
        if (entity == null) return false;
        ServerScoreboard sb = level.getScoreboard();
        drainIfActive(sb);
        if (sb instanceof CachedServerScoreboard csb) {
            TrackablePlayerScores ps = resolveEntityPlayerScores(sb, csb, entity);
            if (ps == null) return false;
            ScoreSlotTable<ServerScoreboard, ScoreHolder, Objective, Score> cache =
                    ServerRuntimeCaches.forLevel(level).scoreCache();
            cache.ensureValid(sb, csb.mcfjit$getObjectiveGeneration());
            int objIdx = resolveObjectiveSlot(sb, csb, cache, objective);
            if (objIdx < 0) return false;
            return ps.mcfjit$getScores().get(cache.objectiveCacheAt(objIdx)) != null;
        }
        Objective obj = sb.getObjective(objective);
        return obj != null && sb.getPlayerScoreInfo(entity, obj) != null;
    }

    public static void setEntityScore(ServerLevel level, Entity entity, String objective, int value) {
        setEntityScoreChecked(level, entity, objective, value);
    }

    public static boolean setEntityScoreChecked(ServerLevel level, Entity entity, String objective, int value) {
        if (entity == null) return false;
        ServerScoreboard sb = level.getScoreboard();
        drainIfActive(sb);
        if (sb instanceof CachedServerScoreboard csb) {
            ScoreSlotTable<ServerScoreboard, ScoreHolder, Objective, Score> cache =
                    ServerRuntimeCaches.forLevel(level).scoreCache();
            cache.ensureValid(sb, csb.mcfjit$getObjectiveGeneration());
            int objIdx = resolveObjectiveSlot(sb, csb, cache, objective);
            if (objIdx < 0 || cache.isObjectiveReadOnlyAt(objIdx)) return false;
            return setEntityScoreDirect(sb, csb, entity,
                    cache.objectiveCacheAt(objIdx), cache.isObjectiveTrackedAt(objIdx), value);
        }
        Objective obj = sb.getObjective(objective);
        if (obj == null || obj.getCriteria().isReadOnly()) return false;
        sb.getOrCreatePlayerScore(entity, obj).set(value);
        return true;
    }

    public static void ensureEntityScorePresent(ServerLevel level, Entity entity, String objective) {
        if (entity == null) return;
        ServerScoreboard sb = level.getScoreboard();
        drainIfActive(sb);
        Objective obj = getObjectiveCached(level, sb, objective);
        if (obj == null) return;
        if (sb.getPlayerScoreInfo(entity, obj) == null) {
            sb.getOrCreatePlayerScore(entity, obj, false);
        }
    }

    public static int resetEntityScore(ServerLevel level, Entity entity, String objective) {
        if (entity == null) return 0;
        ServerScoreboard sb = level.getScoreboard();
        drainIfActive(sb);
        Objective obj = getObjectiveCached(level, sb, objective);
        if (obj == null) return 0;
        sb.resetSinglePlayerScore(entity, obj);
        return 1;
    }

    public static int enableNamedTrigger(ServerLevel level, String holder, String objective) {
        ServerScoreboard sb = level.getScoreboard();
        drainIfActive(sb);
        Objective obj = getObjectiveCached(level, sb, objective);
        if (obj == null || obj.getCriteria() != ObjectiveCriteria.TRIGGER) return 0;
        ScoreAccess acc = sb.getOrCreatePlayerScore(ServerRuntimeCaches.forLevel(level).holderForName(holder), obj);
        if (acc.locked()) {
            acc.unlock();
            return 1;
        }
        return 0;
    }

    public static int enableEntityTrigger(ServerLevel level, Entity entity, String objective) {
        if (entity == null) return 0;
        ServerScoreboard sb = level.getScoreboard();
        drainIfActive(sb);
        Objective obj = getObjectiveCached(level, sb, objective);
        if (obj == null || obj.getCriteria() != ObjectiveCriteria.TRIGGER) return 0;
        ScoreAccess acc = sb.getOrCreatePlayerScore(entity, obj);
        if (acc.locked()) {
            acc.unlock();
            return 1;
        }
        return 0;
    }

    // ---- Direct-linked static ObjectiveRef slot entrypoints (zero ScoreSlotTable objective hash!) ----

    private static ObjectiveBinding resolveObjectiveBinding(
            ServerScoreboard sb,
            CachedServerScoreboard csb,
            LinkedObjectiveSlot slot,
            long objGen
    ) {
        ObjectiveBinding b = slot.binding;
        if (b != null && b.board == sb && b.objGen == objGen) {
            return b;
        }
        Objective obj = sb.getObjective(slot.objectiveName);
        ObjectiveBinding next = (obj == null)
                ? new ObjectiveBinding(sb, objGen, null, false, false)
                : new ObjectiveBinding(sb, objGen, obj, csb.mcfjit$isTracked(obj), obj.getCriteria().isReadOnly());
        slot.binding = next;
        return next;
    }

    @Nullable
    private static String unwrapObjectiveSlotName(Object objSlotObj) {
        if (objSlotObj instanceof LinkedObjectiveSlot slot) return slot.objectiveName;
        if (objSlotObj instanceof ObjectiveRef ref) return ref.objective();
        return (objSlotObj instanceof String s) ? s : null;
    }

    private static long addEntityScoreDirect(
            ServerScoreboard sb,
            CachedServerScoreboard csb,
            Entity entity,
            Objective obj,
            boolean tracked,
            int delta
    ) {
        TrackablePlayerScores ps = resolveEntityPlayerScoresDrained(sb, csb, entity);
        if (ps != null) {
            Score s = ps.mcfjit$getScores().get(obj);
            if (s != null) {
                int next = s.value() + delta;
                writeExistingScoreDirect(csb, entity, obj, tracked, s, next);
                return (1L << 32) | (next & 0xFFFFFFFFL);
            }
        }
        ScoreAccess acc = sb.getOrCreatePlayerScore(entity, obj);
        int next = acc.get() + delta;
        acc.set(next);
        if (ps == null && entity instanceof CachedScoreEntity cse) {
            TrackablePlayerScores created = csb.mcfjit$lookupPlayerScores(entity.getScoreboardName());
            if (created != null) {
                if (created.mcfjit$getOwner() == null) {
                    created.mcfjit$setOwner(sb);
                }
                cse.mcfjit$setCachedScores(created);
            }
        }
        return (1L << 32) | (next & 0xFFFFFFFFL);
    }

    public static int getEntityScoreSlot(ServerLevel level, Entity entity, Object objSlotObj) {
        if (entity == null || objSlotObj == null) return 0;
        if (objSlotObj instanceof LinkedObjectiveSlot slot) {
            ServerScoreboard sb = level.getScoreboard();
            drainIfActive(sb);
            if (sb instanceof CachedServerScoreboard csb) {
                TrackablePlayerScores ps = resolveEntityPlayerScoresDrained(sb, csb, entity);
                if (ps == null) return 0;
                ObjectiveBinding ob = resolveObjectiveBinding(sb, csb, slot, csb.mcfjit$getObjectiveGeneration());
                if (ob.obj == null) return 0;
                Score s = ps.mcfjit$getScores().get(ob.obj);
                return s == null ? 0 : s.value();
            }
            return getEntityScore(level, entity, slot.objectiveName);
        }
        String obj = unwrapObjectiveSlotName(objSlotObj);
        return obj == null ? 0 : getEntityScore(level, entity, obj);
    }

    public static boolean hasEntityScoreSlot(ServerLevel level, Entity entity, Object objSlotObj) {
        if (entity == null || objSlotObj == null) return false;
        if (objSlotObj instanceof LinkedObjectiveSlot slot) {
            ServerScoreboard sb = level.getScoreboard();
            drainIfActive(sb);
            if (sb instanceof CachedServerScoreboard csb) {
                TrackablePlayerScores ps = resolveEntityPlayerScoresDrained(sb, csb, entity);
                if (ps == null) return false;
                ObjectiveBinding ob = resolveObjectiveBinding(sb, csb, slot, csb.mcfjit$getObjectiveGeneration());
                return ob.obj != null && ps.mcfjit$getScores().get(ob.obj) != null;
            }
            return hasEntityScore(level, entity, slot.objectiveName);
        }
        String obj = unwrapObjectiveSlotName(objSlotObj);
        return obj != null && hasEntityScore(level, entity, obj);
    }

    public static void setEntityScoreSlot(ServerLevel level, Entity entity, Object objSlotObj, int value) {
        setEntityScoreCheckedSlot(level, entity, objSlotObj, value);
    }

    public static boolean setEntityScoreCheckedSlot(ServerLevel level, Entity entity, Object objSlotObj, int value) {
        if (entity == null || objSlotObj == null) return false;
        if (objSlotObj instanceof LinkedObjectiveSlot slot) {
            ServerScoreboard sb = level.getScoreboard();
            drainIfActive(sb);
            if (sb instanceof CachedServerScoreboard csb) {
                ObjectiveBinding ob = resolveObjectiveBinding(sb, csb, slot, csb.mcfjit$getObjectiveGeneration());
                if (ob.obj == null || ob.readOnly) return false;
                return setEntityScoreDirect(sb, csb, entity, ob.obj, ob.tracked, value);
            }
            return setEntityScoreChecked(level, entity, slot.objectiveName, value);
        }
        String obj = unwrapObjectiveSlotName(objSlotObj);
        return obj != null && setEntityScoreChecked(level, entity, obj, value);
    }

    public static void addEntityScoreSlot(ServerLevel level, Entity entity, Object objSlotObj, int delta) {
        addEntityScoreCheckedSlot(level, entity, objSlotObj, delta);
    }

    public static long addEntityScoreCheckedSlot(ServerLevel level, Entity entity, Object objSlotObj, int delta) {
        if (entity == null || objSlotObj == null) return 0L;
        if (objSlotObj instanceof LinkedObjectiveSlot slot) {
            ServerScoreboard sb = level.getScoreboard();
            drainIfActive(sb);
            if (sb instanceof CachedServerScoreboard csb) {
                ObjectiveBinding ob = resolveObjectiveBinding(sb, csb, slot, csb.mcfjit$getObjectiveGeneration());
                if (ob.obj == null || ob.readOnly) return 0L;
                return addEntityScoreDirect(sb, csb, entity, ob.obj, ob.tracked, delta);
            }
            Objective obj = sb.getObjective(slot.objectiveName);
            if (obj == null || obj.getCriteria().isReadOnly()) return 0L;
            ScoreAccess acc = sb.getOrCreatePlayerScore(entity, obj);
            int next = acc.get() + delta;
            acc.set(next);
            return (1L << 32) | (next & 0xFFFFFFFFL);
        }
        String objName = unwrapObjectiveSlotName(objSlotObj);
        if (objName == null) return 0L;
        ServerScoreboard sb = level.getScoreboard();
        drainIfActive(sb);
        if (sb instanceof CachedServerScoreboard csb) {
            ScoreSlotTable<ServerScoreboard, ScoreHolder, Objective, Score> cache =
                    ServerRuntimeCaches.forLevel(level).scoreCache();
            cache.ensureValid(sb, csb.mcfjit$getObjectiveGeneration());
            int objIdx = resolveObjectiveSlot(sb, csb, cache, objName);
            if (objIdx < 0 || cache.isObjectiveReadOnlyAt(objIdx)) return 0L;
            return addEntityScoreDirect(sb, csb, entity,
                    cache.objectiveCacheAt(objIdx), cache.isObjectiveTrackedAt(objIdx), delta);
        }
        Objective obj = sb.getObjective(objName);
        if (obj == null || obj.getCriteria().isReadOnly()) return 0L;
        ScoreAccess acc = sb.getOrCreatePlayerScore(entity, obj);
        int next = acc.get() + delta;
        acc.set(next);
        return (1L << 32) | (next & 0xFFFFFFFFL);
    }

    public static void ensureEntityScorePresentSlot(ServerLevel level, Entity entity, Object objSlotObj) {
        if (entity == null || objSlotObj == null) return;
        if (objSlotObj instanceof LinkedObjectiveSlot slot) {
            ServerScoreboard sb = level.getScoreboard();
            drainIfActive(sb);
            if (sb instanceof CachedServerScoreboard csb) {
                ObjectiveBinding ob = resolveObjectiveBinding(sb, csb, slot, csb.mcfjit$getObjectiveGeneration());
                if (ob.obj == null) return;
                TrackablePlayerScores ps = resolveEntityPlayerScoresDrained(sb, csb, entity);
                if (ps != null && ps.mcfjit$getScores().get(ob.obj) != null) return;
                sb.getOrCreatePlayerScore(entity, ob.obj, false);
                if (ps == null && entity instanceof CachedScoreEntity cse) {
                    TrackablePlayerScores created = csb.mcfjit$lookupPlayerScores(entity.getScoreboardName());
                    if (created != null) {
                        if (created.mcfjit$getOwner() == null) {
                            created.mcfjit$setOwner(sb);
                        }
                        cse.mcfjit$setCachedScores(created);
                    }
                }
                return;
            }
            ensureEntityScorePresent(level, entity, slot.objectiveName);
            return;
        }
        String obj = unwrapObjectiveSlotName(objSlotObj);
        if (obj != null) ensureEntityScorePresent(level, entity, obj);
    }

    public static int resetEntityScoreSlot(ServerLevel level, Entity entity, Object objSlotObj) {
        if (entity == null || objSlotObj == null) return 0;
        if (objSlotObj instanceof LinkedObjectiveSlot slot) {
            ServerScoreboard sb = level.getScoreboard();
            drainIfActive(sb);
            if (sb instanceof CachedServerScoreboard csb) {
                ObjectiveBinding ob = resolveObjectiveBinding(sb, csb, slot, csb.mcfjit$getObjectiveGeneration());
                if (ob.obj == null) return 0;
                sb.resetSinglePlayerScore(entity, ob.obj);
                return 1;
            }
            return resetEntityScore(level, entity, slot.objectiveName);
        }
        String obj = unwrapObjectiveSlotName(objSlotObj);
        return obj == null ? 0 : resetEntityScore(level, entity, obj);
    }

    public static int enableEntityTriggerSlot(ServerLevel level, Entity entity, Object objSlotObj) {
        if (entity == null || objSlotObj == null) return 0;
        if (objSlotObj instanceof LinkedObjectiveSlot slot) {
            ServerScoreboard sb = level.getScoreboard();
            drainIfActive(sb);
            if (sb instanceof CachedServerScoreboard csb) {
                ObjectiveBinding ob = resolveObjectiveBinding(sb, csb, slot, csb.mcfjit$getObjectiveGeneration());
                if (ob.obj == null || ob.obj.getCriteria() != ObjectiveCriteria.TRIGGER) return 0;
                ScoreAccess acc = sb.getOrCreatePlayerScore(entity, ob.obj);
                if (acc.locked()) {
                    acc.unlock();
                    return 1;
                }
                return 0;
            }
            return enableEntityTrigger(level, entity, slot.objectiveName);
        }
        String obj = unwrapObjectiveSlotName(objSlotObj);
        return obj == null ? 0 : enableEntityTrigger(level, entity, obj);
    }

    @SuppressWarnings("unchecked")
    public static boolean hasSelectedScoreSlot(
            ServerLevel level,
            Entity exec,
            double x, double y, double z,
            Object selectorPlanObj,
            Object objSlotObj
    ) {
        if (level == null || objSlotObj == null
                || !(selectorPlanObj instanceof SelectorRuntimeOps.CompiledSelector
                    || selectorPlanObj instanceof SelectorPlan)) {
            return false;
        }
        List<Entity> entities = SelectorRuntimeOps.selectEntities(level, exec, x, y, z, selectorPlanObj, false);
        if (entities.size() != 1) return false;
        return hasEntityScoreSlot(level, entities.get(0), objSlotObj);
    }

    @SuppressWarnings("unchecked")
    public static int getSelectedScoreSlot(
            ServerLevel level,
            Entity exec,
            double x, double y, double z,
            Object selectorPlanObj,
            Object objSlotObj
    ) {
        if (level == null || objSlotObj == null
                || !(selectorPlanObj instanceof SelectorRuntimeOps.CompiledSelector
                    || selectorPlanObj instanceof SelectorPlan)) {
            return 0;
        }
        List<Entity> entities = SelectorRuntimeOps.selectEntities(level, exec, x, y, z, selectorPlanObj, false);
        if (entities.size() != 1) return 0;
        return getEntityScoreSlot(level, entities.get(0), objSlotObj);
    }

    public static boolean isObjectiveWritableSlot(ServerLevel level, Object objSlotObj) {
        if (level == null || objSlotObj == null) return false;
        if (objSlotObj instanceof LinkedObjectiveSlot slot) {
            ServerScoreboard sb = level.getScoreboard();
            if (sb instanceof CachedServerScoreboard csb) {
                ObjectiveBinding ob = resolveObjectiveBinding(sb, csb, slot, csb.mcfjit$getObjectiveGeneration());
                return ob.obj != null && !ob.readOnly;
            }
            return isObjectiveWritable(level, slot.objectiveName);
        }
        String obj = unwrapObjectiveSlotName(objSlotObj);
        return obj != null && isObjectiveWritable(level, obj);
    }

    private static long readHolderScorePackedSlot(
            ServerLevel level,
            ServerScoreboard sb,
            Entity exec,
            double x, double y, double z,
            Object holderObj,
            Object objSlotObj
    ) {
        if (objSlotObj instanceof LinkedObjectiveSlot slot && sb instanceof CachedServerScoreboard csb) {
            ObjectiveBinding ob = resolveObjectiveBinding(sb, csb, slot, csb.mcfjit$getObjectiveGeneration());
            if (ob.obj == null) return SCORE_LOOKUP_INVALID;
            if (holderObj instanceof com.mcfjit.ir.model.ScoreHolder.SelfEntity) {
                if (exec == null) return SCORE_LOOKUP_INVALID;
                TrackablePlayerScores ps = resolveEntityPlayerScoresDrained(sb, csb, exec);
                if (ps == null) return SCORE_LOOKUP_ABSENT;
                Score s = ps.mcfjit$getScores().get(ob.obj);
                return s == null ? SCORE_LOOKUP_ABSENT : ((1L << 32) | (s.value() & 0xFFFFFFFFL));
            }
            if (holderObj instanceof SelectorRuntimeOps.LinkedSelectedScoreHolder linked) {
                List<Entity> found = SelectorRuntimeOps.selectEntitiesCompiled(level, exec, x, y, z, linked.compiled(), false);
                if (found.size() != 1) return SCORE_LOOKUP_INVALID;
                TrackablePlayerScores ps = resolveEntityPlayerScoresDrained(sb, csb, found.get(0));
                if (ps == null) return SCORE_LOOKUP_ABSENT;
                Score s = ps.mcfjit$getScores().get(ob.obj);
                return s == null ? SCORE_LOOKUP_ABSENT : ((1L << 32) | (s.value() & 0xFFFFFFFFL));
            }
            if (holderObj instanceof com.mcfjit.ir.model.ScoreHolder.Selected sel) {
                List<Entity> found = SelectorRuntimeOps.selectEntitiesTyped(level, exec, x, y, z, sel.selector(), false);
                if (found.size() != 1) return SCORE_LOOKUP_INVALID;
                TrackablePlayerScores ps = resolveEntityPlayerScoresDrained(sb, csb, found.get(0));
                if (ps == null) return SCORE_LOOKUP_ABSENT;
                Score s = ps.mcfjit$getScores().get(ob.obj);
                return s == null ? SCORE_LOOKUP_ABSENT : ((1L << 32) | (s.value() & 0xFFFFFFFFL));
            }
            if (holderObj instanceof com.mcfjit.ir.model.ScoreHolder.Named n) {
                if (n.isWildcard()) return SCORE_LOOKUP_INVALID;
                ServerRuntimeCaches caches = ServerRuntimeCaches.forLevel(level);
                ScoreSlotTable<ServerScoreboard, ScoreHolder, Objective, Score> cache = caches.scoreCache();
                cache.ensureValid(sb, ob.objGen);
                String holder = n.name();
                long absentEpoch = holder.length() != 36 ? csb.mcfjit$getNonUuidScoreInsertEpoch() : 0L;
                int idx = absentEpoch != 0L
                        ? cache.findSlotWithAbsent(holder, slot.objectiveName, absentEpoch)
                        : cache.findSlot(holder, slot.objectiveName);
                if (idx == ScoreSlotTable.SLOT_ABSENT) {
                    return SCORE_LOOKUP_ABSENT;
                }
                if (idx >= 0) {
                    Score s = cache.scoreAt(idx);
                    if (s instanceof TrackableScore ts && ts.mcfjit$isRemoved()) {
                        cache.invalidateSlotAt(idx);
                    } else {
                        return (1L << 32) | (s.value() & 0xFFFFFFFFL);
                    }
                }
                TrackablePlayerScores ps = csb.mcfjit$lookupPlayerScores(holder);
                Score score = ps == null ? null : ps.mcfjit$getScores().get(ob.obj);
                if (score == null) {
                    if (absentEpoch != 0L) {
                        cache.putAbsent(holder, slot.objectiveName, absentEpoch);
                    }
                    return SCORE_LOOKUP_ABSENT;
                }
                cache.put(holder, slot.objectiveName, caches.holderForName(holder), ob.obj, score, ob.tracked, ob.readOnly);
                return (1L << 32) | (score.value() & 0xFFFFFFFFL);
            }
            return SCORE_LOOKUP_INVALID;
        }
        String objName = unwrapObjectiveSlotName(objSlotObj);
        if (objName == null) return SCORE_LOOKUP_INVALID;
        return readHolderScorePacked(level, sb, ServerRuntimeCaches.forLevel(level), exec, x, y, z, holderObj, objName);
    }

    public static int checkScoreMatchesSlot(
            ServerLevel level,
            Entity exec,
            double x, double y, double z,
            Object holderObj,
            Object objSlotObj,
            Object rangeObj
    ) {
        if (level == null || holderObj == null
                || objSlotObj == null || !(rangeObj instanceof ScoreRange range)) {
            return -1;
        }
        ServerScoreboard sb = level.getScoreboard();
        drainIfActive(sb);
        long packed = readHolderScorePackedSlot(level, sb, exec, x, y, z, holderObj, objSlotObj);
        if (packed == SCORE_LOOKUP_INVALID) return -1;
        if (packed == SCORE_LOOKUP_ABSENT) return 0;
        return range.matches((int) packed) ? 1 : 0;
    }

    public static int checkScoreCompareSlot(
            ServerLevel level,
            Entity exec,
            double x, double y, double z,
            Object lHolderObj,
            Object lObjSlotObj,
            int cmpOrd,
            Object rHolderObj,
            Object rObjSlotObj
    ) {
        if (level == null
                || lHolderObj == null || lObjSlotObj == null
                || rHolderObj == null || rObjSlotObj == null
                || cmpOrd < 0 || cmpOrd >= COMPARE_OP_VALUES.length) {
            return -1;
        }
        ServerScoreboard sb = level.getScoreboard();
        drainIfActive(sb);
        long lPacked = readHolderScorePackedSlot(level, sb, exec, x, y, z, lHolderObj, lObjSlotObj);
        if (lPacked == SCORE_LOOKUP_INVALID) return -1;
        long rPacked = readHolderScorePackedSlot(level, sb, exec, x, y, z, rHolderObj, rObjSlotObj);
        if (rPacked == SCORE_LOOKUP_INVALID) return -1;
        if (lPacked == SCORE_LOOKUP_ABSENT || rPacked == SCORE_LOOKUP_ABSENT) return 0;
        int lv = (int) lPacked;
        int rv = (int) rPacked;
        boolean ok = switch (COMPARE_OP_VALUES[cmpOrd]) {
            case EQ -> lv == rv;
            case LT -> lv < rv;
            case LE -> lv <= rv;
            case GT -> lv > rv;
            case GE -> lv >= rv;
        };
        return ok ? 1 : 0;
    }

    @SuppressWarnings("unchecked")
    public static boolean hasSelectedScore(
            ServerLevel level,
            Entity exec,
            double x, double y, double z,
            Object selectorPlanObj,
            String objective
    ) {
        if (level == null
                || !(selectorPlanObj instanceof SelectorRuntimeOps.CompiledSelector
                    || selectorPlanObj instanceof SelectorPlan)
                || objective == null) {
            return false;
        }
        List<Entity> entities = SelectorRuntimeOps.selectEntities(level, exec, x, y, z, selectorPlanObj, false);
        if (entities.size() != 1) {
            return false;
        }
        return hasEntityScore(level, entities.get(0), objective);
    }

    @SuppressWarnings("unchecked")
    public static int getSelectedScore(
            ServerLevel level,
            Entity exec,
            double x, double y, double z,
            Object selectorPlanObj,
            String objective
    ) {
        if (level == null
                || !(selectorPlanObj instanceof SelectorRuntimeOps.CompiledSelector
                    || selectorPlanObj instanceof SelectorPlan)
                || objective == null) {
            return 0;
        }
        List<Entity> entities = SelectorRuntimeOps.selectEntities(level, exec, x, y, z, selectorPlanObj, false);
        if (entities.size() != 1) {
            return 0;
        }
        return getEntityScore(level, entities.get(0), objective);
    }

    private static long readHolderScorePacked(
            ServerLevel level,
            ServerScoreboard sb,
            ServerRuntimeCaches caches,
            Entity exec,
            double x, double y, double z,
            Object holderObj,
            String objective
    ) {
        if (holderObj instanceof com.mcfjit.ir.model.ScoreHolder.Named n) {
            if (n.isWildcard()) return SCORE_LOOKUP_INVALID;
            String holder = n.name();
            if (sb instanceof CachedServerScoreboard csb) {
                ScoreSlotTable<ServerScoreboard, ScoreHolder, Objective, Score> cache = caches.scoreCache();
                cache.ensureValid(sb, csb.mcfjit$getObjectiveGeneration());
                long absentEpoch = holder.length() != 36 ? csb.mcfjit$getNonUuidScoreInsertEpoch() : 0L;
                int idx = absentEpoch != 0L
                        ? cache.findSlotWithAbsent(holder, objective, absentEpoch)
                        : cache.findSlot(holder, objective);
                if (idx == ScoreSlotTable.SLOT_ABSENT) {
                    return SCORE_LOOKUP_ABSENT;
                }
                if (idx >= 0) {
                    Score s = cache.scoreAt(idx);
                    if (s instanceof TrackableScore ts && ts.mcfjit$isRemoved()) {
                        cache.invalidateSlotAt(idx);
                    } else {
                        return (1L << 32) | (s.value() & 0xFFFFFFFFL);
                    }
                }
                int objIdx = resolveObjectiveSlot(sb, csb, cache, objective);
                if (objIdx < 0) return SCORE_LOOKUP_INVALID;
                Objective obj = cache.objectiveCacheAt(objIdx);
                ScoreHolder sh = caches.holderForName(holder);
                ReadOnlyScoreInfo info = sb.getPlayerScoreInfo(sh, obj);
                if (info == null) {
                    if (absentEpoch != 0L) {
                        cache.putAbsent(holder, objective, absentEpoch);
                    }
                    return SCORE_LOOKUP_ABSENT;
                }
                if (info instanceof Score score) {
                    cache.put(holder, objective, sh, obj, score,
                            cache.isObjectiveTrackedAt(objIdx), cache.isObjectiveReadOnlyAt(objIdx));
                }
                return (1L << 32) | (info.value() & 0xFFFFFFFFL);
            }
            Objective obj = sb.getObjective(objective);
            if (obj == null) return SCORE_LOOKUP_INVALID;
            ReadOnlyScoreInfo info = sb.getPlayerScoreInfo(caches.holderForName(holder), obj);
            return info == null ? SCORE_LOOKUP_ABSENT : ((1L << 32) | (info.value() & 0xFFFFFFFFL));
        }

        Entity entity = null;
        if (holderObj instanceof com.mcfjit.ir.model.ScoreHolder.SelfEntity) {
            entity = exec;
        } else if (holderObj instanceof SelectorRuntimeOps.LinkedSelectedScoreHolder linked) {
            List<Entity> found = SelectorRuntimeOps.selectEntitiesCompiled(level, exec, x, y, z, linked.compiled(), false);
            entity = found.size() == 1 ? found.get(0) : null;
        } else if (holderObj instanceof com.mcfjit.ir.model.ScoreHolder.Selected sel) {
            List<Entity> found = SelectorRuntimeOps.selectEntitiesTyped(level, exec, x, y, z, sel.selector(), false);
            entity = found.size() == 1 ? found.get(0) : null;
        }
        if (entity == null) return SCORE_LOOKUP_INVALID;

        if (sb instanceof CachedServerScoreboard csb) {
            ScoreSlotTable<ServerScoreboard, ScoreHolder, Objective, Score> cache = caches.scoreCache();
            cache.ensureValid(sb, csb.mcfjit$getObjectiveGeneration());
            int objIdx = resolveObjectiveSlot(sb, csb, cache, objective);
            if (objIdx < 0) return SCORE_LOOKUP_INVALID;
            TrackablePlayerScores ps = resolveEntityPlayerScores(sb, csb, entity);
            if (ps == null) return SCORE_LOOKUP_ABSENT;
            Score s = ps.mcfjit$getScores().get(cache.objectiveCacheAt(objIdx));
            return s == null ? SCORE_LOOKUP_ABSENT : ((1L << 32) | (s.value() & 0xFFFFFFFFL));
        }
        Objective obj = sb.getObjective(objective);
        if (obj == null) return SCORE_LOOKUP_INVALID;
        ReadOnlyScoreInfo info = sb.getPlayerScoreInfo(entity, obj);
        return info == null ? SCORE_LOOKUP_ABSENT : ((1L << 32) | (info.value() & 0xFFFFFFFFL));
    }

    public static int checkScoreMatches(
            ServerLevel level,
            Entity exec,
            double x, double y, double z,
            Object holderObj,
            String objective,
            Object rangeObj
    ) {
        if (level == null || holderObj == null
                || objective == null || !(rangeObj instanceof ScoreRange range)) {
            return -1;
        }
        ServerScoreboard sb = level.getScoreboard();
        drainIfActive(sb);
        ServerRuntimeCaches caches = ServerRuntimeCaches.forLevel(level);
        long packed = readHolderScorePacked(level, sb, caches, exec, x, y, z, holderObj, objective);
        if (packed == SCORE_LOOKUP_INVALID) return -1;
        if (packed == SCORE_LOOKUP_ABSENT) return 0;
        return range.matches((int) packed) ? 1 : 0;
    }

    public static int checkScoreCompare(
            ServerLevel level,
            Entity exec,
            double x, double y, double z,
            Object lHolderObj,
            String lObjName,
            int cmpOrd,
            Object rHolderObj,
            String rObjName
    ) {
        if (level == null
                || lHolderObj == null || lObjName == null
                || rHolderObj == null || rObjName == null
                || cmpOrd < 0 || cmpOrd >= COMPARE_OP_VALUES.length) {
            return -1;
        }
        ServerScoreboard sb = level.getScoreboard();
        drainIfActive(sb);
        ServerRuntimeCaches caches = ServerRuntimeCaches.forLevel(level);
        long lPacked = readHolderScorePacked(level, sb, caches, exec, x, y, z, lHolderObj, lObjName);
        if (lPacked == SCORE_LOOKUP_INVALID) return -1;
        long rPacked = readHolderScorePacked(level, sb, caches, exec, x, y, z, rHolderObj, rObjName);
        if (rPacked == SCORE_LOOKUP_INVALID) return -1;
        if (lPacked == SCORE_LOOKUP_ABSENT || rPacked == SCORE_LOOKUP_ABSENT) return 0;
        int lv = (int) lPacked;
        int rv = (int) rPacked;
        boolean ok = switch (COMPARE_OP_VALUES[cmpOrd]) {
            case EQ -> lv == rv;
            case LT -> lv < rv;
            case LE -> lv <= rv;
            case GT -> lv > rv;
            case GE -> lv >= rv;
        };
        return ok ? 1 : 0;
    }

    private static List<ScoreHolder> resolveCompiledScoreHolders(
            SelectorRuntimeOps.CompiledSelector cs,
            ServerLevel level,
            Entity exec,
            double x, double y, double z
    ) {
        List<Entity> ents = SelectorRuntimeOps.selectEntitiesCompiled(level, exec, x, y, z, cs, true);
        if (ents.isEmpty()) return List.of();
        List<ScoreHolder> out = new ArrayList<>(ents.size());
        out.addAll(ents);
        return out;
    }

    private static boolean isLoopInvariantRhs(Expr rhs) {
        if (rhs == null) return true;
        return switch (rhs) {
            case Expr.Const ignored -> true;
            case Expr.MacroArg ignored -> true;
            case Expr.Load ld -> !(ld.loc() instanceof StateLoc.Score) && ld.loc().readEffect().isSideEffectFree();
            default -> false;
        };
    }

    private static int evalRhsInt(
            Expr rhs,
            ServerLevel level,
            Entity exec,
            double x, double y, double z,
            Object[] macroArgs,
            List<String> paramNames
    ) {
        if (rhs instanceof Expr.Const c) {
            return NbtRuntimeOps.toInt(c.value());
        }
        return NbtRuntimeOps.toInt(NbtRuntimeOps.evalExpr(rhs, level, exec, x, y, z, macroArgs, paramNames));
    }

    private static final Object SINGLE_HOLDER_EMPTY = new Object();

    private static boolean ensureLinkedObjectiveCached(
            ServerScoreboard sb,
            CachedServerScoreboard csb,
            ScoreSlotTable<ServerScoreboard, ScoreHolder, Objective, Score> cache,
            SelectorRuntimeOps.LinkedScoreSlot linked,
            long objGen,
            String objName
    ) {
        if (linked.cachedObjGen == objGen && linked.cachedBoard == sb) {
            return !linked.cachedAbsent;
        }
        cache.ensureValid(sb, objGen);
        int objIdx = resolveObjectiveSlot(sb, csb, cache, objName);
        linked.cachedObjGen = -1L;
        linked.cachedBoard = sb;
        if (objIdx < 0) {
            linked.cachedObj = null;
            linked.cachedTracked = false;
            linked.cachedReadOnly = false;
            linked.cachedAbsent = true;
            linked.cachedObjGen = objGen;
            return false;
        }
        linked.cachedObj = cache.objectiveCacheAt(objIdx);
        linked.cachedTracked = cache.isObjectiveTrackedAt(objIdx);
        linked.cachedReadOnly = cache.isObjectiveReadOnlyAt(objIdx);
        linked.cachedAbsent = false;
        linked.cachedObjGen = objGen;
        return true;
    }

    @Nullable
    private static Object tryResolveGuaranteedSingleHolder(
            com.mcfjit.ir.model.ScoreHolder holder,
            @Nullable SelectorRuntimeOps.CompiledSelector compiledSel,
            ServerLevel level,
            Entity exec,
            double x, double y, double z
    ) {
        if (compiledSel != null) {
            if (compiledSel.effectiveLimit == 1 || compiledSel.plan.base() == SelectorPlan.SelectorBase.SELF) {
                Entity e = SelectorRuntimeOps.selectSingleEntityCompiled(level, exec, x, y, z, compiledSel);
                return e != null ? e : SINGLE_HOLDER_EMPTY;
            }
            return null;
        }
        if (holder instanceof com.mcfjit.ir.model.ScoreHolder.SelfEntity) {
            return exec != null ? exec : SINGLE_HOLDER_EMPTY;
        }
        if (holder instanceof com.mcfjit.ir.model.ScoreHolder.Named n) {
            if ("*".equals(n.name())) return null;
            return ServerRuntimeCaches.forLevel(level).holderForName(n.name());
        }
        if (holder instanceof com.mcfjit.ir.model.ScoreHolder.Selected sel
                && (sel.selector().isSingleEntity() || sel.selector().base() == SelectorPlan.SelectorBase.SELF)) {
            Entity e = SelectorRuntimeOps.selectSingleEntity(level, exec, x, y, z, sel.selector());
            return e != null ? e : SINGLE_HOLDER_EMPTY;
        }
        return null;
    }

    private static Score resolveExistingScoreDrainedFast(
            ServerScoreboard sb,
            CachedServerScoreboard csb,
            ScoreSlotTable<ServerScoreboard, ScoreHolder, Objective, Score> cache,
            ScoreHolder holder,
            String objName,
            Objective obj,
            boolean objTracked,
            boolean objReadOnly
    ) {
        if (holder instanceof Entity ent) {
            TrackablePlayerScores ps = resolveEntityPlayerScoresDrained(sb, csb, ent);
            return ps == null ? null : ps.mcfjit$getScores().get(obj);
        }
        String holderName = holder.getScoreboardName();
        long absentEpoch = holderName.length() != 36 ? csb.mcfjit$getNonUuidScoreInsertEpoch() : 0L;
        int idx = absentEpoch != 0L
                ? cache.findSlotWithAbsent(holderName, objName, absentEpoch)
                : cache.findSlot(holderName, objName);
        if (idx == ScoreSlotTable.SLOT_ABSENT) {
            return null;
        }
        if (idx >= 0) {
            Score s = cache.scoreAt(idx);
            if (s instanceof TrackableScore ts && ts.mcfjit$isRemoved()) {
                cache.invalidateSlotAt(idx);
            } else {
                return s;
            }
        }
        TrackablePlayerScores ps = csb.mcfjit$lookupPlayerScores(holderName);
        if (ps == null) {
            if (absentEpoch != 0L) {
                cache.putAbsent(holderName, objName, absentEpoch);
            }
            return null;
        }
        Score s = ps.mcfjit$getScores().get(obj);
        if (s != null) {
            cache.put(holderName, objName, holder, obj, s, objTracked, objReadOnly);
        } else if (absentEpoch != 0L) {
            cache.putAbsent(holderName, objName, absentEpoch);
        }
        return s;
    }

    private static void executeSingleScorePairOp(
            JitExecState state,
            ServerScoreboard sb,
            @Nullable CachedServerScoreboard csb,
            @Nullable ScoreSlotTable<ServerScoreboard, ScoreHolder, Objective, Score> cache,
            ScoreHolder dstH,
            String dstObjName,
            Objective obj,
            boolean objTracked,
            ScoreHolder srcH,
            String rhsObjName,
            Objective rhsObj,
            boolean rhsTracked,
            boolean rhsReadOnly,
            ScoreArithKind kind
    ) {
        // Ultra-fast @s OP @s entity path: ONE TrackablePlayerScores lookup for BOTH objectives!
        if (csb != null && dstH == srcH && dstH instanceof Entity ent) {
            TrackablePlayerScores ps = resolveEntityPlayerScoresDrained(sb, csb, ent);
            if (ps != null) {
                var scoresMap = ps.mcfjit$getScores();
                Score dstScore = scoresMap.get(obj);
                Score srcScore = (obj == rhsObj) ? dstScore : scoresMap.get(rhsObj);
                if (dstScore != null && srcScore != null) {
                    int av = dstScore.value();
                    int bv = srcScore.value();
                    final int nextVal;
                    switch (kind) {
                        case ASSIGN -> nextVal = bv;
                        case ADD -> nextVal = av + bv;
                        case SUB -> nextVal = av - bv;
                        case MUL -> nextVal = av * bv;
                        case DIV -> {
                            if (bv == 0) {
                                state.lastSuccess = false;
                                state.lastResult = 0;
                                return;
                            }
                            nextVal = Mth.floorDiv(av, bv);
                        }
                        case MOD -> {
                            if (bv == 0) {
                                state.lastSuccess = false;
                                state.lastResult = 0;
                                return;
                            }
                            nextVal = Mth.positiveModulo(av, bv);
                        }
                        case MIN -> nextVal = Math.min(av, bv);
                        case MAX -> nextVal = Math.max(av, bv);
                        case SWAP -> {
                            writeExistingScoreDirect(csb, ent, obj, objTracked, dstScore, bv);
                            writeExistingScoreDirect(csb, ent, rhsObj, rhsTracked, srcScore, av);
                            state.lastSuccess = true;
                            state.lastResult = dstScore.value();
                            return;
                        }
                        default -> {
                            state.lastSuccess = true;
                            state.lastResult = av;
                            return;
                        }
                    }
                    writeExistingScoreDirect(csb, ent, obj, objTracked, dstScore, nextVal);
                    state.lastSuccess = true;
                    state.lastResult = nextVal;
                    return;
                }
            }
        }

        Score dstScore = csb != null
                ? resolveExistingScoreDrainedFast(sb, csb, cache, dstH, dstObjName, obj, objTracked, false)
                : null;
        ScoreAccess dstAcc = (dstScore == null) ? sb.getOrCreatePlayerScore(dstH, obj) : null;
        if (dstAcc != null && csb != null) {
            if (dstH instanceof Entity ent) {
                getOrCreateEntityPlayerScores(sb, csb, ent);
            } else {
                TrackablePlayerScores createdPs = csb.mcfjit$lookupPlayerScores(dstH.getScoreboardName());
                Score created = createdPs != null ? createdPs.mcfjit$getScores().get(obj) : null;
                if (created != null) {
                    cache.put(dstH.getScoreboardName(), dstObjName, dstH, obj, created, objTracked, false);
                }
            }
        }
        Score srcScore = null;
        if (csb != null) {
            srcScore = (dstH == srcH && obj == rhsObj && dstScore != null)
                    ? dstScore
                    : resolveExistingScoreDrainedFast(sb, csb, cache, srcH, rhsObjName, rhsObj, rhsTracked, rhsReadOnly);
        }
        ScoreAccess srcAcc = (srcScore == null) ? sb.getOrCreatePlayerScore(srcH, rhsObj) : null;
        if (srcAcc != null && csb != null && srcH instanceof Entity ent) {
            getOrCreateEntityPlayerScores(sb, csb, ent);
        }
        int av = dstScore != null ? dstScore.value() : dstAcc.get();
        int bv = srcScore != null ? srcScore.value() : srcAcc.get();
        final int nextVal;
        switch (kind) {
            case ASSIGN -> nextVal = bv;
            case ADD -> nextVal = av + bv;
            case SUB -> nextVal = av - bv;
            case MUL -> nextVal = av * bv;
            case DIV -> {
                if (bv == 0) {
                    state.lastSuccess = false;
                    state.lastResult = 0;
                    return;
                }
                nextVal = Mth.floorDiv(av, bv);
            }
            case MOD -> {
                if (bv == 0) {
                    state.lastSuccess = false;
                    state.lastResult = 0;
                    return;
                }
                nextVal = Mth.positiveModulo(av, bv);
            }
            case MIN -> nextVal = Math.min(av, bv);
            case MAX -> nextVal = Math.max(av, bv);
            case SWAP -> {
                if (dstScore != null) {
                    writeExistingScoreDirect(csb, dstH, obj, objTracked, dstScore, bv);
                } else {
                    dstAcc.set(bv);
                }
                if (srcScore != null) {
                    writeExistingScoreDirect(csb, srcH, rhsObj, rhsTracked, srcScore, av);
                } else {
                    srcAcc.set(av);
                }
                state.lastSuccess = true;
                state.lastResult = dstScore != null ? dstScore.value() : dstAcc.get();
                return;
            }
            default -> {
                state.lastSuccess = true;
                state.lastResult = av;
                return;
            }
        }
        if (dstScore != null) {
            writeExistingScoreDirect(csb, dstH, obj, objTracked, dstScore, nextVal);
        } else {
            dstAcc.set(nextVal);
        }
        state.lastSuccess = true;
        state.lastResult = nextVal;
    }

    @SuppressWarnings("unchecked")
    public static void scoreOpComplex(
            JitExecState state,
            ServerLevel level,
            Entity exec,
            double x, double y, double z,
            Object dstSlotObj,
            int opOrdinal,
            Object rhsExprObj,
            Object[] macroArgs,
            Object paramNamesObj
    ) {
        if (level != null) drainIfActive(level.getScoreboard());
        final ScoreSlot dst;
        final SelectorRuntimeOps.LinkedScoreSlot linkedDstSlot;
        final SelectorRuntimeOps.CompiledSelector dstCompiledSel;
        if (dstSlotObj instanceof SelectorRuntimeOps.LinkedScoreSlot linkedDst) {
            linkedDstSlot = linkedDst;
            dst = linkedDst.raw();
            dstCompiledSel = linkedDst.compiled();
        } else {
            linkedDstSlot = null;
            dst = (ScoreSlot) dstSlotObj;
            dstCompiledSel = null;
        }
        ScoreArithKind kind = SCORE_ARITH_VALUES[opOrdinal];
        final Expr rhs;
        final ScoreSlot rhsScoreSlot;
        final SelectorRuntimeOps.LinkedScoreSlot linkedRhsSlot;
        final SelectorRuntimeOps.CompiledSelector rhsCompiledSel;
        if (rhsExprObj instanceof SelectorRuntimeOps.LinkedScoreLoadExpr linkedRhs) {
            rhs = linkedRhs.raw();
            linkedRhsSlot = linkedRhs.slot();
            rhsScoreSlot = linkedRhsSlot.raw();
            rhsCompiledSel = linkedRhsSlot.compiled();
        } else {
            rhs = (Expr) rhsExprObj;
            linkedRhsSlot = null;
            rhsScoreSlot = (rhs instanceof Expr.Load ld && ld.loc() instanceof StateLoc.Score sr) ? sr.slot() : null;
            rhsCompiledSel = null;
        }
        List<String> paramNames = paramNamesObj instanceof List<?> l ? (List<String>) l : List.of();
        ServerScoreboard sb = level.getScoreboard();
        String dstObjName = resolveSlotObjective(dst, macroArgs, paramNames);
        if (dstObjName == null) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        CachedServerScoreboard csb = (sb instanceof CachedServerScoreboard c) ? c : null;
        ScoreSlotTable<ServerScoreboard, ScoreHolder, Objective, Score> cache =
                csb != null ? ServerRuntimeCaches.forLevel(level).scoreCache() : null;
        final long objGen = csb != null ? csb.mcfjit$getObjectiveGeneration() : 0L;
        final Objective obj;
        final boolean objTracked;
        final boolean objReadOnly;
        if (csb != null) {
            if (linkedDstSlot != null && dst.objectiveParamName() == null) {
                if (!ensureLinkedObjectiveCached(sb, csb, cache, linkedDstSlot, objGen, dstObjName)) {
                    state.lastSuccess = false;
                    state.lastResult = 0;
                    return;
                }
                obj = linkedDstSlot.cachedObj;
                objTracked = linkedDstSlot.cachedTracked;
                objReadOnly = linkedDstSlot.cachedReadOnly;
                cache.ensureValid(sb, objGen);
            } else {
                cache.ensureValid(sb, objGen);
                int objIdx = resolveObjectiveSlot(sb, csb, cache, dstObjName);
                if (objIdx < 0) {
                    state.lastSuccess = false;
                    state.lastResult = 0;
                    return;
                }
                obj = cache.objectiveCacheAt(objIdx);
                objTracked = cache.isObjectiveTrackedAt(objIdx);
                objReadOnly = cache.isObjectiveReadOnlyAt(objIdx);
            }
        } else {
            obj = sb.getObjective(dstObjName);
            if (obj == null) {
                state.lastSuccess = false;
                state.lastResult = 0;
                return;
            }
            objTracked = false;
            objReadOnly = obj.getCriteria().isReadOnly();
        }

        Object singleDstObj = tryResolveGuaranteedSingleHolder(dst.holder(), dstCompiledSel, level, exec, x, y, z);
        if (singleDstObj == SINGLE_HOLDER_EMPTY) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        ScoreHolder singleDst = singleDstObj instanceof ScoreHolder sh ? sh : null;
        List<ScoreHolder> dstHolders = null;
        if (singleDst == null) {
            if (dstCompiledSel != null) {
                List<Entity> ents = SelectorRuntimeOps.selectEntitiesCompiled(level, exec, x, y, z, dstCompiledSel, true);
                dstHolders = ents.isEmpty() ? List.of() : (List<ScoreHolder>) (List<?>) ents;
            } else {
                dstHolders = resolveScoreHolders(dst.holder(), level, exec, x, y, z, macroArgs, paramNames);
            }
            if (dstHolders.isEmpty()) {
                state.lastSuccess = false;
                state.lastResult = 0;
                return;
            }
            if (dstHolders.size() == 1) {
                singleDst = dstHolders.get(0);
            }
        }

        // Exact Vanilla ScoreboardCommand.performOperation nested (dst x src) loop whenever RHS is a Score!
        if (rhsScoreSlot != null
                && (kind == ScoreArithKind.ASSIGN || kind == ScoreArithKind.ADD || kind == ScoreArithKind.SUB
                || kind == ScoreArithKind.MUL || kind == ScoreArithKind.DIV || kind == ScoreArithKind.MOD
                || kind == ScoreArithKind.MIN || kind == ScoreArithKind.MAX || kind == ScoreArithKind.SWAP)) {
            if (objReadOnly) {
                state.lastSuccess = false;
                state.lastResult = 0;
                return;
            }
            String rhsObjName = resolveSlotObjective(rhsScoreSlot, macroArgs, paramNames);
            if (rhsObjName == null) {
                state.lastSuccess = false;
                state.lastResult = 0;
                return;
            }
            final Objective rhsObj;
            final boolean rhsTracked;
            final boolean rhsReadOnly;
            if (dstObjName.equals(rhsObjName)) {
                rhsObj = obj;
                rhsTracked = objTracked;
                rhsReadOnly = objReadOnly;
            } else if (csb != null) {
                if (linkedRhsSlot != null && rhsScoreSlot.objectiveParamName() == null) {
                    if (!ensureLinkedObjectiveCached(sb, csb, cache, linkedRhsSlot, objGen, rhsObjName)) {
                        state.lastSuccess = false;
                        state.lastResult = 0;
                        return;
                    }
                    rhsObj = linkedRhsSlot.cachedObj;
                    rhsTracked = linkedRhsSlot.cachedTracked;
                    rhsReadOnly = linkedRhsSlot.cachedReadOnly;
                } else {
                    int rhsObjIdx = resolveObjectiveSlot(sb, csb, cache, rhsObjName);
                    if (rhsObjIdx < 0) {
                        state.lastSuccess = false;
                        state.lastResult = 0;
                        return;
                    }
                    rhsObj = cache.objectiveCacheAt(rhsObjIdx);
                    rhsTracked = cache.isObjectiveTrackedAt(rhsObjIdx);
                    rhsReadOnly = cache.isObjectiveReadOnlyAt(rhsObjIdx);
                }
            } else {
                rhsObj = sb.getObjective(rhsObjName);
                if (rhsObj == null) {
                    state.lastSuccess = false;
                    state.lastResult = 0;
                    return;
                }
                rhsTracked = false;
                rhsReadOnly = rhsObj.getCriteria().isReadOnly();
            }
            if (kind == ScoreArithKind.SWAP && rhsReadOnly) {
                state.lastSuccess = false;
                state.lastResult = 0;
                return;
            }
            Object singleSrcObj = tryResolveGuaranteedSingleHolder(
                    rhsScoreSlot.holder(), rhsCompiledSel, level, exec, x, y, z);
            if (singleSrcObj == SINGLE_HOLDER_EMPTY) {
                state.lastSuccess = false;
                state.lastResult = 0;
                return;
            }
            ScoreHolder singleSrc = singleSrcObj instanceof ScoreHolder sh ? sh : null;
            List<ScoreHolder> srcHolders = null;
            if (singleSrc == null) {
                if (rhsCompiledSel != null) {
                    List<Entity> ents = SelectorRuntimeOps.selectEntitiesCompiled(level, exec, x, y, z, rhsCompiledSel, true);
                    srcHolders = ents.isEmpty() ? List.of() : (List<ScoreHolder>) (List<?>) ents;
                } else {
                    srcHolders = resolveScoreHolders(
                            rhsScoreSlot.holder(), level, exec, x, y, z, macroArgs, paramNames);
                }
                if (srcHolders.isEmpty()) {
                    state.lastSuccess = false;
                    state.lastResult = 0;
                    return;
                }
                if (srcHolders.size() == 1) {
                    singleSrc = srcHolders.get(0);
                }
            }

            // Zero-allocation single-to-single fast path (@s OP @s, @s OP <named>, <single> OP <single>)
            if (singleDst != null && singleSrc != null) {
                executeSingleScorePairOp(
                        state, sb, csb, cache,
                        singleDst, dstObjName, obj, objTracked,
                        singleSrc, rhsObjName, rhsObj, rhsTracked, rhsReadOnly,
                        kind);
                return;
            }

            if (dstHolders == null) dstHolders = List.of(singleDst);
            if (srcHolders == null) srcHolders = List.of(singleSrc);

            // Hoist single-source Score handle outside the dst loop when it already exists!
            Score singleSrcScore = (csb != null && srcHolders.size() == 1)
                    ? resolveExistingScoreDrainedFast(sb, csb, cache, srcHolders.get(0),
                            rhsObjName, rhsObj, rhsTracked, rhsReadOnly)
                    : null;
            int total = 0;
            for (int i = 0; i < dstHolders.size(); i++) {
                ScoreHolder dstH = dstHolders.get(i);
                Score dstScore = csb != null
                        ? resolveExistingScoreDrainedFast(sb, csb, cache, dstH, dstObjName, obj, objTracked, false)
                        : null;
                ScoreAccess dstAcc = (dstScore == null) ? sb.getOrCreatePlayerScore(dstH, obj) : null;
                if (dstAcc != null && csb != null && dstH instanceof Entity ent) {
                    getOrCreateEntityPlayerScores(sb, csb, ent);
                }
                for (int j = 0; j < srcHolders.size(); j++) {
                    ScoreHolder srcH = srcHolders.get(j);
                    Score srcScore = null;
                    if (csb != null) {
                        srcScore = (singleSrcScore != null)
                                ? singleSrcScore
                                : resolveExistingScoreDrainedFast(sb, csb, cache, srcH,
                                        rhsObjName, rhsObj, rhsTracked, rhsReadOnly);
                    }
                    ScoreAccess srcAcc = (srcScore == null) ? sb.getOrCreatePlayerScore(srcH, rhsObj) : null;
                    if (srcAcc != null && csb != null && srcH instanceof Entity ent) {
                        getOrCreateEntityPlayerScores(sb, csb, ent);
                    }
                    int av = dstScore != null ? dstScore.value() : dstAcc.get();
                    int bv = srcScore != null ? srcScore.value() : srcAcc.get();
                    final int nextVal;
                    switch (kind) {
                        case ASSIGN -> nextVal = bv;
                        case ADD -> nextVal = av + bv;
                        case SUB -> nextVal = av - bv;
                        case MUL -> nextVal = av * bv;
                        case DIV -> {
                            if (bv == 0) {
                                state.lastSuccess = false;
                                state.lastResult = 0;
                                return;
                            }
                            nextVal = Mth.floorDiv(av, bv);
                        }
                        case MOD -> {
                            if (bv == 0) {
                                state.lastSuccess = false;
                                state.lastResult = 0;
                                return;
                            }
                            nextVal = Mth.positiveModulo(av, bv);
                        }
                        case MIN -> nextVal = Math.min(av, bv);
                        case MAX -> nextVal = Math.max(av, bv);
                        case SWAP -> {
                            if (dstScore != null) {
                                writeExistingScoreDirect(csb, dstH, obj, objTracked, dstScore, bv);
                            } else {
                                dstAcc.set(bv);
                            }
                            if (srcScore != null) {
                                writeExistingScoreDirect(csb, srcH, rhsObj, rhsTracked, srcScore, av);
                            } else {
                                srcAcc.set(av);
                            }
                            continue;
                        }
                        default -> { continue; }
                    }
                    if (dstScore != null) {
                        writeExistingScoreDirect(csb, dstH, obj, objTracked, dstScore, nextVal);
                    } else {
                        dstAcc.set(nextVal);
                    }
                }
                total += (dstScore != null ? dstScore.value() : dstAcc.get());
            }
            state.lastSuccess = true;
            state.lastResult = total;
            return;
        }

        // Fast reject read-only objectives for all write/arithmetic operations once outside the loop
        if (objReadOnly && kind != ScoreArithKind.GET && kind != ScoreArithKind.ENABLE && kind != ScoreArithKind.RESET) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }

        // Hoist loop-invariant RHS evaluation (Const, MacroArg, non-score pure Loads) outside dstHolders loop
        final boolean needsRhs = kind != ScoreArithKind.GET && kind != ScoreArithKind.ENABLE
                && kind != ScoreArithKind.RESET && kind != ScoreArithKind.SWAP;
        final boolean hoistedRhs = needsRhs && isLoopInvariantRhs(rhs);
        final int hoistedRhsVal = hoistedRhs
                ? evalRhsInt(rhs, level, exec, x, y, z, macroArgs, paramNames)
                : 0;
        if (hoistedRhs && hoistedRhsVal == 0 && (kind == ScoreArithKind.DIV || kind == ScoreArithKind.MOD)) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }

        // Zero-allocation single-holder fast path for non-score RHS (e.g. @s[scores=...] remove/add/set/get/reset)
        if (singleDst != null) {
            boolean ok = false;
            int res = 0;
            switch (kind) {
                case GET -> {
                    if (csb != null) {
                        Score s = resolveExistingScoreDrainedFast(sb, csb, cache, singleDst, dstObjName, obj, objTracked, objReadOnly);
                        if (s != null) { ok = true; res = s.value(); }
                    } else {
                        ReadOnlyScoreInfo info = sb.getPlayerScoreInfo(singleDst, obj);
                        if (info != null) { ok = true; res = info.value(); }
                    }
                }
                case ENABLE -> {
                    if (obj.getCriteria() == ObjectiveCriteria.TRIGGER) {
                        ScoreAccess acc = sb.getOrCreatePlayerScore(singleDst, obj);
                        if (acc.locked()) { acc.unlock(); ok = true; res = 1; }
                    }
                }
                case RESET -> {
                    sb.resetSinglePlayerScore(singleDst, obj);
                    ok = true;
                    res = 1;
                }
                case SET, ASSIGN -> {
                    int v = hoistedRhs ? hoistedRhsVal : evalRhsInt(rhs, level, exec, x, y, z, macroArgs, paramNames);
                    if (csb != null) {
                        if (singleDst instanceof Entity ent) {
                            setEntityScoreDirect(sb, csb, ent, obj, objTracked, v);
                        } else {
                            Score s = resolveExistingScoreDrainedFast(sb, csb, cache, singleDst, dstObjName, obj, objTracked, false);
                            if (s != null) {
                                writeExistingScoreDirect(csb, singleDst, obj, objTracked, s, v);
                            } else {
                                sb.getOrCreatePlayerScore(singleDst, obj).set(v);
                                TrackablePlayerScores createdPs = csb.mcfjit$lookupPlayerScores(singleDst.getScoreboardName());
                                Score created = createdPs != null ? createdPs.mcfjit$getScores().get(obj) : null;
                                if (created != null) {
                                    cache.put(singleDst.getScoreboardName(), dstObjName, singleDst, obj, created, objTracked, false);
                                }
                            }
                        }
                    } else {
                        sb.getOrCreatePlayerScore(singleDst, obj).set(v);
                    }
                    ok = true;
                    res = v;
                }
                case ADD, SUB, MUL, DIV, MOD, MIN, MAX -> {
                    int r = hoistedRhs ? hoistedRhsVal : evalRhsInt(rhs, level, exec, x, y, z, macroArgs, paramNames);
                    if (!((kind == ScoreArithKind.DIV || kind == ScoreArithKind.MOD) && r == 0)) {
                        Score existing = csb != null
                                ? resolveExistingScoreDrainedFast(sb, csb, cache, singleDst, dstObjName, obj, objTracked, false)
                                : null;
                        if (existing != null) {
                            int v = applyScoreBinaryOp(kind, existing.value(), r);
                            writeExistingScoreDirect(csb, singleDst, obj, objTracked, existing, v);
                            ok = true;
                            res = v;
                        } else {
                            ScoreAccess acc = sb.getOrCreatePlayerScore(singleDst, obj);
                            int v = applyScoreBinaryOp(kind, acc.get(), r);
                            acc.set(v);
                            if (csb != null) {
                                if (singleDst instanceof Entity ent) {
                                    getOrCreateEntityPlayerScores(sb, csb, ent);
                                } else {
                                    TrackablePlayerScores createdPs = csb.mcfjit$lookupPlayerScores(singleDst.getScoreboardName());
                                    Score created = createdPs != null ? createdPs.mcfjit$getScores().get(obj) : null;
                                    if (created != null) {
                                        cache.put(singleDst.getScoreboardName(), dstObjName, singleDst, obj, created, objTracked, false);
                                    }
                                }
                            }
                            ok = true;
                            res = v;
                        }
                    }
                }
                case SWAP -> {}
            }
            state.lastSuccess = ok;
            state.lastResult = ok ? res : 0;
            return;
        }

        boolean anySuccess = false;
        int total = 0;
        for (int i = 0; i < dstHolders.size(); i++) {
            ScoreHolder h = dstHolders.get(i);
            switch (kind) {
                case GET -> {
                    if (csb != null) {
                        Score s = resolveExistingScoreDrainedFast(sb, csb, cache, h, dstObjName, obj, objTracked, objReadOnly);
                        if (s != null) { anySuccess = true; total = s.value(); }
                    } else {
                        ReadOnlyScoreInfo info = sb.getPlayerScoreInfo(h, obj);
                        if (info != null) { anySuccess = true; total = info.value(); }
                    }
                }
                case ENABLE -> {
                    if (obj.getCriteria() == ObjectiveCriteria.TRIGGER) {
                        ScoreAccess acc = sb.getOrCreatePlayerScore(h, obj);
                        if (acc.locked()) { acc.unlock(); anySuccess = true; total++; }
                    }
                }
                case RESET -> {
                    sb.resetSinglePlayerScore(h, obj);
                    anySuccess = true;
                    total++;
                }
                case SET, ASSIGN -> {
                    int v = hoistedRhs ? hoistedRhsVal : evalRhsInt(rhs, level, exec, x, y, z, macroArgs, paramNames);
                    if (csb != null) {
                        if (h instanceof Entity ent) {
                            setEntityScoreDirect(sb, csb, ent, obj, objTracked, v);
                        } else {
                            Score s = resolveExistingScoreDrainedFast(sb, csb, cache, h, dstObjName, obj, objTracked, false);
                            if (s != null) {
                                writeExistingScoreDirect(csb, h, obj, objTracked, s, v);
                            } else {
                                sb.getOrCreatePlayerScore(h, obj).set(v);
                                TrackablePlayerScores createdPs = csb.mcfjit$lookupPlayerScores(h.getScoreboardName());
                                Score created = createdPs != null ? createdPs.mcfjit$getScores().get(obj) : null;
                                if (created != null) {
                                    cache.put(h.getScoreboardName(), dstObjName, h, obj, created, objTracked, false);
                                }
                            }
                        }
                    } else {
                        sb.getOrCreatePlayerScore(h, obj).set(v);
                    }
                    anySuccess = true;
                    total += v;
                }
                case ADD, SUB, MUL, DIV, MOD, MIN, MAX -> {
                    int r = hoistedRhs ? hoistedRhsVal : evalRhsInt(rhs, level, exec, x, y, z, macroArgs, paramNames);
                    if ((kind == ScoreArithKind.DIV || kind == ScoreArithKind.MOD) && r == 0) {
                        break;
                    }
                    Score existing = csb != null
                            ? resolveExistingScoreDrainedFast(sb, csb, cache, h, dstObjName, obj, objTracked, false)
                            : null;
                    if (existing != null) {
                        int cur = existing.value();
                        int v = applyScoreBinaryOp(kind, cur, r);
                        writeExistingScoreDirect(csb, h, obj, objTracked, existing, v);
                        anySuccess = true;
                        total += v;
                    } else {
                        ScoreAccess acc = sb.getOrCreatePlayerScore(h, obj);
                        int v = applyScoreBinaryOp(kind, acc.get(), r);
                        acc.set(v);
                        if (csb != null) {
                            if (h instanceof Entity ent) {
                                getOrCreateEntityPlayerScores(sb, csb, ent);
                            } else {
                                TrackablePlayerScores createdPs = csb.mcfjit$lookupPlayerScores(h.getScoreboardName());
                                Score created = createdPs != null ? createdPs.mcfjit$getScores().get(obj) : null;
                                if (created != null) {
                                    cache.put(h.getScoreboardName(), dstObjName, h, obj, created, objTracked, false);
                                }
                            }
                        }
                        anySuccess = true;
                        total += v;
                    }
                }
                case SWAP -> {}
            }
        }
        state.lastSuccess = anySuccess;
        state.lastResult = anySuccess ? total : 0;
    }

    private static int applyScoreBinaryOp(ScoreArithKind kind, int lhs, int rhs) {
        return switch (kind) {
            case ADD -> lhs + rhs;
            case SUB -> lhs - rhs;
            case MUL -> lhs * rhs;
            case DIV -> Mth.floorDiv(lhs, rhs);
            case MOD -> Mth.positiveModulo(lhs, rhs);
            case MIN -> Math.min(lhs, rhs);
            case MAX -> Math.max(lhs, rhs);
            default -> rhs;
        };
    }

    @SuppressWarnings("unchecked")
    public static void scoreResetAll(
            JitExecState state, ServerLevel level, Entity exec, double x, double y, double z,
            Object holderObj, String optObj, Object[] macroArgs, Object paramNamesObj
    ) {
        ServerScoreboard sb = level.getScoreboard();
        drainIfActive(sb);
        Collection<ScoreHolder> targets;
        if (holderObj instanceof SelectorRuntimeOps.LinkedSelectedScoreHolder linked) {
            List<Entity> ents = SelectorRuntimeOps.selectEntitiesCompiled(level, exec, x, y, z, linked.compiled(), true);
            List<ScoreHolder> out = new ArrayList<>(ents.size());
            out.addAll(ents);
            targets = out;
        } else {
            com.mcfjit.ir.model.ScoreHolder irHolder = (com.mcfjit.ir.model.ScoreHolder) holderObj;
            if (irHolder instanceof com.mcfjit.ir.model.ScoreHolder.Named n && "*".equals(n.name())) {
                targets = new ArrayList<>(sb.getTrackedPlayers());
            } else {
                targets = resolveScoreHolders(irHolder, level, exec, x, y, z, macroArgs, (List<String>) paramNamesObj);
            }
        }
        if (optObj != null && !optObj.isEmpty()) {
            Objective obj = getObjectiveCached(level, sb, optObj);
            if (obj == null || targets.isEmpty()) {
                state.lastSuccess = false;
                state.lastResult = 0;
                return;
            }
            for (ScoreHolder h : targets) sb.resetSinglePlayerScore(h, obj);
            state.lastSuccess = true;
            state.lastResult = targets.size();
        } else {
            if (targets.isEmpty()) {
                state.lastSuccess = false;
                state.lastResult = 0;
                return;
            }
            for (ScoreHolder h : targets) sb.resetAllPlayerScores(h);
            state.lastSuccess = true;
            state.lastResult = targets.size();
        }
    }

    // === PHASE 2 DOMAIN 1: VALUE-ORIENTED SSA MICRO-OPS ===

    /** Wrapper preserving multi-target / wildcard semantics even when only 1 holder currently exists. */
    private record MultiScoreHolders(List<ScoreHolder> holders) {}

    private static final Field F_SELECTOR_RESULT_SELECTOR = findSelectorResultField();

    private static Field findSelectorResultField() {
        try {
            Field f = ScoreHolderArgument.SelectorResult.class.getDeclaredField("selector");
            f.setAccessible(true);
            return f;
        } catch (ReflectiveOperationException ignored) {
            return null;
        }
    }

    private static boolean isMultiSelectorResult(ScoreHolderArgument.Result shr) {
        if ((Object) shr instanceof AccessorScoreHolderSelectorResult acc) {
            EntitySelector es = acc.mcfjit$getSelector();
            return es != null && es.getMaxResults() > 1;
        }
        if (shr instanceof ScoreHolderArgument.SelectorResult sr && F_SELECTOR_RESULT_SELECTOR != null) {
            try {
                Object s = F_SELECTOR_RESULT_SELECTOR.get(sr);
                return s instanceof EntitySelector es && es.getMaxResults() > 1;
            } catch (ReflectiveOperationException ignored) {
            }
        }
        return false;
    }

    public static Object resolveObjective(ServerLevel level, String objName) {
        if (level == null || objName == null || objName.isEmpty()) return null;
        for (int i = 0, n = objName.length(); i < n; i++) {
            if (objName.charAt(i) <= ' ') return null;
        }
        return getObjectiveCached(level, level.getScoreboard(), objName);
    }

    public static Object resolveScoreHolder(
            JitExecState state,
            ServerLevel level,
            Entity exec,
            double x, double y, double z,
            Object rawHolderObj
    ) {
        if (level == null || rawHolderObj == null) return null;
        if (rawHolderObj instanceof ScoreHolder sh) {
            return sh;
        }
        if (rawHolderObj instanceof MultiScoreHolders mh) {
            return mh.holders().isEmpty() ? null : mh;
        }
        if (rawHolderObj instanceof Collection<?> col) {
            if (col.isEmpty()) return null;
            List<ScoreHolder> out = new ArrayList<>(col.size());
            for (Object o : col) {
                if (o instanceof ScoreHolder sh) out.add(sh);
            }
            return out.isEmpty() ? null : new MultiScoreHolders(out);
        }
        ServerScoreboard sb = level.getScoreboard();
        ServerRuntimeCaches caches = ServerRuntimeCaches.forLevel(level);
        if (rawHolderObj instanceof SelectorRuntimeOps.LinkedSelectedScoreHolder linked) {
            List<Entity> ents = SelectorRuntimeOps.selectEntitiesCompiled(level, exec, x, y, z, linked.compiled(), true);
            if (ents.isEmpty()) return null;
            return (linked.compiled().plan.isSingleEntity() && ents.size() == 1)
                    ? ents.get(0) : new MultiScoreHolders(new ArrayList<>(ents));
        }
        if (rawHolderObj instanceof com.mcfjit.ir.model.ScoreHolder irHolder) {
            if (irHolder instanceof com.mcfjit.ir.model.ScoreHolder.Named n) {
                if ("*".equals(n.name())) {
                    Collection<ScoreHolder> tracked = sb.getTrackedPlayers();
                    return tracked.isEmpty() ? null : new MultiScoreHolders(new ArrayList<>(tracked));
                }
                return caches.holderForName(n.name());
            }
            if (irHolder instanceof com.mcfjit.ir.model.ScoreHolder.SelfEntity) {
                return exec;
            }
            if (irHolder instanceof com.mcfjit.ir.model.ScoreHolder.Selected sel) {
                List<Entity> ents = SelectorRuntimeOps.selectEntitiesTyped(level, exec, x, y, z, sel.selector(), true);
                if (ents.isEmpty()) return null;
                return (sel.selector().isSingleEntity() && ents.size() == 1)
                        ? ents.get(0) : new MultiScoreHolders(new ArrayList<>(ents));
            }
            return null;
        }
        if (rawHolderObj instanceof ScoreHolderArgument.Result shr) {
            try {
                CommandSourceStack css = CommandDispatchRuntimeOps.deriveSourceFromBase(
                        state, level, exec, x, y, z, 0f, 0f, 0, CommandResultCallback.EMPTY);
                boolean[] usedWildcard = new boolean[1];
                //? if >=26.4 {
                Collection<? extends ScoreHolder> resolved = shr.getNames(
                        level.getServer(), css, srv -> {
                            usedWildcard[0] = true;
                            return srv.getScoreboard().getTrackedPlayers();
                        });
                //? } else {
                //Collection<? extends ScoreHolder> resolved = shr.getNames(css, () -> {
                //    usedWildcard[0] = true;
                //    return sb.getTrackedPlayers();
                //});
                //? }
                if (resolved.isEmpty()) return null;
                if (usedWildcard[0] || resolved.size() > 1 || isMultiSelectorResult(shr)) {
                    return new MultiScoreHolders(new ArrayList<>(resolved));
                }
                return resolved.iterator().next();
            } catch (Exception ignored) {
                return null;
            }
        }
        if (rawHolderObj instanceof EntitySelector es) {
            try {
                CommandSourceStack css = CommandDispatchRuntimeOps.deriveSourceFromBase(
                        state, level, exec, x, y, z, 0f, 0f, 0, CommandResultCallback.EMPTY);
                List<? extends Entity> found = es.findEntities(css);
                if (found.isEmpty()) return null;
                return (es.getMaxResults() <= 1 && found.size() == 1)
                        ? found.get(0) : new MultiScoreHolders(new ArrayList<>(found));
            } catch (Exception ignored) {
                return null;
            }
        }
        if (rawHolderObj instanceof SelectorPlan plan) {
            List<Entity> ents = SelectorRuntimeOps.selectEntitiesTyped(level, exec, x, y, z, plan, true);
            if (ents.isEmpty()) return null;
            return (plan.isSingleEntity() && ents.size() == 1)
                    ? ents.get(0) : new MultiScoreHolders(new ArrayList<>(ents));
        }
        String text = (rawHolderObj instanceof String s) ? s : NbtRuntimeOps.stringifyMacroArg(rawHolderObj);
        if (text == null || text.isEmpty()) return null;
        if ("*".equals(text)) {
            Collection<ScoreHolder> tracked = sb.getTrackedPlayers();
            return tracked.isEmpty() ? null : new MultiScoreHolders(new ArrayList<>(tracked));
        }
        if (text.startsWith("@")) {
            if (!EntityRuntimeOps.allowsSelectors(state, level)) return null;
            if ("@s".equals(text)) {
                return exec;
            }
            for (int i = 0; i < text.length(); i++) {
                char c = text.charAt(i);
                if (c == '\n' || c == '\r' || c == '\0') return null;
            }
            try {
                StringReader reader = new StringReader(text);
                EntitySelector es = new EntitySelectorParser(reader, true).parse();
                if (reader.canRead()) return null;
                CommandSourceStack css = CommandDispatchRuntimeOps.deriveSourceFromBase(
                        state, level, exec, x, y, z, 0f, 0f, 0, CommandResultCallback.EMPTY);
                List<? extends Entity> found = es.findEntities(css);
                if (found.isEmpty()) return null;
                return (es.getMaxResults() <= 1 && found.size() == 1)
                        ? found.get(0) : new MultiScoreHolders(new ArrayList<>(found));
            } catch (Exception ignored) {
                return null;
            }
        }
        for (int i = 0; i < text.length(); i++) {
            if (text.charAt(i) <= ' ') return null;
        }
        if (text.charAt(0) != '#') {
            var server = level.getServer();
            if (server != null) {
                var player = server.getPlayerList().getPlayerByName(text);
                if (player != null) {
                    return player;
                }
            }
            Entity byUuid = EntityRuntimeOps.findEntityByUuidAcrossLevels(level, text);
            if (byUuid != null) {
                return byUuid;
            }
        }
        return caches.holderForName(text);
    }

    private static Objective unpackObjective(ServerLevel level, Object objectiveHandle) {
        if (objectiveHandle instanceof Objective obj) return obj;
        if (objectiveHandle instanceof String s && !s.isEmpty() && level != null) {
            return getObjectiveCached(level, level.getScoreboard(), s);
        }
        return null;
    }

    @SuppressWarnings("unchecked")
    private static List<ScoreHolder> unpackHoldersDyn(
            JitExecState state, ServerLevel level, Entity exec, double x, double y, double z, Object handle
    ) {
        if (handle == null) return List.of();
        if (handle instanceof ScoreHolder sh) return List.of(sh);
        if (handle instanceof MultiScoreHolders mh) return mh.holders();
        if (handle instanceof List<?> list) {
            if (list.isEmpty()) return List.of();
            if (list.get(0) instanceof ScoreHolder) return (List<ScoreHolder>) list;
            List<ScoreHolder> out = new ArrayList<>(list.size());
            for (Object item : list) {
                if (item instanceof ScoreHolder sh) out.add(sh);
            }
            return out;
        }
        if (handle instanceof Collection<?> col) {
            List<ScoreHolder> out = new ArrayList<>(col.size());
            for (Object item : col) {
                if (item instanceof ScoreHolder sh) out.add(sh);
            }
            return out;
        }
        Object resolved = resolveScoreHolder(state, level, exec, x, y, z, handle);
        if (resolved == null || resolved == handle) return List.of();
        return unpackHoldersDyn(state, level, exec, x, y, z, resolved);
    }

    private static ScoreHolder unpackSingleHolderDyn(
            JitExecState state, ServerLevel level, Entity exec, double x, double y, double z, Object handle
    ) {
        if (handle == null || handle instanceof MultiScoreHolders || handle instanceof Collection<?>) {
            return null;
        }
        if (handle instanceof ScoreHolder sh) return sh;
        Object resolved = resolveScoreHolder(state, level, exec, x, y, z, handle);
        return (resolved instanceof ScoreHolder sh) ? sh : null;
    }

    public static int scoreGetDyn(
            JitExecState state,
            ServerLevel level,
            Entity exec,
            double x, double y, double z,
            Object holderHandle,
            Object objectiveHandle
    ) {
        Objective obj = unpackObjective(level, objectiveHandle);
        ScoreHolder sh = unpackSingleHolderDyn(state, level, exec, x, y, z, holderHandle);
        if (level == null || obj == null || sh == null) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return 0;
        }
        drainIfActive(level.getScoreboard());
        ServerScoreboard sb = level.getScoreboard();
        drainIfActive(sb);
        ReadOnlyScoreInfo info = sb.getPlayerScoreInfo(sh, obj);
        if (info == null) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return 0;
        }
        int val = info.value();
        state.lastSuccess = true;
        state.lastResult = val;
        return val;
    }

    public static void scoreMutateDyn(
            JitExecState state,
            ServerLevel level,
            Entity exec,
            double x, double y, double z,
            Object holderHandle,
            Object objectiveHandle,
            int opOrd,
            int value
    ) {
        if (level == null || holderHandle == null || opOrd < 0 || opOrd >= SCORE_ARITH_VALUES.length) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        drainIfActive(level.getScoreboard());
        ScoreArithKind kind = SCORE_ARITH_VALUES[opOrd];
        ServerScoreboard sb = level.getScoreboard();

        // Zero-allocation single-holder fast path (avoids List.of(sh) for the 99% hot case)
        if (holderHandle instanceof ScoreHolder single) {
            if (kind == ScoreArithKind.RESET) {
                if (value != 0) {
                    sb.resetAllPlayerScores(single);
                    state.lastSuccess = true;
                    state.lastResult = 1;
                    return;
                }
                Objective obj = unpackObjective(level, objectiveHandle);
                if (obj == null) {
                    state.lastSuccess = false;
                    state.lastResult = 0;
                    return;
                }
                sb.resetSinglePlayerScore(single, obj);
                state.lastSuccess = true;
                state.lastResult = 1;
                return;
            }
            Objective obj = unpackObjective(level, objectiveHandle);
            if (obj == null) {
                state.lastSuccess = false;
                state.lastResult = 0;
                return;
            }
            if (kind == ScoreArithKind.ENABLE) {
                if (obj.getCriteria() != ObjectiveCriteria.TRIGGER) {
                    state.lastSuccess = false;
                    state.lastResult = 0;
                    return;
                }
                ScoreAccess acc = sb.getOrCreatePlayerScore(single, obj);
                if (acc.locked()) {
                    acc.unlock();
                    state.lastSuccess = true;
                    state.lastResult = 1;
                } else {
                    state.lastSuccess = false;
                    state.lastResult = 0;
                }
                return;
            }
            if (obj.getCriteria().isReadOnly()) {
                state.lastSuccess = false;
                state.lastResult = 0;
                return;
            }
            int next;
            if (kind == ScoreArithKind.SET || kind == ScoreArithKind.ASSIGN) {
                next = value;
                if (sb instanceof CachedServerScoreboard csb && single instanceof Entity ent) {
                    setEntityScoreDirect(sb, csb, ent, obj, csb.mcfjit$isTracked(obj), next);
                } else {
                    sb.getOrCreatePlayerScore(single, obj).set(next);
                }
            } else if (kind == ScoreArithKind.ADD || kind == ScoreArithKind.SUB) {
                ScoreAccess acc = sb.getOrCreatePlayerScore(single, obj);
                next = (kind == ScoreArithKind.ADD) ? (acc.get() + value) : (acc.get() - value);
                acc.set(next);
            } else {
                state.lastSuccess = false;
                state.lastResult = 0;
                return;
            }
            state.lastSuccess = true;
            state.lastResult = next;
            return;
        }

        List<ScoreHolder> holders = unpackHoldersDyn(state, level, exec, x, y, z, holderHandle);
        if (holders.isEmpty()) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        if (kind == ScoreArithKind.RESET) {
            boolean resetAll = value != 0;
            if (resetAll) {
                for (int i = 0; i < holders.size(); i++) {
                    sb.resetAllPlayerScores(holders.get(i));
                }
                state.lastSuccess = true;
                state.lastResult = holders.size();
                return;
            }
            Objective obj = unpackObjective(level, objectiveHandle);
            if (obj == null) {
                state.lastSuccess = false;
                state.lastResult = 0;
                return;
            }
            for (int i = 0; i < holders.size(); i++) {
                sb.resetSinglePlayerScore(holders.get(i), obj);
            }
            state.lastSuccess = true;
            state.lastResult = holders.size();
            return;
        }

        Objective obj = unpackObjective(level, objectiveHandle);
        if (obj == null) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        if (kind == ScoreArithKind.ENABLE) {
            if (obj.getCriteria() != ObjectiveCriteria.TRIGGER) {
                state.lastSuccess = false;
                state.lastResult = 0;
                return;
            }
            int unlocked = 0;
            for (int i = 0; i < holders.size(); i++) {
                ScoreAccess acc = sb.getOrCreatePlayerScore(holders.get(i), obj);
                if (acc.locked()) {
                    acc.unlock();
                    unlocked++;
                }
            }
            state.lastSuccess = unlocked > 0;
            state.lastResult = unlocked;
            return;
        }

        if (obj.getCriteria().isReadOnly()) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }

        CachedServerScoreboard csb = (sb instanceof CachedServerScoreboard c) ? c : null;
        boolean tracked = csb != null && csb.mcfjit$isTracked(obj);
        int total = 0;
        for (int i = 0; i < holders.size(); i++) {
            ScoreHolder h = holders.get(i);
            int next;
            if (kind == ScoreArithKind.SET || kind == ScoreArithKind.ASSIGN) {
                next = value;
                if (csb != null && h instanceof Entity ent) {
                    setEntityScoreDirect(sb, csb, ent, obj, tracked, next);
                } else {
                    sb.getOrCreatePlayerScore(h, obj).set(next);
                }
            } else if (kind == ScoreArithKind.ADD || kind == ScoreArithKind.SUB) {
                ScoreAccess acc = sb.getOrCreatePlayerScore(h, obj);
                next = (kind == ScoreArithKind.ADD) ? (acc.get() + value) : (acc.get() - value);
                acc.set(next);
            } else {
                state.lastSuccess = false;
                state.lastResult = 0;
                return;
            }
            total += next;
        }
        state.lastSuccess = true;
        state.lastResult = total;
    }

    private static boolean applyScoreOpPair(ScoreArithKind kind, ScoreAccess dstAcc, ScoreAccess srcAcc) {
        int av = dstAcc.get();
        int bv = srcAcc.get();
        switch (kind) {
            case SET, ASSIGN -> dstAcc.set(bv);
            case ADD -> dstAcc.set(av + bv);
            case SUB -> dstAcc.set(av - bv);
            case MUL -> dstAcc.set(av * bv);
            case DIV -> {
                if (bv == 0) return false;
                dstAcc.set(Mth.floorDiv(av, bv));
            }
            case MOD -> {
                if (bv == 0) return false;
                dstAcc.set(Mth.positiveModulo(av, bv));
            }
            case MIN -> dstAcc.set(Math.min(av, bv));
            case MAX -> dstAcc.set(Math.max(av, bv));
            case SWAP -> {
                dstAcc.set(bv);
                srcAcc.set(av);
            }
            default -> {
                return false;
            }
        }
        return true;
    }

    public static void scoreOpDyn(
            JitExecState state,
            ServerLevel level,
            Entity exec,
            double x, double y, double z,
            Object dstHolderHandle,
            Object dstObjectiveHandle,
            int opOrd,
            Object srcHolderHandle,
            Object srcObjectiveHandle
    ) {
        Objective dstObj = unpackObjective(level, dstObjectiveHandle);
        Objective srcObj = unpackObjective(level, srcObjectiveHandle);
        if (level == null || dstObj == null || srcObj == null
                || dstObj.getCriteria().isReadOnly()
                || opOrd < 0 || opOrd >= SCORE_ARITH_VALUES.length) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        ScoreArithKind kind = SCORE_ARITH_VALUES[opOrd];
        if (kind == ScoreArithKind.SWAP && srcObj.getCriteria().isReadOnly()) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        ServerScoreboard sb = level.getScoreboard();
        drainIfActive(sb);
        // Zero-allocation single-to-single fast path
        if (dstHolderHandle instanceof ScoreHolder dstH && srcHolderHandle instanceof ScoreHolder srcH) {
            ScoreAccess dstAcc = sb.getOrCreatePlayerScore(dstH, dstObj);
            ScoreAccess srcAcc = sb.getOrCreatePlayerScore(srcH, srcObj, false);
            if (!applyScoreOpPair(kind, dstAcc, srcAcc)) {
                state.lastSuccess = false;
                state.lastResult = 0;
                return;
            }
            state.lastSuccess = true;
            state.lastResult = dstAcc.get();
            return;
        }
        List<ScoreHolder> dstHolders = unpackHoldersDyn(state, level, exec, x, y, z, dstHolderHandle);
        List<ScoreHolder> srcHolders = unpackHoldersDyn(state, level, exec, x, y, z, srcHolderHandle);
        if (dstHolders.isEmpty() || srcHolders.isEmpty()) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        int total = 0;
        for (int i = 0; i < dstHolders.size(); i++) {
            ScoreAccess dstAcc = sb.getOrCreatePlayerScore(dstHolders.get(i), dstObj);
            for (int j = 0; j < srcHolders.size(); j++) {
                ScoreAccess srcAcc = sb.getOrCreatePlayerScore(srcHolders.get(j), srcObj, false);
                if (!applyScoreOpPair(kind, dstAcc, srcAcc)) {
                    state.lastSuccess = false;
                    state.lastResult = 0;
                    return;
                }
            }
            total += dstAcc.get();
        }
        state.lastSuccess = true;
        state.lastResult = total;
    }

    public static int scoreMatchesDyn(
            JitExecState state,
            ServerLevel level,
            Entity exec,
            double x, double y, double z,
            Object holderHandle,
            Object objectiveHandle,
            Object rangeObj
    ) {
        Objective obj = unpackObjective(level, objectiveHandle);
        ScoreHolder sh = unpackSingleHolderDyn(state, level, exec, x, y, z, holderHandle);
        if (level == null || obj == null || sh == null || rangeObj == null) {
            return -1;
        }
        ServerScoreboard sb = level.getScoreboard();
        drainIfActive(sb);
        ReadOnlyScoreInfo info = sb.getPlayerScoreInfo(sh, obj);
        if (rangeObj instanceof ScoreRange sr) {
            return info != null && sr.matches(info.value()) ? 1 : 0;
        }
        if (rangeObj instanceof MinMaxBounds.Ints bounds) {
            return info != null && bounds.matches(info.value()) ? 1 : 0;
        }
        if (rangeObj instanceof String s) {
            try {
                ScoreRange sr = ScoreRange.parse(s);
                return info != null && sr.matches(info.value()) ? 1 : 0;
            } catch (RuntimeException ignored) {
                return -1;
            }
        }
        return -1;
    }

    public static int scoreCompareDyn(
            JitExecState state,
            ServerLevel level,
            Entity exec,
            double x, double y, double z,
            Object lHolderHandle,
            Object lObjectiveHandle,
            int cmpOrd,
            Object rHolderHandle,
            Object rObjectiveHandle
    ) {
        Objective lo = unpackObjective(level, lObjectiveHandle);
        Objective ro = unpackObjective(level, rObjectiveHandle);
        ScoreHolder lh = unpackSingleHolderDyn(state, level, exec, x, y, z, lHolderHandle);
        ScoreHolder rh = unpackSingleHolderDyn(state, level, exec, x, y, z, rHolderHandle);
        if (level == null || lo == null || ro == null || lh == null || rh == null
                || cmpOrd < 0 || cmpOrd >= COMPARE_OP_VALUES.length) {
            return -1;
        }
        ServerScoreboard sb = level.getScoreboard();
        drainIfActive(sb);
        ReadOnlyScoreInfo li = sb.getPlayerScoreInfo(lh, lo);
        ReadOnlyScoreInfo ri = sb.getPlayerScoreInfo(rh, ro);
        if (li == null || ri == null) {
            return 0;
        }
        int lv = li.value();
        int rv = ri.value();
        boolean ok = switch (COMPARE_OP_VALUES[cmpOrd]) {
            case EQ -> lv == rv;
            case LT -> lv < rv;
            case LE -> lv <= rv;
            case GT -> lv > rv;
            case GE -> lv >= rv;
        };
        return ok ? 1 : 0;
    }

    public static Object makeIntRange(int lo, boolean hasLo, int hi, boolean hasHi) {
        if (!hasLo && !hasHi) return null;
        if (hasLo && hasHi && lo > hi) return null;
        return new ScoreRange(hasLo ? lo : null, hasHi ? hi : null);
    }

    public static Object makeDoubleRange(double lo, boolean hasLo, double hi, boolean hasHi) {
        if (!hasLo && !hasHi) return null;
        if ((hasLo && !Double.isFinite(lo)) || (hasHi && !Double.isFinite(hi))) return null;
        if (hasLo && hasHi && lo > hi) return null;
        return new DoubleRange(hasLo ? lo : null, hasHi ? hi : null);
    }

    public static Object composeResourceId(String ns, String path, boolean isTag) {
        if (ns == null || ns.isEmpty() || path == null || path.isEmpty()) return null;
        for (int i = 0, n = ns.length(); i < n; i++) {
            char c = ns.charAt(i);
            if (!((c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '_' || c == '.' || c == '-')) return null;
        }
        for (int i = 0, n = path.length(); i < n; i++) {
            char c = path.charAt(i);
            if (!((c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '_' || c == '.' || c == '-' || c == '/')) return null;
        }
        return isTag ? ("#" + ns + ":" + path) : ResourceId.of(ns, path);
    }
}
