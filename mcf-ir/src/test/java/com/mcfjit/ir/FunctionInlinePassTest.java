package com.mcfjit.ir;

import com.mcfjit.ir.analysis.AnalysisManager;
import com.mcfjit.ir.interp.MockEntity;
import com.mcfjit.ir.interp.MockWorld;
import com.mcfjit.ir.interp.VanillaReferenceInterpreter;
import com.mcfjit.ir.lower.BasicBlock;
import com.mcfjit.ir.lower.LoweredFunction;
import com.mcfjit.ir.lower.LoweredInst;
import com.mcfjit.ir.lower.SemanticToCfgLowerer;
import com.mcfjit.ir.lower.opt.CfgSsaOptimizer;
import com.mcfjit.ir.model.*;
import com.mcfjit.ir.parser.McFunctionParser;
import com.mcfjit.ir.pass.FunctionInlinePass;
import com.mcfjit.ir.pass.IrPassPipeline;
import com.mcfjit.ir.verify.IrVerifier;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Comprehensive verification &amp; differential soundness suite for {@link FunctionInlinePass}.
 */
class FunctionInlinePassTest {

    // ---- Test 1: Small helper sharing DUMMY scores -> Call eliminated, zero mid-function SlotFlush/SlotLoad ----

    @Test
    void smallHelperSharingDummyScoresInlinesWithZeroMidFunctionSlotFlushOrLoad() {
        IrPack raw = new McFunctionParser.PackSourceBuilder()
                .dummyObjective("s")
                .function("ns:helper", """
                        scoreboard players add #x s 3
                        scoreboard players operation #y s += #x s
                        """)
                .function("ns:caller", """
                        scoreboard players set #x s 10
                        scoreboard players set #y s 5
                        function ns:helper
                        scoreboard players add #x s 2
                        scoreboard players operation #y s += #x s
                        """)
                .build();

        IrPack opt = IrPassPipeline.structuralOnly().runVerified(raw).pack();
        ResourceId callerId = ResourceId.parse("ns:caller");
        IrFunction optCaller = opt.function(callerId);

        assertFalse(containsOp(optCaller.body(), IrOp.Call.class),
                "Small plain helper ns:helper MUST be inlined into ns:caller");
        IrVerifier.assertValid(opt);

        // Lower via SemanticToCfgLowerer and verify ZERO mid-function SlotFlush / SlotLoad!
        // (Only entry-block SlotLoad if needed and exit-block SlotFlush are permitted.)
        LoweredFunction lowered = new SemanticToCfgLowerer(true, true, true, false).lower(optCaller, opt);
        IrVerifier.assertValid(lowered);
        assertTrue(lowered.promotedSlots().size() >= 2,
                "Expected #x and #y to be register-promoted, got: " + lowered.promotedSlots());

        int midFlushes = 0;
        int midLoads = 0;
        for (BasicBlock bb : lowered.blocks()) {
            List<LoweredInst> insts = bb.instructions();
            for (int i = 0; i < insts.size(); i++) {
                LoweredInst inst = insts.get(i);
                if (inst instanceof LoweredInst.SlotFlush && bb.id() != lowered.exitBlockId()) {
                    midFlushes++;
                }
                if (inst instanceof LoweredInst.SlotLoad && !(bb.id() == 0 && i < lowered.promotedSlots().size())) {
                    midLoads++;
                }
            }
        }
        assertEquals(0, midFlushes, "Inlined helper MUST produce ZERO mid-function SlotFlush barriers");
        assertEquals(0, midLoads, "Inlined helper MUST produce ZERO mid-function SlotLoad reloads");

        // Differential check vs raw interpreter
        assertDifferentialParity(raw, opt, callerId, w -> {});
    }

    // ---- Test 2: Two consecutive `execute as @e[tag=mob] run function step1/step2` inline & fuse! ----

    @Test
    void consecutiveForEachHelperCallsInlineAndFuseUnderStructuralOnly() {
        IrPack raw = new McFunctionParser.PackSourceBuilder()
                .dummyObjective("s")
                .function("ns:step1", """
                        data modify entity @s NoGravity set value 1b
                        """)
                .function("ns:step2", """
                        data modify entity @s Invulnerable set value 1b
                        """)
                .function("ns:tick", """
                        execute as @e[tag=mob] run function ns:step1
                        execute as @e[tag=mob] run function ns:step2
                        """)
                .build();

        IrPack opt = IrPassPipeline.structuralOnly().runVerified(raw).pack();
        ResourceId tickId = ResourceId.parse("ns:tick");
        IrFunction optTick = opt.function(tickId);

        assertFalse(containsOp(optTick.body(), IrOp.Call.class),
                "Both ns:step1 and ns:step2 MUST be inlined");
        assertEquals(1, countOps(optTick.body(), IrOp.ForEachEntity.class),
                "After TagDevirtualize -> FunctionInline -> ForEachFusion, both loops MUST fuse into 1 ForEachEntity!");
        IrVerifier.assertValid(opt);

        assertDifferentialParity(raw, opt, tickId, w -> {
            w.spawnEntity("minecraft:armor_stand", "m1", 1, 64, 0, "mob");
            w.spawnEntity("minecraft:armor_stand", "m2", 2, 64, 0, "mob");
            w.spawnEntity("minecraft:armor_stand", "other", 3, 64, 0, "npc");
        });
    }

    // ---- Test 3: Single-target #tag -> TagDevirtualize -> FunctionInline ----

    @Test
    void singleTargetTagDevirtualizesAndThenInlines() {
        IrPack raw = new McFunctionParser.PackSourceBuilder()
                .dummyObjective("s")
                .function("ns:impl", """
                        scoreboard players add #hits s 7
                        """)
                .functionTag("ns:hook", "ns:impl")
                .function("ns:caller", """
                        scoreboard players set #hits s 1
                        function #ns:hook
                        scoreboard players add #hits s 2
                        """)
                .build();

        IrPack opt = IrPassPipeline.structuralOnly().runVerified(raw).pack();
        ResourceId callerId = ResourceId.parse("ns:caller");
        IrFunction optCaller = opt.function(callerId);

        assertFalse(containsOp(optCaller.body(), IrOp.Call.class),
                "Single-target #ns:hook must devirtualize to Callee.Direct and then inline");
        assertDifferentialParity(raw, opt, callerId, w -> {});

        // Multi-target #tag must NOT be devirtualized or inlined!
        IrPack multiRaw = new McFunctionParser.PackSourceBuilder()
                .dummyObjective("s")
                .function("ns:a", "scoreboard players add #x s 1\n")
                .function("ns:b", "scoreboard players add #x s 2\n")
                .functionTag("ns:both", "ns:a", "ns:b")
                .function("ns:multi_caller", "function #ns:both\n")
                .build();
        IrPack multiOpt = IrPassPipeline.structuralOnly().runVerified(multiRaw).pack();
        assertTrue(containsOp(multiOpt.function(ResourceId.parse("ns:multi_caller")).body(), IrOp.Call.class),
                "Multi-target #tag MUST remain an IrOp.Call");
    }

