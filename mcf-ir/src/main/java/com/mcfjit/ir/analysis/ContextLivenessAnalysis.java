package com.mcfjit.ir.analysis;

import com.mcfjit.ir.model.*;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Fine-grained backward 5D execution-context liveness analysis ({@code EXECUTOR, X, Y, Z, YAW, PITCH, DIM, ANCHOR})
 * across regions and the interprocedural call graph.
 * <p>
 * Tracks individual {@link StateLoc.CtxSlot} bits (8-bit precision) so generic {@code Mem2RegAndDsePass}
 * can prune dead individual context writes (e.g. dead {@code YAW}/{@code PITCH} when only {@code X,Y,Z}
 * are read by {@code if block ~ ~ ~ air}, or all 5 slots of a dead {@code at @s})!
 */
public final class ContextLivenessAnalysis {

    public static final int BIT_EXECUTOR = 1 << 0;
    public static final int BIT_X        = 1 << 1;
    public static final int BIT_Y        = 1 << 2;
    public static final int BIT_Z        = 1 << 3;
    public static final int BIT_YAW      = 1 << 4;
    public static final int BIT_PITCH    = 1 << 5;
    public static final int BIT_DIM      = 1 << 6;
    public static final int BIT_ANCHOR   = 1 << 7;
    public static final int BIT_ALL      = 0xFF;

    public static int slotBit(StateLoc.CtxSlot slot) {
        return switch (slot) {
            case EXECUTOR -> BIT_EXECUTOR;
            case X -> BIT_X;
            case Y -> BIT_Y;
            case Z -> BIT_Z;
            case YAW -> BIT_YAW;
            case PITCH -> BIT_PITCH;
            case DIM -> BIT_DIM;
            case ANCHOR, FLAGS -> BIT_ANCHOR;
        };
    }

    /** Expands a coarse 5-bit {@code StateLoc.CTX_*_MASK} to the 8-bit fine-grained {@code CtxSlot} mask. */
    public static int coarseToFineMask(int coarseMask) {
        int m = 0;
        if ((coarseMask & StateLoc.CTX_EXECUTOR_MASK) != 0) m |= BIT_EXECUTOR;
        if ((coarseMask & StateLoc.CTX_POS_MASK) != 0) m |= BIT_X | BIT_Y | BIT_Z;
        if ((coarseMask & StateLoc.CTX_ROT_MASK) != 0) m |= BIT_YAW | BIT_PITCH;
        if ((coarseMask & StateLoc.CTX_DIM_MASK) != 0) m |= BIT_DIM;
        if ((coarseMask & StateLoc.CTX_ANCHOR_MASK) != 0) m |= BIT_ANCHOR;
        return m;
    }

    /** Compresses an 8-bit fine-grained {@code CtxSlot} mask to a coarse 5-bit {@code StateLoc.CTX_*_MASK}. */
    public static int fineToCoarseMask(int fineMask) {
        int m = 0;
        if ((fineMask & BIT_EXECUTOR) != 0) m |= StateLoc.CTX_EXECUTOR_MASK;
        if ((fineMask & (BIT_X | BIT_Y | BIT_Z)) != 0) m |= StateLoc.CTX_POS_MASK;
        if ((fineMask & (BIT_YAW | BIT_PITCH)) != 0) m |= StateLoc.CTX_ROT_MASK;
        if ((fineMask & BIT_DIM) != 0) m |= StateLoc.CTX_DIM_MASK;
        if ((fineMask & BIT_ANCHOR) != 0) m |= StateLoc.CTX_ANCHOR_MASK;
        return m;
    }

    private final IrPack pack;
    private final Map<ResourceId, Integer> fineLiveInByFunction;

    public ContextLivenessAnalysis(IrPack pack, EffectAnalyzer effects) {
        this.pack = pack;
        this.fineLiveInByFunction = computeLiveIn(pack);
    }

    /** Coarse 5-bit live-in mask for a function (for ABI/lowering metadata). */
    public int liveInMask(ResourceId fnId) {
        return fineToCoarseMask(fineLiveInByFunction.getOrDefault(fnId, BIT_ALL));
    }

    /** Fine-grained 8-bit {@code CtxSlot} live-in mask for a function. */
    public int fineLiveInMask(ResourceId fnId) {
        return fineLiveInByFunction.getOrDefault(fnId, BIT_ALL);
    }

