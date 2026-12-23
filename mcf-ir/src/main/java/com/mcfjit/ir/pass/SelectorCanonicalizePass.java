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
 * Canonicalizes Minecraft selector guards so generic downstream passes ({@link SwitchFormationPass},
 * {@link Mem2RegAndDsePass}) trigger uniformly:
 * <ul>
 *   <li>Rewrites {@code If(ENTITY_COUNT(@s[scores={obj=N}]))} &rarr; {@code If(ScoreMatches(@s, obj, N))}</li>
 *   <li>Rewrites {@code Intrinsic(ENTITY_TELEPORT, @s[scores={obj=N}], ...)} &rarr; guarded {@code tp @s ...}</li>
 *   <li>Eliminates redundant {@code ForEachEntity(@s, ...)} inside scopes where executor is known non-null</li>
 * </ul>
 */
public final class SelectorCanonicalizePass implements IrPass {

    private final boolean strictQuota;

    public SelectorCanonicalizePass() {
        this(false);
    }

    public SelectorCanonicalizePass(boolean strictQuota) {
        this.strictQuota = strictQuota;
    }

    @Override
    public String name() {
        return "SelectorCanonicalize";
    }

    @Override
    public IrPack run(IrPack pack) {
        return runOnFunction(pack, null, null);
    }

    @Override
    public IrPack runOnFunction(IrPack pack, ResourceId targetId, AnalysisManager analyses) {
        if (targetId != null) {
            IrFunction fn = pack.function(targetId);
            if (fn == null || fn.kind() == FunctionKind.DYNAMIC_MACRO) return pack;
            Region transformed = transformRegion(fn.body(), false, false, strictQuota, pack);
            if (transformed.equals(fn.body())) return pack;
            Map<ResourceId, IrFunction> out = new LinkedHashMap<>(pack.functions());
            out.put(targetId, fn.withBody(transformed));
            return pack.withFunctions(out);
        }
        Map<ResourceId, IrFunction> out = new LinkedHashMap<>();
        boolean anyChanged = false;
        for (var e : pack.functions().entrySet()) {
            IrFunction fn = e.getValue();
            if (fn.kind() == FunctionKind.DYNAMIC_MACRO) {
                out.put(e.getKey(), fn);
                continue;
            }
            Region transformed = transformRegion(fn.body(), false, false, strictQuota, pack);
            if (!transformed.equals(fn.body())) {
                anyChanged = true;
                out.put(e.getKey(), fn.withBody(transformed));
            } else {
                out.put(e.getKey(), fn);
            }
        }
        return anyChanged ? pack.withFunctions(out) : pack;
    }

    private static Region transformRegion(
            Region region,
            boolean executorKnownPresent,
            boolean insideCapture,
            boolean strictQuota,
            IrPack pack
    ) {
        return transformRegion(region, executorKnownPresent, -1, insideCapture, strictQuota, pack);
    }

    private static Region transformRegion(
            Region region,
            boolean executorKnownPresent,
            int knownNonNullElemLocal,
            boolean insideCapture,
            boolean strictQuota,
            IrPack pack
    ) {
        List<IrOp> out = new ArrayList<>(region.ops().size());
        boolean curExecKnown = executorKnownPresent;
        int curElemLocal = knownNonNullElemLocal;
        for (IrOp op : region.ops()) {
            transformOp(op, curExecKnown, insideCapture, strictQuota, pack, out);
            if (op instanceof IrOp.WriteState ws) {
                if (ws.target().equals(StateLoc.CTX_EXECUTOR)) {
                    if (curElemLocal >= 0 && isSelfExecutorCopy(ws, curElemLocal)) {
                        curExecKnown = true;
                    } else if (!(ws.value() instanceof Expr.Load ld && ld.loc().equals(StateLoc.CTX_EXECUTOR))) {
                        curExecKnown = false;
                    }
                } else if (ws.target() instanceof StateLoc.Local l && l.id() == curElemLocal) {
                    curElemLocal = -1;
                }
            } else if (op instanceof IrOp.Intrinsic intr && intr.dstLocal() == curElemLocal) {
                curElemLocal = -1;
            }
        }
        return new Region(out);
    }

