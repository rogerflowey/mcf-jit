package com.mcfjit.ir.pass;

import com.mcfjit.ir.analysis.AnalysisManager;
import com.mcfjit.ir.model.IrPack;
import com.mcfjit.ir.model.ResourceId;
import com.mcfjit.ir.verify.IrVerifier;

import java.util.ArrayList;
import java.util.List;

/**
 * Stateless, thread-safe Layer-1 Orthogonal IR v2 structural optimization pipeline with per-pass
 * toggle flags, shared {@link AnalysisManager} caching, and optional {@link IrVerifier} checks.
 * <p>
 * Dataflow / SCCP / GVN-CSE / LICM / Fence-Elimination / DSE are performed exclusively at Layer-2
 * on the lowered CFG/SSA representation ({@code CfgSsaOptimizer}).
 */
public final class IrPassPipeline {

    public record Options(
            boolean tagDevirtualize,
            boolean selectorCanonicalize,
            boolean conditionCostReorder,
            boolean switchFormation,
            boolean tailRecToLoop,
            boolean forEachFusion,
            boolean snapshotElimination,
            boolean functionInline
    ) {
        public Options withFunctionInline(boolean enabled) {
            return this.functionInline == enabled
                    ? this
                    : new Options(tagDevirtualize, selectorCanonicalize, conditionCostReorder,
                            switchFormation, tailRecToLoop, forEachFusion, snapshotElimination, enabled);
        }

        public static Options allEnabled() {
            return new Options(true, true, true, true, true, true, true, true);
        }

        /**
         * ADR-5 Layer-1 structural-only preset (identical to {@link #allEnabled()}): runs high-level
         * structural passes ({@code TagDevirtualize}, {@code FunctionInline}, {@code SelectorCanonicalize},
         * {@code ConditionCostReorder}, {@code SwitchFormation}, {@code TailRecToLoop}, {@code ForEachFusion}),
         * delegating dataflow/LICM/fence-elim/DSE to Layer-2 CFG/SSA.
         */
        public static Options structuralOnly() {
            return allEnabled();
        }

        public static Options none() {
            return new Options(false, false, false, false, false, false, false, false);
        }
    }

    public record RunResult(IrPack pack) {}

    private final Options options;
    private final boolean strictQuota;
    private final List<IrPass> passes;

    public IrPassPipeline(Options options) {
        this(options, false);
    }

    public IrPassPipeline(Options options, boolean strictQuota) {
        this.options = options;
        this.strictQuota = strictQuota;
        List<IrPass> list = new ArrayList<>();

        if (options.tagDevirtualize()) list.add(new TagDevirtualizePass(strictQuota));
        if (options.functionInline()) list.add(new FunctionInlinePass(strictQuota));
        if (options.selectorCanonicalize()) list.add(new SelectorCanonicalizePass(strictQuota));
        if (options.conditionCostReorder()) list.add(new ConditionCostReorderPass(strictQuota));
        if (options.switchFormation()) list.add(new SwitchFormationPass(strictQuota));
        if (options.tailRecToLoop()) list.add(new TailRecToLoopPass(strictQuota));
        if (options.forEachFusion()) list.add(new ForEachFusionPass(strictQuota));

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

        for (IrPass pass : passes) {
            current = targetId != null
                    ? pass.runOnFunction(current, targetId, am)
                    : pass.run(current, am);
            if (verifyAfterEachPass) IrVerifier.assertValid(current);
        }
        return new RunResult(current);
    }
}
