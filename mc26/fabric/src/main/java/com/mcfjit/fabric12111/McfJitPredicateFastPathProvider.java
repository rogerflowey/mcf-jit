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
import net.minecraft.resources.Identifier;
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
 * Unified server-scoped ADR-8 {@link PredicateFastPathSpi} provider registered by {@code :fabric}
 * into standalone {@code :datapack-turbo} (keeping {@code :datapack-turbo} strictly ZERO-JIT!).
 * <p>
 * Architecture invariants:
 * <ul>
 *   <li><b>Zero static leakage across singleplayer worlds (ADR-7, Lead F)</b>:
 *       {@link #SPI_DISPATCHER} is completely stateless and routes every evaluation strictly to the
 *       target {@link MinecraftServer}'s own {@link ServerJitManager#predicateFastPathProvider()}
 *       (returning {@code null} when no live manager is attached).</li>
 *   <li><b>Zero JSON-string round-trip (ADR-8)</b>: encodes {@code LootItemCondition} directly
 *       to Gson {@link JsonElement} via {@code DIRECT_CODEC} and lowers with
 *       {@link JsonPredicateLowerer}.</li>
 *   <li><b>Mixed partial-native compilation with RNG safety (ADR-8)</b>: promotes both pure-native
 *       predicates and mixed partial-native composites by pre-decoding residual leaves once at
 *       compile time and passing {@link LootContext} through {@link JitExecState#lootContext},
 *       preserving custom seeded {@code LootContext.getRandom()} and non-{@code this} params!</li>
 * </ul>
 */
public final class McfJitPredicateFastPathProvider implements PredicateFastPathSpi.CompiledEvaluator {

    public static final int DEFAULT_HOT_THRESHOLD = 16;
    private static final int MAX_CACHE_ENTRIES = 4096;

    /**
     * Stateless global SPI dispatcher registered once at mod init; routes EVERY evaluation strictly
     * to the target {@link MinecraftServer}'s own server-scoped {@link McfJitPredicateFastPathProvider}
     * (zero cross-server state or singleplayer leakage!).
     */
    public static final PredicateFastPathSpi.CompiledEvaluator SPI_DISPATCHER = (condition, context) -> {
        if (condition == null || context == null) return null;
        ServerLevel level = context.getLevel();
        if (level == null) return null;
        MinecraftServer server = level.getServer();
        if (server == null) return null;
        ServerJitManager mgr = ServerJitManager.getIfPresent(server);
        if (mgr == null || !mgr.isEnabled()) return null;
        return mgr.predicateFastPathProvider().tryEvaluate(condition, context);
    };

    private static final class PredicateThreadState {
        final JitExecState execState = new JitExecState();
        int depth;
    }

    private static final ThreadLocal<PredicateThreadState> TL_STATE =
            ThreadLocal.withInitial(PredicateThreadState::new);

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
        volatile boolean usesOrigin;
        volatile boolean usesThisEntity;
    }

    @Nullable
    private final ServerJitManager ownerManager;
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

    ServerJitManager ownerManager() {
        return ownerManager;
    }

    McfJitPredicateFastPathProvider(@Nullable ServerJitManager ownerManager) {
        this(ownerManager, new PredicateBytecodeCompiler(ServerJitManager.ABI));
    }

    public McfJitPredicateFastPathProvider(PredicateBytecodeCompiler compiler) {
        this(null, compiler);
    }

    private McfJitPredicateFastPathProvider(
            @Nullable ServerJitManager ownerManager, PredicateBytecodeCompiler compiler
    ) {
        this.ownerManager = ownerManager;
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
        slot.usesOrigin = false;
        slot.usesThisEntity = false;
        slot.loadedClass = loaded;
        slot.state = SlotState.COMPILED;
    }

    /** Clears all cached compiled hidden classes and unsupported markers (called on {@code /reload}, deopt, &amp; stop). */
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
        ServerJitManager mgr = this.ownerManager;
        if (mgr != null && !mgr.isEnabled()) {
            return null;
        }
        IdentityKey key = new IdentityKey(condition);
        ConditionSlot slot = cache.get(key);
        if (slot == null) {
            slot = cache.computeIfAbsent(key, k -> new ConditionSlot());
        }
        if (slot == null) {
            return null;
        }

        SlotState st = slot.state;
        if (st == SlotState.UNSUPPORTED) {
            return null;
        }
        if (st == SlotState.COMPILED) {
            return invokeCompiled(slot, context, mgr);
        }

        int count = slot.hits.incrementAndGet();
        if (count < hotThreshold) {
            return null;
        }
        if (count == hotThreshold) {
            promoteCondition(condition, context, slot, mgr);
            if (slot.state == SlotState.COMPILED) {
                return invokeCompiled(slot, context, mgr);
            }
        }
        return null;
    }

    @Nullable
    private Boolean invokeCompiled(
            ConditionSlot slot, LootContext context, @Nullable ServerJitManager mgr
    ) {
        HiddenClassLoader.LoadedClass loaded = slot.loadedClass;
        if (loaded == null) return null;

        // Strictly conservative: if native leaves read ORIGIN and LootContext lacks ORIGIN, fall back to Vanilla!
        double ox = 0.0, oy = 0.0, oz = 0.0;
        if (slot.usesOrigin) {
            //? if >=26.3 {
            Vec3 origin = context.getOptional(LootContextParams.ORIGIN);
            //? } else {
            //Vec3 origin = context.getOptionalParameter(LootContextParams.ORIGIN);
            //? }
            if (origin == null) {
                return null;
            }
            ox = origin.x;
            oy = origin.y;
            oz = origin.z;
        }
        //? if >=26.3 {
        Entity thisEntity = slot.usesThisEntity ? context.getOptional(LootContextParams.THIS_ENTITY) : null;
        //? } else {
        //Entity thisEntity = slot.usesThisEntity ? context.getOptionalParameter(LootContextParams.THIS_ENTITY) : null;
        //? }
        ServerLevel level = context.getLevel();
        if (level == null) {
            return null;
        }
        PredicateThreadState tls = TL_STATE.get();
        JitExecState execState = tls.execState;
        Object prevLootContext = execState.lootContext;
        Object prevRuntimeHost = execState.runtimeHost;
        tls.depth++;
        execState.lootContext = context;
        execState.runtimeHost = mgr;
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
            tls.depth--;
            if (tls.depth <= 0) {
                tls.depth = 0;
                execState.scrub();
            } else {
                execState.lootContext = prevLootContext;
                execState.runtimeHost = prevRuntimeHost;
                execState.invalidateBlockCache();
            }
        }
    }

    private void promoteCondition(
            LootItemCondition condition,
            LootContext context,
            ConditionSlot slot,
            @Nullable ServerJitManager mgr
    ) {
        try {
            ServerLevel level = context.getLevel();
            DynamicOps<JsonElement> ops = (level != null && level.registryAccess() != null)
                    ? RegistryOps.create(JsonOps.INSTANCE, level.registryAccess())
                    : JsonOps.INSTANCE;

            JsonElement encoded = encodeConditionToJsonElement(condition, ops);
            if (encoded == null) {
                markUnsupported(slot);
                return;
            }

            HolderGetter.Provider resolverProvider = context.getResolver();
            ServerJitManager effectiveMgr = mgr != null
                    ? mgr
                    : (level != null ? ServerJitManager.getIfPresent(level.getServer()) : null);
            Function<ResourceId, JsonPredicateLowerer.ResolvedPredicate> refResolver =
                    rid -> resolveRefElement(rid, effectiveMgr, resolverProvider, ops);
            Map<String, ObjectiveKind> objKinds = (effectiveMgr != null) ? effectiveMgr.snapshotObjectiveKindsPublic() : Map.of();

            JsonPredicateLowerer.Options opts = new JsonPredicateLowerer.Options(
                    refResolver,
                    objKinds,
                    PredicateLowerer.ContextMode.LOOT_CONTEXT,
                    el -> decodeConditionFromJsonElement(el, ops));

            PredicateLowerer.LowerResult lr = JsonPredicateLowerer.DEFAULT.lower(encoded, condition, null, opts);

            // ADR-8 promotion gate:
            // - Require at least one native leaf (or constant pure-native folding); never wrap 100%-residual trees.
            // - Require every residual leaf to be compile-time pre-decoded (FrontendOps.PRED_RESIDUAL_COND) so
            //   runtime evaluation passes LootContext directly into cond.test(ctx) with ZERO JSON re-parse
            //   and preserves custom seeded LootContext.getRandom() and non-"this" entity params!
            if ((lr.nativeLeafCount() <= 0 && !lr.fullyNative())
                    || !hasOnlyNativeOrDecodedResidualLeaves(lr.expr())) {
                markUnsupported(slot);
                return;
            }

            HiddenClassLoader.LoadedClass loaded = compiler.compileAndLoad(
                    "spi_" + condition.getClass().getSimpleName(), lr.expr());
            slot.usesOrigin = nativeExprRequiresOrigin(lr.expr());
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
     * Checks whether any NATIVE predicate query in {@code expr} requires {@link LootContextParams#ORIGIN}.
     * Pre-decoded residual leaves evaluate directly against {@code state.lootContext} and therefore
     * do not force {@code ORIGIN} extraction.
     */
    static boolean nativeExprRequiresOrigin(@Nullable Expr expr) {
        if (expr == null) return false;
        return switch (expr) {
            case Expr.Load ld -> ld.loc() instanceof StateLoc.Ctx ctx
                    && (ctx.slot() == StateLoc.CtxSlot.X
                    || ctx.slot() == StateLoc.CtxSlot.Y
                    || ctx.slot() == StateLoc.CtxSlot.Z);
            case Expr.Vec3 v -> nativeExprRequiresOrigin(v.x())
                    || nativeExprRequiresOrigin(v.y())
                    || nativeExprRequiresOrigin(v.z());
            case Expr.Unary u -> nativeExprRequiresOrigin(u.operand());
            case Expr.Binary b -> nativeExprRequiresOrigin(b.lhs()) || nativeExprRequiresOrigin(b.rhs());
            case Expr.InRange ir -> nativeExprRequiresOrigin(ir.value());
            case Expr.Query q -> {
                OpDesc desc = q.desc();
                if (desc == FrontendOps.PRED_RESIDUAL_COND
                        || desc == OpRegistry.PREDICATE_EVAL_REF
                        || desc == OpRegistry.PREDICATE_EVAL_INLINE) {
                    yield false;
                }
                if (desc.needsPos()) {
                    yield true;
                }
                for (Expr arg : q.args()) {
                    if (nativeExprRequiresOrigin(arg)) yield true;
                }
                yield false;
            }
            default -> false;
        };
    }

    /** Encodes a MC 26.x {@link LootItemCondition} directly to a Gson {@link JsonElement}. */
    @Nullable
    static JsonElement encodeConditionToJsonElement(LootItemCondition condition, DynamicOps<JsonElement> ops) {
        try {
            DataResult<JsonElement> res = LootItemCondition.DIRECT_CODEC.encodeStart(ops, condition);
            return res.result().orElse(null);
        } catch (RuntimeException ex) {
            return null;
        }
    }

    /** Decodes a residual Gson {@link JsonElement} once at compile time into a live {@link LootItemCondition}. */
    @Nullable
    static LootItemCondition decodeConditionFromJsonElement(JsonElement el, DynamicOps<JsonElement> ops) {
        try {
            DataResult<LootItemCondition> res = LootItemCondition.DIRECT_CODEC.parse(ops, el);
            return res.result().orElse(null);
        } catch (RuntimeException ex) {
            return null;
        }
    }

    /** String convenience wrapper retained for existing unit tests. */
    @Nullable
    static String encodeConditionToJson(LootItemCondition condition, DynamicOps<JsonElement> ops) {
        JsonElement el = encodeConditionToJsonElement(condition, ops);
        return el == null ? null : el.toString();
    }

    @Nullable
    private static JsonPredicateLowerer.ResolvedPredicate resolveRefElement(
            ResourceId rid,
            @Nullable ServerJitManager mgr,
            @Nullable HolderGetter.Provider resolverProvider,
            DynamicOps<JsonElement> ops
    ) {
        if (mgr != null) {
            JsonPredicateLowerer.ResolvedPredicate cached = mgr.resolvePredicateElement(rid);
            if (cached != null) return cached;
        }
        if (resolverProvider == null || rid == null) return null;
        try {
            Identifier mcId = Identifier.tryBuild(rid.namespace(), rid.path());
            if (mcId == null) return null;
            ResourceKey<LootItemCondition> key = ResourceKey.create(Registries.PREDICATE, mcId);
            Optional<Holder.Reference<LootItemCondition>> opt = resolverProvider.get(key);
            if (opt.isEmpty()) return null;
            LootItemCondition cond = opt.get().value();
            JsonElement el = encodeConditionToJsonElement(cond, ops);
            return JsonPredicateLowerer.ResolvedPredicate.of(el, cond);
        } catch (RuntimeException ex) {
            return null;
        }
    }
}
