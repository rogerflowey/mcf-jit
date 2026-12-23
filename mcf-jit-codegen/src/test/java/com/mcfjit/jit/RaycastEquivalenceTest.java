package com.mcfjit.jit;

import com.mcfjit.ir.interp.MockEntity;
import com.mcfjit.ir.interp.MockWorld;
import com.mcfjit.ir.interp.VanillaReferenceInterpreter;
import com.mcfjit.ir.model.IrPack;
import com.mcfjit.ir.model.ResourceId;
import com.mcfjit.ir.parser.McFunctionParser;
import com.mcfjit.ir.pass.IrPassPipeline;
import com.mcfjit.jit.abi.JitExecState;
import com.mcfjit.jit.abi.MockRuntimeOps;
import com.mcfjit.jit.abi.RuntimeAbiSpec;
import com.mcfjit.jit.codegen.HiddenClassLoader;
import com.mcfjit.jit.codegen.McfBytecodeCompiler;
import com.mcfjit.jit.codegen.TieredJitEngine;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies bit-for-bit equivalence and register-promotion efficiency on a 200-step
 * raycast workload ({@code TailLoop} + scalarized context + hoisted {@code sin/cos} +
 * promoted dummy scoreboard slots + {@code BlockQuery}).
 */
class RaycastEquivalenceTest {

    private static final String RAYCAST_MCF = """
            scoreboard players add #steps ray 1
            execute if block ~ ~ ~ minecraft:stone run scoreboard players set #hit ray 1
            execute if score #hit ray matches 1 run return 1
            execute if score #steps ray matches ..199 positioned ^ ^ ^0.25 run function demo:raycast
            """;

    private IrPack buildPack() {
        return new McFunctionParser.PackSourceBuilder()
                .dummyObjective("ray")
                .function("demo:raycast", RAYCAST_MCF)
                .build();
    }

    private void runAndCompare(MockWorld baseWorld, float yaw, float pitch, boolean expectedHit, int expectedSteps) {
        IrPack pack = buildPack();
        ResourceId fnId = ResourceId.parse("demo:raycast");

        MockWorld interpWorld = baseWorld.deepCopy();
        MockEntity interpExec = interpWorld.allEntities().get(0);
        VanillaReferenceInterpreter interp = new VanillaReferenceInterpreter(pack);
        VanillaReferenceInterpreter.ExecResult interpRes = interp.execute(
                fnId, interpWorld, interpExec,
                0.5, 64.5, 0.5, yaw, pitch,
                VanillaReferenceInterpreter.ExecConfig.VANILLA_DEFAULT);

        MockWorld jitWorld = baseWorld.deepCopy();
        MockEntity jitExec = jitWorld.allEntities().get(0);
        TieredJitEngine jit = new TieredJitEngine(pack, MockRuntimeOps.abiSpec(),
                IrPassPipeline.allEnabled(), true, McfBytecodeCompiler.DEFAULT_SPLIT_BUDGET_BYTES, 1, true);
        jit.compileNow(fnId);
        jitWorld.resetPerfCounters();

        JitExecState state = new JitExecState();
        jit.execute(fnId, state, jitWorld, jitExec, 0.5, 64.5, 0.5, yaw, pitch);

        // Verify bytecode passes ASM CheckClassAdapter
        HiddenClassLoader.verifyBytecode(jit.compiledArtifact(fnId).bytecode());

        // Bit-for-bit equivalence of world state AND return value
        interpWorld.assertEquivalentTo(jitWorld);
        assertEquals(interpRes.hasReturned(), state.hasReturned);
        assertEquals(interpRes.returnSuccess(), state.returnSuccess);
        assertEquals(interpRes.returnValue(), state.returnValue);
        assertEquals(expectedHit ? 1 : 0, jitWorld.getScore("#hit", "ray"));
        assertEquals(expectedSteps, jitWorld.getScore("#steps", "ray"));

        // Verify promoted scoreboard slots eliminated HashMap lookups inside the 200-step loop!
        // Entry hasNamedScore+getNamedScore for 2 slots = <=4 accesses, exit setNamedScore <=2 accesses -> total <= 6 (vs > 600 in interpreter!)
        assertTrue(jitWorld.scoreMapAccessCount() <= 8,
                "Expected <= 8 scoreboard map accesses due to JVM local int promotion, got: " + jitWorld.scoreMapAccessCount());
    }

