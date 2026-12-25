package com.mcfjit.ir;

import com.mcfjit.ir.analysis.*;
import com.mcfjit.ir.interp.MockEntity;
import com.mcfjit.ir.interp.MockWorld;
import com.mcfjit.ir.interp.VanillaReferenceInterpreter;
import com.mcfjit.ir.lower.*;
import com.mcfjit.ir.lower.opt.*;
import com.mcfjit.ir.model.*;
import com.mcfjit.ir.parser.McFunctionParser;
import com.mcfjit.ir.pass.*;
import com.mcfjit.ir.verify.IrVerifier;
import org.junit.jupiter.api.Test;

import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Focused regression tests for all Compiler & IR P0 bugs (P0-02, P0-04..P0-12).
 */
final class CompilerP0P1AuditRegressionTest {

    // ---- P0-02: CoordExpr.computeLocalDelta exact Vanilla LocalCoordinates.getPosition parity ----

    private static double[] vanillaLocalDelta(float yaw, float pitch, double left, double up, double forwards) {
        double deg2rad = Math.PI / 180.0;
        float f = (float) Math.cos((yaw + 90.0f) * deg2rad);
        float g = (float) Math.sin((yaw + 90.0f) * deg2rad);
        float h = (float) Math.cos(-pitch * deg2rad);
        float i = (float) Math.sin(-pitch * deg2rad);
        float j = (float) Math.cos((-pitch + 90.0f) * deg2rad);
        float k = (float) Math.sin((-pitch + 90.0f) * deg2rad);
        double fx = f * h, fy = i, fz = g * h;
        double ux = f * j, uy = k, uz = g * j;
        // Vanilla: Vec3 leftVec = fwd.cross(up).scale(-1.0D)
        double lx = -(fy * uz - fz * uy);
        double ly = -(fz * ux - fx * uz);
        double lz = -(fx * uy - fy * ux);
        return new double[]{
                fx * forwards + ux * up + lx * left,
                fy * forwards + uy * up + ly * left,
                fz * forwards + uz * up + lz * left
        };
    }

    @Test
    void p0_02_computeLocalDeltaMatchesVanillaAcrossAllQuadrantsAndPitches() {
        // Explicit cardinal direction sign checks (pitch=0):
        // Facing South (yaw=0 -> +Z): left is East (+X)
        double[] southLeft = CoordExpr.computeLocalDelta(0f, 0f, 1.0, 0.0, 0.0);
        assertEquals(1.0, southLeft[0], 1e-6, "Facing South (+Z), ^1 ^0 ^0 MUST move East (+X)");
        assertEquals(0.0, southLeft[1], 1e-6);
        assertEquals(0.0, southLeft[2], 1e-6);

        // Facing West (yaw=90 -> -X): left is South (+Z)
        double[] westLeft = CoordExpr.computeLocalDelta(90f, 0f, 1.0, 0.0, 0.0);
        assertEquals(0.0, westLeft[0], 1e-6);
        assertEquals(0.0, westLeft[1], 1e-6);
        assertEquals(1.0, westLeft[2], 1e-6, "Facing West (-X), ^1 ^0 ^0 MUST move South (+Z)");

        // Facing North (yaw=180 -> -Z): left is West (-X)
        double[] northLeft = CoordExpr.computeLocalDelta(180f, 0f, 1.0, 0.0, 0.0);
        assertEquals(-1.0, northLeft[0], 1e-6, "Facing North (-Z), ^1 ^0 ^0 MUST move West (-X)");
        assertEquals(0.0, northLeft[1], 1e-6);
        assertEquals(0.0, northLeft[2], 1e-6);

        // Facing East (yaw=-90 -> +X): left is North (-Z)
        double[] eastLeft = CoordExpr.computeLocalDelta(-90f, 0f, 1.0, 0.0, 0.0);
        assertEquals(0.0, eastLeft[0], 1e-6);
        assertEquals(0.0, eastLeft[1], 1e-6);
        assertEquals(-1.0, eastLeft[2], 1e-6, "Facing East (+X), ^1 ^0 ^0 MUST move North (-Z)");

        // Exhaustive grid across quadrants, diagonals, and pitches
        float[] yaws = {0f, 45f, 90f, 135f, 180f, -135f, -90f, -45f, 270f, 315f};
        float[] pitches = {-90f, -45f, 0f, 45f, 90f};
        double[][] vecs = {{1, 0, 0}, {-2.5, 0, 0}, {0, 1, 0}, {0, 0, 1}, {1.5, -0.75, 2.25}};
        for (float yaw : yaws) {
            for (float pitch : pitches) {
                for (double[] v : vecs) {
                    double[] expected = vanillaLocalDelta(yaw, pitch, v[0], v[1], v[2]);
                    double[] actual = CoordExpr.computeLocalDelta(yaw, pitch, v[0], v[1], v[2]);
                    for (int axis = 0; axis < 3; axis++) {
                        assertEquals(expected[axis], actual[axis], 1e-12,
                                "Mismatch at yaw=" + yaw + " pitch=" + pitch + " axis=" + axis);
                    }
                }
            }
        }
    }

