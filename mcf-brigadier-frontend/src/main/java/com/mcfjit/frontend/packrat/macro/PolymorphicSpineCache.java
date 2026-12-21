package com.mcfjit.frontend.packrat.macro;

import com.mcfjit.frontend.packrat.core.DerivationNode;
import com.mcfjit.frontend.packrat.core.MemoTable;
import com.mcfjit.frontend.packrat.core.ParseStats;
import com.mcfjit.frontend.packrat.core.TrackedInput;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Bounded polymorphic spine cache and zero-conflict unified {@link TemplateInvariantFrontier}
 * accumulator for a single macro line.
 * <p>
 * Maintains:
 * <ul>
 *   <li>A single bounded union {@link TemplateInvariantFrontier} (capped at
 *       {@code maxFrontierEntries}, default {@value #DEFAULT_MAX_FRONTIER_ENTRIES}) accumulating
 *       unconditionally sound invariant entries across ALL observed syntactic shapes (e.g.
 *       {@code $tp @s $(dest)} alternating between {@code Entity} and {@code Vec3}, or
 *       {@code $scoreboard players $(op) ...} alternating between {@code set}/{@code add}/{@code remove}).</li>
 *   <li>Up to {@code maxShapes} (default {@value #DEFAULT_MAX_SHAPES}) promoted
 *       {@link CompiledSpine} entries, promoted once a structural {@code spineFingerprint} has
 *       been observed {@code >= promotionThreshold} times (default {@value #DEFAULT_PROMOTION_THRESHOLD}).</li>
 *   <li>An indexed list of Tier 3 ASM-compiled {@link CompiledSpine}s for zero-allocation hot-path
 *       dispatch without iterator creation.</li>
 * </ul>
 * Even when a macro line goes megamorphic ({@code > maxShapes} distinct shapes), the unified
 * {@link TemplateInvariantFrontier} remains unconditionally sound and strictly O(1)-bounded.
 *
 * @param <S> tracked input stream type
 * @param <T> root AST / value type
 */
public final class PolymorphicSpineCache<S extends TrackedInput, T> {

    public static final int DEFAULT_MAX_SHAPES = 8;
    public static final int DEFAULT_MAX_FRONTIER_ENTRIES = TemplateInvariantFrontier.DEFAULT_MAX_ENTRIES;
    public static final int DEFAULT_PROMOTION_THRESHOLD = 2;

    /** Result of observing a traced parse against this cache. */
    public record ObservationResult<S extends TrackedInput, T>(
            long spineFingerprint,
            CompiledSpine<S, T> compiledSpine,
            boolean newlyPromoted,
            boolean frontierGrew
    ) {}

    private final int maxShapes;
    private final int maxFrontierEntries;
    private final int promotionThreshold;
    private final int segmentCount;
    private final int maxCandidates;

    private TemplateInvariantFrontier unifiedFrontier;
    private final Map<Long, CompiledSpine<S, T>> spinesByFingerprint = new LinkedHashMap<>();
    private final ArrayList<CompiledSpine<S, T>> spinesList = new ArrayList<>();
    private final ArrayList<CompiledSpine<S, T>> asmCompiledSpines = new ArrayList<>();
    private final Map<Long, Integer> candidateCounts = new LinkedHashMap<>();

    private long spineHits = 0;
    private long spineDeopts = 0;

    public PolymorphicSpineCache(int segmentCount) {
        this(segmentCount, DEFAULT_MAX_SHAPES, DEFAULT_MAX_FRONTIER_ENTRIES, DEFAULT_PROMOTION_THRESHOLD);
    }

    public PolymorphicSpineCache(int segmentCount, int maxShapes, int maxFrontierEntries) {
        this(segmentCount, maxShapes, maxFrontierEntries, DEFAULT_PROMOTION_THRESHOLD);
    }

    public PolymorphicSpineCache(
            int segmentCount,
            int maxShapes,
            int maxFrontierEntries,
            int promotionThreshold
    ) {
        if (segmentCount <= 0) {
            throw new IllegalArgumentException("segmentCount must be >= 1, got " + segmentCount);
        }
        if (maxShapes <= 0) {
            throw new IllegalArgumentException("maxShapes must be >= 1, got " + maxShapes);
        }
        if (maxFrontierEntries <= 0) {
            throw new IllegalArgumentException("maxFrontierEntries must be >= 1, got " + maxFrontierEntries);
        }
        if (promotionThreshold <= 0) {
            throw new IllegalArgumentException("promotionThreshold must be >= 1, got " + promotionThreshold);
        }
        this.segmentCount = segmentCount;
        this.maxShapes = maxShapes;
        this.maxFrontierEntries = maxFrontierEntries;
        this.promotionThreshold = promotionThreshold;
        this.maxCandidates = Math.max(16, maxShapes * 4);
        this.unifiedFrontier = TemplateInvariantFrontier.empty(segmentCount);
    }

    /**
     * Extracts and union-merges invariant frontier entries from a traced parse, updates structural
     * spine observations, and promotes hot shapes to {@link CompiledSpine}.
     */
    public ObservationResult<S, T> observeTrace(
            DerivationNode trace,
            MemoTable memoTable,
            TemplateEditBuilder.ExpansionResult expansion,
            ParseStats stats,
            boolean succeeded,
            boolean updateExpectedTier2Stats
    ) {
        Objects.requireNonNull(memoTable, "memoTable");
        Objects.requireNonNull(expansion, "expansion");
        Objects.requireNonNull(stats, "stats");

        TemplateInvariantFrontier observed = TemplateInvariantFrontier.extract(
                trace,
                memoTable,
                expansion,
                maxFrontierEntries
        );
        TemplateInvariantFrontier merged = unifiedFrontier.merge(observed, maxFrontierEntries);
        boolean frontierGrew = (merged != unifiedFrontier);
        if (frontierGrew) {
            unifiedFrontier = merged;
            for (int i = 0, n = spinesList.size(); i < n; i++) {
                spinesList.get(i).updateFrontier(unifiedFrontier);
            }
        }

        CompiledSpine.SpineSummary summary = CompiledSpine.analyzeTrace(trace, memoTable, expansion);
        long fingerprint = summary.fingerprint();

        CompiledSpine<S, T> existing = spinesByFingerprint.get(fingerprint);
        if (existing != null) {
            existing.recordHit();
            if (updateExpectedTier2Stats) {
                existing.updateObservedStats(stats);
            }
            spineHits++;
            return new ObservationResult<>(fingerprint, existing, false, frontierGrew);
        }

        int count = candidateCounts.getOrDefault(fingerprint, 0) + 1;
        if (count >= promotionThreshold) {
            candidateCounts.remove(fingerprint);
            if (spinesByFingerprint.size() < maxShapes) {
                CompiledSpine<S, T> promoted = new CompiledSpine<>(
                        fingerprint,
                        expansion.varCount(),
                        summary.spineRuleIds(),
                        unifiedFrontier,
                        stats.ruleExecutions(),
                        stats.crossEditReuseHits(),
                        succeeded
                );
                promoted.recordHit();
                spinesByFingerprint.put(fingerprint, promoted);
                spinesList.add(promoted);
                spineHits++;
                return new ObservationResult<>(fingerprint, promoted, true, frontierGrew);
            }
            return new ObservationResult<>(fingerprint, null, false, frontierGrew);
        }

        if (candidateCounts.size() >= maxCandidates && !candidateCounts.containsKey(fingerprint)) {
            Long oldest = candidateCounts.keySet().iterator().next();
            candidateCounts.remove(oldest);
        }
        candidateCounts.put(fingerprint, count);
        return new ObservationResult<>(fingerprint, null, false, frontierGrew);
    }

    /**
     * Records the Tier 3 compilation outcome for {@code spine} and indexes it for zero-allocation
     * dispatch when {@code executor != null}.
     */
    void attachAsmExecutor(CompiledSpine<S, T> spine, CompiledSpineExecutor<S, T> executor) {
        Objects.requireNonNull(spine, "spine");
        spine.markCompilationResult(executor);
        if (executor != null && !asmCompiledSpines.contains(spine)) {
            asmCompiledSpines.add(spine);
        }
    }

    boolean hasAsmCompiledSpines() {
        return !asmCompiledSpines.isEmpty();
    }

    List<CompiledSpine<S, T>> rawAsmCompiledSpines() {
        return asmCompiledSpines;
    }

    public int asmCompiledShapeCount() {
        return asmCompiledSpines.size();
    }

    public List<CompiledSpine<S, T>> asmCompiledSpines() {
        return Collections.unmodifiableList(asmCompiledSpines);
    }

    /**
     * Checks whether an untraced Tier 2 frontier-seeded parse matches a previously compiled spine's
     * execution signature. Returns {@code true} and records a spine hit if matched, or {@code false}
     * to signal that discovery tracing should be re-armed for a potentially new shape.
     */
    public boolean recordUntracedFastHit(ParseStats stats, boolean succeeded) {
        Objects.requireNonNull(stats, "stats");
        for (int i = 0, n = spinesList.size(); i < n; i++) {
            CompiledSpine<S, T> spine = spinesList.get(i);
            if (spine.matchesUntracedStats(stats, succeeded)) {
                spine.recordHit();
                spineHits++;
                return true;
            }
        }
        return false;
    }

    /** Records a reconstructor or compiled-spine fallback/deoptimization for {@code spine}. */
    public void recordDeopt(CompiledSpine<S, T> spine) {
        if (spine != null) {
            spine.recordDeopt();
        }
        spineDeopts++;
    }

    /** Records a successful fast-path hit (via Tier 3 {@link CompiledSpineExecutor} or reconstructor). */
    public void recordDirectHit(CompiledSpine<S, T> spine) {
        if (spine != null) {
            spine.recordHit();
        }
        spineHits++;
    }

    public TemplateInvariantFrontier unifiedFrontier() {
        return unifiedFrontier;
    }

    public int maxShapes() {
        return maxShapes;
    }

    public int maxFrontierEntries() {
        return maxFrontierEntries;
    }

    public int promotionThreshold() {
        return promotionThreshold;
    }

    public int compiledShapeCount() {
        return spinesByFingerprint.size();
    }

    public CompiledSpine<S, T> findByFingerprint(long fingerprint) {
        return spinesByFingerprint.get(fingerprint);
    }

    public Collection<CompiledSpine<S, T>> compiledSpines() {
        return Collections.unmodifiableList(spinesList);
    }

    public long spineHits() {
        return spineHits;
    }

    public long spineDeopts() {
        return spineDeopts;
    }

    public void reset() {
        unifiedFrontier = TemplateInvariantFrontier.empty(segmentCount);
        spinesByFingerprint.clear();
        spinesList.clear();
        asmCompiledSpines.clear();
        candidateCounts.clear();
        spineHits = 0;
        spineDeopts = 0;
    }
}
