package com.mcfjit.ir.lower.opt;

import com.mcfjit.ir.analysis.ContextLivenessAnalysis;
import com.mcfjit.ir.analysis.EffectAnalyzer;
import com.mcfjit.ir.analysis.EffectSummary;
import com.mcfjit.ir.lower.BasicBlock;
import com.mcfjit.ir.lower.LoweredFunction;
import com.mcfjit.ir.lower.LoweredInst;
import com.mcfjit.ir.model.*;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Layer-2 CFG Natural-Loop Invariant Code Motion ({@code LICM}).
 * <p>
 * Uniformly operates on natural loops discovered by {@link NaturalLoops}, covering BOTH lowered
 * {@code IrOp.Loop} loops AND lowered {@code IrOp.ForEachEntity} ({@code ForkLoopBegin}/{@code ForkLoopNext}) loops!
 * <p>
 * Inserts a dedicated preheader block {@code PH} on each loop's outside entry edge(s)
 * (for {@code ForEachEntity}, {@code ForkLoopBegin.bodyBlockId -> PH -> header}, executing strictly once
 * iff &ge; 1 entity matches and skipped on every {@code ForkLoopNext} back-edge!).
 */
public final class CfgLicmPass {

    private CfgLicmPass() {}

    public record LicmResult(LoweredFunction function, int hoistedCount) {}

    public static LicmResult run(LoweredFunction fn, IrPack pack, EffectAnalyzer ea) {
        return run(fn, pack, ea, null, null, null);
    }

    public static LicmResult run(
            LoweredFunction fn,
            IrPack pack,
            EffectAnalyzer ea,
            CfgGraph initialCfg,
            DominatorTree initialDom,
            NaturalLoops initialLoops
    ) {
        LoweredFunction current = fn;
        int totalHoisted = 0;

        // Repeat up to 4 rounds so expressions hoisted out of an inner loop into an outer loop's body
        // can cascade further out of the outer loop!
        for (int round = 0; round < 4; round++) {
            CfgGraph cfg = (round == 0 && initialCfg != null) ? initialCfg : CfgGraph.build(current);
            DominatorTree dom = (round == 0 && initialDom != null) ? initialDom : DominatorTree.compute(cfg);
            NaturalLoops loops = (round == 0 && initialLoops != null) ? initialLoops : NaturalLoops.compute(cfg, dom);
            if (loops.isEmpty()) break;

            int[] roundHoisted = new int[1];
            LoweredFunction next = runSingleRound(current, pack, ea, cfg, dom, loops, roundHoisted);
            totalHoisted += roundHoisted[0];
            current = next;
            if (roundHoisted[0] == 0) break;
        }
        return new LicmResult(current, totalHoisted);
    }

