package com.mcfjit.jit.codegen;

import com.mcfjit.ir.interp.MockEntity;
import com.mcfjit.ir.interp.MockWorld;
import com.mcfjit.ir.interp.VanillaReferenceInterpreter;
import com.mcfjit.ir.model.*;
import com.mcfjit.ir.parser.McFunctionParser;
import com.mcfjit.ir.parser.PredicateLowerer;
import com.mcfjit.ir.pass.IrPassPipeline;
import com.mcfjit.jit.abi.JitExecState;
import com.mcfjit.jit.abi.MockRuntimeOps;
import com.mcfjit.jit.abi.RuntimeAbiSpec;
import org.junit.jupiter.api.Test;

import java.lang.invoke.MethodHandle;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Targeted regression tests verifying all 8 P0 bugs and 6 P1 bugs in {@code :mcf-jit-codegen}.
 */
class CodexCodegenP0RegressionTest {

    // ---- P0 #1: Numeric coercions in McfBytecodeCompiler & PredicateBytecodeCompiler ----
    @Test
    void p0_01_numericCoercionsVerifyAndEvaluateAccuratelyInFunctionsAndPredicates() throws Throwable {
        // 1a. Return(FACING_POS_YAW) returns FLOAT coerced via F2I to INT
        // Arg kinds: (anchorFlag, targetX, targetY, targetZ) with origin (0, 64, 0) -> facing +X gives -90.0f -> -90
        Expr yawExpr = new Expr.Query(OpRegistry.FACING_POS_YAW, List.of(
                Expr.Const.ofInt(0),
                Expr.Const.ofDouble(10.0), Expr.Const.ofDouble(64.0), Expr.Const.ofDouble(0.0)));
        IrFunction retYawFn = new IrFunction(
                ResourceId.parse("t:ret_yaw"), FunctionKind.PLAIN, List.of(),
                Region.of(new IrOp.Return(yawExpr, false, false, 1)), ConstPool.EMPTY);

        // 1b. Compare Score(INT) > 3.5f (FLOAT) inside a function (must emit emitLoadAsInt + I2F, NOT FCONST_0!)
        StateLoc.Score scoreX = new StateLoc.Score(new ScoreSlot(new ScoreHolder.Named("#x"), "s", true));
        StateLoc.Score scoreOut = new StateLoc.Score(new ScoreSlot(new ScoreHolder.Named("#out"), "s", true));
        Expr cmpScoreFloat = new Expr.Binary(
                Expr.BinaryOp.GT,
                new Expr.Load(scoreX, ValueType.INT),
                Expr.Const.ofFloat(3.5f),
                ValueType.BOOL);
        IrFunction cmpFn = new IrFunction(
                ResourceId.parse("t:cmp_score_float"), FunctionKind.PLAIN, List.of(),
                Region.of(new IrOp.If(
                        cmpScoreFloat,
                        Region.of(new IrOp.WriteState(scoreOut, Expr.Const.ofInt(1), false, 1)),
                        Region.of(new IrOp.WriteState(scoreOut, Expr.Const.ofInt(0), false, 1)),
                        false, 1)),
                ConstPool.EMPTY);

        IrPack pack = IrPack.builder()
                .dummyObjective("s")
                .addFunction(retYawFn)
                .addFunction(cmpFn)
                .build();

        try (TieredJitEngine engine = new TieredJitEngine(pack, MockRuntimeOps.abiSpec(),
                IrPassPipeline.allEnabled(), true, McfBytecodeCompiler.DEFAULT_SPLIT_BUDGET_BYTES, 1, true)) {
            engine.compileNow(ResourceId.parse("t:ret_yaw"));
            engine.compileNow(ResourceId.parse("t:cmp_score_float"));

            MockWorld w = new MockWorld();
            MockEntity p = w.spawnEntity("minecraft:player", "P", 0, 64, 0);

            JitExecState stYaw = new JitExecState();
            engine.execute(ResourceId.parse("t:ret_yaw"), stYaw, w, p, 0, 64, 0, 0, 0);
            assertTrue(stYaw.hasReturned);
            assertEquals(-90, stYaw.returnValue, "Facing +X yaw (-90.0f) must coerce cleanly to -90");

            w.setScore("#x", "s", 5);
            engine.execute(ResourceId.parse("t:cmp_score_float"), new JitExecState(), w, p, 0, 64, 0, 0, 0);
            assertEquals(1, w.getScore("#out", "s"), "Score 5 > 3.5f MUST evaluate true (not false via FCONST_0!)");

            w.setScore("#x", "s", 2);
            engine.execute(ResourceId.parse("t:cmp_score_float"), new JitExecState(), w, p, 0, 64, 0, 0, 0);
            assertEquals(0, w.getScore("#out", "s"), "Score 2 > 3.5f MUST evaluate false");
        }

        // 1c. Standalone PredicateBytecodeCompiler: PRED_DAY_TIME(24000) (INT) > 3.5f (FLOAT)
        PredicateBytecodeCompiler predCompiler = new PredicateBytecodeCompiler(MockRuntimeOps.abiSpec());
        Expr predExpr = new Expr.Binary(
                Expr.BinaryOp.GT,
                new Expr.Query(OpRegistry.PRED_DAY_TIME, List.of(Expr.Const.ofInt(24000))),
                Expr.Const.ofFloat(3.5f),
                ValueType.BOOL);
        PredicateBytecodeCompiler.CompiledPredicateArtifact art = predCompiler.compile("t:day_gt_float", predExpr);
        HiddenClassLoader.verifyBytecode(art.bytecode());
        HiddenClassLoader.LoadedClass loaded = HiddenClassLoader.defineHidden(
                art.bytecode(), art.constPool(), art.entryMethodName(), predCompiler.predicateMethodType());
        MethodHandle mh = loaded.entryHandle();

        MockWorld pw = new MockWorld();
        MockEntity pe = pw.spawnEntity("minecraft:player", "P", 0, 64, 0);
        pw.setDayTime(10L);
        assertTrue((boolean) mh.invoke(new JitExecState(), pw, pe, 0.0, 64.0, 0.0));
        pw.setDayTime(2L);
        assertFalse((boolean) mh.invoke(new JitExecState(), pw, pe, 0.0, 64.0, 0.0));
    }

