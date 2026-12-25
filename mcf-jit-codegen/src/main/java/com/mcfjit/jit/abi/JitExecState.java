package com.mcfjit.jit.abi;

import com.mcfjit.ir.model.AnchorKind;

/**
 * Reusable execution state passed as argument 0 to every JIT-compiled function.
 * Public fields allow single-instruction {@code GETFIELD}/{@code PUTFIELD} access
 * without virtual dispatch or object allocation.
 */
public final class JitExecState {

    /**
     * Optional contract for adapter-owned reusable callback / frame-control objects stored in
     * {@link #reusableResultCallback} or {@link #reusableFrameControl} that can reset all
     * transient execution references in place when {@link #scrub()} returns this state to the pool
     * (Battle C2), avoiding per-call reallocation of wrapper + lambda + cached {@code Frame} objects
     * while strictly upholding ADR-7's zero retained world/entity/server/ExecutionContext invariant.
     */
    public interface ResettableCallback {
        void resetForPool();
    }

    /**
     * Optional contract for adapter-owned mutable {@code CommandSourceStack} views stored in
     * {@link #mutableCssView} so {@link #invalidateCssCache()} can invalidate cached entity
     * display/text names without wiping the view object or disturbing active reentrant pool frames.
     */
    public interface NameInvalidatableCss {
        void invalidateCachedNames();
    }

    /**
     * Adapter-registered exception-unwind drain hook (zero {@code net.minecraft.*} imports!):
     * invoked automatically by {@link #scrub()} / {@link #reset(int, int, boolean)} whenever
     * {@link #spillDepth} is still {@code > 0} so an uncaught exception can NEVER leave a dangling
     * {@code activeSpillState} sentinel on {@code ServerScoreboard}.
     */
    @FunctionalInterface
    public interface SpillDrainHook {
        void drainPendingSpillsForState(JitExecState state);
    }

    /** Initial pooled value-buffer capacity for Stage 3B Shadow Spill Frames. */
    public static final int DEFAULT_SPILL_VALS_CAP = 64;
    /** Maximum active Stage 3B Shadow Spill Frame nesting depth before eager drain fallback. */
    public static final int MAX_SHADOW_SPILL_DEPTH = 16;

    /**
     * Default safe JVM call-stack depth before non-tail function calls trampoline onto
     * the shared heap-backed execution queue (ADR-3), eliminating {@link StackOverflowError}
     * up to the full 65,536 command quota.
     */
    public static final int DEFAULT_SAFE_STACK_DEPTH = 256;

    public int remainingQuota;
    public int remainingForks;
    /** Read-only per-chain fork cap matching Vanilla {@code BuildContexts} (ADR-3). */
    public int forkLimit;
    /** Current JVM call-stack depth for non-tail function calls (ADR-3). */
    public int callDepth;
    /** Configurable safe JVM stack depth threshold (defaults to {@link #DEFAULT_SAFE_STACK_DEPTH}). */
    public int safeStackDepth = DEFAULT_SAFE_STACK_DEPTH;

    public int returnValue;
    public boolean returnSuccess;
    public boolean hasReturned;
    /** Transient flag set only around {@code return run function #tag} calls (Vanilla queueFunctionsAsReturn). */
    public boolean returnRunTagCall;
    public boolean strictQuota;

    public int lastResult;
    public boolean lastSuccess;
    /** Accumulated command-block success count driven by {@code StoreMode.COUNT_SUCCESS}. */
    public int successCount;

    // Lazy materialized 5D context fields (populated ONLY by CtxMaterialize before OpaqueInvoke / DynamicMacroInvoke)
    public double matX;
    public double matY;
    public double matZ;
    public float matYaw;
    public float matPitch;
    public Object matExecutor;
    public Object matLevel;
    public int matAnchor;

