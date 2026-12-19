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
                int ctx = ref != null ? EffectAnalyzer.entityRefCtxRead(ref) : StateLoc.CTX_EXECUTOR_MASK;
                return new EffectSummary(ctx, 0, ScoreEffect.NONE, StorageEffect.NONE, EntityEffect.NONE,
                        false, false, false, false);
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
                if (ref == null) return EffectSummary.PURE;
                int ctx = EffectAnalyzer.entityRefCtxRead(ref);
                EntityEffect ee = EffectAnalyzer.entityRefReadEffect(ref);
                ScoreEffect se = ref instanceof EntityRef.SingleSelector ss
                        ? EffectAnalyzer.selectorReadEffect(ss.selector()).scores()
                        : ScoreEffect.NONE;
                return new EffectSummary(ctx, 0, se, StorageEffect.NONE, ee, false, false, false, false);
            })
            .build());

    /** {@code tp / teleport <target> <x> <y> <z> [<yaw> <pitch>]} */
    public static final OpDesc ENTITY_TELEPORT = register(OpDesc.builder("entity.teleport", "teleportEntity")
            .category(OpCategory.ACTION)
            .returnType(ValueType.VOID)
            .argKinds(ArgKind.CONST_OBJ, ArgKind.DOUBLE, ArgKind.DOUBLE, ArgKind.DOUBLE, ArgKind.FLOAT, ArgKind.FLOAT, ArgKind.BOOL)
            .needsState(true).needsLevel(true).needsExecutor(true).needsPos(true)
            .countsQuota(true).producesResult(true)
            .effectFn((args, pack) -> {
                EntityRef ref = constArg(args, 0, EntityRef.class);
                Boolean hasRot = constArg(args, 6, Boolean.class);
                int ctx = ref != null ? EffectAnalyzer.entityRefCtxRead(ref) : StateLoc.CTX_EXECUTOR_MASK;
                ScoreEffect se = ref instanceof EntityRef.SingleSelector ss
                        ? EffectAnalyzer.selectorReadEffect(ss.selector()).scores()
                        : ScoreEffect.NONE;
                long fMask = EntityFieldId.ALL_POS_MASK | (Boolean.TRUE.equals(hasRot) ? EntityFieldId.ALL_ROT_MASK : 0L);
                EntityEffect ee = EntityEffect.writeFields(
                        ref != null ? EffectAnalyzer.entityRefTypeMask(ref) : -1L,
                        fMask,
                        ref == null || EffectAnalyzer.isNonSelf(ref));
                return new EffectSummary(ctx, 0, se, StorageEffect.NONE, ee, false, false, false, false);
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
                int ctx = ref != null ? EffectAnalyzer.entityRefCtxRead(ref) : StateLoc.CTX_EXECUTOR_MASK;
                ScoreEffect se = ref instanceof EntityRef.SingleSelector ss
                        ? EffectAnalyzer.selectorReadEffect(ss.selector()).scores()
                        : ScoreEffect.NONE;
                EntityEffect ee = EntityEffect.writeFields(
                        ref != null ? EffectAnalyzer.entityRefTypeMask(ref) : -1L,
                        EntityFieldId.ALL_ROT_MASK,
                        ref == null || EffectAnalyzer.isNonSelf(ref));
                return new EffectSummary(ctx, 0, se, StorageEffect.NONE, ee, false, false, false, false);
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
                int ctx = ref != null ? EffectAnalyzer.entityRefCtxRead(ref) : StateLoc.CTX_EXECUTOR_MASK;
                return EffectSummary.callbackCapable(ctx);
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
                int ctx = ref != null ? EffectAnalyzer.entityRefCtxRead(ref) : StateLoc.CTX_EXECUTOR_MASK;
                ScoreEffect se = ref instanceof EntityRef.SingleSelector ss
                        ? EffectAnalyzer.selectorReadEffect(ss.selector()).scores()
                        : ScoreEffect.NONE;
                long fMask = field != null ? field.bitMask() : -1L;
                EntityEffect ee = EntityEffect.readFields(
                        ref != null ? EffectAnalyzer.entityRefTypeMask(ref) : -1L,
                        fMask,
                        ref == null || EffectAnalyzer.isNonSelf(ref));
                return new EffectSummary(ctx, 0, se, StorageEffect.NONE, ee, false, false, false, false);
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
                return slot != null ? new StateLoc.Score(slot).readEffect() : EffectSummary.OPAQUE_BARRIER;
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
                return slot != null ? new StateLoc.Score(slot).writeEffect() : EffectSummary.OPAQUE_BARRIER;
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
                return slot != null ? new StateLoc.Score(slot).writeEffect() : EffectSummary.OPAQUE_BARRIER;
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
                return loc.readEffect().merge(loc.writeEffect());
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
                return loc.readEffect().merge(loc.writeEffect());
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
                return la.readEffect().merge(la.writeEffect()).merge(lb.readEffect()).merge(lb.writeEffect());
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
                        ? dstLoc.readEffect()
                        : ((kind == ScoreArithKind.SET || kind == ScoreArithKind.ASSIGN || kind == ScoreArithKind.RESET)
                                ? dstLoc.writeEffect()
                                : dstLoc.readEffect().merge(dstLoc.writeEffect()));
                if (rhsExpr != null) {
                    eff = eff.merge(EffectAnalyzer.analyzeExprStatic(rhsExpr, pack));
                    if (kind == ScoreArithKind.SWAP && rhsExpr instanceof Expr.Load ld && ld.loc() instanceof StateLoc.Score sr) {
                        eff = eff.merge(sr.writeEffect());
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
                CompiledPath path = constArg(args, 1, CompiledPath.class);
                Integer opOrd = constArg(args, 2, Integer.class);
                NbtValueExpr val = constArg(args, 3, NbtValueExpr.class);
                if (ns == null || path == null || opOrd == null) return EffectSummary.OPAQUE_BARRIER;
                StorageOpKind kind = StorageOpKind.values()[opOrd];
                StorageEffect ste = (kind == StorageOpKind.GET) ? StorageEffect.read(ns, path) : StorageEffect.write(ns, path);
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
            .needsLevel(true).needsExecutor(true).needsPos(true).countsQuota(false).queryCost(50)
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
            .needsState(true).needsLevel(true).needsExecutor(true).needsPos(true).countsQuota(false).queryCost(3)
            .effectFn((args, pack) -> {
                ResourceId predId = constArg(args, 0, ResourceId.class);
                if (predId == null || pack == null) return EffectSummary.OPAQUE_BARRIER;
                PredExpr expr = pack.predicate(predId);
                return expr != null ? EffectAnalyzer.analyzePredicate(expr) : EffectSummary.OPAQUE_BARRIER;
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
                int ctx = ref != null ? EffectAnalyzer.entityRefCtxRead(ref) : StateLoc.CTX_EXECUTOR_MASK;
                EntityEffect ee = EntityEffect.readFields(
                        ref != null ? EffectAnalyzer.entityRefTypeMask(ref) : -1L,
                        -1L,
                        ref == null || EffectAnalyzer.isNonSelf(ref));
                return new EffectSummary(ctx, 0, ScoreEffect.NONE, StorageEffect.NONE, ee, false, false, false, false);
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

    /** {@code execute if loaded <x> <y> <z>} -> boolean */
    public static final OpDesc CHUNK_LOADED = register(OpDesc.builder("query.chunk_loaded", "isChunkLoaded")
            .category(OpCategory.QUERY)
            .returnType(ValueType.BOOL)
            .argKinds(ArgKind.DOUBLE, ArgKind.DOUBLE, ArgKind.DOUBLE)
            .needsLevel(true).countsQuota(false).queryCost(10)
            .effect(new EffectSummary(StateLoc.CTX_DIM_MASK, 0, ScoreEffect.NONE, StorageEffect.NONE, EntityEffect.NONE,
                    true, false, false, false))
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
                    true, false, false, false, false, false, false);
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
                readsBlocks, false, false, false, false, false, false);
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
     * {@code args = [rawTemplate (CONST_OBJ), lineParamNames (CONST_OBJ), EffectSummary (CONST_OBJ)]}.
     */
    public static final OpDesc MACRO_TEMPLATE_LINE = register(OpDesc.builder("macro.template_line", "invokeMacroTemplateLine")
            .category(OpCategory.MACRO_TEMPLATE)
            .returnType(ValueType.VOID)
            .argKinds(ArgKind.CONST_OBJ, ArgKind.CONST_OBJ)
            .needsState(true).needsLevel(true).needsMacroContext(true)
            .materializeCtx(true).countsQuota(true).producesResult(true)
            .effectFn((args, pack) -> {
                EffectSummary eff = constArg(args, 2, EffectSummary.class);
                return eff != null ? eff : EffectSummary.OPAQUE_BARRIER;
            })
            .build());

    /**
     * Unrecognized opaque command fallback:
     * {@code args = [rawText (CONST_OBJ), EffectSummary (CONST_OBJ)]}.
     */
    public static final OpDesc OPAQUE_ACTION = register(OpDesc.builder("world.opaque", "invokeOpaque")
            .category(OpCategory.OPAQUE)
            .returnType(ValueType.VOID)
            .argKinds(ArgKind.CONST_OBJ)
            .needsState(true).needsLevel(true)
            .materializeCtx(true).countsQuota(true).producesResult(true)
            .effectFn((args, pack) -> {
                EffectSummary eff = constArg(args, 1, EffectSummary.class);
                return eff != null ? eff : EffectSummary.OPAQUE_BARRIER;
            })
            .build());

    /**
     * Precisely effect-annotated Vanilla command executed via cached Brigadier dispatcher:
     * {@code args = [rawCmd (STRING), invalidatesBlockCache (BOOL), EffectSummary (IR-only metadata at idx 2)]}.
     * <p>
     * Separates compile-time effect analysis (barrier removal, LICM, Fence-Elim, typed spawn
     * disambiguation) from hand-rolled Vanilla command execution across Minecraft versions.
     * Runtime signature: {@code invokeAnnotatedCommand(JitExecState, Level, String rawCmd, boolean invalidatesBlockCache)}.
     */
    public static final OpDesc ANNOTATED_OPAQUE_CMD = register(OpDesc.builder("vanilla.annotated_cmd", "invokeAnnotatedCommand")
            .category(OpCategory.ACTION)
            .returnType(ValueType.VOID)
            .argKinds(ArgKind.STRING, ArgKind.BOOL)
            .needsState(true).needsLevel(true)
            .materializeCtx(true).countsQuota(true).producesResult(true)
            .effectFn((args, pack) -> {
                EffectSummary eff = constArg(args, 2, EffectSummary.class);
                return eff != null ? eff : EffectSummary.OPAQUE_BARRIER;
            })
            .build());

    // === VANILLA COMMAND COVERAGE ===

    private static final long PLAYER_TYPE_MASK = SelectorPlan.typeBit("minecraft:player");
    private static final long ITEM_ENTITY_TYPE_MASK = SelectorPlan.typeBit("minecraft:item");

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

    /** {@code execute if/unless data block <pos> <path>} -> boolean. */
    public static final OpDesc BLOCK_DATA_EXISTS = register(OpDesc.builder("query.block_data_exists", "blockDataExists")
            .category(OpCategory.QUERY)
            .returnType(ValueType.BOOL)
            .argKinds(ArgKind.DOUBLE, ArgKind.DOUBLE, ArgKind.DOUBLE, ArgKind.CONST_OBJ)
            .needsLevel(true).countsQuota(false).queryCost(20)
            .effect(new EffectSummary(StateLoc.CTX_DIM_MASK, 0, ScoreEffect.NONE, StorageEffect.NONE, EntityEffect.NONE,
                    true, false, false, false))
            .build());

    // ---- 8. Extended Teleport, Rotate, Scoreboard, Trigger, Entity/Block Data ----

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
                int ctx = (src != null ? EffectAnalyzer.entityRefCtxRead(src) : StateLoc.CTX_EXECUTOR_MASK)
                        | (dst != null ? EffectAnalyzer.entityRefCtxRead(dst) : StateLoc.CTX_EXECUTOR_MASK)
                        | StateLoc.CTX_DIM_MASK;
                ScoreEffect se = EffectAnalyzer.entityRefScoreEffect(src).merge(EffectAnalyzer.entityRefScoreEffect(dst));
                EntityEffect readDst = EntityEffect.readFields(
                        dst != null ? EffectAnalyzer.entityRefTypeMask(dst) : -1L,
                        EntityFieldId.ALL_POS_MASK | EntityFieldId.ALL_ROT_MASK, true);
                EntityEffect writeSrc = EntityEffect.writeFields(
                        src != null ? EffectAnalyzer.entityRefTypeMask(src) : -1L,
                        EntityFieldId.ALL_POS_MASK | EntityFieldId.ALL_ROT_MASK,
                        src == null || EffectAnalyzer.isNonSelf(src));
                return new EffectSummary(ctx, 0, se, StorageEffect.NONE, readDst.merge(writeSrc),
                        false, false, false, false);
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
                int ctx = (src != null ? EffectAnalyzer.entityRefCtxRead(src) : StateLoc.CTX_EXECUTOR_MASK)
                        | (faceRef != null ? EffectAnalyzer.entityRefCtxRead(faceRef) : 0)
                        | StateLoc.CTX_DIM_MASK | StateLoc.CTX_ANCHOR_MASK;
                ScoreEffect se = EffectAnalyzer.entityRefScoreEffect(src)
                        .merge(faceRef != null ? EffectAnalyzer.entityRefScoreEffect(faceRef) : ScoreEffect.NONE);
                EntityEffect ee = EntityEffect.writeFields(
                        src != null ? EffectAnalyzer.entityRefTypeMask(src) : -1L,
                        EntityFieldId.ALL_POS_MASK | EntityFieldId.ALL_ROT_MASK,
                        src == null || EffectAnalyzer.isNonSelf(src));
                if (faceRef != null) {
                    ee = ee.merge(EntityEffect.readFields(EffectAnalyzer.entityRefTypeMask(faceRef),
                            EntityFieldId.ALL_POS_MASK, true));
                }
                return new EffectSummary(ctx, 0, se, StorageEffect.NONE, ee, false, false, false, false);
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
                int ctx = (ref != null ? EffectAnalyzer.entityRefCtxRead(ref) : StateLoc.CTX_EXECUTOR_MASK)
                        | (faceRef != null ? EffectAnalyzer.entityRefCtxRead(faceRef) : 0)
                        | StateLoc.CTX_ANCHOR_MASK;
                ScoreEffect se = EffectAnalyzer.entityRefScoreEffect(ref)
                        .merge(faceRef != null ? EffectAnalyzer.entityRefScoreEffect(faceRef) : ScoreEffect.NONE);
                EntityEffect ee = EntityEffect.writeFields(
                        ref != null ? EffectAnalyzer.entityRefTypeMask(ref) : -1L,
                        EntityFieldId.ALL_ROT_MASK,
                        ref == null || EffectAnalyzer.isNonSelf(ref));
                if (faceRef != null) {
                    ee = ee.merge(EntityEffect.readFields(EffectAnalyzer.entityRefTypeMask(faceRef),
                            EntityFieldId.ALL_POS_MASK, true));
                }
                return new EffectSummary(ctx, 0, se, StorageEffect.NONE, ee, false, false, false, false);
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
                int ctx = holder != null ? EffectAnalyzer.scoreHolderCtxRead(holder) : 0;
                EntityEffect ee = holder != null ? EffectAnalyzer.scoreHolderEntityEffect(holder) : EntityEffect.NONE;
                ScoreEffect se;
                if (optObj != null && !optObj.isEmpty()) {
                    se = new ScoreEffect(java.util.Set.of(),
                            java.util.Set.of(new ScoreEffect.DummyKey(ScoreEffect.DummyKey.ANY_HOLDER, optObj)),
                            false, false, java.util.Set.of(), java.util.Set.of(optObj), false, false);
                } else {
                    se = new ScoreEffect(java.util.Set.of(), java.util.Set.of(), false, true,
                            java.util.Set.of(), java.util.Set.of(), false, true);
                }
                if (holder instanceof ScoreHolder.Selected sel) {
                    se = se.merge(EffectAnalyzer.selectorReadEffect(sel.selector()).scores());
                }
                return new EffectSummary(ctx, 0, se, StorageEffect.NONE, ee, false, false, false, false);
            })
            .build());

    /** {@code scoreboard players display (name|numberformat) ...} — non-mutating display metadata (may read text components). */
    public static final OpDesc SCORE_DISPLAY = register(OpDesc.builder("score.display", "scoreDisplay")
            .category(OpCategory.ACTION)
            .returnType(ValueType.VOID)
            .argKinds(ArgKind.CONST_OBJ)
            .needsState(true).needsLevel(true)
            .materializeCtx(true).countsQuota(true).producesResult(true)
            .effectFn((args, pack) -> {
                String rawText = constArg(args, 0, String.class);
                return computeVisualAudioEffect(VisualAudioKind.TELLRAW, rawText, false);
            })
            .build());

    /** {@code trigger <objective> [add|set <value>]} */
    public static final OpDesc SCORE_TRIGGER = register(OpDesc.builder("score.trigger", "triggerScore")
            .category(OpCategory.ACTION)
            .returnType(ValueType.VOID)
            .argKinds(ArgKind.STRING, ArgKind.INT, ArgKind.INT)
            .needsState(true).needsLevel(true).needsExecutor(true)
            .countsQuota(true).producesResult(true)
            .effectFn((args, pack) -> {
                String obj = constArg(args, 0, String.class);
                ScoreEffect se = obj != null
                        ? new ScoreEffect(java.util.Set.of(), java.util.Set.of(), false, false,
                                java.util.Set.of(obj), java.util.Set.of(obj), false, false)
                        : ScoreEffect.ALL;
                return new EffectSummary(StateLoc.CTX_EXECUTOR_MASK, 0, se, StorageEffect.NONE, EntityEffect.NONE,
                        false, false, false, false);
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
                int ctx = ref != null ? EffectAnalyzer.entityRefCtxRead(ref) : StateLoc.CTX_EXECUTOR_MASK;
                ScoreEffect se = EffectAnalyzer.entityRefScoreEffect(ref);
                EntityEffect ee = EntityEffect.readFields(
                        ref != null ? EffectAnalyzer.entityRefTypeMask(ref) : -1L,
                        -1L, ref == null || EffectAnalyzer.isNonSelf(ref));
                return new EffectSummary(ctx, 0, se, StorageEffect.NONE, ee, false, false, false, false);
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
                int ctx = ref != null ? EffectAnalyzer.entityRefCtxRead(ref) : StateLoc.CTX_EXECUTOR_MASK;
                ScoreEffect se = EffectAnalyzer.entityRefScoreEffect(ref);
                long tMask = ref != null ? EffectAnalyzer.entityRefTypeMask(ref) : -1L;
                boolean nonSelf = ref == null || EffectAnalyzer.isNonSelf(ref);
                boolean touchesTags = path == null || path.isEmpty() || "Tags".equals(path.topKey());
                EntityEffect ee = touchesTags
                        ? EntityEffect.writeFieldsAndAllTags(tMask, -1L, nonSelf)
                        : EntityEffect.writeFields(tMask, -1L, nonSelf);
                EffectSummary acc = new EffectSummary(ctx, 0, se, StorageEffect.NONE, ee, false, false, false, false);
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
                int ctx = ref != null ? EffectAnalyzer.entityRefCtxRead(ref) : StateLoc.CTX_EXECUTOR_MASK;
                ScoreEffect se = EffectAnalyzer.entityRefScoreEffect(ref);
                long tMask = ref != null ? EffectAnalyzer.entityRefTypeMask(ref) : -1L;
                boolean nonSelf = ref == null || EffectAnalyzer.isNonSelf(ref);
                boolean touchesTags = path == null || path.isEmpty() || "Tags".equals(path.topKey());
                EntityEffect ee = touchesTags
                        ? EntityEffect.writeFieldsAndAllTags(tMask, -1L, nonSelf)
                        : EntityEffect.writeFields(tMask, -1L, nonSelf);
                return new EffectSummary(ctx, 0, se, StorageEffect.NONE, ee, false, false, false, false);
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
                int ctx = (ref != null ? EffectAnalyzer.entityRefCtxRead(ref) : StateLoc.CTX_EXECUTOR_MASK)
                        | StateLoc.CTX_POS_MASK | StateLoc.CTX_DIM_MASK;
                if (!Boolean.TRUE.equals(nonPlayer) && (ref == null || EffectAnalyzer.canBePlayer(ref))) {
                    return EffectSummary.callbackCapable(ctx);
                }
                ScoreEffect se = EffectAnalyzer.entityRefScoreEffect(ref);
                EntityEffect ee = EntityEffect.writeFields(
                        ref != null ? EffectAnalyzer.entityRefTypeMask(ref) : -1L,
                        EntityFieldId.EQUIPMENT.bitMask(),
                        ref == null || EffectAnalyzer.isNonSelf(ref));
                return new EffectSummary(ctx, 0, se, StorageEffect.NONE, ee, true, false, false, false);
            })
            .build());

    /** {@code item (replace|modify) block <pos> <slot> ...} — NEVER triggers player advancements! */
    public static final OpDesc ITEM_BLOCK_OP = register(OpDesc.builder("item.block_op", "invokeItemBlockOp")
            .category(OpCategory.ACTION)
            .returnType(ValueType.VOID)
            .argKinds(ArgKind.BOOL, ArgKind.CONST_OBJ)
            .needsState(true).needsLevel(true)
            .materializeCtx(true).countsQuota(true).producesResult(true)
            .effectFn((args, pack) -> {
                Boolean readsEntity = constArg(args, 0, Boolean.class);
                EntityEffect ee = Boolean.TRUE.equals(readsEntity)
                        ? EntityEffect.readFields(-1L, EntityFieldId.EQUIPMENT.bitMask(), true)
                        : EntityEffect.NONE;
                return new EffectSummary(StateLoc.CTX_POS_MASK | StateLoc.CTX_DIM_MASK | StateLoc.CTX_EXECUTOR_MASK, 0,
                        ScoreEffect.NONE, StorageEffect.NONE, ee, true, true, false, false);
            })
            .build());

    /**
     * {@code effect give <targets> <effect> [seconds|infinite] [amplifier] [hideParticles]}
     * Soundness: potential {@code ServerPlayer} targets trigger {@code CriteriaTriggers.EFFECTS_CHANGED} synchronously.
     */
    public static final OpDesc EFFECT_GIVE = register(OpDesc.builder("entity.effect_give", "effectGive")
            .category(OpCategory.ACTION)
            .returnType(ValueType.VOID)
            .argKinds(ArgKind.CONST_OBJ, ArgKind.BOOL, ArgKind.STRING, ArgKind.INT, ArgKind.INT, ArgKind.BOOL)
            .needsState(true).needsLevel(true).needsExecutor(true).needsPos(true).needsMacroContext(true)
            .countsQuota(true).producesResult(true)
            .effectFn((args, pack) -> {
                EntityRef ref = constArg(args, 0, EntityRef.class);
                Boolean nonPlayer = constArg(args, 1, Boolean.class);
                String effectId = constArg(args, 2, String.class);
                int ctx = (ref != null ? EffectAnalyzer.entityRefCtxRead(ref) : StateLoc.CTX_EXECUTOR_MASK)
                        | StateLoc.CTX_EXECUTOR_MASK;
                boolean canKill = effectId != null && (effectId.contains("instant_damage") || effectId.contains("instant_health"));
                if (canKill || (!Boolean.TRUE.equals(nonPlayer) && (ref == null || EffectAnalyzer.canBePlayer(ref)))) {
                    return EffectSummary.callbackCapable(ctx);
                }
                ScoreEffect se = EffectAnalyzer.entityRefScoreEffect(ref);
                EntityEffect ee = EntityEffect.writeFields(
                        ref != null ? EffectAnalyzer.entityRefTypeMask(ref) : -1L,
                        EntityFieldId.ACTIVE_EFFECTS.bitMask(),
                        ref == null || EffectAnalyzer.isNonSelf(ref));
                return new EffectSummary(ctx, 0, se, StorageEffect.NONE, ee, false, false, false, false);
            })
            .build());

    /** {@code effect clear [<targets> [<effect>]]} */
    public static final OpDesc EFFECT_CLEAR = register(OpDesc.builder("entity.effect_clear", "effectClear")
            .category(OpCategory.ACTION)
            .returnType(ValueType.VOID)
            .argKinds(ArgKind.CONST_OBJ, ArgKind.BOOL, ArgKind.STRING)
            .needsState(true).needsLevel(true).needsExecutor(true).needsPos(true).needsMacroContext(true)
            .countsQuota(true).producesResult(true)
            .effectFn((args, pack) -> {
                EntityRef ref = constArg(args, 0, EntityRef.class);
                Boolean nonPlayer = constArg(args, 1, Boolean.class);
                int ctx = ref != null ? EffectAnalyzer.entityRefCtxRead(ref) : StateLoc.CTX_EXECUTOR_MASK;
                if (!Boolean.TRUE.equals(nonPlayer) && (ref == null || EffectAnalyzer.canBePlayer(ref))) {
                    return EffectSummary.callbackCapable(ctx);
                }
                ScoreEffect se = EffectAnalyzer.entityRefScoreEffect(ref);
                EntityEffect ee = EntityEffect.writeFields(
                        ref != null ? EffectAnalyzer.entityRefTypeMask(ref) : -1L,
                        EntityFieldId.ACTIVE_EFFECTS.bitMask(),
                        ref == null || EffectAnalyzer.isNonSelf(ref));
                return new EffectSummary(ctx, 0, se, StorageEffect.NONE, ee, false, false, false, false);
            })
            .build());

    /** {@code attribute <target> <attr> get|base get|base set|base reset|modifier add|modifier remove|modifier value get} */
    public static final OpDesc ATTRIBUTE_OP = register(OpDesc.builder("entity.attribute_op", "attributeOp")
            .category(OpCategory.ACTION)
            .returnType(ValueType.VOID)
            .argKinds(ArgKind.CONST_OBJ, ArgKind.STRING, ArgKind.INT, ArgKind.STRING, ArgKind.DOUBLE)
            .needsState(true).needsLevel(true).needsExecutor(true).needsPos(true).needsMacroContext(true)
            .countsQuota(true).producesResult(true)
            .effectFn((args, pack) -> {
                EntityRef ref = constArg(args, 0, EntityRef.class);
                Integer mode = constArg(args, 2, Integer.class);
                int ctx = ref != null ? EffectAnalyzer.entityRefCtxRead(ref) : StateLoc.CTX_EXECUTOR_MASK;
                ScoreEffect se = EffectAnalyzer.entityRefScoreEffect(ref);
                boolean readOnly = mode != null && (mode == 0 || mode == 1 || mode == 8);
                long tMask = ref != null ? EffectAnalyzer.entityRefTypeMask(ref) : -1L;
                boolean nonSelf = ref == null || EffectAnalyzer.isNonSelf(ref);
                EntityEffect ee = readOnly
                        ? EntityEffect.readFields(tMask, EntityFieldId.ATTRIBUTES.bitMask(), nonSelf)
                        : EntityEffect.writeFields(tMask, EntityFieldId.ATTRIBUTES.bitMask(), nonSelf);
                return new EffectSummary(ctx, 0, se, StorageEffect.NONE, ee, false, false, false, false);
            })
            .build());

    /** {@code schedule function <id|#tag> <time> [append|replace]} — ZERO current-tick side effects! */
    public static final OpDesc SCHEDULE_FUNCTION = register(OpDesc.builder("world.schedule_function", "scheduleFunction")
            .category(OpCategory.ACTION)
            .returnType(ValueType.VOID)
            .argKinds(ArgKind.CONST_OBJ, ArgKind.BOOL, ArgKind.INT, ArgKind.BOOL)
            .needsState(true).needsLevel(true)
            .countsQuota(true).producesResult(true)
            .effect(new EffectSummary(StateLoc.CTX_DIM_MASK, 0, ScoreEffect.NONE, StorageEffect.NONE, EntityEffect.NONE,
                    false, false, false, false))
            .build());

    /** {@code schedule clear <id|#tag>} — ZERO current-tick side effects! */
    public static final OpDesc SCHEDULE_CLEAR = register(OpDesc.builder("world.schedule_clear", "scheduleClear")
            .category(OpCategory.ACTION)
            .returnType(ValueType.VOID)
            .argKinds(ArgKind.CONST_OBJ, ArgKind.BOOL)
            .needsState(true).needsLevel(true)
            .countsQuota(true).producesResult(true)
            .effect(new EffectSummary(StateLoc.CTX_DIM_MASK, 0, ScoreEffect.NONE, StorageEffect.NONE, EntityEffect.NONE,
                    false, false, false, false))
            .build());

    /** {@code setblock <pos> <block> [replace|destroy|keep] [strict]} */
    public static final OpDesc WORLD_SETBLOCK = register(OpDesc.builder("world.setblock", "worldSetBlock")
            .category(OpCategory.ACTION)
            .returnType(ValueType.VOID)
            .argKinds(ArgKind.DOUBLE, ArgKind.DOUBLE, ArgKind.DOUBLE, ArgKind.STRING, ArgKind.INT, ArgKind.BOOL)
            .needsState(true).needsLevel(true)
            .countsQuota(true).producesResult(true)
            .effectFn((args, pack) -> {
                Integer mode = constArg(args, 4, Integer.class);
                boolean isDestroy = mode != null && mode == 1;
                boolean isKeep = mode != null && mode == 2;
                EntityEffect ee = isDestroy ? EntityEffect.spawnType(ITEM_ENTITY_TYPE_MASK) : EntityEffect.NONE;
                return new EffectSummary(StateLoc.CTX_DIM_MASK, 0, ScoreEffect.NONE, StorageEffect.NONE, ee,
                        isKeep || isDestroy, true, false, false);
            })
            .build());

    /** {@code fill <from> <to> <block> [mode] [strict]} */
    public static final OpDesc WORLD_FILL = register(OpDesc.builder("world.fill", "worldFill")
            .category(OpCategory.ACTION)
            .returnType(ValueType.VOID)
            .argKinds(ArgKind.BOOL, ArgKind.BOOL, ArgKind.CONST_OBJ)
            .needsState(true).needsLevel(true)
            .materializeCtx(true).countsQuota(true).producesResult(true)
            .effectFn((args, pack) -> {
                Boolean isDestroy = constArg(args, 0, Boolean.class);
                Boolean readsBlocks = constArg(args, 1, Boolean.class);
                EntityEffect ee = Boolean.TRUE.equals(isDestroy)
                        ? EntityEffect.spawnType(ITEM_ENTITY_TYPE_MASK) : EntityEffect.NONE;
                return new EffectSummary(StateLoc.CTX_POS_MASK | StateLoc.CTX_DIM_MASK, 0,
                        ScoreEffect.NONE, StorageEffect.NONE, ee,
                        Boolean.TRUE.equals(readsBlocks), true, false, false);
            })
            .build());

    /** {@code clone ...} */
    public static final OpDesc WORLD_CLONE = register(OpDesc.builder("world.clone", "worldClone")
            .category(OpCategory.ACTION)
            .returnType(ValueType.VOID)
            .argKinds(ArgKind.CONST_OBJ)
            .needsState(true).needsLevel(true)
            .materializeCtx(true).countsQuota(true).producesResult(true)
            .effect(new EffectSummary(StateLoc.CTX_POS_MASK | StateLoc.CTX_DIM_MASK, 0,
                    ScoreEffect.NONE, StorageEffect.NONE, EntityEffect.NONE, true, true, false, false))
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

    /** Typed {@code summon <entity_type> [<pos> [<nbt>]]} — zero score/storage/block barrier + typed alias mask! */
    public static final OpDesc WORLD_SUMMON = register(OpDesc.builder("world.summon", "worldSummon")
            .category(OpCategory.ACTION)
            .returnType(ValueType.VOID)
            .argKinds(ArgKind.CONST_OBJ, ArgKind.DOUBLE, ArgKind.DOUBLE, ArgKind.DOUBLE, ArgKind.STRING, ArgKind.BOOL)
            .needsState(true).needsLevel(true)
            .countsQuota(true).producesResult(true)
            .effectFn((args, pack) -> {
                ResourceId typeId = constArg(args, 0, ResourceId.class);
                Boolean hasPassengers = constArg(args, 5, Boolean.class);
                EntityEffect ee = (!Boolean.TRUE.equals(hasPassengers) && typeId != null)
                        ? EntityEffect.spawnType(SelectorPlan.typeBit(typeId.toString()))
                        : EntityEffect.SPAWN;
                return new EffectSummary(StateLoc.CTX_DIM_MASK, 0, ScoreEffect.NONE, StorageEffect.NONE, ee,
                        false, false, false, false);
            })
            .build());

    /** {@code advancement revoke <targets> ...} — revoking NEVER triggers reward functions! */
    public static final OpDesc ADVANCEMENT_REVOKE = register(OpDesc.builder("player.advancement_revoke", "advancementRevoke")
            .category(OpCategory.ACTION)
            .returnType(ValueType.VOID)
            .argKinds(ArgKind.CONST_OBJ, ArgKind.INT, ArgKind.STRING, ArgKind.STRING, ArgKind.CONST_OBJ)
            .needsState(true).needsLevel(true).needsExecutor(true).needsPos(true)
            .materializeCtx(true).countsQuota(true).producesResult(true)
            .effectFn((args, pack) -> {
                EntityRef ref = constArg(args, 0, EntityRef.class);
                int ctx = ref != null ? EffectAnalyzer.entityRefCtxRead(ref) : StateLoc.CTX_EXECUTOR_MASK;
                ScoreEffect se = EffectAnalyzer.entityRefScoreEffect(ref);
                EntityEffect ee = EntityEffect.writeFields(PLAYER_TYPE_MASK, 0L,
                        ref == null || EffectAnalyzer.isNonSelf(ref));
                return new EffectSummary(ctx, 0, se, StorageEffect.NONE, ee, false, false, false, false);
            })
            .build());

    /**
     * {@code clear [<targets> [<item> [<maxCount>]]]}
     * Soundness: {@code maxCount == 0} is a pure read-only count (non-barrier!);
     * {@code maxCount != 0} mutates player inventory and fires {@code INVENTORY_CHANGED} via {@code broadcastChanges()}.
     */
    public static final OpDesc PLAYER_CLEAR = register(OpDesc.builder("player.clear_items", "playerClearItems")
            .category(OpCategory.ACTION)
            .returnType(ValueType.VOID)
            .argKinds(ArgKind.CONST_OBJ, ArgKind.STRING, ArgKind.INT)
            .needsState(true).needsLevel(true).needsExecutor(true).needsPos(true)
            .countsQuota(true).producesResult(true)
            .effectFn((args, pack) -> {
                EntityRef ref = constArg(args, 0, EntityRef.class);
                Integer maxCount = constArg(args, 2, Integer.class);
                int ctx = ref != null ? EffectAnalyzer.entityRefCtxRead(ref) : StateLoc.CTX_EXECUTOR_MASK;
                if (maxCount != null && maxCount == 0) {
                    ScoreEffect se = EffectAnalyzer.entityRefScoreEffect(ref);
                    EntityEffect ee = EntityEffect.readFields(PLAYER_TYPE_MASK,
                            EntityFieldId.EQUIPMENT.bitMask(), ref == null || EffectAnalyzer.isNonSelf(ref));
                    return new EffectSummary(ctx, 0, se, StorageEffect.NONE, ee, false, false, false, false);
                }
                return EffectSummary.callbackCapable(ctx);
            })
            .build());

    /** {@code give <targets> <item> [<count>]} — calls {@code broadcastChanges()} &rarr; {@code INVENTORY_CHANGED}. */
    public static final OpDesc PLAYER_GIVE = register(OpDesc.builder("player.give_item", "playerGiveItem")
            .category(OpCategory.ACTION)
            .returnType(ValueType.VOID)
            .argKinds(ArgKind.CONST_OBJ, ArgKind.STRING, ArgKind.INT)
            .needsState(true).needsLevel(true).needsExecutor(true).needsPos(true)
            .countsQuota(true).producesResult(true)
            .effectFn((args, pack) -> {
                EntityRef ref = constArg(args, 0, EntityRef.class);
                int ctx = ref != null ? EffectAnalyzer.entityRefCtxRead(ref) : StateLoc.CTX_EXECUTOR_MASK;
                return EffectSummary.callbackCapable(ctx);
            })
            .build());

    /** {@code damage <target> <amount> [<type>] [at <pos> | by <entity> [from <cause>]]} — callback-capable! */
    public static final OpDesc ENTITY_DAMAGE = register(OpDesc.builder("entity.damage", "entityDamage")
            .category(OpCategory.ACTION)
            .returnType(ValueType.VOID)
            .argKinds(ArgKind.CONST_OBJ, ArgKind.FLOAT, ArgKind.STRING, ArgKind.BOOL, ArgKind.CONST_OBJ)
            .needsState(true).needsLevel(true).needsExecutor(true).needsPos(true).needsMacroContext(true)
            .materializeCtx(true).countsQuota(true).producesResult(true)
            .effectFn((args, pack) -> {
                EntityRef ref = constArg(args, 0, EntityRef.class);
                int ctx = (ref != null ? EffectAnalyzer.entityRefCtxRead(ref) : StateLoc.CTX_EXECUTOR_MASK)
                        | StateLoc.CTX_POS_MASK | StateLoc.CTX_DIM_MASK;
                return EffectSummary.callbackCapable(ctx);
            })
            .build());

    /** {@code xp / experience (add|set|query) <targets> [<amount>] [points|levels]} */
    public static final OpDesc PLAYER_XP = register(OpDesc.builder("player.xp", "playerXp")
            .category(OpCategory.ACTION)
            .returnType(ValueType.VOID)
            .argKinds(ArgKind.CONST_OBJ, ArgKind.INT, ArgKind.INT)
            .needsState(true).needsLevel(true).needsExecutor(true).needsPos(true).needsMacroContext(true)
            .countsQuota(true).producesResult(true)
            .effectFn((args, pack) -> {
                EntityRef ref = constArg(args, 0, EntityRef.class);
                Integer mode = constArg(args, 1, Integer.class);
                int ctx = ref != null ? EffectAnalyzer.entityRefCtxRead(ref) : StateLoc.CTX_EXECUTOR_MASK;
                boolean isQuery = mode != null && mode >= 4;
                ScoreEffect se = EffectAnalyzer.entityRefScoreEffect(ref);
                boolean nonSelf = ref == null || EffectAnalyzer.isNonSelf(ref);
                EntityEffect ee = isQuery
                        ? EntityEffect.readFields(PLAYER_TYPE_MASK, EntityFieldId.XP.bitMask(), nonSelf)
                        : EntityEffect.writeFields(PLAYER_TYPE_MASK, EntityFieldId.XP.bitMask(), nonSelf);
                return new EffectSummary(ctx, 0, se, StorageEffect.NONE, ee, false, false, false, false);
            })
            .build());

    /** {@code gamemode <mode> [<targets>]} */
    public static final OpDesc PLAYER_GAMEMODE = register(OpDesc.builder("player.gamemode", "playerGameMode")
            .category(OpCategory.ACTION)
            .returnType(ValueType.VOID)
            .argKinds(ArgKind.CONST_OBJ, ArgKind.INT)
            .needsState(true).needsLevel(true).needsExecutor(true).needsPos(true)
            .countsQuota(true).producesResult(true)
            .effectFn((args, pack) -> {
                EntityRef ref = constArg(args, 0, EntityRef.class);
                int ctx = ref != null ? EffectAnalyzer.entityRefCtxRead(ref) : StateLoc.CTX_EXECUTOR_MASK;
                ScoreEffect se = EffectAnalyzer.entityRefScoreEffect(ref);
                EntityEffect ee = EntityEffect.writeFields(PLAYER_TYPE_MASK,
                        EntityFieldId.GAMEMODE.bitMask(), ref == null || EffectAnalyzer.isNonSelf(ref));
                return new EffectSummary(ctx, 0, se, StorageEffect.NONE, ee, false, false, false, false);
            })
            .build());

    /**
     * {@code ride <target> (mount <vehicle> | dismount)}
     * Soundness: {@code dismount} and non-player {@code mount} are non-barrier;
     * potential {@code ServerPlayer} {@code mount} triggers {@code START_RIDING_TRIGGER}.
     */
    public static final OpDesc ENTITY_RIDE = register(OpDesc.builder("entity.ride", "entityRide")
            .category(OpCategory.ACTION)
            .returnType(ValueType.VOID)
            .argKinds(ArgKind.CONST_OBJ, ArgKind.BOOL, ArgKind.BOOL, ArgKind.CONST_OBJ)
            .needsState(true).needsLevel(true).needsExecutor(true).needsPos(true).needsMacroContext(true)
            .countsQuota(true).producesResult(true)
            .effectFn((args, pack) -> {
                EntityRef target = constArg(args, 0, EntityRef.class);
                Boolean nonPlayer = constArg(args, 1, Boolean.class);
                Boolean isMount = constArg(args, 2, Boolean.class);
                EntityRef veh = Boolean.TRUE.equals(isMount) ? constArg(args, 3, EntityRef.class) : null;
                int ctx = (target != null ? EffectAnalyzer.entityRefCtxRead(target) : StateLoc.CTX_EXECUTOR_MASK)
                        | (veh != null ? EffectAnalyzer.entityRefCtxRead(veh) : 0);
                if (Boolean.TRUE.equals(isMount) && !Boolean.TRUE.equals(nonPlayer)
                        && (target == null || EffectAnalyzer.canBePlayer(target))) {
                    return EffectSummary.callbackCapable(ctx);
                }
                ScoreEffect se = EffectAnalyzer.entityRefScoreEffect(target)
                        .merge(veh != null ? EffectAnalyzer.entityRefScoreEffect(veh) : ScoreEffect.NONE);
                // Both mount and dismount mutate BOTH the rider and the vehicle's passenger list (non-self entity)!
                EntityEffect ee = EntityEffect.writeFields(-1L, EntityFieldId.PASSENGERS.bitMask(), true);
                return new EffectSummary(ctx, 0, se, StorageEffect.NONE, ee, false, false, false, false);
            })
            .build());

    /** {@code bossbar (get|set|add|remove|list) ...} — pure HUD state, ZERO score/storage/entity/block barrier! */
    public static final OpDesc WORLD_BOSSBAR = register(OpDesc.builder("world.bossbar", "worldBossbar")
            .category(OpCategory.ACTION)
            .returnType(ValueType.VOID)
            .argKinds(ArgKind.INT, ArgKind.CONST_OBJ, ArgKind.INT, ArgKind.CONST_OBJ)
            .needsState(true).needsLevel(true)
            .materializeCtx(true).countsQuota(true).producesResult(true)
            .effect(new EffectSummary(StateLoc.CTX_POS_MASK | StateLoc.CTX_DIM_MASK | StateLoc.CTX_EXECUTOR_MASK, 0,
                    ScoreEffect.NONE, StorageEffect.NONE, EntityEffect.NONE, false, false, false, false))
            .build());

    /** {@code team (join|leave|empty|add|remove|modify) ...} */
    public static final OpDesc SCORE_TEAM = register(OpDesc.builder("score.team", "scoreTeam")
            .category(OpCategory.ACTION)
            .returnType(ValueType.VOID)
            .argKinds(ArgKind.INT, ArgKind.STRING, ArgKind.CONST_OBJ, ArgKind.CONST_OBJ)
            .needsState(true).needsLevel(true).needsExecutor(true).needsPos(true)
            .materializeCtx(true).countsQuota(true).producesResult(true)
            .effectFn((args, pack) -> {
                ScoreHolder holder = constArg(args, 2, ScoreHolder.class);
                int ctx = (holder != null ? EffectAnalyzer.scoreHolderCtxRead(holder) : 0)
                        | StateLoc.CTX_EXECUTOR_MASK | StateLoc.CTX_POS_MASK | StateLoc.CTX_DIM_MASK;
                ScoreEffect se = holder instanceof ScoreHolder.Selected sel
                        ? EffectAnalyzer.selectorReadEffect(sel.selector()).scores() : ScoreEffect.NONE;
                EntityEffect ee = EntityEffect.writeFields(-1L, EntityFieldId.TEAM.bitMask(), true);
                if (holder != null) ee = ee.merge(EffectAnalyzer.scoreHolderEntityEffect(holder));
                return new EffectSummary(ctx, 0, se, StorageEffect.NONE, ee, false, false, false, false);
            })
            .build());

    /** {@code enchant <targets> <enchantment> [<level>]} — pure equipment write, NEVER calls broadcastChanges! */
    public static final OpDesc ENTITY_ENCHANT = register(OpDesc.builder("entity.enchant", "entityEnchant")
            .category(OpCategory.ACTION)
            .returnType(ValueType.VOID)
            .argKinds(ArgKind.CONST_OBJ, ArgKind.STRING, ArgKind.INT)
            .needsState(true).needsLevel(true).needsExecutor(true).needsPos(true)
            .countsQuota(true).producesResult(true)
            .effectFn((args, pack) -> {
                EntityRef ref = constArg(args, 0, EntityRef.class);
                int ctx = ref != null ? EffectAnalyzer.entityRefCtxRead(ref) : StateLoc.CTX_EXECUTOR_MASK;
                ScoreEffect se = EffectAnalyzer.entityRefScoreEffect(ref);
                EntityEffect ee = EntityEffect.writeFields(
                        ref != null ? EffectAnalyzer.entityRefTypeMask(ref) : -1L,
                        EntityFieldId.EQUIPMENT.bitMask(),
                        ref == null || EffectAnalyzer.isNonSelf(ref));
                return new EffectSummary(ctx, 0, se, StorageEffect.NONE, ee, false, false, false, false);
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
            .countsQuota(false).queryCost(25)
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
            .effect(new EffectSummary(0, 0, ScoreEffect.NONE, StorageEffect.NONE, EntityEffect.NONE,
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

    /** Location biome check ({@code biomes} list/id/#tag) with Vanilla {@code isLoaded} guard. */
    public static final OpDesc PRED_BIOME_MATCHES = register(OpDesc.builder("pred.biome_matches", "predBiomeMatches")
            .category(OpCategory.QUERY)
            .returnType(ValueType.BOOL)
            .argKinds(ArgKind.DOUBLE, ArgKind.DOUBLE, ArgKind.DOUBLE, ArgKind.CONST_OBJ)
            .needsLevel(true).countsQuota(false).queryCost(18)
            .effect(new EffectSummary(StateLoc.CTX_DIM_MASK, 0, ScoreEffect.NONE, StorageEffect.NONE, EntityEffect.NONE,
                    true, false, false, false))
            .build());

    /** Location block-set check (list of block IDs / {@code #tags} + optional exact state props) using 16^3 chunk cache. */
    public static final OpDesc PRED_BLOCK_MATCHES = register(OpDesc.builder("pred.block_matches", "predBlockMatches")
            .category(OpCategory.QUERY)
            .returnType(ValueType.BOOL)
            .argKinds(ArgKind.DOUBLE, ArgKind.DOUBLE, ArgKind.DOUBLE, ArgKind.CONST_OBJ)
            .needsState(true).needsLevel(true).countsQuota(false).queryCost(15)
            .effect(new EffectSummary(StateLoc.CTX_DIM_MASK, 0, ScoreEffect.NONE, StorageEffect.NONE, EntityEffect.NONE,
                    true, false, false, false))
            .build());

    /** Location max local raw brightness ({@code 0..15}, or {@code -1} if unloaded) for {@code LightPredicate}. */
    public static final OpDesc PRED_LIGHT_LEVEL = register(OpDesc.builder("pred.light_level", "predLightLevel")
            .category(OpCategory.QUERY)
            .returnType(ValueType.INT)
            .argKinds(ArgKind.DOUBLE, ArgKind.DOUBLE, ArgKind.DOUBLE)
            .needsLevel(true).countsQuota(false).queryCost(12)
            .effect(new EffectSummary(StateLoc.CTX_DIM_MASK, 0, ScoreEffect.NONE, StorageEffect.NONE, EntityEffect.NONE,
                    true, false, false, false))
            .build());

    /** Location sky visibility ({@code level.canSeeSky(pos)}) for {@code LocationPredicate.can_see_sky}. */
    public static final OpDesc PRED_CAN_SEE_SKY = register(OpDesc.builder("pred.can_see_sky", "predCanSeeSky")
            .category(OpCategory.QUERY)
            .returnType(ValueType.BOOL)
            .argKinds(ArgKind.DOUBLE, ArgKind.DOUBLE, ArgKind.DOUBLE)
            .needsLevel(true).countsQuota(false).queryCost(10)
            .effect(new EffectSummary(StateLoc.CTX_DIM_MASK, 0, ScoreEffect.NONE, StorageEffect.NONE, EntityEffect.NONE,
                    true, false, false, false))
            .build());

    /** Location smokey campfire check ({@code isLoaded && CampfireBlock.isSmokeyPos == expected}). */
    public static final OpDesc PRED_IS_SMOKEY = register(OpDesc.builder("pred.is_smokey", "predIsSmokey")
            .category(OpCategory.QUERY)
            .returnType(ValueType.BOOL)
            .argKinds(ArgKind.DOUBLE, ArgKind.DOUBLE, ArgKind.DOUBLE, ArgKind.BOOL)
            .needsLevel(true).countsQuota(false).queryCost(15)
            .effect(new EffectSummary(StateLoc.CTX_DIM_MASK, 0, ScoreEffect.NONE, StorageEffect.NONE, EntityEffect.NONE,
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
                    EntityEffect.readFields(-1L, -1L, false), false, false, false, false))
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
                    EntityEffect.readFields(-1L, 0L, false), false, false, false, false))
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
        if (expr instanceof Expr.Query q) {
            if (q.desc().isImpureRng()) return true;
            for (Expr a : q.args()) {
                if (containsImpureRng(a)) return true;
            }
            return false;
        }
        if (expr instanceof Expr.Unary u) return containsImpureRng(u.operand());
        if (expr instanceof Expr.Binary b) return containsImpureRng(b.lhs()) || containsImpureRng(b.rhs());
        if (expr instanceof Expr.InRange ir) return containsImpureRng(ir.value());
        if (expr instanceof Expr.LocalDir ld) {
            return containsImpureRng(ld.yaw()) || containsImpureRng(ld.pitch())
                    || containsImpureRng(ld.lx()) || containsImpureRng(ld.ly()) || containsImpureRng(ld.lz());
        }
        if (expr instanceof Expr.Vec3 v) {
            return containsImpureRng(v.x()) || containsImpureRng(v.y()) || containsImpureRng(v.z());
        }
        return false;
    }

    // ---- 10. Execution Dimension & Local-Coordinate Anchor Queries (Codex P0 #17 & #18) ----

    /**
     * Dimension coordinate scale factor for {@code execute in <targetDim>}
     * ({@code DimensionType.getTeleportationScale(fromDimType, toDimType)}).
     * {@code args = [fromDim (STRING), toDim (STRING)] -> DOUBLE}.
     */
    public static final OpDesc DIM_COORD_SCALE = register(OpDesc.builder("query.dim_coord_scale", "dimensionCoordScale")
            .category(OpCategory.PURE_FUNC)
            .returnType(ValueType.DOUBLE)
            .argKinds(ArgKind.STRING, ArgKind.STRING)
            .needsLevel(true).countsQuota(false).queryCost(2)
            .effect(EffectSummary.PURE)
            .build());

    /**
     * Returns the target entity's current dimension ID string (e.g. {@code "minecraft:overworld"})
     * for {@code execute at <target>}.
     * {@code args = [Entity (ENTITY)] -> STRING}.
     */
    public static final OpDesc ENTITY_DIMENSION_ID = register(OpDesc.builder("query.entity_dim", "entityDimensionId")
            .category(OpCategory.QUERY)
            .returnType(ValueType.STRING)
            .argKinds(ArgKind.ENTITY)
            .needsLevel(true).countsQuota(false).queryCost(1)
            .effect(new EffectSummary(StateLoc.CTX_DIM_MASK, 0, ScoreEffect.NONE, StorageEffect.NONE,
                    EntityEffect.readFields(-1L, EntityFieldId.ALL_POS_MASK, false), false, false, false, false))
            .build());

    /**
     * Returns the Y anchor offset for local coordinates ({@code ^lx ^ly ^lz}):
     * {@code anchorBit == EYES && executor != null ? executor.getEyeHeight() : 0.0}.
     * {@code args = [anchorBit (INT)] -> DOUBLE} with {@code needsExecutor = true}.
     */
    public static final OpDesc ANCHOR_EYE_OFFSET = register(OpDesc.builder("query.anchor_eye_offset", "entityEyeHeight")
            .category(OpCategory.PURE_FUNC)
            .returnType(ValueType.DOUBLE)
            .argKinds(ArgKind.INT)
            .needsExecutor(true).countsQuota(false).queryCost(1)
            .effect(new EffectSummary(StateLoc.CTX_EXECUTOR_MASK, 0, ScoreEffect.NONE, StorageEffect.NONE,
                    EntityEffect.NONE, false, false, false, false))
            .build());
}
