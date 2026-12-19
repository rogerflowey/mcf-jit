package com.mcfjit.ir.pass;

import com.mcfjit.ir.analysis.AnalysisManager;
import com.mcfjit.ir.model.IrPack;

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
}