    // ---- P0 #2: Oversized split switches evaluate scrutinee once, preserve default/gaps, and dispatch exclusively ----
    @Test
    void p0_02_oversizedSplitSwitchPreservesDefaultGapsSingleEvalAndExclusiveDispatch() {
        StateLoc.Score kLoc = new StateLoc.Score(new ScoreSlot(new ScoreHolder.Named("#k"), "s", true));
        StateLoc.Score outLoc = new StateLoc.Score(new ScoreSlot(new ScoreHolder.Named("#out"), "s", true));
        StateLoc.Score preLoc = new StateLoc.Score(new ScoreSlot(new ScoreHolder.Named("#pre"), "s", true));

        // 81 cases on EVEN keys 0, 2, 4, ..., 160 (so odd keys like 3 are in-range gaps!)
        // Case 0 mutates #k to 100 (which is a valid case in a later bucket!) and sets #out = 10.
        List<IrOp.SwitchCase> cases = new ArrayList<>();
        for (int i = 0; i < 81; i++) {
            int key = i * 2;
            if (key == 0) {
                cases.add(new IrOp.SwitchCase(0, Region.of(
                        new IrOp.WriteState(kLoc, Expr.Const.ofInt(100), true, 1),
                        new IrOp.WriteState(outLoc, Expr.Const.ofInt(10), true, 2))));
            } else {
                cases.add(new IrOp.SwitchCase(key, Region.of(
                        new IrOp.WriteState(outLoc, Expr.Const.ofInt(key), true, i + 2))));
            }
        }
        IrOp.Switch bigSwitch = new IrOp.Switch(
                new Expr.Load(kLoc, ValueType.INT),
                cases,
                Region.of(new IrOp.WriteState(outLoc, Expr.Const.ofInt(-1), true, 200)),
                1);

        IrFunction soloSw = new IrFunction(ResourceId.parse("t:solo_sw"), FunctionKind.PLAIN, List.of(),
                Region.of(bigSwitch), ConstPool.EMPTY);
        IrFunction multiOpSw = new IrFunction(ResourceId.parse("t:multi_sw"), FunctionKind.PLAIN, List.of(),
                Region.of(
                        new IrOp.WriteState(preLoc, Expr.Const.ofInt(7), true, 1),
                        bigSwitch),
                ConstPool.EMPTY);

        IrPack pack = IrPack.builder()
                .dummyObjective("s")
                .addFunction(soloSw)
                .addFunction(multiOpSw)
                .build();

        // Force tiny splitBudgetBytes=400 so BOTH solo and multi-op switches split across multiple buckets!
        try (TieredJitEngine engine = new TieredJitEngine(pack, MockRuntimeOps.abiSpec(),
                IrPassPipeline.allEnabled(), true, 400, 1, true,
                TieredJitEngine.DEFAULT_ASYNC_COMPILE_OP_THRESHOLD, true)) {
            for (ResourceId fnId : List.of(ResourceId.parse("t:solo_sw"), ResourceId.parse("t:multi_sw"))) {
                engine.compileNow(fnId);
                assertTrue(engine.compiledArtifact(fnId).methodCount() >= 3,
                        "Oversized switch must split into multiple bucket methods for " + fnId);

                for (int testKey : new int[]{-1, 3, 0, 100, 160, 999}) {
                    MockWorld refW = new MockWorld();
                    MockEntity refP = refW.spawnEntity("minecraft:player", "P", 0, 64, 0);
                    refW.setScore("#k", "s", testKey);
                    VanillaReferenceInterpreter.ExecResult refRes = new VanillaReferenceInterpreter(pack).execute(
                            fnId, refW, refP, 0, 64, 0, 0, 0, VanillaReferenceInterpreter.ExecConfig.VANILLA_DEFAULT);

                    MockWorld jitW = new MockWorld();
                    MockEntity jitP = jitW.spawnEntity("minecraft:player", "P", 0, 64, 0);
                    jitW.setScore("#k", "s", testKey);
                    JitExecState st = new JitExecState();
                    st.reset(65536, 65536, true);
                    engine.execute(fnId, st, jitW, jitP, 0, 64, 0, 0, 0);

                    refW.assertEquivalentTo(jitW);
                    assertEquals(refRes.commandsExecuted(), 65536 - st.remainingQuota,
                            "Switch quota must be charged ONCE for key=" + testKey + " in " + fnId);
                    if (testKey == 0) {
                        assertEquals(10, jitW.getScore("#out", "s"),
                                "Case 0 mutating #k=100 MUST NOT fall through into bucket containing case 100!");
                    } else if (testKey == -1 || testKey == 3 || testKey == 999) {
                        assertEquals(-1, jitW.getScore("#out", "s"),
                                "Out-of-range and gap keys MUST execute defaultBody!");
                    }
                }
            }
        }
    }

