package com.mcfjit.ir;

import com.mcfjit.ir.analysis.*;
import com.mcfjit.ir.interp.MockEntity;
import com.mcfjit.ir.interp.MockWorld;
import com.mcfjit.ir.interp.VanillaReferenceInterpreter;
import com.mcfjit.ir.lower.BasicBlock;
import com.mcfjit.ir.lower.LoweredFunction;
import com.mcfjit.ir.lower.LoweredInst;
import com.mcfjit.ir.lower.SemanticToCfgLowerer;
import com.mcfjit.ir.lower.opt.CfgDsePass;
import com.mcfjit.ir.lower.opt.CfgSsaOptimizer;
import com.mcfjit.ir.model.*;
import com.mcfjit.ir.parser.McFunctionParser;
import com.mcfjit.ir.parser.PredicateLowerer;
import com.mcfjit.ir.pass.*;
import com.mcfjit.ir.verify.IrVerifier;
import org.junit.jupiter.api.Test;

import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Focused regression tests for Wave 3 IR &amp; Compiler Pass P1 fixes:
 * P1-03, P1-04, P1-05, P1-06, P1-07 (IR half), P1-08, P1-09, P1-10,
 * P1-11, P1-12, P1-13, P1-14, P1-15, P1-16, and P1-35 (IR/Interpreter/Lowerer half).
 */
final class Wave3IrP1RegressionTest {

    // ---- P1-03: POS_LOADED_IN_BOUNDS for can_see_sky & unless block/biome ----

    @Test
    void p1_03_unlessBlockBiomeAndCanSeeSkyUsePosLoadedInBounds() {
        IrPack pack = new McFunctionParser.PackSourceBuilder()
                .function("test:checks", """
                        execute unless block 0 500 0 minecraft:stone run scoreboard players set #a obj 1
                        execute unless biome 0 500 0 minecraft:plains run scoreboard players set #b obj 1
                        """)
                .build();
        IrFunction fn = pack.function(ResourceId.parse("test:checks"));
        IrOp.If blkIf = assertInstanceOf(IrOp.If.class, fn.body().ops().get(0));
        IrOp.If bioIf = assertInstanceOf(IrOp.If.class, fn.body().ops().get(1));
        assertTrue(exprContainsQuery(blkIf.cond(), OpRegistry.POS_LOADED_IN_BOUNDS));
        assertFalse(exprContainsQuery(blkIf.cond(), OpRegistry.CHUNK_LOADED));
        assertTrue(exprContainsQuery(bioIf.cond(), OpRegistry.POS_LOADED_IN_BOUNDS));
        assertFalse(exprContainsQuery(bioIf.cond(), OpRegistry.CHUNK_LOADED));

        var skyRes = PredicateLowerer.lowerInline(
                "{\"condition\":\"minecraft:location_check\",\"predicate\":{\"can_see_sky\":true}}",
                null, Map.of(), PredicateSpecs.ContextMode.COMMAND);
        assertFalse(exprContainsQuery(skyRes.expr(), OpRegistry.POS_LOADED_IN_BOUNDS));
        assertFalse(exprContainsQuery(skyRes.expr(), OpRegistry.CHUNK_LOADED));
        assertTrue(exprContainsQuery(skyRes.expr(), OpRegistry.PRED_CAN_SEE_SKY));
    }

    // ---- P1-04: PredicateLowerer LOOT_CONTEXT preserves ORIGIN dependency ----

    @Test
    void p1_04_predicateLowererLootContextPreservesOriginDependency() {
        List<String> preds = List.of(
                "{\"condition\":\"minecraft:location_check\"}",
                "{\"condition\":\"minecraft:location_check\",\"predicate\":{}}",
                "{\"condition\":\"minecraft:location_check\",\"predicate\":{\"position\":{}}}",
                "{\"condition\":\"minecraft:location_check\",\"predicate\":{\"dimension\":\"minecraft:overworld\"}}",
                "{\"condition\":\"minecraft:entity_properties\",\"entity\":\"this\",\"predicate\":{\"distance\":{}}}"
        );
        for (String p : preds) {
            var res = PredicateLowerer.lowerInline(p, null, Map.of(), PredicateSpecs.ContextMode.LOOT_CONTEXT);
            assertTrue(res.fullyNative());
            assertTrue(res.usesOrigin());
            assertTrue(exprReferencesOriginCtx(res.expr()),
                    "LOOT_CONTEXT lowering MUST reference CTX_X/Y/Z for: " + p + " (got " + res.expr() + ")");
        }
    }

    // ---- P1-05: SelectorPlan @r[type=!...] & repeated type=/name= ----

    @Test
    void p1_05_selectorPlanRandomNegatedTypeAndRepeatedFilters() {
        SelectorPlan plainR = SelectorPlan.parse("@r");
        assertEquals(SelectorPlan.typeBit("minecraft:player"), plainR.entityTypeMask());

        SelectorPlan negPlayerR = SelectorPlan.parse("@r[type=!player]");
        assertEquals(-1L, negPlayerR.entityTypeMask(),
                "@r[type=!player] selects non-player entities and MUST NOT return player-only type mask!");

        SelectorPlan negZombieR = SelectorPlan.parse("@r[type=!zombie]");
        assertEquals(-1L, negZombieR.entityTypeMask(),
                "@r[type=!zombie] unlocks non-player entities and MUST NOT return player-only type mask!");

        SelectorPlan multiNegType = SelectorPlan.parse("@e[type=!player,type=!armor_stand]");
        assertTrue(multiNegType.hasOpaqueFilter(),
                "Repeated negated type= filters must set FILTER_OPAQUE so second exclusion is never dropped!");
        assertTrue(multiNegType.entityTypeNegated());

        SelectorPlan posAndNegType = SelectorPlan.parse("@e[type=zombie,type=!skeleton]");
        assertTrue(posAndNegType.hasOpaqueFilter());
        assertEquals(SelectorPlan.typeBit("minecraft:zombie"), posAndNegType.entityTypeMask());

        SelectorPlan multiNegName = SelectorPlan.parse("@e[name=!Alice,name=!Bob]");
        assertTrue(multiNegName.hasOpaqueFilter(),
                "Repeated negated name= filters must set FILTER_OPAQUE!");
    }

    // ---- P1-06: McFunctionParser.liftPredicateJson fails closed on unsupported fields & dynamic random_chance ----

