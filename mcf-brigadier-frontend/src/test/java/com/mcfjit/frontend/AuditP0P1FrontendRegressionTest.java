package com.mcfjit.frontend;

import com.google.gson.JsonParser;
import com.mcfjit.frontend.TestBrigadierFixture.TestCoords;
import com.mcfjit.frontend.TestBrigadierFixture.TestNumTag;
import com.mcfjit.frontend.TestBrigadierFixture.TestSource;
import com.mcfjit.frontend.TestBrigadierFixture.TestStrTag;
import com.mcfjit.frontend.TestBrigadierFixture.TestVec2;
import com.mcfjit.frontend.lift.BrigadierToIrLifter;
import com.mcfjit.frontend.lift.BrigadierToIrLifter.LiftOptions;
import com.mcfjit.frontend.lift.OperandEffectDeriver;
import com.mcfjit.frontend.packrat.BrigadierIncrementalMacroEngine;
import com.mcfjit.frontend.packrat.PackratEngineConfig;
import com.mcfjit.frontend.packrat.TestPackratArgumentBindings;
import com.mcfjit.frontend.packrat.brigadier.ArgumentGrammarRegistry;
import com.mcfjit.frontend.packrat.fusion.FusedMacroRuntimeHelper;
import com.mcfjit.frontend.packrat.fusion.ParameterizedChainBlueprint;
import com.mcfjit.frontend.packrat.fusion.SpineHoleSpec;
import com.mcfjit.frontend.packrat.fusion.SpineStageExtractor.ExtractedSpine;
import com.mcfjit.frontend.predicate.JsonPredicateLowerer;
import com.mcfjit.ir.analysis.EffectSummary;
import com.mcfjit.ir.analysis.ScoreEffect;
import com.mcfjit.ir.analysis.StorageEffect;
import com.mcfjit.ir.model.*;
import com.mcfjit.ir.parser.PredicateLowerer;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.ResultConsumer;
import com.mojang.brigadier.arguments.ArgumentType;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.builder.RequiredArgumentBuilder;
import com.mojang.brigadier.context.ContextChain;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Targeted regression suite covering every P0 and P1 audit finding fixed in {@code mcf-brigadier-frontend/}.
 */
final class AuditP0P1FrontendRegressionTest {

    private static final ResultConsumer<TestSource> NOOP_CONSUMER = (ctx, success, result) -> {};

    private TestBrigadierFixture fx;
    private BrigadierIncrementalMacroEngine<TestSource> engine;
    private BrigadierToIrLifter lifter;
    private TestSource compileSource;

    @BeforeEach
    void setUp() {
        fx = new TestBrigadierFixture();
        engine = BrigadierIncrementalMacroEngine.create(
                fx.dispatcher, TestPackratArgumentBindings.createFixtureRegistry(fx), fx.unpacker);
        lifter = new BrigadierToIrLifter();
        compileSource = new TestSource("compile", new ArrayList<>());
    }

    // =========================================================================
    // Item 8: BrigadierToIrLifter
    // =========================================================================