    // ---- Test 4: Local ID collision safety + ConstPool remapping safety ----

    @Test
    void localIdAlphaRenamingAndConstPoolRemappingPreserveExactSemantics() {
        ResourceId callerId = ResourceId.parse("ns:caller");
        ResourceId calleeId = ResourceId.parse("ns:callee");
        ResourceId predCaller0 = ResourceId.parse("ns:pred_caller_0");
        ResourceId predCaller1 = ResourceId.parse("ns:pred_caller_1");
        ResourceId predCallee0 = ResourceId.parse("ns:pred_callee_0");
        ResourceId predCallee1 = ResourceId.parse("ns:pred_callee_1");

        // Caller uses Local(0) (INT), Local(1) (ENTITY via ForEachEntity), and ConstPool[0]="caller_c0", ConstPool[1]="caller_c1"
        ConstPool.Builder callerPoolB = ConstPool.builder();
        assertEquals(0, callerPoolB.add("caller_c0"));
        assertEquals(1, callerPoolB.add("caller_c1"));
        ConstPool callerPool = callerPoolB.build();
        // Callee ALSO uses Local(0) (DOUBLE!), Local(1) (INT!), Local(2) (ENTITY via ForEachEntity),
        // and distinct ConstPool[0]="callee_c0", ConstPool[1]="callee_c1" referenced by OpaquePredicate(0) & OpaquePredicate(1)!
        ConstPool.Builder calleePoolB = ConstPool.builder();
        assertEquals(0, calleePoolB.add("callee_c0"));
        assertEquals(1, calleePoolB.add("callee_c1"));
        ConstPool calleePool = calleePoolB.build();

        StateLoc.Score outCaller = new StateLoc.Score(ScoreSlot.dummyNamed("#caller_local", "s"));
        StateLoc.Score outCallee = new StateLoc.Score(ScoreSlot.dummyNamed("#callee_local", "s"));
        StateLoc.Local calleeL0Dbl = new StateLoc.Local(0, ValueType.DOUBLE);
        StateLoc.Local calleeL1Int = new StateLoc.Local(1, ValueType.INT);

        IrFunction callee = new IrFunction(
                calleeId, FunctionKind.PLAIN, List.of(),
                Region.of(
                        // Write Local(0) as DOUBLE (different type from caller's INT Local(0)!)
                        new IrOp.WriteState(calleeL0Dbl, Expr.Const.ofDouble(4.5), false, 1),
                        // Write Local(1) as INT (different type from caller's ENTITY Local(1)!)
                        new IrOp.WriteState(calleeL1Int,
                                Expr.add(new Expr.Unary(Expr.UnaryOp.TO_INT, new Expr.Load(calleeL0Dbl, ValueType.DOUBLE), ValueType.INT),
                                        Expr.Const.ofInt(100), ValueType.INT),
                                false, 2),
                        new IrOp.WriteState(outCallee, new Expr.Load(calleeL1Int, ValueType.INT), true, 3),
                        // Also use ForEachEntity with elemLocal=2 & EntityLocal(2)
                        new IrOp.ForEachEntity(SelectorPlan.parse("@e[tag=b]"), null, 2, Region.of(
                                new IrOp.WriteState(
                                        new StateLoc.EntityField(new EntityRef.EntityLocal(2), EntityFieldId.INVULNERABLE),
                                        Expr.TRUE, true, 4)
                        ), 4),
                        // Reference ConstPool entries 0 and 1 via PredExpr.OpaquePredicate inside an untaken branch
                        new IrOp.If(Expr.FALSE, Region.of(
                                new IrOp.If(new Expr.Query(OpRegistry.PREDICATE_EVAL_INLINE,
                                        List.of(Expr.Const.ofObj(new PredExpr.AllOf(List.of(
                                                new PredExpr.OpaquePredicate(predCallee0, 0),
                                                new PredExpr.OpaquePredicate(predCallee1, 1)
                                        ))))), Region.EMPTY, Region.EMPTY, false, 5)
                        ), Region.EMPTY, false, 5)
                ),
                calleePool
        );

        StateLoc.Local callerL0Int = new StateLoc.Local(0, ValueType.INT);
        IrFunction caller = new IrFunction(
                callerId, FunctionKind.PLAIN, List.of(),
                Region.of(
                        new IrOp.WriteState(callerL0Int, Expr.Const.ofInt(77), false, 1),
                        // Reference caller ConstPool[0] & ConstPool[1] in untaken branch
                        new IrOp.If(Expr.FALSE, Region.of(
                                new IrOp.If(new Expr.Query(OpRegistry.PREDICATE_EVAL_INLINE,
                                        List.of(Expr.Const.ofObj(new PredExpr.AllOf(List.of(
                                                new PredExpr.OpaquePredicate(predCaller0, 0),
                                                new PredExpr.OpaquePredicate(predCaller1, 1)
                                        ))))), Region.EMPTY, Region.EMPTY, false, 2)
                        ), Region.EMPTY, false, 2),
                        new IrOp.ForEachEntity(SelectorPlan.parse("@e[tag=a]"), null, 1, Region.of(
                                new IrOp.Call(new Callee.Direct(calleeId), List.of(), 1, 3),
                                // After inlined callee returns, caller's Local(0)=77 and EntityLocal(1) MUST still be intact!
                                new IrOp.WriteState(
                                        new StateLoc.EntityField(new EntityRef.EntityLocal(1), EntityFieldId.NO_GRAVITY),
                                        Expr.TRUE, true, 4),
                                new IrOp.WriteState(outCaller, new Expr.Load(callerL0Int, ValueType.INT), true, 5)
                        ), 3)
                ),
                callerPool
        );

        IrPack raw = IrPack.builder()
                .dummyObjective("s")
                .addFunction(callee)
                .addFunction(caller)
                .build();

        IrPack noInline = new IrPassPipeline(IrPassPipeline.Options.structuralOnly().withFunctionInline(false))
                .runVerified(raw).pack();
        IrPack withInline = new IrPassPipeline(IrPassPipeline.Options.structuralOnly().withFunctionInline(true))
                .runVerified(raw).pack();

        IrFunction optCaller = withInline.function(callerId);
        assertFalse(containsOp(optCaller.body(), IrOp.Call.class), "Callee must be inlined");
        IrVerifier.assertValid(withInline);

        // Verify caller's original ConstPool indices 0 and 1 are preserved 1-to-1 AND callee's OpaquePredicate constIds resolve to callee_c0/callee_c1!
        ConstPool mergedPool = optCaller.constPool();
        assertEquals("caller_c0", mergedPool.get(0));
        assertEquals("caller_c1", mergedPool.get(1));

        List<PredExpr.OpaquePredicate> opaquePreds = collectOpaquePredicates(optCaller.body());
        assertEquals(4, opaquePreds.size());
        for (PredExpr.OpaquePredicate op : opaquePreds) {
            Object poolVal = mergedPool.get(op.constId());
            if (op.id().equals(predCaller0)) assertEquals("caller_c0", poolVal);
            else if (op.id().equals(predCaller1)) assertEquals("caller_c1", poolVal);
            else if (op.id().equals(predCallee0)) assertEquals("callee_c0", poolVal);
            else if (op.id().equals(predCallee1)) assertEquals("callee_c1", poolVal);
            else fail("Unexpected predicate: " + op);
        }

        // Layer-2 lowering & SSA verification MUST also pass with ZERO Local type mismatches!
        LoweredFunction lowered = new SemanticToCfgLowerer(true, true, true, false).lower(optCaller, withInline);
        IrVerifier.assertValid(lowered);

        // Differential check: inline OFF vs inline ON
        MockWorld wOff = assertDifferentialParity(noInline, withInline, callerId, w -> {
            w.spawnEntity("minecraft:armor_stand", "ea", 0, 64, 0, "a");
            w.spawnEntity("minecraft:armor_stand", "eb", 1, 64, 0, "b");
        });
        assertEquals(77, wOff.getScore("#caller_local", "s"));
        assertEquals(104, wOff.getScore("#callee_local", "s"));
    }

