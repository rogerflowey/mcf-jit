package com.mcfjit.jit.macro;

import com.mcfjit.frontend.McArgUnpacker;
import com.mcfjit.frontend.packrat.fusion.*;
import com.mcfjit.frontend.lift.BrigadierToIrLifter;
import com.mcfjit.frontend.packrat.BrigadierIncrementalMacroEngine;
import com.mcfjit.frontend.packrat.PackratEngineConfig;
import com.mcfjit.frontend.packrat.brigadier.CommandTrackedInput;
import com.mcfjit.frontend.packrat.brigadier.ParsedChainResult;
import com.mcfjit.frontend.packrat.core.DerivationNode;
import com.mcfjit.frontend.packrat.core.Grammar;
import com.mcfjit.frontend.packrat.core.IncrementalParseState;
import com.mcfjit.frontend.packrat.core.MemoTable;
import com.mcfjit.frontend.packrat.jit.SpineIr;
import com.mcfjit.frontend.packrat.jit.SpineIrBuilder;
import com.mcfjit.frontend.packrat.macro.ExecutionTier;
import com.mcfjit.frontend.packrat.macro.TemplateEditBuilder;
import com.mcfjit.frontend.template.StringTemplateParser;
import com.mcfjit.ir.model.ResourceId;
import com.mojang.brigadier.context.ContextChain;

import java.util.AbstractMap;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.BooleanSupplier;

/**
 * Wave R4 Whole-Function Atomic Tier-4 Macro Function controller.
 * <p>
 * Preserves **100% Vanilla all-or-nothing atomic macro semantics** across mixed static + dynamic
 * {@code .mcfunction}s while unlocking cross-line IR optimizations ({@code Mem2Reg}, {@code DSE},
 * {@code CSE}, {@code LICM}) AND Wave R3 single-class unboxed Parse+IR fusion:
 * <ul>
 *   <li><b>Lock-Free Whole-Function Hot Path ({@link #tryExecuteFused})</b>: monomorphic permission
 *       fast path + copy-on-write sorted {@code CompiledShape[]} + shared {@code ThreadLocal} parse
 *       state invoking ONE single-class HiddenClass whose Phase-1 prologue validates ALL dynamic
 *       lines' guards BEFORE executing a single instruction of line 1!</li>
 *   <li><b>Single-Parse Atomic Warmup ({@link #instantiateAndLearnFallback})</b>: validates ALL
 *       dynamic lines incrementally via per-line Packrat before returning any executable chains,
 *       forwarding derivation traces directly into whole-function promotion with zero duplicate
 *       warmup parse.</li>
 *   <li><b>Megamorphic Line Isolation</b>: tracks distinct shape cardinality per dynamic line; if
 *       any line exceeds {@link PackratEngineConfig#maxShapesPerLine()} (e.g. {@code $$(cmd)}),
 *       cleanly retires whole-function discovery so combinatorial shape explosion never occurs.</li>
 * </ul>
 *
 * @param <S> Brigadier command source type
 */
public final class Tier4FusedMacroFunction<S> {

    private static final AtomicLong SYNTHETIC_FN_SEQ = new AtomicLong(1);
    private static final Object NULL_SCOPE_SENTINEL = new Object();
    private static final long FNV_OFFSET_BASIS = 0xcbf29ce484222325L;
    private static final long FNV_PRIME = 0x100000001b3L;

    @SuppressWarnings("rawtypes")
    private static final ThreadLocal<IncrementalParseState> THREAD_GUARD_STATE =
            ThreadLocal.withInitial(IncrementalParseState::createReusable);

    @SuppressWarnings("rawtypes")
    private static final CompiledShape[] EMPTY_SHAPES = new CompiledShape[0];

    /** Ordered entry of a mixed static + dynamic macro function. */
    public sealed interface FunctionLine<S> permits FunctionLine.PlainLine, FunctionLine.DynamicLine {
        int sourceLine();

        record PlainLine<S>(
                ContextChain<S> chain,
                Object originalUnboundAction,
                String rawCommand,
                int sourceLine
        ) implements FunctionLine<S> {
            public PlainLine {
                Objects.requireNonNull(chain, "chain");
                Objects.requireNonNull(rawCommand, "rawCommand");
            }
        }

        record DynamicLine<S>(
                StringTemplateParser.ParsedTemplate template,
                String rawTemplate,
                int sourceLine
        ) implements FunctionLine<S> {
            public DynamicLine {
                Objects.requireNonNull(template, "template");
                Objects.requireNonNull(rawTemplate, "rawTemplate");
            }
        }
    }

    /** Atomic fallback parse result: either ALL lines succeeded or ZERO lines should execute. */
    public record AtomicEvalResult<S>(
            boolean succeeded,
            List<ContextChain<S>> chains,
            int failedLineIndex
    ) {
        public static <S> AtomicEvalResult<S> failed(int failedLineIndex) {
            return new AtomicEvalResult<>(false, List.of(), failedLineIndex);
        }
    }

