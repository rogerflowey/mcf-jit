package com.mcfjit.frontend.packrat.macro;

import com.mcfjit.frontend.packrat.core.DerivationNode;
import com.mcfjit.frontend.packrat.core.Grammar;
import com.mcfjit.frontend.packrat.core.IncrementalParseState;
import com.mcfjit.frontend.packrat.core.MemoTable;
import com.mcfjit.frontend.packrat.core.ParseStats;
import com.mcfjit.frontend.packrat.core.TrackedInput;
import com.mcfjit.frontend.template.StringTemplateParser;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;

/**
 * Universal zero-allocation tiered incremental Packrat macro evaluator with an unconditionally
 * sound {@link TemplateInvariantFrontier}, {@link PolymorphicSpineCache}, and pluggable Tier 3
 * {@link SpineCompiler} SPI, completely generic over any {@link Grammar}{@code <S, T>} where
 * {@code S extends TrackedInput}.
 * <p>
 * Execution tiers:
 * <ol>
 *   <li>{@link ExecutionTier#EXACT_CACHE_HIT}: identical variable values (or expanded text) as
 *       the previous call -> O(k) fast return with 0 rule executions and 0 allocations.</li>
 *   <li>{@link ExecutionTier#ASM_COMPILED_SPINE} (Tier 3): when a {@link SpineCompiler} has
 *       compiled promoted shape(s) -> executes flat-bytecode {@link CompiledSpineExecutor} directly
 *       over the expanded input with zero {@link MemoTable} overhead; cleanly deopts to Tier 2/1
 *       on any guard failure.</li>
 *   <li>{@link ExecutionTier#FRONTIER_SPINE_FAST_PATH} (Tier 2): when ALL variable slots changed
 *       (or no active {@link MemoTable} is retained) and an invariant frontier is available ->
 *       zero-allocation O(frontier) seeding into a reusable {@link MemoTable}.</li>
 *   <li>{@link ExecutionTier#INCREMENTAL_EDIT_SHIFT} (Tier 1): when only SOME variable slots
 *       changed -> zero-allocation ping-pong {@link MemoTable#shiftInto} reusing both static
 *       template segments AND unchanged variable subtrees (plus any missing union frontier entries).</li>
 *   <li>{@link ExecutionTier#INITIAL_FULL_PARSE} (Tier 0): cold initial parse with derivation
 *       tracing to populate the initial memo table and extract the initial {@link TemplateInvariantFrontier}.</li>
 * </ol>
 *
 * @param <S> tracked input stream type
 * @param <T> root AST / value type
 */
public final class IncrementalMacroLine<S extends TrackedInput, T> {

    private static final int INITIAL_DISCOVERY_TRACES = 8;

    private final Grammar<S, T> grammar;
    private final StringTemplateParser.ParsedTemplate template;
    private final TemplateEditBuilder editBuilder;
    private final PolymorphicSpineCache<S, T> spineCache;
    private final CompiledSpine.ResultReconstructor<S, T> reconstructor;
    private final SpineCompiler<S, T> spineCompiler;

    // Reusable zero-allocation parse & expansion buffers (ping-pong MemoTables + state + scratch)
    private final MemoTable memoA = new MemoTable(0, 0, 128);
    private final MemoTable memoB = new MemoTable(0, 0, 128);
    private final IncrementalParseState<S> reusableState = IncrementalParseState.createReusable();
    private final TemplateEditBuilder.ScratchExpansion scratchExpansion;
    private final String[] lastValues;
    private boolean hasLastValues = false;

    private String lastExpandedText;
    private T lastValue;
    private boolean lastSucceeded;
    private MemoTable activeMemoTable;
    private CompiledSpine<S, T> lastMatchedSpine;
    private int nextGeneration = 0;
    private int discoveryTracesRemaining = INITIAL_DISCOVERY_TRACES;
    private int asmDeoptDiscoveryBudget;

    private long exactCacheHits = 0;
    private long asmSpineHits = 0;
    private long frontierSeededParses = 0;
    private long incrementalShiftParses = 0;
    private long fullInitialParses = 0;
    private long missingVariableFailures = 0;
    private long totalRuleExecutions = 0;
    private long totalCrossEditReuseHits = 0;
    private int baselineInitialRuleExecutions = 0;

