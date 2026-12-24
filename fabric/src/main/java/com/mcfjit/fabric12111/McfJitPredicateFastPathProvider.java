package com.mcfjit.fabric12111;

import com.google.gson.JsonElement;
import com.mcfjit.frontend.FrontendOps;
import com.mcfjit.frontend.predicate.JsonPredicateLowerer;
import com.mcfjit.ir.model.Expr;
import com.mcfjit.ir.model.ObjectiveKind;
import com.mcfjit.ir.model.OpDesc;
import com.mcfjit.ir.model.OpRegistry;
import com.mcfjit.ir.model.ResourceId;
import com.mcfjit.ir.model.StateLoc;
import com.mcfjit.ir.model.PredicateSpecs;
import com.mcfjit.jit.abi.JitExecState;
import com.mcfjit.jit.codegen.HiddenClassLoader;
import com.mcfjit.jit.codegen.PredicateBytecodeCompiler;
import com.mcfjit.runtime.BoundedIdentityCache;
import com.mcfjit.turbo.api.PredicateFastPathSpi;
import com.mojang.serialization.DataResult;
import com.mojang.serialization.DynamicOps;
import com.mojang.serialization.JsonOps;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderGetter;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.RegistryOps;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.storage.loot.LootContext;
//? if <1.20.5 {
//import net.minecraft.world.level.storage.loot.LootDataResolver;
//import net.minecraft.world.level.storage.loot.LootDataType;
//? }
import net.minecraft.world.level.storage.loot.parameters.LootContextParams;
import net.minecraft.world.level.storage.loot.predicates.LootItemCondition;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;

import java.lang.invoke.MethodHandle;
import java.lang.ref.WeakReference;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicIntegerArray;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;

/**
 * Server-scoped ADR-8 {@link PredicateFastPathSpi} provider registered by {@code :fabric} into
 * standalone {@code :datapack-turbo-common}:
 * <ul>
 *   <li><b>Zero static leakage across singleplayer worlds (ADR-7)</b>: each {@link MinecraftServer}
 *       owns its own {@link McfJitPredicateFastPathProvider} inside {@link ServerJitManager} with
 *       per-server {@code enabled} flag and bounded {@link BoundedReadCache}.</li>
 *   <li><b>Unified Gson-native lowering (ADR-8)</b>: encodes {@link LootItemCondition} once via
 *       {@link LootItemCondition#DIRECT_CODEC} directly to {@link JsonElement} and lowers via
 *       {@link JsonPredicateLowerer} ({@link PredicateSpecs.ContextMode#LOOT_CONTEXT}).</li>
 *   <li><b>Mixed partial-native compilation with {@link LootContext} passthrough</b>: residual
 *       sub-predicates (such as {@code random_chance} or non-{@code this} entity targets) are
 *       pre-decoded ONCE at compile time into live {@link LootItemCondition} objects embedded in
 *       {@code ConstantDynamic} and evaluated directly via
 *       {@link PredicateRuntimeBridge#evalDecodedPredicate} using {@code execState.lootContext},
 *       preserving custom seeded RNG and all loot parameters bit-for-bit!</li>
 * </ul>
 */
public final class McfJitPredicateFastPathProvider implements PredicateFastPathSpi.CompiledEvaluator {

    public static final int DEFAULT_HOT_THRESHOLD = 16;
    private static final int MAX_CACHE_ENTRIES = 4096;

    // 2-row Count-Min admission sketch (2 * 4096 = 8192 ints = 32 KB) filtering 1-shot cold predicates
    private static final int ADMISSION_ROW_SIZE = 4096;
    private static final int ADMISSION_SHIFT = 20; // 32 - log2(4096)
    private static final int ADMISSION_SKETCH_LEN = ADMISSION_ROW_SIZE * 2;
    private static final int ADMISSION_MAX_COUNT = 1_000_000;
    private static final int HASH_MUL_1 = 0x9E3779B9;
    private static final int HASH_MUL_2 = 0x85EBCA6B;

    /**
     * Stateless global SPI dispatcher registered once at mod init; routes EVERY evaluation to the
     * target {@link MinecraftServer}'s own server-scoped {@link McfJitPredicateFastPathProvider}
     * (zero cross-server state or singleplayer leakage!).
     */
    public static final PredicateFastPathSpi.CompiledEvaluator SPI_DISPATCHER = (condition, context) -> {
        if (condition == null || context == null) return null;
        ServerLevel level = context.getLevel();
        if (level == null) return null;
        MinecraftServer server = level.getServer();
        if (server == null) return null;
        ServerJitManager mgr = ServerJitManager.get(server);
        if (mgr == null || !mgr.isEnabled()) return null;
        return mgr.predicateFastPath().tryEvaluate(condition, context);
    };

