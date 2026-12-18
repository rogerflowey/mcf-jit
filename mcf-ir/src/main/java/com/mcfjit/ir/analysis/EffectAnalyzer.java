package com.mcfjit.ir.analysis;

import com.mcfjit.ir.model.*;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Computes interprocedural fixed-point {@link EffectSummary} across an {@link IrPack}
 * as well as local summaries for individual {@link IrOp}, {@link Region}, {@link CondExpr}, and {@link ValueExpr}.
 */
public final class EffectAnalyzer {

    private final IrPack pack;
    private final Map<ResourceId, EffectSummary> fnEffects;

    public EffectAnalyzer(IrPack pack) {
        this.pack = pack;
        this.fnEffects = computeFixedPoint(pack);
    }

    public EffectSummary functionEffect(ResourceId id) {
        return fnEffects.getOrDefault(id, EffectSummary.OPAQUE_BARRIER);
    }

    public Map<ResourceId, EffectSummary> allFunctionEffects() {
        return Collections.unmodifiableMap(fnEffects);
    }

    public EffectSummary analyzeRegion(Region region) {
        EffectSummary acc = EffectSummary.PURE;
        for (IrOp op : region.ops()) {
            acc = acc.merge(analyzeOp(op, fnEffects));
        }
        return acc;
    }

    public EffectSummary analyzeOp(IrOp op) {
        return analyzeOp(op, fnEffects);
    }

    public EffectSummary analyzeCond(CondExpr cond) {
        return analyzeCond(cond, pack);
    }

    private static Map<ResourceId, EffectSummary> computeFixedPoint(IrPack pack) {
        Map<ResourceId, EffectSummary> map = new LinkedHashMap<>();
        for (ResourceId id : pack.functions().keySet()) {
            map.put(id, EffectSummary.PURE);
        }
        boolean changed = true;
        int iter = 0;
        while (changed && iter++ < 64) {
            changed = false;
            for (var e : pack.functions().entrySet()) {
                IrFunction fn = e.getValue();
                EffectSummary next;
                if (fn.kind() == FunctionKind.DYNAMIC_MACRO) {
                    next = EffectSummary.OPAQUE_BARRIER;
                } else {
                    EffectSummary raw = analyzeRegionStatic(fn.body(), map, pack);
                    // Function return does not leak mayReturn into caller!
                    next = new EffectSummary(
                            raw.ctxReadMask(), raw.ctxWriteMask(),
                            raw.scores(), raw.storage(), raw.entities(),
                            raw.readsBlocks(), raw.writesBlocks(),
                            raw.opaqueWorldBarrier(), false
                    );
                }
                EffectSummary prev = map.get(e.getKey());
                if (!next.equals(prev)) {
                    map.put(e.getKey(), next);
                    changed = true;
                }
            }
        }
        return map;
    }

    private static EffectSummary analyzeRegionStatic(Region region, Map<ResourceId, EffectSummary> fnMap, IrPack pack) {
        EffectSummary acc = EffectSummary.PURE;
        for (IrOp op : region.ops()) {
            acc = acc.merge(analyzeOpStatic(op, fnMap, pack));
        }
        return acc;
    }

    private EffectSummary analyzeOp(IrOp op, Map<ResourceId, EffectSummary> fnMap) {
        return analyzeOpStatic(op, fnMap, this.pack);
    }