    // ---- P0-04: Layer-2 CFG inlining rejects callees with opaque/fallback return-capable intrinsics ----

    @Test
    void p0_04_cfgInliningRejectsOpaqueAndFallbackIntrinsics() {
        List<IrOp.Intrinsic> unsafeIntrinsics = List.of(
                new IrOp.Intrinsic(OpRegistry.OPAQUE_ACTION, List.of(Expr.Const.ofString("return 1")), -1, 1),
                new IrOp.Intrinsic(OpRegistry.VANILLA_ACTION_CMD, List.of(Expr.Const.ofObj(new Object()), Expr.FALSE, Expr.Const.ofObj(EffectSummary.OPAQUE_BARRIER)), -1, 1),
                new IrOp.Intrinsic(OpRegistry.MACRO_TEMPLATE_LINE, List.of(Expr.Const.ofString("$return $(x)"), Expr.Const.ofObj(List.of()), Expr.Const.ofObj(EffectSummary.PURE)), -1, 1),
                new IrOp.Intrinsic(OpRegistry.TEMPLATE_ACTION_CMD, List.of(Expr.Const.ofObj(new Object()), Expr.FALSE, Expr.Const.ofObj(EffectSummary.OPAQUE_BARRIER)), -1, 1)
        );
        SemanticToCfgLowerer lowerer = new SemanticToCfgLowerer(true, true, true, false, false, true);
        for (int i = 0; i < unsafeIntrinsics.size(); i++) {
            ResourceId calleeId = ResourceId.of("p004", "callee_" + i);
            ResourceId callerId = ResourceId.of("p004", "caller_" + i);
            IrFunction callee = new IrFunction(calleeId, FunctionKind.PLAIN, List.of(),
                    Region.of(unsafeIntrinsics.get(i)), ConstPool.EMPTY);
            IrFunction caller = new IrFunction(callerId, FunctionKind.PLAIN, List.of(),
                    Region.of(
                            new IrOp.Call(new Callee.Direct(calleeId), List.of(), 0, 1),
                            new IrOp.WriteState(new StateLoc.Score(ScoreSlot.dummyNamed("#after", "s")),
                                    Expr.Const.ofInt(1), true, 2)),
                    ConstPool.EMPTY);
            IrPack pack = IrPack.builder().dummyObjective("s").addFunction(callee).addFunction(caller).build();
            LoweredFunction lf = lowerer.lower(caller, pack);
            IrVerifier.assertValid(lf);
            boolean stillCalls = lf.blocks().stream().flatMap(b -> b.instructions().stream())
                    .anyMatch(inst -> inst instanceof LoweredInst.CallInst ci
                            && ci.target().equals(new Callee.Direct(calleeId)));
            assertTrue(stillCalls, "Callee containing " + unsafeIntrinsics.get(i).desc().name() + " MUST NOT be inlined!");
        }
    }

    // ---- P0-05: SelectorCanonicalizePass does not eliminate `as @s` inside `at @e` ----

