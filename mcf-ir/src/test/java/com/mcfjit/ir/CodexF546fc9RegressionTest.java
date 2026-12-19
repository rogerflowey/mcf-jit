package com.mcfjit.ir;

import com.mcfjit.ir.analysis.EffectAnalyzer;
import com.mcfjit.ir.analysis.EffectSummary;
import com.mcfjit.ir.interp.MockWorld;
import com.mcfjit.ir.interp.VanillaReferenceInterpreter;
import com.mcfjit.ir.model.*;
import com.mcfjit.ir.parser.McFunctionParser;
import com.mcfjit.ir.pass.ConditionCostReorderPass;
import com.mcfjit.ir.pass.Mem2RegAndDsePass;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Targeted regression tests for confirmed Codex review fixes (P0-6, P1-7, P1-11) and
 * general {@link MacroTemplateSlot} compile-time pre-splitting & classification.
 */
class CodexF546fc9RegressionTest {

    @Test
    void p0_06_executeUnlessBlockDataItemsBlocksOnUnloadedChunkAbortsInsteadOfInvertingToTrue() {
        McFunctionParser parser = new McFunctionParser();
        String src = """
                execute if data block 1000 64 1000 Foo run scoreboard players set #if_data obj 1
                execute unless data block 1000 64 1000 Foo run scoreboard players set #unless_data obj 1
                execute if items block 1000 64 1000 container.0 minecraft:stone run scoreboard players set #if_items obj 1
                execute unless items block 1000 64 1000 container.0 minecraft:stone run scoreboard players set #unless_items obj 1
                execute if blocks 1000 64 1000 1001 64 1001 0 64 0 all run scoreboard players set #if_blocks obj 1
                execute unless blocks 1000 64 1000 1001 64 1001 0 64 0 all run scoreboard players set #unless_blocks obj 1
                execute if block 1000 64 1000 minecraft:stone run scoreboard players set #if_blk obj 1
                execute unless block 1000 64 1000 minecraft:stone run scoreboard players set #unless_blk obj 1
                execute if biome 1000 64 1000 minecraft:plains run scoreboard players set #if_bio obj 1
                execute unless biome 1000 64 1000 minecraft:plains run scoreboard players set #unless_bio obj 1
                """;
        IrFunction fn = parser.parseFunction(ResourceId.of("demo", "unloaded_unless"), src, Map.of("obj", ObjectiveKind.DUMMY));
        IrPack pack = IrPack.builder().objectiveKind("obj", ObjectiveKind.DUMMY).addFunction(fn).build();

        MockWorld world = new MockWorld();
        // Chunk (1000 >> 4, 1000 >> 4) = (62, 62) is unloaded!
        world.setChunkLoaded(1000 >> 4, 1000 >> 4, false);
        VanillaReferenceInterpreter interp = new VanillaReferenceInterpreter(pack);
        interp.execute(fn.id(), world, null, 0, 64, 0, 0f, 0f, VanillaReferenceInterpreter.ExecConfig.VANILLA_DEFAULT);

        assertEquals(0, world.getScore("#if_data", "obj"));
        assertEquals(0, world.getScore("#unless_data", "obj"), "execute unless data block on unloaded pos must abort, never invert to true");
        assertEquals(0, world.getScore("#if_items", "obj"));
        assertEquals(0, world.getScore("#unless_items", "obj"), "execute unless items block on unloaded pos must abort");
        assertEquals(0, world.getScore("#if_blocks", "obj"));
        assertEquals(0, world.getScore("#unless_blocks", "obj"), "execute unless blocks on unloaded pos must abort");
        assertEquals(0, world.getScore("#if_blk", "obj"));
        assertEquals(0, world.getScore("#unless_blk", "obj"), "execute unless block on unloaded pos must abort");
        assertEquals(0, world.getScore("#if_bio", "obj"));
        assertEquals(0, world.getScore("#unless_bio", "obj"), "execute unless biome on unloaded pos must abort");

        // Now load the chunk & populate a block entity (without key Foo) and verify `unless` DOES succeed!
        world.setChunkLoaded(1000 >> 4, 1000 >> 4, true);
        world.setBlockData(1000, 64, 1000, new NbtValue.NbtCompound(Map.of("Bar", new NbtValue.NbtInt(1))));
        world.setBlock(1000, 64, 1000, "minecraft:dirt");
        world.setBlock(0, 64, 0, "minecraft:oak_planks");
        world.setBiome(1000, 64, 1000, "minecraft:desert");
        interp.execute(fn.id(), world, null, 0, 64, 0, 0f, 0f, VanillaReferenceInterpreter.ExecConfig.VANILLA_DEFAULT);

        assertEquals(1, world.getScore("#unless_data", "obj"), "Loaded BE missing key Foo must satisfy unless data block");
        assertEquals(1, world.getScore("#unless_items", "obj"), "Loaded container without stone must satisfy unless items block");
        assertEquals(1, world.getScore("#unless_blocks", "obj"), "Loaded mismatched blocks must satisfy unless blocks");
        assertEquals(1, world.getScore("#unless_blk", "obj"), "Loaded non-stone block must satisfy unless block");
        assertEquals(1, world.getScore("#unless_bio", "obj"), "Loaded desert biome must satisfy unless biome plains");
    }

