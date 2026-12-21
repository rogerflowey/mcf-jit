package com.mcfjit.ir.pass;

import com.mcfjit.ir.analysis.AnalysisManager;
import com.mcfjit.ir.analysis.EffectAnalyzer;
import com.mcfjit.ir.analysis.EffectSummary;
import com.mcfjit.ir.model.*;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Generic multi-way jump formation pass (replaces IR v1's scoreboard-only {@code ScoreSwitchPass}).
 * <p>
 * Collapses maximal consecutive runs (&ge; {@value #MIN_SWITCH_ARMS} arms) of mutually exclusive
 * {@code If} checks comparing ANY pure integer {@link Expr} {@code scrutinee} against distinct
 * integer constants (optionally preceded by a shared pure guard such as {@code HasState(Score)})
 * into a single generic {@link IrOp.Switch} &rarr; OW2 ASM {@code TABLESWITCH} / {@code LOOKUPSWITCH}!
 * <p>
 * Also factors identical pure outer {@link IrOp.If} guards wrapping consecutive switch arms.
 */
public final class SwitchFormationPass implements IrPass {

    public static final int MIN_SWITCH_ARMS = 3;

    private final boolean strictQuota;

    public SwitchFormationPass() {
        this(false);
    }

    public SwitchFormationPass(boolean strictQuota) {
        this.strictQuota = strictQuota;
    }

    @Override
    public String name() {
        return "SwitchFormation";
    }

    @Override
    public IrPack run(IrPack pack) {
        return run(pack, null);
    }

    @Override
    public IrPack run(IrPack pack, AnalysisManager analyses) {
        return runOnFunction(pack, null, analyses);
    }

    @Override
    public IrPack runOnFunction(IrPack pack, ResourceId targetId, AnalysisManager analyses) {
        if (strictQuota) {
            return pack;
        }
        if (targetId != null) {
            IrFunction fn = pack.function(targetId);
            if (fn == null || fn.kind() == FunctionKind.DYNAMIC_MACRO || !containsIf(fn.body())) {
                return pack;
            }
            EffectAnalyzer effects = analyses != null ? analyses.effects(pack) : new EffectAnalyzer(pack);
            Region transformed = transformRegion(fn.body(), false, effects);
            if (transformed.equals(fn.body())) return pack;
            Map<ResourceId, IrFunction> out = new LinkedHashMap<>(pack.functions());
            out.put(targetId, fn.withBody(transformed));
            return pack.withFunctions(out);
        }
        EffectAnalyzer effects = null;
        Map<ResourceId, IrFunction> out = new LinkedHashMap<>();
        boolean anyCandidate = false;
        for (var e : pack.functions().entrySet()) {
            IrFunction fn = e.getValue();
            if (fn.kind() == FunctionKind.DYNAMIC_MACRO || !containsIf(fn.body())) {
                out.put(e.getKey(), fn);
                continue;
            }
            if (effects == null) {
                effects = analyses != null ? analyses.effects(pack) : new EffectAnalyzer(pack);
            }
            Region transformed = transformRegion(fn.body(), false, effects);
            if (!transformed.equals(fn.body())) {
                anyCandidate = true;
                out.put(e.getKey(), fn.withBody(transformed));
            } else {
                out.put(e.getKey(), fn);
            }
        }
        return anyCandidate ? pack.withFunctions(out) : pack;
    }

    private static boolean containsIf(Region r) {
        for (IrOp op : r.ops()) {
            if (op instanceof IrOp.If) return true;
            for (Region child : op.childRegions()) if (containsIf(child)) return true;
        }
        return false;
    }

    private static Region transformRegion(Region region, boolean insideCapture, EffectAnalyzer effects) {
        List<IrOp> recursed = new ArrayList<>(region.ops().size());
        for (IrOp op : region.ops()) {
            boolean childCapture = insideCapture
                    || op instanceof IrOp.CaptureResult
                    || (op instanceof IrOp.Return r && r.isRunWrapper());
            recursed.add(op.mapRegions(r -> transformRegion(r, childCapture, effects)));
        }
        // Inside CaptureResult or Return.runBody, each failed If commits (false, 0) to active stores;
        // collapsing consecutive Ifs into a Switch would skip per-arm failure store commits!
        if (insideCapture) {
            return new Region(recursed);
        }

        List<IrOp> factored = factorOuterGuards(recursed, effects);

        List<IrOp> out = new ArrayList<>(factored.size());
        int n = factored.size();
        int i = 0;
        while (i < n) {
            ArmMatch first = extractDirectArm(factored.get(i), effects);
            Set<Integer> condReadLocals = first != null
                    ? collectReadLocals(first.scrutinee(), first.commonGuard(), null)
                    : Set.of();
            if (first == null || !isArmSafe(first.body(), first.scrutineeEff(), first.guardEff(), condReadLocals, effects)) {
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
                ArmMatch next = extractDirectArm(factored.get(j), effects);
                if (next == null
                        || !next.scrutinee().equals(first.scrutinee())
                        || !Objects.equals(next.commonGuard(), first.commonGuard())
                        || seenKeys.contains(next.key())
                        || !isArmSafe(next.body(), first.scrutineeEff(), first.guardEff(), condReadLocals, effects)) {
                    break;
                }
                seenKeys.add(next.key());
                cases.add(new IrOp.SwitchCase(next.key(), next.body()));
                j++;
            }

            if (cases.size() >= MIN_SWITCH_ARMS) {
                cases.sort(Comparator.comparingInt(IrOp.SwitchCase::key));
                IrOp sw = new IrOp.Switch(first.scrutinee(), cases, Region.EMPTY, first.sourceLine());
                if (first.commonGuard() != null) {
                    out.add(new IrOp.If(first.commonGuard(), Region.of(sw), Region.EMPTY, false, first.sourceLine()));
                } else {
                    out.add(sw);
                }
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
            if (ops.get(i) instanceof IrOp.If g
                    && g.elseBody().isEmpty()
                    && g.thenBody().ops().size() == 1) {
                ArmMatch inner0 = extractDirectArm(g.thenBody().ops().get(0), effects);
                EffectSummary outerEff = effects.analyzeExpr(g.cond());
                Set<Integer> condReadLocals = inner0 != null
                        ? collectReadLocals(inner0.scrutinee(), inner0.commonGuard(), g.cond())
                        : Set.of();
                if (inner0 != null
                        && outerEff.isSideEffectFree()
                        && !OpRegistry.containsImpureRng(g.cond())
                        && isArmSafe(inner0.body(), inner0.scrutineeEff().merge(outerEff), inner0.guardEff(), condReadLocals, effects)) {
                    List<IrOp.SwitchCase> cases = new ArrayList<>();
                    Set<Integer> seenKeys = new HashSet<>();
                    cases.add(new IrOp.SwitchCase(inner0.key(), inner0.body()));
                    seenKeys.add(inner0.key());

                    int j = i + 1;
                    while (j < n) {
                        if (!(ops.get(j) instanceof IrOp.If gn)
                                || !gn.elseBody().isEmpty()
                                || !gn.cond().equals(g.cond())
                                || gn.thenBody().ops().size() != 1) {
                            break;
                        }
                        ArmMatch next = extractDirectArm(gn.thenBody().ops().get(0), effects);
                        if (next == null
                                || !next.scrutinee().equals(inner0.scrutinee())
                                || !Objects.equals(next.commonGuard(), inner0.commonGuard())
                                || seenKeys.contains(next.key())
                                || !isArmSafe(next.body(), inner0.scrutineeEff().merge(outerEff), inner0.guardEff(), condReadLocals, effects)) {
                            break;
                        }
                        seenKeys.add(next.key());
                        cases.add(new IrOp.SwitchCase(next.key(), next.body()));
                        j++;
                    }
                    if (cases.size() >= MIN_SWITCH_ARMS) {
                        cases.sort(Comparator.comparingInt(IrOp.SwitchCase::key));
                        IrOp sw = new IrOp.Switch(inner0.scrutinee(), cases, Region.EMPTY, inner0.sourceLine());
                        Region inner = inner0.commonGuard() != null
                                ? Region.of(new IrOp.If(inner0.commonGuard(), Region.of(sw), Region.EMPTY, false, inner0.sourceLine()))
                                : Region.of(sw);
                        out.add(new IrOp.If(g.cond(), inner, Region.EMPTY, g.countsQuota(), g.sourceLine()));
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

    private record ArmMatch(
            Expr commonGuard,
            Expr scrutinee,
            int key,
            Region body,
            EffectSummary scrutineeEff,
            EffectSummary guardEff,
            int sourceLine
    ) {}

    private static ArmMatch extractDirectArm(IrOp op, EffectAnalyzer effects) {
        if (!(op instanceof IrOp.If g)) return null;
        if (!g.elseBody().isEmpty() || g.thenBody().isEmpty()) return null;

        Expr guard = null;
        Expr eqTest = g.cond();
        if (eqTest instanceof Expr.Binary and && and.op() == Expr.BinaryOp.AND) {
            guard = and.lhs();
            eqTest = and.rhs();
        }

        Expr scrutinee = null;
        Integer key = null;
        if (eqTest instanceof Expr.Binary eq && eq.op() == Expr.BinaryOp.EQ) {
            if (eq.rhs() instanceof Expr.Const c && c.type() == ValueType.INT && eq.lhs().type() == ValueType.INT) {
                scrutinee = eq.lhs();
                key = c.asInt();
            } else if (eq.lhs() instanceof Expr.Const c && c.type() == ValueType.INT && eq.rhs().type() == ValueType.INT) {
                scrutinee = eq.rhs();
                key = c.asInt();
            }
        } else if (eqTest instanceof Expr.InRange ir
                && ir.range().min() != null && ir.range().min().equals(ir.range().max())
                && ir.value().type() == ValueType.INT) {
            scrutinee = ir.value();
            key = ir.range().min();
        }

        if (scrutinee == null || key == null) return null;

        // Disallow multi-entity or macro score holders as static switch scrutinee
        if (scrutinee instanceof Expr.Load ld && ld.loc() instanceof StateLoc.Score sc) {
            if (!(sc.slot().holder() instanceof ScoreHolder.Named || sc.slot().holder() instanceof ScoreHolder.SelfEntity)) {
                return null;
            }
        }

        EffectSummary sEff = effects.analyzeExpr(scrutinee);
        EffectSummary gEff = guard != null ? effects.analyzeExpr(guard) : EffectSummary.PURE;
        if (!sEff.isSideEffectFree() || !gEff.isSideEffectFree()
                || OpRegistry.containsImpureRng(scrutinee)
                || (guard != null && OpRegistry.containsImpureRng(guard))) {
            return null;
        }

        return new ArmMatch(guard, scrutinee, key, g.thenBody(), sEff, gEff, g.sourceLine());
    }

    private static Set<Integer> collectReadLocals(Expr scrutinee, Expr guard, Expr outerCond) {
        Set<Integer> locals = new HashSet<>();
        if (scrutinee != null) IrTraversal.collectUsedLocals(scrutinee, locals);
        if (guard != null) IrTraversal.collectUsedLocals(guard, locals);
        if (outerCond != null) IrTraversal.collectUsedLocals(outerCond, locals);
        return locals;
    }

    private static boolean writesAnyLocal(Region region, Set<Integer> locals) {
        if (locals == null || locals.isEmpty()) return false;
        boolean[] writes = new boolean[1];
        IrTraversal.forEachOp(region, op -> {
            if (writes[0]) return;
            if (op instanceof IrOp.WriteState ws && ws.target() instanceof StateLoc.Local l) {
                if (locals.contains(l.id())) writes[0] = true;
            } else if (op instanceof IrOp.Intrinsic intr && intr.dstLocal() >= 0) {
                if (locals.contains(intr.dstLocal())) writes[0] = true;
            } else if (op instanceof IrOp.ForEachEntity f) {
                if (locals.contains(f.elemLocal())) writes[0] = true;
            }
        });
        return writes[0];
    }

    private static boolean isArmSafe(
            Region body,
            EffectSummary scrutineeEff,
            EffectSummary guardEff,
            Set<Integer> condReadLocals,
            EffectAnalyzer effects
    ) {
        if (alwaysReturns(body)) return true;
        if (writesAnyLocal(body, condReadLocals)) return false;
        EffectSummary eff = effects.analyzeRegion(body);
        if (eff.opaqueWorldBarrier()) return false;
        if (eff.conflictsWith(scrutineeEff)) return false;
        return !eff.conflictsWith(guardEff);
    }

    private static boolean alwaysReturns(Region region) {
        for (IrOp op : region.ops()) {
            if (op instanceof IrOp.Return) return true;
            if (op instanceof IrOp.CaptureResult cr && alwaysReturns(cr.body())) return true;
            if (op instanceof IrOp.If g && !g.elseBody().isEmpty()
                    && alwaysReturns(g.thenBody()) && alwaysReturns(g.elseBody())) {
                return true;
            }
        }
        return false;
    }
}
