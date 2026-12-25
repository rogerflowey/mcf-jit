package com.mcfjit.runtime;

import com.mcfjit.ir.analysis.AnalysisManager;
import com.mcfjit.ir.analysis.ContextLivenessAnalysis;
import com.mcfjit.ir.analysis.EffectAnalyzer;
import com.mcfjit.ir.analysis.SelectorAliasAnalysis;
import com.mcfjit.ir.lower.BasicBlock;
import com.mcfjit.ir.lower.LoweredFunction;
import com.mcfjit.ir.lower.LoweredInst;
import com.mcfjit.ir.lower.SemanticToCfgLowerer;
import com.mcfjit.ir.model.Callee;
import com.mcfjit.ir.model.ConstPool;
import com.mcfjit.ir.model.FunctionKind;
import com.mcfjit.ir.model.IrFunction;
import com.mcfjit.ir.model.IrPack;
import com.mcfjit.ir.model.IrTraversal;
import com.mcfjit.ir.model.MacroParamSchema;
import com.mcfjit.ir.model.ObjectiveKind;
import com.mcfjit.ir.model.ResourceId;
import com.mcfjit.ir.pass.ClusterPlanner;
import com.mcfjit.ir.pass.IrPassPipeline;
import com.mcfjit.ir.verify.IrVerifier;
import com.mcfjit.jit.abi.CompiledMacroEntry;
import com.mcfjit.jit.abi.CompiledPlainEntry;
import com.mcfjit.jit.abi.JitExecState;
import com.mcfjit.jit.abi.PlainCallSlot;
import com.mcfjit.jit.abi.RuntimeAbiSpec;
import com.mcfjit.jit.codegen.CallSiteResolver;
import com.mcfjit.jit.codegen.ClusterBytecodeCompiler;
import com.mcfjit.jit.codegen.HiddenClassLoader;
import com.mcfjit.jit.codegen.McfBytecodeCompiler;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.invoke.MutableCallSite;
import java.lang.invoke.SwitchPoint;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Unified, MC-version-independent, server-scoped Tiered JIT CallSite Runtime (ADR-4 &amp; ADR-7).
 * <p>
 * Replaces BOTH the legacy test {@code TieredJitEngine} state machine AND all version-duplicated
 * {@code ServerJitManager} state machines with a single race-free, leak-free engine:
 * <ul>
 *   <li><b>Zero static mutable state</b>: 100% anchored to the runtime instance lifecycle ({@link #close()})</li>
 *   <li><b>Zero eager {@code /reload} compilation</b>: functions are lifted &amp; compiled lazily via
 *       {@link LazyFunctionProvider} upon crossing {@link RuntimeConfig#tier1Threshold()}</li>
 *   <li><b>Race-free generation &amp; slot management</b>: {@code installLock} serializes slot creation,
 *       installation, {@link #reload}, and {@link #invalidateAssumption} so a slot can NEVER be armed
 *       with an invalidated {@link SwitchPoint} or leak orphaned entries across reloads</li>
 *   <li><b>Stale-queue draining on {@code /reload} &amp; deopt</b>: bounded drainable {@link BlockingQueue}
 *       on the dedicated low-priority daemon thread ({@code mcf-jit-compiler}) immediately discards
 *       superseded queued compilations so old generations GC promptly</li>
 *   <li><b>3-state {@link ExecOutcome}</b>: mid-execution failures immediately call
 *       {@link #invalidateFailedSlot} ({@link MutableCallSite#syncAll}) and return
 *       {@link ExecOutcome#MID_EXEC_FAILED} so callers NEVER double-execute in Tier-0</li>
 *   <li><b>Runtime Assumption Deoptimization ({@link #invalidateAssumption(String)})</b>: triggers
 *       {@link SwitchPoint#invalidateAll} without a full datapack reload (e.g. non-dummy objective recreation)</li>
 *   <li><b>Strict {@link VirtualMachineError} transparency</b>: NEVER swallows {@link OutOfMemoryError}
 *       or other VM errors while catching compilation/execution {@link Exception}s &amp; {@link LinkageError}s</li>
 * </ul>
 */
public final class TieredCallSiteRuntime<L, E> implements CallSiteResolver, AutoCloseable, JitExecState.CalleeFaultHandler {

    public enum Tier {
        TIER_0_FALLBACK,
        TIER_1_COMPILING,
        TIER_1_COMPILED,
        TIER_2_SPECIALIZED,
        FAILED_FALLBACK
    }

    /**
     * Optional interceptor for JIT-to-JIT macro calls ({@code Callee.ParamMacro} / macro
     * {@link MutableCallSite}s), allowing whole-function Tier-4 fused macro controllers to
     * handle warmup and hot execution before Tier-1 compilation.
     *
     * @param <L> world/level type
     * @param <E> entity type
     */
    @FunctionalInterface
    public interface MacroCallInterceptor<L, E> {
        /**
         * Returns {@link ExecOutcome#EXECUTED_OK} if handled, {@link ExecOutcome#PRE_EXEC_FALLBACK}
         * to delegate directly to Tier-0 Vanilla fallback, {@link ExecOutcome#MID_EXEC_FAILED}
         * to abort immediately without Tier-0 fallback or double execution, or {@code null} to
         * proceed with Tier-1.
         */
        ExecOutcome tryInvokeMacro(
                ResourceId fnId,
                JitExecState state,
                L level,
                E executor,
                double x, double y, double z,
                float yaw, float pitch,
                int ctxFlags,
                Object[] macroArgs
        );

        /**
         * Returns {@code true} when this interceptor provides generation-scoped handle caching via
         * {@link #resolveMacroHandle(ResourceId)} and {@link #tryInvokeMacroWithHandle}.
         */
        default boolean supportsHandleCaching() {
            return false;
        }

        /**
         * Optional fast-path resolver returning an opaque generation-scoped handle (e.g. a
         * {@code Tier4FusedMacroFunction}) cached directly on {@link FunctionSlot} to avoid
         * per-call map lookups on hot static macro call sites.
         */
        default Object resolveMacroHandle(ResourceId fnId) {
            return null;
        }

        /**
         * Optional fast-path invocation accepting the opaque handle previously returned by
         * {@link #resolveMacroHandle(ResourceId)}.
         */
        default ExecOutcome tryInvokeMacroWithHandle(
                ResourceId fnId,
                Object cachedHandle,
                JitExecState state,
                L level,
                E executor,
                double x, double y, double z,
                float yaw, float pitch,
                int ctxFlags,
                Object[] macroArgs
        ) {
            return tryInvokeMacro(fnId, state, level, executor, x, y, z, yaw, pitch, ctxFlags, macroArgs);
        }
    }

    private record FaultToken(FunctionSlot slot, long generationId, boolean isCluster) {}

    private record TagDispatchEntry(ResourceId id, FunctionSlot slot) {}

    private record TagDispatchCache(long generationId, TagDispatchEntry[] entries) {}

    /**
     * Immutable atomic snapshot of a compiled function's generation, hidden class, macro parameter
     * schema, pre-adapted erased {@link MethodHandle}, and direct SAM entry bridges, paired with
     * a benign-race {@code lastVerifiedObjSeq} eliminating per-call {@code ConcurrentHashMap.get}
     * inside {@code hasObjectiveChangedSince}.
     */
    private static final class CompiledSlotState {
        final long generationId;
        final long objSnapStamp;
        final HiddenClassLoader.LoadedClass loadedClass;
        final List<MacroParamSchema> macroParams;
        final MethodHandle erasedEntryHandle;
        final CompiledPlainEntry plainEntry;
        final CompiledMacroEntry macroEntry;
        final Set<String> assumedDummyObjectives;
        final boolean isCluster;
        final CompiledSlotState tier1Backup;
        volatile long lastVerifiedObjSeq;

        CompiledSlotState(
                long generationId,
                long objSnapStamp,
                HiddenClassLoader.LoadedClass loadedClass,
                List<MacroParamSchema> macroParams,
                MethodHandle erasedEntryHandle,
                Set<String> assumedDummyObjectives
        ) {
            this(generationId, objSnapStamp, loadedClass, macroParams, erasedEntryHandle,
                    assumedDummyObjectives, false, null);
        }

        CompiledSlotState(
                long generationId,
                long objSnapStamp,
                HiddenClassLoader.LoadedClass loadedClass,
                List<MacroParamSchema> macroParams,
                MethodHandle erasedEntryHandle,
                Set<String> assumedDummyObjectives,
                boolean isCluster,
                CompiledSlotState tier1Backup
        ) {
            this.generationId = generationId;
            this.objSnapStamp = objSnapStamp;
            this.loadedClass = loadedClass;
            this.macroParams = macroParams;
            this.erasedEntryHandle = erasedEntryHandle;
            this.plainEntry = loadedClass.plainEntry();
            this.macroEntry = loadedClass.macroEntry();
            this.assumedDummyObjectives = assumedDummyObjectives;
            this.isCluster = isCluster;
            this.tier1Backup = tier1Backup;
            this.lastVerifiedObjSeq = objSnapStamp;
        }

        long generationId() { return generationId; }
        long objSnapStamp() { return objSnapStamp; }
        HiddenClassLoader.LoadedClass loadedClass() { return loadedClass; }
        List<MacroParamSchema> macroParams() { return macroParams; }
        MethodHandle erasedEntryHandle() { return erasedEntryHandle; }
        CompiledPlainEntry plainEntry() { return plainEntry; }
        CompiledMacroEntry macroEntry() { return macroEntry; }
        Set<String> assumedDummyObjectives() { return assumedDummyObjectives; }
        boolean isCluster() { return isCluster; }
        CompiledSlotState tier1Backup() { return tier1Backup; }
    }

    private record InstallResult(CompiledSlotState state, boolean objectiveChanged, boolean superseded) {}

    private record PendingBatchInstall(
            ResourceId fnId,
            HiddenClassLoader.LoadedClass loaded,
            CompiledSlotState state,
            boolean hasNonInlinedStaticCalls,
            int methodCount,
            long elapsedNanos
    ) {}

    /** System property configuring the invocation threshold for async Tier-2 Call-Cluster promotion ({@code <= 0} disables). */
    public static final String TIER2_CLUSTER_THRESHOLD_SYS_PROP = "mcfjit.tier2ClusterThreshold";
    /** Default Tier-2 Call-Cluster promotion threshold (16 calls ~= 0.8s on a 20 Hz tick tree). */
    public static final int DEFAULT_TIER2_CLUSTER_THRESHOLD = 16;

    /** Maximum non-inlined plain callees speculatively compiled alongside an async root for single-syncAll install. */
    private static final int MAX_BATCH_CLOSURE_CALLEES = 8;
    /** Soft wall-clock budget for async closure batching so one giant tree never starves the compiler queue. */
    private static final long BATCH_CLOSURE_BUDGET_NANOS = 35_000_000L;
    /** Skip speculative batching for very large callees (let them promote independently if hot). */
    private static final int MAX_BATCH_CALLEE_OPS = 160;

    /**
     * Internal exception wrapper marking that a compiled callee already invalidated its own
     * {@link FunctionSlot}, incremented {@code executionFailures}, and notified {@code listener},
     * so innocent outer callers return {@link ExecOutcome#MID_EXEC_FAILED} without getting blacklisted.
     */
    static final class CalleeExecutionFailure extends RuntimeException {
        final Throwable original;

        CalleeExecutionFailure(Throwable original) {
            super(null, original, false, false);
            this.original = original;
        }
    }

    private static final LazyFunctionProvider CLOSED_PROVIDER = new LazyFunctionProvider() {
        @Override public boolean functionExists(ResourceId id) { return false; }
        @Override public int estimateOpCount(ResourceId id) { return -1; }
        @Override public Optional<IrPack> loadClosurePack(ResourceId id, boolean isMacro, Map<String, ObjectiveKind> objKinds) { return Optional.empty(); }
        @Override public List<ResourceId> resolveTagTargets(ResourceId tagId) { return List.of(); }
        @Override public Map<String, ObjectiveKind> snapshotObjectiveKinds() { return Map.of(); }
    };

    private static final Tier0FallbackInvoker<Object, Object> CLOSED_FALLBACK =
            (fnId, isMacro, state, level, executor, x, y, z, yaw, pitch, ctxFlags, macroArgs) -> {};

    private static final Object NO_INTERCEPTOR_HANDLE = new Object();

    /** Immutable atomic snapshot pairing a cached macro interceptor handle with its generation ID. */
    private record MacroInterceptorSlotState(long generationId, Object handle) {}

    /**
     * Lean runtime function slot (ADR-7): holds ONLY the {@link MutableCallSite}, tier/counters,
     * and a single atomic {@link CompiledSlotState} snapshot — NEVER retaining
     * {@code CompiledArtifact}, {@code LoweredFunction}, {@code byte[]}, or IR AST!
     */
    public static final class FunctionSlot {
        public final ResourceId id;
        public final boolean isMacro;
        public final MutableCallSite callSite;
        public final PlainCallSlot plainCallSlot;
        public final AtomicLong invocations = new AtomicLong(0);
        public final AtomicReference<Tier> tier = new AtomicReference<>(Tier.TIER_0_FALLBACK);
        volatile boolean callSiteLinked;
        volatile long failedGeneration = -1L;
        volatile long compilingGeneration = -1L;
        volatile long activeCompileToken = 0L;
        volatile CompiledSlotState compiledState;
        volatile MacroInterceptorSlotState macroInterceptorState;
        volatile long directMacroOverrideGenId = -1L;
        volatile boolean hasNonInlinedStaticCalls;
        volatile long clusterRequestedGen = -1L;
        volatile long clusterBlockedGen = -1L;

        FunctionSlot(
                ResourceId id,
                boolean isMacro,
                MethodType type,
                java.util.function.Function<FunctionSlot, CompiledPlainEntry> plainSlowFactory
        ) {
            this.id = id;
            this.isMacro = isMacro;
            this.callSite = new MutableCallSite(type);
            this.callSiteLinked = isMacro;
            this.plainCallSlot = (!isMacro && plainSlowFactory != null)
                    ? new PlainCallSlot(plainSlowFactory.apply(this))
                    : null;
        }

        public Tier tier() { return tier.get(); }
        public long invocations() { return invocations.get(); }
        public HiddenClassLoader.LoadedClass loadedClass() {
            CompiledSlotState cs = compiledState;
            return cs != null ? cs.loadedClass() : null;
        }
        public List<MacroParamSchema> macroParams() {
            CompiledSlotState cs = compiledState;
            return cs != null ? cs.macroParams() : List.of();
        }
        public MutableCallSite callSite() { return callSite; }
        public PlainCallSlot plainCallSlot() { return plainCallSlot; }
    }

    /** Immutable per-reload/deopt generation snapshot shared lock-free with the background compiler thread. */
    private record CompilationGeneration<L, E>(
            long generationId,
            SwitchPoint switchPoint,
            LazyFunctionProvider provider,
            Tier0FallbackInvoker<L, E> fallbackInvoker
    ) {}

    private static final class CompileTask implements Runnable {
        final long generationId;
        final ResourceId fnId;
        final Runnable body;

        CompileTask(long generationId, ResourceId fnId, Runnable body) {
            this.generationId = generationId;
            this.fnId = fnId;
            this.body = body;
        }

        @Override
        public void run() {
            body.run();
        }
    }

    // Pure immutable MethodHandle templates & erased MethodTypes (ADR-7: zero mutable static state!)
    private static final MethodType ERASED_PLAIN_MT = MethodType.methodType(void.class,
            JitExecState.class, Object.class, Object.class,
            double.class, double.class, double.class,
            float.class, float.class, int.class);
    private static final MethodType ERASED_MACRO_MT = MethodType.methodType(void.class,
            JitExecState.class, Object.class, Object.class,
            double.class, double.class, double.class,
            float.class, float.class, int.class, Object[].class);
    private static final MethodHandle MH_PLAIN_TRAMPOLINE;
    private static final MethodHandle MH_MACRO_TRAMPOLINE;
    private static final MethodHandle MH_MACRO_INTERCEPTED;
    private static final MethodHandle MH_TAG_DISPATCH;
    private static final MethodHandle MH_CHECK_MACRO_ARGS;
    private static final MethodHandle MH_ON_CALLEE_EX;

    static {
        try {
            MethodHandles.Lookup l = MethodHandles.lookup();
            MH_PLAIN_TRAMPOLINE = l.findVirtual(TieredCallSiteRuntime.class, "plainTrampoline",
                    MethodType.methodType(void.class, ResourceId.class,
                            JitExecState.class, Object.class, Object.class,
                            double.class, double.class, double.class,
                            float.class, float.class, int.class));
            MH_MACRO_TRAMPOLINE = l.findVirtual(TieredCallSiteRuntime.class, "macroTrampoline",
                    MethodType.methodType(void.class, FunctionSlot.class,
                            JitExecState.class, Object.class, Object.class,
                            double.class, double.class, double.class,
                            float.class, float.class, int.class, Object[].class));
            MH_MACRO_INTERCEPTED = l.findVirtual(TieredCallSiteRuntime.class, "interceptedMacroDispatch",
                    MethodType.methodType(void.class, FunctionSlot.class, CompilationGeneration.class, MethodHandle.class,
                            JitExecState.class, Object.class, Object.class,
                            double.class, double.class, double.class,
                            float.class, float.class, int.class, Object[].class));
            MH_TAG_DISPATCH = l.findVirtual(TieredCallSiteRuntime.class, "tagDispatch",
                    MethodType.methodType(void.class, ResourceId.class,
                            JitExecState.class, Object.class, Object.class,
                            double.class, double.class, double.class,
                            float.class, float.class, int.class));
            MH_CHECK_MACRO_ARGS = l.findStatic(TieredCallSiteRuntime.class, "checkMacroArgs",
                    MethodType.methodType(boolean.class, LazyFunctionProvider.class, List.class, Object[].class));
            MH_ON_CALLEE_EX = l.findVirtual(TieredCallSiteRuntime.class, "onCalleeCallSiteException",
                    MethodType.methodType(void.class, FunctionSlot.class, long.class, Throwable.class));
        } catch (ReflectiveOperationException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    private static boolean isVerifyFailFastError(Throwable t) {
        return (t instanceof IrVerifier.IrVerificationException || t instanceof AssertionError)
                && HiddenClassLoader.isGlobalVerifyFailFast();
    }

    @Override
    public void onCalleeFault(Object slotToken, Throwable t) throws Throwable {
        FaultToken ft = (FaultToken) slotToken;
        if (ft.isCluster()) {
            onClusterCallSiteException(ft.slot(), ft.generationId(), t);
            return;
        }
        onCalleeCallSiteException(ft.slot(), ft.generationId(), t);
    }

    private void onClusterCallSiteException(FunctionSlot slot, long genId, Throwable t) throws Throwable {
        if (t instanceof VirtualMachineError vme) {
            throw vme;
        }
        if (isVerifyFailFastError(t)) {
            throw t;
        }
        if (t instanceof CalleeExecutionFailure) {
            throw t;
        }
        executionFailures.incrementAndGet();
        demoteFailedCluster(slot, genId);
        throw new CalleeExecutionFailure(t);
    }

    private void onCalleeCallSiteException(FunctionSlot slot, long genId, Throwable t) throws Throwable {
        if (t instanceof VirtualMachineError vme) {
            throw vme;
        }
        if (isVerifyFailFastError(t)) {
            throw t;
        }
        if (t instanceof CalleeExecutionFailure) {
            throw t;
        }
        executionFailures.incrementAndGet();
        invalidateFailedSlot(slot, genId);
        listener.onExecutionFailed(slot.id, genId, t);
        throw new CalleeExecutionFailure(t);
    }

    private static boolean checkMacroArgs(
            LazyFunctionProvider provider,
            List<MacroParamSchema> params,
            Object[] args
    ) {
        return args != null && provider.validateMacroArgs(params, args);
    }

    private final RuntimeConfig config;
    private final RuntimeAbiSpec abi;
    private final IrPassPipeline pipeline;
    private final SemanticToCfgLowerer lowerer;
    private final McfBytecodeCompiler compiler;
    private final ClusterPlanner clusterPlanner = new ClusterPlanner();
    private final ClusterBytecodeCompiler clusterCompiler;
    private final CompilationListener listener;
    private final MethodHandle adaptedCheckMacroArgsBase;

    private final Object installLock = new Object();
    private final Object executorLock = new Object();
    private final Object pendingMonitor = new Object();
    private final BlockingQueue<Runnable> compileQueue;

    private final AtomicLong generationSeq = new AtomicLong(0);
    private final AtomicLong compileTokenSeq = new AtomicLong(0);
    private final AtomicLong objectiveChangeSeq = new AtomicLong(0);
    private final ConcurrentHashMap<String, Long> objectiveChangeStamp = new ConcurrentHashMap<>();
    private volatile CompilationGeneration<L, E> activeGeneration;
    private volatile ThreadPoolExecutor compilerExecutor;
    private volatile boolean enabled = true;
    private volatile boolean closed = false;
    private volatile int asyncCompileOpThreshold;
    private volatile int tier2ClusterThreshold;
    private volatile MacroCallInterceptor<L, E> macroCallInterceptor;

    /** Installs or clears the optional whole-function JIT-to-JIT macro call interceptor. */
    public void setMacroCallInterceptor(MacroCallInterceptor<L, E> interceptor) {
        synchronized (installLock) {
            this.macroCallInterceptor = interceptor;
            if (closed) return;
            CompilationGeneration<L, E> gen = this.activeGeneration;
            SwitchPoint sp = gen.switchPoint();
            List<MutableCallSite> toSync = null;
            for (FunctionSlot slot : macroSlots.values()) {
                slot.macroInterceptorState = null;
                CompiledSlotState cs = slot.compiledState;
                Tier tier = slot.tier.get();
                if (enabled
                        && cs != null
                        && cs.generationId() == gen.generationId()
                        && (tier == Tier.TIER_1_COMPILED || tier == Tier.TIER_2_SPECIALIZED)
                        && !sp.hasBeenInvalidated()) {
                    MethodHandle target = buildMacroCallSiteTarget(slot, gen, cs.loadedClass(), cs.macroParams());
                    slot.callSite.setTarget(target);
                    if (toSync == null) toSync = new ArrayList<>();
                    toSync.add(slot.callSite);
                }
            }
            if (toSync != null) {
                MutableCallSite.syncAll(toSync.toArray(new MutableCallSite[0]));
            }
        }
    }

    private MethodHandle buildMacroCallSiteTarget(
            FunctionSlot slot,
            CompilationGeneration<L, E> gen,
            HiddenClassLoader.LoadedClass loaded,
            List<MacroParamSchema> paramsSnapshot
    ) {
        MethodHandle fallback = boundMacroTrampoline(slot);
        MethodHandle checked = loaded.checkedEntryHandle();
        MethodHandle guardedEntry = (checked != null)
                ? checked
                : MethodHandles.catchException(
                        loaded.entryHandle(), Throwable.class,
                        MethodHandles.insertArguments(MH_ON_CALLEE_EX, 0, this, slot, gen.generationId()));
        MethodHandle tier1Target = MethodHandles.guardWithTest(
                MethodHandles.insertArguments(adaptedCheckMacroArgsBase, 0, gen.provider(), paramsSnapshot),
                guardedEntry, fallback);
        MacroCallInterceptor<L, E> interceptor = this.macroCallInterceptor;
        if (interceptor != null) {
            if (interceptor.supportsHandleCaching()) {
                long genId = gen.generationId();
                MacroInterceptorSlotState ms = slot.macroInterceptorState;
                Object handle;
                if (ms == null || ms.generationId() != genId) {
                    Object resolved = interceptor.resolveMacroHandle(slot.id);
                    handle = (resolved != null) ? resolved : NO_INTERCEPTOR_HANDLE;
                    slot.macroInterceptorState = new MacroInterceptorSlotState(genId, handle);
                } else {
                    handle = ms.handle();
                }
                if (handle == NO_INTERCEPTOR_HANDLE) {
                    return tier1Target;
                }
            }
            return MethodHandles.insertArguments(
                            MH_MACRO_INTERCEPTED, 0, this, slot, gen, tier1Target.asType(ERASED_MACRO_MT))
                    .asType(abi.macroMethodType());
        }
        return tier1Target;
    }

    /**
     * Installs a direct monomorphic/bimorphic {@link MethodHandle} target onto the macro callsite
     * for {@code fnId} (used by whole-function Tier-4 controllers to eliminate trampoline &amp;
     * megamorphic {@code invokeinterface} dispatch). The supplied {@code targetFactory} receives
     * the slot's fallback trampoline handle and must return a handle adaptable to {@code abi.macroMethodType()}.
     */
    public boolean installDirectMacroCallSite(
            ResourceId fnId,
            long expectedGenId,
            java.util.function.Function<MethodHandle, MethodHandle> targetFactory
    ) {
        Objects.requireNonNull(fnId, "fnId");
        Objects.requireNonNull(targetFactory, "targetFactory");
        synchronized (installLock) {
            if (closed || !enabled) return false;
            CompilationGeneration<L, E> gen = this.activeGeneration;
            SwitchPoint sp = gen.switchPoint();
            if (gen.generationId() != expectedGenId || sp.hasBeenInvalidated()) {
                return false;
            }
            FunctionSlot slot = getOrCreateSlotForGeneration(fnId, true, gen);
            if (slot == null) {
                return false;
            }
            MethodHandle fallback = boundMacroTrampoline(slot);
            MethodHandle rawTarget = targetFactory.apply(fallback);
            if (rawTarget == null) {
                return false;
            }
            MethodHandle adapted = rawTarget.asType(abi.macroMethodType());
            slot.directMacroOverrideGenId = expectedGenId;
            slot.callSite.setTarget(adapted);
            MutableCallSite.syncAll(new MutableCallSite[]{slot.callSite});
            return true;
        }
    }

    /** Detaches any direct macro callsite override on {@code fnId}, restoring its Tier-1 or trampoline target. */
    public void resetDirectMacroCallSite(ResourceId fnId) {
        if (fnId == null) return;
        synchronized (installLock) {
            if (closed) return;
            FunctionSlot slot = macroSlots.get(fnId);
            if (slot == null || slot.directMacroOverrideGenId < 0L) {
                return;
            }
            slot.directMacroOverrideGenId = -1L;
            restoreMacroSlotCallSiteLocked(slot, activeGeneration);
            MutableCallSite.syncAll(new MutableCallSite[]{slot.callSite});
        }
    }

    /**
     * Permanently detaches the macro call interceptor for {@code fnId} in the current generation
     * (e.g. when a megamorphic Tier-4 controller retires with zero compiled shapes), restoring
     * direct Tier-1 execution without {@code MH_MACRO_INTERCEPTED} overhead.
     */
    public void detachMacroInterceptor(ResourceId fnId) {
        if (fnId == null) return;
        synchronized (installLock) {
            if (closed) return;
            FunctionSlot slot = macroSlots.get(fnId);
            if (slot == null) {
                return;
            }
            CompilationGeneration<L, E> gen = this.activeGeneration;
            long genId = gen.generationId();
            MacroInterceptorSlotState cur = slot.macroInterceptorState;
            if (cur != null && cur.generationId() == genId
                    && cur.handle() == NO_INTERCEPTOR_HANDLE
                    && slot.directMacroOverrideGenId < 0L) {
                return;
            }
            slot.macroInterceptorState = new MacroInterceptorSlotState(genId, NO_INTERCEPTOR_HANDLE);
            slot.directMacroOverrideGenId = -1L;
            restoreMacroSlotCallSiteLocked(slot, gen);
            MutableCallSite.syncAll(new MutableCallSite[]{slot.callSite});
        }
    }

    /** Clears cached opaque macro interceptor handles and detaches any direct macro callsite overrides. */
    public void clearMacroInterceptorHandles() {
        synchronized (installLock) {
            CompilationGeneration<L, E> gen = this.activeGeneration;
            List<MutableCallSite> toSync = null;
            for (FunctionSlot slot : macroSlots.values()) {
                slot.macroInterceptorState = null;
                if (slot.directMacroOverrideGenId >= 0L) {
                    slot.directMacroOverrideGenId = -1L;
                    if (!closed) {
                        restoreMacroSlotCallSiteLocked(slot, gen);
                        if (toSync == null) toSync = new ArrayList<>();
                        toSync.add(slot.callSite);
                    }
                }
            }
            if (toSync != null) {
                MutableCallSite.syncAll(toSync.toArray(new MutableCallSite[0]));
            }
        }
    }

    private void restoreMacroSlotCallSiteLocked(FunctionSlot slot, CompilationGeneration<L, E> gen) {
        SwitchPoint sp = gen.switchPoint();
        MethodHandle fallback = boundMacroTrampoline(slot);
        CompiledSlotState cs = slot.compiledState;
        Tier tier = slot.tier.get();
        if (enabled
                && cs != null
                && cs.generationId() == gen.generationId()
                && (tier == Tier.TIER_1_COMPILED || tier == Tier.TIER_2_SPECIALIZED)
                && !sp.hasBeenInvalidated()) {
            MethodHandle target = buildMacroCallSiteTarget(slot, gen, cs.loadedClass(), cs.macroParams());
            slot.callSite.setTarget(target);
        } else {
            slot.callSite.setTarget(fallback);
        }
    }

    /** Wraps an isolated mid-execution callee fault so outer JIT callers abort cleanly without blacklisting. */
    public static RuntimeException newCalleeExecutionFailure(Throwable original) {
        return new CalleeExecutionFailure(original);
    }

    /** Returns {@code true} iff {@code t} is an already-isolated {@code CalleeExecutionFailure}. */
    public static boolean isCalleeExecutionFailure(Throwable t) {
        return t instanceof CalleeExecutionFailure;
    }

    /** Returns {@code true} iff {@code fnId} currently has an active direct macro callsite override. */
    public boolean hasDirectMacroOverride(ResourceId fnId) {
        if (fnId == null || closed) return false;
        FunctionSlot slot = macroSlots.get(fnId);
        return slot != null && slot.directMacroOverrideGenId == activeGeneration.generationId();
    }

    /**
     * Direct compiled-slot dispatch for plain sub-functions (e.g. {@code evalFunctionPredicate} fallback),
     * avoiding non-exact {@link MethodHandle#invoke} varargs overhead.
     */
    public void invokePlainDirect(
            ResourceId fnId,
            JitExecState state,
            L level,
            E executor,
            double x, double y, double z,
            float yaw, float pitch,
            int ctxFlags
    ) throws Throwable {
        if (closed) return;
        CompilationGeneration<L, E> gen = this.activeGeneration;
        FunctionSlot slot = plainSlots.get(fnId);
        if (slot != null) {
            if (enabled) {
                CompiledSlotState cs = slot.compiledState;
                Tier cur = slot.tier.get();
                if (cs != null
                        && (cur == Tier.TIER_1_COMPILED || cur == Tier.TIER_2_SPECIALIZED)
                        && cs.generationId() == gen.generationId()
                        && !gen.switchPoint().hasBeenInvalidated()
                        && !hasObjectiveChangedSince(cs)) {
                    if (cur == Tier.TIER_1_COMPILED && slot.plainCallSlot.activeEntry == null) {
                        recordCompiledPlainWarmupHit(slot, gen, cs, state);
                    }
                    invokeCalleeCompiled(slot, gen.generationId(), cs, state, level, executor,
                            x, y, z, yaw, pitch, ctxFlags, null);
                    return;
                }
            }
            if (slot.callSiteLinked) {
                slot.callSite.getTarget().asType(ERASED_PLAIN_MT).invokeExact(
                        state, (Object) level, (Object) executor, x, y, z, yaw, pitch, ctxFlags);
                return;
            }
        }
        plainTrampoline(fnId, state, level, executor, x, y, z, yaw, pitch, ctxFlags);
    }

    private void cacheMacroInterceptorHandle(FunctionSlot slot, long genId, Object handle) {
        synchronized (installLock) {
            if (!closed && activeGeneration.generationId() == genId
                    && !activeGeneration.switchPoint().hasBeenInvalidated()) {
                slot.macroInterceptorState = new MacroInterceptorSlotState(genId, handle);
            }
        }
    }

    // Package-private deterministic concurrency test hooks
    private volatile Runnable asyncCompileTestHook;
    private volatile Runnable syncCompileTestHook;
    private volatile Runnable beforeAsyncSubmitTestHook;

    // Instance-scoped slots (NEVER static!)
    private final Map<ResourceId, FunctionSlot> plainSlots = new ConcurrentHashMap<>();
    private final Map<ResourceId, FunctionSlot> macroSlots = new ConcurrentHashMap<>();
    private final Map<ResourceId, MutableCallSite> tagCallSites = new ConcurrentHashMap<>();
    private final Map<ResourceId, TagDispatchCache> tagDispatchCaches = new ConcurrentHashMap<>();

    // Instance-scoped bounded lock-free JitExecState pool (drained via releaseAll() on reload/close, ZERO ThreadLocal leaks!)
    private final ConcurrentLinkedDeque<JitExecState> statePool = new ConcurrentLinkedDeque<>();
    private final AtomicInteger statePoolSize = new AtomicInteger(0);

    // Instance-scoped telemetry
    private final AtomicInteger reloadCount = new AtomicInteger(0);
    private final AtomicInteger assumptionInvalidationCount = new AtomicInteger(0);
    private final AtomicInteger compiledCount = new AtomicInteger(0);
    private final AtomicInteger compileFailures = new AtomicInteger(0);
    private final AtomicInteger executionFailures = new AtomicInteger(0);
    private final AtomicInteger tier2HotSwapCount = new AtomicInteger(0);
    private final AtomicInteger tier2ClusterCompiledCount = new AtomicInteger(0);
    private final AtomicInteger tier2ClusterDemoteCount = new AtomicInteger(0);
    private final AtomicInteger pendingAsyncCompiles = new AtomicInteger(0);
    private final AtomicLong asyncCompilesCompleted = new AtomicLong(0);
    private final AtomicLong asyncCompilesDiscarded = new AtomicLong(0);
    private final AtomicLong batchCompiledCallees = new AtomicLong(0);
    private final AtomicLong totalCompileNanos = new AtomicLong(0);

    public TieredCallSiteRuntime(
            RuntimeConfig config,
            LazyFunctionProvider initialProvider,
            Tier0FallbackInvoker<L, E> fallbackInvoker
    ) {
        this(config, initialProvider, fallbackInvoker, CompilationListener.NOOP);
    }

    public TieredCallSiteRuntime(
            RuntimeConfig config,
            LazyFunctionProvider initialProvider,
            Tier0FallbackInvoker<L, E> fallbackInvoker,
            CompilationListener listener
    ) {
        this(config, initialProvider, fallbackInvoker, listener, defaultTier2ClusterThreshold());
    }

    public TieredCallSiteRuntime(
            RuntimeConfig config,
            LazyFunctionProvider initialProvider,
            Tier0FallbackInvoker<L, E> fallbackInvoker,
            CompilationListener listener,
            int tier2ClusterThreshold
    ) {
        this.config = Objects.requireNonNull(config, "config");
        this.abi = config.abi();
        this.pipeline = config.strictQuota() ? config.pipeline().withStrictQuota(true) : config.pipeline();
        this.lowerer = new SemanticToCfgLowerer(
                config.enableSlotPromotion(),
                pipeline.options().snapshotElimination(),
                config.enableLayer2Opt(),
                config.strictQuota(),
                false,
                pipeline.options().functionInline() && !config.strictQuota());
        this.compiler = new McfBytecodeCompiler(abi, config.splitBudgetBytes());
        this.clusterCompiler = new ClusterBytecodeCompiler(this.compiler);
        this.listener = listener != null ? listener : CompilationListener.NOOP;
        this.asyncCompileOpThreshold = config.asyncCompileOpThreshold();
        this.tier2ClusterThreshold = tier2ClusterThreshold;
        this.compileQueue = new LinkedBlockingQueue<>(config.maxPendingAsyncQueue());
        this.adaptedCheckMacroArgsBase = MethodHandles.dropArguments(
                MH_CHECK_MACRO_ARGS, 2,
                JitExecState.class, abi.levelClass(), abi.entityClass(),
                double.class, double.class, double.class,
                float.class, float.class, int.class);
        this.activeGeneration = new CompilationGeneration<>(
                generationSeq.incrementAndGet(),
                new SwitchPoint(),
                Objects.requireNonNull(initialProvider, "initialProvider"),
                Objects.requireNonNull(fallbackInvoker, "fallbackInvoker"));
    }

    private static int defaultTier2ClusterThreshold() {
        String prop = System.getProperty(TIER2_CLUSTER_THRESHOLD_SYS_PROP);
        if (prop != null && !prop.isBlank()) {
            try {
                return Integer.parseInt(prop.trim());
            } catch (NumberFormatException ignored) {
                // Fall back to default
            }
        }
        return DEFAULT_TIER2_CLUSTER_THRESHOLD;
    }

    // ---- Configuration & Telemetry ----

    public RuntimeConfig config() { return config; }
    public RuntimeAbiSpec abi() { return abi; }
    public boolean isEnabled() { return enabled; }
    public void setEnabled(boolean enabled) {
        synchronized (installLock) {
            this.enabled = enabled;
            if (closed) return;
            CompilationGeneration<L, E> gen = this.activeGeneration;
            long genId = gen.generationId();
            boolean spValid = !gen.switchPoint().hasBeenInvalidated();
            List<MutableCallSite> toSync = null;
            for (FunctionSlot slot : plainSlots.values()) {
                if (!enabled) {
                    slot.plainCallSlot.activeEntry = null;
                    if (slot.callSiteLinked) {
                        slot.callSite.setTarget(boundPlainTrampoline(slot.id));
                        if (toSync == null) toSync = new ArrayList<>();
                        toSync.add(slot.callSite);
                    }
                } else if (spValid) {
                    CompiledSlotState cs = slot.compiledState;
                    Tier cur = slot.tier.get();
                    if (cs != null
                            && cs.generationId() == genId
                            && (cur == Tier.TIER_1_COMPILED || cur == Tier.TIER_2_SPECIALIZED)
                            && !hasObjectiveChangedSince(cs.assumedDummyObjectives(), cs.objSnapStamp())) {
                        slot.plainCallSlot.activeEntry = shouldDeferArmingPlainSlot(slot, genId, cs, cur)
                                ? null : cs.plainEntry();
                        if (slot.callSiteLinked) {
                            slot.callSite.setTarget(buildPlainCallSiteTarget(slot, genId, cs.loadedClass()));
                            if (toSync == null) toSync = new ArrayList<>();
                            toSync.add(slot.callSite);
                        }
                    }
                }
            }
            for (FunctionSlot slot : macroSlots.values()) {
                slot.macroInterceptorState = null;
                if (!enabled) {
                    slot.directMacroOverrideGenId = -1L;
                    slot.callSite.setTarget(boundMacroTrampoline(slot));
                    if (toSync == null) toSync = new ArrayList<>();
                    toSync.add(slot.callSite);
                } else if (spValid) {
                    restoreMacroSlotCallSiteLocked(slot, gen);
                    if (toSync == null) toSync = new ArrayList<>();
                    toSync.add(slot.callSite);
                }
            }
            if (toSync != null) {
                MutableCallSite.syncAll(toSync.toArray(new MutableCallSite[0]));
            }
        }
    }
    public boolean isClosed() { return closed; }
    public int asyncCompileOpThreshold() { return asyncCompileOpThreshold; }
    public void setAsyncCompileOpThreshold(int threshold) { this.asyncCompileOpThreshold = Math.max(0, threshold); }
    public int tier2ClusterThreshold() { return tier2ClusterThreshold; }
    public void setTier2ClusterThreshold(int threshold) { this.tier2ClusterThreshold = threshold; }

    public long reloadGeneration() { return activeGeneration.generationId(); }
    public SwitchPoint currentSwitchPoint() { return activeGeneration.switchPoint(); }
    public int reloadCount() { return reloadCount.get(); }
    public int assumptionInvalidationCount() { return assumptionInvalidationCount.get(); }
    public int compiledCount() { return compiledCount.get(); }
    public int compileFailures() { return compileFailures.get(); }
    public int executionFailures() { return executionFailures.get(); }
    public int tier2HotSwapCount() { return tier2HotSwapCount.get(); }
    public int tier2ClusterCompiledCount() { return tier2ClusterCompiledCount.get(); }
    public int tier2ClusterDemoteCount() { return tier2ClusterDemoteCount.get(); }
    public boolean isClusterSlot(ResourceId id) {
        if (id == null || closed) return false;
        FunctionSlot slot = plainSlots.get(id);
        if (slot == null) return false;
        CompiledSlotState cs = slot.compiledState;
        return cs != null && cs.isCluster() && cs.generationId() == activeGeneration.generationId()
                && !activeGeneration.switchPoint().hasBeenInvalidated();
    }
    public int pendingAsyncCompiles() { return pendingAsyncCompiles.get(); }
    public int queuedAsyncCompiles() { return compileQueue.size(); }
    public long asyncCompilesCompleted() { return asyncCompilesCompleted.get(); }
    public long asyncCompilesDiscarded() { return asyncCompilesDiscarded.get(); }
    public long batchCompiledCallees() { return batchCompiledCallees.get(); }
    public long totalCompileNanos() { return totalCompileNanos.get(); }
    public int plainSlotCount() { return plainSlots.size(); }
    public int macroSlotCount() { return macroSlots.size(); }
    public int tagCallSiteCount() { return tagCallSites.size(); }

    public Tier tierOf(ResourceId id, boolean isMacro) {
        FunctionSlot slot = (isMacro ? macroSlots : plainSlots).get(id);
        return slot == null ? Tier.TIER_0_FALLBACK : slot.tier();
    }

    public Tier tierOf(ResourceId id) {
        FunctionSlot slot = plainSlots.get(id);
        if (slot != null) return slot.tier();
        slot = macroSlots.get(id);
        return slot == null ? Tier.TIER_0_FALLBACK : slot.tier();
    }

    public long invocationCount(ResourceId id, boolean isMacro) {
        FunctionSlot slot = (isMacro ? macroSlots : plainSlots).get(id);
        return slot == null ? 0L : slot.invocations();
    }

    public HiddenClassLoader.LoadedClass loadedClass(ResourceId id, boolean isMacro) {
        FunctionSlot slot = (isMacro ? macroSlots : plainSlots).get(id);
        if (slot == null) return null;
        CompiledSlotState cs = slot.compiledState;
        CompilationGeneration<L, E> gen = this.activeGeneration;
        return (cs != null && cs.generationId() == gen.generationId()
                && !gen.switchPoint().hasBeenInvalidated()
                && !hasObjectiveChangedSince(cs))
                ? cs.loadedClass() : null;
    }

    public HiddenClassLoader.LoadedClass loadedClass(ResourceId id) {
        HiddenClassLoader.LoadedClass lc = loadedClass(id, false);
        return lc != null ? lc : loadedClass(id, true);
    }

    /**
     * Returns the authoritative compiled {@link MacroParamSchema} list for structured macro {@code fnId}
     * from the active generation's {@link CompiledSlotState}, or {@code null} if {@code fnId} is not
     * compiled in the active generation.
     */
    public List<MacroParamSchema> compiledMacroParams(ResourceId fnId) {
        if (fnId == null || closed) return null;
        CompilationGeneration<L, E> gen = this.activeGeneration;
        if (gen.switchPoint().hasBeenInvalidated()) return null;
        FunctionSlot slot = macroSlots.get(fnId);
        if (slot == null) return null;
        CompiledSlotState cs = slot.compiledState;
        if (cs == null || cs.generationId() != gen.generationId()
                || hasObjectiveChangedSince(cs)) {
            return null;
        }
        return cs.macroParams();
    }

    /**
     * Returns the live {@link FunctionSlot} for {@code fnId} if it is currently compiled
     * ({@link Tier#TIER_1_COMPILED} or {@link Tier#TIER_2_SPECIALIZED}) in the active generation,
     * or {@code null} otherwise.
     */
    public FunctionSlot getCompiledSlot(ResourceId fnId, boolean isMacro) {
        if (fnId == null || closed) return null;
        CompilationGeneration<L, E> gen = this.activeGeneration;
        if (gen.switchPoint().hasBeenInvalidated()) return null;
        FunctionSlot slot = (isMacro ? macroSlots : plainSlots).get(fnId);
        if (slot == null) return null;
        Tier cur = slot.tier.get();
        if (cur != Tier.TIER_1_COMPILED && cur != Tier.TIER_2_SPECIALIZED) return null;
        CompiledSlotState cs = slot.compiledState;
        return (cs != null
                && cs.generationId() == gen.generationId()
                && !hasObjectiveChangedSince(cs)) ? slot : null;
    }

    void setAsyncCompileTestHook(Runnable hook) { this.asyncCompileTestHook = hook; }
    void setSyncCompileTestHook(Runnable hook) { this.syncCompileTestHook = hook; }
    void setBeforeAsyncSubmitTestHook(Runnable hook) { this.beforeAsyncSubmitTestHook = hook; }

    FunctionSlot slotForTest(ResourceId fnId, boolean isMacro) {
        return (isMacro ? macroSlots : plainSlots).get(fnId);
    }

    Object snapshotCompiledStateForTest(FunctionSlot slot) {
        return slot != null ? slot.compiledState : null;
    }

    void restoreCompiledStateForTest(FunctionSlot slot, Object savedState, Tier tier) {
        slot.compiledState = (CompiledSlotState) savedState;
        slot.tier.set(tier);
    }

    /**
     * Test-only helper to install a pre-built {@link HiddenClassLoader.LoadedClass} directly into a
     * function slot with an atomic {@link CompiledSlotState} and pre-adapted {@code erasedEntryHandle}.
     */
    public FunctionSlot installCompiledSlotForTest(
            ResourceId fnId,
            boolean isMacro,
            HiddenClassLoader.LoadedClass loaded,
            List<MacroParamSchema> macroParams
    ) {
        if (closed) {
            throw new IllegalStateException("TieredCallSiteRuntime is closed");
        }
        FunctionSlot slot = getOrCreateSlot(fnId, isMacro);
        List<MacroParamSchema> paramsSnapshot = macroParams != null ? List.copyOf(macroParams) : List.of();
        MethodHandle erased = loaded.entryHandle()
                .asType(isMacro ? ERASED_MACRO_MT : ERASED_PLAIN_MT);
        MethodHandle adapted = loaded.entryHandle().asType(slot.callSite.type());
        synchronized (installLock) {
            if (closed) {
                throw new IllegalStateException("TieredCallSiteRuntime is closed");
            }
            CompilationGeneration<L, E> gen = this.activeGeneration;
            loaded.bindFaultToken(new FaultToken(slot, gen.generationId(), false));
            slot.activeCompileToken = compileTokenSeq.incrementAndGet();
            CompiledSlotState cs = new CompiledSlotState(
                    gen.generationId(), objectiveChangeSeq.get(), loaded, paramsSnapshot, erased, Set.of());
            slot.compiledState = cs;
            slot.tier.set(Tier.TIER_1_COMPILED);
            slot.callSiteLinked = true;
            if (!isMacro) {
                slot.plainCallSlot.activeEntry = enabled ? loaded.plainEntry() : null;
            }
            MethodHandle fallback = isMacro ? boundMacroTrampoline(slot) : boundPlainTrampoline(fnId);
            MethodHandle checked = loaded.checkedEntryHandle();
            MethodHandle guardedEntry = (checked != null)
                    ? checked.asType(slot.callSite.type())
                    : MethodHandles.catchException(
                            adapted, Throwable.class,
                            MethodHandles.insertArguments(MH_ON_CALLEE_EX, 0, this, slot, gen.generationId()));
            MethodHandle targetHandle = isMacro
                    ? MethodHandles.guardWithTest(
                            MethodHandles.insertArguments(adaptedCheckMacroArgsBase, 0, gen.provider(), paramsSnapshot),
                            guardedEntry, fallback)
                    : guardedEntry;
            slot.callSite.setTarget(enabled ? targetHandle : fallback);
            MutableCallSite.syncAll(new MutableCallSite[]{slot.callSite});
            installLock.notifyAll();
        }
        return slot;
    }

    // ---- Pooled JitExecState Lifecycle (ADR-7: Mandatory scrub() on Release, Zero ThreadLocal Leaks) ----

    public JitExecState borrowState() {
        JitExecState st = statePool.pollFirst();
        if (st != null) {
            statePoolSize.decrementAndGet();
            return st;
        }
        return new JitExecState();
    }

    public void releaseState(JitExecState state) {
        if (state == null) return;
        int max = config.statePoolMaxSize();
        if (closed || max <= 0) {
            state.releaseAll();
            return;
        }
        if (statePoolSize.incrementAndGet() <= max) {
            state.scrub();
            statePool.addFirst(state);
            if (closed) {
                drainStatePool();
            }
        } else {
            statePoolSize.decrementAndGet();
            state.releaseAll();
        }
    }

    private void drainStatePool() {
        JitExecState st;
        while ((st = statePool.pollFirst()) != null) {
            statePoolSize.decrementAndGet();
            st.releaseAll();
        }
    }

    // ---- CallSiteResolver (Race-Free & Generation-Scoped under installLock) ----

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
        FunctionSlot slot = getOrCreateSlot(target, false);
        ensurePlainCallSiteLinked(slot);
        return slot.callSite;
    }

    @Override
    public MutableCallSite resolveMacroCallSite(ResourceId target) {
        return getOrCreateSlot(target, true).callSite;
    }

    @Override
    public MutableCallSite resolveTagCallSite(ResourceId tagId) {
        if (closed) {
            return ephemeralTagCallSite(tagId);
        }
        MutableCallSite existing = tagCallSites.get(tagId);
        if (existing != null) return existing;
        synchronized (installLock) {
            if (closed) {
                return ephemeralTagCallSite(tagId);
            }
            existing = tagCallSites.get(tagId);
            if (existing != null) return existing;
            MutableCallSite mcs = new MutableCallSite(abi.plainMethodType());
            mcs.setTarget(boundTagHandle(tagId));
            tagCallSites.put(tagId, mcs);
            return mcs;
        }
    }

    private CallSiteResolver resolverForGeneration(CompilationGeneration<L, E> gen) {
        return new CallSiteResolver() {
            @Override
            public boolean supportsPlainCallSlots() {
                return true;
            }

            @Override
            public PlainCallSlot resolvePlainCallSlot(ResourceId target) {
                FunctionSlot slot = getOrCreateSlotForGeneration(target, false, gen);
                return slot != null ? slot.plainCallSlot : ephemeralPlainCallSlot(target);
            }

            @Override
            public MutableCallSite resolveDirectCallSite(ResourceId target) {
                FunctionSlot slot = getOrCreateSlotForGeneration(target, false, gen);
                if (slot == null) {
                    return ephemeralSlotCallSite(target, false);
                }
                ensurePlainCallSiteLinked(slot);
                return slot.callSite;
            }

            @Override
            public MutableCallSite resolveMacroCallSite(ResourceId target) {
                FunctionSlot slot = getOrCreateSlotForGeneration(target, true, gen);
                return slot != null ? slot.callSite : ephemeralSlotCallSite(target, true);
            }

            @Override
            public MutableCallSite resolveTagCallSite(ResourceId tagId) {
                return resolveTagCallSiteForGeneration(tagId, gen);
            }
        };
    }

    private void ensurePlainCallSiteLinked(FunctionSlot slot) {
        if (slot == null || slot.isMacro || slot.callSiteLinked) {
            return;
        }
        synchronized (installLock) {
            if (slot.callSiteLinked) return;
            slot.callSiteLinked = true;
            if (closed || !enabled) return;
            CompilationGeneration<L, E> gen = this.activeGeneration;
            CompiledSlotState cs = slot.compiledState;
            Tier cur = slot.tier.get();
            if (cs != null
                    && cs.generationId() == gen.generationId()
                    && (cur == Tier.TIER_1_COMPILED || cur == Tier.TIER_2_SPECIALIZED)
                    && !gen.switchPoint().hasBeenInvalidated()
                    && !hasObjectiveChangedSince(cs.assumedDummyObjectives(), cs.objSnapStamp())) {
                slot.callSite.setTarget(buildPlainCallSiteTarget(slot, gen.generationId(), cs.loadedClass()));
                MutableCallSite.syncAll(new MutableCallSite[]{slot.callSite});
            }
        }
    }

    private MethodHandle buildPlainCallSiteTarget(
            FunctionSlot slot, long genId, HiddenClassLoader.LoadedClass loaded
    ) {
        MethodHandle checked = loaded.checkedEntryHandle();
        if (checked != null) {
            return checked.asType(slot.callSite.type());
        }
        return MethodHandles.catchException(
                loaded.entryHandle().asType(slot.callSite.type()),
                Throwable.class,
                MethodHandles.insertArguments(MH_ON_CALLEE_EX, 0, this, slot, genId));
    }

    private PlainCallSlot ephemeralPlainCallSlot(ResourceId id) {
        return new PlainCallSlot((st, l, e, x, y, z, yaw, pitch, fl) ->
                plainTrampoline(id, st, l, e, x, y, z, yaw, pitch, fl));
    }

    private MutableCallSite resolveTagCallSiteForGeneration(ResourceId tagId, CompilationGeneration<L, E> gen) {
        if (closed || activeGeneration.generationId() != gen.generationId()
                || gen.switchPoint().hasBeenInvalidated()) {
            return ephemeralTagCallSite(tagId);
        }
        MutableCallSite existing = tagCallSites.get(tagId);
        if (existing != null) return existing;
        synchronized (installLock) {
            if (closed || this.activeGeneration.generationId() != gen.generationId()
                    || gen.switchPoint().hasBeenInvalidated()) {
                return ephemeralTagCallSite(tagId);
            }
            existing = tagCallSites.get(tagId);
            if (existing != null) return existing;
            MutableCallSite mcs = new MutableCallSite(abi.plainMethodType());
            mcs.setTarget(boundTagHandle(tagId));
            tagCallSites.put(tagId, mcs);
            return mcs;
        }
    }

    private FunctionSlot newFunctionSlot(ResourceId id, boolean isMacro, MethodType mt) {
        return new FunctionSlot(id, isMacro, mt, isMacro ? null : slot ->
                (st, l, e, x, y, z, yaw, pitch, fl) ->
                        dispatchPlainSlotSlow(slot, st, l, e, x, y, z, yaw, pitch, fl));
    }

    private MutableCallSite ephemeralSlotCallSite(ResourceId id, boolean isMacro) {
        MethodType mt = isMacro ? abi.macroMethodType() : abi.plainMethodType();
        if (isMacro) {
            FunctionSlot detached = newFunctionSlot(id, true, mt);
            detached.callSite.setTarget(boundMacroTrampoline(detached));
            return detached.callSite;
        }
        MutableCallSite mcs = new MutableCallSite(mt);
        mcs.setTarget(boundPlainTrampoline(id));
        return mcs;
    }

    private MutableCallSite ephemeralTagCallSite(ResourceId tagId) {
        MutableCallSite mcs = new MutableCallSite(abi.plainMethodType());
        mcs.setTarget(boundTagHandle(tagId));
        return mcs;
    }

    private FunctionSlot getOrCreateSlot(ResourceId id, boolean isMacro) {
        if (closed) {
            MethodType mt = isMacro ? abi.macroMethodType() : abi.plainMethodType();
            FunctionSlot detached = newFunctionSlot(id, isMacro, mt);
            detached.callSite.setTarget(isMacro ? boundMacroTrampoline(detached) : boundPlainTrampoline(id));
            return detached;
        }
        Map<ResourceId, FunctionSlot> map = isMacro ? macroSlots : plainSlots;
        FunctionSlot existing = map.get(id);
        if (existing != null) return existing;
        synchronized (installLock) {
            if (closed) {
                MethodType mt = isMacro ? abi.macroMethodType() : abi.plainMethodType();
                FunctionSlot detached = newFunctionSlot(id, isMacro, mt);
                detached.callSite.setTarget(isMacro ? boundMacroTrampoline(detached) : boundPlainTrampoline(id));
                return detached;
            }
            existing = map.get(id);
            if (existing != null) return existing;
            MethodType mt = isMacro ? abi.macroMethodType() : abi.plainMethodType();
            FunctionSlot slot = newFunctionSlot(id, isMacro, mt);
            MethodHandle tramp = isMacro ? boundMacroTrampoline(slot) : boundPlainTrampoline(id);
            slot.callSite.setTarget(tramp);
            map.put(id, slot);
            return slot;
        }
    }

    private FunctionSlot getOrCreateSlotForGeneration(
            ResourceId id,
            boolean isMacro,
            CompilationGeneration<L, E> gen
    ) {
        if (closed || this.activeGeneration.generationId() != gen.generationId()
                || gen.switchPoint().hasBeenInvalidated()) {
            return null;
        }
        Map<ResourceId, FunctionSlot> map = isMacro ? macroSlots : plainSlots;
        FunctionSlot existing = map.get(id);
        if (existing != null) return existing;
        synchronized (installLock) {
            if (closed || this.activeGeneration.generationId() != gen.generationId()
                    || gen.switchPoint().hasBeenInvalidated()) {
                return null;
            }
            existing = map.get(id);
            if (existing != null) return existing;
            MethodType mt = isMacro ? abi.macroMethodType() : abi.plainMethodType();
            FunctionSlot slot = newFunctionSlot(id, isMacro, mt);
            MethodHandle tramp = isMacro ? boundMacroTrampoline(slot) : boundPlainTrampoline(id);
            slot.callSite.setTarget(tramp);
            map.put(id, slot);
            return slot;
        }
    }

    private MethodHandle boundPlainTrampoline(ResourceId id) {
        return MH_PLAIN_TRAMPOLINE.bindTo(this).bindTo(id).asType(abi.plainMethodType());
    }

    private MethodHandle boundMacroTrampoline(FunctionSlot slot) {
        return MH_MACRO_TRAMPOLINE.bindTo(this).bindTo(slot).asType(abi.macroMethodType());
    }

    private MethodHandle boundTagHandle(ResourceId tagId) {
        return MH_TAG_DISPATCH.bindTo(this).bindTo(tagId).asType(abi.plainMethodType());
    }

    public MethodHandle dynamicInvoker(ResourceId fnId, boolean isMacro) {
        FunctionSlot slot = getOrCreateSlot(fnId, isMacro);
        if (!isMacro) {
            ensurePlainCallSiteLinked(slot);
        }
        return slot.callSite.dynamicInvoker();
    }

    public MethodHandle dynamicInvoker(ResourceId fnId) {
        return dynamicInvoker(fnId, false);
    }

    // ---- Entry Execution API (3-State ExecOutcome) ----

    public ExecOutcome tryExecute(
            ResourceId fnId,
            JitExecState state,
            L level,
            E executor,
            double x, double y, double z,
            float yaw, float pitch,
            int ctxFlags
    ) {
        return tryExecuteInternal(fnId, false, state, level, executor, x, y, z, yaw, pitch, ctxFlags, null, null, -1L);
    }

    public ExecOutcome tryExecuteMacro(
            ResourceId fnId,
            JitExecState state,
            L level,
            E executor,
            double x, double y, double z,
            float yaw, float pitch,
            int ctxFlags,
            Object[] macroArgs
    ) {
        return tryExecuteInternal(fnId, true, state, level, executor, x, y, z, yaw, pitch, ctxFlags, macroArgs, null, -1L);
    }

    /**
     * Backward-compatible overload: without an expected {@link MacroParamSchema} snapshot, this
     * delegates to full {@code validateMacroArgs} so `/reload` schema changes with matching arity
     * can never cause {@code ClassCastException} or swapped arguments. Prefer
     * {@link #tryExecuteMacroPrevalidated(ResourceId, JitExecState, Object, Object, double, double, double, float, float, int, Object[], List)}.
     */
    public ExecOutcome tryExecuteMacroPrevalidated(
            ResourceId fnId,
            JitExecState state,
            L level,
            E executor,
            double x, double y, double z,
            float yaw, float pitch,
            int ctxFlags,
            Object[] macroArgs
    ) {
        return tryExecuteInternal(fnId, true, state, level, executor, x, y, z, yaw, pitch, ctxFlags, macroArgs, null, -1L);
    }

    /**
     * Executes structured macro {@code fnId} when the caller has already strictly validated and bound
     * {@code macroArgs} against {@code expectedMacroParams}. Skips redundant per-call
     * {@code validateMacroArgs} ONLY when {@code expectedMacroParams} matches the compiled slot's
     * active {@link MacroParamSchema} list (fast-path reference equality or structural equality on
     * parameter names, types, and order) and {@code macroArgs.length} matches; otherwise returns
     * {@link ExecOutcome#PRE_EXEC_FALLBACK} immediately so swapped-arg `/reload` schemas can never run.
     */
    public ExecOutcome tryExecuteMacroPrevalidated(
            ResourceId fnId,
            JitExecState state,
            L level,
            E executor,
            double x, double y, double z,
            float yaw, float pitch,
            int ctxFlags,
            Object[] macroArgs,
            List<MacroParamSchema> expectedMacroParams
    ) {
        return tryExecuteInternal(fnId, true, state, level, executor, x, y, z, yaw, pitch, ctxFlags,
                macroArgs, expectedMacroParams, -1L);
    }

    public ExecOutcome tryExecuteMacroPrevalidated(
            ResourceId fnId,
            JitExecState state,
            L level,
            E executor,
            double x, double y, double z,
            float yaw, float pitch,
            int ctxFlags,
            Object[] macroArgs,
            List<MacroParamSchema> expectedMacroParams,
            long expectedGenerationId
    ) {
        return tryExecuteInternal(fnId, true, state, level, executor, x, y, z, yaw, pitch, ctxFlags,
                macroArgs, expectedMacroParams, expectedGenerationId);
    }

    /**
     * Direct lock-free execution of an already-resolved compiled {@link FunctionSlot}, skipping
     * {@code ConcurrentHashMap<ResourceId, FunctionSlot>} lookups on hot indirect/dynamic dispatch.
     * Returns {@link ExecOutcome#PRE_EXEC_FALLBACK} immediately if the slot is not compiled for
     * the active generation or has been invalidated/deoptimized.
     */
    public ExecOutcome tryExecuteCompiledSlot(
            FunctionSlot slot,
            JitExecState state,
            L level,
            E executor,
            double x, double y, double z,
            float yaw, float pitch,
            int ctxFlags,
            Object[] macroArgs,
            boolean argsPrevalidated
    ) {
        return tryExecuteCompiledSlot(slot, state, level, executor, x, y, z, yaw, pitch, ctxFlags,
                macroArgs, null, -1L);
    }

    public ExecOutcome tryExecuteCompiledSlot(
            FunctionSlot slot,
            JitExecState state,
            L level,
            E executor,
            double x, double y, double z,
            float yaw, float pitch,
            int ctxFlags,
            Object[] macroArgs,
            List<MacroParamSchema> expectedMacroParams
    ) {
        return tryExecuteCompiledSlot(slot, state, level, executor, x, y, z, yaw, pitch, ctxFlags,
                macroArgs, expectedMacroParams, -1L);
    }

    public ExecOutcome tryExecuteCompiledSlot(
            FunctionSlot slot,
            JitExecState state,
            L level,
            E executor,
            double x, double y, double z,
            float yaw, float pitch,
            int ctxFlags,
            Object[] macroArgs,
            List<MacroParamSchema> expectedMacroParams,
            long expectedGenerationId
    ) {
        if (!enabled || closed || slot == null || state == null) {
            return ExecOutcome.PRE_EXEC_FALLBACK;
        }
        CompilationGeneration<L, E> gen = this.activeGeneration;
        if (gen.switchPoint().hasBeenInvalidated()) {
            return ExecOutcome.PRE_EXEC_FALLBACK;
        }
        Tier cur = slot.tier.get();
        if (cur != Tier.TIER_1_COMPILED && cur != Tier.TIER_2_SPECIALIZED) {
            return ExecOutcome.PRE_EXEC_FALLBACK;
        }
        CompiledSlotState compiled = slot.compiledState;
        if (compiled == null
                || compiled.generationId() != gen.generationId()
                || (expectedGenerationId >= 0L && compiled.generationId() != expectedGenerationId)
                || hasObjectiveChangedSince(compiled)
                || this.activeGeneration.generationId() != gen.generationId()) {
            return ExecOutcome.PRE_EXEC_FALLBACK;
        }
        if (slot.isMacro) {
            if (macroArgs == null) {
                return ExecOutcome.PRE_EXEC_FALLBACK;
            }
            if (!validateMacroSchemaOrArgs(gen.provider(), compiled.macroParams(), expectedMacroParams, macroArgs)) {
                return ExecOutcome.PRE_EXEC_FALLBACK;
            }
        }
        if (state.remainingQuota <= 0) {
            return ExecOutcome.EXECUTED_OK;
        }
        if (!slot.isMacro && cur == Tier.TIER_1_COMPILED) {
            maybeScheduleTier2Cluster(slot, gen, compiled, state);
        }
        if (state.runtimeHost == null) {
            state.runtimeHost = this;
        }
        JitExecState.CalleeFaultHandler prevFaultHandler = state.calleeFaultHandler;
        state.calleeFaultHandler = this;
        int savedDepth = state.callDepth;
        final int savedSpillDepth = state.spillDepth;
        try {
            if (slot.isMacro) {
                CompiledMacroEntry entry = compiled.macroEntry();
                if (entry != null) {
                    entry.invoke(state, level, executor, x, y, z, yaw, pitch, ctxFlags, macroArgs);
                } else {
                    compiled.erasedEntryHandle().invokeExact(
                            state, (Object) level, (Object) executor, x, y, z, yaw, pitch, ctxFlags, macroArgs);
                }
            } else {
                CompiledPlainEntry entry = compiled.plainEntry();
                if (entry != null) {
                    entry.invoke(state, level, executor, x, y, z, yaw, pitch, ctxFlags);
                } else {
                    compiled.erasedEntryHandle().invokeExact(
                            state, (Object) level, (Object) executor, x, y, z, yaw, pitch, ctxFlags);
                }
            }
            return ExecOutcome.EXECUTED_OK;
        } catch (VirtualMachineError vme) {
            throw vme;
        } catch (CalleeExecutionFailure cef) {
            return ExecOutcome.MID_EXEC_FAILED;
        } catch (Throwable t) {
            if (isVerifyFailFastError(t)) {
                if (t instanceof RuntimeException re) throw re;
                if (t instanceof Error err) throw err;
            }
            executionFailures.incrementAndGet();
            if (compiled.isCluster()) {
                demoteFailedCluster(slot, gen.generationId());
            } else {
                invalidateFailedSlot(slot, gen.generationId());
                listener.onExecutionFailed(slot.id, gen.generationId(), t);
            }
            return ExecOutcome.MID_EXEC_FAILED;
        } finally {
            state.calleeFaultHandler = prevFaultHandler;
            state.callDepth = savedDepth;
            state.unwindLeakedSpillFrames(savedSpillDepth);
        }
    }

    private static boolean validateMacroSchemaOrArgs(
            LazyFunctionProvider provider,
            List<MacroParamSchema> compiledParams,
            List<MacroParamSchema> expectedParams,
            Object[] macroArgs
    ) {
        if (expectedParams != null) {
            if (macroArgs.length != compiledParams.size()) {
                return false;
            }
            return expectedParams == compiledParams || expectedParams.equals(compiledParams);
        }
        return provider.validateMacroArgs(compiledParams, macroArgs);
    }

    /**
     * Executes {@code fnId} in JIT if ready/promoted; falls back to {@link Tier0FallbackInvoker}
     * ONLY on {@link ExecOutcome#PRE_EXEC_FALLBACK} (NEVER double-executing on {@link ExecOutcome#MID_EXEC_FAILED}!).
     */
    public ExecOutcome executeOrFallback(
            ResourceId fnId,
            JitExecState state,
            L level,
            E executor,
            double x, double y, double z,
            float yaw, float pitch,
            int ctxFlags
    ) {
        ExecOutcome outcome = tryExecute(fnId, state, level, executor, x, y, z, yaw, pitch, ctxFlags);
        if (outcome == ExecOutcome.PRE_EXEC_FALLBACK) {
            activeGeneration.fallbackInvoker().invoke(
                    fnId, false, state, level, executor, x, y, z, yaw, pitch, ctxFlags, null);
        }
        return outcome;
    }

    /**
     * Executes structured macro {@code fnId} in JIT if ready/promoted; falls back to
     * {@link Tier0FallbackInvoker} ONLY on {@link ExecOutcome#PRE_EXEC_FALLBACK}.
     */
    public ExecOutcome executeMacroOrFallback(
            ResourceId fnId,
            JitExecState state,
            L level,
            E executor,
            double x, double y, double z,
            float yaw, float pitch,
            int ctxFlags,
            Object[] macroArgs
    ) {
        ExecOutcome outcome = tryExecuteMacro(fnId, state, level, executor, x, y, z, yaw, pitch, ctxFlags, macroArgs);
        if (outcome == ExecOutcome.PRE_EXEC_FALLBACK) {
            activeGeneration.fallbackInvoker().invoke(
                    fnId, true, state, level, executor, x, y, z, yaw, pitch, ctxFlags, macroArgs);
        }
        return outcome;
    }

    private ExecOutcome tryExecuteInternal(
            ResourceId fnId,
            boolean isMacro,
            JitExecState state,
            L level,
            E executor,
            double x, double y, double z,
            float yaw, float pitch,
            int ctxFlags,
            Object[] macroArgs,
            List<MacroParamSchema> expectedMacroParams,
            long expectedGenerationId
    ) {
        if (!enabled || closed || fnId == null || state == null) {
            return ExecOutcome.PRE_EXEC_FALLBACK;
        }
        for (int attempt = 0; attempt < 4; attempt++) {
            if (!enabled || closed) {
                return ExecOutcome.PRE_EXEC_FALLBACK;
            }
            CompilationGeneration<L, E> gen = this.activeGeneration;
            if (expectedGenerationId >= 0L && gen.generationId() != expectedGenerationId) {
                return ExecOutcome.PRE_EXEC_FALLBACK;
            }
            if (gen.switchPoint().hasBeenInvalidated()) {
                synchronized (installLock) {
                    // Wait for in-flight reload/deopt to finish publishing the next generation.
                }
                continue;
            }
            FunctionSlot slot = getOrCreateSlotForGeneration(fnId, isMacro, gen);
            if (slot == null) {
                continue;
            }
            Tier cur = slot.tier.get();

            if (cur == Tier.FAILED_FALLBACK || cur == Tier.TIER_1_COMPILING) {
                if (this.activeGeneration.generationId() != gen.generationId()
                        || gen.switchPoint().hasBeenInvalidated()) {
                    continue;
                }
                return ExecOutcome.PRE_EXEC_FALLBACK;
            }

            CompiledSlotState compiled = slot.compiledState;
            if (compiled != null
                    && (compiled.generationId() != gen.generationId()
                        || hasObjectiveChangedSince(compiled))) {
                synchronized (installLock) {
                    // Ensure any active reload/deopt holding installLock has finished resetting slots.
                }
                continue;
            }
            if (cur == Tier.TIER_0_FALLBACK || compiled == null) {
                long count = slot.invocations.incrementAndGet();
                if (count < config.tier1Threshold()) {
                    return ExecOutcome.PRE_EXEC_FALLBACK;
                }
                compiled = promoteLazy(slot, gen);
                if (compiled == null || compiled.generationId() != gen.generationId()
                        || hasObjectiveChangedSince(compiled)) {
                    if (this.activeGeneration.generationId() != gen.generationId()
                            || gen.switchPoint().hasBeenInvalidated()) {
                        continue;
                    }
                    return ExecOutcome.PRE_EXEC_FALLBACK;
                }
            }

            if (compiled.generationId() != gen.generationId()
                    || (expectedGenerationId >= 0L && compiled.generationId() != expectedGenerationId)
                    || gen.switchPoint().hasBeenInvalidated()
                    || this.activeGeneration.generationId() != gen.generationId()
                    || hasObjectiveChangedSince(compiled)) {
                continue;
            }

            if (isMacro) {
                if (macroArgs == null) {
                    return ExecOutcome.PRE_EXEC_FALLBACK;
                }
                if (!validateMacroSchemaOrArgs(gen.provider(), compiled.macroParams(), expectedMacroParams, macroArgs)) {
                    return ExecOutcome.PRE_EXEC_FALLBACK;
                }
            }
            if (state.remainingQuota <= 0) {
                return ExecOutcome.EXECUTED_OK;
            }
            if (!isMacro && cur == Tier.TIER_1_COMPILED) {
                maybeScheduleTier2Cluster(slot, gen, compiled, state);
            }

            if (state.runtimeHost == null) {
                state.runtimeHost = this;
            }
            JitExecState.CalleeFaultHandler prevFaultHandler = state.calleeFaultHandler;
            state.calleeFaultHandler = this;
            int savedDepth = state.callDepth;
            final int savedSpillDepth = state.spillDepth;
            try {
                if (isMacro) {
                    CompiledMacroEntry entry = compiled.macroEntry();
                    if (entry != null) {
                        entry.invoke(state, level, executor, x, y, z, yaw, pitch, ctxFlags, macroArgs);
                    } else {
                        compiled.erasedEntryHandle().invokeExact(
                                state, (Object) level, (Object) executor, x, y, z, yaw, pitch, ctxFlags, macroArgs);
                    }
                } else {
                    CompiledPlainEntry entry = compiled.plainEntry();
                    if (entry != null) {
                        entry.invoke(state, level, executor, x, y, z, yaw, pitch, ctxFlags);
                    } else {
                        compiled.erasedEntryHandle().invokeExact(
                                state, (Object) level, (Object) executor, x, y, z, yaw, pitch, ctxFlags);
                    }
                }
                return ExecOutcome.EXECUTED_OK;
            } catch (VirtualMachineError vme) {
                throw vme;
            } catch (CalleeExecutionFailure cef) {
                return ExecOutcome.MID_EXEC_FAILED;
            } catch (Throwable t) {
                if (isVerifyFailFastError(t)) {
                    if (t instanceof RuntimeException re) throw re;
                    if (t instanceof Error err) throw err;
                }
                executionFailures.incrementAndGet();
                if (compiled.isCluster()) {
                    demoteFailedCluster(slot, gen.generationId());
                } else {
                    invalidateFailedSlot(slot, gen.generationId());
                    listener.onExecutionFailed(fnId, gen.generationId(), t);
                }
                return ExecOutcome.MID_EXEC_FAILED;
            } finally {
                state.calleeFaultHandler = prevFaultHandler;
                state.callDepth = savedDepth;
                state.unwindLeakedSpillFrames(savedSpillDepth);
            }
        }
        return ExecOutcome.PRE_EXEC_FALLBACK;
    }

    // ---- Eager Sync Compilation & Tier-2 Atomic Hot-Swap ----

    public HiddenClassLoader.LoadedClass compileNow(ResourceId fnId) {
        return compileNow(fnId, false);
    }

    public HiddenClassLoader.LoadedClass compileNow(ResourceId fnId, boolean isMacro) {
        if (closed) {
            throw new IllegalStateException("TieredCallSiteRuntime is closed");
        }
        int objectiveRetries = 0;
        for (int attempt = 0; attempt < 16; attempt++) {
            if (closed) {
                throw new IllegalStateException("TieredCallSiteRuntime is closed");
            }
            CompilationGeneration<L, E> gen = this.activeGeneration;
            FunctionSlot slot = getOrCreateSlotForGeneration(fnId, isMacro, gen);
            if (slot == null) {
                continue;
            }
            synchronized (installLock) {
                if (closed) {
                    throw new IllegalStateException("TieredCallSiteRuntime is closed");
                }
                if (this.activeGeneration.generationId() != gen.generationId()
                        || gen.switchPoint().hasBeenInvalidated()) {
                    continue;
                }
                Tier cur = slot.tier.get();
                CompiledSlotState existing = slot.compiledState;
                if (existing != null && existing.generationId() == gen.generationId()
                        && !hasObjectiveChangedSince(existing.assumedDummyObjectives(), existing.objSnapStamp())
                        && (cur == Tier.TIER_1_COMPILED || cur == Tier.TIER_2_SPECIALIZED)) {
                    return existing.loadedClass();
                }
                if (cur == Tier.FAILED_FALLBACK) {
                    throw new IllegalStateException("Compilation previously failed for " + fnId);
                }
            }
            // Snapshot objective kinds BEFORE transitioning tier to TIER_1_COMPILING so any exception
            // thrown by snapshotObjectiveKinds() can NEVER wedge slot.tier in TIER_1_COMPILING!
            long objSnapStamp = objectiveChangeSeq.get();
            Map<String, ObjectiveKind> objKinds = gen.provider().snapshotObjectiveKinds();
            long compileToken;
            synchronized (installLock) {
                if (closed) {
                    throw new IllegalStateException("TieredCallSiteRuntime is closed");
                }
                if (this.activeGeneration.generationId() != gen.generationId()
                        || gen.switchPoint().hasBeenInvalidated()) {
                    continue;
                }
                Tier cur = slot.tier.get();
                CompiledSlotState existing = slot.compiledState;
                if (existing != null && existing.generationId() == gen.generationId()
                        && !hasObjectiveChangedSince(existing.assumedDummyObjectives(), existing.objSnapStamp())
                        && (cur == Tier.TIER_1_COMPILED || cur == Tier.TIER_2_SPECIALIZED)) {
                    return existing.loadedClass();
                }
                if (cur == Tier.FAILED_FALLBACK) {
                    throw new IllegalStateException("Compilation previously failed for " + fnId);
                }
                compileToken = compileTokenSeq.incrementAndGet();
                slot.activeCompileToken = compileToken;
                slot.compilingGeneration = gen.generationId();
                if (cur == Tier.TIER_0_FALLBACK) {
                    slot.tier.set(Tier.TIER_1_COMPILING);
                }
                // If cur == Tier.TIER_1_COMPILING (async compile already in-flight), compile
                // synchronously with a newer compileToken so the stale async compile discards cleanly!
            }
            InstallResult res = compileAndInstall(
                    slot, gen, objKinds, objSnapStamp, compileToken, Tier.TIER_1_COMPILED, false);
            if (res.state() != null) {
                return res.state().loadedClass();
            }
            if (res.objectiveChanged()) {
                if (++objectiveRetries < 4) {
                    continue;
                }
                throw new IllegalStateException("Concurrent scoreboard objective changes prevented compilation of " + fnId);
            }
            if (res.superseded()) {
                // Another concurrent sync compileNow / hotSwapTier2 / objective invalidation superseded
                // our token. Wait cleanly for that superseding compile to finish before retrying!
                synchronized (installLock) {
                    long deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                    while (!closed
                            && this.activeGeneration.generationId() == gen.generationId()
                            && !gen.switchPoint().hasBeenInvalidated()
                            && slot.compiledState == null
                            && slot.tier.get() == Tier.TIER_1_COMPILING) {
                        long remainingNanos = deadlineNanos - System.nanoTime();
                        if (remainingNanos <= 0L) {
                            break;
                        }
                        try {
                            installLock.wait(Math.min(50L, Math.max(1L, remainingNanos / 1_000_000L)));
                        } catch (InterruptedException ie) {
                            Thread.currentThread().interrupt();
                            break;
                        }
                    }
                    if (closed) {
                        throw new IllegalStateException("TieredCallSiteRuntime is closed");
                    }
                    CompiledSlotState raced = slot.compiledState;
                    if (raced != null && raced.generationId() == gen.generationId()
                            && this.activeGeneration.generationId() == gen.generationId()
                            && !hasObjectiveChangedSince(raced.assumedDummyObjectives(), raced.objSnapStamp())) {
                        return raced.loadedClass();
                    }
                    if (this.activeGeneration.generationId() == gen.generationId()
                            && slot.tier.get() == Tier.FAILED_FALLBACK) {
                        throw new IllegalStateException("Failed to compile " + fnId + " (missing, DYNAMIC_MACRO, or compile error)");
                    }
                }
                continue;
            }
            if (this.activeGeneration.generationId() == gen.generationId()) {
                // Another concurrent sync/Tier-2 compile may have superseded our token and succeeded cleanly.
                CompiledSlotState raced = slot.compiledState;
                if (raced != null && raced.generationId() == gen.generationId()
                        && !hasObjectiveChangedSince(raced.assumedDummyObjectives(), raced.objSnapStamp())) {
                    return raced.loadedClass();
                }
                throw new IllegalStateException("Failed to compile " + fnId + " (missing, DYNAMIC_MACRO, or compile error)");
            }
        }
        throw new IllegalStateException("Concurrent reload prevented compilation of " + fnId);
    }

    /**
     * Atomically hot-swaps a Tier-2 specialized {@link IrFunction} onto the existing {@link MutableCallSite}
     * via {@link MutableCallSite#setTarget} + {@link MutableCallSite#syncAll} without recompiling callers.
     */
    public HiddenClassLoader.LoadedClass hotSwapTier2(ResourceId fnId, IrFunction specializedFn) {
        Objects.requireNonNull(fnId, "fnId");
        Objects.requireNonNull(specializedFn, "specializedFn");
        if (closed) {
            throw new IllegalStateException("TieredCallSiteRuntime is closed");
        }
        boolean isMacro = specializedFn.kind() == FunctionKind.STRUCTURED_MACRO;
        CompilationGeneration<L, E> gen = this.activeGeneration;
        FunctionSlot slot = getOrCreateSlotForGeneration(fnId, isMacro, gen);
        if (slot == null) {
            return null;
        }
        long objSnapStamp = objectiveChangeSeq.get();
        Map<String, ObjectiveKind> objKinds = gen.provider().snapshotObjectiveKinds();
        IrPack basePack = gen.provider().loadClosurePack(fnId, isMacro, objKinds)
                .orElseGet(() -> {
                    IrPack.Builder b = IrPack.builder();
                    if (objKinds != null) {
                        for (Map.Entry<String, ObjectiveKind> e : objKinds.entrySet()) {
                            b.objectiveKind(e.getKey(), e.getValue());
                        }
                    }
                    return b.build();
                });
        IrPack.Builder mergedBuilder = basePack.toBuilder().addFunction(specializedFn);
        if (objKinds != null && basePack.objectiveKinds().isEmpty() && !objKinds.isEmpty()) {
            for (Map.Entry<String, ObjectiveKind> e : objKinds.entrySet()) {
                mergedBuilder.objectiveKind(e.getKey(), e.getValue());
            }
        }
        IrPack merged = mergedBuilder.build();

        long compileToken;
        synchronized (installLock) {
            if (closed || activeGeneration.generationId() != gen.generationId()
                    || gen.switchPoint().hasBeenInvalidated()) {
                return null;
            }
            compileToken = compileTokenSeq.incrementAndGet();
            slot.activeCompileToken = compileToken;
        }
        InstallResult res = compilePackAndInstall(
                slot, gen, merged, objSnapStamp, compileToken, Tier.TIER_2_SPECIALIZED, false);
        if (res.state() != null) {
            tier2HotSwapCount.incrementAndGet();
            return res.state().loadedClass();
        }
        return null;
    }

    // ---- Lazy Promotion (Sync vs Non-Blocking Async on Drainable Queue) ----

    /**
     * Submits a non-blocking background compilation for {@code fnId} without invoking or blocking
     * the calling thread. Used by server entrypoints when a hot function exceeds the synchronous
     * compile budget.
     *
     * @return {@code true} if an async compile task was submitted, {@code false} if already
     *         compiled/compiling/failed/missing/disabled.
     */
    public boolean requestAsyncCompile(ResourceId fnId, boolean isMacro) {
        if (!enabled || closed || fnId == null) {
            return false;
        }
        CompilationGeneration<L, E> gen = this.activeGeneration;
        if (gen.switchPoint().hasBeenInvalidated()) {
            return false;
        }
        FunctionSlot slot = getOrCreateSlotForGeneration(fnId, isMacro, gen);
        if (slot == null || slot.failedGeneration == gen.generationId()
                || slot.tier.get() != Tier.TIER_0_FALLBACK) {
            return false;
        }
        int estOps = gen.provider().estimateOpCount(slot.id);
        if (estOps < 0) {
            synchronized (installLock) {
                if (activeGeneration.generationId() == gen.generationId()) {
                    slot.failedGeneration = gen.generationId();
                    slot.tier.compareAndSet(Tier.TIER_0_FALLBACK, Tier.FAILED_FALLBACK);
                }
            }
            return false;
        }
        long objSnapStamp = objectiveChangeSeq.get();
        Map<String, ObjectiveKind> objKinds = gen.provider().snapshotObjectiveKinds();
        submitAsyncCompile(slot, gen, objKinds, objSnapStamp);
        return true;
    }

    private CompiledSlotState promoteLazy(FunctionSlot slot, CompilationGeneration<L, E> gen) {
        if (closed || slot.failedGeneration == gen.generationId()) {
            return null;
        }
        int estOps = gen.provider().estimateOpCount(slot.id);
        if (estOps < 0) {
            synchronized (installLock) {
                if (activeGeneration.generationId() == gen.generationId()) {
                    slot.failedGeneration = gen.generationId();
                    slot.tier.compareAndSet(Tier.TIER_0_FALLBACK, Tier.FAILED_FALLBACK);
                }
            }
            return null;
        }

        // Snapshot objective kinds STRICTLY on the calling/server thread!
        long objSnapStamp = objectiveChangeSeq.get();
        Map<String, ObjectiveKind> objKinds = gen.provider().snapshotObjectiveKinds();

        if (estOps > asyncCompileOpThreshold && !closed) {
            submitAsyncCompile(slot, gen, objKinds, objSnapStamp);
            return null;
        }

        // Small function (<= asyncCompileOpThreshold): compile synchronously
        Map<ResourceId, FunctionSlot> map = slot.isMacro ? macroSlots : plainSlots;
        long compileToken;
        synchronized (installLock) {
            if (closed || activeGeneration.generationId() != gen.generationId()
                    || map.get(slot.id) != slot
                    || slot.failedGeneration == gen.generationId()) {
                return null;
            }
            Tier cur = slot.tier.get();
            if (cur == Tier.TIER_1_COMPILED || cur == Tier.TIER_2_SPECIALIZED) {
                CompiledSlotState existing = slot.compiledState;
                return (existing != null && existing.generationId() == gen.generationId()
                        && !hasObjectiveChangedSince(existing.assumedDummyObjectives(), existing.objSnapStamp()))
                        ? existing : null;
            }
            if (!slot.tier.compareAndSet(Tier.TIER_0_FALLBACK, Tier.TIER_1_COMPILING)) {
                return null;
            }
            compileToken = compileTokenSeq.incrementAndGet();
            slot.activeCompileToken = compileToken;
            slot.compilingGeneration = gen.generationId();
        }
        return compileAndInstall(slot, gen, objKinds, objSnapStamp, compileToken, Tier.TIER_1_COMPILED, false).state();
    }

    private void submitAsyncCompile(
            FunctionSlot slot,
            CompilationGeneration<L, E> submittedGen,
            Map<String, ObjectiveKind> objKinds,
            long objSnapStamp
    ) {
        Runnable hook = this.beforeAsyncSubmitTestHook;
        if (hook != null) hook.run();
        if (closed) return;

        Map<ResourceId, FunctionSlot> map = slot.isMacro ? macroSlots : plainSlots;
        long compileToken;
        synchronized (installLock) {
            if (closed || activeGeneration.generationId() != submittedGen.generationId()) {
                return;
            }
            if (map.get(slot.id) != slot || slot.failedGeneration == submittedGen.generationId()) {
                return;
            }
            if (!slot.tier.compareAndSet(Tier.TIER_0_FALLBACK, Tier.TIER_1_COMPILING)) {
                return;
            }
            compileToken = compileTokenSeq.incrementAndGet();
            slot.activeCompileToken = compileToken;
            slot.compilingGeneration = submittedGen.generationId();
        }

        ThreadPoolExecutor exec = getOrCreateCompilerExecutor();
        if (exec == null || closed) {
            revertCompilingSlot(slot, submittedGen.generationId(), compileToken);
            return;
        }

        pendingAsyncCompiles.incrementAndGet();
        try {
            exec.execute(new CompileTask(submittedGen.generationId(), slot.id, () -> {
                try {
                    if (closed || activeGeneration.generationId() != submittedGen.generationId()
                            || slot.activeCompileToken != compileToken) {
                        asyncCompilesDiscarded.incrementAndGet();
                        listener.onCompileDiscarded(slot.id, submittedGen.generationId(), "superseded_before_start");
                        return;
                    }
                    compileAndInstall(slot, submittedGen, objKinds, objSnapStamp, compileToken, Tier.TIER_1_COMPILED, true);
                } finally {
                    finishPendingAsync();
                }
            }));
        } catch (RejectedExecutionException rejected) {
            revertCompilingSlot(slot, submittedGen.generationId(), compileToken);
            finishPendingAsync();
        }
    }

    private void revertCompilingSlot(FunctionSlot slot, long genId, long compileToken) {
        synchronized (installLock) {
            if (activeGeneration.generationId() == genId
                    && slot.compilingGeneration == genId
                    && slot.activeCompileToken == compileToken) {
                slot.tier.compareAndSet(Tier.TIER_1_COMPILING, Tier.TIER_0_FALLBACK);
            }
            installLock.notifyAll();
        }
    }

    private InstallResult compileAndInstall(
            FunctionSlot slot,
            CompilationGeneration<L, E> gen,
            Map<String, ObjectiveKind> objKinds,
            long objSnapStamp,
            long compileToken,
            Tier targetTier,
            boolean isAsync
    ) {
        boolean tokenSuperseded = !closed && activeGeneration.generationId() == gen.generationId()
                && slot.activeCompileToken != compileToken;
        if (closed || activeGeneration.generationId() != gen.generationId()
                || slot.activeCompileToken != compileToken) {
            if (isAsync) {
                asyncCompilesDiscarded.incrementAndGet();
                listener.onCompileDiscarded(slot.id, gen.generationId(), "superseded_before_load");
            }
            return new InstallResult(null, false, tokenSuperseded);
        }
        Optional<IrPack> rawPackOpt;
        try {
            rawPackOpt = gen.provider().loadClosurePack(slot.id, slot.isMacro, objKinds);
        } catch (VirtualMachineError vme) {
            revertCompilingSlot(slot, gen.generationId(), compileToken);
            throw vme;
        } catch (Throwable t) {
            boolean superseded = recordCompileFailure(slot, gen.generationId(), compileToken, targetTier, isAsync, t);
            if (isVerifyFailFastError(t)) {
                if (t instanceof RuntimeException re) throw re;
                if (t instanceof Error err) throw err;
            }
            return new InstallResult(null, false, superseded);
        }
        if (rawPackOpt.isEmpty()) {
            boolean superseded = false;
            synchronized (installLock) {
                if (!closed && activeGeneration.generationId() == gen.generationId()
                        && slot.activeCompileToken == compileToken) {
                    Tier cur = slot.tier.get();
                    if ((cur != Tier.TIER_1_COMPILED && cur != Tier.TIER_2_SPECIALIZED)
                            || slot.compiledState == null
                            || slot.compiledState.generationId() != gen.generationId()) {
                        slot.failedGeneration = gen.generationId();
                        slot.tier.set(Tier.FAILED_FALLBACK);
                    }
                    installLock.notifyAll();
                } else {
                    superseded = !closed && activeGeneration.generationId() == gen.generationId()
                            && slot.activeCompileToken != compileToken;
                    if (isAsync) {
                        asyncCompilesDiscarded.incrementAndGet();
                        listener.onCompileDiscarded(slot.id, gen.generationId(), "superseded_compile_token");
                    }
                }
            }
            return new InstallResult(null, false, superseded);
        }
        return compilePackAndInstall(slot, gen, rawPackOpt.get(), objSnapStamp, compileToken, targetTier, isAsync);
    }

    private InstallResult compilePackAndInstall(
            FunctionSlot slot,
            CompilationGeneration<L, E> gen,
            IrPack rawPack,
            long objSnapStamp,
            long compileToken,
            Tier targetTier,
            boolean isAsync
    ) {
        long t0 = System.nanoTime();
        listener.onCompileStarted(slot.id, gen.generationId(), isAsync);
        try {
            Set<String> assumedDummies = IrTraversal.collectAssumedDummyObjectives(rawPack, slot.id);
            AnalysisManager analyses = new AnalysisManager();
            boolean verifyIr = config.verifyIrOnCompile() || HiddenClassLoader.isGlobalVerifyEnabled();
            IrPack optPack = verifyIr
                    ? pipeline.runWithStats(rawPack, slot.id, analyses, true).pack()
                    : pipeline.runForFunction(rawPack, slot.id, analyses);
            IrFunction optFn = optPack.function(slot.id);
            if (optFn == null || optFn.kind() == FunctionKind.DYNAMIC_MACRO
                    || (optFn.kind() == FunctionKind.STRUCTURED_MACRO) != slot.isMacro) {
                boolean superseded = false;
                synchronized (installLock) {
                    if (!closed && activeGeneration.generationId() == gen.generationId()
                            && slot.activeCompileToken == compileToken) {
                        Tier cur = slot.tier.get();
                        if ((cur != Tier.TIER_1_COMPILED && cur != Tier.TIER_2_SPECIALIZED)
                                || slot.compiledState == null
                                || slot.compiledState.generationId() != gen.generationId()) {
                            slot.failedGeneration = gen.generationId();
                            slot.tier.set(Tier.FAILED_FALLBACK);
                        }
                        installLock.notifyAll();
                    } else {
                        superseded = !closed && activeGeneration.generationId() == gen.generationId()
                                && slot.activeCompileToken != compileToken;
                        if (isAsync) {
                            asyncCompilesDiscarded.incrementAndGet();
                            listener.onCompileDiscarded(slot.id, gen.generationId(), "superseded_compile_token");
                        }
                    }
                }
                return new InstallResult(null, false, superseded);
            }

            if (closed || activeGeneration.generationId() != gen.generationId()
                    || slot.activeCompileToken != compileToken) {
                boolean superseded = !closed && activeGeneration.generationId() == gen.generationId()
                        && slot.activeCompileToken != compileToken;
                if (isAsync) {
                    asyncCompilesDiscarded.incrementAndGet();
                    listener.onCompileDiscarded(slot.id, gen.generationId(), "superseded_after_opt");
                }
                return new InstallResult(null, false, superseded);
            }

            EffectAnalyzer effects = analyses.effects(optPack);
            ContextLivenessAnalysis liveness = analyses.contextLiveness(optPack);
            SelectorAliasAnalysis.SnapshotAnalysis snapshots =
                    SelectorAliasAnalysis.analyzeFunctionSnapshots(optFn, effects);
            McfBytecodeCompiler.CompiledArtifact artifact = compiler.compileFunction(
                    optFn, optPack, lowerer, effects, liveness, snapshots, resolverForGeneration(gen));

            if (verifyIr && artifact.lowered() != null) {
                IrVerifier.assertValid(artifact.lowered());
            }
            if (config.verifyBytecodeOnCompile() || HiddenClassLoader.isGlobalVerifyEnabled()) {
                HiddenClassLoader.verifyBytecode(artifact.bytecode(), abi.levelClass().getClassLoader());
            }

            if (closed || activeGeneration.generationId() != gen.generationId()
                    || gen.switchPoint().hasBeenInvalidated()
                    || slot.activeCompileToken != compileToken) {
                boolean superseded = !closed && activeGeneration.generationId() == gen.generationId()
                        && !gen.switchPoint().hasBeenInvalidated()
                        && slot.activeCompileToken != compileToken;
                if (isAsync) {
                    asyncCompilesDiscarded.incrementAndGet();
                    listener.onCompileDiscarded(slot.id, gen.generationId(), "superseded_after_codegen");
                }
                return new InstallResult(null, false, superseded);
            }

            MethodType mt = artifact.isMacro() ? abi.macroMethodType() : abi.plainMethodType();
            ConstPool linkedConstPool = artifact.constPool().map(config.constPoolLinker());
            HiddenClassLoader.LoadedClass loaded = HiddenClassLoader.defineHidden(
                    artifact.bytecode(), linkedConstPool, artifact.entryMethodName(), mt);
            List<MacroParamSchema> paramsSnapshot = List.copyOf(optFn.params());
            MethodHandle erasedHandle = loaded.entryHandle()
                    .asType(artifact.isMacro() ? ERASED_MACRO_MT : ERASED_PLAIN_MT);
            CompiledSlotState newState = new CompiledSlotState(
                    gen.generationId(), objSnapStamp, loaded, paramsSnapshot, erasedHandle, assumedDummies);

            // Async closure batching: speculatively compile remaining non-inlined plain callees already
            // present in rawPack so root + callees install together under ONE MutableCallSite.syncAll!
            List<PendingBatchInstall> batchInstalls = null;
            if (isAsync
                    && targetTier == Tier.TIER_1_COMPILED
                    && rawPack.functions().size() > 1) {
                batchInstalls = compileClosureCalleesBatch(
                        slot, gen, rawPack, analyses, optFn, artifact.lowered(), objSnapStamp, compileToken,
                        verifyIr, System.nanoTime());
            }

            if (isAsync) {
                Runnable hook = this.asyncCompileTestHook;
                if (hook != null) hook.run();
            } else {
                Runnable hook = this.syncCompileTestHook;
                if (hook != null) hook.run();
            }

            Map<ResourceId, FunctionSlot> map = slot.isMacro ? macroSlots : plainSlots;
            synchronized (installLock) {
                if (closed || activeGeneration.generationId() != gen.generationId()
                        || gen.switchPoint().hasBeenInvalidated()
                        || map.get(slot.id) != slot) {
                    if (isAsync) {
                        asyncCompilesDiscarded.incrementAndGet();
                        listener.onCompileDiscarded(slot.id, gen.generationId(), "superseded_before_install");
                    }
                    return new InstallResult(null, false, false);
                }
                if (slot.activeCompileToken != compileToken) {
                    if (isAsync) {
                        asyncCompilesDiscarded.incrementAndGet();
                        listener.onCompileDiscarded(slot.id, gen.generationId(), "superseded_compile_token");
                    }
                    return new InstallResult(null, false, true);
                }
                if (hasObjectiveChangedSince(assumedDummies, objSnapStamp)) {
                    if (slot.compilingGeneration == gen.generationId()) {
                        slot.tier.compareAndSet(Tier.TIER_1_COMPILING, Tier.TIER_0_FALLBACK);
                    }
                    installLock.notifyAll();
                    if (isAsync) {
                        asyncCompilesDiscarded.incrementAndGet();
                        listener.onCompileDiscarded(slot.id, gen.generationId(), "objective_changed_during_compile");
                    }
                    return new InstallResult(null, true, false);
                }
                Tier cur = slot.tier.get();
                CompiledSlotState existing = slot.compiledState;
                boolean existingValid = existing != null
                        && existing.generationId() == gen.generationId()
                        && !hasObjectiveChangedSince(existing.assumedDummyObjectives(), existing.objSnapStamp());
                // Enforce strict tier precedence: TIER_1_COMPILED never downgrades TIER_2_SPECIALIZED
                // and deduplicates concurrent sync compileNow vs in-flight async compile cleanly!
                if (targetTier == Tier.TIER_1_COMPILED
                        && ((cur == Tier.TIER_2_SPECIALIZED && existingValid)
                            || (cur == Tier.TIER_1_COMPILED && existingValid))) {
                    installLock.notifyAll();
                    return new InstallResult(existing, false, false);
                }
                if (cur == Tier.FAILED_FALLBACK && targetTier != Tier.TIER_2_SPECIALIZED) {
                    installLock.notifyAll();
                    return new InstallResult(null, false, false);
                }

                loaded.bindFaultToken(new FaultToken(slot, gen.generationId(), false));
                boolean wasAlreadyCompiled = existingValid
                        && (cur == Tier.TIER_1_COMPILED || cur == Tier.TIER_2_SPECIALIZED);
                if (!artifact.isMacro()) {
                    slot.hasNonInlinedStaticCalls =
                            ClusterPlanner.hasNonInlinedStaticDirectCalls(artifact.lowered());
                }
                slot.compiledState = newState;
                slot.tier.set(targetTier);

                List<MutableCallSite> toSync = null;
                if (artifact.isMacro()) {
                    if (slot.directMacroOverrideGenId != gen.generationId()) {
                        MethodHandle fallback = boundMacroTrampoline(slot);
                        MethodHandle targetHandle = buildMacroCallSiteTarget(slot, gen, loaded, paramsSnapshot);
                        slot.callSite.setTarget(enabled ? targetHandle : fallback);
                        toSync = new ArrayList<>();
                        toSync.add(slot.callSite);
                    }
                } else {
                    slot.plainCallSlot.activeEntry =
                            (enabled && !shouldDeferArmingPlainSlot(slot, gen.generationId(), newState, targetTier))
                                    ? newState.plainEntry() : null;
                    if (slot.callSiteLinked) {
                        MethodHandle targetHandle = enabled
                                ? buildPlainCallSiteTarget(slot, gen.generationId(), loaded)
                                : boundPlainTrampoline(slot.id);
                        slot.callSite.setTarget(targetHandle);
                        toSync = new ArrayList<>();
                        toSync.add(slot.callSite);
                    }
                }

                List<PendingBatchInstall> installedBatch = null;
                if (batchInstalls != null && !batchInstalls.isEmpty()) {
                    installedBatch = new ArrayList<>(batchInstalls.size());
                    for (PendingBatchInstall item : batchInstalls) {
                        if (hasObjectiveChangedSince(item.state().assumedDummyObjectives(), objSnapStamp)) {
                            continue;
                        }
                        FunctionSlot depSlot = getOrCreateSlotForGeneration(item.fnId(), false, gen);
                        if (depSlot == null
                                || depSlot.failedGeneration == gen.generationId()
                                || depSlot.tier.get() != Tier.TIER_0_FALLBACK) {
                            continue;
                        }
                        item.loaded().bindFaultToken(new FaultToken(depSlot, gen.generationId(), false));
                        depSlot.activeCompileToken = compileTokenSeq.incrementAndGet();
                        depSlot.hasNonInlinedStaticCalls = item.hasNonInlinedStaticCalls();
                        depSlot.compiledState = item.state();
                        depSlot.tier.set(Tier.TIER_1_COMPILED);
                        depSlot.plainCallSlot.activeEntry =
                                (enabled && !shouldDeferArmingPlainSlot(depSlot, gen.generationId(), item.state(), Tier.TIER_1_COMPILED))
                                        ? item.state().plainEntry() : null;
                        if (depSlot.callSiteLinked) {
                            MethodHandle depTarget = enabled
                                    ? buildPlainCallSiteTarget(depSlot, gen.generationId(), item.loaded())
                                    : boundPlainTrampoline(depSlot.id);
                            depSlot.callSite.setTarget(depTarget);
                            if (toSync == null) toSync = new ArrayList<>();
                            toSync.add(depSlot.callSite);
                        }
                        installedBatch.add(item);
                    }
                }

                if (toSync != null && !toSync.isEmpty()) {
                    MutableCallSite.syncAll(toSync.toArray(new MutableCallSite[0]));
                }
                installLock.notifyAll();

                long elapsed = System.nanoTime() - t0;
                if (!wasAlreadyCompiled) {
                    compiledCount.incrementAndGet();
                }
                totalCompileNanos.addAndGet(elapsed);
                if (isAsync) asyncCompilesCompleted.incrementAndGet();
                listener.onCompileSucceeded(slot.id, gen.generationId(), isAsync, elapsed,
                        loaded.bytecodeSize(), artifact.methodCount());

                if (installedBatch != null && !installedBatch.isEmpty()) {
                    compiledCount.addAndGet(installedBatch.size());
                    batchCompiledCallees.addAndGet(installedBatch.size());
                    for (PendingBatchInstall item : installedBatch) {
                        listener.onCompileSucceeded(item.fnId(), gen.generationId(), isAsync,
                                item.elapsedNanos(), item.loaded().bytecodeSize(), item.methodCount());
                    }
                }
                return new InstallResult(newState, false, false);
            }
        } catch (VirtualMachineError vme) {
            revertCompilingSlot(slot, gen.generationId(), compileToken);
            throw vme;
        } catch (Throwable t) {
            boolean superseded = recordCompileFailure(slot, gen.generationId(), compileToken, targetTier, isAsync, t);
            if ((t instanceof IrVerifier.IrVerificationException || t instanceof AssertionError)
                    && HiddenClassLoader.isGlobalVerifyFailFast()) {
                if (t instanceof RuntimeException re) throw re;
                if (t instanceof Error err) throw err;
            }
            return new InstallResult(null, false, superseded);
        }
    }

    private List<PendingBatchInstall> compileClosureCalleesBatch(
            FunctionSlot rootSlot,
            CompilationGeneration<L, E> gen,
            IrPack rawPack,
            AnalysisManager sharedAnalyses,
            IrFunction rootOptFn,
            LoweredFunction rootLowered,
            long objSnapStamp,
            long rootCompileToken,
            boolean verifyIr,
            long batchStartNanos
    ) {
        Deque<ResourceId> queue = new ArrayDeque<>();
        Set<ResourceId> seen = new LinkedHashSet<>();
        seen.add(rootSlot.id);
        collectRemainingPlainCallees(rootOptFn, rootLowered, rawPack, seen, queue);
        if (queue.isEmpty()) {
            return null;
        }

        List<PendingBatchInstall> compiled = null;
        CallSiteResolver resolver = resolverForGeneration(gen);
        boolean verifyBytecode = config.verifyBytecodeOnCompile() || HiddenClassLoader.isGlobalVerifyEnabled();
        long genId = gen.generationId();

        while (!queue.isEmpty()) {
            if (compiled != null && compiled.size() >= MAX_BATCH_CLOSURE_CALLEES) {
                break;
            }
            if (System.nanoTime() - batchStartNanos >= BATCH_CLOSURE_BUDGET_NANOS) {
                break;
            }
            if (closed || activeGeneration.generationId() != genId
                    || gen.switchPoint().hasBeenInvalidated()
                    || rootSlot.activeCompileToken != rootCompileToken) {
                return null;
            }
            ResourceId depId = queue.poll();
            IrFunction depRaw = rawPack.function(depId);
            if (depRaw == null || depRaw.kind() != FunctionKind.PLAIN
                    || depRaw.totalOpCount() > MAX_BATCH_CALLEE_OPS) {
                continue;
            }
            FunctionSlot existingSlot = plainSlots.get(depId);
            if (existingSlot != null
                    && (existingSlot.failedGeneration == genId || existingSlot.tier.get() != Tier.TIER_0_FALLBACK)) {
                continue;
            }

            long depT0 = System.nanoTime();
            try {
                IrPack depRawPack = packHasCompleteDirectNeighborhood(rawPack, depId)
                        ? rawPack
                        : gen.provider().loadClosurePack(depId, false, rawPack.objectiveKinds()).orElse(rawPack);
                Set<String> depAssumed = IrTraversal.collectAssumedDummyObjectives(depRawPack, depId);
                if (hasObjectiveChangedSince(depAssumed, objSnapStamp)) {
                    continue;
                }
                IrPack depOptPack = verifyIr
                        ? pipeline.runWithStats(depRawPack, depId, sharedAnalyses, true).pack()
                        : pipeline.runForFunction(depRawPack, depId, sharedAnalyses);
                IrFunction depOptFn = depOptPack.function(depId);
                if (depOptFn == null || depOptFn.kind() != FunctionKind.PLAIN) {
                    continue;
                }
                EffectAnalyzer depEffects = sharedAnalyses.effects(depOptPack);
                ContextLivenessAnalysis depLiveness = sharedAnalyses.contextLiveness(depOptPack);
                SelectorAliasAnalysis.SnapshotAnalysis depSnapshots =
                        SelectorAliasAnalysis.analyzeFunctionSnapshots(depOptFn, depEffects);
                McfBytecodeCompiler.CompiledArtifact depArtifact = compiler.compileFunction(
                        depOptFn, depOptPack, lowerer, depEffects, depLiveness, depSnapshots, resolver);

                if (verifyIr && depArtifact.lowered() != null) {
                    IrVerifier.assertValid(depArtifact.lowered());
                }
                if (verifyBytecode) {
                    HiddenClassLoader.verifyBytecode(depArtifact.bytecode(), abi.levelClass().getClassLoader());
                }
                if (closed || activeGeneration.generationId() != genId
                        || gen.switchPoint().hasBeenInvalidated()
                        || rootSlot.activeCompileToken != rootCompileToken) {
                    return null;
                }

                ConstPool linkedCp = depArtifact.constPool().map(config.constPoolLinker());
                HiddenClassLoader.LoadedClass depLoaded = HiddenClassLoader.defineHidden(
                        depArtifact.bytecode(), linkedCp, depArtifact.entryMethodName(), abi.plainMethodType());
                MethodHandle depErased = depLoaded.entryHandle().asType(ERASED_PLAIN_MT);
                CompiledSlotState depState = new CompiledSlotState(
                        genId, objSnapStamp, depLoaded, List.of(), depErased, depAssumed);

                if (compiled == null) {
                    compiled = new ArrayList<>();
                }
                compiled.add(new PendingBatchInstall(
                        depId, depLoaded, depState,
                        ClusterPlanner.hasNonInlinedStaticDirectCalls(depArtifact.lowered()),
                        depArtifact.methodCount(), System.nanoTime() - depT0));
                collectRemainingPlainCallees(depOptFn, depArtifact.lowered(), rawPack, seen, queue);
            } catch (VirtualMachineError vme) {
                throw vme;
            } catch (Throwable t) {
                if (isVerifyFailFastError(t)) {
                    if (t instanceof RuntimeException re) throw re;
                    if (t instanceof Error err) throw err;
                }
                // Speculative batch callee compile failed: skip cleanly without affecting root compilation.
            }
        }
        return compiled;
    }

    private static void collectRemainingPlainCallees(
            IrFunction optFn,
            LoweredFunction lowered,
            IrPack rawPack,
            Set<ResourceId> seen,
            Deque<ResourceId> queue
    ) {
        if (lowered != null) {
            for (BasicBlock block : lowered.blocks()) {
                for (LoweredInst inst : block.instructions()) {
                    if (inst instanceof LoweredInst.CallInst ci) {
                        enqueuePlainCallee(ci.target(), rawPack, seen, queue);
                    }
                }
            }
            return;
        }
        if (optFn != null) {
            IrTraversal.forEachOp(optFn.body(), op -> {
                if (op instanceof com.mcfjit.ir.model.IrOp.Call call) {
                    enqueuePlainCallee(call.target(), rawPack, seen, queue);
                }
            });
        }
    }

    /**
     * Checks whether {@code pack} already contains every direct function and tag target referenced by
     * {@code fnId}. When a root-centered closure pack was truncated before a depth-2+ member's direct
     * callees (e.g. a {@code Callee.ParamMacro} whose authoritative {@code MacroParamSchema} lives
     * outside the root closure), non-root compilation loads a member-centered closure pack instead so
     * schema resolution, tag devirtualization, and effect analysis match standalone Tier-1 exactly.
     */
    private static boolean packHasCompleteDirectNeighborhood(IrPack pack, ResourceId fnId) {
        if (pack == null || fnId == null) {
            return false;
        }
        IrFunction fn = pack.function(fnId);
        if (fn == null) {
            return false;
        }
        boolean[] complete = new boolean[]{true};
        IrTraversal.forEachOp(fn.body(), op -> {
            if (!complete[0]) return;
            if (op instanceof com.mcfjit.ir.model.IrOp.Call call) {
                switch (call.target()) {
                    case Callee.Direct d -> {
                        if (pack.function(d.target()) == null) complete[0] = false;
                    }
                    case Callee.ParamMacro pm -> {
                        if (pack.function(pm.target()) == null) complete[0] = false;
                    }
                    case Callee.DynamicMacro dm -> {
                        if (pack.function(dm.target()) == null) complete[0] = false;
                    }
                    case Callee.Tag t -> {
                        if (!pack.isTagKnown(t.tagId())) {
                            complete[0] = false;
                        } else {
                            for (ResourceId tid : pack.tagTargets(t.tagId())) {
                                if (pack.function(tid) == null) {
                                    complete[0] = false;
                                    break;
                                }
                            }
                        }
                    }
                    case Callee.TagMacro tm -> {
                        if (!pack.isTagKnown(tm.tagId())) {
                            complete[0] = false;
                        } else {
                            for (ResourceId tid : pack.tagTargets(tm.tagId())) {
                                if (pack.function(tid) == null) {
                                    complete[0] = false;
                                    break;
                                }
                            }
                        }
                    }
                    case Callee.DynamicTarget ignored -> {}
                }
            }
        });
        return complete[0];
    }

    private static void enqueuePlainCallee(
            Callee target,
            IrPack rawPack,
            Set<ResourceId> seen,
            Deque<ResourceId> queue
    ) {
        if (target instanceof Callee.Direct d) {
            if (seen.add(d.target())) {
                queue.addLast(d.target());
            }
        } else if (target instanceof Callee.Tag t && rawPack.isTagKnown(t.tagId())) {
            for (ResourceId tid : rawPack.tagTargets(t.tagId())) {
                if (seen.add(tid)) {
                    queue.addLast(tid);
                }
            }
        }
    }

    private boolean recordCompileFailure(
            FunctionSlot slot, long genId, long compileToken, Tier targetTier, boolean isAsync, Throwable cause
    ) {
        boolean owned;
        boolean superseded = false;
        synchronized (installLock) {
            owned = !closed && activeGeneration.generationId() == genId && slot.activeCompileToken == compileToken;
            if (owned) {
                compileFailures.incrementAndGet();
                Tier cur = slot.tier.get();
                if ((cur != Tier.TIER_1_COMPILED && cur != Tier.TIER_2_SPECIALIZED)
                        || slot.compiledState == null
                        || slot.compiledState.generationId() != genId) {
                    slot.failedGeneration = genId;
                    slot.tier.set(Tier.FAILED_FALLBACK);
                }
                installLock.notifyAll();
            } else {
                superseded = !closed && activeGeneration.generationId() == genId
                        && slot.activeCompileToken != compileToken;
                if (isAsync) {
                    asyncCompilesDiscarded.incrementAndGet();
                    listener.onCompileDiscarded(slot.id, genId, "superseded_compile_token");
                }
            }
        }
        if (owned) {
            listener.onCompileFailed(slot.id, genId, isAsync, cause);
        }
        return superseded;
    }

    // ---- Tier-2 Profile-Guided Call-Cluster Compilation & Safe Fault Demote ----

    private int plainWarmupSampleTarget() {
        int threshold = this.tier2ClusterThreshold;
        return (threshold > 0 && !config.strictQuota()) ? threshold : 0;
    }

    private boolean shouldDeferArmingPlainSlot(
            FunctionSlot slot, long genId, CompiledSlotState cs, Tier targetTier
    ) {
        if (!enabled || closed || cs == null || cs.plainEntry() == null) {
            return false;
        }
        if (cs.isCluster() || targetTier == Tier.TIER_2_SPECIALIZED) {
            return false;
        }
        int target = plainWarmupSampleTarget();
        if (target <= 0) {
            return false;
        }
        if (slot.clusterRequestedGen == genId || slot.clusterBlockedGen == genId) {
            return false;
        }
        return slot.hasNonInlinedStaticCalls || slot.invocations.get() < target;
    }

    private void armPlainSlotIfCurrent(
            FunctionSlot slot,
            CompilationGeneration<L, E> gen,
            CompiledSlotState expectedState
    ) {
        CompiledPlainEntry entry = expectedState.plainEntry();
        if (entry == null || slot.plainCallSlot == null) return;
        synchronized (installLock) {
            if (!closed && enabled
                    && activeGeneration.generationId() == gen.generationId()
                    && !gen.switchPoint().hasBeenInvalidated()
                    && plainSlots.get(slot.id) == slot
                    && slot.compiledState == expectedState
                    && !hasObjectiveChangedSince(expectedState.assumedDummyObjectives(), expectedState.objSnapStamp())) {
                Tier cur = slot.tier.get();
                if (cur == Tier.TIER_1_COMPILED || cur == Tier.TIER_2_SPECIALIZED) {
                    slot.plainCallSlot.activeEntry = entry;
                }
            }
        }
    }

    private void recordCompiledPlainWarmupHit(
            FunctionSlot slot,
            CompilationGeneration<L, E> gen,
            CompiledSlotState cs,
            JitExecState state
    ) {
        int target = plainWarmupSampleTarget();
        if (target <= 0 || cs.isCluster() || slot.tier.get() == Tier.TIER_2_SPECIALIZED) {
            armPlainSlotIfCurrent(slot, gen, cs);
            return;
        }
        long genId = gen.generationId();
        if (slot.clusterRequestedGen == genId || slot.clusterBlockedGen == genId) {
            armPlainSlotIfCurrent(slot, gen, cs);
            return;
        }
        long calls = slot.invocations.incrementAndGet();
        if (calls >= target) {
            armPlainSlotIfCurrent(slot, gen, cs);
            if (slot.hasNonInlinedStaticCalls && (state == null || !state.strictQuota)) {
                submitAsyncClusterCompile(slot, gen);
            }
        }
    }

    private void maybeScheduleTier2Cluster(
            FunctionSlot slot,
            CompilationGeneration<L, E> gen,
            CompiledSlotState cs,
            JitExecState state
    ) {
        int threshold = this.tier2ClusterThreshold;
        if (threshold <= 0
                || config.strictQuota()
                || (state != null && state.strictQuota)) {
            if (slot.plainCallSlot != null && slot.plainCallSlot.activeEntry == null) {
                armPlainSlotIfCurrent(slot, gen, cs);
            }
            return;
        }
        if (!slot.hasNonInlinedStaticCalls) {
            if (slot.plainCallSlot != null && slot.plainCallSlot.activeEntry == null) {
                recordCompiledPlainWarmupHit(slot, gen, cs, state);
            }
            return;
        }
        long genId = gen.generationId();
        if (slot.clusterRequestedGen == genId || slot.clusterBlockedGen == genId) {
            if (slot.plainCallSlot != null && slot.plainCallSlot.activeEntry == null) {
                armPlainSlotIfCurrent(slot, gen, cs);
            }
            return;
        }
        long calls = slot.invocations.incrementAndGet();
        if (calls >= threshold) {
            if (slot.plainCallSlot != null && slot.plainCallSlot.activeEntry == null) {
                armPlainSlotIfCurrent(slot, gen, cs);
            }
            submitAsyncClusterCompile(slot, gen);
        }
    }

    /**
     * Submits a non-blocking asynchronous Tier-2 Call-Cluster compilation for hot plain root {@code fnId}
     * on the existing background compiler executor. Never blocks the calling/server thread.
     */
    public boolean requestAsyncClusterCompile(ResourceId fnId) {
        if (!enabled || closed || fnId == null || config.strictQuota() || tier2ClusterThreshold <= 0) {
            return false;
        }
        CompilationGeneration<L, E> gen = this.activeGeneration;
        if (gen.switchPoint().hasBeenInvalidated()) {
            return false;
        }
        FunctionSlot slot = getOrCreateSlotForGeneration(fnId, false, gen);
        if (slot == null) {
            return false;
        }
        return submitAsyncClusterCompile(slot, gen);
    }

    private boolean submitAsyncClusterCompile(FunctionSlot slot, CompilationGeneration<L, E> submittedGen) {
        if (closed || config.strictQuota() || slot.isMacro) {
            return false;
        }
        long genId = submittedGen.generationId();
        if (slot.clusterRequestedGen == genId || slot.clusterBlockedGen == genId
                || slot.failedGeneration == genId) {
            return false;
        }
        // Snapshot objective kinds STRICTLY on the calling/server thread before queuing async work!
        long objSnapStamp = objectiveChangeSeq.get();
        Map<String, ObjectiveKind> objKinds = submittedGen.provider().snapshotObjectiveKinds();

        synchronized (installLock) {
            if (closed || activeGeneration.generationId() != genId
                    || submittedGen.switchPoint().hasBeenInvalidated()
                    || plainSlots.get(slot.id) != slot
                    || slot.failedGeneration == genId
                    || slot.clusterRequestedGen == genId
                    || slot.clusterBlockedGen == genId
                    || slot.tier.get() == Tier.FAILED_FALLBACK) {
                return false;
            }
            CompiledSlotState cs = slot.compiledState;
            if (cs != null && cs.isCluster() && cs.generationId() == genId) {
                slot.clusterRequestedGen = genId;
                return false;
            }
            slot.clusterRequestedGen = genId;
        }

        ThreadPoolExecutor exec = getOrCreateCompilerExecutor();
        if (exec == null || closed) {
            synchronized (installLock) {
                if (activeGeneration.generationId() == genId && slot.clusterRequestedGen == genId) {
                    slot.clusterRequestedGen = -1L;
                }
            }
            return false;
        }

        pendingAsyncCompiles.incrementAndGet();
        try {
            exec.execute(new CompileTask(genId, slot.id, () -> {
                try {
                    if (closed || activeGeneration.generationId() != genId
                            || submittedGen.switchPoint().hasBeenInvalidated()
                            || slot.clusterBlockedGen == genId) {
                        asyncCompilesDiscarded.incrementAndGet();
                        listener.onCompileDiscarded(slot.id, genId, "cluster_superseded_before_start");
                        return;
                    }
                    compileClusterAndInstall(slot, submittedGen, objKinds, objSnapStamp, true);
                } finally {
                    finishPendingAsync();
                }
            }));
            return true;
        } catch (RejectedExecutionException rejected) {
            synchronized (installLock) {
                if (activeGeneration.generationId() == genId && slot.clusterRequestedGen == genId) {
                    slot.clusterRequestedGen = -1L;
                }
            }
            finishPendingAsync();
            return false;
        }
    }

    /**
     * Synchronously plans, compiles, and installs a Tier-2 Call-Cluster rooted at plain function
     * {@code fnId}. Returns the installed cluster {@link HiddenClassLoader.LoadedClass}, or
     * {@code null} if clustering is disabled, blocked for this generation, or finds zero
     * intra-cluster static call edges.
     */
    public HiddenClassLoader.LoadedClass compileClusterNow(ResourceId fnId) {
        Objects.requireNonNull(fnId, "fnId");
        if (closed) {
            throw new IllegalStateException("TieredCallSiteRuntime is closed");
        }
        if (config.strictQuota()) {
            return null;
        }
        CompilationGeneration<L, E> gen = this.activeGeneration;
        if (gen.switchPoint().hasBeenInvalidated()) {
            return null;
        }
        FunctionSlot slot = getOrCreateSlotForGeneration(fnId, false, gen);
        if (slot == null) {
            return null;
        }
        long genId = gen.generationId();
        synchronized (installLock) {
            if (closed || activeGeneration.generationId() != genId
                    || gen.switchPoint().hasBeenInvalidated()
                    || slot.failedGeneration == genId
                    || slot.clusterBlockedGen == genId
                    || slot.tier.get() == Tier.FAILED_FALLBACK) {
                return null;
            }
            CompiledSlotState existing = slot.compiledState;
            if (existing != null && existing.isCluster() && existing.generationId() == genId
                    && !hasObjectiveChangedSince(existing.assumedDummyObjectives(), existing.objSnapStamp())) {
                return existing.loadedClass();
            }
            slot.clusterRequestedGen = genId;
        }
        long objSnapStamp = objectiveChangeSeq.get();
        Map<String, ObjectiveKind> objKinds = gen.provider().snapshotObjectiveKinds();
        CompiledSlotState installed = compileClusterAndInstall(slot, gen, objKinds, objSnapStamp, false);
        return installed != null ? installed.loadedClass() : null;
    }

    private CompiledSlotState compileClusterAndInstall(
            FunctionSlot slot,
            CompilationGeneration<L, E> gen,
            Map<String, ObjectiveKind> objKinds,
            long objSnapStamp,
            boolean isAsync
    ) {
        long genId = gen.generationId();
        long t0 = System.nanoTime();
        try {
            if (closed || config.strictQuota() || activeGeneration.generationId() != genId
                    || gen.switchPoint().hasBeenInvalidated()
                    || slot.failedGeneration == genId || slot.clusterBlockedGen == genId) {
                return null;
            }
            Optional<IrPack> rawPackOpt = gen.provider().loadClosurePack(slot.id, false, objKinds);
            if (rawPackOpt.isEmpty()) {
                slot.clusterBlockedGen = genId;
                return null;
            }
            IrPack rawPack = rawPackOpt.get();
            if (rawPack.functions().isEmpty()) {
                slot.clusterBlockedGen = genId;
                return null;
            }

            boolean verifyIr = config.verifyIrOnCompile() || HiddenClassLoader.isGlobalVerifyEnabled();
            AnalysisManager sharedAnalyses = new AnalysisManager();
            Map<ResourceId, Set<Integer>> nonPropLoopsByMember = new HashMap<>();
            Map<ResourceId, IrPack> memberRawPacks = new HashMap<>();

            ClusterPlanner.MemberEligibility eligibility = new ClusterPlanner.MemberEligibility() {
                @Override
                public boolean isEligible(ResourceId id) {
                    if (closed || activeGeneration.generationId() != genId) return false;
                    FunctionSlot s = plainSlots.get(id);
                    return s == null || (s.failedGeneration != genId && s.tier.get() != Tier.FAILED_FALLBACK);
                }

                @Override
                public long invocationCount(ResourceId id) {
                    FunctionSlot s = plainSlots.get(id);
                    return s != null ? s.invocations() : 0L;
                }
            };

            ClusterPlanner.ClusterPlan plan = clusterPlanner.plan(slot.id, rawPack, memberId -> {
                if (closed || activeGeneration.generationId() != genId
                        || gen.switchPoint().hasBeenInvalidated()) {
                    return null;
                }
                try {
                    IrPack memberRawPack = (memberId.equals(slot.id) || packHasCompleteDirectNeighborhood(rawPack, memberId))
                            ? rawPack
                            : gen.provider().loadClosurePack(memberId, false, objKinds).orElse(rawPack);
                    memberRawPacks.put(memberId, memberRawPack);
                    IrPack optPack = verifyIr
                            ? pipeline.runWithStats(memberRawPack, memberId, sharedAnalyses, true).pack()
                            : pipeline.runForFunction(memberRawPack, memberId, sharedAnalyses);
                    IrFunction optFn = optPack.function(memberId);
                    if (optFn == null || optFn.kind() != FunctionKind.PLAIN) {
                        return null;
                    }
                    EffectAnalyzer effects = sharedAnalyses.effects(optPack);
                    ContextLivenessAnalysis liveness = sharedAnalyses.contextLiveness(optPack);
                    SelectorAliasAnalysis.SnapshotAnalysis snapshots =
                            SelectorAliasAnalysis.analyzeFunctionSnapshots(optFn, effects);
                    LoweredFunction lf = lowerer.lower(optFn, optPack, effects, liveness, snapshots);
                    if (verifyIr && lf != null) {
                        IrVerifier.assertValid(lf);
                    }
                    if (lf != null) {
                        nonPropLoopsByMember.put(memberId, McfBytecodeCompiler.collectNonPropLoopIds(optFn.body()));
                    }
                    return lf;
                } catch (VirtualMachineError vme) {
                    throw vme;
                } catch (Throwable t) {
                    if (isVerifyFailFastError(t)) {
                        if (t instanceof RuntimeException re) throw re;
                        if (t instanceof Error err) throw err;
                    }
                    return null;
                }
            }, eligibility);

            if (plan == null) {
                slot.clusterBlockedGen = genId;
                return null;
            }

            Set<String> assumedDummies = new LinkedHashSet<>();
            for (int i = 0; i < plan.size(); i++) {
                ResourceId mid = plan.members().get(i);
                IrPack mPack = memberRawPacks.getOrDefault(mid, rawPack);
                ClusterPlanner.collectAssumedDummyObjectives(plan.loweredMembers().get(i), mPack, assumedDummies);
            }
            Set<String> immutableAssumed = assumedDummies.isEmpty() ? Set.of() : Set.copyOf(assumedDummies);
            if (hasObjectiveChangedSince(immutableAssumed, objSnapStamp)) {
                if (isAsync) {
                    asyncCompilesDiscarded.incrementAndGet();
                    listener.onCompileDiscarded(slot.id, genId, "cluster_objective_changed");
                }
                return null;
            }

            ClusterBytecodeCompiler.CompiledClusterArtifact artifact = clusterCompiler.compileCluster(
                    plan, resolverForGeneration(gen), nonPropLoopsByMember);
            if (artifact == null) {
                slot.clusterBlockedGen = genId;
                return null;
            }

            if (config.verifyBytecodeOnCompile() || HiddenClassLoader.isGlobalVerifyEnabled()) {
                HiddenClassLoader.verifyBytecode(artifact.bytecode(), abi.levelClass().getClassLoader());
            }

            if (closed || activeGeneration.generationId() != genId
                    || gen.switchPoint().hasBeenInvalidated()
                    || slot.clusterBlockedGen == genId) {
                if (isAsync) {
                    asyncCompilesDiscarded.incrementAndGet();
                    listener.onCompileDiscarded(slot.id, genId, "cluster_superseded_after_codegen");
                }
                return null;
            }

            ConstPool linkedCp = artifact.constPool().map(config.constPoolLinker());
            HiddenClassLoader.LoadedClass loaded = HiddenClassLoader.defineHidden(
                    artifact.bytecode(), linkedCp, artifact.entryMethodName(), abi.plainMethodType());
            MethodHandle erasedHandle = loaded.entryHandle().asType(ERASED_PLAIN_MT);

            synchronized (installLock) {
                if (closed || activeGeneration.generationId() != genId
                        || gen.switchPoint().hasBeenInvalidated()
                        || plainSlots.get(slot.id) != slot
                        || slot.failedGeneration == genId
                        || slot.clusterBlockedGen == genId
                        || slot.tier.get() == Tier.FAILED_FALLBACK) {
                    if (isAsync) {
                        asyncCompilesDiscarded.incrementAndGet();
                        listener.onCompileDiscarded(slot.id, genId, "cluster_superseded_before_install");
                    }
                    return null;
                }
                if (hasObjectiveChangedSince(immutableAssumed, objSnapStamp)) {
                    if (isAsync) {
                        asyncCompilesDiscarded.incrementAndGet();
                        listener.onCompileDiscarded(slot.id, genId, "cluster_objective_changed_before_install");
                    }
                    return null;
                }
                CompiledSlotState existing = slot.compiledState;
                Tier cur = slot.tier.get();
                boolean existingValid = existing != null
                        && existing.generationId() == genId
                        && !hasObjectiveChangedSince(existing.assumedDummyObjectives(), existing.objSnapStamp());
                boolean wasAlreadyCompiled = existingValid
                        && (cur == Tier.TIER_1_COMPILED || cur == Tier.TIER_2_SPECIALIZED);
                CompiledSlotState tier1Backup = (existingValid && !existing.isCluster()) ? existing : null;

                loaded.bindFaultToken(new FaultToken(slot, genId, true));
                CompiledSlotState clusterState = new CompiledSlotState(
                        genId, objSnapStamp, loaded, List.of(), erasedHandle, immutableAssumed, true, tier1Backup);

                slot.activeCompileToken = compileTokenSeq.incrementAndGet();
                slot.compiledState = clusterState;
                slot.tier.set(Tier.TIER_2_SPECIALIZED);
                slot.plainCallSlot.activeEntry = enabled ? clusterState.plainEntry() : null;
                if (slot.callSiteLinked) {
                    MethodHandle targetHandle = enabled
                            ? buildPlainCallSiteTarget(slot, genId, loaded)
                            : boundPlainTrampoline(slot.id);
                    slot.callSite.setTarget(targetHandle);
                    MutableCallSite.syncAll(new MutableCallSite[]{slot.callSite});
                }
                installLock.notifyAll();

                long elapsed = System.nanoTime() - t0;
                if (!wasAlreadyCompiled) {
                    compiledCount.incrementAndGet();
                }
                tier2HotSwapCount.incrementAndGet();
                tier2ClusterCompiledCount.incrementAndGet();
                totalCompileNanos.addAndGet(elapsed);
                if (isAsync) {
                    asyncCompilesCompleted.incrementAndGet();
                }
                listener.onCompileSucceeded(slot.id, genId, isAsync, elapsed,
                        loaded.bytecodeSize(), artifact.methodCount());
                return clusterState;
            }
        } catch (VirtualMachineError vme) {
            throw vme;
        } catch (Throwable t) {
            if (isVerifyFailFastError(t)) {
                if (t instanceof RuntimeException re) throw re;
                if (t instanceof Error err) throw err;
            }
            // Cluster compile failure NEVER blacklists the Tier-1 root slot!
            slot.clusterBlockedGen = genId;
            return null;
        }
    }

    /**
     * Safely demotes a faulting Tier-2 Call-Cluster root slot WITHOUT blacklisting the root:
     * marks {@code slot.clusterBlockedGen = expectedGenId} and atomically restores its per-function
     * Tier-1 target (or {@link Tier#TIER_0_FALLBACK} for clean Tier-1 recompile) so on the next
     * tick per-function {@code $runChecked} isolates and blacklists ONLY the actual faulting leaf!
     */
    private void demoteFailedCluster(FunctionSlot slot, long expectedGenId) {
        if (slot == null || closed) return;
        synchronized (installLock) {
            if (closed || activeGeneration.generationId() != expectedGenId) {
                return;
            }
            slot.clusterBlockedGen = expectedGenId;
            slot.clusterRequestedGen = expectedGenId;
            CompiledSlotState curState = slot.compiledState;
            if (curState == null || !curState.isCluster() || curState.generationId() != expectedGenId) {
                return;
            }
            slot.activeCompileToken = compileTokenSeq.incrementAndGet();
            SwitchPoint sp = activeGeneration.switchPoint();
            CompiledSlotState backup = curState.tier1Backup();
            if (backup != null
                    && backup.generationId() == expectedGenId
                    && !sp.hasBeenInvalidated()
                    && !hasObjectiveChangedSince(backup.assumedDummyObjectives(), backup.objSnapStamp())) {
                backup.loadedClass().bindFaultToken(new FaultToken(slot, expectedGenId, false));
                slot.compiledState = backup;
                slot.tier.set(Tier.TIER_1_COMPILED);
                slot.plainCallSlot.activeEntry = enabled ? backup.plainEntry() : null;
                if (slot.callSiteLinked) {
                    MethodHandle tier1Target = enabled
                            ? buildPlainCallSiteTarget(slot, expectedGenId, backup.loadedClass())
                            : boundPlainTrampoline(slot.id);
                    slot.callSite.setTarget(tier1Target);
                    MutableCallSite.syncAll(new MutableCallSite[]{slot.callSite});
                }
            } else {
                slot.compiledState = null;
                slot.plainCallSlot.activeEntry = null;
                slot.failedGeneration = -1L;
                slot.compilingGeneration = -1L;
                slot.tier.set(Tier.TIER_0_FALLBACK);
                slot.invocations.set(0);
                if (slot.callSiteLinked) {
                    slot.callSite.setTarget(boundPlainTrampoline(slot.id));
                    MutableCallSite.syncAll(new MutableCallSite[]{slot.callSite});
                }
                compiledCount.updateAndGet(c -> Math.max(0, c - 1));
            }
            tier2ClusterDemoteCount.incrementAndGet();
            installLock.notifyAll();
        }
    }

    /**
     * Immediately marks {@code slot} as {@link Tier#FAILED_FALLBACK} for {@code expectedGenId},
     * releases its {@link HiddenClassLoader.LoadedClass}, and resets + synchronizes its
     * {@link MutableCallSite} back to the Tier-0 trampoline so no compiled caller retains a
     * stale link to a failing hidden class.
     */
    public void invalidateFailedSlot(FunctionSlot slot, long expectedGenId) {
        if (slot == null || closed) return;
        synchronized (installLock) {
            if (closed || activeGeneration.generationId() != expectedGenId) {
                return;
            }
            Tier prevTier = slot.tier.get();
            boolean wasCompiled = slot.compiledState != null
                    && (prevTier == Tier.TIER_1_COMPILED || prevTier == Tier.TIER_2_SPECIALIZED);
            slot.activeCompileToken = compileTokenSeq.incrementAndGet();
            slot.failedGeneration = expectedGenId;
            slot.tier.set(Tier.FAILED_FALLBACK);
            slot.compiledState = null;
            slot.macroInterceptorState = null;
            slot.directMacroOverrideGenId = -1L;
            slot.hasNonInlinedStaticCalls = false;
            slot.clusterBlockedGen = expectedGenId;
            slot.clusterRequestedGen = expectedGenId;
            if (!slot.isMacro) {
                slot.plainCallSlot.activeEntry = null;
            }
            if (wasCompiled) {
                compiledCount.updateAndGet(c -> Math.max(0, c - 1));
            }
            if (slot.callSiteLinked) {
                MethodHandle tramp = slot.isMacro ? boundMacroTrampoline(slot) : boundPlainTrampoline(slot.id);
                slot.callSite.setTarget(tramp);
                MutableCallSite.syncAll(new MutableCallSite[]{slot.callSite});
            }
            installLock.notifyAll();
        }
    }

    // ---- /reload & Runtime Assumption Deoptimization (ADR-3 #6 & ADR-7) ----

    public void reload(LazyFunctionProvider newProvider) {
        reload(newProvider, activeGeneration.fallbackInvoker());
    }

    /**
     * Atomically transitions to a fresh {@link CompilationGeneration} with ZERO eager parsing:
     * <ol>
     *   <li>Drains superseded queued async compile tasks immediately from {@code compileQueue}</li>
     *   <li>Releases all strong references to retired hidden classes for GC unloading</li>
     *   <li>Re-arms surviving callsites under the new {@link SwitchPoint} and retires deleted slots</li>
     *   <li>Atomically invalidates the prior {@link SwitchPoint} via {@link SwitchPoint#invalidateAll}</li>
     * </ol>
     */
    public void reload(LazyFunctionProvider newProvider, Tier0FallbackInvoker<L, E> newFallbackInvoker) {
        Objects.requireNonNull(newProvider, "newProvider");
        Objects.requireNonNull(newFallbackInvoker, "newFallbackInvoker");
        if (closed) return;

        long oldGenId;
        long newGenId;
        synchronized (installLock) {
            if (closed) return;
            SwitchPoint newSp = new SwitchPoint();
            newGenId = generationSeq.incrementAndGet();
            CompilationGeneration<L, E> newGen =
                    new CompilationGeneration<>(newGenId, newSp, newProvider, newFallbackInvoker);
            oldGenId = activeGeneration.generationId();
            SwitchPoint oldSp = activeGeneration.switchPoint();
            // Invalidate oldSp BEFORE resetting slots, and publish newGen AFTER resetSlotsUnderLock,
            // so concurrent readers NEVER see newGen paired with a retired CompiledSlotState.
            SwitchPoint.invalidateAll(new SwitchPoint[]{oldSp});
            reloadCount.incrementAndGet();
            compiledCount.set(0);
            compileFailures.set(0);

            resetSlotsUnderLock(newProvider, newSp, true);
            objectiveChangeStamp.clear();
            this.activeGeneration = newGen;
            drainStaleQueuedTasks(newGenId, "reload");
            installLock.notifyAll();
        }
        drainStatePool();
        listener.onReload(oldGenId, newGenId);
    }

    /**
     * Fine-grained ADR-3 #6 scoreboard objective assumption invalidation:
     * invalidates ONLY compiled function slots whose IR/closure actually assumed
     * {@code objectiveName} was {@link ObjectiveKind#DUMMY}, leaving all unrelated compiled
     * functions and the active {@link SwitchPoint} untouched (zero global deopt storms!).
     * <p>
     * Also stamps {@code objectiveChangeStamp} so any in-flight background compilation that
     * snapshotted {@code objectiveName} as {@code DUMMY} before this change is discarded cleanly.
     *
     * @return number of compiled slots selectively invalidated ({@code 0} if no compiled slot
     *         assumed {@code objectiveName} was {@code DUMMY}), or {@code -1} if {@code objectiveName}
     *         was {@code null}/empty and global {@link #invalidateAssumption(String)} ran instead.
     */
    public int invalidateObjectiveAssumption(String objectiveName, String reason) {
        if (closed) return 0;
        if (objectiveName == null || objectiveName.isEmpty()) {
            invalidateAssumption(reason);
            return -1;
        }
        String effectiveReason = (reason == null || reason.isEmpty())
                ? ("scoreboard_objective:" + objectiveName) : reason;
        List<MutableCallSite> toSync = null;
        int invalidated = 0;
        long genId;
        synchronized (installLock) {
            if (closed) return 0;
            genId = activeGeneration.generationId();
            long changeStamp = objectiveChangeSeq.incrementAndGet();
            objectiveChangeStamp.put(objectiveName, changeStamp);
            SwitchPoint sp = activeGeneration.switchPoint();

            for (FunctionSlot slot : plainSlots.values()) {
                CompiledSlotState cs = slot.compiledState;
                if (cs != null && cs.assumedDummyObjectives().contains(objectiveName)) {
                    slot.activeCompileToken = compileTokenSeq.incrementAndGet();
                    slot.compiledState = null;
                    slot.plainCallSlot.activeEntry = null;
                    slot.failedGeneration = -1L;
                    slot.compilingGeneration = -1L;
                    slot.hasNonInlinedStaticCalls = false;
                    slot.clusterRequestedGen = -1L;
                    slot.clusterBlockedGen = -1L;
                    slot.tier.set(Tier.TIER_0_FALLBACK);
                    slot.invocations.set(0);
                    if (slot.callSiteLinked) {
                        slot.callSite.setTarget(boundPlainTrampoline(slot.id));
                        if (toSync == null) toSync = new ArrayList<>();
                        toSync.add(slot.callSite);
                    }
                    invalidated++;
                }
            }
            for (FunctionSlot slot : macroSlots.values()) {
                slot.macroInterceptorState = null;
                boolean hadDirectOverride = slot.directMacroOverrideGenId >= 0L;
                CompiledSlotState cs = slot.compiledState;
                if (cs != null && cs.assumedDummyObjectives().contains(objectiveName)) {
                    slot.activeCompileToken = compileTokenSeq.incrementAndGet();
                    slot.compiledState = null;
                    slot.directMacroOverrideGenId = -1L;
                    slot.failedGeneration = -1L;
                    slot.compilingGeneration = -1L;
                    slot.tier.set(Tier.TIER_0_FALLBACK);
                    slot.invocations.set(0);
                    slot.callSite.setTarget(boundMacroTrampoline(slot));
                    if (toSync == null) toSync = new ArrayList<>();
                    toSync.add(slot.callSite);
                    invalidated++;
                } else if (hadDirectOverride) {
                    slot.directMacroOverrideGenId = -1L;
                    restoreMacroSlotCallSiteLocked(slot, activeGeneration);
                    if (toSync == null) toSync = new ArrayList<>();
                    toSync.add(slot.callSite);
                }
            }
            if (invalidated > 0) {
                final int dec = invalidated;
                compiledCount.updateAndGet(c -> Math.max(0, c - dec));
                assumptionInvalidationCount.incrementAndGet();
            }
            if (toSync != null) {
                MutableCallSite.syncAll(toSync.toArray(new MutableCallSite[0]));
            }
            installLock.notifyAll();
        }
        if (invalidated > 0) {
            listener.onAssumptionInvalidated(genId, genId, effectiveReason);
        }
        return invalidated;
    }

    /** Returns {@code true} iff any currently compiled slot assumed {@code objectiveName} was {@code DUMMY}. */
    public boolean hasAssumedDummyObjective(String objectiveName) {
        if (objectiveName == null || objectiveName.isEmpty()) return false;
        for (FunctionSlot slot : plainSlots.values()) {
            CompiledSlotState cs = slot.compiledState;
            if (cs != null && cs.assumedDummyObjectives().contains(objectiveName)) return true;
        }
        for (FunctionSlot slot : macroSlots.values()) {
            CompiledSlotState cs = slot.compiledState;
            if (cs != null && cs.assumedDummyObjectives().contains(objectiveName)) return true;
        }
        return false;
    }

    private boolean hasObjectiveChangedSince(CompiledSlotState cs) {
        if (cs == null || cs.assumedDummyObjectives.isEmpty()) {
            return false;
        }
        long curSeq = objectiveChangeSeq.get();
        if (cs.lastVerifiedObjSeq == curSeq) {
            return false;
        }
        if (objectiveChangeStamp.isEmpty()) {
            cs.lastVerifiedObjSeq = curSeq;
            return false;
        }
        if (hasObjectiveChangedSince(cs.assumedDummyObjectives, cs.objSnapStamp)) {
            return true;
        }
        cs.lastVerifiedObjSeq = curSeq;
        return false;
    }

    /** Current monotonic sequence number for per-objective {@code DUMMY} assumption invalidation. */
    public long currentObjectiveChangeStamp() {
        return objectiveChangeSeq.get();
    }

    public boolean hasObjectiveChangedSince(Set<String> assumedDummies, long snapStamp) {
        if (assumedDummies == null || assumedDummies.isEmpty() || objectiveChangeStamp.isEmpty()) {
            return false;
        }
        for (String obj : assumedDummies) {
            Long changedAt = objectiveChangeStamp.get(obj);
            if (changedAt != null && changedAt > snapStamp) {
                return true;
            }
        }
        return false;
    }

    /**
     * ADR-3 #6 runtime assumption deoptimization hook (e.g. {@code ServerScoreboard} recreated a
     * previously-dummy objective with a non-dummy criterion).
     * <p>
     * Triggers {@link SwitchPoint#invalidateAll}, drains stale queued compilations, and resets all
     * compiled slots to re-snapshot objective kinds lazily on next promotion — without requiring a full
     * datapack {@code /reload}.
     */
    public void invalidateAssumption(String reason) {
        if (closed) return;
        String effectiveReason = (reason == null || reason.isEmpty()) ? "assumption_invalidated" : reason;

        long oldGenId;
        long newGenId;
        synchronized (installLock) {
            if (closed) return;
            CompilationGeneration<L, E> oldGen = this.activeGeneration;
            oldGenId = oldGen.generationId();
            SwitchPoint oldSp = oldGen.switchPoint();
            SwitchPoint newSp = new SwitchPoint();
            newGenId = generationSeq.incrementAndGet();
            SwitchPoint.invalidateAll(new SwitchPoint[]{oldSp});
            int prevCompiled = compiledCount.getAndSet(0);

            int invalidatedCompiledSlots = resetSlotsUnderLock(oldGen.provider(), newSp, false);
            if (prevCompiled > 0 || invalidatedCompiledSlots > 0) {
                assumptionInvalidationCount.incrementAndGet();
            }
            objectiveChangeStamp.clear();
            this.activeGeneration = new CompilationGeneration<>(
                    newGenId, newSp, oldGen.provider(), oldGen.fallbackInvoker());
            drainStaleQueuedTasks(newGenId, "assumption:" + effectiveReason);
            installLock.notifyAll();
        }
        listener.onAssumptionInvalidated(oldGenId, newGenId, effectiveReason);
    }

    private int resetSlotsUnderLock(LazyFunctionProvider provider, SwitchPoint newSp, boolean pruneMissing) {
        List<MutableCallSite> toSync = new ArrayList<>();
        int invalidatedCompiled = 0;

        var plainIt = plainSlots.entrySet().iterator();
        while (plainIt.hasNext()) {
            var e = plainIt.next();
            FunctionSlot slot = e.getValue();
            if (slot.compiledState != null) {
                invalidatedCompiled++;
            }
            slot.activeCompileToken = compileTokenSeq.incrementAndGet();
            slot.compiledState = null;
            slot.plainCallSlot.activeEntry = null;
            slot.failedGeneration = -1L;
            slot.compilingGeneration = -1L;
            slot.hasNonInlinedStaticCalls = false;
            slot.clusterRequestedGen = -1L;
            slot.clusterBlockedGen = -1L;
            slot.tier.set(Tier.TIER_0_FALLBACK);
            slot.invocations.set(0);
            if (slot.callSiteLinked) {
                slot.callSite.setTarget(boundPlainTrampoline(slot.id));
                toSync.add(slot.callSite);
            }
            if (pruneMissing && !provider.functionExists(slot.id)) {
                plainIt.remove();
            }
        }

        var macroIt = macroSlots.entrySet().iterator();
        while (macroIt.hasNext()) {
            var e = macroIt.next();
            FunctionSlot slot = e.getValue();
            if (slot.compiledState != null) {
                invalidatedCompiled++;
            }
            slot.activeCompileToken = compileTokenSeq.incrementAndGet();
            slot.compiledState = null;
            slot.macroInterceptorState = null;
            slot.directMacroOverrideGenId = -1L;
            slot.hasNonInlinedStaticCalls = false;
            slot.clusterBlockedGen = -1L;
            slot.clusterRequestedGen = -1L;
            slot.failedGeneration = -1L;
            slot.compilingGeneration = -1L;
            slot.tier.set(Tier.TIER_0_FALLBACK);
            slot.invocations.set(0);
            slot.callSite.setTarget(boundMacroTrampoline(slot));
            toSync.add(slot.callSite);
            if (pruneMissing && !provider.functionExists(slot.id)) {
                macroIt.remove();
            }
        }

        tagDispatchCaches.clear();
        if (pruneMissing) {
            var tagIt = tagCallSites.entrySet().iterator();
            while (tagIt.hasNext()) {
                var e = tagIt.next();
                if (provider.resolveTagTargets(e.getKey()).isEmpty()) {
                    e.getValue().setTarget(boundTagHandle(e.getKey()));
                    toSync.add(e.getValue());
                    tagIt.remove();
                }
            }
        }

        if (!toSync.isEmpty()) {
            MutableCallSite.syncAll(toSync.toArray(new MutableCallSite[0]));
        }
        return invalidatedCompiled;
    }

    // ---- Compiler Executor & Queue Draining ----

    private ThreadPoolExecutor getOrCreateCompilerExecutor() {
        if (closed) return null;
        ThreadPoolExecutor exec = this.compilerExecutor;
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

    private void drainStaleQueuedTasks(long activeGenId, String reason) {
        List<Runnable> drained = new ArrayList<>();
        compileQueue.drainTo(drained);
        for (Runnable r : drained) {
            if (r instanceof CompileTask task && task.generationId != activeGenId) {
                asyncCompilesDiscarded.incrementAndGet();
                listener.onCompileDiscarded(task.fnId, task.generationId, reason);
                finishPendingAsync();
            } else if (!compileQueue.offer(r)) {
                if (r instanceof CompileTask task) {
                    asyncCompilesDiscarded.incrementAndGet();
                    listener.onCompileDiscarded(task.fnId, task.generationId, "queue_overflow");
                }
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

    public boolean awaitPendingCompilations(long timeoutMillis) throws InterruptedException {
        long deadline = System.nanoTime() + Math.max(0L, timeoutMillis) * 1_000_000L;
        synchronized (pendingMonitor) {
            while (pendingAsyncCompiles.get() > 0) {
                long remainingNanos = deadline - System.nanoTime();
                if (remainingNanos <= 0L) {
                    return false;
                }
                pendingMonitor.wait(remainingNanos / 1_000_000L, (int) (remainingNanos % 1_000_000L));
            }
            return true;
        }
    }

    public boolean awaitExecutorTermination(long timeoutMillis) throws InterruptedException {
        ThreadPoolExecutor exec = this.compilerExecutor;
        if (exec == null) return true;
        return exec.awaitTermination(Math.max(0L, timeoutMillis), TimeUnit.MILLISECONDS);
    }

    @Override
    @SuppressWarnings("unchecked")
    public void close() {
        ThreadPoolExecutor exec;
        synchronized (executorLock) {
            if (closed) return;
            closed = true;
            exec = this.compilerExecutor;
        }
        drainStaleQueuedTasks(Long.MAX_VALUE, "runtime_closed");
        if (exec != null) {
            List<Runnable> dropped = exec.shutdownNow();
            if (!dropped.isEmpty()) {
                for (Runnable r : dropped) {
                    if (r instanceof CompileTask task) {
                        asyncCompilesDiscarded.incrementAndGet();
                        listener.onCompileDiscarded(task.fnId, task.generationId, "runtime_closed");
                    }
                }
                int rem = pendingAsyncCompiles.addAndGet(-dropped.size());
                if (rem <= 0) {
                    pendingAsyncCompiles.set(0);
                    synchronized (pendingMonitor) {
                        pendingMonitor.notifyAll();
                    }
                }
            }
        }
        synchronized (installLock) {
            SwitchPoint oldSp = activeGeneration.switchPoint();
            SwitchPoint closedSp = new SwitchPoint();
            SwitchPoint.invalidateAll(new SwitchPoint[]{oldSp, closedSp});
            List<MutableCallSite> toSync = new ArrayList<>(macroSlots.size() + tagCallSites.size());
            for (FunctionSlot slot : plainSlots.values()) {
                slot.activeCompileToken = compileTokenSeq.incrementAndGet();
                slot.compiledState = null;
                slot.plainCallSlot.activeEntry = null;
                slot.tier.set(Tier.TIER_0_FALLBACK);
                if (slot.callSiteLinked) {
                    slot.callSite.setTarget(boundPlainTrampoline(slot.id));
                    toSync.add(slot.callSite);
                }
            }
            for (FunctionSlot slot : macroSlots.values()) {
                slot.activeCompileToken = compileTokenSeq.incrementAndGet();
                slot.compiledState = null;
                slot.macroInterceptorState = null;
                slot.tier.set(Tier.TIER_0_FALLBACK);
                slot.callSite.setTarget(boundMacroTrampoline(slot));
                toSync.add(slot.callSite);
            }
            for (var entry : tagCallSites.entrySet()) {
                entry.getValue().setTarget(boundTagHandle(entry.getKey()));
                toSync.add(entry.getValue());
            }
            if (!toSync.isEmpty()) {
                MutableCallSite.syncAll(toSync.toArray(new MutableCallSite[0]));
            }
            plainSlots.clear();
            macroSlots.clear();
            tagCallSites.clear();
            tagDispatchCaches.clear();
            objectiveChangeStamp.clear();
            // Release all strong references to LazyFunctionProvider & Tier0FallbackInvoker (MinecraftServer)!
            this.activeGeneration = new CompilationGeneration<>(
                    generationSeq.incrementAndGet(),
                    closedSp,
                    CLOSED_PROVIDER,
                    (Tier0FallbackInvoker<L, E>) CLOSED_FALLBACK);
            installLock.notifyAll();
        }
        drainStatePool();
    }

    // ---- Internal Inter-Function Trampolines & #Tag Dispatcher ----

    private void dispatchPlainSlotSlow(
            FunctionSlot slot,
            JitExecState state,
            Object levelObj,
            Object execObj,
            double x, double y, double z,
            float yaw, float pitch,
            int ctxFlags
    ) throws Throwable {
        // Lock-free fast path for already-compiled plain slots in their brief profile-sampling window
        // (before arming slot.plainCallSlot.activeEntry for 100% monomorphic direct INVOKEINTERFACE).
        CompilationGeneration<L, E> gen = this.activeGeneration;
        if (enabled && !closed && !gen.switchPoint().hasBeenInvalidated()) {
            CompiledSlotState cs = slot.compiledState;
            Tier cur = slot.tier.get();
            if (cs != null
                    && (cur == Tier.TIER_1_COMPILED || cur == Tier.TIER_2_SPECIALIZED)
                    && cs.generationId() == gen.generationId()
                    && !hasObjectiveChangedSince(cs)
                    && this.activeGeneration.generationId() == gen.generationId()) {
                recordCompiledPlainWarmupHit(slot, gen, cs, state);
                invokeCalleeCompiled(slot, gen.generationId(), cs, state, levelObj, execObj,
                        x, y, z, yaw, pitch, ctxFlags, null);
                return;
            }
        }
        plainTrampoline(slot.id, state, levelObj, execObj, x, y, z, yaw, pitch, ctxFlags);
    }

    @SuppressWarnings("unchecked")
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
            CompilationGeneration<L, E> gen = this.activeGeneration;
            if (!enabled || closed) {
                gen.fallbackInvoker().invoke(fnId, false, state, (L) levelObj, (E) execObj,
                        x, y, z, yaw, pitch, ctxFlags, null);
                return;
            }
            if (gen.switchPoint().hasBeenInvalidated()) {
                synchronized (installLock) {
                    // Wait for in-flight reload/deopt transition to complete.
                }
                continue;
            }
            if (!gen.provider().functionExists(fnId)) {
                gen.fallbackInvoker().invoke(fnId, false, state, (L) levelObj, (E) execObj,
                        x, y, z, yaw, pitch, ctxFlags, null);
                return;
            }
            FunctionSlot slot = getOrCreateSlotForGeneration(fnId, false, gen);
            if (slot == null) {
                continue;
            }
            CompiledSlotState fastState = null;
            boolean staleObserved = false;
            synchronized (installLock) {
                if (this.activeGeneration.generationId() != gen.generationId()
                        || gen.switchPoint().hasBeenInvalidated()) {
                    continue;
                }
                Tier cur = slot.tier.get();
                if (cur == Tier.TIER_1_COMPILED || cur == Tier.TIER_2_SPECIALIZED) {
                    CompiledSlotState cs = slot.compiledState;
                    if (cs != null && cs.generationId() == gen.generationId()
                            && !hasObjectiveChangedSince(cs.assumedDummyObjectives(), cs.objSnapStamp())) {
                        fastState = cs;
                    } else if (cs != null) {
                        staleObserved = true;
                    }
                }
            }
            if (staleObserved) {
                continue;
            }
            if (fastState != null && !hasObjectiveChangedSince(fastState.assumedDummyObjectives(), fastState.objSnapStamp())) {
                invokeCalleeCompiled(slot, gen.generationId(), fastState, state, levelObj, execObj,
                        x, y, z, yaw, pitch, ctxFlags, null);
                return;
            }

            Tier cur = slot.tier.get();
            if (cur == Tier.TIER_0_FALLBACK && slot.failedGeneration != gen.generationId()) {
                long count = slot.invocations.incrementAndGet();
                if (count >= config.tier1Threshold()) {
                    CompiledSlotState compiled = promoteLazy(slot, gen);
                    if (compiled != null && compiled.generationId() == gen.generationId()
                            && !hasObjectiveChangedSince(compiled.assumedDummyObjectives(), compiled.objSnapStamp())) {
                        invokeCalleeCompiled(slot, gen.generationId(), compiled, state, levelObj, execObj,
                                x, y, z, yaw, pitch, ctxFlags, null);
                        return;
                    }
                }
            }
            if (this.activeGeneration.generationId() != gen.generationId()
                    || gen.switchPoint().hasBeenInvalidated()) {
                continue;
            }
            gen.fallbackInvoker().invoke(fnId, false, state, (L) levelObj, (E) execObj,
                    x, y, z, yaw, pitch, ctxFlags, null);
            return;
        }
        CompilationGeneration<L, E> gen = this.activeGeneration;
        gen.fallbackInvoker().invoke(fnId, false, state, (L) levelObj, (E) execObj,
                x, y, z, yaw, pitch, ctxFlags, null);
    }

    @SuppressWarnings("unchecked")
    private void macroTrampoline(
            FunctionSlot slot,
            JitExecState state,
            Object levelObj,
            Object execObj,
            double x, double y, double z,
            float yaw, float pitch,
            int ctxFlags,
            Object[] macroArgs
    ) throws Throwable {
        // Ultra-compact C2-inlinable fast path for hot Tier-4 macro-to-macro recursion (zero loop overhead!).
        CompilationGeneration<L, E> gen = this.activeGeneration;
        if (enabled && !closed && macroArgs != null && !gen.switchPoint().hasBeenInvalidated()) {
            MacroCallInterceptor<L, E> ic = this.macroCallInterceptor;
            if (ic != null) {
                MacroInterceptorSlotState ms = slot.macroInterceptorState;
                if (ms != null && ms.handle() != NO_INTERCEPTOR_HANDLE
                        && ms.generationId() == gen.generationId()) {
                    ExecOutcome out = ic.tryInvokeMacroWithHandle(
                            slot.id, ms.handle(), state, (L) levelObj, (E) execObj,
                            x, y, z, yaw, pitch, ctxFlags, macroArgs);
                    if (out == ExecOutcome.EXECUTED_OK) {
                        return;
                    }
                    if (out == ExecOutcome.PRE_EXEC_FALLBACK) {
                        gen.fallbackInvoker().invoke(slot.id, true, state, (L) levelObj, (E) execObj,
                                x, y, z, yaw, pitch, ctxFlags, macroArgs);
                        return;
                    }
                    if (out == ExecOutcome.MID_EXEC_FAILED) {
                        throw new CalleeExecutionFailure(null);
                    }
                }
            }
        }
        macroTrampolineSlow(slot, state, levelObj, execObj, x, y, z, yaw, pitch, ctxFlags, macroArgs);
    }

    @SuppressWarnings("unchecked")
    private void macroTrampolineSlow(
            FunctionSlot slot,
            JitExecState state,
            Object levelObj,
            Object execObj,
            double x, double y, double z,
            float yaw, float pitch,
            int ctxFlags,
            Object[] macroArgs
    ) throws Throwable {
        ResourceId fnId = slot.id;
        for (int attempt = 0; attempt < 8; attempt++) {
            CompilationGeneration<L, E> gen = this.activeGeneration;
            if (!enabled || closed) {
                gen.fallbackInvoker().invoke(fnId, true, state, (L) levelObj, (E) execObj,
                        x, y, z, yaw, pitch, ctxFlags, macroArgs);
                return;
            }
            if (gen.switchPoint().hasBeenInvalidated()) {
                synchronized (installLock) {
                    // Wait for in-flight reload/deopt transition to complete.
                }
                continue;
            }
            MacroCallInterceptor<L, E> interceptor = this.macroCallInterceptor;
            if (interceptor != null && macroArgs != null) {
                ExecOutcome intercepted;
                if (interceptor.supportsHandleCaching()) {
                    long genId = gen.generationId();
                    MacroInterceptorSlotState ms = slot.macroInterceptorState;
                    Object handle;
                    if (ms == null || ms.generationId() != genId) {
                        if (!gen.provider().functionExists(fnId)) {
                            gen.fallbackInvoker().invoke(fnId, true, state, (L) levelObj, (E) execObj,
                                    x, y, z, yaw, pitch, ctxFlags, macroArgs);
                            return;
                        }
                        Object resolved = interceptor.resolveMacroHandle(fnId);
                        handle = (resolved != null) ? resolved : NO_INTERCEPTOR_HANDLE;
                        cacheMacroInterceptorHandle(slot, genId, handle);
                    } else {
                        handle = ms.handle();
                    }
                    intercepted = (handle != NO_INTERCEPTOR_HANDLE)
                            ? interceptor.tryInvokeMacroWithHandle(
                                    fnId, handle, state, (L) levelObj, (E) execObj, x, y, z, yaw, pitch, ctxFlags, macroArgs)
                            : null;
                } else {
                    if (!gen.provider().functionExists(fnId)) {
                        gen.fallbackInvoker().invoke(fnId, true, state, (L) levelObj, (E) execObj,
                                x, y, z, yaw, pitch, ctxFlags, macroArgs);
                        return;
                    }
                    intercepted = interceptor.tryInvokeMacro(
                            fnId, state, (L) levelObj, (E) execObj, x, y, z, yaw, pitch, ctxFlags, macroArgs);
                }
                if (intercepted == ExecOutcome.EXECUTED_OK) {
                    return;
                }
                if (intercepted == ExecOutcome.PRE_EXEC_FALLBACK) {
                    gen.fallbackInvoker().invoke(fnId, true, state, (L) levelObj, (E) execObj,
                            x, y, z, yaw, pitch, ctxFlags, macroArgs);
                    return;
                }
                if (intercepted == ExecOutcome.MID_EXEC_FAILED) {
                    throw new CalleeExecutionFailure(null);
                }
            } else if (!gen.provider().functionExists(fnId)) {
                gen.fallbackInvoker().invoke(fnId, true, state, (L) levelObj, (E) execObj,
                        x, y, z, yaw, pitch, ctxFlags, macroArgs);
                return;
            }
            FunctionSlot activeSlot = getOrCreateSlotForGeneration(fnId, true, gen);
            if (activeSlot == null) {
                continue;
            }
            CompiledSlotState fastState = null;
            boolean staleObserved = false;
            synchronized (installLock) {
                if (this.activeGeneration.generationId() != gen.generationId()
                        || gen.switchPoint().hasBeenInvalidated()) {
                    continue;
                }
                Tier cur = activeSlot.tier.get();
                if (cur == Tier.TIER_1_COMPILED || cur == Tier.TIER_2_SPECIALIZED) {
                    CompiledSlotState cs = activeSlot.compiledState;
                    if (cs != null && cs.generationId() == gen.generationId()
                            && !hasObjectiveChangedSince(cs.assumedDummyObjectives(), cs.objSnapStamp())) {
                        fastState = cs;
                    } else if (cs != null) {
                        staleObserved = true;
                    }
                }
            }
            if (staleObserved) {
                continue;
            }
            if (fastState != null && macroArgs != null
                    && !hasObjectiveChangedSince(fastState.assumedDummyObjectives(), fastState.objSnapStamp())
                    && gen.provider().validateMacroArgs(fastState.macroParams(), macroArgs)) {
                invokeCalleeCompiled(activeSlot, gen.generationId(), fastState, state, levelObj, execObj,
                        x, y, z, yaw, pitch, ctxFlags, macroArgs);
                return;
            }

            Tier cur = activeSlot.tier.get();
            if (cur == Tier.TIER_0_FALLBACK && activeSlot.failedGeneration != gen.generationId()) {
                long count = activeSlot.invocations.incrementAndGet();
                if (count >= config.tier1Threshold()) {
                    CompiledSlotState compiled = promoteLazy(activeSlot, gen);
                    if (compiled != null && compiled.generationId() == gen.generationId()
                            && !hasObjectiveChangedSince(compiled.assumedDummyObjectives(), compiled.objSnapStamp())
                            && macroArgs != null
                            && gen.provider().validateMacroArgs(compiled.macroParams(), macroArgs)) {
                        invokeCalleeCompiled(activeSlot, gen.generationId(), compiled, state, levelObj, execObj,
                                x, y, z, yaw, pitch, ctxFlags, macroArgs);
                        return;
                    }
                }
            }
            if (this.activeGeneration.generationId() != gen.generationId()
                    || gen.switchPoint().hasBeenInvalidated()) {
                continue;
            }
            gen.fallbackInvoker().invoke(fnId, true, state, (L) levelObj, (E) execObj,
                    x, y, z, yaw, pitch, ctxFlags, macroArgs);
            return;
        }
        CompilationGeneration<L, E> gen = this.activeGeneration;
        gen.fallbackInvoker().invoke(fnId, true, state, (L) levelObj, (E) execObj,
                x, y, z, yaw, pitch, ctxFlags, macroArgs);
    }

    @SuppressWarnings("unchecked")
    private void interceptedMacroDispatch(
            FunctionSlot slot,
            CompilationGeneration<L, E> gen,
            MethodHandle erasedTier1Target,
            JitExecState state,
            Object levelObj,
            Object execObj,
            double x, double y, double z,
            float yaw, float pitch,
            int ctxFlags,
            Object[] macroArgs
    ) throws Throwable {
        ResourceId fnId = slot.id;
        MacroCallInterceptor<L, E> interceptor = this.macroCallInterceptor;
        if (interceptor != null && macroArgs != null) {
            ExecOutcome intercepted;
            if (interceptor.supportsHandleCaching()) {
                long genId = gen.generationId();
                MacroInterceptorSlotState ms = slot.macroInterceptorState;
                Object handle;
                if (ms == null || ms.generationId() != genId) {
                    Object resolved = interceptor.resolveMacroHandle(fnId);
                    handle = (resolved != null) ? resolved : NO_INTERCEPTOR_HANDLE;
                    cacheMacroInterceptorHandle(slot, genId, handle);
                } else {
                    handle = ms.handle();
                }
                intercepted = (handle != NO_INTERCEPTOR_HANDLE)
                        ? interceptor.tryInvokeMacroWithHandle(
                                fnId, handle, state, (L) levelObj, (E) execObj, x, y, z, yaw, pitch, ctxFlags, macroArgs)
                        : null;
            } else {
                intercepted = interceptor.tryInvokeMacro(
                        fnId, state, (L) levelObj, (E) execObj, x, y, z, yaw, pitch, ctxFlags, macroArgs);
            }
            if (intercepted == ExecOutcome.EXECUTED_OK) {
                return;
            }
            if (intercepted == ExecOutcome.PRE_EXEC_FALLBACK) {
                gen.fallbackInvoker().invoke(fnId, true, state, (L) levelObj, (E) execObj,
                        x, y, z, yaw, pitch, ctxFlags, macroArgs);
                return;
            }
            if (intercepted == ExecOutcome.MID_EXEC_FAILED) {
                throw new CalleeExecutionFailure(null);
            }
        }
        erasedTier1Target.invokeExact(state, levelObj, execObj, x, y, z, yaw, pitch, ctxFlags, macroArgs);
    }

    private void invokeCalleeCompiled(
            FunctionSlot slot,
            long genId,
            CompiledSlotState compiled,
            JitExecState state,
            Object levelObj,
            Object execObj,
            double x, double y, double z,
            float yaw, float pitch,
            int ctxFlags,
            Object[] macroArgs
    ) throws Throwable {
        final int savedSpillDepth = state != null ? state.spillDepth : 0;
        JitExecState.CalleeFaultHandler prevFaultHandler = state != null ? state.calleeFaultHandler : null;
        if (state != null) {
            state.calleeFaultHandler = this;
        }
        try {
            if (slot.isMacro) {
                CompiledMacroEntry entry = compiled.macroEntry();
                if (entry != null) {
                    entry.invoke(state, levelObj, execObj, x, y, z, yaw, pitch, ctxFlags, macroArgs);
                } else {
                    compiled.erasedEntryHandle().invokeExact(
                            state, levelObj, execObj, x, y, z, yaw, pitch, ctxFlags, macroArgs);
                }
            } else {
                CompiledPlainEntry entry = compiled.plainEntry();
                if (entry != null) {
                    entry.invoke(state, levelObj, execObj, x, y, z, yaw, pitch, ctxFlags);
                } else {
                    compiled.erasedEntryHandle().invokeExact(
                            state, levelObj, execObj, x, y, z, yaw, pitch, ctxFlags);
                }
            }
        } catch (VirtualMachineError vme) {
            throw vme;
        } catch (CalleeExecutionFailure cef) {
            throw cef;
        } catch (Throwable t) {
            if (isVerifyFailFastError(t)) {
                throw t;
            }
            executionFailures.incrementAndGet();
            if (compiled.isCluster()) {
                demoteFailedCluster(slot, genId);
            } else {
                invalidateFailedSlot(slot, genId);
                listener.onExecutionFailed(slot.id, genId, t);
            }
            throw new CalleeExecutionFailure(t);
        } finally {
            if (state != null) {
                state.calleeFaultHandler = prevFaultHandler;
                state.unwindLeakedSpillFrames(savedSpillDepth);
            }
        }
    }

    private TagDispatchCache getOrBuildTagDispatchCache(ResourceId tagId, CompilationGeneration<L, E> gen) {
        long genId = gen.generationId();
        TagDispatchCache cached = tagDispatchCaches.get(tagId);
        if (cached != null && cached.generationId() == genId) {
            return cached;
        }
        List<ResourceId> targets = gen.provider().resolveTagTargets(tagId);
        List<TagDispatchEntry> list = new ArrayList<>(targets.size());
        for (int i = 0; i < targets.size(); i++) {
            ResourceId targetId = targets.get(i);
            if (!gen.provider().functionExists(targetId)) continue;
            FunctionSlot targetSlot = getOrCreateSlotForGeneration(targetId, false, gen);
            if (targetSlot != null) {
                list.add(new TagDispatchEntry(targetId, targetSlot));
            }
        }
        TagDispatchCache built = new TagDispatchCache(genId, list.toArray(new TagDispatchEntry[0]));
        synchronized (installLock) {
            if (!closed && activeGeneration.generationId() == genId) {
                tagDispatchCaches.put(tagId, built);
            }
        }
        return built;
    }

    @SuppressWarnings("unchecked")
    private void tagDispatch(
            ResourceId tagId,
            JitExecState state,
            Object levelObj,
            Object execObj,
            double x, double y, double z,
            float yaw, float pitch,
            int ctxFlags
    ) throws Throwable {
        if (closed) return;
        boolean shortCircuitReturn = state.returnRunTagCall;
        state.returnRunTagCall = false;
        CompilationGeneration<L, E> gen = this.activeGeneration;
        TagDispatchCache cache = getOrBuildTagDispatchCache(tagId, gen);
        TagDispatchEntry[] entries = cache.entries();
        boolean anyReturned = false;
        boolean anySuccess = false;
        int sumValue = 0;
        for (int i = 0; i < entries.length; i++) {
            if (state.remainingQuota <= 0 || closed) break;
            TagDispatchEntry entry = entries[i];
            state.hasReturned = false;
            state.returnSuccess = false;
            state.returnValue = 0;
            if (!enabled) {
                this.activeGeneration.fallbackInvoker().invoke(entry.id(), false, state, (L) levelObj, (E) execObj,
                        x, y, z, yaw, pitch, ctxFlags, null);
            } else {
                FunctionSlot targetSlot = entry.slot();
                CompiledSlotState cs = targetSlot.compiledState;
                Tier cur = targetSlot.tier.get();
                CompilationGeneration<L, E> curGen = this.activeGeneration;
                if (cs != null
                        && (cur == Tier.TIER_1_COMPILED || cur == Tier.TIER_2_SPECIALIZED)
                        && cs.generationId() == curGen.generationId()
                        && !curGen.switchPoint().hasBeenInvalidated()
                        && !hasObjectiveChangedSince(cs)) {
                    if (cur == Tier.TIER_1_COMPILED) {
                        maybeScheduleTier2Cluster(targetSlot, curGen, cs, state);
                    }
                    invokeCalleeCompiled(targetSlot, curGen.generationId(), cs, state, levelObj, execObj,
                            x, y, z, yaw, pitch, ctxFlags, null);
                } else {
                    plainTrampoline(entry.id(), state, levelObj, execObj, x, y, z, yaw, pitch, ctxFlags);
                }
            }
            if (state.hasReturned) {
                if (shortCircuitReturn) {
                    // Vanilla FunctionCommand.queueFunctionsAsReturn: first returning tag member
                    // immediately discards remaining tag members and returns its value!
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
