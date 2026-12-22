package com.mcfjit.ir;

import com.mcfjit.ir.model.*;
import com.mcfjit.ir.parser.McFunctionParser;
import com.mcfjit.ir.parser.PredicateLowerer;
import com.mcfjit.ir.pass.ConditionCostReorderPass;
import com.mcfjit.ir.pass.IrPassPipeline;
import com.mcfjit.ir.pass.LicmPass;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Comprehensive unit tests for pure-Java {@link PredicateLowerer} (JSON + inline SNBT -> IR v2 {@link Expr}),
 * {@code minecraft:reference} cycle guard, {@code IMPURE_RNG} non-hoisting/non-reordering,
 * {@code time_check}/{@code weather_check} LICM hoisting, and per-leaf hybrid fallback.
 */
class PredicateLowererTest {

    @Test
    void lowersCombinatorsArrayShorthandAndInlinesReferencesWithCycleGuard() {
        Map<String, String> preds = Map.of(
                "demo:is_rain", """
                        {"condition": "minecraft:weather_check", "raining": true}
                        """,
                "demo:is_day", """
                        {"condition": "minecraft:time_check", "period": 24000, "value": {"min": 0, "max": 12000}}
                        """,
                "demo:combo", """
                        [
                          {"condition": "minecraft:reference", "name": "demo:is_rain"},
                          {"condition": "minecraft:any_of", "terms": [
                            {"condition": "minecraft:reference", "name": "demo:is_day"},
                            {"condition": "minecraft:inverted", "term": {"condition": "minecraft:weather_check", "thundering": true}}
                          ]}
                        ]
                        """,
                "demo:self_cycle", """
                        {"condition": "minecraft:inverted", "term": {"condition": "minecraft:reference", "name": "demo:self_cycle"}}
                        """,
                "demo:cyc_a", """
                        {"condition": "minecraft:reference", "name": "demo:cyc_b"}
                        """,
                "demo:cyc_b", """
                        {"condition": "minecraft:reference", "name": "demo:cyc_a"}
                        """
        );

        PredicateLowerer.LowerResult combo = PredicateLowerer.lowerNamed(ResourceId.parse("demo:combo"), preds);
        assertTrue(combo.fullyNative(), "Expected demo:combo to lower 100% natively");
        assertEquals(3, combo.nativeLeafCount());
        assertEquals(0, combo.fallbackLeafCount());
        assertFalse(combo.usesRng());
        assertTrue(containsQuery(combo.expr(), OpRegistry.PRED_WEATHER_RAINING));
        assertTrue(containsQuery(combo.expr(), OpRegistry.PRED_DAY_TIME));
        assertTrue(containsQuery(combo.expr(), OpRegistry.PRED_WEATHER_THUNDERING));

        // Direct self-cycle inside inverted -> back-edge folds to Expr.FALSE, so inverted(FALSE) == Expr.TRUE matching Vanilla!
        PredicateLowerer.LowerResult selfCyc = PredicateLowerer.lowerNamed(ResourceId.parse("demo:self_cycle"), preds);
        assertTrue(selfCyc.fullyNative());
        assertEquals(0, selfCyc.fallbackLeafCount());
        assertEquals(Expr.TRUE, selfCyc.expr());

        // Mutual cycle a -> b -> a -> folds back-edge directly to Expr.FALSE matching Vanilla ConditionReference!
        PredicateLowerer.LowerResult mutual = PredicateLowerer.lowerNamed(ResourceId.parse("demo:cyc_a"), preds);
        assertTrue(mutual.fullyNative());
        assertEquals(0, mutual.fallbackLeafCount());
        assertEquals(Expr.FALSE, mutual.expr());

        // Missing reference -> safe PREDICATE_EVAL_REF fallback!
        PredicateLowerer.LowerResult missing = PredicateLowerer.lowerNamed(ResourceId.parse("demo:does_not_exist"), preds);
        assertFalse(missing.fullyNative());
        assertEquals(1, missing.fallbackLeafCount());
        assertTrue(containsQuery(missing.expr(), OpRegistry.PREDICATE_EVAL_REF));
    }