    private static LoweredFunction runSingleRound(
            LoweredFunction fn,
            IrPack pack,
            EffectAnalyzer ea,
            CfgGraph cfg,
            DominatorTree dom,
            NaturalLoops loops,
            int[] hoistedCounter
    ) {
        int origBlockCount = fn.blocks().size();
        List<List<LoweredInst>> mutableBlocks = new ArrayList<>(origBlockCount + loops.loops().size());
        for (BasicBlock bb : fn.blocks()) {
            mutableBlocks.add(new ArrayList<>(bb.instructions()));
        }
        Map<Integer, ValueType> localTypes = new LinkedHashMap<>(fn.localTypes());
        int[] nextLocalId = new int[]{CfgInstEffects.maxLocalId(fn) + 1};

        // Precompute defining blocks of every local so we verify strict dominance before hoisting
        Map<Integer, Set<Integer>> localDefBlocks = new HashMap<>();
        for (int b : cfg.rpoOrder()) {
            for (LoweredInst inst : fn.blocks().get(b).instructions()) {
                recordLocalDefs(inst, b, localDefBlocks);
            }
        }

        // Process innermost loops first; skip an outer loop in this round if one of its inner loops created a preheader
        // (outer loop will be cleanly processed in the next round with fresh NaturalLoops!)
        Set<Integer> mutatedOuterHeaders = new HashSet<>();

        for (NaturalLoops.NaturalLoop loop : loops.loopsInnermostFirst()) {
            int header = loop.headerBlockId();
            if (header == 0 || loop.entryPredecessors().isEmpty() || mutatedOuterHeaders.contains(header)) {
                continue;
            }

            // Collect loop-wide effects and mutations across all blocks in loop.bodyBlocks()
            EffectAnalyzer.MutableEffectAcc loopEffAcc = new EffectAnalyzer.MutableEffectAcc();
            Set<Integer> writtenLocals = new HashSet<>();
            int writtenFineCtx = 0;
            Set<Integer> writtenPromoted = new HashSet<>();
            Map<Integer, Integer> localDefCountInLoop = new HashMap<>();

            if (loop.isForkLoop() && loop.forkElemLocal() >= 0) {
                writtenLocals.add(loop.forkElemLocal());
            }

            List<Integer> loopBodyRpo = new ArrayList<>(loop.bodyBlocks().size());
            for (int b : loop.bodyBlocks()) {
                loopBodyRpo.add(b);
                for (LoweredInst inst : mutableBlocks.get(b)) {
                    loopEffAcc.merge(CfgInstEffects.analyzeInst(inst, fn, pack, ea));
                    switch (inst) {
                        case LoweredInst.WriteStateInst ws -> {
                            if (ws.target() instanceof StateLoc.Local l) {
                                writtenLocals.add(l.id());
                                localDefCountInLoop.merge(l.id(), 1, Integer::sum);
                            } else if (ws.target() instanceof StateLoc.Ctx c) {
                                writtenFineCtx |= ContextLivenessAnalysis.slotBit(c.slot());
                            }
                            if (ws.targetPromotedIdx() >= 0) {
                                writtenPromoted.add(ws.targetPromotedIdx());
                            }
                        }
                        case LoweredInst.IntrinsicInst ii -> {
                            if (ii.dstLocal() >= 0) {
                                writtenLocals.add(ii.dstLocal());
                                localDefCountInLoop.merge(ii.dstLocal(), 1, Integer::sum);
                            }
                            String dname = ii.desc().name();
                            if (dname.equals("score.div") || dname.equals("score.mod")
                                    || dname.equals("score.reset") || dname.equals("score.swap")
                                    || dname.equals("score.ensure_present")) {
                                for (Expr a : ii.args()) {
                                    if (a instanceof Expr.Const c && c.value() instanceof ScoreSlot ss) {
                                        int pIdx = fn.promotedIndexOf(ss);
                                        if (pIdx >= 0) writtenPromoted.add(pIdx);
                                    }
                                }
                            }
                        }
                        case LoweredInst.CtxRestore cr -> writtenFineCtx |= ContextLivenessAnalysis.coarseToFineMask(cr.mask());
                        case LoweredInst.SlotLoad sl -> writtenPromoted.add(sl.promotedIdx());
                        case LoweredInst.StoreCommit sc -> {
                            if (sc.promotedIdx() >= 0) writtenPromoted.add(sc.promotedIdx());
                        }
                        case LoweredInst.ForkLoopBegin flb -> {
                            writtenLocals.add(flb.elemLocal());
                            localDefCountInLoop.merge(flb.elemLocal(), 1, Integer::sum);
                        }
                        case LoweredInst.ForkLoopNext fln -> {
                            writtenLocals.add(fln.elemLocal());
                            localDefCountInLoop.merge(fln.elemLocal(), 1, Integer::sum);
                        }
                        case LoweredInst.SlotFlush ignored -> {}
                        case LoweredInst.CtxSave ignored -> {}
                        case LoweredInst.CtxMaterialize ignored -> {}
                        case LoweredInst.QuotaCheck ignored -> {}
                        case LoweredInst.SetLastResult ignored -> {}
                        case LoweredInst.ReadLastResult rlr -> {
                            if (rlr.dstSuccessLocal() >= 0) {
                                writtenLocals.add(rlr.dstSuccessLocal());
                                localDefCountInLoop.merge(rlr.dstSuccessLocal(), 1, Integer::sum);
                            }
                            if (rlr.dstResultLocal() >= 0) {
                                writtenLocals.add(rlr.dstResultLocal());
                                localDefCountInLoop.merge(rlr.dstResultLocal(), 1, Integer::sum);
                            }
                        }
                        case LoweredInst.WriteLastResult ignored -> {}
                        case LoweredInst.CondBranch ignored -> {}
                        case LoweredInst.SwitchInst ignored -> {}
                        case LoweredInst.Jump ignored -> {}
                        case LoweredInst.LoopMarkIter ignored -> {}
                        case LoweredInst.CallInst ignored -> {}
                        case LoweredInst.BranchIfCalleeReturned ignored -> {}
                        case LoweredInst.ReturnInst ignored -> {}
                        case LoweredInst.ExitInst ignored -> {}
                    }
                }
            }

            List<LoweredInst> preheaderInsts = new ArrayList<>();
            Map<Expr, StateLoc.Local> hoistedExprs = new LinkedHashMap<>();
            final EffectSummary finalLoopEff = loopEffAcc.build();
            final int finalWrittenFineCtx = writtenFineCtx;

            // Scan ONLY loop.bodyBlocks() in RPO order (O(|loop| log |loop|) instead of scanning all cfg.rpoOrder()!)
            if (loopBodyRpo.size() > 1) {
                loopBodyRpo.sort((a, b2) -> Integer.compare(cfg.rpoIndex(a), cfg.rpoIndex(b2)));
            }
            for (int b : loopBodyRpo) {
                List<LoweredInst> blockInsts = mutableBlocks.get(b);
                List<LoweredInst> newInsts = new ArrayList<>(blockInsts.size());
                boolean blockChanged = false;

                for (LoweredInst inst : blockInsts) {
                    // Case 1: Hoist pure PURE_FUNC IntrinsicInst with all invariant args into a FRESH preheader local,
                    // keeping `WriteStateInst(Local(dstLocal), Load(fresh))` in block `b` so pre-loop or conditional
                    // definitions of `dstLocal` are NEVER clobbered!
                    if (inst instanceof LoweredInst.IntrinsicInst ii
                            && ii.desc().isPure()
                            && ii.dstLocal() >= 0
                            && ii.desc().returnType() != ValueType.VOID
                            && !ii.captureResult()
                            && localDefCountInLoop.getOrDefault(ii.dstLocal(), 0) == 1) {
                        EffectSummary ie = CfgInstEffects.analyzeInst(ii, fn, pack, ea);
                        int iFineCtx = ContextLivenessAnalysis.coarseToFineMask(ie.ctxReadMask());
                        if (ie.isSideEffectFree()
                                && !finalLoopEff.conflictsWith(ie)
                                && (iFineCtx & finalWrittenFineCtx) == 0
                                && allArgsInvariant(ii.args(), header, fn, pack, finalLoopEff,
                                        writtenLocals, finalWrittenFineCtx, writtenPromoted, localDefBlocks, dom)) {
                            int freshId = nextLocalId[0]++;
                            ValueType retType = ii.desc().returnType();
                            localTypes.put(freshId, retType);
                            StateLoc.Local freshLoc = new StateLoc.Local(freshId, retType);
                            preheaderInsts.add(new LoweredInst.IntrinsicInst(
                                    ii.desc(), ii.args(), freshId, false, ii.sourceLine()));
                            newInsts.add(new LoweredInst.WriteStateInst(
                                    new StateLoc.Local(ii.dstLocal(), retType),
                                    new Expr.Load(freshLoc, retType),
                                    -1, false, ii.sourceLine()));
                            blockChanged = true;
                            continue;
                        }
                    }

                    // Case 2: Hoist invariant worth-hoisting subexpressions out of instruction operands
                    int line = inst.sourceLine();
                    LoweredInst rewritten = CfgInstEffects.mapInstExprs(inst, expr ->
                            hoistInExpr(expr, header, line, fn, pack, finalLoopEff,
                                    writtenLocals, finalWrittenFineCtx, writtenPromoted, localDefBlocks, dom,
                                    localTypes, nextLocalId, hoistedExprs, preheaderInsts));
                    if (rewritten != inst) blockChanged = true;
                    newInsts.add(rewritten);
                }

                if (blockChanged) {
                    mutableBlocks.set(b, newInsts);
                }
            }

            if (!preheaderInsts.isEmpty()) {
                int phId = mutableBlocks.size();
                int phLine = preheaderInsts.get(0).sourceLine();
                preheaderInsts.add(new LoweredInst.Jump(header, phLine));
                mutableBlocks.add(preheaderInsts);

                // Redirect outside entry edges targeting `header` -> `phId`
                for (int pred : loop.entryPredecessors()) {
                    List<LoweredInst> predInsts = mutableBlocks.get(pred);
                    if (!predInsts.isEmpty()) {
                        int lastIdx = predInsts.size() - 1;
                        predInsts.set(lastIdx, redirectEntryEdge(predInsts.get(lastIdx), header, phId));
                    }
                }

                hoistedCounter[0] += preheaderInsts.size() - 1; // exclude trailing Jump
                NaturalLoops.NaturalLoop p = loop.parent();
                while (p != null) {
                    mutatedOuterHeaders.add(p.headerBlockId());
                    p = p.parent();
                }
            }
        }

        if (hoistedCounter[0] == 0) {
            return fn;
        }

        List<BasicBlock> built = new ArrayList<>(mutableBlocks.size());
        for (int i = 0; i < mutableBlocks.size(); i++) {
            built.add(new BasicBlock(i, mutableBlocks.get(i)));
        }
        return new LoweredFunction(
                fn.id(), fn.kind(), fn.params(), fn.sourceFile(),
                fn.promotedSlots(), localTypes,
                fn.ctxSaveSlotCount(), fn.forkLoopCount(), fn.loopCount(),
                fn.liveInCtxMask(), fn.exitBlockId(),
                built, fn.rawTemplateLines(), fn.containsOpaqueBarrier());
    }