    @Test
    void executeLeafTemplateFallbackAndItemReplaceSliceOnlyLeafText() throws CommandSyntaxException {
        // 1. Leaf TEMPLATE_ACTION inside `execute as @e[type=armor_stand] positioned ~1 ~ ~ run say hello $(name)`
        String fullMacro = "execute as @e[type=armor_stand] positioned ~1 ~ ~ run say hello $(name)";
        ExtractedSpine<TestSource> extracted = TestPackratArgumentBindings.extractSampleSpine(
                engine, fullMacro, Map.of("name", "Alex"), compileSource, 0);
        BrigadierToIrLifter.LiftedSpineIr lifted = lifter.liftExtractedSpine(
                ResourceId.of("audit", "exec_say"), extracted, 1, fx.unpacker, LiftOptions.DEFAULT);
        assertNotNull(lifted);
        Region r = lifted.irFunction().body();
        IrOp.ForEachEntity fe = assertInstanceOf(IrOp.ForEachEntity.class, r.ops().get(0));
        IrOp.Intrinsic leaf = findIntrinsic(fe.body(), FrontendOps.TEMPLATE_ACTION);
        assertNotNull(leaf, "Expected TEMPLATE_ACTION leaf inside lifted ForEachEntity");

        @SuppressWarnings("unchecked")
        ParameterizedChainBlueprint<TestSource> leafBlueprint =
                (ParameterizedChainBlueprint<TestSource>) ((Expr.Const) leaf.args().get(0)).value();
        assertEquals("say hello Alex", leafBlueprint.trimmedSampleInput(),
                "Leaf ParameterizedChainBlueprint sample input MUST be sliced to leaf command only!");

        // Instantiating and executing the leaf blueprint must run ONLY `say`!
        List<String> log = new ArrayList<>();
        TestSource src = new TestSource("stand1", log);
        ContextChain<TestSource> live = leafBlueprint.instantiate(src, new Object[]{"hello Alex"}, fx.unpacker);
        assertNotNull(live);
        live.executeAll(src, NOOP_CONSUMER);
        assertEquals(List.of("say:stand1:hello Alex"), log);

        // 2. `execute as @e[type=armor_stand] run item replace entity @s ...` passes ONLY leaf command to ITEM_ENTITY_OP!
        String fullItem = "execute as @e[type=armor_stand] run item replace entity @s weapon.mainhand with minecraft:stone 1";
        Region itemReg = lifter.liftPlainCommand(fx.parsePlain(fullItem), null, fullItem, 2, fx.unpacker, LiftOptions.DEFAULT);
        IrOp.Intrinsic itemOp = findIntrinsic(itemReg, OpRegistry.ITEM_ENTITY_OP);
        assertNotNull(itemOp);
        String storedRaw = (String) ((Expr.Const) itemOp.args().get(6)).value();
        assertEquals("item replace entity @s weapon.mainhand with minecraft:stone 1", storedRaw,
                "liftItemReplaceEntity MUST store sliced leaf text, NOT full outer execute command!");
    }

    @Test
    void wildcardScoreHolderRoutesToComplexOpAndFailsClosedInExecuteStore() throws CommandSyntaxException {
        // scoreboard players set/add/remove/get/enable/operation with `*` -> SCORE_OP_COMPLEX (never WriteState!)
        for (String cmd : List.of(
                "scoreboard players set * obj 5",
                "scoreboard players add * obj 2",
                "scoreboard players remove * obj 1",
                "scoreboard players get * obj",
                "scoreboard players enable * trig",
                "scoreboard players operation * a += #b c",
                "scoreboard players operation #a a += * c"
        )) {
            Region r = lifter.liftPlainCommand(fx.parsePlain(cmd), null, cmd, 1, fx.unpacker, LiftOptions.DEFAULT);
            IrOp.Intrinsic intr = assertInstanceOf(IrOp.Intrinsic.class, r.ops().get(0),
                    "Wildcard '*' must lift to SCORE_OP_COMPLEX for: " + cmd);
            assertEquals(OpRegistry.SCORE_OP_COMPLEX, intr.desc(), "Expected SCORE_OP_COMPLEX for: " + cmd);
        }

        // `execute store result score * obj run ...` must fail closed to VANILLA_ACTION (never literal fake player "*")!
        String storeWild = "execute store result score * obj run scoreboard players get #x obj";
        Region sw = lifter.liftPlainCommand(fx.parsePlain(storeWild), null, storeWild, 2, fx.unpacker, LiftOptions.DEFAULT);
        IrOp.Intrinsic intr = assertInstanceOf(IrOp.Intrinsic.class, sw.ops().get(0));
        assertEquals(FrontendOps.VANILLA_ACTION, intr.desc(),
                "execute store score * MUST fail closed to VANILLA_ACTION");
    }

    @Test
    void literalNbtToArgExprPreservesLongAndFloatLosslessly() throws CommandSyntaxException {
        String cmd = "function ns:f {big:9000000000000L,flt:0.1f}";
        Region r = lifter.liftPlainCommand(fx.parsePlain(cmd), null, cmd, 1, fx.unpacker, LiftOptions.DEFAULT);
        IrOp.Call call = assertInstanceOf(IrOp.Call.class, r.ops().get(0));
        assertEquals(2, call.args().size());

        Expr.Const cLong = assertInstanceOf(Expr.Const.class, call.args().get(0));
        assertEquals(ValueType.NBT, cLong.type(), "NbtLong must be preserved losslessly as Expr.Const.ofNbt");
        NbtValue.NbtLong nbtLong = assertInstanceOf(NbtValue.NbtLong.class, cLong.value());
        assertEquals(9_000_000_000_000L, nbtLong.value());

        Expr.Const cFloat = assertInstanceOf(Expr.Const.class, call.args().get(1));
        assertEquals(ValueType.FLOAT, cFloat.type(), "NbtFloat must be preserved as FLOAT, not widened to DOUBLE");
        assertEquals(0.1f, cFloat.asFloat());
    }

