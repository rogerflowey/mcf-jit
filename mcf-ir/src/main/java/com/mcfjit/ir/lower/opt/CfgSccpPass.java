package com.mcfjit.ir.lower.opt;

import com.mcfjit.ir.analysis.ExprFolder;
import com.mcfjit.ir.lower.BasicBlock;
import com.mcfjit.ir.lower.LoweredFunction;
import com.mcfjit.ir.lower.LoweredInst;
import com.mcfjit.ir.model.*;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Layer-2 Sparse Conditional Constant Propagation (Wegman-Zadeck SCCP) over {@link LocalSsaForm} and {@link CfgGraph}.
 * <p>
 * Jointly propagates constants across {@link StateLoc.Local}, 5D {@link StateLoc.Ctx}, and register-promoted
 * dummy {@link StateLoc.Score} SSA values while tracking executable CFG edges through {@link LocalSsaForm.PhiNode}s,
 * folding constant {@link LoweredInst.CondBranch} / {@link LoweredInst.SwitchInst} terminators and compacting
 * unreachable blocks.
 */
public final class CfgSccpPass {

    private CfgSccpPass() {}

    public record SccpResult(
            LoweredFunction function,
            int constantsPropagated,
            int branchesFolded,
            int blocksRemoved
    ) {}

    private sealed interface LatticeVal permits LatticeVal.Top, LatticeVal.Const, LatticeVal.Bottom {
        Top TOP = new Top();
        Bottom BOTTOM = new Bottom();

        record Top() implements LatticeVal {}
        record Const(Expr.Const value) implements LatticeVal {}
        record Bottom() implements LatticeVal {}
    }

    private static LatticeVal meet(LatticeVal a, LatticeVal b) {
        if (a instanceof LatticeVal.Top) return b;
        if (b instanceof LatticeVal.Top) return a;
        if (a instanceof LatticeVal.Bottom || b instanceof LatticeVal.Bottom) return LatticeVal.BOTTOM;
        LatticeVal.Const ca = (LatticeVal.Const) a;
        LatticeVal.Const cb = (LatticeVal.Const) b;
        return ca.value().equals(cb.value()) ? ca : LatticeVal.BOTTOM;
    }