    /**
     * Zero-overhead callee fault-isolation handler invoked ONLY when a compiled function throws
     * from {@code $runChecked}, eliminating per-edge {@code MethodHandles.catchException} /
     * {@code guardWithCatch} {@code LambdaForm} wrappers on hot {@code INVOKEDYNAMIC} callsites.
     */
    @FunctionalInterface
    public interface CalleeFaultHandler {
        void onCalleeFault(Object slotToken, Throwable cause) throws Throwable;
    }

    /** Optional host reference (e.g. TieredCallSiteRuntime / TieredJitEngine) for predicates and dynamic macros. */
    public Object runtimeHost;
    /** Active fault handler for compiled {@code $runChecked} entry bridges (cleared on {@link #scrub()}). */
    public CalleeFaultHandler calleeFaultHandler;

    public static void dispatchCalleeFault(JitExecState state, Object slotToken, Throwable cause) throws Throwable {
        CalleeFaultHandler handler = state != null ? state.calleeFaultHandler : null;
        if (handler != null && slotToken != null) {
            handler.onCalleeFault(slotToken, cause);
            return;
        }
        throw cause;
    }

    // ADR-2 / ADR-3 / ADR-8 zero-hot-path-cost adapter slots (never passed in hot method signatures)
    /** Original entry {@code CommandSourceStack} template preserving permissions, sender, and silent flag. */
    public Object baseSource;
    /** Borrowed or lazily-pooled shared Vanilla {@code ExecutionContext} (or test heap-queue handler). */
    public Object executionContext;
    /** Optional {@code LootContext} passthrough for {@code PredicateFastPathSpi} mixed partial-native leaves. */
    public Object lootContext;
    /** Adapter-owned depth-pooled zero-allocation {@code LootContext} pool (Stage 3C.1, zero {@code net.minecraft.*} imports). */
    public Object reusableLootCtxPool;
    /** Adapter-owned reusable zero-allocation {@code CommandResultCallback} slot. */
    public Object reusableResultCallback;
    /** Adapter-owned reusable zero-allocation {@code Frame.FrameControl} slot. */
    public Object reusableFrameControl;

    // Intra-LevelChunkSection 16^3 block lookup cache (MC-version-independent Object ref, invalidated per reset & world barrier)
    public Object cachedChunkLevel;
    public int cachedSecX = Integer.MIN_VALUE;
    public int cachedSecY = Integer.MIN_VALUE;
    public int cachedSecZ = Integer.MIN_VALUE;
    // Flat block chunk/section cache fields (Stage 3 P2-2: zero wrapper allocation, cleared on invalidateBlockCache/reset/scrub)
    public Object cachedBlockChunk;
    public Object cachedBlockChunkSection;
    public long cachedBlockUnloadEpoch;

    // Reusable immutable CommandSourceStack (with CommandResultCallback.EMPTY) for direct leaf command dispatch
    public Object cachedCss;
    public Object cachedCssLevel;
    public Object cachedCssExec;
    public double cachedCssX;
    public double cachedCssY;
    public double cachedCssZ;
    public float cachedCssYaw;
    public float cachedCssPitch;
    public int cachedCssAnchor;
    public Object cachedCssCustomName;

    // Cached effective permission parse source & normalized permission key (invalidated on fnComp/baseSource change or reset/scrub)
    public Object cachedPermBaseRef;
    public Object cachedFnCompRef;
    public Object cachedEffectivePermSource;
    public Object cachedEffectivePermKey;

    // Adapter-owned pooled mutable CommandSourceStack views (Stage 3A.3, zero net.minecraft.* imports!)
    /** Single non-reentrant mutable view for {@code LEAF_SAFE} Vanilla commands. */
    public Object mutableCssView;
    /** Depth-indexed pool of mutable views for reentrant {@code LEAF_WATERMARK} Vanilla commands. */
    public Object[] mutableCssPool;
    /** Current nesting depth inside {@link #mutableCssPool}. */
    public int mutableCssDepth;

