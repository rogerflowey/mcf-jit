package com.mcfjit.jit.abi;

import com.mcfjit.ir.interp.MockEntity;
import com.mcfjit.ir.interp.MockWorld;
import com.mcfjit.ir.interp.VanillaReferenceInterpreter;
import com.mcfjit.ir.lower.PromotedSlot;
import com.mcfjit.ir.lower.SemanticToCfgLowerer;
import com.mcfjit.ir.model.*;
import com.mcfjit.ir.parser.McFunctionParser;
import com.mcfjit.jit.codegen.TieredJitEngine;
import org.objectweb.asm.Type;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Reference test runtime bridge operating on {@link MockWorld} / {@link MockEntity}.
 * <p>
 * Implements the clean static-method bridge ABI targeted by Orthogonal IR v2's
 * {@link RuntimeAbiSpec} and declarative {@link OpRegistry} table.
 * Version-specific Minecraft adapters (e.g. {@code :fabric-1.21.11}) implement this exact
 * static method contract against real Minecraft server types.
 */
public final class MockRuntimeOps {

    private static final RuntimeAbiSpec MOCK_ABI = new RuntimeAbiSpec(
            Type.getInternalName(MockRuntimeOps.class),
            Type.getInternalName(JitExecState.class),
            Type.getInternalName(MockWorld.class),
            Type.getInternalName(MockEntity.class),
            Type.getInternalName(NbtValue.class),
            MockWorld.class,
            MockEntity.class
    );

    /** Returns the test {@link RuntimeAbiSpec} targeting {@link MockRuntimeOps}, {@link MockWorld}, and {@link MockEntity}. */
    public static RuntimeAbiSpec abiSpec() {
        return MOCK_ABI;
    }

    private static final int CACHE_SHARDS = 16;
    private static final int CACHE_PER_SHARD = 256;

    @SuppressWarnings("unchecked")
    private static final Map<String, IrFunction>[] MACRO_LINE_CACHE = new Map[CACHE_SHARDS];
    private static final AtomicLong MACRO_CACHE_HITS = new AtomicLong(0);
    private static final AtomicLong MACRO_CACHE_MISSES = new AtomicLong(0);

