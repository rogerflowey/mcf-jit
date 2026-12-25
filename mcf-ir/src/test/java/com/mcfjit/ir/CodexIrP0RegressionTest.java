package com.mcfjit.ir;

import com.mcfjit.ir.analysis.ContextLivenessAnalysis;
import com.mcfjit.ir.analysis.EffectAnalyzer;
import com.mcfjit.ir.analysis.EffectSummary;
import com.mcfjit.ir.analysis.SelectorAliasAnalysis;
import com.mcfjit.ir.interp.MockEntity;
import com.mcfjit.ir.interp.MockWorld;
import com.mcfjit.ir.interp.VanillaReferenceInterpreter;
import com.mcfjit.ir.model.*;
import com.mcfjit.ir.parser.McFunctionParser;
import com.mcfjit.ir.parser.PredicateLowerer;
import com.mcfjit.ir.pass.IrPassPipeline;
import com.mcfjit.ir.analysis.ExprFolder;
import com.mcfjit.ir.lower.LoweredFunction;
import com.mcfjit.ir.lower.LoweredInst;
import com.mcfjit.ir.lower.PromotedSlotAnalyzer;
import com.mcfjit.ir.lower.SemanticToCfgLowerer;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Targeted regression tests verifying all 20 P0 bugs, P1 #21, empty {@code blocks:[]},
 * and empty {@code tag=}/{@code tag=!} fixes in {@code :mcf-ir}.
 */
class CodexIrP0RegressionTest {

    private static boolean containsOp(Region r, Class<? extends IrOp> cls) {
        for (IrOp op : r.ops()) {
            if (cls.isInstance(op)) return true;
            for (Region child : op.childRegions()) {
                if (containsOp(child, cls)) return true;
            }
        }
        return false;
    }

    private static int countOp(Region r, Class<? extends IrOp> cls) {
        int n = 0;
        for (IrOp op : r.ops()) {
            if (cls.isInstance(op)) n++;
            for (Region child : op.childRegions()) n += countOp(child, cls);
        }
        return n;
    }

    private static int countEntitySync(Region r) {
        int n = 0;
        for (IrOp op : r.ops()) {
            if (op instanceof IrOp.Intrinsic intr && intr.desc() == OpRegistry.ENTITY_SYNC) n++;
            for (Region child : op.childRegions()) n += countEntitySync(child);
        }
        return n;
    }

    private static int countCustomMerge(Region r) {
        int n = 0;
        for (IrOp op : r.ops()) {
            if (op instanceof IrOp.WriteState ws
                    && ws.target() instanceof StateLoc.EntityField ef
                    && ef.field() == EntityFieldId.CUSTOM_MERGE) {
                n++;
            }
            for (Region child : op.childRegions()) n += countCustomMerge(child);
        }
        return n;
    }

    private static boolean containsQuery(Region r, OpDesc desc) {
        for (IrOp op : r.ops()) {
            if (op instanceof IrOp.WriteState ws && exprContainsQuery(ws.value(), desc)) return true;
            if (op instanceof IrOp.If g && exprContainsQuery(g.cond(), desc)) return true;
            if (op instanceof IrOp.Switch sw && exprContainsQuery(sw.scrutinee(), desc)) return true;
            if (op instanceof IrOp.Return ret && exprContainsQuery(ret.value(), desc)) return true;
            if (op instanceof IrOp.Intrinsic intr) {
                for (Expr a : intr.args()) if (exprContainsQuery(a, desc)) return true;
            }
            for (Region child : op.childRegions()) {
                if (containsQuery(child, desc)) return true;
            }
        }
        return false;
    }

    private static boolean exprContainsQuery(Expr e, OpDesc desc) {
        if (e == null) return false;
        if (e instanceof Expr.Query q) {
            if (q.desc() == desc) return true;
            for (Expr a : q.args()) if (exprContainsQuery(a, desc)) return true;
            return false;
        }
        if (e instanceof Expr.Unary u) return exprContainsQuery(u.operand(), desc);
        if (e instanceof Expr.Binary b) return exprContainsQuery(b.lhs(), desc) || exprContainsQuery(b.rhs(), desc);
        if (e instanceof Expr.InRange ir) return exprContainsQuery(ir.value(), desc);
        if (e instanceof Expr.Vec3 v) return exprContainsQuery(v.x(), desc) || exprContainsQuery(v.y(), desc) || exprContainsQuery(v.z(), desc);
        if (e instanceof Expr.LocalDir ld) {
            return exprContainsQuery(ld.yaw(), desc) || exprContainsQuery(ld.pitch(), desc)
                    || exprContainsQuery(ld.lx(), desc) || exprContainsQuery(ld.ly(), desc) || exprContainsQuery(ld.lz(), desc);
        }
        return false;
    }

