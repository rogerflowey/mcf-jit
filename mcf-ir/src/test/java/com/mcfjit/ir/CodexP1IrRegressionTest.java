package com.mcfjit.ir;

import com.mcfjit.ir.analysis.AnalysisManager;
import com.mcfjit.ir.analysis.EffectAnalyzer;
import com.mcfjit.ir.analysis.EffectSummary;
import com.mcfjit.ir.analysis.StorageEffect;
import com.mcfjit.ir.interp.MockEntity;
import com.mcfjit.ir.interp.MockWorld;
import com.mcfjit.ir.interp.VanillaReferenceInterpreter;
import com.mcfjit.ir.lower.BasicBlock;
import com.mcfjit.ir.lower.LoweredFunction;
import com.mcfjit.ir.lower.LoweredInst;
import com.mcfjit.ir.lower.SemanticToCfgLowerer;
import com.mcfjit.ir.lower.opt.CfgSsaOptimizer;
import com.mcfjit.ir.model.*;
import com.mcfjit.ir.verify.IrVerifier;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.function.Predicate;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Targeted regression suite for Codex P1 findings in {@code mcf-ir/}:
 * <ul>
 *   <li>A-P1-01: Intra-instruction side-effect epoch tracking in {@code CfgGvnCsePass}</li>
 *   <li>A-P1-05: {@code STORAGE_DATA_COUNT} &amp; {@code ENTITY_DATA_COUNT} query ops, effects, verifier, and interpreter</li>
 * </ul>
 */
final class CodexP1IrRegressionTest {

    // =========================================================================
    // A-P1-01: CfgGvnCsePass intra-instruction side-effect barrier
    // =========================================================================

