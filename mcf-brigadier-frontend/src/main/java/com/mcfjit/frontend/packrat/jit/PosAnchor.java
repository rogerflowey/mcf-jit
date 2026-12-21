package com.mcfjit.frontend.packrat.jit;

import java.util.Objects;

/**
 * Immutable coordinate anchor expressing a parse position relative to a static template segment
 * ({@code segStarts[segIdx] + localOffset}) or to end-of-input lookahead ({@code rawLength() + 1}).
 * <p>
 * Pairs with {@link #emptyVarsInRange} so empty variable slots ({@code varStarts[j] == varEnds[j]})
 * sitting on or inside a rule's boundary/lookahead are guarded explicitly at runtime
 * ({@code if (varStarts[j] != varEnds[j]) deopt}), eliminating empty-variable boundary ambiguity.
 */
public record PosAnchor(int segIdx, int localOffset, boolean isEofPlusOne) {

    public static final PosAnchor EOF_PLUS_ONE = new PosAnchor(-1, 0, true);
    public static final int[] EMPTY_VARS = new int[0];

    public PosAnchor {
        if (isEofPlusOne) {
            if (segIdx != -1 || localOffset != 0) {
                throw new IllegalArgumentException(
                        "EOF+1 anchor must use segIdx=-1, localOffset=0; got (" + segIdx + ", " + localOffset + ")");
            }
        } else {
            if (segIdx < 0) {
                throw new IllegalArgumentException("segIdx must be >= 0, got " + segIdx);
            }
            if (localOffset < 0) {
                throw new IllegalArgumentException("localOffset must be >= 0, got " + localOffset);
            }
        }
    }

    /** Resolves this anchor against a concrete expansion's {@code segStarts} and {@code inputLength}. */
    public int resolve(int[] segStarts, int inputLength) {
        return isEofPlusOne ? (inputLength + 1) : (segStarts[segIdx] + localOffset);
    }

    /**
     * Resolves a START anchor for span {@code [startPos, endPos)} inside the template layout.
     * Returns {@code null} if {@code startPos} sits strictly inside a non-empty variable slot.
     * When empty variable(s) sit at {@code startPos} and {@code endPos > startPos}, selects the
     * rightmost static segment covering {@code startPos} (gluing the start immediately after any
     * preceding empty variables); when {@code endPos <= startPos}, selects the leftmost segment.
     */
    public static PosAnchor anchorStart(
            int startPos,
            int endPos,
            int[] segStarts,
            int[] varStarts,
            int[] varEnds,
            int inputLength
    ) {
        validateLayout(segStarts, varStarts, varEnds, inputLength);
        if (startPos < 0 || startPos > inputLength) {
            return null;
        }
        if (isStrictlyInsideNonEmptyVar(startPos, varStarts, varEnds)) {
            return null;
        }
        int segCount = segStarts.length;
        if (endPos > startPos) {
            for (int i = segCount - 1; i >= 0; i--) {
                int s = segStarts[i];
                int e = segEnd(i, varStarts, inputLength);
                if (s <= startPos && startPos <= e) {
                    return new PosAnchor(i, startPos - s, false);
                }
            }
        } else {
            for (int i = 0; i < segCount; i++) {
                int s = segStarts[i];
                int e = segEnd(i, varStarts, inputLength);
                if (s <= startPos && startPos <= e) {
                    return new PosAnchor(i, startPos - s, false);
                }
            }
        }
        return null;
    }

