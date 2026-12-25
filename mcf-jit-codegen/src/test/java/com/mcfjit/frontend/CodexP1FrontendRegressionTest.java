package com.mcfjit.frontend;

import com.mcfjit.frontend.TestBrigadierFixture.TestNumTag;
import com.mcfjit.frontend.TestBrigadierFixture.TestSource;
import com.mcfjit.frontend.TestBrigadierFixture.TestStrTag;
import com.mcfjit.frontend.lift.BrigadierToIrLifter;
import com.mcfjit.frontend.lift.BrigadierToIrLifter.LiftOptions;
import com.mcfjit.frontend.lift.OperandEffectDeriver;
import com.mcfjit.frontend.packrat.BrigadierIncrementalMacroEngine;
import com.mcfjit.frontend.packrat.PackratEngineConfig;
import com.mcfjit.frontend.packrat.TestPackratArgumentBindings;
import com.mcfjit.frontend.packrat.brigadier.ArgumentGrammarRegistry;
import com.mcfjit.jit.macro.FusedMacroGuardCompiler;
import com.mcfjit.jit.macro.FusedMacroTestCompiler;
import com.mcfjit.frontend.packrat.fusion.SpineStageExtractor.ExtractedSpine;
import com.mcfjit.jit.macro.Tier4FusedMacroLine;
import com.mcfjit.ir.analysis.EffectSummary;
import com.mcfjit.ir.analysis.EntityEffect;
import com.mcfjit.ir.analysis.StorageEffect;
import com.mcfjit.ir.interp.MockEntity;
import com.mcfjit.ir.interp.MockWorld;
import com.mcfjit.ir.interp.VanillaReferenceInterpreter;
import com.mcfjit.ir.model.*;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.ResultConsumer;
import com.mojang.brigadier.arguments.ArgumentType;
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
 * Targeted regression suite for Codex P1 findings in {@code mcf-brigadier-frontend/}:
 * <ul>
 *   <li>A-P1-02: {@code item modify block/entity} effects in {@link OperandEffectDeriver}</li>
 *   <li>A-P1-03: Eager store-target capture fail-closed for selected score/non-self entity stores</li>
 *   <li>A-P1-04: {@code execute positioned <pos>} resets {@code CTX_ANCHOR} to {@code FEET}</li>
 *   <li>A-P1-05: Terminal {@code execute if data storage/entity} emits exact count queries</li>
 *   <li>A-P1-06: Sibling literal precedence collision guard in Packrat Tier-4 extraction</li>
 *   <li>A-P1-07: Permission cache key + runtime {@code canUse(source)} enforcement in Packrat Tier-4</li>
 *   <li>A-P1-08: {@code execute unless score} with {@code ScoreHolder.Selected} fails closed to Vanilla</li>
 * </ul>
 */
final class CodexP1FrontendRegressionTest {

    private static final ResultConsumer<TestSource> NOOP_CONSUMER = (ctx, success, result) -> {};

    private TestBrigadierFixture fx;
    private BrigadierToIrLifter lifter;
    private TestSource compileSource;

    @BeforeEach
    void setUp() {
        fx = new TestBrigadierFixture();
        lifter = new BrigadierToIrLifter();
        compileSource = new TestSource("compile", new ArrayList<>());
    }

    // =========================================================================
    // A-P1-02: item modify block & item modify entity effects
    // =========================================================================

    @Test
    void itemModifyBlockAndNonPlayerEntityRequireScoreFlushAndUseRng() {
        CommandDispatcher<TestSource> disp = new CommandDispatcher<>();
        disp.register(LiteralArgumentBuilder.<TestSource>literal("item")
                .then(LiteralArgumentBuilder.<TestSource>literal("modify")
                        .then(LiteralArgumentBuilder.<TestSource>literal("block")
                                .then(RequiredArgumentBuilder.<TestSource, TestBrigadierFixture.TestCoords>argument("pos", new TestBrigadierFixture.TestCoordsArg())
                                        .then(RequiredArgumentBuilder.<TestSource, String>argument("slot", StringArgumentType.word())
                                                .then(RequiredArgumentBuilder.<TestSource, TestBrigadierFixture.TestResRef>argument("modifier", new TestBrigadierFixture.TestResourceArg())
                                                        .executes(c -> 1)))))
                        .then(LiteralArgumentBuilder.<TestSource>literal("entity")
                                .then(RequiredArgumentBuilder.<TestSource, TestBrigadierFixture.TestSelector>argument("targets", new TestBrigadierFixture.TestEntityArg())
                                        .then(RequiredArgumentBuilder.<TestSource, String>argument("slot", StringArgumentType.word())
                                                .then(RequiredArgumentBuilder.<TestSource, TestBrigadierFixture.TestResRef>argument("modifier", new TestBrigadierFixture.TestResourceArg())
                                                        .executes(c -> 1))))))
                .then(LiteralArgumentBuilder.<TestSource>literal("replace")
                        .then(LiteralArgumentBuilder.<TestSource>literal("block")
                                .then(RequiredArgumentBuilder.<TestSource, TestBrigadierFixture.TestCoords>argument("pos", new TestBrigadierFixture.TestCoordsArg())
                                        .then(RequiredArgumentBuilder.<TestSource, String>argument("slot", StringArgumentType.word())
                                                .then(LiteralArgumentBuilder.<TestSource>literal("with")
                                                        .then(RequiredArgumentBuilder.<TestSource, BlockMatcher>argument("item", new TestBrigadierFixture.TestBlockArg())
                                                                .executes(c -> 1))))))
                        .then(LiteralArgumentBuilder.<TestSource>literal("entity")
                                .then(RequiredArgumentBuilder.<TestSource, TestBrigadierFixture.TestSelector>argument("targets", new TestBrigadierFixture.TestEntityArg())
                                        .then(RequiredArgumentBuilder.<TestSource, String>argument("slot", StringArgumentType.word())
                                                .then(LiteralArgumentBuilder.<TestSource>literal("with")
                                                        .then(RequiredArgumentBuilder.<TestSource, BlockMatcher>argument("item", new TestBrigadierFixture.TestBlockArg())
                                                                .executes(c -> 1))))))));

        Set<ScoreSlot> promoted = Set.of(ScoreSlot.dummyNamed("#x", "s"));

        // 1. item modify block -> flushes scores, reads storage/entities, uses RNG, writes blocks & world globals
        EffectSummary modBlk = derivePlain(disp, "item modify block 0 64 0 container.0 demo:loot_mod");
        assertTrue(modBlk.requiresScoreFlush(promoted), "item modify block MUST require score flush");
        assertTrue(modBlk.usesRng(), "item modify block MUST report usesRng=true");
        assertTrue(modBlk.writesBlocks(), "item modify block MUST report writesBlocks=true");
        assertTrue(modBlk.writesWorldGlobals(), "item modify block MUST report writesWorldGlobals=true");
        assertEquals(StorageEffect.READ_ALL, modBlk.storage());
        assertEquals(EntityEffect.READ_ALL, modBlk.entities());

        // 2. item modify entity (non-player armor_stand) -> flushes scores, reads storage/entities, writes EQUIPMENT, uses RNG
        EffectSummary modEnt = derivePlain(disp, "item modify entity @e[type=armor_stand] weapon.mainhand demo:loot_mod");
        assertTrue(modEnt.requiresScoreFlush(promoted), "item modify entity MUST require score flush");
        assertTrue(modEnt.usesRng(), "item modify entity MUST report usesRng=true");
        assertTrue(modEnt.writesWorldGlobals(), "item modify entity MUST report writesWorldGlobals=true");
        assertEquals(StorageEffect.READ_ALL, modEnt.storage());
        assertNotEquals(0L, modEnt.entities().writeFieldMask() & EntityFieldId.EQUIPMENT.bitMask());
        assertEquals(-1L, modEnt.entities().readFieldMask(), "item modify entity must conservatively read entity fields");

        // 3. item replace ... with ... (strict replace) remains precise (no score flush, no RNG)
        EffectSummary repBlk = derivePlain(disp, "item replace block 0 64 0 container.0 with minecraft:stone");
        assertFalse(repBlk.requiresScoreFlush(promoted));
        assertFalse(repBlk.usesRng());
        assertTrue(repBlk.writesBlocks());

        EffectSummary repEnt = derivePlain(disp, "item replace entity @e[type=armor_stand] weapon.mainhand with minecraft:stone");
        assertFalse(repEnt.requiresScoreFlush(promoted));
        assertFalse(repEnt.usesRng());
    }

