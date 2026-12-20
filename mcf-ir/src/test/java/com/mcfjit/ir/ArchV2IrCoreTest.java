package com.mcfjit.ir;

import com.mcfjit.ir.analysis.*;
import com.mcfjit.ir.lower.BasicBlock;
import com.mcfjit.ir.lower.LoweredFunction;
import com.mcfjit.ir.lower.LoweredInst;
import com.mcfjit.ir.lower.PromotedSlot;
import com.mcfjit.ir.lower.SemanticToCfgLowerer;
import com.mcfjit.ir.lower.opt.*;
import com.mcfjit.ir.model.*;
import com.mcfjit.ir.parser.McFunctionParser;
import com.mcfjit.ir.pass.IrPassPipeline;
import com.mcfjit.ir.verify.IrVerifier;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Comprehensive Wave-1 Track 1A (ADR-5) verification tests covering:
 * <ol>
 *   <li>Closed, compositional effect lattice ({@link EntityFieldId} composite masks &amp; value types,
 *       {@link EffectSummary} bossbar / observableIo / relational queries, operand-driven selector read effects,
 *       exact fine-grained ctx-kill math, {@code VANILLA_ACTION_CMD} / {@code TEMPLATE_ACTION_CMD})</li>
 *   <li>{@link Expr.Const} array equality, {@link IrTraversal}, and {@link IrVerifier} (Layer-1 + Layer-2 + SSA)</li>
 *   <li>Shared stateless {@link AnalysisManager} + concurrent stateless {@link IrPassPipeline}</li>
 *   <li>Layer-2 CFG + Dominator Tree + Natural Loops + SSA Optimizer (SCCP, GVN/CSE, CFG LICM over
 *       BOTH {@code Loop} AND {@code ForEachEntity}, Post-Dominator Fence Elim, Fixed-Point Backward DSE)</li>
 * </ol>
 */
class ArchV2IrCoreTest {

    // ---- 1. Composite EntityFieldId Masks & Single-Source ValueTypes ----

    @Test
    void compositeEntityFieldMasksAndSingleSourceValueTypes() {
        assertEquals(EntityFieldId.ALL_POS_MASK, EntityFieldId.POS_XYZ.bitMask());
        assertEquals(EntityFieldId.ALL_ROT_MASK, EntityFieldId.ROT_YP.bitMask());
        assertEquals(EntityFieldId.ALL_MOTION_MASK, EntityFieldId.MOTION_XYZ.bitMask());
        assertEquals(-1L, EntityFieldId.CUSTOM_MERGE.bitMask());

        // Composite writes overlap component reads (and vice versa)
        assertNotEquals(0L, EntityFieldId.POS_XYZ.bitMask() & EntityFieldId.POS_X.bitMask());
        assertNotEquals(0L, EntityFieldId.POS_XYZ.bitMask() & EntityFieldId.POS_Y.bitMask());
        assertNotEquals(0L, EntityFieldId.POS_XYZ.bitMask() & EntityFieldId.POS_Z.bitMask());
        assertNotEquals(0L, EntityFieldId.ROT_YP.bitMask() & EntityFieldId.ROT_YAW.bitMask());
        assertNotEquals(0L, EntityFieldId.ROT_YP.bitMask() & EntityFieldId.ROT_PITCH.bitMask());
        assertNotEquals(0L, EntityFieldId.MOTION_XYZ.bitMask() & EntityFieldId.MOTION_Y.bitMask());
        assertNotEquals(0L, EntityFieldId.CUSTOM_MERGE.bitMask() & EntityFieldId.NO_GRAVITY.bitMask());

        // EffectSummary conflict across composite POS_XYZ write and component POS_X read
        EffectSummary writePos = new StateLoc.EntityField(EntityRef.SELF, EntityFieldId.POS_XYZ).writeEffect();
        EffectSummary readPosX = new StateLoc.EntityField(EntityRef.SELF, EntityFieldId.POS_X).readEffect();
        EffectSummary readNoGrav = new StateLoc.EntityField(EntityRef.SELF, EntityFieldId.NO_GRAVITY).readEffect();
        assertTrue(writePos.conflictsWith(readPosX), "Writing POS_XYZ MUST conflict with reading POS_X");
        assertFalse(writePos.conflictsWith(readNoGrav), "Writing POS_XYZ should not conflict with unrelated NO_GRAVITY");

        // name= selector uses CUSTOM_MERGE.singleBit(): conflicts with CUSTOM_MERGE (-1L) but NOT NoGravity
        SelectorPlan namedSel = SelectorPlan.parse("@e[name=Bob]");
        EffectSummary noGravWrite = new StateLoc.EntityField(EntityRef.SELF, EntityFieldId.NO_GRAVITY).writeEffect();
        EffectSummary customMergeWrite = new StateLoc.EntityField(EntityRef.SELF, EntityFieldId.CUSTOM_MERGE).writeEffect();
        assertFalse(SelectorAliasAnalysis.requiresSnapshot(namedSel, noGravWrite),
                "@e[name=Bob] should NOT require snapshot on unrelated NoGravity write");
        assertTrue(SelectorAliasAnalysis.requiresSnapshot(namedSel, customMergeWrite),
                "@e[name=Bob] MUST require snapshot on CUSTOM_MERGE write");

        // Single source of truth for ValueType across all 39 EntityFieldId constants
        for (EntityFieldId f : EntityFieldId.values()) {
            assertNotNull(f.valueType());
            assertEquals(f.valueType(), new StateLoc.EntityField(EntityRef.SELF, f).valueType(),
                    "StateLoc.EntityField.valueType() must delegate to EntityFieldId.valueType() for " + f);
        }
        assertEquals(ValueType.BOOL, EntityFieldId.ON_GROUND.valueType());
        assertEquals(ValueType.BOOL, EntityFieldId.NO_AI.valueType());
        assertEquals(ValueType.INT, EntityFieldId.AIR.valueType());
        assertEquals(ValueType.INT, EntityFieldId.SELECTED_ITEM_SLOT.valueType());
        assertEquals(ValueType.INT, EntityFieldId.DISPLAY_START_INTERPOLATION.valueType());
        assertEquals(ValueType.DOUBLE, EntityFieldId.FALL_DISTANCE.valueType());
    }

    // ---- 2. Bossbar, ObservableIO & Centralized EffectSummary Relational Queries ----

