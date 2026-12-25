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
 * Verifies Milestone 2 high-frequency real-world command support:
 * <ul>
 *   <li>Non-mutating {@code particle}/{@code playsound}/{@code tellraw}/{@code title} inside raycast
 *       and animation loops NOT blocking {@code SlotPromotion}, {@code TailLoop}, or {@code EntityFieldBatchWrite}</li>
 *   <li>{@code execute on <relation>} ({@code vehicle}, {@code passengers}, {@code owner}, {@code attacker}, etc.)</li>
 *   <li>{@code execute if/unless items <entity|block>}</li>
 *   <li>{@code @n} nearest-entity selector, {@code scoreboard players enable}, {@code if loaded}, {@code if dimension},
 *       and mixed known+residual {@code data merge entity} batching</li>
 * </ul>
 */
class VisualAudioAndRealWorldCmdsTest {

    @Test
    void particleAndPlaysoundInsideRaycastAndAnimationDoNotBreakPromotionTailLoopOrBatching() {
        IrPack pack = new McFunctionParser.PackSourceBuilder()
                .dummyObjective("ray")
                .function("demo:ray_particle", """
                        scoreboard players add #steps ray 1
                        particle minecraft:flame ~ ~ ~ 0 0 0 0 1
                        execute if block ~ ~ ~ minecraft:stone run scoreboard players set #hit ray 1
                        execute if score #hit ray matches 1 run playsound minecraft:entity.experience_orb.pickup master @a ~ ~ ~ 1 1
                        execute if score #hit ray matches 1 run return 1
                        execute if score #steps ray matches ..199 positioned ^ ^ ^0.25 run function demo:ray_particle
                        """)
                .function("demo:anim_particle", """
                        execute as @e[type=item_display,tag=bone] at @s run data modify entity @s NoGravity set value 1b
                        execute as @e[type=item_display,tag=bone] at @s run particle minecraft:end_rod ~ ~ ~ 0 0 0 0 1
                        execute as @e[type=item_display,tag=bone] at @s run data modify entity @s Invulnerable set value 1b
                        """)
                .build();

        ResourceId rayId = ResourceId.parse("demo:ray_particle");
        ResourceId animId = ResourceId.parse("demo:anim_particle");

        TieredJitEngine jit = new TieredJitEngine(pack, MockRuntimeOps.abiSpec(),
                IrPassPipeline.allEnabled(), true, McfBytecodeCompiler.DEFAULT_SPLIT_BUDGET_BYTES, 1, true);
        jit.compileNow(rayId);
        jit.compileNow(animId);
        HiddenClassLoader.verifyBytecode(jit.compiledArtifact(rayId).bytecode());
        HiddenClassLoader.verifyBytecode(jit.compiledArtifact(animId).bytecode());

        // 1. Raycast with `particle` + `playsound`: MUST still form generic Loop, Layer-2 CfgLicmPass hoist step, and promote scores!
        boolean hasLoop = jit.currentPack().function(rayId).body().ops().stream()
                .anyMatch(op -> op instanceof IrOp.Loop);
        assertTrue(hasLoop, "Expected TailRecToLoopPass to form generic IrOp.Loop");
        com.mcfjit.ir.lower.LoweredFunction rayLowered = jit.compiledArtifact(rayId).lowered();
        long hoistedLocalDirs = rayLowered.blocks().stream().flatMap(b -> b.instructions().stream())
                .filter(i -> i instanceof com.mcfjit.ir.lower.LoweredInst.WriteStateInst ws
                        && ws.target() instanceof StateLoc.Local
                        && ws.value() instanceof Expr.LocalDir)
                .count();
        assertEquals(3, hoistedLocalDirs, "Expected Layer-2 CfgLicmPass to hoist dx/dy/dz LocalDir before Loop");
        assertFalse(rayLowered.containsOpaqueBarrier(),
                "particle/playsound must NOT be treated as opaque world barriers!");

        MockWorld rw1 = new MockWorld();
        rw1.spawnEntity("minecraft:player", "P", 0.5, 64.5, 0.5);
        rw1.setScore("#steps", "ray", 0);
        rw1.setScore("#hit", "ray", 0);
        rw1.setBlock(0, 64, 10, "minecraft:stone");
        MockWorld rw2 = rw1.deepCopy();

        new VanillaReferenceInterpreter(pack).execute(rayId, rw1, rw1.allEntities().get(0), 0.5, 64.5, 0.5, 0, 0,
                VanillaReferenceInterpreter.ExecConfig.VANILLA_DEFAULT);

        rw2.resetPerfCounters();
        jit.execute(rayId, new JitExecState(), rw2, rw2.allEntities().get(0), 0.5, 64.5, 0.5, 0, 0);
        rw1.assertEquivalentTo(rw2);
        assertEquals(39, rw2.getScore("#steps", "ray"));
        assertTrue(rw2.scoreMapAccessCount() <= 8,
                "Expected <= 8 scoreboard map accesses despite 39 particle calls inside TailLoop, got: " + rw2.scoreMapAccessCount());

        // 2. Animation with `particle` between two field writes: MUST fuse ForEachEntity AND eliminate redundant ENTITY_SYNC!
        IrOp.ForEachEntity animFork = jit.currentPack().function(animId).body().ops().stream()
                .filter(op -> op instanceof IrOp.ForEachEntity)
                .map(op -> (IrOp.ForEachEntity) op)
                .findFirst()
                .orElseThrow(() -> new AssertionError("Expected fused ForEachEntity"));
        assertFalse(jit.snapshotAnalysis().requiresSnapshot(animFork));
        com.mcfjit.ir.lower.LoweredFunction animLowered = jit.compiledArtifact(animId).lowered();
        long syncsInAnim = animLowered.blocks().stream().flatMap(b -> b.instructions().stream())
                .filter(i -> i instanceof com.mcfjit.ir.lower.LoweredInst.IntrinsicInst ins && ins.desc() == OpRegistry.ENTITY_SYNC)
                .count();
        long visualInAnim = animLowered.blocks().stream().flatMap(b -> b.instructions().stream())
                .filter(i -> i instanceof com.mcfjit.ir.lower.LoweredInst.IntrinsicInst ins && ins.desc() == OpRegistry.PARTICLE)
                .count();
        assertEquals(1, syncsInAnim, "Layer-2 CfgFenceElimPass should coalesce 2 ENTITY_SYNCs across particle into 1");
        assertEquals(1, visualInAnim, "Expected 1 VISUAL_AUDIO intrinsic in fused loop");

        MockWorld aw1 = new MockWorld();
        aw1.spawnEntity("minecraft:player", "P", 0, 64, 0);
        for (int i = 0; i < 8; i++) aw1.spawnEntity("minecraft:item_display", "b" + i, i, 64, 0, "bone");
        MockWorld aw2 = aw1.deepCopy();

        new VanillaReferenceInterpreter(pack).execute(animId, aw1, aw1.allEntities().get(0), 0, 64, 0, 0, 0,
                VanillaReferenceInterpreter.ExecConfig.VANILLA_DEFAULT);
        aw2.resetPerfCounters();
        jit.execute(animId, new JitExecState(), aw2, aw2.allEntities().get(0), 0, 64, 0, 0, 0);
        aw1.assertEquivalentTo(aw2);
        assertEquals(1, aw2.allEntities().get(1).dirtySyncCount(), "Expected 1 batched dirty sync across particle!");
    }