    // =========================================================================
    // A-P1-03: execute store result score/entity eager target capture fail-closed
    // =========================================================================

    @Test
    void executeStoreSelectedScoreAndNonSelfEntityCaptureTargetsEagerlyWhileMultiHolderFailsClosed() throws CommandSyntaxException {
        // Multi-entity Selected score holder -> must still fail closed cleanly to VANILLA_ACTION
        String selScoreCmd = "execute store result score @e[tag=tracked] output run tag @e[tag=tracked] remove tracked";
        Region r1 = lifter.liftPlainCommand(fx.parsePlain(selScoreCmd), null, selScoreCmd, 1, fx.unpacker, LiftOptions.DEFAULT);
        assertEquals(FrontendOps.VANILLA_ACTION, assertInstanceOf(IrOp.Intrinsic.class, r1.ops().get(0)).desc(),
                "execute store score <multi-entity selector> MUST fail closed to VANILLA_ACTION");

        // Filtered @s[tag=tracked] score target -> eagerly guards ENTITY_COUNT(@s[tag=tracked]) BEFORE child runs, then stores to SELF!
        String selfFilteredScore = "execute store result score @s[tag=tracked] output run tag @s remove tracked";
        Region rSelfScore = lifter.liftPlainCommand(fx.parsePlain(selfFilteredScore), null, selfFilteredScore, 1, fx.unpacker, LiftOptions.DEFAULT);
        IrOp.If selfScoreGuard = assertInstanceOf(IrOp.If.class, rSelfScore.ops().get(0));
        Expr.Query selfCnt = assertInstanceOf(Expr.Query.class, selfScoreGuard.cond());
        assertEquals(OpRegistry.ENTITY_COUNT, selfCnt.desc());
        IrOp.CaptureResult selfCr = assertInstanceOf(IrOp.CaptureResult.class, selfScoreGuard.thenBody().ops().get(0));
        assertEquals(ScoreHolder.SELF, assertInstanceOf(StateLoc.Score.class, selfCr.sink()).slot().holder());

        // Single-entity non-@s selector & @s[tag=...] entity target -> eagerly RESOLVE_ENTITY into EntityLocal BEFORE child runs!
        for (String selEntCmd : List.of(
                "execute store result entity @e[tag=tracked,limit=1] Health float 1 run tag @e[tag=tracked] remove tracked",
                "execute store result entity @s[tag=tracked] Health float 1 run tag @s remove tracked"
        )) {
            Region rEnt = lifter.liftPlainCommand(fx.parsePlain(selEntCmd), null, selEntCmd, 2, fx.unpacker, LiftOptions.DEFAULT);
            assertEquals(2, rEnt.ops().size(), "Expected [RESOLVE_ENTITY, If(NOT_NULL, CaptureResult)] for: " + selEntCmd);
            IrOp.Intrinsic resolve = assertInstanceOf(IrOp.Intrinsic.class, rEnt.ops().get(0));
            assertEquals(OpRegistry.RESOLVE_ENTITY, resolve.desc());
            assertTrue(resolve.dstLocal() >= 0);
            IrOp.If notNullGuard = assertInstanceOf(IrOp.If.class, rEnt.ops().get(1));
            assertEquals(Expr.UnaryOp.NOT_NULL, assertInstanceOf(Expr.Unary.class, notNullGuard.cond()).op());
            IrOp.CaptureResult entCr = assertInstanceOf(IrOp.CaptureResult.class, notNullGuard.thenBody().ops().get(0));
            StateLoc.EntityField ef = assertInstanceOf(StateLoc.EntityField.class, entCr.sink());
            EntityRef.EntityLocal localRef = assertInstanceOf(EntityRef.EntityLocal.class, ef.entity());
            assertEquals(resolve.dstLocal(), localRef.localIndex());
        }

        // @s and #fake score targets and bare @s entity target remain natively lifted directly!
        for (String nativeCmd : List.of(
                "execute store result score @s output run scoreboard players get #x obj",
                "execute store result score #fake output run scoreboard players get #x obj",
                "execute store result entity @s Health float 1 run scoreboard players get #x obj"
        )) {
            Region rn = lifter.liftPlainCommand(fx.parsePlain(nativeCmd), null, nativeCmd, 4, fx.unpacker, LiftOptions.DEFAULT);
            assertInstanceOf(IrOp.CaptureResult.class, rn.ops().get(0),
                    "Expected native CaptureResult for: " + nativeCmd);
        }
    }