    @Test
    void p0_05_selectorCanonicalizePreservesAsSelfInsideAtEntity() {
        McFunctionParser parser = new McFunctionParser();
        IrFunction fnAt = parser.parseFunction(
                ResourceId.of("p005", "at_then_as_self"),
                "execute at @e as @s run scoreboard players add #cnt s 1",
                Map.of("s", ObjectiveKind.DUMMY));
        IrFunction fnAs = parser.parseFunction(
                ResourceId.of("p005", "as_then_as_self"),
                "execute as @e as @s run scoreboard players add #cnt s 1",
                Map.of("s", ObjectiveKind.DUMMY));

        IrPack pack = IrPack.builder().dummyObjective("s").addFunction(fnAt).addFunction(fnAs).build();
        IrPack opt = new SelectorCanonicalizePass().run(pack);
        IrVerifier.assertValid(opt);

        // `at @e as @s` MUST keep the inner ForEachEntity(@s)
        IrOp.ForEachEntity outerAt = assertInstanceOf(IrOp.ForEachEntity.class,
                opt.function(fnAt.id()).body().ops().get(0));
        boolean hasInnerSelf = outerAt.body().ops().stream()
                .anyMatch(op -> op instanceof IrOp.ForEachEntity inner && inner.selector().isSelfOnly());
        assertTrue(hasInnerSelf, "execute at @e as @s MUST retain inner ForEachEntity(@s) when outer executor may be null");

        // Verify semantic parity with null outer executor: 0 increments!
        MockWorld w = new MockWorld();
        w.spawnEntity("minecraft:armor_stand", "A", 1, 64, 0);
        w.spawnEntity("minecraft:armor_stand", "B", 2, 64, 0);
        new VanillaReferenceInterpreter(opt).execute(fnAt.id(), w, null, 0, 64, 0, 0, 0,
                new VanillaReferenceInterpreter.ExecConfig(65536, 65536));
        assertEquals(0, w.getScore("#cnt", "s"), "With null executor, execute at @e as @s MUST match 0 entities");

        // `as @e as @s` STILL eliminates the redundant inner ForEachEntity(@s)
        IrOp.ForEachEntity outerAs = assertInstanceOf(IrOp.ForEachEntity.class,
                opt.function(fnAs.id()).body().ops().get(0));
        boolean asStillHasInnerSelf = outerAs.body().ops().stream()
                .anyMatch(op -> op instanceof IrOp.ForEachEntity inner && inner.selector().isSelfOnly());
        assertFalse(asStillHasInnerSelf, "execute as @e as @s SHOULD still eliminate redundant inner ForEachEntity(@s)");
    }

    // ---- P0-06: ForEachFusionPass / SelectorAliasAnalysis never fuses `as @e` + `at @e` ----

    @Test
    void p0_06_forEachFusionRejectsAsFollowedByAtAndStillFusesAsFollowedByAs() {
        McFunctionParser parser = new McFunctionParser();
        IrFunction asThenAt = parser.parseFunction(
                ResourceId.of("p006", "as_then_at"),
                """
                execute as @e[tag=foo] run scoreboard players add @s a 1
                execute at @e[tag=foo] run scoreboard players add @s b 1
                """,
                Map.of("a", ObjectiveKind.DUMMY, "b", ObjectiveKind.DUMMY));
        IrFunction asThenAs = parser.parseFunction(
                ResourceId.of("p006", "as_then_as"),
                """
                execute as @e[tag=foo] run scoreboard players add @s a 1
                execute as @e[tag=foo] run scoreboard players add @s b 1
                """,
                Map.of("a", ObjectiveKind.DUMMY, "b", ObjectiveKind.DUMMY));

        IrPack pack = IrPack.builder()
                .dummyObjective("a").dummyObjective("b")
                .addFunction(asThenAt).addFunction(asThenAs)
                .build();
        // Run full pipeline (Mem2RegAndDse prunes dead POS/ROT/DIM in `at @e`, exposing the bug!)
        IrPack opt = IrPassPipeline.allEnabled().run(pack);
        IrVerifier.assertValid(opt);

        long asThenAtLoops = opt.function(asThenAt.id()).body().ops().stream()
                .filter(op -> op instanceof IrOp.ForEachEntity).count();
        assertEquals(2, asThenAtLoops, "as @e followed by at @e reading outer @s MUST NOT fuse!");

        long asThenAsLoops = opt.function(asThenAs.id()).body().ops().stream()
                .filter(op -> op instanceof IrOp.ForEachEntity).count();
        assertEquals(1, asThenAsLoops, "as @e followed by as @e SHOULD still fuse into 1 loop!");

        // Differential execution check on `as @e` + `at @e`
        MockWorld wRaw = new MockWorld(), wOpt = new MockWorld();
        MockEntity pRaw = wRaw.spawnEntity("minecraft:player", "Player", 0, 64, 0);
        wRaw.spawnEntity("minecraft:armor_stand", "Stand", 5, 64, 0, "foo");
        MockEntity pOpt = wOpt.spawnEntity("minecraft:player", "Player", 0, 64, 0);
        wOpt.spawnEntity("minecraft:armor_stand", "Stand", 5, 64, 0, "foo");

        new VanillaReferenceInterpreter(pack).execute(asThenAt.id(), wRaw, pRaw, 0, 64, 0, 0, 0,
                new VanillaReferenceInterpreter.ExecConfig(65536, 65536));
        new VanillaReferenceInterpreter(opt).execute(asThenAt.id(), wOpt, pOpt, 0, 64, 0, 0, 0,
                new VanillaReferenceInterpreter.ExecConfig(65536, 65536));
        assertEquals(wRaw.getScore("Player", "b"), wOpt.getScore("Player", "b"));
        assertEquals(1, wOpt.getScore("Player", "b"), "Outer @s (Player) MUST receive b=1");
        assertEquals(0, wOpt.getScore("Stand", "b"), "Stand MUST NOT receive b=1");
    }

