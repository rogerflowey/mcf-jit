package com.mcfjit.frontend;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.mcfjit.frontend.TestBrigadierFixture.FakeLootCondition;
import com.mcfjit.frontend.predicate.JsonPredicateLowerer;
import com.mcfjit.frontend.predicate.JsonPredicateLowerer.Options;
import com.mcfjit.frontend.predicate.JsonPredicateLowerer.ResolvedPredicate;
import com.mcfjit.ir.model.Expr;
import com.mcfjit.ir.model.ObjectiveKind;
import com.mcfjit.ir.model.OpDesc;
import com.mcfjit.ir.model.OpRegistry;
import com.mcfjit.ir.model.ResourceId;
import com.mcfjit.ir.parser.PredicateLowerer;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Tests for Gson-native {@link JsonPredicateLowerer} (ADR-8):
 * modular handlers, strict unknown-key fail-closed rejection, cycle/depth/node-budget guards,
 * whole-tree original object preservation, and compile-time residual leaf decoding.
 */
final class JsonPredicateLowererTest {

    private final JsonPredicateLowerer lowerer = JsonPredicateLowerer.DEFAULT;

    @Test
    void lowersCoreVanillaConditionsDirectlyFromGson() {
        // 1. all_of + weather_check + time_check + entity_scores + value_check + location_check + entity_properties
        String json = """
                {
                  "condition": "minecraft:all_of",
                  "terms": [
                    {"condition": "minecraft:weather_check", "raining": true, "thundering": false},
                    {"condition": "minecraft:time_check", "period": 24000, "value": {"min": 1000, "max": 12000}},
                    {"condition": "minecraft:entity_scores", "entity": "this", "scores": {"hp": {"min": 1, "max": 20}}},
                    {"condition": "minecraft:value_check", "value": {"type": "minecraft:score", "target": {"type": "minecraft:fixed", "name": "#g"}, "score": "ticks"}, "range": 5},
                    {"condition": "minecraft:location_check", "offsetY": -1, "predicate": {
                      "dimension": "minecraft:overworld",
                      "block": {"blocks": "minecraft:stone"},
                      "light": {"light": {"min": 8}},
                      "can_see_sky": true,
                      "smokey": false
                    }},
                    {"condition": "minecraft:entity_properties", "entity": "this", "predicate": {
                      "type": "minecraft:player",
                      "flags": {"is_sneaking": true, "is_on_ground": true},
                      "distance": {"horizontal": {"max": 16.0}},
                      "type_specific": {"type": "minecraft:player", "gamemode": ["survival", "adventure"], "input": {"jump": true}},
                      "effects": {"minecraft:speed": {}}
                    }}
                  ]
                }
                """;
        PredicateLowerer.LowerResult res = lowerer.lower(JsonParser.parseString(json));
        assertTrue(res.fullyNative(), "Expected 100% native lowering, got fallbackLeafCount=" + res.fallbackLeafCount());
        assertTrue(res.nativeLeafCount() >= 10);
        assertTrue(res.usesOrigin());
        assertTrue(res.usesThisEntity());
        assertFalse(res.usesRng());
        assertTrue(containsOp(res.expr(), OpRegistry.PRED_WEATHER_RAINING));
        assertTrue(containsOp(res.expr(), OpRegistry.PRED_WEATHER_THUNDERING));
        assertTrue(containsOp(res.expr(), OpRegistry.PRED_DAY_TIME));
        assertTrue(containsOp(res.expr(), OpRegistry.BLOCK_MATCHES));
        assertTrue(containsOp(res.expr(), OpRegistry.PRED_LIGHT_LEVEL));
        assertTrue(containsOp(res.expr(), OpRegistry.PRED_CAN_SEE_SKY));
        assertTrue(containsOp(res.expr(), OpRegistry.PRED_IS_SMOKEY));
        assertTrue(containsOp(res.expr(), OpRegistry.PRED_ENTITY_TYPE));
        assertTrue(containsOp(res.expr(), OpRegistry.PRED_ENTITY_FLAGS));
        assertTrue(containsOp(res.expr(), OpRegistry.PRED_ENTITY_DISTANCE));
        assertTrue(containsOp(res.expr(), OpRegistry.PRED_PLAYER_GAMEMODE));
        assertTrue(containsOp(res.expr(), OpRegistry.PRED_PLAYER_INPUT));
        assertTrue(containsOp(res.expr(), OpRegistry.PRED_ENTITY_EFFECTS));
    }

