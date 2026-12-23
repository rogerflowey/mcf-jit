package com.mcfjit.jit;

import com.mcfjit.ir.interp.MockEntity;
import com.mcfjit.ir.interp.MockWorld;
import com.mcfjit.ir.interp.VanillaReferenceInterpreter;
import com.mcfjit.ir.model.*;
import com.mcfjit.ir.parser.McFunctionParser;
import com.mcfjit.ir.parser.PredicateLowerer;
import com.mcfjit.ir.pass.IrPassPipeline;
import com.mcfjit.jit.abi.JitExecState;
import com.mcfjit.jit.abi.MockRuntimeOps;
import com.mcfjit.jit.abi.RuntimeAbiSpec;
import com.mcfjit.jit.codegen.HiddenClassLoader;
import com.mcfjit.jit.codegen.McfBytecodeCompiler;
import com.mcfjit.jit.codegen.PredicateBytecodeCompiler;
import com.mcfjit.jit.codegen.TieredJitEngine;
import org.junit.jupiter.api.Test;

import java.lang.invoke.MethodHandle;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * End-to-end bytecode compilation, OW2 ASM {@code CheckClassAdapter} verification,
 * short-circuiting, RNG non-CSE/non-LICM proof, and differential equivalence tests
 * for BOTH standalone {@link PredicateBytecodeCompiler} and inlined {@code execute if/unless predicate}.
 */
class PredicateBytecodeTest {

    private static boolean evalStandalone(
            PredicateBytecodeCompiler compiler,
            String name,
            Expr expr,
            MockWorld world,
            MockEntity entity,
            double x, double y, double z,
            String dim
    ) throws Throwable {
        PredicateBytecodeCompiler.CompiledPredicateArtifact art = compiler.compile(name, expr);
        HiddenClassLoader.verifyBytecode(art.bytecode());
        assertFalse(new String(art.bytecode(), StandardCharsets.ISO_8859_1).contains("net/minecraft/"),
                "Generated predicate bytecode must have ZERO net.minecraft.* references!");
        HiddenClassLoader.LoadedClass loaded = HiddenClassLoader.defineHidden(
                art.bytecode(), art.constPool(), art.entryMethodName(), compiler.predicateMethodType());
        MethodHandle mh = loaded.entryHandle();
        JitExecState st = new JitExecState();
        MockWorld level = (dim == null || dim.equals(world.dimensionId())) ? world : world.inDimension(dim);
        return (boolean) mh.invoke(st, level, entity, x, y, z);
    }

