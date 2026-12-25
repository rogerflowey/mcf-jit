package com.mcfjit.runtime;

import com.mcfjit.ir.analysis.EffectSummary;
import com.mcfjit.ir.interp.MockEntity;
import com.mcfjit.ir.interp.MockWorld;
import com.mcfjit.ir.interp.VanillaReferenceInterpreter;
import com.mcfjit.ir.model.*;
import com.mcfjit.ir.parser.McFunctionParser;
import com.mcfjit.ir.pass.IrPassPipeline;
import com.mcfjit.jit.abi.BridgeDomain;
import com.mcfjit.jit.abi.JitExecState;
import com.mcfjit.jit.abi.MockRuntimeOps;
import com.mcfjit.jit.abi.RuntimeAbiSpec;
import com.mcfjit.jit.codegen.HiddenClassLoader;
import org.junit.jupiter.api.Test;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.SwitchPoint;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Comprehensive verification of {@link TieredCallSiteRuntime} (ADR-4 &amp; ADR-7):
 * <ul>
 *   <li>Lazy promotion with ZERO eager {@code /reload} parsing/compilation + Tier-2 hot-swap</li>
 *   <li>Async mega-function compilation + immediate stale-queue draining on {@code /reload}</li>
 *   <li>Race-free concurrent slot creation vs {@code /reload} (zero ghost slots or stale SwitchPoints)</li>
 *   <li>3-state {@link ExecOutcome} semantics (mid-exec failure NEVER double-executes in Tier-0)</li>
 *   <li>{@link VirtualMachineError} transparency (NEVER swallowed!)</li>
 *   <li>Runtime assumption deoptimization ({@link TieredCallSiteRuntime#invalidateAssumption(String)})</li>
 *   <li>{@link JitExecState#scrub()} pooling, and deterministic {@link TieredCallSiteRuntime#close()}</li>
 * </ul>
 */
public class TieredCallSiteRuntimeTest {

    public static final class FaultyBridge {
        public static void explodeMidExec(JitExecState state, MockWorld level) {
            level.setScore("#partial", "s", level.getScore("#partial", "s") + 1);
            throw new IllegalStateException("mid-exec-boom");
        }

        public static void triggerOom(JitExecState state, MockWorld level) {
            throw new OutOfMemoryError("synthetic-oom");
        }
    }

    private static Tier0FallbackInvoker<MockWorld, MockEntity> mockFallback(AtomicReference<IrPack> packRef, AtomicInteger calls) {
        return (fnId, isMacro, state, world, exec, x, y, z, yaw, pitch, ctxFlags, macroArgs) -> {
            calls.incrementAndGet();
            IrPack pack = packRef.get();
            if (pack == null || pack.function(fnId) == null) return;
            Map<String, Object> named = Map.of();
            if (isMacro && macroArgs != null) {
                IrFunction fn = pack.function(fnId);
                Map<String, Object> m = new LinkedHashMap<>();
                for (int i = 0; i < fn.params().size() && i < macroArgs.length; i++) {
                    m.put(fn.params().get(i).name(), macroArgs[i]);
                }
                named = m;
            }
            VanillaReferenceInterpreter.ExecResult res = new VanillaReferenceInterpreter(pack).execute(
                    fnId, world, exec, x, y, z, yaw, pitch, AnchorKind.fromFlagBit(ctxFlags), named,
                    new VanillaReferenceInterpreter.ExecConfig(Math.max(0, state.remainingQuota), Math.max(0, state.remainingForks)));
            state.remainingQuota -= res.commandsExecuted();
            state.remainingForks -= res.forksConsumed();
            state.hasReturned = res.hasReturned();
            state.returnSuccess = res.returnSuccess();
            state.returnValue = res.returnValue();
        };
    }

    private static String buildMegaSource(int lines, int marker) {
        StringBuilder sb = new StringBuilder();
        sb.append("scoreboard players set #acc mega 0\n");
        for (int i = 1; i <= lines; i++) {
            sb.append("execute if score #acc mega matches -1000000..1000000 run scoreboard players add #acc mega ")
                    .append((i % 3) + 1).append("\n");
        }
        sb.append("scoreboard players set #ver mega ").append(marker).append("\n");
        return sb.toString();
    }

    // ---- 1. Lazy Promotion, Zero Eager /reload Compile & Tier-2 Hot-Swap ----

    @Test
    void lazyPromotionHasZeroEagerReloadCompileAndSupportsTier2HotSwap() throws Throwable {
        IrPack packV1 = new McFunctionParser.PackSourceBuilder()
                .dummyObjective("s")
                .function("demo:cold", "scoreboard players set #cold s 1\n")
                .function("demo:callee", "scoreboard players set #x s 10\n")
                .function("demo:caller", "function demo:callee\n")
                .build();
        AtomicReference<IrPack> packRef = new AtomicReference<>(packV1);
        AtomicInteger loadClosureCalls = new AtomicInteger(0);
        AtomicInteger fallbackCalls = new AtomicInteger(0);

        LazyFunctionProvider spyProvider = new LazyFunctionProvider() {
            final LazyFunctionProvider delegate = LazyFunctionProvider.fromStaticPack(packV1);
            @Override public int estimateOpCount(ResourceId fnId) { return delegate.estimateOpCount(fnId); }
            @Override public List<ResourceId> resolveTagTargets(ResourceId tagId) { return delegate.resolveTagTargets(tagId); }
            @Override public Map<String, ObjectiveKind> snapshotObjectiveKinds() { return delegate.snapshotObjectiveKinds(); }
            @Override public Optional<IrPack> loadClosurePack(ResourceId rootId, boolean expectMacro, Map<String, ObjectiveKind> objKinds) {
                loadClosureCalls.incrementAndGet();
                return delegate.loadClosurePack(rootId, expectMacro, objKinds);
            }
        };

        RuntimeConfig cfg = RuntimeConfig.builder(MockRuntimeOps.abiSpec())
                .tier1Threshold(3)
                .pipeline(new IrPassPipeline(IrPassPipeline.Options.structuralOnly().withFunctionInline(false)))
                .verifyBytecodeOnCompile(true)
                .build();

        try (TieredCallSiteRuntime<MockWorld, MockEntity> rt = new TieredCallSiteRuntime<>(
                cfg, spyProvider, mockFallback(packRef, fallbackCalls))) {
            // ZERO eager parsing/compiling at construction!
            assertEquals(0, loadClosureCalls.get());
            assertEquals(0, rt.compiledCount());

            ResourceId callerId = ResourceId.parse("demo:caller");
            ResourceId calleeId = ResourceId.parse("demo:callee");
            MockWorld w = new MockWorld();
            MockEntity p = w.spawnEntity("minecraft:player", "P", 0, 64, 0);

            // Calls 1 & 2 (< threshold=3) stay Tier-0 (PRE_EXEC_FALLBACK) with ZERO lazy IR loads!
            assertEquals(ExecOutcome.PRE_EXEC_FALLBACK,
                    rt.executeOrFallback(callerId, new JitExecState(), w, p, 0, 64, 0, 0, 0, 0));
            assertEquals(ExecOutcome.PRE_EXEC_FALLBACK,
                    rt.executeOrFallback(callerId, new JitExecState(), w, p, 0, 64, 0, 0, 0, 0));
            assertEquals(0, loadClosureCalls.get(), "Cold calls below threshold MUST NOT load IR!");
            assertEquals(2, fallbackCalls.get());
            assertEquals(10, w.getScore("#x", "s"));

            // Call 3 promotes caller lazily to TIER_1_COMPILED and executes natively!
            w.setScore("#x", "s", 0);
            assertEquals(ExecOutcome.EXECUTED_OK,
                    rt.executeOrFallback(callerId, new JitExecState(), w, p, 0, 64, 0, 0, 0, 0));
            assertEquals(TieredCallSiteRuntime.Tier.TIER_1_COMPILED, rt.tierOf(callerId));
            assertEquals(1, loadClosureCalls.get());
            assertEquals(10, w.getScore("#x", "s"));
            assertEquals(TieredCallSiteRuntime.Tier.TIER_0_FALLBACK, rt.tierOf(ResourceId.parse("demo:cold")),
                    "Uninvoked cold functions MUST NEVER be compiled!");

            // Cache caller's dynamicInvoker, compile callee, then Tier-2 hot-swap callee WITHOUT recompiling caller!
            Class<?> callerHidden = rt.loadedClass(callerId).hiddenClass();
            MethodHandle callerInvoker = rt.dynamicInvoker(callerId);
            rt.compileNow(calleeId);
            IrFunction tier2Callee = new McFunctionParser().parseFunction(calleeId, "scoreboard players set #x s 42\n");
            rt.hotSwapTier2(calleeId, tier2Callee);
            assertEquals(TieredCallSiteRuntime.Tier.TIER_2_SPECIALIZED, rt.tierOf(calleeId));
            assertSame(callerHidden, rt.loadedClass(callerId).hiddenClass());
            assertEquals(1, rt.tier2HotSwapCount());

            w.setScore("#x", "s", 0);
            callerInvoker.invoke(new JitExecState(), w, p, 0.0, 64.0, 0.0, 0f, 0f, 0);
            assertEquals(42, w.getScore("#x", "s"));
        }
    }

    // ---- 2. Stale-Queue Draining on /reload ----

    @Test
    void reloadImmediatelyDrainsObsoleteQueuedAsyncCompilationsWithoutStarvingNewGeneration() throws Throwable {
        McFunctionParser.PackSourceBuilder b1 = new McFunctionParser.PackSourceBuilder().dummyObjective("mega");
        McFunctionParser.PackSourceBuilder b2 = new McFunctionParser.PackSourceBuilder().dummyObjective("mega");
        List<ResourceId> ids = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            String name = "demo:mega_" + i;
            ids.add(ResourceId.parse(name));
            b1.function(name, buildMegaSource(220, 100 + i));
            b2.function(name, buildMegaSource(220, 200 + i));
        }
        IrPack packV1 = b1.build();
        IrPack packV2 = b2.build();
        AtomicReference<IrPack> packRef = new AtomicReference<>(packV1);
        AtomicInteger fallbackCalls = new AtomicInteger(0);
        List<String> discardReasons = new CopyOnWriteArrayList<>();

        CompilationListener listener = new CompilationListener() {
            @Override
            public void onCompileDiscarded(ResourceId fnId, long generationId, String reason) {
                discardReasons.add(fnId + ":" + reason);
            }
        };

        RuntimeConfig cfg = RuntimeConfig.builder(MockRuntimeOps.abiSpec())
                .tier1Threshold(1)
                .asyncCompileOpThreshold(150)
                .verifyBytecodeOnCompile(false)
                .build();

        try (TieredCallSiteRuntime<MockWorld, MockEntity> rt = new TieredCallSiteRuntime<>(
                cfg, LazyFunctionProvider.fromStaticPack(packV1), mockFallback(packRef, fallbackCalls), listener)) {

            CountDownLatch task0Paused = new CountDownLatch(1);
            CountDownLatch releaseTask0 = new CountDownLatch(1);
            AtomicInteger hookCalls = new AtomicInteger(0);
            rt.setAsyncCompileTestHook(() -> {
                if (hookCalls.getAndIncrement() == 0) {
                    task0Paused.countDown();
                    try {
                        assertTrue(releaseTask0.await(10, TimeUnit.SECONDS));
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
            });

            MockWorld w = new MockWorld();
            MockEntity p = w.spawnEntity("minecraft:player", "P", 0, 64, 0);

            // Submit task 0 and wait until the worker thread is paused inside task 0
            assertEquals(ExecOutcome.PRE_EXEC_FALLBACK,
                    rt.executeOrFallback(ids.get(0), new JitExecState(), w, p, 0, 64, 0, 0, 0, 0));
            assertTrue(task0Paused.await(5, TimeUnit.SECONDS));

            // Queue tasks 1..9 behind paused task 0
            for (int i = 1; i < 10; i++) {
                assertEquals(ExecOutcome.PRE_EXEC_FALLBACK,
                        rt.executeOrFallback(ids.get(i), new JitExecState(), w, p, 0, 64, 0, 0, 0, 0));
            }
            assertEquals(9, rt.queuedAsyncCompiles(), "Tasks 1..9 must be queued behind paused task 0");
            assertEquals(10, rt.pendingAsyncCompiles());

            // Perform /reload WHILE task 0 is still paused!
            packRef.set(packV2);
            rt.reload(LazyFunctionProvider.fromStaticPack(packV2));

            // Queued tasks 1..9 MUST be drained IMMEDIATELY BEFORE task 0 is even released!
            assertEquals(0, rt.queuedAsyncCompiles(), "Stale queued Gen-1 tasks MUST be drained immediately on /reload!");
            assertEquals(1, rt.pendingAsyncCompiles(), "Only currently executing task 0 should remain in-flight");
            assertEquals(9L, rt.asyncCompilesDiscarded(), "All 9 queued Gen-1 tasks must be counted as discarded");
            assertEquals(9, discardReasons.size());

            // Now release in-flight task 0 -> it must also be discarded cleanly!
            releaseTask0.countDown();
            assertTrue(rt.awaitPendingCompilations(10_000));
            assertEquals(10L, rt.asyncCompilesDiscarded());
            assertEquals(0L, rt.asyncCompilesCompleted());

            // Now trigger Gen-2 compilation for mega_0 -> completes cleanly with packV2 (200)!
            w.setScore("#ver", "mega", 0);
            rt.executeOrFallback(ids.get(0), new JitExecState(), w, p, 0, 64, 0, 0, 0, 0);
            assertEquals(200, w.getScore("#ver", "mega"));
            assertTrue(rt.awaitPendingCompilations(10_000));
            assertEquals(TieredCallSiteRuntime.Tier.TIER_1_COMPILED, rt.tierOf(ids.get(0)));

            w.setScore("#ver", "mega", 0);
            assertEquals(ExecOutcome.EXECUTED_OK,
                    rt.executeOrFallback(ids.get(0), new JitExecState(), w, p, 0, 64, 0, 0, 0, 0));
            assertEquals(200, w.getScore("#ver", "mega"));
        }
    }

    // ---- 3. Race-Free Concurrent Slot Creation vs /reload ----

    @Test
    void concurrentReloadAndSlotProbingNeverLeaksOrphanSlotsOrArmsStaleSwitchPoint() throws Exception {
        IrPack packA = new McFunctionParser.PackSourceBuilder()
                .dummyObjective("s")
                .function("demo:shared", "scoreboard players set #x s 1\n")
                .function("demo:only_a", "scoreboard players set #x s 2\n")
                .build();
        IrPack packB = new McFunctionParser.PackSourceBuilder()
                .dummyObjective("s")
                .function("demo:shared", "scoreboard players set #x s 3\n")
                .function("demo:only_b", "scoreboard players set #x s 4\n")
                .build();
        AtomicReference<IrPack> packRef = new AtomicReference<>(packA);
        AtomicInteger fallbackCalls = new AtomicInteger(0);

        RuntimeConfig cfg = RuntimeConfig.builder(MockRuntimeOps.abiSpec()).tier1Threshold(1).build();
        try (TieredCallSiteRuntime<MockWorld, MockEntity> rt = new TieredCallSiteRuntime<>(
                cfg, LazyFunctionProvider.fromStaticPack(packA), mockFallback(packRef, fallbackCalls))) {

            AtomicBoolean stop = new AtomicBoolean(false);
            ExecutorService pool = Executors.newFixedThreadPool(4);
            List<Future<?>> futures = new ArrayList<>();
            ResourceId sharedId = ResourceId.parse("demo:shared");
            ResourceId onlyAId = ResourceId.parse("demo:only_a");
            ResourceId onlyBId = ResourceId.parse("demo:only_b");

            // 3 reader/executor threads concurrently hammering tryExecute & dynamicInvoker
            for (int t = 0; t < 3; t++) {
                futures.add(pool.submit(() -> {
                    MockWorld w = new MockWorld();
                    MockEntity p = w.spawnEntity("minecraft:player", "P", 0, 64, 0);
                    while (!stop.get()) {
                        rt.executeOrFallback(sharedId, new JitExecState(), w, p, 0, 64, 0, 0, 0, 0);
                        rt.executeOrFallback(onlyAId, new JitExecState(), w, p, 0, 64, 0, 0, 0, 0);
                        rt.executeOrFallback(onlyBId, new JitExecState(), w, p, 0, 64, 0, 0, 0, 0);
                    }
                }));
            }

            // Reloader thread rapidly toggling packA <-> packB 60 times
            List<SwitchPoint> retiredSps = new ArrayList<>();
            for (int i = 0; i < 60; i++) {
                retiredSps.add(rt.currentSwitchPoint());
                IrPack next = (i % 2 == 0) ? packB : packA;
                packRef.set(next);
                rt.reload(LazyFunctionProvider.fromStaticPack(next));
            }
            stop.set(true);
            for (Future<?> f : futures) f.get(10, TimeUnit.SECONDS);
            pool.shutdownNow();

            // Final clean reload to packB: only_a must be pruned, all retired SwitchPoints invalidated, active SP live!
            retiredSps.add(rt.currentSwitchPoint());
            packRef.set(packB);
            rt.reload(LazyFunctionProvider.fromStaticPack(packB));

            for (SwitchPoint sp : retiredSps) {
                assertTrue(sp.hasBeenInvalidated(), "Every retired SwitchPoint MUST be invalidated!");
            }
            assertFalse(rt.currentSwitchPoint().hasBeenInvalidated(), "Active SwitchPoint MUST be valid!");
            assertEquals(TieredCallSiteRuntime.Tier.TIER_0_FALLBACK, rt.tierOf(onlyAId));

            // Execute sharedId under final packB -> MUST observe 3 (packB), never stale 1 (packA)!
            MockWorld finalW = new MockWorld();
            MockEntity finalP = finalW.spawnEntity("minecraft:player", "P", 0, 64, 0);
            assertEquals(ExecOutcome.EXECUTED_OK,
                    rt.executeOrFallback(sharedId, new JitExecState(), finalW, finalP, 0, 64, 0, 0, 0, 0));
            assertEquals(3, finalW.getScore("#x", "s"));
        }
    }

    // ---- 4. 3-State ExecOutcome & Immediate invalidateFailedSlot + VirtualMachineError Transparency ----

    @Test
    void midExecFailureInvalidatesSlotNeverDoubleExecutesAndNeverSwallowsVirtualMachineError() {
        OpDesc boomOp = OpDesc.builder("test.boom_mid_exec", "explodeMidExec")
                .category(OpDesc.OpCategory.ACTION)
                .returnType(ValueType.VOID)
                .needsState(true).needsLevel(true)
                .countsQuota(false).producesResult(false)
                .effect(EffectSummary.OPAQUE_BARRIER)
                .build();
        OpDesc oomOp = OpDesc.builder("test.oom_mid_exec", "triggerOom")
                .category(OpDesc.OpCategory.ACTION)
                .returnType(ValueType.VOID)
                .needsState(true).needsLevel(true)
                .countsQuota(false).producesResult(false)
                .effect(EffectSummary.OPAQUE_BARRIER)
                .build();

        RuntimeAbiSpec base = MockRuntimeOps.abiSpec();
        RuntimeAbiSpec faultyAbi = new RuntimeAbiSpec(
                FaultyBridge.class.getName().replace('.', '/'),
                base.execStateInternalName(),
                base.levelInternalName(),
                base.entityInternalName(),
                base.nbtInternalName(),
                MockWorld.class, MockEntity.class
        ).withDomainOwnerClasses(Map.of(
                BridgeDomain.SCORE, MockRuntimeOps.class,
                BridgeDomain.SELECTOR, MockRuntimeOps.class,
                BridgeDomain.ENTITY, MockRuntimeOps.class,
                BridgeDomain.BLOCK, MockRuntimeOps.class,
                BridgeDomain.NBT, MockRuntimeOps.class,
                BridgeDomain.COMMAND, MockRuntimeOps.class,
                BridgeDomain.PREDICATE, MockRuntimeOps.class
        ));

        ResourceId boomId = ResourceId.parse("demo:boom");
        ResourceId oomId = ResourceId.parse("demo:oom");
        IrPack pack = IrPack.builder()
                .dummyObjective("s")
                .addFunction(new IrFunction(boomId, FunctionKind.PLAIN, List.of(),
                        Region.of(new IrOp.Intrinsic(boomOp, List.of(), -1, 1)), ConstPool.EMPTY))
                .addFunction(new IrFunction(oomId, FunctionKind.PLAIN, List.of(),
                        Region.of(new IrOp.Intrinsic(oomOp, List.of(), -1, 1)), ConstPool.EMPTY))
                .build();

        AtomicInteger fallbackCalls = new AtomicInteger(0);
        AtomicInteger listenerExecFailures = new AtomicInteger(0);
        CompilationListener listener = new CompilationListener() {
            @Override
            public void onExecutionFailed(ResourceId fnId, long generationId, Throwable cause) {
                listenerExecFailures.incrementAndGet();
            }
        };

        RuntimeConfig cfg = RuntimeConfig.builder(faultyAbi).tier1Threshold(1).verifyBytecodeOnCompile(true).build();
        try (TieredCallSiteRuntime<MockWorld, MockEntity> rt = new TieredCallSiteRuntime<>(
                cfg, LazyFunctionProvider.fromStaticPack(pack),
                (fnId, isMacro, st, lvl, ex, x, y, z, yaw, pitch, fl, ma) -> fallbackCalls.incrementAndGet(),
                listener)) {

            MockWorld w = new MockWorld();

            // 1st call compiles boomId and executes it -> throws mid-exec -> MID_EXEC_FAILED, ZERO fallback!
            ExecOutcome out1 = rt.executeOrFallback(boomId, new JitExecState(), w, null, 0, 64, 0, 0, 0, 0);
            assertEquals(ExecOutcome.MID_EXEC_FAILED, out1);
            assertEquals(0, fallbackCalls.get(), "MID_EXEC_FAILED MUST NEVER double-execute in Tier-0!");
            assertEquals(1, w.getScore("#partial", "s"), "Partial side effect must have occurred exactly once");
            assertEquals(TieredCallSiteRuntime.Tier.FAILED_FALLBACK, rt.tierOf(boomId));
            assertNull(rt.loadedClass(boomId), "Failed slot MUST drop LoadedClass immediately");
            assertEquals(1, rt.executionFailures());
            assertEquals(1, listenerExecFailures.get());

            // 2nd call sees FAILED_FALLBACK -> returns PRE_EXEC_FALLBACK and safely delegates to Tier-0!
            ExecOutcome out2 = rt.executeOrFallback(boomId, new JitExecState(), w, null, 0, 64, 0, 0, 0, 0);
            assertEquals(ExecOutcome.PRE_EXEC_FALLBACK, out2);
            assertEquals(1, fallbackCalls.get());

            // OutOfMemoryError (VirtualMachineError) MUST propagate unswallowed!
            OutOfMemoryError oom = assertThrows(OutOfMemoryError.class,
                    () -> rt.executeOrFallback(oomId, new JitExecState(), w, null, 0, 64, 0, 0, 0, 0));
            assertEquals("synthetic-oom", oom.getMessage());
        }
    }

    // ---- 5. ADR-3 #6 Runtime Assumption Deoptimization (invalidateAssumption) ----

    @Test
    void invalidateAssumptionDeoptimizesViaSwitchPointAndReSnapshotsObjectiveKindsWithoutReload() {
        String src = """
                scoreboard players set #x hp 10
                scoreboard players add #x hp 5
                execute store success score #ok res run scoreboard players set #x hp 20
                """;
        ResourceId fnId = ResourceId.parse("demo:hp_check");
        AtomicReference<ObjectiveKind> hpKind = new AtomicReference<>(ObjectiveKind.DUMMY);
        AtomicReference<String> observedReason = new AtomicReference<>();

        LazyFunctionProvider dynamicObjProvider = new LazyFunctionProvider() {
            @Override public int estimateOpCount(ResourceId id) { return fnId.equals(id) ? 3 : -1; }
            @Override public List<ResourceId> resolveTagTargets(ResourceId tagId) { return List.of(); }
            @Override public Map<String, ObjectiveKind> snapshotObjectiveKinds() {
                return Map.of("hp", hpKind.get(), "res", ObjectiveKind.DUMMY);
            }
            @Override public Optional<IrPack> loadClosurePack(ResourceId rootId, boolean expectMacro, Map<String, ObjectiveKind> objKinds) {
                if (!fnId.equals(rootId) || expectMacro) return Optional.empty();
                IrFunction fn = new McFunctionParser().parseFunction(fnId, src, objKinds);
                return Optional.of(new IrPack(Map.of(fnId, fn), Map.of(), java.util.Set.of(), Map.of(), objKinds));
            }
        };

        CompilationListener listener = new CompilationListener() {
            @Override
            public void onAssumptionInvalidated(long oldGen, long newGen, String reason) {
                observedReason.set(reason);
            }
        };

        RuntimeConfig cfg = RuntimeConfig.builder(MockRuntimeOps.abiSpec()).tier1Threshold(1).verifyBytecodeOnCompile(true).build();
        try (TieredCallSiteRuntime<MockWorld, MockEntity> rt = new TieredCallSiteRuntime<>(
                cfg, dynamicObjProvider, (id, m, s, l, e, x, y, z, yaw, p, fl, ma) -> {}, listener)) {

            // Gen 1: hp is DUMMY (promoted -> optimistic writes succeed)
            MockWorld w1 = new MockWorld();
            assertEquals(ExecOutcome.EXECUTED_OK,
                    rt.executeOrFallback(fnId, new JitExecState(), w1, null, 0, 64, 0, 0, 0, 0));
            assertEquals(TieredCallSiteRuntime.Tier.TIER_1_COMPILED, rt.tierOf(fnId));
            assertEquals(20, w1.getScore("#x", "hp"));
            assertEquals(1, w1.getScore("#ok", "res"));
            SwitchPoint sp1 = rt.currentSwitchPoint();

            // Runtime assumption broken: ServerScoreboard recreated "hp" as read-only CRITERION!
            hpKind.set(ObjectiveKind.CRITERION);
            rt.invalidateAssumption("objective hp recreated as CRITERION");

            assertTrue(sp1.hasBeenInvalidated(), "invalidateAssumption MUST invalidate SwitchPoint!");
            assertFalse(rt.currentSwitchPoint().hasBeenInvalidated());
            assertEquals(0, rt.reloadCount(), "invalidateAssumption is NOT a full /reload");
            assertEquals(1, rt.assumptionInvalidationCount());
            assertEquals("objective hp recreated as CRITERION", observedReason.get());
            assertEquals(TieredCallSiteRuntime.Tier.TIER_0_FALLBACK, rt.tierOf(fnId));

            // Next call recompiles against updated CRITERION objective -> read-only write reports success=0!
            MockWorld w2 = new MockWorld();
            w2.markObjectiveReadOnly("hp");
            assertEquals(ExecOutcome.EXECUTED_OK,
                    rt.executeOrFallback(fnId, new JitExecState(), w2, null, 0, 64, 0, 0, 0, 0));
            assertEquals(0, w2.getScore("#ok", "res"), "Deoptimized & recompiled function MUST respect read-only CRITERION!");
        }
    }

    // ---- 6. Scrubbed State Pool, Instance Isolation & Deterministic close() ----

    @Test
    void boundedLruCacheStatePoolScrubAndDeterministicCloseEnforceAdr7() throws Exception {
        // 6a. Two runtime instances are 100% isolated & close() shuts down daemon thread cleanly
        IrPack pack = new McFunctionParser.PackSourceBuilder()
                .dummyObjective("mega")
                .function("demo:big", buildMegaSource(210, 77))
                .build();
        AtomicReference<IrPack> packRef = new AtomicReference<>(pack);
        RuntimeConfig cfg = RuntimeConfig.builder(MockRuntimeOps.abiSpec())
                .tier1Threshold(1)
                .asyncCompileOpThreshold(100)
                .statePoolMaxSize(2)
                .build();

        TieredCallSiteRuntime<MockWorld, MockEntity> rt1 = new TieredCallSiteRuntime<>(
                cfg, LazyFunctionProvider.fromStaticPack(pack), mockFallback(packRef, new AtomicInteger()));
        TieredCallSiteRuntime<MockWorld, MockEntity> rt2 = new TieredCallSiteRuntime<>(
                cfg, LazyFunctionProvider.fromStaticPack(pack), mockFallback(packRef, new AtomicInteger()));

        try {
            // Test pooled state scrubbing
            JitExecState st = rt1.borrowState();
            st.baseSource = new Object();
            st.executionContext = new Object();
            st.lootContext = new Object();
            st.runtimeHost = rt1;
            st.matExecutor = new Object();
            rt1.releaseState(st);
            JitExecState reused = rt1.borrowState();
            assertSame(st, reused, "State should be reused from thread-local pool");
            assertNull(reused.baseSource, "Pooled state MUST be scrubbed on release!");
            assertNull(reused.executionContext);
            assertNull(reused.lootContext);
            assertNull(reused.runtimeHost);
            assertNull(reused.matExecutor);

            // Trigger async compile on rt1 only; rt2 must remain completely untouched (zero static state sharing!)
            ResourceId bigId = ResourceId.parse("demo:big");
            MockWorld w = new MockWorld();
            rt1.executeOrFallback(bigId, new JitExecState(), w, null, 0, 64, 0, 0, 0, 0);
            assertTrue(rt1.awaitPendingCompilations(10_000));
            assertEquals(TieredCallSiteRuntime.Tier.TIER_1_COMPILED, rt1.tierOf(bigId));
            assertEquals(TieredCallSiteRuntime.Tier.TIER_0_FALLBACK, rt2.tierOf(bigId),
                    "Server-scoped runtimes MUST have zero shared static state!");

            SwitchPoint sp1 = rt1.currentSwitchPoint();
            rt1.close();
            assertTrue(rt1.isClosed());
            assertTrue(sp1.hasBeenInvalidated());
            assertTrue(rt1.awaitExecutorTermination(5_000), "close() MUST shut down mcf-jit-compiler cleanly");
            assertEquals(0, rt1.plainSlotCount());
            assertDoesNotThrow(rt1::close, "close() must be idempotent");
            assertFalse(rt2.isClosed());
        } finally {
            rt1.close();
            rt2.close();
        }
    }

    // ---- 7. Structured Macro Validation, Pre-Exec Fallback & #Tag Dispatch ----

    @Test
    void structuredMacroArgValidationAndFunctionTagDispatchWorkThroughUnifiedRuntime() {
        IrPack pack = new McFunctionParser.PackSourceBuilder()
                .dummyObjective("m")
                .function("demo:add_macro", "$scoreboard players add #sum m $(delta)\n")
                .function("demo:t1", "scoreboard players add #tag m 3\n")
                .function("demo:t2", "scoreboard players add #tag m 4\n")
                .functionTag("demo:both", "demo:t1", "demo:t2")
                .function("demo:run_tag", "function #demo:both\n")
                .build();
        AtomicReference<IrPack> packRef = new AtomicReference<>(pack);
        AtomicInteger fallbackCalls = new AtomicInteger(0);
        RuntimeConfig cfg = RuntimeConfig.builder(MockRuntimeOps.abiSpec())
                .tier1Threshold(1)
                .verifyBytecodeOnCompile(true)
                .build();

        try (TieredCallSiteRuntime<MockWorld, MockEntity> rt = new TieredCallSiteRuntime<>(
                cfg, LazyFunctionProvider.fromStaticPack(pack), mockFallback(packRef, fallbackCalls))) {

            ResourceId macroId = ResourceId.parse("demo:add_macro");
            ResourceId runTagId = ResourceId.parse("demo:run_tag");
            MockWorld w = new MockWorld();

            // Valid macro arg compiles & runs natively
            assertEquals(ExecOutcome.EXECUTED_OK,
                    rt.executeMacroOrFallback(macroId, new JitExecState(), w, null, 0, 64, 0, 0, 0, 0,
                            new Object[]{15}));
            assertEquals(15, w.getScore("#sum", "m"));
            assertEquals(0, fallbackCalls.get());

            // Null/missing macro arg cleanly returns PRE_EXEC_FALLBACK (never NPE / MID_EXEC_FAILED!)
            assertEquals(ExecOutcome.PRE_EXEC_FALLBACK,
                    rt.tryExecuteMacro(macroId, new JitExecState(), w, null, 0, 64, 0, 0, 0, 0,
                            new Object[]{null}));
            assertEquals(0, rt.executionFailures());

            // Function tag call through compiled caller executes both tag members cleanly
            assertEquals(ExecOutcome.EXECUTED_OK,
                    rt.executeOrFallback(runTagId, new JitExecState(), w, null, 0, 64, 0, 0, 0, 0));
            assertEquals(7, w.getScore("#tag", "m"));
        }
    }

    // ---- 8. P0-7: Per-slot checkMacroArgs length guard & atomic CompiledSlotState ----

    @Test
    void macroCallSiteGuardRejectsShortArrayWithoutMidExecFailureAndAcceptsExtraTrailingNull() throws Throwable {
        IrPack pack = new McFunctionParser.PackSourceBuilder()
                .dummyObjective("m")
                .function("demo:add_two", """
                        $scoreboard players add #sum m $(a)
                        $scoreboard players add #sum m $(b)
                        """)
                .build();
        AtomicReference<IrPack> packRef = new AtomicReference<>(pack);
        AtomicInteger fallbackCalls = new AtomicInteger(0);
        RuntimeConfig cfg = RuntimeConfig.builder(MockRuntimeOps.abiSpec())
                .tier1Threshold(1)
                .verifyBytecodeOnCompile(true)
                .build();

        try (TieredCallSiteRuntime<MockWorld, MockEntity> rt = new TieredCallSiteRuntime<>(
                cfg, LazyFunctionProvider.fromStaticPack(pack), mockFallback(packRef, fallbackCalls))) {
            ResourceId macroId = ResourceId.parse("demo:add_two");
            rt.compileNow(macroId, true);
            assertEquals(TieredCallSiteRuntime.Tier.TIER_1_COMPILED, rt.tierOf(macroId, true));
            MethodHandle invoker = rt.dynamicInvoker(macroId, true);

            MockWorld w = new MockWorld();

            // 1. Short empty array (0 < expectedCount=2): MUST guard-fallback cleanly (NOT AIOOBE / invalidate!)
            invoker.invoke(new JitExecState(), w, null, 0.0, 64.0, 0.0, 0f, 0f, 0, new Object[0]);
            assertEquals(1, fallbackCalls.get(), "Empty macroArgs must hit fallback via checkMacroArgs guard");
            assertEquals(0, rt.executionFailures());
            assertEquals(TieredCallSiteRuntime.Tier.TIER_1_COMPILED, rt.tierOf(macroId, true));

            // 2. Short 1-element array (1 < expectedCount=2): MUST guard-fallback cleanly
            invoker.invoke(new JitExecState(), w, null, 0.0, 64.0, 0.0, 0f, 0f, 0, new Object[]{10});
            assertEquals(2, fallbackCalls.get(), "Short macroArgs must hit fallback via checkMacroArgs guard");
            assertEquals(0, rt.executionFailures());
            assertEquals(TieredCallSiteRuntime.Tier.TIER_1_COMPILED, rt.tierOf(macroId, true));

            // 3. Valid 2 required args + extra trailing null (length=3 >= expectedCount=2): MUST run natively!
            w.setScore("#sum", "m", 0);
            invoker.invoke(new JitExecState(), w, null, 0.0, 64.0, 0.0, 0f, 0f, 0,
                    new Object[]{10, 20, null});
            assertEquals(2, fallbackCalls.get(), "Valid first 2 args with trailing null must execute natively in JIT");
            assertEquals(30, w.getScore("#sum", "m"));
            assertEquals(0, rt.executionFailures());
        }
    }

    // ---- 9. P0-8: compileNow during in-flight async compile & snapshotObjectiveKinds failure never wedges ----

    @Test
    void compileNowDeduplicatesInFlightAsyncCompileAndSnapshotExceptionNeverWedgesSlot() throws Exception {
        // 9a. compileNow during paused in-flight async compile succeeds cleanly without spinning/throwing!
        IrPack pack = new McFunctionParser.PackSourceBuilder()
                .dummyObjective("mega")
                .function("demo:mega_sync_race", buildMegaSource(210, 42))
                .build();
        AtomicReference<IrPack> packRef = new AtomicReference<>(pack);
        RuntimeConfig cfg = RuntimeConfig.builder(MockRuntimeOps.abiSpec())
                .tier1Threshold(1)
                .asyncCompileOpThreshold(100)
                .verifyBytecodeOnCompile(true)
                .build();

        try (TieredCallSiteRuntime<MockWorld, MockEntity> rt = new TieredCallSiteRuntime<>(
                cfg, LazyFunctionProvider.fromStaticPack(pack), mockFallback(packRef, new AtomicInteger()))) {
            ResourceId fnId = ResourceId.parse("demo:mega_sync_race");
            CountDownLatch asyncPaused = new CountDownLatch(1);
            CountDownLatch releaseAsync = new CountDownLatch(1);
            rt.setAsyncCompileTestHook(() -> {
                asyncPaused.countDown();
                try {
                    assertTrue(releaseAsync.await(10, TimeUnit.SECONDS));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });

            // Trigger async compile and pause worker thread while slot is TIER_1_COMPILING
            MockWorld w = new MockWorld();
            assertEquals(ExecOutcome.PRE_EXEC_FALLBACK,
                    rt.executeOrFallback(fnId, new JitExecState(), w, null, 0, 64, 0, 0, 0, 0));
            assertTrue(asyncPaused.await(5, TimeUnit.SECONDS));
            assertEquals(TieredCallSiteRuntime.Tier.TIER_1_COMPILING, rt.tierOf(fnId));

            // Synchronous compileNow while async compile is in-flight MUST succeed & deduplicate cleanly!
            HiddenClassLoader.LoadedClass loaded = rt.compileNow(fnId);
            assertNotNull(loaded);
            assertEquals(TieredCallSiteRuntime.Tier.TIER_1_COMPILED, rt.tierOf(fnId));

            // Release async worker -> must finish cleanly without downgrading or double-counting!
            releaseAsync.countDown();
            assertTrue(rt.awaitPendingCompilations(10_000));
            assertEquals(TieredCallSiteRuntime.Tier.TIER_1_COMPILED, rt.tierOf(fnId));
            assertSame(loaded.hiddenClass(), rt.loadedClass(fnId).hiddenClass());
        }

        // 9b. snapshotObjectiveKinds() throwing on compileNow MUST NEVER wedge slot in TIER_1_COMPILING!
        IrPack simplePack = new McFunctionParser.PackSourceBuilder()
                .dummyObjective("s")
                .function("demo:snap_fail", "scoreboard players set #x s 7\n")
                .build();
        AtomicBoolean failSnapshot = new AtomicBoolean(true);
        LazyFunctionProvider flakyProvider = new LazyFunctionProvider() {
            final LazyFunctionProvider del = LazyFunctionProvider.fromStaticPack(simplePack);
            @Override public int estimateOpCount(ResourceId fnId) { return del.estimateOpCount(fnId); }
            @Override public List<ResourceId> resolveTagTargets(ResourceId tagId) { return del.resolveTagTargets(tagId); }
            @Override public Optional<IrPack> loadClosurePack(ResourceId rootId, boolean expectMacro, Map<String, ObjectiveKind> objKinds) {
                return del.loadClosurePack(rootId, expectMacro, objKinds);
            }
            @Override public Map<String, ObjectiveKind> snapshotObjectiveKinds() {
                if (failSnapshot.get()) throw new IllegalStateException("snapshot-transient-boom");
                return del.snapshotObjectiveKinds();
            }
        };
        RuntimeConfig cfg2 = RuntimeConfig.builder(MockRuntimeOps.abiSpec()).tier1Threshold(1).build();
        try (TieredCallSiteRuntime<MockWorld, MockEntity> rt = new TieredCallSiteRuntime<>(
                cfg2, flakyProvider, (id, m, s, l, e, x, y, z, yaw, p, fl, ma) -> {})) {
            ResourceId fnId = ResourceId.parse("demo:snap_fail");
            IllegalStateException ex = assertThrows(IllegalStateException.class, () -> rt.compileNow(fnId));
            assertEquals("snapshot-transient-boom", ex.getMessage());
            assertEquals(TieredCallSiteRuntime.Tier.TIER_0_FALLBACK, rt.tierOf(fnId),
                    "Exception in snapshotObjectiveKinds() MUST leave slot at TIER_0_FALLBACK, NEVER wedged at TIER_1_COMPILING!");

            failSnapshot.set(false);
            assertNotNull(rt.compileNow(fnId));
            assertEquals(TieredCallSiteRuntime.Tier.TIER_1_COMPILED, rt.tierOf(fnId));
        }
    }

    // ---- 10. P0-9 & P1-4: state.runtimeHost preservation & zero zombie slots for deleted functions ----

    @Test
    void tryExecutePreservesCallerSetRuntimeHostAndTrampolineNeverRecreatesDeletedSlots() throws Throwable {
        IrPack packV1 = new McFunctionParser.PackSourceBuilder()
                .dummyObjective("s")
                .function("demo:keep", "scoreboard players set #k s 1\n")
                .function("demo:gone_plain", "scoreboard players set #gp s 2\n")
                .function("demo:gone_macro", "$scoreboard players set #gm s $(v)\n")
                .build();
        IrPack packV2 = new McFunctionParser.PackSourceBuilder()
                .dummyObjective("s")
                .function("demo:keep", "scoreboard players set #k s 9\n")
                .build();
        AtomicReference<IrPack> packRef = new AtomicReference<>(packV1);
        AtomicInteger fallbackCalls = new AtomicInteger(0);
        RuntimeConfig cfg = RuntimeConfig.builder(MockRuntimeOps.abiSpec()).tier1Threshold(1).build();

        try (TieredCallSiteRuntime<MockWorld, MockEntity> rt = new TieredCallSiteRuntime<>(
                cfg, LazyFunctionProvider.fromStaticPack(packV1), mockFallback(packRef, fallbackCalls))) {
            ResourceId keepId = ResourceId.parse("demo:keep");
            ResourceId gonePlainId = ResourceId.parse("demo:gone_plain");
            ResourceId goneMacroId = ResourceId.parse("demo:gone_macro");

            // P0-9: Preserve caller-set state.runtimeHost (e.g. ServerJitManager), populate only when null!
            Object externalHost = new Object();
            JitExecState stWithHost = new JitExecState();
            stWithHost.runtimeHost = externalHost;
            MockWorld w = new MockWorld();
            assertEquals(ExecOutcome.EXECUTED_OK,
                    rt.tryExecute(keepId, stWithHost, w, null, 0, 64, 0, 0, 0, 0));
            assertSame(externalHost, stWithHost.runtimeHost,
                    "tryExecuteInternal MUST NOT overwrite caller-set state.runtimeHost!");

            JitExecState stNullHost = new JitExecState();
            assertNull(stNullHost.runtimeHost);
            assertEquals(ExecOutcome.EXECUTED_OK,
                    rt.tryExecute(keepId, stNullHost, w, null, 0, 64, 0, 0, 0, 0));
            assertSame(rt, stNullHost.runtimeHost,
                    "tryExecuteInternal should populate state.runtimeHost when initially null");

            // P1-4: Retained dynamicInvokers for pre-reload deleted functions MUST NOT recreate zombie slots!
            MethodHandle retainedPlain = rt.dynamicInvoker(gonePlainId, false);
            MethodHandle retainedMacro = rt.dynamicInvoker(goneMacroId, true);
            assertEquals(2, rt.plainSlotCount());
            assertEquals(1, rt.macroSlotCount());

            packRef.set(packV2);
            rt.reload(LazyFunctionProvider.fromStaticPack(packV2));
            assertEquals(1, rt.plainSlotCount(), "gone_plain must be pruned on reload");
            assertEquals(0, rt.macroSlotCount(), "gone_macro must be pruned on reload");

            retainedPlain.invoke(new JitExecState(), w, null, 0.0, 64.0, 0.0, 0f, 0f, 0);
            retainedMacro.invoke(new JitExecState(), w, null, 0.0, 64.0, 0.0, 0f, 0f, 0, new Object[]{5});
            assertEquals(1, rt.plainSlotCount(), "plainTrampoline MUST NOT recreate zombie slot for deleted function!");
            assertEquals(0, rt.macroSlotCount(), "macroTrampoline MUST NOT recreate zombie slot for deleted macro!");
            assertEquals(2, fallbackCalls.get());
        }
    }

    // ---- 11. A-P1-10: Stale-generation CompiledSlotState is NEVER dispatched ----

    @Test
    void staleGenerationCompiledSlotStateIsNeverDispatchedAfterGenerationAdvance() throws Throwable {
        IrPack pack = new McFunctionParser.PackSourceBuilder()
                .dummyObjective("s")
                .function("demo:stale_plain", "scoreboard players add #stale_plain s 1\n")
                .function("demo:stale_macro", "$scoreboard players add #stale_macro s $(v)\n")
                .build();
        AtomicInteger fallbackCalls = new AtomicInteger(0);
        Tier0FallbackInvoker<MockWorld, MockEntity> recordingFallback =
                (fnId, isMacro, st, w, e, x, y, z, yaw, p, fl, ma) -> {
                    fallbackCalls.incrementAndGet();
                    w.setScore("#fallback", "s", w.getScore("#fallback", "s") + 1);
                };

        RuntimeConfig cfg = RuntimeConfig.builder(MockRuntimeOps.abiSpec())
                .tier1Threshold(1)
                .verifyBytecodeOnCompile(true)
                .build();
        try (TieredCallSiteRuntime<MockWorld, MockEntity> rt = new TieredCallSiteRuntime<>(
                cfg, LazyFunctionProvider.fromStaticPack(pack), recordingFallback)) {
            ResourceId plainId = ResourceId.parse("demo:stale_plain");
            ResourceId macroId = ResourceId.parse("demo:stale_macro");

            // Compile both slots in generation 1 and capture their Gen-1 CompiledSlotStates
            rt.compileNow(plainId, false);
            rt.compileNow(macroId, true);
            long gen1 = rt.reloadGeneration();
            TieredCallSiteRuntime.FunctionSlot plainSlot = rt.slotForTest(plainId, false);
            TieredCallSiteRuntime.FunctionSlot macroSlot = rt.slotForTest(macroId, true);
            Object stalePlainState = rt.snapshotCompiledStateForTest(plainSlot);
            Object staleMacroState = rt.snapshotCompiledStateForTest(macroSlot);
            assertNotNull(stalePlainState);
            assertNotNull(staleMacroState);

            // Advance activeGeneration (simulating objective-kind deopt) so newGen has a valid SwitchPoint
            rt.invalidateAssumption("objective-kind-deopt");
            assertTrue(rt.reloadGeneration() > gen1);
            assertFalse(rt.currentSwitchPoint().hasBeenInvalidated());

            // Simulate the mid-transition race where activeGeneration has advanced to Gen-2
            // while slot.compiledState still carries Gen-1's CompiledSlotState.
            rt.restoreCompiledStateForTest(plainSlot, stalePlainState, TieredCallSiteRuntime.Tier.TIER_1_COMPILED);
            rt.restoreCompiledStateForTest(macroSlot, staleMacroState, TieredCallSiteRuntime.Tier.TIER_1_COMPILED);

            MockWorld w = new MockWorld();

            // 1. tryExecute / tryExecuteMacro MUST reject the stale Gen-1 CompiledSlotState and NEVER dispatch it
            assertEquals(ExecOutcome.PRE_EXEC_FALLBACK,
                    rt.tryExecute(plainId, new JitExecState(), w, null, 0, 64, 0, 0, 0, 0));
            assertEquals(ExecOutcome.PRE_EXEC_FALLBACK,
                    rt.tryExecuteMacro(macroId, new JitExecState(), w, null, 0, 64, 0, 0, 0, 0,
                            new Object[]{7}));
            assertEquals(0, w.getScore("#stale_plain", "s"), "Stale Gen-1 plain artifact MUST NEVER execute!");
            assertEquals(0, w.getScore("#stale_macro", "s"), "Stale Gen-1 macro artifact MUST NEVER execute!");

            // 2. executeOrFallback MUST dispatch via Tier0FallbackInvoker instead of stale Gen-1 handle
            assertEquals(ExecOutcome.PRE_EXEC_FALLBACK,
                    rt.executeOrFallback(plainId, new JitExecState(), w, null, 0, 64, 0, 0, 0, 0));
            assertEquals(0, w.getScore("#stale_plain", "s"));
            assertEquals(1, fallbackCalls.get());

            // 3. Trampolines (plainTrampoline & macroTrampoline) MUST also reject stale Gen-1 CompiledSlotState
            rt.dynamicInvoker(plainId, false).invoke(
                    new JitExecState(), w, null, 0.0, 64.0, 0.0, 0f, 0f, 0);
            rt.dynamicInvoker(macroId, true).invoke(
                    new JitExecState(), w, null, 0.0, 64.0, 0.0, 0f, 0f, 0, new Object[]{7});
            assertEquals(0, w.getScore("#stale_plain", "s"), "plainTrampoline MUST NEVER execute stale Gen-1 handle!");
            assertEquals(0, w.getScore("#stale_macro", "s"), "macroTrampoline MUST NEVER execute stale Gen-1 handle!");
            assertEquals(3, fallbackCalls.get());

            // 4. Accessors MUST NOT expose stale Gen-1 metadata or hidden class
            assertNull(rt.compiledMacroParams(macroId), "compiledMacroParams MUST reject stale generationId!");
            assertNull(rt.loadedClass(plainId, false), "loadedClass MUST reject stale generationId!");
            assertNull(rt.loadedClass(macroId, true), "loadedClass MUST reject stale generationId!");
        }
    }

    // ---- 12. A-P1-11: Warm macro MutableCallSite enforces provider.validateMacroArgs ----

    @Test
    void warmMacroCallSiteEnforcesCustomProviderValidateMacroArgs() throws Throwable {
        IrPack pack = new McFunctionParser.PackSourceBuilder()
                .dummyObjective("m")
                .function("demo:pos_add", "$scoreboard players add #sum m $(delta)\n")
                .build();
        LazyFunctionProvider delegate = LazyFunctionProvider.fromStaticPack(pack);
        LazyFunctionProvider positiveOnlyProvider = new LazyFunctionProvider() {
            @Override public int estimateOpCount(ResourceId fnId) { return delegate.estimateOpCount(fnId); }
            @Override public List<ResourceId> resolveTagTargets(ResourceId tagId) { return delegate.resolveTagTargets(tagId); }
            @Override public Optional<IrPack> loadClosurePack(ResourceId rootId, boolean expectMacro, Map<String, ObjectiveKind> objKinds) {
                return delegate.loadClosurePack(rootId, expectMacro, objKinds);
            }
            @Override public Map<String, ObjectiveKind> snapshotObjectiveKinds() { return delegate.snapshotObjectiveKinds(); }

            @Override
            public boolean validateMacroArgs(List<MacroParamSchema> params, Object[] macroArgs) {
                if (!LazyFunctionProvider.super.validateMacroArgs(params, macroArgs)) {
                    return false;
                }
                for (int i = 0; i < params.size(); i++) {
                    if (macroArgs[i] instanceof Number n && n.intValue() < 0) {
                        return false;
                    }
                }
                return true;
            }
        };

        AtomicInteger fallbackCalls = new AtomicInteger(0);
        Tier0FallbackInvoker<MockWorld, MockEntity> markerFallback =
                (fnId, isMacro, st, w, e, x, y, z, yaw, p, fl, ma) -> {
                    fallbackCalls.incrementAndGet();
                    w.setScore("#fallback", "m", w.getScore("#fallback", "m") + 1);
                };

        RuntimeConfig cfg = RuntimeConfig.builder(MockRuntimeOps.abiSpec())
                .tier1Threshold(1)
                .verifyBytecodeOnCompile(true)
                .build();
        try (TieredCallSiteRuntime<MockWorld, MockEntity> rt = new TieredCallSiteRuntime<>(
                cfg, positiveOnlyProvider, markerFallback)) {
            ResourceId macroId = ResourceId.parse("demo:pos_add");

            // Compile & warm the macro MutableCallSite
            rt.compileNow(macroId, true);
            assertEquals(TieredCallSiteRuntime.Tier.TIER_1_COMPILED, rt.tierOf(macroId, true));
            MethodHandle warmInvoker = rt.dynamicInvoker(macroId, true);

            MockWorld w = new MockWorld();

            // Negative integer (-1): warm callsite guard MUST reject via provider.validateMacroArgs -> Tier0FallbackInvoker!
            warmInvoker.invoke(new JitExecState(), w, null, 0.0, 64.0, 0.0, 0f, 0f, 0,
                    new Object[]{-1});
            assertEquals(1, fallbackCalls.get(), "Warm macro callsite MUST fall back on rejected negative int (-1)!");
            assertEquals(1, w.getScore("#fallback", "m"));
            assertEquals(0, w.getScore("#sum", "m"), "JIT body MUST NOT run when validateMacroArgs rejects (-1)!");
            assertEquals(0, rt.executionFailures());
            assertEquals(TieredCallSiteRuntime.Tier.TIER_1_COMPILED, rt.tierOf(macroId, true));

            // Null args array: MUST also fall back cleanly without NPE
            warmInvoker.invoke(new JitExecState(), w, null, 0.0, 64.0, 0.0, 0f, 0f, 0,
                    (Object[]) null);
            assertEquals(2, fallbackCalls.get());
            assertEquals(0, w.getScore("#sum", "m"));

            // Valid positive integer (42): warm callsite MUST execute natively in JIT (no fallback)!
            warmInvoker.invoke(new JitExecState(), w, null, 0.0, 64.0, 0.0, 0f, 0f, 0,
                    new Object[]{42});
            assertEquals(2, fallbackCalls.get(), "Valid arg (42) MUST execute in JIT without hitting fallback!");
            assertEquals(42, w.getScore("#sum", "m"));
            assertEquals(0, rt.executionFailures());

            // Also verify installCompiledSlotForTest wires the same provider-aware guard on macro callsites
            ResourceId installedMacroId = ResourceId.parse("demo:installed_pos_macro");
            HiddenClassLoader.LoadedClass loaded = rt.loadedClass(macroId, true);
            List<MacroParamSchema> schema = rt.compiledMacroParams(macroId);
            rt.installCompiledSlotForTest(installedMacroId, true, loaded, schema);
            MethodHandle installedInvoker = rt.dynamicInvoker(installedMacroId, true);

            installedInvoker.invoke(new JitExecState(), w, null, 0.0, 64.0, 0.0, 0f, 0f, 0,
                    new Object[]{-5});
            assertEquals(3, fallbackCalls.get(), "installCompiledSlotForTest macro callsite MUST enforce validateMacroArgs!");
            assertEquals(42, w.getScore("#sum", "m"));

            installedInvoker.invoke(new JitExecState(), w, null, 0.0, 64.0, 0.0, 0f, 0f, 0,
                    new Object[]{8});
            assertEquals(3, fallbackCalls.get());
            assertEquals(50, w.getScore("#sum", "m"));
        }
    }

    // ---- 13. B-P1-01 helper: compiledMacroParams authoritative schema accessor ----

    @Test
    void compiledMacroParamsReturnsExactSchemaOnlyWhenCompiledInActiveGeneration() {
        IrPack packV1 = new McFunctionParser.PackSourceBuilder()
                .dummyObjective("m")
                .function("demo:plain_fn", "scoreboard players set #x m 1\n")
                .function("demo:two_params", """
                        $scoreboard players add #sum m $(a)
                        $scoreboard players add #sum m $(b)
                        """)
                .build();
        IrPack packV2 = new McFunctionParser.PackSourceBuilder()
                .dummyObjective("m")
                .function("demo:two_params", "$scoreboard players set #sum m $(only_one)\n")
                .build();

        RuntimeConfig cfg = RuntimeConfig.builder(MockRuntimeOps.abiSpec())
                .tier1Threshold(1)
                .verifyBytecodeOnCompile(true)
                .build();
        TieredCallSiteRuntime<MockWorld, MockEntity> rt = new TieredCallSiteRuntime<>(
                cfg, LazyFunctionProvider.fromStaticPack(packV1),
                (id, isMacro, st, l, e, x, y, z, yaw, p, fl, ma) -> {});
        try {
            ResourceId plainId = ResourceId.parse("demo:plain_fn");
            ResourceId macroId = ResourceId.parse("demo:two_params");

            // Uncompiled or null -> null
            assertNull(rt.compiledMacroParams(null));
            assertNull(rt.compiledMacroParams(macroId));
            assertNull(rt.compiledMacroParams(plainId));

            // Compiled plain function is NOT a macro -> null
            rt.compileNow(plainId, false);
            assertNull(rt.compiledMacroParams(plainId));

            // Compiled macro returns exact authoritative schema
            rt.compileNow(macroId, true);
            List<MacroParamSchema> paramsV1 = rt.compiledMacroParams(macroId);
            assertNotNull(paramsV1);
            assertEquals(List.of("a", "b"), paramsV1.stream().map(MacroParamSchema::name).toList());

            // After /reload -> null until recompiled in new generation
            rt.reload(LazyFunctionProvider.fromStaticPack(packV2));
            assertNull(rt.compiledMacroParams(macroId), "compiledMacroParams MUST return null after reload!");

            // Recompile in Gen-2 -> returns updated V2 schema
            rt.compileNow(macroId, true);
            List<MacroParamSchema> paramsV2 = rt.compiledMacroParams(macroId);
            assertNotNull(paramsV2);
            assertEquals(List.of("only_one"), paramsV2.stream().map(MacroParamSchema::name).toList());

            // After assumption invalidation -> null
            rt.invalidateAssumption("deopt");
            assertNull(rt.compiledMacroParams(macroId), "compiledMacroParams MUST return null after deopt!");

            // After close() -> null
            rt.compileNow(macroId, true);
            assertNotNull(rt.compiledMacroParams(macroId));
            rt.close();
            assertNull(rt.compiledMacroParams(macroId), "compiledMacroParams MUST return null after close!");
        } finally {
            rt.close();
        }
    }

    @Test
    void constPoolLinkerTransformsConstantsAtLinkTimeWithoutMutatingAst() throws Throwable {
        IrPack pack = new McFunctionParser.PackSourceBuilder()
                .dummyObjective("s")
                .function("demo:linked", "execute if entity @e[type=minecraft:pig] run scoreboard players set #hit s 1\n")
                .build();
        AtomicInteger linkedSelectors = new AtomicInteger(0);
        RuntimeConfig cfg = RuntimeConfig.builder(MockRuntimeOps.abiSpec())
                .tier1Threshold(1)
                .verifyBytecodeOnCompile(true)
                .constPoolLinker(entry -> {
                    if (entry instanceof com.mcfjit.ir.model.SelectorPlan) {
                        linkedSelectors.incrementAndGet();
                    }
                    return entry;
                })
                .build();
        try (TieredCallSiteRuntime<MockWorld, MockEntity> rt = new TieredCallSiteRuntime<>(
                cfg, LazyFunctionProvider.fromStaticPack(pack),
                (id, isMacro, st, l, e, x, y, z, yaw, p, fl, ma) -> {})) {
            ResourceId fnId = ResourceId.parse("demo:linked");
            rt.compileNow(fnId, false);
            assertTrue(linkedSelectors.get() >= 1, "constPoolLinker must see SelectorPlan at link time");

            MockWorld w = new MockWorld();
            w.spawnEntity("minecraft:pig", "e1", 0, 64, 0);
            assertEquals(ExecOutcome.EXECUTED_OK,
                    rt.tryExecute(fnId, new JitExecState(), w, null, 0, 64, 0, 0, 0, 0));
            assertEquals(1, w.getScore("#hit", "s"));
        }
    }

    @Test
    void fineGrainedObjectiveAssumptionInvalidationSkipsUnrelatedAndSelectivelyDeoptsAffectedSlots() {
        IrPack pack = new McFunctionParser.PackSourceBuilder()
                .dummyObjective("obj_a")
                .dummyObjective("obj_b")
                .function("demo:fn_a", "scoreboard players set #x obj_a 10\n")
                .function("demo:fn_b", "scoreboard players set #y obj_b 20\n")
                .build();
        RuntimeConfig cfg = RuntimeConfig.builder(MockRuntimeOps.abiSpec())
                .tier1Threshold(1)
                .verifyBytecodeOnCompile(true)
                .build();
        try (TieredCallSiteRuntime<MockWorld, MockEntity> rt = new TieredCallSiteRuntime<>(
                cfg, LazyFunctionProvider.fromStaticPack(pack),
                (id, isMacro, st, l, e, x, y, z, yaw, p, fl, ma) -> {})) {
            ResourceId fnA = ResourceId.parse("demo:fn_a");
            ResourceId fnB = ResourceId.parse("demo:fn_b");
            rt.compileNow(fnA, false);
            rt.compileNow(fnB, false);
            assertEquals(TieredCallSiteRuntime.Tier.TIER_1_COMPILED, rt.tierOf(fnA, false));
            assertEquals(TieredCallSiteRuntime.Tier.TIER_1_COMPILED, rt.tierOf(fnB, false));
            assertTrue(rt.hasAssumedDummyObjective("obj_a"));
            assertTrue(rt.hasAssumedDummyObjective("obj_b"));
            assertFalse(rt.hasAssumedDummyObjective("unrelated_obj"));

            SwitchPoint sp = rt.currentSwitchPoint();
            // Adding/removing an unused objective MUST cause ZERO deopts!
            int zeroDeopts = rt.invalidateObjectiveAssumption("unrelated_obj", "unused_objective");
            assertEquals(0, zeroDeopts);
            assertEquals(0, rt.assumptionInvalidationCount());
            assertFalse(sp.hasBeenInvalidated(), "Unrelated objective change must NOT invalidate global SwitchPoint");
            assertEquals(TieredCallSiteRuntime.Tier.TIER_1_COMPILED, rt.tierOf(fnA, false));
            assertEquals(TieredCallSiteRuntime.Tier.TIER_1_COMPILED, rt.tierOf(fnB, false));

            // Removing obj_a MUST selectively invalidate ONLY fn_a while leaving fn_b compiled!
            int deopted = rt.invalidateObjectiveAssumption("obj_a", "obj_a_removed");
            assertEquals(1, deopted);
            assertEquals(1, rt.assumptionInvalidationCount());
            assertFalse(sp.hasBeenInvalidated(), "Selective objective deopt must preserve unrelated callsites' SwitchPoint");
            assertEquals(TieredCallSiteRuntime.Tier.TIER_0_FALLBACK, rt.tierOf(fnA, false));
            assertEquals(TieredCallSiteRuntime.Tier.TIER_1_COMPILED, rt.tierOf(fnB, false));
            assertFalse(rt.hasAssumedDummyObjective("obj_a"));
            assertTrue(rt.hasAssumedDummyObjective("obj_b"));
        }
    }

    @Test
    void invalidateAssumptionWithZeroCompiledFunctionsInvalidatesSwitchPointWithoutBumpingDeopts() {
        IrPack pack = new McFunctionParser.PackSourceBuilder()
                .dummyObjective("s")
                .function("demo:fn", "scoreboard players set #x s 1\n")
                .build();
        RuntimeConfig cfg = RuntimeConfig.builder(MockRuntimeOps.abiSpec())
                .tier1Threshold(10)
                .build();
        try (TieredCallSiteRuntime<MockWorld, MockEntity> rt = new TieredCallSiteRuntime<>(
                cfg, LazyFunctionProvider.fromStaticPack(pack),
                (id, isMacro, st, l, e, x, y, z, yaw, p, fl, ma) -> {})) {
            assertEquals(0, rt.compiledCount());
            SwitchPoint sp0 = rt.currentSwitchPoint();
            long gen0 = rt.reloadGeneration();

            // Startup scoreboard load before any function compiles: MUST still invalidate SwitchPoint & advance gen,
            // while keeping deopts == 0!
            rt.invalidateAssumption("scoreboard_loaded");
            assertTrue(sp0.hasBeenInvalidated(), "SwitchPoint must still be invalidated on assumption reset");
            assertTrue(rt.reloadGeneration() > gen0, "Generation must advance on assumption reset");
            assertEquals(0, rt.assumptionInvalidationCount(),
                    "invalidateAssumption with 0 compiled functions MUST NOT inflate deopts counter");

            // Once a function IS compiled, invalidateAssumption MUST increment deopts to 1!
            rt.compileNow(ResourceId.parse("demo:fn"), false);
            assertEquals(1, rt.compiledCount());
            rt.invalidateAssumption("scoreboard_objective_changed");
            assertEquals(0, rt.compiledCount());
            assertEquals(1, rt.assumptionInvalidationCount(),
                    "invalidateAssumption with compiled functions MUST increment deopts counter");
        }
    }

    @Test
    void requestAsyncCompileSubmitsNonBlockingBackgroundCompilation() throws Exception {
        IrPack pack = new McFunctionParser.PackSourceBuilder()
                .dummyObjective("s")
                .function("demo:async_req", "scoreboard players set #x s 7\n")
                .build();
        RuntimeConfig cfg = RuntimeConfig.builder(MockRuntimeOps.abiSpec())
                .tier1Threshold(4)
                .verifyBytecodeOnCompile(true)
                .build();
        try (TieredCallSiteRuntime<MockWorld, MockEntity> rt = new TieredCallSiteRuntime<>(
                cfg, LazyFunctionProvider.fromStaticPack(pack),
                (id, isMacro, st, l, e, x, y, z, yaw, p, fl, ma) -> {})) {
            ResourceId fnId = ResourceId.parse("demo:async_req");
            assertTrue(rt.requestAsyncCompile(fnId, false));
            assertTrue(rt.awaitPendingCompilations(5000));
            assertEquals(1L, rt.asyncCompilesCompleted());
            assertEquals(TieredCallSiteRuntime.Tier.TIER_1_COMPILED, rt.tierOf(fnId, false));

            MockWorld w = new MockWorld();
            assertEquals(ExecOutcome.EXECUTED_OK,
                    rt.tryExecute(fnId, new JitExecState(), w, null, 0, 64, 0, 0, 0, 0));
            assertEquals(7, w.getScore("#x", "s"));
        }
    }

    @Test
    void boundedReadCacheLockFreeReadsRotationAndClearWorkCleanly() {
        BoundedReadCache<String, Integer> cache = new BoundedReadCache<>(4);
        assertTrue(cache.isEmpty());
        assertEquals(4, cache.maxCapacity());

        // Fill generation 0 (genCapacity = 2)
        assertNull(cache.put("a", 1));
        assertNull(cache.put("b", 2));
        assertEquals(1, cache.get("a"));
        assertEquals(2, cache.get("b"));
        assertEquals(0L, cache.rotations());

        // Inserting 3rd unique key rotates generation 0 -> previous; all 3 remain readable!
        // Reading "a" from previous lazily promotes it into current (size 2 == genCapacity),
        // while "b" stays in previous because current is now full.
        assertNull(cache.put("c", 3));
        assertEquals(1L, cache.rotations());
        assertEquals(1, cache.get("a"));
        assertEquals(2, cache.get("b"));
        assertEquals(3, cache.get("c"));
        assertEquals(3, cache.size());

        // Inserting 4th and 5th unique keys rotates again, keeping promoted hot key "a" and evicting cold "b"
        assertEquals(4, cache.computeIfAbsent("d", k -> 4));
        assertEquals(5, cache.computeIfAbsent("e", k -> 5));
        assertTrue(cache.size() <= cache.maxCapacity(), "Total entries must stay bounded at <= maxCapacity");
        assertNull(cache.get("b"), "Unpromoted oldest-generation key must be evicted on rotation");
        assertEquals(1, cache.get("a"), "Lazily promoted hot key must survive rotation");
        assertEquals(3, cache.get("c"));
        assertEquals(4, cache.get("d"));
        assertEquals(5, cache.get("e"));

        // Overwriting a key in previous generation updates cleanly without duplicate size
        assertEquals(3, cache.put("c", 30));
        assertEquals(30, cache.get("c"));
        assertEquals(30, cache.remove("c"));
        assertNull(cache.get("c"));

        // clear() releases both generations completely
        cache.clear();
        assertTrue(cache.isEmpty());
        assertEquals(0, cache.size());
        assertNull(cache.get("e"));
    }

    @Test
    void runtimeEntryRestoresCallDepthOnExceptionWithZeroPerCallSiteTryCatch() {
        IrPack pack = new McFunctionParser.PackSourceBuilder()
                .dummyObjective("d")
                .function("demo:r_ping", """
                        scoreboard players add #depth d 1
                        execute if score #depth d matches ..16 run function demo:r_pong
                        """)
                .function("demo:r_pong", """
                        scoreboard players add #depth d 1
                        execute if score #depth d matches ..16 run function demo:r_ping
                        """)
                .build();
        RuntimeConfig cfg = RuntimeConfig.builder(MockRuntimeOps.abiSpec())
                .tier1Threshold(1)
                .verifyBytecodeOnCompile(true)
                .build();
        assertFalse(cfg.pipeline().options().mem2RegAndDse(),
                "Default enableLayer2Opt=true config MUST default to structuralOnly() Layer-1 pipeline");
        try (TieredCallSiteRuntime<MockWorld, MockEntity> rt = new TieredCallSiteRuntime<>(
                cfg, LazyFunctionProvider.fromStaticPack(pack),
                (id, isMacro, st, l, e, x, y, z, yaw, p, fl, ma) -> {})) {
            ResourceId pingId = ResourceId.parse("demo:r_ping");
            ResourceId pongId = ResourceId.parse("demo:r_pong");
            rt.compileNow(pingId, false);
            rt.compileNow(pongId, false);

            JitExecState st = new JitExecState();
            st.safeStackDepth = 3;
            st.callDepth = 1;
            st.executionContext = (MockRuntimeOps.HeapQueueHandler) (s, t, l, e, x, y, z, yaw, pitch, fl, ma) -> {
                throw new IllegalStateException("forced_depth_boom");
            };
            MockWorld w = new MockWorld();
            ExecOutcome outcome = rt.tryExecute(pingId, st, w, null, 0, 64, 0, 0, 0, 0);
            assertEquals(ExecOutcome.MID_EXEC_FAILED, outcome);
            assertEquals(1, st.callDepth, "tryExecuteInternal finally block MUST restore saved callDepth on throw!");
        }
    }

    @Test
    void boundedIdentityCacheNeverCallsHashCodeOrEqualsAndBoundsCapacity() {
        final class NoHashOrEqualsKey {
            final int id;
            NoHashOrEqualsKey(int id) { this.id = id; }
            @Override public int hashCode() { throw new AssertionError("BoundedIdentityCache must NEVER call key.hashCode()"); }
            @Override public boolean equals(Object o) { throw new AssertionError("BoundedIdentityCache must NEVER call key.equals()"); }
        }

        BoundedIdentityCache<NoHashOrEqualsKey, String> cache = new BoundedIdentityCache<>(4);
        assertTrue(cache.isEmpty());
        assertEquals(4, cache.maxCapacity());

        NoHashOrEqualsKey k1 = new NoHashOrEqualsKey(1);
        NoHashOrEqualsKey k1Dup = new NoHashOrEqualsKey(1);
        NoHashOrEqualsKey k2 = new NoHashOrEqualsKey(2);
        NoHashOrEqualsKey k3 = new NoHashOrEqualsKey(3);
        NoHashOrEqualsKey k4 = new NoHashOrEqualsKey(4);
        NoHashOrEqualsKey k5 = new NoHashOrEqualsKey(5);

        assertNull(cache.get(k1));
        assertNull(cache.put(k1, "v1"));
        assertEquals("v1", cache.get(k1));
        assertNull(cache.get(k1Dup), "Distinct instance must miss identity cache");

        assertEquals("v2", cache.computeIfAbsent(k2, k -> "v2"));
        assertEquals(0L, cache.rotations());

        // 3rd unique key rotates generation 0 -> previous; all 3 remain readable
        assertNull(cache.put(k3, "v3"));
        assertEquals(1L, cache.rotations());
        assertEquals("v1", cache.get(k1));
        assertEquals("v2", cache.get(k2));
        assertEquals("v3", cache.get(k3));
        assertEquals(3, cache.size());

        // 4th and 5th rotate again, dropping oldest generation (k1, k2)
        assertEquals("v4", cache.computeIfAbsent(k4, k -> "v4"));
        assertEquals("v5", cache.computeIfAbsent(k5, k -> "v5"));
        assertTrue(cache.size() <= cache.maxCapacity());
        assertNull(cache.get(k1), "Oldest generation must be evicted on rotation");
        assertEquals("v3", cache.get(k3));
        assertEquals("v4", cache.get(k4));
        assertEquals("v5", cache.get(k5));

        // Update + remove + re-insert
        assertEquals("v3", cache.put(k3, "v3_updated"));
        assertEquals("v3_updated", cache.get(k3));
        assertEquals("v3_updated", cache.remove(k3));
        assertNull(cache.get(k3));
        assertNull(cache.put(k3, "v3_again"));
        assertEquals("v3_again", cache.get(k3));

        // Clear releases everything
        cache.clear();
        assertTrue(cache.isEmpty());
        assertEquals(0, cache.size());
        assertNull(cache.get(k5));

        // Larger cache exercises table growth + lookups across 100 distinct keys
        BoundedIdentityCache<NoHashOrEqualsKey, Integer> big = new BoundedIdentityCache<>(256);
        List<NoHashOrEqualsKey> keys = new ArrayList<>();
        for (int i = 0; i < 100; i++) {
            NoHashOrEqualsKey k = new NoHashOrEqualsKey(i);
            keys.add(k);
            big.put(k, i * 7);
        }
        for (int i = 0; i < 100; i++) {
            assertEquals(i * 7, big.get(keys.get(i)));
        }
    }

    @Test
    void compiledSlotDirectExecutionAndReloadInvalidation() {
        IrPack pack = new McFunctionParser.PackSourceBuilder()
                .dummyObjective("d")
                .function("demo:direct_slot", """
                        scoreboard players add #v d 5
                        return 42
                        """)
                .build();
        RuntimeConfig cfg = RuntimeConfig.builder(MockRuntimeOps.abiSpec())
                .tier1Threshold(1)
                .verifyBytecodeOnCompile(true)
                .build();
        try (TieredCallSiteRuntime<MockWorld, MockEntity> rt = new TieredCallSiteRuntime<>(
                cfg, LazyFunctionProvider.fromStaticPack(pack),
                (id, isMacro, st, l, e, x, y, z, yaw, p, fl, ma) -> {})) {
            ResourceId fnId = ResourceId.parse("demo:direct_slot");
            assertNull(rt.getCompiledSlot(fnId, false), "Uncompiled slot must return null");

            rt.compileNow(fnId, false);
            TieredCallSiteRuntime.FunctionSlot slot = rt.getCompiledSlot(fnId, false);
            assertNotNull(slot);

            MockWorld w = new MockWorld();
            JitExecState st = new JitExecState();
            st.reset(100, 100, false);
            assertEquals(ExecOutcome.EXECUTED_OK,
                    rt.tryExecuteCompiledSlot(slot, st, w, null, 0, 64, 0, 0, 0, 0, null, false));
            assertEquals(5, w.getScore("#v", "d"));
            assertTrue(st.hasReturned);
            assertEquals(42, st.returnValue);

            // Reload invalidates old compiled slot immediately
            rt.reload(LazyFunctionProvider.fromStaticPack(pack));
            assertNull(rt.getCompiledSlot(fnId, false));
            assertEquals(ExecOutcome.PRE_EXEC_FALLBACK,
                    rt.tryExecuteCompiledSlot(slot, st, w, null, 0, 64, 0, 0, 0, 0, null, false));
        }
    }

    @Test
    void asyncClosureBatchCompilesNonInlinedCalleesUnderSingleSyncAll() throws Exception {
        // Build branchless multi-caller callees exceeding Layer-2 multi-caller inline op limit (> 80 ops)
        // while staying within tightened MAX_BATCH_CALLEE_OPS (160) so they remain CallInsts and
        // batch-compile fast (well inside BATCH_CLOSURE_BUDGET_NANOS = 35ms) alongside async root.
        StringBuilder leafSrc = new StringBuilder();
        for (int i = 0; i < 95; i++) {
            leafSrc.append("scoreboard players add #leaf s 1\n");
        }
        StringBuilder midSrc = new StringBuilder();
        for (int i = 0; i < 95; i++) {
            midSrc.append("scoreboard players add #mid s 1\n");
        }
        midSrc.append("function batch:leaf\n");

        IrPack pack = new McFunctionParser.PackSourceBuilder()
                .dummyObjective("s")
                .function("batch:leaf", leafSrc.toString())
                .function("batch:mid", midSrc.toString())
                .function("batch:alt_caller", """
                        function batch:mid
                        function batch:leaf
                        """)
                .function("batch:root", """
                        scoreboard players set #mid s 0
                        scoreboard players set #leaf s 0
                        function batch:mid
                        """)
                .build();

        AtomicInteger fallbackCount = new AtomicInteger();
        RuntimeConfig cfg = RuntimeConfig.builder(MockRuntimeOps.abiSpec())
                .tier1Threshold(1)
                .asyncCompileOpThreshold(0)
                .verifyBytecodeOnCompile(true)
                .build();
        try (TieredCallSiteRuntime<MockWorld, MockEntity> rt = new TieredCallSiteRuntime<>(
                cfg, LazyFunctionProvider.fromStaticPack(pack),
                (id, isMacro, st, l, e, x, y, z, yaw, p, fl, ma) -> fallbackCount.incrementAndGet())) {
            ResourceId rootId = ResourceId.parse("batch:root");
            ResourceId midId = ResourceId.parse("batch:mid");
            ResourceId leafId = ResourceId.parse("batch:leaf");

            assertTrue(rt.requestAsyncCompile(rootId, false));
            assertTrue(rt.awaitPendingCompilations(10_000));

            assertEquals(TieredCallSiteRuntime.Tier.TIER_1_COMPILED, rt.tierOf(rootId, false));
            assertEquals(TieredCallSiteRuntime.Tier.TIER_1_COMPILED, rt.tierOf(midId, false),
                    "Non-inlined direct callee must be batch-compiled alongside async root");
            assertEquals(TieredCallSiteRuntime.Tier.TIER_1_COMPILED, rt.tierOf(leafId, false),
                    "Transitive non-inlined callee must be batch-compiled in the same single syncAll batch");
            assertEquals(2L, rt.batchCompiledCallees());
            assertEquals(3, rt.compiledCount());

            // Execute root: entire chain runs natively with ZERO Tier-0 fallback calls!
            MockWorld w = new MockWorld();
            JitExecState st = new JitExecState();
            st.reset(65536, 65536, false);
            assertEquals(ExecOutcome.EXECUTED_OK, rt.tryExecute(rootId, st, w, null, 0, 64, 0, 0, 0, 0));
            assertEquals(0, fallbackCount.get(), "Batch-compiled call chain must execute with zero Tier-0 fallbacks");
            assertEquals(95, w.getScore("#mid", "s"));
            assertEquals(95, w.getScore("#leaf", "s"));
        }
    }

    @Test
    void speculativeClosureBatchSkipsOversizedCalleesAboveTightenedMaxOps() throws Exception {
        // 180 ops exceeds tightened MAX_BATCH_CALLEE_OPS (160), so speculative batching must skip it.
        StringBuilder hugeSrc = new StringBuilder();
        for (int i = 0; i < 180; i++) {
            hugeSrc.append("scoreboard players add #huge s 1\n");
        }
        IrPack pack = new McFunctionParser.PackSourceBuilder()
                .dummyObjective("s")
                .function("batch:huge", hugeSrc.toString())
                .function("batch:root_huge", """
                        scoreboard players set #huge s 0
                        function batch:huge
                        """)
                .build();

        RuntimeConfig cfg = RuntimeConfig.builder(MockRuntimeOps.abiSpec())
                .tier1Threshold(1)
                .asyncCompileOpThreshold(0)
                .verifyBytecodeOnCompile(false)
                .build();
        try (TieredCallSiteRuntime<MockWorld, MockEntity> rt = new TieredCallSiteRuntime<>(
                cfg, LazyFunctionProvider.fromStaticPack(pack),
                (id, isMacro, st, l, e, x, y, z, yaw, p, fl, ma) -> {})) {
            ResourceId rootId = ResourceId.parse("batch:root_huge");
            ResourceId hugeId = ResourceId.parse("batch:huge");

            assertTrue(rt.requestAsyncCompile(rootId, false));
            assertTrue(rt.awaitPendingCompilations(10_000));

            assertEquals(TieredCallSiteRuntime.Tier.TIER_1_COMPILED, rt.tierOf(rootId, false));
            assertEquals(TieredCallSiteRuntime.Tier.TIER_0_FALLBACK, rt.tierOf(hugeId, false),
                    "Callee with >160 ops must NOT be speculatively batch-compiled");
            assertEquals(0L, rt.batchCompiledCallees());
        }
    }
}
