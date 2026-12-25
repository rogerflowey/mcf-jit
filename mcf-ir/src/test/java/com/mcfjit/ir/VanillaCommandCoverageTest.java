package com.mcfjit.ir;

import com.mcfjit.ir.analysis.EffectAnalyzer;
import com.mcfjit.ir.analysis.SelectorAliasAnalysis;
import com.mcfjit.ir.lower.LoweredFunction;
import com.mcfjit.ir.lower.LoweredInst;
import com.mcfjit.ir.lower.SemanticToCfgLowerer;
import com.mcfjit.ir.model.*;
import com.mcfjit.ir.parser.McFunctionParser;
import com.mcfjit.ir.pass.IrPassPipeline;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Comprehensive unit &amp; soundness tests for Track 2B Vanilla MC 1.21.11 command coverage:
 * <ul>
 *   <li>Group 1 parser &amp; lowerer fixes (VisualAudio, data modify variants, macro lists, tp/rotate facing, #tag macro, scoreboard/trigger)</li>
 *   <li>Group 2 complete non-predicate {@code execute} subclauses</li>
 *   <li>Group 3 mainstream Vanilla gameplay commands + {@code EffectSummary} callback soundness proofs</li>
 * </ul>
 */
class VanillaCommandCoverageTest {

    @Test
    void irOpStaysStrictlyTenOrthogonalOps() {
        assertEquals(10, IrOp.class.getPermittedSubclasses().length,
                "IrOp MUST remain strictly fixed at 10 orthogonal ops!");
    }

    @Test
    void group1ParserFixesLiftWithoutOpaqueOrMacroBarriers() {
        IrPack pack = new McFunctionParser.PackSourceBuilder()
                .functionTag("demo:on_hit", "demo:hit_handler")
                .function("demo:hit_handler", "$scoreboard players set #x obj $(val)")
                .function("demo:g1_plain", """
                        stopsound @a master minecraft:entity.arrow.hit
                        say checkpoint
                        me waves
                        msg @p hi
                        tell @p hi2
                        w @p hi3
                        teammsg hello team
                        tm hello team 2
                        data modify entity @s {} merge value {NoGravity:1b,Silent:1b}
                        data modify entity @s Rotation set from entity @e[tag=src,limit=1] Rotation
                        data modify storage demo:buf out set from block ~ ~ ~ Items[0]
                        data modify storage demo:buf sub set string storage demo:buf text 1 -1
                        data modify storage demo:buf ins insert 1 value 42
                        data modify storage demo:buf cmd set value "function demo:x {k:$(k)}"
                        tp @e[tag=a] @e[tag=b,limit=1]
                        tp @s 1 2 3 facing 10 20 30
                        tp @s ~ ~ ~ facing entity @p eyes
                        rotate @s facing 0 64 0
                        rotate @s facing entity @n
                        function #demo:on_hit {val:7}
                        function #demo:on_hit with storage demo:buf
                        function #demo:on_hit with block 0 64 0 args
                        scoreboard players reset * obj
                        scoreboard players reset *
                        scoreboard players display name @s obj "Score"
                        trigger my_trig
                        trigger my_trig add 3
                        trigger my_trig set 9
                        """)
                .function("demo:g1_macro", """
                        $data modify entity @s Rotation set value [$(y)f,$(p)f]
                        $data modify entity @s transformation set value [1f,0f,0f,$(tx)f,0f,1f,0f,$(ty)f,0f,0f,1f,$(tz)f,0f,0f,0f,1f]
                        """)
                .build();

        IrFunction plain = pack.function(ResourceId.parse("demo:g1_plain"));
        assertEquals(FunctionKind.PLAIN, plain.kind(), "Literal $(k) inside non-macro string MUST stay PLAIN!");
        assertEquals(0, countOp(plain.body(), OpRegistry.OPAQUE_ACTION), "Zero OPAQUE_ACTION expected in Group 1 plain function!");
        assertEquals(0, countOp(plain.body(), OpRegistry.MACRO_TEMPLATE_LINE), "Zero MACRO_TEMPLATE_LINE expected!");

        // Verify macro lists lift cleanly and Layer-2 CfgFenceElimPass coalesces 2 ENTITY_SYNCs -> 1!
        IrPack opt = IrPassPipeline.allEnabled().run(pack);
        IrFunction macro = opt.function(ResourceId.parse("demo:g1_macro"));
        assertEquals(FunctionKind.STRUCTURED_MACRO, macro.kind());
        assertEquals(0, countOp(macro.body(), OpRegistry.MACRO_TEMPLATE_LINE),
                "2-elem Rotation & 16-elem transformation macro lists MUST NOT fall back to MACRO_TEMPLATE_LINE!");
        com.mcfjit.ir.lower.LoweredFunction loweredMacro = new com.mcfjit.ir.lower.SemanticToCfgLowerer(true, true, true).lower(macro, opt);
        long syncCount = loweredMacro.blocks().stream()
                .flatMap(b -> b.instructions().stream())
                .filter(i -> i instanceof com.mcfjit.ir.lower.LoweredInst.IntrinsicInst ii && ii.desc().isFence())
                .count();
        assertEquals(1, syncCount, "Layer-2 CfgFenceElimPass must coalesce macro Rotation + transformation syncs to 1!");
    }

    @Test
    void group2ExecuteSubclausesLiftCompletelyWithoutOpaque() {
        IrPack pack = new McFunctionParser.PackSourceBuilder()
                .function("demo:g2_exec", """
                        execute facing 10 64 10 run tp @s ^ ^ ^1
                        execute facing entity @p eyes run tp @s ^ ^ ^1
                        execute positioned over world_surface run setblock ~ ~ ~ minecraft:stone
                        execute positioned over motion_blocking_no_leaves run scoreboard players set #ok obj 1
                        execute if biome ~ ~ ~ minecraft:plains run scoreboard players set #b obj 1
                        execute unless biome ~ ~ ~ #minecraft:is_ocean run scoreboard players set #b obj 2
                        execute if dimension minecraft:overworld run scoreboard players set #d obj 1
                        execute if loaded ~ ~ ~ run scoreboard players set #l obj 1
                        execute store result score #cnt obj if blocks 0 0 0 1 1 1 10 0 0 all
                        execute unless blocks 0 0 0 1 1 1 10 0 0 masked run scoreboard players set #m obj 1
                        execute if data block 0 64 0 Items[0] run scoreboard players set #bd obj 1
                        execute store result block 0 64 0 val int 1 run scoreboard players get #cnt obj
                        execute store result bossbar demo:hp value run scoreboard players get #cnt obj
                        execute store success bossbar demo:hp max run scoreboard players get #cnt obj
                        execute positioned as @e[tag=anchor] run scoreboard players add #n obj 1
                        execute rotated as @e[tag=anchor] run scoreboard players add #n obj 1
                        """)
                .build();

        IrFunction fn = pack.function(ResourceId.parse("demo:g2_exec"));
        assertEquals(FunctionKind.PLAIN, fn.kind());
        assertEquals(0, countOp(fn.body(), OpRegistry.OPAQUE_ACTION), "All non-predicate execute subclauses must lift natively!");
    }

    @Test
    void effectSummarySoundnessFlushesOnCallbackCapableAndPreservesNonBarrierCommands() {
        // 1. Callback-capable commands MUST flush & reload promoted dummy scores!
        List<String> mustFlushCommands = List.of(
                "give @s minecraft:diamond 1",
                "clear @s minecraft:diamond 5",
                "clear @s minecraft:diamond",
                "item replace entity @s weapon.mainhand with minecraft:diamond_sword",
                "effect give @s minecraft:speed 10 1",
                "effect clear @s minecraft:speed",
                "effect give @e[type=zombie] minecraft:instant_damage 1",
                "damage @e[type=zombie] 5.0",
                "ride @s mount @e[type=boat,limit=1]",
                "advancement grant @s only minecraft:story/root",
                "gamerule doDaylightCycle false"
        );
        for (String cmd : mustFlushCommands) {
            LoweredFunction lf = lowerWithPromotedScore(cmd);
            long midFlushes = countMidBodyFlushes(lf);
            assertTrue(midFlushes > 0, "SOUNDNESS VIOLATION: callback-capable command MUST flush promoted scores: " + cmd);
        }

        // 2. Proven trigger-free / non-player commands MUST NOT flush promoted dummy scores!
        List<String> mustNotFlushCommands = List.of(
                "clear @s minecraft:diamond 0",
                "item replace entity @e[type=armor_stand] armor.head with minecraft:carved_pumpkin",
                "item replace block 0 64 0 container.0 with minecraft:stone",
                "execute as @e[type=zombie] run item replace entity @s weapon.mainhand with minecraft:iron_sword",
                "execute as @e[type=zombie] run effect give @s minecraft:speed 10 1",
                "execute as @e[type=zombie] run effect clear @s",
                "execute as @e[type=zombie] run ride @s mount @e[type=boat,limit=1]",
                "ride @s dismount",
                "attribute @s minecraft:scale base set 2.0",
                "schedule function demo:later 20t replace",
                "schedule clear demo:later",
                "random value 1..100 demo:rng",
                "setblock ~ ~ ~ minecraft:stone replace",
                "fill 0 0 0 1 1 1 minecraft:stone replace",
                "clone 0 0 0 1 1 1 5 5 5",
                "summon minecraft:marker ~ ~ ~",
                "advancement revoke @s only minecraft:story/root",
                "xp add @s 5 points",
                "gamemode adventure @s",
                "bossbar set demo:hp value 50",
                "team join red @s",
                "enchant @s minecraft:sharpness 3",
                "time query daytime",
                "stopsound @s",
                "say hi",
                "data modify entity @s CustomData set value 1",
                "data modify block 0 64 0 CustomName set value '\"ok\"'"
        );
        for (String cmd : mustNotFlushCommands) {
            LoweredFunction lf = lowerWithPromotedScore(cmd);
            long midFlushes = countMidBodyFlushes(lf);
            assertEquals(0, midFlushes, "Barrier regression: non-barrier command unexpectedly flushed promoted scores: " + cmd);
        }

        // 3. Advancement grant MUST stay OPAQUE_ACTION (never lowered to non-barrier ANNOTATED_OPAQUE_CMD)!
        IrFunction grantFn = new McFunctionParser().parseFunction(ResourceId.parse("demo:grant"),
                "advancement grant @s only minecraft:story/root");
        assertEquals(1, countOp(grantFn.body(), OpRegistry.OPAQUE_ACTION));
    }

    @Test
    void typedSummonDisambiguatesSelectorSnapshotsAndPassengersStayConservative() {
        IrPack pack = new McFunctionParser.PackSourceBuilder()
                .function("demo:safe_summon", """
                        execute as @a run summon minecraft:marker ~ ~ ~ {Tags:["m"]}
                        """)
                .function("demo:passenger_summon", """
                        execute as @a run summon minecraft:marker ~ ~ ~ {Passengers:[{id:"minecraft:zombie"}]}
                        """)
                .build();
        EffectAnalyzer ea = new EffectAnalyzer(pack);

        IrFunction safeFn = pack.function(ResourceId.parse("demo:safe_summon"));
        IrOp.ForEachEntity safeLoop = assertInstanceOf(IrOp.ForEachEntity.class, safeFn.body().ops().get(0));
        assertFalse(SelectorAliasAnalysis.analyzeFunctionSnapshots(safeFn, ea).requiresSnapshot(safeLoop),
                "Summoning marker inside @a loop MUST NOT require snapshot!");

        IrFunction passFn = pack.function(ResourceId.parse("demo:passenger_summon"));
        IrOp.ForEachEntity passLoop = assertInstanceOf(IrOp.ForEachEntity.class, passFn.body().ops().get(0));
        assertTrue(SelectorAliasAnalysis.analyzeFunctionSnapshots(passFn, ea).requiresSnapshot(passLoop),
                "Summoning with Passengers NBT MUST conservatively require snapshot!");
    }

    private static LoweredFunction lowerWithPromotedScore(String middleCmd) {
        IrPack pack = new McFunctionParser.PackSourceBuilder()
                .dummyObjective("tmp")
                .function("demo:later", "scoreboard players set #z tmp 1")
                .function("demo:probe", """
                        scoreboard players set #a tmp 10
                        %s
                        scoreboard players add #a tmp 5
                        """.formatted(middleCmd))
                .build();
        IrFunction fn = pack.function(ResourceId.parse("demo:probe"));
        return new SemanticToCfgLowerer(true).lower(fn, pack);
    }

    private static long countMidBodyFlushes(LoweredFunction lf) {
        // Exit block always has 1 final flush for dirty promoted slots; any SlotFlush outside exitBlockId is a mid-body barrier flush!
        return lf.blocks().stream()
                .filter(b -> b.id() != lf.exitBlockId())
                .flatMap(b -> b.instructions().stream())
                .filter(i -> i instanceof LoweredInst.SlotFlush)
                .count();
    }

    private static long countOp(Region r, OpDesc target) {
        long c = 0;
        for (IrOp op : r.ops()) {
            if (op instanceof IrOp.Intrinsic i && i.desc() == target) c++;
            for (Region child : op.childRegions()) c += countOp(child, target);
        }
        return c;
    }
}