    @Test
    void lowersJsonAndInlineSnbtIdentically() {
        String json = """
                {
                  "condition": "minecraft:entity_properties",
                  "entity": "this",
                  "predicate": {
                    "type": "minecraft:player",
                    "flags": {"is_sneaking": true, "is_on_ground": true},
                    "nbt": "{SelectedItemSlot:0}"
                  }
                }
                """;
        String snbt = "{condition:'minecraft:entity_properties',entity:'this',predicate:{type:'minecraft:player',flags:{is_sneaking:true,is_on_ground:1b},nbt:'{SelectedItemSlot:0}'}}";

        PredicateLowerer.LowerResult fromJson = PredicateLowerer.lowerInline(json);
        PredicateLowerer.LowerResult fromSnbt = PredicateLowerer.lowerInline(snbt);

        assertTrue(fromJson.fullyNative());
        assertTrue(fromSnbt.fullyNative());
        assertEquals(fromJson.expr(), fromSnbt.expr(), "JSON and inline SNBT must lower to identical IR v2 Expr!");
        assertTrue(containsQuery(fromJson.expr(), OpRegistry.PRED_ENTITY_TYPE));
        assertTrue(containsQuery(fromJson.expr(), OpRegistry.PRED_ENTITY_FLAGS));
        assertTrue(containsQuery(fromJson.expr(), OpRegistry.PRED_ENTITY_NBT));
    }

    @Test
    void lowersLocationEntityScoresValueCheckDistanceGamemodeEffectsAndPerLeafFallback() {
        String locJson = """
                {
                  "condition": "minecraft:location_check",
                  "offsetX": 1, "offsetY": -2, "offsetZ": 3,
                  "predicate": {
                    "position": {"x": {"min": -100.5, "max": 100.5}, "y": {"min": 64}},
                    "dimension": "minecraft:overworld",
                    "biomes": ["minecraft:plains", "#minecraft:is_forest"],
                    "block": {"blocks": ["minecraft:stone", "minecraft:deepslate"], "state": {"powered": "true"}},
                    "light": {"light": {"max": 7}},
                    "can_see_sky": true,
                    "smokey": false
                  }
                }
                """;
        PredicateLowerer.LowerResult loc = PredicateLowerer.lowerInline(locJson);
        assertTrue(loc.fullyNative());
        assertTrue(loc.usesOrigin());
        assertFalse(loc.usesThisEntity());
        assertTrue(containsQuery(loc.expr(), OpRegistry.PRED_BIOME_MATCHES));
        assertTrue(containsQuery(loc.expr(), OpRegistry.PRED_BLOCK_MATCHES));
        assertTrue(containsQuery(loc.expr(), OpRegistry.PRED_LIGHT_LEVEL));
        assertTrue(containsQuery(loc.expr(), OpRegistry.PRED_CAN_SEE_SKY));
        assertTrue(containsQuery(loc.expr(), OpRegistry.PRED_IS_SMOKEY));

        // Hybrid location_check: native dimension + unsupported structures -> per-leaf residual fallback!
        String hybridLocJson = """
                {
                  "condition": "minecraft:location_check",
                  "predicate": {
                    "dimension": "minecraft:overworld",
                    "structures": "minecraft:village_plains"
                  }
                }
                """;
        PredicateLowerer.LowerResult hybridLoc = PredicateLowerer.lowerInline(hybridLocJson);
        assertFalse(hybridLoc.fullyNative());
        assertEquals(1, hybridLoc.nativeLeafCount());
        assertEquals(1, hybridLoc.fallbackLeafCount());
        assertTrue(containsQuery(hybridLoc.expr(), OpRegistry.PREDICATE_EVAL_INLINE));

        // entity_scores + value_check + non-"this" folding
        String scoresJson = """
                {
                  "condition": "minecraft:all_of",
                  "terms": [
                    {"condition": "minecraft:entity_scores", "entity": "this", "scores": {"pts": {"min": 5, "max": 10}}},
                    {"condition": "minecraft:value_check",
                     "value": {"type": "minecraft:score", "target": {"type": "minecraft:fixed", "name": "$cfg"}, "score": "mode"},
                     "range": 2}
                  ]
                }
                """;
        PredicateLowerer.LowerResult scores = PredicateLowerer.lowerInline(scoresJson);
        assertTrue(scores.fullyNative());
        assertTrue(scores.usesThisEntity());

        // Non-"this" entity_properties folds to FALSE in COMMAND mode, falls back in LOOT_CONTEXT mode!
        String attackerJson = """
                {"condition": "minecraft:entity_properties", "entity": "attacker", "predicate": {"type": "minecraft:player"}}
                """;
        PredicateLowerer.LowerResult atkCmd = PredicateLowerer.lowerInline(attackerJson, null, Map.of(), PredicateLowerer.ContextMode.COMMAND);
        assertTrue(atkCmd.fullyNative());
        assertEquals(Expr.FALSE, atkCmd.expr());

        PredicateLowerer.LowerResult atkLoot = PredicateLowerer.lowerInline(attackerJson, null, Map.of(), PredicateLowerer.ContextMode.LOOT_CONTEXT);
        assertFalse(atkLoot.fullyNative());
        assertTrue(atkLoot.usesNonThisEntity());
        assertTrue(containsQuery(atkLoot.expr(), OpRegistry.PREDICATE_EVAL_INLINE));

        // Entity properties with distance, nested location, gamemode, simple effects + unsupported slots -> hybrid!
        String hybridEntJson = """
                {
                  "condition": "minecraft:entity_properties",
                  "entity": "this",
                  "predicate": {
                    "type": "#minecraft:skeletons",
                    "distance": {"horizontal": {"max": 16.0}},
                    "location": {"can_see_sky": true},
                    "type_specific": {"type": "minecraft:player", "gamemode": ["survival", "adventure"]},
                    "effects": {"minecraft:speed": {}},
                    "slots": {"weapon.mainhand": {"items": "minecraft:diamond_sword"}}
                  }
                }
                """;
        PredicateLowerer.LowerResult hybridEnt = PredicateLowerer.lowerInline(hybridEntJson);
        assertFalse(hybridEnt.fullyNative());
        assertTrue(hybridEnt.nativeLeafCount() >= 5);
        assertEquals(1, hybridEnt.fallbackLeafCount());
        assertTrue(containsQuery(hybridEnt.expr(), OpRegistry.PRED_ENTITY_TYPE));
        assertTrue(containsQuery(hybridEnt.expr(), OpRegistry.PRED_ENTITY_DISTANCE));
        assertTrue(containsQuery(hybridEnt.expr(), OpRegistry.PRED_CAN_SEE_SKY));
        assertTrue(containsQuery(hybridEnt.expr(), OpRegistry.PRED_PLAYER_GAMEMODE));
        assertTrue(containsQuery(hybridEnt.expr(), OpRegistry.PRED_ENTITY_EFFECTS));
        assertTrue(containsQuery(hybridEnt.expr(), OpRegistry.PREDICATE_EVAL_INLINE));

        // Unknown / modded condition inside all_of compiles sibling natively and falls back only the modded leaf!
        String moddedJson = """
                {
                  "condition": "minecraft:all_of",
                  "terms": [
                    {"condition": "minecraft:weather_check", "raining": true},
                    {"condition": "coolmod:blood_moon", "intensity": 3}
                  ]
                }
                """;
        PredicateLowerer.LowerResult modded = PredicateLowerer.lowerInline(moddedJson);
        assertFalse(modded.fullyNative());
        assertEquals(1, modded.nativeLeafCount());
        assertEquals(1, modded.fallbackLeafCount());
        assertTrue(containsQuery(modded.expr(), OpRegistry.PRED_WEATHER_RAINING));
        assertTrue(containsQuery(modded.expr(), OpRegistry.PREDICATE_EVAL_INLINE));
    }