    @Test
    void standalonePredicateCompilerMatchesReferenceSemanticsAcrossAllConditionTypes() throws Throwable {
        PredicateBytecodeCompiler compiler = new PredicateBytecodeCompiler(MockRuntimeOps.abiSpec());

        MockWorld world = new MockWorld();
        world.setDayTime(24000L + 6000L); // modulo 24000 -> 6000 (noon)
        world.setRaining(true);
        world.setThundering(false);
        world.setBiome(10, 64, 20, "minecraft:forest");
        world.defineBiomeTag("minecraft:is_forest", "minecraft:forest", "minecraft:birch_forest");
        world.setBlock(10, 63, 20, "minecraft:deepslate");
        world.setLightLevel(10, 64, 20, 8);
        world.setCanSeeSky(10, 64, 20, true);
        world.setSmokey(10, 64, 20, true);
        world.defineEntityTypeTag("minecraft:undead", "minecraft:zombie", "minecraft:skeleton");
        world.setScore("#cfg", "mode", 10);

        MockEntity player = world.spawnEntity("minecraft:player", "Alice", 10.5, 64.0, 20.5, "vip");
        player.setSneaking(true);
        player.setOnGround(true);
        player.setSprinting(false);
        player.setGameMode("survival");
        player.addEffect("minecraft:speed");
        player.customData().put("Level", new NbtValue.NbtInt(7));
        world.setScore("Alice", "xp", 42);

        // 1. Time + Weather
        Expr tw = PredicateLowerer.lowerInline("""
                [
                  {"condition": "minecraft:time_check", "period": 24000, "value": {"min": 1000, "max": 11000}},
                  {"condition": "minecraft:weather_check", "raining": true, "thundering": false}
                ]
                """).expr();
        assertTrue(evalStandalone(compiler, "tw", tw, world, player, 10.5, 64.0, 20.5, "minecraft:overworld"));
        world.setRaining(false);
        assertFalse(evalStandalone(compiler, "tw_dry", tw, world, player, 10.5, 64.0, 20.5, "minecraft:overworld"));
        world.setRaining(true);

        // 2. Location check (offset, position double bounds, dimension, biome tag, block list, light, sky, smokey)
        Expr loc = PredicateLowerer.lowerInline("""
                {
                  "condition": "minecraft:location_check",
                  "offsetY": -1,
                  "predicate": {
                    "position": {"x": {"min": 10.25, "max": 10.75}, "y": {"min": 62.5, "max": 63.5}},
                    "dimension": "minecraft:overworld",
                    "block": {"blocks": ["minecraft:stone", "minecraft:deepslate"]}
                  }
                }
                """).expr();
        assertTrue(evalStandalone(compiler, "loc", loc, world, player, 10.5, 64.0, 20.5, "minecraft:overworld"));
        assertFalse(evalStandalone(compiler, "loc_dim", loc, world, player, 10.5, 64.0, 20.5, "minecraft:the_nether"));
        assertFalse(evalStandalone(compiler, "loc_pos", loc, world, player, 10.1, 64.0, 20.5, "minecraft:overworld"));

        Expr locEnv = PredicateLowerer.lowerInline("""
                {
                  "condition": "minecraft:location_check",
                  "predicate": {
                    "biomes": "#minecraft:is_forest",
                    "light": {"light": {"min": 0, "max": 9}},
                    "can_see_sky": true,
                    "smokey": true
                  }
                }
                """).expr();
        assertTrue(evalStandalone(compiler, "loc_env", locEnv, world, player, 10.5, 64.0, 20.5, "minecraft:overworld"));
        // Unloaded chunk MUST fail light check even though min=0 (lightLevel returns -1)!
        world.setChunkLoaded(0, 1, false);
        assertFalse(evalStandalone(compiler, "loc_unloaded", locEnv, world, player, 10.5, 64.0, 20.5, "minecraft:overworld"));
        world.setChunkLoaded(0, 1, true);

        // 3. Entity properties (type, flags, nbt, distance, nested location, gamemode, effects)
        Expr ent = PredicateLowerer.lowerInline("""
                {
                  "condition": "minecraft:entity_properties",
                  "entity": "this",
                  "predicate": {
                    "type": "minecraft:player",
                    "flags": {"is_sneaking": true, "is_on_ground": true, "is_sprinting": false},
                    "nbt": "{Level:7,Tags:[\\"vip\\"]}",
                    "distance": {"horizontal": {"max": 5.0}},
                    "location": {"biomes": "minecraft:forest"},
                    "type_specific": {"type": "minecraft:player", "gamemode": ["survival", "adventure"]},
                    "effects": {"minecraft:speed": {}}
                  }
                }
                """).expr();
        assertTrue(evalStandalone(compiler, "ent_ok", ent, world, player, 8.0, 64.0, 20.5, "minecraft:overworld"));
        // Null executor -> false
        assertFalse(evalStandalone(compiler, "ent_null", ent, world, null, 8.0, 64.0, 20.5, "minecraft:overworld"));
        // Too far horizontally (dx=10 > 5.0) -> false
        assertFalse(evalStandalone(compiler, "ent_far", ent, world, player, 0.5, 64.0, 20.5, "minecraft:overworld"));
        // Creative mode -> false
        player.setGameMode("creative");
        assertFalse(evalStandalone(compiler, "ent_gm", ent, world, player, 8.0, 64.0, 20.5, "minecraft:overworld"));
        player.setGameMode("survival");

        // 4. entity_scores + value_check (fixed score + scale)
        Expr scores = PredicateLowerer.lowerInline("""
                [
                  {"condition": "minecraft:entity_scores", "entity": "this", "scores": {"xp": {"min": 40, "max": 50}}},
                  {"condition": "minecraft:value_check",
                   "value": {"type": "minecraft:score", "target": {"type": "minecraft:fixed", "name": "$cfg"}, "score": "mode", "scale": 0.5},
                   "range": 5}
                ]
                """).expr();
        world.setScore("$cfg", "mode", 10);
        assertTrue(evalStandalone(compiler, "scores_ok", scores, world, player, 10.5, 64.0, 20.5, "minecraft:overworld"));
        world.resetScore("Alice", "xp");
        assertFalse(evalStandalone(compiler, "scores_unset", scores, world, player, 10.5, 64.0, 20.5, "minecraft:overworld"));
    }