    // ---- P0 #1: Self-dependent Ctx/Local forwarding ----
    @Test
    void p0_01_mem2RegDoesNotForwardSelfReferentialRelativePositionUpdates() {
        IrPack raw = new McFunctionParser.PackSourceBuilder()
                .function("t:step", """
                        execute positioned ~1 ~ ~ run setblock ~ ~ ~ stone
                        """)
                .build();
        IrPack opt = IrPassPipeline.allEnabled().run(raw);
        ResourceId fnId = ResourceId.parse("t:step");

        MockWorld wRaw = new MockWorld();
        MockEntity eRaw = wRaw.spawnEntity("minecraft:player", "Alice", 0, 64, 0);
        new VanillaReferenceInterpreter(raw).execute(fnId, wRaw, eRaw, 0, 64, 0, 0, 0,
                VanillaReferenceInterpreter.ExecConfig.VANILLA_DEFAULT);

        MockWorld wOpt = new MockWorld();
        MockEntity eOpt = wOpt.spawnEntity("minecraft:player", "Alice", 0, 64, 0);
        new VanillaReferenceInterpreter(opt).execute(fnId, wOpt, eOpt, 0, 64, 0, 0, 0,
                VanillaReferenceInterpreter.ExecConfig.VANILLA_DEFAULT);

        assertEquals("minecraft:stone", wRaw.getBlock(1, 64, 0));
        assertEquals("minecraft:stone", wOpt.getBlock(1, 64, 0),
                "positioned ~1 ~ ~ MUST place stone at x=1 (NOT x=4 from self-referential forwarding!)");
        assertEquals("minecraft:air", wOpt.getBlock(4, 64, 0));
        wRaw.assertEquivalentTo(wOpt);
    }

    // ---- P0 #2: Player name vs @s score aliasing ----
    @Test
    void p0_02_namedPlayerAliasesSelfInMem2RegDseAndLicmWhileFakePlayerDoesNot() {
        IrPack raw = new McFunctionParser.PackSourceBuilder()
                .dummyObjective("s")
                .function("t:alias_dse", """
                        scoreboard players set Alice s 1
                        scoreboard players operation #out s = @s s
                        scoreboard players set Alice s 2
                        """)
                .function("t:alias_forward", """
                        scoreboard players set Alice s 1
                        scoreboard players set @s s 5
                        scoreboard players operation #out s = Alice s
                        """)
                .function("t:fake_no_alias", """
                        scoreboard players set #fake s 1
                        scoreboard players set @s s 5
                        scoreboard players add #fake s 2
                        scoreboard players operation #out s = #fake s
                        """)
                .build();
        IrPack opt = IrPassPipeline.allEnabled().run(raw);

        // DSE test: Alice == @s -> #out must observe 1, Alice ends at 2
        MockWorld w1 = new MockWorld();
        MockEntity alice1 = w1.spawnEntity("minecraft:player", "Alice", 0, 64, 0);
        new VanillaReferenceInterpreter(opt).execute(ResourceId.parse("t:alias_dse"), w1, alice1, 0, 64, 0, 0, 0,
                VanillaReferenceInterpreter.ExecConfig.VANILLA_DEFAULT);
        assertEquals(1, w1.getScore("#out", "s"), "First Alice write MUST NOT be dead-store-eliminated before @s read");
        assertEquals(2, w1.getScore("Alice", "s"));

        // Forward test: Alice = 1; @s = 5; #out = Alice -> #out must be 5 (NOT forwarded 1!)
        MockWorld w2 = new MockWorld();
        MockEntity alice2 = w2.spawnEntity("minecraft:player", "Alice", 0, 64, 0);
        new VanillaReferenceInterpreter(opt).execute(ResourceId.parse("t:alias_forward"), w2, alice2, 0, 64, 0, 0, 0,
                VanillaReferenceInterpreter.ExecConfig.VANILLA_DEFAULT);
        assertEquals(5, w2.getScore("#out", "s"), "@s write MUST invalidate forwarded Alice score");

        // Promotion exclusion check: Alice must NOT be promoted in alias_forward, while #fake IS promoted
        List<ScoreSlot> promoAlias = PromotedSlotAnalyzer.analyzePromotableSlots(opt.function(ResourceId.parse("t:alias_forward")), opt);
        assertFalse(promoAlias.stream().anyMatch(sl -> sl.holder() instanceof ScoreHolder.Named n && n.name().equals("Alice")),
                "Named player Alice must NOT be register-promoted when function also accesses @s on same objective");
        List<ScoreSlot> promoFake = PromotedSlotAnalyzer.analyzePromotableSlots(raw.function(ResourceId.parse("t:fake_no_alias")), raw);
        assertTrue(promoFake.stream().anyMatch(sl -> sl.holder() instanceof ScoreHolder.Named n && n.name().equals("#fake")),
                "Fake player #fake cannot alias @s and should remain promotable");
    }

