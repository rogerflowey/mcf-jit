package com.mcfjit.frontend.packrat.macro;

import com.mcfjit.frontend.packrat.core.DerivationNode;
import com.mcfjit.frontend.packrat.core.Grammar;
import com.mcfjit.frontend.packrat.core.IncrementalParseState;
import com.mcfjit.frontend.packrat.core.MemoEntry;
import com.mcfjit.frontend.packrat.core.MemoTable;
import com.mcfjit.frontend.packrat.core.ParseResult;
import com.mcfjit.frontend.packrat.core.ParseStats;
import com.mcfjit.frontend.packrat.core.TrackedInput;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Tier 2 / Tier 3 compiled polymorphic spine shape for a macro line.
 * <p>
 * Pairs a length-independent 64-bit structural {@link #spineFingerprint()} (covering the exact
 * sequence of hole-covering {@link com.mcfjit.frontend.packrat.core.NamedRule} IDs and frozen
 * invariant frontier nodes) with the unconditionally sound {@link TemplateInvariantFrontier} for
 * O(frontier) seeding, plus an optional Tier 3 {@link CompiledSpineExecutor} produced by a
 * {@link SpineCompiler}.
 *
 * @param <S> tracked input stream type
 * @param <T> root AST / value type
 */
public final class CompiledSpine<S extends TrackedInput, T> {

    /**
     * Optional fast-path reconstructor hook for specialized grammars that can directly evaluate
     * variable-slot leaf rules and assemble a residual result. Returning {@code null} triggers
     * a clean, sound fallback (deopt) to frontier-seeded Packrat evaluation.
     */
    @FunctionalInterface
    public interface ResultReconstructor<S extends TrackedInput, T> {
        T tryReconstruct(
                CompiledSpine<S, T> spine,
                TemplateEditBuilder.ExpansionResult expansion,
                Grammar<S, T> grammar,
                S input
        );
    }

    /** Structural fingerprint and ordered hole-covering rule IDs extracted from a traced parse. */
    public record SpineSummary(long fingerprint, List<Integer> spineRuleIds) {
        public SpineSummary {
            spineRuleIds = List.copyOf(Objects.requireNonNull(spineRuleIds, "spineRuleIds"));
        }
    }

    private static final long FNV_OFFSET_BASIS = 0xcbf29ce484222325L;
    private static final long FNV_PRIME = 0x100000001b3L;

    private final long spineFingerprint;
    private final int expectedVarCount;
    private final List<Integer> spineRuleIds;
    private TemplateInvariantFrontier frontier;
    private int expectedRuleExecutions;
    private int expectedFrontierHits;
    private final boolean succeeded;
    private CompiledSpineExecutor<S, T> asmExecutor;
    private boolean compilationAttempted;
    private long hitCount;
    private long deoptCount;

    public CompiledSpine(
            long spineFingerprint,
            int expectedVarCount,
            List<Integer> spineRuleIds,
            TemplateInvariantFrontier frontier,
            int expectedRuleExecutions,
            int expectedFrontierHits,
            boolean succeeded
    ) {
        if (expectedVarCount < 0) {
            throw new IllegalArgumentException("expectedVarCount must be >= 0, got " + expectedVarCount);
        }
        this.spineFingerprint = spineFingerprint;
        this.expectedVarCount = expectedVarCount;
        this.spineRuleIds = List.copyOf(Objects.requireNonNull(spineRuleIds, "spineRuleIds"));
        this.frontier = Objects.requireNonNull(frontier, "frontier");
        this.expectedRuleExecutions = expectedRuleExecutions;
        this.expectedFrontierHits = expectedFrontierHits;
        this.succeeded = succeeded;
    }

    /**
     * Executes a Tier 2 frontier-seeded parse using this spine's {@link TemplateInvariantFrontier}
     * in O({@code frontier.size()}) seeding time.
     */
    public ParseResult<T> parseWithFrontier(
            Grammar<S, T> grammar,
            S input,
            int[] segStarts,
            int generation,
            boolean enableTracing
    ) {
        Objects.requireNonNull(grammar, "grammar");
        Objects.requireNonNull(input, "input");
        MemoTable seeded = frontier.seedTable(segStarts, input.rawLength(), generation);
        IncrementalParseState<S> state = new IncrementalParseState<>(
                input,
                seeded,
                seeded.size(),
                0,
                enableTracing
        );
        int startCursor = state.mark();
        T value = grammar.parse(state);
        int consumed = value != null ? (state.mark() - startCursor) : 0;
        return new ParseResult<>(value, consumed, state.stats(), state.memoTable(), state.trace());
    }

    public long spineFingerprint() {
        return spineFingerprint;
    }

    public int expectedVarCount() {
        return expectedVarCount;
    }

    public List<Integer> spineRuleIds() {
        return spineRuleIds;
    }

    public TemplateInvariantFrontier frontier() {
        return frontier;
    }

    public int expectedRuleExecutions() {
        return expectedRuleExecutions;
    }