    private static Expr hoistInExpr(
            Expr expr,
            int headerBlockId,
            int line,
            LoweredFunction fn,
            IrPack pack,
            EffectSummary loopEff,
            Set<Integer> writtenLocals,
            int writtenFineCtx,
            Set<Integer> writtenPromoted,
            Map<Integer, Set<Integer>> localDefBlocks,
            DominatorTree dom,
            Map<Integer, ValueType> localTypes,
            int[] nextLocalId,
            Map<Expr, StateLoc.Local> hoistedExprs,
            List<LoweredInst> preheader
    ) {
        if (expr == null) return null;

        if (isWorthHoisting(expr)
                && isInvariantAndSafe(expr, headerBlockId, fn, pack, loopEff,
                        writtenLocals, writtenFineCtx, writtenPromoted, localDefBlocks, dom)) {
            StateLoc.Local existing = hoistedExprs.get(expr);
            if (existing != null) {
                return new Expr.Load(existing, existing.type());
            }
            int lid = nextLocalId[0]++;
            StateLoc.Local fresh = new StateLoc.Local(lid, expr.type());
            localTypes.put(lid, expr.type());
            hoistedExprs.put(expr, fresh);
            preheader.add(new LoweredInst.WriteStateInst(fresh, expr, -1, false, line));
            return new Expr.Load(fresh, fresh.type());
        }

        return expr.mapChildren(child -> hoistInExpr(child, headerBlockId, line, fn, pack, loopEff,
                writtenLocals, writtenFineCtx, writtenPromoted, localDefBlocks, dom,
                localTypes, nextLocalId, hoistedExprs, preheader));
    }