    static {
        for (int i = 0; i < CACHE_SHARDS; i++) {
            MACRO_LINE_CACHE[i] = Collections.synchronizedMap(new LinkedHashMap<>(64, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, IrFunction> eldest) {
                    return size() > CACHE_PER_SHARD;
                }
            });
        }
    }

    public static long macroLineCacheHits() { return MACRO_CACHE_HITS.get(); }
    public static long macroLineCacheMisses() { return MACRO_CACHE_MISSES.get(); }
    public static void clearMacroLineCache() {
        for (Map<String, IrFunction> shard : MACRO_LINE_CACHE) shard.clear();
        MACRO_CACHE_HITS.set(0);
        MACRO_CACHE_MISSES.set(0);
    }

    private MockRuntimeOps() {}

    /** Pure test probe helper for verifying dynamic {@link OpRegistry} extensibility without touching compiler internals. */
    public static int customTestPureOp(int a, int b) {
        return a * 31 + b;
    }

    // ---- Scoreboards ----

    public static int getNamedScore(MockWorld level, String holder, String objective) {
        return level.getScore(holder, objective);
    }

    public static boolean hasNamedScore(MockWorld level, String holder, String objective) {
        return level.hasScore(holder, objective);
    }

    public static long getNamedScorePacked(MockWorld level, String holder, String objective) {
        Integer v = level.getScoreRaw(holder, objective);
        return v == null ? 0L : ((1L << 32) | (v.intValue() & 0xFFFFFFFFL));
    }

    public static void setNamedScore(MockWorld level, String holder, String objective, int value) {
        level.setScoreChecked(holder, objective, value);
    }

    public static boolean isObjectiveWritable(MockWorld level, String objective) {
        return level.isObjectiveWritable(objective);
    }

    public static boolean setNamedScoreChecked(MockWorld level, String holder, String objective, int value) {
        return level.setScoreChecked(holder, objective, value);
    }

    public static void ensureNamedScorePresent(MockWorld level, String holder, String objective) {
        if (!level.isObjectiveMissing(objective) && !level.hasScore(holder, objective)) {
            level.setScore(holder, objective, 0);
        }
    }

    public static int resetNamedScore(MockWorld level, String holder, String objective) {
        level.resetScore(holder, objective);
        return 1;
    }

    public static boolean hasNamedScoreSlot(MockWorld level, Object slotRef) {
        NamedScoreRef ref = (NamedScoreRef) slotRef;
        return hasNamedScore(level, ref.holder(), ref.objective());
    }

    public static int getNamedScoreSlot(MockWorld level, Object slotRef) {
        NamedScoreRef ref = (NamedScoreRef) slotRef;
        return getNamedScore(level, ref.holder(), ref.objective());
    }

    public static long getNamedScorePackedSlot(MockWorld level, Object slotRef) {
        NamedScoreRef ref = (NamedScoreRef) slotRef;
        return getNamedScorePacked(level, ref.holder(), ref.objective());
    }

    public static void setNamedScoreSlot(MockWorld level, Object slotRef, int value) {
        NamedScoreRef ref = (NamedScoreRef) slotRef;
        setNamedScore(level, ref.holder(), ref.objective(), value);
    }

    public static boolean setNamedScoreCheckedSlot(MockWorld level, Object slotRef, int value) {
        NamedScoreRef ref = (NamedScoreRef) slotRef;
        return setNamedScoreChecked(level, ref.holder(), ref.objective(), value);
    }

    public static void ensureNamedScorePresentSlot(MockWorld level, Object slotRef) {
        NamedScoreRef ref = (NamedScoreRef) slotRef;
        ensureNamedScorePresent(level, ref.holder(), ref.objective());
    }

    public static int resetNamedScoreSlot(MockWorld level, Object slotRef) {
        NamedScoreRef ref = (NamedScoreRef) slotRef;
        return resetNamedScore(level, ref.holder(), ref.objective());
    }

    // ---- Stage 3B: Shadow Spill Frame + callbackSeq Optimistic Reload Guard (Mock World Parity) ----

    private static final JitExecState.SpillDrainHook MOCK_DRAIN_HOOK = MockRuntimeOps::drainPendingSpillsForState;

    private static final MockWorld.ShadowSpillInterceptor MOCK_SCORE_INTERCEPTOR = (world, objective) -> {
        Object raw = world.getActiveSpillState();
        if (!(raw instanceof JitExecState active)) {
            return;
        }
        if (active.nonDummyActiveCount > 0 || objective == null || !world.isCriterionObjective(objective)) {
            drainPendingSpills(world);
        }
    };

    private static boolean hasNonDummyObjective(MockWorld level, ShadowSpillMeta meta) {
        if (meta.staticHasNonDummy()) {
            return true;
        }
        String[] objs = meta.allObjectives();
        for (int i = 0; i < objs.length; i++) {
            String o = objs[i];
            if (level.isCriterionObjective(o) || level.isObjectiveMissing(o)) {
                return true;
            }
        }
        return false;
    }

    public static int beginShadowSpill(
            JitExecState state,
            MockWorld level,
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
        Object prevRaw = level.getActiveSpillState();
        if (prevRaw != null && prevRaw != state) {
            drainPendingSpills(level);
            prevRaw = null;
        }
        int d = state.spillDepth;
        if (d >= JitExecState.MAX_SHADOW_SPILL_DEPTH) {
            drainPendingSpills(level);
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
        boolean nonDummy = hasNonDummyObjective(level, meta);
        state.spillSlotsMeta[d] = meta;
        state.spillDirtyMasks[d] = dirtyMaskF;
        state.spillPresentMasks[d] = presentMask;
        state.spillBases[d] = base;
        state.spillCounts[d] = k;
        state.spillLevels[d] = level;
        state.spillLevel = level;
        state.spillPrevSentinels[d] = prevRaw;
        state.spillHasNonDummy[d] = nonDummy;
        if (nonDummy) {
            state.nonDummyActiveCount++;
        }
        state.spillDepth = d + 1;
        state.spillDrainHook = MOCK_DRAIN_HOOK;
        level.setActiveSpillState(state);
        level.setShadowSpillInterceptor(MOCK_SCORE_INTERCEPTOR);
        return (dirtyMaskF != 0L) ? base : -1;
    }

    public static boolean endShadowSpill(
            JitExecState state,
            MockWorld level,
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
                if (level != null) {
                    level.setActiveSpillState(prev);
                    if (prev == null) {
                        level.setShadowSpillInterceptor(null);
                    }
                }
            }
            return false;
        }
        if (state.spillDepth > 0) {
            drainPendingSpillsForState(state);
        }
        return true;
    }

    public static void drainPendingSpills(MockWorld world) {
        if (world == null) {
            return;
        }
        Object raw = world.getActiveSpillState();
        if (!(raw instanceof JitExecState st)) {
            return;
        }
        drainStateFrames(world, st);
    }

    public static void drainPendingSpillsForState(JitExecState st) {
        if (st == null || st.spillDepth <= 0) {
            return;
        }
        MockWorld world = (st.spillLevel instanceof MockWorld mw) ? mw : null;
        if (world == null) {
            for (int d = st.spillDepth - 1; d >= 0; d--) {
                if (st.spillLevels[d] instanceof MockWorld mw) {
                    world = mw;
                    break;
                }
            }
        }
        drainStateFrames(world, st);
    }

    private static void drainStateFrames(MockWorld world, JitExecState st) {
        int savedDepth = st.spillDepth;
        // Detach FIRST before touching MockWorld scoreboards (reentrancy-safe!)
        if (world != null && world.getActiveSpillState() == st) {
            world.setActiveSpillState(null);
            world.setShadowSpillInterceptor(null);
        }
        st.spillDepth = 0;
        st.nonDummyActiveCount = 0;
        st.callbackSeq++;

        if (savedDepth <= 0) {
            st.spillLevel = null;
            return;
        }

        // Zero-alloc fast path for the overwhelmingly common single-frame shadow spill case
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
            MockWorld lvl = (levelObj0 instanceof MockWorld mw)
                    ? mw
                    : (fallbackLevel instanceof MockWorld mw2 ? mw2 : world);
            if (lvl == null) {
                return;
            }
            int[] valsCopy = null;
            if ((dirty0 & present0) != 0L && count0 > 0) {
                valsCopy = new int[count0];
                System.arraycopy(st.spillVals, base0, valsCopy, 0, count0);
            }
            PromotedSlot[] slots = meta.flushSlots();
            int[] slotIndices = meta.flushSlotIndices();
            for (int j = 0; j < slots.length; j++) {
                long bit = 1L << slotIndices[j];
                if ((dirty0 & bit) == 0L) continue;
                PromotedSlot ps = slots[j];
                if ((present0 & bit) != 0L) {
                    int val = (valsCopy != null && j < valsCopy.length) ? valsCopy[j] : 0;
                    setNamedScore(lvl, ps.holderName(), ps.objective(), val);
                } else {
                    resetNamedScore(lvl, ps.holderName(), ps.objective());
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
            MockWorld lvl = (levels[d] instanceof MockWorld mw)
                    ? mw
                    : (fallbackLevel instanceof MockWorld mw2 ? mw2 : world);
            if (lvl == null) continue;

            long present = presentMasks[d];
            int base = bases[d];
            PromotedSlot[] slots = meta.flushSlots();
            int[] slotIndices = meta.flushSlotIndices();
            for (int j = 0; j < slots.length; j++) {
                long bit = 1L << slotIndices[j];
                if ((dirty & bit) == 0L) continue;
                PromotedSlot ps = slots[j];
                if ((present & bit) != 0L) {
                    int val = (valsCopy != null && base + j < valsCopy.length) ? valsCopy[base + j] : 0;
                    setNamedScore(lvl, ps.holderName(), ps.objective(), val);
                } else {
                    resetNamedScore(lvl, ps.holderName(), ps.objective());
                }
            }
        }
    }

    public static int getEntityScore(MockWorld level, MockEntity entity, String objective) {
        return entity == null ? 0 : level.getScore(entity.name(), objective);
    }

    public static boolean hasEntityScore(MockWorld level, MockEntity entity, String objective) {
        return entity != null && level.hasScore(entity.name(), objective);
    }

    public static void setEntityScore(MockWorld level, MockEntity entity, String objective, int value) {
        if (entity != null) level.setScoreChecked(entity.name(), objective, value);
    }

    public static boolean setEntityScoreChecked(MockWorld level, MockEntity entity, String objective, int value) {
        if (entity == null) return false;
        return level.setScoreChecked(entity.name(), objective, value);
    }

    public static void ensureEntityScorePresent(MockWorld level, MockEntity entity, String objective) {
        if (entity != null && !level.isObjectiveMissing(objective) && !level.hasScore(entity.name(), objective)) {
            level.setScore(entity.name(), objective, 0);
        }
    }

    public static int resetEntityScore(MockWorld level, MockEntity entity, String objective) {
        if (entity != null) {
            level.resetScore(entity.name(), objective);
            return 1;
        }
        return 0;
    }

    public static int enableNamedTrigger(MockWorld level, String holder, String objective) {
        level.enableTrigger(holder, objective);
        return 1;
    }

    public static int enableEntityTrigger(MockWorld level, MockEntity entity, String objective) {
        if (entity != null) {
            level.enableTrigger(entity.name(), objective);
            return 1;
        }
        return 0;
    }

    public static boolean hasSelectedScore(
            MockWorld level,
            MockEntity exec,
            double x, double y, double z,
            Object selectorPlanObj,
            String objective
    ) {
        if (level == null || !(selectorPlanObj instanceof SelectorPlan plan)) return false;
        List<MockEntity> entities = level.selectEntities(plan, exec, x, y, z, true);
        if (entities.size() != 1) return false;
        return hasEntityScore(level, entities.get(0), objective);
    }

    public static int getSelectedScore(
            MockWorld level,
            MockEntity exec,
            double x, double y, double z,
            Object selectorPlanObj,
            String objective
    ) {
        if (level == null || !(selectorPlanObj instanceof SelectorPlan plan)) return 0;
        List<MockEntity> entities = level.selectEntities(plan, exec, x, y, z, true);
        if (entities.size() != 1) return 0;
        return getEntityScore(level, entities.get(0), objective);
    }

    private static String unwrapObjectiveSlot(Object objRef) {
        if (objRef instanceof ObjectiveRef ref) return ref.objective();
        return (objRef instanceof String s) ? s : null;
    }

    public static boolean hasEntityScoreSlot(MockWorld level, MockEntity entity, Object objRef) {
        String obj = unwrapObjectiveSlot(objRef);
        return obj != null && hasEntityScore(level, entity, obj);
    }

    public static int getEntityScoreSlot(MockWorld level, MockEntity entity, Object objRef) {
        String obj = unwrapObjectiveSlot(objRef);
        return obj == null ? 0 : getEntityScore(level, entity, obj);
    }

    public static void setEntityScoreSlot(MockWorld level, MockEntity entity, Object objRef, int value) {
        String obj = unwrapObjectiveSlot(objRef);
        if (obj != null) setEntityScore(level, entity, obj, value);
    }

    public static boolean setEntityScoreCheckedSlot(MockWorld level, MockEntity entity, Object objRef, int value) {
        String obj = unwrapObjectiveSlot(objRef);
        return obj != null && setEntityScoreChecked(level, entity, obj, value);
    }

    public static void addEntityScoreSlot(MockWorld level, MockEntity entity, Object objRef, int delta) {
        String obj = unwrapObjectiveSlot(objRef);
        if (entity != null && obj != null && level.isObjectiveWritable(obj)) {
            level.setScoreChecked(entity.name(), obj, level.getScore(entity.name(), obj) + delta);
        }
    }

    public static long addEntityScoreCheckedSlot(MockWorld level, MockEntity entity, Object objRef, int delta) {
        String obj = unwrapObjectiveSlot(objRef);
        if (entity == null || obj == null || !level.isObjectiveWritable(obj)) return 0L;
        int next = level.getScore(entity.name(), obj) + delta;
        if (!level.setScoreChecked(entity.name(), obj, next)) return 0L;
        return (1L << 32) | (next & 0xFFFFFFFFL);
    }

    public static void ensureEntityScorePresentSlot(MockWorld level, MockEntity entity, Object objRef) {
        String obj = unwrapObjectiveSlot(objRef);
        if (obj != null) ensureEntityScorePresent(level, entity, obj);
    }

    public static int resetEntityScoreSlot(MockWorld level, MockEntity entity, Object objRef) {
        String obj = unwrapObjectiveSlot(objRef);
        return obj == null ? 0 : resetEntityScore(level, entity, obj);
    }

    public static int enableEntityTriggerSlot(MockWorld level, MockEntity entity, Object objRef) {
        String obj = unwrapObjectiveSlot(objRef);
        return obj == null ? 0 : enableEntityTrigger(level, entity, obj);
    }

    public static boolean hasSelectedScoreSlot(
            MockWorld level, MockEntity exec, double x, double y, double z, Object selectorPlanObj, Object objRef
    ) {
        String obj = unwrapObjectiveSlot(objRef);
        return obj != null && hasSelectedScore(level, exec, x, y, z, selectorPlanObj, obj);
    }

    public static int getSelectedScoreSlot(
            MockWorld level, MockEntity exec, double x, double y, double z, Object selectorPlanObj, Object objRef
    ) {
        String obj = unwrapObjectiveSlot(objRef);
        return obj == null ? 0 : getSelectedScore(level, exec, x, y, z, selectorPlanObj, obj);
    }

    public static boolean isObjectiveWritableSlot(MockWorld level, Object objRef) {
        String obj = unwrapObjectiveSlot(objRef);
        return obj != null && isObjectiveWritable(level, obj);
    }

    public static int checkScoreMatchesSlot(
            MockWorld level, MockEntity exec, double x, double y, double z,
            Object holderObj, Object objRef, Object rangeObj
    ) {
        return checkScoreMatches(level, exec, x, y, z, holderObj, unwrapObjectiveSlot(objRef), rangeObj);
    }

    public static int checkScoreCompareSlot(
            MockWorld level, MockEntity exec, double x, double y, double z,
            Object lHolderObj, Object lObjRef, int cmpOrd, Object rHolderObj, Object rObjRef
    ) {
        return checkScoreCompare(level, exec, x, y, z, lHolderObj, unwrapObjectiveSlot(lObjRef),
                cmpOrd, rHolderObj, unwrapObjectiveSlot(rObjRef));
    }

    @SuppressWarnings("unchecked")
    public static void scoreOpComplex(
            JitExecState state,
            MockWorld level,
            MockEntity exec,
            double x, double y, double z,
            Object dstSlotObj,
            int opOrdinal,
            Object rhsExprObj,
            Object[] macroArgs,
            Object paramNamesObj
    ) {
        ScoreSlot dst = (ScoreSlot) dstSlotObj;
        ScoreArithKind kind = ScoreArithKind.values()[opOrdinal];
        Expr rhs = (Expr) rhsExprObj;
        List<String> paramNames = (List<String>) paramNamesObj;

        List<String> dstHolders = resolveScoreHolders(dst.holder(), level, exec, x, y, z, macroArgs, paramNames);
        if (dstHolders.isEmpty()) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        String obj = resolveSlotObjective(dst, macroArgs, paramNames);
        if (obj == null) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        boolean isReadOrMeta = (kind == ScoreArithKind.GET || kind == ScoreArithKind.ENABLE || kind == ScoreArithKind.RESET);
        if (isReadOrMeta ? level.isObjectiveMissing(obj) : !level.isObjectiveWritable(obj)) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        boolean anySuccess = false;
        int lastVal = 0;
        if (!isReadOrMeta && kind != ScoreArithKind.SET
                && rhs instanceof Expr.Load ld && ld.loc() instanceof StateLoc.Score sr) {
            String srcObj = resolveSlotObjective(sr.slot(), macroArgs, paramNames);
            if (srcObj == null || level.isObjectiveMissing(srcObj)
                    || (kind == ScoreArithKind.SWAP && !level.isObjectiveWritable(srcObj))) {
                state.lastSuccess = false;
                state.lastResult = 0;
                return;
            }
            List<String> srcHolders = resolveScoreHolders(sr.slot().holder(), level, exec, x, y, z, macroArgs, paramNames);
            if (srcHolders.isEmpty()) {
                state.lastSuccess = false;
                state.lastResult = 0;
                return;
            }
            for (String h : dstHolders) {
                if (!level.hasScore(h, obj)) level.setScore(h, obj, 0);
                for (String sh : srcHolders) {
                    if (!level.hasScore(sh, srcObj)) level.setScore(sh, srcObj, 0);
                    int l = level.getScore(h, obj);
                    int r = level.getScore(sh, srcObj);
                    switch (kind) {
                        case ASSIGN -> { level.setScore(h, obj, r); anySuccess = true; lastVal = r; }
                        case ADD -> { int v = l + r; level.setScore(h, obj, v); anySuccess = true; lastVal = v; }
                        case SUB -> { int v = l - r; level.setScore(h, obj, v); anySuccess = true; lastVal = v; }
                        case MUL -> { int v = l * r; level.setScore(h, obj, v); anySuccess = true; lastVal = v; }
                        case DIV -> {
                            if (r != 0) {
                                int v = Math.floorDiv(l, r);
                                level.setScore(h, obj, v); anySuccess = true; lastVal = v;
                            }
                        }
                        case MOD -> {
                            if (r != 0) {
                                int v = Math.floorMod(l, r);
                                level.setScore(h, obj, v); anySuccess = true; lastVal = v;
                            }
                        }
                        case MIN -> { int v = Math.min(l, r); level.setScore(h, obj, v); anySuccess = true; lastVal = v; }
                        case MAX -> { int v = Math.max(l, r); level.setScore(h, obj, v); anySuccess = true; lastVal = v; }
                        case SWAP -> {
                            level.setScore(h, obj, r);
                            level.setScore(sh, srcObj, l);
                            anySuccess = true; lastVal = r;
                        }
                        default -> {}
                    }
                }
            }
            state.lastSuccess = anySuccess;
            state.lastResult = anySuccess ? lastVal : 0;
            return;
        }
        for (String h : dstHolders) {
            switch (kind) {
                case GET -> {
                    Integer v = level.getScoreRaw(h, obj);
                    if (v != null) { anySuccess = true; lastVal = v; }
                }
                case ENABLE -> { level.enableTrigger(h, obj); anySuccess = true; lastVal = 1; }
                case RESET -> { level.resetScore(h, obj); anySuccess = true; lastVal = 1; }
                case SET, ASSIGN -> {
                    int v = asInt(evalExpr(rhs, level, exec, x, y, z, macroArgs, paramNames));
                    level.setScore(h, obj, v); anySuccess = true; lastVal = v;
                }
                case ADD -> {
                    int v = level.getScore(h, obj) + asInt(evalExpr(rhs, level, exec, x, y, z, macroArgs, paramNames));
                    level.setScore(h, obj, v); anySuccess = true; lastVal = v;
                }
                case SUB -> {
                    int v = level.getScore(h, obj) - asInt(evalExpr(rhs, level, exec, x, y, z, macroArgs, paramNames));
                    level.setScore(h, obj, v); anySuccess = true; lastVal = v;
                }
                case MUL -> {
                    int v = level.getScore(h, obj) * asInt(evalExpr(rhs, level, exec, x, y, z, macroArgs, paramNames));
                    level.setScore(h, obj, v); anySuccess = true; lastVal = v;
                }
                case DIV -> {
                    int r = asInt(evalExpr(rhs, level, exec, x, y, z, macroArgs, paramNames));
                    if (r != 0) {
                        int v = Math.floorDiv(level.getScore(h, obj), r);
                        level.setScore(h, obj, v); anySuccess = true; lastVal = v;
                    }
                }
                case MOD -> {
                    int r = asInt(evalExpr(rhs, level, exec, x, y, z, macroArgs, paramNames));
                    if (r != 0) {
                        int v = Math.floorMod(level.getScore(h, obj), r);
                        level.setScore(h, obj, v); anySuccess = true; lastVal = v;
                    }
                }
                case MIN -> {
                    int v = Math.min(level.getScore(h, obj), asInt(evalExpr(rhs, level, exec, x, y, z, macroArgs, paramNames)));
                    level.setScore(h, obj, v); anySuccess = true; lastVal = v;
                }
                case MAX -> {
                    int v = Math.max(level.getScore(h, obj), asInt(evalExpr(rhs, level, exec, x, y, z, macroArgs, paramNames)));
                    level.setScore(h, obj, v); anySuccess = true; lastVal = v;
                }
                case SWAP -> {
                    if (rhs instanceof Expr.Load ld && ld.loc() instanceof StateLoc.Score sr) {
                        List<String> shs = resolveScoreHolders(sr.slot().holder(), level, exec, x, y, z, macroArgs, paramNames);
                        String srcObj = resolveSlotObjective(sr.slot(), macroArgs, paramNames);
                        if (!shs.isEmpty() && srcObj != null) {
                            String sh = shs.get(0);
                            int a = level.getScore(h, obj);
                            int b = level.getScore(sh, srcObj);
                            level.setScore(h, obj, b);
                            level.setScore(sh, srcObj, a);
                            anySuccess = true; lastVal = b;
                        }
                    }
                }
            }
        }
        state.lastSuccess = anySuccess;
        state.lastResult = anySuccess ? lastVal : 0;
    }

    // ---- Selectors & Entities ----

    public static List selectEntities(
            MockWorld level,
            MockEntity exec,
            double x, double y, double z,
            Object selectorPlanObj,
            boolean snapshot
    ) {
        return level.selectEntities((SelectorPlan) selectorPlanObj, exec, x, y, z, snapshot);
    }

    public static List resolveEntityRelation(
            MockWorld level,
            MockEntity exec,
            Object relationObj,
            boolean snapshot
    ) {
        return level.resolveEntityRelation(exec, (EntityRelation) relationObj, snapshot);
    }

    @SuppressWarnings("unchecked")
    public static MockEntity resolveEntity(
            MockWorld level,
            MockEntity exec,
            double x, double y, double z,
            Object entityRefObj,
            Object[] macroArgs,
            Object paramNamesObj
    ) {
        return resolveEntityRef((EntityRef) entityRefObj, level, exec, x, y, z, macroArgs, (List<String>) paramNamesObj);
    }

    public static MockEntity resolveEntityByName(
            MockWorld level,
            MockEntity exec,
            double x, double y, double z,
            String targetName
    ) {
        return resolveMacroSingleEntity(level, exec, x, y, z, targetName);
    }

    public static int checkEntityItems(
            MockWorld level,
            MockEntity exec,
            double x, double y, double z,
            Object targetRefObj,
            String slotSpec,
            String itemPred
    ) {
        EntityRef ref = (EntityRef) targetRefObj;
        List<MockEntity> targets;
        if (ref instanceof EntityRef.Self || ref instanceof EntityRef.EntityLocal) {
            targets = exec == null ? List.of() : List.of(exec);
        } else {
            targets = level.selectEntities(((EntityRef.SingleSelector) ref).selector(), exec, x, y, z, false);
        }
        int total = 0;
        for (int i = 0; i < targets.size(); i++) {
            total += targets.get(i).countMatchingItems(slotSpec, itemPred);
        }
        return total;
    }

    public static int checkEntityItemsSlot(
            MockWorld level,
            MockEntity exec,
            double x, double y, double z,
            Object specObj
    ) {
        ItemCheckSpec spec = (ItemCheckSpec) specObj;
        return checkEntityItems(level, exec, x, y, z, spec.targetRef(), spec.slotSpec(), spec.itemPred());
    }

    public static int checkBlockItems(
            MockWorld level,
            double bx, double by, double bz,
            String slotSpec,
            String itemPred
    ) {
        return level.countBlockItems(bx, by, bz, slotSpec, itemPred);
    }

    public static int checkBlockItemsSlot(
            MockWorld level,
            double bx, double by, double bz,
            Object specObj
    ) {
        ItemCheckSpec spec = (ItemCheckSpec) specObj;
        return checkBlockItems(level, bx, by, bz, spec.slotSpec(), spec.itemPred());
    }

    public static boolean isChunkLoaded(MockWorld level, double x, double y, double z) {
        return level != null && level.isLoaded(x, y, z);
    }

    public static int countEntities(
            MockWorld level,
            MockEntity exec,
            double x, double y, double z,
            Object selectorPlanObj
    ) {
        return level.selectEntities((SelectorPlan) selectorPlanObj, exec, x, y, z, false).size();
    }

    public static boolean hasAnyEntity(
            MockWorld level,
            MockEntity exec,
            double x, double y, double z,
            Object selectorPlanObj
    ) {
        return !level.selectEntities((SelectorPlan) selectorPlanObj, exec, x, y, z, false).isEmpty();
    }

    public static double getEntityX(MockEntity e) { return e == null ? 0.0 : e.x(); }
    public static double getEntityY(MockEntity e) { return e == null ? 0.0 : e.y(); }
    public static double getEntityZ(MockEntity e) { return e == null ? 0.0 : e.z(); }
    public static float getEntityYaw(MockEntity e) { return e == null ? 0.0f : e.yaw(); }
    public static float getEntityPitch(MockEntity e) { return e == null ? 0.0f : e.pitch(); }

    @SuppressWarnings("unchecked")
    public static int readEntityField(
            JitExecState state,
            MockWorld level,
            MockEntity exec,
            double x, double y, double z,
            Object targetRefObj,
            Object fieldIdObj,
            double scale,
            Object[] macroArgs,
            Object paramNamesObj
    ) {
        MockEntity target = resolveEntityRef((EntityRef) targetRefObj, level, exec, x, y, z, macroArgs, (List<String>) paramNamesObj);
        if (target == null) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return 0;
        }
        int res = (int) Math.floor(target.readFieldNumeric((EntityFieldId) fieldIdObj) * scale);
        state.lastSuccess = true;
        state.lastResult = res;
        return res;
    }

    private static final EntityFieldId[] ENTITY_FIELD_VALUES = EntityFieldId.values();

    /** Direct unboxed decoupled field writes on an already-resolved entity local (ZERO AST eval, NO dirty sync!). */
    public static boolean writeEntityLocalFieldDouble(MockEntity target, int fieldOrdinal, double value) {
        return target != null && target.writeFieldUnchecked(ENTITY_FIELD_VALUES[fieldOrdinal], value);
    }

    public static boolean writeEntityLocalFieldFloat(MockEntity target, int fieldOrdinal, float value) {
        return target != null && target.writeFieldUnchecked(ENTITY_FIELD_VALUES[fieldOrdinal], value);
    }

    public static boolean writeEntityLocalFieldInt(MockEntity target, int fieldOrdinal, int value) {
        return target != null && target.writeFieldUnchecked(ENTITY_FIELD_VALUES[fieldOrdinal], value);
    }

    public static boolean writeEntityLocalFieldBool(MockEntity target, int fieldOrdinal, boolean value) {
        return target != null && target.writeFieldUnchecked(ENTITY_FIELD_VALUES[fieldOrdinal], value);
    }

    public static boolean writeEntityLocalFieldObj(MockWorld level, MockEntity target, int fieldOrdinal, Object value) {
        return target != null && target.writeFieldUnchecked(ENTITY_FIELD_VALUES[fieldOrdinal], value);
    }

    @SuppressWarnings("unchecked")
    public static boolean writeEntityFieldDouble(
            MockWorld level, MockEntity exec, double x, double y, double z,
            Object targetRefObj, int fieldOrdinal, double value,
            Object[] macroArgs, Object paramNamesObj
    ) {
        MockEntity target = resolveEntityRef((EntityRef) targetRefObj, level, exec, x, y, z, macroArgs, (List<String>) paramNamesObj);
        return target != null && target.writeFieldUnchecked(ENTITY_FIELD_VALUES[fieldOrdinal], value);
    }

    @SuppressWarnings("unchecked")
    public static boolean writeEntityFieldFloat(
            MockWorld level, MockEntity exec, double x, double y, double z,
            Object targetRefObj, int fieldOrdinal, float value,
            Object[] macroArgs, Object paramNamesObj
    ) {
        MockEntity target = resolveEntityRef((EntityRef) targetRefObj, level, exec, x, y, z, macroArgs, (List<String>) paramNamesObj);
        return target != null && target.writeFieldUnchecked(ENTITY_FIELD_VALUES[fieldOrdinal], value);
    }

    @SuppressWarnings("unchecked")
    public static boolean writeEntityFieldInt(
            MockWorld level, MockEntity exec, double x, double y, double z,
            Object targetRefObj, int fieldOrdinal, int value,
            Object[] macroArgs, Object paramNamesObj
    ) {
        MockEntity target = resolveEntityRef((EntityRef) targetRefObj, level, exec, x, y, z, macroArgs, (List<String>) paramNamesObj);
        return target != null && target.writeFieldUnchecked(ENTITY_FIELD_VALUES[fieldOrdinal], value);
    }

    @SuppressWarnings("unchecked")
    public static boolean writeEntityFieldBool(
            MockWorld level, MockEntity exec, double x, double y, double z,
            Object targetRefObj, int fieldOrdinal, boolean value,
            Object[] macroArgs, Object paramNamesObj
    ) {
        MockEntity target = resolveEntityRef((EntityRef) targetRefObj, level, exec, x, y, z, macroArgs, (List<String>) paramNamesObj);
        return target != null && target.writeFieldUnchecked(ENTITY_FIELD_VALUES[fieldOrdinal], value);
    }

    @SuppressWarnings("unchecked")
    public static boolean writeEntityFieldObj(
            MockWorld level, MockEntity exec, double x, double y, double z,
            Object targetRefObj, int fieldOrdinal, Object value,
            Object[] macroArgs, Object paramNamesObj
    ) {
        MockEntity target = resolveEntityRef((EntityRef) targetRefObj, level, exec, x, y, z, macroArgs, (List<String>) paramNamesObj);
        return target != null && target.writeFieldUnchecked(ENTITY_FIELD_VALUES[fieldOrdinal], value);
    }

    /** Explicit sync fence ({@link OpRegistry#ENTITY_SYNC}): broadcasts accumulated field mutations once! */
    @SuppressWarnings("unchecked")
    public static void syncEntity(
            MockWorld level,
            MockEntity exec,
            double x, double y, double z,
            Object targetRefObj,
            Object[] macroArgs,
            Object paramNamesObj
    ) {
        MockEntity target = resolveEntityRef((EntityRef) targetRefObj, level, exec, x, y, z, macroArgs, (List<String>) paramNamesObj);
        if (target != null) target.markDirtySync();
    }

    /** Fast-path explicit sync fence ({@link OpRegistry#ENTITY_LOCAL_SYNC}) on an entity local! */
    public static void syncEntityLocal(MockEntity target) {
        if (target != null) target.markDirtySync();
    }

    @SuppressWarnings("unchecked")
    public static void teleportEntity(
            JitExecState state,
            MockWorld level,
            MockEntity exec,
            double x, double y, double z,
            Object targetRefObj,
            double tx, double ty, double tz,
            float tyaw, float tpitch,
            boolean hasRot,
            Object[] macroArgs,
            Object paramNamesObj
    ) {
        List<MockEntity> targets = resolveEntities(
                (EntityRef) targetRefObj, level, exec, x, y, z, macroArgs, (List<String>) paramNamesObj);
        if (targets.isEmpty()) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        for (int i = 0; i < targets.size(); i++) {
            MockEntity target = targets.get(i);
            target.setPos(tx, ty, tz);
            if (hasRot) target.setRot(tyaw, tpitch);
            target.markDirtySync();
        }
        state.lastSuccess = true;
        state.lastResult = targets.size();
    }

    public static MockEntity summonEntity(
            JitExecState state,
            MockWorld level,
            double x, double y, double z,
            Object entityTypeIdObj
    ) {
        ResourceId typeId = (ResourceId) entityTypeIdObj;
        return level.spawnEntity(typeId.toString(), "summoned_" + level.allEntities().size(), x, y, z);
    }

    @SuppressWarnings("unchecked")
    public static void rotateEntity(
            JitExecState state,
            MockWorld level,
            MockEntity exec,
            double x, double y, double z,
            Object targetRefObj,
            float yaw, float pitch,
            boolean yawRel, boolean pitchRel,
            Object[] macroArgs,
            Object paramNamesObj
    ) {
        MockEntity target = resolveEntityRef((EntityRef) targetRefObj, level, exec, x, y, z, macroArgs, (List<String>) paramNamesObj);
        if (target == null) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        target.setRot(yaw, pitch);
        target.markDirtySync();
        state.lastSuccess = true;
        state.lastResult = 1;
    }

    @SuppressWarnings("unchecked")
    public static void killEntities(
            JitExecState state,
            MockWorld level,
            MockEntity exec,
            double x, double y, double z,
            Object targetRefObj,
            Object[] macroArgs,
            Object paramNamesObj
    ) {
        EntityRef ref = (EntityRef) targetRefObj;
        List<MockEntity> targets;
        if (ref instanceof EntityRef.Self || ref instanceof EntityRef.EntityLocal) {
            targets = exec == null ? List.of() : List.of(exec);
        } else if (ref instanceof EntityRef.SingleSelector ss) {
            targets = level.selectEntities(ss.selector(), exec, x, y, z, true);
        } else {
            MockEntity e = resolveEntityRef(ref, level, exec, x, y, z, macroArgs, (List<String>) paramNamesObj);
            targets = e == null ? List.of() : List.of(e);
        }
        int killed = 0;
        for (int i = 0; i < targets.size(); i++) {
            MockEntity e = targets.get(i);
            if (e.alive()) {
                e.setAlive(false);
                killed++;
            }
        }
        state.lastSuccess = killed > 0;
        state.lastResult = killed;
    }

    public static boolean evalFunctionPredicate(
            JitExecState state,
            MockWorld level,
            Object calleeObj
    ) {
        if (!(state.runtimeHost instanceof TieredJitEngine engine)) return false;
        Callee callee = (Callee) calleeObj;
        MockEntity exec = (MockEntity) state.matExecutor;
        boolean matched = false;
        List<ResourceId> targets = (callee instanceof Callee.Tag t)
                ? engine.currentPack().tagTargets(t.tagId())
                : List.of(((Callee.Direct) callee).target());
        for (int i = 0; i < targets.size(); i++) {
            JitExecState sub = new JitExecState();
            sub.reset(state.remainingQuota, state.remainingForks, state.strictQuota);
            sub.runtimeHost = engine;
            MockWorld activeLevel = (state.matLevel instanceof MockWorld mw) ? mw : level;
            engine.execute(targets.get(i), sub, activeLevel, exec,
                    state.matX, state.matY, state.matZ, state.matYaw, state.matPitch,
                    state.matAnchor);
            state.remainingQuota = sub.remainingQuota;
            state.remainingForks = sub.remainingForks;
            if (sub.hasReturned && sub.returnValue != 0) matched = true;
        }
        return matched;
    }

    public static void modifyTag(
            JitExecState state,
            MockWorld level,
            MockEntity exec,
            double x, double y, double z,
            Object targetRefObj,
            String tag,
            boolean add
    ) {
        EntityRef ref = (EntityRef) targetRefObj;
        List<MockEntity> targets;
        if (ref instanceof EntityRef.Self || ref instanceof EntityRef.EntityLocal) {
            targets = exec == null ? List.of() : List.of(exec);
        } else {
            targets = level.selectEntities(((EntityRef.SingleSelector) ref).selector(), exec, x, y, z, true);
        }
        int changed = 0;
        for (int i = 0; i < targets.size(); i++) {
            MockEntity e = targets.get(i);
            boolean ok = add ? level.addEntityTag(e, tag) : level.removeEntityTag(e, tag);
            if (ok) changed++;
        }
        state.lastSuccess = changed > 0;
        state.lastResult = changed;
    }

    // ---- Blocks & Predicates ----

    public static boolean checkBlock(JitExecState state, MockWorld level, double x, double y, double z, Object blockMatcherObj) {
        return level.matchesBlock(x, y, z, (BlockMatcher) blockMatcherObj);
    }

    public static boolean checkBlockDynamic(JitExecState state, MockWorld level, double x, double y, double z, String matcherRaw) {
        if (matcherRaw == null || matcherRaw.isEmpty()) return false;
        return level.matchesBlock(x, y, z, BlockMatcher.parse(matcherRaw));
    }

    public static boolean evalPredicateById(
            JitExecState state,
            MockWorld level,
            MockEntity exec,
            double x, double y, double z,
            Object predIdObj
    ) {
        ResourceId rid = (predIdObj instanceof PredicateCacheSlot slot) ? slot.resourceId() : (ResourceId) predIdObj;
        if (rid != null && state.runtimeHost instanceof TieredJitEngine engine) {
            PredExpr expr = engine.currentPack().predicate(rid);
            if (expr != null) return evalPredInternal(expr, level, exec);
        }
        return false;
    }

    private static boolean evalPredInternal(PredExpr pred, MockWorld level, MockEntity exec) {
        if (pred instanceof PredExpr.RandomChance rc) {
            return rc.probability() >= 1.0 || (rc.probability() > 0.0 && Math.random() < rc.probability());
        }
        if (pred instanceof PredExpr.Inverted inv) return !evalPredInternal(inv.term(), level, exec);
        if (pred instanceof PredExpr.AllOf a) return a.terms().stream().allMatch(t -> evalPredInternal(t, level, exec));
        if (pred instanceof PredExpr.AnyOf a) return a.terms().stream().anyMatch(t -> evalPredInternal(t, level, exec));
        if (pred instanceof PredExpr.ValueCheck vc) {
            String holder = vc.slot().holder() instanceof ScoreHolder.Named n ? n.name() : (exec != null ? exec.name() : null);
            if (holder == null) return false;
            Integer v = level.getScoreRaw(holder, vc.slot().objective());
            return v != null && vc.range().matches(v);
        }
        if (pred instanceof PredExpr.EntityProps ep) {
            if (exec == null || !exec.alive()) return false;
            if (ep.entityType() != null && !exec.type().equals(ep.entityType())) return false;
            for (String t : ep.requiredTags()) if (!exec.hasTag(t)) return false;
            for (String t : ep.excludedTags()) if (exec.hasTag(t)) return false;
            if (ep.onGround() != null && exec.onGround() != ep.onGround()) return false;
            if (ep.sneaking() != null && exec.sneaking() != ep.sneaking()) return false;
            for (var s : ep.scores().entrySet()) {
                Integer v = level.getScoreRaw(exec.name(), s.getKey());
                if (v == null || !s.getValue().matches(v)) return false;
            }
            return true;
        }
        return false;
    }

    public static boolean entityDataExists(
            MockWorld level,
            MockEntity exec,
            double x, double y, double z,
            Object targetRefObj,
            Object pathObj
    ) {
        return entityDataExists(level, exec, x, y, z, targetRefObj, pathObj, null, List.of());
    }

    @SuppressWarnings("unchecked")
    public static boolean entityDataExists(
            MockWorld level,
            MockEntity exec,
            double x, double y, double z,
            Object targetRefObj,
            Object pathObj,
            Object[] macroArgs,
            Object paramNamesObj
    ) {
        List<String> params = paramNamesObj instanceof List<?> l ? (List<String>) l : List.of();
        MockEntity e = resolveEntityRef((EntityRef) targetRefObj, level, exec, x, y, z, macroArgs, params);
        CompiledPath path = resolveCompiledPath((CompiledPath) pathObj, macroArgs, params);
        return e != null && path != null && MockWorld.readPath(e.customData(), path) != null;
    }

    public static int entityDataCount(
            MockWorld level,
            MockEntity exec,
            double x, double y, double z,
            Object entityRefObj,
            Object compiledPathObj
    ) {
        return entityDataCount(level, exec, x, y, z, entityRefObj, compiledPathObj, null, List.of());
    }

    @SuppressWarnings("unchecked")
    public static int entityDataCount(
            MockWorld level,
            MockEntity exec,
            double x, double y, double z,
            Object entityRefObj,
            Object compiledPathObj,
            Object[] macroArgs,
            Object paramNamesObj
    ) {
        if (level == null || !(entityRefObj instanceof EntityRef ref) || !(compiledPathObj instanceof CompiledPath rawPath)) {
            return 0;
        }
        List<String> params = paramNamesObj instanceof List<?> l ? (List<String>) l : List.of();
        CompiledPath path = resolveCompiledPath(rawPath, macroArgs, params);
        if (path == null) return 0;
        MockEntity target;
        if (ref instanceof EntityRef.Self || ref instanceof EntityRef.EntityLocal) {
            target = exec;
        } else if (ref instanceof EntityRef.SingleSelector ss) {
            List<MockEntity> list = level.selectEntities(ss.selector(), exec, x, y, z, false);
            target = list.size() == 1 ? list.get(0) : null;
        } else {
            target = resolveEntityRef(ref, level, exec, x, y, z, macroArgs, params);
        }
        return target == null ? 0 : target.countEntityPath(path);
    }

    // ---- Command Storage & CaptureResult Sink ----

    public static boolean storageExists(MockWorld level, Object nsObj, Object pathObj) {
        return storageExists(level, nsObj, pathObj, null, List.of());
    }

    @SuppressWarnings("unchecked")
    public static boolean storageExists(
            MockWorld level, Object nsObj, Object pathObj, Object[] macroArgs, Object paramNamesObj
    ) {
        List<String> params = paramNamesObj instanceof List<?> l ? (List<String>) l : List.of();
        ResourceId ns = resolveStorageId(nsObj, macroArgs, params);
        CompiledPath path = resolveCompiledPath((CompiledPath) pathObj, macroArgs, params);
        return ns != null && path != null && level.storagePathExists(ns, path);
    }

    public static Object readStorageObject(MockWorld level, Object nsObj, Object pathObj) {
        if (level == null || !(nsObj instanceof ResourceId ns) || !(pathObj instanceof CompiledPath path)) {
            return null;
        }
        NbtValue nv = level.getStoragePath(ns, path);
        return nv == null ? null : nv.deepCopy();
    }

    @SuppressWarnings("unchecked")
    public static Object evalNbtTemplate(
            MockWorld level,
            MockEntity exec,
            double x, double y, double z,
            Object templateObj,
            Object[] macroArgs,
            Object paramNamesObj
    ) {
        if (level == null || !(templateObj instanceof NbtValueExpr nbtExpr)) return null;
        return evalNbtExpr(nbtExpr, level, exec, x, y, z, macroArgs, (List<String>) paramNamesObj);
    }

    public static int storageDataCount(MockWorld level, Object storageIdObj, Object compiledPathObj) {
        return storageDataCount(level, storageIdObj, compiledPathObj, null, List.of());
    }

    @SuppressWarnings("unchecked")
    public static int storageDataCount(
            MockWorld level, Object storageIdObj, Object compiledPathObj, Object[] macroArgs, Object paramNamesObj
    ) {
        if (level == null || !(compiledPathObj instanceof CompiledPath rawPath)) {
            return 0;
        }
        List<String> params = paramNamesObj instanceof List<?> l ? (List<String>) l : List.of();
        ResourceId ns = resolveStorageId(storageIdObj, macroArgs, params);
        CompiledPath path = resolveCompiledPath(rawPath, macroArgs, params);
        if (ns == null || path == null) return 0;
        return level.countStoragePath(ns, path);
    }

    @SuppressWarnings("unchecked")
    public static void storageAccess(
            JitExecState state,
            MockWorld level,
            MockEntity exec,
            double x, double y, double z,
            Object nsObj,
            Object pathObj,
            int opOrdinal,
            Object valueExprObj,
            double scale,
            Object[] macroArgs,
            Object paramNamesObj
    ) {
        List<String> paramNames = paramNamesObj instanceof List<?> l ? (List<String>) l : List.of();
        ResourceId ns = resolveStorageId(nsObj, macroArgs, paramNames);
        CompiledPath path = resolveCompiledPath((CompiledPath) pathObj, macroArgs, paramNames);
        if (ns == null || path == null) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        StorageOpKind op = StorageOpKind.values()[opOrdinal];
        if (op == StorageOpKind.GET) {
            NbtValue v = level.getStoragePath(ns, path);
            if (v != null && (Double.isNaN(scale) || v.isNumeric())) {
                state.lastSuccess = true;
                state.lastResult = v.dataGetResult(scale);
            } else {
                state.lastSuccess = false;
                state.lastResult = 0;
            }
            return;
        }
        if (op == StorageOpKind.REMOVE) {
            boolean ok = level.modifyStoragePath(ns, path, StorageOpKind.REMOVE, null);
            state.lastSuccess = ok;
            state.lastResult = ok ? 1 : 0;
            return;
        }
        NbtValue val = evalNbtExpr((NbtValueExpr) valueExprObj, level, exec, x, y, z, macroArgs, paramNames);
        if (val == null) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        boolean ok = level.modifyStoragePath(ns, path, op, val, op == StorageOpKind.INSERT ? (int) scale : 0);
        state.lastSuccess = ok;
        state.lastResult = ok ? 1 : 0;
    }

    public static void commitStoreSink(
            MockWorld level,
            MockEntity exec,
            double x, double y, double z,
            Object sinkLocObj,
            Object numTypeObj,
            double scale,
            int val
    ) {
        commitStoreSink(level, exec, x, y, z, sinkLocObj, numTypeObj, scale, val, null, List.of());
    }

    @SuppressWarnings("unchecked")
    public static void commitStoreSink(
            MockWorld level,
            MockEntity exec,
            double x, double y, double z,
            Object sinkLocObj,
            Object numTypeObj,
            double scale,
            int val,
            Object[] macroArgs,
            Object paramNamesObj
    ) {
        List<String> params = paramNamesObj instanceof List<?> l ? (List<String>) l : List.of();
        StateLoc sink = (StateLoc) sinkLocObj;
        NumericType numType = (NumericType) numTypeObj;
        if (sink instanceof StateLoc.Score st) {
            String obj = resolveSlotObjective(st.slot(), macroArgs, params);
            if (obj == null) return;
            for (String h : resolveScoreHolders(st.slot().holder(), level, exec, x, y, z, macroArgs, params)) {
                level.setScore(h, obj, val);
            }
        } else if (sink instanceof StateLoc.Storage st) {
            CompiledPath path = resolveCompiledPath(st.path(), macroArgs, params);
            if (path != null) {
                level.setStoragePath(st.ns(), path, numType.boxScaled(val, scale));
            }
        } else if (sink instanceof StateLoc.EntityField ef) {
            MockEntity e = resolveEntityRef(ef.entity(), level, exec, x, y, z, macroArgs, params);
            if (e != null) {
                e.writeFieldUnchecked(ef.field(), numType.boxScaled(val, scale));
                e.markDirtySync();
            }
        } else if (sink instanceof StateLoc.EntityPath ep) {
            MockEntity e = resolveEntityRef(ep.entity(), level, exec, x, y, z, macroArgs, params);
            CompiledPath path = resolveCompiledPath(ep.path(), macroArgs, params);
            if (e != null && path != null) {
                MockWorld.writeCompoundPath(e.customData(), path, numType.boxScaled(val, scale), StorageOpKind.SET, 0);
                e.markDirtySync();
            }
        } else if (sink instanceof StateLoc.BlockPath bp) {
            int[] bpos = evalCoordBlockPos(bp.pos(), x, y, z);
            NbtValue.NbtCompound cmp = level.getOrCreateBlockData(bpos[0], bpos[1], bpos[2]);
            MockWorld.writeCompoundPath(cmp, bp.path(), numType.boxScaled(val, scale), StorageOpKind.SET, 0);
        } else if (sink instanceof StateLoc.Bossbar bb) {
            int[] bar = level.getOrCreateBossbar(bb.id());
            if (bb.isMax()) bar[1] = Math.max(1, val);
            else bar[0] = val;
        }
    }

    // ---- Macro Argument Binding & Coercion ----

    @SuppressWarnings("unchecked")
    public static Object[] extractMacroArgs(
            MockWorld level,
            MockEntity exec,
            double x, double y, double z,
            Object descObj,
            Object[] boundArgVals,
            Object[] callerArgs,
            Object callerParamNamesObj
    ) {
        SemanticToCfgLowerer.MacroCallDesc desc = (SemanticToCfgLowerer.MacroCallDesc) descObj;
        List<String> callerParams = (List<String>) callerParamNamesObj;
        List<String> targetParams = desc.targetParamNames();
        Object[] out = new Object[targetParams.size()];

        NbtValue.NbtCompound storageCmp = null;
        if (desc.argStorageNs() != null) {
            CompiledPath sp = resolveCompiledPath(desc.argStoragePath() == null ? CompiledPath.ROOT : desc.argStoragePath(), callerArgs, callerParams);
            NbtValue raw = sp == null ? null : level.getStoragePath(desc.argStorageNs(), sp);
            if (raw instanceof NbtValue.NbtCompound cmp) storageCmp = cmp;
        }
        NbtValue.NbtCompound entityCmp = null;
        if (desc.argEntityTarget() != null) {
            MockEntity ent = resolveEntityRef(desc.argEntityTarget(), level, exec, x, y, z, callerArgs, callerParams);
            if (ent != null) {
                CompiledPath ep = resolveCompiledPath(desc.argEntityPath() == null ? CompiledPath.ROOT : desc.argEntityPath(), callerArgs, callerParams);
                NbtValue raw = ep == null ? null : (ep.isEmpty() ? ent.customData() : MockWorld.readPath(ent.customData(), ep));
                if (raw instanceof NbtValue.NbtCompound cmp) entityCmp = cmp;
            }
        }

        List<String> boundNames = desc.boundArgNames();
        for (int i = 0; i < targetParams.size(); i++) {
            String name = targetParams.get(i);
            int bIdx = boundNames.indexOf(name);
            if (boundArgVals != null && bIdx >= 0 && bIdx < boundArgVals.length) {
                Object v = boundArgVals[bIdx];
                out[i] = (v instanceof NbtValue nv) ? nv.deepCopy() : v;
            } else if (storageCmp != null) {
                NbtValue nv = storageCmp.get(name);
                out[i] = nv == null ? null : nbtToJava(nv);
            } else if (entityCmp != null) {
                NbtValue nv = entityCmp.get(name);
                out[i] = nv == null ? null : nbtToJava(nv);
            }
        }
        return out;
    }

    public static int macroArgAsInt(Object[] args, int idx) {
        if (args == null || idx < 0 || idx >= args.length || args[idx] == null) return 0;
        Object v = args[idx];
        if (v instanceof Integer i) return i;
        if (v instanceof Number n) return n.intValue();
        if (v instanceof NbtValue nv) return nv.asInt();
        return Integer.parseInt(String.valueOf(v));
    }

    public static double macroArgAsDouble(Object[] args, int idx) {
        if (args == null || idx < 0 || idx >= args.length || args[idx] == null) return 0.0;
        Object v = args[idx];
        if (v instanceof Double d) return d;
        if (v instanceof Number n) return n.doubleValue();
        if (v instanceof NbtValue nv) return nv.asDouble();
        return Double.parseDouble(String.valueOf(v));
    }

    public static float macroArgAsFloat(Object[] args, int idx) {
        if (args == null || idx < 0 || idx >= args.length || args[idx] == null) return 0.0f;
        Object v = args[idx];
        if (v instanceof Float f) return f;
        if (v instanceof Number n) return n.floatValue();
        if (v instanceof NbtValue nv) return (float) nv.asDouble();
        return Float.parseFloat(String.valueOf(v));
    }

    public static String macroArgAsString(Object[] args, int idx) {
        if (args == null || idx < 0 || idx >= args.length || args[idx] == null) return "";
        Object v = args[idx];
        if (v instanceof String s) return s;
        if (v instanceof NbtValue nv) return nv.asString();
        return String.valueOf(v);
    }

    // ---- Visual/Audio, Per-Line Hybrid Macro, Opaque Barrier & Dynamic Macro Dispatch ----

    public static void invokeVisualAudio(JitExecState state, MockWorld level, int kindOrdinal, Object rawTextObj) {
        invokeOpaque(state, level, rawTextObj);
    }

    public static void invokeAnnotatedCommand(JitExecState state, MockWorld level, Object rawCmdOrSlot, boolean invalidatesBlockCache) {
        String rawCmd = (rawCmdOrSlot instanceof CommandCacheSlot slot) ? slot.rawCommand() : (String) rawCmdOrSlot;
        invokeAnnotatedCommand(state, level, rawCmd, invalidatesBlockCache);
    }

    public static void invokeAnnotatedCommand(JitExecState state, MockWorld level, String rawCmd, boolean invalidatesBlockCache) {
        MockWorld activeLevel = (state != null && state.matLevel instanceof MockWorld mw) ? mw : level;
        MockEntity exec = (MockEntity) state.matExecutor;
        AnchorKind anchor = AnchorKind.fromFlagBit(state.matAnchor);
        int[] res = activeLevel.executeAnnotatedCommand(
                exec, state.matX, state.matY, state.matZ,
                state.matYaw, state.matPitch, activeLevel.dimensionId(), anchor, rawCmd);
        state.lastSuccess = res[0] != 0;
        state.lastResult = res[1];
        if (invalidatesBlockCache) {
            state.invalidateBlockCache();
        }
    }

    @SuppressWarnings("unchecked")
    public static void invokeMacroTemplateLine(
            JitExecState state,
            MockWorld level,
            Object rawTemplateObj,
            Object lineParamNamesObj,
            Object[] macroArgs,
            Object fnParamNamesObj
    ) {
        String expanded;
        if (rawTemplateObj instanceof MacroTemplateSlot slot) {
            expanded = slot.expand(macroArgs, val -> (val instanceof NbtValue nv) ? nv.asString() : String.valueOf(val));
        } else {
            expanded = (String) rawTemplateObj;
            List<String> lineParams = (List<String>) lineParamNamesObj;
            List<String> fnParams = (List<String>) fnParamNamesObj;
            for (int i = 0; i < lineParams.size(); i++) {
                String pname = lineParams.get(i);
                int idx = fnParams.indexOf(pname);
                if (macroArgs != null && idx >= 0 && idx < macroArgs.length && macroArgs[idx] != null) {
                    Object val = macroArgs[idx];
                    String str = (val instanceof NbtValue nv) ? nv.asString() : String.valueOf(val);
                    expanded = expanded.replace("$(" + pname + ")", str);
                }
            }
        }
        if (expanded.indexOf('\n') >= 0 || expanded.indexOf('\r') >= 0) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }

        int shardIdx = Math.floorMod(expanded.hashCode(), CACHE_SHARDS);
        Map<String, IrFunction> shard = MACRO_LINE_CACHE[shardIdx];
        IrFunction parsed = shard.get(expanded);
        if (parsed != null) {
            MACRO_CACHE_HITS.incrementAndGet();
        } else {
            MACRO_CACHE_MISSES.incrementAndGet();
            Map<String, ObjectiveKind> objKinds = (state.runtimeHost instanceof TieredJitEngine eng)
                    ? eng.currentPack().objectiveKinds()
                    : Map.of();
            parsed = new McFunctionParser().parseFunction(ResourceId.of("mcfjit", "macro_line"), expanded, objKinds);
            shard.put(expanded, parsed);
        }

        // Fast path: single visual/audio or opaque intrinsic -> record directly!
        if (parsed.body().ops().size() == 1 && parsed.body().ops().get(0) instanceof IrOp.Intrinsic single) {
            if (single.desc().category() == OpDesc.OpCategory.VISUAL_AUDIO) {
                invokeVisualAudio(state, level, ((Expr.Const) single.args().get(0)).asInt(), ((Expr.Const) single.args().get(1)).value());
                return;
            }
            if (single.desc().category() == OpDesc.OpCategory.OPAQUE) {
                invokeOpaque(state, level, ((Expr.Const) single.args().get(0)).value());
                return;
            }
        }

        IrPack hostPack = (state.runtimeHost instanceof TieredJitEngine eng)
                ? eng.currentPack().toBuilder().addFunction(parsed).build()
                : IrPack.builder().addFunction(parsed).build();
        MockWorld activeLevel = (state != null && state.matLevel instanceof MockWorld mw) ? mw : level;
        MockEntity exec = (MockEntity) state.matExecutor;
        AnchorKind anchor = AnchorKind.fromFlagBit(state.matAnchor);
        VanillaReferenceInterpreter interp = new VanillaReferenceInterpreter(hostPack);
        boolean[] anyCb = {false};
        boolean[] lastCbSucc = {false};
        int[] lastCbVal = {0};
        VanillaReferenceInterpreter.ExecResult res = interp.executeInlineRegion(
                parsed.body(), activeLevel, exec,
                state.matX, state.matY, state.matZ,
                state.matYaw, state.matPitch,
                anchor, Map.of(),
                new VanillaReferenceInterpreter.ExecConfig(Math.max(1, state.remainingQuota + 1), Math.max(1, state.remainingForks)),
                (succ, val) -> {
                    anyCb[0] = true;
                    lastCbSucc[0] = succ;
                    lastCbVal[0] = val;
                }
        );
        if (res.hasReturned()) {
            state.hasReturned = true;
            state.returnSuccess = res.returnSuccess();
            state.returnValue = res.returnValue();
            state.lastSuccess = res.returnSuccess();
            state.lastResult = res.returnValue();
        } else if (anyCb[0]) {
            state.lastSuccess = lastCbSucc[0];
            state.lastResult = lastCbVal[0];
        } else {
            state.lastSuccess = false;
            state.lastResult = 0;
        }
    }

    public static void invokeOpaque(JitExecState state, MockWorld level, Object rawTextObj) {
        String rawText = (rawTextObj instanceof CommandCacheSlot slot) ? slot.rawCommand() : (String) rawTextObj;
        MockWorld activeLevel = (state != null && state.matLevel instanceof MockWorld mw) ? mw : level;
        MockEntity exec = (MockEntity) state.matExecutor;
        AnchorKind anchor = AnchorKind.fromFlagBit(state.matAnchor);
        MockWorld.OpaqueRecord rec = new MockWorld.OpaqueRecord(
                rawText,
                exec != null ? exec.name() : null,
                state.matX, state.matY, state.matZ,
                state.matYaw, state.matPitch,
                activeLevel.dimensionId(),
                anchor
        );
        int[] res = activeLevel.recordOpaque(rec);
        state.lastSuccess = res[0] != 0;
        state.lastResult = res[1];
    }

    @SuppressWarnings("unchecked")
    public static void invokeDynamicMacro(
            JitExecState state,
            MockWorld level,
            Object descObj,
            Object[] boundArgVals,
            Object[] callerArgs,
            Object callerParamNamesObj
    ) {
        if (!(state.runtimeHost instanceof TieredJitEngine engine)) return;
        SemanticToCfgLowerer.MacroCallDesc desc = (SemanticToCfgLowerer.MacroCallDesc) descObj;
        List<String> callerParams = (List<String>) callerParamNamesObj;
        MockEntity exec = (MockEntity) state.matExecutor;

        Map<String, Object> argMap = new LinkedHashMap<>();
        if (desc.argStorageNs() != null) {
            NbtValue raw = level.getStoragePath(desc.argStorageNs(), desc.argStoragePath() == null ? CompiledPath.ROOT : desc.argStoragePath());
            if (raw instanceof NbtValue.NbtCompound cmp) {
                for (var e : cmp.entries().entrySet()) argMap.put(e.getKey(), nbtToJava(e.getValue()));
            }
        }
        if (desc.argEntityTarget() != null) {
            MockEntity ent = resolveEntityRef(desc.argEntityTarget(), level, exec, state.matX, state.matY, state.matZ, callerArgs, callerParams);
            if (ent != null) {
                NbtValue raw = (desc.argEntityPath() == null || desc.argEntityPath().isEmpty())
                        ? ent.customData()
                        : MockWorld.readPath(ent.customData(), desc.argEntityPath());
                if (raw instanceof NbtValue.NbtCompound cmp) {
                    for (var e : cmp.entries().entrySet()) argMap.put(e.getKey(), nbtToJava(e.getValue()));
                }
            }
        }
        if (boundArgVals != null) {
            for (int i = 0; i < desc.boundArgNames().size() && i < boundArgVals.length; i++) {
                Object v = boundArgVals[i];
                argMap.put(desc.boundArgNames().get(i), (v instanceof NbtValue nv) ? nv.deepCopy() : v);
            }
        }

        MockWorld activeLevel = (state != null && state.matLevel instanceof MockWorld mw) ? mw : level;
        AnchorKind anchor = AnchorKind.fromFlagBit(state.matAnchor);
        VanillaReferenceInterpreter interp = new VanillaReferenceInterpreter(engine.currentPack());
        VanillaReferenceInterpreter.ExecResult res = interp.execute(
                desc.target(), activeLevel, exec,
                state.matX, state.matY, state.matZ,
                state.matYaw, state.matPitch,
                anchor, argMap,
                new VanillaReferenceInterpreter.ExecConfig(Math.max(0, state.remainingQuota), Math.max(0, state.remainingForks))
        );
        state.remainingQuota -= res.commandsExecuted();
        state.hasReturned = res.hasReturned();
        state.returnSuccess = res.returnSuccess();
        state.returnValue = res.returnValue();
    }

    /**
     * Layer-2 native indirect dynamic function/tag dispatch ({@link Callee.DynamicTarget}) for MockWorld tests.
     */
    @SuppressWarnings("unchecked")
    public static void invokeDynamicFunctionCall(
            JitExecState state,
            MockWorld level,
            Object descObj,
            Object[] callerArgs,
            Object callerParamNamesObj
    ) {
        boolean shortCircuitReturn = state.returnRunTagCall;
        state.returnRunTagCall = false;
        if (!(state.runtimeHost instanceof TieredJitEngine engine)) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        SemanticToCfgLowerer.DynamicTargetCallDesc desc = (SemanticToCfgLowerer.DynamicTargetCallDesc) descObj;
        List<String> callerParams = callerParamNamesObj instanceof List<?> l ? (List<String>) l : List.of();
        MockEntity exec = (MockEntity) state.matExecutor;

        ResourceIdTemplate.ResolvedTarget rt = desc.targetTemplate().resolveStrictTarget(
                callerArgs, desc.targetParamSlots(), callerParams,
                v -> (v instanceof NbtValue nv) ? nv.asString() : String.valueOf(v));
        if (rt == null) {
            // Injection guard tripped -> single-call fallback via rawFallbackTemplate if present
            if (desc.rawFallbackTemplate() != null && !desc.rawFallbackTemplate().isEmpty()) {
                invokeMacroTemplateLine(state, level, desc.rawFallbackTemplate(),
                        desc.targetTemplate().uniqueVarNames(), callerArgs, callerParams);
            } else {
                state.lastSuccess = false;
                state.lastResult = 0;
            }
            return;
        }

        ResourceId targetId = ResourceId.parse(rt.resourceId());
        Map<String, Object> argMap = null;
        if (desc.hasMacroArgs()) {
            argMap = new LinkedHashMap<>();
            if (desc.argStorageNs() != null) {
                CompiledPath sp = resolveCompiledPath(
                        desc.argStoragePath() == null ? CompiledPath.ROOT : desc.argStoragePath(),
                        callerArgs, callerParams);
                NbtValue raw = sp == null ? null : level.getStoragePath(desc.argStorageNs(), sp);
                if (!(raw instanceof NbtValue.NbtCompound cmp)) {
                    state.lastSuccess = false;
                    state.lastResult = 0;
                    return;
                }
                for (var e : cmp.entries().entrySet()) argMap.put(e.getKey(), nbtToJava(e.getValue()));
            }
            if (desc.argEntityTarget() != null) {
                MockEntity ent = resolveEntityRef(desc.argEntityTarget(), level, exec,
                        state.matX, state.matY, state.matZ, callerArgs, callerParams);
                if (ent == null) {
                    state.lastSuccess = false;
                    state.lastResult = 0;
                    return;
                }
                CompiledPath ep = resolveCompiledPath(
                        desc.argEntityPath() == null ? CompiledPath.ROOT : desc.argEntityPath(),
                        callerArgs, callerParams);
                NbtValue raw = ep == null ? null : (ep.isEmpty() ? ent.customData() : MockWorld.readPath(ent.customData(), ep));
                if (!(raw instanceof NbtValue.NbtCompound cmp)) {
                    state.lastSuccess = false;
                    state.lastResult = 0;
                    return;
                }
                for (var e : cmp.entries().entrySet()) argMap.put(e.getKey(), nbtToJava(e.getValue()));
            }
            for (int i = 0; i < desc.boundArgNames().size() && i < desc.boundArgExprs().size(); i++) {
                argMap.put(desc.boundArgNames().get(i),
                        evalExpr(desc.boundArgExprs().get(i), level, exec,
                                state.matX, state.matY, state.matZ, callerArgs, callerParams));
            }
        }

        List<ResourceId> targets = rt.isTag() ? engine.currentPack().tagTargets(targetId) : List.of(targetId);
        if (targets.isEmpty()) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        boolean anyRet = false;
        boolean anyRetSucc = false;
        int sumRetVal = 0;
        for (int i = 0; i < targets.size(); i++) {
            if (state.remainingQuota <= 0) break;
            ResourceId tid = targets.get(i);
            IrFunction targetFn = engine.currentPack().function(tid);
            if (targetFn == null) continue;
            state.hasReturned = false;
            state.returnSuccess = false;
            state.returnValue = 0;
            if (targetFn.kind() == FunctionKind.PLAIN) {
                engine.execute(tid, state, level, exec,
                        state.matX, state.matY, state.matZ,
                        state.matYaw, state.matPitch, state.matAnchor);
            } else {
                Object[] targetArgs = new Object[targetFn.params().size()];
                for (int p = 0; p < targetFn.params().size(); p++) {
                    String pname = targetFn.params().get(p).name();
                    targetArgs[p] = argMap != null ? argMap.get(pname) : null;
                }
                engine.executeMacro(tid, state, level, exec,
                        state.matX, state.matY, state.matZ,
                        state.matYaw, state.matPitch, state.matAnchor, targetArgs);
            }
            if (state.hasReturned) {
                if (rt.isTag() && shortCircuitReturn) {
                    state.lastSuccess = state.returnSuccess;
                    state.lastResult = state.returnValue;
                    return;
                }
                anyRet = true;
                anyRetSucc |= state.returnSuccess;
                sumRetVal += state.returnValue;
            }
        }
        state.hasReturned = anyRet;
        state.returnSuccess = anyRet && anyRetSucc;
        state.returnValue = anyRet ? sumRetVal : 0;
        state.lastSuccess = anyRet && anyRetSucc;
        state.lastResult = anyRet ? sumRetVal : 0;
    }

    private static CompiledPath resolveCompiledPath(CompiledPath path, Object[] macroArgs, List<String> paramNames) {
        if (path == null) return CompiledPath.ROOT;
        if (!path.hasDynamicSegments()) return path;
        return path.resolveToStatic(macroArgs, paramNames,
                v -> (v instanceof NbtValue nv) ? nv.asString() : String.valueOf(v));
    }

    private static ResourceId resolveStorageId(Object nsObj, Object[] macroArgs, List<String> paramNames) {
        if (nsObj instanceof ResourceId rid) return rid;
        if (nsObj instanceof ResourceIdTemplate tpl) {
            String resolved = tpl.resolveStrictResourceId(macroArgs, paramNames,
                    v -> (v instanceof NbtValue nv) ? nv.asString() : String.valueOf(v));
            return resolved == null ? null : ResourceId.parse(resolved);
        }
        return null;
    }

    private static String resolveSlotObjective(ScoreSlot slot, Object[] macroArgs, List<String> paramNames) {
        if (!slot.hasDynamicObjective()) return slot.objective();
        if (macroArgs == null || paramNames == null) return null;
        int idx = paramNames.indexOf(slot.objectiveParamName());
        if (idx < 0 || idx >= macroArgs.length || macroArgs[idx] == null) return null;
        Object raw = macroArgs[idx];
        String s = (raw instanceof NbtValue nv) ? nv.asString() : String.valueOf(raw);
        if (s.isEmpty()) return null;
        for (int i = 0; i < s.length(); i++) {
            if (s.charAt(i) <= ' ') return null;
        }
        return s;
    }

    // ---- Internal helpers ----

    private static MockEntity resolveEntityRef(EntityRef ref, MockWorld level, MockEntity exec, double x, double y, double z) {
        return resolveEntityRef(ref, level, exec, x, y, z, null, List.of());
    }

    private static MockEntity resolveEntityRef(
            EntityRef ref, MockWorld level, MockEntity exec,
            double x, double y, double z, Object[] macroArgs, List<String> paramNames
    ) {
        if (ref instanceof EntityRef.Self || ref instanceof EntityRef.EntityLocal) return exec;
        if (ref instanceof EntityRef.SingleSelector ss) {
            List<MockEntity> list = level.selectEntities(ss.selector(), exec, x, y, z, false);
            return list.isEmpty() ? null : list.get(0);
        }
        if (ref instanceof EntityRef.MacroEntity me) {
            int idx = paramNames.indexOf(me.paramName());
            if (macroArgs == null || idx < 0 || idx >= macroArgs.length || macroArgs[idx] == null) return null;
            Object v = macroArgs[idx];
            String targetName = (v instanceof NbtValue nv) ? nv.asString() : String.valueOf(v);
            return resolveMacroSingleEntity(level, exec, x, y, z, targetName);
        }
        throw new IllegalStateException("Unhandled EntityRef: " + ref);
    }

    private static MockEntity resolveMacroSingleEntity(
            MockWorld level, MockEntity exec, double x, double y, double z, String targetName
    ) {
        if (targetName == null || targetName.isEmpty()) return null;
        if ("@s".equals(targetName)) return exec;
        if (targetName.startsWith("@")) {
            try {
                SelectorPlan sp = SelectorPlan.parse(targetName);
                if (!sp.isSingleEntity()) return null;
                List<MockEntity> list = level.selectEntities(sp, exec, x, y, z, false);
                return list.size() == 1 ? list.get(0) : null;
            } catch (IllegalArgumentException ignored) {
                return null;
            }
        }
        List<MockEntity> all = level.allEntities();
        for (int i = 0; i < all.size(); i++) {
            MockEntity e = all.get(i);
            if (e.alive() && e.name().equals(targetName)) return e;
        }
        return null;
    }

    private static List<MockEntity> resolveEntities(
            EntityRef ref, MockWorld level, MockEntity exec,
            double x, double y, double z, Object[] macroArgs, List<String> paramNames
    ) {
        if (ref instanceof EntityRef.Self || ref instanceof EntityRef.EntityLocal) {
            return exec == null ? List.of() : List.of(exec);
        }
        if (ref instanceof EntityRef.SingleSelector ss) {
            return level.selectEntities(ss.selector(), exec, x, y, z, true);
        }
        if (ref instanceof EntityRef.MacroEntity me) {
            int idx = paramNames.indexOf(me.paramName());
            if (macroArgs == null || idx < 0 || idx >= macroArgs.length || macroArgs[idx] == null) return List.of();
            Object v = macroArgs[idx];
            String targetName = (v instanceof NbtValue nv) ? nv.asString() : String.valueOf(v);
            if (targetName.startsWith("@")) {
                try {
                    SelectorPlan sp = SelectorPlan.parse(targetName);
                    return level.selectEntities(sp, exec, x, y, z, true);
                } catch (IllegalArgumentException ignored) {
                    return List.of();
                }
            }
            MockEntity e = resolveEntityRef(ref, level, exec, x, y, z, macroArgs, paramNames);
            return e == null ? List.of() : List.of(e);
        }
        MockEntity e = resolveEntityRef(ref, level, exec, x, y, z, macroArgs, paramNames);
        return e == null ? List.of() : List.of(e);
    }

    private static List<String> resolveScoreHolders(
            ScoreHolder holder, MockWorld level, MockEntity exec,
            double x, double y, double z, Object[] macroArgs, List<String> paramNames
    ) {
        if (holder instanceof ScoreHolder.Named n) return n.isWildcard() ? level.getTrackedScoreHolders() : List.of(n.name());
        if (holder instanceof ScoreHolder.SelfEntity) return exec == null ? List.of() : List.of(exec.name());
        if (holder instanceof ScoreHolder.Selected sel) {
            return level.selectEntities(sel.selector(), exec, x, y, z, true)
                    .stream().map(MockEntity::name).toList();
        }
        if (holder instanceof ScoreHolder.MacroHolder mh) {
            int idx = paramNames.indexOf(mh.paramName());
            if (macroArgs == null || idx < 0 || idx >= macroArgs.length || macroArgs[idx] == null) return List.of();
            Object val = macroArgs[idx];
            String name = (val instanceof NbtValue nv) ? nv.asString() : String.valueOf(val);
            if (name.isEmpty()) return List.of();
            for (int i = 0; i < name.length(); i++) {
                if (name.charAt(i) <= ' ') return List.of();
            }
            if ("@s".equals(name)) return exec == null ? List.of() : List.of(exec.name());
            if (name.startsWith("@")) {
                try {
                    return level.selectEntities(SelectorPlan.parse(name), exec, x, y, z, true)
                            .stream().map(MockEntity::name).toList();
                } catch (RuntimeException ignored) {
                    return List.of();
                }
            }
            return List.of(name);
        }
        throw new IllegalStateException("Unhandled ScoreHolder: " + holder);
    }

    private static Object evalExpr(
            Expr expr, MockWorld level, MockEntity exec,
            double x, double y, double z, Object[] macroArgs, List<String> paramNames
    ) {
        if (expr instanceof Expr.Const c) return (c.value() instanceof NbtValue nv) ? nv.deepCopy() : c.value();
        if (expr instanceof Expr.MacroArg ma) {
            int idx = paramNames.indexOf(ma.paramName());
            return (macroArgs != null && idx >= 0 && idx < macroArgs.length) ? macroArgs[idx] : null;
        }
        if (expr instanceof Expr.Load ld) {
            if (ld.loc() instanceof StateLoc.Score sc) {
                String obj = resolveSlotObjective(sc.slot(), macroArgs, paramNames);
                if (obj == null) return 0;
                List<String> hs = resolveScoreHolders(sc.slot().holder(), level, exec, x, y, z, macroArgs, paramNames);
                return hs.isEmpty() ? 0 : level.getScore(hs.get(0), obj);
            }
            if (ld.loc() instanceof StateLoc.Storage st) {
                CompiledPath p = resolveCompiledPath(st.path(), macroArgs, paramNames);
                NbtValue nv = p == null ? null : level.getStoragePath(st.ns(), p);
                return nv == null ? null : nv.deepCopy();
            }
            return 0;
        }
        if (expr instanceof Expr.Vec3 v) {
            return new double[]{
                    asDouble(evalExpr(v.x(), level, exec, x, y, z, macroArgs, paramNames)),
                    asDouble(evalExpr(v.y(), level, exec, x, y, z, macroArgs, paramNames)),
                    asDouble(evalExpr(v.z(), level, exec, x, y, z, macroArgs, paramNames))
            };
        }
        if (expr instanceof Expr.NbtTemplate nt) return evalNbtExpr(nt.template(), level, exec, x, y, z, macroArgs, paramNames);
        return 0;
    }

    private static NbtValue evalNbtExpr(
            NbtValueExpr expr, MockWorld level, MockEntity exec,
            double x, double y, double z, Object[] macroArgs, List<String> paramNames
    ) {
        if (expr instanceof NbtValueExpr.Literal l) return l.value().deepCopy();
        if (expr instanceof NbtValueExpr.FromStorage fs) {
            CompiledPath p = resolveCompiledPath(fs.path(), macroArgs, paramNames);
            NbtValue v = p == null ? null : level.getStoragePath(fs.ns(), p);
            return v == null ? null : v.deepCopy();
        }
        if (expr instanceof NbtValueExpr.FromEntity fe) {
            MockEntity e = resolveEntityRef(fe.target(), level, exec, x, y, z, macroArgs, paramNames);
            CompiledPath p = resolveCompiledPath(fe.path(), macroArgs, paramNames);
            if (e == null || p == null) return null;
            NbtValue v = e.readEntityPath(p);
            return v == null ? null : v.deepCopy();
        }
        if (expr instanceof NbtValueExpr.FromBlock fb) {
            int[] bpos = evalCoordBlockPos(fb.pos(), x, y, z);
            NbtValue.NbtCompound cmp = level.getBlockData(bpos[0], bpos[1], bpos[2]);
            if (cmp == null) return null;
            NbtValue v = fb.path().isEmpty() ? cmp : MockWorld.readPath(cmp, fb.path());
            return v == null ? null : v.deepCopy();
        }
        if (expr instanceof NbtValueExpr.StringSlice ss) {
            NbtValue src = evalNbtExpr(ss.source(), level, exec, x, y, z, macroArgs, paramNames);
            Integer startOpt = ss.start() == null ? null : asInt(evalExpr(ss.start(), level, exec, x, y, z, macroArgs, paramNames));
            Integer endOpt = ss.end() == null ? null : asInt(evalExpr(ss.end(), level, exec, x, y, z, macroArgs, paramNames));
            return MockWorld.sliceNbtString(src, startOpt, endOpt);
        }
        if (expr instanceof NbtValueExpr.MacroParam mp) {
            int idx = paramNames.indexOf(mp.paramName());
            Object v = (macroArgs != null && idx >= 0 && idx < macroArgs.length) ? macroArgs[idx] : null;
            if (mp.numericHint() != null && v != null) {
                return mp.numericHint().boxScaled(1, asDouble(v));
            }
            return toNbt(v);
        }
        if (expr instanceof NbtValueExpr.MacroTemplateCompound c) {
            NbtValue.NbtCompound cmp = new NbtValue.NbtCompound();
            for (var e : c.entries().entrySet()) {
                NbtValue v = evalNbtExpr(e.getValue(), level, exec, x, y, z, macroArgs, paramNames);
                if (v == null) return null;
                cmp.put(e.getKey(), v);
            }
            return cmp;
        }
        if (expr instanceof NbtValueExpr.MacroTemplateList l) {
            NbtValue.NbtList list = new NbtValue.NbtList();
            for (NbtValueExpr el : l.elements()) {
                NbtValue v = evalNbtExpr(el, level, exec, x, y, z, macroArgs, paramNames);
                if (v == null) return null;
                list.add(v);
            }
            return list;
        }
        return null;
    }

    private static Object nbtToJava(NbtValue v) {
        if (v instanceof NbtValue.NbtInt i) return i.value();
        if (v instanceof NbtValue.NbtByte b) return (int) b.value();
        if (v instanceof NbtValue.NbtShort s) return (int) s.value();
        if (v instanceof NbtValue.NbtLong l) return l.value();
        if (v instanceof NbtValue.NbtFloat f) return (double) f.value();
        if (v instanceof NbtValue.NbtDouble d) return d.value();
        if (v instanceof NbtValue.NbtString s) return s.value();
        return v.deepCopy();
    }

    private static NbtValue toNbt(Object v) {
        if (v == null) return new NbtValue.NbtString("");
        if (v instanceof NbtValue nv) return nv.deepCopy();
        if (v instanceof Integer i) return new NbtValue.NbtInt(i);
        if (v instanceof Long l) return new NbtValue.NbtLong(l);
        if (v instanceof Double d) return new NbtValue.NbtDouble(d);
        if (v instanceof Float f) return new NbtValue.NbtFloat(f);
        if (v instanceof Boolean b) return NbtValue.NbtByte.of(b);
        return new NbtValue.NbtString(String.valueOf(v));
    }

    private static int asInt(Object v) {
        if (v == null) return 0;
        if (v instanceof Number n) return n.intValue();
        if (v instanceof Boolean b) return b ? 1 : 0;
        if (v instanceof NbtValue nv) return nv.asInt();
        return Integer.parseInt(String.valueOf(v));
    }

    private static double asDouble(Object v) {
        if (v == null) return 0.0;
        if (v instanceof Number n) return n.doubleValue();
        if (v instanceof NbtValue nv) return nv.asDouble();
        return Double.parseDouble(String.valueOf(v));
    }

    // === PREDICATE IR V2 ===

    public static boolean evalPredicateInline(
            JitExecState state,
            MockWorld level,
            MockEntity exec,
            double x, double y, double z,
            String json
    ) {
        return level.evalInlinePredicateFallback(json, exec);
    }

    public static boolean evalPredicateInline(
            JitExecState state,
            MockWorld level,
            MockEntity exec,
            double x, double y, double z,
            Object predRefOrStr
    ) {
        String json = (predRefOrStr instanceof PredicateCacheSlot slot)
                ? slot.predicateKey()
                : (predRefOrStr instanceof String s ? s : null);
        return json != null && level.evalInlinePredicateFallback(json, exec);
    }

    public static int predDayTime(MockWorld level, Object periodObj) {
        long period = ((Number) periodObj).longValue();
        long dt = level.dayTime();
        return (int) (period > 0L ? (dt % period) : dt);
    }

    public static boolean predIsRaining(MockWorld level) {
        return level.isRaining();
    }

    public static boolean predIsThundering(MockWorld level) {
        return level.isThundering();
    }

    public static boolean predRandomChance(MockWorld level, float chance) {
        return level.nextRandomFloat() < chance;
    }

    public static int predRoundScaled(int val, float scale) {
        return Math.round(val * scale);
    }

    @SuppressWarnings("unchecked")
    public static boolean predBiomeMatches(MockWorld level, double x, double y, double z, Object biomeSpecsObj) {
        List<String> specs = (biomeSpecsObj instanceof PredicateSpecs.BiomeSetSpec bs)
                ? bs.biomes() : (List<String>) biomeSpecsObj;
        return level != null && level.matchesBiomes(x, y, z, specs);
    }

    public static boolean predBlockMatches(
            JitExecState state, MockWorld level, double x, double y, double z, Object specObj
    ) {
        return level != null && level.matchesBlockSet(x, y, z, (PredicateSpecs.BlockSetSpec) specObj);
    }

    public static int predLightLevel(MockWorld level, double x, double y, double z) {
        return level == null ? -1 : level.getLightLevel(x, y, z);
    }

    public static boolean predCanSeeSky(MockWorld level, double x, double y, double z) {
        return level != null && level.canSeeSky(x, y, z);
    }

    public static boolean predIsSmokey(MockWorld level, double x, double y, double z, boolean expected) {
        return level != null && level.isSmokey(x, y, z, expected);
    }

    public static boolean predEntityType(MockWorld level, MockEntity exec, Object specObj) {
        return level.matchesEntityTypeSpec(exec, (PredicateSpecs.EntityTypeSpec) specObj);
    }

    public static boolean predEntityFlags(MockEntity exec, int reqMask, int expMask) {
        return MockWorld.matchesEntityFlags(exec, reqMask, expMask);
    }

    public static boolean predEntityNbt(MockEntity exec, Object specObj) {
        String snbt = (specObj instanceof PredicateSpecs.EntityNbtSpec spec) ? spec.snbt() : String.valueOf(specObj);
        return MockWorld.matchesEntityNbt(exec, snbt);
    }

    public static boolean predEntityDistance(MockEntity exec, double ox, double oy, double oz, Object specObj) {
        if (exec == null) return false;
        var spec = (PredicateSpecs.DistanceSpec) specObj;
        return spec.matches(ox, oy, oz, exec.x(), exec.y(), exec.z());
    }

    public static boolean predPlayerGamemode(MockEntity exec, int mask) {
        return MockWorld.matchesPlayerGamemode(exec, mask);
    }

    public static boolean predPlayerInput(MockEntity exec, int reqMask, int expMask) {
        return MockWorld.matchesPlayerInput(exec, reqMask, expMask);
    }

    @SuppressWarnings("unchecked")
    public static boolean predEntityEffects(MockEntity exec, Object effectIdsObj) {
        List<String> ids = (effectIdsObj instanceof PredicateSpecs.EffectListSpec es)
                ? es.effectIds() : (List<String>) effectIdsObj;
        return MockWorld.matchesEntityEffects(exec, ids);
    }

    // === STAGE 3C: BUCKET-A NATIVE PREDICATES & DYNAMIC EXECUTE POS/ROT BRIDGE ===

    public static boolean predFluidMatches(
            JitExecState state, MockWorld level, double x, double y, double z, Object specObj
    ) {
        return level != null && level.matchesFluidSet(x, y, z, (PredicateSpecs.FluidSetSpec) specObj);
    }

    public static boolean predEntityTeam(MockEntity exec, String expectedTeam) {
        return exec != null && expectedTeam != null && expectedTeam.equals(exec.team());
    }

    public static boolean predSteppingOnReady(MockEntity exec) {
        return exec != null && exec.onGround();
    }

    public static double predEntityOnPosX(MockEntity exec) {
        return exec == null ? 0.0 : Math.floor(exec.x()) + 0.5;
    }

    public static double predEntityOnPosY(MockEntity exec) {
        return exec == null ? 0.0 : Math.floor(exec.y() - 0.20000000298023224) + 0.5;
    }

    public static double predEntityOnPosZ(MockEntity exec) {
        return exec == null ? 0.0 : Math.floor(exec.z()) + 0.5;
    }

    public static boolean predEntityPeriodicTick(MockEntity exec, int period) {
        return exec != null && period > 0 && (exec.tickCount() % period == 0);
    }

    public static boolean predEntityHasVehicle(MockEntity exec) {
        return exec != null && exec.vehicleId() >= 0;
    }

    public static boolean predEntityHasPassenger(MockEntity exec) {
        return exec != null && !exec.passengerIds().isEmpty();
    }

    public static boolean predEntityHasTarget(MockEntity exec) {
        return exec != null && exec.targetId() >= 0;
    }

    public static Object evalParsedPos(
            JitExecState state, MockWorld level, MockEntity exec,
            double x, double y, double z, float yaw, float pitch, int anchor, Object coordsObj
    ) {
        return MockWorld.evalMockParsedPos(exec, x, y, z, yaw, pitch, anchor, coordsObj);
    }

    public static double vec3X(Object vecObj) {
        return vecObj instanceof double[] arr && arr.length >= 3 ? arr[0] : 0.0;
    }

    public static double vec3Y(Object vecObj) {
        return vecObj instanceof double[] arr && arr.length >= 3 ? arr[1] : 0.0;
    }

    public static double vec3Z(Object vecObj) {
        return vecObj instanceof double[] arr && arr.length >= 3 ? arr[2] : 0.0;
    }

    public static Object evalParsedRot(
            JitExecState state, MockWorld level, float yaw, float pitch, Object rotObj
    ) {
        return MockWorld.evalMockParsedRot(yaw, pitch, rotObj);
    }

    public static float rotYaw(Object rotObj) {
        return rotObj instanceof float[] arr && arr.length >= 2 ? arr[0] : 0.0f;
    }

    public static float rotPitch(Object rotObj) {
        return rotObj instanceof float[] arr && arr.length >= 2 ? arr[1] : 0.0f;
    }

    // === VANILLA COMMAND COVERAGE ===

    private static int[] evalCoordBlockPos(CoordExpr pos, double x, double y, double z) {
        double bx = pos.x().kind() == CoordExpr.CoordKind.RELATIVE ? x + pos.x().value() : pos.x().value();
        double by = pos.y().kind() == CoordExpr.CoordKind.RELATIVE ? y + pos.y().value() : pos.y().value();
        double bz = pos.z().kind() == CoordExpr.CoordKind.RELATIVE ? z + pos.z().value() : pos.z().value();
        return new int[]{(int) Math.floor(bx), (int) Math.floor(by), (int) Math.floor(bz)};
    }

    public static float computeFacingPosYaw(MockEntity exec, double sx, double sy, double sz,
                                            int anchorBit, double tx, double ty, double tz) {
        return MockWorld.computeFacingAngles(exec, sx, sy, sz, anchorBit, tx, ty, tz)[0];
    }

    public static float computeFacingPosPitch(MockEntity exec, double sx, double sy, double sz,
                                              int anchorBit, double tx, double ty, double tz) {
        return MockWorld.computeFacingAngles(exec, sx, sy, sz, anchorBit, tx, ty, tz)[1];
    }

    public static float computeFacingEntityYaw(MockEntity exec, double sx, double sy, double sz,
                                               int srcAnchorBit, MockEntity target, int tgtAnchorBit) {
        if (target == null) return 0.0f;
        double ty = target.y() + (tgtAnchorBit == AnchorKind.EYES.flagBit() ? target.eyeHeight() : 0.0);
        return MockWorld.computeFacingAngles(exec, sx, sy, sz, srcAnchorBit, target.x(), ty, target.z())[0];
    }

    public static float computeFacingEntityPitch(MockEntity exec, double sx, double sy, double sz,
                                                 int srcAnchorBit, MockEntity target, int tgtAnchorBit) {
        if (target == null) return 0.0f;
        double ty = target.y() + (tgtAnchorBit == AnchorKind.EYES.flagBit() ? target.eyeHeight() : 0.0);
        return MockWorld.computeFacingAngles(exec, sx, sy, sz, srcAnchorBit, target.x(), ty, target.z())[1];
    }

    public static boolean hasChunk(MockWorld level, double x, double z) {
        return level.isLoaded(x, 0.0, z);
    }

    public static double getHeightmapY(MockWorld level, int typeOrd, double x, double z) {
        return level.getHeightmapY(typeOrd, x, z);
    }

    public static boolean checkBiome(MockWorld level, double x, double y, double z, Object biomeObj) {
        return level.matchesBiome(x, y, z, String.valueOf(biomeObj));
    }

    public static int checkBlocksRegion(MockWorld level, double x1, double y1, double z1,
                                        double x2, double y2, double z2,
                                        double dx, double dy, double dz, boolean masked) {
        return level.checkBlocksRegion(x1, y1, z1, x2, y2, z2, dx, dy, dz, masked);
    }

    public static int blockDataExists(MockWorld level, double x, double y, double z, Object pathObj) {
        if (!level.isLoaded(x, y, z)) return -1;
        CompiledPath p = (CompiledPath) pathObj;
        NbtValue.NbtCompound cmp = level.getBlockData((int) Math.floor(x), (int) Math.floor(y), (int) Math.floor(z));
        if (cmp == null) return -1;
        return (p.isEmpty() || MockWorld.readPath(cmp, p) != null) ? 1 : 0;
    }

    @SuppressWarnings("unchecked")
    public static void teleportEntityToEntity(
            JitExecState state, MockWorld level, MockEntity exec, double x, double y, double z,
            Object srcRefObj, Object dstRefObj, Object[] macroArgs, Object paramNamesObj
    ) {
        List<String> params = (List<String>) paramNamesObj;
        List<MockEntity> srcs = resolveEntities((EntityRef) srcRefObj, level, exec, x, y, z, macroArgs, params);
        MockEntity dst = resolveEntityRef((EntityRef) dstRefObj, level, exec, x, y, z, macroArgs, params);
        if (!srcs.isEmpty() && dst != null) {
            for (MockEntity s : srcs) {
                s.setPos(dst.x(), dst.y(), dst.z());
                s.setRot(dst.yaw(), dst.pitch());
                s.markDirtySync();
            }
            state.lastSuccess = true;
            state.lastResult = srcs.size();
        } else {
            state.lastSuccess = false;
            state.lastResult = 0;
        }
    }

    @SuppressWarnings("unchecked")
    public static void teleportEntityFacing(
            JitExecState state, MockWorld level, MockEntity exec, double x, double y, double z,
            Object srcRefObj, double tx, double ty, double tz,
            boolean isEnt, Object faceRefObj, int faceAnchorBit,
            double fx, double fy, double fz, Object[] macroArgs, Object paramNamesObj
    ) {
        List<String> params = (List<String>) paramNamesObj;
        List<MockEntity> srcs = resolveEntities((EntityRef) srcRefObj, level, exec, x, y, z, macroArgs, params);
        if (isEnt) {
            MockEntity fe = resolveEntityRef((EntityRef) faceRefObj, level, exec, x, y, z, macroArgs, params);
            if (fe == null) {
                state.lastSuccess = false;
                state.lastResult = 0;
                return;
            }
            fx = fe.x();
            fy = fe.y() + (faceAnchorBit == AnchorKind.EYES.flagBit() ? fe.eyeHeight() : 0.0);
            fz = fe.z();
        }
        if (!srcs.isEmpty()) {
            for (MockEntity s : srcs) {
                s.setPos(tx, ty, tz);
                float[] yp = MockWorld.computeFacingAngles(s, tx, ty, tz, state.matAnchor, fx, fy, fz);
                s.setRot(yp[0], yp[1]);
                s.markDirtySync();
            }
            state.lastSuccess = true;
            state.lastResult = srcs.size();
        } else {
            state.lastSuccess = false;
            state.lastResult = 0;
        }
    }

    @SuppressWarnings("unchecked")
    public static void rotateEntityFacing(
            JitExecState state, MockWorld level, MockEntity exec, double x, double y, double z,
            Object refObj, boolean isEnt, Object faceRefObj, int faceAnchorBit,
            double fx, double fy, double fz, Object[] macroArgs, Object paramNamesObj
    ) {
        List<String> params = (List<String>) paramNamesObj;
        MockEntity target = resolveEntityRef((EntityRef) refObj, level, exec, x, y, z, macroArgs, params);
        if (isEnt) {
            MockEntity fe = resolveEntityRef((EntityRef) faceRefObj, level, exec, x, y, z, macroArgs, params);
            if (fe == null) {
                state.lastSuccess = false;
                state.lastResult = 0;
                return;
            }
            fx = fe.x();
            fy = fe.y() + (faceAnchorBit == AnchorKind.EYES.flagBit() ? fe.eyeHeight() : 0.0);
            fz = fe.z();
        }
        if (target != null) {
            float[] yp = MockWorld.computeFacingAngles(target, target.x(), target.y(), target.z(),
                    state.matAnchor, fx, fy, fz);
            target.setRot(yp[0], yp[1]);
            target.markDirtySync();
            state.lastSuccess = true;
            state.lastResult = 1;
        } else {
            state.lastSuccess = false;
            state.lastResult = 0;
        }
    }

    @SuppressWarnings("unchecked")
    public static void scoreResetAll(
            JitExecState state, MockWorld level, MockEntity exec, double x, double y, double z,
            Object holderObj, String optObj, Object[] macroArgs, Object paramNamesObj
    ) {
        ScoreHolder holder = (ScoreHolder) holderObj;
        List<String> params = (List<String>) paramNamesObj;
        int count = 0;
        if (holder instanceof ScoreHolder.Named n && "*".equals(n.name())) {
            count = level.resetAllScores("*", optObj);
        } else {
            for (String h : resolveScoreHolders(holder, level, exec, x, y, z, macroArgs, params)) {
                count += level.resetAllScores(h, optObj);
            }
        }
        state.lastSuccess = count > 0;
        state.lastResult = count;
    }

    @SuppressWarnings("unchecked")
    public static void entityDataGetPath(
            JitExecState state, MockWorld level, MockEntity exec, double x, double y, double z,
            Object refObj, Object pathObj, boolean hasScale, double scale,
            Object[] macroArgs, Object paramNamesObj
    ) {
        List<String> params = paramNamesObj instanceof List<?> l ? (List<String>) l : List.of();
        MockEntity e = resolveEntityRef((EntityRef) refObj, level, exec, x, y, z, macroArgs, params);
        CompiledPath p = resolveCompiledPath((CompiledPath) pathObj, macroArgs, params);
        NbtValue nv = (e == null || p == null) ? null : e.readEntityPath(p);
        if (nv != null && (!hasScale || nv.isNumeric())) {
            state.lastSuccess = true;
            state.lastResult = hasScale ? (int) Math.floor(nv.asDouble() * scale) : nv.dataGetResult(1.0);
        } else {
            state.lastSuccess = false;
            state.lastResult = 0;
        }
    }

    @SuppressWarnings("unchecked")
    public static void entityDataModifyPath(
            JitExecState state, MockWorld level, MockEntity exec, double x, double y, double z,
            Object refObj, Object pathObj, int opOrd, int insertIdx, Object valExprObj,
            Object[] macroArgs, Object paramNamesObj
    ) {
        List<String> params = paramNamesObj instanceof List<?> l ? (List<String>) l : List.of();
        MockEntity e = resolveEntityRef((EntityRef) refObj, level, exec, x, y, z, macroArgs, params);
        NbtValue nv = evalNbtExpr((NbtValueExpr) valExprObj, level, exec, x, y, z, macroArgs, params);
        CompiledPath p = resolveCompiledPath((CompiledPath) pathObj, macroArgs, params);
        if (e != null && nv != null && p != null && !"minecraft:player".equals(e.type())) {
            boolean ok = e.modifyEntityPath(p, nv, StorageOpKind.values()[opOrd], insertIdx);
            state.lastSuccess = ok;
            state.lastResult = ok ? 1 : 0;
        } else {
            state.lastSuccess = false;
            state.lastResult = 0;
        }
    }

    @SuppressWarnings("unchecked")
    public static void entityDataRemovePath(
            JitExecState state, MockWorld level, MockEntity exec, double x, double y, double z,
            Object refObj, Object pathObj, Object[] macroArgs, Object paramNamesObj
    ) {
        List<String> params = paramNamesObj instanceof List<?> l ? (List<String>) l : List.of();
        MockEntity e = resolveEntityRef((EntityRef) refObj, level, exec, x, y, z, macroArgs, params);
        CompiledPath p = resolveCompiledPath((CompiledPath) pathObj, macroArgs, params);
        if (e != null && p != null && !"minecraft:player".equals(e.type())) {
            boolean ok = MockWorld.removeCompoundPath(e.customData(), p);
            if (ok) e.markDirtySync();
            state.lastSuccess = ok;
            state.lastResult = ok ? 1 : 0;
        } else {
            state.lastSuccess = false;
            state.lastResult = 0;
        }
    }

    public static void blockDataGet(
            JitExecState state, MockWorld level, double bx, double by, double bz,
            Object pathObj, boolean hasScale, double scale
    ) {
        CompiledPath p = (CompiledPath) pathObj;
        NbtValue.NbtCompound cmp = level.getBlockData((int) Math.floor(bx), (int) Math.floor(by), (int) Math.floor(bz));
        NbtValue nv = cmp == null ? null : (p.isEmpty() ? cmp : MockWorld.readPath(cmp, p));
        if (nv != null && (!hasScale || nv.isNumeric())) {
            state.lastSuccess = true;
            state.lastResult = hasScale ? (int) Math.floor(nv.asDouble() * scale) : nv.dataGetResult(1.0);
        } else {
            state.lastSuccess = false;
            state.lastResult = 0;
        }
    }

    @SuppressWarnings("unchecked")
    public static void blockDataModify(
            JitExecState state, MockWorld level, MockEntity exec, double x, double y, double z,
            double bx, double by, double bz, Object pathObj, int opOrd, int insertIdx,
            Object valExprObj, Object[] macroArgs, Object paramNamesObj
    ) {
        NbtValue nv = evalNbtExpr((NbtValueExpr) valExprObj, level, exec, x, y, z, macroArgs, (List<String>) paramNamesObj);
        if (nv != null) {
            NbtValue.NbtCompound cmp = level.getOrCreateBlockData((int) Math.floor(bx), (int) Math.floor(by), (int) Math.floor(bz));
            boolean ok = MockWorld.writeCompoundPath(cmp, (CompiledPath) pathObj,
                    nv.deepCopy(), StorageOpKind.values()[opOrd], insertIdx);
            state.lastSuccess = ok;
            state.lastResult = ok ? 1 : 0;
        } else {
            state.lastSuccess = false;
            state.lastResult = 0;
        }
    }

    public static void blockDataRemove(
            JitExecState state, MockWorld level, double bx, double by, double bz, Object pathObj
    ) {
        NbtValue.NbtCompound cmp = level.getBlockData((int) Math.floor(bx), (int) Math.floor(by), (int) Math.floor(bz));
        boolean ok = cmp != null && MockWorld.removeCompoundPath(cmp, (CompiledPath) pathObj);
        state.lastSuccess = ok;
        state.lastResult = ok ? 1 : 0;
    }

    public static void invokeItemEntityOp(
            JitExecState state, MockWorld level, MockEntity exec, double x, double y, double z,
            Object refObj, boolean nonPlayer, int opMode, String slot, String itemSpec, int count, Object rawCmdObj
    ) {
        if (opMode == 0 && itemSpec != null && !itemSpec.isEmpty()) {
            List<MockEntity> targets = resolveEntities((EntityRef) refObj, level, exec, x, y, z, null, List.of());
            String base = itemSpec.contains("[") ? itemSpec.substring(0, itemSpec.indexOf('[')) : itemSpec;
            for (MockEntity e : targets) e.setItemSlot(slot, base);
            state.lastSuccess = !targets.isEmpty();
            state.lastResult = targets.size();
        } else {
            invokeOpaque(state, level, rawCmdObj);
        }
    }

    public static void worldRandom(JitExecState state, MockWorld level, MockEntity exec,
                                   int min, int max, boolean hasMin, boolean hasMax, String seqId, boolean isRoll) {
        Integer r = level.nextRandom(min, max, hasMin, hasMax, seqId);
        state.lastSuccess = r != null;
        state.lastResult = r != null ? r : 0;
    }

    public static void worldTimeQuery(JitExecState state, MockWorld level, int queryKind) {
        state.lastSuccess = true;
        state.lastResult = level.queryTime(queryKind);
    }

    @SuppressWarnings("unchecked")
    public static void invokeTagMacro(
            JitExecState state,
            MockWorld level,
            Object descObj,
            Object[] boundArgVals,
            Object[] callerArgs,
            Object callerParamNamesObj
    ) {
        if (!(state.runtimeHost instanceof TieredJitEngine engine)) return;
        SemanticToCfgLowerer.MacroCallDesc desc = (SemanticToCfgLowerer.MacroCallDesc) descObj;
        List<String> callerParams = (List<String>) callerParamNamesObj;
        MockEntity exec = (MockEntity) state.matExecutor;

        Map<String, Object> argMap = new LinkedHashMap<>();
        if (desc.argStorageNs() != null) {
            NbtValue raw = level.getStoragePath(desc.argStorageNs(), desc.argStoragePath() == null ? CompiledPath.ROOT : desc.argStoragePath());
            if (raw instanceof NbtValue.NbtCompound cmp) {
                for (var e : cmp.entries().entrySet()) argMap.put(e.getKey(), nbtToJava(e.getValue()));
            }
        }
        if (desc.argEntityTarget() != null) {
            MockEntity ent = resolveEntityRef(desc.argEntityTarget(), level, exec, state.matX, state.matY, state.matZ, callerArgs, callerParams);
            if (ent != null) {
                NbtValue raw = (desc.argEntityPath() == null || desc.argEntityPath().isEmpty())
                        ? ent.customData()
                        : ent.readEntityPath(desc.argEntityPath());
                if (raw instanceof NbtValue.NbtCompound cmp) {
                    for (var e : cmp.entries().entrySet()) argMap.put(e.getKey(), nbtToJava(e.getValue()));
                }
            }
        }
        if (desc.argBlockPos() != null) {
            int[] bpos = evalCoordBlockPos(desc.argBlockPos(), state.matX, state.matY, state.matZ);
            NbtValue.NbtCompound bcmp = level.getBlockData(bpos[0], bpos[1], bpos[2]);
            if (bcmp != null) {
                NbtValue raw = (desc.argBlockPath() == null || desc.argBlockPath().isEmpty())
                        ? bcmp : MockWorld.readPath(bcmp, desc.argBlockPath());
                if (raw instanceof NbtValue.NbtCompound cmp) {
                    for (var e : cmp.entries().entrySet()) argMap.put(e.getKey(), nbtToJava(e.getValue()));
                }
            }
        }
        if (boundArgVals != null) {
            for (int i = 0; i < desc.boundArgNames().size() && i < boundArgVals.length; i++) {
                Object v = boundArgVals[i];
                argMap.put(desc.boundArgNames().get(i), (v instanceof NbtValue nv) ? nv.deepCopy() : v);
            }
        }

        boolean shortCircuitReturn = state.returnRunTagCall;
        state.returnRunTagCall = false;
        MockWorld activeLevel = (state != null && state.matLevel instanceof MockWorld mw) ? mw : level;
        AnchorKind anchor = AnchorKind.fromFlagBit(state.matAnchor);
        VanillaReferenceInterpreter interp = new VanillaReferenceInterpreter(engine.currentPack());
        List<ResourceId> targets = engine.currentPack().tagTargets(desc.target());
        boolean anyReturned = false;
        boolean anySuccess = false;
        int sumVal = 0;
        for (int i = 0; i < targets.size(); i++) {
            if (state.remainingQuota <= 0) break;
            VanillaReferenceInterpreter.ExecResult res = interp.execute(
                    targets.get(i), activeLevel, exec,
                    state.matX, state.matY, state.matZ,
                    state.matYaw, state.matPitch,
                    anchor, argMap,
                    new VanillaReferenceInterpreter.ExecConfig(Math.max(0, state.remainingQuota), Math.max(0, state.remainingForks))
            );
            state.remainingQuota -= res.commandsExecuted();
            state.remainingForks -= res.forksConsumed();
            if (res.hasReturned()) {
                if (shortCircuitReturn) {
                    state.hasReturned = true;
                    state.returnSuccess = res.returnSuccess();
                    state.returnValue = res.returnValue();
                    return;
                }
                anyReturned = true;
                anySuccess |= res.returnSuccess();
                sumVal += res.returnValue();
            }
        }
        if (anyReturned) {
            state.hasReturned = true;
            state.returnSuccess = anySuccess;
            state.returnValue = sumVal;
        }
    }

    // === LEVEL-FIRST DIMENSION & ANCHOR ABI HELPERS ===

    public static double entityEyeHeight(MockEntity executor, int anchorBit) {
        return (anchorBit == AnchorKind.EYES.flagBit() && executor != null) ? executor.eyeHeight() : 0.0;
    }

    public static MockWorld resolveLevel(MockWorld currentLevel, String dimStr) {
        return currentLevel != null ? currentLevel.resolveDimension(dimStr) : null;
    }

    public static MockWorld entityLevel(MockWorld currentLevel, MockEntity entity) {
        if (entity != null && currentLevel != null) {
            MockWorld resolved = currentLevel.resolveDimension(entity.dimension());
            if (resolved != null) return resolved;
        }
        return currentLevel;
    }

    public static double dimensionCoordScale(MockWorld fromLevel, MockWorld toLevel) {
        return MockWorld.dimensionCoordScale(fromLevel, toLevel);
    }

    public static boolean levelMatchesDim(MockWorld level, String expectedDim) {
        return level != null && expectedDim != null && expectedDim.equals(level.dimensionId());
    }

    // === ADR-2 / ADR-3 / ADR-8 CONTRACT HOOKS ===

    /**
     * Optional test/runtime handler stored in {@link JitExecState#executionContext} to intercept
     * ADR-3 stack-depth heap-queue trampoline invocations without static mutable state.
     */
    @FunctionalInterface
    public interface HeapQueueHandler {
        void invoke(
                JitExecState state,
                Object targetObj,
                MockWorld level,
                MockEntity exec,
                double x, double y, double z,
                float yaw, float pitch,
                int ctxFlags,
                Object[] macroArgs
        );
    }

    /**
     * ADR-3 stack-depth trampoline fallback when {@code state.callDepth >= state.safeStackDepth}.
     * Dispatches to an installed {@link HeapQueueHandler} in {@code state.executionContext} if present,
     * or executes via {@link VanillaReferenceInterpreter} against the host's pack without growing the
     * compiled JVM call stack further.
     */
    public static void invokeHeapQueueFallback(
            JitExecState state,
            Object targetObj,
            MockWorld level,
            MockEntity exec,
            double x, double y, double z,
            float yaw, float pitch,
            int ctxFlags,
            Object[] macroArgs
    ) {
        if (state.executionContext instanceof HeapQueueHandler handler) {
            handler.invoke(state, targetObj, level, exec, x, y, z, yaw, pitch, ctxFlags, macroArgs);
            return;
        }
        if (!(state.runtimeHost instanceof TieredJitEngine engine)) {
            return;
        }
        IrPack pack = engine.currentPack();
        AnchorKind anchor = AnchorKind.fromFlagBit(ctxFlags);
        VanillaReferenceInterpreter interp = new VanillaReferenceInterpreter(pack);
        List<ResourceId> targets;
        Map<String, Object> namedArgs = Map.of();
        if (targetObj instanceof Callee.Direct d) {
            targets = List.of(d.target());
        } else if (targetObj instanceof Callee.Tag t) {
            targets = pack.tagTargets(t.tagId());
        } else if (targetObj instanceof Callee.ParamMacro pm) {
            targets = List.of(pm.target());
            IrFunction fn = pack.function(pm.target());
            if (fn != null && macroArgs != null) {
                Map<String, Object> m = new LinkedHashMap<>();
                for (int i = 0; i < fn.params().size() && i < macroArgs.length; i++) {
                    m.put(fn.params().get(i).name(), macroArgs[i]);
                }
                namedArgs = m;
            }
        } else if (targetObj instanceof ResourceId rid) {
            targets = List.of(rid);
        } else {
            return;
        }

        boolean shortCircuitReturn = state.returnRunTagCall;
        state.returnRunTagCall = false;
        boolean isTagTarget = targetObj instanceof Callee.Tag || targetObj instanceof Callee.TagMacro;
        boolean anyReturned = false;
        boolean anyRetSucc = false;
        int sumRetVal = 0;
        for (int i = 0; i < targets.size(); i++) {
            if (state.remainingQuota <= 0) break;
            ResourceId tid = targets.get(i);
            if (pack.function(tid) == null) continue;
            VanillaReferenceInterpreter.ExecResult res = interp.execute(
                    tid, level, exec, x, y, z, yaw, pitch, anchor, namedArgs,
                    new VanillaReferenceInterpreter.ExecConfig(
                            Math.max(0, state.remainingQuota),
                            Math.max(0, state.remainingForks)));
            state.remainingQuota -= res.commandsExecuted();
            state.remainingForks -= res.forksConsumed();
            if (res.hasReturned()) {
                anyReturned = true;
                if (isTagTarget && shortCircuitReturn) {
                    anyRetSucc = res.returnSuccess();
                    sumRetVal = res.returnValue();
                    break;
                }
                anyRetSucc |= res.returnSuccess();
                sumRetVal += res.returnValue();
            }
        }
        state.hasReturned = anyReturned;
        state.returnSuccess = anyRetSucc;
        state.returnValue = sumRetVal;
    }

    /**
     * ADR-2 pre-parsed Vanilla action execution hook.
     */
    @SuppressWarnings("unchecked")
    public static void invokeVanillaAction(
            JitExecState state,
            MockWorld level,
            Object actionObj,
            boolean invalidatesBlockCache
    ) {
        if (actionObj instanceof java.util.function.BiConsumer<?, ?> bc) {
            ((java.util.function.BiConsumer<JitExecState, MockWorld>) bc).accept(state, level);
            if (invalidatesBlockCache) state.invalidateBlockCache();
            return;
        }
        if (actionObj instanceof Runnable r) {
            r.run();
            state.lastSuccess = true;
            state.lastResult = 1;
            if (invalidatesBlockCache) state.invalidateBlockCache();
            return;
        }
        invokeAnnotatedCommand(state, level, actionObj, invalidatesBlockCache);
    }

    /**
     * ADR-2 pre-parsed parameterized template action execution hook.
     */
    public static void invokeTemplateAction(
            JitExecState state,
            MockWorld level,
            Object templateObj,
            boolean invalidatesBlockCache,
            Object[] macroArgs,
            Object fnParamNamesObj
    ) {
        invokeMacroTemplateLine(state, level, templateObj, List.of(), macroArgs, fnParamNamesObj);
        if (invalidatesBlockCache) {
            state.invalidateBlockCache();
        }
    }

    /**
     * ADR-8 compile-time decoded residual predicate evaluation hook (zero re-parsing at runtime).
     */
    @SuppressWarnings("unchecked")
    public static boolean evalDecodedPredicate(
            JitExecState state,
            MockWorld level,
            MockEntity exec,
            double x, double y, double z,
            Object compiledCondition
    ) {
        if (compiledCondition == null) return false;
        if (compiledCondition instanceof Boolean b) return b;
        if (compiledCondition instanceof java.util.function.Predicate<?> p) {
            Object arg = state.lootContext != null ? state.lootContext : exec;
            return ((java.util.function.Predicate<Object>) p).test(arg);
        }
        if (compiledCondition instanceof PredExpr pe) {
            return evalPredInternal(pe, level, exec);
        }
        if (compiledCondition instanceof PredicateCacheSlot slot) {
            return level.evalInlinePredicateFallback(slot.predicateKey(), exec);
        }
        if (compiledCondition instanceof String s) {
            return level.evalInlinePredicateFallback(s, exec);
        }
        return false;
    }

    public static boolean isPosLoaded(MockWorld level, double x, double y, double z) {
        return isChunkLoaded(level, x, y, z);
    }

    @SuppressWarnings("unchecked")
    public static int matchesBlockPredicate(JitExecState state, MockWorld level, double x, double y, double z, Object predObj) {
        if (!isPosLoaded(level, x, y, z)) return -1;
        if (predObj instanceof BlockMatcher bm) {
            return level.matchesBlock(x, y, z, bm) ? 1 : 0;
        }
        if (predObj instanceof java.util.function.Predicate<?> p) {
            return ((java.util.function.Predicate<Object>) p).test(level) ? 1 : 0;
        }
        return 0;
    }

    public static int checkScoreMatches(
            MockWorld level,
            MockEntity exec,
            double x, double y, double z,
            Object holderObj,
            String objective,
            Object rangeObj
    ) {
        if (level == null || !(holderObj instanceof ScoreHolder holder) || objective == null || !(rangeObj instanceof ScoreRange range)) {
            return -1;
        }
        String key = resolveSingleMockScoreKey(level, exec, x, y, z, holder);
        if (key == null) return -1;
        if (!level.hasScore(key, objective)) return 0;
        return range.matches(level.getScore(key, objective)) ? 1 : 0;
    }

    public static int checkScoreCompare(
            MockWorld level,
            MockEntity exec,
            double x, double y, double z,
            Object lHolderObj,
            String lObj,
            int cmpOrd,
            Object rHolderObj,
            String rObj
    ) {
        if (level == null || !(lHolderObj instanceof ScoreHolder lh) || lObj == null
                || !(rHolderObj instanceof ScoreHolder rh) || rObj == null) {
            return -1;
        }
        String lk = resolveSingleMockScoreKey(level, exec, x, y, z, lh);
        if (lk == null) return -1;
        String rk = resolveSingleMockScoreKey(level, exec, x, y, z, rh);
        if (rk == null) return -1;
        if (!level.hasScore(lk, lObj) || !level.hasScore(rk, rObj)) return 0;
        int lv = level.getScore(lk, lObj);
        int rv = level.getScore(rk, rObj);
        CompareOp[] ops = CompareOp.values();
        if (cmpOrd < 0 || cmpOrd >= ops.length) return -1;
        boolean ok = switch (ops[cmpOrd]) {
            case EQ -> lv == rv;
            case LT -> lv < rv;
            case LE -> lv <= rv;
            case GT -> lv > rv;
            case GE -> lv >= rv;
        };
        return ok ? 1 : 0;
    }

    private static String resolveSingleMockScoreKey(
            MockWorld level, MockEntity exec, double x, double y, double z, ScoreHolder holder
    ) {
        if (holder instanceof ScoreHolder.Named n) return n.isWildcard() ? null : n.name();
        if (holder instanceof ScoreHolder.SelfEntity) return exec == null ? null : exec.name();
        if (holder instanceof ScoreHolder.Selected sel) {
            List<MockEntity> found = selectEntities(level, exec, x, y, z, sel.selector(), false);
            return found.size() == 1 ? found.get(0).name() : null;
        }
        return null;
    }

    public static int checkStopwatch(MockWorld level, Object idObj, Object rangeObj) {
        return -1;
    }

    // === PHASE 2 DOMAIN 1: VALUE-ORIENTED MICRO-OPS (SCOREBOARD, FUNCTION, SCALAR, TAG, DIM) ===

    private record MockResolvedFunctionTarget(ResourceId id, boolean isTag) {}
    private record MockMultiHolders(List<String> holders) {}

    public static Object resolveObjective(MockWorld level, String objName) {
        if (level == null || objName == null || objName.isEmpty()) return null;
        for (int i = 0; i < objName.length(); i++) {
            if (objName.charAt(i) <= ' ') return null;
        }
        return level.isObjectiveMissing(objName) ? null : objName;
    }

    public static Object resolveScoreHolder(
            JitExecState state,
            MockWorld level,
            MockEntity exec,
            double x, double y, double z,
            Object rawHolderObj
    ) {
        if (level == null || rawHolderObj == null) return null;
        if (rawHolderObj instanceof MockMultiHolders) return rawHolderObj;
        if (rawHolderObj instanceof ScoreHolder sh) {
            if (sh instanceof ScoreHolder.Named n) {
                return n.isWildcard() ? new MockMultiHolders(List.of("*")) : n.name();
            }
            if (sh instanceof ScoreHolder.SelfEntity) return exec == null ? List.of() : exec.name();
            if (sh instanceof ScoreHolder.Selected sel) {
                List<String> names = level.selectEntities(sel.selector(), exec, x, y, z, true)
                        .stream().map(MockEntity::name).toList();
                return sel.selector().isSingleEntity() ? names : new MockMultiHolders(names);
            }
            return null;
        }
        if (rawHolderObj instanceof SelectorPlan plan) {
            List<String> names = level.selectEntities(plan, exec, x, y, z, true)
                    .stream().map(MockEntity::name).toList();
            return plan.isSingleEntity() ? names : new MockMultiHolders(names);
        }
        if (rawHolderObj instanceof MockEntity e) {
            return e.name();
        }
        if (rawHolderObj instanceof List<?> list) {
            return list;
        }
        String text = (rawHolderObj instanceof NbtValue nv) ? nv.asString() : String.valueOf(rawHolderObj);
        if (text.isEmpty()) return null;
        for (int i = 0; i < text.length(); i++) {
            if (text.charAt(i) <= ' ') return null;
        }
        if ("*".equals(text)) return new MockMultiHolders(List.of("*"));
        if ("@s".equals(text)) return exec == null ? List.of() : exec.name();
        if (text.startsWith("@")) {
            try {
                SelectorPlan plan = SelectorPlan.parse(text);
                List<String> names = level.selectEntities(plan, exec, x, y, z, true)
                        .stream().map(MockEntity::name).toList();
                return plan.isSingleEntity() ? names : new MockMultiHolders(names);
            } catch (RuntimeException ignored) {
                return null;
            }
        }
        return text;
    }

    private static List<String> unpackMockHolders(
            JitExecState state, MockWorld level, MockEntity exec, double x, double y, double z, Object handle
    ) {
        if (handle == null) return List.of();
        if (handle instanceof String s) return s.isEmpty() ? List.of() : List.of(s);
        if (handle instanceof MockMultiHolders mh) return mh.holders();
        if (handle instanceof List<?> list) {
            List<String> out = new java.util.ArrayList<>(list.size());
            for (Object item : list) {
                if (item instanceof String s) out.add(s);
                else if (item instanceof MockEntity e) out.add(e.name());
            }
            return out;
        }
        Object resolved = resolveScoreHolder(state, level, exec, x, y, z, handle);
        if (resolved == null || resolved == handle) return List.of();
        return unpackMockHolders(state, level, exec, x, y, z, resolved);
    }

    private static String unpackSingleMockHolder(
            JitExecState state, MockWorld level, MockEntity exec, double x, double y, double z, Object handle
    ) {
        if (handle == null || handle instanceof MockMultiHolders) return null;
        if (handle instanceof String s) {
            return (s.isEmpty() || "*".equals(s)) ? null : s;
        }
        if (handle instanceof List<?> list) {
            if (list.size() != 1) return null;
            Object item = list.get(0);
            String only = item instanceof String s ? s : (item instanceof MockEntity e ? e.name() : null);
            return (only == null || only.isEmpty() || "*".equals(only)) ? null : only;
        }
        Object resolved = resolveScoreHolder(state, level, exec, x, y, z, handle);
        if (resolved == null || resolved == handle) return null;
        return unpackSingleMockHolder(state, level, exec, x, y, z, resolved);
    }

    public static int scoreGetDyn(
            JitExecState state,
            MockWorld level,
            MockEntity exec,
            double x, double y, double z,
            Object holderHandle,
            Object objectiveHandle
    ) {
        String obj = objectiveHandle instanceof String s ? s : null;
        String holder = unpackSingleMockHolder(state, level, exec, x, y, z, holderHandle);
        if (level == null || obj == null || holder == null || level.isObjectiveMissing(obj)) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return 0;
        }
        Integer v = level.getScoreRaw(holder, obj);
        if (v == null) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return 0;
        }
        state.lastSuccess = true;
        state.lastResult = v;
        return v;
    }

    public static void scoreMutateDyn(
            JitExecState state,
            MockWorld level,
            MockEntity exec,
            double x, double y, double z,
            Object holderHandle,
            Object objectiveHandle,
            int opOrd,
            int value
    ) {
        ScoreArithKind[] kinds = ScoreArithKind.values();
        if (level == null || opOrd < 0 || opOrd >= kinds.length) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        ScoreArithKind kind = kinds[opOrd];
        List<String> holders = unpackMockHolders(state, level, exec, x, y, z, holderHandle);
        if (holders.isEmpty()) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        if (kind == ScoreArithKind.RESET) {
            boolean resetAll = value != 0;
            String obj = resetAll ? null : (objectiveHandle instanceof String s ? s : null);
            if (!resetAll && (obj == null || level.isObjectiveMissing(obj))) {
                state.lastSuccess = false;
                state.lastResult = 0;
                return;
            }
            int count = 0;
            for (String h : holders) {
                if ("*".equals(h) || resetAll) {
                    count += level.resetAllScores(h, obj);
                } else {
                    level.resetScore(h, obj);
                    count++;
                }
            }
            state.lastSuccess = count > 0;
            state.lastResult = count;
            return;
        }
        String obj = objectiveHandle instanceof String s ? s : null;
        if (obj == null || level.isObjectiveMissing(obj)) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        if (kind == ScoreArithKind.ENABLE) {
            int count = 0;
            for (String h : holders) {
                if (!"*".equals(h) && level.enableTrigger(h, obj)) {
                    count++;
                }
            }
            state.lastSuccess = count > 0;
            state.lastResult = count;
            return;
        }
        if (!level.isObjectiveWritable(obj)) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        int total = 0;
        int validHolders = 0;
        for (String h : holders) {
            if ("*".equals(h)) continue;
            validHolders++;
            int next = switch (kind) {
                case SET, ASSIGN -> value;
                case ADD -> level.getScore(h, obj) + value;
                case SUB -> level.getScore(h, obj) - value;
                default -> value;
            };
            level.setScore(h, obj, next);
            total += next;
        }
        state.lastSuccess = validHolders > 0;
        state.lastResult = validHolders > 0 ? total : 0;
    }

    public static void scoreOpDyn(
            JitExecState state,
            MockWorld level,
            MockEntity exec,
            double x, double y, double z,
            Object dstHolderHandle,
            Object dstObjectiveHandle,
            int opOrd,
            Object srcHolderHandle,
            Object srcObjectiveHandle
    ) {
        ScoreArithKind[] kinds = ScoreArithKind.values();
        String dstObj = dstObjectiveHandle instanceof String s ? s : null;
        String srcObj = srcObjectiveHandle instanceof String s ? s : null;
        if (level == null || dstObj == null || srcObj == null
                || level.isObjectiveMissing(dstObj) || level.isObjectiveMissing(srcObj)
                || !level.isObjectiveWritable(dstObj)
                || opOrd < 0 || opOrd >= kinds.length) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        ScoreArithKind kind = kinds[opOrd];
        List<String> dstHolders = unpackMockHolders(state, level, exec, x, y, z, dstHolderHandle);
        List<String> srcHolders = unpackMockHolders(state, level, exec, x, y, z, srcHolderHandle);
        if (dstHolders.isEmpty() || srcHolders.isEmpty()) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        int acc = 0;
        boolean anyApplied = false;
        for (String dh : dstHolders) {
            if ("*".equals(dh)) continue;
            for (String sh : srcHolders) {
                if ("*".equals(sh)) continue;
                int a = level.getScore(dh, dstObj);
                int b = level.getScore(sh, srcObj);
                switch (kind) {
                    case SET, ASSIGN -> { level.setScore(dh, dstObj, b); anyApplied = true; }
                    case ADD -> { level.setScore(dh, dstObj, a + b); anyApplied = true; }
                    case SUB -> { level.setScore(dh, dstObj, a - b); anyApplied = true; }
                    case MUL -> { level.setScore(dh, dstObj, a * b); anyApplied = true; }
                    case DIV -> {
                        if (b == 0) {
                            state.lastSuccess = false;
                            state.lastResult = 0;
                            return;
                        }
                        level.setScore(dh, dstObj, Math.floorDiv(a, b));
                        anyApplied = true;
                    }
                    case MOD -> {
                        if (b == 0) {
                            state.lastSuccess = false;
                            state.lastResult = 0;
                            return;
                        }
                        level.setScore(dh, dstObj, Math.floorMod(a, b));
                        anyApplied = true;
                    }
                    case MIN -> { level.setScore(dh, dstObj, Math.min(a, b)); anyApplied = true; }
                    case MAX -> { level.setScore(dh, dstObj, Math.max(a, b)); anyApplied = true; }
                    case SWAP -> {
                        level.setScore(dh, dstObj, b);
                        level.setScore(sh, srcObj, a);
                        anyApplied = true;
                    }
                    default -> {
                        state.lastSuccess = false;
                        state.lastResult = 0;
                        return;
                    }
                }
            }
            acc += level.getScore(dh, dstObj);
        }
        state.lastSuccess = anyApplied;
        state.lastResult = anyApplied ? acc : 0;
    }

    public static int scoreMatchesDyn(
            JitExecState state,
            MockWorld level,
            MockEntity exec,
            double x, double y, double z,
            Object holderHandle,
            Object objectiveHandle,
            Object rangeObj
    ) {
        String obj = objectiveHandle instanceof String s ? s : null;
        String holder = unpackSingleMockHolder(state, level, exec, x, y, z, holderHandle);
        if (level == null || obj == null || holder == null || level.isObjectiveMissing(obj)) {
            return -1;
        }
        ScoreRange range = null;
        if (rangeObj instanceof ScoreRange sr) {
            range = sr;
        } else if (rangeObj instanceof String s) {
            try { range = ScoreRange.parse(s); } catch (RuntimeException ignored) { return -1; }
        }
        if (range == null) return -1;
        if (!level.hasScore(holder, obj)) return 0;
        return range.matches(level.getScore(holder, obj)) ? 1 : 0;
    }

    public static int scoreCompareDyn(
            JitExecState state,
            MockWorld level,
            MockEntity exec,
            double x, double y, double z,
            Object lHolderHandle,
            Object lObjectiveHandle,
            int cmpOrd,
            Object rHolderHandle,
            Object rObjectiveHandle
    ) {
        String lo = lObjectiveHandle instanceof String s ? s : null;
        String ro = rObjectiveHandle instanceof String s ? s : null;
        String lh = unpackSingleMockHolder(state, level, exec, x, y, z, lHolderHandle);
        String rh = unpackSingleMockHolder(state, level, exec, x, y, z, rHolderHandle);
        CompareOp[] ops = CompareOp.values();
        if (level == null || lo == null || ro == null || lh == null || rh == null
                || level.isObjectiveMissing(lo) || level.isObjectiveMissing(ro)
                || cmpOrd < 0 || cmpOrd >= ops.length) {
            return -1;
        }
        if (!level.hasScore(lh, lo) || !level.hasScore(rh, ro)) return 0;
        int lv = level.getScore(lh, lo);
        int rv = level.getScore(rh, ro);
        boolean ok = switch (ops[cmpOrd]) {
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
        for (int i = 0; i < ns.length(); i++) {
            char c = ns.charAt(i);
            if (!((c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '_' || c == '.' || c == '-')) return null;
        }
        for (int i = 0; i < path.length(); i++) {
            char c = path.charAt(i);
            if (!((c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '_' || c == '.' || c == '-' || c == '/')) return null;
        }
        return isTag ? ("#" + ns + ":" + path) : ResourceId.of(ns, path);
    }

    public static Object resolveFunctionTarget(MockWorld level, Object targetObj) {
        if (level == null || targetObj == null) return null;
        if (targetObj instanceof MockResolvedFunctionTarget rt) return rt;
        if (targetObj instanceof ResourceId rid) return new MockResolvedFunctionTarget(rid, false);
        String raw = String.valueOf(targetObj);
        if (raw.isEmpty()) return null;
        boolean isTag = raw.charAt(0) == '#';
        String body = isTag ? raw.substring(1) : raw;
        if (body.isEmpty()) return null;
        int colon = body.indexOf(':');
        String ns = colon >= 0 ? body.substring(0, colon) : "minecraft";
        String path = colon >= 0 ? body.substring(colon + 1) : body;
        if (composeResourceId(ns, path, false) == null) return null;
        return new MockResolvedFunctionTarget(ResourceId.of(ns, path), isTag);
    }

    public static void invokeResolvedFunction(
            JitExecState state,
            MockWorld level,
            Object resolvedFnObj,
            Object macroCompoundObj,
            boolean hasMacroArgs
    ) {
        boolean shortCircuitReturn = state.returnRunTagCall;
        state.returnRunTagCall = false;
        if (!(state.runtimeHost instanceof TieredJitEngine engine)
                || !(resolvedFnObj instanceof MockResolvedFunctionTarget rt)) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        Map<String, Object> argMap = null;
        if (hasMacroArgs) {
            if (macroCompoundObj instanceof NbtValue.NbtCompound cmp) {
                argMap = new LinkedHashMap<>();
                for (var e : cmp.entries().entrySet()) argMap.put(e.getKey(), nbtToJava(e.getValue()));
            } else if (macroCompoundObj instanceof Map<?, ?> m) {
                argMap = new LinkedHashMap<>();
                for (var e : m.entrySet()) argMap.put(String.valueOf(e.getKey()), e.getValue());
            } else {
                state.lastSuccess = false;
                state.lastResult = 0;
                return;
            }
        }
        List<ResourceId> targets = rt.isTag() ? engine.currentPack().tagTargets(rt.id()) : List.of(rt.id());
        if (targets.isEmpty()) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        MockWorld activeLevel = (state.matLevel instanceof MockWorld mw) ? mw : level;
        MockEntity exec = (MockEntity) state.matExecutor;
        boolean savedHasRet = state.hasReturned;
        boolean savedRetSucc = state.returnSuccess;
        int savedRetVal = state.returnValue;
        boolean anyRet = false;
        boolean anyRetSucc = false;
        int sumRetVal = 0;
        try {
            for (int i = 0; i < targets.size(); i++) {
                if (state.remainingQuota <= 0) break;
                ResourceId tid = targets.get(i);
                IrFunction targetFn = engine.currentPack().function(tid);
                if (targetFn == null) continue;
                state.hasReturned = false;
                state.returnSuccess = false;
                state.returnValue = 0;
                if (targetFn.kind() == FunctionKind.PLAIN) {
                    engine.execute(tid, state, activeLevel, exec,
                            state.matX, state.matY, state.matZ,
                            state.matYaw, state.matPitch, state.matAnchor);
                } else {
                    Object[] targetArgs = new Object[targetFn.params().size()];
                    for (int p = 0; p < targetFn.params().size(); p++) {
                        String pname = targetFn.params().get(p).name();
                        targetArgs[p] = argMap != null ? argMap.get(pname) : null;
                    }
                    engine.executeMacro(tid, state, activeLevel, exec,
                            state.matX, state.matY, state.matZ,
                            state.matYaw, state.matPitch, state.matAnchor, targetArgs);
                }
                if (state.hasReturned) {
                    anyRet = true;
                    if (rt.isTag() && shortCircuitReturn) {
                        anyRetSucc = state.returnSuccess;
                        sumRetVal = state.returnValue;
                        break;
                    }
                    anyRetSucc |= state.returnSuccess;
                    sumRetVal += state.returnValue;
                }
            }
        } finally {
            state.hasReturned = savedHasRet;
            state.returnSuccess = savedRetSucc;
            state.returnValue = savedRetVal;
        }
        state.lastSuccess = anyRet && anyRetSucc;
        state.lastResult = anyRet ? sumRetVal : 0;
    }

    public static void invokeResolvedFunctionWithData(
            JitExecState state,
            MockWorld level,
            Object resolvedFnObj,
            int srcKind,
            Object srcTarget,
            Object compiledPathObj
    ) {
        MockWorld activeLevel = (state.matLevel instanceof MockWorld mw) ? mw : level;
        MockEntity exec = (MockEntity) state.matExecutor;
        CompiledPath path = compiledPathObj instanceof CompiledPath cp ? cp : CompiledPath.ROOT;
        NbtValue found = null;
        if (activeLevel != null) {
            if (srcKind == 0) {
                ResourceId rid = resolveMockStorageIdObj(srcTarget);
                if (rid != null) {
                    found = path.isEmpty() ? activeLevel.getOrCreateStorage(rid) : activeLevel.getStoragePath(rid, path);
                }
            } else if (srcKind == 1 && srcTarget instanceof EntityRef ref) {
                List<MockEntity> ents = resolveEntities(ref, activeLevel, exec,
                        state.matX, state.matY, state.matZ, null, List.of());
                if (ents.size() == 1) {
                    MockEntity e = ents.get(0);
                    found = path.isEmpty() ? e.customData() : e.readEntityPath(path);
                }
            } else if (srcKind == 2 && srcTarget instanceof CoordExpr ce) {
                int[] pos = evalCoordBlockPos(ce, state.matX, state.matY, state.matZ);
                NbtValue.NbtCompound b = activeLevel.getBlockData(pos[0], pos[1], pos[2]);
                if (b != null) {
                    found = path.isEmpty() ? b : MockWorld.readPath(b, path);
                }
            }
        }
        if (!(found instanceof NbtValue.NbtCompound cmp)) {
            state.returnRunTagCall = false;
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        invokeResolvedFunction(state, activeLevel, resolvedFnObj, cmp, true);
    }

    public static boolean evalDynamicFunctionPredicate(
            JitExecState state,
            MockWorld level,
            Object resolvedFnObj
    ) {
        if (!(state.runtimeHost instanceof TieredJitEngine engine)
                || !(resolvedFnObj instanceof MockResolvedFunctionTarget rt)) {
            return false;
        }
        List<ResourceId> targets = rt.isTag() ? engine.currentPack().tagTargets(rt.id()) : List.of(rt.id());
        if (targets.isEmpty()) return false;
        MockWorld activeLevel = (state.matLevel instanceof MockWorld mw) ? mw : level;
        MockEntity exec = (MockEntity) state.matExecutor;
        boolean savedHasRet = state.hasReturned;
        boolean savedRetSucc = state.returnSuccess;
        int savedRetVal = state.returnValue;
        boolean anyTrue = false;
        try {
            for (int i = 0; i < targets.size(); i++) {
                ResourceId tid = targets.get(i);
                IrFunction targetFn = engine.currentPack().function(tid);
                if (targetFn == null) continue;
                state.hasReturned = false;
                state.returnSuccess = false;
                state.returnValue = 0;
                engine.execute(tid, state, activeLevel, exec,
                        state.matX, state.matY, state.matZ,
                        state.matYaw, state.matPitch, state.matAnchor);
                if (state.hasReturned && state.returnValue != 0) {
                    anyTrue = true;
                }
            }
        } finally {
            state.hasReturned = savedHasRet;
            state.returnSuccess = savedRetSucc;
            state.returnValue = savedRetVal;
        }
        return anyTrue;
    }

    public static void modifyTagDyn(
            JitExecState state,
            MockWorld level,
            MockEntity exec,
            double x, double y, double z,
            Object targetObj,
            String tag,
            boolean add
    ) {
        if (level == null || targetObj == null || tag == null || tag.isEmpty()) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        List<MockEntity> targets;
        if (targetObj instanceof EntityRef ref) {
            targets = resolveEntities(ref, level, exec, x, y, z, null, List.of());
        } else if (targetObj instanceof SelectorPlan plan) {
            targets = level.selectEntities(plan, exec, x, y, z, true);
        } else if (targetObj instanceof MockEntity e) {
            targets = List.of(e);
        } else if (targetObj instanceof String s) {
            if ("@s".equals(s)) {
                targets = exec == null ? List.of() : List.of(exec);
            } else if (s.startsWith("@")) {
                try {
                    targets = level.selectEntities(SelectorPlan.parse(s), exec, x, y, z, true);
                } catch (RuntimeException ignored) {
                    targets = List.of();
                }
            } else {
                targets = level.allEntities().stream().filter(e -> e.alive() && e.name().equals(s)).toList();
            }
        } else {
            targets = List.of();
        }
        int modified = 0;
        for (MockEntity e : targets) {
            boolean changed = add ? level.addEntityTag(e, tag) : level.removeEntityTag(e, tag);
            if (changed) modified++;
        }
        state.lastSuccess = modified > 0;
        state.lastResult = modified;
    }

    public static MockWorld resolveLevelDyn(MockWorld currentLevel, Object dimObj) {
        if (currentLevel == null || dimObj == null) return null;
        String dimStr = (dimObj instanceof ResourceId rid) ? rid.toString() : String.valueOf(dimObj);
        return currentLevel.resolveDimension(dimStr);
    }

    public static boolean levelMatchesDimDyn(MockWorld level, Object expectedDimObj) {
        if (level == null || expectedDimObj == null) return false;
        String dimStr;
        if (expectedDimObj instanceof ResourceId rid) {
            dimStr = rid.toString();
        } else {
            try {
                dimStr = ResourceId.parse(String.valueOf(expectedDimObj)).toString();
            } catch (RuntimeException ignored) {
                return false;
            }
        }
        return dimStr.equals(level.dimensionId());
    }

    // ---- Phase 3 Domain-2 Read-Only NBT Prefix Navigation Micro-Ops ----

    private static ResourceId resolveMockStorageIdObj(Object storageIdObj) {
        if (storageIdObj instanceof ResourceId rid) return rid;
        if (storageIdObj instanceof String s && !s.isEmpty() && !s.startsWith("#")) {
            try {
                return ResourceId.parse(s);
            } catch (RuntimeException ignored) {
                return null;
            }
        }
        return null;
    }

    public static Object getStorageRoot(MockWorld level, Object storageIdObj) {
        if (level == null) return null;
        ResourceId rid = resolveMockStorageIdObj(storageIdObj);
        if (rid == null) return null;
        return level.getOrCreateStorage(rid);
    }

    public static Object getEntityRoot(MockWorld level, MockEntity target) {
        if (level == null || target == null || !target.alive()) return null;
        return target.customData();
    }

    public static Object nbtGetKey(Object parentTag, String key) {
        if (!(parentTag instanceof NbtValue.NbtCompound cmp) || key == null) return null;
        return cmp.get(key);
    }

    public static Object nbtGetIndex(Object parentTag, int index) {
        if (parentTag instanceof NbtValue.NbtList list) {
            int size = list.size();
            int pos = index < 0 ? size + index : index;
            return (pos >= 0 && pos < size) ? list.get(pos) : null;
        }
        if (parentTag instanceof NbtValue.NbtIntArray arr) {
            int[] vals = arr.values();
            int pos = index < 0 ? vals.length + index : index;
            return (pos >= 0 && pos < vals.length) ? new NbtValue.NbtInt(vals[pos]) : null;
        }
        if (parentTag instanceof NbtValue.NbtDoubleArray arr) {
            double[] vals = arr.values();
            int pos = index < 0 ? vals.length + index : index;
            return (pos >= 0 && pos < vals.length) ? new NbtValue.NbtDouble(vals[pos]) : null;
        }
        return null;
    }

    public static int nbtTagToScaledInt(JitExecState state, Object tagOrNull, double scale, boolean hasScale) {
        if (!(tagOrNull instanceof NbtValue nv)) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return 0;
        }
        if (hasScale && !nv.isNumeric()) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return 0;
        }
        int res = nv.dataGetResult(hasScale ? scale : 1.0);
        state.lastSuccess = true;
        state.lastResult = res;
        return res;
    }

    public static boolean nbtTagExists(Object tagOrNull) {
        return tagOrNull instanceof NbtValue;
    }
}
