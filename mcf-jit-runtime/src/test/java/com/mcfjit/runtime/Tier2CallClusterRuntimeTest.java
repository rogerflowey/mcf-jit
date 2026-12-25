package com.mcfjit.runtime;

import com.mcfjit.ir.analysis.EffectSummary;
import com.mcfjit.ir.interp.MockEntity;
import com.mcfjit.ir.interp.MockWorld;
import com.mcfjit.ir.model.*;
import com.mcfjit.ir.parser.McFunctionParser;
import com.mcfjit.ir.pass.IrPassPipeline;
import com.mcfjit.jit.abi.JitExecState;
import com.mcfjit.jit.abi.MockRuntimeOps;
import org.junit.jupiter.api.Test;

import java.lang.ref.WeakReference;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies Tier-2 Call-Cluster lifecycle in {@link TieredCallSiteRuntime}:
 * <ul>
 *   <li>Automatic profile-guided async upgrade at {@code tier2ClusterThreshold}</li>
 *   <li>Safe Fault Demote: faulting in-cluster leaf demotes root to Tier-1 WITHOUT blacklisting root,
 *       and next tick isolates &amp; blacklists ONLY the faulting leaf!</li>
 *   <li>External INDY callee faults do NOT demote healthy clusters</li>
 *   <li>Union {@code assumedDummyObjectives} invalidation across all cluster members</li>
 *   <li>{@code /reload} clean reset &amp; HiddenClass unloadability</li>
 *   <li>{@code strictQuota = true} disables Tier-2 clustering</li>
 * </ul>
 */
class Tier2CallClusterRuntimeTest {

    private static RuntimeConfig nonInlineConfig(int tier1Threshold, boolean strictQuota) {
        return RuntimeConfig.builder(MockRuntimeOps.abiSpec())
                .tier1Threshold(tier1Threshold)
                .asyncCompileOpThreshold(1000)
                .strictQuota(strictQuota)
                .verifyIrOnCompile(true)
                .verifyBytecodeOnCompile(true)
                .pipeline(new IrPassPipeline(IrPassPipeline.Options.structuralOnly().withFunctionInline(false)))
                .build();
    }

    @Test
    void profileGuidedAsyncUpgradePromotesHotRootToTier2ClusterAndExecutesAccurately() throws Throwable {
        IrPack pack = new McFunctionParser.PackSourceBuilder()
                .dummyObjective("s")
                .function("t2c:leaf", "scoreboard players add #v s 3\n")
                .function("t2c:mid", "function t2c:leaf\nscoreboard players add #v s 2\n")
                .function("t2c:root", "function t2c:mid\nscoreboard players add #v s 1\n")
                .build();

        ResourceId rootId = ResourceId.parse("t2c:root");
        ResourceId midId = ResourceId.parse("t2c:mid");
        ResourceId leafId = ResourceId.parse("t2c:leaf");
        Tier0FallbackInvoker<MockWorld, MockEntity> tier0 =
                (fnId, isMacro, st, w, e, x, y, z, yaw, pitch, fl, args) -> {
                    if (fnId.equals(rootId)) {
                        w.setScore("#v", "s", w.getScore("#v", "s") + 6);
                    } else if (fnId.equals(midId)) {
                        w.setScore("#v", "s", w.getScore("#v", "s") + 5);
                    } else if (fnId.equals(leafId)) {
                        w.setScore("#v", "s", w.getScore("#v", "s") + 3);
                    }
                };

        try (TieredCallSiteRuntime<MockWorld, MockEntity> rt = new TieredCallSiteRuntime<>(
                nonInlineConfig(2, false),
                LazyFunctionProvider.fromStaticPack(pack),
                tier0,
                CompilationListener.NOOP,
                6)) {
            assertEquals(6, rt.tier2ClusterThreshold());
            MockWorld world = new MockWorld();
            MockEntity player = world.spawnEntity("minecraft:player", "P", 0, 64, 0);

            for (int tick = 1; tick <= 8; tick++) {
                JitExecState st = rt.borrowState();
                st.remainingQuota = 10_000;
                ExecOutcome out = rt.executeOrFallback(rootId, st, world, player, 0, 64, 0, 0f, 0f, 0);
                rt.releaseState(st);
                if (tick == 1) {
                    assertEquals(ExecOutcome.PRE_EXEC_FALLBACK, out);
                } else {
                    assertEquals(ExecOutcome.EXECUTED_OK, out);
                }
                if (tick == 6) {
                    assertTrue(rt.awaitPendingCompilations(5_000L));
                }
            }

            assertEquals(TieredCallSiteRuntime.Tier.TIER_2_SPECIALIZED, rt.tierOf(rootId, false),
                    "Hot root must upgrade to TIER_2_SPECIALIZED Call-Cluster at threshold=6");
            assertTrue(rt.isClusterSlot(rootId));
            assertEquals(1, rt.tier2ClusterCompiledCount());
            assertTrue(rt.loadedClass(rootId, false).hiddenClass().getName().contains("GenCluster$"));
            assertEquals(8 * 6, world.getScore("#v", "s"), "All 8 ticks must accumulate exact score 48");
        }
    }