    @Test
    void p1_07_authoritativeObjectiveSnapshotExcludesUnknownObjectivesFromPromotion() {
        Map<String, ObjectiveKind> authSnapshot = Map.of(
                IrPack.AUTHORITATIVE_SNAPSHOT_KEY, ObjectiveKind.CRITERION,
                "known_dummy", ObjectiveKind.DUMMY
        );
        String src = """
                scoreboard players set #a known_dummy 1
                scoreboard players add #a known_dummy 2
                scoreboard players add #a known_dummy 3
                scoreboard players set #b missing_obj 1
                scoreboard players add #b missing_obj 2
                scoreboard players add #b missing_obj 3
                """;
        IrFunction fn = new McFunctionParser().parseFunction(ResourceId.of("demo", "auth_obj"), src, authSnapshot);
        IrPack pack = new IrPack(Map.of(fn.id(), fn), Map.of(), Set.of(), Map.of(), authSnapshot);

        assertTrue(pack.isDummyObjective("known_dummy"));
        assertFalse(pack.isDummyObjective("missing_obj"), "Unknown objective in authoritative snapshot must NOT be dummy/promotable");

        List<ScoreSlot> promoted = Mem2RegAndDsePass.analyzePromotableSlots(fn, pack);
        assertEquals(1, promoted.size());
        assertEquals("known_dummy", promoted.get(0).objective());
    }

    @Test
    void p1_11_entityPathWithPredicateSelectorPropagatesRngEffectAndBlocksReordering() {
        SelectorPlan predSel = SelectorPlan.parse("@e[predicate=demo:coin_flip,limit=1]");
        StateLoc.EntityPath ep = new StateLoc.EntityPath(EntityRef.fromSelector(predSel), CompiledPath.parse("CustomData"));
        EffectSummary eff = ep.readEffect();
        assertTrue(eff.usesRng(), "StateLoc.EntityPath with predicate= selector MUST propagate usesRng()");
        assertFalse(eff.isSideEffectFree(), "EntityPath with predicate= selector must NOT be considered side-effect-free");

        String src = """
                execute if data entity @e[predicate=demo:coin_flip,limit=1] CustomData if entity @e[tag=fast] run scoreboard players set #hit obj 1
                """;
        IrFunction fn = new McFunctionParser().parseFunction(ResourceId.of("demo", "rng_order"), src, Map.of("obj", ObjectiveKind.DUMMY));
        IrPack pack = IrPack.builder().objectiveKind("obj", ObjectiveKind.DUMMY).addFunction(fn).build();
        IrPack transformedPack = new ConditionCostReorderPass().run(pack);
        IrFunction transformed = transformedPack.function(fn.id());

        IrOp.If outer = (IrOp.If) transformed.body().ops().get(0);
        assertTrue(outer.cond() instanceof Expr.HasState hs && hs.loc() instanceof StateLoc.EntityPath,
                "ConditionCostReorderPass must NOT reorder predicate= EntityPath behind cheaper selector");
    }

    @Test
    void partC_macroTemplateSlotPreSplitsClassifiesAndSubstitutesSinglePass() {
        List<String> fnParams = List.of("a", "b", "c");

        MacroTemplateSlot fnSlot = new MacroTemplateSlot("  /function demo:$(a) with storage demo:s $(b) ", fnParams);
        assertEquals(MacroTemplateSlot.TemplateKind.FUNCTION_CALL, fnSlot.kind());
        assertEquals(2, fnSlot.paramCount());
        assertEquals(0, fnSlot.paramSlot(0));
        assertEquals(1, fnSlot.paramSlot(1));
        assertTrue(fnSlot.allParamsResolved());
        // Single-pass substitution: value of $(a) containing "$(b)" must NOT be re-substituted!
        assertEquals("function demo:$(b) with storage demo:s real_b",
                fnSlot.expand(new Object[]{"$(b)", "real_b", "c"}, String::valueOf));

        MacroTemplateSlot stSlot = new MacroTemplateSlot("data modify storage demo:s arr[$(a)] set value $(b)", fnParams);
        assertEquals(MacroTemplateSlot.TemplateKind.DATA_STORAGE, stSlot.kind());
        assertEquals("data modify storage demo:s arr[5] set value 99",
                stSlot.expand(new Object[]{5, 99, 0}, String::valueOf));

        MacroTemplateSlot scSlot = new MacroTemplateSlot("scoreboard players set $(a) obj $(b)", fnParams);
        assertEquals(MacroTemplateSlot.TemplateKind.SCOREBOARD_PLAYERS, scSlot.kind());

        MacroTemplateSlot dgSlot = new MacroTemplateSlot("data get entity @s $(a) 1", fnParams);
        assertEquals(MacroTemplateSlot.TemplateKind.DATA_GET_ENTITY, dgSlot.kind());

        MacroTemplateSlot genSlot = new MacroTemplateSlot("particle minecraft:flame $(a) $(b) $(c)", fnParams);
        assertEquals(MacroTemplateSlot.TemplateKind.GENERAL_COMMAND, genSlot.kind());

        MacroTemplateSlot dynSlot = new MacroTemplateSlot("$(a)", fnParams);
        assertEquals(MacroTemplateSlot.TemplateKind.DYNAMIC_HEAD, dynSlot.kind());

        // Missing/null arg preserves literal $(name) token cleanly
        MacroTemplateSlot missingSlot = new MacroTemplateSlot("say $(a) $(unknown)", fnParams);
        assertFalse(missingSlot.allParamsResolved());
        assertEquals("say hi $(unknown)", missingSlot.expand(new Object[]{"hi", null, null}, String::valueOf));
    }
}
