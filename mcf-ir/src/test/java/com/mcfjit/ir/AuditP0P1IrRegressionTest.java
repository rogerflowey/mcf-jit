package com.mcfjit.ir;

import com.mcfjit.ir.analysis.*;
import com.mcfjit.ir.lower.*;
import com.mcfjit.ir.lower.opt.*;
import com.mcfjit.ir.model.*;
import com.mcfjit.ir.parser.McFunctionParser;
import com.mcfjit.ir.parser.PredicateLowerer;
import com.mcfjit.ir.lower.PromotedSlotAnalyzer;
import com.mcfjit.ir.verify.IrVerifier;
import org.junit.jupiter.api.Test;

import java.util.*;
import java.util.concurrent.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Targeted regression suite covering every P0 and P1 audit finding fixed in {@code mcf-ir/}.
 */
final class AuditP0P1IrRegressionTest {

    // =========================================================================
    // Item 1: CfgDsePass (EntityField DSE + Score DSE)
    // =========================================================================

    @Test
    void cfgDseNeverEliminatesSingleSelectorOrMacroEntityFieldWrites() {
        EntityRef randomPlayer = new EntityRef.SingleSelector(SelectorPlan.parse("@r"));
        EntityRef macroEnt = new EntityRef.MacroEntity("target");
        IrFunction fn = new IrFunction(ResourceId.parse("audit:dse_ent_ref"), FunctionKind.STRUCTURED_MACRO,
                List.of(new MacroParamSchema("target", MacroParamSchema.MacroParamType.STRING)),
                Region.of(
                        new IrOp.WriteState(new StateLoc.EntityField(randomPlayer, EntityFieldId.POS_X), Expr.Const.ofDouble(1.0), false, 1),
                        new IrOp.WriteState(new StateLoc.EntityField(randomPlayer, EntityFieldId.POS_X), Expr.Const.ofDouble(2.0), false, 2),
                        new IrOp.WriteState(new StateLoc.EntityField(macroEnt, EntityFieldId.POS_Y), Expr.Const.ofDouble(3.0), false, 3),
                        new IrOp.WriteState(new StateLoc.EntityField(macroEnt, EntityFieldId.POS_Y), Expr.Const.ofDouble(4.0), false, 4)
                ), ConstPool.EMPTY);
        IrPack pack = IrPack.builder().addFunction(fn).build();
        LoweredFunction raw = new SemanticToCfgLowerer(false).lower(fn, pack);
        CfgDsePass.DseResult res = CfgDsePass.run(raw, pack, new EffectAnalyzer(pack), new ContextLivenessAnalysis(pack, new EffectAnalyzer(pack)));
        IrVerifier.assertValid(res.function());

        long efWrites = countInsts(res.function(), i -> i instanceof LoweredInst.WriteStateInst ws && ws.target() instanceof StateLoc.EntityField);
        assertEquals(4, efWrites, "SingleSelector (@r) and MacroEntity field writes MUST NOT be eliminated by EntityField DSE");
    }

    @Test
    void cfgDseSelfReadingEntityFieldWriteDoesNotKillPriorWrite() {
        StateLoc.EntityField selfX = new StateLoc.EntityField(EntityRef.SELF, EntityFieldId.POS_X);
        IrFunction fn = new IrFunction(ResourceId.parse("audit:dse_self_read"), FunctionKind.PLAIN, List.of(),
                Region.of(
                        new IrOp.WriteState(selfX, Expr.Const.ofDouble(10.0), false, 1),
                        new IrOp.WriteState(selfX, Expr.add(new Expr.Load(selfX, ValueType.DOUBLE), Expr.Const.ofDouble(1.0), ValueType.DOUBLE), false, 2)
                ), ConstPool.EMPTY);
        IrPack pack = IrPack.builder().addFunction(fn).build();
        LoweredFunction raw = new SemanticToCfgLowerer(false).lower(fn, pack);
        EffectAnalyzer ea = new EffectAnalyzer(pack);
        CfgDsePass.DseResult res = CfgDsePass.run(raw, pack, ea, new ContextLivenessAnalysis(pack, ea));
        IrVerifier.assertValid(res.function());

        long efWrites = countInsts(res.function(), i -> i instanceof LoweredInst.WriteStateInst ws && ws.target().equals(selfX));
        assertEquals(2, efWrites, "Self.POS_X = Self.POS_X + 1 MUST preserve earlier Self.POS_X = 10.0 write");
    }

    @Test
    void cfgDseClearsOverwrittenEntityMasksOnReadsExecutorRebindsLocalWritesAndQuotaChecks() {
        StateLoc.EntityField selfX = new StateLoc.EntityField(EntityRef.SELF, EntityFieldId.POS_X);
        StateLoc.Local tmp = new StateLoc.Local(10, ValueType.DOUBLE);
        ScoreSlot outScore = ScoreSlot.dummyNamed("#out", "s");

        // 1. Intermediate WriteState(Local, Load(Self.POS_X)) used later -> must preserve first POS_X write!
        IrFunction fnReadLocal = new IrFunction(ResourceId.parse("audit:dse_read_loc"), FunctionKind.PLAIN, List.of(),
                Region.of(
                        new IrOp.WriteState(selfX, Expr.Const.ofDouble(1.0), false, 1),
                        new IrOp.WriteState(tmp, new Expr.Load(selfX, ValueType.DOUBLE), false, 2),
                        new IrOp.WriteState(selfX, Expr.Const.ofDouble(2.0), false, 3),
                        new IrOp.WriteState(new StateLoc.Score(outScore), new Expr.Unary(Expr.UnaryOp.TO_INT, new Expr.Load(tmp, ValueType.DOUBLE), ValueType.INT), false, 4)
                ), ConstPool.EMPTY);
        IrPack p1 = IrPack.builder().dummyObjective("s").addFunction(fnReadLocal).build();
        LoweredFunction l1 = new SemanticToCfgLowerer(false).lower(fnReadLocal, p1);
        EffectAnalyzer ea1 = new EffectAnalyzer(p1);
        CfgDsePass.DseResult r1 = CfgDsePass.run(l1, p1, ea1, new ContextLivenessAnalysis(p1, ea1));
        assertEquals(2, countInsts(r1.function(), i -> i instanceof LoweredInst.WriteStateInst ws && ws.target().equals(selfX)),
                "Live Local read of Self.POS_X MUST preserve earlier Self.POS_X write");

        // 2. Intermediate QuotaCheck (strictOnly=true) between two Self.POS_X writes -> must preserve both!
        IrFunction fnQuota = new IrFunction(ResourceId.parse("audit:dse_quota_ef"), FunctionKind.PLAIN, List.of(),
                Region.of(
                        new IrOp.WriteState(selfX, Expr.Const.ofDouble(1.0), false, 1),
                        new IrOp.WriteState(selfX, Expr.Const.ofDouble(2.0), true, 2) // emits strictOnly QuotaCheck before write!
                ), ConstPool.EMPTY);
        IrPack p2 = IrPack.builder().addFunction(fnQuota).build();
        LoweredFunction l2 = new SemanticToCfgLowerer(false).withStrictQuota(true).lower(fnQuota, p2);
        EffectAnalyzer ea2 = new EffectAnalyzer(p2);
        CfgDsePass.DseResult r2 = CfgDsePass.run(l2, p2, ea2, new ContextLivenessAnalysis(p2, ea2));
        assertEquals(2, countInsts(r2.function(), i -> i instanceof LoweredInst.WriteStateInst ws && ws.target().equals(selfX)),
                "strictOnly QuotaCheck MUST clear overwrittenEntityMasks and preserve earlier EntityField write");

        // 3. Intermediate CtxRestore(CTX_EXECUTOR_MASK) between two Self.POS_X writes -> must preserve both!
        List<BasicBlock> blocks = List.of(
                new BasicBlock(0, List.of(
                        new LoweredInst.CtxSave(0, StateLoc.CTX_EXECUTOR_MASK, 1),
                        new LoweredInst.WriteStateInst(selfX, Expr.Const.ofDouble(1.0), -1, false, 2),
                        new LoweredInst.CtxRestore(0, StateLoc.CTX_EXECUTOR_MASK, 3),
                        new LoweredInst.WriteStateInst(selfX, Expr.Const.ofDouble(2.0), -1, false, 4),
                        new LoweredInst.Jump(1, 5)
                )),
                new BasicBlock(1, List.of(new LoweredInst.ExitInst(5)))
        );
        LoweredFunction manualFn = new LoweredFunction(ResourceId.parse("audit:dse_ctx_restore"), FunctionKind.PLAIN,
                List.of(), "", List.of(), Map.of(), 1, 0, 0, StateLoc.CTX_ALL_MASK, 1, blocks, List.of(), false);
        CfgDsePass.DseResult r3 = CfgDsePass.run(manualFn, null, null, null);
        assertEquals(2, countInsts(r3.function(), i -> i instanceof LoweredInst.WriteStateInst ws && ws.target().equals(selfX)),
                "CtxRestore(CTX_EXECUTOR_MASK) MUST preserve earlier Self.POS_X write");
    }