    @Test
    void raycastFull200StepsMissMatchesVanillaBitForBit() {
        MockWorld world = new MockWorld();
        world.spawnEntity("minecraft:player", "Alice", 0.5, 64.5, 0.5);
        world.setScore("#steps", "ray", 0);
        world.setScore("#hit", "ray", 0);

        runAndCompare(world, 37.5f, -12.25f, false, 200);
    }

    @Test
    void raycastDiagonalHitMidwayMatchesVanillaBitForBit() {
        MockWorld world = new MockWorld();
        world.spawnEntity("minecraft:player", "Alice", 0.5, 64.5, 0.5);
        world.setScore("#steps", "ray", 0);
        world.setScore("#hit", "ray", 0);

        // Place stone block along yaw=0 (facing +Z), pitch=0 at z = 0.5 + 72 * 0.25 = 18.5 -> block (0, 64, 18)
        world.setBlock(0, 64, 18, "minecraft:stone");
        runAndCompare(world, 0.0f, 0.0f, true, 71);
    }

    @Test
    void raycastImmediateHitOnStep1MatchesVanillaBitForBit() {
        MockWorld world = new MockWorld();
        world.spawnEntity("minecraft:player", "Alice", 0.5, 64.5, 0.5);
        world.setScore("#steps", "ray", 0);
        world.setScore("#hit", "ray", 0);
        world.setBlock(0, 64, 0, "minecraft:stone");

        runAndCompare(world, 90.0f, 15.0f, true, 1);
    }

    @Test
    void raycastWithReturnRunPropagatesReturnValueFromDeepIteration() {
        IrPack pack = new McFunctionParser.PackSourceBuilder()
                .dummyObjective("ray")
                .function("demo:ray_prop", """
                        scoreboard players add #steps ray 1
                        execute if block ~ ~ ~ minecraft:stone run return run scoreboard players get #steps ray
                        execute if score #steps ray matches ..199 positioned ^ ^ ^0.25 run return run function demo:ray_prop
                        return 0
                        """)
                .build();

        ResourceId fnId = ResourceId.parse("demo:ray_prop");
        MockWorld interpWorld = new MockWorld();
        interpWorld.spawnEntity("minecraft:player", "Alice", 0.5, 64.5, 0.5);
        interpWorld.setScore("#steps", "ray", 0);
        interpWorld.setBlock(0, 64, 18, "minecraft:stone");
        MockWorld jitWorld = interpWorld.deepCopy();

        VanillaReferenceInterpreter.ExecResult ir = new VanillaReferenceInterpreter(pack).execute(
                fnId, interpWorld, interpWorld.allEntities().get(0), 0.5, 64.5, 0.5, 0.0f, 0.0f,
                VanillaReferenceInterpreter.ExecConfig.VANILLA_DEFAULT);

        TieredJitEngine jit = new TieredJitEngine(pack, MockRuntimeOps.abiSpec(),
                IrPassPipeline.allEnabled(), true, McfBytecodeCompiler.DEFAULT_SPLIT_BUDGET_BYTES, 1, true);
        jit.compileNow(fnId);
        HiddenClassLoader.verifyBytecode(jit.compiledArtifact(fnId).bytecode());

        JitExecState st = new JitExecState();
        jit.execute(fnId, st, jitWorld, jitWorld.allEntities().get(0), 0.5, 64.5, 0.5, 0.0f, 0.0f);

        interpWorld.assertEquivalentTo(jitWorld);
        assertTrue(ir.hasReturned());
        assertTrue(st.hasReturned);
        assertEquals(ir.returnValue(), st.returnValue);
        assertEquals(71, st.returnValue);
    }
}
