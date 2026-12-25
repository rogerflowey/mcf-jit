package com.mcfjit.jit.codegen;

import com.mcfjit.ir.analysis.ContextLivenessAnalysis;
import com.mcfjit.ir.analysis.EffectAnalyzer;
import com.mcfjit.ir.interp.MockEntity;
import com.mcfjit.ir.interp.MockWorld;
import com.mcfjit.ir.interp.VanillaReferenceInterpreter;
import com.mcfjit.ir.lower.LoweredFunction;
import com.mcfjit.ir.lower.SemanticToCfgLowerer;
import com.mcfjit.ir.model.*;
import com.mcfjit.ir.parser.McFunctionParser;
import com.mcfjit.ir.pass.IrPassPipeline;
import com.mcfjit.jit.abi.JitExecState;
import com.mcfjit.jit.abi.MockRuntimeOps;
import com.mcfjit.jit.abi.RuntimeAbiSpec;
import org.junit.jupiter.api.Test;

import java.lang.invoke.MutableCallSite;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;

/**
 * End-to-end JIT codegen & runtime regression tests for P0-02, P0-04, P0-05, P0-06,
 * P0-08, P0-12, P0-13, and P1-17..P1-20.
 */
final class CompilerCodegenP0P1RegressionTest {

    // ---- P0-02: Local coordinate ^left sign in JIT + Interpreter ----

    @Test
    void p0_02_localLeftCoordinateMovesEastWhenFacingSouthInJit() {
        McFunctionParser parser = new McFunctionParser();
        IrFunction fn = parser.parseFunction(
                ResourceId.of("cg", "tp_left"),
                "tp @s ^2 ^0 ^0",
                Map.of());
        IrPack pack = IrPack.builder().addFunction(fn).build();
        try (TieredJitEngine engine = new TieredJitEngine(pack, MockRuntimeOps.abiSpec(),
                IrPassPipeline.allEnabled(), true, McfBytecodeCompiler.DEFAULT_SPLIT_BUDGET_BYTES, 1, true)) {
            engine.compileNow(fn.id());
            MockWorld w = new MockWorld();
            MockEntity p = w.spawnEntity("minecraft:player", "P", 10.0, 64.0, 20.0);
            engine.execute(fn.id(), new JitExecState(), w, p, 10.0, 64.0, 20.0, 0.0f, 0.0f);
            assertEquals(12.0, p.x(), 1e-6, "Facing South (yaw=0), tp @s ^2 ^0 ^0 MUST move East (+X to 12.0)");
            assertEquals(64.0, p.y(), 1e-6);
            assertEquals(20.0, p.z(), 1e-6);
        }
    }

    // ---- P0-04: Callee with OPAQUE_ACTION returning does not abort caller ----

    @Test
    void p0_04_opaqueReturnInCalleeDoesNotAbortCaller() {
        ResourceId calleeId = ResourceId.of("cg", "opaque_callee");
        ResourceId callerId = ResourceId.of("cg", "opaque_caller");
        IrFunction callee = new IrFunction(calleeId, FunctionKind.PLAIN, List.of(),
                Region.of(new IrOp.Intrinsic(OpRegistry.MACRO_TEMPLATE_LINE,
                        List.of(Expr.Const.ofString("return 7"), Expr.Const.ofObj(List.of())), -1, 1)),
                ConstPool.EMPTY);
        IrFunction caller = new IrFunction(callerId, FunctionKind.PLAIN, List.of(),
                Region.of(
                        new IrOp.Call(new Callee.Direct(calleeId), List.of(), 0, 1),
                        new IrOp.WriteState(new StateLoc.Score(ScoreSlot.dummyNamed("#after", "s")),
                                Expr.Const.ofInt(1), true, 2)),
                ConstPool.EMPTY);
        IrPack pack = IrPack.builder().dummyObjective("s").addFunction(callee).addFunction(caller).build();

        try (TieredJitEngine engine = new TieredJitEngine(pack, MockRuntimeOps.abiSpec(),
                IrPassPipeline.allEnabled(), true, McfBytecodeCompiler.DEFAULT_SPLIT_BUDGET_BYTES, 1, true)) {
            engine.compileNow(callerId);
            engine.compileNow(calleeId);
            MockWorld w = new MockWorld();
            JitExecState st = new JitExecState();
            engine.execute(callerId, st, w, null, 0, 64, 0, 0, 0);
            assertFalse(st.hasReturned, "Callee opaque /return MUST NOT leak state.hasReturned into caller");
            assertEquals(1, w.getScore("#after", "s"), "Caller MUST still execute statements after opaque-returning callee");
        }
    }

