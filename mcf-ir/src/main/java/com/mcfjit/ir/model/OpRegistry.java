package com.mcfjit.ir.model;

import com.mcfjit.ir.analysis.EffectAnalyzer;
import com.mcfjit.ir.analysis.EffectSummary;
import com.mcfjit.ir.analysis.EntityEffect;
import com.mcfjit.ir.analysis.ScoreEffect;
import com.mcfjit.ir.analysis.StorageEffect;
import com.mcfjit.ir.model.OpDesc.ArgKind;
import com.mcfjit.ir.model.OpDesc.OpCategory;

import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Central declarative table of {@link OpDesc} intrinsics and queries for Orthogonal IR v2.
 * <p>
 * Supports dynamic registration via {@link #register(OpDesc)} so new Minecraft commands or
 * custom domain intrinsics work automatically with {@code EffectAnalyzer}, {@code LicmPass},
 * {@code Mem2RegAndDsePass}, {@code RedundantFenceElimPass}, {@code SemanticToCfgLowerer},
 * and {@code McfBytecodeCompiler} without modifying compiler internals.
 */
public final class OpRegistry {

    private static final Map<String, OpDesc> REGISTRY = new ConcurrentHashMap<>();

    private OpRegistry() {}

    public static OpDesc register(OpDesc desc) {
        Objects.requireNonNull(desc, "desc");
        REGISTRY.put(desc.name(), desc);
        return desc;
    }

    public static OpDesc lookup(String name) {
        return REGISTRY.get(name);
    }

    public static Map<String, OpDesc> all() {
        return Collections.unmodifiableMap(REGISTRY);
    }

    // ---- Helper extractors for declarative EffectFns ----

    @SuppressWarnings("unchecked")
    private static <T> T constArg(List<Expr> args, int idx, Class<T> type) {
        if (idx >= args.size()) return null;
        if (args.get(idx) instanceof Expr.Const c && type.isInstance(c.value())) {
            return type.cast(c.value());
        }
        return null;
    }

    // ---- 1. Explicit Synchronization Fence (Replaces EntityFieldBatchWrite!) ----

    /**
     * Explicit entity dirty-sync fence: {@code args = [EntityRef (CONST_OBJ)]} or {@code [Entity (ENTITY)]}.
     * {@code RedundantFenceElimPass} removes any {@code ENTITY_SYNC(e)} post-dominated by another
     * {@code ENTITY_SYNC(e)} with no intervening read/observer/barrier — achieving 100% batch coalescing
     * without a dedicated batch IR node!
     */
    public static final OpDesc ENTITY_SYNC = register(OpDesc.builder("entity.sync", "syncEntity")
            .category(OpCategory.FENCE)
            .returnType(ValueType.VOID)
            .argKinds(ArgKind.CONST_OBJ)
            .needsLevel(true).needsExecutor(true).needsPos(true).needsMacroContext(true)
            .countsQuota(false).producesResult(false)
            .effectFn((args, pack) -> {
                EntityRef ref = constArg(args, 0, EntityRef.class);
                return EffectAnalyzer.entityRefResolutionEffect(ref);
            })
            .build());

    /**
     * Fast-path entity sync operating directly on an already-resolved {@code Entity} local (zero selector lookup!).
     * {@code args = [Entity]}.
     */
    public static final OpDesc ENTITY_LOCAL_SYNC = register(OpDesc.builder("entity.local_sync", "syncEntityLocal")
            .category(OpCategory.FENCE)
            .returnType(ValueType.VOID)
            .argKinds(ArgKind.ENTITY)
            .countsQuota(false).producesResult(false)
            .effect(EffectSummary.PURE)
            .build());

    // ---- 2. Entity Resolution & Actions ----

    /** Resolves an {@link EntityRef} ({@code SingleSelector} or {@code MacroEntity}) into an {@code Entity} local. */
    public static final OpDesc RESOLVE_ENTITY = register(OpDesc.builder("entity.resolve", "resolveEntity")
            .category(OpCategory.QUERY)
            .returnType(ValueType.ENTITY)
            .argKinds(ArgKind.CONST_OBJ)
            .needsLevel(true).needsExecutor(true).needsPos(true).needsMacroContext(true)
            .countsQuota(false).producesResult(false).queryCost(20)
            .effectFn((args, pack) -> {
                EntityRef ref = constArg(args, 0, EntityRef.class);
                return ref == null ? EffectSummary.PURE : EffectAnalyzer.entityRefResolutionEffect(ref);
            })
            .build());

    /** {@code tp / teleport <target> <x> <y> <z> [<yaw> <pitch>]} */
    public static final OpDesc ENTITY_TELEPORT = register(OpDesc.builder("entity.teleport", "teleportEntity")
            .category(OpCategory.ACTION)
            .returnType(ValueType.VOID)
            .argKinds(ArgKind.CONST_OBJ, ArgKind.DOUBLE, ArgKind.DOUBLE, ArgKind.DOUBLE, ArgKind.FLOAT, ArgKind.FLOAT, ArgKind.BOOL)
            .needsState(true).needsLevel(true).needsExecutor(true).needsPos(true).needsMacroContext(true)
            .countsQuota(true).producesResult(true)
            .effectFn((args, pack) -> {
                EntityRef ref = constArg(args, 0, EntityRef.class);
                Boolean hasRot = constArg(args, 6, Boolean.class);
                long fMask = EntityFieldId.ALL_POS_MASK | (Boolean.TRUE.equals(hasRot) ? EntityFieldId.ALL_ROT_MASK : 0L);
                EntityEffect ee = EntityEffect.writeFields(
                        ref != null ? EffectAnalyzer.entityRefTypeMask(ref) : -1L,
                        fMask,
                        ref == null || EffectAnalyzer.isNonSelf(ref));
                return EffectAnalyzer.entityRefResolutionEffect(ref)
                        .merge(new EffectSummary(StateLoc.CTX_DIM_MASK, 0, ScoreEffect.NONE, StorageEffect.NONE, ee,
                                false, false, false, false));
            })
            .build());

    /** {@code execute summon <entity_type> run ...} -> spawned Entity (or null on failure). */
    public static final OpDesc SUMMON_ENTITY = register(OpDesc.builder("entity.summon", "summonEntity")
            .category(OpCategory.ACTION)
            .returnType(ValueType.ENTITY)
            .argKinds(ArgKind.CONST_OBJ)
            .needsState(true).needsLevel(true).needsPos(true)
            .countsQuota(false).producesResult(false)
            .effectFn((args, pack) -> {
                ResourceId typeId = constArg(args, 0, ResourceId.class);
                EntityEffect ee = typeId != null
                        ? EntityEffect.spawnType(SelectorPlan.typeBit(typeId.toString()))
                        : EntityEffect.SPAWN;
                return new EffectSummary(StateLoc.CTX_POS_MASK | StateLoc.CTX_DIM_MASK, 0,
                        ScoreEffect.NONE, StorageEffect.NONE, ee, false, false, false, false);
            })
            .build());

    /** MC 1.21.2+ {@code /rotate <target> <yaw> <pitch>} (exact relative/absolute rotation). */
    public static final OpDesc ENTITY_ROTATE = register(OpDesc.builder("entity.rotate", "rotateEntity")
            .category(OpCategory.ACTION)
            .returnType(ValueType.VOID)
            .argKinds(ArgKind.CONST_OBJ, ArgKind.FLOAT, ArgKind.FLOAT, ArgKind.BOOL, ArgKind.BOOL)
            .needsState(true).needsLevel(true).needsExecutor(true).needsPos(true).needsMacroContext(true)
            .countsQuota(true).producesResult(true)
            .effectFn((args, pack) -> {
                EntityRef ref = constArg(args, 0, EntityRef.class);
                EntityEffect ee = EntityEffect.writeFields(
                        ref != null ? EffectAnalyzer.entityRefTypeMask(ref) : -1L,
                        EntityFieldId.ALL_ROT_MASK,
                        ref == null || EffectAnalyzer.isNonSelf(ref));
                return EffectAnalyzer.entityRefResolutionEffect(ref)
                        .merge(new EffectSummary(0, 0, ScoreEffect.NONE, StorageEffect.NONE, ee,
                                false, false, false, false));
            })
            .build());

    /** {@code /kill [<target>]} — mutates death-related criterion scores and may fire player/entity death callbacks. */
    public static final OpDesc ENTITY_KILL = register(OpDesc.builder("entity.kill", "killEntities")
            .category(OpCategory.ACTION)
            .returnType(ValueType.VOID)
            .argKinds(ArgKind.CONST_OBJ)
            .needsState(true).needsLevel(true).needsExecutor(true).needsPos(true).needsMacroContext(true)
            .countsQuota(true).producesResult(true)
            .effectFn((args, pack) -> {
                EntityRef ref = constArg(args, 0, EntityRef.class);
                EffectSummary resEff = EffectAnalyzer.entityRefResolutionEffect(ref);
                return resEff.merge(EffectSummary.callbackCapable(resEff.ctxReadMask() | StateLoc.CTX_DIM_MASK));
            })
            .build());

    /** {@code execute if/unless function <id|#tag>} -> boolean (true iff callee returned non-zero). */
    public static final OpDesc CALL_FUNCTION_PRED = register(OpDesc.builder("query.call_function", "evalFunctionPredicate")
            .category(OpCategory.ACTION)
            .returnType(ValueType.BOOL)
            .argKinds(ArgKind.CONST_OBJ)
            .needsState(true).needsLevel(true)
            .materializeCtx(true).countsQuota(false).producesResult(false).queryCost(100)
            .effect(EffectSummary.OPAQUE_BARRIER)
            .build());

    /** {@code data get entity <target> <field> [scale]} -> int */
    public static final OpDesc ENTITY_FIELD_READ = register(OpDesc.builder("entity.field_read", "readEntityField")
            .category(OpCategory.ACTION)
            .returnType(ValueType.INT)
            .argKinds(ArgKind.CONST_OBJ, ArgKind.CONST_OBJ, ArgKind.DOUBLE)
            .needsState(true).needsLevel(true).needsExecutor(true).needsPos(true).needsMacroContext(true)
            .countsQuota(true).producesResult(true)
            .effectFn((args, pack) -> {
                EntityRef ref = constArg(args, 0, EntityRef.class);
                EntityFieldId field = constArg(args, 1, EntityFieldId.class);
                long tMask = ref != null ? EffectAnalyzer.entityRefTypeMask(ref) : -1L;
                long fMask = field != null ? field.bitMask() : -1L;
                boolean nonSelf = ref == null || EffectAnalyzer.isNonSelf(ref);
                EntityEffect ee = (field == EntityFieldId.TAGS || field == null)
                        ? EntityEffect.readSelector(tMask, java.util.Set.of(), true, fMask, nonSelf)
                        : EntityEffect.readFields(tMask, fMask, nonSelf);
                return EffectAnalyzer.entityRefResolutionEffect(ref)
                        .merge(new EffectSummary(0, 0, ScoreEffect.NONE, StorageEffect.NONE, ee,
                                false, false, false, false));
            })
            .build());

    // ---- 3. Scoreboard Intrinsics (Complex / Non-Assignment Operations) ----

    /** {@code scoreboard players get <slot>} (captures exact presence &amp; value into lastSuccess/lastResult). */
    public static final OpDesc SCORE_GET = register(OpDesc.builder("score.get", "scoreGet")
            .category(OpCategory.ACTION)
            .returnType(ValueType.VOID)
            .argKinds(ArgKind.CONST_OBJ)
            .needsState(true).needsLevel(true).needsExecutor(true).needsPos(true).needsMacroContext(true)
            .countsQuota(true).producesResult(true)
            .effectFn((args, pack) -> {
                ScoreSlot slot = constArg(args, 0, ScoreSlot.class);
                return slot != null ? new StateLoc.Score(slot).readEffect(pack) : EffectSummary.OPAQUE_BARRIER;
            })
            .build());

    /** {@code scoreboard players reset <slot>} */
    public static final OpDesc SCORE_RESET = register(OpDesc.builder("score.reset", "scoreReset")
            .category(OpCategory.ACTION)
            .returnType(ValueType.VOID)
            .argKinds(ArgKind.CONST_OBJ)
            .needsState(true).needsLevel(true).needsExecutor(true).needsPos(true).needsMacroContext(true)
            .countsQuota(true).producesResult(true)
            .effectFn((args, pack) -> {
                ScoreSlot slot = constArg(args, 0, ScoreSlot.class);
                return slot != null ? new StateLoc.Score(slot).writeEffect(pack) : EffectSummary.OPAQUE_BARRIER;
            })
            .build());

    /** {@code scoreboard players enable <slot>} */
    public static final OpDesc SCORE_ENABLE = register(OpDesc.builder("score.enable", "scoreEnable")
            .category(OpCategory.ACTION)
            .returnType(ValueType.VOID)
            .argKinds(ArgKind.CONST_OBJ)
            .needsState(true).needsLevel(true).needsExecutor(true).needsPos(true).needsMacroContext(true)
            .countsQuota(true).producesResult(true)
            .effectFn((args, pack) -> {
                ScoreSlot slot = constArg(args, 0, ScoreSlot.class);
                return slot != null ? new StateLoc.Score(slot).writeEffect(pack) : EffectSummary.OPAQUE_BARRIER;
            })
            .build());

    /** {@code scoreboard players operation <dst> /= <rhs>} (guarded floorDiv; no-op + fail on rhs == 0). */
    public static final OpDesc SCORE_DIV = register(OpDesc.builder("score.div", "scoreDiv")
            .category(OpCategory.ACTION)
            .returnType(ValueType.VOID)
            .argKinds(ArgKind.CONST_OBJ, ArgKind.INT)
            .needsState(true).needsLevel(true).needsExecutor(true)
            .countsQuota(true).producesResult(true)
            .effectFn((args, pack) -> {
                ScoreSlot slot = constArg(args, 0, ScoreSlot.class);
                if (slot == null) return EffectSummary.OPAQUE_BARRIER;
                StateLoc loc = new StateLoc.Score(slot);
                return loc.readEffect(pack).merge(loc.writeEffect(pack));
            })
            .build());

    /** {@code scoreboard players operation <dst> %= <rhs>} (guarded floorMod; no-op + fail on rhs == 0). */
    public static final OpDesc SCORE_MOD = register(OpDesc.builder("score.mod", "scoreMod")
            .category(OpCategory.ACTION)
            .returnType(ValueType.VOID)
            .argKinds(ArgKind.CONST_OBJ, ArgKind.INT)
            .needsState(true).needsLevel(true).needsExecutor(true)
            .countsQuota(true).producesResult(true)
            .effectFn((args, pack) -> {
                ScoreSlot slot = constArg(args, 0, ScoreSlot.class);
                if (slot == null) return EffectSummary.OPAQUE_BARRIER;
                StateLoc loc = new StateLoc.Score(slot);
                return loc.readEffect(pack).merge(loc.writeEffect(pack));
            })
            .build());

    /** {@code scoreboard players operation <a> >< <b>} */
    public static final OpDesc SCORE_SWAP = register(OpDesc.builder("score.swap", "scoreSwap")
            .category(OpCategory.ACTION)
            .returnType(ValueType.VOID)
            .argKinds(ArgKind.CONST_OBJ, ArgKind.CONST_OBJ)
            .needsState(true).needsLevel(true).needsExecutor(true)
            .countsQuota(true).producesResult(true)
            .effectFn((args, pack) -> {
                ScoreSlot a = constArg(args, 0, ScoreSlot.class);
                ScoreSlot b = constArg(args, 1, ScoreSlot.class);
                if (a == null || b == null) return EffectSummary.OPAQUE_BARRIER;
                StateLoc la = new StateLoc.Score(a);
                StateLoc lb = new StateLoc.Score(b);
                return la.readEffect(pack).merge(la.writeEffect(pack)).merge(lb.readEffect(pack)).merge(lb.writeEffect(pack));
            })
            .build());

    /** Fallback for multi-target {@code @e[...]} or {@code $(macro)} score holders. */
    public static final OpDesc SCORE_OP_COMPLEX = register(OpDesc.builder("score.op_complex", "scoreOpComplex")
            .category(OpCategory.ACTION)
            .returnType(ValueType.VOID)
            .argKinds(ArgKind.CONST_OBJ, ArgKind.INT, ArgKind.CONST_OBJ)
            .needsState(true).needsLevel(true).needsExecutor(true).needsPos(true).needsMacroContext(true)
            .countsQuota(true).producesResult(true)
            .effectFn((args, pack) -> {
                ScoreSlot dst = constArg(args, 0, ScoreSlot.class);
                Integer opOrd = constArg(args, 1, Integer.class);
                Expr rhsExpr = constArg(args, 2, Expr.class);
                if (dst == null || opOrd == null) return EffectSummary.OPAQUE_BARRIER;
                ScoreArithKind kind = ScoreArithKind.values()[opOrd];
                StateLoc dstLoc = new StateLoc.Score(dst);
                EffectSummary eff = (kind == ScoreArithKind.GET)
                        ? dstLoc.readEffect(pack)
                        : ((kind == ScoreArithKind.SET || kind == ScoreArithKind.ASSIGN || kind == ScoreArithKind.RESET)
                                ? dstLoc.writeEffect(pack)
                                : dstLoc.readEffect(pack).merge(dstLoc.writeEffect(pack)));
                if (rhsExpr != null) {
                    eff = eff.merge(EffectAnalyzer.analyzeExprStatic(rhsExpr, pack));
                    if (kind == ScoreArithKind.SWAP && rhsExpr instanceof Expr.Load ld && ld.loc() instanceof StateLoc.Score sr) {
                        eff = eff.merge(sr.writeEffect(pack));
                    }
                }
                return eff;
            })
            .build());

    // ---- 4. Command Storage Intrinsics ----

    /** {@code data get/set/merge/append/prepend/remove storage <ns> <path> ...} */
    public static final OpDesc STORAGE_ACCESS = register(OpDesc.builder("storage.access", "storageAccess")
            .category(OpCategory.ACTION)
            .returnType(ValueType.VOID)
            .argKinds(ArgKind.CONST_OBJ, ArgKind.CONST_OBJ, ArgKind.INT, ArgKind.CONST_OBJ, ArgKind.DOUBLE)
            .needsState(true).needsLevel(true).needsExecutor(true).needsPos(true).needsMacroContext(true)
            .countsQuota(true).producesResult(true)
            .effectFn((args, pack) -> {
                ResourceId ns = constArg(args, 0, ResourceId.class);
                ResourceIdTemplate nsTpl = constArg(args, 0, ResourceIdTemplate.class);
                CompiledPath path = constArg(args, 1, CompiledPath.class);
                Integer opOrd = constArg(args, 2, Integer.class);
                NbtValueExpr val = constArg(args, 3, NbtValueExpr.class);
                if ((ns == null && nsTpl == null) || path == null || opOrd == null) return EffectSummary.OPAQUE_BARRIER;
                StorageOpKind kind = StorageOpKind.values()[opOrd];
                StorageEffect ste;
                if (nsTpl != null) {
                    ste = (kind == StorageOpKind.GET) ? StorageEffect.READ_ALL : StorageEffect.ALL;
                } else {
                    ste = (kind == StorageOpKind.GET) ? StorageEffect.read(ns, path) : StorageEffect.write(ns, path);
                }
                EffectSummary acc = new EffectSummary(0, 0, ScoreEffect.NONE, ste, EntityEffect.NONE, false, false, false, false);
                if (val != null) acc = acc.merge(EffectAnalyzer.analyzeNbtExpr(val));
                return acc;
            })
            .build());

    // ---- 5. Declarative Pure / Read-Only Queries (Used in Expr.Query & ConditionCostReorderPass!) ----

    /** {@code execute if block <x> <y> <z> <matcher>} -> boolean (uses 16^3 LevelChunkSection cache via JitExecState) */
    public static final OpDesc BLOCK_MATCHES = register(OpDesc.builder("query.block_matches", "checkBlock")
            .category(OpCategory.QUERY)
            .returnType(ValueType.BOOL)
            .argKinds(ArgKind.DOUBLE, ArgKind.DOUBLE, ArgKind.DOUBLE, ArgKind.CONST_OBJ)
            .needsState(true).needsLevel(true).countsQuota(false).queryCost(15)
            .effect(new EffectSummary(StateLoc.CTX_DIM_MASK, 0, ScoreEffect.NONE, StorageEffect.NONE, EntityEffect.NONE,
                    true, false, false, false))
            .build());

    /** Parameterized macro {@code $execute if/unless block <x> <y> <z> $(matcher)} -> boolean (non-barrier pure block read!) */
    public static final OpDesc BLOCK_MATCHES_DYNAMIC = register(OpDesc.builder("query.block_matches_dynamic", "checkBlockDynamic")
            .category(OpCategory.QUERY)
            .returnType(ValueType.BOOL)
            .argKinds(ArgKind.DOUBLE, ArgKind.DOUBLE, ArgKind.DOUBLE, ArgKind.STRING)
            .needsState(true).needsLevel(true).countsQuota(false).queryCost(18)
            .effect(new EffectSummary(StateLoc.CTX_DIM_MASK, 0, ScoreEffect.NONE, StorageEffect.NONE, EntityEffect.NONE,
                    true, false, false, false))
            .build());

    /** {@code execute if entity <selector>} -> int (exact match count!) */
    public static final OpDesc ENTITY_COUNT = register(OpDesc.builder("query.entity_count", "countEntities")
            .category(OpCategory.QUERY)
            .returnType(ValueType.INT)
            .argKinds(ArgKind.CONST_OBJ)
            .needsLevel(true).needsExecutor(true).needsPos(true).countsQuota(false).queryCost(60)
            .effectFn((args, pack) -> {
                SelectorPlan sel = constArg(args, 0, SelectorPlan.class);
                return sel != null ? EffectAnalyzer.selectorReadEffect(sel) : EffectSummary.OPAQUE_BARRIER;
            })
            .build());

    /** {@code execute if predicate <id>} -> boolean */
    public static final OpDesc PREDICATE_EVAL = register(OpDesc.builder("query.predicate_eval", "evalPredicateById")
            .category(OpCategory.QUERY)
            .returnType(ValueType.BOOL)
            .argKinds(ArgKind.CONST_OBJ)
            .needsState(true).needsLevel(true).needsExecutor(true).needsPos(true).countsQuota(false).queryCost(35)
            .effectFn((args, pack) -> {
                ResourceId predId = constArg(args, 0, ResourceId.class);
                if (predId == null || pack == null) return EffectSummary.OPAQUE_BARRIER;
                PredExpr expr = pack.predicate(predId);
                return expr != null ? EffectAnalyzer.analyzePredicate(expr, pack) : EffectSummary.OPAQUE_BARRIER;
            })
            .build());

    /** {@code execute if items entity <ref> <slotSpec> <itemPred>} -> int (match count!) */
    public static final OpDesc ITEMS_MATCH_ENTITY = register(OpDesc.builder("query.items_match_entity", "checkEntityItems")
            .category(OpCategory.QUERY)
            .returnType(ValueType.INT)
            .argKinds(ArgKind.CONST_OBJ, ArgKind.STRING, ArgKind.STRING)
            .needsLevel(true).needsExecutor(true).needsPos(true).countsQuota(false).queryCost(25)
            .effectFn((args, pack) -> {
                EntityRef ref = constArg(args, 0, EntityRef.class);
                EntityEffect ee = EntityEffect.readFields(
                        ref != null ? EffectAnalyzer.entityRefTypeMask(ref) : -1L,
                        -1L,
                        ref == null || EffectAnalyzer.isNonSelf(ref));
                return EffectAnalyzer.entityRefResolutionEffect(ref)
                        .merge(new EffectSummary(0, 0, ScoreEffect.NONE, StorageEffect.NONE, ee,
                                false, false, false, false));
            })
            .build());

    /** {@code execute if items block <x> <y> <z> <slotSpec> <itemPred>} -> int (match count!) */
    public static final OpDesc ITEMS_MATCH_BLOCK = register(OpDesc.builder("query.items_match_block", "checkBlockItems")
            .category(OpCategory.QUERY)
            .returnType(ValueType.INT)
            .argKinds(ArgKind.DOUBLE, ArgKind.DOUBLE, ArgKind.DOUBLE, ArgKind.STRING, ArgKind.STRING)
            .needsLevel(true).countsQuota(false).queryCost(25)
            .effect(new EffectSummary(StateLoc.CTX_DIM_MASK, 0, ScoreEffect.NONE, StorageEffect.NONE, EntityEffect.NONE,
                    true, false, false, false))
            .build());

    /**
     * {@code execute if loaded <x> <y> <z>} &rarr; boolean matching Vanilla {@code ExecuteCommand.isChunkLoaded}
     * ({@code FullChunkStatus.ENTITY_TICKING && level.areEntitiesLoaded}, no vertical world-bounds restriction).
     */
    public static final OpDesc CHUNK_LOADED = register(OpDesc.builder("query.chunk_loaded", "isChunkLoaded")
            .category(OpCategory.QUERY)
            .returnType(ValueType.BOOL)
            .argKinds(ArgKind.DOUBLE, ArgKind.DOUBLE, ArgKind.DOUBLE)
            .needsLevel(true).countsQuota(false).queryCost(10)
            .effect(new EffectSummary(StateLoc.CTX_DIM_MASK, 0, ScoreEffect.NONE, StorageEffect.NONE, EntityEffect.NONE,
                    true, false, false, false))
            .build());

    /**
     * Explicit-level in-bounds loaded check ({@code level.isLoaded(pos)}) used by
     * {@code entity_properties.predicate.location} ({@code can_see_sky}) so vertical build bounds
     * and chunk presence are queried against {@code entity.level()} instead of caller's {@code L_LEVEL}.
     * {@code args = [level (LEVEL), x (DOUBLE), y (DOUBLE), z (DOUBLE)] -> BOOL}.
     */
    public static final OpDesc LEVEL_CHUNK_LOADED = register(OpDesc.builder("query.level_chunk_loaded", "isPosLoaded")
            .category(OpCategory.QUERY)
            .returnType(ValueType.BOOL)
            .argKinds(ArgKind.LEVEL, ArgKind.DOUBLE, ArgKind.DOUBLE, ArgKind.DOUBLE)
            .needsLevel(false).countsQuota(false).queryCost(10)
            .effect(new EffectSummary(0, 0, ScoreEffect.NONE, StorageEffect.NONE, EntityEffect.NONE,
                    true, false, false, false))
            .build());

    /**
     * {@code BlockPosArgument.getLoadedBlockPos} guard ({@code level.isLoaded(pos)} = in world bounds &amp;&amp; chunk present)
     * used by {@code execute unless block} and {@code execute unless biome}.
     */
    public static final OpDesc POS_LOADED_IN_BOUNDS = register(OpDesc.builder("query.pos_loaded", "isPosLoaded")
            .category(OpCategory.QUERY)
            .returnType(ValueType.BOOL)
            .argKinds(ArgKind.DOUBLE, ArgKind.DOUBLE, ArgKind.DOUBLE)
            .needsLevel(true).countsQuota(false).queryCost(8)
            .effect(new EffectSummary(StateLoc.CTX_DIM_MASK, 0, ScoreEffect.NONE, StorageEffect.NONE, EntityEffect.NONE,
                    true, false, false, false))
            .build());

    /**
     * Tri-state pre-parsed Vanilla {@code BlockPredicateArgument.Result} evaluation for block predicates containing
     * block-entity NBT (e.g. {@code execute if/unless block ~ ~ ~ chest{Items:[...]}}):
     * returns {@code -1} if position is unloaded/out-of-bounds, {@code 0} on mismatch, {@code 1} on match.
     * {@code args = [x (DOUBLE), y (DOUBLE), z (DOUBLE), preParsedBlockPredicate (CONST_OBJ)] -> INT}.
     */
    public static final OpDesc BLOCK_PREDICATE_EVAL = register(OpDesc.builder("query.block_predicate_eval", "matchesBlockPredicate")
            .category(OpCategory.QUERY)
            .returnType(ValueType.INT)
            .argKinds(ArgKind.DOUBLE, ArgKind.DOUBLE, ArgKind.DOUBLE, ArgKind.CONST_OBJ)
            .needsLevel(true).countsQuota(false).queryCost(25)
            .effect(new EffectSummary(StateLoc.CTX_DIM_MASK, 0, ScoreEffect.NONE, StorageEffect.NONE, EntityEffect.NONE,
                    true, false, false, false))
            .build());

    /**
     * Tri-state {@code execute if/unless score <holder> <obj> matches <range>} check with exact Vanilla
     * single-entity resolution &amp; missing-objective error abort semantics (and single resolution for {@code @r}):
     * returns {@code -1} if holder resolves to != 1 entity (or null {@code @s}) or objective is missing,
     * {@code 0} if score is absent or out of range, {@code 1} if in range.
     * {@code args = [ScoreHolder (CONST_OBJ), objective (STRING), ScoreRange (CONST_OBJ)] -> INT}.
     */
    public static final OpDesc SCORE_MATCHES_CHECK = register(OpDesc.builder("query.score_matches_check", "checkScoreMatches")
            .category(OpCategory.QUERY)
            .returnType(ValueType.INT)
            .argKinds(ArgKind.CONST_OBJ, ArgKind.STRING, ArgKind.CONST_OBJ)
            .needsLevel(true).needsExecutor(true).needsPos(true).countsQuota(false).queryCost(25)
            .effectFn((args, pack) -> scoreHolderCheckEffect(
                    constArg(args, 0, ScoreHolder.class),
                    constArg(args, 1, String.class), pack))
            .build());

    /**
     * Tri-state {@code execute if/unless score <lhs> <lObj> <op> <rhs> <rObj>} comparison with exact Vanilla
     * single-entity resolution &amp; missing-objective error abort semantics:
     * returns {@code -1} if either holder resolves to != 1 entity (or null {@code @s}) or either objective is missing,
     * {@code 0} if either score is absent or comparison is false, {@code 1} if comparison holds.
     * {@code args = [lhsHolder (CONST_OBJ), lObj (STRING), cmpOrdinal (INT), rhsHolder (CONST_OBJ), rObj (STRING)] -> INT}.
     */
    public static final OpDesc SCORE_COMPARE_CHECK = register(OpDesc.builder("query.score_compare_check", "checkScoreCompare")
            .category(OpCategory.QUERY)
            .returnType(ValueType.INT)
            .argKinds(ArgKind.CONST_OBJ, ArgKind.STRING, ArgKind.INT, ArgKind.CONST_OBJ, ArgKind.STRING)
            .needsLevel(true).needsExecutor(true).needsPos(true).countsQuota(false).queryCost(30)
            .effectFn((args, pack) -> {
                EffectSummary l = scoreHolderCheckEffect(
                        constArg(args, 0, ScoreHolder.class),
                        constArg(args, 1, String.class), pack);
                EffectSummary r = scoreHolderCheckEffect(
                        constArg(args, 3, ScoreHolder.class),
                        constArg(args, 4, String.class), pack);
                return l.merge(r);
            })
            .build());

    /**
     * Tri-state {@code execute if/unless stopwatch <id> <doubleRange>} check (MC 1.21.11+ &amp; MC 26.x):
     * returns {@code -1} if the stopwatch does not exist, {@code 0} if out of range, {@code 1} if elapsed seconds match.
     * Marked {@link OpCategory#IMPURE_RNG} because wall-clock time advances between reads (never CSE'd/hoisted).
     * {@code args = [ResourceId (CONST_OBJ), DoubleRange (CONST_OBJ)] -> INT}.
     */
    public static final OpDesc STOPWATCH_CHECK = register(OpDesc.builder("query.stopwatch_check", "checkStopwatch")
            .category(OpCategory.IMPURE_RNG)
            .returnType(ValueType.INT)
            .argKinds(ArgKind.CONST_OBJ, ArgKind.CONST_OBJ)
            .needsLevel(true).countsQuota(false).queryCost(15)
            .effect(new EffectSummary(StateLoc.CTX_DIM_MASK, 0, ScoreEffect.NONE, StorageEffect.NONE, EntityEffect.NONE,
                    false, false, false, false, true, false, true))
            .build());

    // ---- 6. Non-Mutating Visual/Audio, Hybrid Macro Template, and Opaque World Action ----

    public static final OpDesc PARTICLE = registerVisualAudio("visual.particle");
    public static final OpDesc PLAYSOUND = registerVisualAudio("visual.playsound");
    public static final OpDesc TELLRAW = registerVisualAudio("visual.tellraw");
    public static final OpDesc TITLE = registerVisualAudio("visual.title");
    // === VANILLA COMMAND COVERAGE ===
    public static final OpDesc STOPSOUND = registerVisualAudio("visual.stopsound");
    public static final OpDesc SAY = registerVisualAudio("visual.say");
    public static final OpDesc ME = registerVisualAudio("visual.me");
    public static final OpDesc MSG = registerVisualAudio("visual.msg");
    public static final OpDesc TEAMMSG = registerVisualAudio("visual.teammsg");

    private static OpDesc registerVisualAudio(String name) {
        return register(OpDesc.builder(name, "invokeVisualAudio")
                .category(OpCategory.VISUAL_AUDIO)
                .returnType(ValueType.VOID)
                .argKinds(ArgKind.INT, ArgKind.CONST_OBJ)
                .needsState(true).needsLevel(true)
                .materializeCtx(true).countsQuota(true).producesResult(true)
                .effectFn((args, pack) -> {
                    Integer kindOrd = constArg(args, 0, Integer.class);
                    String rawText = constArg(args, 1, String.class);
                    VisualAudioKind kind = (kindOrd != null && kindOrd >= 0 && kindOrd < VisualAudioKind.values().length)
                            ? VisualAudioKind.values()[kindOrd] : null;
                    return computeVisualAudioEffect(kind, rawText, false);
                })
                .build());
    }

    /**
     * Computes exact read-only observer effects for visual/audio and text-component commands
     * ({@code tellraw}, {@code title}, {@code say}, {@code particle}, {@code playsound}, etc.).
     * Static plain-text payloads remain {@link EffectSummary#AUDIO_VISUAL_ONLY}, while dynamic
     * {@code score}/{@code nbt}/{@code selector} text components and filtered target selectors
     * report exact read dependencies so DSE and fence elimination never delete observed state.
     */
    public static EffectSummary computeVisualAudioEffect(VisualAudioKind kind, String rawText, boolean isMacroTemplate) {
        if (rawText == null || kind == null) {
            return new EffectSummary(
                    StateLoc.CTX_ALL_MASK, 0,
                    ScoreEffect.READ_ALL, StorageEffect.READ_ALL, EntityEffect.READ_ALL,
                    true, false, false, false, false, false, false, false, false, true);
        }
        boolean readsScores = false;
        boolean readsStorage = false;
        boolean readsEntities = false;
        boolean readsBlocks = false;

        if (containsFilteredSelector(rawText)) {
            readsScores = true;
            readsEntities = true;
        }

        if (kind == VisualAudioKind.TELLRAW || kind == VisualAudioKind.TITLE) {
            if (isMacroTemplate || rawText.contains("\\u") || rawText.contains("$(")) {
                readsScores = true;
                readsStorage = true;
                readsEntities = true;
                readsBlocks = true;
            } else {
                if (containsComponentKey(rawText, "score") || containsComponentKey(rawText, "selector")) {
                    readsScores = true;
                    readsEntities = true;
                }
                if (containsComponentKey(rawText, "nbt")) {
                    readsEntities = true;
                    readsStorage = true;
                    readsBlocks = true;
                    if (containsComponentKey(rawText, "interpret")) {
                        readsScores = true;
                    }
                }
            }
        } else if (kind == VisualAudioKind.SAY || kind == VisualAudioKind.ME
                || kind == VisualAudioKind.MSG || kind == VisualAudioKind.TEAMMSG) {
            if (isMacroTemplate || rawText.contains("$(")) {
                readsScores = true;
                readsEntities = true;
            } else if (containsMessageSelector(rawText, kind == VisualAudioKind.MSG)) {
                readsEntities = true;
            }
        }

        if (!readsScores && !readsStorage && !readsEntities && !readsBlocks) {
            return EffectSummary.AUDIO_VISUAL_ONLY;
        }
        return new EffectSummary(
                StateLoc.CTX_POS_MASK | StateLoc.CTX_ROT_MASK | StateLoc.CTX_DIM_MASK | StateLoc.CTX_EXECUTOR_MASK,
                0,
                readsScores ? ScoreEffect.READ_ALL : ScoreEffect.NONE,
                readsStorage ? StorageEffect.READ_ALL : StorageEffect.NONE,
                readsEntities ? EntityEffect.READ_ALL : EntityEffect.NONE,
                readsBlocks, false, false, false, false, false, false, false, false, true);
    }

    private static boolean containsFilteredSelector(String text) {
        int len = text.length();
        for (int i = 0; i + 2 < len; i++) {
            if (text.charAt(i) == '@') {
                char b = text.charAt(i + 1);
                if ((b == 'a' || b == 'e' || b == 'p' || b == 'r' || b == 's' || b == 'n')
                        && text.charAt(i + 2) == '[') {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean containsMessageSelector(String text, boolean skipFirstTargetToken) {
        int start = 0;
        if (skipFirstTargetToken) {
            // Skip `<verb> <target>` so `msg @a hello` doesn't falsely treat `@a` target as message selector
            int sp1 = text.indexOf(' ');
            if (sp1 < 0) return false;
            int p = sp1 + 1;
            while (p < text.length() && Character.isWhitespace(text.charAt(p))) p++;
            int sp2 = text.indexOf(' ', p);
            if (sp2 < 0) return false;
            start = sp2 + 1;
        }
        int len = text.length();
        for (int i = start; i + 1 < len; i++) {
            if (text.charAt(i) == '@') {
                char b = text.charAt(i + 1);
                if (b == 'a' || b == 'e' || b == 'p' || b == 'r' || b == 's' || b == 'n') {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean containsComponentKey(String text, String key) {
        int keyLen = key.length();
        int len = text.length();
        int idx = 0;
        while ((idx = text.indexOf(key, idx)) >= 0) {
            int end = idx + keyLen;
            boolean leftOk = idx == 0 || !isIdentChar(text.charAt(idx - 1));
            if (leftOk) {
                int p = end;
                if (p < len && (text.charAt(p) == '"' || text.charAt(p) == '\'')) p++;
                while (p < len && Character.isWhitespace(text.charAt(p))) p++;
                if (p < len && text.charAt(p) == ':') {
                    return true;
                }
            }
            idx = end;
        }
        return false;
    }

    private static boolean isIdentChar(char c) {
        return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')
                || (c >= '0' && c <= '9') || c == '_';
    }

    public static OpDesc visualAudioFor(VisualAudioKind kind) {
        return switch (kind) {
            case PARTICLE -> PARTICLE;
            case PLAYSOUND -> PLAYSOUND;
            case TELLRAW -> TELLRAW;
            case TITLE -> TITLE;
            case STOPSOUND -> STOPSOUND;
            case SAY -> SAY;
            case ME -> ME;
            case MSG -> MSG;
            case TEAMMSG -> TEAMMSG;
        };
    }

    /**
     * Per-line hybrid macro fallback inside {@link FunctionKind#STRUCTURED_MACRO}:
     * {@code args = [rawTemplate (CONST_OBJ), lineParamNames (CONST_OBJ), EffectSummary (IR metadata)]}.
     */
    public static final OpDesc MACRO_TEMPLATE_LINE = register(OpDesc.builder("macro.template_line", "invokeMacroTemplateLine")
            .category(OpCategory.MACRO_TEMPLATE)
            .returnType(ValueType.VOID)
            .argKinds(ArgKind.CONST_OBJ, ArgKind.CONST_OBJ)
            .metadataArgCount(1)
            .needsState(true).needsLevel(true).needsMacroContext(true)
            .materializeCtx(true).countsQuota(true).producesResult(true)
            .effectFn((args, pack) -> {
                EffectSummary eff = constArg(args, 2, EffectSummary.class);
                return eff != null ? eff : EffectSummary.OPAQUE_BARRIER;
            })
            .build());

    /**
     * Unrecognized opaque command fallback:
     * {@code args = [rawText (CONST_OBJ), EffectSummary (IR metadata)]}.
     */
    public static final OpDesc OPAQUE_ACTION = register(OpDesc.builder("world.opaque", "invokeOpaque")
            .category(OpCategory.OPAQUE)
            .returnType(ValueType.VOID)
            .argKinds(ArgKind.CONST_OBJ)
            .metadataArgCount(1)
            .needsState(true).needsLevel(true)
            .materializeCtx(true).countsQuota(true).producesResult(true)
            .effectFn((args, pack) -> {
                EffectSummary eff = constArg(args, 1, EffectSummary.class);
                return eff != null ? eff : EffectSummary.OPAQUE_BARRIER;
            })
            .build());

    /**
     * Precisely effect-annotated Vanilla command executed via cached Brigadier dispatcher:
     * {@code args = [rawCmd (STRING), invalidatesBlockCache (BOOL), EffectSummary (IR metadata at idx 2)]}.
     * <p>
     * Separates compile-time effect analysis (barrier removal, LICM, Fence-Elim, typed spawn
     * disambiguation) from hand-rolled Vanilla command execution across Minecraft versions.
     * Runtime signature: {@code invokeAnnotatedCommand(JitExecState, Level, String rawCmd, boolean invalidatesBlockCache)}.
     */
    public static final OpDesc ANNOTATED_OPAQUE_CMD = register(OpDesc.builder("vanilla.annotated_cmd", "invokeAnnotatedCommand")
            .category(OpCategory.ACTION)
            .returnType(ValueType.VOID)
            .argKinds(ArgKind.STRING, ArgKind.BOOL)
            .metadataArgCount(1)
            .needsState(true).needsLevel(true)
            .materializeCtx(true).countsQuota(true).producesResult(true)
            .effectFn((args, pack) -> {
                EffectSummary eff = constArg(args, 2, EffectSummary.class);
                return eff != null ? eff : EffectSummary.OPAQUE_BARRIER;
            })
            .build());

    // === ADR-1 / ADR-2: Pre-Parsed Vanilla Action & Parameterized Template Action ===

    /**
     * Pre-parsed Vanilla command action embedded directly from Brigadier ({@code UnboundEntryAction} / {@code ContextChain})
     * with explicit compile-time {@link EffectSummary} metadata (ADR-1 / ADR-2):
     * {@code args = [actionHandle (CONST_OBJ), invalidatesBlockCache (BOOL), EffectSummary (IR metadata at idx 2)]}.
     * <p>
     * Runtime signature: {@code invokeVanillaAction(JitExecState, Level, Object actionHandle, boolean invalidatesBlockCache)}.
     */
    public static final OpDesc VANILLA_ACTION_CMD = register(OpDesc.builder("vanilla.action_cmd", "invokeVanillaAction")
            .category(OpCategory.ACTION)
            .returnType(ValueType.VOID)
            .argKinds(ArgKind.CONST_OBJ, ArgKind.BOOL)
            .metadataArgCount(1)
            .needsState(true).needsLevel(true)
            .materializeCtx(true).countsQuota(true).producesResult(true)
            .effectFn((args, pack) -> {
                EffectSummary eff = constArg(args, 2, EffectSummary.class);
                return eff != null ? eff : EffectSummary.OPAQUE_BARRIER;
            })
            .build());

    /**
     * Parameterized Brigadier {@code TemplateContextChain} macro command handle with explicit compile-time
     * {@link EffectSummary} metadata (ADR-1 / ADR-2):
     * {@code args = [templateHandle (CONST_OBJ), invalidatesBlockCache (BOOL), EffectSummary (IR metadata at idx 2)]}.
     * <p>
     * Runtime signature: {@code invokeTemplateAction(JitExecState, Level, Object templateHandle, boolean invalidatesBlockCache, Object[] macroArgs, Object fnParamNames)}.
     */
    public static final OpDesc TEMPLATE_ACTION_CMD = register(OpDesc.builder("vanilla.template_action_cmd", "invokeTemplateAction")
            .category(OpCategory.ACTION)
            .returnType(ValueType.VOID)
            .argKinds(ArgKind.CONST_OBJ, ArgKind.BOOL)
            .metadataArgCount(1)
            .needsState(true).needsLevel(true).needsMacroContext(true)
            .materializeCtx(true).countsQuota(true).producesResult(true)
            .effectFn((args, pack) -> {
                EffectSummary eff = constArg(args, 2, EffectSummary.class);
                return eff != null ? eff : EffectSummary.OPAQUE_BARRIER;
            })
            .build());

    // === VANILLA COMMAND COVERAGE ===

    // ---- 7. Execute Subclauses (Non-Predicate) ----

    /** {@code execute facing <x> <y> <z>} yaw component (exact Vanilla {@code CommandSourceStack.facing}). */
    public static final OpDesc FACING_POS_YAW = register(OpDesc.builder("query.facing_pos_yaw", "computeFacingPosYaw")
            .category(OpCategory.QUERY)
            .returnType(ValueType.FLOAT)
            .argKinds(ArgKind.INT, ArgKind.DOUBLE, ArgKind.DOUBLE, ArgKind.DOUBLE)
            .needsExecutor(true).needsPos(true).countsQuota(false).queryCost(2)
            .effect(new EffectSummary(StateLoc.CTX_POS_MASK | StateLoc.CTX_ANCHOR_MASK | StateLoc.CTX_EXECUTOR_MASK, 0,
                    ScoreEffect.NONE, StorageEffect.NONE, EntityEffect.NONE, false, false, false, false))
            .build());

    /** {@code execute facing <x> <y> <z>} pitch component. */
    public static final OpDesc FACING_POS_PITCH = register(OpDesc.builder("query.facing_pos_pitch", "computeFacingPosPitch")
            .category(OpCategory.QUERY)
            .returnType(ValueType.FLOAT)
            .argKinds(ArgKind.INT, ArgKind.DOUBLE, ArgKind.DOUBLE, ArgKind.DOUBLE)
            .needsExecutor(true).needsPos(true).countsQuota(false).queryCost(2)
            .effect(new EffectSummary(StateLoc.CTX_POS_MASK | StateLoc.CTX_ANCHOR_MASK | StateLoc.CTX_EXECUTOR_MASK, 0,
                    ScoreEffect.NONE, StorageEffect.NONE, EntityEffect.NONE, false, false, false, false))
            .build());

    /** {@code execute facing entity <target> <anchor>} yaw component. */
    public static final OpDesc FACING_ENTITY_YAW = register(OpDesc.builder("query.facing_entity_yaw", "computeFacingEntityYaw")
            .category(OpCategory.QUERY)
            .returnType(ValueType.FLOAT)
            .argKinds(ArgKind.INT, ArgKind.ENTITY, ArgKind.INT)
            .needsExecutor(true).needsPos(true).countsQuota(false).queryCost(3)
            .effect(new EffectSummary(StateLoc.CTX_POS_MASK | StateLoc.CTX_ANCHOR_MASK | StateLoc.CTX_EXECUTOR_MASK, 0,
                    ScoreEffect.NONE, StorageEffect.NONE,
                    EntityEffect.readFields(-1L, EntityFieldId.ALL_POS_MASK, true),
                    false, false, false, false))
            .build());

    /** {@code execute facing entity <target> <anchor>} pitch component. */
    public static final OpDesc FACING_ENTITY_PITCH = register(OpDesc.builder("query.facing_entity_pitch", "computeFacingEntityPitch")
            .category(OpCategory.QUERY)
            .returnType(ValueType.FLOAT)
            .argKinds(ArgKind.INT, ArgKind.ENTITY, ArgKind.INT)
            .needsExecutor(true).needsPos(true).countsQuota(false).queryCost(3)
            .effect(new EffectSummary(StateLoc.CTX_POS_MASK | StateLoc.CTX_ANCHOR_MASK | StateLoc.CTX_EXECUTOR_MASK, 0,
                    ScoreEffect.NONE, StorageEffect.NONE,
                    EntityEffect.readFields(-1L, EntityFieldId.ALL_POS_MASK, true),
                    false, false, false, false))
            .build());

    /** {@code execute positioned over <heightmap>} chunk loaded check ({@code level.hasChunk}). */
    public static final OpDesc HAS_CHUNK = register(OpDesc.builder("query.has_chunk", "hasChunk")
            .category(OpCategory.QUERY)
            .returnType(ValueType.BOOL)
            .argKinds(ArgKind.DOUBLE, ArgKind.DOUBLE)
            .needsLevel(true).countsQuota(false).queryCost(8)
            .effect(new EffectSummary(StateLoc.CTX_DIM_MASK, 0, ScoreEffect.NONE, StorageEffect.NONE, EntityEffect.NONE,
                    true, false, false, false))
            .build());

    /** {@code execute positioned over <heightmap>} Y coordinate query ({@code level.getHeight}). */
    public static final OpDesc HEIGHTMAP_Y = register(OpDesc.builder("query.heightmap_y", "getHeightmapY")
            .category(OpCategory.QUERY)
            .returnType(ValueType.DOUBLE)
            .argKinds(ArgKind.INT, ArgKind.DOUBLE, ArgKind.DOUBLE)
            .needsLevel(true).countsQuota(false).queryCost(10)
            .effect(new EffectSummary(StateLoc.CTX_DIM_MASK, 0, ScoreEffect.NONE, StorageEffect.NONE, EntityEffect.NONE,
                    true, false, false, false))
            .build());

    /** {@code execute if/unless biome <pos> <biome|#tag>} -> boolean. */
    public static final OpDesc BIOME_MATCHES = register(OpDesc.builder("query.biome_matches", "checkBiome")
            .category(OpCategory.QUERY)
            .returnType(ValueType.BOOL)
            .argKinds(ArgKind.DOUBLE, ArgKind.DOUBLE, ArgKind.DOUBLE, ArgKind.CONST_OBJ)
            .needsLevel(true).countsQuota(false).queryCost(15)
            .effect(new EffectSummary(StateLoc.CTX_DIM_MASK, 0, ScoreEffect.NONE, StorageEffect.NONE, EntityEffect.NONE,
                    true, false, false, false))
            .build());

    /** {@code execute if/unless blocks <start> <end> <dest> <all|masked>} -> matched block count (0 on mismatch). */
    public static final OpDesc BLOCKS_MATCH = register(OpDesc.builder("query.blocks_match", "checkBlocksRegion")
            .category(OpCategory.QUERY)
            .returnType(ValueType.INT)
            .argKinds(ArgKind.DOUBLE, ArgKind.DOUBLE, ArgKind.DOUBLE,
                    ArgKind.DOUBLE, ArgKind.DOUBLE, ArgKind.DOUBLE,
                    ArgKind.DOUBLE, ArgKind.DOUBLE, ArgKind.DOUBLE,
                    ArgKind.BOOL)
            .needsLevel(true).countsQuota(false).queryCost(40)
            .effect(new EffectSummary(StateLoc.CTX_DIM_MASK, 0, ScoreEffect.NONE, StorageEffect.NONE, EntityEffect.NONE,
                    true, false, false, false))
            .build());

    /** {@code execute if/unless data block <pos> <path>} -> tri-state int (-1 error/unloaded/no-BE, 0 absent, 1 exists). */
    public static final OpDesc BLOCK_DATA_EXISTS = register(OpDesc.builder("query.block_data_exists", "blockDataExists")
            .category(OpCategory.QUERY)
            .returnType(ValueType.INT)
            .argKinds(ArgKind.DOUBLE, ArgKind.DOUBLE, ArgKind.DOUBLE, ArgKind.CONST_OBJ)
            .needsLevel(true).countsQuota(false).queryCost(90)
            .effect(new EffectSummary(StateLoc.CTX_DIM_MASK, 0, ScoreEffect.NONE, StorageEffect.NONE, EntityEffect.NONE,
                    true, false, false, false))
            .build());

    /** {@code execute if data storage <ns> <path>} (terminal) -> exact NBT path match count (0 if absent). */
    public static final OpDesc STORAGE_DATA_COUNT = register(OpDesc.builder("storage.data_count", "storageDataCount")
            .category(OpCategory.QUERY)
            .returnType(ValueType.INT)
            .argKinds(ArgKind.CONST_OBJ, ArgKind.CONST_OBJ)
            .needsLevel(true).needsMacroContext(true).countsQuota(false).queryCost(25)
            .effectFn((args, pack) -> {
                ResourceId ns = constArg(args, 0, ResourceId.class);
                CompiledPath path = constArg(args, 1, CompiledPath.class);
                StorageEffect ste = (ns != null)
                        ? StorageEffect.read(ns, path != null ? path : CompiledPath.ROOT)
                        : StorageEffect.READ_ALL;
                return new EffectSummary(0, 0, ScoreEffect.NONE, ste, EntityEffect.NONE,
                        false, false, false, false);
            })
            .build());

    /** {@code execute if data entity <target> <path>} (terminal) -> exact NBT path match count (0 if absent). */
    public static final OpDesc ENTITY_DATA_COUNT = register(OpDesc.builder("entity.data_count", "entityDataCount")
            .category(OpCategory.QUERY)
            .returnType(ValueType.INT)
            .argKinds(ArgKind.CONST_OBJ, ArgKind.CONST_OBJ)
            .needsLevel(true).needsExecutor(true).needsPos(true).needsMacroContext(true).countsQuota(false).queryCost(100)
            .effectFn((args, pack) -> {
                EntityRef ref = constArg(args, 0, EntityRef.class);
                CompiledPath path = constArg(args, 1, CompiledPath.class);
                if (ref != null && path != null) {
                    return new StateLoc.EntityPath(ref, path).readEffect();
                }
                long tMask = ref != null ? EffectAnalyzer.entityRefTypeMask(ref) : -1L;
                boolean nonSelf = ref == null || EffectAnalyzer.isNonSelf(ref);
                boolean readsTags = path == null || path.isEmpty() || "Tags".equals(path.topKey()) || "*".equals(path.topKey());
                EntityEffect ee = readsTags
                        ? EntityEffect.readSelector(tMask, java.util.Set.of(), true, -1L, nonSelf)
                        : EntityEffect.readFields(tMask, -1L, nonSelf);
                int fallbackCtx = ref == null
                        ? (StateLoc.CTX_EXECUTOR_MASK | StateLoc.CTX_POS_MASK | StateLoc.CTX_DIM_MASK)
                        : 0;
                return EffectAnalyzer.entityRefResolutionEffect(ref)
                        .merge(new EffectSummary(fallbackCtx, 0, ScoreEffect.NONE, StorageEffect.NONE, ee,
                                false, false, false, false));
            })
            .build());

    // ---- 8. Extended Teleport, Rotate, Scoreboard, Entity/Block Data ----

    /** {@code tp / teleport [<src>] <dst_entity>} */
    public static final OpDesc ENTITY_TELEPORT_TO_ENTITY = register(OpDesc.builder("entity.teleport_entity", "teleportEntityToEntity")
            .category(OpCategory.ACTION)
            .returnType(ValueType.VOID)
            .argKinds(ArgKind.CONST_OBJ, ArgKind.CONST_OBJ)
            .needsState(true).needsLevel(true).needsExecutor(true).needsPos(true).needsMacroContext(true)
            .countsQuota(true).producesResult(true)
            .effectFn((args, pack) -> {
                EntityRef src = constArg(args, 0, EntityRef.class);
                EntityRef dst = constArg(args, 1, EntityRef.class);
                EntityEffect readDst = EntityEffect.readFields(
                        dst != null ? EffectAnalyzer.entityRefTypeMask(dst) : -1L,
                        EntityFieldId.ALL_POS_MASK | EntityFieldId.ALL_ROT_MASK, true);
                EntityEffect writeSrc = EntityEffect.writeFields(
                        src != null ? EffectAnalyzer.entityRefTypeMask(src) : -1L,
                        EntityFieldId.ALL_POS_MASK | EntityFieldId.ALL_ROT_MASK,
                        src == null || EffectAnalyzer.isNonSelf(src));
                return EffectAnalyzer.entityRefResolutionEffect(src)
                        .merge(EffectAnalyzer.entityRefResolutionEffect(dst))
                        .merge(new EffectSummary(StateLoc.CTX_DIM_MASK, 0, ScoreEffect.NONE, StorageEffect.NONE,
                                readDst.merge(writeSrc), false, false, false, false));
            })
            .build());

    /** {@code tp / teleport <src> <x> <y> <z> facing (<fx> <fy> <fz> | entity <target> [eyes|feet])} */
    public static final OpDesc ENTITY_TELEPORT_FACING = register(OpDesc.builder("entity.teleport_facing", "teleportEntityFacing")
            .category(OpCategory.ACTION)
            .returnType(ValueType.VOID)
            .argKinds(ArgKind.CONST_OBJ, ArgKind.DOUBLE, ArgKind.DOUBLE, ArgKind.DOUBLE,
                    ArgKind.BOOL, ArgKind.CONST_OBJ, ArgKind.INT, ArgKind.DOUBLE, ArgKind.DOUBLE, ArgKind.DOUBLE)
            .needsState(true).needsLevel(true).needsExecutor(true).needsPos(true).needsMacroContext(true)
            .materializeCtx(true).countsQuota(true).producesResult(true)
            .effectFn((args, pack) -> {
                EntityRef src = constArg(args, 0, EntityRef.class);
                Boolean isEnt = constArg(args, 4, Boolean.class);
                EntityRef faceRef = Boolean.TRUE.equals(isEnt) ? constArg(args, 5, EntityRef.class) : null;
                EntityEffect ee = EntityEffect.writeFields(
                        src != null ? EffectAnalyzer.entityRefTypeMask(src) : -1L,
                        EntityFieldId.ALL_POS_MASK | EntityFieldId.ALL_ROT_MASK,
                        src == null || EffectAnalyzer.isNonSelf(src));
                if (faceRef != null) {
                    ee = ee.merge(EntityEffect.readFields(EffectAnalyzer.entityRefTypeMask(faceRef),
                            EntityFieldId.ALL_POS_MASK, true));
                }
                EffectSummary acc = EffectAnalyzer.entityRefResolutionEffect(src)
                        .merge(new EffectSummary(StateLoc.CTX_DIM_MASK | StateLoc.CTX_ANCHOR_MASK, 0,
                                ScoreEffect.NONE, StorageEffect.NONE, ee, false, false, false, false));
                if (faceRef != null) {
                    acc = acc.merge(EffectAnalyzer.entityRefResolutionEffect(faceRef));
                }
                return acc;
            })
            .build());

    /** {@code rotate <target> facing (<fx> <fy> <fz> | entity <target> [eyes|feet])} */
    public static final OpDesc ENTITY_ROTATE_FACING = register(OpDesc.builder("entity.rotate_facing", "rotateEntityFacing")
            .category(OpCategory.ACTION)
            .returnType(ValueType.VOID)
            .argKinds(ArgKind.CONST_OBJ, ArgKind.BOOL, ArgKind.CONST_OBJ, ArgKind.INT,
                    ArgKind.DOUBLE, ArgKind.DOUBLE, ArgKind.DOUBLE)
            .needsState(true).needsLevel(true).needsExecutor(true).needsPos(true).needsMacroContext(true)
            .materializeCtx(true).countsQuota(true).producesResult(true)
            .effectFn((args, pack) -> {
                EntityRef ref = constArg(args, 0, EntityRef.class);
                Boolean isEnt = constArg(args, 1, Boolean.class);
                EntityRef faceRef = Boolean.TRUE.equals(isEnt) ? constArg(args, 2, EntityRef.class) : null;
                EntityEffect ee = EntityEffect.writeFields(
                        ref != null ? EffectAnalyzer.entityRefTypeMask(ref) : -1L,
                        EntityFieldId.ALL_ROT_MASK,
                        ref == null || EffectAnalyzer.isNonSelf(ref));
                if (faceRef != null) {
                    ee = ee.merge(EntityEffect.readFields(EffectAnalyzer.entityRefTypeMask(faceRef),
                            EntityFieldId.ALL_POS_MASK, true));
                }
                EffectSummary acc = EffectAnalyzer.entityRefResolutionEffect(ref)
                        .merge(new EffectSummary(StateLoc.CTX_ANCHOR_MASK, 0,
                                ScoreEffect.NONE, StorageEffect.NONE, ee, false, false, false, false));
                if (faceRef != null) {
                    acc = acc.merge(EffectAnalyzer.entityRefResolutionEffect(faceRef));
                }
                return acc;
            })
            .build());

    /** {@code scoreboard players reset * [<objective>]} or {@code scoreboard players reset <holder>} (all objectives). */
    public static final OpDesc SCORE_RESET_ALL = register(OpDesc.builder("score.reset_all", "scoreResetAll")
            .category(OpCategory.ACTION)
            .returnType(ValueType.VOID)
            .argKinds(ArgKind.CONST_OBJ, ArgKind.STRING)
            .needsState(true).needsLevel(true).needsExecutor(true).needsPos(true).needsMacroContext(true)
            .countsQuota(true).producesResult(true)
            .effectFn((args, pack) -> {
                ScoreHolder holder = constArg(args, 0, ScoreHolder.class);
                String optObj = constArg(args, 1, String.class);
                ScoreEffect se;
                if (optObj != null && !optObj.isEmpty()) {
                    se = new ScoreEffect(java.util.Set.of(),
                            java.util.Set.of(new ScoreEffect.DummyKey(ScoreEffect.DummyKey.ANY_HOLDER, optObj)),
                            false, false, java.util.Set.of(), java.util.Set.of(optObj), false, false);
                } else {
                    se = new ScoreEffect(java.util.Set.of(), java.util.Set.of(), false, true,
                            java.util.Set.of(), java.util.Set.of(), false, true);
                }
                return EffectAnalyzer.scoreHolderResolutionEffect(holder)
                        .merge(new EffectSummary(0, 0, se, StorageEffect.NONE, EntityEffect.NONE,
                                false, false, false, false));
            })
            .build());

    /** General {@code data get entity <target> [<path> [scale]]} backed by {@code FilteringValueOutput}. */
    public static final OpDesc ENTITY_DATA_GET = register(OpDesc.builder("entity.data_get_path", "entityDataGetPath")
            .category(OpCategory.ACTION)
            .returnType(ValueType.VOID)
            .argKinds(ArgKind.CONST_OBJ, ArgKind.CONST_OBJ, ArgKind.BOOL, ArgKind.DOUBLE)
            .needsState(true).needsLevel(true).needsExecutor(true).needsPos(true).needsMacroContext(true)
            .countsQuota(true).producesResult(true)
            .effectFn((args, pack) -> {
                EntityRef ref = constArg(args, 0, EntityRef.class);
                CompiledPath path = constArg(args, 1, CompiledPath.class);
                long tMask = ref != null ? EffectAnalyzer.entityRefTypeMask(ref) : -1L;
                boolean nonSelf = ref == null || EffectAnalyzer.isNonSelf(ref);
                boolean readsTags = path == null || path.isEmpty() || "Tags".equals(path.topKey()) || "*".equals(path.topKey());
                EntityEffect ee = readsTags
                        ? EntityEffect.readSelector(tMask, java.util.Set.of(), true, -1L, nonSelf)
                        : EntityEffect.readFields(tMask, -1L, nonSelf);
                return EffectAnalyzer.entityRefResolutionEffect(ref)
                        .merge(new EffectSummary(0, 0, ScoreEffect.NONE, StorageEffect.NONE, ee,
                                false, false, false, false));
            })
            .build());

    /** General {@code data modify entity <target> <path> ...} — MC forbids players, so 100% non-barrier! */
    public static final OpDesc ENTITY_DATA_MODIFY = register(OpDesc.builder("entity.data_modify_path", "entityDataModifyPath")
            .category(OpCategory.ACTION)
            .returnType(ValueType.VOID)
            .argKinds(ArgKind.CONST_OBJ, ArgKind.CONST_OBJ, ArgKind.INT, ArgKind.INT, ArgKind.CONST_OBJ)
            .needsState(true).needsLevel(true).needsExecutor(true).needsPos(true).needsMacroContext(true)
            .countsQuota(true).producesResult(true)
            .effectFn((args, pack) -> {
                EntityRef ref = constArg(args, 0, EntityRef.class);
                CompiledPath path = constArg(args, 1, CompiledPath.class);
                NbtValueExpr val = constArg(args, 4, NbtValueExpr.class);
                long tMask = ref != null ? EffectAnalyzer.entityRefTypeMask(ref) : -1L;
                boolean nonSelf = ref == null || EffectAnalyzer.isNonSelf(ref);
                boolean touchesTags = path == null || path.isEmpty() || "Tags".equals(path.topKey()) || "*".equals(path.topKey());
                EntityEffect ee = touchesTags
                        ? EntityEffect.writeFieldsAndAllTags(tMask, -1L, nonSelf)
                        : EntityEffect.writeFields(tMask, -1L, nonSelf);
                EffectSummary acc = EffectAnalyzer.entityRefResolutionEffect(ref)
                        .merge(new EffectSummary(0, 0, ScoreEffect.NONE, StorageEffect.NONE, ee,
                                false, false, false, false));
                if (val != null) acc = acc.merge(EffectAnalyzer.analyzeNbtExpr(val));
                return acc;
            })
            .build());

    /** General {@code data remove entity <target> <path>} — MC forbids players, so 100% non-barrier! */
    public static final OpDesc ENTITY_DATA_REMOVE = register(OpDesc.builder("entity.data_remove_path", "entityDataRemovePath")
            .category(OpCategory.ACTION)
            .returnType(ValueType.VOID)
            .argKinds(ArgKind.CONST_OBJ, ArgKind.CONST_OBJ)
            .needsState(true).needsLevel(true).needsExecutor(true).needsPos(true).needsMacroContext(true)
            .countsQuota(true).producesResult(true)
            .effectFn((args, pack) -> {
                EntityRef ref = constArg(args, 0, EntityRef.class);
                CompiledPath path = constArg(args, 1, CompiledPath.class);
                long tMask = ref != null ? EffectAnalyzer.entityRefTypeMask(ref) : -1L;
                boolean nonSelf = ref == null || EffectAnalyzer.isNonSelf(ref);
                boolean touchesTags = path == null || path.isEmpty() || "Tags".equals(path.topKey()) || "*".equals(path.topKey());
                EntityEffect ee = touchesTags
                        ? EntityEffect.writeFieldsAndAllTags(tMask, -1L, nonSelf)
                        : EntityEffect.writeFields(tMask, -1L, nonSelf);
                return EffectAnalyzer.entityRefResolutionEffect(ref)
                        .merge(new EffectSummary(0, 0, ScoreEffect.NONE, StorageEffect.NONE, ee,
                                false, false, false, false));
            })
            .build());

    /** {@code data get block <pos> [<path> [scale]]} */
    public static final OpDesc BLOCK_DATA_GET = register(OpDesc.builder("block.data_get", "blockDataGet")
            .category(OpCategory.ACTION)
            .returnType(ValueType.VOID)
            .argKinds(ArgKind.DOUBLE, ArgKind.DOUBLE, ArgKind.DOUBLE, ArgKind.CONST_OBJ, ArgKind.BOOL, ArgKind.DOUBLE)
            .needsState(true).needsLevel(true)
            .countsQuota(true).producesResult(true)
            .effect(new EffectSummary(StateLoc.CTX_DIM_MASK, 0, ScoreEffect.NONE, StorageEffect.NONE, EntityEffect.NONE,
                    true, false, false, false))
            .build());

    /** {@code data modify/merge block <pos> <path> ...} */
    public static final OpDesc BLOCK_DATA_MODIFY = register(OpDesc.builder("block.data_modify", "blockDataModify")
            .category(OpCategory.ACTION)
            .returnType(ValueType.VOID)
            .argKinds(ArgKind.DOUBLE, ArgKind.DOUBLE, ArgKind.DOUBLE, ArgKind.CONST_OBJ, ArgKind.INT, ArgKind.INT, ArgKind.CONST_OBJ)
            .needsState(true).needsLevel(true).needsExecutor(true).needsPos(true).needsMacroContext(true)
            .countsQuota(true).producesResult(true)
            .effectFn((args, pack) -> {
                NbtValueExpr val = constArg(args, 6, NbtValueExpr.class);
                EffectSummary acc = new EffectSummary(StateLoc.CTX_DIM_MASK, 0, ScoreEffect.NONE, StorageEffect.NONE,
                        EntityEffect.NONE, true, true, false, false);
                if (val != null) acc = acc.merge(EffectAnalyzer.analyzeNbtExpr(val));
                return acc;
            })
            .build());

    /** {@code data remove block <pos> <path>} */
    public static final OpDesc BLOCK_DATA_REMOVE = register(OpDesc.builder("block.data_remove", "blockDataRemove")
            .category(OpCategory.ACTION)
            .returnType(ValueType.VOID)
            .argKinds(ArgKind.DOUBLE, ArgKind.DOUBLE, ArgKind.DOUBLE, ArgKind.CONST_OBJ)
            .needsState(true).needsLevel(true)
            .countsQuota(true).producesResult(true)
            .effect(new EffectSummary(StateLoc.CTX_DIM_MASK, 0, ScoreEffect.NONE, StorageEffect.NONE, EntityEffect.NONE,
                    true, true, false, false))
            .build());

    // ---- 9. Hot Vanilla Gameplay Commands (Sound Effects + Direct Runtime Fast-Paths) ----

    /**
     * {@code item (replace|modify) entity <target> <slot> ...}
     * Soundness: non-player targets have precise {@code EQUIPMENT}-only writes (zero score/storage barrier);
     * potential {@code ServerPlayer} targets use {@link EffectSummary#callbackCapable} because
     * {@code ItemCommands} calls {@code containerMenu.broadcastChanges()} &rarr; {@code INVENTORY_CHANGED}.
     */
    public static final OpDesc ITEM_ENTITY_OP = register(OpDesc.builder("item.entity_op", "invokeItemEntityOp")
            .category(OpCategory.ACTION)
            .returnType(ValueType.VOID)
            .argKinds(ArgKind.CONST_OBJ, ArgKind.BOOL, ArgKind.INT, ArgKind.STRING, ArgKind.STRING, ArgKind.INT, ArgKind.CONST_OBJ)
            .needsState(true).needsLevel(true).needsExecutor(true).needsPos(true)
            .materializeCtx(true).countsQuota(true).producesResult(true)
            .effectFn((args, pack) -> {
                EntityRef ref = constArg(args, 0, EntityRef.class);
                Boolean nonPlayer = constArg(args, 1, Boolean.class);
                EffectSummary resEff = EffectAnalyzer.entityRefResolutionEffect(ref);
                int ctx = resEff.ctxReadMask() | StateLoc.CTX_POS_MASK | StateLoc.CTX_DIM_MASK;
                if (!Boolean.TRUE.equals(nonPlayer) && (ref == null || EffectAnalyzer.canBePlayer(ref))) {
                    return resEff.merge(EffectSummary.callbackCapable(ctx));
                }
                EntityEffect ee = EntityEffect.writeFields(
                        ref != null ? EffectAnalyzer.entityRefTypeMask(ref) : -1L,
                        EntityFieldId.EQUIPMENT.bitMask(),
                        ref == null || EffectAnalyzer.isNonSelf(ref));
                return resEff.merge(new EffectSummary(StateLoc.CTX_POS_MASK | StateLoc.CTX_DIM_MASK, 0,
                        ScoreEffect.NONE, StorageEffect.NONE, ee, true, false, false, false));
            })
            .build());

    /** {@code random (value|roll) <range> [<sequence>]} — RNG side effect, ZERO score/storage/entity barrier! */
    public static final OpDesc WORLD_RANDOM = register(OpDesc.builder("world.random", "worldRandom")
            .category(OpCategory.ACTION)
            .returnType(ValueType.VOID)
            .argKinds(ArgKind.INT, ArgKind.INT, ArgKind.BOOL, ArgKind.BOOL, ArgKind.STRING, ArgKind.BOOL)
            .needsState(true).needsLevel(true).needsExecutor(true)
            .countsQuota(true).producesResult(true)
            .effectFn((args, pack) -> {
                Boolean isRoll = constArg(args, 5, Boolean.class);
                int ctx = StateLoc.CTX_DIM_MASK | (Boolean.TRUE.equals(isRoll) ? StateLoc.CTX_EXECUTOR_MASK : 0);
                return new EffectSummary(ctx, 0, ScoreEffect.NONE, StorageEffect.NONE, EntityEffect.NONE,
                        false, false, false, false, false, false, true);
            })
            .build());

    /** {@code time query (daytime|gametime|day)} — world-global clock read! */
    public static final OpDesc WORLD_TIME_QUERY = register(OpDesc.builder("world.time_query", "worldTimeQuery")
            .category(OpCategory.ACTION)
            .returnType(ValueType.VOID)
            .argKinds(ArgKind.INT)
            .needsState(true).needsLevel(true)
            .countsQuota(true).producesResult(true)
            .effect(new EffectSummary(StateLoc.CTX_DIM_MASK, 0, ScoreEffect.NONE, StorageEffect.NONE, EntityEffect.NONE,
                    false, false, false, false, true, false, false))
            .build());

    // === PREDICATE IR V2 ===

    /** Alias for {@link #PREDICATE_EVAL}: named predicate reference fallback (missing/cyclic/opaque root). */
    public static final OpDesc PREDICATE_EVAL_REF = PREDICATE_EVAL;

    /**
     * Per-leaf inline predicate fallback: evaluates a single unsupported/modded/complex predicate JSON/SNBT leaf
     * while the surrounding boolean tree compiles natively in IR v2!
     * {@code args = [leafJson (STRING)]}.
     */
    public static final OpDesc PREDICATE_EVAL_INLINE = register(OpDesc.builder("query.predicate_eval_inline", "evalPredicateInline")
            .category(OpCategory.QUERY)
            .returnType(ValueType.BOOL)
            .argKinds(ArgKind.STRING)
            .needsState(true).needsLevel(true).needsExecutor(true).needsPos(true)
            .countsQuota(false).queryCost(35)
            .effect(EffectSummary.OPAQUE_BARRIER)
            .build());

    /**
     * World day-time query ({@code minecraft:time_check}): returns {@code (int)(period > 0 ? dayTime % period : dayTime)}.
     * Marked {@link OpCategory#PURE_FUNC} with {@code readsWorldGlobals = true} so {@code LicmPass} hoists it out of
     * normal loops while strictly refusing to hoist across callbacks or world-global mutations!
     * {@code args = [period (CONST_OBJ Long)]}.
     */
    public static final OpDesc PRED_DAY_TIME = register(OpDesc.builder("pred.day_time", "predDayTime")
            .category(OpCategory.PURE_FUNC)
            .returnType(ValueType.INT)
            .argKinds(ArgKind.CONST_OBJ)
            .needsLevel(true).countsQuota(false).queryCost(2)
            .effect(new EffectSummary(StateLoc.CTX_DIM_MASK, 0, ScoreEffect.NONE, StorageEffect.NONE, EntityEffect.NONE,
                    false, false, false, false, true, false, false))
            .build());

    /**
     * World raining query ({@code minecraft:weather_check}): hoistable by {@code LicmPass} when world globals are invariant!
     */
    public static final OpDesc PRED_WEATHER_RAINING = register(OpDesc.builder("pred.weather_raining", "predIsRaining")
            .category(OpCategory.PURE_FUNC)
            .returnType(ValueType.BOOL)
            .needsLevel(true).countsQuota(false).queryCost(1)
            .effect(new EffectSummary(StateLoc.CTX_DIM_MASK, 0, ScoreEffect.NONE, StorageEffect.NONE, EntityEffect.NONE,
                    false, false, false, false, true, false, false))
            .build());

    /**
     * World thundering query ({@code minecraft:weather_check}): hoistable by {@code LicmPass} when world globals are invariant!
     */
    public static final OpDesc PRED_WEATHER_THUNDERING = register(OpDesc.builder("pred.weather_thundering", "predIsThundering")
            .category(OpCategory.PURE_FUNC)
            .returnType(ValueType.BOOL)
            .needsLevel(true).countsQuota(false).queryCost(1)
            .effect(new EffectSummary(StateLoc.CTX_DIM_MASK, 0, ScoreEffect.NONE, StorageEffect.NONE, EntityEffect.NONE,
                    false, false, false, false, true, false, false))
            .build());

    /**
     * Impure RNG query ({@code minecraft:random_chance}): evaluates {@code level.getRandom().nextFloat() < chance}.
     * Marked {@link OpCategory#IMPURE_RNG} AND {@code usesRng = true} so {@code LicmPass}, CSE,
     * {@code SwitchFormationPass}, {@code ConditionCostReorderPass}, and DSE NEVER hoist, deduplicate, reorder, or drop it!
     * {@code args = [chance (FLOAT)]}.
     */
    public static final OpDesc PRED_RANDOM_CHANCE = register(OpDesc.builder("pred.random_chance", "predRandomChance")
            .category(OpCategory.IMPURE_RNG)
            .returnType(ValueType.BOOL)
            .argKinds(ArgKind.FLOAT)
            .needsLevel(true).countsQuota(false).queryCost(3)
            .effect(new EffectSummary(StateLoc.CTX_DIM_MASK, 0, ScoreEffect.NONE, StorageEffect.NONE, EntityEffect.NONE,
                    false, false, false, false, false, false, true))
            .build());

    /** Pure scaled scoreboard value rounding helper ({@code Math.round(val * scale)} for {@code ScoreboardValue}). */
    public static final OpDesc PRED_ROUND_SCALED = register(OpDesc.builder("pred.round_scaled", "predRoundScaled")
            .category(OpCategory.PURE_FUNC)
            .returnType(ValueType.INT)
            .argKinds(ArgKind.INT, ArgKind.FLOAT)
            .countsQuota(false).queryCost(1)
            .effect(EffectSummary.PURE)
            .build());

    /** Location biome check ({@code biomes} list/id/#tag) with Vanilla {@code isLoaded} guard on explicit level. */
    public static final OpDesc PRED_BIOME_MATCHES = register(OpDesc.builder("pred.biome_matches", "predBiomeMatches")
            .category(OpCategory.QUERY)
            .returnType(ValueType.BOOL)
            .argKinds(ArgKind.LEVEL, ArgKind.DOUBLE, ArgKind.DOUBLE, ArgKind.DOUBLE, ArgKind.CONST_OBJ)
            .needsLevel(false).countsQuota(false).queryCost(18)
            .effect(new EffectSummary(0, 0, ScoreEffect.NONE, StorageEffect.NONE, EntityEffect.NONE,
                    true, false, false, false))
            .build());

    /** Location block-set check (list of block IDs / {@code #tags} + optional exact state props) on explicit level. */
    public static final OpDesc PRED_BLOCK_MATCHES = register(OpDesc.builder("pred.block_matches", "predBlockMatches")
            .category(OpCategory.QUERY)
            .returnType(ValueType.BOOL)
            .argKinds(ArgKind.LEVEL, ArgKind.DOUBLE, ArgKind.DOUBLE, ArgKind.DOUBLE, ArgKind.CONST_OBJ)
            .needsState(true).needsLevel(false).countsQuota(false).queryCost(15)
            .effect(new EffectSummary(0, 0, ScoreEffect.NONE, StorageEffect.NONE, EntityEffect.NONE,
                    true, false, false, false))
            .build());

    /** Location max local raw brightness ({@code 0..15}, or {@code -1} if unloaded) for {@code LightPredicate} on explicit level. */
    public static final OpDesc PRED_LIGHT_LEVEL = register(OpDesc.builder("pred.light_level", "predLightLevel")
            .category(OpCategory.QUERY)
            .returnType(ValueType.INT)
            .argKinds(ArgKind.LEVEL, ArgKind.DOUBLE, ArgKind.DOUBLE, ArgKind.DOUBLE)
            .needsLevel(false).countsQuota(false).queryCost(12)
            .effect(new EffectSummary(0, 0, ScoreEffect.NONE, StorageEffect.NONE, EntityEffect.NONE,
                    true, false, false, false))
            .build());

    /** Location sky visibility ({@code level.canSeeSky(pos)}) for {@code LocationPredicate.can_see_sky} on explicit level. */
    public static final OpDesc PRED_CAN_SEE_SKY = register(OpDesc.builder("pred.can_see_sky", "predCanSeeSky")
            .category(OpCategory.QUERY)
            .returnType(ValueType.BOOL)
            .argKinds(ArgKind.LEVEL, ArgKind.DOUBLE, ArgKind.DOUBLE, ArgKind.DOUBLE)
            .needsLevel(false).countsQuota(false).queryCost(10)
            .effect(new EffectSummary(0, 0, ScoreEffect.NONE, StorageEffect.NONE, EntityEffect.NONE,
                    true, false, false, false))
            .build());

    /** Location smokey campfire check ({@code isLoaded && CampfireBlock.isSmokeyPos == expected}) on explicit level. */
    public static final OpDesc PRED_IS_SMOKEY = register(OpDesc.builder("pred.is_smokey", "predIsSmokey")
            .category(OpCategory.QUERY)
            .returnType(ValueType.BOOL)
            .argKinds(ArgKind.LEVEL, ArgKind.DOUBLE, ArgKind.DOUBLE, ArgKind.DOUBLE, ArgKind.BOOL)
            .needsLevel(false).countsQuota(false).queryCost(15)
            .effect(new EffectSummary(0, 0, ScoreEffect.NONE, StorageEffect.NONE, EntityEffect.NONE,
                    true, false, false, false))
            .build());

    /** Entity type / {@code #entity_type_tag} / type-list check for {@code entity_properties.type}. */
    public static final OpDesc PRED_ENTITY_TYPE = register(OpDesc.builder("pred.entity_type", "predEntityType")
            .category(OpCategory.QUERY)
            .returnType(ValueType.BOOL)
            .argKinds(ArgKind.CONST_OBJ)
            .needsLevel(true).needsExecutor(true).countsQuota(false).queryCost(2)
            .effect(new EffectSummary(StateLoc.CTX_EXECUTOR_MASK, 0, ScoreEffect.NONE, StorageEffect.NONE,
                    EntityEffect.readFields(-1L, 0L, false), false, false, false, false))
            .build());

    /** Packed bitmask check for {@code entity_properties.flags} (all 9 MC 1.21.11 flags in one call). */
    public static final OpDesc PRED_ENTITY_FLAGS = register(OpDesc.builder("pred.entity_flags", "predEntityFlags")
            .category(OpCategory.QUERY)
            .returnType(ValueType.BOOL)
            .argKinds(ArgKind.INT, ArgKind.INT)
            .needsExecutor(true).countsQuota(false).queryCost(2)
            .effect(new EffectSummary(StateLoc.CTX_EXECUTOR_MASK, 0, ScoreEffect.NONE, StorageEffect.NONE,
                    EntityEffect.readFields(-1L, -1L, false), false, false, false, false))
            .build());

    /** Filtered entity NBT check routed through {@code EntityNbtFilterBridge} for {@code entity_properties.nbt}. */
    public static final OpDesc PRED_ENTITY_NBT = register(OpDesc.builder("pred.entity_nbt", "predEntityNbt")
            .category(OpCategory.QUERY)
            .returnType(ValueType.BOOL)
            .argKinds(ArgKind.STRING)
            .needsExecutor(true).countsQuota(false).queryCost(20)
            .effect(new EffectSummary(StateLoc.CTX_EXECUTOR_MASK, 0, ScoreEffect.NONE, StorageEffect.NONE,
                    EntityEffect.readSelector(-1L, Set.of(), true, -1L, false), false, false, false, false))
            .build());

    /** Exact float-cast origin-to-entity distance check matching Vanilla {@code DistancePredicate.matches}. */
    public static final OpDesc PRED_ENTITY_DISTANCE = register(OpDesc.builder("pred.entity_distance", "predEntityDistance")
            .category(OpCategory.QUERY)
            .returnType(ValueType.BOOL)
            .argKinds(ArgKind.CONST_OBJ)
            .needsExecutor(true).needsPos(true).countsQuota(false).queryCost(3)
            .effect(new EffectSummary(StateLoc.CTX_EXECUTOR_MASK | StateLoc.CTX_POS_MASK, 0, ScoreEffect.NONE, StorageEffect.NONE,
                    EntityEffect.readFields(-1L, EntityFieldId.ALL_POS_MASK, false), false, false, false, false))
            .build());

    /** Player gamemode bitmask check for {@code entity_properties.type_specific.player.gamemode}. */
    public static final OpDesc PRED_PLAYER_GAMEMODE = register(OpDesc.builder("pred.player_gamemode", "predPlayerGamemode")
            .category(OpCategory.QUERY)
            .returnType(ValueType.BOOL)
            .argKinds(ArgKind.INT)
            .needsExecutor(true).countsQuota(false).queryCost(2)
            .effect(new EffectSummary(StateLoc.CTX_EXECUTOR_MASK, 0, ScoreEffect.NONE, StorageEffect.NONE,
                    EntityEffect.readFields(-1L, EntityFieldId.GAMEMODE.bitMask(), false), false, false, false, false))
            .build());

    /** Player client input bitmask check for MC 1.21.2+ {@code entity_properties.type_specific.player.input}. */
    public static final OpDesc PRED_PLAYER_INPUT = register(OpDesc.builder("pred.player_input", "predPlayerInput")
            .category(OpCategory.QUERY)
            .returnType(ValueType.BOOL)
            .argKinds(ArgKind.INT, ArgKind.INT)
            .needsExecutor(true).countsQuota(false).queryCost(2)
            .effect(new EffectSummary(StateLoc.CTX_EXECUTOR_MASK, 0, ScoreEffect.NONE, StorageEffect.NONE,
                    EntityEffect.readFields(-1L, -1L, false), false, false, false, false))
            .build());

    /** LivingEntity status-effect presence check for {@code entity_properties.effects}. */
    public static final OpDesc PRED_ENTITY_EFFECTS = register(OpDesc.builder("pred.entity_effects", "predEntityEffects")
            .category(OpCategory.QUERY)
            .returnType(ValueType.BOOL)
            .argKinds(ArgKind.CONST_OBJ)
            .needsExecutor(true).countsQuota(false).queryCost(4)
            .effect(new EffectSummary(StateLoc.CTX_EXECUTOR_MASK, 0, ScoreEffect.NONE, StorageEffect.NONE,
                    EntityEffect.readFields(-1L, -1L, false), false, false, false, false))
            .build());

    /** Returns {@code true} iff {@code expr} contains any {@link OpCategory#IMPURE_RNG} query. */
    public static boolean containsImpureRng(Expr expr) {
        if (expr == null) return false;
        return switch (expr) {
            case Expr.Const ignored -> false;
            case Expr.Load ignored -> false;
            case Expr.HasState ignored -> false;
            case Expr.MacroArg ignored -> false;
            case Expr.NbtTemplate ignored -> false;
            case Expr.Unary u -> containsImpureRng(u.operand());
            case Expr.Binary b -> containsImpureRng(b.lhs()) || containsImpureRng(b.rhs());
            case Expr.InRange ir -> containsImpureRng(ir.value());
            case Expr.LocalDir ld -> containsImpureRng(ld.yaw()) || containsImpureRng(ld.pitch())
                    || containsImpureRng(ld.lx()) || containsImpureRng(ld.ly()) || containsImpureRng(ld.lz());
            case Expr.Vec3 v -> containsImpureRng(v.x()) || containsImpureRng(v.y()) || containsImpureRng(v.z());
            case Expr.Query q -> {
                if (q.desc().isImpureRng()) yield true;
                if (q.desc().equals(SCORE_MATCHES_CHECK) || q.desc().equals(SCORE_COMPARE_CHECK)) {
                    if (scoreCheckUsesRandomSelector(q.args())) yield true;
                }
                for (Expr a : q.args()) {
                    if (containsImpureRng(a)) yield true;
                }
                yield false;
            }
        };
    }

    // ---- 10. Execution Dimension & Local-Coordinate Anchor Queries (Codex P0 #17 & #18) ----

    /**
     * Resolves a dimension ID string (e.g. {@code "minecraft:the_nether"}) to its live {@code ServerLevel}/{@code MockWorld}
     * on the same server, returning {@code null} if unknown or unloaded.
     * {@code args = [dimId (STRING)] -> LEVEL} with {@code needsLevel = true}.
     */
    public static final OpDesc RESOLVE_LEVEL = register(OpDesc.builder("query.resolve_level", "resolveLevel")
            .category(OpCategory.PURE_FUNC)
            .returnType(ValueType.LEVEL)
            .argKinds(ArgKind.STRING)
            .needsLevel(true).countsQuota(false).queryCost(2)
            .effect(new EffectSummary(StateLoc.CTX_DIM_MASK, 0, ScoreEffect.NONE, StorageEffect.NONE, EntityEffect.NONE,
                    false, false, false, false))
            .build());

    /**
     * Dimension coordinate scale factor for {@code execute in <targetDim>}
     * ({@code DimensionType.getTeleportationScale(fromLevel.dimensionType(), toLevel.dimensionType())}).
     * {@code args = [fromLevel (LEVEL), toLevel (LEVEL)] -> DOUBLE}.
     */
    public static final OpDesc DIM_COORD_SCALE = register(OpDesc.builder("query.dim_coord_scale", "dimensionCoordScale")
            .category(OpCategory.PURE_FUNC)
            .returnType(ValueType.DOUBLE)
            .argKinds(ArgKind.LEVEL, ArgKind.LEVEL)
            .needsLevel(false).countsQuota(false).queryCost(2)
            .effect(EffectSummary.PURE)
            .build());

    /**
     * Returns the target entity's live {@code ServerLevel}/{@code MockWorld} (or {@code null} if null/non-ServerLevel)
     * for {@code execute at <target>} and {@code entity_properties.predicate.location}.
     * {@code args = [Entity (ENTITY)] -> LEVEL} with {@code needsLevel = true}.
     */
    public static final OpDesc ENTITY_LEVEL = register(OpDesc.builder("query.entity_level", "entityLevel")
            .category(OpCategory.QUERY)
            .returnType(ValueType.LEVEL)
            .argKinds(ArgKind.ENTITY)
            .needsLevel(true).countsQuota(false).queryCost(1)
            .effectFn((args, pack) -> {
                boolean isSelfOnly = args != null && args.size() == 1
                        && args.get(0) instanceof Expr.Load ld
                        && ld.loc().equals(StateLoc.CTX_EXECUTOR);
                return new EffectSummary(StateLoc.CTX_DIM_MASK, 0, ScoreEffect.NONE, StorageEffect.NONE,
                        EntityEffect.readFields(-1L, EntityFieldId.ALL_POS_MASK, !isSelfOnly),
                        false, false, false, false);
            })
            .build());

    /**
     * Zero-allocation check whether {@code level} matches canonical dimension ID {@code expectedDim}
     * (used by {@code execute if dimension} and predicate {@code location.dimension}).
     * {@code args = [level (LEVEL), expectedDim (STRING)] -> BOOL}.
     */
    public static final OpDesc LEVEL_MATCHES_DIM = register(OpDesc.builder("query.level_matches_dim", "levelMatchesDim")
            .category(OpCategory.PURE_FUNC)
            .returnType(ValueType.BOOL)
            .argKinds(ArgKind.LEVEL, ArgKind.STRING)
            .needsLevel(false).countsQuota(false).queryCost(1)
            .effect(EffectSummary.PURE)
            .build());

    /**
     * Returns the Y anchor offset for local coordinates ({@code ^lx ^ly ^lz}):
     * {@code anchorBit == EYES && executor != null ? executor.getEyeHeight() : 0.0}.
     * Reads entity dimensions/scale/pose ({@code ATTRIBUTES | PASSENGERS | ACTIVE_EFFECTS}) so it is
     * never hoisted across {@code attribute @s minecraft:scale}, riding, or entity NBT mutations.
     * {@code args = [anchorBit (INT)] -> DOUBLE} with {@code needsExecutor = true}.
     */
    public static final OpDesc ANCHOR_EYE_OFFSET = register(OpDesc.builder("query.anchor_eye_offset", "entityEyeHeight")
            .category(OpCategory.QUERY)
            .returnType(ValueType.DOUBLE)
            .argKinds(ArgKind.INT)
            .needsExecutor(true).countsQuota(false).queryCost(1)
            .effect(new EffectSummary(StateLoc.CTX_EXECUTOR_MASK, 0, ScoreEffect.NONE, StorageEffect.NONE,
                    EntityEffect.readFields(-1L,
                            EntityFieldId.ATTRIBUTES.bitMask()
                                    | EntityFieldId.PASSENGERS.bitMask()
                                    | EntityFieldId.ACTIVE_EFFECTS.bitMask(),
                            false),
                    false, false, false, false))
            .build());

    private static EffectSummary scoreHolderCheckEffect(ScoreHolder holder, String obj, IrPack pack) {
        ScoreEffect se;
        if (holder != null && obj != null) {
            if (pack != null) {
                se = ScoreEffect.readSlot(new ScoreSlot(holder, obj, pack.isDummyObjective(obj)));
            } else {
                ScoreEffect.DummyKey dk = ScoreEffect.DummyKey.fromSlot(new ScoreSlot(holder, obj, true));
                se = new ScoreEffect(
                        java.util.Set.of(dk), java.util.Set.of(), false, false,
                        java.util.Set.of(obj), java.util.Set.of(), false, false);
            }
        } else {
            se = ScoreEffect.READ_ALL;
        }
        int ctxRead = (holder instanceof ScoreHolder.SelfEntity) ? StateLoc.CTX_EXECUTOR_MASK : 0;
        EffectSummary base = new EffectSummary(ctxRead, 0, se, StorageEffect.NONE, EntityEffect.NONE,
                false, false, false, false);
        if (holder instanceof ScoreHolder.Selected sel) {
            return base.merge(EffectAnalyzer.selectorReadEffect(sel.selector()));
        }
        return base;
    }

    // ---- 11. Phase 2 Domain 1: Value-Oriented SSA Micro-Ops (Scoreboard, Function, Scalar, Tag, Dim) ----

    /**
     * Resolves a dynamic objective name to its cached live {@code Objective} handle (or {@code null}).
     * {@code readsWorldGlobals = true} with zero score-value write conflicts so {@code CfgGvnCsePass}
     * and {@code CfgLicmPass} deduplicate and hoist repeated resolutions across scoreboard mutations
     * while never crossing {@code OPAQUE_BARRIER} or {@code callbackCapable} ops.
     * {@code args = [objName (STRING)] -> OBJECT}.
     */
    public static final OpDesc SCORE_RESOLVE_OBJECTIVE = register(OpDesc.builder("score.resolve_objective", "resolveObjective")
            .category(OpCategory.QUERY)
            .returnType(ValueType.OBJECT)
            .argKinds(ArgKind.STRING)
            .needsLevel(true).countsQuota(false).producesResult(false).queryCost(5)
            .effect(new EffectSummary(StateLoc.CTX_DIM_MASK, 0, ScoreEffect.NONE, StorageEffect.NONE, EntityEffect.NONE,
                    false, false, false, false, true, false, false))
            .build());

    /**
     * Resolves a score holder operand ({@code ScoreHolder}, {@code EntitySelector},
     * {@code ScoreHolderArgument.Result}, or {@code String}) into a single holder or collection handle.
     * {@code args = [rawHolder (OBJECT)] -> OBJECT}.
     */
    public static final OpDesc SCORE_RESOLVE_HOLDER = register(OpDesc.builder("score.resolve_holder", "resolveScoreHolder")
            .category(OpCategory.QUERY)
            .returnType(ValueType.OBJECT)
            .argKinds(ArgKind.OBJECT)
            .needsLevel(true).needsExecutor(true).needsPos(true).countsQuota(false).producesResult(false).queryCost(25)
            .effectFn((args, pack) -> {
                ScoreHolder staticHolder = constArg(args, 0, ScoreHolder.class);
                if (staticHolder instanceof ScoreHolder.Named n && !n.isWildcard()) {
                    return EffectSummary.PURE;
                }
                if (staticHolder instanceof ScoreHolder.SelfEntity) {
                    return new EffectSummary(StateLoc.CTX_EXECUTOR_MASK, 0,
                            ScoreEffect.NONE, StorageEffect.NONE, EntityEffect.NONE, false, false, false, false);
                }
                if (staticHolder instanceof ScoreHolder.Selected sel) {
                    return EffectAnalyzer.selectorReadEffect(sel.selector());
                }
                return new EffectSummary(
                        StateLoc.CTX_EXECUTOR_MASK | StateLoc.CTX_POS_MASK | StateLoc.CTX_DIM_MASK, 0,
                        ScoreEffect.READ_ALL, StorageEffect.NONE, EntityEffect.READ_ALL,
                        false, false, false, false);
            })
            .build());

    /**
     * Dynamic {@code scoreboard players get <holder> <objective>}: captures exact Vanilla presence,
     * single-holder requirement, and value into {@code state.lastSuccess}/{@code state.lastResult}.
     * {@code args = [holderHandle (OBJECT), objectiveHandle (OBJECT)] -> INT}.
     */
    public static final OpDesc SCORE_GET_DYN = register(OpDesc.builder("score.get_dyn", "scoreGetDyn")
            .category(OpCategory.ACTION)
            .returnType(ValueType.INT)
            .argKinds(ArgKind.OBJECT, ArgKind.OBJECT)
            .needsState(true).needsLevel(true).needsExecutor(true).needsPos(true)
            .countsQuota(true).producesResult(true)
            .effect(new EffectSummary(
                    StateLoc.CTX_EXECUTOR_MASK | StateLoc.CTX_POS_MASK | StateLoc.CTX_DIM_MASK, 0,
                    ScoreEffect.READ_ALL, StorageEffect.NONE, EntityEffect.NONE,
                    false, false, false, false))
            .build());

    /**
     * Dynamic {@code scoreboard players (set|add|remove|reset|enable) <holder> [<objective>] [<val>]}:
     * {@code opOrd = ScoreArithKind.ordinal()} ({@code RESET} uses {@code value == 1} for reset-all,
     * {@code 0} for reset-single). Does not write world globals so {@link #SCORE_RESOLVE_OBJECTIVE}
     * remains CSE-eligible across consecutive mutations!
     * {@code args = [holderHandle (OBJECT), objectiveHandleOrNull (OBJECT), opOrd (INT), value (INT)] -> VOID}.
     */
    public static final OpDesc SCORE_MUTATE_DYN = register(OpDesc.builder("score.mutate_dyn", "scoreMutateDyn")
            .category(OpCategory.ACTION)
            .returnType(ValueType.VOID)
            .argKinds(ArgKind.OBJECT, ArgKind.OBJECT, ArgKind.INT, ArgKind.INT)
            .needsState(true).needsLevel(true).needsExecutor(true).needsPos(true)
            .countsQuota(true).producesResult(true)
            .effect(new EffectSummary(
                    StateLoc.CTX_EXECUTOR_MASK | StateLoc.CTX_POS_MASK | StateLoc.CTX_DIM_MASK, 0,
                    ScoreEffect.ALL, StorageEffect.NONE, EntityEffect.NONE,
                    false, false, false, false))
            .build());

    /**
     * Atomic dynamic {@code scoreboard players operation <dstH> <dstObj> <op> <srcH> <srcObj>}.
     * {@code args = [dstH (OBJECT), dstObj (OBJECT), opOrd (INT), srcH (OBJECT), srcObj (OBJECT)] -> VOID}.
     */
    public static final OpDesc SCORE_OP_DYN = register(OpDesc.builder("score.op_dyn", "scoreOpDyn")
            .category(OpCategory.ACTION)
            .returnType(ValueType.VOID)
            .argKinds(ArgKind.OBJECT, ArgKind.OBJECT, ArgKind.INT, ArgKind.OBJECT, ArgKind.OBJECT)
            .needsState(true).needsLevel(true).needsExecutor(true).needsPos(true)
            .countsQuota(true).producesResult(true)
            .effect(new EffectSummary(
                    StateLoc.CTX_EXECUTOR_MASK | StateLoc.CTX_POS_MASK | StateLoc.CTX_DIM_MASK, 0,
                    ScoreEffect.ALL, StorageEffect.NONE, EntityEffect.NONE,
                    false, false, false, false))
            .build());

    /**
     * Tri-state dynamic {@code execute if/unless score <holder> <obj> matches <range>}:
     * returns {@code -1} on error (missing objective / non-single holder / null range), {@code 0} on
     * absent/mismatch, {@code 1} on match.
     * {@code args = [holderHandle (OBJECT), objectiveHandle (OBJECT), rangeOrMinMax (OBJECT)] -> INT}.
     */
    public static final OpDesc QUERY_SCORE_MATCHES_DYN = register(OpDesc.builder("query.score_matches_dyn", "scoreMatchesDyn")
            .category(OpCategory.QUERY)
            .returnType(ValueType.INT)
            .argKinds(ArgKind.OBJECT, ArgKind.OBJECT, ArgKind.OBJECT)
            .needsLevel(true).needsExecutor(true).needsPos(true)
            .countsQuota(false).producesResult(false).queryCost(25)
            .effect(new EffectSummary(
                    StateLoc.CTX_EXECUTOR_MASK | StateLoc.CTX_POS_MASK | StateLoc.CTX_DIM_MASK, 0,
                    ScoreEffect.READ_ALL, StorageEffect.NONE, EntityEffect.READ_ALL,
                    false, false, false, false))
            .build());

    /**
     * Tri-state dynamic {@code execute if/unless score <lh> <lo> (<|<=|=|>=|>) <rh> <ro>}:
     * returns {@code -1} on error, {@code 0} on absent/false, {@code 1} on true.
     * {@code args = [lh (OBJECT), lo (OBJECT), cmpOrd (INT), rh (OBJECT), ro (OBJECT)] -> INT}.
     */
    public static final OpDesc QUERY_SCORE_COMPARE_DYN = register(OpDesc.builder("query.score_compare_dyn", "scoreCompareDyn")
            .category(OpCategory.QUERY)
            .returnType(ValueType.INT)
            .argKinds(ArgKind.OBJECT, ArgKind.OBJECT, ArgKind.INT, ArgKind.OBJECT, ArgKind.OBJECT)
            .needsLevel(true).needsExecutor(true).needsPos(true)
            .countsQuota(false).producesResult(false).queryCost(30)
            .effect(new EffectSummary(
                    StateLoc.CTX_EXECUTOR_MASK | StateLoc.CTX_POS_MASK | StateLoc.CTX_DIM_MASK, 0,
                    ScoreEffect.READ_ALL, StorageEffect.NONE, EntityEffect.READ_ALL,
                    false, false, false, false))
            .build());

    /**
     * Dynamic {@code execute store (result|success) score <holder> <obj>} commit sink helper:
     * writes {@code value} to resolved holder(s) without overwriting {@code state.lastSuccess}/{@code state.lastResult}.
     * {@code args = [holderHandle (OBJECT), objectiveHandle (OBJECT), value (INT)] -> VOID}.
     */
    public static final OpDesc SCORE_STORE_DYN = register(OpDesc.builder("score.store_dyn", "scoreStoreDyn")
            .category(OpCategory.ACTION)
            .returnType(ValueType.VOID)
            .argKinds(ArgKind.OBJECT, ArgKind.OBJECT, ArgKind.INT)
            .needsState(true).needsLevel(true).needsExecutor(true).needsPos(true)
            .countsQuota(false).producesResult(false)
            .effect(new EffectSummary(
                    StateLoc.CTX_EXECUTOR_MASK | StateLoc.CTX_POS_MASK | StateLoc.CTX_DIM_MASK, 0,
                    ScoreEffect.ALL, StorageEffect.NONE, EntityEffect.NONE,
                    false, false, false, false))
            .build());

    /**
     * Pure constructor for {@link ScoreRange} from dynamic integer bounds (returns {@code null} on
     * empty bounds or {@code lo > hi}).
     * {@code args = [lo (INT), hasLo (BOOL), hi (INT), hasHi (BOOL)] -> OBJECT}.
     */
    public static final OpDesc RANGE_MAKE_INT = register(OpDesc.builder("range.make_int", "makeIntRange")
            .category(OpCategory.PURE_FUNC)
            .returnType(ValueType.OBJECT)
            .argKinds(ArgKind.INT, ArgKind.BOOL, ArgKind.INT, ArgKind.BOOL)
            .countsQuota(false).producesResult(false).queryCost(1)
            .effect(EffectSummary.PURE)
            .build());

    /**
     * Pure constructor for {@link DoubleRange} from dynamic double bounds (returns {@code null} on
     * empty bounds, non-finite values, or {@code lo > hi}).
     * {@code args = [lo (DOUBLE), hasLo (BOOL), hi (DOUBLE), hasHi (BOOL)] -> OBJECT}.
     */
    public static final OpDesc RANGE_MAKE_DOUBLE = register(OpDesc.builder("range.make_double", "makeDoubleRange")
            .category(OpCategory.PURE_FUNC)
            .returnType(ValueType.OBJECT)
            .argKinds(ArgKind.DOUBLE, ArgKind.BOOL, ArgKind.DOUBLE, ArgKind.BOOL)
            .countsQuota(false).producesResult(false).queryCost(1)
            .effect(EffectSummary.PURE)
            .build());

    /**
     * Pure validated resource identifier composer: validates {@code ns} ({@code [a-z0-9_.-]+}) and
     * {@code path} ({@code [a-z0-9_./-]+}) and returns {@link ResourceId} (when {@code !isTag}) or
     * {@code "#" + ns + ":" + path} (when {@code isTag}), or {@code null} on invalid characters.
     * {@code args = [ns (STRING), path (STRING), isTag (BOOL)] -> OBJECT}.
     */
    public static final OpDesc ID_COMPOSE = register(OpDesc.builder("id.compose", "composeResourceId")
            .category(OpCategory.PURE_FUNC)
            .returnType(ValueType.OBJECT)
            .argKinds(ArgKind.STRING, ArgKind.STRING, ArgKind.BOOL)
            .countsQuota(false).producesResult(false).queryCost(2)
            .effect(EffectSummary.PURE)
            .build());

    /**
     * Resolves a dynamic function or {@code #tag} target ({@link ResourceId}, {@code FunctionArgument.Result},
     * or validated {@code String}) against {@code ServerFunctionLibrary}. CSE-able across non-barrier code!
     * {@code args = [idOrTag (OBJECT)] -> OBJECT}.
     */
    public static final OpDesc FN_RESOLVE = register(OpDesc.builder("fn.resolve", "resolveFunctionTarget")
            .category(OpCategory.QUERY)
            .returnType(ValueType.OBJECT)
            .argKinds(ArgKind.OBJECT)
            .needsLevel(true).countsQuota(false).producesResult(false).queryCost(10)
            .effect(new EffectSummary(StateLoc.CTX_DIM_MASK, 0, ScoreEffect.NONE, StorageEffect.NONE, EntityEffect.NONE,
                    false, false, false, false, true, false, false))
            .build());

    /**
     * Invokes a pre-resolved function or {@code #tag} target via the JIT fast path with optional
     * macro compound ({@code CompoundTag} / {@link NbtValue.NbtCompound} / {@code null}).
     * {@code args = [resolvedFn (OBJECT), macroCompoundOrNull (OBJECT)] -> VOID}.
     */
    public static final OpDesc FN_INVOKE_RESOLVED = register(OpDesc.builder("fn.invoke_resolved", "invokeResolvedFunction")
            .category(OpCategory.ACTION)
            .returnType(ValueType.VOID)
            .argKinds(ArgKind.OBJECT, ArgKind.OBJECT)
            .needsState(true).needsLevel(true).materializeCtx(true)
            .countsQuota(true).producesResult(true)
            .effect(EffectSummary.OPAQUE_BARRIER)
            .build());

    /**
     * Dynamic {@code execute if/unless function $(fn)} predicate evaluation against a resolved target.
     * {@code args = [resolvedFn (OBJECT)] -> BOOL}.
     */
    public static final OpDesc QUERY_CALL_FUNCTION_DYN = register(OpDesc.builder("query.call_function_dyn", "evalDynamicFunctionPredicate")
            .category(OpCategory.ACTION)
            .returnType(ValueType.BOOL)
            .argKinds(ArgKind.OBJECT)
            .needsState(true).needsLevel(true).materializeCtx(true)
            .countsQuota(false).producesResult(false).queryCost(100)
            .effect(EffectSummary.OPAQUE_BARRIER)
            .build());

    /**
     * Dynamic {@code tag <target> (add|remove) $(tag)} supporting static or dynamic targets and dynamic tag strings.
     * {@code args = [targetObj (OBJECT), tag (STRING), add (BOOL)] -> VOID}.
     */
    public static final OpDesc ENTITY_TAG_MODIFY_DYN = register(OpDesc.builder("entity.tag_modify_dyn", "modifyTagDyn")
            .category(OpCategory.ACTION)
            .returnType(ValueType.VOID)
            .argKinds(ArgKind.OBJECT, ArgKind.STRING, ArgKind.BOOL)
            .needsState(true).needsLevel(true).needsExecutor(true).needsPos(true)
            .countsQuota(true).producesResult(true)
            .effectFn((args, pack) -> {
                EntityRef ref = constArg(args, 0, EntityRef.class);
                long tMask = ref != null ? EffectAnalyzer.entityRefTypeMask(ref) : -1L;
                boolean nonSelf = ref == null || EffectAnalyzer.isNonSelf(ref);
                EntityEffect ee = EntityEffect.writeFieldsAndAllTags(tMask, 0L, nonSelf);
                EffectSummary res = ref != null
                        ? EffectAnalyzer.entityRefResolutionEffect(ref)
                        : new EffectSummary(
                                StateLoc.CTX_EXECUTOR_MASK | StateLoc.CTX_POS_MASK | StateLoc.CTX_DIM_MASK, 0,
                                ScoreEffect.READ_ALL, StorageEffect.NONE, EntityEffect.READ_ALL,
                                false, false, false, false);
                return res.merge(new EffectSummary(0, 0, ScoreEffect.NONE, StorageEffect.NONE, ee,
                        false, false, false, false));
            })
            .build());

    /**
     * Dynamic-object overload of {@link #RESOLVE_LEVEL} accepting {@link ResourceId}, {@code Identifier},
     * MC 26.4 {@code ResourceKey<Level>}, or {@code String} without stringification drift.
     * {@code args = [dimObj (OBJECT)] -> LEVEL}.
     */
    public static final OpDesc RESOLVE_LEVEL_DYN = register(OpDesc.builder("query.resolve_level_dyn", "resolveLevelDyn")
            .category(OpCategory.PURE_FUNC)
            .returnType(ValueType.LEVEL)
            .argKinds(ArgKind.OBJECT)
            .needsLevel(true).countsQuota(false).queryCost(2)
            .effect(new EffectSummary(StateLoc.CTX_DIM_MASK, 0, ScoreEffect.NONE, StorageEffect.NONE, EntityEffect.NONE,
                    false, false, false, false))
            .build());

    /**
     * Dynamic-object overload of {@link #LEVEL_MATCHES_DIM} accepting {@link ResourceId}, {@code Identifier},
     * MC 26.4 {@code ResourceKey<Level>}, or {@code String}.
     * {@code args = [level (LEVEL), expectedDimObj (OBJECT)] -> BOOL}.
     */
    public static final OpDesc LEVEL_MATCHES_DIM_DYN = register(OpDesc.builder("query.level_matches_dim_dyn", "levelMatchesDimDyn")
            .category(OpCategory.PURE_FUNC)
            .returnType(ValueType.BOOL)
            .argKinds(ArgKind.LEVEL, ArgKind.OBJECT)
            .needsLevel(false).countsQuota(false).queryCost(1)
            .effect(EffectSummary.PURE)
            .build());

    // ---- 12. Phase 3 Domain-2 Micro-Ops (NBT Navigation, Construction & Dynamic Paths) ----

    private static final EffectSummary NBT_READ_NAV_EFFECT = new EffectSummary(
            0, 0, ScoreEffect.NONE, StorageEffect.READ_ALL, EntityEffect.READ_ALL,
            true, false, false, false);

    private static EffectSummary nbtDynamicTargetReadEffect(List<Expr> args) {
        Integer kind = constArg(args, 0, Integer.class);
        if (kind != null) {
            if (kind == 0) {
                ResourceId ns = constArg(args, 1, ResourceId.class);
                StorageEffect ste = ns != null ? StorageEffect.read(ns, CompiledPath.ROOT) : StorageEffect.READ_ALL;
                return new EffectSummary(0, 0, ScoreEffect.NONE, ste, EntityEffect.NONE,
                        false, false, false, false);
            }
            if (kind == 1) {
                return new EffectSummary(
                        StateLoc.CTX_EXECUTOR_MASK | StateLoc.CTX_POS_MASK | StateLoc.CTX_DIM_MASK, 0,
                        ScoreEffect.READ_ALL, StorageEffect.NONE, EntityEffect.READ_ALL,
                        false, false, false, false);
            }
            if (kind == 2) {
                return new EffectSummary(StateLoc.CTX_DIM_MASK, 0,
                        ScoreEffect.NONE, StorageEffect.NONE, EntityEffect.NONE,
                        true, false, false, false);
            }
        }
        return new EffectSummary(
                StateLoc.CTX_EXECUTOR_MASK | StateLoc.CTX_POS_MASK | StateLoc.CTX_DIM_MASK, 0,
                ScoreEffect.READ_ALL, StorageEffect.READ_ALL, EntityEffect.READ_ALL,
                true, false, false, false);
    }

    private static EffectSummary nbtDynamicTargetWriteEffect(List<Expr> args) {
        Integer kind = constArg(args, 0, Integer.class);
        if (kind != null) {
            if (kind == 0) {
                ResourceId ns = constArg(args, 1, ResourceId.class);
                StorageEffect ste = ns != null
                        ? StorageEffect.read(ns, CompiledPath.ROOT).merge(StorageEffect.write(ns, CompiledPath.ROOT))
                        : StorageEffect.ALL;
                return new EffectSummary(0, 0, ScoreEffect.NONE, ste, EntityEffect.NONE,
                        false, false, false, false);
            }
            if (kind == 1) {
                EntityEffect ee = EntityEffect.READ_ALL.merge(EntityEffect.writeFieldsAndAllTags(-1L, -1L, true));
                return new EffectSummary(
                        StateLoc.CTX_EXECUTOR_MASK | StateLoc.CTX_POS_MASK | StateLoc.CTX_DIM_MASK, 0,
                        ScoreEffect.READ_ALL, StorageEffect.NONE, ee,
                        false, false, false, false);
            }
            if (kind == 2) {
                return new EffectSummary(StateLoc.CTX_DIM_MASK, 0,
                        ScoreEffect.NONE, StorageEffect.NONE, EntityEffect.NONE,
                        true, true, false, false);
            }
        }
        return EffectSummary.OPAQUE_BARRIER;
    }

    /**
     * Resolves a command storage root compound tag (read-only view for navigation; CSE-able across reads!).
     * {@code args = [storageIdObj (OBJECT)] -> OBJECT}.
     */
    public static final OpDesc NBT_STORAGE_ROOT = register(OpDesc.builder("nbt.storage_root", "getStorageRoot")
            .category(OpCategory.QUERY)
            .returnType(ValueType.OBJECT)
            .argKinds(ArgKind.OBJECT)
            .needsLevel(true).countsQuota(false).producesResult(false).queryCost(10)
            .effectFn((args, pack) -> {
                ResourceId ns = constArg(args, 0, ResourceId.class);
                StorageEffect ste = ns != null ? StorageEffect.read(ns, CompiledPath.ROOT) : StorageEffect.READ_ALL;
                return new EffectSummary(0, 0, ScoreEffect.NONE, ste, EntityEffect.NONE,
                        false, false, false, false);
            })
            .build());

    /**
     * Reads an entity's NBT snapshot once for multi-field navigation (CSE-able across reads!).
     * {@code args = [target (ENTITY)] -> OBJECT}.
     */
    public static final OpDesc NBT_ENTITY_ROOT = register(OpDesc.builder("nbt.entity_root", "getEntityRoot")
            .category(OpCategory.QUERY)
            .returnType(ValueType.OBJECT)
            .argKinds(ArgKind.ENTITY)
            .needsLevel(true).countsQuota(false).producesResult(false).queryCost(40)
            .effect(new EffectSummary(0, 0, ScoreEffect.NONE, StorageEffect.NONE, EntityEffect.READ_ALL,
                    false, false, false, false))
            .build());

    /**
     * Reads a block entity's NBT snapshot at {@code (x, y, z)} (returns {@code null} if unloaded or not a block entity).
     * {@code args = [x (DOUBLE), y (DOUBLE), z (DOUBLE)] -> OBJECT}.
     */
    public static final OpDesc NBT_BLOCK_ROOT = register(OpDesc.builder("nbt.block_root", "getBlockRoot")
            .category(OpCategory.QUERY)
            .returnType(ValueType.OBJECT)
            .argKinds(ArgKind.DOUBLE, ArgKind.DOUBLE, ArgKind.DOUBLE)
            .needsLevel(true).countsQuota(false).producesResult(false).queryCost(35)
            .effect(new EffectSummary(StateLoc.CTX_DIM_MASK, 0, ScoreEffect.NONE, StorageEffect.NONE, EntityEffect.NONE,
                    true, false, false, false))
            .build());

    /**
     * Zero-allocation direct compound key lookup ({@code CompoundTag.get(key)} or {@code null});
     * CSE-able across consecutive reads &amp; score writes while respecting storage/entity/block writes.
     * {@code args = [parentTag (OBJECT), key (STRING)] -> OBJECT}.
     */
    public static final OpDesc NBT_GET_KEY = register(OpDesc.builder("nbt.get_key", "nbtGetKey")
            .category(OpCategory.QUERY)
            .returnType(ValueType.OBJECT)
            .argKinds(ArgKind.OBJECT, ArgKind.STRING)
            .countsQuota(false).producesResult(false).queryCost(3)
            .effect(NBT_READ_NAV_EFFECT)
            .build());

    /**
     * Direct list/array indexed lookup supporting Vanilla negative indices ({@code idx < 0 ? size + idx : idx}).
     * {@code args = [parentTag (OBJECT), index (INT)] -> OBJECT}.
     */
    public static final OpDesc NBT_GET_INDEX = register(OpDesc.builder("nbt.get_index", "nbtGetIndex")
            .category(OpCategory.QUERY)
            .returnType(ValueType.OBJECT)
            .argKinds(ArgKind.OBJECT, ArgKind.INT)
            .countsQuota(false).producesResult(false).queryCost(3)
            .effect(NBT_READ_NAV_EFFECT)
            .build());

    /**
     * Terminal {@code data get} scaling &amp; result/success capture over an already-navigated tag:
     * returns scaled int (or collection/string/compound length when {@code !hasScale}) and updates
     * {@code state.lastSuccess}/{@code state.lastResult}. Read-only effect so it never blocks prefix CSE!
     * {@code args = [tagOrNull (OBJECT), scale (DOUBLE), hasScale (BOOL)] -> INT}.
     */
    public static final OpDesc NBT_TAG_TO_SCALED_INT = register(OpDesc.builder("nbt.tag_to_scaled_int", "nbtTagToScaledInt")
            .category(OpCategory.ACTION)
            .returnType(ValueType.INT)
            .argKinds(ArgKind.OBJECT, ArgKind.DOUBLE, ArgKind.BOOL)
            .needsState(true).countsQuota(true).producesResult(true)
            .effect(NBT_READ_NAV_EFFECT)
            .build());

    /**
     * Pure non-null / non-EndTag existence check for simple dynamic key/index {@code execute if/unless data}.
     * {@code args = [tagOrNull (OBJECT)] -> BOOL}.
     */
    public static final OpDesc NBT_TAG_EXISTS = register(OpDesc.builder("nbt.tag_exists", "nbtTagExists")
            .category(OpCategory.PURE_FUNC)
            .returnType(ValueType.BOOL)
            .argKinds(ArgKind.OBJECT)
            .countsQuota(false).producesResult(false).queryCost(1)
            .effect(EffectSummary.PURE)
            .build());

    /**
     * Fast direct storage compound key set ({@code set value}) with exact Vanilla unchanged-value
     * failure detection and storage persistence.
     * {@code args = [storageId (OBJECT), parentCompound (OBJECT), key (STRING), valTag (OBJECT)] -> VOID}.
     */
    public static final OpDesc NBT_STORAGE_PUT_KEY = register(OpDesc.builder("nbt.storage_put_key", "nbtStoragePutKey")
            .category(OpCategory.ACTION)
            .returnType(ValueType.VOID)
            .argKinds(ArgKind.OBJECT, ArgKind.OBJECT, ArgKind.STRING, ArgKind.OBJECT)
            .needsState(true).needsLevel(true).countsQuota(true).producesResult(true)
            .effectFn((args, pack) -> {
                ResourceId ns = constArg(args, 0, ResourceId.class);
                StorageEffect ste = ns != null
                        ? StorageEffect.read(ns, CompiledPath.ROOT).merge(StorageEffect.write(ns, CompiledPath.ROOT))
                        : StorageEffect.ALL;
                return new EffectSummary(0, 0, ScoreEffect.NONE, ste, EntityEffect.NONE,
                        false, false, false, false);
            })
            .build());

    /**
     * Fast direct storage compound key removal with exact Vanilla absent-key failure detection.
     * {@code args = [storageId (OBJECT), parentCompound (OBJECT), key (STRING)] -> VOID}.
     */
    public static final OpDesc NBT_STORAGE_REMOVE_KEY = register(OpDesc.builder("nbt.storage_remove_key", "nbtStorageRemoveKey")
            .category(OpCategory.ACTION)
            .returnType(ValueType.VOID)
            .argKinds(ArgKind.OBJECT, ArgKind.OBJECT, ArgKind.STRING)
            .needsState(true).needsLevel(true).countsQuota(true).producesResult(true)
            .effectFn((args, pack) -> {
                ResourceId ns = constArg(args, 0, ResourceId.class);
                StorageEffect ste = ns != null
                        ? StorageEffect.read(ns, CompiledPath.ROOT).merge(StorageEffect.write(ns, CompiledPath.ROOT))
                        : StorageEffect.ALL;
                return new EffectSummary(0, 0, ScoreEffect.NONE, ste, EntityEffect.NONE,
                        false, false, false, false);
            })
            .build());

    /**
     * Atomic {@code data get} for dynamic targets or complex dynamic {@code NbtPath}s ({@code []}, {@code {filter}}).
     * {@code targetKind}: {@code 0 = storage}, {@code 1 = entity}, {@code 2 = block}.
     * {@code args = [targetKind (INT), targetObj (OBJECT), nbtPathObj (OBJECT), scale (DOUBLE), hasScale (BOOL)] -> INT}.
     */
    public static final OpDesc NBT_APPLY_PATH_READ = register(OpDesc.builder("nbt.apply_path_read", "nbtApplyPathRead")
            .category(OpCategory.ACTION)
            .returnType(ValueType.INT)
            .argKinds(ArgKind.INT, ArgKind.OBJECT, ArgKind.OBJECT, ArgKind.DOUBLE, ArgKind.BOOL)
            .needsState(true).needsLevel(true).needsExecutor(true).needsPos(true)
            .countsQuota(true).producesResult(true)
            .effectFn((args, pack) -> nbtDynamicTargetReadEffect(args))
            .build());

    /**
     * Atomic {@code execute if/unless data} match count for dynamic targets or complex dynamic {@code NbtPath}s:
     * returns {@code -1} on entity/block target error (missing/multi entity, unloaded/non-BE block),
     * {@code 0} when absent, or {@code >= 1} exact match count.
     * {@code args = [targetKind (INT), targetObj (OBJECT), nbtPathObj (OBJECT)] -> INT}.
     */
    public static final OpDesc NBT_APPLY_PATH_EXISTS = register(OpDesc.builder("nbt.apply_path_exists", "nbtApplyPathExists")
            .category(OpCategory.QUERY)
            .returnType(ValueType.INT)
            .argKinds(ArgKind.INT, ArgKind.OBJECT, ArgKind.OBJECT)
            .needsLevel(true).needsExecutor(true).needsPos(true)
            .countsQuota(false).producesResult(false).queryCost(30)
            .effectFn((args, pack) -> nbtDynamicTargetReadEffect(args))
            .build());

    /**
     * Atomic {@code data modify / merge / remove} for dynamic targets or complex dynamic {@code NbtPath}s.
     * {@code opOrd = StorageOpKind.ordinal()}.
     * {@code args = [targetKind (INT), targetObj (OBJECT), nbtPathObj (OBJECT), opOrd (INT), insertIdx (INT), srcValOrTag (OBJECT)] -> VOID}.
     */
    public static final OpDesc NBT_APPLY_PATH_MODIFY = register(OpDesc.builder("nbt.apply_path_modify", "nbtApplyPathModify")
            .category(OpCategory.ACTION)
            .returnType(ValueType.VOID)
            .argKinds(ArgKind.INT, ArgKind.OBJECT, ArgKind.OBJECT, ArgKind.INT, ArgKind.INT, ArgKind.OBJECT)
            .needsState(true).needsLevel(true).needsExecutor(true).needsPos(true)
            .countsQuota(true).producesResult(true)
            .effectFn((args, pack) -> nbtDynamicTargetWriteEffect(args))
            .build());

    /**
     * Dynamic {@code execute store (result|success) (storage|entity|block) ...} commit sink:
     * writes scaled boxed numeric tag without clobbering {@code state.lastSuccess}/{@code state.lastResult}.
     * {@code args = [targetKind (INT), targetObj (OBJECT), nbtPathObj (OBJECT), numTypeOrd (INT), scale (DOUBLE), intVal (INT)] -> VOID}.
     */
    public static final OpDesc NBT_STORE_DYN = register(OpDesc.builder("nbt.store_dyn", "nbtStoreDyn")
            .category(OpCategory.ACTION)
            .returnType(ValueType.VOID)
            .argKinds(ArgKind.INT, ArgKind.OBJECT, ArgKind.OBJECT, ArgKind.INT, ArgKind.DOUBLE, ArgKind.INT)
            .needsState(true).needsLevel(true).needsExecutor(true).needsPos(true)
            .countsQuota(false).producesResult(false)
            .effectFn((args, pack) -> nbtDynamicTargetWriteEffect(args))
            .build());

    /**
     * Pure persistent segment-chain builder step ({@link NbtPathChain.Node}) feeding {@link #NBT_BUILD_PATH_DYN}.
     * {@code args = [prevNodeOrNull (OBJECT), segKind (INT), primary (OBJECT), secondary (OBJECT)] -> OBJECT}.
     */
    public static final OpDesc NBT_PATH_PUSH = register(OpDesc.builder("nbt.path_push", "nbtPathPush")
            .category(OpCategory.PURE_FUNC)
            .returnType(ValueType.OBJECT)
            .argKinds(ArgKind.OBJECT, ArgKind.INT, ArgKind.OBJECT, ArgKind.OBJECT)
            .countsQuota(false).producesResult(false).queryCost(1)
            .effect(EffectSummary.PURE)
            .build());

    /**
     * Pure {@code Node[]} splicer converting an {@link NbtPathChain.Node} chain into a live
     * Mojang {@code NbtPathArgument.NbtPath} (or {@link CompiledPath} in MC-free runtimes),
     * reusing pre-linked static {@code NbtPathArgument.Node} instances. CSE-able across lines!
     * {@code args = [pathChainTail (OBJECT)] -> OBJECT}.
     */
    public static final OpDesc NBT_BUILD_PATH_DYN = register(OpDesc.builder("nbt.build_path_dyn", "buildDynamicNbtPath")
            .category(OpCategory.PURE_FUNC)
            .returnType(ValueType.OBJECT)
            .argKinds(ArgKind.OBJECT)
            .countsQuota(false).producesResult(false).queryCost(3)
            .effect(EffectSummary.PURE)
            .build());

    // ---- 13. Phase 4 Domain-3 Micro-Ops (Plain-Entity SSA & Dynamic Selector Buckets) ----

    private static final EffectSummary DYNAMIC_SELECTOR_QUERY_EFFECT = new EffectSummary(
            StateLoc.CTX_EXECUTOR_MASK | StateLoc.CTX_POS_MASK | StateLoc.CTX_ROT_MASK
                    | StateLoc.CTX_DIM_MASK | StateLoc.CTX_ANCHOR_MASK,
            0,
            ScoreEffect.READ_ALL,
            StorageEffect.READ_ALL,
            EntityEffect.READ_ALL,
            true, false, false, false,
            true, false, false,
            true, false, false);

    private static final EffectSummary DYNAMIC_SELECTOR_QUERY_RNG_EFFECT = new EffectSummary(
            StateLoc.CTX_EXECUTOR_MASK | StateLoc.CTX_POS_MASK | StateLoc.CTX_ROT_MASK
                    | StateLoc.CTX_DIM_MASK | StateLoc.CTX_ANCHOR_MASK,
            0,
            ScoreEffect.READ_ALL,
            StorageEffect.READ_ALL,
            EntityEffect.READ_ALL,
            true, false, false, false,
            true, false, true,
            true, false, false);

    /**
     * Resolves a single {@code Entity} SSA local from a {@link DynamicSelectorSpec}, pre-parsed
     * {@code EntitySelector}, {@link EntityRef}, or {@code String} target (returns {@code null}
     * on 0 or &gt;1 matches — exact Vanilla single-entity semantics).
     * {@code args = [selectorOrTarget (OBJECT)] -> ENTITY}.
     */
    public static final OpDesc ENTITY_RESOLVE_DYN = register(OpDesc.builder("entity.resolve_dyn", "resolveEntityDyn")
            .category(OpCategory.QUERY)
            .returnType(ValueType.ENTITY)
            .argKinds(ArgKind.OBJECT)
            .needsLevel(true).needsExecutor(true).needsPos(true)
            .countsQuota(false).producesResult(false).queryCost(20)
            .effectFn((args, pack) -> {
                EntityRef ref = constArg(args, 0, EntityRef.class);
                if (ref != null) return EffectAnalyzer.entityRefResolutionEffect(ref);
                SelectorPlan sp = constArg(args, 0, SelectorPlan.class);
                if (sp != null) return EffectAnalyzer.selectorReadEffect(sp);
                return DYNAMIC_SELECTOR_QUERY_EFFECT;
            })
            .build());

    /**
     * Directly teleports a resolved {@code Entity} SSA local with ZERO selector re-lookup.
     * {@code args = [target (ENTITY), x (DOUBLE), y (DOUBLE), z (DOUBLE), yaw (FLOAT), pitch (FLOAT), hasRot (BOOL)] -> VOID}.
     */
    public static final OpDesc ENTITY_TELEPORT_LOCAL = register(OpDesc.builder("entity.teleport_local", "teleportEntityLocal")
            .category(OpCategory.ACTION)
            .returnType(ValueType.VOID)
            .argKinds(ArgKind.ENTITY, ArgKind.DOUBLE, ArgKind.DOUBLE, ArgKind.DOUBLE,
                    ArgKind.FLOAT, ArgKind.FLOAT, ArgKind.BOOL)
            .needsState(true).needsLevel(true)
            .countsQuota(true).producesResult(true)
            .effectFn((args, pack) -> {
                Boolean hasRot = constArg(args, 6, Boolean.class);
                long fMask = EntityFieldId.ALL_POS_MASK | (Boolean.TRUE.equals(hasRot) ? EntityFieldId.ALL_ROT_MASK : 0L);
                boolean isSelf = args != null && !args.isEmpty()
                        && args.get(0) instanceof Expr.Load ld && ld.loc().equals(StateLoc.CTX_EXECUTOR);
                EntityEffect ee = EntityEffect.writeFields(-1L, fMask, !isSelf);
                return new EffectSummary(StateLoc.CTX_DIM_MASK, 0, ScoreEffect.NONE, StorageEffect.NONE, ee,
                        false, false, false, false);
            })
            .build());

    /**
     * Directly rotates a resolved {@code Entity} SSA local with ZERO selector re-lookup.
     * {@code args = [target (ENTITY), yaw (FLOAT), pitch (FLOAT), yawRel (BOOL), pitchRel (BOOL)] -> VOID}.
     */
    public static final OpDesc ENTITY_ROTATE_LOCAL = register(OpDesc.builder("entity.rotate_local", "rotateEntityLocal")
            .category(OpCategory.ACTION)
            .returnType(ValueType.VOID)
            .argKinds(ArgKind.ENTITY, ArgKind.FLOAT, ArgKind.FLOAT, ArgKind.BOOL, ArgKind.BOOL)
            .needsState(true)
            .countsQuota(true).producesResult(true)
            .effectFn((args, pack) -> {
                boolean isSelf = args != null && !args.isEmpty()
                        && args.get(0) instanceof Expr.Load ld && ld.loc().equals(StateLoc.CTX_EXECUTOR);
                EntityEffect ee = EntityEffect.writeFields(-1L, EntityFieldId.ALL_ROT_MASK, !isSelf);
                return new EffectSummary(0, 0, ScoreEffect.NONE, StorageEffect.NONE, ee,
                        false, false, false, false);
            })
            .build());

    /**
     * Directly adds or removes a dynamic {@code tag} on a resolved {@code Entity} SSA local.
     * {@code args = [target (ENTITY), tag (STRING), add (BOOL)] -> VOID}.
     */
    public static final OpDesc ENTITY_TAG_LOCAL = register(OpDesc.builder("entity.tag_local", "modifyTagLocal")
            .category(OpCategory.ACTION)
            .returnType(ValueType.VOID)
            .argKinds(ArgKind.ENTITY, ArgKind.STRING, ArgKind.BOOL)
            .needsState(true)
            .countsQuota(true).producesResult(true)
            .effectFn((args, pack) -> {
                boolean isSelf = args != null && !args.isEmpty()
                        && args.get(0) instanceof Expr.Load ld && ld.loc().equals(StateLoc.CTX_EXECUTOR);
                String tag = constArg(args, 1, String.class);
                EntityEffect ee = (tag != null && !tag.isEmpty())
                        ? EntityEffect.writeTag(-1L, tag, !isSelf)
                        : EntityEffect.writeFieldsAndAllTags(-1L, 0L, !isSelf);
                return new EffectSummary(0, 0, ScoreEffect.NONE, StorageEffect.NONE, ee,
                        false, false, false, false);
            })
            .build());

    /**
     * O(1) {@code entity.getTags().contains(tag)} (or {@code isEmpty()} when {@code tag.isEmpty()})
     * check on a resolved {@code Entity} SSA local, used by IR Filter Pushdown for dynamic {@code tag=$(t)}.
     * {@code args = [target (ENTITY), tag (STRING)] -> BOOL}.
     */
    public static final OpDesc ENTITY_HAS_TAG_LOCAL = register(OpDesc.builder("entity.has_tag_local", "entityHasTagLocal")
            .category(OpCategory.QUERY)
            .returnType(ValueType.BOOL)
            .argKinds(ArgKind.ENTITY, ArgKind.STRING)
            .countsQuota(false).producesResult(false).queryCost(2)
            .effectFn((args, pack) -> {
                boolean isSelf = args != null && !args.isEmpty()
                        && args.get(0) instanceof Expr.Load ld && ld.loc().equals(StateLoc.CTX_EXECUTOR);
                String tag = constArg(args, 1, String.class);
                EntityEffect ee = (tag != null && !tag.isEmpty())
                        ? EntityEffect.readSelector(-1L, Set.of(tag), false, 0L, !isSelf)
                        : EntityEffect.readSelector(-1L, Set.of(), true, 0L, !isSelf);
                return new EffectSummary(0, 0, ScoreEffect.NONE, StorageEffect.NONE, ee,
                        false, false, false, false);
            })
            .build());

    /**
     * O(1) squared-distance range check against current {@code (x, y, z)} context on an {@code Entity}
     * SSA local, used by IR Filter Pushdown for dynamic {@code distance=$(lo)..$(hi)}.
     * {@code args = [target (ENTITY), minDist (DOUBLE), maxDist (DOUBLE), hasMin (BOOL), hasMax (BOOL)] -> BOOL}.
     */
    public static final OpDesc ENTITY_IN_DISTANCE_LOCAL = register(OpDesc.builder("entity.in_distance_local", "entityInDistanceLocal")
            .category(OpCategory.QUERY)
            .returnType(ValueType.BOOL)
            .argKinds(ArgKind.ENTITY, ArgKind.DOUBLE, ArgKind.DOUBLE, ArgKind.BOOL, ArgKind.BOOL)
            .needsPos(true)
            .countsQuota(false).producesResult(false).queryCost(2)
            .effectFn((args, pack) -> {
                boolean isSelf = args != null && !args.isEmpty()
                        && args.get(0) instanceof Expr.Load ld && ld.loc().equals(StateLoc.CTX_EXECUTOR);
                EntityEffect ee = EntityEffect.readFields(-1L, EntityFieldId.ALL_POS_MASK, !isSelf);
                return new EffectSummary(StateLoc.CTX_POS_MASK, 0, ScoreEffect.NONE, StorageEffect.NONE, ee,
                        false, false, false, false);
            })
            .build());

    /**
     * O(1) {@code entity.getName().getString().equals(name)} (with {@code negated} flag) check on an
     * {@code Entity} SSA local, used by IR Filter Pushdown for dynamic {@code name=$(n)}.
     * {@code args = [target (ENTITY), name (STRING), negated (BOOL)] -> BOOL}.
     */
    public static final OpDesc ENTITY_MATCHES_NAME_LOCAL = register(OpDesc.builder("entity.matches_name_local", "entityMatchesNameLocal")
            .category(OpCategory.QUERY)
            .returnType(ValueType.BOOL)
            .argKinds(ArgKind.ENTITY, ArgKind.STRING, ArgKind.BOOL)
            .countsQuota(false).producesResult(false).queryCost(2)
            .effectFn((args, pack) -> {
                boolean isSelf = args != null && !args.isEmpty()
                        && args.get(0) instanceof Expr.Load ld && ld.loc().equals(StateLoc.CTX_EXECUTOR);
                EntityEffect ee = EntityEffect.readFields(-1L, -1L, !isSelf);
                return new EffectSummary(0, 0, ScoreEffect.NONE, StorageEffect.NONE, ee,
                        false, false, false, false);
            })
            .build());

    /**
     * Pure persistent dynamic-selector clause builder chaining one dynamic clause onto a static
     * {@link SelectorPlan} base or prior {@link DynamicSelectorSpec}. Zero {@code Object[]} varargs!
     * {@code args = [base (OBJECT), clauseKind (INT), value (OBJECT), negated (BOOL)] -> OBJECT}.
     */
    public static final OpDesc SELECTOR_WITH_CLAUSE = register(OpDesc.builder("selector.with_clause", "selectorWithClause")
            .category(OpCategory.PURE_FUNC)
            .returnType(ValueType.OBJECT)
            .argKinds(ArgKind.OBJECT, ArgKind.INT, ArgKind.OBJECT, ArgKind.BOOL)
            .countsQuota(false).producesResult(false).queryCost(2)
            .effect(EffectSummary.PURE)
            .build());

    /**
     * Evaluates a {@link DynamicSelectorSpec} (or live {@code EntitySelector} / {@code String})
     * via {@code EntityIndexAccess} dynamic bucket intersection and spatial AABB pruning.
     * {@code args = [selectorSpec (OBJECT), snapshot (BOOL)] -> OBJECT (List<Entity>)}.
     */
    public static final OpDesc SELECTOR_SELECT_DYN = register(OpDesc.builder("selector.select_dyn", "selectEntitiesDyn")
            .category(OpCategory.QUERY)
            .returnType(ValueType.OBJECT)
            .argKinds(ArgKind.OBJECT, ArgKind.BOOL)
            .needsLevel(true).needsExecutor(true).needsPos(true)
            .countsQuota(false).producesResult(false).queryCost(60)
            .effectFn((args, pack) -> {
                SelectorPlan sp = constArg(args, 0, SelectorPlan.class);
                return sp != null ? EffectAnalyzer.selectorReadEffect(sp) : DYNAMIC_SELECTOR_QUERY_RNG_EFFECT;
            })
            .build());

    /**
     * O(1) short-circuiting existence check via {@code EntityIndexAccess} dynamic bucket intersection
     * (used by {@code execute if/unless entity @e[tag=$(t), ...]}).
     * {@code args = [selectorSpec (OBJECT)] -> BOOL}.
     */
    public static final OpDesc SELECTOR_HAS_ANY_DYN = register(OpDesc.builder("selector.has_any_dyn", "hasAnyEntityDyn")
            .category(OpCategory.QUERY)
            .returnType(ValueType.BOOL)
            .argKinds(ArgKind.OBJECT)
            .needsLevel(true).needsExecutor(true).needsPos(true)
            .countsQuota(false).producesResult(false).queryCost(40)
            .effectFn((args, pack) -> {
                SelectorPlan sp = constArg(args, 0, SelectorPlan.class);
                return sp != null ? EffectAnalyzer.selectorReadEffect(sp) : DYNAMIC_SELECTOR_QUERY_EFFECT;
            })
            .build());

    /**
     * Indexed entity match count via {@code EntityIndexAccess} dynamic bucket intersection
     * (used when {@code execute store result ... if entity @e[tag=$(t)]} observes the exact count).
     * {@code args = [selectorSpec (OBJECT)] -> INT}.
     */
    public static final OpDesc SELECTOR_COUNT_DYN = register(OpDesc.builder("selector.count_dyn", "countEntitiesDyn")
            .category(OpCategory.QUERY)
            .returnType(ValueType.INT)
            .argKinds(ArgKind.OBJECT)
            .needsLevel(true).needsExecutor(true).needsPos(true)
            .countsQuota(false).producesResult(false).queryCost(60)
            .effectFn((args, pack) -> {
                SelectorPlan sp = constArg(args, 0, SelectorPlan.class);
                return sp != null ? EffectAnalyzer.selectorReadEffect(sp) : DYNAMIC_SELECTOR_QUERY_EFFECT;
            })
            .build());

    private static boolean scoreCheckUsesRandomSelector(List<Expr> args) {
        for (Expr a : args) {
            if (a instanceof Expr.Const c && c.value() instanceof ScoreHolder.Selected sel
                    && sel.selector().sort() == SelectorPlan.SelectorSort.RANDOM) {
                return true;
            }
        }
        return false;
    }
}
