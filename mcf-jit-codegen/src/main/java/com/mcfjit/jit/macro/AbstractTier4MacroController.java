package com.mcfjit.jit.macro;

import com.mcfjit.frontend.McArgUnpacker;
import com.mcfjit.frontend.lift.BrigadierToIrLifter;
import com.mcfjit.frontend.packrat.BrigadierIncrementalMacroEngine;
import com.mcfjit.frontend.packrat.PackratEngineConfig;
import com.mcfjit.frontend.packrat.brigadier.CommandTrackedInput;
import com.mcfjit.frontend.packrat.core.IncrementalParseState;
import com.mcfjit.frontend.packrat.fusion.FusedMacroInvoker;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.BooleanSupplier;

/**
 * Shared lock-free execution, permission-scoped LRU shape table, 2-strike hysteresis promotion,
 * copy-on-write sorted {@link CompiledShape} publishing, and global compiled-spine budget accounting
 * for both {@link Tier4FusedMacroLine} and {@link Tier4FusedMacroFunction}.
 * <p>
 * Unifies the reusable {@link IncrementalParseState} {@link ThreadLocal} across line and
 * whole-function Tier-4 controllers so threads retain only ONE guard parse state instead of two.
 */
public abstract class AbstractTier4MacroController<S, C extends AbstractTier4MacroController.BaseScopeState<S>> {

    protected static final Object NULL_SCOPE_SENTINEL = new Object();

    @SuppressWarnings("rawtypes")
    private static final ThreadLocal<IncrementalParseState> THREAD_GUARD_STATE =
            ThreadLocal.withInitial(IncrementalParseState::createReusable);

    @SuppressWarnings("rawtypes")
    static final CompiledShape[] EMPTY_SHAPES = new CompiledShape[0];

    record CompiledShape<S>(
            long fingerprint,
            FusedMacroInvoker<S> invoker,
            boolean zeroStringify,
            boolean fullyNative,
            boolean needsGuardState
    ) {}

    abstract static class BaseScopeState<S> {
        final Object cacheKey;
        /** Copy-on-write array kept sorted with zero-full-line shapes BEFORE full-line shapes. */
        @SuppressWarnings("unchecked")
        volatile CompiledShape<S>[] shapes = EMPTY_SHAPES;
        volatile CompiledShape<S> preferred;
        CompiledShape<S> lastFallbackHit;
        volatile boolean fallbackReleased;
        volatile boolean evicted;
        int discoveryBudget;
        int declinedAttempts;
        /** Cool-down preventing wasted megamorphic shape probes after repeated total misses. */
        int consecutiveTotalMisses;
        int missSkipRemaining;

        BaseScopeState(Object cacheKey, int initialBudget) {
            this.cacheKey = cacheKey;
            this.discoveryBudget = initialBudget;
        }

        boolean needsDiscovery(int maxShapes) {
            return shapes.length < maxShapes && discoveryBudget > 0;
        }
    }

    protected final BrigadierIncrementalMacroEngine<S> engine;
    protected final List<String> callerParamNames;
    protected final BrigadierToIrLifter.LiftOptions liftOptions;
    protected final IrPhase2Compiler phase2Compiler;
    protected final Executor asyncCompileExecutor;
    protected final BooleanSupplier generationValid;

    // Lock-free read state: monomorphic fast-path + bounded ConcurrentHashMap
    protected volatile C fastScope;
    protected final ConcurrentHashMap<Object, C> scopes = new ConcurrentHashMap<>();
    protected final Object writeLock = new Object();
    protected final LinkedHashMap<Object, C> lruOrder;

    protected final LongAdder tier4Hits = new LongAdder();
    protected final LongAdder tier4Deopts = new LongAdder();
    protected final AtomicInteger pendingAsyncCompiles = new AtomicInteger(0);

    protected AbstractTier4MacroController(
            BrigadierIncrementalMacroEngine<S> engine,
            List<String> callerParamNames,
            BrigadierToIrLifter.LiftOptions liftOptions,
            IrPhase2Compiler phase2Compiler,
            Executor asyncCompileExecutor,
            BooleanSupplier generationValid,
            int lruInitialCapacity
    ) {
        this.engine = Objects.requireNonNull(engine, "engine");
        this.callerParamNames = List.copyOf(Objects.requireNonNull(callerParamNames, "callerParamNames"));
        this.liftOptions = liftOptions != null ? liftOptions : BrigadierToIrLifter.LiftOptions.DEFAULT;
        this.phase2Compiler = phase2Compiler;
        this.asyncCompileExecutor = asyncCompileExecutor;
        this.generationValid = generationValid;
        this.lruOrder = new LinkedHashMap<>(lruInitialCapacity, 0.75f, true);
    }

    protected abstract C createScope(Object cacheKey, int initialBudget);

    protected Object permissionKeyOf(S source) {
        McArgUnpacker u = engine.unpacker();
        return (u != null && source != null) ? u.permissionCacheKey(source) : null;
    }

    protected static Object cacheKeyOf(Object permKey) {
        return permKey != null ? permKey : NULL_SCOPE_SENTINEL;
    }

