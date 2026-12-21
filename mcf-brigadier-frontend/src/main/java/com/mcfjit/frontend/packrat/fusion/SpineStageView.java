package com.mcfjit.frontend.packrat.fusion;

import com.mcfjit.frontend.packrat.brigadier.OpaqueArgumentRule;
import com.mcfjit.frontend.packrat.grammar.NbtPathPackratGrammar;
import com.mcfjit.ir.model.CoordExpr;
import com.mcfjit.ir.model.Expr;
import com.mcfjit.ir.model.NbtValueExpr;
import com.mcfjit.ir.model.RotExpr;
import com.mojang.brigadier.Command;
import com.mojang.brigadier.RedirectModifier;
import com.mojang.brigadier.arguments.ArgumentType;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.context.ParsedCommandNode;
import com.mojang.brigadier.context.StringRange;
import com.mojang.brigadier.tree.CommandNode;

import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Partially-static Brigadier stage view extracted from a stabilized {@link com.mcfjit.frontend.packrat.jit.SpineIr.SpinePlan}
 * so {@link com.mcfjit.frontend.lift.BrigadierToIrLifter} can lower stabilized Packrat spines through
 * its exact same command-lifting rules with ZERO duplicated lifting code — AND can bridge any
 * non-native Vanilla or modded suffix cleanly into {@link ParameterizedChainBlueprint}.
 *
 * @param <S> Brigadier command source type
 */
public final class SpineStageView<S> {

    /**
     * Type-erased descriptor explaining how to materialize a dynamic Brigadier argument in this stage
     * directly from Phase-1's {@code holeValuesOut[]} array (zero command re-parsing).
     */
    public sealed interface DynamicArgSlot permits
            DirectHoleSlot,
            TextReparseHoleSlot,
            CoordHoleSlot,
            RotHoleSlot,
            NbtHoleSlot,
            DynamicResourceIdSlot,
            DynamicScoreRangeSlot,
            DynamicDoubleRangeSlot,
            DynamicNbtPathSlot {
        String argName();
        StringRange sampleRange();
    }

    /** Hole value in {@code holeValuesOut[holeIndex]} is ALREADY the exact Brigadier argument object. */
    public record DirectHoleSlot(String argName, StringRange sampleRange, int holeIndex) implements DynamicArgSlot {
        public DirectHoleSlot {
            Objects.requireNonNull(argName, "argName");
            Objects.requireNonNull(sampleRange, "sampleRange");
        }
    }

    /**
     * Hole value in {@code holeValuesOut[holeIndex]} is a validated raw text string (e.g. for native
     * IR {@code ENTITY_TARGET_TEXT} / {@code SCORE_HOLDER_TEXT}) that needs {@link ArgumentType#parse}
     * if this stage falls back to {@link ParameterizedChainBlueprint}.
     */
    public record TextReparseHoleSlot(
            String argName,
            StringRange sampleRange,
            int holeIndex,
            ArgumentType<?> argType
    ) implements DynamicArgSlot {
        public TextReparseHoleSlot {
            Objects.requireNonNull(argName, "argName");
            Objects.requireNonNull(sampleRange, "sampleRange");
            Objects.requireNonNull(argType, "argType");
        }
    }

    /** Partially-static 3D coordinate reconstructed directly via {@code McArgUnpacker.makeVec3Coordinates}. */
    public record CoordHoleSlot(
            String argName,
            StringRange sampleRange,
            CoordExpr coordExpr,
            boolean centerCorrect,
            boolean intCoords
    ) implements DynamicArgSlot {
        public CoordHoleSlot {
            Objects.requireNonNull(argName, "argName");
            Objects.requireNonNull(sampleRange, "sampleRange");
            Objects.requireNonNull(coordExpr, "coordExpr");
        }
    }

    /** Partially-static rotation reconstructed directly via {@code McArgUnpacker.makeRotation}. */
    public record RotHoleSlot(
            String argName,
            StringRange sampleRange,
            RotExpr rotExpr
    ) implements DynamicArgSlot {
        public RotHoleSlot {
            Objects.requireNonNull(argName, "argName");
            Objects.requireNonNull(sampleRange, "sampleRange");
            Objects.requireNonNull(rotExpr, "rotExpr");
        }
    }