    @Test
    void p1_06_liftPredicateJsonFailsClosedToConservativeOpaqueEffect() {
        IrPack pack = new McFunctionParser.PackSourceBuilder()
                .predicateJson("demo:ent_with_loc", """
                        {
                          "condition": "minecraft:entity_properties",
                          "entity": "this",
                          "predicate": {
                            "type": "minecraft:player",
                            "location": {"block": {"blocks": "minecraft:stone"}}
                          }
                        }
                        """)
                .predicateJson("demo:ent_attacker", """
                        {
                          "condition": "minecraft:entity_properties",
                          "entity": "attacker",
                          "predicate": {"type": "minecraft:zombie"}
                        }
                        """)
                .predicateJson("demo:dyn_rng", """
                        {
                          "condition": "minecraft:random_chance",
                          "chance": {"type": "minecraft:score", "target": "this", "score": "luck"}
                        }
                        """)
                .predicateJson("demo:simple_ent", """
                        {
                          "condition": "minecraft:entity_properties",
                          "entity": "this",
                          "predicate": {"type": "minecraft:zombie", "flags": {"is_sneaking": true}}
                        }
                        """)
                .build();

        assertInstanceOf(PredExpr.OpaquePredicate.class, pack.predicate(ResourceId.parse("demo:ent_with_loc")));
        assertInstanceOf(PredExpr.OpaquePredicate.class, pack.predicate(ResourceId.parse("demo:ent_attacker")));
        assertInstanceOf(PredExpr.OpaquePredicate.class, pack.predicate(ResourceId.parse("demo:dyn_rng")));
        assertInstanceOf(PredExpr.EntityProps.class, pack.predicate(ResourceId.parse("demo:simple_ent")));

        EffectSummary eff = OpRegistry.PREDICATE_EVAL.computeEffect(
                List.of(Expr.Const.ofObj(ResourceId.parse("demo:ent_with_loc"))), pack);
        assertTrue(eff.opaqueWorldBarrier());
        assertTrue(eff.readsBlocks());
        assertTrue((eff.ctxReadMask() & StateLoc.CTX_POS_MASK) != 0);
        assertTrue((eff.ctxReadMask() & StateLoc.CTX_DIM_MASK) != 0);
        assertTrue(eff.scores().readsAnyScore());
    }

    // ---- P1-07 (IR): McFunctionParser effect soundness & invalidatesBlockCache ----

    @Test
    void p1_07_mcFunctionParserEffectSoundnessAndBlockCacheInvalidation() {
        IrPack pack = new McFunctionParser.PackSourceBuilder()
                .function("test:cmds", """
                        summon minecraft:spider ~ ~ ~
                        damage @e[type=zombie,limit=1] 4.0
                        execute as @e[type=zombie] run effect give @s minecraft:speed 10 1
                        attribute @s minecraft:max_health base set 10.0
                        ride @e[type=zombie,limit=1] dismount
                        bossbar set demo:hp name {"nbt":"Msg","block":"0 0 0"}
                        team join red @e[predicate=demo:p]
                        """)
                .build();
        List<IrOp> ops = pack.function(ResourceId.parse("test:cmds")).body().ops();
        EffectAnalyzer ea = new EffectAnalyzer(pack);

        // summon spider (no NBT) -> SPAWN (-1L), usesRng, readsBlocks
        EffectSummary spiderEff = ea.analyzeOp(ops.get(0));
        assertEquals(-1L, spiderEff.entities().writeTypeMask());
        assertTrue(spiderEff.usesRng());
        assertTrue(spiderEff.readsBlocks());

        // damage -> invalidatesBlockCache = true (arg 1 of ANNOTATED_OPAQUE_CMD)
        IrOp.Intrinsic dmgIntr = assertInstanceOf(IrOp.Intrinsic.class, ops.get(1));
        assertEquals(OpRegistry.ANNOTATED_OPAQUE_CMD, dmgIntr.desc());
        assertTrue(((Expr.Const) dmgIntr.args().get(1)).asBool(), "damage must set invalidatesBlockCache=true");

        // effect give on non-player zombie -> writes ATTRIBUTES/HEALTH/ABSORPTION/GLOWING/ACTIVE_EFFECTS
        IrOp.ForEachEntity effLoop = assertInstanceOf(IrOp.ForEachEntity.class, ops.get(2));
        EffectSummary effGiveSummary = ea.analyzeRegion(effLoop.body());
        assertTrue((effGiveSummary.entities().writeFieldMask() & EntityFieldId.ATTRIBUTES.bitMask()) != 0);
        assertTrue((effGiveSummary.entities().writeFieldMask() & EntityFieldId.HEALTH.bitMask()) != 0);
        assertTrue((effGiveSummary.entities().writeFieldMask() & EntityFieldId.GLOWING.bitMask()) != 0);

        // attribute base set -> writes ATTRIBUTES | HEALTH | ABSORPTION
        EffectSummary attrEff = ea.analyzeOp(ops.get(3));
        assertTrue((attrEff.entities().writeFieldMask() & EntityFieldId.HEALTH.bitMask()) != 0);
        assertTrue((attrEff.entities().writeFieldMask() & EntityFieldId.ABSORPTION.bitMask()) != 0);

        // ride dismount -> writes PASSENGERS | ALL_POS_MASK | ALL_ROT_MASK | ALL_MOTION_MASK | ON_GROUND
        EffectSummary rideEff = ea.analyzeOp(ops.get(4));
        assertEquals(EntityFieldId.ALL_POS_MASK, rideEff.entities().writeFieldMask() & EntityFieldId.ALL_POS_MASK);
        assertTrue((rideEff.entities().writeFieldMask() & EntityFieldId.ON_GROUND.bitMask()) != 0);

        // bossbar set name -> readsBlocks = true
        EffectSummary barEff = ea.analyzeOp(ops.get(5));
        assertTrue(barEff.readsBlocks());

        // team join with predicate selector -> readsBlocks & usesRng
        EffectSummary teamEff = ea.analyzeOp(ops.get(6));
        assertTrue(teamEff.readsBlocks());
        assertTrue(teamEff.usesRng());
    }

    // ---- P1-08: OpRegistry underspecified entries ----

    @Test
    void p1_08_opRegistrySoundEffects() {
        EffectSummary rngEff = OpRegistry.PRED_RANDOM_CHANCE.computeEffect(List.of(Expr.Const.ofFloat(0.5f)), null);
        assertTrue((rngEff.ctxReadMask() & StateLoc.CTX_DIM_MASK) != 0, "PRED_RANDOM_CHANCE must read CTX_DIM");
        assertTrue(rngEff.usesRng());

        EffectSummary swEff = OpRegistry.STOPWATCH_CHECK.computeEffect(
                List.of(Expr.Const.ofObj(ResourceId.parse("demo:sw")), Expr.Const.ofObj(new DoubleRange(0.0, 5.0))), null);
        assertNotEquals(EffectSummary.PURE, swEff, "STOPWATCH_CHECK must NOT be PURE");
        assertTrue(swEff.readsWorldGlobals());
        assertTrue(swEff.usesRng());
        assertTrue((swEff.ctxReadMask() & StateLoc.CTX_DIM_MASK) != 0);

        assertEquals(OpDesc.OpCategory.QUERY, OpRegistry.ANCHOR_EYE_OFFSET.category(),
                "ANCHOR_EYE_OFFSET must NOT be PURE_FUNC");
        EffectSummary eyeEff = OpRegistry.ANCHOR_EYE_OFFSET.computeEffect(List.of(Expr.Const.ofInt(1)), null);
        assertNotEquals(EntityEffect.NONE, eyeEff.entities());
        EffectSummary scaleWrite = new EffectSummary(StateLoc.CTX_EXECUTOR_MASK, 0, ScoreEffect.NONE, StorageEffect.NONE,
                EntityEffect.writeFields(-1L, EntityFieldId.ATTRIBUTES.bitMask(), false),
                false, false, false, false);
        assertTrue(eyeEff.conflictsWith(scaleWrite),
                "ANCHOR_EYE_OFFSET MUST conflict with attribute @s scale mutation so it is never hoisted across it!");

        EffectSummary lvlNonSelf = OpRegistry.ENTITY_LEVEL.computeEffect(
                List.of(new Expr.Load(new StateLoc.Local(7, ValueType.ENTITY), ValueType.ENTITY)), null);
        assertTrue(lvlNonSelf.entities().touchesNonSelfEntities(),
                "ENTITY_LEVEL on non-@s entity local must set touchesNonSelfEntities=true");
        EffectSummary lvlSelf = OpRegistry.ENTITY_LEVEL.computeEffect(
                List.of(new Expr.Load(StateLoc.CTX_EXECUTOR, ValueType.ENTITY)), null);
        assertFalse(lvlSelf.entities().touchesNonSelfEntities(),
                "ENTITY_LEVEL(CTX_EXECUTOR) remains self-only");
    }