    public IncrementalMacroLine(
            Grammar<S, T> grammar,
            StringTemplateParser.ParsedTemplate template
    ) {
        this(
                grammar,
                template,
                PolymorphicSpineCache.DEFAULT_MAX_FRONTIER_ENTRIES,
                PolymorphicSpineCache.DEFAULT_MAX_SHAPES,
                null,
                null
        );
    }

    public IncrementalMacroLine(
            Grammar<S, T> grammar,
            StringTemplateParser.ParsedTemplate template,
            SpineCompiler<S, T> spineCompiler
    ) {
        this(
                grammar,
                template,
                PolymorphicSpineCache.DEFAULT_MAX_FRONTIER_ENTRIES,
                PolymorphicSpineCache.DEFAULT_MAX_SHAPES,
                null,
                spineCompiler
        );
    }

    public IncrementalMacroLine(
            Grammar<S, T> grammar,
            StringTemplateParser.ParsedTemplate template,
            int maxFrontierEntries,
            int maxShapes
    ) {
        this(grammar, template, maxFrontierEntries, maxShapes, null, null);
    }

    public IncrementalMacroLine(
            Grammar<S, T> grammar,
            StringTemplateParser.ParsedTemplate template,
            int maxFrontierEntries,
            int maxShapes,
            CompiledSpine.ResultReconstructor<S, T> reconstructor
    ) {
        this(grammar, template, maxFrontierEntries, maxShapes, reconstructor, null);
    }

    public IncrementalMacroLine(
            Grammar<S, T> grammar,
            StringTemplateParser.ParsedTemplate template,
            int maxFrontierEntries,
            int maxShapes,
            CompiledSpine.ResultReconstructor<S, T> reconstructor,
            SpineCompiler<S, T> spineCompiler
    ) {
        this(
                grammar,
                template,
                maxFrontierEntries,
                maxShapes,
                PolymorphicSpineCache.DEFAULT_PROMOTION_THRESHOLD,
                reconstructor,
                spineCompiler
        );
    }

    public IncrementalMacroLine(
            Grammar<S, T> grammar,
            StringTemplateParser.ParsedTemplate template,
            int maxFrontierEntries,
            int maxShapes,
            int promotionThreshold,
            CompiledSpine.ResultReconstructor<S, T> reconstructor,
            SpineCompiler<S, T> spineCompiler
    ) {
        this.grammar = Objects.requireNonNull(grammar, "grammar");
        this.template = Objects.requireNonNull(template, "template");
        this.editBuilder = new TemplateEditBuilder(template);
        this.scratchExpansion = editBuilder.newScratch();
        this.lastValues = new String[template.variables().size()];
        this.spineCache = new PolymorphicSpineCache<>(
                template.segments().size(),
                maxShapes,
                maxFrontierEntries,
                promotionThreshold
        );
        this.reconstructor = reconstructor;
        this.spineCompiler = spineCompiler;
        this.discoveryTracesRemaining = Math.max(INITIAL_DISCOVERY_TRACES, promotionThreshold + 2);
        this.asmDeoptDiscoveryBudget = Math.max(8, maxShapes * Math.max(4, promotionThreshold + 1));
    }

    /** Convenience overload resolving macro variables from a {@link Map}. */
    public MacroParseOutcome<T> evaluate(Map<String, String> values, Function<String, S> inputFactory) {
        Objects.requireNonNull(values, "values");
        return evaluate(values::get, inputFactory);
    }