    /** Execution and specialization telemetry for this whole macro function. */
    public record Tier4FunctionStats(
            long tier4Hits,
            long tier4Deopts,
            int compiledShapes,
            int compiledZeroStringifyShapes,
            int activeScopes,
            boolean hasMegamorphicLine
    ) {
    }

    private static final class DynamicLineSlot<S> {
        final int functionLineIndex;
        final FunctionLine.DynamicLine<S> line;
        final BrigadierIncrementalMacroEngine.CompiledMacroLine<S> packratLine;
        final int[] varToCallerSlot;

        DynamicLineSlot(
                int functionLineIndex,
                FunctionLine.DynamicLine<S> line,
                BrigadierIncrementalMacroEngine.CompiledMacroLine<S> packratLine,
                int[] varToCallerSlot
        ) {
            this.functionLineIndex = functionLineIndex;
            this.line = line;
            this.packratLine = packratLine;
            this.varToCallerSlot = varToCallerSlot;
        }
    }

    private record TracedLineSnapshot<S>(
            TemplateEditBuilder.ExpansionResult exp,
            SpineIr.SpinePlan spinePlan,
            long lineFp
    ) {
    }

    private record CompiledShape<S>(
            long fingerprint,
            FusedMacroInvoker<S> invoker,
            boolean zeroStringify,
            boolean fullyNative,
            boolean needsGuardState
    ) {
    }

    private static final class ScopeState<S> {
        final Object cacheKey;
        @SuppressWarnings("unchecked")
        volatile CompiledShape<S>[] shapes = EMPTY_SHAPES;
        volatile CompiledShape<S> preferred;
        CompiledShape<S> lastFallbackHit;
        volatile boolean megamorphic;
        volatile boolean fallbackReleased;
        volatile boolean evicted;

        // Cold learning state guarded strictly by writeLock
        final Map<Long, Integer> fnShapeObservations = new LinkedHashMap<>();
        final Map<Long, Boolean> declinedFnShapes = new LinkedHashMap<>();
        final Set<Long> pendingFnShapes = new HashSet<>();
        final Set<Long>[] distinctLineFps;
        final long[] lastObservedLineFp;
        final boolean[] hasLastObservedLineFp;
        final String[] lastObservedExpanded;
        int discoveryBudget;
        int declinedAttempts;

        @SuppressWarnings("unchecked")
        ScopeState(Object cacheKey, int dynamicLineCount, int initialBudget) {
            this.cacheKey = cacheKey;
            this.discoveryBudget = initialBudget;
            this.distinctLineFps = new Set[dynamicLineCount];
            for (int i = 0; i < dynamicLineCount; i++) {
                this.distinctLineFps[i] = new HashSet<>();
            }
            this.lastObservedLineFp = new long[dynamicLineCount];
            this.hasLastObservedLineFp = new boolean[dynamicLineCount];
            this.lastObservedExpanded = new String[dynamicLineCount];
        }

        boolean needsDiscovery(int maxShapes) {
            return !megamorphic && shapes.length < maxShapes && discoveryBudget > 0;
        }
    }

    private final ResourceId functionId;
    private final BrigadierIncrementalMacroEngine<S> engine;
    private final List<FunctionLine<S>> lines;
    private final List<DynamicLineSlot<S>> dynamicSlots;
    private final List<String> callerParamNames;
    private final Map<String, Integer> callerParamIndex;
    private final BrigadierToIrLifter.LiftOptions liftOptions;
    private final IrPhase2Compiler phase2Compiler;
    private final Executor asyncCompileExecutor;
    private final BooleanSupplier generationValid;
    private final boolean canFuse;

    private volatile ScopeState<S> fastScope;
    private final ConcurrentHashMap<Object, ScopeState<S>> scopes = new ConcurrentHashMap<>();
    private final Object writeLock = new Object();
    private final LinkedHashMap<Object, ScopeState<S>> lruOrder;

    private final LongAdder tier4Hits = new LongAdder();
    private final LongAdder tier4Deopts = new LongAdder();
    private final AtomicInteger pendingAsyncCompiles = new AtomicInteger(0);

    public Tier4FusedMacroFunction(
            ResourceId functionId,
            BrigadierIncrementalMacroEngine<S> engine,
            List<FunctionLine<S>> lines,
            List<String> callerParamNames,
            BrigadierToIrLifter.LiftOptions liftOptions,
            IrPhase2Compiler phase2Compiler
    ) {
        this(functionId, engine, lines, callerParamNames, liftOptions, phase2Compiler, null, null);
    }

