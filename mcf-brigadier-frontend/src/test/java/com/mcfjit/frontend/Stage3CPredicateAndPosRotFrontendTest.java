package com.mcfjit.frontend;

import com.google.gson.JsonElement;
import com.google.gson.JsonParser;
import com.mcfjit.frontend.lift.BrigadierToIrLifter;
import com.mcfjit.frontend.packrat.BrigadierIncrementalMacroEngine;
import com.mcfjit.frontend.packrat.PackratEngineConfig;
import com.mcfjit.frontend.packrat.TestPackratArgumentBindings;
import com.mcfjit.frontend.packrat.fusion.SpineStageExtractor;
import com.mcfjit.frontend.predicate.JsonPredicateLowerer;
import com.mcfjit.ir.model.*;
import com.mcfjit.ir.parser.PredicateLowerer;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Stage 3C unit tests for {@code :mcf-brigadier-frontend}:
 * <ul>
 *   <li>{@link JsonPredicateLowerer} parity for all Bucket-A native predicates ({@code team},
 *       {@code fluid}, {@code stepping_on}, {@code periodic_tick}, empty {@code vehicle}/{@code passenger}/
 *       {@code targeted_entity}, MC 26.3+ {@code minecraft:} keys + {@code entity_type}), plus per-leaf
 *       residual preservation for {@code slots}/{@code equipment}/{@code structures}/ranged fluid state/
 *       non-empty nested relations.</li>
 *   <li>Dynamic {@code $execute positioned $(pos) run <native IR>} and
 *       {@code $execute rotated $(rot) run <native IR>} lifting through Packrat {@code PARSED_VALUE}
 *       holes with {@code fullyNative == true} and exact anchor-reset IR semantics.</li>
 * </ul>
 */
class Stage3CPredicateAndPosRotFrontendTest {

    @Test
    void jsonPredicateLowererMatchesPredicateLowererOnAllBucketAPredicates() {
        TestBrigadierFixture fixture = new TestBrigadierFixture();
        JsonPredicateLowerer.Options opts = new JsonPredicateLowerer.Options(
                null, Map.of(), PredicateLowerer.ContextMode.COMMAND, fixture.unpacker::decodeResidualPredicate);

        String[] nativeDocs = {
                """
                {"condition":"minecraft:entity_properties","entity":"this","predicate":{"team":"gold"}}
                """,
                """
                {"condition":"minecraft:location_check","predicate":{"fluid":{"fluids":"minecraft:water","state":{"falling":"false"}}}}
                """,
                """
                {"condition":"minecraft:location_check","predicate":{"fluid":{"fluids":"#minecraft:lava"}}}
                """,
                """
                {"condition":"minecraft:entity_properties","entity":"this","predicate":{"stepping_on":{"block":{"blocks":"minecraft:stone"},"fluid":{"fluids":"minecraft:empty"}}}}
                """,
                """
                {"condition":"minecraft:entity_properties","entity":"this","predicate":{"stepping_on":{}}}
                """,
                """
                {"type":"minecraft:entity_properties","entity":"this","predicate":{"minecraft:entity_type":"minecraft:pig","minecraft:team":"blue","minecraft:periodic_tick":10,"minecraft:vehicle":{},"minecraft:passenger":{},"minecraft:targeted_entity":{}}}
                """
        };

        for (String doc : nativeDocs) {
            JsonElement el = JsonParser.parseString(doc);
            PredicateLowerer.LowerResult jsonLr = JsonPredicateLowerer.DEFAULT.lower(el, null, null, opts);
            PredicateLowerer.LowerResult irLr = PredicateLowerer.lowerInline(doc);
            assertTrue(jsonLr.fullyNative(), "JsonPredicateLowerer must lower natively: " + doc);
            assertTrue(irLr.fullyNative(), "PredicateLowerer must lower natively: " + doc);
            assertEquals(irLr.expr(), jsonLr.expr(), "IR expressions must be identical for: " + doc);
        }

        // Empty fluid list -> static FALSE
        JsonElement emptyFluid = JsonParser.parseString(
                "{\"condition\":\"minecraft:location_check\",\"predicate\":{\"fluid\":{\"fluids\":[]}}}");
        PredicateLowerer.LowerResult emptyLr = JsonPredicateLowerer.DEFAULT.lower(emptyFluid, null, null, opts);
        assertTrue(emptyLr.fullyNative());
        assertEquals(Expr.FALSE, emptyLr.expr());

        // Partial residual preserves MC 26.3+ discriminator `"type"` and original `"minecraft:slots"` key!
        String mixed26 = """
                {
                  "type": "minecraft:entity_properties",
                  "entity": "this",
                  "predicate": {
                    "minecraft:team": "red",
                    "minecraft:slots": { "weapon.mainhand": { "items": "minecraft:stick" } }
                  }
                }
                """;
        PredicateLowerer.LowerResult mixedLr = JsonPredicateLowerer.DEFAULT.lower(
                JsonParser.parseString(mixed26), null, null, opts);
        assertFalse(mixedLr.fullyNative());
        assertEquals(1, mixedLr.nativeLeafCount());
        assertEquals(1, mixedLr.fallbackLeafCount());
        assertTrue(mixedLr.expr().toString().contains("pred.entity_team"));
        assertTrue(mixedLr.expr().toString().contains("\"type\":\"minecraft:entity_properties\""));
        assertTrue(mixedLr.expr().toString().contains("\"minecraft:slots\""));
    }