    // ---- P1-09: CompiledPath.resolveToStatic strict path validation ----

    @Test
    void p1_09_compiledPathResolveToStaticRejectsMalformedMacroExpansions() {
        CompiledPath tpl = CompiledPath.tryParseTemplate("root.$(seg)");
        assertNotNull(tpl);
        List<String> params = List.of("seg");

        // Valid multi-segment fallback paths must still succeed (`root.a.b[0].c` -> 5 segments)
        CompiledPath ok1 = tpl.resolveToStatic(new Object[]{"a.b[0].c"}, params, String::valueOf);
        assertNotNull(ok1);
        assertEquals(5, ok1.segments().size());

        CompiledPath ok2 = tpl.resolveToStatic(new Object[]{"\"a.b\"[0]"}, params, String::valueOf);
        assertNotNull(ok2);
        assertEquals(3, ok2.segments().size());

        // Malformed paths Vanilla rejects MUST return null (triggering Vanilla error handling)
        List<String> badSegs = List.of(
                "\"unclosed",
                "\"closed\"junk",
                "a..b",
                ".leading",
                "trailing.",
                "a]b",
                "a}b",
                "a.[0]",
                "a[0]junk",
                "a{x:1}junk",
                "a b",
                "a[notanint]"
        );
        for (String bad : badSegs) {
            assertNull(tpl.resolveToStatic(new Object[]{bad}, params, String::valueOf),
                    "resolveToStatic MUST reject malformed expanded path root." + bad);
        }
    }

    // ---- P1-10: Depth cap (512), [L;]/[B;] preservation, truncated JSON/SNBT rejection ----

    @Test
    void p1_10_snbtAndJsonDepthCapLongArraysAndTruncatedInputRejection() {
        // 1. Nesting depth > 512 throws IllegalArgumentException (NOT StackOverflowError!)
        String deepArr = "[".repeat(600) + "]".repeat(600);
        String deepObj = "{\"a\":".repeat(600) + "1" + "}".repeat(600);
        assertThrows(IllegalArgumentException.class, () -> NbtValue.parseSnbt(deepArr));
        assertThrows(IllegalArgumentException.class, () -> NbtValue.parseSnbt(deepObj));
        assertThrows(IllegalArgumentException.class, () -> JsonSnbtCodec.parseJsonOrSnbt(deepArr));
        assertThrows(IllegalArgumentException.class, () -> JsonSnbtCodec.parseJsonOrSnbt(deepObj));
        // MiniJson depth cap: must NOT throw StackOverflowError; predicateJson catches IllegalArgumentException -> OpaquePredicate
        IrPack deepPack = new McFunctionParser.PackSourceBuilder()
                .predicateJson("test:deep", deepObj).build();
        assertInstanceOf(PredExpr.OpaquePredicate.class, deepPack.predicate(ResourceId.parse("test:deep")));

        // 2. [L; 5000000000L] preserves exact 64-bit long (NO 32-bit truncation!)
        NbtValue longArr = NbtValue.parseSnbt("[L; 5000000000L, -9000000000L]");
        NbtValue.NbtList longList = assertInstanceOf(NbtValue.NbtList.class, longArr);
        assertTrue(longList.isLongArray());
        assertEquals(2, longList.size());
        assertEquals(new NbtValue.NbtLong(5000000000L), longList.get(0));
        assertEquals(5000000000L, longList.get(0).asLong());
        assertEquals(-9000000000L, longList.get(1).asLong());

        // 3. Empty [B;], [L;], [I;] preserve distinct types (NOT NbtIntArray for [B;]/[L;]!)
        NbtValue emptyB = NbtValue.parseSnbt("[B;]");
        NbtValue emptyL = NbtValue.parseSnbt("[L;]");
        NbtValue emptyI = NbtValue.parseSnbt("[I;]");
        assertInstanceOf(NbtValue.NbtList.class, emptyB);
        assertTrue(((NbtValue.NbtList) emptyB).isByteArray());
        assertInstanceOf(NbtValue.NbtList.class, emptyL);
        assertTrue(((NbtValue.NbtList) emptyL).isLongArray());
        assertInstanceOf(NbtValue.NbtIntArray.class, emptyI);
        assertNotEquals(emptyB, emptyL);
        assertNotEquals(emptyB, emptyI);
        assertNotEquals(emptyL, emptyI);

        // 4. Truncated inputs without closing delimiter MUST throw IllegalArgumentException
        for (String truncated : List.of("{\"a\":1,", "[1,", "[I; 1,", "{\"a\":1")) {
            assertThrows(IllegalArgumentException.class, () -> NbtValue.parseSnbt(truncated),
                    "NbtValue.parseSnbt must reject truncated input: " + truncated);
            assertThrows(IllegalArgumentException.class, () -> JsonSnbtCodec.parseJsonOrSnbt(truncated),
                    "JsonSnbtCodec.parseJsonOrSnbt must reject truncated input: " + truncated);
        }
        // MiniJson truncated JSON -> must fail parsing (predicateJson catches -> OpaquePredicate, NOT RandomChance!)
        IrPack truncPack = new McFunctionParser.PackSourceBuilder()
                .predicateJson("test:trunc", "{\"condition\":\"minecraft:random_chance\",\"chance\":0.5,").build();
        assertInstanceOf(PredExpr.OpaquePredicate.class, truncPack.predicate(ResourceId.parse("test:trunc")),
                "MiniJson must reject truncated JSON without closing '}'");
    }

    // ---- P1-11: Layer-2 CFG inlining isolates callee CTX_X mutation via CtxSave/CtxRestore ----