    @Test
    void bossbarObservableIoAndRelationalQueriesOnEffectSummary() {
        StateLoc.Bossbar barVal = new StateLoc.Bossbar(ResourceId.parse("demo:hp"), false);
        EffectSummary barRead = barVal.readEffect();
        EffectSummary barWrite = barVal.writeEffect();

        assertTrue(barRead.readsBossbar());
        assertFalse(barRead.writesBossbar());
        assertTrue(barRead.isSideEffectFree());
        assertTrue(barWrite.writesBossbar());
        assertFalse(barWrite.isSideEffectFree());
        assertTrue(barWrite.conflictsWith(barRead));
        assertTrue(barWrite.conflictsWith(barWrite));
        assertTrue(barWrite.conflictsCrossEntity(barRead));

        // Parsed bossbar commands report bossbar effects without flushing unrelated dummy scores
        IrPack bossPack = new McFunctionParser.PackSourceBuilder()
                .dummyObjective("tmp")
                .function("demo:bar", """
                        bossbar set demo:hp value 50
                        bossbar get demo:hp value
                        """)
                .build();
        EffectAnalyzer ea = new EffectAnalyzer(bossPack);
        EffectSummary setEff = ea.analyzeOp(bossPack.function(ResourceId.parse("demo:bar")).body().ops().get(0));
        EffectSummary getEff = ea.analyzeOp(bossPack.function(ResourceId.parse("demo:bar")).body().ops().get(1));
        assertTrue(setEff.writesBossbar());
        assertTrue(getEff.readsBossbar());
        assertTrue(setEff.conflictsWith(getEff));
        assertFalse(setEff.requiresScoreFlush(Set.of(ScoreSlot.dummyNamed("#a", "tmp"))));

        // ObservableIO ordering on AUDIO_VISUAL_ONLY
        assertTrue(EffectSummary.AUDIO_VISUAL_ONLY.observableIo());
        assertFalse(EffectSummary.AUDIO_VISUAL_ONLY.isSideEffectFree(), "AUDIO_VISUAL_ONLY has observable client IO");
        assertFalse(EffectSummary.AUDIO_VISUAL_ONLY.mutatesState(), "AUDIO_VISUAL_ONLY does not mutate world state");
        assertTrue(EffectSummary.AUDIO_VISUAL_ONLY.conflictsWith(EffectSummary.AUDIO_VISUAL_ONLY),
                "Two observable IO ops (e.g. say A; say B) MUST NOT reorder");
        assertTrue(EffectSummary.AUDIO_VISUAL_ONLY.conflictsCrossEntity(EffectSummary.AUDIO_VISUAL_ONLY),
                "Two observable IO ForEachEntity loops MUST NOT interleave across entities");

        // Verify ForEachFusionPass refuses to fuse two `say` loops!
        IrPack ioPack = new McFunctionParser.PackSourceBuilder()
                .function("demo:io_fuse", """
                        execute as @e[tag=a] run say first
                        execute as @e[tag=a] run say second
                        """)
                .build();
        IrPack ioOpt = IrPassPipeline.allEnabled().run(ioPack);
        assertEquals(2, ioOpt.function(ResourceId.parse("demo:io_fuse")).body().ops().size(),
                "ForEachFusion MUST NOT fuse two observable-IO loops that would reorder chat packets!");

        // Centralized blocksFence(EntityEffect) query
        EntityEffect dirtyNoGrav = EntityEffect.writeFields(-1L, EntityFieldId.NO_GRAVITY.bitMask(), false);
        EntityEffect dirtyPos = EntityEffect.writeFields(-1L, EntityFieldId.POS_XYZ.bitMask(), false);
        assertFalse(EffectSummary.AUDIO_VISUAL_ONLY.blocksFence(dirtyNoGrav),
                "Static particle/playsound does NOT block fence for non-POS/ROT dirty fields");
        assertTrue(EffectSummary.AUDIO_VISUAL_ONLY.blocksFence(dirtyPos),
                "Observable IO MUST block fence when POS/ROT is dirty");
        assertTrue(EffectSummary.OPAQUE_BARRIER.blocksFence(dirtyNoGrav));

        // Centralized requiresScoreFlush / requiresScoreReload queries
        ScoreSlot promoted = ScoreSlot.dummyNamed("#x", "tmp");
        ScoreSlot other = ScoreSlot.dummyNamed("#y", "tmp");
        assertTrue(new StateLoc.Score(promoted).readEffect().requiresScoreFlush(Set.of(promoted)));
        assertFalse(new StateLoc.Score(promoted).readEffect().requiresScoreReload(Set.of(promoted)));
        assertTrue(new StateLoc.Score(promoted).writeEffect().requiresScoreReload(Set.of(promoted)));
        assertFalse(new StateLoc.Score(other).writeEffect().requiresScoreFlush(Set.of(promoted)));
        assertTrue(EffectSummary.callbackCapable(0).requiresScoreFlush(Set.of(promoted)));
        assertTrue(EffectSummary.callbackCapable(0).requiresScoreReload(Set.of(promoted)));

        // Telescoping 9-arg and 12-arg backward-compatible constructors
        EffectSummary c9 = new EffectSummary(StateLoc.CTX_POS_MASK, 0, ScoreEffect.NONE, StorageEffect.NONE,
                EntityEffect.NONE, true, false, false, false);
        EffectSummary c12 = new EffectSummary(StateLoc.CTX_POS_MASK, 0, ScoreEffect.NONE, StorageEffect.NONE,
                EntityEffect.NONE, true, false, false, false, false, false, false);
        assertEquals(c9, c12);
        assertFalse(c9.readsBossbar() || c9.writesBossbar() || c9.observableIo());
    }

    // ---- 3. Automatic Operand-Driven Selector Read Effects & Exact Ctx-Kill Math ----

    @Test
    void automaticOperandSelectorEffectsAndLossyCtxKillFix() {
        SelectorPlan predSel = SelectorPlan.parse("@e[predicate=demo:coin,limit=1]");
        EntityRef predRef = EntityRef.fromSelector(predSel);

        // StateLoc variants automatically merge full selectorReadEffect(sel)
        for (EffectSummary eff : List.of(
                new StateLoc.EntityField(predRef, EntityFieldId.NO_GRAVITY).readEffect(),
                new StateLoc.EntityField(predRef, EntityFieldId.NO_GRAVITY).writeEffect(),
                new StateLoc.EntityTag(predRef, "marked").readEffect(),
                new StateLoc.EntityTag(predRef, "marked").writeEffect(),
                new StateLoc.EntityPath(predRef, CompiledPath.parse("CustomData")).readEffect(),
                new StateLoc.EntityPath(predRef, CompiledPath.parse("CustomData")).writeEffect(),
                new StateLoc.Score(new ScoreSlot(new ScoreHolder.Selected(predSel), "obj", true)).readEffect(),
                new StateLoc.Score(new ScoreSlot(new ScoreHolder.Selected(predSel), "obj", true)).writeEffect()
        )) {
            assertTrue(eff.usesRng(), "Full selectorReadEffect must propagate usesRng");
            assertTrue(eff.readsBlocks(), "Full selectorReadEffect must propagate readsBlocks");
            assertTrue(eff.readsWorldGlobals(), "Full selectorReadEffect must propagate readsWorldGlobals");
            assertTrue(eff.readsBossbar(), "Full selectorReadEffect must propagate readsBossbar");
            assertTrue(eff.scores().dummyReadAll(), "Full selectorReadEffect must propagate ScoreEffect.READ_ALL");
            assertTrue(eff.storage().readAll(), "Full selectorReadEffect must propagate StorageEffect.READ_ALL");
        }

        // OpRegistry selector-taking intrinsics merge full selectorReadEffect(sel)
        EffectSummary resolveEff = OpRegistry.RESOLVE_ENTITY.computeEffect(List.of(Expr.Const.ofObj(predRef)), null);
        assertTrue(resolveEff.usesRng() && resolveEff.readsBlocks() && resolveEff.storage().readAll());

        EffectSummary itemsEff = OpRegistry.ITEMS_MATCH_ENTITY.computeEffect(
                List.of(Expr.Const.ofObj(predRef), Expr.Const.ofString("weapon.mainhand"), Expr.Const.ofString("stone")), null);
        assertTrue(itemsEff.usesRng() && itemsEff.readsBlocks());

        EffectSummary tpEff = OpRegistry.ENTITY_TELEPORT.computeEffect(
                List.of(Expr.Const.ofObj(predRef), Expr.ZERO_DBL, Expr.ZERO_DBL, Expr.ZERO_DBL,
                        Expr.ZERO_FLT, Expr.ZERO_FLT, Expr.FALSE), null);
        assertTrue(tpEff.usesRng() && (tpEff.ctxReadMask() & StateLoc.CTX_DIM_MASK) != 0,
                "ENTITY_TELEPORT must include CTX_DIM_MASK and full selector effects");

        EffectSummary selfTpEff = OpRegistry.ENTITY_TELEPORT.computeEffect(
                List.of(Expr.Const.ofObj(EntityRef.SELF), Expr.ZERO_DBL, Expr.ZERO_DBL, Expr.ZERO_DBL,
                        Expr.ZERO_FLT, Expr.ZERO_FLT, Expr.FALSE), null);
        assertNotEquals(0, selfTpEff.ctxReadMask() & StateLoc.CTX_DIM_MASK,
                "ENTITY_TELEPORT on @s MUST still declare CTX_DIM_MASK");

        EffectSummary rotEff = OpRegistry.ENTITY_ROTATE.computeEffect(
                List.of(Expr.Const.ofObj(predRef), Expr.ZERO_FLT, Expr.ZERO_FLT, Expr.FALSE, Expr.FALSE), null);
        assertTrue(rotEff.usesRng() && rotEff.readsBlocks());

        // ENTITY_DATA_MODIFY / REMOVE with wildcard topKey ("*") MUST set writeAllTags = true!
        CompiledPath wildcardPath = CompiledPath.parse("{NoAI:1b}");
        assertEquals("*", wildcardPath.topKey());
        EffectSummary modWild = OpRegistry.ENTITY_DATA_MODIFY.computeEffect(
                List.of(Expr.Const.ofObj(predRef), Expr.Const.ofObj(wildcardPath),
                        Expr.ZERO_INT, Expr.ZERO_INT, Expr.Const.ofObj(NbtValueExpr.NONE)), null);
        assertTrue(modWild.entities().writeAllTags(), "ENTITY_DATA_MODIFY with topKey='*' must set writeAllTags=true");
        assertTrue(modWild.usesRng(), "ENTITY_DATA_MODIFY must merge full selectorReadEffect");

        EffectSummary remWild = OpRegistry.ENTITY_DATA_REMOVE.computeEffect(
                List.of(Expr.Const.ofObj(predRef), Expr.Const.ofObj(wildcardPath)), null);
        assertTrue(remWild.entities().writeAllTags(), "ENTITY_DATA_REMOVE with topKey='*' must set writeAllTags=true");
        assertTrue(remWild.usesRng());

        // Exact ctx-kill math fix in EffectAnalyzer.analyzeRegionStatic
        assertEquals(0, ContextLivenessAnalysis.fineToCoarseAllWrittenMask(ContextLivenessAnalysis.BIT_X));
        assertEquals(StateLoc.CTX_POS_MASK, ContextLivenessAnalysis.fineToCoarseAllWrittenMask(
                ContextLivenessAnalysis.BIT_X | ContextLivenessAnalysis.BIT_Y | ContextLivenessAnalysis.BIT_Z));
        assertEquals(0, ContextLivenessAnalysis.fineToCoarseAllWrittenMask(ContextLivenessAnalysis.BIT_YAW));
        assertEquals(StateLoc.CTX_ROT_MASK, ContextLivenessAnalysis.fineToCoarseAllWrittenMask(
                ContextLivenessAnalysis.BIT_YAW | ContextLivenessAnalysis.BIT_PITCH));

        // Writing ONLY CTX_X before reading CTX_Y MUST NOT kill CTX_POS_MASK!
        Region partialPosKill = Region.of(
                new IrOp.WriteState(StateLoc.CTX_X, Expr.Const.ofDouble(10.0), false, 1),
                new IrOp.WriteState(new StateLoc.Local(0, ValueType.DOUBLE), new Expr.Load(StateLoc.CTX_Y, ValueType.DOUBLE), false, 2)
        );
        IrFunction partialFn = new IrFunction(ResourceId.parse("demo:partial_ctx"), FunctionKind.PLAIN, List.of(), partialPosKill, ConstPool.EMPTY);
        IrPack partialPack = IrPack.builder().addFunction(partialFn).build();
        EffectSummary partialEff = new EffectAnalyzer(partialPack).functionEffect(partialFn.id());
        assertNotEquals(0, partialEff.ctxReadMask() & StateLoc.CTX_POS_MASK,
                "Writing only CTX_X MUST NOT kill live read of CTX_Y!");

        // Writing ALL of X, Y, Z before `setblock ~ ~ ~ stone` DOES kill CTX_POS_MASK (leaving only CTX_DIM_MASK)
        Region fullPosKill = Region.of(
                new IrOp.WriteState(StateLoc.CTX_X, Expr.Const.ofDouble(1.0), false, 1),
                new IrOp.WriteState(StateLoc.CTX_Y, Expr.Const.ofDouble(64.0), false, 1),
                new IrOp.WriteState(StateLoc.CTX_Z, Expr.Const.ofDouble(2.0), false, 1),
                new IrOp.WriteState(new StateLoc.Block(new CoordExpr(CoordExpr.CoordComponent.relative(0), CoordExpr.CoordComponent.relative(0), CoordExpr.CoordComponent.relative(0))), Expr.Const.ofString("minecraft:stone"), true, 2)
        );
        IrFunction fullFn = new IrFunction(ResourceId.parse("demo:full_ctx"), FunctionKind.PLAIN, List.of(), fullPosKill, ConstPool.EMPTY);
        IrPack fullPack = IrPack.builder().addFunction(fullFn).build();
        EffectSummary fullEff = new EffectAnalyzer(fullPack).functionEffect(fullFn.id());
        assertEquals(0, fullEff.ctxReadMask() & StateLoc.CTX_POS_MASK,
                "Writing all of X, Y, Z unconditionally SHOULD kill CTX_POS_MASK");
        assertNotEquals(0, fullEff.ctxReadMask() & StateLoc.CTX_DIM_MASK);
    }

