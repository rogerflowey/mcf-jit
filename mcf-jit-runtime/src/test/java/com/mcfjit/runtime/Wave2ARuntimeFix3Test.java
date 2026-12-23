package com.mcfjit.runtime;

import com.mcfjit.ir.interp.MockEntity;
import com.mcfjit.ir.interp.MockWorld;
import com.mcfjit.ir.interp.VanillaReferenceInterpreter;
import com.mcfjit.ir.model.*;
import com.mcfjit.ir.parser.McFunctionParser;
import com.mcfjit.jit.abi.JitExecState;
import com.mcfjit.jit.abi.MockRuntimeOps;
import com.mcfjit.jit.abi.RuntimeAbiSpec;
import com.mcfjit.jit.codegen.HiddenClassLoader;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Wave 2A (Fundamental Fix #3) {@link TieredCallSiteRuntime} regression tests (P1-2 &amp; strictQuota):
 * <ol>
 *   <li>Monotonic {@code compileToken} prevents a stale same-generation async compile (succeeding OR failing!)
 *       from clobbering a newer compile's {@code tier}, {@code failedGeneration}, or {@code compiledState}.</li>
 *   <li>{@code compileNow} retries cleanly (up to 4 attempts) instead of throwing {@code IllegalStateException}
 *       when {@code invalidateObjectiveAssumption} fires mid-compile.</li>
 *   <li>{@code tryExecuteInternal} refuses to dispatch an already-invalidated {@code CompiledSlotState}
 *       whose {@code objSnapStamp} predates {@code invalidateObjectiveAssumption}.</li>
 *   <li>{@code RuntimeConfig.strictQuota()} defaults to {@code false} and wires cleanly into lowering.</li>
 * </ol>
 */
class Wave2ARuntimeFix3Test {

    private static String buildMegaSource(int lines, String objective, int value) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < lines; i++) {
            sb.append("scoreboard players set #x").append(i).append(' ').append(objective).append(' ').append(value + i).append('\n');
        }
        return sb.toString();
    }

    private static Tier0FallbackInvoker<MockWorld, MockEntity> mockFallback(
            AtomicReference<IrPack> packRef, AtomicInteger counter
    ) {
        return (fnId, isMacro, state, level, exec, x, y, z, yaw, pitch, flags, macroArgs) -> {
            counter.incrementAndGet();
            IrPack pack = packRef.get();
            if (pack != null && pack.function(fnId) != null) {
                new VanillaReferenceInterpreter(pack).execute(
                        fnId, level, exec, x, y, z, yaw, pitch, VanillaReferenceInterpreter.ExecConfig.VANILLA_DEFAULT);
            }
        };
    }

    @Test
    void staleSameGenerationAsyncCompileFailureNeverClobbersNewerCompileToken() throws Exception {
        ResourceId fnId = ResourceId.parse("w2a:token_race");
        IrPack packDummy = new McFunctionParser.PackSourceBuilder()
                .objectiveKind(IrPack.AUTHORITATIVE_SNAPSHOT_KEY, ObjectiveKind.CRITERION)
                .dummyObjective("foo")
                .function("w2a:token_race", buildMegaSource(180, "foo", 1))
                .build();
        AtomicReference<IrPack> packRef = new AtomicReference<>(packDummy);
        AtomicInteger loadCount = new AtomicInteger(0);
        CountDownLatch asyncEnteredLoad = new CountDownLatch(1);
        CountDownLatch releaseStaleAsync = new CountDownLatch(1);
        AtomicBoolean staleFailed = new AtomicBoolean(false);

        LazyFunctionProvider provider = new LazyFunctionProvider() {
            @Override
            public int estimateOpCount(ResourceId id) {
                return fnId.equals(id) ? 180 : -1;
            }

            @Override
            public List<ResourceId> resolveTagTargets(ResourceId tagId) {
                return List.of();
            }

            @Override
            public Map<String, ObjectiveKind> snapshotObjectiveKinds() {
                return packRef.get().objectiveKinds();
            }

            @Override
            public Optional<IrPack> loadClosurePack(
                    ResourceId rootId, boolean expectMacro, Map<String, ObjectiveKind> objectiveKinds
            ) {
                int call = loadCount.incrementAndGet();
                if (call == 1) {
                    // First (async) compile pauses inside loadClosurePack, then throws a failure!
                    asyncEnteredLoad.countDown();
                    try {
                        assertTrue(releaseStaleAsync.await(10, TimeUnit.SECONDS));
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    staleFailed.set(true);
                    throw new RuntimeException("stale-async-transient-failure");
                }
                return Optional.of(packRef.get());
            }
        };

        RuntimeConfig cfg = RuntimeConfig.builder(MockRuntimeOps.abiSpec())
                .tier1Threshold(1)
                .asyncCompileOpThreshold(50)
                .build();
        assertFalse(cfg.strictQuota(), "RuntimeConfig.strictQuota must default to false in production");

        try (TieredCallSiteRuntime<MockWorld, MockEntity> rt = new TieredCallSiteRuntime<>(
                cfg, provider, mockFallback(packRef, new AtomicInteger()))) {
            // 1. Trigger async compile #1 (token 1) and pause it inside loadClosurePack
            assertTrue(rt.requestAsyncCompile(fnId, false));
            assertTrue(asyncEnteredLoad.await(5, TimeUnit.SECONDS));
            assertEquals(TieredCallSiteRuntime.Tier.TIER_1_COMPILING, rt.tierOf(fnId, false));

            // 2. Sync compileNow takes token 2 and installs successfully!
            HiddenClassLoader.LoadedClass installed = rt.compileNow(fnId, false);
            assertNotNull(installed);
            assertEquals(TieredCallSiteRuntime.Tier.TIER_1_COMPILED, rt.tierOf(fnId, false));

            // 3. Release stale async compile #1 (which throws) -> MUST NOT poison slot or bump compileFailures!
            releaseStaleAsync.countDown();
            assertTrue(rt.awaitPendingCompilations(10_000));
            assertTrue(staleFailed.get());
            assertEquals(TieredCallSiteRuntime.Tier.TIER_1_COMPILED, rt.tierOf(fnId, false),
                    "Stale async compile failure MUST NOT downgrade/poison newer compiled slot!");
            assertEquals(0, rt.compileFailures(),
                    "Superseded stale compile failure must not pollute compileFailures metric");
            assertSame(installed.hiddenClass(), rt.loadedClass(fnId, false).hiddenClass());
        }
    }

    @Test
    void compileNowRetriesCleanlyWhenObjectiveInvalidatedDuringCompile() {
        ResourceId fnId = ResourceId.parse("w2a:retry_on_obj_change");
        IrPack rawNeutral = new McFunctionParser.PackSourceBuilder()
                .function("w2a:retry_on_obj_change", "scoreboard players set #x foo 7\n")
                .build();
        IrFunction rawFn = rawNeutral.function(fnId);

        AtomicBoolean fooIsDummy = new AtomicBoolean(true);
        AtomicInteger snapshotCalls = new AtomicInteger(0);
        AtomicReference<IrPack> packRef = new AtomicReference<>(rawNeutral);

        LazyFunctionProvider dynamicProvider = new LazyFunctionProvider() {
            @Override
            public int estimateOpCount(ResourceId id) {
                return fnId.equals(id) ? 1 : -1;
            }

            @Override
            public List<ResourceId> resolveTagTargets(ResourceId tagId) {
                return List.of();
            }

            @Override
            public Map<String, ObjectiveKind> snapshotObjectiveKinds() {
                snapshotCalls.incrementAndGet();
                return fooIsDummy.get()
                        ? Map.of(IrPack.AUTHORITATIVE_SNAPSHOT_KEY, ObjectiveKind.CRITERION,
                                "foo", ObjectiveKind.DUMMY)
                        : Map.of(IrPack.AUTHORITATIVE_SNAPSHOT_KEY, ObjectiveKind.CRITERION,
                                "foo", ObjectiveKind.CRITERION);
            }

            @Override
            public Optional<IrPack> loadClosurePack(
                    ResourceId rootId, boolean expectMacro, Map<String, ObjectiveKind> objectiveKinds
            ) {
                IrPack.Builder b = IrPack.builder().addFunction(rawFn);
                objectiveKinds.forEach(b::objectiveKind);
                return Optional.of(b.build());
            }
        };

        RuntimeConfig cfg = RuntimeConfig.builder(MockRuntimeOps.abiSpec()).tier1Threshold(1).build();
        try (TieredCallSiteRuntime<MockWorld, MockEntity> rt = new TieredCallSiteRuntime<>(
                cfg, dynamicProvider, mockFallback(packRef, new AtomicInteger()))) {
            AtomicBoolean injectedOnce = new AtomicBoolean(false);
            rt.setSyncCompileTestHook(() -> {
                if (injectedOnce.compareAndSet(false, true)) {
                    // Mutate foo -> CRITERION and invalidate right before installLock!
                    fooIsDummy.set(false);
                    rt.invalidateObjectiveAssumption("foo", "concurrent_criterion_change");
                }
            });

            // compileNow MUST NOT throw IllegalStateException; it must retry cleanly with fresh objKinds!
            HiddenClassLoader.LoadedClass loaded = rt.compileNow(fnId, false);
            assertNotNull(loaded);
            assertEquals(2, snapshotCalls.get(), "compileNow must retry once with fresh objective snapshot");
            assertEquals(TieredCallSiteRuntime.Tier.TIER_1_COMPILED, rt.tierOf(fnId, false));
            assertFalse(rt.hasAssumedDummyObjective("foo"),
                    "Retried compilation must NOT assume foo is DUMMY after it became CRITERION!");
        }
    }

    @Test
    void tryExecuteNeverDispatchesCompiledStateWithStaleObjSnapStamp() {
        ResourceId fnId = ResourceId.parse("w2a:stale_dispatch");
        IrPack pack = new McFunctionParser.PackSourceBuilder()
                .objectiveKind(IrPack.AUTHORITATIVE_SNAPSHOT_KEY, ObjectiveKind.CRITERION)
                .dummyObjective("foo")
                .function("w2a:stale_dispatch", "scoreboard players set #x foo 99\n")
                .build();
        AtomicReference<IrPack> packRef = new AtomicReference<>(pack);
        AtomicInteger fallbackCalls = new AtomicInteger(0);
        RuntimeConfig cfg = RuntimeConfig.builder(MockRuntimeOps.abiSpec()).tier1Threshold(1).build();

        try (TieredCallSiteRuntime<MockWorld, MockEntity> rt = new TieredCallSiteRuntime<>(
                cfg, LazyFunctionProvider.fromStaticPack(pack), mockFallback(packRef, fallbackCalls))) {
            rt.compileNow(fnId, false);
            TieredCallSiteRuntime.FunctionSlot slot = rt.slotForTest(fnId, false);
            Object staleState = rt.snapshotCompiledStateForTest(slot);
            assertTrue(rt.hasAssumedDummyObjective("foo"));

            // Invalidate "foo" -> bumps objectiveChangeStamp["foo"] past staleState.objSnapStamp!
            assertEquals(1, rt.invalidateObjectiveAssumption("foo", "test"));

            // Simulate a concurrent reader holding the pre-invalidation CompiledSlotState
            rt.restoreCompiledStateForTest(slot, staleState, TieredCallSiteRuntime.Tier.TIER_1_COMPILED);

            // loadedClass MUST reject the stale CompiledSlotState
            assertNull(rt.loadedClass(fnId, false),
                    "loadedClass must reject CompiledSlotState invalidated by objectiveChangeStamp");

            // tryExecute MUST NOT execute the invalidated handle (re-checks objSnapStamp and retries/falls back)
            MockWorld w = new MockWorld();
            JitExecState st = new JitExecState();
            st.reset(1000, 1000, false);
            ExecOutcome out = rt.tryExecute(fnId, st, w, null, 0, 64, 0, 0, 0, 0);
            assertEquals(ExecOutcome.PRE_EXEC_FALLBACK, out,
                    "tryExecuteInternal must NEVER dispatch a CompiledSlotState invalidated by objectiveChangeStamp");
            assertFalse(w.hasScore("#x", "foo"), "Invalidated handle MUST NOT have executed!");
        }
    }

    @Test
    void runtimeConfigStrictQuotaEnablesExactPerCommandBailout() {
        ResourceId fnId = ResourceId.parse("w2a:strict_rt");
        IrPack pack = new McFunctionParser.PackSourceBuilder()
                .dummyObjective("q")
                .function("w2a:strict_rt", """
                        scoreboard players set #a q 1
                        scoreboard players set #b q 2
                        scoreboard players set #c q 3
                        scoreboard players set #a q 99
                        """)
                .build();
        AtomicReference<IrPack> packRef = new AtomicReference<>(pack);
        RuntimeConfig strictCfg = RuntimeConfig.builder(MockRuntimeOps.abiSpec())
                .tier1Threshold(1)
                .strictQuota(true)
                .build();
        assertTrue(strictCfg.strictQuota());

        try (TieredCallSiteRuntime<MockWorld, MockEntity> rt = new TieredCallSiteRuntime<>(
                strictCfg, LazyFunctionProvider.fromStaticPack(pack), mockFallback(packRef, new AtomicInteger()))) {
            rt.compileNow(fnId, false);
            MockWorld w = new MockWorld();
            JitExecState st = new JitExecState();
            st.reset(2, 65536, true);
            assertEquals(ExecOutcome.EXECUTED_OK,
                    rt.tryExecute(fnId, st, w, null, 0, 64, 0, 0, 0, 0));
            assertEquals(1, w.getScore("#a", "q"), "strictQuota=true must preserve #a=1 on quota=2 bailout");
            assertEquals(2, w.getScore("#b", "q"));
            assertFalse(w.hasScore("#c", "q"));
            assertEquals(0, st.remainingQuota);
        }
    }
}
