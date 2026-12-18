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
import com.mcfjit.jit.abi.JitExecState;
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
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Tiered JVM Bytecode JIT Engine for {@code .mcfunction} datapacks:
 * <ul>
 *   <li><b>Tier-0</b>: Interpreted counting trampoline promoting hot functions lazily at {@code tier1Threshold}</li>
 *   <li><b>Tier-1</b>: Optimized Layer-1 IR &rarr; Layer-2 CFG &rarr; OW2 ASM bytecode loaded as an unloadable
 *       Java 21 HiddenClass via {@code defineHiddenClassWithClassData(..., false)}</li>
 *   <li><b>Tier-2</b>: Atomic callsite specialization hot-swapped via {@link MutableCallSite#setTarget}
 *       + {@link MutableCallSite#syncAll} without recompiling callers</li>
 *   <li><b>/reload</b>: Instantaneous invalidation of all linked callsites via {@link SwitchPoint#invalidateAll}
 *       and release of strong hidden-class references for GC unloading</li>
 * </ul>
 */
public final class TieredJitEngine implements CallSiteResolver {

    public enum Tier {
        TIER_0_INTERPRETED,
        TIER_1_COMPILED,
        TIER_2_SPECIALIZED
    }

    public static final class FunctionSlot {
        final ResourceId id;
        final boolean isMacro;
        final MutableCallSite callSite;
        final AtomicInteger invocations = new AtomicInteger(0);
        volatile Tier tier = Tier.TIER_0_INTERPRETED;
        volatile McfBytecodeCompiler.CompiledArtifact artifact;
        volatile HiddenClassLoader.LoadedClass loadedClass;

        FunctionSlot(ResourceId id, boolean isMacro, MethodType type) {
            this.id = id;
            this.isMacro = isMacro;
            this.callSite = new MutableCallSite(type);
        }

        public Tier tier() { return tier; }
        public int invocations() { return invocations.get(); }
        public McfBytecodeCompiler.CompiledArtifact artifact() { return artifact; }
        public HiddenClassLoader.LoadedClass loadedClass() { return loadedClass; }
        public MutableCallSite callSite() { return callSite; }
    }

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
                            float.class, float.class, int.class, String.class));
            MH_MACRO_TRAMPOLINE = l.findVirtual(TieredJitEngine.class, "macroTrampoline",
                    MethodType.methodType(void.class, ResourceId.class,
                            JitExecState.class, Object.class, Object.class,
                            double.class, double.class, double.class,
                            float.class, float.class, int.class, String.class, Object[].class));
            MH_TAG_DISPATCH = l.findVirtual(TieredJitEngine.class, "tagDispatch",
                    MethodType.methodType(void.class, ResourceId.class,
                            JitExecState.class, Object.class, Object.class,
                            double.class, double.class, double.class,
                            float.class, float.class, int.class, String.class));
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

    private volatile IrPack rawPack;
    private volatile IrPack optimizedPack;
    private volatile EffectAnalyzer effectAnalyzer;
    private volatile ContextLivenessAnalysis livenessAnalysis;
    private volatile SelectorAliasAnalysis.SnapshotAnalysis snapshotAnalysis;
    private volatile SwitchPoint reloadSwitchPoint = new SwitchPoint();
    private final AtomicInteger reloadCount = new AtomicInteger(0);
    private final AtomicInteger tier2HotSwapCount = new AtomicInteger(0);

    private final Map<ResourceId, FunctionSlot> plainSlots = new ConcurrentHashMap<>();
    private final Map<ResourceId, FunctionSlot> macroSlots = new ConcurrentHashMap<>();
    private final Map<ResourceId, MutableCallSite> tagCallSites = new ConcurrentHashMap<>();

    public TieredJitEngine(IrPack pack) {
        this(pack, RuntimeAbiSpec.forMock(), IrPassPipeline.allEnabled(), true,
                McfBytecodeCompiler.DEFAULT_SPLIT_BUDGET_BYTES, 1, false);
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
        this.abi = Objects.requireNonNull(abi, "abi");
        this.pipeline = Objects.requireNonNull(pipeline, "pipeline");
        this.lowerer = new SemanticToCfgLowerer(enableSlotPromotion, pipeline.options().snapshotElimination());
        this.compiler = new McfBytecodeCompiler(abi, splitBudgetBytes);
        this.tier1Threshold = Math.max(1, tier1Threshold);
        this.verifyBytecodeOnCompile = verifyBytecodeOnCompile;
        installPack(pack);
    }

    private void installPack(IrPack pack) {
        this.rawPack = Objects.requireNonNull(pack, "pack");
        this.optimizedPack = pipeline.run(pack);
        this.effectAnalyzer = new EffectAnalyzer(optimizedPack);
        this.livenessAnalysis = new ContextLivenessAnalysis(optimizedPack, effectAnalyzer);
        this.snapshotAnalysis = SelectorAliasAnalysis.analyzeSnapshots(optimizedPack, effectAnalyzer);
    }

    public IrPack rawPack() { return rawPack; }
    public IrPack currentPack() { return optimizedPack; }
    public SwitchPoint currentSwitchPoint() { return reloadSwitchPoint; }
    public int reloadCount() { return reloadCount.get(); }
    public int tier2HotSwapCount() { return tier2HotSwapCount.get(); }
    public RuntimeAbiSpec abi() { return abi; }
    public SelectorAliasAnalysis.SnapshotAnalysis snapshotAnalysis() { return snapshotAnalysis; }

    public Tier tierOf(ResourceId id) {
        IrFunction fn = optimizedPack.function(id);
        boolean isMacro = fn != null && fn.kind() == FunctionKind.STRUCTURED_MACRO;
        FunctionSlot slot = (isMacro ? macroSlots : plainSlots).get(id);
        return slot == null ? Tier.TIER_0_INTERPRETED : slot.tier();
    }

    public int invocationCount(ResourceId id) {
        IrFunction fn = optimizedPack.function(id);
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

    // ---- CallSiteResolver (used by McfBytecodeCompiler for INVOKEDYNAMIC) ----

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
            MutableCallSite mcs = new MutableCallSite(abi.plainMethodType());
            MethodHandle dispatch = boundTagHandle(id);
            mcs.setTarget(reloadSwitchPoint.guardWithTest(dispatch, dispatch));
            return mcs;
        });
    }

    private FunctionSlot getOrCreateSlot(ResourceId id, boolean isMacro) {
        Map<ResourceId, FunctionSlot> map = isMacro ? macroSlots : plainSlots;
        return map.computeIfAbsent(id, key -> {
            MethodType mt = isMacro ? abi.macroMethodType() : abi.plainMethodType();
            FunctionSlot slot = new FunctionSlot(key, isMacro, mt);
            MethodHandle tramp = isMacro ? boundMacroTrampoline(key) : boundPlainTrampoline(key);
            slot.callSite.setTarget(reloadSwitchPoint.guardWithTest(tramp, tramp));
            return slot;
        });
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
     * Eagerly compiles {@code fnId} to Tier-1 bytecode and installs it on its {@link MutableCallSite}
     * guarded by the active {@link SwitchPoint}.
     */
    public synchronized HiddenClassLoader.LoadedClass compileNow(ResourceId fnId) {
        IrFunction fn = optimizedPack.function(fnId);
        if (fn == null) {
            throw new IllegalArgumentException("Unknown function: " + fnId);
        }
        if (fn.kind() == FunctionKind.DYNAMIC_MACRO) {
            throw new IllegalArgumentException("Cannot AOT-compile DYNAMIC_MACRO directly: " + fnId);
        }
        boolean isMacro = fn.kind() == FunctionKind.STRUCTURED_MACRO;
        FunctionSlot slot = getOrCreateSlot(fnId, isMacro);
        if (slot.loadedClass != null && slot.tier != Tier.TIER_0_INTERPRETED) {
            return slot.loadedClass;
        }
        return compileAndInstall(slot, fn, Tier.TIER_1_COMPILED);
    }

    /**
     * Tier-2 specialization: compiles {@code specializedFn} into a fresh HiddenClass and atomically
     * hot-swaps the existing {@link MutableCallSite} via {@link MutableCallSite#setTarget} +
     * {@link MutableCallSite#syncAll}. Already-compiled callers immediately jump to the Tier-2
     * implementation without recompilation!
     */
    public synchronized HiddenClassLoader.LoadedClass hotSwapTier2(ResourceId fnId, IrFunction specializedFn) {
        boolean isMacro = specializedFn.kind() == FunctionKind.STRUCTURED_MACRO;
        FunctionSlot slot = getOrCreateSlot(fnId, isMacro);
        // Run passes on specializedFn in context of current pack
        IrPack tempPack = optimizedPack.toBuilder().addFunction(specializedFn).build();
        IrPack optTemp = pipeline.run(tempPack);
        IrFunction optFn = optTemp.function(fnId);
        HiddenClassLoader.LoadedClass loaded = compileAndInstall(slot, optFn, Tier.TIER_2_SPECIALIZED);
        tier2HotSwapCount.incrementAndGet();
        return loaded;
    }

    private HiddenClassLoader.LoadedClass compileAndInstall(FunctionSlot slot, IrFunction fn, Tier targetTier) {
        McfBytecodeCompiler.CompiledArtifact artifact = compiler.compileFunction(
                fn, optimizedPack, lowerer, effectAnalyzer, livenessAnalysis, snapshotAnalysis, this);
        if (verifyBytecodeOnCompile) {
            HiddenClassLoader.verifyBytecode(artifact.bytecode());
        }
        MethodType mt = artifact.isMacro() ? abi.macroMethodType() : abi.plainMethodType();
        HiddenClassLoader.LoadedClass loaded = HiddenClassLoader.defineHidden(
                artifact.bytecode(), artifact.constPool(), artifact.entryMethodName(), mt);

        MethodHandle fallback = artifact.isMacro() ? boundMacroTrampoline(fn.id()) : boundPlainTrampoline(fn.id());
        MethodHandle guarded = reloadSwitchPoint.guardWithTest(loaded.entryHandle(), fallback);
        slot.artifact = artifact;
        slot.loadedClass = loaded;
        slot.tier = targetTier;
        slot.callSite.setTarget(guarded);
        MutableCallSite.syncAll(new MutableCallSite[]{slot.callSite});
        return loaded;
    }

    // ---- /reload Invalidation via SwitchPoint.invalidateAll ----

    /**
     * Atomically reloads the datapack:
     * <ol>
     *   <li>Replaces the active {@link SwitchPoint} and invalidates the old one via {@link SwitchPoint#invalidateAll}</li>
     *   <li>Releases all strong references to retired hidden classes (allowing clean JVM GC unloading)</li>
     *   <li>Re-targets all existing {@link MutableCallSite}s to the reloaded pack under the new {@link SwitchPoint}</li>
     * </ol>
     */
    public synchronized void reload(IrPack newPack) {
        SwitchPoint oldSp = this.reloadSwitchPoint;
        SwitchPoint newSp = new SwitchPoint();
        this.reloadSwitchPoint = newSp;
        installPack(newPack);
        reloadCount.incrementAndGet();

        List<MutableCallSite> toSync = new ArrayList<>();
        for (FunctionSlot slot : plainSlots.values()) {
            slot.artifact = null;
            slot.loadedClass = null;
            slot.tier = Tier.TIER_0_INTERPRETED;
            slot.invocations.set(0);
            MethodHandle tramp = boundPlainTrampoline(slot.id);
            slot.callSite.setTarget(newSp.guardWithTest(tramp, tramp));
            toSync.add(slot.callSite);
        }
        for (FunctionSlot slot : macroSlots.values()) {
            slot.artifact = null;
            slot.loadedClass = null;
            slot.tier = Tier.TIER_0_INTERPRETED;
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
        SwitchPoint.invalidateAll(new SwitchPoint[]{oldSp});
    }

    // ---- Execution API ----

    /**
     * Returns the dynamic invoker {@link MethodHandle} backed by the function's {@link MutableCallSite}.
     * Callers can cache this handle across Tier-0 &rarr; Tier-1 &rarr; Tier-2 transitions and {@code /reload}!
     */
    public MethodHandle dynamicInvoker(ResourceId fnId) {
        IrFunction fn = optimizedPack.function(fnId);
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
        execute(fnId, state, world, executor, x, y, z, yaw, pitch, AnchorKind.FEET.flagBit(), "minecraft:overworld");
    }

    public void execute(
            ResourceId fnId,
            JitExecState state,
            MockWorld world,
            MockEntity executor,
            double x, double y, double z,
            float yaw, float pitch,
            int ctxFlags,
            String dim
    ) {
        state.runtimeHost = this;
        try {
            MethodHandle mh = getOrCreateSlot(fnId, false).callSite.dynamicInvoker();
            mh.invoke(state, world, executor, x, y, z, yaw, pitch, ctxFlags, dim);
        } catch (Throwable t) {
            throw new RuntimeException("JIT execution failed for " + fnId, t);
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
                AnchorKind.FEET.flagBit(), "minecraft:overworld", macroArgs);
    }

    public void executeMacro(
            ResourceId fnId,
            JitExecState state,
            MockWorld world,
            MockEntity executor,
            double x, double y, double z,
            float yaw, float pitch,
            int ctxFlags,
            String dim,
            Object[] macroArgs
    ) {
        state.runtimeHost = this;
        try {
            MethodHandle mh = getOrCreateSlot(fnId, true).callSite.dynamicInvoker();
            mh.invoke(state, world, executor, x, y, z, yaw, pitch, ctxFlags, dim, macroArgs);
        } catch (Throwable t) {
            throw new RuntimeException("JIT macro execution failed for " + fnId, t);
        }
    }

    public Object[] bindMacroArgs(ResourceId fnId, Map<String, Object> namedArgs) {
        IrFunction fn = optimizedPack.function(fnId);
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
            int ctxFlags,
            String dim
    ) throws Throwable {
        FunctionSlot slot = getOrCreateSlot(fnId, false);
        IrFunction fn = optimizedPack.function(fnId);
        if (fn == null) return;

        int count = slot.invocations.incrementAndGet();
        if (fn.kind() == FunctionKind.PLAIN && count >= tier1Threshold) {
            HiddenClassLoader.LoadedClass loaded = compileNow(fnId);
            loaded.entryHandle().invoke(state, levelObj, execObj, x, y, z, yaw, pitch, ctxFlags, dim);
            return;
        }
        runTier0Interpreted(fnId, state, levelObj, execObj, x, y, z, yaw, pitch, ctxFlags, dim, Map.of());
    }

    private void macroTrampoline(
            ResourceId fnId,
            JitExecState state,
            Object levelObj,
            Object execObj,
            double x, double y, double z,
            float yaw, float pitch,
            int ctxFlags,
            String dim,
            Object[] macroArgs
    ) throws Throwable {
        FunctionSlot slot = getOrCreateSlot(fnId, true);
        IrFunction fn = optimizedPack.function(fnId);
        if (fn == null) return;

        int count = slot.invocations.incrementAndGet();
        if (fn.kind() == FunctionKind.STRUCTURED_MACRO && count >= tier1Threshold) {
            HiddenClassLoader.LoadedClass loaded = compileNow(fnId);
            loaded.entryHandle().invoke(state, levelObj, execObj, x, y, z, yaw, pitch, ctxFlags, dim, macroArgs);
            return;
        }
        Map<String, Object> named = new LinkedHashMap<>();
        for (int i = 0; i < fn.params().size() && macroArgs != null && i < macroArgs.length; i++) {
            named.put(fn.params().get(i).name(), macroArgs[i]);
        }
        runTier0Interpreted(fnId, state, levelObj, execObj, x, y, z, yaw, pitch, ctxFlags, dim, named);
    }

    private void runTier0Interpreted(
            ResourceId fnId,
            JitExecState state,
            Object levelObj,
            Object execObj,
            double x, double y, double z,
            float yaw, float pitch,
            int ctxFlags,
            String dim,
            Map<String, Object> macroArgs
    ) {
        if (!(levelObj instanceof MockWorld world)) {
            throw new IllegalStateException("Tier-0 interpreter requires MockWorld, got: " + levelObj);
        }
        MockEntity exec = (MockEntity) execObj;
        AnchorKind anchor = AnchorKind.fromFlagBit(ctxFlags);
        VanillaReferenceInterpreter interp = new VanillaReferenceInterpreter(rawPack);
        VanillaReferenceInterpreter.ExecResult res = interp.execute(
                fnId, world, exec, x, y, z, yaw, pitch, dim, anchor, macroArgs,
                new VanillaReferenceInterpreter.ExecConfig(Math.max(0, state.remainingQuota), Math.max(0, state.remainingForks))
        );
        state.remainingQuota -= res.commandsExecuted();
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
            int ctxFlags,
            String dim
    ) throws Throwable {
        List<ResourceId> targets = optimizedPack.tagTargets(tagId);
        for (int i = 0; i < targets.size(); i++) {
            if (state.remainingQuota <= 0) break;
            state.hasReturned = false;
            MethodHandle targetMh = getOrCreateSlot(targets.get(i), false).callSite.dynamicInvoker();
            targetMh.invoke(state, levelObj, execObj, x, y, z, yaw, pitch, ctxFlags, dim);
            state.hasReturned = false;
        }
    }
}
