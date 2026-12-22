package com.mcfjit.ir;

import com.mcfjit.ir.analysis.ContextLivenessAnalysis;
import com.mcfjit.ir.analysis.EffectAnalyzer;
import com.mcfjit.ir.analysis.EffectSummary;
import com.mcfjit.ir.analysis.EntityEffect;
import com.mcfjit.ir.analysis.ScoreEffect;
import com.mcfjit.ir.analysis.StorageEffect;
import com.mcfjit.ir.lower.BasicBlock;
import com.mcfjit.ir.lower.LoweredFunction;
import com.mcfjit.ir.lower.LoweredInst;
import com.mcfjit.ir.lower.SemanticToCfgLowerer;
import com.mcfjit.ir.lower.opt.CfgDsePass;
import com.mcfjit.ir.lower.opt.CfgGraph;
import com.mcfjit.ir.lower.opt.CfgGvnCsePass;
import com.mcfjit.ir.lower.opt.CfgLicmPass;
import com.mcfjit.ir.lower.opt.DominatorTree;
import com.mcfjit.ir.lower.opt.LocalSsaForm;
import com.mcfjit.ir.model.*;
import com.mcfjit.ir.pass.LicmPass;
import com.mcfjit.ir.pass.Mem2RegAndDsePass;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies {@link OpDesc.Builder} fail-closed default effects for {@link OpDesc.OpCategory#QUERY}
 * and {@link OpDesc.OpCategory#PURE_FUNC}, explicit {@link OpDesc.Builder#pure()}, optimizer
 * legality ({@link CfgGvnCsePass}, {@link LicmPass}, {@link CfgLicmPass}, {@link Mem2RegAndDsePass},
 * {@link CfgDsePass}), and full {@link OpRegistry} effect soundness.
 */
class OpDescAndRegistryEffectTest {

    @Test
    void queryWithoutExplicitEffectDefaultsFailClosedToOpaqueBarrier() {
        OpDesc unsetQueryFactory = OpDesc.query("test.unset_query_factory", "unsetQuery")
                .returnType(ValueType.INT)
                .argKinds(OpDesc.ArgKind.INT)
                .build();
        OpDesc unsetQueryBuilder = OpDesc.builder("test.unset_query_builder", "unsetQuery")
                .category(OpDesc.OpCategory.QUERY)
                .returnType(ValueType.INT)
                .argKinds(OpDesc.ArgKind.INT)
                .countsQuota(false)
                .build();
        OpDesc unsetPureFunc = OpDesc.builder("test.unset_pure_func", "unsetPure")
                .category(OpDesc.OpCategory.PURE_FUNC)
                .returnType(ValueType.INT)
                .argKinds(OpDesc.ArgKind.INT)
                .countsQuota(false)
                .build();

        for (OpDesc desc : List.of(unsetQueryFactory, unsetQueryBuilder, unsetPureFunc)) {
            EffectSummary eff = desc.computeEffect(List.of(Expr.Const.ofInt(1)), null);
            assertEquals(EffectSummary.OPAQUE_BARRIER, eff,
                    desc.name() + " without explicit .pure()/.effect()/.effectFn() MUST fail closed to OPAQUE_BARRIER");
            assertTrue(eff.opaqueWorldBarrier());
            assertFalse(eff.isSideEffectFree());
            assertTrue(Expr.mayHaveSideEffects(new Expr.Query(desc, List.of(Expr.Const.ofInt(1)))));
        }

        // Null-returning EffectFn also fails closed to OPAQUE_BARRIER
        OpDesc nullReturningFn = OpDesc.query("test.null_effect_fn", "nullEff")
                .returnType(ValueType.INT)
                .effectFn((args, pack) -> null)
                .build();
        assertEquals(EffectSummary.OPAQUE_BARRIER, nullReturningFn.computeEffect(List.of(), null));

        // Explicit .pure() resolves to EffectSummary.PURE
        OpDesc pureQuery = OpDesc.query("test.explicit_pure_query", "pureQuery")
                .returnType(ValueType.INT)
                .argKinds(OpDesc.ArgKind.INT)
                .pure()
                .build();
        assertEquals(OpDesc.OpCategory.QUERY, pureQuery.category());
        assertFalse(pureQuery.countsQuota());
        assertFalse(pureQuery.producesResult());
        EffectSummary pureEff = pureQuery.computeEffect(List.of(Expr.Const.ofInt(7)), null);
        assertEquals(EffectSummary.PURE, pureEff);
        assertTrue(pureEff.isSideEffectFree());
        assertFalse(Expr.mayHaveSideEffects(new Expr.Query(pureQuery, List.of(Expr.Const.ofInt(7)))));
    }

    @Test
    void unsetQueryIsNeverDeduplicatedByGvnCseWhilePureQueryIs() {
        OpDesc unsetQuery = OpDesc.query("test.cse_unset_query", "unsetQuery")
                .returnType(ValueType.INT)
                .argKinds(OpDesc.ArgKind.INT)
                .build();
        OpDesc pureQuery = OpDesc.query("test.cse_pure_query", "pureQuery")
                .returnType(ValueType.INT)
                .argKinds(OpDesc.ArgKind.INT)
                .pure()
                .build();

        // 1. Unset QUERY as Expr.Query AND IntrinsicInst MUST NOT be CSE'd
        ResourceId unsetId = ResourceId.parse("test:unset_cse");
        IrFunction unsetFn = new IrFunction(
                unsetId, FunctionKind.PLAIN, List.of(),
                new Region(List.of(
                        new IrOp.Intrinsic(unsetQuery, List.of(Expr.Const.ofInt(42)), 0, 1),
                        new IrOp.Intrinsic(unsetQuery, List.of(Expr.Const.ofInt(42)), 1, 2),
                        new IrOp.WriteState(
                                new StateLoc.Score(ScoreSlot.dummyNamed("#out", "obj")),
                                Expr.add(
                                        new Expr.Load(new StateLoc.Local(0, ValueType.INT), ValueType.INT),
                                        new Expr.Load(new StateLoc.Local(1, ValueType.INT), ValueType.INT),
                                        ValueType.INT),
                                true, 3),
                        new IrOp.WriteState(
                                new StateLoc.Score(ScoreSlot.dummyNamed("#q1", "obj")),
                                new Expr.Query(unsetQuery, List.of(Expr.Const.ofInt(9))),
                                true, 4),
                        new IrOp.WriteState(
                                new StateLoc.Score(ScoreSlot.dummyNamed("#q2", "obj")),
                                new Expr.Query(unsetQuery, List.of(Expr.Const.ofInt(9))),
                                true, 5)
                )),
                ConstPool.EMPTY);
        IrPack unsetPack = new IrPack(Map.of(unsetId, unsetFn), Map.of(), Map.of(), Map.of("obj", ObjectiveKind.DUMMY));
        EffectAnalyzer unsetEa = new EffectAnalyzer(unsetPack);
        ContextLivenessAnalysis unsetLive = new ContextLivenessAnalysis(unsetPack, unsetEa);
        LoweredFunction unsetLowered = new SemanticToCfgLowerer(false, false, false)
                .lower(unsetFn, unsetPack, unsetEa, unsetLive);
        CfgGraph unsetCfg = CfgGraph.build(unsetLowered);
        DominatorTree unsetDom = DominatorTree.compute(unsetCfg);
        LocalSsaForm unsetSsa = LocalSsaForm.build(unsetLowered, unsetCfg, unsetDom);
        CfgGvnCsePass.GvnResult unsetRes = CfgGvnCsePass.run(
                unsetLowered, unsetPack, unsetEa, unsetCfg, unsetDom, unsetSsa);
        assertEquals(0, unsetRes.eliminatedExprs(),
                "Fail-closed unset QUERY MUST NOT be deduplicated by CfgGvnCsePass!");

        // 2. Explicit .pure() QUERY IS cleanly deduplicated by CfgGvnCsePass
        ResourceId pureId = ResourceId.parse("test:pure_cse");
        IrFunction pureFn = new IrFunction(
                pureId, FunctionKind.PLAIN, List.of(),
                new Region(List.of(
                        new IrOp.Intrinsic(pureQuery, List.of(Expr.Const.ofInt(42)), 0, 1),
                        new IrOp.Intrinsic(pureQuery, List.of(Expr.Const.ofInt(42)), 1, 2),
                        new IrOp.WriteState(
                                new StateLoc.Score(ScoreSlot.dummyNamed("#out", "obj")),
                                Expr.add(
                                        new Expr.Load(new StateLoc.Local(0, ValueType.INT), ValueType.INT),
                                        new Expr.Load(new StateLoc.Local(1, ValueType.INT), ValueType.INT),
                                        ValueType.INT),
                                true, 3)
                )),
                ConstPool.EMPTY);
        IrPack purePack = new IrPack(Map.of(pureId, pureFn), Map.of(), Map.of(), Map.of("obj", ObjectiveKind.DUMMY));
        EffectAnalyzer pureEa = new EffectAnalyzer(purePack);
        ContextLivenessAnalysis pureLive = new ContextLivenessAnalysis(purePack, pureEa);
        LoweredFunction pureLowered = new SemanticToCfgLowerer(false, false, false)
                .lower(pureFn, purePack, pureEa, pureLive);
        CfgGraph pureCfg = CfgGraph.build(pureLowered);
        DominatorTree pureDom = DominatorTree.compute(pureCfg);
        LocalSsaForm pureSsa = LocalSsaForm.build(pureLowered, pureCfg, pureDom);
        CfgGvnCsePass.GvnResult pureRes = CfgGvnCsePass.run(
                pureLowered, purePack, pureEa, pureCfg, pureDom, pureSsa);
        assertEquals(1, pureRes.eliminatedExprs(),
                "Explicit .pure() QUERY MUST be deduplicated by CfgGvnCsePass!");
    }

    @Test
    void unsetQueryAndUnsetPureFuncAreNeverHoistedByLicmOrDroppedByDse() {
        OpDesc unsetQuery = OpDesc.query("test.licm_unset_query", "unsetQuery")
                .returnType(ValueType.INT)
                .argKinds(OpDesc.ArgKind.INT)
                .build();
        OpDesc unsetPureFunc = OpDesc.builder("test.licm_unset_pure", "unsetPure")
                .category(OpDesc.OpCategory.PURE_FUNC)
                .returnType(ValueType.INT)
                .argKinds(OpDesc.ArgKind.INT)
                .countsQuota(false)
                .build();

        ResourceId fnId = ResourceId.parse("test:licm_fail_closed");
        ScoreSlot counter = ScoreSlot.dummyNamed("#i", "obj");
        ScoreSlot sink = ScoreSlot.dummyNamed("#sink", "obj");
        StateLoc.Score counterLoc = new StateLoc.Score(counter);
        StateLoc.Score sinkLoc = new StateLoc.Score(sink);

        Region loopBody = new Region(List.of(
                // Dead-destination unset PURE_FUNC MUST NOT be dropped by DSE or hoisted by LICM!
                new IrOp.Intrinsic(unsetPureFunc, List.of(Expr.Const.ofInt(1)), 10, 1),
                // Live unset QUERY + unset PURE_FUNC inside Expr.Query MUST NOT be hoisted by LICM!
                new IrOp.WriteState(sinkLoc,
                        Expr.add(
                                new Expr.Query(unsetQuery, List.of(Expr.Const.ofInt(2))),
                                new Expr.Query(unsetPureFunc, List.of(Expr.Const.ofInt(3))),
                                ValueType.INT),
                        true, 2),
                new IrOp.WriteState(counterLoc,
                        Expr.sub(new Expr.Load(counterLoc, ValueType.INT), Expr.Const.ofInt(1), ValueType.INT),
                        true, 3),
                new IrOp.If(
                        new Expr.Binary(Expr.BinaryOp.LE, new Expr.Load(counterLoc, ValueType.INT), Expr.Const.ofInt(0), ValueType.BOOL),
                        new Region(List.of(new IrOp.LoopControl(IrOp.ControlKind.BREAK, 4))),
                        Region.EMPTY, false, 4)
        ));
        IrFunction fn = new IrFunction(
                fnId, FunctionKind.PLAIN, List.of(),
                new Region(List.of(new IrOp.Loop(loopBody, 1, true, 1))),
                ConstPool.EMPTY);
        IrPack pack = new IrPack(Map.of(fnId, fn), Map.of(), Map.of(), Map.of("obj", ObjectiveKind.DUMMY));

        // 1. Layer-1 LicmPass MUST hoist 0 expressions
        LicmPass.LicmResult l1Licm = new LicmPass().runWithStats(pack, null);
        assertEquals(0, l1Licm.hoistedExprs(),
                "Layer-1 LicmPass MUST NOT hoist fail-closed unset QUERY/PURE_FUNC!");

        // 2. Layer-1 Mem2RegAndDsePass MUST NOT drop the unset PURE_FUNC intrinsic
        IrPack afterL1Dse = new Mem2RegAndDsePass(false).run(pack);
        boolean keptL1 = countIntrinsicsNamed(afterL1Dse.function(fnId).body(), "test.licm_unset_pure") == 1;
        assertTrue(keptL1, "Layer-1 Mem2RegAndDsePass MUST NOT drop fail-closed unset PURE_FUNC!");

        // 3. Layer-2 CfgLicmPass & CfgDsePass MUST hoist 0 and keep the unset PURE_FUNC intrinsic
        EffectAnalyzer ea = new EffectAnalyzer(pack);
        ContextLivenessAnalysis live = new ContextLivenessAnalysis(pack, ea);
        LoweredFunction lowered = new SemanticToCfgLowerer(false, false, false).lower(fn, pack, ea, live);
        CfgLicmPass.LicmResult l2Licm = CfgLicmPass.run(lowered, pack, ea);
        assertEquals(0, l2Licm.hoistedCount(),
                "Layer-2 CfgLicmPass MUST NOT hoist fail-closed unset QUERY/PURE_FUNC!");

        LoweredFunction afterL2Dse = CfgDsePass.run(lowered, pack, ea, live).function();
        long keptL2 = afterL2Dse.blocks().stream()
                .flatMap(b -> b.instructions().stream())
                .filter(i -> i instanceof LoweredInst.IntrinsicInst ii && ii.desc().name().equals("test.licm_unset_pure"))
                .count();
        assertEquals(1, keptL2, "Layer-2 CfgDsePass MUST NOT drop fail-closed unset PURE_FUNC!");
    }

    @Test
    void everyOpInOpRegistryResolvesNonNullEffectAndTightenedQueriesAreSound() {
        Map<String, OpDesc> all = OpRegistry.all();
        assertFalse(all.isEmpty(), "OpRegistry must be populated");

        for (OpDesc desc : all.values()) {
            EffectSummary emptyEff = desc.computeEffect(List.of(), null);
            assertNotNull(emptyEff, desc.name() + " returned null EffectSummary on empty args");
        }

        // 1. RESOLVE_ENTITY with missing/non-const arg MUST fail closed to OPAQUE_BARRIER (not PURE!)
        EffectSummary resolveMissing = OpRegistry.RESOLVE_ENTITY.computeEffect(List.of(), null);
        assertEquals(EffectSummary.OPAQUE_BARRIER, resolveMissing,
                "RESOLVE_ENTITY without constant EntityRef MUST fail closed to OPAQUE_BARRIER");

        // 2. ITEMS_MATCH_ENTITY with missing/non-const arg MUST fail closed to OPAQUE_BARRIER
        EffectSummary itemsMissing = OpRegistry.ITEMS_MATCH_ENTITY.computeEffect(List.of(), null);
        assertEquals(EffectSummary.OPAQUE_BARRIER, itemsMissing,
                "ITEMS_MATCH_ENTITY without constant EntityRef MUST fail closed to OPAQUE_BARRIER");

        // 3. SCORE_MATCHES_CHECK & SCORE_COMPARE_CHECK with MacroHolder MUST carry full MACRO_SELECTOR_READ_EFFECT
        ScoreHolder macroHolder = new ScoreHolder.MacroHolder("target");
        EffectSummary matchMacro = OpRegistry.SCORE_MATCHES_CHECK.computeEffect(
                List.of(Expr.Const.ofObj(macroHolder), Expr.Const.ofString("obj"), Expr.Const.ofObj(ScoreRange.exact(1))),
                null);
        assertTrue(matchMacro.usesRng(), "SCORE_MATCHES_CHECK with MacroHolder MUST set usesRng");
        assertEquals(StateLoc.CTX_ALL_MASK, matchMacro.ctxReadMask(),
                "SCORE_MATCHES_CHECK with MacroHolder MUST read full CTX_ALL_MASK");
        assertTrue(matchMacro.entities().readAllTags(),
                "SCORE_MATCHES_CHECK with MacroHolder MUST include EntityEffect.READ_ALL");
        assertEquals(EffectSummary.OPAQUE_BARRIER, OpRegistry.SCORE_MATCHES_CHECK.computeEffect(List.of(), null));

        EffectSummary cmpMacro = OpRegistry.SCORE_COMPARE_CHECK.computeEffect(
                List.of(Expr.Const.ofObj(ScoreHolder.SELF), Expr.Const.ofString("a"), Expr.Const.ofInt(0),
                        Expr.Const.ofObj(macroHolder), Expr.Const.ofString("b")),
                null);
        assertTrue(cmpMacro.usesRng(), "SCORE_COMPARE_CHECK with MacroHolder rhs MUST set usesRng");
        assertTrue(cmpMacro.entities().readAllTags());

        // 4. FACING_POS_PITCH & FACING_ENTITY_PITCH read eye height (ATTRIBUTES | PASSENGERS | ACTIVE_EFFECTS)
        EffectSummary attrScaleWrite = new EffectSummary(
                0, 0, ScoreEffect.NONE, StorageEffect.NONE,
                EntityEffect.writeFields(-1L, EntityFieldId.ATTRIBUTES.bitMask(), false),
                false, false, false, false);
        EffectSummary facingPosPitch = OpRegistry.FACING_POS_PITCH.computeEffect(List.of(), null);
        EffectSummary facingEntPitch = OpRegistry.FACING_ENTITY_PITCH.computeEffect(List.of(), null);
        assertTrue(facingPosPitch.conflictsWith(attrScaleWrite),
                "FACING_POS_PITCH reads exec.getEyeHeight() and MUST conflict with ATTRIBUTES writes (e.g. minecraft:scale)");
        assertTrue(facingEntPitch.conflictsWith(attrScaleWrite),
                "FACING_ENTITY_PITCH reads exec & target eyeHeight and MUST conflict with ATTRIBUTES writes");

        // 5. PRED_LIGHT_LEVEL depends on skyDarken (daytime/weather) -> MUST conflict with writesWorldGlobals
        EffectSummary writeTimeOrWeather = new EffectSummary(
                0, 0, ScoreEffect.NONE, StorageEffect.NONE, EntityEffect.NONE,
                false, false, false, false, false, true, false);
        EffectSummary lightEff = OpRegistry.PRED_LIGHT_LEVEL.computeEffect(List.of(), null);
        assertTrue(lightEff.readsBlocks());
        assertTrue(lightEff.readsWorldGlobals(),
                "PRED_LIGHT_LEVEL reads skyDarken (daytime/weather) and MUST set readsWorldGlobals");
        assertTrue(lightEff.conflictsWith(writeTimeOrWeather),
                "PRED_LIGHT_LEVEL MUST conflict with time/weather world-global mutations");

        // 6. Explicitly pure micro-ops remain EffectSummary.PURE
        for (OpDesc pureOp : List.of(
                OpRegistry.RANGE_MAKE_INT,
                OpRegistry.RANGE_MAKE_DOUBLE,
                OpRegistry.ID_COMPOSE,
                OpRegistry.PRED_ROUND_SCALED,
                OpRegistry.DIM_COORD_SCALE,
                OpRegistry.LEVEL_MATCHES_DIM,
                OpRegistry.LEVEL_MATCHES_DIM_DYN,
                OpRegistry.NBT_TAG_EXISTS
        )) {
            assertEquals(EffectSummary.PURE, pureOp.computeEffect(List.of(), null),
                    pureOp.name() + " must resolve to EffectSummary.PURE");
        }
    }

    private static int countIntrinsicsNamed(Region region, String opName) {
        int count = 0;
        for (IrOp op : region.ops()) {
            if (op instanceof IrOp.Intrinsic intr && opName.equals(intr.desc().name())) {
                count++;
            }
            for (Region child : op.childRegions()) {
                count += countIntrinsicsNamed(child, opName);
            }
        }
        return count;
    }
}