    // ---- P0 #3 & #4: tellraw/title dynamic score & NBT component observation ----
    @Test
    void p0_03_04_tellrawScoreAndNbtComponentsBlockDseAndFenceElimWhileStaticTextStaysNonBarrier() {
        IrPack raw = new McFunctionParser.PackSourceBuilder()
                .dummyObjective("s")
                .function("t:tellraw_score", """
                        scoreboard players set #x s 1
                        tellraw @a {"score":{"name":"#x","objective":"s"}}
                        scoreboard players set #x s 2
                        """)
                .function("t:tellraw_nbt", """
                        data merge entity @s {NoGravity:1b}
                        tellraw @a {"nbt":"NoGravity","entity":"@s"}
                        data merge entity @s {NoGravity:0b}
                        """)
                .function("t:tellraw_static", """
                        scoreboard players set #x s 1
                        tellraw @a "plain static text"
                        scoreboard players set #x s 2
                        """)
                .build();
        IrPack opt = IrPassPipeline.allEnabled().run(raw);
        SemanticToCfgLowerer l2 = new SemanticToCfgLowerer(false, true, true);

        // #3: dynamic score tellraw must keep BOTH writes to #x
        LoweredFunction scoreFn = l2.lower(opt.function(ResourceId.parse("t:tellraw_score")), opt);
        long scoreWrites = scoreFn.blocks().stream().flatMap(b -> b.instructions().stream())
                .filter(i -> i instanceof LoweredInst.WriteStateInst ws && ws.target() instanceof StateLoc.Score)
                .count();
        assertEquals(2, scoreWrites, "tellraw reading score #x must prevent DSE of first #x write");

        // #4: dynamic entity NBT tellraw must keep BOTH entity writes AND BOTH entity.sync fences!
        LoweredFunction nbtFn = l2.lower(opt.function(ResourceId.parse("t:tellraw_nbt")), opt);
        long entityWrites = nbtFn.blocks().stream().flatMap(b -> b.instructions().stream())
                .filter(i -> i instanceof LoweredInst.WriteStateInst ws && ws.target() instanceof StateLoc.EntityField)
                .count();
        long nbtSyncs = nbtFn.blocks().stream().flatMap(b -> b.instructions().stream())
                .filter(i -> i instanceof LoweredInst.IntrinsicInst ii && ii.desc().isFence())
                .count();
        assertEquals(2, entityWrites, "tellraw reading entity NBT must prevent DSE of first NoGravity write");
        assertEquals(2, nbtSyncs, "tellraw reading entity NBT must preserve entity.sync fence before tellraw");

        // Static tellraw remains AUDIO_VISUAL_ONLY: first write to #x CAN be eliminated by Layer-2 CfgDsePass!
        LoweredFunction staticFn = l2.lower(opt.function(ResourceId.parse("t:tellraw_static")), opt);
        long staticScoreWrites = staticFn.blocks().stream().flatMap(b -> b.instructions().stream())
                .filter(i -> i instanceof LoweredInst.WriteStateInst ws && ws.target() instanceof StateLoc.Score)
                .count();
        assertEquals(1, staticScoreWrites, "Static tellraw string must remain zero-read non-barrier");
    }

    // ---- P0 #5: CUSTOM_MERGE partial entity data merges ----
    @Test
    void p0_05_dsePreservesDistinctCustomMergeEntityWrites() {
        IrPack raw = new McFunctionParser.PackSourceBuilder()
                .function("t:merge_two", """
                        data merge entity @s {PersistenceRequired:1b}
                        data merge entity @s {CanPickUpLoot:1b}
                        """)
                .build();
        IrPack opt = IrPassPipeline.allEnabled().run(raw);
        assertEquals(2, countCustomMerge(opt.function(ResourceId.parse("t:merge_two")).body()),
                "Partial CUSTOM_MERGE writes MUST NEVER overwrite each other in DSE");
    }

    // ---- P0 #6: Deep call chains (> 64 hops) converge in EffectAnalyzer & ContextLivenessAnalysis ----
    @Test
    void p0_06_deepCallChainOver64HopsConvergesAndBlocksUnsoundSwitch() {
        McFunctionParser.PackSourceBuilder b = new McFunctionParser.PackSourceBuilder().dummyObjective("s");
        int depth = 70;
        b.function("t:f" + depth, "scoreboard players set #k s 2\n");
        for (int i = depth - 1; i >= 0; i--) {
            b.function("t:f" + i, "function t:f" + (i + 1) + "\n");
        }
        b.function("t:caller", """
                execute if score #k s matches 1 run function t:f0
                execute if score #k s matches 2 run scoreboard players set #hit s 1
                """);
        IrPack raw = b.build();
        IrPack opt = IrPassPipeline.allEnabled().run(raw);

        EffectAnalyzer ea = new EffectAnalyzer(opt);
        EffectSummary f0Eff = ea.functionEffect(ResourceId.parse("t:f0"));
        assertTrue(f0Eff.scores().writesAnyScore(), "70-hop call chain must propagate score write to t:f0");
        assertFalse(containsOp(opt.function(ResourceId.parse("t:caller")).body(), IrOp.Switch.class),
                "SwitchFormation MUST NOT fold when arm mutates scrutinee 70 hops deep");

        MockWorld w = new MockWorld();
        MockEntity p = w.spawnEntity("minecraft:player", "P", 0, 64, 0);
        w.setScore("#k", "s", 1);
        new VanillaReferenceInterpreter(opt).execute(ResourceId.parse("t:caller"), w, p, 0, 64, 0, 0, 0,
                VanillaReferenceInterpreter.ExecConfig.VANILLA_DEFAULT);
        assertEquals(1, w.getScore("#hit", "s"));

        // Also check deep 70-hop Ctx liveness convergence!
        McFunctionParser.PackSourceBuilder lb = new McFunctionParser.PackSourceBuilder();
        lb.function("l:f" + depth, "setblock ~ ~ ~ stone\n");
        for (int i = depth - 1; i >= 0; i--) {
            lb.function("l:f" + i, "function l:f" + (i + 1) + "\n");
        }
        IrPack lPack = lb.build();
        ContextLivenessAnalysis cla = new ContextLivenessAnalysis(lPack, new EffectAnalyzer(lPack));
        int f0Live = cla.liveInMask(ResourceId.parse("l:f0"));
        assertTrue((f0Live & StateLoc.CTX_POS_MASK) != 0, "70-hop call chain must propagate CTX_POS liveness to l:f0");
    }