    /**
     * Expands the macro template using {@code valueResolver} and parses it via {@code inputFactory}
     * selecting the optimal sound execution tier.
     */
    public synchronized MacroParseOutcome<T> evaluate(
            Function<String, String> valueResolver,
            Function<String, S> inputFactory
    ) {
        Objects.requireNonNull(valueResolver, "valueResolver");
        Objects.requireNonNull(inputFactory, "inputFactory");

        TemplateEditBuilder.ScratchExpansion scratch = this.scratchExpansion;

        if (!hasLastValues) {
            if (!editBuilder.expandInitialInto(scratch, valueResolver)) {
                missingVariableFailures++;
                return MacroParseOutcome.missingVariable(ExecutionTier.INITIAL_FULL_PARSE);
            }
            return runInitialParse(scratch, inputFactory);
        }

        if (!editBuilder.expandIncrementalInto(scratch, lastValues, lastExpandedText, valueResolver)) {
            missingVariableFailures++;
            return MacroParseOutcome.missingVariable(ExecutionTier.INITIAL_FULL_PARSE);
        }

        if (scratch.identicalToPrevious() || scratch.expandedText().equals(lastExpandedText)) {
            if (!scratch.identicalToPrevious()) {
                String[] resolved = scratch.resolvedValues();
                if (resolved.length > 0) {
                    System.arraycopy(resolved, 0, this.lastValues, 0, resolved.length);
                }
            }
            exactCacheHits++;
            return new MacroParseOutcome<>(
                    lastValue,
                    lastExpandedText,
                    lastSucceeded,
                    ExecutionTier.EXACT_CACHE_HIT,
                    MacroParseOutcome.ZERO_STATS
            );
        }

        // Tier 3: Compiled ASM Spine fast path (zero MemoTable overhead)
        boolean asmDeopted = false;
        if (spineCache.hasAsmCompiledSpines()) {
            MacroParseOutcome<T> asmOutcome = tryAsmCompiledSpines(scratch, inputFactory);
            if (asmOutcome != null) {
                return asmOutcome;
            }
            asmDeopted = true;
        }

        int varCount = scratch.varCount();
        int changedSlots = scratch.changedSlotCount();
        TemplateInvariantFrontier frontier = spineCache.unifiedFrontier();

        // Hybrid Tier Selection:
        // - If ALL variable slots changed (or previous MemoTable was bypassed by Tier 3 / reconstructor)
        //   and we have a Tier 2 invariant frontier or compiled spine reconstructor -> Tier 2 fast path.
        // - If SOME variable slots stayed unchanged and activeMemoTable is available -> Tier 1
        //   ping-pong shiftInto to reuse BOTH unchanged variable subtrees AND static segments.
        boolean hasTier2Capability = !frontier.isEmpty() || (reconstructor != null && lastMatchedSpine != null);
        boolean useTier2 = hasTier2Capability && (changedSlots == varCount || activeMemoTable == null);
        if (useTier2) {
            return runFrontierFastPath(scratch, inputFactory, asmDeopted);
        }
        if (activeMemoTable != null) {
            return runIncrementalShift(scratch, inputFactory, asmDeopted);
        }
        return runInitialParse(scratch, inputFactory);
    }

    private MacroParseOutcome<T> tryAsmCompiledSpines(
            TemplateEditBuilder.ScratchExpansion scratch,
            Function<String, S> inputFactory
    ) {
        List<CompiledSpine<S, T>> compiled = spineCache.rawAsmCompiledSpines();
        int count = compiled.size();
        if (count == 0) {
            return null;
        }

        String expandedText = scratch.expandedText();
        S input = Objects.requireNonNull(inputFactory.apply(expandedText), "inputFactory returned null");
        int[] segStarts = scratch.segStarts();
        int[] varStarts = scratch.varStarts();
        int[] varEnds = scratch.varEnds();

        CompiledSpine<S, T> preferred = this.lastMatchedSpine;
        if (preferred != null && preferred.hasAsmExecutor()) {
            reusableState.resetUnmemoized(input);
            T value = preferred.asmExecutor().execute(input, segStarts, varStarts, varEnds, reusableState);
            if (value != null) {
                spineCache.recordDirectHit(preferred);
                recordLastState(scratch, value, true, null);
                asmSpineHits++;
                return new MacroParseOutcome<>(
                        value,
                        expandedText,
                        true,
                        ExecutionTier.ASM_COMPILED_SPINE,
                        MacroParseOutcome.ZERO_STATS
                );
            }
            spineCache.recordDeopt(preferred);
        }

        for (int i = 0; i < count; i++) {
            CompiledSpine<S, T> candidate = compiled.get(i);
            if (candidate == preferred) {
                continue;
            }
            input.setCursor(0);
            reusableState.resetUnmemoized(input);
            T value = candidate.asmExecutor().execute(input, segStarts, varStarts, varEnds, reusableState);
            if (value != null) {
                this.lastMatchedSpine = candidate;
                spineCache.recordDirectHit(candidate);
                recordLastState(scratch, value, true, null);
                asmSpineHits++;
                return new MacroParseOutcome<>(
                        value,
                        expandedText,
                        true,
                        ExecutionTier.ASM_COMPILED_SPINE,
                        MacroParseOutcome.ZERO_STATS
                );
            }
            spineCache.recordDeopt(candidate);
        }

        return null;
    }

