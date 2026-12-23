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
        /** Validated Minecraft resource namespace segment ({@code [a-z0-9_.-]+}). */
        RESOURCE_NAMESPACE,
        /** Validated Minecraft resource path segment ({@code [a-z0-9_./-]+}). */
        RESOURCE_PATH,
        /** Validated unquoted NBT path key segment ({@code [^\s"'.\[\]{}]+}). */
        NBT_PATH_KEY,
        /** Validated quoted NBT path key segment ({@code "prefix$(v)suffix"} / {@code 'prefix$(v)suffix'}). */
        QUOTED_NBT_PATH_KEY,
        /** Validated quoted SNBT string interpolation ({@code "prefix$(v)suffix"} / {@code 'prefix$(v)suffix'}). */
        SNBT_QUOTED_STRING,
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
    /** Optional localized span enabling zero-whole-line-expansion extraction with 1-entry caching. */
    private final LocalSpanSpec localSpan;
    /** True iff {@code ENTITY_TARGET_TEXT} / {@code SCORE_HOLDER_TEXT} may use zero-alloc direct unbox fast path. */
    private final boolean directFastPath;
    /** True iff {@code ENTITY_TARGET_TEXT} direct fast path allows strict 36-char UUIDs (false for player-only args). */
    private final boolean directAllowUuid;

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
            LocalSpanSpec localSpan
    ) {
        this(
                holeIndex, kind, sourceNode, exactVarIndex, exactVarName, staticPrefixChar,
                minIntOrLong, maxIntOrLong, minDouble, maxDouble,
                expectedRelative, expectedLocal, centerCorrect, intCoords,
                startAnchor, endAnchor, localSpan, false, false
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
            LocalSpanSpec localSpan,
            boolean directFastPath,
            boolean directAllowUuid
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
        this.localSpan = localSpan;
        this.directFastPath = directFastPath;
        this.directAllowUuid = directAllowUuid;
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
    public LocalSpanSpec localSpan() { return localSpan; }
    public boolean directFastPath() { return directFastPath; }
    public boolean directAllowUuid() { return directAllowUuid; }

    public boolean hasExactVarSlot() {
        return exactVarIndex >= 0 && exactVarName != null;
    }

    /** Returns a copy of this hole with a refined {@link HoleKind} (e.g. Blueprint promotion to {@code PARSED_VALUE}). */
    public SpineHoleSpec withKind(HoleKind newKind) {
        if (newKind == this.kind) {
            return this;
        }
        boolean keepDirect = (newKind == HoleKind.ENTITY_TARGET_TEXT
                || newKind == HoleKind.SCORE_HOLDER_TEXT
                || newKind == HoleKind.RESOURCE_PATH
                || newKind == HoleKind.RESOURCE_NAMESPACE
                || newKind == HoleKind.NBT_PATH_KEY
                || newKind == HoleKind.QUOTED_NBT_PATH_KEY
                || newKind == HoleKind.SNBT_QUOTED_STRING) && directFastPath;
        boolean keepUuid = (newKind == HoleKind.ENTITY_TARGET_TEXT) && directAllowUuid;
        return new SpineHoleSpec(
                holeIndex, newKind, sourceNode, exactVarIndex, exactVarName, staticPrefixChar,
                minIntOrLong, maxIntOrLong, minDouble, maxDouble,
                expectedRelative, expectedLocal, centerCorrect, intCoords,
                startAnchor, endAnchor, localSpan, keepDirect, keepUuid
        );
    }

    /** True iff this hole can directly unbox from {@code rawMacroArgs[varToSlot[exactVarIndex]]} without parsing. */
    public boolean usesDirectScalarUnbox() {
        if (!hasExactVarSlot()) {
            return false;
        }
        return switch (kind) {
            case INT, LONG, DOUBLE, FLOAT, BOOL, SINGLE_WORD, QUOTABLE_STRING,
                 COORD_AXIS, ROT_AXIS, NBT_NUMBER,
                 RESOURCE_NAMESPACE, RESOURCE_PATH, NBT_PATH_KEY -> true;
            case ENTITY_TARGET_TEXT, SCORE_HOLDER_TEXT -> directFastPath && staticPrefixChar == '\0';
            default -> false;
        };
    }

    /**
     * True iff this hole wraps a single template variable with static compile-time affixes
     * (e.g. {@code util/.../frames/$(frame)}, {@code "$(id)"}, {@code "k_$(idx)"}, {@code k_$(idx)})
     * and can be extracted directly without touching {@link LocalSpanSpec.LocalHoleCache} or Packrat.
     */
    public boolean usesDirectAffixUnbox() {
        if (!directFastPath || localSpan == null || localSpan.varCount() != 1) {
            return false;
        }
        return switch (kind) {
            case RESOURCE_PATH, RESOURCE_NAMESPACE, NBT_PATH_KEY -> true;
            case QUOTED_NBT_PATH_KEY, SNBT_QUOTED_STRING -> staticPrefixChar == '"' || staticPrefixChar == '\'';
            default -> false;
        };
    }

    /** True iff this hole can be extracted via direct unboxing OR localized span parsing without full-line expansion. */
    public boolean supportsDirectUnbox() {
        if (usesDirectScalarUnbox() || usesDirectAffixUnbox()) {
            return true;
        }
        if (hasExactVarSlot() && (kind == HoleKind.NBT_VALUE || kind == HoleKind.NBT_COMPOUND)) {
            return true;
        }
        return localSpan != null;
    }

    /** True iff this hole requires a 1-entry {@link LocalSpanSpec.LocalHoleCache} slot in no-full-line mode. */
    public boolean needsLocalCacheSlot() {
        if (usesDirectScalarUnbox() || usesDirectAffixUnbox()) {
            return false;
        }
        return localSpan != null;
    }

    /** Corresponding {@link MacroParamSchema.MacroParamType} for {@code IrFunction.params()}. */
    public MacroParamSchema.MacroParamType toMacroParamType() {
        return switch (kind) {
            case INT, LONG -> MacroParamSchema.MacroParamType.INT;
            case DOUBLE, COORD_AXIS -> MacroParamSchema.MacroParamType.DOUBLE;
            case FLOAT, ROT_AXIS -> MacroParamSchema.MacroParamType.FLOAT;
            case NBT_VALUE, NBT_NUMBER, NBT_COMPOUND, SNBT_QUOTED_STRING -> MacroParamSchema.MacroParamType.NBT;
            case BOOL, SINGLE_WORD, QUOTABLE_STRING, GREEDY_STRING,
                 ENTITY_TARGET_TEXT, SCORE_HOLDER_TEXT,
                 RESOURCE_NAMESPACE, RESOURCE_PATH, NBT_PATH_KEY, QUOTED_NBT_PATH_KEY -> MacroParamSchema.MacroParamType.STRING;
            case PARSED_VALUE -> MacroParamSchema.MacroParamType.ANY;
        };
    }

    public MacroParamSchema toMacroParamSchema() {
        return new MacroParamSchema(syntheticParamName, toMacroParamType());
    }
}
