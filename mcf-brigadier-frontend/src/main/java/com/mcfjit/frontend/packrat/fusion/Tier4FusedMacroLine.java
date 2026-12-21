package com.mcfjit.frontend.packrat.fusion;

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
import com.mcfjit.frontend.packrat.core.MemoTable;
import com.mcfjit.frontend.packrat.grammar.CoordsPackratGrammar;
import com.mcfjit.frontend.packrat.jit.SpineIr;
import com.mcfjit.frontend.packrat.jit.SpineIrBuilder;
import com.mcfjit.frontend.packrat.macro.CompiledSpine;
import com.mcfjit.frontend.packrat.macro.TemplateEditBuilder;
import com.mcfjit.frontend.template.StringTemplateParser;
import com.mcfjit.ir.model.ResourceId;

import java.lang.invoke.MethodHandle;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Tier-4 fused macro line controller combining:
 * <ul>
 *   <li>Tier 4 ({@link FusedMacroInvoker}): direct Phase-1 guard/hole ASM → Phase-2 native IR-ASM
 *       compiled via {@link IrPhase2Compiler} (skipping {@code ContextChain} &amp; Vanilla dispatch!).</li>
 *   <li>Tier 3 / 2 / 1 ({@link BrigadierIncrementalMacroEngine.CompiledMacroLine}): automatic
 *       fallback to Universal ASM Spine / Frontier Packrat when a shape cannot be lifted to IR
 *       (e.g. modded commands) or when a guard deopts!</li>
 * </ul>
 * <p>
 * Strictly permission-partitioned (bounded LRU by {@code permissionCacheKey}), bounded by
 * {@link PackratEngineConfig#maxShapesPerLine()} and {@link PackratEngineConfig#maxGlobalCompiledSpines()},
 * and thread-safe.
 *
 * @param <S> Brigadier command source type
 */
public final class Tier4FusedMacroLine<S> {

    private static final AtomicLong SYNTHETIC_FN_SEQ = new AtomicLong(1);
    private static final Object NULL_SCOPE_SENTINEL = new Object();

    /** Execution outcome of {@link #tryExecuteFused}. */
    public record Tier4Stats(
            long tier4Hits,
            long tier4Deopts,
            int compiledTier4Shapes,
            int compiledZeroStringifyShapes,
            int activeScopes
    ) {
    }

    private final BrigadierIncrementalMacroEngine<S> engine;
    private final StringTemplateParser.ParsedTemplate template;
    private final List<String> callerParamNames;
    private final int[] templateVarToCallerSlot;
    private final BrigadierToIrLifter.LiftOptions liftOptions;
    private final IrPhase2Compiler phase2Compiler;
    private final BrigadierIncrementalMacroEngine.CompiledMacroLine<S> fallbackLine;

    private final LinkedHashMap<Object, ScopeState<S>> scopes;
    private final IncrementalParseState<CommandTrackedInput<S>> reusableGuardState =
            IncrementalParseState.createReusable();

    private long tier4Hits = 0;
    private long tier4Deopts = 0;

    private static final class ScopeState<S> {
        final ArrayList<CompiledShape<S>> shapes = new ArrayList<>();
        final Map<Long, Integer> shapeObservations = new LinkedHashMap<>();
        final Map<Long, Boolean> declinedShapes = new LinkedHashMap<>();
        CompiledShape<S> preferred;
        int discoveryBudget;
        int declinedAttempts;

        ScopeState(int initialBudget) {
            this.discoveryBudget = initialBudget;
        }
    }

    private record CompiledShape<S>(
            long fingerprint,
            FusedMacroInvoker<S> invoker,
            boolean zeroStringify,
            boolean fullyNative
    ) {
    }

    public Tier4FusedMacroLine(
            BrigadierIncrementalMacroEngine<S> engine,
            StringTemplateParser.ParsedTemplate template,
            List<String> callerParamNames,
            BrigadierToIrLifter.LiftOptions liftOptions,
            IrPhase2Compiler phase2Compiler
    ) {
        this.engine = Objects.requireNonNull(engine, "engine");
        this.template = Objects.requireNonNull(template, "template");
        this.callerParamNames = List.copyOf(Objects.requireNonNull(callerParamNames, "callerParamNames"));
        this.liftOptions = liftOptions != null ? liftOptions : BrigadierToIrLifter.LiftOptions.DEFAULT;
        this.phase2Compiler = phase2Compiler;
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

        int maxScopes = engine.config().maxScopesPerLine();
        this.scopes = new LinkedHashMap<>(Math.min(16, maxScopes * 2), 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<Object, ScopeState<S>> eldest) {
                return size() > maxScopes;
            }
        };
    }

    /**
     * Attempts direct Tier-4 fused execution (Phase-1 Guard ASM → Phase-2 IR-ASM).
     * <p>
     * Returns {@code true} iff a compiled Tier-4 shape validated ALL guards and executed Phase-2
     * IR-ASM directly. Returns {@code false} (with ZERO side effects) when no Tier-4 shape matched
     * or this line is still warming up — caller should execute via {@link #evaluateFallback} and
     * allow promotion on hot shapes.
     */
    public synchronized boolean tryExecuteFused(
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
        Object permKey = permissionKeyOf(source);
        ScopeState<S> scope = scopes.get(permKey != null ? permKey : NULL_SCOPE_SENTINEL);
        if (scope == null || scope.shapes.isEmpty()) {
            return false;
        }

        CompiledShape<S> pref = scope.preferred;
        if (pref != null && pref.zeroStringify()) {
            if (pref.invoker().tryExecute(
                    source, permKey, rawMacroArgs, reusableGuardState,
                    execState, level, executor, x, y, z, yaw, pitch, ctxFlags)) {
                tier4Hits++;
                return true;
            }
            tier4Deopts++;
        }

        // Always try fast Mode-1 zero-stringify shapes before slower Mode-2 anchored shapes so a
        // broad Mode-2 superset shape (e.g. whole-compound SNBT) cannot trap subsequent fast inputs.
        ArrayList<CompiledShape<S>> list = scope.shapes;
        for (int i = 0, n = list.size(); i < n; i++) {
            CompiledShape<S> cand = list.get(i);
            if (cand == pref || !cand.zeroStringify()) {
                continue;
            }
            if (cand.invoker().tryExecute(
                    source, permKey, rawMacroArgs, reusableGuardState,
                    execState, level, executor, x, y, z, yaw, pitch, ctxFlags)) {
                scope.preferred = cand;
                tier4Hits++;
                return true;
            }
            tier4Deopts++;
        }

        if (pref != null && !pref.zeroStringify()) {
            if (pref.invoker().tryExecute(
                    source, permKey, rawMacroArgs, reusableGuardState,
                    execState, level, executor, x, y, z, yaw, pitch, ctxFlags)) {
                tier4Hits++;
                return true;
            }
            tier4Deopts++;
        }

        for (int i = 0, n = list.size(); i < n; i++) {
            CompiledShape<S> cand = list.get(i);
            if (cand == pref || cand.zeroStringify()) {
                continue;
            }
            if (cand.invoker().tryExecute(
                    source, permKey, rawMacroArgs, reusableGuardState,
                    execState, level, executor, x, y, z, yaw, pitch, ctxFlags)) {
                scope.preferred = cand;
                tier4Hits++;
                return true;
            }
            tier4Deopts++;
        }
        return false;
    }

    /**
     * Evaluates via Tier 3 / 2 / 1 ({@link BrigadierIncrementalMacroEngine.CompiledMacroLine}) AND
     * observes the shape for Tier-4 IR-ASM fusion promotion once it reaches
     * {@link PackratEngineConfig#promotionThreshold()}.
     */
    public synchronized BrigadierIncrementalMacroEngine.LineEvalResult<S> evaluateAndLearnFallback(
            S source,
            Object[] rawMacroArgs,
            Map<String, Object> macroArgMap
    ) {
        BrigadierIncrementalMacroEngine.LineEvalResult<S> res = fallbackLine.instantiate(source, macroArgMap);
        if (res.succeeded() && phase2Compiler != null && templateVarToCallerSlot != null && rawMacroArgs != null) {
            observeForTier4Promotion(source, rawMacroArgs, res.expandedText());
        }
        return res;
    }

    private void observeForTier4Promotion(S source, Object[] rawMacroArgs, String expandedText) {
        PackratEngineConfig cfg = engine.config();
        Object permKey = permissionKeyOf(source);
        Object cacheKey = permKey != null ? permKey : NULL_SCOPE_SENTINEL;
        int initialBudget = Math.max(32, cfg.maxShapesPerLine() * (cfg.promotionThreshold() + 2));
        ScopeState<S> scope = scopes.computeIfAbsent(cacheKey, ignored -> new ScopeState<>(initialBudget));
        if (scope.shapes.size() >= cfg.maxShapesPerLine() || scope.discoveryBudget <= 0) {
            return;
        }
        // If this line has only ever produced declined (non-IR / modded) shapes, stop paying trace cost!
        if (scope.shapes.isEmpty() && !scope.declinedShapes.isEmpty() && scope.declinedAttempts >= cfg.maxShapesPerLine()) {
            scope.discoveryBudget = 0;
            return;
        }
        scope.discoveryBudget--;

        // Run a traced parse ONLY while discovering/promoting candidate shapes (never on Tier-4 hits!)
        McArgUnpacker unpacker = engine.unpacker();
        if (unpacker == null) {
            scope.discoveryBudget = 0;
            return;
        }
        TemplateEditBuilder editBuilder = new TemplateEditBuilder(template);
        TemplateEditBuilder.ExpansionResult exp = FusedMacroRuntimeHelper.expandTemplate(
                editBuilder, rawMacroArgs, templateVarToCallerSlot, unpacker);
        if (exp == null || !exp.expandedText().equals(expandedText)) {
            return;
        }

        Grammar<CommandTrackedInput<S>, ParsedChainResult<S>> grammar = engine.projectedGrammar().grammar();
        CommandTrackedInput<S> input = new CommandTrackedInput<>(
                exp.expandedText(), source, permKey, engine.maxRedirectDepth());
        MemoTable memo = new MemoTable(input.rawLength(), 0, 128);
        IncrementalParseState<CommandTrackedInput<S>> traceState =
                new IncrementalParseState<>(input, memo, 0, 0, true);
        ParsedChainResult<S> parsed = grammar.parse(traceState);
        DerivationNode trace = traceState.trace();
        if (parsed == null || trace == null) {
            return;
        }

        long fp = computeTier4ShapeFingerprint(trace, memo, exp, parsed);
        if (scope.declinedShapes.containsKey(fp)) {
            scope.declinedAttempts++;
            return;
        }
        for (int i = 0, n = scope.shapes.size(); i < n; i++) {
            if (scope.shapes.get(i).fingerprint() == fp) {
                return;
            }
        }

        int count = scope.shapeObservations.getOrDefault(fp, 0) + 1;
        if (count < cfg.promotionThreshold()) {
            if (scope.shapeObservations.size() < cfg.maxShapesPerLine() * 4) {
                scope.shapeObservations.put(fp, count);
            }
            return;
        }
        scope.shapeObservations.remove(fp);

        // Attempt full Tier-4 promotion: SpinePlan -> ExtractedSpine -> BrigadierToIrLifter -> Reserve Slot -> Phase2 -> Phase1+2 Fused!
        SpineIr.SpinePlan spinePlan = SpineIrBuilder.build(grammar, trace, memo, exp, cfg.maxSpineNodes());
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

        ResourceId synthId = new ResourceId("mcfjit_tier4", "shape_" + SYNTHETIC_FN_SEQ.getAndIncrement());
        BrigadierToIrLifter.LiftedSpineIr lifted =
                new BrigadierToIrLifter().liftExtractedSpine(synthId, extracted, 1, unpacker, liftOptions);
        if (lifted == null || !lifted.hasAnyLiftedOp()) {
            scope.declinedShapes.put(fp, Boolean.TRUE);
            scope.declinedAttempts++;
            return;
        }

        if (!engine.tryReserveGlobalCompiledSpineSlot()) {
            scope.declinedShapes.put(fp, Boolean.TRUE);
            scope.declinedAttempts++;
            return;
        }

        MethodHandle phase2Handle = phase2Compiler.compile(lifted.irFunction());
        if (phase2Handle == null) {
            scope.declinedShapes.put(fp, Boolean.TRUE);
            scope.declinedAttempts++;
            return;
        }

        FusedMacroGuardCompiler.LineSpec lineSpec = new FusedMacroGuardCompiler.LineSpec(
                template, lifted.optimizeGuardPlan(extracted.guardPlan()), templateVarToCallerSlot);
        FusedMacroGuardCompiler.CompiledInvokerArtifact<S> invArt = FusedMacroGuardCompiler.compileInvoker(
                lineSpec, phase2Handle, unpacker, engine.maxRedirectDepth());
        CompiledShape<S> compiled = new CompiledShape<>(
                fp, invArt.invoker(), invArt.allLinesZeroStringify(), lifted.fullyNative());
        scope.shapes.add(compiled);
        scope.preferred = compiled;
    }

    private static final long FNV_PRIME = 0x100000001b3L;

    /**
     * Computes a Tier-4 semantic shape fingerprint refining {@link CompiledSpine#analyzeTrace} with:
     * <ul>
     *   <li>Matched Brigadier {@link com.mojang.brigadier.tree.CommandNode} identities (distinguishing
     *       terminal sibling literals like {@code daytime} vs {@code gametime}).</li>
     *   <li>Coordinate/rotation relativity &amp; locality flags (distinguishing polymorphic unprefixed
     *       shapes like {@code "10.5"} vs {@code "~5"} that share {@code WORLD_COORD}).</li>
     * </ul>
     */
    private static <S> long computeTier4ShapeFingerprint(
            DerivationNode trace,
            MemoTable memo,
            TemplateEditBuilder.ExpansionResult exp,
            ParsedChainResult<S> parsed
    ) {
        long h = CompiledSpine.analyzeTrace(trace, memo, exp).fingerprint();
        for (ParsedChainResult<S> cur = parsed; cur != null; cur = cur.tail()) {
            h = mixFp(h, 0x1337);
            for (RelativeParsedNode<S> rn : cur.head().nodes()) {
                h = mixFp(h, System.identityHashCode(rn.node()));
            }
        }
        return mixCoordRelativityFlags(trace, h);
    }

    private static long mixCoordRelativityFlags(DerivationNode node, long h) {
        if (node == null || !node.succeeded()) {
            return h;
        }
        Object val = node.value();
        if (val instanceof CoordsPackratGrammar.SingleCoord sc) {
            int bits = (sc.relative() ? 2 : 0) | (sc.local() ? 1 : 0);
            h = mixFp(h, 0xC00D00 | bits);
        }
        List<DerivationNode> children = node.children();
        for (int i = 0, n = children.size(); i < n; i++) {
            h = mixCoordRelativityFlags(children.get(i), h);
        }
        return h;
    }

    private static long mixFp(long h, int v) {
        h ^= (v & 0xffffffffL);
        return h * FNV_PRIME;
    }

    private Object permissionKeyOf(S source) {
        McArgUnpacker u = engine.unpacker();
        return (u != null && source != null) ? u.permissionCacheKey(source) : null;
    }

    public BrigadierIncrementalMacroEngine.CompiledMacroLine<S> fallbackLine() {
        return fallbackLine;
    }

    public StringTemplateParser.ParsedTemplate template() {
        return template;
    }

    public synchronized Tier4Stats stats() {
        int totalShapes = 0;
        int zeroStrShapes = 0;
        for (ScopeState<S> s : scopes.values()) {
            totalShapes += s.shapes.size();
            for (CompiledShape<S> c : s.shapes) {
                if (c.zeroStringify()) zeroStrShapes++;
            }
        }
        return new Tier4Stats(tier4Hits, tier4Deopts, totalShapes, zeroStrShapes, scopes.size());
    }

    public synchronized void clear() {
        scopes.clear();
        fallbackLine.clear();
        tier4Hits = 0;
        tier4Deopts = 0;
    }
}
