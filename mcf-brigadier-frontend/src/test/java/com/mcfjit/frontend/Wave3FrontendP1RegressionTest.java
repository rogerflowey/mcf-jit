package com.mcfjit.frontend;

import com.google.gson.JsonParser;
import com.mcfjit.frontend.TestBrigadierFixture.TestCoords;
import com.mcfjit.frontend.TestBrigadierFixture.TestNumTag;
import com.mcfjit.frontend.TestBrigadierFixture.TestSource;
import com.mcfjit.frontend.TestBrigadierFixture.TestVec2;
import com.mcfjit.frontend.lift.BrigadierToIrLifter;
import com.mcfjit.frontend.lift.BrigadierToIrLifter.LiftOptions;
import com.mcfjit.frontend.lift.OperandEffectDeriver;
import com.mcfjit.frontend.predicate.JsonPredicateLowerer;
import com.mcfjit.frontend.template.ArgBinder;
import com.mcfjit.frontend.template.StringTemplateParser;
import com.mcfjit.ir.analysis.EffectSummary;
import com.mcfjit.ir.interp.MockWorld;
import com.mcfjit.ir.interp.VanillaReferenceInterpreter;
import com.mcfjit.ir.model.*;
import com.mcfjit.ir.parser.PredicateLowerer;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.FloatArgumentType;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.builder.RequiredArgumentBuilder;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.context.ContextChain;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Focused regression tests for Wave 3 Frontend P1 fixes:
 * P1-01, P1-03, P1-04, P1-07 (frontend half), and P1-35 (frontend half).
 */
final class Wave3FrontendP1RegressionTest {

    private TestBrigadierFixture fx;
    private BrigadierToIrLifter lifter;
    private TestSource source;

    @BeforeEach
    void setUp() {
        fx = new TestBrigadierFixture();
        lifter = new BrigadierToIrLifter();
        source = new TestSource("tester", new ArrayList<>());
    }

    // ---- P1-01: Whole-valued FloatTag/DoubleTag block-centering (+0.5) ----

