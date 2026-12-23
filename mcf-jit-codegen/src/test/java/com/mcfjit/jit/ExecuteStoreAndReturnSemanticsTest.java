package com.mcfjit.jit;

import com.mcfjit.ir.analysis.ContextLivenessAnalysis;
import com.mcfjit.ir.analysis.EffectAnalyzer;
import com.mcfjit.ir.analysis.SelectorAliasAnalysis;
import com.mcfjit.ir.interp.MockEntity;
import com.mcfjit.ir.interp.MockWorld;
import com.mcfjit.ir.interp.VanillaReferenceInterpreter;
import com.mcfjit.ir.lower.LoweredFunction;
import com.mcfjit.ir.lower.LoweredInst;
import com.mcfjit.ir.lower.SemanticToCfgLowerer;
import com.mcfjit.ir.model.*;
import com.mcfjit.ir.parser.McFunctionParser;
import com.mcfjit.ir.pass.IrPassPipeline;
import com.mcfjit.jit.abi.JitExecState;
import com.mcfjit.jit.abi.MockRuntimeOps;
import com.mcfjit.jit.abi.RuntimeAbiSpec;
import com.mcfjit.jit.codegen.HiddenClassLoader;
import com.mcfjit.jit.codegen.McfBytecodeCompiler;
import com.mcfjit.jit.codegen.TieredJitEngine;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies exact Minecraft 1.20.3+ lexical {@code execute store} and {@code /return} semantics,
 * including the {@code store_gated_fires_bad} regression ({@code if ... store} vs {@code store ... if}).
 */
class ExecuteStoreAndReturnSemanticsTest {

    @Test
    void storeGatedByIfDoesNotOverwriteWhileStoreOutsideIfOverwritesWithZero() {
        IrPack pack = new McFunctionParser.PackSourceBuilder()
                .dummyObjective("s")
                .function("demo:store_order", """
                        # Pre-seed outputs to 99 so any spurious write of 0 is immediately caught!
                        scoreboard players set #gated_out s 99
                        scoreboard players set #outer_out s 99
                        scoreboard players set #outer_succ s 99
                        scoreboard players set #term_out s 99
                        scoreboard players set #term_succ s 99
                        scoreboard players set #val s 42

                        # Case 1: if is OUTER, store is INNER. When #cond == 0, store MUST NOT fire -> stays 99.
                        execute if score #cond s matches 1 store result score #gated_out s run scoreboard players get #val s

                        # Case 2 (MC 1.20.3+ BuildContexts.execute!): store is OUTER, non-terminal `if ... run` is INNER.
                        # Non-terminal `if` uses .fork(expect(...)) -> when #cond == 0, fork drops to 0 sources,
                        # so outer store MUST NOT fire -> #outer_out and #outer_succ MUST remain 99!
                        execute store result score #outer_out s store success score #outer_succ s if score #cond s matches 1 run scoreboard players get #val s

                        # Case 3: store is OUTER, TERMINAL `if` (no `run`) is INNER.
                        # Terminal `if` runs .executes(...) and throws ERROR_CONDITIONAL_FAILED -> store MUST fire (0, 0)!
                        execute store result score #term_out s store success score #term_succ s if score #cond s matches 1
                        """)
                .build();

        ResourceId fnId = ResourceId.parse("demo:store_order");

        // Test both #cond == 0 and #cond == 1
        for (int condVal : new int[]{0, 1}) {
            MockWorld interpWorld = new MockWorld();
            interpWorld.spawnEntity("minecraft:player", "P", 0, 64, 0);
            interpWorld.setScore("#cond", "s", condVal);
            MockWorld jitWorld = interpWorld.deepCopy();

            new VanillaReferenceInterpreter(pack).execute(
                    fnId, interpWorld, interpWorld.allEntities().get(0), 0, 64, 0, 0, 0,
                    VanillaReferenceInterpreter.ExecConfig.VANILLA_DEFAULT);

            TieredJitEngine jit = new TieredJitEngine(pack, MockRuntimeOps.abiSpec(),
                    IrPassPipeline.allEnabled(), true, McfBytecodeCompiler.DEFAULT_SPLIT_BUDGET_BYTES, 1, true);
            jit.compileNow(fnId);
            HiddenClassLoader.verifyBytecode(jit.compiledArtifact(fnId).bytecode());
            jit.execute(fnId, new JitExecState(), jitWorld, jitWorld.allEntities().get(0), 0, 64, 0, 0, 0);

            interpWorld.assertEquivalentTo(jitWorld);
            if (condVal == 0) {
                assertEquals(99, jitWorld.getScore("#gated_out", "s"), "gated store MUST NOT fire when outer if is false!");
                assertEquals(99, jitWorld.getScore("#outer_out", "s"), "MC 1.20.3+: non-terminal empty `if ... run` fork MUST NOT fire outer store!");
                assertEquals(99, jitWorld.getScore("#outer_succ", "s"), "MC 1.20.3+: non-terminal empty `if ... run` fork MUST NOT fire outer store!");
                assertEquals(0, jitWorld.getScore("#term_out", "s"), "Terminal `execute store ... if` MUST fire (false, 0)!");
                assertEquals(0, jitWorld.getScore("#term_succ", "s"));
            } else {
                assertEquals(42, jitWorld.getScore("#gated_out", "s"));
                assertEquals(42, jitWorld.getScore("#outer_out", "s"));
                assertEquals(1, jitWorld.getScore("#outer_succ", "s"));
                assertEquals(1, jitWorld.getScore("#term_out", "s"));
                assertEquals(1, jitWorld.getScore("#term_succ", "s"));
            }
        }
    }