    @Test
    void timeCheckAndWeatherCheckHoistOutOfLoopWhileRandomChanceNeverHoistsOrReorders() {
        IrPack pack = new McFunctionParser.PackSourceBuilder()
                .predicateJson("demo:day_and_rain", """
                        {
                          "condition": "minecraft:all_of",
                          "terms": [
                            {"condition": "minecraft:time_check", "period": 24000, "value": {"min": 0, "max": 12000}},
                            {"condition": "minecraft:weather_check", "raining": true}
                          ]
                        }
                        """)
                .predicateJson("demo:half_chance", """
                        {"condition": "minecraft:random_chance", "chance": 0.5}
                        """)
                .function("demo:loop_pure_world", """
                        execute as @e[type=minecraft:zombie,tag=m] if predicate demo:day_and_rain run scoreboard players add #cnt s 1
                        """)
                .function("demo:loop_impure_rng", """
                        execute as @e[type=minecraft:zombie,tag=m] if predicate demo:half_chance run scoreboard players add #rng s 1
                        """)
                .function("demo:reorder_rng_guard", """
                        execute if predicate demo:half_chance if score #a s matches 1 run scoreboard players add #r s 1
                        """)
                .build();

        assertTrue(OpRegistry.PRED_RANDOM_CHANCE.isImpureRng());
        assertFalse(OpRegistry.PRED_RANDOM_CHANCE.isPure());
        assertTrue(OpRegistry.PRED_DAY_TIME.isPure());
        assertTrue(OpRegistry.PRED_WEATHER_RAINING.isPure());

        // 1. Run LicmPass on pure world checks inside ForEachEntity: BOTH PRED_DAY_TIME and PRED_WEATHER_RAINING must hoist!
        LicmPass licm = new LicmPass();
        IrPack afterLicm = licm.run(pack);
        IrFunction pureFn = afterLicm.function(ResourceId.parse("demo:loop_pure_world"));
        List<IrOp> topOpsPure = pureFn.body().ops();
        assertTrue(topOpsPure.size() >= 3, "Expected preheader WriteState locals hoisted before ForEachEntity: " + topOpsPure);
        assertInstanceOf(IrOp.ForEachEntity.class, topOpsPure.get(topOpsPure.size() - 1));
        boolean hoistedDayTime = topOpsPure.subList(0, topOpsPure.size() - 1).stream()
                .anyMatch(op -> op instanceof IrOp.WriteState ws && containsQuery(ws.value(), OpRegistry.PRED_DAY_TIME));
        boolean hoistedRain = topOpsPure.subList(0, topOpsPure.size() - 1).stream()
                .anyMatch(op -> op instanceof IrOp.WriteState ws && containsQuery(ws.value(), OpRegistry.PRED_WEATHER_RAINING));
        assertTrue(hoistedDayTime, "LicmPass MUST hoist pure PRED_DAY_TIME out of ForEachEntity loop!");
        assertTrue(hoistedRain, "LicmPass MUST hoist pure PRED_WEATHER_RAINING out of ForEachEntity loop!");

        // 2. IMPURE_RNG must NEVER be hoisted out of ForEachEntity loop!
        IrFunction rngFn = afterLicm.function(ResourceId.parse("demo:loop_impure_rng"));
        assertEquals(1, rngFn.body().ops().size(), "LicmPass MUST NOT hoist IMPURE_RNG out of loop!");
        assertInstanceOf(IrOp.ForEachEntity.class, rngFn.body().ops().get(0));

        // 3. ConditionCostReorderPass must NEVER reorder an IMPURE_RNG guard past a cheaper score check!
        IrPack afterReorder = new ConditionCostReorderPass().run(pack);
        IrFunction reordFn = afterReorder.function(ResourceId.parse("demo:reorder_rng_guard"));
        IrOp.If outerIf = assertInstanceOf(IrOp.If.class, reordFn.body().ops().get(0));
        assertTrue(OpRegistry.containsImpureRng(outerIf.cond()),
                "ConditionCostReorderPass MUST keep IMPURE_RNG guard outermost (never reorder across RNG)!");

        // 4. Full pipeline keeps IrOp strictly 10 ops
        IrPack optAll = IrPassPipeline.allEnabled().run(pack);
        assertNotNull(optAll.function(ResourceId.parse("demo:loop_pure_world")));
        assertEquals(10, IrOp.class.getPermittedSubclasses().length);
    }