    private static boolean isWorthHoisting(Expr expr) {
        return switch (expr) {
            case Expr.LocalDir ignored -> true;
            case Expr.Query q -> q.desc().isPure();
            case Expr.Binary b -> !b.op().isLogical() && !b.op().isComparison()
                    && !(b.lhs() instanceof Expr.Const && b.rhs() instanceof Expr.Const);
            case Expr.Unary u -> (u.op() == Expr.UnaryOp.FLOOR || u.op() == Expr.UnaryOp.SCALE || u.op() == Expr.UnaryOp.NEG)
                    && !(u.operand() instanceof Expr.Const);
            case Expr.Const ignored -> false;
            case Expr.Load ignored -> false;
            case Expr.HasState ignored -> false;
            case Expr.MacroArg ignored -> false;
            case Expr.InRange ignored -> false;
            case Expr.Vec3 ignored -> false;
            case Expr.NbtTemplate ignored -> false;
        };
    }

    private static boolean allArgsInvariant(
            List<Expr> args,
            int headerBlockId,
            LoweredFunction fn,
            IrPack pack,
            EffectSummary loopEff,
            Set<Integer> writtenLocals,
            int writtenFineCtx,
            Set<Integer> writtenPromoted,
            Map<Integer, Set<Integer>> localDefBlocks,
            DominatorTree dom
    ) {
        for (Expr a : args) {
            if (!isInvariantAndSafe(a, headerBlockId, fn, pack, loopEff,
                    writtenLocals, writtenFineCtx, writtenPromoted, localDefBlocks, dom)) {
                return false;
            }
        }
        return true;
    }