    /**
     * Resolves an END anchor for span {@code [startPos, endPos)} inside the template layout.
     * Returns {@code null} if {@code endPos} sits strictly inside a non-empty variable slot.
     * When empty variable(s) sit at {@code endPos} and {@code endPos > startPos}, selects the
     * leftmost static segment covering {@code endPos} (gluing the end immediately before any
     * trailing empty variables); when {@code endPos <= startPos}, selects the rightmost segment.
     */
    public static PosAnchor anchorEnd(
            int startPos,
            int endPos,
            int[] segStarts,
            int[] varStarts,
            int[] varEnds,
            int inputLength
    ) {
        validateLayout(segStarts, varStarts, varEnds, inputLength);
        if (endPos < 0 || endPos > inputLength) {
            return null;
        }
        if (isStrictlyInsideNonEmptyVar(endPos, varStarts, varEnds)) {
            return null;
        }
        int segCount = segStarts.length;
        if (endPos > startPos) {
            for (int i = 0; i < segCount; i++) {
                int s = segStarts[i];
                int e = segEnd(i, varStarts, inputLength);
                if (s <= endPos && endPos <= e) {
                    return new PosAnchor(i, endPos - s, false);
                }
            }
        } else {
            for (int i = segCount - 1; i >= 0; i--) {
                int s = segStarts[i];
                int e = segEnd(i, varStarts, inputLength);
                if (s <= endPos && endPos <= e) {
                    return new PosAnchor(i, endPos - s, false);
                }
            }
        }
        return null;
    }

    /**
     * Resolves a sound maximum-lookahead anchor for a rule ending at {@code endPos} whose observed
     * examination reached {@code examinedEnd} (exclusive).
     * <p>
     * Soundness requirement: lookahead characters {@code [endPos, examinedEnd)} MUST NOT cross into
     * any non-empty variable slot (any empty variables sitting inside {@code [endPos, examinedEnd)}
     * are guarded via {@link #emptyVarsInRange}). Returns {@code null} if lookahead crossed a
     * non-empty variable slot.
     */
    public static PosAnchor anchorLookahead(
            PosAnchor endAnchor,
            int endPos,
            int examinedEnd,
            int[] segStarts,
            int[] varStarts,
            int[] varEnds,
            int inputLength
    ) {
        validateLayout(segStarts, varStarts, varEnds, inputLength);
        if (endAnchor == null || endAnchor.isEofPlusOne()) {
            return null;
        }
        if (examinedEnd <= endPos) {
            return endAnchor;
        }
        if (examinedEnd > inputLength + 1) {
            return null;
        }
        int lookaheadLimit = Math.min(examinedEnd, inputLength);
        if (touchesAnyNonEmptyVar(endPos, lookaheadLimit, varStarts, varEnds)) {
            return null;
        }
        if (examinedEnd == inputLength + 1) {
            // Also verify no non-empty variable sits anywhere between endPos and EOF.
            for (int j = 0; j < varStarts.length; j++) {
                if (varStarts[j] < varEnds[j] && varEnds[j] > endPos) {
                    return null;
                }
            }
            return EOF_PLUS_ONE;
        }
        int segCount = segStarts.length;
        for (int i = endAnchor.segIdx(); i < segCount; i++) {
            int s = segStarts[i];
            int e = segEnd(i, varStarts, inputLength);
            if (s <= examinedEnd && examinedEnd <= e) {
                return new PosAnchor(i, examinedEnd - s, false);
            }
        }
        return null;
    }

    /**
     * Collects every empty variable index {@code j} ({@code varStarts[j] == varEnds[j]}) that sits
     * inside or on the boundary of {@code [startInclusive, endExclusive)}.
     * <p>
     * For zero-width spans ({@code endExclusive <= startInclusive}), includes empty variables with
     * {@code varStarts[j] == startInclusive}. For positive-width spans, includes empty variables
     * with {@code startInclusive <= varStarts[j] && varStarts[j] < endExclusive}.
     */
    public static int[] emptyVarsInRange(
            int startInclusive,
            int endExclusive,
            int[] varStarts,
            int[] varEnds
    ) {
        Objects.requireNonNull(varStarts, "varStarts");
        Objects.requireNonNull(varEnds, "varEnds");
        int k = varStarts.length;
        if (k == 0) {
            return EMPTY_VARS;
        }
        int count = 0;
        if (endExclusive <= startInclusive) {
            for (int j = 0; j < k; j++) {
                if (varStarts[j] == varEnds[j] && varStarts[j] == startInclusive) {
                    count++;
                }
            }
            if (count == 0) {
                return EMPTY_VARS;
            }
            int[] out = new int[count];
            int idx = 0;
            for (int j = 0; j < k; j++) {
                if (varStarts[j] == varEnds[j] && varStarts[j] == startInclusive) {
                    out[idx++] = j;
                }
            }
            return out;
        }

        for (int j = 0; j < k; j++) {
            if (varStarts[j] == varEnds[j] && startInclusive <= varStarts[j] && varStarts[j] < endExclusive) {
                count++;
            }
        }
        if (count == 0) {
            return EMPTY_VARS;
        }
        int[] out = new int[count];
        int idx = 0;
        for (int j = 0; j < k; j++) {
            if (varStarts[j] == varEnds[j] && startInclusive <= varStarts[j] && varStarts[j] < endExclusive) {
                out[idx++] = j;
            }
        }
        return out;
    }