    private static final class ThreadSlot {
        final JitExecState state = new JitExecState();
        int depth;
        int lastBlockCacheTick = Integer.MIN_VALUE;
        long lastClearEpoch = Long.MIN_VALUE;
        long lastChunkUnloadEpoch = Long.MIN_VALUE;
        WeakReference<McfJitPredicateFastPathProvider> lastProviderRef;
    }

    private static final ThreadLocal<ThreadSlot> TL_STATE = ThreadLocal.withInitial(ThreadSlot::new);

    private enum SlotState {
        COLD,
        COMPILED,
        UNSUPPORTED
    }

    private static final class ConditionSlot {
        volatile SlotState state = SlotState.COLD;
        final AtomicBoolean compileClaimed = new AtomicBoolean(false);
        volatile HiddenClassLoader.LoadedClass loadedClass;
        volatile MethodHandle exactHandle;
        volatile boolean needsOriginForNative;
        volatile boolean usesThisEntity;

        boolean claimCompilation() {
            return compileClaimed.compareAndSet(false, true);
        }
    }

    @Nullable
    private final ServerJitManager owner;
    private final PredicateBytecodeCompiler compiler;
    private final BoundedIdentityCache<LootItemCondition, ConditionSlot> cache;
    private final Set<WeakReference<ThreadSlot>> touchedThreadSlots = ConcurrentHashMap.newKeySet();
    private final AtomicIntegerArray admissionSketch = new AtomicIntegerArray(ADMISSION_SKETCH_LEN);
    private final AtomicInteger coldMissCounter = new AtomicInteger(0);

    private volatile boolean enabled = true;
    private volatile int hotThreshold = DEFAULT_HOT_THRESHOLD;

    private final AtomicLong compiledCount = new AtomicLong(0);
    private final AtomicLong unsupportedCount = new AtomicLong(0);
    private final AtomicLong fastPathHits = new AtomicLong(0);
    private final AtomicLong reloadClearCount = new AtomicLong(0);

    public McfJitPredicateFastPathProvider() {
        this(null, new PredicateBytecodeCompiler(ServerJitManager.ABI), MAX_CACHE_ENTRIES);
    }

    public McfJitPredicateFastPathProvider(@Nullable ServerJitManager owner) {
        this(owner, new PredicateBytecodeCompiler(ServerJitManager.ABI), MAX_CACHE_ENTRIES);
    }

    public McfJitPredicateFastPathProvider(@Nullable ServerJitManager owner, PredicateBytecodeCompiler compiler) {
        this(owner, compiler, MAX_CACHE_ENTRIES);
    }

    McfJitPredicateFastPathProvider(
            @Nullable ServerJitManager owner, PredicateBytecodeCompiler compiler, int maxCacheEntries
    ) {
        this.owner = owner;
        this.compiler = compiler;
        this.cache = new BoundedIdentityCache<>(maxCacheEntries);
    }

    public boolean isEnabled() { return enabled; }
    public void setEnabled(boolean enabled) { this.enabled = enabled; }
    public int hotThreshold() { return hotThreshold; }
    public void setHotThreshold(int threshold) { this.hotThreshold = Math.max(1, threshold); }
    public long compiledCount() { return compiledCount.get(); }
    public long unsupportedCount() { return unsupportedCount.get(); }
    public long fastPathHits() { return fastPathHits.get(); }
    public long reloadClearCount() { return reloadClearCount.get(); }
    public int cacheSize() { return cache.size(); }

    /** Package-private test hook for installing a prebuilt compiled predicate handle. */
    void installCompiledForTest(LootItemCondition condition, HiddenClassLoader.LoadedClass loaded) {
        ConditionSlot slot = cache.computeIfAbsent(condition, k -> new ConditionSlot());
        slot.needsOriginForNative = false;
        slot.usesThisEntity = false;
        slot.loadedClass = loaded;
        slot.exactHandle = loaded != null ? loaded.entryHandle().asType(PredicateRuntimeBridge.EXACT_PREDICATE_TYPE) : null;
        slot.compileClaimed.set(true);
        slot.state = SlotState.COMPILED;
    }

