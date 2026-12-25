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

import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies entity animation workloads:
 * <ul>
 *   <li>{@code ForkScope(@e[type=item_display,tag=bone], atEntity=true)} + 4 fused field mutations
 *       into {@code EntityFieldBatchWrite} (4x fewer dirty syncs!)</li>
 *   <li>{@code snapshotRequired=false} zero-allocation bucket iteration</li>
 *   <li>{@code snapshotRequired=true} safe snapshotting when body alters tags matching selector</li>
 *   <li>Negative test confirming {@code ForkScopeFusionPass} REJECTS unsafe fusion when body mutates tags</li>
 * </ul>
 */
class EntityAnimationBatchTest {

    private MockWorld createBoneWorld(int boneCount) {
        MockWorld w = new MockWorld();
        w.spawnEntity("minecraft:player", "Animator", 0, 64, 0);
        for (int i = 0; i < boneCount; i++) {
            w.spawnEntity("minecraft:item_display", "bone_" + i, i * 0.5, 64.0, 0.0, "bone");
        }
        // Decoy entities that should not match
        w.spawnEntity("minecraft:item_display", "decoy_display", 5, 64, 5, "other");
        w.spawnEntity("minecraft:armor_stand", "decoy_stand", 5, 64, 5, "bone");
        return w;
    }

    @Test
    void fusedBoneAnimationMatchesVanillaWith4xFewerDirtySyncsAndZeroSnapshots() {
        IrPack pack = new McFunctionParser.PackSourceBuilder()
                .function("demo:animate_bones", """
                        execute as @e[type=item_display,tag=bone] at @s run data modify entity @s transformation.translation set value [0.25,1.5,-0.5]
                        execute as @e[type=item_display,tag=bone] at @s run data modify entity @s interpolation_duration set value 4
                        execute as @e[type=item_display,tag=bone] at @s run data modify entity @s NoGravity set value 1b
                        execute as @e[type=item_display,tag=bone] at @s run data modify entity @s Invulnerable set value 1b
                        """)
                .build();

        ResourceId fnId = ResourceId.parse("demo:animate_bones");
        MockWorld interpWorld = createBoneWorld(64);
        MockWorld jitWorld = interpWorld.deepCopy();

        // Run unoptimized interpreter
        new VanillaReferenceInterpreter(pack).execute(
                fnId, interpWorld, interpWorld.allEntities().get(0), 0, 64, 0, 0, 0,
                VanillaReferenceInterpreter.ExecConfig.VANILLA_DEFAULT);

        // Run optimized JIT
        TieredJitEngine jit = new TieredJitEngine(pack, MockRuntimeOps.abiSpec(),
                IrPassPipeline.allEnabled(), true, McfBytecodeCompiler.DEFAULT_SPLIT_BUDGET_BYTES, 1, true);
        jit.compileNow(fnId);
        HiddenClassLoader.verifyBytecode(jit.compiledArtifact(fnId).bytecode());

        // Confirm IR fused 4 ForEachEntity -> 1 ForEachEntity (snapshot=false via SnapshotAnalysis) + 4 writes,
        // AND Layer-2 CfgFenceElimPass + CfgDsePass coalesced 4 ENTITY_SYNCs -> 1 and pruned dead `at @s` Ctx writes!
        IrFunction optFn = jit.currentPack().function(fnId);
        assertEquals(1, optFn.body().ops().size());
        IrOp.ForEachEntity fork = assertInstanceOf(IrOp.ForEachEntity.class, optFn.body().ops().get(0));
        assertFalse(jit.snapshotAnalysis().requiresSnapshot(fork));
        com.mcfjit.ir.lower.LoweredFunction lowered = jit.compiledArtifact(fnId).lowered();
        boolean hasDeadPos = lowered.blocks().stream().flatMap(b -> b.instructions().stream())
                .anyMatch(i -> i instanceof com.mcfjit.ir.lower.LoweredInst.WriteStateInst ws
                        && ws.target() instanceof StateLoc.Ctx c && c.slot() != StateLoc.CtxSlot.EXECUTOR);
        assertFalse(hasDeadPos, "5D liveness + Layer-2 CfgDsePass must prune dead `at @s` when writes don't read POS/ROT/DIM");
        long fieldWrites = lowered.blocks().stream().flatMap(b -> b.instructions().stream())
                .filter(i -> i instanceof com.mcfjit.ir.lower.LoweredInst.WriteStateInst ws
                        && ws.target() instanceof StateLoc.EntityField)
                .count();
        long syncs = lowered.blocks().stream().flatMap(b -> b.instructions().stream())
                .filter(i -> i instanceof com.mcfjit.ir.lower.LoweredInst.IntrinsicInst intr && intr.desc().isFence())
                .count();
        assertEquals(4, fieldWrites);
        assertEquals(1, syncs, "Layer-2 CfgFenceElimPass must reduce 4 ENTITY_SYNCs to 1!");

        jitWorld.resetPerfCounters();
        JitExecState state = new JitExecState();
        jit.execute(fnId, state, jitWorld, jitWorld.allEntities().get(0), 0, 64, 0, 0, 0);

        // Bit-for-bit identical world state!
        interpWorld.assertEquivalentTo(jitWorld);

        // Verify zero snapshot allocations in JIT and 1 dirtySync per bone (vs 4 in interpreter!)
        assertEquals(0, jitWorld.snapshotAllocCount(), "Expected zero snapshot allocations for safe bucket iteration");
        for (int i = 1; i <= 64; i++) {
            assertEquals(4, interpWorld.allEntities().get(i).dirtySyncCount());
            assertEquals(1, jitWorld.allEntities().get(i).dirtySyncCount());
        }
    }