    @Test
    void liftDataEntityAndExecuteStoreGuardNonScalarFieldsAndNullScale() throws CommandSyntaxException {
        // Non-implemented / scaled non-numeric fields MUST route to ENTITY_DATA_GET (not ENTITY_FIELD_READ!)
        for (String cmd : List.of(
                "data get entity @s custom_data",
                "data get entity @s transformation",
                "data get entity @s Pos 2",
                "data get entity @s Tags 1"
        )) {
            Region r = lifter.liftPlainCommand(fx.parsePlain(cmd), null, cmd, 1, fx.unpacker, LiftOptions.DEFAULT);
            IrOp.Intrinsic intr = assertInstanceOf(IrOp.Intrinsic.class, r.ops().get(0));
            assertEquals(OpRegistry.ENTITY_DATA_GET, intr.desc(), "Must route to ENTITY_DATA_GET: " + cmd);
        }

        // Scalar field (scaled or unscaled) and unscaled list-length field still route to ENTITY_FIELD_READ!
        for (String cmd : List.of(
                "data get entity @s Health 10",
                "data get entity @s Tags",
                "data get entity @s Pos"
        )) {
            Region r = lifter.liftPlainCommand(fx.parsePlain(cmd), null, cmd, 2, fx.unpacker, LiftOptions.DEFAULT);
            IrOp.Intrinsic intr = assertInstanceOf(IrOp.Intrinsic.class, r.ops().get(0));
            assertEquals(OpRegistry.ENTITY_FIELD_READ, intr.desc(), "Must route to ENTITY_FIELD_READ: " + cmd);
        }

        // `execute store result entity @s transformation.translation float 1` MUST map to EntityPath, NOT DISPLAY_TRANSFORMATION!
        String storeTrans = "execute store result entity @s transformation.translation float 1 run scoreboard players get #x obj";
        Region rTrans = lifter.liftPlainCommand(fx.parsePlain(storeTrans), null, storeTrans, 3, fx.unpacker, LiftOptions.DEFAULT);
        IrOp.CaptureResult cr = assertInstanceOf(IrOp.CaptureResult.class, rTrans.ops().get(0));
        assertInstanceOf(StateLoc.EntityPath.class, cr.sink(),
                "transformation.translation MUST map to StateLoc.EntityPath, NOT EntityField(DISPLAY_TRANSFORMATION)!");
    }

    @Test
    void unprefixedMacroCoordsGuardRelativePrefixAndConflictingMacroParamTypesNarrowStrictly() {
        // 1. Unprefixed `$(x) $(y) $(z)` lifts natively ONLY with Phase-1 COORD_AXIS guards rejecting ~ / ^ injection!
        ExtractedSpine<TestSource> unprefTp = TestPackratArgumentBindings.extractSampleSpine(
                engine, "teleport @s $(x) $(y) $(z)", Map.of("x", "1", "y", "64", "z", "2"), compileSource, 0);
        assertNotNull(unprefTp);
        assertEquals(3, unprefTp.guardPlan().holes().size());
        for (SpineHoleSpec h : unprefTp.guardPlan().holes()) {
            assertEquals(SpineHoleSpec.HoleKind.COORD_AXIS, h.kind(),
                    "Unprefixed macro coord axis must carry Phase-1 COORD_AXIS guard");
            assertFalse(h.expectedRelative());
            assertFalse(h.expectedLocal());
        }
        // Runtime COORD_AXIS guard rejects relative/local prefix injection when absolute was specialized!
        assertNull(FusedMacroRuntimeHelper.extractCoordAxisHole(
                new TestStrTag("~5"), '\0', false, false, false, false, fx.unpacker),
                "Unprefixed absolute COORD_AXIS guard MUST reject relative '~5'");
        assertNull(FusedMacroRuntimeHelper.extractCoordAxisHole(
                new TestStrTag("^5"), '\0', false, false, false, false, fx.unpacker),
                "Unprefixed absolute COORD_AXIS guard MUST reject local '^5'");

        // Prefixed `~$(dy) ~$(dp)` lifts natively to ENTITY_ROTATE!
        ExtractedSpine<TestSource> prefRot = TestPackratArgumentBindings.extractSampleSpine(
                engine, "rotate @s ~$(dy) ~$(dp)", Map.of("dy", "10", "dp", "5"), compileSource, 0);
        Region rPrefRot = lifter.liftExtractedSpine(
                ResourceId.of("audit", "pref_rot"), prefRot, 3, fx.unpacker, LiftOptions.DEFAULT).irFunction().body();
        assertEquals(OpRegistry.ENTITY_ROTATE, assertInstanceOf(IrOp.Intrinsic.class, rPrefRot.ops().get(0)).desc());

        // 2. Overlapping macro parameter types narrow to their strict intersection (INT ∩ DOUBLE = INT)!
        assertEquals(MacroParamSchema.MacroParamType.INT,
                BrigadierToIrLifter.intersectParamType(
                        MacroParamSchema.MacroParamType.INT, MacroParamSchema.MacroParamType.DOUBLE),
                "INT + DOUBLE macro param usage MUST intersect to strictest required type INT!");
    }