    /** Clears all cached compiled hidden classes, admission counters, and thread-local block caches. */
    public void clearCaches() {
        cache.clear();
        clearAdmissionSketch();
        for (WeakReference<ThreadSlot> ref : touchedThreadSlots) {
            ThreadSlot ts = ref.get();
            if (ts != null && ts.depth <= 0) {
                ts.state.invalidateBlockCache();
                ts.lastProviderRef = null;
            }
        }
        touchedThreadSlots.clear();
        ThreadSlot ts = TL_STATE.get();
        if (ts != null) {
            ts.state.scrub();
            ts.lastProviderRef = null;
        }
        TL_STATE.remove();
        reloadClearCount.incrementAndGet();
    }

    private void clearAdmissionSketch() {
        for (int i = 0; i < ADMISSION_SKETCH_LEN; i++) {
            admissionSketch.set(i, 0);
        }
        coldMissCounter.set(0);
    }

    private int recordColdHitAndEstimate(LootItemCondition condition, int threshold) {
        int h = System.identityHashCode(condition);
        int b1 = (h * HASH_MUL_1) >>> ADMISSION_SHIFT;
        int b2 = ADMISSION_ROW_SIZE + (((h ^ (h >>> 16)) * HASH_MUL_2) >>> ADMISSION_SHIFT);
        int c1 = incrementCapped(b1);
        int c2 = incrementCapped(b2);
        int halveInterval = Math.max(8192, threshold * 512);
        int misses = coldMissCounter.incrementAndGet();
        if (misses >= halveInterval && coldMissCounter.compareAndSet(misses, 0)) {
            for (int i = 0; i < ADMISSION_SKETCH_LEN; i++) {
                int cur = admissionSketch.get(i);
                if (cur > 0) {
                    admissionSketch.compareAndSet(i, cur, cur >>> 1);
                }
            }
        }
        return Math.min(c1, c2);
    }

    private int incrementCapped(int idx) {
        int prev = admissionSketch.get(idx);
        if (prev >= ADMISSION_MAX_COUNT) {
            return prev;
        }
        return admissionSketch.incrementAndGet(idx);
    }

    @Override
    @Nullable
    public Boolean tryEvaluate(LootItemCondition condition, LootContext context) {
        if (!enabled || condition == null || context == null) {
            return null;
        }
        if (owner != null && !owner.isEnabled()) {
            return null;
        }
        // Zero-allocation lock-free pointer-identity lookup (lazy-promotes previous-gen hot hits)
        ConditionSlot slot = cache.getPromoting(condition);
        if (slot != null) {
            SlotState st = slot.state;
            if (st == SlotState.COMPILED) {
                return invokeCompiled(slot, context);
            }
            return null;
        }

        // Cold admission filter: 1-shot loot/advancement conditions stay strictly out of cache!
        int threshold = this.hotThreshold;
        if (threshold > 1 && recordColdHitAndEstimate(condition, threshold) < threshold) {
            return null;
        }

        ConditionSlot admitted = cache.computeIfAbsent(condition, k -> new ConditionSlot());
        if (admitted == null) {
            return null;
        }
        SlotState st = admitted.state;
        if (st == SlotState.COMPILED) {
            return invokeCompiled(admitted, context);
        }
        if (st == SlotState.COLD && admitted.claimCompilation()) {
            promoteCondition(condition, context, admitted);
            if (admitted.state == SlotState.COMPILED) {
                return invokeCompiled(admitted, context);
            }
        }
        return null;
    }