    private static boolean isInvariantAndSafe(
            Expr expr,
            int headerBlockId,
            LoweredFunction fn,
            IrPack pack,
            EffectSummary loopEff,
            Set<Integer> writtenLocals,
            int writtenFineCtx,
            Set<Integer> writtenPromoted,
            Map<Integer, Set<Integer>> localDefBlocks,
            DominatorTree dom
    ) {
        if (expr == null) return true;
        return switch (expr) {
            case Expr.Const ignored -> true;
            case Expr.MacroArg ignored -> true;
            case Expr.Load ld -> isStateLocInvariant(ld.loc(), headerBlockId, fn, pack, loopEff,
                    writtenLocals, writtenFineCtx, writtenPromoted, localDefBlocks, dom);
            case Expr.HasState hs -> isStateLocInvariant(hs.loc(), headerBlockId, fn, pack, loopEff,
                    writtenLocals, writtenFineCtx, writtenPromoted, localDefBlocks, dom);
            case Expr.Unary u -> isInvariantAndSafe(u.operand(), headerBlockId, fn, pack, loopEff,
                    writtenLocals, writtenFineCtx, writtenPromoted, localDefBlocks, dom);
            case Expr.Binary b -> {
                if ((b.op() == Expr.BinaryOp.FLOOR_DIV || b.op() == Expr.BinaryOp.FLOOR_MOD)
                        && !(b.rhs() instanceof Expr.Const c && c.asInt() != 0)) {
                    yield false;
                }
                yield isInvariantAndSafe(b.lhs(), headerBlockId, fn, pack, loopEff,
                                writtenLocals, writtenFineCtx, writtenPromoted, localDefBlocks, dom)
                        && isInvariantAndSafe(b.rhs(), headerBlockId, fn, pack, loopEff,
                                writtenLocals, writtenFineCtx, writtenPromoted, localDefBlocks, dom);
            }
            case Expr.InRange ir -> isInvariantAndSafe(ir.value(), headerBlockId, fn, pack, loopEff,
                    writtenLocals, writtenFineCtx, writtenPromoted, localDefBlocks, dom);
            case Expr.LocalDir ld -> isInvariantAndSafe(ld.yaw(), headerBlockId, fn, pack, loopEff,
                            writtenLocals, writtenFineCtx, writtenPromoted, localDefBlocks, dom)
                    && isInvariantAndSafe(ld.pitch(), headerBlockId, fn, pack, loopEff,
                            writtenLocals, writtenFineCtx, writtenPromoted, localDefBlocks, dom)
                    && isInvariantAndSafe(ld.lx(), headerBlockId, fn, pack, loopEff,
                            writtenLocals, writtenFineCtx, writtenPromoted, localDefBlocks, dom)
                    && isInvariantAndSafe(ld.ly(), headerBlockId, fn, pack, loopEff,
                            writtenLocals, writtenFineCtx, writtenPromoted, localDefBlocks, dom)
                    && isInvariantAndSafe(ld.lz(), headerBlockId, fn, pack, loopEff,
                            writtenLocals, writtenFineCtx, writtenPromoted, localDefBlocks, dom);
            case Expr.Vec3 v -> isInvariantAndSafe(v.x(), headerBlockId, fn, pack, loopEff,
                            writtenLocals, writtenFineCtx, writtenPromoted, localDefBlocks, dom)
                    && isInvariantAndSafe(v.y(), headerBlockId, fn, pack, loopEff,
                            writtenLocals, writtenFineCtx, writtenPromoted, localDefBlocks, dom)
                    && isInvariantAndSafe(v.z(), headerBlockId, fn, pack, loopEff,
                            writtenLocals, writtenFineCtx, writtenPromoted, localDefBlocks, dom);
            case Expr.NbtTemplate ignored -> false;
            case Expr.Query q -> {
                if (!q.desc().isPure() || OpRegistry.containsImpureRng(q)) yield false;
                EffectSummary qe = EffectAnalyzer.analyzeExprStatic(q, pack);
                if (!qe.isSideEffectFree() || loopEff.conflictsWith(qe)) yield false;
                int qFineCtx = ContextLivenessAnalysis.coarseToFineMask(qe.ctxReadMask());
                if ((qFineCtx & writtenFineCtx) != 0) yield false;
                yield allArgsInvariant(q.args(), headerBlockId, fn, pack, loopEff,
                        writtenLocals, writtenFineCtx, writtenPromoted, localDefBlocks, dom);
            }
        };
    }