    // ---- 4. VANILLA_ACTION_CMD, TEMPLATE_ACTION_CMD & Expr.Const Array Equality ----

    @Test
    void vanillaActionTemplateActionContractsAndExprConstArrayEquality() {
        Object fakeAction = new Object();
        EffectSummary customEff = EffectSummary.WRITE_BOSSBAR;

        assertTrue(OpRegistry.VANILLA_ACTION_CMD.acceptsArgCount(2));
        assertTrue(OpRegistry.VANILLA_ACTION_CMD.acceptsArgCount(3));
        assertFalse(OpRegistry.VANILLA_ACTION_CMD.acceptsArgCount(1));
        assertFalse(OpRegistry.VANILLA_ACTION_CMD.acceptsArgCount(4));

        assertTrue(OpRegistry.TEMPLATE_ACTION_CMD.acceptsArgCount(2));
        assertTrue(OpRegistry.TEMPLATE_ACTION_CMD.acceptsArgCount(3));
        assertTrue(OpRegistry.TEMPLATE_ACTION_CMD.needsMacroContext());

        IrOp.Intrinsic vanillaOp = new IrOp.Intrinsic(
                OpRegistry.VANILLA_ACTION_CMD,
                List.of(Expr.Const.ofObj(fakeAction), Expr.FALSE, Expr.Const.ofObj(customEff)),
                -1, 1);
        IrOp.Intrinsic templateOp = new IrOp.Intrinsic(
                OpRegistry.TEMPLATE_ACTION_CMD,
                List.of(Expr.Const.ofObj(fakeAction), Expr.TRUE, Expr.Const.ofObj(EffectSummary.AUDIO_VISUAL_ONLY)),
                -1, 2);

        IrFunction fn = new IrFunction(ResourceId.parse("demo:actions"), FunctionKind.PLAIN, List.of(),
                Region.of(vanillaOp, templateOp), ConstPool.EMPTY);
        IrVerifier.assertValid(fn);

        IrPack pack = IrPack.builder().addFunction(fn).build();
        EffectAnalyzer ea = new EffectAnalyzer(pack);
        assertEquals(customEff, ea.analyzeOp(vanillaOp));
        assertEquals(EffectSummary.AUDIO_VISUAL_ONLY, ea.analyzeOp(templateOp));

        // Expr.Const array value equality & hashCode
        Expr.Const v3a = Expr.Const.ofVec3(1.5, -2.0, 3.25);
        Expr.Const v3b = Expr.Const.ofVec3(1.5, -2.0, 3.25);
        Expr.Const v3c = Expr.Const.ofVec3(1.5, -2.0, 4.0);
        assertEquals(v3a, v3b);
        assertEquals(v3a.hashCode(), v3b.hashCode());
        assertNotEquals(v3a, v3c);

        Expr.Const v2a = Expr.Const.ofVec2(45.0f, -15.5f);
        Expr.Const v2b = Expr.Const.ofVec2(45.0f, -15.5f);
        Expr.Const v2c = Expr.Const.ofVec2(45.0f, 15.5f);
        assertEquals(v2a, v2b);
        assertEquals(v2a.hashCode(), v2b.hashCode());
        assertNotEquals(v2a, v2c);
    }

    // ---- 5. IrVerifier Catches Malformed Layer-1 & Layer-2 IR ----