    // ---- P0-07..P0-09: Layer-2 CFG/SSA DSE & SCCP invalidation soundness ----

    @Test
    void p0_09_entityFieldDseRespectsFallibleWritesLocalRebindsAndObservableIo() {
        StateLoc.EntityField selfPosX = new StateLoc.EntityField(EntityRef.SELF, EntityFieldId.POS_X);
        StateLoc.Storage missingStorage = new StateLoc.Storage(ResourceId.of("ns", "data"), CompiledPath.parse("missing"));

        // 1. Fallible later write (`Load(Storage)` may be null) MUST NOT kill earlier write in CfgDsePass!
        IrFunction fnFallible = new IrFunction(ResourceId.of("p009", "fallible"), FunctionKind.PLAIN, List.of(),
                Region.of(
                        new IrOp.WriteState(selfPosX, Expr.Const.ofDouble(1.0), false, 1),
                        new IrOp.WriteState(selfPosX, new Expr.Load(missingStorage, ValueType.OBJECT), false, 2)
                ), ConstPool.EMPTY);
        IrPack pack1 = IrPack.builder().addFunction(fnFallible).build();
        LoweredFunction raw1 = new SemanticToCfgLowerer(false).lower(fnFallible, pack1);
        EffectAnalyzer ea1 = new EffectAnalyzer(pack1);
        CfgDsePass.DseResult dse1 = CfgDsePass.run(raw1, pack1, ea1, new ContextLivenessAnalysis(pack1, ea1));
        long l2Writes = dse1.function().blocks().stream()
                .flatMap(b -> b.instructions().stream())
                .filter(i -> i instanceof LoweredInst.WriteStateInst ws && ws.target().equals(selfPosX)).count();
        assertEquals(2, l2Writes, "CfgDsePass MUST NOT delete earlier EntityField write before fallible Storage load");

        // 2. Guaranteed overwrite (Vec3 -> Vec3) eliminates dead earlier write in CfgDsePass!
        StateLoc.EntityField selfPosXyz = new StateLoc.EntityField(EntityRef.SELF, EntityFieldId.POS_XYZ);
        IrFunction fnGuaranteed = new IrFunction(ResourceId.of("p009", "guaranteed"), FunctionKind.PLAIN, List.of(),
                Region.of(
                        new IrOp.WriteState(selfPosXyz, new Expr.Vec3(Expr.Const.ofDouble(1), Expr.Const.ofDouble(2), Expr.Const.ofDouble(3)), false, 1),
                        new IrOp.WriteState(selfPosXyz, new Expr.Vec3(Expr.Const.ofDouble(4), Expr.Const.ofDouble(5), Expr.Const.ofDouble(6)), false, 2)
                ), ConstPool.EMPTY);
        IrPack pack2 = IrPack.builder().addFunction(fnGuaranteed).build();
        LoweredFunction raw2 = new SemanticToCfgLowerer(false).lower(fnGuaranteed, pack2);
        EffectAnalyzer ea2 = new EffectAnalyzer(pack2);
        CfgDsePass.DseResult dse2 = CfgDsePass.run(raw2, pack2, ea2, new ContextLivenessAnalysis(pack2, ea2));
        long guWrites = dse2.function().blocks().stream()
                .flatMap(b -> b.instructions().stream())
                .filter(i -> i instanceof LoweredInst.WriteStateInst ws && ws.target().equals(selfPosXyz)).count();
        assertEquals(1, guWrites, "Guaranteed Vec3 overwrite SHOULD still eliminate dead earlier POS_XYZ write in CfgDsePass");

        // 3. EntityLocal(k) rebind invalidates overwritten EntityLocal(k) in CfgDsePass
        StateLoc.Local entLoc = new StateLoc.Local(3, ValueType.ENTITY);
        StateLoc.EntityField locPosX = new StateLoc.EntityField(new EntityRef.EntityLocal(3, false), EntityFieldId.POS_X);
        IrFunction fnRebind = new IrFunction(ResourceId.of("p009", "rebind"), FunctionKind.PLAIN, List.of(),
                Region.of(
                        new IrOp.WriteState(entLoc, new Expr.Query(OpRegistry.RESOLVE_ENTITY, List.of(Expr.Const.ofObj(EntityRef.SELF))), false, 1),
                        new IrOp.WriteState(locPosX, Expr.Const.ofDouble(1.0), false, 2),
                        new IrOp.WriteState(entLoc, new Expr.Query(OpRegistry.RESOLVE_ENTITY, List.of(Expr.Const.ofObj(new EntityRef.SingleSelector(SelectorPlan.parse("@e[limit=1]"))))), false, 3),
                        new IrOp.WriteState(locPosX, Expr.Const.ofDouble(2.0), false, 4)
                ), ConstPool.EMPTY);
        IrPack pack3 = IrPack.builder().addFunction(fnRebind).build();
        LoweredFunction raw3 = new SemanticToCfgLowerer(false).lower(fnRebind, pack3);
        EffectAnalyzer ea3 = new EffectAnalyzer(pack3);
        CfgDsePass.DseResult dse3 = CfgDsePass.run(raw3, pack3, ea3, new ContextLivenessAnalysis(pack3, ea3));
        long rebindWrites = dse3.function().blocks().stream()
                .flatMap(b -> b.instructions().stream())
                .filter(i -> i instanceof LoweredInst.WriteStateInst ws && ws.target().equals(locPosX)).count();
        assertEquals(2, rebindWrites, "Local rebind MUST invalidate EntityLocal(k) in CfgDsePass");

        // 4. VISUAL_AUDIO (observableIo) blocks dead EntityField write elimination in CfgDsePass
        IrFunction fnVisual = new IrFunction(ResourceId.of("p009", "visual"), FunctionKind.PLAIN, List.of(),
                Region.of(
                        new IrOp.WriteState(selfPosX, Expr.Const.ofDouble(1.0), false, 1),
                        new IrOp.Intrinsic(OpRegistry.PARTICLE, List.of(Expr.Const.ofString("particle flame ~ ~ ~")), -1, 2),
                        new IrOp.WriteState(selfPosX, Expr.Const.ofDouble(2.0), false, 3)
                ), ConstPool.EMPTY);
        IrPack pack4 = IrPack.builder().addFunction(fnVisual).build();
        LoweredFunction raw4 = new SemanticToCfgLowerer(false).lower(fnVisual, pack4);
        EffectAnalyzer ea4 = new EffectAnalyzer(pack4);
        CfgDsePass.DseResult dse4 = CfgDsePass.run(raw4, pack4, ea4, new ContextLivenessAnalysis(pack4, ea4));
        long visWrites = dse4.function().blocks().stream()
                .flatMap(b -> b.instructions().stream())
                .filter(i -> i instanceof LoweredInst.WriteStateInst ws && ws.target().equals(selfPosX)).count();
        assertEquals(2, visWrites, "VISUAL_AUDIO (observableIo) MUST block EntityField DSE in CfgDsePass");
    }

