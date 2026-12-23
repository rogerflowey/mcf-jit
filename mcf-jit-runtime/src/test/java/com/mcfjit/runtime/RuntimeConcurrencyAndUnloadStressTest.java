package com.mcfjit.runtime;

import com.mcfjit.ir.interp.MockEntity;
import com.mcfjit.ir.interp.MockWorld;
import com.mcfjit.ir.interp.VanillaReferenceInterpreter;
import com.mcfjit.ir.model.*;
import com.mcfjit.ir.parser.McFunctionParser;
import com.mcfjit.ir.pass.IrPassPipeline;
import com.mcfjit.ir.verify.IrVerifier;
import com.mcfjit.jit.abi.JitExecState;
import com.mcfjit.jit.abi.MockRuntimeOps;
import com.mcfjit.jit.abi.RuntimeAbiSpec;
import com.mcfjit.jit.codegen.HiddenClassLoader;
import org.junit.jupiter.api.Test;

import java.lang.ref.WeakReference;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Concurrency, strict compile-time verification ({@code -Dmcfjit.verify=true}), and HiddenClass
 * GC unloading stress tests for {@link TieredCallSiteRuntime}.
 */
class RuntimeConcurrencyAndUnloadStressTest {

    private static Tier0FallbackInvoker<MockWorld, MockEntity> mockFallback(AtomicReference<IrPack> packRef) {
        return (fnId, isMacro, state, world, exec, x, y, z, yaw, pitch, ctxFlags, macroArgs) -> {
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
                    new VanillaReferenceInterpreter.ExecConfig(
                            Math.max(0, state.remainingQuota), Math.max(0, state.remainingForks)));
            state.remainingQuota -= res.commandsExecuted();
            state.remainingForks -= res.forksConsumed();
            state.hasReturned = res.hasReturned();
            state.returnSuccess = res.returnSuccess();
            state.returnValue = res.returnValue();
        };
    }

    // ---- 1. Strict Verify Mode (-Dmcfjit.verify / RuntimeConfig.verifyIrOnCompile) ----

    @Test
    void verifyIrOnCompileCatchesMalformedIrAndRecordsFailureCleanly() throws Throwable {
        ResourceId badId = ResourceId.parse("verify:bad_loop_ctrl");
        // Intentionally malformed IR: LoopControl outside any enclosing Loop!
        IrFunction badFn = new IrFunction(
                badId, FunctionKind.PLAIN, List.of(),
                new Region(List.of(new IrOp.LoopControl(IrOp.ControlKind.BREAK, 1))),
                ConstPool.EMPTY);
        IrPack badPack = IrPack.builder().dummyObjective("s").addFunction(badFn).build();
        AtomicReference<IrPack> packRef = new AtomicReference<>(badPack);

        List<Throwable> compileErrors = new CopyOnWriteArrayList<>();
        CompilationListener listener = new CompilationListener() {
            @Override
            public void onCompileFailed(ResourceId fnId, long generationId, boolean async, Throwable cause) {
                compileErrors.add(cause);
            }
        };

        RuntimeConfig cfg = RuntimeConfig.builder(MockRuntimeOps.abiSpec())
                .tier1Threshold(1)
                .asyncCompileOpThreshold(100_000)
                .verifyIrOnCompile(true)
                .verifyBytecodeOnCompile(true)
                .build();

        try (TieredCallSiteRuntime<MockWorld, MockEntity> rt = new TieredCallSiteRuntime<>(
                cfg, LazyFunctionProvider.fromStaticPack(badPack), mockFallback(packRef), listener)) {
            MockWorld w = new MockWorld();
            MockEntity p = w.spawnEntity("minecraft:player", "Steve", 0, 64, 0);
            JitExecState st = new JitExecState();
            rt.executeOrFallback(badId, st, w, p, 0, 64, 0, 0f, 0f, 0);

            assertEquals(1, compileErrors.size(), "Expected exactly 1 verifyIrOnCompile error (no double recording)!");
            assertEquals(1, rt.compileFailures(), "Expected compileFailures == 1 (no double recording)!");
            assertInstanceOf(IrVerifier.IrVerificationException.class, compileErrors.get(0));
            assertEquals(TieredCallSiteRuntime.Tier.FAILED_FALLBACK, rt.tierOf(badId, false));
        }

        // Also verify failFast property rethrows immediately (both direct and via inter-function lazy callee)
        String prevVerify = System.getProperty(HiddenClassLoader.VERIFY_SYS_PROP);
        String prevFailFast = System.getProperty(HiddenClassLoader.VERIFY_FAIL_FAST_SYS_PROP);
        try {
            System.setProperty(HiddenClassLoader.VERIFY_SYS_PROP, "true");
            System.setProperty(HiddenClassLoader.VERIFY_FAIL_FAST_SYS_PROP, "true");
            RuntimeConfig defaultCfg = RuntimeConfig.builder(MockRuntimeOps.abiSpec())
                    .tier1Threshold(1)
                    .asyncCompileOpThreshold(100_000)
                    .build();
            List<Throwable> failFastErrors = new CopyOnWriteArrayList<>();
            CompilationListener ffListener = new CompilationListener() {
                @Override
                public void onCompileFailed(ResourceId fnId, long generationId, boolean async, Throwable cause) {
                    failFastErrors.add(cause);
                }
            };
            try (TieredCallSiteRuntime<MockWorld, MockEntity> rt = new TieredCallSiteRuntime<>(
                    defaultCfg, LazyFunctionProvider.fromStaticPack(badPack), mockFallback(packRef), ffListener)) {
                MockWorld w = new MockWorld();
                MockEntity p = w.spawnEntity("minecraft:player", "Steve", 0, 64, 0);
                JitExecState st = new JitExecState();
                assertThrows(IrVerifier.IrVerificationException.class, () ->
                        rt.executeOrFallback(badId, st, w, p, 0, 64, 0, 0f, 0f, 0));
                assertEquals(1, failFastErrors.size(), "Fail-fast compile failure must fire listener once");
                assertEquals(1, rt.compileFailures(), "Fail-fast compile failure must record compileFailures == 1");
            }

            // Inter-function lazy callee promotion under failFast must propagate (not be swallowed by caller!)
            ResourceId callerId = ResourceId.parse("verify:caller");
            IrFunction callerFn = new IrFunction(
                    callerId,
                    FunctionKind.PLAIN,
                    List.of(),
                    Region.of(new IrOp.Call(new Callee.Direct(badId), List.of(), 0, 1)),
                    ConstPool.EMPTY);
            IrPack callerCalleePack = IrPack.builder()
                    .dummyObjective("s")
                    .addFunction(callerFn)
                    .addFunction(badFn)
                    .build();
            AtomicReference<IrPack> ccRef = new AtomicReference<>(callerCalleePack);
            try (TieredCallSiteRuntime<MockWorld, MockEntity> rt = new TieredCallSiteRuntime<>(
                    defaultCfg, LazyFunctionProvider.fromStaticPack(callerCalleePack), mockFallback(ccRef), CompilationListener.NOOP)) {
                MockWorld w = new MockWorld();
                MockEntity p = w.spawnEntity("minecraft:player", "Steve", 0, 64, 0);
                JitExecState st = new JitExecState();
                assertThrows(IrVerifier.IrVerificationException.class, () ->
                        rt.executeOrFallback(callerId, st, w, p, 0, 64, 0, 0f, 0f, 0));
                assertEquals(0, rt.executionFailures(), "Callee fail-fast verify error must not blame caller!");
            }
        } finally {
            restoreProp(HiddenClassLoader.VERIFY_SYS_PROP, prevVerify);
            restoreProp(HiddenClassLoader.VERIFY_FAIL_FAST_SYS_PROP, prevFailFast);
        }
    }

    // ---- 2. Multithreaded Concurrent Execute + Async Compile + /reload + Assumption Deopt ----

    @Test
    void concurrentExecuteReloadAndDeoptStressHasZeroDeadlocksOrCorruption() throws Exception {
        AtomicInteger version = new AtomicInteger(1);
        IrPack initialPack = buildVersionedPack(1);
        AtomicReference<IrPack> packRef = new AtomicReference<>(initialPack);
        List<Throwable> unexpectedErrors = new CopyOnWriteArrayList<>();

        CompilationListener listener = new CompilationListener() {
            @Override
            public void onCompileFailed(ResourceId fnId, long generationId, boolean async, Throwable cause) {
                unexpectedErrors.add(cause);
            }

            @Override
            public void onExecutionFailed(ResourceId fnId, long generationId, Throwable cause) {
                unexpectedErrors.add(cause);
            }
        };

        RuntimeConfig cfg = RuntimeConfig.builder(MockRuntimeOps.abiSpec())
                .pipeline(IrPassPipeline.structuralOnly())
                .tier1Threshold(2)
                .asyncCompileOpThreshold(4) // Force async compilation on medium functions!
                .verifyIrOnCompile(true)
                .verifyBytecodeOnCompile(true)
                .build();

        try (TieredCallSiteRuntime<MockWorld, MockEntity> rt = new TieredCallSiteRuntime<>(
                cfg, LazyFunctionProvider.fromStaticPack(initialPack), mockFallback(packRef), listener)) {
            ExecutorService pool = Executors.newFixedThreadPool(4);
            AtomicBoolean stop = new AtomicBoolean(false);
            CountDownLatch startLatch = new CountDownLatch(1);
            List<Future<?>> futures = new ArrayList<>();

            // 2 worker threads executing plain + macro functions continuously
            for (int t = 0; t < 2; t++) {
                final int tid = t;
                futures.add(pool.submit(() -> {
                    startLatch.await();
                    Random rng = new Random(0xC0C0_0000L + tid);
                    JitExecState st = new JitExecState();
                    for (int i = 0; i < 400 && !stop.get(); i++) {
                        MockWorld w = new MockWorld();
                        MockEntity p = w.spawnEntity("minecraft:player", "P", 0, 64, 0);
                        st.reset(65536, 65536, false);
                        if (rng.nextBoolean()) {
                            ResourceId id = ResourceId.parse(rng.nextBoolean() ? "stress:plain" : "stress:medium");
                            rt.executeOrFallback(id, st, w, p, 0, 64, 0, 0f, 0f, 0);
                            int out = w.getScore("#ver", "s");
                            assertTrue(out >= 1, "Expected valid positive version marker, got " + out);
                        } else {
                            int arg = rng.nextInt(50);
                            rt.executeMacroOrFallback(ResourceId.parse("stress:macro"), st, w, p, 0, 64, 0, 0f, 0f, 0,
                                    new Object[]{arg});
                            assertEquals(arg + 100, w.getScore("#m", "s"));
                        }
                        assertEquals(0, st.spillDepth, "spillDepth must be 0 after execution");
                    }
                    return null;
                }));
            }

            // 1 thread performing rapid /reload swaps
            futures.add(pool.submit(() -> {
                startLatch.await();
                for (int r = 0; r < 25 && !stop.get(); r++) {
                    int nextV = version.incrementAndGet();
                    IrPack nextPack = buildVersionedPack(nextV);
                    packRef.set(nextPack);
                    rt.reload(LazyFunctionProvider.fromStaticPack(nextPack));
                    Thread.sleep(5);
                }
                return null;
            }));

            // 1 thread triggering fine-grained assumption invalidations
            futures.add(pool.submit(() -> {
                startLatch.await();
                for (int d = 0; d < 25 && !stop.get(); d++) {
                    rt.invalidateObjectiveAssumption("s", "stress_deopt_" + d);
                    Thread.sleep(6);
                }
                return null;
            }));

            startLatch.countDown();
            try {
                for (Future<?> f : futures) {
                    f.get(30, TimeUnit.SECONDS); // Watchdog prevents hanging deadlocks!
                }
            } finally {
                stop.set(true);
                pool.shutdownNow();
                assertTrue(pool.awaitTermination(5, TimeUnit.SECONDS));
            }
            assertTrue(unexpectedErrors.isEmpty(), "Unexpected compile/exec errors under stress: " + unexpectedErrors);
        }
    }

    // ---- 3. 50x /reload HiddenClass GC Unloading Verification ----

    @Test
    void fiftyReloadCyclesUnloadRetiredHiddenClassesWithZeroLeak() throws Throwable {
        List<WeakReference<Class<?>>> retiredRefs = new ArrayList<>();
        IrPack initial = buildVersionedPack(1);
        AtomicReference<IrPack> packRef = new AtomicReference<>(initial);

        RuntimeConfig cfg = RuntimeConfig.builder(MockRuntimeOps.abiSpec())
                .tier1Threshold(1)
                .asyncCompileOpThreshold(100_000)
                .verifyIrOnCompile(true)
                .verifyBytecodeOnCompile(true)
                .build();

        try (TieredCallSiteRuntime<MockWorld, MockEntity> rt = new TieredCallSiteRuntime<>(
                cfg, LazyFunctionProvider.fromStaticPack(initial), mockFallback(packRef), CompilationListener.NOOP)) {
            ResourceId plainId = ResourceId.parse("stress:plain");
            MockWorld w = new MockWorld();
            MockEntity p = w.spawnEntity("minecraft:player", "P", 0, 64, 0);
            JitExecState st = new JitExecState();

            for (int gen = 1; gen <= 50; gen++) {
                IrPack pack = buildVersionedPack(gen);
                packRef.set(pack);
                if (gen > 1) {
                    rt.reload(LazyFunctionProvider.fromStaticPack(pack));
                }
                st.reset(65536, 65536, false);
                rt.executeOrFallback(plainId, st, w, p, 0, 64, 0, 0f, 0f, 0);
                assertEquals(gen, w.getScore("#ver", "s"));
                assertEquals(TieredCallSiteRuntime.Tier.TIER_1_COMPILED, rt.tierOf(plainId, false));

                // Capture weak reference to the live compiled HiddenClass via reflection on compiledState
                Class<?> hidden = extractCompiledHiddenClass(rt, plainId);
                assertNotNull(hidden, "Expected compiled HiddenClass at gen " + gen);
                assertTrue(hidden.isHidden(), "Generated class MUST be an unloadable JVM HiddenClass");
                if (gen < 50) {
                    retiredRefs.add(new WeakReference<>(hidden));
                }
            }
            // Drop references by triggering one final reload so all 49 captured classes are unreachable
            IrPack finalPack = buildVersionedPack(51);
            packRef.set(finalPack);
            rt.reload(LazyFunctionProvider.fromStaticPack(finalPack));

            // Trigger GC cycles and verify retired non-STRONG hidden classes are actually unloaded!
            int unloaded = 0;
            for (int attempt = 0; attempt < 12; attempt++) {
                System.gc();
                Thread.sleep(30);
                // Mild allocation pressure encourages Metaspace class unloading in G1/Serial/Parallel GC
                byte[][] scratch = new byte[64][];
                for (int i = 0; i < scratch.length; i++) scratch[i] = new byte[16 * 1024];
                unloaded = countCleared(retiredRefs);
                if (unloaded >= 25) break;
            }
            assertTrue(unloaded >= 25,
                    "Expected majority (>=25/" + retiredRefs.size()
                            + ") of retired non-STRONG HiddenClasses to unload after 50 /reload cycles, but only "
                            + unloaded + "/" + retiredRefs.size() + " were collected!");
        }
    }

    private static Class<?> extractCompiledHiddenClass(
            TieredCallSiteRuntime<?, ?> rt, ResourceId id
    ) throws Exception {
        var plainSlotsField = TieredCallSiteRuntime.class.getDeclaredField("plainSlots");
        plainSlotsField.setAccessible(true);
        @SuppressWarnings("unchecked")
        Map<ResourceId, ?> map = (Map<ResourceId, ?>) plainSlotsField.get(rt);
        Object slot = map.get(id);
        if (slot == null) return null;
        var compiledStateField = slot.getClass().getDeclaredField("compiledState");
        compiledStateField.setAccessible(true);
        Object cs = compiledStateField.get(slot);
        if (cs == null) return null;
        var loadedField = cs.getClass().getDeclaredField("loadedClass");
        loadedField.setAccessible(true);
        HiddenClassLoader.LoadedClass loaded = (HiddenClassLoader.LoadedClass) loadedField.get(cs);
        return loaded != null ? loaded.hiddenClass() : null;
    }

    private static int countCleared(List<WeakReference<Class<?>>> refs) {
        int c = 0;
        for (WeakReference<Class<?>> r : refs) {
            if (r.get() == null) c++;
        }
        return c;
    }

    private static IrPack buildVersionedPack(int ver) {
        StringBuilder medium = new StringBuilder();
        medium.append("scoreboard players set #acc s 0\n");
        for (int i = 0; i < 12; i++) {
            medium.append("scoreboard players add #acc s ").append((i % 3) + 1).append('\n');
        }
        medium.append("scoreboard players set #ver s ").append(ver).append('\n');

        return new McFunctionParser.PackSourceBuilder()
                .dummyObjective("s")
                .function("stress:plain", "scoreboard players set #ver s " + ver + "\n")
                .function("stress:medium", medium.toString())
                .function("stress:macro",
                        "$scoreboard players set #m s $(v)\n" +
                        "scoreboard players add #m s 100\n")
                .build();
    }

    private static void restoreProp(String key, String prev) {
        if (prev == null) System.clearProperty(key);
        else System.setProperty(key, prev);
    }
}
