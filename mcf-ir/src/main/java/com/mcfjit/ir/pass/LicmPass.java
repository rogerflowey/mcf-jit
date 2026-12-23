package com.mcfjit.ir.pass;

import com.mcfjit.ir.analysis.AnalysisManager;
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

    public record LicmResult(IrPack pack, int hoistedExprs) {}

    @Override
    public String name() {
        return "Licm";
    }

    @Override
    public IrPack run(IrPack pack) {
        return runWithStats(pack, null).pack();
    }

    @Override
    public IrPack run(IrPack pack, AnalysisManager analyses) {
        return runWithStats(pack, analyses).pack();
    }

    @Override
    public IrPack runOnFunction(IrPack pack, ResourceId targetId, AnalysisManager analyses) {
        return runWithStats(pack, targetId, analyses).pack();
    }

    public LicmResult runWithStats(IrPack pack, AnalysisManager analyses) {
        return runWithStats(pack, null, analyses);
    }

    public LicmResult runWithStats(IrPack pack, ResourceId targetId, AnalysisManager analyses) {
        if (targetId != null) {
            IrFunction fn = pack.function(targetId);
            if (fn == null || fn.kind() == FunctionKind.DYNAMIC_MACRO || !containsLoop(fn.body())) {
                return new LicmResult(pack, 0);
            }
            EffectAnalyzer effects = analyses != null ? analyses.effects(pack) : new EffectAnalyzer(pack);
            int[] nextLocal = new int[]{Math.max(0, IrTraversal.maxLocalId(fn.body())) + 1};
            int[] hoistCount = new int[1];
            Region opt = transformRegion(fn.body(), pack, effects, nextLocal, hoistCount);
            if (hoistCount[0] <= 0) return new LicmResult(pack, 0);
            Map<ResourceId, IrFunction> out = new LinkedHashMap<>(pack.functions());
            out.put(targetId, fn.withBody(opt));
            return new LicmResult(pack.withFunctions(out), hoistCount[0]);
        }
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
            if (effects == null) {
                effects = analyses != null ? analyses.effects(pack) : new EffectAnalyzer(pack);
            }
            anyCandidate = true;
            int[] nextLocal = new int[]{Math.max(0, IrTraversal.maxLocalId(fn.body())) + 1};
            int[] hoistCount = new int[1];
            Region opt = transformRegion(fn.body(), pack, effects, nextLocal, hoistCount);
            totalHoisted += hoistCount[0];
            out.put(e.getKey(), fn.withBody(opt));
        }
        return new LicmResult(anyCandidate && totalHoisted > 0 ? pack.withFunctions(out) : pack, totalHoisted);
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
            if (op instanceof IrOp.WriteState ws) {
                Expr newVal = hoistInExpr(ws.value(), guaranteedEntry, loopEff, writtenLocals, writtenFineCtx,
                        pack, effects, nextLocal, hoistedExprs, preheader, ws.sourceLine());
                out.add(newVal == ws.value() ? ws
                        : new IrOp.WriteState(ws.target(), newVal, ws.countsQuota(), ws.sourceLine(), ws.ensurePresentSrc()));
            } else if (op instanceof IrOp.If g) {
                Expr newCond = hoistInExpr(g.cond(), guaranteedEntry, loopEff, writtenLocals, writtenFineCtx,
                        pack, effects, nextLocal, hoistedExprs, preheader, g.sourceLine());
                Region nt = rewriteRegionForHoist(g.thenBody(), loopBody, false, loopEff, writtenLocals, writtenFineCtx,
                        pack, effects, nextLocal, hoistedExprs, preheader);
                Region ne = rewriteRegionForHoist(g.elseBody(), loopBody, false, loopEff, writtenLocals, writtenFineCtx,
                        pack, effects, nextLocal, hoistedExprs, preheader);
                out.add(new IrOp.If(newCond, nt, ne, g.countsQuota(), g.sourceLine()));
            } else if (op instanceof IrOp.Switch sw) {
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
            } else if (op instanceof IrOp.Return r) {
                Expr nv = r.value() != null
                        ? hoistInExpr(r.value(), guaranteedEntry, loopEff, writtenLocals, writtenFineCtx,
                                pack, effects, nextLocal, hoistedExprs, preheader, r.sourceLine())
                        : null;
                Region nr = r.isRunWrapper()
                        ? rewriteRegionForHoist(r.runBody(), loopBody, false, loopEff, writtenLocals, writtenFineCtx,
                                pack, effects, nextLocal, hoistedExprs, preheader)
                        : Region.EMPTY;
                out.add(new IrOp.Return(nv, r.isFail(), r.isRunWrapper(), nr, r.sourceLine()));
            } else if (op instanceof IrOp.CaptureResult cr) {
                Region nb = rewriteRegionForHoist(cr.body(), loopBody, false, loopEff, writtenLocals, writtenFineCtx,
                        pack, effects, nextLocal, hoistedExprs, preheader);
                out.add(new IrOp.CaptureResult(cr.mode(), cr.sink(), cr.numericType(), cr.scale(), nb, cr.sourceLine()));
            } else if (op instanceof IrOp.Call call) {
                List<Expr> nargs = new ArrayList<>(call.args().size());
                for (Expr a : call.args()) {
                    nargs.add(hoistInExpr(a, guaranteedEntry, loopEff, writtenLocals, writtenFineCtx,
                            pack, effects, nextLocal, hoistedExprs, preheader, call.sourceLine()));
                }
                out.add(new IrOp.Call(call.target(), nargs, call.callSiteId(), call.sourceLine()));
            } else if (op instanceof IrOp.Intrinsic intr) {
                // Hoist pure PURE_FUNC intrinsics with invariant args into a fresh preheader local,
                // verifying guaranteedEntry, zero impure RNG, zero loop effect conflicts, and zero fineCtx hazards!
                if (guaranteedEntry
                        && intr.desc().isPure()
                        && intr.dstLocal() >= 0
                        && intr.desc().returnType() != ValueType.VOID
                        && countLocalDefs(loopBody, intr.dstLocal()) == 1
                        && !containsImpureRngArgs(intr.args())
                        && allArgsInvariant(intr.args(), guaranteedEntry, loopEff, writtenLocals, writtenFineCtx, pack, effects)) {
                    EffectSummary intrEff = effects.analyzeOp(intr);
                    int intrFineCtx = fineCtxRead(intr, pack);
                    if (intrEff.isSideEffectFree()
                            && !loopEff.conflictsWith(intrEff)
                            && (writtenFineCtx & intrFineCtx) == 0) {
                        int freshId = nextLocal[0]++;
                        ValueType retType = intr.desc().returnType();
                        StateLoc.Local freshLoc = new StateLoc.Local(freshId, retType);
                        preheader.add(new IrOp.Intrinsic(intr.desc(), intr.args(), freshId, intr.sourceLine()));
                        out.add(new IrOp.WriteState(
                                new StateLoc.Local(intr.dstLocal(), retType),
                                new Expr.Load(freshLoc, retType),
                                false, intr.sourceLine()));
                        continue;
                    }
                }
                List<Expr> nargs = new ArrayList<>(intr.args().size());
                for (Expr a : intr.args()) {
                    nargs.add(hoistInExpr(a, guaranteedEntry, loopEff, writtenLocals, writtenFineCtx,
                            pack, effects, nextLocal, hoistedExprs, preheader, intr.sourceLine()));
                }
                out.add(new IrOp.Intrinsic(intr.desc(), nargs, intr.dstLocal(), intr.sourceLine()));
            } else {
                out.add(op);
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
        if (expr instanceof Expr.LocalDir) return true;
        if (expr instanceof Expr.Query q) return q.desc().isPure();
        if (expr instanceof Expr.Binary b) {
            return !b.op().isLogical() && !b.op().isComparison()
                    && !(b.lhs() instanceof Expr.Const && b.rhs() instanceof Expr.Const);
        }
        if (expr instanceof Expr.Unary u) {
            return (u.op() == Expr.UnaryOp.FLOOR || u.op() == Expr.UnaryOp.SCALE || u.op() == Expr.UnaryOp.NEG)
                    && !(u.operand() instanceof Expr.Const);
        }
        return false;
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
            case Expr.MacroArg ignored -> true;
            case Expr.Load ld -> isStateLocInvariant(ld.loc(), guaranteedEntry, loopEff, writtenLocals, writtenFineCtx, pack);
            case Expr.HasState hs -> isStateLocInvariant(hs.loc(), guaranteedEntry, loopEff, writtenLocals, writtenFineCtx, pack);
            case Expr.Unary u -> isInvariantAndSafe(u.operand(), guaranteedEntry, loopEff, writtenLocals, writtenFineCtx, pack, effects);
            case Expr.Binary b -> {
                if ((b.op() == Expr.BinaryOp.FLOOR_DIV || b.op() == Expr.BinaryOp.FLOOR_MOD)
                        && !(b.rhs() instanceof Expr.Const c && c.asInt() != 0)) {
                    yield false;
                }
                yield isInvariantAndSafe(b.lhs(), guaranteedEntry, loopEff, writtenLocals, writtenFineCtx, pack, effects)
                        && isInvariantAndSafe(b.rhs(), guaranteedEntry, loopEff, writtenLocals, writtenFineCtx, pack, effects);
            }
            case Expr.InRange ir -> isInvariantAndSafe(ir.value(), guaranteedEntry, loopEff, writtenLocals, writtenFineCtx, pack, effects);
            case Expr.LocalDir ld -> isInvariantAndSafe(ld.yaw(), guaranteedEntry, loopEff, writtenLocals, writtenFineCtx, pack, effects)
                    && isInvariantAndSafe(ld.pitch(), guaranteedEntry, loopEff, writtenLocals, writtenFineCtx, pack, effects)
                    && isInvariantAndSafe(ld.lx(), guaranteedEntry, loopEff, writtenLocals, writtenFineCtx, pack, effects)
                    && isInvariantAndSafe(ld.ly(), guaranteedEntry, loopEff, writtenLocals, writtenFineCtx, pack, effects)
                    && isInvariantAndSafe(ld.lz(), guaranteedEntry, loopEff, writtenLocals, writtenFineCtx, pack, effects);
            case Expr.Vec3 v -> isInvariantAndSafe(v.x(), guaranteedEntry, loopEff, writtenLocals, writtenFineCtx, pack, effects)
                    && isInvariantAndSafe(v.y(), guaranteedEntry, loopEff, writtenLocals, writtenFineCtx, pack, effects)
                    && isInvariantAndSafe(v.z(), guaranteedEntry, loopEff, writtenLocals, writtenFineCtx, pack, effects);
            case Expr.NbtTemplate ignored -> false;
            case Expr.Query q -> {
                if (!q.desc().isPure() || OpRegistry.containsImpureRng(q)) yield false;
                EffectSummary qe = effects.analyzeExpr(q);
                if (!qe.isSideEffectFree() || loopEff.conflictsWith(qe)) yield false;
                int qFineCtx = ContextLivenessAnalysis.coarseToFineMask(qe.ctxReadMask());
                if ((writtenFineCtx & qFineCtx) != 0) yield false;
                yield allArgsInvariant(q.args(), guaranteedEntry, loopEff, writtenLocals, writtenFineCtx, pack, effects);
            }
        };
    }

    private static boolean containsImpureRngArgs(List<Expr> args) {
        for (Expr a : args) {
            if (OpRegistry.containsImpureRng(a)) return true;
        }
        return false;
    }

    private static int fineCtxRead(IrOp.Intrinsic intr, IrPack pack) {
        int mask = ContextLivenessAnalysis.coarseToFineMask(
                intr.desc().computeEffect(intr.args(), pack).ctxReadMask());
        for (Expr a : intr.args()) {
            mask |= ContextLivenessAnalysis.exprFineCtxReadStatic(a, pack);
        }
        return mask;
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
                if (!sc.slot().isPromotableNamedDummy(pack)) yield false;
                yield !loopEff.scores().conflictsWith(loc.readEffect(pack).scores());
            }
            case StateLoc.Storage st -> guaranteedEntry && !loopEff.opaqueWorldBarrier()
                    && !loopEff.storage().conflictsWith(st.readEffect().storage());
            case StateLoc.EntityField ignored -> false;
            case StateLoc.EntityTag ignored -> false;
            case StateLoc.EntityPath ignored -> false;
            case StateLoc.Block ignored -> false;
            case StateLoc.BlockPath ignored -> false;
            case StateLoc.Bossbar ignored -> false;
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
