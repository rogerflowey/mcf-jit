package com.mcfjit.fabric12111;

import com.google.gson.JsonElement;
import com.mcfjit.fabric12111.mixin.AccessorMacroFunction;
import com.mcfjit.frontend.FrontendOps;
import com.mcfjit.frontend.McArgUnpacker;
import com.mcfjit.frontend.lift.BrigadierToIrLifter;
import com.mcfjit.frontend.packrat.BrigadierIncrementalMacroEngine;
import com.mcfjit.jit.macro.AbstractTier4MacroController;
import com.mcfjit.jit.macro.FusedMacroGuardCompiler;
import com.mcfjit.frontend.packrat.fusion.FusedMacroInvoker;
import com.mcfjit.frontend.packrat.fusion.FusedMacroRuntimeHelper;
import com.mcfjit.jit.macro.IrPhase2Compiler;
import com.mcfjit.jit.macro.Tier4FusedMacroFunction;
import com.mcfjit.jit.macro.Tier4FusedMacroLine;
import com.mcfjit.frontend.predicate.JsonPredicateLowerer;
import com.mcfjit.ir.model.*;
import com.mcfjit.jit.abi.BridgeDomain;
import com.mcfjit.jit.abi.JitExecState;
import com.mcfjit.jit.abi.PlainCallSlot;
import com.mcfjit.jit.abi.RuntimeAbiSpec;
import com.mcfjit.jit.codegen.CallSiteResolver;
import com.mcfjit.jit.codegen.FusedMacroPrologueSpec;
import com.mcfjit.jit.codegen.HiddenClassLoader;
import com.mcfjit.jit.codegen.McfBytecodeCompiler;
import com.mcfjit.runtime.BoundedReadCache;
import com.mcfjit.runtime.CompilationListener;
import com.mcfjit.runtime.ExecOutcome;
import com.mcfjit.runtime.LazyFunctionProvider;
import com.mcfjit.runtime.RuntimeConfig;
import com.mcfjit.runtime.TieredCallSiteRuntime;
import com.mojang.brigadier.StringReader;
import com.mojang.serialization.JsonOps;
import net.minecraft.commands.CommandResultCallback;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.arguments.EntityAnchorArgument;
import net.minecraft.commands.execution.ExecutionContext;
import net.minecraft.commands.execution.Frame;
import net.minecraft.commands.functions.CommandFunction;
import net.minecraft.commands.functions.MacroFunction;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderGetter;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.*;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.RegistryOps;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.ServerFunctionLibrary;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.profiling.Profiler;
import net.minecraft.util.profiling.ProfilerFiller;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.gamerules.GameRules;
import net.minecraft.world.level.storage.loot.predicates.LootItemCondition;
import net.minecraft.world.phys.Vec2;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.scores.Objective;
import net.minecraft.world.scores.criteria.ObjectiveCriteria;
import org.jetbrains.annotations.Nullable;
import org.objectweb.asm.Type;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MutableCallSite;
import java.lang.reflect.Field;
import java.util.*;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/**
 * Server-scoped MC 26.x JIT manager backed by `:mcf-jit-runtime`'s {@link TieredCallSiteRuntime}
 * and `:mcf-brigadier-frontend`'s {@link Mc26FunctionLifter} / {@link Mc26ArgUnpacker}
 * (ADR-1, ADR-2, ADR-3, ADR-4, ADR-7, ADR-8).
 * <p>
 * Key invariants:
 * <ul>
 *   <li><b>Server-scoped lifecycle</b>: attached directly to {@link MinecraftServer} via
 *       {@link JitServerAccess} (zero static {@code ACTIVE_INSTANCE} singleplayer leaks) and
 *       strictly closed on {@code SERVER_STOPPED}.</li>
 *   <li><b>Unified runtime engine</b>: all slot management, {@link java.lang.invoke.SwitchPoint}
 *       invalidation, async drainable queue, and runtime assumption deoptimization live inside
 *       {@link TieredCallSiteRuntime}.</li>
 *   <li><b>Multi-owner domain-partitioned ABI</b>: {@link #ABI} routes every bridge call directly
 *       to the 7 specialized domain bridge classes in {@link #DOMAIN_CLASSES}.</li>
 *   <li><b>Zero unbounded caches</b>: all per-generation and global caches use {@link BoundedReadCache}.</li>
 * </ul>
 */
public final class ServerJitManager implements CallSiteResolver, AutoCloseable {

    public static final Logger LOGGER = LoggerFactory.getLogger("mcf-jit");

    /** Invocations before a function promotes from Vanilla Tier-0 to JIT Tier-1 bytecode. */
    public static final int T1_THRESHOLD = RuntimeConfig.DEFAULT_TIER1_THRESHOLD;

    /**
     * Functions larger than this op/entry threshold (or any function invoking sub-functions, which adds
     * {@link Mc26FunctionLifter#CLOSURE_CALL_COST_PENALTY}) compile asynchronously on the daemon compiler thread.
     */
    public static final int DEFAULT_ASYNC_COMPILE_OP_THRESHOLD = 16;

    /** Maximum static call-graph closure lifted lazily per compilation unit. */
    private static final int CLOSURE_MAX_FNS = 192;

    /** Multi-owner domain bridge class registry (ADR-4). */
    public static final Map<BridgeDomain, Class<?>> DOMAIN_CLASSES;

    /** Multi-owner MC 26.x {@link RuntimeAbiSpec} verified reflectively against {@link #DOMAIN_CLASSES}. */
    public static final RuntimeAbiSpec ABI;
    private static final MethodHandle MH_DIRECT_TIER4_MONO;
    private static final MethodHandle MH_DIRECT_TIER4_BI;