    @Test
    void p1_01_vec3AndVec2BindersCenterWholeValuedDoubleAndFloatMacroArgs() {
        var vec3Fallback = StringTemplateParser.parse("$(x) $(y) $(z)");
        ArgBinder.Vec3CoordsBinder<TestSource> vec3 = new ArgBinder.Vec3CoordsBinder<>(
                "pos", 0, 14, "$(x) $(y) $(z)",
                ArgBinder.AxisSpec.dynamicAxis(false, false, "x"),
                ArgBinder.AxisSpec.dynamicAxis(false, false, "y"),
                ArgBinder.AxisSpec.dynamicAxis(false, false, "z"),
                false, true, false,
                StringArgumentType.greedyString(), vec3Fallback);

        // Whole Double / Float -> Vanilla MacroFunction.stringify produces "10", "-5" (no '.') -> centered +0.5 on X/Z, NOT Y
        TestCoords fromWhole = assertInstanceOf(TestCoords.class, vec3.bind(source, Map.of(
                "x", new TestNumTag(10.0d),
                "y", new TestNumTag(64.0d),
                "z", new TestNumTag(-5.0f)
        ), fx.unpacker));
        assertEquals(10.5, fromWhole.x(), 1e-12, "Whole DoubleTag X must center +0.5 like Vanilla");
        assertEquals(64.0, fromWhole.y(), 1e-12, "Y axis must NOT center");
        assertEquals(-4.5, fromWhole.z(), 1e-12, "Whole FloatTag Z must center +0.5 like Vanilla");

        // Indexed path must match Map path identically
        int[] slots3 = vec3.resolveParamSlots(List.of("x", "y", "z"));
        TestCoords fromWholeIdx = assertInstanceOf(TestCoords.class, vec3.bindIndexed(source, new Object[]{
                new TestNumTag(10.0d), new TestNumTag(64.0d), new TestNumTag(-5.0f)
        }, slots3, fx.unpacker));
        assertEquals(fromWhole, fromWholeIdx);

        // Fractional Double / Float -> Vanilla produces "10.25", "-5.5" (has '.') -> NOT centered
        TestCoords fromFrac = assertInstanceOf(TestCoords.class, vec3.bind(source, Map.of(
                "x", new TestNumTag(10.25d),
                "y", new TestNumTag(64.0d),
                "z", new TestNumTag(-5.5f)
        ), fx.unpacker));
        assertEquals(10.25, fromFrac.x(), 1e-12);
        assertEquals(64.0, fromFrac.y(), 1e-12);
        assertEquals(-5.5, fromFrac.z(), 1e-12);

        // Relative axis must NOT center even on whole Double
        ArgBinder.Vec3CoordsBinder<TestSource> relVec3 = new ArgBinder.Vec3CoordsBinder<>(
                "pos", 0, 17, "~$(x) ~$(y) ~$(z)",
                ArgBinder.AxisSpec.dynamicAxis(true, false, "x"),
                ArgBinder.AxisSpec.dynamicAxis(true, false, "y"),
                ArgBinder.AxisSpec.dynamicAxis(true, false, "z"),
                false, true, false,
                StringArgumentType.greedyString(), StringTemplateParser.parse("~$(x) ~$(y) ~$(z)"));
        TestCoords relCoords = assertInstanceOf(TestCoords.class, relVec3.bind(source, Map.of(
                "x", new TestNumTag(10.0d),
                "y", new TestNumTag(2.0f),
                "z", new TestNumTag(0.0d)
        ), fx.unpacker));
        assertEquals(10.0, relCoords.x(), 1e-12);
        assertEquals(2.0, relCoords.y(), 1e-12);
        assertEquals(0.0, relCoords.z(), 1e-12);

        // Vec2OrRotBinder (non-rotation, centerCorrect=true): BOTH axes center on whole Double/Float
        ArgBinder.Vec2OrRotBinder<TestSource> vec2 = new ArgBinder.Vec2OrRotBinder<>(
                "pos", 0, 9, "$(x) $(z)",
                ArgBinder.AxisSpec.dynamicAxis(false, false, "x"),
                ArgBinder.AxisSpec.dynamicAxis(false, false, "z"),
                false, true, false,
                StringArgumentType.greedyString(), StringTemplateParser.parse("$(x) $(z)"));
        TestVec2 v2Whole = assertInstanceOf(TestVec2.class, vec2.bind(source, Map.of(
                "x", new TestNumTag(0.0d),
                "z", new TestNumTag(12.0f)
        ), fx.unpacker));
        assertEquals(0.5, v2Whole.x(), 1e-12);
        assertEquals(12.5, v2Whole.z(), 1e-12);

        int[] slots2 = vec2.resolveParamSlots(List.of("x", "z"));
        TestVec2 v2WholeIdx = assertInstanceOf(TestVec2.class, vec2.bindIndexed(source, new Object[]{
                new TestNumTag(0.0d), new TestNumTag(12.0f)
        }, slots2, fx.unpacker));
        assertEquals(v2Whole, v2WholeIdx);

        TestVec2 v2Frac = assertInstanceOf(TestVec2.class, vec2.bind(source, Map.of(
                "x", new TestNumTag(0.25d),
                "z", new TestNumTag(12.5f)
        ), fx.unpacker));
        assertEquals(0.25, v2Frac.x(), 1e-12);
        assertEquals(12.5, v2Frac.z(), 1e-12);
    }

    // ---- P1-03: LocationPredicate.can_see_sky uses POS_LOADED_IN_BOUNDS / isPosLoaded ----

