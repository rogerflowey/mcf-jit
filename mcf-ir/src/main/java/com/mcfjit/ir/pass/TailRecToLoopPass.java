package com.mcfjit.ir.pass;

import com.mcfjit.ir.model.*;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Generic self-tail-recursion to structured {@link IrOp.Loop} pass.
 * <p>
 * Converts tail self-calls (including guarded {@code execute if ... positioned ... run function self}
 * and {@code return run function self}) into an ordinary {@link IrOp.Loop} + {@link IrOp.LoopControl}
 * ({@code CONTINUE} / {@code BREAK}) with ZERO raycast-specific fields!
 * Subsequent generic {@link LicmPass} automatically hoists rotation-invariant {@link Expr.LocalDir}
 * vectors (and any other loop-invariant pure expressions) outside the loop!
 */
public final class TailRecToLoopPass implements IrPass {

    @Override
    public String name() {
        return "TailRecToLoop";
    }

    @Override
    public IrPack run(IrPack pack) {
        Map<ResourceId, IrFunction> out = new LinkedHashMap<>();
        for (var e : pack.functions().entrySet()) {
            IrFunction fn = e.getValue();
            if (fn.kind() != FunctionKind.PLAIN) {
                out.put(e.getKey(), fn);
                continue;
            }
            out.put(e.getKey(), tryConvert(fn));
        }
        return pack.withFunctions(out);
    }

    private static IrFunction tryConvert(IrFunction fn) {
        List<IrOp> ops = fn.body().ops();
        if (ops.isEmpty()) return fn;

        // Case 1: last op is a tail self-call (optionally guarded by Ifs and Ctx mutations)
        int tailIdx = ops.size() - 1;
        IrOp trailingReturn = null;
        TailResult tr = tryRewriteTailChain(ops.get(tailIdx), fn.id());

        // Case 2: penultimate op is a propagating (`return run`) self-call followed by fallback `Return`
        if (tr == null && ops.size() >= 2
                && ops.get(ops.size() - 1) instanceof IrOp.Return ret && !ret.isRunWrapper()) {
            TailResult candidate = tryRewriteTailChain(ops.get(ops.size() - 2), fn.id());
            if (candidate != null && candidate.propagateReturn()) {
                tr = candidate;
                tailIdx = ops.size() - 2;
                trailingReturn = ret;
            }
        }

        if (tr == null) return fn;

        List<IrOp> loopBody = new ArrayList<>(ops.size() + 2);
        for (int i = 0; i < tailIdx; i++) {
            loopBody.add(ops.get(i));
        }
        loopBody.addAll(tr.rewrittenTailOps());
        if (trailingReturn != null) {
            loopBody.add(trailingReturn);
        } else {
            loopBody.add(new IrOp.LoopControl(IrOp.ControlKind.BREAK, false, ops.get(tailIdx).sourceLine()));
        }

        int quotaWeight = Math.max(1, tailIdx + tr.tailQuotaCost());
        IrOp.Loop loop = new IrOp.Loop(new Region(loopBody), quotaWeight, tr.propagateReturn(), ops.get(tailIdx).sourceLine());
        return fn.withBody(Region.of(loop));
    }

    private record TailResult(List<IrOp> rewrittenTailOps, boolean propagateReturn, int tailQuotaCost) {}

