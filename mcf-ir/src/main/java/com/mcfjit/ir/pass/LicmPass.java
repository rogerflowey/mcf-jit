package com.mcfjit.ir.pass;

import com.mcfjit.ir.analysis.ContextLivenessAnalysis;
import com.mcfjit.ir.analysis.EffectAnalyzer;
import com.mcfjit.ir.analysis.EffectSummary;
import com.mcfjit.ir.model.*;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Generic Loop-Invariant Code Motion ({@code LICM}) pass over {@link IrOp.Loop} and {@link IrOp.ForEachEntity}.
 * <p>
 * Because 5D context slots ({@code Ctx.YAW}, {@code Ctx.PITCH}, ...) are normal {@link StateLoc}s and
 * {@link Expr.LocalDir} is an ordinary pure {@link Expr}, this single generic pass:
 * <ul>
 *   <li>Automatically hoists rotation-invariant {@link Expr.LocalDir} ({@code Math.sin}/{@code Math.cos})
 *       step vectors out of raycast loops — ZERO raycast-specific code in {@code Loop} or bytecode compiler!</li>
 *   <li>Automatically hoists ANY other loop-invariant pure arithmetic expressions, pure {@link OpDesc.OpCategory#PURE_FUNC}
 *       intrinsics, and invariant state reads out of ANY {@link IrOp.Loop} or {@link IrOp.ForEachEntity}!</li>
 *   <li>Deduplicates identical hoisted expressions within the same loop (CSE).</li>
 * </ul>
 */
public final class LicmPass implements IrPass {

    private final AtomicInteger lastHoistedCount = new AtomicInteger(0);

    @Override
    public String name() {
        return "Licm";
    }

    public int lastHoistedExprCount() {
        return lastHoistedCount.get();
    }

    @Override
    public IrPack run(IrPack pack) {
        EffectAnalyzer effects = null;
        int totalHoisted = 0;
        Map<ResourceId, IrFunction> out = new LinkedHashMap<>();
        boolean anyCandidate = false;
        for (var e : pack.functions().entrySet()) {
            IrFunction fn = e.getValue();
            if (fn.kind() == FunctionKind.DYNAMIC_MACRO || !containsLoop(fn.body())) {
                out.put(e.getKey(), fn);
                continue;
            }
            if (effects == null) effects = new EffectAnalyzer(pack);
            anyCandidate = true;
            int[] nextLocal = new int[]{findMaxLocalId(fn.body()) + 1};
            int[] hoistCount = new int[1];
            Region opt = transformRegion(fn.body(), pack, effects, nextLocal, hoistCount);
            totalHoisted += hoistCount[0];
            out.put(e.getKey(), fn.withBody(opt));
        }
        lastHoistedCount.set(totalHoisted);
        return anyCandidate ? pack.withFunctions(out) : pack;
    }

    private static boolean containsLoop(Region r) {
        for (IrOp op : r.ops()) {
            if (op instanceof IrOp.Loop || op instanceof IrOp.ForEachEntity) return true;
            for (Region child : op.childRegions()) if (containsLoop(child)) return true;
        }
        return false;
    }

    private static Region transformRegion(
            Region region,
            IrPack pack,
            EffectAnalyzer effects,
            int[] nextLocal,
            int[] hoistCount
    ) {
        List<IrOp> out = new ArrayList<>(region.ops().size());
        for (IrOp op : region.ops()) {
            if (op instanceof IrOp.Loop l) {
                // Bottom-up: optimize nested loops first
                Region innerOpt = transformRegion(l.body(), pack, effects, nextLocal, hoistCount);
                hoistFromLoop(innerOpt, true, -1, pack, effects, nextLocal, hoistCount, out,
                        newBody -> new IrOp.Loop(newBody, l.quotaWeight(), l.propagateReturn(), l.sourceLine()));
                continue;
            }
            if (op instanceof IrOp.ForEachEntity f) {
                Region innerOpt = transformRegion(f.body(), pack, effects, nextLocal, hoistCount);
                hoistFromLoop(innerOpt, false, f.elemLocal(), pack, effects, nextLocal, hoistCount, out,
                        newBody -> new IrOp.ForEachEntity(f.selector(), f.relation(), f.elemLocal(), newBody, f.sourceLine()));
                continue;
            }
            out.add(op.mapRegions(r -> transformRegion(r, pack, effects, nextLocal, hoistCount)));
        }
        return new Region(out);
    }

    @FunctionalInterface
    private interface LoopBuilder {
        IrOp build(Region newBody);
    }

    private static void hoistFromLoop(
            Region body,
            boolean guaranteedEntry,
            int loopElemLocal,
            IrPack pack,
            EffectAnalyzer effects,
            int[] nextLocal,
            int[] hoistCount,
            List<IrOp> out,
            LoopBuilder builder
    ) {
        EffectSummary loopEff = effects.analyzeRegion(body);
        Set<Integer> writtenLocals = new HashSet<>();
        if (loopElemLocal >= 0) writtenLocals.add(loopElemLocal);
        int[] writtenFineCtx = new int[1];
        collectLoopWrites(body, writtenLocals, writtenFineCtx);

        // Hoist pure invariant expressions + pure invariant Intrinsic(PURE_FUNC) ops!
        Map<Expr, StateLoc.Local> hoistedExprs = new LinkedHashMap<>();
        List<IrOp> preheader = new ArrayList<>();

        Region rewrittenBody = rewriteRegionForHoist(
                body, body, guaranteedEntry, loopEff, writtenLocals, writtenFineCtx[0],
                pack, effects, nextLocal, hoistedExprs, preheader);

        hoistCount[0] += preheader.size();
        out.addAll(preheader);
        out.add(builder.build(rewrittenBody));
    }

    private static Region rewriteRegionForHoist(
            Region region,
            Region loopBody,
            boolean guaranteedEntry,
            EffectSummary loopEff,
            Set<Integer> writtenLocals,
            int writtenFineCtx,
            IrPack pack,
            EffectAnalyzer effects,
            int[] nextLocal,
            Map<Expr, StateLoc.Local> hoistedExprs,
            List<IrOp> preheader
    ) {
        List<IrOp> out = new ArrayList<>(region.ops().size());
        for (IrOp op : region.ops()) {
            switch (op) {
                case IrOp.WriteState ws -> {
                    Expr newVal = hoistInExpr(ws.value(), guaranteedEntry, loopEff, writtenLocals, writtenFineCtx,
                            pack, effects, nextLocal, hoistedExprs, preheader, ws.sourceLine());
                    out.add(newVal == ws.value() ? ws : new IrOp.WriteState(ws.target(), newVal, ws.countsQuota(), ws.sourceLine()));
                }
                case IrOp.If g -> {
                    Expr newCond = hoistInExpr(g.cond(), guaranteedEntry, loopEff, writtenLocals, writtenFineCtx,
                            pack, effects, nextLocal, hoistedExprs, preheader, g.sourceLine());
                    Region nt = rewriteRegionForHoist(g.thenBody(), loopBody, false, loopEff, writtenLocals, writtenFineCtx,
                            pack, effects, nextLocal, hoistedExprs, preheader);
                    Region ne = rewriteRegionForHoist(g.elseBody(), loopBody, false, loopEff, writtenLocals, writtenFineCtx,
                            pack, effects, nextLocal, hoistedExprs, preheader);
                    out.add(new IrOp.If(newCond, nt, ne, g.countsQuota(), g.sourceLine()));
                }
                case IrOp.Switch sw -> {
                    Expr ns = hoistInExpr(sw.scrutinee(), guaranteedEntry, loopEff, writtenLocals, writtenFineCtx,
                            pack, effects, nextLocal, hoistedExprs, preheader, sw.sourceLine());
                    List<IrOp.SwitchCase> ncases = sw.cases().stream()
                            .map(c -> new IrOp.SwitchCase(c.key(),
                                    rewriteRegionForHoist(c.body(), loopBody, false, loopEff, writtenLocals, writtenFineCtx,
                                            pack, effects, nextLocal, hoistedExprs, preheader)))
                            .toList();
                    Region nd = rewriteRegionForHoist(sw.defaultBody(), loopBody, false, loopEff, writtenLocals, writtenFineCtx,
                            pack, effects, nextLocal, hoistedExprs, preheader);
                    out.add(new IrOp.Switch(ns, ncases, nd, sw.sourceLine()));
                }
                case IrOp.Return r -> {
                    Expr nv = r.value() != null
                            ? hoistInExpr(r.value(), guaranteedEntry, loopEff, writtenLocals, writtenFineCtx,
                                    pack, effects, nextLocal, hoistedExprs, preheader, r.sourceLine())
                            : null;
                    Region nr = r.isRunWrapper()
                            ? rewriteRegionForHoist(r.runBody(), loopBody, false, loopEff, writtenLocals, writtenFineCtx,
                                    pack, effects, nextLocal, hoistedExprs, preheader)
                            : Region.EMPTY;
                    out.add(new IrOp.Return(nv, r.isFail(), r.isRunWrapper(), nr, r.sourceLine()));
                }
                case IrOp.CaptureResult cr -> {
                    Region nb = rewriteRegionForHoist(cr.body(), loopBody, false, loopEff, writtenLocals, writtenFineCtx,
                            pack, effects, nextLocal, hoistedExprs, preheader);
                    out.add(new IrOp.CaptureResult(cr.mode(), cr.sink(), cr.numericType(), cr.scale(), nb, cr.sourceLine()));
                }
                case IrOp.Call call -> {
                    List<Expr> nargs = new ArrayList<>(call.args().size());
                    for (Expr a : call.args()) {
                        nargs.add(hoistInExpr(a, guaranteedEntry, loopEff, writtenLocals, writtenFineCtx,
                                pack, effects, nextLocal, hoistedExprs, preheader, call.sourceLine()));
                    }
                    out.add(new IrOp.Call(call.target(), nargs, call.callSiteId(), call.sourceLine()));
                }
                case IrOp.Intrinsic intr -> {
                    // Hoist pure PURE_FUNC intrinsics with invariant args directly out of the loop!
                    if (intr.desc().isPure() && intr.dstLocal() >= 0
                            && allArgsInvariant(intr.args(), guaranteedEntry, loopEff, writtenLocals, writtenFineCtx, pack, effects)
                            && countLocalDefs(loopBody, intr.dstLocal()) == 1) {
                        preheader.add(intr);
                        writtenLocals.remove(intr.dstLocal());
                        continue;
                    }
                    List<Expr> nargs = new ArrayList<>(intr.args().size());
                    for (Expr a : intr.args()) {
                        nargs.add(hoistInExpr(a, guaranteedEntry, loopEff, writtenLocals, writtenFineCtx,
                                pack, effects, nextLocal, hoistedExprs, preheader, intr.sourceLine()));
                    }
                    out.add(new IrOp.Intrinsic(intr.desc(), nargs, intr.dstLocal(), intr.sourceLine()));
                }
                case IrOp.Loop ignored -> out.add(op);
                case IrOp.ForEachEntity ignored -> out.add(op);
                case IrOp.LoopControl ignored -> out.add(op);
            }
        }
        return new Region(out);
    }

    private static Expr hoistInExpr(
            Expr expr,
            boolean guaranteedEntry,
            EffectSummary loopEff,
            Set<Integer> writtenLocals,
            int writtenFineCtx,
            IrPack pack,
            EffectAnalyzer effects,
            int[] nextLocal,
            Map<Expr, StateLoc.Local> hoistedExprs,
            List<IrOp> preheader,
            int line
    ) {
        if (expr == null) return null;

        // If the entire expression is worth hoisting AND loop-invariant & trap-free -> hoist it!
        if (isWorthHoisting(expr)
                && isInvariantAndSafe(expr, guaranteedEntry, loopEff, writtenLocals, writtenFineCtx, pack, effects)) {
            StateLoc.Local existing = hoistedExprs.get(expr);
            if (existing != null) {
                return new Expr.Load(existing, existing.type());
            }
            int lid = nextLocal[0]++;
            StateLoc.Local fresh = new StateLoc.Local(lid, expr.type());
            hoistedExprs.put(expr, fresh);
            preheader.add(new IrOp.WriteState(fresh, expr, false, line));
            return new Expr.Load(fresh, fresh.type());
        }

        // Otherwise recurse into subexpressions (e.g., `Add(Load(Ctx.X), LocalDir(YAW, PITCH, ...))` hoists `LocalDir`!)
        return expr.mapChildren(child -> hoistInExpr(child, guaranteedEntry, loopEff, writtenLocals, writtenFineCtx,
                pack, effects, nextLocal, hoistedExprs, preheader, line));
    }

    private static boolean isWorthHoisting(Expr expr) {
        return switch (expr) {
            // LocalDir involves Math.sin/Math.cos -> ALWAYS worth hoisting!
            case Expr.LocalDir ignored -> true;
            // Pure declarative function intrinsics -> ALWAYS worth hoisting!
            case Expr.Query q -> q.desc().isPure();
            // Compound pure arithmetic/unary expressions (skip trivial constants & simple comparisons!)
            case Expr.Binary b -> !b.op().isLogical() && !b.op().isComparison()
                    && !(b.lhs() instanceof Expr.Const && b.rhs() instanceof Expr.Const);
            case Expr.Unary u -> (u.op() == Expr.UnaryOp.FLOOR || u.op() == Expr.UnaryOp.SCALE || u.op() == Expr.UnaryOp.NEG)
                    && !(u.operand() instanceof Expr.Const);
            default -> false;
        };
    }

    private static boolean allArgsInvariant(
            List<Expr> args,
            boolean guaranteedEntry,
            EffectSummary loopEff,
            Set<Integer> writtenLocals,
            int writtenFineCtx,
            IrPack pack,
            EffectAnalyzer effects
    ) {
        for (Expr a : args) {
            if (!isInvariantAndSafe(a, guaranteedEntry, loopEff, writtenLocals, writtenFineCtx, pack, effects)) {
                return false;
            }
        }
        return true;
    }

    private static boolean isInvariantAndSafe(
            Expr expr,
            boolean guaranteedEntry,
            EffectSummary loopEff,
            Set<Integer> writtenLocals,
            int writtenFineCtx,
            IrPack pack,
            EffectAnalyzer effects
    ) {
        if (expr == null) return true;
        return switch (expr) {
            case Expr.Const ignored -> true;
            case Expr.MacroArg ignored -> true; // Macro args are immutable throughout function!
            case Expr.Load ld -> isStateLocInvariant(ld.loc(), guaranteedEntry, loopEff, writtenLocals, writtenFineCtx, pack);
            case Expr.HasState hs -> isStateLocInvariant(hs.loc(), guaranteedEntry, loopEff, writtenLocals, writtenFineCtx, pack);
            case Expr.Unary u -> isInvariantAndSafe(u.operand(), guaranteedEntry, loopEff, writtenLocals, writtenFineCtx, pack, effects);
            case Expr.Binary b -> {
                // Reject potentially trapping div/mod by unknown divisor unless constant != 0
                if ((b.op() == Expr.BinaryOp.FLOOR_DIV || b.op() == Expr.BinaryOp.FLOOR_MOD)
                        && !(b.rhs() instanceof Expr.Const c && c.asInt() != 0)) {
                    yield false;
                }
                yield isInvariantAndSafe(b.lhs(), guaranteedEntry, loopEff, writtenLocals, writtenFineCtx, pack, effects)
                        && isInvariantAndSafe(b.rhs(), guaranteedEntry, loopEff, writtenLocals, writtenFineCtx, pack, effects);
            }
            case Expr.InRange ir -> isInvariantAndSafe(ir.value(), guaranteedEntry, loopEff, writtenLocals, writtenFineCtx, pack, effects);
            case Expr.LocalDir ld ->
                    isInvariantAndSafe(ld.yaw(), guaranteedEntry, loopEff, writtenLocals, writtenFineCtx, pack, effects)
                    && isInvariantAndSafe(ld.pitch(), guaranteedEntry, loopEff, writtenLocals, writtenFineCtx, pack, effects)
                    && isInvariantAndSafe(ld.lx(), guaranteedEntry, loopEff, writtenLocals, writtenFineCtx, pack, effects)
                    && isInvariantAndSafe(ld.ly(), guaranteedEntry, loopEff, writtenLocals, writtenFineCtx, pack, effects)
                    && isInvariantAndSafe(ld.lz(), guaranteedEntry, loopEff, writtenLocals, writtenFineCtx, pack, effects);
            case Expr.Vec3 v ->
                    isInvariantAndSafe(v.x(), guaranteedEntry, loopEff, writtenLocals, writtenFineCtx, pack, effects)
                    && isInvariantAndSafe(v.y(), guaranteedEntry, loopEff, writtenLocals, writtenFineCtx, pack, effects)
                    && isInvariantAndSafe(v.z(), guaranteedEntry, loopEff, writtenLocals, writtenFineCtx, pack, effects);
            case Expr.NbtTemplate ignored -> false;
            case Expr.Query q -> {
                if (!q.desc().isPure()) yield false;
                EffectSummary qe = effects.analyzeExpr(q);
                if (!qe.isSideEffectFree() || loopEff.conflictsWith(qe)) yield false;
                yield allArgsInvariant(q.args(), guaranteedEntry, loopEff, writtenLocals, writtenFineCtx, pack, effects);
            }
        };
    }

    private static boolean isStateLocInvariant(
            StateLoc loc,
            boolean guaranteedEntry,
            EffectSummary loopEff,
            Set<Integer> writtenLocals,
            int writtenFineCtx,
            IrPack pack
    ) {
        return switch (loc) {
            case StateLoc.Local l -> !writtenLocals.contains(l.id());
            case StateLoc.Ctx c -> (writtenFineCtx & ContextLivenessAnalysis.slotBit(c.slot())) == 0;
            case StateLoc.Score sc -> {
                if (loopEff.opaqueWorldBarrier()) yield false;
                if (!sc.slot().isPromotableNamedDummy() || !pack.isDummyObjective(sc.slot().objective())) yield false;
                yield !loopEff.scores().conflictsWith(loc.readEffect().scores());
            }
            case StateLoc.Storage st -> guaranteedEntry && !loopEff.opaqueWorldBarrier()
                    && !loopEff.storage().conflictsWith(st.readEffect().storage());
            default -> false;
        };
    }

    private static void collectLoopWrites(Region region, Set<Integer> writtenLocals, int[] writtenFineCtx) {
        for (IrOp op : region.ops()) {
            if (op instanceof IrOp.WriteState ws) {
                if (ws.target() instanceof StateLoc.Local l) writtenLocals.add(l.id());
                else if (ws.target() instanceof StateLoc.Ctx c) writtenFineCtx[0] |= ContextLivenessAnalysis.slotBit(c.slot());
            } else if (op instanceof IrOp.Intrinsic intr && intr.dstLocal() >= 0) {
                writtenLocals.add(intr.dstLocal());
            } else if (op instanceof IrOp.ForEachEntity f) {
                writtenLocals.add(f.elemLocal());
            }
            for (Region child : op.childRegions()) {
                collectLoopWrites(child, writtenLocals, writtenFineCtx);
            }
        }
    }

    private static int countLocalDefs(Region region, int localId) {
        int count = 0;
        for (IrOp op : region.ops()) {
            if (op instanceof IrOp.WriteState ws && ws.target() instanceof StateLoc.Local l && l.id() == localId) count++;
            if (op instanceof IrOp.Intrinsic intr && intr.dstLocal() == localId) count++;
            if (op instanceof IrOp.ForEachEntity f && f.elemLocal() == localId) count++;
            for (Region child : op.childRegions()) count += countLocalDefs(child, localId);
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
}
