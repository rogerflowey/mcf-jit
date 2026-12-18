package com.mcfjit.ir.pass;

import com.mcfjit.ir.analysis.ContextLivenessAnalysis;
import com.mcfjit.ir.analysis.EffectAnalyzer;
import com.mcfjit.ir.analysis.EffectSummary;
import com.mcfjit.ir.analysis.SelectorAliasAnalysis;
import com.mcfjit.ir.model.*;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Canonicalizes execution contexts:
 * <ul>
 *   <li>Fuses {@code execute as @e[...] at @s} into {@code ForkScope(..., atEntity=true)}</li>
 *   <li>Eliminates redundant {@code as @s} (inside known-entity scopes), {@code positioned ~0 ~0 ~0}, and {@code rotated ~0 ~0}</li>
 *   <li>Merges adjacent composable {@link IrOp.CtxScope} deltas</li>
 *   <li>Prunes dead context writes using 5D {@link ContextLivenessAnalysis}</li>
 *   <li>Tightens {@link IrOp.ForkScope#snapshotRequired()} via {@link SelectorAliasAnalysis}</li>
 * </ul>
 */
public final class ContextCanonicalizePass implements IrPass {

    private final boolean enableSnapshotElimination;

    public ContextCanonicalizePass() {
        this(true);
    }

    public ContextCanonicalizePass(boolean enableSnapshotElimination) {
        this.enableSnapshotElimination = enableSnapshotElimination;
    }

    @Override
    public String name() {
        return "ContextCanonicalize";
    }

    @Override
    public IrPack run(IrPack pack) {
        EffectAnalyzer effects = new EffectAnalyzer(pack);
        ContextLivenessAnalysis liveness = new ContextLivenessAnalysis(pack, effects);

        Map<ResourceId, IrFunction> out = new LinkedHashMap<>();
        for (var e : pack.functions().entrySet()) {
            IrFunction fn = e.getValue();
            if (fn.kind() == FunctionKind.DYNAMIC_MACRO) {
                out.put(e.getKey(), fn);
                continue;
            }
            out.put(e.getKey(), fn.withBody(transformRegion(fn.body(), false, pack, effects, liveness)));
        }
        return pack.withFunctions(out);
    }

    private Region transformRegion(Region region, boolean executorKnownPresent, IrPack pack, EffectAnalyzer effects, ContextLivenessAnalysis liveness) {
        List<IrOp> out = new ArrayList<>(region.ops().size());
        for (IrOp op : region.ops()) {
            transformOp(op, executorKnownPresent, pack, effects, liveness, out);
        }
        return new Region(out);
    }

    private void transformOp(
            IrOp op,
            boolean executorKnownPresent,
            IrPack pack,
            EffectAnalyzer effects,
            ContextLivenessAnalysis liveness,
            List<IrOp> out
    ) {
        switch (op) {
            case IrOp.ForkScope f -> {
                Region body = transformRegion(f.body(), true, pack, effects, liveness);
                boolean atEntity = f.atEntity();

                // Redundant `as @s` inside a scope where executor is already guaranteed non-null (not for `execute on`)
                if (f.onRelation() == null && !atEntity && f.selector().isSelfOnly() && executorKnownPresent) {
                    out.addAll(body.ops());
                    return;
                }

                // Merge `as @e[...] + at @s` (or `on <rel> + at @s`) -> ForkScope(..., atEntity=true)
                if (!atEntity && body.ops().size() == 1 && body.ops().get(0) instanceof IrOp.CtxScope cs && cs.delta().isOnlyAtSelf()) {
                    atEntity = true;
                    body = cs.body();
                }

                // Tighten snapshotRequired via SelectorAliasAnalysis
                boolean snap = f.snapshotRequired();
                if (enableSnapshotElimination) {
                    EffectSummary bodyEff = effects.analyzeRegion(body);
                    snap = SelectorAliasAnalysis.requiresSnapshot(f.selector(), f.onRelation(), bodyEff);
                }
                out.add(new IrOp.ForkScope(f.selector(), atEntity, snap, f.onRelation(), body, f.sourceLine()));
            }
            case IrOp.CtxScope c -> {
                Region body = transformRegion(c.body(), executorKnownPresent, pack, effects, liveness);
                CtxDelta delta = pruneDeadDelta(c.delta(), liveness.liveInRegion(body));

                // Compose nested CtxScopes if safe
                while (!delta.isNoOp() && body.ops().size() == 1 && body.ops().get(0) instanceof IrOp.CtxScope inner) {
                    CtxDelta composed = delta.tryCompose(inner.delta());
                    if (composed == null) break;
                    delta = pruneDeadDelta(composed, liveness.liveInRegion(inner.body()));
                    body = inner.body();
                }

                if (delta.isNoOp()) {
                    out.addAll(body.ops());
                } else {
                    out.add(new IrOp.CtxScope(delta, body, c.sourceLine()));
                }
            }
            case IrOp.GuardScope g -> {
                Region thenR = transformRegion(g.thenBody(), executorKnownPresent, pack, effects, liveness);
                Region elseR = transformRegion(g.elseBody(), executorKnownPresent, pack, effects, liveness);
                // Rewrite @s[scores={obj=N}] -> ScoreMatches(@s obj N) so ScoreSwitchPass catches BOTH forms!
                if (g.cond() instanceof CondExpr.EntityExists ee && ee.selector().base() == SelectorPlan.SelectorBase.SELF
                        && !ee.selector().scoreFilters().isEmpty()) {
                    SelectorPlan sel = ee.selector();
                    if (sel.isSelfWithScoreFiltersOnly() && sel.scoreFilters().size() == 1) {
                        var entry = sel.scoreFilters().entrySet().iterator().next();
                        ScoreSlot slot = new ScoreSlot(ScoreHolder.SELF, entry.getKey(), pack.isDummyObjective(entry.getKey()));
                        out.add(new IrOp.GuardScope(new CondExpr.ScoreMatches(slot, entry.getValue()), g.negated(), thenR, elseR, g.sourceLine()));
                        return;
                    }
                    if (!g.negated() && elseR.isEmpty() && !thenR.isEmpty()) {
                        // Prefer an exact score filter (min == max) to expose it as the outer switch key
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
                                : Region.of(new IrOp.GuardScope(new CondExpr.EntityExists(rem), false, thenR, Region.EMPTY, g.sourceLine()));
                        out.add(new IrOp.GuardScope(new CondExpr.ScoreMatches(slot, chosen.getValue()), false, innerBody, Region.EMPTY, g.sourceLine()));
                        return;
                    }
                }
                out.add(new IrOp.GuardScope(g.cond(), g.negated(), thenR, elseR, g.sourceLine()));
            }
            case IrOp.TeleportOp tp -> {
                // Lift `tp @s[scores={obj=N}] ...` -> `GuardScope(ScoreMatches(@s obj N), [tp @s ...])` for ScoreSwitchPass!
                if (tp.target() instanceof EntityRef.SingleSelector ss
                        && ss.selector().isSelfWithScoreFiltersOnly()
                        && ss.selector().scoreFilters().size() == 1) {
                    var entry = ss.selector().scoreFilters().entrySet().iterator().next();
                    ScoreSlot slot = new ScoreSlot(ScoreHolder.SELF, entry.getKey(), pack.isDummyObjective(entry.getKey()));
                    IrOp innerTp = new IrOp.TeleportOp(EntityRef.SELF, tp.pos(), tp.rot(), tp.sourceLine());
                    out.add(new IrOp.GuardScope(new CondExpr.ScoreMatches(slot, entry.getValue()), false, Region.of(innerTp), Region.EMPTY, tp.sourceLine()));
                    return;
                }
                out.add(tp);
            }
            case IrOp.StoreScope s -> out.add(new IrOp.StoreScope(
                    s.mode(), s.target(),
                    transformRegion(s.body(), executorKnownPresent, pack, effects, liveness),
                    s.sourceLine()));
            case IrOp.TailLoop t -> out.add(new IrOp.TailLoop(
                    t.continueCond(), t.stepDelta(), t.blockQuotaWeight(),
                    transformRegion(t.body(), executorKnownPresent, pack, effects, liveness),
                    t.propagateReturn(),
                    t.sourceLine()));
            case IrOp.ScoreSwitch sw -> out.add(new IrOp.ScoreSwitch(
                    sw.slot(),
                    sw.cases().stream().map(c -> new IrOp.SwitchCase(c.key(), transformRegion(c.body(), executorKnownPresent, pack, effects, liveness))).toList(),
                    transformRegion(sw.defaultBody(), executorKnownPresent, pack, effects, liveness),
                    sw.sourceLine()));
            case IrOp.ReturnOp r -> out.add(r.isRunWrapper()
                    ? new IrOp.ReturnOp(r.value(), r.isFail(), true, transformRegion(r.runBody(), executorKnownPresent, pack, effects, liveness), r.sourceLine())
                    : r);
            default -> out.add(op);
        }
    }

    private static CtxDelta pruneDeadDelta(CtxDelta d, int bodyLiveIn) {
        CoordExpr pos = d.positioned();
        if (pos != null && (pos.isZeroRelative() || (bodyLiveIn & CtxDelta.CTX_POS) == 0)) {
            pos = null;
        }
        EntityRef posAs = (d.positionedAs() != null && (bodyLiveIn & CtxDelta.CTX_POS) != 0) ? d.positionedAs() : null;
        RotExpr rot = d.rotated();
        if (rot != null && (rot.isZeroRelative() || (bodyLiveIn & CtxDelta.CTX_ROT) == 0)) {
            rot = null;
        }
        EntityRef rotAs = (d.rotatedAs() != null && (bodyLiveIn & CtxDelta.CTX_ROT) != 0) ? d.rotatedAs() : null;
        CtxDelta.AnchorKind anchor = (d.anchored() != null && (bodyLiveIn & CtxDelta.CTX_ANCHOR) != 0) ? d.anchored() : null;
        int align = (bodyLiveIn & CtxDelta.CTX_POS) != 0 ? d.alignMask() : 0;
        ResourceId dim = (d.dimension() != null && (bodyLiveIn & CtxDelta.CTX_DIM) != 0) ? d.dimension() : null;
        EntityRef exec = d.executorOverride();
        EntityRef at = d.atEntity();
        if (at != null && (bodyLiveIn & (CtxDelta.CTX_POS | CtxDelta.CTX_ROT | CtxDelta.CTX_DIM)) == 0) {
            at = null;
        }
        return new CtxDelta(pos, posAs, rot, rotAs, anchor, align, dim, exec, at);
    }
}