    @Test
    void liveAtEntityForkMergesAtEntityTrueAndBatchesFields() {
        IrPack pack = new McFunctionParser.PackSourceBuilder()
                .function("demo:animate_if_air", """
                        execute as @e[type=item_display,tag=bone] at @s if block ~ ~ ~ minecraft:air run data merge entity @s {NoGravity:1b,Invulnerable:1b,interpolation_duration:5}
                        """)
                .build();

        ResourceId fnId = ResourceId.parse("demo:animate_if_air");
        MockWorld interpWorld = createBoneWorld(32);
        interpWorld.setBlock(2, 64, 0, "minecraft:stone"); // bone_2 is inside stone -> skipped!
        MockWorld jitWorld = interpWorld.deepCopy();

        new VanillaReferenceInterpreter(pack).execute(
                fnId, interpWorld, interpWorld.allEntities().get(0), 0, 64, 0, 0, 0,
                VanillaReferenceInterpreter.ExecConfig.VANILLA_DEFAULT);

        TieredJitEngine jit = new TieredJitEngine(pack, MockRuntimeOps.abiSpec(),
                IrPassPipeline.allEnabled(), true, McfBytecodeCompiler.DEFAULT_SPLIT_BUDGET_BYTES, 1, true);
        jit.compileNow(fnId);
        HiddenClassLoader.verifyBytecode(jit.compiledArtifact(fnId).bytecode());

        IrOp.ForEachEntity fork = assertInstanceOf(IrOp.ForEachEntity.class, jit.currentPack().function(fnId).body().ops().get(0));
        boolean hasLivePos = fork.body().ops().stream()
                .anyMatch(op -> op instanceof IrOp.WriteState ws && ws.target().equals(StateLoc.CTX_X));
        assertTrue(hasLivePos, "Live `at @s` POS writes (read by `if block ~ ~ ~`) MUST survive DSE!");
        assertFalse(jit.snapshotAnalysis().requiresSnapshot(fork));

        jit.execute(fnId, new JitExecState(), jitWorld, jitWorld.allEntities().get(0), 0, 64, 0, 0, 0);
        interpWorld.assertEquivalentTo(jitWorld);
        assertFalse(jitWorld.allEntities().get(5).noGravity(), "bone_4 at x=2 inside stone must not be modified");
        assertTrue(jitWorld.allEntities().get(1).noGravity(), "bone_0 in air must be modified");
    }

    @Test
    void tagMutatingForkRequiresSnapshotRejectsUnsafeFusionAndMatchesVanilla() {
        IrPack pack = new McFunctionParser.PackSourceBuilder()
                .dummyObjective("cnt")
                .function("demo:tag_mutate", """
                        execute as @e[type=item_display,tag=bone] at @s run tag @s remove bone
                        execute as @e[type=item_display,tag=bone] at @s run scoreboard players add #remaining cnt 1
                        """)
                .build();

        ResourceId fnId = ResourceId.parse("demo:tag_mutate");
        MockWorld interpWorld = createBoneWorld(16);
        MockWorld jitWorld = interpWorld.deepCopy();

        new VanillaReferenceInterpreter(pack).execute(
                fnId, interpWorld, interpWorld.allEntities().get(0), 0, 64, 0, 0, 0,
                VanillaReferenceInterpreter.ExecConfig.VANILLA_DEFAULT);

        TieredJitEngine jit = new TieredJitEngine(pack, MockRuntimeOps.abiSpec(),
                IrPassPipeline.allEnabled(), true, McfBytecodeCompiler.DEFAULT_SPLIT_BUDGET_BYTES, 1, true);
        jit.compileNow(fnId);
        HiddenClassLoader.verifyBytecode(jit.compiledArtifact(fnId).bytecode());

        // Negative verification: ForEachFusionPass MUST REJECT fusion AND SnapshotAnalysis requires snapshot on loop 1!
        IrFunction optFn = jit.currentPack().function(fnId);
        assertEquals(2, optFn.body().ops().size(), "Unsafe fusion across tag-mutating ForEachEntity MUST be rejected!");
        IrOp.ForEachEntity first = assertInstanceOf(IrOp.ForEachEntity.class, optFn.body().ops().get(0));
        assertTrue(jit.snapshotAnalysis().requiresSnapshot(first), "Loop mutating tag=bone MUST snapshot entity list!");

        jitWorld.resetPerfCounters();
        JitExecState state = new JitExecState();
        jit.execute(fnId, state, jitWorld, jitWorld.allEntities().get(0), 0, 64, 0, 0, 0);

        interpWorld.assertEquivalentTo(jitWorld);
        assertTrue(jitWorld.snapshotAllocCount() >= 1, "Snapshot must have been allocated");
        // All 16 item_displays had tag 'bone' removed cleanly (none skipped due to live mutation!), so #remaining == 0 (unset)
        assertFalse(jitWorld.hasScore("#remaining", "cnt"));
        for (int i = 1; i <= 16; i++) {
            assertFalse(jitWorld.allEntities().get(i).hasTag("bone"));
        }
    }
}
