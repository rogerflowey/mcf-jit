package com.mcfjit.runtime;

import com.mcfjit.ir.analysis.EffectSummary;
import com.mcfjit.ir.interp.MockEntity;
import com.mcfjit.ir.interp.MockWorld;
import com.mcfjit.ir.model.*;
import com.mcfjit.ir.parser.McFunctionParser;
import com.mcfjit.jit.abi.BridgeDomain;
import com.mcfjit.jit.abi.JitExecState;
import com.mcfjit.jit.abi.MockRuntimeOps;
import com.mcfjit.jit.abi.RuntimeAbiSpec;
import com.mcfjit.jit.codegen.HiddenClassLoader;
import org.junit.jupiter.api.Test;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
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
 * Wave 3 regression tests for `:mcf-jit-runtime` P1 fixes (P1-22..28 &amp; P1-31).
 */
class Wave3RuntimeP1FixesTest {

    public static final class CalleeBoomBridge {
        public static void explode(JitExecState state, MockWorld level) {
            level.setScore("#boom_partial", "obj", 1);
            throw new IllegalStateException("simulated callee crash");
        }
    }

    private static RuntimeAbiSpec boomAbi() {
        RuntimeAbiSpec base = RuntimeAbiSpec.forMock();
        return new RuntimeAbiSpec(
                CalleeBoomBridge.class.getName().replace('.', '/'),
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
    }

    private static OpDesc boomOp() {
        return OpDesc.builder("test.callee_boom", "explode")
                .category(OpDesc.OpCategory.ACTION)
                .returnType(ValueType.VOID)
                .needsState(true).needsLevel(true)
                .countsQuota(false).producesResult(false)
                .effect(EffectSummary.OPAQUE_BARRIER)
                .build();
    }

    // ---- P1-22: Crashing direct/tag callee blacklisted while innocent caller stays compiled ----

    @Test
    void p1_22_crashingCompiledCalleeBlacklistedWhileCallerStaysCompiled() {
        ResourceId callerId = ResourceId.parse("p122:caller");
        ResourceId boomId = ResourceId.parse("p122:boom");
        IrPack parsed = new McFunctionParser.PackSourceBuilder()
                .dummyObjective("obj")
                .function("p122:caller", """
                        scoreboard players set #before obj 1
                        function p122:boom
                        scoreboard players set #after obj 2
                        """)
                .build();
        IrPack pack = parsed.toBuilder()
                .addFunction(new IrFunction(boomId, FunctionKind.PLAIN, List.of(),
                        Region.of(new IrOp.Intrinsic(boomOp(), List.of(), -1, 1)), ConstPool.EMPTY))
                .build();

        AtomicInteger fallbackCount = new AtomicInteger();
        List<ResourceId> failedIds = new ArrayList<>();
        CompilationListener listener = new CompilationListener() {
            @Override
            public void onExecutionFailed(ResourceId fnId, long generationId, Throwable cause) {
                failedIds.add(fnId);
            }
        };

        Tier0FallbackInvoker<MockWorld, MockEntity> fallback =
                (fnId, isMacro, state, level, exec, x, y, z, yaw, pitch, flags, macroArgs) -> {
                    fallbackCount.incrementAndGet();
                    if (fnId.equals(boomId)) {
                        level.setScore("#boom_tier0", "obj", 77);
                    }
                };

        RuntimeConfig cfg = RuntimeConfig.builder(boomAbi())
                .tier1Threshold(1)
                .asyncCompileOpThreshold(1000)
                .build();

        try (TieredCallSiteRuntime<MockWorld, MockEntity> rt =
                     new TieredCallSiteRuntime<>(cfg, LazyFunctionProvider.fromStaticPack(pack), fallback, listener)) {
            rt.compileNow(boomId);
            rt.compileNow(callerId);
            assertEquals(TieredCallSiteRuntime.Tier.TIER_1_COMPILED, rt.tierOf(callerId));
            assertEquals(TieredCallSiteRuntime.Tier.TIER_1_COMPILED, rt.tierOf(boomId));

            MockWorld world = new MockWorld();
            JitExecState st1 = rt.borrowState();
            st1.remainingQuota = 1000;
            ExecOutcome out1 = rt.tryExecute(callerId, st1, world, null, 0, 64, 0, 0, 0, 0);
            rt.releaseState(st1);

            assertEquals(ExecOutcome.MID_EXEC_FAILED, out1, "Mid-exec crash must return MID_EXEC_FAILED");
            assertEquals(TieredCallSiteRuntime.Tier.FAILED_FALLBACK, rt.tierOf(boomId),
                    "Crashing callee B MUST be blacklisted as FAILED_FALLBACK");
            assertEquals(TieredCallSiteRuntime.Tier.TIER_1_COMPILED, rt.tierOf(callerId),
                    "Innocent caller A MUST stay TIER_1_COMPILED");
            assertEquals(1, rt.executionFailures());
            assertEquals(List.of(boomId), failedIds);

            // 2nd execution: caller STILL runs compiled, invokes boom's callSite which delegates to Tier-0!
            JitExecState st2 = rt.borrowState();
            st2.remainingQuota = 1000;
            ExecOutcome out2 = rt.tryExecute(callerId, st2, world, null, 0, 64, 0, 0, 0, 0);
            rt.releaseState(st2);

            assertEquals(ExecOutcome.EXECUTED_OK, out2);
            assertEquals(1, fallbackCount.get(), "Blacklisted callee B should execute via Tier-0 fallback");
            assertEquals(77, world.getScore("#boom_tier0", "obj"));
            assertEquals(2, world.getScore("#after", "obj"));
        }
    }

    @Test
    void p1_22_crashingTagCalleeBlacklistedWhileCallerStaysCompiled() {
        ResourceId callerId = ResourceId.parse("p122t:caller");
        ResourceId boomId = ResourceId.parse("p122t:boom");
        IrPack parsed = new McFunctionParser.PackSourceBuilder()
                .dummyObjective("obj")
                .function("p122t:caller", "function #p122t:run_all\n")
                .functionTag("p122t:run_all", "p122t:boom")
                .build();
        IrPack pack = parsed.toBuilder()
                .addFunction(new IrFunction(boomId, FunctionKind.PLAIN, List.of(),
                        Region.of(new IrOp.Intrinsic(boomOp(), List.of(), -1, 1)), ConstPool.EMPTY))
                .build();

        RuntimeConfig cfg = RuntimeConfig.builder(boomAbi())
                .tier1Threshold(1)
                .asyncCompileOpThreshold(1000)
                .build();

        try (TieredCallSiteRuntime<MockWorld, MockEntity> rt = new TieredCallSiteRuntime<>(
                cfg, LazyFunctionProvider.fromStaticPack(pack),
                (fnId, isMacro, st, w, e, x, y, z, yaw, pitch, fl, args) -> {})) {
            rt.compileNow(boomId);
            rt.compileNow(callerId);

            MockWorld world = new MockWorld();
            JitExecState st = rt.borrowState();
            st.remainingQuota = 1000;
            ExecOutcome out = rt.tryExecute(callerId, st, world, null, 0, 64, 0, 0, 0, 0);
            rt.releaseState(st);

            assertEquals(ExecOutcome.MID_EXEC_FAILED, out);
            assertEquals(TieredCallSiteRuntime.Tier.FAILED_FALLBACK, rt.tierOf(boomId));
            assertEquals(TieredCallSiteRuntime.Tier.TIER_1_COMPILED, rt.tierOf(callerId));
        }
    }

    // ---- P1-23: Closed/generation guards & complete teardown in close() ----

    @Test
    void p1_23_closeReleasesProviderAndFallbackAndBlocksPostCloseMutations() {
        ResourceId fnId = ResourceId.parse("p123:fn");
        IrPack pack = new McFunctionParser.PackSourceBuilder()
                .function("p123:fn", "scoreboard players set #a obj 1\n")
                .build();

        Object[] anchorBox = new Object[]{new Object()};
        WeakReference<Object> serverRef = new WeakReference<>(anchorBox[0]);
        final Object pinObj = anchorBox[0];
        anchorBox[0] = null;

        LazyFunctionProvider anchoredProvider = new LazyFunctionProvider() {
            @SuppressWarnings("unused")
            final Object pin = pinObj;
            final LazyFunctionProvider delegate = LazyFunctionProvider.fromStaticPack(pack);

            @Override public boolean functionExists(ResourceId id) { return delegate.functionExists(id); }
            @Override public int estimateOpCount(ResourceId id) { return delegate.estimateOpCount(id); }
            @Override public Optional<IrPack> loadClosurePack(ResourceId id, boolean isMacro, Map<String, ObjectiveKind> objKinds) {
                return delegate.loadClosurePack(id, isMacro, objKinds);
            }
            @Override public List<ResourceId> resolveTagTargets(ResourceId tagId) { return delegate.resolveTagTargets(tagId); }
        };
        Tier0FallbackInvoker<MockWorld, MockEntity> anchoredFallback =
                (id, isMacro, state, l, e, x, y, z, yaw, pitch, flags, args) -> {
                    if (pinObj == null) throw new AssertionError();
                };

        RuntimeConfig cfg = RuntimeConfig.builder(RuntimeAbiSpec.forMock())
                .tier1Threshold(1)
                .build();
        TieredCallSiteRuntime<MockWorld, MockEntity> rt =
                new TieredCallSiteRuntime<>(cfg, anchoredProvider, anchoredFallback);
        rt.compileNow(fnId);
        assertEquals(1, rt.plainSlotCount());

        rt.close();
        assertTrue(rt.isClosed());
        assertEquals(0, rt.plainSlotCount());
        assertEquals(0, rt.macroSlotCount());
        assertEquals(0, rt.tagCallSiteCount());

        // Post-close resolve*CallSite, reload, invalidate* MUST NOT repopulate maps or resurrect provider!
        rt.resolveDirectCallSite(ResourceId.parse("p123:ghost"));
        rt.resolveMacroCallSite(ResourceId.parse("p123:ghost_m"));
        rt.resolveTagCallSite(ResourceId.parse("p123:ghost_t"));
        assertEquals(0, rt.plainSlotCount());
        assertEquals(0, rt.macroSlotCount());
        assertEquals(0, rt.tagCallSiteCount());

        long genAfterClose = rt.reloadGeneration();
        rt.reload(LazyFunctionProvider.fromStaticPack(pack));
        rt.invalidateAssumption("post_close");
        assertEquals(0, rt.invalidateObjectiveAssumption("obj", "post_close"));
        assertEquals(genAfterClose, rt.reloadGeneration(), "reload/invalidate MUST be no-ops after close()");

        // Verify via helper scope that close() released activeGeneration's strong refs to provider/fallback!
        WeakReference<Object> detachedAnchorRef = createAndCloseAnchoredRuntime(cfg, pack);
        for (int i = 0; i < 10 && detachedAnchorRef.get() != null; i++) {
            System.gc();
            try { Thread.sleep(15); } catch (InterruptedException ignored) {}
        }
        assertNull(detachedAnchorRef.get(), "close() MUST release activeGeneration references to provider/fallback");
    }

    private static WeakReference<Object> createAndCloseAnchoredRuntime(RuntimeConfig cfg, IrPack pack) {
        final Object serverAnchor = new Object();
        WeakReference<Object> ref = new WeakReference<>(serverAnchor);
        LazyFunctionProvider prov = new LazyFunctionProvider() {
            @SuppressWarnings("unused")
            final Object pin = serverAnchor;
            final LazyFunctionProvider delegate = LazyFunctionProvider.fromStaticPack(pack);
            @Override public boolean functionExists(ResourceId id) { return delegate.functionExists(id); }
            @Override public int estimateOpCount(ResourceId id) { return delegate.estimateOpCount(id); }
            @Override public Optional<IrPack> loadClosurePack(ResourceId id, boolean isMacro, Map<String, ObjectiveKind> objKinds) {
                return delegate.loadClosurePack(id, isMacro, objKinds);
            }
            @Override public List<ResourceId> resolveTagTargets(ResourceId tagId) { return delegate.resolveTagTargets(tagId); }
        };
        Tier0FallbackInvoker<MockWorld, MockEntity> fb =
                (id, isMacro, state, l, e, x, y, z, yaw, pitch, flags, args) -> {
                    if (serverAnchor == null) throw new AssertionError();
                };
        TieredCallSiteRuntime<MockWorld, MockEntity> rt = new TieredCallSiteRuntime<>(cfg, prov, fb);
        rt.compileNow(ResourceId.parse("p123:fn"));
        rt.close();
        // Keep `rt` alive until return? Even better, check that `rt` itself no longer pins `serverAnchor`!
        assertTrue(rt.isClosed());
        return ref;
    }

    // ---- P1-24: Concurrent compileNow() token supersession ----

    @Test
    void p1_24_concurrentCompileNowHandlesTokenSupersessionGracefully() throws Exception {
        ResourceId fnId = ResourceId.parse("p124:race");
        IrPack pack = new McFunctionParser.PackSourceBuilder()
                .function("p124:race", "scoreboard players set #x obj 42\n")
                .build();

        CountDownLatch t1Entered = new CountDownLatch(1);
        CountDownLatch allowT1Proceed = new CountDownLatch(1);
        CountDownLatch t2Entered = new CountDownLatch(1);
        AtomicInteger calls = new AtomicInteger();

        LazyFunctionProvider racingProvider = new LazyFunctionProvider() {
            final LazyFunctionProvider delegate = LazyFunctionProvider.fromStaticPack(pack);

            @Override public boolean functionExists(ResourceId id) { return delegate.functionExists(id); }
            @Override public int estimateOpCount(ResourceId id) { return delegate.estimateOpCount(id); }
            @Override public List<ResourceId> resolveTagTargets(ResourceId tagId) { return List.of(); }

            @Override
            public Optional<IrPack> loadClosurePack(ResourceId id, boolean isMacro, Map<String, ObjectiveKind> objKinds) {
                int c = calls.incrementAndGet();
                if (c == 1) {
                    t1Entered.countDown();
                    try { assertTrue(allowT1Proceed.await(5, TimeUnit.SECONDS)); } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                } else if (c == 2) {
                    t2Entered.countDown();
                    try { Thread.sleep(80); } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
                return delegate.loadClosurePack(id, isMacro, objKinds);
            }
        };

        RuntimeConfig cfg = RuntimeConfig.builder(RuntimeAbiSpec.forMock()).tier1Threshold(1).build();
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try (TieredCallSiteRuntime<MockWorld, MockEntity> rt = new TieredCallSiteRuntime<>(
                cfg, racingProvider, (id, m, st, w, e, x, y, z, yaw, pitch, fl, a) -> {})) {
            Future<HiddenClassLoader.LoadedClass> f1 = pool.submit(() -> rt.compileNow(fnId));
            assertTrue(t1Entered.await(5, TimeUnit.SECONDS));
            Future<HiddenClassLoader.LoadedClass> f2 = pool.submit(() -> rt.compileNow(fnId));
            assertTrue(t2Entered.await(5, TimeUnit.SECONDS));
            allowT1Proceed.countDown();

            HiddenClassLoader.LoadedClass lc1 = f1.get(10, TimeUnit.SECONDS);
            HiddenClassLoader.LoadedClass lc2 = f2.get(10, TimeUnit.SECONDS);
            assertNotNull(lc1, "Superseded compileNow MUST return compiled class without throwing");
            assertNotNull(lc2);
            assertSame(lc1, lc2);
        } finally {
            pool.shutdownNow();
        }
    }

    // ---- P1-25: hotSwapTier2 preserves objKinds in fallback IrPack ----

    @Test
    void p1_25_hotSwapTier2PreservesObjKindsWhenLoadClosurePackReturnsEmpty() {
        ResourceId fnId = ResourceId.parse("p125:spec");
        IrPack pack = new McFunctionParser.PackSourceBuilder()
                .function("p125:spec", """
                        scoreboard players set #a dummy_obj 1
                        scoreboard players set #b crit_obj 2
                        """)
                .build();
        IrFunction specFn = pack.function(fnId);
        assertNotNull(specFn);

        LazyFunctionProvider emptyClosureProvider = new LazyFunctionProvider() {
            @Override public boolean functionExists(ResourceId id) { return fnId.equals(id); }
            @Override public int estimateOpCount(ResourceId id) { return 2; }
            @Override public List<ResourceId> resolveTagTargets(ResourceId tagId) { return List.of(); }
            @Override public Optional<IrPack> loadClosurePack(ResourceId id, boolean isMacro, Map<String, ObjectiveKind> objKinds) {
                return Optional.empty();
            }
            @Override public Map<String, ObjectiveKind> snapshotObjectiveKinds() {
                return Map.of(
                        IrPack.AUTHORITATIVE_SNAPSHOT_KEY, ObjectiveKind.CRITERION,
                        "dummy_obj", ObjectiveKind.DUMMY,
                        "crit_obj", ObjectiveKind.CRITERION
                );
            }
        };

        RuntimeConfig cfg = RuntimeConfig.builder(RuntimeAbiSpec.forMock()).tier1Threshold(1).build();
        try (TieredCallSiteRuntime<MockWorld, MockEntity> rt = new TieredCallSiteRuntime<>(
                cfg, emptyClosureProvider, (id, m, st, w, e, x, y, z, yaw, pitch, fl, a) -> {})) {
            HiddenClassLoader.LoadedClass loaded = rt.hotSwapTier2(fnId, specFn);
            assertNotNull(loaded);
            assertTrue(rt.hasAssumedDummyObjective("dummy_obj"),
                    "dummy_obj should be recognized as DUMMY from snapshotObjectiveKinds");
            assertFalse(rt.hasAssumedDummyObjective("crit_obj"),
                    "crit_obj MUST NOT be miscompiled as DUMMY when loadClosurePack returns empty");
        }
    }

    // ---- P1-26: tryExecuteMacroPrevalidated rejects schema change with same arity ----

    @Test
    void p1_26_tryExecuteMacroPrevalidatedRejectsSameAritySchemaChangeAfterReload() {
        ResourceId macroId = ResourceId.parse("p126:m");
        IrPack packV1 = new McFunctionParser.PackSourceBuilder()
                .function("p126:m", """
                        $scoreboard players set #out1 obj $(a)
                        $scoreboard players set #out2 obj $(b)
                        """)
                .build();
        IrPack packV2 = new McFunctionParser.PackSourceBuilder()
                .function("p126:m", """
                        $scoreboard players set #out2 obj $(b)
                        $scoreboard players set #out1 obj $(a)
                        """)
                .build();

        RuntimeConfig cfg = RuntimeConfig.builder(RuntimeAbiSpec.forMock()).tier1Threshold(1).build();
        try (TieredCallSiteRuntime<MockWorld, MockEntity> rt = new TieredCallSiteRuntime<>(
                cfg, LazyFunctionProvider.fromStaticPack(packV1),
                (id, m, st, w, e, x, y, z, yaw, pitch, fl, a) -> {})) {
            rt.compileNow(macroId, true);
            List<MacroParamSchema> schemaV1 = rt.compiledMacroParams(macroId);
            assertNotNull(schemaV1);
            assertEquals(2, schemaV1.size());
            long gen1 = rt.reloadGeneration();

            MockWorld w = new MockWorld();
            JitExecState st = rt.borrowState();
            st.remainingQuota = 1000;
            Object[] argsV1 = new Object[]{10, 20};
            assertEquals(ExecOutcome.EXECUTED_OK,
                    rt.tryExecuteMacroPrevalidated(macroId, st, w, null, 0, 64, 0, 0, 0, 0, argsV1, schemaV1, gen1));
            assertEquals(10, w.getScore("#out1", "obj"));
            assertEquals(20, w.getScore("#out2", "obj"));

            // Reload with swapped schema (same arity 2!) and recompile
            rt.reload(LazyFunctionProvider.fromStaticPack(packV2));
            rt.compileNow(macroId, true);
            List<MacroParamSchema> schemaV2 = rt.compiledMacroParams(macroId);
            assertNotNull(schemaV2);
            assertNotEquals(schemaV1, schemaV2);

            // Passing stale schemaV1 MUST return PRE_EXEC_FALLBACK, NEVER swap args!
            assertEquals(ExecOutcome.PRE_EXEC_FALLBACK,
                    rt.tryExecuteMacroPrevalidated(macroId, st, w, null, 0, 64, 0, 0, 0, 0, argsV1, schemaV1));
            assertEquals(ExecOutcome.PRE_EXEC_FALLBACK,
                    rt.tryExecuteCompiledSlot(rt.getCompiledSlot(macroId, true), st, w, null, 0, 64, 0, 0, 0, 0, argsV1, schemaV1));

            // Passing matching schemaV2 succeeds cleanly!
            Object[] argsV2 = new Object[]{200, 100};
            assertEquals(ExecOutcome.EXECUTED_OK,
                    rt.tryExecuteMacroPrevalidated(macroId, st, w, null, 0, 64, 0, 0, 0, 0, argsV2, schemaV2));
            assertEquals(100, w.getScore("#out1", "obj"));
            assertEquals(200, w.getScore("#out2", "obj"));
            rt.releaseState(st);
        }
    }

    // ---- P1-27: BoundedIdentityCache & BoundedReadCache spurious null & clearSeq/previous checks ----

    @Test
    void p1_27_boundedIdentityCacheNoSpuriousNullAndChecksPreviousAndClearSeq() throws Exception {
        BoundedIdentityCache<Object, String> cache = new BoundedIdentityCache<>(8);
        Object k = new Object();
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(3);
        try {
            Future<String> f = pool.submit(() -> cache.computeIfAbsent(k, key -> {
                entered.countDown();
                try { assertTrue(release.await(5, TimeUnit.SECONDS)); } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return "stale_val";
            }));
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            cache.clear();
            release.countDown();
            assertEquals("stale_val", f.get(5, TimeUnit.SECONDS));
            assertNull(cache.get(k), "BoundedIdentityCache.clear() MUST reject stale in-flight computeIfAbsent");

            // computeIfAbsent MUST check live previous entries instead of clobbering them
            BoundedIdentityCache<Object, String> prevCache = new BoundedIdentityCache<>(4);
            Object pk = new Object();
            CountDownLatch entered2 = new CountDownLatch(1);
            CountDownLatch release2 = new CountDownLatch(1);
            Future<String> f2 = pool.submit(() -> prevCache.computeIfAbsent(pk, key -> {
                entered2.countDown();
                try { assertTrue(release2.await(5, TimeUnit.SECONDS)); } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return "stale_computed";
            }));
            assertTrue(entered2.await(5, TimeUnit.SECONDS));
            prevCache.put(pk, "live_prev");
            prevCache.put(new Object(), "x1");
            prevCache.put(new Object(), "x2");
            release2.countDown();
            assertEquals("live_prev", f2.get(5, TimeUnit.SECONDS),
                    "BoundedIdentityCache.computeIfAbsent MUST preserve live previous entry");
            assertEquals("live_prev", prevCache.get(pk));

            // Concurrent get() during repeated put/getPromoting of a key in previous NEVER returns spurious null
            BoundedIdentityCache<Object, Integer> raceCache = new BoundedIdentityCache<>(8);
            Object hotKey = new Object();
            Object p1 = new Object(), p2 = new Object(), p3 = new Object();
            raceCache.put(hotKey, 1);
            AtomicBoolean stop = new AtomicBoolean(false);
            AtomicReference<Throwable> readerErr = new AtomicReference<>();
            Future<?> reader = pool.submit(() -> {
                while (!stop.get()) {
                    Integer v = raceCache.get(hotKey);
                    if (v == null) {
                        readerErr.compareAndSet(null, new AssertionError("Spurious null from BoundedIdentityCache.get()"));
                        return;
                    }
                }
            });
            for (int r = 0; r < 2000 && readerErr.get() == null; r++) {
                raceCache.put(p1, r);
                raceCache.put(p2, r);
                raceCache.put(p3, r);
                raceCache.put(new Object(), r);
                if ((r & 1) == 0) {
                    raceCache.getPromoting(hotKey);
                } else {
                    raceCache.put(hotKey, r + 2);
                }
            }
            stop.set(true);
            reader.get(10, TimeUnit.SECONDS);
            assertNull(readerErr.get());
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void p1_27_boundedReadCacheNoSpuriousNullDuringConcurrentPutFromPrevious() throws Exception {
        BoundedReadCache<String, Integer> cache = new BoundedReadCache<>(8);
        cache.put("hot", 1);
        ExecutorService pool = Executors.newSingleThreadExecutor();
        AtomicBoolean stop = new AtomicBoolean(false);
        AtomicReference<Throwable> readerErr = new AtomicReference<>();
        try {
            Future<?> reader = pool.submit(() -> {
                while (!stop.get()) {
                    Integer v = cache.get("hot");
                    if (v == null) {
                        readerErr.compareAndSet(null, new AssertionError("Spurious null from BoundedReadCache.get()"));
                        return;
                    }
                }
            });
            for (int r = 0; r < 2000 && readerErr.get() == null; r++) {
                cache.put("p1", r);
                cache.put("p2", r);
                cache.put("p3", r);
                cache.put("rot_" + r, r);
                cache.put("hot", r + 2);
            }
            stop.set(true);
            reader.get(10, TimeUnit.SECONDS);
            assertNull(readerErr.get());
        } finally {
            pool.shutdownNow();
        }
    }

    // ---- P1-28: MacroInlineCache megamorphic refuses repopulation ----

    @Test
    void p1_28_macroInlineCacheRefusesRepopulationAfterMegamorphicEviction() {
        MacroInlineCache ic = new MacroInlineCache();
        ic.put1("k0", "perm", "v0");
        assertEquals("v0", ic.lookup1("k0", "perm"));

        for (int i = 0; i < MacroInlineCache.MEGAMORPHIC_MISS_THRESHOLD; i++) {
            ic.recordMiss();
        }
        assertTrue(ic.isMegamorphic());
        assertNull(ic.lookup1("k0", "perm"), "Megamorphic eviction must clear existing entries");

        ic.put0("perm", "v0");
        ic.put1("k1", "perm", "v1");
        ic.put2("k1", "k2", "perm", "v2");
        ic.putTuple(new Object[]{"a", "b", "c"}, "perm", "v3");

        assertNull(ic.lookup0("perm"));
        assertNull(ic.lookup1("k1", "perm"));
        assertNull(ic.lookup2("k1", "k2", "perm"));
        assertNull(ic.lookupTuple(new Object[]{"a", "b", "c"}, "perm"));
    }

    // ---- P1-31: tagDispatch sums return values and preserves prior success across return fail ----

    @Test
    void p1_31_tagDispatchSumsReturnValuesAndDoesNotClobberPriorSuccess() {
        ResourceId callerId = ResourceId.parse("p131:caller");
        IrPack pack = new McFunctionParser.PackSourceBuilder()
                .function("p131:a", "return 3\n")
                .function("p131:b", "return 7\n")
                .function("p131:c", "return fail\n")
                .function("p131:caller", """
                        execute store result score #sum obj store success score #succ obj run function #p131:multi
                        """)
                .functionTag("p131:multi", "p131:a", "p131:b", "p131:c")
                .build();

        RuntimeConfig cfg = RuntimeConfig.builder(RuntimeAbiSpec.forMock())
                .tier1Threshold(1)
                .asyncCompileOpThreshold(1000)
                .build();

        try (TieredCallSiteRuntime<MockWorld, MockEntity> rt = new TieredCallSiteRuntime<>(
                cfg, LazyFunctionProvider.fromStaticPack(pack),
                (id, m, st, w, e, x, y, z, yaw, pitch, fl, a) -> {})) {
            rt.compileNow(ResourceId.parse("p131:a"));
            rt.compileNow(ResourceId.parse("p131:b"));
            rt.compileNow(ResourceId.parse("p131:c"));
            rt.compileNow(callerId);

            MockWorld w = new MockWorld();
            JitExecState st = rt.borrowState();
            st.remainingQuota = 1000;
            assertEquals(ExecOutcome.EXECUTED_OK, rt.tryExecute(callerId, st, w, null, 0, 64, 0, 0, 0, 0));
            rt.releaseState(st);

            assertEquals(10, w.getScore("#sum", "obj"), "Tag return values must sum (3 + 7 + 0 = 10)");
            assertEquals(1, w.getScore("#succ", "obj"), "Later return fail must NOT clobber prior success");
        }
    }
}