    @Test
    void faultInsideClusterDemotesRootToTier1WithoutBlacklistingAndNextTickIsolatesFaultingLeaf() throws Throwable {
        ResourceId rootId = ResourceId.parse("t2f:root");
        ResourceId midId = ResourceId.parse("t2f:mid");
        ResourceId leafId = ResourceId.parse("t2f:leaf");

        AtomicBoolean shouldThrow = new AtomicBoolean(false);
        AtomicInteger leafRuns = new AtomicInteger();
        java.util.function.BiConsumer<JitExecState, MockWorld> conditionalFaultAction = (st, w) -> {
            leafRuns.incrementAndGet();
            if (shouldThrow.get()) {
                throw new IllegalStateException("injected_leaf_fault");
            }
            w.setScore("#leaf_ok", "s", w.getScore("#leaf_ok", "s") + 1);
        };

        // Non-barrier VANILLA_ACTION_CMD so leaf IS eligible for clustering!
        IrFunction leafFn = new IrFunction(leafId, FunctionKind.PLAIN, List.of(),
                Region.of(new IrOp.Intrinsic(OpRegistry.VANILLA_ACTION_CMD,
                        List.of(Expr.Const.ofObj(conditionalFaultAction), Expr.FALSE,
                                Expr.Const.ofObj(EffectSummary.AUDIO_VISUAL_ONLY)),
                        -1, 1)),
                ConstPool.EMPTY);
        IrFunction midFn = new IrFunction(midId, FunctionKind.PLAIN, List.of(),
                Region.of(
                        new IrOp.WriteState(new StateLoc.Score(ScoreSlot.dummyNamed("#mid", "s")), Expr.ONE_INT, true, 1),
                        new IrOp.Call(new Callee.Direct(leafId), List.of(), 0, 2)
                ),
                ConstPool.EMPTY);
        IrFunction rootFn = new IrFunction(rootId, FunctionKind.PLAIN, List.of(),
                Region.of(
                        new IrOp.WriteState(new StateLoc.Score(ScoreSlot.dummyNamed("#root", "s")), Expr.ONE_INT, true, 1),
                        new IrOp.Call(new Callee.Direct(midId), List.of(), 0, 2)
                ),
                ConstPool.EMPTY);

        IrPack pack = IrPack.builder()
                .dummyObjective("s")
                .addFunction(rootFn)
                .addFunction(midFn)
                .addFunction(leafFn)
                .build();

        AtomicInteger tier0LeafFallbacks = new AtomicInteger();
        Tier0FallbackInvoker<MockWorld, MockEntity> tier0 =
                (fnId, isMacro, st, w, e, x, y, z, yaw, pitch, fl, args) -> {
                    if (fnId.equals(leafId)) {
                        tier0LeafFallbacks.incrementAndGet();
                        w.setScore("#leaf_tier0", "s", w.getScore("#leaf_tier0", "s") + 1);
                    }
                };

        try (TieredCallSiteRuntime<MockWorld, MockEntity> rt = new TieredCallSiteRuntime<>(
                nonInlineConfig(1, false),
                LazyFunctionProvider.fromStaticPack(pack),
                tier0,
                CompilationListener.NOOP,
                4)) {
            // Compile Tier-1 for all 3 first, then upgrade root to Tier-2 Call-Cluster
            rt.compileNow(leafId);
            rt.compileNow(midId);
            rt.compileNow(rootId);
            assertNotNull(rt.compileClusterNow(rootId));
            assertTrue(rt.isClusterSlot(rootId));
            assertEquals(TieredCallSiteRuntime.Tier.TIER_2_SPECIALIZED, rt.tierOf(rootId, false));

            MockWorld world = new MockWorld();
            MockEntity player = world.spawnEntity("minecraft:player", "P", 0, 64, 0);

            // Healthy tick inside cluster
            JitExecState st1 = rt.borrowState();
            st1.remainingQuota = 10_000;
            assertEquals(ExecOutcome.EXECUTED_OK, rt.tryExecute(rootId, st1, world, player, 0, 64, 0, 0f, 0f, 0));
            rt.releaseState(st1);
            assertEquals(1, world.getScore("#leaf_ok", "s"));

            // Inject fault on tick 2 -> MUST safely demote cluster to Tier-1 WITHOUT blacklisting root!
            shouldThrow.set(true);
            JitExecState st2 = rt.borrowState();
            st2.remainingQuota = 10_000;
            assertEquals(ExecOutcome.MID_EXEC_FAILED, rt.tryExecute(rootId, st2, world, player, 0, 64, 0, 0f, 0f, 0),
                    "Cluster fault must return MID_EXEC_FAILED (no double execution)");
            rt.releaseState(st2);

            assertEquals(1, rt.tier2ClusterDemoteCount());
            assertFalse(rt.isClusterSlot(rootId), "Faulting cluster must be demoted");
            assertEquals(TieredCallSiteRuntime.Tier.TIER_1_COMPILED, rt.tierOf(rootId, false),
                    "Root MUST be restored to TIER_1_COMPILED (NEVER blacklisted!)");
            assertNull(rt.compileClusterNow(rootId),
                    "Blocked root must not re-cluster in the same generation");

            // Tick 3: runs per-function Tier-1 -> isolates & blacklists ONLY leafId!
            JitExecState st3 = rt.borrowState();
            st3.remainingQuota = 10_000;
            assertEquals(ExecOutcome.MID_EXEC_FAILED, rt.tryExecute(rootId, st3, world, player, 0, 64, 0, 0f, 0f, 0));
            rt.releaseState(st3);

            assertEquals(TieredCallSiteRuntime.Tier.TIER_1_COMPILED, rt.tierOf(rootId, false),
                    "Root remains healthy TIER_1_COMPILED");
            assertEquals(TieredCallSiteRuntime.Tier.TIER_1_COMPILED, rt.tierOf(midId, false),
                    "Middle caller remains healthy TIER_1_COMPILED");
            assertEquals(TieredCallSiteRuntime.Tier.FAILED_FALLBACK, rt.tierOf(leafId, false),
                    "ONLY the faulting leaf must be blacklisted!");

            // Tick 4: root & mid stay JIT-compiled while leaf routes cleanly to Tier-0 fallback!
            JitExecState st4 = rt.borrowState();
            st4.remainingQuota = 10_000;
            assertEquals(ExecOutcome.EXECUTED_OK, rt.tryExecute(rootId, st4, world, player, 0, 64, 0, 0f, 0f, 0));
            rt.releaseState(st4);
            assertEquals(1, tier0LeafFallbacks.get());
            assertEquals(1, world.getScore("#leaf_tier0", "s"));
        }
    }

