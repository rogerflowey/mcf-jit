package com.mcfjit.ir;

import com.mcfjit.ir.analysis.ContextLivenessAnalysis;
import com.mcfjit.ir.analysis.EffectAnalyzer;
import com.mcfjit.ir.analysis.EffectSummary;
import com.mcfjit.ir.analysis.ScoreEffect;
import com.mcfjit.ir.lower.BasicBlock;
import com.mcfjit.ir.lower.LoweredFunction;
import com.mcfjit.ir.lower.LoweredInst;
import com.mcfjit.ir.lower.SemanticToCfgLowerer;
import com.mcfjit.ir.lower.opt.CfgDsePass;
import com.mcfjit.ir.lower.opt.CfgFenceElimPass;
import com.mcfjit.ir.lower.opt.CfgGraph;
import com.mcfjit.ir.lower.opt.CfgLicmPass;
import com.mcfjit.ir.lower.opt.DominatorTree;
import com.mcfjit.ir.model.*;
import com.mcfjit.ir.pass.LicmPass;
import com.mcfjit.ir.pass.Mem2RegAndDsePass;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Wave 2A (Fundamental Fix #3) IR regression tests:
 * <ol>
 *   <li>Scoreboard-independent raw IR ({@code ScoreSlot.isDummy = true}) respects authoritative
 *       {@link IrPack#objectiveKinds()} across {@code EffectAnalyzer}, {@code ScoreEffect},
 *       {@code Mem2RegAndDsePass}, {@code CfgDsePass}, {@code CfgLicmPass}, {@code LicmPass},
 *       {@code SemanticToCfgLowerer}, and {@code IrTraversal.collectAssumedDummyObjectives}.</li>
 *   <li>{@link IrTraversal#collectAssumedDummyObjectives} closes all 5 gaps:
 *       {@code StateLoc} entity/score selectors, {@code NbtValueExpr.FromEntity},
 *       {@code Callee.*Macro.argEntityTarget}, embedded {@code Expr} in {@code SCORE_OP_COMPLEX},
 *       and {@code PREDICATE_EVAL} / {@code PREDICATE_EVAL_INLINE}.</li>
 *   <li>Compile-time {@code strictQuota} mode: default {@code false} emits ZERO {@code strictOnly=true}
 *       {@code QuotaCheck}s and restores cross-command {@code CfgFenceElimPass} + {@code CfgDsePass},
 *       while {@code strictQuota = true} preserves {@code strictOnly=true} checks &amp; barriers.</li>
 *   <li>Zero-try/catch flush safety: {@code WriteState(EntityField, nonConstExpr)} reading a promoted
 *       score emits {@code SlotFlush} beforehand so runtime {@code evalExpr} never reads stale scoreboard state,
 *       and unguarded {@code FLOOR_DIV}/{@code FLOOR_MOD} flushes promoted scores beforehand.</li>
 * </ol>
 */
class Wave2AFundamentalFix3IrTest {

    private static int countInsts(LoweredFunction fn, Predicate<LoweredInst> pred) {
        int count = 0;
        for (BasicBlock bb : fn.blocks()) {
            for (LoweredInst inst : bb.instructions()) {
                if (pred.test(inst)) count++;
            }
        }
        return count;
    }

    // =========================================================================
    // 1. De-baked ScoreSlot.isDummy: authoritative IrPack overrides baked true
    // =========================================================================

    @Test
    void authoritativePackOverridesBakedTrueScoreSlotAcrossAllAnalysesAndPasses() {
        // Simulate raw IR lifted with neutral Map.of() where EVERY ScoreSlot has isDummy = true!
        ScoreSlot bakedCrit = ScoreSlot.dummyNamed("#hp", "hp");
        ScoreSlot bakedMissing = ScoreSlot.dummyNamed("#m", "removed_obj");
        ScoreSlot bakedDummy = ScoreSlot.dummyNamed("#d", "real_dummy");

        StateLoc.Score critLoc = new StateLoc.Score(bakedCrit);
        StateLoc.Score missingLoc = new StateLoc.Score(bakedMissing);
        StateLoc.Score dummyLoc = new StateLoc.Score(bakedDummy);

        IrFunction fn = new IrFunction(
                ResourceId.parse("w2a:debaked"),
                FunctionKind.PLAIN,
                List.of(),
                Region.of(
                        new IrOp.WriteState(critLoc, Expr.Const.ofInt(1), true, 1),
                        new IrOp.WriteState(critLoc, Expr.Const.ofInt(2), true, 2),
                        new IrOp.WriteState(critLoc, Expr.Const.ofInt(3), true, 3),
                        new IrOp.WriteState(missingLoc, Expr.Const.ofInt(1), true, 4),
                        new IrOp.WriteState(missingLoc, Expr.Const.ofInt(2), true, 5),
                        new IrOp.WriteState(missingLoc, Expr.Const.ofInt(3), true, 6),
                        new IrOp.WriteState(dummyLoc, Expr.Const.ofInt(1), true, 7),
                        new IrOp.WriteState(dummyLoc, Expr.Const.ofInt(2), true, 8),
                        new IrOp.WriteState(dummyLoc, Expr.Const.ofInt(3), true, 9)
                ),
                ConstPool.EMPTY
        );

        IrPack authPack = IrPack.builder()
                .objectiveKind(IrPack.AUTHORITATIVE_SNAPSHOT_KEY, ObjectiveKind.CRITERION)
                .criterionObjective("hp")
                .dummyObjective("real_dummy")
                // Note: "removed_obj" is intentionally absent from the authoritative snapshot!
                .addFunction(fn)
                .build();

        // ScoreSlot.isDummy(pack) and isPromotableNamedDummy(pack)
        assertFalse(bakedCrit.isDummy(authPack));
        assertFalse(bakedCrit.isPromotableNamedDummy(authPack));
        assertFalse(bakedMissing.isDummy(authPack));
        assertFalse(bakedMissing.isPromotableNamedDummy(authPack));
        assertTrue(bakedDummy.isDummy(authPack));
        assertTrue(bakedDummy.isPromotableNamedDummy(authPack));

        // ScoreEffect & StateLoc.readEffect(pack)/writeEffect(pack) classify hp & removed_obj as CRITERION!
        ScoreEffect critRead = critLoc.readEffect(authPack).scores();
        assertTrue(critRead.criterionReads().contains("hp"));
        assertTrue(critRead.dummyReads().isEmpty());

        ScoreEffect missingWrite = missingLoc.writeEffect(authPack).scores();
        assertTrue(missingWrite.criterionWrites().contains("removed_obj"));
        assertTrue(missingWrite.dummyWrites().isEmpty());

        ScoreEffect dummyWrite = dummyLoc.writeEffect(authPack).scores();
        assertTrue(dummyWrite.criterionWrites().isEmpty());
        assertFalse(dummyWrite.dummyWrites().isEmpty());

        // EffectAnalyzer uses pack!
        EffectAnalyzer ea = new EffectAnalyzer(authPack);
        EffectSummary fnEff = ea.functionEffect(fn.id());
        assertTrue(fnEff.scores().criterionWrites().contains("hp"));
        assertTrue(fnEff.scores().criterionWrites().contains("removed_obj"));
        assertFalse(fnEff.scores().criterionWrites().contains("real_dummy"));

        // collectAssumedDummyObjectives MUST record ONLY "real_dummy", NOT "hp" or "removed_obj"!
        Set<String> assumed = IrTraversal.collectAssumedDummyObjectives(authPack, fn.id());
        assertEquals(Set.of("real_dummy"), assumed);

        // Layer-1 Mem2RegAndDsePass MUST NOT eliminate overwritten writes to hp or removed_obj,
        // and MUST NOT promote them; it MAY eliminate/promote real_dummy!
        List<ScoreSlot> promotable = Mem2RegAndDsePass.analyzePromotableSlots(fn, authPack);
        assertEquals(List.of(bakedDummy), promotable);

        IrPack afterL1 = new Mem2RegAndDsePass().run(authPack);
        IrFunction l1Fn = afterL1.function(fn.id());
        long hpWritesL1 = l1Fn.body().ops().stream()
                .filter(op -> op instanceof IrOp.WriteState ws && ws.target().equals(critLoc)).count();
        long missingWritesL1 = l1Fn.body().ops().stream()
                .filter(op -> op instanceof IrOp.WriteState ws && ws.target().equals(missingLoc)).count();
        long dummyWritesL1 = l1Fn.body().ops().stream()
                .filter(op -> op instanceof IrOp.WriteState ws && ws.target().equals(dummyLoc)).count();
        assertEquals(3, hpWritesL1, "Criterion objective hp must NOT be DSE'd in Layer-1");
        assertEquals(3, missingWritesL1, "Missing objective in authoritative snapshot must NOT be DSE'd in Layer-1");
        assertEquals(1, dummyWritesL1, "Confirmed dummy objective may be DSE'd under strictQuota=false");

        // Layer-2 CfgDsePass MUST preserve all writes to hp and removed_obj, while eliminating dead real_dummy!
        LoweredFunction lowered = new SemanticToCfgLowerer(true, true, false, false).lower(fn, authPack);
        assertEquals(1, lowered.promotedSlots().size(), "Only real_dummy may be promoted");
        assertEquals("real_dummy", lowered.promotedSlots().get(0).objective());

        CfgDsePass.DseResult dseRes = CfgDsePass.run(lowered, authPack, ea, new ContextLivenessAnalysis(authPack, ea));
        assertEquals(3, countInsts(dseRes.function(),
                i -> i instanceof LoweredInst.WriteStateInst ws && ws.target().equals(critLoc)));
        assertEquals(3, countInsts(dseRes.function(),
                i -> i instanceof LoweredInst.WriteStateInst ws && ws.target().equals(missingLoc)));
        assertEquals(1, countInsts(dseRes.function(),
                i -> i instanceof LoweredInst.WriteStateInst ws && ws.target().equals(dummyLoc)));

        // LICM (Layer-1 & Layer-2) MUST NOT hoist loads of baked-true criterion/missing objectives!
        StateLoc.Local sink = new StateLoc.Local(1, ValueType.INT);
        IrFunction loopFn = new IrFunction(
                ResourceId.parse("w2a:debaked_licm"),
                FunctionKind.PLAIN,
                List.of(),
                Region.of(new IrOp.Loop(Region.of(
                        new IrOp.WriteState(sink, Expr.add(
                                new Expr.Load(critLoc, ValueType.INT), Expr.ONE_INT, ValueType.INT), false, 1),
                        new IrOp.LoopControl(IrOp.ControlKind.BREAK, false, 2)
                ), 1, false, 1)),
                ConstPool.EMPTY
        );
        IrPack loopPack = IrPack.builder()
                .objectiveKind(IrPack.AUTHORITATIVE_SNAPSHOT_KEY, ObjectiveKind.CRITERION)
                .criterionObjective("hp")
                .addFunction(loopFn)
                .build();
        assertEquals(0, new LicmPass().runWithStats(loopPack, new com.mcfjit.ir.analysis.AnalysisManager()).hoistedExprs(),
                "Layer-1 LicmPass must NOT hoist baked-true criterion objective");
        LoweredFunction loopLow = new SemanticToCfgLowerer(false, true, false, false).lower(loopFn, loopPack);
        assertEquals(0, CfgLicmPass.run(loopLow, loopPack, new EffectAnalyzer(loopPack)).hoistedCount(),
                "Layer-2 CfgLicmPass must NOT hoist baked-true criterion objective");
    }

    // =========================================================================
    // 2. IrTraversal.collectAssumedDummyObjectives covers all 5 collection gaps
    // =========================================================================

    @Test
    void collectAssumedDummyObjectivesCoversAllFiveGaps() {
        // Gap 1: StateLoc variants containing EntityRef or ScoreHolder.Selected
        SelectorPlan selField = SelectorPlan.parse("@e[scores={obj_ef=1},limit=1]");
        SelectorPlan selTag = SelectorPlan.parse("@e[scores={obj_et=2},limit=1]");
        SelectorPlan selPath = SelectorPlan.parse("@e[scores={obj_ep=3},limit=1]");
        SelectorPlan selScoreHolder = SelectorPlan.parse("@e[scores={obj_sh=4},limit=1]");

        // Gap 2: NbtValueExpr.FromEntity
        SelectorPlan selNbtFromEntity = SelectorPlan.parse("@e[scores={obj_nbt=5},limit=1]");

        // Gap 3: Callee.ParamMacro / DynamicMacro / TagMacro argEntityTarget
        SelectorPlan selPm = SelectorPlan.parse("@e[scores={obj_pm=6},limit=1]");
        SelectorPlan selDm = SelectorPlan.parse("@e[scores={obj_dm=7},limit=1]");
        SelectorPlan selTm = SelectorPlan.parse("@e[scores={obj_tm=8},limit=1]");

        // Gap 4: SCORE_OP_COMPLEX embedded Expr in Expr.Const
        SelectorPlan selComplexRhs = SelectorPlan.parse("@e[scores={obj_complex_sel=9},limit=1]");
        ScoreSlot complexRhsSlot = new ScoreSlot(new ScoreHolder.Selected(selComplexRhs), "obj_complex_rhs", true);
        ScoreSlot complexDstSlot = ScoreSlot.dummyNamed("#dst", "obj_complex_dst");

        // Gap 5: PREDICATE_EVAL (pack.predicate(id)) & PREDICATE_EVAL_INLINE (PredExpr)
        ResourceId predId = ResourceId.parse("w2a:score_pred");
        PredExpr namedPred = new PredExpr.AllOf(List.of(
                new PredExpr.ValueCheck(ScoreSlot.dummyNamed("#vc", "obj_pred_vc"), ScoreRange.exact(1)),
                new PredExpr.EntityProps(null, Set.of(), Set.of(), Map.of("obj_pred_ep", ScoreRange.exact(2)), null, null)
        ));
        PredExpr inlinePred = new PredExpr.ValueCheck(ScoreSlot.dummyNamed("#ivc", "obj_inline_pred"), ScoreRange.exact(3));

        // Criterion objective that MUST NOT be included even though baked with isDummy=true!
        ScoreSlot critSlot = ScoreSlot.dummyNamed("#c", "obj_criterion");

        IrFunction fn = new IrFunction(
                ResourceId.parse("w2a:all_gaps"),
                FunctionKind.PLAIN,
                List.of(),
                Region.of(
                        new IrOp.WriteState(new StateLoc.EntityField(new EntityRef.SingleSelector(selField), EntityFieldId.NO_GRAVITY), Expr.TRUE, true, 1),
                        new IrOp.WriteState(new StateLoc.EntityTag(new EntityRef.SingleSelector(selTag), "t"), Expr.TRUE, true, 2),
                        new IrOp.CaptureResult(StoreMode.RESULT, new StateLoc.EntityPath(new EntityRef.SingleSelector(selPath), CompiledPath.parse("Custom")), NumericType.INT, 1.0, Region.EMPTY, 3),
                        new IrOp.WriteState(new StateLoc.Score(new ScoreSlot(new ScoreHolder.Selected(selScoreHolder), "obj_criterion", true)), Expr.ONE_INT, true, 4),
                        new IrOp.Intrinsic(OpRegistry.STORAGE_ACCESS, List.of(
                                Expr.Const.ofObj(ResourceId.parse("w2a:s")),
                                Expr.Const.ofObj(CompiledPath.parse("k")),
                                Expr.Const.ofInt(StorageOpKind.SET.ordinal()),
                                Expr.Const.ofObj(new NbtValueExpr.FromEntity(new EntityRef.SingleSelector(selNbtFromEntity), CompiledPath.parse("Pos"))),
                                Expr.Const.ofDouble(1.0)
                        ), -1, 5),
                        new IrOp.Call(new Callee.ParamMacro(ResourceId.parse("w2a:m1"), List.of(), null, null, new EntityRef.SingleSelector(selPm), CompiledPath.ROOT), List.of(), 1, 6),
                        new IrOp.Call(new Callee.DynamicMacro(ResourceId.parse("w2a:m2"), List.of(), null, null, new EntityRef.SingleSelector(selDm), CompiledPath.ROOT), List.of(), 2, 7),
                        new IrOp.Call(new Callee.TagMacro(ResourceId.parse("w2a:tm"), List.of(), null, null, new EntityRef.SingleSelector(selTm), CompiledPath.ROOT, null, null), List.of(), 3, 8),
                        new IrOp.Intrinsic(OpRegistry.SCORE_OP_COMPLEX, List.of(
                                Expr.Const.ofObj(complexDstSlot),
                                Expr.Const.ofInt(ScoreArithKind.ASSIGN.ordinal()),
                                Expr.Const.ofObj(new Expr.Load(new StateLoc.Score(complexRhsSlot), ValueType.INT))
                        ), -1, 9),
                        new IrOp.If(new Expr.Query(OpRegistry.PREDICATE_EVAL, List.of(Expr.Const.ofObj(predId))), Region.EMPTY, Region.EMPTY, false, 10),
                        new IrOp.If(new Expr.Query(OpRegistry.PREDICATE_EVAL_INLINE, List.of(Expr.Const.ofObj(inlinePred))), Region.EMPTY, Region.EMPTY, false, 11),
                        new IrOp.WriteState(new StateLoc.Score(critSlot), Expr.ONE_INT, true, 12)
                ),
                ConstPool.EMPTY
        );

        IrPack pack = IrPack.builder()
                .criterionObjective("obj_criterion")
                .addPredicate(predId, namedPred)
                .addFunction(fn)
                .build();

        Set<String> assumed = IrTraversal.collectAssumedDummyObjectives(pack, fn.id());
        Set<String> expected = Set.of(
                "obj_ef", "obj_et", "obj_ep", "obj_sh",
                "obj_nbt",
                "obj_pm", "obj_dm", "obj_tm",
                "obj_complex_dst", "obj_complex_rhs", "obj_complex_sel",
                "obj_pred_vc", "obj_pred_ep", "obj_inline_pred"
        );
        for (String exp : expected) {
            assertTrue(assumed.contains(exp), "Missing assumed dummy objective: " + exp + " (got " + assumed + ")");
        }
        assertFalse(assumed.contains("obj_criterion"), "Criterion objective must NOT appear in assumedDummyObjectives");
    }

    // =========================================================================
    // 3. Compile-time strictQuota mode (default false -> Perf H1/H2 restored!)
    // =========================================================================

    @Test
    void defaultStrictQuotaFalseEmitsZeroStrictOnlyChecksAndRestoresCrossCommandFenceElimAndDse() {
        StateLoc.EntityField selfNoGrav = new StateLoc.EntityField(EntityRef.SELF, EntityFieldId.NO_GRAVITY);
        StateLoc.EntityField selfSilent = new StateLoc.EntityField(EntityRef.SELF, EntityFieldId.SILENT);
        ScoreSlot slotA = ScoreSlot.dummyNamed("#a", "s");
        StateLoc.Score scoreA = new StateLoc.Score(slotA);

        IrFunction fn = new IrFunction(
                ResourceId.parse("w2a:perf_h1_h2"),
                FunctionKind.PLAIN,
                List.of(),
                Region.of(
                        // Two consecutive countsQuota=true entity writes + fences -> first fence MUST coalesce!
                        new IrOp.WriteState(selfNoGrav, Expr.TRUE, true, 1),
                        new IrOp.Intrinsic(OpRegistry.ENTITY_SYNC, List.of(Expr.Const.ofObj(EntityRef.SELF)), -1, 1),
                        new IrOp.WriteState(selfSilent, Expr.TRUE, true, 2),
                        new IrOp.Intrinsic(OpRegistry.ENTITY_SYNC, List.of(Expr.Const.ofObj(EntityRef.SELF)), -1, 2),
                        // Two consecutive countsQuota=true writes to #a -> first write MUST be DSE'd in default mode!
                        new IrOp.WriteState(scoreA, Expr.Const.ofInt(10), true, 3),
                        new IrOp.WriteState(scoreA, Expr.Const.ofInt(20), true, 4),
                        // Loop & Call still retain non-strict batched/unconditional quota checks!
                        new IrOp.Loop(Region.of(
                                new IrOp.Call(new Callee.Direct(ResourceId.parse("w2a:helper")), List.of(), 1, 5),
                                new IrOp.LoopControl(IrOp.ControlKind.BREAK, true, 6)
                        ), 2, false, 5)
                ),
                ConstPool.EMPTY
        );
        IrFunction helper = new IrFunction(
                ResourceId.parse("w2a:helper"), FunctionKind.PLAIN, List.of(), Region.EMPTY, ConstPool.EMPTY);
        IrPack pack = IrPack.builder().dummyObjective("s").addFunction(fn).addFunction(helper).build();

        // Default strictQuota == false (production!)
        SemanticToCfgLowerer defaultLowerer = new SemanticToCfgLowerer(false, true, true);
        assertFalse(defaultLowerer.isStrictQuota());
        LoweredFunction fastLowered = defaultLowerer.lower(fn, pack);

        // ZERO strictOnly=true QuotaChecks!
        assertEquals(0, countInsts(fastLowered, i -> i instanceof LoweredInst.QuotaCheck qc && qc.strictOnly()),
                "Default strictQuota=false MUST emit ZERO strictOnly=true QuotaChecks");
        // Loop batched check (strictOnly=false, unconditional=false) & Call check (unconditional=true) retained!
        assertEquals(1, countInsts(fastLowered, i -> i instanceof LoweredInst.QuotaCheck qc && !qc.strictOnly() && !qc.unconditional()),
                "Loop fast-mode batched QuotaCheck must remain emitted");
        assertEquals(1, countInsts(fastLowered, i -> i instanceof LoweredInst.QuotaCheck qc && qc.unconditional()),
                "Call unconditional QuotaCheck must remain emitted");

        // Layer-2 CfgFenceElimPass coalesced the 2 ENTITY_SYNC fences down to 1!
        assertEquals(1, countInsts(fastLowered, i -> i instanceof LoweredInst.IntrinsicInst ii && ii.desc() == OpRegistry.ENTITY_SYNC),
                "Default strictQuota=false MUST restore cross-command CfgFenceElimPass coalescing (H1)");
        // Layer-2 CfgDsePass eliminated the dead overwritten #a=10 write!
        assertEquals(1, countInsts(fastLowered, i -> i instanceof LoweredInst.WriteStateInst ws && ws.target().equals(scoreA)),
                "Default strictQuota=false MUST restore cross-command CfgDsePass score DSE (H1)");

        // Contrast: strictQuota == true emits strictOnly=true QuotaChecks and preserves both writes & both fences!
        SemanticToCfgLowerer strictLowerer = defaultLowerer.withStrictQuota(true);
        assertTrue(strictLowerer.isStrictQuota());
        LoweredFunction strictLowered = strictLowerer.lower(fn, pack);
        assertTrue(countInsts(strictLowered, i -> i instanceof LoweredInst.QuotaCheck qc && qc.strictOnly()) >= 4);
        assertEquals(2, countInsts(strictLowered, i -> i instanceof LoweredInst.IntrinsicInst ii && ii.desc() == OpRegistry.ENTITY_SYNC),
                "strictQuota=true must preserve fences across quota bailouts");
        assertEquals(2, countInsts(strictLowered, i -> i instanceof LoweredInst.WriteStateInst ws && ws.target().equals(scoreA)),
                "strictQuota=true must preserve countsQuota=true score writes across quota bailouts");
    }

    // =========================================================================
    // 4. Part 3c: Flush-before-bridge-call for WriteState(EntityField) & FLOOR_DIV
    // =========================================================================

    @Test
    void writeEntityFieldReadingPromotedScoreAndUnsafeDivEmitSlotFlushFirst() {
        ScoreSlot hpSlot = ScoreSlot.dummyNamed("#hp", "s");
        ScoreSlot divSlot = ScoreSlot.dummyNamed("#d", "s");
        StateLoc.Score hpLoc = new StateLoc.Score(hpSlot);
        StateLoc.Score divLoc = new StateLoc.Score(divSlot);
        StateLoc.EntityField selfHealth = new StateLoc.EntityField(EntityRef.SELF, EntityFieldId.HEALTH);
        StateLoc.EntityField selfData = new StateLoc.EntityField(EntityRef.SELF, EntityFieldId.CUSTOM_DATA);

        // 1a. Fundamental Fix #2 (Wave 2C): WriteState(EntityField, Expr.Load(Score(#hp, s))) compiles directly
        //     to JVM bytecode reading the promoted register, so NO pre-write SlotFlush is needed!
        IrFunction fnEfDirect = new IrFunction(
                ResourceId.parse("w2a:direct_ef"),
                FunctionKind.PLAIN,
                List.of(),
                Region.of(
                        new IrOp.WriteState(hpLoc, Expr.Const.ofInt(10), true, 1),
                        new IrOp.WriteState(hpLoc, Expr.add(new Expr.Load(hpLoc, ValueType.INT), Expr.Const.ofInt(5), ValueType.INT), true, 2),
                        new IrOp.WriteState(selfHealth, new Expr.Load(hpLoc, ValueType.INT), true, 3)
                ),
                ConstPool.EMPTY
        );
        IrPack p1 = IrPack.builder().dummyObjective("s").addFunction(fnEfDirect).build();
        LoweredFunction l1 = new SemanticToCfgLowerer(true, true, false, false).lower(fnEfDirect, p1);
        assertEquals(1, l1.promotedSlots().size());
        List<LoweredInst> entryInsts = l1.blocks().get(0).instructions();
        int efWriteIdx = -1;
        int flushBeforeEf = -1;
        for (int i = 0; i < entryInsts.size(); i++) {
            LoweredInst inst = entryInsts.get(i);
            if (inst instanceof LoweredInst.SlotFlush sf && sf.slot().equals(hpSlot) && efWriteIdx < 0) {
                flushBeforeEf = i;
            }
            if (inst instanceof LoweredInst.WriteStateInst ws && ws.target().equals(selfHealth)) {
                efWriteIdx = i;
            }
        }
        assertTrue(efWriteIdx >= 0 && flushBeforeEf < 0,
                "Direct-compiled WriteState(EntityField, Load(promoted)) reads register directly without pre-write SlotFlush");

        // 1b. WriteState(EntityField, Expr.NbtTemplate(StringSlice(..., Load(Score(#hp, s))))) MUST flush #hp BEFORE WriteStateInst!
        IrFunction fnEfTemplate = new IrFunction(
                ResourceId.parse("w2a:flush_ef_template"),
                FunctionKind.PLAIN,
                List.of(),
                Region.of(
                        new IrOp.WriteState(hpLoc, Expr.Const.ofInt(1), true, 1),
                        new IrOp.WriteState(hpLoc, Expr.add(new Expr.Load(hpLoc, ValueType.INT), Expr.Const.ofInt(2), ValueType.INT), true, 2),
                        new IrOp.WriteState(selfData, new Expr.NbtTemplate(new NbtValueExpr.StringSlice(
                                new NbtValueExpr.Literal(new NbtValue.NbtString("abcdef")),
                                new Expr.Load(hpLoc, ValueType.INT),
                                null)), true, 3)
                ),
                ConstPool.EMPTY
        );
        IrPack p1b = IrPack.builder().dummyObjective("s").addFunction(fnEfTemplate).build();
        LoweredFunction l1b = new SemanticToCfgLowerer(true, true, false, false).lower(fnEfTemplate, p1b);
        List<LoweredInst> tplInsts = l1b.blocks().get(0).instructions();
        int tplFlushIdx = -1;
        int tplWriteIdx = -1;
        for (int i = 0; i < tplInsts.size(); i++) {
            LoweredInst inst = tplInsts.get(i);
            if (inst instanceof LoweredInst.SlotFlush sf && sf.slot().equals(hpSlot) && tplWriteIdx < 0) {
                tplFlushIdx = i;
            }
            if (inst instanceof LoweredInst.WriteStateInst ws && ws.target().equals(selfData)) {
                tplWriteIdx = i;
            }
        }
        assertTrue(tplFlushIdx >= 0 && tplWriteIdx > tplFlushIdx,
                "WriteState(EntityField, NbtTemplate) reading promoted score #hp MUST emit SlotFlush BEFORE WriteStateInst!");

        // 2. Dynamic FLOOR_DIV must flush promoted scores before evaluating the division!
        IrFunction fnDiv = new IrFunction(
                ResourceId.parse("w2a:flush_div"),
                FunctionKind.PLAIN,
                List.of(),
                Region.of(
                        new IrOp.WriteState(hpLoc, Expr.Const.ofInt(40), true, 1),
                        new IrOp.WriteState(hpLoc, Expr.add(new Expr.Load(hpLoc, ValueType.INT), Expr.Const.ofInt(2), ValueType.INT), true, 2),
                        new IrOp.WriteState(hpLoc, new Expr.Binary(
                                Expr.BinaryOp.FLOOR_DIV,
                                new Expr.Load(hpLoc, ValueType.INT),
                                new Expr.Load(divLoc, ValueType.INT),
                                ValueType.INT), true, 3)
                ),
                ConstPool.EMPTY
        );
        IrPack p2 = IrPack.builder().dummyObjective("s").addFunction(fnDiv).build();
        LoweredFunction l2 = new SemanticToCfgLowerer(true, true, false, false).lower(fnDiv, p2);
        List<LoweredInst> divInsts = l2.blocks().get(0).instructions();
        int divFlushIdx = -1;
        int divWriteIdx = -1;
        for (int i = 0; i < divInsts.size(); i++) {
            LoweredInst inst = divInsts.get(i);
            if (inst instanceof LoweredInst.SlotFlush sf && sf.slot().equals(hpSlot) && divWriteIdx < 0) {
                divFlushIdx = i;
            }
            if (inst instanceof LoweredInst.WriteStateInst ws && ws.value() instanceof Expr.Binary b
                    && b.op() == Expr.BinaryOp.FLOOR_DIV) {
                divWriteIdx = i;
            }
        }
        assertTrue(divFlushIdx >= 0 && divWriteIdx > divFlushIdx,
                "Dynamic FLOOR_DIV MUST flush dirty promoted scores before potentially throwing ArithmeticException!");
    }
}