    protected boolean checkNeedsDiscovery(Object cacheKey) {
        C s = scopes.get(cacheKey);
        return s == null || s.needsDiscovery(engine.config().maxShapesPerLine());
    }

    protected static <S> boolean hasCompiledFingerprint(BaseScopeState<S> scope, long fp) {
        for (CompiledShape<S> existing : scope.shapes) {
            if (existing.fingerprint() == fp) {
                return true;
            }
        }
        return false;
    }

    /**
     * Lock-free Tier-4 execution hot path (monomorphic permission scope -> preferred zero-stringify
     * shape -> sorted CoW multi-shape scan with 2-strike promotion hysteresis).
     */
    @SuppressWarnings("unchecked")
    protected boolean executeFusedHotPath(
            S source,
            Object permKey,
            Object[] rawMacroArgs,
            Object execState,
            Object level,
            Object executor,
            double x, double y, double z,
            float yaw, float pitch,
            int ctxFlags
    ) {
        Object cacheKey = cacheKeyOf(permKey);

        C scope = this.fastScope;
        if (scope == null || scope.evicted || (scope.cacheKey != cacheKey && !scope.cacheKey.equals(cacheKey))) {
            scope = scopes.get(cacheKey);
            if (scope == null || scope.evicted) {
                return false;
            }
            synchronized (writeLock) {
                if (!scope.evicted && scopes.get(cacheKey) == scope) {
                    this.fastScope = scope;
                }
            }
        }

        // Cool-down fast exit when a scope repeatedly misses all compiled shapes.
        if (scope.missSkipRemaining > 0) {
            scope.missSkipRemaining--;
            return false;
        }

        // 1. Preferred zero-full-line shape first (monomorphic 1-check fast path)
        CompiledShape<S> pref = scope.preferred;
        if (pref != null && pref.zeroStringify()) {
            IncrementalParseState<CommandTrackedInput<S>> guardState = pref.needsGuardState()
                    ? (IncrementalParseState<CommandTrackedInput<S>>) THREAD_GUARD_STATE.get()
                    : null;
            boolean prefHit;
            try {
                prefHit = pref.invoker().tryExecute(
                        source, permKey, rawMacroArgs, guardState,
                        execState, level, executor, x, y, z, yaw, pitch, ctxFlags);
            } finally {
                if (guardState != null) {
                    guardState.detach();
                }
            }
            if (prefHit) {
                if (scope.lastFallbackHit != null) {
                    scope.lastFallbackHit = null;
                }
                if (scope.consecutiveTotalMisses != 0) {
                    scope.consecutiveTotalMisses = 0;
                }
                tier4Hits.increment();
                return true;
            }
            tier4Deopts.increment();
            if (scope.shapes.length <= 1) {
                recordTotalMiss(scope);
                return false;
            }
        }

        if (tryExecuteFusedMultiShape(
                scope, pref, source, permKey, rawMacroArgs,
                execState, level, executor, x, y, z, yaw, pitch, ctxFlags)) {
            if (scope.consecutiveTotalMisses != 0) {
                scope.consecutiveTotalMisses = 0;
            }
            return true;
        }
        recordTotalMiss(scope);
        return false;
    }

    private void recordTotalMiss(C scope) {
        int misses = ++scope.consecutiveTotalMisses;
        if (misses >= 64 && !scope.needsDiscovery(engine.config().maxShapesPerLine())) {
            scope.missSkipRemaining = Math.min(256, misses);
        }
    }

    @SuppressWarnings("unchecked")
    private boolean tryExecuteFusedMultiShape(
            C scope,
            CompiledShape<S> pref,
            S source,
            Object permKey,
            Object[] rawMacroArgs,
            Object execState,
            Object level,
            Object executor,
            double x, double y, double z,
            float yaw, float pitch,
            int ctxFlags
    ) {
        CompiledShape<S>[] list = scope.shapes;
        int n = list.length;
        if (n == 0) {
            return false;
        }
        IncrementalParseState<CommandTrackedInput<S>> guardState = null;
        try {
            // 2. Remaining zero-full-line shapes (kept at the front of the sorted CoW array)
            int i = 0;
            for (; i < n; i++) {
                CompiledShape<S> cand = list[i];
                if (!cand.zeroStringify()) {
                    break;
                }
                if (cand == pref) {
                    continue;
                }
                if (cand.needsGuardState() && guardState == null) {
                    guardState = (IncrementalParseState<CommandTrackedInput<S>>) THREAD_GUARD_STATE.get();
                }
                if (cand.invoker().tryExecute(
                        source, permKey, rawMacroArgs, cand.needsGuardState() ? guardState : null,
                        execState, level, executor, x, y, z, yaw, pitch, ctxFlags)) {
                    promotePreferredWithHysteresis(scope, pref, cand);
                    tier4Hits.increment();
                    return true;
                }
                tier4Deopts.increment();
            }

            // 3. Preferred full-line shape, then any remaining full-line shapes
            if (pref != null && !pref.zeroStringify()) {
                if (pref.needsGuardState() && guardState == null) {
                    guardState = (IncrementalParseState<CommandTrackedInput<S>>) THREAD_GUARD_STATE.get();
                }
                if (pref.invoker().tryExecute(
                        source, permKey, rawMacroArgs, pref.needsGuardState() ? guardState : null,
                        execState, level, executor, x, y, z, yaw, pitch, ctxFlags)) {
                    if (scope.lastFallbackHit != null) {
                        scope.lastFallbackHit = null;
                    }
                    tier4Hits.increment();
                    return true;
                }
                tier4Deopts.increment();
            }

            for (; i < n; i++) {
                CompiledShape<S> cand = list[i];
                if (cand == pref) {
                    continue;
                }
                if (cand.needsGuardState() && guardState == null) {
                    guardState = (IncrementalParseState<CommandTrackedInput<S>>) THREAD_GUARD_STATE.get();
                }
                if (cand.invoker().tryExecute(
                        source, permKey, rawMacroArgs, cand.needsGuardState() ? guardState : null,
                        execState, level, executor, x, y, z, yaw, pitch, ctxFlags)) {
                    promotePreferredWithHysteresis(scope, pref, cand);
                    tier4Hits.increment();
                    return true;
                }
                tier4Deopts.increment();
            }
            return false;
        } finally {
            if (guardState != null) {
                guardState.detach();
            }
        }
    }