    // ---- Test 5: CaptureResult & `return run` boundaries MUST NOT mis-inline ----

    @Test
    void captureResultAndReturnRunBoundariesNeverMisInline() {
        IrPack raw = new McFunctionParser.PackSourceBuilder()
                .dummyObjective("s")
                .function("ns:no_ret_helper", """
                        scoreboard players set #side s 99
                        """)
                .function("ns:ret_helper", """
                        scoreboard players set #side s 123
                        return 42
                        """)
                .function("ns:driver", """
                        scoreboard players set #r1 s 777
                        scoreboard players set #s1 s 777
                        scoreboard players set #r2 s 777
                        scoreboard players set #s2 s 777
                        execute store result score #r1 s store success score #s1 s run function ns:no_ret_helper
                        execute store result score #r2 s store success score #s2 s run function ns:ret_helper
                        """)
                .function("ns:ret_run_caller", """
                        return run function ns:no_ret_helper
                        """)
                .build();

        IrPack opt = new FunctionInlinePass().run(raw);
        IrVerifier.assertValid(opt);

        // Calls inside CaptureResult MUST remain IrOp.Call!
        assertEquals(2, countOps(opt.function(ResourceId.parse("ns:driver")).body(), IrOp.Call.class),
                "Calls inside CaptureResult MUST NOT be inlined");
        // Call inside Return.runBody MUST remain IrOp.Call!
        assertEquals(1, countOps(opt.function(ResourceId.parse("ns:ret_run_caller")).body(), IrOp.Call.class),
                "Calls inside `return run` MUST NOT be inlined");

        MockWorld wDriver = assertDifferentialParity(raw, opt, ResourceId.parse("ns:driver"), w -> {});
        // MC 1.20.3+: no_ret_helper has NO explicit return, so #r1 and #s1 MUST stay 777!
        assertEquals(777, wDriver.getScore("#r1", "s"));
        assertEquals(777, wDriver.getScore("#s1", "s"));
        assertEquals(42, wDriver.getScore("#r2", "s"));
        assertEquals(1, wDriver.getScore("#s2", "s"));

        // `return run function ns:no_ret_helper` must return fail (success=false, value=0) — NOT 99!
        MockWorld wRaw = new MockWorld();
        MockEntity pRaw = wRaw.spawnEntity("minecraft:player", "P", 0, 64, 0);
        VanillaReferenceInterpreter.ExecResult rRaw = new VanillaReferenceInterpreter(raw).execute(
                ResourceId.parse("ns:ret_run_caller"), wRaw, pRaw, 0, 64, 0, 0, 0,
                VanillaReferenceInterpreter.ExecConfig.VANILLA_DEFAULT);

        MockWorld wOpt = new MockWorld();
        MockEntity pOpt = wOpt.spawnEntity("minecraft:player", "P", 0, 64, 0);
        VanillaReferenceInterpreter.ExecResult rOpt = new VanillaReferenceInterpreter(opt).execute(
                ResourceId.parse("ns:ret_run_caller"), wOpt, pOpt, 0, 64, 0, 0, 0,
                VanillaReferenceInterpreter.ExecConfig.VANILLA_DEFAULT);

        assertEquals(rRaw.hasReturned(), rOpt.hasReturned());
        assertEquals(rRaw.returnSuccess(), rOpt.returnSuccess());
        assertEquals(rRaw.returnValue(), rOpt.returnValue());
        assertFalse(rOpt.returnSuccess(), "return run on non-returning function must yield fail (success=false)");
        assertEquals(0, rOpt.returnValue());
        wRaw.assertEquivalentTo(wOpt);
    }

    // ---- Test 6: Direct recursion & mutual recursion (A -> B -> A) terminate cleanly ----

    @Test
    void directAndMutualRecursionTerminateCleanlyAndPreserveTailRecLoop() {
        IrPack raw = new McFunctionParser.PackSourceBuilder()
                .dummyObjective("s")
                .function("ns:step_body", """
                        scoreboard players add #sum s 2
                        """)
                .function("ns:self_rec", """
                        function ns:step_body
                        scoreboard players remove #n s 1
                        execute if score #n s matches 1.. run function ns:self_rec
                        """)
                .function("ns:mut_a", """
                        scoreboard players add #trace s 1
                        scoreboard players remove #m s 1
                        execute if score #m s matches 1.. run function ns:mut_b
                        """)
                .function("ns:mut_b", """
                        scoreboard players add #trace s 10
                        scoreboard players remove #m s 1
                        execute if score #m s matches 1.. run function ns:mut_a
                        """)
                .function("ns:entry", """
                        function ns:self_rec
                        function ns:mut_a
                        """)
                .build();

        IrPack opt = IrPassPipeline.allEnabled().runVerified(raw).pack();
        IrVerifier.assertValid(opt);

        // Non-recursive ns:step_body IS inlined into ns:self_rec, AND ns:self_rec STILL lowers to IrOp.Loop via TailRecToLoopPass!
        IrFunction optSelf = opt.function(ResourceId.parse("ns:self_rec"));
        assertTrue(containsOp(optSelf.body(), IrOp.Loop.class),
                "Tail-recursive ns:self_rec must convert cleanly to IrOp.Loop");
        assertFalse(containsOp(optSelf.body(), IrOp.Call.class),
                "Non-recursive ns:step_body inlined + self tail-call converted to Loop");

        // Mutually recursive ns:mut_a / ns:mut_b are NOT infinitely inlined and keep their calls intact
        assertTrue(containsOp(opt.function(ResourceId.parse("ns:mut_a")).body(), IrOp.Call.class));
        assertTrue(containsOp(opt.function(ResourceId.parse("ns:mut_b")).body(), IrOp.Call.class));

        MockWorld w = assertDifferentialParity(raw, opt, ResourceId.parse("ns:entry"), world -> {
            world.setScore("#n", "s", 5);
            world.setScore("#m", "s", 6);
        });
        assertEquals(10, w.getScore("#sum", "s"));
        assertEquals(33, w.getScore("#trace", "s")); // 3 * 1 + 3 * 10
    }