    // =========================================================================
    // A-P1-04: execute positioned <pos> resets CTX_ANCHOR to FEET
    // =========================================================================

    @Test
    void executePositionedCoordsResetsAnchorToFeetAndRestoresOuterAnchorOnExit() throws CommandSyntaxException {
        String cmd = "execute anchored eyes positioned ^ ^ ^ positioned ^ ^ ^ run teleport @s ~ ~ ~";
        Region r = lifter.liftPlainCommand(fx.parsePlain(cmd), null, cmd, 1, fx.unpacker, LiftOptions.DEFAULT);

        // Verify IR contains explicit reset of CTX_ANCHOR to FEET (0)
        List<IrOp.WriteState> anchorWrites = new ArrayList<>();
        IrTraversal.forEachOp(r, op -> {
            if (op instanceof IrOp.WriteState ws && ws.target().equals(StateLoc.CTX_ANCHOR)) {
                anchorWrites.add(ws);
            }
        });
        long feetResets = anchorWrites.stream()
                .filter(ws -> ws.value() instanceof Expr.Const c && c.asInt() == AnchorKind.FEET.flagBit())
                .count();
        assertEquals(2, feetResets, "Each `positioned <pos>` must explicitly reset CTX_ANCHOR to FEET");

        // End-to-end semantic check in VanillaReferenceInterpreter:
        // Entity starts at y=64.0 with eyeHeight=1.62.
        // 1) anchored eyes -> anchor=EYES
        // 2) first positioned ^ ^ ^ -> reads EYES (+1.62 -> y=65.62), then resets anchor=FEET
        // 3) second positioned ^ ^ ^ -> reads FEET (+0.0 -> y=65.62, NOT 67.24!)
        // 4) after exiting anchored eyes + positioned, subsequent command inside outer anchored eyes still sees EYES!
        String outerRestoredCmd = "execute anchored eyes positioned ^ ^ ^ run scoreboard players set #noop obj 1";
        Region rInner = lifter.liftPlainCommand(fx.parsePlain(outerRestoredCmd), null, outerRestoredCmd, 2, fx.unpacker, LiftOptions.DEFAULT);
        // Append a second command AFTER `positioned ^ ^ ^` inside the same function starting with anchor=EYES
        String postCaretCmd = "teleport @s ^ ^ ^";
        Region rPost = lifter.liftPlainCommand(fx.parsePlain(postCaretCmd), null, postCaretCmd, 3, fx.unpacker, LiftOptions.DEFAULT);

        IrFunction fnDoublePos = new IrFunction(ResourceId.of("codex", "double_pos"), FunctionKind.PLAIN, List.of(), r, ConstPool.EMPTY);
        List<IrOp> restoreOps = new ArrayList<>();
        // Execute `positioned ^ ^ ^` starting from EYES anchor, then verify anchor is restored to EYES for `teleport @s ^ ^ ^`!
        String singlePos = "execute positioned ^ ^ ^ run scoreboard players set #noop obj 1";
        restoreOps.addAll(lifter.liftPlainCommand(fx.parsePlain(singlePos), null, singlePos, 1, fx.unpacker, LiftOptions.DEFAULT).ops());
        restoreOps.addAll(rPost.ops());
        IrFunction fnOuterRestore = new IrFunction(ResourceId.of("codex", "outer_restore"), FunctionKind.PLAIN, List.of(),
                new Region(restoreOps), ConstPool.EMPTY);

        IrPack pack = IrPack.builder().dummyObjective("obj")
                .addFunction(fnDoublePos)
                .addFunction(fnOuterRestore)
                .build();
        VanillaReferenceInterpreter interp = new VanillaReferenceInterpreter(pack);

        MockWorld w1 = new MockWorld();
        MockEntity e1 = w1.spawnEntity("minecraft:armor_stand", "s1", 0.0, 64.0, 0.0);
        e1.setEyeHeight(1.62);
        interp.execute(fnDoublePos.id(), w1, e1, 0.0, 64.0, 0.0, 0.0f, 0.0f,
                "minecraft:overworld", AnchorKind.FEET, Map.of(), VanillaReferenceInterpreter.ExecConfig.VANILLA_DEFAULT);
        assertEquals(65.62, e1.y(), 1e-6,
                "anchored eyes + positioned ^ ^ ^ + positioned ^ ^ ^ must apply eyeHeight ONCE (65.62, not 67.24!)");

        // Starting with outer AnchorKind.EYES: after exiting `positioned ^ ^ ^`, outer anchor MUST still be EYES -> y = 65.62!
        MockWorld w2 = new MockWorld();
        MockEntity e2 = w2.spawnEntity("minecraft:armor_stand", "s2", 0.0, 64.0, 0.0);
        e2.setEyeHeight(1.62);
        interp.execute(fnOuterRestore.id(), w2, e2, 0.0, 64.0, 0.0, 0.0f, 0.0f,
                "minecraft:overworld", AnchorKind.EYES, Map.of(), VanillaReferenceInterpreter.ExecConfig.VANILLA_DEFAULT);
        assertEquals(65.62, e2.y(), 1e-6,
                "Outer EYES anchor MUST be restored after exiting `execute positioned ^ ^ ^`");

        // Verify `positioned as` and `positioned over` do NOT reset CTX_ANCHOR!
        for (String preserveCmd : List.of(
                "execute positioned as @s run scoreboard players set #a obj 1",
                "execute positioned over motion_blocking run scoreboard players set #a obj 1"
        )) {
            Region rp = lifter.liftPlainCommand(fx.parsePlain(preserveCmd), null, preserveCmd, 5, fx.unpacker, LiftOptions.DEFAULT);
            boolean writesAnchor = false;
            for (IrOp op : collectAllOps(rp)) {
                if (op instanceof IrOp.WriteState ws && ws.target().equals(StateLoc.CTX_ANCHOR)) {
                    writesAnchor = true;
                }
            }
            assertFalse(writesAnchor, "Should NOT reset CTX_ANCHOR for: " + preserveCmd);
        }
    }

