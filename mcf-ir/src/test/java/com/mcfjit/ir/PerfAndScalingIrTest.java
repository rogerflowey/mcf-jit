package com.mcfjit.ir;

import com.mcfjit.ir.analysis.*;
import com.mcfjit.ir.interp.MockEntity;
import com.mcfjit.ir.interp.MockWorld;
import com.mcfjit.ir.interp.VanillaReferenceInterpreter;
import com.mcfjit.ir.lower.*;
import com.mcfjit.ir.lower.opt.*;
import com.mcfjit.ir.model.*;
import com.mcfjit.ir.parser.McFunctionParser;
import com.mcfjit.ir.pass.ForEachFusionPass;
import com.mcfjit.ir.pass.IrPassPipeline;
import com.mcfjit.ir.verify.IrVerifier;
import org.junit.jupiter.api.Test;

import java.util.*;
import java.util.function.Predicate;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit and regression tests for Battle B — IR &amp; Lowering Optimizations:
 * <ol>
 *   <li>Per-slot 64-bit flush/reload masks ({@code H3}) at Call and barrier sites</li>
 *   <li>Lexical scope-stack recycling of {@code ctxSaveSlot} and {@code forkLoopId} ({@code Cliff 2})</li>
 *   <li>Layer-2 {@code CfgSccpPass} completeness ({@code H5}): algebraic folding under {@code structuralOnly},
 *       {@code score.div}/{@code score.mod} constant folding (preserving div-by-zero), affine offset composition,
 *       self-write elimination, and unmodified {@code CtxSave}/{@code CtxRestore} elimination</li>
 *   <li>{@code DominatorTree} Euler-tour O(1) {@code dominates} parity on complex CFGs</li>
 *   <li>Algorithmic scaling ({@code ForEachFusionPass}, {@code ScoreEffect}, {@code CfgLicmPass})
 *       and {@code CfgDsePass} dead {@code SlotLoad} / clean {@code SlotFlush} soundness</li>
 * </ol>
 */
final class PerfAndScalingIrTest {

    private static int countInsts(LoweredFunction fn, Predicate<LoweredInst> pred) {
        int count = 0;
        for (BasicBlock bb : fn.blocks()) {
            for (LoweredInst inst : bb.instructions()) {
                if (pred.test(inst)) count++;
            }
        }
        return count;
    }

    private static int countNonExitInsts(LoweredFunction fn, Predicate<LoweredInst> pred) {
        int count = 0;
        for (BasicBlock bb : fn.blocks()) {
            if (bb.id() == fn.exitBlockId()) continue;
            for (LoweredInst inst : bb.instructions()) {
                if (pred.test(inst)) count++;
            }
        }
        return count;
    }

    // =========================================================================
    // 1. Per-Slot 64-bit Mask Flush/Reload (H3)
    // =========================================================================

    @Test
    void effectSummaryScoreMasksExactAndConservativeAt64AndOverflow() {
        List<PromotedSlot> three = List.of(
                new PromotedSlot(0, ScoreSlot.dummyNamed("#a", "obj_a"), "#a", "obj_a"),
                new PromotedSlot(1, ScoreSlot.dummyNamed("#b", "obj_b"), "#b", "obj_b"),
                new PromotedSlot(2, ScoreSlot.dummyNamed("#c", "obj_c"), "#c", "obj_c")
        );

        EffectSummary readB = new StateLoc.Score(three.get(1).slot()).readEffect();
        assertEquals(1L << 1, readB.scoreFlushMask(three));
        assertEquals(0L, readB.scoreReloadMask(three));

        EffectSummary writeC = new StateLoc.Score(three.get(2).slot()).writeEffect();
        assertEquals(1L << 2, writeC.scoreFlushMask(three));
        assertEquals(1L << 2, writeC.scoreReloadMask(three));

        EffectSummary disjoint = new StateLoc.Score(ScoreSlot.dummyNamed("#z", "obj_other")).writeEffect();
        assertEquals(0L, disjoint.scoreFlushMask(three));
        assertEquals(0L, disjoint.scoreReloadMask(three));

        assertEquals(0b111L, EffectSummary.OPAQUE_BARRIER.scoreFlushMask(three));
        assertEquals(0b111L, EffectSummary.OPAQUE_BARRIER.scoreReloadMask(three));

        // Exactly 64 slots: full mask MUST be -1L (all 64 bits set, no shift wrap bug!)
        List<PromotedSlot> sixtyFour = new ArrayList<>(64);
        for (int i = 0; i < 64; i++) {
            ScoreSlot ss = ScoreSlot.dummyNamed("#s" + i, "o" + i);
            sixtyFour.add(new PromotedSlot(i, ss, "#s" + i, "o" + i));
        }
        assertEquals(-1L, EffectSummary.OPAQUE_BARRIER.scoreFlushMask(sixtyFour));
        assertEquals(-1L, EffectSummary.OPAQUE_BARRIER.scoreReloadMask(sixtyFour));
        EffectSummary write63 = new StateLoc.Score(sixtyFour.get(63).slot()).writeEffect();
        assertEquals(1L << 63, write63.scoreFlushMask(sixtyFour));
        assertEquals(1L << 63, write63.scoreReloadMask(sixtyFour));

        // > 64 slots: conservative -1L when conflicting, 0L when disjoint
        List<PromotedSlot> sixtyFive = new ArrayList<>(sixtyFour);
        ScoreSlot slot64 = ScoreSlot.dummyNamed("#s64", "o64");
        sixtyFive.add(new PromotedSlot(64, slot64, "#s64", "o64"));
        assertEquals(-1L, new StateLoc.Score(slot64).writeEffect().scoreFlushMask(sixtyFive));
        assertEquals(-1L, new StateLoc.Score(slot64).writeEffect().scoreReloadMask(sixtyFive));
        assertEquals(0L, disjoint.scoreFlushMask(sixtyFive));
        assertEquals(0L, disjoint.scoreReloadMask(sixtyFive));
    }