    // Stage 3B: Pooled zero-allocation Shadow Spill Frame + callbackSeq optimistic reload guard
    /** Monotonic counter bumped on every shadow-spill drain / external scoreboard or function callback. */
    public int callbackSeq;
    /** Pooled flat value buffer storing dirty promoted slot values for all active shadow frames. */
    public int[] spillVals = new int[DEFAULT_SPILL_VALS_CAP];
    /** Active shadow frame metadata ({@link ShadowSpillMeta} or adapter-linked wrapper, 0 alloc). */
    public Object[] spillSlotsMeta = new Object[MAX_SHADOW_SPILL_DEPTH];
    /** Active shadow frame dirty bitmasks ({@code dirtyMask & flushMask}). */
    public long[] spillDirtyMasks = new long[MAX_SHADOW_SPILL_DEPTH];
    /** Active shadow frame presence bitmasks (bit=1 -> setNamedScore; bit=0 with dirty=1 -> resetNamedScore). */
    public long[] spillPresentMasks = new long[MAX_SHADOW_SPILL_DEPTH];
    /** Base offset into {@link #spillVals} for each active shadow frame. */
    public int[] spillBases = new int[MAX_SHADOW_SPILL_DEPTH];
    /** Number of slots reserved in {@link #spillVals} for each active shadow frame. */
    public int[] spillCounts = new int[MAX_SHADOW_SPILL_DEPTH];
    /** Current nesting depth of active shadow spill frames ({@code 0..MAX_SHADOW_SPILL_DEPTH}). */
    public int spillDepth;
    /** Active count of shadow frames containing any non-DUMMY or unknown objective (counter for clean nested pop). */
    public int nonDummyActiveCount;
    /** Active level reference for shadow spill draining (nulled on pop/drain/scrub — ADR-7). */
    public Object spillLevel;
    /** Saved previous scoreboard {@code activeSpillState} sentinel per nested shadow frame. */
    public Object[] spillPrevSentinels = new Object[MAX_SHADOW_SPILL_DEPTH];
    /** Per-frame level reference for cross-dimension nested shadow frames (nulled on pop/drain/scrub). */
    public Object[] spillLevels = new Object[MAX_SHADOW_SPILL_DEPTH];
    /** Per-frame non-DUMMY objective flag so pop cleanly decrements {@link #nonDummyActiveCount}. */
    public boolean[] spillHasNonDummy = new boolean[MAX_SHADOW_SPILL_DEPTH];
    /** Adapter-registered unwind drain hook invoked if {@link #scrub()} observes {@code spillDepth > 0}. */
    public SpillDrainHook spillDrainHook;

    public JitExecState() {
        reset(65536, 65536, false);
    }

    /**
     * Checks {@code callDepth < safeStackDepth} and increments {@code callDepth} if allowed.
     * Kept tiny so HotSpot C2 inlines it unconditionally while minimizing call-site bytecode size.
     */
    public boolean enterCall() {
        int d = this.callDepth;
        if (d >= this.safeStackDepth) {
            return false;
        }
        this.callDepth = d + 1;
        return true;
    }

    /** Decrements {@code callDepth} after a normal-path inter-function call returns. */
    public void exitCall() {
        this.callDepth--;
    }

    public void invalidateBlockCache() {
        this.cachedChunkLevel = null;
        this.cachedSecX = Integer.MIN_VALUE;
        this.cachedSecY = Integer.MIN_VALUE;
        this.cachedSecZ = Integer.MIN_VALUE;
        this.cachedBlockChunk = null;
        this.cachedBlockChunkSection = null;
        this.cachedBlockUnloadEpoch = 0L;
    }

    public void invalidateCssCache() {
        this.cachedCss = null;
        this.cachedCssLevel = null;
        this.cachedCssExec = null;
        this.cachedCssCustomName = null;
        if (this.mutableCssView instanceof NameInvalidatableCss nic) {
            nic.invalidateCachedNames();
        }
        Object[] pool = this.mutableCssPool;
        if (pool != null) {
            for (int i = 0; i < pool.length; i++) {
                if (pool[i] instanceof NameInvalidatableCss nic) {
                    nic.invalidateCachedNames();
                }
            }
        }
    }

