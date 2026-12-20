package com.mcfjit.ir.pass;

import com.mcfjit.ir.analysis.AnalysisManager;
import com.mcfjit.ir.model.IrPack;
import com.mcfjit.ir.model.ResourceId;

/**
 * Stateless Layer-1 {@code SemanticIR} optimization pass transforming an {@link IrPack}.
 */
public interface IrPass {
    String name();
    IrPack run(IrPack pack);

    /**
     * Runs this pass using a shared {@link AnalysisManager} so read-only and no-op passes
     * reuse cached {@code EffectAnalyzer}/{@code CallGraph}/{@code ContextLivenessAnalysis}.
     */
    default IrPack run(IrPack pack, AnalysisManager analyses) {
        return run(pack);
    }

    /**
     * Runs this pass targeting ONLY {@code targetId} within {@code pack} (preserving all other
     * closure functions untouched for inter-procedural analysis without wasting optimization CPU
     * on non-root callees that will not be compiled in this unit).
     */
    default IrPack runOnFunction(IrPack pack, ResourceId targetId, AnalysisManager analyses) {
        return run(pack, analyses);
    }
}