    // =========================================================================
    // Item 9: Packrat Macro Engine — Injection Guard & Permission Isolation
    // =========================================================================

    @Test
    void packratEngineRejectsMacroSyntaxInjectionAndIsolatesByPermissionKey() {
        record PermSource(int permLevel, List<String> log) {}
        CommandDispatcher<PermSource> disp = new CommandDispatcher<>();
        disp.register(LiteralArgumentBuilder.<PermSource>literal("admin")
                .requires(s -> s.permLevel >= 4)
                .then(RequiredArgumentBuilder.<PermSource, Integer>argument("v", IntegerArgumentType.integer())
                        .executes(c -> { c.getSource().log.add("admin:" + IntegerArgumentType.getInteger(c, "v")); return 1; })));
        disp.register(LiteralArgumentBuilder.<PermSource>literal("user")
                .requires(s -> s.permLevel >= 0)
                .then(RequiredArgumentBuilder.<PermSource, Integer>argument("v", IntegerArgumentType.integer())
                        .executes(c -> { c.getSource().log.add("user:" + IntegerArgumentType.getInteger(c, "v")); return 1; })));

        McArgUnpacker permUnpacker = new McArgUnpacker() {
            @Override public Object permissionCacheKey(Object s) { return s instanceof PermSource p ? p.permLevel() : null; }
            @Override public ArgSpanKind classifyArgumentType(ArgumentType<?> t) { return fx.unpacker.classifyArgumentType(t); }
            @Override public CoordExpr unpackCoordinates(Object v) { return fx.unpacker.unpackCoordinates(v); }
            @Override public RotExpr unpackRotation(Object v) { return fx.unpacker.unpackRotation(v); }
            @Override public SelectorPlan unpackEntitySelector(Object v) { return fx.unpacker.unpackEntitySelector(v); }
            @Override public ScoreHolder unpackScoreHolders(Object v) { return fx.unpacker.unpackScoreHolders(v); }
            @Override public ScoreRange unpackIntRange(Object v) { return fx.unpacker.unpackIntRange(v); }
            @Override public NbtValue unpackNbtTag(Object v) { return fx.unpacker.unpackNbtTag(v); }
            @Override public CompiledPath unpackNbtPath(Object v) { return fx.unpacker.unpackNbtPath(v); }
            @Override public BlockMatcher unpackBlockMatcher(Object v) { return fx.unpacker.unpackBlockMatcher(v); }
            @Override public ResourceId unpackResourceId(Object v) { return fx.unpacker.unpackResourceId(v); }
            @Override public int unpackSwizzle(Object v) { return fx.unpacker.unpackSwizzle(v); }
            @Override public ScoreArithKind unpackScoreOp(Object v) { return fx.unpacker.unpackScoreOp(v); }
            @Override public PredicatePayload unpackPredicateToJson(Object v) { return fx.unpacker.unpackPredicateToJson(v); }
            @Override public Object makeVec3Coordinates(double x, boolean rx, double y, boolean ry, double z, boolean rz, boolean loc) {
                return fx.unpacker.makeVec3Coordinates(x, rx, y, ry, z, rz, loc);
            }
            @Override public Object makeVec2Coordinates(double x, boolean rx, double z, boolean rz) {
                return fx.unpacker.makeVec2Coordinates(x, rx, z, rz);
            }
            @Override public Object makeRotation(float yaw, boolean ry, float pitch, boolean rp) {
                return fx.unpacker.makeRotation(yaw, ry, pitch, rp);
            }
            @Override public Number unwrapNumericTag(Object v) { return fx.unpacker.unwrapNumericTag(v); }
            @Override public String unwrapStringTag(Object v) { return fx.unpacker.unwrapStringTag(v); }
            @Override public Object copyCompoundTag(Object v) { return fx.unpacker.copyCompoundTag(v); }
            @Override public String stringifyVanillaTag(Object v) { return fx.unpacker.stringifyVanillaTag(v); }
        };

        BrigadierIncrementalMacroEngine<PermSource> permEngine = BrigadierIncrementalMacroEngine.create(
                disp, ArgumentGrammarRegistry.createDefault(), permUnpacker, PackratEngineConfig.DEFAULT);
        var line = permEngine.compileLine("$(cmd) $(v)");

        PermSource opSrc = new PermSource(4, new ArrayList<>());
        PermSource playerSrc = new PermSource(0, new ArrayList<>());

        // 1. Structural value containing `$()` MUST be rejected (no unknown root command match)!
        assertFalse(line.instantiate(opSrc, Map.of("cmd", new TestStrTag("$(nested)"), "v", new TestNumTag(1))).succeeded(),
                "Structural values containing '$(' MUST be rejected!");

        // 2. Op specializes `admin` -> succeeds under permissionKey=4
        assertTrue(line.instantiate(opSrc, Map.of("cmd", new TestStrTag("admin"), "v", new TestNumTag(5))).succeeded());

        // 3. Non-op (permissionKey=0) MUST NOT hit op's cached `admin` scope!
        assertFalse(line.instantiate(playerSrc, Map.of("cmd", new TestStrTag("admin"), "v", new TestNumTag(5))).succeeded(),
                "Non-op permissionKey=0 MUST NOT reuse op-level cached scope (no cache poisoning)!");

        // 4. Op calling again still succeeds cleanly under its own scope!
        assertTrue(line.instantiate(opSrc, Map.of("cmd", new TestStrTag("admin"), "v", new TestNumTag(9))).succeeded());
    }