    private static boolean isStateLocInvariant(
            StateLoc loc,
            int headerBlockId,
            LoweredFunction fn,
            IrPack pack,
            EffectSummary loopEff,
            Set<Integer> writtenLocals,
            int writtenFineCtx,
            Set<Integer> writtenPromoted,
            Map<Integer, Set<Integer>> localDefBlocks,
            DominatorTree dom
    ) {
        return switch (loc) {
            case StateLoc.Local l -> {
                if (writtenLocals.contains(l.id())) yield false;
                // Ensure local is defined in a block strictly dominating headerBlockId!
                Set<Integer> defs = localDefBlocks.getOrDefault(l.id(), Set.of());
                boolean dominated = false;
                for (int db : defs) {
                    if (dom.strictlyDominates(db, headerBlockId)) {
                        dominated = true;
                        break;
                    }
                }
                yield dominated;
            }
            case StateLoc.Ctx c -> (writtenFineCtx & ContextLivenessAnalysis.slotBit(c.slot())) == 0;
            case StateLoc.Score sc -> {
                if (loopEff.opaqueWorldBarrier()) yield false;
                int pIdx = fn.promotedIndexOf(sc.slot());
                if (pIdx >= 0) {
                    yield !writtenPromoted.contains(pIdx)
                            && !loopEff.requiresScoreReload(Set.of(sc.slot()), pack);
                }
                if (!sc.slot().isPromotableNamedDummy(pack)) {
                    yield false;
                }
                yield !loopEff.scores().conflictsWith(sc.readEffect(pack).scores());
            }
            case StateLoc.Storage st -> !loopEff.opaqueWorldBarrier()
                    && !loopEff.storage().conflictsWith(st.readEffect().storage());
            case StateLoc.EntityField ignored -> false;
            case StateLoc.EntityTag ignored -> false;
            case StateLoc.EntityPath ignored -> false;
            case StateLoc.Block ignored -> false;
            case StateLoc.BlockPath ignored -> false;
            case StateLoc.Bossbar ignored -> false;
        };
    }

