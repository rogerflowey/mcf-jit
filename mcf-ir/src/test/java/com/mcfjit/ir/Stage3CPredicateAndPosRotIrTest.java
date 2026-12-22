package com.mcfjit.ir;

import com.mcfjit.ir.analysis.EffectAnalyzer;
import com.mcfjit.ir.analysis.EffectSummary;
import com.mcfjit.ir.interp.MockEntity;
import com.mcfjit.ir.interp.MockWorld;
import com.mcfjit.ir.interp.VanillaReferenceInterpreter;
import com.mcfjit.ir.model.*;
import com.mcfjit.ir.parser.PredicateLowerer;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Stage 3C unit tests for {@code :mcf-ir}:
 * <ul>
 *   <li>Bucket A lightweight native predicate lowering ({@code team}, {@code fluid}, {@code stepping_on},
 *       {@code periodic_tick}, empty {@code vehicle}/{@code passenger}/{@code targeted_entity},
 *       MC 26.3+ {@code entity_type} &amp; {@code minecraft:} key prefix support) while keeping
 *       complex/non-empty/ranged leaves in per-leaf residual.</li>
 *   <li>Explicit {@link EffectSummary} soundness on all new Stage 3C {@link OpRegistry} ops (including
 *       {@code PRED_ENTITY_TEAM} aliasing {@link EntityFieldId#TEAM} writes, {@code PRED_FLUID_MATCHES}
 *       reading blocks, {@code EVAL_PARSED_POS} reading 5D ctx + eye-height fields).</li>
 *   <li>10 fixed {@link IrOp} permitted subclasses invariant &amp; {@link VanillaReferenceInterpreter}
 *       evaluation parity.</li>
 * </ul>
 */
class Stage3CPredicateAndPosRotIrTest {

    @Test
    void fixedTenIrOpsInvariantHolds() {
        Class<?>[] permitted = IrOp.class.getPermittedSubclasses();
        assertNotNull(permitted);
        assertEquals(10, permitted.length, "Orthogonal IR v2 MUST keep strictly 10 fixed IrOps");
    }

    @Test
    void bucketATeamLowersNativelyAndAliasesTeamFieldEffect() {
        String json = """
                {
                  "condition": "minecraft:entity_properties",
                  "entity": "this",
                  "predicate": {
                    "team": "red"
                  }
                }
                """;
        PredicateLowerer.LowerResult lr = PredicateLowerer.lowerInline(json);
        assertTrue(lr.fullyNative(), "team predicate should lower 100% natively");
        assertEquals(1, lr.nativeLeafCount());
        assertEquals(0, lr.fallbackLeafCount());
        assertTrue(lr.expr().toString().contains("pred.entity_team"));

        // Verify explicit EffectSummary reads EntityFieldId.TEAM
        EffectSummary teamEff = OpRegistry.PRED_ENTITY_TEAM.computeEffect(List.of(Expr.Const.ofString("red")), null);
        assertTrue((teamEff.ctxReadMask() & StateLoc.CTX_EXECUTOR_MASK) != 0);
        assertTrue((teamEff.entities().readFieldMask() & EntityFieldId.TEAM.bitMask()) != 0,
                "PRED_ENTITY_TEAM must report EntityFieldId.TEAM read so team mutations invalidate CSE/LICM!");

        // Interpreter parity
        MockWorld world = new MockWorld();
        MockEntity red = world.spawnEntity("minecraft:zombie", "z1", 0, 64, 0);
        red.setTeam("red");
        MockEntity blue = world.spawnEntity("minecraft:zombie", "z2", 0, 64, 0);
        blue.setTeam("blue");
        MockEntity none = world.spawnEntity("minecraft:zombie", "z3", 0, 64, 0);

        assertTrue(evalPred(lr.expr(), world, red, 0, 64, 0));
        assertFalse(evalPred(lr.expr(), world, blue, 0, 64, 0));
        assertFalse(evalPred(lr.expr(), world, none, 0, 64, 0));
    }

    @Test
    void bucketAFluidPredicateLowersNativelyForIdsTagsExactStatesAndEmpty() {
        // 1. Single fluid ID + exact state
        String waterSource = """
                {
                  "condition": "minecraft:location_check",
                  "predicate": {
                    "fluid": {
                      "fluids": "minecraft:water",
                      "state": { "falling": "false" }
                    }
                  }
                }
                """;
        PredicateLowerer.LowerResult lr = PredicateLowerer.lowerInline(waterSource);
        assertTrue(lr.fullyNative());
        assertTrue(lr.expr().toString().contains("pred.fluid_matches"));

        MockWorld world = new MockWorld();
        world.defineFluidTag("minecraft:water", "minecraft:water", "minecraft:flowing_water");
        world.setFluid(2, 64, 2, "minecraft:water", Map.of("falling", "false"));
        world.setFluid(3, 64, 2, "minecraft:water", Map.of("falling", "true"));
        world.setFluid(4, 64, 2, "minecraft:lava", Map.of("falling", "false"));
        world.setChunkLoaded(10, 10, false);

        assertTrue(evalPred(lr.expr(), world, null, 2.5, 64.5, 2.5));
        assertFalse(evalPred(lr.expr(), world, null, 3.5, 64.5, 2.5));
        assertFalse(evalPred(lr.expr(), world, null, 4.5, 64.5, 2.5));
        assertFalse(evalPred(lr.expr(), world, null, 165.0, 64.0, 165.0), "Unloaded chunk must return false");

        // 2. Fluid #tag
        String tagJson = """
                {
                  "condition": "minecraft:location_check",
                  "predicate": {
                    "fluid": { "fluids": "#minecraft:water" }
                  }
                }
                """;
        PredicateLowerer.LowerResult tagLr = PredicateLowerer.lowerInline(tagJson);
        assertTrue(tagLr.fullyNative());
        assertTrue(evalPred(tagLr.expr(), world, null, 2.5, 64.5, 2.5));
        assertFalse(evalPred(tagLr.expr(), world, null, 4.5, 64.5, 2.5));

        // 3. Explicitly empty fluids list -> folds statically to Expr.FALSE
        String emptyList = """
                {
                  "condition": "minecraft:location_check",
                  "predicate": {
                    "fluid": { "fluids": [] }
                  }
                }
                """;
        PredicateLowerer.LowerResult emptyLr = PredicateLowerer.lowerInline(emptyList);
        assertTrue(emptyLr.fullyNative());
        assertEquals(Expr.FALSE, emptyLr.expr());

        // 4. Ranged fluid state `{min, max}` -> falls back cleanly per-leaf!
        String rangedState = """
                {
                  "condition": "minecraft:location_check",
                  "predicate": {
                    "fluid": {
                      "fluids": "minecraft:flowing_water",
                      "state": { "level": { "min": 1, "max": 4 } }
                    }
                  }
                }
                """;
        PredicateLowerer.LowerResult rangedLr = PredicateLowerer.lowerInline(rangedState);
        assertFalse(rangedLr.fullyNative(), "Ranged fluid state must fail closed to residual fallback");
        assertEquals(1, rangedLr.fallbackLeafCount());
    }

    @Test
    void bucketASteppingOnLowersNativelyIncludingEmptyAndPartialResidual() {
        String stepStone = """
                {
                  "condition": "minecraft:entity_properties",
                  "entity": "this",
                  "predicate": {
                    "stepping_on": {
                      "block": { "blocks": "minecraft:emerald_block" }
                    }
                  }
                }
                """;
        PredicateLowerer.LowerResult lr = PredicateLowerer.lowerInline(stepStone);
        assertTrue(lr.fullyNative());
        assertTrue(lr.expr().toString().contains("pred.stepping_on_ready"));
        assertTrue(lr.expr().toString().contains("pred.entity_on_pos_y"));

        MockWorld world = new MockWorld();
        world.setBlock(5, 63, 5, "minecraft:emerald_block");
        MockEntity grounded = world.spawnEntity("minecraft:zombie", "g", 5.5, 64.0, 5.5);
        grounded.setOnGround(true);
        MockEntity airborne = world.spawnEntity("minecraft:zombie", "a", 5.5, 64.0, 5.5);
        airborne.setOnGround(false);
        MockEntity elsewhere = world.spawnEntity("minecraft:zombie", "e", 0.5, 64.0, 0.5);
        elsewhere.setOnGround(true);

        assertTrue(evalPred(lr.expr(), world, grounded, 0, 0, 0));
        assertFalse(evalPred(lr.expr(), world, airborne, 0, 0, 0));
        assertFalse(evalPred(lr.expr(), world, elsewhere, 0, 0, 0));

        // Empty stepping_on: {} STILL emits pred.stepping_on_ready!
        String emptyStep = """
                {"condition":"minecraft:entity_properties","entity":"this","predicate":{"stepping_on":{}}}
                """;
        PredicateLowerer.LowerResult emptyLr = PredicateLowerer.lowerInline(emptyStep);
        assertTrue(emptyLr.fullyNative());
        assertTrue(emptyLr.expr().toString().contains("pred.stepping_on_ready"));
        assertTrue(evalPred(emptyLr.expr(), world, grounded, 0, 0, 0));
        assertFalse(evalPred(emptyLr.expr(), world, airborne, 0, 0, 0));

        // Mixed stepping_on with structures -> native block check + residual structures!
        String mixedStep = """
                {
                  "condition": "minecraft:entity_properties",
                  "entity": "this",
                  "predicate": {
                    "stepping_on": {
                      "block": { "blocks": "minecraft:emerald_block" },
                      "structures": "minecraft:village_plains"
                    }
                  }
                }
                """;
        PredicateLowerer.LowerResult mixedLr = PredicateLowerer.lowerInline(mixedStep);
        assertFalse(mixedLr.fullyNative());
        assertTrue(mixedLr.nativeLeafCount() >= 1);
        assertEquals(1, mixedLr.fallbackLeafCount());
    }

    @Test
    void bucketAPeriodicTickEmptyRelationsAndMc263KeysLowerNativelyWhileNonEmptyRelationsStayResidual() {
        String nativeJson = """
                {
                  "type": "minecraft:entity_properties",
                  "entity": "this",
                  "predicate": {
                    "minecraft:entity_type": "minecraft:zombie",
                    "minecraft:team": "alpha",
                    "minecraft:periodic_tick": 20,
                    "minecraft:vehicle": {},
                    "minecraft:passenger": {},
                    "minecraft:targeted_entity": {}
                  }
                }
                """;
        PredicateLowerer.LowerResult lr = PredicateLowerer.lowerInline(nativeJson);
        assertTrue(lr.fullyNative(), "MC 26.3+ prefixed Bucket-A keys must lower 100% natively");
        assertEquals(6, lr.nativeLeafCount());

        MockWorld world = new MockWorld();
        MockEntity horse = world.spawnEntity("minecraft:horse", "h", 0, 64, 0);
        MockEntity passenger = world.spawnEntity("minecraft:skeleton", "p", 0, 64, 0);
        MockEntity target = world.spawnEntity("minecraft:player", "t", 5, 64, 5);
        MockEntity zombie = world.spawnEntity("minecraft:zombie", "z", 0, 64, 0);
        zombie.setTeam("alpha");
        zombie.setTickCount(40);
        zombie.setVehicle(horse);
        zombie.addPassenger(passenger);
        zombie.setTarget(target);

        assertTrue(evalPred(lr.expr(), world, zombie, 0, 64, 0));

        zombie.setTickCount(41);
        assertFalse(evalPred(lr.expr(), world, zombie, 0, 64, 0));
        zombie.setTickCount(40);
        zombie.setTarget(null);
        assertFalse(evalPred(lr.expr(), world, zombie, 0, 64, 0));

        // Non-empty nested vehicle/passenger/targeted_entity stay in residual (no recursive AST bloat!)
        String nonEmptyVehicle = """
                {
                  "condition": "minecraft:entity_properties",
                  "entity": "this",
                  "predicate": {
                    "team": "alpha",
                    "vehicle": { "type": "minecraft:horse" },
                    "slots": { "weapon.mainhand": { "items": "minecraft:diamond_sword" } }
                  }
                }
                """;
        PredicateLowerer.LowerResult resLr = PredicateLowerer.lowerInline(nonEmptyVehicle);
        assertFalse(resLr.fullyNative());
        assertEquals(1, resLr.nativeLeafCount(), "Only team should be native; non-empty vehicle and slots stay residual");
        assertEquals(1, resLr.fallbackLeafCount());
    }

    @Test
    void evalParsedPosAndRotOpsHaveExplicitEffectsAndExactInterpreterParity() {
        EffectSummary posEff = OpRegistry.EVAL_PARSED_POS.computeEffect(
                List.of(Expr.ZERO_FLT, Expr.ZERO_FLT, Expr.ZERO_INT, Expr.Const.ofObj("0 0 0")), null);
        assertEquals(
                StateLoc.CTX_POS_MASK | StateLoc.CTX_ROT_MASK | StateLoc.CTX_ANCHOR_MASK
                        | StateLoc.CTX_EXECUTOR_MASK | StateLoc.CTX_DIM_MASK,
                posEff.ctxReadMask());
        assertTrue((posEff.entities().readFieldMask() & EntityFieldId.ATTRIBUTES.bitMask()) != 0);

        EffectSummary rotEff = OpRegistry.EVAL_PARSED_ROT.computeEffect(
                List.of(Expr.ZERO_FLT, Expr.ZERO_FLT, Expr.Const.ofObj("0 0")), null);
        assertEquals(StateLoc.CTX_ROT_MASK | StateLoc.CTX_DIM_MASK, rotEff.ctxReadMask());

        // Execute IR using EVAL_PARSED_POS (anchored eyes + local ^ ^ ^5 -> resets anchor to FEET!) + EVAL_PARSED_ROT
        MockWorld world = new MockWorld();
        MockEntity exec = world.spawnEntity("minecraft:player", "steve", 10.0, 64.0, 20.0);
        exec.setEyeHeight(1.62);

        StateLoc.Local vecLoc = new StateLoc.Local(0, ValueType.OBJECT);
        Expr vecLoad = new Expr.Load(vecLoc, ValueType.OBJECT);
        StateLoc.Local rotLoc = new StateLoc.Local(1, ValueType.OBJECT);
        Expr rotLoad = new Expr.Load(rotLoc, ValueType.OBJECT);

        IrFunction fn = new IrFunction(
                ResourceId.parse("test:pos_rot"),
                FunctionKind.STRUCTURED_MACRO,
                List.of(
                        new MacroParamSchema("pos", MacroParamSchema.MacroParamType.ANY),
                        new MacroParamSchema("rot", MacroParamSchema.MacroParamType.ANY)),
                Region.of(
                        new IrOp.WriteState(StateLoc.CTX_ANCHOR, Expr.Const.ofInt(AnchorKind.EYES.flagBit()), false, 1),
                        new IrOp.WriteState(vecLoc, new Expr.Query(OpRegistry.EVAL_PARSED_POS, List.of(
                                new Expr.Load(StateLoc.CTX_YAW, ValueType.FLOAT),
                                new Expr.Load(StateLoc.CTX_PITCH, ValueType.FLOAT),
                                new Expr.Load(StateLoc.CTX_ANCHOR, ValueType.INT),
                                new Expr.MacroArg("pos", ValueType.OBJECT))), false, 2),
                        new IrOp.WriteState(StateLoc.CTX_X, new Expr.Query(OpRegistry.VEC3_X, List.of(vecLoad)), false, 3),
                        new IrOp.WriteState(StateLoc.CTX_Y, new Expr.Query(OpRegistry.VEC3_Y, List.of(vecLoad)), false, 4),
                        new IrOp.WriteState(StateLoc.CTX_Z, new Expr.Query(OpRegistry.VEC3_Z, List.of(vecLoad)), false, 5),
                        new IrOp.WriteState(StateLoc.CTX_ANCHOR, Expr.Const.ofInt(AnchorKind.FEET.flagBit()), false, 6),
                        new IrOp.WriteState(rotLoc, new Expr.Query(OpRegistry.EVAL_PARSED_ROT, List.of(
                                new Expr.Load(StateLoc.CTX_YAW, ValueType.FLOAT),
                                new Expr.Load(StateLoc.CTX_PITCH, ValueType.FLOAT),
                                new Expr.MacroArg("rot", ValueType.OBJECT))), false, 7),
                        new IrOp.WriteState(StateLoc.CTX_YAW, new Expr.Query(OpRegistry.ROT_YAW, List.of(rotLoad)), false, 8),
                        new IrOp.WriteState(StateLoc.CTX_PITCH, new Expr.Query(OpRegistry.ROT_PITCH, List.of(rotLoad)), false, 9),
                        new IrOp.Intrinsic(OpRegistry.OPAQUE_ACTION,
                                List.of(Expr.Const.ofObj("probe"), Expr.Const.ofObj(EffectSummary.OPAQUE_BARRIER)), -1, 10)
                ),
                ConstPool.EMPTY);
        IrPack pack = IrPack.builder().addFunction(fn).build();
        VanillaReferenceInterpreter interp = new VanillaReferenceInterpreter(pack);
        interp.execute(fn.id(), world, exec, 10.0, 64.0, 20.0, 0.0f, 0.0f, AnchorKind.FEET,
                Map.of(
                        "pos", new CoordExpr(CoordExpr.CoordComponent.local(0), CoordExpr.CoordComponent.local(0), CoordExpr.CoordComponent.local(5)),
                        "rot", new RotExpr(RotExpr.RotComponent.relative(90.0f), RotExpr.RotComponent.absolute(30.0f))
                ),
                VanillaReferenceInterpreter.ExecConfig.VANILLA_DEFAULT);

        assertEquals(1, world.opaqueLog().size());
        MockWorld.OpaqueRecord rec = world.opaqueLog().get(0);
        assertEquals(10.0, rec.x(), 1e-6);
        assertEquals(65.62, rec.y(), 1e-6, "Local coords must apply EYES anchor offset (+1.62) before reset");
        assertEquals(25.0, rec.z(), 1e-6, "Yaw 0 faces +Z so ^ ^ ^5 adds +5 to Z");
        assertEquals(AnchorKind.FEET, rec.anchor(), "positioned must reset anchor to FEET");
        assertEquals(90.0f, rec.yaw(), 1e-5f);
        assertEquals(30.0f, rec.pitch(), 1e-5f);
    }

    private static boolean evalPred(Expr expr, MockWorld world, MockEntity exec, double x, double y, double z) {
        IrFunction fn = new IrFunction(
                ResourceId.parse("test:eval_pred"),
                FunctionKind.PLAIN,
                List.of(),
                Region.of(
                        new IrOp.If(expr,
                                Region.of(new IrOp.Return(Expr.Const.ofInt(1), false, false, 1)),
                                Region.of(new IrOp.Return(Expr.Const.ofInt(0), false, false, 2)),
                                false, 1)
                ),
                ConstPool.EMPTY);
        IrPack pack = IrPack.builder().addFunction(fn).build();
        VanillaReferenceInterpreter.ExecResult res = new VanillaReferenceInterpreter(pack)
                .execute(fn.id(), world, exec, x, y, z, 0f, 0f, AnchorKind.FEET,
                        Map.of(), VanillaReferenceInterpreter.ExecConfig.VANILLA_DEFAULT);
        return res.returnValue() == 1;
    }
}