    // ---- P0 #3: Local defined inside nested If stays live across split boundaries ----
    @Test
    void p0_03_nestedIfLocalDefinitionNeverZeroedAcrossSplitBoundary() {
        StateLoc.Local loc1 = new StateLoc.Local(1, ValueType.INT);
        StateLoc.Score outLoc = new StateLoc.Score(new ScoreSlot(new ScoreHolder.Named("#out"), "s", true));
        List<IrOp> ops = new ArrayList<>();
        ops.add(new IrOp.If(Expr.TRUE,
                Region.of(new IrOp.WriteState(loc1, Expr.Const.ofInt(42), false, 1)),
                Region.EMPTY, false, 1));
        for (int i = 0; i < 170; i++) {
            ops.add(new IrOp.WriteState(
                    new StateLoc.Score(new ScoreSlot(new ScoreHolder.Named("#s" + i), "s", true)),
                    Expr.Const.ofInt(i), true, i + 2));
        }
        ops.add(new IrOp.WriteState(outLoc, new Expr.Load(loc1, ValueType.INT), true, 200));

        IrPack pack = IrPack.builder()
                .dummyObjective("s")
                .addFunction(new IrFunction(ResourceId.parse("t:nested_loc"), FunctionKind.PLAIN, List.of(),
                        new Region(ops), ConstPool.EMPTY))
                .build();

        try (TieredJitEngine engine = new TieredJitEngine(pack, MockRuntimeOps.abiSpec(),
                IrPassPipeline.none(), false, 800, 1, true)) {
            ResourceId fnId = ResourceId.parse("t:nested_loc");
            engine.compileNow(fnId);
            MockWorld w = new MockWorld();
            MockEntity p = w.spawnEntity("minecraft:player", "P", 0, 64, 0);
            engine.execute(fnId, new JitExecState(), w, p, 0, 64, 0, 0, 0);
            assertEquals(42, w.getScore("#out", "s"),
                    "Local(1) defined inside If MUST NOT be zeroed by splitting!");
        }
    }

    // ---- P0 #4: Conditional Ctx write inside If invalidates symbolic replay ----
    @Test
    void p0_04_conditionalCtxWriteInsideIfNotOverwrittenByStaleReplayAcrossSplit() {
        StateLoc.Score outLoc = new StateLoc.Score(new ScoreSlot(new ScoreHolder.Named("#out"), "s", true));
        List<IrOp> ops = new ArrayList<>();
        ops.add(new IrOp.WriteState(StateLoc.CTX_X, Expr.Const.ofDouble(10.0), false, 1));
        ops.add(new IrOp.If(Expr.TRUE,
                Region.of(new IrOp.WriteState(StateLoc.CTX_X, Expr.Const.ofDouble(20.0), false, 2)),
                Region.EMPTY, false, 2));
        for (int i = 0; i < 170; i++) {
            ops.add(new IrOp.WriteState(
                    new StateLoc.Score(new ScoreSlot(new ScoreHolder.Named("#s" + i), "s", true)),
                    Expr.Const.ofInt(i), true, i + 3));
        }
        ops.add(new IrOp.WriteState(outLoc,
                new Expr.Unary(Expr.UnaryOp.TO_INT, new Expr.Load(StateLoc.CTX_X, ValueType.DOUBLE), ValueType.INT),
                true, 200));

        IrPack pack = IrPack.builder()
                .dummyObjective("s")
                .addFunction(new IrFunction(ResourceId.parse("t:cond_ctx"), FunctionKind.PLAIN, List.of(),
                        new Region(ops), ConstPool.EMPTY))
                .build();

        try (TieredJitEngine engine = new TieredJitEngine(pack, MockRuntimeOps.abiSpec(),
                IrPassPipeline.none(), false, 800, 1, true)) {
            ResourceId fnId = ResourceId.parse("t:cond_ctx");
            engine.compileNow(fnId);
            MockWorld w = new MockWorld();
            MockEntity p = w.spawnEntity("minecraft:player", "P", 0, 64, 0);
            engine.execute(fnId, new JitExecState(), w, p, 0, 64, 0, 0, 0);
            assertEquals(20, w.getScore("#out", "s"),
                    "Ctx.X written inside If MUST produce 20, not stale pre-branch replay 10!");
        }
    }

