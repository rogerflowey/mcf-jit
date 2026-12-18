package com.mcfjit.ir.pass;

import com.mcfjit.ir.model.IrPack;

import java.util.ArrayList;
import java.util.List;

/**
 * Configurable Layer-1 optimization pipeline with per-pass toggle flags for A/B benchmarking
 * and differential verification.
 */
public final class IrPassPipeline {

    public record Options(
            boolean tagDevirtualize,
            boolean contextCanonicalize,
            boolean snapshotElimination,
            boolean conditionCostReorder,
            boolean scoreSwitch,
            boolean tailRecursionToLoop,
            boolean forkScopeFusion,
            boolean entityFieldBatch,
            boolean scoreSsaAndPromotion
    ) {
        public static Options allEnabled() {
            return new Options(true, true, true, true, true, true, true, true, true);
        }

        public static Options none() {
            return new Options(false, false, false, false, false, false, false, false, false);
        }
    }

    private final Options options;
    private final List<IrPass> passes;

    public IrPassPipeline(Options options) {
        this.options = options;
        List<IrPass> list = new ArrayList<>();
        if (options.tagDevirtualize()) list.add(new TagDevirtualizePass());
        if (options.contextCanonicalize()) list.add(new ContextCanonicalizePass(options.snapshotElimination()));
        if (options.conditionCostReorder()) list.add(new ConditionCostReorderPass());
        if (options.scoreSwitch()) list.add(new ScoreSwitchPass());
        if (options.tailRecursionToLoop()) list.add(new TailRecursionToLoopPass());
        if (options.forkScopeFusion()) list.add(new ForkScopeFusionPass());
        if (options.entityFieldBatch()) list.add(new EntityFieldBatchPass());
        if (options.scoreSsaAndPromotion()) list.add(new ScoreSsaAndPromotionPass());
        this.passes = List.copyOf(list);
    }

    public static IrPassPipeline allEnabled() {
        return new IrPassPipeline(Options.allEnabled());
    }

    public static IrPassPipeline none() {
        return new IrPassPipeline(Options.none());
    }

    public Options options() {
        return options;
    }

    public List<IrPass> passes() {
        return passes;
    }

    public IrPack run(IrPack pack) {
        IrPack current = pack;
        for (IrPass pass : passes) {
            current = pass.run(current);
        }
        return current;
    }
}
