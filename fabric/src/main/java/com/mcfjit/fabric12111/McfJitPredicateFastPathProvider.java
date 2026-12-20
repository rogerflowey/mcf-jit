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
import com.mcfjit.ir.parser.PredicateLowerer;
import com.mcfjit.jit.abi.JitExecState;
import com.mcfjit.jit.codegen.HiddenClassLoader;
import com.mcfjit.jit.codegen.PredicateBytecodeCompiler;
import com.mcfjit.runtime.BoundedReadCache;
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
import net.minecraft.world.level.storage.loot.parameters.LootContextParams;
import net.minecraft.world.level.storage.loot.predicates.LootItemCondition;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;

import java.lang.invoke.MethodHandle;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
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
 *       {@link JsonPredicateLowerer} ({@link PredicateLowerer.ContextMode#LOOT_CONTEXT}).</li>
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
    }

    private static final ThreadLocal<ThreadSlot> TL_STATE = ThreadLocal.withInitial(ThreadSlot::new);

    private enum SlotState {
        COLD,
        COMPILED,
        UNSUPPORTED
    }

    /** Identity-equality key so conditions without structural equals/hashCode cache safely in O(1). */
    private static final class IdentityKey {
        final LootItemCondition ref;
        final int hash;

        IdentityKey(LootItemCondition ref) {
            this.ref = ref;
            this.hash = System.identityHashCode(ref);
        }

        @Override
        public int hashCode() {
            return hash;
        }

        @Override
        public boolean equals(Object o) {
            return (o instanceof IdentityKey other) && this.ref == other.ref;
        }
    }

    private static final class ConditionSlot {
        volatile SlotState state = SlotState.COLD;
        final AtomicInteger hits = new AtomicInteger(0);
        volatile HiddenClassLoader.LoadedClass loadedClass;
        volatile boolean needsOriginForNative;
        volatile boolean usesThisEntity;
    }

    @Nullable
    private final ServerJitManager owner;
    private final PredicateBytecodeCompiler compiler;
    private final BoundedReadCache<IdentityKey, ConditionSlot> cache = new BoundedReadCache<>(MAX_CACHE_ENTRIES);

    private volatile boolean enabled = true;
    private volatile int hotThreshold = DEFAULT_HOT_THRESHOLD;

    private final AtomicLong compiledCount = new AtomicLong(0);
    private final AtomicLong unsupportedCount = new AtomicLong(0);
    private final AtomicLong fastPathHits = new AtomicLong(0);
    private final AtomicLong reloadClearCount = new AtomicLong(0);

    public McfJitPredicateFastPathProvider() {
        this(null, new PredicateBytecodeCompiler(ServerJitManager.ABI));
    }

    public McfJitPredicateFastPathProvider(@Nullable ServerJitManager owner) {
        this(owner, new PredicateBytecodeCompiler(ServerJitManager.ABI));
    }

    public McfJitPredicateFastPathProvider(@Nullable ServerJitManager owner, PredicateBytecodeCompiler compiler) {
        this.owner = owner;
        this.compiler = compiler;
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
        ConditionSlot slot = cache.computeIfAbsent(new IdentityKey(condition), k -> new ConditionSlot());
        slot.needsOriginForNative = false;
        slot.usesThisEntity = false;
        slot.loadedClass = loaded;
        slot.state = SlotState.COMPILED;
    }

    /** Clears all cached compiled hidden classes and unsupported markers (called on {@code /reload}, deopt, and stop). */
    public void clearCaches() {
        cache.clear();
        TL_STATE.remove();
        reloadClearCount.incrementAndGet();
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
        IdentityKey key = new IdentityKey(condition);
        ConditionSlot slot = cache.computeIfAbsent(key, k -> new ConditionSlot());
        if (slot == null) {
            return null;
        }

        SlotState st = slot.state;
        if (st == SlotState.UNSUPPORTED) {
            return null;
        }
        if (st == SlotState.COMPILED) {
            return invokeCompiled(slot, context);
        }

        int count = slot.hits.incrementAndGet();
        if (count < hotThreshold) {
            return null;
        }
        if (count == hotThreshold) {
            promoteCondition(condition, context, slot);
            if (slot.state == SlotState.COMPILED) {
                return invokeCompiled(slot, context);
            }
        }
        return null;
    }

    @Nullable
    private Boolean invokeCompiled(ConditionSlot slot, LootContext context) {
        HiddenClassLoader.LoadedClass loaded = slot.loadedClass;
        if (loaded == null) return null;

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
        ThreadSlot tlSlot = TL_STATE.get();
        JitExecState execState = tlSlot.state;
        Object prevLootContext = execState.lootContext;
        Object prevRuntimeHost = execState.runtimeHost;
        tlSlot.depth++;
        execState.lootContext = context;
        execState.runtimeHost = owner;
        try {
            MethodHandle mh = loaded.entryHandle();
            boolean result = (boolean) mh.invoke(execState, level, thisEntity, ox, oy, oz);
            fastPathHits.incrementAndGet();
            return result ? Boolean.TRUE : Boolean.FALSE;
        } catch (VirtualMachineError vme) {
            throw vme;
        } catch (Throwable t) {
            slot.state = SlotState.UNSUPPORTED;
            slot.loadedClass = null;
            unsupportedCount.incrementAndGet();
            return null;
        } finally {
            tlSlot.depth--;
            if (tlSlot.depth <= 0) {
                tlSlot.depth = 0;
                execState.scrub();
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

            HolderGetter.Provider resolverProvider = context.getResolver();
            ServerJitManager mgr = owner != null
                    ? owner
                    : (level != null ? ServerJitManager.get(level.getServer()) : null);
            Function<ResourceId, JsonPredicateLowerer.ResolvedPredicate> refResolver =
                    id -> resolveRefPredicate(id, mgr, resolverProvider, ops);
            Map<String, ObjectiveKind> objKinds = (mgr != null) ? mgr.snapshotObjectiveKindsPublic() : Map.of();
            Mc121ArgUnpacker unpacker = new Mc121ArgUnpacker(ops);

            JsonPredicateLowerer.Options opts = new JsonPredicateLowerer.Options(
                    refResolver, objKinds, PredicateLowerer.ContextMode.LOOT_CONTEXT, unpacker::decodeResidualPredicate);
            PredicateLowerer.LowerResult lr = JsonPredicateLowerer.DEFAULT.lower(encodedJson, condition, null, opts);

            // Promote when fully native OR mixed partial-native (at least 1 native leaf short-circuiting residual leaves),
            // AND require every residual leaf to be compile-time pre-decoded (FrontendOps.PRED_RESIDUAL_COND) with zero
            // undecoded JSON/ref/native-RNG fallback leaves!
            if ((!lr.fullyNative() && lr.nativeLeafCount() == 0)
                    || !hasOnlyNativeOrDecodedResidualLeaves(lr.expr())) {
                markUnsupported(slot);
                return;
            }

            HiddenClassLoader.LoadedClass loaded =
                    compiler.compileAndLoad("spi_" + condition.getClass().getSimpleName(), lr.expr());
            slot.needsOriginForNative = exprNeedsOriginNatively(lr.expr());
            slot.usesThisEntity = lr.usesThisEntity();
            slot.loadedClass = loaded;
            slot.state = SlotState.COMPILED;
            compiledCount.incrementAndGet();
        } catch (VirtualMachineError vme) {
            throw vme;
        } catch (Throwable t) {
            markUnsupported(slot);
        }
    }

    private void markUnsupported(ConditionSlot slot) {
        slot.loadedClass = null;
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
            DataResult<JsonElement> res = LootItemCondition.DIRECT_CODEC.encodeStart(ops, condition);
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
            @Nullable HolderGetter.Provider resolverProvider,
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
            ResourceKey<LootItemCondition> key = ResourceKey.create(Registries.PREDICATE, mcId);
            //? if >=1.21.2 {
            Optional<Holder.Reference<LootItemCondition>> opt = resolverProvider.get(key);
            //? } else {
            //Optional<Holder.Reference<LootItemCondition>> opt = resolverProvider.get(Registries.PREDICATE, key);
            //? }
            if (opt.isEmpty()) return null;
            LootItemCondition cond = opt.get().value();
            JsonElement json = encodeConditionToJsonElement(cond, ops);
            return json != null ? JsonPredicateLowerer.ResolvedPredicate.of(json, cond) : null;
        } catch (RuntimeException ex) {
            return null;
        }
    }
}
