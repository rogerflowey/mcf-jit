package com.mcfjit.ir.pass;

import com.mcfjit.ir.model.*;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Performs local constant folding and dead-store elimination on {@code dummy} scoreboard slots,
 * and identifies barrier-free {@code dummy} scoreboard slots eligible for JVM local {@code int}
 * register promotion during lowering.
 * <p>
 * Strictly NEVER folds away or promotes non-dummy ({@code criterion}) objectives!
 */
public final class ScoreSsaAndPromotionPass implements IrPass {

    @Override
    public String name() {
        return "ScoreSsaAndPromotion";
    }

    @Override
    public IrPack run(IrPack pack) {
        Map<ResourceId, IrFunction> out = new LinkedHashMap<>();
        for (var e : pack.functions().entrySet()) {
            IrFunction fn = e.getValue();
            if (fn.kind() == FunctionKind.DYNAMIC_MACRO) {
                out.put(e.getKey(), fn);
                continue;
            }
            out.put(e.getKey(), fn.withBody(optimizeRegion(fn.body(), pack, false)));
        }
        return pack.withFunctions(out);
    }

    /**
     * Identifies all {@code dummy} named {@link ScoreSlot}s in {@code fn} eligible for
     * JVM local {@code int} promotion. Non-dummy {@code criterion} objectives are strictly excluded.
     */
    public static List<ScoreSlot> analyzePromotableSlots(IrFunction fn, IrPack pack) {
        Set<ScoreSlot> slots = new LinkedHashSet<>();
        collectPromotable(fn.body(), pack, slots);
        return new ArrayList<>(slots);
    }

    private static void collectPromotable(Region region, IrPack pack, Set<ScoreSlot> out) {
        for (IrOp op : region.ops()) {
            switch (op) {
                case IrOp.ScoreOp s -> {
                    considerSlot(s.dst(), pack, out);
                    if (s.rhs() instanceof ScoreOperand.SlotRef sr) {
                        considerSlot(sr.slot(), pack, out);
                    }
                }
                case IrOp.GuardScope g -> {
                    collectFromCond(g.cond(), pack, out);
                    collectPromotable(g.thenBody(), pack, out);
                    collectPromotable(g.elseBody(), pack, out);
                }
                case IrOp.StoreScope s -> {
                    if (s.target() instanceof StoreTarget.ScoreTarget st) {
                        considerSlot(st.slot(), pack, out);
                    }
                    collectPromotable(s.body(), pack, out);
                }
                case IrOp.CtxScope c -> collectPromotable(c.body(), pack, out);
                case IrOp.ForkScope f -> collectPromotable(f.body(), pack, out);
                case IrOp.TailLoop t -> {
                    collectFromCond(t.continueCond(), pack, out);
                    collectPromotable(t.body(), pack, out);
                }
                case IrOp.ScoreSwitch sw -> {
                    considerSlot(sw.slot(), pack, out);
                    for (IrOp.SwitchCase sc : sw.cases()) collectPromotable(sc.body(), pack, out);
                    collectPromotable(sw.defaultBody(), pack, out);
                }
                case IrOp.EntityFieldWrite w -> collectFromValueExpr(w.value(), pack, out);
                case IrOp.EntityFieldBatchWrite bw -> {
                    for (FieldWriteEntry e : bw.writes()) collectFromValueExpr(e.value(), pack, out);
                }
                case IrOp.ReturnOp r -> {
                    if (r.value() != null) collectFromValueExpr(r.value(), pack, out);
                    if (r.isRunWrapper()) collectPromotable(r.runBody(), pack, out);
                }
                case IrOp.CallParamMacro cm -> {
                    for (ValueExpr v : cm.boundArgs().values()) collectFromValueExpr(v, pack, out);
                }
                default -> {}
            }
        }
    }