    public Tier4FusedMacroFunction(
            ResourceId functionId,
            BrigadierIncrementalMacroEngine<S> engine,
            List<FunctionLine<S>> lines,
            List<String> callerParamNames,
            BrigadierToIrLifter.LiftOptions liftOptions,
            IrPhase2Compiler phase2Compiler,
            Executor asyncCompileExecutor,
            BooleanSupplier generationValid
    ) {
        this.functionId = Objects.requireNonNull(functionId, "functionId");
        this.engine = Objects.requireNonNull(engine, "engine");
        this.lines = List.copyOf(Objects.requireNonNull(lines, "lines"));
        this.callerParamNames = List.copyOf(Objects.requireNonNull(callerParamNames, "callerParamNames"));
        if (this.callerParamNames.size() > 4) {
            Map<String, Integer> idxMap = new HashMap<>(this.callerParamNames.size() * 2);
            for (int i = 0; i < this.callerParamNames.size(); i++) {
                idxMap.putIfAbsent(this.callerParamNames.get(i), i);
            }
            this.callerParamIndex = Map.copyOf(idxMap);
        } else {
            this.callerParamIndex = null;
        }
        this.liftOptions = liftOptions != null ? liftOptions : BrigadierToIrLifter.LiftOptions.DEFAULT;
        this.phase2Compiler = phase2Compiler;
        this.asyncCompileExecutor = asyncCompileExecutor;
        this.generationValid = generationValid;

        List<DynamicLineSlot<S>> dyn = new ArrayList<>();
        boolean allMapped = true;
        for (int i = 0; i < this.lines.size(); i++) {
            if (this.lines.get(i) instanceof FunctionLine.DynamicLine<S> dl) {
                BrigadierIncrementalMacroEngine.CompiledMacroLine<S> compiledLine =
                        engine.compileLine(dl.rawTemplate());
                int[] mapping = buildVarToCallerSlot(dl.template().variables(), this.callerParamNames);
                if (mapping == null) {
                    allMapped = false;
                }
                dyn.add(new DynamicLineSlot<>(i, dl, compiledLine, mapping));
            }
        }
        this.dynamicSlots = List.copyOf(dyn);
        this.canFuse = allMapped && !dyn.isEmpty() && phase2Compiler != null && engine.unpacker() != null;
        int maxScopes = engine.config().maxScopesPerLine();
        this.lruOrder = new LinkedHashMap<>(Math.max(4, maxScopes + 1), 0.75f, true);
    }

    private static int[] buildVarToCallerSlot(List<String> templateVars, List<String> callerParams) {
        int[] map = new int[templateVars.size()];
        for (int i = 0; i < templateVars.size(); i++) {
            int idx = callerParams.indexOf(templateVars.get(i));
            if (idx < 0) {
                return null;
            }
            map[i] = idx;
        }
        return map;
    }

    /**
     * Lock-free whole-function atomic Tier-4 fast path: validates ALL dynamic lines' Phase-1 guards
     * before executing line 1 and executes the entire function in ONE single-class HiddenClass!
     *
     * @return {@code true} iff ALL lines passed Phase 1 and the whole function executed natively;
     *         {@code false} on clean zero-side-effect deopt
     */
    @SuppressWarnings("unchecked")
    public boolean tryExecuteFused(
            S source,
            Object[] rawMacroArgs,
            Object execState,
            Object level,
            Object executor,
            double x, double y, double z,
            float yaw, float pitch,
            int ctxFlags
    ) {
        if (!canFuse || rawMacroArgs == null) {
            return false;
        }
        return tryExecuteFusedWithPermKey(
                source, permissionKeyOf(source), rawMacroArgs,
                execState, level, executor, x, y, z, yaw, pitch, ctxFlags);
    }

    /**
     * Same as {@link #tryExecuteFused}, accepting an already-computed permission cache key
     * (eliminating per-call {@code permissionCacheKey(source)} normalization on hot callers).
     */
    @SuppressWarnings("unchecked")
    public boolean tryExecuteFusedWithPermKey(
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
        if (!canFuse || rawMacroArgs == null) {
            return false;
        }
        Object cacheKey = permKey != null ? permKey : NULL_SCOPE_SENTINEL;

        ScopeState<S> scope = this.fastScope;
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

        CompiledShape<S> pref = scope.preferred;
        if (pref != null && pref.zeroStringify()) {
            IncrementalParseState<CommandTrackedInput<S>> guardState = pref.needsGuardState()
                    ? (IncrementalParseState<CommandTrackedInput<S>>) THREAD_GUARD_STATE.get()
                    : null;
            if (pref.invoker().tryExecute(
                    source, permKey, rawMacroArgs, guardState,
                    execState, level, executor, x, y, z, yaw, pitch, ctxFlags)) {
                if (scope.lastFallbackHit != null) {
                    scope.lastFallbackHit = null;
                }
                tier4Hits.increment();
                return true;
            }
            tier4Deopts.increment();
        }
        return tryExecuteFusedMultiShape(
                scope, pref, source, permKey, rawMacroArgs,
                execState, level, executor, x, y, z, yaw, pitch, ctxFlags);
    }

    @SuppressWarnings("unchecked")
    private boolean tryExecuteFusedMultiShape(
            ScopeState<S> scope,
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

        // 2. Remaining zero-stringify shapes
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
    }

    /** 2-strike hysteresis preventing preferred-shape ping-pong on interleaved polymorphic calls. */
    private static <S> void promotePreferredWithHysteresis(
            ScopeState<S> scope, CompiledShape<S> pref, CompiledShape<S> cand
    ) {
        if (pref == null || scope.lastFallbackHit == cand) {
            scope.preferred = cand;
            scope.lastFallbackHit = null;
        } else {
            scope.lastFallbackHit = cand;
        }
    }

