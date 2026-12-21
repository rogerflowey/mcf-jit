package com.mcfjit.frontend;

import com.mcfjit.frontend.TestBrigadierFixture.FakeLootCondition;
import com.mcfjit.frontend.TestBrigadierFixture.TestSource;
import com.mcfjit.frontend.lift.BrigadierToIrLifter;
import com.mcfjit.frontend.lift.BrigadierToIrLifter.LiftOptions;
import com.mcfjit.frontend.lift.BrigadierToIrLifter.MixedFunctionEntry;
import com.mcfjit.frontend.packrat.BrigadierIncrementalMacroEngine;
import com.mcfjit.frontend.packrat.TestPackratArgumentBindings;
import com.mcfjit.frontend.packrat.fusion.ParameterizedChainBlueprint;
import com.mcfjit.frontend.packrat.fusion.SpineStageExtractor.ExtractedSpine;
import com.mcfjit.ir.analysis.EffectAnalyzer;
import com.mcfjit.ir.analysis.EffectSummary;
import com.mcfjit.ir.model.*;
import com.mojang.brigadier.context.ContextChain;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Unified lifter tests for {@link BrigadierToIrLifter} covering BOTH plain Vanilla {@link ContextChain}s
 * and Packrat {@link ExtractedSpine}s, hot command lifting, fail-closed preservation, and
 * operand-derived {@link EffectSummary}.
 */
final class BrigadierToIrLifterTest {

    private TestBrigadierFixture fx;
    private BrigadierIncrementalMacroEngine<TestSource> engine;
    private BrigadierToIrLifter lifter;
    private TestSource compileSource;

    @BeforeEach
    void setUp() {
        fx = new TestBrigadierFixture();
        engine = BrigadierIncrementalMacroEngine.create(
                fx.dispatcher, TestPackratArgumentBindings.createFixtureRegistry(fx), fx.unpacker);
        lifter = new BrigadierToIrLifter();
        compileSource = new TestSource("compile", new ArrayList<>());
    }

    // ---- 1. Hot Commands (Plain + Macro) ----

    @Test
    void liftsExecuteChainWithScoreboardAndStore() throws CommandSyntaxException {
        String cmd = "execute as @e[type=armor_stand] at @s positioned ~ ~1 ~ "
                + "if score @s hp matches 1.. store result score #res obj run scoreboard players add @s hp 2";
        ContextChain<TestSource> chain = fx.parsePlain(cmd);
        Region r = lifter.liftPlainCommand(chain, null, cmd, 1, fx.unpacker, LiftOptions.DEFAULT);

        assertEquals(1, r.size());
        IrOp.ForEachEntity fe = assertInstanceOf(IrOp.ForEachEntity.class, r.ops().get(0));
        assertEquals("minecraft:armor_stand", fe.selector().entityType());
        assertTrue(containsOp(fe.body(), IrOp.If.class));
        assertTrue(containsOp(fe.body(), IrOp.CaptureResult.class));
        assertTrue(containsOp(fe.body(), IrOp.WriteState.class));
    }

    @Test
    void liftsAllExecuteModifiersAndConditions() throws CommandSyntaxException {
        // positioned as, rotated, rotated as, facing pos, facing entity, align, anchored, in, on, summon
        for (String cmd : List.of(
                "execute positioned as @s run scoreboard players set #a obj 1",
                "execute positioned over motion_blocking run scoreboard players set #a obj 1",
                "execute rotated ~10 0 run scoreboard players set #a obj 1",
                "execute rotated as @s run scoreboard players set #a obj 1",
                "execute facing 0 64 0 run scoreboard players set #a obj 1",
                "execute facing entity @s eyes run scoreboard players set #a obj 1",
                "execute align xz anchored eyes in minecraft:the_nether on vehicle summon minecraft:marker run tag @s add ok",
                "execute if entity @e[tag=foo] unless block ~ ~-1 ~ minecraft:air if loaded ~ ~ ~ if dimension minecraft:overworld if biome ~ ~ ~ #minecraft:is_forest run return 1",
                "execute if blocks 0 0 0 1 1 1 2 2 2 masked if data storage ns:s a.b if data entity @s Health if data block 0 64 0 Items if function ns:check if items entity @s weapon.mainhand minecraft:diamond_sword run return 1",
                "execute store success storage ns:s ok int 1 store result entity @s Health float 1 store result block 0 64 0 val int 1 store result bossbar ns:bar value run scoreboard players get #x obj"
        )) {
            ContextChain<TestSource> chain = fx.parsePlain(cmd);
            Region r = lifter.liftPlainCommand(chain, null, cmd, 1, fx.unpacker, LiftOptions.DEFAULT);
            assertFalse(r.isEmpty(), "Should lift: " + cmd);
            assertFalse(containsIntrinsic(r, FrontendOps.VANILLA_ACTION), "Should lift natively without fallback: " + cmd);
        }
    }