    // ---- P0 #7: Callback-capable ops block LICM of world globals (day_time, weather) ----
    @Test
    void p0_07_callbackCapableOpsBlockLicmHoistingOfWorldGlobals() {
        IrPack raw = new McFunctionParser.PackSourceBuilder()
                .dummyObjective("n")
                .predicateJson(ResourceId.parse("t:noon"), """
                        {"condition":"minecraft:time_check","period":24000,"value":6000}
                        """)
                .function("t:loop", """
                        execute if predicate t:noon run scoreboard players add #hits n 1
                        give @s minecraft:stone 1
                        scoreboard players remove #i n 1
                        execute if score #i n matches 1.. run function t:loop
                        """)
                .build();
        IrPack opt = IrPassPipeline.allEnabled().run(raw);
        IrFunction fn = opt.function(ResourceId.parse("t:loop"));
        // Loop must exist, and PRED_DAY_TIME MUST remain INSIDE the loop (NOT hoisted before it!)
        List<IrOp> topOps = fn.body().ops();
        int loopIdx = -1;
        for (int i = 0; i < topOps.size(); i++) {
            if (topOps.get(i) instanceof IrOp.Loop) { loopIdx = i; break; }
        }
        assertTrue(loopIdx >= 0, "TailRecToLoopPass should form a Loop");
        for (int i = 0; i < loopIdx; i++) {
            assertFalse(containsQuery(Region.of(topOps.get(i)), OpRegistry.PRED_DAY_TIME),
                    "PRED_DAY_TIME MUST NOT be hoisted outside a loop containing callback-capable `give`!");
        }
    }

    // ---- P0 #8: /kill declares death-criterion score writes and callbackCapable ----
    @Test
    void p0_08_killDeclaresCriterionAndCallbackEffectsBlockingUnsoundSwitch() {
        IrPack raw = new McFunctionParser.PackSourceBuilder()
                .criterionObjective("deaths")
                .function("t:test_kill", """
                        execute if score @s deaths matches 0 run kill @s
                        execute if score @s deaths matches 1 run scoreboard players set #after deaths 99
                        """)
                .build();
        EffectSummary killEff = OpRegistry.ENTITY_KILL.computeEffect(List.of(Expr.Const.ofObj(EntityRef.SELF)), raw);
        assertTrue(killEff.writesWorldGlobals(), "ENTITY_KILL must declare callbackCapable/world-global mutation");
        assertTrue(killEff.scores().writesAnyScore(), "ENTITY_KILL must declare criterion score mutation");

        IrPack opt = IrPassPipeline.allEnabled().run(raw);
        assertFalse(containsOp(opt.function(ResourceId.parse("t:test_kill")).body(), IrOp.Switch.class),
                "SwitchFormation MUST NOT merge criterion-score arms across `/kill`");
    }

    // ---- P0 #9 & #10: Impure RNG never deduplicated in SwitchFormation or folded away in Expr.and/or ----
    @Test
    void p0_09_10_impureRngNeverDeduplicatedOrFoldedAway() {
        IrPack raw = new McFunctionParser.PackSourceBuilder()
                .dummyObjective("s")
                .predicateJson(ResourceId.parse("t:coin"), """
                        {"condition":"minecraft:random_chance","chance":0.5}
                        """)
                .function("t:rng_guards", """
                        execute if predicate t:coin if score #x s matches 1 run scoreboard players add #a s 1
                        execute if predicate t:coin if score #x s matches 2 run scoreboard players add #b s 1
                        """)
                .function("t:rng_and_false", """
                        execute if predicate [{"condition":"minecraft:random_chance","chance":0.5},{"condition":"minecraft:value_check","value":1,"range":0}] run scoreboard players set #hit s 1
                        """)
                .build();

        // Direct Expr.and / Expr.or check
        Expr rng = new Expr.Query(OpRegistry.PRED_RANDOM_CHANCE, List.of(Expr.Const.ofDouble(0.5)));
        assertTrue(Expr.mayHaveSideEffects(rng));
        assertNotEquals(Expr.FALSE, Expr.and(rng, Expr.FALSE), "Expr.and(rng, FALSE) MUST preserve impure LHS");
        assertNotEquals(Expr.TRUE, Expr.or(rng, Expr.TRUE), "Expr.or(rng, TRUE) MUST preserve impure LHS");

        IrPack opt = IrPassPipeline.allEnabled().run(raw);

        // #9: Both random_chance guards MUST stay distinct (not factored into a single outer guard)
        IrFunction rngGuards = opt.function(ResourceId.parse("t:rng_guards"));
        assertFalse(containsOp(rngGuards.body(), IrOp.Switch.class),
                "SwitchFormation MUST NOT factor shared impure RNG guard across arms");

        // #10: [random_chance, false] MUST still evaluate random_chance (observable RNG advance!)
        MockWorld wOpt = new MockWorld();
        wOpt.setRngSeed(42L);
        MockEntity p = wOpt.spawnEntity("minecraft:player", "P", 0, 64, 0);
        new VanillaReferenceInterpreter(opt).execute(ResourceId.parse("t:rng_and_false"), wOpt, p, 0, 64, 0, 0, 0,
                VanillaReferenceInterpreter.ExecConfig.VANILLA_DEFAULT);
        assertEquals(1L, wOpt.rngCallCount(), "all_of([random_chance, false]) must still invoke RNG once");
        assertFalse(wOpt.hasScore("#hit", "s"));
    }

