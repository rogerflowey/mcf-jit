package com.mcfjit.fabric12111;

import com.google.gson.JsonElement;
import com.mcfjit.fabric12111.mixin.AccessorExecutionContext;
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
import com.mcfjit.ir.analysis.AnalysisManager;
import com.mcfjit.ir.analysis.ContextLivenessAnalysis;
import com.mcfjit.ir.analysis.EffectAnalyzer;
import com.mcfjit.ir.lower.SemanticToCfgLowerer;
import com.mcfjit.ir.model.*;
import com.mcfjit.ir.pass.IrPassPipeline;
import com.mcfjit.ir.verify.IrVerifier;
import com.mcfjit.jit.abi.BridgeDomain;
import com.mcfjit.jit.abi.JitExecState;
import com.mcfjit.jit.abi.RuntimeAbiSpec;
import com.mcfjit.jit.codegen.FusedMacroPrologueSpec;
import com.mcfjit.jit.codegen.HiddenClassLoader;
import com.mcfjit.jit.codegen.McfBytecodeCompiler;
import com.mcfjit.runtime.BoundedReadCache;
import com.mcfjit.runtime.CompilationListener;
import com.mcfjit.runtime.ExecOutcome;
import com.mcfjit.runtime.LazyFunctionProvider;
import com.mcfjit.runtime.RuntimeConfig;
import com.mcfjit.runtime.TieredCallSiteRuntime;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.StringReader;
import com.mojang.serialization.DynamicOps;
import com.mojang.serialization.JsonOps;
import net.minecraft.commands.CommandResultCallback;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.arguments.EntityAnchorArgument;
import net.minecraft.commands.execution.CommandQueueEntry;
import net.minecraft.commands.execution.ExecutionContext;
import net.minecraft.commands.execution.Frame;
import net.minecraft.commands.execution.tasks.CallFunction;
import net.minecraft.commands.functions.CommandFunction;
import net.minecraft.commands.functions.InstantiatedFunction;
import net.minecraft.commands.functions.MacroFunction;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderGetter;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.*;
import net.minecraft.resources.RegistryOps;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.ServerFunctionLibrary;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.profiling.ProfilerFiller;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.gamerules.GameRules;
//? if <1.20.5 {
//import net.minecraft.world.level.storage.loot.LootDataResolver;
//import net.minecraft.world.level.storage.loot.LootDataType;
//? }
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
 * Server-scoped Minecraft 1.21.1–1.21.11 JIT lifecycle manager (ADR-1 through ADR-8).
 * <p>
 * Attached directly to {@link MinecraftServer} via {@link JitServerAccess} (zero static
 * {@code ACTIVE_INSTANCE} leaks across singleplayer worlds!), and delegates ALL compilation,
 * {@link MutableCallSite} linking, {@code SwitchPoint} invalidation, async daemon execution,
 * stale queue draining, assumption deoptimization, and {@link JitExecState} scrubbing to
 * {@link TieredCallSiteRuntime}.
 */
public final class ServerJitManager implements AutoCloseable {

    public static final Logger LOGGER = LoggerFactory.getLogger("mcf-jit");

    /** Invocations before a function promotes from Vanilla Tier-0 to JIT Tier-1 bytecode. */
    public static final int T1_THRESHOLD = RuntimeConfig.DEFAULT_TIER1_THRESHOLD;

    /**
     * Functions larger than this entry/op threshold (or any function with sub-function calls, which adds
     * {@link Mc121FunctionLifter#CLOSURE_CALL_COST_PENALTY}) compile asynchronously off {@code Server thread}.
     */
    public static final int DEFAULT_ASYNC_COMPILE_OP_THRESHOLD = 16;

    /** Maximum static call-graph closure lifted lazily per compilation unit. */
    private static final int CLOSURE_MAX_FNS = 192;

    /** Multi-owner domain-partitioned runtime bridge mapping (ADR-4). */
    public static final Map<BridgeDomain, Class<?>> DOMAIN_CLASSES = Map.of(
            BridgeDomain.SCORE, ScoreRuntimeOps.class,
            BridgeDomain.SELECTOR, SelectorRuntimeOps.class,
            BridgeDomain.ENTITY, EntityRuntimeOps.class,
            BridgeDomain.BLOCK, BlockRuntimeOps.class,
            BridgeDomain.NBT, NbtRuntimeOps.class,
            BridgeDomain.COMMAND, CommandDispatchRuntimeOps.class,
            BridgeDomain.PREDICATE, PredicateRuntimeBridge.class
    );

    public static final RuntimeAbiSpec ABI;
    private static final MethodHandle MH_DIRECT_TIER4_MONO;
    private static final MethodHandle MH_DIRECT_TIER4_BI;