    /** Fast lock-free check whether {@code source}'s permission scope is still learning shapes. */
    public boolean needsDiscovery(S source) {
        if (!canFuse) {
            return false;
        }
        Object permKey = permissionKeyOf(source);
        Object cacheKey = permKey != null ? permKey : NULL_SCOPE_SENTINEL;
        ScopeState<S> s = scopes.get(cacheKey);
        return s == null || s.needsDiscovery(engine.config().maxShapesPerLine());
    }

    /** Releases retained per-line Packrat {@code MemoTable} state for {@code source}'s scope (idempotent). */
    public void releaseFallbackState(S source) {
        Object permKey = permissionKeyOf(source);
        Object cacheKey = permKey != null ? permKey : NULL_SCOPE_SENTINEL;
        boolean shouldRelease = false;
        ScopeState<S> s = scopes.get(cacheKey);
        if (s != null) {
            synchronized (writeLock) {
                if (!s.fallbackReleased) {
                    s.fallbackReleased = true;
                    shouldRelease = true;
                }
            }
        }
        if (shouldRelease) {
            releaseScopeLinesUnlocked(source);
        }
    }

    /**
     * Single-parse atomic warmup &amp; learning from raw positional macro arguments: validates ALL
     * lines once via Packrat, forwards derivation traces into whole-function promotion, and returns
     * the already-parsed {@code ContextChain}s for immediate execution (ZERO duplicate parse and
     * ZERO throwaway per-line Tier-4 compilation during warmup!).
     */
    public AtomicEvalResult<S> instantiateAndLearnFromRawArgs(S source, Object[] rawMacroArgs) {
        if (rawMacroArgs == null) {
            return AtomicEvalResult.failed(0);
        }
        Map<String, Object> view = new RawArgsMapView(callerParamNames, callerParamIndex, rawMacroArgs);
        return instantiateAndLearnFallback(source, rawMacroArgs, view);
    }

    /**
     * Convenience warmup observer for callers that delegate fallback execution while feeding raw
     * arguments into whole-function learning.
     */
    public boolean observeAndLearnFromRawArgs(S source, Object[] rawMacroArgs) {
        if (!canFuse || rawMacroArgs == null || !needsDiscovery(source)) {
            return false;
        }
        return instantiateAndLearnFromRawArgs(source, rawMacroArgs).succeeded();
    }

    /**
     * Single-parse atomic Packrat fallback validating ALL dynamic lines before returning executable
     * chains (100% Vanilla all-or-nothing semantics) AND forwarding traces into whole-function
     * Tier-4 specialization!
     */
    public AtomicEvalResult<S> instantiateAndLearnFallback(
            S source,
            Object[] rawMacroArgs,
            Map<String, Object> macroArgMap
    ) {
        Object permKey = permissionKeyOf(source);
        Object cacheKey = permKey != null ? permKey : NULL_SCOPE_SENTINEL;
        boolean discover = canFuse && rawMacroArgs != null && checkNeedsDiscovery(cacheKey);

        int dynCount = dynamicSlots.size();
        @SuppressWarnings("unchecked")
        TracedLineSnapshot<S>[] snapshots = discover ? new TracedLineSnapshot[dynCount] : null;
        String[] expandedTexts = discover ? new String[dynCount] : null;
        boolean[] wasExactCacheHit = discover ? new boolean[dynCount] : null;

        List<ContextChain<S>> resolvedChains = new ArrayList<>(lines.size());
        int dynIdx = 0;

        for (int lineIdx = 0; lineIdx < lines.size(); lineIdx++) {
            FunctionLine<S> fl = lines.get(lineIdx);
            if (fl instanceof FunctionLine.PlainLine<S> pl) {
                resolvedChains.add(pl.chain());
                continue;
            }
            DynamicLineSlot<S> dSlot = dynamicSlots.get(dynIdx);
            final int curDynIdx = dynIdx;
            BrigadierIncrementalMacroEngine.LineEvalResult<S> res;
            if (discover) {
                res = dSlot.packratLine.instantiateWithOptionalTrace(
                        source,
                        macroArgMap,
                        true,
                        (trace, memo, exp, parsed) -> {
                            long fp = Tier4FusedMacroLine.computeTier4ShapeFingerprint(
                                    trace, memo, exp, parsed, engine.unpacker());
                            SpineIr.SpinePlan plan = SpineIrBuilder.build(
                                    engine.projectedGrammar().grammar(), trace, memo, exp, engine.config().maxSpineNodes());
                            snapshots[curDynIdx] = new TracedLineSnapshot<>(exp, plan, fp);
                        }
                );
            } else {
                res = dSlot.packratLine.instantiate(source, macroArgMap);
            }
            if (!res.succeeded() || res.chain() == null) {
                if (discover) {
                    observeDiscoveryFailure(source, cacheKey);
                }
                return AtomicEvalResult.failed(lineIdx);
            }
            if (discover) {
                expandedTexts[curDynIdx] = res.expandedText();
                wasExactCacheHit[curDynIdx] = (snapshots[curDynIdx] == null && res.tier() == ExecutionTier.EXACT_CACHE_HIT);
            }
            resolvedChains.add(res.chain());
            dynIdx++;
        }

        if (discover) {
            observeWholeFunctionPass(source, permKey, cacheKey, rawMacroArgs, snapshots, expandedTexts, wasExactCacheHit);
        }
        return new AtomicEvalResult<>(true, resolvedChains, -1);
    }