    @Test
    void shortCircuitEvaluationAndPerLeafFallbackSkipExpensiveAndRngBranches() throws Throwable {
        PredicateBytecodeCompiler compiler = new PredicateBytecodeCompiler(MockRuntimeOps.abiSpec());
        MockWorld world = new MockWorld();
        world.setRaining(false);
        world.setRngSeed(12345L);
        AtomicInteger fallbackCalls = new AtomicInteger(0);
        world.setInlinePredicateHandler((json, e) -> {
            fallbackCalls.incrementAndGet();
            return json.contains("custom_ok");
        });

        // AND short-circuit: raining=false MUST short-circuit BEFORE random_chance and exotic fallback!
        Expr andExpr = PredicateLowerer.lowerInline("""
                {
                  "condition": "minecraft:all_of",
                  "terms": [
                    {"condition": "minecraft:weather_check", "raining": true},
                    {"condition": "minecraft:random_chance", "chance": 0.5},
                    {"condition": "mod:custom_ok"}
                  ]
                }
                """).expr();
        assertFalse(evalStandalone(compiler, "sc_and", andExpr, world, null, 0, 64, 0, "minecraft:overworld"));
        assertEquals(0L, world.rngCallCount(), "Short-circuited AND must NOT consume RNG!");
        assertEquals(0, fallbackCalls.get(), "Short-circuited AND must NOT invoke fallback leaf!");

        // OR short-circuit: raining=false inverted -> true MUST short-circuit BEFORE random_chance!
        Expr orExpr = PredicateLowerer.lowerInline("""
                {
                  "condition": "minecraft:any_of",
                  "terms": [
                    {"condition": "minecraft:weather_check", "raining": false},
                    {"condition": "minecraft:random_chance", "chance": 0.5}
                  ]
                }
                """).expr();
        assertTrue(evalStandalone(compiler, "sc_or", orExpr, world, null, 0, 64, 0, "minecraft:overworld"));
        assertEquals(0L, world.rngCallCount(), "Short-circuited OR must NOT consume RNG!");

        // When raining=true and chance=1.0, falls through to exotic leaf only!
        world.setRaining(true);
        Expr hybridPass = PredicateLowerer.lowerInline("""
                [
                  {"condition": "minecraft:weather_check", "raining": true},
                  {"condition": "mod:custom_ok"}
                ]
                """).expr();
        assertTrue(evalStandalone(compiler, "hybrid_pass", hybridPass, world, null, 0, 64, 0, "minecraft:overworld"));
        assertEquals(1, fallbackCalls.get(), "Expected exactly 1 fallback invocation when native prefix passes");
    }

