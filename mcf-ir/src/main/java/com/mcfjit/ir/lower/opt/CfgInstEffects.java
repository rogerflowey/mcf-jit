package com.mcfjit.ir.lower.opt;

import com.mcfjit.ir.analysis.ContextLivenessAnalysis;
import com.mcfjit.ir.analysis.EffectAnalyzer;
import com.mcfjit.ir.analysis.EffectSummary;
import com.mcfjit.ir.analysis.EntityEffect;
import com.mcfjit.ir.analysis.ScoreEffect;
import com.mcfjit.ir.analysis.StorageEffect;
import com.mcfjit.ir.lower.LoweredFunction;
import com.mcfjit.ir.lower.LoweredInst;
import com.mcfjit.ir.lower.SemanticToCfgLowerer;
import com.mcfjit.ir.model.*;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.function.UnaryOperator;

/**
 * Exhaustive Java 21 helpers for Layer-2 {@link LoweredInst} effect summarization,
 * local-variable use/def queries, and expression rewriting.
 */
final class CfgInstEffects {

    private CfgInstEffects() {}

    /** Computes the exact closed {@link EffectSummary} of executing a single Layer-2 {@link LoweredInst}. */
    static EffectSummary analyzeInst(LoweredInst inst, LoweredFunction fn, IrPack pack, EffectAnalyzer ea) {
        return switch (inst) {
            case LoweredInst.SlotLoad ignored -> EffectSummary.PURE;
            case LoweredInst.SlotFlush sf -> new EffectSummary(0, 0, ScoreEffect.writeSlot(sf.slot(), pack),
                    StorageEffect.NONE, EntityEffect.NONE, false, false, false, false);
            case LoweredInst.CtxSave cs -> new EffectSummary(cs.mask(), 0, ScoreEffect.NONE,
                    StorageEffect.NONE, EntityEffect.NONE, false, false, false, false);
            case LoweredInst.CtxRestore cr -> new EffectSummary(0, cr.mask(), ScoreEffect.NONE,
                    StorageEffect.NONE, EntityEffect.NONE, false, false, false, false);
            case LoweredInst.CtxMaterialize ignored -> new EffectSummary(StateLoc.CTX_ALL_MASK, 0,
                    ScoreEffect.NONE, StorageEffect.NONE, EntityEffect.NONE, false, false, false, false);
            case LoweredInst.QuotaCheck ignored -> EffectSummary.PURE;
            case LoweredInst.WriteStateInst ws -> EffectAnalyzer.analyzeExprStatic(ws.value(), pack)
                    .merge(ws.target().writeEffect(pack));
            case LoweredInst.IntrinsicInst ii -> {
                EffectSummary acc = ii.desc().computeEffect(ii.args(), pack);
                for (Expr a : ii.args()) acc = acc.merge(EffectAnalyzer.analyzeExprStatic(a, pack));
                yield acc;
            }
            case LoweredInst.StoreCommit sc -> sc.mode() == StoreMode.COUNT_SUCCESS
                    ? EffectSummary.COUNT_SUCCESS
                    : sc.sink().writeEffect(pack);
            case LoweredInst.SetLastResult ignored -> EffectSummary.PURE;
            case LoweredInst.ReadLastResult ignored -> EffectSummary.PURE;
            case LoweredInst.WriteLastResult wlr -> EffectAnalyzer.analyzeExprStatic(wlr.success(), pack)
                    .merge(EffectAnalyzer.analyzeExprStatic(wlr.result(), pack));
            case LoweredInst.CondBranch cb -> EffectAnalyzer.analyzeExprStatic(cb.cond(), pack);
            case LoweredInst.SwitchInst sw -> EffectAnalyzer.analyzeExprStatic(sw.scrutinee(), pack);
            case LoweredInst.Jump ignored -> EffectSummary.PURE;
            case LoweredInst.ForkLoopBegin flb -> {
                if (flb.relation() != null) {
                    long relFields = (flb.relation() == EntityRelation.PASSENGERS
                            || flb.relation() == EntityRelation.VEHICLE
                            || flb.relation() == EntityRelation.CONTROLLER)
                            ? EntityFieldId.PASSENGERS.bitMask()
                            : -1L;
                    yield new EffectSummary(StateLoc.CTX_EXECUTOR_MASK, 0, ScoreEffect.NONE, StorageEffect.NONE,
                            EntityEffect.readFields(-1L, relFields, true), false, false, false, false);
                }
                yield EffectAnalyzer.selectorReadEffect(flb.selector());
            }
            case LoweredInst.ForkLoopNext ignored -> EffectSummary.PURE;
            case LoweredInst.LoopMarkIter ignored -> EffectSummary.PURE;
            case LoweredInst.CallInst ci -> {
                EffectSummary acc = analyzeCallTarget(ci.target(), pack, ea);
                for (Expr a : ci.args()) acc = acc.merge(EffectAnalyzer.analyzeExprStatic(a, pack));
                yield acc;
            }
            case LoweredInst.BranchIfCalleeReturned ignored -> EffectSummary.PURE;
            case LoweredInst.ReturnInst ri -> {
                EffectSummary inner = ri.value() != null ? EffectAnalyzer.analyzeExprStatic(ri.value(), pack) : EffectSummary.PURE;
                yield new EffectSummary(
                        inner.ctxReadMask(), inner.ctxWriteMask(),
                        inner.scores(), inner.storage(), inner.entities(),
                        inner.readsBlocks(), inner.writesBlocks(),
                        inner.opaqueWorldBarrier(), true,
                        inner.readsWorldGlobals(), inner.writesWorldGlobals(), inner.usesRng(),
                        inner.readsBossbar(), inner.writesBossbar(), inner.observableIo());
            }
            case LoweredInst.ExitInst ignored -> EffectSummary.PURE;
        };
    }

