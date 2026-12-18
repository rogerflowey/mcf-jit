package com.mcfjit.jit;

import com.mcfjit.ir.interp.MockEntity;
import com.mcfjit.ir.interp.MockWorld;
import com.mcfjit.ir.interp.VanillaReferenceInterpreter;
import com.mcfjit.ir.model.IrPack;
import com.mcfjit.ir.model.ResourceId;
import com.mcfjit.ir.parser.McFunctionParser;
import com.mcfjit.ir.pass.IrPassPipeline;
import com.mcfjit.jit.abi.JitExecState;
import com.mcfjit.jit.abi.RuntimeAbiSpec;
import com.mcfjit.jit.codegen.HiddenClassLoader;
import com.mcfjit.jit.codegen.McfBytecodeCompiler;
import com.mcfjit.jit.codegen.TieredJitEngine;
import org.junit.jupiter.api.Test;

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
                        scoreboard players set #val s 42

                        # Case 1 (store_gated_fires_bad regression!): if is OUTER, store is INNER.
                        # When #cond == 0, store MUST NOT fire -> #gated_out MUST remain 99!
                        execute if score #cond s matches 1 store result score #gated_out s run scoreboard players get #val s

                        # Case 2: store is OUTER, if is INNER.
                        # When #cond == 0, inner guard fails -> store MUST fire (success=0, result=0) -> #outer_out becomes 0!
                        execute store result score #outer_out s store success score #outer_succ s if score #cond s matches 1 run scoreboard players get #val s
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

            TieredJitEngine jit = new TieredJitEngine(pack, RuntimeAbiSpec.forMock(),
                    IrPassPipeline.allEnabled(), true, McfBytecodeCompiler.DEFAULT_SPLIT_BUDGET_BYTES, 1, true);
            jit.compileNow(fnId);
            HiddenClassLoader.verifyBytecode(jit.compiledArtifact(fnId).bytecode());
            jit.execute(fnId, new JitExecState(), jitWorld, jitWorld.allEntities().get(0), 0, 64, 0, 0, 0);

            interpWorld.assertEquivalentTo(jitWorld);
            if (condVal == 0) {
                assertEquals(99, jitWorld.getScore("#gated_out", "s"), "store_gated_fires_bad: gated store MUST NOT fire when outer if is false!");
                assertEquals(0, jitWorld.getScore("#outer_out", "s"), "outer store MUST receive 0 when inner if fails!");
                assertEquals(0, jitWorld.getScore("#outer_succ", "s"));
            } else {
                assertEquals(42, jitWorld.getScore("#gated_out", "s"));
                assertEquals(42, jitWorld.getScore("#outer_out", "s"));
                assertEquals(1, jitWorld.getScore("#outer_succ", "s"));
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

        TieredJitEngine jit = new TieredJitEngine(pack, RuntimeAbiSpec.forMock(),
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
        assertEquals(0, jitWorld.getScore("#zero_fork", "r"), "0-entity fork inside store must fire (false, 0)");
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

        TieredJitEngine jit = new TieredJitEngine(pack, RuntimeAbiSpec.forMock(),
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
}