    // =========================================================================
    // Item 10: FusedMacroRuntimeHelper — Vanilla Center-Correct & IntCoords
    // =========================================================================

    @Test
    void fusedCoordAxisExtractorAppliesVanillaCenterCorrectAndRejectsNonIntOnIntCoords() {
        // 1. Center-correct X/Z axis: dotless integer -3 -> -2.5, dotless StringTag("7") -> 7.5,
        //    dotted StringTag("7.0") -> 7.0, relative StringTag("~7") -> 7.0!
        assertEquals(-2.5, FusedMacroRuntimeHelper.extractCoordAxisHoleUnboxed(
                new TestNumTag(-3), '\0', false, false, true, false, fx.unpacker));
        assertEquals(7.5, FusedMacroRuntimeHelper.extractCoordAxisHoleUnboxed(
                new TestStrTag("7"), '\0', false, false, true, false, fx.unpacker),
                "Dotless StringTag must center +0.5");
        assertEquals(7.0, FusedMacroRuntimeHelper.extractCoordAxisHoleUnboxed(
                new TestStrTag("7.0"), '\0', false, false, true, false, fx.unpacker),
                "Dotted StringTag must NOT center");
        assertEquals(7.0, FusedMacroRuntimeHelper.extractCoordAxisHoleUnboxed(
                new TestStrTag("~7"), '\0', true, false, true, false, fx.unpacker),
                "Relative StringTag must NOT center");
        // Y axis (centerCorrect=false): dotless integer 64 -> 64.0 (NO centering!)
        assertEquals(64.0, FusedMacroRuntimeHelper.extractCoordAxisHoleUnboxed(
                new TestNumTag(64), '\0', false, false, false, false, fx.unpacker));

        // 2. ColumnPosArgument (intCoords == true): rejects non-integer floats/doubles & dotted strings!
        assertTrue(Double.isNaN(FusedMacroRuntimeHelper.extractCoordAxisHoleUnboxed(
                new TestNumTag(3.5), '\0', false, false, false, true, fx.unpacker)),
                "IntCoords must reject non-integer Double 3.5");
        assertTrue(Double.isNaN(FusedMacroRuntimeHelper.extractCoordAxisHoleUnboxed(
                new TestNumTag(3.25f), '\0', false, false, false, true, fx.unpacker)),
                "IntCoords must reject non-integer Float 3.25f");
        assertTrue(Double.isNaN(FusedMacroRuntimeHelper.extractCoordAxisHoleUnboxed(
                new TestStrTag("3.5"), '\0', false, false, false, true, fx.unpacker)),
                "IntCoords must reject dotted String '3.5'");
        assertEquals(5.0, FusedMacroRuntimeHelper.extractCoordAxisHoleUnboxed(
                new TestNumTag(5), '\0', false, false, false, true, fx.unpacker));
        assertEquals(-8.0, FusedMacroRuntimeHelper.extractCoordAxisHoleUnboxed(
                new TestStrTag("-8"), '\0', false, false, false, true, fx.unpacker));
    }