    @Test
    void cfgGvnDoesNotMergeNonSsaLoadsAcrossIntraInstructionSideEffectingQuery() {
        // Non-promoted score slot (disable promotion so Load(Score) is a non-SSA read)
        ScoreSlot scoreSlot = ScoreSlot.dummyNamed("#x", "s");
        StateLoc.Score scoreLoc = new StateLoc.Score(scoreSlot);
        Expr loadScore = new Expr.Load(scoreLoc, ValueType.INT);
        Expr sideEffectPred = new Expr.Query(OpRegistry.PREDICATE_EVAL,
                List.of(Expr.Const.ofObj(ResourceId.parse("test:mutating_pred"))));
        ScoreSlot out = ScoreSlot.dummyNamed("#hit", "s");

        // 1. Left-associated: ((score == 1) && sideEffectPred()) && (score == 2)
        Expr leftAssoc = Expr.and(
                Expr.and(Expr.eq(loadScore, Expr.Const.ofInt(1)), sideEffectPred),
                Expr.eq(loadScore, Expr.Const.ofInt(2)));
        IrFunction fnLeft = new IrFunction(ResourceId.parse("codex:gvn_intra_left"), FunctionKind.PLAIN, List.of(),
                Region.of(new IrOp.If(leftAssoc,
                        Region.of(new IrOp.WriteState(new StateLoc.Score(out), Expr.ONE_INT, false, 1)),
                        Region.EMPTY, false, 1)),
                ConstPool.EMPTY);

        // 2. Right-associated: (score == 1) && (sideEffectPred() && (score == 2))
        Expr rightAssoc = Expr.and(
                Expr.eq(loadScore, Expr.Const.ofInt(1)),
                Expr.and(sideEffectPred, Expr.eq(loadScore, Expr.Const.ofInt(2))));
        IrFunction fnRight = new IrFunction(ResourceId.parse("codex:gvn_intra_right"), FunctionKind.PLAIN, List.of(),
                Region.of(new IrOp.If(rightAssoc,
                        Region.of(new IrOp.WriteState(new StateLoc.Score(out), Expr.ONE_INT, false, 1)),
                        Region.EMPTY, false, 1)),
                ConstPool.EMPTY);

        // 3. Leading side effect: sideEffectPred() && ((score == 1) && (score == 2))
        //    MUST NOT hoist Load(score) above sideEffectPred() before the CondBranch!
        Expr leadingSideEffect = Expr.and(
                sideEffectPred,
                Expr.and(Expr.eq(loadScore, Expr.Const.ofInt(1)), Expr.eq(loadScore, Expr.Const.ofInt(2))));
        IrFunction fnLeading = new IrFunction(ResourceId.parse("codex:gvn_intra_lead"), FunctionKind.PLAIN, List.of(),
                Region.of(new IrOp.If(leadingSideEffect,
                        Region.of(new IrOp.WriteState(new StateLoc.Score(out), Expr.ONE_INT, false, 1)),
                        Region.EMPTY, false, 1)),
                ConstPool.EMPTY);

        // 4. Two reads BEFORE side effect + one read AFTER side effect:
        //    ((score == 1) && (score == 2)) && sideEffectPred() && (score == 3)
        //    First two reads may CSE together (1 materialized load before CondBranch),
        //    while the 3rd read AFTER sideEffectPred() MUST stay a fresh Load(score)!
        Expr twoBeforeOneAfter = Expr.and(
                Expr.and(
                        Expr.and(Expr.eq(loadScore, Expr.Const.ofInt(1)), Expr.eq(loadScore, Expr.Const.ofInt(2))),
                        sideEffectPred),
                Expr.eq(loadScore, Expr.Const.ofInt(3)));
        IrFunction fnMixed = new IrFunction(ResourceId.parse("codex:gvn_intra_mixed"), FunctionKind.PLAIN, List.of(),
                Region.of(new IrOp.If(twoBeforeOneAfter,
                        Region.of(new IrOp.WriteState(new StateLoc.Score(out), Expr.ONE_INT, false, 1)),
                        Region.EMPTY, false, 1)),
                ConstPool.EMPTY);

        // 5. Pure control: (score == 1) && (score == 2) with NO intervening side effect MUST STILL CSE!
        Expr pureCond = Expr.and(
                Expr.eq(loadScore, Expr.Const.ofInt(1)),
                Expr.eq(loadScore, Expr.Const.ofInt(2)));
        IrFunction fnPure = new IrFunction(ResourceId.parse("codex:gvn_intra_pure"), FunctionKind.PLAIN, List.of(),
                Region.of(new IrOp.If(pureCond,
                        Region.of(new IrOp.WriteState(new StateLoc.Score(out), Expr.ONE_INT, false, 1)),
                        Region.EMPTY, false, 1)),
                ConstPool.EMPTY);

        IrPack pack = IrPack.builder()
                .dummyObjective("s")
                .addFunction(fnLeft)
                .addFunction(fnRight)
                .addFunction(fnLeading)
                .addFunction(fnMixed)
                .addFunction(fnPure)
                .build();
        SemanticToCfgLowerer lowerer = new SemanticToCfgLowerer(false);
        CfgSsaOptimizer.Options gvnOnly = new CfgSsaOptimizer.Options(false, true, false, false, false, true);

        for (IrFunction fn : List.of(fnLeft, fnRight, fnLeading)) {
            CfgSsaOptimizer.Result res = CfgSsaOptimizer.optimize(
                    lowerer.lower(fn, pack), pack, new AnalysisManager(), gvnOnly);
            IrVerifier.assertValid(res.function());
            assertEquals(0, res.gvnEliminatedExprs(),
                    fn.id() + ": MUST NOT CSE or hoist unpromoted score load across side-effecting query");
            int scoreLoads = countExprs(res.function(), e -> e.equals(loadScore));
            assertEquals(2, scoreLoads,
                    fn.id() + ": both unpromoted score loads must remain distinct");
        }

        // Mixed: first two CSE into 1 materialized WriteState(fresh, Load(score)), 3rd load after sideEffect stays Load(score)
        CfgSsaOptimizer.Result mixedRes = CfgSsaOptimizer.optimize(
                lowerer.lower(fnMixed, pack), pack, new AnalysisManager(), gvnOnly);
        IrVerifier.assertValid(mixedRes.function());
        assertEquals(1, mixedRes.gvnEliminatedExprs(),
                "Only the two pre-side-effect score loads may CSE together");
        assertEquals(2, countExprs(mixedRes.function(), e -> e.equals(loadScore)),
                "Expected 1 materialized pre-side-effect Load(score) + 1 unmerged post-side-effect Load(score)");

        // Pure control: MUST CSE into 1 materialized load!
        CfgSsaOptimizer.Result pureRes = CfgSsaOptimizer.optimize(
                lowerer.lower(fnPure, pack), pack, new AnalysisManager(), gvnOnly);
        IrVerifier.assertValid(pureRes.function());
        assertEquals(1, pureRes.gvnEliminatedExprs(),
                "Pure (unpromotedScore == 1) && (unpromotedScore == 2) MUST still CSE cleanly");
        assertEquals(1, countExprs(pureRes.function(), e -> e.equals(loadScore)),
                "Pure condition should evaluate Load(score) exactly once");
    }

