package com.mcfjit.ir;

import com.mcfjit.ir.analysis.AnalysisManager;
import com.mcfjit.ir.analysis.ContextLivenessAnalysis;
import com.mcfjit.ir.analysis.EffectAnalyzer;
import com.mcfjit.ir.lower.BasicBlock;
import com.mcfjit.ir.lower.LoweredFunction;
import com.mcfjit.ir.lower.LoweredInst;
import com.mcfjit.ir.lower.opt.CfgGraph;
import com.mcfjit.ir.lower.opt.CfgSccpPass;
import com.mcfjit.ir.lower.opt.LocalSsaForm;
import com.mcfjit.ir.model.*;
import com.mcfjit.ir.lower.LoweredFunction;
import com.mcfjit.ir.lower.LoweredInst;
import com.mcfjit.ir.lower.SemanticToCfgLowerer;
import com.mcfjit.ir.lower.opt.CfgDsePass;
import com.mcfjit.ir.lower.opt.CfgLicmPass;
import com.mcfjit.ir.pass.SelectorCanonicalizePass;
import com.mcfjit.ir.pass.SwitchFormationPass;
import com.mcfjit.ir.verify.IrVerifier;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Targeted regression suite for Wave 1 IR model &amp; pass fixes:
 * <ul>
 *   <li>P1-9: {@link Expr.Const#asBool()} &amp; {@link CfgSccpPass} parity with bytecode {@code IFGT}/{@code DCMPL}.</li>
 *   <li>P1-6: {@link SelectorCanonicalizePass} {@code insideCapture} / {@code countsQuota=false} on lifted
 *       {@code tp @s[scores=...]}, Ctx isolation &amp; full {@code IrTraversal} rewrite on {@code ForEachEntity(@s)}.</li>
 *   <li>P1-7: {@link LicmPass} soundness checks for {@code PURE_FUNC} {@link IrOp.Intrinsic} hoisting.</li>
 *   <li>P1-8: {@link SwitchFormationPass} rejects arms mutating locals read by scrutinee/guard/outer condition.</li>
 *   <li>P0-5: {@link Mem2RegAndDsePass} wildcard {@code *}, target-selector / query / NBT score-read invalidation,
 *       and {@code strictQuota} bailout barrier preservation.</li>
 * </ul>
 */
final class Wave1IrFixesTest {

    // =========================================================================
    // P1-9: Expr.Const.asBool() and CfgSccpPass tri-state / float parity
    // =========================================================================

    @Test
    void constAsBoolMatchesBytecodeSemanticsForTriStateIntAndFloats() {
        assertFalse(Expr.Const.ofInt(-1).asBool(), "Tri-state abort -1 MUST be false (matches IFGT)");
        assertFalse(Expr.Const.ofInt(Integer.MIN_VALUE).asBool(), "Negative int MUST be false");
        assertFalse(Expr.Const.ofInt(0).asBool());
        assertTrue(Expr.Const.ofInt(1).asBool());
        assertTrue(Expr.Const.ofInt(42).asBool());

        assertTrue(Expr.Const.ofDouble(0.5).asBool(), "Fractional double 0.5 MUST be true (matches DCMPL + IFNE)");
        assertTrue(Expr.Const.ofDouble(-0.25).asBool(), "Negative double -0.25 MUST be true");
        assertTrue(Expr.Const.ofDouble(Double.NaN).asBool(), "NaN MUST be true (DCMPL pushes -1 != 0)");
        assertFalse(Expr.Const.ofDouble(0.0).asBool());
        assertFalse(Expr.Const.ofDouble(-0.0).asBool());

        assertTrue(Expr.Const.ofFloat(0.25f).asBool(), "Fractional float 0.25f MUST be true (matches FCMPL + IFNE)");
        assertTrue(Expr.Const.ofFloat(-0.5f).asBool());
        assertTrue(Expr.Const.ofFloat(Float.NaN).asBool());
        assertFalse(Expr.Const.ofFloat(0.0f).asBool());
        assertFalse(Expr.Const.ofFloat(-0.0f).asBool());

        assertTrue(Expr.TRUE.asBool());
        assertFalse(Expr.FALSE.asBool());
    }

    @Test
    void cfgSccpFoldsTriStateMinusOneToFalseBlockAndFractionalDoubleToTrueBlock() {
        // Block 0: local 1 = -1 (INT); CondBranch(Load(Local 1, INT)) -> true: 1, false: 2
        // Block 1: write #bad = 1 -> jump 3
        // Block 2: write #good = 1 -> jump 3
        // Block 3: Exit
        StateLoc.Local locInt = new StateLoc.Local(1, ValueType.INT);
        ScoreSlot badSlot = ScoreSlot.dummyNamed("#bad", "s");
        ScoreSlot goodSlot = ScoreSlot.dummyNamed("#good", "s");

        LoweredFunction fnNeg = new LoweredFunction(
                ResourceId.of("wave1", "sccp_neg1"), FunctionKind.PLAIN, List.of(), "wave1:sccp_neg1",
                List.of(), Map.of(1, ValueType.INT), 0, 0, 0, 0, 3,
                List.of(
                        new BasicBlock(0, List.of(
                                new LoweredInst.WriteStateInst(locInt, Expr.Const.ofInt(-1), -1, false, 1),
                                new LoweredInst.CondBranch(new Expr.Load(locInt, ValueType.INT), 1, 2, false, 1)
                        )),
                        new BasicBlock(1, List.of(
                                new LoweredInst.WriteStateInst(new StateLoc.Score(badSlot), Expr.Const.ofInt(1), -1, false, 2),
                                new LoweredInst.Jump(3, 2)
                        )),
                        new BasicBlock(2, List.of(
                                new LoweredInst.WriteStateInst(new StateLoc.Score(goodSlot), Expr.Const.ofInt(1), -1, false, 3),
                                new LoweredInst.Jump(3, 3)
                        )),
                        new BasicBlock(3, List.of(new LoweredInst.ExitInst(4)))
                ),
                List.of(), false);

        CfgGraph cfgNeg = CfgGraph.build(fnNeg);
        CfgSccpPass.SccpResult resNeg = CfgSccpPass.run(fnNeg, cfgNeg, LocalSsaForm.build(fnNeg));
        assertEquals(1, resNeg.branchesFolded());
        boolean writesBad = resNeg.function().blocks().stream().flatMap(b -> b.instructions().stream())
                .anyMatch(i -> i instanceof LoweredInst.WriteStateInst ws && ws.target().equals(new StateLoc.Score(badSlot)));
        boolean writesGood = resNeg.function().blocks().stream().flatMap(b -> b.instructions().stream())
                .anyMatch(i -> i instanceof LoweredInst.WriteStateInst ws && ws.target().equals(new StateLoc.Score(goodSlot)));
        assertFalse(writesBad, "SCCP MUST fold Const(-1) branch to falseBlockId, eliminating #bad write");
        assertTrue(writesGood, "SCCP MUST keep falseBlockId (#good write) for Const(-1)");

        // Fractional DOUBLE 0.5 -> MUST fold to trueBlockId!
        StateLoc.Local locDbl = new StateLoc.Local(1, ValueType.DOUBLE);
        LoweredFunction fnDbl = new LoweredFunction(
                ResourceId.of("wave1", "sccp_half"), FunctionKind.PLAIN, List.of(), "wave1:sccp_half",
                List.of(), Map.of(1, ValueType.DOUBLE), 0, 0, 0, 0, 3,
                List.of(
                        new BasicBlock(0, List.of(
                                new LoweredInst.WriteStateInst(locDbl, Expr.Const.ofDouble(0.5), -1, false, 1),
                                new LoweredInst.CondBranch(new Expr.Load(locDbl, ValueType.DOUBLE), 1, 2, false, 1)
                        )),
                        new BasicBlock(1, List.of(
                                new LoweredInst.WriteStateInst(new StateLoc.Score(goodSlot), Expr.Const.ofInt(1), -1, false, 2),
                                new LoweredInst.Jump(3, 2)
                        )),
                        new BasicBlock(2, List.of(
                                new LoweredInst.WriteStateInst(new StateLoc.Score(badSlot), Expr.Const.ofInt(1), -1, false, 3),
                                new LoweredInst.Jump(3, 3)
                        )),
                        new BasicBlock(3, List.of(new LoweredInst.ExitInst(4)))
                ),
                List.of(), false);
        CfgGraph cfgDbl = CfgGraph.build(fnDbl);
        CfgSccpPass.SccpResult resDbl = CfgSccpPass.run(fnDbl, cfgDbl, LocalSsaForm.build(fnDbl));
        boolean dblGood = resDbl.function().blocks().stream().flatMap(b -> b.instructions().stream())
                .anyMatch(i -> i instanceof LoweredInst.WriteStateInst ws && ws.target().equals(new StateLoc.Score(goodSlot)));
        boolean dblBad = resDbl.function().blocks().stream().flatMap(b -> b.instructions().stream())
                .anyMatch(i -> i instanceof LoweredInst.WriteStateInst ws && ws.target().equals(new StateLoc.Score(badSlot)));
        assertTrue(dblGood, "SCCP MUST fold Const(0.5) branch to trueBlockId");
        assertFalse(dblBad, "SCCP MUST eliminate falseBlockId for Const(0.5)");
    }

    // =========================================================================
    // P1-6: SelectorCanonicalizePass tp quota/capture & ForEachEntity(@s) rewrite
    // =========================================================================

    @Test
    void selectorCanonicalizeSetsCountsQuotaFalseOutsideCaptureAndSkipsInsideCapture() {
        EntityRef selfScoreRef = new EntityRef.SingleSelector(SelectorPlan.parse("@s[scores={stage=1}]"));
        IrOp.Intrinsic tp = new IrOp.Intrinsic(OpRegistry.ENTITY_TELEPORT,
                List.of(Expr.Const.ofObj(selfScoreRef),
                        Expr.Const.ofDouble(0.0), Expr.Const.ofDouble(64.0), Expr.Const.ofDouble(0.0),
                        Expr.Const.ofFloat(0.0f), Expr.Const.ofFloat(0.0f), Expr.FALSE),
                -1, 1);

        // 1. Outside CaptureResult: lifts to If(..., countsQuota=false) wrapping tp @s
        IrFunction outsideFn = new IrFunction(ResourceId.of("wave1", "tp_outside"), FunctionKind.PLAIN, List.of(),
                Region.of(tp), ConstPool.EMPTY);
        // 2. Inside CaptureResult: MUST NOT lift so execute store observes tp failure result (0)!
        IrOp.CaptureResult captured = new IrOp.CaptureResult(
                StoreMode.RESULT, new StateLoc.Score(ScoreSlot.dummyNamed("#r", "stage")),
                NumericType.INT, 1.0, Region.of(tp), 2);
        IrFunction insideFn = new IrFunction(ResourceId.of("wave1", "tp_inside"), FunctionKind.PLAIN, List.of(),
                Region.of(captured), ConstPool.EMPTY);

        IrPack pack = IrPack.builder().dummyObjective("stage")
                .addFunction(outsideFn).addFunction(insideFn).build();
        IrPack opt = new SelectorCanonicalizePass().run(pack);
        IrVerifier.assertValid(opt);

        IrOp.If lifted = assertInstanceOf(IrOp.If.class, opt.function(outsideFn.id()).body().ops().get(0));
        assertFalse(lifted.countsQuota(), "Outer synthetic If around lifted tp MUST have countsQuota=false");
        IrOp.Intrinsic innerTp = assertInstanceOf(IrOp.Intrinsic.class, lifted.thenBody().ops().get(0));
        assertEquals(EntityRef.SELF, ((Expr.Const) innerTp.args().get(0)).value());

        IrOp.CaptureResult optCap = assertInstanceOf(IrOp.CaptureResult.class, opt.function(insideFn.id()).body().ops().get(0));
        IrOp.Intrinsic keptTp = assertInstanceOf(IrOp.Intrinsic.class, optCap.body().ops().get(0));
        assertEquals(OpRegistry.ENTITY_TELEPORT, keptTp.desc(),
                "tp @s[scores=...] inside CaptureResult MUST NOT be lifted to If");
        assertEquals(selfScoreRef, ((Expr.Const) keptTp.args().get(0)).value());
    }

    @Test
    void selectorCanonicalizeRewritesEntityLocalAndPreservesCtxIsolationOnForEachSelf() {
        // Case 1: Inner ForEachEntity(@s, elemLocal=2) uses EntityLocal(2) AND Load(Local(2)) with no Ctx writes ->
        // inlined cleanly AND all occurrences of local 2 are rewritten to EntityRef.SELF / Load(CTX_EXECUTOR)!
        IrOp.ForEachEntity innerClean = new IrOp.ForEachEntity(SelectorPlan.SELF, null, 2, Region.of(
                new IrOp.WriteState(StateLoc.CTX_EXECUTOR, new Expr.Load(new StateLoc.Local(2, ValueType.ENTITY), ValueType.ENTITY), false, 2),
                new IrOp.WriteState(new StateLoc.EntityField(new EntityRef.EntityLocal(2, false), EntityFieldId.NO_GRAVITY),
                        Expr.TRUE, false, 3),
                new IrOp.WriteState(new StateLoc.Local(5, ValueType.LEVEL),
                        new Expr.Query(OpRegistry.ENTITY_LEVEL,
                                List.of(new Expr.Load(new StateLoc.Local(2, ValueType.ENTITY), ValueType.ENTITY))),
                        false, 4)
        ), 2);
        IrOp.WriteState bindOuterExec = new IrOp.WriteState(
                StateLoc.CTX_EXECUTOR, new Expr.Load(new StateLoc.Local(1, ValueType.ENTITY), ValueType.ENTITY), false, 1);
        IrOp.ForEachEntity outer1 = new IrOp.ForEachEntity(SelectorPlan.parse("@e[type=armor_stand]"), null, 1,
                Region.of(bindOuterExec, innerClean), 1);
        IrFunction fnClean = new IrFunction(ResourceId.of("wave1", "self_inline_rewrite"), FunctionKind.PLAIN, List.of(),
                Region.of(outer1), ConstPool.EMPTY);

        // Case 2: Inner ForEachEntity(@s, elemLocal=2) mutates StateLoc.CTX_X without restoring ->
        // MUST NOT be eliminated because ForEachEntity isolates Ctx mutations!
        IrOp.ForEachEntity innerMutCtx = new IrOp.ForEachEntity(SelectorPlan.SELF, null, 2, Region.of(
                new IrOp.WriteState(StateLoc.CTX_EXECUTOR, new Expr.Load(new StateLoc.Local(2, ValueType.ENTITY), ValueType.ENTITY), false, 2),
                new IrOp.WriteState(StateLoc.CTX_X, Expr.Const.ofDouble(99.0), false, 3)
        ), 2);
        IrOp.ForEachEntity outer2 = new IrOp.ForEachEntity(SelectorPlan.parse("@e[type=armor_stand]"), null, 1,
                Region.of(bindOuterExec, innerMutCtx), 1);
        IrFunction fnCtx = new IrFunction(ResourceId.of("wave1", "self_ctx_isolated"), FunctionKind.PLAIN, List.of(),
                Region.of(outer2), ConstPool.EMPTY);

        IrPack pack = IrPack.builder().addFunction(fnClean).addFunction(fnCtx).build();
        IrPack opt = new SelectorCanonicalizePass().run(pack);
        IrVerifier.assertValid(opt);

        // Verify Case 1: inner ForEachEntity eliminated AND zero remaining references to local 2!
        IrOp.ForEachEntity optOuter1 = assertInstanceOf(IrOp.ForEachEntity.class, opt.function(fnClean.id()).body().ops().get(0));
        assertFalse(optOuter1.body().ops().stream().anyMatch(op -> op instanceof IrOp.ForEachEntity),
                "Clean redundant ForEachEntity(@s) should be eliminated");
        IrOp.WriteState efWrite = assertInstanceOf(IrOp.WriteState.class, optOuter1.body().ops().get(1));
        assertEquals(EntityRef.SELF, ((StateLoc.EntityField) efWrite.target()).entity(),
                "EntityLocal(2) MUST be rewritten to EntityRef.SELF");
        IrOp.WriteState dimWrite = assertInstanceOf(IrOp.WriteState.class, optOuter1.body().ops().get(2));
        Expr.Query dimQ = assertInstanceOf(Expr.Query.class, dimWrite.value());
        assertEquals(new Expr.Load(StateLoc.CTX_EXECUTOR, ValueType.ENTITY), dimQ.args().get(0),
                "Load(Local(2)) MUST be rewritten to Load(CTX_EXECUTOR)");

        // Verify Case 2: inner ForEachEntity preserved because body writes StateLoc.CTX_X!
        IrOp.ForEachEntity optOuter2 = assertInstanceOf(IrOp.ForEachEntity.class, opt.function(fnCtx.id()).body().ops().get(0));
        assertInstanceOf(IrOp.ForEachEntity.class, optOuter2.body().ops().get(1),
                "ForEachEntity(@s) whose body writes StateLoc.Ctx MUST be preserved for Ctx isolation");
    }

    // =========================================================================
    // P1-7: Layer-2 CfgLicmPass PURE_FUNC Intrinsic checks
    // =========================================================================

    @Test
    void cfgLicmPassDoesNotHoistPureFuncIntrinsicAcrossCtxWriteOrConditionalBranch() {
        // 1. PURE_FUNC ANCHOR_EYE_OFFSET reads CTX_EXECUTOR; loop mutates CTX_EXECUTOR -> MUST NOT hoist!
        IrOp.Intrinsic resolveEnt = new IrOp.Intrinsic(
                OpRegistry.RESOLVE_ENTITY,
                List.of(Expr.Const.ofObj(new EntityRef.SingleSelector(SelectorPlan.parse("@e[limit=1]")))),
                1, 1);
        IrOp.Intrinsic eyeOffset = new IrOp.Intrinsic(
                OpRegistry.ANCHOR_EYE_OFFSET, List.of(Expr.Const.ofInt(AnchorKind.EYES.flagBit())), 10, 3);
        IrOp.Loop loopMutExec = new IrOp.Loop(Region.of(
                resolveEnt,
                new IrOp.WriteState(StateLoc.CTX_EXECUTOR, new Expr.Load(new StateLoc.Local(1, ValueType.ENTITY), ValueType.ENTITY), false, 2),
                eyeOffset,
                new IrOp.WriteState(StateLoc.CTX_Y, new Expr.Load(new StateLoc.Local(10, ValueType.DOUBLE), ValueType.DOUBLE), false, 4),
                new IrOp.LoopControl(IrOp.ControlKind.BREAK, 5)
        ), 1, false, 1);
        IrFunction fnCtxConflict = new IrFunction(ResourceId.of("wave1", "licm_ctx_conflict"), FunctionKind.PLAIN, List.of(),
                Region.of(loopMutExec), ConstPool.EMPTY);

        // 2. PURE_FUNC PRED_DAY_TIME inside conditional If (guaranteedEntry == false) -> MUST NOT hoist!
        IrOp.Intrinsic dayTimeCond = new IrOp.Intrinsic(OpRegistry.PRED_DAY_TIME, List.of(Expr.Const.ofObj(24000L)), 11, 3);
        IrOp.Loop loopCond = new IrOp.Loop(Region.of(
                new IrOp.If(new Expr.HasState(new StateLoc.Score(ScoreSlot.dummyNamed("#cond", "s"))),
                        Region.of(dayTimeCond), Region.EMPTY, false, 2),
                new IrOp.LoopControl(IrOp.ControlKind.BREAK, 4)
        ), 1, false, 1);
        IrFunction fnCond = new IrFunction(ResourceId.of("wave1", "licm_cond_intr"), FunctionKind.PLAIN, List.of(),
                Region.of(loopCond), ConstPool.EMPTY);

        // 3. PURE_FUNC PRED_DAY_TIME at top of a real natural Loop with invariant world globals -> DOES hoist!
        IrOp.Intrinsic dayTimeInv = new IrOp.Intrinsic(OpRegistry.PRED_DAY_TIME, List.of(Expr.Const.ofObj(24000L)), 12, 2);
        StateLoc.Score idxLoc = new StateLoc.Score(ScoreSlot.dummyNamed("#i", "s"));
        IrOp.Loop loopInv = new IrOp.Loop(Region.of(
                dayTimeInv,
                new IrOp.WriteState(new StateLoc.Score(ScoreSlot.dummyNamed("#t", "s")),
                        new Expr.Load(new StateLoc.Local(12, ValueType.INT), ValueType.INT), false, 3),
                new IrOp.WriteState(idxLoc, Expr.add(new Expr.Load(idxLoc, ValueType.INT), Expr.ONE_INT, ValueType.INT), false, 4),
                new IrOp.If(new Expr.Binary(Expr.BinaryOp.LT, new Expr.Load(idxLoc, ValueType.INT), Expr.Const.ofInt(10), ValueType.BOOL),
                        Region.of(new IrOp.LoopControl(IrOp.ControlKind.CONTINUE, 5)),
                        Region.of(new IrOp.LoopControl(IrOp.ControlKind.BREAK, 5)),
                        false, 5)
        ), 1, false, 1);
        IrFunction fnInv = new IrFunction(ResourceId.of("wave1", "licm_valid_intr"), FunctionKind.PLAIN, List.of(),
                Region.of(loopInv), ConstPool.EMPTY);

        IrPack pack = IrPack.builder().dummyObjective("s")
                .addFunction(fnCtxConflict).addFunction(fnCond).addFunction(fnInv).build();
        EffectAnalyzer ea = new EffectAnalyzer(pack);
        SemanticToCfgLowerer rawLowerer = new SemanticToCfgLowerer(false, false, false);

        assertEquals(0, CfgLicmPass.run(rawLowerer.lower(fnCtxConflict, pack), pack, ea).hoistedCount(),
                "CfgLicmPass MUST NOT hoist ANCHOR_EYE_OFFSET out of loop that writes CTX_EXECUTOR");
        assertEquals(0, CfgLicmPass.run(rawLowerer.lower(fnCond, pack), pack, ea).hoistedCount(),
                "CfgLicmPass MUST NOT hoist PURE_FUNC Intrinsic from inside conditional branch");
        assertTrue(CfgLicmPass.run(rawLowerer.lower(fnInv, pack), pack, ea).hoistedCount() >= 1,
                "Invariant top-level PURE_FUNC Intrinsic MUST hoist into preheader");
    }

    // =========================================================================
    // P1-8: SwitchFormationPass rejects arms mutating StateLoc.Local
    // =========================================================================

    @Test
    void switchFormationRejectsArmsWritingScrutineeOrOuterGuardLocal() {
        StateLoc.Local kLoc = new StateLoc.Local(7, ValueType.INT);
        Expr loadK = new Expr.Load(kLoc, ValueType.INT);
        ScoreSlot out = ScoreSlot.dummyNamed("#out", "s");

        // Arm 1 mutates Local(7) = 2 so Arm 2 MUST also execute in sequence (NOT mutually exclusive Switch!)
        Region seqIfs = Region.of(
                new IrOp.If(Expr.eq(loadK, Expr.Const.ofInt(1)), Region.of(
                        new IrOp.WriteState(kLoc, Expr.Const.ofInt(2), false, 1),
                        new IrOp.WriteState(new StateLoc.Score(out), Expr.Const.ofInt(10), false, 2)
                ), Region.EMPTY, false, 1),
                new IrOp.If(Expr.eq(loadK, Expr.Const.ofInt(2)), Region.of(
                        new IrOp.WriteState(new StateLoc.Score(out), Expr.Const.ofInt(20), false, 3)
                ), Region.EMPTY, false, 3),
                new IrOp.If(Expr.eq(loadK, Expr.Const.ofInt(3)), Region.of(
                        new IrOp.WriteState(new StateLoc.Score(out), Expr.Const.ofInt(30), false, 4)
                ), Region.EMPTY, false, 4)
        );
        IrFunction fnMutLocal = new IrFunction(ResourceId.of("wave1", "sw_mut_local"), FunctionKind.PLAIN, List.of(),
                seqIfs, ConstPool.EMPTY);

        // Outer guard reads Local(8); Arm 1 mutates Local(8) -> MUST NOT factor outer guard into Switch!
        StateLoc.Local flagLoc = new StateLoc.Local(8, ValueType.BOOL);
        Expr loadFlag = new Expr.Load(flagLoc, ValueType.BOOL);
        ScoreSlot sel = ScoreSlot.dummyNamed("#sel", "s");
        Expr loadSel = new Expr.Load(new StateLoc.Score(sel), ValueType.INT);
        Region guardedIfs = Region.of(
                new IrOp.If(loadFlag, Region.of(new IrOp.If(Expr.eq(loadSel, Expr.Const.ofInt(1)), Region.of(
                        new IrOp.WriteState(flagLoc, Expr.FALSE, false, 1)
                ), Region.EMPTY, false, 1)), Region.EMPTY, false, 1),
                new IrOp.If(loadFlag, Region.of(new IrOp.If(Expr.eq(loadSel, Expr.Const.ofInt(2)), Region.of(
                        new IrOp.WriteState(new StateLoc.Score(out), Expr.Const.ofInt(2), false, 2)
                ), Region.EMPTY, false, 2)), Region.EMPTY, false, 2),
                new IrOp.If(loadFlag, Region.of(new IrOp.If(Expr.eq(loadSel, Expr.Const.ofInt(3)), Region.of(
                        new IrOp.WriteState(new StateLoc.Score(out), Expr.Const.ofInt(3), false, 3)
                ), Region.EMPTY, false, 3)), Region.EMPTY, false, 3)
        );
        IrFunction fnMutOuter = new IrFunction(ResourceId.of("wave1", "sw_mut_outer_local"), FunctionKind.PLAIN, List.of(),
                guardedIfs, ConstPool.EMPTY);

        IrPack pack = IrPack.builder().dummyObjective("s").addFunction(fnMutLocal).addFunction(fnMutOuter).build();
        IrPack opt = new SwitchFormationPass().run(pack);

        assertFalse(opt.function(fnMutLocal.id()).body().ops().stream().anyMatch(op -> op instanceof IrOp.Switch),
                "SwitchFormationPass MUST NOT fold Ifs when an arm writes scrutinee Local");
        assertEquals(3, opt.function(fnMutOuter.id()).body().ops().size(),
                "SwitchFormationPass MUST NOT factor outer guard when an arm writes outer guard Local");
    }

    // =========================================================================
    // P0-5: Mem2RegAndDsePass wildcard *, selector/query/NBT score reads, strictQuota
    // =========================================================================

    @Test
    void mem2RegDsePreservesDummyScoreBeforeWildcardSelectorQueryAndNbtReads() {
        ScoreSlot flag = ScoreSlot.dummyNamed("#flag", "obj");
        ScoreSlot out = ScoreSlot.dummyNamed("#out", "other");
        ScoreSlot wildcard = new ScoreSlot(new ScoreHolder.Named("*"), "obj", true);

        // 1. Wildcard `*` score read between two `#flag` writes
        IrFunction fnWild = new IrFunction(ResourceId.of("wave1", "dse_wild"), FunctionKind.PLAIN, List.of(),
                Region.of(
                        new IrOp.WriteState(new StateLoc.Score(flag), Expr.Const.ofInt(1), false, 1),
                        new IrOp.WriteState(new StateLoc.Score(out), new Expr.Load(new StateLoc.Score(wildcard), ValueType.INT), false, 2),
                        new IrOp.WriteState(new StateLoc.Score(flag), Expr.Const.ofInt(0), false, 3)
                ), ConstPool.EMPTY);

        // 2. WriteState target SingleSelector `@e[scores={obj=1},limit=1]` between two `#flag` writes
        EntityRef selTarget = new EntityRef.SingleSelector(SelectorPlan.parse("@e[scores={obj=1},limit=1]"));
        IrFunction fnTargetSel = new IrFunction(ResourceId.of("wave1", "dse_target_sel"), FunctionKind.PLAIN, List.of(),
                Region.of(
                        new IrOp.WriteState(new StateLoc.Score(flag), Expr.Const.ofInt(1), false, 1),
                        new IrOp.WriteState(new StateLoc.EntityField(selTarget, EntityFieldId.NO_GRAVITY), Expr.TRUE, false, 2),
                        new IrOp.WriteState(new StateLoc.Score(flag), Expr.Const.ofInt(0), false, 3)
                ), ConstPool.EMPTY);

        // 3. Expr.Query(ENTITY_COUNT, @e[scores={obj=1}]) between two `#flag` writes
        IrFunction fnEntCount = new IrFunction(ResourceId.of("wave1", "dse_ent_count"), FunctionKind.PLAIN, List.of(),
                Region.of(
                        new IrOp.WriteState(new StateLoc.Score(flag), Expr.Const.ofInt(1), false, 1),
                        new IrOp.WriteState(new StateLoc.Score(out),
                                new Expr.Query(OpRegistry.ENTITY_COUNT, List.of(Expr.Const.ofObj(SelectorPlan.parse("@e[scores={obj=1}]")))),
                                false, 2),
                        new IrOp.WriteState(new StateLoc.Score(flag), Expr.Const.ofInt(0), false, 3)
                ), ConstPool.EMPTY);

        // 4. Expr.Query(SCORE_MATCHES_CHECK, #flag, "obj", 1..1) between two `#flag` writes
        IrFunction fnScoreCheck = new IrFunction(ResourceId.of("wave1", "dse_score_check"), FunctionKind.PLAIN, List.of(),
                Region.of(
                        new IrOp.WriteState(new StateLoc.Score(flag), Expr.Const.ofInt(1), false, 1),
                        new IrOp.WriteState(new StateLoc.Score(out),
                                new Expr.Query(OpRegistry.SCORE_MATCHES_CHECK, List.of(
                                        Expr.Const.ofObj(flag.holder()), Expr.Const.ofString("obj"), Expr.Const.ofObj(ScoreRange.exact(1)))),
                                false, 2),
                        new IrOp.WriteState(new StateLoc.Score(flag), Expr.Const.ofInt(0), false, 3)
                ), ConstPool.EMPTY);

        // 5. Expr.NbtTemplate(FromEntity(@e[scores={obj=1},limit=1], Health)) between two `#flag` writes
        IrFunction fnNbt = new IrFunction(ResourceId.of("wave1", "dse_nbt_sel"), FunctionKind.PLAIN, List.of(),
                Region.of(
                        new IrOp.WriteState(new StateLoc.Score(flag), Expr.Const.ofInt(1), false, 1),
                        new IrOp.WriteState(new StateLoc.Storage(ResourceId.of("ns", "s"), CompiledPath.parse("hp")),
                                new Expr.NbtTemplate(new NbtValueExpr.FromEntity(selTarget, CompiledPath.parse("Health"))),
                                false, 2),
                        new IrOp.WriteState(new StateLoc.Score(flag), Expr.Const.ofInt(0), false, 3)
                ), ConstPool.EMPTY);

        IrPack pack = IrPack.builder().dummyObjective("obj").dummyObjective("other")
                .addFunction(fnWild).addFunction(fnTargetSel).addFunction(fnEntCount)
                .addFunction(fnScoreCheck).addFunction(fnNbt).build();
        EffectAnalyzer ea = new EffectAnalyzer(pack);
        ContextLivenessAnalysis cl = new ContextLivenessAnalysis(pack, ea);
        SemanticToCfgLowerer rawLowerer = new SemanticToCfgLowerer(false, false, false);

        for (IrFunction fn : List.of(fnWild, fnTargetSel, fnEntCount, fnScoreCheck, fnNbt)) {
            LoweredFunction dse = CfgDsePass.run(rawLowerer.lower(fn, pack), pack, ea, cl).function();
            IrVerifier.assertValid(dse);
            long flagWrites = dse.blocks().stream()
                    .flatMap(b -> b.instructions().stream())
                    .filter(i -> i instanceof LoweredInst.WriteStateInst ws && ws.target().equals(new StateLoc.Score(flag)))
                    .count();
            assertEquals(2, flagWrites, "CfgDsePass MUST preserve earlier #flag write in " + fn.id());
        }
    }

    @Test
    void cfgDseStrictQuotaPreservesCountsQuotaScoreAndEntityWrites() {
        ScoreSlot phase = ScoreSlot.dummyNamed("#phase", "obj");
        ScoreSlot step = ScoreSlot.dummyNamed("#step", "obj");
        StateLoc.EntityField noGrav = new StateLoc.EntityField(EntityRef.SELF, EntityFieldId.NO_GRAVITY);

        IrFunction fnQuota = new IrFunction(ResourceId.of("wave1", "dse_strict_quota"), FunctionKind.PLAIN, List.of(),
                Region.of(
                        new IrOp.WriteState(new StateLoc.Score(phase), Expr.Const.ofInt(1), true, 1),
                        new IrOp.WriteState(new StateLoc.Score(step), Expr.Const.ofInt(10), true, 2),
                        new IrOp.WriteState(new StateLoc.Score(phase), Expr.Const.ofInt(99), true, 3),
                        new IrOp.WriteState(noGrav, Expr.TRUE, true, 4),
                        new IrOp.WriteState(noGrav, Expr.FALSE, true, 5)
                ), ConstPool.EMPTY);

        IrFunction fnNonQuota = new IrFunction(ResourceId.of("wave1", "dse_non_quota"), FunctionKind.PLAIN, List.of(),
                Region.of(
                        new IrOp.WriteState(new StateLoc.Score(phase), Expr.Const.ofInt(1), false, 1),
                        new IrOp.WriteState(new StateLoc.Score(phase), Expr.Const.ofInt(2), false, 2)
                ), ConstPool.EMPTY);

        IrPack pack = IrPack.builder().dummyObjective("obj")
                .addFunction(fnQuota).addFunction(fnNonQuota).build();

        // strictQuota = true: preserves ALL countsQuota=true writes (no lost state or quota drift on bailout!)
        LoweredFunction strictQuotaLf = new SemanticToCfgLowerer(true, true, true, true).lower(fnQuota, pack);
        IrVerifier.assertValid(strictQuotaLf);
        assertEquals(2, strictQuotaLf.blocks().stream().flatMap(b -> b.instructions().stream())
                        .filter(i -> i instanceof LoweredInst.WriteStateInst ws && ws.target().equals(new StateLoc.Score(phase))).count(),
                "strictQuota=true MUST preserve overwritten countsQuota=true Score writes");
        assertEquals(2, strictQuotaLf.blocks().stream().flatMap(b -> b.instructions().stream())
                        .filter(i -> i instanceof LoweredInst.WriteStateInst ws && ws.target().equals(noGrav)).count(),
                "strictQuota=true MUST preserve overwritten countsQuota=true EntityField writes");
        LoweredFunction strictNonQuotaLf = new SemanticToCfgLowerer(true, true, true, true).lower(fnNonQuota, pack);
        assertEquals(1, strictNonQuotaLf.blocks().stream().flatMap(b -> b.instructions().stream())
                        .filter(i -> i instanceof LoweredInst.WriteStateInst ws && ws.target().equals(new StateLoc.Score(phase))).count(),
                "strictQuota=true may still eliminate overwritten countsQuota=false writes");

        // strictQuota = false (default): eliminates overwritten Score and EntityField writes
        LoweredFunction relaxedLf = new SemanticToCfgLowerer(true, true, true, false).lower(fnQuota, pack);
        assertEquals(1, relaxedLf.blocks().stream().flatMap(b -> b.instructions().stream())
                        .filter(i -> i instanceof LoweredInst.WriteStateInst ws && ws.target().equals(new StateLoc.Score(phase))).count(),
                "Default strictQuota=false eliminates overwritten dummy Score write");
        assertEquals(1, relaxedLf.blocks().stream().flatMap(b -> b.instructions().stream())
                        .filter(i -> i instanceof LoweredInst.WriteStateInst ws && ws.target().equals(noGrav)).count(),
                "Default strictQuota=false eliminates overwritten EntityField write");
    }
}