    static {
        FrontendOps.ensureRegistered();
        EnumMap<BridgeDomain, Class<?>> domains = new EnumMap<>(BridgeDomain.class);
        domains.put(BridgeDomain.SCORE, ScoreRuntimeOps.class);
        domains.put(BridgeDomain.SELECTOR, SelectorRuntimeOps.class);
        domains.put(BridgeDomain.ENTITY, EntityRuntimeOps.class);
        domains.put(BridgeDomain.BLOCK, BlockRuntimeOps.class);
        domains.put(BridgeDomain.NBT, NbtRuntimeOps.class);
        domains.put(BridgeDomain.COMMAND, CommandDispatchRuntimeOps.class);
        domains.put(BridgeDomain.PREDICATE, PredicateRuntimeBridge.class);
        DOMAIN_CLASSES = Collections.unmodifiableMap(domains);

        ABI = new RuntimeAbiSpec(
                Type.getInternalName(CommandDispatchRuntimeOps.class),
                Type.getInternalName(JitExecState.class),
                Type.getInternalName(ServerLevel.class),
                Type.getInternalName(Entity.class),
                Type.getInternalName(Tag.class),
                ServerLevel.class,
                Entity.class
        ).withDomainOwnerClasses(DOMAIN_CLASSES);
        try {
            MethodHandles.Lookup lookup = MethodHandles.lookup();
            MH_DIRECT_TIER4_MONO = lookup.findVirtual(DirectTier4Mono.class, "invoke", ABI.macroMethodType());
            MH_DIRECT_TIER4_BI = lookup.findVirtual(DirectTier4Bi.class, "invoke", ABI.macroMethodType());
        } catch (ReflectiveOperationException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    /**
     * Ultra-compact monomorphic direct callsite target for a stabilized single-shape whole-function
     * Tier-4 macro ({@code @TrustedFinal} record fields enable C2 constant-folding of {@code invoker}).
     */
    private record DirectTier4Mono(
            ServerJitManager mgr,
            ResourceId fnId,
            Tier4FusedMacroFunction<Object> fnTier4,
            Object expectedPermKey,
            @Nullable CommandSourceStack expectedPermCss,
            @Nullable Object expectedParseSource,
            FusedMacroInvoker<Object> invoker,
            MethodHandle fallback
    ) {
        void invoke(
                JitExecState state, ServerLevel level, Entity executor,
                double x, double y, double z, float yaw, float pitch, int ctxFlags, Object[] macroArgs
        ) throws Throwable {
            if (macroArgs != null && state != null && state.spillDepth == 0) {
                Object permSrcObj = (state.cachedEffectivePermSource != null && state.cachedPermBaseRef == state.baseSource)
                        ? state.cachedEffectivePermSource
                        : mgr.resolveDirectPermSource(state);
                if (state.cachedEffectivePermKey == expectedPermKey
                        || Objects.equals(state.cachedEffectivePermKey, expectedPermKey)) {
                    Object parseSrc = (permSrcObj != null && permSrcObj == expectedPermCss)
                            ? expectedParseSource
                            : (permSrcObj instanceof CommandSourceStack css ? mgr.cachedParseContext(css) : null);
                    if (parseSrc != null) {
                        try {
                            if (invoker.tryExecute(
                                    parseSrc, expectedPermKey, macroArgs, null,
                                    state, level, executor, x, y, z, yaw, pitch, ctxFlags)) {
                                fnTier4.recordDirectHit();
                                mgr.packratTier4Hits.increment();
                                return;
                            }
                        } catch (VirtualMachineError vme) {
                            throw vme;
                        } catch (Throwable t) {
                            mgr.handleDirectTier4Exception(fnId, state, t);
                            return;
                        }
                    }
                }
            }
            fallback.invokeExact(state, level, executor, x, y, z, yaw, pitch, ctxFlags, macroArgs);
        }
    }

    /**
     * Ultra-compact bimorphic direct callsite target for a stabilized 2-shape whole-function Tier-4 macro.
     */
    private record DirectTier4Bi(
            ServerJitManager mgr,
            ResourceId fnId,
            Tier4FusedMacroFunction<Object> fnTier4,
            Object expectedPermKey,
            @Nullable CommandSourceStack expectedPermCss,
            @Nullable Object expectedParseSource,
            FusedMacroInvoker<Object> invoker0,
            FusedMacroInvoker<Object> invoker1,
            MethodHandle fallback
    ) {
        void invoke(
                JitExecState state, ServerLevel level, Entity executor,
                double x, double y, double z, float yaw, float pitch, int ctxFlags, Object[] macroArgs
        ) throws Throwable {
            if (macroArgs != null && state != null && state.spillDepth == 0) {
                Object permSrcObj = (state.cachedEffectivePermSource != null && state.cachedPermBaseRef == state.baseSource)
                        ? state.cachedEffectivePermSource
                        : mgr.resolveDirectPermSource(state);
                if (state.cachedEffectivePermKey == expectedPermKey
                        || Objects.equals(state.cachedEffectivePermKey, expectedPermKey)) {
                    Object parseSrc = (permSrcObj != null && permSrcObj == expectedPermCss)
                            ? expectedParseSource
                            : (permSrcObj instanceof CommandSourceStack css ? mgr.cachedParseContext(css) : null);
                    if (parseSrc != null) {
                        try {
                            if (invoker0.tryExecute(
                                    parseSrc, expectedPermKey, macroArgs, null,
                                    state, level, executor, x, y, z, yaw, pitch, ctxFlags)
                                    || invoker1.tryExecute(
                                    parseSrc, expectedPermKey, macroArgs, null,
                                    state, level, executor, x, y, z, yaw, pitch, ctxFlags)) {
                                fnTier4.recordDirectHit();
                                mgr.packratTier4Hits.increment();
                                return;
                            }
                        } catch (VirtualMachineError vme) {
                            throw vme;
                        } catch (Throwable t) {
                            mgr.handleDirectTier4Exception(fnId, state, t);
                            return;
                        }
                    }
                }
            }
            fallback.invokeExact(state, level, executor, x, y, z, yaw, pitch, ctxFlags, macroArgs);
        }
    }

    private static final Object[] EMPTY_ARGS = new Object[0];

    /**
     * Reverse lookup from {@link TieredCallSiteRuntime} back to its owning {@link ServerJitManager}
     * (removed strictly on {@link #close()} so zero strong refs leak across server restarts).
     */
    private static final ConcurrentHashMap<TieredCallSiteRuntime<?, ?>, ServerJitManager> BY_RUNTIME =
            new ConcurrentHashMap<>();

    /** Fallback map ONLY for non-mixin-transformed headless test {@link MinecraftServer} stubs. */
    private static final Map<MinecraftServer, ServerJitManager> NON_MIXIN_SERVERS =
            Collections.synchronizedMap(new WeakHashMap<>());

    /** Detached test instance ONLY when unit tests call {@code getOrCreate(null)}. */
    private static volatile ServerJitManager NULL_SERVER_TEST_INSTANCE;

    public record CompiledSlotSummary(ResourceId id, boolean isMacro, long invocations) {}

    /** Aggregated Packrat Tier-4 telemetry snapshot for {@code /mcfjit stats} and diagnostics. */
    public record Tier4TelemetrySnapshot(
            long fnHits,
            long fnDeopts,
            int activeFunctions,
            int fnCompiledShapes,
            int fnZeroStringifyShapes,
            int megamorphicLines,
            long lineHits,
            long lineDeopts,
            int activeLines,
            int lineCompiledShapes,
            int lineZeroStringifyShapes,
            long totalTier4Hits,
            long localHoleCacheHits,
            long localHoleCacheMisses,
            int pendingAsyncTier4
    ) {
        public Tier4TelemetrySnapshot(
                long fnHits, long fnDeopts, int activeFunctions, int fnCompiledShapes,
                int fnZeroStringifyShapes, int megamorphicLines, long lineHits, long lineDeopts,
                int activeLines, int lineCompiledShapes, int lineZeroStringifyShapes,
                long totalTier4Hits, long localHoleCacheHits, long localHoleCacheMisses
        ) {
            this(fnHits, fnDeopts, activeFunctions, fnCompiledShapes, fnZeroStringifyShapes,
                    megamorphicLines, lineHits, lineDeopts, activeLines, lineCompiledShapes,
                    lineZeroStringifyShapes, totalTier4Hits, localHoleCacheHits, localHoleCacheMisses, 0);
        }

        public long totalDeopts() {
            return fnDeopts + lineDeopts;
        }

        public int totalCompiledShapes() {
            return fnCompiledShapes + lineCompiledShapes;
        }

        public int totalZeroStringifyShapes() {
            return fnZeroStringifyShapes + lineZeroStringifyShapes;
        }

        public double localHoleCacheHitRatePercent() {
            long total = localHoleCacheHits + localHoleCacheMisses;
            return total == 0L ? 0.0 : (localHoleCacheHits * 100.0) / total;
        }
    }

    /** Lightweight pre-validated handle returned by {@link #prepareFunctionCommandCall} for {@code MixinFunctionCommand}. */
    public record PreparedCall(
            ResourceId fnId,
            boolean isMacro,
            @Nullable Object[] preparedMacroArgs,
            @Nullable List<MacroParamSchema> preparedMacroParams
    ) {
        public PreparedCall(ResourceId fnId, boolean isMacro, @Nullable Object[] preparedMacroArgs) {
            this(fnId, isMacro, preparedMacroArgs, null);
        }
    }

    private static final class ResolvedDynamicTarget {
        final ResourceId targetId;
        final long runtimeGenerationId;
        @Nullable final TieredCallSiteRuntime.FunctionSlot slot;
        final boolean isMacro;
        final List<MacroParamSchema> macroParams;
        @Nullable final Tier4FusedMacroFunction<Object> fnTier4;

        ResolvedDynamicTarget(
                ResourceId targetId,
                long runtimeGenerationId,
                @Nullable TieredCallSiteRuntime.FunctionSlot slot,
                boolean isMacro,
                List<MacroParamSchema> macroParams,
                @Nullable Tier4FusedMacroFunction<Object> fnTier4
        ) {
            this.targetId = targetId;
            this.runtimeGenerationId = runtimeGenerationId;
            this.slot = slot;
            this.isMacro = isMacro;
            this.macroParams = macroParams;
            this.fnTier4 = fnTier4;
        }
    }

    /** Immutable per-reload datapack generation snapshot (all caches strictly bounded LRU). */
    private record ServerGeneration(
            long generationId,
            @Nullable ServerFunctionLibrary library,
            Map<Identifier, List<String>> rawSources,
            BoundedReadCache<ResourceId, Optional<IrFunction>> rawIrCache,
            BoundedReadCache<ResourceId, List<MacroParamSchema>> macroParamSchemas,
            @Nullable HolderGetter.Provider reloadableRegistries,
            @Nullable RegistryOps<JsonElement> predicateJsonOps,
            BoundedReadCache<ResourceId, Optional<JsonPredicateLowerer.ResolvedPredicate>> predicateCache,
            Mc26ArgUnpacker argUnpacker,
            ParseContextCache parseContextCache,
            BoundedReadCache<String, ResolvedDynamicTarget> dynamicTargets
    ) {}

    private record ParseContextKey(Object permissions, Object enabledFeatures) {}

    private record CachedParseContext(Object perms, Object features, Object ctx) {}

    /**
     * Per-generation cache of MC 26.4+ immutable {@code ParseContext} instances, avoiding the
     * expensive {@code reloadableRegistries().lookup().filterFeatures(...)} registry rebuild on
     * every {@code invokeTemplateAction} / Packrat Tier-4 / command / item-predicate parse.
     * <p>
     * Uses a single immutable {@code volatile} {@link CachedParseContext} record for the fast-path
     * slot so concurrent reads NEVER observe torn {@code (perms, features, ctx)} triples.
     */
    private static final class ParseContextCache {
        private final BoundedReadCache<ParseContextKey, Object> map = new BoundedReadCache<>(64);
        private volatile CachedParseContext last;

        Object getOrCompute(CommandSourceStack css) {
            //? if >=26.4 {
            Object perms = css.permissions();
            Object features = css.enabledFeatures();
            CachedParseContext snap = last;
            if (snap != null && snap.perms() == perms && snap.features() == features) {
                return snap.ctx();
            }
            ParseContextKey key = new ParseContextKey(perms, features);
            Object resolved = map.get(key);
            if (resolved == null) {
                resolved = map.computeIfAbsent(key, k -> net.minecraft.commands.ParseContext.of(css));
            }
            last = new CachedParseContext(perms, features, resolved);
            return resolved;
            //? } else {
            //return css;
            //? }
        }
    }

    private record ActiveFrame(
            JitExecState state,
            @Nullable ExecutionContext<CommandSourceStack> savedVanillaCtx,
            @Nullable ExecutionContext<?> enclosingCtx
    ) {}

    private record SlotKey(ResourceId id, boolean isMacro) {}

    // ---- Server-Scoped Acquisition & Shutdown (ADR-7) ----

    public static ServerJitManager getOrCreate(@Nullable MinecraftServer server) {
        if (server == null) {
            ServerJitManager existing = NULL_SERVER_TEST_INSTANCE;
            if (existing != null && !existing.isClosed()) {
                return existing;
            }
            synchronized (ServerJitManager.class) {
                existing = NULL_SERVER_TEST_INSTANCE;
                if (existing != null && !existing.isClosed()) {
                    return existing;
                }
                ServerJitManager created = new ServerJitManager(null);
                NULL_SERVER_TEST_INSTANCE = created;
                return created;
            }
        }
        if (server instanceof JitServerAccess acc) {
            ServerJitManager existing = acc.mcfjit$getJitManager();
            if (existing != null && !existing.isClosed()) {
                return existing;
            }
            synchronized (server) {
                existing = acc.mcfjit$getJitManager();
                if (existing != null && !existing.isClosed()) {
                    return existing;
                }
                ServerJitManager created = new ServerJitManager(server);
                acc.mcfjit$setJitManager(created);
                return created;
            }
        }
        synchronized (NON_MIXIN_SERVERS) {
            ServerJitManager existing = NON_MIXIN_SERVERS.get(server);
            if (existing != null && !existing.isClosed()) {
                return existing;
            }
            ServerJitManager created = new ServerJitManager(server);
            NON_MIXIN_SERVERS.put(server, created);
            return created;
        }
    }

    @Nullable
    public static ServerJitManager getIfPresent(@Nullable MinecraftServer server) {
        if (server == null) {
            ServerJitManager inst = NULL_SERVER_TEST_INSTANCE;
            return (inst != null && !inst.isClosed()) ? inst : null;
        }
        if (server instanceof JitServerAccess acc) {
            ServerJitManager inst = acc.mcfjit$getJitManager();
            return (inst != null && !inst.isClosed()) ? inst : null;
        }
        ServerJitManager inst = NON_MIXIN_SERVERS.get(server);
        return (inst != null && !inst.isClosed()) ? inst : null;
    }

    @Nullable
    static ServerJitManager forRuntime(@Nullable TieredCallSiteRuntime<?, ?> rt) {
        if (rt == null) return null;
        ServerJitManager mgr = BY_RUNTIME.get(rt);
        return (mgr != null && !mgr.isClosed()) ? mgr : null;
    }

    @Nullable
    static ServerJitManager resolveFromState(@Nullable JitExecState state, @Nullable ServerLevel level) {
        if (state != null) {
            if (state.runtimeHost instanceof ServerJitManager mgr && !mgr.isClosed()) {
                return mgr;
            }
            if (state.runtimeHost instanceof TieredCallSiteRuntime<?, ?> rt) {
                ServerJitManager mgr = BY_RUNTIME.get(rt);
                if (mgr != null && !mgr.isClosed()) {
                    return mgr;
                }
            }
            if (state.baseSource instanceof CommandSourceStack base && base.getServer() != null) {
                ServerJitManager mgr = getIfPresent(base.getServer());
                if (mgr != null) return mgr;
            }
        }
        if (level != null && level.getServer() != null) {
            return getIfPresent(level.getServer());
        }
        return null;
    }

    public static void shutdown(@Nullable MinecraftServer server) {
        if (server == null) {
            List<ServerJitManager> toClose = new ArrayList<>();
            synchronized (ServerJitManager.class) {
                if (NULL_SERVER_TEST_INSTANCE != null) {
                    toClose.add(NULL_SERVER_TEST_INSTANCE);
                    NULL_SERVER_TEST_INSTANCE = null;
                }
            }
            synchronized (NON_MIXIN_SERVERS) {
                toClose.addAll(NON_MIXIN_SERVERS.values());
                NON_MIXIN_SERVERS.clear();
            }
            for (ServerJitManager mgr : toClose) {
                mgr.close();
            }
            FunctionSourceCapture.clear();
            ServerRuntimeCaches.clearHeadlessCaches();
            PredicateRuntimeBridge.clearThreadLocals();
            BlockRuntimeOps.clearThreadLocals();
            SelectorRuntimeOps.clearThreadLocals();
            EntityRuntimeOps.clearThreadLocals();
            NbtRuntimeOps.clearThreadLocals();
            AbstractTier4MacroController.clearThreadLocals();
            return;
        }

        ServerJitManager detached = null;
        if (server instanceof JitServerAccess acc) {
            synchronized (server) {
                detached = acc.mcfjit$getJitManager();
                acc.mcfjit$setJitManager(null);
            }
        } else {
            detached = NON_MIXIN_SERVERS.remove(server);
        }
        if (detached != null) {
            detached.close();
        }
        if (BY_RUNTIME.isEmpty()) {
            ServerRuntimeCaches.clearHeadlessCaches();
        }
        FunctionSourceCapture.clear();
        PredicateRuntimeBridge.clearThreadLocals();
        BlockRuntimeOps.clearThreadLocals();
        SelectorRuntimeOps.clearThreadLocals();
        EntityRuntimeOps.clearThreadLocals();
        NbtRuntimeOps.clearThreadLocals();
        AbstractTier4MacroController.clearThreadLocals();
    }

    // ---- Instance Fields (100% Server-Scoped!) ----

    @Nullable
    private final MinecraftServer server;
    private final ServerRuntimeCaches caches = new ServerRuntimeCaches();
    private final TieredCallSiteRuntime<ServerLevel, Entity> runtime;
    private final McfJitPredicateFastPathProvider predicateFastPathProvider;
    private final CommandBlockJitExecutor commandBlockExecutor = new CommandBlockJitExecutor(this);
    private final AtomicLong generationSeq = new AtomicLong(1);
    private volatile ServerGeneration activeGeneration;

    // Bounded warmup trackers for MixinFunctionCommand cold 1-shot filtering (avoids creating slots for cold functions)
    private final BoundedReadCache<ResourceId, AtomicInteger> plainCmdWarmup = new BoundedReadCache<>(4096);
    private final BoundedReadCache<ResourceId, AtomicInteger> macroCmdWarmup = new BoundedReadCache<>(4096);
    private final Set<SlotKey> compiledSlotKeys = ConcurrentHashMap.newKeySet();
    private final ThreadLocal<ArrayDeque<ActiveFrame>> activeStack = ThreadLocal.withInitial(ArrayDeque::new);
    @Nullable
    private CommandFunction<?> bypassVanillaExecuteFn;

    // Telemetry (hot counters use LongAdder to avoid LOCK XADD stalls on tight recursive macro loops)
    private final LongAdder totalEntryInvocations = new LongAdder();
    private final LongAdder jitEntryInvocations = new LongAdder();
    private final LongAdder tier0VanillaInvocations = new LongAdder();
    private final AtomicLong opaqueFallbackCount = new AtomicLong(0);
    private final AtomicLong verifyFailureCount = new AtomicLong(0);
    private final LongAdder macroTemplateFastDispatches = new LongAdder();
    private final LongAdder packratTier4Hits = new LongAdder();
    private final AtomicLong objectiveSnapshotCount = new AtomicLong(0);
    private final AtomicLong objectiveSnapshotEpoch = new AtomicLong(0);
    private volatile CachedObjectiveSnapshot cachedObjectiveSnapshot;

    // Async Off-Thread Tier-4 HiddenClass compiler pool (bounded daemon pool, cleanly drained on /reload & close())
    private static final int TIER4_ASYNC_QUEUE_CAPACITY = 256;
    private final Object tier4ExecutorLock = new Object();
    private final Object tier4PendingMonitor = new Object();
    private final BlockingQueue<Runnable> tier4CompileQueue = new LinkedBlockingQueue<>(TIER4_ASYNC_QUEUE_CAPACITY);
    private volatile ThreadPoolExecutor tier4CompilerExecutor;
    private volatile boolean asyncTier4Enabled = true;
    private final AtomicLong tier4Generation = new AtomicLong(1L);
    private final Set<String> tier4AssumedDummyObjectives = ConcurrentHashMap.newKeySet();
    private final AtomicInteger pendingAsyncTier4Tasks = new AtomicInteger(0);
    /** Package-private deterministic concurrency test hook invoked inside the Tier-4 compiler worker thread. */
    volatile Runnable tier4AsyncCompileTestHook;

    private final class Tier4AsyncTask implements Runnable {
        private final long submittedTier4Gen;
        private final Runnable body;

        Tier4AsyncTask(long submittedTier4Gen, Runnable body) {
            this.submittedTier4Gen = submittedTier4Gen;
            this.body = body;
        }

        @Override
        public void run() {
            try {
                if (!isClosed() && tier4Generation.get() == submittedTier4Gen) {
                    Runnable hook = tier4AsyncCompileTestHook;
                    if (hook != null) {
                        hook.run();
                    }
                }
                body.run();
            } finally {
                finishPendingAsyncTier4();
            }
        }
    }

    private record CachedObjectiveSnapshot(long epoch, Object scoreboard, int objectiveCount, Map<String, ObjectiveKind> kinds) {}

    public static boolean isVerifyEnabled() {
        return HiddenClassLoader.isGlobalVerifyEnabled();
    }

    public long verifyFailureCount() {
        return verifyFailureCount.get();
    }

    void recordVerifyFailure(String scope, Throwable cause) {
        verifyFailureCount.incrementAndGet();
        LOGGER.error("[mcf-jit VERIFY] Verification failure in {}: {}", scope, cause.toString(), cause);
    }

    private ServerJitManager(@Nullable MinecraftServer server) {
        this.server = server;
        this.activeGeneration = createEmptyGeneration(1L, server);
        this.predicateFastPathProvider = new McfJitPredicateFastPathProvider(this);

        boolean verify = isVerifyEnabled();
        RuntimeConfig cfg = RuntimeConfig.builder(ABI)
                .tier1Threshold(T1_THRESHOLD)
                .asyncCompileOpThreshold(DEFAULT_ASYNC_COMPILE_OP_THRESHOLD)
                .verifyIrOnCompile(verify)
                .verifyBytecodeOnCompile(verify)
                .constPoolLinker(entry -> {
                    if (isClosed()) return entry;
                    Object linked = CommandDispatchRuntimeOps.linkConstPoolEntry(entry);
                    if (linked != entry) return linked;
                    linked = ScoreRuntimeOps.linkConstPoolEntry(entry);
                    if (linked != entry) return linked;
                    linked = SelectorRuntimeOps.linkConstPoolEntry(this.caches, entry);
                    if (linked != entry) return linked;
                    linked = EntityRuntimeOps.linkConstPoolEntry(this.caches, entry);
                    if (linked != entry) return linked;
                    linked = BlockRuntimeOps.linkConstPoolEntry(this.caches, entry);
                    if (linked != entry) return linked;
                    linked = PredicateRuntimeBridge.linkConstPoolEntry(this.caches, entry);
                    if (linked != entry) return linked;
                    return NbtRuntimeOps.linkConstPoolEntry(this.caches, entry);
                })
                .build();

        CompilationListener listener = new CompilationListener() {
            @Override
            public void onCompileSucceeded(
                    ResourceId fnId, long generationId, boolean async, long elapsedNanos, int bytecodeBytes, int methodCount
            ) {
                if (runtime != null) {
                    boolean isMacro = runtime.tierOf(fnId, true) == TieredCallSiteRuntime.Tier.TIER_1_COMPILED
                            || runtime.tierOf(fnId, true) == TieredCallSiteRuntime.Tier.TIER_2_SPECIALIZED;
                    boolean isPlain = runtime.tierOf(fnId, false) == TieredCallSiteRuntime.Tier.TIER_1_COMPILED
                            || runtime.tierOf(fnId, false) == TieredCallSiteRuntime.Tier.TIER_2_SPECIALIZED;
                    if (isPlain) compiledSlotKeys.add(new SlotKey(fnId, false));
                    if (isMacro) compiledSlotKeys.add(new SlotKey(fnId, true));
                }
            }

            @Override
            public void onCompileFailed(ResourceId fnId, long generationId, boolean async, Throwable cause) {
                if (cause instanceof com.mcfjit.ir.verify.IrVerifier.IrVerificationException || cause instanceof AssertionError) {
                    recordVerifyFailure(fnId.toString(), cause);
                    return;
                }
                LOGGER.warn("Failed to JIT-compile {} ({}), using Vanilla fallback", fnId, cause.toString());
            }

            @Override
            public void onExecutionFailed(ResourceId fnId, long generationId, Throwable cause) {
                LOGGER.error("JIT execution error in {}, permanently falling back to Vanilla for future calls", fnId, cause);
            }

            @Override
            public void onReload(long oldGenerationId, long newGenerationId) {
                compiledSlotKeys.clear();
            }

            @Override
            public void onAssumptionInvalidated(long oldGenerationId, long newGenerationId, String reason) {
                compiledSlotKeys.clear();
            }
        };

        this.runtime = new TieredCallSiteRuntime<>(
                cfg,
                new Mc26LazyFunctionProvider(this, this.activeGeneration),
                this::tier0FallbackInvoke,
                listener
        );
        this.runtime.setMacroCallInterceptor(new TieredCallSiteRuntime.MacroCallInterceptor<>() {
            @Override
            public boolean supportsHandleCaching() {
                return true;
            }

            @Override
            public Object resolveMacroHandle(ResourceId fnId) {
                Tier4FusedMacroFunction<Object> fn = getOrCreateTier4MacroFunction(fnId);
                return (fn != null && !fn.isPermanentlyRetired()) ? fn : null;
            }

            @Override
            @SuppressWarnings("unchecked")
            public ExecOutcome tryInvokeMacroWithHandle(
                    ResourceId fnId, Object cachedHandle, JitExecState st, ServerLevel lvl, Entity exec,
                    double x, double y, double z, float yaw, float pitch, int flags, Object[] args
            ) {
                return tryExecuteWholeFunctionTier4(
                        fnId, (Tier4FusedMacroFunction<Object>) cachedHandle,
                        args, st, lvl, exec, x, y, z, yaw, pitch, flags, null);
            }

            @Override
            public ExecOutcome tryInvokeMacro(
                    ResourceId fnId, JitExecState st, ServerLevel lvl, Entity exec,
                    double x, double y, double z, float yaw, float pitch, int flags, Object[] args
            ) {
                return tryExecuteWholeFunctionTier4(fnId, null, args, st, lvl, exec, x, y, z, yaw, pitch, flags, null);
            }
        });
        BY_RUNTIME.put(this.runtime, this);
    }

    @Nullable
    private static net.minecraft.core.RegistryAccess.Frozen safeRegistryAccess(@Nullable MinecraftServer server) {
        if (server == null) return null;
        try {
            return server.registryAccess();
        } catch (NullPointerException ignored) {
            return null;
        }
    }

    @Nullable
    private static HolderGetter.Provider safeReloadableRegistriesLookup(@Nullable MinecraftServer server) {
        if (server == null) return null;
        try {
            var rr = server.reloadableRegistries();
            return rr != null ? rr.lookup() : null;
        } catch (NullPointerException ignored) {
            return null;
        }
    }

    private static ServerGeneration createEmptyGeneration(long genId, @Nullable MinecraftServer server) {
        net.minecraft.core.RegistryAccess.Frozen regAccess = safeRegistryAccess(server);
        Mc26ArgUnpacker unpacker = regAccess != null
                ? Mc26ArgUnpacker.forRegistries(regAccess)
                : Mc26ArgUnpacker.DEFAULT;
        return new ServerGeneration(
                genId, null, Map.of(),
                new BoundedReadCache<>(2048),
                new BoundedReadCache<>(1024),
                null, null,
                new BoundedReadCache<>(1024),
                unpacker,
                new ParseContextCache(),
                new BoundedReadCache<>(8192));
    }

    // ---- Accessors & Telemetry ----

    @Nullable public MinecraftServer server() { return server; }
    @Nullable public ServerFunctionLibrary library() { return activeGeneration.library(); }
    public TieredCallSiteRuntime<ServerLevel, Entity> runtime() { return runtime; }
    ServerRuntimeCaches caches() { return caches; }
    public McfJitPredicateFastPathProvider predicateFastPathProvider() { return predicateFastPathProvider; }
    public CommandBlockJitExecutor commandBlockExecutor() { return commandBlockExecutor; }

    public boolean isEnabled() { return runtime.isEnabled(); }
    public boolean isClosed() { return runtime.isClosed(); }

    public void setEnabled(boolean enabled) {
        runtime.setEnabled(enabled);
        predicateFastPathProvider.setEnabled(enabled);
        commandBlockExecutor.setEnabled(enabled);
    }

    public int asyncCompileOpThreshold() { return runtime.asyncCompileOpThreshold(); }
    public void setAsyncCompileOpThreshold(int threshold) { runtime.setAsyncCompileOpThreshold(threshold); }

    public int reloadCount() { return runtime.reloadCount(); }
    public int assumptionInvalidationCount() { return runtime.assumptionInvalidationCount(); }
    public long reloadGeneration() { return runtime.reloadGeneration(); }
    public int compiledCount() { return runtime.compiledCount(); }
    public int tier2ClusterCompiledCount() { return runtime.tier2ClusterCompiledCount(); }
    public int tier2ClusterDemoteCount() { return runtime.tier2ClusterDemoteCount(); }
    public int compileFailures() { return runtime.compileFailures(); }
    public int pendingAsyncCompiles() { return runtime.pendingAsyncCompiles(); }
    public long asyncCompilesCompleted() { return runtime.asyncCompilesCompleted(); }
    public long asyncCompilesDiscarded() { return runtime.asyncCompilesDiscarded(); }
    public long totalCompileNanos() { return runtime.totalCompileNanos(); }
    public long totalEntryInvocations() { return totalEntryInvocations.sum(); }
    public long jitEntryInvocations() { return jitEntryInvocations.sum(); }
    public long tier0VanillaInvocations() { return tier0VanillaInvocations.sum(); }
    public long opaqueFallbackCount() { return opaqueFallbackCount.get(); }
    public long macroTemplateFastDispatches() { return macroTemplateFastDispatches.sum(); }
    public long packratTier4Hits() { return packratTier4Hits.sum(); }
    public long packratTier4Deopts() { return tier4TelemetrySnapshot().totalDeopts(); }
    public long objectiveSnapshotCount() { return objectiveSnapshotCount.get(); }
    public boolean isAsyncTier4Enabled() { return asyncTier4Enabled; }
    public void setAsyncTier4Enabled(boolean enabled) { this.asyncTier4Enabled = enabled; }
    public int pendingAsyncTier4() { return Math.max(0, pendingAsyncTier4Tasks.get()); }
    public void recordOpaqueFallback() { opaqueFallbackCount.incrementAndGet(); }
    public void recordMacroTemplateFastDispatch() { macroTemplateFastDispatches.increment(); }
    public void recordPackratTier4Hit() { packratTier4Hits.increment(); }

    /** Waits until all in-flight asynchronous Tier-4 compilations finish or {@code timeoutMillis} elapses. */
    public boolean awaitPendingAsyncTier4(long timeoutMillis) throws InterruptedException {
        long deadline = System.nanoTime() + Math.max(0L, timeoutMillis) * 1_000_000L;
        synchronized (tier4PendingMonitor) {
            while (pendingAsyncTier4Tasks.get() > 0) {
                long remainingNanos = deadline - System.nanoTime();
                if (remainingNanos <= 0L) {
                    return false;
                }
                tier4PendingMonitor.wait(remainingNanos / 1_000_000L, (int) (remainingNanos % 1_000_000L));
            }
            return true;
        }
    }

    @Nullable
    private ThreadPoolExecutor getOrCreateTier4CompilerExecutor() {
        if (isClosed()) return null;
        ThreadPoolExecutor exec = this.tier4CompilerExecutor;
        if (exec != null) return exec;
        synchronized (tier4ExecutorLock) {
            if (isClosed()) return null;
            exec = this.tier4CompilerExecutor;
            if (exec == null) {
                exec = new ThreadPoolExecutor(
                        1, 1, 60L, TimeUnit.SECONDS,
                        tier4CompileQueue,
                        r -> {
                            Thread t = new Thread(r, "mcf-jit-tier4-compiler");
                            t.setDaemon(true);
                            t.setPriority(Thread.MIN_PRIORITY);
                            return t;
                        });
                exec.allowCoreThreadTimeOut(true);
                this.tier4CompilerExecutor = exec;
            }
            return exec;
        }
    }

    private void finishPendingAsyncTier4() {
        int rem = pendingAsyncTier4Tasks.decrementAndGet();
        if (rem <= 0) {
            if (rem < 0) pendingAsyncTier4Tasks.set(0);
            synchronized (tier4PendingMonitor) {
                tier4PendingMonitor.notifyAll();
            }
        }
    }

    private void drainStaleTier4QueuedTasks() {
        List<Runnable> drained = new ArrayList<>();
        tier4CompileQueue.drainTo(drained);
        for (Runnable r : drained) {
            try {
                r.run();
            } catch (Throwable ignored) {
            }
        }
    }

    private Executor tier4AsyncExecutorFor(long t4Gen) {
        return command -> {
            if (isClosed() || this.tier4Generation.get() != t4Gen) {
                throw new RejectedExecutionException("Tier-4 generation invalidated");
            }
            if (!this.asyncTier4Enabled) {
                command.run();
                return;
            }
            ThreadPoolExecutor exec = getOrCreateTier4CompilerExecutor();
            if (exec == null) {
                throw new RejectedExecutionException("Tier-4 compiler executor closed");
            }
            pendingAsyncTier4Tasks.incrementAndGet();
            try {
                exec.execute(new Tier4AsyncTask(t4Gen, command));
            } catch (RuntimeException ex) {
                finishPendingAsyncTier4();
                throw ex;
            }
        };
    }

    private BooleanSupplier tier4GenerationGuard(ServerGeneration gen, long t4Gen) {
        return () -> !isClosed() && this.activeGeneration == gen && this.tier4Generation.get() == t4Gen;
    }

    private IrPhase2Compiler boundTier4Compiler(
            ServerGeneration gen,
            Map<String, ObjectiveKind> snappedObjKinds,
            long t4Gen
    ) {
        long objSnapStamp = runtime.currentObjectiveChangeStamp();
        return new IrPhase2Compiler() {
            @Override
            public java.lang.invoke.MethodHandle compile(IrFunction irFn) {
                return compileTier4Phase2(gen, snappedObjKinds, t4Gen, objSnapStamp, irFn);
            }

            @Override
            public <S> FusedMacroInvoker<S> compileFused(
                    List<FusedMacroGuardCompiler.LineSpec> lines,
                    IrFunction irFn,
                    McArgUnpacker unpacker,
                    int maxRedirectDepth
            ) {
                return compileTier4SingleClass(
                        gen, snappedObjKinds, t4Gen, objSnapStamp, lines, irFn, unpacker, maxRedirectDepth, false);
            }

            @Override
            public <S> FusedMacroInvoker<S> compileFused(
                    List<FusedMacroGuardCompiler.LineSpec> lines,
                    IrFunction irFn,
                    McArgUnpacker unpacker,
                    int maxRedirectDepth,
                    boolean writeBackLastResultToState
            ) {
                return compileTier4SingleClass(
                        gen, snappedObjKinds, t4Gen, objSnapStamp, lines, irFn, unpacker, maxRedirectDepth,
                        writeBackLastResultToState);
            }
        };
    }

    /** Creates a generation-bound, async-enabled {@link Tier4FusedMacroLine} for {@link CommandDispatchRuntimeOps}. */
    Tier4FusedMacroLine<Object> createTier4FusedMacroLine(
            BrigadierIncrementalMacroEngine<Object> engine,
            com.mcfjit.frontend.template.StringTemplateParser.ParsedTemplate parsedTemplate,
            List<String> callerParamNames
    ) {
        ServerGeneration gen = this.activeGeneration;
        long t4Gen = this.tier4Generation.get();
        Map<String, ObjectiveKind> snappedObjKinds = snapshotObjectiveKinds();
        BrigadierToIrLifter.LiftOptions liftOpts = new BrigadierToIrLifter.LiftOptions(
                snappedObjKinds, id -> resolvePredicateElement(gen, id), JsonPredicateLowerer.DEFAULT);
        return new Tier4FusedMacroLine<>(
                engine,
                parsedTemplate,
                callerParamNames,
                liftOpts,
                boundTier4Compiler(gen, snappedObjKinds, t4Gen),
                tier4AsyncExecutorFor(t4Gen),
                tier4GenerationGuard(gen, t4Gen)
        );
    }

    /** Captures a lock-free snapshot of Packrat Tier-4 whole-function, per-line, and LocalHoleCache telemetry. */
    public Tier4TelemetrySnapshot tier4TelemetrySnapshot() {
        long fnHits = 0L;
        long fnDeopts = 0L;
        int activeFns = 0;
        int fnShapes = 0;
        int fnZeroStrShapes = 0;
        int megaLines = 0;
        for (Optional<Tier4FusedMacroFunction<Object>> opt : caches.packratTier4Functions.snapshotValues()) {
            if (opt == null || opt.isEmpty()) {
                continue;
            }
            activeFns++;
            Tier4FusedMacroFunction.Tier4FunctionStats s = opt.get().stats();
            fnHits += s.tier4Hits();
            fnDeopts += s.tier4Deopts();
            fnShapes += s.compiledShapes();
            fnZeroStrShapes += s.compiledZeroStringifyShapes();
            if (s.hasMegamorphicLine()) {
                megaLines++;
            }
        }

        long lineHits = 0L;
        long lineDeopts = 0L;
        int activeLines = 0;
        int lineShapes = 0;
        int lineZeroStrShapes = 0;
        for (Tier4FusedMacroLine<Object> line : caches.packratTier4Lines.snapshotValues()) {
            if (line == null) {
                continue;
            }
            activeLines++;
            Tier4FusedMacroLine.Tier4Stats s = line.stats();
            lineHits += s.tier4Hits();
            lineDeopts += s.tier4Deopts();
            lineShapes += s.compiledTier4Shapes();
            lineZeroStrShapes += s.compiledZeroStringifyShapes();
        }

        long holeHits = FusedMacroRuntimeHelper.localHoleCacheHits();
        long holeMisses = FusedMacroRuntimeHelper.localHoleCacheMisses();
        return new Tier4TelemetrySnapshot(
                fnHits,
                fnDeopts,
                activeFns,
                fnShapes,
                fnZeroStrShapes,
                megaLines,
                lineHits,
                lineDeopts,
                activeLines,
                lineShapes,
                lineZeroStrShapes,
                packratTier4Hits(),
                holeHits,
                holeMisses,
                pendingAsyncTier4()
        );
    }

    /** Formats the concise Packrat Tier-4 telemetry summary line for {@code /mcfjit stats}. */
    public String formatTier4StatsSummary() {
        Tier4TelemetrySnapshot t = tier4TelemetrySnapshot();
        return String.format(
                Locale.ROOT,
                "[mcf-jit tier4] fn=%d (hits=%d, deopts=%d, shapes=%d [mode1=%d], megaLines=%d) | "
                        + "line=%d (hits=%d, deopts=%d, shapes=%d [mode1=%d]) | "
                        + "holeCache=%d hits/%d misses (%.1f%%) | pendingAsync=%d",
                t.activeFunctions(),
                t.fnHits(),
                t.fnDeopts(),
                t.fnCompiledShapes(),
                t.fnZeroStringifyShapes(),
                t.megamorphicLines(),
                t.activeLines(),
                t.lineHits(),
                t.lineDeopts(),
                t.lineCompiledShapes(),
                t.lineZeroStringifyShapes(),
                t.localHoleCacheHits(),
                t.localHoleCacheMisses(),
                t.localHoleCacheHitRatePercent(),
                t.pendingAsyncTier4()
        );
    }

    private final IrPhase2Compiler tier4FusedCompiler = new IrPhase2Compiler() {
        @Override
        public MethodHandle compile(IrFunction irFn) {
            return compileTier4Phase2(irFn);
        }

        @Override
        public <S> FusedMacroInvoker<S> compileFused(
                List<FusedMacroGuardCompiler.LineSpec> lines,
                IrFunction irFn,
                McArgUnpacker unpacker,
                int maxRedirectDepth
        ) {
            return compileTier4SingleClass(lines, irFn, unpacker, maxRedirectDepth, false);
        }

        @Override
        public <S> FusedMacroInvoker<S> compileFused(
                List<FusedMacroGuardCompiler.LineSpec> lines,
                IrFunction irFn,
                McArgUnpacker unpacker,
                int maxRedirectDepth,
                boolean writeBackLastResultToState
        ) {
            return compileTier4SingleClass(lines, irFn, unpacker, maxRedirectDepth, writeBackLastResultToState);
        }
    };

    /** Returns the Wave R3 single-class unboxed Parse+IR fused compiler for this server manager. */
    IrPhase2Compiler tier4FusedCompiler() {
        return tier4FusedCompiler;
    }

    /** Lazily builds and caches a Wave R4 whole-function atomic {@link Tier4FusedMacroFunction} for {@code fnId}. */
    @SuppressWarnings({"unchecked", "rawtypes"})
    @Nullable
    Tier4FusedMacroFunction<Object> getOrCreateTier4MacroFunction(ResourceId fnId) {
        if (isClosed() || fnId == null) {
            return null;
        }
        Optional<Tier4FusedMacroFunction<Object>> cached = caches.packratTier4Functions.get(fnId);
        if (cached != null) {
            return cached.orElse(null);
        }
        com.mojang.brigadier.CommandDispatcher<Object> dispatcher = server != null
                ? (com.mojang.brigadier.CommandDispatcher<Object>) Mc26FunctionLifter.extractLiveDispatcher(server)
                : null;
        if (dispatcher == null) {
            return null;
        }
        BrigadierIncrementalMacroEngine<Object> engine =
                caches.getOrCreatePackratEngine(dispatcher, activeArgUnpacker());
        Optional<Tier4FusedMacroFunction<Object>> built = caches.packratTier4Functions.computeIfAbsent(fnId, id -> {
            ServerGeneration gen = this.activeGeneration;
            if (gen == null || gen.library() == null || server == null) {
                return Optional.empty();
            }
            Optional<CommandFunction<CommandSourceStack>> optFn = gen.library().getFunction(toIdentifier(id));
            if (optFn.isEmpty() || !(optFn.get() instanceof MacroFunction<CommandSourceStack> mf)) {
                return Optional.empty();
            }
            try {
                long t4Gen = this.tier4Generation.get();
                long rtGen = runtime.reloadGeneration();
                Map<String, ObjectiveKind> snappedObjKinds = snapshotObjectiveKinds();
                BrigadierToIrLifter.LiftOptions liftOpts = new BrigadierToIrLifter.LiftOptions(
                        snappedObjKinds, predId -> resolvePredicateElement(gen, predId), JsonPredicateLowerer.DEFAULT);
                Tier4FusedMacroFunction<Object> fnTier4 = Mc26FunctionLifter.buildTier4FusedMacroFunction(
                        id, mf, engine, liftOpts,
                        boundTier4Compiler(gen, snappedObjKinds, t4Gen),
                        tier4AsyncExecutorFor(t4Gen),
                        tier4GenerationGuard(gen, t4Gen));
                if (fnTier4 != null) {
                    fnTier4.setOnShapePublished(scopeCacheKey ->
                            onTier4WholeFunctionShapePublished(id, fnTier4, gen, t4Gen, rtGen, scopeCacheKey));
                }
                return Optional.ofNullable(fnTier4);
            } catch (VirtualMachineError vme) {
                throw vme;
            } catch (Throwable ignored) {
                return Optional.empty();
            }
        });
        return built != null ? built.orElse(null) : null;
    }

    @Nullable
    <S> FusedMacroInvoker<S> compileTier4SingleClass(
            List<FusedMacroGuardCompiler.LineSpec> lines,
            IrFunction irFn,
            McArgUnpacker unpacker,
            int maxRedirectDepth
    ) {
        return compileTier4SingleClass(lines, irFn, unpacker, maxRedirectDepth, false);
    }

    @Nullable
    <S> FusedMacroInvoker<S> compileTier4SingleClass(
            List<FusedMacroGuardCompiler.LineSpec> lines,
            IrFunction irFn,
            McArgUnpacker unpacker,
            int maxRedirectDepth,
            boolean writeBackLastResultToState
    ) {
        return compileTier4SingleClass(
                this.activeGeneration, snapshotObjectiveKinds(), this.tier4Generation.get(),
                runtime.currentObjectiveChangeStamp(),
                lines, irFn, unpacker, maxRedirectDepth, writeBackLastResultToState);
    }

    @Nullable
    private <S> FusedMacroInvoker<S> compileTier4SingleClass(
            ServerGeneration gen,
            Map<String, ObjectiveKind> snappedObjKinds,
            long t4Gen,
            long objSnapStamp,
            List<FusedMacroGuardCompiler.LineSpec> lines,
            IrFunction irFn,
            McArgUnpacker unpacker,
            int maxRedirectDepth,
            boolean writeBackLastResultToState
    ) {
        McfBytecodeCompiler.CompiledFusedArtifact art = compileTier4SingleClassArtifact(
                gen, snappedObjKinds, t4Gen, objSnapStamp, lines, irFn, unpacker, maxRedirectDepth,
                writeBackLastResultToState);
        if (art == null || isClosed() || this.activeGeneration != gen || this.tier4Generation.get() != t4Gen) {
            return null;
        }
        try {
            ConstPool linkedPool = linkTier4ConstPool(gen, t4Gen, art.constPool());
            if (linkedPool == null) {
                return null;
            }
            @SuppressWarnings("unchecked")
            FusedMacroInvoker<S> invoker = (FusedMacroInvoker<S>) HiddenClassLoader.defineHiddenInstance(
                    art.bytecode(), linkedPool, FusedMacroInvoker.class);
            return invoker;
        } catch (VirtualMachineError vme) {
            throw vme;
        } catch (Throwable t) {
            LOGGER.debug("Tier-4 single-class HiddenClass define failed for {}: {}", irFn.id(), t.toString());
            return null;
        }
    }

    @Nullable
    McfBytecodeCompiler.CompiledFusedArtifact compileTier4SingleClassArtifact(
            List<FusedMacroGuardCompiler.LineSpec> lines,
            IrFunction irFn,
            McArgUnpacker unpacker,
            int maxRedirectDepth
    ) {
        return compileTier4SingleClassArtifact(lines, irFn, unpacker, maxRedirectDepth, false);
    }

    @Nullable
    McfBytecodeCompiler.CompiledFusedArtifact compileTier4SingleClassArtifact(
            List<FusedMacroGuardCompiler.LineSpec> lines,
            IrFunction irFn,
            McArgUnpacker unpacker,
            int maxRedirectDepth,
            boolean writeBackLastResultToState
    ) {
        return compileTier4SingleClassArtifact(
                this.activeGeneration, snapshotObjectiveKinds(), this.tier4Generation.get(),
                runtime.currentObjectiveChangeStamp(),
                lines, irFn, unpacker, maxRedirectDepth, writeBackLastResultToState);
    }

    @Nullable
    private McfBytecodeCompiler.CompiledFusedArtifact compileTier4SingleClassArtifact(
            ServerGeneration gen,
            Map<String, ObjectiveKind> objKinds,
            long t4Gen,
            long objSnapStamp,
            List<FusedMacroGuardCompiler.LineSpec> lines,
            IrFunction irFn,
            McArgUnpacker unpacker,
            int maxRedirectDepth,
            boolean writeBackLastResultToState
    ) {
        if (isClosed() || gen == null || this.activeGeneration != gen || this.tier4Generation.get() != t4Gen
                || Thread.currentThread().isInterrupted()
                || irFn == null || lines == null || lines.isEmpty()) {
            return null;
        }
        try {
            IrPack rawPack = buildTier4ClosurePack(gen, irFn, objKinds);
            if (isClosed() || this.activeGeneration != gen || this.tier4Generation.get() != t4Gen
                    || Thread.currentThread().isInterrupted()) {
                return null;
            }
            Set<String> assumedDummies = IrTraversal.collectAssumedDummyObjectives(rawPack, irFn.id());
            if (!assumedDummies.isEmpty()) {
                tier4AssumedDummyObjectives.addAll(assumedDummies);
                if (runtime.hasObjectiveChangedSince(assumedDummies, objSnapStamp)) {
                    return null;
                }
            }
            boolean verify = isVerifyEnabled();
            IrPack optPack = verify
                    ? com.mcfjit.ir.pass.IrPassPipeline.structuralOnly()
                            .runWithStats(rawPack, irFn.id(), new com.mcfjit.ir.analysis.AnalysisManager(), true).pack()
                    : com.mcfjit.ir.pass.IrPassPipeline.structuralOnly().run(rawPack);
            IrFunction optFn = optPack.function(irFn.id());
            if (optFn == null) {
                return null;
            }
            FusedMacroPrologueSpec prologueSpec =
                    FusedMacroGuardCompiler.preparePhase1Emitter(lines, unpacker, maxRedirectDepth, writeBackLastResultToState);
            com.mcfjit.ir.analysis.EffectAnalyzer effects = new com.mcfjit.ir.analysis.EffectAnalyzer(optPack);
            com.mcfjit.ir.analysis.ContextLivenessAnalysis liveness = new com.mcfjit.ir.analysis.ContextLivenessAnalysis(optPack, effects);
            com.mcfjit.ir.lower.SemanticToCfgLowerer lowerer = new com.mcfjit.ir.lower.SemanticToCfgLowerer(true, true, true)
                    .withCfgInlining(!runtime.config().strictQuota());
            McfBytecodeCompiler compiler = new McfBytecodeCompiler(ABI, McfBytecodeCompiler.DEFAULT_SPLIT_BUDGET_BYTES);
            McfBytecodeCompiler.CompiledFusedArtifact art =
                    compiler.compileFusedMacro(optFn, optPack, lowerer, effects, liveness, runtime, prologueSpec);
            if (verify && art != null) {
                if (art.lowered() != null) {
                    com.mcfjit.ir.verify.IrVerifier.assertValid(art.lowered());
                }
                HiddenClassLoader.verifyBytecode(art.bytecode(), ServerJitManager.class.getClassLoader());
            }
            return art;
        } catch (VirtualMachineError vme) {
            throw vme;
        } catch (com.mcfjit.ir.verify.IrVerifier.IrVerificationException | AssertionError ve) {
            recordVerifyFailure("tier4:" + irFn.id(), ve);
            if (HiddenClassLoader.isGlobalVerifyFailFast()) throw ve;
            return null;
        } catch (Throwable t) {
            LOGGER.debug("Tier-4 single-class compilation declined for {}: {}", irFn.id(), t.toString());
            return null;
        }
    }

    @Nullable
    private ConstPool linkTier4ConstPool(ServerGeneration gen, long t4Gen, ConstPool pool) {
        if (isClosed() || this.activeGeneration != gen || this.tier4Generation.get() != t4Gen) {
            return null;
        }
        boolean[] aborted = new boolean[1];
        ConstPool linkedPool = pool.map(entry -> {
            if (aborted[0] || isClosed() || this.activeGeneration != gen || this.tier4Generation.get() != t4Gen) {
                aborted[0] = true;
                return entry;
            }
            Object linked = CommandDispatchRuntimeOps.linkConstPoolEntry(entry);
            if (linked != entry) return linked;
            linked = ScoreRuntimeOps.linkConstPoolEntry(entry);
            if (linked != entry) return linked;
            linked = SelectorRuntimeOps.linkConstPoolEntry(this.caches, entry);
            if (linked != entry) return linked;
            linked = EntityRuntimeOps.linkConstPoolEntry(this.caches, entry);
            if (linked != entry) return linked;
            linked = BlockRuntimeOps.linkConstPoolEntry(this.caches, entry);
            if (linked != entry) return linked;
            linked = PredicateRuntimeBridge.linkConstPoolEntry(this.caches, entry);
            if (linked != entry) return linked;
            return NbtRuntimeOps.linkConstPoolEntry(this.caches, entry);
        });
        if (aborted[0] || isClosed() || this.activeGeneration != gen || this.tier4Generation.get() != t4Gen) {
            return null;
        }
        return linkedPool;
    }

    @Nullable
    java.lang.invoke.MethodHandle compileTier4Phase2(IrFunction irFn) {
        return compileTier4Phase2(this.activeGeneration, snapshotObjectiveKinds(), this.tier4Generation.get(),
                runtime.currentObjectiveChangeStamp(), irFn);
    }

    @Nullable
    private java.lang.invoke.MethodHandle compileTier4Phase2(
            ServerGeneration gen,
            Map<String, ObjectiveKind> objKinds,
            long t4Gen,
            long objSnapStamp,
            IrFunction irFn
    ) {
        if (isClosed() || gen == null || this.activeGeneration != gen || this.tier4Generation.get() != t4Gen
                || irFn == null) {
            return null;
        }
        try {
            IrPack rawPack = buildTier4ClosurePack(gen, irFn, objKinds);
            Set<String> assumedDummies = IrTraversal.collectAssumedDummyObjectives(rawPack, irFn.id());
            if (!assumedDummies.isEmpty()) {
                tier4AssumedDummyObjectives.addAll(assumedDummies);
                if (runtime.hasObjectiveChangedSince(assumedDummies, objSnapStamp)) {
                    return null;
                }
            }
            boolean verify = isVerifyEnabled();
            IrPack optPack = verify
                    ? com.mcfjit.ir.pass.IrPassPipeline.structuralOnly()
                            .runWithStats(rawPack, irFn.id(), new com.mcfjit.ir.analysis.AnalysisManager(), true).pack()
                    : com.mcfjit.ir.pass.IrPassPipeline.structuralOnly().run(rawPack);
            IrFunction optFn = optPack.function(irFn.id());
            if (optFn == null) {
                return null;
            }
            com.mcfjit.ir.analysis.EffectAnalyzer effects = new com.mcfjit.ir.analysis.EffectAnalyzer(optPack);
            com.mcfjit.ir.analysis.ContextLivenessAnalysis liveness = new com.mcfjit.ir.analysis.ContextLivenessAnalysis(optPack, effects);
            com.mcfjit.ir.lower.SemanticToCfgLowerer lowerer = new com.mcfjit.ir.lower.SemanticToCfgLowerer(true, true, true)
                    .withCfgInlining(!runtime.config().strictQuota());
            com.mcfjit.jit.codegen.McfBytecodeCompiler compiler =
                    new com.mcfjit.jit.codegen.McfBytecodeCompiler(ABI, com.mcfjit.jit.codegen.McfBytecodeCompiler.DEFAULT_SPLIT_BUDGET_BYTES);
            com.mcfjit.jit.codegen.McfBytecodeCompiler.CompiledArtifact art = compiler.compileFunction(
                    optFn, optPack, lowerer, effects, liveness, runtime);
            if (verify) {
                if (art.lowered() != null) {
                    com.mcfjit.ir.verify.IrVerifier.assertValid(art.lowered());
                }
                HiddenClassLoader.verifyBytecode(art.bytecode(), ServerJitManager.class.getClassLoader());
            }
            ConstPool linkedPool = linkTier4ConstPool(gen, t4Gen, art.constPool());
            if (linkedPool == null) {
                return null;
            }
            com.mcfjit.jit.codegen.HiddenClassLoader.LoadedClass loaded =
                    com.mcfjit.jit.codegen.HiddenClassLoader.defineHidden(
                            art.bytecode(), linkedPool, art.entryMethodName(), ABI.macroMethodType());
            return loaded.entryHandle();
        } catch (VirtualMachineError vme) {
            throw vme;
        } catch (com.mcfjit.ir.verify.IrVerifier.IrVerificationException | AssertionError ve) {
            recordVerifyFailure("tier4-p2:" + irFn.id(), ve);
            if (HiddenClassLoader.isGlobalVerifyFailFast()) throw ve;
            return null;
        } catch (Throwable t) {
            LOGGER.debug("Tier-4 Phase-2 compilation declined for {}: {}", irFn.id(), t.toString());
            return null;
        }
    }

    IrPack buildClosurePackForExternalIr(IrFunction rootFn, Map<String, ObjectiveKind> objKinds) {
        return buildLazyClosurePack(this.activeGeneration, rootFn.id(), rootFn, objKinds);
    }

    private IrPack buildTier4ClosurePack(ServerGeneration gen, IrFunction irFn, Map<String, ObjectiveKind> objKinds) {
        IrPack rawPack = buildLazyClosurePack(gen, irFn.id(), irFn, objKinds);
        IrFunction relinked = relinkTier4ParamMacros(irFn, rawPack);
        return relinked == irFn ? rawPack : rawPack.toBuilder().addFunction(relinked).build();
    }

    private static IrFunction relinkTier4ParamMacros(IrFunction fn, IrPack pack) {
        Region updated = relinkTier4ParamMacrosRegion(fn.body(), pack);
        if (updated == fn.body()) {
            return fn;
        }
        return fn.withBody(updated);
    }

    private static Region relinkTier4ParamMacrosRegion(Region region, IrPack pack) {
        boolean changed = false;
        List<IrOp> out = new ArrayList<>(region.ops().size());
        for (IrOp op : region.ops()) {
            if (op instanceof IrOp.Call call && call.target() instanceof Callee.ParamMacro pm) {
                IrFunction callee = pack.function(pm.target());
                if (callee == null || callee.kind() != FunctionKind.STRUCTURED_MACRO) {
                    Callee.DynamicMacro dm = new Callee.DynamicMacro(
                            pm.target(), pm.boundArgNames(), pm.argStorageNs(), pm.argStoragePath(),
                            pm.argEntityTarget(), pm.argEntityPath());
                    out.add(new IrOp.Call(dm, call.args(), call.callSiteId(), call.sourceLine()));
                    changed = true;
                    continue;
                }
            }
            IrOp mapped = op.mapRegions(r -> relinkTier4ParamMacrosRegion(r, pack));
            if (mapped != op) changed = true;
            out.add(mapped);
        }
        return changed ? new Region(out) : region;
    }

    public boolean awaitPendingCompilations(long timeoutMillis) throws InterruptedException {
        return runtime.awaitPendingCompilations(timeoutMillis);
    }

    public boolean isAtSafeStackDepthCap() {
        ActiveFrame top = activeStack.get().peek();
        return top != null && top.state.callDepth >= top.state.safeStackDepth;
    }

    // ---- Reload, Scoreboard Deoptimization (ADR-3 #6), & Close (ADR-7) ----

    public void onReload(@Nullable ServerFunctionLibrary newLibrary) {
        Map<Identifier, CommandFunction<CommandSourceStack>> loadedFns =
                newLibrary != null ? newLibrary.getFunctions() : Map.of();
        Map<Identifier, List<String>> snappedSources = FunctionSourceCapture.snapshotAndPrune(loadedFns.keySet());
        HolderGetter.Provider regLookup = safeReloadableRegistriesLookup(server);
        net.minecraft.core.RegistryAccess.Frozen regAccess = safeRegistryAccess(server);
        RegistryOps<JsonElement> predOps = regAccess != null
                ? RegistryOps.create(JsonOps.INSTANCE, regAccess) : null;
        Mc26ArgUnpacker unpacker = regAccess != null
                ? Mc26ArgUnpacker.forRegistries(regAccess) : Mc26ArgUnpacker.DEFAULT;

        long nextGenId = generationSeq.incrementAndGet();
        ServerGeneration newGen = new ServerGeneration(
                nextGenId, newLibrary, snappedSources,
                new BoundedReadCache<>(2048),
                new BoundedReadCache<>(1024),
                regLookup, predOps,
                new BoundedReadCache<>(1024),
                unpacker,
                new ParseContextCache(),
                new BoundedReadCache<>(8192));

        this.activeGeneration = newGen;
        this.tier4Generation.incrementAndGet();
        tier4AssumedDummyObjectives.clear();
        drainStaleTier4QueuedTasks();
        invalidateObjectiveSnapshotCache();
        this.runtime.reload(new Mc26LazyFunctionProvider(this, newGen));
        this.plainCmdWarmup.clear();
        this.macroCmdWarmup.clear();
        this.caches.clearOnReload();
        this.predicateFastPathProvider.clearCaches();
        this.commandBlockExecutor.onReload();
        PredicateRuntimeBridge.clearThreadLocals();
    }

    /**
     * ADR-3 #6 global runtime assumption deoptimization (backwards-compatible 1-arg overload).
     */
    public void invalidateScoreboardAssumptions(String reason) {
        invalidateScoreboardAssumptions(null, reason);
    }

    /**
     * ADR-3 #6 fine-grained runtime assumption deoptimization triggered by {@code MixinServerScoreboard}
     * whenever an objective is removed or a non-dummy objective is added.
     * {@code rawIrCache} is 100% scoreboard-independent (lifted with neutral {@code Map.of()}), so it
     * never needs eviction on scoreboard mutations and can never be poisoned by in-flight lifts.
     * When {@code objectiveName != null}, invalidates ONLY functions that actually assumed
     * {@code objectiveName} was {@link ObjectiveKind#DUMMY}.
     */
    public void invalidateScoreboardAssumptions(@Nullable String objectiveName, String reason) {
        if (isClosed()) return;
        invalidateObjectiveSnapshotCache();
        this.caches.clearScoreCache();
        this.commandBlockExecutor.onScoreboardAssumptionChanged(objectiveName);
        boolean global = (objectiveName == null || objectiveName.isEmpty());
        int invCount = this.runtime.invalidateObjectiveAssumption(objectiveName, reason);
        boolean tier4Affected = global
                || tier4AssumedDummyObjectives.contains(objectiveName)
                || anyTier4LineMentions(objectiveName);
        if (tier4Affected) {
            this.tier4Generation.incrementAndGet();
            tier4AssumedDummyObjectives.clear();
            drainStaleTier4QueuedTasks();
            this.caches.clearTier4Caches();
        }
        if (global || invCount != 0 || tier4Affected) {
            this.runtime.clearMacroInterceptorHandles();
            ServerGeneration gen = this.activeGeneration;
            if (gen != null) {
                gen.dynamicTargets().clear();
            }
        }
        if (global) {
            this.caches.clearPredicateCaches();
            this.predicateFastPathProvider.clearCaches();
            this.plainCmdWarmup.clear();
            this.macroCmdWarmup.clear();
        }
    }

    private boolean anyTier4LineMentions(String objectiveName) {
        for (Tier4FusedMacroLine<Object> line : this.caches.packratTier4Lines.snapshotValues()) {
            if (line != null && line.template() != null) {
                for (String seg : line.template().segments()) {
                    if (seg != null && seg.contains(objectiveName)) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    /**
     * Invalidates ONLY the cached immutable {@code Map<String, ObjectiveKind>} snapshot
     * (e.g. when a new {@code DUMMY} objective is added) without triggering any deopt!
     */
    public void invalidateObjectiveSnapshotCache() {
        objectiveSnapshotEpoch.incrementAndGet();
        cachedObjectiveSnapshot = null;
    }

    @Override
    public void close() {
        BY_RUNTIME.remove(this.runtime, this);
        this.tier4Generation.incrementAndGet();
        this.runtime.close();
        ThreadPoolExecutor t4Exec;
        synchronized (tier4ExecutorLock) {
            t4Exec = this.tier4CompilerExecutor;
        }
        drainStaleTier4QueuedTasks();
        if (t4Exec != null) {
            List<Runnable> dropped = t4Exec.shutdownNow();
            for (Runnable r : dropped) {
                try {
                    r.run();
                } catch (Throwable ignored) {
                }
            }
            try {
                t4Exec.awaitTermination(2_000L, TimeUnit.MILLISECONDS);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            }
        }
        // P1-34: Await compiler executor termination cleanly BEFORE clearing activeGeneration & caches!
        try {
            this.runtime.awaitExecutorTermination(2_000L);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        }
        invalidateObjectiveSnapshotCache();
        tier4AssumedDummyObjectives.clear();
        this.plainCmdWarmup.clear();
        this.macroCmdWarmup.clear();
        this.compiledSlotKeys.clear();
        this.caches.clearAll();
        this.predicateFastPathProvider.clearCaches();
        this.commandBlockExecutor.close();
        ArrayDeque<ActiveFrame> stack = this.activeStack.get();
        if (stack != null) {
            stack.clear();
        }
        this.activeStack.remove();
        ServerGeneration gen = this.activeGeneration;
        if (gen != null) {
            gen.rawIrCache().clear();
            gen.macroParamSchemas().clear();
            gen.predicateCache().clear();
        }
        this.activeGeneration = createEmptyGeneration(generationSeq.incrementAndGet(), null);
    }

    // ---- CallSiteResolver Delegation ----

    @Override
    public boolean supportsPlainCallSlots() {
        return runtime.supportsPlainCallSlots();
    }

    @Override
    public PlainCallSlot resolvePlainCallSlot(ResourceId target) {
        return runtime.resolvePlainCallSlot(target);
    }

    @Override
    public MutableCallSite resolveDirectCallSite(ResourceId target) {
        return runtime.resolveDirectCallSite(target);
    }

    @Override
    public MutableCallSite resolveMacroCallSite(ResourceId target) {
        return runtime.resolveMacroCallSite(target);
    }

    @Override
    public MutableCallSite resolveTagCallSite(ResourceId tagId) {
        return runtime.resolveTagCallSite(tagId);
    }

    // ---- Entrypoint Execution (MixinServerFunctionManager & MixinFunctionCommand) ----

    /**
     * Top-level entrypoint invoked by {@code MixinServerFunctionManager}.
     * <p>
     * Enforces ADR-2 &amp; ADR-3 parity invariants:
     * <ul>
     *   <li>When {@code Commands.CURRENT_EXECUTION_CONTEXT.get() != null} (including traced contexts
     *       and re-entrant calls such as advancement rewards firing mid-command), returns {@code false}
     *       immediately so Vanilla queues the function onto the active {@link ExecutionContext} instead
     *       of interrupting synchronously!</li>
     *   <li>Wraps JIT execution in balanced {@link Profiler#get()} push/pop matching Vanilla.</li>
     * </ul>
     *
     * @return {@code true} iff JIT handled the call and the Mixin should cancel Vanilla execution.
     */
    public static boolean tryExecuteServerFunctionManagerEntry(
            @Nullable MinecraftServer server,
            @Nullable CommandFunction<CommandSourceStack> function,
            @Nullable CommandSourceStack source
    ) {
        if (function == null || source == null) return false;
        if (function instanceof MacroFunction<?>) {
            // Vanilla ServerFunctionManager.execute calls instantiate(null) which throws for macros.
            return false;
        }
        MinecraftServer effectiveServer = server != null ? server : source.getServer();
        if (effectiveServer == null) return false;
        ScoreRuntimeOps.drainIfActive(effectiveServer.getScoreboard());

        // Re-entrant execution or active tracer: NEVER interrupt synchronously mid-command!
        if (currentVanillaExecutionContext() != null) {
            return false;
        }

        ServerJitManager mgr = getOrCreate(effectiveServer);
        if (!mgr.isEnabled() || mgr.isClosed() || mgr.isAtSafeStackDepthCap()
                || mgr.consumeBypassVanillaExecute(function)) {
            return false;
        }

        ProfilerFiller profiler = Profiler.get();
        profiler.push(() -> "function " + function.id());
        try {
            ExecOutcome outcome = mgr.tryExecuteEntry(function, source, null, source.callback());
            return outcome != ExecOutcome.PRE_EXEC_FALLBACK;
        } finally {
            profiler.pop();
        }
    }

    /**
     * Surgical one-shot bypass consumed by {@link #tryExecuteServerFunctionManagerEntry} when
     * {@link #tryExecuteTagBatch} delegates a single uncompiled/macro member back to Vanilla.
     */
    public boolean consumeBypassVanillaExecute(@Nullable CommandFunction<?> fn) {
        if (fn != null && fn == this.bypassVanillaExecuteFn) {
            this.bypassVanillaExecuteFn = null;
            return true;
        }
        return false;
    }

    /**
     * Batch top-level dispatch for {@code ServerFunctionManager.executeTagFunctions} (e.g.
     * {@code #minecraft:tick} / {@code #minecraft:load} with &ge;2 functions): reuses a single
     * borrowed {@link JitExecState} and immutable {@link CommandSourceStack} across consecutive
     * top-level members while giving each member its own independent Vanilla quota, fork cap,
     * profiler scope, and fault isolation.
     */
    public static boolean tryExecuteServerFunctionManagerTagBatch(
            @Nullable MinecraftServer server,
            @Nullable Collection<CommandFunction<CommandSourceStack>> functions,
            Supplier<CommandSourceStack> gameLoopSenderSupplier,
            BiConsumer<CommandFunction<CommandSourceStack>, CommandSourceStack> vanillaExecuteFallback,
            String tagLabel
    ) {
        if (server == null || functions == null || functions.size() < 2) {
            return false;
        }
        if (currentVanillaExecutionContext() != null) {
            return false;
        }
        ServerJitManager mgr = getOrCreate(server);
        return mgr.tryExecuteTagBatch(functions, gameLoopSenderSupplier, vanillaExecuteFallback, Profiler.get(), tagLabel);
    }

    public boolean tryExecuteTagBatch(
            @Nullable Collection<CommandFunction<CommandSourceStack>> functions,
            Supplier<CommandSourceStack> gameLoopSenderSupplier,
            BiConsumer<CommandFunction<CommandSourceStack>, CommandSourceStack> vanillaExecuteFallback,
            ProfilerFiller profiler,
            String tagLabel
    ) {
        if (functions == null || functions.size() < 2
                || !isEnabled() || isClosed() || isAtSafeStackDepthCap()
                || currentVanillaExecutionContext() != null) {
            return false;
        }
        CommandSourceStack sender = gameLoopSenderSupplier.get();
        if (sender == null) {
            return false;
        }
        ServerLevel level = sender.getLevel();
        if (level == null) {
            return false;
        }
        ScoreRuntimeOps.drainIfActive(level.getScoreboard());

        ServerLevel cachedRespawnLevel = currentRespawnLevel(this.server);
        BlockPos cachedSpawnPos = currentSpawnPos(this.server, cachedRespawnLevel != null ? cachedRespawnLevel : level);
        Vec3 pos = sender.getPosition();
        Vec2 rot = sender.getRotation();
        int ctxFlags = sender.getAnchor() == EntityAnchorArgument.Anchor.EYES
                ? AnchorKind.EYES.flagBit() : AnchorKind.FEET.flagBit();

        JitExecState state = borrowState(level, sender, null);
        ArrayDeque<ActiveFrame> stack = activeStack.get();
        ActiveFrame batchFrame = stack.peek();

        profiler.push(() -> tagLabel);
        try {
            boolean first = true;
            for (CommandFunction<CommandSourceStack> fn : functions) {
                if (fn == null) {
                    continue;
                }
                if (!first) {
                    if (state.spillDepth > 0) {
                        ScoreRuntimeOps.drainPendingSpillsForState(state);
                    }
                    if (state.executionContext instanceof ExecutionContext<?> ec
                            && (batchFrame == null || ec != batchFrame.savedVanillaCtx())) {
                        CommandDispatchRuntimeOps.drainAndCloseOwnedContext(
                                ec, state, batchFrame != null ? batchFrame.savedVanillaCtx() : null);
                        state.executionContext = null;
                    }
                    ServerLevel curLevel = currentRespawnLevel(this.server);
                    BlockPos curSpawnPos = currentSpawnPos(this.server, curLevel != null ? curLevel : level);
                    if (curLevel != cachedRespawnLevel || !Objects.equals(curSpawnPos, cachedSpawnPos)) {
                        CommandSourceStack refreshed = gameLoopSenderSupplier.get();
                        if (refreshed != null && refreshed.getLevel() != null) {
                            sender = refreshed;
                            level = refreshed.getLevel();
                            cachedRespawnLevel = curLevel;
                            cachedSpawnPos = curSpawnPos;
                            pos = sender.getPosition();
                            rot = sender.getRotation();
                            ctxFlags = sender.getAnchor() == EntityAnchorArgument.Anchor.EYES
                                    ? AnchorKind.EYES.flagBit() : AnchorKind.FEET.flagBit();
                        }
                    }
                }
                first = false;

                if (fn instanceof MacroFunction<?> || !isEnabled() || isClosed()
                        || currentVanillaExecutionContext() != null) {
                    runBatchMemberVanillaFallback(stack, batchFrame, fn, sender, vanillaExecuteFallback);
                    continue;
                }

                totalEntryInvocations.increment();
                ResourceId fnId = toResourceId(fn.id());
                TieredCallSiteRuntime.Tier tier = runtime.tierOf(fnId, false);
                if (tier == TieredCallSiteRuntime.Tier.FAILED_FALLBACK
                        || tier == TieredCallSiteRuntime.Tier.TIER_1_COMPILING) {
                    tier0VanillaInvocations.increment();
                    runBatchMemberVanillaFallback(stack, batchFrame, fn, sender, vanillaExecuteFallback);
                    continue;
                }

                int quota = (level.getGameRules() != null)
                        ? level.getGameRules().get(GameRules.MAX_COMMAND_SEQUENCE_LENGTH) : 65536;
                int forks = (level.getGameRules() != null)
                        ? level.getGameRules().get(GameRules.MAX_COMMAND_FORKS) : 65536;
                state.resetForNextBatchMember(quota, forks, sender);

                profiler.push(() -> "function " + fn.id());
                ExecOutcome outcome;
                try {
                    if (state.remainingQuota <= 0) {
                        outcome = ExecOutcome.EXECUTED_OK;
                    } else {
                        state.remainingQuota--;
                        outcome = runtime.tryExecute(
                                fnId, state, level, sender.getEntity(),
                                pos.x, pos.y, pos.z, rot.y, rot.x, ctxFlags);
                    }
                } finally {
                    profiler.pop();
                }

                if (outcome == ExecOutcome.PRE_EXEC_FALLBACK) {
                    tier0VanillaInvocations.increment();
                    runBatchMemberVanillaFallback(stack, batchFrame, fn, sender, vanillaExecuteFallback);
                } else {
                    jitEntryInvocations.increment();
                }
            }
            return true;
        } finally {
            profiler.pop();
            releaseState(state, null);
        }
    }

    private void runBatchMemberVanillaFallback(
            ArrayDeque<ActiveFrame> stack,
            @Nullable ActiveFrame batchFrame,
            CommandFunction<CommandSourceStack> fn,
            CommandSourceStack sender,
            BiConsumer<CommandFunction<CommandSourceStack>, CommandSourceStack> vanillaExecuteFallback
    ) {
        boolean popped = false;
        if (batchFrame != null && stack.peek() == batchFrame) {
            stack.pop();
            popped = true;
        }
        CommandFunction<?> prevBypass = this.bypassVanillaExecuteFn;
        this.bypassVanillaExecuteFn = fn;
        try {
            vanillaExecuteFallback.accept(fn, sender);
        } finally {
            this.bypassVanillaExecuteFn = prevBypass;
            if (popped) {
                stack.push(batchFrame);
            }
        }
    }

    @Nullable
    private static ServerLevel currentRespawnLevel(@Nullable MinecraftServer srv) {
        if (srv == null) return null;
        try {
            return srv.findRespawnDimension();
        } catch (NullPointerException ignored) {
            return null;
        }
    }

    @Nullable
    private static BlockPos currentSpawnPos(@Nullable MinecraftServer srv, @Nullable ServerLevel level) {
        try {
            //? if >=26.4 {
            if (level == null) return null;
            var rd = level.getRespawnData();
            return rd != null ? rd.pos() : null;
            //? } else {
            //if (srv == null) return null;
            //var rd = srv.getRespawnData();
            //return rd != null ? rd.pos() : null;
            //? }
        } catch (NullPointerException ignored) {
            return null;
        }
    }

    /**
     * Pre-cancellation gate invoked by {@code MixinFunctionCommand.instantiateAndQueueFunctions}
     * (P0-11 &amp; MC26-H3).
     * <p>
     * Validates macro arguments strictly BEFORE cancelling Vanilla so missing/invalid args throw
     * exact Vanilla {@code FunctionInstantiationException} / {@code CommandSyntaxException}, and
     * filters cold 1-shot functions via bounded warmup counters so cold calls run directly in
     * Vanilla without cancelling, allocating lambdas, or creating {@code MutableCallSite} slots!
     */
    @Nullable
    public PreparedCall prepareFunctionCommandCall(
            CommandFunction<CommandSourceStack> mcFn,
            boolean isMacroCall,
            @Nullable CompoundTag arguments
    ) {
        if (!isEnabled() || isClosed() || mcFn == null || isAtSafeStackDepthCap()) {
            return null;
        }
        totalEntryInvocations.increment();
        ResourceId fnId = toResourceId(mcFn.id());

        TieredCallSiteRuntime.Tier cur = runtime.tierOf(fnId, isMacroCall);
        if (cur == TieredCallSiteRuntime.Tier.FAILED_FALLBACK
                || cur == TieredCallSiteRuntime.Tier.TIER_1_COMPILING) {
            tier0VanillaInvocations.increment();
            return null;
        }

        if (isMacroCall && !hasAllRequiredMacroParams(mcFn, arguments)) {
            return null;
        }

        if (cur == TieredCallSiteRuntime.Tier.TIER_1_COMPILED
                || cur == TieredCallSiteRuntime.Tier.TIER_2_SPECIALIZED) {
            Object[] bound = null;
            List<MacroParamSchema> boundParams = null;
            if (isMacroCall) {
                List<MacroParamSchema> params = runtime.compiledMacroParams(fnId);
                if (params == null) {
                    tier0VanillaInvocations.increment();
                    return null;
                }
                bound = bindCompoundToMacroArgsStrict(params, arguments);
                if (bound == null) {
                    tier0VanillaInvocations.increment();
                    return null;
                }
                boundParams = params;
            }
            return new PreparedCall(fnId, isMacroCall, bound, boundParams);
        }

        // Cold TIER_0_FALLBACK: filter 1-shot cold functions cleanly without creating MutableCallSite slots
        BoundedReadCache<ResourceId, AtomicInteger> warmupCache = isMacroCall ? macroCmdWarmup : plainCmdWarmup;
        AtomicInteger counter = warmupCache.get(fnId);
        if (counter == null) {
            counter = warmupCache.computeIfAbsent(fnId, k -> new AtomicInteger(0));
        }
        int count = counter.incrementAndGet();
        if (count < T1_THRESHOLD) {
            tier0VanillaInvocations.increment();
            return null;
        }

        int estOps = Mc26FunctionLifter.estimateClosureCompileCost(
                mcFn, activeGeneration.rawSources().get(caches.toMcId(fnId)));
        if (estOps < 0) {
            tier0VanillaInvocations.increment();
            return null;
        }

        if (estOps > runtime.asyncCompileOpThreshold()) {
            // Trigger non-blocking async compilation directly via TieredCallSiteRuntime without cancelling Vanilla!
            runtime.requestAsyncCompile(fnId, isMacroCall);
            tier0VanillaInvocations.increment();
            return null;
        }

        // Small hot function: compile synchronously via TieredCallSiteRuntime
        try {
            runtime.compileNow(fnId, isMacroCall);
        } catch (IllegalStateException compileRejected) {
            tier0VanillaInvocations.increment();
            return null;
        }
        Object[] bound = null;
        List<MacroParamSchema> boundParams = null;
        if (isMacroCall) {
            List<MacroParamSchema> params = runtime.compiledMacroParams(fnId);
            if (params == null) {
                tier0VanillaInvocations.increment();
                return null;
            }
            bound = bindCompoundToMacroArgsStrict(params, arguments);
            if (bound == null) {
                tier0VanillaInvocations.increment();
                return null;
            }
            boundParams = params;
        }
        return new PreparedCall(fnId, isMacroCall, bound, boundParams);
    }

    /**
     * Unified whole-function atomic Tier-4 macro dispatch (B3 + B4):
     * hot lock-free single-class execution, single-parse atomic warmup executing learned chains
     * directly (ZERO throwaway per-line {@link Tier4FusedMacroLine} compilations), and automatic
     * Packrat {@code MemoTable} release once discovery ends.
     */
    @Nullable
    private ExecOutcome tryExecuteWholeFunctionTier4(
            ResourceId fnId,
            @Nullable Tier4FusedMacroFunction<Object> preResolvedFnTier4,
            Object[] boundArgs,
            JitExecState state,
            ServerLevel level,
            Entity executor,
            double x, double y, double z,
            float yaw, float pitch,
            int ctxFlags,
            @Nullable CommandSourceStack fallbackPermSource
    ) {
        if (boundArgs == null || state == null || level == null) {
            return null;
        }
        ScoreRuntimeOps.drainIfActive(level.getScoreboard());
        Tier4FusedMacroFunction<Object> fnTier4 =
                preResolvedFnTier4 != null ? preResolvedFnTier4 : getOrCreateTier4MacroFunction(fnId);
        if (fnTier4 == null) {
            return null;
        }
        CommandSourceStack permCss;
        if (fallbackPermSource == null
                && state.cachedPermBaseRef == state.baseSource
                && state.cachedEffectivePermSource instanceof CommandSourceStack cachedEff) {
            permCss = cachedEff;
        } else {
            CommandSourceStack fallbackBase = fallbackPermSource != null
                    ? fallbackPermSource
                    : (state.baseSource instanceof CommandSourceStack b ? b : null);
            CommandSourceStack effPermSource =
                    CommandDispatchRuntimeOps.resolveEffectiveCommandParseSource(state, server, fallbackBase, caches);
            permCss = effPermSource != null ? effPermSource : fallbackBase;
        }
        Object parseSource = permCss != null
                ? cachedParseContext(permCss)
                : CommandDispatchRuntimeOps.toParseSource(this, level, null);
        if (parseSource == null) {
            return null;
        }
        final int savedSpillDepth = state.spillDepth;
        boolean hit;
        try {
            hit = (permCss != null && permCss == state.cachedEffectivePermSource)
                    ? fnTier4.tryExecuteFusedWithPermKey(
                            parseSource, state.cachedEffectivePermKey, boundArgs,
                            state, level, executor, x, y, z, yaw, pitch, ctxFlags)
                    : fnTier4.tryExecuteFused(
                            parseSource, boundArgs, state, level, executor, x, y, z, yaw, pitch, ctxFlags);
        } catch (VirtualMachineError vme) {
            throw vme;
        } catch (Throwable t) {
            if (state.spillDepth > savedSpillDepth && state.spillDrainHook != null) {
                state.spillDrainHook.drainPendingSpillsForState(state);
            }
            LOGGER.error("Tier-4 macro execution error in {}, isolating mid-exec failure", fnId, t);
            return ExecOutcome.MID_EXEC_FAILED;
        }
        if (hit) {
            packratTier4Hits.increment();
            return ExecOutcome.EXECUTED_OK;
        }
        return tryExecuteWholeFunctionTier4Slow(
                fnId, fnTier4, parseSource, boundArgs, state, level, executor, x, y, z, yaw, pitch, ctxFlags);
    }

    @Nullable
    private CommandSourceStack resolveDirectPermSource(JitExecState state) {
        CommandSourceStack fallbackBase = (state != null && state.baseSource instanceof CommandSourceStack b) ? b : null;
        CommandSourceStack eff = CommandDispatchRuntimeOps.resolveEffectiveCommandParseSource(
                state, server, fallbackBase, caches);
        return eff != null ? eff : fallbackBase;
    }

    private void handleDirectTier4Exception(ResourceId fnId, JitExecState state, Throwable t) throws Throwable {
        if (TieredCallSiteRuntime.isCalleeExecutionFailure(t)) {
            throw t;
        }
        if (state != null && state.spillDepth > 0 && state.spillDrainHook != null) {
            state.spillDrainHook.drainPendingSpillsForState(state);
        }
        runtime.resetDirectMacroCallSite(fnId);
        LOGGER.error("Tier-4 direct macro execution error in {}, isolating mid-exec failure", fnId, t);
        throw TieredCallSiteRuntime.newCalleeExecutionFailure(t);
    }

    /**
     * Binds stabilized 1-shape ({@link DirectTier4Mono}) or 2-shape ({@link DirectTier4Bi}) whole-function
     * Tier-4 macros directly onto the macro {@link MutableCallSite}.
     */
    private void onTier4WholeFunctionShapePublished(
            ResourceId fnId,
            Tier4FusedMacroFunction<Object> fnTier4,
            ServerGeneration expectedGen,
            long expectedTier4Gen,
            long expectedRuntimeGen,
            Object scopeCacheKey
    ) {
        if (isClosed()
                || this.activeGeneration != expectedGen
                || this.tier4Generation.get() != expectedTier4Gen
                || runtime.reloadGeneration() != expectedRuntimeGen) {
            return;
        }
        Tier4FusedMacroFunction.DirectShapeSnapshot<Object> snap =
                fnTier4.directZeroStringifySnapshot(scopeCacheKey);
        if (snap == null || snap.invokers().isEmpty() || snap.invokers().size() > 2) {
            runtime.resetDirectMacroCallSite(fnId);
            return;
        }
        List<FusedMacroInvoker<Object>> invokers = snap.invokers();
        Object expectedPermKey = snap.permKey();
        CommandSourceStack fnComp = CommandDispatchRuntimeOps.createFunctionCompileSource(server, caches);
        Object fnCompParse = (fnComp != null) ? cachedParseContext(fnComp) : null;
        if (invokers.size() == 1) {
            FusedMacroInvoker<Object> inv0 = invokers.get(0);
            runtime.installDirectMacroCallSite(fnId, expectedRuntimeGen, fallback ->
                    MH_DIRECT_TIER4_MONO.bindTo(new DirectTier4Mono(
                            this, fnId, fnTier4, expectedPermKey, fnComp, fnCompParse, inv0, fallback)));
        } else {
            FusedMacroInvoker<Object> inv0 = invokers.get(0);
            FusedMacroInvoker<Object> inv1 = invokers.get(1);
            runtime.installDirectMacroCallSite(fnId, expectedRuntimeGen, fallback ->
                    MH_DIRECT_TIER4_BI.bindTo(new DirectTier4Bi(
                            this, fnId, fnTier4, expectedPermKey, fnComp, fnCompParse, inv0, inv1, fallback)));
        }
    }

    @Nullable
    private ExecOutcome tryExecuteWholeFunctionTier4Slow(
            ResourceId fnId,
            Tier4FusedMacroFunction<Object> fnTier4,
            Object parseSource,
            Object[] boundArgs,
            JitExecState state,
            ServerLevel level,
            Entity executor,
            double x, double y, double z,
            float yaw, float pitch,
            int ctxFlags
    ) {
        if (fnTier4.needsDiscovery(parseSource)) {
            Tier4FusedMacroFunction.AtomicEvalResult<Object> res =
                    fnTier4.instantiateAndLearnFromRawArgs(parseSource, boundArgs);
            if (res.succeeded()) {
                final int savedSpillDepth = state.spillDepth;
                try {
                    CommandDispatchRuntimeOps.executeLearnedTier4Chains(
                            state, level, executor, x, y, z, yaw, pitch, ctxFlags, res.chains());
                    return ExecOutcome.EXECUTED_OK;
                } catch (VirtualMachineError vme) {
                    throw vme;
                } catch (Throwable t) {
                    if (state.spillDepth > savedSpillDepth && state.spillDrainHook != null) {
                        state.spillDrainHook.drainPendingSpillsForState(state);
                    }
                    LOGGER.error("Tier-4 warmup chain execution error in {}, isolating mid-exec failure", fnId, t);
                    return ExecOutcome.MID_EXEC_FAILED;
                }
            }
            return ExecOutcome.PRE_EXEC_FALLBACK;
        }
        if (fnTier4.isPermanentlyRetired()) {
            runtime.detachMacroInterceptor(fnId);
        } else if (runtime.hasDirectMacroOverride(fnId) && fnTier4.stats().hasMegamorphicLine()) {
            runtime.resetDirectMacroCallSite(fnId);
        }
        fnTier4.releaseFallbackState(parseSource);
        return null;
    }

    /**
     * Executes a {@link PreparedCall} queued by {@code MixinFunctionCommand}, aligning entry quota
     * with Vanilla {@code CallFunction.execute}'s {@code incrementCost()} when {@code deductEntryQuota} is true.
     */
    public ExecOutcome executePreparedCall(
            PreparedCall call,
            CommandSourceStack source,
            @Nullable CompoundTag macroArgsTag,
            @Nullable CommandResultCallback callback,
            @Nullable Frame returnParentFrame,
            @Nullable ExecutionContext<?> enclosingContext,
            boolean deductEntryQuota
    ) {
        if (!isEnabled() || isClosed() || call == null || source == null || isAtSafeStackDepthCap()) {
            return ExecOutcome.PRE_EXEC_FALLBACK;
        }
        if (enclosingContext != null && enclosingContext.tracer() != null) {
            return ExecOutcome.PRE_EXEC_FALLBACK;
        }

        ResourceId fnId = call.fnId();
        boolean isMacro = call.isMacro();
        ServerLevel level = source.getLevel();
        if (level != null) {
            ScoreRuntimeOps.drainIfActive(level.getScoreboard());
        }
        Entity executor = source.getEntity();
        Vec3 pos = source.getPosition();
        Vec2 rot = source.getRotation();
        int ctxFlags = source.getAnchor() == EntityAnchorArgument.Anchor.EYES
                ? AnchorKind.EYES.flagBit()
                : AnchorKind.FEET.flagBit();

        ExecutionContext<?> effectiveCtx = enclosingContext != null
                ? enclosingContext
                : currentVanillaExecutionContext();
        JitExecState state = borrowState(level, source, effectiveCtx);
        boolean deducted = false;
        try {
            if (state.remainingQuota <= 0) {
                return ExecOutcome.EXECUTED_OK;
            }
            if (deductEntryQuota) {
                state.remainingQuota--;
                deducted = true;
            }
            ExecOutcome outcome;
            if (isMacro) {
                Object[] args = call.preparedMacroArgs();
                List<MacroParamSchema> expectedParams = call.preparedMacroParams();
                if (args == null) {
                    List<MacroParamSchema> params = resolveMacroParamSchema(fnId, false);
                    if (params != null) {
                        args = bindCompoundToMacroArgsStrict(params, macroArgsTag);
                        if (args == null) {
                            if (deducted) state.remainingQuota++;
                            tier0VanillaInvocations.increment();
                            return ExecOutcome.PRE_EXEC_FALLBACK;
                        }
                        expectedParams = params;
                    } else if (runtime.tierOf(fnId, true) != TieredCallSiteRuntime.Tier.TIER_0_FALLBACK) {
                        if (deducted) state.remainingQuota++;
                        tier0VanillaInvocations.increment();
                        return ExecOutcome.PRE_EXEC_FALLBACK;
                    }
                }
                // Wave R4 Whole-Function Atomic Tier-4 Fast Path (B3 + B4)
                if (args != null) {
                    ExecOutcome tier4Out = tryExecuteWholeFunctionTier4(
                            fnId, null, args, state, level, executor,
                            pos.x, pos.y, pos.z, rot.y, rot.x, ctxFlags, source);
                    outcome = tier4Out != null
                            ? tier4Out
                            : runtime.tryExecuteMacroPrevalidated(fnId, state, level, executor,
                                    pos.x, pos.y, pos.z, rot.y, rot.x, ctxFlags, args, expectedParams);
                } else {
                    outcome = runtime.tryExecuteMacro(fnId, state, level, executor,
                            pos.x, pos.y, pos.z, rot.y, rot.x, ctxFlags, null);
                }
            } else {
                outcome = runtime.tryExecute(fnId, state, level, executor,
                        pos.x, pos.y, pos.z, rot.y, rot.x, ctxFlags);
            }

            if (outcome == ExecOutcome.PRE_EXEC_FALLBACK) {
                if (deducted) state.remainingQuota++;
                tier0VanillaInvocations.increment();
                return ExecOutcome.PRE_EXEC_FALLBACK;
            }

            jitEntryInvocations.increment();
            if (outcome == ExecOutcome.EXECUTED_OK && state.hasReturned) {
                if (callback != null && callback != CommandResultCallback.EMPTY) {
                    callback.onResult(state.returnSuccess, state.returnValue);
                }
                if (returnParentFrame != null) {
                    returnParentFrame.discard();
                }
            }
            return outcome;
        } finally {
            releaseState(state, effectiveCtx);
        }
    }

    /**
     * Attempts to execute {@code fn} via {@link TieredCallSiteRuntime}, aligning entry quota cost
     * with Vanilla {@code CallFunction.execute} (deducts 1 on actual JIT entry; never double-charges
     * on {@link ExecOutcome#PRE_EXEC_FALLBACK} and never re-executes on {@link ExecOutcome#MID_EXEC_FAILED}).
     */
    public ExecOutcome tryExecuteEntry(
            CommandFunction<CommandSourceStack> fn,
            CommandSourceStack source,
            @Nullable CompoundTag macroArgsTag,
            @Nullable CommandResultCallback callback
    ) {
        return tryExecuteEntry(fn, source, macroArgsTag, callback, null, null);
    }

    public ExecOutcome tryExecuteEntry(
            CommandFunction<CommandSourceStack> fn,
            CommandSourceStack source,
            @Nullable CompoundTag macroArgsTag,
            @Nullable CommandResultCallback callback,
            @Nullable Frame returnParentFrame,
            @Nullable ExecutionContext<?> enclosingContext
    ) {
        if (!isEnabled() || isClosed() || fn == null || source == null || isAtSafeStackDepthCap()) {
            return ExecOutcome.PRE_EXEC_FALLBACK;
        }
        if (enclosingContext != null && enclosingContext.tracer() != null) {
            return ExecOutcome.PRE_EXEC_FALLBACK;
        }
        totalEntryInvocations.increment();

        // Plain functions invoked with macro args MUST use plain slots, never poisoning macroSlots!
        boolean isMacroCall = (macroArgsTag != null) && (fn instanceof MacroFunction<?>);
        ResourceId fnId = toResourceId(fn.id());

        TieredCallSiteRuntime.Tier tier = runtime.tierOf(fnId, isMacroCall);
        if (tier == TieredCallSiteRuntime.Tier.FAILED_FALLBACK
                || tier == TieredCallSiteRuntime.Tier.TIER_1_COMPILING) {
            tier0VanillaInvocations.increment();
            return ExecOutcome.PRE_EXEC_FALLBACK;
        }

        boolean slotCompiled = (tier == TieredCallSiteRuntime.Tier.TIER_1_COMPILED
                || tier == TieredCallSiteRuntime.Tier.TIER_2_SPECIALIZED);
        Object[] boundArgs = null;
        List<MacroParamSchema> boundParams = null;
        if (isMacroCall) {
            List<MacroParamSchema> schema = resolveMacroParamSchema(fnId, slotCompiled);
            if (schema != null) {
                boundArgs = bindCompoundToMacroArgsStrict(schema, macroArgsTag);
                if (boundArgs == null) {
                    tier0VanillaInvocations.increment();
                    return ExecOutcome.PRE_EXEC_FALLBACK;
                }
                boundParams = schema;
            } else if (slotCompiled) {
                tier0VanillaInvocations.increment();
                return ExecOutcome.PRE_EXEC_FALLBACK;
            }
        }

        ServerLevel level = source.getLevel();
        if (level != null) {
            ScoreRuntimeOps.drainIfActive(level.getScoreboard());
        }
        Entity executor = source.getEntity();
        Vec3 pos = source.getPosition();
        Vec2 rot = source.getRotation();
        int ctxFlags = source.getAnchor() == EntityAnchorArgument.Anchor.EYES
                ? AnchorKind.EYES.flagBit()
                : AnchorKind.FEET.flagBit();

        ExecutionContext<?> effectiveCtx = enclosingContext != null
                ? enclosingContext
                : currentVanillaExecutionContext();
        JitExecState state = borrowState(level, source, effectiveCtx);
        try {
            if (state.remainingQuota <= 0) {
                return ExecOutcome.EXECUTED_OK;
            }
            // Align top-level entry quota cost with Vanilla CallFunction.execute (incrementCost = -1)
            state.remainingQuota--;

            ExecOutcome outcome;
            if (isMacroCall) {
                if (boundArgs != null) {
                    ExecOutcome tier4Out = tryExecuteWholeFunctionTier4(
                            fnId, null, boundArgs, state, level, executor,
                            pos.x, pos.y, pos.z, rot.y, rot.x, ctxFlags, source);
                    outcome = tier4Out != null
                            ? tier4Out
                            : runtime.tryExecuteMacroPrevalidated(fnId, state, level, executor,
                                    pos.x, pos.y, pos.z, rot.y, rot.x, ctxFlags, boundArgs, boundParams);
                } else {
                    outcome = runtime.tryExecuteMacro(fnId, state, level, executor,
                            pos.x, pos.y, pos.z, rot.y, rot.x, ctxFlags, null);
                }
            } else {
                outcome = runtime.tryExecute(fnId, state, level, executor,
                        pos.x, pos.y, pos.z, rot.y, rot.x, ctxFlags);
            }

            if (outcome == ExecOutcome.PRE_EXEC_FALLBACK) {
                // Restore entry quota so Vanilla CallFunction.execute charges it exactly once
                state.remainingQuota++;
                tier0VanillaInvocations.increment();
                return ExecOutcome.PRE_EXEC_FALLBACK;
            }

            jitEntryInvocations.increment();
            if (outcome == ExecOutcome.EXECUTED_OK && state.hasReturned) {
                if (callback != null && callback != CommandResultCallback.EMPTY) {
                    callback.onResult(state.returnSuccess, state.returnValue);
                }
                if (returnParentFrame != null) {
                    returnParentFrame.discard();
                }
            }
            return outcome;
        } finally {
            releaseState(state, effectiveCtx);
        }
    }

    // ---- Direct Runtime Invocation (Dynamic Macros, Macro Template Lines, #Tags, `if function`) ----

    public ExecOutcome tryInvokeFromRuntime(
            ResourceId fnId,
            JitExecState state,
            ServerLevel level,
            Entity executor,
            double x, double y, double z,
            float yaw, float pitch,
            int ctxFlags,
            @Nullable CompoundTag macroArgsTag
    ) {
        return tryInvokeFromRuntime(fnId, state, level, executor, x, y, z, yaw, pitch, ctxFlags, macroArgsTag,
                null, null, false, false);
    }

    public ExecOutcome tryInvokeFromRuntime(
            ResourceId fnId,
            JitExecState state,
            ServerLevel level,
            Entity executor,
            double x, double y, double z,
            float yaw, float pitch,
            int ctxFlags,
            @Nullable CompoundTag macroArgsTag,
            @Nullable String storeHolder,
            @Nullable String storeObj,
            boolean storeSuccessMode
    ) {
        return tryInvokeFromRuntime(fnId, state, level, executor, x, y, z, yaw, pitch, ctxFlags, macroArgsTag,
                storeHolder, storeObj, storeSuccessMode, false);
    }

    public ExecOutcome tryInvokeFromRuntime(
            ResourceId fnId,
            JitExecState state,
            ServerLevel level,
            Entity executor,
            double x, double y, double z,
            float yaw, float pitch,
            int ctxFlags,
            @Nullable CompoundTag macroArgsTag,
            @Nullable String storeHolder,
            @Nullable String storeObj,
            boolean storeSuccessMode,
            boolean propagateReturnToState
    ) {
        return tryInvokeFromRuntime(fnId, state, level, executor, x, y, z, yaw, pitch, ctxFlags,
                macroArgsTag, storeHolder, storeObj, storeSuccessMode, propagateReturnToState, false);
    }

    public ExecOutcome tryInvokeFromRuntime(
            ResourceId fnId,
            JitExecState state,
            ServerLevel level,
            Entity executor,
            double x, double y, double z,
            float yaw, float pitch,
            int ctxFlags,
            @Nullable CompoundTag macroArgsTag,
            @Nullable String storeHolder,
            @Nullable String storeObj,
            boolean storeSuccessMode,
            boolean propagateReturnToState,
            boolean borrowSafeMacroArgs
    ) {
        if (!isEnabled() || isClosed() || fnId == null || state == null) {
            return ExecOutcome.PRE_EXEC_FALLBACK;
        }
        if (level != null) {
            ScoreRuntimeOps.drainIfActive(level.getScoreboard());
        }
        if (state.callDepth >= state.safeStackDepth) {
            return ExecOutcome.PRE_EXEC_FALLBACK;
        }
        boolean hasArgs = macroArgsTag != null;

        // Hot fast-path: check already-compiled macro/plain tier BEFORE any objective snapshot or library lookup!
        boolean targetIsMacro;
        TieredCallSiteRuntime.Tier fastTier;
        if (hasArgs) {
            TieredCallSiteRuntime.Tier mTier = runtime.tierOf(fnId, true);
            if (mTier == TieredCallSiteRuntime.Tier.TIER_1_COMPILED
                    || mTier == TieredCallSiteRuntime.Tier.TIER_2_SPECIALIZED) {
                targetIsMacro = true;
                fastTier = mTier;
            } else {
                TieredCallSiteRuntime.Tier pTier = runtime.tierOf(fnId, false);
                if (pTier == TieredCallSiteRuntime.Tier.TIER_1_COMPILED
                        || pTier == TieredCallSiteRuntime.Tier.TIER_2_SPECIALIZED) {
                    targetIsMacro = false;
                    fastTier = pTier;
                } else {
                    targetIsMacro = resolveIsMacroTargetCold(fnId, true);
                    fastTier = runtime.tierOf(fnId, targetIsMacro);
                }
            }
        } else {
            targetIsMacro = false;
            fastTier = runtime.tierOf(fnId, false);
        }

        if (fastTier == TieredCallSiteRuntime.Tier.FAILED_FALLBACK
                || fastTier == TieredCallSiteRuntime.Tier.TIER_1_COMPILING) {
            return ExecOutcome.PRE_EXEC_FALLBACK;
        }

        boolean slotCompiled = (fastTier == TieredCallSiteRuntime.Tier.TIER_1_COMPILED
                || fastTier == TieredCallSiteRuntime.Tier.TIER_2_SPECIALIZED);
        Object[] boundArgs = null;
        List<MacroParamSchema> boundParams = null;
        if (targetIsMacro) {
            if (!hasArgs) return ExecOutcome.PRE_EXEC_FALLBACK;
            List<MacroParamSchema> schema = resolveMacroParamSchema(fnId, slotCompiled);
            if (schema != null) {
                boundArgs = bindCompoundToMacroArgsStrict(schema, macroArgsTag, borrowSafeMacroArgs);
                if (boundArgs == null) {
                    return ExecOutcome.PRE_EXEC_FALLBACK;
                }
                boundParams = schema;
            } else if (slotCompiled) {
                return ExecOutcome.PRE_EXEC_FALLBACK;
            }
        }
        if (state.remainingQuota <= 0) {
            return ExecOutcome.EXECUTED_OK;
        }

        boolean savedHasRet = state.hasReturned;
        boolean savedRetSucc = state.returnSuccess;
        int savedRetVal = state.returnValue;
        state.hasReturned = false;
        state.returnSuccess = false;
        state.returnValue = 0;

        state.callDepth++;
        ExecOutcome outcome = null;
        try {
            if (targetIsMacro) {
                if (boundArgs != null) {
                    outcome = tryExecuteWholeFunctionTier4(
                            fnId, null, boundArgs, state, level, executor,
                            x, y, z, yaw, pitch, ctxFlags, null);
                }
                if (outcome == null) {
                    outcome = boundArgs != null
                            ? runtime.tryExecuteMacroPrevalidated(fnId, state, level, executor,
                                    x, y, z, yaw, pitch, ctxFlags, boundArgs, boundParams)
                            : runtime.tryExecuteMacro(fnId, state, level, executor,
                                    x, y, z, yaw, pitch, ctxFlags, null);
                }
            } else {
                outcome = runtime.tryExecute(fnId, state, level, executor,
                        x, y, z, yaw, pitch, ctxFlags);
            }
        } finally {
            state.callDepth--;
        }

        if (outcome == ExecOutcome.EXECUTED_OK) {
            boolean didReturn = state.hasReturned;
            boolean retSucc = state.returnSuccess;
            int retVal = state.returnValue;
            state.lastSuccess = didReturn && retSucc;
            state.lastResult = didReturn ? retVal : 0;
            if (propagateReturnToState) {
                state.hasReturned = didReturn;
                state.returnSuccess = didReturn && retSucc;
                state.returnValue = didReturn ? retVal : 0;
            } else {
                state.hasReturned = savedHasRet;
                state.returnSuccess = savedRetSucc;
                state.returnValue = savedRetVal;
            }
            if (didReturn && storeHolder != null) {
                ScoreRuntimeOps.setNamedScore(level, storeHolder, storeObj,
                        storeSuccessMode ? (retSucc ? 1 : 0) : retVal);
            }
            return ExecOutcome.EXECUTED_OK;
        }

        if (propagateReturnToState && outcome == ExecOutcome.MID_EXEC_FAILED) {
            state.hasReturned = false;
            state.returnSuccess = false;
            state.returnValue = 0;
        } else {
            state.hasReturned = savedHasRet;
            state.returnSuccess = savedRetSucc;
            state.returnValue = savedRetVal;
        }
        return outcome;
    }

    int dynamicTargetCacheSize() {
        return activeGeneration.dynamicTargets().size();
    }

    /**
     * O(1) string-keyed fast-path dispatch for Layer-2 dynamic function calls ({@code $function ns:$(var)}).
     */
    public ExecOutcome tryInvokeDynamicFunction(
            String targetIdStr,
            JitExecState state,
            ServerLevel level,
            Entity executor,
            double x, double y, double z,
            float yaw, float pitch,
            int ctxFlags,
            @Nullable CompoundTag macroArgsTag
    ) {
        if (!isEnabled() || isClosed() || targetIdStr == null || state == null) {
            return ExecOutcome.PRE_EXEC_FALLBACK;
        }
        if (level != null) {
            ScoreRuntimeOps.drainIfActive(level.getScoreboard());
        }
        if (state.callDepth >= state.safeStackDepth) {
            return ExecOutcome.PRE_EXEC_FALLBACK;
        }
        ServerGeneration gen = this.activeGeneration;
        ResolvedDynamicTarget cached = gen.dynamicTargets().get(targetIdStr);
        long curGen = runtime.reloadGeneration();
        boolean hasArgs = macroArgsTag != null;

        if (cached != null
                && cached.runtimeGenerationId == curGen
                && (cached.slot != null || cached.fnTier4 != null)
                && (!cached.isMacro || hasArgs)) {
            Object[] boundArgs = null;
            if (cached.isMacro) {
                boundArgs = bindCompoundToMacroArgsStrict(cached.macroParams, macroArgsTag);
                if (boundArgs == null) {
                    return ExecOutcome.PRE_EXEC_FALLBACK;
                }
            }
            if (state.remainingQuota <= 0) {
                return ExecOutcome.EXECUTED_OK;
            }
            boolean savedHasRet = state.hasReturned;
            boolean savedRetSucc = state.returnSuccess;
            int savedRetVal = state.returnValue;
            state.hasReturned = false;
            state.returnSuccess = false;
            state.returnValue = 0;

            ExecOutcome fastOutcome = null;
            state.callDepth++;
            try {
                if (cached.isMacro && cached.fnTier4 != null) {
                    fastOutcome = tryExecuteWholeFunctionTier4(
                            cached.targetId, cached.fnTier4, boundArgs, state, level, executor,
                            x, y, z, yaw, pitch, ctxFlags, null);
                }
                if (fastOutcome == null && cached.slot != null) {
                    fastOutcome = runtime.tryExecuteCompiledSlot(
                            cached.slot, state, level, executor,
                            x, y, z, yaw, pitch, ctxFlags, boundArgs,
                            cached.isMacro ? cached.macroParams : null, cached.runtimeGenerationId);
                }
            } finally {
                state.callDepth--;
            }

            if (fastOutcome == ExecOutcome.EXECUTED_OK) {
                boolean didReturn = state.hasReturned;
                boolean retSucc = state.returnSuccess;
                int retVal = state.returnValue;
                state.lastSuccess = didReturn && retSucc;
                state.lastResult = didReturn ? retVal : 0;
                state.hasReturned = didReturn;
                state.returnSuccess = didReturn && retSucc;
                state.returnValue = didReturn ? retVal : 0;
                return ExecOutcome.EXECUTED_OK;
            }
            if (fastOutcome == ExecOutcome.MID_EXEC_FAILED) {
                state.hasReturned = false;
                state.returnSuccess = false;
                state.returnValue = 0;
                return ExecOutcome.MID_EXEC_FAILED;
            }
            state.hasReturned = savedHasRet;
            state.returnSuccess = savedRetSucc;
            state.returnValue = savedRetVal;
            if (fastOutcome == ExecOutcome.PRE_EXEC_FALLBACK) {
                return ExecOutcome.PRE_EXEC_FALLBACK;
            }
        }

        ResourceId targetId = (cached != null)
                ? cached.targetId
                : caches.parsedResourceIds.computeIfAbsent(targetIdStr, ResourceId::parse);
        ExecOutcome outcome = tryInvokeFromRuntime(
                targetId, state, level, executor,
                x, y, z, yaw, pitch, ctxFlags,
                macroArgsTag, null, null, false, true);
        if (outcome == ExecOutcome.EXECUTED_OK && this.activeGeneration == gen) {
            long postGen = runtime.reloadGeneration();
            TieredCallSiteRuntime.FunctionSlot slot = hasArgs ? runtime.getCompiledSlot(targetId, true) : null;
            Tier4FusedMacroFunction<Object> fnTier4 = hasArgs ? getOrCreateTier4MacroFunction(targetId) : null;
            boolean isMacro = slot != null || fnTier4 != null;
            if (!isMacro) {
                slot = runtime.getCompiledSlot(targetId, false);
            }
            if (slot != null || fnTier4 != null) {
                List<MacroParamSchema> params = isMacro
                        ? (slot != null ? slot.macroParams() : resolveMacroParamSchema(targetId, false))
                        : List.of();
                if (!isMacro || params != null) {
                    gen.dynamicTargets().put(targetIdStr,
                            new ResolvedDynamicTarget(targetId, postGen, slot, isMacro, params, fnTier4));
                }
            }
        }
        return outcome;
    }

    private boolean resolveIsMacroTargetCold(ResourceId fnId, boolean hasArgs) {
        if (!hasArgs) return false;
        ServerFunctionLibrary lib = activeGeneration.library();
        if (lib == null) return true;
        Optional<CommandFunction<CommandSourceStack>> opt = lib.getFunction(toIdentifier(fnId));
        if (opt.isPresent()) {
            return opt.get() instanceof MacroFunction<?>;
        }
        return true;
    }

    public boolean tryInvokeTagFromRuntime(
            ResourceId tagId,
            JitExecState state,
            ServerLevel level,
            Entity exec,
            double x, double y, double z,
            float yaw, float pitch,
            int ctxFlags,
            @Nullable String storeHolder,
            @Nullable String storeObj,
            boolean storeSuccessMode
    ) {
        if (!isEnabled() || isClosed() || state == null) return false;
        if (state.callDepth >= state.safeStackDepth) return false;
        List<ResourceId> targets = resolveTagTargetIds(activeGeneration, tagId);
        if (targets.isEmpty()) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return true;
        }
        // Vanilla FunctionCommand validates/instantiates all tag members upfront before running entry 0.
        // If any member is a MacroFunction (called without args), fail before executing anything.
        ServerFunctionLibrary lib = this.activeGeneration.library();
        if (lib != null) {
            for (int i = 0; i < targets.size(); i++) {
                Optional<CommandFunction<CommandSourceStack>> opt = lib.getFunction(caches.toMcId(targets.get(i)));
                if (opt.isPresent() && opt.get() instanceof MacroFunction<?>) {
                    return false;
                }
            }
        }
        boolean savedHasRet = state.hasReturned;
        boolean savedRetSucc = state.returnSuccess;
        int savedRetVal = state.returnValue;
        boolean anyStarted = false;
        boolean anyRet = false;
        boolean anySucc = false;
        int sumVal = 0;
        try {
            for (int i = 0; i < targets.size(); i++) {
                if (state.remainingQuota <= 0) break;
                ResourceId target = targets.get(i);
                state.hasReturned = false;
                state.returnSuccess = false;
                state.returnValue = 0;
                ExecOutcome outcome = tryInvokeFromRuntime(
                        target, state, level, exec, x, y, z, yaw, pitch, ctxFlags,
                        null, null, null, false, true);
                if (outcome == ExecOutcome.PRE_EXEC_FALLBACK) {
                    if (!anyStarted) {
                        return false;
                    }
                    state.callDepth++;
                    try {
                        CommandDispatchRuntimeOps.queueSingleFunctionOnHeap(
                                this, target, null, state, level, exec, x, y, z, yaw, pitch, ctxFlags);
                    } finally {
                        state.callDepth--;
                    }
                }
                anyStarted = true;
                if (state.hasReturned) {
                    anyRet = true;
                    anySucc |= state.returnSuccess;
                    sumVal += state.returnValue;
                }
            }
            if (anyRet && storeHolder != null) {
                ScoreRuntimeOps.setNamedScore(level, storeHolder, storeObj,
                        storeSuccessMode ? (anySucc ? 1 : 0) : sumVal);
            }
            state.lastSuccess = anyRet && anySucc;
            state.lastResult = anyRet ? sumVal : 0;
            return true;
        } catch (VirtualMachineError vme) {
            throw vme;
        } catch (Throwable t) {
            LOGGER.warn("JIT runtime tag-dispatch error in #{}: {}", tagId, t.toString());
            if (anyStarted) {
                if (anyRet && storeHolder != null) {
                    ScoreRuntimeOps.setNamedScore(level, storeHolder, storeObj,
                            storeSuccessMode ? (anySucc ? 1 : 0) : sumVal);
                }
                state.lastSuccess = anyRet && anySucc;
                state.lastResult = anyRet ? sumVal : 0;
                return true;
            }
            return false;
        } finally {
            state.hasReturned = savedHasRet;
            state.returnSuccess = savedRetSucc;
            state.returnValue = savedRetVal;
        }
    }

    public boolean evalFunctionPredicate(
            Callee callee,
            JitExecState state,
            ServerLevel level,
            Entity exec,
            double x, double y, double z,
            float yaw, float pitch,
            int ctxFlags
    ) {
        if (state == null || state.remainingQuota <= 0) return false;
        ServerFunctionLibrary lib = this.activeGeneration.library();
        if (lib == null) return false;
        List<ResourceId> targets;
        if (callee instanceof Callee.Tag t) {
            targets = resolveTagTargetIds(this.activeGeneration, t.tagId());
        } else if (callee instanceof Callee.Direct d) {
            if (lib.getFunction(toIdentifier(d.target())).isEmpty()) return false;
            targets = List.of(d.target());
        } else {
            return false;
        }
        if (targets.isEmpty()) return false;

        // P1-32: Upfront macro validation — `execute if function` passes no macro arguments, so any
        // MacroFunction target fails instantiation upfront before executing entry 0!
        for (int i = 0; i < targets.size(); i++) {
            Optional<CommandFunction<CommandSourceStack>> opt = lib.getFunction(toIdentifier(targets.get(i)));
            if (opt.isPresent() && opt.get() instanceof MacroFunction<?>) {
                return false;
            }
        }

        boolean savedHasRet = state.hasReturned;
        boolean savedRetSucc = state.returnSuccess;
        int savedRetVal = state.returnValue;
        final int savedSpillDepth = state.spillDepth;
        boolean matched = false;
        try {
            for (int i = 0; i < targets.size(); i++) {
                if (state.remainingQuota <= 0) break;
                ResourceId target = targets.get(i);
                state.hasReturned = false;
                state.returnSuccess = false;
                state.returnValue = 0;
                // P1-32: Respect safeStackDepth trampoline to prevent StackOverflowError on deep recursive predicates!
                if (state.callDepth >= state.safeStackDepth) {
                    CommandDispatchRuntimeOps.queueSingleFunctionOnHeap(
                            this, target, null, state, level, exec, x, y, z, yaw, pitch, ctxFlags);
                } else {
                    state.callDepth++;
                    try {
                        runtime.invokePlainDirect(target, state, level, exec, x, y, z, yaw, pitch, ctxFlags);
                    } finally {
                        state.callDepth--;
                    }
                }
                if (state.hasReturned) {
                    matched = (state.returnValue != 0);
                    break;
                }
            }
            return matched;
        } catch (VirtualMachineError vme) {
            throw vme;
        } catch (Throwable t) {
            LOGGER.warn("JIT execute if function error on {}: {}", callee, t.toString());
            return matched;
        } finally {
            if (state.spillDepth > savedSpillDepth && state.spillDrainHook != null) {
                state.spillDrainHook.drainPendingSpillsForState(state);
            }
            state.hasReturned = savedHasRet;
            state.returnSuccess = savedRetSucc;
            state.returnValue = savedRetVal;
            state.invalidateBlockCache();
        }
    }

    public void invokeTagWithMacroArgs(
            ResourceId tagId,
            JitExecState state,
            ServerLevel level,
            Entity exec,
            double x, double y, double z,
            float yaw, float pitch,
            int ctxFlags,
            @Nullable CompoundTag macroArgs
    ) {
        boolean shortCircuitReturn = state.returnRunTagCall;
        state.returnRunTagCall = false;
        List<ResourceId> targets = resolveTagTargetIds(activeGeneration, tagId);
        ServerFunctionLibrary lib = this.activeGeneration.library();
        if (lib != null) {
            for (int i = 0; i < targets.size(); i++) {
                Optional<CommandFunction<CommandSourceStack>> opt = lib.getFunction(toIdentifier(targets.get(i)));
                if (opt.isPresent() && !hasAllRequiredMacroParams(opt.get(), macroArgs)) {
                    state.hasReturned = true;
                    state.returnSuccess = false;
                    state.returnValue = 0;
                    state.lastSuccess = false;
                    state.lastResult = 0;
                    return;
                }
            }
        }
        boolean anyRet = false;
        boolean anySucc = false;
        int sumVal = 0;
        for (int i = 0; i < targets.size(); i++) {
            if (state.remainingQuota <= 0) break;
            ResourceId target = targets.get(i);
            state.hasReturned = false;
            state.returnSuccess = false;
            state.returnValue = 0;
            ExecOutcome outcome = tryInvokeFromRuntime(
                    target, state, level, exec, x, y, z, yaw, pitch, ctxFlags,
                    macroArgs, null, null, false, true);
            if (outcome == ExecOutcome.PRE_EXEC_FALLBACK) {
                boolean instantiated = CommandDispatchRuntimeOps.queueSingleFunctionOnHeap(
                        this, target, macroArgs, state, level, exec, x, y, z, yaw, pitch, ctxFlags);
                if (!instantiated) {
                    state.hasReturned = true;
                    state.returnSuccess = false;
                    state.returnValue = 0;
                    state.lastSuccess = false;
                    state.lastResult = 0;
                    return;
                }
            }
            if (state.hasReturned) {
                if (shortCircuitReturn) {
                    state.lastSuccess = state.returnSuccess;
                    state.lastResult = state.returnValue;
                    return;
                }
                anyRet = true;
                anySucc |= state.returnSuccess;
                sumVal += state.returnValue;
            }
        }
        state.hasReturned = anyRet;
        state.returnSuccess = anyRet && anySucc;
        state.returnValue = anyRet ? sumVal : 0;
        state.lastSuccess = anyRet && anySucc;
        state.lastResult = anyRet ? sumVal : 0;
    }

    public void runVanillaSubFunction(
            ResourceId fnId,
            JitExecState state,
            ServerLevel level,
            Entity exec,
            double x, double y, double z,
            float yaw, float pitch,
            int ctxFlags,
            @Nullable CompoundTag macroArgs
    ) {
        CommandDispatchRuntimeOps.queueSingleFunctionOnHeap(
                this, fnId, macroArgs, state, level, exec, x, y, z, yaw, pitch, ctxFlags);
    }

    // ---- Tier-0 Fallback Invoker Wired into TieredCallSiteRuntime ----

    private void tier0FallbackInvoke(
            ResourceId fnId,
            boolean isMacro,
            JitExecState state,
            ServerLevel level,
            Entity exec,
            double x, double y, double z,
            float yaw, float pitch,
            int ctxFlags,
            @Nullable Object[] macroArgs
    ) {
        CompoundTag tag = null;
        if (isMacro) {
            List<String> paramNames = macroParamNamesFor(fnId);
            if (macroArgs != null) {
                tag = new CompoundTag();
                for (int i = 0; i < paramNames.size() && i < macroArgs.length; i++) {
                    if (macroArgs[i] != null) {
                        tag.put(paramNames.get(i), NbtRuntimeOps.javaToMcTag(macroArgs[i]));
                    }
                }
            } else {
                tag = new CompoundTag();
            }
        }
        runVanillaSubFunction(fnId, state, level, exec, x, y, z, yaw, pitch, ctxFlags, tag);
    }

    // ---- LazyFunctionProvider Wired into TieredCallSiteRuntime (ADR-1 + ADR-8) ----

    private static final class Mc26LazyFunctionProvider implements LazyFunctionProvider {
        private final ServerJitManager mgr;
        private final ServerGeneration gen;

        Mc26LazyFunctionProvider(ServerJitManager mgr, ServerGeneration gen) {
            this.mgr = mgr;
            this.gen = gen;
        }

        @Override
        public int estimateOpCount(ResourceId fnId) {
            Identifier mcId = toIdentifier(fnId);
            CommandFunction<CommandSourceStack> mcFn = gen.library() != null
                    ? gen.library().getFunction(mcId).orElse(null) : null;
            List<String> fallbackLines = gen.rawSources().get(mcId);
            int est = Mc26FunctionLifter.estimateClosureCompileCost(mcFn, fallbackLines);
            if (est >= 0) return est;
            Optional<IrFunction> cached = gen.rawIrCache().get(fnId);
            return (cached != null && cached.isPresent()) ? cached.get().totalOpCount() : -1;
        }

        @Override
        public boolean functionExists(ResourceId fnId) {
            Identifier mcId = toIdentifier(fnId);
            if (gen.library() != null && gen.library().getFunction(mcId).isPresent()) {
                return true;
            }
            return gen.rawSources().containsKey(mcId);
        }

        @Override
        public List<ResourceId> resolveTagTargets(ResourceId tagId) {
            return resolveTagTargetIds(gen, tagId);
        }

        @Override
        public Map<String, ObjectiveKind> snapshotObjectiveKinds() {
            return mgr.snapshotObjectiveKinds();
        }

        @Override
        public Optional<IrPack> loadClosurePack(
                ResourceId rootId,
                boolean expectMacro,
                Map<String, ObjectiveKind> objectiveKinds
        ) {
            // P1-34: Abort stale async compilation promptly across /reload or SERVER_STOPPED!
            if (mgr.isClosed() || mgr.activeGeneration != gen || Thread.currentThread().isInterrupted()) {
                return Optional.empty();
            }
            IrFunction rawRoot = mgr.getOrLiftRawIr(gen, rootId);
            if (rawRoot == null || rawRoot.kind() == FunctionKind.DYNAMIC_MACRO
                    || mgr.isClosed() || mgr.activeGeneration != gen) {
                return Optional.empty();
            }
            if ((rawRoot.kind() == FunctionKind.STRUCTURED_MACRO) != expectMacro) {
                return Optional.empty();
            }
            if (rawRoot.kind() == FunctionKind.STRUCTURED_MACRO) {
                gen.macroParamSchemas().put(rootId, rawRoot.params());
            }
            return Optional.of(mgr.buildLazyClosurePack(gen, rootId, rawRoot, objectiveKinds));
        }
    }

    @Nullable
    private IrFunction getOrLiftRawIr(ServerGeneration gen, ResourceId fnId) {
        if (isClosed() || this.activeGeneration != gen || Thread.currentThread().isInterrupted()) {
            return null;
        }
        Optional<IrFunction> cached = gen.rawIrCache().get(fnId);
        if (cached != null) return cached.orElse(null);
        Identifier mcId = toIdentifier(fnId);
        CommandFunction<CommandSourceStack> mcFn = gen.library() != null
                ? gen.library().getFunction(mcId).orElse(null) : null;
        List<String> fallbackLines = gen.rawSources().get(mcId);
        if (mcFn == null && fallbackLines == null) return null;

        java.util.function.Function<ResourceId, JsonPredicateLowerer.ResolvedPredicate> predResolver =
                (gen.reloadableRegistries() != null && gen.predicateJsonOps() != null)
                        ? rid -> resolvePredicateElement(gen, rid)
                        : null;

        // Lift strictly with neutral Map.of() so cached raw IR NEVER bakes transient ScoreSlot.isDummy assumptions!
        // Authoritative objective kinds live exclusively on each compilation's IrPack snapshot.
        IrFunction lifted = Mc26FunctionLifter.liftCommandFunction(
                fnId, mcFn, fallbackLines, server, gen.argUnpacker(), Map.of(), predResolver);
        if (isClosed() || this.activeGeneration != gen || Thread.currentThread().isInterrupted()) {
            return null;
        }
        gen.rawIrCache().put(fnId, Optional.ofNullable(lifted));
        if (lifted != null && lifted.kind() == FunctionKind.STRUCTURED_MACRO && !lifted.params().isEmpty()) {
            gen.macroParamSchemas().put(fnId, lifted.params());
        }
        return lifted;
    }

    private IrPack buildLazyClosurePack(
            ServerGeneration gen,
            ResourceId rootId,
            IrFunction rootFn,
            Map<String, ObjectiveKind> objKinds
    ) {
        IrPack.Builder builder = IrPack.builder();
        for (var e : objKinds.entrySet()) {
            builder.objectiveKind(e.getKey(), e.getValue());
        }

        List<ResourceId> rootDirect = new ArrayList<>();
        List<ResourceId> rootTags = new ArrayList<>();
        collectCalleeDeps(rootFn.body(), rootDirect, rootTags);
        if (rootDirect.isEmpty() && rootTags.isEmpty()) {
            builder.addFunction(rootFn);
            return builder.build();
        }

        Set<ResourceId> visited = new HashSet<>();
        ArrayDeque<IrFunction> queue = new ArrayDeque<>();
        visited.add(rootId);
        queue.add(rootFn);

        boolean first = true;
        while (!queue.isEmpty()) {
            IrFunction fn = queue.poll();
            builder.addFunction(fn);
            if (!first && visited.size() >= CLOSURE_MAX_FNS) {
                continue;
            }
            List<ResourceId> directDeps;
            List<ResourceId> tagDeps;
            if (first) {
                first = false;
                directDeps = rootDirect;
                tagDeps = rootTags;
            } else {
                directDeps = new ArrayList<>();
                tagDeps = new ArrayList<>();
                collectCalleeDeps(fn.body(), directDeps, tagDeps);
            }

            for (ResourceId tagId : tagDeps) {
                List<ResourceId> tagTargets = resolveTagTargetIds(gen, tagId);
                builder.addFunctionTag(tagId, tagTargets);
                directDeps.addAll(tagTargets);
            }
            for (ResourceId dep : directDeps) {
                if (visited.size() >= CLOSURE_MAX_FNS) break;
                if (visited.add(dep)) {
                    Identifier depId = toIdentifier(dep);
                    CommandFunction<CommandSourceStack> depFn = gen.library() != null
                            ? gen.library().getFunction(depId).orElse(null) : null;
                    int est = Mc26FunctionLifter.estimateEntryCount(depFn, gen.rawSources().get(depId));
                    if (est > 500) {
                        continue;
                    }
                    IrFunction depIr = getOrLiftRawIr(gen, dep);
                    if (depIr != null) {
                        queue.add(depIr);
                    }
                }
            }
        }
        return builder.build();
    }

    private static void collectCalleeDeps(Region region, List<ResourceId> direct, List<ResourceId> tags) {
        for (IrOp op : region.ops()) {
            if (op instanceof IrOp.Call call) {
                switch (call.target()) {
                    case Callee.Direct d -> direct.add(d.target());
                    case Callee.ParamMacro pm -> direct.add(pm.target());
                    case Callee.DynamicMacro dm -> direct.add(dm.target());
                    case Callee.Tag t -> tags.add(t.tagId());
                    case Callee.TagMacro tm -> tags.add(tm.tagId());
                    case Callee.DynamicTarget ignored -> {}
                }
            } else if (op instanceof IrOp.Intrinsic intr
                    && intr.desc() == OpRegistry.CALL_FUNCTION_PRED
                    && !intr.args().isEmpty()
                    && intr.args().get(0) instanceof Expr.Const con
                    && con.value() instanceof Callee callee) {
                if (callee instanceof Callee.Direct d) direct.add(d.target());
                else if (callee instanceof Callee.Tag t) tags.add(t.tagId());
            } else {
                for (Region child : op.childRegions()) {
                    collectCalleeDeps(child, direct, tags);
                }
            }
        }
    }

    // ---- Predicate & Structural Macro Resolution (ADR-1 & ADR-8) ----

    @Nullable
    public JsonPredicateLowerer.ResolvedPredicate resolvePredicateElement(ResourceId rid) {
        return resolvePredicateElement(this.activeGeneration, rid);
    }

    @Nullable
    public String resolvePredicateJson(String idStr) {
        if (idStr == null) return null;
        try {
            JsonPredicateLowerer.ResolvedPredicate rp = resolvePredicateElement(ResourceId.parse(idStr));
            return (rp != null && rp.json() != null) ? rp.json().toString() : null;
        } catch (RuntimeException ex) {
            return null;
        }
    }

    @Nullable
    private static JsonPredicateLowerer.ResolvedPredicate resolvePredicateElement(
            ServerGeneration gen, ResourceId rid
    ) {
        if (gen == null || rid == null || gen.reloadableRegistries() == null || gen.predicateJsonOps() == null) {
            return null;
        }
        Optional<JsonPredicateLowerer.ResolvedPredicate> cached = gen.predicateCache().get(rid);
        if (cached != null) return cached.orElse(null);

        Optional<JsonPredicateLowerer.ResolvedPredicate> resolved = gen.predicateCache().computeIfAbsent(rid, key -> {
            try {
                Identifier mcId = Identifier.tryBuild(key.namespace(), key.path());
                if (mcId == null) return Optional.empty();
                ResourceKey<LootItemCondition> rk = ResourceKey.create(Registries.PREDICATE, mcId);
                Optional<Holder.Reference<LootItemCondition>> opt = gen.reloadableRegistries()
                        .lookup(Registries.PREDICATE)
                        .flatMap(reg -> reg.get(rk));
                if (opt.isEmpty()) return Optional.empty();
                LootItemCondition cond = opt.get().value();
                return LootItemCondition.DIRECT_CODEC
                        .encodeStart(gen.predicateJsonOps(), cond)
                        .result()
                        .map(el -> JsonPredicateLowerer.ResolvedPredicate.of(el, cond));
            } catch (RuntimeException ex) {
                return Optional.empty();
            }
        });
        return resolved.orElse(null);
    }

    Mc26ArgUnpacker activeArgUnpacker() {
        Mc26ArgUnpacker u = activeGeneration.argUnpacker();
        return u != null ? u : Mc26ArgUnpacker.DEFAULT;
    }

    Object cachedParseContext(CommandSourceStack css) {
        return activeGeneration.parseContextCache().getOrCompute(css);
    }

    List<ResourceId> resolveTagTargetIdsPublic(ResourceId tagId) {
        return resolveTagTargetIds(this.activeGeneration, tagId);
    }

    @Nullable
    private List<MacroParamSchema> resolveMacroParamSchema(ResourceId fnId, boolean slotCompiled) {
        List<MacroParamSchema> compiled = runtime.compiledMacroParams(fnId);
        if (compiled != null) {
            return compiled;
        }
        if (slotCompiled) {
            return null;
        }
        return activeGeneration.macroParamSchemas().get(fnId);
    }

    List<String> macroParamNamesFor(ResourceId fnId) {
        List<MacroParamSchema> schema = runtime.compiledMacroParams(fnId);
        if (schema == null) {
            schema = activeGeneration.macroParamSchemas().get(fnId);
        }
        if (schema != null && !schema.isEmpty()) {
            List<String> names = new ArrayList<>(schema.size());
            for (int i = 0; i < schema.size(); i++) {
                names.add(schema.get(i).name());
            }
            return names;
        }
        ServerFunctionLibrary lib = activeGeneration.library();
        if (lib != null) {
            Optional<CommandFunction<CommandSourceStack>> opt = lib.getFunction(toIdentifier(fnId));
            if (opt.isPresent() && opt.get() instanceof MacroFunction<?> mf) {
                List<String> params = getMacroParameters(mf);
                if (params != null) return params;
            }
        }
        return List.of();
    }

    void registerMacroParamSchemaForTest(ResourceId fnId, List<MacroParamSchema> schema) {
        activeGeneration.macroParamSchemas().put(fnId, schema);
    }

    void clearMacroParamCacheForTest() {
        activeGeneration.macroParamSchemas().clear();
    }

    private static List<ResourceId> resolveTagTargetIds(ServerGeneration gen, ResourceId tagId) {
        ServerFunctionLibrary lib = gen.library();
        if (lib == null) return List.of();
        //? if >=26.4 {
        Collection<CommandFunction<CommandSourceStack>> fns = lib.getTag(toIdentifier(tagId)).orElse(List.of());
        //? } else {
        //Collection<CommandFunction<CommandSourceStack>> fns = lib.getTag(toIdentifier(tagId));
        //? }
        if (fns.isEmpty()) return List.of();
        List<ResourceId> ids = new ArrayList<>(fns.size());
        for (CommandFunction<CommandSourceStack> f : fns) {
            ids.add(toResourceId(f.id()));
        }
        return ids;
    }

    public Map<String, ObjectiveKind> snapshotObjectiveKindsPublic() {
        return server != null ? snapshotObjectiveKinds() : Map.of();
    }

    Map<String, ObjectiveKind> snapshotObjectiveKinds() {
        objectiveSnapshotCount.incrementAndGet();
        if (server == null || server.getScoreboard() == null) {
            return Map.of();
        }
        var sb = server.getScoreboard();
        Collection<Objective> objs = sb.getObjectives();
        long epoch = objectiveSnapshotEpoch.get();
        int count = objs.size();
        CachedObjectiveSnapshot snap = this.cachedObjectiveSnapshot;
        if (snap != null && snap.epoch == epoch && snap.scoreboard == sb && snap.objectiveCount == count) {
            return snap.kinds;
        }
        Map<String, ObjectiveKind> map = new HashMap<>(count + 2);
        map.put(IrPack.AUTHORITATIVE_SNAPSHOT_KEY, ObjectiveKind.CRITERION);
        for (Objective obj : objs) {
            map.put(obj.getName(),
                    obj.getCriteria() == ObjectiveCriteria.DUMMY ? ObjectiveKind.DUMMY : ObjectiveKind.CRITERION);
        }
        Map<String, ObjectiveKind> immutable = Map.copyOf(map);
        if (objectiveSnapshotEpoch.get() == epoch) {
            this.cachedObjectiveSnapshot = new CachedObjectiveSnapshot(epoch, sb, count, immutable);
        }
        return immutable;
    }

    // ---- Pooled JitExecState Lifecycle (ADR-2, ADR-3, ADR-7) ----

    @Nullable
    static ExecutionContext<CommandSourceStack> currentVanillaExecutionContext() {
        ThreadLocal<ExecutionContext<CommandSourceStack>> tl =
                CommandDispatchRuntimeOps.getCurrentExecutionContextThreadLocal();
        return tl != null ? tl.get() : null;
    }

    JitExecState borrowState(@Nullable ServerLevel level, @Nullable ExecutionContext<?> enclosingCtx) {
        return borrowState(level, null, enclosingCtx);
    }

    JitExecState borrowState(
            @Nullable ServerLevel level,
            @Nullable CommandSourceStack baseSource,
            @Nullable ExecutionContext<?> enclosingCtx
    ) {
        ArrayDeque<ActiveFrame> stack = activeStack.get();
        JitExecState state = runtime.borrowState();
        ActiveFrame parentFrame = stack.peek();
        JitExecState parent = parentFrame != null ? parentFrame.state : null;

        int quota;
        int forks;
        int forkLimit;
        if (parent != null) {
            quota = Math.max(0, parent.remainingQuota);
            forks = Math.max(0, parent.remainingForks);
            forkLimit = parent.forkLimit > 0 ? parent.forkLimit : forks;
        } else if (level != null && level.getGameRules() != null) {
            quota = level.getGameRules().get(GameRules.MAX_COMMAND_SEQUENCE_LENGTH);
            forks = level.getGameRules().get(GameRules.MAX_COMMAND_FORKS);
            forkLimit = forks;
        } else {
            quota = 65536;
            forks = 65536;
            forkLimit = 65536;
        }
        if (enclosingCtx != null) {
            int ecQuota = CommandDispatchRuntimeOps.ecGetCommandQuota(enclosingCtx);
            if (ecQuota >= 0) {
                quota = Math.min(quota, ecQuota);
            }
            int ctxForks = Math.max(0, enclosingCtx.forkLimit());
            forks = Math.min(forks, ctxForks);
            forkLimit = Math.min(forkLimit, ctxForks);
        }

        state.reset(quota, forks, false);
        state.forkLimit = forkLimit;
        state.callDepth = parent != null ? (parent.callDepth + 1) : 0;
        state.baseSource = baseSource != null ? baseSource : (parent != null ? parent.baseSource : null);
        state.executionContext = enclosingCtx != null ? enclosingCtx : (parent != null ? parent.executionContext : null);
        state.runtimeHost = this;

        stack.push(new ActiveFrame(state, currentVanillaExecutionContext(), enclosingCtx));
        return state;
    }

    boolean isActiveState(@Nullable JitExecState state) {
        if (state == null) return false;
        ArrayDeque<ActiveFrame> stack = activeStack.get();
        for (ActiveFrame af : stack) {
            if (af.state == state) return true;
        }
        return false;
    }

    void invalidateActiveCssCaches() {
        ArrayDeque<ActiveFrame> stack = activeStack.get();
        if (stack == null || stack.isEmpty()) return;
        for (ActiveFrame af : stack) {
            if (af.state != null) {
                af.state.invalidateCssCache();
            }
        }
    }

    void releaseState(JitExecState state, @Nullable ExecutionContext<?> enclosingCtx) {
        // Stage 3B exception-unwind safety: flush & detach any pending shadow spill frames FIRST
        if (state.spillDepth > 0) {
            ScoreRuntimeOps.drainPendingSpillsForState(state);
        }
        ArrayDeque<ActiveFrame> stack = activeStack.get();
        ActiveFrame popped = stack.isEmpty() ? null : stack.pop();
        ActiveFrame parentFrame = stack.peek();
        JitExecState parent = parentFrame != null ? parentFrame.state : null;

        // Drain any residual queued entries (e.g. advancement rewards) and close lazily-allocated
        // shared ExecutionContext if owned exclusively by this frame
        if (state.executionContext instanceof ExecutionContext<?> ec
                && ec != enclosingCtx
                && (popped == null || ec != popped.savedVanillaCtx)
                && (parent == null || ec != parent.executionContext)) {
            CommandDispatchRuntimeOps.drainAndCloseOwnedContext(
                    ec, state, popped != null ? popped.savedVanillaCtx : null);
        }

        int remQuota = Math.max(0, state.remainingQuota);
        int remForks = Math.max(0, state.remainingForks);

        if (parent != null) {
            parent.remainingQuota = Math.min(parent.remainingQuota, remQuota);
            parent.remainingForks = Math.min(parent.remainingForks, remForks);
            parent.invalidateBlockCache();
            parent.invalidateCssCache();
        }
        if (enclosingCtx != null) {
            int curQuota = CommandDispatchRuntimeOps.ecGetCommandQuota(enclosingCtx);
            if (curQuota >= 0) {
                CommandDispatchRuntimeOps.ecSetCommandQuota(enclosingCtx, Math.min(curQuota, remQuota));
            }
        }

        // ADR-7: Mandatory full scrub() via TieredCallSiteRuntime.releaseState
        runtime.releaseState(state);
    }

    // ---- Macro Parameter Pre-Validation Helpers ----

    private static volatile Field MACRO_PARAMS_FALLBACK_FIELD;
    private static volatile boolean MACRO_PARAMS_FALLBACK_INIT;

    @SuppressWarnings("unchecked")
    @Nullable
    static List<String> getMacroParameters(MacroFunction<?> mf) {
        if (mf instanceof AccessorMacroFunction acc) {
            return acc.mcfjit$getParameters();
        }
        if (!MACRO_PARAMS_FALLBACK_INIT) {
            try {
                Field f = MacroFunction.class.getDeclaredField("parameters");
                f.setAccessible(true);
                MACRO_PARAMS_FALLBACK_FIELD = f;
            } catch (Throwable t) {
                if (t instanceof VirtualMachineError vme) throw vme;
                MACRO_PARAMS_FALLBACK_FIELD = null;
            }
            MACRO_PARAMS_FALLBACK_INIT = true;
        }
        Field f = MACRO_PARAMS_FALLBACK_FIELD;
        if (f == null) return null;
        try {
            return (List<String>) f.get(mf);
        } catch (Throwable t) {
            if (t instanceof VirtualMachineError vme) throw vme;
            return null;
        }
    }

    public static boolean hasAllRequiredMacroParams(CommandFunction<?> fn, @Nullable CompoundTag macroArgs) {
        if (!(fn instanceof MacroFunction<?> mf)) {
            return true;
        }
        if (macroArgs == null) {
            return false;
        }
        List<String> params = getMacroParameters(mf);
        if (params == null) {
            return true;
        }
        for (int i = 0, n = params.size(); i < n; i++) {
            if (macroArgs.get(params.get(i)) == null) {
                return false;
            }
        }
        return true;
    }

    @Nullable
    public static Object[] bindCompoundToMacroArgsStrict(@Nullable IrFunction fn, @Nullable CompoundTag compound) {
        if (fn == null) return null;
        return bindCompoundToMacroArgsStrict(fn.params(), compound);
    }

    @Nullable
    public static Object[] bindCompoundToMacroArgsStrict(
            @Nullable List<MacroParamSchema> params, @Nullable CompoundTag compound
    ) {
        return bindCompoundToMacroArgsStrict(params, compound, false);
    }

    @Nullable
    public static Object[] bindCompoundToMacroArgsStrict(
            @Nullable List<MacroParamSchema> params, @Nullable CompoundTag compound, boolean borrowSafe
    ) {
        if (params == null || compound == null) return null;
        if (params.isEmpty()) return EMPTY_ARGS;
        Object[] out = new Object[params.size()];
        for (int i = 0; i < params.size(); i++) {
            MacroParamSchema param = params.get(i);
            Tag t = compound.get(param.name());
            if (t == null || !isTagCompatibleWithParam(t, param.type())) {
                return null;
            }
            out[i] = borrowSafe ? NbtRuntimeOps.mcTagToJavaReadOnly(t) : NbtRuntimeOps.mcTagToJava(t);
        }
        return out;
    }

    private static boolean isBrigadierNumberString(String s) {
        int len = s.length();
        if (len == 0) return false;
        for (int i = 0; i < len; i++) {
            if (!StringReader.isAllowedNumber(s.charAt(i))) return false;
        }
        return true;
    }

    private static boolean isTagCompatibleWithParam(Tag t, MacroParamSchema.MacroParamType type) {
        return switch (type) {
            case INT -> {
                if (t instanceof ByteTag || t instanceof ShortTag || t instanceof IntTag) yield true;
                if (t instanceof LongTag lt) {
                    long v = lt.longValue();
                    yield v >= Integer.MIN_VALUE && v <= Integer.MAX_VALUE;
                }
                if (t instanceof StringTag st) {
                    String s = st.value();
                    if (!isBrigadierNumberString(s)) yield false;
                    try {
                        Integer.parseInt(s);
                        yield true;
                    } catch (NumberFormatException e) {
                        yield false;
                    }
                }
                yield false;
            }
            case DOUBLE -> {
                if (t instanceof NumericTag nt) yield Double.isFinite(nt.doubleValue());
                if (t instanceof StringTag st) {
                    String s = st.value();
                    if (!isBrigadierNumberString(s)) yield false;
                    try {
                        yield Double.isFinite(Double.parseDouble(s));
                    } catch (NumberFormatException e) {
                        yield false;
                    }
                }
                yield false;
            }
            case FLOAT -> {
                if (t instanceof NumericTag nt) yield Float.isFinite((float) nt.doubleValue());
                if (t instanceof StringTag st) {
                    String s = st.value();
                    if (!isBrigadierNumberString(s)) yield false;
                    try {
                        yield Float.isFinite(Float.parseFloat(s));
                    } catch (NumberFormatException e) {
                        yield false;
                    }
                }
                yield false;
            }
            case RESOURCE_ID -> {
                if (t instanceof CompoundTag || t instanceof CollectionTag) yield false;
                String s = NbtRuntimeOps.stringifyMacroArg(NbtRuntimeOps.mcTagToJava(t));
                if (s.startsWith("#")) s = s.substring(1);
                yield !s.isEmpty() && Identifier.tryParse(s) != null;
            }
            case STRING, NBT, ANY -> true;
        };
    }

    // ---- Telemetry Inspection Helpers ----

    public List<CompiledSlotSummary> topCompiledSlots(int limit) {
        List<CompiledSlotSummary> all = new ArrayList<>();
        for (SlotKey key : compiledSlotKeys) {
            TieredCallSiteRuntime.Tier t = runtime.tierOf(key.id, key.isMacro);
            if (t == TieredCallSiteRuntime.Tier.TIER_1_COMPILED
                    || t == TieredCallSiteRuntime.Tier.TIER_2_SPECIALIZED) {
                all.add(new CompiledSlotSummary(key.id, key.isMacro, runtime.invocationCount(key.id, key.isMacro)));
            }
        }
        all.sort(Comparator.comparingLong(CompiledSlotSummary::invocations).reversed());
        return all.size() <= limit ? all : all.subList(0, limit);
    }

    public int rawSourceCount() {
        ServerFunctionLibrary lib = activeGeneration.library();
        if (lib != null && lib.getFunctions() != null) {
            return lib.getFunctions().size();
        }
        return activeGeneration.rawSources().size();
    }

    public static ResourceId toResourceId(Identifier id) {
        return ResourceId.of(id.getNamespace(), id.getPath());
    }

    public static Identifier toIdentifier(ResourceId id) {
        return Identifier.fromNamespaceAndPath(id.namespace(), id.path());
    }
}
