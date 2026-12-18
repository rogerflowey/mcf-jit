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
 * Strictly effect-verified adjacent {@link IrOp.ForkScope} fusion pass.
 * Fuses consecutive identical-selector entity loops into a single pass ONLY when
 * {@link SelectorAliasAnalysis#canFuseForkScopes} proves zero selector-membership mutations
 * and zero cross-entity data hazards.
 */
public final class ForkScopeFusionPass implements IrPass {

    @Override
    public String name() {
        return "ForkScopeFusion";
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
            out.put(e.getKey(), fn.withBody(fuseRegion(fn.body(), effects)));
        }
        return pack.withFunctions(out);
    }

    private static Region fuseRegion(Region region, EffectAnalyzer effects) {
        // First recurse into children
        List<IrOp> recursed = new ArrayList<>(region.ops().size());
        for (IrOp op : region.ops()) {
            recursed.add(recurseChild(op, effects));
        }

        // Now greedily fuse adjacent ForkScopes when proven safe
        List<IrOp> out = new ArrayList<>(recursed.size());
        for (IrOp op : recursed) {
            if (!out.isEmpty()
                    && out.get(out.size() - 1) instanceof IrOp.ForkScope prev
                    && op instanceof IrOp.ForkScope next) {
                EffectSummary prevEff = effects.analyzeRegion(prev.body());
                EffectSummary nextEff = effects.analyzeRegion(next.body());
                if (SelectorAliasAnalysis.canFuseForkScopes(prev, prevEff, next, nextEff)) {
                    List<IrOp> mergedOps = new ArrayList<>(prev.body().ops().size() + next.body().ops().size());
                    mergedOps.addAll(prev.body().ops());
                    mergedOps.addAll(next.body().ops());
                    IrOp.ForkScope fused = new IrOp.ForkScope(
                            prev.selector(),
                            prev.atEntity() || next.atEntity(),
                            prev.snapshotRequired() || next.snapshotRequired(),
                            prev.onRelation(),
                            new Region(mergedOps),
                            prev.sourceLine()
                    );
                    out.set(out.size() - 1, fused);
                    continue;
                }
            }
            out.add(op);
        }
        return new Region(out);
    }

    private static IrOp recurseChild(IrOp op, EffectAnalyzer effects) {
        return switch (op) {
            case IrOp.CtxScope c -> new IrOp.CtxScope(c.delta(), fuseRegion(c.body(), effects), c.sourceLine());
            case IrOp.ForkScope f -> new IrOp.ForkScope(f.selector(), f.atEntity(), f.snapshotRequired(), f.onRelation(), fuseRegion(f.body(), effects), f.sourceLine());
            case IrOp.GuardScope g -> new IrOp.GuardScope(g.cond(), g.negated(), fuseRegion(g.thenBody(), effects), fuseRegion(g.elseBody(), effects), g.sourceLine());
            case IrOp.StoreScope s -> new IrOp.StoreScope(s.mode(), s.target(), fuseRegion(s.body(), effects), s.sourceLine());
            case IrOp.TailLoop t -> new IrOp.TailLoop(t.continueCond(), t.stepDelta(), t.blockQuotaWeight(), fuseRegion(t.body(), effects), t.propagateReturn(), t.sourceLine());
            case IrOp.ScoreSwitch sw -> new IrOp.ScoreSwitch(
                    sw.slot(),
                    sw.cases().stream().map(c -> new IrOp.SwitchCase(c.key(), fuseRegion(c.body(), effects))).toList(),
                    fuseRegion(sw.defaultBody(), effects),
                    sw.sourceLine());
            case IrOp.ReturnOp r -> r.isRunWrapper()
                    ? new IrOp.ReturnOp(r.value(), r.isFail(), true, fuseRegion(r.runBody(), effects), r.sourceLine())
                    : r;
            default -> op;
        };
    }
}