    // ---- P0-12: Non-const Return.value() & return run under CaptureResult ----

    @Test
    void p0_12_executeStoreCapturesNonConstMacroReturnAndReturnRunNoReturn() {
        ScoreSlot outSlot = ScoreSlot.dummyNamed("#out", "s");
        ScoreSlot okSlot = ScoreSlot.dummyNamed("#ok", "s");

        // 1. `$execute store result score #out s run return $(v)`
        IrFunction fnMacroRet = new IrFunction(ResourceId.of("cg", "store_macro_ret"), FunctionKind.STRUCTURED_MACRO,
                List.of(new MacroParamSchema("v", MacroParamSchema.MacroParamType.INT)),
                Region.of(new IrOp.CaptureResult(StoreMode.RESULT, new StateLoc.Score(outSlot), NumericType.INT, 1.0,
                        Region.of(new IrOp.Return(new Expr.MacroArg("v", ValueType.INT), false, false, 1)), 1)),
                ConstPool.EMPTY);

        // 2. `execute store result score #out s store success score #ok s run return run function cg:no_ret`
        ResourceId noRetId = ResourceId.of("cg", "no_ret");
        ResourceId ret42Id = ResourceId.of("cg", "ret_42");
        IrFunction fnNoRet = new IrFunction(noRetId, FunctionKind.PLAIN, List.of(),
                Region.of(new IrOp.WriteState(new StateLoc.Score(ScoreSlot.dummyNamed("#side", "s")), Expr.Const.ofInt(5), true, 1)),
                ConstPool.EMPTY);
        IrFunction fnRet42 = new IrFunction(ret42Id, FunctionKind.PLAIN, List.of(),
                Region.of(new IrOp.Return(Expr.Const.ofInt(42), false, false, 1)),
                ConstPool.EMPTY);

        IrFunction fnRunNoRet = new IrFunction(ResourceId.of("cg", "store_return_run_noret"), FunctionKind.PLAIN, List.of(),
                Region.of(new IrOp.CaptureResult(StoreMode.RESULT, new StateLoc.Score(outSlot), NumericType.INT, 1.0,
                        Region.of(new IrOp.CaptureResult(StoreMode.SUCCESS, new StateLoc.Score(okSlot), NumericType.INT, 1.0,
                                Region.of(new IrOp.Return(null, false, true,
                                        Region.of(new IrOp.Call(new Callee.Direct(noRetId), List.of(), 0, 1)), 1)), 1)), 1)),
                ConstPool.EMPTY);

        IrFunction fnRunRet42 = new IrFunction(ResourceId.of("cg", "store_return_run_42"), FunctionKind.PLAIN, List.of(),
                Region.of(new IrOp.CaptureResult(StoreMode.RESULT, new StateLoc.Score(outSlot), NumericType.INT, 1.0,
                        Region.of(new IrOp.CaptureResult(StoreMode.SUCCESS, new StateLoc.Score(okSlot), NumericType.INT, 1.0,
                                Region.of(new IrOp.Return(null, false, true,
                                        Region.of(new IrOp.Call(new Callee.Direct(ret42Id), List.of(), 0, 1)), 1)), 1)), 1)),
                ConstPool.EMPTY);

        IrPack pack = IrPack.builder().dummyObjective("s")
                .addFunction(fnMacroRet).addFunction(fnNoRet).addFunction(fnRet42)
                .addFunction(fnRunNoRet).addFunction(fnRunRet42).build();

        try (TieredJitEngine engine = new TieredJitEngine(pack, MockRuntimeOps.abiSpec(),
                IrPassPipeline.allEnabled(), true, McfBytecodeCompiler.DEFAULT_SPLIT_BUDGET_BYTES, 1, true)) {
            engine.compileNow(fnMacroRet.id());
            engine.compileNow(fnNoRet.id());
            engine.compileNow(fnRet42.id());
            engine.compileNow(fnRunNoRet.id());
            engine.compileNow(fnRunRet42.id());

            // Test 1: non-Const return $(v) = 77
            MockWorld w1 = new MockWorld();
            w1.setScore("#out", "s", -1);
            JitExecState st1 = new JitExecState();
            engine.executeMacro(fnMacroRet.id(), st1, w1, null, 0, 64, 0, 0, 0, new Object[]{77});
            assertTrue(st1.hasReturned);
            assertTrue(st1.returnSuccess);
            assertEquals(77, st1.returnValue);
            assertEquals(77, w1.getScore("#out", "s"), "execute store result MUST capture non-Const return $(v)=77");

            // Test 2: return run function cg:no_ret commits (false, 0)
            MockWorld w2 = new MockWorld();
            w2.setScore("#out", "s", 99);
            w2.setScore("#ok", "s", 99);
            JitExecState st2 = new JitExecState();
            engine.execute(fnRunNoRet.id(), st2, w2, null, 0, 64, 0, 0, 0);
            assertTrue(st2.hasReturned);
            assertFalse(st2.returnSuccess);
            assertEquals(0, st2.returnValue);
            assertEquals(5, w2.getScore("#side", "s"));
            assertEquals(0, w2.getScore("#out", "s"), "return run of non-returning callee MUST commit result=0");
            assertEquals(0, w2.getScore("#ok", "s"), "return run of non-returning callee MUST commit success=0");

            // Test 3: return run function cg:ret_42 commits (true, 42)
            MockWorld w3 = new MockWorld();
            JitExecState st3 = new JitExecState();
            engine.execute(fnRunRet42.id(), st3, w3, null, 0, 64, 0, 0, 0);
            assertTrue(st3.hasReturned);
            assertTrue(st3.returnSuccess);
            assertEquals(42, st3.returnValue);
            assertEquals(42, w3.getScore("#out", "s"));
            assertEquals(1, w3.getScore("#ok", "s"));
        }
    }