    // ---- P0 #5: CaptureResult binds store sink executor at entry ----
    @Test
    void p0_05_captureResultBindsStoreExecutorAtEntryBeforeAsFork() {
        IrPack pack = new McFunctionParser.PackSourceBuilder()
                .dummyObjective("s")
                .function("t:store_as", """
                        execute store result score @s s as @e[tag=target] run scoreboard players set @s s 2
                        """)
                .build();
        ResourceId fnId = ResourceId.parse("t:store_as");

        MockWorld refW = new MockWorld();
        MockEntity refAlice = refW.spawnEntity("minecraft:player", "Alice", 0, 64, 0);
        MockEntity refTarget = refW.spawnEntity("minecraft:armor_stand", "Target", 1, 64, 0, "target");
        new VanillaReferenceInterpreter(pack).execute(fnId, refW, refAlice, 0, 64, 0, 0, 0,
                VanillaReferenceInterpreter.ExecConfig.VANILLA_DEFAULT);

        MockWorld jitW = new MockWorld();
        MockEntity jitAlice = jitW.spawnEntity("minecraft:player", "Alice", 0, 64, 0);
        MockEntity jitTarget = jitW.spawnEntity("minecraft:armor_stand", "Target", 1, 64, 0, "target");

        try (TieredJitEngine engine = new TieredJitEngine(pack, MockRuntimeOps.abiSpec(),
                IrPassPipeline.allEnabled(), true, McfBytecodeCompiler.DEFAULT_SPLIT_BUDGET_BYTES, 1, true)) {
            engine.compileNow(fnId);
            engine.execute(fnId, new JitExecState(), jitW, jitAlice, 0, 64, 0, 0, 0);
        }

        assertEquals(2, refW.getScore(refAlice.name(), "s"));
        assertEquals(2, refW.getScore(refTarget.name(), "s"));
        assertEquals(2, jitW.getScore(jitAlice.name(), "s"),
                "CaptureResult must write to OUTER entry executor Alice, not inner forked entity!");
        assertEquals(2, jitW.getScore(jitTarget.name(), "s"));
        refW.assertEquivalentTo(jitW);
    }

    // ---- P0 #6: tagDispatch propagates explicit returns to execute store & return run ----
    @Test
    void p0_06_tagDispatchPreservesExplicitReturnsForStoreAndReturnRun() {
        IrPack pack = new McFunctionParser.PackSourceBuilder()
                .dummyObjective("s")
                .function("demo:f1", "return 7\n")
                .function("demo:f2", "return 8\n")
                .function("demo:f3", "scoreboard players set #side s 1\n")
                .functionTag("demo:t", "demo:f1", "demo:f2")
                .functionTag("demo:t_partial", "demo:f1", "demo:f3")
                .function("demo:store_t", "execute store result score #out s run function #demo:t\n")
                .function("demo:ret_t", "return run function #demo:t\n")
                .function("demo:store_partial", "execute store result score #out s run function #demo:t_partial\n")
                .build();

        // Disable TagDevirtualizePass so execution MUST go through TieredJitEngine.tagDispatch!
        IrPassPipeline.Options noDevirt = new IrPassPipeline.Options(
                false, true, true, true, true, true, true, true, true, true);
        try (TieredJitEngine engine = new TieredJitEngine(pack, MockRuntimeOps.abiSpec(),
                new IrPassPipeline(noDevirt), true, McfBytecodeCompiler.DEFAULT_SPLIT_BUDGET_BYTES, 1, true)) {
            for (String name : List.of("demo:store_t", "demo:ret_t", "demo:store_partial")) {
                engine.compileNow(ResourceId.parse(name));
            }

            MockWorld w1 = new MockWorld();
            MockEntity p1 = w1.spawnEntity("minecraft:player", "P", 0, 64, 0);
            engine.execute(ResourceId.parse("demo:store_t"), new JitExecState(), w1, p1, 0, 64, 0, 0, 0);
            assertEquals(15, w1.getScore("#out", "s"), "execute store result on #demo:t must sum 7 + 8 = 15 (P1-31 Accumulator)");

            MockWorld w2 = new MockWorld();
            MockEntity p2 = w2.spawnEntity("minecraft:player", "P", 0, 64, 0);
            JitExecState st2 = new JitExecState();
            engine.execute(ResourceId.parse("demo:ret_t"), st2, w2, p2, 0, 64, 0, 0, 0);
            assertTrue(st2.hasReturned);
            assertTrue(st2.returnSuccess);
            assertEquals(7, st2.returnValue,
                    "MC 1.20.3+ FunctionCommand.queueFunctionsAsReturn: return run on #demo:t short-circuits on first member returning 7");

            MockWorld w3 = new MockWorld();
            MockEntity p3 = w3.spawnEntity("minecraft:player", "P", 0, 64, 0);
            engine.execute(ResourceId.parse("demo:store_partial"), new JitExecState(), w3, p3, 0, 64, 0, 0, 0);
            assertEquals(7, w3.getScore("#out", "s"), "f1 return 7 must survive non-returning f3");
            assertEquals(1, w3.getScore("#side", "s"), "f3 must still execute after f1 returns");
        }
    }