    @Test
    void irVerifierCatchesMalformedLayer1IrAndAcceptsValidPipelines() {
        // 5a. LoopControl outside Loop
        IrFunction badBreak = new IrFunction(ResourceId.parse("bad:break"), FunctionKind.PLAIN, List.of(),
                Region.of(new IrOp.LoopControl(IrOp.ControlKind.BREAK, 1)), ConstPool.EMPTY);
        assertFalse(IrVerifier.verifyFunction(badBreak).isValid());

        // 5b. LoopControl crossing ForEachEntity inside Loop
        IrFunction badCrossForEach = new IrFunction(ResourceId.parse("bad:cross_fe"), FunctionKind.PLAIN, List.of(),
                Region.of(new IrOp.Loop(Region.of(
                        new IrOp.ForEachEntity(SelectorPlan.parse("@e[tag=a]"), null, 0,
                                Region.of(new IrOp.LoopControl(IrOp.ControlKind.CONTINUE, 2)), 1)
                ), 1)), ConstPool.EMPTY);
        assertFalse(IrVerifier.verifyFunction(badCrossForEach).isValid());

        // 5c. LoopControl crossing CaptureResult inside Loop
        IrFunction badCrossCap = new IrFunction(ResourceId.parse("bad:cross_cap"), FunctionKind.PLAIN, List.of(),
                Region.of(new IrOp.Loop(Region.of(
                        new IrOp.CaptureResult(StoreMode.RESULT, new StateLoc.Score(ScoreSlot.dummyNamed("#x", "s")),
                                Region.of(new IrOp.LoopControl(IrOp.ControlKind.BREAK, 2)), 1)
                ), 1)), ConstPool.EMPTY);
        assertFalse(IrVerifier.verifyFunction(badCrossCap).isValid());

        // 5d. Switch with unsorted / duplicate keys
        IrFunction badSwitchOrder = new IrFunction(ResourceId.parse("bad:sw_order"), FunctionKind.PLAIN, List.of(),
                Region.of(new IrOp.Switch(Expr.ZERO_INT, List.of(
                        new IrOp.SwitchCase(5, Region.EMPTY),
                        new IrOp.SwitchCase(2, Region.EMPTY)
                ), Region.EMPTY, 1)), ConstPool.EMPTY);
        assertFalse(IrVerifier.verifyFunction(badSwitchOrder).isValid());

        IrFunction badSwitchDup = new IrFunction(ResourceId.parse("bad:sw_dup"), FunctionKind.PLAIN, List.of(),
                Region.of(new IrOp.Switch(Expr.ZERO_INT, List.of(
                        new IrOp.SwitchCase(3, Region.EMPTY),
                        new IrOp.SwitchCase(3, Region.EMPTY)
                ), Region.EMPTY, 1)), ConstPool.EMPTY);
        assertFalse(IrVerifier.verifyFunction(badSwitchDup).isValid());

        // 5e. Intrinsic arg count mismatch & VOID binding to dstLocal
        IrFunction badIntrArgs = new IrFunction(ResourceId.parse("bad:intr_args"), FunctionKind.PLAIN, List.of(),
                Region.of(new IrOp.Intrinsic(OpRegistry.ENTITY_TELEPORT, List.of(Expr.Const.ofObj(EntityRef.SELF)), -1, 1)),
                ConstPool.EMPTY);
        assertFalse(IrVerifier.verifyFunction(badIntrArgs).isValid());

        IrFunction badVoidDst = new IrFunction(ResourceId.parse("bad:void_dst"), FunctionKind.PLAIN, List.of(),
                Region.of(new IrOp.Intrinsic(OpRegistry.ENTITY_SYNC, List.of(Expr.Const.ofObj(EntityRef.SELF)), 0, 1)),
                ConstPool.EMPTY);
        assertFalse(IrVerifier.verifyFunction(badVoidDst).isValid());

        // 5f. StateLoc.Local type inconsistency
        IrFunction badLocalType = new IrFunction(ResourceId.parse("bad:loc_type"), FunctionKind.PLAIN, List.of(),
                Region.of(
                        new IrOp.WriteState(new StateLoc.Local(0, ValueType.INT), Expr.ONE_INT, false, 1),
                        new IrOp.WriteState(new StateLoc.Local(0, ValueType.DOUBLE), Expr.ZERO_DBL, false, 2)
                ), ConstPool.EMPTY);
        assertFalse(IrVerifier.verifyFunction(badLocalType).isValid());

        // 5g. EntityRef.EntityLocal used without dominating definition (after ForEachEntity exit!)
        IrFunction badEntityDom = new IrFunction(ResourceId.parse("bad:ent_dom"), FunctionKind.PLAIN, List.of(),
                Region.of(
                        new IrOp.ForEachEntity(SelectorPlan.parse("@e[tag=a]"), null, 0, Region.EMPTY, 1),
                        new IrOp.WriteState(new StateLoc.EntityField(new EntityRef.EntityLocal(0), EntityFieldId.NO_GRAVITY),
                                Expr.TRUE, true, 2)
                ), ConstPool.EMPTY);
        assertFalse(IrVerifier.verifyFunction(badEntityDom).isValid());

        // Positive full-pipeline verification on rich multi-feature pack!
        IrPack richPack = new McFunctionParser.PackSourceBuilder()
                .dummyObjective("s")
                .functionTag("demo:single", "demo:leaf")
                .function("demo:leaf", "scoreboard players add #c s 1")
                .function("demo:complex", """
                        function #demo:single
                        execute if score #k s matches 1 run scoreboard players set #out s 10
                        execute if score #k s matches 2 run scoreboard players set #out s 20
                        execute if score #k s matches 3 run scoreboard players set #out s 30
                        execute as @e[type=item_display,tag=bone] at @s run data modify entity @s NoGravity set value 1b
                        execute as @e[type=item_display,tag=bone] at @s run data modify entity @s Invulnerable set value 1b
                        execute store result bossbar demo:hp value run scoreboard players get #out s
                        """)
                .build();
        IrPassPipeline.RunResult fullRes = IrPassPipeline.allEnabled().runVerified(richPack);
        IrPassPipeline.RunResult structRes = IrPassPipeline.structuralOnly().runVerified(richPack);

        SemanticToCfgLowerer lowerer = new SemanticToCfgLowerer(true, true, false);
        for (IrFunction fn : fullRes.pack().functions().values()) {
            LoweredFunction raw = lowerer.lower(fn, fullRes.pack());
            IrVerifier.assertValid(raw);
            LoweredFunction opt = lowerer.lowerOptimized(fn, fullRes.pack(), new AnalysisManager(),
                    CfgSsaOptimizer.Options.allEnabledVerified());
            IrVerifier.assertValid(opt);
        }
        for (IrFunction fn : structRes.pack().functions().values()) {
            LoweredFunction opt = lowerer.lowerOptimized(fn, structRes.pack(), new AnalysisManager(),
                    CfgSsaOptimizer.Options.allEnabledVerified());
            IrVerifier.assertValid(opt);
        }
    }

    @Test
    void irVerifierCatchesMalformedLayer2CfgIr() {
        // 1. Out-of-bounds Jump target
        LoweredFunction badTarget = new LoweredFunction(
                ResourceId.parse("bad:cfg_target"), FunctionKind.PLAIN, List.of(), "bad.mcfunction",
                List.of(), Map.of(), 0, 0, 0, 0, 1,
                List.of(
                        new BasicBlock(0, List.of(new LoweredInst.Jump(99, 1))),
                        new BasicBlock(1, List.of(new LoweredInst.ExitInst(1)))
                ), List.of(), false);
        assertFalse(IrVerifier.verifyLowered(badTarget).isValid());

        // 2. Missing terminator
        LoweredFunction noTerm = new LoweredFunction(
                ResourceId.parse("bad:cfg_noterm"), FunctionKind.PLAIN, List.of(), "bad.mcfunction",
                List.of(), Map.of(0, ValueType.INT), 0, 0, 0, 0, 1,
                List.of(
                        new BasicBlock(0, List.of(new LoweredInst.WriteStateInst(
                                new StateLoc.Local(0, ValueType.INT), Expr.ONE_INT, -1, false, 1))),
                        new BasicBlock(1, List.of(new LoweredInst.ExitInst(1)))
                ), List.of(), false);
        assertFalse(IrVerifier.verifyLowered(noTerm).isValid());

        // 3. Promoted slot mismatch
        ScoreSlot slotA = ScoreSlot.dummyNamed("#a", "s");
        ScoreSlot slotB = ScoreSlot.dummyNamed("#b", "s");
        LoweredFunction badPromo = new LoweredFunction(
                ResourceId.parse("bad:cfg_promo"), FunctionKind.PLAIN, List.of(), "bad.mcfunction",
                List.of(new PromotedSlot(0, slotA, "#a", "s")), Map.of(), 0, 0, 0, 0, 1,
                List.of(
                        new BasicBlock(0, List.of(
                                new LoweredInst.SlotLoad(0, slotB, 1),
                                new LoweredInst.Jump(1, 1))),
                        new BasicBlock(1, List.of(new LoweredInst.ExitInst(1)))
                ), List.of(), false);
        assertFalse(IrVerifier.verifyLowered(badPromo).isValid());

        // 4. SwitchInst with unsorted keys
        LoweredFunction badSwitch = new LoweredFunction(
                ResourceId.parse("bad:cfg_sw"), FunctionKind.PLAIN, List.of(), "bad.mcfunction",
                List.of(), Map.of(), 0, 0, 0, 0, 1,
                List.of(
                        new BasicBlock(0, List.of(new LoweredInst.SwitchInst(
                                Expr.ZERO_INT, new int[]{10, 5}, new int[]{1, 1}, 1, 1))),
                        new BasicBlock(1, List.of(new LoweredInst.ExitInst(1)))
                ), List.of(), false);
        assertFalse(IrVerifier.verifyLowered(badSwitch).isValid());

        // 5. Undominated EntityLocal in CFG
        LoweredFunction badEntDom = new LoweredFunction(
                ResourceId.parse("bad:cfg_entdom"), FunctionKind.PLAIN, List.of(), "bad.mcfunction",
                List.of(), Map.of(0, ValueType.ENTITY), 0, 0, 0, 0, 1,
                List.of(
                        new BasicBlock(0, List.of(
                                new LoweredInst.WriteStateInst(
                                        new StateLoc.EntityField(new EntityRef.EntityLocal(0), EntityFieldId.NO_GRAVITY),
                                        Expr.TRUE, -1, false, 1),
                                new LoweredInst.Jump(1, 1))),
                        new BasicBlock(1, List.of(new LoweredInst.ExitInst(1)))
                ), List.of(), false);
        assertFalse(IrVerifier.verifyLowered(badEntDom).isValid());
    }

    // ---- 6. DominatorTree, NaturalLoops & LocalSsaForm ----

