package com.mcfjit.frontend.packrat.macro;

import com.mcfjit.frontend.packrat.core.DerivationNode;
import com.mcfjit.frontend.packrat.core.Grammar;
import com.mcfjit.frontend.packrat.core.IncrementalParseState;
import com.mcfjit.frontend.packrat.core.MemoTable;
import com.mcfjit.frontend.packrat.core.ParseStats;
import com.mcfjit.frontend.packrat.core.TrackedInput;
import com.mcfjit.frontend.template.StringTemplateParser;

import java.util.Arrays;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;

/**
 * Universal zero-allocation tiered incremental Packrat macro evaluator with an unconditionally
 * sound {@link TemplateInvariantFrontier} and {@link PolymorphicSpineCache}, completely generic
 * over any {@link Grammar}{@code <S, T>} where {@code S extends TrackedInput}.
 * <p>
 * Execution tiers:
 * <ol>
 *   <li>{@link ExecutionTier#EXACT_CACHE_HIT}: identical variable values (or expanded text) as
 *       the previous call -> O(k) fast return with 0 rule executions and 0 allocations.</li>
 *   <li>{@link ExecutionTier#FRONTIER_SPINE_FAST_PATH} (Tier 2): when ALL variable slots changed
 *       and an invariant frontier is available -> zero-allocation O(frontier) seeding into a
 *       reusable {@link MemoTable}.</li>
 *   <li>{@link ExecutionTier#INCREMENTAL_EDIT_SHIFT} (Tier 1): when only SOME variable slots
 *       changed -> zero-allocation ping-pong {@link MemoTable#shiftInto} reusing both static
 *       template segments AND unchanged variable subtrees (plus any missing union frontier entries).</li>
 *   <li>{@link ExecutionTier#INITIAL_FULL_PARSE} (Tier 0): cold initial parse with derivation
 *       tracing to populate the initial memo table and extract the initial {@link TemplateInvariantFrontier}.</li>
 * </ol>
 * Supports single-parse trace forwarding via {@link TraceSink} so Tier-4 fusion compiles hot shapes
 * from the EXACT same Packrat pass without paying a second parse!
 *
 * @param <S> tracked input stream type
 * @param <T> root AST / value type
 */
public final class IncrementalMacroLine<S extends TrackedInput, T> {

    /** Callback receiving the traced derivation, live {@link MemoTable}, and expansion of a single parse pass. */
    @FunctionalInterface
    public interface TraceSink<T> {
        void accept(
                DerivationNode trace,
                MemoTable memoTable,
                TemplateEditBuilder.ExpansionResult expansion,
                T parsedValue
        );
    }

    private static final int INITIAL_DISCOVERY_TRACES = 8;

    private final Grammar<S, T> grammar;
    private final StringTemplateParser.ParsedTemplate template;
    private final TemplateEditBuilder editBuilder;
    private final PolymorphicSpineCache<S, T> spineCache;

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
    private int nextGeneration = 0;
    private int discoveryTracesRemaining = INITIAL_DISCOVERY_TRACES;