    @Test
    void p1_11_cfgInliningIsolatesCalleeLoopMutatingCtxLocalBeforeContinue() {
        StateLoc.Local savedX = new StateLoc.Local(1, ValueType.DOUBLE);
        StateLoc.Score ctr = new StateLoc.Score(ScoreSlot.dummyNamed("#i", "obj"));
        IrOp.Loop loop = new IrOp.Loop(Region.of(
                new IrOp.If(
                        Expr.eq(new Expr.Load(ctr, ValueType.INT), Expr.Const.ofInt(0)),
                        Region.of(
                                new IrOp.WriteState(ctr, Expr.Const.ofInt(1), true, 2),
                                new IrOp.WriteState(StateLoc.CTX_X, Expr.Const.ofDouble(999.0), false, 3),
                                new IrOp.WriteState(savedX, Expr.Const.ofDouble(999.0), false, 4),
                                new IrOp.LoopControl(IrOp.ControlKind.CONTINUE, false, 5)
                        ),
                        Region.EMPTY, false, 2),
                new IrOp.WriteState(StateLoc.CTX_X, new Expr.Load(savedX, ValueType.DOUBLE), false, 6),
                new IrOp.LoopControl(IrOp.ControlKind.BREAK, false, 7)
        ), 1, true, 2);
        IrFunction callee = new IrFunction(ResourceId.parse("test:callee"), FunctionKind.PLAIN, List.of(),
                Region.of(
                        new IrOp.WriteState(savedX, new Expr.Load(StateLoc.CTX_X, ValueType.DOUBLE), false, 1),
                        loop
                ), ConstPool.EMPTY);
        IrFunction caller = new IrFunction(ResourceId.parse("test:caller"), FunctionKind.PLAIN, List.of(),
                Region.of(
                        new IrOp.Call(new Callee.Direct(callee.id()), List.of(), 0, 1),
                        new IrOp.WriteState(new StateLoc.Score(ScoreSlot.dummyNamed("#out", "obj")),
                                new Expr.Unary(Expr.UnaryOp.TO_INT, new Expr.Load(StateLoc.CTX_X, ValueType.DOUBLE), ValueType.INT),
                                true, 2)
                ), ConstPool.EMPTY);

        IrPack pack = IrPack.builder().addFunction(callee).addFunction(caller).build();
        LoweredFunction lf = new SemanticToCfgLowerer(true, true, true, false, false, true).lower(caller, pack);
        IrVerifier.assertValid(lf);

        // Layer-2 CFG inlining wraps callee CTX_X writes with CtxSave/CtxRestore!
        boolean hasCtxSave = lf.blocks().stream().flatMap(b -> b.instructions().stream())
                .anyMatch(i -> i instanceof LoweredInst.CtxSave cs && (cs.mask() & StateLoc.CTX_POS_MASK) != 0);
        boolean hasCtxRestore = lf.blocks().stream().flatMap(b -> b.instructions().stream())
                .anyMatch(i -> i instanceof LoweredInst.CtxRestore cr && (cr.mask() & StateLoc.CTX_POS_MASK) != 0);
        assertTrue(hasCtxSave && hasCtxRestore, "Layer-2 CFG inlining must wrap callee CTX_X mutations with CtxSave/CtxRestore");

        MockWorld w = new MockWorld();
        w.setScore("#i", "obj", 0);
        new VanillaReferenceInterpreter(pack).execute(caller.id(), w, null, 10.0, 64.0, 0.0, 0, 0,
                VanillaReferenceInterpreter.ExecConfig.VANILLA_DEFAULT);
        assertEquals(10, w.getScore("#out", "obj"));
    }

    // ---- P1-12: RedundantFenceElimPass across CTX_EXECUTOR rebinds & prior dirty masks ----

    @Test
    void p1_12_redundantFenceElimDoesNotEliminateAcrossExecutorRebindOrDropPriorDirtyMask() {
        // Case A: ENTITY_SYNC(@s) followed by rebinding CTX_EXECUTOR to a DIFFERENT local, then ENTITY_SYNC(@s)
        StateLoc.Local locA = new StateLoc.Local(1, ValueType.ENTITY);
        StateLoc.Local locB = new StateLoc.Local(2, ValueType.ENTITY);
        IrFunction fnRebind = new IrFunction(ResourceId.parse("test:rebind"), FunctionKind.PLAIN, List.of(),
                Region.of(
                        new IrOp.WriteState(StateLoc.CTX_EXECUTOR, new Expr.Load(locA, ValueType.ENTITY), false, 1),
                        new IrOp.WriteState(new StateLoc.EntityField(EntityRef.SELF, EntityFieldId.POS_X), Expr.Const.ofDouble(10.0), false, 2),
                        new IrOp.Intrinsic(OpRegistry.ENTITY_SYNC, List.of(Expr.Const.ofObj(EntityRef.SELF)), -1, 3),
                        new IrOp.WriteState(StateLoc.CTX_EXECUTOR, new Expr.Load(locB, ValueType.ENTITY), false, 4),
                        new IrOp.WriteState(new StateLoc.EntityField(EntityRef.SELF, EntityFieldId.POS_X), Expr.Const.ofDouble(20.0), false, 5),
                        new IrOp.Intrinsic(OpRegistry.ENTITY_SYNC, List.of(Expr.Const.ofObj(EntityRef.SELF)), -1, 6)
                ), ConstPool.EMPTY);

        IrPack pRebind = IrPack.builder().addFunction(fnRebind).build();
        LoweredFunction lowRebind = new SemanticToCfgLowerer(false, false, false).lower(fnRebind, pRebind);
        var cfgRebind = com.mcfjit.ir.lower.opt.CfgGraph.build(lowRebind);
        var resRebind = com.mcfjit.ir.lower.opt.CfgFenceElimPass.run(
                lowRebind, pRebind, new EffectAnalyzer(pRebind), cfgRebind,
                com.mcfjit.ir.lower.opt.DominatorTree.computePostDominators(cfgRebind));
        assertEquals(0, resRebind.eliminatedFences(),
                "CfgFenceElimPass MUST NOT eliminate ENTITY_SYNC(@s) across CTX_EXECUTOR rebinding to another local!");

        // Case B: Intervening write to another entity (Local 2) must NOT erase SELF's pending POS_X dirty mask!
        IrFunction fnDirty = new IrFunction(ResourceId.parse("test:dirty"), FunctionKind.PLAIN, List.of(),
                Region.of(
                        new IrOp.WriteState(new StateLoc.EntityField(EntityRef.SELF, EntityFieldId.POS_X), Expr.Const.ofDouble(10.0), false, 1),
                        new IrOp.WriteState(new StateLoc.EntityField(new EntityRef.EntityLocal(2, false), EntityFieldId.HEALTH), Expr.Const.ofDouble(5.0), false, 2),
                        new IrOp.Intrinsic(OpRegistry.ENTITY_SYNC, List.of(Expr.Const.ofObj(EntityRef.SELF)), -1, 3),
                        // Reads SELF's POS_X -> MUST block eliminating the sync on line 3!
                        new IrOp.WriteState(StateLoc.CTX_X, new Expr.Load(new StateLoc.EntityField(EntityRef.SELF, EntityFieldId.POS_X), ValueType.DOUBLE), false, 4),
                        new IrOp.Intrinsic(OpRegistry.ENTITY_SYNC, List.of(Expr.Const.ofObj(EntityRef.SELF)), -1, 5)
                ), ConstPool.EMPTY);

        IrPack pDirty = IrPack.builder().addFunction(fnDirty).build();
        LoweredFunction lowDirty = new SemanticToCfgLowerer(false, false, false).lower(fnDirty, pDirty);
        var cfgDirty = com.mcfjit.ir.lower.opt.CfgGraph.build(lowDirty);
        var resDirty = com.mcfjit.ir.lower.opt.CfgFenceElimPass.run(
                lowDirty, pDirty, new EffectAnalyzer(pDirty), cfgDirty,
                com.mcfjit.ir.lower.opt.DominatorTree.computePostDominators(cfgDirty));
        assertEquals(0, resDirty.eliminatedFences(),
                "CfgFenceElimPass MUST preserve SELF's POS_X dirty mask across writes to other entities!");
    }

    // ---- P1-13: CfgDsePass respects eff.mayReturn() & opaque-returning intrinsics ----