    private static EffectSummary analyzeCallTarget(Callee target, IrPack pack, EffectAnalyzer ea) {
        if (ea == null) return EffectSummary.OPAQUE_BARRIER;
        return switch (target) {
            case Callee.Direct d -> ea.functionEffect(d.target());
            case Callee.Tag t -> {
                if (pack == null || !pack.isTagKnown(t.tagId())) yield EffectSummary.OPAQUE_BARRIER;
                EffectSummary acc = EffectSummary.PURE;
                for (ResourceId tid : pack.tagTargets(t.tagId())) acc = acc.merge(ea.functionEffect(tid));
                yield acc;
            }
            case Callee.TagMacro tm -> {
                if (pack == null || !pack.isTagKnown(tm.tagId())) yield EffectSummary.OPAQUE_BARRIER;
                List<ResourceId> targets = pack.tagTargets(tm.tagId());
                EffectSummary acc = targets.isEmpty() ? EffectSummary.OPAQUE_BARRIER : EffectSummary.PURE;
                for (ResourceId tid : targets) acc = acc.merge(ea.functionEffect(tid));
                if (tm.argStorageNs() != null && tm.argStoragePath() != null) {
                    acc = acc.merge(new StateLoc.Storage(tm.argStorageNs(), tm.argStoragePath()).readEffect());
                }
                if (tm.argEntityTarget() != null) {
                    acc = acc.merge(new StateLoc.EntityPath(tm.argEntityTarget(),
                            tm.argEntityPath() == null ? CompiledPath.ROOT : tm.argEntityPath()).readEffect());
                }
                if (tm.argBlockPos() != null) {
                    acc = acc.merge(new StateLoc.BlockPath(tm.argBlockPos(),
                            tm.argBlockPath() == null ? CompiledPath.ROOT : tm.argBlockPath()).readEffect());
                }
                yield acc;
            }
            case Callee.ParamMacro pm -> {
                EffectSummary acc = ea.functionEffect(pm.target());
                if (pm.argStorageNs() != null && pm.argStoragePath() != null) {
                    acc = acc.merge(new StateLoc.Storage(pm.argStorageNs(), pm.argStoragePath()).readEffect());
                }
                if (pm.argEntityTarget() != null) {
                    acc = acc.merge(new StateLoc.EntityPath(pm.argEntityTarget(),
                            pm.argEntityPath() == null ? CompiledPath.ROOT : pm.argEntityPath()).readEffect());
                }
                yield acc;
            }
            case Callee.DynamicMacro ignored -> EffectSummary.OPAQUE_BARRIER;
            case Callee.DynamicTarget ignored -> EffectSummary.OPAQUE_BARRIER;
        };
    }