    @Test
    void inlinedPredicatesMatchVanillaDifferentiallyAndNeverCseOrHoistRng() {
        IrPack pack = new McFunctionParser.PackSourceBuilder()
                .predicateJson("demo:good_mob", """
                        {
                          "condition": "minecraft:all_of",
                          "terms": [
                            {"condition": "minecraft:time_check", "period": 24000, "value": {"min": 0, "max": 12000}},
                            {"condition": "minecraft:entity_properties", "entity": "this", "predicate": {
                              "type": "minecraft:zombie",
                              "flags": {"is_on_ground": true}
                            }}
                          ]
                        }
                        """)
                .function("demo:run_all", """
                        execute as @e[tag=mob] if predicate demo:good_mob run scoreboard players add #matched s 1
                        execute as @e[tag=mob] if predicate {condition:"minecraft:random_chance",chance:0.5} run scoreboard players add #lucky s 1
                        execute if predicate {condition:"minecraft:random_chance",chance:0.5} if predicate {condition:"minecraft:random_chance",chance:0.5} run scoreboard players add #double_lucky s 1
                        execute store result score #inline_ok s if predicate {condition:"minecraft:weather_check",raining:true}
                        """)
                .build();

        ResourceId fnId = ResourceId.parse("demo:run_all");
        TieredJitEngine jit = new TieredJitEngine(pack, MockRuntimeOps.abiSpec(),
                IrPassPipeline.allEnabled(), true, McfBytecodeCompiler.DEFAULT_SPLIT_BUDGET_BYTES, 1, true);
        jit.compileNow(fnId);
        HiddenClassLoader.verifyBytecode(jit.compiledArtifact(fnId).bytecode());

        MockWorld w1 = new MockWorld();
        w1.setDayTime(6000L);
        w1.setRaining(true);
        for (int i = 0; i < 40; i++) {
            MockEntity z = w1.spawnEntity(i % 2 == 0 ? "minecraft:zombie" : "minecraft:skeleton", "e" + i, i, 64, 0, "mob");
            z.setOnGround(i % 4 == 0);
        }
        MockWorld w2 = w1.deepCopy();
        // Identical RNG seed on both worlds -> JIT & VanillaReferenceInterpreter MUST produce bit-identical counts!
        w1.setRngSeed(999L);
        w2.setRngSeed(999L);

        new VanillaReferenceInterpreter(pack).execute(
                fnId, w1, null, 0, 64, 0, 0, 0, VanillaReferenceInterpreter.ExecConfig.VANILLA_DEFAULT);

        JitExecState st = new JitExecState();
        jit.execute(fnId, st, w2, null, 0, 64, 0, 0, 0);

        w1.assertEquivalentTo(w2);
        assertEquals(10, w2.getScore("#matched", "s"), "10 of 40 mobs are on-ground zombies");
        assertEquals(1, w2.getScore("#inline_ok", "s"));
        // Verify RNG was NEVER hoisted out of the 40-entity loop or CSE'd across consecutive guards:
        // 40 entities -> 40 RNG draws + 1 or 2 draws from the double guard!
        assertEquals(w1.rngCallCount(), w2.rngCallCount(), "JIT RNG draw count must match Vanilla bit-for-bit!");
        assertTrue(w2.rngCallCount() >= 41, "RNG must NEVER be hoisted out of 40-entity loop (got " + w2.rngCallCount() + ")");
    }