    private void scrubMutableCssViews() {
        if (this.mutableCssView instanceof ResettableCallback rc) {
            rc.resetForPool();
        } else {
            this.mutableCssView = null;
        }
        Object[] pool = this.mutableCssPool;
        if (pool != null) {
            for (int i = 0; i < pool.length; i++) {
                if (pool[i] instanceof ResettableCallback rc) {
                    rc.resetForPool();
                } else {
                    pool[i] = null;
                }
            }
        }
        this.mutableCssDepth = 0;
    }

    private void scrubReusableLootCtxPool() {
        if (this.reusableLootCtxPool instanceof ResettableCallback rc) {
            rc.resetForPool();
        } else {
            this.reusableLootCtxPool = null;
        }
    }

    public void invalidatePermCache() {
        this.cachedPermBaseRef = null;
        this.cachedFnCompRef = null;
        this.cachedEffectivePermSource = null;
        this.cachedEffectivePermKey = null;
    }

    /** Ensures {@link #spillVals} can hold at least {@code needed} ints, growing geometrically only on demand. */
    public int[] ensureSpillValsCapacity(int needed) {
        int[] cur = this.spillVals;
        if (needed <= cur.length) {
            return cur;
        }
        int newCap = Math.max(needed, cur.length << 1);
        int[] grown = new int[newCap];
        System.arraycopy(cur, 0, grown, 0, cur.length);
        this.spillVals = grown;
        return grown;
    }

    private void drainAndClearShadowSpill() {
        if (this.spillDepth > 0 && this.spillDrainHook != null) {
            SpillDrainHook hook = this.spillDrainHook;
            try {
                hook.drainPendingSpillsForState(this);
            } finally {
                clearShadowSpillRefs();
            }
            return;
        }
        clearShadowSpillRefs();
    }

    /**
     * Unwinds any Shadow Spill frames leaked past {@code savedSpillDepth} during abnormal callee exit.
     */
    public void unwindLeakedSpillFrames(int savedSpillDepth) {
        if (this.spillDepth <= savedSpillDepth) {
            return;
        }
        SpillDrainHook hook = this.spillDrainHook;
        if (hook != null) {
            try {
                hook.drainPendingSpillsForState(this);
            } finally {
                if (this.spillDepth > savedSpillDepth) {
                    clearLeakedSpillFrames(savedSpillDepth);
                }
            }
        } else {
            clearLeakedSpillFrames(savedSpillDepth);
        }
    }

    private void clearLeakedSpillFrames(int savedSpillDepth) {
        int cur = Math.min(this.spillDepth, MAX_SHADOW_SPILL_DEPTH);
        int target = Math.max(0, savedSpillDepth);
        for (int d = cur - 1; d >= target; d--) {
            if (this.spillHasNonDummy[d]) {
                this.nonDummyActiveCount = Math.max(0, this.nonDummyActiveCount - 1);
            }
            this.spillSlotsMeta[d] = null;
            this.spillDirtyMasks[d] = 0L;
            this.spillPresentMasks[d] = 0L;
            this.spillBases[d] = 0;
            this.spillCounts[d] = 0;
            this.spillPrevSentinels[d] = null;
            this.spillLevels[d] = null;
            this.spillHasNonDummy[d] = false;
        }
        this.spillDepth = target;
        this.spillLevel = (target > 0) ? this.spillLevels[target - 1] : null;
        this.callbackSeq++;
    }