    @Test
    void p1_03_canSeeSkyUsesPosLoadedInBoundsInsteadOfChunkLoaded() {
        var callerLoc = JsonPredicateLowerer.DEFAULT.lower(JsonParser.parseString(
                "{\"condition\":\"minecraft:location_check\",\"predicate\":{\"can_see_sky\":true}}"));
        assertTrue(callerLoc.fullyNative());
        assertTrue(exprContainsOp(callerLoc.expr(), OpRegistry.POS_LOADED_IN_BOUNDS),
                "location_check.can_see_sky MUST use POS_LOADED_IN_BOUNDS (level.isLoaded)");
        assertFalse(exprContainsOp(callerLoc.expr(), OpRegistry.CHUNK_LOADED),
                "location_check.can_see_sky MUST NOT use CHUNK_LOADED");

        var entityLoc = JsonPredicateLowerer.DEFAULT.lower(JsonParser.parseString(
                "{\"condition\":\"minecraft:entity_properties\",\"entity\":\"this\",\"predicate\":{\"location\":{\"can_see_sky\":false}}}"));
        assertTrue(entityLoc.fullyNative());
        assertTrue(exprContainsOp(entityLoc.expr(), OpRegistry.LEVEL_CHUNK_LOADED));
        assertEquals("isPosLoaded", OpRegistry.LEVEL_CHUNK_LOADED.abiMethodName(),
                "LEVEL_CHUNK_LOADED must invoke BlockRuntimeOps.isPosLoaded (enforcing build bounds & border chunks)");
    }

    // ---- P1-04: LOOT_CONTEXT preserves ORIGIN requirement on empty location_check / position / alwaysTrue distance ----

    @Test
    void p1_04_lootContextPredicatesPreserveOriginDependencyOnEmptyLocationAndAlwaysTrueDistance() {
        var lootOpts = new JsonPredicateLowerer.Options(null, Map.of(), PredicateLowerer.ContextMode.LOOT_CONTEXT, null);
        var cmdOpts = new JsonPredicateLowerer.Options(null, Map.of(), PredicateLowerer.ContextMode.COMMAND, null);

        List<String> originRequiringJson = List.of(
                "{\"condition\":\"minecraft:location_check\"}",
                "{\"condition\":\"minecraft:location_check\",\"predicate\":{}}",
                "{\"condition\":\"minecraft:location_check\",\"predicate\":{\"position\":{}}}",
                "{\"condition\":\"minecraft:location_check\",\"predicate\":{\"position\":{\"x\":{}}}}",
                "{\"condition\":\"minecraft:location_check\",\"predicate\":{\"dimension\":\"minecraft:overworld\"}}",
                "{\"condition\":\"minecraft:entity_properties\",\"entity\":\"this\",\"predicate\":{\"distance\":{}}}",
                "{\"condition\":\"minecraft:entity_properties\",\"entity\":\"this\",\"predicate\":{\"distance\":{\"x\":{\"min\":0}}}}"
        );

        for (String json : originRequiringJson) {
            var lr = JsonPredicateLowerer.DEFAULT.lower(JsonParser.parseString(json), null, null, lootOpts);
            assertTrue(lr.fullyNative(), "Expected fully native lowering for: " + json);
            assertTrue(lr.usesOrigin(), "Expected usesOrigin=true for: " + json);
            assertTrue(exprReferencesOriginCtx(lr.expr()),
                    "LOOT_CONTEXT lowering MUST reference CTX_X/Y/Z so exprNeedsOriginNatively stays true for: " + json
                            + " (got: " + lr.expr() + ")");
        }

        // Verify empty location_check in COMMAND mode still folds cleanly to Expr.TRUE
        var cmdEmpty = JsonPredicateLowerer.DEFAULT.lower(
                JsonParser.parseString("{\"condition\":\"minecraft:location_check\",\"predicate\":{}}"),
                null, null, cmdOpts);
        assertEquals(Expr.TRUE, cmdEmpty.expr());

        // Verify LOOT_CONTEXT empty location_check still evaluates to true when origin IS present
        var lootEmpty = JsonPredicateLowerer.DEFAULT.lower(
                JsonParser.parseString("{\"condition\":\"minecraft:location_check\",\"predicate\":{}}"),
                null, null, lootOpts);
        MockWorld world = new MockWorld();
        IrFunction fn = new IrFunction(ResourceId.parse("test:origin"), FunctionKind.PLAIN, List.of(),
                Region.of(new IrOp.If(lootEmpty.expr(),
                        Region.of(new IrOp.WriteState(new StateLoc.Score(ScoreSlot.dummyNamed("#ok", "obj")), Expr.Const.ofInt(1), true, 1)),
                        Region.EMPTY, true, 1)),
                ConstPool.EMPTY);
        IrPack pack = IrPack.builder().addFunction(fn).build();
        new VanillaReferenceInterpreter(pack).execute(fn.id(), world, null, 0, 64, 0, 0, 0,
                VanillaReferenceInterpreter.ExecConfig.VANILLA_DEFAULT);
        assertEquals(1, world.getScore("#ok", "obj"));
    }