    @Test
    void externalOpaqueCalleeFaultDoesNotDemoteHealthyCluster() throws Throwable {
        ResourceId rootId = ResourceId.parse("t2e:root");
        ResourceId midId = ResourceId.parse("t2e:mid");
        ResourceId extOpaqueId = ResourceId.parse("t2e:ext_opaque");

        java.util.function.BiConsumer<JitExecState, MockWorld> throwingOpaque = (st, w) -> {
            throw new IllegalStateException("ext_opaque_boom");
        };

        IrFunction extFn = new IrFunction(extOpaqueId, FunctionKind.PLAIN, List.of(),
                Region.of(new IrOp.Intrinsic(OpRegistry.VANILLA_ACTION_CMD,
                        List.of(Expr.Const.ofObj(throwingOpaque), Expr.FALSE,
                                Expr.Const.ofObj(EffectSummary.OPAQUE_BARRIER)),
                        -1, 1)),
                ConstPool.EMPTY);
        IrFunction midFn = new IrFunction(midId, FunctionKind.PLAIN, List.of(),
                Region.of(new IrOp.Call(new Callee.Direct(extOpaqueId), List.of(), 0, 1)),
                ConstPool.EMPTY);
        IrFunction rootFn = new IrFunction(rootId, FunctionKind.PLAIN, List.of(),
                Region.of(new IrOp.Call(new Callee.Direct(midId), List.of(), 0, 1)),
                ConstPool.EMPTY);

        IrPack pack = IrPack.builder().addFunction(rootFn).addFunction(midFn).addFunction(extFn).build();

        try (TieredCallSiteRuntime<MockWorld, MockEntity> rt = new TieredCallSiteRuntime<>(
                nonInlineConfig(1, false),
                LazyFunctionProvider.fromStaticPack(pack),
                (fnId, isMacro, st, w, e, x, y, z, yaw, pitch, fl, args) -> {})) {
            rt.compileNow(extOpaqueId);
            rt.compileNow(rootId);
            assertNotNull(rt.compileClusterNow(rootId));
            assertTrue(rt.isClusterSlot(rootId));

            MockWorld world = new MockWorld();
            MockEntity player = world.spawnEntity("minecraft:player", "P", 0, 64, 0);
            JitExecState st = rt.borrowState();
            st.remainingQuota = 10_000;
            assertEquals(ExecOutcome.MID_EXEC_FAILED, rt.tryExecute(rootId, st, world, player, 0, 64, 0, 0f, 0f, 0));
            rt.releaseState(st);

            assertEquals(TieredCallSiteRuntime.Tier.FAILED_FALLBACK, rt.tierOf(extOpaqueId, false),
                    "External opaque callee must be isolated & blacklisted directly");
            assertEquals(0, rt.tier2ClusterDemoteCount(),
                    "External INDY callee fault must NOT demote the healthy cluster!");
            assertTrue(rt.isClusterSlot(rootId));
            assertEquals(TieredCallSiteRuntime.Tier.TIER_2_SPECIALIZED, rt.tierOf(rootId, false));
        }
    }

