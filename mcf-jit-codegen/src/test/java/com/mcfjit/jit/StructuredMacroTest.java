package com.mcfjit.jit;

import com.mcfjit.ir.interp.MockEntity;
import com.mcfjit.ir.interp.MockWorld;
import com.mcfjit.ir.interp.VanillaReferenceInterpreter;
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

import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies high-cardinality {@code STRUCTURED_MACRO} compilation (10,000 distinct dynamic
 * {@code (x, y, z, val)} calls with zero runtime string concatenation/re-parsing) and
 * {@code DYNAMIC_MACRO} fallback equivalence.
 */
class StructuredMacroTest {

    @Test
    void tenThousandDistinctDynamicStructuredMacroCallsAreBitExact() {
        IrPack pack = new McFunctionParser.PackSourceBuilder()
                .dummyObjective("mac")
                .function("demo:place_and_acc", """
                        $tp @s $(x) $(y) $(z)
                        $scoreboard players add #sum mac $(val)
                        $data modify storage demo:state last set value {x:$(x),y:$(y),z:$(z),v:$(val)}
                        $return $(val)
                        """)
                .build();

        ResourceId fnId = ResourceId.parse("demo:place_and_acc");
        assertEquals(FunctionKind.STRUCTURED_MACRO, pack.function(fnId).kind());

        MockWorld interpWorld = new MockWorld();
        MockEntity interpExec = interpWorld.spawnEntity("minecraft:armor_stand", "Marker", 0, 0, 0);
        interpWorld.setScore("#sum", "mac", 0);

        MockWorld jitWorld = interpWorld.deepCopy();
        MockEntity jitExec = jitWorld.allEntities().get(0);

        VanillaReferenceInterpreter interp = new VanillaReferenceInterpreter(pack);
        TieredJitEngine jit = new TieredJitEngine(pack, MockRuntimeOps.abiSpec(),
                IrPassPipeline.allEnabled(), true, McfBytecodeCompiler.DEFAULT_SPLIT_BUDGET_BYTES, 1, true);
        jit.compileNow(fnId);
        HiddenClassLoader.verifyBytecode(jit.compiledArtifact(fnId).bytecode());

        JitExecState state = new JitExecState();
        Object[] argsBuf = new Object[4]; // param order: x, y, z, val

        for (int i = 0; i < 10_000; i++) {
            double x = (i % 100) * 0.5 - 25.0;
            double y = 64.0 + (i % 17) * 0.25;
            double z = (i / 100) * 0.75;
            int val = (i * 7 + 3) % 97 - 40;

            VanillaReferenceInterpreter.ExecResult ir = interp.execute(
                    fnId, interpWorld, interpExec, 0, 0, 0, 0, 0,
                    "minecraft:overworld", AnchorKind.FEET,
                    Map.of("x", x, "y", y, "z", z, "val", val),
                    VanillaReferenceInterpreter.ExecConfig.VANILLA_DEFAULT);

            argsBuf[0] = x;
            argsBuf[1] = y;
            argsBuf[2] = z;
            argsBuf[3] = val;
            state.reset(65536, 65536, false);
            jit.executeMacro(fnId, state, jitWorld, jitExec, 0, 0, 0, 0, 0, argsBuf);

            assertTrue(state.hasReturned && state.returnSuccess);
            assertEquals(ir.returnValue(), state.returnValue);
        }

        // Bit-for-bit identical after all 10,000 distinct dynamic calls!
        interpWorld.assertEquivalentTo(jitWorld);
    }

    @Test
    void storageBackedStructuredMacroCallAndDynamicMacroFallbackMatchVanilla() {
        IrPack pack = new McFunctionParser.PackSourceBuilder()
                .dummyObjective("m")
                .function("demo:worker", """
                        $scoreboard players add #acc m $(delta)
                        $return $(delta)
                        """)
                .function("demo:dyn", """
                        $execute $(cmd)
                        """)
                .function("demo:driver", """
                        data modify storage demo:args p set value {delta:42}
                        execute store result score #ret1 m run function demo:worker with storage demo:args p
                        data modify storage demo:args d set value {cmd:"run scoreboard players add #acc m 8"}
                        function demo:dyn with storage demo:args d
                        """)
                .build();

        assertEquals(FunctionKind.STRUCTURED_MACRO, pack.function(ResourceId.parse("demo:worker")).kind());
        assertEquals(FunctionKind.DYNAMIC_MACRO, pack.function(ResourceId.parse("demo:dyn")).kind());

        MockWorld interpWorld = new MockWorld();
        MockEntity interpExec = interpWorld.spawnEntity("minecraft:player", "Bob", 0, 64, 0);
        MockWorld jitWorld = interpWorld.deepCopy();
        MockEntity jitExec = jitWorld.allEntities().get(0);

        ResourceId driver = ResourceId.parse("demo:driver");
        new VanillaReferenceInterpreter(pack).execute(
                driver, interpWorld, interpExec, 0, 64, 0, 0, 0, VanillaReferenceInterpreter.ExecConfig.VANILLA_DEFAULT);

        TieredJitEngine jit = new TieredJitEngine(pack, MockRuntimeOps.abiSpec(),
                IrPassPipeline.allEnabled(), true, McfBytecodeCompiler.DEFAULT_SPLIT_BUDGET_BYTES, 1, true);
        jit.compileNow(driver);
        jit.compileNow(ResourceId.parse("demo:worker"));
        JitExecState state = new JitExecState();
        jit.execute(driver, state, jitWorld, jitExec, 0, 64, 0, 0, 0);

        interpWorld.assertEquivalentTo(jitWorld);
        assertEquals(50, jitWorld.getScore("#acc", "m"));
        assertEquals(42, jitWorld.getScore("#ret1", "m"));
    }
}