    @Test
    void returnValFailRunWrapperAndFallthroughMatchMc1203Semantics() {
        IrPack pack = new McFunctionParser.PackSourceBuilder()
                .dummyObjective("r")
                .function("demo:ret_val", """
                        scoreboard players set #ran_val r 1
                        return 77
                        scoreboard players set #ran_val r 999
                        """)
                .function("demo:ret_fail", """
                        scoreboard players set #ran_fail r 1
                        return fail
                        scoreboard players set #ran_fail r 999
                        """)
                .function("demo:ret_run", """
                        scoreboard players set #tmp r 13
                        return run scoreboard players add #tmp r 29
                        scoreboard players set #tmp r 999
                        """)
                .function("demo:no_return", """
                        scoreboard players set #ran_plain r 1
                        """)
                .function("demo:driver", """
                        scoreboard players set #out_val r 55
                        scoreboard players set #out_val_ok r 55
                        scoreboard players set #out_fail r 55
                        scoreboard players set #out_fail_ok r 55
                        scoreboard players set #out_run r 55
                        scoreboard players set #out_run_ok r 55
                        scoreboard players set #out_plain r 55
                        scoreboard players set #cnt_ent r 55
                        scoreboard players set #zero_fork r 55

                        execute store result score #out_val r store success score #out_val_ok r run function demo:ret_val
                        execute store result score #out_fail r store success score #out_fail_ok r run function demo:ret_fail
                        execute store result score #out_run r store success score #out_run_ok r run function demo:ret_run
                        execute store result score #out_plain r run function demo:no_return
                        execute store result score #cnt_ent r if entity @e[tag=target]
                        execute store result score #zero_fork r as @e[tag=nobody] run scoreboard players set #never r 1
                        """)
                .build();

        MockWorld interpWorld = new MockWorld();
        interpWorld.spawnEntity("minecraft:player", "P", 0, 64, 0);
        interpWorld.spawnEntity("minecraft:armor_stand", "t1", 1, 64, 0, "target");
        interpWorld.spawnEntity("minecraft:armor_stand", "t2", 2, 64, 0, "target");
        interpWorld.spawnEntity("minecraft:armor_stand", "t3", 3, 64, 0, "target");
        MockWorld jitWorld = interpWorld.deepCopy();

        ResourceId driver = ResourceId.parse("demo:driver");
        new VanillaReferenceInterpreter(pack).execute(
                driver, interpWorld, interpWorld.allEntities().get(0), 0, 64, 0, 0, 0,
                VanillaReferenceInterpreter.ExecConfig.VANILLA_DEFAULT);

        TieredJitEngine jit = new TieredJitEngine(pack, MockRuntimeOps.abiSpec(),
                IrPassPipeline.allEnabled(), true, McfBytecodeCompiler.DEFAULT_SPLIT_BUDGET_BYTES, 1, true);
        jit.compileNow(driver);
        jit.compileNow(ResourceId.parse("demo:ret_val"));
        jit.compileNow(ResourceId.parse("demo:ret_fail"));
        jit.compileNow(ResourceId.parse("demo:ret_run"));
        jit.compileNow(ResourceId.parse("demo:no_return"));

        jit.execute(driver, new JitExecState(), jitWorld, jitWorld.allEntities().get(0), 0, 64, 0, 0, 0);

        interpWorld.assertEquivalentTo(jitWorld);
        assertEquals(77, jitWorld.getScore("#out_val", "r"));
        assertEquals(1, jitWorld.getScore("#out_val_ok", "r"));
        assertEquals(0, jitWorld.getScore("#out_fail", "r"));
        assertEquals(0, jitWorld.getScore("#out_fail_ok", "r"));
        assertEquals(42, jitWorld.getScore("#out_run", "r"));
        assertEquals(1, jitWorld.getScore("#out_run_ok", "r"));
        assertEquals(55, jitWorld.getScore("#out_plain", "r"), "MC 1.20.3+: function without /return MUST NOT overwrite store target!");
        assertEquals(3, jitWorld.getScore("#cnt_ent", "r"), "Terminal `if entity` must return matching entity count");
        assertEquals(55, jitWorld.getScore("#zero_fork", "r"), "MC 1.20.3+: 0-entity fork inside store drops sources without firing store callback!");
        assertEquals(1, jitWorld.getScore("#ran_val", "r"), "Commands after /return must not run");
        assertEquals(1, jitWorld.getScore("#ran_fail", "r"), "Commands after /return fail must not run");
    }

