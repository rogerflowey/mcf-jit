package com.mcfjit.frontend.packrat.macro;

import com.mcfjit.frontend.packrat.core.TextEdit;
import com.mcfjit.frontend.template.StringTemplateParser;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;

/**
 * Single-pass O(k) macro template expander and incremental {@link TextEdit} builder wrapping
 * {@link StringTemplateParser.ParsedTemplate}.
 * <p>
 * Guarantees:
 * <ul>
 *   <li>Single-pass concatenation: substituted variable values are never re-scanned for
 *       {@code $(...)}, guaranteeing zero double expansion.</li>
 *   <li>Exact coordinate maps: computes {@code varStarts[0..k-1]}, {@code varEnds[0..k-1]}, and
 *       {@code segStarts[0..k]} in the new expanded string in the same O(k) pass.</li>
 *   <li>Coalesced edits: emits strictly separated, sorted {@link TextEdit}s in previous-document
 *       coordinates, coalescing any abutting edits ({@code prev.oldEnd == next.oldStart}, e.g.
 *       {@code $(a)$(b)} or {@code $(a)$(b)$(c)} with empty intermediate variable) into a single
 *       {@link TextEdit}.</li>
 *   <li>Zero-allocation scratch reuse: {@link ScratchExpansion} + {@link #expandIncrementalInto}
 *       reuses all coordinate arrays, edit buffers, and {@link StringBuilder} across evaluations.</li>
 *   <li>Fail-closed missing variable handling: returns {@code null} / {@code false} whenever any
 *       required macro variable resolves to {@code null}.</li>
 * </ul>
 */
public final class TemplateEditBuilder {

    /**
     * Immutable result of expanding a {@link StringTemplateParser.ParsedTemplate}.
     *
     * @param expandedText        expanded command text
     * @param resolvedValues      per-slot substituted values ({@code length == k})
     * @param varStarts           per-slot inclusive start offsets in {@code expandedText} ({@code length == k})
     * @param varEnds             per-slot exclusive end offsets in {@code expandedText} ({@code length == k})
     * @param segStarts           per-segment inclusive start offsets in {@code expandedText} ({@code length == k + 1})
     * @param editsFromPrevious   sorted, strictly non-overlapping, coalesced edits from previous expansion to this one
     * @param identicalToPrevious {@code true} iff every variable slot matched {@code prevValues} (no edits)
     */
    public record ExpansionResult(
            String expandedText,
            String[] resolvedValues,
            int[] varStarts,
            int[] varEnds,
            int[] segStarts,
            List<TextEdit> editsFromPrevious,
            boolean identicalToPrevious
    ) {
        public ExpansionResult {
            Objects.requireNonNull(expandedText, "expandedText");
            Objects.requireNonNull(resolvedValues, "resolvedValues");
            Objects.requireNonNull(varStarts, "varStarts");
            Objects.requireNonNull(varEnds, "varEnds");
            Objects.requireNonNull(segStarts, "segStarts");
            editsFromPrevious = List.copyOf(Objects.requireNonNull(editsFromPrevious, "editsFromPrevious"));
            int k = resolvedValues.length;
            if (varStarts.length != k || varEnds.length != k) {
                throw new IllegalArgumentException("varStarts/varEnds length must match resolvedValues length " + k);
            }
            if (segStarts.length != k + 1) {
                throw new IllegalArgumentException("segStarts length must be " + (k + 1) + ", got " + segStarts.length);
            }
        }

        public int varCount() {
            return resolvedValues.length;
        }

        public int segmentCount() {
            return segStarts.length;
        }
    }

    /**
     * Reusable mutable scratch buffer owned by a single {@link IncrementalMacroLine} (not thread-safe)
     * that eliminates per-evaluation array, list, and {@link StringBuilder} allocations.
     */
    public static final class ScratchExpansion {
        final String[] resolvedValues;
        final int[] varStarts;
        final int[] varEnds;
        final int[] segStarts;
        final int[] editOldStarts;
        final int[] editOldEnds;
        final int[] editDeltas;
        final StringBuilder builder;
        final ArrayList<TextEdit> editsList;

