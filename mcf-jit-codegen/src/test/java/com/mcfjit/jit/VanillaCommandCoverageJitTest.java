package com.mcfjit.jit;

import com.mcfjit.ir.interp.MockEntity;
import com.mcfjit.ir.interp.MockWorld;
import com.mcfjit.ir.interp.VanillaReferenceInterpreter;
import com.mcfjit.ir.model.*;
import com.mcfjit.ir.parser.McFunctionParser;
import com.mcfjit.ir.pass.IrPassPipeline;
import com.mcfjit.jit.abi.JitExecState;
import com.mcfjit.jit.abi.RuntimeAbiSpec;
import com.mcfjit.jit.codegen.HiddenClassLoader;
import com.mcfjit.jit.codegen.McfBytecodeCompiler;
import com.mcfjit.jit.codegen.TieredJitEngine;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * End-to-end differential equivalence (JIT bytecode vs {@link VanillaReferenceInterpreter})
 * + {@code CheckClassAdapter} verification for Track 2B Vanilla MC 1.21.11 commands &amp; {@code execute} subclauses.
 */
class VanillaCommandCoverageJitTest {

    @Test
    void group1DataTeleportTagMacroAndScoreboardMatchVanillaAndCoalesceFences() {
        IrPack pack = new McFunctionParser.PackSourceBuilder()
                .dummyObjective("out")
                .dummyObjective("trig")
                .functionTag("demo:hooks", "demo:hook_a", "demo:hook_b")
                .function("demo:hook_a", "$scoreboard players add #hook out $(v)")
                .function("demo:hook_b", "$scoreboard players add #hook out $(v)")
                .function("demo:anim_macro", """
                        $data modify entity @s Rotation set value [$(yaw)f,$(pitch)f]
                        $data modify entity @s transformation set value [1f,0f,0f,$(tx)f,0f,1f,0f,0f,0f,0f,1f,0f,0f,0f,0f,1f]
                        """)
                .function("demo:main", """
                        stopsound @a master minecraft:entity.pig.ambient
                        say starting
                        msg @p hello
                        teammsg team hello
                        data modify entity @s {} merge value {NoGravity:1b,Silent:1b}
                        data modify entity @s Rotation set from entity @e[tag=ref,limit=1] Rotation
                        data modify storage demo:s copied set from block 2 64 2 info
                        data modify storage demo:s sliced set string storage demo:s text 1 -1
                        data modify storage demo:s list set value [10,30]
                        data modify storage demo:s list insert 1 value 20
                        data modify storage demo:s cmd set value "function demo:x {k:$(k)}"
                        tp @e[tag=mover,limit=1] @e[tag=ref,limit=1]
                        tp @e[tag=facer,limit=1] 0 64 0 facing 10 64 0
                        rotate @e[tag=rotter,limit=1] facing entity @e[tag=ref,limit=1] eyes
                        function #demo:hooks {v:5}
                        function #demo:hooks with storage demo:s args
                        function #demo:hooks with block 2 64 2 bargs
                        function demo:anim_macro {yaw:45.0,pitch:15.0,tx:3.5}
                        scoreboard players set #x out 100
                        scoreboard players set #y out 200
                        scoreboard players reset * out
                        scoreboard players set #after out 7
                        scoreboard players enable @s trig
                        execute store result score #trig_res out run trigger trig add 11
                        """)
                .build();

        MockWorld interpW = new MockWorld();
        MockEntity self = interpW.spawnEntity("minecraft:armor_stand", "Self", 0, 64, 0, "self");
        MockEntity ref = interpW.spawnEntity("minecraft:armor_stand", "Ref", 5, 64, 5, "ref");
        ref.setRot(90.0f, -30.0f);
        interpW.spawnEntity("minecraft:armor_stand", "Mover", 1, 64, 1, "mover");
        interpW.spawnEntity("minecraft:armor_stand", "Facer", 2, 64, 2, "facer");
        interpW.spawnEntity("minecraft:armor_stand", "Rotter", 0, 64, 0, "rotter");

        NbtValue.NbtCompound blk = new NbtValue.NbtCompound();
        blk.put("info", new NbtValue.NbtString("chest_val"));
        NbtValue.NbtCompound bargs = new NbtValue.NbtCompound();
        bargs.put("v", new NbtValue.NbtInt(3));
        blk.put("bargs", bargs);
        interpW.setBlockData(2, 64, 2, blk);

        interpW.setStoragePath(ResourceId.parse("demo:s"), CompiledPath.parse("text"), new NbtValue.NbtString("ABCDEF"));
        NbtValue.NbtCompound sargs = new NbtValue.NbtCompound();
        sargs.put("v", new NbtValue.NbtInt(2));
        interpW.setStoragePath(ResourceId.parse("demo:s"), CompiledPath.parse("args"), sargs);

        MockWorld jitW = interpW.deepCopy();

        TieredJitEngine jit = new TieredJitEngine(pack, RuntimeAbiSpec.forMock(),
                IrPassPipeline.allEnabled(), true, McfBytecodeCompiler.DEFAULT_SPLIT_BUDGET_BYTES, 1, true);
        ResourceId mainId = ResourceId.parse("demo:main");
        jit.compileNow(mainId);
        jit.compileNow(ResourceId.parse("demo:anim_macro"));
        HiddenClassLoader.verifyBytecode(jit.compiledArtifact(mainId).bytecode());
        HiddenClassLoader.verifyBytecode(jit.compiledArtifact(ResourceId.parse("demo:anim_macro")).bytecode());

        new VanillaReferenceInterpreter(pack).execute(mainId, interpW, interpW.allEntities().get(0),
                0, 64, 0, 0, 0, VanillaReferenceInterpreter.ExecConfig.VANILLA_DEFAULT);

        jitW.resetPerfCounters();
        JitExecState state = new JitExecState();
        jit.execute(mainId, state, jitW, jitW.allEntities().get(0), 0, 64, 0, 0, 0);

        interpW.assertEquivalentTo(jitW);
        assertEquals("BCDE", jitW.getStoragePath(ResourceId.parse("demo:s"), CompiledPath.parse("sliced")).asString());
        assertEquals(20, jitW.getStoragePath(ResourceId.parse("demo:s"), CompiledPath.parse("list[1]")).asInt());
        assertEquals("function demo:x {k:$(k)}", jitW.getStoragePath(ResourceId.parse("demo:s"), CompiledPath.parse("cmd")).asString());
        assertEquals(11, jitW.getScore("#trig_res", "out"));
        assertEquals(7, jitW.getScore("#after", "out"));
        assertFalse(jitW.hasScore("#x", "out"));
        assertEquals(45.0f, jitW.allEntities().get(0).yaw());
        assertEquals(15.0f, jitW.allEntities().get(0).pitch());
        assertEquals(16, jitW.allEntities().get(0).displayTransformation().length);
        assertEquals(3.5, jitW.allEntities().get(0).displayTransformation()[3]);
    }