    @Test
    void objectiveInvalidationCoversUnionOfAllClusterMembersAndReloadUnloadsCluster() throws Throwable {
        IrPack pack = new McFunctionParser.PackSourceBuilder()
                .dummyObjective("root_obj")
                .dummyObjective("leaf_obj")
                .function("t2o:leaf", "scoreboard players add #l leaf_obj 7\n")
                .function("t2o:root", """
                        scoreboard players add #r root_obj 1
                        function t2o:leaf
                        """)
                .build();
        ResourceId rootId = ResourceId.parse("t2o:root");

        try (TieredCallSiteRuntime<MockWorld, MockEntity> rt = new TieredCallSiteRuntime<>(
                nonInlineConfig(1, false),
                LazyFunctionProvider.fromStaticPack(pack),
                (fnId, isMacro, st, w, e, x, y, z, yaw, pitch, fl, args) -> {})) {
            rt.compileNow(rootId);
            assertNotNull(rt.compileClusterNow(rootId));
            assertTrue(rt.isClusterSlot(rootId));

            // Unrelated objective change MUST NOT invalidate cluster
            assertEquals(0, rt.invalidateObjectiveAssumption("unrelated_obj", "test"));
            assertTrue(rt.isClusterSlot(rootId));

            // Changing leaf_obj (used ONLY by leaf, NOT root!) MUST invalidate the cluster!
            assertEquals(1, rt.invalidateObjectiveAssumption("leaf_obj", "recreated_as_criterion"));
            assertFalse(rt.isClusterSlot(rootId));
            assertEquals(TieredCallSiteRuntime.Tier.TIER_0_FALLBACK, rt.tierOf(rootId, false));

            // Re-cluster and verify /reload cleanly drops references for GC unloading
            rt.compileNow(rootId);
            var loaded = rt.compileClusterNow(rootId);
            assertNotNull(loaded);
            WeakReference<Class<?>> clsRef = new WeakReference<>(loaded.hiddenClass());
            loaded = null;

            rt.reload(LazyFunctionProvider.fromStaticPack(pack));
            assertFalse(rt.isClusterSlot(rootId));
            assertEquals(TieredCallSiteRuntime.Tier.TIER_0_FALLBACK, rt.tierOf(rootId, false));

            for (int i = 0; i < 6 && clsRef.get() != null; i++) {
                System.gc();
                Thread.sleep(20);
            }
            assertNull(clsRef.get(), "Non-STRONG cluster HiddenClass must unload cleanly after /reload");
        }
    }

    @Test
    void strictQuotaDisablesTier2Clustering() {
        IrPack pack = new McFunctionParser.PackSourceBuilder()
                .dummyObjective("s")
                .function("t2s:leaf", "scoreboard players add #x s 1\n")
                .function("t2s:root", "function t2s:leaf\n")
                .build();
        ResourceId rootId = ResourceId.parse("t2s:root");

        try (TieredCallSiteRuntime<MockWorld, MockEntity> rt = new TieredCallSiteRuntime<>(
                nonInlineConfig(1, true),
                LazyFunctionProvider.fromStaticPack(pack),
                (fnId, isMacro, st, w, e, x, y, z, yaw, pitch, fl, args) -> {})) {
            rt.compileNow(rootId);
            assertNull(rt.compileClusterNow(rootId), "strictQuota=true must disable Tier-2 clustering");
            assertFalse(rt.requestAsyncClusterCompile(rootId));
            assertFalse(rt.isClusterSlot(rootId));
        }
    }