    // ---- P0 #7: Non-propagating Loop return jumps to afterLoop, NOT method exit ----
    @Test
    void p0_07_nonPropagatingLoopReturnContinuesCurrentAndSubsequentChunks() {
        StateLoc.Score iLoc = new StateLoc.Score(new ScoreSlot(new ScoreHolder.Named("#i"), "s", true));
        StateLoc.Score nearLoc = new StateLoc.Score(new ScoreSlot(new ScoreHolder.Named("#near"), "s", true));
        StateLoc.Score farLoc = new StateLoc.Score(new ScoreSlot(new ScoreHolder.Named("#far"), "s", true));

        // Loop(propagateReturn=false): iter 0 decrements #i (2->1) and continues; iter 1 sees #i==1 and runs `return 99`
        // Suppressed return MUST exit ONLY the loop (NOT the whole function!), running #near, 170 writes, and #far!
        IrOp.Loop nonPropLoop = new IrOp.Loop(
                Region.of(
                        new IrOp.If(
                                new Expr.Binary(Expr.BinaryOp.EQ, new Expr.Load(iLoc, ValueType.INT), Expr.Const.ofInt(1), ValueType.BOOL),
                                Region.of(new IrOp.Return(Expr.Const.ofInt(99), false, false, 2)),
                                Region.EMPTY, false, 2),
                        new IrOp.WriteState(iLoc,
                                new Expr.Binary(Expr.BinaryOp.SUB, new Expr.Load(iLoc, ValueType.INT), Expr.Const.ofInt(1), ValueType.INT),
                                true, 3),
                        new IrOp.LoopControl(IrOp.ControlKind.CONTINUE, false, 4)),
                1, false, 1);

        List<IrOp> ops = new ArrayList<>();
        ops.add(new IrOp.WriteState(iLoc, Expr.Const.ofInt(2), true, 1));
        ops.add(nonPropLoop);
        ops.add(new IrOp.WriteState(nearLoc, Expr.Const.ofInt(42), true, 5));
        for (int k = 0; k < 170; k++) {
            ops.add(new IrOp.WriteState(
                    new StateLoc.Score(new ScoreSlot(new ScoreHolder.Named("#pad" + k), "s", true)),
                    Expr.Const.ofInt(k), true, k + 10));
        }
        ops.add(new IrOp.WriteState(farLoc, Expr.Const.ofInt(42), true, 200));

        IrPack pack = IrPack.builder()
                .dummyObjective("s")
                .addFunction(new IrFunction(ResourceId.parse("t:nonprop"), FunctionKind.PLAIN, List.of(),
                        new Region(ops), ConstPool.EMPTY))
                .build();

        try (TieredJitEngine engine = new TieredJitEngine(pack, MockRuntimeOps.abiSpec(),
                IrPassPipeline.none(), false, 900, 1, true)) {
            ResourceId fnId = ResourceId.parse("t:nonprop");
            engine.compileNow(fnId);
            assertTrue(engine.compiledArtifact(fnId).methodCount() >= 2,
                    "Test function should span multiple split chunks");

            MockWorld w = new MockWorld();
            MockEntity p = w.spawnEntity("minecraft:player", "P", 0, 64, 0);
            JitExecState st = new JitExecState();
            engine.execute(fnId, st, w, p, 0, 64, 0, 0, 0);

            assertFalse(st.hasReturned, "Suppressed non-propagating loop return must leave hasReturned=false");
            assertEquals(42, w.getScore("#near", "s"), "Instructions right after Loop in same chunk MUST execute!");
            assertEquals(42, w.getScore("#far", "s"), "Instructions in subsequent split chunks MUST execute!");
        }
    }

    // ---- P0 #8: Sync Tier-1 compile racing with hotSwapTier2 never downgrades Tier-2 ----
    @Test
    void p0_08_syncCompileNowNeverOverwritesTier2Specialization() {
        ResourceId fnId = ResourceId.parse("t:race_t2");
        IrPack pack = new McFunctionParser.PackSourceBuilder()
                .dummyObjective("s")
                .function("t:race_t2", "scoreboard players set #out s 1\n")
                .build();
        IrFunction specialized = new McFunctionParser.PackSourceBuilder()
                .dummyObjective("s")
                .function("t:race_t2", "scoreboard players set #out s 222\n")
                .build()
                .function(fnId);

        try (TieredJitEngine engine = new TieredJitEngine(pack, MockRuntimeOps.abiSpec(),
                IrPassPipeline.allEnabled(), true, McfBytecodeCompiler.DEFAULT_SPLIT_BUDGET_BYTES, 1, true)) {
            // Right before compileNow acquires installLock, install Tier-2 specialization!
            engine.setSyncCompileTestHook(() -> {
                engine.setSyncCompileTestHook(null);
                engine.hotSwapTier2(fnId, specialized);
            });

            engine.compileNow(fnId);
            assertEquals(TieredJitEngine.Tier.TIER_2_SPECIALIZED, engine.tierOf(fnId),
                    "Sync Tier-1 installation MUST NOT overwrite TIER_2_SPECIALIZED!");

            MockWorld w = new MockWorld();
            MockEntity p = w.spawnEntity("minecraft:player", "P", 0, 64, 0);
            engine.execute(fnId, new JitExecState(), w, p, 0, 64, 0, 0, 0);
            assertEquals(222, w.getScore("#out", "s"), "Callsite MUST still run Tier-2 specialized code!");
        }
    }