    // ---- P0 #11: TailRecToLoopPass preserves implicit return fail on recursive fallthrough ----
    @Test
    void p0_11_tailRecReturnRunPreservesImplicitReturnFailOnRecursiveBaseCase() {
        IrPack raw = new McFunctionParser.PackSourceBuilder()
                .dummyObjective("s")
                .function("t:rec", """
                        scoreboard players remove #n s 1
                        execute if score #n s matches 1.. run return run function t:rec
                        """)
                .function("t:driver", """
                        scoreboard players set #out s 99
                        execute store success score #out s run function t:rec
                        """)
                .build();
        IrPack opt = IrPassPipeline.allEnabled().run(raw);
        assertTrue(containsOp(opt.function(ResourceId.parse("t:rec")).body(), IrOp.Loop.class),
                "TailRecToLoopPass should convert t:rec into a Loop");

        // Case A: #n = 2 -> executes `return run function t:rec`, inner call falls through without return -> implicit return fail -> #out becomes 0!
        MockWorld wRaw2 = new MockWorld();
        wRaw2.setScore("#n", "s", 2);
        MockEntity pRaw2 = wRaw2.spawnEntity("minecraft:player", "P", 0, 64, 0);
        new VanillaReferenceInterpreter(raw).execute(ResourceId.parse("t:driver"), wRaw2, pRaw2, 0, 64, 0, 0, 0,
                VanillaReferenceInterpreter.ExecConfig.VANILLA_DEFAULT);

        MockWorld wOpt2 = new MockWorld();
        wOpt2.setScore("#n", "s", 2);
        MockEntity pOpt2 = wOpt2.spawnEntity("minecraft:player", "P", 0, 64, 0);
        new VanillaReferenceInterpreter(opt).execute(ResourceId.parse("t:driver"), wOpt2, pOpt2, 0, 64, 0, 0, 0,
                VanillaReferenceInterpreter.ExecConfig.VANILLA_DEFAULT);

        assertEquals(0, wRaw2.getScore("#out", "s"));
        assertEquals(0, wOpt2.getScore("#out", "s"), "Recursive `return run` fallthrough must yield return fail (success=0)");

        // Case B: #n = 1 -> never takes `return run`, exits without return -> `execute store` MUST NOT overwrite #out (stays 99)!
        MockWorld wRaw1 = new MockWorld();
        wRaw1.setScore("#n", "s", 1);
        MockEntity pRaw1 = wRaw1.spawnEntity("minecraft:player", "P", 0, 64, 0);
        new VanillaReferenceInterpreter(raw).execute(ResourceId.parse("t:driver"), wRaw1, pRaw1, 0, 64, 0, 0, 0,
                VanillaReferenceInterpreter.ExecConfig.VANILLA_DEFAULT);

        MockWorld wOpt1 = new MockWorld();
        wOpt1.setScore("#n", "s", 1);
        MockEntity pOpt1 = wOpt1.spawnEntity("minecraft:player", "P", 0, 64, 0);
        new VanillaReferenceInterpreter(opt).execute(ResourceId.parse("t:driver"), wOpt1, pOpt1, 0, 64, 0, 0, 0,
                VanillaReferenceInterpreter.ExecConfig.VANILLA_DEFAULT);

        assertEquals(99, wRaw1.getScore("#out", "s"));
        assertEquals(99, wOpt1.getScore("#out", "s"), "Non-recursive fallthrough must NOT emit return fail");
    }