    @Test
    void randomChanceAndCombatConditionsRespectContextMode() {
        JsonElement rngJson = JsonParser.parseString("{\"condition\":\"minecraft:random_chance\",\"chance\":0.25}");

        // COMMAND mode: lowers natively to impure RNG query
        var cmdRes = lowerer.lower(rngJson, null, Options.DEFAULT_COMMAND);
        assertTrue(cmdRes.fullyNative());
        assertTrue(cmdRes.usesRng());
        assertTrue(containsOp(cmdRes.expr(), OpRegistry.PRED_RANDOM_CHANCE));
        assertTrue(Expr.mayHaveSideEffects(cmdRes.expr()));

        // LOOT_CONTEXT mode (ADR-8): falls back to residual condition preserving custom LootContext.getRandom()!
        FakeLootCondition origRng = new FakeLootCondition("orig_rng");
        var lootRes = lowerer.lower(rngJson, origRng, Options.DEFAULT_LOOT);
        assertFalse(lootRes.fullyNative());
        assertTrue(lootRes.usesRng());
        Expr.Query q = assertInstanceOf(Expr.Query.class, lootRes.expr());
        assertEquals(FrontendOps.PRED_RESIDUAL_COND, q.desc());
        assertSame(origRng, ((Expr.Const) q.args().get(0)).value());

        // damage_source_properties & killed_by_player fold to FALSE in COMMAND, fallback in LOOT_CONTEXT!
        JsonElement dmgJson = JsonParser.parseString("{\"condition\":\"minecraft:damage_source_properties\",\"predicate\":{}}");
        var dmgCmd = lowerer.lower(dmgJson, null, Options.DEFAULT_COMMAND);
        assertTrue(dmgCmd.fullyNative());
        assertEquals(Expr.FALSE, dmgCmd.expr());

        FakeLootCondition origDmg = new FakeLootCondition("orig_dmg");
        var dmgLoot = lowerer.lower(dmgJson, origDmg, Options.DEFAULT_LOOT);
        assertFalse(dmgLoot.fullyNative());
        assertSame(origDmg, ((Expr.Const) ((Expr.Query) dmgLoot.expr()).args().get(0)).value());
    }

    @Test
    void strictUnknownTopLevelKeysFailClosedAcrossAllConditions() {
        List<String> withUnknownKey = List.of(
                "{\"condition\":\"minecraft:all_of\",\"terms\":[],\"extra_key\":1}",
                "{\"condition\":\"minecraft:any_of\",\"terms\":[],\"extra_key\":1}",
                "{\"condition\":\"minecraft:inverted\",\"term\":{\"condition\":\"minecraft:weather_check\",\"raining\":true},\"extra_key\":1}",
                "{\"condition\":\"minecraft:reference\",\"name\":\"ns:a\",\"extra_key\":1}",
                "{\"condition\":\"minecraft:time_check\",\"value\":1,\"extra_key\":1}",
                "{\"condition\":\"minecraft:weather_check\",\"raining\":true,\"extra_key\":1}",
                "{\"condition\":\"minecraft:random_chance\",\"chance\":0.5,\"extra_key\":1}",
                "{\"condition\":\"minecraft:entity_scores\",\"entity\":\"this\",\"scores\":{},\"extra_key\":1}",
                "{\"condition\":\"minecraft:value_check\",\"value\":1,\"range\":1,\"extra_key\":1}",
                "{\"condition\":\"minecraft:location_check\",\"predicate\":{},\"extra_key\":1}",
                "{\"condition\":\"minecraft:entity_properties\",\"entity\":\"this\",\"predicate\":{},\"extra_key\":1}",
                "{\"condition\":\"minecraft:damage_source_properties\",\"predicate\":{},\"extra_key\":1}",
                "{\"condition\":\"minecraft:killed_by_player\",\"extra_key\":1}"
        );
        for (String json : withUnknownKey) {
            FakeLootCondition orig = new FakeLootCondition("orig:" + json);
            AtomicInteger decodeCalls = new AtomicInteger();
            Options opts = new Options(null, Map.of(), PredicateLowerer.ContextMode.COMMAND, el -> {
                decodeCalls.incrementAndGet();
                return new FakeLootCondition("decoded");
            });
            var res = lowerer.lower(JsonParser.parseString(json), orig, opts);
            assertEquals(0, res.nativeLeafCount(), "Must reject unknown key: " + json);
            assertEquals(1, res.fallbackLeafCount(), "Must fall back on unknown key: " + json);
            // Whole-tree fallback MUST preserve original object WITHOUT re-decoding!
            assertEquals(0, decodeCalls.get(), "Whole-tree fallback must NOT invoke decodeResidualCondition");
            Expr.Query q = assertInstanceOf(Expr.Query.class, res.expr());
            assertEquals(FrontendOps.PRED_RESIDUAL_COND, q.desc());
            assertSame(orig, ((Expr.Const) q.args().get(0)).value());
        }
    }