    public int expectedFrontierHits() {
        return expectedFrontierHits;
    }

    public boolean succeeded() {
        return succeeded;
    }

    /** Returns the optional Tier 3 compiled executor attached to this spine, or {@code null}. */
    public CompiledSpineExecutor<S, T> asmExecutor() {
        return asmExecutor;
    }

    public boolean hasAsmExecutor() {
        return asmExecutor != null;
    }

    /** Returns {@code true} once Tier 3 compilation has been attempted for this spine shape. */
    public boolean compilationAttempted() {
        return compilationAttempted;
    }

    public long hitCount() {
        return hitCount;
    }

    public long deoptCount() {
        return deoptCount;
    }

    void markCompilationResult(CompiledSpineExecutor<S, T> executor) {
        this.compilationAttempted = true;
        this.asmExecutor = executor;
    }

    void updateFrontier(TemplateInvariantFrontier updatedFrontier) {
        this.frontier = Objects.requireNonNull(updatedFrontier, "updatedFrontier");
    }

    void updateObservedStats(ParseStats stats) {
        this.expectedRuleExecutions = stats.ruleExecutions();
        this.expectedFrontierHits = stats.crossEditReuseHits();
    }

    void recordHit() {
        hitCount++;
    }

    void recordDeopt() {
        deoptCount++;
    }

    boolean matchesUntracedStats(ParseStats stats, boolean parseSucceeded) {
        return this.succeeded == parseSucceeded
                && this.expectedRuleExecutions == stats.ruleExecutions()
                && this.expectedFrontierHits == stats.crossEditReuseHits();
    }

    /**
     * Computes a variable-length-independent 64-bit structural fingerprint and hole-covering rule
     * sequence from a traced derivation tree.
     */
    public static SpineSummary analyzeTrace(
            DerivationNode trace,
            MemoTable memoTable,
            TemplateEditBuilder.ExpansionResult expansion
    ) {
        Objects.requireNonNull(memoTable, "memoTable");
        Objects.requireNonNull(expansion, "expansion");
        if (trace == null) {
            return new SpineSummary(FNV_OFFSET_BASIS, List.of());
        }
        int[] varStarts = expansion.varStarts();
        int[] varEnds = expansion.varEnds();
        int[] segStarts = expansion.segStarts();
        int inputLength = expansion.expandedText().length();

        long[] hash = {FNV_OFFSET_BASIS};
        List<Integer> spineRuleIds = new ArrayList<>();
        walkTrace(trace, memoTable, varStarts, varEnds, segStarts, inputLength, 0, hash, spineRuleIds);
        return new SpineSummary(hash[0], spineRuleIds);
    }

    private static void walkTrace(
            DerivationNode node,
            MemoTable memoTable,
            int[] varStarts,
            int[] varEnds,
            int[] segStarts,
            int inputLength,
            int depth,
            long[] hash,
            List<Integer> spineRuleIds
    ) {
        MemoEntry entry = memoTable.get(node.startPos(), node.ruleId());
        int segIdx = TemplateInvariantFrontier.locateSegment(entry, varStarts, varEnds, segStarts, inputLength);
        if (segIdx >= 0) {
            int localOffset = entry.startPos() - segStarts[segIdx];
            hash[0] = mix(hash[0], 1);
            hash[0] = mix(hash[0], segIdx);
            hash[0] = mix(hash[0], localOffset);
            hash[0] = mix(hash[0], entry.ruleId());
            hash[0] = mix(hash[0], entry.succeeded() ? 1 : 0);
            return;
        }

        int firstVar = -1;
        int lastVar = -1;
        if (entry != null && entry.pure()) {
            int s = entry.startPos();
            int e = entry.examinedLength();
            long x = (long) s + e;
            for (int j = 0; j < varStarts.length; j++) {
                int vs = varStarts[j];
                int ve = varEnds[j];
                boolean touches = (e == 0) ? (s >= vs && s <= ve) : !(x <= vs || s >= ve);
                if (touches) {
                    if (firstVar == -1) {
                        firstVar = j;
                    }
                    lastVar = j;
                }
            }
        }

        spineRuleIds.add(node.ruleId());
        List<DerivationNode> children = node.children();
        hash[0] = mix(hash[0], 2);
        hash[0] = mix(hash[0], node.ruleId());
        hash[0] = mix(hash[0], node.succeeded() ? 1 : 0);
        hash[0] = mix(hash[0], depth);
        hash[0] = mix(hash[0], firstVar);
        hash[0] = mix(hash[0], lastVar);
        hash[0] = mix(hash[0], children.size());

        for (int i = 0, n = children.size(); i < n; i++) {
            walkTrace(
                    children.get(i),
                    memoTable,
                    varStarts,
                    varEnds,
                    segStarts,
                    inputLength,
                    depth + 1,
                    hash,
                    spineRuleIds
            );
        }
    }

    private static long mix(long h, int value) {
        h ^= (value & 0xffffffffL);
        h *= FNV_PRIME;
        return h;
    }
}