        String expandedText;
        int editCount;
        boolean editsMaterialized;
        boolean identicalToPrevious;
        int changedSlotCount;

        public ScratchExpansion(StringTemplateParser.ParsedTemplate template) {
            Objects.requireNonNull(template, "template");
            int k = template.variables().size();
            this.resolvedValues = k == 0 ? EMPTY_STRINGS : new String[k];
            this.varStarts = k == 0 ? EMPTY_INTS : new int[k];
            this.varEnds = k == 0 ? EMPTY_INTS : new int[k];
            this.segStarts = new int[k + 1];
            this.editOldStarts = k == 0 ? EMPTY_INTS : new int[k];
            this.editOldEnds = k == 0 ? EMPTY_INTS : new int[k];
            this.editDeltas = k == 0 ? EMPTY_INTS : new int[k];
            this.builder = new StringBuilder(template.rawTemplate().length() + 16);
            this.editsList = new ArrayList<>(Math.min(k, 4));
        }

        public String expandedText() {
            return expandedText;
        }

        public String[] resolvedValues() {
            return resolvedValues;
        }

        public int[] varStarts() {
            return varStarts;
        }

        public int[] varEnds() {
            return varEnds;
        }

        public int[] segStarts() {
            return segStarts;
        }

        public int[] editOldStarts() {
            return editOldStarts;
        }

        public int[] editOldEnds() {
            return editOldEnds;
        }

        public int[] editDeltas() {
            return editDeltas;
        }

        public int editCount() {
            return editCount;
        }

        public List<TextEdit> editsFromPrevious() {
            if (editCount == 0) {
                return List.of();
            }
            if (!editsMaterialized) {
                editsList.clear();
                for (int i = 0; i < editCount; i++) {
                    editsList.add(new TextEdit(editOldStarts[i], editOldEnds[i], editDeltas[i]));
                }
                editsMaterialized = true;
            }
            return editsList;
        }

        public boolean identicalToPrevious() {
            return identicalToPrevious;
        }

        public int changedSlotCount() {
            return changedSlotCount;
        }

        public int varCount() {
            return resolvedValues.length;
        }

        public int segmentCount() {
            return segStarts.length;
        }

        /** Materializes an immutable snapshot (used only on cold discovery / SPI callbacks). */
        public ExpansionResult toImmutableResult() {
            int k = resolvedValues.length;
            return new ExpansionResult(
                    expandedText,
                    k == 0 ? EMPTY_STRINGS : resolvedValues.clone(),
                    k == 0 ? EMPTY_INTS : varStarts.clone(),
                    k == 0 ? EMPTY_INTS : varEnds.clone(),
                    segStarts.clone(),
                    editsFromPrevious(),
                    identicalToPrevious
            );
        }
    }

    private static final String[] EMPTY_STRINGS = new String[0];
    private static final int[] EMPTY_INTS = new int[0];

    private final StringTemplateParser.ParsedTemplate template;
    private final String[] segmentArray;
    private final String[] variableArray;
    private final int[] duplicateVarOf;

    public TemplateEditBuilder(StringTemplateParser.ParsedTemplate template) {
        this.template = Objects.requireNonNull(template, "template");
        List<String> segs = template.segments();
        List<String> vars = template.variables();
        this.segmentArray = segs.toArray(String[]::new);
        this.variableArray = vars.toArray(String[]::new);
        int k = variableArray.length;
        this.duplicateVarOf = k == 0 ? EMPTY_INTS : new int[k];
        for (int i = 0; i < k; i++) {
            int dup = -1;
            String name = variableArray[i];
            for (int j = 0; j < i; j++) {
                if (variableArray[j].equals(name)) {
                    dup = j;
                    break;
                }
            }
            duplicateVarOf[i] = dup;
        }
    }