    @Test
    void p1_13_cfgDseDoesNotDeleteScoreWriteBeforeOpaqueReturningIntrinsic() {
        ScoreSlot slot = ScoreSlot.dummyNamed("#x", "obj");
        StateLoc.Score scoreLoc = new StateLoc.Score(slot);
        // Non-barrier VANILLA_ACTION_CMD whose EffectSummary has ScoreEffect.NONE (doesn't declare score read)
        // yet VANILLA_ACTION_CMD can trigger opaque /return at runtime!
        EffectSummary nonBarrierNoScore = new EffectSummary(
                StateLoc.CTX_DIM_MASK, 0, ScoreEffect.NONE, StorageEffect.NONE, EntityEffect.NONE,
                false, false, false, false);
        LoweredFunction lf = new LoweredFunction(
                ResourceId.parse("test:dse_ret"), FunctionKind.PLAIN, List.of(), "dse_ret.mcfunction",
                List.of(), Map.of(), 0, 0, 0, 0, 1,
                List.of(
                        new BasicBlock(0, List.of(
                                new LoweredInst.WriteStateInst(scoreLoc, Expr.Const.ofInt(1), -1, false, 1),
                                new LoweredInst.IntrinsicInst(OpRegistry.VANILLA_ACTION_CMD,
                                        List.of(Expr.Const.ofObj("dummy_payload"), Expr.Const.ofObj(nonBarrierNoScore)),
                                        -1, false, 2),
                                new LoweredInst.WriteStateInst(scoreLoc, Expr.Const.ofInt(2), -1, false, 3),
                                new LoweredInst.Jump(1, 4)
                        )),
                        new BasicBlock(1, List.of(new LoweredInst.ExitInst(5)))
                ), List.of(), false);

        IrPack pack = IrPack.builder().dummyObjective("obj").build();
        EffectAnalyzer ea = new EffectAnalyzer(pack);
        var dseRes = CfgDsePass.run(lf, pack, ea, new ContextLivenessAnalysis(pack, ea));
        long scoreWrites = dseRes.function().blocks().get(0).instructions().stream()
                .filter(i -> i instanceof LoweredInst.WriteStateInst ws && ws.target().equals(scoreLoc))
                .count();
        assertEquals(2, scoreWrites,
                "CfgDsePass MUST NOT delete earlier score write across potentially-returning VANILLA_ACTION_CMD!");
    }

    // ---- P1-14: TailRecToLoopPass preserves live save locals and Case-2 fallthrough Ctx ----

    @Test
    void p1_14_tailRecToLoopPreservesLiveSaveLocalAndCase2FallthroughCtx() {
        // Case A: saved local is ALSO read inside the tail condition before the recursive call -> must NOT drop!
        ResourceId fnAId = ResourceId.parse("test:live_save");
        StateLoc.Local savedX = new StateLoc.Local(1, ValueType.DOUBLE);
        StateLoc.Score ctr = new StateLoc.Score(ScoreSlot.dummyNamed("#n", "obj"));
        IrFunction fnA = new IrFunction(fnAId, FunctionKind.PLAIN, List.of(),
                Region.of(
                        new IrOp.If(
                                new Expr.Binary(Expr.BinaryOp.GT, new Expr.Load(ctr, ValueType.INT), Expr.Const.ofInt(0), ValueType.BOOL),
                                Region.of(
                                        new IrOp.WriteState(savedX, new Expr.Load(StateLoc.CTX_X, ValueType.DOUBLE), false, 1),
                                        new IrOp.WriteState(StateLoc.CTX_X, Expr.add(new Expr.Load(savedX, ValueType.DOUBLE), Expr.Const.ofDouble(1.0), ValueType.DOUBLE), false, 2),
                                        new IrOp.Call(new Callee.Direct(fnAId), List.of(), 0, 3),
                                        new IrOp.WriteState(StateLoc.CTX_X, new Expr.Load(savedX, ValueType.DOUBLE), false, 4)
                                ),
                                Region.EMPTY, true, 1)
                ), ConstPool.EMPTY);
        IrPack packA = IrPack.builder().addFunction(fnA).build();
        IrPack optA = new TailRecToLoopPass().run(packA);
        IrVerifier.assertValid(optA); // Would fail / produce dangling local read if savedX write was dropped!

        // Case B: Case-2 conditional fallthrough (`If(c1) { saveX; CTX_X += 100; If(c2) { return run self }; restoreX }; return floor(CTX_X)`)
        ResourceId fnBId = ResourceId.parse("test:case2_ctx");
        StateLoc.Local savedX2 = new StateLoc.Local(1, ValueType.DOUBLE);
        StateLoc.Score c1 = new StateLoc.Score(ScoreSlot.dummyNamed("#c1", "obj"));
        StateLoc.Score c2 = new StateLoc.Score(ScoreSlot.dummyNamed("#c2", "obj"));
        IrFunction fnB = new IrFunction(fnBId, FunctionKind.PLAIN, List.of(),
                Region.of(
                        new IrOp.If(
                                Expr.eq(new Expr.Load(c1, ValueType.INT), Expr.Const.ofInt(1)),
                                Region.of(
                                        new IrOp.WriteState(savedX2, new Expr.Load(StateLoc.CTX_X, ValueType.DOUBLE), false, 1),
                                        new IrOp.WriteState(StateLoc.CTX_X, Expr.add(new Expr.Load(StateLoc.CTX_X, ValueType.DOUBLE), Expr.Const.ofDouble(100.0), ValueType.DOUBLE), false, 2),
                                        new IrOp.If(
                                                Expr.eq(new Expr.Load(c2, ValueType.INT), Expr.Const.ofInt(1)),
                                                Region.of(new IrOp.Return(null, false, true,
                                                        Region.of(new IrOp.Call(new Callee.Direct(fnBId), List.of(), 0, 3)), 3)),
                                                Region.EMPTY, true, 3),
                                        new IrOp.WriteState(StateLoc.CTX_X, new Expr.Load(savedX2, ValueType.DOUBLE), false, 4)
                                ),
                                Region.EMPTY, true, 1),
                        new IrOp.Return(
                                new Expr.Unary(Expr.UnaryOp.TO_INT, new Expr.Load(StateLoc.CTX_X, ValueType.DOUBLE), ValueType.INT),
                                false, false, 5)
                ), ConstPool.EMPTY);
        IrPack packB = IrPack.builder().addFunction(fnB).build();
        IrPack optB = new TailRecToLoopPass().run(packB);
        IrVerifier.assertValid(optB);

        // Execute with c1=1, c2=0: inner If fails -> MUST fall through with restored CTX_X = 7 (NOT 107)!
        MockWorld wOrig = new MockWorld();
        wOrig.setScore("#c1", "obj", 1);
        wOrig.setScore("#c2", "obj", 0);
        MockWorld wOpt = wOrig.deepCopy();

        var rOrig = new VanillaReferenceInterpreter(packB).execute(fnBId, wOrig, null, 7.0, 64.0, 0.0, 0, 0,
                VanillaReferenceInterpreter.ExecConfig.VANILLA_DEFAULT);
        var rOpt = new VanillaReferenceInterpreter(optB).execute(fnBId, wOpt, null, 7.0, 64.0, 0.0, 0, 0,
                VanillaReferenceInterpreter.ExecConfig.VANILLA_DEFAULT);
        assertEquals(7, rOrig.returnValue());
        assertEquals(rOrig.returnValue(), rOpt.returnValue(),
                "Case-2 fallthrough MUST restore mutated CTX_X before trailing Return!");
    }