    @Test
    void cfgDseScoreKillsOnNonNamedWriteTargetsAndStrictOnlyQuotaCheck() {
        ScoreSlot slotA = ScoreSlot.dummyNamed("#a", "s");
        EntityRef scoreFilteredSel = new EntityRef.SingleSelector(SelectorPlan.parse("@e[scores={s=1},limit=1]"));

        // 1. EntityTag target with selector reading objective `s` MUST preserve first write to #a.s!
        IrFunction fnSelTarget = new IrFunction(ResourceId.parse("audit:dse_score_sel_target"), FunctionKind.PLAIN, List.of(),
                Region.of(
                        new IrOp.WriteState(new StateLoc.Score(slotA), Expr.ONE_INT, false, 1),
                        new IrOp.WriteState(new StateLoc.EntityTag(scoreFilteredSel, "hit"), Expr.TRUE, false, 2),
                        new IrOp.WriteState(new StateLoc.Score(slotA), Expr.Const.ofInt(2), false, 3)
                ), ConstPool.EMPTY);
        IrPack p1 = IrPack.builder().dummyObjective("s").addFunction(fnSelTarget).build();
        LoweredFunction l1 = new SemanticToCfgLowerer(false).lower(fnSelTarget, p1);
        EffectAnalyzer ea1 = new EffectAnalyzer(p1);
        CfgDsePass.DseResult r1 = CfgDsePass.run(l1, p1, ea1, new ContextLivenessAnalysis(p1, ea1));
        assertEquals(2, countInsts(r1.function(), i -> i instanceof LoweredInst.WriteStateInst ws && ws.target().equals(new StateLoc.Score(slotA))),
                "EntityTag target whose selector reads scores={s=1} MUST kill mustOverwritten for #a.s");

        // 2. strictOnly QuotaCheck between two score writes MUST preserve both!
        IrFunction fnStrictQuota = new IrFunction(ResourceId.parse("audit:dse_score_quota"), FunctionKind.PLAIN, List.of(),
                Region.of(
                        new IrOp.WriteState(new StateLoc.Score(slotA), Expr.ONE_INT, false, 1),
                        new IrOp.WriteState(new StateLoc.Score(slotA), Expr.Const.ofInt(2), true, 2) // strictOnly QuotaCheck!
                ), ConstPool.EMPTY);
        IrPack p2 = IrPack.builder().dummyObjective("s").addFunction(fnStrictQuota).build();
        LoweredFunction l2 = new SemanticToCfgLowerer(false).withStrictQuota(true).lower(fnStrictQuota, p2);
        EffectAnalyzer ea2 = new EffectAnalyzer(p2);
        CfgDsePass.DseResult r2 = CfgDsePass.run(l2, p2, ea2, new ContextLivenessAnalysis(p2, ea2));
        assertEquals(2, countInsts(r2.function(), i -> i instanceof LoweredInst.WriteStateInst ws && ws.target().equals(new StateLoc.Score(slotA))),
                "strictOnly QuotaCheck MUST clear mustOverwritten for scores");
    }

    // =========================================================================
    // Item 2: CfgGvnCsePass + OpRegistry.PRED_PLAYER_GAMEMODE
    // =========================================================================

    @Test
    void cfgGvnSiblingBranchesNeverLeakMaterializedLocals() {
        StateLoc.Local a = new StateLoc.Local(0, ValueType.INT);
        StateLoc.Local b = new StateLoc.Local(1, ValueType.INT);
        ScoreSlot flag = ScoreSlot.dummyNamed("#flag", "s");
        ScoreSlot out1 = ScoreSlot.dummyNamed("#o1", "s");
        ScoreSlot out2 = ScoreSlot.dummyNamed("#o2", "s");
        Expr sum = Expr.add(new Expr.Load(a, ValueType.INT), new Expr.Load(b, ValueType.INT), ValueType.INT);

        IrFunction fn = new IrFunction(ResourceId.parse("audit:gvn_sibling"), FunctionKind.PLAIN, List.of(),
                Region.of(
                        new IrOp.WriteState(a, Expr.Const.ofInt(3), false, 1),
                        new IrOp.WriteState(b, Expr.Const.ofInt(4), false, 2),
                        new IrOp.If(new Expr.HasState(new StateLoc.Score(flag)),
                                Region.of(
                                        new IrOp.WriteState(new StateLoc.Score(out1), sum, false, 3),
                                        new IrOp.WriteState(new StateLoc.Score(out2), sum, false, 4)),
                                Region.of(
                                        new IrOp.WriteState(new StateLoc.Score(out1), sum, false, 5),
                                        new IrOp.WriteState(new StateLoc.Score(out2), sum, false, 6)),
                                false, 3)
                ), ConstPool.EMPTY);
        IrPack pack = IrPack.builder().dummyObjective("s").addFunction(fn).build();
        LoweredFunction raw = new SemanticToCfgLowerer(false).lower(fn, pack);

        CfgSsaOptimizer.Result res = CfgSsaOptimizer.optimize(raw, pack, new AnalysisManager(),
                new CfgSsaOptimizer.Options(false, true, false, false, false, true));
        assertTrue(res.gvnEliminatedExprs() >= 2, "Both sibling branches should CSE locally with distinct fresh locals");
        IrVerifier.assertValid(res.function());
    }