    private void clearShadowSpillRefs() {
        this.callbackSeq = 0;
        this.spillDepth = 0;
        this.nonDummyActiveCount = 0;
        this.spillLevel = null;
        this.spillDrainHook = null;
        if (this.spillVals.length > DEFAULT_SPILL_VALS_CAP * 4) {
            this.spillVals = new int[DEFAULT_SPILL_VALS_CAP];
        }
        Object[] metas = this.spillSlotsMeta;
        Object[] prevs = this.spillPrevSentinels;
        Object[] lvls = this.spillLevels;
        long[] dm = this.spillDirtyMasks;
        long[] pm = this.spillPresentMasks;
        int[] bases = this.spillBases;
        int[] counts = this.spillCounts;
        boolean[] nd = this.spillHasNonDummy;
        for (int i = 0; i < MAX_SHADOW_SPILL_DEPTH; i++) {
            metas[i] = null;
            prevs[i] = null;
            lvls[i] = null;
            dm[i] = 0L;
            pm[i] = 0L;
            bases[i] = 0;
            counts[i] = 0;
            nd[i] = false;
        }
    }

    /**
     * Lightweight reset for consecutive top-level members in a {@code #minecraft:tick} / tag batch,
     * preserving pooled reusable views, callbacks, and {@link #runtimeHost} while giving each member
     * a completely fresh quota, fork limit, return state, and cache boundary.
     */
    public void resetForNextBatchMember(int maxQuota, int maxForks, Object newBaseSource) {
        this.remainingQuota = maxQuota;
        this.remainingForks = maxForks;
        this.forkLimit = maxForks;
        this.callDepth = 0;
        if (this.safeStackDepth <= 0) {
            this.safeStackDepth = DEFAULT_SAFE_STACK_DEPTH;
        }
        this.returnValue = 0;
        this.returnSuccess = false;
        this.hasReturned = false;
        this.returnRunTagCall = false;
        this.strictQuota = false;
        this.lastResult = 0;
        this.lastSuccess = false;
        this.successCount = 0;
        this.matX = 0;
        this.matY = 0;
        this.matZ = 0;
        this.matYaw = 0;
        this.matPitch = 0;
        this.matExecutor = null;
        this.matLevel = null;
        this.matAnchor = AnchorKind.FEET.flagBit();
        this.baseSource = newBaseSource;
        this.executionContext = null;
        this.lootContext = null;
        if (this.reusableResultCallback instanceof ResettableCallback rc) {
            rc.resetForPool();
        } else {
            this.reusableResultCallback = null;
        }
        if (this.reusableFrameControl instanceof ResettableCallback rc) {
            rc.resetForPool();
        } else {
            this.reusableFrameControl = null;
        }
        invalidateBlockCache();
        invalidateCssCache();
        invalidatePermCache();
        scrubMutableCssViews();
        scrubReusableLootCtxPool();
        if (this.spillDepth > 0 || this.spillLevel != null) {
            drainAndClearShadowSpill();
        }
    }

    public void reset(int maxQuota, int maxForks, boolean strictQuota) {
        this.remainingQuota = maxQuota;
        this.remainingForks = maxForks;
        this.forkLimit = maxForks;
        this.callDepth = 0;
        if (this.safeStackDepth <= 0) {
            this.safeStackDepth = DEFAULT_SAFE_STACK_DEPTH;
        }
        this.returnValue = 0;
        this.returnSuccess = false;
        this.hasReturned = false;
        this.returnRunTagCall = false;
        this.strictQuota = strictQuota;
        this.lastResult = 0;
        this.lastSuccess = false;
        this.successCount = 0;
        this.matX = 0;
        this.matY = 0;
        this.matZ = 0;
        this.matYaw = 0;
        this.matPitch = 0;
        this.matExecutor = null;
        this.matLevel = null;
        this.matAnchor = AnchorKind.FEET.flagBit();
        invalidateBlockCache();
        invalidateCssCache();
        invalidatePermCache();
        scrubMutableCssViews();
        scrubReusableLootCtxPool();
        drainAndClearShadowSpill();
    }