    @Nullable
    private Boolean invokeCompiled(ConditionSlot slot, LootContext context) {
        MethodHandle mh = slot.exactHandle;
        if (mh == null) return null;

        // Strictly conservative: if ANY native leaf reads ORIGIN and LootContext lacks ORIGIN, fall back!
        // Residual leaves (PRED_RESIDUAL_COND) consume state.lootContext directly and do NOT require ORIGIN here.
        double ox = 0.0, oy = 0.0, oz = 0.0;
        if (slot.needsOriginForNative) {
            //? if >=1.21.2 {
            Vec3 origin = context.getOptionalParameter(LootContextParams.ORIGIN);
            //? } else {
            //Vec3 origin = context.getParamOrNull(LootContextParams.ORIGIN);
            //? }
            if (origin == null) {
                return null;
            }
            ox = origin.x;
            oy = origin.y;
            oz = origin.z;
        }
        //? if >=1.21.2 {
        Entity thisEntity = slot.usesThisEntity ? context.getOptionalParameter(LootContextParams.THIS_ENTITY) : null;
        //? } else {
        //Entity thisEntity = slot.usesThisEntity ? context.getParamOrNull(LootContextParams.THIS_ENTITY) : null;
        //? }
        ServerLevel level = context.getLevel();
        if (level == null) {
            return null;
        }
        MinecraftServer srv = level.getServer();
        int tick = (srv != null) ? srv.getTickCount() : Integer.MIN_VALUE;
        long clearEpoch = this.reloadClearCount.get();
        long chunkUnloadEpoch = BlockRuntimeOps.chunkUnloadEpoch();
        Thread srvThread = srv != null ? srv.getRunningThread() : null;
        boolean onNonServerThread = (srv == null) || (srvThread != null && srvThread != Thread.currentThread());

        ThreadSlot tlSlot = TL_STATE.get();
        JitExecState execState = tlSlot.state;
        McfJitPredicateFastPathProvider prevProv =
                tlSlot.lastProviderRef != null ? tlSlot.lastProviderRef.get() : null;
        if (onNonServerThread || tlSlot.depth > 0
                || prevProv != this
                || tlSlot.lastClearEpoch != clearEpoch
                || tlSlot.lastChunkUnloadEpoch != chunkUnloadEpoch
                || tlSlot.lastBlockCacheTick != tick
                || execState.cachedChunkLevel != level) {
            execState.invalidateBlockCache();
            if (!onNonServerThread) {
                if (prevProv != this) {
                    tlSlot.lastProviderRef = new WeakReference<>(this);
                    touchedThreadSlots.add(new WeakReference<>(tlSlot));
                }
                tlSlot.lastClearEpoch = clearEpoch;
                tlSlot.lastChunkUnloadEpoch = chunkUnloadEpoch;
                tlSlot.lastBlockCacheTick = tick;
            }
        }

        Object prevLootContext = execState.lootContext;
        Object prevRuntimeHost = execState.runtimeHost;
        tlSlot.depth++;
        execState.lootContext = context;
        execState.runtimeHost = owner;
        try {
            boolean result = (boolean) mh.invokeExact(execState, level, thisEntity, ox, oy, oz);
            fastPathHits.incrementAndGet();
            return result ? Boolean.TRUE : Boolean.FALSE;
        } catch (VirtualMachineError vme) {
            throw vme;
        } catch (Throwable t) {
            slot.state = SlotState.UNSUPPORTED;
            slot.loadedClass = null;
            slot.exactHandle = null;
            unsupportedCount.incrementAndGet();
            return null;
        } finally {
            tlSlot.depth--;
            if (tlSlot.depth <= 0) {
                tlSlot.depth = 0;
                if (!onNonServerThread) {
                    execState.scrubPredicateKeepingBlockCache();
                } else {
                    // P1-39: Non-server threads MUST NEVER retain ServerLevel/MinecraftServer/provider refs!
                    execState.scrub();
                    tlSlot.lastProviderRef = null;
                    TL_STATE.remove();
                }
            } else {
                execState.lootContext = prevLootContext;
                execState.runtimeHost = prevRuntimeHost;
                execState.invalidateBlockCache();
            }
        }
    }