    // ---- P0 #12, #13, #14, #15: SelectorAliasAnalysis fusion & snapshot soundness ----
    @Test
    void p0_12_13_14_15_selectorAliasBlocksRandomFusionNbtAndTagMutationsRidesAndEntityTypeTags() {
        IrPack pack = new McFunctionParser.PackSourceBuilder()
                .dummyObjective("s")
                .function("t:rand_fuse", """
                        execute as @r run scoreboard players add @s s 1
                        execute as @r run scoreboard players add @s s 1
                        """)
                .function("t:sort_rand_fuse", """
                        execute as @e[sort=random,limit=1] run scoreboard players add @s s 1
                        execute as @e[sort=random,limit=1] run scoreboard players add @s s 1
                        """)
                .function("t:nbt_filter", """
                        execute as @e[nbt={NoAI:0b}] run data modify entity @s NoAI set value 1b
                        execute as @e[nbt={NoAI:0b}] run scoreboard players add @s s 1
                        """)
                .function("t:tags_replace", """
                        execute as @e[tag=foo] run data modify entity @s Tags set value []
                        execute as @e[tag=foo] run scoreboard players add @s s 1
                        """)
                .function("t:ride_passengers", """
                        execute on passengers run ride @s dismount
                        execute on passengers run scoreboard players add @s s 1
                        """)
                .function("t:type_tag_summon", """
                        execute as @e[type=#minecraft:skeletons] run summon minecraft:skeleton
                        """)
                .build();
        IrPack opt = IrPassPipeline.allEnabled().run(pack);
        EffectAnalyzer ea = new EffectAnalyzer(opt);
        SelectorAliasAnalysis.SnapshotAnalysis snaps = SelectorAliasAnalysis.analyzeSnapshots(opt, ea);

        // #12: @r and sort=random must NOT fuse
        assertEquals(2, countOp(opt.function(ResourceId.parse("t:rand_fuse")).body(), IrOp.ForEachEntity.class),
                "@r loops MUST NOT be fused");
        assertEquals(2, countOp(opt.function(ResourceId.parse("t:sort_rand_fuse")).body(), IrOp.ForEachEntity.class),
                "sort=random loops MUST NOT be fused");

        // #13: nbt={NoAI:0b} and Tags array replacement must NOT fuse & must require snapshot
        assertEquals(2, countOp(opt.function(ResourceId.parse("t:nbt_filter")).body(), IrOp.ForEachEntity.class),
                "nbt= selector MUST NOT fuse across entity data modification");
        assertEquals(2, countOp(opt.function(ResourceId.parse("t:tags_replace")).body(), IrOp.ForEachEntity.class),
                "tag= selector MUST NOT fuse across `data modify ... Tags`");

        // #14: execute on passengers must NOT fuse across `ride @s dismount` & must require snapshot
        IrFunction rideFn = opt.function(ResourceId.parse("t:ride_passengers"));
        assertEquals(2, countOp(rideFn.body(), IrOp.ForEachEntity.class),
                "execute on passengers MUST NOT fuse across `ride @s dismount`");
        IrOp.ForEachEntity firstRideForEach = (IrOp.ForEachEntity) rideFn.body().ops().get(0);
        assertTrue(snaps.requiresSnapshot(firstRideForEach),
                "execute on passengers with ride dismount MUST require snapshot");

        // #15: type=#minecraft:skeletons + summon minecraft:skeleton MUST require snapshot
        IrFunction typeTagFn = opt.function(ResourceId.parse("t:type_tag_summon"));
        IrOp.ForEachEntity skelForEach = (IrOp.ForEachEntity) typeTagFn.body().ops().get(0);
        assertTrue(snaps.requiresSnapshot(skelForEach),
                "@e[type=#minecraft:skeletons] + summon minecraft:skeleton MUST require snapshot");
    }

    // ---- P0 #16 + Handoff #2: SelectorPlan.isSelfOnly, isSingleEntity, empty tag=/tag=! ----
    @Test
    void p0_16_selectorPlanIsSelfOnlyCardinalityAndEmptyTagFilters() {
        assertTrue(SelectorPlan.parse("@s").isSelfOnly());
        assertFalse(SelectorPlan.parse("@s[gamemode=creative]").isSelfOnly());
        assertFalse(SelectorPlan.parse("@s[tag=]").isSelfOnly(), "Empty `tag=` must NOT be treated as unfiltered @s");
        assertFalse(SelectorPlan.parse("@s[tag=!]").isSelfOnly(), "Empty `tag=!` must NOT be treated as unfiltered @s");
        assertFalse(SelectorPlan.parse("@s[name=Alice]").isSelfOnly());
        assertFalse(SelectorPlan.parse("@s[nbt={OnGround:1b}]").isSelfOnly());

        assertTrue(SelectorPlan.parse("@p").isSingleEntity());
        assertTrue(SelectorPlan.parse("@p[limit=1]").isSingleEntity());
        assertFalse(SelectorPlan.parse("@p[limit=2]").isSingleEntity(), "@p[limit=2] can select 2 entities!");
        assertFalse(SelectorPlan.parse("@a[limit=2]").isSingleEntity());
        assertTrue(SelectorPlan.parse("@a[limit=1]").isSingleEntity());

        // Parser must NOT emit unconditional score assignment for `execute at @s[gamemode=creative]`
        // and `execute at @p[limit=2]` must use multi-entity ForEachEntity (not single-entity!)
        IrPack pack = new McFunctionParser.PackSourceBuilder()
                .dummyObjective("obj")
                .function("t:gm", "execute at @s[gamemode=creative] run scoreboard players set #x obj 1\n")
                .function("t:p2", "execute at @p[limit=2] run scoreboard players add #cnt obj 1\n")
                .build();
        IrPack opt = IrPassPipeline.allEnabled().run(pack);
        IrFunction gmFn = opt.function(ResourceId.parse("t:gm"));
        assertTrue(containsOp(gmFn.body(), IrOp.If.class) || containsOp(gmFn.body(), IrOp.ForEachEntity.class),
                "execute at @s[gamemode=creative] MUST guard execution instead of emitting unconditional write");
        assertTrue(containsOp(opt.function(ResourceId.parse("t:p2")).body(), IrOp.ForEachEntity.class),
                "execute at @p[limit=2] MUST use multi-entity ForEachEntity");

        MockWorld w = new MockWorld();
        MockEntity surv = w.spawnEntity("minecraft:player", "S", 0, 64, 0);
        surv.setGameMode("survival");
        new VanillaReferenceInterpreter(opt).execute(ResourceId.parse("t:gm"), w, surv, 0, 64, 0, 0, 0,
                VanillaReferenceInterpreter.ExecConfig.VANILLA_DEFAULT);
        assertFalse(w.hasScore("#x", "obj"), "Survival player must NOT match @s[gamemode=creative]");

        surv.setGameMode("creative");
        new VanillaReferenceInterpreter(opt).execute(ResourceId.parse("t:gm"), w, surv, 0, 64, 0, 0, 0,
                VanillaReferenceInterpreter.ExecConfig.VANILLA_DEFAULT);
        assertEquals(1, w.getScore("#x", "obj"), "Creative player MUST match @s[gamemode=creative]");

        w.spawnEntity("minecraft:player", "S2", 2, 64, 0);
        new VanillaReferenceInterpreter(opt).execute(ResourceId.parse("t:p2"), w, surv, 0, 64, 0, 0, 0,
                VanillaReferenceInterpreter.ExecConfig.VANILLA_DEFAULT);
        assertEquals(2, w.getScore("#cnt", "obj"), "execute at @p[limit=2] MUST run for both players");
    }