    @Test
    void scoreboardOperationsNegativeFloorDivModPredicatesAndStorageMatchVanilla() {
        IrPack pack = new McFunctionParser.PackSourceBuilder()
                .dummyObjective("op")
                .predicate("demo:sneaking_player", new com.mcfjit.ir.model.PredExpr.EntityProps(
                        "minecraft:player", java.util.Set.of("vip"), java.util.Set.of(), java.util.Map.of(), null, true))
                .function("demo:ops_and_storage", """
                        scoreboard players set #a op -7
                        scoreboard players set #b op 2
                        scoreboard players set #z op 0
                        scoreboard players set #c op -7
                        scoreboard players operation #a op /= #b op
                        scoreboard players operation #c op %= #b op
                        scoreboard players operation #a op /= #z op
                        scoreboard players set #x op 10
                        scoreboard players set #y op 25
                        scoreboard players operation #x op >< #y op
                        scoreboard players operation #x op < #y op
                        scoreboard players operation #y op > #b op
                        execute if predicate demo:sneaking_player run scoreboard players set #pred_ok op 1
                        data modify storage demo:st root set value {arr:[1,2],meta:{k:5}}
                        data modify storage demo:st root.arr append value 3
                        execute if data storage demo:st root.meta.k store result score #kval op run data get storage demo:st root.meta.k 10
                        data remove storage demo:st root.meta.k
                        execute unless data storage demo:st root.meta.k run scoreboard players set #removed op 1
                        """)
                .build();

        ResourceId fnId = ResourceId.parse("demo:ops_and_storage");
        MockWorld interpWorld = new MockWorld();
        MockEntity p = interpWorld.spawnEntity("minecraft:player", "P", 0, 64, 0, "vip");
        p.setSneaking(true);
        MockWorld jitWorld = interpWorld.deepCopy();

        new VanillaReferenceInterpreter(pack).execute(
                fnId, interpWorld, interpWorld.allEntities().get(0), 0, 64, 0, 0, 0,
                VanillaReferenceInterpreter.ExecConfig.VANILLA_DEFAULT);

        TieredJitEngine jit = new TieredJitEngine(pack, MockRuntimeOps.abiSpec(),
                IrPassPipeline.allEnabled(), true, McfBytecodeCompiler.DEFAULT_SPLIT_BUDGET_BYTES, 1, true);
        jit.compileNow(fnId);
        HiddenClassLoader.verifyBytecode(jit.compiledArtifact(fnId).bytecode());
        jit.execute(fnId, new JitExecState(), jitWorld, jitWorld.allEntities().get(0), 0, 64, 0, 0, 0);

        interpWorld.assertEquivalentTo(jitWorld);
        assertEquals(-4, jitWorld.getScore("#a", "op"), "MC floorDiv(-7, 2) must be -4 and div-by-0 leaves unchanged");
        assertEquals(1, jitWorld.getScore("#c", "op"), "MC floorMod(-7, 2) must be 1");
        assertEquals(10, jitWorld.getScore("#x", "op"));
        assertEquals(10, jitWorld.getScore("#y", "op"));
        assertEquals(1, jitWorld.getScore("#pred_ok", "op"));
        assertEquals(50, jitWorld.getScore("#kval", "op"));
        assertEquals(1, jitWorld.getScore("#removed", "op"));
    }

    @Test
    void scoreboardOperationMaterializesAbsentRhsAndDivByZeroLhsLikeVanilla() {
        // Real Vanilla ScoreboardCommand.performOperation calls getOrCreatePlayerScore on BOTH target and source,
        // materializing absent operands to 0 even for read-only RHS ops (<, >, +=, =) and div/mod by zero.
        IrPack pack = new McFunctionParser.PackSourceBuilder()
                .dummyObjective("op")
                .function("demo:materialize", """
                        scoreboard players set #lhs op 5
                        scoreboard players operation #lhs op < #abs_rhs op
                        scoreboard players operation #abs_div op /= #abs_zero op
                        execute store success score #div_ok op run scoreboard players operation #abs_mod op %= #abs_zero2 op
                        """)
                .build();

        ResourceId fnId = ResourceId.parse("demo:materialize");
        MockWorld interpWorld = new MockWorld();
        MockEntity p = interpWorld.spawnEntity("minecraft:player", "P", 0, 64, 0);
        MockWorld jitWorld = interpWorld.deepCopy();

        new VanillaReferenceInterpreter(pack).execute(
                fnId, interpWorld, p, 0, 64, 0, 0, 0,
                VanillaReferenceInterpreter.ExecConfig.VANILLA_DEFAULT);

        try (TieredJitEngine jit = new TieredJitEngine(pack, MockRuntimeOps.abiSpec(),
                IrPassPipeline.allEnabled(), true, McfBytecodeCompiler.DEFAULT_SPLIT_BUDGET_BYTES, 1, true)) {
            jit.compileNow(fnId);
            HiddenClassLoader.verifyBytecode(jit.compiledArtifact(fnId).bytecode());
            jit.execute(fnId, new JitExecState(), jitWorld, jitWorld.allEntities().get(0), 0, 64, 0, 0, 0);
        }

        interpWorld.assertEquivalentTo(jitWorld);
        assertTrue(jitWorld.hasScore("#abs_rhs", "op"), "Absent RHS of `<` must be materialized to 0");
        assertEquals(0, jitWorld.getScore("#abs_rhs", "op"));
        assertEquals(0, jitWorld.getScore("#lhs", "op"));
        assertTrue(jitWorld.hasScore("#abs_div", "op"), "Absent LHS of `/= 0` must be materialized to 0");
        assertTrue(jitWorld.hasScore("#abs_zero", "op"), "Absent RHS of `/= 0` must be materialized to 0");
        assertTrue(jitWorld.hasScore("#abs_mod", "op"), "Absent LHS of `%= 0` must be materialized to 0");
        assertTrue(jitWorld.hasScore("#abs_zero2", "op"), "Absent RHS of `%= 0` must be materialized to 0");
        assertEquals(0, jitWorld.getScore("#div_ok", "op"), "`%= 0` must still report success=0");
    }