    private long exactCacheHits = 0;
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
                PolymorphicSpineCache.DEFAULT_PROMOTION_THRESHOLD
        );
    }

    public IncrementalMacroLine(
            Grammar<S, T> grammar,
            StringTemplateParser.ParsedTemplate template,
            int maxFrontierEntries,
            int maxShapes
    ) {
        this(
                grammar,
                template,
                maxFrontierEntries,
                maxShapes,
                PolymorphicSpineCache.DEFAULT_PROMOTION_THRESHOLD
        );
    }

    public IncrementalMacroLine(
            Grammar<S, T> grammar,
            StringTemplateParser.ParsedTemplate template,
            int maxFrontierEntries,
            int maxShapes,
            int promotionThreshold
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
        this.discoveryTracesRemaining = Math.max(INITIAL_DISCOVERY_TRACES, promotionThreshold + 2);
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
    public MacroParseOutcome<T> evaluate(
            Function<String, String> valueResolver,
            Function<String, S> inputFactory
    ) {
        return evaluateWithOptionalTrace(valueResolver, inputFactory, false, null);
    }

    /**
     * Same as {@link #evaluate(Function, Function)}, optionally forcing derivation tracing on the
     * active Packrat pass and forwarding the resulting {@code (trace, memoTable, expansion, value)}
     * to {@code traceSink} so downstream Tier-4 fusion never pays a duplicate parse!
     */
    public synchronized MacroParseOutcome<T> evaluateWithOptionalTrace(
            Function<String, String> valueResolver,
            Function<String, S> inputFactory,
            boolean forceTrace,
            TraceSink<T> traceSink
    ) {
        Objects.requireNonNull(valueResolver, "valueResolver");
        Objects.requireNonNull(inputFactory, "inputFactory");

        TemplateEditBuilder.ScratchExpansion scratch = this.scratchExpansion;

        if (!hasLastValues) {
            if (!editBuilder.expandInitialInto(scratch, valueResolver)) {
                missingVariableFailures++;
                return MacroParseOutcome.missingVariable(ExecutionTier.INITIAL_FULL_PARSE);
            }
            return runInitialParse(scratch, inputFactory, traceSink);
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

        int varCount = scratch.varCount();
        int changedSlots = scratch.changedSlotCount();
        TemplateInvariantFrontier frontier = spineCache.unifiedFrontier();

        // Hybrid Tier Selection:
        // - If ALL variable slots changed (or no active MemoTable) and an invariant frontier exists
        //   -> Tier 2 O(frontier) fast seeding.
        // - If SOME variable slots stayed unchanged and activeMemoTable is available -> Tier 1
        //   ping-pong shiftInto reusing BOTH unchanged variable subtrees AND static segments.
        boolean useTier2 = !frontier.isEmpty() && (changedSlots == varCount || activeMemoTable == null);
        if (useTier2) {
            return runFrontierFastPath(scratch, inputFactory, forceTrace, traceSink);
        }
        if (activeMemoTable != null) {
            return runIncrementalShift(scratch, inputFactory, forceTrace, traceSink);
        }
        return runInitialParse(scratch, inputFactory, traceSink);
    }

    private MacroParseOutcome<T> runInitialParse(
            TemplateEditBuilder.ScratchExpansion scratch,
            Function<String, S> inputFactory,
            TraceSink<T> traceSink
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
        spineCache.observeTrace(trace, target, expSnapshot, stats, succeeded, false);
        if (traceSink != null && succeeded && trace != null) {
            traceSink.accept(trace, target, expSnapshot, value);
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
            boolean forceTrace,
            TraceSink<T> traceSink
    ) {
        String expandedText = scratch.expandedText();
        TemplateInvariantFrontier frontier = spineCache.unifiedFrontier();
        S input = Objects.requireNonNull(inputFactory.apply(expandedText), "inputFactory returned null");
        if (nextGeneration < 1) {
            nextGeneration = 1;
        }
        int gen = nextGeneration++;
        MemoTable target = selectTargetMemo();
        frontier.seedInto(target, scratch.segStarts(), input.rawLength(), gen);

        boolean shouldTrace = forceTrace || discoveryTracesRemaining > 0;
        reusableState.reset(input, target, target.size(), 0, shouldTrace, forceTrace && traceSink != null);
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
            if (traceSink != null && succeeded) {
                traceSink.accept(trace, target, expSnapshot, value);
            }
            if (obs.frontierGrew() || obs.newlyPromoted()) {
                discoveryTracesRemaining = Math.max(discoveryTracesRemaining, 1);
            } else if (discoveryTracesRemaining > 0) {
                discoveryTracesRemaining--;
            }
        } else {
            boolean matched = spineCache.recordUntracedFastHit(stats, succeeded);
            if (!matched && canLearnMore()) {
                discoveryTracesRemaining = 2;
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
            boolean forceTrace,
            TraceSink<T> traceSink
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

        boolean shouldTrace = forceTrace || discoveryTracesRemaining > 0;
        reusableState.reset(input, target, shiftedEntries + extraSeeded, invalidatedEntries,
                shouldTrace, forceTrace && traceSink != null);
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
            if (traceSink != null && succeeded) {
                traceSink.accept(trace, target, expSnapshot, value);
            }
            if (obs.frontierGrew() || obs.newlyPromoted()) {
                discoveryTracesRemaining = Math.max(discoveryTracesRemaining, 1);
            } else if (discoveryTracesRemaining > 0) {
                discoveryTracesRemaining--;
            }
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

    public Grammar<S, T> grammar() { return grammar; }
    public StringTemplateParser.ParsedTemplate template() { return template; }
    public TemplateInvariantFrontier invariantFrontier() { return spineCache.unifiedFrontier(); }
    public PolymorphicSpineCache<S, T> spineCache() { return spineCache; }

    public synchronized MacroLineStats stats() {
        return new MacroLineStats(
                exactCacheHits,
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
        nextGeneration = 0;
        discoveryTracesRemaining = Math.max(INITIAL_DISCOVERY_TRACES, spineCache.promotionThreshold() + 2);
        exactCacheHits = 0;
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