    /** Rewrites every top-level {@link Expr} operand of {@code inst} using {@code fn}. */
    static LoweredInst mapInstExprs(LoweredInst inst, UnaryOperator<Expr> fn) {
        return switch (inst) {
            case LoweredInst.WriteStateInst ws -> {
                Expr nv = fn.apply(ws.value());
                yield nv == ws.value() ? ws : new LoweredInst.WriteStateInst(
                        ws.target(), nv, ws.targetPromotedIdx(), ws.captureResult(), ws.sourceLine());
            }
            case LoweredInst.IntrinsicInst ii -> {
                List<Expr> orig = ii.args();
                List<Expr> mapped = null;
                for (int i = 0; i < orig.size(); i++) {
                    Expr na = fn.apply(orig.get(i));
                    if (na != orig.get(i)) {
                        if (mapped == null) {
                            mapped = new ArrayList<>(orig.size());
                            for (int j = 0; j < i; j++) mapped.add(orig.get(j));
                        }
                        mapped.add(na);
                    } else if (mapped != null) {
                        mapped.add(orig.get(i));
                    }
                }
                yield mapped == null ? ii : new LoweredInst.IntrinsicInst(
                        ii.desc(), mapped, ii.dstLocal(), ii.captureResult(), ii.sourceLine(),
                        ii.returnRunMode(), ii.explicitReturnCheck());
            }
            case LoweredInst.CondBranch cb -> {
                Expr nc = fn.apply(cb.cond());
                yield nc == cb.cond() ? cb : new LoweredInst.CondBranch(
                        nc, cb.trueBlockId(), cb.falseBlockId(), cb.writeCountToLastResult(), cb.sourceLine());
            }
            case LoweredInst.SwitchInst sw -> {
                Expr ns = fn.apply(sw.scrutinee());
                yield ns == sw.scrutinee() ? sw : new LoweredInst.SwitchInst(
                        ns, sw.keys(), sw.targetBlockIds(), sw.defaultBlockId(), sw.sourceLine());
            }
            case LoweredInst.CallInst ci -> {
                List<Expr> orig = ci.args();
                List<Expr> mapped = null;
                for (int i = 0; i < orig.size(); i++) {
                    Expr na = fn.apply(orig.get(i));
                    if (na != orig.get(i)) {
                        if (mapped == null) {
                            mapped = new ArrayList<>(orig.size());
                            for (int j = 0; j < i; j++) mapped.add(orig.get(j));
                        }
                        mapped.add(na);
                    } else if (mapped != null) {
                        mapped.add(orig.get(i));
                    }
                }
                if (mapped == null) yield ci;
                List<Expr> immMapped = List.copyOf(mapped);
                SemanticToCfgLowerer.MacroCallDesc newDesc = ci.macroDesc();
                Object[] newPrepacked = null;
                if (newDesc != null) {
                    newDesc = new SemanticToCfgLowerer.MacroCallDesc(
                            newDesc.target(),
                            newDesc.boundArgNames(),
                            immMapped,
                            newDesc.argStorageNs(),
                            newDesc.argStoragePath(),
                            newDesc.argEntityTarget(),
                            newDesc.argEntityPath(),
                            newDesc.targetParamNames(),
                            newDesc.isTag(),
                            newDesc.argBlockPos(),
                            newDesc.argBlockPath()
                    );
                    if (ci.target() instanceof Callee.ParamMacro pm
                            && pm.argStorageNs() == null && pm.argEntityTarget() == null
                            && !newDesc.targetParamNames().isEmpty()) {
                        newPrepacked = SemanticToCfgLowerer.tryPrepackConstantMacroArgs(
                                newDesc.boundArgNames(), immMapped, newDesc.targetParamNames());
                    }
                }
                yield new LoweredInst.CallInst(
                        ci.target(), immMapped, ci.callSiteId(), newDesc, newPrepacked,
                        ci.captureResult(), ci.bailoutBlockId(), ci.sourceLine(),
                        ci.returnRunMode(), ci.calleeMayReturn());
            }
            case LoweredInst.ReturnInst ri -> {
                if (ri.value() == null) yield ri;
                Expr nv = fn.apply(ri.value());
                yield nv == ri.value() ? ri : new LoweredInst.ReturnInst(
                        nv, ri.isFail(), ri.fromLastResult(), ri.nonPropLoopId(),
                        ri.nonPropLoopExitBlockId(), ri.exitBlockId(), ri.sourceLine());
            }
            case LoweredInst.SlotLoad ignored -> inst;
            case LoweredInst.SlotFlush ignored -> inst;
            case LoweredInst.CtxSave ignored -> inst;
            case LoweredInst.CtxRestore ignored -> inst;
            case LoweredInst.CtxMaterialize ignored -> inst;
            case LoweredInst.QuotaCheck ignored -> inst;
            case LoweredInst.StoreCommit ignored -> inst;
            case LoweredInst.SetLastResult ignored -> inst;
            case LoweredInst.ReadLastResult ignored -> inst;
            case LoweredInst.WriteLastResult wlr -> {
                Expr ns = fn.apply(wlr.success());
                Expr nr = fn.apply(wlr.result());
                yield (ns == wlr.success() && nr == wlr.result())
                        ? wlr
                        : new LoweredInst.WriteLastResult(ns, nr, wlr.sourceLine());
            }
            case LoweredInst.Jump ignored -> inst;
            case LoweredInst.ForkLoopBegin ignored -> inst;
            case LoweredInst.ForkLoopNext ignored -> inst;
            case LoweredInst.LoopMarkIter ignored -> inst;
            case LoweredInst.BranchIfCalleeReturned ignored -> inst;
            case LoweredInst.ExitInst ignored -> inst;
        };
    }

