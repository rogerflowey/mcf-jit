package com.mcfjit.ir.pass;

import com.mcfjit.ir.analysis.EffectAnalyzer;
import com.mcfjit.ir.analysis.EffectSummary;
import com.mcfjit.ir.analysis.ScoreEffect;
import com.mcfjit.ir.model.*;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Converts maximal consecutive linear score-dispatch runs (&ge; 3 arms) targeting the same
 * {@link ScoreSlot} with distinct exact integer keys into an {@link IrOp.ScoreSwitch}
 * (which lowers to JVM {@code TABLESWITCH} / {@code LOOKUPSWITCH}).
 * <p>
 * Soundness invariant: an arm may join a switch ONLY IF either:
 * <ul>
 *   <li>it unconditionally returns ({@link IrOp.ReturnOp}), OR</li>
 *   <li>it has no opaque world barrier and does NOT write the switched {@link ScoreSlot}</li>
 * </ul>
 * Also factors identical pure outer {@link IrOp.GuardScope}s wrapping consecutive score-dispatch arms
 * (e.g., {@code execute unless score @s delay matches 1.. run execute if score @s id matches N ...}).
 */
public final class ScoreSwitchPass implements IrPass {

    public static final int MIN_SWITCH_ARMS = 3;

    @Override
    public String name() {
        return "ScoreSwitch";
    }

    @Override
    public IrPack run(IrPack pack) {
        EffectAnalyzer effects = new EffectAnalyzer(pack);
        Map<ResourceId, IrFunction> out = new LinkedHashMap<>();
        for (var e : pack.functions().entrySet()) {
            IrFunction fn = e.getValue();
            if (fn.kind() == FunctionKind.DYNAMIC_MACRO) {
                out.put(e.getKey(), fn);
                continue;
            }
            out.put(e.getKey(), fn.withBody(transformRegion(fn.body(), effects)));
        }
        return pack.withFunctions(out);
    }

    private static Region transformRegion(Region region, EffectAnalyzer effects) {
        // First recurse into nested scopes
        List<IrOp> recursed = new ArrayList<>(region.ops().size());
        for (IrOp op : region.ops()) {
            recursed.add(recurseChild(op, effects));
        }

        // Factor identical pure outer guards wrapping consecutive score-match arms (e.g. guns_plus_plus select.mcfunction)
        List<IrOp> factored = factorOuterGuards(recursed, effects);

        // Collapse maximal runs >= MIN_SWITCH_ARMS of exact ScoreMatches guards into ScoreSwitch
        List<IrOp> out = new ArrayList<>(factored.size());
        int n = factored.size();
        int i = 0;
        while (i < n) {
            ArmMatch first = extractDirectArm(factored.get(i));
            if (first == null || !isArmSafeForSlot(first.body(), first.slot(), effects)) {
                out.add(factored.get(i));
                i++;
                continue;
            }

            List<IrOp.SwitchCase> cases = new ArrayList<>();
            Set<Integer> seenKeys = new HashSet<>();
            cases.add(new IrOp.SwitchCase(first.key(), first.body()));
            seenKeys.add(first.key());

            int j = i + 1;
            while (j < n) {
                ArmMatch next = extractDirectArm(factored.get(j));
                if (next == null
                        || !next.slot().equals(first.slot())
                        || seenKeys.contains(next.key())
                        || !isArmSafeForSlot(next.body(), first.slot(), effects)) {
                    break;
                }
                seenKeys.add(next.key());
                cases.add(new IrOp.SwitchCase(next.key(), next.body()));
                j++;
            }

            if (cases.size() >= MIN_SWITCH_ARMS) {
                cases.sort(Comparator.comparingInt(IrOp.SwitchCase::key));
                out.add(new IrOp.ScoreSwitch(first.slot(), cases, Region.EMPTY, first.sourceLine()));
                i = j;
            } else {
                out.add(factored.get(i));
                i++;
            }
        }
        return new Region(out);
    }

    private static List<IrOp> factorOuterGuards(List<IrOp> ops, EffectAnalyzer effects) {
        List<IrOp> out = new ArrayList<>(ops.size());
        int n = ops.size();
        int i = 0;
        while (i < n) {
            if (ops.get(i) instanceof IrOp.GuardScope g
                    && g.elseBody().isEmpty()
                    && g.thenBody().ops().size() == 1) {
                ArmMatch inner0 = extractDirectArm(g.thenBody().ops().get(0));
                EffectSummary outerCondEff = effects.analyzeCond(g.cond());
                if (inner0 != null
                        && outerCondEff.isSideEffectFree()
                        && isArmSafeForSlotAndOuter(inner0.body(), inner0.slot(), outerCondEff, effects)) {
                    List<IrOp.SwitchCase> cases = new ArrayList<>();
                    Set<Integer> seenKeys = new HashSet<>();
                    cases.add(new IrOp.SwitchCase(inner0.key(), inner0.body()));
                    seenKeys.add(inner0.key());

                    int j = i + 1;
                    while (j < n) {
                        if (!(ops.get(j) instanceof IrOp.GuardScope gn)
                                || !gn.elseBody().isEmpty()
                                || gn.negated() != g.negated()
                                || !gn.cond().equals(g.cond())
                                || gn.thenBody().ops().size() != 1) {
                            break;
                        }
                        ArmMatch next = extractDirectArm(gn.thenBody().ops().get(0));
                        if (next == null
                                || !next.slot().equals(inner0.slot())
                                || seenKeys.contains(next.key())
                                || !isArmSafeForSlotAndOuter(next.body(), inner0.slot(), outerCondEff, effects)) {
                            break;
                        }
                        seenKeys.add(next.key());
                        cases.add(new IrOp.SwitchCase(next.key(), next.body()));
                        j++;
                    }
                    if (cases.size() >= MIN_SWITCH_ARMS) {
                        cases.sort(Comparator.comparingInt(IrOp.SwitchCase::key));
                        IrOp.ScoreSwitch sw = new IrOp.ScoreSwitch(inner0.slot(), cases, Region.EMPTY, inner0.sourceLine());
                        out.add(new IrOp.GuardScope(g.cond(), g.negated(), Region.of(sw), Region.EMPTY, g.sourceLine()));
                        i = j;
                        continue;
                    }
                }
            }
            out.add(ops.get(i));
            i++;
        }
        return out;
    }