    @Test
    void liftsExecuteIfPredicateViaGsonJsonPredicateLowerer() throws CommandSyntaxException {
        String cmd = "execute if predicate {\"condition\":\"minecraft:weather_check\",\"raining\":true} run return 1";
        ContextChain<TestSource> chain = fx.parsePlain(cmd);
        Region r = lifter.liftPlainCommand(chain, null, cmd, 1, fx.unpacker, LiftOptions.DEFAULT);
        IrOp.If guard = assertInstanceOf(IrOp.If.class, r.ops().get(0));
        Expr.Query q = assertInstanceOf(Expr.Query.class, guard.cond());
        assertEquals(OpRegistry.PRED_WEATHER_RAINING, q.desc());

        // Partial unsupported predicate leaf decodes ONCE via unpacker.decodeResidualPredicate!
        int before = fx.unpacker.decodeResidualCalls.get();
        String partialCmd = "execute if predicate {\"condition\":\"minecraft:entity_properties\",\"entity\":\"this\",\"predicate\":{\"flags\":{\"is_sneaking\":true},\"equipment\":{}}} run return 1";
        Region pr = lifter.liftPlainCommand(fx.parsePlain(partialCmd), null, partialCmd, 2, fx.unpacker, LiftOptions.DEFAULT);
        assertEquals(before + 1, fx.unpacker.decodeResidualCalls.get());
        IrOp.If partialIf = assertInstanceOf(IrOp.If.class, pr.ops().get(0));
        assertTrue(exprContainsOp(partialIf.cond(), FrontendOps.PRED_RESIDUAL_COND));
    }