    // =========================================================================
    // A-P1-05: OpRegistry.STORAGE_DATA_COUNT & OpRegistry.ENTITY_DATA_COUNT
    // =========================================================================

    @Test
    void storageAndEntityDataCountEffectsVerifyAndReturnExactMatchCounts() {
        ResourceId ns = ResourceId.parse("test:data");
        CompiledPath valuesAll = CompiledPath.parse("values[]");
        CompiledPath nestedAll = CompiledPath.parse("groups[].items[]");
        CompiledPath filteredList = CompiledPath.parse("items[{id:\"a\"}]");
        CompiledPath invAll = CompiledPath.parse("Inventory[]");
        CompiledPath tagsAll = CompiledPath.parse("Tags[]");

        // 1. Effect summaries
        EffectSummary stEff = OpRegistry.STORAGE_DATA_COUNT.computeEffect(
                List.of(Expr.Const.ofObj(ns), Expr.Const.ofObj(valuesAll)), null);
        assertTrue(stEff.isSideEffectFree(), "STORAGE_DATA_COUNT must be side-effect-free");
        assertFalse(stEff.writesWorldGlobals(), "STORAGE_DATA_COUNT must not write world globals");
        assertEquals(StorageEffect.read(ns, valuesAll), stEff.storage());
        assertTrue(stEff.conflictsWith(new StateLoc.Storage(ns, CompiledPath.parse("values")).writeEffect()));
        assertFalse(stEff.conflictsWith(new StateLoc.Storage(ResourceId.parse("other:ns"), CompiledPath.parse("values")).writeEffect()));

        EffectSummary stDynEff = OpRegistry.STORAGE_DATA_COUNT.computeEffect(List.of(), null);
        assertTrue(stDynEff.isSideEffectFree());
        assertEquals(StorageEffect.READ_ALL, stDynEff.storage());

        EntityRef distSel = EntityRef.fromSelector(SelectorPlan.parse("@e[tag=box,distance=..8,limit=1]"));
        EffectSummary entSelfEff = OpRegistry.ENTITY_DATA_COUNT.computeEffect(
                List.of(Expr.Const.ofObj(EntityRef.SELF), Expr.Const.ofObj(invAll)), null);
        assertTrue(entSelfEff.isSideEffectFree(), "ENTITY_DATA_COUNT(@s) must be side-effect-free");
        assertFalse(entSelfEff.writesWorldGlobals());
        assertNotEquals(0, entSelfEff.ctxReadMask() & StateLoc.CTX_EXECUTOR_MASK);
        assertTrue(entSelfEff.conflictsWith(new StateLoc.EntityPath(EntityRef.SELF, invAll).writeEffect()));

        EffectSummary entSelEff = OpRegistry.ENTITY_DATA_COUNT.computeEffect(
                List.of(Expr.Const.ofObj(distSel), Expr.Const.ofObj(tagsAll)), null);
        assertTrue(entSelEff.isSideEffectFree());
        assertNotEquals(0, entSelEff.ctxReadMask() & StateLoc.CTX_POS_MASK);
        assertNotEquals(0, entSelEff.ctxReadMask() & StateLoc.CTX_DIM_MASK);
        assertTrue(entSelEff.entities().readAllTags());

        // 2. IR Verifier + VanillaReferenceInterpreter exact match counts via CaptureResult
        ScoreSlot sValCnt = ScoreSlot.dummyNamed("#val_cnt", "s");
        ScoreSlot sNestCnt = ScoreSlot.dummyNamed("#nest_cnt", "s");
        ScoreSlot sFiltCnt = ScoreSlot.dummyNamed("#filt_cnt", "s");
        ScoreSlot sMissCnt = ScoreSlot.dummyNamed("#miss_cnt", "s");
        ScoreSlot sEntInv = ScoreSlot.dummyNamed("#ent_inv", "s");
        ScoreSlot sEntTags = ScoreSlot.dummyNamed("#ent_tags", "s");

        IrFunction fn = new IrFunction(ResourceId.parse("codex:data_counts"), FunctionKind.PLAIN, List.of(),
                Region.of(
                        captureTerminalQuery(sValCnt, OpRegistry.STORAGE_DATA_COUNT, ns, valuesAll, 1),
                        captureTerminalQuery(sNestCnt, OpRegistry.STORAGE_DATA_COUNT, ns, nestedAll, 2),
                        captureTerminalQuery(sFiltCnt, OpRegistry.STORAGE_DATA_COUNT, ns, filteredList, 3),
                        captureTerminalQuery(sMissCnt, OpRegistry.STORAGE_DATA_COUNT, ns, CompiledPath.parse("missing[]"), 4),
                        captureTerminalQuery(sEntInv, OpRegistry.ENTITY_DATA_COUNT, EntityRef.SELF, invAll, 5),
                        captureTerminalQuery(sEntTags, OpRegistry.ENTITY_DATA_COUNT, EntityRef.SELF, tagsAll, 6)
                ), ConstPool.EMPTY);
        IrPack pack = IrPack.builder().dummyObjective("s").addFunction(fn).build();
        IrVerifier.assertValid(pack);
        LoweredFunction lowered = new SemanticToCfgLowerer(true).lower(fn, pack);
        IrVerifier.assertValid(lowered);

        MockWorld world = new MockWorld();
        NbtValue.NbtCompound root = world.getOrCreateStorage(ns);
        root.put("values", NbtValue.parseSnbt("[1,2,3]"));
        root.put("groups", NbtValue.parseSnbt("[{items:[1,2]},{items:[3]}]"));
        root.put("items", NbtValue.parseSnbt("[{id:\"a\"},{id:\"b\"},{id:\"a\"}]"));

        MockEntity ent = world.spawnEntity("minecraft:armor_stand", "box1", 0, 64, 0, "t1", "t2");
        ent.customData().put("Inventory", NbtValue.parseSnbt("[{id:\"minecraft:stone\"},{id:\"minecraft:dirt\"},{id:\"minecraft:sand\"}]"));

        VanillaReferenceInterpreter interp = new VanillaReferenceInterpreter(pack);
        interp.execute(fn.id(), world, ent, 0, 64, 0, 0, 0, VanillaReferenceInterpreter.ExecConfig.VANILLA_DEFAULT);

        assertEquals(3, world.getScore("#val_cnt", "s"), "values:[1,2,3] with values[] must return 3");
        assertEquals(3, world.getScore("#nest_cnt", "s"), "groups[].items[] must flatten across nested lists to 3");
        assertEquals(2, world.getScore("#filt_cnt", "s"), "items[{id:\"a\"}] must return exact match count 2");
        assertEquals(0, world.getScore("#miss_cnt", "s"), "missing[] must store 0");
        assertEquals(3, world.getScore("#ent_inv", "s"), "entity Inventory[] with 3 items must return 3");
        assertEquals(2, world.getScore("#ent_tags", "s"), "entity Tags[] with 2 tags must return 2");
    }