    @Test
    void dominatorTreeNaturalLoopsAndLocalSsaForm() {
        // Diamond CFG: B0 -> {B2, B3} -> B4 -> B1 (exit)
        StateLoc.Local x = new StateLoc.Local(0, ValueType.INT);
        IrFunction diamond = new IrFunction(ResourceId.parse("demo:diamond"), FunctionKind.PLAIN, List.of(),
                Region.of(
                        new IrOp.If(
                                new Expr.HasState(new StateLoc.Score(ScoreSlot.dummyNamed("#flag", "s"))),
                                Region.of(new IrOp.WriteState(x, Expr.Const.ofInt(10), false, 1)),
                                Region.of(new IrOp.WriteState(x, Expr.Const.ofInt(20), false, 2)),
                                false, 1),
                        new IrOp.WriteState(new StateLoc.Score(ScoreSlot.dummyNamed("#out", "s")),
                                new Expr.Load(x, ValueType.INT), true, 3)
                ), ConstPool.EMPTY);
        IrPack pack = IrPack.builder().dummyObjective("s").addFunction(diamond).build();
        LoweredFunction lf = new SemanticToCfgLowerer(false).lower(diamond, pack);

        CfgGraph cfg = CfgGraph.build(lf);
        DominatorTree dom = DominatorTree.compute(cfg);
        DominatorTree postDom = DominatorTree.computePostDominators(cfg);
        LocalSsaForm ssa = LocalSsaForm.build(lf, cfg, dom);
        IrVerifier.assertValid(ssa);

        // Find merge block (predecessors == 2)
        int mergeBlock = -1;
        for (int b : cfg.rpoOrder()) {
            if (cfg.normalPredecessors(b).length == 2) {
                mergeBlock = b;
                break;
            }
        }
        assertTrue(mergeBlock >= 0, "Expected diamond merge block");
        assertEquals(0, dom.idom(mergeBlock), "Entry B0 must immediately dominate diamond merge block");
        assertTrue(postDom.dominates(mergeBlock, 0), "Merge block must post-dominate entry B0");
        assertTrue(ssa.phisInBlock(mergeBlock).stream()
                        .anyMatch(p -> p.var().equals(new LocalSsaForm.SsaVar.LocalVar(0, ValueType.INT))),
                "LocalSsaForm must place Phi node for Local(0) at diamond merge block");

        // Nested loops: Loop containing ForEachEntity
        IrPack nestedPack = new McFunctionParser.PackSourceBuilder()
                .dummyObjective("s")
                .function("demo:nested", """
                        execute as @e[tag=mob] run scoreboard players add @s s 1
                        scoreboard players remove #i s 1
                        execute if score #i s matches 1.. run function demo:nested
                        """)
                .build();
        IrPack structOpt = IrPassPipeline.structuralOnly().run(nestedPack);
        LoweredFunction nestedLf = new SemanticToCfgLowerer(true).lower(
                structOpt.function(ResourceId.parse("demo:nested")), structOpt);
        NaturalLoops loops = NaturalLoops.compute(nestedLf);
        assertEquals(2, loops.loops().size(), "Expected outer Loop + inner ForEachEntity natural loop");
        NaturalLoops.NaturalLoop inner = loops.loopsInnermostFirst().get(0);
        NaturalLoops.NaturalLoop outer = loops.loopsInnermostFirst().get(1);
        assertTrue(inner.isForkLoop(), "Inner natural loop must be detected as lowered ForEachEntity fork loop");
        assertFalse(outer.isForkLoop(), "Outer natural loop must be regular Loop");
        assertEquals(2, inner.depth());
        assertEquals(1, outer.depth());
        assertSame(outer, inner.parent());
    }

    // ---- 7. Layer-2 SCCP Constant Propagation & Dead Branch Folding ----

    @Test
    void layer2CfgSccpPropagatesConstantsAndFoldsDeadBranches() {
        StateLoc.Local a = new StateLoc.Local(0, ValueType.INT);
        StateLoc.Local b = new StateLoc.Local(1, ValueType.INT);
        ScoreSlot out = ScoreSlot.dummyNamed("#res", "s");
        IrFunction fn = new IrFunction(ResourceId.parse("demo:sccp"), FunctionKind.PLAIN, List.of(),
                Region.of(
                        new IrOp.WriteState(a, Expr.Const.ofInt(3), false, 1),
                        new IrOp.WriteState(b, Expr.add(new Expr.Load(a, ValueType.INT), Expr.Const.ofInt(4), ValueType.INT), false, 2),
                        new IrOp.If(
                                Expr.eq(new Expr.Load(b, ValueType.INT), Expr.Const.ofInt(7)),
                                Region.of(new IrOp.WriteState(new StateLoc.Score(out), Expr.Const.ofInt(100), true, 3)),
                                Region.of(new IrOp.WriteState(new StateLoc.Score(out), Expr.Const.ofInt(999), true, 4)),
                                false, 3)
                ), ConstPool.EMPTY);
        IrPack pack = IrPack.builder().dummyObjective("s").addFunction(fn).build();
        // Lower directly WITHOUT Layer-1 Mem2Reg so SCCP does all the work on Layer-2!
        LoweredFunction raw = new SemanticToCfgLowerer(false).lower(fn, pack);
        assertTrue(raw.hasInstOfType(LoweredInst.CondBranch.class));

        CfgSsaOptimizer.Result opt = CfgSsaOptimizer.optimize(raw, pack, new AnalysisManager(),
                CfgSsaOptimizer.Options.allEnabledVerified());
        assertTrue(opt.sccpConstantsPropagated() >= 2, "SCCP must propagate constants through locals");
        assertEquals(1, opt.sccpBranchesFolded(), "SCCP must fold constant CondBranch(7 == 7) to Jump");
        assertTrue(opt.sccpBlocksRemoved() >= 1, "SCCP must compact unreachable else block");
        assertFalse(opt.function().hasInstOfType(LoweredInst.CondBranch.class), "Dead CondBranch must be eliminated");
        assertFalse(opt.function().blocks().toString().contains("999"), "Dead else-branch write 999 must be gone");
    }

    // ---- 8. Layer-2 GVN/CSE Across Diamonds & Effect Conflict Safety ----

    @Test
    void layer2CfgGvnCseDeduplicatesAcrossDiamondAndRespectsConflicts() {
        Expr localDirX = new Expr.LocalDir(0,
                new Expr.Load(StateLoc.CTX_YAW, ValueType.FLOAT),
                new Expr.Load(StateLoc.CTX_PITCH, ValueType.FLOAT),
                Expr.ZERO_DBL, Expr.ZERO_DBL, Expr.Const.ofDouble(0.5));
        Expr dayTime = new Expr.Query(OpRegistry.PRED_DAY_TIME, List.of(Expr.Const.ofObj(24000L)));
        StateLoc.Local r1 = new StateLoc.Local(0, ValueType.DOUBLE);
        StateLoc.Local r2 = new StateLoc.Local(1, ValueType.DOUBLE);
        StateLoc.Local t1 = new StateLoc.Local(2, ValueType.INT);
        StateLoc.Local t2 = new StateLoc.Local(3, ValueType.INT);
        ScoreSlot out1 = ScoreSlot.dummyNamed("#o1", "s");
        ScoreSlot out2 = ScoreSlot.dummyNamed("#o2", "s");

        // Positive case: B0 computes LocalDir & PRED_DAY_TIME; diamond branches recompute identical expressions!
        IrFunction safeGvn = new IrFunction(ResourceId.parse("demo:gvn_ok"), FunctionKind.PLAIN, List.of(),
                Region.of(
                        new IrOp.WriteState(r1, localDirX, false, 1),
                        new IrOp.WriteState(t1, dayTime, false, 1),
                        new IrOp.If(
                                new Expr.HasState(new StateLoc.Score(ScoreSlot.dummyNamed("#flag", "s"))),
                                Region.of(
                                        new IrOp.WriteState(r2, localDirX, false, 2),
                                        new IrOp.WriteState(t2, dayTime, false, 2),
                                        new IrOp.WriteState(new StateLoc.Score(out1),
                                                Expr.add(new Expr.Load(t1, ValueType.INT), new Expr.Load(t2, ValueType.INT), ValueType.INT), true, 3),
                                        new IrOp.WriteState(StateLoc.CTX_X,
                                                Expr.add(new Expr.Load(r1, ValueType.DOUBLE), new Expr.Load(r2, ValueType.DOUBLE), ValueType.DOUBLE), false, 3),
                                        new IrOp.WriteState(new StateLoc.Block(new CoordExpr(CoordExpr.CoordComponent.relative(0), CoordExpr.CoordComponent.relative(0), CoordExpr.CoordComponent.relative(0))), Expr.Const.ofString("minecraft:stone"), true, 4)
                                ),
                                Region.EMPTY, false, 2)
                ), ConstPool.EMPTY);

        // Negative case: intervening callbackCapable `give` mutates world globals -> MUST NOT CSE PRED_DAY_TIME!
        IrFunction unsafeGvn = new IrFunction(ResourceId.parse("demo:gvn_conflict"), FunctionKind.PLAIN, List.of(),
                Region.of(
                        new IrOp.WriteState(t1, dayTime, false, 1),
                        new IrOp.Intrinsic(OpRegistry.ANNOTATED_OPAQUE_CMD,
                                List.of(Expr.Const.ofString("give @s stone"), Expr.FALSE,
                                        Expr.Const.ofObj(EffectSummary.callbackCapable(StateLoc.CTX_EXECUTOR_MASK))), -1, 2),
                        new IrOp.WriteState(t2, dayTime, false, 3),
                        new IrOp.WriteState(new StateLoc.Score(out2),
                                Expr.add(new Expr.Load(t1, ValueType.INT), new Expr.Load(t2, ValueType.INT), ValueType.INT), true, 4)
                ), ConstPool.EMPTY);

        IrPack pack = IrPack.builder().dummyObjective("s").addFunction(safeGvn).addFunction(unsafeGvn).build();
        SemanticToCfgLowerer lowerer = new SemanticToCfgLowerer(false);

        LoweredFunction safeRaw = lowerer.lower(safeGvn, pack);
        CfgSsaOptimizer.Result safeOpt = CfgSsaOptimizer.optimize(safeRaw, pack, new AnalysisManager(),
                new CfgSsaOptimizer.Options(false, true, false, false, false, true));
        assertTrue(safeOpt.gvnEliminatedExprs() >= 2,
                "GVN/CSE must deduplicate LocalDir and PRED_DAY_TIME across dominating diamond edge, got: " + safeOpt.gvnEliminatedExprs());
        assertEquals(1, countExprMatching(safeOpt.function(), e -> e instanceof Expr.LocalDir),
                "Only 1 LocalDir computation should remain after GVN/CSE!");
        assertEquals(1, countExprMatching(safeOpt.function(), e -> e instanceof Expr.Query q && q.desc() == OpRegistry.PRED_DAY_TIME),
                "Only 1 PRED_DAY_TIME query should remain after GVN/CSE!");

        LoweredFunction unsafeRaw = lowerer.lower(unsafeGvn, pack);
        CfgSsaOptimizer.Result unsafeOpt = CfgSsaOptimizer.optimize(unsafeRaw, pack, new AnalysisManager(),
                new CfgSsaOptimizer.Options(false, true, false, false, false, true));
        assertEquals(2, countExprMatching(unsafeOpt.function(), e -> e instanceof Expr.Query q && q.desc() == OpRegistry.PRED_DAY_TIME),
                "GVN/CSE MUST NOT deduplicate PRED_DAY_TIME across callback-capable world-global mutation!");
    }

