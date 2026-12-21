package com.mcfjit.frontend;

import com.google.gson.JsonParser;
import com.mcfjit.frontend.TestBrigadierFixture.TestCoords;
import com.mcfjit.frontend.TestBrigadierFixture.TestNumTag;
import com.mcfjit.frontend.TestBrigadierFixture.TestSource;
import com.mcfjit.frontend.TestBrigadierFixture.TestStrTag;
import com.mcfjit.frontend.TestBrigadierFixture.TestVec2;
import com.mcfjit.frontend.lift.BrigadierToIrLifter;
import com.mcfjit.frontend.lift.BrigadierToIrLifter.FunctionEntry;
import com.mcfjit.frontend.lift.BrigadierToIrLifter.LiftOptions;
import com.mcfjit.frontend.lift.OperandEffectDeriver;
import com.mcfjit.frontend.predicate.JsonPredicateLowerer;
import com.mcfjit.frontend.template.ArgBinder;
import com.mcfjit.frontend.template.PolymorphicMacroCache;
import com.mcfjit.frontend.template.TemplateCommandParser;
import com.mcfjit.frontend.template.TemplateContextChain;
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
    // Item 8: BrigadierToIrLifter
    // =========================================================================

    @Test
    void executeLeafTemplateFallbackAndItemReplaceSliceOnlyLeafText() throws CommandSyntaxException {
        // 1. Leaf TEMPLATE_ACTION inside `execute as @e[type=armor_stand] positioned ~1 ~ ~ run say hello $(name)`
        String fullMacro = "execute as @e[type=armor_stand] positioned ~1 ~ ~ run say hello $(name)";
        TemplateContextChain<TestSource> parsed = templateParser
                .parse(fx.dispatcher, fullMacro, compileSource, fx.unpacker)
                .orElseThrow();
        Region r = lifter.liftTemplateCommand(parsed, 1, fx.unpacker, LiftOptions.DEFAULT, new LinkedHashMap<>());
        IrOp.ForEachEntity fe = assertInstanceOf(IrOp.ForEachEntity.class, r.ops().get(0));
        IrOp.Intrinsic leaf = findIntrinsic(fe.body(), FrontendOps.TEMPLATE_ACTION);
        assertNotNull(leaf, "Expected TEMPLATE_ACTION leaf inside lifted ForEachEntity");

        VanillaCommandPayload payload = (VanillaCommandPayload) ((Expr.Const) leaf.args().get(0)).value();
        assertEquals("say hello $(name)", payload.rawCommand());
        @SuppressWarnings("unchecked")
        TemplateContextChain<TestSource> leafChain = (TemplateContextChain<TestSource>) payload.contextChainOrTemplate();
        assertEquals("say hello $(name)", leafChain.rawTemplate(),
                "Leaf TemplateContextChain.rawTemplate MUST be sliced to leaf command only!");
        assertEquals("say hello $(name)", leafChain.parsedTemplate().rawTemplate(),
                "Leaf fallback parsedTemplate MUST NOT contain enclosing execute modifiers!");
        assertEquals(0, leafChain.executableStage().range().getStart(),
                "Rebased leaf stage range must start at 0");

        // Instantiating and executing the rebased leaf chain must run ONLY `say`!
        List<String> log = new ArrayList<>();
        TestSource src = new TestSource("stand1", log);
        ContextChain<TestSource> live = leafChain.instantiate(src, Map.of("name", new TestStrTag("Alex")), fx.unpacker);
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
    void unprefixedMacroCoordsFailClosedAndConflictingMacroParamTypesWidenToAny() {
        // 1. Unprefixed `$(x) $(y) $(z)` and `$(yaw) $(pitch)` fail closed to TEMPLATE_ACTION
        TemplateContextChain<TestSource> unprefTp = templateParser
                .parse(fx.dispatcher, "teleport @s $(x) $(y) $(z)", compileSource, fx.unpacker)
                .orElseThrow();
        Region rUnprefTp = lifter.liftTemplateCommand(unprefTp, 1, fx.unpacker, LiftOptions.DEFAULT, new LinkedHashMap<>());
        assertEquals(FrontendOps.TEMPLATE_ACTION, assertInstanceOf(IrOp.Intrinsic.class, rUnprefTp.ops().get(0)).desc(),
                "Unprefixed macro coords must fail closed to TEMPLATE_ACTION");

        TemplateContextChain<TestSource> unprefRot = templateParser
                .parse(fx.dispatcher, "rotate @s $(yaw) $(pitch)", compileSource, fx.unpacker)
                .orElseThrow();
        Region rUnprefRot = lifter.liftTemplateCommand(unprefRot, 2, fx.unpacker, LiftOptions.DEFAULT, new LinkedHashMap<>());
        assertEquals(FrontendOps.TEMPLATE_ACTION, assertInstanceOf(IrOp.Intrinsic.class, rUnprefRot.ops().get(0)).desc(),
                "Unprefixed macro rotation must fail closed to TEMPLATE_ACTION");

        // Prefixed `~$(dx) ~ ~$(dz)` and `~$(dy) ~$(dp)` still lift natively!
        TemplateContextChain<TestSource> prefRot = templateParser
                .parse(fx.dispatcher, "rotate @s ~$(dy) ~$(dp)", compileSource, fx.unpacker)
                .orElseThrow();
        Region rPrefRot = lifter.liftTemplateCommand(prefRot, 3, fx.unpacker, LiftOptions.DEFAULT, new LinkedHashMap<>());
        assertEquals(OpRegistry.ENTITY_ROTATE, assertInstanceOf(IrOp.Intrinsic.class, rPrefRot.ops().get(0)).desc());

        // 2. Overlapping macro parameter types across lines narrow to their strict intersection (INT ∩ DOUBLE = INT)!
        TemplateContextChain<TestSource> line1 = templateParser
                .parse(fx.dispatcher, "scoreboard players add #cnt obj $(v)", compileSource, fx.unpacker)
                .orElseThrow();
        TemplateContextChain<TestSource> line2 = templateParser
                .parse(fx.dispatcher, "teleport @s ~$(v) ~ ~", compileSource, fx.unpacker)
                .orElseThrow();
        IrFunction fn = lifter.liftFunction(ResourceId.of("audit", "narrow"),
                List.of(
                        new FunctionEntry.TemplateCommand<>(line1, line1.rawTemplate(), 1),
                        new FunctionEntry.TemplateCommand<>(line2, line2.rawTemplate(), 2)
                ), fx.unpacker, LiftOptions.DEFAULT);
        assertEquals(1, fn.params().size());
        assertEquals("v", fn.params().get(0).name());
        assertEquals(MacroParamSchema.MacroParamType.INT, fn.params().get(0).type(),
                "INT + DOUBLE macro param usage MUST intersect to strictest required type INT!");
    }

    // =========================================================================
    // Item 9: PolymorphicMacroCache
    // =========================================================================

    @Test
    void polymorphicMacroCacheRejectsMacroSyntaxInjectionAndIsolatesByPermissionKey() {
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

        PolymorphicMacroCache<PermSource> cache = new PolymorphicMacroCache<>(
                disp, "$(cmd) $(v)", List.of("cmd"), templateParser, 8);

        PermSource opSrc = new PermSource(4, new ArrayList<>());
        PermSource playerSrc = new PermSource(0, new ArrayList<>());

        // 1. Structural value containing `$()` MUST be rejected (prevents double macro expansion)!
        assertTrue(cache.lookupOrSpecialize(Map.of("cmd", new TestStrTag("$(nested)"), "v", new TestNumTag(1)),
                opSrc, fx.unpacker, Integer.valueOf(4)).isEmpty(),
                "Structural values containing '$(' MUST be rejected!");

        // 2. Op specializes `admin` -> succeeds under permissionKey=4
        assertTrue(cache.lookupOrSpecialize(Map.of("cmd", new TestStrTag("admin"), "v", new TestNumTag(5)),
                opSrc, fx.unpacker, Integer.valueOf(4)).isPresent());

        // 3. Non-op (permissionKey=0) MUST NOT hit op's cached `admin` chain!
        assertTrue(cache.lookupOrSpecialize(Map.of("cmd", new TestStrTag("admin"), "v", new TestNumTag(5)),
                playerSrc, fx.unpacker, Integer.valueOf(0)).isEmpty(),
                "Non-op permissionKey=0 MUST NOT reuse op-level cached chain (no cache poisoning)!");

        // 4. Op calling again still hits its own cached entry!
        long hitsBefore = cache.hits();
        assertTrue(cache.lookupOrSpecialize(Map.of("cmd", new TestStrTag("admin"), "v", new TestNumTag(9)),
                opSrc, fx.unpacker, Integer.valueOf(4)).isPresent());
        assertEquals(hitsBefore + 1, cache.hits());
    }

    // =========================================================================
    // Item 10: ArgBinder + ArgSpanScanner + McArgUnpacker
    // =========================================================================

    @Test
    void argBinderAppliesVanillaCenterCorrectAndRejectsNonIntOnIntCoords() throws CommandSyntaxException {
        CommandDispatcher<TestSource> disp = new CommandDispatcher<>();
        TestBrigadierFixture.TestCoordsArg centeredVec3 = new TestBrigadierFixture.TestCoordsArg();
        TestBrigadierFixture.TestVec2Arg centeredVec2 = new TestBrigadierFixture.TestVec2Arg();
        TestBrigadierFixture.TestVec2Arg intColumnPos = new TestBrigadierFixture.TestVec2Arg();

        disp.register(LiteralArgumentBuilder.<TestSource>literal("cvec3")
                .then(RequiredArgumentBuilder.<TestSource, TestCoords>argument("pos", centeredVec3)
                        .executes(c -> { c.getSource().log.add(String.valueOf(c.getArgument("pos", TestCoords.class))); return 1; })));
        disp.register(LiteralArgumentBuilder.<TestSource>literal("cvec2")
                .then(RequiredArgumentBuilder.<TestSource, TestVec2>argument("pos", centeredVec2)
                        .executes(c -> { c.getSource().log.add(String.valueOf(c.getArgument("pos", TestVec2.class))); return 1; })));
        disp.register(LiteralArgumentBuilder.<TestSource>literal("colpos")
                .then(RequiredArgumentBuilder.<TestSource, TestVec2>argument("pos", intColumnPos)
                        .executes(c -> { c.getSource().log.add(String.valueOf(c.getArgument("pos", TestVec2.class))); return 1; })));

        McArgUnpacker customUnpacker = new McArgUnpacker() {
            @Override public ArgSpanKind classifyArgumentType(ArgumentType<?> type) {
                if (type == centeredVec3) return ArgSpanKind.VEC3_OR_BLOCKPOS;
                if (type == centeredVec2 || type == intColumnPos) return ArgSpanKind.VEC2_OR_ROT;
                return fx.unpacker.classifyArgumentType(type);
            }
            @Override public boolean requiresCenterCorrect(ArgumentType<?> type) {
                return type == centeredVec3 || type == centeredVec2;
            }
            @Override public boolean isIntCoordsArgumentType(ArgumentType<?> type) {
                return type == intColumnPos;
            }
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

        // 1. Static dotless X=10 -> 10.5, static Y=64 -> 64.0 (NO centering on Y!), dynamic Z=Int(-3) -> -2.5!
        var v3Chain = templateParser.parse(disp, "cvec3 10 64 $(z)", compileSource, customUnpacker).orElseThrow();
        List<String> log = new ArrayList<>();
        TestSource src = new TestSource("p", log);
        var live1 = v3Chain.instantiate(src, Map.of("z", new TestNumTag(-3)), customUnpacker);
        assertNotNull(live1);
        live1.executeAll(src, NOOP_CONSUMER);
        assertEquals(List.of("TestCoords[x=10.5, relX=false, y=64.0, relY=false, z=-2.5, relZ=false, local=false]"), log);

        // Dynamic dotless StringTag("7") -> 7.5; dotted StringTag("7.0") -> 7.0; relative StringTag("~7") -> 7.0 (rel=true)!
        log.clear();
        v3Chain.instantiate(src, Map.of("z", new TestStrTag("7")), customUnpacker).executeAll(src, NOOP_CONSUMER);
        assertTrue(log.get(0).contains("z=7.5, relZ=false"), "Dotless StringTag must center +0.5: " + log.get(0));
        log.clear();
        v3Chain.instantiate(src, Map.of("z", new TestStrTag("7.0")), customUnpacker).executeAll(src, NOOP_CONSUMER);
        assertTrue(log.get(0).contains("z=7.0, relZ=false"), "Dotted StringTag must NOT center: " + log.get(0));
        log.clear();
        v3Chain.instantiate(src, Map.of("z", new TestStrTag("~7")), customUnpacker).executeAll(src, NOOP_CONSUMER);
        assertTrue(log.get(0).contains("z=7.0, relZ=true"), "Relative StringTag must NOT center: " + log.get(0));

        // 2. ColumnPosArgument (isIntCoordsArgumentType == true): rejects non-integer floats/doubles & dotted strings!
        var colChain = templateParser.parse(disp, "colpos $(x) $(z)", compileSource, customUnpacker).orElseThrow();
        assertNull(colChain.instantiate(src, Map.of("x", new TestNumTag(3.5), "z", new TestNumTag(1)), customUnpacker),
                "IntCoords must reject non-integer Double 3.5");
        assertNull(colChain.instantiate(src, Map.of("x", new TestNumTag(3.25f), "z", new TestNumTag(1)), customUnpacker),
                "IntCoords must reject non-integer Float 3.25f");
        assertNull(colChain.instantiate(src, Map.of("x", new TestStrTag("3.5"), "z", new TestNumTag(1)), customUnpacker),
                "IntCoords must reject dotted String '3.5'");
        log.clear();
        var colOk = colChain.instantiate(src, Map.of("x", new TestNumTag(5), "z", new TestStrTag("-8")), customUnpacker);
        assertNotNull(colOk);
        colOk.executeAll(src, NOOP_CONSUMER);
        assertEquals(List.of("TestVec2[x=5.0, relX=false, z=-8.0, relZ=false]"), log);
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

        // 5. Dynamic ENTITY_SELECTOR -> includes CTX_ROT_MASK, StorageEffect.READ_ALL, readsBlocks, readsWorldGlobals, readsBossbar, usesRng
        var dynChain = templateParser.parse(disp, "gamemode creative @e[tag=$(t)]", compileSource, fx.unpacker).orElseThrow();
        EffectSummary dynEff = OperandEffectDeriver.deriveForTemplate(dynChain, fx.unpacker, false).summary();
        assertNotEquals(0, dynEff.ctxReadMask() & StateLoc.CTX_ROT_MASK);
        assertEquals(StorageEffect.READ_ALL, dynEff.storage());
        assertTrue(dynEff.readsBlocks());
        assertTrue(dynEff.readsWorldGlobals());
        assertTrue(dynEff.readsBossbar());
        assertTrue(dynEff.usesRng());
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
