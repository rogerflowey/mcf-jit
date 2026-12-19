package com.mcfjit.ir.pass;

import com.mcfjit.ir.analysis.EffectAnalyzer;
import com.mcfjit.ir.model.*;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Reorders adjacent pure {@link IrOp.If} guards and pure {@code AND} chains by ascending
 * runtime cost derived automatically from {@link Expr} and {@link OpDesc#queryCost()}:
 * ({@code score/dim < block < indexed selector/storage < predicate < unindexed selector < block NBT < entity NBT}).
 * Strictly never crosses {@link IrOp.CaptureResult}, {@link IrOp.ForEachEntity}, context writes,
 * or terminal guards whose match-count result is observable.
 */
public final class ConditionCostReorderPass implements IrPass {

    @Override
    public String name() {
        return "ConditionCostReorder";
    }

    @Override
    public IrPack run(IrPack pack) {
        EffectAnalyzer effects = null;
        Map<ResourceId, IrFunction> out = new LinkedHashMap<>();
        boolean anyCandidate = false;
        for (var e : pack.functions().entrySet()) {
            IrFunction fn = e.getValue();
            if (fn.kind() == FunctionKind.DYNAMIC_MACRO || !containsIf(fn.body())) {
                out.put(e.getKey(), fn);
                continue;
            }
            if (effects == null) effects = new EffectAnalyzer(pack);
            anyCandidate = true;
            out.put(e.getKey(), fn.withBody(transformRegion(fn.body(), effects)));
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

    private static Region transformRegion(Region region, EffectAnalyzer effects) {
        List<IrOp> out = new ArrayList<>(region.ops().size());
        for (IrOp op : region.ops()) {
            if (op instanceof IrOp.If g) {
                out.add(reorderIfChain(g, effects));
            } else {
                out.add(op.mapRegions(r -> transformRegion(r, effects)));
            }
        }
        return new Region(out);
    }

    private record GuardLink(Expr cond, boolean countsQuota, int sourceLine) {}

    private static IrOp.If reorderIfChain(IrOp.If root, EffectAnalyzer effects) {
        List<GuardLink> links = new ArrayList<>();
        IrOp.If cur = root;
        while (true) {
            if (!cur.elseBody().isEmpty() || cur.thenBody().isEmpty() || !cur.countsQuota()) {
                break;
            }
            if (!effects.analyzeExpr(cur.cond()).isSideEffectFree() || OpRegistry.containsImpureRng(cur.cond())) {
                break;
            }
            links.add(new GuardLink(cur.cond(), cur.countsQuota(), cur.sourceLine()));
            if (cur.thenBody().ops().size() == 1
                    && cur.thenBody().ops().get(0) instanceof IrOp.If next
                    && next.elseBody().isEmpty() && !next.thenBody().isEmpty()
                    && next.countsQuota()
                    && effects.analyzeExpr(next.cond()).isSideEffectFree()
                    && !OpRegistry.containsImpureRng(next.cond())) {
                cur = next;
            } else {
                Region innerBody = transformRegion(cur.thenBody(), effects);
                links.sort(Comparator.comparingInt(l -> exprCost(l.cond())));
                Region rebuilt = innerBody;
                for (int i = links.size() - 1; i >= 0; i--) {
                    GuardLink link = links.get(i);
                    rebuilt = Region.of(new IrOp.If(link.cond(), rebuilt, Region.EMPTY, link.countsQuota(), link.sourceLine()));
                }
                return (IrOp.If) rebuilt.ops().get(0);
            }
        }
        return new IrOp.If(
                root.cond(),
                transformRegion(root.thenBody(), effects),
                transformRegion(root.elseBody(), effects),
                root.countsQuota(),
                root.sourceLine()
        );
    }

    public static int exprCost(Expr expr) {
        if (expr instanceof Expr.Const) return 0;
        if (expr instanceof Expr.MacroArg) return 1;
        if (expr instanceof Expr.Load ld) {
            StateLoc loc = ld.loc();
            if (loc instanceof StateLoc.Local) return 0;
            if (loc instanceof StateLoc.Ctx || loc instanceof StateLoc.Score) return 1;
            if (loc instanceof StateLoc.EntityField
                    || loc instanceof StateLoc.EntityTag || loc instanceof StateLoc.Bossbar) return 5;
            if (loc instanceof StateLoc.Storage) return 25;
            if (loc instanceof StateLoc.Block) return 15;
            if (loc instanceof StateLoc.BlockPath) return 90;
            if (loc instanceof StateLoc.EntityPath ep) return entityPathCost(ep);
            throw new IllegalStateException("Unhandled StateLoc: " + loc);
        }
        if (expr instanceof Expr.HasState hs) {
            StateLoc loc = hs.loc();
            if (loc instanceof StateLoc.Score) return 1;
            if (loc instanceof StateLoc.Storage) return 25;
            if (loc instanceof StateLoc.BlockPath) return 90;
            if (loc instanceof StateLoc.EntityPath ep) return entityPathCost(ep);
            return 1;
        }
        if (expr instanceof Expr.Unary u) return exprCost(u.operand());
        if (expr instanceof Expr.Binary b) {
            return Math.max(exprCost(b.lhs()), exprCost(b.rhs()));
        }
        if (expr instanceof Expr.InRange ir) return exprCost(ir.value());
        if (expr instanceof Expr.LocalDir) return 4;
        if (expr instanceof Expr.Vec3 v) return exprCost(v.x()) + exprCost(v.y()) + exprCost(v.z());
        if (expr instanceof Expr.NbtTemplate) return 10;
        if (expr instanceof Expr.Query q) {
            if (q.desc().equals(OpRegistry.ENTITY_COUNT)
                    && !q.args().isEmpty()
                    && q.args().get(0) instanceof Expr.Const c
                    && c.value() instanceof SelectorPlan sp) {
                return selectorQueryCost(sp);
            }
            return q.desc().queryCost();
        }
        throw new IllegalStateException("Unhandled Expr: " + expr);
    }

    private static int entityPathCost(StateLoc.EntityPath ep) {
        CompiledPath p = ep.path();
        if (p == null || p.isEmpty()
                || p.segments().get(0) instanceof CompiledPath.PathSegment.FilteredCompound) {
            return 150;
        }
        return 100;
    }

    private static int selectorQueryCost(SelectorPlan sp) {
        if (sp.isSelfOnly()) {
            return 5;
        }
        if (sp.base() == SelectorPlan.SelectorBase.SELF
                || sp.base() == SelectorPlan.SelectorBase.ALL_PLAYERS
                || sp.base() == SelectorPlan.SelectorBase.NEAREST_PLAYER
                || sp.base() == SelectorPlan.SelectorBase.RANDOM_PLAYER
                || sp.base() == SelectorPlan.SelectorBase.NAMED_ENTITY) {
            return 20;
        }
        if (!sp.requiredTags().isEmpty() || (sp.entityType() != null && !sp.entityTypeNegated())) {
            return 25;
        }
        return 60;
    }
}
