package com.mcfjit.jit.abi;

import com.mcfjit.ir.interp.MockEntity;
import com.mcfjit.ir.interp.MockWorld;
import com.mcfjit.ir.interp.VanillaReferenceInterpreter;
import com.mcfjit.ir.lower.SemanticToCfgLowerer;
import com.mcfjit.ir.model.*;
import com.mcfjit.ir.parser.McFunctionParser;
import com.mcfjit.jit.codegen.TieredJitEngine;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Reference test runtime bridge operating on {@link MockWorld} / {@link MockEntity}.
 * <p>
 * Implements the clean static-method bridge ABI targeted by Orthogonal IR v2's
 * {@link RuntimeAbiSpec} and declarative {@link OpRegistry} table.
 * Version-specific Minecraft adapters (e.g. {@code :fabric-1.21.11}) implement this exact
 * static method contract against real Minecraft server types.
 */
public final class MockRuntimeOps {

    private static final int CACHE_SHARDS = 16;
    private static final int CACHE_PER_SHARD = 256;

    @SuppressWarnings("unchecked")
    private static final Map<String, IrFunction>[] MACRO_LINE_CACHE = new Map[CACHE_SHARDS];
    private static final AtomicLong MACRO_CACHE_HITS = new AtomicLong(0);
    private static final AtomicLong MACRO_CACHE_MISSES = new AtomicLong(0);