    @Test
    void compileTimeResidualLeafDecodingPreservesNativeSiblings() {
        // Hybrid entity_properties: `flags.is_sneaking` native + `equipment` residual!
        String json = """
                {
                  "condition": "minecraft:entity_properties",
                  "entity": "this",
                  "predicate": {
                    "flags": {"is_sneaking": true},
                    "equipment": {"mainhand": {"items": "minecraft:diamond_sword"}}
                  }
                }
                """;
        List<JsonElement> decodedInputs = new ArrayList<>();
        FakeLootCondition decodedResidual = new FakeLootCondition("decoded_equipment_leaf");
        Options opts = new Options(null, Map.of(), PredicateLowerer.ContextMode.COMMAND, el -> {
            decodedInputs.add(el);
            return decodedResidual;
        });

        FakeLootCondition rootOrig = new FakeLootCondition("root_orig");
        var res = lowerer.lower(JsonParser.parseString(json), rootOrig, opts);
        assertEquals(1, res.nativeLeafCount());
        assertEquals(1, res.fallbackLeafCount());
        assertEquals(1, decodedInputs.size(), "Residual decoder must run exactly ONCE at compile time");

        // Verify the residual JSON sent to decoder contains ONLY `equipment` (not `flags`)!
        JsonObject sent = decodedInputs.get(0).getAsJsonObject();
        assertEquals("minecraft:entity_properties", sent.get("condition").getAsString());
        JsonObject sentPred = sent.getAsJsonObject("predicate");
        assertTrue(sentPred.has("equipment"));
        assertFalse(sentPred.has("flags"));

        // Verify the IR contains BOTH native PRED_ENTITY_FLAGS AND pre-decoded PRED_RESIDUAL_COND(decodedResidual)!
        assertTrue(containsOp(res.expr(), OpRegistry.PRED_ENTITY_FLAGS));
        List<Object> residualObjs = collectResidualObjects(res.expr());
        assertEquals(1, residualObjs.size());
        assertSame(decodedResidual, residualObjs.get(0));
        assertTrue(Expr.mayHaveSideEffects(res.expr()), "Residual condition must be marked side-effecting");
    }