    public Map<ResourceId, Integer> allLiveInMasks() {
        Map<ResourceId, Integer> coarse = new LinkedHashMap<>();
        fineLiveInByFunction.forEach((k, v) -> coarse.put(k, fineToCoarseMask(v)));
        return Collections.unmodifiableMap(coarse);
    }

    public int fineLiveInRegion(Region region, int liveOutFineMask) {
        return computeRegionLiveIn(region, liveOutFineMask, 0, 0, fineLiveInByFunction, pack);
    }

    public int liveInRegion(Region region) {
        return fineToCoarseMask(fineLiveInRegion(region, 0));
    }

    public int fineExprCtxRead(Expr expr) {
        return exprFineCtxRead(expr, pack);
    }

    private static Map<ResourceId, Integer> computeLiveIn(IrPack pack) {
        Map<ResourceId, Integer> live = new LinkedHashMap<>();
        for (ResourceId id : pack.functions().keySet()) {
            live.put(id, 0);
        }
        boolean changed = true;
        int iter = 0;
        while (changed && iter++ < 64) {
            changed = false;
            for (IrFunction fn : pack.functions().values()) {
                int mask = fn.kind() == FunctionKind.DYNAMIC_MACRO
                        ? BIT_ALL
                        : computeRegionLiveIn(fn.body(), 0, 0, 0, live, pack);
                if (mask != live.get(fn.id())) {
                    live.put(fn.id(), mask);
                    changed = true;
                }
            }
        }
        return live;
    }

    private static int computeRegionLiveIn(
            Region region,
            int liveOut,
            int loopHeaderLive,
            int loopExitLive,
            Map<ResourceId, Integer> fnLive,
            IrPack pack
    ) {
        int live = liveOut;
        for (int i = region.ops().size() - 1; i >= 0; i--) {
            live = transferOp(region.ops().get(i), live, loopHeaderLive, loopExitLive, fnLive, pack);
        }
        return live;
    }

    public int transferOpFine(IrOp op, int liveAfter) {
        return transferOp(op, liveAfter, 0, 0, fineLiveInByFunction, pack);
    }

    public int transferOpFine(IrOp op, int liveAfter, int loopHeaderLive, int loopExitLive) {
        return transferOp(op, liveAfter, loopHeaderLive, loopExitLive, fineLiveInByFunction, pack);
    }