    public StringTemplateParser.ParsedTemplate template() {
        return template;
    }

    /** Allocates a reusable {@link ScratchExpansion} sized for this template. */
    public ScratchExpansion newScratch() {
        return new ScratchExpansion(template);
    }

    public ExpansionResult expandInitial(Function<String, String> valueResolver) {
        return expandInitial(template, valueResolver);
    }

    public ExpansionResult expandInitial(Map<String, String> values) {
        Objects.requireNonNull(values, "values");
        return expandInitial(template, values::get);
    }

    public ExpansionResult expandIncremental(String[] prevValues, Function<String, String> valueResolver) {
        return expandIncremental(template, prevValues, valueResolver);
    }

    public ExpansionResult expandIncremental(String[] prevValues, Map<String, String> values) {
        Objects.requireNonNull(values, "values");
        return expandIncremental(template, prevValues, values::get);
    }

    /**
     * Zero-allocation initial expansion directly into {@code scratch}.
     *
     * @return {@code true} on success, or {@code false} if any required variable resolved to {@code null}
     */
    public boolean expandInitialInto(ScratchExpansion scratch, Function<String, String> valueResolver) {
        Objects.requireNonNull(scratch, "scratch");
        Objects.requireNonNull(valueResolver, "valueResolver");

        int k = variableArray.length;
        if (scratch.resolvedValues.length != k) {
            throw new IllegalArgumentException(
                    "ScratchExpansion varCount (" + scratch.resolvedValues.length + ") != template varCount (" + k + ")");
        }
        if (k == 0) {
            scratch.expandedText = segmentArray[0];
            scratch.segStarts[0] = 0;
            scratch.editCount = 0;
            scratch.editsMaterialized = false;
            scratch.identicalToPrevious = false;
            scratch.changedSlotCount = 0;
            return true;
        }

        String[] resolved = scratch.resolvedValues;
        if (!resolveVariablesInto(resolved, valueResolver)) {
            return false;
        }

        int[] varStarts = scratch.varStarts;
        int[] varEnds = scratch.varEnds;
        int[] segStarts = scratch.segStarts;
        StringBuilder sb = scratch.builder;
        sb.setLength(0);

        int cursor = 0;
        for (int i = 0; i < k; i++) {
            String seg = segmentArray[i];
            segStarts[i] = cursor;
            sb.append(seg);
            cursor += seg.length();

            String val = resolved[i];
            varStarts[i] = cursor;
            sb.append(val);
            cursor += val.length();
            varEnds[i] = cursor;
        }
        String lastSeg = segmentArray[k];
        segStarts[k] = cursor;
        sb.append(lastSeg);

        scratch.expandedText = sb.toString();
        scratch.editCount = 0;
        scratch.editsMaterialized = false;
        scratch.identicalToPrevious = false;
        scratch.changedSlotCount = k;
        return true;
    }

    /**
     * Zero-allocation incremental expansion directly into {@code scratch} relative to {@code prevValues}.
     *
     * @return {@code true} on success, or {@code false} if any required variable resolved to {@code null}
     */
    public boolean expandIncrementalInto(
            ScratchExpansion scratch,
            String[] prevValues,
            Function<String, String> valueResolver
    ) {
        return expandIncrementalInto(scratch, prevValues, null, valueResolver);
    }