    @Test
    void liftsHotLeafCommandsPlainAndMacro() throws CommandSyntaxException {
        // Plain hot commands
        for (String cmd : List.of(
                "scoreboard players set #a obj 10",
                "scoreboard players add @s obj 3",
                "scoreboard players remove @s obj 1",
                "scoreboard players get @s obj",
                "scoreboard players reset * obj",
                "scoreboard players enable @s trig",
                "scoreboard players operation @s a += #b c",
                "scoreboard players operation @s a /= #b c",
                "scoreboard players operation @s a >< #b c",
                "tag @s add hero",
                "tag @e[tag=a] remove hero",
                "teleport @s 1 2 3 90 0",
                "teleport @s @e[limit=1]",
                "teleport @s 1 2 3 facing 4 5 6",
                "rotate @s ~10 0",
                "rotate @s facing entity @e[limit=1] eyes",
                "data get storage ns:s a.b 2",
                "data remove storage ns:s a.b",
                "data merge storage ns:s {a:1}",
                "data modify storage ns:s a set value {b:2}",
                "data modify storage ns:s a set from entity @s Health",
                "data modify storage ns:s a set string storage ns:src s 0 3",
                "data get entity @s Health 1",
                "data remove entity @s Custom",
                "data get block 0 64 0 Items",
                "function ns:foo",
                "function #ns:tick",
                "function ns:foo {x:1,y:2.5}",
                "function ns:foo with storage ns:s args",
                "return 42",
                "return fail",
                "return run scoreboard players get #a obj",
                "time query daytime",
                "random value 1..10 ns:seq",
                "item replace entity @e[type=armor_stand] weapon.mainhand with minecraft:stone 1"
        )) {
            Region r = lifter.liftPlainCommand(fx.parsePlain(cmd), null, cmd, 1, fx.unpacker, LiftOptions.DEFAULT);
            assertFalse(r.isEmpty(), "Lifted empty for: " + cmd);
            assertFalse(containsIntrinsic(r, FrontendOps.VANILLA_ACTION), "Unexpected fallback for: " + cmd);
        }

        // Macro hot commands lifted directly from Packrat ExtractedSpine!
        ExtractedSpine<TestSource> macroSb = TestPackratArgumentBindings.extractSampleSpine(
                engine, "scoreboard players add @s obj $(delta)", Map.of("delta", "3"), compileSource, 0);
        BrigadierToIrLifter.LiftedSpineIr rSb = lifter.liftExtractedSpine(
                ResourceId.of("test", "macro_sb"), macroSb, 1, fx.unpacker, LiftOptions.DEFAULT);
        assertNotNull(rSb);
        IrOp.WriteState ws = assertInstanceOf(IrOp.WriteState.class, rSb.irFunction().body().ops().get(0));
        assertEquals(MacroParamSchema.MacroParamType.INT, rSb.irFunction().params().get(0).type());
        assertInstanceOf(Expr.Binary.class, ws.value());

        ExtractedSpine<TestSource> macroTp = TestPackratArgumentBindings.extractSampleSpine(
                engine, "teleport @s ~$(dx) ~ ~$(dz)", Map.of("dx", "1.5", "dz", "-2.5"), compileSource, 0);
        BrigadierToIrLifter.LiftedSpineIr rTp = lifter.liftExtractedSpine(
                ResourceId.of("test", "macro_tp"), macroTp, 2, fx.unpacker, LiftOptions.DEFAULT);
        assertNotNull(rTp);
        IrOp.Intrinsic tpIntr = assertInstanceOf(IrOp.Intrinsic.class, rTp.irFunction().body().ops().get(0));
        assertEquals(OpRegistry.ENTITY_TELEPORT, tpIntr.desc());
        assertEquals(MacroParamSchema.MacroParamType.DOUBLE, rTp.irFunction().params().get(0).type());
        assertEquals(MacroParamSchema.MacroParamType.DOUBLE, rTp.irFunction().params().get(1).type());
    }

    // ---- 2. Fail-Closed Preservation & Operand-Derived EffectSummary ----

    @Test
    void unrecognizedExecuteModifierFailsClosedPreservingWholeChain() throws CommandSyntaxException {
        String cmd = "execute if stopwatch ns:timer run scoreboard players add @s obj 1";
        ContextChain<TestSource> chain = fx.parsePlain(cmd);
        Object fakeUnbound = new Object();

        Region r = lifter.liftPlainCommand(chain, fakeUnbound, cmd, 10, fx.unpacker, LiftOptions.DEFAULT);
        assertEquals(1, r.size());
        IrOp.Intrinsic intr = assertInstanceOf(IrOp.Intrinsic.class, r.ops().get(0));
        assertEquals(FrontendOps.VANILLA_ACTION, intr.desc());

        VanillaCommandPayload payload = (VanillaCommandPayload) ((Expr.Const) intr.args().get(0)).value();
        assertSame(fakeUnbound, payload.originalUnboundAction());
        assertSame(chain, payload.contextChainOrTemplate(), "Must preserve exact original ContextChain without dropping modifier");
        assertFalse(payload.isTemplate());

        EffectSummary eff = intr.desc().computeEffect(intr.args(), null);
        assertTrue(eff.opaqueWorldBarrier(), "Unrecognized execute modifier must yield OPAQUE_BARRIER");
    }