    // ---- Test 7: strictQuota == true skips inlining and preserves exact vanilla command quota ----

    @Test
    void strictQuotaSkipsInliningAndPreservesExactCommandChainLength() {
        IrPack raw = new McFunctionParser.PackSourceBuilder()
                .dummyObjective("s")
                .function("ns:helper", """
                        scoreboard players add #c s 1
                        scoreboard players add #c s 1
                        """)
                .function("ns:caller", """
                        function ns:helper
                        function ns:helper
                        """)
                .build();

        IrPassPipeline strictPipe = IrPassPipeline.allEnabled().withStrictQuota(true);
        IrPack strictOpt = strictPipe.runVerified(raw).pack();
        ResourceId callerId = ResourceId.parse("ns:caller");

        assertEquals(2, countOps(strictOpt.function(callerId).body(), IrOp.Call.class),
                "strictQuota == true MUST skip FunctionInlinePass completely");

        // Tight quota = 4: call #1 (1) + add (2) + add (3) + call #2 (4) -> exhausted before 3rd add!
        // If helper had been inlined, quota 4 would have executed all 4 adds (#c = 4 instead of 2)!
        VanillaReferenceInterpreter.ExecConfig tightQuota = new VanillaReferenceInterpreter.ExecConfig(4, 65536);

        MockWorld wRaw = new MockWorld();
        MockEntity pRaw = wRaw.spawnEntity("minecraft:player", "P", 0, 64, 0);
        VanillaReferenceInterpreter.ExecResult rRaw = new VanillaReferenceInterpreter(raw)
                .execute(callerId, wRaw, pRaw, 0, 64, 0, 0, 0, tightQuota);

        MockWorld wStrict = new MockWorld();
        MockEntity pStrict = wStrict.spawnEntity("minecraft:player", "P", 0, 64, 0);
        VanillaReferenceInterpreter.ExecResult rStrict = new VanillaReferenceInterpreter(strictOpt)
                .execute(callerId, wStrict, pStrict, 0, 64, 0, 0, 0, tightQuota);

        assertEquals(2, wRaw.getScore("#c", "s"));
        assertEquals(2, wStrict.getScore("#c", "s"));
        assertEquals(rRaw.commandsExecuted(), rStrict.commandsExecuted());
        wRaw.assertEquivalentTo(wStrict);
    }

    // ---- Test 8: Return inside callee (early-exit, trailing, return run, nested-in-loop, modified-ctx) ----

    @Test
    void returnInsideCalleeHandlesSafeEarlyExitAndSkipsUnsafeNestedReturns() {
        IrPack raw = new McFunctionParser.PackSourceBuilder()
                .dummyObjective("s")
                // 1. Safe early-exit Return (top-level If, clean Ctx) -> INLINED via single-shot Loop!
                .function("ns:early_exit", """
                        scoreboard players add #entered s 1
                        execute if score #flag s matches 1 run return 10
                        execute if score #flag s matches 2 run return fail
                        execute if score #flag s matches 3 run return run scoreboard players add #side s 50
                        scoreboard players add #tail s 1
                        """)
                // 2. Trailing-only pure Return -> INLINED directly without even needing a Loop wrapper!
                .function("ns:trailing_ret", """
                        scoreboard players add #tr s 5
                        return 1
                        """)
                // 3. Return inside ForEachEntity -> MUST NOT be inlined (would cross ForEachEntity boundary!)
                .function("ns:ret_in_foreach", """
                        execute as @e[tag=t] run return 1
                        scoreboard players add #after_fe s 1
                        """)
                // 4. Return inside modified-Ctx (`positioned ~10 ~ ~`) -> MUST NOT be inlined (would leak CTX_X!)
                .function("ns:ret_in_positioned", """
                        execute positioned ~10 ~ ~ run return 1
                        """)
                .function("ns:driver", """
                        function ns:early_exit
                        function ns:trailing_ret
                        function ns:ret_in_foreach
                        function ns:ret_in_positioned
                        setblock ~ ~ ~ minecraft:stone
                        scoreboard players add #done s 1
                        """)
                .build();

        // Also build a synthetic callee with Return nested inside an IrOp.Loop -> MUST NOT be inlined!
        ResourceId retInLoopId = ResourceId.parse("ns:ret_in_loop");
        IrFunction retInLoopFn = new IrFunction(
                retInLoopId, FunctionKind.PLAIN, List.of(),
                Region.of(new IrOp.Loop(Region.of(
                        new IrOp.WriteState(new StateLoc.Score(ScoreSlot.dummyNamed("#lp", "s")), Expr.ONE_INT, true, 1),
                        new IrOp.Return(Expr.Const.ofInt(1), false, false, Region.EMPTY, 2)
                ), 1)),
                ConstPool.EMPTY);
        IrFunction loopDriverFn = new IrFunction(
                ResourceId.parse("ns:loop_driver"), FunctionKind.PLAIN, List.of(),
                Region.of(
                        new IrOp.Call(new Callee.Direct(retInLoopId), List.of(), 1, 1),
                        new IrOp.WriteState(new StateLoc.Score(ScoreSlot.dummyNamed("#after_lp", "s")), Expr.Const.ofInt(9), true, 2)
                ),
                ConstPool.EMPTY);

        IrPack pack = raw.toBuilder()
                .addFunction(retInLoopFn)
                .addFunction(loopDriverFn)
                .build();

        IrPack opt = IrPassPipeline.allEnabled().runVerified(pack).pack();
        IrVerifier.assertValid(opt);

        IrFunction optDriver = opt.function(ResourceId.parse("ns:driver"));
        // early_exit and trailing_ret were inlined; ret_in_foreach and ret_in_positioned stayed as Calls!
        List<ResourceId> remainingTargets = collectDirectCallTargets(optDriver.body());
        assertFalse(remainingTargets.contains(ResourceId.parse("ns:early_exit")),
                "Safe early-exit Return helper should be inlined");
        assertFalse(remainingTargets.contains(ResourceId.parse("ns:trailing_ret")),
                "Trailing-only Return helper should be inlined");
        assertTrue(remainingTargets.contains(ResourceId.parse("ns:ret_in_foreach")),
                "Return inside ForEachEntity MUST NOT be inlined");
        assertTrue(remainingTargets.contains(ResourceId.parse("ns:ret_in_positioned")),
                "Return inside modified-Ctx scope MUST NOT be inlined");

        // Return inside Loop MUST NOT be inlined
        assertTrue(collectDirectCallTargets(opt.function(ResourceId.parse("ns:loop_driver")).body()).contains(retInLoopId),
                "Return nested inside Loop MUST NOT be inlined");

        // Verify Layer-2 CFG + SSA optimizer passes IrVerifier on the inlined early-exit Loop too!
        LoweredFunction loweredDriver = new SemanticToCfgLowerer(true, true, false, false).lower(optDriver, opt);
        IrVerifier.assertValid(loweredDriver);
        CfgSsaOptimizer.Result ssaRes = CfgSsaOptimizer.optimize(
                loweredDriver, opt, new AnalysisManager(), CfgSsaOptimizer.Options.allEnabledVerified());
        IrVerifier.assertValid(ssaRes.function());

        // Differential parity across ALL flag branches (0=fallthrough, 1=return val, 2=return fail, 3=return run)
        for (int flag : new int[]{0, 1, 2, 3}) {
            MockWorld w = assertDifferentialParity(pack, opt, ResourceId.parse("ns:driver"), world -> {
                world.setScore("#flag", "s", flag);
                world.spawnEntity("minecraft:armor_stand", "e1", 0, 64, 0, "t");
            });
            assertEquals("minecraft:stone", w.getBlock(0, 64, 0),
                    "ret_in_positioned MUST NOT leak +10 CTX_X to caller's setblock!");
            assertEquals(1, w.getScore("#done", "s"), "Caller MUST still execute after callee returns!");
        }
        assertDifferentialParity(pack, opt, ResourceId.parse("ns:loop_driver"), w -> {});
    }

