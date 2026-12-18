package com.mcfjit.ir.analysis;

import com.mcfjit.ir.model.*;

import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Computes interprocedural fixed-point {@link EffectSummary} across an {@link IrPack}
 * as well as local summaries for individual {@link IrOp}, {@link Region}, and {@link Expr}.
 * <p>
 * In Orthogonal IR v2, effects are derived automatically from {@link StateLoc#readEffect()},
 * {@link StateLoc#writeEffect()}, and declarative {@link OpDesc#computeEffect(List, IrPack)} —
 * ZERO giant per-command switches!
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
        return analyzeRegionStatic(region, fnEffects, pack);
    }

    public EffectSummary analyzeOp(IrOp op) {
        return analyzeOpStatic(op, fnEffects, pack);
    }

    public EffectSummary analyzeExpr(Expr expr) {
        return analyzeExprStatic(expr, pack);
    }

    private static Map<ResourceId, EffectSummary> computeFixedPoint(IrPack pack) {
        Map<ResourceId, EffectSummary> map = new LinkedHashMap<>();
        for (ResourceId id : pack.functions().keySet()) {
            map.put(id, EffectSummary.PURE);
        }
        boolean hasCalls = pack.functions().size() > 1 || anyFunctionHasCall(pack);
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
                    // Functions receive 5D context by value and do NOT leak ctxWriteMask or mayReturn to callers!
                    next = new EffectSummary(
                            raw.ctxReadMask(), 0,
                            raw.scores(), raw.storage(), raw.entities(),
                            raw.readsBlocks(), raw.writesBlocks(),
                            raw.opaqueWorldBarrier(), false
                    );
                }
                if (!next.equals(map.get(e.getKey()))) {
                    map.put(e.getKey(), next);
                    changed = true;
                }
            }
            if (!hasCalls) break;
        }
        return map;
    }

    private static boolean anyFunctionHasCall(IrPack pack) {
        for (IrFunction fn : pack.functions().values()) {
            if (regionHasCall(fn.body())) return true;
        }
        return false;
    }

    private static boolean regionHasCall(Region r) {
        for (IrOp op : r.ops()) {
            if (op instanceof IrOp.Call) return true;
            for (Region child : op.childRegions()) {
                if (regionHasCall(child)) return true;
            }
        }
        return false;
    }

    /**
     * O(N) mutable effect accumulator replacing O(N * K) repeated immutable Set.copyOf merges
     * inside large regions (e.g., 6,108-op neural-network scoreboard layers touching 300+ holders!).
     */
    private static final class MutableEffectAcc {
        int ctxWriteMask;
        boolean readsBlocks, writesBlocks, opaqueWorldBarrier, mayReturn;

        boolean scoreAll;
        boolean dummyReadAll, dummyWriteAll, criterionReadAll, criterionWriteAll;
        Set<ScoreEffect.DummyKey> dummyReads, dummyWrites;
        Set<String> criterionReads, criterionWrites;

        boolean storageAll;
        boolean stReadAll, stWriteAll;
        Set<StorageEffect.StorageKey> stReads, stWrites;

        boolean entityAll;
        long entReadTypeMask, entWriteTypeMask, entReadFieldMask, entWriteFieldMask;
        boolean entReadAllTags, entWriteAllTags, entSpawns, entKills, entNonSelf;
        Set<String> entReadTags, entWrittenTags;

        void merge(EffectSummary e) {
            if (e == EffectSummary.PURE) return;
            ctxWriteMask |= e.ctxWriteMask();
            readsBlocks |= e.readsBlocks();
            writesBlocks |= e.writesBlocks();
            opaqueWorldBarrier |= e.opaqueWorldBarrier();
            mayReturn |= e.mayReturn();

            ScoreEffect se = e.scores();
            if (!scoreAll && se != ScoreEffect.NONE) {
                if (se == ScoreEffect.ALL) {
                    scoreAll = true;
                } else {
                    dummyReadAll |= se.dummyReadAll();
                    dummyWriteAll |= se.dummyWriteAll();
                    criterionReadAll |= se.criterionReadAll();
                    criterionWriteAll |= se.criterionWriteAll();
                    if (!dummyReadAll && !se.dummyReads().isEmpty()) {
                        if (dummyReads == null) dummyReads = new HashSet<>();
                        dummyReads.addAll(se.dummyReads());
                    }
                    if (!dummyWriteAll && !se.dummyWrites().isEmpty()) {
                        if (dummyWrites == null) dummyWrites = new HashSet<>();
                        dummyWrites.addAll(se.dummyWrites());
                    }
                    if (!criterionReadAll && !se.criterionReads().isEmpty()) {
                        if (criterionReads == null) criterionReads = new HashSet<>();
                        criterionReads.addAll(se.criterionReads());
                    }
                    if (!criterionWriteAll && !se.criterionWrites().isEmpty()) {
                        if (criterionWrites == null) criterionWrites = new HashSet<>();
                        criterionWrites.addAll(se.criterionWrites());
                    }
                }
            }

            StorageEffect st = e.storage();
            if (!storageAll && st != StorageEffect.NONE) {
                if (st == StorageEffect.ALL) {
                    storageAll = true;
                } else {
                    stReadAll |= st.readAll();
                    stWriteAll |= st.writeAll();
                    if (!stReadAll && !st.reads().isEmpty()) {
                        if (stReads == null) stReads = new HashSet<>();
                        stReads.addAll(st.reads());
                    }
                    if (!stWriteAll && !st.writes().isEmpty()) {
                        if (stWrites == null) stWrites = new HashSet<>();
                        stWrites.addAll(st.writes());
                    }
                }
            }

            EntityEffect ee = e.entities();
            if (!entityAll && ee != EntityEffect.NONE) {
                if (ee == EntityEffect.ALL) {
                    entityAll = true;
                } else {
                    entReadTypeMask |= ee.readTypeMask();
                    entWriteTypeMask |= ee.writeTypeMask();
                    entReadFieldMask |= ee.readFieldMask();
                    entWriteFieldMask |= ee.writeFieldMask();
                    entReadAllTags |= ee.readAllTags();
                    entWriteAllTags |= ee.writeAllTags();
                    entSpawns |= ee.spawnsEntities();
                    entKills |= ee.killsEntities();
                    entNonSelf |= ee.touchesNonSelfEntities();
                    if (!entReadAllTags && !ee.readTags().isEmpty()) {
                        if (entReadTags == null) entReadTags = new HashSet<>();
                        entReadTags.addAll(ee.readTags());
                    }
                    if (!entWriteAllTags && !ee.writtenTags().isEmpty()) {
                        if (entWrittenTags == null) entWrittenTags = new HashSet<>();
                        entWrittenTags.addAll(ee.writtenTags());
                    }
                }
            }
        }

        EffectSummary build(int ctxReadMask) {
            ScoreEffect se;
            if (scoreAll) {
                se = ScoreEffect.ALL;
            } else if (!dummyReadAll && !dummyWriteAll && !criterionReadAll && !criterionWriteAll
                    && dummyReads == null && dummyWrites == null && criterionReads == null && criterionWrites == null) {
                se = ScoreEffect.NONE;
            } else {
                se = new ScoreEffect(
                        dummyReads == null ? Set.of() : dummyReads,
                        dummyWrites == null ? Set.of() : dummyWrites,
                        dummyReadAll, dummyWriteAll,
                        criterionReads == null ? Set.of() : criterionReads,
                        criterionWrites == null ? Set.of() : criterionWrites,
                        criterionReadAll, criterionWriteAll);
            }

            StorageEffect st;
            if (storageAll) {
                st = StorageEffect.ALL;
            } else if (!stReadAll && !stWriteAll && stReads == null && stWrites == null) {
                st = StorageEffect.NONE;
            } else {
                st = new StorageEffect(
                        stReads == null ? Set.of() : stReads,
                        stWrites == null ? Set.of() : stWrites,
                        stReadAll, stWriteAll);
            }

            EntityEffect ee;
            if (entityAll) {
                ee = EntityEffect.ALL;
            } else if (entReadTypeMask == 0L && entWriteTypeMask == 0L && entReadFieldMask == 0L && entWriteFieldMask == 0L
                    && !entReadAllTags && !entWriteAllTags && !entSpawns && !entKills && !entNonSelf
                    && entReadTags == null && entWrittenTags == null) {
                ee = EntityEffect.NONE;
            } else {
                ee = new EntityEffect(
                        entReadTypeMask, entWriteTypeMask,
                        entReadTags == null ? Set.of() : entReadTags,
                        entWrittenTags == null ? Set.of() : entWrittenTags,
                        entReadAllTags, entWriteAllTags,
                        entReadFieldMask, entWriteFieldMask,
                        entSpawns, entKills, entNonSelf);
            }

            if (ctxReadMask == 0 && ctxWriteMask == 0 && se == ScoreEffect.NONE && st == StorageEffect.NONE
                    && ee == EntityEffect.NONE && !readsBlocks && !writesBlocks && !opaqueWorldBarrier && !mayReturn) {
                return EffectSummary.PURE;
            }
            return new EffectSummary(ctxReadMask, ctxWriteMask, se, st, ee,
                    readsBlocks, writesBlocks, opaqueWorldBarrier, mayReturn);
        }
    }

    private static EffectSummary analyzeRegionStatic(Region region, Map<ResourceId, EffectSummary> fnMap, IrPack pack) {
        List<IrOp> ops = region.ops();
        if (ops.isEmpty()) return EffectSummary.PURE;
        if (ops.size() == 1) {
            return analyzeOpStatic(ops.get(0), fnMap, pack);
        }

        MutableEffectAcc acc = new MutableEffectAcc();
        int writtenCtxSlots = 0; // Fine-grained 8-bit CtxSlot mask written unconditionally earlier in this region
        int readCtxBeforeWrite = 0;

        for (int i = 0; i < ops.size(); i++) {
            IrOp op = ops.get(i);
            EffectSummary opEff = analyzeOpStatic(op, fnMap, pack);
            int opCtxReads = opEff.ctxReadMask();
            if (opCtxReads != 0) {
                int coveredMask = ContextLivenessAnalysis.fineToCoarseMask(writtenCtxSlots);
                readCtxBeforeWrite |= (opCtxReads & ~coveredMask);
            }
            acc.merge(opEff);
            if (op instanceof IrOp.WriteState ws && ws.target() instanceof StateLoc.Ctx c) {
                writtenCtxSlots |= ContextLivenessAnalysis.slotBit(c.slot());
            }
        }
        return acc.build(readCtxBeforeWrite);
    }

    private static EffectSummary analyzeOpStatic(IrOp op, Map<ResourceId, EffectSummary> fnMap, IrPack pack) {
        return switch (op) {
            case IrOp.If g -> {
                EffectSummary ce = analyzeExprStatic(g.cond(), pack);
                EffectSummary te = analyzeRegionStatic(g.thenBody(), fnMap, pack);
                EffectSummary ee = analyzeRegionStatic(g.elseBody(), fnMap, pack);
                yield ce.merge(te).merge(ee);
            }
            case IrOp.Switch sw -> {
                MutableEffectAcc acc = new MutableEffectAcc();
                EffectSummary se = analyzeExprStatic(sw.scrutinee(), pack);
                int ctxReads = se.ctxReadMask();
                acc.merge(se);
                for (IrOp.SwitchCase sc : sw.cases()) {
                    EffectSummary ce = analyzeRegionStatic(sc.body(), fnMap, pack);
                    ctxReads |= ce.ctxReadMask();
                    acc.merge(ce);
                }
                EffectSummary de = analyzeRegionStatic(sw.defaultBody(), fnMap, pack);
                ctxReads |= de.ctxReadMask();
                acc.merge(de);
                yield acc.build(ctxReads);
            }
            case IrOp.Loop l -> analyzeRegionStatic(l.body(), fnMap, pack);
            case IrOp.LoopControl ignored -> EffectSummary.PURE;
            case IrOp.Return r -> {
                EffectSummary inner = r.isRunWrapper()
                        ? analyzeRegionStatic(r.runBody(), fnMap, pack)
                        : (r.value() != null ? analyzeExprStatic(r.value(), pack) : EffectSummary.PURE);
                yield new EffectSummary(
                        inner.ctxReadMask(), inner.ctxWriteMask(),
                        inner.scores(), inner.storage(), inner.entities(),
                        inner.readsBlocks(), inner.writesBlocks(),
                        inner.opaqueWorldBarrier(), true);
            }
            case IrOp.ForEachEntity f -> {
                EffectSummary selEff = f.relation() != null
                        ? new EffectSummary(StateLoc.CTX_EXECUTOR_MASK, 0, ScoreEffect.NONE, StorageEffect.NONE,
                                EntityEffect.readFields(-1L, 0L, true), false, false, false, false)
                        : selectorReadEffect(f.selector());
                EffectSummary body = analyzeRegionStatic(f.body(), fnMap, pack);
                // ForEachEntity restores modified 5D Ctx on exit, so it does NOT leak ctxWriteMask outward!
                yield new EffectSummary(
                        selEff.ctxReadMask() | body.ctxReadMask(),
                        0,
                        selEff.scores().merge(body.scores()),
                        body.storage(),
                        selEff.entities().merge(body.entities()),
                        body.readsBlocks(), body.writesBlocks(),
                        body.opaqueWorldBarrier(), body.mayReturn());
            }
            case IrOp.CaptureResult cr -> analyzeRegionStatic(cr.body(), fnMap, pack).merge(cr.sink().writeEffect());
            case IrOp.WriteState ws -> analyzeExprStatic(ws.value(), pack).merge(ws.target().writeEffect());
            case IrOp.Call call -> analyzeCall(call, fnMap, pack);
            case IrOp.Intrinsic intr -> {
                EffectSummary acc = intr.desc().computeEffect(intr.args(), pack);
                for (Expr arg : intr.args()) {
                    acc = acc.merge(analyzeExprStatic(arg, pack));
                }
                yield acc;
            }
        };
    }

    private static EffectSummary analyzeCall(IrOp.Call call, Map<ResourceId, EffectSummary> fnMap, IrPack pack) {
        EffectSummary acc = switch (call.target()) {
            case Callee.Direct d -> fnMap.getOrDefault(d.target(), EffectSummary.OPAQUE_BARRIER);
            case Callee.Tag ct -> {
                List<ResourceId> targets = pack.tagTargets(ct.tagId());
                EffectSummary tagAcc = EffectSummary.PURE;
                for (ResourceId tid : targets) {
                    tagAcc = tagAcc.merge(fnMap.getOrDefault(tid, EffectSummary.OPAQUE_BARRIER));
                }
                yield tagAcc;
            }
            case Callee.TagMacro tm -> {
                List<ResourceId> targets = pack.tagTargets(tm.tagId());
                EffectSummary tmAcc = targets.isEmpty() ? EffectSummary.OPAQUE_BARRIER : EffectSummary.PURE;
                for (ResourceId tid : targets) {
                    tmAcc = tmAcc.merge(fnMap.getOrDefault(tid, EffectSummary.OPAQUE_BARRIER));
                }
                if (tm.argStorageNs() != null && tm.argStoragePath() != null) {
                    tmAcc = tmAcc.merge(new StateLoc.Storage(tm.argStorageNs(), tm.argStoragePath()).readEffect());
                }
                if (tm.argEntityTarget() != null) {
                    tmAcc = tmAcc.merge(new StateLoc.EntityPath(tm.argEntityTarget(),
                            tm.argEntityPath() == null ? CompiledPath.ROOT : tm.argEntityPath()).readEffect());
                }
                if (tm.argBlockPos() != null) {
                    tmAcc = tmAcc.merge(new StateLoc.BlockPath(tm.argBlockPos(),
                            tm.argBlockPath() == null ? CompiledPath.ROOT : tm.argBlockPath()).readEffect());
                }
                yield tmAcc;
            }
            case Callee.ParamMacro pm -> {
                EffectSummary pmAcc = fnMap.getOrDefault(pm.target(), EffectSummary.OPAQUE_BARRIER);
                if (pm.argStorageNs() != null && pm.argStoragePath() != null) {
                    pmAcc = pmAcc.merge(new StateLoc.Storage(pm.argStorageNs(), pm.argStoragePath()).readEffect());
                }
                if (pm.argEntityTarget() != null) {
                    pmAcc = pmAcc.merge(new StateLoc.EntityPath(pm.argEntityTarget(),
                            pm.argEntityPath() == null ? CompiledPath.ROOT : pm.argEntityPath()).readEffect());
                }
                yield pmAcc;
            }
            case Callee.DynamicMacro ignored -> EffectSummary.OPAQUE_BARRIER;
        };
        for (Expr arg : call.args()) {
            acc = acc.merge(analyzeExprStatic(arg, pack));
        }
        return acc;
    }

    public static EffectSummary analyzeExprStatic(Expr expr, IrPack pack) {
        if (expr == null) return EffectSummary.PURE;
        return switch (expr) {
            case Expr.Const ignored -> EffectSummary.PURE;
            case Expr.MacroArg ignored -> EffectSummary.PURE;
            case Expr.Load ld -> ld.loc().readEffect();
            case Expr.HasState hs -> hs.loc().readEffect();
            case Expr.Unary u -> analyzeExprStatic(u.operand(), pack);
            case Expr.Binary b -> analyzeExprStatic(b.lhs(), pack).merge(analyzeExprStatic(b.rhs(), pack));
            case Expr.InRange ir -> analyzeExprStatic(ir.value(), pack);
            case Expr.LocalDir ld -> analyzeExprStatic(ld.yaw(), pack)
                    .merge(analyzeExprStatic(ld.pitch(), pack))
                    .merge(analyzeExprStatic(ld.lx(), pack))
                    .merge(analyzeExprStatic(ld.ly(), pack))
                    .merge(analyzeExprStatic(ld.lz(), pack));
            case Expr.Vec3 v -> analyzeExprStatic(v.x(), pack)
                    .merge(analyzeExprStatic(v.y(), pack))
                    .merge(analyzeExprStatic(v.z(), pack));
            case Expr.NbtTemplate nt -> analyzeNbtExpr(nt.template());
            case Expr.Query q -> {
                EffectSummary acc = q.desc().computeEffect(q.args(), pack);
                for (Expr a : q.args()) acc = acc.merge(analyzeExprStatic(a, pack));
                yield acc;
            }
        };
    }

    public static EffectSummary analyzePredicate(PredExpr pred) {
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
            case PredExpr.ValueCheck vc -> new StateLoc.Score(vc.slot()).readEffect();
            case PredExpr.EntityProps ep -> {
                Set<String> tags = new LinkedHashSet<>(ep.requiredTags());
                tags.addAll(ep.excludedTags());
                ScoreEffect se = ScoreEffect.NONE;
                for (String obj : ep.scores().keySet()) {
                    se = se.merge(ScoreEffect.readObjectiveWildcard(obj));
                }
                long typeMask = ep.entityType() != null ? SelectorPlan.typeBit(ep.entityType()) : -1L;
                yield new EffectSummary(
                        StateLoc.CTX_EXECUTOR_MASK, 0, se, StorageEffect.NONE,
                        EntityEffect.readSelector(typeMask, tags, -1L, false),
                        false, false, false, false);
            }
            case PredExpr.OpaquePredicate ignored -> EffectSummary.OPAQUE_BARRIER;
        };
    }

    public static EffectSummary selectorReadEffect(SelectorPlan sel) {
        int ctxRead = 0;
        if (sel.base() == SelectorPlan.SelectorBase.SELF) ctxRead |= StateLoc.CTX_EXECUTOR_MASK;
        if (sel.usesPosition()) ctxRead |= StateLoc.CTX_POS_MASK | StateLoc.CTX_DIM_MASK;
        else if (!sel.isSelfOnly()) ctxRead |= StateLoc.CTX_DIM_MASK;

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

    public static EffectSummary analyzeNbtExpr(NbtValueExpr expr) {
        return switch (expr) {
            case NbtValueExpr.Literal ignored -> EffectSummary.PURE;
            case NbtValueExpr.MacroParam ignored -> EffectSummary.PURE;
            case NbtValueExpr.None ignored -> EffectSummary.PURE;
            case NbtValueExpr.FromStorage fs -> new StateLoc.Storage(fs.ns(), fs.path()).readEffect();
            case NbtValueExpr.FromEntity fe -> new StateLoc.EntityPath(fe.target(), fe.path()).readEffect();
            case NbtValueExpr.FromBlock fb -> new StateLoc.BlockPath(fb.pos(), fb.path()).readEffect();
            case NbtValueExpr.StringSlice ss -> analyzeNbtExpr(ss.source())
                    .merge(analyzeExprStatic(ss.start(), null))
                    .merge(analyzeExprStatic(ss.end(), null));
            case NbtValueExpr.MacroTemplateCompound c -> {
                EffectSummary acc = EffectSummary.PURE;
                for (NbtValueExpr v : c.entries().values()) acc = acc.merge(analyzeNbtExpr(v));
                yield acc;
            }
            case NbtValueExpr.MacroTemplateList l -> {
                EffectSummary acc = EffectSummary.PURE;
                for (NbtValueExpr v : l.elements()) acc = acc.merge(analyzeNbtExpr(v));
                yield acc;
            }
        };
    }

    public static int scoreHolderCtxRead(ScoreHolder holder) {
        if (holder instanceof ScoreHolder.SelfEntity) return StateLoc.CTX_EXECUTOR_MASK;
        if (holder instanceof ScoreHolder.Selected sel) return selectorReadEffect(sel.selector()).ctxReadMask();
        return 0;
    }

    public static EntityEffect scoreHolderEntityEffect(ScoreHolder holder) {
        if (holder instanceof ScoreHolder.Selected sel) return selectorReadEffect(sel.selector()).entities();
        return EntityEffect.NONE;
    }

    public static int entityRefCtxRead(EntityRef ref) {
        if (ref instanceof EntityRef.Self) return StateLoc.CTX_EXECUTOR_MASK;
        if (ref instanceof EntityRef.SingleSelector ss) return selectorReadEffect(ss.selector()).ctxReadMask();
        return 0;
    }

    public static EntityEffect entityRefReadEffect(EntityRef ref) {
        if (ref instanceof EntityRef.SingleSelector ss) return selectorReadEffect(ss.selector()).entities();
        if (ref instanceof EntityRef.MacroEntity) return EntityEffect.readFields(-1L, 0L, true);
        return EntityEffect.NONE;
    }

    public static long entityRefTypeMask(EntityRef ref) {
        if (ref instanceof EntityRef.SingleSelector ss) return ss.selector().entityTypeMask();
        return -1L;
    }

    public static boolean isNonSelf(EntityRef ref) {
        if (ref instanceof EntityRef.Self) return false;
        if (ref instanceof EntityRef.EntityLocal el) return !el.isSelfEntity();
        return true;
    }

    // === VANILLA COMMAND COVERAGE ===
    public static boolean canBePlayer(EntityRef ref) {
        if (ref instanceof EntityRef.SingleSelector ss) {
            SelectorPlan sp = ss.selector();
            if (sp.entityType() != null && !sp.entityType().contains("#")) {
                boolean isPlayerType = "minecraft:player".equals(sp.entityType());
                if (!sp.entityTypeNegated() && !isPlayerType) return false;
                if (sp.entityTypeNegated() && isPlayerType) return false;
            }
        }
        return true;
    }

    public static ScoreEffect entityRefScoreEffect(EntityRef ref) {
        return ref instanceof EntityRef.SingleSelector ss
                ? selectorReadEffect(ss.selector()).scores()
                : ScoreEffect.NONE;
    }
}