    @Test
    void cycleDepthAndNodeBudgetGuardsTerminateSafely() {
        // 1. Mutual cycle: ns:a -> ns:b -> ns:a folds natively to Expr.FALSE (matching Vanilla pushVisitedElement == false)
        Map<ResourceId, ResolvedPredicate> cyclic = Map.of(
                ResourceId.of("ns", "a"), ResolvedPredicate.of(JsonParser.parseString("{\"condition\":\"minecraft:reference\",\"name\":\"ns:b\"}")),
                ResourceId.of("ns", "b"), ResolvedPredicate.of(JsonParser.parseString("{\"condition\":\"minecraft:reference\",\"name\":\"ns:a\"}"))
        );
        var cycRes = lowerer.lowerNamed(ResourceId.of("ns", "a"),
                new Options(cyclic::get, Map.of(), PredicateLowerer.ContextMode.COMMAND, null));
        assertTrue(cycRes.fullyNative());
        assertEquals(Expr.FALSE, cycRes.expr());

        // 2. Deep nesting guard (exceeds custom maxNestingDepth=4)
        JsonPredicateLowerer tightLowerer = JsonPredicateLowerer.builder()
                .maxNestingDepth(4)
                .maxExpandedNodes(12)
                .build();
        JsonObject deep = JsonParser.parseString("{\"condition\":\"minecraft:weather_check\",\"raining\":true}").getAsJsonObject();
        for (int i = 0; i < 8; i++) {
            JsonObject wrap = new JsonObject();
            wrap.addProperty("condition", "minecraft:inverted");
            wrap.add("term", deep);
            deep = wrap;
        }
        var deepRes = tightLowerer.lower(deep);
        assertFalse(deepRes.fullyNative(), "Nesting depth > 4 must fall back cleanly");

        // 3. Diamond DAG exceeding node budget (12) terminates cleanly without blowup!
        JsonElement leaf = JsonParser.parseString("{\"condition\":\"minecraft:weather_check\",\"raining\":true}");
        JsonElement d0 = JsonParser.parseString("{\"condition\":\"minecraft:all_of\",\"terms\":[\"ns:d1\",\"ns:d1\",\"ns:d1\"]}");
        JsonElement d1 = JsonParser.parseString("{\"condition\":\"minecraft:all_of\",\"terms\":[\"ns:d2\",\"ns:d2\",\"ns:d2\"]}");
        JsonElement d2 = JsonParser.parseString("{\"condition\":\"minecraft:all_of\",\"terms\":[\"ns:leaf\",\"ns:leaf\",\"ns:leaf\"]}");
        Map<ResourceId, ResolvedPredicate> dag = Map.of(
                ResourceId.of("ns", "d0"), ResolvedPredicate.of(d0),
                ResourceId.of("ns", "d1"), ResolvedPredicate.of(d1),
                ResourceId.of("ns", "d2"), ResolvedPredicate.of(d2),
                ResourceId.of("ns", "leaf"), ResolvedPredicate.of(leaf)
        );
        var dagRes = tightLowerer.lowerNamed(ResourceId.of("ns", "d0"),
                new Options(dag::get, Map.of(), PredicateLowerer.ContextMode.COMMAND, null));
        assertFalse(dagRes.fullyNative(), "Oversized diamond DAG must trip node budget and fall back cleanly");
    }

    @Test
    void modularRegistrySupportsCustomConditionHandlerAndObjectiveKinds() {
        JsonPredicateLowerer custom = JsonPredicateLowerer.builder()
                .register("mymod:always_on", (obj, ctx) -> {
                    ctx.markNativeLeaf();
                    return Expr.TRUE;
                })
                .build();
        var r = custom.lower(JsonParser.parseString("{\"condition\":\"mymod:always_on\"}"));
        assertTrue(r.fullyNative());
        assertEquals(Expr.TRUE, r.expr());

        // Criterion objective propagates isDummy=false into ScoreSlot!
        String scoreJson = "{\"condition\":\"minecraft:entity_scores\",\"entity\":\"this\",\"scores\":{\"deaths\":1}}";
        var sr = lowerer.lower(JsonParser.parseString(scoreJson), null,
                new Options(null, Map.of("deaths", ObjectiveKind.CRITERION), PredicateLowerer.ContextMode.COMMAND, null));
        assertTrue(sr.fullyNative());
        assertTrue(sr.expr().toString().contains("isDummy=false"));
    }