    public static SccpResult run(LoweredFunction fn, CfgGraph cfg, LocalSsaForm ssa) {
        int n = fn.blocks().size();
        if (n == 0) return new SccpResult(fn, 0, 0, 0);

        Map<LocalSsaForm.SsaValue, LatticeVal> lattice = new HashMap<>();
        // Initialize entry definitions to BOTTOM (caller-provided Ctx / uninitialized Local / unloaded Score)
        for (var entry : ssa.defSites().entrySet()) {
            if (entry.getValue() instanceof LocalSsaForm.DefSite.Entry) {
                lattice.put(entry.getKey(), LatticeVal.BOTTOM);
            } else {
                lattice.put(entry.getKey(), LatticeVal.TOP);
            }
        }

        boolean[] execBlock = new boolean[n];
        Set<Long> execEdges = new HashSet<>();
        Deque<Long> cfgWorklist = new ArrayDeque<>();
        Deque<LocalSsaForm.SsaValue> ssaWorklist = new ArrayDeque<>();

        // Seed entry block 0 via virtual edge (-1 -> 0)
        cfgWorklist.addLast(edgeKey(-1, 0));

        while (!cfgWorklist.isEmpty() || !ssaWorklist.isEmpty()) {
            while (!cfgWorklist.isEmpty()) {
                long e = cfgWorklist.removeFirst();
                int from = (int) (e >>> 32);
                int to = (int) e;
                if (to < 0 || to >= n) continue;
                if (from >= 0 && !execEdges.add(e)) continue;

                boolean firstVisit = !execBlock[to];
                execBlock[to] = true;

                // Always re-evaluate Phi nodes in `to` when a new incoming edge becomes executable
                for (LocalSsaForm.PhiNode phi : ssa.phisInBlock(to)) {
                    evaluatePhi(phi, execEdges, lattice, ssaWorklist);
                }
                if (firstVisit) {
                    List<LoweredInst> insts = fn.blocks().get(to).instructions();
                    for (int idx = 0; idx < insts.size(); idx++) {
                        visitInst(to, idx, insts.get(idx), fn, ssa, lattice, execEdges, cfgWorklist, ssaWorklist);
                    }
                }
            }

            while (!ssaWorklist.isEmpty()) {
                LocalSsaForm.SsaValue val = ssaWorklist.removeFirst();
                for (LocalSsaForm.UseSite use : ssa.usesOf(val)) {
                    switch (use) {
                        case LocalSsaForm.UseSite.PhiUse pu -> {
                            if (execBlock[pu.phi().blockId()]) {
                                evaluatePhi(pu.phi(), execEdges, lattice, ssaWorklist);
                            }
                        }
                        case LocalSsaForm.UseSite.InstUse iu -> {
                            if (execBlock[iu.blockId()]) {
                                LoweredInst inst = fn.blocks().get(iu.blockId()).instructions().get(iu.instIdx());
                                visitInst(iu.blockId(), iu.instIdx(), inst, fn, ssa, lattice, execEdges, cfgWorklist, ssaWorklist);
                            }
                        }
                    }
                }
            }
        }

        // Lightweight SSA copy & affine offset discovery over executable blocks in RPO order
        Map<LocalSsaForm.SsaValue, LocalSsaForm.SsaValue> canonical = new HashMap<>();
        Map<LocalSsaForm.SsaValue, AffineVal> affines = new HashMap<>();
        Map<LocalSsaForm.SsaValue, List<LocalSsaForm.SsaVar.LocalVar>> localCopyHolders = new HashMap<>();
        computeCopyAndAffine(fn, cfg, ssa, execBlock, execEdges, lattice, canonical, affines, localCopyHolders);

        // Rewrite phase in dominator-tree pre-order so reaching SSA versions of all vars are known at every site:
        // - Always runs ExprFolder.foldExpr even with 0 constant substitutions (H5!)
        // - Constant-folds score.div / score.mod when both operands are constant and divisor != 0
        // - Composes SSA affine offsets `(x + c1) + c2 -> x + (c1 + c2)` when a live holder of `x` exists
        // - Eliminates identical self-writes (`Ctx.X = Ctx.X`, unmodified save/restore copies)
        // - Folds constant CondBranch / SwitchInst terminators
        int[] stats = new int[2]; // [constantsPropagated, branchesFolded]
        boolean[] changedFlag = new boolean[1];
        BasicBlock[] rebuiltBlocks = new BasicBlock[n];
        for (int b = 0; b < n; b++) {
            rebuiltBlocks[b] = fn.blocks().get(b);
        }

        Map<LocalSsaForm.SsaVar, Deque<LocalSsaForm.SsaValue>> stacks = new HashMap<>();
        for (var entry : ssa.defSites().entrySet()) {
            if (entry.getValue() instanceof LocalSsaForm.DefSite.Entry e) {
                Deque<LocalSsaForm.SsaValue> st = new ArrayDeque<>();
                st.push(entry.getKey());
                stacks.put(e.var(), st);
            }
        }

        DominatorTree dom = ssa.dominatorTree();
        if (execBlock[0]) {
            record RewriteFrame(int blockId, List<LocalSsaForm.SsaVar> pushedVars, List<Integer> children, int childIdx) {}
            Deque<RewriteFrame> walkStack = new ArrayDeque<>();
            int cur = 0;
            while (true) {
                List<LocalSsaForm.SsaVar> pushed = new ArrayList<>();
                for (LocalSsaForm.PhiNode phi : ssa.phisInBlock(cur)) {
                    stacks.computeIfAbsent(phi.var(), k -> new ArrayDeque<>()).push(phi.result());
                    pushed.add(phi.var());
                }

                BasicBlock orig = fn.blocks().get(cur);
                List<LoweredInst> origInsts = orig.instructions();
                List<LoweredInst> rebuilt = new ArrayList<>(origInsts.size());
                boolean blockModified = false;

                for (int idx = 0; idx < origInsts.size(); idx++) {
                    LoweredInst inst = origInsts.get(idx);
                    Map<LocalSsaForm.SsaVar, LocalSsaForm.SsaValue> reads = ssa.reachingReadsAt(cur, idx);

                    LoweredInst subInst = CfgInstEffects.mapInstExprs(inst, expr -> {
                        Expr sub = substituteConstantsAndAffine(
                                expr, fn, reads, lattice, canonical, affines, localCopyHolders, stacks, stats);
                        return ExprFolder.foldExpr(sub);
                    });
                    if (subInst != inst) {
                        blockModified = true;
                        changedFlag[0] = true;
                    }

                    // Constant-fold promoted score.div / score.mod when both operands are constant and divisor != 0
                    if (subInst instanceof LoweredInst.IntrinsicInst ii) {
                        LoweredInst foldedDivMod = tryFoldScoreDivMod(ii, fn, reads, lattice);
                        if (foldedDivMod != null) {
                            subInst = foldedDivMod;
                            stats[0]++;
                            blockModified = true;
                            changedFlag[0] = true;
                        }
                    }

                    // Eliminate identical self-writes on Ctx / Local (`Ctx.X = Ctx.X`, copy/const no-ops)
                    boolean dropped = false;
                    if (subInst instanceof LoweredInst.WriteStateInst ws
                            && !ws.captureResult()
                            && (ws.target() instanceof StateLoc.Ctx || ws.target() instanceof StateLoc.Local)) {
                        if (isRedundantSelfWrite(ws, fn, reads, lattice, canonical, stacks)) {
                            dropped = true;
                            blockModified = true;
                            changedFlag[0] = true;
                        }
                    }

                    // Fold constant CondBranch / SwitchInst when side-effect-free
                    if (!dropped) {
                        if (subInst instanceof LoweredInst.CondBranch cb
                                && !cb.writeCountToLastResult()
                                && !Expr.mayHaveSideEffects(cb.cond())) {
                            LatticeVal lv = evalExpr(cb.cond(), fn, reads, lattice);
                            if (lv instanceof LatticeVal.Const c) {
                                int target = c.value().asBool() ? cb.trueBlockId() : cb.falseBlockId();
                                subInst = new LoweredInst.Jump(target, cb.sourceLine());
                                stats[1]++;
                                blockModified = true;
                                changedFlag[0] = true;
                            }
                        } else if (subInst instanceof LoweredInst.SwitchInst sw
                                && !Expr.mayHaveSideEffects(sw.scrutinee())) {
                            LatticeVal lv = evalExpr(sw.scrutinee(), fn, reads, lattice);
                            if (lv instanceof LatticeVal.Const c) {
                                int target = resolveSwitchTarget(sw, c.value().asInt());
                                subInst = new LoweredInst.Jump(target, sw.sourceLine());
                                stats[1]++;
                                blockModified = true;
                                changedFlag[0] = true;
                            }
                        }
                        rebuilt.add(subInst);
                    }

                    // Advance SSA stacks for defs at (cur, idx)
                    for (LocalSsaForm.SsaValue dv : ssa.defsAt(cur, idx)) {
                        stacks.computeIfAbsent(dv.var(), k -> new ArrayDeque<>()).push(dv);
                        pushed.add(dv.var());
                    }
                }

                if (blockModified) {
                    rebuiltBlocks[cur] = new BasicBlock(cur, rebuilt);
                }

                List<Integer> kids = dom.children(cur);
                walkStack.push(new RewriteFrame(cur, pushed, kids, 0));

                boolean movedDown = false;
                while (!walkStack.isEmpty()) {
                    RewriteFrame top = walkStack.pop();
                    int nextChildIdx = top.childIdx;
                    while (nextChildIdx < top.children.size() && !execBlock[top.children.get(nextChildIdx)]) {
                        nextChildIdx++;
                    }
                    if (nextChildIdx < top.children.size()) {
                        int nextChild = top.children.get(nextChildIdx);
                        walkStack.push(new RewriteFrame(top.blockId, top.pushedVars, top.children, nextChildIdx + 1));
                        cur = nextChild;
                        movedDown = true;
                        break;
                    } else {
                        for (int i = top.pushedVars.size() - 1; i >= 0; i--) {
                            stacks.get(top.pushedVars.get(i)).pop();
                        }
                    }
                }
                if (!movedDown) break;
            }
        }

        // Eliminate unmodified CtxSave / CtxRestore pairs when Ctx bits were never modified between save & restore
        if (fn.ctxSaveSlotCount() > 0 && eliminateUnmodifiedCtxSaveRestore(rebuiltBlocks, execBlock, fn.ctxSaveSlotCount())) {
            changedFlag[0] = true;
        }

        if (!changedFlag[0]) {
            return new SccpResult(fn, 0, 0, 0);
        }

        List<BasicBlock> newBlocks = Arrays.asList(rebuiltBlocks);
        LoweredFunction rewritten = new LoweredFunction(
                fn.id(), fn.kind(), fn.params(), fn.sourceFile(),
                fn.promotedSlots(), fn.localTypes(),
                fn.ctxSaveSlotCount(), fn.forkLoopCount(), fn.loopCount(),
                fn.liveInCtxMask(), fn.exitBlockId(),
                newBlocks, fn.rawTemplateLines(), fn.containsOpaqueBarrier());
        LoweredFunction compacted = CfgGraph.compactUnreachableBlocks(rewritten);
        int blocksRemoved = rewritten.blocks().size() - compacted.blocks().size();
        return new SccpResult(compacted, stats[0], stats[1], blocksRemoved);
    }

    private record AffineVal(LocalSsaForm.SsaValue base, Expr.Const offset, ValueType type) {}

    private static void evaluatePhi(
            LocalSsaForm.PhiNode phi,
            Set<Long> execEdges,
            Map<LocalSsaForm.SsaValue, LatticeVal> lattice,
            Deque<LocalSsaForm.SsaValue> ssaWorklist
    ) {
        LatticeVal acc = LatticeVal.TOP;
        for (var entry : phi.incoming().entrySet()) {
            int pred = entry.getKey();
            if (execEdges.contains(edgeKey(pred, phi.blockId()))) {
                LatticeVal inVal = lattice.getOrDefault(entry.getValue(), LatticeVal.TOP);
                acc = meet(acc, inVal);
                if (acc instanceof LatticeVal.Bottom) break;
            }
        }
        updateLattice(phi.result(), acc, lattice, ssaWorklist);
    }