    /**
     * Zero-allocation incremental expansion directly into {@code scratch}. When
     * {@code prevExpandedText != null} and every variable matches {@code prevValues}, skips
     * {@link StringBuilder} assembly and {@link String} allocation completely.
     *
     * @return {@code true} on success, or {@code false} if any required variable resolved to {@code null}
     */
    public boolean expandIncrementalInto(
            ScratchExpansion scratch,
            String[] prevValues,
            String prevExpandedText,
            Function<String, String> valueResolver
    ) {
        Objects.requireNonNull(scratch, "scratch");
        Objects.requireNonNull(prevValues, "prevValues");
        Objects.requireNonNull(valueResolver, "valueResolver");

        int k = variableArray.length;
        if (scratch.resolvedValues.length != k) {
            throw new IllegalArgumentException(
                    "ScratchExpansion varCount (" + scratch.resolvedValues.length + ") != template varCount (" + k + ")");
        }
        if (prevValues.length != k) {
            throw new IllegalArgumentException(
                    "prevValues.length (" + prevValues.length + ") does not match template variable count (" + k + ")");
        }

        if (k == 0) {
            scratch.expandedText = segmentArray[0];
            scratch.segStarts[0] = 0;
            scratch.editCount = 0;
            scratch.editsMaterialized = false;
            scratch.identicalToPrevious = true;
            scratch.changedSlotCount = 0;
            return true;
        }

        String[] resolved = scratch.resolvedValues;
        if (!resolveVariablesInto(resolved, valueResolver)) {
            return false;
        }

        if (prevExpandedText != null) {
            boolean allEqual = true;
            for (int i = 0; i < k; i++) {
                String prevVal = Objects.requireNonNull(prevValues[i], "prevValues[" + i + "]");
                if (!prevVal.equals(resolved[i])) {
                    allEqual = false;
                    break;
                }
            }
            if (allEqual) {
                scratch.expandedText = prevExpandedText;
                scratch.editCount = 0;
                scratch.editsMaterialized = false;
                scratch.identicalToPrevious = true;
                scratch.changedSlotCount = 0;
                return true;
            }
        }

        int[] varStarts = scratch.varStarts;
        int[] varEnds = scratch.varEnds;
        int[] segStarts = scratch.segStarts;
        int[] editOldStarts = scratch.editOldStarts;
        int[] editOldEnds = scratch.editOldEnds;
        int[] editDeltas = scratch.editDeltas;
        StringBuilder sb = scratch.builder;
        sb.setLength(0);

        int editCount = 0;
        int changedSlots = 0;
        boolean hasPending = false;
        int pendingOldStart = 0;
        int pendingOldEnd = 0;
        int pendingDelta = 0;

        int oldCursor = 0;
        int newCursor = 0;

        for (int i = 0; i < k; i++) {
            String seg = segmentArray[i];
            segStarts[i] = newCursor;
            sb.append(seg);
            oldCursor += seg.length();
            newCursor += seg.length();

            String prevVal = Objects.requireNonNull(prevValues[i], "prevValues[" + i + "]");
            String newVal = resolved[i];

            int oldVarStart = oldCursor;
            int oldVarEnd = oldCursor + prevVal.length();

            varStarts[i] = newCursor;
            sb.append(newVal);
            newCursor += newVal.length();
            varEnds[i] = newCursor;
            oldCursor = oldVarEnd;

            if (!prevVal.equals(newVal)) {
                changedSlots++;
                int delta = newVal.length() - prevVal.length();
                if (hasPending && pendingOldEnd == oldVarStart) {
                    // Coalesce abutting edits (e.g. "$(a)$(b)" or "$(a)$(empty)$(c)").
                    pendingOldEnd = oldVarEnd;
                    pendingDelta += delta;
                } else {
                    if (hasPending) {
                        editOldStarts[editCount] = pendingOldStart;
                        editOldEnds[editCount] = pendingOldEnd;
                        editDeltas[editCount] = pendingDelta;
                        editCount++;
                    }
                    hasPending = true;
                    pendingOldStart = oldVarStart;
                    pendingOldEnd = oldVarEnd;
                    pendingDelta = delta;
                }
            }
        }

        if (hasPending) {
            editOldStarts[editCount] = pendingOldStart;
            editOldEnds[editCount] = pendingOldEnd;
            editDeltas[editCount] = pendingDelta;
            editCount++;
        }

        String lastSeg = segmentArray[k];
        segStarts[k] = newCursor;
        sb.append(lastSeg);

        scratch.expandedText = sb.toString();
        scratch.editCount = editCount;
        scratch.editsMaterialized = false;
        scratch.identicalToPrevious = !hasPending;
        scratch.changedSlotCount = changedSlots;
        return true;
    }

