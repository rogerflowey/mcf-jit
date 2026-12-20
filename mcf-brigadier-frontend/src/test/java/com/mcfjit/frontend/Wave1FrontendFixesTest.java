package com.mcfjit.frontend;

import com.mcfjit.frontend.TestBrigadierFixture.TestSource;
import com.mcfjit.frontend.lift.BrigadierToIrLifter;
import com.mcfjit.frontend.lift.BrigadierToIrLifter.FunctionEntry;
import com.mcfjit.frontend.lift.BrigadierToIrLifter.LiftOptions;
import com.mcfjit.frontend.template.TemplateCommandParser;
import com.mcfjit.frontend.template.TemplateContextChain;
import com.mcfjit.ir.interp.MockEntity;
import com.mcfjit.ir.interp.MockWorld;
import com.mcfjit.ir.interp.VanillaReferenceInterpreter;
import com.mcfjit.ir.model.*;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Targeted regression suite for Wave 1 frontend fixes:
 * <ul>
 *   <li>P0-6: {@code execute unless score} always emits tri-state {@code SCORE_MATCHES_CHECK} /
 *       {@code SCORE_COMPARE_CHECK} for all holders ({@code Named}, {@code SelfEntity}, {@code Selected})
 *       so missing objectives and null {@code @s} abort cleanly instead of inverting to {@code true}.</li>
 *   <li>P0-7: {@code execute at @s}, {@code positioned as @s}, and {@code rotated as @s} guard the
 *       self-only fast path with {@code NOT_NULL(CTX_EXECUTOR)} so {@code exec == null} aborts.</li>
 *   <li>P1-5: Strict {@link MacroParamSchema.MacroParamType} intersection across commands, preserving
 *       stricter constraints against {@code ANY}/dynamic fallback lines and demoting incompatible pairs
 *       to {@link FunctionKind#DYNAMIC_MACRO}.</li>
 * </ul>
 */
final class Wave1FrontendFixesTest {

    private TestBrigadierFixture fx;
    private TemplateCommandParser templateParser;
    private BrigadierToIrLifter lifter;
    private TestSource compileSource;

    @BeforeEach
    void setUp() {
        fx = new TestBrigadierFixture();
        templateParser = new TemplateCommandParser();
        lifter = new BrigadierToIrLifter();
        compileSource = new TestSource("compile", new ArrayList<>());
    }

    // =========================================================================
    // P0-6: execute unless score always emits tri-state check for all holders
    // =========================================================================

    @Test
    void executeUnlessScoreAlwaysEmitsTriStateCheckForNamedSelfAndSelected() throws CommandSyntaxException {
        for (String matchesCmd : List.of(
                "execute unless score #fake obj matches 5 run scoreboard players set #ran res 1",
                "execute unless score @s obj matches 5 run scoreboard players set #ran res 1",
                "execute unless score @p obj matches 5 run scoreboard players set #ran res 1"
        )) {
            Region r = lifter.liftPlainCommand(fx.parsePlain(matchesCmd), null, matchesCmd, 1, fx.unpacker, LiftOptions.DEFAULT);
            IrOp.If g = assertInstanceOf(IrOp.If.class, r.ops().get(0));
            Expr.Binary eq0 = assertInstanceOf(Expr.Binary.class, g.cond(),
                    "unless score matches MUST emit tri-state == 0: " + matchesCmd);
            assertEquals(Expr.BinaryOp.EQ, eq0.op());
            assertEquals(Expr.Const.ofInt(0), eq0.rhs());
            assertEquals(OpRegistry.SCORE_MATCHES_CHECK, assertInstanceOf(Expr.Query.class, eq0.lhs()).desc(),
                    "unless score matches MUST use SCORE_MATCHES_CHECK: " + matchesCmd);
        }

        for (String cmpCmd : List.of(
                "execute unless score #a obj1 = #b obj2 run scoreboard players set #ran res 1",
                "execute unless score @s obj1 < #b obj2 run scoreboard players set #ran res 1",
                "execute unless score #a obj1 < @s obj2 run scoreboard players set #ran res 1",
                "execute unless score @p obj1 = @s obj2 run scoreboard players set #ran res 1"
        )) {
            Region r = lifter.liftPlainCommand(fx.parsePlain(cmpCmd), null, cmpCmd, 2, fx.unpacker, LiftOptions.DEFAULT);
            IrOp.If g = assertInstanceOf(IrOp.If.class, r.ops().get(0));
            Expr.Binary eq0 = assertInstanceOf(Expr.Binary.class, g.cond(),
                    "unless score compare MUST emit tri-state == 0: " + cmpCmd);
            assertEquals(Expr.BinaryOp.EQ, eq0.op());
            assertEquals(Expr.Const.ofInt(0), eq0.rhs());
            assertEquals(OpRegistry.SCORE_COMPARE_CHECK, assertInstanceOf(Expr.Query.class, eq0.lhs()).desc(),
                    "unless score compare MUST use SCORE_COMPARE_CHECK: " + cmpCmd);
        }
    }

    @Test
    void executeUnlessScoreAbortsOnNullSelfOrMissingObjectiveAtRuntime() throws CommandSyntaxException {
        String selfMatches = "execute unless score @s obj matches 5 run scoreboard players set #ran_self res 1";
        String missingMatches = "execute unless score #a missing_obj matches 5 run scoreboard players set #ran_miss res 1";
        String missingCompare = "execute unless score #a obj = #b missing_obj run scoreboard players set #ran_cmp res 1";
        String okUnset = "execute unless score #unset obj matches 5 run scoreboard players set #ran_ok res 1";
        String okMatched = "execute unless score #five obj matches 5 run scoreboard players set #ran_five res 1";

        List<IrOp> ops = new ArrayList<>();
        int line = 1;
        for (String cmd : List.of(selfMatches, missingMatches, missingCompare, okUnset, okMatched)) {
            ops.addAll(lifter.liftPlainCommand(fx.parsePlain(cmd), null, cmd, line++, fx.unpacker, LiftOptions.DEFAULT).ops());
        }
        IrFunction fn = new IrFunction(ResourceId.of("wave1", "unless_score"), FunctionKind.PLAIN, List.of(),
                new Region(ops), ConstPool.EMPTY);
        IrPack pack = IrPack.builder().dummyObjective("obj").dummyObjective("res").addFunction(fn).build();

        MockWorld world = new MockWorld();
        world.markObjectiveMissing("missing_obj");
        world.setScore("#five", "obj", 5);
        world.setScore("#a", "obj", 1);

        // Execute with null executor (console / command block / #minecraft:tick)
        new VanillaReferenceInterpreter(pack).execute(
                fn.id(), world, null, 0, 64, 0, 0, 0, VanillaReferenceInterpreter.ExecConfig.VANILLA_DEFAULT);

        assertFalse(world.hasScore("#ran_self", "res"),
                "execute unless score @s MUST abort when executor == null");
        assertFalse(world.hasScore("#ran_miss", "res"),
                "execute unless score #a missing_obj MUST abort when objective is missing");
        assertFalse(world.hasScore("#ran_cmp", "res"),
                "execute unless score compare MUST abort when either objective is missing");
        assertEquals(1, world.getScore("#ran_ok", "res"),
                "execute unless score with existing objective and unset holder MUST run body");
        assertFalse(world.hasScore("#ran_five", "res"),
                "execute unless score MUST NOT run body when score matches");
    }

    // =========================================================================
    // P0-7: execute at / positioned as / rotated as @s guard against null @s
    // =========================================================================

    @Test
    void executeAtPositionedAsAndRotatedAsSelfGuardAgainstNullExecutor() throws CommandSyntaxException {
        List<String> cmds = List.of(
                "execute at @s run scoreboard players set #ran_at res 1",
                "execute positioned as @s run scoreboard players set #ran_pos res 1",
                "execute rotated as @s run scoreboard players set #ran_rot res 1"
        );

        List<IrOp> allOps = new ArrayList<>();
        int line = 1;
        for (String cmd : cmds) {
            Region r = lifter.liftPlainCommand(fx.parsePlain(cmd), null, cmd, line++, fx.unpacker, LiftOptions.DEFAULT);
            assertEquals(1, r.size(), "Self-only wrapper must produce single guarded If: " + cmd);
            IrOp.If guard = assertInstanceOf(IrOp.If.class, r.ops().get(0),
                    "Self-only wrapper MUST guard with NOT_NULL(CTX_EXECUTOR): " + cmd);
            Expr.Unary notNull = assertInstanceOf(Expr.Unary.class, guard.cond());
            assertEquals(Expr.UnaryOp.NOT_NULL, notNull.op());
            assertEquals(new Expr.Load(StateLoc.CTX_EXECUTOR, ValueType.ENTITY), notNull.operand());
            assertTrue(guard.elseBody().isEmpty());
            assertFalse(guard.countsQuota());
            allOps.addAll(r.ops());
        }

        IrFunction fn = new IrFunction(ResourceId.of("wave1", "self_ctx_guards"), FunctionKind.PLAIN, List.of(),
                new Region(allOps), ConstPool.EMPTY);
        IrPack pack = IrPack.builder().dummyObjective("res").addFunction(fn).build();

        // 1. With executor == null: ALL THREE must abort cleanly (zero writes!)
        MockWorld nullWorld = new MockWorld();
        new VanillaReferenceInterpreter(pack).execute(
                fn.id(), nullWorld, null, 10, 64, 20, 0, 0, VanillaReferenceInterpreter.ExecConfig.VANILLA_DEFAULT);
        assertFalse(nullWorld.hasScore("#ran_at", "res"), "execute at @s MUST abort when executor == null");
        assertFalse(nullWorld.hasScore("#ran_pos", "res"), "execute positioned as @s MUST abort when executor == null");
        assertFalse(nullWorld.hasScore("#ran_rot", "res"), "execute rotated as @s MUST abort when executor == null");

        // 2. With executor != null: ALL THREE execute normally!
        MockWorld entWorld = new MockWorld();
        MockEntity self = entWorld.spawnEntity("minecraft:armor_stand", "s", 5, 70, -3);
        new VanillaReferenceInterpreter(pack).execute(
                fn.id(), entWorld, self, 0, 64, 0, 0, 0, VanillaReferenceInterpreter.ExecConfig.VANILLA_DEFAULT);
        assertEquals(1, entWorld.getScore("#ran_at", "res"));
        assertEquals(1, entWorld.getScore("#ran_pos", "res"));
        assertEquals(1, entWorld.getScore("#ran_rot", "res"));
    }

    // =========================================================================
    // P1-5: Strict MacroParamType intersection & conflict demotion
    // =========================================================================

    @Test
    void strictMacroParamTypeIntersectionLatticeCoversAllPairs() {
        var INT = MacroParamSchema.MacroParamType.INT;
        var DOUBLE = MacroParamSchema.MacroParamType.DOUBLE;
        var FLOAT = MacroParamSchema.MacroParamType.FLOAT;
        var STRING = MacroParamSchema.MacroParamType.STRING;
        var RESOURCE_ID = MacroParamSchema.MacroParamType.RESOURCE_ID;
        var NBT = MacroParamSchema.MacroParamType.NBT;
        var ANY = MacroParamSchema.MacroParamType.ANY;

        // Identity & ANY / STRING neutrality
        for (MacroParamSchema.MacroParamType t : MacroParamSchema.MacroParamType.values()) {
            assertEquals(t, BrigadierToIrLifter.intersectParamType(t, t));
            assertEquals(t, BrigadierToIrLifter.intersectParamType(ANY, t));
            assertEquals(t, BrigadierToIrLifter.intersectParamType(t, ANY));
            if (t != ANY) {
                assertEquals(t, BrigadierToIrLifter.intersectParamType(STRING, t));
                assertEquals(t, BrigadierToIrLifter.intersectParamType(t, STRING));
            }
        }

        // Numeric & NBT intersection
        assertEquals(INT, BrigadierToIrLifter.intersectParamType(DOUBLE, INT));
        assertEquals(INT, BrigadierToIrLifter.intersectParamType(INT, DOUBLE));
        assertEquals(INT, BrigadierToIrLifter.intersectParamType(FLOAT, INT));
        assertEquals(INT, BrigadierToIrLifter.intersectParamType(INT, FLOAT));
        assertEquals(FLOAT, BrigadierToIrLifter.intersectParamType(DOUBLE, FLOAT));
        assertEquals(FLOAT, BrigadierToIrLifter.intersectParamType(FLOAT, DOUBLE));
        assertEquals(INT, BrigadierToIrLifter.intersectParamType(NBT, INT));
        assertEquals(INT, BrigadierToIrLifter.intersectParamType(INT, NBT));
        assertEquals(DOUBLE, BrigadierToIrLifter.intersectParamType(NBT, DOUBLE));
        assertEquals(DOUBLE, BrigadierToIrLifter.intersectParamType(DOUBLE, NBT));
        assertEquals(FLOAT, BrigadierToIrLifter.intersectParamType(NBT, FLOAT));
        assertEquals(FLOAT, BrigadierToIrLifter.intersectParamType(FLOAT, NBT));

        // Truly incompatible pairs return null (triggering DYNAMIC_MACRO demotion)
        assertNull(BrigadierToIrLifter.intersectParamType(RESOURCE_ID, INT));
        assertNull(BrigadierToIrLifter.intersectParamType(INT, RESOURCE_ID));
        assertNull(BrigadierToIrLifter.intersectParamType(RESOURCE_ID, DOUBLE));
        assertNull(BrigadierToIrLifter.intersectParamType(DOUBLE, RESOURCE_ID));
        assertNull(BrigadierToIrLifter.intersectParamType(RESOURCE_ID, FLOAT));
        assertNull(BrigadierToIrLifter.intersectParamType(FLOAT, RESOURCE_ID));
        assertNull(BrigadierToIrLifter.intersectParamType(RESOURCE_ID, NBT));
        assertNull(BrigadierToIrLifter.intersectParamType(NBT, RESOURCE_ID));
    }

    @Test
    void liftFunctionPreservesStrictParamTypeAcrossFallbackAndDynamicLines() {
        TemplateContextChain<TestSource> sayLine = templateParser
                .parse(fx.dispatcher, "say value is $(x)", compileSource, fx.unpacker)
                .orElseThrow();
        TemplateContextChain<TestSource> intLine = templateParser
                .parse(fx.dispatcher, "scoreboard players set #a obj $(x)", compileSource, fx.unpacker)
                .orElseThrow();
        TemplateContextChain<TestSource> doubleLine = templateParser
                .parse(fx.dispatcher, "teleport @s ~$(x) ~ ~", compileSource, fx.unpacker)
                .orElseThrow();
        TemplateContextChain<TestSource> floatLine = templateParser
                .parse(fx.dispatcher, "rotate @s ~$(y) ~0", compileSource, fx.unpacker)
                .orElseThrow();
        TemplateContextChain<TestSource> doubleLineY = templateParser
                .parse(fx.dispatcher, "teleport @s ~$(y) ~ ~", compileSource, fx.unpacker)
                .orElseThrow();

        // Order 1: fallback ANY (`say`) BEFORE strict INT -> MUST narrow to INT!
        IrFunction fn1 = lifter.liftFunction(ResourceId.of("wave1", "any_then_int"),
                List.of(
                        new FunctionEntry.TemplateCommand<>(sayLine, sayLine.rawTemplate(), 1),
                        new FunctionEntry.TemplateCommand<>(intLine, intLine.rawTemplate(), 2)
                ), fx.unpacker, LiftOptions.DEFAULT);
        assertEquals(FunctionKind.STRUCTURED_MACRO, fn1.kind());
        assertEquals(List.of(new MacroParamSchema("x", MacroParamSchema.MacroParamType.INT)), fn1.params());

        // Order 2: strict INT BEFORE fallback ANY (`say`) AND DynamicMacroLine -> MUST NEVER overwrite INT with ANY!
        IrFunction fn2 = lifter.liftFunction(ResourceId.of("wave1", "int_then_any_and_dyn"),
                List.of(
                        new FunctionEntry.TemplateCommand<>(intLine, intLine.rawTemplate(), 1),
                        new FunctionEntry.TemplateCommand<>(sayLine, sayLine.rawTemplate(), 2),
                        new FunctionEntry.DynamicMacroLine<>("say dyn $(x)", List.of("x"), 3)
                ), fx.unpacker, LiftOptions.DEFAULT);
        assertEquals(FunctionKind.STRUCTURED_MACRO, fn2.kind());
        assertEquals(List.of(new MacroParamSchema("x", MacroParamSchema.MacroParamType.INT)), fn2.params());

        // DOUBLE + FLOAT -> FLOAT; DOUBLE + INT -> INT
        IrFunction fn3 = lifter.liftFunction(ResourceId.of("wave1", "numeric_narrow"),
                List.of(
                        new FunctionEntry.TemplateCommand<>(doubleLine, doubleLine.rawTemplate(), 1),
                        new FunctionEntry.TemplateCommand<>(intLine, intLine.rawTemplate(), 2),
                        new FunctionEntry.TemplateCommand<>(doubleLineY, doubleLineY.rawTemplate(), 3),
                        new FunctionEntry.TemplateCommand<>(floatLine, floatLine.rawTemplate(), 4)
                ), fx.unpacker, LiftOptions.DEFAULT);
        assertEquals(FunctionKind.STRUCTURED_MACRO, fn3.kind());
        assertEquals(List.of(
                new MacroParamSchema("x", MacroParamSchema.MacroParamType.INT),
                new MacroParamSchema("y", MacroParamSchema.MacroParamType.FLOAT)
        ), fn3.params());
    }
}