    private static LoweredInst redirectEntryEdge(LoweredInst term, int oldHeader, int newPreheader) {
        return switch (term) {
            case LoweredInst.Jump j -> j.targetBlockId() == oldHeader
                    ? new LoweredInst.Jump(newPreheader, j.sourceLine()) : j;
            case LoweredInst.CondBranch cb -> new LoweredInst.CondBranch(
                    cb.cond(),
                    cb.trueBlockId() == oldHeader ? newPreheader : cb.trueBlockId(),
                    cb.falseBlockId() == oldHeader ? newPreheader : cb.falseBlockId(),
                    cb.writeCountToLastResult(), cb.sourceLine());
            case LoweredInst.SwitchInst sw -> {
                int[] nt = sw.targetBlockIds().clone();
                for (int i = 0; i < nt.length; i++) {
                    if (nt[i] == oldHeader) nt[i] = newPreheader;
                }
                yield new LoweredInst.SwitchInst(sw.scrutinee(), sw.keys().clone(), nt,
                        sw.defaultBlockId() == oldHeader ? newPreheader : sw.defaultBlockId(), sw.sourceLine());
            }
            case LoweredInst.ForkLoopBegin flb -> new LoweredInst.ForkLoopBegin(
                    flb.loopId(), flb.selector(), flb.relation(), flb.elemLocal(), flb.snapshotRequired(),
                    flb.bodyBlockId() == oldHeader ? newPreheader : flb.bodyBlockId(),
                    flb.emptyBlockId(), flb.exitBlockId(), flb.sourceLine());
            case LoweredInst.BranchIfCalleeReturned br -> new LoweredInst.BranchIfCalleeReturned(
                    br.returnedBlockId() == oldHeader ? newPreheader : br.returnedBlockId(),
                    br.noReturnBlockId() == oldHeader ? newPreheader : br.noReturnBlockId(),
                    br.copyToLastResult(), br.clearStateReturn(), br.sourceLine());
            case LoweredInst.ForkLoopNext ignored -> term;
            case LoweredInst.ReturnInst ignored -> term;
            case LoweredInst.ExitInst ignored -> term;
            case LoweredInst.SlotLoad ignored -> term;
            case LoweredInst.SlotFlush ignored -> term;
            case LoweredInst.CtxSave ignored -> term;
            case LoweredInst.CtxRestore ignored -> term;
            case LoweredInst.CtxMaterialize ignored -> term;
            case LoweredInst.QuotaCheck ignored -> term;
            case LoweredInst.WriteStateInst ignored -> term;
            case LoweredInst.IntrinsicInst ignored -> term;
            case LoweredInst.StoreCommit ignored -> term;
            case LoweredInst.SetLastResult ignored -> term;
            case LoweredInst.ReadLastResult ignored -> term;
            case LoweredInst.WriteLastResult ignored -> term;
            case LoweredInst.LoopMarkIter ignored -> term;
            case LoweredInst.CallInst ignored -> term;
        };
    }

    private static void recordLocalDefs(LoweredInst inst, int blockId, Map<Integer, Set<Integer>> out) {
        switch (inst) {
            case LoweredInst.WriteStateInst ws -> {
                if (ws.target() instanceof StateLoc.Local l) {
                    out.computeIfAbsent(l.id(), k -> new HashSet<>()).add(blockId);
                }
            }
            case LoweredInst.IntrinsicInst ii -> {
                if (ii.dstLocal() >= 0) {
                    out.computeIfAbsent(ii.dstLocal(), k -> new HashSet<>()).add(blockId);
                }
            }
            case LoweredInst.ForkLoopBegin flb -> out.computeIfAbsent(flb.elemLocal(), k -> new HashSet<>()).add(blockId);
            case LoweredInst.ForkLoopNext fln -> out.computeIfAbsent(fln.elemLocal(), k -> new HashSet<>()).add(blockId);
            case LoweredInst.SlotLoad ignored -> {}
            case LoweredInst.SlotFlush ignored -> {}
            case LoweredInst.CtxSave ignored -> {}
            case LoweredInst.CtxRestore ignored -> {}
            case LoweredInst.CtxMaterialize ignored -> {}
            case LoweredInst.QuotaCheck ignored -> {}
            case LoweredInst.StoreCommit ignored -> {}
            case LoweredInst.SetLastResult ignored -> {}
            case LoweredInst.ReadLastResult rlr -> {
                if (rlr.dstSuccessLocal() >= 0) out.computeIfAbsent(rlr.dstSuccessLocal(), k -> new HashSet<>()).add(blockId);
                if (rlr.dstResultLocal() >= 0) out.computeIfAbsent(rlr.dstResultLocal(), k -> new HashSet<>()).add(blockId);
            }
            case LoweredInst.WriteLastResult ignored -> {}
            case LoweredInst.CondBranch ignored -> {}
            case LoweredInst.SwitchInst ignored -> {}
            case LoweredInst.Jump ignored -> {}
            case LoweredInst.LoopMarkIter ignored -> {}
            case LoweredInst.CallInst ignored -> {}
            case LoweredInst.BranchIfCalleeReturned ignored -> {}
            case LoweredInst.ReturnInst ignored -> {}
            case LoweredInst.ExitInst ignored -> {}
        }
    }
}