    private static void collectFromCond(CondExpr cond, IrPack pack, Set<ScoreSlot> out) {
        switch (cond) {
            case CondExpr.ScoreMatches sm -> considerSlot(sm.slot(), pack, out);
            case CondExpr.ScoreCompare sc -> {
                considerSlot(sc.lhs(), pack, out);
                considerSlot(sc.rhs(), pack, out);
            }
            case CondExpr.Not n -> collectFromCond(n.inner(), pack, out);
            case CondExpr.And a -> a.terms().forEach(t -> collectFromCond(t, pack, out));
            case CondExpr.Or o -> o.terms().forEach(t -> collectFromCond(t, pack, out));
            default -> {}
        }
    }

    private static void collectFromValueExpr(ValueExpr expr, IrPack pack, Set<ScoreSlot> out) {
        if (expr instanceof ValueExpr.ScoreVal sv) {
            considerSlot(sv.slot(), pack, out);
        } else if (expr instanceof ValueExpr.MacroVec3 mv) {
            collectFromValueExpr(mv.x(), pack, out);
            collectFromValueExpr(mv.y(), pack, out);
            collectFromValueExpr(mv.z(), pack, out);
        }
    }

    private static void considerSlot(ScoreSlot slot, IrPack pack, Set<ScoreSlot> out) {
        if (slot.isPromotableNamedDummy() && pack.isDummyObjective(slot.objective())) {
            out.add(slot);
        }
    }