    // ---- Test 9: runForFunction (single-function lazy mode) & assumedDummyObjectives ----

    @Test
    void runForFunctionLazyModeInlinesTargetOnlyAndUpdatesAssumedDummyObjectives() {
        IrPack closurePack = new McFunctionParser.PackSourceBuilder()
                .dummyObjective("caller_obj")
                .dummyObjective("helper_obj")
                .function("ns:helper", """
                        scoreboard players add #h helper_obj 4
                        """)
                .function("ns:target", """
                        scoreboard players set #c caller_obj 1
                        function ns:helper
                        """)
                .function("ns:untouched_sibling", """
                        function ns:helper
                        """)
                .build();

        ResourceId targetId = ResourceId.parse("ns:target");
        ResourceId helperId = ResourceId.parse("ns:helper");
        ResourceId siblingId = ResourceId.parse("ns:untouched_sibling");

        // Before inlining, targetId's own body only directly references caller_obj
        Set<String> directBefore = IrTraversal.collectAssumedDummyObjectives(closurePack.function(targetId), closurePack);
        assertEquals(Set.of("caller_obj"), directBefore);

        IrPack optLazy = IrPassPipeline.structuralOnly().runForFunction(closurePack, targetId, new AnalysisManager());
        IrVerifier.assertValid(optLazy);

        // targetId MUST have ns:helper inlined
        assertFalse(containsOp(optLazy.function(targetId).body(), IrOp.Call.class),
                "runForFunction MUST inline ns:helper into targetId");
        // Closure callees & siblings MUST stay untouched in lazy single-function mode!
        assertSame(closurePack.function(helperId), optLazy.function(helperId));
        assertSame(closurePack.function(siblingId), optLazy.function(siblingId));

        // After inlining, targetId's own function body AND closure assumedDummyObjectives BOTH include helper_obj!
        Set<String> directAfter = IrTraversal.collectAssumedDummyObjectives(optLazy.function(targetId), optLazy);
        assertEquals(Set.of("caller_obj", "helper_obj"), directAfter,
                "Inlined targetId MUST directly report helper's dummy objective as assumed");
        Set<String> closureAfter = IrTraversal.collectAssumedDummyObjectives(optLazy, targetId);
        assertEquals(Set.of("caller_obj", "helper_obj"), closureAfter);

        assertDifferentialParity(closurePack, optLazy, targetId, w -> {});
    }

    // ---- Test 10: Unrestored Ctx mutation rejected vs balanced `execute positioned` accepted ----

    @Test
    void unrestoredCtxWriteIsRejectedWhileBalancedExecutePositionedIsInlined() {
        ResourceId leakId = ResourceId.parse("ns:leak_ctx");
        IrFunction leakFn = new IrFunction(
                leakId, FunctionKind.PLAIN, List.of(),
                Region.of(new IrOp.WriteState(StateLoc.CTX_X, Expr.Const.ofDouble(999.0), false, 1)),
                ConstPool.EMPTY);

        IrPack raw = new McFunctionParser.PackSourceBuilder()
                .dummyObjective("s")
                .function("ns:balanced_pos", """
                        execute positioned ~2 ~ ~ run setblock ~ ~ ~ minecraft:gold_block
                        """)
                .function("ns:caller", """
                        function ns:balanced_pos
                        function ns:leak_ctx
                        setblock ~ ~ ~ minecraft:stone
                        """)
                .build()
                .toBuilder()
                .addFunction(leakFn)
                .build();

        IrPack opt = new FunctionInlinePass().run(raw);
        IrVerifier.assertValid(opt);

        List<ResourceId> remaining = collectDirectCallTargets(opt.function(ResourceId.parse("ns:caller")).body());
        assertFalse(remaining.contains(ResourceId.parse("ns:balanced_pos")),
                "Balanced `execute positioned` helper MUST be inlined");
        assertTrue(remaining.contains(leakId),
                "Synthetic callee with unrestored CTX_X write MUST NOT be inlined");

        MockWorld w = assertDifferentialParity(raw, opt, ResourceId.parse("ns:caller"), world -> {});
        assertEquals("minecraft:gold_block", w.getBlock(2, 64, 0));
        assertEquals("minecraft:stone", w.getBlock(0, 64, 0));
    }

    // ---- Test 11: Budgets (maxInlineDepth, single-site 48 vs multi-site 28, huge caller cap) ----

    @Test
    void inlineDepthSingleSiteBonusAndCallerHardCapAreEnforced() {
        // Depth chain: d0 -> d1 -> d2 -> d3 -> d4 (depth 3 stops before inlining d4!)
        IrPack depthPack = new McFunctionParser.PackSourceBuilder()
                .dummyObjective("s")
                .function("ns:d4", "scoreboard players add #v s 16\n")
                .function("ns:d3", "scoreboard players add #v s 8\nfunction ns:d4\n")
                .function("ns:d2", "scoreboard players add #v s 4\nfunction ns:d3\n")
                .function("ns:d1", "scoreboard players add #v s 2\nfunction ns:d2\n")
                .function("ns:d0", "scoreboard players add #v s 1\nfunction ns:d1\n")
                .build();
        IrPack optDepth = new FunctionInlinePass().run(depthPack);
        IrVerifier.assertValid(optDepth);
        List<ResourceId> d0Calls = collectDirectCallTargets(optDepth.function(ResourceId.parse("ns:d0")).body());
        assertEquals(List.of(ResourceId.parse("ns:d4")), d0Calls,
                "MAX_INLINE_DEPTH=3 must inline d1, d2, d3 and leave d4 as a Call");
        MockWorld wDepth = assertDifferentialParity(depthPack, optDepth, ResourceId.parse("ns:d0"), w -> {});
        assertEquals(31, wDepth.getScore("#v", "s"));

        // 36-op loop-free helper (> 28 default cap, <= 48 single-site bonus)
        StringBuilder medium = new StringBuilder();
        for (int i = 0; i < 36; i++) {
            medium.append("scoreboard players add #m s 1\n");
        }
        // Huge caller (>= 512 ops) must NOT bloat by inlining
        StringBuilder huge = new StringBuilder();
        for (int i = 0; i < 520; i++) {
            huge.append("scoreboard players add #big s 1\n");
        }
        huge.append("function ns:tiny\n");

        IrPack budgetPack = new McFunctionParser.PackSourceBuilder()
                .dummyObjective("s")
                .function("ns:tiny", "scoreboard players add #t s 1\n")
                .function("ns:med36", medium.toString())
                .function("ns:single_caller", "function ns:med36\n")
                .function("ns:multi_caller", "function ns:med36\nfunction ns:med36\n")
                .function("ns:huge_caller", huge.toString())
                .build();

        IrPack optBudget = new FunctionInlinePass().run(budgetPack);
        IrVerifier.assertValid(optBudget);

        assertFalse(containsOp(optBudget.function(ResourceId.parse("ns:single_caller")).body(), IrOp.Call.class),
                "36-op loop-free helper at single callsite MUST inline (<= 48 bonus)");
        assertEquals(2, countOps(optBudget.function(ResourceId.parse("ns:multi_caller")).body(), IrOp.Call.class),
                "36-op helper at 2 callsites MUST NOT inline (> 28 multi-site cap)");
        assertEquals(1, countOps(optBudget.function(ResourceId.parse("ns:huge_caller")).body(), IrOp.Call.class),
                "Caller >= 512 ops MUST NOT bloat via inlining");
    }

