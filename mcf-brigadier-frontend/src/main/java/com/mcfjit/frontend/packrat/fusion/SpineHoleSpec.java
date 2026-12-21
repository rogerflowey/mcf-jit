package com.mcfjit.frontend.packrat.fusion;

import com.mcfjit.frontend.packrat.jit.PosAnchor;
import com.mcfjit.frontend.packrat.jit.SpineIr;
import com.mcfjit.ir.model.MacroParamSchema;

import java.util.Objects;

/**
 * Immutable descriptor of a single dynamic hole extracted from a stabilized {@link SpineIr.SpinePlan}
 * for Phase-1 validation/extraction and Phase-2 Orthogonal IR v2 lowering.
 */
public final class SpineHoleSpec {

    /** Semantic/runtime type of a dynamic hole fed into Phase-2 IR-ASM via {@code __hole_k}. */
    public enum HoleKind {
        INT,
        LONG,
        DOUBLE,
        FLOAT,
        BOOL,
        SINGLE_WORD,
        QUOTABLE_STRING,
        GREEDY_STRING,
        /** Single coordinate axis ({@code double} value after optional {@code centerCorrect}). */
        COORD_AXIS,
        /** Single rotation axis ({@code float} value). */
        ROT_AXIS,
        /** General SNBT value ({@link com.mcfjit.ir.model.NbtValue} or raw tag object). */
        NBT_VALUE,
        /** Strict SNBT numeric/boolean literal (Mode-1 zero-stringify eligible for 50-key SNBT). */
        NBT_NUMBER,
        /** SNBT compound ({@link com.mcfjit.ir.model.NbtValue.NbtCompound} or raw compound tag). */
        NBT_COMPOUND,
        /** Entity selector or player/UUID target string passed to {@code EntityRef.MacroEntity}. */
        ENTITY_TARGET_TEXT,
        /** Score holder string passed to {@code ScoreHolder.MacroHolder}. */
        SCORE_HOLDER_TEXT,
        /**
         * Universal type-erased Brigadier/modded argument value parsed in Phase 1 directly into
         * its exact Brigadier Java object (or {@link com.mcfjit.frontend.packrat.brigadier.OpaqueArgumentRule#NULL_PARSED_VALUE})
         * via {@link #sourceNode()}. Works for 100% of Vanilla and third-party modded {@code ArgumentType}s.
         */
        PARSED_VALUE
    }

    private final int holeIndex;
    private final String syntheticParamName;
    private final HoleKind kind;
    private final SpineIr.SpineNode sourceNode;
    /** Exact template variable index when this hole spans strictly {@code [varStarts[v], varEnds[v])}, else {@code -1}. */
    private final int exactVarIndex;
    /** Exact template variable name when {@code exactVarIndex >= 0}, else {@code null}. */
    private final String exactVarName;
    /** Optional prefix character strictly preceding {@code exactVarIndex} (e.g. {@code '~'} or {@code '^'}), else {@code '\0'}. */
    private final char staticPrefixChar;
    private final long minIntOrLong;
    private final long maxIntOrLong;
    private final double minDouble;
    private final double maxDouble;
    private final boolean expectedRelative;
    private final boolean expectedLocal;
    private final boolean centerCorrect;
    private final boolean intCoords;
    private final PosAnchor startAnchor;
    private final PosAnchor endAnchor;
    /** True iff this hole can run boundary-aware Mode-1 isolated single-var parsing without expanding the full line. */
    private final boolean supportsDirectIsolatedParse;
    /** For Mode-1 isolated parsing: {@code true} if {@code seg[v + 1]} starts with {@code ' '}, {@code false} for EOF. */
    private final boolean isolatedHasTrailingSpace;

    public SpineHoleSpec(
            int holeIndex,
            HoleKind kind,
            SpineIr.SpineNode sourceNode,
            int exactVarIndex,
            String exactVarName,
            char staticPrefixChar,
            long minIntOrLong,
            long maxIntOrLong,
            double minDouble,
            double maxDouble,
            boolean expectedRelative,
            boolean expectedLocal,
            boolean centerCorrect,
            boolean intCoords,
            PosAnchor startAnchor,
            PosAnchor endAnchor
    ) {
        this(
                holeIndex, kind, sourceNode, exactVarIndex, exactVarName, staticPrefixChar,
                minIntOrLong, maxIntOrLong, minDouble, maxDouble,
                expectedRelative, expectedLocal, centerCorrect, intCoords,
                startAnchor, endAnchor, false, false
        );
    }