    @Test
    void cfgGvnNestedCseBothOrdersAvoidDuplicateMaterialization() {
        StateLoc.Local a = new StateLoc.Local(0, ValueType.INT);
        StateLoc.Local b = new StateLoc.Local(1, ValueType.INT);
        StateLoc.Local c = new StateLoc.Local(2, ValueType.INT);
        ScoreSlot s0 = ScoreSlot.dummyNamed("#s0", "s");
        ScoreSlot s1 = ScoreSlot.dummyNamed("#s1", "s");
        ScoreSlot s2 = ScoreSlot.dummyNamed("#s2", "s");

        Expr inner = Expr.mul(new Expr.Load(a, ValueType.INT), new Expr.Load(b, ValueType.INT), ValueType.INT);
        Expr outer = Expr.add(inner, new Expr.Load(c, ValueType.INT), ValueType.INT);

        // Order A: inner CSE'd first, then outer CSE'd second
        IrFunction innerFirst = new IrFunction(ResourceId.parse("audit:gvn_nested_in"), FunctionKind.PLAIN, List.of(),
                Region.of(
                        new IrOp.WriteState(a, Expr.Const.ofInt(2), false, 1),
                        new IrOp.WriteState(b, Expr.Const.ofInt(3), false, 2),
                        new IrOp.WriteState(c, Expr.Const.ofInt(5), false, 3),
                        new IrOp.WriteState(new StateLoc.Score(s0), outer, false, 4),
                        new IrOp.WriteState(new StateLoc.Score(s1), inner, false, 5),
                        new IrOp.WriteState(new StateLoc.Score(s2), outer, false, 6)
                ), ConstPool.EMPTY);

        // Order B: outer CSE'd first, then inner CSE'd second
        IrFunction outerFirst = new IrFunction(ResourceId.parse("audit:gvn_nested_out"), FunctionKind.PLAIN, List.of(),
                Region.of(
                        new IrOp.WriteState(a, Expr.Const.ofInt(2), false, 1),
                        new IrOp.WriteState(b, Expr.Const.ofInt(3), false, 2),
                        new IrOp.WriteState(c, Expr.Const.ofInt(5), false, 3),
                        new IrOp.WriteState(new StateLoc.Score(s0), outer, false, 4),
                        new IrOp.WriteState(new StateLoc.Score(s1), outer, false, 5),
                        new IrOp.WriteState(new StateLoc.Score(s2), inner, false, 6)
                ), ConstPool.EMPTY);

        IrPack pack = IrPack.builder().dummyObjective("s").addFunction(innerFirst).addFunction(outerFirst).build();
        SemanticToCfgLowerer lowerer = new SemanticToCfgLowerer(false);

        for (IrFunction fn : List.of(innerFirst, outerFirst)) {
            CfgSsaOptimizer.Result res = CfgSsaOptimizer.optimize(lowerer.lower(fn, pack), pack, new AnalysisManager(),
                    new CfgSsaOptimizer.Options(false, true, false, false, false, true));
            IrVerifier.assertValid(res.function());
            int mulCount = countExprs(res.function(), e -> e instanceof Expr.Binary bin && bin.op() == Expr.BinaryOp.MUL);
            int addCount = countExprs(res.function(), e -> e instanceof Expr.Binary bin && bin.op() == Expr.BinaryOp.ADD);
            assertEquals(1, mulCount, fn.id() + ": MUL must be evaluated exactly ONCE (no duplicate materialization!)");
            assertEquals(1, addCount, fn.id() + ": ADD must be evaluated exactly ONCE (no duplicate materialization!)");
        }
    }

    @Test
    void cfgGvnRespectsGamemodeMaskShortCircuitRhsDynamicDivModAndNonCountingEntityCount() {
        // 1. OpRegistry.PRED_PLAYER_GAMEMODE must read EntityFieldId.GAMEMODE.bitMask()
        EffectSummary gmEff = OpRegistry.PRED_PLAYER_GAMEMODE.computeEffect(List.of(Expr.Const.ofInt(1)), null);
        assertEquals(EntityFieldId.GAMEMODE.bitMask(), gmEff.entities().readFieldMask(),
                "PRED_PLAYER_GAMEMODE must report EntityFieldId.GAMEMODE.bitMask()");
        EffectSummary gmWrite = new EffectSummary(StateLoc.CTX_EXECUTOR_MASK, 0, ScoreEffect.NONE, StorageEffect.NONE,
                EntityEffect.writeFields(-1L, EntityFieldId.GAMEMODE.bitMask(), false), false, false, false, false);
        assertTrue(gmEff.conflictsWith(gmWrite), "PRED_PLAYER_GAMEMODE must conflict with GAMEMODE writes");

        // 2. Short-circuit AND RHS must NOT be hoisted/CSE'd into enclosing block; dynamic FLOOR_DIV must NOT be CSE'd
        StateLoc.Local a = new StateLoc.Local(0, ValueType.INT);
        StateLoc.Local b = new StateLoc.Local(1, ValueType.INT);
        ScoreSlot s1 = ScoreSlot.dummyNamed("#s1", "s");
        ScoreSlot s2 = ScoreSlot.dummyNamed("#s2", "s");
        Expr rhsMul = Expr.mul(new Expr.Load(a, ValueType.INT), new Expr.Load(b, ValueType.INT), ValueType.INT);
        Expr dynDiv = new Expr.Binary(Expr.BinaryOp.FLOOR_DIV, new Expr.Load(a, ValueType.INT), new Expr.Load(b, ValueType.INT), ValueType.INT);

        IrFunction fnScAndDiv = new IrFunction(ResourceId.parse("audit:gvn_sc_div"), FunctionKind.PLAIN, List.of(),
                Region.of(
                        new IrOp.WriteState(a, Expr.Const.ofInt(10), false, 1),
                        new IrOp.WriteState(b, Expr.Const.ofInt(0), false, 2),
                        new IrOp.If(Expr.and(new Expr.Binary(Expr.BinaryOp.NE, new Expr.Load(b, ValueType.INT), Expr.ZERO_INT, ValueType.BOOL),
                                        Expr.eq(rhsMul, Expr.Const.ofInt(20))),
                                Region.of(new IrOp.WriteState(new StateLoc.Score(s1), Expr.ONE_INT, false, 3)),
                                Region.EMPTY, false, 3),
                        new IrOp.WriteState(new StateLoc.Score(s2), rhsMul, false, 4),
                        new IrOp.WriteState(new StateLoc.Score(s1), dynDiv, false, 5),
                        new IrOp.WriteState(new StateLoc.Score(s2), dynDiv, false, 6)
                ), ConstPool.EMPTY);
        IrPack p1 = IrPack.builder().dummyObjective("s").addFunction(fnScAndDiv).build();
        CfgSsaOptimizer.Result r1 = CfgSsaOptimizer.optimize(new SemanticToCfgLowerer(false).lower(fnScAndDiv, p1), p1,
                new AnalysisManager(), new CfgSsaOptimizer.Options(false, true, false, false, false, true));
        assertEquals(0, r1.gvnEliminatedExprs(),
                "Neither short-circuit AND RHS nor dynamic-divisor FLOOR_DIV may be CSE'd/materialized!");

        // 3. Non-counting CondBranch ENTITY_COUNT must NOT be CSE'd out (preserves O(1) hasAnyEntity!)
        Expr entCount = new Expr.Query(OpRegistry.ENTITY_COUNT, List.of(Expr.Const.ofObj(SelectorPlan.parse("@e[tag=boss]"))));
        IrFunction fnEntCount = new IrFunction(ResourceId.parse("audit:gvn_ent_count"), FunctionKind.PLAIN, List.of(),
                Region.of(
                        new IrOp.If(entCount,
                                Region.of(new IrOp.WriteState(new StateLoc.Score(s1), Expr.ONE_INT, false, 1)),
                                Region.EMPTY, false, 1),
                        new IrOp.If(entCount,
                                Region.of(new IrOp.WriteState(new StateLoc.Score(s2), Expr.ONE_INT, false, 2)),
                                Region.EMPTY, false, 2)
                ), ConstPool.EMPTY);
        IrPack p2 = IrPack.builder().dummyObjective("s").addFunction(fnEntCount).build();
        CfgSsaOptimizer.Result r2 = CfgSsaOptimizer.optimize(new SemanticToCfgLowerer(false).lower(fnEntCount, p2), p2,
                new AnalysisManager(), new CfgSsaOptimizer.Options(false, true, false, false, false, true));
        assertEquals(0, r2.gvnEliminatedExprs(),
                "ENTITY_COUNT inside non-counting CondBranch MUST NOT be CSE'd out!");
    }

    // =========================================================================
    // Item 3: CfgInstEffects (CallInst.macroDesc sync + StoreCommit fineCtxReads) + IrVerifier
    // =========================================================================