    @Test
    void perSlotCallAndBarrierMasksFlushAndReloadOnlyConflictingSlots() {
        ScoreSlot slotA = ScoreSlot.dummyNamed("#a", "obj_a");
        ScoreSlot slotB = ScoreSlot.dummyNamed("#b", "obj_b");
        ScoreSlot slotC = ScoreSlot.dummyNamed("#c", "obj_c");
        ScoreSlot slotOther = ScoreSlot.dummyNamed("#other", "obj_other");
        StateLoc.Score locA = new StateLoc.Score(slotA);
        StateLoc.Score locB = new StateLoc.Score(slotB);
        StateLoc.Score locC = new StateLoc.Score(slotC);
        StateLoc.Score locOther = new StateLoc.Score(slotOther);

        // Callees with distinct score footprints
        IrFunction fnDisjoint = new IrFunction(ResourceId.parse("h3:disjoint"), FunctionKind.PLAIN, List.of(),
                Region.of(new IrOp.WriteState(locOther, Expr.Const.ofInt(7), true, 1)), ConstPool.EMPTY);
        IrFunction fnReadA = new IrFunction(ResourceId.parse("h3:read_a"), FunctionKind.PLAIN, List.of(),
                Region.of(new IrOp.WriteState(locOther, new Expr.Load(locA, ValueType.INT), true, 1)), ConstPool.EMPTY);
        IrFunction fnWriteB = new IrFunction(ResourceId.parse("h3:write_b"), FunctionKind.PLAIN, List.of(),
                Region.of(new IrOp.WriteState(locB, Expr.Const.ofInt(99), true, 1)), ConstPool.EMPTY);
        // Recursive cycle touching ONLY #c
        IrFunction fnRecC = new IrFunction(ResourceId.parse("h3:rec_c"), FunctionKind.PLAIN, List.of(),
                Region.of(
                        new IrOp.WriteState(locC, Expr.add(new Expr.Load(locC, ValueType.INT), Expr.ONE_INT, ValueType.INT), true, 1),
                        new IrOp.If(Expr.eq(new Expr.Load(locOther, ValueType.INT), Expr.ONE_INT),
                                Region.of(new IrOp.Call(new Callee.Direct(ResourceId.parse("h3:rec_c")), List.of(), 1, 2)),
                                Region.EMPTY, false, 2)
                ), ConstPool.EMPTY);

        // Helper to build a caller that promotes #a, #b, #c (weight >= 3 each) around a single test op
        java.util.function.Function<IrOp, IrFunction> makeCaller = (middleOp) -> new IrFunction(
                ResourceId.parse("h3:caller"), FunctionKind.PLAIN, List.of(),
                Region.of(
                        new IrOp.WriteState(locA, Expr.Const.ofInt(1), false, 1),
                        new IrOp.WriteState(locA, Expr.add(new Expr.Load(locA, ValueType.INT), Expr.ONE_INT, ValueType.INT), false, 2),
                        new IrOp.WriteState(locB, Expr.Const.ofInt(2), false, 3),
                        new IrOp.WriteState(locB, Expr.add(new Expr.Load(locB, ValueType.INT), Expr.ONE_INT, ValueType.INT), false, 4),
                        new IrOp.WriteState(locC, Expr.Const.ofInt(3), false, 5),
                        new IrOp.WriteState(locC, Expr.add(new Expr.Load(locC, ValueType.INT), Expr.ONE_INT, ValueType.INT), false, 6),
                        middleOp,
                        new IrOp.WriteState(locA, Expr.add(new Expr.Load(locA, ValueType.INT), Expr.ONE_INT, ValueType.INT), false, 8),
                        new IrOp.WriteState(locB, Expr.add(new Expr.Load(locB, ValueType.INT), Expr.ONE_INT, ValueType.INT), false, 9),
                        new IrOp.WriteState(locC, Expr.add(new Expr.Load(locC, ValueType.INT), Expr.ONE_INT, ValueType.INT), false, 10)
                ), ConstPool.EMPTY);

        SemanticToCfgLowerer lowerer = new SemanticToCfgLowerer(true, true, false, false);

        // Case 1: Call to disjoint callee -> 0 mid-body SlotFlush, 0 mid-body SlotLoad!
        IrFunction cDisjoint = makeCaller.apply(new IrOp.Call(new Callee.Direct(fnDisjoint.id()), List.of(), 1, 7));
        IrPack pDisjoint = IrPack.builder()
                .dummyObjective("obj_a").dummyObjective("obj_b").dummyObjective("obj_c").dummyObjective("obj_other")
                .addFunction(fnDisjoint).addFunction(cDisjoint).build();
        LoweredFunction lDisjoint = lowerer.lower(cDisjoint, pDisjoint);
        IrVerifier.assertValid(lDisjoint);
        assertEquals(3, lDisjoint.promotedSlots().size());
        assertEquals(0, countNonExitInsts(lDisjoint, i -> i instanceof LoweredInst.SlotFlush),
                "Calling disjoint-objective callee MUST flush 0 unrelated promoted slots");
        assertEquals(0, countNonExitInsts(lDisjoint, i -> i instanceof LoweredInst.SlotLoad),
                "Calling disjoint-objective callee MUST reload 0 unrelated promoted slots");

        // Case 2: Call to read-only callee reading #a -> flushes ONLY #a, reloads 0!
        IrFunction cReadA = makeCaller.apply(new IrOp.Call(new Callee.Direct(fnReadA.id()), List.of(), 1, 7));
        IrPack pReadA = IrPack.builder()
                .dummyObjective("obj_a").dummyObjective("obj_b").dummyObjective("obj_c").dummyObjective("obj_other")
                .addFunction(fnReadA).addFunction(cReadA).build();
        LoweredFunction lReadA = lowerer.lower(cReadA, pReadA);
        IrVerifier.assertValid(lReadA);
        assertEquals(1, countNonExitInsts(lReadA, i -> i instanceof LoweredInst.SlotFlush sf && sf.slot().equals(slotA)),
                "Read-only callee reading #a must flush #a");
        assertEquals(1, countNonExitInsts(lReadA, i -> i instanceof LoweredInst.SlotFlush),
                "Read-only callee reading #a must NOT flush unrelated #b/#c");
        assertEquals(0, countNonExitInsts(lReadA, i -> i instanceof LoweredInst.SlotLoad),
                "Read-only callee must NOT reload any promoted slot");

        // Case 3: Call to callee writing #b -> flushes ONLY #b and reloads ONLY #b!
        IrFunction cWriteB = makeCaller.apply(new IrOp.Call(new Callee.Direct(fnWriteB.id()), List.of(), 1, 7));
        IrPack pWriteB = IrPack.builder()
                .dummyObjective("obj_a").dummyObjective("obj_b").dummyObjective("obj_c")
                .addFunction(fnWriteB).addFunction(cWriteB).build();
        LoweredFunction lWriteB = lowerer.lower(cWriteB, pWriteB);
        IrVerifier.assertValid(lWriteB);
        assertEquals(1, countNonExitInsts(lWriteB, i -> i instanceof LoweredInst.SlotFlush sf && sf.slot().equals(slotB)));
        assertEquals(1, countNonExitInsts(lWriteB, i -> i instanceof LoweredInst.SlotFlush));
        assertEquals(1, countNonExitInsts(lWriteB, i -> i instanceof LoweredInst.SlotLoad sl && sl.slot().equals(slotB)));
        assertEquals(1, countNonExitInsts(lWriteB, i -> i instanceof LoweredInst.SlotLoad));

        // Case 4: Call to recursive callee mutating ONLY #c -> flushes & reloads ONLY #c!
        IrFunction cRecC = makeCaller.apply(new IrOp.Call(new Callee.Direct(fnRecC.id()), List.of(), 1, 7));
        IrPack pRecC = IrPack.builder()
                .dummyObjective("obj_a").dummyObjective("obj_b").dummyObjective("obj_c").dummyObjective("obj_other")
                .addFunction(fnRecC).addFunction(cRecC).build();
        LoweredFunction lRecC = lowerer.lower(cRecC, pRecC);
        IrVerifier.assertValid(lRecC);
        assertEquals(1, countNonExitInsts(lRecC, i -> i instanceof LoweredInst.SlotFlush sf && sf.slot().equals(slotC)));
        assertEquals(1, countNonExitInsts(lRecC, i -> i instanceof LoweredInst.SlotFlush));
        assertEquals(1, countNonExitInsts(lRecC, i -> i instanceof LoweredInst.SlotLoad sl && sl.slot().equals(slotC)));
        assertEquals(1, countNonExitInsts(lRecC, i -> i instanceof LoweredInst.SlotLoad));

        // Case 5: Call to missing/unknown callee -> conservatively flushes & reloads ALL 3 promoted slots!
        IrFunction cUnknown = makeCaller.apply(new IrOp.Call(new Callee.Direct(ResourceId.parse("h3:missing")), List.of(), 1, 7));
        IrPack pUnknown = IrPack.builder()
                .dummyObjective("obj_a").dummyObjective("obj_b").dummyObjective("obj_c")
                .addFunction(cUnknown).build();
        LoweredFunction lUnknown = lowerer.lower(cUnknown, pUnknown);
        IrVerifier.assertValid(lUnknown);
        assertEquals(3, countNonExitInsts(lUnknown, i -> i instanceof LoweredInst.SlotFlush),
                "Unknown callee MUST conservatively flush all 3 promoted slots");
        assertEquals(3, countNonExitInsts(lUnknown, i -> i instanceof LoweredInst.SlotLoad),
                "Unknown callee MUST conservatively reload all 3 promoted slots");

        // Case 6: Non-Call barrier site (ForEachEntity with selector reading ONLY obj_a) -> flushes ONLY #a!
        IrFunction cForEach = makeCaller.apply(new IrOp.ForEachEntity(
                SelectorPlan.parse("@e[scores={obj_a=1..10}]"), null, 99, Region.EMPTY, 7));
        IrPack pForEach = IrPack.builder()
                .dummyObjective("obj_a").dummyObjective("obj_b").dummyObjective("obj_c")
                .addFunction(cForEach).build();
        LoweredFunction lForEach = lowerer.lower(cForEach, pForEach);
        IrVerifier.assertValid(lForEach);
        assertEquals(1, countNonExitInsts(lForEach, i -> i instanceof LoweredInst.SlotFlush sf && sf.slot().equals(slotA)));
        assertEquals(1, countNonExitInsts(lForEach, i -> i instanceof LoweredInst.SlotFlush),
                "ForEachEntity selector reading only obj_a must flush ONLY #a, not #b/#c");
    }