    @Test
    void dynamicTargetReturnRunTagDoesNotLeakIntoSingleFunctionAndShortCircuitsTag() {
        IrPack basePack = new McFunctionParser.PackSourceBuilder()
                .dummyObjective("s")
                .function("demo:t1", """
                        scoreboard players add #ran s 1
                        return 7
                        """)
                .function("demo:t2", """
                        scoreboard players add #ran s 10
                        return 8
                        """)
                .functionTag("demo:t", "demo:t1", "demo:t2")
                .function("demo:single_calls_tag", """
                        execute store result score #inner_sum s run function #demo:t
                        return 99
                        """)
                .build();

        ResourceId callDynFn = ResourceId.parse("demo:call_dyn_fn");
        ResourceId callDynTag = ResourceId.parse("demo:call_dyn_tag");
        ResourceId callDynTagStore = ResourceId.parse("demo:call_dyn_tag_store");

        ResourceIdTemplate fnTpl = ResourceIdTemplate.tryParse("demo:$(target)");
        ResourceIdTemplate tagTpl = ResourceIdTemplate.tryParse("#demo:$(target)");
        assertNotNull(fnTpl);
        assertNotNull(tagTpl);

        Callee.DynamicTarget fnCallee = new Callee.DynamicTarget(
                fnTpl, List.of(), null, null, null, null, null, null, "function demo:$(target)");
        Callee.DynamicTarget tagCallee = new Callee.DynamicTarget(
                tagTpl, List.of(), null, null, null, null, null, null, "function #demo:$(target)");

        IrFunction callDynFnIr = new IrFunction(
                callDynFn, FunctionKind.STRUCTURED_MACRO,
                List.of(new MacroParamSchema("target", MacroParamSchema.MacroParamType.STRING)),
                Region.of(new IrOp.Return(null, false, true,
                        Region.of(new IrOp.Call(fnCallee, List.of(), 0, 1)), 1)),
                ConstPool.EMPTY);
        IrFunction callDynTagIr = new IrFunction(
                callDynTag, FunctionKind.STRUCTURED_MACRO,
                List.of(new MacroParamSchema("target", MacroParamSchema.MacroParamType.STRING)),
                Region.of(new IrOp.Return(null, false, true,
                        Region.of(new IrOp.Call(tagCallee, List.of(), 0, 1)), 1)),
                ConstPool.EMPTY);
        IrFunction callDynTagStoreIr = new IrFunction(
                callDynTagStore, FunctionKind.STRUCTURED_MACRO,
                List.of(new MacroParamSchema("target", MacroParamSchema.MacroParamType.STRING)),
                Region.of(new IrOp.CaptureResult(
                        StoreMode.RESULT,
                        new StateLoc.Score(ScoreSlot.dummyNamed("#sum", "s")),
                        NumericType.INT, 1.0,
                        Region.of(new IrOp.Call(tagCallee, List.of(), 0, 1)), 1)),
                ConstPool.EMPTY);

        IrPack pack = basePack.toBuilder()
                .addFunction(callDynFnIr)
                .addFunction(callDynTagIr)
                .addFunction(callDynTagStoreIr)
                .build();

        try (TieredJitEngine jit = new TieredJitEngine(pack, MockRuntimeOps.abiSpec(),
                IrPassPipeline.allEnabled(), true, McfBytecodeCompiler.DEFAULT_SPLIT_BUDGET_BYTES, 1, true)) {
            jit.compileNow(callDynFn);
            jit.compileNow(callDynTag);
            jit.compileNow(callDynTagStore);
            HiddenClassLoader.verifyBytecode(jit.compiledArtifact(callDynFn).bytecode());
            HiddenClassLoader.verifyBytecode(jit.compiledArtifact(callDynTag).bytecode());
            HiddenClassLoader.verifyBytecode(jit.compiledArtifact(callDynTagStore).bytecode());

            // 1. return run function demo:$(target) resolving to single function MUST NOT leak returnRunTagCall to inner #tag!
            MockWorld w1 = new MockWorld();
            MockEntity p1 = w1.spawnEntity("minecraft:player", "P", 0, 64, 0);
            JitExecState st1 = new JitExecState();
            jit.executeMacro(callDynFn, st1, w1, p1, 0, 64, 0, 0, 0, new Object[]{"single_calls_tag"});
            assertTrue(st1.hasReturned);
            assertTrue(st1.returnSuccess);
            assertEquals(99, st1.returnValue);
            assertEquals(15, w1.getScore("#inner_sum", "s"),
                    "Inner non-return-run #demo:t must sum 7 + 8 = 15 (no leaked returnRunTagCall!)");
            assertEquals(11, w1.getScore("#ran", "s"), "Both #demo:t members must execute inside single_calls_tag");

            // 2. return run function #demo:$(target) resolving to #tag MUST short-circuit on first returning member!
            MockWorld w2 = new MockWorld();
            MockEntity p2 = w2.spawnEntity("minecraft:player", "P", 0, 64, 0);
            JitExecState st2 = new JitExecState();
            jit.executeMacro(callDynTag, st2, w2, p2, 0, 64, 0, 0, 0, new Object[]{"t"});
            assertTrue(st2.hasReturned);
            assertTrue(st2.returnSuccess);
            assertEquals(7, st2.returnValue, "return run on dynamic #demo:t must short-circuit at first returning member");
            assertEquals(1, w2.getScore("#ran", "s"), "Second #demo:t member must NOT run after short-circuit");

            // 3. Normal execute store on dynamic #tag MUST sum all returning members!
            MockWorld w3 = new MockWorld();
            MockEntity p3 = w3.spawnEntity("minecraft:player", "P", 0, 64, 0);
            JitExecState st3 = new JitExecState();
            jit.executeMacro(callDynTagStore, st3, w3, p3, 0, 64, 0, 0, 0, new Object[]{"t"});
            assertEquals(15, w3.getScore("#sum", "s"), "Normal dynamic #demo:t must sum 7 + 8 = 15");
            assertEquals(11, w3.getScore("#ran", "s"));
        }
    }