    @Test
    void fullyUnsupportedSubfieldsPreserveOriginalRootAndThrowingDecoderFailsClosed() {
        // 1. Fully unsupported entity_properties preserves original root object without calling decoder!
        String allUnsupEnt = "{\"condition\":\"minecraft:entity_properties\",\"entity\":\"this\",\"predicate\":{\"equipment\":{}}}";
        FakeLootCondition origEnt = new FakeLootCondition("orig_ent");
        AtomicInteger calls = new AtomicInteger();
        var entRes = lowerer.lower(JsonParser.parseString(allUnsupEnt), origEnt,
                new Options(null, Map.of(), PredicateLowerer.ContextMode.COMMAND, el -> {
                    calls.incrementAndGet();
                    return new FakeLootCondition("should_not_decode");
                }));
        assertEquals(0, calls.get());
        assertSame(origEnt, ((Expr.Const) ((Expr.Query) entRes.expr()).args().get(0)).value());

        // 2. Fully unsupported location_check preserves original root object without calling decoder!
        String allUnsupLoc = "{\"condition\":\"minecraft:location_check\",\"predicate\":{\"structures\":\"minecraft:village\"}}";
        FakeLootCondition origLoc = new FakeLootCondition("orig_loc");
        var locRes = lowerer.lower(JsonParser.parseString(allUnsupLoc), origLoc,
                new Options(null, Map.of(), PredicateLowerer.ContextMode.COMMAND, el -> {
                    calls.incrementAndGet();
                    return new FakeLootCondition("should_not_decode");
                }));
        assertEquals(0, calls.get());
        assertSame(origLoc, ((Expr.Const) ((Expr.Query) locRes.expr()).args().get(0)).value());

        // 3. Throwing residual decoder falls back cleanly to PREDICATE_EVAL_INLINE without crashing!
        String partial = "{\"condition\":\"minecraft:entity_properties\",\"entity\":\"this\",\"predicate\":{\"flags\":{\"is_sneaking\":true},\"equipment\":{}}}";
        var safeRes = lowerer.lower(JsonParser.parseString(partial), null,
                new Options(null, Map.of(), PredicateLowerer.ContextMode.COMMAND, el -> {
                    throw new IllegalStateException("codec decode failure");
                }));
        assertEquals(1, safeRes.nativeLeafCount());
        assertEquals(1, safeRes.fallbackLeafCount());
        assertTrue(containsOp(safeRes.expr(), OpRegistry.PREDICATE_EVAL_INLINE));
    }

    @Test
    void mc263TypeSchemaPreservesExact32BitIntBoundsAndScoresAbove2To24() {
        JsonPredicateLowerer lowerer = JsonPredicateLowerer.DEFAULT;
        // 16777217 (2^24 + 1) rounds to 16777216 under 32-bit float; MC 26.3+ "type" schema uses exact int!
        String entityScores263 = """
                {
                  "type": "minecraft:entity_scores",
                  "entity": "this",
                  "scores": { "big": 16777217 }
                }
                """;
        var res1 = lowerer.lowerJsonString(entityScores263, null, Options.DEFAULT_COMMAND);
        assertTrue(res1.fullyNative());
        assertTrue(containsIntConst(res1.expr(), 16777217),
                "MC 26.3+ entity_scores must preserve exact 32-bit int 16777217, got: " + res1.expr());
        assertFalse(containsIntConst(res1.expr(), 16777216),
                "MC 26.3+ entity_scores must NOT float-truncate 16777217 to 16777216");

        String valueCheck263 = """
                {
                  "type": "minecraft:value_check",
                  "value": { "type": "minecraft:score", "target": "this", "score": "big" },
                  "range": { "min": 16777217, "max": 16777219 }
                }
                """;
        var res2 = lowerer.lowerJsonString(valueCheck263, null, Options.DEFAULT_COMMAND);
        assertTrue(res2.fullyNative());
        assertFalse(containsOp(res2.expr(), OpRegistry.PRED_ROUND_SCALED),
                "MC 26.3+ ints.ScoreboardValue must NOT emit float-rounding PRED_ROUND_SCALED");
        assertTrue(containsRangeBounds(res2.expr(), 16777217, 16777219),
                "MC 26.3+ value_check must preserve exact int range [16777217..16777219], got: " + res2.expr());
    }