    @Test
    void versionSpecificExtraNodesAndModdedCommandsFailClosedWithDerivedEffects() throws CommandSyntaxException {
        // MC 1.21.5 `setblock ... replace strict`: falls back preserving exact ContextChain with block-write effect (non-barrier!)
        String strictCmd = "setblock ~ ~-1 ~ minecraft:stone replace strict";
        ContextChain<TestSource> strictChain = fx.parsePlain(strictCmd);
        Region sr = lifter.liftPlainCommand(strictChain, null, strictCmd, 1, fx.unpacker, LiftOptions.DEFAULT);
        IrOp.Intrinsic sIntr = assertInstanceOf(IrOp.Intrinsic.class, sr.ops().get(0));
        assertEquals(FrontendOps.VANILLA_ACTION, sIntr.desc());
        VanillaCommandPayload sp = (VanillaCommandPayload) ((Expr.Const) sIntr.args().get(0)).value();
        assertSame(strictChain, sp.contextChainOrTemplate());
        assertEquals(Boolean.TRUE, ((Expr.Const) sIntr.args().get(1)).value()); // invalidatesBlockCache!
        EffectSummary sEff = sIntr.desc().computeEffect(sIntr.args(), null);
        assertTrue(sEff.writesBlocks());
        assertFalse(sEff.opaqueWorldBarrier(), "setblock must not be a score/storage opaque barrier");
        assertFalse(sEff.scores().writesAnyScore());

        // MC 26.4 `time of minecraft:overworld query daytime` -> fails closed to OPAQUE_BARRIER preserving exact ContextChain!
        String time26 = "time of minecraft:overworld query daytime";
        ContextChain<TestSource> tChain = fx.parsePlain(time26);
        Region tr = lifter.liftPlainCommand(tChain, null, time26, 2, fx.unpacker, LiftOptions.DEFAULT);
        IrOp.Intrinsic tIntr = assertInstanceOf(IrOp.Intrinsic.class, tr.ops().get(0));
        assertEquals(FrontendOps.VANILLA_ACTION, tIntr.desc());
        assertTrue(tIntr.desc().computeEffect(tIntr.args(), null).opaqueWorldBarrier());

        // MC 26.4 `data modify ... compute` -> fails closed!
        String data26 = "data modify storage ns:s k set compute expr1";
        Region dr = lifter.liftPlainCommand(fx.parsePlain(data26), null, data26, 3, fx.unpacker, LiftOptions.DEFAULT);
        assertTrue(containsIntrinsic(dr, FrontendOps.VANILLA_ACTION));

        // Modded command `mymod:zap @e[tag=boss]` -> OPAQUE_BARRIER preserving exact ContextChain & original action!
        String modCmd = "mymod:zap @e[tag=boss]";
        ContextChain<TestSource> modChain = fx.parsePlain(modCmd);
        Object modAction = new Object();
        Region mr = lifter.liftPlainCommand(modChain, modAction, modCmd, 4, fx.unpacker, LiftOptions.DEFAULT);
        IrOp.Intrinsic mIntr = assertInstanceOf(IrOp.Intrinsic.class, mr.ops().get(0));
        assertEquals(FrontendOps.VANILLA_ACTION, mIntr.desc());
        VanillaCommandPayload mp = (VanillaCommandPayload) ((Expr.Const) mIntr.args().get(0)).value();
        assertSame(modAction, mp.originalUnboundAction());
        assertSame(modChain, mp.contextChainOrTemplate());
        assertTrue(mIntr.desc().computeEffect(mIntr.args(), null).opaqueWorldBarrier());

        // Typed summon derives typed spawn EntityEffect (non-barrier!)
        String summonCmd = "summon minecraft:marker ~ ~ ~";
        Region sumR = lifter.liftPlainCommand(fx.parsePlain(summonCmd), null, summonCmd, 5, fx.unpacker, LiftOptions.DEFAULT);
        IrOp.Intrinsic sumIntr = assertInstanceOf(IrOp.Intrinsic.class, sumR.ops().get(0));
        EffectSummary sumEff = sumIntr.desc().computeEffect(sumIntr.args(), null);
        assertFalse(sumEff.opaqueWorldBarrier());
        assertTrue(sumEff.entities().spawnsEntities());
        assertEquals(SelectorPlan.typeBit("minecraft:marker"), sumEff.entities().writeTypeMask());
    }