    // =========================================================================
    // 2. Lexical Scope Slot Recycling (Cliff 2)
    // =========================================================================

    @Test
    void sequentialForEachAndCaptureResultRecycleCtxSaveSlotsAndForkLoopIds() {
        List<IrOp> ops = new ArrayList<>(1000);
        SelectorPlan sel = SelectorPlan.parse("@e[tag=worker]");
        StateLoc.EntityPath sink = new StateLoc.EntityPath(EntityRef.SELF, CompiledPath.parse("Custom"));

        for (int i = 0; i < 500; i++) {
            // ForEachEntity that writes Ctx.X (allocates both forkLoopId and ctxSaveSlot)
            ops.add(new IrOp.ForEachEntity(sel, null, 1,
                    Region.of(new IrOp.WriteState(StateLoc.CTX_X,
                            Expr.add(new Expr.Load(StateLoc.CTX_X, ValueType.DOUBLE), Expr.Const.ofDouble(1.0), ValueType.DOUBLE),
                            false, i + 1)),
                    i + 1));
            // CaptureResult with EntityPath sink (allocates boundCtxSaveSlot)
            ops.add(new IrOp.CaptureResult(StoreMode.RESULT, sink, NumericType.INT, 1.0,
                    Region.of(new IrOp.WriteState(new StateLoc.Score(ScoreSlot.dummyNamed("#tmp", "s")),
                            Expr.Const.ofInt(i), false, 600 + i)),
                    600 + i));
        }

        IrFunction fn = new IrFunction(ResourceId.parse("cliff2:seq500"), FunctionKind.PLAIN, List.of(),
                new Region(ops), ConstPool.EMPTY);
        IrPack pack = IrPack.builder().dummyObjective("s").addFunction(fn).build();
        LoweredFunction lowered = new SemanticToCfgLowerer(false, true, false, false).lower(fn, pack);
        IrVerifier.assertValid(lowered);

        assertTrue(lowered.ctxSaveSlotCount() <= 4,
                "500 sequential ForEachEntity + CaptureResult scopes MUST recycle ctxSaveSlots (got "
                        + lowered.ctxSaveSlotCount() + ")");
        assertEquals(1, lowered.ctxSaveSlotCount(), "Sequential sibling scopes should reuse slot 0");
        assertEquals(1, lowered.forkLoopCount(), "500 sequential ForEachEntity loops should reuse forkLoopId 0");

        // Nested scopes (depth 4 where BOTH outer & inner ForEachEntity mutate Ctx + 2 CaptureResults)
        // MUST allocate 4 distinct concurrent slots, then recycle them across subsequent siblings!
        Region innerMost = Region.of(new IrOp.WriteState(StateLoc.CTX_X, Expr.Const.ofDouble(5.0), false, 10));
        IrOp nested = new IrOp.CaptureResult(StoreMode.RESULT, sink, NumericType.INT, 1.0,
                Region.of(new IrOp.ForEachEntity(sel, null, 1,
                        Region.of(
                                new IrOp.WriteState(StateLoc.CTX_Y, Expr.Const.ofDouble(70.0), false, 2),
                                new IrOp.CaptureResult(StoreMode.RESULT, sink, NumericType.INT, 1.0,
                                        Region.of(new IrOp.ForEachEntity(sel, null, 2, innerMost, 4)), 3)), 2)), 1);
        IrFunction nestedFn = new IrFunction(ResourceId.parse("cliff2:nested4"), FunctionKind.PLAIN, List.of(),
                Region.of(nested, nested, nested), ConstPool.EMPTY);
        IrPack nestedPack = IrPack.builder().addFunction(nestedFn).build();
        LoweredFunction nestedLow = new SemanticToCfgLowerer(false, true, false, false).lower(nestedFn, nestedPack);
        IrVerifier.assertValid(nestedLow);
        assertEquals(4, nestedLow.ctxSaveSlotCount(), "Depth-4 nested Capture/ForEach needs exactly 4 concurrent ctxSaveSlots");
        assertEquals(2, nestedLow.forkLoopCount(), "Depth-2 nested ForEach needs exactly 2 concurrent forkLoopIds");

        // Read-only ForEachEntity (saveMask == 0) should allocate 0 ctxSaveSlots
        IrFunction roFn = new IrFunction(ResourceId.parse("cliff2:ro_foreach"), FunctionKind.PLAIN, List.of(),
                Region.of(new IrOp.ForEachEntity(sel, null, 1,
                        Region.of(new IrOp.WriteState(new StateLoc.Score(ScoreSlot.dummyNamed("#x", "s")), Expr.ONE_INT, false, 1)), 1)),
                ConstPool.EMPTY);
        LoweredFunction roLow = new SemanticToCfgLowerer(false).lower(roFn, IrPack.builder().dummyObjective("s").addFunction(roFn).build());
        IrVerifier.assertValid(roLow);
        assertEquals(0, roLow.ctxSaveSlotCount(), "ForEachEntity with saveMask == 0 must not allocate unused ctxSaveSlots");
    }