    // ---- P1-15: SwitchFormationPass inside CaptureResult + strictQuota across all 6 Layer-1 passes ----

    @Test
    void p1_15_switchFormationSkipsCaptureResultAndStrictQuotaHonoredAcrossAllLayer1Passes() {
        // 1. SwitchFormation inside CaptureResult MUST NOT collapse Ifs (preserves per-arm failure commits)
        ScoreSlot sSlot = ScoreSlot.dummyNamed("#s", "obj");
        ScoreSlot outSlot = ScoreSlot.dummyNamed("#out", "obj");
        StateLoc.Score sLoc = new StateLoc.Score(sSlot);
        IrFunction capFn = new IrFunction(ResourceId.parse("test:cap_sw"), FunctionKind.PLAIN, List.of(),
                Region.of(new IrOp.CaptureResult(StoreMode.SUCCESS, new StateLoc.Score(outSlot), NumericType.INT, 1.0,
                        Region.of(
                                new IrOp.If(Expr.eq(new Expr.Load(sLoc, ValueType.INT), Expr.Const.ofInt(1)),
                                        Region.of(new IrOp.WriteState(new StateLoc.Score(ScoreSlot.dummyNamed("#hit", "obj")), Expr.Const.ofInt(1), true, 1)),
                                        Region.EMPTY, true, 1),
                                new IrOp.If(Expr.eq(new Expr.Load(sLoc, ValueType.INT), Expr.Const.ofInt(2)),
                                        Region.of(new IrOp.WriteState(new StateLoc.Score(ScoreSlot.dummyNamed("#hit", "obj")), Expr.Const.ofInt(2), true, 2)),
                                        Region.EMPTY, true, 2),
                                new IrOp.If(Expr.eq(new Expr.Load(sLoc, ValueType.INT), Expr.Const.ofInt(3)),
                                        Region.of(new IrOp.WriteState(new StateLoc.Score(ScoreSlot.dummyNamed("#hit", "obj")), Expr.Const.ofInt(3), true, 3)),
                                        Region.EMPTY, true, 3)
                        ), 1)), ConstPool.EMPTY);
        IrPack capPack = IrPack.builder().addFunction(capFn).build();
        IrPack capOpt = new SwitchFormationPass().run(capPack);
        assertFalse(containsSwitch(capOpt.function(capFn.id()).body()),
                "SwitchFormationPass MUST NOT form Switch inside CaptureResult!");

        // 2. MC 1.20.3+ BuildContexts.execute: empty Switch default inside plain CaptureResult does NOT commit 0,
        //    whereas inside `return run` (`ReturnRun`) it emits SetLastResult(false, 0) for FallthroughTask!
        IrFunction explicitSw = new IrFunction(ResourceId.parse("test:explicit_sw"), FunctionKind.PLAIN, List.of(),
                Region.of(new IrOp.CaptureResult(StoreMode.SUCCESS, new StateLoc.Score(outSlot), NumericType.INT, 1.0,
                        Region.of(new IrOp.Switch(
                                new Expr.Load(sLoc, ValueType.INT),
                                List.of(new IrOp.SwitchCase(1, Region.of(
                                        new IrOp.WriteState(new StateLoc.Score(ScoreSlot.dummyNamed("#hit", "obj")), Expr.Const.ofInt(1), true, 1)))),
                                Region.EMPTY, 1)), 1)), ConstPool.EMPTY);
        IrPack swPack = IrPack.builder().addFunction(explicitSw).build();
        LoweredFunction swLf = new SemanticToCfgLowerer(false, false, false).lower(explicitSw, swPack);
        long plainStoreCommits = swLf.blocks().stream().flatMap(b -> b.instructions().stream())
                .filter(i -> i instanceof LoweredInst.StoreCommit)
                .count();
        assertEquals(1, plainStoreCommits,
                "Empty Switch default inside plain CaptureResult must NOT emit a spurious StoreCommit (only the matched case commits)!");

        IrFunction retRunSw = new IrFunction(ResourceId.parse("test:ret_run_sw"), FunctionKind.PLAIN, List.of(),
                Region.of(new IrOp.Return(null, false, true,
                        Region.of(new IrOp.Switch(
                                new Expr.Load(sLoc, ValueType.INT),
                                List.of(new IrOp.SwitchCase(1, Region.of(
                                        new IrOp.WriteState(new StateLoc.Score(ScoreSlot.dummyNamed("#hit", "obj")), Expr.Const.ofInt(1), true, 1)))),
                                Region.EMPTY, 1)), 1)), ConstPool.EMPTY);
        LoweredFunction retRunLf = new SemanticToCfgLowerer(false, false, false)
                .lower(retRunSw, IrPack.builder().addFunction(retRunSw).build());
        long failureResets = retRunLf.blocks().stream().flatMap(b -> b.instructions().stream())
                .filter(i -> i instanceof LoweredInst.SetLastResult slr && !slr.success() && slr.result() == 0)
                .count();
        assertTrue(failureResets >= 1, "Empty Switch default inside ReturnRun must emit SetLastResult(false, 0) for FallthroughTask!");

        // 3. strictQuota=true honors strictQuota across ALL 6 Layer-1 passes!
        IrPack strictPack = new McFunctionParser.PackSourceBuilder()
                .functionTag("demo:empty_tag")
                .function("demo:strict_all", """
                        function #demo:empty_tag
                        tp @s[scores={obj=1}] 1 2 3
                        execute if entity @e[tag=a] if score #s obj matches 1 run scoreboard players set #r obj 1
                        execute if score #k obj matches 1 run scoreboard players set #v obj 1
                        execute if score #k obj matches 2 run scoreboard players set #v obj 2
                        execute if score #k obj matches 3 run scoreboard players set #v obj 3
                        execute as @e[tag=b] run scoreboard players set @s obj 1
                        execute as @e[tag=b] run scoreboard players set @s obj 2
                        """)
                .function("demo:strict_rec", """
                        scoreboard players remove #i obj 1
                        execute if score #i obj matches 1.. run function demo:strict_rec
                        """)
                .build();

        IrPassPipeline strictPipe = new IrPassPipeline(IrPassPipeline.Options.allEnabled(), true);
        IrPack strictOpt = strictPipe.run(strictPack);

        IrFunction strictAll = strictOpt.function(ResourceId.parse("demo:strict_all"));
        // TagDevirtualizePass must keep empty tag call under strictQuota
        assertTrue(strictAll.body().ops().stream().anyMatch(op -> op instanceof IrOp.Call c && c.target() instanceof Callee.Tag),
                "TagDevirtualizePass must preserve empty tag call under strictQuota=true");
        // SelectorCanonicalizePass must NOT lift tp @s[scores={obj=1}] into If(countsQuota=false)
        assertTrue(strictAll.body().ops().stream().anyMatch(op -> op instanceof IrOp.Intrinsic i && i.desc() == OpRegistry.ENTITY_TELEPORT),
                "SelectorCanonicalizePass must not lift ENTITY_TELEPORT under strictQuota=true");
        // SwitchFormationPass must NOT form Switch under strictQuota
        assertFalse(containsSwitch(strictAll.body()), "SwitchFormationPass must not run under strictQuota=true");
        // ForEachFusionPass must NOT fuse loops under strictQuota
        long forEachCount = strictAll.body().ops().stream().filter(op -> op instanceof IrOp.ForEachEntity).count();
        assertEquals(2, forEachCount, "ForEachFusionPass must not fuse under strictQuota=true");
        // TailRecToLoopPass must NOT convert recursion under strictQuota
        IrFunction strictRec = strictOpt.function(ResourceId.parse("demo:strict_rec"));
        assertFalse(strictRec.body().ops().stream().anyMatch(op -> op instanceof IrOp.Loop),
                "TailRecToLoopPass must not convert recursion under strictQuota=true");
    }

