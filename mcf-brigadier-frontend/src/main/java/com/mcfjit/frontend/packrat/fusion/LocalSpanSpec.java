package com.mcfjit.frontend.packrat.fusion;

import com.mcfjit.frontend.packrat.jit.PosAnchor;
import com.mcfjit.frontend.template.StringTemplateParser;

import java.util.List;
import java.util.Objects;

/**
 * Compile-time descriptor of a localized template span covering a single anchored hole or guard
 * ({@code [startAnchor, endAnchor)}) together with its exact statically-known trailing lookahead
 * suffix ({@code staticSuffix}, optionally terminating at EOF).
 * <p>
 * Eliminates the whole-line Mode-1/Mode-2 cliff: partial-variable tokens such as
 * {@code block.items."$(item)"}, {@code $(mod).major}, {@code "$(val)"}, {@code @e[tag=$(t)]},
 * and {@code ^-$(x)} expand ONLY their tiny local span (backed by a 1-entry variable-keyed
 * {@link LocalHoleCache} that avoids even local concatenation on cache hits!).
 */
public final class LocalSpanSpec {

    /**
     * Per-hole 1-entry cache keyed on raw stringified variable values (BEFORE local span
     * concatenation), so unchanged variables hit with zero {@code StringBuilder} work and zero
     * parsing.
     */
    public static final class LocalHoleCache {
        public final String singleVarKey;
        public final String[] multiVarKeys;
        public final Object value;
        /** True iff {@code safeCacheCopy(value)} returned {@code value} by identity (provably immutable!). */
        public final boolean immutable;

        public LocalHoleCache(String singleVarKey, Object value) {
            this(singleVarKey, value, false);
        }

        public LocalHoleCache(String singleVarKey, Object value, boolean immutable) {
            this.singleVarKey = singleVarKey;
            this.multiVarKeys = null;
            this.value = value;
            this.immutable = immutable;
        }

        public LocalHoleCache(String[] multiVarKeys, Object value) {
            this(multiVarKeys, value, false);
        }

        public LocalHoleCache(String[] multiVarKeys, Object value, boolean immutable) {
            this.singleVarKey = null;
            this.multiVarKeys = multiVarKeys;
            this.value = value;
            this.immutable = immutable;
        }
    }

    private final String[] staticPieces;
    private final int[] varIndices;
    private final String staticSuffix;
    private final boolean suffixEndsAtEof;
    private final boolean pureSingleVar;
    private final int staticLength;

    public LocalSpanSpec(
            String[] staticPieces,
            int[] varIndices,
            String staticSuffix,
            boolean suffixEndsAtEof
    ) {
        Objects.requireNonNull(staticPieces, "staticPieces");
        Objects.requireNonNull(varIndices, "varIndices");
        if (staticPieces.length != varIndices.length + 1) {
            throw new IllegalArgumentException(
                    "staticPieces.length (" + staticPieces.length
                            + ") != varIndices.length + 1 (" + (varIndices.length + 1) + ")");
        }
        this.staticPieces = staticPieces.clone();
        this.varIndices = varIndices.clone();
        this.staticSuffix = staticSuffix != null ? staticSuffix : "";
        this.suffixEndsAtEof = suffixEndsAtEof;
        this.pureSingleVar = this.varIndices.length == 1
                && this.staticPieces[0].isEmpty()
                && this.staticPieces[1].isEmpty();
        int len = 0;
        for (String p : this.staticPieces) {
            len += p.length();
        }
        this.staticLength = len;
    }

