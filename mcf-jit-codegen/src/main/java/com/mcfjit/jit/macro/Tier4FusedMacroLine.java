package com.mcfjit.jit.macro;

import com.mcfjit.frontend.packrat.fusion.*;

import com.mcfjit.frontend.ArgSpanKind;
import com.mcfjit.frontend.McArgUnpacker;
import com.mcfjit.frontend.lift.BrigadierToIrLifter;
import com.mcfjit.frontend.packrat.BrigadierIncrementalMacroEngine;
import com.mcfjit.frontend.packrat.PackratEngineConfig;
import com.mcfjit.frontend.packrat.brigadier.CommandTrackedInput;
import com.mcfjit.frontend.packrat.brigadier.ParsedChainResult;
import com.mcfjit.frontend.packrat.brigadier.RelativeParsedNode;
import com.mcfjit.frontend.packrat.core.DerivationNode;
import com.mcfjit.frontend.packrat.core.Grammar;
import com.mcfjit.frontend.packrat.core.IncrementalParseState;
import com.mcfjit.frontend.packrat.core.MemoEntry;
import com.mcfjit.frontend.packrat.core.MemoTable;
import com.mcfjit.frontend.packrat.grammar.CoordsPackratGrammar;
import com.mcfjit.frontend.packrat.jit.SpineIr;
import com.mcfjit.frontend.packrat.jit.SpineIrBuilder;
import com.mcfjit.frontend.packrat.macro.CompiledSpine;
import com.mcfjit.frontend.packrat.macro.ExecutionTier;
import com.mcfjit.frontend.packrat.macro.TemplateEditBuilder;
import com.mcfjit.frontend.packrat.macro.TemplateInvariantFrontier;
import com.mcfjit.frontend.template.StringTemplateParser;
import com.mcfjit.ir.model.NbtValue;
import com.mcfjit.ir.model.ResourceId;
import com.mojang.brigadier.arguments.ArgumentType;
import com.mojang.brigadier.tree.ArgumentCommandNode;

import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;

/**
 * Unified lock-free Tier-4 fused macro line controller combining:
 * <ul>
 *   <li><b>Lock-free Tier-4 Hot Path</b> ({@link #tryExecuteFused}): monomorphic permission fast
 *       path + copy-on-write sorted {@code CompiledShape[]} + shared {@link ThreadLocal} reusable
 *       parse state — ZERO {@code synchronized} locks, ZERO {@code LinkedHashMap} mutations, and
 *       ZERO per-call {@code ContextChain} / Vanilla dispatch allocations!</li>
 *   <li><b>Single-Parse Warmup &amp; Fallback</b> ({@link #evaluateAndLearnFallback}): forwards
 *       the derivation trace directly from the active Tier-0/1/2 Packrat pass into Tier-4 shape
 *       promotion (ZERO duplicate parse during warmup!).</li>
 * </ul>
 * Strictly permission-partitioned (bounded by {@link PackratEngineConfig#maxScopesPerLine()}),
 * shape-bounded ({@link PackratEngineConfig#maxShapesPerLine()}), and globally capped
 * ({@link PackratEngineConfig#maxGlobalCompiledSpines()}).
 *
 * @param <S> Brigadier command source type
 */