    // ---- Test 12: Backwards-compatible 10-arg IrPassPipeline.Options constructor ----

    @Test
    void backwardsCompatibleTenArgOptionsConstructorWorks() {
        IrPassPipeline.Options legacy10 = new IrPassPipeline.Options(
                true, true, true, true, true, true, true, true, true, true);
        assertFalse(legacy10.functionInline(), "Legacy 10-arg Options constructor defaults functionInline = false");
        assertTrue(IrPassPipeline.Options.allEnabled().functionInline());
        assertTrue(IrPassPipeline.Options.structuralOnly().functionInline());
        assertFalse(IrPassPipeline.Options.none().functionInline());

        // Verify pass ordering: TagDevirtualize -> FunctionInline -> SelectorCanonicalize
        List<String> names = IrPassPipeline.allEnabled().passes().stream().map(p -> p.name()).toList();
        int idxTag = names.indexOf("TagDevirtualize");
        int idxInline = names.indexOf("FunctionInline");
        int idxSel = names.indexOf("SelectorCanonicalize");
        assertTrue(idxTag >= 0 && idxInline == idxTag + 1 && idxSel == idxInline + 1,
                "Expected TagDevirtualize -> FunctionInline -> SelectorCanonicalize order, got: " + names);
    }

    // ---- Test 13: Dead ops after unconditional Return / all-returning If never leak stray Return ----

    @Test
    void deadCodeAfterUnconditionalReturnOrAllReturningIfNeverLeaksStrayReturn() {
        ResourceId deadRet1 = ResourceId.parse("ns:dead_ret1");
        ResourceId deadRet2 = ResourceId.parse("ns:dead_ret2");
        ResourceId callerId = ResourceId.parse("ns:caller");

        // Callee 1: Return(1) at idx 0, dead WriteState at idx 1, dead Return(3) at idx 2
        // (Must NOT be misclassified as TRAILING_ONLY!)
        IrFunction f1 = new IrFunction(
                deadRet1, FunctionKind.PLAIN, List.of(),
                Region.of(
                        new IrOp.WriteState(new StateLoc.Score(ScoreSlot.dummyNamed("#a", "s")), Expr.ONE_INT, true, 1),
                        new IrOp.Return(Expr.Const.ofInt(1), false, false, Region.EMPTY, 2),
                        new IrOp.WriteState(new StateLoc.Score(ScoreSlot.dummyNamed("#dead", "s")), Expr.Const.ofInt(99), true, 3),
                        new IrOp.Return(Expr.Const.ofInt(3), false, false, Region.EMPTY, 4)
                ), ConstPool.EMPTY);

        // Callee 2: If/else where BOTH branches return, followed by dead Return(9)
        IrFunction f2 = new IrFunction(
                deadRet2, FunctionKind.PLAIN, List.of(),
                Region.of(
                        new IrOp.If(
                                Expr.eq(new Expr.Load(new StateLoc.Score(ScoreSlot.dummyNamed("#k", "s")), ValueType.INT), Expr.ONE_INT),
                                Region.of(
                                        new IrOp.WriteState(new StateLoc.Score(ScoreSlot.dummyNamed("#b", "s")), Expr.Const.ofInt(10), true, 1),
                                        new IrOp.Return(Expr.Const.ofInt(1), false, false, Region.EMPTY, 2)
                                ),
                                Region.of(
                                        new IrOp.WriteState(new StateLoc.Score(ScoreSlot.dummyNamed("#b", "s")), Expr.Const.ofInt(20), true, 3),
                                        new IrOp.Return(Expr.Const.ofInt(2), false, false, Region.EMPTY, 4)
                                ),
                                true, 1
                        ),
                        new IrOp.WriteState(new StateLoc.Score(ScoreSlot.dummyNamed("#dead2", "s")), Expr.Const.ofInt(88), true, 5),
                        new IrOp.Return(Expr.Const.ofInt(9), false, false, Region.EMPTY, 6)
                ), ConstPool.EMPTY);

        IrFunction caller = new IrFunction(
                callerId, FunctionKind.PLAIN, List.of(),
                Region.of(
                        new IrOp.Call(new Callee.Direct(deadRet1), List.of(), 1, 1),
                        new IrOp.Call(new Callee.Direct(deadRet2), List.of(), 2, 2),
                        new IrOp.WriteState(new StateLoc.Score(ScoreSlot.dummyNamed("#after", "s")), Expr.Const.ofInt(7), true, 3)
                ), ConstPool.EMPTY);

        IrPack raw = IrPack.builder().dummyObjective("s")
                .addFunction(f1).addFunction(f2).addFunction(caller).build();
        IrPack opt = IrPassPipeline.allEnabled().runVerified(raw).pack();
        IrFunction optCaller = opt.function(callerId);

        assertFalse(containsOp(optCaller.body(), IrOp.Call.class), "Both callees should inline");
        assertFalse(containsOp(optCaller.body(), IrOp.Return.class), "ZERO IrOp.Return may leak into caller!");

        for (int k : new int[]{0, 1}) {
            MockWorld w = assertDifferentialParity(raw, opt, callerId, world -> world.setScore("#k", "s", k));
            assertEquals(1, w.getScore("#a", "s"));
            assertEquals(k == 1 ? 10 : 20, w.getScore("#b", "s"));
            assertEquals(0, w.getScore("#dead", "s"));
            assertEquals(0, w.getScore("#dead2", "s"));
            assertEquals(7, w.getScore("#after", "s"));
        }
    }