    private MacroParseOutcome<T> runInitialParse(
            TemplateEditBuilder.ScratchExpansion scratch,
            Function<String, S> inputFactory
    ) {
        String expandedText = scratch.expandedText();
        S input = Objects.requireNonNull(inputFactory.apply(expandedText), "inputFactory returned null");
        int gen = nextGeneration++;
        MemoTable target = selectTargetMemo();
        target.reset(input.rawLength(), gen);

        reusableState.reset(input, target, 0, 0, true);
        T value = grammar.parse(reusableState);
        boolean succeeded = value != null;
        ParseStats stats = reusableState.stats();
        DerivationNode trace = reusableState.trace();

        TemplateEditBuilder.ExpansionResult expSnapshot = scratch.toImmutableResult();
        PolymorphicSpineCache.ObservationResult<S, T> obs = spineCache.observeTrace(
                trace,
                target,
                expSnapshot,
                stats,
                succeeded,
                false
        );
        maybeCompileSpine(obs.compiledSpine(), trace, target, expSnapshot);
        if (obs.compiledSpine() != null) {
            lastMatchedSpine = obs.compiledSpine();
        }
        if (discoveryTracesRemaining > 0) {
            discoveryTracesRemaining--;
        }

        recordLastState(scratch, value, succeeded, target);
        fullInitialParses++;
        if (baselineInitialRuleExecutions == 0) {
            baselineInitialRuleExecutions = stats.ruleExecutions();
        }
        totalRuleExecutions += stats.ruleExecutions();
        totalCrossEditReuseHits += stats.crossEditReuseHits();

        return new MacroParseOutcome<>(
                value,
                expandedText,
                succeeded,
                ExecutionTier.INITIAL_FULL_PARSE,
                stats
        );
    }