    // ---- 9. Layer-2 CFG LICM Covering BOTH Regular Loop AND Lowered ForEachEntity ----

    @Test
    void layer2CfgLicmHoistsOutOfBothRegularLoopAndForEachEntityLoop() {
        // 9a. Raycast regular Loop lowered WITHOUT Layer-1 LicmPass
        IrPack rayPack = new McFunctionParser.PackSourceBuilder()
                .dummyObjective("ray")
                .function("demo:ray", """
                        scoreboard players add #steps ray 1
                        execute if block ~ ~ ~ minecraft:stone run return 1
                        execute if score #steps ray matches ..199 positioned ^ ^ ^0.25 run function demo:ray
                        """)
                .build();
        IrPack rayStruct = IrPassPipeline.structuralOnly().run(rayPack);
        IrFunction rayFn = rayStruct.function(ResourceId.parse("demo:ray"));
        LoweredFunction rayRaw = new SemanticToCfgLowerer(true).lower(rayFn, rayStruct);

        CfgSsaOptimizer.Result rayOpt = CfgSsaOptimizer.optimize(rayRaw, rayStruct, new AnalysisManager(),
                CfgSsaOptimizer.Options.allEnabledVerified());
        assertTrue(rayOpt.licmHoistedCount() >= 3,
                "Layer-2 CFG LICM must hoist all 3 LocalDir step components out of Loop, got: " + rayOpt.licmHoistedCount());
        NaturalLoops rayLoops = NaturalLoops.compute(rayOpt.function());
        assertEquals(1, rayLoops.loops().size());
        NaturalLoops.NaturalLoop rayLoop = rayLoops.loops().get(0);
        for (int b : rayLoop.bodyBlocks()) {
            assertEquals(0, countBlockExprMatching(rayOpt.function().blocks().get(b), e -> e instanceof Expr.LocalDir),
                    "Zero LocalDir expressions should remain inside raycast loop body after CFG LICM!");
        }

        // 9b. Lowered ForEachEntity loop containing loop-invariant LocalDir + PRED_DAY_TIME (and non-invariant RNG!)
        Expr invLocalDir = new Expr.LocalDir(0,
                new Expr.Load(StateLoc.CTX_YAW, ValueType.FLOAT),
                new Expr.Load(StateLoc.CTX_PITCH, ValueType.FLOAT),
                Expr.ZERO_DBL, Expr.ZERO_DBL, Expr.Const.ofDouble(2.0));
        Expr invDayTime = new Expr.Query(OpRegistry.PRED_DAY_TIME, List.of(Expr.Const.ofObj(24000L)));
        Expr impureRng = new Expr.Query(OpRegistry.PRED_RANDOM_CHANCE, List.of(Expr.Const.ofFloat(0.5f)));

        IrFunction feFn = new IrFunction(ResourceId.parse("demo:fe_licm"), FunctionKind.PLAIN, List.of(),
                Region.of(new IrOp.ForEachEntity(
                        SelectorPlan.parse("@e[tag=mob]"), null, 0,
                        Region.of(
                                new IrOp.WriteState(StateLoc.CTX_EXECUTOR, new Expr.Load(new StateLoc.Local(0, ValueType.ENTITY), ValueType.ENTITY), false, 1),
                                new IrOp.WriteState(new StateLoc.EntityField(EntityRef.SELF, EntityFieldId.POS_X), invLocalDir, true, 2),
                                new IrOp.If(Expr.and(Expr.eq(invDayTime, Expr.Const.ofInt(6000)), impureRng),
                                        Region.of(new IrOp.WriteState(new StateLoc.Score(new ScoreSlot(ScoreHolder.SELF, "hits", true)),
                                                Expr.ONE_INT, true, 3)),
                                        Region.EMPTY, false, 3)
                        ), 1)), ConstPool.EMPTY);
        IrPack fePack = IrPack.builder().dummyObjective("hits").addFunction(feFn).build();
        LoweredFunction feRaw = new SemanticToCfgLowerer(true).lower(feFn, fePack);

        CfgSsaOptimizer.Result feOpt = CfgSsaOptimizer.optimize(feRaw, fePack, new AnalysisManager(),
                new CfgSsaOptimizer.Options(false, false, true, false, false, true));
        assertTrue(feOpt.licmHoistedCount() >= 2,
                "Layer-2 CFG LICM must hoist LocalDir & PRED_DAY_TIME out of lowered ForEachEntity, got: " + feOpt.licmHoistedCount());

        NaturalLoops feLoops = NaturalLoops.compute(feOpt.function());
        assertEquals(1, feLoops.loops().size());
        NaturalLoops.NaturalLoop forkLoop = feLoops.loops().get(0);
        assertTrue(forkLoop.isForkLoop());

        // Inside the ForEachEntity body: ZERO LocalDir and ZERO PRED_DAY_TIME remain, while PRED_RANDOM_CHANCE STAYS INSIDE!
        int rngInside = 0;
        for (int b : forkLoop.bodyBlocks()) {
            BasicBlock bb = feOpt.function().blocks().get(b);
            assertEquals(0, countBlockExprMatching(bb, e -> e instanceof Expr.LocalDir),
                    "LocalDir must be hoisted to ForEachEntity preheader!");
            assertEquals(0, countBlockExprMatching(bb, e -> e instanceof Expr.Query q && q.desc() == OpRegistry.PRED_DAY_TIME),
                    "PRED_DAY_TIME must be hoisted to ForEachEntity preheader!");
            rngInside += countBlockExprMatching(bb, e -> e instanceof Expr.Query q && q.desc() == OpRegistry.PRED_RANDOM_CHANCE);
        }
        assertEquals(1, rngInside, "Impure PRED_RANDOM_CHANCE MUST remain inside ForEachEntity loop body!");

        // Verify ForkLoopBegin jumps to preheader PH (NOT directly to loop header), while ForkLoopNext jumps to header!
        int preheaderId = forkLoop.entryPredecessors().iterator().next();
        BasicBlock phBlock = feOpt.function().blocks().get(preheaderId);
        assertTrue(countBlockExprMatching(phBlock, e -> e instanceof Expr.LocalDir) == 1
                        && countBlockExprMatching(phBlock, e -> e instanceof Expr.Query q && q.desc() == OpRegistry.PRED_DAY_TIME) == 1,
                "Dedicated ForEachEntity preheader PH must hold hoisted LocalDir and PRED_DAY_TIME!");
    }