    private static void transformOp(
            IrOp op,
            boolean executorKnownPresent,
            boolean insideCapture,
            boolean strictQuota,
            IrPack pack,
            List<IrOp> out
    ) {
        if (op instanceof IrOp.ForEachEntity f) {
            // Only treat executor as known non-null inside the loop body if:
            //  - outer executor is already known non-null, OR
            //  - the loop itself iterates `@s` (which matches 0 entities when executor == null), OR
            //  - the body unconditionally binds CTX_EXECUTOR = Load(elemLocal) before any other op.
            // Multi-entity `at @e` / `positioned as @e` / `rotated as @e` / `facing entity @e` do NOT bind `@s`!
            boolean bodyExecutorKnownPresent = executorKnownPresent
                    || (f.relation() == null && f.selector().isSelfOnly())
                    || bodyUnconditionallyBindsExecutor(f.body(), f.elemLocal());
            Region body = transformRegion(f.body(), bodyExecutorKnownPresent, f.elemLocal(), insideCapture, strictQuota, pack);
            // Redundant `as @s` inside a scope where executor is already guaranteed non-null.
            // Preserve Ctx isolation & entity identity: only eliminate when body writes no StateLoc.Ctx
            // other than the self-assignment `CTX_EXECUTOR = Load(elemLocal)`, never redefines elemLocal,
            // and never captures elemLocal inside a nested ForEachEntity.
            if (f.relation() == null && f.selector().isSelfOnly() && executorKnownPresent
                    && canInlineSelfForEach(body, f.elemLocal())) {
                Region inlined = replaceLocalWithCtxExecutor(body, f.elemLocal());
                out.addAll(inlined.ops());
                return;
            }
            out.add(new IrOp.ForEachEntity(f.selector(), f.relation(), f.elemLocal(), body, f.sourceLine()));
        } else if (op instanceof IrOp.CaptureResult cr) {
            Region body = transformRegion(cr.body(), executorKnownPresent, true, strictQuota, pack);
            out.add(new IrOp.CaptureResult(cr.mode(), cr.sink(), cr.numericType(), cr.scale(), body, cr.sourceLine()));
        } else if (op instanceof IrOp.Return r) {
            Region runR = r.isRunWrapper()
                    ? transformRegion(r.runBody(), executorKnownPresent, true, strictQuota, pack)
                    : Region.EMPTY;
            out.add(new IrOp.Return(r.value(), r.isFail(), r.isRunWrapper(), runR, r.sourceLine()));
        } else if (op instanceof IrOp.If g) {
            boolean wasNonTerminal = !g.thenBody().isEmpty() || !g.elseBody().isEmpty();
            Region thenR = transformRegion(g.thenBody(), executorKnownPresent, insideCapture, strictQuota, pack);
            Region elseR = transformRegion(g.elseBody(), executorKnownPresent, insideCapture, strictQuota, pack);
            if (insideCapture && wasNonTerminal && thenR.isEmpty() && elseR.isEmpty()) {
                // Never collapse a non-terminal IrOp.If into a terminal execute-if guard (EMPTY/EMPTY)
                // inside CaptureResult / Return.runBody!
                thenR = g.thenBody();
                elseR = g.elseBody();
            }
            Expr cond = g.cond();
            boolean negated = false;
            if (cond instanceof Expr.Unary u && u.op() == Expr.UnaryOp.NOT) {
                negated = true;
                cond = u.operand();
            }
            if (cond instanceof Expr.Query q && q.desc().equals(OpRegistry.ENTITY_COUNT)
                    && q.args().size() == 1 && q.args().get(0) instanceof Expr.Const c
                    && c.value() instanceof SelectorPlan sel
                    && sel.base() == SelectorPlan.SelectorBase.SELF
                    && !sel.scoreFilters().isEmpty()) {
                if (sel.isSelfWithScoreFiltersOnly() && sel.scoreFilters().size() == 1) {
                    var entry = sel.scoreFilters().entrySet().iterator().next();
                    ScoreSlot slot = new ScoreSlot(ScoreHolder.SELF, entry.getKey(), pack.isDummyObjective(entry.getKey()));
                    Expr scoreCond = Expr.scoreMatches(slot, entry.getValue());
                    out.add(new IrOp.If(negated ? Expr.not(scoreCond) : scoreCond, thenR, elseR, g.countsQuota(), g.sourceLine()));
                    return;
                }
                if (!negated && elseR.isEmpty() && !thenR.isEmpty()) {
                    Map.Entry<String, ScoreRange> chosen = null;
                    for (var entry : sel.scoreFilters().entrySet()) {
                        if (entry.getValue().min() != null && entry.getValue().min().equals(entry.getValue().max())) {
                            chosen = entry;
                            break;
                        }
                    }
                    if (chosen == null) chosen = sel.scoreFilters().entrySet().iterator().next();
                    ScoreSlot slot = new ScoreSlot(ScoreHolder.SELF, chosen.getKey(), pack.isDummyObjective(chosen.getKey()));
                    SelectorPlan rem = sel.withoutScoreFilter(chosen.getKey());
                    Region innerBody = rem.isSelfOnly()
                            ? thenR
                            : Region.of(new IrOp.If(
                                    new Expr.Query(OpRegistry.ENTITY_COUNT, List.of(Expr.Const.ofObj(rem))),
                                    thenR, Region.EMPTY, false, g.sourceLine()));
                    out.add(new IrOp.If(Expr.scoreMatches(slot, chosen.getValue()), innerBody, Region.EMPTY, g.countsQuota(), g.sourceLine()));
                    return;
                }
            }
            out.add(new IrOp.If(g.cond(), thenR, elseR, g.countsQuota(), g.sourceLine()));
        } else if (op instanceof IrOp.Intrinsic intr) {
            // Lift `tp @s[scores={obj=N}] ...` -> `If(ScoreMatches(@s, obj, N), [tp @s ...])` for SwitchFormationPass!
            // Skip inside CaptureResult / Return.runBody so execute store observes failure result (0), and set
            // countsQuota=false on the outer synthetic If so inner ENTITY_TELEPORT does not double-count quota!
            // Under strictQuota, `tp @s[scores={obj=N}]` MUST still consume 1 command quota even when
            // the score guard does not match; lifting into `If(countsQuota=false, [tp @s])` would skip quota!
            if (!strictQuota
                    && !insideCapture
                    && intr.desc().equals(OpRegistry.ENTITY_TELEPORT)
                    && !intr.args().isEmpty()
                    && intr.args().get(0) instanceof Expr.Const c
                    && c.value() instanceof EntityRef.SingleSelector ss
                    && ss.selector().isSelfWithScoreFiltersOnly()
                    && ss.selector().scoreFilters().size() == 1) {
                var entry = ss.selector().scoreFilters().entrySet().iterator().next();
                ScoreSlot slot = new ScoreSlot(ScoreHolder.SELF, entry.getKey(), pack.isDummyObjective(entry.getKey()));
                List<Expr> newArgs = new ArrayList<>(intr.args());
                newArgs.set(0, Expr.Const.ofObj(EntityRef.SELF));
                IrOp innerTp = new IrOp.Intrinsic(OpRegistry.ENTITY_TELEPORT, newArgs, intr.dstLocal(), intr.sourceLine());
                out.add(new IrOp.If(Expr.scoreMatches(slot, entry.getValue()), Region.of(innerTp), Region.EMPTY, false, intr.sourceLine()));
                return;
            }
            out.add(intr);
        } else {
            out.add(op.mapRegions(r -> transformRegion(r, executorKnownPresent, insideCapture, strictQuota, pack)));
        }
    }

