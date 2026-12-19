package com.mcfjit.ir.pass;

import com.mcfjit.ir.analysis.EffectAnalyzer;
import com.mcfjit.ir.analysis.EffectSummary;
import com.mcfjit.ir.analysis.SelectorAliasAnalysis;
import com.mcfjit.ir.model.*;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Strictly effect-verified adjacent {@link IrOp.ForEachEntity} loop fusion pass.
 * <p>
 * Fuses consecutive identical-selector entity loops into a single pass ONLY when
 * {@link SelectorAliasAnalysis#canFuseForEach} proves zero selector-membership mutations,
 * zero cross-entity data hazards, and zero context clobbers. Alpha-renames {@code second.elemLocal}
 * to {@code first.elemLocal} in the merged body.
 */
public final class ForEachFusionPass implements IrPass {

    @Override
    public String name() {
        return "ForEachFusion";
    }

    @Override
    public IrPack run(IrPack pack) {
        EffectAnalyzer effects = null;
        Map<ResourceId, IrFunction> out = new LinkedHashMap<>();
        boolean anyChanged = false;
        for (var e : pack.functions().entrySet()) {
            IrFunction fn = e.getValue();
            if (fn.kind() == FunctionKind.DYNAMIC_MACRO || !containsForEach(fn.body())) {
                out.put(e.getKey(), fn);
                continue;
            }
            if (effects == null) effects = new EffectAnalyzer(pack);
            out.put(e.getKey(), fn.withBody(fuseRegion(fn.body(), effects)));
            anyChanged = true;
        }
        return anyChanged ? pack.withFunctions(out) : pack;
    }

    private static boolean containsForEach(Region r) {
        for (IrOp op : r.ops()) {
            if (op instanceof IrOp.ForEachEntity) return true;
            for (Region child : op.childRegions()) if (containsForEach(child)) return true;
        }
        return false;
    }

    private static Region fuseRegion(Region region, EffectAnalyzer effects) {
        List<IrOp> recursed = new ArrayList<>(region.ops().size());
        for (IrOp op : region.ops()) {
            recursed.add(op.mapRegions(r -> fuseRegion(r, effects)));
        }

        List<IrOp> out = new ArrayList<>(recursed.size());
        for (IrOp op : recursed) {
            if (!out.isEmpty()
                    && out.get(out.size() - 1) instanceof IrOp.ForEachEntity prev
                    && op instanceof IrOp.ForEachEntity next) {
                EffectSummary prevEff = effects.analyzeRegion(prev.body());
                EffectSummary nextEff = effects.analyzeRegion(next.body());
                if (SelectorAliasAnalysis.canFuseForEach(prev, prevEff, next, nextEff)) {
                    Region renamedNext = renameLocal(next.body(), next.elemLocal(), prev.elemLocal());
                    List<IrOp> mergedOps = new ArrayList<>(prev.body().ops().size() + renamedNext.ops().size());
                    mergedOps.addAll(prev.body().ops());
                    mergedOps.addAll(renamedNext.ops());
                    IrOp.ForEachEntity fused = new IrOp.ForEachEntity(
                            prev.selector(), prev.relation(), prev.elemLocal(),
                            new Region(mergedOps), prev.sourceLine());
                    out.set(out.size() - 1, fused);
                    continue;
                }
            }
            out.add(op);
        }
        return new Region(out);
    }

    private static Region renameLocal(Region region, int fromId, int toId) {
        if (fromId == toId) return region;
        List<IrOp> out = new ArrayList<>(region.ops().size());
        for (IrOp op : region.ops()) {
            out.add(renameOp(op, fromId, toId));
        }
        return new Region(out);
    }

    private static IrOp renameOp(IrOp op, int fromId, int toId) {
        if (op instanceof IrOp.If g) {
            return new IrOp.If(
                    renameExpr(g.cond(), fromId, toId),
                    renameLocal(g.thenBody(), fromId, toId),
                    renameLocal(g.elseBody(), fromId, toId),
                    g.countsQuota(), g.sourceLine());
        } else if (op instanceof IrOp.Switch sw) {
            return new IrOp.Switch(
                    renameExpr(sw.scrutinee(), fromId, toId),
                    sw.cases().stream().map(c -> new IrOp.SwitchCase(c.key(), renameLocal(c.body(), fromId, toId))).toList(),
                    renameLocal(sw.defaultBody(), fromId, toId),
                    sw.sourceLine());
        } else if (op instanceof IrOp.Loop l) {
            return new IrOp.Loop(renameLocal(l.body(), fromId, toId), l.quotaWeight(), l.propagateReturn(), l.sourceLine());
        } else if (op instanceof IrOp.LoopControl lc) {
            return lc;
        } else if (op instanceof IrOp.Return r) {
            return new IrOp.Return(
                    r.value() != null ? renameExpr(r.value(), fromId, toId) : null,
                    r.isFail(), r.isRunWrapper(),
                    r.isRunWrapper() ? renameLocal(r.runBody(), fromId, toId) : Region.EMPTY,
                    r.sourceLine());
        } else if (op instanceof IrOp.ForEachEntity f) {
            return new IrOp.ForEachEntity(
                    f.selector(), f.relation(), f.elemLocal(),
                    f.elemLocal() == fromId ? f.body() : renameLocal(f.body(), fromId, toId),
                    f.sourceLine());
        } else if (op instanceof IrOp.CaptureResult cr) {
            return new IrOp.CaptureResult(
                    cr.mode(), renameLoc(cr.sink(), fromId, toId), cr.numericType(), cr.scale(),
                    renameLocal(cr.body(), fromId, toId), cr.sourceLine());
        } else if (op instanceof IrOp.WriteState ws) {
            return new IrOp.WriteState(
                    renameLoc(ws.target(), fromId, toId),
                    renameExpr(ws.value(), fromId, toId),
                    ws.countsQuota(), ws.sourceLine());
        } else if (op instanceof IrOp.Call c) {
            return new IrOp.Call(
                    c.target(),
                    c.args().stream().map(a -> renameExpr(a, fromId, toId)).toList(),
                    c.callSiteId(), c.sourceLine());
        } else if (op instanceof IrOp.Intrinsic intr) {
            return new IrOp.Intrinsic(
                    intr.desc(),
                    intr.args().stream().map(a -> renameExpr(a, fromId, toId)).toList(),
                    intr.dstLocal() == fromId ? toId : intr.dstLocal(),
                    intr.sourceLine());
        }
        throw new IllegalStateException("Unhandled IrOp: " + op);
    }

    private static StateLoc renameLoc(StateLoc loc, int fromId, int toId) {
        if (loc instanceof StateLoc.Local l) return l.id() == fromId ? new StateLoc.Local(toId, l.type()) : l;
        if (loc instanceof StateLoc.EntityField ef) return new StateLoc.EntityField(renameEntityRef(ef.entity(), fromId, toId), ef.field());
        if (loc instanceof StateLoc.EntityTag et) return new StateLoc.EntityTag(renameEntityRef(et.entity(), fromId, toId), et.tag());
        if (loc instanceof StateLoc.EntityPath ep) return new StateLoc.EntityPath(renameEntityRef(ep.entity(), fromId, toId), ep.path());
        return loc;
    }

    private static EntityRef renameEntityRef(EntityRef ref, int fromId, int toId) {
        if (ref instanceof EntityRef.EntityLocal el && el.localIndex() == fromId) {
            return new EntityRef.EntityLocal(toId, el.isSelfEntity());
        }
        return ref;
    }

    private static Expr renameExpr(Expr expr, int fromId, int toId) {
        if (expr == null) return null;
        if (expr instanceof Expr.Load ld) return new Expr.Load(renameLoc(ld.loc(), fromId, toId), ld.type());
        if (expr instanceof Expr.HasState hs) return new Expr.HasState(renameLoc(hs.loc(), fromId, toId));
        if (expr instanceof Expr.Const c) {
            return (c.value() instanceof EntityRef ref)
                    ? Expr.Const.ofObj(renameEntityRef(ref, fromId, toId)) : c;
        }
        return expr.mapChildren(child -> renameExpr(child, fromId, toId));
    }
}
