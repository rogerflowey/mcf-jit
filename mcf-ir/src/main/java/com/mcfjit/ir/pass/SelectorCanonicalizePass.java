package com.mcfjit.ir.pass;

import com.mcfjit.ir.analysis.AnalysisManager;
import com.mcfjit.ir.model.*;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Canonicalizes Minecraft selector guards so generic downstream passes ({@link SwitchFormationPass},
 * {@link Mem2RegAndDsePass}) trigger uniformly:
 * <ul>
 *   <li>Rewrites {@code If(ENTITY_COUNT(@s[scores={obj=N}]))} &rarr; {@code If(ScoreMatches(@s, obj, N))}</li>
 *   <li>Rewrites {@code Intrinsic(ENTITY_TELEPORT, @s[scores={obj=N}], ...)} &rarr; guarded {@code tp @s ...}</li>
 *   <li>Eliminates redundant {@code ForEachEntity(@s, ...)} inside scopes where executor is known non-null</li>
 * </ul>
 */
public final class SelectorCanonicalizePass implements IrPass {

    @Override
    public String name() {
        return "SelectorCanonicalize";
    }

    @Override
    public IrPack run(IrPack pack) {
        return runOnFunction(pack, null, null);
    }

    @Override
    public IrPack runOnFunction(IrPack pack, ResourceId targetId, AnalysisManager analyses) {
        if (targetId != null) {
            IrFunction fn = pack.function(targetId);
            if (fn == null || fn.kind() == FunctionKind.DYNAMIC_MACRO) return pack;
            Region transformed = transformRegion(fn.body(), false, pack);
            if (transformed.equals(fn.body())) return pack;
            Map<ResourceId, IrFunction> out = new LinkedHashMap<>(pack.functions());
            out.put(targetId, fn.withBody(transformed));
            return pack.withFunctions(out);
        }
        Map<ResourceId, IrFunction> out = new LinkedHashMap<>();
        boolean anyChanged = false;
        for (var e : pack.functions().entrySet()) {
            IrFunction fn = e.getValue();
            if (fn.kind() == FunctionKind.DYNAMIC_MACRO) {
                out.put(e.getKey(), fn);
                continue;
            }
            Region transformed = transformRegion(fn.body(), false, pack);
            if (!transformed.equals(fn.body())) {
                anyChanged = true;
                out.put(e.getKey(), fn.withBody(transformed));
            } else {
                out.put(e.getKey(), fn);
            }
        }
        return anyChanged ? pack.withFunctions(out) : pack;
    }

    private static Region transformRegion(Region region, boolean executorKnownPresent, IrPack pack) {
        List<IrOp> out = new ArrayList<>(region.ops().size());
        for (IrOp op : region.ops()) {
            transformOp(op, executorKnownPresent, pack, out);
        }
        return new Region(out);
    }