    @Test
    void group2ExecuteSubclausesMatchVanillaBitForBit() {
        IrPack pack = new McFunctionParser.PackSourceBuilder()
                .dummyObjective("res")
                .function("demo:exec_all", """
                        execute facing 10 64 0 run tp @s ~ ~ ~ ~ ~
                        execute facing entity @e[tag=tgt,limit=1] eyes run tp @s ^ ^ ^1
                        execute positioned 4 0 4 positioned over world_surface run setblock ~ ~ ~ minecraft:torch
                        execute positioned 1000 0 1000 positioned over world_surface run scoreboard players set #unloaded res 99
                        execute if biome 0 64 0 minecraft:desert run scoreboard players set #b1 res 1
                        execute if biome 0 64 0 #demo:dry run scoreboard players set #b2 res 1
                        execute unless biome 0 64 0 minecraft:plains run scoreboard players set #b3 res 1
                        execute store result score #blk_all res if blocks 0 64 0 1 64 0 10 64 0 all
                        execute store result score #blk_mask res if blocks 0 64 0 1 64 0 20 64 0 masked
                        execute if data block 5 64 5 counter run scoreboard players set #has_bd res 1
                        execute store result block 5 64 5 stored int 2 run scoreboard players get #blk_all res
                        execute store result bossbar demo:bar value run scoreboard players get #blk_all res
                        execute store result bossbar demo:bar max run scoreboard players set #mx res 10
                        execute positioned as @e[tag=pt] run scoreboard players add #pts res 1
                        execute rotated as @e[tag=pt] run scoreboard players add #rots res 1
                        """)
                .build();

        MockWorld interpW = new MockWorld();
        interpW.spawnEntity("minecraft:armor_stand", "Exec", 0, 64, 0);
        interpW.spawnEntity("minecraft:armor_stand", "Tgt", 0, 66, 10, "tgt");
        interpW.spawnEntity("minecraft:marker", "P1", 1, 64, 1, "pt");
        interpW.spawnEntity("minecraft:marker", "P2", 2, 64, 2, "pt");
        interpW.setBlock(4, 70, 4, "minecraft:stone"); // world_surface at (4,4) = 71!
        interpW.setChunkLoaded(1000 >> 4, 1000 >> 4, false);
        interpW.setBiome(0, 64, 0, "minecraft:desert");
        interpW.defineBiomeTag("demo:dry", "minecraft:desert", "minecraft:badlands");
        // Blocks region test: (0,64,0)=stone, (1,64,0)=air; copy at 10,64,0 matches all; copy at 20,64,0 has stone + dirt (matches masked!)
        interpW.setBlock(0, 64, 0, "minecraft:stone");
        interpW.setBlock(10, 64, 0, "minecraft:stone");
        interpW.setBlock(20, 64, 0, "minecraft:stone");
        interpW.setBlock(21, 64, 0, "minecraft:dirt");
        NbtValue.NbtCompound bd = new NbtValue.NbtCompound();
        bd.put("counter", new NbtValue.NbtInt(7));
        interpW.setBlockData(5, 64, 5, bd);

        MockWorld jitW = interpW.deepCopy();
        TieredJitEngine jit = new TieredJitEngine(pack, RuntimeAbiSpec.forMock(),
                IrPassPipeline.allEnabled(), true, McfBytecodeCompiler.DEFAULT_SPLIT_BUDGET_BYTES, 1, true);
        ResourceId fnId = ResourceId.parse("demo:exec_all");
        jit.compileNow(fnId);
        HiddenClassLoader.verifyBytecode(jit.compiledArtifact(fnId).bytecode());

        new VanillaReferenceInterpreter(pack).execute(fnId, interpW, interpW.allEntities().get(0),
                0, 64, 0, 0, 0, VanillaReferenceInterpreter.ExecConfig.VANILLA_DEFAULT);
        JitExecState st = new JitExecState();
        jit.execute(fnId, st, jitW, jitW.allEntities().get(0), 0, 64, 0, 0, 0);

        interpW.assertEquivalentTo(jitW);
        assertEquals("minecraft:torch", jitW.getBlock(4, 71, 4));
        assertFalse(jitW.hasScore("#unloaded", "res"));
        assertEquals(1, jitW.getScore("#b1", "res"));
        assertEquals(1, jitW.getScore("#b2", "res"));
        assertEquals(1, jitW.getScore("#b3", "res"));
        assertEquals(2, jitW.getScore("#blk_all", "res"));
        assertEquals(1, jitW.getScore("#blk_mask", "res"));
        assertEquals(1, jitW.getScore("#has_bd", "res"));
        assertEquals(4, jitW.getBlockData(5, 64, 5).get("stored").asInt());
        assertEquals(2, jitW.getBossbar(ResourceId.parse("demo:bar"))[0]);
        assertEquals(10, jitW.getBossbar(ResourceId.parse("demo:bar"))[1]);
        assertEquals(2, jitW.getScore("#pts", "res"));
        assertEquals(2, jitW.getScore("#rots", "res"));
    }