    // =========================================================================
    // Item 11: OperandEffectDeriver
    // =========================================================================

    @Test
    void operandEffectDeriverCoversBossbarScheduleAdvancementRevokeXpAndDynamicSelector() throws CommandSyntaxException {
        CommandDispatcher<TestSource> disp = new CommandDispatcher<>();
        disp.register(LiteralArgumentBuilder.<TestSource>literal("bossbar")
                .then(LiteralArgumentBuilder.<TestSource>literal("set")
                        .then(RequiredArgumentBuilder.<TestSource, TestBrigadierFixture.TestResRef>argument("id", new TestBrigadierFixture.TestResourceArg())
                                .then(LiteralArgumentBuilder.<TestSource>literal("name")
                                        .then(RequiredArgumentBuilder.<TestSource, String>argument("name", StringArgumentType.greedyString()).executes(c -> 1))))));
        disp.register(LiteralArgumentBuilder.<TestSource>literal("schedule")
                .then(LiteralArgumentBuilder.<TestSource>literal("function")
                        .then(RequiredArgumentBuilder.<TestSource, TestBrigadierFixture.TestResRef>argument("fn", new TestBrigadierFixture.TestResourceArg()).executes(c -> 1))));
        disp.register(LiteralArgumentBuilder.<TestSource>literal("advancement")
                .then(LiteralArgumentBuilder.<TestSource>literal("revoke")
                        .then(RequiredArgumentBuilder.<TestSource, TestBrigadierFixture.TestSelector>argument("targets", new TestBrigadierFixture.TestEntityArg())
                                .then(LiteralArgumentBuilder.<TestSource>literal("everything").executes(c -> 1)))));
        disp.register(LiteralArgumentBuilder.<TestSource>literal("xp")
                .then(LiteralArgumentBuilder.<TestSource>literal("add")
                        .then(RequiredArgumentBuilder.<TestSource, TestBrigadierFixture.TestSelector>argument("targets", new TestBrigadierFixture.TestEntityArg())
                                .then(RequiredArgumentBuilder.<TestSource, Integer>argument("amount", IntegerArgumentType.integer()).executes(c -> 1))))
                .then(LiteralArgumentBuilder.<TestSource>literal("query")
                        .then(RequiredArgumentBuilder.<TestSource, TestBrigadierFixture.TestSelector>argument("targets", new TestBrigadierFixture.TestEntityArg())
                                .then(LiteralArgumentBuilder.<TestSource>literal("levels").executes(c -> 1)))));
        disp.register(LiteralArgumentBuilder.<TestSource>literal("gamemode")
                .then(LiteralArgumentBuilder.<TestSource>literal("creative")
                        .then(RequiredArgumentBuilder.<TestSource, TestBrigadierFixture.TestSelector>argument("targets", new TestBrigadierFixture.TestEntityArg()).executes(c -> 1))));

        // 1. bossbar set -> readsBossbar, writesBossbar, conservative score/storage reads
        var bbEff = derivePlain(disp, "bossbar set ns:b name {\"score\":{\"name\":\"#x\",\"objective\":\"s\"}}");
        assertTrue(bbEff.readsBossbar());
        assertTrue(bbEff.writesBossbar());
        assertEquals(ScoreEffect.READ_ALL, bbEff.scores());
        assertEquals(StorageEffect.READ_ALL, bbEff.storage());

        // 2. schedule -> writesWorldGlobals=true, mutatesState=true
        var schEff = derivePlain(disp, "schedule function ns:tick");
        assertTrue(schEff.writesWorldGlobals());
        assertTrue(schEff.mutatesState());

        // 3. advancement revoke -> non-zero writeFieldMask (CUSTOM_MERGE.singleBit()), mutatesState=true
        var advEff = derivePlain(disp, "advancement revoke @a everything");
        assertEquals(EntityFieldId.CUSTOM_MERGE.singleBit(), advEff.entities().writeFieldMask());
        assertTrue(advEff.mutatesState());

        // 4. xp add -> criterionWriteAll=true; xp query -> criterionWriteAll=false
        var xpAddEff = derivePlain(disp, "xp add @a 10");
        assertTrue(xpAddEff.scores().criterionWriteAll(), "xp add must set criterionWriteAll=true");
        var xpQueryEff = derivePlain(disp, "xp query @s levels");
        assertFalse(xpQueryEff.scores().criterionWriteAll(), "xp query must NOT write criterion scores");

        // 5. Truly opaque dynamic ENTITY_SELECTOR ($(target)) -> includes CTX_ROT_MASK, StorageEffect.READ_ALL,
        //    readsBlocks, readsWorldGlobals, readsBossbar, usesRng; whereas structured `@e[tag=$(t)]` refines via StaticSelectorHints!
        BrigadierIncrementalMacroEngine<TestSource> dispEngine = BrigadierIncrementalMacroEngine.create(
                disp, TestPackratArgumentBindings.createFixtureRegistry(fx), fx.unpacker);
        ExtractedSpine<TestSource> opaqueDynSpine = TestPackratArgumentBindings.extractSampleSpine(
                dispEngine, "gamemode creative $(target)", Map.of("target", "@e[tag=boss]"), compileSource, 0);
        EffectSummary opaqueDynEff = OperandEffectDeriver.deriveForSpineSuffix(
                opaqueDynSpine.stages(), opaqueDynSpine.sampleExpandedInput(), fx.unpacker, false).summary();
        assertNotEquals(0, opaqueDynEff.ctxReadMask() & StateLoc.CTX_ROT_MASK);
        assertEquals(StorageEffect.READ_ALL, opaqueDynEff.storage());
        assertTrue(opaqueDynEff.readsBlocks());
        assertTrue(opaqueDynEff.readsWorldGlobals());
        assertTrue(opaqueDynEff.readsBossbar());
        assertTrue(opaqueDynEff.usesRng());

        ExtractedSpine<TestSource> hintedDynSpine = TestPackratArgumentBindings.extractSampleSpine(
                dispEngine, "gamemode creative @e[tag=$(t)]", Map.of("t", "boss"), compileSource, 0);
        EffectSummary hintedDynEff = OperandEffectDeriver.deriveForSpineSuffix(
                hintedDynSpine.stages(), hintedDynSpine.sampleExpandedInput(), fx.unpacker, false).summary();
        assertTrue(hintedDynEff.entities().readTypeMask() != 0L && hintedDynEff.entities().readAllTags(),
                "Structured dynamic tag selector still reads entities and tags");
        assertFalse(hintedDynEff.usesRng(), "Structured @e[tag=$(t)] without predicate/sort=random must not claim usesRng");
        assertFalse(hintedDynEff.readsBossbar(), "Structured @e[tag=$(t)] must not claim readsBossbar");
    }