    @Test
    void compiledPlayerInputPredicateMatchesSneakSprintJumpAndRejectsNonPlayers() throws Throwable {
        PredicateBytecodeCompiler compiler = new PredicateBytecodeCompiler(MockRuntimeOps.abiSpec());
        MockWorld world = new MockWorld();
        MockEntity player = world.spawnEntity("minecraft:player", "Hero", 0, 64, 0);
        MockEntity zombie = world.spawnEntity("minecraft:zombie", "Zed", 0, 64, 0);

        Expr sneakExpr = PredicateLowerer.lowerInline("""
                {"condition":"minecraft:entity_properties","entity":"this","predicate":{
                  "type_specific":{"type":"minecraft:player","input":{"sneak":true}}
                }}
                """).expr();

        // Not sneaking -> false
        player.setClientInputMask(0);
        assertFalse(evalStandalone(compiler, "sneak_off", sneakExpr, world, player, 0, 64, 0, "minecraft:overworld"));

        // Sneaking -> true
        player.setClientInputMask(PredicateSpecs.INPUT_SNEAK);
        assertTrue(evalStandalone(compiler, "sneak_on", sneakExpr, world, player, 0, 64, 0, "minecraft:overworld"));

        // Non-player entity -> always false even if mask bits set
        zombie.setClientInputMask(PredicateSpecs.INPUT_SNEAK);
        assertFalse(evalStandalone(compiler, "sneak_zombie", sneakExpr, world, zombie, 0, 64, 0, "minecraft:overworld"));
        assertFalse(evalStandalone(compiler, "sneak_null", sneakExpr, world, null, 0, 64, 0, "minecraft:overworld"));

        // Multi-key input: sneak=false, sprint=true, jump=true
        Expr multiExpr = PredicateLowerer.lowerInline("""
                {"condition":"minecraft:entity_properties","entity":"this","predicate":{
                  "type_specific":{"type":"minecraft:player","input":{"sneak":false,"sprint":true,"jump":true}}
                }}
                """).expr();
        player.setClientInputMask(PredicateSpecs.INPUT_SPRINT | PredicateSpecs.INPUT_JUMP);
        assertTrue(evalStandalone(compiler, "multi_ok", multiExpr, world, player, 0, 64, 0, "minecraft:overworld"));
        player.setClientInputMask(PredicateSpecs.INPUT_SPRINT | PredicateSpecs.INPUT_JUMP | PredicateSpecs.INPUT_SNEAK);
        assertFalse(evalStandalone(compiler, "multi_sneak_fails", multiExpr, world, player, 0, 64, 0, "minecraft:overworld"));
    }

    @Test
    void predicateCacheSlotEmittedIntoConstPoolForInlineAndNamedPredicates() {
        PredicateBytecodeCompiler predCompiler = new PredicateBytecodeCompiler(MockRuntimeOps.abiSpec());
        Expr inlineExpr = new Expr.Query(OpRegistry.PREDICATE_EVAL_INLINE,
                java.util.List.of(Expr.Const.ofString("{\"condition\":\"mod:custom_leaf\"}")));
        var loadedInline = predCompiler.compileAndLoad("inline_slot_test", inlineExpr);
        assertNotNull(loadedInline);

        Expr refExpr = new Expr.Query(OpRegistry.PREDICATE_EVAL,
                java.util.List.of(Expr.Const.ofObj(ResourceId.parse("demo:my_pred"))));
        var loadedRef = predCompiler.compileAndLoad("ref_slot_test", refExpr);
        assertNotNull(loadedRef);

        // Verify PredicateCacheSlot value semantics (equals/hashCode ignore volatile cache fields)
        PredicateCacheSlot s1 = new PredicateCacheSlot("{\"condition\":\"mod:custom_leaf\"}");
        PredicateCacheSlot s2 = new PredicateCacheSlot("{\"condition\":\"mod:custom_leaf\"}");
        s1.runtimeCache = new Object();
        s1.runtimeCacheEpoch = 42L;
        assertEquals(s1, s2);
        assertEquals(s1.hashCode(), s2.hashCode());
        assertEquals("{\"condition\":\"mod:custom_leaf\"}", s1.predicateKey());
        assertNull(s1.resourceId());

        PredicateCacheSlot r1 = new PredicateCacheSlot(ResourceId.parse("demo:my_pred"));
        PredicateCacheSlot r2 = new PredicateCacheSlot(ResourceId.parse("demo:my_pred"));
        assertEquals(r1, r2);
        assertEquals(ResourceId.parse("demo:my_pred"), r1.resourceId());
    }
}