    // ---- P0-10: OpRegistry.PRED_ENTITY_NBT declares readAllTags = true ----

    @Test
    void p0_10_predEntityNbtConflictsWithEntityTagWrite() {
        EffectSummary predEff = OpRegistry.PRED_ENTITY_NBT.computeEffect(
                List.of(Expr.Const.ofObj(new PredicateSpecs.EntityNbtSpec("{Tags:[\"boss\"]}"))), null);
        assertTrue(predEff.entities().readAllTags(), "PRED_ENTITY_NBT MUST declare readAllTags=true");
        EffectSummary tagWrite = new StateLoc.EntityTag(EntityRef.SELF, "boss").writeEffect();
        assertTrue(predEff.conflictsWith(tagWrite), "PRED_ENTITY_NBT MUST conflict with tag add/remove");
        assertTrue(tagWrite.conflictsWith(predEff), "tag add/remove MUST conflict with PRED_ENTITY_NBT");
    }

    // ---- P0-11: CfgGvnCsePass SSA-versions EntityLocal inside Expr.Const query args ----

    @Test
    void p0_11_cfgGvnVersionsEntityLocalInsideExprConstQueryArgs() {
        StateLoc.Local entLoc = new StateLoc.Local(1, ValueType.ENTITY);
        EntityRef.EntityLocal entRef = new EntityRef.EntityLocal(1, false);
        Expr query = new Expr.Query(OpRegistry.ENTITY_DATA_COUNT,
                List.of(Expr.Const.ofObj(entRef), Expr.Const.ofObj(CompiledPath.parse("CustomName"))));
        StateLoc.Score outA = new StateLoc.Score(ScoreSlot.dummyNamed("#a", "s"));
        StateLoc.Score outB = new StateLoc.Score(ScoreSlot.dummyNamed("#b", "s"));

        IrFunction fn = new IrFunction(ResourceId.of("p011", "gvn_const_entity_local"), FunctionKind.PLAIN, List.of(),
                Region.of(
                        new IrOp.WriteState(entLoc, new Expr.Load(StateLoc.CTX_EXECUTOR, ValueType.ENTITY), false, 1),
                        new IrOp.WriteState(outA, query, false, 2),
                        // Rebind entLoc to a different entity (via ResolveEntity query)
                        new IrOp.WriteState(entLoc, new Expr.Query(OpRegistry.RESOLVE_ENTITY,
                                List.of(Expr.Const.ofObj(new EntityRef.SingleSelector(SelectorPlan.parse("@e[tag=other,limit=1]"))))), false, 3),
                        // Identical Expr AST `ENTITY_DATA_COUNT(Const(EntityLocal(1)), ...)`, DIFFERENT SSA version of Local(1)!
                        new IrOp.WriteState(outB, query, false, 4)
                ), ConstPool.EMPTY);

        IrPack pack = IrPack.builder().dummyObjective("s").addFunction(fn).build();
        LoweredFunction raw = new SemanticToCfgLowerer(false).lower(fn, pack);
        EffectAnalyzer ea = new EffectAnalyzer(pack);
        CfgGraph cfg = CfgGraph.build(raw);
        DominatorTree dom = DominatorTree.compute(cfg);
        LocalSsaForm ssa = LocalSsaForm.build(raw, cfg, dom);
        CfgGvnCsePass.GvnResult res = CfgGvnCsePass.run(raw, pack, ea, cfg, dom, ssa);
        IrVerifier.assertValid(res.function());

        long queryCount = res.function().blocks().stream()
                .flatMap(b -> b.instructions().stream())
                .filter(i -> i instanceof LoweredInst.WriteStateInst ws
                        && ws.value() instanceof Expr.Query q
                        && q.desc().equals(OpRegistry.ENTITY_DATA_COUNT))
                .count();
        assertEquals(2, queryCount, "Rebinding Local(1) MUST prevent GVN/CSE from reusing stale ENTITY_DATA_COUNT(EntityLocal(1))");
    }