    // ---- P0-13: TieredJitEngine monotonic generation under concurrent reloads ----

    @Test
    void p0_13_concurrentReloadsPreserveMonotonicGenerationsAndDrainStaleTasks() throws Exception {
        IrFunction fnA = new IrFunction(ResourceId.of("cg", "r"), FunctionKind.PLAIN, List.of(),
                Region.of(new IrOp.WriteState(new StateLoc.Score(ScoreSlot.dummyNamed("#v", "s")), Expr.Const.ofInt(1), true, 1)),
                ConstPool.EMPTY);
        IrPack pack1 = IrPack.builder().dummyObjective("s").addFunction(fnA).build();

        try (TieredJitEngine engine = new TieredJitEngine(pack1, MockRuntimeOps.abiSpec(),
                IrPassPipeline.allEnabled(), true, McfBytecodeCompiler.DEFAULT_SPLIT_BUDGET_BYTES, 1, false, 0)) {
            int threads = 4;
            int iters = 15;
            ExecutorService pool = Executors.newFixedThreadPool(threads);
            CyclicBarrier start = new CyclicBarrier(threads);
            AtomicBoolean failed = new AtomicBoolean(false);
            List<Future<?>> futs = new ArrayList<>();
            for (int t = 0; t < threads; t++) {
                final int tid = t;
                futs.add(pool.submit(() -> {
                    try {
                        start.await(5, TimeUnit.SECONDS);
                        for (int i = 0; i < iters; i++) {
                            IrFunction fnNext = new IrFunction(ResourceId.of("cg", "r"), FunctionKind.PLAIN, List.of(),
                                    Region.of(new IrOp.WriteState(new StateLoc.Score(ScoreSlot.dummyNamed("#v", "s")),
                                            Expr.Const.ofInt(tid * 100 + i), true, 1)),
                                    ConstPool.EMPTY);
                            engine.reload(IrPack.builder().dummyObjective("s").addFunction(fnNext).build());
                            MockWorld w = new MockWorld();
                            engine.execute(ResourceId.of("cg", "r"), new JitExecState(), w, null, 0, 64, 0, 0, 0);
                        }
                    } catch (Throwable ex) {
                        failed.set(true);
                        throw new RuntimeException(ex);
                    }
                }));
            }
            for (Future<?> f : futs) f.get(30, TimeUnit.SECONDS);
            pool.shutdownNow();
            assertFalse(failed.get());
            assertEquals(1L + (long) threads * iters, engine.reloadGeneration(),
                    "Final reloadGeneration MUST equal 1 + total reloads without any regression!");
            assertTrue(engine.awaitPendingCompilations(5_000),
                    "Pending async compiles MUST drain cleanly after concurrent reloads");
        }
    }

