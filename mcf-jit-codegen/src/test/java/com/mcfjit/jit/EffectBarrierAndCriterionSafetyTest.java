package com.mcfjit.jit;

import com.mcfjit.ir.interp.MockWorld;
import com.mcfjit.ir.interp.VanillaReferenceInterpreter;
import com.mcfjit.ir.lower.LoweredFunction;
import com.mcfjit.ir.lower.LoweredInst;
import com.mcfjit.ir.model.AnchorKind;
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

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies effect barrier soundness:
 * <ul>
 *   <li>{@code OpaqueCmd} forces {@code SlotFlush} + {@code CtxMaterialize} BEFORE invocation
 *       and {@code SlotLoad} AFTER invocation (bidirectional visibility when opaque command reads
 *       context/scores AND mutates scores!)</li>
 *   <li>Non-dummy {@code criterion} objectives are strictly NEVER promoted to JVM locals</li>
 * </ul>
 */
class EffectBarrierAndCriterionSafetyTest {

    @Test
    void opaqueBarrierFlushesPromotedSlotsMaterializes5dContextAndReloadsMutations() {
        IrPack pack = new McFunctionParser.PackSourceBuilder()
                .dummyObjective("tmp")
                .criterionObjective("jumps")
                .function("demo:barrier_fn", """
                        scoreboard players set #x tmp 10
                        scoreboard players add #x tmp 5
                        scoreboard players set #p jumps 3
                        execute positioned 10.5 70.0 -4.25 rotated 90 15 anchored eyes in minecraft:the_nether run custom_opaque_probe
                        scoreboard players add #x tmp 1
                        scoreboard players add #p jumps 2
                        """)
                .build();

        ResourceId fnId = ResourceId.parse("demo:barrier_fn");

        // OpaqueHandler asserts it observes flushed #x == 15 AND exact materialized 5D context,
        // and mutates #x -> 100 and #p jumps -> 50 to prove SlotLoad reloads #x after barrier!
        MockWorld.OpaqueHandler handler = (w, rec) -> {
            assertEquals("custom_opaque_probe", rec.rawText());
            assertEquals(15, w.getScore("#x", "tmp"), "Promoted #x MUST be flushed before OpaqueCmd!");
            assertEquals(3, w.getScore("#p", "jumps"));
            // Vanilla `execute positioned 10.5 70.0 -4.25 ... in minecraft:the_nether` scales X/Z by Overworld->Nether (1/8)
            assertEquals(10.5 / 8.0, rec.x());
            assertEquals(70.0, rec.y());
            assertEquals(-4.25 / 8.0, rec.z());
            assertEquals(90.0f, rec.yaw());
            assertEquals(15.0f, rec.pitch());
            assertEquals(AnchorKind.EYES, rec.anchor());
            assertEquals("minecraft:the_nether", rec.dimension());
            // Mutate scores inside the opaque world action
            w.setScore("#x", "tmp", 100);
            w.setScore("#p", "jumps", 50);
            return new int[]{1, 1};
        };

        MockWorld interpWorld = new MockWorld();
        interpWorld.spawnEntity("minecraft:player", "Alice", 0, 64, 0);
        interpWorld.markCriterionObjective("jumps");
        interpWorld.setOpaqueHandler(handler);
        MockWorld jitWorld = interpWorld.deepCopy();

        new VanillaReferenceInterpreter(pack).execute(
                fnId, interpWorld, interpWorld.allEntities().get(0), 0, 64, 0, 0, 0,
                VanillaReferenceInterpreter.ExecConfig.VANILLA_DEFAULT);

        TieredJitEngine jit = new TieredJitEngine(pack, MockRuntimeOps.abiSpec(),
                IrPassPipeline.allEnabled(), true, McfBytecodeCompiler.DEFAULT_SPLIT_BUDGET_BYTES, 1, true);
        jit.compileNow(fnId);
        HiddenClassLoader.verifyBytecode(jit.compiledArtifact(fnId).bytecode());

        // Inspect LoweredCFG: `tmp` promoted, `jumps` (criterion) strictly NOT promoted!
        LoweredFunction lf = jit.compiledArtifact(fnId).lowered();
        List<String> promotedObjs = lf.promotedSlots().stream().map(p -> p.objective()).toList();
        assertEquals(List.of("tmp"), promotedObjs, "Criterion objective 'jumps' MUST NOT be promoted!");
        assertTrue(lf.hasInstOfType(LoweredInst.SlotFlush.class));
        assertTrue(lf.hasInstOfType(LoweredInst.CtxMaterialize.class));
        assertTrue(lf.hasInstOfType(LoweredInst.SlotLoad.class));

        jit.execute(fnId, new JitExecState(), jitWorld, jitWorld.allEntities().get(0), 0, 64, 0, 0, 0);

        interpWorld.assertEquivalentTo(jitWorld);
        assertEquals(101, jitWorld.getScore("#x", "tmp"), "Post-barrier add must see opaque mutation 100 + 1 = 101");
        assertEquals(52, jitWorld.getScore("#p", "jumps"), "Criterion objective must reflect 50 + 2 = 52");
    }
}
