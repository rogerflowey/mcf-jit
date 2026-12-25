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

    private final boolean strictQuota;

    public ForEachFusionPass() {
        this(false);
    }

    public ForEachFusionPass(boolean strictQuota) {
        this.strictQuota = strictQuota;
    }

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
        if (strictQuota) {
            return pack;
        }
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
        List<IrOp> origOps = region.ops();
        if (origOps.isEmpty()) return region;

        List<IrOp> recursed = new ArrayList<>(origOps.size());
        for (IrOp op : origOps) {
            recursed.add(op.mapRegions(r -> fuseRegion(r, effects, changed)));
        }

        // O(N) single-pass run accumulation: avoids O(K^2) copying & re-analyzing of growing fused bodies!
        List<IrOp> out = new ArrayList<>(recursed.size());
        IrOp.ForEachEntity runHead = null;
        List<IrOp> runOps = null;
        EffectAnalyzer.MutableEffectAcc runEffAcc = null;
        EffectSummary runHeadEff = null;
        int runNetCtxClobber = 0;

        for (IrOp op : recursed) {
            if (op instanceof IrOp.ForEachEntity next) {
                if (runHead != null) {
                    // Quick selector/relation match before analyzing effects!
                    if (java.util.Objects.equals(runHead.relation(), next.relation())
                            && runHead.selector().equals(next.selector())) {
                        if (runEffAcc == null) {
                            runEffAcc = new EffectAnalyzer.MutableEffectAcc();
                            if (runHeadEff == null) runHeadEff = effects.analyzeRegion(runHead.body());
                            runEffAcc.merge(runHeadEff);
                            runNetCtxClobber = SelectorAliasAnalysis.netClobberedCtxMask(runHead.body(), runHeadEff);
                        }
                        EffectSummary nextEff = effects.analyzeRegion(next.body());
                        if (SelectorAliasAnalysis.canFuseForEachAcc(runHead, runEffAcc, runNetCtxClobber, next, nextEff)) {
                            if (runOps == null) {
                                runOps = new ArrayList<>(runHead.body().ops().size() + next.body().ops().size());
                                runOps.addAll(runHead.body().ops());
                            }
                            Region renamedNext = next.elemLocal() == runHead.elemLocal()
                                    ? next.body()
                                    : IrTraversal.renameLocal(next.body(), next.elemLocal(), runHead.elemLocal());
                            runOps.addAll(renamedNext.ops());
                            runEffAcc.merge(nextEff);
                            runNetCtxClobber |= SelectorAliasAnalysis.netClobberedCtxMask(next.body(), nextEff);
                            changed[0] = true;
                            continue;
                        }
                        // Cannot fuse with runHead: flush current run, start new run with `next` (reusing nextEff!)
                        flushRun(out, runHead, runOps);
                        runHead = next;
                        runOps = null;
                        runEffAcc = null;
                        runHeadEff = nextEff;
                        runNetCtxClobber = 0;
                        continue;
                    }
                    flushRun(out, runHead, runOps);
                }
                runHead = next;
                runOps = null;
                runEffAcc = null;
                runHeadEff = null;
                runNetCtxClobber = 0;
                continue;
            }
            if (runHead != null) {
                flushRun(out, runHead, runOps);
                runHead = null;
                runOps = null;
                runEffAcc = null;
                runHeadEff = null;
                runNetCtxClobber = 0;
            }
            out.add(op);
        }
        if (runHead != null) {
            flushRun(out, runHead, runOps);
        }
        return new Region(out);
    }

    private static void flushRun(List<IrOp> out, IrOp.ForEachEntity runHead, List<IrOp> runOps) {
        if (runOps == null) {
            out.add(runHead);
        } else {
            out.add(new IrOp.ForEachEntity(
                    runHead.selector(), runHead.relation(), runHead.elemLocal(),
                    new Region(runOps), runHead.sourceLine()));
        }
    }
}