    // ---- P1-17: Split loop rejects same-op loop-carried & read-only pre-loop locals ----

    @Test
    void p1_17_oversizedLoopPreservesSameOpLoopCarriedAndPreLoopReadOnlyLocals() {
        StateLoc.Local carriedLoc = new StateLoc.Local(1, ValueType.INT);
        StateLoc.Local preLoopLoc = new StateLoc.Local(2, ValueType.INT);
        StateLoc.Score sumLoc = new StateLoc.Score(ScoreSlot.dummyNamed("#sum", "s"));
        StateLoc.Score cntLoc = new StateLoc.Score(ScoreSlot.dummyNamed("#cnt", "s"));

        List<IrOp> bodyOps = new ArrayList<>();
        // Same-op loop-carried local: carriedLoc = carriedLoc + 1
        bodyOps.add(new IrOp.WriteState(carriedLoc,
                Expr.add(new Expr.Load(carriedLoc, ValueType.INT), Expr.Const.ofInt(1), ValueType.INT), false, 1));
        // Read-only pre-loop local: sum += carriedLoc + preLoopLoc
        bodyOps.add(new IrOp.WriteState(sumLoc,
                Expr.add(new Expr.Load(sumLoc, ValueType.INT),
                        Expr.add(new Expr.Load(carriedLoc, ValueType.INT), new Expr.Load(preLoopLoc, ValueType.INT), ValueType.INT),
                        ValueType.INT),
                false, 2));
        // Pad with enough independent ops to trigger oversized loop splitting if partitionLoopBody didn't reject it
        for (int i = 0; i < 40; i++) {
            StateLoc.Score pad = new StateLoc.Score(ScoreSlot.dummyNamed("#p" + i, "s"));
            bodyOps.add(new IrOp.WriteState(pad, Expr.Const.ofInt(i), false, 10 + i));
        }
        bodyOps.add(new IrOp.WriteState(cntLoc,
                Expr.add(new Expr.Load(cntLoc, ValueType.INT), Expr.Const.ofInt(1), ValueType.INT), false, 60));
        bodyOps.add(new IrOp.If(
                new Expr.Binary(Expr.BinaryOp.LT, new Expr.Load(cntLoc, ValueType.INT), Expr.Const.ofInt(4), ValueType.BOOL),
                Region.of(new IrOp.LoopControl(IrOp.ControlKind.CONTINUE, false, 61)),
                Region.EMPTY, false, 61));

        IrFunction fn = new IrFunction(ResourceId.of("cg", "loop_carried_locals"), FunctionKind.PLAIN, List.of(),
                Region.of(
                        new IrOp.WriteState(carriedLoc, Expr.Const.ofInt(0), false, 0),
                        new IrOp.WriteState(preLoopLoc, Expr.Const.ofInt(10), false, 0),
                        new IrOp.Loop(new Region(bodyOps), 1, true, 1)),
                ConstPool.EMPTY);

        IrPack pack = IrPack.builder().dummyObjective("s").addFunction(fn).build();
        // Use tiny splitBudgetBytes=350 so oversized loop splitting is aggressively attempted!
        try (TieredJitEngine engine = new TieredJitEngine(pack, MockRuntimeOps.abiSpec(),
                IrPassPipeline.allEnabled(), true, 350, 1, true)) {
            engine.compileNow(fn.id());
            MockWorld w = new MockWorld();
            engine.execute(fn.id(), new JitExecState(), w, null, 0, 64, 0, 0, 0);
            // 4 iterations: (1+10) + (2+10) + (3+10) + (4+10) = 50
            assertEquals(50, w.getScore("#sum", "s"),
                    "Loop-carried local and read-only pre-loop local MUST NOT be wiped to 0 across split helpers!");
        }
    }

    // ---- P1-18: CallInst.bailoutBlockId() & ForkLoopBegin quota exhaustion ----

