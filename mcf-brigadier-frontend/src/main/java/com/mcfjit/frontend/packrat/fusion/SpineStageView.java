package com.mcfjit.frontend.packrat.fusion;

import com.mcfjit.frontend.template.ArgBinder;
import com.mcfjit.ir.model.CoordExpr;
import com.mcfjit.ir.model.NbtValueExpr;
import com.mcfjit.ir.model.RotExpr;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.context.ParsedCommandNode;
import com.mojang.brigadier.context.StringRange;

import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Partially-static Brigadier stage view extracted from a stabilized {@link com.mcfjit.frontend.packrat.jit.SpineIr.SpinePlan}
 * so {@link com.mcfjit.frontend.lift.BrigadierToIrLifter} can lower stabilized Packrat spines through
 * its exact same command-lifting rules with ZERO duplicated lifting code.
 *
 * @param <S> Brigadier command source type
 */
public final class SpineStageView<S> {

    private final List<ParsedCommandNode<S>> nodes;
    private final String sampleExpandedInput;
    private final StringRange stageRange;
    private final Map<String, Object> staticArgs;
    private final Map<String, ArgBinder<S>> dynamicBinders;
    private final Map<String, CoordExpr> dynamicCoords;
    private final Map<String, RotExpr> dynamicRots;
    private final Map<String, NbtValueExpr> dynamicNbts;
    /** Optional pre-parsed static {@link CommandContext} when this entire terminal stage is template-invariant. */
    private final CommandContext<S> frozenLeafContextOrNull;

    public SpineStageView(
            List<ParsedCommandNode<S>> nodes,
            String sampleExpandedInput,
            StringRange stageRange,
            Map<String, Object> staticArgs,
            Map<String, ArgBinder<S>> dynamicBinders,
            Map<String, CoordExpr> dynamicCoords,
            Map<String, RotExpr> dynamicRots,
            Map<String, NbtValueExpr> dynamicNbts,
            CommandContext<S> frozenLeafContextOrNull
    ) {
        this.nodes = List.copyOf(Objects.requireNonNull(nodes, "nodes"));
        this.sampleExpandedInput = Objects.requireNonNull(sampleExpandedInput, "sampleExpandedInput");
        this.stageRange = Objects.requireNonNull(stageRange, "stageRange");
        this.staticArgs = Map.copyOf(Objects.requireNonNull(staticArgs, "staticArgs"));
        this.dynamicBinders = Map.copyOf(Objects.requireNonNull(dynamicBinders, "dynamicBinders"));
        this.dynamicCoords = Map.copyOf(Objects.requireNonNull(dynamicCoords, "dynamicCoords"));
        this.dynamicRots = Map.copyOf(Objects.requireNonNull(dynamicRots, "dynamicRots"));
        this.dynamicNbts = Map.copyOf(Objects.requireNonNull(dynamicNbts, "dynamicNbts"));
        this.frozenLeafContextOrNull = frozenLeafContextOrNull;
    }

    public List<ParsedCommandNode<S>> nodes() { return nodes; }
    public String sampleExpandedInput() { return sampleExpandedInput; }
    public StringRange stageRange() { return stageRange; }
    public boolean isStaticArg(String argName) { return staticArgs.containsKey(argName); }
    public Object staticArgValue(String argName) { return staticArgs.get(argName); }
    public ArgBinder<S> dynamicBinder(String argName) { return dynamicBinders.get(argName); }
    public CoordExpr dynamicCoordExpr(String argName) { return dynamicCoords.get(argName); }
    public RotExpr dynamicRotExpr(String argName) { return dynamicRots.get(argName); }
    public NbtValueExpr dynamicNbtExpr(String argName) { return dynamicNbts.get(argName); }
    public CommandContext<S> frozenLeafContextOrNull() { return frozenLeafContextOrNull; }
}