    private static EffectSummary analyzeOpStatic(IrOp op, Map<ResourceId, EffectSummary> fnMap, IrPack pack) {
        return switch (op) {
            case IrOp.CtxScope c -> {
                EffectSummary body = analyzeRegionStatic(c.body(), fnMap, pack);
                // CtxScope restores context on exit, so it does NOT leak ctxWriteMask outward,
                // but it reads delta's readCtxMask plus any body reads not overwritten by delta!
                int bodyReadsNotOverwritten = body.ctxReadMask() & ~c.delta().writtenCtxMask();
                int totalCtxRead = c.delta().readCtxMask() | bodyReadsNotOverwritten;
                EffectSummary entityReads = EntityEffect.NONE == entityRefEffect(c.delta().atEntity())
                        ? EffectSummary.PURE
                        : new EffectSummary(0, 0, ScoreEffect.NONE, StorageEffect.NONE, entityRefEffect(c.delta().atEntity()), false, false, false, false);
                yield new EffectSummary(
                        totalCtxRead, 0,
                        body.scores(), body.storage(), body.entities(),
                        body.readsBlocks(), body.writesBlocks(),
                        body.opaqueWorldBarrier(), body.mayReturn()
                ).merge(entityReads);
            }
            case IrOp.ForkScope f -> {
                EffectSummary selEff = f.onRelation() != null
                        ? new EffectSummary(CtxDelta.CTX_EXECUTOR, 0, ScoreEffect.NONE, StorageEffect.NONE,
                                EntityEffect.readFields(-1L, 0L, true), false, false, false, false)
                        : selectorReadEffect(f.selector());
                EffectSummary body = analyzeRegionStatic(f.body(), fnMap, pack);
                int overridden = CtxDelta.CTX_EXECUTOR | (f.atEntity() ? (CtxDelta.CTX_POS | CtxDelta.CTX_ROT | CtxDelta.CTX_DIM) : 0);
                int ctxRead = selEff.ctxReadMask() | (body.ctxReadMask() & ~overridden);
                yield new EffectSummary(
                        ctxRead, 0,
                        selEff.scores().merge(body.scores()),
                        body.storage(),
                        selEff.entities().merge(body.entities()),
                        body.readsBlocks(), body.writesBlocks(),
                        body.opaqueWorldBarrier(), body.mayReturn()
                );
            }
            case IrOp.GuardScope g -> {
                EffectSummary ce = analyzeCond(g.cond(), pack);
                EffectSummary te = analyzeRegionStatic(g.thenBody(), fnMap, pack);
                EffectSummary ee = analyzeRegionStatic(g.elseBody(), fnMap, pack);
                yield ce.merge(te).merge(ee);
            }
            case IrOp.StoreScope s -> {
                EffectSummary body = analyzeRegionStatic(s.body(), fnMap, pack);
                EffectSummary targetEff = storeTargetEffect(s.target());
                yield body.merge(targetEff);
            }
            case IrOp.TailLoop t -> {
                EffectSummary body = analyzeRegionStatic(t.body(), fnMap, pack);
                EffectSummary cond = analyzeCond(t.continueCond(), pack);
                int ctxRead = body.ctxReadMask() | cond.ctxReadMask() | t.stepDelta().readCtxMask();
                int ctxWrite = body.ctxWriteMask() | t.stepDelta().writtenCtxMask();
                yield new EffectSummary(
                        ctxRead, ctxWrite,
                        body.scores().merge(cond.scores()),
                        body.storage().merge(cond.storage()),
                        body.entities().merge(cond.entities()),
                        body.readsBlocks() || cond.readsBlocks(),
                        body.writesBlocks() || cond.writesBlocks(),
                        body.opaqueWorldBarrier() || cond.opaqueWorldBarrier(),
                        body.mayReturn()
                );
            }
            case IrOp.ScoreSwitch sw -> {
                EffectSummary acc = new EffectSummary(
                        scoreHolderCtxRead(sw.slot().holder()), 0,
                        ScoreEffect.readSlot(sw.slot()), StorageEffect.NONE, EntityEffect.NONE,
                        false, false, false, false);
                for (IrOp.SwitchCase sc : sw.cases()) {
                    acc = acc.merge(analyzeRegionStatic(sc.body(), fnMap, pack));
                }
                acc = acc.merge(analyzeRegionStatic(sw.defaultBody(), fnMap, pack));
                yield acc;
            }
            case IrOp.ScoreOp s -> {
                int ctxRead = scoreHolderCtxRead(s.dst().holder());
                ScoreEffect se = ScoreEffect.NONE;
                if (s.op() == ScoreArithKind.GET) {
                    se = se.merge(ScoreEffect.readSlot(s.dst()));
                } else {
                    if (s.op() != ScoreArithKind.SET && s.op() != ScoreArithKind.ASSIGN && s.op() != ScoreArithKind.RESET) {
                        se = se.merge(ScoreEffect.readSlot(s.dst()));
                    }
                    se = se.merge(ScoreEffect.writeSlot(s.dst()));
                }
                if (s.rhs() instanceof ScoreOperand.SlotRef sr) {
                    ctxRead |= scoreHolderCtxRead(sr.slot().holder());
                    se = se.merge(ScoreEffect.readSlot(sr.slot()));
                    if (s.op() == ScoreArithKind.SWAP) {
                        se = se.merge(ScoreEffect.writeSlot(sr.slot()));
                    }
                }
                EntityEffect ee = EntityEffect.NONE;
                if (s.dst().holder() instanceof ScoreHolder.Selected sel) {
                    ee = ee.merge(selectorReadEffect(sel.selector()).entities());
                }
                yield new EffectSummary(ctxRead, 0, se, StorageEffect.NONE, ee, false, false, false, false);
            }
            case IrOp.StorageOp st -> {
                StorageEffect ste = (st.op() == StorageOpKind.GET)
                        ? StorageEffect.read(st.ns(), st.path())
                        : StorageEffect.write(st.ns(), st.path());
                EffectSummary valEff = nbtExprEffect(st.value());
                yield new EffectSummary(0, 0, ScoreEffect.NONE, ste, EntityEffect.NONE, false, false, false, false)
                        .merge(valEff);
            }
            case IrOp.EntityFieldRead r -> {
                int ctxRead = entityRefCtxRead(r.target());
                EntityEffect ee = EntityEffect.readFields(entityRefTypeMask(r.target()), r.field().bitMask(), isNonSelf(r.target()));
                yield new EffectSummary(ctxRead, 0, ScoreEffect.NONE, StorageEffect.NONE, ee, false, false, false, false);
            }
            case IrOp.EntityFieldWrite w -> {
                int ctxRead = entityRefCtxRead(w.target());
                EntityEffect ee = EntityEffect.writeFields(entityRefTypeMask(w.target()), w.field().bitMask(), isNonSelf(w.target()));
                yield new EffectSummary(ctxRead, 0, ScoreEffect.NONE, StorageEffect.NONE, ee, false, false, false, false)
                        .merge(valueExprEffect(w.value()));
            }
            case IrOp.EntityFieldBatchWrite bw -> {
                int ctxRead = entityRefCtxRead(bw.target());
                long mask = 0L;
                EffectSummary vals = EffectSummary.PURE;
                for (FieldWriteEntry entry : bw.writes()) {
                    mask |= entry.field().bitMask();
                    vals = vals.merge(valueExprEffect(entry.value()));
                }
                EntityEffect ee = EntityEffect.writeFields(entityRefTypeMask(bw.target()), mask, isNonSelf(bw.target()));
                yield new EffectSummary(ctxRead, 0, ScoreEffect.NONE, StorageEffect.NONE, ee, false, false, false, false)
                        .merge(vals);
            }
            case IrOp.BlockQuery bq -> {
                int ctxRead = CtxDelta.CTX_DIM;
                if (bq.pos().readsPosition()) ctxRead |= CtxDelta.CTX_POS;
                if (bq.pos().readsRotation()) ctxRead |= CtxDelta.CTX_ROT | CtxDelta.CTX_ANCHOR;
                yield new EffectSummary(ctxRead, 0, ScoreEffect.NONE, StorageEffect.NONE, EntityEffect.NONE, true, false, false, false);
            }
            case IrOp.PredicateEval pe -> analyzePredicate(pe.pred());
            case IrOp.TeleportOp tp -> {
                int ctxRead = entityRefCtxRead(tp.target());
                if (tp.pos().readsPosition()) ctxRead |= CtxDelta.CTX_POS;
                if (tp.pos().readsRotation()) ctxRead |= CtxDelta.CTX_ROT | CtxDelta.CTX_ANCHOR;
                if (tp.rot() != null && tp.rot().readsRotation()) ctxRead |= CtxDelta.CTX_ROT;
                long fMask = EntityFieldId.ALL_POS_MASK | (tp.rot() != null ? EntityFieldId.ALL_ROT_MASK : 0L);
                EntityEffect ee = EntityEffect.writeFields(entityRefTypeMask(tp.target()), fMask, isNonSelf(tp.target()));
                yield new EffectSummary(ctxRead, 0, ScoreEffect.NONE, StorageEffect.NONE, ee, false, false, false, false);
            }
            case IrOp.TagOp tag -> {
                int ctxRead = entityRefCtxRead(tag.target());
                EntityEffect ee = EntityEffect.writeTag(entityRefTypeMask(tag.target()), tag.tag(), isNonSelf(tag.target()));
                yield new EffectSummary(ctxRead, 0, ScoreEffect.NONE, StorageEffect.NONE, ee, false, false, false, false);
            }
            case IrOp.CallDirect c -> fnMap.getOrDefault(c.target(), EffectSummary.OPAQUE_BARRIER);
            case IrOp.CallTag ct -> {
                List<ResourceId> targets = pack.tagTargets(ct.tagId());
                if (targets.isEmpty()) yield EffectSummary.PURE;
                EffectSummary acc = EffectSummary.PURE;
                for (ResourceId tid : targets) {
                    acc = acc.merge(fnMap.getOrDefault(tid, EffectSummary.OPAQUE_BARRIER));
                }
                yield acc;
            }
            case IrOp.CallParamMacro cm -> {
                EffectSummary acc = fnMap.getOrDefault(cm.target(), EffectSummary.OPAQUE_BARRIER);
                if (cm.argStorageNs() != null && cm.argStoragePath() != null) {
                    acc = acc.merge(new EffectSummary(0, 0, ScoreEffect.NONE,
                            StorageEffect.read(cm.argStorageNs(), cm.argStoragePath()),
                            EntityEffect.NONE, false, false, false, false));
                }
                if (cm.argEntityTarget() != null) {
                    acc = acc.merge(new EffectSummary(entityRefCtxRead(cm.argEntityTarget()), 0,
                            ScoreEffect.NONE, StorageEffect.NONE,
                            EntityEffect.readFields(entityRefTypeMask(cm.argEntityTarget()), -1L, isNonSelf(cm.argEntityTarget())),
                            false, false, false, false));
                }
                for (ValueExpr ve : cm.boundArgs().values()) {
                    acc = acc.merge(valueExprEffect(ve));
                }
                yield acc;
            }
            case IrOp.CallDynamicMacro dm -> EffectSummary.OPAQUE_BARRIER;
            case IrOp.ReturnOp r -> {
                EffectSummary inner = r.isRunWrapper()
                        ? analyzeRegionStatic(r.runBody(), fnMap, pack)
                        : (r.value() != null ? valueExprEffect(r.value()) : EffectSummary.PURE);
                yield new EffectSummary(
                        inner.ctxReadMask(), inner.ctxWriteMask(),
                        inner.scores(), inner.storage(), inner.entities(),
                        inner.readsBlocks(), inner.writesBlocks(),
                        inner.opaqueWorldBarrier(), true
                );
            }
            case IrOp.VisualAudioCmd ignored -> EffectSummary.AUDIO_VISUAL_ONLY;
            case IrOp.MacroOpaqueLine m -> m.conservativeEffects();
            case IrOp.OpaqueCmd o -> o.conservativeEffects();
        };
    }

