package com.mcfjit.ir;

import com.mcfjit.ir.analysis.ContextLivenessAnalysis;
import com.mcfjit.ir.analysis.EffectAnalyzer;
import com.mcfjit.ir.analysis.EffectSummary;
import com.mcfjit.ir.interp.MockWorld;
import com.mcfjit.ir.interp.VanillaReferenceInterpreter;
import com.mcfjit.ir.lower.BasicBlock;
import com.mcfjit.ir.lower.LoweredFunction;
import com.mcfjit.ir.lower.LoweredInst;
import com.mcfjit.ir.lower.PromotedSlot;
import com.mcfjit.ir.lower.SemanticToCfgLowerer;
import com.mcfjit.ir.lower.opt.CfgDsePass;
import com.mcfjit.ir.lower.opt.CfgGraph;
import com.mcfjit.ir.lower.opt.CfgGvnCsePass;
import com.mcfjit.ir.lower.opt.DominatorTree;
import com.mcfjit.ir.lower.opt.LocalSsaForm;
import com.mcfjit.ir.model.*;
import com.mcfjit.ir.parser.McFunctionParser;
import com.mcfjit.ir.parser.PredicateLowerer;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Targeted unit tests for pre-0.5.0 stabilization fixes in {@code :mcf-ir}:
 * <ul>
 *   <li><b>P1-B2</b>: {@link OpRegistry} {@code ctxReadMask}/{@code readsWorldGlobals} + defense-in-depth
 *       in {@link ContextLivenessAnalysis}, {@link LocalSsaForm}, and {@link CfgGvnCsePass}</li>
 *   <li><b>P1-B3</b>: {@link McFunctionParser} {@code item modify} ({@code OPAQUE_BARRIER}) and
 *       {@code item replace ... from entity} source resolution + {@code EQUIPMENT} read</li>
 *   <li><b>P1-B4 &amp; P2-6</b>: {@link CfgGvnCsePass} {@code singleDefLocalSsa} filters for
 *       {@link LocalSsaForm.DefSite.Inst} + zero-alloc BFS in {@code hasConflictingPath}</li>
 *   <li><b>P1-B5</b>: {@link PredicateLowerer} Vanilla parity fixes ({@code entity_properties.location}
 *       uses {@code CTX_DIM}, {@code can_see_sky} without {@code POS_LOADED_IN_BOUNDS},
 *       {@code ScoreboardValue} {@code scale==1.0f} float rounding, cyclic {@code reference} folds to
 *       {@link Expr#FALSE})</li>
 *   <li><b>P2-4</b>: {@link CfgDsePass} drops dead {@code SlotLoad} after Shadow Spill barriers when
 *       covered by the enclosing {@code BarrierWindow.flushMask()}</li>
 *   <li><b>P3</b>: {@code data get storage} {@code Double.NaN} unscaled vs explicit-scale parity</li>
 * </ul>
 */
class Pre050IrFixesTest {

    // ---- P1-B2: OpRegistry ctxReadMask / readsWorldGlobals + Defense-in-Depth ----

    @Test
    void p1_b2_opRegistryCtxDimAndReadsWorldGlobalsPlusDefenseInDepth() {
        EffectSummary storageRootEff = OpRegistry.NBT_STORAGE_ROOT.computeEffect(
                List.of(Expr.Const.ofObj(ResourceId.of("ns", "db"))), null);
        assertNotEquals(0, storageRootEff.ctxReadMask() & StateLoc.CTX_DIM_MASK,
                "NBT_STORAGE_ROOT MUST declare CTX_DIM_MASK");

        EffectSummary entityRootEff = OpRegistry.NBT_ENTITY_ROOT.computeEffect(
                List.of(new Expr.Load(StateLoc.CTX_EXECUTOR, ValueType.ENTITY)), null);
        assertNotEquals(0, entityRootEff.ctxReadMask() & StateLoc.CTX_DIM_MASK,
                "NBT_ENTITY_ROOT MUST declare CTX_DIM_MASK");

        EffectSummary entTypeEff = OpRegistry.PRED_ENTITY_TYPE.computeEffect(
                List.of(Expr.Const.ofObj(new PredicateLowerer.EntityTypeSpec(List.of("minecraft:pig"), List.of()))), null);
        assertNotEquals(0, entTypeEff.ctxReadMask() & StateLoc.CTX_DIM_MASK,
                "PRED_ENTITY_TYPE MUST declare CTX_DIM_MASK");
        assertNotEquals(0, entTypeEff.ctxReadMask() & StateLoc.CTX_EXECUTOR_MASK);

        EffectSummary scoreMatchDynEff = OpRegistry.QUERY_SCORE_MATCHES_DYN.computeEffect(
                List.of(Expr.Const.ofObj(new ScoreHolder.Named("#a")), Expr.Const.ofObj("o"), Expr.Const.ofObj(ScoreRange.exact(1))),
                null);
        assertNotEquals(0, scoreMatchDynEff.ctxReadMask() & StateLoc.CTX_DIM_MASK,
                "QUERY_SCORE_MATCHES_DYN MUST declare CTX_DIM_MASK");
        assertTrue(scoreMatchDynEff.readsWorldGlobals(),
                "QUERY_SCORE_MATCHES_DYN MUST declare readsWorldGlobals=true");

        EffectSummary scoreCmpDynEff = OpRegistry.QUERY_SCORE_COMPARE_DYN.computeEffect(
                List.of(Expr.Const.ofObj(new ScoreHolder.Named("#a")), Expr.Const.ofObj("o1"), Expr.Const.ofInt(0),
                        Expr.Const.ofObj(new ScoreHolder.Named("#b")), Expr.Const.ofObj("o2")),
                null);
        assertNotEquals(0, scoreCmpDynEff.ctxReadMask() & StateLoc.CTX_DIM_MASK,
                "QUERY_SCORE_COMPARE_DYN MUST declare CTX_DIM_MASK");
        assertTrue(scoreCmpDynEff.readsWorldGlobals(),
                "QUERY_SCORE_COMPARE_DYN MUST declare readsWorldGlobals=true");

        // Precision check: ENTITY_SYNC(Self) does NOT falsely force DIM/POS
        assertEquals(StateLoc.CTX_EXECUTOR_MASK,
                ContextLivenessAnalysis.opDescImplicitCtxMask(
                        OpRegistry.ENTITY_SYNC, List.of(Expr.Const.ofObj(EntityRef.SELF))));

        // Defense-in-depth: custom OpDesc with needsLevel/needsExecutor/needsPos but .pure() (ctxReadMask == 0)
        OpDesc underDeclaredQuery = OpDesc.query("test.under_declared_ctx_query", "underDeclaredCtxQuery")
                .returnType(ValueType.INT)
                .needsLevel(true).needsExecutor(true).needsPos(true)
                .pure()
                .build();

        ResourceId fnId = ResourceId.of("p1b2", "defense");
        IrFunction fn = new IrFunction(
                fnId, FunctionKind.PLAIN, List.of(),
                new Region(List.of(
                        new IrOp.WriteState(new StateLoc.Local(0, ValueType.INT),
                                new Expr.Query(underDeclaredQuery, List.of()), false, 1),
                        new IrOp.WriteState(StateLoc.CTX_DIM,
                                new Expr.Query(OpRegistry.RESOLVE_LEVEL, List.of(Expr.Const.ofString("minecraft:the_nether"))),
                                false, 2),
                        new IrOp.WriteState(new StateLoc.Local(1, ValueType.INT),
                                new Expr.Query(underDeclaredQuery, List.of()), false, 3),
                        new IrOp.WriteState(new StateLoc.Score(ScoreSlot.dummyNamed("#sum", "obj")),
                                Expr.add(new Expr.Load(new StateLoc.Local(0, ValueType.INT), ValueType.INT),
                                        new Expr.Load(new StateLoc.Local(1, ValueType.INT), ValueType.INT),
                                        ValueType.INT), true, 4)
                )),
                ConstPool.EMPTY);
        IrPack pack = IrPack.builder().dummyObjective("obj").addFunction(fn).build();
        EffectAnalyzer ea = new EffectAnalyzer(pack);
        ContextLivenessAnalysis cla = new ContextLivenessAnalysis(pack, ea);

        int live = cla.fineLiveInMask(fnId);
        int expectedBits = ContextLivenessAnalysis.BIT_DIM
                | ContextLivenessAnalysis.BIT_EXECUTOR
                | ContextLivenessAnalysis.BIT_X
                | ContextLivenessAnalysis.BIT_Y
                | ContextLivenessAnalysis.BIT_Z;
        assertEquals(expectedBits, live & expectedBits,
                "ContextLivenessAnalysis defense-in-depth MUST mark DIM/EXECUTOR/POS live for needsLevel/needsExecutor/needsPos");

        LoweredFunction raw = new SemanticToCfgLowerer(false, false, false).lower(fn, pack, ea, cla);
        CfgGraph cfg = CfgGraph.build(raw);
        DominatorTree dom = DominatorTree.compute(cfg);
        LocalSsaForm ssa = LocalSsaForm.build(raw, cfg, dom);

        // LocalSsaForm MUST record CtxVar(DIM/EXECUTOR/X/Y/Z) reads on the first query instruction
        List<LoweredInst> b0 = raw.blocks().get(0).instructions();
        int qIdx = -1;
        for (int i = 0; i < b0.size(); i++) {
            if (b0.get(i) instanceof LoweredInst.WriteStateInst ws
                    && ws.value() instanceof Expr.Query q
                    && q.desc().equals(underDeclaredQuery)) {
                qIdx = i;
                break;
            }
        }
        assertTrue(qIdx >= 0, "Expected WriteStateInst with underDeclaredQuery in block 0");
        Map<LocalSsaForm.SsaVar, LocalSsaForm.SsaValue> reads0 = ssa.reachingReadsAt(0, qIdx);
        assertNotNull(reads0.get(new LocalSsaForm.SsaVar.CtxVar(StateLoc.CtxSlot.DIM)),
                "LocalSsaForm MUST record CtxVar(DIM) read for needsLevel query");
        assertNotNull(reads0.get(new LocalSsaForm.SsaVar.CtxVar(StateLoc.CtxSlot.EXECUTOR)),
                "LocalSsaForm MUST record CtxVar(EXECUTOR) read for needsExecutor query");
        assertNotNull(reads0.get(new LocalSsaForm.SsaVar.CtxVar(StateLoc.CtxSlot.X)),
                "LocalSsaForm MUST record CtxVar(X) read for needsPos query");

        // CfgGvnCsePass MUST NOT CSE the two queries across the intervening CTX_DIM write!
        CfgGvnCsePass.GvnResult gvn = CfgGvnCsePass.run(raw, pack, ea, cfg, dom, ssa);
        assertEquals(0, gvn.eliminatedExprs(),
                "CfgGvnCsePass defense-in-depth MUST NOT CSE a needsLevel query across a CTX_DIM write!");
    }

    // ---- P1-B3: McFunctionParser.parseItem Effects ----

    @Test
    void p1_b3_parseItemModifyIsOpaqueBarrierAndReplaceFromEntityMergesSourceEffects() {
        McFunctionParser parser = new McFunctionParser();
        IrFunction fn = parser.parseFunction(ResourceId.of("p1b3", "items"), """
                item modify entity @e[type=armor_stand] armor.head my:mod
                item modify block 0 64 0 container.0 my:mod
                item replace entity @e[type=armor_stand] armor.head from entity @e[type=zombie,tag=src] weapon.mainhand
                item replace entity @e[type=armor_stand] armor.head from entity @e[type=zombie] weapon.mainhand my:mod
                item replace block 0 64 0 container.0 from entity @e[type=skeleton,tag=archer] weapon.mainhand
                """);
        IrPack pack = IrPack.builder().addFunction(fn).build();
        EffectAnalyzer ea = new EffectAnalyzer(pack);

        List<IrOp> ops = fn.body().ops();
        assertEquals(5, ops.size());

        // 1. item modify entity -> OPAQUE_BARRIER
        EffectSummary modEnt = ea.analyzeOp(ops.get(0));
        assertTrue(modEnt.opaqueWorldBarrier(), "item modify entity MUST be OPAQUE_BARRIER");

        // 2. item modify block -> OPAQUE_BARRIER
        EffectSummary modBlk = ea.analyzeOp(ops.get(1));
        assertTrue(modBlk.opaqueWorldBarrier(), "item modify block MUST be OPAQUE_BARRIER");

        // 3. item replace entity <dst> from entity <src> -> merges src resolution + EQUIPMENT read
        EffectSummary repEnt = ea.analyzeOp(ops.get(2));
        assertFalse(repEnt.opaqueWorldBarrier(), "Non-player item replace without modifier stays non-barrier");
        assertTrue(repEnt.entities().readTags().contains("src"),
                "item replace entity ... from entity @e[type=zombie,tag=src] MUST include src tag read");
        assertNotEquals(0L, repEnt.entities().readFieldMask() & EntityFieldId.EQUIPMENT.bitMask(),
                "item replace entity ... from entity MUST include EQUIPMENT read");
        assertNotEquals(0L, repEnt.entities().readTypeMask() & SelectorPlan.typeBit("minecraft:zombie"),
                "item replace entity ... from entity @e[type=zombie] MUST include zombie readTypeMask");
        assertNotEquals(0L, repEnt.entities().writeFieldMask() & EntityFieldId.EQUIPMENT.bitMask(),
                "item replace entity MUST include EQUIPMENT write");

        // 4. item replace entity ... from entity ... <modifier> -> OPAQUE_BARRIER
        EffectSummary repWithMod = ea.analyzeOp(ops.get(3));
        assertTrue(repWithMod.opaqueWorldBarrier(), "item replace with trailing modifier MUST be OPAQUE_BARRIER");

        // 5. item replace block ... from entity <src> -> merges src resolution + EQUIPMENT read
        EffectSummary repBlk = ea.analyzeOp(ops.get(4));
        assertFalse(repBlk.opaqueWorldBarrier());
        assertTrue(repBlk.entities().readTags().contains("archer"),
                "item replace block ... from entity @e[type=skeleton,tag=archer] MUST include src tag read");
        assertNotEquals(0L, repBlk.entities().readFieldMask() & EntityFieldId.EQUIPMENT.bitMask(),
                "item replace block ... from entity MUST include EQUIPMENT read");
    }

    // ---- P1-B4 & P2-6: CfgGvnCsePass singleDefLocalSsa ignores DefSite.Phi + zero-alloc BFS ----

    @Test
    void p1_b4_and_p2_6_cfgGvnSingleDefLocalSsaIgnoresPhiAndBfsDetectsBranchConflict() {
        // Diamond CFG:
        //   B0: CondBranch(score #flag == 1, B1, B2)
        //   B1: local0 = nbt.storage_root(ns:db)    [single-def local0! IDF places DefSite.Phi(local0) at B3!]
        //       local1 = local0                     [copy alias should resolve local0 -> DefSite.Inst, NOT DefSite.Phi!]
        //       local2 = nbt.get_key(local0, "k")
        //       local3 = nbt.get_key(local1, "k")   [MUST CSE against local2 via singleDefLocalSsa alias!]
        //       Jump(B3)
        //   B2: STORAGE_ACCESS(SET ns:db k 1)
        //       Jump(B3)
        //   B3 (merge, has Phi for local0):
        //       local4 = nbt.storage_root(ns:db)    [dominator B0 has no prior root; B2 conflicts on diamond]
        //       ExitInst
        ResourceId dbId = ResourceId.of("ns", "db");
        Expr dbConst = Expr.Const.ofObj(dbId);
        StateLoc.Local l0 = new StateLoc.Local(0, ValueType.OBJECT);
        StateLoc.Local l1 = new StateLoc.Local(1, ValueType.OBJECT);
        StateLoc.Local l2 = new StateLoc.Local(2, ValueType.OBJECT);
        StateLoc.Local l3 = new StateLoc.Local(3, ValueType.OBJECT);
        StateLoc.Local l4 = new StateLoc.Local(4, ValueType.OBJECT);
        StateLoc.Local l5 = new StateLoc.Local(5, ValueType.OBJECT);

        BasicBlock b0 = new BasicBlock(0, List.of(
                new LoweredInst.WriteStateInst(l4, new Expr.Query(OpRegistry.NBT_STORAGE_ROOT, List.of(dbConst)), -1, false, 1),
                new LoweredInst.CondBranch(
                        Expr.eq(new Expr.Load(new StateLoc.Score(ScoreSlot.dummyNamed("#flag", "obj")), ValueType.INT),
                                Expr.Const.ofInt(1)),
                        1, 2, false, 2)
        ));
        BasicBlock b1 = new BasicBlock(1, List.of(
                new LoweredInst.WriteStateInst(l0, new Expr.Query(OpRegistry.NBT_GET_KEY,
                        List.of(new Expr.Load(l4, ValueType.OBJECT), Expr.Const.ofString("players"))), -1, false, 3),
                // Duplicate query CSEs to `l1 = Load(l0)`, which was NOT in `ssa.reachingReadsAt(1, 1)` ->
                // forces `recordLocalCopyAlias` to look up `singleDefLocalSsa.get(0)` (MUST be DefSite.Inst, NOT Phi!)
                new LoweredInst.WriteStateInst(l1, new Expr.Query(OpRegistry.NBT_GET_KEY,
                        List.of(new Expr.Load(l4, ValueType.OBJECT), Expr.Const.ofString("players"))), -1, false, 4),
                new LoweredInst.WriteStateInst(l2, new Expr.Query(OpRegistry.NBT_GET_KEY,
                        List.of(new Expr.Load(l0, ValueType.OBJECT), Expr.Const.ofString("hp"))), -1, false, 5),
                new LoweredInst.WriteStateInst(l3, new Expr.Query(OpRegistry.NBT_GET_KEY,
                        List.of(new Expr.Load(l1, ValueType.OBJECT), Expr.Const.ofString("hp"))), -1, false, 6),
                new LoweredInst.Jump(3, 7)
        ));
        BasicBlock b2 = new BasicBlock(2, List.of(
                new LoweredInst.IntrinsicInst(OpRegistry.STORAGE_ACCESS,
                        List.of(dbConst, Expr.Const.ofObj(CompiledPath.parse("players.hp")),
                                Expr.Const.ofInt(StorageOpKind.SET.ordinal()),
                                Expr.Const.ofObj(new NbtValueExpr.Literal(new NbtValue.NbtInt(99))),
                                Expr.Const.ofDouble(1.0)),
                        -1, false, 8),
                new LoweredInst.Jump(3, 9)
        ));
        BasicBlock b3 = new BasicBlock(3, List.of(
                // Post-diamond read of same root: B2 wrote ns:db, so zero-alloc BFS MUST detect conflict and NOT CSE!
                new LoweredInst.WriteStateInst(l5, new Expr.Query(OpRegistry.NBT_STORAGE_ROOT, List.of(dbConst)), -1, false, 10),
                new LoweredInst.ExitInst(11)
        ));

        ResourceId fnId = ResourceId.of("p1b4", "phi_alias_and_bfs");
        LoweredFunction lf = new LoweredFunction(
                fnId, FunctionKind.PLAIN, List.of(), "p1b4/phi_alias_and_bfs",
                List.of(),
                Map.of(0, ValueType.OBJECT, 1, ValueType.OBJECT, 2, ValueType.OBJECT,
                        3, ValueType.OBJECT, 4, ValueType.OBJECT, 5, ValueType.OBJECT),
                0, 0, 0, StateLoc.CTX_DIM_MASK, 3,
                List.of(b0, b1, b2, b3), List.of(), false);

        IrPack pack = IrPack.builder().dummyObjective("obj").build();
        EffectAnalyzer ea = new EffectAnalyzer(pack);
        CfgGraph cfg = CfgGraph.build(lf);
        DominatorTree dom = DominatorTree.compute(cfg);
        LocalSsaForm ssa = LocalSsaForm.build(lf, cfg, dom);

        // Confirm B3 genuinely has a DefSite.Phi for local 0 (triggering the P1-B4 condition!)
        boolean hasPhiForL0 = ssa.phisInBlock(3).stream()
                .anyMatch(p -> p.var() instanceof LocalSsaForm.SsaVar.LocalVar lv && lv.localId() == 0);
        assertTrue(hasPhiForL0, "Test setup requires a Phi node for single-def local 0 at merge block B3");

        CfgGvnCsePass.GvnResult res = CfgGvnCsePass.run(lf, pack, ea, cfg, dom, ssa);
        assertEquals(2, res.eliminatedExprs(),
                "l1 MUST CSE to Load(l0) AND l3 = nbt.get_key(l1, 'hp') MUST CSE against l2 via DefSite.Inst alias!");

        // Confirm l5 in B3 was NOT wrongly CSE'd across conflicting B2 branch!
        LoweredInst.WriteStateInst b3Write = assertInstanceOf(
                LoweredInst.WriteStateInst.class, res.function().blocks().get(3).instructions().get(0));
        assertInstanceOf(Expr.Query.class, b3Write.value(),
                "Zero-alloc BFS MUST detect conflicting write in B2 and keep post-diamond NBT_STORAGE_ROOT!");
    }

    // ---- P1-B5: PredicateLowerer Vanilla Parity Fixes ----

    @Test
    void p1_b5_predicateLowererParityFixes() {
        // (a) entity_properties.location uses caller's StateLoc.CTX_DIM (NOT ENTITY_LEVEL)
        var entLoc = PredicateLowerer.lowerInline("""
                {
                  "condition": "minecraft:entity_properties",
                  "entity": "this",
                  "predicate": {
                    "location": {
                      "dimension": "minecraft:overworld",
                      "block": {"blocks": "minecraft:stone"}
                    }
                  }
                }
                """);
        assertTrue(entLoc.fullyNative());
        assertFalse(exprContainsQuery(entLoc.expr(), OpRegistry.ENTITY_LEVEL),
                "entity_properties.location MUST use caller CTX_DIM, NOT ENTITY_LEVEL");
        assertTrue(exprContainsQuery(entLoc.expr(), OpRegistry.BLOCK_MATCHES),
                "entity_properties.location single block with useCallerLevel=true should use BLOCK_MATCHES");

        // (b) location.can_see_sky has NO POS_LOADED_IN_BOUNDS / LEVEL_CHUNK_LOADED conjunction
        for (String json : List.of(
                "{\"condition\":\"minecraft:location_check\",\"predicate\":{\"can_see_sky\":true}}",
                "{\"condition\":\"minecraft:location_check\",\"predicate\":{\"can_see_sky\":false}}",
                "{\"condition\":\"minecraft:entity_properties\",\"entity\":\"this\",\"predicate\":{\"location\":{\"can_see_sky\":true}}}"
        )) {
            var res = PredicateLowerer.lowerInline(json);
            assertTrue(res.fullyNative());
            assertTrue(exprContainsQuery(res.expr(), OpRegistry.PRED_CAN_SEE_SKY));
            assertFalse(exprContainsQuery(res.expr(), OpRegistry.POS_LOADED_IN_BOUNDS),
                    "can_see_sky MUST NOT be wrapped in POS_LOADED_IN_BOUNDS: " + json);
            assertFalse(exprContainsQuery(res.expr(), OpRegistry.LEVEL_CHUNK_LOADED),
                    "can_see_sky MUST NOT be wrapped in LEVEL_CHUNK_LOADED: " + json);
        }

        // (c) ScoreboardValue with scale == 1.0f preserves float rounding (|score| > 2^24 parity!)
        var scoreVal = PredicateLowerer.lowerInline("""
                {
                  "condition": "minecraft:value_check",
                  "value": {"type": "minecraft:score", "target": {"type": "minecraft:fixed", "name": "#big"}, "score": "s"},
                  "range": 16777216
                }
                """);
        assertTrue(scoreVal.fullyNative());
        assertTrue(exprContainsQuery(scoreVal.expr(), OpRegistry.PRED_ROUND_SCALED),
                "ScoreboardValue with scale == 1.0f MUST still emit PRED_ROUND_SCALED for >2^24 float rounding parity");

        // Execute in VanillaReferenceInterpreter with score = 16777217 (2^24 + 1 -> rounds to 16777216.0f!)
        ResourceId fnId = ResourceId.of("p1b5", "float_round");
        IrFunction fn = new IrFunction(fnId, FunctionKind.PLAIN, List.of(),
                Region.of(new IrOp.If(scoreVal.expr(),
                        Region.of(new IrOp.WriteState(new StateLoc.Score(ScoreSlot.dummyNamed("#matched", "s")),
                                Expr.Const.ofInt(1), true, 1)),
                        Region.EMPTY, false, 1)),
                ConstPool.EMPTY);
        IrPack pack = IrPack.builder().dummyObjective("s").addFunction(fn).build();
        MockWorld world = new MockWorld();
        world.setScore("#big", "s", 16777217);
        new VanillaReferenceInterpreter(pack).execute(
                fnId, world, null, 0, 64, 0, 0f, 0f, VanillaReferenceInterpreter.ExecConfig.VANILLA_DEFAULT);
        assertEquals(1, world.getScore("#matched", "s"),
                "ScoreboardValue(scale=1.0f) for 16777217 MUST round via float to 16777216 matching Vanilla!");

        // (d) Cyclic named minecraft:reference folds back-edge directly to Expr.FALSE (even inside inverted!)
        Map<String, String> cyclicPreds = Map.of(
                "cyc:self", "{\"condition\":\"minecraft:reference\",\"name\":\"cyc:self\"}",
                "cyc:not_self", "{\"condition\":\"minecraft:inverted\",\"term\":{\"condition\":\"minecraft:reference\",\"name\":\"cyc:not_self\"}}",
                "cyc:a", "{\"condition\":\"minecraft:reference\",\"name\":\"cyc:b\"}",
                "cyc:b", "{\"condition\":\"minecraft:reference\",\"name\":\"cyc:a\"}"
        );
        var selfRes = PredicateLowerer.lowerNamed(ResourceId.of("cyc", "self"), cyclicPreds);
        assertTrue(selfRes.fullyNative());
        assertEquals(Expr.FALSE, selfRes.expr());

        var abRes = PredicateLowerer.lowerNamed(ResourceId.of("cyc", "a"), cyclicPreds);
        assertTrue(abRes.fullyNative());
        assertEquals(Expr.FALSE, abRes.expr());

        var notSelfRes = PredicateLowerer.lowerNamed(ResourceId.of("cyc", "not_self"), cyclicPreds);
        assertTrue(notSelfRes.fullyNative());
        assertFalse(exprContainsQuery(notSelfRes.expr(), OpRegistry.PREDICATE_EVAL_REF),
                "Cyclic inverted reference MUST NOT emit PREDICATE_EVAL_REF (would flip parity on re-entry!)");
        assertEquals(Expr.not(Expr.FALSE), notSelfRes.expr());
    }

    // ---- P2-4: CfgDsePass drops dead SlotLoad after Shadow Spill barriers ----

    @Test
    void p2_4_cfgDseDropsDeadShadowSlotLoadCoveredByFlushMaskAndKeepsLiveOrUnflushed() {
        ScoreSlot slot0 = ScoreSlot.dummyNamed("#x", "obj");
        PromotedSlot ps0 = new PromotedSlot(0, slot0, "#x", "obj");
        LoweredInst barrier = new LoweredInst.IntrinsicInst(
                OpRegistry.OPAQUE_ACTION,
                List.of(Expr.Const.ofString("say hi"), Expr.Const.ofObj(EffectSummary.OPAQUE_BARRIER)),
                -1, false, 3);

        IrPack pack = IrPack.builder().dummyObjective("obj").build();
        EffectAnalyzer ea = new EffectAnalyzer(pack);
        ContextLivenessAnalysis cla = new ContextLivenessAnalysis(pack, ea);

        // Case 1: Dirty slot 0 flushed in shadow window AND dead after barrier -> SlotLoad(0) DROPPED, SlotFlush(0) KEPT!
        LoweredFunction lfDeadAfter = new LoweredFunction(
                ResourceId.of("p24", "dead_after"), FunctionKind.PLAIN, List.of(), "p24/dead_after",
                List.of(ps0), Map.of(), 0, 0, 0, StateLoc.CTX_ALL_MASK, 1,
                List.of(
                        new BasicBlock(0, List.of(
                                new LoweredInst.WriteStateInst(new StateLoc.Score(slot0), Expr.Const.ofInt(5), 0, false, 1),
                                new LoweredInst.SlotFlush(0, slot0, 2),
                                new LoweredInst.CtxMaterialize(3),
                                barrier,
                                new LoweredInst.SlotLoad(0, slot0, 4),
                                new LoweredInst.Jump(1, 5)
                        )),
                        new BasicBlock(1, List.of(new LoweredInst.ExitInst(6)))
                ),
                List.of(), true);
        CfgDsePass.DseResult res1 = CfgDsePass.run(lfDeadAfter, pack, ea, cla);
        List<LoweredInst> b0Insts1 = res1.function().blocks().get(0).instructions();
        assertTrue(b0Insts1.stream().noneMatch(i -> i instanceof LoweredInst.SlotLoad),
                "Dead shadow SlotLoad(0) covered by BarrierWindow.flushMask() MUST be dropped even when dirty!");
        assertEquals(1, b0Insts1.stream().filter(i -> i instanceof LoweredInst.SlotFlush).count(),
                "Dirty shadow SlotFlush(0) MUST remain kept");

        // Case 2: Dirty slot 0 flushed in shadow window AND READ after barrier -> SlotLoad(0) MUST BE KEPT!
        LoweredFunction lfLiveAfter = new LoweredFunction(
                ResourceId.of("p24", "live_after"), FunctionKind.PLAIN, List.of(), "p24/live_after",
                List.of(ps0), Map.of(), 0, 0, 0, StateLoc.CTX_ALL_MASK, 1,
                List.of(
                        new BasicBlock(0, List.of(
                                new LoweredInst.WriteStateInst(new StateLoc.Score(slot0), Expr.Const.ofInt(5), 0, false, 1),
                                new LoweredInst.SlotFlush(0, slot0, 2),
                                new LoweredInst.CtxMaterialize(3),
                                barrier,
                                new LoweredInst.SlotLoad(0, slot0, 4),
                                new LoweredInst.WriteStateInst(new StateLoc.Score(ScoreSlot.dummyNamed("#out", "obj")),
                                        new Expr.Load(new StateLoc.Score(slot0), ValueType.INT), -1, false, 5),
                                new LoweredInst.Jump(1, 6)
                        )),
                        new BasicBlock(1, List.of(new LoweredInst.ExitInst(7)))
                ),
                List.of(), true);
        CfgDsePass.DseResult res2 = CfgDsePass.run(lfLiveAfter, pack, ea, cla);
        assertEquals(1, res2.function().blocks().get(0).instructions().stream()
                        .filter(i -> i instanceof LoweredInst.SlotLoad).count(),
                "Live shadow SlotLoad(0) read after barrier MUST be kept");

        // Case 3: Dirty slot 0 NOT in BarrierWindow.flushMask() (reload-only window) -> SlotLoad(0) MUST BE KEPT!
        LoweredFunction lfUnflushed = new LoweredFunction(
                ResourceId.of("p24", "unflushed"), FunctionKind.PLAIN, List.of(), "p24/unflushed",
                List.of(ps0), Map.of(), 0, 0, 0, StateLoc.CTX_ALL_MASK, 1,
                List.of(
                        new BasicBlock(0, List.of(
                                new LoweredInst.WriteStateInst(new StateLoc.Score(slot0), Expr.Const.ofInt(5), 0, false, 1),
                                new LoweredInst.CtxMaterialize(2),
                                barrier,
                                new LoweredInst.SlotLoad(0, slot0, 3),
                                new LoweredInst.Jump(1, 4)
                        )),
                        new BasicBlock(1, List.of(new LoweredInst.ExitInst(5)))
                ),
                List.of(), true);
        CfgDsePass.DseResult res3 = CfgDsePass.run(lfUnflushed, pack, ea, cla);
        assertEquals(1, res3.function().blocks().get(0).instructions().stream()
                        .filter(i -> i instanceof LoweredInst.SlotLoad).count(),
                "Dirty shadow SlotLoad(0) NOT covered by flushMask MUST NOT be dropped");
    }

    // ---- P3: data get storage Double.NaN unscaled vs explicit-scale parity ----

    @Test
    void p3_dataGetStorageNaNUnscaledVsExplicitScaleParity() {
        assertEquals(42, new NbtValue.NbtInt(42).dataGetResult(Double.NaN));
        assertEquals(5, new NbtValue.NbtString("hello").dataGetResult(Double.NaN));

        IrPack pack = new McFunctionParser.PackSourceBuilder()
                .dummyObjective("out")
                .function("p3:data_get", """
                        execute store result score #str_len out run data get storage p3:s text
                        execute store success score #str_scaled_ok out run data get storage p3:s text 1.0
                        execute store result score #num_unscaled out run data get storage p3:s num
                        execute store result score #num_scaled out run data get storage p3:s num 10
                        """)
                .build();
        MockWorld w = new MockWorld();
        w.setStoragePath(ResourceId.of("p3", "s"), CompiledPath.parse("text"), new NbtValue.NbtString("hello"));
        w.setStoragePath(ResourceId.of("p3", "s"), CompiledPath.parse("num"), new NbtValue.NbtInt(7));

        new VanillaReferenceInterpreter(pack).execute(
                ResourceId.of("p3", "data_get"), w, null, 0, 64, 0, 0f, 0f,
                VanillaReferenceInterpreter.ExecConfig.VANILLA_DEFAULT);

        assertEquals(5, w.getScore("#str_len", "out"), "Unscaled data get on StringTag returns length");
        assertEquals(0, w.getScore("#str_scaled_ok", "out"), "Explicit scale=1.0 on StringTag MUST fail");
        assertEquals(7, w.getScore("#num_unscaled", "out"));
        assertEquals(70, w.getScore("#num_scaled", "out"));
    }

    private static boolean exprContainsQuery(Expr expr, OpDesc desc) {
        if (expr == null) return false;
        boolean[] found = new boolean[1];
        IrTraversal.forEachExpr(expr, e -> {
            if (e instanceof Expr.Query q && q.desc().equals(desc)) found[0] = true;
        });
        return found[0];
    }
}