    private static void transformOp(IrOp op, boolean executorKnownPresent, IrPack pack, List<IrOp> out) {
        if (op instanceof IrOp.ForEachEntity f) {
            Region body = transformRegion(f.body(), true, pack);
            // Redundant `as @s` inside a scope where executor is already guaranteed non-null
            if (f.relation() == null && f.selector().isSelfOnly() && executorKnownPresent) {
                Region inlined = replaceLocalWithCtxExecutor(body, f.elemLocal());
                out.addAll(inlined.ops());
                return;
            }
            out.add(new IrOp.ForEachEntity(f.selector(), f.relation(), f.elemLocal(), body, f.sourceLine()));
        } else if (op instanceof IrOp.If g) {
            Region thenR = transformRegion(g.thenBody(), executorKnownPresent, pack);
            Region elseR = transformRegion(g.elseBody(), executorKnownPresent, pack);
            Expr cond = g.cond();
            boolean negated = false;
            if (cond instanceof Expr.Unary u && u.op() == Expr.UnaryOp.NOT) {
                negated = true;
                cond = u.operand();
            }
            if (cond instanceof Expr.Query q && q.desc().equals(OpRegistry.ENTITY_COUNT)
                    && q.args().size() == 1 && q.args().get(0) instanceof Expr.Const c
                    && c.value() instanceof SelectorPlan sel
                    && sel.base() == SelectorPlan.SelectorBase.SELF
                    && !sel.scoreFilters().isEmpty()) {
                if (sel.isSelfWithScoreFiltersOnly() && sel.scoreFilters().size() == 1) {
                    var entry = sel.scoreFilters().entrySet().iterator().next();
                    ScoreSlot slot = new ScoreSlot(ScoreHolder.SELF, entry.getKey(), pack.isDummyObjective(entry.getKey()));
                    Expr scoreCond = Expr.scoreMatches(slot, entry.getValue());
                    out.add(new IrOp.If(negated ? Expr.not(scoreCond) : scoreCond, thenR, elseR, g.countsQuota(), g.sourceLine()));
                    return;
                }
                if (!negated && elseR.isEmpty() && !thenR.isEmpty()) {
                    Map.Entry<String, ScoreRange> chosen = null;
                    for (var entry : sel.scoreFilters().entrySet()) {
                        if (entry.getValue().min() != null && entry.getValue().min().equals(entry.getValue().max())) {
                            chosen = entry;
                            break;
                        }
                    }
                    if (chosen == null) chosen = sel.scoreFilters().entrySet().iterator().next();
                    ScoreSlot slot = new ScoreSlot(ScoreHolder.SELF, chosen.getKey(), pack.isDummyObjective(chosen.getKey()));
                    SelectorPlan rem = sel.withoutScoreFilter(chosen.getKey());
                    Region innerBody = rem.isSelfOnly()
                            ? thenR
                            : Region.of(new IrOp.If(
                                    new Expr.Query(OpRegistry.ENTITY_COUNT, List.of(Expr.Const.ofObj(rem))),
                                    thenR, Region.EMPTY, false, g.sourceLine()));
                    out.add(new IrOp.If(Expr.scoreMatches(slot, chosen.getValue()), innerBody, Region.EMPTY, g.countsQuota(), g.sourceLine()));
                    return;
                }
            }
            out.add(new IrOp.If(g.cond(), thenR, elseR, g.countsQuota(), g.sourceLine()));
        } else if (op instanceof IrOp.Intrinsic intr) {
            // Lift `tp @s[scores={obj=N}] ...` -> `If(ScoreMatches(@s, obj, N), [tp @s ...])` for SwitchFormationPass!
            if (intr.desc().equals(OpRegistry.ENTITY_TELEPORT)
                    && !intr.args().isEmpty()
                    && intr.args().get(0) instanceof Expr.Const c
                    && c.value() instanceof EntityRef.SingleSelector ss
                    && ss.selector().isSelfWithScoreFiltersOnly()
                    && ss.selector().scoreFilters().size() == 1) {
                var entry = ss.selector().scoreFilters().entrySet().iterator().next();
                ScoreSlot slot = new ScoreSlot(ScoreHolder.SELF, entry.getKey(), pack.isDummyObjective(entry.getKey()));
                List<Expr> newArgs = new ArrayList<>(intr.args());
                newArgs.set(0, Expr.Const.ofObj(EntityRef.SELF));
                IrOp innerTp = new IrOp.Intrinsic(OpRegistry.ENTITY_TELEPORT, newArgs, intr.dstLocal(), intr.sourceLine());
                out.add(new IrOp.If(Expr.scoreMatches(slot, entry.getValue()), Region.of(innerTp), Region.EMPTY, true, intr.sourceLine()));
                return;
            }
            out.add(intr);
        } else {
            out.add(op.mapRegions(r -> transformRegion(r, executorKnownPresent, pack)));
        }
    }

    private static Region replaceLocalWithCtxExecutor(Region region, int elemLocal) {
        List<IrOp> out = new ArrayList<>(region.ops().size());
        for (IrOp op : region.ops()) {
            if (op instanceof IrOp.WriteState ws
                    && ws.target().equals(StateLoc.CTX_EXECUTOR)
                    && ws.value() instanceof Expr.Load ld
                    && ld.loc() instanceof StateLoc.Local l && l.id() == elemLocal) {
                continue; // self-assignment `Ctx.EXECUTOR = Ctx.EXECUTOR`
            }
            out.add(op.mapRegions(r -> replaceLocalWithCtxExecutor(r, elemLocal)));
        }
        return new Region(out);
    }
}