    public static EffectSummary analyzeCond(CondExpr cond, IrPack pack) {
        return switch (cond) {
            case CondExpr.AlwaysTrue ignored -> EffectSummary.PURE;
            case CondExpr.AlwaysFalse ignored -> EffectSummary.PURE;
            case CondExpr.Not n -> analyzeCond(n.inner(), pack);
            case CondExpr.And a -> {
                EffectSummary acc = EffectSummary.PURE;
                for (CondExpr t : a.terms()) acc = acc.merge(analyzeCond(t, pack));
                yield acc;
            }
            case CondExpr.Or o -> {
                EffectSummary acc = EffectSummary.PURE;
                for (CondExpr t : o.terms()) acc = acc.merge(analyzeCond(t, pack));
                yield acc;
            }
            case CondExpr.ScoreMatches sm -> new EffectSummary(
                    scoreHolderCtxRead(sm.slot().holder()), 0,
                    ScoreEffect.readSlot(sm.slot()), StorageEffect.NONE, EntityEffect.NONE,
                    false, false, false, false);
            case CondExpr.ScoreCompare sc -> new EffectSummary(
                    scoreHolderCtxRead(sc.lhs().holder()) | scoreHolderCtxRead(sc.rhs().holder()), 0,
                    ScoreEffect.readSlot(sc.lhs()).merge(ScoreEffect.readSlot(sc.rhs())),
                    StorageEffect.NONE, EntityEffect.NONE,
                    false, false, false, false);
            case CondExpr.EntityExists ee -> selectorReadEffect(ee.selector());
            case CondExpr.BlockMatches bm -> {
                int ctx = CtxDelta.CTX_DIM;
                if (bm.pos().readsPosition()) ctx |= CtxDelta.CTX_POS;
                if (bm.pos().readsRotation()) ctx |= CtxDelta.CTX_ROT | CtxDelta.CTX_ANCHOR;
                yield new EffectSummary(ctx, 0, ScoreEffect.NONE, StorageEffect.NONE, EntityEffect.NONE,
                        true, false, false, false);
            }
            case CondExpr.StorageExists se -> new EffectSummary(
                    0, 0, ScoreEffect.NONE, StorageEffect.read(se.ns(), se.path()), EntityEffect.NONE,
                    false, false, false, false);
            case CondExpr.EntityDataExists ede -> new EffectSummary(
                    entityRefCtxRead(ede.target()), 0, ScoreEffect.NONE, StorageEffect.NONE,
                    EntityEffect.readFields(entityRefTypeMask(ede.target()), -1L, isNonSelf(ede.target())),
                    false, false, false, false);
            case CondExpr.PredicateRef pr -> {
                PredExpr expr = pack.predicate(pr.predicateId());
                yield expr != null ? analyzePredicate(expr) : EffectSummary.OPAQUE_BARRIER;
            }
            case CondExpr.ItemsMatch im -> {
                if (im.isBlock()) {
                    int ctx = CtxDelta.CTX_DIM;
                    if (im.blockPos().readsPosition()) ctx |= CtxDelta.CTX_POS;
                    if (im.blockPos().readsRotation()) ctx |= CtxDelta.CTX_ROT | CtxDelta.CTX_ANCHOR;
                    yield new EffectSummary(ctx, 0, ScoreEffect.NONE, StorageEffect.NONE, EntityEffect.NONE,
                            true, false, false, false);
                }
                yield new EffectSummary(entityRefCtxRead(im.entityTarget()), 0, ScoreEffect.NONE, StorageEffect.NONE,
                        EntityEffect.readFields(entityRefTypeMask(im.entityTarget()), -1L, isNonSelf(im.entityTarget())),
                        false, false, false, false);
            }
            case CondExpr.Loaded ld -> {
                int ctx = CtxDelta.CTX_DIM;
                if (ld.pos().readsPosition()) ctx |= CtxDelta.CTX_POS;
                if (ld.pos().readsRotation()) ctx |= CtxDelta.CTX_ROT | CtxDelta.CTX_ANCHOR;
                yield new EffectSummary(ctx, 0, ScoreEffect.NONE, StorageEffect.NONE, EntityEffect.NONE,
                        true, false, false, false);
            }
            case CondExpr.InDimension ignored -> new EffectSummary(
                    CtxDelta.CTX_DIM, 0, ScoreEffect.NONE, StorageEffect.NONE, EntityEffect.NONE,
                    false, false, false, false);
        };
    }