    @Test
    void liftedExecuteWrapsLeafParticleWithAudioVisualEffectAndTemplateFallback() throws CommandSyntaxException {
        String cmd = "execute as @e[type=armor_stand] at @s run particle minecraft:flame ~ ~1 ~ 0 0 0 0 1";
        Region r = lifter.liftPlainCommand(fx.parsePlain(cmd), null, cmd, 1, fx.unpacker, LiftOptions.DEFAULT);
        IrOp.ForEachEntity fe = assertInstanceOf(IrOp.ForEachEntity.class, r.ops().get(0));
        IrOp.Intrinsic leaf = findIntrinsic(fe.body(), FrontendOps.VANILLA_ACTION);
        assertNotNull(leaf);
        EffectSummary leafEff = leaf.desc().computeEffect(leaf.args(), null);
        assertFalse(leafEff.opaqueWorldBarrier());
        assertFalse(leafEff.scores().writesAnyScore());
        assertFalse(leafEff.entities().spawnsEntities());

        // Pure dynamic tag selector in execute -> Phase 4 IR Filter Pushdown (ForEachEntity + If) wrapping leaf TEMPLATE_ACTION!
        ExtractedSpine<TestSource> macroSpine = TestPackratArgumentBindings.extractSampleSpine(
                engine, "execute as @e[tag=$(t)] run say hello $(name)",
                Map.of("t", "boss", "name", "Alex"), compileSource, 0);
        BrigadierToIrLifter.LiftedSpineIr mr = lifter.liftExtractedSpine(
                ResourceId.of("test", "dyn_exec"), macroSpine, 2, fx.unpacker, LiftOptions.DEFAULT);
        assertNotNull(mr);
        IrOp.ForEachEntity pushedFe = assertInstanceOf(IrOp.ForEachEntity.class, mr.irFunction().body().ops().get(0));
        IrOp.Intrinsic pushedLeaf = findIntrinsic(pushedFe.body(), FrontendOps.TEMPLATE_ACTION);
        assertNotNull(pushedLeaf, "Expected leaf TEMPLATE_ACTION inside IR Filter Pushdown ForEachEntity");
        assertInstanceOf(ParameterizedChainBlueprint.class, ((Expr.Const) pushedLeaf.args().get(0)).value());

        // Non-pushdown multi-entity dynamic selector (limit=2) -> whole-chain TEMPLATE_ACTION preserving ParameterizedChainBlueprint!
        ExtractedSpine<TestSource> limitedSpine = TestPackratArgumentBindings.extractSampleSpine(
                engine, "execute as @e[tag=$(t),limit=2] run say hello $(name)",
                Map.of("t", "boss", "name", "Alex"), compileSource, 0);
        BrigadierToIrLifter.LiftedSpineIr lmr = lifter.liftExtractedSpine(
                ResourceId.of("test", "dyn_exec_limit"), limitedSpine, 3, fx.unpacker, LiftOptions.DEFAULT);
        assertNotNull(lmr);
        IrOp.Intrinsic tIntr = assertInstanceOf(IrOp.Intrinsic.class, lmr.irFunction().body().ops().get(0));
        assertEquals(FrontendOps.TEMPLATE_ACTION, tIntr.desc());
        assertInstanceOf(ParameterizedChainBlueprint.class, ((Expr.Const) tIntr.args().get(0)).value());
    }

