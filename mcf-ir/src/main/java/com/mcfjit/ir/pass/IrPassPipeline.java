package com.mcfjit.ir.pass;

import com.mcfjit.ir.analysis.AnalysisManager;
import com.mcfjit.ir.model.IrPack;
import com.mcfjit.ir.model.ResourceId;
import com.mcfjit.ir.verify.IrVerifier;

import java.util.ArrayList;
import java.util.List;

/**
 * Stateless, thread-safe Orthogonal IR v2 optimization pipeline with per-pass toggle flags,
 * shared {@link AnalysisManager} caching, optional {@link IrVerifier} checks, and clean
 * per-run {@link RunResult} statistics (ZERO mutable instance counters!).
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
            boolean snapshotElimination,
            boolean functionInline
    ) {
        /** Backwards-compatible 10-argument constructor (defaults {@code functionInline = false}). */
        public Options(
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
            this(tagDevirtualize, selectorCanonicalize, mem2RegAndDse, conditionCostReorder,
                    switchFormation, tailRecToLoop, forEachFusion, redundantFenceElim,
                    licm, snapshotElimination, false);
        }

        public Options withFunctionInline(boolean enabled) {
            return this.functionInline == enabled
                    ? this
                    : new Options(tagDevirtualize, selectorCanonicalize, mem2RegAndDse, conditionCostReorder,
                            switchFormation, tailRecToLoop, forEachFusion, redundantFenceElim,
                            licm, snapshotElimination, enabled);
        }

        public static Options allEnabled() {
            return new Options(true, true, true, true, true, true, true, true, true, true, true);
        }

        /**
         * ADR-5 Layer-1 structural-only preset: runs high-level structural passes
         * ({@code TagDevirtualize}, {@code FunctionInline}, {@code SwitchFormation},
         * {@code TailRecToLoop}, {@code ForEachFusion}) plus lightweight {@code SelectorCanonicalize}
         * and {@code ConditionCostReorder}, delegating dataflow/LICM/fence-elim/DSE to Layer-2 CFG/SSA!
         */
        public static Options structuralOnly() {
            return new Options(true, true, false, true, true, true, true, false, false, true, true);
        }

        public static Options none() {
            return new Options(false, false, false, false, false, false, false, false, false, false, false);
        }
    }

    public record RunResult(IrPack pack, int licmHoistedExprs, int eliminatedSyncFences) {}

    private final Options options;
    private final boolean strictQuota;
    private final List<IrPass> passes;
    private final IrPass postCleanupMem2RegPass;

    public IrPassPipeline(Options options) {
        this(options, false);
    }

    public IrPassPipeline(Options options, boolean strictQuota) {
        this.options = options;
        this.strictQuota = strictQuota;
        List<IrPass> list = new ArrayList<>();
        IrPass postMem2Reg = null;

        if (options.tagDevirtualize()) list.add(new TagDevirtualizePass(strictQuota));
        if (options.functionInline()) list.add(new FunctionInlinePass(strictQuota));
        if (options.selectorCanonicalize()) list.add(new SelectorCanonicalizePass(strictQuota));
        if (options.mem2RegAndDse()) list.add(new Mem2RegAndDsePass(strictQuota));
        if (options.conditionCostReorder()) list.add(new ConditionCostReorderPass(strictQuota));
        if (options.switchFormation()) list.add(new SwitchFormationPass(strictQuota));
        if (options.tailRecToLoop()) list.add(new TailRecToLoopPass(strictQuota));
        if (options.forEachFusion()) list.add(new ForEachFusionPass(strictQuota));
        if (options.redundantFenceElim()) list.add(new RedundantFenceElimPass());
        // Post-fusion / post-fence-elim Mem2Reg+DSE cleans up duplicate Ctx writes & overwritten EntityFields
        // (skipped automatically in run() when TailRec/ForEachFusion/RedundantFenceElim made zero edits!)
        if (options.mem2RegAndDse() && (options.forEachFusion() || options.redundantFenceElim() || options.tailRecToLoop())) {
            postMem2Reg = new Mem2RegAndDsePass(strictQuota);
            list.add(postMem2Reg);
        }
        if (options.licm()) list.add(new LicmPass());

        this.postCleanupMem2RegPass = postMem2Reg;
        this.passes = List.copyOf(list);
    }

    public boolean isStrictQuota() {
        return strictQuota;
    }

    public IrPassPipeline withStrictQuota(boolean strictQuota) {
        return this.strictQuota == strictQuota ? this : new IrPassPipeline(this.options, strictQuota);
    }

    public static IrPassPipeline allEnabled() {
        return new IrPassPipeline(Options.allEnabled());
    }

    public static IrPassPipeline structuralOnly() {
        return new IrPassPipeline(Options.structuralOnly());
    }

    public static IrPassPipeline none() {
        return new IrPassPipeline(Options.none());
    }

    public Options options() { return options; }
    public List<IrPass> passes() { return passes; }

    public IrPack run(IrPack pack) {
        return runWithStats(pack, null, new AnalysisManager(), false).pack();
    }

    public IrPack run(IrPack pack, AnalysisManager analyses) {
        return runWithStats(pack, null, analyses, false).pack();
    }

    /**
     * Runs this pipeline targeting ONLY {@code targetId} (leaving closure callees untouched
     * for inter-procedural {@code EffectAnalyzer}/{@code ContextLivenessAnalysis}).
     */
    public IrPack runForFunction(IrPack pack, ResourceId targetId, AnalysisManager analyses) {
        return runWithStats(pack, targetId, analyses, false).pack();
    }

    /** Runs the pipeline and asserts {@link IrVerifier#assertValid(IrPack)} after every single pass! */
    public RunResult runVerified(IrPack pack) {
        return runWithStats(pack, null, new AnalysisManager(), true);
    }

    public RunResult runWithStats(IrPack pack) {
        return runWithStats(pack, null, new AnalysisManager(), false);
    }

    public RunResult runWithStats(IrPack pack, AnalysisManager analyses) {
        return runWithStats(pack, null, analyses, false);
    }

    public RunResult runWithStats(IrPack pack, AnalysisManager analyses, boolean verifyAfterEachPass) {
        return runWithStats(pack, null, analyses, verifyAfterEachPass);
    }

    public RunResult runWithStats(
            IrPack pack, ResourceId targetId, AnalysisManager analyses, boolean verifyAfterEachPass
    ) {
        AnalysisManager am = analyses != null ? analyses : new AnalysisManager();
        IrPack current = pack;
        if (verifyAfterEachPass) IrVerifier.assertValid(current);

        boolean stage2Changed = false;
        int hoisted = 0;
        int elimSync = 0;

        for (IrPass pass : passes) {
            if (pass == postCleanupMem2RegPass) {
                if (!stage2Changed) continue;
                current = targetId != null
                        ? pass.runOnFunction(current, targetId, am)
                        : pass.run(current, am);
                if (verifyAfterEachPass) IrVerifier.assertValid(current);
                continue;
            }
            IrPack next;
            if (pass instanceof RedundantFenceElimPass fencePass) {
                RedundantFenceElimPass.FenceElimResult fr = fencePass.runWithStats(current, targetId, am);
                next = fr.pack();
                elimSync += fr.eliminatedSyncs();
            } else if (pass instanceof LicmPass licmPass) {
                LicmPass.LicmResult lr = licmPass.runWithStats(current, targetId, am);
                next = lr.pack();
                hoisted += lr.hoistedExprs();
            } else {
                next = targetId != null
                        ? pass.runOnFunction(current, targetId, am)
                        : pass.run(current, am);
            }
            if (pass instanceof TailRecToLoopPass || pass instanceof ForEachFusionPass || pass instanceof RedundantFenceElimPass) {
                if (next != current) stage2Changed = true;
            }
            current = next;
            if (verifyAfterEachPass) IrVerifier.assertValid(current);
        }
        return new RunResult(current, hoisted, elimSync);
    }
}