    private static void visitInst(
            int blockId,
            int instIdx,
            LoweredInst inst,
            LoweredFunction fn,
            LocalSsaForm ssa,
            Map<LocalSsaForm.SsaValue, LatticeVal> lattice,
            Set<Long> execEdges,
            Deque<Long> cfgWorklist,
            Deque<LocalSsaForm.SsaValue> ssaWorklist
    ) {
        Map<LocalSsaForm.SsaVar, LocalSsaForm.SsaValue> reads = ssa.reachingReadsAt(blockId, instIdx);
        List<LocalSsaForm.SsaValue> defs = ssa.defsAt(blockId, instIdx);

        switch (inst) {
            case LoweredInst.WriteStateInst ws -> {
                if (!defs.isEmpty()) {
                    LatticeVal val = evalExpr(ws.value(), fn, reads, lattice);
                    for (LocalSsaForm.SsaValue dv : defs) {
                        updateLattice(dv, val, lattice, ssaWorklist);
                    }
                }
            }
            case LoweredInst.IntrinsicInst ii -> {
                String dname = ii.desc().name();
                if ((dname.equals("score.div") || dname.equals("score.mod"))
                        && ii.args().size() == 2
                        && ii.args().get(0) instanceof Expr.Const cSlot
                        && cSlot.value() instanceof ScoreSlot slot) {
                    int pIdx = fn.promotedIndexOf(slot);
                    if (pIdx >= 0) {
                        LocalSsaForm.SsaVar.PromotedScoreVar pVar = new LocalSsaForm.SsaVar.PromotedScoreVar(pIdx);
                        LocalSsaForm.SsaValue lhsSsa = reads.get(pVar);
                        LatticeVal lv = lhsSsa == null ? LatticeVal.BOTTOM : lattice.getOrDefault(lhsSsa, LatticeVal.TOP);
                        LatticeVal rv = evalExpr(ii.args().get(1), fn, reads, lattice);
                        LatticeVal resVal;
                        if (lv instanceof LatticeVal.Const cl && rv instanceof LatticeVal.Const cr) {
                            int div = cr.value().asInt();
                            if (div != 0) {
                                int r = dname.equals("score.div")
                                        ? Math.floorDiv(cl.value().asInt(), div)
                                        : Math.floorMod(cl.value().asInt(), div);
                                resVal = new LatticeVal.Const(Expr.Const.ofInt(r));
                            } else {
                                // Preserve Vanilla div-by-zero no-op + fail semantics
                                resVal = LatticeVal.BOTTOM;
                            }
                        } else if (lv instanceof LatticeVal.Bottom || rv instanceof LatticeVal.Bottom) {
                            resVal = LatticeVal.BOTTOM;
                        } else {
                            resVal = LatticeVal.TOP;
                        }
                        for (LocalSsaForm.SsaValue dv : defs) {
                            updateLattice(dv, dv.var().equals(pVar) ? resVal : LatticeVal.BOTTOM, lattice, ssaWorklist);
                        }
                        break;
                    }
                }
                for (LocalSsaForm.SsaValue dv : defs) {
                    updateLattice(dv, LatticeVal.BOTTOM, lattice, ssaWorklist);
                }
            }
            case LoweredInst.SlotLoad ignored -> {
                for (LocalSsaForm.SsaValue dv : defs) updateLattice(dv, LatticeVal.BOTTOM, lattice, ssaWorklist);
            }
            case LoweredInst.StoreCommit ignored -> {
                for (LocalSsaForm.SsaValue dv : defs) updateLattice(dv, LatticeVal.BOTTOM, lattice, ssaWorklist);
            }
            case LoweredInst.CtxRestore ignored -> {
                for (LocalSsaForm.SsaValue dv : defs) updateLattice(dv, LatticeVal.BOTTOM, lattice, ssaWorklist);
            }
            case LoweredInst.ForkLoopBegin flb -> {
                for (LocalSsaForm.SsaValue dv : defs) updateLattice(dv, LatticeVal.BOTTOM, lattice, ssaWorklist);
                enqueueEdge(blockId, flb.bodyBlockId(), execEdges, cfgWorklist);
                enqueueEdge(blockId, flb.emptyBlockId(), execEdges, cfgWorklist);
                enqueueEdge(blockId, flb.exitBlockId(), execEdges, cfgWorklist);
            }
            case LoweredInst.ForkLoopNext fln -> {
                for (LocalSsaForm.SsaValue dv : defs) updateLattice(dv, LatticeVal.BOTTOM, lattice, ssaWorklist);
                enqueueEdge(blockId, fln.bodyBlockId(), execEdges, cfgWorklist);
                enqueueEdge(blockId, fln.exitBlockId(), execEdges, cfgWorklist);
            }
            case LoweredInst.CondBranch cb -> {
                if (!cb.writeCountToLastResult() && !Expr.mayHaveSideEffects(cb.cond())) {
                    LatticeVal condVal = evalExpr(cb.cond(), fn, reads, lattice);
                    if (condVal instanceof LatticeVal.Const c) {
                        enqueueEdge(blockId, c.value().asBool() ? cb.trueBlockId() : cb.falseBlockId(), execEdges, cfgWorklist);
                        break;
                    } else if (condVal instanceof LatticeVal.Top) {
                        break; // Wait until operands resolve
                    }
                }
                enqueueEdge(blockId, cb.trueBlockId(), execEdges, cfgWorklist);
                enqueueEdge(blockId, cb.falseBlockId(), execEdges, cfgWorklist);
            }
            case LoweredInst.SwitchInst sw -> {
                if (!Expr.mayHaveSideEffects(sw.scrutinee())) {
                    LatticeVal sv = evalExpr(sw.scrutinee(), fn, reads, lattice);
                    if (sv instanceof LatticeVal.Const c) {
                        enqueueEdge(blockId, resolveSwitchTarget(sw, c.value().asInt()), execEdges, cfgWorklist);
                        break;
                    } else if (sv instanceof LatticeVal.Top) {
                        break;
                    }
                }
                for (int t : sw.targetBlockIds()) enqueueEdge(blockId, t, execEdges, cfgWorklist);
                enqueueEdge(blockId, sw.defaultBlockId(), execEdges, cfgWorklist);
            }
            case LoweredInst.Jump j -> enqueueEdge(blockId, j.targetBlockId(), execEdges, cfgWorklist);
            case LoweredInst.BranchIfCalleeReturned br -> {
                enqueueEdge(blockId, br.returnedBlockId(), execEdges, cfgWorklist);
                enqueueEdge(blockId, br.noReturnBlockId(), execEdges, cfgWorklist);
            }
            case LoweredInst.ReturnInst ri -> {
                enqueueEdge(blockId, ri.exitBlockId(), execEdges, cfgWorklist);
                if (ri.nonPropLoopId() >= 0 && ri.nonPropLoopExitBlockId() != ri.exitBlockId()) {
                    enqueueEdge(blockId, ri.nonPropLoopExitBlockId(), execEdges, cfgWorklist);
                }
            }
            case LoweredInst.QuotaCheck ignored -> {}
            case LoweredInst.CallInst ignored -> {}
            case LoweredInst.SlotFlush ignored -> {}
            case LoweredInst.CtxSave ignored -> {}
            case LoweredInst.CtxMaterialize ignored -> {}
            case LoweredInst.SetLastResult ignored -> {}
            case LoweredInst.ReadLastResult ignored -> {
                for (LocalSsaForm.SsaValue dv : defs) updateLattice(dv, LatticeVal.BOTTOM, lattice, ssaWorklist);
            }
            case LoweredInst.WriteLastResult ignored -> {}
            case LoweredInst.LoopMarkIter ignored -> {}
            case LoweredInst.ExitInst ignored -> {}
        }
    }