    // =========================================================================
    // Item 12: BuiltInConditionHandlers + JsonPredicateLowerer
    // =========================================================================

    @Test
    void jsonPredicateLowererFixesCanSeeSkyAuthoritativeSnapshotAndSaturatingRounding() {
        // 1. can_see_sky: false MUST guard with POS_LOADED_IN_BOUNDS so unloaded/out-of-bounds positions return false!
        var skyRes = JsonPredicateLowerer.DEFAULT.lower(JsonParser.parseString(
                "{\"condition\":\"minecraft:location_check\",\"predicate\":{\"can_see_sky\":false}}"));
        assertTrue(skyRes.fullyNative());
        assertTrue(exprContainsOp(skyRes.expr(), OpRegistry.POS_LOADED_IN_BOUNDS),
                "can_see_sky must be guarded by POS_LOADED_IN_BOUNDS");
        assertTrue(exprContainsOp(skyRes.expr(), OpRegistry.PRED_CAN_SEE_SKY));

        // 2. isDummyObjective honors IrPack.AUTHORITATIVE_SNAPSHOT_KEY!
        Map<String, ObjectiveKind> authKinds = Map.of(
                IrPack.AUTHORITATIVE_SNAPSHOT_KEY, ObjectiveKind.DUMMY,
                "known_dummy", ObjectiveKind.DUMMY
        );
        var opts = new JsonPredicateLowerer.Options(null, authKinds, PredicateLowerer.ContextMode.COMMAND, null);
        var unknownObj = JsonPredicateLowerer.DEFAULT.lower(JsonParser.parseString(
                "{\"condition\":\"minecraft:entity_scores\",\"entity\":\"this\",\"scores\":{\"missing_obj\":1}}"), null, opts);
        assertTrue(unknownObj.expr().toString().contains("isDummy=false"),
                "Authoritative snapshot must treat absent objective as non-dummy");

        var knownDummy = JsonPredicateLowerer.DEFAULT.lower(JsonParser.parseString(
                "{\"condition\":\"minecraft:entity_scores\",\"entity\":\"this\",\"scores\":{\"known_dummy\":1}}"), null, opts);
        assertTrue(knownDummy.expr().toString().contains("isDummy=true"),
                "Authoritative snapshot must keep explicitly listed dummy objective as dummy");

        // 3. Saturating int rounding via Math.round((float) d) instead of overflowing (int) Math.round(double)!
        var hiRes = JsonPredicateLowerer.DEFAULT.lower(JsonParser.parseString(
                "{\"condition\":\"minecraft:value_check\",\"value\":{\"type\":\"minecraft:constant\",\"value\":3000000000.0},\"range\":3000000000.0}"));
        assertTrue(hiRes.fullyNative());
        assertTrue(hiRes.expr().toString().contains(String.valueOf(Integer.MAX_VALUE)),
                "3000000000.0 must saturate to Integer.MAX_VALUE: " + hiRes.expr());

        var loRes = JsonPredicateLowerer.DEFAULT.lower(JsonParser.parseString(
                "{\"condition\":\"minecraft:value_check\",\"value\":-3000000000.0,\"range\":{\"min\":-3000000000.0,\"max\":3000000000.0}}"));
        assertTrue(loRes.fullyNative());
        assertTrue(loRes.expr().toString().contains(String.valueOf(Integer.MIN_VALUE)),
                "-3000000000.0 must saturate to Integer.MIN_VALUE: " + loRes.expr());
    }