    // =========================================================================
    // A-P1-05 frontend: terminal execute if data storage/entity emits DATA_COUNT
    // =========================================================================

    @Test
    void terminalExecuteIfDataStorageAndEntityEmitExactCountQueries() throws CommandSyntaxException {
        // 1. Terminal `execute if data storage test:data values[]` -> STORAGE_DATA_COUNT
        String termStorage = "execute if data storage test:data values[]";
        Region rSt = lifter.liftPlainCommand(fx.parsePlain(termStorage), null, termStorage, 1, fx.unpacker, LiftOptions.DEFAULT);
        IrOp.If ifSt = assertInstanceOf(IrOp.If.class, rSt.ops().get(0));
        Expr.Query qSt = assertInstanceOf(Expr.Query.class, ifSt.cond());
        assertEquals(OpRegistry.STORAGE_DATA_COUNT, qSt.desc());

        // 2. Terminal `execute if data entity @s Inventory[]` -> ENTITY_DATA_COUNT
        String termEntity = "execute if data entity @s Inventory[]";
        Region rEnt = lifter.liftPlainCommand(fx.parsePlain(termEntity), null, termEntity, 2, fx.unpacker, LiftOptions.DEFAULT);
        IrOp.If ifEnt = assertInstanceOf(IrOp.If.class, rEnt.ops().get(0));
        Expr.Query qEnt = assertInstanceOf(Expr.Query.class, ifEnt.cond());
        assertEquals(OpRegistry.ENTITY_DATA_COUNT, qEnt.desc());

        // 3. Terminal inside `execute store result score #cnt obj if data ...` -> stores exact count 3!
        String storeSt = "execute store result score #scnt obj if data storage test:data values[]";
        String storeEnt = "execute store result score #ecnt obj if data entity @s Inventory[]";
        Region rStoreSt = lifter.liftPlainCommand(fx.parsePlain(storeSt), null, storeSt, 3, fx.unpacker, LiftOptions.DEFAULT);
        Region rStoreEnt = lifter.liftPlainCommand(fx.parsePlain(storeEnt), null, storeEnt, 4, fx.unpacker, LiftOptions.DEFAULT);

        List<IrOp> combined = new ArrayList<>();
        combined.addAll(rStoreSt.ops());
        combined.addAll(rStoreEnt.ops());
        IrFunction fn = new IrFunction(ResourceId.of("codex", "term_data_counts"), FunctionKind.PLAIN, List.of(),
                new Region(combined), ConstPool.EMPTY);
        IrPack pack = IrPack.builder().dummyObjective("obj").addFunction(fn).build();
        MockWorld world = new MockWorld();
        world.getOrCreateStorage(ResourceId.parse("test:data")).put("values", NbtValue.parseSnbt("[1,2,3]"));
        MockEntity self = world.spawnEntity("minecraft:armor_stand", "s", 0, 64, 0);
        self.customData().put("Inventory", NbtValue.parseSnbt("[{id:\"a\"},{id:\"b\"},{id:\"c\"}]"));
        new VanillaReferenceInterpreter(pack).execute(
                fn.id(), world, self, 0, 64, 0, 0, 0, VanillaReferenceInterpreter.ExecConfig.VANILLA_DEFAULT);
        assertEquals(3, world.getScore("#scnt", "obj"));
        assertEquals(3, world.getScore("#ecnt", "obj"));

        // 4. Non-terminal `if data ... run ...` and negated `unless data storage` keep Expr.HasState;
        //    negated `unless data entity` uses tri-state ENTITY_DATA_COUNT == 0 so missing/multi-entity aborts!
        for (String nonCountCmd : List.of(
                "execute if data storage test:data values[] run return 1",
                "execute if data entity @s Inventory[] run return 1",
                "execute unless data storage test:data values[]",
                "execute unless data storage test:data values[] run return 1"
        )) {
            Region rn = lifter.liftPlainCommand(fx.parsePlain(nonCountCmd), null, nonCountCmd, 5, fx.unpacker, LiftOptions.DEFAULT);
            IrOp.If g = assertInstanceOf(IrOp.If.class, rn.ops().get(0));
            Expr unwrapped = (g.cond() instanceof Expr.Unary u && u.op() == Expr.UnaryOp.NOT) ? u.operand() : g.cond();
            assertInstanceOf(Expr.HasState.class, unwrapped,
                    "Non-terminal or storage negated data condition must keep Expr.HasState for: " + nonCountCmd);
        }
        for (String triStateEntityCmd : List.of(
                "execute unless data entity @s Inventory[]",
                "execute unless data entity @s Inventory[] run return 1"
        )) {
            Region rn = lifter.liftPlainCommand(fx.parsePlain(triStateEntityCmd), null, triStateEntityCmd, 5, fx.unpacker, LiftOptions.DEFAULT);
            IrOp.If g = assertInstanceOf(IrOp.If.class, rn.ops().get(0));
            Expr.Binary eq0 = assertInstanceOf(Expr.Binary.class, g.cond());
            assertEquals(Expr.BinaryOp.EQ, eq0.op());
            assertEquals(OpRegistry.ENTITY_DATA_COUNT, assertInstanceOf(Expr.Query.class, eq0.lhs()).desc(),
                    "unless data entity must emit tri-state ENTITY_DATA_COUNT == 0 for: " + triStateEntityCmd);
        }
    }