    // ---- P1-07 (Frontend): OperandEffectDeriver missing effects, fail-open effect give, invalidatesBlockCache ----

    @Test
    void p1_07_operandEffectDeriverSoundnessFixes() throws CommandSyntaxException {
        CommandDispatcher<TestSource> disp = new CommandDispatcher<>();
        // Register representative commands matching Vanilla command shapes
        disp.register(LiteralArgumentBuilder.<TestSource>literal("team")
                .then(LiteralArgumentBuilder.<TestSource>literal("join")
                        .then(RequiredArgumentBuilder.<TestSource, String>argument("team", StringArgumentType.word())
                                .then(RequiredArgumentBuilder.<TestSource, TestBrigadierFixture.TestScoreHolder>argument(
                                        "members", new TestBrigadierFixture.TestScoreHolderArg()).executes(c -> 1)))));
        disp.register(LiteralArgumentBuilder.<TestSource>literal("summon")
                .then(RequiredArgumentBuilder.<TestSource, TestBrigadierFixture.TestResRef>argument(
                        "entity", new TestBrigadierFixture.TestResourceArg()).executes(c -> 1)));
        disp.register(LiteralArgumentBuilder.<TestSource>literal("effect")
                .then(LiteralArgumentBuilder.<TestSource>literal("give")
                        .then(RequiredArgumentBuilder.<TestSource, TestBrigadierFixture.TestSelector>argument(
                                "targets", new TestBrigadierFixture.TestEntityArg())
                                // Simulate Holder.Reference<MobEffect> where unpackResourceId returns null!
                                .then(RequiredArgumentBuilder.<TestSource, String>argument(
                                        "effect", StringArgumentType.word()).executes(c -> 1))))
                .then(LiteralArgumentBuilder.<TestSource>literal("clear")
                        .then(RequiredArgumentBuilder.<TestSource, TestBrigadierFixture.TestSelector>argument(
                                "targets", new TestBrigadierFixture.TestEntityArg()).executes(c -> 1))));
        disp.register(LiteralArgumentBuilder.<TestSource>literal("attribute")
                .then(RequiredArgumentBuilder.<TestSource, TestBrigadierFixture.TestSelector>argument(
                        "target", new TestBrigadierFixture.TestEntityArg())
                        .then(RequiredArgumentBuilder.<TestSource, TestBrigadierFixture.TestResRef>argument(
                                "attribute", new TestBrigadierFixture.TestResourceArg())
                                .then(LiteralArgumentBuilder.<TestSource>literal("base")
                                        .then(LiteralArgumentBuilder.<TestSource>literal("set")
                                                .then(RequiredArgumentBuilder.<TestSource, Float>argument(
                                                        "value", FloatArgumentType.floatArg()).executes(c -> 1)))))));
        disp.register(LiteralArgumentBuilder.<TestSource>literal("ride")
                .then(RequiredArgumentBuilder.<TestSource, TestBrigadierFixture.TestSelector>argument(
                        "target", new TestBrigadierFixture.TestEntityArg())
                        .then(LiteralArgumentBuilder.<TestSource>literal("dismount").executes(c -> 1))));
        disp.register(LiteralArgumentBuilder.<TestSource>literal("bossbar")
                .then(LiteralArgumentBuilder.<TestSource>literal("set")
                        .then(RequiredArgumentBuilder.<TestSource, TestBrigadierFixture.TestResRef>argument(
                                "id", new TestBrigadierFixture.TestResourceArg())
                                .then(LiteralArgumentBuilder.<TestSource>literal("name")
                                        .then(RequiredArgumentBuilder.<TestSource, String>argument(
                                                "name", StringArgumentType.greedyString()).executes(c -> 1)))
                                .then(LiteralArgumentBuilder.<TestSource>literal("value")
                                        .then(RequiredArgumentBuilder.<TestSource, Integer>argument(
                                                "value", IntegerArgumentType.integer()).executes(c -> 1))))));
        disp.register(LiteralArgumentBuilder.<TestSource>literal("damage")
                .then(RequiredArgumentBuilder.<TestSource, TestBrigadierFixture.TestSelector>argument(
                        "target", new TestBrigadierFixture.TestEntityArg())
                        .then(RequiredArgumentBuilder.<TestSource, Float>argument(
                                "amount", FloatArgumentType.floatArg()).executes(c -> 1))));
        disp.register(LiteralArgumentBuilder.<TestSource>literal("kill")
                .then(RequiredArgumentBuilder.<TestSource, TestBrigadierFixture.TestSelector>argument(
                        "targets", new TestBrigadierFixture.TestEntityArg()).executes(c -> 1)));

        // 1. ScoreHolder selector reads preserve FULL selectorReadEffect (not just scores!)
        var teamEff = derive(disp, "team join red @e[predicate=demo:check]", false);
        assertTrue(teamEff.summary().readsBlocks(), "ScoreHolder selector predicate must propagate readsBlocks");
        assertTrue(teamEff.summary().usesRng(), "ScoreHolder selector predicate must propagate usesRng");
        assertTrue(teamEff.summary().storage().readAll(), "ScoreHolder selector predicate must propagate storage reads");

        // 2. NBT-less summon of Mob (spider) sets SPAWN (-1L), usesRng, readsBlocks, readsWorldGlobals
        var spiderEff = derive(disp, "summon minecraft:spider", false);
        assertTrue(spiderEff.summary().entities().spawnsEntities());
        assertEquals(-1L, spiderEff.summary().entities().writeTypeMask(),
                "NBT-less Mob summon may spawn riders -> wildcard writeTypeMask");
        assertTrue(spiderEff.summary().usesRng());
        assertTrue(spiderEff.summary().readsBlocks());
        assertTrue(spiderEff.summary().readsWorldGlobals());

        // 3. Fail-open effect give (when MobEffect arg is not unpacked as ResourceId) must fail closed!
        var effGive = derive(disp, "effect give @e[type=zombie] instant_damage", true);
        assertTrue(effGive.invalidatesBlockCache(), "Fail-closed effect give must invalidate block cache");
        assertTrue(effGive.summary().writesBlocks(), "Fail-closed effect give must be callbackCapable");

        // 4. Non-player effect clear must write ACTIVE_EFFECTS | ATTRIBUTES | HEALTH | ABSORPTION | GLOWING
        var effClear = derive(disp, "effect clear @e[type=zombie]", true);
        long effMask = effClear.summary().entities().writeFieldMask();
        assertTrue((effMask & EntityFieldId.ACTIVE_EFFECTS.bitMask()) != 0);
        assertTrue((effMask & EntityFieldId.ATTRIBUTES.bitMask()) != 0);
        assertTrue((effMask & EntityFieldId.HEALTH.bitMask()) != 0);
        assertTrue((effMask & EntityFieldId.ABSORPTION.bitMask()) != 0);
        assertTrue((effMask & EntityFieldId.GLOWING.bitMask()) != 0);

        // 5. attribute base set must write ATTRIBUTES | HEALTH | ABSORPTION
        var attrEff = derive(disp, "attribute @s minecraft:max_health base set 10.0", true);
        long attrMask = attrEff.summary().entities().writeFieldMask();
        assertTrue((attrMask & EntityFieldId.ATTRIBUTES.bitMask()) != 0);
        assertTrue((attrMask & EntityFieldId.HEALTH.bitMask()) != 0);
        assertTrue((attrMask & EntityFieldId.ABSORPTION.bitMask()) != 0);

        // 6. ride dismount must write PASSENGERS | ALL_POS_MASK | ALL_ROT_MASK | ALL_MOTION_MASK | ON_GROUND
        var rideEff = derive(disp, "ride @e[type=zombie] dismount", true);
        long rideMask = rideEff.summary().entities().writeFieldMask();
        assertTrue((rideMask & EntityFieldId.PASSENGERS.bitMask()) != 0);
        assertEquals(EntityFieldId.ALL_POS_MASK, rideMask & EntityFieldId.ALL_POS_MASK);
        assertEquals(EntityFieldId.ALL_ROT_MASK, rideMask & EntityFieldId.ALL_ROT_MASK);
        assertEquals(EntityFieldId.ALL_MOTION_MASK, rideMask & EntityFieldId.ALL_MOTION_MASK);
        assertTrue((rideMask & EntityFieldId.ON_GROUND.bitMask()) != 0);

        // 7. bossbar set name sets readsBlocks=true; bossbar set value does NOT
        var barName = derive(disp, "bossbar set demo:hp name {\"nbt\":\"Text\",\"block\":\"0 0 0\"}", false);
        assertTrue(barName.summary().readsBlocks(), "bossbar set name resolves text components -> readsBlocks=true");
        var barVal = derive(disp, "bossbar set demo:hp value 42", false);
        assertFalse(barVal.summary().readsBlocks(), "bossbar set value has no text component");

        // 8. damage and kill MUST set invalidatesBlockCache=true (MC 1.21+ block-mutating enchantments/callbacks)
        assertTrue(derive(disp, "damage @e[type=zombie] 5.0", true).invalidatesBlockCache());
        assertTrue(derive(disp, "kill @e[type=zombie]", true).invalidatesBlockCache());
    }