    public SpineHoleSpec(
            int holeIndex,
            HoleKind kind,
            SpineIr.SpineNode sourceNode,
            int exactVarIndex,
            String exactVarName,
            char staticPrefixChar,
            long minIntOrLong,
            long maxIntOrLong,
            double minDouble,
            double maxDouble,
            boolean expectedRelative,
            boolean expectedLocal,
            boolean centerCorrect,
            boolean intCoords,
            PosAnchor startAnchor,
            PosAnchor endAnchor,
            boolean supportsDirectIsolatedParse,
            boolean isolatedHasTrailingSpace
    ) {
        if (holeIndex < 0) {
            throw new IllegalArgumentException("holeIndex must be >= 0, got " + holeIndex);
        }
        this.holeIndex = holeIndex;
        this.syntheticParamName = "__hole_" + holeIndex;
        this.kind = Objects.requireNonNull(kind, "kind");
        this.sourceNode = Objects.requireNonNull(sourceNode, "sourceNode");
        this.exactVarIndex = exactVarIndex;
        this.exactVarName = exactVarName;
        this.staticPrefixChar = staticPrefixChar;
        this.minIntOrLong = minIntOrLong;
        this.maxIntOrLong = maxIntOrLong;
        this.minDouble = minDouble;
        this.maxDouble = maxDouble;
        this.expectedRelative = expectedRelative;
        this.expectedLocal = expectedLocal;
        this.centerCorrect = centerCorrect;
        this.intCoords = intCoords;
        this.startAnchor = startAnchor;
        this.endAnchor = endAnchor;
        this.supportsDirectIsolatedParse = supportsDirectIsolatedParse;
        this.isolatedHasTrailingSpace = isolatedHasTrailingSpace;
    }

    public int holeIndex() { return holeIndex; }
    public String syntheticParamName() { return syntheticParamName; }
    public HoleKind kind() { return kind; }
    public SpineIr.SpineNode sourceNode() { return sourceNode; }
    public int exactVarIndex() { return exactVarIndex; }
    public String exactVarName() { return exactVarName; }
    public char staticPrefixChar() { return staticPrefixChar; }
    public long minIntOrLong() { return minIntOrLong; }
    public long maxIntOrLong() { return maxIntOrLong; }
    public double minDouble() { return minDouble; }
    public double maxDouble() { return maxDouble; }
    public boolean expectedRelative() { return expectedRelative; }
    public boolean expectedLocal() { return expectedLocal; }
    public boolean centerCorrect() { return centerCorrect; }
    public boolean intCoords() { return intCoords; }
    public PosAnchor startAnchor() { return startAnchor; }
    public PosAnchor endAnchor() { return endAnchor; }
    public boolean supportsDirectIsolatedParse() { return supportsDirectIsolatedParse; }
    public boolean isolatedHasTrailingSpace() { return isolatedHasTrailingSpace; }

    public boolean hasExactVarSlot() {
        return exactVarIndex >= 0 && exactVarName != null;
    }

    /** Whether this hole supports Mode-1 zero-whole-line-stringify extraction from {@code rawMacroArgs}. */
    public boolean supportsDirectUnbox() {
        if (!hasExactVarSlot()) {
            return false;
        }
        return switch (kind) {
            case INT, LONG, DOUBLE, FLOAT, BOOL, SINGLE_WORD, QUOTABLE_STRING,
                 COORD_AXIS, ROT_AXIS, NBT_NUMBER, NBT_VALUE, NBT_COMPOUND -> true;
            case GREEDY_STRING, ENTITY_TARGET_TEXT, SCORE_HOLDER_TEXT, PARSED_VALUE ->
                    supportsDirectIsolatedParse;
        };
    }

    /** Corresponding {@link MacroParamSchema.MacroParamType} for {@code IrFunction.params()}. */
    public MacroParamSchema.MacroParamType toMacroParamType() {
        return switch (kind) {
            case INT, LONG -> MacroParamSchema.MacroParamType.INT;
            case DOUBLE, COORD_AXIS -> MacroParamSchema.MacroParamType.DOUBLE;
            case FLOAT, ROT_AXIS -> MacroParamSchema.MacroParamType.FLOAT;
            case NBT_VALUE, NBT_NUMBER, NBT_COMPOUND -> MacroParamSchema.MacroParamType.NBT;
            case BOOL, SINGLE_WORD, QUOTABLE_STRING, GREEDY_STRING,
                 ENTITY_TARGET_TEXT, SCORE_HOLDER_TEXT -> MacroParamSchema.MacroParamType.STRING;
            case PARSED_VALUE -> MacroParamSchema.MacroParamType.ANY;
        };
    }

    public MacroParamSchema toMacroParamSchema() {
        return new MacroParamSchema(syntheticParamName, toMacroParamType());
    }
}
