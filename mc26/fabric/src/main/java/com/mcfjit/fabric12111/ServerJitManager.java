package com.mcfjit.fabric12111;

import com.google.gson.JsonElement;
import com.mcfjit.fabric12111.mixin.AccessorExecutionContext;
import com.mcfjit.fabric12111.mixin.AccessorMacroFunction;
import com.mcfjit.frontend.FrontendOps;
import com.mcfjit.frontend.predicate.JsonPredicateLowerer;
import com.mcfjit.frontend.template.PolymorphicMacroCache;
import com.mcfjit.ir.model.*;
import com.mcfjit.jit.abi.BridgeDomain;
import com.mcfjit.jit.abi.JitExecState;
import com.mcfjit.jit.abi.RuntimeAbiSpec;
import com.mcfjit.jit.codegen.CallSiteResolver;
import com.mcfjit.jit.codegen.HiddenClassLoader;
import com.mcfjit.jit.codegen.McfBytecodeCompiler;
import com.mcfjit.runtime.BoundedReadCache;
import com.mcfjit.runtime.CompilationListener;
import com.mcfjit.runtime.ExecOutcome;
import com.mcfjit.runtime.LazyFunctionProvider;
import com.mcfjit.runtime.RuntimeConfig;
import com.mcfjit.runtime.TieredCallSiteRuntime;
import com.mojang.serialization.JsonOps;
import net.minecraft.commands.CommandResultCallback;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.arguments.EntityAnchorArgument;
import net.minecraft.commands.execution.ExecutionContext;
import net.minecraft.commands.execution.Frame;
import net.minecraft.commands.functions.CommandFunction;
import net.minecraft.commands.functions.MacroFunction;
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
import java.lang.invoke.MutableCallSite;
import java.lang.reflect.Field;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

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
    private static final int CLOSURE_MAX_FNS = 96;

    /** Multi-owner domain bridge class registry (ADR-4). */
    public static final Map<BridgeDomain, Class<?>> DOMAIN_CLASSES;

    /** Multi-owner MC 26.x {@link RuntimeAbiSpec} verified reflectively against {@link #DOMAIN_CLASSES}. */
    public static final RuntimeAbiSpec ABI;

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
                Type.getInternalName(Mc12111RuntimeOps.class),
                Type.getInternalName(JitExecState.class),
                Type.getInternalName(ServerLevel.class),
                Type.getInternalName(Entity.class),
                Type.getInternalName(Tag.class),
                ServerLevel.class,
                Entity.class
        ).withDomainOwnerClasses(DOMAIN_CLASSES);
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

    /** Immutable per-reload datapack generation snapshot (all caches strictly bounded LRU). */
    private record ServerGeneration(
            long generationId,
            @Nullable ServerFunctionLibrary library,
            Map<Identifier, List<String>> rawSources,
            BoundedReadCache<ResourceId, IrFunction> rawIrCache,
            ConcurrentHashMap<String, Set<ResourceId>> rawIrDummyDeps,
            BoundedReadCache<ResourceId, List<MacroParamSchema>> macroParamSchemas,
            BoundedReadCache<String, PolymorphicMacroCache<?>> polyMacroCaches,
            @Nullable HolderGetter.Provider reloadableRegistries,
            @Nullable RegistryOps<JsonElement> predicateJsonOps,
            BoundedReadCache<ResourceId, Optional<JsonPredicateLowerer.ResolvedPredicate>> predicateCache,
            Mc26ArgUnpacker argUnpacker,
            ParseContextCache parseContextCache
    ) {}

    private record ParseContextKey(Object permissions, Object enabledFeatures) {}

    /**
     * Per-generation cache of MC 26.4+ immutable {@code ParseContext} instances, avoiding the
     * expensive {@code reloadableRegistries().lookup().filterFeatures(...)} registry rebuild on
     * every {@code invokeTemplateAction} / {@code PolymorphicMacroCache} dispatch.
     */
    private static final class ParseContextCache {
        private final BoundedReadCache<ParseContextKey, Object> map = new BoundedReadCache<>(64);
        private volatile Object lastPerms;
        private volatile Object lastFeatures;
        private volatile Object lastCtx;

        Object getOrCompute(CommandSourceStack css) {
            //? if >=26.4 {
            Object perms = css.permissions();
            Object features = css.enabledFeatures();
            Object cached = lastCtx;
            if (cached != null && lastPerms == perms && lastFeatures == features) {
                return cached;
            }
            ParseContextKey key = new ParseContextKey(perms, features);
            Object resolved = map.computeIfAbsent(key, k -> net.minecraft.commands.ParseContext.of(css));
            lastPerms = perms;
            lastFeatures = features;
            lastCtx = resolved;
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
            Mc12111RuntimeOps.clearCaches();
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
        FunctionSourceCapture.clear();
        Mc12111RuntimeOps.clearCaches();
    }

    // ---- Instance Fields (100% Server-Scoped!) ----

    @Nullable
    private final MinecraftServer server;
    private final TieredCallSiteRuntime<ServerLevel, Entity> runtime;
    private final McfJitPredicateFastPathProvider predicateFastPathProvider;
    private final PredicateRuntimeBridge.ServerPredicateCaches predicateCaches =
            PredicateRuntimeBridge.createServerCaches();
    private final SelectorRuntimeOps.ServerSelectorCaches selectorCaches =
            SelectorRuntimeOps.createServerCaches();
    private final AtomicLong generationSeq = new AtomicLong(1);
    private volatile ServerGeneration activeGeneration;

    private final Set<SlotKey> compiledSlotKeys = ConcurrentHashMap.newKeySet();
    private final ThreadLocal<ArrayDeque<ActiveFrame>> activeStack = ThreadLocal.withInitial(ArrayDeque::new);

    // Telemetry
    private final AtomicLong totalEntryInvocations = new AtomicLong(0);
    private final AtomicLong jitEntryInvocations = new AtomicLong(0);
    private final AtomicLong tier0VanillaInvocations = new AtomicLong(0);
    private final AtomicLong opaqueFallbackCount = new AtomicLong(0);
    private final AtomicLong macroTemplateFastDispatches = new AtomicLong(0);
    private final AtomicLong objectiveSnapshotCount = new AtomicLong(0);

    private ServerJitManager(@Nullable MinecraftServer server) {
        this.server = server;
        this.activeGeneration = createEmptyGeneration(1L, server);
        this.predicateFastPathProvider = new McfJitPredicateFastPathProvider(this);

        RuntimeConfig cfg = RuntimeConfig.builder(ABI)
                .tier1Threshold(T1_THRESHOLD)
                .asyncCompileOpThreshold(DEFAULT_ASYNC_COMPILE_OP_THRESHOLD)
                .constPoolLinker(entry -> {
                    Object linked = CommandDispatchRuntimeOps.linkConstPoolEntry(entry);
                    if (linked != entry) return linked;
                    linked = SelectorRuntimeOps.linkConstPoolEntry(this.selectorCaches, entry);
                    if (linked != entry) return linked;
                    return EntityRuntimeOps.linkConstPoolEntry(entry);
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
                new ConcurrentHashMap<>(),
                new BoundedReadCache<>(1024),
                new BoundedReadCache<>(512),
                null, null,
                new BoundedReadCache<>(1024),
                unpacker,
                new ParseContextCache());
    }

    // ---- Accessors & Telemetry ----

    @Nullable public MinecraftServer server() { return server; }
    @Nullable public ServerFunctionLibrary library() { return activeGeneration.library(); }
    public TieredCallSiteRuntime<ServerLevel, Entity> runtime() { return runtime; }
    public McfJitPredicateFastPathProvider predicateFastPathProvider() { return predicateFastPathProvider; }
    PredicateRuntimeBridge.ServerPredicateCaches predicateCaches() { return predicateCaches; }
    SelectorRuntimeOps.ServerSelectorCaches selectorCaches() { return selectorCaches; }

    public boolean isEnabled() { return runtime.isEnabled(); }
    public boolean isClosed() { return runtime.isClosed(); }

    public void setEnabled(boolean enabled) {
        runtime.setEnabled(enabled);
        predicateFastPathProvider.setEnabled(enabled);
    }

    public int asyncCompileOpThreshold() { return runtime.asyncCompileOpThreshold(); }
    public void setAsyncCompileOpThreshold(int threshold) { runtime.setAsyncCompileOpThreshold(threshold); }

    public int reloadCount() { return runtime.reloadCount(); }
    public int assumptionInvalidationCount() { return runtime.assumptionInvalidationCount(); }
    public long reloadGeneration() { return runtime.reloadGeneration(); }
    public int compiledCount() { return runtime.compiledCount(); }
    public int compileFailures() { return runtime.compileFailures(); }
    public int pendingAsyncCompiles() { return runtime.pendingAsyncCompiles(); }
    public long asyncCompilesCompleted() { return runtime.asyncCompilesCompleted(); }
    public long asyncCompilesDiscarded() { return runtime.asyncCompilesDiscarded(); }
    public long totalCompileNanos() { return runtime.totalCompileNanos(); }
    public long totalEntryInvocations() { return totalEntryInvocations.get(); }
    public long jitEntryInvocations() { return jitEntryInvocations.get(); }
    public long tier0VanillaInvocations() { return tier0VanillaInvocations.get(); }
    public long opaqueFallbackCount() { return opaqueFallbackCount.get(); }
    public long macroTemplateFastDispatches() { return macroTemplateFastDispatches.get(); }
    public long objectiveSnapshotCount() { return objectiveSnapshotCount.get(); }
    public void recordOpaqueFallback() { opaqueFallbackCount.incrementAndGet(); }
    public void recordMacroTemplateFastDispatch() { macroTemplateFastDispatches.incrementAndGet(); }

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
                new ConcurrentHashMap<>(),
                new BoundedReadCache<>(1024),
                new BoundedReadCache<>(512),
                regLookup, predOps,
                new BoundedReadCache<>(1024),
                unpacker,
                new ParseContextCache());

        this.activeGeneration = newGen;
        this.runtime.reload(new Mc26LazyFunctionProvider(this, newGen));
        this.predicateFastPathProvider.clearCaches();
        this.predicateCaches.clear();
        this.selectorCaches.clear();
        Mc12111RuntimeOps.clearCaches();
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
     * When {@code objectiveName != null}, invalidates ONLY functions that actually assumed
     * {@code objectiveName} was {@link ObjectiveKind#DUMMY}.
     */
    public void invalidateScoreboardAssumptions(@Nullable String objectiveName, String reason) {
        if (isClosed()) return;
        ServerGeneration gen = this.activeGeneration;
        ScoreRuntimeOps.clearCaches();
        if (objectiveName == null || objectiveName.isEmpty()) {
            gen.rawIrCache().clear();
            gen.rawIrDummyDeps().clear();
            this.runtime.invalidateAssumption(reason);
            this.predicateFastPathProvider.clearCaches();
            return;
        }
        Set<ResourceId> affectedRaw = gen.rawIrDummyDeps().remove(objectiveName);
        if (affectedRaw != null) {
            for (ResourceId fnId : affectedRaw) {
                gen.rawIrCache().remove(fnId);
            }
        }
        this.runtime.invalidateObjectiveAssumption(objectiveName, reason);
    }

    @Override
    public void close() {
        BY_RUNTIME.remove(this.runtime, this);
        this.runtime.close();
        this.compiledSlotKeys.clear();
        this.predicateFastPathProvider.clearCaches();
        this.predicateCaches.clear();
        this.selectorCaches.clear();
        this.activeStack.get().clear();
        ServerGeneration gen = this.activeGeneration;
        if (gen != null) {
            gen.rawIrCache().clear();
            gen.rawIrDummyDeps().clear();
            gen.macroParamSchemas().clear();
            gen.polyMacroCaches().clear();
            gen.predicateCache().clear();
        }
        this.activeGeneration = createEmptyGeneration(generationSeq.incrementAndGet(), null);
    }

    // ---- CallSiteResolver Delegation ----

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
        MinecraftServer effectiveServer = server != null ? server : source.getServer();
        if (effectiveServer == null) return false;

        // Re-entrant execution or active tracer: NEVER interrupt synchronously mid-command!
        if (currentVanillaExecutionContext() != null) {
            return false;
        }

        ServerJitManager mgr = getOrCreate(effectiveServer);
        if (!mgr.isEnabled() || mgr.isClosed() || mgr.isAtSafeStackDepthCap()) {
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
     * Fast pre-check used by {@code MixinFunctionCommand} before wrapping a call into a queue action.
     * Returns {@code false} if JIT is disabled, stack depth cap is reached, or the slot is already
     * known to be {@code FAILED_FALLBACK} / {@code TIER_1_COMPILING}.
     */
    public boolean canInterceptFunctionCommand(CommandFunction<CommandSourceStack> fn, boolean isMacroCall) {
        if (!isEnabled() || isClosed() || fn == null || isAtSafeStackDepthCap()) {
            return false;
        }
        ResourceId fnId = toResourceId(fn.id());
        TieredCallSiteRuntime.Tier tier = runtime.tierOf(fnId, isMacroCall);
        return tier != TieredCallSiteRuntime.Tier.FAILED_FALLBACK
                && tier != TieredCallSiteRuntime.Tier.TIER_1_COMPILING;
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
        totalEntryInvocations.incrementAndGet();

        // Plain functions invoked with macro args MUST use plain slots, never poisoning macroSlots!
        boolean isMacroCall = (macroArgsTag != null) && (fn instanceof MacroFunction<?>);
        ResourceId fnId = toResourceId(fn.id());

        TieredCallSiteRuntime.Tier tier = runtime.tierOf(fnId, isMacroCall);
        if (tier == TieredCallSiteRuntime.Tier.FAILED_FALLBACK
                || tier == TieredCallSiteRuntime.Tier.TIER_1_COMPILING) {
            tier0VanillaInvocations.incrementAndGet();
            return ExecOutcome.PRE_EXEC_FALLBACK;
        }

        boolean slotCompiled = (tier == TieredCallSiteRuntime.Tier.TIER_1_COMPILED
                || tier == TieredCallSiteRuntime.Tier.TIER_2_SPECIALIZED);
        Object[] boundArgs = null;
        if (isMacroCall) {
            List<MacroParamSchema> schema = resolveMacroParamSchema(fnId, slotCompiled);
            if (schema != null) {
                boundArgs = bindCompoundToMacroArgsStrict(schema, macroArgsTag);
                if (boundArgs == null) {
                    tier0VanillaInvocations.incrementAndGet();
                    return ExecOutcome.PRE_EXEC_FALLBACK;
                }
            } else if (slotCompiled) {
                tier0VanillaInvocations.incrementAndGet();
                return ExecOutcome.PRE_EXEC_FALLBACK;
            }
        }

        ServerLevel level = source.getLevel();
        Entity executor = source.getEntity();
        Vec3 pos = source.getPosition();
        Vec2 rot = source.getRotation();
        int ctxFlags = source.getAnchor() == EntityAnchorArgument.Anchor.EYES
                ? AnchorKind.EYES.flagBit()
                : AnchorKind.FEET.flagBit();
        String dim = level != null ? level.dimension().identifier().toString() : "minecraft:overworld";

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

            ExecOutcome outcome = isMacroCall
                    ? (boundArgs != null
                            ? runtime.tryExecuteMacroPrevalidated(fnId, state, level, executor,
                                    pos.x, pos.y, pos.z, rot.y, rot.x, ctxFlags, dim, boundArgs)
                            : runtime.tryExecuteMacro(fnId, state, level, executor,
                                    pos.x, pos.y, pos.z, rot.y, rot.x, ctxFlags, dim, null))
                    : runtime.tryExecute(fnId, state, level, executor,
                            pos.x, pos.y, pos.z, rot.y, rot.x, ctxFlags, dim);

            if (outcome == ExecOutcome.PRE_EXEC_FALLBACK) {
                // Restore entry quota so Vanilla CallFunction.execute charges it exactly once
                state.remainingQuota++;
                tier0VanillaInvocations.incrementAndGet();
                return ExecOutcome.PRE_EXEC_FALLBACK;
            }

            jitEntryInvocations.incrementAndGet();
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
            String dim,
            @Nullable CompoundTag macroArgsTag
    ) {
        return tryInvokeFromRuntime(fnId, state, level, executor, x, y, z, yaw, pitch, ctxFlags, dim, macroArgsTag,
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
            String dim,
            @Nullable CompoundTag macroArgsTag,
            @Nullable String storeHolder,
            @Nullable String storeObj,
            boolean storeSuccessMode
    ) {
        return tryInvokeFromRuntime(fnId, state, level, executor, x, y, z, yaw, pitch, ctxFlags, dim, macroArgsTag,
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
            String dim,
            @Nullable CompoundTag macroArgsTag,
            @Nullable String storeHolder,
            @Nullable String storeObj,
            boolean storeSuccessMode,
            boolean propagateReturnToState
    ) {
        if (!isEnabled() || isClosed() || fnId == null || state == null) {
            return ExecOutcome.PRE_EXEC_FALLBACK;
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
        if (targetIsMacro) {
            if (!hasArgs) return ExecOutcome.PRE_EXEC_FALLBACK;
            List<MacroParamSchema> schema = resolveMacroParamSchema(fnId, slotCompiled);
            if (schema != null) {
                boundArgs = bindCompoundToMacroArgsStrict(schema, macroArgsTag);
                if (boundArgs == null) {
                    return ExecOutcome.PRE_EXEC_FALLBACK;
                }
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
        ExecOutcome outcome;
        try {
            outcome = targetIsMacro
                    ? (boundArgs != null
                            ? runtime.tryExecuteMacroPrevalidated(fnId, state, level, executor,
                                    x, y, z, yaw, pitch, ctxFlags, dim, boundArgs)
                            : runtime.tryExecuteMacro(fnId, state, level, executor,
                                    x, y, z, yaw, pitch, ctxFlags, dim, null))
                    : runtime.tryExecute(fnId, state, level, executor,
                            x, y, z, yaw, pitch, ctxFlags, dim);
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
            String dim,
            @Nullable String storeHolder,
            @Nullable String storeObj,
            boolean storeSuccessMode
    ) {
        if (!isEnabled() || isClosed()) return false;
        List<ResourceId> targets = resolveTagTargetIds(activeGeneration, tagId);
        if (targets.isEmpty()) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return true;
        }
        boolean savedHasRet = state.hasReturned;
        boolean savedRetSucc = state.returnSuccess;
        int savedRetVal = state.returnValue;
        boolean anyRet = false;
        boolean lastSucc = false;
        int lastVal = 0;
        try {
            for (int i = 0; i < targets.size(); i++) {
                if (state.remainingQuota <= 0) break;
                state.hasReturned = false;
                state.returnSuccess = false;
                state.returnValue = 0;
                MethodHandle targetMh = runtime.dynamicInvoker(targets.get(i), false);
                targetMh.invoke(state, level, exec, x, y, z, yaw, pitch, ctxFlags, dim);
                if (state.hasReturned) {
                    anyRet = true;
                    lastSucc = state.returnSuccess;
                    lastVal = state.returnValue;
                    if (storeHolder != null) {
                        ScoreRuntimeOps.setNamedScore(level, storeHolder, storeObj,
                                storeSuccessMode ? (lastSucc ? 1 : 0) : lastVal);
                    }
                }
            }
            state.lastSuccess = anyRet && lastSucc;
            state.lastResult = anyRet ? lastVal : 0;
            return true;
        } catch (VirtualMachineError vme) {
            throw vme;
        } catch (Throwable t) {
            LOGGER.warn("JIT runtime tag-dispatch error in #{}: {}", tagId, t.toString());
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
            int ctxFlags,
            String dim
    ) {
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

        boolean savedHasRet = state.hasReturned;
        boolean savedRetSucc = state.returnSuccess;
        int savedRetVal = state.returnValue;
        boolean matched = false;
        try {
            for (int i = 0; i < targets.size(); i++) {
                if (state.remainingQuota <= 0) break;
                state.hasReturned = false;
                state.returnSuccess = false;
                state.returnValue = 0;
                MethodHandle targetMh = runtime.dynamicInvoker(targets.get(i), false);
                targetMh.invoke(state, level, exec, x, y, z, yaw, pitch, ctxFlags, dim);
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
            String dim,
            @Nullable CompoundTag macroArgs
    ) {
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
        boolean lastSucc = false;
        int lastVal = 0;
        for (int i = 0; i < targets.size(); i++) {
            if (state.remainingQuota <= 0) break;
            ResourceId target = targets.get(i);
            state.hasReturned = false;
            state.returnSuccess = false;
            state.returnValue = 0;
            ExecOutcome outcome = tryInvokeFromRuntime(
                    target, state, level, exec, x, y, z, yaw, pitch, ctxFlags, dim,
                    macroArgs, null, null, false, true);
            if (outcome == ExecOutcome.PRE_EXEC_FALLBACK) {
                boolean instantiated = CommandDispatchRuntimeOps.queueSingleFunctionOnHeap(
                        this, target, macroArgs, state, level, exec, x, y, z, yaw, pitch, ctxFlags, dim);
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
                anyRet = true;
                lastSucc = state.returnSuccess;
                lastVal = state.returnValue;
            }
        }
        state.hasReturned = anyRet;
        state.returnSuccess = anyRet && lastSucc;
        state.returnValue = anyRet ? lastVal : 0;
        state.lastSuccess = anyRet && lastSucc;
        state.lastResult = anyRet ? lastVal : 0;
    }

    public void runVanillaSubFunction(
            ResourceId fnId,
            JitExecState state,
            ServerLevel level,
            Entity exec,
            double x, double y, double z,
            float yaw, float pitch,
            int ctxFlags,
            String dim,
            @Nullable CompoundTag macroArgs
    ) {
        CommandDispatchRuntimeOps.queueSingleFunctionOnHeap(
                this, fnId, macroArgs, state, level, exec, x, y, z, yaw, pitch, ctxFlags, dim);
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
            String dim,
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
        runVanillaSubFunction(fnId, state, level, exec, x, y, z, yaw, pitch, ctxFlags, dim, tag);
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
            IrFunction cached = gen.rawIrCache().get(fnId);
            return cached != null ? cached.totalOpCount() : -1;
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
            IrFunction rawRoot = mgr.getOrLiftRawIr(gen, rootId, objectiveKinds);
            if (rawRoot == null || rawRoot.kind() == FunctionKind.DYNAMIC_MACRO) {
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
    private IrFunction getOrLiftRawIr(ServerGeneration gen, ResourceId fnId, Map<String, ObjectiveKind> objKinds) {
        IrFunction cached = gen.rawIrCache().get(fnId);
        if (cached != null) return cached;
        Identifier mcId = toIdentifier(fnId);
        CommandFunction<CommandSourceStack> mcFn = gen.library() != null
                ? gen.library().getFunction(mcId).orElse(null) : null;
        List<String> fallbackLines = gen.rawSources().get(mcId);
        if (mcFn == null && fallbackLines == null) return null;

        java.util.function.Function<ResourceId, JsonPredicateLowerer.ResolvedPredicate> predResolver =
                (gen.reloadableRegistries() != null && gen.predicateJsonOps() != null)
                        ? rid -> resolvePredicateElement(gen, rid)
                        : null;

        IrFunction lifted = Mc26FunctionLifter.liftCommandFunction(
                fnId, mcFn, fallbackLines, server, gen.argUnpacker(), objKinds,
                predResolver, gen.polyMacroCaches()::put);
        if (lifted != null) {
            gen.rawIrCache().put(fnId, lifted);
            Set<String> dummyDeps = IrTraversal.collectAssumedDummyObjectives(lifted, null);
            for (String obj : dummyDeps) {
                gen.rawIrDummyDeps().computeIfAbsent(obj, k -> ConcurrentHashMap.newKeySet()).add(fnId);
            }
            if (lifted.kind() == FunctionKind.STRUCTURED_MACRO && !lifted.params().isEmpty()) {
                gen.macroParamSchemas().put(fnId, lifted.params());
            }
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
        while (!queue.isEmpty() && visited.size() < CLOSURE_MAX_FNS) {
            IrFunction fn = queue.poll();
            builder.addFunction(fn);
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
                    IrFunction depIr = getOrLiftRawIr(gen, dep, objKinds);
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

    @Nullable
    PolymorphicMacroCache<?> lookupPolymorphicMacroCache(String rawTemplate) {
        if (rawTemplate == null) return null;
        return activeGeneration.polyMacroCaches().get(rawTemplate);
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

    private Map<String, ObjectiveKind> snapshotObjectiveKinds() {
        objectiveSnapshotCount.incrementAndGet();
        if (server == null || server.getScoreboard() == null) {
            return Map.of();
        }
        Map<String, ObjectiveKind> map = new HashMap<>();
        map.put(IrPack.AUTHORITATIVE_SNAPSHOT_KEY, ObjectiveKind.CRITERION);
        for (Objective obj : server.getScoreboard().getObjectives()) {
            map.put(obj.getName(),
                    obj.getCriteria() == ObjectiveCriteria.DUMMY ? ObjectiveKind.DUMMY : ObjectiveKind.CRITERION);
        }
        return Map.copyOf(map);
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
        if (parent != null) {
            quota = Math.max(0, parent.remainingQuota);
            forks = Math.max(0, parent.remainingForks);
        } else if (level != null && level.getGameRules() != null) {
            quota = level.getGameRules().get(GameRules.MAX_COMMAND_SEQUENCE_LENGTH);
            forks = level.getGameRules().get(GameRules.MAX_COMMAND_FORKS);
        } else {
            quota = 65536;
            forks = 65536;
        }
        if (enclosingCtx != null) {
            int ecQuota = CommandDispatchRuntimeOps.ecGetCommandQuota(enclosingCtx);
            if (ecQuota >= 0) {
                quota = Math.min(quota, ecQuota);
            }
            forks = Math.min(forks, Math.max(0, enclosingCtx.forkLimit()));
        }

        state.reset(quota, forks, false);
        state.forkLimit = forks;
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

    void releaseState(JitExecState state, @Nullable ExecutionContext<?> enclosingCtx) {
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
        if (params == null || compound == null) return null;
        if (params.isEmpty()) return EMPTY_ARGS;
        Object[] out = new Object[params.size()];
        for (int i = 0; i < params.size(); i++) {
            MacroParamSchema param = params.get(i);
            Tag t = compound.get(param.name());
            if (t == null || !isTagCompatibleWithParam(t, param.type())) {
                return null;
            }
            out[i] = NbtRuntimeOps.mcTagToJava(t);
        }
        return out;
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
                    try {
                        Integer.parseInt(st.value());
                        yield true;
                    } catch (NumberFormatException e) {
                        yield false;
                    }
                }
                yield false;
            }
            case DOUBLE, FLOAT -> {
                if (t instanceof NumericTag nt) yield Double.isFinite(nt.doubleValue());
                if (t instanceof StringTag st) {
                    try {
                        yield Double.isFinite(Double.parseDouble(st.value()));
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