    // ---- P1 #9: Stale pre-reload async submission never wedges post-reload slot in TIER_1_COMPILING ----
    @Test
    void p1_09_stalePreReloadAsyncSubmissionNeverWedgesPostReloadSlot() throws InterruptedException {
        ResourceId fnId = ResourceId.parse("t:async_race");
        StringBuilder body1 = new StringBuilder();
        StringBuilder body2 = new StringBuilder();
        for (int i = 0; i < 220; i++) {
            body1.append("scoreboard players set #a").append(i).append(" s 1\n");
            body2.append("scoreboard players set #a").append(i).append(" s 2\n");
        }
        IrPack pack1 = new McFunctionParser.PackSourceBuilder().dummyObjective("s").function("t:async_race", body1.toString()).build();
        IrPack pack2 = new McFunctionParser.PackSourceBuilder().dummyObjective("s").function("t:async_race", body2.toString()).build();

        try (TieredJitEngine engine = new TieredJitEngine(pack1, MockRuntimeOps.abiSpec(),
                IrPassPipeline.allEnabled(), true, McfBytecodeCompiler.DEFAULT_SPLIT_BUDGET_BYTES, 2, true, 100)) {
            MockWorld w = new MockWorld();
            MockEntity p = w.spawnEntity("minecraft:player", "P", 0, 64, 0);

            // Call 1 in gen-1 (< threshold=2): stays Tier-0
            engine.execute(fnId, new JitExecState(), w, p, 0, 64, 0, 0, 0);
            assertEquals(TieredJitEngine.Tier.TIER_0_INTERPRETED, engine.tierOf(fnId));

            // Call 2 in gen-1 hits threshold=2 and enters submitAsyncCompile(gen-1);
            // right before submitAsyncCompile acquires installLock, reload to gen-2!
            engine.setBeforeAsyncSubmitTestHook(() -> {
                engine.setBeforeAsyncSubmitTestHook(null);
                engine.reload(pack2);
            });
            engine.execute(fnId, new JitExecState(), w, p, 0, 64, 0, 0, 0);

            assertEquals(TieredJitEngine.Tier.TIER_0_INTERPRETED, engine.tierOf(fnId),
                    "Stale pre-reload async submission MUST NOT wedge gen-2 slot into TIER_1_COMPILING!");
            assertEquals(0, engine.pendingAsyncCompiles());

            // Next execution in gen-2 reaches threshold=2, cleanly submits async compile and reaches TIER_1_COMPILED!
            engine.execute(fnId, new JitExecState(), w, p, 0, 64, 0, 0, 0);
            assertTrue(engine.awaitPendingCompilations(10_000));
            assertEquals(TieredJitEngine.Tier.TIER_1_COMPILED, engine.tierOf(fnId));
            assertEquals(2, w.getScore("#a0", "s"));
        }
    }

    // ---- P1 #10: Reload during sync compilation retries on active generation and never runs gen-1 ----
    @Test
    void p1_10_reloadDuringSyncCompileNeverExecutesObsoleteGen1Handle() {
        ResourceId fnId = ResourceId.parse("t:sync_reload");
        IrPack pack1 = new McFunctionParser.PackSourceBuilder()
                .dummyObjective("s")
                .function("t:sync_reload", "scoreboard players set #ver s 1\n")
                .build();
        IrPack pack2 = new McFunctionParser.PackSourceBuilder()
                .dummyObjective("s")
                .function("t:sync_reload", "scoreboard players set #ver s 2\n")
                .build();

        try (TieredJitEngine engine = new TieredJitEngine(pack1, MockRuntimeOps.abiSpec(),
                IrPassPipeline.allEnabled(), true, McfBytecodeCompiler.DEFAULT_SPLIT_BUDGET_BYTES, 1, true)) {
            engine.setSyncCompileTestHook(() -> {
                engine.setSyncCompileTestHook(null);
                engine.reload(pack2);
            });

            MockWorld w = new MockWorld();
            MockEntity p = w.spawnEntity("minecraft:player", "P", 0, 64, 0);
            engine.execute(fnId, new JitExecState(), w, p, 0, 64, 0, 0, 0);

            assertEquals(2, w.getScore("#ver", "s"),
                    "Trampoline MUST retry against gen-2 and NEVER invoke obsolete gen-1 handle!");
            assertEquals(TieredJitEngine.Tier.TIER_1_COMPILED, engine.tierOf(fnId));
        }
    }

    // ---- P1 #11: Standalone PredicateBytecodeCompiler preserves observable RNG on [rng, false] / any_of([rng, true]) ----
    @Test
    void p1_11_standalonePredicatePreservesImpureRngOnConstantShortCircuit() throws Throwable {
        PredicateBytecodeCompiler predCompiler = new PredicateBytecodeCompiler(MockRuntimeOps.abiSpec());
        Expr andFalse = PredicateLowerer.lowerInline(
                "[{\"condition\":\"minecraft:random_chance\",\"chance\":0.5},{\"condition\":\"minecraft:value_check\",\"value\":1,\"range\":0}]").expr();
        Expr orTrue = PredicateLowerer.lowerInline(
                "{\"condition\":\"minecraft:any_of\",\"terms\":[{\"condition\":\"minecraft:random_chance\",\"chance\":0.5},{\"condition\":\"minecraft:value_check\",\"value\":1,\"range\":1}]}").expr();

        MockWorld w = new MockWorld();
        MockEntity p = w.spawnEntity("minecraft:player", "P", 0, 64, 0);
        w.setRngSeed(42L);

        PredicateBytecodeCompiler.CompiledPredicateArtifact art1 = predCompiler.compile("t:and_false", andFalse);
        HiddenClassLoader.verifyBytecode(art1.bytecode());
        MethodHandle mh1 = HiddenClassLoader.defineHidden(
                art1.bytecode(), art1.constPool(), art1.entryMethodName(), predCompiler.predicateMethodType()).entryHandle();
        assertFalse((boolean) mh1.invoke(new JitExecState(), w, p, 0.0, 64.0, 0.0));
        assertEquals(1L, w.rngCallCount(), "all_of([random_chance, false]) MUST still call RNG once");

        w.setRngSeed(42L);
        PredicateBytecodeCompiler.CompiledPredicateArtifact art2 = predCompiler.compile("t:or_true", orTrue);
        HiddenClassLoader.verifyBytecode(art2.bytecode());
        MethodHandle mh2 = HiddenClassLoader.defineHidden(
                art2.bytecode(), art2.constPool(), art2.entryMethodName(), predCompiler.predicateMethodType()).entryHandle();
        assertTrue((boolean) mh2.invoke(new JitExecState(), w, p, 0.0, 64.0, 0.0));
        assertEquals(1L, w.rngCallCount(), "any_of([random_chance, true]) MUST still call RNG once");
    }