    private void promoteCondition(LootItemCondition condition, LootContext context, ConditionSlot slot) {
        try {
            ServerLevel level = context.getLevel();
            DynamicOps<JsonElement> ops = (level != null && level.registryAccess() != null)
                    ? RegistryOps.create(JsonOps.INSTANCE, level.registryAccess())
                    : JsonOps.INSTANCE;

            JsonElement encodedJson = encodeConditionToJsonElement(condition, ops);
            if (encodedJson == null) {
                markUnsupported(slot);
                return;
            }

            //? if >=1.20.5 {
            HolderGetter.Provider resolverProvider = context.getResolver();
            //? } else {
            //LootDataResolver resolverProvider = context.getResolver();
            //? }
            ServerJitManager mgr = owner != null
                    ? owner
                    : (level != null ? ServerJitManager.get(level.getServer()) : null);
            Function<ResourceId, JsonPredicateLowerer.ResolvedPredicate> refResolver =
                    id -> resolveRefPredicate(id, mgr, resolverProvider, ops);
            Map<String, ObjectiveKind> objKinds = (mgr != null) ? mgr.snapshotObjectiveKindsPublic() : Map.of();
            Mc121ArgUnpacker unpacker = new Mc121ArgUnpacker(ops);

            JsonPredicateLowerer.Options opts = new JsonPredicateLowerer.Options(
                    refResolver, objKinds, PredicateSpecs.ContextMode.LOOT_CONTEXT, unpacker::decodeResidualPredicate);
            PredicateSpecs.LowerResult lr = JsonPredicateLowerer.DEFAULT.lower(encodedJson, condition, null, opts);

            // Promote when fully native OR mixed partial-native (at least 1 native leaf short-circuiting residual leaves),
            // AND require every residual leaf to be compile-time pre-decoded (FrontendOps.PRED_RESIDUAL_COND) with zero
            // undecoded JSON/ref/native-RNG fallback leaves!
            if ((!lr.fullyNative() && lr.nativeLeafCount() == 0)
                    || !hasOnlyNativeOrDecodedResidualLeaves(lr.expr())) {
                markUnsupported(slot);
                return;
            }

            ServerRuntimeCaches caches = mgr != null ? mgr.caches() : ServerRuntimeCaches.forLevel(level);
            HiddenClassLoader.LoadedClass loaded = compiler.compileAndLoad(
                    "spi_" + condition.getClass().getSimpleName(), lr.expr(), null,
                    entry -> PredicateRuntimeBridge.linkPredicateConstPoolEntry(caches, entry));
            slot.needsOriginForNative = exprNeedsOriginNatively(lr.expr());
            slot.usesThisEntity = lr.usesThisEntity();
            slot.loadedClass = loaded;
            slot.exactHandle = loaded.entryHandle().asType(PredicateRuntimeBridge.EXACT_PREDICATE_TYPE);
            slot.state = SlotState.COMPILED;
            compiledCount.incrementAndGet();
        } catch (VirtualMachineError vme) {
            throw vme;
        } catch (AssertionError ae) {
            if (owner != null) {
                owner.recordVerifyFailure("predicate:" + condition.getClass().getSimpleName(), ae);
            }
            markUnsupported(slot);
            if (HiddenClassLoader.isGlobalVerifyFailFast()) throw ae;
        } catch (Throwable t) {
            markUnsupported(slot);
        }
    }

    private void markUnsupported(ConditionSlot slot) {
        slot.loadedClass = null;
        slot.exactHandle = null;
        slot.state = SlotState.UNSUPPORTED;
        unsupportedCount.incrementAndGet();
    }

    /**
     * Returns {@code true} iff every query leaf in {@code expr} is either a native predicate op
     * or a compile-time pre-decoded {@link FrontendOps#PRED_RESIDUAL_COND} carrying a live
     * {@link LootItemCondition} (zero undecoded JSON/ref fallback leaves, zero native RNG op).
     */
    static boolean hasOnlyNativeOrDecodedResidualLeaves(@Nullable Expr expr) {
        if (expr == null) return false;
        return switch (expr) {
            case Expr.Const ignored -> true;
            case Expr.Load ignored -> true;
            case Expr.HasState ignored -> true;
            case Expr.MacroArg ignored -> true;
            case Expr.Unary u -> hasOnlyNativeOrDecodedResidualLeaves(u.operand());
            case Expr.Binary b -> hasOnlyNativeOrDecodedResidualLeaves(b.lhs())
                    && hasOnlyNativeOrDecodedResidualLeaves(b.rhs());
            case Expr.InRange ir -> hasOnlyNativeOrDecodedResidualLeaves(ir.value());
            case Expr.Vec3 v -> hasOnlyNativeOrDecodedResidualLeaves(v.x())
                    && hasOnlyNativeOrDecodedResidualLeaves(v.y())
                    && hasOnlyNativeOrDecodedResidualLeaves(v.z());
            case Expr.Query q -> {
                OpDesc desc = q.desc();
                if (desc == OpRegistry.PREDICATE_EVAL_INLINE
                        || desc == OpRegistry.PREDICATE_EVAL_REF
                        || desc == OpRegistry.PREDICATE_EVAL
                        || desc == OpRegistry.PRED_RANDOM_CHANCE) {
                    yield false;
                }
                if (desc == FrontendOps.PRED_RESIDUAL_COND) {
                    yield q.args().size() == 1
                            && q.args().get(0) instanceof Expr.Const con
                            && con.value() instanceof LootItemCondition;
                }
                for (Expr arg : q.args()) {
                    if (!hasOnlyNativeOrDecodedResidualLeaves(arg)) yield false;
                }
                yield true;
            }
            default -> false;
        };
    }