    private static Region optimizeRegion(Region region, IrPack pack, boolean insideStore) {
        Map<ScoreSlot, Integer> consts = new HashMap<>();
        Map<ScoreSlot, Integer> lastPureWriteIdx = new HashMap<>();
        List<IrOp> out = new ArrayList<>(region.ops().size());

        for (IrOp op : region.ops()) {
            if (op instanceof IrOp.ScoreOp s && s.dst().isPromotableNamedDummy() && pack.isDummyObjective(s.dst().objective())) {
                ScoreSlot dst = s.dst();
                // Resolve RHS if known constant
                ScoreOperand rhs = s.rhs();
                Integer rhsConst = null;
                if (rhs instanceof ScoreOperand.ConstInt ci) {
                    rhsConst = ci.value();
                } else if (rhs instanceof ScoreOperand.SlotRef sr) {
                    // Reading sr.slot() observes any prior write to sr.slot()
                    lastPureWriteIdx.remove(sr.slot());
                    rhsConst = consts.get(sr.slot());
                }

                Integer dstConst = consts.get(dst);
                IrOp.ScoreOp rewritten = s;

                switch (s.op()) {
                    case SET -> {
                        if (rhsConst != null) {
                            killPreviousDeadWrite(out, lastPureWriteIdx, dst, insideStore);
                            consts.put(dst, rhsConst);
                            rewritten = new IrOp.ScoreOp(dst, ScoreArithKind.SET, new ScoreOperand.ConstInt(rhsConst), s.sourceLine());
                            if (!insideStore) lastPureWriteIdx.put(dst, out.size());
                        } else {
                            consts.remove(dst);
                            lastPureWriteIdx.remove(dst);
                        }
                    }
                    case ASSIGN -> {
                        if (rhsConst != null) {
                            killPreviousDeadWrite(out, lastPureWriteIdx, dst, insideStore);
                            consts.put(dst, rhsConst);
                            rewritten = new IrOp.ScoreOp(dst, ScoreArithKind.SET, new ScoreOperand.ConstInt(rhsConst), s.sourceLine());
                            if (!insideStore) lastPureWriteIdx.put(dst, out.size());
                        } else {
                            consts.remove(dst);
                            lastPureWriteIdx.remove(dst);
                        }
                    }
                    case ADD -> {
                        if (dstConst != null && rhsConst != null) {
                            int folded = dstConst + rhsConst;
                            killPreviousDeadWrite(out, lastPureWriteIdx, dst, insideStore);
                            consts.put(dst, folded);
                            rewritten = new IrOp.ScoreOp(dst, ScoreArithKind.SET, new ScoreOperand.ConstInt(folded), s.sourceLine());
                            if (!insideStore) lastPureWriteIdx.put(dst, out.size());
                        } else if (rhsConst != null && rhs instanceof ScoreOperand.SlotRef) {
                            consts.remove(dst);
                            lastPureWriteIdx.remove(dst);
                            rewritten = new IrOp.ScoreOp(dst, ScoreArithKind.ADD, new ScoreOperand.ConstInt(rhsConst), s.sourceLine());
                        } else {
                            consts.remove(dst);
                            lastPureWriteIdx.remove(dst);
                        }
                    }
                    case SUB -> {
                        if (dstConst != null && rhsConst != null) {
                            int folded = dstConst - rhsConst;
                            killPreviousDeadWrite(out, lastPureWriteIdx, dst, insideStore);
                            consts.put(dst, folded);
                            rewritten = new IrOp.ScoreOp(dst, ScoreArithKind.SET, new ScoreOperand.ConstInt(folded), s.sourceLine());
                            if (!insideStore) lastPureWriteIdx.put(dst, out.size());
                        } else if (rhsConst != null && rhs instanceof ScoreOperand.SlotRef) {
                            consts.remove(dst);
                            lastPureWriteIdx.remove(dst);
                            rewritten = new IrOp.ScoreOp(dst, ScoreArithKind.SUB, new ScoreOperand.ConstInt(rhsConst), s.sourceLine());
                        } else {
                            consts.remove(dst);
                            lastPureWriteIdx.remove(dst);
                        }
                    }
                    case MUL -> {
                        if (dstConst != null && rhsConst != null) {
                            int folded = dstConst * rhsConst;
                            killPreviousDeadWrite(out, lastPureWriteIdx, dst, insideStore);
                            consts.put(dst, folded);
                            rewritten = new IrOp.ScoreOp(dst, ScoreArithKind.SET, new ScoreOperand.ConstInt(folded), s.sourceLine());
                            if (!insideStore) lastPureWriteIdx.put(dst, out.size());
                        } else {
                            consts.remove(dst);
                            lastPureWriteIdx.remove(dst);
                        }
                    }
                    case DIV -> {
                        if (dstConst != null && rhsConst != null && rhsConst != 0) {
                            int folded = Math.floorDiv(dstConst, rhsConst);
                            killPreviousDeadWrite(out, lastPureWriteIdx, dst, insideStore);
                            consts.put(dst, folded);
                            rewritten = new IrOp.ScoreOp(dst, ScoreArithKind.SET, new ScoreOperand.ConstInt(folded), s.sourceLine());
                            if (!insideStore) lastPureWriteIdx.put(dst, out.size());
                        } else {
                            consts.remove(dst);
                            lastPureWriteIdx.remove(dst);
                        }
                    }
                    case MOD -> {
                        if (dstConst != null && rhsConst != null && rhsConst != 0) {
                            int folded = Math.floorMod(dstConst, rhsConst);
                            killPreviousDeadWrite(out, lastPureWriteIdx, dst, insideStore);
                            consts.put(dst, folded);
                            rewritten = new IrOp.ScoreOp(dst, ScoreArithKind.SET, new ScoreOperand.ConstInt(folded), s.sourceLine());
                            if (!insideStore) lastPureWriteIdx.put(dst, out.size());
                        } else {
                            consts.remove(dst);
                            lastPureWriteIdx.remove(dst);
                        }
                    }
                    case MIN -> {
                        if (dstConst != null && rhsConst != null) {
                            int folded = Math.min(dstConst, rhsConst);
                            killPreviousDeadWrite(out, lastPureWriteIdx, dst, insideStore);
                            consts.put(dst, folded);
                            rewritten = new IrOp.ScoreOp(dst, ScoreArithKind.SET, new ScoreOperand.ConstInt(folded), s.sourceLine());
                            if (!insideStore) lastPureWriteIdx.put(dst, out.size());
                        } else {
                            consts.remove(dst);
                            lastPureWriteIdx.remove(dst);
                        }
                    }
                    case MAX -> {
                        if (dstConst != null && rhsConst != null) {
                            int folded = Math.max(dstConst, rhsConst);
                            killPreviousDeadWrite(out, lastPureWriteIdx, dst, insideStore);
                            consts.put(dst, folded);
                            rewritten = new IrOp.ScoreOp(dst, ScoreArithKind.SET, new ScoreOperand.ConstInt(folded), s.sourceLine());
                            if (!insideStore) lastPureWriteIdx.put(dst, out.size());
                        } else {
                            consts.remove(dst);
                            lastPureWriteIdx.remove(dst);
                        }
                    }
                    case GET, ENABLE -> {
                        lastPureWriteIdx.remove(dst);
                    }
                    case RESET -> {
                        consts.remove(dst);
                        lastPureWriteIdx.remove(dst);
                    }
                    case SWAP -> {
                        consts.remove(dst);
                        lastPureWriteIdx.remove(dst);
                        if (rhs instanceof ScoreOperand.SlotRef sr) {
                            consts.remove(sr.slot());
                            lastPureWriteIdx.remove(sr.slot());
                        }
                    }
                }
                out.add(rewritten);
                continue;
            }

            // Non-mutating VisualAudioCmd does NOT invalidate local scoreboard constant tracking!
            if (op instanceof IrOp.VisualAudioCmd) {
                out.add(op);
                continue;
            }
            // Any non-local or barrier instruction invalidates local constant/dead-store tracking
            consts.clear();
            lastPureWriteIdx.clear();
            out.add(recurseChild(op, pack, insideStore));
        }

        // Remove tombstoned (null) dead stores
        List<IrOp> compacted = new ArrayList<>(out.size());
        for (IrOp op : out) {
            if (op != null) compacted.add(op);
        }
        return new Region(compacted);
    }