    // ---- Test 14: Nested early-return callees AND early-return callee inside ForEachEntity ----

    @Test
    void nestedEarlyReturnCalleesAndEarlyReturnInsideForEachEntityPreserveExactControlFlow() {
        IrPack raw = new McFunctionParser.PackSourceBuilder()
                .dummyObjective("s")
                .function("ns:inner_ret", """
                        scoreboard players add #inner_runs s 1
                        execute if score @s s matches 1 run return 1
                        scoreboard players add #inner_tail s 1
                        """)
                .function("ns:outer_ret", """
                        function ns:inner_ret
                        execute if score @s s matches 2 run return 2
                        scoreboard players add #outer_tail s 1
                        """)
                .function("ns:tick", """
                        execute as @e[tag=mob] run function ns:outer_ret
                        scoreboard players add #after_all s 1
                        """)
                .build();

        IrPack opt = IrPassPipeline.allEnabled().runVerified(raw).pack();
        IrFunction optTick = opt.function(ResourceId.parse("ns:tick"));
        assertFalse(containsOp(optTick.body(), IrOp.Call.class), "Both outer_ret and inner_ret MUST inline");
        assertFalse(containsOp(optTick.body(), IrOp.Return.class), "ZERO Return ops may remain in tick");

        LoweredFunction lowered = new SemanticToCfgLowerer(true, true, true, false).lower(optTick, opt);
        IrVerifier.assertValid(lowered);

        MockWorld w = assertDifferentialParity(raw, opt, ResourceId.parse("ns:tick"), world -> {
            MockEntity m1 = world.spawnEntity("minecraft:armor_stand", "m1", 0, 64, 0, "mob");
            MockEntity m2 = world.spawnEntity("minecraft:armor_stand", "m2", 1, 64, 0, "mob");
            MockEntity m3 = world.spawnEntity("minecraft:armor_stand", "m3", 2, 64, 0, "mob");
            world.setScore(m1.name(), "s", 1); // returns early in inner_ret ONLY -> outer_tail STILL runs!
            world.setScore(m2.name(), "s", 2); // finishes inner_ret, returns early in outer_ret -> outer_tail skipped!
            world.setScore(m3.name(), "s", 3); // runs both tails!
        });
        assertEquals(3, w.getScore("#inner_runs", "s"));
        assertEquals(2, w.getScore("#inner_tail", "s"));
        assertEquals(2, w.getScore("#outer_tail", "s"));
        assertEquals(1, w.getScore("#after_all", "s"));
    }

    // ---- Test 15: Multi-level ConstPool remapping (depth 2) + repeated callee calls with locals ----

    @Test
    void multiLevelConstPoolRemappingAndRepeatedCalleeLocalsNeverCollide() {
        ResourceId c2Id = ResourceId.parse("ns:c2");
        ResourceId c1Id = ResourceId.parse("ns:c1");
        ResourceId rootId = ResourceId.parse("ns:root");
        ResourceId pRoot = ResourceId.parse("ns:p_root");
        ResourceId pC1 = ResourceId.parse("ns:p_c1");
        ResourceId pC2 = ResourceId.parse("ns:p_c2");

        ConstPool.Builder bpRoot = ConstPool.builder();
        assertEquals(0, bpRoot.add("root_entry"));
        ConstPool.Builder bpC1 = ConstPool.builder();
        assertEquals(0, bpC1.add("c1_entry"));
        ConstPool.Builder bpC2 = ConstPool.builder();
        assertEquals(0, bpC2.add("c2_entry"));

        IrFunction c2 = new IrFunction(c2Id, FunctionKind.PLAIN, List.of(), Region.of(
                new IrOp.WriteState(new StateLoc.Local(0, ValueType.DOUBLE), Expr.Const.ofDouble(2.0), false, 1),
                new IrOp.If(Expr.FALSE, Region.of(
                        new IrOp.If(new Expr.Query(OpRegistry.PREDICATE_EVAL_INLINE,
                                List.of(Expr.Const.ofObj(new PredExpr.OpaquePredicate(pC2, 0)))),
                                Region.EMPTY, Region.EMPTY, false, 2)
                ), Region.EMPTY, false, 2)
        ), bpC2.build());

        IrFunction c1 = new IrFunction(c1Id, FunctionKind.PLAIN, List.of(), Region.of(
                new IrOp.WriteState(new StateLoc.Local(0, ValueType.BOOL), Expr.TRUE, false, 1),
                new IrOp.Call(new Callee.Direct(c2Id), List.of(), 1, 2),
                new IrOp.If(Expr.FALSE, Region.of(
                        new IrOp.If(new Expr.Query(OpRegistry.PREDICATE_EVAL_INLINE,
                                List.of(Expr.Const.ofObj(new PredExpr.OpaquePredicate(pC1, 0)))),
                                Region.EMPTY, Region.EMPTY, false, 3)
                ), Region.EMPTY, false, 3)
        ), bpC1.build());

        IrFunction root = new IrFunction(rootId, FunctionKind.PLAIN, List.of(), Region.of(
                new IrOp.WriteState(new StateLoc.Local(0, ValueType.INT), Expr.ONE_INT, false, 1),
                new IrOp.If(Expr.FALSE, Region.of(
                        new IrOp.If(new Expr.Query(OpRegistry.PREDICATE_EVAL_INLINE,
                                List.of(Expr.Const.ofObj(new PredExpr.OpaquePredicate(pRoot, 0)))),
                                Region.EMPTY, Region.EMPTY, false, 2)
                ), Region.EMPTY, false, 2),
                new IrOp.Call(new Callee.Direct(c1Id), List.of(), 2, 3),
                new IrOp.Call(new Callee.Direct(c2Id), List.of(), 3, 4)
        ), bpRoot.build());

        IrPack pack = IrPack.builder().addFunction(c2).addFunction(c1).addFunction(root).build();
        IrPack opt = new FunctionInlinePass().run(pack);
        IrVerifier.assertValid(opt);

        IrFunction optRoot = opt.function(rootId);
        assertFalse(containsOp(optRoot.body(), IrOp.Call.class));
        ConstPool pool = optRoot.constPool();
        assertEquals("root_entry", pool.get(0));
        for (PredExpr.OpaquePredicate op : collectOpaquePredicates(optRoot.body())) {
            if (op.id().equals(pRoot)) assertEquals("root_entry", pool.get(op.constId()));
            else if (op.id().equals(pC1)) assertEquals("c1_entry", pool.get(op.constId()));
            else if (op.id().equals(pC2)) assertEquals("c2_entry", pool.get(op.constId()));
            else fail("Unexpected predicate: " + op);
        }
    }

    // ---- Test 16: Macro callees never inlined; structured macro caller CAN inline plain helper ----

