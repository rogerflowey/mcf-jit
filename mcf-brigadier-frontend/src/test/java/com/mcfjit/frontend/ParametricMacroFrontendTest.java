package com.mcfjit.frontend;

import com.mcfjit.frontend.TestBrigadierFixture.TestSource;
import com.mcfjit.frontend.lift.BrigadierToIrLifter;
import com.mcfjit.frontend.lift.BrigadierToIrLifter.LiftOptions;
import com.mcfjit.frontend.template.PolymorphicMacroCache;
import com.mcfjit.frontend.template.TemplateCommandParser;
import com.mcfjit.frontend.template.TemplateContextChain;
import com.mcfjit.ir.model.*;
import com.mojang.brigadier.context.CommandContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Layer-1, Layer-2, and Layer-3 frontend tests:
 * <ul>
 *   <li>Layer-1 lifting of parametric {@code $scoreboard}, {@code $data storage/entity}, and {@code $execute store}.</li>
 *   <li>Layer-2 lifting of {@code $function mypack:frames/$(frame)} and {@code $function #mypack:$(tag)} to
 *       {@link Callee.DynamicTarget}.</li>
 *   <li>Layer-3 zero-{@code HashMap}, zero-{@code ContextChain} indexed direct-leaf execution via
 *       {@link TemplateContextChain.BoundTemplate#instantiateLeafContext} with 100% unique arguments
 *       and structural-only {@link PolymorphicMacroCache#lookupOrSpecializeIndexed}.</li>
 * </ul>
 */
final class ParametricMacroFrontendTest {

    private TestBrigadierFixture fx;
    private TemplateCommandParser templateParser;
    private BrigadierToIrLifter lifter;
    private TestSource compileSource;

    @BeforeEach
    void setUp() {
        fx = new TestBrigadierFixture();
        templateParser = new TemplateCommandParser();
        lifter = new BrigadierToIrLifter();
        compileSource = new TestSource("compile", new ArrayList<>());
    }

    private Region liftTemplate(String rawTemplate) {
        TemplateContextChain<TestSource> tc = templateParser
                .parse(fx.dispatcher, rawTemplate, compileSource, fx.unpacker)
                .orElseThrow(() -> new AssertionError("Failed to parse template: " + rawTemplate));
        return lifter.liftTemplateCommand(tc, 1, fx.unpacker, LiftOptions.DEFAULT, new java.util.LinkedHashMap<>());
    }

    @Test
    void liftsDynamicFunctionTargetAndTagToCalleeDynamicTarget() {
        Region r1 = liftTemplate("function mypack:frames/$(frame)");
        assertEquals(1, r1.size());
        IrOp.Call call1 = assertInstanceOf(IrOp.Call.class, r1.ops().get(0));
        Callee.DynamicTarget dt1 = assertInstanceOf(Callee.DynamicTarget.class, call1.target());
        assertFalse(dt1.targetTemplate().isTag());
        assertEquals(List.of("frame"), dt1.targetTemplate().varNames());
        assertEquals("function mypack:frames/$(frame)", dt1.rawFallbackTemplate());

        Region r2 = liftTemplate("function mypack:dispatch/$(id) with storage demo:s args.$(slot)");
        assertEquals(1, r2.size());
        IrOp.Call call2 = assertInstanceOf(IrOp.Call.class, r2.ops().get(0));
        Callee.DynamicTarget dt2 = assertInstanceOf(Callee.DynamicTarget.class, call2.target());
        assertEquals(ResourceId.parse("demo:s"), dt2.argStorageNs());
        assertNotNull(dt2.argStoragePath());
        assertTrue(dt2.argStoragePath().hasDynamicSegments());

        Region r3 = liftTemplate("function #mypack:$(tag)");
        assertEquals(1, r3.size());
        IrOp.Call call3 = assertInstanceOf(IrOp.Call.class, r3.ops().get(0));
        Callee.DynamicTarget dt3 = assertInstanceOf(Callee.DynamicTarget.class, call3.target());
        assertTrue(dt3.targetTemplate().isTag());
        assertEquals(List.of("tag"), dt3.targetTemplate().varNames());
    }

    @Test
    void liftsParametricScoreboardHolderAndDynamicObjective() {
        Region rSet = liftTemplate("scoreboard players set $(holder) $(obj) $(val)");
        assertEquals(1, rSet.size());
        IrOp.Intrinsic setOp = assertInstanceOf(IrOp.Intrinsic.class, rSet.ops().get(0));
        assertEquals(OpRegistry.SCORE_OP_COMPLEX, setOp.desc());
        ScoreSlot setSlot = assertInstanceOf(ScoreSlot.class,
                assertInstanceOf(Expr.Const.class, setOp.args().get(0)).value());
        assertInstanceOf(ScoreHolder.MacroHolder.class, setSlot.holder());
        assertTrue(setSlot.hasDynamicObjective());
        assertEquals("obj", setSlot.objectiveParamName());
        assertFalse(setSlot.isDummy());

        Region rOp = liftTemplate("scoreboard players operation $(a) $(o1) += $(b) $(o2)");
        assertEquals(1, rOp.size());
        IrOp.Intrinsic op = assertInstanceOf(IrOp.Intrinsic.class, rOp.ops().get(0));
        assertEquals(OpRegistry.SCORE_OP_COMPLEX, op.desc());
        ScoreSlot dstSlot = assertInstanceOf(ScoreSlot.class,
                assertInstanceOf(Expr.Const.class, op.args().get(0)).value());
        assertTrue(dstSlot.hasDynamicObjective());
        assertEquals("o1", dstSlot.objectiveParamName());
        assertEquals(ScoreArithKind.ADD.ordinal(),
                assertInstanceOf(Expr.Const.class, op.args().get(1)).value());
        Expr.Load rhs = assertInstanceOf(Expr.Load.class,
                assertInstanceOf(Expr.Const.class, op.args().get(2)).value());
        StateLoc.Score rhsLoc = assertInstanceOf(StateLoc.Score.class, rhs.loc());
        assertTrue(rhsLoc.slot().hasDynamicObjective());
        assertEquals("o2", rhsLoc.slot().objectiveParamName());
    }

    @Test
    void liftsParametricDataStorageDynamicPathAndDynamicNamespaceAndExecuteStore() {
        Region rMod = liftTemplate("data modify storage $(ns) items.$(key) set value 42");
        assertEquals(1, rMod.size());
        IrOp.Intrinsic intr = assertInstanceOf(IrOp.Intrinsic.class, rMod.ops().get(0));
        assertEquals(OpRegistry.STORAGE_ACCESS, intr.desc());
        Expr.Const nsConst = assertInstanceOf(Expr.Const.class, intr.args().get(0));
        assertInstanceOf(ResourceIdTemplate.class, nsConst.value());
        Expr.Const pathConst = assertInstanceOf(Expr.Const.class, intr.args().get(1));
        CompiledPath cp = assertInstanceOf(CompiledPath.class, pathConst.value());
        assertTrue(cp.hasDynamicSegments());

        Region rGet = liftTemplate("data get storage demo:s list[$(i)]");
        assertEquals(1, rGet.size());
        IrOp.Intrinsic getIntr = assertInstanceOf(IrOp.Intrinsic.class, rGet.ops().get(0));
        assertEquals(OpRegistry.STORAGE_ACCESS, getIntr.desc());
        CompiledPath getPath = assertInstanceOf(CompiledPath.class,
                assertInstanceOf(Expr.Const.class, getIntr.args().get(1)).value());
        assertTrue(getPath.hasDynamicSegments());

        Region rStore = liftTemplate("execute store result score $(h) $(obj) run data get storage demo:s map.$(k)");
        assertEquals(1, rStore.size());
        IrOp.CaptureResult cap = assertInstanceOf(IrOp.CaptureResult.class, rStore.ops().get(0));
        StateLoc.Score sink = assertInstanceOf(StateLoc.Score.class, cap.sink());
        assertInstanceOf(ScoreHolder.MacroHolder.class, sink.slot().holder());
        assertTrue(sink.slot().hasDynamicObjective());
        assertEquals("obj", sink.slot().objectiveParamName());
    }

    @Test
    void boundTemplateDirectLeafExecutionHandles200UniqueArgumentsWithZeroHashMap() throws Exception {
        String tpl = "particle minecraft:flame $(x) $(y) $(z) 0 0 0 0 $(count)";
        TemplateContextChain<TestSource> tc = templateParser
                .parse(fx.dispatcher, tpl, compileSource, fx.unpacker)
                .orElseThrow();
        List<String> fnParams = List.of("unused", "x", "y", "z", "count");
        TemplateContextChain.BoundTemplate<TestSource> bound = tc.bindToParams(fnParams);
        assertTrue(bound.isSingleStage());

        List<String> log = new ArrayList<>();
        TestSource runSrc = new TestSource("runner", log);

        for (int i = 0; i < 200; i++) {
            Object[] args = new Object[]{"ignored", (double) i + 0.5, (double) (i * 2), (double) (-i), i + 1};
            CommandContext<TestSource> leafCtx = bound.instantiateLeafContext(runSrc, args, fx.unpacker);
            assertNotNull(leafCtx, "Expected fast direct-leaf context at iteration " + i);
            int res = tc.executableStage().command().run(leafCtx);
            assertEquals(1, res);
        }
        assertEquals(200, log.size());
        assertTrue(log.get(0).contains("count=1"), "log[0]=" + log.get(0));
        assertTrue(log.get(199).contains("count=200"), "log[199]=" + log.get(199));

        // Injection guard: extra tokens in numeric slot fail closed (return null), fallback expands verbatim
        Object[] badArgs = new Object[]{"ignored", "1 2 3", 0.0, 0.0, 1};
        assertNull(bound.instantiateLeafContext(runSrc, badArgs, fx.unpacker),
                "Injection payload in numeric binder must fail closed");
        assertEquals("particle minecraft:flame 1 2 3 0.0 0.0 0 0 0 0 1",
                bound.expandFallbackIndexed(badArgs, String::valueOf));
    }

    @Test
    void polymorphicMacroCacheIndexedKeysStrictlyOnStructuralVariables() throws Exception {
        String tpl = "scoreboard players $(op) $(holder) pts $(amount)";
        Optional<PolymorphicMacroCache<TestSource>> optPoly = PolymorphicMacroCache.createAuto(
                fx.dispatcher, tpl, compileSource, fx.unpacker, templateParser,
                PolymorphicMacroCache.DEFAULT_MAX_ENTRIES);
        assertTrue(optPoly.isPresent());
        PolymorphicMacroCache<TestSource> poly = optPoly.get();
        assertEquals(List.of("op"), poly.structuralVariables(),
                "Only structural keyword $(op) may key PolymorphicMacroCache, never high-cardinality data vars");

        List<String> fnParams = List.of("op", "holder", "amount");
        int[] structSlots = poly.resolveStructuralParamSlots(fnParams);
        assertArrayEquals(new int[]{0}, structSlots);

        List<String> log = new ArrayList<>();
        TestSource src = new TestSource("runner", log);
        for (int i = 0; i < 120; i++) {
            Object[] args = new Object[]{"set", "player_" + i, i * 10};
            Optional<TemplateContextChain<TestSource>> spec =
                    poly.lookupOrSpecializeIndexed(args, structSlots, src, fx.unpacker, "perm2");
            assertTrue(spec.isPresent());
            TemplateContextChain.BoundTemplate<TestSource> bound = spec.get().bindToParams(fnParams);
            CommandContext<TestSource> leaf = bound.instantiateLeafContext(src, args, fx.unpacker);
            assertNotNull(leaf);
            assertEquals(i * 10, spec.get().executableStage().command().run(leaf));
        }
        assertEquals(1, poly.misses(), "120 unique data args with 1 structural op must cause only 1 cache miss!");
        assertEquals(119, poly.hits(), "Remaining 119 calls must be O(1) structural hits!");
        assertEquals(120, log.size());
    }
}