    private static EffectSummary analyzePredicate(PredExpr pred) {
        return switch (pred) {
            case PredExpr.RandomChance ignored -> EffectSummary.PURE;
            case PredExpr.Inverted inv -> analyzePredicate(inv.term());
            case PredExpr.AllOf a -> {
                EffectSummary acc = EffectSummary.PURE;
                for (PredExpr t : a.terms()) acc = acc.merge(analyzePredicate(t));
                yield acc;
            }
            case PredExpr.AnyOf a -> {
                EffectSummary acc = EffectSummary.PURE;
                for (PredExpr t : a.terms()) acc = acc.merge(analyzePredicate(t));
                yield acc;
            }
            case PredExpr.ValueCheck vc -> new EffectSummary(
                    scoreHolderCtxRead(vc.slot().holder()), 0,
                    ScoreEffect.readSlot(vc.slot()), StorageEffect.NONE, EntityEffect.NONE,
                    false, false, false, false);
            case PredExpr.EntityProps ep -> {
                Set<String> tags = new LinkedHashSet<>(ep.requiredTags());
                tags.addAll(ep.excludedTags());
                ScoreEffect se = ScoreEffect.NONE;
                for (String obj : ep.scores().keySet()) {
                    se = se.merge(ScoreEffect.readObjectiveWildcard(obj));
                }
                long typeMask = ep.entityType() != null ? SelectorPlan.typeBit(ep.entityType()) : -1L;
                yield new EffectSummary(
                        CtxDelta.CTX_EXECUTOR, 0, se, StorageEffect.NONE,
                        EntityEffect.readSelector(typeMask, tags, -1L, false),
                        false, false, false, false);
            }
            case PredExpr.OpaquePredicate ignored -> EffectSummary.OPAQUE_BARRIER;
        };
    }