    private boolean resolveVariablesInto(String[] out, Function<String, String> valueResolver) {
        int[] dupOf = this.duplicateVarOf;
        String[] vars = this.variableArray;
        for (int i = 0, k = vars.length; i < k; i++) {
            int dup = dupOf[i];
            if (dup >= 0) {
                out[i] = out[dup];
            } else {
                String val = valueResolver.apply(vars[i]);
                if (val == null) {
                    return false;
                }
                out[i] = val;
            }
        }
        return true;
    }

    /**
     * Expands {@code template} for an initial invocation (no previous values).
     *
     * @return {@link ExpansionResult}, or {@code null} if any required variable resolves to {@code null}
     */
    public static ExpansionResult expandInitial(
            StringTemplateParser.ParsedTemplate template,
            Function<String, String> valueResolver
    ) {
        Objects.requireNonNull(template, "template");
        Objects.requireNonNull(valueResolver, "valueResolver");

        List<String> segments = template.segments();
        List<String> variables = template.variables();
        int k = variables.size();
        if (k == 0) {
            return new ExpansionResult(
                    segments.get(0),
                    EMPTY_STRINGS,
                    EMPTY_INTS,
                    EMPTY_INTS,
                    new int[]{0},
                    List.of(),
                    false
            );
        }

        String[] resolved = resolveVariables(variables, valueResolver);
        if (resolved == null) {
            return null;
        }

        int[] varStarts = new int[k];
        int[] varEnds = new int[k];
        int[] segStarts = new int[k + 1];

        int estimatedLen = template.rawTemplate().length() + 16;
        StringBuilder sb = new StringBuilder(estimatedLen);
        int cursor = 0;
        for (int i = 0; i < k; i++) {
            String seg = segments.get(i);
            segStarts[i] = cursor;
            sb.append(seg);
            cursor += seg.length();

            String val = resolved[i];
            varStarts[i] = cursor;
            sb.append(val);
            cursor += val.length();
            varEnds[i] = cursor;
        }
        String lastSeg = segments.get(k);
        segStarts[k] = cursor;
        sb.append(lastSeg);

        return new ExpansionResult(
                sb.toString(),
                resolved,
                varStarts,
                varEnds,
                segStarts,
                List.of(),
                false
        );
    }

    public static ExpansionResult expandInitial(
            StringTemplateParser.ParsedTemplate template,
            Map<String, String> values
    ) {
        Objects.requireNonNull(values, "values");
        return expandInitial(template, values::get);
    }