    // ---- P1 #12: Tier-0 execution debits consumed entity forks back into JitExecState.remainingForks ----
    @Test
    void p1_12_tier0ExecutionDebitsConsumedForksIntoSharedJitExecState() {
        IrPack pack = new McFunctionParser.PackSourceBuilder()
                .dummyObjective("s")
                .function("t:callee", "execute as @e[tag=target] run scoreboard players add #count s 1\n")
                .function("t:caller", """
                        function t:callee
                        function t:callee
                        """)
                .build();

        // Keep t:callee interpreted (tier1Threshold=100), explicitly compile ONLY t:caller
        try (TieredJitEngine engine = new TieredJitEngine(pack, MockRuntimeOps.abiSpec(),
                IrPassPipeline.allEnabled(), true, McfBytecodeCompiler.DEFAULT_SPLIT_BUDGET_BYTES, 100, true)) {
            engine.compileNow(ResourceId.parse("t:caller"));
            assertEquals(TieredJitEngine.Tier.TIER_0_INTERPRETED, engine.tierOf(ResourceId.parse("t:callee")));

            MockWorld w = new MockWorld();
            MockEntity player = w.spawnEntity("minecraft:player", "P", 0, 64, 0);
            w.spawnEntity("minecraft:armor_stand", "T", 0, 64, 0, "target");

            JitExecState st = new JitExecState();
            st.reset(65536, 1, false);
            engine.execute(ResourceId.parse("t:caller"), st, w, player, 0, 64, 0, 0, 0);

            assertEquals(1, w.getScore("#count", "s"),
                    "Second Tier-0 callee call must observe exhausted remainingForks=0");
            assertEquals(0, st.remainingForks, "Tier-0 consumed forks MUST be debited from JitExecState.remainingForks");
        }
    }

    // ---- P1 #13: Reload retires obsolete plain/macro/tag slot map entries ----
    @Test
    void p1_13_reloadRetiresObsoleteSlotAndTagEntriesWhilePreservingRetainedInvokers() throws Throwable {
        IrPack p0 = new McFunctionParser.PackSourceBuilder()
                .dummyObjective("s")
                .function("t:fn_0", "scoreboard players set #x s 0\n")
                .function("t:mac_0", "$scoreboard players set #x s $(v)\n")
                .functionTag("t:tag_0", "t:fn_0")
                .build();

        try (TieredJitEngine engine = new TieredJitEngine(p0, MockRuntimeOps.abiSpec(),
                IrPassPipeline.allEnabled(), true, McfBytecodeCompiler.DEFAULT_SPLIT_BUDGET_BYTES, 1, true)) {
            MethodHandle retainedOldInvoker = engine.dynamicInvoker(ResourceId.parse("t:fn_0"));
            engine.resolveMacroCallSite(ResourceId.parse("t:mac_0"));
            engine.resolveTagCallSite(ResourceId.parse("t:tag_0"));

            for (int gen = 1; gen <= 30; gen++) {
                IrPack next = new McFunctionParser.PackSourceBuilder()
                        .dummyObjective("s")
                        .function("t:fn_" + gen, "scoreboard players set #x s " + gen + "\n")
                        .function("t:mac_" + gen, "$scoreboard players set #x s $(v)\n")
                        .functionTag("t:tag_" + gen, "t:fn_" + gen)
                        .build();
                engine.reload(next);
                engine.resolveDirectCallSite(ResourceId.parse("t:fn_" + gen));
                engine.resolveMacroCallSite(ResourceId.parse("t:mac_" + gen));
                engine.resolveTagCallSite(ResourceId.parse("t:tag_" + gen));

                assertEquals(1, engine.plainSlotCount(), "Obsolete plainSlots MUST be retired on reload");
                assertEquals(1, engine.macroSlotCount(), "Obsolete macroSlots MUST be retired on reload");
                assertEquals(1, engine.tagCallSiteCount(), "Obsolete tagCallSites MUST be retired on reload");
            }

            // Calling the externally retained gen-0 invoker must be a clean no-op without re-leaking into plainSlots!
            MockWorld w = new MockWorld();
            MockEntity p = w.spawnEntity("minecraft:player", "P", 0, 64, 0);
            retainedOldInvoker.invoke(new JitExecState(), w, p, 0.0, 64.0, 0.0, 0.0f, 0.0f, 0);
            assertEquals(1, engine.plainSlotCount(), "Invoking retired invoker must NOT re-insert leaked slot");
        }
    }