    // ---- 10. Layer-2 Post-Dominator Fence Elimination & Fixed-Point Backward DSE ----

    @Test
    void layer2PostDomFenceElimAcrossDiamondAndFixedPointDse() {
        ScoreSlot flag = ScoreSlot.dummyNamed("#flag", "s");
        ScoreSlot a = ScoreSlot.dummyNamed("#a", "s");

        // 10a. Diamond with pure non-quota branches between two ENTITY_SYNC(@s) fences -> post-dominator eliminates first fence!
        IrFunction diamondFenceOk = new IrFunction(ResourceId.parse("demo:pd_fence_ok"), FunctionKind.PLAIN, List.of(),
                Region.of(
                        new IrOp.WriteState(new StateLoc.EntityField(EntityRef.SELF, EntityFieldId.NO_GRAVITY), Expr.TRUE, true, 1),
                        new IrOp.Intrinsic(OpRegistry.ENTITY_SYNC, List.of(Expr.Const.ofObj(EntityRef.SELF)), -1, 1),
                        new IrOp.If(new Expr.HasState(new StateLoc.Score(flag)),
                                Region.of(new IrOp.WriteState(new StateLoc.Score(a), Expr.ONE_INT, false, 2)),
                                Region.of(new IrOp.WriteState(new StateLoc.Score(a), Expr.Const.ofInt(2), false, 3)),
                                false, 2),
                        new IrOp.WriteState(new StateLoc.EntityField(EntityRef.SELF, EntityFieldId.INVULNERABLE), Expr.TRUE, false, 4),
                        new IrOp.Intrinsic(OpRegistry.ENTITY_SYNC, List.of(Expr.Const.ofObj(EntityRef.SELF)), -1, 4)
                ), ConstPool.EMPTY);

        // 10b. Negative: one branch returns early -> second fence does NOT post-dominate first -> MUST keep both!
        IrFunction diamondFenceEarlyRet = new IrFunction(ResourceId.parse("demo:pd_fence_ret"), FunctionKind.PLAIN, List.of(),
                Region.of(
                        new IrOp.WriteState(new StateLoc.EntityField(EntityRef.SELF, EntityFieldId.NO_GRAVITY), Expr.TRUE, true, 1),
                        new IrOp.Intrinsic(OpRegistry.ENTITY_SYNC, List.of(Expr.Const.ofObj(EntityRef.SELF)), -1, 1),
                        new IrOp.If(new Expr.HasState(new StateLoc.Score(flag)),
                                Region.of(new IrOp.Return(Expr.ONE_INT, false, false, 2)),
                                Region.EMPTY, false, 2),
                        new IrOp.WriteState(new StateLoc.EntityField(EntityRef.SELF, EntityFieldId.INVULNERABLE), Expr.TRUE, true, 3),
                        new IrOp.Intrinsic(OpRegistry.ENTITY_SYNC, List.of(Expr.Const.ofObj(EntityRef.SELF)), -1, 3)
                ), ConstPool.EMPTY);

        // 10c. Fixed-point DSE: dead local chain + overwritten POS_X before POS_XYZ + preserved Bossbar & ObservableIO!
        StateLoc.Local t1 = new StateLoc.Local(0, ValueType.INT);
        StateLoc.Local t2 = new StateLoc.Local(1, ValueType.INT);
        IrFunction dseFn = new IrFunction(ResourceId.parse("demo:cfg_dse"), FunctionKind.PLAIN, List.of(),
                Region.of(
                        new IrOp.WriteState(t1, Expr.Const.ofInt(42), false, 1),
                        new IrOp.WriteState(t2, Expr.add(new Expr.Load(t1, ValueType.INT), Expr.ONE_INT, ValueType.INT), false, 2),
                        new IrOp.WriteState(new StateLoc.EntityField(EntityRef.SELF, EntityFieldId.POS_X), Expr.Const.ofDouble(1.0), false, 3),
                        new IrOp.WriteState(new StateLoc.EntityField(EntityRef.SELF, EntityFieldId.POS_XYZ), Expr.Const.ofVec3(5.0, 64.0, 5.0), false, 4),
                        new IrOp.WriteState(new StateLoc.Bossbar(ResourceId.parse("demo:hp"), false), Expr.Const.ofInt(80), true, 5),
                        new IrOp.Intrinsic(OpRegistry.SAY, List.of(Expr.Const.ofInt(VisualAudioKind.SAY.ordinal()), Expr.Const.ofString("say hi")), -1, 6)
                ), ConstPool.EMPTY);

        IrPack pack = IrPack.builder().dummyObjective("s")
                .addFunction(diamondFenceOk)
                .addFunction(diamondFenceEarlyRet)
                .addFunction(dseFn)
                .build();
        SemanticToCfgLowerer lowerer = new SemanticToCfgLowerer(false);

        CfgSsaOptimizer.Result okRes = CfgSsaOptimizer.optimize(lowerer.lower(diamondFenceOk, pack), pack, new AnalysisManager(),
                new CfgSsaOptimizer.Options(false, false, false, true, false, true));
        assertEquals(1, okRes.fencesEliminated(), "Post-dominator fence elim must coalesce fence across pure diamond!");
        assertEquals(1, countLoweredFences(okRes.function()));

        CfgSsaOptimizer.Result retRes = CfgSsaOptimizer.optimize(lowerer.lower(diamondFenceEarlyRet, pack), pack, new AnalysisManager(),
                new CfgSsaOptimizer.Options(false, false, false, true, false, true));
        assertEquals(0, retRes.fencesEliminated(), "Early return on branch breaks post-dominance -> MUST preserve first fence!");
        assertEquals(2, countLoweredFences(retRes.function()));

        CfgSsaOptimizer.Result dseRes = CfgSsaOptimizer.optimize(lowerer.lower(dseFn, pack), pack, new AnalysisManager(),
                new CfgSsaOptimizer.Options(false, false, false, false, true, true));
        assertTrue(dseRes.dseEliminatedInsts() >= 3,
                "Fixed-point DSE must eliminate dead t2, then dead t1, AND overwritten POS_X before POS_XYZ!");
        // Bossbar write and SAY observableIo MUST be preserved!
        boolean hasBossbarWrite = dseRes.function().blocks().stream().flatMap(b -> b.instructions().stream())
                .anyMatch(i -> i instanceof LoweredInst.WriteStateInst ws && ws.target() instanceof StateLoc.Bossbar);
        boolean hasSay = dseRes.function().blocks().stream().flatMap(b -> b.instructions().stream())
                .anyMatch(i -> i instanceof LoweredInst.IntrinsicInst ii && ii.desc() == OpRegistry.SAY);
        boolean hasPosX = dseRes.function().blocks().stream().flatMap(b -> b.instructions().stream())
                .anyMatch(i -> i instanceof LoweredInst.WriteStateInst ws
                        && ws.target() instanceof StateLoc.EntityField ef && ef.field() == EntityFieldId.POS_X);
        assertTrue(hasBossbarWrite, "Bossbar write MUST NOT be eliminated by DSE");
        assertTrue(hasSay, "Observable IO (SAY) MUST NOT be eliminated by DSE");
        assertFalse(hasPosX, "POS_X overwritten by composite POS_XYZ MUST be eliminated by DSE");
    }

    // ---- 11. AnalysisManager Caching/Invalidation & Stateless Concurrent Pipeline ----