    private static boolean canInlineSelfForEach(Region body, int elemLocal) {
        for (IrOp op : body.ops()) {
            if (op instanceof IrOp.WriteState ws) {
                if (ws.target() instanceof StateLoc.Ctx) {
                    if (!isSelfExecutorCopy(ws, elemLocal)) {
                        return false;
                    }
                } else if (ws.target() instanceof StateLoc.Local l && l.id() == elemLocal) {
                    return false;
                }
            } else if (op instanceof IrOp.Intrinsic intr && intr.dstLocal() == elemLocal) {
                return false;
            } else if (op instanceof IrOp.ForEachEntity nested) {
                if (nested.elemLocal() != elemLocal) {
                    Set<Integer> nestedUsed = new HashSet<>();
                    IrTraversal.collectUsedLocals(nested.body(), nestedUsed);
                    if (nestedUsed.contains(elemLocal)) {
                        return false;
                    }
                }
            } else {
                for (Region child : op.childRegions()) {
                    if (!canInlineSelfForEach(child, elemLocal)) {
                        return false;
                    }
                }
            }
        }
        return true;
    }

    private static boolean bodyUnconditionallyBindsExecutor(Region body, int elemLocal) {
        for (IrOp op : body.ops()) {
            if (op instanceof IrOp.WriteState ws) {
                if (ws.target().equals(StateLoc.CTX_EXECUTOR)) {
                    return isSelfExecutorCopy(ws, elemLocal);
                }
                if (ws.target() instanceof StateLoc.Local l && l.id() == elemLocal) {
                    return false;
                }
                if (!(ws.target() instanceof StateLoc.Ctx || ws.target() instanceof StateLoc.Local)) {
                    return false;
                }
                continue;
            }
            return false;
        }
        return false;
    }

    private static boolean isSelfExecutorCopy(IrOp.WriteState ws, int elemLocal) {
        return ws.target().equals(StateLoc.CTX_EXECUTOR)
                && ws.value() instanceof Expr.Load ld
                && ld.loc() instanceof StateLoc.Local l
                && l.id() == elemLocal;
    }

    private static Region replaceLocalWithCtxExecutor(Region region, int elemLocal) {
        Region stripped = stripSelfExecutorCopies(region, elemLocal);
        return IrTraversal.replaceEntityLocalWithSelf(stripped, elemLocal);
    }

    private static Region stripSelfExecutorCopies(Region region, int elemLocal) {
        List<IrOp> out = new ArrayList<>(region.ops().size());
        for (IrOp op : region.ops()) {
            if (op instanceof IrOp.WriteState ws && isSelfExecutorCopy(ws, elemLocal)) {
                continue; // self-assignment `Ctx.EXECUTOR = Ctx.EXECUTOR`
            }
            if (op instanceof IrOp.ForEachEntity f && f.elemLocal() == elemLocal) {
                out.add(f);
                continue;
            }
            out.add(op.mapRegions(r -> stripSelfExecutorCopies(r, elemLocal)));
        }
        return new Region(out);
    }
}
