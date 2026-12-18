package com.mcfjit.ir.pass;

import com.mcfjit.ir.analysis.EffectAnalyzer;
import com.mcfjit.ir.model.*;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Reorders adjacent pure condition checks by ascending Minecraft runtime cost
 * ({@code score < predicate < storage < block < entity data < entity selector}),
 * strictly never crossing {@link IrOp.StoreScope}, {@link IrOp.CtxScope}, {@link IrOp.ForkScope},
 * or terminal {@code if} guards whose match-count result is observable.
 */
public final class ConditionCostReorderPass implements IrPass {

    @Override
    public String name() {
        return "ConditionCostReorder";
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
        List<IrOp> out = new ArrayList<>(region.ops().size());
        for (IrOp op : region.ops()) {
            out.add(transformOp(op, effects));
        }
        return new Region(out);
    }

    private static IrOp transformOp(IrOp op, EffectAnalyzer effects) {
        return switch (op) {
            case IrOp.GuardScope g -> reorderGuardChain(g, effects);
            case IrOp.CtxScope c -> new IrOp.CtxScope(c.delta(), transformRegion(c.body(), effects), c.sourceLine());
            case IrOp.ForkScope f -> new IrOp.ForkScope(f.selector(), f.atEntity(), f.snapshotRequired(), f.onRelation(), transformRegion(f.body(), effects), f.sourceLine());
            case IrOp.StoreScope s -> new IrOp.StoreScope(s.mode(), s.target(), transformRegion(s.body(), effects), s.sourceLine());
            case IrOp.TailLoop t -> new IrOp.TailLoop(reorderCond(t.continueCond(), effects), t.stepDelta(), t.blockQuotaWeight(), transformRegion(t.body(), effects), t.propagateReturn(), t.sourceLine());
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

    private record GuardLink(CondExpr cond, boolean negated, int sourceLine) {}

    private static IrOp.GuardScope reorderGuardChain(IrOp.GuardScope root, EffectAnalyzer effects) {
        // Collect consecutive pure GuardScopes that have empty elseBody and non-empty thenBody
        List<GuardLink> links = new ArrayList<>();
        IrOp.GuardScope cur = root;
        while (true) {
            if (!cur.elseBody().isEmpty() || cur.thenBody().isEmpty()) {
                // Terminal guard or has else branch — do not pull into reorder chain
                break;
            }
            if (!effects.analyzeCond(cur.cond()).isSideEffectFree()) {
                break;
            }
            links.add(new GuardLink(reorderCond(cur.cond(), effects), cur.negated(), cur.sourceLine()));
            if (cur.thenBody().ops().size() == 1 && cur.thenBody().ops().get(0) instanceof IrOp.GuardScope next
                    && next.elseBody().isEmpty() && !next.thenBody().isEmpty()
                    && effects.analyzeCond(next.cond()).isSideEffectFree()) {
                cur = next;
            } else {
                // End of chain; cur.thenBody() is the innermost body
                Region innerBody = transformRegion(cur.thenBody(), effects);
                links.sort(Comparator.comparingInt(l -> condCost(l.cond())));
                Region rebuilt = innerBody;
                for (int i = links.size() - 1; i >= 0; i--) {
                    GuardLink link = links.get(i);
                    rebuilt = Region.of(new IrOp.GuardScope(link.cond(), link.negated(), rebuilt, Region.EMPTY, link.sourceLine()));
                }
                return (IrOp.GuardScope) rebuilt.ops().get(0);
            }
        }
        return new IrOp.GuardScope(
                reorderCond(root.cond(), effects),
                root.negated(),
                transformRegion(root.thenBody(), effects),
                transformRegion(root.elseBody(), effects),
                root.sourceLine()
        );
    }

    private static CondExpr reorderCond(CondExpr cond, EffectAnalyzer effects) {
        if (cond instanceof CondExpr.And and) {
            boolean allPure = true;
            for (CondExpr t : and.terms()) {
                if (!effects.analyzeCond(t).isSideEffectFree()) {
                    allPure = false;
                    break;
                }
            }
            if (allPure) {
                List<CondExpr> sorted = new ArrayList<>(and.terms().size());
                for (CondExpr t : and.terms()) sorted.add(reorderCond(t, effects));
                sorted.sort(Comparator.comparingInt(ConditionCostReorderPass::condCost));
                return new CondExpr.And(sorted);
            }
        } else if (cond instanceof CondExpr.Not n) {
            return new CondExpr.Not(reorderCond(n.inner(), effects));
        }
        return cond;
    }

    public static int condCost(CondExpr cond) {
        return switch (cond) {
            case CondExpr.AlwaysTrue ignored -> 0;
            case CondExpr.AlwaysFalse ignored -> 0;
            case CondExpr.ScoreMatches ignored -> 1;
            case CondExpr.ScoreCompare ignored -> 1;
            case CondExpr.PredicateRef ignored -> 3;
            case CondExpr.InDimension ignored -> 1;
            case CondExpr.StorageExists ignored -> 5;
            case CondExpr.Loaded ignored -> 10;
            case CondExpr.BlockMatches ignored -> 15;
            case CondExpr.ItemsMatch ignored -> 25;
            case CondExpr.EntityDataExists ignored -> 30;
            case CondExpr.EntityExists ee -> ee.selector().isSelfOnly() ? 5 : 50;
            case CondExpr.Not n -> condCost(n.inner());
            case CondExpr.And a -> a.terms().stream().mapToInt(ConditionCostReorderPass::condCost).sum();
            case CondExpr.Or o -> o.terms().stream().mapToInt(ConditionCostReorderPass::condCost).sum();
        };
    }
}