public final class Tier4FusedMacroLine<S>
        extends AbstractTier4MacroController<S, Tier4FusedMacroLine.LineScopeState<S>> {

    private static final AtomicLong SYNTHETIC_FN_SEQ = new AtomicLong(1);

    /** Execution telemetry for this macro line. */
    public record Tier4Stats(
            long tier4Hits,
            long tier4Deopts,
            int compiledTier4Shapes,
            int compiledZeroStringifyShapes,
            int activeScopes
    ) {
    }

    private final StringTemplateParser.ParsedTemplate template;
    private final int[] templateVarToCallerSlot;
    private final BrigadierIncrementalMacroEngine.CompiledMacroLine<S> fallbackLine;

    static final class LineScopeState<S> extends BaseScopeState<S> {
        // Cold learning fields (mutated strictly under writeLock)
        final Map<Long, Integer> shapeObservations = new LinkedHashMap<>();
        final Map<Long, Boolean> declinedShapes = new LinkedHashMap<>();
        final Set<Long> pendingShapes = new HashSet<>();
        long lastObservedFp;
        boolean hasLastObservedFp;
        String lastObservedText;

        LineScopeState(Object cacheKey, int initialBudget) {
            super(cacheKey, initialBudget);
        }
    }

    private record TracedSnapshot<S>(
            long fp,
            TemplateEditBuilder.ExpansionResult exp,
            SpineIr.SpinePlan spinePlan
    ) {
    }

    public Tier4FusedMacroLine(
            BrigadierIncrementalMacroEngine<S> engine,
            StringTemplateParser.ParsedTemplate template,
            List<String> callerParamNames,
            BrigadierToIrLifter.LiftOptions liftOptions,
            IrPhase2Compiler phase2Compiler
    ) {
        this(engine, template, callerParamNames, liftOptions, phase2Compiler, null, null);
    }

    public Tier4FusedMacroLine(
            BrigadierIncrementalMacroEngine<S> engine,
            StringTemplateParser.ParsedTemplate template,
            List<String> callerParamNames,
            BrigadierToIrLifter.LiftOptions liftOptions,
            IrPhase2Compiler phase2Compiler,
            Executor asyncCompileExecutor,
            BooleanSupplier generationValid
    ) {
        super(engine, callerParamNames, liftOptions, phase2Compiler, asyncCompileExecutor, generationValid,
                Math.min(16, engine.config().maxScopesPerLine() * 2));
        this.template = Objects.requireNonNull(template, "template");
        this.fallbackLine = engine.compileLine(template.rawTemplate());

        List<String> vars = template.variables();
        int[] map = new int[vars.size()];
        boolean allMapped = true;
        for (int i = 0; i < vars.size(); i++) {
            int idx = this.callerParamNames.indexOf(vars.get(i));
            if (idx < 0) {
                allMapped = false;
                break;
            }
            map[i] = idx;
        }
        this.templateVarToCallerSlot = allMapped ? map : null;
    }

    @Override
    protected LineScopeState<S> createScope(Object cacheKey, int initialBudget) {
        return new LineScopeState<>(cacheKey, initialBudget);
    }

    /**
     * Lock-free Tier-4 hot path (Phase-1 Guard ASM → Phase-2 Native IR-ASM).
     * <p>
     * Performs ZERO locking, ZERO map writes, and ZERO {@code ContextChain} allocations on hits.
     * Returns {@code false} (with ZERO side effects) when warming up or on guard deopt.
     */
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
        if (phase2Compiler == null || templateVarToCallerSlot == null || rawMacroArgs == null) {
            return false;
        }
        return executeFusedHotPath(
                source, permissionKeyOf(source), rawMacroArgs,
                execState, level, executor, x, y, z, yaw, pitch, ctxFlags);
    }

    /**
     * Lock-free check whether {@code source}'s permission scope is still discovering shapes.
     * Once {@code false}, callers should drop Tier-2 Packrat fallback (bimodal direct fallback)
     * and call {@link #releaseFallbackState(Object)} to free any retained {@code MemoTable}.
     */
    public boolean needsDiscovery(S source) {
        if (phase2Compiler == null || templateVarToCallerSlot == null || engine.unpacker() == null) {
            return false;
        }
        return checkNeedsDiscovery(cacheKeyOf(permissionKeyOf(source)));
    }

    /** Releases retained Tier-2 Packrat {@code MemoTable} state for {@code source}'s scope (idempotent). */
    public void releaseFallbackState(S source) {
        Object cacheKey = cacheKeyOf(permissionKeyOf(source));
        boolean shouldRelease = false;
        LineScopeState<S> s = scopes.get(cacheKey);
        if (s != null) {
            synchronized (writeLock) {
                if (!s.fallbackReleased) {
                    s.fallbackReleased = true;
                    shouldRelease = true;
                }
            }
        } else if (phase2Compiler == null || templateVarToCallerSlot == null || engine.unpacker() == null) {
            shouldRelease = true;
        }
        if (shouldRelease) {
            fallbackLine.releaseScope(source);
        }
    }

    /**
     * Single-parse fallback (Tier 2/1/0 Packrat) that forwards the active pass's derivation trace
     * directly into Tier-4 shape promotion with ZERO duplicate parse!
     */
    @SuppressWarnings("unchecked")
    public BrigadierIncrementalMacroEngine.LineEvalResult<S> evaluateAndLearnFallback(
            S source,
            Object[] rawMacroArgs,
            Map<String, Object> macroArgMap
    ) {
        boolean canLearn = phase2Compiler != null
                && templateVarToCallerSlot != null
                && rawMacroArgs != null
                && engine.unpacker() != null;
        if (!canLearn) {
            return fallbackLine.instantiate(source, macroArgMap);
        }

        Object permKey = permissionKeyOf(source);
        Object cacheKey = permKey != null ? permKey : NULL_SCOPE_SENTINEL;
        boolean shouldDiscover = checkNeedsDiscovery(cacheKey);
        if (!shouldDiscover) {
            return fallbackLine.instantiate(source, macroArgMap);
        }

        // Compute immutable fingerprint + SpinePlan inside traceSink while holding IncrementalMacroLine's
        // monitor (so mutable MemoTable cannot be raced by another thread), WITHOUT acquiring writeLock
        // (eliminating AB-BA deadlock with async fallbackLine.releaseScope)!
        TracedSnapshot<S>[] captured = new TracedSnapshot[1];
        BrigadierIncrementalMacroEngine.LineEvalResult<S> res = fallbackLine.instantiateWithOptionalTrace(
                source,
                macroArgMap,
                true,
                (trace, memo, exp, parsed) -> {
                    if (trace == null || parsed == null) {
                        return;
                    }
                    long fp = computeTier4ShapeFingerprint(trace, memo, exp, parsed, engine.unpacker());
                    SpineIr.SpinePlan plan = null;
                    boolean alreadyCompiled = false;
                    LineScopeState<S> curScope = scopes.get(cacheKey);
                    if (curScope != null && hasCompiledFingerprint(curScope, fp)) {
                        alreadyCompiled = true;
                    }
                    if (!alreadyCompiled) {
                        plan = SpineIrBuilder.build(
                                engine.projectedGrammar().grammar(), trace, memo, exp, engine.config().maxSpineNodes());
                    }
                    captured[0] = new TracedSnapshot<>(fp, exp, plan);
                }
        );

        if (captured[0] != null) {
            observeTracedPass(source, cacheKey, captured[0]);
        } else if (res.succeeded() && res.tier() == ExecutionTier.EXACT_CACHE_HIT) {
            // If the line hit EXACT_CACHE_HIT with identical arguments during warmup, count that
            // observation cleanly (only tracing once at promotion time if needed).
            observeExactRepeatForPromotion(source, permKey, cacheKey, rawMacroArgs, res.expandedText());
        } else if (!res.succeeded()) {
            observeDiscoveryFailure(source, cacheKey);
        }
        return res;
    }

    private void observeDiscoveryFailure(S source, Object cacheKey) {
        boolean shouldReleaseFallback = false;
        synchronized (writeLock) {
            PackratEngineConfig cfg = engine.config();
            LineScopeState<S> scope = getOrCreateScopeLocked(cacheKey);
            if (scope.discoveryBudget > 0) {
                scope.discoveryBudget--;
            }
            if (!scope.needsDiscovery(cfg.maxShapesPerLine())
                    && scope.pendingShapes.isEmpty()
                    && !scope.fallbackReleased) {
                scope.fallbackReleased = true;
                shouldReleaseFallback = true;
            }
        }
        if (shouldReleaseFallback) {
            fallbackLine.releaseScope(source);
        }
    }

    private void observeTracedPass(
            S source,
            Object cacheKey,
            TracedSnapshot<S> snap
    ) {
        if (snap == null) {
            return;
        }
        boolean shouldReleaseFallback = false;
        synchronized (writeLock) {
            PackratEngineConfig cfg = engine.config();
            LineScopeState<S> scope = getOrCreateScopeLocked(cacheKey);
            if (!scope.needsDiscovery(cfg.maxShapesPerLine())) {
                return;
            }
            if (scope.shapes.length == 0
                    && !scope.declinedShapes.isEmpty()
                    && scope.declinedAttempts >= cfg.maxShapesPerLine()) {
                scope.discoveryBudget = 0;
                if (!scope.fallbackReleased) {
                    scope.fallbackReleased = true;
                    shouldReleaseFallback = true;
                }
            } else {
                long fp = snap.fp();
                scope.lastObservedFp = fp;
                scope.hasLastObservedFp = true;
                scope.lastObservedText = snap.exp().expandedText();

                boolean skip = scope.pendingShapes.contains(fp) || hasCompiledFingerprint(scope, fp);
                if (!skip) {
                    scope.discoveryBudget--;

                    if (scope.declinedShapes.containsKey(fp)) {
                        scope.declinedAttempts++;
                    } else {
                        int count = scope.shapeObservations.getOrDefault(fp, 0) + 1;
                        if (count < cfg.promotionThreshold()) {
                            if (scope.shapeObservations.size() < cfg.maxShapesPerLine() * 4) {
                                scope.shapeObservations.put(fp, count);
                            }
                        } else {
                            scope.shapeObservations.remove(fp);
                            compileAndPublishShapeLocked(source, scope, fp, snap.spinePlan(), snap.exp());
                        }
                    }
                    if (!scope.needsDiscovery(cfg.maxShapesPerLine())
                            && scope.pendingShapes.isEmpty()
                            && !scope.fallbackReleased) {
                        scope.fallbackReleased = true;
                        shouldReleaseFallback = true;
                    }
                }
            }
        }
        if (shouldReleaseFallback) {
            fallbackLine.releaseScope(source);
        }
    }

    private void observeExactRepeatForPromotion(
            S source,
            Object permKey,
            Object cacheKey,
            Object[] rawMacroArgs,
            String expandedText
    ) {
        boolean shouldReleaseFallback = false;
        synchronized (writeLock) {
            PackratEngineConfig cfg = engine.config();
            LineScopeState<S> scope = scopes.get(cacheKey);
            if (scope == null || !scope.needsDiscovery(cfg.maxShapesPerLine()) || !scope.hasLastObservedFp) {
                return;
            }
            if (!Objects.equals(expandedText, scope.lastObservedText)) {
                return;
            }
            long fp = scope.lastObservedFp;
            if (scope.pendingShapes.contains(fp)) {
                return;
            }
            if (scope.declinedShapes.containsKey(fp)) {
                scope.declinedAttempts++;
                return;
            }
            if (hasCompiledFingerprint(scope, fp)) {
                return;
            }
            int count = scope.shapeObservations.getOrDefault(fp, 0) + 1;
            if (count < cfg.promotionThreshold()) {
                scope.shapeObservations.put(fp, count);
                return;
            }
            scope.shapeObservations.remove(fp);
            scope.discoveryBudget--;

            // Perform a single trace ONLY at the moment an exact-repeated hot shape hits threshold!
            McArgUnpacker unpacker = engine.unpacker();
            TemplateEditBuilder editBuilder = new TemplateEditBuilder(template);
            TemplateEditBuilder.ExpansionResult exp = FusedMacroRuntimeHelper.expandTemplate(
                    editBuilder, rawMacroArgs, templateVarToCallerSlot, null, unpacker);
            if (exp != null && exp.expandedText().equals(expandedText)) {
                Grammar<CommandTrackedInput<S>, ParsedChainResult<S>> grammar = engine.projectedGrammar().grammar();
                CommandTrackedInput<S> input = new CommandTrackedInput<>(
                        exp.expandedText(), source, permKey, engine.maxRedirectDepth());
                MemoTable memo = new MemoTable(input.rawLength(), 0, 128);
                IncrementalParseState<CommandTrackedInput<S>> traceState =
                        new IncrementalParseState<>(input, memo, 0, 0, true);
                ParsedChainResult<S> parsed = grammar.parse(traceState);
                DerivationNode trace = traceState.trace();
                if (parsed != null && trace != null) {
                    SpineIr.SpinePlan spinePlan = SpineIrBuilder.build(grammar, trace, memo, exp, cfg.maxSpineNodes());
                    compileAndPublishShapeLocked(source, scope, fp, spinePlan, exp);
                }
            }
            if (!scope.needsDiscovery(cfg.maxShapesPerLine())
                    && scope.pendingShapes.isEmpty()
                    && !scope.fallbackReleased) {
                scope.fallbackReleased = true;
                shouldReleaseFallback = true;
            }
        }
        if (shouldReleaseFallback) {
            fallbackLine.releaseScope(source);
        }
    }

    private void compileAndPublishShapeLocked(
            S source,
            LineScopeState<S> scope,
            long fp,
            SpineIr.SpinePlan spinePlan,
            TemplateEditBuilder.ExpansionResult exp
    ) {
        PackratEngineConfig cfg = engine.config();
        McArgUnpacker unpacker = engine.unpacker();

        // Phase A (calling thread under writeLock): extract immutable ExtractedSpine from pre-built SpinePlan
        if (spinePlan == null) {
            scope.declinedShapes.put(fp, Boolean.TRUE);
            scope.declinedAttempts++;
            return;
        }

        SpineStageExtractor.ExtractedSpine<S> extracted =
                SpineStageExtractor.extract(spinePlan, template, exp, unpacker, source);
        if (extracted == null) {
            scope.declinedShapes.put(fp, Boolean.TRUE);
            scope.declinedAttempts++;
            return;
        }

        if (asyncCompileExecutor == null) {
            CompiledShape<S> compiled = compileExtractedLineShape(fp, extracted, unpacker);
            if (compiled == null) {
                scope.declinedShapes.put(fp, Boolean.TRUE);
                scope.declinedAttempts++;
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
        scope.pendingShapes.add(fp);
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
                    compiled = compileExtractedLineShape(fp, extracted, unpacker);
                } catch (VirtualMachineError vme) {
                    throw vme;
                } catch (Throwable ignored) {
                    compiled = null;
                } finally {
                    boolean publishedToScope = false;
                    boolean shouldReleaseFallback = false;
                    synchronized (writeLock) {
                        scope.pendingShapes.remove(fp);
                        pendingAsyncCompiles.decrementAndGet();
                        boolean valid = !rejectedByGen
                                && !scope.evicted
                                && scopes.get(scope.cacheKey) == scope
                                && (generationValid == null || generationValid.getAsBoolean());
                        if (valid) {
                            if (compiled != null) {
                                publishedToScope = publishCompiledShapeLocked(scope, compiled);
                            } else {
                                scope.declinedShapes.put(fp, Boolean.TRUE);
                                scope.declinedAttempts++;
                            }
                            if (!scope.needsDiscovery(cfg.maxShapesPerLine())
                                    && scope.pendingShapes.isEmpty()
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
                        fallbackLine.releaseScope(source);
                    }
                }
            });
        } catch (RuntimeException submitRejected) {
            scope.pendingShapes.remove(fp);
            pendingAsyncCompiles.decrementAndGet();
        }
    }

    private CompiledShape<S> compileExtractedLineShape(
            long fp,
            SpineStageExtractor.ExtractedSpine<S> extracted,
            McArgUnpacker unpacker
    ) {
        ResourceId synthId = new ResourceId("mcfjit_tier4", "shape_" + SYNTHETIC_FN_SEQ.getAndIncrement());
        BrigadierToIrLifter.LiftedSpineIr lifted =
                new BrigadierToIrLifter().liftExtractedSpine(synthId, extracted, 1, unpacker, liftOptions);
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
            SpineGuardSpec.LineGuardPlan optimizedPlan = lifted.optimizeGuardPlan(extracted.guardPlan());
            FusedMacroGuardCompiler.LineSpec lineSpec = new FusedMacroGuardCompiler.LineSpec(
                    template, optimizedPlan, templateVarToCallerSlot);
            FusedMacroInvoker<S> invoker = phase2Compiler.compileFused(
                    List.of(lineSpec), lifted.irFunction(), unpacker, engine.maxRedirectDepth(), true);
            if (invoker == null) {
                return null;
            }
            CompiledShape<S> compiled = new CompiledShape<>(
                    fp, invoker, optimizedPlan.supportsZeroStringifyFastPath(), lifted.fullyNative(),
                    optimizedPlan.needsGuardState());
            slotCommitted = true;
            return compiled;
        } finally {
            if (!slotCommitted) {
                engine.releaseGlobalCompiledSpineSlot();
            }
        }
    }

    private static final long FNV_PRIME = 0x100000001b3L;

    /**
     * Computes a Tier-4 semantic shape fingerprint refining {@link CompiledSpine#analyzeTrace} with:
     * <ul>
     *   <li>Matched Brigadier {@link com.mojang.brigadier.tree.CommandNode} identities.</li>
     *   <li>Coordinate/rotation relativity &amp; locality flags.</li>
     *   <li>Leaf specialization modes ({@code SNBT_LEAF} numeric/bool vs string class, and
     *       {@code EntityArgument}/{@code ScoreHolderArgument} direct-fast eligibility).</li>
     * </ul>
     */
    public static <S> long computeTier4ShapeFingerprint(
            DerivationNode trace,
            MemoTable memo,
            TemplateEditBuilder.ExpansionResult exp,
            ParsedChainResult<S> parsed
    ) {
        return computeTier4ShapeFingerprint(trace, memo, exp, parsed, null);
    }

    public static <S> long computeTier4ShapeFingerprint(
            DerivationNode trace,
            MemoTable memo,
            TemplateEditBuilder.ExpansionResult exp,
            ParsedChainResult<S> parsed,
            McArgUnpacker unpacker
    ) {
        long h = CompiledSpine.analyzeTrace(trace, memo, exp).fingerprint();
        String expandedText = exp.expandedText();
        int textLen = expandedText.length();
        int stageAbsStart = 0;
        for (ParsedChainResult<S> cur = parsed; cur != null; cur = cur.tail()) {
            h = mixFp(h, 0x1337);
            for (RelativeParsedNode<S> rn : cur.head().nodes()) {
                h = mixFp(h, System.identityHashCode(rn.node()));
                if (unpacker != null && rn.node() instanceof ArgumentCommandNode<?, ?> argNode) {
                    ArgumentType<?> rawType = argNode.getType();
                    boolean isScoreHolder = unpacker.isScoreHolderArgumentType(rawType);
                    ArgSpanKind spanKind = unpacker.classifyArgumentType(rawType);
                    if (spanKind == ArgSpanKind.ENTITY_SELECTOR || isScoreHolder) {
                        int absStart = stageAbsStart + rn.relStart();
                        int absEnd = stageAbsStart + rn.relEnd();
                        String slice = (absStart >= 0 && absEnd <= textLen && absEnd >= absStart)
                                ? expandedText.substring(absStart, absEnd) : "";
                        boolean directFast = isScoreHolder
                                ? FusedMacroRuntimeHelper.isDirectFastScoreHolder(slice)
                                : FusedMacroRuntimeHelper.isDirectFastEntityTarget(
                                        slice, !unpacker.isPlayersOnlyEntityArgumentType(rawType));
                        h = mixFp(h, directFast ? 0xD1EC71 : 0xD1EC70);
                    }
                }
            }
            stageAbsStart += cur.nextStageRelativeOffset();
        }
        return mixSemanticSpecializationBits(
                trace, memo, expandedText, exp.varStarts(), exp.varEnds(), exp.segStarts(), textLen, h);
    }

    private static long mixSemanticSpecializationBits(
            DerivationNode node,
            MemoTable memo,
            String expandedText,
            int[] varStarts,
            int[] varEnds,
            int[] segStarts,
            int inputLength,
            long h
    ) {
        if (node == null || !node.succeeded()) {
            return h;
        }
        Object val = node.value();
        if (val instanceof CoordsPackratGrammar.SingleCoord sc) {
            int bits = (sc.relative() ? 2 : 0) | (sc.local() ? 1 : 0);
            h = mixFp(h, 0xC00D00 | bits);
        } else if (node.children().isEmpty()
                && val instanceof NbtValue
                && !(val instanceof NbtValue.NbtCompound)
                && !(val instanceof NbtValue.NbtList)
                && !(val instanceof NbtValue.NbtIntArray)
                && !(val instanceof NbtValue.NbtDoubleArray)) {
            MemoEntry entry = memo != null ? memo.get(node.startPos(), node.ruleId()) : null;
            int invSeg = entry != null
                    ? TemplateInvariantFrontier.locateSegment(entry, varStarts, varEnds, segStarts, inputLength)
                    : -1;
            if (invSeg < 0) {
                int s = node.startPos();
                int e = node.endPos();
                boolean isStrictNumOrBool = s >= 0 && e <= inputLength && e > s
                        && FusedMacroRuntimeHelper.extractNbtNumberHole(expandedText.substring(s, e), null) != null;
                h = mixFp(h, isStrictNumOrBool ? 0x5B7101 : 0x5B7100);
            }
        }
        List<DerivationNode> children = node.children();
        for (int i = 0, n = children.size(); i < n; i++) {
            h = mixSemanticSpecializationBits(
                    children.get(i), memo, expandedText, varStarts, varEnds, segStarts, inputLength, h);
        }
        return h;
    }

    private static long mixFp(long h, int v) {
        h ^= (v & 0xffffffffL);
        return h * FNV_PRIME;
    }

    public BrigadierIncrementalMacroEngine.CompiledMacroLine<S> fallbackLine() { return fallbackLine; }
    public StringTemplateParser.ParsedTemplate template() { return template; }

    public Tier4Stats stats() {
        int totalShapes = 0;
        int zeroStrShapes = 0;
        int scopeCount = 0;
        for (LineScopeState<S> s : scopes.values()) {
            scopeCount++;
            CompiledShape<S>[] arr = s.shapes;
            totalShapes += arr.length;
            for (CompiledShape<S> c : arr) {
                if (c.zeroStringify()) zeroStrShapes++;
            }
        }
        return new Tier4Stats(tier4Hits.sum(), tier4Deopts.sum(), totalShapes, zeroStrShapes, scopeCount);
    }

    public void clear() {
        clearScopesAndStats();
        fallbackLine.clear();
    }
}
