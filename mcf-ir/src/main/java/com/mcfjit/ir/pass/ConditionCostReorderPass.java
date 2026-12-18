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
 * ({@code score/dim < predicate < storage < loaded < block < items < entity data < entity selector}).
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
        return switch (expr) {
            case Expr.Const ignored -> 0;
            case Expr.MacroArg ignored -> 1;
            case Expr.Load ld -> switch (ld.loc()) {
                case StateLoc.Local ignored -> 0;
                case StateLoc.Ctx ignored -> 1;
                case StateLoc.Score ignored -> 1;
                case StateLoc.Storage ignored -> 5;
                case StateLoc.EntityField ignored -> 5;
                case StateLoc.EntityTag ignored -> 5;
                case StateLoc.EntityPath ignored -> 30;
                case StateLoc.Block ignored -> 15;
                case StateLoc.BlockPath ignored -> 20;
                case StateLoc.Bossbar ignored -> 5;
            };
            case Expr.HasState hs -> switch (hs.loc()) {
                case StateLoc.Score ignored -> 1;
                case StateLoc.Storage ignored -> 5;
                case StateLoc.EntityPath ignored -> 30;
                default -> 1;
            };
            case Expr.Unary u -> exprCost(u.operand());
            case Expr.Binary b -> Math.max(exprCost(b.lhs()), exprCost(b.rhs()))
                    + (b.op() == Expr.BinaryOp.AND || b.op() == Expr.BinaryOp.OR ? 0 : 0);
            case Expr.InRange ir -> exprCost(ir.value());
            case Expr.LocalDir ignored -> 4;
            case Expr.Vec3 v -> exprCost(v.x()) + exprCost(v.y()) + exprCost(v.z());
            case Expr.NbtTemplate ignored -> 10;
            case Expr.Query q -> {
                if (q.desc().equals(OpRegistry.ENTITY_COUNT)
                        && !q.args().isEmpty()
                        && q.args().get(0) instanceof Expr.Const c
                        && c.value() instanceof SelectorPlan sp && sp.isSelfOnly()) {
                    yield 5;
                }
                yield q.desc().queryCost();
            }
        };
    }
}
