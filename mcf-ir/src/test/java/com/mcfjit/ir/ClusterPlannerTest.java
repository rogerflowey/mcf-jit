package com.mcfjit.ir;

import com.mcfjit.ir.analysis.ContextLivenessAnalysis;
import com.mcfjit.ir.analysis.EffectAnalyzer;
import com.mcfjit.ir.analysis.EffectSummary;
import com.mcfjit.ir.lower.BasicBlock;
import com.mcfjit.ir.lower.LoweredFunction;
import com.mcfjit.ir.lower.LoweredInst;
import com.mcfjit.ir.lower.SemanticToCfgLowerer;
import com.mcfjit.ir.model.*;
import com.mcfjit.ir.parser.McFunctionParser;
import com.mcfjit.ir.pass.ClusterPlanner;
import com.mcfjit.ir.verify.IrVerifier;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit tests for {@link ClusterPlanner} guardrails, profile-guided BFS priority,
 * opaque/macro exclusions, and non-barrier {@code VANILLA_ACTION_CMD} return/inlining precision.
 */
class ClusterPlannerTest {

    private static String bigPlainBody(String prefix, int lines) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < lines; i++) {
            sb.append("scoreboard players add #").append(prefix).append('_').append(i % 16).append(" s 1\n");
        }
        return sb.toString();
    }

    @Test
    void bfsPrioritizesDirectAndHotCalleesAndEnforcesMaxClusterFns() {
        // Make each callee > 60 ops so Layer-2 CFG inlining does not swallow them when disabled/budgeted,
        // and disable CFG inlining here to inspect exact call graph clustering.
        McFunctionParser.PackSourceBuilder b = new McFunctionParser.PackSourceBuilder().dummyObjective("s");
        b.function("cp:root", """
                function cp:cold_direct
                function cp:hot_direct
                """);
        b.function("cp:cold_direct", "function cp:cold_grand\n" + bigPlainBody("cd", 10));
        b.function("cp:hot_direct", "function cp:cold_hot_child\nfunction cp:hot_grand\n" + bigPlainBody("hd", 10));
        b.function("cp:cold_grand", bigPlainBody("cg", 10));
        b.function("cp:cold_hot_child", bigPlainBody("chc", 10));
        b.function("cp:hot_grand", bigPlainBody("hg", 10));

        IrPack pack = b.build();
        EffectAnalyzer ea = new EffectAnalyzer(pack);
        ContextLivenessAnalysis cla = new ContextLivenessAnalysis(pack, ea);
        SemanticToCfgLowerer lowerer = new SemanticToCfgLowerer(true, true, true, false, false, false);

        Map<ResourceId, Long> counts = Map.of(
                ResourceId.parse("cp:hot_direct"), 500L,
                ResourceId.parse("cp:hot_grand"), 250L
        );
        ClusterPlanner.MemberEligibility elig = new ClusterPlanner.MemberEligibility() {
            @Override public boolean isEligible(ResourceId fnId) { return true; }
            @Override public long invocationCount(ResourceId fnId) { return counts.getOrDefault(fnId, 0L); }
        };

        // Cap at 4 members: profile-weighted Best-First picks [root, hot_direct (500), hot_grand (250), cold_direct (0)]!
        ClusterPlanner planner = new ClusterPlanner(4, ClusterPlanner.DEFAULT_MAX_CLUSTER_CONST_POOL_EST, 600);
        ClusterPlanner.ClusterPlan plan = planner.plan(ResourceId.parse("cp:root"), pack, lowerer, ea, cla, elig);
        assertNotNull(plan);
        assertEquals(4, plan.size());
        assertEquals(ResourceId.parse("cp:root"), plan.members().get(0));
        assertEquals(ResourceId.parse("cp:hot_direct"), plan.members().get(1),
                "Hot direct child (500 calls) must be prioritized first");
        assertEquals(ResourceId.parse("cp:hot_grand"), plan.members().get(2),
                "Hot depth-2 grandchild (250 calls) must beat cold depth-1 sibling (0 calls)!");
        assertEquals(ResourceId.parse("cp:cold_direct"), plan.members().get(3),
                "Among equal-heat (0-call) candidates, smaller depth must win");
        assertTrue(plan.intraClusterCallEdges() >= 3);
    }

    @Test
    void skipsBlacklistedMacrosOpaqueBarrierAndOversizedWhileKeepingSafePlainCallees() {
        ResourceId rootId = ResourceId.parse("cp2:root");
        ResourceId safeId = ResourceId.parse("cp2:safe");
        ResourceId safeVanillaId = ResourceId.parse("cp2:safe_vanilla");
        ResourceId opaqueVanillaId = ResourceId.parse("cp2:opaque_vanilla");
        ResourceId opaqueActionId = ResourceId.parse("cp2:opaque_action");
        ResourceId blacklistedId = ResourceId.parse("cp2:blacklisted");
        ResourceId structMacroId = ResourceId.parse("cp2:struct_macro");
        ResourceId dynMacroId = ResourceId.parse("cp2:dyn_macro");
        ResourceId hugeId = ResourceId.parse("cp2:huge");

        IrFunction safeFn = new IrFunction(safeId, FunctionKind.PLAIN, List.of(),
                Region.of(new IrOp.WriteState(new StateLoc.Score(ScoreSlot.dummyNamed("#x", "s")), Expr.ONE_INT, true, 1)),
                ConstPool.EMPTY);

        // Non-barrier VANILLA_ACTION_CMD (e.g., /attribute, /particle, /playsound, /bossbar, /tag)
        EffectSummary nonBarrierAudio = EffectSummary.AUDIO_VISUAL_ONLY;
        IrFunction safeVanillaFn = new IrFunction(safeVanillaId, FunctionKind.PLAIN, List.of(),
                Region.of(new IrOp.Intrinsic(OpRegistry.VANILLA_ACTION_CMD,
                        List.of(Expr.Const.ofObj("playsound_payload"), Expr.FALSE, Expr.Const.ofObj(nonBarrierAudio)),
                        -1, 1)),
                ConstPool.EMPTY);

        // Barrier VANILLA_ACTION_CMD (e.g., /advancement grant or modded command)
        IrFunction opaqueVanillaFn = new IrFunction(opaqueVanillaId, FunctionKind.PLAIN, List.of(),
                Region.of(new IrOp.Intrinsic(OpRegistry.VANILLA_ACTION_CMD,
                        List.of(Expr.Const.ofObj("advancement_grant"), Expr.TRUE, Expr.Const.ofObj(EffectSummary.OPAQUE_BARRIER)),
                        -1, 1)),
                ConstPool.EMPTY);

        IrFunction opaqueActionFn = new IrFunction(opaqueActionId, FunctionKind.PLAIN, List.of(),
                Region.of(new IrOp.Intrinsic(OpRegistry.OPAQUE_ACTION, List.of(Expr.Const.ofString("unknown_mod")), -1, 1)),
                ConstPool.EMPTY);

        IrFunction blacklistedFn = new IrFunction(blacklistedId, FunctionKind.PLAIN, List.of(),
                Region.of(new IrOp.WriteState(new StateLoc.Score(ScoreSlot.dummyNamed("#b", "s")), Expr.ONE_INT, true, 1)),
                ConstPool.EMPTY);

        IrFunction structMacroFn = new IrFunction(structMacroId, FunctionKind.STRUCTURED_MACRO,
                List.of(new MacroParamSchema("k", MacroParamSchema.MacroParamType.INT)),
                Region.of(new IrOp.WriteState(new StateLoc.Score(ScoreSlot.dummyNamed("#m", "s")),
                        new Expr.MacroArg("k", ValueType.INT), true, 1)),
                ConstPool.EMPTY);

        IrFunction dynMacroFn = new IrFunction(dynMacroId, FunctionKind.DYNAMIC_MACRO,
                List.of(new MacroParamSchema("k", MacroParamSchema.MacroParamType.ANY)),
                Region.EMPTY, ConstPool.EMPTY, "dyn.mcfunction", List.of("$say $(k)"));

        IrPack hugePack = new McFunctionParser.PackSourceBuilder()
                .dummyObjective("s")
                .function("cp2:huge", bigPlainBody("h", 80))
                .build();
        IrFunction hugeFn = hugePack.function(hugeId);

        IrFunction rootFn = new IrFunction(rootId, FunctionKind.PLAIN, List.of(),
                Region.of(
                        new IrOp.Call(new Callee.Direct(safeId), List.of(), 0, 1),
                        new IrOp.Call(new Callee.Direct(safeVanillaId), List.of(), 1, 2),
                        new IrOp.Call(new Callee.Direct(opaqueVanillaId), List.of(), 2, 3),
                        new IrOp.Call(new Callee.Direct(opaqueActionId), List.of(), 3, 4),
                        new IrOp.Call(new Callee.Direct(blacklistedId), List.of(), 4, 5),
                        new IrOp.Call(new Callee.ParamMacro(structMacroId, List.of("k"), null, null, null, null),
                                List.of(Expr.ONE_INT), 5, 6),
                        new IrOp.Call(new Callee.DynamicMacro(dynMacroId, List.of("k"), null, null, null, null),
                                List.of(Expr.Const.ofString("hi")), 6, 7),
                        new IrOp.Call(new Callee.Direct(hugeId), List.of(), 7, 8)
                ),
                ConstPool.EMPTY);

        IrPack pack = IrPack.builder()
                .dummyObjective("s")
                .addFunction(rootFn)
                .addFunction(safeFn)
                .addFunction(safeVanillaFn)
                .addFunction(opaqueVanillaFn)
                .addFunction(opaqueActionFn)
                .addFunction(blacklistedFn)
                .addFunction(structMacroFn)
                .addFunction(dynMacroFn)
                .addFunction(hugeFn)
                .build();

        EffectAnalyzer ea = new EffectAnalyzer(pack);
        ContextLivenessAnalysis cla = new ContextLivenessAnalysis(pack, ea);
        SemanticToCfgLowerer lowerer = new SemanticToCfgLowerer(true, true, true, false, false, false);

        // Also verify refined EffectAnalyzer.calleeMaySetReturn:
        assertFalse(ea.calleeMaySetReturn(safeVanillaId),
                "Non-barrier VANILLA_ACTION_CMD (e.g. playsound/particle/attribute) must report calleeMaySetReturn=false");
        assertTrue(ea.calleeMaySetReturn(opaqueVanillaId),
                "Opaque-barrier VANILLA_ACTION_CMD must fail closed with calleeMaySetReturn=true");

        Set<ResourceId> blocked = Set.of(blacklistedId);
        ClusterPlanner planner = new ClusterPlanner(32, 1600, 50); // maxMemberOps=50 skips hugeFn (80 ops)
        ClusterPlanner.ClusterPlan plan = planner.plan(rootId, pack, lowerer, ea, cla,
                new ClusterPlanner.MemberEligibility() {
                    @Override public boolean isEligible(ResourceId fnId) { return !blocked.contains(fnId); }
                    @Override public long invocationCount(ResourceId fnId) { return 10L; }
                });

        assertNotNull(plan);
        assertEquals(List.of(rootId, safeId, safeVanillaId), plan.members(),
                "Only root + safe plain + non-barrier vanilla leaf should enter cluster; opaque/macro/blacklisted/huge stay external!");
        assertEquals(2, plan.intraClusterCallEdges());
    }

    @Test
    void enforcesConstPoolEstimateBudgetStrictlyBelow2048() {
        McFunctionParser.PackSourceBuilder b = new McFunctionParser.PackSourceBuilder().dummyObjective("s");
        StringBuilder rootSrc = new StringBuilder();
        for (int f = 0; f < 10; f++) {
            rootSrc.append("function cpb:f").append(f).append('\n');
            StringBuilder body = new StringBuilder();
            for (int k = 0; k < 25; k++) {
                body.append("scoreboard players set #h_").append(f).append('_').append(k).append(" s ").append(k).append('\n');
            }
            b.function("cpb:f" + f, body.toString());
        }
        b.function("cpb:root", rootSrc.toString());
        IrPack pack = b.build();

        EffectAnalyzer ea = new EffectAnalyzer(pack);
        ContextLivenessAnalysis cla = new ContextLivenessAnalysis(pack, ea);
        SemanticToCfgLowerer lowerer = new SemanticToCfgLowerer(true, true, true, false, false, false);

        // Tight ConstPool budget = 100 -> must stop adding members cleanly before exceeding 100!
        ClusterPlanner planner = new ClusterPlanner(32, 100, 600);
        ClusterPlanner.ClusterPlan plan = planner.plan(
                ResourceId.parse("cpb:root"), pack, lowerer, ea, cla, ClusterPlanner.MemberEligibility.ALLOW_ALL);

        assertNotNull(plan);
        assertTrue(plan.size() >= 2 && plan.size() < 11, "ConstPool guardrail must stop adding members cleanly");
        assertTrue(plan.estimatedConstPoolSize() <= 100, "Estimated ConstPool must stay <= budget");
    }

    @Test
    void layer2InliningOfNonBarrierVanillaLeafOmitsRedundantBranchIfCalleeReturned() {
        ResourceId leafId = ResourceId.parse("vnb:leaf");
        ResourceId callerId = ResourceId.parse("vnb:caller");

        IrFunction leaf = new IrFunction(leafId, FunctionKind.PLAIN, List.of(),
                Region.of(
                        new IrOp.Intrinsic(OpRegistry.VANILLA_ACTION_CMD,
                                List.of(Expr.Const.ofObj("attr_payload"), Expr.FALSE,
                                        Expr.Const.ofObj(EffectSummary.AUDIO_VISUAL_ONLY)),
                                -1, 1),
                        new IrOp.WriteState(new StateLoc.Score(ScoreSlot.dummyNamed("#x", "s")), Expr.ONE_INT, true, 2)
                ),
                ConstPool.EMPTY);
        IrFunction caller = new IrFunction(callerId, FunctionKind.PLAIN, List.of(),
                Region.of(new IrOp.Call(new Callee.Direct(leafId), List.of(), 0, 1)),
                ConstPool.EMPTY);
        IrPack pack = IrPack.builder().dummyObjective("s").addFunction(leaf).addFunction(caller).build();

        SemanticToCfgLowerer lowerer = new SemanticToCfgLowerer(true, true, true, false, false, true);
        LoweredFunction lf = lowerer.lower(caller, pack);
        IrVerifier.assertValid(lf);

        long calls = lf.blocks().stream().flatMap(bb -> bb.instructions().stream())
                .filter(i -> i instanceof LoweredInst.CallInst).count();
        long retBranches = lf.blocks().stream().flatMap(bb -> bb.instructions().stream())
                .filter(i -> i instanceof LoweredInst.BranchIfCalleeReturned).count();
        assertEquals(0L, calls, "Non-barrier VANILLA_ACTION_CMD callee must inline cleanly");
        assertEquals(0L, retBranches, "Non-returning VANILLA_ACTION_CMD must not split CFG with BranchIfCalleeReturned");
    }

    @Test
    void missingParamMacroCalleeDemotesFailClosedToDynamicMacro() {
        ResourceId missingMacro = ResourceId.parse("fm:missing_macro");
        ResourceId callerId = ResourceId.parse("fm:caller");
        IrFunction caller = new IrFunction(callerId, FunctionKind.PLAIN, List.of(),
                Region.of(
                        new IrOp.Call(
                                new Callee.ParamMacro(missingMacro, List.of(), null, null,
                                        new EntityRef.Self(), CompiledPath.parse("data")),
                                List.of(), 0, 1),
                        new IrOp.Call(
                                new Callee.ParamMacro(missingMacro, List.of("a", "b"), null, null, null, null),
                                List.of(Expr.Const.ofInt(1), Expr.Const.ofInt(2)), 1, 2)
                ),
                ConstPool.EMPTY);
        // Deliberately omit missingMacro from pack (simulates closure truncation or oversized >500 callee)
        IrPack truncatedPack = IrPack.builder().addFunction(caller).build();

        SemanticToCfgLowerer lowerer = new SemanticToCfgLowerer(true, true, true, false, false, false);
        LoweredFunction lf = lowerer.lower(caller, truncatedPack);
        IrVerifier.assertValid(lf);

        List<LoweredInst.CallInst> calls = lf.blocks().stream()
                .flatMap(bb -> bb.instructions().stream())
                .filter(i -> i instanceof LoweredInst.CallInst)
                .map(i -> (LoweredInst.CallInst) i)
                .toList();
        assertEquals(2, calls.size());
        for (LoweredInst.CallInst ci : calls) {
            assertInstanceOf(Callee.DynamicMacro.class, ci.target(),
                    "Missing ParamMacro callee must fail closed to Callee.DynamicMacro instead of guessing targetParamNames!");
            assertNull(ci.prepackedStaticMacroArgs(),
                    "Demoted DynamicMacro call must not prepack static args with unverified parameter order");
        }
        long matCount = lf.blocks().stream()
                .flatMap(bb -> bb.instructions().stream())
                .filter(i -> i instanceof LoweredInst.CtxMaterialize)
                .count();
        assertTrue(matCount >= 2, "Demoted DynamicMacro calls must materialize execution context");
    }

    @Test
    void wideDepthOneFanoutPrunesColdBranchesAndPullsHotDepthTwoAndThreeHubs() {
        assertEquals(96, ClusterPlanner.DEFAULT_MAX_CLUSTER_FNS);
        assertEquals(4800, ClusterPlanner.DEFAULT_MAX_CLUSTER_TOTAL_OPS);
        assertTrue(ClusterPlanner.DEFAULT_MAX_CLUSTER_CONST_POOL_EST < 2048);

        McFunctionParser.PackSourceBuilder b = new McFunctionParser.PackSourceBuilder().dummyObjective("s");
        StringBuilder rootSrc = new StringBuilder();
        Map<ResourceId, Long> counts = new java.util.HashMap<>();
        counts.put(ResourceId.parse("wide:root"), 20L);

        // 35 cold depth-1 branches (0 invocations) that would have starved the old depth-1 FIFO 32-fn cap!
        for (int i = 0; i < 35; i++) {
            String name = "wide:cold_" + i;
            rootSrc.append("function ").append(name).append('\n');
            b.function(name, bigPlainBody("c" + i, 4));
        }
        // 5 hot depth-1 hubs -> each calls a hot depth-2 hub -> which calls a hot depth-3 leaf + a cold depth-3 branch
        for (int h = 0; h < 5; h++) {
            String d1 = "wide:hub_d1_" + h;
            String d2 = "wide:hub_d2_" + h;
            String d3Hot = "wide:leaf_d3_hot_" + h;
            String d3Cold = "wide:leaf_d3_cold_" + h;
            rootSrc.append("function ").append(d1).append('\n');
            b.function(d1, "function " + d2 + "\n" + bigPlainBody("d1_" + h, 4));
            b.function(d2, "function " + d3Hot + "\nfunction " + d3Cold + "\n" + bigPlainBody("d2_" + h, 4));
            b.function(d3Hot, bigPlainBody("d3h_" + h, 4));
            b.function(d3Cold, bigPlainBody("d3c_" + h, 4));
            counts.put(ResourceId.parse(d1), 20L);
            counts.put(ResourceId.parse(d2), 20L);
            counts.put(ResourceId.parse(d3Hot), 20L);
        }
        b.function("wide:root", rootSrc.toString());

        IrPack pack = b.build();
        EffectAnalyzer ea = new EffectAnalyzer(pack);
        ContextLivenessAnalysis cla = new ContextLivenessAnalysis(pack, ea);
        SemanticToCfgLowerer lowerer = new SemanticToCfgLowerer(true, true, true, false, false, false);

        ClusterPlanner.MemberEligibility elig = new ClusterPlanner.MemberEligibility() {
            @Override public boolean isEligible(ResourceId fnId) { return true; }
            @Override public long invocationCount(ResourceId fnId) { return counts.getOrDefault(fnId, 0L); }
        };

        ClusterPlanner.ClusterPlan plan = new ClusterPlanner()
                .plan(ResourceId.parse("wide:root"), pack, lowerer, ea, cla, elig);
        assertNotNull(plan);
        // Exactly root + 5*3 = 16 hot members; ZERO cold depth-1 or cold depth-3 functions!
        assertEquals(16, plan.size(),
                "Cold-branch pruning when rootInvocations >= 16 must skip all 35 cold depth-1 and 5 cold depth-3 branches");
        for (int h = 0; h < 5; h++) {
            assertTrue(plan.memberIndexById().containsKey(ResourceId.parse("wide:hub_d1_" + h)));
            assertTrue(plan.memberIndexById().containsKey(ResourceId.parse("wide:hub_d2_" + h)));
            assertTrue(plan.memberIndexById().containsKey(ResourceId.parse("wide:leaf_d3_hot_" + h)));
            assertFalse(plan.memberIndexById().containsKey(ResourceId.parse("wide:leaf_d3_cold_" + h)));
        }
        for (int i = 0; i < 35; i++) {
            assertFalse(plan.memberIndexById().containsKey(ResourceId.parse("wide:cold_" + i)));
        }
    }

    @Test
    void enforcesMaxClusterTotalOpsBudgetAndStillPacksSmallerHotMembers() {
        McFunctionParser.PackSourceBuilder b = new McFunctionParser.PackSourceBuilder().dummyObjective("s");
        b.function("ops:root", """
                function ops:big_a
                function ops:big_b
                function ops:small_c
                """);
        b.function("ops:big_a", bigPlainBody("ba", 40));
        b.function("ops:big_b", bigPlainBody("bb", 40));
        b.function("ops:small_c", bigPlainBody("sc", 6));

        IrPack pack = b.build();
        EffectAnalyzer ea = new EffectAnalyzer(pack);
        ContextLivenessAnalysis cla = new ContextLivenessAnalysis(pack, ea);
        SemanticToCfgLowerer lowerer = new SemanticToCfgLowerer(true, true, true, false, false, false);

        Map<ResourceId, Long> counts = Map.of(
                ResourceId.parse("ops:root"), 20L,
                ResourceId.parse("ops:big_a"), 100L,
                ResourceId.parse("ops:big_b"), 80L,
                ResourceId.parse("ops:small_c"), 50L
        );
        ClusterPlanner.MemberEligibility elig = new ClusterPlanner.MemberEligibility() {
            @Override public boolean isEligible(ResourceId fnId) { return true; }
            @Override public long invocationCount(ResourceId fnId) { return counts.getOrDefault(fnId, 0L); }
        };

        // root (3 ops) + big_a (40 ops) = 43 ops; big_b (40 ops) would exceed totalOps=60,
        // so big_b is skipped while small_c (6 ops -> 49 <= 60) still packs cleanly!
        ClusterPlanner planner = new ClusterPlanner(96, 1600, 600, 60, 16L);
        ClusterPlanner.ClusterPlan plan = planner.plan(ResourceId.parse("ops:root"), pack, lowerer, ea, cla, elig);
        assertNotNull(plan);
        assertEquals(List.of(
                ResourceId.parse("ops:root"),
                ResourceId.parse("ops:big_a"),
                ResourceId.parse("ops:small_c")),
                plan.members(),
                "Total ops guardrail must skip big_b while still packing smaller hot member small_c");
    }
}
