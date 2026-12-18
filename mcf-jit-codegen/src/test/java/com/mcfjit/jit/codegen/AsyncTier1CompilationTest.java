package com.mcfjit.jit.codegen;

import com.mcfjit.ir.interp.MockEntity;
import com.mcfjit.ir.interp.MockWorld;
import com.mcfjit.ir.interp.VanillaReferenceInterpreter;
import com.mcfjit.ir.model.IrPack;
import com.mcfjit.ir.model.ResourceId;
import com.mcfjit.ir.parser.McFunctionParser;
import com.mcfjit.ir.pass.IrPassPipeline;
import com.mcfjit.jit.abi.JitExecState;
import com.mcfjit.jit.abi.RuntimeAbiSpec;
import org.junit.jupiter.api.Test;

import java.lang.invoke.MethodHandle;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies non-blocking background asynchronous Tier-1 compilation for mega-functions (&gt; 200 IR ops):
 * <ol>
 *   <li>Tier-0 executes immediately without blocking while compiling in the background, then seamlessly switches to Tier-1 with bit-exact results</li>
 *   <li>{@code /reload} mid-compile safely discards stale background compilations without corrupting the new generation</li>
 *   <li>Clean {@code mcf-jit-compiler} daemon executor shutdown via {@link TieredJitEngine#close()}</li>
 * </ol>
 */
class AsyncTier1CompilationTest {

    private static String buildMegaFunctionSource(int addOps, int finalTagValue) {
        StringBuilder sb = new StringBuilder();
        sb.append("scoreboard players set #acc mega 0\n");
        for (int i = 1; i <= addOps; i++) {
            sb.append("execute if score #acc mega matches -1000000..1000000 run scoreboard players add #acc mega ")
                    .append((i % 5) + 1)
                    .append("\n");
        }
        sb.append("scoreboard players set #ver mega ").append(finalTagValue).append("\n");
        return sb.toString();
    }

    @Test
    void asyncPromotionRunsTier0WhileCompilingThenSwitchesToTier1WithIdenticalResults() throws Throwable {
        ResourceId fnId = ResourceId.parse("demo:mega");
        IrPack pack = new McFunctionParser.PackSourceBuilder()
                .dummyObjective("mega")
                .function("demo:mega", buildMegaFunctionSource(250, 100))
                .build();

        try (TieredJitEngine engine = new TieredJitEngine(
                pack,
                RuntimeAbiSpec.forMock(),
                IrPassPipeline.allEnabled(),
                true,
                McfBytecodeCompiler.DEFAULT_SPLIT_BUDGET_BYTES,
                2,     // tier1Threshold = 2
                true,  // verify bytecode via CheckClassAdapter on background thread too!
                TieredJitEngine.DEFAULT_ASYNC_COMPILE_OP_THRESHOLD // 200
        )) {
            assertTrue(engine.currentPack().function(fnId).totalOpCount() > 200,
                    "Test mega-function must exceed 200 IR ops");

            CountDownLatch enteredCompile = new CountDownLatch(1);
            CountDownLatch releaseCompile = new CountDownLatch(1);
            AtomicInteger hookCalls = new AtomicInteger(0);
            AtomicReference<String> workerThreadName = new AtomicReference<>();
            AtomicBoolean workerIsDaemon = new AtomicBoolean(false);
            AtomicInteger workerPriority = new AtomicInteger(-1);

            engine.setAsyncCompileTestHook(() -> {
                hookCalls.incrementAndGet();
                Thread t = Thread.currentThread();
                workerThreadName.set(t.getName());
                workerIsDaemon.set(t.isDaemon());
                workerPriority.set(t.getPriority());
                enteredCompile.countDown();
                try {
                    assertTrue(releaseCompile.await(10, TimeUnit.SECONDS));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });

            // Compute vanilla reference result once
            MockWorld refWorld = new MockWorld();
            MockEntity refExec = refWorld.spawnEntity("minecraft:player", "P", 0, 64, 0);
            new VanillaReferenceInterpreter(pack).execute(
                    fnId, refWorld, refExec, 0, 64, 0, 0, 0,
                    VanillaReferenceInterpreter.ExecConfig.VANILLA_DEFAULT);

            MockWorld world = new MockWorld();
            MockEntity exec = world.spawnEntity("minecraft:player", "P", 0, 64, 0);

            // Call 1 (< tier1Threshold): stays Tier-0
            engine.execute(fnId, new JitExecState(), world, exec, 0, 64, 0, 0, 0);
            assertEquals(TieredJitEngine.Tier.TIER_0_INTERPRETED, engine.tierOf(fnId));
            assertEquals(0, engine.pendingAsyncCompiles());
            refWorld.assertEquivalentTo(world);

            // Call 2 (hits tier1Threshold): transitions INTERPRETED -> COMPILING, submits async job,
            // and IMMEDIATELY executes Tier-0 on the calling thread without blocking!
            world.setScore("#acc", "mega", -1);
            world.setScore("#ver", "mega", -1);
            engine.execute(fnId, new JitExecState(), world, exec, 0, 64, 0, 0, 0);
            assertTrue(enteredCompile.await(5, TimeUnit.SECONDS), "Background compiler thread must start");
            assertEquals(TieredJitEngine.Tier.TIER_1_COMPILING, engine.tierOf(fnId));
            assertEquals(1, engine.pendingAsyncCompiles());
            assertEquals("mcf-jit-compiler", workerThreadName.get());
            assertTrue(workerIsDaemon.get(), "Compiler thread MUST be a daemon thread");
            assertEquals(Thread.MIN_PRIORITY, workerPriority.get(), "Compiler thread MUST run at MIN_PRIORITY");
            refWorld.assertEquivalentTo(world);

            // Calls 3 & 4 while compile is paused in-flight: must continue executing Tier-0 with ZERO blocking
            // and ZERO duplicate background submissions!
            for (int call = 3; call <= 4; call++) {
                world.setScore("#acc", "mega", -call);
                world.setScore("#ver", "mega", -call);
                engine.execute(fnId, new JitExecState(), world, exec, 0, 64, 0, 0, 0);
                assertEquals(TieredJitEngine.Tier.TIER_1_COMPILING, engine.tierOf(fnId));
                assertEquals(1, engine.pendingAsyncCompiles());
                refWorld.assertEquivalentTo(world);
            }
            assertEquals(1, hookCalls.get(), "CAS must prevent duplicate async compile submissions!");

            // Release background compile and wait for completion
            releaseCompile.countDown();
            assertTrue(engine.awaitPendingCompilations(10_000), "Async compilation must complete cleanly");
            assertEquals(0, engine.pendingAsyncCompiles());
            assertEquals(1, engine.asyncCompilesCompleted());
            assertEquals(0, engine.asyncCompilesDiscarded());
            assertEquals(TieredJitEngine.Tier.TIER_1_COMPILED, engine.tierOf(fnId));
            assertNotNull(engine.loadedClass(fnId));
            assertTrue(engine.loadedClass(fnId).hiddenClass().isHidden());

            // Next invocation executes directly via installed Tier-1 HiddenClass (trampoline invocation counter stops growing!)
            int trampCountBeforeTier1 = engine.invocationCount(fnId);
            world.setScore("#acc", "mega", -999);
            world.setScore("#ver", "mega", -999);
            engine.execute(fnId, new JitExecState(), world, exec, 0, 64, 0, 0, 0);
            assertEquals(trampCountBeforeTier1, engine.invocationCount(fnId),
                    "Post-install invocation must bypass Tier-0 trampoline directly into Tier-1 MutableCallSite!");
            refWorld.assertEquivalentTo(world);
        }
    }

    @Test
    void reloadMidCompileSafelyDiscardsStaleBackgroundCompilationWithoutCorruptingNewGeneration() throws Throwable {
        ResourceId fnId = ResourceId.parse("demo:mega_reload");
        IrPack packV1 = new McFunctionParser.PackSourceBuilder()
                .dummyObjective("mega")
                .function("demo:mega_reload", buildMegaFunctionSource(240, 111))
                .build();
        IrPack packV2 = new McFunctionParser.PackSourceBuilder()
                .dummyObjective("mega")
                .function("demo:mega_reload", buildMegaFunctionSource(240, 222))
                .build();

        try (TieredJitEngine engine = new TieredJitEngine(
                packV1,
                RuntimeAbiSpec.forMock(),
                IrPassPipeline.allEnabled(),
                true,
                McfBytecodeCompiler.DEFAULT_SPLIT_BUDGET_BYTES,
                1,     // promote on first call
                true,
                TieredJitEngine.DEFAULT_ASYNC_COMPILE_OP_THRESHOLD
        )) {
            CountDownLatch gen1Entered = new CountDownLatch(1);
            CountDownLatch gen1Release = new CountDownLatch(1);
            AtomicInteger hookRuns = new AtomicInteger(0);
            engine.setAsyncCompileTestHook(() -> {
                if (hookRuns.getAndIncrement() == 0) {
                    gen1Entered.countDown();
                    try {
                        assertTrue(gen1Release.await(10, TimeUnit.SECONDS));
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
            });

            MethodHandle cachedInvoker = engine.dynamicInvoker(fnId);
            MockWorld world = new MockWorld();
            MockEntity exec = world.spawnEntity("minecraft:player", "P", 0, 64, 0);

            // Trigger gen-1 async compile
            long gen1 = engine.reloadGeneration();
            engine.execute(fnId, new JitExecState(), world, exec, 0, 64, 0, 0, 0);
            assertEquals(111, world.getScore("#ver", "mega"));
            assertTrue(gen1Entered.await(5, TimeUnit.SECONDS));
            assertEquals(TieredJitEngine.Tier.TIER_1_COMPILING, engine.tierOf(fnId));
            assertEquals(1, engine.pendingAsyncCompiles());

            // Perform /reload WHILE gen-1 compile is paused mid-flight!
            engine.reload(packV2);
            assertTrue(engine.reloadGeneration() > gen1);
            assertEquals(TieredJitEngine.Tier.TIER_0_INTERPRETED, engine.tierOf(fnId));
            assertNull(engine.loadedClass(fnId));

            // Release stale gen-1 compilation and wait for it to finish
            gen1Release.countDown();
            assertTrue(engine.awaitPendingCompilations(10_000));

            // Stale gen-1 compilation MUST be discarded cleanly without touching gen-2!
            assertEquals(1, engine.asyncCompilesDiscarded(), "Stale gen-1 compilation MUST be discarded");
            assertEquals(0, engine.asyncCompilesCompleted(), "Stale gen-1 compilation MUST NOT install");
            assertEquals(TieredJitEngine.Tier.TIER_0_INTERPRETED, engine.tierOf(fnId));
            assertNull(engine.loadedClass(fnId));

            // Execute gen-2 via previously cached dynamicInvoker -> runs gen-2 Tier-0 & submits gen-2 async compile
            world.setScore("#ver", "mega", 0);
            cachedInvoker.invoke(new JitExecState(), world, exec, 0.0, 64.0, 0.0, 0.0f, 0.0f, 0, "minecraft:overworld");
            assertEquals(222, world.getScore("#ver", "mega"), "Gen-2 execution must observe packV2");

            assertTrue(engine.awaitPendingCompilations(10_000));
            assertEquals(TieredJitEngine.Tier.TIER_1_COMPILED, engine.tierOf(fnId));
            assertEquals(1, engine.asyncCompilesCompleted());

            // Verify compiled gen-2 Tier-1 executes packV2 (222), NOT stale packV1 (111)!
            world.setScore("#ver", "mega", 0);
            cachedInvoker.invoke(new JitExecState(), world, exec, 0.0, 64.0, 0.0, 0.0f, 0.0f, 0, "minecraft:overworld");
            assertEquals(222, world.getScore("#ver", "mega"), "Gen-2 Tier-1 must execute packV2!");
        }
    }

    @Test
    void closeShutsDownCompilerExecutorCleanly() throws Exception {
        ResourceId fnId = ResourceId.parse("demo:mega_shutdown");
        IrPack pack = new McFunctionParser.PackSourceBuilder()
                .dummyObjective("mega")
                .function("demo:mega_shutdown", buildMegaFunctionSource(220, 7))
                .build();

        TieredJitEngine engine = new TieredJitEngine(
                pack,
                RuntimeAbiSpec.forMock(),
                IrPassPipeline.allEnabled(),
                true,
                McfBytecodeCompiler.DEFAULT_SPLIT_BUDGET_BYTES,
                1,
                false,
                TieredJitEngine.DEFAULT_ASYNC_COMPILE_OP_THRESHOLD
        );

        MockWorld world = new MockWorld();
        MockEntity exec = world.spawnEntity("minecraft:player", "P", 0, 64, 0);
        engine.execute(fnId, new JitExecState(), world, exec, 0, 64, 0, 0, 0);
        assertTrue(engine.awaitPendingCompilations(10_000));
        assertEquals(TieredJitEngine.Tier.TIER_1_COMPILED, engine.tierOf(fnId));

        engine.close();
        assertTrue(engine.isClosed());
        assertTrue(engine.awaitExecutorTermination(5_000), "Background compiler executor MUST terminate cleanly on close()");
        assertEquals(0, engine.pendingAsyncCompiles());

        // Calling close() again is idempotent
        assertDoesNotThrow(engine::close);
    }
}