    /**
     * Nulls ALL object references and resets all transient state so pooled {@link JitExecState}
     * instances NEVER retain {@code ServerLevel}, {@code Entity}, {@code CommandSourceStack},
     * {@code ExecutionContext}, {@code LootContext}, or runtime host references between top-level calls (ADR-7).
     */
    public void scrub() {
        this.remainingQuota = 0;
        this.remainingForks = 0;
        this.forkLimit = 0;
        this.callDepth = 0;
        this.safeStackDepth = DEFAULT_SAFE_STACK_DEPTH;
        this.returnValue = 0;
        this.returnSuccess = false;
        this.hasReturned = false;
        this.returnRunTagCall = false;
        this.strictQuota = false;
        this.lastResult = 0;
        this.lastSuccess = false;
        this.successCount = 0;
        this.matX = 0;
        this.matY = 0;
        this.matZ = 0;
        this.matYaw = 0;
        this.matPitch = 0;
        this.matExecutor = null;
        this.matLevel = null;
        this.matAnchor = AnchorKind.FEET.flagBit();
        this.runtimeHost = null;
        this.calleeFaultHandler = null;
        this.baseSource = null;
        this.executionContext = null;
        this.lootContext = null;
        if (this.reusableResultCallback instanceof ResettableCallback rc) {
            rc.resetForPool();
        } else {
            this.reusableResultCallback = null;
        }
        if (this.reusableFrameControl instanceof ResettableCallback rc) {
            rc.resetForPool();
        } else {
            this.reusableFrameControl = null;
        }
        this.cachedCssX = 0;
        this.cachedCssY = 0;
        this.cachedCssZ = 0;
        this.cachedCssYaw = 0;
        this.cachedCssPitch = 0;
        this.cachedCssAnchor = 0;
        invalidateBlockCache();
        invalidateCssCache();
        invalidatePermCache();
        scrubMutableCssViews();
        scrubReusableLootCtxPool();
        drainAndClearShadowSpill();
    }

    /**
     * Lightweight per-evaluation scrub for compiled predicate fast-paths: clears all per-entity
     * and per-call object references ({@code lootContext}, {@code runtimeHost}, {@code baseSource},
     * {@code executionContext}, materialized context, CSS cache) while intentionally preserving
     * the 16&sup3; {@code LevelChunkSection} cache ({@code cachedChunkLevel}, {@code cachedSecX/Y/Z},
     * {@code cachedBlockChunk}, {@code cachedBlockChunkSection}, {@code cachedBlockUnloadEpoch})
     * across consecutive entities within the same tick.
     * <p>
     * Callers MUST still invalidate the preserved block cache via {@link #invalidateBlockCache()}
     * whenever the target level, server tick, or reload epoch changes, and on server stop / reload.
     */
    public void scrubPredicateKeepingBlockCache() {
        this.lastResult = 0;
        this.lastSuccess = false;
        this.successCount = 0;
        this.matX = 0;
        this.matY = 0;
        this.matZ = 0;
        this.matYaw = 0;
        this.matPitch = 0;
        this.matExecutor = null;
        this.matLevel = null;
        this.matAnchor = AnchorKind.FEET.flagBit();
        this.runtimeHost = null;
        this.calleeFaultHandler = null;
        this.baseSource = null;
        this.executionContext = null;
        this.lootContext = null;
        if (this.reusableResultCallback instanceof ResettableCallback rc) {
            rc.resetForPool();
        } else {
            this.reusableResultCallback = null;
        }
        if (this.reusableFrameControl instanceof ResettableCallback rc) {
            rc.resetForPool();
        } else {
            this.reusableFrameControl = null;
        }
        invalidateCssCache();
        invalidatePermCache();
        scrubMutableCssViews();
        scrubReusableLootCtxPool();
        if (this.spillDepth > 0 || this.spillLevel != null) {
            drainAndClearShadowSpill();
        }
    }

    /**
     * Full teardown scrub invoked when discarding a {@link JitExecState} instead of returning it
     * to a pool: calls {@link #scrub()} and explicitly drops even {@link ResettableCallback} slots.
     */
    public void releaseAll() {
        scrub();
        this.reusableResultCallback = null;
        this.reusableFrameControl = null;
        this.reusableLootCtxPool = null;
        this.mutableCssView = null;
        this.mutableCssPool = null;
        this.mutableCssDepth = 0;
    }
}