    /** Partially-static SNBT expression reconstructed directly via {@code McArgUnpacker.packNbtValue}. */
    public record NbtHoleSlot(
            String argName,
            StringRange sampleRange,
            NbtValueExpr nbtExpr,
            boolean compoundOnly
    ) implements DynamicArgSlot {
        public NbtHoleSlot {
            Objects.requireNonNull(argName, "argName");
            Objects.requireNonNull(sampleRange, "sampleRange");
            Objects.requireNonNull(nbtExpr, "nbtExpr");
        }
    }

    /**
     * Partially-static Minecraft resource identifier or {@code #tag} (e.g. {@code myns:$(path)},
     * {@code $(ns):foo/bar}, {@code #myns:$(tag)}). Static sub-parts are {@link Expr.Const};
     * dynamic sub-parts are {@link Expr.MacroArg}.
     */
    public record DynamicResourceIdSlot(
            String argName,
            StringRange sampleRange,
            Expr nsExpr,
            Expr pathExpr,
            boolean isTag,
            ArgumentType<?> argType
    ) implements DynamicArgSlot {
        public DynamicResourceIdSlot {
            Objects.requireNonNull(argName, "argName");
            Objects.requireNonNull(sampleRange, "sampleRange");
            Objects.requireNonNull(nsExpr, "nsExpr");
            Objects.requireNonNull(pathExpr, "pathExpr");
            Objects.requireNonNull(argType, "argType");
        }
    }

    /**
     * Partially-static integer range (e.g. {@code $(lo)..100}, {@code 0..$(hi)}, {@code ..$(hi)},
     * {@code $(lo)..}, {@code $(lo)..$(hi)}, or exact {@code $(v)}).
     */
    public record DynamicScoreRangeSlot(
            String argName,
            StringRange sampleRange,
            Expr minExpr,
            Expr maxExpr,
            boolean hasMin,
            boolean hasMax,
            ArgumentType<?> argType
    ) implements DynamicArgSlot {
        public DynamicScoreRangeSlot {
            Objects.requireNonNull(argName, "argName");
            Objects.requireNonNull(sampleRange, "sampleRange");
            Objects.requireNonNull(argType, "argType");
        }
    }

    /**
     * Partially-static floating-point range (e.g. {@code 0.5..$(hi)}, {@code $(lo)..10.25},
     * {@code ..$(hi)}, {@code $(lo)..}, {@code $(lo)..$(hi)}, or exact {@code $(v)}).
     */
    public record DynamicDoubleRangeSlot(
            String argName,
            StringRange sampleRange,
            Expr minExpr,
            Expr maxExpr,
            boolean hasMin,
            boolean hasMax,
            ArgumentType<?> argType
    ) implements DynamicArgSlot {
        public DynamicDoubleRangeSlot {
            Objects.requireNonNull(argName, "argName");
            Objects.requireNonNull(sampleRange, "sampleRange");
            Objects.requireNonNull(argType, "argType");
        }
    }

