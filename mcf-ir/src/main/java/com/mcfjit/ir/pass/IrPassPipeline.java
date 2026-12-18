package com.mcfjit.ir.pass;

import com.mcfjit.ir.model.IrPack;

import java.util.ArrayList;
import java.util.List;

/**
 * Configurable Orthogonal IR v2 optimization pipeline with per-pass toggle flags
 * and summary counters for A/B benchmarking and real-pack verification.
 */
public final class IrPassPipeline {

    public record Options(
            boolean tagDevirtualize,
            boolean selectorCanonicalize,
            boolean mem2RegAndDse,
            boolean conditionCostReorder,
            boolean switchFormation,
            boolean tailRecToLoop,
            boolean forEachFusion,
            boolean redundantFenceElim,
            boolean licm,
            boolean snapshotElimination
    ) {
        public static Options allEnabled() {
            return new Options(true, true, true, true, true, true, true, true, true, true);
        }

        public static Options none() {
            return new Options(false, false, false, false, false, false, false, false, false, false);
        }
    }

    public record RunResult(IrPack pack, int licmHoistedExprs, int eliminatedSyncFences) {}

    private final Options options;
    private final List<IrPass> passes;
    private final RedundantFenceElimPass fenceElimPass;
    private final LicmPass licmPass;
    private final IrPass postCleanupMem2RegPass;

    public IrPassPipeline(Options options) {
        this.options = options;
        List<IrPass> list = new ArrayList<>();
        RedundantFenceElimPass fence = null;
        LicmPass licm = null;
        IrPass postMem2Reg = null;

        if (options.tagDevirtualize()) list.add(new TagDevirtualizePass());
        if (options.selectorCanonicalize()) list.add(new SelectorCanonicalizePass());
        if (options.mem2RegAndDse()) list.add(new Mem2RegAndDsePass());
        if (options.conditionCostReorder()) list.add(new ConditionCostReorderPass());
        if (options.switchFormation()) list.add(new SwitchFormationPass());
        if (options.tailRecToLoop()) list.add(new TailRecToLoopPass());
        if (options.forEachFusion()) list.add(new ForEachFusionPass());
        if (options.redundantFenceElim()) {
            fence = new RedundantFenceElimPass();
            list.add(fence);
        }
        // Post-fusion / post-fence-elim Mem2Reg+DSE cleans up duplicate Ctx writes & overwritten EntityFields
        // (skipped automatically in run() when TailRec/ForEachFusion/RedundantFenceElim made zero edits!)
        if (options.mem2RegAndDse() && (options.forEachFusion() || options.redundantFenceElim() || options.tailRecToLoop())) {
            postMem2Reg = new Mem2RegAndDsePass();
            list.add(postMem2Reg);
        }
        if (options.licm()) {
            licm = new LicmPass();
            list.add(licm);
        }

        this.fenceElimPass = fence;
        this.licmPass = licm;
        this.postCleanupMem2RegPass = postMem2Reg;
        this.passes = List.copyOf(list);
    }

    public static IrPassPipeline allEnabled() {
        return new IrPassPipeline(Options.allEnabled());
    }

    public static IrPassPipeline none() {
        return new IrPassPipeline(Options.none());
    }

    public Options options() { return options; }
    public List<IrPass> passes() { return passes; }

    public IrPack run(IrPack pack) {
        IrPack current = pack;
        boolean stage2Changed = false;
        for (IrPass pass : passes) {
            if (pass == postCleanupMem2RegPass) {
                if (!stage2Changed) continue;
                current = pass.run(current);
                continue;
            }
            IrPack next = pass.run(current);
            if (pass instanceof TailRecToLoopPass || pass instanceof ForEachFusionPass || pass instanceof RedundantFenceElimPass) {
                if (next != current) stage2Changed = true;
            }
            current = next;
        }
        return current;
    }

    public RunResult runWithStats(IrPack pack) {
        IrPack opt = run(pack);
        int hoisted = licmPass != null ? licmPass.lastHoistedExprCount() : 0;
        int elimSync = fenceElimPass != null ? fenceElimPass.lastEliminatedSyncCount() : 0;
        return new RunResult(opt, hoisted, elimSync);
    }
}