    /**
     * Builds a {@link LocalSpanSpec} for any anchored span {@code [startAnchor, endAnchor)} that
     * spans at least one template variable. Returns {@code null} if either anchor is null/EOF+1
     * or spans zero variables.
     */
    public static LocalSpanSpec tryCreate(
            StringTemplateParser.ParsedTemplate template,
            PosAnchor startAnchor,
            PosAnchor endAnchor
    ) {
        if (template == null || startAnchor == null || endAnchor == null
                || startAnchor.isEofPlusOne() || endAnchor.isEofPlusOne()) {
            return null;
        }
        List<String> segs = template.segments();
        int a = startAnchor.segIdx();
        int offA = startAnchor.localOffset();
        int b = endAnchor.segIdx();
        int offB = endAnchor.localOffset();
        if (a < 0 || b < 0 || a >= segs.size() || b >= segs.size() || b <= a) {
            return null;
        }
        String segA = segs.get(a);
        String segB = segs.get(b);
        if (offA < 0 || offA > segA.length() || offB < 0 || offB > segB.length()) {
            return null;
        }
        int varCount = b - a;
        String[] pieces = new String[varCount + 1];
        int[] vars = new int[varCount];
        pieces[0] = segA.substring(offA);
        for (int i = 0; i < varCount; i++) {
            vars[i] = a + i;
            if (i + 1 < varCount) {
                pieces[i + 1] = segs.get(a + i + 1);
            }
        }
        pieces[varCount] = segB.substring(0, offB);
        String suffix = segB.substring(offB);
        boolean atEof = (b == segs.size() - 1);
        return new LocalSpanSpec(pieces, vars, suffix, atEof);
    }

    /**
     * Builds a minimal {@link LocalSpanSpec} starting at {@code startAnchor} and extending through
     * the first static {@code ' '} delimiter (or EOF) so space-delimited guards such as
     * {@code SiblingLiteralExclusionGuard} can run without expanding the full command line.
     */
    public static LocalSpanSpec tryCreateWordWindow(
            StringTemplateParser.ParsedTemplate template,
            PosAnchor startAnchor
    ) {
        if (template == null || startAnchor == null || startAnchor.isEofPlusOne()) {
            return null;
        }
        List<String> segs = template.segments();
        int a = startAnchor.segIdx();
        int offA = startAnchor.localOffset();
        if (a < 0 || a >= segs.size()) {
            return null;
        }
        String segA = segs.get(a);
        if (offA < 0 || offA > segA.length()) {
            return null;
        }
        // If there's already a space inside segA at/after offA, the word is purely static
        int sp0 = segA.indexOf(' ', offA);
        if (sp0 >= 0) {
            return null;
        }
        if (a == segs.size() - 1) {
            return null;
        }
        int b = a + 1;
        int offB = -1;
        while (b < segs.size()) {
            String sb = segs.get(b);
            int sp = sb.indexOf(' ');
            if (sp >= 0) {
                offB = sp;
                break;
            }
            if (b == segs.size() - 1) {
                offB = sb.length();
                break;
            }
            b++;
        }
        if (offB < 0) {
            return null;
        }
        return tryCreate(template, startAnchor, new PosAnchor(b, offB, false));
    }

    /**
     * Builds a localized guard window starting at {@code startAnchor} covering the immediately
     * following variable slot(s) up to the next static segment {@code seg[a + 1]} (or EOF), used
     * by {@code NegativeRuleGuard} and {@code StaticSliceGuard} without full-line expansion.
     */
    public static LocalSpanSpec tryCreateGuardWindow(
            StringTemplateParser.ParsedTemplate template,
            PosAnchor startAnchor
    ) {
        if (template == null || startAnchor == null || startAnchor.isEofPlusOne()) {
            return null;
        }
        List<String> segs = template.segments();
        int a = startAnchor.segIdx();
        int offA = startAnchor.localOffset();
        if (a < 0 || a >= segs.size() - 1) {
            return null;
        }
        String segA = segs.get(a);
        if (offA < 0 || offA > segA.length()) {
            return null;
        }
        return tryCreate(template, startAnchor, new PosAnchor(a + 1, 0, false));
    }

    /** Read-only internal access (callers must not mutate). */
    public String[] staticPiecesRaw() { return staticPieces; }

    /** Read-only internal access (callers must not mutate). */
    public int[] varIndicesRaw() { return varIndices; }

    public int varCount() { return varIndices.length; }

    public String staticSuffix() { return staticSuffix; }

    public boolean suffixEndsAtEof() { return suffixEndsAtEof; }

    /** True iff this span is strictly {@code $(var_v)} with empty prefix and empty suffix inside the span. */
    public boolean isPureSingleVar() { return pureSingleVar; }

    public int staticLength() { return staticLength; }
}