    /**
     * Partially-static NBT path decomposed by {@link NbtPathPackratGrammar} (e.g.
     * {@code players.$(uuid).stats{hp:100}}, {@code arr[$(i)].val}, {@code items[{id:"$(id)"}]}).
     */
    public record DynamicNbtPathSlot(
            String argName,
            StringRange sampleRange,
            List<SegmentExpr> segments,
            ArgumentType<?> argType
    ) implements DynamicArgSlot {
        public DynamicNbtPathSlot {
            Objects.requireNonNull(argName, "argName");
            Objects.requireNonNull(sampleRange, "sampleRange");
            segments = List.copyOf(Objects.requireNonNull(segments, "segments"));
            Objects.requireNonNull(argType, "argType");
        }

        public sealed interface SegmentExpr permits
                StaticSeg,
                DynamicFieldKeySeg,
                DynamicIndexSeg,
                DynamicMatchObjectSeg,
                DynamicMatchElementSeg,
                DynamicRootFilterSeg {
        }

        public record StaticSeg(NbtPathPackratGrammar.PathSegment segment) implements SegmentExpr {
            public StaticSeg { Objects.requireNonNull(segment, "segment"); }
        }

        public record DynamicFieldKeySeg(Expr keyExpr, boolean quoted, boolean directUnboxedQuoted) implements SegmentExpr {
            public DynamicFieldKeySeg { Objects.requireNonNull(keyExpr, "keyExpr"); }
            public DynamicFieldKeySeg(Expr keyExpr, boolean quoted) { this(keyExpr, quoted, false); }
        }

        public record DynamicIndexSeg(Expr indexExpr) implements SegmentExpr {
            public DynamicIndexSeg { Objects.requireNonNull(indexExpr, "indexExpr"); }
        }

        public record DynamicMatchObjectSeg(Expr keyExpr, boolean quoted, NbtValueExpr filterExpr) implements SegmentExpr {
            public DynamicMatchObjectSeg {
                Objects.requireNonNull(keyExpr, "keyExpr");
                Objects.requireNonNull(filterExpr, "filterExpr");
            }
        }

        public record DynamicMatchElementSeg(NbtValueExpr filterExpr) implements SegmentExpr {
            public DynamicMatchElementSeg { Objects.requireNonNull(filterExpr, "filterExpr"); }
        }

        public record DynamicRootFilterSeg(NbtValueExpr filterExpr) implements SegmentExpr {
            public DynamicRootFilterSeg { Objects.requireNonNull(filterExpr, "filterExpr"); }
        }

        /** True iff every segment is a static or dynamic FieldKey or IndexedElement (no {@code []} / {@code {filter}}). */
        public boolean isSimpleKeyOrIndexChain() {
            if (segments.isEmpty()) return false;
            for (SegmentExpr seg : segments) {
                if (seg instanceof StaticSeg ss) {
                    if (!(ss.segment() instanceof NbtPathPackratGrammar.PathSegment.FieldKey)
                            && !(ss.segment() instanceof NbtPathPackratGrammar.PathSegment.IndexedElement)) {
                        return false;
                    }
                } else if (!(seg instanceof DynamicFieldKeySeg) && !(seg instanceof DynamicIndexSeg)) {
                    return false;
                }
            }
            return true;
        }
    }

    private final List<ParsedCommandNode<S>> nodes;
    private final String sampleExpandedInput;
    private final StringRange stageRange;
    private final CommandNode<S> rootNode;
    private final Command<S> command;
    private final RedirectModifier<S> redirectModifier;
    private final boolean forks;
    private final Map<String, Object> staticArgs;
    private final Map<String, SpineHoleSpec> dynamicHoles;
    private final Map<String, CoordExpr> dynamicCoords;
    private final Map<String, RotExpr> dynamicRots;
    private final Map<String, NbtValueExpr> dynamicNbts;
    private final Map<String, DynamicArgSlot> dynamicArgSlots;
    /** Optional pre-parsed static {@link CommandContext} when this entire terminal stage is template-invariant. */
    private final CommandContext<S> frozenLeafContextOrNull;

    public SpineStageView(
            List<ParsedCommandNode<S>> nodes,
            String sampleExpandedInput,
            StringRange stageRange,
            Map<String, Object> staticArgs,
            Map<String, SpineHoleSpec> dynamicHoles,
            Map<String, CoordExpr> dynamicCoords,
            Map<String, RotExpr> dynamicRots,
            Map<String, NbtValueExpr> dynamicNbts,
            CommandContext<S> frozenLeafContextOrNull
    ) {
        this(
                nodes, sampleExpandedInput, stageRange,
                null, null, null, false,
                staticArgs, dynamicHoles, dynamicCoords, dynamicRots, dynamicNbts,
                Map.of(), frozenLeafContextOrNull
        );
    }