    private void observeDiscoveryFailure(S source, Object cacheKey) {
        boolean shouldReleaseFallback = false;
        synchronized (writeLock) {
            PackratEngineConfig cfg = engine.config();
            ScopeState<S> scope = getOrCreateScopeLocked(cacheKey);
            if (scope.discoveryBudget > 0) {
                scope.discoveryBudget--;
            }
            if (!scope.needsDiscovery(cfg.maxShapesPerLine())
                    && scope.pendingFnShapes.isEmpty()
                    && !scope.fallbackReleased) {
                scope.fallbackReleased = true;
                shouldReleaseFallback = true;
            }
        }
        if (shouldReleaseFallback) {
            releaseScopeLinesUnlocked(source);
        }
    }

    private boolean checkNeedsDiscovery(Object cacheKey) {
        ScopeState<S> s = scopes.get(cacheKey);
        return s == null || s.needsDiscovery(engine.config().maxShapesPerLine());
    }

    private ScopeState<S> getOrCreateScopeLocked(Object cacheKey) {
        ScopeState<S> scope = lruOrder.get(cacheKey);
        if (scope != null) {
            return scope;
        }
        PackratEngineConfig cfg = engine.config();
        int initialBudget = Math.max(32, cfg.maxShapesPerLine() * (cfg.promotionThreshold() + 2));
        scope = new ScopeState<>(cacheKey, dynamicSlots.size(), initialBudget);
        lruOrder.put(cacheKey, scope);
        scopes.put(cacheKey, scope);
        if (lruOrder.size() > cfg.maxScopesPerLine()) {
            Object eldestKey = lruOrder.keySet().iterator().next();
            ScopeState<S> evictedScope = lruOrder.remove(eldestKey);
            scopes.remove(eldestKey);
            if (evictedScope != null) {
                evictedScope.evicted = true;
                int released = evictedScope.shapes.length;
                for (int i = 0; i < released; i++) {
                    engine.releaseGlobalCompiledSpineSlot();
                }
            }
            ScopeState<S> curFast = this.fastScope;
            if (curFast != null && curFast.cacheKey.equals(eldestKey)) {
                this.fastScope = null;
            }
        }
        return scope;
    }

    private void observeWholeFunctionPass(
            S source,
            Object permKey,
            Object cacheKey,
            Object[] rawMacroArgs,
            TracedLineSnapshot<S>[] snapshots,
            String[] expandedTexts,
            boolean[] wasExactCacheHit
    ) {
        boolean shouldReleaseFallback = false;
        synchronized (writeLock) {
            PackratEngineConfig cfg = engine.config();
            ScopeState<S> scope = getOrCreateScopeLocked(cacheKey);
            if (!scope.needsDiscovery(cfg.maxShapesPerLine())) {
                return;
            }
            if (scope.shapes.length == 0
                    && !scope.declinedFnShapes.isEmpty()
                    && scope.declinedAttempts >= cfg.maxShapesPerLine()) {
                scope.discoveryBudget = 0;
                if (!scope.fallbackReleased) {
                    scope.fallbackReleased = true;
                    shouldReleaseFallback = true;
                }
            } else {
                int dynCount = dynamicSlots.size();
                long fnFp = FNV_OFFSET_BASIS;
                boolean abortPass = false;
                for (int d = 0; d < dynCount; d++) {
                    long lineFp;
                    if (snapshots[d] != null) {
                        lineFp = snapshots[d].lineFp();
                        scope.lastObservedLineFp[d] = lineFp;
                        scope.hasLastObservedLineFp[d] = true;
                        scope.lastObservedExpanded[d] = expandedTexts[d];
                    } else if (wasExactCacheHit[d]
                            && scope.hasLastObservedLineFp[d]
                            && Objects.equals(expandedTexts[d], scope.lastObservedExpanded[d])) {
                        lineFp = scope.lastObservedLineFp[d];
                    } else {
                        abortPass = true;
                        break;
                    }
                    // Megamorphic line isolation: if any single line exceeds maxShapesPerLine, stop whole-fn discovery!
                    scope.distinctLineFps[d].add(lineFp);
                    if (scope.distinctLineFps[d].size() > cfg.maxShapesPerLine()) {
                        scope.megamorphic = true;
                        scope.discoveryBudget = 0;
                        if (!scope.fallbackReleased) {
                            scope.fallbackReleased = true;
                            shouldReleaseFallback = true;
                        }
                        abortPass = true;
                        break;
                    }
                    fnFp ^= lineFp;
                    fnFp *= FNV_PRIME;
                }

                if (!abortPass && !scope.pendingFnShapes.contains(fnFp)) {
                    boolean alreadyCompiled = false;
                    for (CompiledShape<S> existing : scope.shapes) {
                        if (existing.fingerprint() == fnFp) {
                            alreadyCompiled = true;
                            break;
                        }
                    }
                    if (!alreadyCompiled) {
                        scope.discoveryBudget--;
                        if (scope.declinedFnShapes.containsKey(fnFp)) {
                            scope.declinedAttempts++;
                        } else {
                            int count = scope.fnShapeObservations.getOrDefault(fnFp, 0) + 1;
                            if (count < cfg.promotionThreshold()) {
                                if (scope.fnShapeObservations.size() < cfg.maxShapesPerLine() * 4) {
                                    scope.fnShapeObservations.put(fnFp, count);
                                }
                            } else {
                                scope.fnShapeObservations.remove(fnFp);
                                compileAndPublishWholeFunctionLocked(
                                        source, permKey, scope, fnFp, rawMacroArgs, snapshots, expandedTexts);
                            }
                        }
                        if (!scope.needsDiscovery(cfg.maxShapesPerLine())
                                && scope.pendingFnShapes.isEmpty()
                                && !scope.fallbackReleased) {
                            scope.fallbackReleased = true;
                            shouldReleaseFallback = true;
                        }
                    }
                }
            }
        }
        if (shouldReleaseFallback) {
            releaseScopeLinesUnlocked(source);
        }
    }