    // =========================================================================
    // A-P1-06: Sibling literal precedence collision guard in Packrat Tier-4
    // =========================================================================

    @Test
    void siblingLiteralCollisionMarksStructuralWhileNonCollidingLiteralsStayParametric() throws CommandSyntaxException {
        CommandDispatcher<TestSource> disp = new CommandDispatcher<>();
        disp.register(LiteralArgumentBuilder.<TestSource>literal("demo")
                .then(LiteralArgumentBuilder.<TestSource>literal("list")
                        .executes(c -> { c.getSource().log.add("literal:list"); return 1; }))
                .then(RequiredArgumentBuilder.<TestSource, String>argument("word", StringArgumentType.word())
                        .executes(c -> { c.getSource().log.add("arg:" + StringArgumentType.getString(c, "word")); return 1; })));

        disp.register(LiteralArgumentBuilder.<TestSource>literal("demo_greedy")
                .then(LiteralArgumentBuilder.<TestSource>literal("list")
                        .executes(c -> { c.getSource().log.add("greedy_lit:list"); return 1; }))
                .then(RequiredArgumentBuilder.<TestSource, String>argument("msg", StringArgumentType.greedyString())
                        .executes(c -> { c.getSource().log.add("greedy_arg:" + StringArgumentType.getString(c, "msg")); return 1; })));

        BrigadierIncrementalMacroEngine<TestSource> customEngine = BrigadierIncrementalMacroEngine.create(
                disp, ArgumentGrammarRegistry.createDefault(), fx.unpacker, PackratEngineConfig.DEFAULT);

        // a) `demo list` vs `demo <word>` with `demo $(value)`:
        //    Packrat routes 'list' -> literal `list`, 'other' -> `<word>`, AND Phase-1 guard on `<word>`
        //    hoists sibling literal exclusion for `list` so it NEVER misroutes 'list' into `<word>`!
        var demoLine = customEngine.compileLine("demo $(value)");
        List<String> log = new ArrayList<>();
        TestSource src = new TestSource("runner", log);

        var listRes = demoLine.instantiate(src, Map.of("value", new TestStrTag("list")));
        assertTrue(listRes.succeeded());
        listRes.chain().executeAll(src, NOOP_CONSUMER);

        var otherRes = demoLine.instantiate(src, Map.of("value", new TestStrTag("other")));
        assertTrue(otherRes.succeeded());
        otherRes.chain().executeAll(src, NOOP_CONSUMER);

        assertEquals(List.of("literal:list", "arg:other"), log,
                "Packrat engine must route 'list' to literal `list` and 'other' to `<word>`");

        ExtractedSpine<TestSource> wordSpine = TestPackratArgumentBindings.extractSampleSpine(
                customEngine, "demo $(value)", Map.of("value", "other"), compileSource, 0);
        assertNotNull(wordSpine);
        var compiledWordGuard = FusedMacroTestCompiler.compileGuard(
                FusedMacroGuardCompiler.LineSpec.identity(wordSpine.template(), wordSpine.guardPlan()),
                fx.unpacker, customEngine.maxRedirectDepth());
        assertTrue(compiledWordGuard.guard().validateAndExtract(
                src, fx.unpacker.permissionCacheKey(src), new Object[]{new TestStrTag("other")}, new Object[compiledWordGuard.totalHoles()], null));
        assertFalse(compiledWordGuard.guard().validateAndExtract(
                src, fx.unpacker.permissionCacheKey(src), new Object[]{new TestStrTag("list")}, new Object[compiledWordGuard.totalHoles()], null),
                "Phase-1 guard on demo <word> MUST reject colliding sibling literal 'list'!");

        // Same for greedyString colliding with literal `list`
        ExtractedSpine<TestSource> greedySpine = TestPackratArgumentBindings.extractSampleSpine(
                customEngine, "demo_greedy $(value)", Map.of("value", "other msg"), compileSource, 0);
        assertNotNull(greedySpine);
        var compiledGreedyGuard = FusedMacroTestCompiler.compileGuard(
                FusedMacroGuardCompiler.LineSpec.identity(greedySpine.template(), greedySpine.guardPlan()),
                fx.unpacker, customEngine.maxRedirectDepth());
        assertFalse(compiledGreedyGuard.guard().validateAndExtract(
                src, fx.unpacker.permissionCacheKey(src), new Object[]{new TestStrTag("list")}, new Object[compiledGreedyGuard.totalHoles()], null),
                "Phase-1 guard on demo_greedy <msg> MUST reject colliding sibling literal 'list'!");

        // b) Non-colliding sibling literals STILL extract cleanly into Tier-4!
        BrigadierIncrementalMacroEngine<TestSource> fxEngine = BrigadierIncrementalMacroEngine.create(
                fx.dispatcher, TestPackratArgumentBindings.createFixtureRegistry(fx), fx.unpacker);
        assertNotNull(TestPackratArgumentBindings.extractSampleSpine(
                fxEngine, "return $(val)", Map.of("val", "7"), compileSource, 0),
                "return $(val) MUST extract cleanly (IntegerArgumentType rejects literals fail/run)");
        assertNotNull(TestPackratArgumentBindings.extractSampleSpine(
                fxEngine, "execute positioned $(x) $(y) $(z) run say ok",
                Map.of("x", "1", "y", "2", "z", "3"), compileSource, 0),
                "execute positioned $(x) $(y) $(z) MUST extract cleanly");
        assertNotNull(TestPackratArgumentBindings.extractSampleSpine(
                fxEngine, "teleport @s ~ ~ ~ $(yaw) $(pitch)",
                Map.of("yaw", "10", "pitch", "20"), compileSource, 0),
                "teleport @s ~ ~ ~ $(yaw) $(pitch) MUST extract cleanly");
    }

    // =========================================================================
    // A-P1-07: Permission cache key + Packrat Tier-4 canUse(source) isolation
    // =========================================================================