    @Test
    void cfgSccpRewritingCallArgsUpdatesMacroDescAndIrVerifierCatchesDesync() {
        ResourceId calleeId = ResourceId.parse("audit:callee");
        IrFunction callee = new IrFunction(calleeId, FunctionKind.STRUCTURED_MACRO,
                List.of(new MacroParamSchema("x", MacroParamSchema.MacroParamType.INT)),
                Region.of(new IrOp.WriteState(new StateLoc.Score(ScoreSlot.dummyNamed("#r", "s")),
                        new Expr.MacroArg("x", ValueType.INT), false, 1)),
                ConstPool.EMPTY);
        StateLoc.Local loc = new StateLoc.Local(0, ValueType.INT);
        IrFunction caller = new IrFunction(ResourceId.parse("audit:caller"), FunctionKind.PLAIN, List.of(),
                Region.of(
                        new IrOp.WriteState(loc, Expr.Const.ofInt(77), false, 1),
                        new IrOp.Call(new Callee.ParamMacro(calleeId, List.of("x"), null, null, null, null),
                                List.of(new Expr.Load(loc, ValueType.INT)), 1, 2)
                ), ConstPool.EMPTY);
        IrPack pack = IrPack.builder().dummyObjective("s").addFunction(callee).addFunction(caller).build();
        LoweredFunction raw = new SemanticToCfgLowerer(false).lower(caller, pack);

        CfgSsaOptimizer.Result opt = CfgSsaOptimizer.optimize(raw, pack, new AnalysisManager(),
                new CfgSsaOptimizer.Options(true, false, false, false, false, true));
        LoweredInst.CallInst ci = findFirstInst(opt.function(), LoweredInst.CallInst.class);
        assertNotNull(ci);
        assertEquals(List.of(Expr.Const.ofInt(77)), ci.args());
        assertNotNull(ci.macroDesc());
        assertEquals(ci.args(), ci.macroDesc().boundArgExprs(), "macroDesc.boundArgExprs must stay in sync with rewritten CallInst.args");
        assertNotNull(ci.prepackedStaticMacroArgs(), "Prepacked static macro args must be updated when args fold to constants");
        assertEquals(77, ci.prepackedStaticMacroArgs()[0]);

        // Verify IrVerifier rejects a desynced CallInst.macroDesc!
        LoweredInst.CallInst badCi = new LoweredInst.CallInst(
                ci.target(), List.of(Expr.Const.ofInt(99)), ci.callSiteId(), ci.macroDesc(), null,
                ci.captureResult(), ci.bailoutBlockId(), ci.sourceLine());
        List<BasicBlock> badBlocks = List.of(
                new BasicBlock(0, List.of(badCi, new LoweredInst.Jump(1, 2))),
                new BasicBlock(1, List.of(new LoweredInst.ExitInst(2)))
        );
        LoweredFunction badFn = new LoweredFunction(ResourceId.parse("audit:bad_call"), FunctionKind.PLAIN,
                List.of(), "", List.of(), Map.of(), 0, 0, 0, StateLoc.CTX_ALL_MASK, 1, badBlocks, List.of(), false);
        IrVerifier.VerificationResult vr = IrVerifier.verifyLowered(badFn, false);
        assertFalse(vr.isValid(), "IrVerifier MUST reject desynced CallInst.macroDesc.boundArgExprs");
        assertTrue(vr.violations().stream().anyMatch(v -> v.message().contains("macroDesc.boundArgExprs")));
    }

    @Test
    void cfgDsePreservesCtxDimWriteReadByBoundCtxSaveAndUnboundStoreCommit() {
        StateLoc.BlockPath blkSink = new StateLoc.BlockPath(new CoordExpr(CoordExpr.CoordComponent.absolute(0), CoordExpr.CoordComponent.absolute(64), CoordExpr.CoordComponent.absolute(0)), CompiledPath.parse("val"));
        Expr netherLvl = new Expr.Query(OpRegistry.RESOLVE_LEVEL, List.of(Expr.Const.ofString("minecraft:the_nether")));

        // 1. Bound StoreCommit binds CTX_DIM via CtxSave(CTX_DIM_MASK): CTX_DIM write BEFORE CtxSave stays live!
        List<BasicBlock> boundBlocks = List.of(
                new BasicBlock(0, List.of(
                        new LoweredInst.WriteStateInst(StateLoc.CTX_DIM, netherLvl, -1, false, 1),
                        new LoweredInst.CtxSave(0, StateLoc.CTX_EXECUTOR_MASK | StateLoc.CTX_POS_MASK | StateLoc.CTX_DIM_MASK, 2),
                        new LoweredInst.SetLastResult(true, 5, 3),
                        new LoweredInst.StoreCommit(StoreMode.RESULT, blkSink, NumericType.INT, 1.0, -1, 0, 4),
                        new LoweredInst.Jump(1, 5)
                )),
                new BasicBlock(1, List.of(new LoweredInst.ExitInst(5)))
        );
        LoweredFunction boundFn = new LoweredFunction(ResourceId.parse("audit:store_dim_bound"), FunctionKind.PLAIN,
                List.of(), "", List.of(), Map.of(), 1, 0, 0, StateLoc.CTX_ALL_MASK, 1, boundBlocks, List.of(), false);
        CfgDsePass.DseResult boundRes = CfgDsePass.run(boundFn, null, null, null);
        long boundDimWrites = countInsts(boundRes.function(), i -> i instanceof LoweredInst.WriteStateInst ws && ws.target().equals(StateLoc.CTX_DIM));
        assertEquals(1, boundDimWrites, "CtxSave(CTX_DIM_MASK) for bound StoreCommit must keep prior CTX_DIM write live!");

        // 2. Unbound StoreCommit (boundCtxSaveSlot = -1) reads live CTX_DIM directly!
        List<BasicBlock> unboundBlocks = List.of(
                new BasicBlock(0, List.of(
                        new LoweredInst.WriteStateInst(StateLoc.CTX_DIM, netherLvl, -1, false, 1),
                        new LoweredInst.SetLastResult(true, 5, 2),
                        new LoweredInst.StoreCommit(StoreMode.RESULT, blkSink, NumericType.INT, 1.0, -1, -1, 3),
                        new LoweredInst.Jump(1, 4)
                )),
                new BasicBlock(1, List.of(new LoweredInst.ExitInst(4)))
        );
        LoweredFunction unboundFn = new LoweredFunction(ResourceId.parse("audit:store_dim_unbound"), FunctionKind.PLAIN,
                List.of(), "", List.of(), Map.of(), 0, 0, 0, StateLoc.CTX_ALL_MASK, 1, unboundBlocks, List.of(), false);
        CfgDsePass.DseResult unboundRes = CfgDsePass.run(unboundFn, null, null, null);
        long unboundDimWrites = countInsts(unboundRes.function(), i -> i instanceof LoweredInst.WriteStateInst ws && ws.target().equals(StateLoc.CTX_DIM));
        assertEquals(1, unboundDimWrites, "Unbound StoreCommit must keep CTX_DIM live so DSE does not delete CTX_DIM write!");
    }

    // =========================================================================
    // Item 4: CfgLicmPass Case-1 dstLocal clobber fix
    // =========================================================================

    @Test
    void cfgLicmCase1HoistsPureIntrinsicIntoFreshLocalWithoutClobberingPreLoopDstLocal() {
        StateLoc.Local dst = new StateLoc.Local(0, ValueType.DOUBLE);
        StateLoc.Local lvl = new StateLoc.Local(1, ValueType.LEVEL);
        ScoreSlot flag = ScoreSlot.dummyNamed("#flag", "s");
        ScoreSlot out = ScoreSlot.dummyNamed("#out", "s");

        // Pre-loop defines Local(0) = 10.0 and resolves Local(1) = Nether; inside loop, conditional branch runs pure DIM_COORD_SCALE into Local(0);
        // after loop, Local(0) is written to #out. If LICM clobbered Local(0) in preheader, flag=false would return wrong value!
        IrFunction fn = new IrFunction(ResourceId.parse("audit:licm_case1"), FunctionKind.PLAIN, List.of(),
                Region.of(
                        new IrOp.WriteState(dst, Expr.Const.ofDouble(10.0), false, 1),
                        new IrOp.WriteState(lvl, new Expr.Query(OpRegistry.RESOLVE_LEVEL, List.of(Expr.Const.ofString("minecraft:the_nether"))), false, 1),
                        new IrOp.Loop(Region.of(
                                new IrOp.If(new Expr.HasState(new StateLoc.Score(flag)),
                                        Region.of(new IrOp.Intrinsic(OpRegistry.DIM_COORD_SCALE,
                                                List.of(new Expr.Load(StateLoc.CTX_DIM, ValueType.LEVEL), new Expr.Load(lvl, ValueType.LEVEL)),
                                                0, 2)),
                                        Region.EMPTY, false, 2),
                                new IrOp.If(new Expr.HasState(new StateLoc.Score(flag)),
                                        Region.of(new IrOp.LoopControl(IrOp.ControlKind.CONTINUE, false, 3)),
                                        Region.of(new IrOp.LoopControl(IrOp.ControlKind.BREAK, false, 3)),
                                        false, 3)
                        ), 1, false, 2),
                        new IrOp.WriteState(new StateLoc.Score(out),
                                new Expr.Unary(Expr.UnaryOp.TO_INT, new Expr.Load(dst, ValueType.DOUBLE), ValueType.INT), false, 4)
                ), ConstPool.EMPTY);
        IrPack pack = IrPack.builder().dummyObjective("s").addFunction(fn).build();
        LoweredFunction raw = new SemanticToCfgLowerer(false).lower(fn, pack);

        CfgSsaOptimizer.Result opt = CfgSsaOptimizer.optimize(raw, pack, new AnalysisManager(),
                new CfgSsaOptimizer.Options(false, false, true, false, false, true));
        assertTrue(opt.licmHoistedCount() >= 1, "Pure DIM_COORD_SCALE intrinsic should be hoisted into preheader");
        IrVerifier.assertValid(opt.function());

        // The hoisted IntrinsicInst in the preheader MUST write to a fresh local (> 0), NOT clobber Local(0)!
        LoweredInst.IntrinsicInst hoisted = findFirstInst(opt.function(), LoweredInst.IntrinsicInst.class);
        assertNotNull(hoisted);
        assertNotEquals(0, hoisted.dstLocal(), "Hoisted pure intrinsic MUST use a fresh local instead of clobbering pre-loop Local(0)!");
    }