    @Test
    void clusterMemberWithTruncatedRootClosureLoadsMemberCenteredPackForMacroSchema() {
        ResourceId rootId = ResourceId.parse("t2m:root");
        ResourceId midId = ResourceId.parse("t2m:mid");
        ResourceId macroId = ResourceId.parse("t2m:check_macro");

        // Callee declares (b, a) in REVERSE order from call-site boundArgNames (a, b)!
        IrFunction macroFn = new IrFunction(
                macroId,
                FunctionKind.STRUCTURED_MACRO,
                List.of(
                        new MacroParamSchema("b", MacroParamSchema.MacroParamType.INT),
                        new MacroParamSchema("a", MacroParamSchema.MacroParamType.INT)
                ),
                Region.of(
                        new IrOp.WriteState(new StateLoc.Score(ScoreSlot.dummyNamed("#got_b", "s")),
                                new Expr.MacroArg("b", ValueType.INT), false, 1),
                        new IrOp.WriteState(new StateLoc.Score(ScoreSlot.dummyNamed("#got_a", "s")),
                                new Expr.MacroArg("a", ValueType.INT), false, 2)
                ),
                ConstPool.EMPTY);
        IrFunction midFn = new IrFunction(
                midId,
                FunctionKind.PLAIN,
                List.of(),
                Region.of(new IrOp.Call(
                        new Callee.ParamMacro(macroId, List.of("a", "b"), null, null, null, null),
                        List.of(Expr.Const.ofInt(11), Expr.Const.ofInt(22)), 0, 1)),
                ConstPool.EMPTY);
        IrFunction rootFn = new IrFunction(
                rootId,
                FunctionKind.PLAIN,
                List.of(),
                Region.of(new IrOp.Call(new Callee.Direct(midId), List.of(), 0, 1)),
                ConstPool.EMPTY);

        // Simulate CLOSURE_MAX_FNS truncation: root's closure contains [root, mid] ONLY (missing macroFn!),
        // while mid's centered closure contains [mid, macroFn].
        IrPack truncatedRootPack = IrPack.builder().dummyObjective("s").addFunction(rootFn).addFunction(midFn).build();
        IrPack midCenteredPack = IrPack.builder().dummyObjective("s").addFunction(midFn).addFunction(macroFn).build();
        IrPack macroPack = IrPack.builder().dummyObjective("s").addFunction(macroFn).build();

        LazyFunctionProvider provider = new LazyFunctionProvider() {
            @Override
            public boolean functionExists(ResourceId id) {
                return id.equals(rootId) || id.equals(midId) || id.equals(macroId);
            }

            @Override
            public int estimateOpCount(ResourceId id) {
                return functionExists(id) ? 4 : -1;
            }

            @Override
            public java.util.Optional<IrPack> loadClosurePack(
                    ResourceId id, boolean isMacro, java.util.Map<String, ObjectiveKind> objKinds
            ) {
                if (id.equals(rootId)) return java.util.Optional.of(truncatedRootPack);
                if (id.equals(midId)) return java.util.Optional.of(midCenteredPack);
                if (id.equals(macroId)) return java.util.Optional.of(macroPack);
                return java.util.Optional.empty();
            }

            @Override
            public List<ResourceId> resolveTagTargets(ResourceId tagId) {
                return List.of();
            }

            @Override
            public java.util.Map<String, ObjectiveKind> snapshotObjectiveKinds() {
                return java.util.Map.of("s", ObjectiveKind.DUMMY);
            }
        };

        List<Object[]> observedArgs = new java.util.ArrayList<>();
        try (TieredCallSiteRuntime<MockWorld, MockEntity> rt = new TieredCallSiteRuntime<>(
                nonInlineConfig(1, false),
                provider,
                (fnId, isMacro, st, w, e, x, y, z, yaw, pitch, fl, args) -> {
                    if (fnId.equals(macroId) && args != null) {
                        observedArgs.add(args.clone());
                    }
                })) {
            rt.compileNow(macroId, true);
            rt.compileNow(rootId, false);
            assertNotNull(rt.compileClusterNow(rootId));
            assertTrue(rt.isClusterSlot(rootId));

            MockWorld world = new MockWorld();
            MockEntity player = world.spawnEntity("minecraft:player", "P", 0, 64, 0);
            JitExecState st = rt.borrowState();
            st.remainingQuota = 10_000;
            assertEquals(ExecOutcome.EXECUTED_OK, rt.tryExecute(rootId, st, world, player, 0, 64, 0, 0f, 0f, 0));
            rt.releaseState(st);

            assertEquals(22, world.getScore("#got_b", "s"),
                    "Cluster member must bind callee param 'b' (22) via member-centered pack, NOT call-site order!");
            assertEquals(11, world.getScore("#got_a", "s"),
                    "Cluster member must bind callee param 'a' (11) via member-centered pack, NOT call-site order!");
            assertTrue(observedArgs.isEmpty(), "Macro must execute directly in JIT without fallback!");
        }
    }