    // ---- P1-35 (Frontend): BrigadierToIrLifter BLOCKS_MATCH contract ----

    @Test
    void p1_35_brigadierLifterUsesSharedBlocksMatchReturnContract() throws CommandSyntaxException {
        // Non-terminal `if blocks` -> BLOCKS_MATCH >= 0
        String ifRun = "execute if blocks 0 0 0 1 1 1 5 0 0 masked run scoreboard players set #ok obj 1";
        Region ifRunReg = lifter.liftPlainCommand(fx.parsePlain(ifRun), null, ifRun, 1, fx.unpacker, LiftOptions.DEFAULT);
        IrOp.If ifRunOp = assertInstanceOf(IrOp.If.class, ifRunReg.ops().get(0));
        Expr.Binary geZero = assertInstanceOf(Expr.Binary.class, ifRunOp.cond());
        assertEquals(Expr.BinaryOp.GE, geZero.op());
        assertEquals(OpRegistry.BLOCKS_MATCH, assertInstanceOf(Expr.Query.class, geZero.lhs()).desc());
        assertEquals(Expr.Const.ofInt(0), geZero.rhs());

        // Non-terminal `unless blocks` -> BLOCKS_MATCH == -1
        String unlessRun = "execute unless blocks 0 0 0 1 1 1 5 0 0 masked run scoreboard players set #ok obj 1";
        Region unlessRunReg = lifter.liftPlainCommand(fx.parsePlain(unlessRun), null, unlessRun, 2, fx.unpacker, LiftOptions.DEFAULT);
        IrOp.If unlessRunOp = assertInstanceOf(IrOp.If.class, unlessRunReg.ops().get(0));
        Expr.Binary eqNeg1 = assertInstanceOf(Expr.Binary.class, unlessRunOp.cond());
        assertEquals(Expr.BinaryOp.EQ, eqNeg1.op());
        assertEquals(OpRegistry.BLOCKS_MATCH, assertInstanceOf(Expr.Query.class, eqNeg1.lhs()).desc());
        assertEquals(Expr.Const.ofInt(-1), eqNeg1.rhs());

        // Terminal `if blocks` -> raw BLOCKS_MATCH query so interpreter/lowerer preserve matched count (including 0!)
        String ifTerm = "execute if blocks 0 0 0 1 1 1 5 0 0 masked";
        Region ifTermReg = lifter.liftPlainCommand(fx.parsePlain(ifTerm), null, ifTerm, 3, fx.unpacker, LiftOptions.DEFAULT);
        IrOp.If ifTermOp = assertInstanceOf(IrOp.If.class, ifTermReg.ops().get(0));
        assertTrue(ifTermOp.thenBody().isEmpty());
        assertEquals(OpRegistry.BLOCKS_MATCH, assertInstanceOf(Expr.Query.class, ifTermOp.cond()).desc());

        // Terminal `unless blocks` -> BLOCKS_MATCH == -1
        String unlessTerm = "execute unless blocks 0 0 0 1 1 1 5 0 0 masked";
        Region unlessTermReg = lifter.liftPlainCommand(fx.parsePlain(unlessTerm), null, unlessTerm, 4, fx.unpacker, LiftOptions.DEFAULT);
        IrOp.If unlessTermOp = assertInstanceOf(IrOp.If.class, unlessTermReg.ops().get(0));
        assertTrue(unlessTermOp.thenBody().isEmpty());
        Expr.Binary termEqNeg1 = assertInstanceOf(Expr.Binary.class, unlessTermOp.cond());
        assertEquals(Expr.BinaryOp.EQ, termEqNeg1.op());
        assertEquals(Expr.Const.ofInt(-1), termEqNeg1.rhs());
    }