    @Test
    void polymorphicMacroCacheNeverReusesLevel2ChainForLevel0SourceOfSameClass() throws CommandSyntaxException {
        final class PermSource {
            final int permLevel;
            final List<String> log;
            PermSource(int permLevel, List<String> log) {
                this.permLevel = permLevel;
                this.log = log;
            }
        }

        CommandDispatcher<PermSource> disp = new CommandDispatcher<>();
        disp.register(LiteralArgumentBuilder.<PermSource>literal("secret")
                .requires(s -> s.permLevel >= 2)
                .then(RequiredArgumentBuilder.<PermSource, Integer>argument("v", IntegerArgumentType.integer())
                        .executes(c -> { c.getSource().log.add("secret:" + IntegerArgumentType.getInteger(c, "v")); return 1; })));

        // 1. Default McArgUnpacker (permissionCacheKey returns null -> same scope for both instances):
        //    Packrat engine + Tier-4 Phase-1 guard MUST STILL reject level-0 source via node.canUse(source)!
        BrigadierIncrementalMacroEngine<PermSource> defaultEngine = BrigadierIncrementalMacroEngine.create(
                disp, ArgumentGrammarRegistry.createDefault(), fx.unpacker, PackratEngineConfig.DEFAULT);
        var defaultLine = defaultEngine.compileLine("$(cmd) $(v)");
        PermSource level2 = new PermSource(2, new ArrayList<>());
        PermSource level0 = new PermSource(0, new ArrayList<>());

        var opRes = defaultLine.instantiate(level2, Map.of("cmd", new TestStrTag("secret"), "v", new TestNumTag(7)));
        assertTrue(opRes.succeeded());
        opRes.chain().executeAll(level2, (c, s, r) -> {});
        assertEquals(List.of("secret:7"), level2.log);

        var deniedRes = defaultLine.instantiate(level0, Map.of("cmd", new TestStrTag("secret"), "v", new TestNumTag(7)));
        assertFalse(deniedRes.succeeded(),
                "Packrat MUST NEVER reuse level-2 parse/cache for level-0 source of same class!");
        assertTrue(level0.log.isEmpty());

        // 2. McArgUnpacker overriding permissionCacheKey(source) partitions scopes by permission level
        //    so level-0 calling first does NOT poison level-2, AND level-2 is NEVER reused for level-0!
        McArgUnpacker permAwareUnpacker = new McArgUnpacker() {
            @Override public Object permissionCacheKey(Object source) {
                return source instanceof PermSource ps ? Integer.valueOf(ps.permLevel) : null;
            }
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
                disp, ArgumentGrammarRegistry.createDefault(), permAwareUnpacker, PackratEngineConfig.DEFAULT);
        var permLine = permEngine.compileLine("$(cmd) $(v)");
        assertFalse(permLine.instantiate(level0, Map.of("cmd", new TestStrTag("secret"), "v", new TestNumTag(1))).succeeded());
        var opAfterDenied = permLine.instantiate(level2, Map.of("cmd", new TestStrTag("secret"), "v", new TestNumTag(9)));
        assertTrue(opAfterDenied.succeeded(),
                "level-0 negative attempt must NOT poison level-2 when permissionCacheKey distinguishes levels");
        opAfterDenied.chain().executeAll(level2, (c, s, r) -> {});
        assertEquals(List.of("secret:7", "secret:9"), level2.log);
        assertFalse(permLine.instantiate(level0, Map.of("cmd", new TestStrTag("secret"), "v", new TestNumTag(9))).succeeded());

        // 3. Tier-4 Phase-1 guard MUST check canUse(source) on modifier/redirect stage nodes too!
        disp.register(LiteralArgumentBuilder.<PermSource>literal("sudo")
                .requires(s -> s.permLevel >= 2)
                .redirect(disp.getRoot(), CommandContext::getSource));
        disp.register(LiteralArgumentBuilder.<PermSource>literal("ping")
                .then(RequiredArgumentBuilder.<PermSource, Integer>argument("n", IntegerArgumentType.integer())
                        .executes(c -> { c.getSource().log.add("ping:" + IntegerArgumentType.getInteger(c, "n")); return 1; })));
        BrigadierIncrementalMacroEngine<PermSource> sudoEngine = BrigadierIncrementalMacroEngine.create(
                disp, ArgumentGrammarRegistry.createDefault(), fx.unpacker, PackratEngineConfig.DEFAULT);
        ExtractedSpine<PermSource> modSpine = TestPackratArgumentBindings.extractSampleSpine(
                sudoEngine, "sudo ping $(n)", Map.of("n", "3"), level2, 0);
        assertNotNull(modSpine);
        var modGuard = FusedMacroTestCompiler.compileGuard(
                FusedMacroGuardCompiler.LineSpec.identity(modSpine.template(), modSpine.guardPlan()),
                fx.unpacker, sudoEngine.maxRedirectDepth());
        assertTrue(modGuard.guard().validateAndExtract(
                level2, fx.unpacker.permissionCacheKey(level2), new Object[]{new TestNumTag(3)}, new Object[modGuard.totalHoles()], null));
        assertFalse(modGuard.guard().validateAndExtract(
                level0, fx.unpacker.permissionCacheKey(level0), new Object[]{new TestNumTag(3)}, new Object[modGuard.totalHoles()], null),
                "Tier-4 Phase-1 guard MUST reject unauthorized source on modifier stage nodes!");
    }

    // =========================================================================
    // A-P1-08 frontend: execute unless score with ScoreHolder.Selected
    // =========================================================================

