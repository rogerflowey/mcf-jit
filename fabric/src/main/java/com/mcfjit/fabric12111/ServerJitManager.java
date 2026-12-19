package com.mcfjit.fabric12111;

import com.mcfjit.fabric12111.mixin.AccessorCommands;
import com.mcfjit.fabric12111.mixin.AccessorExecutionContext;
import com.mcfjit.fabric12111.mixin.AccessorMacroFunction;
import com.mcfjit.ir.analysis.ContextLivenessAnalysis;
import com.mcfjit.ir.analysis.EffectAnalyzer;
import com.mcfjit.ir.analysis.SelectorAliasAnalysis;
import com.mcfjit.ir.lower.SemanticToCfgLowerer;
import com.mcfjit.ir.model.*;
import com.mcfjit.ir.parser.McFunctionParser;
import com.mcfjit.ir.pass.IrPassPipeline;
import com.mcfjit.jit.abi.JitExecState;
import com.mcfjit.jit.abi.RuntimeAbiSpec;
import com.mcfjit.jit.codegen.CallSiteResolver;
import com.mcfjit.jit.codegen.HiddenClassLoader;
import com.mcfjit.jit.codegen.McfBytecodeCompiler;
import com.mcfjit.jit.codegen.TieredJitEngine;
import net.minecraft.commands.CommandResultCallback;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.arguments.EntityAnchorArgument;
import net.minecraft.commands.execution.ExecutionContext;
import net.minecraft.commands.functions.CommandFunction;
import net.minecraft.commands.functions.InstantiatedFunction;
import net.minecraft.commands.functions.MacroFunction;
import net.minecraft.nbt.ByteTag;
import net.minecraft.nbt.CollectionTag;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.IntTag;
import net.minecraft.nbt.LongTag;
import net.minecraft.nbt.NumericTag;
import net.minecraft.nbt.ShortTag;
import net.minecraft.nbt.StringTag;
import net.minecraft.nbt.Tag;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.ServerFunctionLibrary;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.gamerules.GameRules;
import net.minecraft.world.phys.Vec2;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.scores.Objective;
import net.minecraft.world.scores.criteria.ObjectiveCriteria;
// === PREDICATE IR V2 ===
import com.google.gson.JsonElement;
import com.mojang.serialization.JsonOps;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderGetter;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.RegistryOps;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.storage.loot.predicates.LootItemCondition;
import org.objectweb.asm.Type;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.invoke.MutableCallSite;
import java.lang.invoke.SwitchPoint;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Lazy, tiered Orthogonal IR v2 JVM bytecode JIT engine integrated into Minecraft 1.21.11.
 * <p>
 * Key properties:
 * <ul>
 *   <li><b>Zero eager compilation on {@code /reload}</b>: cold functions (e.g., 5,230+ advancement rewards in BACAP)
 *       are never parsed or compiled; raw lines are lifted lazily once a function hits {@link #T1_THRESHOLD}.</li>
 *   <li><b>Orthogonal IR v2 + External SnapshotAnalysis</b>: compiles via the 10-op orthogonal core,
 *       table-driven {@link OpRegistry}, emergent LICM / RedundantFenceElim / Mem2Reg+DSE / SwitchFormation,
 *       and replayable-Ctx method splitting.</li>
 *   <li><b>Unloadable HiddenClasses</b>: retired compiled classes release strong refs and invalidate via
 *       {@link SwitchPoint#invalidateAll} on {@code /reload}.</li>
 *   <li><b>Re-entrant execution</b>: uses a pooled stack of {@link JitExecState} frames so nested
 *       JIT &rarr; OpaqueAction / {@code if function} &rarr; JIT calls share quota cleanly without clobbering.</li>
 * </ul>
 */
public final class ServerJitManager implements CallSiteResolver {

    public static final Logger LOGGER = LoggerFactory.getLogger("mcf-jit");

    /** Invocations before a function promotes from Vanilla Tier-0 to JIT Tier-1 bytecode. */
    public static final int T1_THRESHOLD = 4;

    /** Functions larger than this IR op/line threshold compile asynchronously on a background daemon thread. */
    public static final int DEFAULT_ASYNC_COMPILE_OP_THRESHOLD = TieredJitEngine.DEFAULT_ASYNC_COMPILE_OP_THRESHOLD;

    /** Maximum static call-graph closure parsed lazily per compilation unit. */
    private static final int CLOSURE_MAX_FNS = 96;

    public static final RuntimeAbiSpec ABI = new RuntimeAbiSpec(
            Type.getInternalName(Mc12111RuntimeOps.class),
            Type.getInternalName(JitExecState.class),
            Type.getInternalName(ServerLevel.class),
            Type.getInternalName(Entity.class),
            Type.getInternalName(Tag.class),
            ServerLevel.class,
            Entity.class
    );

    public enum Tier {
        TIER_0_VANILLA,
        TIER_1_COMPILING,
        TIER_1_COMPILED,
        FAILED_FALLBACK
    }

    /**
     * Three-state execution outcome distinguishing safe pre-execution fallbacks from
     * mid-execution failures (which MUST NOT be re-executed in Vanilla).
     */
    public enum ExecOutcome {
        /** Compiled JIT function ran to completion (or halted cleanly on exhausted quota). */
        EXECUTED_OK,
        /** Rejected before any compiled bytecode ran; safe to execute Vanilla fallback. */
        PRE_EXEC_FALLBACK,
        /** Exception thrown after compiled bytecode began executing; slot invalidated, NEVER re-run in Vanilla. */
        MID_EXEC_FAILED
    }

    public static final class FunctionSlot {
        public final ResourceId id;
        public final boolean isMacro;
        public final MutableCallSite callSite;
        public final AtomicLong invocations = new AtomicLong(0);
        public final AtomicReference<Tier> tier = new AtomicReference<>(Tier.TIER_0_VANILLA);
        public volatile HiddenClassLoader.LoadedClass loadedClass;
        public volatile IrFunction irFunction;

        FunctionSlot(ResourceId id, boolean isMacro, MethodType mt) {
            this.id = id;
            this.isMacro = isMacro;
            this.callSite = new MutableCallSite(mt);
        }

        public Tier tier() { return tier.get(); }
    }

    /** Immutable per-reload generation state shared safely with the background compiler thread. */
    private record ServerGeneration(
            long generationId,
            ServerFunctionLibrary library,
            SwitchPoint switchPoint,
            Map<Identifier, List<String>> rawSources,
            ConcurrentHashMap<ResourceId, IrFunction> rawIrCache,
            // === PREDICATE IR V2 ===
            HolderGetter.Provider reloadableRegistries,
            RegistryOps<JsonElement> predicateJsonOps,
            ConcurrentHashMap<String, Optional<String>> predicateJsonCache
    ) {}

    private static final MethodHandle MH_PLAIN_TRAMPOLINE;
    private static final MethodHandle MH_MACRO_TRAMPOLINE;
    private static final MethodHandle MH_TAG_DISPATCH;
    private static final MethodHandle MH_ALL_MACRO_ARGS_NON_NULL;
    private static final Object[] EMPTY_ARGS = new Object[0];

    static {
        try {
            MethodHandles.Lookup l = MethodHandles.lookup();
            MH_PLAIN_TRAMPOLINE = l.findVirtual(ServerJitManager.class, "plainTrampoline",
                    MethodType.methodType(void.class, ResourceId.class,
                            JitExecState.class, ServerLevel.class, Entity.class,
                            double.class, double.class, double.class,
                            float.class, float.class, int.class, String.class));
            MH_MACRO_TRAMPOLINE = l.findVirtual(ServerJitManager.class, "macroTrampoline",
                    MethodType.methodType(void.class, ResourceId.class,
                            JitExecState.class, ServerLevel.class, Entity.class,
                            double.class, double.class, double.class,
                            float.class, float.class, int.class, String.class, Object[].class));
            MH_TAG_DISPATCH = l.findVirtual(ServerJitManager.class, "tagDispatch",
                    MethodType.methodType(void.class, ResourceId.class,
                            JitExecState.class, ServerLevel.class, Entity.class,
                            double.class, double.class, double.class,
                            float.class, float.class, int.class, String.class));
            MethodHandle rawNonNull = l.findStatic(ServerJitManager.class, "allMacroArgsNonNull",
                    MethodType.methodType(boolean.class, Object[].class));
            MH_ALL_MACRO_ARGS_NON_NULL = MethodHandles.dropArguments(rawNonNull, 0,
                    JitExecState.class, ServerLevel.class, Entity.class,
                    double.class, double.class, double.class,
                    float.class, float.class, int.class, String.class);
        } catch (ReflectiveOperationException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    private static boolean allMacroArgsNonNull(Object[] args) {
        if (args == null) return false;
        for (int i = 0; i < args.length; i++) {
            if (args[i] == null) return false;
        }
        return true;
    }

    private static volatile ServerJitManager ACTIVE_INSTANCE;

    public static ServerJitManager active() {
        return ACTIVE_INSTANCE;
    }

    public static ServerJitManager getOrCreate(MinecraftServer server) {
        ServerJitManager inst = ACTIVE_INSTANCE;
        if (inst != null && inst.server == server) {
            return inst;
        }
        synchronized (ServerJitManager.class) {
            inst = ACTIVE_INSTANCE;
            if (inst != null && inst.server == server) {
                return inst;
            }
            inst = new ServerJitManager(server);
            ACTIVE_INSTANCE = inst;
            return inst;
        }
    }

    public static void shutdown(MinecraftServer server) {
        synchronized (ServerJitManager.class) {
            ServerJitManager inst = ACTIVE_INSTANCE;
            if (inst != null && (server == null || inst.server == server)) {
                inst.invalidateAll();
                ACTIVE_INSTANCE = null;
            }
            FunctionSourceCapture.clear();
            Mc12111RuntimeOps.clearCaches();
        }
    }

    private final MinecraftServer server;
    private final IrPassPipeline pipeline = IrPassPipeline.allEnabled();
    private final SemanticToCfgLowerer lowerer = new SemanticToCfgLowerer(true);
    private final McfBytecodeCompiler compiler = new McfBytecodeCompiler(ABI, McfBytecodeCompiler.DEFAULT_SPLIT_BUDGET_BYTES);

    private volatile boolean enabled = true;
    private volatile int asyncCompileOpThreshold = DEFAULT_ASYNC_COMPILE_OP_THRESHOLD;
    private final Object installLock = new Object();
    private final Object executorLock = new Object();
    private final Object pendingMonitor = new Object();
    private final AtomicLong generationSeq = new AtomicLong(1);
    private volatile ServerGeneration activeGeneration =
            new ServerGeneration(1L, null, new SwitchPoint(), Map.of(), new ConcurrentHashMap<>(),
                    null, null, new ConcurrentHashMap<>());
    private volatile ExecutorService compilerExecutor;
    private volatile boolean closed = false;

    private final Map<ResourceId, FunctionSlot> plainSlots = new ConcurrentHashMap<>();
    private final Map<ResourceId, FunctionSlot> macroSlots = new ConcurrentHashMap<>();
    private final Map<ResourceId, MutableCallSite> tagCallSites = new ConcurrentHashMap<>();

    // Re-entrant JitExecState pool (server-thread local)
    private final ThreadLocal<ArrayDeque<JitExecState>> statePool = ThreadLocal.withInitial(ArrayDeque::new);
    private final ThreadLocal<ArrayDeque<JitExecState>> activeStack = ThreadLocal.withInitial(ArrayDeque::new);

    // Telemetry
    private final AtomicInteger reloadCount = new AtomicInteger(0);
    private final AtomicInteger compiledCount = new AtomicInteger(0);
    private final AtomicInteger compileFailures = new AtomicInteger(0);
    private final AtomicInteger pendingAsyncCompiles = new AtomicInteger(0);
    private final AtomicLong asyncCompilesCompleted = new AtomicLong(0);
    private final AtomicLong asyncCompilesDiscarded = new AtomicLong(0);
    private final AtomicLong totalCompileNanos = new AtomicLong(0);
    private final AtomicLong totalEntryInvocations = new AtomicLong(0);
    private final AtomicLong jitEntryInvocations = new AtomicLong(0);
    private final AtomicLong tier0VanillaInvocations = new AtomicLong(0);
    private final AtomicLong opaqueFallbackCount = new AtomicLong(0);
    private final AtomicLong macroTemplateFastDispatches = new AtomicLong(0);
    private final AtomicLong objectiveSnapshotCount = new AtomicLong(0);

    private ServerJitManager(MinecraftServer server) {
        this.server = server;
    }

    public MinecraftServer server() { return server; }
    public ServerFunctionLibrary library() { return activeGeneration.library(); }
    public boolean isEnabled() { return enabled; }
    public void setEnabled(boolean enabled) { this.enabled = enabled; }
    public int asyncCompileOpThreshold() { return asyncCompileOpThreshold; }
    public void setAsyncCompileOpThreshold(int threshold) { this.asyncCompileOpThreshold = Math.max(0, threshold); }
    public int reloadCount() { return reloadCount.get(); }
    public long reloadGeneration() { return activeGeneration.generationId(); }
    public int compiledCount() { return compiledCount.get(); }
    public int compileFailures() { return compileFailures.get(); }
    public int pendingAsyncCompiles() { return pendingAsyncCompiles.get(); }
    public long asyncCompilesCompleted() { return asyncCompilesCompleted.get(); }
    public long asyncCompilesDiscarded() { return asyncCompilesDiscarded.get(); }
    public long totalCompileNanos() { return totalCompileNanos.get(); }
    public long totalEntryInvocations() { return totalEntryInvocations.get(); }
    public long jitEntryInvocations() { return jitEntryInvocations.get(); }
    public long tier0VanillaInvocations() { return tier0VanillaInvocations.get(); }
    public long opaqueFallbackCount() { return opaqueFallbackCount.get(); }
    public long macroTemplateFastDispatches() { return macroTemplateFastDispatches.get(); }
    public long objectiveSnapshotCount() { return objectiveSnapshotCount.get(); }
    public void recordOpaqueFallback() { opaqueFallbackCount.incrementAndGet(); }
    public void recordMacroTemplateFastDispatch() { macroTemplateFastDispatches.incrementAndGet(); }

    public boolean awaitPendingCompilations(long timeoutMillis) throws InterruptedException {
        long deadline = System.nanoTime() + Math.max(0L, timeoutMillis) * 1_000_000L;
        synchronized (pendingMonitor) {
            while (pendingAsyncCompiles.get() > 0) {
                long remainingNanos = deadline - System.nanoTime();
                if (remainingNanos <= 0L) {
                    return false;
                }
                long ms = remainingNanos / 1_000_000L;
                int ns = (int) (remainingNanos % 1_000_000L);
                pendingMonitor.wait(ms, ns);
            }
            return true;
        }
    }

    private ExecutorService getOrCreateCompilerExecutor() {
        if (closed) return null;
        ExecutorService exec = this.compilerExecutor;
        if (exec != null) return exec;
        synchronized (executorLock) {
            if (closed) return null;
            exec = this.compilerExecutor;
            if (exec == null) {
                exec = Executors.newSingleThreadExecutor(r -> {
                    Thread t = new Thread(r, "mcf-jit-compiler");
                    t.setDaemon(true);
                    t.setPriority(Thread.MIN_PRIORITY);
                    return t;
                });
                this.compilerExecutor = exec;
            }
            return exec;
        }
    }

    private void finishPendingAsync() {
        int rem = pendingAsyncCompiles.decrementAndGet();
        if (rem <= 0) {
            if (rem < 0) pendingAsyncCompiles.set(0);
            synchronized (pendingMonitor) {
                pendingMonitor.notifyAll();
            }
        }
    }

    public void onReload(ServerFunctionLibrary newLibrary) {
        // Snapshot raw source lines captured by MixinCommandFunction (ZERO parsing!)
        Map<Identifier, CommandFunction<CommandSourceStack>> loadedFns =
                newLibrary != null ? newLibrary.getFunctions() : Map.of();
        Map<Identifier, List<String>> snappedSources = FunctionSourceCapture.snapshotAndPrune(loadedFns.keySet());
        SwitchPoint newSp = new SwitchPoint();
        // === PREDICATE IR V2 ===
        HolderGetter.Provider regLookup = server != null ? server.reloadableRegistries().lookup() : null;
        RegistryOps<JsonElement> predOps = (server != null && server.registryAccess() != null)
                ? RegistryOps.create(JsonOps.INSTANCE, server.registryAccess())
                : null;
        ServerGeneration newGen = new ServerGeneration(
                generationSeq.incrementAndGet(), newLibrary, newSp, snappedSources, new ConcurrentHashMap<>(),
                regLookup, predOps, new ConcurrentHashMap<>());

        SwitchPoint oldSp;
        synchronized (installLock) {
            oldSp = this.activeGeneration.switchPoint();
            this.activeGeneration = newGen;

            // Release all strong references to retired hidden classes & re-point callsites to Tier-0 trampoline
            List<MutableCallSite> toSync = new ArrayList<>();
            for (FunctionSlot slot : plainSlots.values()) {
                slot.loadedClass = null;
                slot.irFunction = null;
                slot.tier.set(Tier.TIER_0_VANILLA);
                slot.invocations.set(0);
                MethodHandle tramp = boundPlainTrampoline(slot.id);
                slot.callSite.setTarget(newSp.guardWithTest(tramp, tramp));
                toSync.add(slot.callSite);
            }
            for (FunctionSlot slot : macroSlots.values()) {
                slot.loadedClass = null;
                slot.irFunction = null;
                slot.tier.set(Tier.TIER_0_VANILLA);
                slot.invocations.set(0);
                MethodHandle tramp = boundMacroTrampoline(slot.id);
                slot.callSite.setTarget(newSp.guardWithTest(tramp, tramp));
                toSync.add(slot.callSite);
            }
            for (var e : tagCallSites.entrySet()) {
                MethodHandle disp = boundTagHandle(e.getKey());
                e.getValue().setTarget(newSp.guardWithTest(disp, disp));
                toSync.add(e.getValue());
            }
            if (!toSync.isEmpty()) {
                MutableCallSite.syncAll(toSync.toArray(new MutableCallSite[0]));
            }

            compiledCount.set(0);
            compileFailures.set(0);
            totalCompileNanos.set(0);
            reloadCount.incrementAndGet();
        }
        SwitchPoint.invalidateAll(new SwitchPoint[]{oldSp});
        statePool.get().clear();
        Mc12111RuntimeOps.clearCaches();
    }

    private void invalidateAll() {
        ExecutorService exec;
        synchronized (executorLock) {
            closed = true;
            exec = this.compilerExecutor;
        }
        if (exec != null) {
            List<Runnable> dropped = exec.shutdownNow();
            if (!dropped.isEmpty()) {
                int rem = pendingAsyncCompiles.addAndGet(-dropped.size());
                if (rem <= 0) {
                    pendingAsyncCompiles.set(0);
                    synchronized (pendingMonitor) {
                        pendingMonitor.notifyAll();
                    }
                }
            }
        }
        SwitchPoint oldSp;
        synchronized (installLock) {
            oldSp = this.activeGeneration.switchPoint();
            this.activeGeneration = new ServerGeneration(
                    generationSeq.incrementAndGet(), null, new SwitchPoint(), Map.of(), new ConcurrentHashMap<>(),
                    null, null, new ConcurrentHashMap<>());
            plainSlots.clear();
            macroSlots.clear();
            tagCallSites.clear();
        }
        SwitchPoint.invalidateAll(new SwitchPoint[]{oldSp});
        statePool.get().clear();
    }

    // ---- Entrypoint Interception (ServerFunctionManager.execute & FunctionCommand) ----

    /**
     * Checks whether {@code fn} should execute in JIT right now (promoting lazily at {@link #T1_THRESHOLD}).
     * Returns the compiled {@link FunctionSlot}, or {@code null} if Vanilla Tier-0 should execute instead.
     */
    public FunctionSlot prepareEntrySlot(CommandFunction<CommandSourceStack> fn, boolean isMacroCall) {
        if (!enabled || fn == null) return null;
        totalEntryInvocations.incrementAndGet();

        ResourceId fnId = toResourceId(fn.id());
        FunctionSlot slot = getOrCreateSlot(fnId, isMacroCall);
        Tier cur = slot.tier.get();
        if (cur == Tier.FAILED_FALLBACK || cur == Tier.TIER_1_COMPILING) {
            tier0VanillaInvocations.incrementAndGet();
            return null;
        }

        long count = slot.invocations.incrementAndGet();
        if (cur == Tier.TIER_0_VANILLA) {
            if (count < T1_THRESHOLD) {
                tier0VanillaInvocations.incrementAndGet();
                return null;
            }
            if (!compileLazy(fnId, isMacroCall)) {
                tier0VanillaInvocations.incrementAndGet();
                return null;
            }
        }
        if (slot.loadedClass == null) {
            tier0VanillaInvocations.incrementAndGet();
            return null;
        }
        return slot;
    }

    /**
     * Executes a prepared compiled slot, returning a 3-state {@link ExecOutcome}.
     */
    public ExecOutcome executePreparedSlot(
            FunctionSlot slot,
            CommandSourceStack source,
            CompoundTag macroArgsTag,
            CommandResultCallback callback,
            net.minecraft.commands.execution.Frame returnParentFrame
    ) {
        return executePreparedSlot(slot, source, macroArgsTag, null, callback, returnParentFrame, null);
    }

    public ExecOutcome executePreparedSlot(
            FunctionSlot slot,
            CommandSourceStack source,
            CompoundTag macroArgsTag,
            Object[] prevalidatedMacroArgs,
            CommandResultCallback callback,
            net.minecraft.commands.execution.Frame returnParentFrame,
            ExecutionContext<?> enclosingContext
    ) {
        if (!enabled || slot == null || source == null) return ExecOutcome.PRE_EXEC_FALLBACK;
        HiddenClassLoader.LoadedClass loaded = slot.loadedClass;
        if (loaded == null) return ExecOutcome.PRE_EXEC_FALLBACK;

        Object[] boundArgs = null;
        if (slot.isMacro) {
            boundArgs = prevalidatedMacroArgs != null
                    ? prevalidatedMacroArgs
                    : bindCompoundToMacroArgsStrict(slot.irFunction, macroArgsTag);
            if (boundArgs == null) {
                return ExecOutcome.PRE_EXEC_FALLBACK;
            }
        }

        jitEntryInvocations.incrementAndGet();

        ServerLevel level = source.getLevel();
        Entity executor = source.getEntity();
        Vec3 pos = source.getPosition();
        Vec2 rot = source.getRotation();
        int ctxFlags = source.getAnchor() == EntityAnchorArgument.Anchor.EYES
                ? AnchorKind.EYES.flagBit()
                : AnchorKind.FEET.flagBit();
        String dim = level.dimension().identifier().toString();

        ExecutionContext<?> effectiveCtx = enclosingContext != null ? enclosingContext : currentVanillaExecutionContext();
        JitExecState state = borrowState(level, effectiveCtx);
        try {
            if (state.remainingQuota <= 0) {
                return ExecOutcome.EXECUTED_OK;
            }
            if (slot.isMacro) {
                loaded.entryHandle().invoke(state, level, executor, pos.x, pos.y, pos.z, rot.y, rot.x, ctxFlags, dim, boundArgs);
            } else {
                loaded.entryHandle().invoke(state, level, executor, pos.x, pos.y, pos.z, rot.y, rot.x, ctxFlags, dim);
            }
            if (state.hasReturned) {
                if (callback != null && callback != CommandResultCallback.EMPTY) {
                    callback.onResult(state.returnSuccess, state.returnValue);
                }
                if (returnParentFrame != null) {
                    returnParentFrame.discard();
                }
            }
            return ExecOutcome.EXECUTED_OK;
        } catch (Throwable t) {
            LOGGER.error("JIT execution error in {}, permanently falling back to Vanilla for future calls", slot.id, t);
            invalidateFailedSlot(slot);
            return ExecOutcome.MID_EXEC_FAILED;
        } finally {
            releaseState(state, effectiveCtx);
        }
    }

    /**
     * Immediately marks {@code slot} as {@link Tier#FAILED_FALLBACK}, clears {@code loadedClass},
     * and resets + synchronizes its {@link MutableCallSite} back to the Tier-0 trampoline so no
     * compiled caller retains a stale link to a failing hidden class.
     */
    void invalidateFailedSlot(FunctionSlot slot) {
        synchronized (installLock) {
            slot.tier.set(Tier.FAILED_FALLBACK);
            slot.loadedClass = null;
            MethodHandle tramp = slot.isMacro ? boundMacroTrampoline(slot.id) : boundPlainTrampoline(slot.id);
            SwitchPoint sp = this.activeGeneration.switchPoint();
            slot.callSite.setTarget(sp.guardWithTest(tramp, tramp));
            MutableCallSite.syncAll(new MutableCallSite[]{slot.callSite});
        }
    }

    /**
     * Attempts to execute {@code fn} via the JIT engine.
     */
    public ExecOutcome tryExecuteEntry(
            CommandFunction<CommandSourceStack> fn,
            CommandSourceStack source,
            CompoundTag macroArgsTag,
            CommandResultCallback callback
    ) {
        if (!enabled || fn == null || source == null) return ExecOutcome.PRE_EXEC_FALLBACK;
        FunctionSlot slot = prepareEntrySlot(fn, macroArgsTag != null);
        if (slot == null) return ExecOutcome.PRE_EXEC_FALLBACK;
        return executePreparedSlot(slot, source, macroArgsTag, null, callback, null, null);
    }

    /**
     * Direct invocation from {@link Mc12111RuntimeOps#invokeMacroTemplateLine} or
     * {@link Mc12111RuntimeOps#invokeDynamicMacro} when a dynamic macro line expands to a
     * {@code function <id> [with storage ... | {...}]} call.
     */
    public ExecOutcome tryInvokeFromRuntime(
            ResourceId fnId,
            JitExecState state,
            ServerLevel level,
            Entity executor,
            double x, double y, double z,
            float yaw, float pitch,
            int ctxFlags,
            String dim,
            CompoundTag macroArgsTag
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
            CompoundTag macroArgsTag,
            String storeHolder,
            String storeObj,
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
            CompoundTag macroArgsTag,
            String storeHolder,
            String storeObj,
            boolean storeSuccessMode,
            boolean propagateReturnToState
    ) {
        if (!enabled) return ExecOutcome.PRE_EXEC_FALLBACK;
        boolean hasArgs = macroArgsTag != null;

        // Hot fast-path: check already-compiled or settled slots BEFORE any objective snapshot or library lookup!
        FunctionSlot fastSlot = hasArgs ? macroSlots.get(fnId) : plainSlots.get(fnId);
        if (fastSlot == null && hasArgs) {
            fastSlot = plainSlots.get(fnId);
        }
        if (fastSlot != null) {
            Tier fastTier = fastSlot.tier.get();
            if (fastTier == Tier.TIER_1_COMPILED) {
                HiddenClassLoader.LoadedClass loaded = fastSlot.loadedClass;
                if (loaded != null) {
                    if (fastSlot.isMacro && !hasArgs) {
                        return ExecOutcome.PRE_EXEC_FALLBACK;
                    }
                    fastSlot.invocations.incrementAndGet();
                    return invokeCompiledFromRuntime(
                            fastSlot, loaded, fnId, state, level, executor,
                            x, y, z, yaw, pitch, ctxFlags, dim,
                            macroArgsTag, storeHolder, storeObj, storeSuccessMode, propagateReturnToState);
                }
            } else if (fastTier == Tier.FAILED_FALLBACK || fastTier == Tier.TIER_1_COMPILING) {
                return ExecOutcome.PRE_EXEC_FALLBACK;
            }
        }

        // Cold / warmup path
        ServerGeneration gen = this.activeGeneration;
        ServerFunctionLibrary lib = gen.library();
        if (lib == null) return ExecOutcome.PRE_EXEC_FALLBACK;
        Identifier mcId = Identifier.tryBuild(fnId.namespace(), fnId.path());
        if (mcId == null) return ExecOutcome.PRE_EXEC_FALLBACK;
        Optional<CommandFunction<CommandSourceStack>> optFn = lib.getFunction(mcId);
        if (optFn.isEmpty()) return ExecOutcome.PRE_EXEC_FALLBACK;

        IrFunction rawIr = gen.rawIrCache().get(fnId);
        if (rawIr == null) {
            rawIr = getOrParseRawIr(gen, fnId, snapshotObjectiveKinds());
        }
        if (rawIr == null || rawIr.kind() == FunctionKind.DYNAMIC_MACRO) {
            if (rawIr != null && rawIr.kind() == FunctionKind.DYNAMIC_MACRO) {
                getOrCreateSlot(fnId, hasArgs).tier.compareAndSet(Tier.TIER_0_VANILLA, Tier.FAILED_FALLBACK);
            }
            return ExecOutcome.PRE_EXEC_FALLBACK;
        }
        boolean isMacroTarget = rawIr.kind() == FunctionKind.STRUCTURED_MACRO;
        if (isMacroTarget && !hasArgs) {
            return ExecOutcome.PRE_EXEC_FALLBACK;
        }

        FunctionSlot slot = getOrCreateSlot(fnId, isMacroTarget);
        Tier cur = slot.tier.get();
        if (cur == Tier.FAILED_FALLBACK || cur == Tier.TIER_1_COMPILING) {
            return ExecOutcome.PRE_EXEC_FALLBACK;
        }

        long count = slot.invocations.incrementAndGet();
        if (cur == Tier.TIER_0_VANILLA) {
            if (count < T1_THRESHOLD) {
                return ExecOutcome.PRE_EXEC_FALLBACK;
            }
            if (!compileLazy(fnId, isMacroTarget)) {
                return ExecOutcome.PRE_EXEC_FALLBACK;
            }
        }
        HiddenClassLoader.LoadedClass loaded = slot.loadedClass;
        if (loaded == null) return ExecOutcome.PRE_EXEC_FALLBACK;

        return invokeCompiledFromRuntime(
                slot, loaded, fnId, state, level, executor,
                x, y, z, yaw, pitch, ctxFlags, dim,
                macroArgsTag, storeHolder, storeObj, storeSuccessMode, propagateReturnToState);
    }

    private ExecOutcome invokeCompiledFromRuntime(
            FunctionSlot slot,
            HiddenClassLoader.LoadedClass loaded,
            ResourceId fnId,
            JitExecState state,
            ServerLevel level,
            Entity executor,
            double x, double y, double z,
            float yaw, float pitch,
            int ctxFlags,
            String dim,
            CompoundTag macroArgsTag,
            String storeHolder,
            String storeObj,
            boolean storeSuccessMode,
            boolean propagateReturnToState
    ) {
        Object[] boundArgs = null;
        if (slot.isMacro) {
            boundArgs = bindCompoundToMacroArgsStrict(slot.irFunction, macroArgsTag);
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

        try {
            if (slot.isMacro) {
                loaded.entryHandle().invoke(state, level, executor, x, y, z, yaw, pitch, ctxFlags, dim, boundArgs);
            } else {
                loaded.entryHandle().invoke(state, level, executor, x, y, z, yaw, pitch, ctxFlags, dim);
            }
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
                Mc12111RuntimeOps.setNamedScore(level, storeHolder, storeObj,
                        storeSuccessMode ? (retSucc ? 1 : 0) : retVal);
            }
            return ExecOutcome.EXECUTED_OK;
        } catch (Throwable t) {
            LOGGER.error("JIT runtime macro-dispatch error in {}, permanently falling back to Vanilla for future calls", fnId, t);
            invalidateFailedSlot(slot);
            if (propagateReturnToState) {
                state.hasReturned = false;
                state.returnSuccess = false;
                state.returnValue = 0;
            } else {
                state.hasReturned = savedHasRet;
                state.returnSuccess = savedRetSucc;
                state.returnValue = savedRetVal;
            }
            return ExecOutcome.MID_EXEC_FAILED;
        }
    }

    /**
     * Direct invocation of a {@code #tag} from {@link Mc12111RuntimeOps#invokeMacroTemplateLine}
     * (e.g., Bookshelf's {@code $execute store result score $raycast.hit_flag bs.lambda run $(blocks)}
     * expanding to {@code ... run function #bs.hitbox:callback/get_block_shape}!).
     * Captures exact callback {@code lastSuccess}/{@code lastResult} without Brigadier overhead.
     */
    public boolean tryInvokeTagFromRuntime(
            ResourceId tagId,
            JitExecState state,
            ServerLevel level,
            Entity exec,
            double x, double y, double z,
            float yaw, float pitch,
            int ctxFlags,
            String dim,
            String storeHolder,
            String storeObj,
            boolean storeSuccessMode
    ) {
        if (!enabled) return false;
        List<ResourceId> targets = resolveTagTargetIds(tagId);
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
                MethodHandle targetMh = getOrCreateSlot(targets.get(i), false).callSite.dynamicInvoker();
                targetMh.invoke(state, level, exec, x, y, z, yaw, pitch, ctxFlags, dim);
                if (state.hasReturned) {
                    anyRet = true;
                    lastSucc = state.returnSuccess;
                    lastVal = state.returnValue;
                    if (storeHolder != null) {
                        Mc12111RuntimeOps.setNamedScore(level, storeHolder, storeObj,
                                storeSuccessMode ? (lastSucc ? 1 : 0) : lastVal);
                    }
                }
            }
            state.lastSuccess = anyRet && lastSucc;
            state.lastResult = anyRet ? lastVal : 0;
            return true;
        } catch (Throwable t) {
            LOGGER.warn("JIT runtime tag-dispatch error in #{}: {}", tagId, t.toString());
            return false;
        } finally {
            state.hasReturned = savedHasRet;
            state.returnSuccess = savedRetSucc;
            state.returnValue = savedRetVal;
        }
    }

    /**
     * Evaluates {@code execute if/unless function <id|#tag>} directly through JIT callsites
     * (falling back to Vanilla Tier-0 trampoline when cold or non-compilable), returning
     * {@code true} iff any target function returned a non-zero value.
     */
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
                MethodHandle targetMh = getOrCreateSlot(targets.get(i), false).callSite.dynamicInvoker();
                targetMh.invoke(state, level, exec, x, y, z, yaw, pitch, ctxFlags, dim);
                if (state.hasReturned) {
                    // Exact Vanilla ExecuteCommand parity: CallFunction runs with returnParentFrame=true,
                    // so the FIRST explicit return in the tag immediately discards remaining tag members!
                    matched = (state.returnValue != 0);
                    break;
                }
            }
            return matched;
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

    // ---- CallSiteResolver (INVOKEDYNAMIC linking for compiled functions) ----

    @Override
    public MutableCallSite resolveDirectCallSite(ResourceId target) {
        return getOrCreateSlot(target, false).callSite;
    }

    @Override
    public MutableCallSite resolveMacroCallSite(ResourceId target) {
        return getOrCreateSlot(target, true).callSite;
    }

    @Override
    public MutableCallSite resolveTagCallSite(ResourceId tagId) {
        return tagCallSites.computeIfAbsent(tagId, id -> {
            MutableCallSite mcs = new MutableCallSite(ABI.plainMethodType());
            MethodHandle disp = boundTagHandle(id);
            mcs.setTarget(activeGeneration.switchPoint().guardWithTest(disp, disp));
            return mcs;
        });
    }

    private FunctionSlot getOrCreateSlot(ResourceId id, boolean isMacro) {
        Map<ResourceId, FunctionSlot> map = isMacro ? macroSlots : plainSlots;
        return map.computeIfAbsent(id, key -> {
            MethodType mt = isMacro ? ABI.macroMethodType() : ABI.plainMethodType();
            FunctionSlot slot = new FunctionSlot(key, isMacro, mt);
            MethodHandle tramp = isMacro ? boundMacroTrampoline(key) : boundPlainTrampoline(key);
            slot.callSite.setTarget(activeGeneration.switchPoint().guardWithTest(tramp, tramp));
            return slot;
        });
    }

    private MethodHandle boundPlainTrampoline(ResourceId id) {
        return MH_PLAIN_TRAMPOLINE.bindTo(this).bindTo(id);
    }

    private MethodHandle boundMacroTrampoline(ResourceId id) {
        return MH_MACRO_TRAMPOLINE.bindTo(this).bindTo(id);
    }

    private MethodHandle boundTagHandle(ResourceId tagId) {
        return MH_TAG_DISPATCH.bindTo(this).bindTo(tagId);
    }

    // ---- Lazy Compilation (Orthogonal IR v2, Sync <= threshold / Non-Blocking Async > threshold) ----

    private boolean compileLazy(ResourceId fnId, boolean expectMacro) {
        ServerGeneration gen = this.activeGeneration;
        FunctionSlot slot = getOrCreateSlot(fnId, expectMacro);
        Tier cur = slot.tier.get();
        if (cur == Tier.TIER_1_COMPILED && slot.loadedClass != null) {
            return true;
        }
        if (cur == Tier.FAILED_FALLBACK || cur == Tier.TIER_1_COMPILING) {
            return false;
        }

        // Fast pre-parse check BEFORE snapshotting objectives
        IrFunction rawRoot = gen.rawIrCache().get(fnId);
        List<String> lines = null;
        if (rawRoot == null) {
            lines = gen.rawSources().get(toIdentifier(fnId));
            if (lines == null) {
                slot.tier.compareAndSet(Tier.TIER_0_VANILLA, Tier.FAILED_FALLBACK);
                return false;
            }
        }

        // Snapshot scoreboard objective kinds ON THE SERVER THREAD (never touch ServerScoreboard off-thread!)
        Map<String, ObjectiveKind> objKinds = snapshotObjectiveKinds();

        if (rawRoot == null) {
            if (lines.size() > asyncCompileOpThreshold && !closed) {
                submitAsyncCompile(slot, fnId, expectMacro, null, gen, objKinds);
                return false;
            }
            rawRoot = getOrParseRawIr(gen, fnId, objKinds);
        }
        if (rawRoot == null || rawRoot.kind() == FunctionKind.DYNAMIC_MACRO
                || (rawRoot.kind() == FunctionKind.STRUCTURED_MACRO) != expectMacro) {
            slot.tier.compareAndSet(Tier.TIER_0_VANILLA, Tier.FAILED_FALLBACK);
            return false;
        }
        if (rawRoot.totalOpCount() > asyncCompileOpThreshold && !closed) {
            submitAsyncCompile(slot, fnId, expectMacro, rawRoot, gen, objKinds);
            return false;
        }

        // Small function (<= asyncCompileOpThreshold): compile synchronously (~1-3 ms)
        if (!slot.tier.compareAndSet(Tier.TIER_0_VANILLA, Tier.TIER_1_COMPILING)) {
            return slot.tier.get() == Tier.TIER_1_COMPILED && slot.loadedClass != null;
        }
        return compileAndInstall(slot, fnId, expectMacro, rawRoot, gen, objKinds, false);
    }

    private void submitAsyncCompile(
            FunctionSlot slot,
            ResourceId fnId,
            boolean expectMacro,
            IrFunction preParsedRoot,
            ServerGeneration gen,
            Map<String, ObjectiveKind> objKinds
    ) {
        if (closed) return;
        if (!slot.tier.compareAndSet(Tier.TIER_0_VANILLA, Tier.TIER_1_COMPILING)) {
            return;
        }
        ExecutorService exec = getOrCreateCompilerExecutor();
        if (exec == null || closed) {
            slot.tier.compareAndSet(Tier.TIER_1_COMPILING, Tier.TIER_0_VANILLA);
            return;
        }
        pendingAsyncCompiles.incrementAndGet();
        try {
            exec.execute(() -> {
                try {
                    compileAndInstall(slot, fnId, expectMacro, preParsedRoot, gen, objKinds, true);
                } finally {
                    finishPendingAsync();
                }
            });
        } catch (RejectedExecutionException rejected) {
            slot.tier.compareAndSet(Tier.TIER_1_COMPILING, Tier.TIER_0_VANILLA);
            finishPendingAsync();
        }
    }

    private boolean compileAndInstall(
            FunctionSlot slot,
            ResourceId fnId,
            boolean expectMacro,
            IrFunction preParsedRoot,
            ServerGeneration gen,
            Map<String, ObjectiveKind> objKinds,
            boolean isAsync
    ) {
        if (closed || activeGeneration.generationId() != gen.generationId()) {
            if (isAsync) asyncCompilesDiscarded.incrementAndGet();
            return false;
        }
        long t0 = System.nanoTime();
        try {
            IrFunction rawRoot = preParsedRoot != null ? preParsedRoot : getOrParseRawIr(gen, fnId, objKinds);
            if (rawRoot == null || rawRoot.kind() == FunctionKind.DYNAMIC_MACRO
                    || (rawRoot.kind() == FunctionKind.STRUCTURED_MACRO) != expectMacro) {
                synchronized (installLock) {
                    if (!closed && activeGeneration.generationId() == gen.generationId()) {
                        slot.tier.set(Tier.FAILED_FALLBACK);
                    }
                }
                return false;
            }

            IrPack closurePack = buildLazyClosurePack(gen, fnId, rawRoot, objKinds);
            IrPack optPack = pipeline.run(closurePack);
            IrFunction optFn = optPack.function(fnId);
            if (optFn == null) {
                synchronized (installLock) {
                    if (!closed && activeGeneration.generationId() == gen.generationId()) {
                        slot.tier.set(Tier.FAILED_FALLBACK);
                    }
                }
                return false;
            }

            if (closed || activeGeneration.generationId() != gen.generationId()) {
                if (isAsync) asyncCompilesDiscarded.incrementAndGet();
                return false;
            }

            EffectAnalyzer effectAnalyzer = new EffectAnalyzer(optPack);
            ContextLivenessAnalysis liveness = new ContextLivenessAnalysis(optPack, effectAnalyzer);
            SelectorAliasAnalysis.SnapshotAnalysis snapshots =
                    SelectorAliasAnalysis.analyzeFunctionSnapshots(optFn, effectAnalyzer);
            McfBytecodeCompiler.CompiledArtifact artifact = compiler.compileFunction(
                    optFn, optPack, lowerer, effectAnalyzer, liveness, snapshots, this);

            if (closed || activeGeneration.generationId() != gen.generationId()) {
                if (isAsync) asyncCompilesDiscarded.incrementAndGet();
                return false;
            }

            MethodType mt = artifact.isMacro() ? ABI.macroMethodType() : ABI.plainMethodType();
            HiddenClassLoader.LoadedClass loaded = HiddenClassLoader.defineHidden(
                    artifact.bytecode(), artifact.constPool(), artifact.entryMethodName(), mt);

            synchronized (installLock) {
                if (closed || activeGeneration.generationId() != gen.generationId()) {
                    if (isAsync) asyncCompilesDiscarded.incrementAndGet();
                    return false;
                }
                Tier cur = slot.tier.get();
                if (cur == Tier.TIER_1_COMPILED || cur == Tier.FAILED_FALLBACK) {
                    return cur == Tier.TIER_1_COMPILED && slot.loadedClass != null;
                }
                MethodHandle fallback = artifact.isMacro() ? boundMacroTrampoline(fnId) : boundPlainTrampoline(fnId);
                MethodHandle targetHandle = artifact.isMacro()
                        ? MethodHandles.guardWithTest(MH_ALL_MACRO_ARGS_NON_NULL, loaded.entryHandle(), fallback)
                        : loaded.entryHandle();
                MethodHandle guarded = gen.switchPoint().guardWithTest(targetHandle, fallback);

                slot.irFunction = optFn;
                slot.loadedClass = loaded;
                slot.tier.set(Tier.TIER_1_COMPILED);
                slot.callSite.setTarget(guarded);
                MutableCallSite.syncAll(new MutableCallSite[]{slot.callSite});

                compiledCount.incrementAndGet();
                totalCompileNanos.addAndGet(System.nanoTime() - t0);
                if (isAsync) asyncCompilesCompleted.incrementAndGet();
                return true;
            }
        } catch (Throwable t) {
            LOGGER.warn("Failed to JIT-compile {} ({}), using Vanilla fallback", fnId, t.toString());
            synchronized (installLock) {
                if (!closed && activeGeneration.generationId() == gen.generationId()) {
                    slot.tier.set(Tier.FAILED_FALLBACK);
                    compileFailures.incrementAndGet();
                }
            }
            return false;
        }
    }

    private IrFunction getOrParseRawIr(ServerGeneration gen, ResourceId fnId, Map<String, ObjectiveKind> objKinds) {
        IrFunction cached = gen.rawIrCache().get(fnId);
        if (cached != null) return cached;
        List<String> lines = gen.rawSources().get(toIdentifier(fnId));
        if (lines == null) return null;
        String joined = String.join("\n", lines);
        // === PREDICATE IR V2 ===
        java.util.function.Function<String, String> predResolver = (gen.reloadableRegistries() != null && gen.predicateJsonOps() != null)
                ? idStr -> resolvePredicateJson(gen, idStr)
                : null;
        IrFunction parsed = new McFunctionParser().parseFunction(fnId, joined, objKinds, null, predResolver);
        gen.rawIrCache().put(fnId, parsed);
        return parsed;
    }

    // === PREDICATE IR V2 ===

    public String resolvePredicateJson(String idStr) {
        return resolvePredicateJson(this.activeGeneration, idStr);
    }

    private static String resolvePredicateJson(ServerGeneration gen, String idStr) {
        if (gen == null || idStr == null || gen.reloadableRegistries() == null || gen.predicateJsonOps() == null) {
            return null;
        }
        Optional<String> cached = gen.predicateJsonCache().get(idStr);
        if (cached != null) return cached.orElse(null);
        Optional<String> encoded = gen.predicateJsonCache().computeIfAbsent(idStr, keyStr -> {
            try {
                ResourceId rid = ResourceId.parse(keyStr);
                Identifier mcId = Identifier.tryBuild(rid.namespace(), rid.path());
                if (mcId == null) return Optional.empty();
                ResourceKey<LootItemCondition> rk = ResourceKey.create(Registries.PREDICATE, mcId);
                Optional<Holder.Reference<LootItemCondition>> opt = gen.reloadableRegistries()
                        .lookup(Registries.PREDICATE)
                        .flatMap(reg -> reg.get(rk));
                if (opt.isEmpty()) return Optional.empty();
                return LootItemCondition.DIRECT_CODEC
                        .encodeStart(gen.predicateJsonOps(), opt.get().value())
                        .result()
                        .map(JsonElement::toString);
            } catch (RuntimeException ex) {
                return Optional.empty();
            }
        });
        return encoded.orElse(null);
    }

    public Map<String, ObjectiveKind> snapshotObjectiveKindsPublic() {
        return server != null ? snapshotObjectiveKinds() : Map.of();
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

        // Fast-path for leaf functions (e.g. 6,108-op neural-network scoreboard layers with zero callees)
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
                    List<String> depLines = gen.rawSources().get(toIdentifier(dep));
                    if (depLines != null && depLines.size() > 500) {
                        continue;
                    }
                    IrFunction depIr = getOrParseRawIr(gen, dep, objKinds);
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

    private List<ResourceId> resolveTagTargetIds(ResourceId tagId) {
        return resolveTagTargetIds(this.activeGeneration, tagId);
    }

    private static List<ResourceId> resolveTagTargetIds(ServerGeneration gen, ResourceId tagId) {
        ServerFunctionLibrary lib = gen.library();
        if (lib == null) return List.of();
        Collection<CommandFunction<CommandSourceStack>> fns = lib.getTag(toIdentifier(tagId));
        if (fns.isEmpty()) return List.of();
        List<ResourceId> ids = new ArrayList<>(fns.size());
        for (CommandFunction<CommandSourceStack> f : fns) {
            ids.add(toResourceId(f.id()));
        }
        return ids;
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

    // ---- Internal Tier-0 Trampolines & #Tag Dispatcher ----

    private void plainTrampoline(
            ResourceId fnId,
            JitExecState state,
            ServerLevel level,
            Entity exec,
            double x, double y, double z,
            float yaw, float pitch,
            int ctxFlags,
            String dim
    ) throws Throwable {
        FunctionSlot slot = getOrCreateSlot(fnId, false);
        long count = slot.invocations.incrementAndGet();
        Tier cur = slot.tier.get();
        if (enabled && cur == Tier.TIER_0_VANILLA && count >= T1_THRESHOLD) {
            if (compileLazy(fnId, false)) {
                HiddenClassLoader.LoadedClass loaded = slot.loadedClass;
                if (loaded != null) {
                    loaded.entryHandle().invoke(state, level, exec, x, y, z, yaw, pitch, ctxFlags, dim);
                    return;
                }
            }
        }
        if (enabled && slot.tier.get() == Tier.TIER_1_COMPILED) {
            HiddenClassLoader.LoadedClass loaded = slot.loadedClass;
            if (loaded != null) {
                loaded.entryHandle().invoke(state, level, exec, x, y, z, yaw, pitch, ctxFlags, dim);
                return;
            }
        }
        runVanillaSubFunction(fnId, state, level, exec, x, y, z, yaw, pitch, ctxFlags, dim, null);
    }

    private void macroTrampoline(
            ResourceId fnId,
            JitExecState state,
            ServerLevel level,
            Entity exec,
            double x, double y, double z,
            float yaw, float pitch,
            int ctxFlags,
            String dim,
            Object[] macroArgs
    ) throws Throwable {
        FunctionSlot slot = getOrCreateSlot(fnId, true);
        long count = slot.invocations.incrementAndGet();
        Tier cur = slot.tier.get();
        boolean argsValid = allMacroArgsNonNull(macroArgs);
        if (enabled && argsValid && cur == Tier.TIER_0_VANILLA && count >= T1_THRESHOLD) {
            if (compileLazy(fnId, true)) {
                HiddenClassLoader.LoadedClass loaded = slot.loadedClass;
                if (loaded != null) {
                    loaded.entryHandle().invoke(state, level, exec, x, y, z, yaw, pitch, ctxFlags, dim, macroArgs);
                    return;
                }
            }
        }
        if (enabled && argsValid && slot.tier.get() == Tier.TIER_1_COMPILED) {
            HiddenClassLoader.LoadedClass loaded = slot.loadedClass;
            if (loaded != null) {
                loaded.entryHandle().invoke(state, level, exec, x, y, z, yaw, pitch, ctxFlags, dim, macroArgs);
                return;
            }
        }
        ServerGeneration gen = this.activeGeneration;
        IrFunction rawIr = gen.rawIrCache().get(fnId);
        if (rawIr == null) {
            rawIr = getOrParseRawIr(gen, fnId, snapshotObjectiveKinds());
        }
        // Fast-path pre-check: if a required MacroFunction parameter is absent/null, fail cleanly
        // without allocating CompoundTag, materializing CommandSourceStack, or throwing FunctionInstantiationException!
        if (!argsValid && rawIr != null && !rawIr.params().isEmpty()) {
            ServerFunctionLibrary lib = gen.library();
            if (lib != null) {
                Optional<CommandFunction<CommandSourceStack>> opt = lib.getFunction(toIdentifier(fnId));
                if (opt.isPresent() && opt.get() instanceof MacroFunction<?> mf) {
                    List<String> reqParams = getMacroParameters(mf);
                    if (reqParams != null && !hasAllMacroArrayParams(reqParams, rawIr.params(), macroArgs)) {
                        state.hasReturned = true;
                        state.returnSuccess = false;
                        state.returnValue = 0;
                        state.lastSuccess = false;
                        state.lastResult = 0;
                        return;
                    }
                }
            }
        }
        CompoundTag tag = new CompoundTag();
        if (rawIr != null && macroArgs != null) {
            List<MacroParamSchema> params = rawIr.params();
            for (int i = 0; i < params.size() && i < macroArgs.length; i++) {
                if (macroArgs[i] != null) {
                    tag.put(params.get(i).name(), Mc12111RuntimeOps.javaToMcTag(macroArgs[i]));
                }
            }
        }
        runVanillaSubFunction(fnId, state, level, exec, x, y, z, yaw, pitch, ctxFlags, dim, tag);
    }

    // === VANILLA COMMAND COVERAGE ===
    public void invokeTagWithMacroArgs(
            ResourceId tagId,
            JitExecState state,
            ServerLevel level,
            Entity exec,
            double x, double y, double z,
            float yaw, float pitch,
            int ctxFlags,
            String dim,
            CompoundTag macroArgs
    ) {
        List<ResourceId> targets = resolveTagTargetIds(tagId);
        // Mirror Vanilla FunctionCommand.queueFunctionsNoReturn: pre-validate required macro params
        // across all tag members before executing any member so instantiation failure aborts the tag.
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
                boolean instantiated = runVanillaSubFunctionChecked(
                        target, state, level, exec, x, y, z, yaw, pitch, ctxFlags, dim, macroArgs);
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

    private void tagDispatch(
            ResourceId tagId,
            JitExecState state,
            ServerLevel level,
            Entity exec,
            double x, double y, double z,
            float yaw, float pitch,
            int ctxFlags,
            String dim
    ) throws Throwable {
        List<ResourceId> targets = resolveTagTargetIds(tagId);
        for (int i = 0; i < targets.size(); i++) {
            if (state.remainingQuota <= 0) break;
            state.hasReturned = false;
            MethodHandle targetMh = getOrCreateSlot(targets.get(i), false).callSite.dynamicInvoker();
            targetMh.invoke(state, level, exec, x, y, z, yaw, pitch, ctxFlags, dim);
            state.hasReturned = false;
        }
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
            CompoundTag macroArgs
    ) {
        runVanillaSubFunctionChecked(fnId, state, level, exec, x, y, z, yaw, pitch, ctxFlags, dim, macroArgs);
    }

    private boolean runVanillaSubFunctionChecked(
            ResourceId fnId,
            JitExecState state,
            ServerLevel level,
            Entity exec,
            double x, double y, double z,
            float yaw, float pitch,
            int ctxFlags,
            String dim,
            CompoundTag macroArgs
    ) {
        ServerFunctionLibrary lib = this.activeGeneration.library();
        if (lib == null) return true;
        Optional<CommandFunction<CommandSourceStack>> opt = lib.getFunction(toIdentifier(fnId));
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

        CommandSourceStack css = Mc12111RuntimeOps.materializeSource(
                level, exec, x, y, z, yaw, pitch, ctxFlags, dim,
                (success, value) -> {
                    state.hasReturned = true;
                    state.returnSuccess = success;
                    state.returnValue = value;
                });
        try {
            InstantiatedFunction<CommandSourceStack> inst = fn.instantiate(macroArgs, server.getCommands().getDispatcher());
            Mc12111RuntimeOps.runSynchronouslyInFreshContext(level, state,
                    ctx -> ExecutionContext.queueInitialFunctionCall(ctx, inst, css, css.callback()));
            return true;
        } catch (net.minecraft.commands.FunctionInstantiationException e) {
            // Expected Vanilla gameplay rejection (e.g. missing/unconvertible macro argument):
            // mirror Vanilla FunctionCommand by failing cleanly and propagating failure to store callbacks.
            state.hasReturned = true;
            state.returnSuccess = false;
            state.returnValue = 0;
            state.lastSuccess = false;
            state.lastResult = 0;
            return false;
        } catch (Throwable t) {
            LOGGER.warn("Vanilla fallback execution failed for {}: {}", fnId, t.toString());
            return true;
        } finally {
            state.invalidateBlockCache();
            state.invalidateCssCache();
        }
    }

    // ---- Helpers ----

    private static volatile java.lang.reflect.Field MACRO_PARAMS_FALLBACK_FIELD;
    private static volatile boolean MACRO_PARAMS_FALLBACK_INIT;

    @SuppressWarnings("unchecked")
    static List<String> getMacroParameters(MacroFunction<?> mf) {
        if (mf instanceof AccessorMacroFunction acc) {
            return acc.mcfjit$getParameters();
        }
        // Fallback only for non-mixin-transformed JUnit test JVMs
        if (!MACRO_PARAMS_FALLBACK_INIT) {
            try {
                java.lang.reflect.Field f = MacroFunction.class.getDeclaredField("parameters");
                f.setAccessible(true);
                MACRO_PARAMS_FALLBACK_FIELD = f;
            } catch (Throwable ignored) {
                MACRO_PARAMS_FALLBACK_FIELD = null;
            }
            MACRO_PARAMS_FALLBACK_INIT = true;
        }
        java.lang.reflect.Field f = MACRO_PARAMS_FALLBACK_FIELD;
        if (f == null) return null;
        try {
            return (List<String>) f.get(mf);
        } catch (Throwable ignored) {
            return null;
        }
    }

    /**
     * O(numParams) zero-exception pre-check mirroring Vanilla {@code MacroFunction.instantiate}:
     * returns {@code false} if {@code fn} is a {@link MacroFunction} and {@code macroArgs} is
     * {@code null} or missing any required parameter key, avoiding {@code FunctionInstantiationException}.
     */
    public static boolean hasAllRequiredMacroParams(CommandFunction<?> fn, CompoundTag macroArgs) {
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

    private static boolean hasAllMacroArrayParams(
            List<String> reqParams, List<MacroParamSchema> irParams, Object[] macroArgs
    ) {
        if (macroArgs == null) return false;
        int n = reqParams.size();
        int m = Math.min(irParams.size(), macroArgs.length);
        for (int i = 0; i < n; i++) {
            String req = reqParams.get(i);
            boolean found = false;
            for (int j = 0; j < m; j++) {
                if (macroArgs[j] != null && req.equals(irParams.get(j).name())) {
                    found = true;
                    break;
                }
            }
            if (!found) return false;
        }
        return true;
    }

    /**
     * Strictly validates and binds {@code compound} to a compiled macro's parameter array.
     * Returns {@code null} (signaling safe {@link ExecOutcome#PRE_EXEC_FALLBACK}) if the compound
     * is null, any required parameter is absent, or a parameter's tag type is incompatible with
     * Vanilla macro substitution syntax (e.g. non-integer passed to an {@code INT} slot).
     */
    public static Object[] bindCompoundToMacroArgsStrict(IrFunction fn, CompoundTag compound) {
        if (fn == null || compound == null) return null;
        List<MacroParamSchema> params = fn.params();
        if (params.isEmpty()) return EMPTY_ARGS;
        Object[] out = new Object[params.size()];
        for (int i = 0; i < params.size(); i++) {
            MacroParamSchema param = params.get(i);
            Tag t = compound.get(param.name());
            if (t == null) {
                return null;
            }
            if (!isTagCompatibleWithParam(t, param.type())) {
                return null;
            }
            out[i] = Mc12111RuntimeOps.mcTagToJava(t);
        }
        return out;
    }

    private static boolean isTagCompatibleWithParam(Tag t, MacroParamSchema.MacroParamType type) {
        return switch (type) {
            case INT -> {
                if (t instanceof ByteTag || t instanceof ShortTag || t instanceof IntTag) {
                    yield true;
                }
                if (t instanceof LongTag lt) {
                    //? if >=1.21.5 {
                    long v = lt.longValue();
                    //? } else {
                    //long v = lt.getAsLong();
                    //? }
                    yield v >= Integer.MIN_VALUE && v <= Integer.MAX_VALUE;
                }
                if (t instanceof StringTag st) {
                    try {
                        //? if >=1.21.5 {
                        Integer.parseInt(st.value());
                        //? } else {
                        //Integer.parseInt(st.getAsString());
                        //? }
                        yield true;
                    } catch (NumberFormatException e) {
                        yield false;
                    }
                }
                yield false;
            }
            case DOUBLE, FLOAT -> {
                if (t instanceof NumericTag nt) {
                    //? if >=1.21.5 {
                    yield Double.isFinite(nt.doubleValue());
                    //? } else {
                    //yield Double.isFinite(nt.getAsDouble());
                    //? }
                }
                if (t instanceof StringTag st) {
                    try {
                        //? if >=1.21.5 {
                        yield Double.isFinite(Double.parseDouble(st.value()));
                        //? } else {
                        //yield Double.isFinite(Double.parseDouble(st.getAsString()));
                        //? }
                    } catch (NumberFormatException e) {
                        yield false;
                    }
                }
                yield false;
            }
            case RESOURCE_ID -> {
                if (t instanceof CompoundTag || t instanceof CollectionTag) {
                    yield false;
                }
                String s = Mc12111RuntimeOps.stringifyMacroArg(Mc12111RuntimeOps.mcTagToJava(t));
                if (s.startsWith("#")) s = s.substring(1);
                yield !s.isEmpty() && Identifier.tryParse(s) != null;
            }
            case STRING, NBT, ANY -> true;
        };
    }

    public static Object[] bindCompoundToMacroArgs(IrFunction fn, CompoundTag compound) {
        if (fn == null || fn.params().isEmpty()) return EMPTY_ARGS;
        List<MacroParamSchema> params = fn.params();
        Object[] out = new Object[params.size()];
        if (compound == null) return out;
        for (int i = 0; i < params.size(); i++) {
            Tag t = compound.get(params.get(i).name());
            out[i] = t == null ? null : Mc12111RuntimeOps.mcTagToJava(t);
        }
        return out;
    }

    static ExecutionContext<CommandSourceStack> currentVanillaExecutionContext() {
        try {
            return AccessorCommands.mcfjit$getCurrentExecutionContext().get();
        } catch (AssertionError ignored) {
            // Mixin Accessor not applied (unit tests outside Fabric Loader)
            return null;
        }
    }

    JitExecState borrowState(ServerLevel level, ExecutionContext<?> enclosingCtx) {
        ArrayDeque<JitExecState> pool = statePool.get();
        ArrayDeque<JitExecState> stack = activeStack.get();
        JitExecState state = pool.isEmpty() ? new JitExecState() : pool.pop();
        JitExecState parent = stack.peek();
        int quota;
        int forks;
        if (parent != null) {
            quota = Math.max(0, parent.remainingQuota);
            forks = Math.max(0, parent.remainingForks);
        } else if (level != null) {
            //? if >=1.21.11 {
            quota = level.getGameRules().get(GameRules.MAX_COMMAND_SEQUENCE_LENGTH);
            forks = level.getGameRules().get(GameRules.MAX_COMMAND_FORKS);
            //? } else {
            //quota = level.getGameRules().getInt(GameRules.RULE_MAX_COMMAND_CHAIN_LENGTH);
            //forks = level.getGameRules().getInt(GameRules.RULE_MAX_COMMAND_FORK_COUNT);
            //? }
        } else {
            quota = 65536;
            forks = 65536;
        }
        if (enclosingCtx instanceof AccessorExecutionContext acc) {
            quota = Math.min(quota, Math.max(0, acc.mcfjit$getCommandQuota()));
            forks = Math.min(forks, Math.max(0, enclosingCtx.forkLimit()));
        }
        state.reset(quota, forks, false);
        state.runtimeHost = this;
        stack.push(state);
        return state;
    }

    void releaseState(JitExecState state, ExecutionContext<?> enclosingCtx) {
        ArrayDeque<JitExecState> stack = activeStack.get();
        if (!stack.isEmpty()) stack.pop();
        int remQuota = Math.max(0, state.remainingQuota);
        int remForks = Math.max(0, state.remainingForks);
        JitExecState parent = stack.peek();
        if (parent != null) {
            parent.remainingQuota = Math.min(parent.remainingQuota, remQuota);
            parent.remainingForks = Math.min(parent.remainingForks, remForks);
        }
        if (enclosingCtx instanceof AccessorExecutionContext acc) {
            acc.mcfjit$setCommandQuota(Math.min(acc.mcfjit$getCommandQuota(), remQuota));
        }
        state.runtimeHost = null;
        state.matExecutor = null;
        state.matLevel = null;
        state.invalidateBlockCache();
        state.invalidateCssCache();
        ArrayDeque<JitExecState> pool = statePool.get();
        if (pool.size() < 16) {
            pool.push(state);
        }
    }

    public List<FunctionSlot> topCompiledSlots(int limit) {
        List<FunctionSlot> all = new ArrayList<>();
        for (FunctionSlot s : plainSlots.values()) {
            if (s.tier.get() == Tier.TIER_1_COMPILED) all.add(s);
        }
        for (FunctionSlot s : macroSlots.values()) {
            if (s.tier.get() == Tier.TIER_1_COMPILED) all.add(s);
        }
        all.sort(Comparator.comparingLong((FunctionSlot s) -> s.invocations.get()).reversed());
        return all.size() <= limit ? all : all.subList(0, limit);
    }

    public int rawSourceCount() {
        return activeGeneration.rawSources().size();
    }

    public static ResourceId toResourceId(Identifier id) {
        return ResourceId.of(id.getNamespace(), id.getPath());
    }

    public static Identifier toIdentifier(ResourceId id) {
        return Identifier.fromNamespaceAndPath(id.namespace(), id.path());
    }
}