    // ---- Helpers ----

    private OperandEffectDeriver.DerivedEffect derive(
            CommandDispatcher<TestSource> disp, String cmd, boolean selfNonPlayer
    ) throws CommandSyntaxException {
        var parsed = disp.parse(cmd, source);
        ContextChain<TestSource> chain = ContextChain.tryFlatten(parsed.getContext().build(cmd))
                .orElseThrow(() -> new AssertionError("Failed to flatten: " + cmd));
        List<CommandContext<TestSource>> stages = new ArrayList<>();
        for (ContextChain<TestSource> cur = chain; cur != null; cur = cur.nextStage()) {
            stages.add(cur.getTopContext());
        }
        return OperandEffectDeriver.deriveForPlain(stages, cmd, fx.unpacker, selfNonPlayer);
    }

    private static boolean exprContainsOp(Expr expr, OpDesc target) {
        if (expr instanceof Expr.Query q) {
            if (q.desc().equals(target)) return true;
            for (Expr a : q.args()) if (exprContainsOp(a, target)) return true;
            return false;
        }
        if (expr instanceof Expr.Unary u) return exprContainsOp(u.operand(), target);
        if (expr instanceof Expr.Binary b) return exprContainsOp(b.lhs(), target) || exprContainsOp(b.rhs(), target);
        if (expr instanceof Expr.InRange ir) return exprContainsOp(ir.value(), target);
        if (expr instanceof Expr.Vec3 v) {
            return exprContainsOp(v.x(), target) || exprContainsOp(v.y(), target) || exprContainsOp(v.z(), target);
        }
        return false;
    }

    private static boolean exprReferencesOriginCtx(Expr expr) {
        if (expr instanceof Expr.Load ld && ld.loc() instanceof StateLoc.Ctx c) {
            return c.slot() == StateLoc.CtxSlot.X
                    || c.slot() == StateLoc.CtxSlot.Y
                    || c.slot() == StateLoc.CtxSlot.Z;
        }
        if (expr instanceof Expr.Query q) {
            if (q.desc().needsPos()) return true;
            for (Expr a : q.args()) if (exprReferencesOriginCtx(a)) return true;
            return false;
        }
        if (expr instanceof Expr.Unary u) return exprReferencesOriginCtx(u.operand());
        if (expr instanceof Expr.Binary b) return exprReferencesOriginCtx(b.lhs()) || exprReferencesOriginCtx(b.rhs());
        if (expr instanceof Expr.InRange ir) return exprReferencesOriginCtx(ir.value());
        if (expr instanceof Expr.Vec3 v) {
            return exprReferencesOriginCtx(v.x()) || exprReferencesOriginCtx(v.y()) || exprReferencesOriginCtx(v.z());
        }
        return false;
    }
}