    @Test
    void p1_18_callExhaustingQuotaStopsPostCallAndForEachIterationZero() {
        ResourceId burnerId = ResourceId.of("cg", "burner");
        ResourceId callerId = ResourceId.of("cg", "caller_quota");
        ResourceId retLastId = ResourceId.of("cg", "ret_on_last_quota");
        ResourceId storeCallerId = ResourceId.of("cg", "store_caller_last_quota");

        // Burner consumes 3 strict quota units via 3 commands
        IrFunction burner = new IrFunction(burnerId, FunctionKind.PLAIN, List.of(),
                Region.of(
                        new IrOp.WriteState(new StateLoc.Score(ScoreSlot.dummyNamed("#b1", "s")), Expr.Const.ofInt(1), true, 1),
                        new IrOp.WriteState(new StateLoc.Score(ScoreSlot.dummyNamed("#b2", "s")), Expr.Const.ofInt(1), true, 2),
                        new IrOp.WriteState(new StateLoc.Score(ScoreSlot.dummyNamed("#b3", "s")), Expr.Const.ofInt(1), true, 3)),
                ConstPool.EMPTY);

        // Caller calls burner, then has a non-quota WriteState AND a ForEachEntity(@e)
        IrFunction caller = new IrFunction(callerId, FunctionKind.PLAIN, List.of(),
                Region.of(
                        new IrOp.Call(new Callee.Direct(burnerId), List.of(), 0, 1),
                        new IrOp.WriteState(new StateLoc.Score(ScoreSlot.dummyNamed("#after_call", "s")), Expr.Const.ofInt(99), false, 2),
                        new IrOp.ForEachEntity(SelectorPlan.parse("@e[tag=t]"), null, 0, Region.of(
                                new IrOp.WriteState(new StateLoc.Score(ScoreSlot.dummyNamed("#in_foreach", "s")), Expr.Const.ofInt(99), false, 3)), 3)),
                ConstPool.EMPTY);

        // Callee returns 42 on its final quota unit; caller captures it via execute store, then has a post-call write
        IrFunction retLast = new IrFunction(retLastId, FunctionKind.PLAIN, List.of(),
                Region.of(new IrOp.Return(Expr.Const.ofInt(42), false, false, 1)), ConstPool.EMPTY);
        IrFunction storeCaller = new IrFunction(storeCallerId, FunctionKind.PLAIN, List.of(),
                Region.of(
                        new IrOp.CaptureResult(StoreMode.RESULT, new StateLoc.Score(ScoreSlot.dummyNamed("#captured", "s")),
                                NumericType.INT, 1.0,
                                Region.of(new IrOp.Call(new Callee.Direct(retLastId), List.of(), 0, 1)), 1),
                        new IrOp.WriteState(new StateLoc.Score(ScoreSlot.dummyNamed("#after_store", "s")), Expr.Const.ofInt(99), false, 2)),
                ConstPool.EMPTY);

        IrPack pack = IrPack.builder().dummyObjective("s")
                .addFunction(burner).addFunction(caller).addFunction(retLast).addFunction(storeCaller).build();

        // Test with both normal compilation AND forced tiny budget (CfgMethodOutliner)
        for (int budget : new int[]{McfBytecodeCompiler.DEFAULT_SPLIT_BUDGET_BYTES, 120}) {
            try (TieredJitEngine engine = new TieredJitEngine(pack, MockRuntimeOps.abiSpec(),
                    IrPassPipeline.allEnabled(), false, budget, 1, true, 0, true)) {
                engine.compileNow(burnerId);
                engine.compileNow(callerId);
                engine.compileNow(retLastId);
                engine.compileNow(storeCallerId);

                // Quota = 3: 1 for Call + 2 in burner -> remainingQuota reaches 0 inside burner!
                MockWorld w1 = new MockWorld();
                w1.spawnEntity("minecraft:armor_stand", "E", 0, 64, 0, "t");
                JitExecState st1 = new JitExecState();
                st1.remainingQuota = 3;
                st1.remainingForks = 100;
                st1.strictQuota = true;
                engine.execute(callerId, st1, w1, null, 0, 64, 0, 0, 0);
                assertEquals(0, w1.getScore("#after_call", "s"),
                        "Post-call write MUST NOT execute after callee exhausts quota (budget=" + budget + ")");
                assertEquals(0, w1.getScore("#in_foreach", "s"),
                        "ForEachEntity iter 0 MUST NOT execute after quota exhaustion (budget=" + budget + ")");
                assertEquals(100, st1.remainingForks,
                        "ForEachEntity MUST NOT debit remainingForks when remainingQuota <= 0");

                // Quota = 2: 1 for Call + 1 for `return 42` -> callee returns 42 on final quota unit!
                MockWorld w2 = new MockWorld();
                JitExecState st2 = new JitExecState();
                st2.remainingQuota = 2;
                st2.remainingForks = 100;
                st2.strictQuota = true;
                engine.execute(storeCallerId, st2, w2, null, 0, 64, 0, 0, 0);
                assertEquals(42, w2.getScore("#captured", "s"),
                        "execute store MUST still capture callee return 42 on final quota unit (budget=" + budget + ")");
                assertEquals(0, w2.getScore("#after_store", "s"),
                        "Post-call command MUST NOT run after callee used final quota unit (budget=" + budget + ")");
            }
        }
    }