    static {
        FrontendOps.ensureRegistered();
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
     * Tier-4 macro ({@code @TrustedFinal} record fields enable C2 constant-folding of {@code invoker}
     * without megamorphic {@code invokeinterface} or trampoline overhead).
     */
    private record DirectTier4Mono(
            ServerJitManager mgr,
            ResourceId fnId,
            Tier4FusedMacroFunction<CommandSourceStack> fnTier4,
            Object expectedPermKey,
            FusedMacroInvoker<CommandSourceStack> invoker,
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
                if ((state.cachedEffectivePermKey == expectedPermKey
                        || Objects.equals(state.cachedEffectivePermKey, expectedPermKey))
                        && permSrcObj instanceof CommandSourceStack permSrc) {
                    try {
                        if (invoker.tryExecute(
                                permSrc, expectedPermKey, macroArgs, null,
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
            fallback.invokeExact(state, level, executor, x, y, z, yaw, pitch, ctxFlags, macroArgs);
        }
    }

    /**
     * Ultra-compact bimorphic direct callsite target for a stabilized 2-shape whole-function Tier-4 macro.
     */
    private record DirectTier4Bi(
            ServerJitManager mgr,
            ResourceId fnId,
            Tier4FusedMacroFunction<CommandSourceStack> fnTier4,
            Object expectedPermKey,
            FusedMacroInvoker<CommandSourceStack> invoker0,
            FusedMacroInvoker<CommandSourceStack> invoker1,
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
                if ((state.cachedEffectivePermKey == expectedPermKey
                        || Objects.equals(state.cachedEffectivePermKey, expectedPermKey))
                        && permSrcObj instanceof CommandSourceStack permSrc) {
                    try {
                        if (invoker0.tryExecute(
                                permSrc, expectedPermKey, macroArgs, null,
                                state, level, executor, x, y, z, yaw, pitch, ctxFlags)
                                || invoker1.tryExecute(
                                permSrc, expectedPermKey, macroArgs, null,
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

    /**
     * Weak-key fallback map used ONLY in non-Mixin JUnit test JVMs where synthetic
     * {@link MinecraftServer} instances do not implement {@link JitServerAccess}.
     */
    private static final Map<MinecraftServer, ServerJitManager> NON_MIXIN_SERVERS =
            Collections.synchronizedMap(new WeakHashMap<>());

    /** Lightweight handle returned by {@link #prepareFunctionCommandCall} for {@code MixinFunctionCommand}. */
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

    /** Summary view returned by {@link #topCompiledSlots(int)} for `/mcfjit stats`. */
    public record CompiledSlotInfo(ResourceId id, boolean isMacro, long invocations) {}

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

    /**
     * Cached string-keyed resolution for Layer-2 dynamic function dispatch ({@code $function ns:$(var)}).
     * Anchored to a {@link ServerGeneration} and verified against {@link TieredCallSiteRuntime#reloadGeneration()}
     * so reloads and assumption deoptimizations invalidate automatically with zero stale execution.
     */
    private static final class ResolvedDynamicTarget {
        final ResourceId targetId;
        final long runtimeGenerationId;
        @Nullable final TieredCallSiteRuntime.FunctionSlot slot;
        final boolean isMacro;
        final List<MacroParamSchema> macroParams;
        @Nullable final Tier4FusedMacroFunction<CommandSourceStack> fnTier4;

        ResolvedDynamicTarget(
                ResourceId targetId,
                long runtimeGenerationId,
                @Nullable TieredCallSiteRuntime.FunctionSlot slot,
                boolean isMacro,
                List<MacroParamSchema> macroParams,
                @Nullable Tier4FusedMacroFunction<CommandSourceStack> fnTier4
        ) {
            this.targetId = targetId;
            this.runtimeGenerationId = runtimeGenerationId;
            this.slot = slot;
            this.isMacro = isMacro;
            this.macroParams = macroParams;
            this.fnTier4 = fnTier4;
        }
    }

    /** Immutable per-reload generation snapshot shared safely with the background compiler thread. */
    private static final class ServerGeneration {
        final ServerFunctionLibrary library;
        final CommandDispatcher<CommandSourceStack> dispatcher;
        final CommandSourceStack compileSource;
        final Map<net.minecraft.resources.Identifier, List<String>> rawSources;
        //? if >=1.20.5 {
        final HolderGetter.Provider reloadableRegistries;
        //? } else {
        //final LootDataResolver reloadableRegistries;
        //? }
        final DynamicOps<JsonElement> predicateJsonOps;
        final Mc121ArgUnpacker argUnpacker;
        final BoundedReadCache<ResourceId, Optional<JsonPredicateLowerer.ResolvedPredicate>> predicateCache;
        final BoundedReadCache<ResourceId, Optional<IrFunction>> rawIrCache;
        final BoundedReadCache<ResourceId, List<MacroParamSchema>> macroParamSchemas;
        final BoundedReadCache<String, ResolvedDynamicTarget> dynamicTargets;

        ServerGeneration(
                @Nullable ServerFunctionLibrary library,
                @Nullable CommandDispatcher<CommandSourceStack> dispatcher,
                @Nullable CommandSourceStack compileSource,
                Map<net.minecraft.resources.Identifier, List<String>> rawSources,
                //? if >=1.20.5 {
                @Nullable HolderGetter.Provider reloadableRegistries,
                //? } else {
                //@Nullable LootDataResolver reloadableRegistries,
                //? }
                @Nullable DynamicOps<JsonElement> predicateJsonOps
        ) {
            this.library = library;
            this.dispatcher = dispatcher;
            this.compileSource = compileSource;
            this.rawSources = rawSources;
            this.reloadableRegistries = reloadableRegistries;
            this.predicateJsonOps = predicateJsonOps != null ? predicateJsonOps : JsonOps.INSTANCE;
            this.argUnpacker = new Mc121ArgUnpacker(this.predicateJsonOps);
            this.predicateCache = new BoundedReadCache<>(2048);
            this.rawIrCache = new BoundedReadCache<>(2048);
            this.macroParamSchemas = new BoundedReadCache<>(2048);
            this.dynamicTargets = new BoundedReadCache<>(8192);
        }
    }

    /** Active execution frame tracked on the server thread for re-entrant quota &amp; shared ExecutionContext cleanup. */
    private static final class ActiveFrame {
        final JitExecState state;
        ExecutionContext<CommandSourceStack> ownedSharedCtx;

        ActiveFrame(JitExecState state) {
            this.state = state;
        }
    }

    // =========================================================================
    // 1. SERVER-SCOPED ATTACHMENT & LIFECYCLE (ZERO STATIC ACTIVE_INSTANCE!)
    // =========================================================================

    @Nullable
    public static ServerJitManager get(@Nullable MinecraftServer server) {
        if (server == null) return null;
        ServerJitManager mgr = (server instanceof JitServerAccess access)
                ? access.mcfjit$getJitManager()
                : NON_MIXIN_SERVERS.get(server);
        return (mgr != null && !mgr.isClosed()) ? mgr : null;
    }

    public static ServerJitManager getOrCreate(MinecraftServer server) {
        Objects.requireNonNull(server, "server");
        if (server instanceof JitServerAccess access) {
            ServerJitManager existing = access.mcfjit$getJitManager();
            if (existing != null && !existing.isClosed()) {
                return existing;
            }
            synchronized (server) {
                existing = access.mcfjit$getJitManager();
                if (existing != null && !existing.isClosed()) {
                    return existing;
                }
                ServerJitManager created = new ServerJitManager(server);
                access.mcfjit$setJitManager(created);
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
    static ServerJitManager forRuntime(@Nullable TieredCallSiteRuntime<?, ?> rt) {
        if (rt == null) return null;
        ServerJitManager mgr = BY_RUNTIME.get(rt);
        return (mgr != null && !mgr.isClosed()) ? mgr : null;
    }

    @Nullable
    static ServerJitManager resolve(@Nullable JitExecState state, @Nullable ServerLevel level) {
        if (state != null) {
            if (state.runtimeHost instanceof ServerJitManager mgr && !mgr.isClosed()) {
                return mgr;
            }
            if (state.runtimeHost instanceof TieredCallSiteRuntime<?, ?> rt) {
                ServerJitManager mgr = forRuntime(rt);
                if (mgr != null) return mgr;
            }
        }
        if (level != null && level.getServer() != null) {
            return get(level.getServer());
        }
        if (state != null && state.baseSource instanceof CommandSourceStack css && css.getServer() != null) {
            return get(css.getServer());
        }
        return null;
    }

    public static void shutdown(@Nullable MinecraftServer server) {
        if (server == null) {
            List<ServerJitManager> toClose;
            synchronized (NON_MIXIN_SERVERS) {
                toClose = new ArrayList<>(NON_MIXIN_SERVERS.values());
                NON_MIXIN_SERVERS.clear();
            }
            for (ServerJitManager mgr : toClose) {
                mgr.close();
            }
            ServerRuntimeCaches.clearHeadlessCaches();
            FunctionSourceCapture.clear();
            PredicateRuntimeBridge.clearThreadLocals();
            BlockRuntimeOps.clearThreadLocals();
            SelectorRuntimeOps.clearThreadLocals();
            EntityRuntimeOps.clearThreadLocals();
            NbtRuntimeOps.clearThreadLocals();
            AbstractTier4MacroController.clearThreadLocals();
            return;
        }
        ServerJitManager mgr = null;
        if (server instanceof JitServerAccess access) {
            synchronized (server) {
                mgr = access.mcfjit$getJitManager();
                access.mcfjit$setJitManager(null);
            }
        } else {
            mgr = NON_MIXIN_SERVERS.remove(server);
        }
        if (mgr != null) {
            mgr.close();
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

    /**
     * ADR-3 #6 global runtime assumption deoptimization hook (backwards-compatible 0-objective overload).
     */
    public static void invalidateScoreboardAssumptions(@Nullable MinecraftServer server) {
        invalidateScoreboardAssumptions(server, null);
    }

    /**
     * ADR-3 #6 fine-grained runtime assumption deoptimization hook invoked by {@code MixinServerScoreboard}
     * whenever an objective is removed or a non-dummy objective is added.
     * When {@code objectiveName != null}, invalidates ONLY functions that actually assumed
     * {@code objectiveName} was {@link ObjectiveKind#DUMMY} (zero global deopt storms!).
     */
    public static void invalidateScoreboardAssumptions(@Nullable MinecraftServer server, @Nullable String objectiveName) {
        ServerJitManager mgr = get(server);
        if (mgr != null) {
            mgr.onScoreboardObjectiveAssumptionChanged(objectiveName);
        }
    }

    /**
     * Invalidates ONLY the cached immutable {@code Map<String, ObjectiveKind>} snapshot
     * (e.g. when a new {@code DUMMY} objective is added) without triggering any deopt!
     */
    public static void invalidateObjectiveSnapshotCache(@Nullable MinecraftServer server) {
        ServerJitManager mgr = get(server);
        if (mgr != null) {
            mgr.invalidateObjectiveSnapshotCache();
        }
    }

    // =========================================================================
    // 2. INSTANCE FIELDS & CONSTRUCTION
    // =========================================================================

    private final MinecraftServer server;
    private final ServerRuntimeCaches caches = new ServerRuntimeCaches();
    private final McfJitPredicateFastPathProvider predicateFastPath = new McfJitPredicateFastPathProvider(this);
    private final CommandBlockJitExecutor commandBlockExecutor = new CommandBlockJitExecutor(this);
    private final TieredCallSiteRuntime<ServerLevel, Entity> runtime;

    private volatile ServerGeneration activeGeneration =
            new ServerGeneration(null, null, null, Map.of(), null, JsonOps.INSTANCE);

    // Bounded warmup trackers for MixinFunctionCommand cold 1-shot filtering (avoids creating slots for 5,000+ cold rewards)
    private final BoundedReadCache<ResourceId, AtomicInteger> plainCmdWarmup = new BoundedReadCache<>(4096);
    private final BoundedReadCache<ResourceId, AtomicInteger> macroCmdWarmup = new BoundedReadCache<>(4096);
    private final Set<CompiledKey> compiledSlotKeys = ConcurrentHashMap.newKeySet();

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

    private record CompiledKey(ResourceId id, boolean isMacro) {}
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

    private ServerJitManager(MinecraftServer server) {
        this.server = server;
        boolean verify = isVerifyEnabled();
        RuntimeConfig config = RuntimeConfig.builder(ABI)
                .pipeline(IrPassPipeline.structuralOnly())
                .enableSlotPromotion(true)
                .splitBudgetBytes(McfBytecodeCompiler.DEFAULT_SPLIT_BUDGET_BYTES)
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
                boolean isMacro = runtime.tierOf(fnId, true) == TieredCallSiteRuntime.Tier.TIER_1_COMPILED
                        || runtime.tierOf(fnId, true) == TieredCallSiteRuntime.Tier.TIER_2_SPECIALIZED;
                if (runtime.tierOf(fnId, false) == TieredCallSiteRuntime.Tier.TIER_1_COMPILED
                        || runtime.tierOf(fnId, false) == TieredCallSiteRuntime.Tier.TIER_2_SPECIALIZED) {
                    compiledSlotKeys.add(new CompiledKey(fnId, false));
                }
                if (isMacro) {
                    compiledSlotKeys.add(new CompiledKey(fnId, true));
                }
            }

            @Override
            public void onCompileFailed(ResourceId fnId, long generationId, boolean async, Throwable cause) {
                if (cause instanceof IrVerifier.IrVerificationException || cause instanceof AssertionError) {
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
                config,
                new ServerLazyFunctionProvider(this.activeGeneration),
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
                Tier4FusedMacroFunction<CommandSourceStack> fn = getOrCreateTier4MacroFunction(fnId);
                return (fn != null && !fn.isPermanentlyRetired()) ? fn : null;
            }

            @Override
            @SuppressWarnings("unchecked")
            public ExecOutcome tryInvokeMacroWithHandle(
                    ResourceId fnId, Object cachedHandle, JitExecState st, ServerLevel lvl, Entity exec,
                    double x, double y, double z, float yaw, float pitch, int flags, Object[] args
            ) {
                return tryExecuteWholeFunctionTier4(
                        fnId, (Tier4FusedMacroFunction<CommandSourceStack>) cachedHandle,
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

    // ---- Accessors & Telemetry ----

    public MinecraftServer server() { return server; }
    public TieredCallSiteRuntime<ServerLevel, Entity> runtime() { return runtime; }
    ServerRuntimeCaches caches() { return caches; }
    public McfJitPredicateFastPathProvider predicateFastPath() { return predicateFastPath; }
    public CommandBlockJitExecutor commandBlockExecutor() { return commandBlockExecutor; }
    public ServerFunctionLibrary library() { return activeGeneration.library; }
    @Nullable CommandDispatcher<CommandSourceStack> dispatcher() {
        CommandDispatcher<CommandSourceStack> d = activeGeneration.dispatcher;
        if (d != null) return d;
        return safeGetDispatcher(server);
    }

    public boolean isEnabled() { return runtime.isEnabled(); }
    public void setEnabled(boolean enabled) {
        runtime.setEnabled(enabled);
        predicateFastPath.setEnabled(enabled);
        commandBlockExecutor.setEnabled(enabled);
    }
    public boolean isClosed() { return runtime.isClosed(); }
    public int asyncCompileOpThreshold() { return runtime.asyncCompileOpThreshold(); }
    public void setAsyncCompileOpThreshold(int threshold) { runtime.setAsyncCompileOpThreshold(threshold); }

    public int reloadCount() { return runtime.reloadCount(); }
    public long reloadGeneration() { return runtime.reloadGeneration(); }
    public int assumptionInvalidationCount() { return runtime.assumptionInvalidationCount(); }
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
            // tier4Generation was already advanced before draining, so each task's generationValid
            // returns false immediately: skips compile & test hook, cleans up pending sets & counts!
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
            public MethodHandle compile(IrFunction irFn) {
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
    Tier4FusedMacroLine<CommandSourceStack> createTier4FusedMacroLine(
            BrigadierIncrementalMacroEngine<CommandSourceStack> engine,
            com.mcfjit.frontend.template.StringTemplateParser.ParsedTemplate parsedTemplate,
            List<String> callerParamNames
    ) {
        ServerGeneration gen = this.activeGeneration;
        long t4Gen = this.tier4Generation.get();
        Map<String, ObjectiveKind> snappedObjKinds = snapshotObjectiveKinds();
        BrigadierToIrLifter.LiftOptions liftOpts = new BrigadierToIrLifter.LiftOptions(
                snappedObjKinds, id -> resolvePredicate(gen, id), JsonPredicateLowerer.DEFAULT);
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
        for (Optional<Tier4FusedMacroFunction<CommandSourceStack>> opt : caches.packratTier4Functions.snapshotValues()) {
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
        for (Tier4FusedMacroLine<CommandSourceStack> line : caches.packratTier4Lines.snapshotValues()) {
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

    /**
     * Compiles a Tier-4 stabilized Packrat spine {@link IrFunction} into a Phase-2 hidden-class
     * {@link MethodHandle} using the exact production IR pipeline, {@link McfBytecodeCompiler},
     * {@link TieredCallSiteRuntime} call-site resolver, and {@code constPoolLinker}.
     */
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

    Mc121ArgUnpacker activeArgUnpacker() {
        ServerGeneration gen = this.activeGeneration;
        return (gen != null && gen.argUnpacker != null) ? gen.argUnpacker : new Mc121ArgUnpacker();
    }

    /** Lazily builds and caches a Wave R4 whole-function atomic {@link Tier4FusedMacroFunction} for {@code fnId}. */
    @Nullable
    Tier4FusedMacroFunction<CommandSourceStack> getOrCreateTier4MacroFunction(ResourceId fnId) {
        if (isClosed() || fnId == null) {
            return null;
        }
        Optional<Tier4FusedMacroFunction<CommandSourceStack>> cached = caches.packratTier4Functions.get(fnId);
        if (cached != null) {
            return cached.orElse(null);
        }
        CommandDispatcher<CommandSourceStack> dispatcher = null;
        if (server != null) {
            try {
                if (server.getCommands() != null) {
                    dispatcher = server.getCommands().getDispatcher();
                }
            } catch (NullPointerException ignored) {
                dispatcher = null;
            }
        }
        if (dispatcher == null) {
            return null;
        }
        BrigadierIncrementalMacroEngine<CommandSourceStack> engine =
                caches.getOrCreatePackratEngine(dispatcher, activeArgUnpacker());
        Optional<Tier4FusedMacroFunction<CommandSourceStack>> built = caches.packratTier4Functions.computeIfAbsent(fnId, id -> {
            ServerGeneration gen = this.activeGeneration;
            if (gen == null || gen.library == null || server == null) {
                return Optional.empty();
            }
            Optional<CommandFunction<CommandSourceStack>> optFn = gen.library.getFunction(caches.toMcId(id));
            if (optFn.isEmpty() || !(optFn.get() instanceof MacroFunction<CommandSourceStack> mf)) {
                return Optional.empty();
            }
            try {
                long t4Gen = this.tier4Generation.get();
                long rtGen = runtime.reloadGeneration();
                Map<String, ObjectiveKind> snappedObjKinds = snapshotObjectiveKinds();
                BrigadierToIrLifter.LiftOptions liftOpts = new BrigadierToIrLifter.LiftOptions(
                        snappedObjKinds, predId -> resolvePredicate(gen, predId), JsonPredicateLowerer.DEFAULT);
                Tier4FusedMacroFunction<CommandSourceStack> fnTier4 = Mc121FunctionLifter.buildTier4FusedMacroFunction(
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
            ConstPool linkedPool = linkTier4ConstPool(art.constPool(), gen, t4Gen);
            if (linkedPool == null || isClosed() || this.activeGeneration != gen || this.tier4Generation.get() != t4Gen) {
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
                    ? IrPassPipeline.structuralOnly().runWithStats(rawPack, irFn.id(), new AnalysisManager(), true).pack()
                    : IrPassPipeline.structuralOnly().run(rawPack);
            IrFunction optFn = optPack.function(irFn.id());
            if (optFn == null) {
                return null;
            }
            FusedMacroPrologueSpec prologueSpec =
                    FusedMacroGuardCompiler.preparePhase1Emitter(lines, unpacker, maxRedirectDepth, writeBackLastResultToState);
            EffectAnalyzer effects = new EffectAnalyzer(optPack);
            ContextLivenessAnalysis liveness = new ContextLivenessAnalysis(optPack, effects);
            SemanticToCfgLowerer lowerer = new SemanticToCfgLowerer(true, true, true)
                    .withCfgInlining(!runtime.config().strictQuota());
            McfBytecodeCompiler compiler = new McfBytecodeCompiler(ABI, McfBytecodeCompiler.DEFAULT_SPLIT_BUDGET_BYTES);
            McfBytecodeCompiler.CompiledFusedArtifact art =
                    compiler.compileFusedMacro(optFn, optPack, lowerer, effects, liveness, runtime, prologueSpec);
            if (verify && art != null) {
                if (art.lowered() != null) {
                    IrVerifier.assertValid(art.lowered());
                }
                HiddenClassLoader.verifyBytecode(art.bytecode(), ServerJitManager.class.getClassLoader());
            }
            return art;
        } catch (VirtualMachineError vme) {
            throw vme;
        } catch (IrVerifier.IrVerificationException | AssertionError ve) {
            recordVerifyFailure("tier4:" + irFn.id(), ve);
            if (HiddenClassLoader.isGlobalVerifyFailFast()) throw ve;
            return null;
        } catch (Throwable t) {
            LOGGER.debug("Tier-4 single-class compilation declined for {}: {}", irFn.id(), t.toString());
            return null;
        }
    }

    @Nullable
    private ConstPool linkTier4ConstPool(ConstPool pool, ServerGeneration expectedGen, long expectedTier4Gen) {
        if (isClosed() || this.activeGeneration != expectedGen || this.tier4Generation.get() != expectedTier4Gen) {
            return null;
        }
        ConstPool mapped = pool.map(entry -> {
            if (isClosed() || this.activeGeneration != expectedGen || this.tier4Generation.get() != expectedTier4Gen) {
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
        if (isClosed() || this.activeGeneration != expectedGen || this.tier4Generation.get() != expectedTier4Gen) {
            return null;
        }
        return mapped;
    }

    /**
     * Standalone Phase-2 compilation bridge (retained for test parity &amp; non-fused callers).
     */
    @Nullable
    MethodHandle compileTier4Phase2(IrFunction irFn) {
        return compileTier4Phase2(this.activeGeneration, snapshotObjectiveKinds(), this.tier4Generation.get(),
                runtime.currentObjectiveChangeStamp(), irFn);
    }

    @Nullable
    private MethodHandle compileTier4Phase2(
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
                    ? IrPassPipeline.structuralOnly().runWithStats(rawPack, irFn.id(), new AnalysisManager(), true).pack()
                    : IrPassPipeline.structuralOnly().run(rawPack);
            IrFunction optFn = optPack.function(irFn.id());
            if (optFn == null) {
                return null;
            }

            EffectAnalyzer effects = new EffectAnalyzer(optPack);
            ContextLivenessAnalysis liveness = new ContextLivenessAnalysis(optPack, effects);
            SemanticToCfgLowerer lowerer = new SemanticToCfgLowerer(true, true, true)
                    .withCfgInlining(!runtime.config().strictQuota());
            McfBytecodeCompiler compiler = new McfBytecodeCompiler(ABI, McfBytecodeCompiler.DEFAULT_SPLIT_BUDGET_BYTES);
            McfBytecodeCompiler.CompiledArtifact art = compiler.compileFunction(
                    optFn, optPack, lowerer, effects, liveness, runtime);
            if (verify) {
                if (art.lowered() != null) {
                    IrVerifier.assertValid(art.lowered());
                }
                HiddenClassLoader.verifyBytecode(art.bytecode(), ServerJitManager.class.getClassLoader());
            }
            if (isClosed() || this.activeGeneration != gen || this.tier4Generation.get() != t4Gen) {
                return null;
            }
            ConstPool linkedPool = linkTier4ConstPool(art.constPool(), gen, t4Gen);
            if (linkedPool == null) {
                return null;
            }
            HiddenClassLoader.LoadedClass loaded = HiddenClassLoader.defineHidden(
                    art.bytecode(), linkedPool, art.entryMethodName(), ABI.macroMethodType());
            return loaded.entryHandle();
        } catch (VirtualMachineError vme) {
            throw vme;
        } catch (IrVerifier.IrVerificationException | AssertionError ve) {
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

    public int rawSourceCount() {
        ServerGeneration gen = this.activeGeneration;
        if (gen.library != null) {
            return gen.library.getFunctions().size();
        }
        return gen.rawSources.size();
    }

    public List<CompiledSlotInfo> topCompiledSlots(int limit) {
        List<CompiledSlotInfo> out = new ArrayList<>();
        for (CompiledKey k : compiledSlotKeys) {
            TieredCallSiteRuntime.Tier t = runtime.tierOf(k.id(), k.isMacro());
            if (t == TieredCallSiteRuntime.Tier.TIER_1_COMPILED
                    || t == TieredCallSiteRuntime.Tier.TIER_2_SPECIALIZED) {
                out.add(new CompiledSlotInfo(k.id(), k.isMacro(), runtime.invocationCount(k.id(), k.isMacro())));
            }
        }
        out.sort(Comparator.comparingLong(CompiledSlotInfo::invocations).reversed());
        return out.size() <= limit ? out : out.subList(0, limit);
    }

    // =========================================================================
    // 3. RELOAD, ASSUMPTION DEOPTIMIZATION & SHUTDOWN
    // =========================================================================

    public void onReload(ServerFunctionLibrary newLibrary) {
        Map<net.minecraft.resources.Identifier, CommandFunction<CommandSourceStack>> loadedFns =
                newLibrary != null ? newLibrary.getFunctions() : Map.of();
        Map<net.minecraft.resources.Identifier, List<String>> snappedSources =
                FunctionSourceCapture.snapshotAndPrune(loadedFns.keySet());

        CommandDispatcher<CommandSourceStack> disp = safeGetDispatcher(server);
        CommandSourceStack compSrc = safeGetCompileSource(server);
        var regLookup = safeGetReloadableRegistries(server);
        DynamicOps<JsonElement> predOps = safeGetPredicateJsonOps(server);

        ServerGeneration newGen = new ServerGeneration(
                newLibrary, disp, compSrc, snappedSources, regLookup, predOps);
        this.activeGeneration = newGen;
        this.tier4Generation.incrementAndGet();
        tier4AssumedDummyObjectives.clear();
        drainStaleTier4QueuedTasks();
        invalidateObjectiveSnapshotCache();
        runtime.reload(new ServerLazyFunctionProvider(newGen), this::tier0FallbackInvoke);
        plainCmdWarmup.clear();
        macroCmdWarmup.clear();
        caches.clearOnReload();
        predicateFastPath.clearCaches();
        commandBlockExecutor.onReload();
        PredicateRuntimeBridge.clearThreadLocals();
    }

    /**
     * ADR-3 #6: Global deoptimization of all compiled functions (backwards-compatible overload).
     */
    public void onScoreboardObjectiveAssumptionChanged() {
        onScoreboardObjectiveAssumptionChanged(null);
    }

    /**
     * ADR-3 #6 fine-grained scoreboard assumption invalidation:
     * <ul>
     *   <li>{@code rawIrCache} is 100% scoreboard-independent (lifted with neutral {@code Map.of()}),
     *       so it NEVER needs eviction on scoreboard mutations and can never be poisoned by in-flight lifts.</li>
     *   <li>When {@code objectiveName == null}: performs global invalidation across all compiled slots.</li>
     *   <li>When {@code objectiveName != null}: clears score cache, invalidates cached objective snapshot,
     *       and selectively invalidates ONLY compiled slots whose closure assumed {@code objectiveName} was
     *       {@code DUMMY}. If no compiled function assumed {@code objectiveName} was {@code DUMMY}, triggers
     *       ZERO deopts and leaves all unrelated compiled functions, warmup counters, and predicate caches intact!</li>
     * </ul>
     */
    public void onScoreboardObjectiveAssumptionChanged(@Nullable String objectiveName) {
        invalidateObjectiveSnapshotCache();
        caches.clearScoreCache();
        commandBlockExecutor.onScoreboardAssumptionChanged(objectiveName);
        boolean global = (objectiveName == null || objectiveName.isEmpty());
        int invCount = runtime.invalidateObjectiveAssumption(
                objectiveName, global ? "scoreboard_objective_changed" : ("scoreboard_objective:" + objectiveName));
        boolean tier4Affected = global
                || tier4AssumedDummyObjectives.contains(objectiveName)
                || anyTier4LineMentions(objectiveName);
        if (tier4Affected) {
            this.tier4Generation.incrementAndGet();
            tier4AssumedDummyObjectives.clear();
            drainStaleTier4QueuedTasks();
            caches.clearTier4Caches();
        }
        if (global || invCount != 0 || tier4Affected) {
            runtime.clearMacroInterceptorHandles();
            ServerGeneration gen = this.activeGeneration;
            if (gen != null) {
                gen.dynamicTargets.clear();
            }
        }
        if (global) {
            caches.clearPredicateCaches();
            predicateFastPath.clearCaches();
            plainCmdWarmup.clear();
            macroCmdWarmup.clear();
        }
    }

    private boolean anyTier4LineMentions(String objectiveName) {
        for (Tier4FusedMacroLine<CommandSourceStack> line : caches.packratTier4Lines.snapshotValues()) {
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

    public void invalidateObjectiveSnapshotCache() {
        objectiveSnapshotEpoch.incrementAndGet();
        cachedObjectiveSnapshot = null;
    }

    @Override
    public void close() {
        BY_RUNTIME.remove(this.runtime, this);
        this.tier4Generation.incrementAndGet();
        runtime.close();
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
            runtime.awaitExecutorTermination(2_000L);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        }
        invalidateObjectiveSnapshotCache();
        tier4AssumedDummyObjectives.clear();
        activeGeneration = new ServerGeneration(null, null, null, Map.of(), null, JsonOps.INSTANCE);
        plainCmdWarmup.clear();
        macroCmdWarmup.clear();
        compiledSlotKeys.clear();
        caches.clearAll();
        predicateFastPath.clearCaches();
        commandBlockExecutor.close();
        ArrayDeque<ActiveFrame> stack = activeStack.get();
        if (stack != null) {
            while (!stack.isEmpty()) {
                ActiveFrame f = stack.pop();
                if (f.ownedSharedCtx != null) {
                    f.ownedSharedCtx.close();
                }
            }
        }
        activeStack.remove();
    }

    // =========================================================================
    // 4. ENTRYPOINT INTERCEPTION (ServerFunctionManager & FunctionCommand)
    // =========================================================================

    /**
     * Surgical one-shot bypass consumed by {@code MixinServerFunctionManager.mcfjit$interceptExecute}
     * when {@link #tryExecuteTagBatch} delegates a single uncompiled/macro member back to Vanilla.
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
     * profiler scope, and fault isolation (zero cross-datapack coupling!).
     *
     * @return {@code true} iff this method executed all members and the Mixin should cancel Vanilla.
     */
    public boolean tryExecuteTagBatch(
            @Nullable Collection<CommandFunction<CommandSourceStack>> functions,
            Supplier<CommandSourceStack> gameLoopSenderSupplier,
            BiConsumer<CommandFunction<CommandSourceStack>, CommandSourceStack> vanillaExecuteFallback,
            ProfilerFiller profiler,
            String tagLabel
    ) {
        if (functions == null || functions.size() < 2
                || !isEnabled() || isClosed() || isAtSafeStackDepth()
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

        JitExecState state = borrowState(level, null, sender);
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
                    if (batchFrame != null && batchFrame.ownedSharedCtx != null) {
                        ExecutionContext<CommandSourceStack> owned = batchFrame.ownedSharedCtx;
                        batchFrame.ownedSharedCtx = null;
                        try {
                            CommandDispatchRuntimeOps.drainResidualOwnedContext(owned, state);
                        } finally {
                            owned.close();
                        }
                    }
                    // Refresh sender only if /setworldspawn or respawn dimension changed mid-tick!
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
                ResourceId fnId = McIds.toResourceId(fn.id());
                TieredCallSiteRuntime.Tier tier = runtime.tierOf(fnId, false);
                if (tier == TieredCallSiteRuntime.Tier.FAILED_FALLBACK
                        || tier == TieredCallSiteRuntime.Tier.TIER_1_COMPILING) {
                    tier0VanillaInvocations.increment();
                    runBatchMemberVanillaFallback(stack, batchFrame, fn, sender, vanillaExecuteFallback);
                    continue;
                }

                int quota;
                int forks;
                var rules = level.getGameRules();
                if (rules != null) {
                    //? if >=1.21.11 {
                    quota = rules.get(GameRules.MAX_COMMAND_SEQUENCE_LENGTH);
                    forks = rules.get(GameRules.MAX_COMMAND_FORKS);
                    //? } else {
                    //quota = rules.getInt(GameRules.RULE_MAX_COMMAND_CHAIN_LENGTH);
                    //forks = rules.getInt(GameRules.RULE_MAX_COMMAND_FORK_COUNT);
                    //? }
                } else {
                    quota = 65536;
                    forks = 65536;
                }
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
            //? if >=1.21.11 {
            return srv.findRespawnDimension();
            //? } else {
            //return srv.overworld();
            //? }
        } catch (NullPointerException ignored) {
            return null;
        }
    }

    @Nullable
    private static BlockPos currentSpawnPos(@Nullable MinecraftServer srv, @Nullable ServerLevel level) {
        try {
            //? if >=1.21.11 {
            if (srv == null) return null;
            var rd = srv.getRespawnData();
            return rd != null ? rd.pos() : null;
            //? } else {
            //return level != null ? level.getSharedSpawnPos() : null;
            //? }
        } catch (NullPointerException ignored) {
            return null;
        }
    }

    /**
     * Entrypoint invoked by {@code MixinServerFunctionManager} for top-level {@code ServerFunctionManager.execute}.
     */
    public ExecOutcome tryExecuteEntry(
            CommandFunction<CommandSourceStack> fn,
            CommandSourceStack source,
            @Nullable CompoundTag macroArgsTag,
            @Nullable CommandResultCallback callback
    ) {
        if (!isEnabled() || isClosed() || fn == null || source == null) {
            return ExecOutcome.PRE_EXEC_FALLBACK;
        }
        totalEntryInvocations.increment();
        boolean isMacro = (macroArgsTag != null) && (fn instanceof MacroFunction<?>);
        ResourceId fnId = McIds.toResourceId(fn.id());

        TieredCallSiteRuntime.Tier tier = runtime.tierOf(fnId, isMacro);
        if (tier == TieredCallSiteRuntime.Tier.FAILED_FALLBACK
                || tier == TieredCallSiteRuntime.Tier.TIER_1_COMPILING) {
            tier0VanillaInvocations.increment();
            return ExecOutcome.PRE_EXEC_FALLBACK;
        }

        Object[] boundArgs = null;
        List<MacroParamSchema> boundParams = null;
        if (isMacro) {
            if (!hasAllRequiredMacroParams(fn, macroArgsTag)) {
                return ExecOutcome.PRE_EXEC_FALLBACK;
            }
            if (tier == TieredCallSiteRuntime.Tier.TIER_1_COMPILED
                    || tier == TieredCallSiteRuntime.Tier.TIER_2_SPECIALIZED) {
                List<MacroParamSchema> params = runtime.compiledMacroParams(fnId);
                if (params == null) {
                    tier0VanillaInvocations.increment();
                    return ExecOutcome.PRE_EXEC_FALLBACK;
                }
                boundArgs = bindCompoundToMacroArgsStrict(params, macroArgsTag);
                if (boundArgs == null) {
                    tier0VanillaInvocations.increment();
                    return ExecOutcome.PRE_EXEC_FALLBACK;
                }
                boundParams = params;
            } else {
                List<MacroParamSchema> cachedParams = macroParamsFor(fnId);
                if (cachedParams != null) {
                    boundArgs = bindCompoundToMacroArgsStrict(cachedParams, macroArgsTag);
                    if (boundArgs == null) {
                        tier0VanillaInvocations.increment();
                        return ExecOutcome.PRE_EXEC_FALLBACK;
                    }
                    boundParams = cachedParams;
                }
            }
        }

        ExecutionContext<?> effectiveCtx = currentVanillaExecutionContext();
        ExecOutcome outcome = executeViaRuntime(
                fnId, isMacro, source, macroArgsTag, boundArgs, boundParams, callback, null, effectiveCtx, true);
        if (outcome == ExecOutcome.PRE_EXEC_FALLBACK) {
            tier0VanillaInvocations.increment();
        } else {
            jitEntryInvocations.increment();
        }
        return outcome;
    }

    /**
     * Pre-cancellation gate invoked by {@code MixinFunctionCommand.instantiateAndQueueFunctions}.
     * Validates macro arguments BEFORE cancelling Vanilla so missing/invalid args throw exact
     * Vanilla {@code CommandSyntaxException}, and avoids slot creation for cold 1-shot functions.
     */
    @Nullable
    public PreparedCall prepareFunctionCommandCall(
            CommandFunction<CommandSourceStack> mcFn,
            boolean isMacroCall,
            @Nullable CompoundTag arguments
    ) {
        if (!isEnabled() || isClosed() || mcFn == null || isAtSafeStackDepth()) {
            return null;
        }
        totalEntryInvocations.increment();
        ResourceId fnId = McIds.toResourceId(mcFn.id());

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
        var warmupCache = isMacroCall ? macroCmdWarmup : plainCmdWarmup;
        AtomicInteger counter = warmupCache.computeIfAbsent(fnId, k -> new AtomicInteger(0));
        int count = counter.incrementAndGet();
        if (count < T1_THRESHOLD) {
            tier0VanillaInvocations.increment();
            return null;
        }

        int estOps = Mc121FunctionLifter.estimateClosureCompileCost(
                mcFn, activeGeneration.rawSources.get(caches.toMcId(fnId)));
        if (estOps < 0) {
            tier0VanillaInvocations.increment();
            return null;
        }

        if (estOps > runtime.asyncCompileOpThreshold()) {
            // Trigger non-blocking async compilation directly via TieredCallSiteRuntime without executing!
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
     * <ol>
     *   <li>Hot hit: invokes the compiled single-class {@link Tier4FusedMacroFunction} lock-free.</li>
     *   <li>Warmup discovery: parses ALL lines ONCE via {@link Tier4FusedMacroFunction#instantiateAndLearnFromRawArgs}
     *       and executes the learned {@code ContextChain}s directly via Battle C2 (ZERO duplicate parse,
     *       ZERO throwaway per-line {@link Tier4FusedMacroLine} HiddenClasses!).</li>
     *   <li>Discovery ended (megamorphic/declined): releases Packrat fallback {@code MemoTable}s and
     *       returns {@code null} so the caller falls through cleanly to Tier-1 / bimodal fallback.</li>
     * </ol>
     */
    @Nullable
    private ExecOutcome tryExecuteWholeFunctionTier4(
            ResourceId fnId,
            @Nullable Tier4FusedMacroFunction<CommandSourceStack> preResolvedFnTier4,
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
        Tier4FusedMacroFunction<CommandSourceStack> fnTier4 =
                preResolvedFnTier4 != null ? preResolvedFnTier4 : getOrCreateTier4MacroFunction(fnId);
        if (fnTier4 == null) {
            return null;
        }
        CommandSourceStack tier4Source;
        if (fallbackPermSource == null
                && state.cachedPermBaseRef == state.baseSource
                && state.cachedEffectivePermSource instanceof CommandSourceStack cachedEff) {
            tier4Source = cachedEff;
        } else {
            CommandSourceStack effPermSource =
                    CommandDispatchRuntimeOps.resolveEffectiveCommandParseSource(state, server, caches);
            tier4Source = effPermSource != null ? effPermSource : fallbackPermSource;
            if (tier4Source == null && state.baseSource instanceof CommandSourceStack base) {
                tier4Source = base;
            }
        }
        if (tier4Source == null) {
            return null;
        }
        final int savedSpillDepth = state.spillDepth;
        boolean hit;
        try {
            hit = (tier4Source == state.cachedEffectivePermSource)
                    ? fnTier4.tryExecuteFusedWithPermKey(
                            tier4Source, state.cachedEffectivePermKey, boundArgs,
                            state, level, executor, x, y, z, yaw, pitch, ctxFlags)
                    : fnTier4.tryExecuteFused(
                            tier4Source, boundArgs, state, level, executor, x, y, z, yaw, pitch, ctxFlags);
        } catch (VirtualMachineError vme) {
            throw vme;
        } catch (Throwable t) {
            if (state.spillDepth > savedSpillDepth) {
                if (state.spillDrainHook != null) {
                    state.spillDrainHook.drainPendingSpillsForState(state);
                } else {
                    ScoreRuntimeOps.drainPendingSpillsForState(state);
                }
            }
            LOGGER.error("Tier-4 fused macro execution error in {}", fnId, t);
            return ExecOutcome.MID_EXEC_FAILED;
        }
        if (hit) {
            packratTier4Hits.increment();
            return ExecOutcome.EXECUTED_OK;
        }
        return tryExecuteWholeFunctionTier4Slow(
                fnId, fnTier4, tier4Source, boundArgs, state, level, executor, x, y, z, yaw, pitch, ctxFlags);
    }

    @Nullable
    private CommandSourceStack resolveDirectPermSource(JitExecState state) {
        return CommandDispatchRuntimeOps.resolveEffectiveCommandParseSource(state, server, caches);
    }

    private void handleDirectTier4Exception(ResourceId fnId, JitExecState state, Throwable t) throws Throwable {
        if (TieredCallSiteRuntime.isCalleeExecutionFailure(t)) {
            throw t;
        }
        if (state != null && state.spillDepth > 0) {
            if (state.spillDrainHook != null) {
                state.spillDrainHook.drainPendingSpillsForState(state);
            } else {
                ScoreRuntimeOps.drainPendingSpillsForState(state);
            }
        }
        runtime.resetDirectMacroCallSite(fnId);
        LOGGER.error("Tier-4 direct macro execution error in {}", fnId, t);
        throw TieredCallSiteRuntime.newCalleeExecutionFailure(t);
    }

    /**
     * Binds stabilized 1-shape ({@link DirectTier4Mono}) or 2-shape ({@link DirectTier4Bi}) whole-function
     * Tier-4 macros directly onto the macro {@link MutableCallSite} (and resets cleanly if a 3rd shape,
     * guard-state shape, or megamorphic/evicted scope makes direct binding ineligible).
     */
    private void onTier4WholeFunctionShapePublished(
            ResourceId fnId,
            Tier4FusedMacroFunction<CommandSourceStack> fnTier4,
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
        Tier4FusedMacroFunction.DirectShapeSnapshot<CommandSourceStack> snap =
                fnTier4.directZeroStringifySnapshot(scopeCacheKey);
        if (snap == null || snap.invokers().isEmpty() || snap.invokers().size() > 2) {
            runtime.resetDirectMacroCallSite(fnId);
            return;
        }
        List<FusedMacroInvoker<CommandSourceStack>> invokers = snap.invokers();
        Object expectedPermKey = snap.permKey();
        if (invokers.size() == 1) {
            FusedMacroInvoker<CommandSourceStack> inv0 = invokers.get(0);
            runtime.installDirectMacroCallSite(fnId, expectedRuntimeGen, fallback ->
                    MH_DIRECT_TIER4_MONO.bindTo(new DirectTier4Mono(this, fnId, fnTier4, expectedPermKey, inv0, fallback)));
        } else {
            FusedMacroInvoker<CommandSourceStack> inv0 = invokers.get(0);
            FusedMacroInvoker<CommandSourceStack> inv1 = invokers.get(1);
            runtime.installDirectMacroCallSite(fnId, expectedRuntimeGen, fallback ->
                    MH_DIRECT_TIER4_BI.bindTo(new DirectTier4Bi(this, fnId, fnTier4, expectedPermKey, inv0, inv1, fallback)));
        }
    }

    @Nullable
    private ExecOutcome tryExecuteWholeFunctionTier4Slow(
            ResourceId fnId,
            Tier4FusedMacroFunction<CommandSourceStack> fnTier4,
            CommandSourceStack tier4Source,
            Object[] boundArgs,
            JitExecState state,
            ServerLevel level,
            Entity executor,
            double x, double y, double z,
            float yaw, float pitch,
            int ctxFlags
    ) {
        if (fnTier4.needsDiscovery(tier4Source)) {
            Tier4FusedMacroFunction.AtomicEvalResult<CommandSourceStack> res =
                    fnTier4.instantiateAndLearnFromRawArgs(tier4Source, boundArgs);
            if (res.succeeded()) {
                CommandDispatchRuntimeOps.executeLearnedTier4Chains(
                        state, level, executor, x, y, z, yaw, pitch, ctxFlags, res.chains());
                return ExecOutcome.EXECUTED_OK;
            }
            return ExecOutcome.PRE_EXEC_FALLBACK;
        }
        if (fnTier4.isPermanentlyRetired()) {
            runtime.detachMacroInterceptor(fnId);
        } else if (runtime.hasDirectMacroOverride(fnId) && fnTier4.stats().hasMegamorphicLine()) {
            runtime.resetDirectMacroCallSite(fnId);
        }
        fnTier4.releaseFallbackState(tier4Source);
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
        if (!isEnabled() || isClosed() || call == null || source == null) {
            return ExecOutcome.PRE_EXEC_FALLBACK;
        }
        ExecutionContext<?> effectiveCtx = enclosingContext != null ? enclosingContext : currentVanillaExecutionContext();
        ExecOutcome outcome = executeViaRuntime(
                call.fnId(), call.isMacro(), source, macroArgsTag,
                call.preparedMacroArgs(), call.preparedMacroParams(),
                callback, returnParentFrame, effectiveCtx, deductEntryQuota);
        if (outcome == ExecOutcome.PRE_EXEC_FALLBACK) {
            tier0VanillaInvocations.increment();
        } else {
            jitEntryInvocations.increment();
        }
        return outcome;
    }

    private ExecOutcome executeViaRuntime(
            ResourceId fnId,
            boolean isMacro,
            CommandSourceStack source,
            @Nullable CompoundTag macroArgsTag,
            @Nullable Object[] prevalidatedMacroArgs,
            @Nullable List<MacroParamSchema> prevalidatedMacroParams,
            @Nullable CommandResultCallback callback,
            @Nullable Frame returnParentFrame,
            @Nullable ExecutionContext<?> enclosingContext,
            boolean deductEntryQuota
    ) {
        ServerLevel level = source.getLevel();
        if (level != null) {
            ScoreRuntimeOps.drainIfActive(level.getScoreboard());
        }
        Entity executor = source.getEntity();
        Vec3 pos = source.getPosition();
        Vec2 rot = source.getRotation();
        int ctxFlags = source.getAnchor() == EntityAnchorArgument.Anchor.EYES
                ? AnchorKind.EYES.flagBit() : AnchorKind.FEET.flagBit();

        JitExecState state = borrowState(level, enclosingContext, source);
        boolean deducted = false;
        try {
            if (state.remainingQuota <= 0) {
                return ExecOutcome.EXECUTED_OK;
            }
            if (deductEntryQuota) {
                // Match Vanilla CallFunction.execute calling executionContext.incrementCost() on entry!
                state.remainingQuota--;
                deducted = true;
            }
            ExecOutcome outcome;
            if (isMacro) {
                Object[] args = prevalidatedMacroArgs;
                List<MacroParamSchema> expectedParams = prevalidatedMacroParams;
                if (args == null) {
                    List<MacroParamSchema> params = macroParamsFor(fnId);
                    if (params != null) {
                        args = bindCompoundToMacroArgsStrict(params, macroArgsTag);
                        if (args == null) {
                            if (deducted) state.remainingQuota++;
                            return ExecOutcome.PRE_EXEC_FALLBACK;
                        }
                        expectedParams = params;
                    } else if (runtime.tierOf(fnId, true) != TieredCallSiteRuntime.Tier.TIER_0_FALLBACK) {
                        // Compiled/non-warmup macro with unavailable schema: fail closed, NEVER substitute EMPTY_ARGS!
                        if (deducted) state.remainingQuota++;
                        return ExecOutcome.PRE_EXEC_FALLBACK;
                    }
                }
                // Wave R4 Whole-Function Atomic Tier-4 Fast Path (B3 + B4): single-parse atomic warmup
                // & single-class unboxed hot execution with ZERO throwaway per-line Tier-4 compilations!
                if (args != null) {
                    ExecOutcome tier4Out = tryExecuteWholeFunctionTier4(
                            fnId, null, args, state, level, executor,
                            pos.x, pos.y, pos.z, rot.y, rot.x, ctxFlags, source);
                    outcome = tier4Out != null
                            ? tier4Out
                            : runtime.tryExecuteMacroPrevalidated(
                                    fnId, state, level, executor, pos.x, pos.y, pos.z, rot.y, rot.x, ctxFlags,
                                    args, expectedParams);
                } else {
                    outcome = runtime.tryExecuteMacro(
                            fnId, state, level, executor, pos.x, pos.y, pos.z, rot.y, rot.x, ctxFlags, null);
                }
            } else {
                outcome = runtime.tryExecute(
                        fnId, state, level, executor, pos.x, pos.y, pos.z, rot.y, rot.x, ctxFlags);
            }
            if (outcome == ExecOutcome.PRE_EXEC_FALLBACK) {
                if (deducted) state.remainingQuota++;
                return ExecOutcome.PRE_EXEC_FALLBACK;
            }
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
            releaseState(state, enclosingContext);
        }
    }

    // =========================================================================
    // 5. RUNTIME CALLSITES (Dynamic Macro, #Tag, execute if function, Vanilla Sub-Function)
    // =========================================================================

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
        if (!isEnabled() || isClosed() || fnId == null || state == null) return ExecOutcome.PRE_EXEC_FALLBACK;
        if (level != null) {
            ScoreRuntimeOps.drainIfActive(level.getScoreboard());
        }
        if (state.callDepth >= state.safeStackDepth) {
            return ExecOutcome.PRE_EXEC_FALLBACK;
        }
        boolean hasArgs = macroArgsTag != null;

        // Hot fast-path: check already-compiled or settled slots BEFORE any library lookup or objective snapshot!
        boolean isMacroTarget;
        TieredCallSiteRuntime.Tier tier;
        TieredCallSiteRuntime.Tier primaryTier = runtime.tierOf(fnId, hasArgs);
        if (primaryTier == TieredCallSiteRuntime.Tier.TIER_1_COMPILED
                || primaryTier == TieredCallSiteRuntime.Tier.TIER_2_SPECIALIZED) {
            isMacroTarget = hasArgs;
            tier = primaryTier;
        } else if (hasArgs && (runtime.tierOf(fnId, false) == TieredCallSiteRuntime.Tier.TIER_1_COMPILED
                || runtime.tierOf(fnId, false) == TieredCallSiteRuntime.Tier.TIER_2_SPECIALIZED)) {
            isMacroTarget = false;
            tier = runtime.tierOf(fnId, false);
        } else if (primaryTier == TieredCallSiteRuntime.Tier.FAILED_FALLBACK
                || primaryTier == TieredCallSiteRuntime.Tier.TIER_1_COMPILING) {
            return ExecOutcome.PRE_EXEC_FALLBACK;
        } else {
            ServerGeneration gen = this.activeGeneration;
            ServerFunctionLibrary lib = gen.library;
            if (lib == null) return ExecOutcome.PRE_EXEC_FALLBACK;
            Optional<CommandFunction<CommandSourceStack>> optFn = lib.getFunction(caches.toMcId(fnId));
            if (optFn.isEmpty()) return ExecOutcome.PRE_EXEC_FALLBACK;
            isMacroTarget = optFn.get() instanceof MacroFunction<?>;
            if (isMacroTarget && !hasArgs) {
                return ExecOutcome.PRE_EXEC_FALLBACK;
            }
            tier = runtime.tierOf(fnId, isMacroTarget);
            if (tier == TieredCallSiteRuntime.Tier.FAILED_FALLBACK
                    || tier == TieredCallSiteRuntime.Tier.TIER_1_COMPILING) {
                return ExecOutcome.PRE_EXEC_FALLBACK;
            }
        }

        Object[] boundArgs = null;
        List<MacroParamSchema> boundParams = null;
        if (isMacroTarget) {
            List<MacroParamSchema> params = (tier != TieredCallSiteRuntime.Tier.TIER_0_FALLBACK)
                    ? runtime.compiledMacroParams(fnId)
                    : macroParamsFor(fnId);
            if (params != null) {
                boundArgs = bindCompoundToMacroArgsStrict(params, macroArgsTag, borrowSafeMacroArgs);
                if (boundArgs == null) {
                    return ExecOutcome.PRE_EXEC_FALLBACK;
                }
                boundParams = params;
            } else if (tier != TieredCallSiteRuntime.Tier.TIER_0_FALLBACK) {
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

        ExecOutcome outcome = null;
        if (isMacroTarget) {
            // B3 + B4: Try whole-function atomic Tier-4 FIRST (handles both single-parse warmup and
            // fused hot execution without compiling throwaway Tier-1 or per-line Tier-4 HiddenClasses!)
            if (boundArgs != null) {
                state.callDepth++;
                try {
                    outcome = tryExecuteWholeFunctionTier4(
                            fnId, null, boundArgs, state, level, executor,
                            x, y, z, yaw, pitch, ctxFlags, null);
                } finally {
                    state.callDepth--;
                }
            }
            if (outcome == null) {
                // Whole-function Tier-4 declined/megamorphic/no dynamic lines -> Tier-1 fallback
                if (tier == TieredCallSiteRuntime.Tier.TIER_0_FALLBACK) {
                    var counter = macroCmdWarmup.computeIfAbsent(fnId, k -> new AtomicInteger(0));
                    if (counter.incrementAndGet() < T1_THRESHOLD) {
                        restoreSavedReturn(state, savedHasRet, savedRetSucc, savedRetVal);
                        return ExecOutcome.PRE_EXEC_FALLBACK;
                    }
                    ServerGeneration gen = this.activeGeneration;
                    var mcId = caches.toMcId(fnId);
                    CommandFunction<CommandSourceStack> mcFn =
                            gen.library != null ? gen.library.getFunction(mcId).orElse(null) : null;
                    int estOps = Mc121FunctionLifter.estimateClosureCompileCost(mcFn, gen.rawSources.get(mcId));
                    if (estOps > runtime.asyncCompileOpThreshold()) {
                        runtime.requestAsyncCompile(fnId, true);
                        restoreSavedReturn(state, savedHasRet, savedRetSucc, savedRetVal);
                        return ExecOutcome.PRE_EXEC_FALLBACK;
                    }
                    try {
                        runtime.compileNow(fnId, true);
                    } catch (IllegalStateException ex) {
                        restoreSavedReturn(state, savedHasRet, savedRetSucc, savedRetVal);
                        return ExecOutcome.PRE_EXEC_FALLBACK;
                    }
                    List<MacroParamSchema> params = runtime.compiledMacroParams(fnId);
                    if (params == null) {
                        restoreSavedReturn(state, savedHasRet, savedRetSucc, savedRetVal);
                        return ExecOutcome.PRE_EXEC_FALLBACK;
                    }
                    boundArgs = bindCompoundToMacroArgsStrict(params, macroArgsTag, borrowSafeMacroArgs);
                    if (boundArgs == null) {
                        restoreSavedReturn(state, savedHasRet, savedRetSucc, savedRetVal);
                        return ExecOutcome.PRE_EXEC_FALLBACK;
                    }
                    boundParams = params;
                }
                state.callDepth++;
                try {
                    outcome = boundArgs != null
                            ? runtime.tryExecuteMacroPrevalidated(
                                    fnId, state, level, executor, x, y, z, yaw, pitch, ctxFlags, boundArgs, boundParams)
                            : runtime.tryExecuteMacro(
                                    fnId, state, level, executor, x, y, z, yaw, pitch, ctxFlags, null);
                } finally {
                    state.callDepth--;
                }
            }
        } else {
            state.callDepth++;
            try {
                outcome = runtime.tryExecute(
                        fnId, state, level, executor, x, y, z, yaw, pitch, ctxFlags);
            } finally {
                state.callDepth--;
            }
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
                restoreSavedReturn(state, savedHasRet, savedRetSucc, savedRetVal);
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
            restoreSavedReturn(state, savedHasRet, savedRetSucc, savedRetVal);
        }
        return outcome;
    }

    private static void restoreSavedReturn(JitExecState state, boolean hasRet, boolean retSucc, int retVal) {
        state.hasReturned = hasRet;
        state.returnSuccess = retSucc;
        state.returnValue = retVal;
    }

    int dynamicTargetCacheSize() {
        return activeGeneration.dynamicTargets.size();
    }

    /**
     * O(1) string-keyed fast-path dispatch for Layer-2 dynamic function calls ({@code $function ns:$(var)}).
     * <p>
     * On hot hits, resolves {@code targetIdStr} directly to the compiled {@link TieredCallSiteRuntime.FunctionSlot}
     * via a single lock-free {@link BoundedReadCache} lookup (zero {@link ResourceId} allocation/parsing,
     * zero {@code ConcurrentHashMap<ResourceId, FunctionSlot>} lookups, no 32-entry cap).
     * Automatically resets on {@code /reload} (per-{@link ServerGeneration}) and assumption deoptimization
     * ({@code runtimeGenerationId} check), falling back cleanly to {@link #tryInvokeFromRuntime}.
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
        ResolvedDynamicTarget cached = gen.dynamicTargets.get(targetIdStr);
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
            restoreSavedReturn(state, savedHasRet, savedRetSucc, savedRetVal);
            if (fastOutcome == ExecOutcome.PRE_EXEC_FALLBACK) {
                return ExecOutcome.PRE_EXEC_FALLBACK;
            }
        }

        // Cold / warming-up / reloaded / deopted path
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
            Tier4FusedMacroFunction<CommandSourceStack> fnTier4 = hasArgs ? getOrCreateTier4MacroFunction(targetId) : null;
            boolean isMacro = slot != null || fnTier4 != null;
            if (!isMacro) {
                slot = runtime.getCompiledSlot(targetId, false);
            }
            if (slot != null || fnTier4 != null) {
                List<MacroParamSchema> params = isMacro
                        ? (slot != null ? slot.macroParams() : macroParamsFor(targetId))
                        : List.of();
                if (!isMacro || params != null) {
                    gen.dynamicTargets.put(targetIdStr,
                            new ResolvedDynamicTarget(targetId, postGen, slot, isMacro, params, fnTier4));
                }
            }
        }
        return outcome;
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
        List<ResourceId> targets = resolveTagTargetIds(tagId);
        if (targets.isEmpty()) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return true;
        }
        // Vanilla FunctionCommand validates/instantiates all tag members upfront before running entry 0.
        // If any member is a MacroFunction (called without args), fail before executing anything.
        ServerFunctionLibrary lib = this.activeGeneration.library;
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
                        runVanillaSubFunctionChecked(
                                target, state, level, exec, x, y, z, yaw, pitch, ctxFlags, null);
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
            restoreSavedReturn(state, savedHasRet, savedRetSucc, savedRetVal);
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
        ServerFunctionLibrary lib = this.activeGeneration.library;
        if (lib == null) return false;
        List<ResourceId> targets;
        if (callee instanceof Callee.Tag t) {
            targets = resolveTagTargetIds(this.activeGeneration, t.tagId());
        } else if (callee instanceof Callee.Direct d) {
            if (lib.getFunction(caches.toMcId(d.target())).isEmpty()) return false;
            targets = List.of(d.target());
        } else {
            return false;
        }
        if (targets.isEmpty()) return false;

        // P1-32: Upfront macro validation — `execute if function` passes no macro arguments, so any
        // MacroFunction target fails instantiation upfront before executing entry 0!
        for (int i = 0; i < targets.size(); i++) {
            Optional<CommandFunction<CommandSourceStack>> opt = lib.getFunction(caches.toMcId(targets.get(i)));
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
                    runVanillaSubFunctionChecked(
                            target, state, level, exec, x, y, z, yaw, pitch, ctxFlags, null);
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
            restoreSavedReturn(state, savedHasRet, savedRetSucc, savedRetVal);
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
            CompoundTag macroArgs
    ) {
        boolean shortCircuitReturn = state.returnRunTagCall;
        state.returnRunTagCall = false;
        List<ResourceId> targets = resolveTagTargetIds(tagId);
        ServerFunctionLibrary lib = this.activeGeneration.library;
        if (lib != null) {
            for (int i = 0; i < targets.size(); i++) {
                Optional<CommandFunction<CommandSourceStack>> opt = lib.getFunction(caches.toMcId(targets.get(i)));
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
                boolean instantiated = runVanillaSubFunctionChecked(
                        target, state, level, exec, x, y, z, yaw, pitch, ctxFlags, macroArgs);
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
            List<MacroParamSchema> params = resolveMacroParamsForFallback(fnId);
            tag = new CompoundTag();
            if (params != null && macroArgs != null) {
                for (int i = 0; i < params.size() && i < macroArgs.length; i++) {
                    if (macroArgs[i] != null) {
                        tag.put(params.get(i).name(), NbtRuntimeOps.javaToMcTag(macroArgs[i]));
                    }
                }
            }
        }
        runVanillaSubFunction(fnId, state, level, exec, x, y, z, yaw, pitch, ctxFlags, tag);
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
        runVanillaSubFunctionChecked(fnId, state, level, exec, x, y, z, yaw, pitch, ctxFlags, macroArgs);
    }

    private boolean runVanillaSubFunctionChecked(
            ResourceId fnId,
            JitExecState state,
            ServerLevel level,
            Entity exec,
            double x, double y, double z,
            float yaw, float pitch,
            int ctxFlags,
            @Nullable CompoundTag macroArgs
    ) {
        ServerFunctionLibrary lib = this.activeGeneration.library;
        if (lib == null) return true;
        Optional<CommandFunction<CommandSourceStack>> opt = lib.getFunction(caches.toMcId(fnId));
        if (opt.isEmpty()) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return true;
        }
        CommandFunction<CommandSourceStack> fn = opt.get();
        if (!hasAllRequiredMacroParams(fn, macroArgs)) {
            state.hasReturned = true;
            state.returnSuccess = false;
            state.returnValue = 0;
            state.lastSuccess = false;
            state.lastResult = 0;
            return false;
        }
        CommandDispatcher<CommandSourceStack> disp = dispatcher();
        if (disp == null) return true;

        // Match Vanilla FunctionCommand.queueFunctionsNoReturn: inner commands clear callbacks so
        // retCb fires ONLY on explicit /return (not on every top-level command inside the callee!).
        // Queue CallFunction directly with retCb (ExecutionContext.queueInitialFunctionCall attaches
        // its 4th arg to the unused depth-0 top frame and passes css.callback() to CallFunction!).
        CommandResultCallback retCb = (success, value) -> {
            state.hasReturned = true;
            state.returnSuccess = success;
            state.returnValue = value;
            state.lastSuccess = success;
            state.lastResult = value;
        };
        CommandSourceStack css = CommandDispatchRuntimeOps.materializeSource(
                state, level, exec, x, y, z, yaw, pitch, ctxFlags, CommandResultCallback.EMPTY);
        try {
            //? if >=1.20.5 {
            InstantiatedFunction<CommandSourceStack> inst = fn.instantiate(macroArgs, disp);
            //? } else {
            //InstantiatedFunction<CommandSourceStack> inst = fn.instantiate(macroArgs, disp, css);
            //? }
            CommandDispatchRuntimeOps.runSynchronouslyInFreshContext(level, state,
                    ctx -> ctx.queueNext(new CommandQueueEntry<>(
                            new Frame(0, CommandResultCallback.EMPTY, ctx.frameControlForDepth(0)),
                            new CallFunction<>(inst, retCb, false).bind(css))));
            return true;
        } catch (net.minecraft.commands.FunctionInstantiationException e) {
            state.hasReturned = true;
            state.returnSuccess = false;
            state.returnValue = 0;
            state.lastSuccess = false;
            state.lastResult = 0;
            return false;
        } catch (VirtualMachineError vme) {
            throw vme;
        } catch (Throwable t) {
            LOGGER.warn("Vanilla fallback execution failed for {}: {}", fnId, t.toString());
            return true;
        } finally {
            state.invalidateBlockCache();
            state.invalidateCssCache();
        }
    }

    // =========================================================================
    // 6. LAZY FUNCTION PROVIDER (ZERO-REPARSE BRIGADIER LIFTER + CLOSURE)
    // =========================================================================

    private final class ServerLazyFunctionProvider implements LazyFunctionProvider {
        private final ServerGeneration gen;

        ServerLazyFunctionProvider(ServerGeneration gen) {
            this.gen = gen;
        }

        @Override
        public int estimateOpCount(ResourceId fnId) {
            var mcId = caches.toMcId(fnId);
            CommandFunction<CommandSourceStack> mcFn =
                    gen.library != null ? gen.library.getFunction(mcId).orElse(null) : null;
            List<String> rawLines = gen.rawSources.get(mcId);
            return Mc121FunctionLifter.estimateClosureCompileCost(mcFn, rawLines);
        }

        @Override
        public boolean functionExists(ResourceId fnId) {
            var mcId = caches.toMcId(fnId);
            if (gen.library != null && gen.library.getFunction(mcId).isPresent()) return true;
            return gen.rawSources.containsKey(mcId);
        }

        @Override
        public List<ResourceId> resolveTagTargets(ResourceId tagId) {
            return resolveTagTargetIds(gen, tagId);
        }

        @Override
        public Map<String, ObjectiveKind> snapshotObjectiveKinds() {
            return ServerJitManager.this.snapshotObjectiveKinds();
        }

        @Override
        public Optional<IrPack> loadClosurePack(
                ResourceId rootId, boolean expectMacro, Map<String, ObjectiveKind> objectiveKinds
        ) {
            // P1-34: Abort stale async compilation promptly across /reload or SERVER_STOPPED!
            if (isClosed() || ServerJitManager.this.activeGeneration != gen || Thread.currentThread().isInterrupted()) {
                return Optional.empty();
            }
            IrFunction rawRoot = getOrLiftRawIr(gen, rootId);
            if (rawRoot == null || rawRoot.kind() == FunctionKind.DYNAMIC_MACRO
                    || (rawRoot.kind() == FunctionKind.STRUCTURED_MACRO) != expectMacro
                    || isClosed() || ServerJitManager.this.activeGeneration != gen) {
                return Optional.empty();
            }
            return Optional.of(buildLazyClosurePack(gen, rootId, rawRoot, objectiveKinds));
        }
    }

    @Nullable
    private IrFunction getOrLiftRawIr(ServerGeneration gen, ResourceId fnId) {
        if (isClosed() || this.activeGeneration != gen || Thread.currentThread().isInterrupted()) {
            return null;
        }
        Optional<IrFunction> cached = gen.rawIrCache.get(fnId);
        if (cached != null) return cached.orElse(null);

        var mcId = caches.toMcId(fnId);
        CommandFunction<CommandSourceStack> mcFn =
                gen.library != null ? gen.library.getFunction(mcId).orElse(null) : null;
        List<String> fallbackLines = gen.rawSources.get(mcId);
        if (mcFn == null && fallbackLines == null) {
            return null;
        }

        java.util.function.Function<ResourceId, JsonPredicateLowerer.ResolvedPredicate> predResolver =
                (gen.reloadableRegistries != null) ? id -> resolvePredicate(gen, id) : null;

        // Lift strictly with neutral Map.of() so cached raw IR NEVER bakes transient ScoreSlot.isDummy assumptions!
        // Authoritative objective kinds live exclusively on each compilation's IrPack snapshot.
        IrFunction lifted = Mc121FunctionLifter.liftFunction(
                fnId, mcFn, fallbackLines, gen.dispatcher, gen.compileSource,
                gen.predicateJsonOps, Map.of(), predResolver);
        if (isClosed() || this.activeGeneration != gen || Thread.currentThread().isInterrupted()) {
            return null;
        }
        gen.rawIrCache.put(fnId, Optional.ofNullable(lifted));
        if (lifted != null && !lifted.params().isEmpty()) {
            gen.macroParamSchemas.put(fnId, lifted.params());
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
                    var depMcId = caches.toMcId(dep);
                    CommandFunction<CommandSourceStack> depMcFn =
                            gen.library != null ? gen.library.getFunction(depMcId).orElse(null) : null;
                    int est = Mc121FunctionLifter.estimateEntryCount(depMcFn, gen.rawSources.get(depMcId));
                    if (est > 500) continue;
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

    List<ResourceId> resolveTagTargetIds(ResourceId tagId) {
        return resolveTagTargetIds(this.activeGeneration, tagId);
    }

    private List<ResourceId> resolveTagTargetIds(ServerGeneration gen, ResourceId tagId) {
        ServerFunctionLibrary lib = gen.library;
        if (lib == null) return List.of();
        Collection<CommandFunction<CommandSourceStack>> fns = lib.getTag(caches.toMcId(tagId));
        if (fns.isEmpty()) return List.of();
        List<ResourceId> ids = new ArrayList<>(fns.size());
        for (CommandFunction<CommandSourceStack> f : fns) {
            ids.add(McIds.toResourceId(f.id()));
        }
        return ids;
    }

    @Nullable
    List<MacroParamSchema> macroParamsFor(ResourceId fnId) {
        if (fnId == null) return null;
        List<MacroParamSchema> compiled = runtime.compiledMacroParams(fnId);
        if (compiled != null) {
            return compiled;
        }
        TieredCallSiteRuntime.Tier tier = runtime.tierOf(fnId, true);
        if (tier == TieredCallSiteRuntime.Tier.TIER_1_COMPILED
                || tier == TieredCallSiteRuntime.Tier.TIER_2_SPECIALIZED) {
            return null;
        }
        return activeGeneration.macroParamSchemas.get(fnId);
    }

    @Nullable
    List<MacroParamSchema> resolveMacroParamsForFallback(ResourceId fnId) {
        List<MacroParamSchema> params = macroParamsFor(fnId);
        if (params != null && !params.isEmpty()) {
            return params;
        }
        ServerGeneration gen = this.activeGeneration;
        if (gen.library != null) {
            Optional<CommandFunction<CommandSourceStack>> optFn = gen.library.getFunction(caches.toMcId(fnId));
            if (optFn.isPresent() && optFn.get() instanceof MacroFunction<?> mf) {
                List<String> declared = Mc121FunctionLifter.getMacroParameters(mf);
                if (declared != null && !declared.isEmpty()) {
                    List<MacroParamSchema> out = new ArrayList<>(declared.size());
                    for (String name : declared) {
                        out.add(new MacroParamSchema(name, MacroParamSchema.MacroParamType.ANY));
                    }
                    return out;
                }
            }
        }
        IrFunction raw = getOrLiftRawIr(gen, fnId);
        return raw != null ? raw.params() : null;
    }

    void registerMacroParams(ResourceId fnId, List<MacroParamSchema> params) {
        if (params != null && !params.isEmpty()) {
            activeGeneration.macroParamSchemas.put(fnId, List.copyOf(params));
        }
    }

    void evictMacroParamCacheForTest(ResourceId fnId) {
        if (fnId != null) {
            activeGeneration.macroParamSchemas.remove(fnId);
        }
    }

    void clearMacroParamCacheForTest() {
        activeGeneration.macroParamSchemas.clear();
    }

    // ---- Predicate & Objective Helpers ----

    @Nullable
    public JsonPredicateLowerer.ResolvedPredicate resolvePredicate(ResourceId predId) {
        return resolvePredicate(this.activeGeneration, predId);
    }

    @Nullable
    private static JsonPredicateLowerer.ResolvedPredicate resolvePredicate(ServerGeneration gen, ResourceId predId) {
        if (gen == null || predId == null || gen.reloadableRegistries == null) return null;
        Optional<JsonPredicateLowerer.ResolvedPredicate> cached = gen.predicateCache.get(predId);
        if (cached != null) return cached.orElse(null);
        Optional<JsonPredicateLowerer.ResolvedPredicate> computed = gen.predicateCache.computeIfAbsent(predId, id -> {
            try {
                var mcId = McIds.tryBuild(id.namespace(), id.path());
                if (mcId == null) return Optional.empty();
                //? if >=1.20.5 {
                ResourceKey<LootItemCondition> rk = ResourceKey.create(Registries.PREDICATE, mcId);
                Optional<Holder.Reference<LootItemCondition>> opt = gen.reloadableRegistries
                        .lookup(Registries.PREDICATE)
                        .flatMap(reg -> reg.get(rk));
                if (opt.isEmpty()) return Optional.empty();
                LootItemCondition cond = opt.get().value();
                //? } else {
                //LootItemCondition cond = gen.reloadableRegistries.getElement(LootDataType.PREDICATE, mcId);
                //if (cond == null) return Optional.empty();
                //? }
                JsonElement json = PredicateRuntimeBridge.conditionCodec()
                        .encodeStart(gen.predicateJsonOps, cond)
                        .result().orElse(null);
                return json != null
                        ? Optional.of(JsonPredicateLowerer.ResolvedPredicate.of(json, cond))
                        : Optional.empty();
            } catch (RuntimeException ex) {
                return Optional.empty();
            }
        });
        return computed != null ? computed.orElse(null) : null;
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

    public Map<String, ObjectiveKind> snapshotObjectiveKindsPublic() {
        return server != null ? snapshotObjectiveKinds() : Map.of();
    }

    // =========================================================================
    // 7. RE-ENTRANT JitExecState & OWNED SHARED ExecutionContext MANAGEMENT
    // =========================================================================

    public static ExecutionContext<CommandSourceStack> currentVanillaExecutionContext() {
        ThreadLocal<ExecutionContext<CommandSourceStack>> tl =
                CommandDispatchRuntimeOps.getCurrentExecutionContextThreadLocal();
        return tl != null ? tl.get() : null;
    }

    boolean isActiveState(JitExecState state) {
        ArrayDeque<ActiveFrame> stack = activeStack.get();
        for (ActiveFrame f : stack) {
            if (f.state == state) return true;
        }
        return false;
    }

    void invalidateActiveCssCaches() {
        ArrayDeque<ActiveFrame> stack = activeStack.get();
        if (stack != null && !stack.isEmpty()) {
            for (ActiveFrame f : stack) {
                if (f.state != null) {
                    f.state.invalidateCssCache();
                }
            }
        }
    }

    static void invalidateActiveCssCaches(@Nullable ServerLevel level) {
        if (level == null || level.getServer() == null) return;
        ServerJitManager mgr = get(level.getServer());
        if (mgr != null) {
            mgr.invalidateActiveCssCaches();
        }
    }

    /** Returns {@code true} when currently inside an ADR-3 stack-depth heap-queue trampoline. */
    public boolean isAtSafeStackDepth() {
        ActiveFrame top = activeStack.get().peek();
        return top != null && top.state.callDepth >= top.state.safeStackDepth;
    }

    /**
     * Lazily creates ONE shared {@link ExecutionContext} for the active top-level JIT execution
     * tree so Vanilla/template commands share a single context (zero per-command allocation!).
     * <p>
     * Intentionally does NOT leave the context mounted on {@code Commands.CURRENT_EXECUTION_CONTEXT}
     * between steps: {@link CommandDispatchRuntimeOps#runOnSharedExecutionContext} mounts and
     * restores it strictly around active drain loops so advancement rewards triggered during JIT
     * bytecode are never queued onto an idle context, and {@link #releaseState} drains any residual
     * entries before calling {@link ExecutionContext#close()}.
     */
    ExecutionContext<CommandSourceStack> acquireOwnedSharedContext(JitExecState state, ServerLevel level) {
        return attachOwnedSharedContext(state, CommandDispatchRuntimeOps.createExecutionContext(level, state));
    }

    ExecutionContext<CommandSourceStack> attachOwnedSharedContext(
            JitExecState state, ExecutionContext<CommandSourceStack> ctx
    ) {
        ActiveFrame targetFrame = null;
        ArrayDeque<ActiveFrame> stack = activeStack.get();
        for (ActiveFrame f : stack) {
            if (f.state == state) {
                targetFrame = f;
                break;
            }
        }
        state.executionContext = ctx;
        if (targetFrame != null) {
            targetFrame.ownedSharedCtx = ctx;
        }
        return ctx;
    }

    JitExecState borrowState(
            ServerLevel level, @Nullable ExecutionContext<?> enclosingCtx, @Nullable CommandSourceStack baseSource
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
        } else if (level != null) {
            //? if >=1.21.11 {
            quota = level.getGameRules().get(GameRules.MAX_COMMAND_SEQUENCE_LENGTH);
            forks = level.getGameRules().get(GameRules.MAX_COMMAND_FORKS);
            //? } else {
            //quota = level.getGameRules().getInt(GameRules.RULE_MAX_COMMAND_CHAIN_LENGTH);
            //forks = level.getGameRules().getInt(GameRules.RULE_MAX_COMMAND_FORK_COUNT);
            //? }
            forkLimit = forks;
        } else {
            quota = 65536;
            forks = 65536;
            forkLimit = 65536;
        }

        if (enclosingCtx instanceof AccessorExecutionContext acc) {
            quota = Math.min(quota, Math.max(0, acc.mcfjit$getCommandQuota()));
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

        stack.push(new ActiveFrame(state));
        return state;
    }

    JitExecState borrowState(ServerLevel level, @Nullable ExecutionContext<?> enclosingCtx) {
        return borrowState(level, enclosingCtx, null);
    }

    void releaseState(JitExecState state, @Nullable ExecutionContext<?> enclosingCtx) {
        // Stage 3B exception-unwind safety: flush & detach any pending shadow spill frames FIRST
        if (state.spillDepth > 0) {
            ScoreRuntimeOps.drainPendingSpillsForState(state);
        }
        ArrayDeque<ActiveFrame> stack = activeStack.get();
        ActiveFrame frame = stack.isEmpty() ? null : stack.pop();

        // Drain any residual queued entries on lazily-owned shared ExecutionContext before closing it
        if (frame != null && frame.ownedSharedCtx != null) {
            ExecutionContext<CommandSourceStack> owned = frame.ownedSharedCtx;
            frame.ownedSharedCtx = null;
            try {
                CommandDispatchRuntimeOps.drainResidualOwnedContext(owned, state);
            } finally {
                owned.close();
            }
        }

        int remQuota = Math.max(0, state.remainingQuota);
        int remForks = Math.max(0, state.remainingForks);
        ActiveFrame parentFrame = stack.peek();
        if (parentFrame != null) {
            JitExecState parent = parentFrame.state;
            parent.remainingQuota = Math.min(parent.remainingQuota, remQuota);
            parent.remainingForks = Math.min(parent.remainingForks, remForks);
            // ADR-2/3: invalidate caller's cached block section & CommandSourceStack after nested execution!
            parent.invalidateBlockCache();
            parent.invalidateCssCache();
        }
        if (enclosingCtx instanceof AccessorExecutionContext acc) {
            acc.mcfjit$setCommandQuota(Math.min(acc.mcfjit$getCommandQuota(), remQuota));
        }

        // ADR-7: runtime.releaseState calls state.scrub() nulling ALL object refs before pooling!
        runtime.releaseState(state);
    }

    // =========================================================================
    // 8. MACRO PARAMETER VALIDATION & STATIC HELPERS
    // =========================================================================

    public static boolean hasAllRequiredMacroParams(CommandFunction<?> fn, @Nullable CompoundTag macroArgs) {
        if (!(fn instanceof MacroFunction<?> mf)) {
            return true;
        }
        if (macroArgs == null) {
            return false;
        }
        List<String> params = Mc121FunctionLifter.getMacroParameters(mf);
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
    public static Object[] bindCompoundToMacroArgsStrict(
            @Nullable List<MacroParamSchema> params, @Nullable CompoundTag compound
    ) {
        return bindCompoundToMacroArgsStrict(params, compound, false);
    }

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

    @Nullable
    public static Object[] bindCompoundToMacroArgsStrict(@Nullable IrFunction fn, @Nullable CompoundTag compound) {
        return fn == null ? null : bindCompoundToMacroArgsStrict(fn.params(), compound);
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
                    long v = NbtRuntimeOps.tagLong(lt);
                    yield v >= Integer.MIN_VALUE && v <= Integer.MAX_VALUE;
                }
                if (t instanceof StringTag st) {
                    String s = NbtRuntimeOps.tagString(st);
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
                if (t instanceof NumericTag nt) yield Double.isFinite(NbtRuntimeOps.tagDouble(nt));
                if (t instanceof StringTag st) {
                    String s = NbtRuntimeOps.tagString(st);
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
                if (t instanceof NumericTag nt) yield Float.isFinite((float) NbtRuntimeOps.tagDouble(nt));
                if (t instanceof StringTag st) {
                    String s = NbtRuntimeOps.tagString(st);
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
                yield !s.isEmpty() && McIds.tryParse(s) != null;
            }
            case STRING, NBT, ANY -> true;
        };
    }

    public static ResourceId toResourceId(net.minecraft.resources.Identifier id) {
        return McIds.toResourceId(id);
    }

    public static net.minecraft.resources.Identifier toIdentifier(ResourceId id) {
        return McIds.toMcId(id);
    }

    @Nullable
    private static CommandDispatcher<CommandSourceStack> safeGetDispatcher(@Nullable MinecraftServer srv) {
        if (srv == null) return null;
        try {
            var cmds = srv.getCommands();
            return cmds != null ? cmds.getDispatcher() : null;
        } catch (NullPointerException ignored) {
            return null;
        }
    }

    @Nullable
    private static CommandSourceStack safeGetCompileSource(@Nullable MinecraftServer srv) {
        return CommandDispatchRuntimeOps.createFunctionCompileSource(srv);
    }

    //? if >=1.20.5 {
    @Nullable
    private static HolderGetter.Provider safeGetReloadableRegistries(@Nullable MinecraftServer srv) {
        if (srv == null) return null;
        try {
            var rr = srv.reloadableRegistries();
            return rr != null ? rr.lookup() : null;
        } catch (NullPointerException ignored) {
            return null;
        }
    }
    //? } else {
    //@Nullable
    //private static LootDataResolver safeGetReloadableRegistries(@Nullable MinecraftServer srv) {
    //    if (srv == null) return null;
    //    try {
    //        return srv.getLootData();
    //    } catch (NullPointerException ignored) {
    //        return null;
    //    }
    //}
    //? }

    private static DynamicOps<JsonElement> safeGetPredicateJsonOps(@Nullable MinecraftServer srv) {
        if (srv == null) return JsonOps.INSTANCE;
        try {
            var ra = srv.registryAccess();
            return ra != null ? RegistryOps.create(JsonOps.INSTANCE, ra) : JsonOps.INSTANCE;
        } catch (NullPointerException ignored) {
            return JsonOps.INSTANCE;
        }
    }
}