    private static int transferOp(
            IrOp op,
            int liveAfter,
            int loopHeaderLive,
            int loopExitLive,
            Map<ResourceId, Integer> fnLive,
            IrPack pack
    ) {
        return switch (op) {
            case IrOp.WriteState ws -> {
                int after = liveAfter;
                if (ws.target() instanceof StateLoc.Ctx c) {
                    after &= ~slotBit(c.slot());
                } else {
                    after |= coarseToFineMask(ws.target().writeEffect().ctxReadMask());
                }
                yield after | exprFineCtxRead(ws.value(), pack);
            }
            case IrOp.If g -> {
                int condNeed = exprFineCtxRead(g.cond(), pack);
                int thenNeed = computeRegionLiveIn(g.thenBody(), liveAfter, loopHeaderLive, loopExitLive, fnLive, pack);
                int elseNeed = computeRegionLiveIn(g.elseBody(), liveAfter, loopHeaderLive, loopExitLive, fnLive, pack);
                yield condNeed | thenNeed | elseNeed;
            }
            case IrOp.Switch sw -> {
                int acc = exprFineCtxRead(sw.scrutinee(), pack);
                for (IrOp.SwitchCase sc : sw.cases()) {
                    acc |= computeRegionLiveIn(sc.body(), liveAfter, loopHeaderLive, loopExitLive, fnLive, pack);
                }
                acc |= computeRegionLiveIn(sw.defaultBody(), liveAfter, loopHeaderLive, loopExitLive, fnLive, pack);
                yield acc;
            }
            case IrOp.Loop l -> {
                // Exact fixed point around loop backedge:
                // CONTINUE jumps to loop header (`cur`), BREAK and fallthrough jump to loop exit (`liveAfter`)!
                int cur = liveAfter;
                for (int k = 0; k < 6; k++) {
                    int next = computeRegionLiveIn(l.body(), liveAfter, cur, liveAfter, fnLive, pack);
                    if (next == cur) break;
                    cur = next;
                }
                yield cur;
            }
            case IrOp.LoopControl lc -> lc.kind() == IrOp.ControlKind.CONTINUE ? loopHeaderLive : loopExitLive;
            case IrOp.Return r -> r.isRunWrapper()
                    ? computeRegionLiveIn(r.runBody(), 0, loopHeaderLive, loopExitLive, fnLive, pack)
                    : exprFineCtxRead(r.value(), pack);
            case IrOp.ForEachEntity f -> {
                // ForEachEntity restores modified 5D Ctx on exit, so liveAfter passes through untouched,
                // while bodyLiveIn is computed with liveOut=0!
                int selNeed = f.relation() != null
                        ? BIT_EXECUTOR
                        : coarseToFineMask(EffectAnalyzer.selectorReadEffect(f.selector()).ctxReadMask());
                int bodyNeed = computeRegionLiveIn(f.body(), 0, loopHeaderLive, loopExitLive, fnLive, pack);
                yield liveAfter | selNeed | bodyNeed;
            }
            case IrOp.CaptureResult cr -> {
                int sinkNeed = coarseToFineMask(cr.sink().writeEffect().ctxReadMask());
                yield computeRegionLiveIn(cr.body(), liveAfter | sinkNeed, loopHeaderLive, loopExitLive, fnLive, pack);
            }
            case IrOp.Call call -> {
                int callNeed = switch (call.target()) {
                    case Callee.Direct d -> fnLive.getOrDefault(d.target(), BIT_ALL);
                    case Callee.Tag t -> {
                        int acc = 0;
                        for (ResourceId tid : pack.tagTargets(t.tagId())) {
                            acc |= fnLive.getOrDefault(tid, BIT_ALL);
                        }
                        yield acc;
                    }
                    case Callee.TagMacro ignored -> BIT_ALL;
                    case Callee.ParamMacro pm -> {
                        int m = fnLive.getOrDefault(pm.target(), BIT_ALL);
                        if (pm.argEntityTarget() != null) {
                            m |= coarseToFineMask(EffectAnalyzer.entityRefCtxRead(pm.argEntityTarget()));
                        }
                        yield m;
                    }
                    case Callee.DynamicMacro ignored -> BIT_ALL;
                };
                for (Expr a : call.args()) callNeed |= exprFineCtxRead(a, pack);
                yield liveAfter | callNeed;
            }
            case IrOp.Intrinsic intr -> {
                int need = coarseToFineMask(intr.desc().computeEffect(intr.args(), pack).ctxReadMask());
                for (Expr a : intr.args()) need |= exprFineCtxRead(a, pack);
                yield liveAfter | need;
            }
        };
    }

    private static int exprFineCtxRead(Expr expr, IrPack pack) {
        if (expr == null) return 0;
        return switch (expr) {
            case Expr.Const ignored -> 0;
            case Expr.MacroArg ignored -> 0;
            case Expr.Load ld -> ld.loc() instanceof StateLoc.Ctx c
                    ? slotBit(c.slot())
                    : coarseToFineMask(ld.loc().readEffect().ctxReadMask());
            case Expr.HasState hs -> coarseToFineMask(hs.loc().readEffect().ctxReadMask());
            case Expr.Unary u -> exprFineCtxRead(u.operand(), pack);
            case Expr.Binary b -> exprFineCtxRead(b.lhs(), pack) | exprFineCtxRead(b.rhs(), pack);
            case Expr.InRange ir -> exprFineCtxRead(ir.value(), pack);
            case Expr.LocalDir ld -> exprFineCtxRead(ld.yaw(), pack) | exprFineCtxRead(ld.pitch(), pack)
                    | exprFineCtxRead(ld.lx(), pack) | exprFineCtxRead(ld.ly(), pack) | exprFineCtxRead(ld.lz(), pack);
            case Expr.Vec3 v -> exprFineCtxRead(v.x(), pack) | exprFineCtxRead(v.y(), pack) | exprFineCtxRead(v.z(), pack);
            case Expr.NbtTemplate nt -> coarseToFineMask(EffectAnalyzer.analyzeNbtExpr(nt.template()).ctxReadMask());
            case Expr.Query q -> {
                int m = coarseToFineMask(q.desc().computeEffect(q.args(), pack).ctxReadMask());
                for (Expr a : q.args()) m |= exprFineCtxRead(a, pack);
                yield m;
            }
        };
    }
}