    @Test
    void nonRootHotHubBehindOpaqueBarrierAutoClustersAndArmsMonomorphicPlainCallSlot() throws Throwable {
        ResourceId rootId = ResourceId.parse("hub:root");
        ResourceId bridgeId = ResourceId.parse("hub:opaque_bridge");
        ResourceId hubId = ResourceId.parse("hub:equip_hub");
        ResourceId subAId = ResourceId.parse("hub:sub_a");
        ResourceId subBId = ResourceId.parse("hub:sub_b");

        // opaque_bridge contains an opaque barrier, so root's cluster stops BEFORE opaque_bridge,
        // leaving hub:equip_hub as an external non-root hub called every tick via PlainCallSlot!
        IrFunction subBFn = new IrFunction(subBId, FunctionKind.PLAIN, List.of(),
                Region.of(new IrOp.WriteState(new StateLoc.Score(ScoreSlot.dummyNamed("#v", "s")),
                        new Expr.Binary(Expr.BinaryOp.ADD,
                                new Expr.Load(new StateLoc.Score(ScoreSlot.dummyNamed("#v", "s")), ValueType.INT),
                                Expr.Const.ofInt(5), ValueType.INT),
                        false, 1)),
                ConstPool.EMPTY);
        IrFunction subAFn = new IrFunction(subAId, FunctionKind.PLAIN, List.of(),
                Region.of(
                        new IrOp.WriteState(new StateLoc.Score(ScoreSlot.dummyNamed("#v", "s")),
                                new Expr.Binary(Expr.BinaryOp.ADD,
                                        new Expr.Load(new StateLoc.Score(ScoreSlot.dummyNamed("#v", "s")), ValueType.INT),
                                        Expr.Const.ofInt(3), ValueType.INT),
                                false, 1),
                        new IrOp.Call(new Callee.Direct(subBId), List.of(), 0, 2)
                ),
                ConstPool.EMPTY);
        IrFunction hubFn = new IrFunction(hubId, FunctionKind.PLAIN, List.of(),
                Region.of(
                        new IrOp.WriteState(new StateLoc.Score(ScoreSlot.dummyNamed("#v", "s")),
                                new Expr.Binary(Expr.BinaryOp.ADD,
                                        new Expr.Load(new StateLoc.Score(ScoreSlot.dummyNamed("#v", "s")), ValueType.INT),
                                        Expr.Const.ofInt(2), ValueType.INT),
                                false, 1),
                        new IrOp.Call(new Callee.Direct(subAId), List.of(), 0, 2)
                ),
                ConstPool.EMPTY);
        IrFunction bridgeFn = new IrFunction(bridgeId, FunctionKind.PLAIN, List.of(),
                Region.of(
                        new IrOp.Intrinsic(OpRegistry.VANILLA_ACTION_CMD,
                                List.of(Expr.Const.ofObj((java.util.function.BiConsumer<JitExecState, MockWorld>) (st, w) -> {}),
                                        Expr.FALSE, Expr.Const.ofObj(EffectSummary.OPAQUE_BARRIER)),
                                -1, 1),
                        new IrOp.Call(new Callee.Direct(hubId), List.of(), 0, 2)
                ),
                ConstPool.EMPTY);
        IrFunction rootFn = new IrFunction(rootId, FunctionKind.PLAIN, List.of(),
                Region.of(new IrOp.Call(new Callee.Direct(bridgeId), List.of(), 0, 1)),
                ConstPool.EMPTY);

        IrPack pack = IrPack.builder()
                .dummyObjective("s")
                .addFunction(rootFn)
                .addFunction(bridgeFn)
                .addFunction(hubFn)
                .addFunction(subAFn)
                .addFunction(subBFn)
                .build();

        try (TieredCallSiteRuntime<MockWorld, MockEntity> rt = new TieredCallSiteRuntime<>(
                nonInlineConfig(1, false),
                LazyFunctionProvider.fromStaticPack(pack),
                (fnId, isMacro, st, w, e, x, y, z, yaw, pitch, fl, args) -> {},
                CompilationListener.NOOP,
                6)) {
            MockWorld world = new MockWorld();
            MockEntity player = world.spawnEntity("minecraft:player", "P", 0, 64, 0);

            // Run 10 ticks via root: hub:equip_hub is NEVER called as a top-level entry, ONLY via compiled bridgeFn!
            for (int tick = 1; tick <= 10; tick++) {
                JitExecState st = rt.borrowState();
                st.remainingQuota = 10_000;
                assertEquals(ExecOutcome.EXECUTED_OK, rt.tryExecute(rootId, st, world, player, 0, 64, 0, 0f, 0f, 0));
                rt.releaseState(st);
                if (tick == 6 || tick == 7) {
                    assertTrue(rt.awaitPendingCompilations(5_000L));
                }
            }
            assertTrue(rt.awaitPendingCompilations(5_000L));

            assertTrue(rt.isClusterSlot(hubId),
                    "Non-root hot hub called via PlainCallSlot MUST accumulate invocations and auto-promote to Tier-2 Call-Cluster!");
            assertEquals(TieredCallSiteRuntime.Tier.TIER_2_SPECIALIZED, rt.tierOf(hubId, false));
            var hubSlot = rt.resolvePlainCallSlot(hubId);
            assertNotNull(hubSlot.activeEntry, "Promoted hub PlainCallSlot MUST have non-null activeEntry");
            assertTrue(hubSlot.activeEntry.getClass().getName().contains("GenCluster$"),
                    "Hub PlainCallSlot.activeEntry MUST point directly to the Tier-2 Call-Cluster instance!");
            assertEquals(10 * 10, world.getScore("#v", "s"), "All 10 ticks must accumulate exact score 100");

            // setEnabled(false) must immediately clear PlainCallSlot.activeEntry, and setEnabled(true) restores it!
            rt.setEnabled(false);
            assertNull(hubSlot.activeEntry, "setEnabled(false) MUST clear PlainCallSlot.activeEntry");
            rt.setEnabled(true);
            assertNotNull(hubSlot.activeEntry, "setEnabled(true) MUST restore PlainCallSlot.activeEntry");
            assertTrue(hubSlot.activeEntry.getClass().getName().contains("GenCluster$"));

            // /reload clears activeEntry and unloads the cluster HiddenClass cleanly
            WeakReference<Class<?>> hubClusterRef = new WeakReference<>(hubSlot.activeEntry.getClass());
            rt.reload(LazyFunctionProvider.fromStaticPack(pack));
            assertNull(hubSlot.activeEntry, "/reload MUST clear PlainCallSlot.activeEntry");
            for (int i = 0; i < 8 && hubClusterRef.get() != null; i++) {
                System.gc();
                Thread.sleep(20);
            }
            assertNull(hubClusterRef.get(), "Retired non-root hub cluster HiddenClass MUST unload on GC after /reload");
        }
    }