    // =========================================================================
    // Item 5: CfgFenceElimPass + DominatorTree
    // =========================================================================

    @Test
    void cfgFenceElimTracksPerTargetDirtyMasksTargetEffectsInfiniteLoopsQuotaChecksAndMacroEntity() {
        // 1. Multi-target interleaved writes in entry block: Self.POS_X, Local(1).POS_Y, Self.POS_Z, SYNC(Self), read POS_X, SYNC(Self)
        //    Must NOT drop first SYNC(Self) because Self.POS_X is still dirty!
        EntityRef loc1 = new EntityRef.EntityLocal(1, false);
        List<BasicBlock> multiTargetBlocks = List.of(
                new BasicBlock(0, List.of(
                        new LoweredInst.WriteStateInst(new StateLoc.Local(1, ValueType.ENTITY), new Expr.Load(StateLoc.CTX_EXECUTOR, ValueType.ENTITY), -1, false, 1),
                        new LoweredInst.WriteStateInst(new StateLoc.EntityField(EntityRef.SELF, EntityFieldId.POS_X), Expr.Const.ofDouble(5.0), -1, false, 2),
                        new LoweredInst.WriteStateInst(new StateLoc.EntityField(loc1, EntityFieldId.POS_Y), Expr.Const.ofDouble(64.0), -1, false, 3),
                        new LoweredInst.WriteStateInst(new StateLoc.EntityField(EntityRef.SELF, EntityFieldId.POS_Z), Expr.Const.ofDouble(9.0), -1, false, 4),
                        new LoweredInst.IntrinsicInst(OpRegistry.ENTITY_SYNC, List.of(Expr.Const.ofObj(EntityRef.SELF)), -1, false, 5),
                        new LoweredInst.WriteStateInst(new StateLoc.Local(2, ValueType.DOUBLE),
                                new Expr.Load(new StateLoc.EntityField(EntityRef.SELF, EntityFieldId.POS_X), ValueType.DOUBLE), -1, false, 6),
                        new LoweredInst.IntrinsicInst(OpRegistry.ENTITY_SYNC, List.of(Expr.Const.ofObj(EntityRef.SELF)), -1, false, 7),
                        new LoweredInst.Jump(1, 8)
                )),
                new BasicBlock(1, List.of(new LoweredInst.ExitInst(8)))
        );
        LoweredFunction multiFn = new LoweredFunction(ResourceId.parse("audit:fence_multi"), FunctionKind.PLAIN,
                List.of(), "", List.of(), Map.of(1, ValueType.ENTITY, 2, ValueType.DOUBLE),
                0, 0, 0, StateLoc.CTX_ALL_MASK, 1, multiTargetBlocks, List.of(), false);
        CfgGraph multiCfg = CfgGraph.build(multiFn);
        CfgFenceElimPass.FenceElimResult multiRes = CfgFenceElimPass.run(
                multiFn, null, null, multiCfg, DominatorTree.computePostDominators(multiCfg));
        assertEquals(0, multiRes.eliminatedFences(),
                "Interleaved Local(1) write must NOT erase Self.POS_X dirty bit before POS_X read!");

        // 2. WriteState(EntityField(SingleSelector("@e[distance=..5,limit=1]"), POS_Y), 1.0) reads ALL_POS_MASK via ws.target().writeEffect()!
        EntityRef distSel = new EntityRef.SingleSelector(SelectorPlan.parse("@e[distance=..5,limit=1]"));
        List<BasicBlock> targetEffBlocks = List.of(
                new BasicBlock(0, List.of(
                        new LoweredInst.WriteStateInst(new StateLoc.EntityField(EntityRef.SELF, EntityFieldId.POS_X), Expr.Const.ofDouble(5.0), -1, false, 1),
                        new LoweredInst.IntrinsicInst(OpRegistry.ENTITY_SYNC, List.of(Expr.Const.ofObj(EntityRef.SELF)), -1, false, 2),
                        new LoweredInst.WriteStateInst(new StateLoc.EntityField(distSel, EntityFieldId.POS_Y), Expr.Const.ofDouble(1.0), -1, false, 3),
                        new LoweredInst.IntrinsicInst(OpRegistry.ENTITY_SYNC, List.of(Expr.Const.ofObj(EntityRef.SELF)), -1, false, 4),
                        new LoweredInst.Jump(1, 5)
                )),
                new BasicBlock(1, List.of(new LoweredInst.ExitInst(5)))
        );
        LoweredFunction targetEffFn = new LoweredFunction(ResourceId.parse("audit:fence_target_eff"), FunctionKind.PLAIN,
                List.of(), "", List.of(), Map.of(), 0, 0, 0, StateLoc.CTX_ALL_MASK, 1, targetEffBlocks, List.of(), false);
        CfgGraph targetEffCfg = CfgGraph.build(targetEffFn);
        assertEquals(0, CfgFenceElimPass.run(targetEffFn, null, null, targetEffCfg,
                DominatorTree.computePostDominators(targetEffCfg)).eliminatedFences(),
                "Distance-filtered SingleSelector target resolution MUST block POS_X fence elimination!");

        // 3. Infinite loop branch: B0 -> {B2 (infinite loop B2->B2), B3 -> B4 (sync) -> B1 (exit)}
        //    B4 must NOT post-dominate B0 and first fence must NOT be eliminated!
        List<BasicBlock> infLoopBlocks = List.of(
                new BasicBlock(0, List.of(
                        new LoweredInst.WriteStateInst(new StateLoc.EntityField(EntityRef.SELF, EntityFieldId.NO_GRAVITY), Expr.TRUE, -1, false, 1),
                        new LoweredInst.IntrinsicInst(OpRegistry.ENTITY_SYNC, List.of(Expr.Const.ofObj(EntityRef.SELF)), -1, false, 2),
                        new LoweredInst.CondBranch(new Expr.HasState(new StateLoc.Score(ScoreSlot.dummyNamed("#c", "s"))), 2, 3, false, 3)
                )),
                new BasicBlock(1, List.of(new LoweredInst.ExitInst(9))),
                new BasicBlock(2, List.of(new LoweredInst.Jump(2, 4))), // non-exiting infinite loop!
                new BasicBlock(3, List.of(new LoweredInst.Jump(4, 5))),
                new BasicBlock(4, List.of(
                        new LoweredInst.IntrinsicInst(OpRegistry.ENTITY_SYNC, List.of(Expr.Const.ofObj(EntityRef.SELF)), -1, false, 6),
                        new LoweredInst.Jump(1, 7)
                ))
        );
        LoweredFunction infFn = new LoweredFunction(ResourceId.parse("audit:fence_inf"), FunctionKind.PLAIN,
                List.of(), "", List.of(), Map.of(), 0, 0, 0, StateLoc.CTX_ALL_MASK, 1, infLoopBlocks, List.of(), false);
        CfgGraph infCfg = CfgGraph.build(infFn);
        DominatorTree infPostDom = DominatorTree.computePostDominators(infCfg);
        assertFalse(infPostDom.dominates(4, 0), "B4 MUST NOT post-dominate B0 when B0 can enter non-exiting infinite loop B2");
        assertEquals(0, CfgFenceElimPass.run(infFn, null, null, infCfg, infPostDom).eliminatedFences());

        // 4. QuotaCheck in intermediate diamond branch MUST reject cross-block fence elimination!
        ScoreSlot flag = ScoreSlot.dummyNamed("#flag", "s");
        ScoreSlot a = ScoreSlot.dummyNamed("#a", "s");
        IrFunction diamondWithQuota = new IrFunction(ResourceId.parse("audit:fence_quota"), FunctionKind.PLAIN, List.of(),
                Region.of(
                        new IrOp.WriteState(new StateLoc.EntityField(EntityRef.SELF, EntityFieldId.NO_GRAVITY), Expr.TRUE, true, 1),
                        new IrOp.Intrinsic(OpRegistry.ENTITY_SYNC, List.of(Expr.Const.ofObj(EntityRef.SELF)), -1, 1),
                        new IrOp.If(new Expr.HasState(new StateLoc.Score(flag)),
                                Region.of(new IrOp.WriteState(new StateLoc.Score(a), Expr.ONE_INT, true, 2)), // emits QuotaCheck!
                                Region.of(new IrOp.WriteState(new StateLoc.Score(a), Expr.Const.ofInt(2), false, 3)),
                                false, 2),
                        new IrOp.Intrinsic(OpRegistry.ENTITY_SYNC, List.of(Expr.Const.ofObj(EntityRef.SELF)), -1, 4)
                ), ConstPool.EMPTY);
        IrPack qPack = IrPack.builder().dummyObjective("s").addFunction(diamondWithQuota).build();
        LoweredFunction qLow = new SemanticToCfgLowerer(false).withStrictQuota(true).lower(diamondWithQuota, qPack);
        CfgGraph qCfg = CfgGraph.build(qLow);
        assertEquals(0, CfgFenceElimPass.run(qLow, qPack, new EffectAnalyzer(qPack), qCfg,
                DominatorTree.computePostDominators(qCfg)).eliminatedFences(),
                "QuotaCheck in diamond branch MUST block cross-block fence elimination");

        // 5. EntityRef.MacroEntity fences MUST NEVER be eliminated!
        EntityRef macroEnt = new EntityRef.MacroEntity("e");
        List<BasicBlock> macroFenceBlocks = List.of(
                new BasicBlock(0, List.of(
                        new LoweredInst.WriteStateInst(new StateLoc.EntityField(macroEnt, EntityFieldId.NO_GRAVITY), Expr.TRUE, -1, false, 1),
                        new LoweredInst.IntrinsicInst(OpRegistry.ENTITY_SYNC, List.of(Expr.Const.ofObj(macroEnt)), -1, false, 2),
                        new LoweredInst.IntrinsicInst(OpRegistry.ENTITY_SYNC, List.of(Expr.Const.ofObj(macroEnt)), -1, false, 3),
                        new LoweredInst.Jump(1, 4)
                )),
                new BasicBlock(1, List.of(new LoweredInst.ExitInst(4)))
        );
        LoweredFunction macroFenceFn = new LoweredFunction(ResourceId.parse("audit:fence_macro"), FunctionKind.STRUCTURED_MACRO,
                List.of(new MacroParamSchema("e", MacroParamSchema.MacroParamType.STRING)), "",
                List.of(), Map.of(), 0, 0, 0, StateLoc.CTX_ALL_MASK, 1, macroFenceBlocks, List.of(), false);
        CfgGraph mfCfg = CfgGraph.build(macroFenceFn);
        assertEquals(0, CfgFenceElimPass.run(macroFenceFn, null, null, mfCfg,
                DominatorTree.computePostDominators(mfCfg)).eliminatedFences(),
                "MacroEntity sync fences MUST NOT be coalesced");
    }