    // ---- P1-16: Unknown external function tags vs explicitly empty tags ----

    @Test
    void p1_16_unknownExternalTagNeverDeletedOrAnalyzedAsPureWhileEmptyTagIs() {
        ResourceId unknownTag = ResourceId.parse("external:unknown_tag");
        ResourceId emptyTag = ResourceId.parse("demo:known_empty");

        IrFunction callUnknown = new IrFunction(ResourceId.parse("demo:call_unknown"), FunctionKind.PLAIN, List.of(),
                Region.of(new IrOp.Call(new Callee.Tag(unknownTag), List.of(), 0, 1)), ConstPool.EMPTY);
        IrFunction callEmpty = new IrFunction(ResourceId.parse("demo:call_empty"), FunctionKind.PLAIN, List.of(),
                Region.of(new IrOp.Call(new Callee.Tag(emptyTag), List.of(), 0, 1)), ConstPool.EMPTY);

        IrPack pack = IrPack.builder()
                .addFunction(callUnknown)
                .addFunction(callEmpty)
                .addFunctionTag(emptyTag, List.of()) // explicitly empty!
                // unknownTag is intentionally ABSENT from IrPack!
                .build();

        assertFalse(pack.isTagKnown(unknownTag));
        assertTrue(pack.isTagKnown(emptyTag));

        // 1. TagDevirtualizePass preserves unknown external tag, deletes known empty tag (fast mode)
        IrPack devirt = new TagDevirtualizePass().run(pack);
        assertEquals(1, devirt.function(callUnknown.id()).body().ops().size(),
                "TagDevirtualizePass MUST NOT delete call to unknown external tag absent from IrPack!");
        assertEquals(0, devirt.function(callEmpty.id()).body().ops().size(),
                "TagDevirtualizePass should still remove call to explicitly empty tag in non-strict mode");

        // 2. EffectAnalyzer: unknown -> OPAQUE_BARRIER, empty -> PURE
        EffectAnalyzer ea = new EffectAnalyzer(pack);
        assertTrue(ea.functionEffect(callUnknown.id()).opaqueWorldBarrier(),
                "Unknown external tag MUST be analyzed as OPAQUE_BARRIER!");
        assertEquals(EffectSummary.PURE, ea.functionEffect(callEmpty.id()),
                "Explicitly empty tag remains PURE");

        // 3. ContextLivenessAnalysis: unknown -> BIT_ALL, empty -> 0
        ContextLivenessAnalysis cla = new ContextLivenessAnalysis(pack, ea);
        assertEquals(ContextLivenessAnalysis.BIT_ALL, cla.fineLiveInMask(callUnknown.id()),
                "Unknown external tag MUST have liveIn = BIT_ALL!");
        assertEquals(0, cla.fineLiveInMask(callEmpty.id()),
                "Explicitly empty tag has liveIn = 0");

        // 4. CFG-level DSE (powered by CfgInstEffects): must keep CTX_X write before unknown tag, may drop before known empty tag!
        LoweredFunction lfUnk = new LoweredFunction(
                ResourceId.parse("demo:cfg_unk"), FunctionKind.PLAIN, List.of(), "cfg_unk.mcfunction",
                List.of(), Map.of(), 0, 0, 0, 0, 1,
                List.of(
                        new BasicBlock(0, List.of(
                                new LoweredInst.WriteStateInst(StateLoc.CTX_X, Expr.Const.ofDouble(42.0), -1, false, 1),
                                new LoweredInst.CallInst(new Callee.Tag(unknownTag), List.of(), 0, null, null, false, -1, 2),
                                new LoweredInst.Jump(1, 3)
                        )),
                        new BasicBlock(1, List.of(new LoweredInst.ExitInst(4)))
                ), List.of(), false);
        LoweredFunction lfEmp = new LoweredFunction(
                ResourceId.parse("demo:cfg_emp"), FunctionKind.PLAIN, List.of(), "cfg_emp.mcfunction",
                List.of(), Map.of(), 0, 0, 0, 0, 1,
                List.of(
                        new BasicBlock(0, List.of(
                                new LoweredInst.WriteStateInst(StateLoc.CTX_X, Expr.Const.ofDouble(42.0), -1, false, 1),
                                new LoweredInst.CallInst(new Callee.Tag(emptyTag), List.of(), 0, null, null, false, -1, 2),
                                new LoweredInst.Jump(1, 3)
                        )),
                        new BasicBlock(1, List.of(new LoweredInst.ExitInst(4)))
                ), List.of(), false);
        var dseUnk = CfgDsePass.run(lfUnk, pack, ea, cla);
        var dseEmp = CfgDsePass.run(lfEmp, pack, ea, cla);
        assertTrue(dseUnk.function().blocks().get(0).instructions().stream()
                        .anyMatch(i -> i instanceof LoweredInst.WriteStateInst ws && ws.target().equals(StateLoc.CTX_X)),
                "CfgDsePass/CfgInstEffects MUST preserve CTX_X write before unknown external tag call!");
        assertFalse(dseEmp.function().blocks().get(0).instructions().stream()
                        .anyMatch(i -> i instanceof LoweredInst.WriteStateInst ws && ws.target().equals(StateLoc.CTX_X)),
                "CfgDsePass/CfgInstEffects should drop dead CTX_X write before known empty tag call");
    }

    // ---- P1-35: Shared BLOCKS_MATCH contract (>=0 match, -1 mismatch, -2 error) ----