    private static void updateLattice(
            LocalSsaForm.SsaValue val,
            LatticeVal next,
            Map<LocalSsaForm.SsaValue, LatticeVal> lattice,
            Deque<LocalSsaForm.SsaValue> ssaWorklist
    ) {
        LatticeVal prev = lattice.getOrDefault(val, LatticeVal.TOP);
        LatticeVal merged = meet(prev, next);
        if (!merged.equals(prev)) {
            lattice.put(val, merged);
            ssaWorklist.addLast(val);
        }
    }

    private static void enqueueEdge(int from, int to, Set<Long> execEdges, Deque<Long> cfgWorklist) {
        long key = edgeKey(from, to);
        if (!execEdges.contains(key)) {
            cfgWorklist.addLast(key);
        }
    }

    private static long edgeKey(int from, int to) {
        return (((long) from) << 32) | (to & 0xFFFFFFFFL);
    }

    private static int resolveSwitchTarget(LoweredInst.SwitchInst sw, int key) {
        int idx = Arrays.binarySearch(sw.keys(), key);
        return idx >= 0 ? sw.targetBlockIds()[idx] : sw.defaultBlockId();
    }

    private static LatticeVal evalExpr(
            Expr expr,
            LoweredFunction fn,
            Map<LocalSsaForm.SsaVar, LocalSsaForm.SsaValue> reads,
            Map<LocalSsaForm.SsaValue, LatticeVal> lattice
    ) {
        if (expr == null) return LatticeVal.BOTTOM;
        return switch (expr) {
            case Expr.Const c -> new LatticeVal.Const(c);
            case Expr.MacroArg ignored -> LatticeVal.BOTTOM;
            case Expr.Load ld -> {
                LocalSsaForm.SsaVar v = LocalSsaForm.varForStateLoc(ld.loc(), fn);
                if (v == null) yield LatticeVal.BOTTOM;
                LocalSsaForm.SsaValue sv = reads.get(v);
                yield sv == null ? LatticeVal.BOTTOM : lattice.getOrDefault(sv, LatticeVal.TOP);
            }
            case Expr.HasState hs -> {
                // If a promoted score is known CONST, it was unconditionally assigned -> definitely present!
                if (hs.loc() instanceof StateLoc.Score) {
                    LocalSsaForm.SsaVar v = LocalSsaForm.varForStateLoc(hs.loc(), fn);
                    if (v != null) {
                        LocalSsaForm.SsaValue sv = reads.get(v);
                        if (sv != null && lattice.get(sv) instanceof LatticeVal.Const) {
                            yield new LatticeVal.Const(Expr.TRUE);
                        }
                    }
                }
                yield LatticeVal.BOTTOM;
            }
            case Expr.Unary u -> {
                LatticeVal opv = evalExpr(u.operand(), fn, reads, lattice);
                if (opv instanceof LatticeVal.Top) yield LatticeVal.TOP;
                if (opv instanceof LatticeVal.Const c) {
                    Expr folded = ExprFolder.foldExpr(new Expr.Unary(u.op(), c.value(), u.factor(), u.type()));
                    yield folded instanceof Expr.Const fc ? new LatticeVal.Const(fc) : LatticeVal.BOTTOM;
                }
                yield LatticeVal.BOTTOM;
            }
            case Expr.Binary b -> {
                LatticeVal lv = evalExpr(b.lhs(), fn, reads, lattice);
                // Short-circuit boolean identities
                if (b.op() == Expr.BinaryOp.AND && lv instanceof LatticeVal.Const cl && !cl.value().asBool()) {
                    yield new LatticeVal.Const(Expr.FALSE);
                }
                if (b.op() == Expr.BinaryOp.OR && lv instanceof LatticeVal.Const cl && cl.value().asBool()) {
                    yield new LatticeVal.Const(Expr.TRUE);
                }
                LatticeVal rv = evalExpr(b.rhs(), fn, reads, lattice);
                if (lv instanceof LatticeVal.Const cl && rv instanceof LatticeVal.Const cr) {
                    Expr folded = ExprFolder.foldExpr(new Expr.Binary(b.op(), cl.value(), cr.value(), b.type()));
                    yield folded instanceof Expr.Const fc ? new LatticeVal.Const(fc) : LatticeVal.BOTTOM;
                }
                if (b.op() == Expr.BinaryOp.AND && rv instanceof LatticeVal.Const cr && !cr.value().asBool()
                        && !Expr.mayHaveSideEffects(b.lhs())) {
                    yield new LatticeVal.Const(Expr.FALSE);
                }
                if (b.op() == Expr.BinaryOp.OR && rv instanceof LatticeVal.Const cr && cr.value().asBool()
                        && !Expr.mayHaveSideEffects(b.lhs())) {
                    yield new LatticeVal.Const(Expr.TRUE);
                }
                if (lv instanceof LatticeVal.Bottom || rv instanceof LatticeVal.Bottom) yield LatticeVal.BOTTOM;
                yield LatticeVal.TOP;
            }
            case Expr.InRange ir -> {
                LatticeVal vv = evalExpr(ir.value(), fn, reads, lattice);
                if (vv instanceof LatticeVal.Top) yield LatticeVal.TOP;
                if (vv instanceof LatticeVal.Const c) {
                    yield new LatticeVal.Const(Expr.Const.ofBool(ir.range().matches(c.value().asInt())));
                }
                yield LatticeVal.BOTTOM;
            }
            case Expr.LocalDir ld -> {
                LatticeVal lx = evalExpr(ld.lx(), fn, reads, lattice);
                LatticeVal ly = evalExpr(ld.ly(), fn, reads, lattice);
                LatticeVal lz = evalExpr(ld.lz(), fn, reads, lattice);
                if (lx instanceof LatticeVal.Const cx && ly instanceof LatticeVal.Const cy && lz instanceof LatticeVal.Const cz
                        && cx.value().asDouble() == 0.0 && cy.value().asDouble() == 0.0 && cz.value().asDouble() == 0.0) {
                    yield new LatticeVal.Const(Expr.ZERO_DBL);
                }
                yield LatticeVal.BOTTOM;
            }
            case Expr.Vec3 ignored -> LatticeVal.BOTTOM;
            case Expr.NbtTemplate ignored -> LatticeVal.BOTTOM;
            case Expr.Query q -> {
                if (q.desc().equals(OpRegistry.ANCHOR_EYE_OFFSET) && q.args().size() == 1) {
                    LatticeVal av = evalExpr(q.args().get(0), fn, reads, lattice);
                    if (av instanceof LatticeVal.Const c && c.value().asInt() == 0) {
                        yield new LatticeVal.Const(Expr.ZERO_DBL);
                    }
                    yield av instanceof LatticeVal.Top ? LatticeVal.TOP : LatticeVal.BOTTOM;
                }
                if (q.desc().equals(OpRegistry.DIM_COORD_SCALE) && q.args().size() == 2) {
                    Expr arg0 = q.args().get(0);
                    Expr arg1 = q.args().get(1);
                    if (arg0.equals(arg1)) {
                        yield new LatticeVal.Const(Expr.Const.ofDouble(1.0));
                    }
                    if (arg0 instanceof Expr.Load l0 && arg1 instanceof Expr.Load l1) {
                        LocalSsaForm.SsaVar v0 = LocalSsaForm.varForStateLoc(l0.loc(), fn);
                        LocalSsaForm.SsaVar v1 = LocalSsaForm.varForStateLoc(l1.loc(), fn);
                        if (v0 != null && v1 != null) {
                            LocalSsaForm.SsaValue sv0 = reads.get(v0);
                            LocalSsaForm.SsaValue sv1 = reads.get(v1);
                            if (sv0 != null && sv0.equals(sv1)) {
                                yield new LatticeVal.Const(Expr.Const.ofDouble(1.0));
                            }
                        }
                    }
                    yield LatticeVal.BOTTOM;
                }
                yield LatticeVal.BOTTOM;
            }
        };
    }