    @Test
    void liftFunctionProducesStructuredMacroIrFunctionCompatibleWithEffectAnalyzer() throws CommandSyntaxException {
        ExtractedSpine<TestSource> m1 = TestPackratArgumentBindings.extractSampleSpine(
                engine, "scoreboard players add #cnt obj $(step)", Map.of("step", "2"), compileSource, 0);
        ContextChain<TestSource> p2 = fx.parsePlain("particle minecraft:flame ~ ~1 ~ 0 0 0 0 1");

        BrigadierToIrLifter.LiftedSpineIr lifted = lifter.liftMixedSpineFunction(
                ResourceId.of("demo", "mixed"),
                List.of(
                        new MixedFunctionEntry.DynamicSpine<>(m1, 1),
                        new MixedFunctionEntry.Plain<>(p2, null, "particle minecraft:flame ~ ~1 ~ 0 0 0 0 1", 2)
                ),
                m1.guardPlan().holes(),
                fx.unpacker,
                LiftOptions.DEFAULT
        );
        assertNotNull(lifted);
        IrFunction fn = lifted.irFunction();

        assertEquals(FunctionKind.STRUCTURED_MACRO, fn.kind());
        assertEquals(1, fn.params().size());
        assertEquals("__hole_0", fn.params().get(0).name());
        assertEquals(MacroParamSchema.MacroParamType.INT, fn.params().get(0).type());

        IrPack pack = IrPack.builder().addFunction(fn).build();
        EffectAnalyzer ea = new EffectAnalyzer(pack);
        EffectSummary fnEff = ea.functionEffect(fn.id());
        assertFalse(fnEff.opaqueWorldBarrier(), "Non-barrier particle + scoreboard must remain non-barrier in EffectAnalyzer");
        assertTrue(fnEff.scores().writesAnyScore());
    }

    @Test
    void liftsTpAliasRedirectAndPreservesExactStoreIfLexicalNesting() throws CommandSyntaxException {
        // 1. Plain & macro `tp` alias redirect lift natively to ENTITY_TELEPORT!
        Region tpPlain = lifter.liftPlainCommand(fx.parsePlain("tp @s 1 2 3"), null, "tp @s 1 2 3", 1, fx.unpacker, LiftOptions.DEFAULT);
        IrOp.Intrinsic tpPlainOp = assertInstanceOf(IrOp.Intrinsic.class, tpPlain.ops().get(0));
        assertEquals(OpRegistry.ENTITY_TELEPORT, tpPlainOp.desc());

        ExtractedSpine<TestSource> tpMacroSpine = TestPackratArgumentBindings.extractSampleSpine(
                engine, "tp @s ~$(dx) ~ ~$(dz)", Map.of("dx", "1", "dz", "2"), compileSource, 0);
        Region tpMacro = lifter.liftExtractedSpine(
                ResourceId.of("test", "tp_alias"), tpMacroSpine, 2, fx.unpacker, LiftOptions.DEFAULT).irFunction().body();
        IrOp.Intrinsic tpMacroOp = assertInstanceOf(IrOp.Intrinsic.class, tpMacro.ops().get(0));
        assertEquals(OpRegistry.ENTITY_TELEPORT, tpMacroOp.desc());

        // 2. Lexical nesting: `if ... store ...` nests CaptureResult INSIDE If!
        String ifThenStore = "execute if score @s a matches 1 store result score #r obj run scoreboard players get @s b";
        Region r1 = lifter.liftPlainCommand(fx.parsePlain(ifThenStore), null, ifThenStore, 3, fx.unpacker, LiftOptions.DEFAULT);
        IrOp.If outerIf = assertInstanceOf(IrOp.If.class, r1.ops().get(0));
        assertInstanceOf(IrOp.CaptureResult.class, outerIf.thenBody().ops().get(0));

        // 3. Lexical nesting: `store ... if ...` nests If INSIDE CaptureResult!
        String storeThenIf = "execute store result score #r obj if score @s a matches 1 run scoreboard players get @s b";
        Region r2 = lifter.liftPlainCommand(fx.parsePlain(storeThenIf), null, storeThenIf, 4, fx.unpacker, LiftOptions.DEFAULT);
        IrOp.CaptureResult outerStore = assertInstanceOf(IrOp.CaptureResult.class, r2.ops().get(0));
        assertInstanceOf(IrOp.If.class, outerStore.body().ops().get(0));

        // 4. Terminal conditional without `run`: `execute store result score #r obj if entity @e[tag=foo]`
        String termCond = "execute store result score #r obj if entity @e[tag=foo]";
        Region r3 = lifter.liftPlainCommand(fx.parsePlain(termCond), null, termCond, 5, fx.unpacker, LiftOptions.DEFAULT);
        IrOp.CaptureResult cr = assertInstanceOf(IrOp.CaptureResult.class, r3.ops().get(0));
        IrOp.If termIf = assertInstanceOf(IrOp.If.class, cr.body().ops().get(0));
        assertTrue(termIf.thenBody().isEmpty() && termIf.elseBody().isEmpty());
    }