    @Test
    void returnRunMultiEntityForkDoesNotClobberPriorSuccessOnLaterEmptyBranch() {
        IrPack pack = new McFunctionParser.PackSourceBuilder()
                .dummyObjective("s")
                .function("demo:rr_if", """
                        return run execute as @e[tag=grp] if score @s s matches 1 run scoreboard players get @s s
                        """)
                .function("demo:rr_nested_fork", """
                        return run execute as @e[tag=grp] run execute as @s[tag=hit] run scoreboard players get @s s
                        """)
                .build();

        for (String fnName : new String[]{"demo:rr_if", "demo:rr_nested_fork"}) {
            ResourceId fnId = ResourceId.parse(fnName);
            MockWorld interpWorld = new MockWorld();
            MockEntity p = interpWorld.spawnEntity("minecraft:player", "P", 0, 64, 0);
            MockEntity e1 = interpWorld.spawnEntity("minecraft:armor_stand", "E1", 1, 64, 0, "grp", "hit");
            MockEntity e2 = interpWorld.spawnEntity("minecraft:armor_stand", "E2", 2, 64, 0, "grp");
            interpWorld.setScore(e1.name(), "s", 1);
            interpWorld.setScore(e2.name(), "s", 0);
            MockWorld jitWorld = interpWorld.deepCopy();

            VanillaReferenceInterpreter.ExecResult expected = new VanillaReferenceInterpreter(pack).execute(
                    fnId, interpWorld, p, 0, 64, 0, 0, 0,
                    VanillaReferenceInterpreter.ExecConfig.VANILLA_DEFAULT);

            JitExecState st = new JitExecState();
            try (TieredJitEngine jit = new TieredJitEngine(pack, MockRuntimeOps.abiSpec(),
                    IrPassPipeline.allEnabled(), true, McfBytecodeCompiler.DEFAULT_SPLIT_BUDGET_BYTES, 1, true)) {
                jit.compileNow(fnId);
                HiddenClassLoader.verifyBytecode(jit.compiledArtifact(fnId).bytecode());
                jit.execute(fnId, st, jitWorld, jitWorld.allEntities().get(0), 0, 64, 0, 0, 0);
            }

            interpWorld.assertEquivalentTo(jitWorld);
            assertEquals(expected.hasReturned(), st.hasReturned, fnName + " hasReturned mismatch");
            assertEquals(expected.returnSuccess(), st.returnSuccess, fnName + " returnSuccess mismatch");
            assertEquals(expected.returnValue(), st.returnValue, fnName + " returnValue mismatch");
            assertTrue(st.returnSuccess, fnName + " must preserve Entity 1's success=true");
            assertEquals(1, st.returnValue, fnName + " must preserve Entity 1's result=1");
        }
    }

    @Test
    void ensurePresentSrcSurvivesAsSelfInlineZeroMulLivenessAndAliasedReset() {
        IrPack pack = new McFunctionParser.PackSourceBuilder()
                .dummyObjective("op")
                .function("demo:sub_inline", """
                        execute positioned ~1 ~ ~ run scoreboard players operation #a2 op += #abs_inline op
                        """)
                .function("demo:zero_mul_self", """
                        scoreboard players set #z op 0
                        scoreboard players operation #z op *= @s op
                        """)
                .function("demo:main", """
                        # 1. IrTraversal.replaceEntityLocalWithSelfOp (`execute as @s`)
                        execute as @s run scoreboard players operation #a1 op += #abs_as_self op
                        # 2. FunctionInlinePass.remapOp (caller already uses locals before inlining sub_inline)
                        execute positioned ~2 ~ ~ run function demo:sub_inline
                        # 3. ContextLivenessAnalysis: 0 * Load(@s) folds to 0, must keep CTX_EXECUTOR live for ensurePresentSrc=@s!
                        execute as @e[tag=target,limit=1] run function demo:zero_mul_self
                        # 4. Mem2RegAndDsePass: reset @s must invalidate aliased player name `Steve` in ensuredPresent!
                        scoreboard players set Steve op 5
                        scoreboard players reset @s op
                        scoreboard players operation #out op += Steve op
                        """)
                .build();

        ResourceId fnId = ResourceId.parse("demo:main");
        MockWorld interpWorld = new MockWorld();
        MockEntity steve = interpWorld.spawnEntity("minecraft:player", "Steve", 0, 64, 0);
        interpWorld.spawnEntity("minecraft:armor_stand", "TargetBot", 3, 64, 0, "target");
        MockWorld jitWorld = interpWorld.deepCopy();

        new VanillaReferenceInterpreter(pack).execute(
                fnId, interpWorld, steve, 0, 64, 0, 0, 0,
                VanillaReferenceInterpreter.ExecConfig.VANILLA_DEFAULT);

        try (TieredJitEngine jit = new TieredJitEngine(pack, MockRuntimeOps.abiSpec(),
                IrPassPipeline.allEnabled(), true, McfBytecodeCompiler.DEFAULT_SPLIT_BUDGET_BYTES, 1, true)) {
            jit.compileNow(fnId);
            HiddenClassLoader.verifyBytecode(jit.compiledArtifact(fnId).bytecode());
            jit.execute(fnId, new JitExecState(), jitWorld, jitWorld.allEntities().get(0), 0, 64, 0, 0, 0);
        }

        interpWorld.assertEquivalentTo(jitWorld);
        assertTrue(jitWorld.hasScore("#abs_as_self", "op"), "`execute as @s` must preserve ensurePresentSrc");
        assertTrue(jitWorld.hasScore("#abs_inline", "op"), "Inlined callee must preserve ensurePresentSrc");
        assertTrue(jitWorld.hasScore("TargetBot", "op"),
                "0 * Load(@s) folded to 0 must still keep CTX_EXECUTOR live and materialize TargetBot=0");
        assertEquals(0, jitWorld.getScore("TargetBot", "op"));
        assertTrue(jitWorld.hasScore("Steve", "op"),
                "`scoreboard players reset @s op` must invalidate aliased `Steve` in ensuredPresent so += re-materializes Steve=0");
        assertEquals(0, jitWorld.getScore("Steve", "op"));
    }