    private static void computeCopyAndAffine(
            LoweredFunction fn,
            CfgGraph cfg,
            LocalSsaForm ssa,
            boolean[] execBlock,
            Set<Long> execEdges,
            Map<LocalSsaForm.SsaValue, LatticeVal> lattice,
            Map<LocalSsaForm.SsaValue, LocalSsaForm.SsaValue> canonical,
            Map<LocalSsaForm.SsaValue, AffineVal> affines,
            Map<LocalSsaForm.SsaValue, List<LocalSsaForm.SsaVar.LocalVar>> localCopyHolders
    ) {
        for (int b : cfg.rpoOrder()) {
            if (!execBlock[b]) continue;
            for (LocalSsaForm.PhiNode phi : ssa.phisInBlock(b)) {
                LocalSsaForm.SsaValue commonRoot = null;
                boolean uniform = true;
                for (var entry : phi.incoming().entrySet()) {
                    if (!execEdges.contains(edgeKey(entry.getKey(), b))) continue;
                    LocalSsaForm.SsaValue inVal = entry.getValue();
                    if (inVal.equals(phi.result())) continue;
                    LocalSsaForm.SsaValue root = canonicalOf(inVal, canonical);
                    if (commonRoot == null) {
                        commonRoot = root;
                    } else if (!commonRoot.equals(root)) {
                        uniform = false;
                        break;
                    }
                }
                if (uniform && commonRoot != null) {
                    canonical.put(phi.result(), commonRoot);
                }
            }

            List<LoweredInst> insts = fn.blocks().get(b).instructions();
            for (int idx = 0; idx < insts.size(); idx++) {
                LoweredInst inst = insts.get(idx);
                if (!(inst instanceof LoweredInst.WriteStateInst ws) || ws.captureResult()) continue;
                if (!(ws.target() instanceof StateLoc.Local || ws.target() instanceof StateLoc.Ctx)) continue;
                List<LocalSsaForm.SsaValue> defs = ssa.defsAt(b, idx);
                if (defs.size() != 1) continue;
                LocalSsaForm.SsaValue defVal = defs.get(0);
                if (lattice.get(defVal) instanceof LatticeVal.Const) continue;

                Map<LocalSsaForm.SsaVar, LocalSsaForm.SsaValue> reads = ssa.reachingReadsAt(b, idx);
                Expr foldedVal = ExprFolder.foldExpr(substituteConstantsNoStats(ws.value(), fn, reads, lattice));

                if (foldedVal instanceof Expr.Load ld && sameExactType(ws.target(), ld.loc())) {
                    LocalSsaForm.SsaVar srcVar = LocalSsaForm.varForStateLoc(ld.loc(), fn);
                    if (srcVar != null) {
                        LocalSsaForm.SsaValue srcVal = reads.get(srcVar);
                        if (srcVal != null) {
                            LocalSsaForm.SsaValue root = canonicalOf(srcVal, canonical);
                            canonical.put(defVal, root);
                            if (defVal.var() instanceof LocalSsaForm.SsaVar.LocalVar lv) {
                                localCopyHolders.computeIfAbsent(root, k -> new ArrayList<>(2)).add(lv);
                            }
                            AffineVal srcAff = affines.get(srcVal);
                            if (srcAff != null) {
                                affines.put(defVal, srcAff);
                            }
                        }
                    }
                } else if (foldedVal instanceof Expr.Binary bin
                        && (bin.op() == Expr.BinaryOp.ADD || bin.op() == Expr.BinaryOp.SUB)
                        && bin.type() == ws.target().valueType()) {
                    Expr.Load srcLoad = null;
                    Expr.Const c = null;
                    Expr.BinaryOp op = bin.op();
                    if (bin.lhs() instanceof Expr.Load ld && bin.rhs() instanceof Expr.Const cr) {
                        srcLoad = ld;
                        c = cr;
                    } else if (op == Expr.BinaryOp.ADD && bin.lhs() instanceof Expr.Const cl && bin.rhs() instanceof Expr.Load ld) {
                        srcLoad = ld;
                        c = cl;
                    }
                    if (srcLoad != null && srcLoad.loc().valueType() == bin.type()) {
                        LocalSsaForm.SsaVar srcVar = LocalSsaForm.varForStateLoc(srcLoad.loc(), fn);
                        if (srcVar != null) {
                            LocalSsaForm.SsaValue srcVal = reads.get(srcVar);
                            if (srcVal != null) {
                                AffineVal prevAff = affines.get(srcVal);
                                if (prevAff != null && prevAff.type() == bin.type()) {
                                    Expr.Const combined = ExprFolder.combineAffineConsts(
                                            Expr.BinaryOp.ADD, prevAff.offset(), op, c, bin.type());
                                    if (combined != null) {
                                        if (isZeroConst(combined)) {
                                            // Only collapse `(x + c) - c == x` for exact 32-bit INT; IEEE-754 float/double can lose mantissa bits!
                                            if (bin.type() == ValueType.INT) {
                                                canonical.put(defVal, prevAff.base());
                                            }
                                        } else {
                                            affines.put(defVal, new AffineVal(prevAff.base(), combined, bin.type()));
                                        }
                                    }
                                } else {
                                    Expr.Const norm = normalizeAffineOffset(op, c, bin.type());
                                    if (norm != null && !isZeroConst(norm)) {
                                        LocalSsaForm.SsaValue root = canonicalOf(srcVal, canonical);
                                        affines.put(defVal, new AffineVal(root, norm, bin.type()));
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    private static LocalSsaForm.SsaValue canonicalOf(
            LocalSsaForm.SsaValue val,
            Map<LocalSsaForm.SsaValue, LocalSsaForm.SsaValue> canonical
    ) {
        LocalSsaForm.SsaValue cur = val;
        for (int hops = 0; hops < 16; hops++) {
            LocalSsaForm.SsaValue next = canonical.get(cur);
            if (next == null || next.equals(cur)) break;
            cur = next;
        }
        return cur;
    }

    private static boolean sameExactType(StateLoc dst, StateLoc src) {
        if (dst.valueType() != src.valueType()) return false;
        if (dst instanceof StateLoc.Ctx dc && (dc.slot() == StateLoc.CtxSlot.ANCHOR || dc.slot() == StateLoc.CtxSlot.FLAGS)) {
            return src instanceof StateLoc.Ctx sc && sc.slot() == dc.slot();
        }
        if (src instanceof StateLoc.Ctx sc && (sc.slot() == StateLoc.CtxSlot.ANCHOR || sc.slot() == StateLoc.CtxSlot.FLAGS)) {
            return false;
        }
        return true;
    }

    private static Expr.Const normalizeAffineOffset(Expr.BinaryOp op, Expr.Const c, ValueType type) {
        if (type == ValueType.INT) {
            int v = op == Expr.BinaryOp.ADD ? c.asInt() : -c.asInt();
            return Expr.Const.ofInt(v);
        }
        if (type == ValueType.DOUBLE) {
            double v = op == Expr.BinaryOp.ADD ? c.asDouble() : -c.asDouble();
            return Double.isFinite(v) ? Expr.Const.ofDouble(v) : null;
        }
        if (type == ValueType.FLOAT) {
            float v = op == Expr.BinaryOp.ADD ? c.asFloat() : -c.asFloat();
            return Float.isFinite(v) ? Expr.Const.ofFloat(v) : null;
        }
        return null;
    }

    private static boolean isZeroConst(Expr.Const c) {
        return switch (c.type()) {
            case INT -> c.asInt() == 0;
            case DOUBLE -> c.asDouble() == 0.0;
            case FLOAT -> c.asFloat() == 0.0f;
            default -> false;
        };
    }

    private static LoweredInst tryFoldScoreDivMod(
            LoweredInst.IntrinsicInst ii,
            LoweredFunction fn,
            Map<LocalSsaForm.SsaVar, LocalSsaForm.SsaValue> reads,
            Map<LocalSsaForm.SsaValue, LatticeVal> lattice
    ) {
        String dname = ii.desc().name();
        if ((!dname.equals("score.div") && !dname.equals("score.mod"))
                || ii.args().size() != 2
                || !(ii.args().get(0) instanceof Expr.Const cSlot)
                || !(cSlot.value() instanceof ScoreSlot slot)) {
            return null;
        }
        int pIdx = fn.promotedIndexOf(slot);
        if (pIdx < 0) return null;
        LocalSsaForm.SsaValue lhsSsa = reads.get(new LocalSsaForm.SsaVar.PromotedScoreVar(pIdx));
        LatticeVal lv = lhsSsa == null ? LatticeVal.BOTTOM : lattice.getOrDefault(lhsSsa, LatticeVal.TOP);
        LatticeVal rv = evalExpr(ii.args().get(1), fn, reads, lattice);
        if (lv instanceof LatticeVal.Const cl && rv instanceof LatticeVal.Const cr) {
            int divisor = cr.value().asInt();
            if (divisor != 0) {
                int res = dname.equals("score.div")
                        ? Math.floorDiv(cl.value().asInt(), divisor)
                        : Math.floorMod(cl.value().asInt(), divisor);
                return new LoweredInst.WriteStateInst(
                        new StateLoc.Score(slot), Expr.Const.ofInt(res), pIdx, ii.captureResult(), ii.sourceLine());
            }
        }
        return null;
    }

    private static Expr substituteConstantsNoStats(
            Expr expr,
            LoweredFunction fn,
            Map<LocalSsaForm.SsaVar, LocalSsaForm.SsaValue> reads,
            Map<LocalSsaForm.SsaValue, LatticeVal> lattice
    ) {
        if (expr == null) return null;
        return switch (expr) {
            case Expr.Load ld -> {
                LocalSsaForm.SsaVar v = LocalSsaForm.varForStateLoc(ld.loc(), fn);
                if (v != null) {
                    LocalSsaForm.SsaValue sv = reads.get(v);
                    if (sv != null && lattice.get(sv) instanceof LatticeVal.Const c) {
                        yield c.value();
                    }
                }
                yield ld;
            }
            case Expr.HasState hs -> {
                if (hs.loc() instanceof StateLoc.Score) {
                    LocalSsaForm.SsaVar v = LocalSsaForm.varForStateLoc(hs.loc(), fn);
                    if (v != null) {
                        LocalSsaForm.SsaValue sv = reads.get(v);
                        if (sv != null && lattice.get(sv) instanceof LatticeVal.Const) {
                            yield Expr.TRUE;
                        }
                    }
                }
                yield hs;
            }
            case Expr.Const ignored -> expr;
            case Expr.MacroArg ignored -> expr;
            case Expr.NbtTemplate ignored -> expr;
            case Expr.Unary ignored -> expr.mapChildren(c -> substituteConstantsNoStats(c, fn, reads, lattice));
            case Expr.Binary ignored -> expr.mapChildren(c -> substituteConstantsNoStats(c, fn, reads, lattice));
            case Expr.InRange ignored -> expr.mapChildren(c -> substituteConstantsNoStats(c, fn, reads, lattice));
            case Expr.LocalDir ignored -> expr.mapChildren(c -> substituteConstantsNoStats(c, fn, reads, lattice));
            case Expr.Vec3 ignored -> expr.mapChildren(c -> substituteConstantsNoStats(c, fn, reads, lattice));
            case Expr.Query ignored -> expr.mapChildren(c -> substituteConstantsNoStats(c, fn, reads, lattice));
        };
    }

    private static Expr substituteConstantsAndAffine(
            Expr expr,
            LoweredFunction fn,
            Map<LocalSsaForm.SsaVar, LocalSsaForm.SsaValue> reads,
            Map<LocalSsaForm.SsaValue, LatticeVal> lattice,
            Map<LocalSsaForm.SsaValue, LocalSsaForm.SsaValue> canonical,
            Map<LocalSsaForm.SsaValue, AffineVal> affines,
            Map<LocalSsaForm.SsaValue, List<LocalSsaForm.SsaVar.LocalVar>> localCopyHolders,
            Map<LocalSsaForm.SsaVar, Deque<LocalSsaForm.SsaValue>> stacks,
            int[] stats
    ) {
        if (expr == null) return null;
        return switch (expr) {
            case Expr.Load ld -> {
                LocalSsaForm.SsaVar v = LocalSsaForm.varForStateLoc(ld.loc(), fn);
                if (v != null) {
                    LocalSsaForm.SsaValue sv = reads.get(v);
                    if (sv != null && lattice.get(sv) instanceof LatticeVal.Const c) {
                        stats[0]++;
                        yield c.value();
                    }
                }
                yield ld;
            }
            case Expr.HasState hs -> {
                if (hs.loc() instanceof StateLoc.Score) {
                    LocalSsaForm.SsaVar v = LocalSsaForm.varForStateLoc(hs.loc(), fn);
                    if (v != null) {
                        LocalSsaForm.SsaValue sv = reads.get(v);
                        if (sv != null && lattice.get(sv) instanceof LatticeVal.Const) {
                            stats[0]++;
                            yield Expr.TRUE;
                        }
                    }
                }
                yield hs;
            }
            case Expr.Binary b -> {
                Expr nl = substituteConstantsAndAffine(
                        b.lhs(), fn, reads, lattice, canonical, affines, localCopyHolders, stacks, stats);
                Expr nr = substituteConstantsAndAffine(
                        b.rhs(), fn, reads, lattice, canonical, affines, localCopyHolders, stacks, stats);
                if ((b.op() == Expr.BinaryOp.ADD || b.op() == Expr.BinaryOp.SUB) && !affines.isEmpty()) {
                    Expr composed = tryComposeAffineBinary(
                            b.op(), nl, nr, b.type(), fn, reads, canonical, affines, localCopyHolders, stacks);
                    if (composed != null) {
                        stats[0]++;
                        yield composed;
                    }
                }
                yield (nl == b.lhs() && nr == b.rhs()) ? b : new Expr.Binary(b.op(), nl, nr, b.type());
            }
            case Expr.Const ignored -> expr;
            case Expr.MacroArg ignored -> expr;
            case Expr.NbtTemplate ignored -> expr;
            case Expr.Unary ignored -> expr.mapChildren(c -> substituteConstantsAndAffine(
                    c, fn, reads, lattice, canonical, affines, localCopyHolders, stacks, stats));
            case Expr.InRange ignored -> expr.mapChildren(c -> substituteConstantsAndAffine(
                    c, fn, reads, lattice, canonical, affines, localCopyHolders, stacks, stats));
            case Expr.LocalDir ignored -> expr.mapChildren(c -> substituteConstantsAndAffine(
                    c, fn, reads, lattice, canonical, affines, localCopyHolders, stacks, stats));
            case Expr.Vec3 ignored -> expr.mapChildren(c -> substituteConstantsAndAffine(
                    c, fn, reads, lattice, canonical, affines, localCopyHolders, stacks, stats));
            case Expr.Query ignored -> expr.mapChildren(c -> substituteConstantsAndAffine(
                    c, fn, reads, lattice, canonical, affines, localCopyHolders, stacks, stats));
        };
    }

    private static Expr tryComposeAffineBinary(
            Expr.BinaryOp op,
            Expr lhs,
            Expr rhs,
            ValueType type,
            LoweredFunction fn,
            Map<LocalSsaForm.SsaVar, LocalSsaForm.SsaValue> reads,
            Map<LocalSsaForm.SsaValue, LocalSsaForm.SsaValue> canonical,
            Map<LocalSsaForm.SsaValue, AffineVal> affines,
            Map<LocalSsaForm.SsaValue, List<LocalSsaForm.SsaVar.LocalVar>> localCopyHolders,
            Map<LocalSsaForm.SsaVar, Deque<LocalSsaForm.SsaValue>> stacks
    ) {
        Expr.Load srcLoad = null;
        Expr.Const c2 = null;
        if (lhs instanceof Expr.Load ld && rhs instanceof Expr.Const cr) {
            srcLoad = ld;
            c2 = cr;
        } else if (op == Expr.BinaryOp.ADD && lhs instanceof Expr.Const cl && rhs instanceof Expr.Load ld) {
            srcLoad = ld;
            c2 = cl;
        }
        if (srcLoad == null || srcLoad.loc().valueType() != type) return null;
        LocalSsaForm.SsaVar srcVar = LocalSsaForm.varForStateLoc(srcLoad.loc(), fn);
        if (srcVar == null) return null;
        LocalSsaForm.SsaValue srcVal = reads.get(srcVar);
        if (srcVal == null) return null;
        AffineVal aff = affines.get(srcVal);
        if (aff == null || aff.type() != type) return null;

        Expr.Const combined = ExprFolder.combineAffineConsts(
                Expr.BinaryOp.ADD, aff.offset(), op, c2, type);
        if (combined == null) return null;
        // For IEEE-754 float/double, do NOT fold (x + c) - c -> x (mantissa rounding); only allow non-zero combined or exact INT
        if (isZeroConst(combined) && type != ValueType.INT) return null;

        StateLoc holderLoc = findLiveHolderLoc(aff.base(), type, fn, canonical, localCopyHolders, stacks);
        if (holderLoc == null) return null;
        Expr baseLoad = new Expr.Load(holderLoc, type);
        return isZeroConst(combined) ? baseLoad : new Expr.Binary(Expr.BinaryOp.ADD, baseLoad, combined, type);
    }

    private static StateLoc findLiveHolderLoc(
            LocalSsaForm.SsaValue targetBase,
            ValueType expectedType,
            LoweredFunction fn,
            Map<LocalSsaForm.SsaValue, LocalSsaForm.SsaValue> canonical,
            Map<LocalSsaForm.SsaValue, List<LocalSsaForm.SsaVar.LocalVar>> localCopyHolders,
            Map<LocalSsaForm.SsaVar, Deque<LocalSsaForm.SsaValue>> stacks
    ) {
        // 1. Check if targetBase's own variable still holds targetBase at the current program point
        LocalSsaForm.SsaVar baseVar = targetBase.var();
        Deque<LocalSsaForm.SsaValue> baseStack = stacks.get(baseVar);
        if (baseStack != null && !baseStack.isEmpty()) {
            LocalSsaForm.SsaValue liveVal = baseStack.peek();
            if (!(baseVar instanceof LocalSsaForm.SsaVar.LocalVar && liveVal.version() == 0)
                    && canonicalOf(liveVal, canonical).equals(targetBase)) {
                StateLoc loc = stateLocForSsaVar(baseVar, fn);
                if (loc != null && loc.valueType() == expectedType) {
                    return loc;
                }
            }
        }
        // 2. Otherwise check if any dominating Local copy (e.g. wrapCtxWrites save local) still holds targetBase!
        List<LocalSsaForm.SsaVar.LocalVar> holders = localCopyHolders.get(targetBase);
        if (holders != null) {
            for (LocalSsaForm.SsaVar.LocalVar lv : holders) {
                if (lv.type() != expectedType) continue;
                Deque<LocalSsaForm.SsaValue> st = stacks.get(lv);
                if (st != null && !st.isEmpty()) {
                    LocalSsaForm.SsaValue curVal = st.peek();
                    if (curVal.version() > 0 && canonicalOf(curVal, canonical).equals(targetBase)) {
                        return new StateLoc.Local(lv.localId(), lv.type());
                    }
                }
            }
        }
        return null;
    }

    private static StateLoc stateLocForSsaVar(LocalSsaForm.SsaVar var, LoweredFunction fn) {
        return switch (var) {
            case LocalSsaForm.SsaVar.LocalVar lv -> new StateLoc.Local(lv.localId(), lv.type());
            case LocalSsaForm.SsaVar.CtxVar cv -> new StateLoc.Ctx(cv.slot());
            case LocalSsaForm.SsaVar.PromotedScoreVar pv -> {
                int idx = pv.promotedIdx();
                yield (idx >= 0 && idx < fn.promotedSlots().size())
                        ? new StateLoc.Score(fn.promotedSlots().get(idx).slot())
                        : null;
            }
        };
    }

    private static boolean isRedundantSelfWrite(
            LoweredInst.WriteStateInst ws,
            LoweredFunction fn,
            Map<LocalSsaForm.SsaVar, LocalSsaForm.SsaValue> reads,
            Map<LocalSsaForm.SsaValue, LatticeVal> lattice,
            Map<LocalSsaForm.SsaValue, LocalSsaForm.SsaValue> canonical,
            Map<LocalSsaForm.SsaVar, Deque<LocalSsaForm.SsaValue>> stacks
    ) {
        Expr val = ws.value();
        StateLoc target = ws.target();
        // Syntactic self-write: `Ctx.X = Load(Ctx.X)` or `Local(k) = Load(Local(k))`
        if (val instanceof Expr.Load ld && ld.loc().equals(target)) {
            return true;
        }
        LocalSsaForm.SsaVar dstVar = LocalSsaForm.varForStateLoc(target, fn);
        if (dstVar == null) return false;
        Deque<LocalSsaForm.SsaValue> dstStack = stacks.get(dstVar);
        if (dstStack == null || dstStack.isEmpty()) return false;
        LocalSsaForm.SsaValue prevVal = dstStack.peek();

        if (val instanceof Expr.Load ld && sameExactType(target, ld.loc())) {
            LocalSsaForm.SsaVar srcVar = LocalSsaForm.varForStateLoc(ld.loc(), fn);
            if (srcVar != null) {
                LocalSsaForm.SsaValue srcVal = reads.get(srcVar);
                if (srcVal == null) {
                    Deque<LocalSsaForm.SsaValue> srcSt = stacks.get(srcVar);
                    if (srcSt != null && !srcSt.isEmpty()) srcVal = srcSt.peek();
                }
                if (srcVal != null && canonicalOf(srcVal, canonical).equals(canonicalOf(prevVal, canonical))) {
                    return true;
                }
            }
        } else if (val instanceof Expr.Const c) {
            if (lattice.get(prevVal) instanceof LatticeVal.Const prevC && prevC.value().equals(c)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Forward dataflow elimination of unmodified {@code CtxRestore} instructions (and newly orphaned {@code CtxSave}s):
     * tracks, per reachable block and {@code saveSlot}, the exact 5-bit mask of Ctx dimensions guaranteed equal
     * to what was saved by the reaching {@code CtxSave(saveSlot, mask)}.
     */
    private static boolean eliminateUnmodifiedCtxSaveRestore(
            BasicBlock[] blocks,
            boolean[] execBlock,
            int saveSlotCount
    ) {
        int n = blocks.length;
        if (n == 0 || saveSlotCount <= 0 || !execBlock[0]) return false;

        boolean hasAnyRestore = false;
        for (int b = 0; b < n; b++) {
            if (!execBlock[b]) continue;
            for (LoweredInst inst : blocks[b].instructions()) {
                if (inst instanceof LoweredInst.CtxRestore) {
                    hasAnyRestore = true;
                    break;
                }
            }
            if (hasAnyRestore) break;
        }
        if (!hasAnyRestore) return false;

        int[][] cleanIn = new int[n][];
        boolean[] visited = new boolean[n];
        boolean[] inQueue = new boolean[n];
        Deque<Integer> worklist = new ArrayDeque<>();

        cleanIn[0] = new int[saveSlotCount];
        visited[0] = true;
        inQueue[0] = true;
        worklist.addLast(0);

        int[] cur = new int[saveSlotCount];
        int maxPops = Math.max(256, n * (saveSlotCount * 5 + 4));
        int pops = 0;
        while (!worklist.isEmpty()) {
            if (pops++ >= maxPops) return false; // Fail closed on pathological CFG
            int b = worklist.removeFirst();
            inQueue[b] = false;
            System.arraycopy(cleanIn[b], 0, cur, 0, saveSlotCount);

            List<LoweredInst> insts = blocks[b].instructions();
            for (int j = 0; j < insts.size(); j++) {
                transferCleanCtxSave(insts.get(j), cur, saveSlotCount);
            }
            if (insts.isEmpty()) continue;
            int[] succs = CfgGraph.terminatorTargets(insts.get(insts.size() - 1));
            for (int s : succs) {
                if (s < 0 || s >= n || !execBlock[s]) continue;
                if (!visited[s]) {
                    visited[s] = true;
                    cleanIn[s] = cur.clone();
                    if (!inQueue[s]) {
                        inQueue[s] = true;
                        worklist.addLast(s);
                    }
                } else {
                    int[] target = cleanIn[s];
                    boolean diff = false;
                    for (int k = 0; k < saveSlotCount; k++) {
                        int next = target[k] & cur[k];
                        if (next != target[k]) {
                            target[k] = next;
                            diff = true;
                        }
                    }
                    if (diff && !inQueue[s]) {
                        inQueue[s] = true;
                        worklist.addLast(s);
                    }
                }
            }
        }

        boolean modified = false;
        for (int b = 0; b < n; b++) {
            if (!visited[b]) continue;
            System.arraycopy(cleanIn[b], 0, cur, 0, saveSlotCount);
            List<LoweredInst> orig = blocks[b].instructions();
            List<LoweredInst> rebuilt = null;
            for (int j = 0; j < orig.size(); j++) {
                LoweredInst inst = orig.get(j);
                if (inst instanceof LoweredInst.CtxRestore cr) {
                    int slot = cr.saveSlot();
                    int cleanMask = (slot >= 0 && slot < saveSlotCount) ? cur[slot] : 0;
                    int effective = cr.mask() & ~cleanMask;
                    if (effective == 0) {
                        if (rebuilt == null) {
                            rebuilt = new ArrayList<>(orig.size());
                            for (int k = 0; k < j; k++) rebuilt.add(orig.get(k));
                        }
                        modified = true;
                        continue;
                    }
                    if (effective != cr.mask()) {
                        if (rebuilt == null) {
                            rebuilt = new ArrayList<>(orig.size());
                            for (int k = 0; k < j; k++) rebuilt.add(orig.get(k));
                        }
                        LoweredInst narrowed = new LoweredInst.CtxRestore(slot, effective, cr.sourceLine());
                        rebuilt.add(narrowed);
                        transferCleanCtxSave(narrowed, cur, saveSlotCount);
                        modified = true;
                        continue;
                    }
                }
                if (rebuilt != null) rebuilt.add(inst);
                transferCleanCtxSave(inst, cur, saveSlotCount);
            }
            if (rebuilt != null) {
                blocks[b] = new BasicBlock(b, rebuilt);
            }
        }

        if (!modified) return false;

        // Prune any CtxSave whose saveSlot has zero remaining CtxRestore or StoreCommit users across the CFG
        boolean[] usedSlot = new boolean[saveSlotCount];
        for (int b = 0; b < n; b++) {
            for (LoweredInst inst : blocks[b].instructions()) {
                if (inst instanceof LoweredInst.CtxRestore cr && cr.saveSlot() >= 0 && cr.saveSlot() < saveSlotCount) {
                    usedSlot[cr.saveSlot()] = true;
                } else if (inst instanceof LoweredInst.StoreCommit sc
                        && sc.boundCtxSaveSlot() >= 0 && sc.boundCtxSaveSlot() < saveSlotCount) {
                    usedSlot[sc.boundCtxSaveSlot()] = true;
                }
            }
        }
        for (int b = 0; b < n; b++) {
            if (!visited[b]) continue;
            List<LoweredInst> orig = blocks[b].instructions();
            List<LoweredInst> rebuilt = null;
            for (int j = 0; j < orig.size(); j++) {
                LoweredInst inst = orig.get(j);
                if (inst instanceof LoweredInst.CtxSave cs
                        && cs.saveSlot() >= 0 && cs.saveSlot() < saveSlotCount && !usedSlot[cs.saveSlot()]) {
                    if (rebuilt == null) {
                        rebuilt = new ArrayList<>(orig.size());
                        for (int k = 0; k < j; k++) rebuilt.add(orig.get(k));
                    }
                    continue;
                }
                if (rebuilt != null) rebuilt.add(inst);
            }
            if (rebuilt != null) {
                blocks[b] = new BasicBlock(b, rebuilt);
            }
        }
        return true;
    }

    private static void transferCleanCtxSave(LoweredInst inst, int[] cur, int saveSlotCount) {
        if (inst instanceof LoweredInst.CtxSave cs) {
            int s = cs.saveSlot();
            if (s >= 0 && s < saveSlotCount) {
                cur[s] = cs.mask() & StateLoc.CTX_ALL_MASK;
            }
        } else if (inst instanceof LoweredInst.WriteStateInst ws && ws.target() instanceof StateLoc.Ctx c) {
            int bit = c.slot().ctxMask();
            for (int k = 0; k < saveSlotCount; k++) {
                cur[k] &= ~bit;
            }
        } else if (inst instanceof LoweredInst.CtxRestore cr) {
            int s = cr.saveSlot();
            int m = cr.mask() & StateLoc.CTX_ALL_MASK;
            if (s >= 0 && s < saveSlotCount) {
                int effective = m & ~cur[s];
                if (effective != 0) {
                    for (int k = 0; k < saveSlotCount; k++) {
                        if (k != s) cur[k] &= ~effective;
                    }
                    cur[s] |= effective;
                }
            } else {
                for (int k = 0; k < saveSlotCount; k++) {
                    cur[k] &= ~m;
                }
            }
        }
    }
}
