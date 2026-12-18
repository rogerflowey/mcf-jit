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
    void tagDevirtualizeAndContextCanonicalizeWorkTogether() {
        IrPack pack = new McFunctionParser.PackSourceBuilder()
                .function("demo:target", "scoreboard players add #c obj 1")
                .function("demo:caller", """
                        execute rotated 45 0 positioned ~0 ~0 ~0 run function #demo:single
                        execute as @e[type=item_display,tag=bone] at @s if block ~ ~-1 ~ minecraft:air run data modify entity @s NoGravity set value 1b
                        execute as @e[type=item_display,tag=other_bone] at @s run data modify entity @s Invulnerable set value 1b
                        """)
                .functionTag("demo:single", "demo:target")
                .build();

        IrPack opt = IrPassPipeline.allEnabled().run(pack);
        IrFunction caller = opt.function(ResourceId.parse("demo:caller"));

        // #demo:single devirtualized to CallDirect AND dead `rotated 45 0 positioned ~0 ~0 ~0` pruned!
        assertInstanceOf(IrOp.CallDirect.class, caller.body().ops().get(0));
        assertEquals(ResourceId.parse("demo:target"), ((IrOp.CallDirect) caller.body().ops().get(0)).target());

        // Line 2: body reads POS (`~ ~-1 ~`), so `as @e[...] + at @s` merges into ForkScope(atEntity=true, snapshotRequired=false)!
        assertInstanceOf(IrOp.ForkScope.class, caller.body().ops().get(1));
        IrOp.ForkScope liveAtFork = (IrOp.ForkScope) caller.body().ops().get(1);
        assertTrue(liveAtFork.atEntity(), "Live `at @s` must merge into ForkScope(atEntity=true)");
        assertFalse(liveAtFork.snapshotRequired(), "NoGravity write does not mutate tag=bone selector");

        // Line 3: body does NOT read POS/ROT/DIM, so 5D ContextLivenessAnalysis proves `at @s` is dead and prunes it!
        assertInstanceOf(IrOp.ForkScope.class, caller.body().ops().get(2));
        IrOp.ForkScope deadAtFork = (IrOp.ForkScope) caller.body().ops().get(2);
        assertFalse(deadAtFork.atEntity(), "Dead `at @s` should be pruned when body does not read POS/ROT/DIM");
        assertFalse(deadAtFork.snapshotRequired());
    }

    @Test
    void conditionCostReorderOptimizesPureGuardsWithoutCrossingStore() {
        IrPack pack = new McFunctionParser.PackSourceBuilder()
                .function("demo:conds", """
                        execute if entity @e[tag=foo] if block ~ ~ ~ minecraft:stone if score #x obj matches 1 run scoreboard players set #ok obj 1
                        execute if entity @e[tag=foo] store result score #s obj if score #x obj matches 1 run scoreboard players set #ok obj 1
                        """)
                .build();

        IrPack opt = new ConditionCostReorderPass().run(pack);
        IrFunction fn = opt.function(ResourceId.parse("demo:conds"));

        // First line reordered: ScoreMatches (1) -> BlockMatches (15) -> EntityExists (50)
        IrOp.GuardScope g1 = (IrOp.GuardScope) fn.body().ops().get(0);
        assertInstanceOf(CondExpr.ScoreMatches.class, g1.cond());
        IrOp.GuardScope g2 = (IrOp.GuardScope) g1.thenBody().ops().get(0);
        assertInstanceOf(CondExpr.BlockMatches.class, g2.cond());
        IrOp.GuardScope g3 = (IrOp.GuardScope) g2.thenBody().ops().get(0);
        assertInstanceOf(CondExpr.EntityExists.class, g3.cond());

        // Second line: StoreScope sits between the two ifs — outer EntityExists MUST NOT cross StoreScope!
        IrOp.GuardScope s1 = (IrOp.GuardScope) fn.body().ops().get(1);
        assertInstanceOf(CondExpr.EntityExists.class, s1.cond());
        assertInstanceOf(IrOp.StoreScope.class, s1.thenBody().ops().get(0));
    }

    @Test
    void tailRecursionToLoopConvertsRaycastAndHoistsLocalStep() {
        IrPack pack = new McFunctionParser.PackSourceBuilder()
                .function("demo:ray", """
                        scoreboard players add #steps ray 1
                        execute if block ~ ~ ~ minecraft:stone run return 1
                        execute if score #steps ray matches ..199 positioned ^ ^ ^0.25 run function demo:ray
                        """)
                .build();

        IrPack opt = IrPassPipeline.allEnabled().run(pack);
        IrFunction fn = opt.function(ResourceId.parse("demo:ray"));
        assertEquals(1, fn.body().ops().size());
        assertInstanceOf(IrOp.TailLoop.class, fn.body().ops().get(0));
        IrOp.TailLoop loop = (IrOp.TailLoop) fn.body().ops().get(0);
        assertTrue(loop.stepDelta().isPureLocalStep());

        LoweredFunction lowered = new SemanticToCfgLowerer(true).lower(fn, opt);
        boolean foundHoisted = lowered.blocks().stream()
                .flatMap(b -> b.instructions().stream())
                .anyMatch(i -> i instanceof LoweredInst.TailLoopBegin t && t.hoistLocalStep());
        assertTrue(foundHoisted, "Expected TailLoopBegin with hoistLocalStep=true");
        assertEquals(1, lowered.promotedSlots().size(), "Expected #steps ray promoted to JVM local");
    }

    @Test
    void forkScopeFusionFusesSafeAndRejectsUnsafeTagMutation() {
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

        IrPack opt = IrPassPipeline.allEnabled().run(pack);

        // Safe case: 4 ForkScopes fused into 1 ForkScope containing 1 EntityFieldBatchWrite of 4 writes!
        IrFunction safe = opt.function(ResourceId.parse("demo:safe_fuse"));
        assertEquals(1, safe.body().ops().size(), "Expected 4 compatible ForkScopes to fuse into 1");
        IrOp.ForkScope fused = (IrOp.ForkScope) safe.body().ops().get(0);
        assertFalse(fused.snapshotRequired());
        assertEquals(1, fused.body().ops().size(), "Expected 4 field writes to batch into 1 EntityFieldBatchWrite");
        IrOp.EntityFieldBatchWrite batch = (IrOp.EntityFieldBatchWrite) fused.body().ops().get(0);
        assertEquals(4, batch.writes().size());

        // Negative test: unsafe tag mutation MUST REJECT fusion and mark snapshotRequired=true!
        IrFunction unsafe = opt.function(ResourceId.parse("demo:unsafe_tag_fuse"));
        assertEquals(2, unsafe.body().ops().size(), "ForkScopeFusionPass MUST REJECT fusion when body mutates selector tag!");
        IrOp.ForkScope firstUnsafe = (IrOp.ForkScope) unsafe.body().ops().get(0);
        assertTrue(firstUnsafe.snapshotRequired(), "Tag-mutating ForkScope MUST require snapshot!");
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
                        say checkpoint
                        scoreboard players add #a tmp 1
                        """)
                .build();

        IrPack opt = IrPassPipeline.allEnabled().run(pack);
        IrFunction fn = opt.function(ResourceId.parse("demo:barrier"));

        // #a tmp 10 + 5 folded into SET 15!
        IrOp.ScoreOp first = (IrOp.ScoreOp) fn.body().ops().get(0);
        assertEquals(ScoreArithKind.SET, first.op());
        assertEquals(new ScoreOperand.ConstInt(15), first.rhs());

        LoweredFunction lowered = new SemanticToCfgLowerer(true).lower(fn, opt);
        // Only #a tmp promoted — health_crit MUST NOT be promoted!
        List<String> promotedObjs = lowered.promotedSlots().stream().map(p -> p.objective()).toList();
        assertEquals(List.of("tmp"), promotedObjs);
        assertTrue(lowered.hasInstOfType(LoweredInst.SlotFlush.class));
        assertTrue(lowered.hasInstOfType(LoweredInst.CtxMaterialize.class));
        assertTrue(lowered.hasInstOfType(LoweredInst.OpaqueInvoke.class));
    }
}