    private static IrOp captureTerminalQuery(ScoreSlot sink, OpDesc queryDesc, Object arg0, Object arg1, int line) {
        return new IrOp.CaptureResult(
                StoreMode.RESULT,
                new StateLoc.Score(sink),
                NumericType.INT,
                1.0,
                Region.of(new IrOp.If(
                        new Expr.Query(queryDesc, List.of(Expr.Const.ofObj(arg0), Expr.Const.ofObj(arg1))),
                        Region.EMPTY,
                        Region.EMPTY,
                        true,
                        line)),
                line);
    }

    private static int countExprs(LoweredFunction fn, Predicate<Expr> pred) {
        int[] count = new int[1];
        for (BasicBlock bb : fn.blocks()) {
            for (LoweredInst inst : bb.instructions()) {
                if (inst instanceof LoweredInst.WriteStateInst ws) {
                    IrTraversal.forEachExpr(ws.value(), e -> { if (pred.test(e)) count[0]++; });
                } else if (inst instanceof LoweredInst.CondBranch cb) {
                    IrTraversal.forEachExpr(cb.cond(), e -> { if (pred.test(e)) count[0]++; });
                } else if (inst instanceof LoweredInst.SwitchInst sw) {
                    IrTraversal.forEachExpr(sw.scrutinee(), e -> { if (pred.test(e)) count[0]++; });
                } else if (inst instanceof LoweredInst.IntrinsicInst ii) {
                    for (Expr a : ii.args()) IrTraversal.forEachExpr(a, e -> { if (pred.test(e)) count[0]++; });
                } else if (inst instanceof LoweredInst.CallInst ci) {
                    for (Expr a : ci.args()) IrTraversal.forEachExpr(a, e -> { if (pred.test(e)) count[0]++; });
                } else if (inst instanceof LoweredInst.ReturnInst ri && ri.value() != null) {
                    IrTraversal.forEachExpr(ri.value(), e -> { if (pred.test(e)) count[0]++; });
                }
            }
        }
        return count[0];
    }
}