    @Test
    void p1_35_blocksMatchReturnContractMatchesVanillaAcrossAllAirMaskedMismatchAndError() {
        MockWorld world = new MockWorld();
        // 1. Direct MockWorld.checkBlocksRegion contract checks:
        // All-air masked match -> 0 (NOT mismatch!)
        assertEquals(0, world.checkBlocksRegion(0, 64, 0, 1, 64, 1, 10, 64, 10, true));
        // Non-air masked match -> 2
        world.setBlock(0, 64, 0, "minecraft:stone");
        world.setBlock(1, 64, 0, "minecraft:dirt");
        world.setBlock(10, 64, 10, "minecraft:stone");
        world.setBlock(11, 64, 10, "minecraft:dirt");
        assertEquals(2, world.checkBlocksRegion(0, 64, 0, 1, 64, 1, 10, 64, 10, true));
        // Mismatch -> -1
        world.setBlock(11, 64, 10, "minecraft:cobblestone");
        assertEquals(-1, world.checkBlocksRegion(0, 64, 0, 1, 64, 1, 10, 64, 10, true));
        // Volume > 32768 -> -2
        assertEquals(-2, world.checkBlocksRegion(0, 0, 0, 32, 32, 32, 0, 0, 0, false));
        // Unloaded chunk -> -2
        world.setChunkLoaded(100, 100, false);
        assertEquals(-2, world.checkBlocksRegion(100 * 16, 64, 100 * 16, 100 * 16, 64, 100 * 16, 0, 64, 0, false));

        // 2. End-to-end McFunctionParser + VanillaReferenceInterpreter + SemanticToCfgLowerer + CfgSsaOptimizer
        IrPack pack = new McFunctionParser.PackSourceBuilder()
                .function("test:all_air_masked", """
                        execute store success score #if_s obj store result score #if_r obj if blocks 20 64 20 21 64 21 30 64 30 masked
                        execute if blocks 20 64 20 21 64 21 30 64 30 masked run scoreboard players set #if_run obj 1
                        execute store success score #un_s obj store result score #un_r obj unless blocks 20 64 20 21 64 21 30 64 30 masked
                        execute unless blocks 20 64 20 21 64 21 30 64 30 masked run scoreboard players set #un_run obj 1
                        """)
                .function("test:match_2", """
                        execute store success score #if_s obj store result score #if_r obj if blocks 0 64 0 1 64 1 10 64 10 masked
                        execute store success score #un_s obj store result score #un_r obj unless blocks 0 64 0 1 64 1 10 64 10 masked
                        """)
                .function("test:mismatch", """
                        execute store success score #if_s obj store result score #if_r obj if blocks 0 64 0 1 64 1 10 64 10 masked
                        execute store success score #un_s obj store result score #un_r obj unless blocks 0 64 0 1 64 1 10 64 10 masked
                        execute unless blocks 0 64 0 1 64 1 10 64 10 masked run scoreboard players set #un_run obj 1
                        """)
                .function("test:unloaded_err", """
                        execute store success score #if_s obj store result score #if_r obj if blocks 1600 64 1600 1600 64 1600 0 64 0 masked
                        execute store success score #un_s obj store result score #un_r obj unless blocks 1600 64 1600 1600 64 1600 0 64 0 masked
                        execute if blocks 1600 64 1600 1600 64 1600 0 64 0 masked run scoreboard players set #if_run obj 1
                        execute unless blocks 1600 64 1600 1600 64 1600 0 64 0 masked run scoreboard players set #un_run obj 1
                        """)
                .build();

        // Verify all 4 lower & optimize cleanly with IrVerifier!
        SemanticToCfgLowerer lowerer = new SemanticToCfgLowerer(true, true, false);
        for (IrFunction fn : pack.functions().values()) {
            LoweredFunction lf = lowerer.lower(fn, pack);
            IrVerifier.assertValid(lf);
            var opt = CfgSsaOptimizer.optimize(lf, pack);
            IrVerifier.assertValid(opt);
        }

        // Scenario A: All-air masked match -> if blocks SUCCEEDS (success=1, result=0, run=1), unless blocks FAILS (success=0, result=0, run=0)
        MockWorld wAir = new MockWorld();
        new VanillaReferenceInterpreter(pack).execute(ResourceId.parse("test:all_air_masked"), wAir, null, 0, 64, 0, 0, 0,
                VanillaReferenceInterpreter.ExecConfig.VANILLA_DEFAULT);
        assertEquals(1, wAir.getScore("#if_s", "obj"), "All-air masked if blocks MUST succeed!");
        assertEquals(0, wAir.getScore("#if_r", "obj"), "All-air masked if blocks result MUST be 0!");
        assertEquals(1, wAir.getScore("#if_run", "obj"), "All-air masked if blocks run MUST execute!");
        assertEquals(0, wAir.getScore("#un_s", "obj"), "All-air masked unless blocks MUST fail!");
        assertEquals(0, wAir.getScore("#un_r", "obj"));
        assertFalse(wAir.hasScore("#un_run", "obj"), "All-air masked unless blocks run MUST NOT execute!");

        // Scenario B: Non-air match (2 blocks) -> if blocks (1, 2), unless blocks (0, 0)
        MockWorld wMatch = new MockWorld();
        wMatch.setBlock(0, 64, 0, "minecraft:stone");
        wMatch.setBlock(1, 64, 0, "minecraft:dirt");
        wMatch.setBlock(10, 64, 10, "minecraft:stone");
        wMatch.setBlock(11, 64, 10, "minecraft:dirt");
        new VanillaReferenceInterpreter(pack).execute(ResourceId.parse("test:match_2"), wMatch, null, 0, 64, 0, 0, 0,
                VanillaReferenceInterpreter.ExecConfig.VANILLA_DEFAULT);
        assertEquals(1, wMatch.getScore("#if_s", "obj"));
        assertEquals(2, wMatch.getScore("#if_r", "obj"));
        assertEquals(0, wMatch.getScore("#un_s", "obj"));
        assertEquals(0, wMatch.getScore("#un_r", "obj"));

        // Scenario C: Mismatch -> if blocks (0, 0), unless blocks (1, 1) and run executes
        MockWorld wMis = wMatch.deepCopy();
        wMis.setBlock(11, 64, 10, "minecraft:oak_planks");
        new VanillaReferenceInterpreter(pack).execute(ResourceId.parse("test:mismatch"), wMis, null, 0, 64, 0, 0, 0,
                VanillaReferenceInterpreter.ExecConfig.VANILLA_DEFAULT);
        assertEquals(0, wMis.getScore("#if_s", "obj"));
        assertEquals(0, wMis.getScore("#if_r", "obj"));
        assertEquals(1, wMis.getScore("#un_s", "obj"));
        assertEquals(1, wMis.getScore("#un_r", "obj"));
        assertEquals(1, wMis.getScore("#un_run", "obj"));

        // Scenario D: Unloaded error -> BOTH if and unless fail/abort (0, 0) and neither run executes
        MockWorld wErr = new MockWorld();
        wErr.setChunkLoaded(100, 100, false);
        new VanillaReferenceInterpreter(pack).execute(ResourceId.parse("test:unloaded_err"), wErr, null, 0, 64, 0, 0, 0,
                VanillaReferenceInterpreter.ExecConfig.VANILLA_DEFAULT);
        assertEquals(0, wErr.getScore("#if_s", "obj"));
        assertEquals(0, wErr.getScore("#if_r", "obj"));
        assertEquals(0, wErr.getScore("#un_s", "obj"));
        assertEquals(0, wErr.getScore("#un_r", "obj"));
        assertFalse(wErr.hasScore("#if_run", "obj"));
        assertFalse(wErr.hasScore("#un_run", "obj"));
    }

    // ---- Helpers ----

    private static boolean exprContainsQuery(Expr expr, OpDesc target) {
        if (expr instanceof Expr.Query q) {
            if (q.desc().equals(target)) return true;
            for (Expr a : q.args()) if (exprContainsQuery(a, target)) return true;
            return false;
        }
        if (expr instanceof Expr.Unary u) return exprContainsQuery(u.operand(), target);
        if (expr instanceof Expr.Binary b) return exprContainsQuery(b.lhs(), target) || exprContainsQuery(b.rhs(), target);
        if (expr instanceof Expr.InRange ir) return exprContainsQuery(ir.value(), target);
        if (expr instanceof Expr.Vec3 v) {
            return exprContainsQuery(v.x(), target) || exprContainsQuery(v.y(), target) || exprContainsQuery(v.z(), target);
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

    private static boolean containsSwitch(Region region) {
        for (IrOp op : region.ops()) {
            if (op instanceof IrOp.Switch) return true;
            for (Region child : op.childRegions()) {
                if (containsSwitch(child)) return true;
            }
        }
        return false;
    }
}