    @Test
    void functionInlinePreservesReturnRunTagShortCircuitSemantics() {
        IrPack pack = new McFunctionParser.PackSourceBuilder()
                .dummyObjective("s")
                .function("demo:t1", """
                        scoreboard players add #ran s 1
                        return 7
                        """)
                .function("demo:t2", """
                        scoreboard players add #ran s 10
                        return 8
                        """)
                .functionTag("demo:t", "demo:t1", "demo:t2")
                .function("demo:sub", """
                        return run function #demo:t
                        """)
                .function("demo:caller", """
                        scoreboard players set #ran s 0
                        function demo:sub
                        """)
                .build();

        ResourceId fnId = ResourceId.parse("demo:caller");
        MockWorld interpWorld = new MockWorld();
        MockEntity p = interpWorld.spawnEntity("minecraft:player", "P", 0, 64, 0);
        MockWorld jitWorld = interpWorld.deepCopy();

        new VanillaReferenceInterpreter(pack).execute(
                fnId, interpWorld, p, 0, 64, 0, 0, 0,
                VanillaReferenceInterpreter.ExecConfig.VANILLA_DEFAULT);
        assertEquals(1, interpWorld.getScore("#ran", "s"));

        try (TieredJitEngine jit = new TieredJitEngine(pack, MockRuntimeOps.abiSpec(),
                IrPassPipeline.allEnabled(), true, McfBytecodeCompiler.DEFAULT_SPLIT_BUDGET_BYTES, 1, true, 100_000, false, true)) {
            jit.compileNow(fnId);
            jit.execute(fnId, new JitExecState(), jitWorld, jitWorld.allEntities().get(0), 0, 64, 0, 0, 0);
        }
        interpWorld.assertEquivalentTo(jitWorld);
        assertEquals(1, jitWorld.getScore("#ran", "s"),
                "Inlining demo:sub must not strip Return(isRunWrapper=true) around #demo:t!");
    }

    @Test
    void captureTopLevelResultDoesNotSpuriouslySetCallInstReturnRunModeOnTag() {
        IrPack pack = new McFunctionParser.PackSourceBuilder()
                .dummyObjective("s")
                .function("demo:t1", """
                        scoreboard players add #ran s 1
                        return 7
                        """)
                .function("demo:t2", """
                        scoreboard players add #ran s 10
                        return 8
                        """)
                .functionTag("demo:t", "demo:t1", "demo:t2")
                .function("demo:plain_tag", """
                        function #demo:t
                        """)
                .build();

        IrFunction fn = pack.function(ResourceId.parse("demo:plain_tag"));
        EffectAnalyzer effects = new EffectAnalyzer(pack);
        ContextLivenessAnalysis liveness = new ContextLivenessAnalysis(pack, effects);
        SelectorAliasAnalysis.SnapshotAnalysis snaps = SelectorAliasAnalysis.analyzeSnapshots(pack, effects);
        LoweredFunction lf = new SemanticToCfgLowerer(true, true, true, false)
                .withCaptureTopLevelResult(true)
                .lower(fn, pack, effects, liveness, snaps);

        boolean foundCall = false;
        for (var bb : lf.blocks()) {
            for (LoweredInst inst : bb.instructions()) {
                if (inst instanceof LoweredInst.CallInst ci) {
                    foundCall = true;
                    assertFalse(ci.returnRunMode(),
                            "captureTopLevelResult=true MUST NOT set CallInst.returnRunMode on non-return-run #tag!");
                }
            }
        }
        assertTrue(foundCall, "Expected CallInst for #demo:t");
    }

    @Test
    void tagDevirtualizeNeverCollapsesNonTerminalIfInsideCaptureOrReturnRun() {
        IrPack pack = new McFunctionParser.PackSourceBuilder()
                .dummyObjective("s")
                .functionTag("demo:empty_tag")
                .function("demo:main", """
                        scoreboard players set #c s 1
                        scoreboard players set #res s 99
                        execute store success score #res s if score #c s matches 1 run function #demo:empty_tag
                        """)
                .function("demo:ret_empty", """
                        scoreboard players set #c s 1
                        return run execute if score #c s matches 1 run function #demo:empty_tag
                        """)
                .build();

        for (String name : new String[]{"demo:main", "demo:ret_empty"}) {
            ResourceId fnId = ResourceId.parse(name);
            MockWorld interpWorld = new MockWorld();
            MockEntity p = interpWorld.spawnEntity("minecraft:player", "P", 0, 64, 0);
            MockWorld jitWorld = interpWorld.deepCopy();

            VanillaReferenceInterpreter.ExecResult expected = new VanillaReferenceInterpreter(pack).execute(
                    fnId, interpWorld, p, 0, 64, 0, 0, 0,
                    VanillaReferenceInterpreter.ExecConfig.VANILLA_DEFAULT);

            JitExecState st = new JitExecState();
            try (TieredJitEngine jit = new TieredJitEngine(pack, MockRuntimeOps.abiSpec(),
                    IrPassPipeline.allEnabled(), true, McfBytecodeCompiler.DEFAULT_SPLIT_BUDGET_BYTES, 1, true, 100_000, false, true)) {
                jit.compileNow(fnId);
                jit.execute(fnId, st, jitWorld, jitWorld.allEntities().get(0), 0, 64, 0, 0, 0);
            }
            interpWorld.assertEquivalentTo(jitWorld);
            assertEquals(expected.hasReturned(), st.hasReturned, name + " hasReturned mismatch");
            if (expected.hasReturned()) {
                assertEquals(expected.returnSuccess(), st.returnSuccess, name + " returnSuccess mismatch");
                assertEquals(expected.returnValue(), st.returnValue, name + " returnValue mismatch");
            }
            if (name.equals("demo:main")) {
                assertEquals(99, jitWorld.getScore("#res", "s"),
                        "Empty tag inside execute store ... if must NOT collapse If into terminal guard!");
            } else {
                assertFalse(st.returnSuccess, "return run execute if ... run #empty_tag must return (false, 0)");
                assertEquals(0, st.returnValue);
            }
        }
    }