    private MacroParseOutcome<T> runFrontierFastPath(
            TemplateEditBuilder.ScratchExpansion scratch,
            Function<String, S> inputFactory,
            boolean asmDeopted
    ) {
        String expandedText = scratch.expandedText();

        // Optional legacy direct leaf-rule + residual reconstructor fast path
        if (reconstructor != null && lastMatchedSpine != null) {
            S directInput = Objects.requireNonNull(inputFactory.apply(expandedText), "inputFactory returned null");
            T reconstructed = reconstructor.tryReconstruct(
                    lastMatchedSpine,
                    scratch.toImmutableResult(),
                    grammar,
                    directInput
            );
            if (reconstructed != null) {
                spineCache.recordDirectHit(lastMatchedSpine);
                recordLastState(scratch, reconstructed, true, null);
                frontierSeededParses++;
                return new MacroParseOutcome<>(
                        reconstructed,
                        expandedText,
                        true,
                        ExecutionTier.FRONTIER_SPINE_FAST_PATH,
                        MacroParseOutcome.ZERO_STATS
                );
            }
            spineCache.recordDeopt(lastMatchedSpine);
        }

        TemplateInvariantFrontier frontier = spineCache.unifiedFrontier();
        S input = Objects.requireNonNull(inputFactory.apply(expandedText), "inputFactory returned null");
        if (nextGeneration < 1) {
            nextGeneration = 1;
        }
        int gen = nextGeneration++;
        MemoTable target = selectTargetMemo();
        frontier.seedInto(target, scratch.segStarts(), input.rawLength(), gen);

        boolean shouldTrace = discoveryTracesRemaining > 0;
        reusableState.reset(input, target, target.size(), 0, shouldTrace);
        T value = grammar.parse(reusableState);
        boolean succeeded = value != null;
        ParseStats stats = reusableState.stats();

        if (shouldTrace && reusableState.trace() != null) {
            DerivationNode trace = reusableState.trace();
            TemplateEditBuilder.ExpansionResult expSnapshot = scratch.toImmutableResult();
            PolymorphicSpineCache.ObservationResult<S, T> obs = spineCache.observeTrace(
                    trace,
                    target,
                    expSnapshot,
                    stats,
                    succeeded,
                    true
            );
            maybeCompileSpine(obs.compiledSpine(), trace, target, expSnapshot);
            if (obs.compiledSpine() != null) {
                lastMatchedSpine = obs.compiledSpine();
            }
            if (obs.frontierGrew() || obs.newlyPromoted()) {
                discoveryTracesRemaining = Math.max(discoveryTracesRemaining, 1);
            } else {
                discoveryTracesRemaining--;
            }
        } else {
            boolean matched = spineCache.recordUntracedFastHit(stats, succeeded);
            if (!matched && canLearnMore()) {
                discoveryTracesRemaining = 2;
            } else if (asmDeopted
                    && succeeded
                    && spineCache.compiledShapeCount() < spineCache.maxShapes()
                    && asmDeoptDiscoveryBudget > 0) {
                asmDeoptDiscoveryBudget--;
                discoveryTracesRemaining = Math.max(discoveryTracesRemaining, 2);
            }
        }

        recordLastState(scratch, value, succeeded, target);
        frontierSeededParses++;
        totalRuleExecutions += stats.ruleExecutions();
        totalCrossEditReuseHits += stats.crossEditReuseHits();

        return new MacroParseOutcome<>(
                value,
                expandedText,
                succeeded,
                ExecutionTier.FRONTIER_SPINE_FAST_PATH,
                stats
        );
    }

    private MacroParseOutcome<T> runIncrementalShift(
            TemplateEditBuilder.ScratchExpansion scratch,
            Function<String, S> inputFactory,
            boolean asmDeopted
    ) {
        String expandedText = scratch.expandedText();
        S input = Objects.requireNonNull(inputFactory.apply(expandedText), "inputFactory returned null");
        MemoTable target = selectTargetMemo();
        long packed = activeMemoTable.shiftInto(
                scratch.editOldStarts(),
                scratch.editOldEnds(),
                scratch.editDeltas(),
                scratch.editCount(),
                input.rawLength(),
                target
        );
        int shiftedEntries = (int) (packed >>> 32);
        int invalidatedEntries = (int) packed;
        int extraSeeded = spineCache.unifiedFrontier().seedMissingInto(target, scratch.segStarts());
        nextGeneration = Math.max(nextGeneration, target.generation() + 1);

        boolean shouldTrace = discoveryTracesRemaining > 0;
        reusableState.reset(input, target, shiftedEntries + extraSeeded, invalidatedEntries, shouldTrace);
        T value = grammar.parse(reusableState);
        boolean succeeded = value != null;
        ParseStats stats = reusableState.stats();

        if (shouldTrace && reusableState.trace() != null) {
            DerivationNode trace = reusableState.trace();
            TemplateEditBuilder.ExpansionResult expSnapshot = scratch.toImmutableResult();
            PolymorphicSpineCache.ObservationResult<S, T> obs = spineCache.observeTrace(
                    trace,
                    target,
                    expSnapshot,
                    stats,
                    succeeded,
                    false
            );
            maybeCompileSpine(obs.compiledSpine(), trace, target, expSnapshot);
            if (obs.compiledSpine() != null) {
                lastMatchedSpine = obs.compiledSpine();
            }
            if (obs.frontierGrew() || obs.newlyPromoted()) {
                discoveryTracesRemaining = Math.max(discoveryTracesRemaining, 1);
            } else {
                discoveryTracesRemaining--;
            }
        } else if (asmDeopted
                && succeeded
                && spineCache.compiledShapeCount() < spineCache.maxShapes()
                && asmDeoptDiscoveryBudget > 0) {
            asmDeoptDiscoveryBudget--;
            discoveryTracesRemaining = Math.max(discoveryTracesRemaining, 2);
        }

        recordLastState(scratch, value, succeeded, target);
        incrementalShiftParses++;
        totalRuleExecutions += stats.ruleExecutions();
        totalCrossEditReuseHits += stats.crossEditReuseHits();

        return new MacroParseOutcome<>(
                value,
                expandedText,
                succeeded,
                ExecutionTier.INCREMENTAL_EDIT_SHIFT,
                stats
        );
    }