    // =========================================================================
    // 3. Layer-2 CfgSccpPass Completeness (H5)
    // =========================================================================

    @Test
    void cfgSccpFoldsAlgebraicIdentitiesUnderStructuralOnlyAndAffineOffsets() {
        // Under default structuralOnly(), Layer-1 Mem2RegAndDsePass is OFF; Layer-2 CfgSccpPass MUST fold `Ctx.X + 0.0`!
        IrPack raw = new McFunctionParser.PackSourceBuilder()
                .function("h5:pos_zero", """
                        execute positioned ~0 ~0 ~0 run setblock ~ ~ ~ minecraft:stone
                        """)
                .function("h5:pos_compose", """
                        execute positioned ~1 ~ ~ positioned ~2 ~ ~ run setblock ~ ~ ~ minecraft:stone
                        """)
                .build();
        IrPack structPack = IrPassPipeline.structuralOnly().run(raw);

        // 1. positioned ~0 ~0 ~0 -> CfgSccpPass folds Ctx.X + 0.0 -> Ctx.X and eliminates self-writes!
        IrFunction posZeroFn = structPack.function(ResourceId.parse("h5:pos_zero"));
        LoweredFunction posZeroOpt = new SemanticToCfgLowerer(true, true, true, false).lower(posZeroFn, structPack);
        IrVerifier.assertValid(posZeroOpt);
        int ctxWrites = countInsts(posZeroOpt, i -> i instanceof LoweredInst.WriteStateInst ws && ws.target() instanceof StateLoc.Ctx);
        assertEquals(0, ctxWrites, "positioned ~0 ~0 ~0 MUST eliminate all Ctx writes via CfgSccpPass + CfgDsePass under structuralOnly()");

        // 2. positioned ~1 ~ ~ positioned ~2 ~ ~ -> composes to a single +3.0 offset!
        IrFunction posCompFn = structPack.function(ResourceId.parse("h5:pos_compose"));
        LoweredFunction posCompRaw = new SemanticToCfgLowerer(false, true, false, false).lower(posCompFn, structPack);
        CfgSsaOptimizer.Result posCompOpt = CfgSsaOptimizer.optimize(
                posCompRaw, structPack, new AnalysisManager(), CfgSsaOptimizer.Options.allEnabledVerified());
        boolean hasComposedPlusThree = false;
        for (BasicBlock bb : posCompOpt.function().blocks()) {
            for (LoweredInst inst : bb.instructions()) {
                if (inst instanceof LoweredInst.WriteStateInst ws && ws.target().equals(StateLoc.CTX_X)
                        && ws.value() instanceof Expr.Binary b && b.op() == Expr.BinaryOp.ADD
                        && b.rhs() instanceof Expr.Const c && c.asDouble() == 3.0) {
                    hasComposedPlusThree = true;
                }
            }
        }
        assertTrue(hasComposedPlusThree, "positioned ~1 ~ ~ positioned ~2 ~ ~ MUST compose to +3.0 in Layer-2 CfgSccpPass!");

        // 3. Always runs foldExpr even when 0 SSA constants were substituted (`x * 1`, `!!cond`, `Ctx.X + 0.0`)
        StateLoc.Local lx = new StateLoc.Local(1, ValueType.INT);
        StateLoc.Local lb = new StateLoc.Local(2, ValueType.BOOL);
        ScoreSlot out = ScoreSlot.dummyNamed("#out", "s");
        Expr unsubMulOne = Expr.mul(new Expr.Load(lx, ValueType.INT), Expr.ONE_INT, ValueType.INT);
        Expr doubleNot = new Expr.Unary(Expr.UnaryOp.NOT,
                new Expr.Unary(Expr.UnaryOp.NOT, new Expr.Load(lb, ValueType.BOOL), ValueType.BOOL), ValueType.BOOL);
        List<BasicBlock> blocks = List.of(
                new BasicBlock(0, List.of(
                        new LoweredInst.WriteStateInst(StateLoc.CTX_X,
                                Expr.add(new Expr.Load(StateLoc.CTX_X, ValueType.DOUBLE), Expr.ZERO_DBL, ValueType.DOUBLE), -1, false, 1),
                        new LoweredInst.WriteStateInst(new StateLoc.Score(out), unsubMulOne, -1, false, 2),
                        new LoweredInst.CondBranch(doubleNot, 1, 2, false, 3)
                )),
                new BasicBlock(1, List.of(new LoweredInst.Jump(2, 4))),
                new BasicBlock(2, List.of(new LoweredInst.ExitInst(5)))
        );
        LoweredFunction manualFn = new LoweredFunction(ResourceId.parse("h5:zero_sub_fold"), FunctionKind.PLAIN,
                List.of(), "", List.of(), Map.of(1, ValueType.INT, 2, ValueType.BOOL),
                0, 0, 0, StateLoc.CTX_ALL_MASK, 2, blocks, List.of(), false);
        CfgSccpPass.SccpResult sr = CfgSccpPass.run(manualFn, CfgGraph.build(manualFn), LocalSsaForm.build(manualFn));
        IrVerifier.assertValid(sr.function());

        List<LoweredInst> b0 = sr.function().blocks().get(0).instructions();
        assertTrue(b0.stream().noneMatch(i -> i instanceof LoweredInst.WriteStateInst ws && ws.target().equals(StateLoc.CTX_X)),
                "Ctx.X = Ctx.X + 0.0 MUST fold to Ctx.X = Ctx.X and be eliminated as a self-write");
        LoweredInst.WriteStateInst outWrite = (LoweredInst.WriteStateInst) b0.get(0);
        assertEquals(new Expr.Load(lx, ValueType.INT), outWrite.value(), "x * 1 MUST fold to x with 0 SCCP substitutions");
        LoweredInst.CondBranch cb = (LoweredInst.CondBranch) b0.get(1);
        assertEquals(new Expr.Load(lb, ValueType.BOOL), cb.cond(), "!!cond MUST fold to cond with 0 SCCP substitutions");
    }