    @Test
    void liftsKillNativelyToEntityKillIntrinsic() throws Exception {
        TestBrigadierFixture fx = new TestBrigadierFixture();
        BrigadierToIrLifter lifter = new BrigadierToIrLifter();

        // 1. `kill` (no args -> EntityRef.SELF)
        Region rSelf = lifter.liftPlainCommand(fx.parsePlain("kill"), null, "kill", 1, fx.unpacker, LiftOptions.DEFAULT);
        IrOp.Intrinsic selfKill = findIntrinsic(rSelf, OpRegistry.ENTITY_KILL);
        assertNotNull(selfKill, "`kill` must lower natively to OpRegistry.ENTITY_KILL");
        assertEquals(EntityRef.SELF, ((Expr.Const) selfKill.args().get(0)).value());

        // 2. `kill @e[type=minecraft:zombie,tag=foo]` -> EntityRef.SingleSelector
        String selCmd = "kill @e[type=minecraft:zombie,tag=foo]";
        Region rSel = lifter.liftPlainCommand(fx.parsePlain(selCmd), null, selCmd, 2, fx.unpacker, LiftOptions.DEFAULT);
        IrOp.Intrinsic selKill = findIntrinsic(rSel, OpRegistry.ENTITY_KILL);
        assertNotNull(selKill, "`kill <selector>` must lower natively to OpRegistry.ENTITY_KILL");
        EntityRef ref = (EntityRef) ((Expr.Const) selKill.args().get(0)).value();
        assertInstanceOf(EntityRef.SingleSelector.class, ref);
        assertEquals("@e[type=minecraft:zombie,tag=foo]", ((EntityRef.SingleSelector) ref).selector().rawSelector());

        // 3. `execute as @e[tag=victim] run kill @s`
        String execKill = "execute as @e[tag=victim] run kill @s";
        Region rExec = lifter.liftPlainCommand(fx.parsePlain(execKill), null, execKill, 3, fx.unpacker, LiftOptions.DEFAULT);
        assertTrue(containsOp(rExec, IrOp.ForEachEntity.class));
        assertTrue(containsIntrinsic(rExec, OpRegistry.ENTITY_KILL));
    }

    // ---- Helpers ----

    private static boolean containsOp(Region r, Class<? extends IrOp> cls) {
        for (IrOp op : r.ops()) {
            if (cls.isInstance(op)) return true;
            for (Region child : op.childRegions()) {
                if (containsOp(child, cls)) return true;
            }
        }
        return false;
    }

    private static boolean containsIntrinsic(Region r, OpDesc desc) {
        return findIntrinsic(r, desc) != null;
    }

    private static IrOp.Intrinsic findIntrinsic(Region r, OpDesc desc) {
        for (IrOp op : r.ops()) {
            if (op instanceof IrOp.Intrinsic intr && intr.desc().equals(desc)) return intr;
            for (Region child : op.childRegions()) {
                IrOp.Intrinsic found = findIntrinsic(child, desc);
                if (found != null) return found;
            }
        }
        return null;
    }

    private static boolean exprContainsOp(Expr e, OpDesc desc) {
        if (e instanceof Expr.Query q) {
            if (q.desc().equals(desc)) return true;
            for (Expr a : q.args()) if (exprContainsOp(a, desc)) return true;
            return false;
        }
        if (e instanceof Expr.Unary u) return exprContainsOp(u.operand(), desc);
        if (e instanceof Expr.Binary b) return exprContainsOp(b.lhs(), desc) || exprContainsOp(b.rhs(), desc);
        if (e instanceof Expr.InRange ir) return exprContainsOp(ir.value(), desc);
        return false;
    }
}