    /**
     * Expands {@code template} relative to {@code prevValues} in a single O(k) pass, producing
     * exact new coordinate maps and coalesced {@link TextEdit}s in previous-document coordinates.
     *
     * @return {@link ExpansionResult}, or {@code null} if any required variable resolves to {@code null}
     */
    public static ExpansionResult expandIncremental(
            StringTemplateParser.ParsedTemplate template,
            String[] prevValues,
            Function<String, String> valueResolver
    ) {
        Objects.requireNonNull(template, "template");
        Objects.requireNonNull(prevValues, "prevValues");
        Objects.requireNonNull(valueResolver, "valueResolver");

        List<String> segments = template.segments();
        List<String> variables = template.variables();
        int k = variables.size();
        if (prevValues.length != k) {
            throw new IllegalArgumentException(
                    "prevValues.length (" + prevValues.length + ") does not match template variable count (" + k + ")");
        }

        if (k == 0) {
            return new ExpansionResult(
                    segments.get(0),
                    EMPTY_STRINGS,
                    EMPTY_INTS,
                    EMPTY_INTS,
                    new int[]{0},
                    List.of(),
                    true
            );
        }

        String[] resolved = resolveVariables(variables, valueResolver);
        if (resolved == null) {
            return null;
        }

        int[] varStarts = new int[k];
        int[] varEnds = new int[k];
        int[] segStarts = new int[k + 1];

        StringBuilder sb = new StringBuilder(template.rawTemplate().length() + 16);
        List<TextEdit> edits = null;

        boolean hasPending = false;
        int pendingOldStart = 0;
        int pendingOldEnd = 0;
        int pendingDelta = 0;

        int oldCursor = 0;
        int newCursor = 0;

        for (int i = 0; i < k; i++) {
            String seg = segments.get(i);
            segStarts[i] = newCursor;
            sb.append(seg);
            oldCursor += seg.length();
            newCursor += seg.length();

            String prevVal = Objects.requireNonNull(prevValues[i], "prevValues[" + i + "]");
            String newVal = resolved[i];

            int oldVarStart = oldCursor;
            int oldVarEnd = oldCursor + prevVal.length();

            varStarts[i] = newCursor;
            sb.append(newVal);
            newCursor += newVal.length();
            varEnds[i] = newCursor;
            oldCursor = oldVarEnd;

            if (!prevVal.equals(newVal)) {
                int delta = newVal.length() - prevVal.length();
                if (hasPending && pendingOldEnd == oldVarStart) {
                    // Coalesce abutting edits (e.g. "$(a)$(b)" or "$(a)$(empty)$(c)").
                    pendingOldEnd = oldVarEnd;
                    pendingDelta += delta;
                } else {
                    if (hasPending) {
                        if (edits == null) {
                            edits = new ArrayList<>(Math.min(k, 4));
                        }
                        edits.add(new TextEdit(pendingOldStart, pendingOldEnd, pendingDelta));
                    }
                    hasPending = true;
                    pendingOldStart = oldVarStart;
                    pendingOldEnd = oldVarEnd;
                    pendingDelta = delta;
                }
            }
        }

        if (hasPending) {
            if (edits == null) {
                edits = List.of(new TextEdit(pendingOldStart, pendingOldEnd, pendingDelta));
            } else {
                edits.add(new TextEdit(pendingOldStart, pendingOldEnd, pendingDelta));
            }
        }

        String lastSeg = segments.get(k);
        segStarts[k] = newCursor;
        sb.append(lastSeg);

        boolean identical = !hasPending;
        return new ExpansionResult(
                sb.toString(),
                resolved,
                varStarts,
                varEnds,
                segStarts,
                edits == null ? List.of() : edits,
                identical
        );
    }

    public static ExpansionResult expandIncremental(
            StringTemplateParser.ParsedTemplate template,
            String[] prevValues,
            Map<String, String> values
    ) {
        Objects.requireNonNull(values, "values");
        return expandIncremental(template, prevValues, values::get);
    }

    /**
     * Resolves every variable slot in {@code variables}, resolving each distinct variable name
     * at most once to ensure consistency across repeated placeholders (e.g. {@code $(v) $(v)}).
     * Returns {@code null} if any required variable resolves to {@code null}.
     */
    private static String[] resolveVariables(List<String> variables, Function<String, String> valueResolver) {
        int k = variables.size();
        String[] resolved = new String[k];
        if (k <= 8) {
            for (int i = 0; i < k; i++) {
                String name = variables.get(i);
                String val = null;
                boolean foundPrior = false;
                for (int j = 0; j < i; j++) {
                    if (variables.get(j).equals(name)) {
                        val = resolved[j];
                        foundPrior = true;
                        break;
                    }
                }
                if (!foundPrior) {
                    val = valueResolver.apply(name);
                    if (val == null) {
                        return null;
                    }
                }
                resolved[i] = val;
            }
            return resolved;
        }

        Map<String, String> cache = new HashMap<>(Math.max(16, k * 2));
        for (int i = 0; i < k; i++) {
            String name = variables.get(i);
            String val = cache.get(name);
            if (val == null) {
                val = valueResolver.apply(name);
                if (val == null) {
                    return null;
                }
                cache.put(name, val);
            }
            resolved[i] = val;
        }
        return resolved;
    }
}
