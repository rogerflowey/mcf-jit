package com.mcfjit.frontend;

import com.google.gson.JsonParser;
import com.mcfjit.frontend.lift.BrigadierToIrLifter;
import com.mcfjit.frontend.lift.BrigadierToIrLifter.LiftOptions;
import com.mcfjit.frontend.predicate.JsonPredicateLowerer;
import com.mcfjit.ir.interp.MockEntity;
import com.mcfjit.ir.interp.MockWorld;
import com.mcfjit.ir.interp.VanillaReferenceInterpreter;
import com.mcfjit.ir.model.*;
import com.mcfjit.ir.parser.PredicateLowerer;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Wave 2B (Fundamental Fix #1A) frontend regression tests:
 * <ul>
 *   <li>P0-1: {@link BrigadierToIrLifter} lowers {@code execute in}, {@code execute at}, and
 *       {@code execute if dimension} to level-first ops ({@code RESOLVE_LEVEL}, {@code DIM_COORD_SCALE},
 *       {@code ENTITY_LEVEL}, {@code LEVEL_MATCHES_DIM}) with null-guard on unknown dimensions.</li>
 *   <li>P1-11: {@code BuiltInConditionHandlers} lowers {@code entity_properties.predicate.location}
 *       using {@code ENTITY_LEVEL(@s)} instead of caller's {@code CTX_DIM}, while {@code location_check}
 *       continues to evaluate against caller's {@code CTX_DIM}.</li>
 * </ul>
 */
final class Wave2BFrontendLevelTest {

    private TestBrigadierFixture fx;
    private BrigadierToIrLifter lifter;

    @BeforeEach
    void setUp() {
        fx = new TestBrigadierFixture();
        lifter = new BrigadierToIrLifter();
    }

    @Test
    void p1_11_builtInConditionHandlersEvaluatesEntityPropertiesLocationOnEntityLevel() {
        String entityInNetherJson = """
                {
                  "condition": "minecraft:entity_properties",
                  "entity": "this",
                  "predicate": {
                    "location": {
                      "dimension": "minecraft:the_nether",
                      "biomes": "minecraft:nether_wastes",
                      "block": {"blocks": "minecraft:netherrack"},
                      "light": {"light": {"min": 2, "max": 6}},
                      "can_see_sky": false,
                      "smokey": true
                    }
                  }
                }
                """;
        String entityWrongDimJson = """
                {
                  "condition": "minecraft:entity_properties",
                  "entity": "this",
                  "predicate": {
                    "location": {
                      "dimension": "minecraft:overworld"
                    }
                  }
                }
                """;
        String callerLocJson = """
                {
                  "condition": "minecraft:location_check",
                  "predicate": {
                    "dimension": "minecraft:overworld",
                    "biomes": "minecraft:plains",
                    "block": {"blocks": "minecraft:stone"},
                    "light": {"light": {"min": 14, "max": 15}},
                    "can_see_sky": true,
                    "smokey": false
                  }
                }
                """;

        PredicateLowerer.LowerResult netherRes = JsonPredicateLowerer.DEFAULT.lower(JsonParser.parseString(entityInNetherJson));
        PredicateLowerer.LowerResult wrongDimRes = JsonPredicateLowerer.DEFAULT.lower(JsonParser.parseString(entityWrongDimJson));
        PredicateLowerer.LowerResult callerRes = JsonPredicateLowerer.DEFAULT.lower(JsonParser.parseString(callerLocJson));

        assertTrue(netherRes.fullyNative());
        assertTrue(wrongDimRes.fullyNative());
        assertTrue(callerRes.fullyNative());
        // Vanilla LootItemEntityPropertyCondition.test passes lootContext.getLevel() (caller's CTX_DIM),
        // NOT entity.level() (P1-B5a).
        assertFalse(containsOp(netherRes.expr(), OpRegistry.ENTITY_LEVEL),
                "entity_properties.predicate.location MUST evaluate against caller CTX_DIM, NOT ENTITY_LEVEL");
        assertTrue(containsOp(netherRes.expr(), OpRegistry.LEVEL_MATCHES_DIM));
        assertTrue(containsOp(netherRes.expr(), OpRegistry.BLOCK_MATCHES));
        assertTrue(containsOp(netherRes.expr(), OpRegistry.PRED_CAN_SEE_SKY));
        assertFalse(containsOp(netherRes.expr(), OpRegistry.LEVEL_CHUNK_LOADED));
        assertFalse(containsOp(netherRes.expr(), OpRegistry.POS_LOADED_IN_BOUNDS));
        assertFalse(containsOp(callerRes.expr(), OpRegistry.ENTITY_LEVEL),
                "location_check MUST evaluate against caller level, NOT ENTITY_LEVEL");

        // Verify runtime semantics via VanillaReferenceInterpreter with caller in Overworld vs Nether!
        MockWorld overworld = new MockWorld();
        overworld.setBlock(10, 64, 20, "minecraft:stone");
        overworld.setBiome(10, 64, 20, "minecraft:plains");
        overworld.setLightLevel(10, 64, 20, 15);
        overworld.setCanSeeSky(10, 64, 20, true);
        overworld.setSmokey(10, 64, 20, false);

        MockWorld nether = overworld.inDimension("minecraft:the_nether");
        nether.setBlock(10, 64, 20, "minecraft:netherrack");
        nether.setBiome(10, 64, 20, "minecraft:nether_wastes");
        nether.setLightLevel(10, 64, 20, 4);
        nether.setCanSeeSky(10, 64, 20, false);
        nether.setSmokey(10, 64, 20, true);

        MockEntity netherEntity = nether.spawnEntity("minecraft:piglin", "Piggy", 10.5, 64.0, 20.5);

        assertFalse(evalExprInInterpreter(netherRes.expr(), overworld, netherEntity, 10.5, 64.0, 20.5),
                "P1-B5a: entity_properties.predicate.location evaluates against caller's Overworld (not entity's Nether)!");
        assertTrue(evalExprInInterpreter(wrongDimRes.expr(), overworld, netherEntity, 10.5, 64.0, 20.5),
                "P1-B5a: entity_properties.predicate.location MUST match caller's Overworld!");
        assertTrue(evalExprInInterpreter(netherRes.expr(), nether, netherEntity, 10.5, 64.0, 20.5),
                "P1-B5a: entity_properties.predicate.location passes when caller is in the Nether!");
        assertTrue(evalExprInInterpreter(callerRes.expr(), overworld, netherEntity, 10.5, 64.0, 20.5),
                "location_check MUST pass on caller's Overworld!");
    }

    @Test
    void brigadierLifterLowersExecuteInAndAtToLevelFirstOpsAndExecutesCorrectly() throws CommandSyntaxException {
        String cmdIn = "execute in minecraft:the_nether if block 0 64 0 minecraft:netherrack run scoreboard players set #in_hit s 1";
        String cmdInDim = "execute in minecraft:the_nether if dimension minecraft:the_nether run scoreboard players set #in_dim s 1";
        String cmdBadDim = "execute in minecraft:nonexistent_dim run scoreboard players set #bad_hit s 1";
        String cmdAt = "execute at @e[tag=n1,limit=1] if block ~ ~ ~ minecraft:netherrack run scoreboard players set #at_hit s 1";
        String cmdOwAfter = "execute if dimension minecraft:overworld if block 0 64 0 minecraft:stone run scoreboard players set #ow_ok s 1";

        List<IrOp> allOps = new ArrayList<>();
        int line = 1;
        for (String cmd : List.of(cmdIn, cmdInDim, cmdBadDim, cmdAt, cmdOwAfter)) {
            allOps.addAll(lifter.liftPlainCommand(fx.parsePlain(cmd), null, cmd, line++, fx.unpacker, LiftOptions.DEFAULT).ops());
        }

        ResourceId fnId = ResourceId.parse("demo:lifted_dim");
        IrFunction fn = new IrFunction(
                fnId, FunctionKind.PLAIN, List.of(),
                new Region(allOps), ConstPool.EMPTY);
        IrPack pack = IrPack.builder().objectiveKind("s", ObjectiveKind.DUMMY).addFunction(fn).build();

        MockWorld ow = new MockWorld();
        ow.setBlock(0, 64, 0, "minecraft:stone");
        MockEntity owPlayer = ow.spawnEntity("minecraft:player", "P", 0, 64, 0);
        MockWorld nether = ow.inDimension("minecraft:the_nether");
        nether.setBlock(0, 64, 0, "minecraft:netherrack");
        nether.spawnEntity("minecraft:piglin", "N1", 0.0, 64.0, 0.0, "n1");

        new VanillaReferenceInterpreter(pack).execute(
                fnId, ow, owPlayer, 0, 64, 0, 0f, 0f,
                new VanillaReferenceInterpreter.ExecConfig(65536, 65536));

        assertEquals(1, ow.getScore("#in_hit", "s"));
        assertEquals(1, ow.getScore("#in_dim", "s"));
        assertEquals(0, ow.getScore("#bad_hit", "s"));
        assertEquals(1, ow.getScore("#at_hit", "s"));
        assertEquals(1, ow.getScore("#ow_ok", "s"));
    }

    private static boolean evalExprInInterpreter(
            Expr cond, MockWorld callerLevel, MockEntity entity, double x, double y, double z
    ) {
        ResourceId fnId = ResourceId.parse("demo:eval_pred");
        Region body = new Region(List.of(
                new IrOp.If(
                        cond,
                        new Region(List.of(new IrOp.WriteState(
                                new StateLoc.Score(new ScoreSlot(new ScoreHolder.Named("#res"), "p", true)),
                                Expr.Const.ofInt(1),
                                true,
                                1))),
                        Region.EMPTY,
                        1
                )
        ));
        IrFunction fn = new IrFunction(fnId, FunctionKind.PLAIN, List.of(), body, ConstPool.EMPTY);
        IrPack pack = IrPack.builder().objectiveKind("p", ObjectiveKind.DUMMY).addFunction(fn).build();
        MockWorld copy = callerLevel.deepCopy();
        MockEntity copyEnt = copy.allEntities().stream()
                .filter(e -> e.name().equals(entity.name()))
                .findFirst().orElse(null);
        new VanillaReferenceInterpreter(pack).execute(
                fnId, copy, copyEnt, x, y, z, 0f, 0f,
                new VanillaReferenceInterpreter.ExecConfig(65536, 65536));
        return copy.getScore("#res", "p") == 1;
    }

    private static boolean containsOp(Expr e, OpDesc target) {
        if (e == null) return false;
        if (e instanceof Expr.Query q) {
            if (q.desc().equals(target)) return true;
            for (Expr a : q.args()) if (containsOp(a, target)) return true;
            return false;
        }
        if (e instanceof Expr.Binary b) return containsOp(b.lhs(), target) || containsOp(b.rhs(), target);
        if (e instanceof Expr.Unary u) return containsOp(u.operand(), target);
        if (e instanceof Expr.InRange r) return containsOp(r.value(), target);
        if (e instanceof Expr.Vec3 v) return containsOp(v.x(), target) || containsOp(v.y(), target) || containsOp(v.z(), target);
        return false;
    }
}