    private void releaseScopeLinesUnlocked(S source) {
        for (DynamicLineSlot<S> slot : dynamicSlots) {
            slot.packratLine.releaseScope(source);
        }
    }

    private void compileAndPublishWholeFunctionLocked(
            S source,
            Object permKey,
            ScopeState<S> scope,
            long fnFp,
            Object[] rawMacroArgs,
            TracedLineSnapshot<S>[] snapshots,
            String[] expandedTexts
    ) {
        PackratEngineConfig cfg = engine.config();
        McArgUnpacker unpacker = engine.unpacker();
        Grammar<CommandTrackedInput<S>, ParsedChainResult<S>> grammar = engine.projectedGrammar().grammar();

        // Phase A (calling thread under writeLock): extract immutable SpineIr + ExtractedSpine snapshots
        // BEFORE offloading heavy IR lifting, pass pipeline, ASM codegen & HiddenClass define so
        // mutable MemoTable / source state is NEVER accessed concurrently from a background thread!
        int dynCount = dynamicSlots.size();
        List<SpineStageExtractor.ExtractedSpine<S>> extractedLines = new ArrayList<>(dynCount);
        List<SpineHoleSpec> globalHoles = new ArrayList<>();
        int holeOffset = 0;

        for (int d = 0; d < dynCount; d++) {
            DynamicLineSlot<S> dSlot = dynamicSlots.get(d);
            TracedLineSnapshot<S> snap = snapshots[d];
            if (snap == null) {
                // Only on promotion if this line hit EXACT_CACHE_HIT on the promoting call: perform 1 trace parse
                TemplateEditBuilder eb = new TemplateEditBuilder(dSlot.line.template());
                TemplateEditBuilder.ExpansionResult exp = FusedMacroRuntimeHelper.expandTemplate(
                        eb, rawMacroArgs, dSlot.varToCallerSlot, unpacker);
                if (exp == null || !exp.expandedText().equals(expandedTexts[d])) {
                    declineFnShape(scope, fnFp);
                    return;
                }
                CommandTrackedInput<S> input = new CommandTrackedInput<>(
                        exp.expandedText(), source, permKey, engine.maxRedirectDepth());
                MemoTable memo = new MemoTable(input.rawLength(), 0, 128);
                IncrementalParseState<CommandTrackedInput<S>> ts =
                        new IncrementalParseState<>(input, memo, 0, 0, true);
                ParsedChainResult<S> parsed = grammar.parse(ts);
                DerivationNode trace = ts.trace();
                if (parsed == null || trace == null) {
                    declineFnShape(scope, fnFp);
                    return;
                }
                SpineIr.SpinePlan plan = SpineIrBuilder.build(grammar, trace, memo, exp, cfg.maxSpineNodes());
                snap = new TracedLineSnapshot<>(exp, plan, 0L);
            }

            SpineIr.SpinePlan spinePlan = snap.spinePlan();
            if (spinePlan == null) {
                declineFnShape(scope, fnFp);
                return;
            }
            SpineStageExtractor.ExtractedSpine<S> extracted = SpineStageExtractor.extract(
                    spinePlan, dSlot.line.template(), snap.exp(), unpacker, source, holeOffset);
            if (extracted == null) {
                declineFnShape(scope, fnFp);
                return;
            }
            extractedLines.add(extracted);
            globalHoles.addAll(extracted.guardPlan().holes());
            holeOffset += extracted.guardPlan().holes().size();
        }

        // Assemble immutable mixed static + dynamic entries in exact source order
        List<BrigadierToIrLifter.MixedFunctionEntry<S>> mixedEntries = new ArrayList<>(lines.size());
        int dynCursor = 0;
        for (FunctionLine<S> fl : lines) {
            if (fl instanceof FunctionLine.PlainLine<S> pl) {
                mixedEntries.add(new BrigadierToIrLifter.MixedFunctionEntry.Plain<>(
                        pl.chain(), pl.originalUnboundAction(), pl.rawCommand(), pl.sourceLine()));
            } else {
                mixedEntries.add(new BrigadierToIrLifter.MixedFunctionEntry.DynamicSpine<>(
                        extractedLines.get(dynCursor++), fl.sourceLine()));
            }
        }
        List<SpineStageExtractor.ExtractedSpine<S>> immutableExtracted = List.copyOf(extractedLines);
        List<SpineHoleSpec> immutableHoles = List.copyOf(globalHoles);
        List<BrigadierToIrLifter.MixedFunctionEntry<S>> immutableEntries = List.copyOf(mixedEntries);

        if (asyncCompileExecutor == null) {
            CompiledShape<S> compiled = compileExtractedWholeFunction(
                    fnFp, immutableExtracted, immutableHoles, immutableEntries, unpacker);
            if (compiled == null) {
                declineFnShape(scope, fnFp);
                return;
            }
            if (!publishCompiledShapeLocked(scope, compiled)) {
                engine.releaseGlobalCompiledSpineSlot();
            }
            return;
        }

        if (generationValid != null && !generationValid.getAsBoolean()) {
            return;
        }
        scope.pendingFnShapes.add(fnFp);
        pendingAsyncCompiles.incrementAndGet();
        try {
            asyncCompileExecutor.execute(() -> {
                CompiledShape<S> compiled = null;
                boolean rejectedByGen = false;
                try {
                    if (generationValid != null && !generationValid.getAsBoolean()) {
                        rejectedByGen = true;
                        return;
                    }
                    compiled = compileExtractedWholeFunction(
                            fnFp, immutableExtracted, immutableHoles, immutableEntries, unpacker);
                } catch (VirtualMachineError vme) {
                    throw vme;
                } catch (Throwable ignored) {
                    compiled = null;
                } finally {
                    boolean publishedToScope = false;
                    boolean shouldReleaseFallback = false;
                    synchronized (writeLock) {
                        scope.pendingFnShapes.remove(fnFp);
                        pendingAsyncCompiles.decrementAndGet();
                        boolean valid = !rejectedByGen
                                && !scope.evicted
                                && scopes.get(scope.cacheKey) == scope
                                && (generationValid == null || generationValid.getAsBoolean());
                        if (valid) {
                            if (compiled != null) {
                                publishedToScope = publishCompiledShapeLocked(scope, compiled);
                            } else {
                                declineFnShape(scope, fnFp);
                            }
                            if (!scope.needsDiscovery(cfg.maxShapesPerLine())
                                    && scope.pendingFnShapes.isEmpty()
                                    && !scope.fallbackReleased) {
                                scope.fallbackReleased = true;
                                shouldReleaseFallback = true;
                            }
                        }
                    }
                    if (compiled != null && !publishedToScope) {
                        engine.releaseGlobalCompiledSpineSlot();
                    }
                    if (shouldReleaseFallback) {
                        releaseScopeLinesUnlocked(source);
                    }
                }
            });
        } catch (RuntimeException submitRejected) {
            scope.pendingFnShapes.remove(fnFp);
            pendingAsyncCompiles.decrementAndGet();
        }
    }