    @Test
    void executeUnlessScoreWithSelectedHolderLiftsToTriStateCheckWhileIfScoreSelectedStaysNative() throws CommandSyntaxException {
        // `unless score` with Selected holder on matches -> lifts natively to tri-state SCORE_MATCHES_CHECK == 0!
        String unlessMatches = "execute unless score @p obj matches 5 run return 1";
        Region rm = lifter.liftPlainCommand(fx.parsePlain(unlessMatches), null, unlessMatches, 1, fx.unpacker, LiftOptions.DEFAULT);
        IrOp.If gm = assertInstanceOf(IrOp.If.class, rm.ops().get(0));
        Expr.Binary eq0m = assertInstanceOf(Expr.Binary.class, gm.cond());
        assertEquals(Expr.BinaryOp.EQ, eq0m.op());
        assertEquals(OpRegistry.SCORE_MATCHES_CHECK, assertInstanceOf(Expr.Query.class, eq0m.lhs()).desc());

        // `unless score` with Selected holder on LHS or RHS comparison -> lifts natively to tri-state SCORE_COMPARE_CHECK == 0!
        for (String cmpCmd : List.of(
                "execute unless score @p a = @s b run return 1",
                "execute unless score @s a = @p b run return 1"
        )) {
            Region r = lifter.liftPlainCommand(fx.parsePlain(cmpCmd), null, cmpCmd, 1, fx.unpacker, LiftOptions.DEFAULT);
            IrOp.If gc = assertInstanceOf(IrOp.If.class, r.ops().get(0));
            Expr.Binary eq0 = assertInstanceOf(Expr.Binary.class, gc.cond());
            assertEquals(Expr.BinaryOp.EQ, eq0.op());
            assertEquals(OpRegistry.SCORE_COMPARE_CHECK, assertInstanceOf(Expr.Query.class, eq0.lhs()).desc(),
                    "unless score with Selected holder MUST lift natively to tri-state SCORE_COMPARE_CHECK: " + cmpCmd);
        }

        // `if score @r ...` (random selector) ALSO uses single-resolution tri-state SCORE_MATCHES_CHECK!
        String ifRandom = "execute if score @r obj matches 5 run return 1";
        Region rRand = lifter.liftPlainCommand(fx.parsePlain(ifRandom), null, ifRandom, 2, fx.unpacker, LiftOptions.DEFAULT);
        IrOp.If gRand = assertInstanceOf(IrOp.If.class, rRand.ops().get(0));
        assertEquals(OpRegistry.SCORE_MATCHES_CHECK, assertInstanceOf(Expr.Query.class, gRand.cond()).desc());
        assertTrue(OpRegistry.containsImpureRng(gRand.cond()), "@r score check MUST be marked impure/non-hoistable");

        // `if score @p ...` stays natively lifted with ScoreHolder.Selected!
        String ifSelected = "execute if score @p obj matches 5 run return 1";
        Region rIf = lifter.liftPlainCommand(fx.parsePlain(ifSelected), null, ifSelected, 2, fx.unpacker, LiftOptions.DEFAULT);
        IrOp.If g = assertInstanceOf(IrOp.If.class, rIf.ops().get(0));
        boolean foundSelected = false;
        for (StateLoc loc : collectStateLocs(g.cond())) {
            if (loc instanceof StateLoc.Score sc && sc.slot().holder() instanceof ScoreHolder.Selected) {
                foundSelected = true;
            }
        }
        assertTrue(foundSelected, "if score @p obj matches 5 MUST lift natively with ScoreHolder.Selected");

        // `unless score @s` and `unless score #fake` remain natively lifted!
        for (String nativeUnless : List.of(
                "execute unless score @s obj matches 5 run return 1",
                "execute unless score #fake obj matches 5 run return 1",
                "execute unless score @s a = #fake b run return 1"
        )) {
            Region rn = lifter.liftPlainCommand(fx.parsePlain(nativeUnless), null, nativeUnless, 3, fx.unpacker, LiftOptions.DEFAULT);
            assertInstanceOf(IrOp.If.class, rn.ops().get(0),
                    "unless score with @s/#fake MUST remain natively lifted: " + nativeUnless);
        }
    }

    @Test
    void executeTriStateDataEntityAndPosLoadedGuardSoundness() throws CommandSyntaxException {
        // `unless data entity @p ...` uses tri-state ENTITY_DATA_COUNT == 0 so 0/>1 matches abort cleanly
        String unlessDataEnt = "execute unless data entity @p CustomName run return 1";
        Region rd = lifter.liftPlainCommand(fx.parsePlain(unlessDataEnt), null, unlessDataEnt, 1, fx.unpacker, LiftOptions.DEFAULT);
        IrOp.If gd = assertInstanceOf(IrOp.If.class, rd.ops().get(0));
        Expr.Binary eq0 = assertInstanceOf(Expr.Binary.class, gd.cond());
        assertEquals(Expr.BinaryOp.EQ, eq0.op());
        assertEquals(OpRegistry.ENTITY_DATA_COUNT, assertInstanceOf(Expr.Query.class, eq0.lhs()).desc());

        // `unless block` guards with POS_LOADED_IN_BOUNDS (distinct from CHUNK_LOADED for `if loaded`)
        String unlessBlk = "execute unless block 0 64 0 minecraft:air run return 1";
        Region rb = lifter.liftPlainCommand(fx.parsePlain(unlessBlk), null, unlessBlk, 2, fx.unpacker, LiftOptions.DEFAULT);
        IrOp.If gb = assertInstanceOf(IrOp.If.class, rb.ops().get(0));
        Expr.Binary andLoaded = assertInstanceOf(Expr.Binary.class, gb.cond());
        assertEquals(OpRegistry.POS_LOADED_IN_BOUNDS, assertInstanceOf(Expr.Query.class, andLoaded.lhs()).desc());

        // `if loaded` keeps CHUNK_LOADED (ENTITY_TICKING + areEntitiesLoaded)
        String ifLoaded = "execute if loaded 0 64 0 run return 1";
        Region rl = lifter.liftPlainCommand(fx.parsePlain(ifLoaded), null, ifLoaded, 3, fx.unpacker, LiftOptions.DEFAULT);
        IrOp.If gl = assertInstanceOf(IrOp.If.class, rl.ops().get(0));
        assertEquals(OpRegistry.CHUNK_LOADED, assertInstanceOf(Expr.Query.class, gl.cond()).desc());
    }