    /** Collects all JVM local IDs read by {@code inst} (excluding a pure write destination). */
    static void collectUsedLocals(LoweredInst inst, Set<Integer> out) {
        switch (inst) {
            case LoweredInst.WriteStateInst ws -> {
                if (!(ws.target() instanceof StateLoc.Local)) {
                    IrTraversal.collectUsedLocals(ws.target(), out);
                }
                IrTraversal.collectUsedLocals(ws.value(), out);
            }
            case LoweredInst.IntrinsicInst ii -> {
                for (Expr a : ii.args()) IrTraversal.collectUsedLocals(a, out);
            }
            case LoweredInst.StoreCommit sc -> IrTraversal.collectUsedLocals(sc.sink(), out);
            case LoweredInst.CondBranch cb -> IrTraversal.collectUsedLocals(cb.cond(), out);
            case LoweredInst.SwitchInst sw -> IrTraversal.collectUsedLocals(sw.scrutinee(), out);
            case LoweredInst.CallInst ci -> {
                IrTraversal.collectUsedLocals(ci.target(), out);
                for (Expr a : ci.args()) IrTraversal.collectUsedLocals(a, out);
            }
            case LoweredInst.ReturnInst ri -> IrTraversal.collectUsedLocals(ri.value(), out);
            case LoweredInst.SlotLoad ignored -> {}
            case LoweredInst.SlotFlush ignored -> {}
            case LoweredInst.CtxSave ignored -> {}
            case LoweredInst.CtxRestore ignored -> {}
            case LoweredInst.CtxMaterialize ignored -> {}
            case LoweredInst.QuotaCheck ignored -> {}
            case LoweredInst.SetLastResult ignored -> {}
            case LoweredInst.ReadLastResult ignored -> {}
            case LoweredInst.WriteLastResult wlr -> {
                IrTraversal.collectUsedLocals(wlr.success(), out);
                IrTraversal.collectUsedLocals(wlr.result(), out);
            }
            case LoweredInst.Jump ignored -> {}
            case LoweredInst.ForkLoopBegin ignored -> {}
            case LoweredInst.ForkLoopNext ignored -> {}
            case LoweredInst.LoopMarkIter ignored -> {}
            case LoweredInst.BranchIfCalleeReturned ignored -> {}
            case LoweredInst.ExitInst ignored -> {}
        }
    }