    /**
     * Phase B (pure over immutable snapshots — safe to run off-thread): lifts mixed IR, runs
     * Phase-2 IR pipeline + ASM single-class codegen + HiddenClass definition.
     */
    private CompiledShape<S> compileExtractedWholeFunction(
            long fnFp,
            List<SpineStageExtractor.ExtractedSpine<S>> extractedLines,
            List<SpineHoleSpec> globalHoles,
            List<BrigadierToIrLifter.MixedFunctionEntry<S>> mixedEntries,
            McArgUnpacker unpacker
    ) {
        ResourceId synthId = new ResourceId(
                "mcfjit_tier4_fn",
                functionId.namespace() + "_" + functionId.path().replace('/', '_') + "_" + SYNTHETIC_FN_SEQ.getAndIncrement()
        );
        BrigadierToIrLifter.LiftedSpineIr lifted = new BrigadierToIrLifter().liftMixedSpineFunction(
                synthId, mixedEntries, globalHoles, unpacker, liftOptions);
        if (lifted == null || !lifted.hasAnyLiftedOp()) {
            return null;
        }
        if (generationValid != null && !generationValid.getAsBoolean()) {
            return null;
        }
        if (!engine.tryReserveGlobalCompiledSpineSlot()) {
            return null;
        }

        boolean slotCommitted = false;
        try {
            int dynCount = dynamicSlots.size();
            List<FusedMacroGuardCompiler.LineSpec> lineSpecs = new ArrayList<>(dynCount);
            boolean allZeroStringify = true;
            boolean needsGuardState = false;
            for (int d = 0; d < dynCount; d++) {
                DynamicLineSlot<S> dSlot = dynamicSlots.get(d);
                SpineGuardSpec.LineGuardPlan optPlan = lifted.optimizeGuardPlan(extractedLines.get(d).guardPlan());
                if (!optPlan.supportsZeroStringifyFastPath()) {
                    allZeroStringify = false;
                }
                if (optPlan.needsGuardState()) {
                    needsGuardState = true;
                }
                lineSpecs.add(new FusedMacroGuardCompiler.LineSpec(
                        dSlot.line.template(), optPlan, dSlot.varToCallerSlot));
            }

            FusedMacroInvoker<S> invoker = phase2Compiler.compileFused(
                    lineSpecs, lifted.irFunction(), unpacker, engine.maxRedirectDepth(), false);
            if (invoker == null) {
                return null;
            }
            CompiledShape<S> compiled = new CompiledShape<>(
                    fnFp, invoker, allZeroStringify, lifted.fullyNative(), needsGuardState);
            slotCommitted = true;
            return compiled;
        } finally {
            if (!slotCommitted) {
                engine.releaseGlobalCompiledSpineSlot();
            }
        }
    }

