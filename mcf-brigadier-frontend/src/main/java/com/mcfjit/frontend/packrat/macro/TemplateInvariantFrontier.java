package com.mcfjit.frontend.packrat.macro;

import com.mcfjit.frontend.packrat.core.DerivationNode;
import com.mcfjit.frontend.packrat.core.MemoEntry;
import com.mcfjit.frontend.packrat.core.MemoTable;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * Unconditionally sound, guard-free {@link MemoEntry} frontier extracted from static template
 * segments of a {@link com.mcfjit.frontend.template.StringTemplateParser.ParsedTemplate}, backed
 * by flat parallel primitive arrays for zero-allocation O(frontier) seeding into a reusable
 * {@link MemoTable}.
 * <p>
 * <b>Template-Invariance Soundness Theorem</b>:
 * Given a concrete parse on an expansion with variable slots {@code [varStarts[j], varEnds[j])}
 * ({@code 0 <= j < k}) and static segment starts {@code segStarts[0..k]} over input length {@code L}:
 * a pure {@link MemoEntry} at {@code s = startPos} with {@code e = examinedLength} and
 * {@code x = s + e <= L + 1} is <i>Template-Invariant</i> iff for every variable slot {@code j}:
 * <ul>
 *   <li>if {@code e > 0}: {@code x <= varStarts[j] || s >= varEnds[j]};</li>
 *   <li>if {@code e == 0}: {@code s < varStarts[j] || s > varEnds[j]} (strictly interior to a
 *       static segment, matching {@link com.mcfjit.frontend.packrat.core.TextEdit#survives} and
 *       preventing zero-width boundary collisions when any variable shrinks to {@code ""}).</li>
 * </ul>
 * Every such entry belongs to a unique static segment {@code segIdx} ({@code 0 <= segIdx <= k})
 * at fixed {@code localOffset = s - segStarts[segIdx]}. For ANY future runtime assignment of ALL
 * macro variables (arbitrary lengths, empty strings, whitespace, quotes, or injection strings),
 * the characters at {@code [newSegStarts[segIdx] + localOffset, newSegStarts[segIdx] + localOffset + e)}
 * (including EOF distance when {@code segIdx == k} and {@code x == L + 1}) are bit-for-bit identical
 * to those examined when the entry was recorded, and entries from distinct segments strictly preserve
 * ordering ({@code shiftedPos1 < shiftedPos2}) with zero possibility of collision.
 * <p>
 * Because every frozen entry is unconditionally valid for ALL inputs, frontiers discovered across
 * multiple polymorphic shapes may be union-merged via {@link #merge(TemplateInvariantFrontier, int)}
 * with zero guards and zero deoptimization risk.
 */
public final class TemplateInvariantFrontier {

    public static final int DEFAULT_MAX_ENTRIES = 256;

    private static final int[] EMPTY_INTS = new int[0];
    private static final Object[] EMPTY_OBJECTS = new Object[0];

    /**
     * Single frozen pure {@link MemoEntry} anchored to static template segment {@code segIdx}
     * at relative offset {@code localOffset}.
     */
    public record FrozenEntry(int segIdx, int localOffset, MemoEntry entry) {
        public FrozenEntry {
            if (segIdx < 0) {
                throw new IllegalArgumentException("segIdx must be >= 0, got " + segIdx);
            }
            if (localOffset < 0) {
                throw new IllegalArgumentException("localOffset must be >= 0, got " + localOffset);
            }
            Objects.requireNonNull(entry, "entry");
            if (!entry.pure()) {
                throw new IllegalArgumentException("FrozenEntry requires a pure MemoEntry");
            }
        }

        public int ruleId() {
            return entry.ruleId();
        }

        public boolean succeeded() {
            return entry.succeeded();
        }

        public int consumedLength() {
            return entry.consumedLength();
        }

        public int examinedLength() {
            return entry.examinedLength();
        }

        public Object value() {
            return entry.value();
        }
    }

    private record FrontierKey(int segIdx, int localOffset, int ruleId) {}

    private final int segmentCount;
    private final List<FrozenEntry> entries;

    private final int[] segIndices;
    private final int[] localOffsets;
    private final int[] ruleIds;
    private final Object[] values;
    private final int[] consumedLengths;
    private final int[] examinedLengths;

    private TemplateInvariantFrontier(int segmentCount, List<FrozenEntry> entries) {
        if (segmentCount <= 0) {
            throw new IllegalArgumentException("segmentCount must be >= 1, got " + segmentCount);
        }
        this.segmentCount = segmentCount;
        this.entries = entries;

        int n = entries.size();
        if (n == 0) {
            this.segIndices = EMPTY_INTS;
            this.localOffsets = EMPTY_INTS;
            this.ruleIds = EMPTY_INTS;
            this.values = EMPTY_OBJECTS;
            this.consumedLengths = EMPTY_INTS;
            this.examinedLengths = EMPTY_INTS;
        } else {
            this.segIndices = new int[n];
            this.localOffsets = new int[n];
            this.ruleIds = new int[n];
            this.values = new Object[n];
            this.consumedLengths = new int[n];
            this.examinedLengths = new int[n];
            for (int i = 0; i < n; i++) {
                FrozenEntry fe = entries.get(i);
                MemoEntry e = fe.entry();
                this.segIndices[i] = fe.segIdx();
                this.localOffsets[i] = fe.localOffset();
                this.ruleIds[i] = e.ruleId();
                this.values[i] = e.value();
                this.consumedLengths[i] = e.consumedLength();
                this.examinedLengths[i] = e.examinedLength();
            }
        }
    }

    public static TemplateInvariantFrontier empty(int segmentCount) {
        return new TemplateInvariantFrontier(segmentCount, List.of());
    }

    /**
     * Tests whether {@code entry} is unconditionally Template-Invariant relative to
     * {@code [varStarts[j], varEnds[j])} over an expansion of length {@code inputLength}.
     */
    public static boolean isInvariant(
            MemoEntry entry,
            int[] varStarts,
            int[] varEnds,
            int inputLength
    ) {
        Objects.requireNonNull(varStarts, "varStarts");
        Objects.requireNonNull(varEnds, "varEnds");
        if (varStarts.length != varEnds.length) {
            throw new IllegalArgumentException("varStarts.length != varEnds.length");
        }
        return locateSegmentUnchecked(entry, varStarts, varEnds, inputLength) >= 0;
    }

    /**
     * Locates the unique static segment index {@code segIdx} ({@code 0 <= segIdx < segStarts.length})
     * owning {@code entry}, or returns {@code -1} if {@code entry} is impure or touches any variable slot.
     */
    public static int locateSegment(
            MemoEntry entry,
            int[] varStarts,
            int[] varEnds,
            int[] segStarts,
            int inputLength
    ) {
        Objects.requireNonNull(varStarts, "varStarts");
        Objects.requireNonNull(varEnds, "varEnds");
        Objects.requireNonNull(segStarts, "segStarts");
        if (varStarts.length != varEnds.length) {
            throw new IllegalArgumentException("varStarts.length != varEnds.length");
        }
        if (segStarts.length != varStarts.length + 1) {
            throw new IllegalArgumentException("segStarts.length must equal varStarts.length + 1");
        }
        int segIdx = locateSegmentUnchecked(entry, varStarts, varEnds, inputLength);
        if (segIdx < 0) {
            return -1;
        }
        if (entry.startPos() - segStarts[segIdx] < 0) {
            return -1;
        }
        return segIdx;
    }

    private static int locateSegmentUnchecked(
            MemoEntry entry,
            int[] varStarts,
            int[] varEnds,
            int inputLength
    ) {
        if (entry == null || !entry.pure()) {
            return -1;
        }
        int s = entry.startPos();
        int e = entry.examinedLength();
        if (s < 0 || s > inputLength || e < 0) {
            return -1;
        }
        long x = (long) s + e;
        if (x > (long) inputLength + 1) {
            return -1;
        }
        int varCount = varStarts.length;
        int segIdx = 0;
        if (e == 0) {
            for (int j = 0; j < varCount; j++) {
                int vs = varStarts[j];
                int ve = varEnds[j];
                if (s >= vs && s <= ve) {
                    return -1;
                }
                if (s > ve) {
                    segIdx = j + 1;
                }
            }
        } else {
            for (int j = 0; j < varCount; j++) {
                int vs = varStarts[j];
                int ve = varEnds[j];
                if (!(x <= vs || s >= ve)) {
                    return -1;
                }
                if (s >= ve) {
                    segIdx = j + 1;
                }
            }
        }
        return segIdx;
    }

    /**
     * Extracts the pruned top-most Template-Invariant Frontier from a traced parse using
     * {@link #DEFAULT_MAX_ENTRIES}.
     */
    public static TemplateInvariantFrontier extract(
            DerivationNode trace,
            MemoTable memoTable,
            TemplateEditBuilder.ExpansionResult expansion
    ) {
        return extract(trace, memoTable, expansion, DEFAULT_MAX_ENTRIES);
    }

    /**
     * Extracts the pruned top-most Template-Invariant Frontier from a traced parse.
     */
    public static TemplateInvariantFrontier extract(
            DerivationNode trace,
            MemoTable memoTable,
            TemplateEditBuilder.ExpansionResult expansion,
            int maxEntries
    ) {
        Objects.requireNonNull(expansion, "expansion");
        return extract(
                trace,
                memoTable,
                expansion.varStarts(),
                expansion.varEnds(),
                expansion.segStarts(),
                expansion.expandedText().length(),
                maxEntries
        );
    }

    /**
     * Top-down frontier extraction: stops descending whenever a pure Template-Invariant node is
     * reached (since memo hits on the parent avoid querying its children), while descending through
     * variable-touching or impure parents into all succeeded and failed children.
     */
    public static TemplateInvariantFrontier extract(
            DerivationNode trace,
            MemoTable memoTable,
            int[] varStarts,
            int[] varEnds,
            int[] segStarts,
            int inputLength,
            int maxEntries
    ) {
        Objects.requireNonNull(memoTable, "memoTable");
        Objects.requireNonNull(varStarts, "varStarts");
        Objects.requireNonNull(varEnds, "varEnds");
        Objects.requireNonNull(segStarts, "segStarts");
        if (varStarts.length != varEnds.length) {
            throw new IllegalArgumentException("varStarts.length != varEnds.length");
        }
        if (segStarts.length != varStarts.length + 1) {
            throw new IllegalArgumentException("segStarts.length must equal varStarts.length + 1");
        }
        if (maxEntries <= 0 || trace == null) {
            return empty(segStarts.length);
        }

        List<FrozenEntry> out = new ArrayList<>();
        Set<FrontierKey> seen = new HashSet<>();
        collectTopMostInvariant(
                trace,
                memoTable,
                varStarts,
                varEnds,
                segStarts,
                inputLength,
                maxEntries,
                seen,
                out
        );
        return new TemplateInvariantFrontier(segStarts.length, out.isEmpty() ? List.of() : List.copyOf(out));
    }

    private static void collectTopMostInvariant(
            DerivationNode node,
            MemoTable memoTable,
            int[] varStarts,
            int[] varEnds,
            int[] segStarts,
            int inputLength,
            int maxEntries,
            Set<FrontierKey> seen,
            List<FrozenEntry> out
    ) {
        if (node == null || out.size() >= maxEntries) {
            return;
        }
        MemoEntry entry = memoTable.get(node.startPos(), node.ruleId());
        int segIdx = locateSegment(entry, varStarts, varEnds, segStarts, inputLength);
        if (segIdx >= 0) {
            int localOffset = entry.startPos() - segStarts[segIdx];
            FrontierKey key = new FrontierKey(segIdx, localOffset, entry.ruleId());
            if (seen.add(key)) {
                MemoEntry normalized = new MemoEntry(
                        entry.ruleId(),
                        0,
                        entry.value(),
                        entry.consumedLength(),
                        entry.examinedLength(),
                        true,
                        0
                );
                out.add(new FrozenEntry(segIdx, localOffset, normalized));
            }
            // Frontier pruning: stop descending once the parent rule itself is Template-Invariant.
            return;
        }

        List<DerivationNode> children = node.children();
        for (int i = 0, n = children.size(); i < n; i++) {
            collectTopMostInvariant(
                    children.get(i),
                    memoTable,
                    varStarts,
                    varEnds,
                    segStarts,
                    inputLength,
                    maxEntries,
                    seen,
                    out
            );
            if (out.size() >= maxEntries) {
                return;
            }
        }
    }

    /**
     * Zero-allocation frontier seeding directly into a reusable {@link MemoTable}.
     * Resets {@code target} for {@code (newInputLength, generation)} and writes every frozen
     * frontier entry via {@link MemoTable#putRaw} using flat parallel primitive arrays.
     */
    public void seedInto(MemoTable target, int[] newSegStarts, int newInputLength, int generation) {
        Objects.requireNonNull(target, "target");
        Objects.requireNonNull(newSegStarts, "newSegStarts");
        if (newSegStarts.length != segmentCount) {
            throw new IllegalArgumentException(
                    "Expected " + segmentCount + " segment starts, got " + newSegStarts.length);
        }
        target.reset(newInputLength, generation);
        int n = this.ruleIds.length;
        if (n == 0) {
            return;
        }
        int entryGen = generation > 0 ? 0 : generation - 1;
        int[] segs = this.segIndices;
        int[] offsets = this.localOffsets;
        int[] ids = this.ruleIds;
        Object[] vals = this.values;
        int[] consumed = this.consumedLengths;
        int[] examined = this.examinedLengths;
        for (int i = 0; i < n; i++) {
            int shiftedPos = newSegStarts[segs[i]] + offsets[i];
            target.putRaw(ids[i], shiftedPos, vals[i], consumed[i], examined[i], true, entryGen);
        }
    }

    /**
     * Seeds a fresh {@link MemoTable} for a new expansion in O({@link #size()}) by shifting every
     * frozen frontier entry to {@code newSegStarts[segIdx] + localOffset}.
     */
    public MemoTable seedTable(int[] newSegStarts, int newInputLength, int generation) {
        MemoTable table = new MemoTable(newInputLength, generation, Math.max(128, ruleIds.length * 4));
        seedInto(table, newSegStarts, newInputLength, generation);
        return table;
    }

    /**
     * Zero-allocation supplementation of an existing {@link MemoTable} (e.g. produced by Tier 1
     * edit shifting) with any unconditionally invariant entries from this frontier that are not
     * already present.
     *
     * @return number of newly added entries
     */
    public int seedMissingInto(MemoTable table, int[] newSegStarts) {
        Objects.requireNonNull(table, "table");
        Objects.requireNonNull(newSegStarts, "newSegStarts");
        if (newSegStarts.length != segmentCount) {
            throw new IllegalArgumentException(
                    "Expected " + segmentCount + " segment starts, got " + newSegStarts.length);
        }
        int n = this.ruleIds.length;
        if (n == 0) {
            return 0;
        }
        int entryGen = table.generation() > 0 ? 0 : table.generation() - 1;
        int[] segs = this.segIndices;
        int[] offsets = this.localOffsets;
        int[] ids = this.ruleIds;
        Object[] vals = this.values;
        int[] consumed = this.consumedLengths;
        int[] examined = this.examinedLengths;
        int added = 0;
        for (int i = 0; i < n; i++) {
            int shiftedPos = newSegStarts[segs[i]] + offsets[i];
            int ruleId = ids[i];
            if (table.findSlot(shiftedPos, ruleId) < 0) {
                table.putRaw(ruleId, shiftedPos, vals[i], consumed[i], examined[i], true, entryGen);
                added++;
            }
        }
        return added;
    }

    /**
     * Zero-conflict polymorphic frontier accumulation: returns the deduplicated union of {@code this}
     * and {@code other}, capped at {@code maxEntries}. Returns {@code this} unchanged when no new
     * entries are added.
     */
    public TemplateInvariantFrontier merge(TemplateInvariantFrontier other, int maxEntries) {
        Objects.requireNonNull(other, "other");
        if (this.segmentCount != other.segmentCount) {
            throw new IllegalArgumentException(
                    "Cannot merge frontiers with different segment counts: "
                            + this.segmentCount + " vs " + other.segmentCount);
        }
        if (maxEntries <= 0 || other.entries.isEmpty() || this.entries.size() >= maxEntries) {
            return this;
        }
        if (this.entries.isEmpty() && other.entries.size() <= maxEntries) {
            return other;
        }

        Set<FrontierKey> existingKeys = new HashSet<>(Math.max(16, this.entries.size() * 2));
        for (int i = 0, n = this.entries.size(); i < n; i++) {
            FrozenEntry fe = this.entries.get(i);
            existingKeys.add(new FrontierKey(fe.segIdx(), fe.localOffset(), fe.ruleId()));
        }

        List<FrozenEntry> merged = null;
        for (int i = 0, n = other.entries.size(); i < n; i++) {
            FrozenEntry fe = other.entries.get(i);
            FrontierKey key = new FrontierKey(fe.segIdx(), fe.localOffset(), fe.ruleId());
            if (existingKeys.add(key)) {
                if (merged == null) {
                    merged = new ArrayList<>(Math.min(maxEntries, this.entries.size() + other.entries.size()));
                    merged.addAll(this.entries);
                }
                merged.add(fe);
                if (merged.size() >= maxEntries) {
                    break;
                }
            }
        }
        if (merged == null) {
            return this;
        }
        return new TemplateInvariantFrontier(this.segmentCount, List.copyOf(merged));
    }

    public int segmentCount() {
        return segmentCount;
    }

    public int size() {
        return ruleIds.length;
    }

    public boolean isEmpty() {
        return ruleIds.length == 0;
    }

    public List<FrozenEntry> entries() {
        return entries;
    }

    public boolean contains(int segIdx, int localOffset, int ruleId) {
        int[] segs = this.segIndices;
        int[] offsets = this.localOffsets;
        int[] ids = this.ruleIds;
        for (int i = 0, n = ids.length; i < n; i++) {
            if (segs[i] == segIdx && offsets[i] == localOffset && ids[i] == ruleId) {
                return true;
            }
        }
        return false;
    }
}