    @Test
    void dynamicExecutePositionedAndRotatedLiftToFullyNativeIrWithParsedValueBridge() {
        TestBrigadierFixture fixture = new TestBrigadierFixture();
        BrigadierIncrementalMacroEngine<TestBrigadierFixture.TestSource> engine =
                BrigadierIncrementalMacroEngine.create(
                        fixture.dispatcher,
                        TestPackratArgumentBindings.createFixtureRegistry(fixture),
                        fixture.unpacker,
                        PackratEngineConfig.PRODUCTION);
        TestBrigadierFixture.TestSource src = new TestBrigadierFixture.TestSource("compile", new ArrayList<>());
        BrigadierToIrLifter lifter = new BrigadierToIrLifter();

        // 1. `$execute positioned $(pos) run scoreboard players add @s hits 1`
        String posTemplate = "execute positioned $(pos) run scoreboard players add @s hits 1";
        for (String samplePos : List.of("10 64 10", "~1 ~2 ~3", "^ ^ ^5")) {
            SpineStageExtractor.ExtractedSpine<TestBrigadierFixture.TestSource> posSpine =
                    TestPackratArgumentBindings.extractSampleSpine(
                            engine, posTemplate, Map.of("pos", samplePos), src, 0);
            assertNotNull(posSpine, "Spine extraction must succeed for samplePos=" + samplePos);

            BrigadierToIrLifter.LiftedSpineIr lifted = lifter.liftExtractedSpine(
                    ResourceId.parse("test:dyn_pos"), posSpine, 1, fixture.unpacker,
                    BrigadierToIrLifter.LiftOptions.DEFAULT);
            assertNotNull(lifted, "Lifting must succeed for samplePos=" + samplePos);
            assertTrue(lifted.fullyNative(),
                    "Dynamic execute positioned $(pos) run <native> MUST stay fullyNative=true! IR: " + lifted.irFunction().body());
            String irStr = lifted.irFunction().body().toString();
            assertTrue(irStr.contains("ctx.eval_parsed_pos"), "Must emit EVAL_PARSED_POS query: " + irStr);
            assertTrue(irStr.contains("ctx.vec3_x") && irStr.contains("ctx.vec3_y") && irStr.contains("ctx.vec3_z"),
                    "Must extract VEC3_X/Y/Z cleanly: " + irStr);
            assertTrue(irStr.contains("CTX_ANCHOR") || irStr.contains("ANCHOR"),
                    "Must reset CTX_ANCHOR to FEET: " + irStr);
        }

        // 2. `$execute rotated $(rot) run scoreboard players add @s hits 1`
        String rotTemplate = "execute rotated $(rot) run scoreboard players add @s hits 1";
        for (String sampleRot : List.of("90 45", "~90 ~-15")) {
            SpineStageExtractor.ExtractedSpine<TestBrigadierFixture.TestSource> rotSpine =
                    TestPackratArgumentBindings.extractSampleSpine(
                            engine, rotTemplate, Map.of("rot", sampleRot), src, 0);
            assertNotNull(rotSpine, "Spine extraction must succeed for sampleRot=" + sampleRot);

            BrigadierToIrLifter.LiftedSpineIr lifted = lifter.liftExtractedSpine(
                    ResourceId.parse("test:dyn_rot"), rotSpine, 1, fixture.unpacker,
                    BrigadierToIrLifter.LiftOptions.DEFAULT);
            assertNotNull(lifted, "Lifting must succeed for sampleRot=" + sampleRot);
            assertTrue(lifted.fullyNative(),
                    "Dynamic execute rotated $(rot) run <native> MUST stay fullyNative=true! IR: " + lifted.irFunction().body());
            String irStr = lifted.irFunction().body().toString();
            assertTrue(irStr.contains("ctx.eval_parsed_rot"), "Must emit EVAL_PARSED_ROT query: " + irStr);
            assertTrue(irStr.contains("ctx.rot_yaw") && irStr.contains("ctx.rot_pitch"),
                    "Must extract ROT_YAW/ROT_PITCH cleanly: " + irStr);
            assertFalse(irStr.contains("ANCHOR"), "execute rotated MUST NOT touch CTX_ANCHOR!");
        }

        // 3. Chained `$execute anchored eyes positioned $(pos) rotated $(rot) run scoreboard players set @s ok 1`
        String chained = "execute anchored eyes positioned $(pos) rotated $(rot) run scoreboard players set @s ok 1";
        SpineStageExtractor.ExtractedSpine<TestBrigadierFixture.TestSource> chainSpine =
                TestPackratArgumentBindings.extractSampleSpine(
                        engine, chained, Map.of("pos", "^ ^ ^5", "rot", "~45 ~-10"), src, 0);
        BrigadierToIrLifter.LiftedSpineIr chainLifted = lifter.liftExtractedSpine(
                ResourceId.parse("test:dyn_chain"), chainSpine, 1, fixture.unpacker,
                BrigadierToIrLifter.LiftOptions.DEFAULT);
        assertNotNull(chainLifted);
        assertTrue(chainLifted.fullyNative(), "Chained anchored + positioned $(pos) + rotated $(rot) must stay fullyNative=true!");
        String chainStr = chainLifted.irFunction().body().toString();
        assertTrue(chainStr.contains("ctx.eval_parsed_pos") && chainStr.contains("ctx.eval_parsed_rot"));
    }
}