    private boolean publishCompiledShapeLocked(ScopeState<S> scope, CompiledShape<S> compiled) {
        if (scope.evicted || scopes.get(scope.cacheKey) != scope) {
            return false;
        }
        CompiledShape<S>[] prev = scope.shapes;
        for (CompiledShape<S> existing : prev) {
            if (existing.fingerprint() == compiled.fingerprint()) {
                return false;
            }
        }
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
        this.fastScope = scope;
        return true;
    }

    private static <S> void declineFnShape(ScopeState<S> scope, long fnFp) {
        scope.declinedFnShapes.put(fnFp, Boolean.TRUE);
        scope.declinedAttempts++;
    }

    private Object permissionKeyOf(S source) {
        McArgUnpacker u = engine.unpacker();
        return (u != null && source != null) ? u.permissionCacheKey(source) : null;
    }

    public ResourceId functionId() { return functionId; }
    public boolean canFuse() { return canFuse; }
    public List<FunctionLine<S>> lines() { return lines; }
    public int pendingAsyncCompiles() { return pendingAsyncCompiles.get(); }

    public Tier4FunctionStats stats() {
        int totalShapes = 0;
        int zeroStrShapes = 0;
        int scopeCount = 0;
        boolean anyMega = false;
        for (ScopeState<S> s : scopes.values()) {
            scopeCount++;
            if (s.megamorphic) {
                anyMega = true;
            }
            CompiledShape<S>[] arr = s.shapes;
            totalShapes += arr.length;
            for (CompiledShape<S> c : arr) {
                if (c.zeroStringify()) zeroStrShapes++;
            }
        }
        return new Tier4FunctionStats(
                tier4Hits.sum(), tier4Deopts.sum(), totalShapes, zeroStrShapes, scopeCount, anyMega);
    }

    /** Zero-copy Map view over {@code (callerParamNames, rawMacroArgs)} avoiding HashMap allocation during warmup. */
    private static final class RawArgsMapView extends AbstractMap<String, Object> {
        private final List<String> names;
        private final Map<String, Integer> nameIndex;
        private final Object[] values;

        RawArgsMapView(List<String> names, Map<String, Integer> nameIndex, Object[] values) {
            this.names = names;
            this.nameIndex = nameIndex;
            this.values = values;
        }

        private int indexOfKey(String k) {
            if (nameIndex != null) {
                Integer boxed = nameIndex.get(k);
                return boxed != null ? boxed.intValue() : -1;
            }
            for (int i = 0, n = names.size(); i < n; i++) {
                if (names.get(i).equals(k)) {
                    return i;
                }
            }
            return -1;
        }

        @Override
        public Object get(Object key) {
            if (!(key instanceof String k)) {
                return null;
            }
            int idx = indexOfKey(k);
            return (idx >= 0 && idx < values.length) ? values[idx] : null;
        }

        @Override
        public boolean containsKey(Object key) {
            if (!(key instanceof String k)) {
                return false;
            }
            int idx = indexOfKey(k);
            return idx >= 0 && idx < values.length && values[idx] != null;
        }

        @Override
        public Set<Entry<String, Object>> entrySet() {
            Set<Entry<String, Object>> set = new HashSet<>();
            int lim = Math.min(names.size(), values.length);
            for (int i = 0; i < lim; i++) {
                set.add(new SimpleImmutableEntry<>(names.get(i), values[i]));
            }
            return set;
        }
    }

    public void clear() {
        synchronized (writeLock) {
            for (ScopeState<S> s : scopes.values()) {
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
        for (DynamicLineSlot<S> slot : dynamicSlots) {
            if (slot != null && slot.packratLine != null) {
                slot.packratLine.clear();
            }
        }
        tier4Hits.reset();
        tier4Deopts.reset();
    }
}
