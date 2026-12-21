package com.mcfjit.ir.pass;

import com.mcfjit.ir.analysis.AnalysisManager;
import com.mcfjit.ir.model.*;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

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

    /**
     * Maximum op count in a tail-recursive function body eligible for loop conversion.
     * Mega-functions exceeding this threshold remain split across chunks + {@code INVOKEDYNAMIC} self-calls
     * to avoid bloating a single loop body beyond JVM method-size budgets.
     */
    public static final int MAX_LOOP_BODY_OPS = 400;

    private final boolean strictQuota;

    public TailRecToLoopPass() {
        this(false);
    }

    public TailRecToLoopPass(boolean strictQuota) {
        this.strictQuota = strictQuota;
    }

    @Override
    public String name() {
        return "TailRecToLoop";
    }

    @Override
    public IrPack run(IrPack pack) {
        return runOnFunction(pack, null, null);
    }

    @Override
    public IrPack runOnFunction(IrPack pack, ResourceId targetId, AnalysisManager analyses) {
        if (strictQuota) {
            return pack;
        }
        if (targetId != null) {
            IrFunction fn = pack.function(targetId);
            if (fn == null || fn.kind() != FunctionKind.PLAIN) return pack;
            IrFunction converted = tryConvert(fn);
            if (converted == fn) return pack;
            Map<ResourceId, IrFunction> out = new LinkedHashMap<>(pack.functions());
            out.put(targetId, converted);
            return pack.withFunctions(out);
        }
        Map<ResourceId, IrFunction> out = new LinkedHashMap<>();
        boolean anyChanged = false;
        for (var e : pack.functions().entrySet()) {
            IrFunction fn = e.getValue();
            if (fn.kind() != FunctionKind.PLAIN) {
                out.put(e.getKey(), fn);
                continue;
            }
            IrFunction converted = tryConvert(fn);
            if (converted != fn) anyChanged = true;
            out.put(e.getKey(), converted);
        }
        return anyChanged ? pack.withFunctions(out) : pack;
    }

    private static IrFunction tryConvert(IrFunction fn) {
        List<IrOp> ops = fn.body().ops();
        if (ops.isEmpty()) return fn;
        if (countOps(fn.body()) > MAX_LOOP_BODY_OPS) return fn;

        // Case 1: last op is a tail self-call (optionally guarded by Ifs and Ctx mutations)
        int tailIdx = ops.size() - 1;
        IrOp trailingReturn = null;
        Set<Integer> outerUsedLocals = collectOuterUsedLocals(ops, tailIdx);
        TailResult tr = tryRewriteTailChain(ops.get(tailIdx), fn.id(), outerUsedLocals);

        // Case 2: penultimate op is a propagating (`return run`) self-call followed by fallback `Return`
        if (tr == null && ops.size() >= 2
                && ops.get(ops.size() - 1) instanceof IrOp.Return ret && !ret.isRunWrapper()) {
            Set<Integer> case2OuterUsed = collectOuterUsedLocals(ops, ops.size() - 2);
            TailResult candidate = tryRewriteTailChain(ops.get(ops.size() - 2), fn.id(), case2OuterUsed);
            if (candidate != null && candidate.propagateReturn()) {
                tr = candidate;
                tailIdx = ops.size() - 2;
                trailingReturn = ret;
            }
        }

        if (tr == null) return fn;

        int tailLine = ops.get(tailIdx).sourceLine();
        // When converting `return run function <self>` with no unconditional trailing Return,
        // Vanilla's `return run` turns a non-returning base case into `return fail` — ONLY if at least
        // one recursive `return run` tail call was actually taken! Track this via a local boolean flag.
        StateLoc.Local didReturnRunFlag = null;
        List<IrOp> tailOps = tr.rewrittenTailOps();
        if (tr.propagateReturn() && trailingReturn == null) {
            int flagId = findMaxLocalId(fn.body()) + 1;
            didReturnRunFlag = new StateLoc.Local(flagId, ValueType.BOOL);
            tailOps = markFlagBeforeContinue(tailOps, didReturnRunFlag);
        }

        List<IrOp> loopBody = new ArrayList<>(ops.size() + 4);
        for (int i = 0; i < tailIdx; i++) {
            loopBody.add(ops.get(i));
        }
        loopBody.addAll(tailOps);
        if (trailingReturn != null) {
            loopBody.add(trailingReturn);
        } else {
            if (didReturnRunFlag != null) {
                loopBody.add(new IrOp.If(
                        new Expr.Load(didReturnRunFlag, ValueType.BOOL),
                        Region.of(new IrOp.Return(null, true, false, tailLine)),
                        Region.EMPTY, false, tailLine));
            }
            loopBody.add(new IrOp.LoopControl(IrOp.ControlKind.BREAK, false, tailLine));
        }

        int quotaWeight = Math.max(1, tailIdx + tr.tailQuotaCost());
        IrOp.Loop loop = new IrOp.Loop(new Region(loopBody), quotaWeight, tr.propagateReturn(), tailLine);
        if (didReturnRunFlag != null) {
            return fn.withBody(Region.of(
                    new IrOp.WriteState(didReturnRunFlag, Expr.FALSE, false, tailLine),
                    loop));
        }
        return fn.withBody(Region.of(loop));
    }

    private static List<IrOp> markFlagBeforeContinue(List<IrOp> ops, StateLoc.Local flag) {
        List<IrOp> out = new ArrayList<>(ops.size() + 1);
        for (IrOp op : ops) {
            if (op instanceof IrOp.LoopControl lc && lc.kind() == IrOp.ControlKind.CONTINUE) {
                out.add(new IrOp.WriteState(flag, Expr.TRUE, false, lc.sourceLine()));
                out.add(lc);
            } else {
                out.add(op.mapRegions(r -> new Region(markFlagBeforeContinue(r.ops(), flag))));
            }
        }
        return out;
    }

    private static int countOps(Region region) {
        int count = 0;
        for (IrOp op : region.ops()) {
            count++;
            for (Region child : op.childRegions()) {
                count += countOps(child);
            }
        }
        return count;
    }

    private static int findMaxLocalId(Region region) {
        int max = 0;
        for (IrOp op : region.ops()) {
            if (op instanceof IrOp.WriteState ws && ws.target() instanceof StateLoc.Local l) max = Math.max(max, l.id());
            if (op instanceof IrOp.Intrinsic intr && intr.dstLocal() >= 0) max = Math.max(max, intr.dstLocal());
            if (op instanceof IrOp.ForEachEntity f) max = Math.max(max, f.elemLocal());
            for (Region child : op.childRegions()) max = Math.max(max, findMaxLocalId(child));
        }
        return max;
    }

    private record TailResult(
            List<IrOp> rewrittenTailOps,
            boolean propagateReturn,
            int tailQuotaCost,
            boolean alwaysContinues
    ) {}

    private static Set<Integer> collectOuterUsedLocals(List<IrOp> ops, int excludedIdx) {
        Set<Integer> used = new HashSet<>();
        for (int i = 0; i < ops.size(); i++) {
            if (i != excludedIdx) {
                IrTraversal.collectUsedLocals(Region.of(ops.get(i)), used);
            }
        }
        return used;
    }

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
    private static TailResult tryRewriteTailChain(IrOp op, ResourceId selfId, Set<Integer> outerUsedLocals) {
        if (op instanceof IrOp.Call call
                && call.target() instanceof Callee.Direct d
                && d.target().equals(selfId)) {
            return new TailResult(List.of(new IrOp.LoopControl(IrOp.ControlKind.CONTINUE, true, call.sourceLine())), false, 1, true);
        }
        if (op instanceof IrOp.Return r && r.isRunWrapper()
                && r.runBody().ops().size() == 1
                && r.runBody().ops().get(0) instanceof IrOp.Call call
                && call.target() instanceof Callee.Direct d
                && d.target().equals(selfId)) {
            return new TailResult(List.of(new IrOp.LoopControl(IrOp.ControlKind.CONTINUE, true, r.sourceLine())), true, 1, true);
        }
        if (op instanceof IrOp.If g && g.elseBody().isEmpty() && !g.thenBody().isEmpty()) {
            TailResult inner = tryRewriteTailRegion(g.thenBody().ops(), selfId, outerUsedLocals);
            if (inner == null) return null;
            IrOp.If rewrittenIf = new IrOp.If(g.cond(), new Region(inner.rewrittenTailOps()), Region.EMPTY, g.countsQuota(), g.sourceLine());
            return new TailResult(List.of(rewrittenIf), inner.propagateReturn(), inner.tailQuotaCost() + (g.countsQuota() ? 1 : 0), false);
        }
        return null;
    }

    private static TailResult tryRewriteTailRegion(List<IrOp> ops, ResourceId selfId, Set<Integer> outerUsedLocals) {
        // Allow prefix of pure Local/Ctx writes, followed by 1 tail chain op, followed by trailing Ctx restores
        int callIdx = -1;
        for (int i = 0; i < ops.size(); i++) {
            IrOp cur = ops.get(i);
            if (isPureLocalOrCtxWrite(cur)) continue;
            if (callIdx >= 0) return null; // More than one non-ctx-write op!
            callIdx = i;
        }
        if (callIdx < 0) return null;

        // Every op AFTER callIdx must be a pure Ctx restore
        for (int i = callIdx + 1; i < ops.size(); i++) {
            if (!isCtxRestore(ops.get(i))) return null;
        }

        TailResult inner = tryRewriteTailChain(ops.get(callIdx), selfId, outerUsedLocals);
        if (inner == null) return null;

        // Only drop trailing Ctx restores when `inner` UNCONDITIONALLY executes CONTINUE (unreachable restores!).
        // When `inner` is conditional (e.g. inner `If`), keep trailing restores so fallthrough paths
        // (such as Case-2 fallback `Return`) never observe mutated Ctx!
        boolean dropTrailingRestores = inner.alwaysContinues();
        List<IrOp> kept = new ArrayList<>();
        for (int i = 0; i < callIdx; i++) {
            IrOp prefix = ops.get(i);
            if (dropTrailingRestores && isSaveLocalOnlyForDroppedRestore(prefix, i, ops, callIdx, outerUsedLocals)) {
                continue;
            }
            kept.add(prefix);
        }
        kept.addAll(inner.rewrittenTailOps());
        if (!dropTrailingRestores) {
            for (int i = callIdx + 1; i < ops.size(); i++) {
                kept.add(ops.get(i));
            }
        }
        return new TailResult(kept, inner.propagateReturn(), inner.tailQuotaCost(), inner.alwaysContinues());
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

    private static boolean isSaveLocalOnlyForDroppedRestore(
            IrOp prefix,
            int prefixIdx,
            List<IrOp> ops,
            int callIdx,
            Set<Integer> outerUsedLocals
    ) {
        if (!(prefix instanceof IrOp.WriteState ws) || !(ws.target() instanceof StateLoc.Local saved)) {
            return false;
        }
        if (outerUsedLocals.contains(saved.id())) {
            return false;
        }
        // Must be used by at least one dropped restore after callIdx
        boolean usedInRestore = false;
        for (int i = callIdx + 1; i < ops.size(); i++) {
            if (ops.get(i) instanceof IrOp.WriteState rw
                    && rw.value() instanceof Expr.Load ld
                    && ld.loc() instanceof StateLoc.Local rl
                    && rl.id() == saved.id()) {
                usedInRestore = true;
                break;
            }
        }
        if (!usedInRestore) {
            return false;
        }
        // Must NOT be read by any intervening prefix op or inside ops[callIdx]!
        Set<Integer> usedBeforeRestore = new HashSet<>();
        for (int i = prefixIdx + 1; i <= callIdx; i++) {
            IrTraversal.collectUsedLocals(Region.of(ops.get(i)), usedBeforeRestore);
        }
        return !usedBeforeRestore.contains(saved.id());
    }
}