    @Test
    void cfgSccpFoldsConstantScoreDivModAndPreservesDivByZeroAndUnmodifiedCtxSaveRestore() {
        ScoreSlot sDiv = ScoreSlot.dummyNamed("#div", "s");
        ScoreSlot sMod = ScoreSlot.dummyNamed("#mod", "s");
        ScoreSlot sZeroDiv = ScoreSlot.dummyNamed("#zdiv", "s");
        ScoreSlot sZeroMod = ScoreSlot.dummyNamed("#zmod", "s");
        ScoreSlot sOut = ScoreSlot.dummyNamed("#out", "s");

        List<PromotedSlot> promoted = List.of(
                new PromotedSlot(0, sDiv, "#div", "s"),
                new PromotedSlot(1, sMod, "#mod", "s"),
                new PromotedSlot(2, sZeroDiv, "#zdiv", "s"),
                new PromotedSlot(3, sZeroMod, "#zmod", "s"),
                new PromotedSlot(4, sOut, "#out", "s")
        );

        List<BasicBlock> blocks = List.of(
                new BasicBlock(0, List.of(
                        // Unmodified CtxSave/CtxRestore wrapping a Ctx.X + 0.0 self-write
                        new LoweredInst.CtxSave(0, StateLoc.CTX_POS_MASK, 1),
                        new LoweredInst.WriteStateInst(StateLoc.CTX_X,
                                Expr.add(new Expr.Load(StateLoc.CTX_X, ValueType.DOUBLE), Expr.ZERO_DBL, ValueType.DOUBLE), -1, false, 2),
                        new LoweredInst.CtxRestore(0, StateLoc.CTX_POS_MASK, 3),
                        // Constant score.div: Math.floorDiv(-7, 3) == -3
                        new LoweredInst.WriteStateInst(new StateLoc.Score(sDiv), Expr.Const.ofInt(-7), 0, false, 4),
                        new LoweredInst.IntrinsicInst(OpRegistry.SCORE_DIV,
                                List.of(Expr.Const.ofObj(sDiv), Expr.Const.ofInt(3)), -1, true, 5),
                        // Constant score.mod: Math.floorMod(-7, 3) == 2
                        new LoweredInst.WriteStateInst(new StateLoc.Score(sMod), Expr.Const.ofInt(-7), 1, false, 6),
                        new LoweredInst.IntrinsicInst(OpRegistry.SCORE_MOD,
                                List.of(Expr.Const.ofObj(sMod), Expr.Const.ofInt(3)), -1, false, 7),
                        // Downstream propagation of folded results: (-3) + 2 == -1
                        new LoweredInst.WriteStateInst(new StateLoc.Score(sOut),
                                Expr.add(new Expr.Load(new StateLoc.Score(sDiv), ValueType.INT),
                                        new Expr.Load(new StateLoc.Score(sMod), ValueType.INT), ValueType.INT), 4, false, 8),
                        // Div-by-zero MUST be preserved!
                        new LoweredInst.WriteStateInst(new StateLoc.Score(sZeroDiv), Expr.Const.ofInt(10), 2, false, 9),
                        new LoweredInst.IntrinsicInst(OpRegistry.SCORE_DIV,
                                List.of(Expr.Const.ofObj(sZeroDiv), Expr.ZERO_INT), -1, true, 10),
                        new LoweredInst.WriteStateInst(new StateLoc.Score(sZeroMod), Expr.Const.ofInt(10), 3, false, 11),
                        new LoweredInst.IntrinsicInst(OpRegistry.SCORE_MOD,
                                List.of(Expr.Const.ofObj(sZeroMod), Expr.ZERO_INT), -1, true, 12),
                        new LoweredInst.Jump(1, 13)
                )),
                new BasicBlock(1, List.of(new LoweredInst.ExitInst(13)))
        );

        LoweredFunction fn = new LoweredFunction(ResourceId.parse("h5:divmod"), FunctionKind.PLAIN,
                List.of(), "", promoted, Map.of(), 1, 0, 0, StateLoc.CTX_ALL_MASK, 1, blocks, List.of(), false);
        CfgSccpPass.SccpResult sr = CfgSccpPass.run(fn, CfgGraph.build(fn), LocalSsaForm.build(fn));
        IrVerifier.assertValid(sr.function());

        List<LoweredInst> b0 = sr.function().blocks().get(0).instructions();
        assertEquals(0, countInsts(sr.function(), i -> i instanceof LoweredInst.CtxSave || i instanceof LoweredInst.CtxRestore),
                "Unmodified CtxSave/CtxRestore pair must be eliminated after Ctx.X = Ctx.X self-write removal");

        // Verify #div folded to WriteStateInst(-3, captureResult=true) and #mod folded to WriteStateInst(2)
        assertTrue(b0.stream().anyMatch(i -> i instanceof LoweredInst.WriteStateInst ws
                && ws.targetPromotedIdx() == 0 && ws.value().equals(Expr.Const.ofInt(-3)) && ws.captureResult()),
                "score.div(-7, 3) MUST fold to WriteStateInst(-3) preserving captureResult");
        assertTrue(b0.stream().anyMatch(i -> i instanceof LoweredInst.WriteStateInst ws
                && ws.targetPromotedIdx() == 1 && ws.value().equals(Expr.Const.ofInt(2))),
                "score.mod(-7, 3) MUST fold to WriteStateInst(2)");
        assertTrue(b0.stream().anyMatch(i -> i instanceof LoweredInst.WriteStateInst ws
                && ws.targetPromotedIdx() == 4 && ws.value().equals(Expr.Const.ofInt(-1))),
                "Downstream #div + #mod MUST propagate constant -3 + 2 = -1");

        // Verify div-by-zero intrinsics are preserved!
        assertEquals(1, countInsts(sr.function(), i -> i instanceof LoweredInst.IntrinsicInst ii && ii.desc().equals(OpRegistry.SCORE_DIV)),
                "Div-by-zero score.div MUST be preserved");
        assertEquals(1, countInsts(sr.function(), i -> i instanceof LoweredInst.IntrinsicInst ii && ii.desc().equals(OpRegistry.SCORE_MOD)),
                "Mod-by-zero score.mod MUST be preserved");
    }

    // =========================================================================
    // 4. DominatorTree Euler Tour O(1) dominates() Parity
    // =========================================================================