    // ---- P0 #17: execute in coordinate scaling & execute at dimension update ----
    @Test
    void p0_17_executeInScalesCoordinatesAndExecuteAtRestoresEntityDimension() {
        IrPack pack = new McFunctionParser.PackSourceBuilder()
                .function("t:scale", "execute positioned 80.0 64 80.0 in minecraft:the_nether run setblock ~ ~ ~ stone\n")
                .function("t:at_dim", "execute in minecraft:the_nether at @s run custom_dim_probe\n")
                .build();
        IrPack opt = IrPassPipeline.allEnabled().run(pack);

        MockWorld w1 = new MockWorld();
        MockEntity p1 = w1.spawnEntity("minecraft:player", "P", 0, 64, 0);
        new VanillaReferenceInterpreter(opt).execute(ResourceId.parse("t:scale"), w1, p1, 0, 64, 0, 0, 0,
                VanillaReferenceInterpreter.ExecConfig.VANILLA_DEFAULT);
        assertEquals("minecraft:stone", w1.inDimension("minecraft:the_nether").getBlock(10, 64, 10),
                "Overworld 80,64,80 -> Nether must scale X/Z to 10,64,10 in Nether");
        assertEquals("minecraft:air", w1.getBlock(10, 64, 10),
                "Nether setblock must NOT mutate Overworld");
        assertEquals("minecraft:air", w1.getBlock(80, 64, 80));

        MockWorld w2 = new MockWorld();
        MockEntity p2 = w2.spawnEntity("minecraft:player", "P", 0, 64, 0);
        p2.setDimension("minecraft:overworld");
        List<String> observedDims = new ArrayList<>();
        w2.setOpaqueHandler((w, rec) -> { observedDims.add(rec.dimension()); return new int[]{1, 1}; });
        new VanillaReferenceInterpreter(opt).execute(ResourceId.parse("t:at_dim"), w2, p2, 0, 64, 0, 0, 0,
                VanillaReferenceInterpreter.ExecConfig.VANILLA_DEFAULT);
        assertEquals(List.of("minecraft:overworld"), observedDims,
                "`execute in minecraft:the_nether at @s` MUST restore @s's dimension");
    }

    // ---- P0 #18: Local ^ ^ ^ coordinates respect anchored eyes while ~ ~ ~ ignores anchor ----
    @Test
    void p0_18_localCoordsRespectAnchoredEyesWhileTildeCoordsIgnoreAnchor() {
        IrPack pack = new McFunctionParser.PackSourceBuilder()
                .function("t:caret", "execute anchored eyes run setblock ^ ^ ^ stone\n")
                .function("t:tilde", "execute anchored eyes run setblock ~ ~ ~ gold_block\n")
                .build();
        IrPack opt = IrPassPipeline.allEnabled().run(pack);

        MockWorld w = new MockWorld();
        MockEntity player = w.spawnEntity("minecraft:player", "P", 0, 64, 0);
        player.setEyeHeight(1.62);

        new VanillaReferenceInterpreter(opt).execute(ResourceId.parse("t:caret"), w, player, 0, 64, 0, 0, 0,
                VanillaReferenceInterpreter.ExecConfig.VANILLA_DEFAULT);
        assertEquals("minecraft:stone", w.getBlock(0, 65, 0),
                "anchored eyes + `^ ^ ^` at Y=64 with eyeHeight=1.62 must place at floor(65.62)=65");
        assertEquals("minecraft:air", w.getBlock(0, 64, 0));

        new VanillaReferenceInterpreter(opt).execute(ResourceId.parse("t:tilde"), w, player, 0, 64, 0, 0, 0,
                VanillaReferenceInterpreter.ExecConfig.VANILLA_DEFAULT);
        assertEquals("minecraft:gold_block", w.getBlock(0, 64, 0),
                "anchored eyes + `~ ~ ~` must still place at feet Y=64");
    }