    @Test
    void coldBranchPruningExcludesNeverExecutedBranchFromClusterAndDummyObjectiveAssumptions() throws Throwable {
        IrPack pack = new McFunctionParser.PackSourceBuilder()
                .dummyObjective("hot_obj")
                .dummyObjective("dead_obj")
                .function("cbp:hot_leaf", "scoreboard players add #h hot_obj 1\n")
                .function("cbp:dead_leaf", "scoreboard players add #d dead_obj 1\n")
                .function("cbp:root", """
                        function cbp:hot_leaf
                        execute if score #never hot_obj matches 999 run function cbp:dead_leaf
                        """)
                .build();

        ResourceId rootId = ResourceId.parse("cbp:root");
        try (TieredCallSiteRuntime<MockWorld, MockEntity> rt = new TieredCallSiteRuntime<>(
                nonInlineConfig(1, false),
                LazyFunctionProvider.fromStaticPack(pack),
                (fnId, isMacro, st, w, e, x, y, z, yaw, pitch, fl, args) -> {},
                CompilationListener.NOOP,
                16)) {
            MockWorld world = new MockWorld();
            MockEntity player = world.spawnEntity("minecraft:player", "P", 0, 64, 0);

            for (int tick = 1; tick <= 17; tick++) {
                JitExecState st = rt.borrowState();
                st.remainingQuota = 10_000;
                assertEquals(ExecOutcome.EXECUTED_OK, rt.tryExecute(rootId, st, world, player, 0, 64, 0, 0f, 0f, 0));
                rt.releaseState(st);
                if (tick == 16) {
                    assertTrue(rt.awaitPendingCompilations(5_000L));
                }
            }
            assertTrue(rt.awaitPendingCompilations(5_000L));
            assertTrue(rt.isClusterSlot(rootId));
            assertEquals(17, world.getScore("#h", "hot_obj"));
            assertEquals(0, world.getScore("#d", "dead_obj"));

            // Dead branch was pruned at rootInvocations >= 16 -> changing dead_obj MUST NOT invalidate root's cluster!
            assertEquals(0, rt.invalidateObjectiveAssumption("dead_obj", "recreated"),
                    "Pruned cold dead branch must NOT poison cluster's assumedDummyObjectives");
            assertTrue(rt.isClusterSlot(rootId));

            // Changing hot_obj MUST invalidate root's cluster!
            assertTrue(rt.invalidateObjectiveAssumption("hot_obj", "recreated") >= 1);
            assertFalse(rt.isClusterSlot(rootId));
        }
    }