    // ---- P0-12: SemanticToCfgLowerer & Mem2RegAndDsePass StoreCommit / Return lowering ----

    @Test
    void p0_12_dynamicObjectiveDisablesPromotionAndStoreCommitFlushesPromotedAliases() {
        // 1. Dynamic objective in CaptureResult sink disables promotion of #a:s
        ScoreSlot staticSlot = ScoreSlot.dummyNamed("#a", "s");
        ScoreSlot dynSlot = new ScoreSlot(new ScoreHolder.Named("#a"), "$(dyn_obj)", false, "dyn_obj");
        IrFunction fnDyn = new IrFunction(ResourceId.of("p012", "dyn_obj_store"), FunctionKind.STRUCTURED_MACRO,
                List.of(new MacroParamSchema("dyn_obj", MacroParamSchema.MacroParamType.STRING)),
                Region.of(
                        new IrOp.WriteState(new StateLoc.Score(staticSlot), Expr.Const.ofInt(1), false, 1),
                        new IrOp.WriteState(new StateLoc.Score(staticSlot),
                                Expr.add(new Expr.Load(new StateLoc.Score(staticSlot), ValueType.INT), Expr.Const.ofInt(1), ValueType.INT), false, 2),
                        new IrOp.WriteState(new StateLoc.Score(staticSlot),
                                Expr.add(new Expr.Load(new StateLoc.Score(staticSlot), ValueType.INT), Expr.Const.ofInt(1), ValueType.INT), false, 3),
                        new IrOp.CaptureResult(StoreMode.RESULT, new StateLoc.Score(dynSlot), NumericType.INT, 1.0,
                                Region.of(new IrOp.Return(Expr.Const.ofInt(99), false, false, 4)), 4)
                ), ConstPool.EMPTY);
        IrPack dynPack = IrPack.builder().dummyObjective("s").addFunction(fnDyn).build();
        assertTrue(com.mcfjit.ir.lower.PromotedSlotAnalyzer.analyzePromotableSlots(fnDyn, dynPack).isEmpty(),
                "Dynamic objective store sink MUST disable score slot promotion");

        // 2. Non-promoted StoreCommit reading promoted objective via selector MUST flush promoted slot before StoreCommit
        EntityRef selEntity = new EntityRef.SingleSelector(SelectorPlan.parse("@e[scores={s=5},limit=1]"));
        IrFunction fnFlush = new IrFunction(ResourceId.of("p012", "store_flush"), FunctionKind.PLAIN, List.of(),
                Region.of(
                        new IrOp.WriteState(new StateLoc.Score(staticSlot), Expr.Const.ofInt(1), false, 1),
                        new IrOp.WriteState(new StateLoc.Score(staticSlot),
                                Expr.add(new Expr.Load(new StateLoc.Score(staticSlot), ValueType.INT), Expr.Const.ofInt(2), ValueType.INT), false, 2),
                        new IrOp.WriteState(new StateLoc.Score(staticSlot),
                                Expr.add(new Expr.Load(new StateLoc.Score(staticSlot), ValueType.INT), Expr.Const.ofInt(2), ValueType.INT), false, 3),
                        new IrOp.CaptureResult(StoreMode.RESULT,
                                new StateLoc.EntityField(selEntity, EntityFieldId.POS_X), NumericType.DOUBLE, 1.0,
                                Region.of(new IrOp.WriteState(new StateLoc.Score(staticSlot), Expr.Const.ofInt(5), false, 4)), 4)
                ), ConstPool.EMPTY);
        IrPack flushPack = IrPack.builder().dummyObjective("s").addFunction(fnFlush).build();
        LoweredFunction lf = new SemanticToCfgLowerer(true).lower(fnFlush, flushPack);
        IrVerifier.assertValid(lf);
        assertFalse(lf.promotedSlots().isEmpty(), "#a:s should be promoted");
        boolean flushBeforeStoreCommit = false;
        for (BasicBlock b : lf.blocks()) {
            List<LoweredInst> insts = b.instructions();
            for (int i = 1; i < insts.size(); i++) {
                if (insts.get(i) instanceof LoweredInst.StoreCommit && insts.get(i - 1) instanceof LoweredInst.SlotFlush) {
                    flushBeforeStoreCommit = true;
                }
            }
        }
        assertTrue(flushBeforeStoreCommit, "Promoted slot aliased by non-promoted StoreCommit MUST be flushed before StoreCommit");
    }
}