    public static EffectSummary selectorReadEffect(SelectorPlan sel) {
        int ctxRead = 0;
        if (sel.base() == SelectorPlan.SelectorBase.SELF) ctxRead |= CtxDelta.CTX_EXECUTOR;
        if (sel.usesPosition()) ctxRead |= CtxDelta.CTX_POS | CtxDelta.CTX_DIM;
        else if (!sel.isSelfOnly()) ctxRead |= CtxDelta.CTX_DIM;

        Set<String> tags = new LinkedHashSet<>(sel.requiredTags());
        tags.addAll(sel.excludedTags());

        long fields = sel.usesPosition() ? EntityFieldId.ALL_POS_MASK : 0L;
        ScoreEffect se = ScoreEffect.NONE;
        for (String obj : sel.scoreFilters().keySet()) {
            se = se.merge(ScoreEffect.readObjectiveWildcard(obj));
        }
        boolean nonSelf = !sel.isSelfOnly();
        return new EffectSummary(
                ctxRead, 0, se, StorageEffect.NONE,
                EntityEffect.readSelector(sel.entityTypeMask(), tags, fields, nonSelf),
                false, false, false, false);
    }

    private static EffectSummary storeTargetEffect(StoreTarget target) {
        return switch (target) {
            case StoreTarget.ScoreTarget st -> new EffectSummary(
                    scoreHolderCtxRead(st.slot().holder()), 0,
                    ScoreEffect.writeSlot(st.slot()), StorageEffect.NONE, EntityEffect.NONE,
                    false, false, false, false);
            case StoreTarget.StorageTarget st -> new EffectSummary(
                    0, 0, ScoreEffect.NONE, StorageEffect.write(st.ns(), st.path()), EntityEffect.NONE,
                    false, false, false, false);
            case StoreTarget.EntityFieldTarget ef -> new EffectSummary(
                    entityRefCtxRead(ef.target()), 0, ScoreEffect.NONE, StorageEffect.NONE,
                    EntityEffect.writeFields(entityRefTypeMask(ef.target()), ef.field().bitMask(), isNonSelf(ef.target())),
                    false, false, false, false);
            case StoreTarget.EntityPathTarget ep -> new EffectSummary(
                    entityRefCtxRead(ep.target()), 0, ScoreEffect.NONE, StorageEffect.NONE,
                    EntityEffect.writeFields(entityRefTypeMask(ep.target()), -1L, isNonSelf(ep.target())),
                    false, false, false, false);
        };
    }