    @Test
    void macroCallSiteWithoutSwitchPointWrapperResetsCleanlyOnDisableObjectiveDeoptAndReload() throws Throwable {
        IrPack packV1 = new McFunctionParser.PackSourceBuilder()
                .dummyObjective("m")
                .function("mcsp:mfn", "$scoreboard players add #v m $(x)\n")
                .function("mcsp:caller", "function mcsp:mfn {x:5}\n")
                .build();
        IrPack packV2 = new McFunctionParser.PackSourceBuilder()
                .dummyObjective("m")
                .function("mcsp:mfn", "$scoreboard players add #v m 100\n")
                .function("mcsp:caller", "function mcsp:mfn {x:5}\n")
                .build();

        ResourceId macroId = ResourceId.parse("mcsp:mfn");
        ResourceId callerId = ResourceId.parse("mcsp:caller");
        AtomicInteger tier0Hits = new AtomicInteger();

        try (TieredCallSiteRuntime<MockWorld, MockEntity> rt = new TieredCallSiteRuntime<>(
                nonInlineConfig(1, false),
                LazyFunctionProvider.fromStaticPack(packV1),
                (fnId, isMacro, st, w, e, x, y, z, yaw, pitch, fl, args) -> {
                    if (fnId.equals(macroId)) tier0Hits.incrementAndGet();
                })) {
            rt.compileNow(macroId, true);
            rt.compileNow(callerId, false);
            MockWorld w = new MockWorld();
            MockEntity p = w.spawnEntity("minecraft:player", "P", 0, 64, 0);

            JitExecState st = rt.borrowState();
            assertEquals(ExecOutcome.EXECUTED_OK, rt.tryExecute(callerId, st, w, p, 0, 64, 0, 0f, 0f, 0));
            assertEquals(5, w.getScore("#v", "m"));
            assertEquals(0, tier0Hits.get());

            // Disable -> macro callsite resets immediately to trampoline (Tier-0 fallback) even via dynamicInvoker!
            rt.setEnabled(false);
            rt.dynamicInvoker(macroId, true).invoke(st, w, p, 0.0, 64.0, 0.0, 0f, 0f, 0, new Object[]{5});
            assertEquals(1, tier0Hits.get(), "Disabled macro callsite MUST hit Tier-0 trampoline immediately");
            assertEquals(5, w.getScore("#v", "m"));

            // Re-enable -> restores compiled macro callsite cleanly!
            rt.setEnabled(true);
            assertEquals(ExecOutcome.EXECUTED_OK, rt.tryExecute(callerId, st, w, p, 0, 64, 0, 0f, 0f, 0));
            assertEquals(10, w.getScore("#v", "m"));
            assertEquals(1, tier0Hits.get());

            // /reload to packV2 -> resets macro callsite & executes v2 (+100) cleanly!
            rt.reload(LazyFunctionProvider.fromStaticPack(packV2));
            assertEquals(ExecOutcome.EXECUTED_OK, rt.tryExecute(callerId, st, w, p, 0, 64, 0, 0f, 0f, 0));
            assertEquals(110, w.getScore("#v", "m"));
            rt.releaseState(st);
        }
    }
}
