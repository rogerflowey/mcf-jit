package com.mcfjit.ir.pass;

import com.mcfjit.ir.analysis.AnalysisManager;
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

    private final boolean strictQuota;

    public ConditionCostReorderPass() {
        this(false);
    }

    public ConditionCostReorderPass(boolean strictQuota) {
        this.strictQuota = strictQuota;
    }

    @Override
    public String name() {
        return "ConditionCostReorder";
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
            Region transformed = transformRegion(fn.body(), effects);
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
            Region transformed = transformRegion(fn.body(), effects);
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
                case StateLoc.Score sc -> scoreLocCost(sc);
                case StateLoc.EntityField ef -> 5 + entityRefCost(ef.entity());
                case StateLoc.EntityTag et -> 5 + entityRefCost(et.entity());
                case StateLoc.Bossbar ignored -> 5;
                case StateLoc.Block ignored -> 15;
                case StateLoc.Storage ignored -> 25;
                case StateLoc.BlockPath ignored -> 90;
                case StateLoc.EntityPath ep -> entityPathCost(ep) + entityRefCost(ep.entity());
            };
            case Expr.HasState hs -> switch (hs.loc()) {
                case StateLoc.Local ignored -> 0;
                case StateLoc.Ctx ignored -> 1;
                case StateLoc.Score sc -> scoreLocCost(sc);
                case StateLoc.EntityField ef -> 1 + entityRefCost(ef.entity());
                case StateLoc.EntityTag et -> 1 + entityRefCost(et.entity());
                case StateLoc.Block ignored -> 1;
                case StateLoc.Bossbar ignored -> 1;
                case StateLoc.Storage ignored -> 25;
                case StateLoc.BlockPath ignored -> 90;
                case StateLoc.EntityPath ep -> entityPathCost(ep) + entityRefCost(ep.entity());
            };
            case Expr.Unary u -> exprCost(u.operand());
            case Expr.Binary b -> Math.max(exprCost(b.lhs()), exprCost(b.rhs()));
            case Expr.InRange ir -> exprCost(ir.value());
            case Expr.LocalDir ignored -> 4;
            case Expr.Vec3 v -> exprCost(v.x()) + exprCost(v.y()) + exprCost(v.z());
            case Expr.NbtTemplate ignored -> 10;
            case Expr.Query q -> queryExprCost(q);
        };
    }

    private static int queryExprCost(Expr.Query q) {
        OpDesc desc = q.desc();
        if (desc.equals(OpRegistry.ENTITY_COUNT)
                && !q.args().isEmpty()
                && q.args().get(0) instanceof Expr.Const c
                && c.value() instanceof SelectorPlan sp) {
            return selectorQueryCost(sp);
        }
        if (desc.equals(OpRegistry.SCORE_MATCHES_CHECK) || desc.equals(OpRegistry.SCORE_COMPARE_CHECK)) {
            int cost = 0;
            for (Expr arg : q.args()) {
                if (arg instanceof Expr.Const c) {
                    if (c.value() instanceof ScoreHolder.Selected sel) {
                        // Resolving a score holder selector collects/sorts entities AND reads scoreboard,
                        // strictly more expensive than an early-exiting existence check (`ENTITY_COUNT`).
                        cost += selectorQueryCost(sel.selector()) + 10;
                    } else if (c.value() instanceof ScoreHolder.SelfEntity) {
                        cost += 2;
                    } else if (c.value() instanceof ScoreHolder.Named) {
                        cost += 1;
                    }
                }
            }
            return Math.max(2, cost);
        }
        if ((desc.equals(OpRegistry.ITEMS_MATCH_ENTITY)
                || desc.equals(OpRegistry.ENTITY_DATA_COUNT)
                || desc.equals(OpRegistry.RESOLVE_ENTITY))
                && !q.args().isEmpty()
                && q.args().get(0) instanceof Expr.Const c
                && c.value() instanceof EntityRef ref) {
            int refCost = entityRefCost(ref);
            if (desc.equals(OpRegistry.RESOLVE_ENTITY)) {
                return Math.max(5, refCost + 5);
            }
            return desc.queryCost() + refCost;
        }
        return desc.queryCost();
    }

    private static int scoreLocCost(StateLoc.Score sc) {
        if (sc.slot().holder() instanceof ScoreHolder.Selected sel) {
            return selectorQueryCost(sel.selector()) + 10;
        }
        return 1;
    }

    private static int entityRefCost(EntityRef ref) {
        if (ref instanceof EntityRef.SingleSelector ss) {
            return selectorQueryCost(ss.selector()) + 5;
        }
        return 0;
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