    private void maybeCompileSpine(
            CompiledSpine<S, T> spine,
            DerivationNode trace,
            MemoTable memoTable,
            TemplateEditBuilder.ExpansionResult expansion
    ) {
        if (spineCompiler == null || spine == null || spine.compilationAttempted()) {
            return;
        }
        if (!spine.succeeded() || trace == null) {
            spineCache.attachAsmExecutor(spine, null);
            return;
        }
        CompiledSpineExecutor<S, T> compiled = spineCompiler.compile(grammar, trace, memoTable, expansion);
        spineCache.attachAsmExecutor(spine, compiled);
    }

    private MemoTable selectTargetMemo() {
        return (activeMemoTable == memoA) ? memoB : memoA;
    }

    private boolean canLearnMore() {
        return spineCache.unifiedFrontier().size() < spineCache.maxFrontierEntries()
                || spineCache.compiledShapeCount() < spineCache.maxShapes();
    }

    private void recordLastState(
            TemplateEditBuilder.ScratchExpansion scratch,
            T value,
            boolean succeeded,
            MemoTable memoTable
    ) {
        String[] resolved = scratch.resolvedValues();
        if (resolved.length > 0) {
            System.arraycopy(resolved, 0, this.lastValues, 0, resolved.length);
        }
        this.hasLastValues = true;
        this.lastExpandedText = scratch.expandedText();
        this.lastValue = value;
        this.lastSucceeded = succeeded;
        this.activeMemoTable = memoTable;
    }

    public Grammar<S, T> grammar() {
        return grammar;
    }

    public StringTemplateParser.ParsedTemplate template() {
        return template;
    }

    public TemplateInvariantFrontier invariantFrontier() {
        return spineCache.unifiedFrontier();
    }

    public PolymorphicSpineCache<S, T> spineCache() {
        return spineCache;
    }

    public SpineCompiler<S, T> spineCompiler() {
        return spineCompiler;
    }

    public synchronized MacroLineStats stats() {
        return new MacroLineStats(
                exactCacheHits,
                asmSpineHits,
                frontierSeededParses,
                incrementalShiftParses,
                fullInitialParses,
                missingVariableFailures,
                spineCache.spineHits(),
                spineCache.spineDeopts(),
                spineCache.compiledShapeCount(),
                spineCache.unifiedFrontier().size(),
                totalRuleExecutions,
                totalCrossEditReuseHits,
                baselineInitialRuleExecutions
        );
    }

    /** Clears all cached parse state, memo tables, and accumulated frontier/spine caches. */
    public synchronized void reset() {
        Arrays.fill(lastValues, null);
        hasLastValues = false;
        lastExpandedText = null;
        lastValue = null;
        lastSucceeded = false;
        activeMemoTable = null;
        memoA.reset(0, 0);
        memoB.reset(0, 0);
        lastMatchedSpine = null;
        nextGeneration = 0;
        discoveryTracesRemaining = Math.max(INITIAL_DISCOVERY_TRACES, spineCache.promotionThreshold() + 2);
        asmDeoptDiscoveryBudget = Math.max(8, spineCache.maxShapes() * Math.max(4, spineCache.promotionThreshold() + 1));
        exactCacheHits = 0;
        asmSpineHits = 0;
        frontierSeededParses = 0;
        incrementalShiftParses = 0;
        fullInitialParses = 0;
        missingVariableFailures = 0;
        totalRuleExecutions = 0;
        totalCrossEditReuseHits = 0;
        baselineInitialRuleExecutions = 0;
        spineCache.reset();
    }
}