    @Test
    void executeOnRelationsItemsNearestEntityEnableAndDataMergeBatchMatchVanilla() {
        IrPack pack = new McFunctionParser.PackSourceBuilder()
                .dummyObjective("rw")
                .function("demo:real_world", """
                        # 1. execute on relations (vehicle, passengers, owner, missing attacker)
                        execute on vehicle run scoreboard players add @s rw 10
                        execute on passengers run scoreboard players add #pass_cnt rw 1
                        execute on owner run tag @s add owned_check
                        scoreboard players set #no_atk rw 99
                        execute store success score #no_atk rw on attacker run scoreboard players set #never rw 1

                        # 2. execute if/unless items (entity wildcard + block container)
                        execute if items entity @s armor.* minecraft:carved_pumpkin run scoreboard players set #has_pumpkin rw 1
                        execute unless items entity @s weapon.mainhand minecraft:diamond_sword run scoreboard players set #no_sword rw 1
                        execute store result score #chest_arrows rw if items block 2 64 0 container.* minecraft:arrow

                        # 3. @n nearest entity + mixed known & residual `data merge entity` batching!
                        data merge entity @n[type=shulker] {Glowing:1b,Invulnerable:1b,NoAI:0b,CustomPhase:3}

                        # 4. scoreboard players enable + if loaded + if dimension
                        scoreboard players enable @s hub_trigger
                        execute if loaded 0 64 0 if dimension minecraft:overworld run scoreboard players set #env_ok rw 1
                        execute if loaded 1000 64 0 run scoreboard players set #unloaded_hit rw 1
                        """)
                .build();

        ResourceId fnId = ResourceId.parse("demo:real_world");

        MockWorld w1 = new MockWorld();
        MockEntity player = w1.spawnEntity("minecraft:player", "Alice", 0, 64, 0);
        MockEntity boat = w1.spawnEntity("minecraft:boat", "Boat1", 0, 64, 0);
        MockEntity pass1 = w1.spawnEntity("minecraft:villager", "V1", 0, 64, 0);
        MockEntity pass2 = w1.spawnEntity("minecraft:villager", "V2", 0, 64, 0);
        MockEntity owner = w1.spawnEntity("minecraft:player", "Owner", 5, 64, 0);
        MockEntity shulkerFar = w1.spawnEntity("minecraft:shulker", "ShulkerFar", 20, 64, 0);
        MockEntity shulkerNear = w1.spawnEntity("minecraft:shulker", "ShulkerNear", 3, 64, 0);

        player.setVehicle(boat);
        player.addPassenger(pass1);
        player.addPassenger(pass2);
        player.setOwner(owner);
        player.setItemSlot("armor.head", "minecraft:carved_pumpkin");
        w1.setBlockItemSlot(2, 64, 0, "container.0", "minecraft:arrow");
        w1.setBlockItemSlot(2, 64, 0, "container.5", "minecraft:arrow");
        w1.setBlockItemSlot(2, 64, 0, "container.6", "minecraft:apple");
        w1.setChunkLoaded(1000 >> 4, 0, false);

        MockWorld w2 = w1.deepCopy();

        new VanillaReferenceInterpreter(pack).execute(fnId, w1, player, 0, 64, 0, 0, 0,
                VanillaReferenceInterpreter.ExecConfig.VANILLA_DEFAULT);

        TieredJitEngine jit = new TieredJitEngine(pack, MockRuntimeOps.abiSpec(),
                IrPassPipeline.allEnabled(), true, McfBytecodeCompiler.DEFAULT_SPLIT_BUDGET_BYTES, 1, true);
        jit.compileNow(fnId);
        HiddenClassLoader.verifyBytecode(jit.compiledArtifact(fnId).bytecode());

        // Verify `data merge entity @n[type=shulker] {...}` resolves entity once, emits 4 field writes (Glowing+Invulnerable+NoAI+CUSTOM_MERGE) + 1 ENTITY_LOCAL_SYNC after Layer-2 CfgFenceElimPass!
        com.mcfjit.ir.lower.LoweredFunction lowered = jit.compiledArtifact(fnId).lowered();
        long entityLocalWrites = lowered.blocks().stream().flatMap(b -> b.instructions().stream())
                .filter(i -> i instanceof com.mcfjit.ir.lower.LoweredInst.WriteStateInst ws
                        && ws.target() instanceof StateLoc.EntityField ef
                        && ef.entity() instanceof EntityRef.EntityLocal)
                .count();
        long entityLocalSyncs = lowered.blocks().stream().flatMap(b -> b.instructions().stream())
                .filter(i -> i instanceof com.mcfjit.ir.lower.LoweredInst.IntrinsicInst ins
                        && ins.desc() == OpRegistry.ENTITY_LOCAL_SYNC)
                .count();
        assertEquals(4, entityLocalWrites, "Expected Glowing+Invulnerable+NoAI+CUSTOM_MERGE writes on resolved @n[type=shulker]");
        assertEquals(1, entityLocalSyncs, "Expected single ENTITY_LOCAL_SYNC fence after all 4 writes");

        w2.resetPerfCounters();
        jit.execute(fnId, new JitExecState(), w2, w2.allEntities().get(0), 0, 64, 0, 0, 0);

        w1.assertEquivalentTo(w2);
        assertEquals(10, w2.getScore("Boat1", "rw"));
        assertEquals(2, w2.getScore("#pass_cnt", "rw"));
        assertTrue(w2.entityById(owner.id()).hasTag("owned_check"));
        // MC 1.20.3+ BuildContexts.execute: empty `on attacker` fork drops all sources and does NOT fire outer `execute store`
        assertEquals(99, w2.getScore("#no_atk", "rw"));
        assertEquals(1, w2.getScore("#has_pumpkin", "rw"));
        assertEquals(1, w2.getScore("#no_sword", "rw"));
        assertEquals(2, w2.getScore("#chest_arrows", "rw"));

        // Verify @n picked ShulkerNear (NOT ShulkerFar!) and applied all 4 keys in 1 dirty sync!
        MockEntity nearAfter = w2.entityById(shulkerNear.id());
        MockEntity farAfter = w2.entityById(shulkerFar.id());
        assertTrue(nearAfter.glowing() && nearAfter.invulnerable());
        assertEquals(new NbtValue.NbtInt(3), nearAfter.customData().get("CustomPhase"));
        assertEquals(1, nearAfter.dirtySyncCount(), "Expected single batched dirty sync on @n[type=shulker]");
        assertFalse(farAfter.glowing());

        assertTrue(w2.isTriggerEnabled("Alice", "hub_trigger"));
        assertEquals(1, w2.getScore("#env_ok", "rw"));
        assertFalse(w2.hasScore("#unloaded_hit", "rw"));
    }

    private static int countOpsRecursive(Region region, java.util.function.Predicate<IrOp> pred) {
        int n = 0;
        for (IrOp op : region.ops()) {
            if (pred.test(op)) n++;
            for (Region child : op.childRegions()) n += countOpsRecursive(child, pred);
        }
        return n;
    }
}