    /** Computes the fine-grained 8-bit {@code CtxSlot} read mask of {@code inst}. */
    static int fineCtxReads(LoweredInst inst, IrPack pack, ContextLivenessAnalysis liveness) {
        return switch (inst) {
            case LoweredInst.WriteStateInst ws -> {
                int targetRead = (ws.target() instanceof StateLoc.Ctx || ws.target() instanceof StateLoc.Local)
                        ? 0
                        : ContextLivenessAnalysis.coarseToFineMask(ws.target().writeEffect().ctxReadMask());
                yield targetRead | ContextLivenessAnalysis.exprFineCtxReadStatic(ws.value(), pack);
            }
            case LoweredInst.IntrinsicInst ii -> {
                int m = ContextLivenessAnalysis.coarseToFineMask(
                        ii.desc().computeEffect(ii.args(), pack).ctxReadMask()
                                | ContextLivenessAnalysis.opDescImplicitCtxMask(ii.desc(), ii.args()));
                for (Expr a : ii.args()) m |= ContextLivenessAnalysis.exprFineCtxReadStatic(a, pack);
                yield m;
            }
            case LoweredInst.CtxSave cs -> ContextLivenessAnalysis.coarseToFineMask(cs.mask());
            case LoweredInst.CtxMaterialize ignored -> ContextLivenessAnalysis.BIT_ALL;
            case LoweredInst.StoreCommit sc -> {
                int sinkFine = ContextLivenessAnalysis.coarseToFineMask(sc.sink().writeEffect().ctxReadMask());
                if (sc.boundCtxSaveSlot() >= 0) {
                    // StoreCommit reads bound EXECUTOR, POS, and DIM (level) from boundCtxSaveSlot;
                    // ROT / ANCHOR remain live reads if required by the sink!
                    int boundMask = ContextLivenessAnalysis.coarseToFineMask(
                            StateLoc.CTX_EXECUTOR_MASK | StateLoc.CTX_POS_MASK | StateLoc.CTX_DIM_MASK);
                    yield sinkFine & ~boundMask;
                }
                yield sinkFine;
            }
            case LoweredInst.CondBranch cb -> ContextLivenessAnalysis.exprFineCtxReadStatic(cb.cond(), pack);
            case LoweredInst.SwitchInst sw -> ContextLivenessAnalysis.exprFineCtxReadStatic(sw.scrutinee(), pack);
            case LoweredInst.ForkLoopBegin flb -> flb.relation() != null
                    ? ContextLivenessAnalysis.BIT_EXECUTOR
                    : ContextLivenessAnalysis.coarseToFineMask(EffectAnalyzer.selectorReadEffect(flb.selector()).ctxReadMask());
            case LoweredInst.CallInst ci -> {
                int callNeed = liveness == null ? ContextLivenessAnalysis.BIT_ALL : switch (ci.target()) {
                    case Callee.Direct d -> liveness.fineLiveInMask(d.target());
                    case Callee.Tag t -> {
                        if (pack == null || !pack.isTagKnown(t.tagId())) yield ContextLivenessAnalysis.BIT_ALL;
                        int acc = 0;
                        for (ResourceId tid : pack.tagTargets(t.tagId())) acc |= liveness.fineLiveInMask(tid);
                        yield acc;
                    }
                    case Callee.TagMacro ignored -> ContextLivenessAnalysis.BIT_ALL;
                    case Callee.DynamicMacro ignored -> ContextLivenessAnalysis.BIT_ALL;
                    case Callee.DynamicTarget ignored -> ContextLivenessAnalysis.BIT_ALL;
                    case Callee.ParamMacro pm -> {
                        int m = liveness.fineLiveInMask(pm.target());
                        if (pm.argEntityTarget() != null) {
                            m |= ContextLivenessAnalysis.coarseToFineMask(EffectAnalyzer.entityRefCtxRead(pm.argEntityTarget()));
                        }
                        yield m;
                    }
                };
                for (Expr a : ci.args()) callNeed |= ContextLivenessAnalysis.exprFineCtxReadStatic(a, pack);
                yield callNeed;
            }
            case LoweredInst.ReturnInst ri -> ContextLivenessAnalysis.exprFineCtxReadStatic(ri.value(), pack);
            case LoweredInst.SlotLoad ignored -> 0;
            case LoweredInst.SlotFlush ignored -> 0;
            case LoweredInst.CtxRestore ignored -> 0;
            case LoweredInst.QuotaCheck ignored -> 0;
            case LoweredInst.SetLastResult ignored -> 0;
            case LoweredInst.ReadLastResult ignored -> 0;
            case LoweredInst.WriteLastResult wlr ->
                    ContextLivenessAnalysis.exprFineCtxReadStatic(wlr.success(), pack)
                            | ContextLivenessAnalysis.exprFineCtxReadStatic(wlr.result(), pack);
            case LoweredInst.Jump ignored -> 0;
            case LoweredInst.ForkLoopNext ignored -> 0;
            case LoweredInst.LoopMarkIter ignored -> 0;
            case LoweredInst.BranchIfCalleeReturned ignored -> 0;
            case LoweredInst.ExitInst ignored -> 0;
        };
    }

    /** Returns the highest local ID currently present in {@code fn.localTypes()} (or -1 if empty). */
    static int maxLocalId(LoweredFunction fn) {
        int max = -1;
        for (Integer id : fn.localTypes().keySet()) {
            if (id > max) max = id;
        }
        return max;
    }
}