    /**
     * Returns {@code true} iff any NATIVE IR node in {@code expr} actually consumes {@code (ox, oy, oz)}.
     * Residual leaves ({@link FrontendOps#PRED_RESIDUAL_COND}, {@link OpRegistry#PREDICATE_EVAL_REF},
     * {@link OpRegistry#PREDICATE_EVAL_INLINE}) evaluate directly via {@code state.lootContext} and
     * do NOT require {@code LootContextParams.ORIGIN} to be pre-extracted.
     */
    static boolean exprNeedsOriginNatively(@Nullable Expr expr) {
        if (expr == null) return false;
        if (expr instanceof Expr.Load ld && ld.loc() instanceof StateLoc.Ctx ctx) {
            return ctx.slot() == StateLoc.CtxSlot.X
                    || ctx.slot() == StateLoc.CtxSlot.Y
                    || ctx.slot() == StateLoc.CtxSlot.Z;
        }
        if (expr instanceof Expr.Query q) {
            OpDesc desc = q.desc();
            if (desc == FrontendOps.PRED_RESIDUAL_COND
                    || desc == OpRegistry.PREDICATE_EVAL_REF
                    || desc == OpRegistry.PREDICATE_EVAL_INLINE) {
                return false;
            }
            if (desc.needsPos()) {
                return true;
            }
            for (Expr arg : q.args()) {
                if (exprNeedsOriginNatively(arg)) return true;
            }
            return false;
        }
        if (expr instanceof Expr.Unary u) {
            return exprNeedsOriginNatively(u.operand());
        }
        if (expr instanceof Expr.Binary b) {
            return exprNeedsOriginNatively(b.lhs()) || exprNeedsOriginNatively(b.rhs());
        }
        if (expr instanceof Expr.InRange ir) {
            return exprNeedsOriginNatively(ir.value());
        }
        if (expr instanceof Expr.Vec3 v) {
            return exprNeedsOriginNatively(v.x())
                    || exprNeedsOriginNatively(v.y())
                    || exprNeedsOriginNatively(v.z());
        }
        return false;
    }

    @Nullable
    static JsonElement encodeConditionToJsonElement(LootItemCondition condition, DynamicOps<JsonElement> ops) {
        try {
            DataResult<JsonElement> res = PredicateRuntimeBridge.conditionCodec().encodeStart(ops, condition);
            return res.result().orElse(null);
        } catch (RuntimeException ex) {
            return null;
        }
    }

    /** Backwards-compatible helper for tests. */
    @Nullable
    static String encodeConditionToJson(LootItemCondition condition, DynamicOps<JsonElement> ops) {
        JsonElement el = encodeConditionToJsonElement(condition, ops);
        return el != null ? el.toString() : null;
    }

    @Nullable
    private static JsonPredicateLowerer.ResolvedPredicate resolveRefPredicate(
            ResourceId predId,
            @Nullable ServerJitManager mgr,
            //? if >=1.20.5 {
            @Nullable HolderGetter.Provider resolverProvider,
            //? } else {
            //@Nullable LootDataResolver resolverProvider,
            //? }
            DynamicOps<JsonElement> ops
    ) {
        if (mgr != null) {
            JsonPredicateLowerer.ResolvedPredicate cached = mgr.resolvePredicate(predId);
            if (cached != null) return cached;
        }
        if (resolverProvider == null) return null;
        try {
            var mcId = McIds.tryBuild(predId.namespace(), predId.path());
            if (mcId == null) return null;
            //? if >=1.21.2 {
            ResourceKey<LootItemCondition> key = ResourceKey.create(Registries.PREDICATE, mcId);
            Optional<Holder.Reference<LootItemCondition>> opt = resolverProvider.get(key);
            if (opt.isEmpty()) return null;
            LootItemCondition cond = opt.get().value();
            //? } else if >=1.20.5 {
            //ResourceKey<LootItemCondition> key = ResourceKey.create(Registries.PREDICATE, mcId);
            //Optional<Holder.Reference<LootItemCondition>> opt = resolverProvider.get(Registries.PREDICATE, key);
            //if (opt.isEmpty()) return null;
            //LootItemCondition cond = opt.get().value();
            //? } else {
            //LootItemCondition cond = resolverProvider.getElement(LootDataType.PREDICATE, mcId);
            //if (cond == null) return null;
            //? }
            JsonElement json = encodeConditionToJsonElement(cond, ops);
            return json != null ? JsonPredicateLowerer.ResolvedPredicate.of(json, cond) : null;
        } catch (RuntimeException ex) {
            return null;
        }
    }
}
