package com.mcfjit.ir.lower.opt;

import com.mcfjit.ir.lower.BasicBlock;
import com.mcfjit.ir.lower.LoweredFunction;
import com.mcfjit.ir.lower.LoweredInst;
import com.mcfjit.ir.model.*;
import com.mcfjit.ir.pass.Mem2RegAndDsePass;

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

        // Rewrite phase: substitute constants & fold constant branches/switches
        int[] stats = new int[2]; // [constantsPropagated, branchesFolded]
        boolean changed = false;
        List<BasicBlock> newBlocks = new ArrayList<>(n);

        for (int b = 0; b < n; b++) {
            BasicBlock orig = fn.blocks().get(b);
            if (!execBlock[b]) {
                newBlocks.add(orig);
                continue;
            }
            List<LoweredInst> origInsts = orig.instructions();
            List<LoweredInst> rebuilt = new ArrayList<>(origInsts.size());
            for (int idx = 0; idx < origInsts.size(); idx++) {
                LoweredInst inst = origInsts.get(idx);
                Map<LocalSsaForm.SsaVar, LocalSsaForm.SsaValue> reads = ssa.reachingReadsAt(b, idx);

                LoweredInst subInst = CfgInstEffects.mapInstExprs(inst, expr -> {
                    Expr sub = substituteConstants(expr, fn, reads, lattice, stats);
                    return sub == expr ? expr : Mem2RegAndDsePass.foldExpr(sub);
                });
                if (subInst != inst) changed = true;

                // Fold constant CondBranch / SwitchInst when side-effect-free
                if (subInst instanceof LoweredInst.CondBranch cb
                        && !cb.writeCountToLastResult()
                        && !Expr.mayHaveSideEffects(cb.cond())) {
                    LatticeVal lv = evalExpr(cb.cond(), fn, reads, lattice);
                    if (lv instanceof LatticeVal.Const c) {
                        int target = c.value().asBool() ? cb.trueBlockId() : cb.falseBlockId();
                        subInst = new LoweredInst.Jump(target, cb.sourceLine());
                        stats[1]++;
                        changed = true;
                    }
                } else if (subInst instanceof LoweredInst.SwitchInst sw
                        && !Expr.mayHaveSideEffects(sw.scrutinee())) {
                    LatticeVal lv = evalExpr(sw.scrutinee(), fn, reads, lattice);
                    if (lv instanceof LatticeVal.Const c) {
                        int target = resolveSwitchTarget(sw, c.value().asInt());
                        subInst = new LoweredInst.Jump(target, sw.sourceLine());
                        stats[1]++;
                        changed = true;
                    }
                }

                rebuilt.add(subInst);
            }
            newBlocks.add(new BasicBlock(b, rebuilt));
        }

        if (!changed) {
            return new SccpResult(fn, 0, 0, 0);
        }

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
                    Expr folded = Mem2RegAndDsePass.foldExpr(new Expr.Unary(u.op(), c.value(), u.factor(), u.type()));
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
                    Expr folded = Mem2RegAndDsePass.foldExpr(new Expr.Binary(b.op(), cl.value(), cr.value(), b.type()));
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

    private static Expr substituteConstants(
            Expr expr,
            LoweredFunction fn,
            Map<LocalSsaForm.SsaVar, LocalSsaForm.SsaValue> reads,
            Map<LocalSsaForm.SsaValue, LatticeVal> lattice,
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
            case Expr.Const ignored -> expr;
            case Expr.MacroArg ignored -> expr;
            case Expr.NbtTemplate ignored -> expr;
            case Expr.Unary ignored -> expr.mapChildren(c -> substituteConstants(c, fn, reads, lattice, stats));
            case Expr.Binary ignored -> expr.mapChildren(c -> substituteConstants(c, fn, reads, lattice, stats));
            case Expr.InRange ignored -> expr.mapChildren(c -> substituteConstants(c, fn, reads, lattice, stats));
            case Expr.LocalDir ignored -> expr.mapChildren(c -> substituteConstants(c, fn, reads, lattice, stats));
            case Expr.Vec3 ignored -> expr.mapChildren(c -> substituteConstants(c, fn, reads, lattice, stats));
            case Expr.Query ignored -> expr.mapChildren(c -> substituteConstants(c, fn, reads, lattice, stats));
        };
    }
}