    // =========================================================================
    // Item 6: SemanticToCfgLowerer + Mem2RegAndDsePass + AnalysisManager
    // =========================================================================

    @Test
    void semanticToCfgLowererFlushesOnLocalCtxTargetReturnSavesDimAndRecursesIntoStringSlice() {
        ScoreSlot x = ScoreSlot.dummyNamed("#x", "s");
        StateLoc.Score xLoc = new StateLoc.Score(x);

        // Build a function where #x.s has weight >= 3 so it IS promoted to a register!
        // 1. WriteState(Local, Query(PREDICATE_EVAL)) must flush #x BEFORE the Local write
        // 2. WriteState(EntityTag(SingleSelector("@e[scores={s=1}]")), true) must flush #x BEFORE the EntityTag write
        // 3. Return(Query(PREDICATE_EVAL)) must flush #x BEFORE ReturnInst
        IrFunction fnFlush = new IrFunction(ResourceId.parse("audit:lower_flushes"), FunctionKind.PLAIN, List.of(),
                Region.of(
                        new IrOp.WriteState(xLoc, Expr.ONE_INT, false, 1),
                        new IrOp.WriteState(xLoc, Expr.add(new Expr.Load(xLoc, ValueType.INT), Expr.ONE_INT, ValueType.INT), false, 2),
                        new IrOp.WriteState(xLoc, Expr.add(new Expr.Load(xLoc, ValueType.INT), Expr.ONE_INT, ValueType.INT), false, 3),
                        new IrOp.WriteState(new StateLoc.Local(1, ValueType.BOOL),
                                new Expr.Query(OpRegistry.PREDICATE_EVAL, List.of(Expr.Const.ofObj(ResourceId.parse("demo:p")))), false, 4),
                        new IrOp.WriteState(new StateLoc.EntityTag(
                                new EntityRef.SingleSelector(SelectorPlan.parse("@e[scores={s=1},limit=1]")), "ok"), Expr.TRUE, false, 5),
                        new IrOp.Return(new Expr.Unary(Expr.UnaryOp.TO_INT,
                                new Expr.Query(OpRegistry.PREDICATE_EVAL, List.of(Expr.Const.ofObj(ResourceId.parse("demo:p2")))), ValueType.INT),
                                false, false, 6)
                ), ConstPool.EMPTY);
        IrPack p1 = IrPack.builder().dummyObjective("s").addFunction(fnFlush).build();
        LoweredFunction l1 = new SemanticToCfgLowerer(true).lower(fnFlush, p1);
        assertEquals(1, l1.promotedSlots().size(), "#x.s should be promoted");
        List<LoweredInst> b0 = l1.blocks().get(0).instructions();

        int localWriteIdx = indexOfInst(b0, i -> i instanceof LoweredInst.WriteStateInst ws && ws.target() instanceof StateLoc.Local);
        int tagWriteIdx = indexOfInst(b0, i -> i instanceof LoweredInst.WriteStateInst ws && ws.target() instanceof StateLoc.EntityTag);
        int retIdx = indexOfInst(b0, i -> i instanceof LoweredInst.ReturnInst);
        assertTrue(localWriteIdx > 0 && b0.get(localWriteIdx - 1) instanceof LoweredInst.SlotFlush,
                "WriteState(Local, PREDICATE_EVAL) MUST emit SlotFlush before early return!");
        assertTrue(tagWriteIdx > 0 && b0.get(tagWriteIdx - 1) instanceof LoweredInst.SlotFlush,
                "WriteState(EntityTag(scores={s=1})) MUST emit SlotFlush before target write!");
        assertTrue(retIdx > 1 && (b0.get(retIdx - 1) instanceof LoweredInst.SlotFlush || b0.get(retIdx - 2) instanceof LoweredInst.SlotFlush),
                "Return(PREDICATE_EVAL) MUST emit SlotFlush before ReturnInst!");

        // 4. CaptureResult with BlockPath sink MUST emit CtxSave with CTX_DIM_MASK!
        StateLoc.BlockPath blkSink = new StateLoc.BlockPath(new CoordExpr(CoordExpr.CoordComponent.absolute(0), CoordExpr.CoordComponent.absolute(64), CoordExpr.CoordComponent.absolute(0)), CompiledPath.parse("val"));
        IrFunction fnCap = new IrFunction(ResourceId.parse("audit:cap_dim"), FunctionKind.PLAIN, List.of(),
                Region.of(new IrOp.CaptureResult(StoreMode.RESULT, blkSink, NumericType.INT, 1.0,
                        Region.of(new IrOp.WriteState(xLoc, Expr.ONE_INT, false, 1)), 1)),
                ConstPool.EMPTY);
        IrPack p2 = IrPack.builder().dummyObjective("s").addFunction(fnCap).build();
        LoweredFunction l2 = new SemanticToCfgLowerer(false).lower(fnCap, p2);
        LoweredInst.CtxSave cs = findFirstInst(l2, LoweredInst.CtxSave.class);
        assertNotNull(cs, "CaptureResult(BlockPath) must emit CtxSave");
        assertNotEquals(0, cs.mask() & StateLoc.CTX_DIM_MASK, "CaptureResult CtxSave MUST include CTX_DIM_MASK");

        // 5. StringSlice reading promoted score #x BEFORE unconditional WriteState(#x) MUST keep entry SlotLoad!
        NbtValueExpr slice = new NbtValueExpr.StringSlice(
                new NbtValueExpr.FromStorage(ResourceId.parse("ns:s"), CompiledPath.parse("str")),
                new Expr.Load(xLoc, ValueType.INT),
                null);
        IrFunction fnSlice = new IrFunction(ResourceId.parse("audit:slice_load"), FunctionKind.PLAIN, List.of(),
                Region.of(
                        new IrOp.WriteState(new StateLoc.Storage(ResourceId.parse("ns:s"), CompiledPath.parse("out")),
                                new Expr.NbtTemplate(slice), false, 1),
                        new IrOp.WriteState(xLoc, Expr.ONE_INT, false, 2),
                        new IrOp.WriteState(xLoc, Expr.add(new Expr.Load(xLoc, ValueType.INT), Expr.ONE_INT, ValueType.INT), false, 3),
                        new IrOp.WriteState(xLoc, Expr.add(new Expr.Load(xLoc, ValueType.INT), Expr.ONE_INT, ValueType.INT), false, 4)
                ), ConstPool.EMPTY);
        IrPack p3 = IrPack.builder().dummyObjective("s").addFunction(fnSlice).build();
        LoweredFunction l3 = new SemanticToCfgLowerer(true).lower(fnSlice, p3);
        assertEquals(1, l3.promotedSlots().size(), "#x.s should be promoted");
        assertTrue(l3.blocks().get(0).instructions().get(0) instanceof LoweredInst.SlotLoad,
                "Promoted score read inside NbtValueExpr.StringSlice BEFORE overwrite MUST keep entry SlotLoad!");
    }