    @Test
    void group3GameplayCommandsMatchVanillaAndAvoidFalseSnapshots() {
        IrPack pack = new McFunctionParser.PackSourceBuilder()
                .dummyObjective("out")
                .function("demo:later", "scoreboard players set #late out 1")
                .function("demo:gameplay", """
                        scoreboard players set #acc out 10
                        item replace entity @e[type=armor_stand,limit=1] weapon.mainhand with minecraft:iron_sword 1
                        effect give @e[type=zombie,limit=1] minecraft:speed 15 2 true
                        effect clear @e[type=zombie,limit=1] minecraft:speed
                        attribute @e[type=zombie,limit=1] minecraft:max_health base set 40.0
                        attribute @e[type=zombie,limit=1] minecraft:max_health modifier add demo:boost 10.0 add_value
                        execute store result score #attr_val out run attribute @e[type=zombie,limit=1] minecraft:max_health get 1
                        attribute @e[type=zombie,limit=1] minecraft:max_health modifier remove demo:boost
                        schedule function demo:later 2s replace
                        setblock 3 64 3 minecraft:gold_block replace
                        setblock 3 64 3 minecraft:diamond_block keep
                        execute store result score #rng1 out run random value 1..100 demo:seq
                        execute as @a run summon minecraft:marker ~ ~ ~ {Tags:["spawned"]}
                        execute store result score #cnt0 out run clear @s minecraft:apple 0
                        xp set @s 5 levels
                        xp add @s 12 points
                        execute store result score #xp_lvl out run xp query @s levels
                        execute store result score #xp_pts out run xp query @s points
                        gamemode adventure @s
                        ride @e[type=zombie,limit=1] mount @e[type=boat,limit=1]
                        ride @e[type=zombie,limit=1] dismount
                        bossbar set demo:ui max 200
                        bossbar set demo:ui value 75
                        execute store result score #bb out run bossbar get demo:ui value
                        team join blue @s
                        enchant @e[type=armor_stand,limit=1] minecraft:sharpness 3
                        execute store result score #day out run time query daytime
                        execute store result score #gt out run time query gametime
                        execute store result score #dnum out run time query day
                        damage @e[type=zombie,limit=1] 4.5 minecraft:generic
                        clear @s minecraft:apple 1
                        give @s minecraft:emerald 2
                        scoreboard players add #acc out 5
                        """)
                .build();

        MockWorld interpW = new MockWorld();
        MockEntity player = interpW.spawnEntity("minecraft:player", "Steve", 0, 64, 0);
        player.setItemSlot("inventory.0", "minecraft:apple");
        player.setItemSlot("inventory.1", "minecraft:apple");
        interpW.spawnEntity("minecraft:armor_stand", "Stand", 1, 64, 0);
        interpW.spawnEntity("minecraft:zombie", "Zomb", 2, 64, 0);
        interpW.spawnEntity("minecraft:boat", "Boat", 3, 64, 0);
        interpW.setDayTime(50000L);
        interpW.setGameTime(12345L);

        MockWorld jitW = interpW.deepCopy();
        TieredJitEngine jit = new TieredJitEngine(pack, RuntimeAbiSpec.forMock(),
                IrPassPipeline.allEnabled(), true, McfBytecodeCompiler.DEFAULT_SPLIT_BUDGET_BYTES, 1, true);
        ResourceId fnId = ResourceId.parse("demo:gameplay");
        jit.compileNow(fnId);
        HiddenClassLoader.verifyBytecode(jit.compiledArtifact(fnId).bytecode());

        new VanillaReferenceInterpreter(pack).execute(fnId, interpW, interpW.allEntities().get(0),
                0, 64, 0, 0, 0, VanillaReferenceInterpreter.ExecConfig.VANILLA_DEFAULT);

        jitW.resetPerfCounters();
        JitExecState st = new JitExecState();
        jit.execute(fnId, st, jitW, jitW.allEntities().get(0), 0, 64, 0, 0, 0);

        interpW.assertEquivalentTo(jitW);
        assertEquals(50, jitW.getScore("#attr_val", "out"));
        assertEquals("minecraft:gold_block", jitW.getBlock(3, 64, 3));
        assertEquals(2, jitW.getScore("#cnt0", "out"));
        assertEquals(5, jitW.getScore("#xp_lvl", "out"));
        assertEquals(12, jitW.getScore("#xp_pts", "out"));
        assertEquals(75, jitW.getScore("#bb", "out"));
        assertEquals(2000, jitW.getScore("#day", "out"));
        assertEquals(12345, jitW.getScore("#gt", "out"));
        assertEquals(2, jitW.getScore("#dnum", "out"));
        assertEquals(15, jitW.getScore("#acc", "out"));
        assertEquals(12385L, jitW.scheduledFunctions().get("demo:later"));
        assertTrue(jitW.getScore("#rng1", "out") >= 1 && jitW.getScore("#rng1", "out") <= 100);

        // Dedicated typed-summon zero-snapshot verification: `execute as @a run summon minecraft:marker`
        IrPack snapPack = new McFunctionParser.PackSourceBuilder()
                .function("demo:snap_test", "execute as @a run summon minecraft:marker ~ ~ ~ {Tags:[\"m\"]}")
                .build();
        TieredJitEngine snapJit = new TieredJitEngine(snapPack, RuntimeAbiSpec.forMock(),
                IrPassPipeline.allEnabled(), true, McfBytecodeCompiler.DEFAULT_SPLIT_BUDGET_BYTES, 1, true);
        ResourceId snapId = ResourceId.parse("demo:snap_test");
        snapJit.compileNow(snapId);
        MockWorld sw = new MockWorld();
        sw.spawnEntity("minecraft:player", "P1", 0, 64, 0);
        sw.spawnEntity("minecraft:player", "P2", 2, 64, 0);
        sw.resetPerfCounters();
        snapJit.execute(snapId, new JitExecState(), sw, sw.allEntities().get(0), 0, 64, 0, 0, 0);
        assertEquals(4, sw.allEntities().size());
        assertEquals(0, sw.snapshotAllocCount(), "Typed summon marker inside @a loop must not allocate snapshot!");
    }
}
