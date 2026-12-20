package com.mcfjit.ir.pass;

import com.mcfjit.ir.analysis.AnalysisManager;
import com.mcfjit.ir.analysis.EffectAnalyzer;
import com.mcfjit.ir.analysis.EffectSummary;
import com.mcfjit.ir.analysis.SelectorAliasAnalysis;
import com.mcfjit.ir.model.*;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Stateless, strictly effect-verified adjacent {@link IrOp.ForEachEntity} loop fusion pass.
 * <p>
 * Fuses consecutive identical-selector entity loops into a single pass ONLY when
 * {@link SelectorAliasAnalysis#canFuseForEach} proves zero selector-membership mutations,
 * zero cross-entity data hazards, and zero context clobbers. Alpha-renames {@code second.elemLocal}
 * to {@code first.elemLocal} via exhaustive {@link IrTraversal#renameLocal}.
 */
public final class ForEachFusionPass implements IrPass {

    @Override
    public String name() {
        return "ForEachFusion";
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
        if (targetId != null) {
            IrFunction fn = pack.function(targetId);
            if (fn == null || fn.kind() == FunctionKind.DYNAMIC_MACRO || !containsForEach(fn.body())) {
                return pack;
            }
            EffectAnalyzer effects = analyses != null ? analyses.effects(pack) : new EffectAnalyzer(pack);
            boolean[] fnChanged = new boolean[1];
            Region fused = fuseRegion(fn.body(), effects, fnChanged);
            if (!fnChanged[0]) return pack;
            Map<ResourceId, IrFunction> out = new LinkedHashMap<>(pack.functions());
            out.put(targetId, fn.withBody(fused));
            return pack.withFunctions(out);
        }
        EffectAnalyzer effects = null;
        Map<ResourceId, IrFunction> out = new LinkedHashMap<>();
        boolean anyChanged = false;
        for (var e : pack.functions().entrySet()) {
            IrFunction fn = e.getValue();
            if (fn.kind() == FunctionKind.DYNAMIC_MACRO || !containsForEach(fn.body())) {
                out.put(e.getKey(), fn);
                continue;
            }
            if (effects == null) {
                effects = analyses != null ? analyses.effects(pack) : new EffectAnalyzer(pack);
            }
            boolean[] fnChanged = new boolean[1];
            Region fused = fuseRegion(fn.body(), effects, fnChanged);
            out.put(e.getKey(), fnChanged[0] ? fn.withBody(fused) : fn);
            if (fnChanged[0]) anyChanged = true;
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

    private static Region fuseRegion(Region region, EffectAnalyzer effects, boolean[] changed) {
        List<IrOp> recursed = new ArrayList<>(region.ops().size());
        for (IrOp op : region.ops()) {
            recursed.add(op.mapRegions(r -> fuseRegion(r, effects, changed)));
        }

        List<IrOp> out = new ArrayList<>(recursed.size());
        for (IrOp op : recursed) {
            if (!out.isEmpty()
                    && out.get(out.size() - 1) instanceof IrOp.ForEachEntity prev
                    && op instanceof IrOp.ForEachEntity next) {
                EffectSummary prevEff = effects.analyzeRegion(prev.body());
                EffectSummary nextEff = effects.analyzeRegion(next.body());
                if (SelectorAliasAnalysis.canFuseForEach(prev, prevEff, next, nextEff)) {
                    Region renamedNext = IrTraversal.renameLocal(next.body(), next.elemLocal(), prev.elemLocal());
                    List<IrOp> mergedOps = new ArrayList<>(prev.body().ops().size() + renamedNext.ops().size());
                    mergedOps.addAll(prev.body().ops());
                    mergedOps.addAll(renamedNext.ops());
                    IrOp.ForEachEntity fused = new IrOp.ForEachEntity(
                            prev.selector(), prev.relation(), prev.elemLocal(),
                            new Region(mergedOps), prev.sourceLine());
                    out.set(out.size() - 1, fused);
                    changed[0] = true;
                    continue;
                }
            }
            out.add(op);
        }
        return new Region(out);
    }
}