    private static EffectSummary nbtExprEffect(NbtValueExpr expr) {
        return switch (expr) {
            case NbtValueExpr.Literal ignored -> EffectSummary.PURE;
            case NbtValueExpr.MacroParam ignored -> EffectSummary.PURE;
            case NbtValueExpr.None ignored -> EffectSummary.PURE;
            case NbtValueExpr.FromStorage fs -> new EffectSummary(
                    0, 0, ScoreEffect.NONE, StorageEffect.read(fs.ns(), fs.path()), EntityEffect.NONE,
                    false, false, false, false);
            case NbtValueExpr.FromEntity fe -> new EffectSummary(
                    entityRefCtxRead(fe.target()), 0, ScoreEffect.NONE, StorageEffect.NONE,
                    EntityEffect.readFields(entityRefTypeMask(fe.target()), -1L, isNonSelf(fe.target())),
                    false, false, false, false);
            case NbtValueExpr.MacroTemplateCompound c -> {
                EffectSummary acc = EffectSummary.PURE;
                for (NbtValueExpr v : c.entries().values()) acc = acc.merge(nbtExprEffect(v));
                yield acc;
            }
            case NbtValueExpr.MacroTemplateList l -> {
                EffectSummary acc = EffectSummary.PURE;
                for (NbtValueExpr v : l.elements()) acc = acc.merge(nbtExprEffect(v));
                yield acc;
            }
        };
    }