    private static void killPreviousDeadWrite(List<IrOp> out, Map<ScoreSlot, Integer> lastPureWriteIdx, ScoreSlot slot, boolean insideStore) {
        if (insideStore) return;
        Integer prev = lastPureWriteIdx.remove(slot);
        if (prev != null && prev >= 0 && prev < out.size()) {
            out.set(prev, null);
        }
    }

    private static IrOp recurseChild(IrOp op, IrPack pack, boolean insideStore) {
        return switch (op) {
            case IrOp.CtxScope c -> new IrOp.CtxScope(c.delta(), optimizeRegion(c.body(), pack, insideStore), c.sourceLine());
            case IrOp.ForkScope f -> new IrOp.ForkScope(f.selector(), f.atEntity(), f.snapshotRequired(), f.onRelation(), optimizeRegion(f.body(), pack, insideStore), f.sourceLine());
            case IrOp.GuardScope g -> new IrOp.GuardScope(g.cond(), g.negated(), optimizeRegion(g.thenBody(), pack, insideStore), optimizeRegion(g.elseBody(), pack, insideStore), g.sourceLine());
            case IrOp.StoreScope s -> new IrOp.StoreScope(s.mode(), s.target(), optimizeRegion(s.body(), pack, true), s.sourceLine());
            case IrOp.TailLoop t -> new IrOp.TailLoop(t.continueCond(), t.stepDelta(), t.blockQuotaWeight(), optimizeRegion(t.body(), pack, false), t.propagateReturn(), t.sourceLine());
            case IrOp.ScoreSwitch sw -> new IrOp.ScoreSwitch(
                    sw.slot(),
                    sw.cases().stream().map(c -> new IrOp.SwitchCase(c.key(), optimizeRegion(c.body(), pack, insideStore))).toList(),
                    optimizeRegion(sw.defaultBody(), pack, insideStore),
                    sw.sourceLine());
            case IrOp.ReturnOp r -> r.isRunWrapper()
                    ? new IrOp.ReturnOp(r.value(), r.isFail(), true, optimizeRegion(r.runBody(), pack, true), r.sourceLine())
                    : r;
            default -> op;
        };
    }
}