    public SpineStageView(
            List<ParsedCommandNode<S>> nodes,
            String sampleExpandedInput,
            StringRange stageRange,
            CommandNode<S> rootNode,
            Command<S> command,
            RedirectModifier<S> redirectModifier,
            boolean forks,
            Map<String, Object> staticArgs,
            Map<String, SpineHoleSpec> dynamicHoles,
            Map<String, CoordExpr> dynamicCoords,
            Map<String, RotExpr> dynamicRots,
            Map<String, NbtValueExpr> dynamicNbts,
            Map<String, DynamicArgSlot> dynamicArgSlots,
            CommandContext<S> frozenLeafContextOrNull
    ) {
        this.nodes = List.copyOf(Objects.requireNonNull(nodes, "nodes"));
        this.sampleExpandedInput = Objects.requireNonNull(sampleExpandedInput, "sampleExpandedInput");
        this.stageRange = Objects.requireNonNull(stageRange, "stageRange");
        this.rootNode = rootNode;
        this.command = command;
        this.redirectModifier = redirectModifier;
        this.forks = forks;
        this.staticArgs = Map.copyOf(Objects.requireNonNull(staticArgs, "staticArgs"));
        this.dynamicHoles = Map.copyOf(Objects.requireNonNull(dynamicHoles, "dynamicHoles"));
        this.dynamicCoords = Map.copyOf(Objects.requireNonNull(dynamicCoords, "dynamicCoords"));
        this.dynamicRots = Map.copyOf(Objects.requireNonNull(dynamicRots, "dynamicRots"));
        this.dynamicNbts = Map.copyOf(Objects.requireNonNull(dynamicNbts, "dynamicNbts"));
        this.dynamicArgSlots = Map.copyOf(Objects.requireNonNull(dynamicArgSlots, "dynamicArgSlots"));
        this.frozenLeafContextOrNull = frozenLeafContextOrNull;
    }

    public List<ParsedCommandNode<S>> nodes() { return nodes; }
    public String sampleExpandedInput() { return sampleExpandedInput; }
    public StringRange stageRange() { return stageRange; }
    public CommandNode<S> rootNode() { return rootNode; }
    public Command<S> command() { return command; }
    public RedirectModifier<S> redirectModifier() { return redirectModifier; }
    public boolean forks() { return forks; }
    public boolean isStaticArg(String argName) { return staticArgs.containsKey(argName); }
    public Object staticArgValue(String argName) {
        return OpaqueArgumentRule.unwrapNullSentinel(staticArgs.get(argName));
    }
    /** Raw static arg map (preserving {@link OpaqueArgumentRule#NULL_PARSED_VALUE} for non-null map invariants). */
    public Map<String, Object> rawStaticArgs() { return staticArgs; }
    public SpineHoleSpec dynamicHole(String argName) { return dynamicHoles.get(argName); }
    public CoordExpr dynamicCoordExpr(String argName) { return dynamicCoords.get(argName); }
    public RotExpr dynamicRotExpr(String argName) { return dynamicRots.get(argName); }
    public NbtValueExpr dynamicNbtExpr(String argName) { return dynamicNbts.get(argName); }
    public Map<String, DynamicArgSlot> dynamicArgSlots() { return dynamicArgSlots; }
    public DynamicArgSlot dynamicArgSlot(String argName) { return dynamicArgSlots.get(argName); }
    public DynamicResourceIdSlot dynamicResourceId(String argName) {
        return dynamicArgSlots.get(argName) instanceof DynamicResourceIdSlot s ? s : null;
    }
    public DynamicScoreRangeSlot dynamicScoreRange(String argName) {
        return dynamicArgSlots.get(argName) instanceof DynamicScoreRangeSlot s ? s : null;
    }
    public DynamicDoubleRangeSlot dynamicDoubleRange(String argName) {
        return dynamicArgSlots.get(argName) instanceof DynamicDoubleRangeSlot s ? s : null;
    }
    public DynamicNbtPathSlot dynamicNbtPath(String argName) {
        return dynamicArgSlots.get(argName) instanceof DynamicNbtPathSlot s ? s : null;
    }
    public CommandContext<S> frozenLeafContextOrNull() { return frozenLeafContextOrNull; }
}