    @Test
    void mem2RegExcludesFakePlayersOnObjectivesTouchedByMacroHolderOrWildcardAndAnalysisManagerPrepopulatesConcurrently() throws Exception {
        ScoreSlot fakeX = ScoreSlot.dummyNamed("#x", "s");
        ScoreSlot macroSlot = new ScoreSlot(new ScoreHolder.MacroHolder("h"), "s", true);
        ScoreSlot wildcardSlot = new ScoreSlot(new ScoreHolder.Named("*"), "s", true);

        // 1. MacroHolder touching objective `s` MUST exclude fake player `#x` on `s` from promotion!
        IrFunction fnMacro = new IrFunction(ResourceId.parse("audit:prom_macro"), FunctionKind.STRUCTURED_MACRO,
                List.of(new MacroParamSchema("h", MacroParamSchema.MacroParamType.STRING)),
                Region.of(
                        new IrOp.WriteState(new StateLoc.Score(fakeX), Expr.ONE_INT, false, 1),
                        new IrOp.WriteState(new StateLoc.Score(fakeX), Expr.add(new Expr.Load(new StateLoc.Score(fakeX), ValueType.INT), Expr.ONE_INT, ValueType.INT), false, 2),
                        new IrOp.WriteState(new StateLoc.Score(fakeX), Expr.add(new Expr.Load(new StateLoc.Score(fakeX), ValueType.INT), Expr.ONE_INT, ValueType.INT), false, 3),
                        new IrOp.WriteState(new StateLoc.Score(macroSlot), Expr.Const.ofInt(99), false, 4)
                ), ConstPool.EMPTY);
        IrPack pMacro = IrPack.builder().dummyObjective("s").addFunction(fnMacro).build();
        assertTrue(PromotedSlotAnalyzer.analyzePromotableSlots(fnMacro, pMacro).isEmpty(),
                "Fake player #x MUST NOT be promoted when MacroHolder touches the same objective");

        // 2. Wildcard Named("*") touching objective `s` MUST exclude fake player `#x` on `s` from promotion!
        IrFunction fnWild = new IrFunction(ResourceId.parse("audit:prom_wild"), FunctionKind.PLAIN, List.of(),
                Region.of(
                        new IrOp.WriteState(new StateLoc.Score(fakeX), Expr.ONE_INT, false, 1),
                        new IrOp.WriteState(new StateLoc.Score(fakeX), Expr.add(new Expr.Load(new StateLoc.Score(fakeX), ValueType.INT), Expr.ONE_INT, ValueType.INT), false, 2),
                        new IrOp.WriteState(new StateLoc.Score(fakeX), Expr.add(new Expr.Load(new StateLoc.Score(fakeX), ValueType.INT), Expr.ONE_INT, ValueType.INT), false, 3),
                        new IrOp.WriteState(new StateLoc.Score(wildcardSlot), Expr.Const.ofInt(0), false, 4)
                ), ConstPool.EMPTY);
        IrPack pWild = IrPack.builder().dummyObjective("s").addFunction(fnWild).build();
        assertTrue(PromotedSlotAnalyzer.analyzePromotableSlots(fnWild, pWild).isEmpty(),
                "Fake player #x MUST NOT be promoted when wildcard Named('*') touches the same objective");

        // 3. AnalysisManager.prepopulate + fine-grained concurrent access without coarse lock blocking
        AnalysisManager am = new AnalysisManager();
        EffectAnalyzer preEa = new EffectAnalyzer(pWild);
        ContextLivenessAnalysis preCl = new ContextLivenessAnalysis(pWild, preEa);
        am.prepopulate(pWild, preEa, preCl);
        assertSame(preEa, am.effects(pWild));
        assertSame(preCl, am.contextLiveness(pWild));

        // 5-arg SemanticToCfgLowerer.lower with enableLayer2Opt=true succeeds and verifies cleanly
        LoweredFunction opt5 = new SemanticToCfgLowerer(true, true, true)
                .lower(fnWild, pWild, preEa, preCl, SelectorAliasAnalysis.analyzeFunctionSnapshots(fnWild, preEa));
        IrVerifier.assertValid(opt5);

        // Concurrent queries across distinct packs & functions complete cleanly
        ExecutorService pool = Executors.newFixedThreadPool(4);
        try {
            List<Future<?>> futs = new ArrayList<>();
            for (int i = 0; i < 8; i++) {
                final int idx = i;
                futs.add(pool.submit(() -> {
                    IrPack p = (idx % 2 == 0) ? pWild : pMacro;
                    assertNotNull(am.effects(p));
                    assertNotNull(am.contextLiveness(p));
                    assertNotNull(am.cfg(opt5));
                    assertNotNull(am.dominatorTree(opt5));
                }));
            }
            for (Future<?> f : futs) f.get(10, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }
    }

    // =========================================================================
    // Item 7: StateLoc + EffectAnalyzer + SelectorPlan + ScoreHolder/ScoreSlot/ScoreEffect
    // =========================================================================

    @Test
    void customMergeConflictsWithTagsMacroRefsAreConservativeWildcardAliasesAllAndQuotedSelectorCommasWork() {
        // 1. StateLoc.EntityField(Self, CUSTOM_MERGE) read/write sets all-tags and conflicts with EntityTag & @e[tag=foo]!
        StateLoc.EntityField customMerge = new StateLoc.EntityField(EntityRef.SELF, EntityFieldId.CUSTOM_MERGE);
        StateLoc.EntityTag tagFoo = new StateLoc.EntityTag(EntityRef.SELF, "foo");
        assertTrue(customMerge.writeEffect().entities().writeAllTags());
        assertTrue(customMerge.readEffect().entities().readAllTags());
        assertTrue(customMerge.writeEffect().conflictsWith(tagFoo.readEffect()),
                "CUSTOM_MERGE write MUST conflict with EntityTag read");
        assertTrue(customMerge.writeEffect().conflictsWith(EffectAnalyzer.selectorReadEffect(SelectorPlan.parse("@e[tag=foo]"))),
                "CUSTOM_MERGE write MUST conflict with @e[tag=foo]");

        // 2. MacroEntity and MacroHolder have full conservative selector resolution effects!
        EffectSummary meEff = EffectAnalyzer.entityRefResolutionEffect(new EntityRef.MacroEntity("t"));
        EffectSummary mhEff = EffectAnalyzer.scoreHolderResolutionEffect(new ScoreHolder.MacroHolder("h"));
        for (EffectSummary e : List.of(meEff, mhEff)) {
            assertEquals(StateLoc.CTX_ALL_MASK, e.ctxReadMask());
            assertEquals(ScoreEffect.READ_ALL, e.scores());
            assertEquals(StorageEffect.READ_ALL, e.storage());
            assertEquals(EntityEffect.READ_ALL, e.entities());
            assertTrue(e.readsBlocks());
            assertTrue(e.readsWorldGlobals());
            assertTrue(e.readsBossbar());
            assertTrue(e.usesRng());
        }

        // 3. ScoreHolder.Named("*") is non-promotable wildcard aliasing ALL scores on that objective!
        ScoreSlot wild = ScoreSlot.dummyNamed("*", "obj");
        ScoreSlot fake = ScoreSlot.dummyNamed("#fake", "obj");
        ScoreSlot self = ScoreSlot.dummySelf("obj");
        assertFalse(wild.isPromotableNamedDummy());
        assertTrue(((ScoreHolder.Named) wild.holder()).isWildcard());
        assertTrue(((ScoreHolder.Named) wild.holder()).mayAliasEntity());
        assertTrue(ScoreEffect.DummyKey.fromSlot(wild).aliases(ScoreEffect.DummyKey.fromSlot(fake)),
                "Wildcard * DummyKey MUST alias fake player #fake");
        assertTrue(ScoreEffect.DummyKey.fromSlot(wild).aliases(ScoreEffect.DummyKey.fromSlot(self)),
                "Wildcard * DummyKey MUST alias @s");

        // 4. SelectorPlan.splitTopLevelCommas handles quotes & backslash escapes!
        SelectorPlan s1 = SelectorPlan.parse("@e[name=\"a,b\\\"c[1]\",type=zombie,tag=ok]");
        assertEquals("minecraft:zombie", s1.entityType());
        assertEquals(Set.of("ok"), s1.requiredTags());
        assertEquals("\"a,b\\\"c[1]\"", s1.namedTarget());

        SelectorPlan s2 = SelectorPlan.parse("@e[nbt={CustomName:'{\"text\":\"x,y}z\"}'},tag=boss]");
        assertTrue(s2.hasNbtFilter());
        assertEquals(Set.of("boss"), s2.requiredTags());

        // 5. Bonus parity check: PredicateLowerer can_see_sky: false matches Vanilla LocationPredicate (no POS_LOADED_IN_BOUNDS wrap)
        //    & honors AUTHORITATIVE_SNAPSHOT_KEY & saturates rounding!
        var skyRes = PredicateLowerer.lowerInline(
                "{\"condition\":\"minecraft:location_check\",\"predicate\":{\"can_see_sky\":false}}",
                null, Map.of(), PredicateSpecs.ContextMode.COMMAND);
        assertFalse(exprContainsQuery(skyRes.expr(), OpRegistry.POS_LOADED_IN_BOUNDS));
        assertTrue(exprContainsQuery(skyRes.expr(), OpRegistry.PRED_CAN_SEE_SKY));

        Map<String, ObjectiveKind> auth = Map.of(IrPack.AUTHORITATIVE_SNAPSHOT_KEY, ObjectiveKind.DUMMY);
        var authScore = PredicateLowerer.lowerInline(
                "{\"condition\":\"minecraft:entity_scores\",\"entity\":\"this\",\"scores\":{\"unknown_obj\":3000000000}}",
                null, auth, PredicateSpecs.ContextMode.COMMAND);
        assertTrue(authScore.expr().toString().contains("isDummy=false"),
                "Authoritative snapshot must mark unknown objective non-dummy");
        assertTrue(authScore.expr().toString().contains(String.valueOf(Integer.MAX_VALUE)),
                "3000000000 must saturate to Integer.MAX_VALUE via Math.round((float) d)");
    }

    // ---- Helpers ----

    private static long countInsts(LoweredFunction fn, java.util.function.Predicate<LoweredInst> pred) {
        return fn.blocks().stream().flatMap(b -> b.instructions().stream()).filter(pred).count();
    }

    private static <T extends LoweredInst> T findFirstInst(LoweredFunction fn, Class<T> cls) {
        for (BasicBlock bb : fn.blocks()) {
            for (LoweredInst inst : bb.instructions()) {
                if (cls.isInstance(inst)) return cls.cast(inst);
            }
        }
        return null;
    }

    private static int indexOfInst(List<LoweredInst> list, java.util.function.Predicate<LoweredInst> pred) {
        for (int i = 0; i < list.size(); i++) {
            if (pred.test(list.get(i))) return i;
        }
        return -1;
    }

    private static int countExprs(LoweredFunction fn, java.util.function.Predicate<Expr> pred) {
        int[] count = new int[1];
        for (BasicBlock bb : fn.blocks()) {
            for (LoweredInst inst : bb.instructions()) {
                CfgInstEffectsTestHelper.visitInstExprs(inst, e -> {
                    if (pred.test(e)) count[0]++;
                });
            }
        }
        return count[0];
    }

    private static boolean exprContainsQuery(Expr expr, OpDesc desc) {
        boolean[] found = new boolean[1];
        IrTraversal.forEachExpr(expr, e -> {
            if (e instanceof Expr.Query q && q.desc().equals(desc)) found[0] = true;
        });
        return found[0];
    }

    private static final class CfgInstEffectsTestHelper {
        static void visitInstExprs(LoweredInst inst, java.util.function.Consumer<Expr> visitor) {
            if (inst instanceof LoweredInst.WriteStateInst ws) IrTraversal.forEachExpr(ws.value(), visitor);
            else if (inst instanceof LoweredInst.IntrinsicInst ii) ii.args().forEach(a -> IrTraversal.forEachExpr(a, visitor));
            else if (inst instanceof LoweredInst.CondBranch cb) IrTraversal.forEachExpr(cb.cond(), visitor);
            else if (inst instanceof LoweredInst.SwitchInst sw) IrTraversal.forEachExpr(sw.scrutinee(), visitor);
            else if (inst instanceof LoweredInst.CallInst ci) ci.args().forEach(a -> IrTraversal.forEachExpr(a, visitor));
            else if (inst instanceof LoweredInst.ReturnInst ri && ri.value() != null) IrTraversal.forEachExpr(ri.value(), visitor);
        }
    }
}