    /**
     * Recognizes a tail self-call chain composed solely of:
     * <ul>
     *   <li>{@link IrOp.If} with empty {@code elseBody}</li>
     *   <li>Pure {@link StateLoc.Local} / {@link StateLoc.Ctx} save, update, and restore {@link IrOp.WriteState} ops</li>
     *   <li>Terminal {@link IrOp.Call} ({@link Callee.Direct} targeting {@code selfId})
     *       or {@link IrOp.Return} ({@code isRunWrapper = true}) wrapping that self-call</li>
     * </ul>
     * Strictly rejects any intervening {@link IrOp.ForEachEntity} or {@link IrOp.CaptureResult}.
     */
    private static TailResult tryRewriteTailChain(IrOp op, ResourceId selfId) {
        if (op instanceof IrOp.Call call
                && call.target() instanceof Callee.Direct d
                && d.target().equals(selfId)) {
            return new TailResult(List.of(new IrOp.LoopControl(IrOp.ControlKind.CONTINUE, true, call.sourceLine())), false, 1);
        }
        if (op instanceof IrOp.Return r && r.isRunWrapper()
                && r.runBody().ops().size() == 1
                && r.runBody().ops().get(0) instanceof IrOp.Call call
                && call.target() instanceof Callee.Direct d
                && d.target().equals(selfId)) {
            return new TailResult(List.of(new IrOp.LoopControl(IrOp.ControlKind.CONTINUE, true, r.sourceLine())), true, 1);
        }
        if (op instanceof IrOp.If g && g.elseBody().isEmpty() && !g.thenBody().isEmpty()) {
            TailResult inner = tryRewriteTailRegion(g.thenBody().ops(), selfId);
            if (inner == null) return null;
            IrOp.If rewrittenIf = new IrOp.If(g.cond(), new Region(inner.rewrittenTailOps()), Region.EMPTY, g.countsQuota(), g.sourceLine());
            return new TailResult(List.of(rewrittenIf), inner.propagateReturn(), inner.tailQuotaCost() + (g.countsQuota() ? 1 : 0));
        }
        return null;
    }

    private static TailResult tryRewriteTailRegion(List<IrOp> ops, ResourceId selfId) {
        // Allow prefix of pure Local/Ctx writes, followed by 1 tail chain op, followed by trailing Ctx restores (dropped!)
        int callIdx = -1;
        for (int i = 0; i < ops.size(); i++) {
            IrOp cur = ops.get(i);
            if (isPureLocalOrCtxWrite(cur)) continue;
            if (callIdx >= 0) return null; // More than one non-ctx-write op!
            callIdx = i;
        }
        if (callIdx < 0) return null;

        // Every op AFTER callIdx must be a pure Ctx restore (which is safely dropped on tail continue!)
        for (int i = callIdx + 1; i < ops.size(); i++) {
            if (!isCtxRestore(ops.get(i))) return null;
        }

        TailResult inner = tryRewriteTailChain(ops.get(callIdx), selfId);
        if (inner == null) return null;

        // Keep prefix Ctx/Local writes (drop dead save-only Local reads whose only use was the dropped restores!)
        List<IrOp> kept = new ArrayList<>();
        for (int i = 0; i < callIdx; i++) {
            IrOp prefix = ops.get(i);
            if (isSaveLocalForDroppedRestore(prefix, ops, callIdx + 1)) continue;
            kept.add(prefix);
        }
        kept.addAll(inner.rewrittenTailOps());
        return new TailResult(kept, inner.propagateReturn(), inner.tailQuotaCost());
    }

    private static boolean isPureLocalOrCtxWrite(IrOp op) {
        return op instanceof IrOp.WriteState ws
                && !ws.countsQuota()
                && (ws.target() instanceof StateLoc.Ctx || ws.target() instanceof StateLoc.Local);
    }

    private static boolean isCtxRestore(IrOp op) {
        return op instanceof IrOp.WriteState ws
                && !ws.countsQuota()
                && ws.target() instanceof StateLoc.Ctx
                && ws.value() instanceof Expr.Load ld
                && ld.loc() instanceof StateLoc.Local;
    }

    private static boolean isSaveLocalForDroppedRestore(IrOp prefix, List<IrOp> ops, int restoreStart) {
        if (!(prefix instanceof IrOp.WriteState ws) || !(ws.target() instanceof StateLoc.Local saved)) {
            return false;
        }
        for (int i = restoreStart; i < ops.size(); i++) {
            if (ops.get(i) instanceof IrOp.WriteState rw
                    && rw.value() instanceof Expr.Load ld
                    && ld.loc() instanceof StateLoc.Local rl
                    && rl.id() == saved.id()) {
                return true;
            }
        }
        return false;
    }
}