    @Test
    void dominatorTreeEulerTourMatchesIdomWalkOnComplexAndDeepCfgs() {
        // Complex CFG: diamonds, nested loops, switch, multi-exit, unreachable island
        ScoreSlot s = ScoreSlot.dummyNamed("#x", "s");
        Expr cond = Expr.eq(new Expr.Load(new StateLoc.Score(s), ValueType.INT), Expr.ONE_INT);
        List<BasicBlock> complexBlocks = List.of(
                new BasicBlock(0, List.of(new LoweredInst.CondBranch(cond, 1, 2, false, 1))),
                new BasicBlock(1, List.of(new LoweredInst.Jump(3, 2))),
                new BasicBlock(2, List.of(new LoweredInst.SwitchInst(new Expr.Load(new StateLoc.Score(s), ValueType.INT),
                        new int[]{1, 2}, new int[]{3, 4}, 5, 3))),
                new BasicBlock(3, List.of(new LoweredInst.CondBranch(cond, 6, 4, false, 4))),
                new BasicBlock(4, List.of(new LoweredInst.CondBranch(cond, 3, 7, false, 5))), // backedge 4 -> 3
                new BasicBlock(5, List.of(new LoweredInst.Jump(7, 6))),
                new BasicBlock(6, List.of(new LoweredInst.CondBranch(cond, 6, 7, false, 7))), // self-loop 6 -> 6
                new BasicBlock(7, List.of(new LoweredInst.ExitInst(8))),
                new BasicBlock(8, List.of(new LoweredInst.Jump(7, 9))) // unreachable block
        );
        LoweredFunction complexFn = new LoweredFunction(ResourceId.parse("dom:complex"), FunctionKind.PLAIN,
                List.of(), "", List.of(), Map.of(), 0, 0, 0, 0, 7, complexBlocks, List.of(), false);
        CfgGraph cfg = CfgGraph.build(complexFn);

        for (DominatorTree dom : List.of(DominatorTree.compute(cfg), DominatorTree.computePostDominators(cfg))) {
            int n = dom.blockCount();
            for (int a = 0; a < n; a++) {
                for (int b = 0; b < n; b++) {
                    boolean expected = naiveIdomDominates(dom, a, b);
                    assertEquals(expected, dom.dominates(a, b),
                            "postDom=" + dom.isPostDominator() + " mismatch for dominates(" + a + ", " + b + ")");
                    assertEquals(a != b && expected, dom.strictlyDominates(a, b));
                }
            }
        }

        // Deep chain of 2,000 blocks: verifies iterative Euler-tour DFS (zero StackOverflow!) and exact O(1) answers
        int depth = 2_000;
        List<BasicBlock> chain = new ArrayList<>(depth);
        for (int i = 0; i < depth - 1; i++) {
            chain.add(new BasicBlock(i, List.of(new LoweredInst.Jump(i + 1, i + 1))));
        }
        chain.add(new BasicBlock(depth - 1, List.of(new LoweredInst.ExitInst(depth))));
        LoweredFunction deepFn = new LoweredFunction(ResourceId.parse("dom:deep"), FunctionKind.PLAIN,
                List.of(), "", List.of(), Map.of(), 0, 0, 0, 0, depth - 1, chain, List.of(), false);
        DominatorTree deepDom = DominatorTree.compute(deepFn);
        assertTrue(deepDom.dominates(0, depth - 1));
        assertTrue(deepDom.dominates(500, 1500));
        assertFalse(deepDom.dominates(1500, 500));
        assertTrue(deepDom.dominates(1234, 1234));
    }

    private static boolean naiveIdomDominates(DominatorTree dom, int a, int b) {
        if (!dom.isReachable(a) || !dom.isReachable(b)) return false;
        int cur = b;
        while (cur != -1) {
            if (cur == a) return true;
            cur = dom.idom(cur);
        }
        return false;
    }

    // =========================================================================
    // 5. Scaling (ForEachFusionPass, ScoreEffect) & CfgDsePass SlotLoad/SlotFlush
    // =========================================================================

    @Test
    void forEachFusionScalesLinearlyFor1000FusibleLoopsAndScoreEffectIndexParity() {
        // 1,000 consecutive fusible ForEachEntity ops touching 1,000 distinct fake-player scores on the SAME objective
        SelectorPlan sel = SelectorPlan.parse("@e[tag=anim]");
        List<IrOp> loops = new ArrayList<>(1_000);
        for (int i = 0; i < 1_000; i++) {
            ScoreSlot slot = ScoreSlot.dummyNamed("#k" + i, "s");
            loops.add(new IrOp.ForEachEntity(sel, null, i + 1,
                    Region.of(new IrOp.WriteState(new StateLoc.Score(slot), Expr.Const.ofInt(i), false, i + 1)),
                    i + 1));
        }
        IrFunction fn = new IrFunction(ResourceId.parse("scale:fuse1000"), FunctionKind.PLAIN, List.of(),
                new Region(loops), ConstPool.EMPTY);
        IrPack pack = IrPack.builder().dummyObjective("s").addFunction(fn).build();

        IrPack fused = new ForEachFusionPass().run(pack);
        IrVerifier.assertValid(fused);
        IrFunction fusedFn = fused.function(fn.id());
        assertEquals(1, fusedFn.body().ops().size(), "All 1,000 fusible ForEachEntity ops MUST fuse into 1 loop");
        IrOp.ForEachEntity only = assertInstanceOf(IrOp.ForEachEntity.class, fusedFn.body().ops().get(0));
        assertEquals(1_000, only.body().ops().size(), "Fused loop body must preserve all 1,000 inner ops");

        // Verify exact Vanilla semantic equivalence before & after 1,000-loop fusion!
        MockWorld wRaw = new MockWorld();
        MockEntity eRaw = wRaw.spawnEntity("minecraft:armor_stand", "anim1", 0, 64, 0, "anim");
        MockWorld wFused = wRaw.deepCopy();
        new VanillaReferenceInterpreter(pack).execute(fn.id(), wRaw, eRaw, 0, 64, 0, 0, 0,
                VanillaReferenceInterpreter.ExecConfig.VANILLA_DEFAULT);
        new VanillaReferenceInterpreter(fused).execute(fn.id(), wFused, wFused.allEntities().get(0), 0, 64, 0, 0, 0,
                VanillaReferenceInterpreter.ExecConfig.VANILLA_DEFAULT);
        wRaw.assertEquivalentTo(wFused);
        assertEquals(999, wFused.getScore("#k999", "s"));

        // ScoreEffect indexed anyDummyAlias parity: large disjoint sets & aliasing edge cases
        Set<ScoreEffect.DummyKey> keysA = new LinkedHashSet<>();
        Set<ScoreEffect.DummyKey> keysB = new LinkedHashSet<>();
        for (int i = 0; i < 300; i++) {
            keysA.add(new ScoreEffect.DummyKey("N:#a" + i, "obj_a"));
            keysB.add(new ScoreEffect.DummyKey("N:#b" + i, "obj_b"));
        }
        ScoreEffect effA = new ScoreEffect(Set.of(), keysA, false, false, Set.of(), Set.of(), false, false);
        ScoreEffect effB = new ScoreEffect(keysB, Set.of(), false, false, Set.of(), Set.of(), false, false);
        assertFalse(effA.conflictsWith(effB), "Disjoint objectives must short-circuit with zero conflict");

        // Same objective, distinct fake players -> no conflict
        Set<ScoreEffect.DummyKey> sameObjFake = new LinkedHashSet<>();
        for (int i = 0; i < 300; i++) {
            sameObjFake.add(new ScoreEffect.DummyKey("N:#other" + i, "obj_a"));
        }
        ScoreEffect effSameObjFake = new ScoreEffect(sameObjFake, Set.of(), false, false, Set.of(), Set.of(), false, false);
        assertFalse(effA.conflictsWith(effSameObjFake));

        // @s vs player-nameable Alice aliases; @s vs @s (with disjoint fake players) aliases same-entity but NOT cross-entity!
        Set<ScoreEffect.DummyKey> withAlice = new LinkedHashSet<>(keysA);
        withAlice.add(new ScoreEffect.DummyKey("N:Alice", "obj_a"));
        Set<ScoreEffect.DummyKey> withSelfA = new LinkedHashSet<>(keysA);
        withSelfA.add(new ScoreEffect.DummyKey(ScoreEffect.DummyKey.SELF_MARKER, "obj_a"));
        Set<ScoreEffect.DummyKey> withSelfB = new LinkedHashSet<>(sameObjFake);
        withSelfB.add(new ScoreEffect.DummyKey(ScoreEffect.DummyKey.SELF_MARKER, "obj_a"));
        ScoreEffect effAlice = new ScoreEffect(Set.of(), withAlice, false, false, Set.of(), Set.of(), false, false);
        ScoreEffect effSelfA = new ScoreEffect(withSelfA, withSelfA, false, false, Set.of(), Set.of(), false, false);
        ScoreEffect effSelfB = new ScoreEffect(withSelfB, withSelfB, false, false, Set.of(), Set.of(), false, false);
        assertTrue(effAlice.conflictsWith(effSelfB), "Player-nameable Alice MUST alias @s");
        assertTrue(effAlice.conflictsCrossEntity(effSelfB), "Player-nameable Alice MUST alias @s cross-entity");
        assertTrue(effSelfA.conflictsWith(effSelfB), "@s MUST conflict with @s same-entity");
        assertFalse(effSelfA.conflictsCrossEntity(effSelfB), "@s MUST NOT conflict with @s cross-entity");
    }