    @Test
    void ensurePresentHandlesReadOnlySourceAndSkipsFailingSelfAndReadOnlyDst() {
        IrPack pack = new McFunctionParser.PackSourceBuilder()
                .dummyObjective("s")
                .criterionObjective("ro_src")
                .criterionObjective("ro_dst")
                .function("demo:main", """
                        # 1. Read-only source objective MUST be materialized to 0 (Vanilla getOrCreatePlayerScore(src, obj, false))
                        scoreboard players operation #dst s += #ro_absent ro_src
                        # 2. Failing read-only dst MUST NOT materialize absent source
                        scoreboard players operation #bad ro_dst += #untouched_ro_dst s
                        # 3. Failing @s dst when executor==null MUST NOT materialize absent source
                        scoreboard players operation @s s += #untouched_null_exec s
                        scoreboard players operation @s s /= #untouched_div_null_exec s
                        """)
                .build();

        ResourceId fnId = ResourceId.parse("demo:main");
        MockWorld interpWorld = new MockWorld();
        interpWorld.markObjectiveReadOnly("ro_src");
        interpWorld.markObjectiveReadOnly("ro_dst");
        MockWorld jitWorld = interpWorld.deepCopy();

        // Execute with executor == null (command block / tick function)
        new VanillaReferenceInterpreter(pack).execute(
                fnId, interpWorld, null, 0, 64, 0, 0, 0,
                VanillaReferenceInterpreter.ExecConfig.VANILLA_DEFAULT);

        try (TieredJitEngine jit = new TieredJitEngine(pack, MockRuntimeOps.abiSpec(),
                IrPassPipeline.allEnabled(), true, McfBytecodeCompiler.DEFAULT_SPLIT_BUDGET_BYTES, 1, true, 100_000, false, true)) {
            jit.compileNow(fnId);
            jit.execute(fnId, new JitExecState(), jitWorld, null, 0, 64, 0, 0, 0);
        }

        interpWorld.assertEquivalentTo(jitWorld);
        assertTrue(jitWorld.hasScore("#ro_absent", "ro_src"), "Read-only source must be materialized to 0");
        assertEquals(0, jitWorld.getScore("#ro_absent", "ro_src"));
        assertFalse(jitWorld.hasScore("#untouched_ro_dst", "s"), "Failing read-only dst must not materialize src");
        assertFalse(jitWorld.hasScore("#untouched_null_exec", "s"), "@s with null executor must not materialize src");
        assertFalse(jitWorld.hasScore("#untouched_div_null_exec", "s"), "@s /= with null executor must not materialize src");
    }

    @Test
    void scoreOpComplexReloadsPromotedSourceAndWildcardExpandsTrackedHolders() {
        IrPack pack = new McFunctionParser.PackSourceBuilder()
                .dummyObjective("s")
                .function("demo:complex_reload", """
                        # #abs_rhs is promoted (dummy, initially absent); SCORE_OP_COMPLEX materializes it to 0
                        scoreboard players operation @e[tag=t] s += #abs_rhs s
                        execute if score #abs_rhs s matches 0 run scoreboard players set #seen s 1
                        """)
                .function("demo:wildcard", """
                        scoreboard players set #p1 s 10
                        scoreboard players set #p2 s 20
                        scoreboard players set #k s 5
                        scoreboard players operation * s += #k s
                        """)
                .build();

        for (String name : new String[]{"demo:complex_reload", "demo:wildcard"}) {
            ResourceId fnId = ResourceId.parse(name);
            MockWorld interpWorld = new MockWorld();
            MockEntity p = interpWorld.spawnEntity("minecraft:player", "P", 0, 64, 0);
            interpWorld.spawnEntity("minecraft:armor_stand", "E1", 1, 64, 0, "t");
            MockWorld jitWorld = interpWorld.deepCopy();

            new VanillaReferenceInterpreter(pack).execute(
                    fnId, interpWorld, p, 0, 64, 0, 0, 0,
                    VanillaReferenceInterpreter.ExecConfig.VANILLA_DEFAULT);

            try (TieredJitEngine jit = new TieredJitEngine(pack, MockRuntimeOps.abiSpec(),
                    IrPassPipeline.allEnabled(), true, McfBytecodeCompiler.DEFAULT_SPLIT_BUDGET_BYTES, 1, true, 100_000, false, true)) {
                jit.compileNow(fnId);
                jit.execute(fnId, new JitExecState(), jitWorld, jitWorld.allEntities().get(0), 0, 64, 0, 0, 0);
            }

            interpWorld.assertEquivalentTo(jitWorld);
            if (name.equals("demo:complex_reload")) {
                assertEquals(1, jitWorld.getScore("#seen", "s"),
                        "Promoted #abs_rhs must be reloaded after SCORE_OP_COMPLEX materializes it to 0!");
            } else {
                assertFalse(jitWorld.hasScore("*", "s"), "Wildcard * must NOT create literal fake player '*'");
                assertEquals(15, jitWorld.getScore("#p1", "s"));
                assertEquals(25, jitWorld.getScore("#p2", "s"));
            }
        }
    }