    // ---- P1-19: Non-propagating loop opaque return trapping in split switches & after pre-split DSE ----

    @Test
    void p1_19_nonPropagatingLoopOpaqueReturnTrappedInSplitSwitch() {
        StateLoc.Score kLoc = new StateLoc.Score(ScoreSlot.dummyNamed("#k", "s"));
        StateLoc.Score iterLoc = new StateLoc.Score(ScoreSlot.dummyNamed("#iter", "s"));
        StateLoc.Score afterLoc = new StateLoc.Score(ScoreSlot.dummyNamed("#after", "s"));

        // Case 0 contains a non-propagating loop (propagateReturn=false) whose 2nd iteration runs an opaque /return,
        // followed by `#after = 1`. Opaque return on iter 1 MUST be trapped by the loop, NOT escape the function!
        IrOp.Loop nonPropLoop = new IrOp.Loop(Region.of(
                new IrOp.WriteState(iterLoc, Expr.add(new Expr.Load(iterLoc, ValueType.INT), Expr.Const.ofInt(1), ValueType.INT), false, 1),
                new IrOp.If(
                        new Expr.Binary(Expr.BinaryOp.GE, new Expr.Load(iterLoc, ValueType.INT), Expr.Const.ofInt(2), ValueType.BOOL),
                        Region.of(new IrOp.Intrinsic(OpRegistry.MACRO_TEMPLATE_LINE,
                                List.of(Expr.Const.ofString("return 5"), Expr.Const.ofObj(List.of())), -1, 2)),
                        Region.of(new IrOp.LoopControl(IrOp.ControlKind.CONTINUE, false, 3)),
                        false, 2)),
                1, false, 1);

        List<IrOp.SwitchCase> cases = new ArrayList<>();
        cases.add(new IrOp.SwitchCase(0, Region.of(
                nonPropLoop,
                new IrOp.WriteState(afterLoc, Expr.Const.ofInt(77), false, 4))));
        for (int i = 1; i <= 40; i++) {
            cases.add(new IrOp.SwitchCase(i, Region.of(
                    new IrOp.WriteState(afterLoc, Expr.Const.ofInt(i), false, 10 + i))));
        }

        IrFunction fn = new IrFunction(ResourceId.of("cg", "split_sw_nonprop"), FunctionKind.PLAIN, List.of(),
                Region.of(new IrOp.Switch(new Expr.Load(kLoc, ValueType.INT), cases, Region.EMPTY, 1)),
                ConstPool.EMPTY);
        IrPack pack = IrPack.builder().dummyObjective("s").addFunction(fn).build();

        // Small split budget forces compileSplitSwitch to emit bucket helpers!
        try (TieredJitEngine engine = new TieredJitEngine(pack, MockRuntimeOps.abiSpec(),
                IrPassPipeline.allEnabled(), true, 400, 1, true)) {
            engine.compileNow(fn.id());
            MockWorld w = new MockWorld();
            w.setScore("#k", "s", 0);
            JitExecState st = new JitExecState();
            engine.execute(fn.id(), st, w, null, 0, 64, 0, 0, 0);
            assertFalse(st.hasReturned, "Non-propagating loop inside split switch bucket MUST trap iter>0 opaque return!");
            assertEquals(77, w.getScore("#after", "s"), "Execution MUST continue after trapped non-propagating loop!");
        }
    }

    // ---- P1-20: Repeated calls to same target share a single MutableCallSite in ConstPool ----