    @Test
    void cfgDseEliminatesDeadSlotLoadAndCleanSlotFlushWhileStayingSound() {
        ScoreSlot sx = ScoreSlot.dummyNamed("#x", "s");
        ScoreSlot sy = ScoreSlot.dummyNamed("#y", "s");
        List<PromotedSlot> promX = List.of(new PromotedSlot(0, sx, "#x", "s"));
        List<PromotedSlot> promXY = List.of(
                new PromotedSlot(0, sx, "#x", "s"),
                new PromotedSlot(1, sy, "#y", "s"));
        IrPack pack = IrPack.builder().dummyObjective("s").build();
        EffectAnalyzer ea = new EffectAnalyzer(pack);
        ContextLivenessAnalysis cl = new ContextLivenessAnalysis(pack, ea);

        // 1. Read-only promoted slot #x -> Exit clean SlotFlush(#x) eliminated, entry SlotLoad(#x) KEPT!
        LoweredFunction readOnlyFn = new LoweredFunction(ResourceId.parse("dse:ro_slot"), FunctionKind.PLAIN,
                List.of(), "", promXY, Map.of(), 0, 0, 0, 0, 1,
                List.of(
                        new BasicBlock(0, List.of(
                                new LoweredInst.SlotLoad(0, sx, 1),
                                new LoweredInst.WriteStateInst(new StateLoc.Score(sy), new Expr.Load(new StateLoc.Score(sx), ValueType.INT), 1, false, 2),
                                new LoweredInst.Jump(1, 3)
                        )),
                        new BasicBlock(1, List.of(
                                new LoweredInst.SlotFlush(0, sx, 4), // CLEAN!
                                new LoweredInst.SlotFlush(1, sy, 5), // DIRTY!
                                new LoweredInst.ExitInst(6)
                        ))
                ), List.of(), false);
        CfgDsePass.DseResult roRes = CfgDsePass.run(readOnlyFn, pack, ea, cl);
        IrVerifier.assertValid(roRes.function());
        assertEquals(0, countInsts(roRes.function(), i -> i instanceof LoweredInst.SlotFlush sf && sf.promotedIdx() == 0),
                "Clean SlotFlush(#x) for read-only slot MUST be eliminated");
        assertEquals(1, countInsts(roRes.function(), i -> i instanceof LoweredInst.SlotFlush sf && sf.promotedIdx() == 1),
                "Dirty SlotFlush(#y) MUST be kept");
        assertEquals(1, countInsts(roRes.function(), i -> i instanceof LoweredInst.SlotLoad sl && sl.promotedIdx() == 0),
                "Live SlotLoad(#x) MUST be kept");

        // 2. Post-call SlotLoad(#x) immediately overwritten by WriteState(#x, 99) -> dead SlotLoad eliminated!
        LoweredFunction overLoadFn = new LoweredFunction(ResourceId.parse("dse:dead_load"), FunctionKind.PLAIN,
                List.of(), "", promX, Map.of(), 0, 0, 0, 0, 1,
                List.of(
                        new BasicBlock(0, List.of(
                                new LoweredInst.WriteStateInst(new StateLoc.Score(sx), Expr.Const.ofInt(1), 0, false, 1),
                                new LoweredInst.SlotFlush(0, sx, 2),
                                new LoweredInst.CallInst(new Callee.Direct(ResourceId.parse("dse:ext")), List.of(), 1, null, null, false, 1, 3),
                                new LoweredInst.SlotLoad(0, sx, 4), // DEAD: overwritten before any read, and clean prior to load!
                                new LoweredInst.WriteStateInst(new StateLoc.Score(sx), Expr.Const.ofInt(99), 0, false, 5),
                                new LoweredInst.Jump(1, 6)
                        )),
                        new BasicBlock(1, List.of(
                                new LoweredInst.SlotFlush(0, sx, 7),
                                new LoweredInst.ExitInst(8)
                        ))
                ), List.of(), false);
        CfgDsePass.DseResult overRes = CfgDsePass.run(overLoadFn, pack, ea, cl);
        IrVerifier.assertValid(overRes.function());
        assertEquals(0, countInsts(overRes.function(), i -> i instanceof LoweredInst.SlotLoad),
                "Dead SlotLoad(#x) overwritten before read MUST be eliminated");
        assertEquals(2, countInsts(overRes.function(), i -> i instanceof LoweredInst.SlotFlush),
                "Both dirty SlotFlush(#x) instructions MUST be kept");

        // 3. Post-call unused SlotLoad(#x) followed directly by Exit -> BOTH exit clean SlotFlush & dead SlotLoad eliminated!
        LoweredFunction unusedAfterCallFn = new LoweredFunction(ResourceId.parse("dse:unused_after_call"), FunctionKind.PLAIN,
                List.of(), "", promX, Map.of(), 0, 0, 0, 0, 1,
                List.of(
                        new BasicBlock(0, List.of(
                                new LoweredInst.WriteStateInst(new StateLoc.Score(sx), Expr.Const.ofInt(1), 0, false, 1),
                                new LoweredInst.SlotFlush(0, sx, 2),
                                new LoweredInst.CallInst(new Callee.Direct(ResourceId.parse("dse:ext")), List.of(), 1, null, null, false, 1, 3),
                                new LoweredInst.SlotLoad(0, sx, 4),
                                new LoweredInst.Jump(1, 5)
                        )),
                        new BasicBlock(1, List.of(
                                new LoweredInst.SlotFlush(0, sx, 6),
                                new LoweredInst.ExitInst(7)
                        ))
                ), List.of(), false);
        CfgDsePass.DseResult unusedRes = CfgDsePass.run(unusedAfterCallFn, pack, ea, cl);
        IrVerifier.assertValid(unusedRes.function());
        assertEquals(0, countInsts(unusedRes.function(), i -> i instanceof LoweredInst.SlotLoad),
                "Unused post-call SlotLoad(#x) MUST be eliminated once clean exit SlotFlush is removed");
        assertEquals(1, countInsts(unusedRes.function(), i -> i instanceof LoweredInst.SlotFlush),
                "Only pre-call dirty SlotFlush(#x) remains; redundant clean exit SlotFlush eliminated");

        // 4. SOUNDNESS NEGATIVE A: dirty SlotLoad (no prior SlotFlush!) MUST NOT be deleted because it clears dirtyMask!
        LoweredFunction dirtyLoadFn = new LoweredFunction(ResourceId.parse("dse:dirty_load"), FunctionKind.PLAIN,
                List.of(), "", promX, Map.of(), 0, 0, 0, 0, 1,
                List.of(
                        new BasicBlock(0, List.of(
                                new LoweredInst.WriteStateInst(new StateLoc.Score(sx), Expr.Const.ofInt(1), 0, false, 1),
                                new LoweredInst.SlotLoad(0, sx, 2), // dirtyMask(#x)==1 before this load -> MUST KEEP!
                                new LoweredInst.Jump(1, 3)
                        )),
                        new BasicBlock(1, List.of(
                                new LoweredInst.SlotFlush(0, sx, 4),
                                new LoweredInst.ExitInst(5)
                        ))
                ), List.of(), false);
        CfgDsePass.DseResult dirtyLoadRes = CfgDsePass.run(dirtyLoadFn, pack, ea, cl);
        IrVerifier.assertValid(dirtyLoadRes.function());
        assertEquals(1, countInsts(dirtyLoadRes.function(), i -> i instanceof LoweredInst.SlotLoad),
                "SlotLoad when dirtyMask may be 1 MUST NOT be eliminated");

        // 5. SOUNDNESS NEGATIVE B: Loop backedge makes header SlotFlush dirty -> MUST KEEP!
        Expr loopCond = Expr.eq(new Expr.Load(new StateLoc.Score(sx), ValueType.INT), Expr.ONE_INT);
        LoweredFunction loopFlushFn = new LoweredFunction(ResourceId.parse("dse:loop_flush"), FunctionKind.PLAIN,
                List.of(), "", promX, Map.of(), 0, 0, 0, 0, 2,
                List.of(
                        new BasicBlock(0, List.of(
                                new LoweredInst.SlotLoad(0, sx, 1),
                                new LoweredInst.Jump(1, 2)
                        )),
                        new BasicBlock(1, List.of(
                                new LoweredInst.SlotFlush(0, sx, 3), // Clean on iter 1, DIRTY on iter 2+ via backedge!
                                new LoweredInst.WriteStateInst(new StateLoc.Score(sx),
                                        Expr.add(new Expr.Load(new StateLoc.Score(sx), ValueType.INT), Expr.ONE_INT, ValueType.INT), 0, false, 4),
                                new LoweredInst.CondBranch(loopCond, 1, 2, false, 5)
                        )),
                        new BasicBlock(2, List.of(
                                new LoweredInst.SlotFlush(0, sx, 6),
                                new LoweredInst.ExitInst(7)
                        ))
                ), List.of(), false);
        CfgDsePass.DseResult loopFlushRes = CfgDsePass.run(loopFlushFn, pack, ea, cl);
        IrVerifier.assertValid(loopFlushRes.function());
        assertEquals(2, countInsts(loopFlushRes.function(), i -> i instanceof LoweredInst.SlotFlush),
                "Loop backedge dirties #x -> header AND exit SlotFlush(#x) MUST be kept!");

        // 6. SOUNDNESS NEGATIVE C: QuotaCheck bailout while #x is dirty -> Exit SlotFlush(#x) MUST be kept!
        LoweredFunction bailoutFlushFn = new LoweredFunction(ResourceId.parse("dse:bailout_flush"), FunctionKind.PLAIN,
                List.of(), "", promX, Map.of(), 0, 0, 0, 0, 1,
                List.of(
                        new BasicBlock(0, List.of(
                                new LoweredInst.WriteStateInst(new StateLoc.Score(sx), Expr.Const.ofInt(5), 0, false, 1),
                                new LoweredInst.QuotaCheck(1, 1, true, false, 2), // Bails out to exit block 1 while #x is dirty!
                                new LoweredInst.SlotFlush(0, sx, 3),
                                new LoweredInst.Jump(1, 4)
                        )),
                        new BasicBlock(1, List.of(
                                new LoweredInst.SlotFlush(0, sx, 5), // MUST KEEP due to QuotaCheck bailout!
                                new LoweredInst.ExitInst(6)
                        ))
                ), List.of(), false);
        CfgDsePass.DseResult bailRes = CfgDsePass.run(bailoutFlushFn, pack, ea, cl);
        IrVerifier.assertValid(bailRes.function());
        assertEquals(2, countInsts(bailRes.function(), i -> i instanceof LoweredInst.SlotFlush),
                "QuotaCheck bailout while #x is dirty MUST keep Exit SlotFlush(#x)!");

        // 7. Recycled CtxSave exact per-slot backward liveness: dead first CtxSave(0) dropped while live second CtxSave(0) kept!
        LoweredFunction recycledSaveFn = new LoweredFunction(ResourceId.parse("dse:recycled_save"), FunctionKind.PLAIN,
                List.of(), "", List.of(), Map.of(), 1, 0, 0, StateLoc.CTX_POS_MASK, 1,
                List.of(
                        new BasicBlock(0, List.of(
                                new LoweredInst.CtxSave(0, StateLoc.CTX_POS_MASK, 1),    // Dead! Overwritten by CtxSave(0) at line 3 before any restore!
                                new LoweredInst.WriteStateInst(StateLoc.CTX_X, Expr.Const.ofDouble(1.0), -1, false, 2),
                                new LoweredInst.CtxSave(0, StateLoc.CTX_POS_MASK, 3),    // Live! Restored at line 5
                                new LoweredInst.WriteStateInst(StateLoc.CTX_X, Expr.Const.ofDouble(2.0), -1, false, 4),
                                new LoweredInst.CtxRestore(0, StateLoc.CTX_POS_MASK, 5),
                                new LoweredInst.CtxMaterialize(6),
                                new LoweredInst.Jump(1, 7)
                        )),
                        new BasicBlock(1, List.of(new LoweredInst.ExitInst(7)))
                ), List.of(), false);
        CfgDsePass.DseResult recSaveRes = CfgDsePass.run(recycledSaveFn, pack, ea, cl);
        IrVerifier.assertValid(recSaveRes.function());
        assertEquals(1, countInsts(recSaveRes.function(), i -> i instanceof LoweredInst.CtxSave),
                "Dead first CtxSave(0) MUST be eliminated even though recycled slot 0 is live later!");
    }
}