    // ---- Helpers ----

    private EffectSummary derivePlain(CommandDispatcher<TestSource> disp, String cmd) {
        var parsed = disp.parse(cmd, compileSource);
        ContextChain<TestSource> chain = ContextChain.tryFlatten(parsed.getContext().build(cmd)).orElseThrow();
        List<com.mojang.brigadier.context.CommandContext<TestSource>> stages = new ArrayList<>();
        for (ContextChain<TestSource> cur = chain; cur != null; cur = cur.nextStage()) {
            stages.add(cur.getTopContext());
        }
        return OperandEffectDeriver.deriveForPlain(stages, cmd, fx.unpacker, false).summary();
    }

    private static IrOp.Intrinsic findIntrinsic(Region r, OpDesc desc) {
        for (IrOp op : r.ops()) {
            if (op instanceof IrOp.Intrinsic intr && intr.desc().equals(desc)) return intr;
            for (Region child : op.childRegions()) {
                IrOp.Intrinsic found = findIntrinsic(child, desc);
                if (found != null) return found;
            }
        }
        return null;
    }

    private static boolean exprContainsOp(Expr e, OpDesc desc) {
        boolean[] found = new boolean[1];
        IrTraversal.forEachExpr(e, sub -> {
            if (sub instanceof Expr.Query q && q.desc().equals(desc)) found[0] = true;
        });
        return found[0];
    }
}
