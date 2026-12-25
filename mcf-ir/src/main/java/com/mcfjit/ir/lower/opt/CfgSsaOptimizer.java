package com.mcfjit.ir.lower.opt;

import com.mcfjit.ir.analysis.AnalysisManager;
import com.mcfjit.ir.analysis.ContextLivenessAnalysis;
import com.mcfjit.ir.analysis.EffectAnalyzer;
import com.mcfjit.ir.lower.LoweredFunction;
import com.mcfjit.ir.model.FunctionKind;
import com.mcfjit.ir.model.IrPack;
import com.mcfjit.ir.verify.IrVerifier;

import java.util.Objects;

/**
 * Layer-2 CFG + Local-SSA Optimization Pipeline (ADR-5).
 * <p>
 * Orchestrates 5 completely stateless, verifier-checked CFG/SSA stages over a {@link LoweredFunction}:
 * <ol>
 *   <li>{@link CfgSccpPass} — Wegman-Zadeck Sparse Conditional Constant Propagation &amp; dead branch folding</li>
 *   <li>{@link CfgGvnCsePass} — Dominator-Tree Global Value Numbering / CSE across straight-line &amp; diamond CFGs</li>
 *   <li>{@link CfgLicmPass} — Natural-Loop LICM covering BOTH lowered {@code Loop} AND {@code ForEachEntity} loops</li>
 *   <li>{@link CfgFenceElimPass} — Post-Dominator Redundant Synchronization Fence Elimination via {@code EffectSummary.blocksFence}</li>
 *   <li>{@link CfgDsePass} — Fixed-Point Backward Dead Store Elimination on the closed {@code EffectSummary} lattice</li>
 * </ol>
 */
public final class CfgSsaOptimizer {

    private CfgSsaOptimizer() {}

    public record Options(
            boolean enableSccp,
            boolean enableGvnCse,
            boolean enableCfgLicm,
            boolean enableFenceElim,
            boolean enableDse,
            boolean verifyIr
    ) {
        public static Options allEnabled() {
            return new Options(true, true, true, true, true, false);
        }

        public static Options allEnabledVerified() {
            return new Options(true, true, true, true, true, true);
        }

        public static Options none() {
            return new Options(false, false, false, false, false, false);
        }
    }

    public record Result(
            LoweredFunction function,
            int sccpConstantsPropagated,
            int sccpBranchesFolded,
            int sccpBlocksRemoved,
            int gvnEliminatedExprs,
            int licmHoistedCount,
            int fencesEliminated,
            int dseEliminatedInsts
    ) {
        public int totalTransformations() {
            return sccpConstantsPropagated + sccpBranchesFolded + sccpBlocksRemoved
                    + gvnEliminatedExprs + licmHoistedCount + fencesEliminated + dseEliminatedInsts;
        }
    }

    public static LoweredFunction optimize(LoweredFunction fn, IrPack pack) {
        return optimize(fn, pack, new AnalysisManager(), Options.allEnabled()).function();
    }

    public static Result optimize(LoweredFunction fn, IrPack pack, AnalysisManager analyses, Options options) {
        Objects.requireNonNull(fn, "fn");
        Objects.requireNonNull(options, "options");
        if (fn.kind() == FunctionKind.DYNAMIC_MACRO) {
            return new Result(fn, 0, 0, 0, 0, 0, 0, 0);
        }
        AnalysisManager am = analyses != null ? analyses : new AnalysisManager();
        EffectAnalyzer ea = pack != null ? am.effects(pack) : null;
        ContextLivenessAnalysis ctxLive = pack != null ? am.contextLiveness(pack) : null;

        LoweredFunction current = fn;
        if (options.verifyIr()) {
            IrVerifier.assertValid(current);
        }

        int sccpConsts = 0;
        int sccpBranches = 0;
        int sccpBlocks = 0;
        int gvnElim = 0;
        int licmHoisted = 0;
        int fencesElim = 0;
        int dseElim = 0;

        // Stage 1: SCCP
        if (options.enableSccp()) {
            CfgSccpPass.SccpResult sr = CfgSccpPass.run(current, am.cfg(current), am.ssaForm(current));
            current = sr.function();
            sccpConsts = sr.constantsPropagated();
            sccpBranches = sr.branchesFolded();
            sccpBlocks = sr.blocksRemoved();
            if (options.verifyIr()) IrVerifier.assertValid(current);
        }

        // Stage 2: GVN / CSE
        if (options.enableGvnCse()) {
            CfgGvnCsePass.GvnResult gr = CfgGvnCsePass.run(
                    current, pack, ea, am.cfg(current), am.dominatorTree(current), am.ssaForm(current));
            current = gr.function();
            gvnElim = gr.eliminatedExprs();
            if (options.verifyIr()) IrVerifier.assertValid(current);
        }

        // Stage 3: CFG Natural-Loop LICM (Loop + ForEachEntity!)
        if (options.enableCfgLicm()) {
            CfgLicmPass.LicmResult lr = CfgLicmPass.run(
                    current, pack, ea, am.cfg(current), am.dominatorTree(current), am.naturalLoops(current));
            current = lr.function();
            licmHoisted = lr.hoistedCount();
            if (options.verifyIr()) IrVerifier.assertValid(current);
        }

        // Stage 4: Fixed-Point Backward DSE (prunes dead `at @s` Ctx reads/writes & dead copies BEFORE fence elim!)
        if (options.enableDse()) {
            CfgDsePass.DseResult dr = CfgDsePass.run(current, pack, ea, ctxLive, am.cfg(current));
            current = dr.function();
            dseElim += dr.eliminatedInsts();
            if (options.verifyIr()) IrVerifier.assertValid(current);
        }

        // Stage 5: Post-Dominator Redundant Fence Elimination
        if (options.enableFenceElim()) {
            CfgFenceElimPass.FenceElimResult fr = CfgFenceElimPass.run(
                    current, pack, ea, am.cfg(current), am.postDominatorTree(current));
            current = fr.function();
            fencesElim = fr.eliminatedFences();
            if (options.verifyIr()) IrVerifier.assertValid(current);
        }

        // Stage 6: Follow-up DSE when fence elimination exposed newly dead overwritten EntityField writes
        if (options.enableDse() && fencesElim > 0) {
            CfgDsePass.DseResult dr2 = CfgDsePass.run(current, pack, ea, ctxLive, am.cfg(current));
            current = dr2.function();
            dseElim += dr2.eliminatedInsts();
            if (options.verifyIr()) IrVerifier.assertValid(current);
        }

        return new Result(current, sccpConsts, sccpBranches, sccpBlocks, gvnElim, licmHoisted, fencesElim, dseElim);
    }
}