    @Test
    void perf_directEntityFieldWriteLiftingForModifyAndMergePreservingTranslationSubpath() throws Exception {
        BrigadierToIrLifter lifter = new BrigadierToIrLifter();

        // Direct whole-field `data modify entity @s NoGravity set value 1b` lifts to WriteState(EntityField) + ENTITY_SYNC
        String modCmd = "data modify entity @s NoGravity set value 1b";
        Region modReg = lifter.liftPlainCommand(fx.parsePlain(modCmd), null, modCmd, 1, fx.unpacker, LiftOptions.DEFAULT);
        List<IrOp> modOps = collectAllOps(modReg);
        assertTrue(modOps.stream().anyMatch(op -> op instanceof IrOp.WriteState ws
                        && ws.target() instanceof StateLoc.EntityField ef
                        && ef.field() == EntityFieldId.NO_GRAVITY),
                "data modify entity @s NoGravity set value 1b must lift directly to StateLoc.EntityField");
        assertTrue(modOps.stream().anyMatch(op -> op instanceof IrOp.Intrinsic intr
                        && intr.desc() == OpRegistry.ENTITY_SYNC),
                "Direct EntityField write must be paired with ENTITY_SYNC for batching/coalescing");

        // `data merge entity @s {NoGravity:1b,Invulnerable:1b,interpolation_duration:3}` splits into direct EntityField writes
        String mergeCmd = "data merge entity @s {NoGravity:1b,Invulnerable:1b,interpolation_duration:3}";
        Region mergeReg = lifter.liftPlainCommand(fx.parsePlain(mergeCmd), null, mergeCmd, 2, fx.unpacker, LiftOptions.DEFAULT);
        List<IrOp> mergeOps = collectAllOps(mergeReg);
        long directFieldWrites = mergeOps.stream()
                .filter(op -> op instanceof IrOp.WriteState ws && ws.target() instanceof StateLoc.EntityField)
                .count();
        assertEquals(3L, directFieldWrites, "All 3 direct fields in data merge entity must lift to WriteState(EntityField)");

        // Partial `transformation.translation` MUST stay on ENTITY_DATA_MODIFY (never silently dropped by whole-transformation codec)
        String transCmd = "data modify entity @s transformation.translation set value [0.5f,1.0f,-0.25f]";
        Region transReg = lifter.liftPlainCommand(fx.parsePlain(transCmd), null, transCmd, 3, fx.unpacker, LiftOptions.DEFAULT);
        List<IrOp> transOps = collectAllOps(transReg);
        assertTrue(transOps.stream().anyMatch(op -> op instanceof IrOp.Intrinsic intr
                        && intr.desc() == OpRegistry.ENTITY_DATA_MODIFY),
                "Partial transformation.translation must remain on ENTITY_DATA_MODIFY to preserve rotation/scale");
    }

    @Test
    void perf_unwrapBrigadierArgumentTypeEmitsTypedIntBinderForWrappedArguments() {
        com.mojang.brigadier.arguments.IntegerArgumentType wrappedDelegate =
                com.mojang.brigadier.arguments.IntegerArgumentType.integer(0, 100);
        com.mojang.brigadier.arguments.ArgumentType<Integer> wrapperType = reader -> wrappedDelegate.parse(reader);

        CommandDispatcher<TestSource> disp = new CommandDispatcher<>();
        disp.register(LiteralArgumentBuilder.<TestSource>literal("addscore")
                .then(RequiredArgumentBuilder.<TestSource, Integer>argument("amount", wrapperType)
                        .executes(c -> c.getArgument("amount", Integer.class))));

        McArgUnpacker unwrappingUnpacker = (McArgUnpacker) java.lang.reflect.Proxy.newProxyInstance(
                McArgUnpacker.class.getClassLoader(),
                new Class<?>[]{McArgUnpacker.class},
                (proxy, method, args) -> {
                    if ("classifyArgumentType".equals(method.getName()) && args != null && args[0] == wrapperType) {
                        return ArgSpanKind.SCALAR_SINGLE_WORD;
                    }
                    if ("unwrapBrigadierArgumentType".equals(method.getName()) && args != null && args[0] == wrapperType) {
                        return wrappedDelegate;
                    }
                    return method.invoke(fx.unpacker, args);
                });

        BrigadierIncrementalMacroEngine<TestSource> unwrapEngine = BrigadierIncrementalMacroEngine.create(
                disp, ArgumentGrammarRegistry.createDefault(), unwrappingUnpacker, PackratEngineConfig.DEFAULT);
        ExtractedSpine<TestSource> spine = TestPackratArgumentBindings.extractSampleSpine(
                unwrapEngine, "addscore $(v)", Map.of("v", "42"), compileSource, 0);
        assertNotNull(spine);
        var holes = spine.guardPlan().holes();
        assertEquals(1, holes.size());
        assertEquals(com.mcfjit.frontend.packrat.fusion.SpineHoleSpec.HoleKind.INT, holes.get(0).kind());
        assertEquals(0L, holes.get(0).minIntOrLong());
        assertEquals(100L, holes.get(0).maxIntOrLong());
    }

    // ---- Helpers ----

    private EffectSummary derivePlain(CommandDispatcher<TestSource> disp, String cmd) {
        var parsed = disp.parse(cmd, compileSource);
        ContextChain<TestSource> chain = ContextChain.tryFlatten(parsed.getContext().build(cmd)).orElseThrow();
        List<CommandContext<TestSource>> stages = new ArrayList<>();
        for (ContextChain<TestSource> cur = chain; cur != null; cur = cur.nextStage()) {
            stages.add(cur.getTopContext());
        }
        return OperandEffectDeriver.deriveForPlain(stages, cmd, fx.unpacker, false).summary();
    }

    private static List<IrOp> collectAllOps(Region r) {
        List<IrOp> out = new ArrayList<>();
        IrTraversal.forEachOp(r, out::add);
        return out;
    }

    private static List<StateLoc> collectStateLocs(Expr e) {
        List<StateLoc> out = new ArrayList<>();
        IrTraversal.forEachStateLocInExpr(e, out::add);
        return out;
    }
}