    @Test
    void p1_20_repeatedCallsShareSingleMutableCallSiteInConstPool() {
        ResourceId targetId = ResourceId.of("cg", "leaf");
        ResourceId callerId = ResourceId.of("cg", "many_calls");
        IrFunction leaf = new IrFunction(targetId, FunctionKind.PLAIN, List.of(),
                Region.of(new IrOp.WriteState(new StateLoc.Score(ScoreSlot.dummyNamed("#x", "s")), Expr.Const.ofInt(1), false, 1)),
                ConstPool.EMPTY);
        List<IrOp> calls = new ArrayList<>();
        for (int i = 0; i < 120; i++) {
            calls.add(new IrOp.Call(new Callee.Direct(targetId), List.of(), i, i + 1));
        }
        IrFunction caller = new IrFunction(callerId, FunctionKind.PLAIN, List.of(),
                new Region(calls), ConstPool.EMPTY);
        IrPack pack = IrPack.builder().dummyObjective("s").addFunction(leaf).addFunction(caller).build();

        EffectAnalyzer ea = new EffectAnalyzer(pack);
        ContextLivenessAnalysis cl = new ContextLivenessAnalysis(pack, ea);
        SemanticToCfgLowerer lowerer = new SemanticToCfgLowerer(false);
        McfBytecodeCompiler compiler = new McfBytecodeCompiler(MockRuntimeOps.abiSpec());
        try (TieredJitEngine engine = new TieredJitEngine(pack, MockRuntimeOps.abiSpec(),
                IrPassPipeline.none(), false, McfBytecodeCompiler.DEFAULT_SPLIT_BUDGET_BYTES, 1, true)) {
            McfBytecodeCompiler.CompiledArtifact art = compiler.compileFunction(caller, pack, lowerer, ea, cl, engine);
            HiddenClassLoader.verifyBytecode(art.bytecode());
            long plainSlotEntries = 0;
            long mcsEntries = 0;
            for (int i = 0; i < art.constPool().size(); i++) {
                Object entry = art.constPool().get(i);
                if (entry instanceof com.mcfjit.jit.abi.PlainCallSlot) {
                    plainSlotEntries++;
                } else if (entry instanceof MutableCallSite) {
                    mcsEntries++;
                }
            }
            assertEquals(1, plainSlotEntries,
                    "120 repeated static PLAIN calls to the same target MUST share 1 PlainCallSlot ConstPool entry (not 120!)");
            assertEquals(0, mcsEntries,
                    "Static PLAIN calls with PlainCallSlot resolver MUST emit ZERO MutableCallSite entries");

            // Structured macro calls continue sharing 1 MutableCallSite across repeated calls!
            ResourceId macroId = ResourceId.of("cg", "macro_leaf");
            ResourceId macroCallerId = ResourceId.of("cg", "many_macro_calls");
            IrFunction macroLeaf = new IrFunction(macroId, FunctionKind.STRUCTURED_MACRO,
                    List.of(new MacroParamSchema("k", MacroParamSchema.MacroParamType.INT)),
                    Region.of(new IrOp.WriteState(new StateLoc.Score(ScoreSlot.dummyNamed("#m", "s")),
                            new Expr.MacroArg("k", ValueType.INT), false, 1)),
                    ConstPool.EMPTY);
            List<IrOp> macroCalls = new ArrayList<>();
            for (int i = 0; i < 40; i++) {
                macroCalls.add(new IrOp.Call(
                        new Callee.ParamMacro(macroId, List.of("k"), null, null, null, null),
                        List.of(Expr.Const.ofInt(i)), i, i + 1));
            }
            IrFunction macroCaller = new IrFunction(macroCallerId, FunctionKind.PLAIN, List.of(),
                    new Region(macroCalls), ConstPool.EMPTY);
            IrPack macroPack = IrPack.builder().dummyObjective("s").addFunction(macroLeaf).addFunction(macroCaller).build();
            EffectAnalyzer mea = new EffectAnalyzer(macroPack);
            ContextLivenessAnalysis mcl = new ContextLivenessAnalysis(macroPack, mea);
            McfBytecodeCompiler.CompiledArtifact macroArt =
                    compiler.compileFunction(macroCaller, macroPack, lowerer, mea, mcl, engine);
            HiddenClassLoader.verifyBytecode(macroArt.bytecode());
            long macroMcsEntries = 0;
            for (int i = 0; i < macroArt.constPool().size(); i++) {
                if (macroArt.constPool().get(i) instanceof MutableCallSite) {
                    macroMcsEntries++;
                }
            }
            assertEquals(1, macroMcsEntries,
                    "40 repeated structured macro calls to the same target MUST share 1 MutableCallSite ConstPool entry");
        }
    }
}