    @Test
    void vanillaInterpreterAndJitMatchOnDynamicTargetTagReturnRunAndStore() {
        IrPack pack = new McFunctionParser.PackSourceBuilder()
                .dummyObjective("s")
                .function("demo:t1", """
                        scoreboard players add #ran s 1
                        return 7
                        """)
                .function("demo:t2", """
                        scoreboard players add #ran s 10
                        return 8
                        """)
                .functionTag("demo:t", "demo:t1", "demo:t2")
                .function("demo:dyn_rr", """
                        $return run function #demo:$(tag)
                        """)
                .function("demo:dyn_store", """
                        $execute store result score #sum s run function #demo:$(tag)
                        """)
                .build();

        // Also test explicit Callee.DynamicTarget IR directly in VanillaReferenceInterpreter vs JIT!
        ResourceIdTemplate tagTpl = ResourceIdTemplate.tryParse("#demo:$(tag)");
        assertNotNull(tagTpl);
        Callee.DynamicTarget dynTagCallee = new Callee.DynamicTarget(
                tagTpl, List.of(), null, null, null, null, null, null, "function #demo:$(tag)");
        IrFunction explicitRr = new IrFunction(
                ResourceId.parse("demo:explicit_dyn_rr"), FunctionKind.STRUCTURED_MACRO,
                List.of(new MacroParamSchema("tag", MacroParamSchema.MacroParamType.STRING)),
                Region.of(new IrOp.Return(null, false, true,
                        Region.of(new IrOp.Call(dynTagCallee, List.of(), 0, 1)), 1)),
                ConstPool.EMPTY);
        IrFunction explicitStore = new IrFunction(
                ResourceId.parse("demo:explicit_dyn_store"), FunctionKind.STRUCTURED_MACRO,
                List.of(new MacroParamSchema("tag", MacroParamSchema.MacroParamType.STRING)),
                Region.of(new IrOp.CaptureResult(
                        StoreMode.RESULT,
                        new StateLoc.Score(ScoreSlot.dummyNamed("#sum", "s")),
                        NumericType.INT, 1.0,
                        Region.of(new IrOp.Call(dynTagCallee, List.of(), 0, 1)), 1)),
                ConstPool.EMPTY);
        pack = pack.toBuilder().addFunction(explicitRr).addFunction(explicitStore).build();

        for (String name : new String[]{"demo:dyn_rr", "demo:dyn_store", "demo:explicit_dyn_rr", "demo:explicit_dyn_store"}) {
            ResourceId fnId = ResourceId.parse(name);
            MockWorld interpWorld = new MockWorld();
            MockEntity p = interpWorld.spawnEntity("minecraft:player", "P", 0, 64, 0);
            MockWorld jitWorld = interpWorld.deepCopy();

            VanillaReferenceInterpreter.ExecResult expected = new VanillaReferenceInterpreter(pack).execute(
                    fnId, interpWorld, p, 0, 64, 0, 0, 0, AnchorKind.FEET, Map.of("tag", "t"),
                    VanillaReferenceInterpreter.ExecConfig.VANILLA_DEFAULT);

            JitExecState st = new JitExecState();
            try (TieredJitEngine jit = new TieredJitEngine(pack, MockRuntimeOps.abiSpec(),
                    IrPassPipeline.allEnabled(), true, McfBytecodeCompiler.DEFAULT_SPLIT_BUDGET_BYTES, 1, true, 100_000, false, true)) {
                jit.compileNow(fnId);
                jit.executeMacro(fnId, st, jitWorld, jitWorld.allEntities().get(0), 0, 64, 0, 0, 0, new Object[]{"t"});
            }

            interpWorld.assertEquivalentTo(jitWorld);
            assertEquals(expected.hasReturned(), st.hasReturned, name + " hasReturned mismatch");
            if (expected.hasReturned()) {
                assertEquals(expected.returnSuccess(), st.returnSuccess, name + " returnSuccess mismatch");
                assertEquals(expected.returnValue(), st.returnValue, name + " returnValue mismatch");
            }
            if (name.endsWith("_rr")) {
                assertEquals(1, jitWorld.getScore("#ran", "s"), name + " must short-circuit");
                assertEquals(7, st.returnValue);
            } else {
                assertEquals(11, jitWorld.getScore("#ran", "s"), name + " must run all members");
                assertEquals(15, jitWorld.getScore("#sum", "s"), name + " must sum returns");
            }
        }
    }

    @Test
    void fnInvokeResolvedUnderReturnRunShortCircuitsTagAndMatchesVanilla() {
        IrPack basePack = new McFunctionParser.PackSourceBuilder()
                .dummyObjective("s")
                .function("demo:t1", """
                        scoreboard players add #ran s 1
                        return 7
                        """)
                .function("demo:t2", """
                        scoreboard players add #ran s 10
                        return 8
                        """)
                .functionTag("demo:t", "demo:t1", "demo:t2")
                .build();

        ResourceId fnId = ResourceId.parse("demo:resolved_rr");
        Expr resolvedTag = new Expr.Query(OpRegistry.FN_RESOLVE, List.of(Expr.Const.ofString("#demo:t")));
        IrFunction resolvedRrFn = new IrFunction(
                fnId, FunctionKind.PLAIN, List.of(),
                Region.of(new IrOp.Return(
                        null, false, true,
                        Region.of(new IrOp.Intrinsic(
                                OpRegistry.FN_INVOKE_RESOLVED,
                                List.of(resolvedTag, new Expr.Const(null, ValueType.OBJECT), Expr.Const.ofBool(false)),
                                -1, 1)),
                        1)),
                ConstPool.EMPTY);

        IrPack pack = IrPack.builder()
                .dummyObjective("s")
                .addFunction(basePack.function(ResourceId.parse("demo:t1")))
                .addFunction(basePack.function(ResourceId.parse("demo:t2")))
                .addFunction(resolvedRrFn)
                .addFunctionTag(ResourceId.parse("demo:t"), List.of(ResourceId.parse("demo:t1"), ResourceId.parse("demo:t2")))
                .build();

        MockWorld jitWorld = new MockWorld();
        MockEntity p = jitWorld.spawnEntity("minecraft:player", "P", 0, 64, 0);
        JitExecState st = new JitExecState();
        try (TieredJitEngine jit = new TieredJitEngine(pack, MockRuntimeOps.abiSpec(),
                IrPassPipeline.allEnabled(), true, McfBytecodeCompiler.DEFAULT_SPLIT_BUDGET_BYTES, 1, true, 100_000, false, true)) {
            jit.compileNow(fnId);
            jit.execute(fnId, st, jitWorld, p, 0, 64, 0, 0, 0);
        }
        assertTrue(st.hasReturned);
        assertTrue(st.returnSuccess);
        assertEquals(7, st.returnValue, "FN_INVOKE_RESOLVED under return run must return first member's value (7)");
        assertEquals(1, jitWorld.getScore("#ran", "s"), "FN_INVOKE_RESOLVED under return run must short-circuit #demo:t");
    }
}