    // ---- P1 #14: Oversized 2,000-line tail-recursive function AND explicit 2,000-op IrOp.Loop ----
    @Test
    void p1_14_oversizedTailRecursiveAndExplicit2000OpLoopCompileWithoutMethodTooLarge() {
        // 14a. 2,000-line tail-recursive function parsed & optimized with default allEnabled pipeline
        StringBuilder src = new StringBuilder();
        for (int i = 0; i < 2000; i++) {
            src.append("scoreboard players set #k").append(i).append(" s ").append(i).append('\n');
        }
        src.append("scoreboard players remove #n s 1\n");
        src.append("execute if score #n s matches 1.. run function t:mega_rec\n");

        IrPack parsedPack = new McFunctionParser.PackSourceBuilder()
                .dummyObjective("s")
                .function("t:mega_rec", src.toString())
                .build();
        ResourceId recId = ResourceId.parse("t:mega_rec");

        try (TieredJitEngine engine = new TieredJitEngine(parsedPack, MockRuntimeOps.abiSpec(),
                IrPassPipeline.allEnabled(), true, McfBytecodeCompiler.DEFAULT_SPLIT_BUDGET_BYTES, 1, true)) {
            assertDoesNotThrow(() -> engine.compileNow(recId),
                    "2,000-line tail-recursive function MUST compile cleanly without MethodTooLargeException");

            MockWorld refW = new MockWorld();
            refW.setScore("#n", "s", 3);
            MockEntity refP = refW.spawnEntity("minecraft:player", "P", 0, 64, 0);
            new VanillaReferenceInterpreter(parsedPack).execute(recId, refW, refP, 0, 64, 0, 0, 0,
                    VanillaReferenceInterpreter.ExecConfig.VANILLA_DEFAULT);

            MockWorld jitW = new MockWorld();
            jitW.setScore("#n", "s", 3);
            MockEntity jitP = jitW.spawnEntity("minecraft:player", "P", 0, 64, 0);
            engine.execute(recId, new JitExecState(), jitW, jitP, 0, 64, 0, 0, 0);
            refW.assertEquivalentTo(jitW);
            assertEquals(0, jitW.getScore("#n", "s"));
            assertEquals(1999, jitW.getScore("#k1999", "s"));
        }

        // 14b. Explicitly constructed single IrOp.Loop with 2,000 body ops (directly tests compileSplitLoop!)
        StateLoc.Score nLoc = new StateLoc.Score(new ScoreSlot(new ScoreHolder.Named("#n"), "s", true));
        StateLoc.Score sumLoc = new StateLoc.Score(new ScoreSlot(new ScoreHolder.Named("#sum"), "s", true));
        List<IrOp> loopOps = new ArrayList<>(2005);
        for (int i = 0; i < 2000; i++) {
            loopOps.add(new IrOp.WriteState(
                    new StateLoc.Score(new ScoreSlot(new ScoreHolder.Named("#w" + i), "s", true)),
                    Expr.Const.ofInt(i), true, i + 1));
        }
        loopOps.add(new IrOp.WriteState(sumLoc,
                new Expr.Binary(Expr.BinaryOp.ADD, new Expr.Load(sumLoc, ValueType.INT), Expr.Const.ofInt(1), ValueType.INT),
                true, 2001));
        loopOps.add(new IrOp.WriteState(nLoc,
                new Expr.Binary(Expr.BinaryOp.SUB, new Expr.Load(nLoc, ValueType.INT), Expr.Const.ofInt(1), ValueType.INT),
                true, 2002));
        loopOps.add(new IrOp.If(
                new Expr.Binary(Expr.BinaryOp.GT, new Expr.Load(nLoc, ValueType.INT), Expr.Const.ofInt(0), ValueType.BOOL),
                Region.of(new IrOp.LoopControl(IrOp.ControlKind.CONTINUE, false, 2003)),
                Region.EMPTY, false, 2003));

        IrOp.Loop giantLoop = new IrOp.Loop(new Region(loopOps), 1, true, 1);
        ResourceId loopId = ResourceId.parse("t:giant_loop");
        IrPack loopPack = IrPack.builder()
                .dummyObjective("s")
                .addFunction(new IrFunction(loopId, FunctionKind.PLAIN, List.of(), Region.of(giantLoop), ConstPool.EMPTY))
                .build();

        try (TieredJitEngine engine = new TieredJitEngine(loopPack, MockRuntimeOps.abiSpec(),
                IrPassPipeline.none(), false, McfBytecodeCompiler.DEFAULT_SPLIT_BUDGET_BYTES, 1, true)) {
            assertDoesNotThrow(() -> engine.compileNow(loopId),
                    "2,000-op IrOp.Loop MUST split cleanly without MethodTooLargeException");
            assertTrue(engine.compiledArtifact(loopId).methodCount() >= 3,
                    "2,000-op IrOp.Loop must split into multiple chunk helper methods");

            MockWorld jitW = new MockWorld();
            jitW.setScore("#n", "s", 3);
            jitW.setScore("#sum", "s", 0);
            MockEntity jitP = jitW.spawnEntity("minecraft:player", "P", 0, 64, 0);
            engine.execute(loopId, new JitExecState(), jitW, jitP, 0, 64, 0, 0, 0);
            assertEquals(3, jitW.getScore("#sum", "s"));
            assertEquals(0, jitW.getScore("#n", "s"));
            assertEquals(1999, jitW.getScore("#w1999", "s"));
        }
    }
}
