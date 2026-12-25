package com.mcfjit.jit.codegen;

import com.mcfjit.ir.analysis.ContextLivenessAnalysis;
import com.mcfjit.ir.analysis.EffectAnalyzer;
import com.mcfjit.ir.analysis.SelectorAliasAnalysis;
import com.mcfjit.ir.interp.MockEntity;
import com.mcfjit.ir.interp.MockWorld;
import com.mcfjit.ir.interp.VanillaReferenceInterpreter;
import com.mcfjit.ir.lower.SemanticToCfgLowerer;
import com.mcfjit.ir.model.*;
import com.mcfjit.ir.pass.IrPassPipeline;
import com.mcfjit.jit.abi.CompiledPlainEntry;
import com.mcfjit.jit.abi.JitExecState;
import com.mcfjit.jit.abi.MockRuntimeOps;
import com.mcfjit.jit.abi.PlainCallSlot;
import com.mcfjit.jit.abi.RuntimeAbiSpec;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.invoke.MutableCallSite;
import java.lang.invoke.SwitchPoint;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Tiered JVM Bytecode JIT Engine for {@code .mcfunction} datapacks:
 * <ul>
 *   <li><b>Tier-0</b>: Interpreted counting trampoline promoting hot functions lazily at {@code tier1Threshold}</li>
 *   <li><b>Tier-1</b>: Optimized Layer-1 IR &rarr; Layer-2 CFG &rarr; OW2 ASM bytecode loaded as an unloadable
 *       Java 21 HiddenClass via {@code defineHiddenClassWithClassData(..., false)}. Mega-functions
 *       ({@code opCount > asyncCompileOpThreshold}) compile asynchronously on a dedicated low-priority daemon
 *       thread ({@code mcf-jit-compiler}) while callers continue executing Tier-0 with zero hitch!</li>
 *   <li><b>Tier-2</b>: Atomic callsite specialization hot-swapped via {@link MutableCallSite#setTarget}
 *       + {@link MutableCallSite#syncAll} without recompiling callers</li>
 *   <li><b>/reload</b>: Instantaneous invalidation of all linked callsites via {@link SwitchPoint#invalidateAll},
 *       safe discarding of stale in-flight background compilations via generation stamps,
 *       and release of strong hidden-class references for GC unloading</li>
 * </ul>
 */
public final class TieredJitEngine implements CallSiteResolver, AutoCloseable {

    /** Functions with recursive IR op count strictly greater than this threshold compile asynchronously on Tier-1 promotion. */
    public static final int DEFAULT_ASYNC_COMPILE_OP_THRESHOLD = 200;

    public enum Tier {
        TIER_0_INTERPRETED,
        TIER_1_COMPILING,
        TIER_1_COMPILED,
        TIER_2_SPECIALIZED
    }

    public static final class FunctionSlot {
        final ResourceId id;
        final boolean isMacro;
        final MutableCallSite callSite;
        final PlainCallSlot plainCallSlot;
        final AtomicInteger invocations = new AtomicInteger(0);
        final AtomicReference<Tier> tier = new AtomicReference<>(Tier.TIER_0_INTERPRETED);
        volatile long failedGeneration = -1L;
        volatile long compilingGeneration = -1L;
        volatile McfBytecodeCompiler.CompiledArtifact artifact;
        volatile HiddenClassLoader.LoadedClass loadedClass;

        FunctionSlot(ResourceId id, boolean isMacro, MethodType type, CompiledPlainEntry plainSlowPath) {
            this.id = id;
            this.isMacro = isMacro;
            this.callSite = new MutableCallSite(type);
            this.plainCallSlot = (!isMacro && plainSlowPath != null) ? new PlainCallSlot(plainSlowPath) : null;
        }

        public Tier tier() { return tier.get(); }
        public int invocations() { return invocations.get(); }
        public McfBytecodeCompiler.CompiledArtifact artifact() { return artifact; }
        public HiddenClassLoader.LoadedClass loadedClass() { return loadedClass; }
        public MutableCallSite callSite() { return callSite; }
        public PlainCallSlot plainCallSlot() { return plainCallSlot; }
    }

    /** Immutable generation snapshot shared lock-free with the background compiler thread. */
    private record PackGeneration(
            long generationId,
            IrPack rawPack,
            IrPack optimizedPack,
            EffectAnalyzer effectAnalyzer,
            ContextLivenessAnalysis livenessAnalysis,
            SelectorAliasAnalysis.SnapshotAnalysis snapshotAnalysis,
            SwitchPoint switchPoint
    ) {}

    private static final MethodHandle MH_PLAIN_TRAMPOLINE;
    private static final MethodHandle MH_MACRO_TRAMPOLINE;
    private static final MethodHandle MH_TAG_DISPATCH;

    static {
        try {
            MethodHandles.Lookup l = MethodHandles.lookup();
            MH_PLAIN_TRAMPOLINE = l.findVirtual(TieredJitEngine.class, "plainTrampoline",
                    MethodType.methodType(void.class, ResourceId.class,
                            JitExecState.class, Object.class, Object.class,
                            double.class, double.class, double.class,
                            float.class, float.class, int.class));
            MH_MACRO_TRAMPOLINE = l.findVirtual(TieredJitEngine.class, "macroTrampoline",
                    MethodType.methodType(void.class, ResourceId.class,
                            JitExecState.class, Object.class, Object.class,
                            double.class, double.class, double.class,
                            float.class, float.class, int.class, Object[].class));
            MH_TAG_DISPATCH = l.findVirtual(TieredJitEngine.class, "tagDispatch",
                    MethodType.methodType(void.class, ResourceId.class,
                            JitExecState.class, Object.class, Object.class,
                            double.class, double.class, double.class,
                            float.class, float.class, int.class));
        } catch (ReflectiveOperationException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    private final RuntimeAbiSpec abi;
    private final IrPassPipeline pipeline;
    private final SemanticToCfgLowerer lowerer;
    private final McfBytecodeCompiler compiler;
    private final int tier1Threshold;
    private final boolean verifyBytecodeOnCompile;
    private volatile int asyncCompileOpThreshold;

    private final Object installLock = new Object();
    private final Object executorLock = new Object();
    private final Object pendingMonitor = new Object();
    private final BlockingQueue<Runnable> compileQueue = new LinkedBlockingQueue<>();
    private final AtomicLong generationSeq = new AtomicLong(0);
    private volatile PackGeneration activeGeneration;
    private volatile ExecutorService compilerExecutor;
    private volatile boolean closed = false;
    private volatile Runnable asyncCompileTestHook;
    private volatile Runnable syncCompileTestHook;
    private volatile Runnable beforeAsyncSubmitTestHook;

    private final AtomicInteger reloadCount = new AtomicInteger(0);
    private final AtomicInteger tier2HotSwapCount = new AtomicInteger(0);
    private final AtomicInteger pendingAsyncCompiles = new AtomicInteger(0);
    private final AtomicLong asyncCompilesCompleted = new AtomicLong(0);
    private final AtomicLong asyncCompilesDiscarded = new AtomicLong(0);

    private final Map<ResourceId, FunctionSlot> plainSlots = new ConcurrentHashMap<>();
    private final Map<ResourceId, FunctionSlot> macroSlots = new ConcurrentHashMap<>();
    private final Map<ResourceId, MutableCallSite> tagCallSites = new ConcurrentHashMap<>();

    public TieredJitEngine(IrPack pack) {
        this(pack, MockRuntimeOps.abiSpec(), IrPassPipeline.allEnabled(), true,
                McfBytecodeCompiler.DEFAULT_SPLIT_BUDGET_BYTES, 1, false, DEFAULT_ASYNC_COMPILE_OP_THRESHOLD);
    }

    public TieredJitEngine(
            IrPack pack,
            RuntimeAbiSpec abi,
            IrPassPipeline pipeline,
            boolean enableSlotPromotion,
            int splitBudgetBytes,
            int tier1Threshold,
            boolean verifyBytecodeOnCompile
    ) {
        this(pack, abi, pipeline, enableSlotPromotion, splitBudgetBytes, tier1Threshold,
                verifyBytecodeOnCompile, DEFAULT_ASYNC_COMPILE_OP_THRESHOLD);
    }

    public TieredJitEngine(
            IrPack pack,
            RuntimeAbiSpec abi,
            IrPassPipeline pipeline,
            boolean enableSlotPromotion,
            int splitBudgetBytes,
            int tier1Threshold,
            boolean verifyBytecodeOnCompile,
            int asyncCompileOpThreshold
    ) {
        this(pack, abi, pipeline, enableSlotPromotion, splitBudgetBytes, tier1Threshold,
                verifyBytecodeOnCompile, asyncCompileOpThreshold, false);
    }

    public TieredJitEngine(
            IrPack pack,
            RuntimeAbiSpec abi,
            IrPassPipeline pipeline,
            boolean enableSlotPromotion,
            int splitBudgetBytes,
            int tier1Threshold,
            boolean verifyBytecodeOnCompile,
            int asyncCompileOpThreshold,
            boolean strictQuota
    ) {
        this(pack, abi, pipeline, enableSlotPromotion, splitBudgetBytes, tier1Threshold,
                verifyBytecodeOnCompile, asyncCompileOpThreshold, strictQuota, false);
    }

    public TieredJitEngine(
            IrPack pack,
            RuntimeAbiSpec abi,
            IrPassPipeline pipeline,
            boolean enableSlotPromotion,
            int splitBudgetBytes,
            int tier1Threshold,
            boolean verifyBytecodeOnCompile,
            int asyncCompileOpThreshold,
            boolean strictQuota,
            boolean enableLayer2Opt
    ) {
        this.abi = Objects.requireNonNull(abi, "abi");
        Objects.requireNonNull(pipeline, "pipeline");
        this.pipeline = strictQuota ? pipeline.withStrictQuota(true) : pipeline;
        this.lowerer = new SemanticToCfgLowerer(
                enableSlotPromotion, pipeline.options().snapshotElimination(), enableLayer2Opt, strictQuota);
        this.compiler = new McfBytecodeCompiler(abi, splitBudgetBytes);
        this.tier1Threshold = Math.max(1, tier1Threshold);
        this.verifyBytecodeOnCompile = verifyBytecodeOnCompile;
        this.asyncCompileOpThreshold = Math.max(0, asyncCompileOpThreshold);
        PreparedGeneration prepared = prepareGeneration(pack);
        synchronized (installLock) {
            this.activeGeneration = new PackGeneration(
                    generationSeq.incrementAndGet(),
                    prepared.raw(), prepared.opt(), prepared.effects(),
                    prepared.liveness(), prepared.snapshots(), new SwitchPoint());
        }
    }

    private record PreparedGeneration(
            IrPack raw,
            IrPack opt,
            EffectAnalyzer effects,
            ContextLivenessAnalysis liveness,
            SelectorAliasAnalysis.SnapshotAnalysis snapshots
    ) {}

    private PreparedGeneration prepareGeneration(IrPack pack) {
        IrPack raw = Objects.requireNonNull(pack, "pack");
        IrPack opt = pipeline.run(raw);
        EffectAnalyzer effects = new EffectAnalyzer(opt);
        ContextLivenessAnalysis liveness = new ContextLivenessAnalysis(opt, effects);
        SelectorAliasAnalysis.SnapshotAnalysis snapshots = SelectorAliasAnalysis.analyzeSnapshots(opt, effects);
        return new PreparedGeneration(raw, opt, effects, liveness, snapshots);
    }

    public IrPack rawPack() { return activeGeneration.rawPack(); }
    public IrPack currentPack() { return activeGeneration.optimizedPack(); }
    public SwitchPoint currentSwitchPoint() { return activeGeneration.switchPoint(); }
    public long reloadGeneration() { return activeGeneration.generationId(); }
    public int reloadCount() { return reloadCount.get(); }
    public int tier2HotSwapCount() { return tier2HotSwapCount.get(); }
    public int asyncCompileOpThreshold() { return asyncCompileOpThreshold; }
    public void setAsyncCompileOpThreshold(int threshold) { this.asyncCompileOpThreshold = Math.max(0, threshold); }
    public int pendingAsyncCompiles() { return pendingAsyncCompiles.get(); }
    public long asyncCompilesCompleted() { return asyncCompilesCompleted.get(); }
    public long asyncCompilesDiscarded() { return asyncCompilesDiscarded.get(); }
    public boolean isClosed() { return closed; }
    public RuntimeAbiSpec abi() { return abi; }
    public SelectorAliasAnalysis.SnapshotAnalysis snapshotAnalysis() { return activeGeneration.snapshotAnalysis(); }

    /** Package-private test hook invoked on the background compiler thread immediately before installation. */
    void setAsyncCompileTestHook(Runnable hook) {
        this.asyncCompileTestHook = hook;
    }

    /** Package-private test hook invoked on synchronous compilation immediately before installation. */
    void setSyncCompileTestHook(Runnable hook) {
        this.syncCompileTestHook = hook;
    }

    /** Package-private test hook invoked immediately before submitAsyncCompile acquires installLock. */
    void setBeforeAsyncSubmitTestHook(Runnable hook) {
        this.beforeAsyncSubmitTestHook = hook;
    }

    public int plainSlotCount() { return plainSlots.size(); }
    public int macroSlotCount() { return macroSlots.size(); }
    public int tagCallSiteCount() { return tagCallSites.size(); }

    /**
     * Waits until all in-flight and queued background async compilations finish (or {@code timeoutMillis} elapses).
     *
     * @return {@code true} if {@link #pendingAsyncCompiles()} reached {@code 0} before the timeout.
     */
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

    /**
     * Awaits termination of the background compiler executor after {@link #close()}.
     * Returns {@code true} immediately if the background executor was never started.
     */
    public boolean awaitExecutorTermination(long timeoutMillis) throws InterruptedException {
        ExecutorService exec = this.compilerExecutor;
        if (exec == null) return true;
        return exec.awaitTermination(Math.max(0L, timeoutMillis), TimeUnit.MILLISECONDS);
    }

    @Override
    public void close() {
        ExecutorService exec;
        synchronized (executorLock) {
            if (closed) return;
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
    }

    private static final class QueuedCompileTask implements Runnable {
        final long generationId;
        final Runnable body;

        QueuedCompileTask(long generationId, Runnable body) {
            this.generationId = generationId;
            this.body = body;
        }

        @Override
        public void run() {
            body.run();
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
                exec = new ThreadPoolExecutor(
                        1, 1, 0L, TimeUnit.MILLISECONDS,
                        compileQueue,
                        r -> {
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

    private void drainStaleQueuedCompiles(long activeGenerationId) {
        List<Runnable> drained = new ArrayList<>();
        compileQueue.drainTo(drained);
        for (Runnable r : drained) {
            if (r instanceof QueuedCompileTask task && task.generationId != activeGenerationId) {
                asyncCompilesDiscarded.incrementAndGet();
                finishPendingAsync();
            } else if (!compileQueue.offer(r)) {
                asyncCompilesDiscarded.incrementAndGet();
                finishPendingAsync();
            }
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

    public Tier tierOf(ResourceId id) {
        IrFunction fn = activeGeneration.optimizedPack().function(id);
        boolean isMacro = fn != null && fn.kind() == FunctionKind.STRUCTURED_MACRO;
        FunctionSlot slot = (isMacro ? macroSlots : plainSlots).get(id);
        return slot == null ? Tier.TIER_0_INTERPRETED : slot.tier();
    }

    public int invocationCount(ResourceId id) {
        IrFunction fn = activeGeneration.optimizedPack().function(id);
        boolean isMacro = fn != null && fn.kind() == FunctionKind.STRUCTURED_MACRO;
        FunctionSlot slot = (isMacro ? macroSlots : plainSlots).get(id);
        return slot == null ? 0 : slot.invocations();
    }

    public McfBytecodeCompiler.CompiledArtifact compiledArtifact(ResourceId id) {
        FunctionSlot slot = plainSlots.get(id);
        if (slot != null && slot.artifact != null) return slot.artifact;
        slot = macroSlots.get(id);
        return slot != null ? slot.artifact : null;
    }

    public HiddenClassLoader.LoadedClass loadedClass(ResourceId id) {
        FunctionSlot slot = plainSlots.get(id);
        if (slot != null && slot.loadedClass != null) return slot.loadedClass;
        slot = macroSlots.get(id);
        return slot != null ? slot.loadedClass : null;
    }

    // ---- CallSiteResolver (used by McfBytecodeCompiler for PlainCallSlot / INVOKEDYNAMIC) ----

    @Override
    public boolean supportsPlainCallSlots() {
        return true;
    }

    @Override
    public PlainCallSlot resolvePlainCallSlot(ResourceId target) {
        return getOrCreateSlot(target, false).plainCallSlot;
    }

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
        MutableCallSite existing = tagCallSites.get(tagId);
        if (existing != null) return existing;
        synchronized (installLock) {
            existing = tagCallSites.get(tagId);
            if (existing != null) return existing;
            MutableCallSite mcs = new MutableCallSite(abi.plainMethodType());
            MethodHandle dispatch = boundTagHandle(tagId);
            mcs.setTarget(activeGeneration.switchPoint().guardWithTest(dispatch, dispatch));
            tagCallSites.put(tagId, mcs);
            return mcs;
        }
    }

    private FunctionSlot getOrCreateSlot(ResourceId id, boolean isMacro) {
        Map<ResourceId, FunctionSlot> map = isMacro ? macroSlots : plainSlots;
        FunctionSlot existing = map.get(id);
        if (existing != null) return existing;
        synchronized (installLock) {
            existing = map.get(id);
            if (existing != null) return existing;
            MethodType mt = isMacro ? abi.macroMethodType() : abi.plainMethodType();
            FunctionSlot slot = new FunctionSlot(id, isMacro, mt, isMacro ? null :
                    (st, l, e, x, y, z, yaw, pitch, fl) -> plainTrampoline(id, st, l, e, x, y, z, yaw, pitch, fl));
            MethodHandle tramp = isMacro ? boundMacroTrampoline(id) : boundPlainTrampoline(id);
            slot.callSite.setTarget(activeGeneration.switchPoint().guardWithTest(tramp, tramp));
            map.put(id, slot);
            return slot;
        }
    }

    private MethodHandle boundPlainTrampoline(ResourceId id) {
        return MH_PLAIN_TRAMPOLINE.bindTo(this).bindTo(id).asType(abi.plainMethodType());
    }

    private MethodHandle boundMacroTrampoline(ResourceId id) {
        return MH_MACRO_TRAMPOLINE.bindTo(this).bindTo(id).asType(abi.macroMethodType());
    }

    private MethodHandle boundTagHandle(ResourceId tagId) {
        return MH_TAG_DISPATCH.bindTo(this).bindTo(tagId).asType(abi.plainMethodType());
    }

    // ---- Compilation (Tier-1 & Tier-2 Hot-Swap) ----

    /**
     * Eagerly and synchronously compiles {@code fnId} to Tier-1 bytecode and installs it on its
     * {@link MutableCallSite} guarded by the active {@link SwitchPoint}.
     */
    public HiddenClassLoader.LoadedClass compileNow(ResourceId fnId) {
        for (int attempt = 0; attempt < 8; attempt++) {
            PackGeneration gen = this.activeGeneration;
            IrFunction fn = gen.optimizedPack().function(fnId);
            if (fn == null) {
                throw new IllegalArgumentException("Unknown function: " + fnId);
            }
            if (fn.kind() == FunctionKind.DYNAMIC_MACRO) {
                throw new IllegalArgumentException("Cannot AOT-compile DYNAMIC_MACRO directly: " + fnId);
            }
            boolean isMacro = fn.kind() == FunctionKind.STRUCTURED_MACRO;
            FunctionSlot slot = getOrCreateSlot(fnId, isMacro);
            synchronized (installLock) {
                if (this.activeGeneration.generationId() != gen.generationId()) {
                    continue;
                }
                Tier cur = slot.tier.get();
                HiddenClassLoader.LoadedClass existing = slot.loadedClass;
                if (existing != null && (cur == Tier.TIER_1_COMPILED || cur == Tier.TIER_2_SPECIALIZED)) {
                    return existing;
                }
            }
            HiddenClassLoader.LoadedClass installed = compileAndInstall(slot, fn, gen, Tier.TIER_1_COMPILED, false);
            if (installed != null) {
                return installed;
            }
        }
        throw new IllegalStateException("Concurrent reload prevented compilation of " + fnId);
    }

    /**
     * Tier-2 specialization: compiles {@code specializedFn} into a fresh HiddenClass and atomically
     * hot-swaps the existing {@link MutableCallSite} via {@link MutableCallSite#setTarget} +
     * {@link MutableCallSite#syncAll}. Already-compiled callers immediately jump to the Tier-2
     * implementation without recompilation!
     */
    public HiddenClassLoader.LoadedClass hotSwapTier2(ResourceId fnId, IrFunction specializedFn) {
        PackGeneration gen = this.activeGeneration;
        boolean isMacro = specializedFn.kind() == FunctionKind.STRUCTURED_MACRO;
        FunctionSlot slot = getOrCreateSlot(fnId, isMacro);
        // Run passes on specializedFn in context of current generation's pack
        IrPack tempPack = gen.optimizedPack().toBuilder().addFunction(specializedFn).build();
        IrPack optTemp = pipeline.run(tempPack);
        IrFunction optFn = optTemp.function(fnId);
        EffectAnalyzer tempEffects = new EffectAnalyzer(optTemp);
        ContextLivenessAnalysis tempLiveness = new ContextLivenessAnalysis(optTemp, tempEffects);
        SelectorAliasAnalysis.SnapshotAnalysis tempSnapshots = SelectorAliasAnalysis.analyzeFunctionSnapshots(optFn, tempEffects);
        PackGeneration tempGen = new PackGeneration(
                gen.generationId(), gen.rawPack(), optTemp, tempEffects, tempLiveness, tempSnapshots, gen.switchPoint());
        HiddenClassLoader.LoadedClass loaded = compileAndInstall(slot, optFn, tempGen, Tier.TIER_2_SPECIALIZED, false);
        if (loaded != null) {
            tier2HotSwapCount.incrementAndGet();
        }
        return loaded;
    }

    private HiddenClassLoader.LoadedClass compileAndInstall(
            FunctionSlot slot,
            IrFunction fn,
            PackGeneration gen,
            Tier targetTier,
            boolean isAsync
    ) {
        McfBytecodeCompiler.CompiledArtifact artifact = compiler.compileFunction(
                fn, gen.optimizedPack(), lowerer, gen.effectAnalyzer(), gen.livenessAnalysis(), gen.snapshotAnalysis(), this);
        if (verifyBytecodeOnCompile) {
            HiddenClassLoader.verifyBytecode(artifact.bytecode());
        }
        if (activeGeneration.generationId() != gen.generationId() || (isAsync && closed)) {
            if (isAsync) asyncCompilesDiscarded.incrementAndGet();
            return null;
        }
        MethodType mt = artifact.isMacro() ? abi.macroMethodType() : abi.plainMethodType();
        HiddenClassLoader.LoadedClass loaded = HiddenClassLoader.defineHidden(
                artifact.bytecode(), artifact.constPool(), artifact.entryMethodName(), mt);

        if (isAsync) {
            Runnable hook = this.asyncCompileTestHook;
            if (hook != null) hook.run();
        } else {
            Runnable hook = this.syncCompileTestHook;
            if (hook != null) hook.run();
        }

        Map<ResourceId, FunctionSlot> map = slot.isMacro ? macroSlots : plainSlots;
        synchronized (installLock) {
            if (activeGeneration.generationId() != gen.generationId()
                    || (isAsync && closed)
                    || map.get(slot.id) != slot) {
                if (isAsync) asyncCompilesDiscarded.incrementAndGet();
                return null;
            }
            Tier cur = slot.tier.get();
            // Enforce strict tier precedence: TIER_1_COMPILED can NEVER overwrite TIER_2_SPECIALIZED
            // (and never clobber an already-installed TIER_1_COMPILED for the same generation).
            if (targetTier == Tier.TIER_1_COMPILED
                    && (cur == Tier.TIER_2_SPECIALIZED
                        || (cur == Tier.TIER_1_COMPILED && slot.loadedClass != null))) {
                return slot.loadedClass;
            }
            MethodHandle fallback = artifact.isMacro() ? boundMacroTrampoline(fn.id()) : boundPlainTrampoline(fn.id());
            MethodHandle guarded = gen.switchPoint().guardWithTest(loaded.entryHandle(), fallback);
            slot.artifact = artifact;
            slot.loadedClass = loaded;
            slot.tier.set(targetTier);
            if (!artifact.isMacro() && slot.plainCallSlot != null) {
                slot.plainCallSlot.activeEntry = loaded.plainEntry();
            }
            slot.callSite.setTarget(guarded);
            MutableCallSite.syncAll(new MutableCallSite[]{slot.callSite});
            if (isAsync) asyncCompilesCompleted.incrementAndGet();
        }
        return loaded;
    }

    private void submitAsyncCompile(FunctionSlot slot, IrFunction fn, PackGeneration submittedGen) {
        Runnable hook = this.beforeAsyncSubmitTestHook;
        if (hook != null) hook.run();
        if (closed) return;
        Map<ResourceId, FunctionSlot> map = slot.isMacro ? macroSlots : plainSlots;
        synchronized (installLock) {
            if (closed || activeGeneration.generationId() != submittedGen.generationId()) {
                return;
            }
            if (map.get(slot.id) != slot || slot.failedGeneration == submittedGen.generationId()) {
                return;
            }
            if (!slot.tier.compareAndSet(Tier.TIER_0_INTERPRETED, Tier.TIER_1_COMPILING)) {
                return;
            }
            slot.compilingGeneration = submittedGen.generationId();
        }
        ExecutorService exec = getOrCreateCompilerExecutor();
        if (exec == null || closed) {
            synchronized (installLock) {
                if (activeGeneration.generationId() == submittedGen.generationId()
                        && slot.compilingGeneration == submittedGen.generationId()) {
                    slot.tier.compareAndSet(Tier.TIER_1_COMPILING, Tier.TIER_0_INTERPRETED);
                }
            }
            return;
        }
        pendingAsyncCompiles.incrementAndGet();
        try {
            exec.execute(new QueuedCompileTask(submittedGen.generationId(), () -> {
                try {
                    if (closed || activeGeneration.generationId() != submittedGen.generationId()) {
                        asyncCompilesDiscarded.incrementAndGet();
                        return;
                    }
                    compileAndInstall(slot, fn, submittedGen, Tier.TIER_1_COMPILED, true);
                } catch (VirtualMachineError vme) {
                    synchronized (installLock) {
                        if (!closed && activeGeneration.generationId() == submittedGen.generationId()
                                && slot.compilingGeneration == submittedGen.generationId()) {
                            slot.tier.compareAndSet(Tier.TIER_1_COMPILING, Tier.TIER_0_INTERPRETED);
                        }
                    }
                    throw vme;
                } catch (Throwable t) {
                    synchronized (installLock) {
                        if (!closed && activeGeneration.generationId() == submittedGen.generationId()
                                && slot.compilingGeneration == submittedGen.generationId()) {
                            slot.failedGeneration = submittedGen.generationId();
                            slot.tier.compareAndSet(Tier.TIER_1_COMPILING, Tier.TIER_0_INTERPRETED);
                        }
                    }
                } finally {
                    finishPendingAsync();
                }
            }));
        } catch (RejectedExecutionException rejected) {
            synchronized (installLock) {
                if (activeGeneration.generationId() == submittedGen.generationId()
                        && slot.compilingGeneration == submittedGen.generationId()) {
                    slot.tier.compareAndSet(Tier.TIER_1_COMPILING, Tier.TIER_0_INTERPRETED);
                }
            }
            finishPendingAsync();
        }
    }

    // ---- /reload Invalidation via SwitchPoint.invalidateAll ----

    /**
     * Atomically reloads the datapack:
     * <ol>
     *   <li>Replaces the active {@link SwitchPoint} and bumps {@code generationId} so any in-flight
     *       background compilation from the prior generation is discarded cleanly upon completion</li>
     *   <li>Releases all strong references to retired hidden classes (allowing clean JVM GC unloading)</li>
     *   <li>Re-targets all existing {@link MutableCallSite}s to the reloaded pack under the new {@link SwitchPoint}
     *       and retires obsolete map entries for functions/tags removed in the new pack</li>
     * </ol>
     */
    public void reload(IrPack newPack) {
        SwitchPoint newSp = new SwitchPoint();
        PreparedGeneration prepared = prepareGeneration(newPack);
        SwitchPoint oldSp;
        synchronized (installLock) {
            long newGenId = generationSeq.incrementAndGet();
            PackGeneration newGen = new PackGeneration(
                    newGenId, prepared.raw(), prepared.opt(), prepared.effects(),
                    prepared.liveness(), prepared.snapshots(), newSp);
            oldSp = this.activeGeneration.switchPoint();
            this.activeGeneration = newGen;
            reloadCount.incrementAndGet();

            IrPack newOpt = newGen.optimizedPack();
            List<MutableCallSite> toSync = new ArrayList<>();

            var plainIt = plainSlots.entrySet().iterator();
            while (plainIt.hasNext()) {
                var e = plainIt.next();
                FunctionSlot slot = e.getValue();
                slot.artifact = null;
                slot.loadedClass = null;
                if (slot.plainCallSlot != null) {
                    slot.plainCallSlot.activeEntry = null;
                }
                slot.failedGeneration = -1L;
                slot.compilingGeneration = -1L;
                slot.tier.set(Tier.TIER_0_INTERPRETED);
                slot.invocations.set(0);
                MethodHandle tramp = boundPlainTrampoline(slot.id);
                IrFunction nextFn = newOpt.function(e.getKey());
                if (nextFn == null || nextFn.kind() == FunctionKind.STRUCTURED_MACRO) {
                    slot.callSite.setTarget(tramp);
                    plainIt.remove();
                } else {
                    slot.callSite.setTarget(newSp.guardWithTest(tramp, tramp));
                }
                toSync.add(slot.callSite);
            }
            var macroIt = macroSlots.entrySet().iterator();
            while (macroIt.hasNext()) {
                var e = macroIt.next();
                FunctionSlot slot = e.getValue();
                slot.artifact = null;
                slot.loadedClass = null;
                if (slot.plainCallSlot != null) {
                    slot.plainCallSlot.activeEntry = null;
                }
                slot.failedGeneration = -1L;
                slot.compilingGeneration = -1L;
                slot.tier.set(Tier.TIER_0_INTERPRETED);
                slot.invocations.set(0);
                MethodHandle tramp = boundMacroTrampoline(slot.id);
                IrFunction nextFn = newOpt.function(e.getKey());
                if (nextFn == null || nextFn.kind() != FunctionKind.STRUCTURED_MACRO) {
                    slot.callSite.setTarget(tramp);
                    macroIt.remove();
                } else {
                    slot.callSite.setTarget(newSp.guardWithTest(tramp, tramp));
                }
                toSync.add(slot.callSite);
            }
            var tagIt = tagCallSites.entrySet().iterator();
            while (tagIt.hasNext()) {
                var e = tagIt.next();
                MethodHandle disp = boundTagHandle(e.getKey());
                if (!newOpt.functionTags().containsKey(e.getKey())) {
                    e.getValue().setTarget(disp);
                    tagIt.remove();
                } else {
                    e.getValue().setTarget(newSp.guardWithTest(disp, disp));
                }
                toSync.add(e.getValue());
            }

            if (!toSync.isEmpty()) {
                MutableCallSite.syncAll(toSync.toArray(new MutableCallSite[0]));
            }
            drainStaleQueuedCompiles(newGen.generationId());
        }
        SwitchPoint.invalidateAll(new SwitchPoint[]{oldSp});
    }

    // ---- Execution API ----

    /**
     * Returns the dynamic invoker {@link MethodHandle} backed by the function's {@link MutableCallSite}.
     * Callers can cache this handle across Tier-0 &rarr; Tier-1 &rarr; Tier-2 transitions and {@code /reload}!
     */
    public MethodHandle dynamicInvoker(ResourceId fnId) {
        IrFunction fn = activeGeneration.optimizedPack().function(fnId);
        boolean isMacro = fn != null && fn.kind() == FunctionKind.STRUCTURED_MACRO;
        return getOrCreateSlot(fnId, isMacro).callSite.dynamicInvoker();
    }

    public void execute(
            ResourceId fnId,
            JitExecState state,
            MockWorld world,
            MockEntity executor,
            double x, double y, double z,
            float yaw, float pitch
    ) {
        execute(fnId, state, world, executor, x, y, z, yaw, pitch, AnchorKind.FEET.flagBit());
    }

    public void execute(
            ResourceId fnId,
            JitExecState state,
            MockWorld world,
            MockEntity executor,
            double x, double y, double z,
            float yaw, float pitch,
            int ctxFlags
    ) {
        // Mirror MixinServerFunctionManager.execute: drain any active shadow spill before entering a function
        MockRuntimeOps.drainPendingSpills(world);
        state.runtimeHost = this;
        int savedDepth = state.callDepth;
        try {
            MethodHandle mh = getOrCreateSlot(fnId, false).callSite.dynamicInvoker();
            mh.invoke(state, world, executor, x, y, z, yaw, pitch, ctxFlags);
        } catch (Throwable t) {
            throw new RuntimeException("JIT execution failed for " + fnId, t);
        } finally {
            state.callDepth = savedDepth;
            if (state.spillDepth > 0) {
                MockRuntimeOps.drainPendingSpillsForState(state);
            }
        }
    }

    public void executeMacro(
            ResourceId fnId,
            JitExecState state,
            MockWorld world,
            MockEntity executor,
            double x, double y, double z,
            float yaw, float pitch,
            Object[] macroArgs
    ) {
        executeMacro(fnId, state, world, executor, x, y, z, yaw, pitch,
                AnchorKind.FEET.flagBit(), macroArgs);
    }

    public void executeMacro(
            ResourceId fnId,
            JitExecState state,
            MockWorld world,
            MockEntity executor,
            double x, double y, double z,
            float yaw, float pitch,
            int ctxFlags,
            Object[] macroArgs
    ) {
        // Mirror MixinServerFunctionManager.execute: drain any active shadow spill before entering a function
        MockRuntimeOps.drainPendingSpills(world);
        state.runtimeHost = this;
        int savedDepth = state.callDepth;
        try {
            MethodHandle mh = getOrCreateSlot(fnId, true).callSite.dynamicInvoker();
            mh.invoke(state, world, executor, x, y, z, yaw, pitch, ctxFlags, macroArgs);
        } catch (Throwable t) {
            throw new RuntimeException("JIT macro execution failed for " + fnId, t);
        } finally {
            state.callDepth = savedDepth;
            if (state.spillDepth > 0) {
                MockRuntimeOps.drainPendingSpillsForState(state);
            }
        }
    }

    public Object[] bindMacroArgs(ResourceId fnId, Map<String, Object> namedArgs) {
        IrFunction fn = activeGeneration.optimizedPack().function(fnId);
        if (fn == null) return new Object[0];
        Object[] arr = new Object[fn.params().size()];
        for (int i = 0; i < fn.params().size(); i++) {
            arr[i] = namedArgs.get(fn.params().get(i).name());
        }
        return arr;
    }

    // ---- Internal Tier-0 Trampolines & #Tag Dispatcher ----

    private void plainTrampoline(
            ResourceId fnId,
            JitExecState state,
            Object levelObj,
            Object execObj,
            double x, double y, double z,
            float yaw, float pitch,
            int ctxFlags
    ) throws Throwable {
        for (int attempt = 0; attempt < 8; attempt++) {
            PackGeneration gen = this.activeGeneration;
            IrFunction fn = gen.optimizedPack().function(fnId);
            if (fn == null) return;
            FunctionSlot slot = getOrCreateSlot(fnId, false);

            HiddenClassLoader.LoadedClass fastLoaded = null;
            synchronized (installLock) {
                if (this.activeGeneration.generationId() != gen.generationId()) {
                    continue;
                }
                Tier curTier = slot.tier.get();
                if (curTier == Tier.TIER_1_COMPILED || curTier == Tier.TIER_2_SPECIALIZED) {
                    fastLoaded = slot.loadedClass;
                }
            }
            if (fastLoaded != null) {
                fastLoaded.entryHandle().invoke(state, levelObj, execObj, x, y, z, yaw, pitch, ctxFlags);
                return;
            }

            int count = slot.invocations.incrementAndGet();
            if (fn.kind() == FunctionKind.PLAIN && count >= tier1Threshold
                    && slot.tier.get() == Tier.TIER_0_INTERPRETED
                    && slot.failedGeneration != gen.generationId()) {
                if (fn.totalOpCount() > asyncCompileOpThreshold && !closed) {
                    submitAsyncCompile(slot, fn, gen);
                } else {
                    HiddenClassLoader.LoadedClass loaded = compileAndInstall(slot, fn, gen, Tier.TIER_1_COMPILED, false);
                    if (loaded == null) {
                        // Generation changed during sync compile: re-resolve against activeGeneration!
                        continue;
                    }
                    loaded.entryHandle().invoke(state, levelObj, execObj, x, y, z, yaw, pitch, ctxFlags);
                    return;
                }
            }
            if (this.activeGeneration.generationId() != gen.generationId()) {
                continue;
            }
            runTier0Interpreted(gen.rawPack(), fnId, state, levelObj, execObj, x, y, z, yaw, pitch, ctxFlags, Map.of());
            return;
        }
        PackGeneration gen = this.activeGeneration;
        if (gen.optimizedPack().function(fnId) != null) {
            runTier0Interpreted(gen.rawPack(), fnId, state, levelObj, execObj, x, y, z, yaw, pitch, ctxFlags, Map.of());
        }
    }

    private void macroTrampoline(
            ResourceId fnId,
            JitExecState state,
            Object levelObj,
            Object execObj,
            double x, double y, double z,
            float yaw, float pitch,
            int ctxFlags,
            Object[] macroArgs
    ) throws Throwable {
        for (int attempt = 0; attempt < 8; attempt++) {
            PackGeneration gen = this.activeGeneration;
            IrFunction fn = gen.optimizedPack().function(fnId);
            if (fn == null) return;
            FunctionSlot slot = getOrCreateSlot(fnId, true);

            HiddenClassLoader.LoadedClass fastLoaded = null;
            synchronized (installLock) {
                if (this.activeGeneration.generationId() != gen.generationId()) {
                    continue;
                }
                Tier curTier = slot.tier.get();
                if (curTier == Tier.TIER_1_COMPILED || curTier == Tier.TIER_2_SPECIALIZED) {
                    fastLoaded = slot.loadedClass;
                }
            }
            if (fastLoaded != null) {
                fastLoaded.entryHandle().invoke(state, levelObj, execObj, x, y, z, yaw, pitch, ctxFlags, macroArgs);
                return;
            }

            int count = slot.invocations.incrementAndGet();
            if (fn.kind() == FunctionKind.STRUCTURED_MACRO && count >= tier1Threshold
                    && slot.tier.get() == Tier.TIER_0_INTERPRETED
                    && slot.failedGeneration != gen.generationId()) {
                if (fn.totalOpCount() > asyncCompileOpThreshold && !closed) {
                    submitAsyncCompile(slot, fn, gen);
                } else {
                    HiddenClassLoader.LoadedClass loaded = compileAndInstall(slot, fn, gen, Tier.TIER_1_COMPILED, false);
                    if (loaded == null) {
                        continue;
                    }
                    loaded.entryHandle().invoke(state, levelObj, execObj, x, y, z, yaw, pitch, ctxFlags, macroArgs);
                    return;
                }
            }
            if (this.activeGeneration.generationId() != gen.generationId()) {
                continue;
            }
            Map<String, Object> named = new LinkedHashMap<>();
            for (int i = 0; i < fn.params().size() && macroArgs != null && i < macroArgs.length; i++) {
                named.put(fn.params().get(i).name(), macroArgs[i]);
            }
            runTier0Interpreted(gen.rawPack(), fnId, state, levelObj, execObj, x, y, z, yaw, pitch, ctxFlags, named);
            return;
        }
        PackGeneration gen = this.activeGeneration;
        IrFunction fn = gen.optimizedPack().function(fnId);
        if (fn != null) {
            Map<String, Object> named = new LinkedHashMap<>();
            for (int i = 0; i < fn.params().size() && macroArgs != null && i < macroArgs.length; i++) {
                named.put(fn.params().get(i).name(), macroArgs[i]);
            }
            runTier0Interpreted(gen.rawPack(), fnId, state, levelObj, execObj, x, y, z, yaw, pitch, ctxFlags, named);
        }
    }

    private void runTier0Interpreted(
            IrPack packForTier0,
            ResourceId fnId,
            JitExecState state,
            Object levelObj,
            Object execObj,
            double x, double y, double z,
            float yaw, float pitch,
            int ctxFlags,
            Map<String, Object> macroArgs
    ) {
        if (!(levelObj instanceof MockWorld world)) {
            throw new IllegalStateException("Tier-0 interpreter requires MockWorld, got: " + levelObj);
        }
        MockEntity exec = (MockEntity) execObj;
        AnchorKind anchor = AnchorKind.fromFlagBit(ctxFlags);
        VanillaReferenceInterpreter interp = new VanillaReferenceInterpreter(packForTier0);
        VanillaReferenceInterpreter.ExecResult res = interp.execute(
                fnId, world, exec, x, y, z, yaw, pitch, anchor, macroArgs,
                new VanillaReferenceInterpreter.ExecConfig(Math.max(0, state.remainingQuota), Math.max(0, state.remainingForks))
        );
        state.remainingQuota -= res.commandsExecuted();
        state.remainingForks -= res.forksConsumed();
        state.hasReturned = res.hasReturned();
        state.returnSuccess = res.returnSuccess();
        state.returnValue = res.returnValue();
    }

    private void tagDispatch(
            ResourceId tagId,
            JitExecState state,
            Object levelObj,
            Object execObj,
            double x, double y, double z,
            float yaw, float pitch,
            int ctxFlags
    ) throws Throwable {
        boolean shortCircuitReturn = state.returnRunTagCall;
        state.returnRunTagCall = false;
        PackGeneration gen = this.activeGeneration;
        List<ResourceId> targets = gen.optimizedPack().tagTargets(tagId);
        boolean anyReturned = false;
        boolean anySuccess = false;
        int sumValue = 0;
        for (int i = 0; i < targets.size(); i++) {
            if (state.remainingQuota <= 0) break;
            ResourceId targetId = targets.get(i);
            if (gen.optimizedPack().function(targetId) == null) continue;
            state.hasReturned = false;
            state.returnSuccess = false;
            state.returnValue = 0;
            MethodHandle targetMh = getOrCreateSlot(targetId, false).callSite.dynamicInvoker();
            targetMh.invoke(state, levelObj, execObj, x, y, z, yaw, pitch, ctxFlags);
            if (state.hasReturned) {
                if (shortCircuitReturn) {
                    return;
                }
                anyReturned = true;
                anySuccess |= state.returnSuccess;
                sumValue += state.returnValue;
            }
            state.hasReturned = false;
        }
        if (anyReturned) {
            state.hasReturned = true;
            state.returnSuccess = anySuccess;
            state.returnValue = sumValue;
        }
    }
}