    @Test
    void lowersPlayerInputPredicateNativelyWithoutFallback() {
        // Exact Apiary CTM chudp:predicate/shifting.json pattern
        String shiftingJson = """
                {
                  "condition": "minecraft:entity_properties",
                  "entity": "this",
                  "predicate": {
                    "type_specific": {
                      "type": "minecraft:player",
                      "input": {
                        "sneak": true
                      }
                    }
                  }
                }
                """;
        PredicateLowerer.LowerResult lr = PredicateLowerer.lowerInline(shiftingJson);
        assertTrue(lr.fullyNative(), "player.input must compile 100% natively (0 fallbacks)!");
        assertEquals(0, lr.fallbackLeafCount());
        assertTrue(containsQuery(lr.expr(), OpRegistry.PRED_PLAYER_INPUT), "Expected PRED_PLAYER_INPUT query");

        // Multi-key input + gamemode combination
        String comboJson = """
                {
                  "condition": "minecraft:entity_properties",
                  "entity": "this",
                  "predicate": {
                    "type_specific": {
                      "type": "minecraft:player",
                      "gamemode": ["survival", "adventure"],
                      "input": {
                        "sneak": false,
                        "sprint": true,
                        "jump": true
                      }
                    }
                  }
                }
                """;
        PredicateLowerer.LowerResult comboLr = PredicateLowerer.lowerInline(comboJson);
        assertTrue(comboLr.fullyNative());
        assertTrue(containsQuery(comboLr.expr(), OpRegistry.PRED_PLAYER_INPUT));
        assertTrue(containsQuery(comboLr.expr(), OpRegistry.PRED_PLAYER_GAMEMODE));
    }

    private static boolean containsQuery(Expr expr, OpDesc desc) {
        if (expr == null) return false;
        if (expr instanceof Expr.Query q) {
            if (q.desc().equals(desc)) return true;
            for (Expr a : q.args()) if (containsQuery(a, desc)) return true;
            return false;
        }
        List<Expr> children = new ArrayList<>();
        expr.mapChildren(ch -> { children.add(ch); return ch; });
        for (Expr ch : children) {
            if (containsQuery(ch, desc)) return true;
        }
        return false;
    }
}