    /** 2-strike hysteresis preventing preferred-shape ping-pong on interleaved polymorphic calls. */
    private static <S> void promotePreferredWithHysteresis(
            BaseScopeState<S> scope, CompiledShape<S> pref, CompiledShape<S> cand
    ) {
        if (pref == null || scope.lastFallbackHit == cand) {
            scope.preferred = cand;
            scope.lastFallbackHit = null;
        } else {
            scope.lastFallbackHit = cand;
        }
    }

    protected C getOrCreateScopeLocked(Object cacheKey) {
        C scope = lruOrder.get(cacheKey);
        if (scope != null) {
            return scope;
        }
        PackratEngineConfig cfg = engine.config();
        int initialBudget = Math.max(32, cfg.maxShapesPerLine() * (cfg.promotionThreshold() + 2));
        scope = createScope(cacheKey, initialBudget);
        lruOrder.put(cacheKey, scope);
        scopes.put(cacheKey, scope);
        if (lruOrder.size() > cfg.maxScopesPerLine()) {
            Object eldestKey = lruOrder.keySet().iterator().next();
            C evictedScope = lruOrder.remove(eldestKey);
            scopes.remove(eldestKey);
            if (evictedScope != null) {
                evictedScope.evicted = true;
                int released = evictedScope.shapes.length;
                for (int i = 0; i < released; i++) {
                    engine.releaseGlobalCompiledSpineSlot();
                }
            }
            C curFast = this.fastScope;
            if (curFast != null && curFast.cacheKey.equals(eldestKey)) {
                this.fastScope = null;
            }
        }
        return scope;
    }

    protected boolean publishCompiledShapeLocked(C scope, CompiledShape<S> compiled) {
        if (scope.evicted || scopes.get(scope.cacheKey) != scope) {
            return false;
        }
        CompiledShape<S>[] prev = scope.shapes;
        for (CompiledShape<S> existing : prev) {
            if (existing.fingerprint() == compiled.fingerprint()) {
                return false;
            }
        }
        // Publish into sorted CoW array (zero-full-line shapes first, full-line shapes after)
        CompiledShape<S>[] next = Arrays.copyOf(prev, prev.length + 1);
        if (compiled.zeroStringify()) {
            int insertAt = prev.length;
            for (int i = 0; i < prev.length; i++) {
                if (!prev[i].zeroStringify()) {
                    insertAt = i;
                    break;
                }
            }
            System.arraycopy(prev, insertAt, next, insertAt + 1, prev.length - insertAt);
            next[insertAt] = compiled;
        } else {
            next[prev.length] = compiled;
        }
        scope.shapes = next;
        scope.preferred = compiled;
        scope.consecutiveTotalMisses = 0;
        scope.missSkipRemaining = 0;
        this.fastScope = scope;
        return true;
    }

    protected void clearScopesAndStats() {
        synchronized (writeLock) {
            for (C s : scopes.values()) {
                s.evicted = true;
                int released = s.shapes.length;
                for (int i = 0; i < released; i++) {
                    engine.releaseGlobalCompiledSpineSlot();
                }
            }
            scopes.clear();
            lruOrder.clear();
            fastScope = null;
        }
        tier4Hits.reset();
        tier4Deopts.reset();
    }

    public int pendingAsyncCompiles() {
        return pendingAsyncCompiles.get();
    }

    /** Records a direct {@link java.lang.invoke.MutableCallSite}-dispatched Tier-4 hit. */
    public void recordDirectHit() {
        tier4Hits.increment();
    }

    /** Removes the per-thread reusable guard parse state on server shutdown. */
    public static void clearThreadLocals() {
        THREAD_GUARD_STATE.remove();
    }
}