    @Test
    void macroCalleesNeverInlinedWhileStructuredMacroCallerInlinesPlainHelper() {
        IrPack raw = new McFunctionParser.PackSourceBuilder()
                .dummyObjective("s")
                .function("ns:plain_helper", "scoreboard players add #p s 5\n")
                .function("ns:param_macro", "$scoreboard players set #m s $(v)\nfunction ns:plain_helper\n")
                .function("ns:caller", """
                        function ns:param_macro {v: 12}
                        """)
                .build();

        IrPack opt = IrPassPipeline.structuralOnly().runVerified(raw).pack();
        IrVerifier.assertValid(opt);

        // ns:caller -> ns:param_macro has runtime macro args -> MUST NOT inline!
        assertEquals(1, countOps(opt.function(ResourceId.parse("ns:caller")).body(), IrOp.Call.class),
                "Callee.ParamMacro call MUST NOT be inlined");
        // Inside ns:param_macro (STRUCTURED_MACRO), the zero-arg plain helper ns:plain_helper CAN inline!
        assertFalse(containsOp(opt.function(ResourceId.parse("ns:param_macro")).body(), IrOp.Call.class),
                "Plain zero-arg helper inside STRUCTURED_MACRO caller should inline cleanly");

        MockWorld w = assertDifferentialParity(raw, opt, ResourceId.parse("ns:caller"), world -> {});
        assertEquals(12, w.getScore("#m", "s"));
        assertEquals(5, w.getScore("#p", "s"));
    }

    // ---- Test 17: Bytecode-size budget prevents bloating a compact caller past C2 single-method threshold ----

    @Test
    void bytecodeSizeBudgetCapsCallerExpansionBelowSingleMethodOutliningCliff() {
        // Each helper has ~14 heavy ops (well under 28/48 op cap, ~1,100-1,400 estimated bytes).
        // A dispatcher calling 8 such helpers would stay under 256 IR ops if unconstrained by bytecode size,
        // blowing up past 5,500 B into multi-region outlining!
        McFunctionParser.PackSourceBuilder b = new McFunctionParser.PackSourceBuilder().dummyObjective("s");
        StringBuilder dispatch = new StringBuilder();
        for (int h = 0; h < 8; h++) {
            StringBuilder helper = new StringBuilder();
            for (int k = 0; k < 6; k++) {
                helper.append("execute if score #flag_").append(h).append(" s matches ").append(k)
                        .append(" run setblock ~").append(k).append(" ~ ~ minecraft:stone\n");
            }
            helper.append("scoreboard players add #done_").append(h).append(" s 1\n");
            b.function("ns:heavy_" + h, helper.toString());
            dispatch.append("execute if score #en_").append(h).append(" s matches 1.. run function ns:heavy_").append(h).append("\n");
        }
        b.function("ns:dispatch", dispatch.toString());

        IrPack raw = b.build();
        IrPack opt = new FunctionInlinePass().run(raw);
        IrVerifier.assertValid(opt);

        IrFunction optDispatch = opt.function(ResourceId.parse("ns:dispatch"));
        int estBytes = FunctionInlinePass.estimateRegionBytes(optDispatch.body());
        assertTrue(estBytes <= FunctionInlinePass.DEFAULT_MAX_CALLER_BYTES,
                "Inlined dispatcher estimated bytecode size must stay <= DEFAULT_MAX_CALLER_BYTES ("
                        + FunctionInlinePass.DEFAULT_MAX_CALLER_BYTES + "), got: " + estBytes);
        assertTrue(countOps(optDispatch.body(), IrOp.Call.class) > 0,
                "Bytecode budget must stop inlining before all 8 heavy helpers bloat the dispatcher");
        assertDifferentialParity(raw, opt, ResourceId.parse("ns:dispatch"), w -> {
            w.setScore("#en_0", "s", 1);
            w.setScore("#en_7", "s", 1);
            w.setScore("#flag_0", "s", 2);
            w.setScore("#flag_7", "s", 4);
        });
    }

    // ---- Helpers ----

    @FunctionalInterface
    private interface WorldSetup {
        void setup(MockWorld world);
    }

    private static MockWorld assertDifferentialParity(
            IrPack raw, IrPack opt, ResourceId fnId, WorldSetup setup
    ) {
        MockWorld wRaw = new MockWorld();
        MockEntity pRaw = wRaw.spawnEntity("minecraft:player", "P", 0, 64, 0);
        setup.setup(wRaw);
        MockWorld wOpt = wRaw.deepCopy();
        MockEntity pOpt = wOpt.allEntities().get(0);

        VanillaReferenceInterpreter.ExecResult rRaw = new VanillaReferenceInterpreter(raw)
                .execute(fnId, wRaw, pRaw, 0, 64, 0, 0, 0, VanillaReferenceInterpreter.ExecConfig.VANILLA_DEFAULT);
        VanillaReferenceInterpreter.ExecResult rOpt = new VanillaReferenceInterpreter(opt)
                .execute(fnId, wOpt, pOpt, 0, 64, 0, 0, 0, VanillaReferenceInterpreter.ExecConfig.VANILLA_DEFAULT);

        assertEquals(rRaw.hasReturned(), rOpt.hasReturned(), "hasReturned mismatch for " + fnId);
        assertEquals(rRaw.returnSuccess(), rOpt.returnSuccess(), "returnSuccess mismatch for " + fnId);
        assertEquals(rRaw.returnValue(), rOpt.returnValue(), "returnValue mismatch for " + fnId);
        wRaw.assertEquivalentTo(wOpt);
        return wOpt;
    }

    private static boolean containsOp(Region region, Class<? extends IrOp> cls) {
        return countOps(region, cls) > 0;
    }

    private static int countOps(Region region, Class<? extends IrOp> cls) {
        int[] count = new int[1];
        IrTraversal.forEachOp(region, op -> {
            if (cls.isInstance(op)) count[0]++;
        });
        return count[0];
    }

    private static List<ResourceId> collectDirectCallTargets(Region region) {
        List<ResourceId> out = new ArrayList<>();
        IrTraversal.forEachOp(region, op -> {
            if (op instanceof IrOp.Call c && c.target() instanceof Callee.Direct d) {
                out.add(d.target());
            }
        });
        return out;
    }

    private static List<PredExpr.OpaquePredicate> collectOpaquePredicates(Region region) {
        List<PredExpr.OpaquePredicate> out = new ArrayList<>();
        IrTraversal.forEachOp(region, op -> IrTraversal.forEachExprInOp(op, expr -> {
            if (expr instanceof Expr.Const c && c.value() instanceof PredExpr pred) {
                collectOpaquePreds(pred, out);
            }
        }));
        return out;
    }

    private static void collectOpaquePreds(PredExpr pred, List<PredExpr.OpaquePredicate> out) {
        switch (pred) {
            case PredExpr.OpaquePredicate op -> out.add(op);
            case PredExpr.Inverted inv -> collectOpaquePreds(inv.term(), out);
            case PredExpr.AllOf a -> a.terms().forEach(t -> collectOpaquePreds(t, out));
            case PredExpr.AnyOf a -> a.terms().forEach(t -> collectOpaquePreds(t, out));
            case PredExpr.EntityProps ignored -> {}
            case PredExpr.RandomChance ignored -> {}
            case PredExpr.ValueCheck ignored -> {}
        }
    }
}