    private record ArmMatch(ScoreSlot slot, int key, Region body, int sourceLine) {}

    private static ArmMatch extractDirectArm(IrOp op) {
        if (!(op instanceof IrOp.GuardScope g)) return null;
        if (g.negated() || !g.elseBody().isEmpty() || g.thenBody().isEmpty()) return null;
        if (!(g.cond() instanceof CondExpr.ScoreMatches sm)) return null;
        ScoreRange r = sm.range();
        if (r.min() == null || !r.min().equals(r.max())) return null;
        // Only switch on static Named or SelfEntity slots (not @e[...] or macro holders)
        if (!(sm.slot().holder() instanceof ScoreHolder.Named || sm.slot().holder() instanceof ScoreHolder.SelfEntity)) {
            return null;
        }
        return new ArmMatch(sm.slot(), r.min(), g.thenBody(), g.sourceLine());
    }

    private static boolean isArmSafeForSlot(Region body, ScoreSlot slot, EffectAnalyzer effects) {
        if (alwaysReturns(body)) return true;
        EffectSummary eff = effects.analyzeRegion(body);
        if (eff.opaqueWorldBarrier()) return false;
        return !eff.scores().conflictsWith(ScoreEffect.readSlot(slot));
    }

    private static boolean isArmSafeForSlotAndOuter(
            Region body,
            ScoreSlot slot,
            EffectSummary outerCondEff,
            EffectAnalyzer effects
    ) {
        if (alwaysReturns(body)) return true;
        EffectSummary eff = effects.analyzeRegion(body);
        if (eff.opaqueWorldBarrier()) return false;
        if (eff.scores().conflictsWith(ScoreEffect.readSlot(slot))) return false;
        return !eff.conflictsWith(outerCondEff);
    }

    private static boolean alwaysReturns(Region region) {
        for (IrOp op : region.ops()) {
            if (op instanceof IrOp.ReturnOp) return true;
            if (op instanceof IrOp.CtxScope c && alwaysReturns(c.body())) return true;
            if (op instanceof IrOp.StoreScope s && alwaysReturns(s.body())) return true;
            if (op instanceof IrOp.GuardScope g && !g.elseBody().isEmpty()
                    && alwaysReturns(g.thenBody()) && alwaysReturns(g.elseBody())) {
                return true;
            }
        }
        return false;
    }

    private static IrOp recurseChild(IrOp op, EffectAnalyzer effects) {
        return switch (op) {
            case IrOp.CtxScope c -> new IrOp.CtxScope(c.delta(), transformRegion(c.body(), effects), c.sourceLine());
            case IrOp.ForkScope f -> new IrOp.ForkScope(f.selector(), f.atEntity(), f.snapshotRequired(), f.onRelation(), transformRegion(f.body(), effects), f.sourceLine());
            case IrOp.GuardScope g -> new IrOp.GuardScope(g.cond(), g.negated(), transformRegion(g.thenBody(), effects), transformRegion(g.elseBody(), effects), g.sourceLine());
            case IrOp.StoreScope s -> new IrOp.StoreScope(s.mode(), s.target(), transformRegion(s.body(), effects), s.sourceLine());
            case IrOp.TailLoop t -> new IrOp.TailLoop(t.continueCond(), t.stepDelta(), t.blockQuotaWeight(), transformRegion(t.body(), effects), t.propagateReturn(), t.sourceLine());
            case IrOp.ScoreSwitch sw -> new IrOp.ScoreSwitch(
                    sw.slot(),
                    sw.cases().stream().map(c -> new IrOp.SwitchCase(c.key(), transformRegion(c.body(), effects))).toList(),
                    transformRegion(sw.defaultBody(), effects),
                    sw.sourceLine());
            case IrOp.ReturnOp r -> r.isRunWrapper()
                    ? new IrOp.ReturnOp(r.value(), r.isFail(), true, transformRegion(r.runBody(), effects), r.sourceLine())
                    : r;
            default -> op;
        };
    }
}