    /** Returns {@code true} iff {@code pos} lies strictly inside a non-empty variable slot. */
    public static boolean isStrictlyInsideNonEmptyVar(int pos, int[] varStarts, int[] varEnds) {
        for (int j = 0; j < varStarts.length; j++) {
            if (varStarts[j] < pos && pos < varEnds[j]) {
                return true;
            }
        }
        return false;
    }

    /** Returns {@code true} iff {@code [startInclusive, endExclusive)} overlaps any non-empty variable slot. */
    public static boolean touchesAnyNonEmptyVar(
            int startInclusive,
            int endExclusive,
            int[] varStarts,
            int[] varEnds
    ) {
        if (endExclusive <= startInclusive) {
            return isStrictlyInsideNonEmptyVar(startInclusive, varStarts, varEnds);
        }
        for (int j = 0; j < varStarts.length; j++) {
            if (varStarts[j] < varEnds[j] && varStarts[j] < endExclusive && varEnds[j] > startInclusive) {
                return true;
            }
        }
        return false;
    }

    /** Returns {@code true} iff {@code [startInclusive, endExclusive)} touches any variable slot (empty or non-empty). */
    public static boolean touchesAnyVar(
            int startInclusive,
            int endExclusive,
            int[] varStarts,
            int[] varEnds
    ) {
        if (endExclusive <= startInclusive) {
            for (int j = 0; j < varStarts.length; j++) {
                if (varStarts[j] <= startInclusive && startInclusive <= varEnds[j]) {
                    return true;
                }
            }
            return false;
        }
        for (int j = 0; j < varStarts.length; j++) {
            int vs = varStarts[j];
            int ve = varEnds[j];
            if (vs == ve) {
                if (startInclusive <= vs && vs < endExclusive) {
                    return true;
                }
            } else if (vs < endExclusive && ve > startInclusive) {
                return true;
            }
        }
        return false;
    }

    /** Returns the exclusive end offset of static template segment {@code segIdx}. */
    public static int segEnd(int segIdx, int[] varStarts, int inputLength) {
        return segIdx < varStarts.length ? varStarts[segIdx] : inputLength;
    }

    /** Returns the index of the non-empty variable slot strictly containing {@code pos}, or {@code -1}. */
    public static int enclosingNonEmptyVar(int pos, int[] varStarts, int[] varEnds) {
        for (int j = 0; j < varStarts.length; j++) {
            if (varStarts[j] < pos && pos < varEnds[j]) {
                return j;
            }
        }
        return -1;
    }

    private static void validateLayout(int[] segStarts, int[] varStarts, int[] varEnds, int inputLength) {
        Objects.requireNonNull(segStarts, "segStarts");
        Objects.requireNonNull(varStarts, "varStarts");
        Objects.requireNonNull(varEnds, "varEnds");
        if (varStarts.length != varEnds.length) {
            throw new IllegalArgumentException("varStarts.length != varEnds.length");
        }
        if (segStarts.length != varStarts.length + 1) {
            throw new IllegalArgumentException("segStarts.length must be varStarts.length + 1");
        }
        if (inputLength < 0) {
            throw new IllegalArgumentException("inputLength must be >= 0, got " + inputLength);
        }
    }
}