    private static EffectSummary valueExprEffect(ValueExpr expr) {
        return switch (expr) {
            case ValueExpr.ScoreVal sv -> new EffectSummary(
                    scoreHolderCtxRead(sv.slot().holder()), 0,
                    ScoreEffect.readSlot(sv.slot()), StorageEffect.NONE, EntityEffect.NONE,
                    false, false, false, false);
            case ValueExpr.StorageRead sr -> new EffectSummary(
                    0, 0, ScoreEffect.NONE, StorageEffect.read(sr.ns(), sr.path()), EntityEffect.NONE,
                    false, false, false, false);
            case ValueExpr.MacroVec3 mv -> valueExprEffect(mv.x()).merge(valueExprEffect(mv.y())).merge(valueExprEffect(mv.z()));
            default -> EffectSummary.PURE;
        };
    }

    private static EntityEffect entityRefEffect(EntityRef ref) {
        if (ref == null) return EntityEffect.NONE;
        if (ref instanceof EntityRef.SingleSelector ss) {
            return selectorReadEffect(ss.selector()).entities();
        }
        return EntityEffect.NONE;
    }

    private static int scoreHolderCtxRead(ScoreHolder holder) {
        if (holder instanceof ScoreHolder.SelfEntity) return CtxDelta.CTX_EXECUTOR;
        if (holder instanceof ScoreHolder.Selected sel) return selectorReadEffect(sel.selector()).ctxReadMask();
        return 0;
    }

    private static int entityRefCtxRead(EntityRef ref) {
        if (ref instanceof EntityRef.Self) return CtxDelta.CTX_EXECUTOR;
        if (ref instanceof EntityRef.SingleSelector ss) return selectorReadEffect(ss.selector()).ctxReadMask();
        return 0;
    }

    private static long entityRefTypeMask(EntityRef ref) {
        if (ref instanceof EntityRef.SingleSelector ss) return ss.selector().entityTypeMask();
        return -1L;
    }

    private static boolean isNonSelf(EntityRef ref) {
        return !(ref instanceof EntityRef.Self || ref instanceof EntityRef.EntityLocal);
    }
}
