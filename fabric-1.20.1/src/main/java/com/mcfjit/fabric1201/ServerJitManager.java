package com.mcfjit.fabric1201;

import com.google.gson.Gson;
import com.mcfjit.fabric1201.mixin.AccessorServerFunctionManager;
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
import net.minecraft.commands.CommandFunction;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.arguments.EntityAnchorArgument;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.Tag;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.ServerFunctionLibrary;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.GameRules;
import net.minecraft.world.level.storage.loot.Deserializers;
import net.minecraft.world.level.storage.loot.LootDataManager;
import net.minecraft.world.level.storage.loot.LootDataType;
import net.minecraft.world.level.storage.loot.predicates.LootItemCondition;
import net.minecraft.world.phys.Vec2;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.scores.Objective;
import net.minecraft.world.scores.criteria.ObjectiveCriteria;
import org.objectweb.asm.Type;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.invoke.MutableCallSite;
import java.lang.invoke.SwitchPoint;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.function.IntConsumer;

/**
 * Lazy, tiered Orthogonal IR v2 JVM bytecode JIT engine integrated into Minecraft 1.20.1 (Java 17).
 * <p>
 * Key properties:
 * <ul>
 *   <li><b>Zero eager compilation on {@code /reload}</b>: cold functions are never parsed or compiled;
 *       raw lines captured by {@link FunctionSourceCapture} are lifted lazily once a function hits
 *       {@link #T1_THRESHOLD}.</li>
 *   <li><b>Unloadable HiddenClasses</b>: retired compiled classes release strong refs and invalidate via
 *       {@link SwitchPoint#invalidateAll} on {@code /reload}.</li>
 *   <li><b>Exact MC 1.20.1 semantics</b>: preserves {@code maxCommandChainLength} quota, executed-command
 *       return count, and {@code return <int>} via {@link CommandSourceStack#getReturnValueConsumer()}.</li>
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

    /** Lazy MC 1.20.1 Gson serializer for {@link LootItemCondition} predicates (avoids static Bootstrap init). */
    private static volatile Gson conditionGson;

    static Gson conditionGson() {
        Gson g = conditionGson;
        if (g == null) {
            synchronized (ServerJitManager.class) {
                g = conditionGson;
                if (g == null) {
                    g = Deserializers.createConditionSerializer().create();
                    conditionGson = g;
                }
            }
        }
        return g;
    }

    public static final RuntimeAbiSpec ABI = new RuntimeAbiSpec(
            Type.getInternalName(Mc1201RuntimeOps.class),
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

    public record EntryExecResult(boolean handled, int commandsExecuted) {
        public static final EntryExecResult NOT_HANDLED = new EntryExecResult(false, 0);
    }

    public static final class FunctionSlot {
        public final ResourceId id;
        public final MutableCallSite callSite;
        public final AtomicLong invocations = new AtomicLong(0);
        public final AtomicReference<Tier> tier = new AtomicReference<>(Tier.TIER_0_VANILLA);
        public volatile HiddenClassLoader.LoadedClass loadedClass;
        public volatile IrFunction irFunction;

        FunctionSlot(ResourceId id, MethodType mt) {
            this.id = id;
            this.callSite = new MutableCallSite(mt);
        }

        public Tier tier() { return tier.get(); }
    }

    private record ServerGeneration(
            long generationId,
            ServerFunctionLibrary library,
            SwitchPoint switchPoint,
            Map<ResourceLocation, List<String>> rawSources,
            ConcurrentHashMap<ResourceId, IrFunction> rawIrCache,
            LootDataManager lootData,
            ConcurrentHashMap<String, Optional<String>> predicateJsonCache
    ) {}

    private static final MethodHandle MH_PLAIN_TRAMPOLINE;
    private static final MethodHandle MH_MACRO_TRAMPOLINE;
    private static final MethodHandle MH_TAG_DISPATCH;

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
        } catch (ReflectiveOperationException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    private static volatile ServerJitManager ACTIVE_INSTANCE;

    /** Prevents re-entering JIT interception when JIT explicitly delegates an uncompiled callee to Vanilla. */
    private static final ThreadLocal<Boolean> BYPASS_INTERCEPT = ThreadLocal.withInitial(() -> Boolean.FALSE);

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

    public static void remove(MinecraftServer server) {
        shutdown(server);
    }

    public static void shutdown(MinecraftServer server) {
        synchronized (ServerJitManager.class) {
            ServerJitManager inst = ACTIVE_INSTANCE;
            if (inst != null && (server == null || inst.server == server)) {
                inst.invalidateAll();
                ACTIVE_INSTANCE = null;
            }
            FunctionSourceCapture.clear();
            Mc1201RuntimeOps.clearCaches();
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
                    null, new ConcurrentHashMap<>());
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

    private ServerJitManager(MinecraftServer server) {
        this.server = server;
    }

    public MinecraftServer server() { return server; }
    public ServerFunctionLibrary library() { return activeGeneration.library(); }
    public boolean isEnabled() { return enabled; }
    public void setEnabled(boolean enabled) { this.enabled = enabled; }
    public int reloadCount() { return reloadCount.get(); }
    public int compiledCount() { return compiledCount.get(); }
    public int compileFailures() { return compileFailures.get(); }
    public int pendingAsyncCompiles() { return pendingAsyncCompiles.get(); }
    public long totalCompileNanos() { return totalCompileNanos.get(); }
    public long totalEntryInvocations() { return totalEntryInvocations.get(); }
    public long jitEntryInvocations() { return jitEntryInvocations.get(); }
    public long tier0VanillaInvocations() { return tier0VanillaInvocations.get(); }
    public long opaqueFallbackCount() { return opaqueFallbackCount.get(); }
    public void recordOpaqueFallback() { opaqueFallbackCount.incrementAndGet(); }

    public String statusSummary() {
        return String.format(Locale.ROOT,
                "MCF-JIT 1.20.1: %s | compiled=%d failed=%d pendingAsync=%d reloads=%d",
                enabled ? "ENABLED" : "DISABLED",
                compiledCount.get(), compileFailures.get(), pendingAsyncCompiles.get(), reloadCount.get());
    }

    public String statsSummary() {
        double compileMs = totalCompileNanos.get() / 1_000_000.0;
        return String.format(Locale.ROOT,
                "MCF-JIT stats: entries=%d jit=%d tier0=%d compiled=%d failed=%d compileMs=%.2f opaque=%d predSpiHits=%d predSelHits=%d",
                totalEntryInvocations.get(), jitEntryInvocations.get(), tier0VanillaInvocations.get(),
                compiledCount.get(), compileFailures.get(), compileMs, opaqueFallbackCount.get(),
                McfJitPredicateFastPathProvider.INSTANCE.fastPathHits(),
                PredicateRuntimeBridge.selectorCompiledHits());
    }

    public void onServerStarted() {
        if (activeGeneration.library() == null && server != null && server.getFunctions() != null) {
            ServerFunctionLibrary lib = ((AccessorServerFunctionManager) server.getFunctions()).mcfjit$getLibrary();
            if (lib != null) {
                onReload(lib);
            }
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
        Map<ResourceLocation, CommandFunction> loadedFns =
                newLibrary != null ? newLibrary.getFunctions() : Map.of();
        Map<ResourceLocation, List<String>> captured = FunctionSourceCapture.snapshot();
        Map<ResourceLocation, List<String>> snappedSources = new HashMap<>(loadedFns.size());
        for (ResourceLocation id : loadedFns.keySet()) {
            List<String> lines = captured.get(id);
            if (lines != null) {
                snappedSources.put(id, lines);
            }
        }
        FunctionSourceCapture.clear();

        SwitchPoint newSp = new SwitchPoint();
        LootDataManager lootData = server != null ? server.getLootData() : null;
        ServerGeneration newGen = new ServerGeneration(
                generationSeq.incrementAndGet(), newLibrary, newSp,
                Collections.unmodifiableMap(snappedSources),
                new ConcurrentHashMap<>(), lootData, new ConcurrentHashMap<>());

        SwitchPoint oldSp;
        synchronized (installLock) {
            oldSp = this.activeGeneration.switchPoint();
            this.activeGeneration = newGen;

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
            for (Map.Entry<ResourceId, MutableCallSite> e : tagCallSites.entrySet()) {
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
        Mc1201RuntimeOps.clearCaches();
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
                    generationSeq.incrementAndGet(), null, new SwitchPoint(), Map.of(),
                    new ConcurrentHashMap<>(), null, new ConcurrentHashMap<>());
            plainSlots.clear();
            macroSlots.clear();
            tagCallSites.clear();
        }
        SwitchPoint.invalidateAll(new SwitchPoint[]{oldSp});
        statePool.get().clear();
    }

    // ---- Entrypoint Interception (MixinServerFunctionManager) ----

    public EntryExecResult tryExecuteEntry(CommandFunction fn, CommandSourceStack source) {
        if (!enabled || fn == null || source == null || Boolean.TRUE.equals(BYPASS_INTERCEPT.get())) {
            return EntryExecResult.NOT_HANDLED;
        }
        totalEntryInvocations.incrementAndGet();

        ResourceId fnId = toResourceId(fn.getId());
        FunctionSlot slot = getOrCreateSlot(fnId, false);
        Tier cur = slot.tier.get();
        if (cur == Tier.FAILED_FALLBACK || cur == Tier.TIER_1_COMPILING) {
            tier0VanillaInvocations.incrementAndGet();
            return EntryExecResult.NOT_HANDLED;
        }

        long count = slot.invocations.incrementAndGet();
        if (cur == Tier.TIER_0_VANILLA) {
            if (count < T1_THRESHOLD) {
                tier0VanillaInvocations.incrementAndGet();
                return EntryExecResult.NOT_HANDLED;
            }
            if (!compileLazy(fnId)) {
                tier0VanillaInvocations.incrementAndGet();
                return EntryExecResult.NOT_HANDLED;
            }
        }

        HiddenClassLoader.LoadedClass loaded = slot.loadedClass;
        if (loaded == null) {
            tier0VanillaInvocations.incrementAndGet();
            return EntryExecResult.NOT_HANDLED;
        }

        jitEntryInvocations.incrementAndGet();

        ServerLevel level = source.getLevel();
        Entity executor = source.getEntity();
        Vec3 pos = source.getPosition();
        Vec2 rot = source.getRotation();
        int ctxFlags = source.getAnchor() == EntityAnchorArgument.Anchor.EYES
                ? AnchorKind.EYES.flagBit()
                : AnchorKind.FEET.flagBit();
        String dim = level.dimension().location().toString();

        JitExecState state = borrowState(level);
        int startQuota = state.remainingQuota;
        try {
            if (state.remainingQuota <= 0) {
                return new EntryExecResult(true, 0);
            }
            loaded.entryHandle().invoke(state, level, executor, pos.x, pos.y, pos.z, rot.y, rot.x, ctxFlags, dim);
            if (state.hasReturned) {
                IntConsumer rvc = source.getReturnValueConsumer();
                if (rvc != null) {
                    rvc.accept(state.returnValue);
                }
            }
            int executed = Math.max(0, startQuota - state.remainingQuota);
            return new EntryExecResult(true, executed);
        } catch (Throwable t) {
            LOGGER.error("JIT execution error in {}, permanently falling back to Vanilla for future calls", slot.id, t);
            invalidateFailedSlot(slot);
            // Mid-execution failure: NEVER re-run in Vanilla (partial side effects already occurred!)
            int executed = Math.max(0, startQuota - state.remainingQuota);
            return new EntryExecResult(true, executed);
        } finally {
            releaseState(state);
        }
    }

    void invalidateFailedSlot(FunctionSlot slot) {
        synchronized (installLock) {
            slot.tier.set(Tier.FAILED_FALLBACK);
            slot.loadedClass = null;
            MethodHandle tramp = boundPlainTrampoline(slot.id);
            SwitchPoint sp = this.activeGeneration.switchPoint();
            slot.callSite.setTarget(sp.guardWithTest(tramp, tramp));
            MutableCallSite.syncAll(new MutableCallSite[]{slot.callSite});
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
            if (lib.getFunction(toResourceLocation(d.target())).isEmpty()) return false;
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
            FunctionSlot slot = new FunctionSlot(key, mt);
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

    // ---- Lazy Compilation ----

    private boolean compileLazy(ResourceId fnId) {
        ServerGeneration gen = this.activeGeneration;
        FunctionSlot slot = getOrCreateSlot(fnId, false);
        Tier cur = slot.tier.get();
        if (cur == Tier.TIER_1_COMPILED && slot.loadedClass != null) {
            return true;
        }
        if (cur == Tier.FAILED_FALLBACK || cur == Tier.TIER_1_COMPILING) {
            return false;
        }

        IrFunction rawRoot = gen.rawIrCache().get(fnId);
        List<String> lines = null;
        if (rawRoot == null) {
            lines = gen.rawSources().get(toResourceLocation(fnId));
            if (lines == null) {
                slot.tier.compareAndSet(Tier.TIER_0_VANILLA, Tier.FAILED_FALLBACK);
                return false;
            }
        }

        Map<String, ObjectiveKind> objKinds = snapshotObjectiveKinds();

        if (rawRoot == null) {
            if (lines.size() > asyncCompileOpThreshold && !closed) {
                submitAsyncCompile(slot, fnId, null, gen, objKinds);
                return false;
            }
            rawRoot = getOrParseRawIr(gen, fnId, objKinds);
        }
        if (rawRoot == null || rawRoot.kind() != FunctionKind.PLAIN) {
            slot.tier.compareAndSet(Tier.TIER_0_VANILLA, Tier.FAILED_FALLBACK);
            return false;
        }
        if (rawRoot.totalOpCount() > asyncCompileOpThreshold && !closed) {
            submitAsyncCompile(slot, fnId, rawRoot, gen, objKinds);
            return false;
        }

        if (!slot.tier.compareAndSet(Tier.TIER_0_VANILLA, Tier.TIER_1_COMPILING)) {
            return slot.tier.get() == Tier.TIER_1_COMPILED && slot.loadedClass != null;
        }
        return compileAndInstall(slot, fnId, rawRoot, gen, objKinds, false);
    }

    private void submitAsyncCompile(
            FunctionSlot slot,
            ResourceId fnId,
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
                    compileAndInstall(slot, fnId, preParsedRoot, gen, objKinds, true);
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
            if (rawRoot == null || rawRoot.kind() != FunctionKind.PLAIN) {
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
                MethodHandle fallback = boundPlainTrampoline(fnId);
                MethodHandle guarded = gen.switchPoint().guardWithTest(loaded.entryHandle(), fallback);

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
        List<String> lines = gen.rawSources().get(toResourceLocation(fnId));
        if (lines == null) return null;
        String joined = String.join("\n", lines);
        Function<String, String> predResolver = gen.lootData() != null
                ? idStr -> resolvePredicateJson(gen, idStr)
                : null;
        IrFunction parsed = new McFunctionParser().parseFunction(fnId, joined, objKinds, null, predResolver);
        gen.rawIrCache().put(fnId, parsed);
        return parsed;
    }

    // ---- Predicate JSON Resolution (MC 1.20.1 LootDataManager + Deserializers) ----

    public String resolvePredicateJson(String idStr) {
        return resolvePredicateJson(this.activeGeneration, idStr);
    }

    private static String resolvePredicateJson(ServerGeneration gen, String idStr) {
        if (gen == null || idStr == null || gen.lootData() == null) {
            return null;
        }
        Optional<String> cached = gen.predicateJsonCache().get(idStr);
        if (cached != null) return cached.orElse(null);
        Optional<String> encoded = gen.predicateJsonCache().computeIfAbsent(idStr, keyStr -> {
            try {
                ResourceId rid = ResourceId.parse(keyStr);
                ResourceLocation mcId = ResourceLocation.tryBuild(rid.namespace(), rid.path());
                if (mcId == null) return Optional.empty();
                LootItemCondition cond = gen.lootData().getElement(LootDataType.PREDICATE, mcId);
                if (cond == null) return Optional.empty();
                return Optional.ofNullable(conditionGson().toJson(cond));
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
        for (Map.Entry<String, ObjectiveKind> e : objKinds.entrySet()) {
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
                    List<String> depLines = gen.rawSources().get(toResourceLocation(dep));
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
                Callee target = call.target();
                if (target instanceof Callee.Direct d) direct.add(d.target());
                else if (target instanceof Callee.ParamMacro pm) direct.add(pm.target());
                else if (target instanceof Callee.DynamicMacro dm) direct.add(dm.target());
                else if (target instanceof Callee.Tag t) tags.add(t.tagId());
                else if (target instanceof Callee.TagMacro tm) tags.add(tm.tagId());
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
        Collection<CommandFunction> fns = lib.getTag(toResourceLocation(tagId));
        if (fns.isEmpty()) return List.of();
        List<ResourceId> ids = new ArrayList<>(fns.size());
        for (CommandFunction f : fns) {
            ids.add(toResourceId(f.getId()));
        }
        return ids;
    }

    private Map<String, ObjectiveKind> snapshotObjectiveKinds() {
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
            if (compileLazy(fnId)) {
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
        runVanillaSubFunction(fnId, state, level, exec, x, y, z, yaw, pitch, ctxFlags, dim);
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
    ) {
        // MC 1.20.1 has no $ function macros; fall back cleanly to plain Vanilla sub-function execution.
        runVanillaSubFunction(fnId, state, level, exec, x, y, z, yaw, pitch, ctxFlags, dim);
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
            String dim
    ) {
        ServerFunctionLibrary lib = this.activeGeneration.library();
        if (lib == null || state.remainingQuota <= 0) return;
        Optional<CommandFunction> opt = lib.getFunction(toResourceLocation(fnId));
        if (opt.isEmpty()) return;

        CommandSourceStack css = Mc1201RuntimeOps.materializeSource(
                level, exec, x, y, z, yaw, pitch, ctxFlags, dim,
                null,
                val -> {
                    state.hasReturned = true;
                    state.returnSuccess = true;
                    state.returnValue = val;
                });

        Boolean prevBypass = BYPASS_INTERCEPT.get();
        BYPASS_INTERCEPT.set(Boolean.TRUE);
        try {
            int executed = server.getFunctions().execute(opt.get(), css);
            state.remainingQuota = Math.max(0, state.remainingQuota - executed);
        } catch (Throwable t) {
            LOGGER.warn("Vanilla fallback execution failed for {}: {}", fnId, t.toString());
        } finally {
            BYPASS_INTERCEPT.set(prevBypass);
            state.invalidateBlockCache();
            state.invalidateCssCache();
        }
    }

    // ---- State Pool ----

    JitExecState borrowState(ServerLevel level) {
        ArrayDeque<JitExecState> pool = statePool.get();
        ArrayDeque<JitExecState> stack = activeStack.get();
        JitExecState state = pool.isEmpty() ? new JitExecState() : pool.pop();
        JitExecState parent = stack.peek();
        int quota;
        if (parent != null) {
            quota = Math.max(0, parent.remainingQuota);
        } else if (level != null) {
            quota = level.getGameRules().getInt(GameRules.RULE_MAX_COMMAND_CHAIN_LENGTH);
        } else {
            quota = 65536;
        }
        state.reset(quota, 65536, false);
        state.runtimeHost = this;
        stack.push(state);
        return state;
    }

    void releaseState(JitExecState state) {
        ArrayDeque<JitExecState> stack = activeStack.get();
        if (!stack.isEmpty() && stack.peek() == state) {
            stack.pop();
        }
        JitExecState parent = stack.peek();
        if (parent != null) {
            parent.remainingQuota = Math.min(parent.remainingQuota, Math.max(0, state.remainingQuota));
            parent.invalidateBlockCache();
        }
        state.matExecutor = null;
        state.matLevel = null;
        state.runtimeHost = null;
        state.invalidateBlockCache();
        state.invalidateCssCache();
        ArrayDeque<JitExecState> pool = statePool.get();
        if (pool.size() < 16) {
            pool.push(state);
        }
    }

    public static ResourceId toResourceId(ResourceLocation id) {
        return new ResourceId(id.getNamespace(), id.getPath());
    }

    public static ResourceLocation toResourceLocation(ResourceId id) {
        return new ResourceLocation(id.namespace(), id.path());
    }
}