    static {
        for (int i = 0; i < CACHE_SHARDS; i++) {
            MACRO_LINE_CACHE[i] = Collections.synchronizedMap(new LinkedHashMap<>(64, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, IrFunction> eldest) {
                    return size() > CACHE_PER_SHARD;
                }
            });
        }
    }

    public static long macroLineCacheHits() { return MACRO_CACHE_HITS.get(); }
    public static long macroLineCacheMisses() { return MACRO_CACHE_MISSES.get(); }
    public static void clearMacroLineCache() {
        for (Map<String, IrFunction> shard : MACRO_LINE_CACHE) shard.clear();
        MACRO_CACHE_HITS.set(0);
        MACRO_CACHE_MISSES.set(0);
    }

    private MockRuntimeOps() {}

    /** Pure test probe helper for verifying dynamic {@link OpRegistry} extensibility without touching compiler internals. */
    public static int customTestPureOp(int a, int b) {
        return a * 31 + b;
    }

    // ---- Scoreboards ----

    public static int getNamedScore(MockWorld level, String holder, String objective) {
        return level.getScore(holder, objective);
    }

    public static boolean hasNamedScore(MockWorld level, String holder, String objective) {
        return level.hasScore(holder, objective);
    }

    public static void setNamedScore(MockWorld level, String holder, String objective, int value) {
        level.setScore(holder, objective, value);
    }

    public static int resetNamedScore(MockWorld level, String holder, String objective) {
        level.resetScore(holder, objective);
        return 1;
    }

    public static int getEntityScore(MockWorld level, MockEntity entity, String objective) {
        return entity == null ? 0 : level.getScore(entity.name(), objective);
    }

    public static boolean hasEntityScore(MockWorld level, MockEntity entity, String objective) {
        return entity != null && level.hasScore(entity.name(), objective);
    }

    public static void setEntityScore(MockWorld level, MockEntity entity, String objective, int value) {
        if (entity != null) level.setScore(entity.name(), objective, value);
    }

    public static int resetEntityScore(MockWorld level, MockEntity entity, String objective) {
        if (entity != null) {
            level.resetScore(entity.name(), objective);
            return 1;
        }
        return 0;
    }

    public static int enableNamedTrigger(MockWorld level, String holder, String objective) {
        level.enableTrigger(holder, objective);
        return 1;
    }

    public static int enableEntityTrigger(MockWorld level, MockEntity entity, String objective) {
        if (entity != null) {
            level.enableTrigger(entity.name(), objective);
            return 1;
        }
        return 0;
    }

    @SuppressWarnings("unchecked")
    public static void scoreOpComplex(
            JitExecState state,
            MockWorld level,
            MockEntity exec,
            double x, double y, double z,
            Object dstSlotObj,
            int opOrdinal,
            Object rhsExprObj,
            Object[] macroArgs,
            Object paramNamesObj
    ) {
        ScoreSlot dst = (ScoreSlot) dstSlotObj;
        ScoreArithKind kind = ScoreArithKind.values()[opOrdinal];
        Expr rhs = (Expr) rhsExprObj;
        List<String> paramNames = (List<String>) paramNamesObj;

        List<String> dstHolders = resolveScoreHolders(dst.holder(), level, exec, x, y, z, macroArgs, paramNames);
        if (dstHolders.isEmpty()) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        String obj = dst.objective();
        boolean anySuccess = false;
        int lastVal = 0;
        for (String h : dstHolders) {
            switch (kind) {
                case GET -> {
                    Integer v = level.getScoreRaw(h, obj);
                    if (v != null) { anySuccess = true; lastVal = v; }
                }
                case ENABLE -> { level.enableTrigger(h, obj); anySuccess = true; lastVal = 1; }
                case RESET -> { level.resetScore(h, obj); anySuccess = true; lastVal = 1; }
                case SET, ASSIGN -> {
                    int v = asInt(evalExpr(rhs, level, exec, x, y, z, macroArgs, paramNames));
                    level.setScore(h, obj, v); anySuccess = true; lastVal = v;
                }
                case ADD -> {
                    int v = level.getScore(h, obj) + asInt(evalExpr(rhs, level, exec, x, y, z, macroArgs, paramNames));
                    level.setScore(h, obj, v); anySuccess = true; lastVal = v;
                }
                case SUB -> {
                    int v = level.getScore(h, obj) - asInt(evalExpr(rhs, level, exec, x, y, z, macroArgs, paramNames));
                    level.setScore(h, obj, v); anySuccess = true; lastVal = v;
                }
                case MUL -> {
                    int v = level.getScore(h, obj) * asInt(evalExpr(rhs, level, exec, x, y, z, macroArgs, paramNames));
                    level.setScore(h, obj, v); anySuccess = true; lastVal = v;
                }
                case DIV -> {
                    int r = asInt(evalExpr(rhs, level, exec, x, y, z, macroArgs, paramNames));
                    if (r != 0) {
                        int v = Math.floorDiv(level.getScore(h, obj), r);
                        level.setScore(h, obj, v); anySuccess = true; lastVal = v;
                    }
                }
                case MOD -> {
                    int r = asInt(evalExpr(rhs, level, exec, x, y, z, macroArgs, paramNames));
                    if (r != 0) {
                        int v = Math.floorMod(level.getScore(h, obj), r);
                        level.setScore(h, obj, v); anySuccess = true; lastVal = v;
                    }
                }
                case MIN -> {
                    int v = Math.min(level.getScore(h, obj), asInt(evalExpr(rhs, level, exec, x, y, z, macroArgs, paramNames)));
                    level.setScore(h, obj, v); anySuccess = true; lastVal = v;
                }
                case MAX -> {
                    int v = Math.max(level.getScore(h, obj), asInt(evalExpr(rhs, level, exec, x, y, z, macroArgs, paramNames)));
                    level.setScore(h, obj, v); anySuccess = true; lastVal = v;
                }
                case SWAP -> {
                    if (rhs instanceof Expr.Load ld && ld.loc() instanceof StateLoc.Score sr) {
                        List<String> shs = resolveScoreHolders(sr.slot().holder(), level, exec, x, y, z, macroArgs, paramNames);
                        if (!shs.isEmpty()) {
                            String sh = shs.get(0);
                            int a = level.getScore(h, obj);
                            int b = level.getScore(sh, sr.slot().objective());
                            level.setScore(h, obj, b);
                            level.setScore(sh, sr.slot().objective(), a);
                            anySuccess = true; lastVal = b;
                        }
                    }
                }
            }
        }
        state.lastSuccess = anySuccess;
        state.lastResult = anySuccess ? lastVal : 0;
    }

    // ---- Selectors & Entities ----

    public static List selectEntities(
            MockWorld level,
            MockEntity exec,
            double x, double y, double z,
            Object selectorPlanObj,
            boolean snapshot
    ) {
        return level.selectEntities((SelectorPlan) selectorPlanObj, exec, x, y, z, snapshot);
    }

    public static List resolveEntityRelation(
            MockWorld level,
            MockEntity exec,
            Object relationObj,
            boolean snapshot
    ) {
        return level.resolveEntityRelation(exec, (EntityRelation) relationObj, snapshot);
    }

    @SuppressWarnings("unchecked")
    public static MockEntity resolveEntity(
            MockWorld level,
            MockEntity exec,
            double x, double y, double z,
            Object entityRefObj,
            Object[] macroArgs,
            Object paramNamesObj
    ) {
        return resolveEntityRef((EntityRef) entityRefObj, level, exec, x, y, z, macroArgs, (List<String>) paramNamesObj);
    }

    public static int checkEntityItems(
            MockWorld level,
            MockEntity exec,
            double x, double y, double z,
            Object targetRefObj,
            String slotSpec,
            String itemPred
    ) {
        EntityRef ref = (EntityRef) targetRefObj;
        List<MockEntity> targets;
        if (ref instanceof EntityRef.Self || ref instanceof EntityRef.EntityLocal) {
            targets = exec == null ? List.of() : List.of(exec);
        } else {
            targets = level.selectEntities(((EntityRef.SingleSelector) ref).selector(), exec, x, y, z, false);
        }
        int total = 0;
        for (int i = 0; i < targets.size(); i++) {
            total += targets.get(i).countMatchingItems(slotSpec, itemPred);
        }
        return total;
    }

    public static int checkBlockItems(
            MockWorld level,
            double bx, double by, double bz,
            String slotSpec,
            String itemPred
    ) {
        return level.countBlockItems(bx, by, bz, slotSpec, itemPred);
    }

    public static boolean isChunkLoaded(MockWorld level, double x, double y, double z) {
        return level.isLoaded(x, y, z);
    }

    public static int countEntities(
            MockWorld level,
            MockEntity exec,
            double x, double y, double z,
            Object selectorPlanObj
    ) {
        return level.selectEntities((SelectorPlan) selectorPlanObj, exec, x, y, z, false).size();
    }

    public static double getEntityX(MockEntity e) { return e == null ? 0.0 : e.x(); }
    public static double getEntityY(MockEntity e) { return e == null ? 0.0 : e.y(); }
    public static double getEntityZ(MockEntity e) { return e == null ? 0.0 : e.z(); }
    public static float getEntityYaw(MockEntity e) { return e == null ? 0.0f : e.yaw(); }
    public static float getEntityPitch(MockEntity e) { return e == null ? 0.0f : e.pitch(); }

    @SuppressWarnings("unchecked")
    public static int readEntityField(
            JitExecState state,
            MockWorld level,
            MockEntity exec,
            double x, double y, double z,
            Object targetRefObj,
            Object fieldIdObj,
            double scale,
            Object[] macroArgs,
            Object paramNamesObj
    ) {
        MockEntity target = resolveEntityRef((EntityRef) targetRefObj, level, exec, x, y, z, macroArgs, (List<String>) paramNamesObj);
        if (target == null) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return 0;
        }
        int res = (int) Math.floor(target.readFieldNumeric((EntityFieldId) fieldIdObj) * scale);
        state.lastSuccess = true;
        state.lastResult = res;
        return res;
    }

    /** Ultra-fast decoupled field write on an already-resolved entity local (ZERO selector lookup, NO dirty sync!). */
    public static void writeEntityLocalConstFieldNoSync(MockEntity target, Object fieldIdObj, Object constVal) {
        if (target != null) {
            target.writeFieldUnchecked((EntityFieldId) fieldIdObj, constVal);
        }
    }

    @SuppressWarnings("unchecked")
    public static void writeEntityLocalFieldNoSync(
            MockWorld level,
            MockEntity target,
            MockEntity exec,
            double x, double y, double z,
            Object fieldIdObj,
            Object exprObj,
            Object[] macroArgs,
            Object paramNamesObj
    ) {
        if (target == null) return;
        Object val = evalExpr((Expr) exprObj, level, exec, x, y, z, macroArgs, (List<String>) paramNamesObj);
        target.writeFieldUnchecked((EntityFieldId) fieldIdObj, val);
    }

    @SuppressWarnings("unchecked")
    public static void writeEntityFieldNoSync(
            MockWorld level,
            MockEntity exec,
            double x, double y, double z,
            Object targetRefObj,
            Object fieldIdObj,
            Object exprObj,
            Object[] macroArgs,
            Object paramNamesObj
    ) {
        List<String> paramNames = (List<String>) paramNamesObj;
        MockEntity target = resolveEntityRef((EntityRef) targetRefObj, level, exec, x, y, z, macroArgs, paramNames);
        if (target == null) return;
        Object val = evalExpr((Expr) exprObj, level, exec, x, y, z, macroArgs, paramNames);
        target.writeFieldUnchecked((EntityFieldId) fieldIdObj, val);
    }

    /** Explicit sync fence ({@link OpRegistry#ENTITY_SYNC}): broadcasts accumulated field mutations once! */
    @SuppressWarnings("unchecked")
    public static void syncEntity(
            MockWorld level,
            MockEntity exec,
            double x, double y, double z,
            Object targetRefObj,
            Object[] macroArgs,
            Object paramNamesObj
    ) {
        MockEntity target = resolveEntityRef((EntityRef) targetRefObj, level, exec, x, y, z, macroArgs, (List<String>) paramNamesObj);
        if (target != null) target.markDirtySync();
    }

    /** Fast-path explicit sync fence ({@link OpRegistry#ENTITY_LOCAL_SYNC}) on an entity local! */
    public static void syncEntityLocal(MockEntity target) {
        if (target != null) target.markDirtySync();
    }

    public static void teleportEntity(
            JitExecState state,
            MockWorld level,
            MockEntity exec,
            double x, double y, double z,
            Object targetRefObj,
            double tx, double ty, double tz,
            float tyaw, float tpitch,
            boolean hasRot
    ) {
        MockEntity target = resolveEntityRef((EntityRef) targetRefObj, level, exec, x, y, z);
        if (target == null) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        target.setPos(tx, ty, tz);
        if (hasRot) target.setRot(tyaw, tpitch);
        target.markDirtySync();
        state.lastSuccess = true;
        state.lastResult = 1;
    }

    public static MockEntity summonEntity(
            JitExecState state,
            MockWorld level,
            double x, double y, double z,
            Object entityTypeIdObj
    ) {
        ResourceId typeId = (ResourceId) entityTypeIdObj;
        return level.spawnEntity(typeId.toString(), "summoned_" + level.allEntities().size(), x, y, z);
    }

    @SuppressWarnings("unchecked")
    public static void rotateEntity(
            JitExecState state,
            MockWorld level,
            MockEntity exec,
            double x, double y, double z,
            Object targetRefObj,
            float yaw, float pitch,
            boolean yawRel, boolean pitchRel,
            Object[] macroArgs,
            Object paramNamesObj
    ) {
        MockEntity target = resolveEntityRef((EntityRef) targetRefObj, level, exec, x, y, z, macroArgs, (List<String>) paramNamesObj);
        if (target == null) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        target.setRot(yaw, pitch);
        target.markDirtySync();
        state.lastSuccess = true;
        state.lastResult = 1;
    }

    @SuppressWarnings("unchecked")
    public static void killEntities(
            JitExecState state,
            MockWorld level,
            MockEntity exec,
            double x, double y, double z,
            Object targetRefObj,
            Object[] macroArgs,
            Object paramNamesObj
    ) {
        EntityRef ref = (EntityRef) targetRefObj;
        List<MockEntity> targets;
        if (ref instanceof EntityRef.Self || ref instanceof EntityRef.EntityLocal) {
            targets = exec == null ? List.of() : List.of(exec);
        } else if (ref instanceof EntityRef.SingleSelector ss) {
            targets = level.selectEntities(ss.selector(), exec, x, y, z, true);
        } else {
            MockEntity e = resolveEntityRef(ref, level, exec, x, y, z, macroArgs, (List<String>) paramNamesObj);
            targets = e == null ? List.of() : List.of(e);
        }
        int killed = 0;
        for (int i = 0; i < targets.size(); i++) {
            MockEntity e = targets.get(i);
            if (e.alive()) {
                e.setAlive(false);
                killed++;
            }
        }
        state.lastSuccess = killed > 0;
        state.lastResult = killed;
    }

    public static boolean evalFunctionPredicate(
            JitExecState state,
            MockWorld level,
            Object calleeObj
    ) {
        if (!(state.runtimeHost instanceof TieredJitEngine engine)) return false;
        Callee callee = (Callee) calleeObj;
        MockEntity exec = (MockEntity) state.matExecutor;
        boolean matched = false;
        List<ResourceId> targets = (callee instanceof Callee.Tag t)
                ? engine.currentPack().tagTargets(t.tagId())
                : List.of(((Callee.Direct) callee).target());
        for (int i = 0; i < targets.size(); i++) {
            JitExecState sub = new JitExecState();
            sub.reset(state.remainingQuota, state.remainingForks, state.strictQuota);
            sub.runtimeHost = engine;
            engine.execute(targets.get(i), sub, level, exec,
                    state.matX, state.matY, state.matZ, state.matYaw, state.matPitch,
                    state.matAnchor, state.matDimension);
            state.remainingQuota = sub.remainingQuota;
            state.remainingForks = sub.remainingForks;
            if (sub.hasReturned && sub.returnValue != 0) matched = true;
        }
        return matched;
    }

    public static void modifyTag(
            JitExecState state,
            MockWorld level,
            MockEntity exec,
            double x, double y, double z,
            Object targetRefObj,
            String tag,
            boolean add
    ) {
        EntityRef ref = (EntityRef) targetRefObj;
        List<MockEntity> targets;
        if (ref instanceof EntityRef.Self || ref instanceof EntityRef.EntityLocal) {
            targets = exec == null ? List.of() : List.of(exec);
        } else {
            targets = level.selectEntities(((EntityRef.SingleSelector) ref).selector(), exec, x, y, z, true);
        }
        int changed = 0;
        for (int i = 0; i < targets.size(); i++) {
            MockEntity e = targets.get(i);
            boolean ok = add ? level.addEntityTag(e, tag) : level.removeEntityTag(e, tag);
            if (ok) changed++;
        }
        state.lastSuccess = changed > 0;
        state.lastResult = changed;
    }

    // ---- Blocks & Predicates ----

    public static boolean checkBlock(JitExecState state, MockWorld level, double x, double y, double z, Object blockMatcherObj) {
        return level.matchesBlock(x, y, z, (BlockMatcher) blockMatcherObj);
    }

    public static boolean checkBlockDynamic(JitExecState state, MockWorld level, double x, double y, double z, String matcherRaw) {
        if (matcherRaw == null || matcherRaw.isEmpty()) return false;
        return level.matchesBlock(x, y, z, BlockMatcher.parse(matcherRaw));
    }

    public static boolean evalPredicateById(
            JitExecState state,
            MockWorld level,
            MockEntity exec,
            double x, double y, double z,
            Object predIdObj
    ) {
        if (state.runtimeHost instanceof TieredJitEngine engine) {
            PredExpr expr = engine.currentPack().predicate((ResourceId) predIdObj);
            if (expr != null) return evalPredInternal(expr, level, exec);
        }
        return false;
    }

    private static boolean evalPredInternal(PredExpr pred, MockWorld level, MockEntity exec) {
        return switch (pred) {
            case PredExpr.RandomChance rc -> rc.probability() >= 1.0 || (rc.probability() > 0.0 && Math.random() < rc.probability());
            case PredExpr.Inverted inv -> !evalPredInternal(inv.term(), level, exec);
            case PredExpr.AllOf a -> a.terms().stream().allMatch(t -> evalPredInternal(t, level, exec));
            case PredExpr.AnyOf a -> a.terms().stream().anyMatch(t -> evalPredInternal(t, level, exec));
            case PredExpr.ValueCheck vc -> {
                String holder = vc.slot().holder() instanceof ScoreHolder.Named n ? n.name() : (exec != null ? exec.name() : null);
                if (holder == null) yield false;
                Integer v = level.getScoreRaw(holder, vc.slot().objective());
                yield v != null && vc.range().matches(v);
            }
            case PredExpr.EntityProps ep -> {
                if (exec == null || !exec.alive()) yield false;
                if (ep.entityType() != null && !exec.type().equals(ep.entityType())) yield false;
                for (String t : ep.requiredTags()) if (!exec.hasTag(t)) yield false;
                for (String t : ep.excludedTags()) if (exec.hasTag(t)) yield false;
                if (ep.onGround() != null && exec.onGround() != ep.onGround()) yield false;
                if (ep.sneaking() != null && exec.sneaking() != ep.sneaking()) yield false;
                for (var s : ep.scores().entrySet()) {
                    Integer v = level.getScoreRaw(exec.name(), s.getKey());
                    if (v == null || !s.getValue().matches(v)) yield false;
                }
                yield true;
            }
            case PredExpr.OpaquePredicate ignored -> false;
        };
    }

    public static boolean entityDataExists(
            MockWorld level,
            MockEntity exec,
            double x, double y, double z,
            Object targetRefObj,
            Object pathObj
    ) {
        MockEntity e = resolveEntityRef((EntityRef) targetRefObj, level, exec, x, y, z);
        return e != null && MockWorld.readPath(e.customData(), (CompiledPath) pathObj) != null;
    }

    // ---- Command Storage & CaptureResult Sink ----

    public static boolean storageExists(MockWorld level, Object nsObj, Object pathObj) {
        return level.storagePathExists((ResourceId) nsObj, (CompiledPath) pathObj);
    }

    @SuppressWarnings("unchecked")
    public static void storageAccess(
            JitExecState state,
            MockWorld level,
            MockEntity exec,
            double x, double y, double z,
            Object nsObj,
            Object pathObj,
            int opOrdinal,
            Object valueExprObj,
            double scale,
            Object[] macroArgs,
            Object paramNamesObj
    ) {
        ResourceId ns = (ResourceId) nsObj;
        CompiledPath path = (CompiledPath) pathObj;
        StorageOpKind op = StorageOpKind.values()[opOrdinal];
        if (op == StorageOpKind.GET) {
            NbtValue v = level.getStoragePath(ns, path);
            if (v != null) {
                state.lastSuccess = true;
                state.lastResult = v.dataGetResult(scale);
            } else {
                state.lastSuccess = false;
                state.lastResult = 0;
            }
            return;
        }
        if (op == StorageOpKind.REMOVE) {
            boolean ok = level.modifyStoragePath(ns, path, StorageOpKind.REMOVE, null);
            state.lastSuccess = ok;
            state.lastResult = ok ? 1 : 0;
            return;
        }
        List<String> paramNames = (List<String>) paramNamesObj;
        NbtValue val = evalNbtExpr((NbtValueExpr) valueExprObj, level, exec, x, y, z, macroArgs, paramNames);
        if (val == null) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        boolean ok = level.modifyStoragePath(ns, path, op, val);
        state.lastSuccess = ok;
        state.lastResult = ok ? 1 : 0;
    }

    public static void commitStoreSink(
            MockWorld level,
            MockEntity exec,
            double x, double y, double z,
            Object sinkLocObj,
            Object numTypeObj,
            double scale,
            int val
    ) {
        StateLoc sink = (StateLoc) sinkLocObj;
        NumericType numType = (NumericType) numTypeObj;
        switch (sink) {
            case StateLoc.Score st -> {
                for (String h : resolveScoreHolders(st.slot().holder(), level, exec, x, y, z, null, List.of())) {
                    level.setScore(h, st.slot().objective(), val);
                }
            }
            case StateLoc.Storage st -> level.setStoragePath(st.ns(), st.path(), numType.boxScaled(val, scale));
            case StateLoc.EntityField ef -> {
                MockEntity e = resolveEntityRef(ef.entity(), level, exec, x, y, z);
                if (e != null) {
                    e.writeFieldUnchecked(ef.field(), numType.boxScaled(val, scale));
                    e.markDirtySync();
                }
            }
            case StateLoc.EntityPath ep -> {
                MockEntity e = resolveEntityRef(ep.entity(), level, exec, x, y, z);
                if (e != null) {
                    e.customData().put(ep.path().rawPath(), numType.boxScaled(val, scale));
                    e.markDirtySync();
                }
            }
            default -> {}
        }
    }

    // ---- Macro Argument Binding & Coercion ----

    @SuppressWarnings("unchecked")
    public static Object[] extractMacroArgs(
            MockWorld level,
            MockEntity exec,
            double x, double y, double z,
            Object descObj,
            Object[] callerArgs,
            Object callerParamNamesObj
    ) {
        SemanticToCfgLowerer.MacroCallDesc desc = (SemanticToCfgLowerer.MacroCallDesc) descObj;
        List<String> callerParams = (List<String>) callerParamNamesObj;
        List<String> targetParams = desc.targetParamNames();
        Object[] out = new Object[targetParams.size()];

        NbtValue.NbtCompound storageCmp = null;
        if (desc.argStorageNs() != null) {
            NbtValue raw = level.getStoragePath(desc.argStorageNs(), desc.argStoragePath() == null ? CompiledPath.ROOT : desc.argStoragePath());
            if (raw instanceof NbtValue.NbtCompound cmp) storageCmp = cmp;
        }
        NbtValue.NbtCompound entityCmp = null;
        if (desc.argEntityTarget() != null) {
            MockEntity ent = resolveEntityRef(desc.argEntityTarget(), level, exec, x, y, z);
            if (ent != null) {
                NbtValue raw = (desc.argEntityPath() == null || desc.argEntityPath().isEmpty())
                        ? ent.customData()
                        : MockWorld.readPath(ent.customData(), desc.argEntityPath());
                if (raw instanceof NbtValue.NbtCompound cmp) entityCmp = cmp;
            }
        }

        Map<String, Expr> boundMap = new LinkedHashMap<>();
        for (int i = 0; i < desc.boundArgNames().size() && i < desc.boundArgExprs().size(); i++) {
            boundMap.put(desc.boundArgNames().get(i), desc.boundArgExprs().get(i));
        }

        for (int i = 0; i < targetParams.size(); i++) {
            String name = targetParams.get(i);
            Expr bound = boundMap.get(name);
            if (bound != null) {
                out[i] = evalExpr(bound, level, exec, x, y, z, callerArgs, callerParams);
            } else if (storageCmp != null) {
                NbtValue nv = storageCmp.get(name);
                out[i] = nv == null ? null : nbtToJava(nv);
            } else if (entityCmp != null) {
                NbtValue nv = entityCmp.get(name);
                out[i] = nv == null ? null : nbtToJava(nv);
            }
        }
        return out;
    }

    public static int macroArgAsInt(Object[] args, int idx) {
        if (args == null || idx < 0 || idx >= args.length || args[idx] == null) return 0;
        Object v = args[idx];
        if (v instanceof Integer i) return i;
        if (v instanceof Number n) return n.intValue();
        if (v instanceof NbtValue nv) return nv.asInt();
        return Integer.parseInt(String.valueOf(v));
    }

    public static double macroArgAsDouble(Object[] args, int idx) {
        if (args == null || idx < 0 || idx >= args.length || args[idx] == null) return 0.0;
        Object v = args[idx];
        if (v instanceof Double d) return d;
        if (v instanceof Number n) return n.doubleValue();
        if (v instanceof NbtValue nv) return nv.asDouble();
        return Double.parseDouble(String.valueOf(v));
    }

    public static float macroArgAsFloat(Object[] args, int idx) {
        if (args == null || idx < 0 || idx >= args.length || args[idx] == null) return 0.0f;
        Object v = args[idx];
        if (v instanceof Float f) return f;
        if (v instanceof Number n) return n.floatValue();
        if (v instanceof NbtValue nv) return (float) nv.asDouble();
        return Float.parseFloat(String.valueOf(v));
    }

    public static String macroArgAsString(Object[] args, int idx) {
        if (args == null || idx < 0 || idx >= args.length || args[idx] == null) return "";
        Object v = args[idx];
        if (v instanceof String s) return s;
        if (v instanceof NbtValue nv) return nv.asString();
        return String.valueOf(v);
    }

    // ---- Visual/Audio, Per-Line Hybrid Macro, Opaque Barrier & Dynamic Macro Dispatch ----

    public static void invokeVisualAudio(JitExecState state, MockWorld level, int kindOrdinal, Object rawTextObj) {
        invokeOpaque(state, level, rawTextObj);
    }

    @SuppressWarnings("unchecked")
    public static void invokeMacroTemplateLine(
            JitExecState state,
            MockWorld level,
            Object rawTemplateObj,
            Object lineParamNamesObj,
            Object[] macroArgs,
            Object fnParamNamesObj
    ) {
        String expanded = (String) rawTemplateObj;
        List<String> lineParams = (List<String>) lineParamNamesObj;
        List<String> fnParams = (List<String>) fnParamNamesObj;
        for (int i = 0; i < lineParams.size(); i++) {
            String pname = lineParams.get(i);
            int idx = fnParams.indexOf(pname);
            if (macroArgs != null && idx >= 0 && idx < macroArgs.length && macroArgs[idx] != null) {
                Object val = macroArgs[idx];
                String str = (val instanceof NbtValue nv) ? nv.asString() : String.valueOf(val);
                expanded = expanded.replace("$(" + pname + ")", str);
            }
        }

        int shardIdx = Math.floorMod(expanded.hashCode(), CACHE_SHARDS);
        Map<String, IrFunction> shard = MACRO_LINE_CACHE[shardIdx];
        IrFunction parsed = shard.get(expanded);
        if (parsed != null) {
            MACRO_CACHE_HITS.incrementAndGet();
        } else {
            MACRO_CACHE_MISSES.incrementAndGet();
            Map<String, ObjectiveKind> objKinds = (state.runtimeHost instanceof TieredJitEngine eng)
                    ? eng.currentPack().objectiveKinds()
                    : Map.of();
            parsed = new McFunctionParser().parseFunction(ResourceId.of("mcfjit", "macro_line"), expanded, objKinds);
            shard.put(expanded, parsed);
        }

        // Fast path: single visual/audio or opaque intrinsic -> record directly!
        if (parsed.body().ops().size() == 1 && parsed.body().ops().get(0) instanceof IrOp.Intrinsic single) {
            if (single.desc().category() == OpDesc.OpCategory.VISUAL_AUDIO) {
                invokeVisualAudio(state, level, ((Expr.Const) single.args().get(0)).asInt(), ((Expr.Const) single.args().get(1)).value());
                return;
            }
            if (single.desc().category() == OpDesc.OpCategory.OPAQUE) {
                invokeOpaque(state, level, ((Expr.Const) single.args().get(0)).value());
                return;
            }
        }

        IrPack hostPack = (state.runtimeHost instanceof TieredJitEngine eng)
                ? eng.currentPack().toBuilder().addFunction(parsed).build()
                : IrPack.builder().addFunction(parsed).build();
        MockEntity exec = (MockEntity) state.matExecutor;
        AnchorKind anchor = AnchorKind.fromFlagBit(state.matAnchor);
        VanillaReferenceInterpreter interp = new VanillaReferenceInterpreter(hostPack);
        VanillaReferenceInterpreter.ExecResult res = interp.execute(
                parsed.id(), level, exec,
                state.matX, state.matY, state.matZ,
                state.matYaw, state.matPitch,
                state.matDimension, anchor, Map.of(),
                new VanillaReferenceInterpreter.ExecConfig(Math.max(1, state.remainingQuota + 1), Math.max(1, state.remainingForks))
        );
        state.lastSuccess = res.returnSuccess() || !res.hasReturned();
        state.lastResult = res.returnValue();
        if (res.hasReturned()) {
            state.hasReturned = true;
            state.returnSuccess = res.returnSuccess();
            state.returnValue = res.returnValue();
        }
    }

    public static void invokeOpaque(JitExecState state, MockWorld level, Object rawTextObj) {
        MockEntity exec = (MockEntity) state.matExecutor;
        AnchorKind anchor = AnchorKind.fromFlagBit(state.matAnchor);
        MockWorld.OpaqueRecord rec = new MockWorld.OpaqueRecord(
                (String) rawTextObj,
                exec != null ? exec.name() : null,
                state.matX, state.matY, state.matZ,
                state.matYaw, state.matPitch,
                state.matDimension,
                anchor
        );
        int[] res = level.recordOpaque(rec);
        state.lastSuccess = res[0] != 0;
        state.lastResult = res[1];
    }

    @SuppressWarnings("unchecked")
    public static void invokeDynamicMacro(
            JitExecState state,
            MockWorld level,
            Object descObj,
            Object[] callerArgs,
            Object callerParamNamesObj
    ) {
        if (!(state.runtimeHost instanceof TieredJitEngine engine)) return;
        SemanticToCfgLowerer.MacroCallDesc desc = (SemanticToCfgLowerer.MacroCallDesc) descObj;
        List<String> callerParams = (List<String>) callerParamNamesObj;
        MockEntity exec = (MockEntity) state.matExecutor;

        Map<String, Object> argMap = new LinkedHashMap<>();
        if (desc.argStorageNs() != null) {
            NbtValue raw = level.getStoragePath(desc.argStorageNs(), desc.argStoragePath() == null ? CompiledPath.ROOT : desc.argStoragePath());
            if (raw instanceof NbtValue.NbtCompound cmp) {
                for (var e : cmp.entries().entrySet()) argMap.put(e.getKey(), nbtToJava(e.getValue()));
            }
        }
        if (desc.argEntityTarget() != null) {
            MockEntity ent = resolveEntityRef(desc.argEntityTarget(), level, exec, state.matX, state.matY, state.matZ);
            if (ent != null) {
                NbtValue raw = (desc.argEntityPath() == null || desc.argEntityPath().isEmpty())
                        ? ent.customData()
                        : MockWorld.readPath(ent.customData(), desc.argEntityPath());
                if (raw instanceof NbtValue.NbtCompound cmp) {
                    for (var e : cmp.entries().entrySet()) argMap.put(e.getKey(), nbtToJava(e.getValue()));
                }
            }
        }
        for (int i = 0; i < desc.boundArgNames().size() && i < desc.boundArgExprs().size(); i++) {
            argMap.put(desc.boundArgNames().get(i),
                    evalExpr(desc.boundArgExprs().get(i), level, exec, state.matX, state.matY, state.matZ, callerArgs, callerParams));
        }

        AnchorKind anchor = AnchorKind.fromFlagBit(state.matAnchor);
        VanillaReferenceInterpreter interp = new VanillaReferenceInterpreter(engine.currentPack());
        VanillaReferenceInterpreter.ExecResult res = interp.execute(
                desc.target(), level, exec,
                state.matX, state.matY, state.matZ,
                state.matYaw, state.matPitch,
                state.matDimension, anchor, argMap,
                new VanillaReferenceInterpreter.ExecConfig(Math.max(0, state.remainingQuota), Math.max(0, state.remainingForks))
        );
        state.remainingQuota -= res.commandsExecuted();
        state.hasReturned = res.hasReturned();
        state.returnSuccess = res.returnSuccess();
        state.returnValue = res.returnValue();
    }

    // ---- Internal helpers ----

    private static MockEntity resolveEntityRef(EntityRef ref, MockWorld level, MockEntity exec, double x, double y, double z) {
        return resolveEntityRef(ref, level, exec, x, y, z, null, List.of());
    }

    private static MockEntity resolveEntityRef(
            EntityRef ref, MockWorld level, MockEntity exec,
            double x, double y, double z, Object[] macroArgs, List<String> paramNames
    ) {
        return switch (ref) {
            case EntityRef.Self ignored -> exec;
            case EntityRef.EntityLocal ignored -> exec;
            case EntityRef.SingleSelector ss -> {
                List<MockEntity> list = level.selectEntities(ss.selector(), exec, x, y, z, false);
                yield list.isEmpty() ? null : list.get(0);
            }
            case EntityRef.MacroEntity me -> {
                int idx = paramNames.indexOf(me.paramName());
                if (macroArgs == null || idx < 0 || idx >= macroArgs.length || macroArgs[idx] == null) yield null;
                Object v = macroArgs[idx];
                String targetName = (v instanceof NbtValue nv) ? nv.asString() : String.valueOf(v);
                List<MockEntity> all = level.allEntities();
                for (int i = 0; i < all.size(); i++) {
                    MockEntity e = all.get(i);
                    if (e.alive() && e.name().equals(targetName)) yield e;
                }
                yield null;
            }
        };
    }

    private static List<String> resolveScoreHolders(
            ScoreHolder holder, MockWorld level, MockEntity exec,
            double x, double y, double z, Object[] macroArgs, List<String> paramNames
    ) {
        return switch (holder) {
            case ScoreHolder.Named n -> List.of(n.name());
            case ScoreHolder.SelfEntity ignored -> exec == null ? List.of() : List.of(exec.name());
            case ScoreHolder.Selected sel -> level.selectEntities(sel.selector(), exec, x, y, z, true)
                    .stream().map(MockEntity::name).toList();
            case ScoreHolder.MacroHolder mh -> {
                int idx = paramNames.indexOf(mh.paramName());
                Object val = (macroArgs != null && idx >= 0 && idx < macroArgs.length) ? macroArgs[idx] : "";
                yield List.of(String.valueOf(val));
            }
        };
    }

    private static Object evalExpr(
            Expr expr, MockWorld level, MockEntity exec,
            double x, double y, double z, Object[] macroArgs, List<String> paramNames
    ) {
        return switch (expr) {
            case Expr.Const c -> (c.value() instanceof NbtValue nv) ? nv.deepCopy() : c.value();
            case Expr.MacroArg ma -> {
                int idx = paramNames.indexOf(ma.paramName());
                yield (macroArgs != null && idx >= 0 && idx < macroArgs.length) ? macroArgs[idx] : null;
            }
            case Expr.Load ld -> switch (ld.loc()) {
                case StateLoc.Score sc -> {
                    List<String> hs = resolveScoreHolders(sc.slot().holder(), level, exec, x, y, z, macroArgs, paramNames);
                    yield hs.isEmpty() ? 0 : level.getScore(hs.get(0), sc.slot().objective());
                }
                case StateLoc.Storage st -> {
                    NbtValue nv = level.getStoragePath(st.ns(), st.path());
                    yield nv == null ? null : nv.deepCopy();
                }
                default -> 0;
            };
            case Expr.Vec3 v -> new double[]{
                    asDouble(evalExpr(v.x(), level, exec, x, y, z, macroArgs, paramNames)),
                    asDouble(evalExpr(v.y(), level, exec, x, y, z, macroArgs, paramNames)),
                    asDouble(evalExpr(v.z(), level, exec, x, y, z, macroArgs, paramNames))
            };
            case Expr.NbtTemplate nt -> evalNbtExpr(nt.template(), level, exec, x, y, z, macroArgs, paramNames);
            default -> 0;
        };
    }

    private static NbtValue evalNbtExpr(
            NbtValueExpr expr, MockWorld level, MockEntity exec,
            double x, double y, double z, Object[] macroArgs, List<String> paramNames
    ) {
        return switch (expr) {
            case NbtValueExpr.Literal l -> l.value().deepCopy();
            case NbtValueExpr.FromStorage fs -> {
                NbtValue v = level.getStoragePath(fs.ns(), fs.path());
                yield v == null ? null : v.deepCopy();
            }
            case NbtValueExpr.FromEntity fe -> {
                MockEntity e = resolveEntityRef(fe.target(), level, exec, x, y, z);
                if (e == null) yield null;
                NbtValue v = MockWorld.readPath(e.customData(), fe.path());
                yield v == null ? null : v.deepCopy();
            }
            case NbtValueExpr.MacroParam mp -> {
                int idx = paramNames.indexOf(mp.paramName());
                Object v = (macroArgs != null && idx >= 0 && idx < macroArgs.length) ? macroArgs[idx] : null;
                yield toNbt(v);
            }
            case NbtValueExpr.MacroTemplateCompound c -> {
                NbtValue.NbtCompound cmp = new NbtValue.NbtCompound();
                for (var e : c.entries().entrySet()) {
                    NbtValue v = evalNbtExpr(e.getValue(), level, exec, x, y, z, macroArgs, paramNames);
                    if (v != null) cmp.put(e.getKey(), v);
                }
                yield cmp;
            }
            case NbtValueExpr.MacroTemplateList l -> {
                NbtValue.NbtList list = new NbtValue.NbtList();
                for (NbtValueExpr el : l.elements()) {
                    NbtValue v = evalNbtExpr(el, level, exec, x, y, z, macroArgs, paramNames);
                    if (v != null) list.add(v);
                }
                yield list;
            }
            case NbtValueExpr.None ignored -> null;
        };
    }

    private static Object nbtToJava(NbtValue v) {
        return switch (v) {
            case NbtValue.NbtInt i -> i.value();
            case NbtValue.NbtByte b -> (int) b.value();
            case NbtValue.NbtShort s -> (int) s.value();
            case NbtValue.NbtLong l -> l.value();
            case NbtValue.NbtFloat f -> (double) f.value();
            case NbtValue.NbtDouble d -> d.value();
            case NbtValue.NbtString s -> s.value();
            default -> v.deepCopy();
        };
    }

    private static NbtValue toNbt(Object v) {
        if (v == null) return new NbtValue.NbtString("");
        if (v instanceof NbtValue nv) return nv.deepCopy();
        if (v instanceof Integer i) return new NbtValue.NbtInt(i);
        if (v instanceof Long l) return new NbtValue.NbtLong(l);
        if (v instanceof Double d) return new NbtValue.NbtDouble(d);
        if (v instanceof Float f) return new NbtValue.NbtFloat(f);
        if (v instanceof Boolean b) return NbtValue.NbtByte.of(b);
        return new NbtValue.NbtString(String.valueOf(v));
    }

    private static int asInt(Object v) {
        if (v == null) return 0;
        if (v instanceof Number n) return n.intValue();
        if (v instanceof Boolean b) return b ? 1 : 0;
        if (v instanceof NbtValue nv) return nv.asInt();
        return Integer.parseInt(String.valueOf(v));
    }

    private static double asDouble(Object v) {
        if (v == null) return 0.0;
        if (v instanceof Number n) return n.doubleValue();
        if (v instanceof NbtValue nv) return nv.asDouble();
        return Double.parseDouble(String.valueOf(v));
    }

    // === PREDICATE IR V2 ===

    public static boolean evalPredicateInline(
            JitExecState state,
            MockWorld level,
            MockEntity exec,
            double x, double y, double z,
            String json
    ) {
        return level.evalInlinePredicateFallback(json, exec);
    }

    public static int predDayTime(MockWorld level, Object periodObj) {
        long period = ((Number) periodObj).longValue();
        long dt = level.dayTime();
        return (int) (period > 0L ? (dt % period) : dt);
    }

    public static boolean predIsRaining(MockWorld level) {
        return level.isRaining();
    }

    public static boolean predIsThundering(MockWorld level) {
        return level.isThundering();
    }

    public static boolean predRandomChance(MockWorld level, float chance) {
        return level.nextRandomFloat() < chance;
    }

    public static int predRoundScaled(int val, float scale) {
        return Math.round(val * scale);
    }

    @SuppressWarnings("unchecked")
    public static boolean predBiomeMatches(MockWorld level, double x, double y, double z, Object biomeSpecsObj) {
        return level.matchesBiomes(x, y, z, (List<String>) biomeSpecsObj);
    }

    public static boolean predBlockMatches(
            JitExecState state, MockWorld level, double x, double y, double z, Object specObj
    ) {
        return level.matchesBlockSet(x, y, z, (com.mcfjit.ir.parser.PredicateLowerer.BlockSetSpec) specObj);
    }

    public static int predLightLevel(MockWorld level, double x, double y, double z) {
        return level.getLightLevel(x, y, z);
    }

    public static boolean predCanSeeSky(MockWorld level, double x, double y, double z) {
        return level.canSeeSky(x, y, z);
    }

    public static boolean predIsSmokey(MockWorld level, double x, double y, double z, boolean expected) {
        return level.isSmokey(x, y, z, expected);
    }

    public static boolean predEntityType(MockWorld level, MockEntity exec, Object specObj) {
        return level.matchesEntityTypeSpec(exec, (com.mcfjit.ir.parser.PredicateLowerer.EntityTypeSpec) specObj);
    }

    public static boolean predEntityFlags(MockEntity exec, int reqMask, int expMask) {
        return MockWorld.matchesEntityFlags(exec, reqMask, expMask);
    }

    public static boolean predEntityNbt(MockEntity exec, String snbt) {
        return MockWorld.matchesEntityNbt(exec, snbt);
    }

    public static boolean predEntityDistance(MockEntity exec, double ox, double oy, double oz, Object specObj) {
        if (exec == null) return false;
        var spec = (com.mcfjit.ir.parser.PredicateLowerer.DistanceSpec) specObj;
        return spec.matches(ox, oy, oz, exec.x(), exec.y(), exec.z());
    }

    public static boolean predPlayerGamemode(MockEntity exec, int mask) {
        return MockWorld.matchesPlayerGamemode(exec, mask);
    }

    @SuppressWarnings("unchecked")
    public static boolean predEntityEffects(MockEntity exec, Object effectIdsObj) {
        return MockWorld.matchesEntityEffects(exec, (List<String>) effectIdsObj);
    }
}
