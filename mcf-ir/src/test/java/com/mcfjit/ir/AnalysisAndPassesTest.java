package com.mcfjit.ir;

import com.mcfjit.ir.analysis.*;
import com.mcfjit.ir.lower.LoweredFunction;
import com.mcfjit.ir.lower.LoweredInst;
import com.mcfjit.ir.lower.SemanticToCfgLowerer;
import com.mcfjit.ir.model.*;
import com.mcfjit.ir.parser.McFunctionParser;
import com.mcfjit.ir.pass.*;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class AnalysisAndPassesTest {

    @Test
    void effectLatticeSeparatesDomainsAndDetectsConflicts() {
        ScoreSlot dummyA = ScoreSlot.dummyNamed("#a", "tmp");
        ScoreSlot dummyB = ScoreSlot.dummyNamed("#b", "tmp");
        ScoreSlot critHp = ScoreSlot.criterionNamed("#a", "health");

        ScoreEffect writeA = ScoreEffect.writeSlot(dummyA);
        ScoreEffect readB = ScoreEffect.readSlot(dummyB);
        ScoreEffect readA = ScoreEffect.readSlot(dummyA);
        ScoreEffect writeCrit = ScoreEffect.writeSlot(critHp);

        assertFalse(writeA.conflictsWith(readB));
        assertTrue(writeA.conflictsWith(readA));
        assertFalse(writeA.conflictsWith(writeCrit));

        StorageEffect stW = StorageEffect.write(ResourceId.parse("demo:s"), CompiledPath.parse("foo.bar"));
        StorageEffect stRDisjoint = StorageEffect.read(ResourceId.parse("demo:s"), CompiledPath.parse("baz.qux"));
        StorageEffect stRSame = StorageEffect.read(ResourceId.parse("demo:s"), CompiledPath.parse("foo.sub"));
        assertFalse(stW.conflictsWith(stRDisjoint));
        assertTrue(stW.conflictsWith(stRSame));
    }

    @Test
    void tagDevirtualizeAndGenericDsePruneDeadCtxAndSnapshotAnalysisWorks() {
        IrPack pack = new McFunctionParser.PackSourceBuilder()
                .function("demo:target", "scoreboard players add #c obj 1")
                .function("demo:caller", """
                        execute rotated 45 0 positioned ~0 ~0 ~0 run function #demo:single
                        execute as @e[type=item_display,tag=bone] at @s if block ~ ~-1 ~ minecraft:air run data modify entity @s NoGravity set value 1b
                        execute as @e[type=item_display,tag=other_bone] at @s run data modify entity @s Invulnerable set value 1b
                        """)
                .functionTag("demo:single", "demo:target")
                .build();

        // Without inlining: #demo:single devirtualized to Call(Direct) AND dead `rotated 45 0 positioned ~0 ~0 ~0` eliminated!
        IrPack optNoInline = new IrPassPipeline(IrPassPipeline.Options.allEnabled().withFunctionInline(false)).run(pack);
        IrFunction callerNoInline = optNoInline.function(ResourceId.parse("demo:caller"));
        IrOp.Call firstCall = assertInstanceOf(IrOp.Call.class, callerNoInline.body().ops().get(0));
        Callee.Direct direct = assertInstanceOf(Callee.Direct.class, firstCall.target());
        assertEquals(ResourceId.parse("demo:target"), direct.target());

        // With allEnabled() (including FunctionInlinePass): #demo:single devirtualizes AND inlines demo:target directly!
        IrPack opt = IrPassPipeline.allEnabled().run(pack);
        EffectAnalyzer effects = new EffectAnalyzer(opt);
        SelectorAliasAnalysis.SnapshotAnalysis snapshots = SelectorAliasAnalysis.analyzeSnapshots(opt, effects);
        IrFunction caller = opt.function(ResourceId.parse("demo:caller"));
        IrOp.WriteState inlinedScore = assertInstanceOf(IrOp.WriteState.class, caller.body().ops().get(0));
        assertInstanceOf(StateLoc.Score.class, inlinedScore.target());

        // Line 2: body reads POS (`~ ~-1 ~`), so WriteState(Ctx.X/Y/Z) stays live while dead YAW/PITCH are pruned!
        IrOp.ForEachEntity liveAtFork = assertInstanceOf(IrOp.ForEachEntity.class, caller.body().ops().get(1));
        boolean writesPos = liveAtFork.body().ops().stream()
                .anyMatch(op -> op instanceof IrOp.WriteState ws && ws.target().equals(StateLoc.CTX_X));
        boolean writesYaw = liveAtFork.body().ops().stream()
                .anyMatch(op -> op instanceof IrOp.WriteState ws && ws.target().equals(StateLoc.CTX_YAW));
        assertTrue(writesPos, "Live POS writes from `at @s` must remain when body reads `~ ~-1 ~`");
        assertFalse(writesYaw, "Fine-grained 5D DSE must prune dead YAW/PITCH even when POS is live!");
        assertFalse(snapshots.requiresSnapshot(liveAtFork), "External SnapshotAnalysis: NoGravity write does not mutate tag=bone");

        // Line 3: body does NOT read POS/ROT/DIM, so generic DSE prunes ALL 5 `at @s` Ctx writes!
        IrOp.ForEachEntity deadAtFork = assertInstanceOf(IrOp.ForEachEntity.class, caller.body().ops().get(2));
        boolean deadWritesPos = deadAtFork.body().ops().stream()
                .anyMatch(op -> op instanceof IrOp.WriteState ws && ws.target() instanceof StateLoc.Ctx c && c.slot() != StateLoc.CtxSlot.EXECUTOR);
        assertFalse(deadWritesPos, "Dead `at @s` Ctx writes must be eliminated by generic DSE");
        assertFalse(snapshots.requiresSnapshot(deadAtFork));
    }

    @Test
    void conditionCostReorderOptimizesPureGuardsWithoutCrossingCaptureResult() {
        IrPack pack = new McFunctionParser.PackSourceBuilder()
                .function("demo:conds", """
                        execute if entity @e[tag=foo] if block ~ ~ ~ minecraft:stone if score #x obj matches 1 run scoreboard players set #ok obj 1
                        execute if entity @e[tag=foo] store result score #s obj if score #x obj matches 1 run scoreboard players set #ok obj 1
                        """)
                .build();

        IrPack opt = new ConditionCostReorderPass().run(pack);
        IrFunction fn = opt.function(ResourceId.parse("demo:conds"));

        // First line reordered: score (cost 1) -> BLOCK_MATCHES (cost 15) -> ENTITY_COUNT (cost 50)
        IrOp.If g1 = (IrOp.If) fn.body().ops().get(0);
        assertEquals(1, ConditionCostReorderPass.exprCost(g1.cond()));
        IrOp.If g2 = (IrOp.If) g1.thenBody().ops().get(0);
        assertTrue(g2.cond() instanceof Expr.Query q && q.desc().equals(OpRegistry.BLOCK_MATCHES));
        IrOp.If g3 = (IrOp.If) g2.thenBody().ops().get(0);
        assertTrue(g3.cond() instanceof Expr.Query q && q.desc().equals(OpRegistry.ENTITY_COUNT));

        // Second line: CaptureResult sits between the two ifs — outer ENTITY_COUNT MUST NOT cross CaptureResult!
        IrOp.If s1 = (IrOp.If) fn.body().ops().get(1);
        assertTrue(s1.cond() instanceof Expr.Query q && q.desc().equals(OpRegistry.ENTITY_COUNT));
        assertInstanceOf(IrOp.CaptureResult.class, s1.thenBody().ops().get(0));
    }

    @Test
    void conditionCostReorderNeverHoistsEntityDataAheadOfEntitySelectorGuard() {
        // Exact Apiary CTM dev:loop/tick pattern: cheap indexed `if entity` guard MUST stay ahead of
        // expensive `unless data entity @s {active_effects:[...]}` NBT read!
        IrPack pack = new McFunctionParser.PackSourceBuilder()
                .function("dev:loop/tick", """
                        execute as @a at @s if entity @e[tag=strength_60s,distance=..2] unless data entity @s {active_effects:[{id:"minecraft:strength"}]} run playsound minecraft:block.brewing_stand.brew block @a ~ ~ ~ 0.5
                        execute as @a unless data entity @s {active_effects:[{id:"minecraft:strength"}]} if entity @e[tag=strength_60s,distance=..2] run playsound minecraft:block.brewing_stand.brew block @a ~ ~ ~ 0.5
                        """)
                .build();

        IrPack opt = new ConditionCostReorderPass().run(pack);
        IrFunction fn = opt.function(ResourceId.parse("dev:loop/tick"));

        // Both lines MUST place ENTITY_COUNT outermost and EntityPath innermost!
        for (int lineIdx = 0; lineIdx < 2; lineIdx++) {
            IrOp.ForEachEntity loop = assertInstanceOf(IrOp.ForEachEntity.class, fn.body().ops().get(lineIdx));
            IrOp.If outer = findFirstIf(loop.body());
            assertNotNull(outer, "Expected outer If on line " + lineIdx);
            assertTrue(outer.cond() instanceof Expr.Query q && q.desc().equals(OpRegistry.ENTITY_COUNT),
                    "Line " + lineIdx + " MUST keep ENTITY_COUNT outermost, got: " + outer.cond());
            IrOp.If inner = assertInstanceOf(IrOp.If.class, outer.thenBody().ops().get(0));
            assertTrue(ConditionCostReorderPass.exprCost(inner.cond()) > ConditionCostReorderPass.exprCost(outer.cond()),
                    "EntityPath cost (" + ConditionCostReorderPass.exprCost(inner.cond())
                            + ") must strictly exceed ENTITY_COUNT cost ("
                            + ConditionCostReorderPass.exprCost(outer.cond()) + ")");
        }

        // Verify SelectorPlan is a pure immutable value object (ADR-7: zero mutable cache fields)
        SelectorPlan p1 = SelectorPlan.parse("@e[tag=strength_60s,distance=..2]");
        SelectorPlan p2 = SelectorPlan.parse("@e[tag=strength_60s,distance=..2]");
        for (var f : SelectorPlan.class.getDeclaredFields()) {
            if (!java.lang.reflect.Modifier.isStatic(f.getModifiers())) {
                assertTrue(java.lang.reflect.Modifier.isFinal(f.getModifiers()),
                        "SelectorPlan field must be final (pure immutable AST): " + f.getName());
            }
        }
        assertEquals(p1, p2);
        assertEquals(p1.hashCode(), p2.hashCode());
        assertEquals(p1.toString(), p2.toString());
    }

    @Test
    void conditionCostReorderNeverHoistsSelectedScoreCompareAheadOfEntityCount() {
        // Exact guns_plus_plus thepa:projectiles/move pattern:
        // `if entity @e[type=!#thepa:unaffected,distance=..3]` (ENTITY_COUNT, cost 60) MUST stay ahead of
        // `unless score @s killCredit = @n[type=!#thepa:unaffected,dx=0,dy=0,dz=0] killCredit`
        // (SCORE_COMPARE_CHECK with ScoreHolder.Selected, cost 72).
        SelectorPlan entityCheckSel = SelectorPlan.parse("@e[type=!#thepa:unaffected,distance=..3]");
        SelectorPlan nearestSel = SelectorPlan.parse("@n[type=!#thepa:unaffected,dx=0,dy=0,dz=0]");
        Expr entityCond = new Expr.Binary(
                Expr.BinaryOp.GT,
                new Expr.Query(OpRegistry.ENTITY_COUNT, List.of(new Expr.Const(entityCheckSel, ValueType.OBJECT))),
                new Expr.Const(0, ValueType.INT),
                ValueType.BOOL);
        Expr scoreCmpCond = new Expr.Binary(
                Expr.BinaryOp.EQ,
                new Expr.Query(OpRegistry.SCORE_COMPARE_CHECK, List.of(
                        new Expr.Const(new ScoreHolder.SelfEntity(), ValueType.OBJECT),
                        new Expr.Const("killCredit", ValueType.STRING),
                        new Expr.Const(0, ValueType.INT),
                        new Expr.Const(new ScoreHolder.Selected(nearestSel), ValueType.OBJECT),
                        new Expr.Const("killCredit", ValueType.STRING)
                )),
                new Expr.Const(0, ValueType.INT),
                ValueType.BOOL);

        assertTrue(ConditionCostReorderPass.exprCost(scoreCmpCond) > ConditionCostReorderPass.exprCost(entityCond),
                "SCORE_COMPARE_CHECK with @n[...] (" + ConditionCostReorderPass.exprCost(scoreCmpCond)
                        + ") must strictly exceed ENTITY_COUNT (" + ConditionCostReorderPass.exprCost(entityCond) + ")");

        // Build nested If(entityCond -> If(scoreCmpCond -> Return(1))) and reversed order; both must put entityCond outermost!
        IrOp body = new IrOp.Return(new Expr.Const(1, ValueType.INT), false, false, 1);
        IrOp.If normalOrder = new IrOp.If(entityCond, Region.of(new IrOp.If(scoreCmpCond, Region.of(body), Region.EMPTY, true, 1)), Region.EMPTY, true, 1);
        IrOp.If reversedOrder = new IrOp.If(scoreCmpCond, Region.of(new IrOp.If(entityCond, Region.of(body), Region.EMPTY, true, 2)), Region.EMPTY, true, 2);

        ResourceId fnId = ResourceId.parse("thepa:projectiles/move");
        IrFunction fn = new IrFunction(fnId, FunctionKind.PLAIN, List.of(), Region.of(normalOrder, reversedOrder), ConstPool.EMPTY);
        IrPack pack = new IrPack(Map.of(fnId, fn), Map.of(), Map.of(), Map.of("killCredit", ObjectiveKind.DUMMY));

        IrPack opt = new ConditionCostReorderPass().run(pack);
        IrFunction outFn = opt.function(fnId);
        for (int i = 0; i < 2; i++) {
            IrOp.If outer = assertInstanceOf(IrOp.If.class, outFn.body().ops().get(i));
            assertEquals(entityCond, outer.cond(), "Line " + i + " MUST keep ENTITY_COUNT outermost");
            IrOp.If inner = assertInstanceOf(IrOp.If.class, outer.thenBody().ops().get(0));
            assertEquals(scoreCmpCond, inner.cond(), "Line " + i + " MUST keep SCORE_COMPARE_CHECK innermost");
        }
    }

    private static IrOp.If findFirstIf(Region r) {
        for (IrOp op : r.ops()) {
            if (op instanceof IrOp.If g) return g;
            for (Region child : op.childRegions()) {
                IrOp.If found = findFirstIf(child);
                if (found != null) return found;
            }
        }
        return null;
    }

    @Test
    void tailRecToLoopAndGenericLicmHoistLocalDirOutOfRaycastLoop() {
        IrPack pack = new McFunctionParser.PackSourceBuilder()
                .function("demo:ray", """
                        scoreboard players add #steps ray 1
                        execute if block ~ ~ ~ minecraft:stone run return 1
                        execute if score #steps ray matches ..199 positioned ^ ^ ^0.25 run function demo:ray
                        """)
                .build();

        IrPassPipeline.RunResult res = IrPassPipeline.allEnabled().runWithStats(pack);
        IrPack opt = res.pack();
        IrFunction fn = opt.function(ResourceId.parse("demo:ray"));

        // Generic LicmPass hoists 3 LocalDir(0/1/2) pure expressions BEFORE the generic Loop!
        assertTrue(res.licmHoistedExprs() >= 3, "Expected generic LICM to hoist 3 LocalDir step components, got: " + res.licmHoistedExprs());
        long hoistedLocalDirs = fn.body().ops().stream()
                .filter(op -> op instanceof IrOp.WriteState ws
                        && ws.target() instanceof StateLoc.Local
                        && ws.value() instanceof Expr.LocalDir)
                .count();
        assertEquals(3, hoistedLocalDirs, "Expected dx/dy/dz LocalDir expressions hoisted into Local slots before Loop");
        IrOp.Loop loop = assertInstanceOf(IrOp.Loop.class, fn.body().ops().get(fn.body().ops().size() - 1));
        // Inside the Loop body, zero LocalDir expressions remain!
        assertFalse(loop.body().ops().toString().contains("LocalDir"), "Loop body must contain ZERO LocalDir after LICM!");

        LoweredFunction lowered = new SemanticToCfgLowerer(true).lower(fn, opt);
        assertEquals(1, lowered.promotedSlots().size(), "Expected #steps ray promoted to JVM local");
    }

    @Test
    void forEachFusionAndRedundantFenceElimFusesSafeAndRejectsUnsafeTagMutation() {
        IrPack pack = new McFunctionParser.PackSourceBuilder()
                .function("demo:safe_fuse", """
                        execute as @e[type=item_display,tag=bone] at @s run data modify entity @s NoGravity set value 1b
                        execute as @e[type=item_display,tag=bone] at @s run data modify entity @s Invulnerable set value 1b
                        execute as @e[type=item_display,tag=bone] at @s run data modify entity @s interpolation_duration set value 3
                        execute as @e[type=item_display,tag=bone] at @s run data modify entity @s transformation.translation set value [1.0,2.0,3.0]
                        """)
                .function("demo:unsafe_tag_fuse", """
                        execute as @e[type=item_display,tag=bone] at @s run tag @s remove bone
                        execute as @e[type=item_display,tag=bone] at @s run data modify entity @s NoGravity set value 1b
                        """)
                .build();

        IrPassPipeline.RunResult res = IrPassPipeline.allEnabled().runWithStats(pack);
        IrPack opt = res.pack();
        EffectAnalyzer effects = new EffectAnalyzer(opt);
        SelectorAliasAnalysis.SnapshotAnalysis snapshots = SelectorAliasAnalysis.analyzeSnapshots(opt, effects);

        // Safe case: 4 ForEachEntity loops fused into 1, with 4 EntityField WriteStates + ONLY 1 ENTITY_SYNC fence!
        IrFunction safe = opt.function(ResourceId.parse("demo:safe_fuse"));
        assertEquals(1, safe.body().ops().size(), "Expected 4 compatible ForEachEntity loops to fuse into 1");
        IrOp.ForEachEntity fused = assertInstanceOf(IrOp.ForEachEntity.class, safe.body().ops().get(0));
        assertFalse(snapshots.requiresSnapshot(fused));
        long fieldWrites = fused.body().ops().stream()
                .filter(op -> op instanceof IrOp.WriteState ws && ws.target() instanceof StateLoc.EntityField)
                .count();
        long syncFences = fused.body().ops().stream()
                .filter(op -> op instanceof IrOp.Intrinsic intr && intr.desc().isFence())
                .count();
        assertEquals(4, fieldWrites);
        assertEquals(1, syncFences, "RedundantFenceElimPass must coalesce 4 ENTITY_SYNCs down to 1!");
        assertTrue(res.eliminatedSyncFences() >= 3);

        // Negative test: unsafe tag mutation MUST REJECT fusion and SnapshotAnalysis marks requiresSnapshot=true!
        IrFunction unsafe = opt.function(ResourceId.parse("demo:unsafe_tag_fuse"));
        assertEquals(2, unsafe.body().ops().size(), "ForEachFusionPass MUST REJECT fusion when body mutates selector tag!");
        IrOp.ForEachEntity firstUnsafe = assertInstanceOf(IrOp.ForEachEntity.class, unsafe.body().ops().get(0));
        assertTrue(snapshots.requiresSnapshot(firstUnsafe), "Tag-mutating ForEachEntity MUST require snapshot!");
    }

    @Test
    void criterionObjectiveExcludedFromPromotionAndOpaqueForcesBarrier() {
        IrPack pack = new McFunctionParser.PackSourceBuilder()
                .dummyObjective("tmp")
                .criterionObjective("health_crit")
                .function("demo:barrier", """
                        scoreboard players set #a tmp 10
                        scoreboard players add #a tmp 5
                        scoreboard players set #p health_crit 20
                        gamerule doDaylightCycle false
                        scoreboard players add #a tmp 1
                        """)
                .build();

        IrPack opt = IrPassPipeline.allEnabled().run(pack);
        IrFunction fn = opt.function(ResourceId.parse("demo:barrier"));

        // #a tmp 10 + 5 folded into WriteState(#a tmp, Const(15))!
        IrOp.WriteState first = assertInstanceOf(IrOp.WriteState.class, fn.body().ops().get(0));
        assertEquals(Expr.Const.ofInt(15), first.value());

        LoweredFunction lowered = new SemanticToCfgLowerer(true).lower(fn, opt);
        List<String> promotedObjs = lowered.promotedSlots().stream().map(p -> p.objective()).toList();
        assertEquals(List.of("tmp"), promotedObjs);
        assertTrue(lowered.hasInstOfType(LoweredInst.SlotFlush.class));
        assertTrue(lowered.hasInstOfType(LoweredInst.CtxMaterialize.class));
        assertTrue(lowered.blocks().stream().flatMap(b -> b.instructions().stream())
                .anyMatch(i -> i instanceof LoweredInst.IntrinsicInst ii && ii.desc().equals(OpRegistry.OPAQUE_ACTION)));
    }

    @Test
    void mem2RegPrunesUnreachablePostTerminatorOpsAndLeavesZeroDanglingLocals() {
        IrPack pack = new McFunctionParser.PackSourceBuilder()
                .function("demo:replace", "setblock ~ ~ ~ minecraft:air")
                .function("demo:find_pattern", """
                        execute if block ~ ~ ~-1 minecraft:bell positioned ~ ~ ~-1 run return run function demo:replace
                        execute if block ~1 ~ ~ minecraft:bell positioned ~1 ~ ~ run return run function demo:replace
                        execute as @e[tag=a] positioned ~ ~2 ~ run return 7
                        """)
                .build();

        IrPack opt = IrPassPipeline.allEnabled().run(pack);
        IrFunction fn = opt.function(ResourceId.parse("demo:find_pattern"));

        // Verify ZERO ops appear after Return in any nested region, and ZERO references to Local survive!
        for (IrOp op : fn.body().ops()) {
            assertNoOpsAfterTerminator(Region.of(op));
        }
        // In the two `if block ... positioned ... run return run` ops, the thenBody must end at Return
        // with ZERO dangling `WriteState(Ctx.*, Load(Local[deleted]))` restores after Return!
        IrOp.If firstIf = assertInstanceOf(IrOp.If.class, fn.body().ops().get(0));
        List<IrOp> thenOps = firstIf.thenBody().ops();
        assertInstanceOf(IrOp.Return.class, thenOps.get(thenOps.size() - 1));
        assertFalse(firstIf.thenBody().toString().contains("Local["),
                "Expected zero dead save locals or dangling post-Return restore reads, got: " + firstIf.thenBody());

        // Also test LoopControl, Switch, and CaptureResult unreachable pruning directly via Region
        StateLoc.Local saved = new StateLoc.Local(99, ValueType.DOUBLE);
        Region loopBody = Region.of(
                new IrOp.WriteState(saved, new Expr.Load(StateLoc.CTX_X, ValueType.DOUBLE), false, 1),
                new IrOp.WriteState(StateLoc.CTX_X, Expr.Const.ofDouble(1.0), false, 1),
                new IrOp.LoopControl(IrOp.ControlKind.CONTINUE, false, 1),
                new IrOp.WriteState(StateLoc.CTX_X, new Expr.Load(saved, ValueType.DOUBLE), false, 1)
        );
        Region swCaseBody = Region.of(
                new IrOp.Return(Expr.Const.ofInt(1), false, false, 2),
                new IrOp.WriteState(StateLoc.CTX_Y, new Expr.Load(saved, ValueType.DOUBLE), false, 2)
        );
        IrFunction synthetic = new IrFunction(
                ResourceId.parse("demo:synth"),
                FunctionKind.PLAIN,
                List.of(),
                Region.of(
                        new IrOp.Loop(loopBody, 1),
                        new IrOp.Switch(Expr.ZERO_INT, List.of(new IrOp.SwitchCase(0, swCaseBody)), Region.EMPTY, 2)
                ),
                ConstPool.EMPTY
        );
        IrPack synPack = IrPack.builder().addFunction(synthetic).build();
        IrFunction synOpt = new Mem2RegAndDsePass().run(synPack).function(ResourceId.parse("demo:synth"));
        assertNoOpsAfterTerminator(synOpt.body());
        assertFalse(synOpt.body().toString().contains("Local[id=99"),
                "Dead save/restore around LoopControl/Return must be fully eliminated: " + synOpt.body());
    }

    private static void assertNoOpsAfterTerminator(Region region) {
        List<IrOp> ops = region.ops();
        for (int i = 0; i < ops.size(); i++) {
            IrOp op = ops.get(i);
            for (Region child : op.childRegions()) {
                assertNoOpsAfterTerminator(child);
            }
            if (Mem2RegAndDsePass.alwaysTerminates(op)) {
                assertEquals(ops.size() - 1, i,
                        "Found unreachable op(s) after terminator " + op + " in " + region);
            }
        }
    }
}