    @Test
    void mc263BudgetOverflowFallbackUsesNamedRefForStringsAndTypeKeyForArrays() {
        // Tight node budget = 2 so array of string refs + objects overflows mid-list
        JsonPredicateLowerer tight = JsonPredicateLowerer.builder()
                .maxRefDepth(16).maxExpandedNodes(2).maxNestingDepth(16).build();
        List<JsonElement> decodedNodes = new ArrayList<>();
        Options opts = new Options(
                id -> null,
                Map.of(),
                PredicateLowerer.ContextMode.COMMAND,
                el -> {
                    decodedNodes.add(el.deepCopy());
                    // Simulate MC 26.3+ DIRECT_CODEC: only accepts JsonObject with "type" (never "condition" / String / JsonArray)
                    if (el.isJsonObject() && el.getAsJsonObject().has("type") && !el.getAsJsonObject().has("condition")) {
                        return new FakeLootCondition(el.toString());
                    }
                    return null;
                });

        // 1. Array of bare string refs hitting budget overflow must produce a valid "type": "minecraft:all_of" residual
        var resArr = tight.lowerJsonString("[\"ns:p1\", \"ns:p2\", \"ns:p3\"]", null, opts);
        assertFalse(containsOp(resArr.expr(), OpRegistry.PREDICATE_EVAL_INLINE),
                "MC 26.3+ array overflow must decode cleanly via 'type' discriminator, not fail to inline JSON: " + resArr.expr());
        assertTrue(containsOp(resArr.expr(), FrontendOps.PRED_RESIDUAL_COND),
                "Expected decoded residual condition on MC 26.3+ array overflow");

        // 2. Single bare string reference hitting depth/budget overflow must emit PREDICATE_EVAL_REF (never raw String to DIRECT_CODEC)
        JsonPredicateLowerer tiny = JsonPredicateLowerer.builder()
                .maxRefDepth(1).maxExpandedNodes(1).maxNestingDepth(16).build();
        var resStr = tiny.lowerJsonString("{\"type\":\"minecraft:inverted\",\"term\":\"ns:leaf\"}", null, opts);
        assertTrue(containsOp(resStr.expr(), OpRegistry.PREDICATE_EVAL_REF),
                "Bare string reference fallback must emit PREDICATE_EVAL_REF, got: " + resStr.expr());
        assertFalse(containsOp(resStr.expr(), OpRegistry.PREDICATE_EVAL_INLINE));
    }

    private static boolean containsIntConst(Expr e, int target) {
        if (e instanceof Expr.Const c) return c.value() instanceof Integer i && i == target;
        if (e instanceof Expr.Unary u) return containsIntConst(u.operand(), target);
        if (e instanceof Expr.Binary b) return containsIntConst(b.lhs(), target) || containsIntConst(b.rhs(), target);
        if (e instanceof Expr.InRange ir) return containsIntConst(ir.value(), target);
        if (e instanceof Expr.Query q) {
            for (Expr a : q.args()) if (containsIntConst(a, target)) return true;
        }
        return false;
    }

    private static boolean containsRangeBounds(Expr e, int min, int max) {
        if (e instanceof Expr.InRange ir) {
            return Integer.valueOf(min).equals(ir.range().min()) && Integer.valueOf(max).equals(ir.range().max());
        }
        if (e instanceof Expr.Unary u) return containsRangeBounds(u.operand(), min, max);
        if (e instanceof Expr.Binary b) return containsRangeBounds(b.lhs(), min, max) || containsRangeBounds(b.rhs(), min, max);
        return false;
    }

    // ---- Helpers ----

    private static boolean containsOp(Expr e, OpDesc desc) {
        if (e instanceof Expr.Query q) {
            if (q.desc().equals(desc)) return true;
            for (Expr a : q.args()) if (containsOp(a, desc)) return true;
            return false;
        }
        if (e instanceof Expr.Unary u) return containsOp(u.operand(), desc);
        if (e instanceof Expr.Binary b) return containsOp(b.lhs(), desc) || containsOp(b.rhs(), desc);
        if (e instanceof Expr.InRange ir) return containsOp(ir.value(), desc);
        return false;
    }

    private static List<Object> collectResidualObjects(Expr e) {
        List<Object> out = new ArrayList<>();
        collectResidualRec(e, out);
        return out;
    }

    private static void collectResidualRec(Expr e, List<Object> out) {
        if (e instanceof Expr.Query q) {
            if (q.desc().equals(FrontendOps.PRED_RESIDUAL_COND) && !q.args().isEmpty()
                    && q.args().get(0) instanceof Expr.Const c) {
                out.add(c.value());
            }
            for (Expr a : q.args()) collectResidualRec(a, out);
        } else if (e instanceof Expr.Unary u) {
            collectResidualRec(u.operand(), out);
        } else if (e instanceof Expr.Binary b) {
            collectResidualRec(b.lhs(), out);
            collectResidualRec(b.rhs(), out);
        } else if (e instanceof Expr.InRange ir) {
            collectResidualRec(ir.value(), out);
        }
    }
}