    @Test
    void analysisManagerCachingInvalidationAndStatelessConcurrentPipeline() throws Exception {
        IrPack pack1 = new McFunctionParser.PackSourceBuilder()
                .dummyObjective("ray")
                .function("demo:ray", """
                        scoreboard players add #steps ray 1
                        execute if block ~ ~ ~ minecraft:stone run return 1
                        execute if score #steps ray matches ..199 positioned ^ ^ ^0.25 run function demo:ray
                        """)
                .function("demo:fuse", """
                        execute as @e[type=item_display,tag=bone] at @s run data modify entity @s NoGravity set value 1b
                        execute as @e[type=item_display,tag=bone] at @s run data modify entity @s Invulnerable set value 1b
                        execute as @e[type=item_display,tag=bone] at @s run data modify entity @s Glowing set value 1b
                        """)
                .build();

        IrPack pack2 = new McFunctionParser.PackSourceBuilder()
                .dummyObjective("s")
                .function("demo:noop", "scoreboard players set #x s 1\n")
                .build();

        AnalysisManager am = new AnalysisManager();
        CallGraph cg1 = am.callGraph(pack1);
        EffectAnalyzer ea1 = am.effects(pack1);
        ContextLivenessAnalysis cl1 = am.contextLiveness(pack1);
        SelectorAliasAnalysis.SnapshotAnalysis sn1 = am.snapshots(pack1);

        // Same IrPack identity returns exact cached analysis instances
        assertSame(cg1, am.callGraph(pack1));
        assertSame(ea1, am.effects(pack1));
        assertSame(cl1, am.contextLiveness(pack1));
        assertSame(sn1, am.snapshots(pack1));

        // Different IrPack computes separate instances
        assertNotSame(ea1, am.effects(pack2));

        // Invalidation evicts cached pack entry cleanly
        am.invalidate(pack1);
        assertNotSame(ea1, am.effects(pack1));

        // Layer-2 caching per LoweredFunction
        LoweredFunction lf = new SemanticToCfgLowerer(true).lower(pack1.function(ResourceId.parse("demo:ray")), pack1, am);
        DominatorTree dt1 = am.dominatorTree(lf);
        NaturalLoops nl1 = am.naturalLoops(lf);
        assertSame(dt1, am.dominatorTree(lf));
        assertSame(nl1, am.naturalLoops(lf));

        // Stateless concurrent IrPassPipeline execution: ONE shared pipeline instance run simultaneously on pack1 & pack2!
        IrPassPipeline sharedPipeline = IrPassPipeline.allEnabled();
        ExecutorService pool = Executors.newFixedThreadPool(4);
        try {
            List<Callable<Void>> tasks = new ArrayList<>();
            for (int i = 0; i < 16; i++) {
                boolean usePack1 = (i % 2 == 0);
                tasks.add(() -> {
                    if (usePack1) {
                        IrPassPipeline.RunResult r = sharedPipeline.runWithStats(pack1);
                        assertTrue(r.licmHoistedExprs() >= 3, "pack1 must report >=3 hoisted exprs without race");
                        assertTrue(r.eliminatedSyncFences() >= 2, "pack1 must report >=2 eliminated fences without race");
                    } else {
                        IrPassPipeline.RunResult r = sharedPipeline.runWithStats(pack2);
                        assertEquals(0, r.licmHoistedExprs(), "pack2 must report 0 hoisted exprs without race");
                        assertEquals(0, r.eliminatedSyncFences(), "pack2 must report 0 eliminated fences without race");
                    }
                    return null;
                });
            }
            for (Future<Void> f : pool.invokeAll(tasks)) {
                f.get();
            }
        } finally {
            pool.shutdownNow();
        }
    }

    // ---- 12. IrTraversal Exhaustive Renaming, Same-Inst GVN & Full-Corpus Verifier Stress ----

    @Test
    void irTraversalExhaustiveRenamingAndFullCorpusLayer2VerifiedLowering() {
        // Verify IrTraversal renames EntityLocal inside NbtValueExpr.StringSlice & Callee.TagMacro
        EntityRef el3 = new EntityRef.EntityLocal(3, false);
        NbtValueExpr slice = new NbtValueExpr.StringSlice(
                new NbtValueExpr.FromEntity(el3, CompiledPath.parse("CustomName")),
                new Expr.Load(new StateLoc.Local(3, ValueType.INT), ValueType.INT),
                Expr.Const.ofInt(5));
        Callee tagMacro = new Callee.TagMacro(
                ResourceId.parse("demo:tag"), List.of(), null, null, el3, CompiledPath.parse("Data"), null, null);
        Region r = Region.of(
                new IrOp.WriteState(new StateLoc.Storage(ResourceId.parse("demo:s"), CompiledPath.parse("k")),
                        new Expr.NbtTemplate(slice), true, 1),
                new IrOp.Call(tagMacro, List.of(), 0, 2));
        Region renamed = IrTraversal.renameLocal(r, 3, 7);
        Set<Integer> usedAfter = new java.util.HashSet<>();
        IrTraversal.collectUsedLocals(renamed, usedAfter);
        assertFalse(usedAfter.contains(3), "Old local ID 3 must be completely renamed away");
        assertTrue(usedAfter.contains(7), "New local ID 7 must be present in StringSlice & TagMacro");

        // Same-instruction duplicate expression CSE: `Add(LocalDir, LocalDir)`
        Expr ld = new Expr.LocalDir(0,
                new Expr.Load(StateLoc.CTX_YAW, ValueType.FLOAT),
                new Expr.Load(StateLoc.CTX_PITCH, ValueType.FLOAT),
                Expr.ZERO_DBL, Expr.ZERO_DBL, Expr.Const.ofDouble(1.0));
        IrFunction sameInstFn = new IrFunction(ResourceId.parse("demo:same_inst_gvn"), FunctionKind.PLAIN, List.of(),
                Region.of(
                        new IrOp.WriteState(StateLoc.CTX_X, Expr.add(ld, ld, ValueType.DOUBLE), false, 1),
                        new IrOp.WriteState(new StateLoc.Block(
                                new CoordExpr(CoordExpr.CoordComponent.relative(0),
                                        CoordExpr.CoordComponent.relative(0),
                                        CoordExpr.CoordComponent.relative(0))),
                                Expr.Const.ofString("minecraft:stone"), true, 2)
                ), ConstPool.EMPTY);
        IrPack sameInstPack = IrPack.builder().addFunction(sameInstFn).build();
        LoweredFunction sameInstOpt = new SemanticToCfgLowerer(false, true, true).lower(sameInstFn, sameInstPack);
        IrVerifier.assertValid(sameInstOpt);
        assertEquals(1, countExprMatching(sameInstOpt, e -> e instanceof Expr.LocalDir),
                "Same-instruction duplicate `Add(LocalDir, LocalDir)` must CSE down to 1 LocalDir!");

        // Full multi-command corpus verified across Layer-1 + Layer-2 SSA/CFG optimizer
        IrPack corpus = new McFunctionParser.PackSourceBuilder()
                .dummyObjective("s")
                .functionTag("demo:hooks", "demo:hook_impl")
                .function("demo:hook_impl", "$scoreboard players set #x s $(v)")
                .function("demo:corpus", """
                        execute facing 10 64 10 run tp @s ^ ^ ^1
                        execute positioned over world_surface run setblock ~ ~ ~ minecraft:stone
                        execute if biome ~ ~ ~ minecraft:plains run scoreboard players set #b s 1
                        execute store result bossbar demo:hp value run scoreboard players get #b s
                        execute store result block 0 64 0 val int 1 run scoreboard players get #b s
                        data modify storage demo:buf sub set string storage demo:buf text 1 -1
                        function #demo:hooks {v:42}
                        execute as @e[type=item_display,tag=bone] at @s run data modify entity @s NoGravity set value 1b
                        execute as @e[type=item_display,tag=bone] at @s run data modify entity @s Glowing set value 1b
                        bossbar set demo:hp value 99
                        """)
                .build();
        IrPassPipeline.RunResult verified = IrPassPipeline.allEnabled().runVerified(corpus);
        SemanticToCfgLowerer optLowerer = new SemanticToCfgLowerer(true, true, true);
        AnalysisManager am = new AnalysisManager();
        for (IrFunction fn : verified.pack().functions().values()) {
            LoweredFunction lf = optLowerer.lowerOptimized(fn, verified.pack(), am,
                    CfgSsaOptimizer.Options.allEnabledVerified());
            IrVerifier.assertValid(lf);
        }
    }

    // ---- Test Helpers ----

    private static int countLoweredFences(LoweredFunction fn) {
        int c = 0;
        for (BasicBlock b : fn.blocks()) {
            for (LoweredInst inst : b.instructions()) {
                if (inst instanceof LoweredInst.IntrinsicInst ii && ii.desc().isFence()) c++;
            }
        }
        return c;
    }

    private static int countExprMatching(LoweredFunction fn, java.util.function.Predicate<Expr> pred) {
        int c = 0;
        for (BasicBlock b : fn.blocks()) c += countBlockExprMatching(b, pred);
        return c;
    }

    private static int countBlockExprMatching(BasicBlock bb, java.util.function.Predicate<Expr> pred) {
        int[] count = new int[1];
        for (LoweredInst inst : bb.instructions()) {
            switch (inst) {
                case LoweredInst.WriteStateInst ws -> IrTraversal.forEachExpr(ws.value(), e -> { if (pred.test(e)) count[0]++; });
                case LoweredInst.IntrinsicInst ii -> {
                    for (Expr a : ii.args()) IrTraversal.forEachExpr(a, e -> { if (pred.test(e)) count[0]++; });
                }
                case LoweredInst.CondBranch cb -> IrTraversal.forEachExpr(cb.cond(), e -> { if (pred.test(e)) count[0]++; });
                case LoweredInst.SwitchInst sw -> IrTraversal.forEachExpr(sw.scrutinee(), e -> { if (pred.test(e)) count[0]++; });
                case LoweredInst.CallInst ci -> {
                    for (Expr a : ci.args()) IrTraversal.forEachExpr(a, e -> { if (pred.test(e)) count[0]++; });
                }
                case LoweredInst.ReturnInst ri -> IrTraversal.forEachExpr(ri.value(), e -> { if (pred.test(e)) count[0]++; });
                default -> {}
            }
        }
        return count[0];
    }
}