    // ---- P0 #19, P1 #21, and Handoff #1 (empty blocks:[]) ----
    @Test
    void p0_19_21_modernSnbtHexDepthGuardAndEmptyBlocksList() {
        // #19: Hexadecimal SNBT 0x10 lowers cleanly to 16 == 16 -> folds to Expr.TRUE (NEVER corrupted into string "0x10"!)
        Expr hexExpr = PredicateLowerer.lowerInline("{condition:\"minecraft:value_check\",value:0x10,range:16}").expr();
        assertEquals(Expr.TRUE, ExprFolder.foldExpr(hexExpr),
                "0x10 == 16 must lower cleanly to integer 16 == 16 without string corruption");

        // Unlossless SNBT fallback preserves exact raw text verbatim (e.g. builtin SNBT op or unknown syntax)
        String rawBuiltin = "{condition:\"minecraft:value_check\",value:bool(1b),range:1}";
        Expr fbExpr = PredicateLowerer.lowerInline(rawBuiltin).expr();
        assertTrue(fbExpr instanceof Expr.Query q && q.desc() == OpRegistry.PREDICATE_EVAL_INLINE,
                "Unrecognized SNBT construct should fall back to PREDICATE_EVAL_INLINE");
        Expr.Query fbQ = (Expr.Query) fbExpr;
        assertEquals(rawBuiltin, ((Expr.Const) fbQ.args().get(0)).value(),
                "Inline fallback MUST preserve the original raw SNBT text verbatim!");

        // #21: 20,000-term flat array of random_chance must NOT StackOverflow in lowering or EffectAnalyzer!
        StringBuilder hugeJson = new StringBuilder("[");
        for (int i = 0; i < 20_000; i++) {
            if (i > 0) hugeJson.append(',');
            hugeJson.append("{\"condition\":\"minecraft:random_chance\",\"chance\":0.5}");
        }
        hugeJson.append(']');
        Expr hugeExpr = PredicateLowerer.lowerInline(hugeJson.toString()).expr();
        assertNotNull(hugeExpr);
        IrFunction hugeFn = new IrFunction(ResourceId.parse("t:huge_pred"), FunctionKind.PLAIN, List.of(),
                Region.of(new IrOp.If(hugeExpr, Region.EMPTY, Region.EMPTY, false, 1)), ConstPool.EMPTY);
        IrPack hugePack = IrPack.builder().addFunction(hugeFn).build();
        assertDoesNotThrow(() -> new EffectAnalyzer(hugePack),
                "20,000-term predicate must have bounded AST depth and never StackOverflow in EffectAnalyzer");

        // Handoff #1: empty `"blocks":[]` MUST lower to Expr.FALSE while omitted `"blocks"` stays wildcard!
        Expr emptyBlocks = PredicateLowerer.lowerInline("""
                {"condition":"minecraft:location_check","predicate":{"block":{"blocks":[]}}}
                """).expr();
        assertEquals(Expr.FALSE, emptyBlocks, "Empty `blocks: []` MUST lower to constant false");

        Expr wildcardState = PredicateLowerer.lowerInline("""
                {"condition":"minecraft:location_check","predicate":{"block":{"state":{"lit":"true"}}}}
                """).expr();
        assertTrue(wildcardState instanceof Expr.Query q && q.desc() == OpRegistry.PRED_BLOCK_MATCHES,
                "Omitted `blocks` with `state` filter must still lower to PRED_BLOCK_MATCHES");
    }

    // ---- P0 #20: Transitive nested function tags & unresolved external tags ----
    @Test
    void p0_20_nestedFunctionTagsResolveTransitivelyAndUnresolvedTagsStayNonDevirtualized() {
        IrPack raw = new McFunctionParser.PackSourceBuilder()
                .dummyObjective("s")
                .function("t:action", "scoreboard players set #ran s 42\n")
                .function("t:entry", "function #t:outer\n")
                .function("t:ext_entry", "function #t:has_ext\n")
                .functionTagJson(ResourceId.parse("t:inner"), "{\"values\":[\"t:action\"]}")
                .functionTagJson(ResourceId.parse("t:outer"), "{\"values\":[\"#t:inner\"]}")
                .functionTagJson(ResourceId.parse("t:has_ext"), "{\"values\":[\"#ext:missing\"]}")
                .build();

        assertEquals(List.of(ResourceId.parse("t:action")), raw.tagTargets(ResourceId.parse("t:outer")),
                "Nested `#t:inner` inside `#t:outer` must resolve transitively to `[t:action]`");
        assertFalse(raw.isTagUnresolved(ResourceId.parse("t:outer")));
        assertTrue(raw.isTagUnresolved(ResourceId.parse("t:has_ext")),
                "Tag referencing unknown nested tag `#ext:missing` must be marked unresolved");

        IrPack opt = IrPassPipeline.allEnabled().run(raw);
        MockWorld w = new MockWorld();
        MockEntity p = w.spawnEntity("minecraft:player", "P", 0, 64, 0);
        new VanillaReferenceInterpreter(opt).execute(ResourceId.parse("t:entry"), w, p, 0, 64, 0, 0, 0,
                VanillaReferenceInterpreter.ExecConfig.VANILLA_DEFAULT);
        assertEquals(42, w.getScore("#ran", "s"), "Calling `#t:outer` must invoke `t:action`");

        // Unresolved tag must NOT be devirtualized away!
        IrFunction extEntry = opt.function(ResourceId.parse("t:ext_entry"));
        assertTrue(extEntry.body().ops().stream()
                        .anyMatch(op -> op instanceof IrOp.Call c && c.target() instanceof Callee.Tag),
                "Unresolved nested tag MUST NOT be devirtualized into missing/empty calls");
    }
}
