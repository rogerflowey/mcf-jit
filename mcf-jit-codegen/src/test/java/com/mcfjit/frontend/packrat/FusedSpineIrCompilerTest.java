package com.mcfjit.frontend.packrat;

import com.mcfjit.frontend.ArgSpanKind;
import com.mcfjit.frontend.FrontendOps;
import com.mcfjit.frontend.McArgUnpacker;
import com.mcfjit.frontend.TestBrigadierFixture;
import com.mcfjit.frontend.TestBrigadierFixture.TestCoords;
import com.mcfjit.frontend.TestBrigadierFixture.TestCoordsArg;
import com.mcfjit.frontend.TestBrigadierFixture.TestMcArgUnpacker;
import com.mcfjit.frontend.TestBrigadierFixture.TestNumTag;
import com.mcfjit.frontend.TestBrigadierFixture.TestRot;
import com.mcfjit.frontend.TestBrigadierFixture.TestSource;
import com.mcfjit.frontend.lift.BrigadierToIrLifter;
import com.mcfjit.frontend.lift.OperandEffectDeriver;
import com.mcfjit.frontend.packrat.BrigadierIncrementalMacroEngine.CompiledMacroLine;
import com.mcfjit.frontend.packrat.BrigadierIncrementalMacroEngine.LineEvalResult;
import com.mcfjit.frontend.packrat.brigadier.ArgumentGrammarRegistry;
import com.mcfjit.frontend.packrat.brigadier.CommandTrackedInput;
import com.mcfjit.frontend.packrat.brigadier.ParsedChainResult;
import com.mcfjit.frontend.packrat.brigadier.ProjectedCommandGrammar;
import com.mcfjit.frontend.packrat.core.Atom;
import com.mcfjit.frontend.packrat.core.Dictionary;
import com.mcfjit.frontend.packrat.core.IncrementalParseState;
import com.mcfjit.frontend.packrat.core.NamedRule;
import com.mcfjit.frontend.packrat.core.Rule;
import com.mcfjit.frontend.packrat.core.StringTerms;
import com.mcfjit.frontend.packrat.core.Term;
import com.mcfjit.frontend.packrat.core.TrackedInput;
import com.mcfjit.frontend.packrat.core.TrackingStringReader;
import com.mcfjit.jit.macro.FusedMacroGuardCompiler;
import com.mcfjit.jit.macro.FusedMacroGuardCompiler.LineSpec;
import com.mcfjit.jit.macro.FusedMacroTestCompiler;
import com.mcfjit.jit.macro.FusedMacroTestCompiler.CompiledGuardArtifact;
import com.mcfjit.jit.macro.FusedMacroTestCompiler.CompiledInvokerArtifact;
import com.mcfjit.frontend.packrat.fusion.FusedMacroInvoker;
import com.mcfjit.frontend.packrat.fusion.FusedMacroRuntimeHelper;
import com.mcfjit.jit.macro.IrPhase2Compiler;
import com.mcfjit.frontend.packrat.fusion.ParameterizedChainBlueprint;
import com.mcfjit.frontend.packrat.fusion.SpineGuardSpec;
import com.mcfjit.frontend.packrat.fusion.SpineHoleSpec;
import com.mcfjit.frontend.packrat.fusion.SpineStageExtractor;
import com.mcfjit.frontend.packrat.fusion.SpineStageExtractor.ExtractedSpine;
import com.mcfjit.jit.macro.Tier4FusedMacroFunction;
import com.mcfjit.jit.macro.Tier4FusedMacroLine;
import com.mcfjit.frontend.packrat.grammar.CoordsPackratGrammar;
import com.mcfjit.frontend.packrat.grammar.SnbtPackratGrammar;
import com.mcfjit.frontend.packrat.jit.FirstCharSpaceAnalyzer;
import com.mcfjit.frontend.packrat.jit.PosAnchor;
import com.mcfjit.frontend.packrat.jit.SpineIr;
import com.mcfjit.frontend.packrat.jit.SpineIrBuilder;
import com.mcfjit.frontend.packrat.macro.ExecutionTier;
import com.mcfjit.frontend.packrat.macro.TemplateEditBuilder;
import com.mcfjit.frontend.template.StringTemplateParser;
import com.mcfjit.ir.model.CoordExpr;
import com.mcfjit.ir.model.Expr;
import com.mcfjit.ir.model.IrFunction;
import com.mcfjit.ir.model.IrOp;
import com.mcfjit.ir.model.NbtValue;
import com.mcfjit.ir.model.NbtValueExpr;
import com.mcfjit.ir.model.OpRegistry;
import com.mcfjit.ir.model.Region;
import com.mcfjit.ir.model.ResourceId;
import com.mcfjit.ir.model.StateLoc;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.ParseResults;
import com.mojang.brigadier.arguments.ArgumentType;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.builder.RequiredArgumentBuilder;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.context.ContextChain;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.util.CheckClassAdapter;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.Random;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Comprehensive verification suite for Phase-1/Phase-2 Parse-ASM <-> IR-ASM Fusion
 * ({@code com.mcfjit.frontend.packrat.fusion.*}, {@link BrigadierToIrLifter#liftExtractedSpine},
 * {@link BrigadierToIrLifter#liftExtractedSpineFunction}, and {@link PackratEngineConfig}).
 * <p>
 * Strictly zero {@code net.minecraft.*} imports.
 */
class FusedSpineIrCompilerTest {

    // =========================================================================
    // Phase-2 Test Callbacks & Bytecode Verification Helpers
    // =========================================================================

    private static final class Phase2Capture {
        int callCount;
        Object[] lastHoles;
        IrFunction lastIr;
        long benchSink;
    }

    private static final MethodHandle CAPTURE_PHASE2_MH;
    private static final MethodHandle BENCH_PHASE2_MH;

    static {
        try {
            MethodHandles.Lookup l = MethodHandles.lookup();
            CAPTURE_PHASE2_MH = l.findStatic(
                    FusedSpineIrCompilerTest.class,
                    "capturePhase2",
                    MethodType.methodType(
                            void.class,
                            IrFunction.class,
                            Object.class, Object.class, Object.class,
                            double.class, double.class, double.class,
                            float.class, float.class, int.class,
                            Object[].class
                    )
            );
            BENCH_PHASE2_MH = l.findStatic(
                    FusedSpineIrCompilerTest.class,
                    "benchPhase2",
                    FusedMacroInvoker.PHASE2_METHOD_TYPE
            );
        } catch (ReflectiveOperationException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    private static void capturePhase2(
            IrFunction ir,
            Object execState,
            Object level,
            Object executor,
            double x, double y, double z,
            float yaw, float pitch,
            int ctxFlags,
            Object[] holeArgs
    ) {
        if (execState instanceof Phase2Capture cap) {
            cap.callCount++;
            cap.lastIr = ir;
            cap.lastHoles = holeArgs == null ? null : holeArgs.clone();
        }
    }

    private static void benchPhase2(
            Object execState,
            Object level,
            Object executor,
            double x, double y, double z,
            float yaw, float pitch,
            int ctxFlags,
            Object[] holeArgs
    ) {
        Phase2Capture cap = (Phase2Capture) execState;
        cap.callCount++;
        long acc = cap.benchSink + ctxFlags;
        if (holeArgs != null && holeArgs.length > 0 && holeArgs[0] != null) {
            acc += holeArgs[0].hashCode();
        }
        cap.benchSink = acc;
    }

    private static IrPhase2Compiler capturingPhase2Compiler(List<IrFunction> compiledOut) {
        return FusedMacroTestCompiler.phase2Stub(irFn -> {
            if (compiledOut != null) {
                compiledOut.add(irFn);
            }
            return CAPTURE_PHASE2_MH.bindTo(irFn);
        });
    }

    private static void verifyBytecode(byte[] bytecode, String label) {
        assertNotNull(bytecode, "Bytecode must be non-null for " + label);
        assertTrue(bytecode.length > 0, "Bytecode must be non-empty for " + label);
        StringWriter sw = new StringWriter();
        PrintWriter pw = new PrintWriter(sw);
        CheckClassAdapter.verify(new ClassReader(bytecode), FusedMacroGuardCompiler.class.getClassLoader(), false, pw);
        pw.flush();
        String out = sw.toString().trim();
        assertTrue(out.isEmpty(), "CheckClassAdapter verification failed for " + label + ":\n" + out);
    }

    private static <S> ExtractedSpine<S> extractSampleSpine(
            BrigadierIncrementalMacroEngine<S> engine,
            String templateBody,
            Map<String, String> sampleValues,
            S sampleSource,
            int holeOffset
    ) {
        StringTemplateParser.ParsedTemplate tpl = StringTemplateParser.parse(templateBody);
        TemplateEditBuilder.ExpansionResult exp = TemplateEditBuilder.expandInitial(tpl, sampleValues);
        assertNotNull(exp, "Sample expansion failed for: " + templateBody);

        ProjectedCommandGrammar<S> pg = engine.projectedGrammar();
        Object permKey = engine.unpacker() != null && sampleSource != null
                ? engine.unpacker().permissionCacheKey(sampleSource)
                : null;
        CommandTrackedInput<S> input = new CommandTrackedInput<>(
                exp.expandedText(), sampleSource, permKey, engine.maxRedirectDepth());
        IncrementalParseState<CommandTrackedInput<S>> state = new IncrementalParseState<>(input, true);
        ParsedChainResult<S> parsed = pg.grammar().parse(state);
        assertNotNull(parsed, "Sample parse failed for: " + exp.expandedText());

        SpineIr.SpinePlan plan = SpineIrBuilder.build(
                pg.grammar(), state.trace(), state.memoTable(), exp, engine.config().maxSpineNodes());
        assertNotNull(plan, "SpineIrBuilder returned null for: " + templateBody);

        return SpineStageExtractor.extract(plan, tpl, exp, engine.unpacker(), sampleSource, holeOffset);
    }

    private static boolean containsOp(Region region, Predicate<IrOp> pred) {
        for (IrOp op : region.ops()) {
            if (pred.test(op)) {
                return true;
            }
            for (Region child : op.childRegions()) {
                if (containsOp(child, pred)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static List<IrOp> collectOps(Region region, Predicate<IrOp> pred) {
        List<IrOp> out = new ArrayList<>();
        collectOpsInto(region, pred, out);
        return out;
    }

    private static void collectOpsInto(Region region, Predicate<IrOp> pred, List<IrOp> out) {
        for (IrOp op : region.ops()) {
            if (pred.test(op)) {
                out.add(op);
            }
            for (Region child : op.childRegions()) {
                collectOpsInto(child, pred, out);
            }
        }
    }

    private static NbtValueExpr findFirstNbtExpr(Region region) {
        for (IrOp op : collectOps(region, IrOp.Intrinsic.class::isInstance)) {
            IrOp.Intrinsic intr = (IrOp.Intrinsic) op;
            for (Expr arg : intr.args()) {
                if (arg instanceof Expr.Const c && c.value() instanceof NbtValueExpr nve) {
                    return nve;
                }
            }
        }
        return null;
    }

    private static <S> ContextChain<S> vanillaParse(CommandDispatcher<S> dispatcher, String expanded, S source) {
        ParseResults<S> pr = dispatcher.parse(expanded, source);
        if (pr.getReader().canRead() || !pr.getExceptions().isEmpty()) {
            return null;
        }
        return ContextChain.tryFlatten(pr.getContext().build(expanded)).orElse(null);
    }

    private static String buildFiftyKeySnbtTemplate() {
        StringBuilder sb = new StringBuilder("data merge storage ns:db {");
        for (int k = 0; k < 49; k++) {
            sb.append('k').append(k).append(':').append(k).append(',');
        }
        sb.append("hot:$(v)}");
        return sb.toString();
    }

    private static String expandForOracle(
            StringTemplateParser.ParsedTemplate tpl,
            Map<String, Object> args,
            McArgUnpacker unpacker
    ) {
        List<String> vars = tpl.variables();
        List<String> segs = tpl.segments();
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < vars.size(); i++) {
            sb.append(segs.get(i));
            Object raw = args.get(vars.get(i));
            if (raw == null) {
                return null;
            }
            sb.append(unpacker != null ? unpacker.stringifyVanillaTag(raw) : String.valueOf(raw));
        }
        sb.append(segs.get(vars.size()));
        return sb.toString();
    }

    // =========================================================================
    // 1. CheckClassAdapter.verify on Mode-1, Mode-2, and Multi-Line Guard+Invoker
    // =========================================================================

    @Test
    void checkClassAdapterVerifiesMode1Mode2AndMultiLineGuardAndInvokerBytecode() {
        TestBrigadierFixture fx = new TestBrigadierFixture();
        BrigadierIncrementalMacroEngine<TestSource> engine = BrigadierIncrementalMacroEngine.create(
                fx.dispatcher, TestPackratArgumentBindings.createFixtureRegistry(fx), fx.unpacker);
        TestSource src = new TestSource("verify", new ArrayList<>());
        MethodHandle stubPhase2 = CAPTURE_PHASE2_MH.bindTo(null);

        // 1a. Mode-1 Zero-Stringify: structural scoreboard macro
        String sbTpl = "execute as @e[type=armor_stand] run scoreboard players $(op) @s pts $(val)";
        ExtractedSpine<TestSource> sbEx = extractSampleSpine(
                engine, sbTpl, Map.of("op", "add", "val", "10"), src, 0);
        assertNotNull(sbEx);
        assertTrue(sbEx.guardPlan().supportsZeroStringifyFastPath(),
                "Expected Mode-1 zero-stringify for structural scoreboard macro");

        LineSpec sbSpec = LineSpec.identity(sbEx.template(), sbEx.guardPlan());
        CompiledGuardArtifact<TestSource> sbGuard =
                FusedMacroTestCompiler.compileGuard(sbSpec, fx.unpacker, engine.maxRedirectDepth());
        CompiledInvokerArtifact<TestSource> sbInvoker =
                FusedMacroTestCompiler.compileInvoker(sbSpec, stubPhase2, fx.unpacker, engine.maxRedirectDepth());
        verifyBytecode(sbGuard.bytecode(), "Mode-1 Scoreboard FusedMacroGuard");
        verifyBytecode(sbInvoker.bytecode(), "Mode-1 Scoreboard FusedMacroInvoker");
        assertTrue(sbGuard.guard().getClass().isHidden());
        assertTrue(sbInvoker.invoker().getClass().isHidden());
        assertTrue(sbGuard.allLinesZeroStringify());
        assertTrue(sbInvoker.allLinesZeroStringify());
        assertEquals(1, sbGuard.totalHoles());

        // 1b. Mode-1 Zero-Stringify: 50-key partially-static SNBT
        String snbtTpl = buildFiftyKeySnbtTemplate();
        ExtractedSpine<TestSource> snbtEx = extractSampleSpine(
                engine, snbtTpl, Map.of("v", "42"), src, 0);
        assertNotNull(snbtEx);
        assertTrue(snbtEx.guardPlan().supportsZeroStringifyFastPath(),
                "Expected Mode-1 zero-stringify for 50-key SNBT with numeric $(v)");

        LineSpec snbtSpec = LineSpec.identity(snbtEx.template(), snbtEx.guardPlan());
        CompiledGuardArtifact<TestSource> snbtGuard =
                FusedMacroTestCompiler.compileGuard(snbtSpec, fx.unpacker, engine.maxRedirectDepth());
        CompiledInvokerArtifact<TestSource> snbtInvoker =
                FusedMacroTestCompiler.compileInvoker(snbtSpec, stubPhase2, fx.unpacker, engine.maxRedirectDepth());
        verifyBytecode(snbtGuard.bytecode(), "Mode-1 50-key SNBT FusedMacroGuard");
        verifyBytecode(snbtInvoker.bytecode(), "Mode-1 50-key SNBT FusedMacroInvoker");
        assertTrue(snbtGuard.allLinesZeroStringify());
        assertTrue(snbtInvoker.allLinesZeroStringify());

        // 1c. Mode-1 Zero-Stringify with 0 holes: hybrid `execute $(mod) @e[...] run say hello`
        String hybridTpl = "execute $(mod) @e[type=armor_stand] run say hello";
        ExtractedSpine<TestSource> hybridEx = extractSampleSpine(
                engine, hybridTpl, Map.of("mod", "as"), src, 0);
        assertNotNull(hybridEx);
        assertTrue(hybridEx.guardPlan().supportsZeroStringifyFastPath());
        assertEquals(0, hybridEx.guardPlan().holes().size());
        LineSpec hybridSpec = LineSpec.identity(hybridEx.template(), hybridEx.guardPlan());
        CompiledGuardArtifact<TestSource> hybridGuard =
                FusedMacroTestCompiler.compileGuard(hybridSpec, fx.unpacker, engine.maxRedirectDepth());
        CompiledInvokerArtifact<TestSource> hybridInvoker =
                FusedMacroTestCompiler.compileInvoker(hybridSpec, stubPhase2, fx.unpacker, engine.maxRedirectDepth());
        verifyBytecode(hybridGuard.bytecode(), "Mode-1 Zero-Hole Hybrid FusedMacroGuard");
        verifyBytecode(hybridInvoker.bytecode(), "Mode-1 Zero-Hole Hybrid FusedMacroInvoker");
        assertEquals(0, hybridInvoker.totalHoles());

        // 1d. Mode-1 Zero-Stringify: `tp @s $(x) $(y) $(z)` & `tp @s ~$(dx) ~ ~$(dz)` & `rotate @s $(yaw) $(pitch)`
        // (via grammar-agnostic TemplateInvariantFrontier + FirstCharRule Mode-1 boundary guards!)
        String tpTpl = "tp @s $(x) $(y) $(z)";
        ExtractedSpine<TestSource> tpEx = extractSampleSpine(
                engine, tpTpl, Map.of("x", "10", "y", "64", "z", "-5"), src, 0);
        assertNotNull(tpEx);
        assertTrue(tpEx.guardPlan().supportsZeroStringifyFastPath(),
                "Expected Mode-1 zero-stringify for `tp @s $(x) $(y) $(z)`");
        LineSpec tpSpec = LineSpec.identity(tpEx.template(), tpEx.guardPlan());
        CompiledGuardArtifact<TestSource> tpGuard =
                FusedMacroTestCompiler.compileGuard(tpSpec, fx.unpacker, engine.maxRedirectDepth());
        CompiledInvokerArtifact<TestSource> tpInvoker =
                FusedMacroTestCompiler.compileInvoker(tpSpec, stubPhase2, fx.unpacker, engine.maxRedirectDepth());
        verifyBytecode(tpGuard.bytecode(), "Mode-1 Unprefixed Coords FusedMacroGuard");
        verifyBytecode(tpInvoker.bytecode(), "Mode-1 Unprefixed Coords FusedMacroInvoker");
        assertTrue(tpGuard.allLinesZeroStringify());
        assertTrue(tpInvoker.allLinesZeroStringify());
        assertEquals(3, tpInvoker.totalHoles());

        String tpPreTpl = "tp @s ~$(dx) ~ ~$(dz)";
        ExtractedSpine<TestSource> tpPreEx = extractSampleSpine(
                engine, tpPreTpl, Map.of("dx", "5", "dz", "-3"), src, 0);
        assertNotNull(tpPreEx);
        assertTrue(tpPreEx.guardPlan().supportsZeroStringifyFastPath(),
                "Expected Mode-1 zero-stringify for `tp @s ~$(dx) ~ ~$(dz)`");
        LineSpec tpPreSpec = LineSpec.identity(tpPreEx.template(), tpPreEx.guardPlan());
        verifyBytecode(
                FusedMacroTestCompiler.compileInvoker(tpPreSpec, stubPhase2, fx.unpacker, engine.maxRedirectDepth()).bytecode(),
                "Mode-1 Prefixed Coords FusedMacroInvoker");

        // 1e. Phase 1 Mode-1 Localized EarlierUsableArgGuard: `tp $(target) $(x) $(y) $(z)` now stays in Mode-1!
        String tpDynTargetTpl = "tp $(target) $(x) $(y) $(z)";
        ExtractedSpine<TestSource> tpDynTargetEx = extractSampleSpine(
                engine, tpDynTargetTpl, Map.of("target", "@s", "x", "10", "y", "64", "z", "-5"), src, 0);
        assertNotNull(tpDynTargetEx);
        assertTrue(tpDynTargetEx.guardPlan().supportsZeroStringifyFastPath(),
                "Phase 1: localized EarlierUsableArgGuard MUST keep `tp $(target) $(x) $(y) $(z)` in Mode-1");
        assertTrue(tpDynTargetEx.guardPlan().guards().stream()
                        .anyMatch(g -> g instanceof SpineGuardSpec.EarlierUsableArgGuard e && e.localSpan() != null),
                "Expected localized EarlierUsableArgGuard with non-null LocalSpanSpec");
        LineSpec tpDynTargetSpec = LineSpec.identity(tpDynTargetEx.template(), tpDynTargetEx.guardPlan());
        CompiledGuardArtifact<TestSource> tpDynGuard =
                FusedMacroTestCompiler.compileGuard(tpDynTargetSpec, fx.unpacker, engine.maxRedirectDepth());
        CompiledInvokerArtifact<TestSource> tpDynInvoker =
                FusedMacroTestCompiler.compileInvoker(tpDynTargetSpec, stubPhase2, fx.unpacker, engine.maxRedirectDepth());
        verifyBytecode(tpDynGuard.bytecode(), "Mode-1 Localized EarlierUsableArgGuard FusedMacroGuard");
        verifyBytecode(tpDynInvoker.bytecode(), "Mode-1 Localized EarlierUsableArgGuard FusedMacroInvoker");
        assertTrue(tpDynGuard.allLinesZeroStringify());
        assertTrue(tpDynInvoker.allLinesZeroStringify());
        assertEquals(4, tpDynInvoker.totalHoles());

        // Also explicitly verify Mode-2 Anchored ASM bytecode via an unlocalized (forced Mode-2) LineGuardPlan!
        SpineGuardSpec.LineGuardPlan forcedMode2Plan = new SpineGuardSpec.LineGuardPlan(
                tpDynTargetEx.guardPlan().guards(),
                tpDynTargetEx.guardPlan().holes(),
                tpDynTargetEx.guardPlan().finalEndAnchor(),
                tpDynTargetEx.guardPlan().requireFullConsumption(),
                false
        );
        LineSpec tpMode2Spec = LineSpec.identity(tpDynTargetEx.template(), forcedMode2Plan);
        CompiledGuardArtifact<TestSource> tpMode2Guard =
                FusedMacroTestCompiler.compileGuard(tpMode2Spec, fx.unpacker, engine.maxRedirectDepth());
        CompiledInvokerArtifact<TestSource> tpMode2Invoker =
                FusedMacroTestCompiler.compileInvoker(tpMode2Spec, stubPhase2, fx.unpacker, engine.maxRedirectDepth());
        verifyBytecode(tpMode2Guard.bytecode(), "Mode-2 Anchored Dynamic-Target Coords FusedMacroGuard");
        verifyBytecode(tpMode2Invoker.bytecode(), "Mode-2 Anchored Dynamic-Target Coords FusedMacroInvoker");
        assertFalse(tpMode2Guard.allLinesZeroStringify());
        assertFalse(tpMode2Invoker.allLinesZeroStringify());
        assertEquals(4, tpMode2Invoker.totalHoles());

        // 1f. Multi-line atomic (mixed Mode-1 + Mode-2 lines!)
        List<String> fnParams = List.of("op", "val", "target", "x", "y", "z", "v");
        ExtractedSpine<TestSource> l0 = extractSampleSpine(
                engine, sbTpl, Map.of("op", "add", "val", "10"), src, 0);
        ExtractedSpine<TestSource> l1 = extractSampleSpine(
                engine, tpDynTargetTpl, Map.of("target", "@s", "x", "10", "y", "64", "z", "-5"),
                src, l0.guardPlan().holes().size());
        ExtractedSpine<TestSource> l2 = extractSampleSpine(
                engine, snbtTpl, Map.of("v", "42"), src,
                l0.guardPlan().holes().size() + l1.guardPlan().holes().size());
        SpineGuardSpec.LineGuardPlan l1ForcedMode2 = new SpineGuardSpec.LineGuardPlan(
                l1.guardPlan().guards(),
                l1.guardPlan().holes(),
                l1.guardPlan().finalEndAnchor(),
                l1.guardPlan().requireFullConsumption(),
                false
        );
        List<LineSpec> multiSpecs = List.of(
                LineSpec.mappedToParams(l0.template(), l0.guardPlan(), fnParams),
                LineSpec.mappedToParams(l1.template(), l1ForcedMode2, fnParams),
                LineSpec.mappedToParams(l2.template(), l2.guardPlan(), fnParams)
        );
        CompiledGuardArtifact<TestSource> multiGuard =
                FusedMacroTestCompiler.compileMultiLineGuard(multiSpecs, fx.unpacker, engine.maxRedirectDepth());
        CompiledInvokerArtifact<TestSource> multiInvoker =
                FusedMacroTestCompiler.compileMultiLineInvoker(multiSpecs, stubPhase2, fx.unpacker, engine.maxRedirectDepth());
        verifyBytecode(multiGuard.bytecode(), "Multi-Line Mixed Mode-1+Mode-2 FusedMacroGuard");
        verifyBytecode(multiInvoker.bytecode(), "Multi-Line Mixed Mode-1+Mode-2 FusedMacroInvoker");
        assertTrue(multiGuard.guard().getClass().isHidden());
        assertTrue(multiInvoker.invoker().getClass().isHidden());
        assertFalse(multiGuard.allLinesZeroStringify());
        assertEquals(6, multiGuard.totalHoles());
        assertEquals(6, multiInvoker.totalHoles());
    }

    // =========================================================================
    // 2. Structural Macro: execute + scoreboard players $(op) ... $(val)
    // =========================================================================

    @Test
    void structuralScoreboardMacroMode1PolymorphicDirectUnboxingAndAdversarialDeopts() {
        TestBrigadierFixture fx = new TestBrigadierFixture();
        // Also add a permission-gated & range-bounded scoreboard-like command for permission + range checks
        final class PermSrc {
            final int level;
            final List<String> log = new ArrayList<>();
            PermSrc(int level) { this.level = level; }
        }
        CommandDispatcher<PermSrc> permDisp = new CommandDispatcher<>();
        permDisp.register(LiteralArgumentBuilder.<PermSrc>literal("scoreboard")
                .requires(s -> s.level >= 2)
                .then(LiteralArgumentBuilder.<PermSrc>literal("players")
                        .then(LiteralArgumentBuilder.<PermSrc>literal("set")
                                .then(RequiredArgumentBuilder.<PermSrc, TestBrigadierFixture.TestScoreHolder>argument(
                                                "targets", new TestBrigadierFixture.TestScoreHolderArg())
                                        .then(RequiredArgumentBuilder.<PermSrc, String>argument(
                                                        "objective", StringArgumentType.word())
                                                .then(RequiredArgumentBuilder.<PermSrc, Integer>argument(
                                                                "score", IntegerArgumentType.integer(-100, 100))
                                                        .executes(c -> IntegerArgumentType.getInteger(c, "score"))))))));

        BrigadierIncrementalMacroEngine<TestSource> engine = BrigadierIncrementalMacroEngine.create(
                fx.dispatcher, TestPackratArgumentBindings.createFixtureRegistry(fx), fx.unpacker);
        TestSource src = new TestSource("runner", new ArrayList<>());
        String tplBody = "execute as @e[type=armor_stand] run scoreboard players $(op) @s pts $(val)";

        // 2a. Verify IR lifting structure for "add", "set", "remove"
        for (String op : List.of("add", "set", "remove")) {
            ExtractedSpine<TestSource> extracted = extractSampleSpine(
                    engine, tplBody, Map.of("op", op, "val", "7"), src, 0);
            assertNotNull(extracted, "Extraction failed for op=" + op);
            assertTrue(extracted.guardPlan().supportsZeroStringifyFastPath(),
                    "Expected Mode-1 zero-stringify for op=" + op);
            assertEquals(1, extracted.guardPlan().holes().size());
            assertEquals(SpineHoleSpec.HoleKind.INT, extracted.guardPlan().holes().getFirst().kind());

            BrigadierToIrLifter.LiftedSpineIr lifted = new BrigadierToIrLifter().liftExtractedSpine(
                    new ResourceId("test", "sb_" + op), extracted, 1, fx.unpacker,
                    BrigadierToIrLifter.LiftOptions.DEFAULT);
            assertNotNull(lifted, "IR lift failed for op=" + op);
            assertTrue(lifted.fullyNative(), "Expected fullyNative IR for op=" + op);
            assertTrue(lifted.hasAnyLiftedOp());
            assertTrue(containsOp(lifted.irFunction().body(), IrOp.ForEachEntity.class::isInstance),
                    "Expected ForEachEntity in lifted IR for op=" + op);
            assertTrue(containsOp(lifted.irFunction().body(),
                    o -> o instanceof IrOp.WriteState ws && ws.target() instanceof StateLoc.Score),
                    "Expected StateLoc.Score WriteState in lifted IR for op=" + op);
        }

        // 2b. End-to-end polymorphic promotion across "add", "set", "remove" via Tier4FusedMacroLine
        List<IrFunction> compiledIrs = new ArrayList<>();
        Tier4FusedMacroLine<TestSource> tier4 = new Tier4FusedMacroLine<>(
                engine,
                StringTemplateParser.parse(tplBody),
                List.of("op", "val"),
                BrigadierToIrLifter.LiftOptions.DEFAULT,
                capturingPhase2Compiler(compiledIrs)
        );
        Phase2Capture cap = new Phase2Capture();

        // Warm up all 3 polymorphic shapes (promotionThreshold=2)
        for (String op : List.of("add", "set", "remove")) {
            for (int i = 1; i <= 2; i++) {
                Object[] raw = {op, i};
                assertFalse(tier4.tryExecuteFused(src, raw, cap, null, null, 0, 0, 0, 0, 0, 0));
                LineEvalResult<TestSource> fb = tier4.evaluateAndLearnFallback(src, raw, Map.of("op", op, "val", i));
                assertTrue(fb.succeeded());
            }
        }
        assertEquals(3, tier4.stats().compiledTier4Shapes());
        assertEquals(3, tier4.stats().compiledZeroStringifyShapes());
        assertEquals(3, compiledIrs.size());
        assertEquals(0, cap.callCount);

        // Direct Integer, TestNumTag, and String unboxing across all 3 shapes!
        Object[][] validCases = {
                {"add", Integer.valueOf(42), 42},
                {"set", new TestNumTag(-17), -17},
                {"remove", "99", 99},
                {"add", Integer.valueOf(0), 0},
                {"set", Integer.valueOf(Integer.MAX_VALUE), Integer.MAX_VALUE},
                {"remove", Integer.valueOf(Integer.MIN_VALUE), Integer.MIN_VALUE}
        };
        for (Object[] tc : validCases) {
            int before = cap.callCount;
            assertTrue(tier4.tryExecuteFused(
                    src, new Object[]{tc[0], tc[1]}, cap, null, null, 0, 0, 0, 0, 0, 0),
                    "Expected Tier-4 hit for " + Arrays.toString(tc));
            assertEquals(before + 1, cap.callCount);
            assertArrayEquals(new Object[]{tc[2]}, cap.lastHoles);
        }

        // Clean zero-side-effect deopts on adversarial injections, overflow, unknown op, missing var!
        Object[][] deoptCases = {
                {"add", "5 run say hi"},
                {"add extra", 5},
                {"set", "2147483648"},     // int32 overflow
                {"set", "-2147483649"},    // int32 underflow
                {"set", "12.5"},           // non-integer
                {"set", ""},               // empty string
                {"set", null},             // missing variable
                {null, 10},                // missing op
                {"get", 10},               // unpromoted op
                {"add", " 5"},             // leading whitespace
                {"add", "5 "}              // trailing whitespace
        };
        int callsBeforeDeopts = cap.callCount;
        for (Object[] bad : deoptCases) {
            assertFalse(tier4.tryExecuteFused(src, bad, cap, null, null, 0, 0, 0, 0, 0, 0),
                    "Expected clean deopt for " + Arrays.toString(bad));
        }
        assertEquals(callsBeforeDeopts, cap.callCount,
                "Deopts MUST NOT invoke Phase-2 (zero side effects)");

        // 2c. Bounded range (-100..100) AND canUse(source) permission denial deopts!
        BrigadierIncrementalMacroEngine<PermSrc> permEngine = BrigadierIncrementalMacroEngine.create(
                permDisp, TestPackratArgumentBindings.createFixtureRegistry(fx), fx.unpacker);
        Tier4FusedMacroLine<PermSrc> permTier4 = new Tier4FusedMacroLine<>(
                permEngine,
                StringTemplateParser.parse("scoreboard players set @s pts $(val)"),
                List.of("val"),
                BrigadierToIrLifter.LiftOptions.DEFAULT,
                capturingPhase2Compiler(null)
        );
        PermSrc opSrc = new PermSrc(2);
        PermSrc guestSrc = new PermSrc(0);
        for (int i = 1; i <= 2; i++) {
            assertTrue(permTier4.evaluateAndLearnFallback(opSrc, new Object[]{i}, Map.of("val", i)).succeeded());
        }
        assertEquals(1, permTier4.stats().compiledZeroStringifyShapes());

        Phase2Capture permCap = new Phase2Capture();
        assertTrue(permTier4.tryExecuteFused(opSrc, new Object[]{100}, permCap, null, null, 0, 0, 0, 0, 0, 0));
        assertEquals(1, permCap.callCount);
        assertArrayEquals(new Object[]{100}, permCap.lastHoles);

        // Out-of-range (101 and -101) -> clean deopt
        assertFalse(permTier4.tryExecuteFused(opSrc, new Object[]{101}, permCap, null, null, 0, 0, 0, 0, 0, 0));
        assertFalse(permTier4.tryExecuteFused(opSrc, new Object[]{-101}, permCap, null, null, 0, 0, 0, 0, 0, 0));
        // Permission denial (guestSrc level=0, coarse permKey == null!) -> clean deopt!
        assertFalse(permTier4.tryExecuteFused(guestSrc, new Object[]{50}, permCap, null, null, 0, 0, 0, 0, 0, 0));
        assertEquals(1, permCap.callCount, "Range violations and permission denials MUST NOT invoke Phase-2");
    }

    // =========================================================================
    // 3. 50-Key Partially-Static SNBT (`NbtValueExpr.MacroTemplateCompound` + Mode-1 NBT_NUMBER)
    // =========================================================================

    @Test
    void fiftyKeyPartiallyStaticSnbtLiftsMacroTemplateCompoundAndUsesMode1NbtNumberFastPath() {
        TestBrigadierFixture fx = new TestBrigadierFixture();
        BrigadierIncrementalMacroEngine<TestSource> engine = BrigadierIncrementalMacroEngine.create(
                fx.dispatcher, TestPackratArgumentBindings.createFixtureRegistry(fx), fx.unpacker);
        TestSource src = new TestSource("runner", new ArrayList<>());
        String snbtTpl = buildFiftyKeySnbtTemplate();

        // 3a. Verify SpineStageExtractor + BrigadierToIrLifter produce MacroTemplateCompound(49 Literals + 1 MacroParam)
        ExtractedSpine<TestSource> extracted = extractSampleSpine(engine, snbtTpl, Map.of("v", "10"), src, 0);
        assertNotNull(extracted);
        assertTrue(extracted.guardPlan().supportsZeroStringifyFastPath(),
                "50-key SNBT with numeric $(v) MUST qualify for Mode-1 Zero-Stringify");
        assertEquals(1, extracted.guardPlan().holes().size());
        assertEquals(SpineHoleSpec.HoleKind.NBT_NUMBER, extracted.guardPlan().holes().getFirst().kind());
        assertEquals("__hole_0", extracted.guardPlan().holes().getFirst().syntheticParamName());

        BrigadierToIrLifter.LiftedSpineIr lifted = new BrigadierToIrLifter().liftExtractedSpine(
                new ResourceId("test", "snbt50"), extracted, 1, fx.unpacker,
                BrigadierToIrLifter.LiftOptions.DEFAULT);
        assertNotNull(lifted);
        assertTrue(lifted.fullyNative());
        assertTrue(lifted.hasAnyLiftedOp());

        // Find the MacroTemplateCompound embedded in the lifted STORAGE_OP Intrinsic
        NbtValueExpr.MacroTemplateCompound foundCompound = null;
        for (IrOp op : collectOps(lifted.irFunction().body(), IrOp.Intrinsic.class::isInstance)) {
            IrOp.Intrinsic intr = (IrOp.Intrinsic) op;
            for (Expr arg : intr.args()) {
                if (arg instanceof Expr.Const c && c.value() instanceof NbtValueExpr.MacroTemplateCompound mtc) {
                    foundCompound = mtc;
                }
            }
        }
        assertNotNull(foundCompound, "Expected NbtValueExpr.MacroTemplateCompound in lifted IR");
        assertEquals(50, foundCompound.entries().size());
        int frozenLiterals = 0;
        for (int k = 0; k < 49; k++) {
            NbtValueExpr entry = foundCompound.entries().get("k" + k);
            assertInstanceOf(NbtValueExpr.Literal.class, entry, "Expected frozen Literal for k" + k);
            assertEquals(new NbtValue.NbtInt(k), ((NbtValueExpr.Literal) entry).value());
            frozenLiterals++;
        }
        assertEquals(49, frozenLiterals);
        NbtValueExpr hotExpr = foundCompound.entries().get("hot");
        assertInstanceOf(NbtValueExpr.MacroParam.class, hotExpr);
        assertEquals("__hole_0", ((NbtValueExpr.MacroParam) hotExpr).paramName());

        // 3b. End-to-end Tier4FusedMacroLine: Mode-1 fast path for Integer/Double/String numbers + clean deopt on shape switches
        Tier4FusedMacroLine<TestSource> tier4 = new Tier4FusedMacroLine<>(
                engine,
                StringTemplateParser.parse(snbtTpl),
                List.of("v"),
                BrigadierToIrLifter.LiftOptions.DEFAULT,
                capturingPhase2Compiler(null)
        );
        for (int i = 1; i <= 2; i++) {
            assertTrue(tier4.evaluateAndLearnFallback(src, new Object[]{i}, Map.of("v", i)).succeeded());
        }
        assertEquals(1, tier4.stats().compiledTier4Shapes());
        assertEquals(1, tier4.stats().compiledZeroStringifyShapes());

        Phase2Capture cap = new Phase2Capture();
        Object[][] numberCases = {
                {Integer.valueOf(42), new NbtValue.NbtInt(42)},
                {Double.valueOf(3.5), new NbtValue.NbtDouble(3.5)},
                {Double.valueOf(5.0), new NbtValue.NbtInt(5)}, // Vanilla DecimalFormat("#") parity
                {new TestNumTag(-12), new NbtValue.NbtInt(-12)},
                {"123", new NbtValue.NbtInt(123)},
                {"-7.25", new NbtValue.NbtDouble(-7.25)},
                {"12.5f", new NbtValue.NbtFloat(12.5f)},
                {"99L", new NbtValue.NbtLong(99L)},
                {"true", new NbtValue.NbtByte((byte) 1)},
                {Boolean.FALSE, new NbtValue.NbtByte((byte) 0)}
        };
        for (Object[] tc : numberCases) {
            int before = cap.callCount;
            assertTrue(tier4.tryExecuteFused(src, new Object[]{tc[0]}, cap, null, null, 0, 0, 0, 0, 0, 0),
                    "Expected Mode-1 NBT_NUMBER hit for " + tc[0]);
            assertEquals(before + 1, cap.callCount);
            assertArrayEquals(new Object[]{tc[1]}, cap.lastHoles);
        }

        // Clean zero-side-effect deopts when $(v) changes type or injects extra SNBT keys/whitespace
        Object[] deoptValues = {
                "{nested:1}",
                "42, injected:1",
                "[1,2,3]",
                "\"hello\"",
                " 42",
                "42 ",
                "42} bad",
                "",
                null
        };
        int callsBefore = cap.callCount;
        for (Object bad : deoptValues) {
            assertFalse(tier4.tryExecuteFused(src, new Object[]{bad}, cap, null, null, 0, 0, 0, 0, 0, 0),
                    "Expected clean deopt for v=" + bad);
        }
        assertEquals(callsBefore, cap.callCount, "Deopts MUST NOT invoke Phase-2");

        // Verify fallback handles "{nested:1}" and "42, injected:1" identically to Vanilla
        for (String validNonNum : List.of("{nested:1}", "42, injected:1")) {
            LineEvalResult<TestSource> fb = tier4.evaluateAndLearnFallback(
                    src, new Object[]{validNonNum}, Map.of("v", validNonNum));
            assertTrue(fb.succeeded(), "Fallback MUST succeed for valid SNBT v=" + validNonNum);
            assertNotNull(vanillaParse(fx.dispatcher, fb.expandedText(), src));
        }
    }

    // =========================================================================
    // 4. Prefixed & Unprefixed Coordinates + Rotation, Relativity Flip, centerCorrect, intCoords, Polymorphism
    // =========================================================================

    @Test
    void coordinatesAndRotationNativeLiftRelativityFlipCenterCorrectIntCoordsAndPolymorphicShapes() {
        TestBrigadierFixture fx = new TestBrigadierFixture();
        // Register two extra test commands on a custom dispatcher using dedicated coords args for centerCorrect & intCoords
        TestCoordsArg centeredCoordsArg = new TestCoordsArg();
        TestCoordsArg intBlockPosArg = new TestCoordsArg();
        fx.dispatcher.register(LiteralArgumentBuilder.<TestSource>literal("tp_centered")
                .then(RequiredArgumentBuilder.<TestSource, TestCoords>argument("location", centeredCoordsArg)
                        .executes(c -> 1)));
        fx.dispatcher.register(LiteralArgumentBuilder.<TestSource>literal("setblock_int")
                .then(RequiredArgumentBuilder.<TestSource, TestCoords>argument("pos", intBlockPosArg)
                        .executes(c -> 1)));

        McArgUnpacker customUnpacker = new McArgUnpacker() {
            private final TestMcArgUnpacker d = fx.unpacker;
            @Override public ArgSpanKind classifyArgumentType(ArgumentType<?> t) { return d.classifyArgumentType(t); }
            @Override public boolean isRotationArgumentType(ArgumentType<?> t) { return d.isRotationArgumentType(t); }
            @Override public boolean isCompoundTagOnlyType(ArgumentType<?> t) { return d.isCompoundTagOnlyType(t); }
            @Override public boolean requiresCenterCorrect(ArgumentType<?> t) { return t == centeredCoordsArg; }
            @Override public boolean isIntCoordsArgumentType(ArgumentType<?> t) { return t == intBlockPosArg; }
            @Override public CoordExpr unpackCoordinates(Object v) { return d.unpackCoordinates(v); }
            @Override public com.mcfjit.ir.model.RotExpr unpackRotation(Object v) { return d.unpackRotation(v); }
            @Override public com.mcfjit.ir.model.SelectorPlan unpackEntitySelector(Object v) { return d.unpackEntitySelector(v); }
            @Override public com.mcfjit.ir.model.ScoreHolder unpackScoreHolders(Object v) { return d.unpackScoreHolders(v); }
            @Override public com.mcfjit.ir.model.ScoreRange unpackIntRange(Object v) { return d.unpackIntRange(v); }
            @Override public NbtValue unpackNbtTag(Object v) { return d.unpackNbtTag(v); }
            @Override public com.mcfjit.ir.model.CompiledPath unpackNbtPath(Object v) { return d.unpackNbtPath(v); }
            @Override public com.mcfjit.ir.model.BlockMatcher unpackBlockMatcher(Object v) { return d.unpackBlockMatcher(v); }
            @Override public ResourceId unpackResourceId(Object v) { return d.unpackResourceId(v); }
            @Override public int unpackSwizzle(Object v) { return d.unpackSwizzle(v); }
            @Override public com.mcfjit.ir.model.ScoreArithKind unpackScoreOp(Object v) { return d.unpackScoreOp(v); }
            @Override public PredicatePayload unpackPredicateToJson(Object v) { return d.unpackPredicateToJson(v); }
            @Override public Object makeVec3Coordinates(double x, boolean rx, double y, boolean ry, double z, boolean rz, boolean l) {
                return d.makeVec3Coordinates(x, rx, y, ry, z, rz, l);
            }
            @Override public Object makeVec2Coordinates(double x, boolean rx, double z, boolean rz) {
                return d.makeVec2Coordinates(x, rx, z, rz);
            }
            @Override public Object makeRotation(float y, boolean ry, float p, boolean rp) {
                return d.makeRotation(y, ry, p, rp);
            }
            @Override public Number unwrapNumericTag(Object v) { return d.unwrapNumericTag(v); }
            @Override public String unwrapStringTag(Object v) { return d.unwrapStringTag(v); }
            @Override public Object copyCompoundTag(Object v) { return d.copyCompoundTag(v); }
            @Override public String stringifyVanillaTag(Object v) { return d.stringifyVanillaTag(v); }
        };

        BrigadierIncrementalMacroEngine<TestSource> engine = BrigadierIncrementalMacroEngine.create(
                fx.dispatcher, TestPackratArgumentBindings.createFixtureRegistry(fx), customUnpacker);
        TestSource src = new TestSource("runner", new ArrayList<>());

        // 4a. Prefixed coords `tp @s ~$(dx) ~ ~$(dz)` -> Mode-1 native IR ENTITY_TELEPORT + exact hole extraction
        String prefixedTp = "tp @s ~$(dx) ~ ~$(dz)";
        ExtractedSpine<TestSource> preEx = extractSampleSpine(engine, prefixedTp, Map.of("dx", "5", "dz", "-3"), src, 0);
        assertNotNull(preEx);
        assertTrue(preEx.guardPlan().supportsZeroStringifyFastPath(),
                "Expected Mode-1 zero-stringify for prefixed coords `tp @s ~$(dx) ~ ~$(dz)`");
        BrigadierToIrLifter.LiftedSpineIr preLifted = new BrigadierToIrLifter().liftExtractedSpine(
                new ResourceId("test", "tp_prefixed"), preEx, 1, customUnpacker, BrigadierToIrLifter.LiftOptions.DEFAULT);
        assertNotNull(preLifted);
        assertTrue(preLifted.fullyNative());
        assertTrue(containsOp(preLifted.irFunction().body(),
                o -> o instanceof IrOp.Intrinsic intr && intr.desc().equals(OpRegistry.ENTITY_TELEPORT)));

        Tier4FusedMacroLine<TestSource> preTier4 = new Tier4FusedMacroLine<>(
                engine, StringTemplateParser.parse(prefixedTp), List.of("dx", "dz"),
                BrigadierToIrLifter.LiftOptions.DEFAULT, capturingPhase2Compiler(null));
        for (int i = 1; i <= 2; i++) {
            assertTrue(preTier4.evaluateAndLearnFallback(src, new Object[]{i, -i}, Map.of("dx", i, "dz", -i)).succeeded());
        }
        assertEquals(1, preTier4.stats().compiledZeroStringifyShapes());
        Phase2Capture cap = new Phase2Capture();
        assertTrue(preTier4.tryExecuteFused(src, new Object[]{2.5, ""}, cap, null, null, 0, 0, 0, 0, 0, 0));
        assertArrayEquals(new Object[]{2.5, 0.0}, cap.lastHoles);
        // Double-tilde injection `~~5` -> clean deopt!
        assertFalse(preTier4.tryExecuteFused(src, new Object[]{"~5", "0"}, cap, null, null, 0, 0, 0, 0, 0, 0));

        // 4b. Duplicate variable in both Mode-1 (`tp @s ~$(dx) ~$(dx) ~$(dz)`) AND Mode-2 (`tp $(t) ~$(dx) ~$(dx) ~$(dz)`)!
        String dupTp = "tp @s ~$(dx) ~$(dx) ~$(dz)";
        Tier4FusedMacroLine<TestSource> dupTier4 = new Tier4FusedMacroLine<>(
                engine, StringTemplateParser.parse(dupTp), List.of("dx", "dz"),
                BrigadierToIrLifter.LiftOptions.DEFAULT, capturingPhase2Compiler(null));
        for (int i = 1; i <= 2; i++) {
            assertTrue(dupTier4.evaluateAndLearnFallback(
                    src, new Object[]{i, i + 10}, Map.of("dx", i, "dz", i + 10)).succeeded());
        }
        assertEquals(1, dupTier4.stats().compiledZeroStringifyShapes());
        assertTrue(dupTier4.tryExecuteFused(src, new Object[]{3.0, 99.0}, cap, null, null, 0, 0, 0, 0, 0, 0));
        assertArrayEquals(new Object[]{3.0, 3.0, 99.0}, cap.lastHoles,
                "Duplicate variable $(dx) MUST NOT corrupt subsequent $(dz) in Mode-1!");

        String dupMode2Tp = "tp $(t) ~$(dx) ~$(dx) ~$(dz)";
        Tier4FusedMacroLine<TestSource> dupMode2Tier4 = new Tier4FusedMacroLine<>(
                engine, StringTemplateParser.parse(dupMode2Tp), List.of("t", "dx", "dz"),
                BrigadierToIrLifter.LiftOptions.DEFAULT, capturingPhase2Compiler(null));
        for (int i = 1; i <= 2; i++) {
            assertTrue(dupMode2Tier4.evaluateAndLearnFallback(
                    src, new Object[]{"@s", i, i + 10}, Map.of("t", "@s", "dx", i, "dz", i + 10)).succeeded());
        }
        assertEquals(1, dupMode2Tier4.stats().compiledZeroStringifyShapes(),
                "Phase 1: localized EarlierUsableArgGuard keeps `tp $(t) ~$(dx) ~$(dx) ~$(dz)` in Mode-1!");
        assertTrue(dupMode2Tier4.tryExecuteFused(src, new Object[]{"@s", 3.0, 99.0}, cap, null, null, 0, 0, 0, 0, 0, 0));
        assertArrayEquals(new Object[]{"@s", 3.0, 3.0, 99.0}, cap.lastHoles,
                "Duplicate variable $(dx) MUST NOT corrupt subsequent $(dz) in localized Mode-1 expansion!");

        // 4c. Unprefixed coords `tp @s $(x) $(y) $(z)`: guarded relativity flip ("~5" vs "10.5") + polymorphic shapes!
        String unprefixedTp = "tp @s $(x) $(y) $(z)";
        List<IrFunction> tpIrs = new ArrayList<>();
        Tier4FusedMacroLine<TestSource> tpTier4 = new Tier4FusedMacroLine<>(
                engine, StringTemplateParser.parse(unprefixedTp), List.of("x", "y", "z"),
                BrigadierToIrLifter.LiftOptions.DEFAULT, capturingPhase2Compiler(tpIrs));
        // Promote Shape 1: (ABSOLUTE, ABSOLUTE, ABSOLUTE)
        for (int i = 1; i <= 2; i++) {
            assertTrue(tpTier4.evaluateAndLearnFallback(
                    src, new Object[]{"10.5", "64", "-5"}, Map.of("x", "10.5", "y", "64", "z", "-5")).succeeded());
        }
        assertEquals(1, tpTier4.stats().compiledTier4Shapes());
        assertTrue(tpTier4.tryExecuteFused(src, new Object[]{"10.5", "64", "-5"}, cap, null, null, 0, 0, 0, 0, 0, 0));
        assertArrayEquals(new Object[]{10.5, 64.0, -5.0}, cap.lastHoles);

        // Guarded relativity flip: switching x from "10.5" to "~5" MUST deopt Shape 1 cleanly!
        int beforeFlip = cap.callCount;
        assertFalse(tpTier4.tryExecuteFused(src, new Object[]{"~5", "64", "-5"}, cap, null, null, 0, 0, 0, 0, 0, 0));
        assertEquals(beforeFlip, cap.callCount);

        // Promote Shape 2: (RELATIVE, ABSOLUTE, ABSOLUTE) and Shape 3: (LOCAL, LOCAL, LOCAL)
        for (int i = 1; i <= 2; i++) {
            assertTrue(tpTier4.evaluateAndLearnFallback(
                    src, new Object[]{"~5", "64", "-5"}, Map.of("x", "~5", "y", "64", "z", "-5")).succeeded());
        }
        for (int i = 1; i <= 2; i++) {
            assertTrue(tpTier4.evaluateAndLearnFallback(
                    src, new Object[]{"^1", "^2", "^3.5"}, Map.of("x", "^1", "y", "^2", "z", "^3.5")).succeeded());
        }
        assertEquals(3, tpTier4.stats().compiledTier4Shapes(),
                "Expected 3 polymorphic Tier-4 shapes: ABS, REL-X, and LOCAL");
        assertEquals(3, tpTier4.stats().compiledZeroStringifyShapes(),
                "Expected ALL 3 polymorphic unprefixed coord shapes to compile to Mode-1 zero-stringify!");

        // All 3 shapes now execute directly on Tier 4 with exact values!
        assertTrue(tpTier4.tryExecuteFused(src, new Object[]{"10.5", "64", "-5"}, cap, null, null, 0, 0, 0, 0, 0, 0));
        assertArrayEquals(new Object[]{10.5, 64.0, -5.0}, cap.lastHoles);
        assertTrue(tpTier4.tryExecuteFused(src, new Object[]{"~5", "70", "-1"}, cap, null, null, 0, 0, 0, 0, 0, 0));
        assertArrayEquals(new Object[]{5.0, 70.0, -1.0}, cap.lastHoles);
        assertTrue(tpTier4.tryExecuteFused(src, new Object[]{"^0.5", "^", "^-2"}, cap, null, null, 0, 0, 0, 0, 0, 0));
        assertArrayEquals(new Object[]{0.5, 0.0, -2.0}, cap.lastHoles);
        // Mixing local ^ and world ~ MUST deopt cleanly!
        assertFalse(tpTier4.tryExecuteFused(src, new Object[]{"^1", "~2", "^3"}, cap, null, null, 0, 0, 0, 0, 0, 0));

        // 4d. Rotation `rotate @s $(yaw) $(pitch)`: Mode-1 native IR ENTITY_ROTATE + polymorphic ABS/REL shapes!
        String rotTpl = "rotate @s $(yaw) $(pitch)";
        ExtractedSpine<TestSource> rotEx = extractSampleSpine(engine, rotTpl, Map.of("yaw", "90", "pitch", "0"), src, 0);
        assertNotNull(rotEx);
        assertTrue(rotEx.guardPlan().supportsZeroStringifyFastPath(),
                "Expected Mode-1 zero-stringify for `rotate @s $(yaw) $(pitch)`");
        BrigadierToIrLifter.LiftedSpineIr rotLifted = new BrigadierToIrLifter().liftExtractedSpine(
                new ResourceId("test", "rot_abs"), rotEx, 1, customUnpacker, BrigadierToIrLifter.LiftOptions.DEFAULT);
        assertNotNull(rotLifted);
        assertTrue(rotLifted.fullyNative());
        assertTrue(containsOp(rotLifted.irFunction().body(),
                o -> o instanceof IrOp.Intrinsic intr && intr.desc().equals(OpRegistry.ENTITY_ROTATE)));

        Tier4FusedMacroLine<TestSource> rotTier4 = new Tier4FusedMacroLine<>(
                engine, StringTemplateParser.parse(rotTpl), List.of("yaw", "pitch"),
                BrigadierToIrLifter.LiftOptions.DEFAULT, capturingPhase2Compiler(null));
        for (int i = 1; i <= 2; i++) {
            assertTrue(rotTier4.evaluateAndLearnFallback(src, new Object[]{"90", "-45"}, Map.of("yaw", "90", "pitch", "-45")).succeeded());
        }
        for (int i = 1; i <= 2; i++) {
            assertTrue(rotTier4.evaluateAndLearnFallback(src, new Object[]{"~15", "~-5"}, Map.of("yaw", "~15", "pitch", "~-5")).succeeded());
        }
        assertEquals(2, rotTier4.stats().compiledTier4Shapes());
        assertEquals(2, rotTier4.stats().compiledZeroStringifyShapes());
        assertTrue(rotTier4.tryExecuteFused(src, new Object[]{"180", "30.5"}, cap, null, null, 0, 0, 0, 0, 0, 0));
        assertArrayEquals(new Object[]{180.0f, 30.5f}, cap.lastHoles);
        assertTrue(rotTier4.tryExecuteFused(src, new Object[]{"~-10", "~"}, cap, null, null, 0, 0, 0, 0, 0, 0));
        assertArrayEquals(new Object[]{-10.0f, 0.0f}, cap.lastHoles);
        // Sibling literal "facing" shadowing guard -> clean deopt!
        assertFalse(rotTier4.tryExecuteFused(src, new Object[]{"facing", "0 0 0"}, cap, null, null, 0, 0, 0, 0, 0, 0));

        // 4e. centerCorrect on dotless integers (X & Z centered +0.5, Y NEVER centered, dotted "10.0" NOT centered)
        ExtractedSpine<TestSource> centerEx = extractSampleSpine(
                engine, "tp_centered $(x) $(y) $(z)", Map.of("x", "10", "y", "64", "z", "-5"), src, 0);
        assertNotNull(centerEx);
        CompiledGuardArtifact<TestSource> centerGuard = FusedMacroTestCompiler.compileGuard(
                LineSpec.identity(centerEx.template(), centerEx.guardPlan()), customUnpacker, engine.maxRedirectDepth());
        verifyBytecode(centerGuard.bytecode(), "centerCorrect Guard");
        IncrementalParseState<CommandTrackedInput<TestSource>> st = IncrementalParseState.createReusable();
        Object[] holesOut = new Object[3];
        // Dotless strings -> X=+0.5, Y unchanged, Z=+0.5
        assertTrue(centerGuard.guard().validateAndExtract(src, null, new Object[]{"10", "64", "-5"}, holesOut, st));
        assertArrayEquals(new Object[]{10.5, 64.0, -4.5}, holesOut);
        // Dotted strings -> NOT centered!
        assertTrue(centerGuard.guard().validateAndExtract(src, null, new Object[]{"10.0", "64.0", "-5.0"}, holesOut, st));
        assertArrayEquals(new Object[]{10.0, 64.0, -5.0}, holesOut);
        // Direct Mode-1 helper centerCorrect parity check
        assertEquals(10.5, FusedMacroRuntimeHelper.extractCoordAxisHole(
                Integer.valueOf(10), '\0', false, false, true, false, customUnpacker));
        assertEquals(10.5, FusedMacroRuntimeHelper.extractCoordAxisHole(
                "10", '\0', false, false, true, false, customUnpacker));
        assertEquals(10.0, FusedMacroRuntimeHelper.extractCoordAxisHole(
                "10.0", '\0', false, false, true, false, customUnpacker));
        assertEquals(10.5, FusedMacroRuntimeHelper.extractCoordAxisHole(
                10.5, '\0', false, false, true, false, customUnpacker));

        // 4f. intCoords rejection on decimals (world coords reject decimals; local ^ allows decimals!)
        ExtractedSpine<TestSource> intWorldEx = extractSampleSpine(
                engine, "setblock_int $(x) $(y) $(z)", Map.of("x", "10", "y", "64", "z", "-5"), src, 0);
        assertNotNull(intWorldEx);
        CompiledGuardArtifact<TestSource> intWorldGuard = FusedMacroTestCompiler.compileGuard(
                LineSpec.identity(intWorldEx.template(), intWorldEx.guardPlan()), customUnpacker, engine.maxRedirectDepth());
        verifyBytecode(intWorldGuard.bytecode(), "intCoords World Guard");
        assertTrue(intWorldGuard.guard().validateAndExtract(src, null, new Object[]{"10", "64", "-5"}, holesOut, st));
        assertArrayEquals(new Object[]{10.0, 64.0, -5.0}, holesOut);
        // Decimal rejected in Mode 2!
        assertFalse(intWorldGuard.guard().validateAndExtract(src, null, new Object[]{"10.5", "64", "-5"}, holesOut, st));
        assertFalse(intWorldGuard.guard().validateAndExtract(src, null, new Object[]{"10.0", "64", "-5"}, holesOut, st));
        // Decimal rejected in Mode-1 direct helper too!
        assertNull(FusedMacroRuntimeHelper.extractCoordAxisHole(
                "10.5", '\0', false, false, false, true, customUnpacker));
        assertNull(FusedMacroRuntimeHelper.extractCoordAxisHole(
                Double.valueOf(10.5), '\0', false, false, false, true, customUnpacker));
        // Relative `~` and local `^` coords ALLOW decimals even when intCoords == true (Vanilla WorldCoordinate.parseInt)!
        assertEquals(5.5, FusedMacroRuntimeHelper.extractCoordAxisHole(
                "5.5", '~', true, false, false, true, customUnpacker));
        assertEquals(5.5, FusedMacroRuntimeHelper.extractCoordAxisHole(
                "5.5", '^', false, true, false, true, customUnpacker));
        ExtractedSpine<TestSource> intLocalEx = extractSampleSpine(
                engine, "setblock_int ^$(x) ^$(y) ^$(z)", Map.of("x", "1.5", "y", "2", "z", "3.25"), src, 0);
        assertNotNull(intLocalEx);
        CompiledGuardArtifact<TestSource> intLocalGuard = FusedMacroTestCompiler.compileGuard(
                LineSpec.identity(intLocalEx.template(), intLocalEx.guardPlan()), customUnpacker, engine.maxRedirectDepth());
        verifyBytecode(intLocalGuard.bytecode(), "intCoords Local Guard");
        assertTrue(intLocalGuard.guard().validateAndExtract(src, null, new Object[]{"1.5", "2.25", "-0.5"}, holesOut, st));
        assertArrayEquals(new Object[]{1.5, 2.25, -0.5}, holesOut);
    }

    // =========================================================================
    // 5. Hybrid `execute` + Frozen Non-Hot Leaf (`VANILLA_ACTION`)
    // =========================================================================

    @Test
    void hybridExecuteWithFrozenNonHotLeafLiftsExecuteNativelyAndFallsBackLeafToVanillaAction() {
        TestBrigadierFixture fx = new TestBrigadierFixture();
        BrigadierIncrementalMacroEngine<TestSource> engine = BrigadierIncrementalMacroEngine.create(
                fx.dispatcher, TestPackratArgumentBindings.createFixtureRegistry(fx), fx.unpacker);
        TestSource src = new TestSource("runner", new ArrayList<>());
        String hybridTpl = "execute $(mod) @e[type=armor_stand] run say hello";

        ExtractedSpine<TestSource> extracted = extractSampleSpine(engine, hybridTpl, Map.of("mod", "as"), src, 0);
        assertNotNull(extracted);
        assertTrue(extracted.guardPlan().supportsZeroStringifyFastPath());
        assertTrue(extracted.guardPlan().holes().isEmpty());

        BrigadierToIrLifter.LiftedSpineIr lifted = new BrigadierToIrLifter().liftExtractedSpine(
                new ResourceId("test", "hybrid_say"), extracted, 1, fx.unpacker,
                BrigadierToIrLifter.LiftOptions.DEFAULT);
        assertNotNull(lifted);
        assertTrue(lifted.hasAnyLiftedOp(), "Hybrid execute MUST have lifted ops");
        assertFalse(lifted.fullyNative(), "Frozen non-hot `say` leaf MUST mark fullyNative == false");
        assertTrue(containsOp(lifted.irFunction().body(), IrOp.ForEachEntity.class::isInstance),
                "Expected native ForEachEntity wrapper for `execute as`");
        assertTrue(containsOp(lifted.irFunction().body(),
                o -> o instanceof IrOp.Intrinsic intr && intr.desc().equals(FrontendOps.VANILLA_ACTION)),
                "Expected FrontendOps.VANILLA_ACTION for frozen `say hello` leaf");

        // End-to-end Tier4FusedMacroLine with polymorphic "as" & "at"
        Tier4FusedMacroLine<TestSource> tier4 = new Tier4FusedMacroLine<>(
                engine, StringTemplateParser.parse(hybridTpl), List.of("mod"),
                BrigadierToIrLifter.LiftOptions.DEFAULT, capturingPhase2Compiler(null));
        for (String mod : List.of("as", "at")) {
            for (int i = 0; i < 2; i++) {
                assertTrue(tier4.evaluateAndLearnFallback(src, new Object[]{mod}, Map.of("mod", mod)).succeeded());
            }
        }
        assertEquals(2, tier4.stats().compiledTier4Shapes());
        assertEquals(2, tier4.stats().compiledZeroStringifyShapes());

        Phase2Capture cap = new Phase2Capture();
        assertTrue(tier4.tryExecuteFused(src, new Object[]{"as"}, cap, null, null, 0, 0, 0, 0, 0, 0));
        assertTrue(tier4.tryExecuteFused(src, new Object[]{"at"}, cap, null, null, 0, 0, 0, 0, 0, 0));
        assertEquals(2, cap.callCount);
        assertEquals(0, cap.lastHoles.length);
        assertFalse(tier4.tryExecuteFused(src, new Object[]{"as extra"}, cap, null, null, 0, 0, 0, 0, 0, 0));
        assertFalse(tier4.tryExecuteFused(src, new Object[]{"if"}, cap, null, null, 0, 0, 0, 0, 0, 0));
        assertEquals(2, cap.callCount);
    }

    // =========================================================================
    // 6. Modded / Non-Hot Command (`TestUnknownModArg`): Tier 4 Declines Boundedly, Tier 3 Succeeds!
    // =========================================================================

    @Test
    void moddedUnknownArgumentDeclinesTier4WithinBoundedBudgetWhileTier3AsmSpineSucceeds() {
        TestBrigadierFixture fx = new TestBrigadierFixture();
        BrigadierIncrementalMacroEngine<TestSource> engine = BrigadierIncrementalMacroEngine.create(
                fx.dispatcher, TestPackratArgumentBindings.createFixtureRegistry(fx), fx.unpacker,
                PackratEngineConfig.DEFAULT.withMaxGlobalCompiledSpines(4));
        TestSource src = new TestSource("runner", new ArrayList<>());
        AtomicInteger phase2Attempts = new AtomicInteger();

        Tier4FusedMacroLine<TestSource> modTier4 = new Tier4FusedMacroLine<>(
                engine,
                StringTemplateParser.parse("modcmd $(custom) $(val)"),
                List.of("custom", "val"),
                BrigadierToIrLifter.LiftOptions.DEFAULT,
                FusedMacroTestCompiler.phase2Stub(ir -> {
                    phase2Attempts.incrementAndGet();
                    return CAPTURE_PHASE2_MH.bindTo(ir);
                })
        );

        fx.unknownModArg.parseCalls.set(0);
        Phase2Capture cap = new Phase2Capture();

        // Run 40 calls with stable custom="flux_capacitor" and varying val:
        // With Wave R2 single-parse warmup + Universal PARSED_VALUE + ParameterizedChainBlueprint,
        // even arbitrary third-party modded commands promote cleanly with ZERO duplicate warmup parse!
        int t4Hits = 0;
        int parseCallsAtPromotion = -1;
        for (int i = 0; i < 40; i++) {
            Object[] raw = {"flux_capacitor", i};
            if (modTier4.tryExecuteFused(src, raw, cap, null, null, 0, 0, 0, 0, 0, 0)) {
                t4Hits++;
                assertEquals(2, cap.lastHoles.length);
                assertEquals(new TestBrigadierFixture.TestUnknownValue("flux_capacitor"), cap.lastHoles[0]);
                assertEquals(i, cap.lastHoles[1]);
                continue;
            }
            LineEvalResult<TestSource> res = modTier4.evaluateAndLearnFallback(
                    src, raw, Map.of("custom", "flux_capacitor", "val", i));
            assertTrue(res.succeeded());
            if (parseCallsAtPromotion < 0 && modTier4.stats().compiledTier4Shapes() == 1) {
                parseCallsAtPromotion = fx.unknownModArg.parseCalls.get();
            }
        }

        // Single-parse warmup proof: 2 warmup calls with unchanged $(custom) -> Tier-0 parses once,
        // Tier-1 shift reuses $(custom), ZERO duplicate warmup re-parse!
        assertEquals(1, parseCallsAtPromotion,
                "Single-parse warmup MUST reuse $(custom) without paying a duplicate Tier-4 trace parse!");
        // First Tier-4 hit populates 1-entry LocalHoleCache once (+1); all remaining 37 calls hit cache!
        assertEquals(2, fx.unknownModArg.parseCalls.get(),
                "Total parses across 40 calls: 1 warmup + 1 Tier-4 LocalHoleCache fill = 2");

        // Promoted to Tier-4 Mode-1 zero-stringify (non-native ParameterizedChainBlueprint)
        assertEquals(1, modTier4.stats().compiledTier4Shapes());
        assertEquals(1, modTier4.stats().compiledZeroStringifyShapes(),
                "Single-var delimited modded arg MUST promote to Mode-1 isolated parse");
        assertEquals(1, phase2Attempts.get());
        assertTrue(t4Hits >= 35, "Expected Tier-4 Mode-1 hits for modcmd, got " + t4Hits);

        // Once promoted to Tier-4 Mode-1, 1-entry HoleSliceCache incurs ZERO extra TestUnknownModArg parses
        // when $(custom) stays unchanged while $(val) varies!
        int parseCallsAfterWarmup = fx.unknownModArg.parseCalls.get();
        for (int i = 100; i < 120; i++) {
            assertTrue(modTier4.tryExecuteFused(
                    src, new Object[]{"flux_capacitor", i}, cap, null, null, 0, 0, 0, 0, 0, 0));
            assertEquals(new TestBrigadierFixture.TestUnknownValue("flux_capacitor"), cap.lastHoles[0]);
            assertEquals(i, cap.lastHoles[1]);
        }
        assertEquals(parseCallsAfterWarmup, fx.unknownModArg.parseCalls.get(),
                "Mode-1 1-entry HoleSliceCache MUST incur 0 extra mod parses when $(custom) is unchanged!");

        // Space injection inside $(custom) MUST fail isolated boundary check and deopt cleanly!
        assertFalse(modTier4.tryExecuteFused(
                src, new Object[]{"flux_capacitor extra", 1}, cap, null, null, 0, 0, 0, 0, 0, 0),
                "Space injection in Mode-1 isolated PARSED_VALUE hole MUST deopt!");

        // Also verify `modcmd static_tok $(val)` lifts via ParameterizedChainBlueprint (fullyNative == false)
        // and instantiates a live ContextChain whose command executes with exact arguments!
        ExtractedSpine<TestSource> staticModEx = extractSampleSpine(
                engine, "modcmd static_tok $(val)", Map.of("val", "5"), src, 0);
        assertNotNull(staticModEx);
        assertTrue(staticModEx.guardPlan().supportsZeroStringifyFastPath());
        BrigadierToIrLifter.LiftedSpineIr staticModLifted = new BrigadierToIrLifter().liftExtractedSpine(
                new ResourceId("test", "mod_static"), staticModEx, 1, fx.unpacker,
                BrigadierToIrLifter.LiftOptions.DEFAULT);
        assertNotNull(staticModLifted, "Modded leaf command MUST bridge via ParameterizedChainBlueprint");
        assertFalse(staticModLifted.fullyNative(), "Bridged modded leaf MUST mark fullyNative == false");
        assertTrue(staticModLifted.hasAnyLiftedOp());
    }

    // =========================================================================
    // 7. Multi-Line Atomic MacroFunction Fusion (100% Zero-Rollback Atomicity)
    // =========================================================================

    @Test
    void multiLineAtomicMacroFunctionFusesThreeLinesAndAbortsWithZeroSideEffectsWhenLine3Fails() {
        TestBrigadierFixture fx = new TestBrigadierFixture();
        BrigadierIncrementalMacroEngine<TestSource> engine = BrigadierIncrementalMacroEngine.create(
                fx.dispatcher, TestPackratArgumentBindings.createFixtureRegistry(fx), fx.unpacker);
        TestSource src = new TestSource("runner", new ArrayList<>());

        List<String> fnParams = List.of("op", "val", "dx", "dz", "v");
        String line1Tpl = "execute as @e[type=armor_stand] run scoreboard players $(op) @s pts $(val)";
        String line2Tpl = "tp @s ~$(dx) ~ ~$(dz)";
        String line3Tpl = buildFiftyKeySnbtTemplate();

        ExtractedSpine<TestSource> ex1 = extractSampleSpine(
                engine, line1Tpl, Map.of("op", "add", "val", "5"), src, 0);
        int off2 = ex1.guardPlan().holes().size();
        ExtractedSpine<TestSource> ex2 = extractSampleSpine(
                engine, line2Tpl, Map.of("dx", "1", "dz", "-2"), src, off2);
        int off3 = off2 + ex2.guardPlan().holes().size();
        ExtractedSpine<TestSource> ex3 = extractSampleSpine(
                engine, line3Tpl, Map.of("v", "10"), src, off3);

        List<SpineHoleSpec> globalHoles = new ArrayList<>();
        globalHoles.addAll(ex1.guardPlan().holes());
        globalHoles.addAll(ex2.guardPlan().holes());
        globalHoles.addAll(ex3.guardPlan().holes());
        assertEquals(4, globalHoles.size());
        for (int i = 0; i < globalHoles.size(); i++) {
            assertEquals(i, globalHoles.get(i).holeIndex());
            assertEquals("__hole_" + i, globalHoles.get(i).syntheticParamName());
        }

        // Lift all 3 lines into ONE unified IrFunction!
        BrigadierToIrLifter.LiftedSpineIr liftedFn = new BrigadierToIrLifter().liftMixedSpineFunction(
                new ResourceId("test", "atomic_3line"),
                List.of(
                        new BrigadierToIrLifter.MixedFunctionEntry.DynamicSpine<>(ex1, 1),
                        new BrigadierToIrLifter.MixedFunctionEntry.DynamicSpine<>(ex2, 2),
                        new BrigadierToIrLifter.MixedFunctionEntry.DynamicSpine<>(ex3, 3)
                ),
                globalHoles,
                fx.unpacker,
                BrigadierToIrLifter.LiftOptions.DEFAULT
        );
        assertNotNull(liftedFn);
        assertTrue(liftedFn.fullyNative());
        assertTrue(liftedFn.hasAnyLiftedOp());
        assertEquals(4, liftedFn.irFunction().params().size());
        assertTrue(containsOp(liftedFn.irFunction().body(), IrOp.ForEachEntity.class::isInstance));
        assertTrue(containsOp(liftedFn.irFunction().body(),
                o -> o instanceof IrOp.Intrinsic intr && intr.desc().equals(OpRegistry.ENTITY_TELEPORT)));
        assertTrue(containsOp(liftedFn.irFunction().body(),
                o -> o instanceof IrOp.Intrinsic intr && intr.desc().equals(OpRegistry.STORAGE_ACCESS)));

        List<LineSpec> lineSpecs = List.of(
                LineSpec.mappedToParams(ex1.template(), ex1.guardPlan(), fnParams),
                LineSpec.mappedToParams(ex2.template(), ex2.guardPlan(), fnParams),
                LineSpec.mappedToParams(ex3.template(), ex3.guardPlan(), fnParams)
        );
        CompiledInvokerArtifact<TestSource> invArt = FusedMacroTestCompiler.compileMultiLineInvoker(
                lineSpecs, CAPTURE_PHASE2_MH.bindTo(liftedFn.irFunction()), fx.unpacker, engine.maxRedirectDepth());
        verifyBytecode(invArt.bytecode(), "Atomic 3-Line FusedMacroInvoker");
        assertEquals(4, invArt.totalHoles());

        IncrementalParseState<CommandTrackedInput<TestSource>> reusable = IncrementalParseState.createReusable();
        Phase2Capture cap = new Phase2Capture();

        // Happy path: all 3 lines pass -> Phase-2 invoked ONCE with all 4 extracted holes!
        assertTrue(invArt.invoker().tryExecute(
                src, null, new Object[]{"add", 15, 2.5, -1.5, 42}, reusable,
                cap, null, null, 0, 0, 0, 0, 0, 0));
        assertEquals(1, cap.callCount);
        assertArrayEquals(new Object[]{15, 2.5, -1.5, new NbtValue.NbtInt(42)}, cap.lastHoles);

        // Atomic failure on Line 3 (Lines 1 & 2 are completely valid, Line 3 injects or switches type or is null):
        // Phase-2 callback count MUST remain 1 (ZERO partial execution of Line 1 or Line 2)!
        Object[][] line3Failures = {
                {"add", 15, 2.5, -1.5, "42, injected:1"},
                {"add", 15, 2.5, -1.5, "{nested:1}"},
                {"add", 15, 2.5, -1.5, "bad}"},
                {"add", 15, 2.5, -1.5, null}
        };
        for (Object[] bad : line3Failures) {
            assertFalse(invArt.invoker().tryExecute(
                    src, null, bad, reusable, cap, null, null, 0, 0, 0, 0, 0, 0),
                    "Line 3 failure MUST abort entire multi-line invoker for " + Arrays.toString(bad));
        }
        assertEquals(1, cap.callCount, "100% atomic zero-rollback: Phase-2 MUST NOT run when Line 3 fails!");

        // Also test fresh Phase2Capture starting at 0: line 3 fails -> count stays strictly 0!
        Phase2Capture zeroCap = new Phase2Capture();
        assertFalse(invArt.invoker().tryExecute(
                src, null, new Object[]{"add", 15, 2.5, -1.5, "42, injected:1"}, reusable,
                zeroCap, null, null, 0, 0, 0, 0, 0, 0));
        assertEquals(0, zeroCap.callCount);
    }

    // =========================================================================
    // 8. Production Guardrails: promotionThreshold, maxGlobalCompiledSpines, Thread-Safety
    // =========================================================================

    @Test
    void productionGuardrailsEnforcePromotionThresholdGlobalCapAndThreadSafety() throws Exception {
        TestBrigadierFixture fx = new TestBrigadierFixture();
        TestSource src = new TestSource("runner", new ArrayList<>());

        // 8a. PackratEngineConfig.withPromotionThreshold(5)
        PackratEngineConfig threshCfg = PackratEngineConfig.DEFAULT.withPromotionThreshold(5);
        assertEquals(5, threshCfg.promotionThreshold());
        BrigadierIncrementalMacroEngine<TestSource> threshEngine = BrigadierIncrementalMacroEngine.create(
                fx.dispatcher, TestPackratArgumentBindings.createFixtureRegistry(fx), fx.unpacker, threshCfg);
        Tier4FusedMacroLine<TestSource> threshLine = new Tier4FusedMacroLine<>(
                threshEngine,
                StringTemplateParser.parse("scoreboard players set @s pts $(val)"),
                List.of("val"),
                BrigadierToIrLifter.LiftOptions.DEFAULT,
                capturingPhase2Compiler(null)
        );
        // Observations 1..4 MUST NOT promote
        for (int i = 1; i <= 4; i++) {
            assertTrue(threshLine.evaluateAndLearnFallback(src, new Object[]{i}, Map.of("val", i)).succeeded());
            assertEquals(0, threshLine.stats().compiledTier4Shapes(),
                    "Should NOT promote before threshold=5 (at observation " + i + ")");
        }
        // Observation 5 promotes!
        assertTrue(threshLine.evaluateAndLearnFallback(src, new Object[]{5}, Map.of("val", 5)).succeeded());
        assertEquals(1, threshLine.stats().compiledTier4Shapes(), "Should promote on observation #5");

        // 8b. PackratEngineConfig.withMaxGlobalCompiledSpines(2) cap enforcement
        // Verify a declined unanchored line does NOT leak a slot, and total Tier-4 shapes respect cap=2!
        PackratEngineConfig capCfg = PackratEngineConfig.DEFAULT
                .withMaxGlobalCompiledSpines(2);
        BrigadierIncrementalMacroEngine<TestSource> capEngine = BrigadierIncrementalMacroEngine.create(
                fx.dispatcher, TestPackratArgumentBindings.createFixtureRegistry(fx), fx.unpacker, capCfg);

        // Unanchored dynamic command-head line first: declines Tier-4 extraction without leaking any global slot!
        Tier4FusedMacroLine<TestSource> declinedLine = new Tier4FusedMacroLine<>(
                capEngine, StringTemplateParser.parse("$(fullcmd)"), List.of("fullcmd"),
                BrigadierToIrLifter.LiftOptions.DEFAULT, capturingPhase2Compiler(null));
        for (int i = 1; i <= 3; i++) {
            assertTrue(declinedLine.evaluateAndLearnFallback(
                    src, new Object[]{"scoreboard players set @s pts " + i},
                    Map.of("fullcmd", "scoreboard players set @s pts " + i)).succeeded());
        }
        assertEquals(0, capEngine.globalCompiledSpineCount(),
                "Declined unanchored dynamic-head line MUST NOT leak global compiled spine slots");

        // Now warm up 3 distinct polymorphic ops ("set", "add", "remove") on a 2-slot cap
        Tier4FusedMacroLine<TestSource> capLine = new Tier4FusedMacroLine<>(
                capEngine, StringTemplateParser.parse("scoreboard players $(op) @s pts $(val)"), List.of("op", "val"),
                BrigadierToIrLifter.LiftOptions.DEFAULT, capturingPhase2Compiler(null));
        for (String op : List.of("set", "add", "remove")) {
            for (int i = 1; i <= 2; i++) {
                assertTrue(capLine.evaluateAndLearnFallback(
                        src, new Object[]{op, i}, Map.of("op", op, "val", i)).succeeded());
            }
        }
        assertEquals(2, capEngine.globalCompiledSpineCount(),
                "Global compiled spines MUST be strictly capped at maxGlobalCompiledSpines=2");
        assertEquals(2, capLine.stats().compiledTier4Shapes(),
                "Only 2 Tier-4 shapes may compile under maxGlobalCompiledSpines=2");

        // 8c. Thread-safety smoke test across 6 threads on shared Tier4FusedMacroLine (Mode-1 + Mode-2)
        BrigadierIncrementalMacroEngine<TestSource> mtEngine = BrigadierIncrementalMacroEngine.create(
                fx.dispatcher, TestPackratArgumentBindings.createFixtureRegistry(fx), fx.unpacker);
        Tier4FusedMacroLine<TestSource> sharedMode1 = new Tier4FusedMacroLine<>(
                mtEngine,
                StringTemplateParser.parse("execute as @e[type=armor_stand] run scoreboard players $(op) @s pts $(val)"),
                List.of("op", "val"),
                BrigadierToIrLifter.LiftOptions.DEFAULT,
                capturingPhase2Compiler(null)
        );
        Tier4FusedMacroLine<TestSource> sharedMode2 = new Tier4FusedMacroLine<>(
                mtEngine,
                StringTemplateParser.parse("tp @s $(x) $(y) $(z)"),
                List.of("x", "y", "z"),
                BrigadierToIrLifter.LiftOptions.DEFAULT,
                capturingPhase2Compiler(null)
        );

        int threads = 6;
        int itersPerThread = 120;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            List<Callable<Integer>> tasks = new ArrayList<>();
            String[] ops = {"add", "set", "remove"};
            for (int t = 0; t < threads; t++) {
                final int tid = t;
                tasks.add(() -> {
                    TestSource localSrc = new TestSource("t" + tid, new ArrayList<>());
                    Phase2Capture localCap = new Phase2Capture();
                    int hits = 0;
                    for (int i = 0; i < itersPerThread; i++) {
                        String op = ops[(tid + i) % ops.length];
                        int val = tid * 1000 + i;
                        Object[] args1 = {op, val};
                        if (sharedMode1.tryExecuteFused(localSrc, args1, localCap, null, null, 0, 0, 0, 0, 0, 0)) {
                            assertEquals(val, localCap.lastHoles[0]);
                            hits++;
                        } else {
                            LineEvalResult<TestSource> r = sharedMode1.evaluateAndLearnFallback(
                                    localSrc, args1, Map.of("op", op, "val", val));
                            assertTrue(r.succeeded());
                        }

                        String xStr = (i % 2 == 0) ? String.valueOf(tid + i) : ("~" + (i % 7));
                        Object[] args2 = {xStr, "64", String.valueOf(-i)};
                        if (sharedMode2.tryExecuteFused(localSrc, args2, localCap, null, null, 0, 0, 0, 0, 0, 0)) {
                            double expectedX = xStr.startsWith("~")
                                    ? Double.parseDouble(xStr.substring(1))
                                    : Double.parseDouble(xStr);
                            assertEquals(expectedX, (Double) localCap.lastHoles[0], 1e-9);
                            assertEquals(64.0, (Double) localCap.lastHoles[1], 1e-9);
                            assertEquals((double) -i, (Double) localCap.lastHoles[2], 1e-9);
                            hits++;
                        } else {
                            LineEvalResult<TestSource> r = sharedMode2.evaluateAndLearnFallback(
                                    localSrc, args2, Map.of("x", xStr, "y", "64", "z", String.valueOf(-i)));
                            assertTrue(r.succeeded());
                        }
                    }
                    sharedMode1.stats();
                    sharedMode2.stats();
                    return hits;
                });
            }
            int totalHits = 0;
            for (Future<Integer> fut : pool.invokeAll(tasks)) {
                totalHits += fut.get();
            }
            assertTrue(totalHits > 1000, "Expected strong concurrent Tier-4 hit rate, got " + totalHits);
        } finally {
            pool.shutdownNow();
        }
    }

    // =========================================================================
    // 9. Randomized Adversarial Differential Fuzz Test (>= 1,500 Iterations)
    //    Checking 100% Vanilla Parity, Exact Extracted Hole Values, & Permission Isolation
    // =========================================================================

    @Test
    void randomizedAdversarialDifferentialFuzz2000IterationsMaintainsExactParityHolesAndPermissionIsolation() {
        final class FuzzSource {
            final int permLevel;
            final List<String> log;
            FuzzSource(int permLevel, List<String> log) {
                this.permLevel = permLevel;
                this.log = log;
            }
        }

        // Build a rich dispatcher with permission-gated commands, sibling literal shadowing, SNBT, coords, rot, scoreboard
        CommandDispatcher<FuzzSource> disp = new CommandDispatcher<>();
        TestCoordsArg coordsArg = new TestCoordsArg();
        TestBrigadierFixture.TestRotArg rotArg = new TestBrigadierFixture.TestRotArg();
        TestBrigadierFixture.TestCompoundOnlyArg compoundArg = new TestBrigadierFixture.TestCompoundOnlyArg();

        LiteralArgumentBuilder<FuzzSource> sbPlayers = LiteralArgumentBuilder.<FuzzSource>literal("players");
        for (String op : List.of("add", "set", "remove")) {
            sbPlayers.then(LiteralArgumentBuilder.<FuzzSource>literal(op)
                    .requires(s -> !op.equals("remove") || s.permLevel >= 2)
                    .then(RequiredArgumentBuilder.<FuzzSource, TestBrigadierFixture.TestScoreHolder>argument(
                                    "targets", new TestBrigadierFixture.TestScoreHolderArg())
                            .then(RequiredArgumentBuilder.<FuzzSource, String>argument(
                                            "objective", StringArgumentType.word())
                                    .then(RequiredArgumentBuilder.<FuzzSource, Integer>argument(
                                                    "score", IntegerArgumentType.integer(-500, 500))
                                            .executes(c -> IntegerArgumentType.getInteger(c, "score"))))));
        }
        disp.register(LiteralArgumentBuilder.<FuzzSource>literal("scoreboard").then(sbPlayers));

        disp.register(LiteralArgumentBuilder.<FuzzSource>literal("data")
                .then(LiteralArgumentBuilder.<FuzzSource>literal("merge")
                        .then(LiteralArgumentBuilder.<FuzzSource>literal("storage")
                                .then(RequiredArgumentBuilder.<FuzzSource, TestBrigadierFixture.TestResRef>argument(
                                                "target", new TestBrigadierFixture.TestResourceArg())
                                        .then(RequiredArgumentBuilder.<FuzzSource, Object>argument("nbt", compoundArg)
                                                .executes(c -> 1))))));

        com.mojang.brigadier.tree.LiteralCommandNode<FuzzSource> tpNode = disp.register(
                LiteralArgumentBuilder.<FuzzSource>literal("teleport")
                        .then(RequiredArgumentBuilder.<FuzzSource, TestBrigadierFixture.TestSelector>argument(
                                        "targets", new TestBrigadierFixture.TestEntityArg())
                                .then(RequiredArgumentBuilder.<FuzzSource, TestCoords>argument("location", coordsArg)
                                        .executes(c -> 1))));
        disp.register(LiteralArgumentBuilder.<FuzzSource>literal("tp").redirect(tpNode));

        disp.register(LiteralArgumentBuilder.<FuzzSource>literal("rotate")
                .then(RequiredArgumentBuilder.<FuzzSource, TestBrigadierFixture.TestSelector>argument(
                                "target", new TestBrigadierFixture.TestEntityArg())
                        .then(RequiredArgumentBuilder.<FuzzSource, TestRot>argument("rotation", rotArg)
                                .executes(c -> 1))
                        .then(LiteralArgumentBuilder.<FuzzSource>literal("facing")
                                .requires(s -> s.permLevel >= 2)
                                .then(RequiredArgumentBuilder.<FuzzSource, TestCoords>argument(
                                                "facingLocation", coordsArg)
                                        .executes(c -> 1)))));

        // Literal shadowing + permission-gated command: `return $(val)` with sibling literals "fail" & "999" (requires level >= 2)
        disp.register(LiteralArgumentBuilder.<FuzzSource>literal("return")
                .then(LiteralArgumentBuilder.<FuzzSource>literal("fail")
                        .requires(s -> s.permLevel >= 2)
                        .executes(c -> 0))
                .then(LiteralArgumentBuilder.<FuzzSource>literal("999")
                        .requires(s -> s.permLevel >= 2)
                        .executes(c -> 999))
                .then(RequiredArgumentBuilder.<FuzzSource, Integer>argument(
                                "value", IntegerArgumentType.integer(-500, 1000))
                        .executes(c -> IntegerArgumentType.getInteger(c, "value"))));

        TestBrigadierFixture helperFx = new TestBrigadierFixture();
        // Test BOTH coarse permissionCacheKey == null (default on TestMcArgUnpacker) AND fine permission key!
        McArgUnpacker coarseUnpacker = helperFx.unpacker;
        McArgUnpacker fineUnpacker = new McArgUnpacker() {
            private final TestMcArgUnpacker d = helperFx.unpacker;
            @Override public Object permissionCacheKey(Object s) { return s instanceof FuzzSource fs ? fs.permLevel : null; }
            @Override public ArgSpanKind classifyArgumentType(ArgumentType<?> t) { return d.classifyArgumentType(t); }
            @Override public boolean isRotationArgumentType(ArgumentType<?> t) { return d.isRotationArgumentType(t); }
            @Override public boolean isCompoundTagOnlyType(ArgumentType<?> t) { return d.isCompoundTagOnlyType(t); }
            @Override public CoordExpr unpackCoordinates(Object v) { return d.unpackCoordinates(v); }
            @Override public com.mcfjit.ir.model.RotExpr unpackRotation(Object v) { return d.unpackRotation(v); }
            @Override public com.mcfjit.ir.model.SelectorPlan unpackEntitySelector(Object v) { return d.unpackEntitySelector(v); }
            @Override public com.mcfjit.ir.model.ScoreHolder unpackScoreHolders(Object v) { return d.unpackScoreHolders(v); }
            @Override public com.mcfjit.ir.model.ScoreRange unpackIntRange(Object v) { return d.unpackIntRange(v); }
            @Override public NbtValue unpackNbtTag(Object v) { return d.unpackNbtTag(v); }
            @Override public com.mcfjit.ir.model.CompiledPath unpackNbtPath(Object v) { return d.unpackNbtPath(v); }
            @Override public com.mcfjit.ir.model.BlockMatcher unpackBlockMatcher(Object v) { return d.unpackBlockMatcher(v); }
            @Override public ResourceId unpackResourceId(Object v) { return d.unpackResourceId(v); }
            @Override public int unpackSwizzle(Object v) { return d.unpackSwizzle(v); }
            @Override public com.mcfjit.ir.model.ScoreArithKind unpackScoreOp(Object v) { return d.unpackScoreOp(v); }
            @Override public PredicatePayload unpackPredicateToJson(Object v) { return d.unpackPredicateToJson(v); }
            @Override public Object makeVec3Coordinates(double x, boolean rx, double y, boolean ry, double z, boolean rz, boolean l) {
                return d.makeVec3Coordinates(x, rx, y, ry, z, rz, l);
            }
            @Override public Object makeVec2Coordinates(double x, boolean rx, double z, boolean rz) {
                return d.makeVec2Coordinates(x, rx, z, rz);
            }
            @Override public Object makeRotation(float y, boolean ry, float p, boolean rp) {
                return d.makeRotation(y, ry, p, rp);
            }
            @Override public Number unwrapNumericTag(Object v) { return d.unwrapNumericTag(v); }
            @Override public String unwrapStringTag(Object v) { return d.unwrapStringTag(v); }
            @Override public Object copyCompoundTag(Object v) { return d.copyCompoundTag(v); }
            @Override public String stringifyVanillaTag(Object v) { return d.stringifyVanillaTag(v); }
        };

        ArgumentGrammarRegistry reg = TestPackratArgumentBindings.createFixtureRegistry(helperFx);
        Random rng = new Random(0xF05E_2026L);

        Object[] opPool = {"add", "set", "remove", "remove", "add extra", "get", "", null};
        Object[] intPool = {
                0, 1, -42, 500, -500, 501, -501, new TestNumTag(77),
                "12", "-99", "5 run say hi", "12.5", " 5", "5 ", "2147483648", "", null
        };
        Object[] snbtValPool = {
                0, 42, -7, Double.valueOf(3.5), new TestNumTag(19),
                "15", "-3.25", "9.5f", "100L", "true", "false",
                "{nested:1}", "42, injected:1", "[1,2]", "\"str\"", "plain_word",
                " 42", "42 ", "42} bad", "{unclosed", "\"unterminated", null
        };
        String[] coordPool = {
                "0", "10", "-5.5", "12.25", "~", "~5", "~-3.5", "^1", "^-2.5",
                "1 2", "bad", "~~5", "", "10 extra"
        };
        String[] rotPool = {
                "0", "90", "-45.5", "~", "~15", "~-10.5", "facing", "facing 0 0 0", "^1", "bad", ""
        };
        Object[] returnPool = {
                0, 1, 42, -99, 500, 999, "999", "fail", "fail extra", "999 extra",
                1001, -501, new TestNumTag(17), "5 run say hi", "", null
        };

        int totalIterations = 0;
        long totalTier4Hits = 0;

        for (McArgUnpacker unpacker : List.of(coarseUnpacker, fineUnpacker)) {
            BrigadierIncrementalMacroEngine<FuzzSource> engine =
                    BrigadierIncrementalMacroEngine.create(disp, reg, unpacker);

            Tier4FusedMacroLine<FuzzSource> t1Sb = new Tier4FusedMacroLine<>(
                    engine, StringTemplateParser.parse("scoreboard players $(op) @s pts $(val)"),
                    List.of("op", "val"), BrigadierToIrLifter.LiftOptions.DEFAULT, capturingPhase2Compiler(null));
            Tier4FusedMacroLine<FuzzSource> t2Snbt = new Tier4FusedMacroLine<>(
                    engine, StringTemplateParser.parse(buildFiftyKeySnbtTemplate()),
                    List.of("v"), BrigadierToIrLifter.LiftOptions.DEFAULT, capturingPhase2Compiler(null));
            Tier4FusedMacroLine<FuzzSource> t3Tp = new Tier4FusedMacroLine<>(
                    engine, StringTemplateParser.parse("tp @s $(x) $(y) $(z)"),
                    List.of("x", "y", "z"), BrigadierToIrLifter.LiftOptions.DEFAULT, capturingPhase2Compiler(null));
            Tier4FusedMacroLine<FuzzSource> t4Rot = new Tier4FusedMacroLine<>(
                    engine, StringTemplateParser.parse("rotate @s $(yaw) $(pitch)"),
                    List.of("yaw", "pitch"), BrigadierToIrLifter.LiftOptions.DEFAULT, capturingPhase2Compiler(null));
            Tier4FusedMacroLine<FuzzSource> t5Ret = new Tier4FusedMacroLine<>(
                    engine, StringTemplateParser.parse("return $(val)"),
                    List.of("val"), BrigadierToIrLifter.LiftOptions.DEFAULT, capturingPhase2Compiler(null));

            Phase2Capture cap = new Phase2Capture();

            // 1,000 iterations per unpacker = 2,000 total adversarial differential iterations!
            for (int iter = 0; iter < 1000; iter++) {
                totalIterations++;
                int permLvl = rng.nextBoolean() ? 2 : 0;
                FuzzSource src = new FuzzSource(permLvl, new ArrayList<>());
                int which = iter % 5;

                switch (which) {
                    case 0 -> {
                        Object op = opPool[rng.nextInt(opPool.length)];
                        Object val = intPool[rng.nextInt(intPool.length)];
                        Object[] raw = {op, val};
                        Map<String, Object> argMap = new LinkedHashMap<>();
                        if (op != null) argMap.put("op", op);
                        if (val != null) argMap.put("val", val);
                        String expanded = expandForOracle(t1Sb.template(), argMap, unpacker);
                        ContextChain<FuzzSource> vanilla = expanded != null ? vanillaParse(disp, expanded, src) : null;

                        boolean hit = t1Sb.tryExecuteFused(src, raw, cap, null, null, 0, 0, 0, 0, 0, 0);
                        if (hit) {
                            totalTier4Hits++;
                            assertNotNull(vanilla, "Tier-4 MUST NOT succeed when Vanilla fails! expanded=" + expanded
                                    + " perm=" + permLvl);
                            int vanillaScore = vanilla.getTopContext().getArgument("score", Integer.class);
                            assertEquals(vanillaScore, cap.lastHoles[0], "Extracted INT hole mismatch for " + expanded);
                        } else {
                            LineEvalResult<FuzzSource> fb = t1Sb.evaluateAndLearnFallback(src, raw, argMap);
                            assertEquals(vanilla != null, fb.succeeded(),
                                    "Fallback parity mismatch for [" + expanded + "] perm=" + permLvl);
                        }
                    }
                    case 1 -> {
                        Object v = snbtValPool[rng.nextInt(snbtValPool.length)];
                        Object[] raw = {v};
                        Map<String, Object> argMap = new LinkedHashMap<>();
                        if (v != null) argMap.put("v", v);
                        String expanded = expandForOracle(t2Snbt.template(), argMap, unpacker);
                        ContextChain<FuzzSource> vanilla = expanded != null ? vanillaParse(disp, expanded, src) : null;

                        boolean hit = t2Snbt.tryExecuteFused(src, raw, cap, null, null, 0, 0, 0, 0, 0, 0);
                        if (hit) {
                            totalTier4Hits++;
                            assertNotNull(vanilla, "Tier-4 SNBT MUST NOT succeed when Vanilla fails! expanded=" + expanded);
                            NbtValue.NbtCompound vanillaCmp =
                                    (NbtValue.NbtCompound) vanilla.getTopContext().getArgument("nbt", Object.class);
                            NbtValueExpr irNbtExpr = findFirstNbtExpr(cap.lastIr.body());
                            assertNotNull(irNbtExpr, "Expected NbtValueExpr in lifted SNBT IR");
                            if (irNbtExpr instanceof NbtValueExpr.MacroTemplateCompound mtc) {
                                NbtValue.NbtCompound rebuilt = new NbtValue.NbtCompound();
                                for (var entry : mtc.entries().entrySet()) {
                                    if (entry.getValue() instanceof NbtValueExpr.Literal lit) {
                                        rebuilt.put(entry.getKey(), lit.value());
                                    } else if (entry.getValue() instanceof NbtValueExpr.MacroParam mp) {
                                        int hIdx = Integer.parseInt(mp.paramName().substring("__hole_".length()));
                                        rebuilt.put(entry.getKey(), (NbtValue) cap.lastHoles[hIdx]);
                                    } else {
                                        fail("Unexpected NbtValueExpr entry: " + entry.getValue());
                                    }
                                }
                                assertEquals(vanillaCmp, rebuilt,
                                        "Reconstructed MacroTemplateCompound mismatch for v=" + v);
                            } else if (irNbtExpr instanceof NbtValueExpr.MacroParam) {
                                assertEquals(vanillaCmp, cap.lastHoles[0],
                                        "Whole-compound NBT hole mismatch for v=" + v);
                            } else {
                                fail("Unexpected SNBT IR expr: " + irNbtExpr);
                            }
                        } else {
                            LineEvalResult<FuzzSource> fb = t2Snbt.evaluateAndLearnFallback(src, raw, argMap);
                            assertEquals(vanilla != null, fb.succeeded(),
                                    "SNBT fallback parity mismatch for v=" + v);
                        }
                    }
                    case 2 -> {
                        String x = coordPool[rng.nextInt(coordPool.length)];
                        String y = coordPool[rng.nextInt(coordPool.length)];
                        String z = coordPool[rng.nextInt(coordPool.length)];
                        Object[] raw = {x, y, z};
                        Map<String, Object> argMap = Map.of("x", x, "y", y, "z", z);
                        String expanded = expandForOracle(t3Tp.template(), argMap, unpacker);
                        ContextChain<FuzzSource> vanilla = vanillaParse(disp, expanded, src);

                        boolean hit = t3Tp.tryExecuteFused(src, raw, cap, null, null, 0, 0, 0, 0, 0, 0);
                        if (hit) {
                            totalTier4Hits++;
                            assertNotNull(vanilla, "Tier-4 tp MUST NOT succeed when Vanilla fails! expanded=" + expanded);
                            CommandContext<FuzzSource> leafCtx = vanilla.nextStage() != null
                                    ? vanilla.nextStage().getTopContext()
                                    : vanilla.getTopContext();
                            TestCoords vc = leafCtx.getArgument("location", TestCoords.class);
                            assertEquals(vc.x(), (Double) cap.lastHoles[0], 1e-9, "X mismatch for " + expanded);
                            assertEquals(vc.y(), (Double) cap.lastHoles[1], 1e-9, "Y mismatch for " + expanded);
                            assertEquals(vc.z(), (Double) cap.lastHoles[2], 1e-9, "Z mismatch for " + expanded);
                        } else {
                            LineEvalResult<FuzzSource> fb = t3Tp.evaluateAndLearnFallback(src, raw, argMap);
                            assertEquals(vanilla != null, fb.succeeded(),
                                    "tp fallback parity mismatch for [" + expanded + "]");
                        }
                    }
                    case 3 -> {
                        String yaw = rotPool[rng.nextInt(rotPool.length)];
                        String pitch = rotPool[rng.nextInt(rotPool.length)];
                        Object[] raw = {yaw, pitch};
                        Map<String, Object> argMap = Map.of("yaw", yaw, "pitch", pitch);
                        String expanded = expandForOracle(t4Rot.template(), argMap, unpacker);
                        ContextChain<FuzzSource> vanilla = vanillaParse(disp, expanded, src);

                        boolean hit = t4Rot.tryExecuteFused(src, raw, cap, null, null, 0, 0, 0, 0, 0, 0);
                        if (hit) {
                            totalTier4Hits++;
                            assertNotNull(vanilla, "Tier-4 rotate MUST NOT succeed when Vanilla fails! expanded=" + expanded);
                            TestRot vr = vanilla.getTopContext().getArgument("rotation", TestRot.class);
                            assertEquals(vr.yaw(), (Float) cap.lastHoles[0], 1e-6f, "yaw mismatch for " + expanded);
                            assertEquals(vr.pitch(), (Float) cap.lastHoles[1], 1e-6f, "pitch mismatch for " + expanded);
                        } else {
                            LineEvalResult<FuzzSource> fb = t4Rot.evaluateAndLearnFallback(src, raw, argMap);
                            assertEquals(vanilla != null, fb.succeeded(),
                                    "rotate fallback parity mismatch for [" + expanded + "] perm=" + permLvl);
                        }
                    }
                    case 4 -> {
                        Object val = returnPool[rng.nextInt(returnPool.length)];
                        Object[] raw = {val};
                        Map<String, Object> argMap = new LinkedHashMap<>();
                        if (val != null) argMap.put("val", val);
                        String expanded = expandForOracle(t5Ret.template(), argMap, unpacker);
                        ContextChain<FuzzSource> vanilla = expanded != null ? vanillaParse(disp, expanded, src) : null;

                        boolean hit = t5Ret.tryExecuteFused(src, raw, cap, null, null, 0, 0, 0, 0, 0, 0);
                        if (hit) {
                            totalTier4Hits++;
                            assertNotNull(vanilla, "Tier-4 return MUST NOT succeed when Vanilla fails! expanded=" + expanded
                                    + " perm=" + permLvl);
                            if (cap.lastHoles.length == 1) {
                                int vanillaVal = vanilla.getTopContext().getArgument("value", Integer.class);
                                assertEquals(vanillaVal, cap.lastHoles[0], "return int hole mismatch for " + expanded);
                            } else {
                                // Promoted literal branch ("fail" or custom literal "999") has 0 holes
                                assertTrue("return fail".equals(expanded) || "return 999".equals(expanded),
                                        "Unexpected 0-hole promoted return command: " + expanded);
                                assertEquals(2, permLvl, "Permission-gated `" + expanded + "` MUST require level 2");
                            }
                        } else {
                            LineEvalResult<FuzzSource> fb = t5Ret.evaluateAndLearnFallback(src, raw, argMap);
                            assertEquals(vanilla != null, fb.succeeded(),
                                    "return fallback parity mismatch for [" + expanded + "] perm=" + permLvl);
                        }
                    }
                    default -> fail("Unexpected template index");
                }
            }
            assertTrue(t1Sb.stats().compiledTier4Shapes() >= 2 && t1Sb.stats().tier4Hits() > 0);
            assertTrue(t2Snbt.stats().compiledTier4Shapes() >= 1 && t2Snbt.stats().tier4Hits() > 0);
            assertTrue(t3Tp.stats().compiledTier4Shapes() >= 1 && t3Tp.stats().tier4Hits() > 0);
            assertTrue(t4Rot.stats().compiledTier4Shapes() >= 1 && t4Rot.stats().tier4Hits() > 0);
            assertTrue(t5Ret.stats().compiledTier4Shapes() >= 1 && t5Ret.stats().tier4Hits() > 0);
        }

        assertEquals(2000, totalIterations);
        assertTrue(totalTier4Hits >= 400,
                "Expected substantial Tier-4 fused hits across 2,000 fuzz iterations, got " + totalTier4Hits);
    }

    // =========================================================================
    // 9b. Grammar-Agnostic FirstCharRule, Frontier Elimination & Boundary Guard Soundness
    // =========================================================================

    @Test
    void grammarAgnosticFirstCharAndFrontierGuardSoundness() {
        TestBrigadierFixture fx = new TestBrigadierFixture();
        BrigadierIncrementalMacroEngine<TestSource> engine = BrigadierIncrementalMacroEngine.create(
                fx.dispatcher, TestPackratArgumentBindings.createFixtureRegistry(fx), fx.unpacker);
        TestSource src = new TestSource("soundness", new ArrayList<>());

        // 1. Verify FirstCharSpaceAnalyzer derives exact firstChars from Rule.FirstCharRule universally
        Dictionary<TrackedInput> dict = new Dictionary<>();
        CoordsPackratGrammar.CoordsRules<TrackedInput> cRules = CoordsPackratGrammar.install(dict);
        SnbtPackratGrammar.SnbtRules<TrackedInput> sRules = com.mcfjit.frontend.packrat.grammar.StandaloneSnbtHostOps.installSnbt(dict);
        assertArrayEquals(new char[]{'^'}, FirstCharSpaceAnalyzer.possibleFirstChars(cRules.caretCoordRule()));
        assertEquals(FirstCharSpaceAnalyzer.NEVER_CONTAINS_SPACE, FirstCharSpaceAnalyzer.analyze(cRules.caretCoordRule()));
        assertArrayEquals(new char[]{'"', '\''}, FirstCharSpaceAnalyzer.possibleFirstChars(sRules.quotedStringRule()));
        assertEquals(FirstCharSpaceAnalyzer.onlyIfFirstCharIn('"', '\''),
                FirstCharSpaceAnalyzer.analyze(sRules.quotedStringRule()));

        // Brand-new custom Rule.startingWith rule is analyzed automatically with zero grammar registration
        NamedRule<TrackedInput, String> customAtBang = dict.put(
                Atom.of("test:custom_at_bang"),
                Rule.startingWith(new char[]{'!', '@'}, false, st -> {
                    st.input().skip();
                    return "ok";
                })
        );
        assertArrayEquals(new char[]{'!', '@'}, FirstCharSpaceAnalyzer.possibleFirstChars(customAtBang));
        assertEquals(FirstCharSpaceAnalyzer.NEVER_CONTAINS_SPACE, FirstCharSpaceAnalyzer.analyze(customAtBang));

        // 2. Static-@s frontier guard elimination vs dynamic target vs suffix-touching boundary
        ExtractedSpine<TestSource> staticTp = extractSampleSpine(
                engine, "tp @s ~$(dx) ~ ~$(dz)", Map.of("dx", "5", "dz", "-3"), src, 0);
        assertNotNull(staticTp);
        assertTrue(staticTp.guardPlan().supportsZeroStringifyFastPath());
        assertTrue(staticTp.guardPlan().guards().stream().noneMatch(SpineGuardSpec.EarlierUsableArgGuard.class::isInstance),
                "Static `@s ` before ~$(dx) MUST eliminate EarlierUsableArgGuard via TemplateInvariantFrontier");

        ExtractedSpine<TestSource> dynTargetTp = extractSampleSpine(
                engine, "tp $(target) ~$(dx) ~ ~$(dz)", Map.of("target", "@s", "dx", "5", "dz", "-3"), src, 0);
        assertNotNull(dynTargetTp);
        assertTrue(dynTargetTp.guardPlan().guards().stream().anyMatch(SpineGuardSpec.EarlierUsableArgGuard.class::isInstance),
                "Dynamic $(target) MUST retain EarlierUsableArgGuard");
        assertTrue(dynTargetTp.guardPlan().supportsZeroStringifyFastPath(),
                "Phase 1: localized EarlierUsableArgGuard keeps `tp $(target) ~$(dx) ~ ~$(dz)` in Mode-1");

        ExtractedSpine<TestSource> suffixTp = extractSampleSpine(
                engine, "tp @s$(suf) ~$(dx) ~ ~$(dz)", Map.of("suf", "", "dx", "5", "dz", "-3"), src, 0);
        assertNotNull(suffixTp);
        assertTrue(suffixTp.guardPlan().guards().stream()
                        .anyMatch(g -> g instanceof SpineGuardSpec.EarlierUsableArgGuard e && e.localSpan() != null),
                "Variable $(suf) touching `@s` end boundary MUST retain a localized EarlierUsableArgGuard");

        // 3. Direct runtime helper edge cases: NaN/Infinity, empty vars, EOF, adjacent vars (-2)
        char[] forbidNI = new char[]{'I', 'N'};
        assertTrue(FusedMacroRuntimeHelper.firstCharNotIn(42, forbidNI, ' ', false, fx.unpacker));
        assertTrue(FusedMacroRuntimeHelper.firstCharNotIn(3.5, forbidNI, ' ', false, fx.unpacker));
        assertFalse(FusedMacroRuntimeHelper.firstCharNotIn(Double.NaN, forbidNI, ' ', false, fx.unpacker),
                "Double.NaN stringifies to 'NaN' starting with 'N' and MUST NOT bypass forbidden {'I','N'}!");
        assertFalse(FusedMacroRuntimeHelper.firstCharNotIn(Double.POSITIVE_INFINITY, forbidNI, ' ', false, fx.unpacker),
                "Double.POSITIVE_INFINITY stringifies to 'Infinity' starting with 'I' and MUST NOT bypass forbidden {'I','N'}!");
        assertFalse(FusedMacroRuntimeHelper.firstCharNotIn(Float.NaN, forbidNI, ' ', false, fx.unpacker));

        // Empty variable boundary semantics
        char[] forbidCaret = new char[]{'^'};
        assertTrue(FusedMacroRuntimeHelper.firstCharNotIn("", forbidCaret, ' ', false, fx.unpacker));
        assertFalse(FusedMacroRuntimeHelper.firstCharNotIn("", forbidCaret, '^', false, fx.unpacker));
        assertTrue(FusedMacroRuntimeHelper.firstCharNotIn("", forbidCaret, -1, false, fx.unpacker)); // EOF passes
        assertFalse(FusedMacroRuntimeHelper.firstCharNotIn("", forbidCaret, -2, false, fx.unpacker)); // adjacent var deopts!

        assertTrue(FusedMacroRuntimeHelper.firstCharNotWhitespace(42, '}', fx.unpacker));
        assertTrue(FusedMacroRuntimeHelper.firstCharNotWhitespace("", '}', fx.unpacker));
        assertFalse(FusedMacroRuntimeHelper.firstCharNotWhitespace("", ' ', fx.unpacker));
        assertTrue(FusedMacroRuntimeHelper.firstCharNotWhitespace("", -1, fx.unpacker)); // EOF passes
        assertFalse(FusedMacroRuntimeHelper.firstCharNotWhitespace("", -2, fx.unpacker)); // adjacent var deopts!
        assertFalse(FusedMacroRuntimeHelper.firstCharNotWhitespace(" 42", '}', fx.unpacker));

        // 4. End-to-end adjacent variable soundness: `tp @s $(a)$(b) 64 0` and `data merge storage ns:db {hot:$(a)$(b)}`
        Tier4FusedMacroLine<TestSource> adjTp = new Tier4FusedMacroLine<>(
                engine, StringTemplateParser.parse("tp @s $(a)$(b) 64 0"), List.of("a", "b"),
                BrigadierToIrLifter.LiftOptions.DEFAULT, capturingPhase2Compiler(null));
        for (int i = 0; i < 2; i++) {
            assertTrue(adjTp.evaluateAndLearnFallback(src, new Object[]{"10", ""}, Map.of("a", "10", "b", "")).succeeded());
        }
        Phase2Capture cap = new Phase2Capture();
        assertTrue(adjTp.tryExecuteFused(src, new Object[]{"15", ""}, cap, null, null, 0, 0, 0, 0, 0, 0));
        assertArrayEquals(new Object[]{15.0}, cap.lastHoles);
        // Empty `a` with adjacent `b` MUST deopt cleanly (cannot bypass caret guard via `a="", b="^1"`)!
        assertFalse(adjTp.tryExecuteFused(src, new Object[]{"", "^1"}, cap, null, null, 0, 0, 0, 0, 0, 0));
        // Non-empty `b` MUST deopt cleanly (mustBeEmptyVars guard)!
        assertFalse(adjTp.tryExecuteFused(src, new Object[]{"15", "0"}, cap, null, null, 0, 0, 0, 0, 0, 0));

        // 5. Prefixed rotation `rotate @s ~$(yaw) ~$(pitch)` statically disjoint from sibling literal "facing" -> Mode-1!
        ExtractedSpine<TestSource> preRotEx = extractSampleSpine(
                engine, "rotate @s ~$(yaw) ~$(pitch)", Map.of("yaw", "15", "pitch", "-5"), src, 0);
        assertNotNull(preRotEx);
        assertTrue(preRotEx.guardPlan().supportsZeroStringifyFastPath(),
                "Expected Mode-1 zero-stringify for prefixed rotation `rotate @s ~$(yaw) ~$(pitch)`");
    }

    // =========================================================================
    // 10. Microbenchmark: Vanilla dispatcher.parse vs Tier-3 ASM Spine vs Tier-4 Fused Invoker
    // =========================================================================

    @Test
    void microbenchmarkVanillaVsTier3AsmSpineVsTier4FusedInvoker() {
        TestBrigadierFixture fx = new TestBrigadierFixture();
        BrigadierIncrementalMacroEngine<TestSource> engine = BrigadierIncrementalMacroEngine.create(
                fx.dispatcher, TestPackratArgumentBindings.createFixtureRegistry(fx), fx.unpacker);
        TestSource src = new TestSource("bench", new ArrayList<>());
        IrPhase2Compiler fastPhase2 = FusedMacroTestCompiler.phase2Stub(ignoredIr -> BENCH_PHASE2_MH);

        String sbTpl = "execute as @e[type=armor_stand] run scoreboard players $(op) @s pts $(val)";
        String snbtTpl = buildFiftyKeySnbtTemplate();
        String tpPreTpl = "tp @s ~$(dx) ~ ~$(dz)";
        String tpUnpreTpl = "tp @s $(x) $(y) $(z)";

        System.out.println("=== Tier-4 Fused Parse-ASM <-> IR-ASM Microbenchmark (ns/op) ===");
        runBenchScenario(
                "1. Structural Scoreboard (Mode-1 Zero-Stringify)",
                fx, engine, src, fastPhase2, sbTpl, List.of("op", "val"), true,
                i -> new Object[]{"add", i},
                i -> Map.of("op", "add", "val", i),
                i -> "execute as @e[type=armor_stand] run scoreboard players add @s pts " + i
        );
        runBenchScenario(
                "2. 50-Key Partially-Static SNBT (Mode-1 NBT_NUMBER)",
                fx, engine, src, fastPhase2, snbtTpl, List.of("v"), true,
                i -> new Object[]{i},
                i -> Map.of("v", i),
                new java.util.function.IntFunction<>() {
                    final String prefix = snbtTpl.substring(0, snbtTpl.indexOf("$(v)"));
                    final String suffix = snbtTpl.substring(snbtTpl.indexOf("$(v)") + 4);
                    @Override public String apply(int i) { return prefix + i + suffix; }
                }
        );
        runBenchScenario(
                "3a. Prefixed Coords `tp @s ~$(dx) ~ ~$(dz)` (Mode-1)",
                fx, engine, src, fastPhase2, tpPreTpl, List.of("dx", "dz"), true,
                i -> new Object[]{i, -i},
                i -> Map.of("dx", i, "dz", -i),
                i -> "tp @s ~" + i + " ~ ~" + (-i)
        );
        runBenchScenario(
                "3b. Unprefixed Coords `tp @s $(x) $(y) $(z)` (Mode-1)",
                fx, engine, src, fastPhase2, tpUnpreTpl, List.of("x", "y", "z"), true,
                i -> new Object[]{i, 64, -i},
                i -> Map.of("x", i, "y", 64, "z", -i),
                i -> "tp @s " + i + " 64 " + (-i)
        );
    }

    private static void runBenchScenario(
            String label,
            TestBrigadierFixture fx,
            BrigadierIncrementalMacroEngine<TestSource> engine,
            TestSource src,
            IrPhase2Compiler fastPhase2,
            String templateBody,
            List<String> paramNames,
            boolean expectMode1,
            java.util.function.IntFunction<Object[]> rawArgsGen,
            java.util.function.IntFunction<Map<String, Object>> mapArgsGen,
            java.util.function.IntFunction<String> expandedGen
    ) {
        final int warmup = 4_000;
        final int measure = 25_000;

        CompiledMacroLine<TestSource> tier3Line = engine.compileLine(templateBody);
        Tier4FusedMacroLine<TestSource> tier4Line = new Tier4FusedMacroLine<>(
                engine, StringTemplateParser.parse(templateBody), paramNames,
                BrigadierToIrLifter.LiftOptions.DEFAULT, fastPhase2);

        // Pre-promote Tier-3 and Tier-4
        for (int i = 1; i <= 3; i++) {
            assertTrue(tier3Line.instantiate(src, mapArgsGen.apply(i)).succeeded());
            assertTrue(tier4Line.evaluateAndLearnFallback(src, rawArgsGen.apply(i), mapArgsGen.apply(i)).succeeded());
        }
        assertTrue(tier4Line.stats().compiledTier4Shapes() >= 1, "Expected Tier-4 promotion for " + label);
        if (expectMode1) {
            assertTrue(tier4Line.stats().compiledZeroStringifyShapes() >= 1,
                    "Expected Mode-1 zero-stringify promotion for " + label);
        }

        // Pre-allocate argument rings so measurement reflects parse/guard/dispatch overhead cleanly
        final int ringSize = 256;
        Object[][] rawRing = new Object[ringSize][];
        @SuppressWarnings("unchecked")
        Map<String, Object>[] mapRing = new Map[ringSize];
        String[] expRing = new String[ringSize];
        for (int i = 0; i < ringSize; i++) {
            int val = (i % 128) + 1;
            rawRing[i] = rawArgsGen.apply(val);
            mapRing[i] = mapArgsGen.apply(val);
            expRing[i] = expandedGen.apply(val);
        }

        // Warmup all 3 tiers
        Phase2Capture cap = new Phase2Capture();
        long sink = 0;
        for (int i = 0; i < warmup; i++) {
            int idx = i & (ringSize - 1);
            ContextChain<TestSource> vc = vanillaParse(fx.dispatcher, expRing[idx], src);
            if (vc != null) sink++;
            LineEvalResult<TestSource> t3 = tier3Line.instantiate(src, mapRing[idx]);
            if (t3.succeeded()) sink++;
            if (tier4Line.tryExecuteFused(src, rawRing[idx], cap, null, null, 0, 0, 0, 0, 0, 0)) sink++;
        }
        assertTrue(sink > 0);

        // Measure Vanilla dispatcher.parse
        long t0 = System.nanoTime();
        int vOk = 0;
        for (int i = 0; i < measure; i++) {
            if (vanillaParse(fx.dispatcher, expRing[i & (ringSize - 1)], src) != null) {
                vOk++;
            }
        }
        long vanillaNs = System.nanoTime() - t0;

        // Measure Tier-3 ASM Spine
        long t1 = System.nanoTime();
        int t3Ok = 0;
        for (int i = 0; i < measure; i++) {
            if (tier3Line.instantiate(src, mapRing[i & (ringSize - 1)]).succeeded()) {
                t3Ok++;
            }
        }
        long tier3Ns = System.nanoTime() - t1;

        // Measure Tier-4 Fused Invoker
        cap.callCount = 0;
        long t2 = System.nanoTime();
        int t4Ok = 0;
        for (int i = 0; i < measure; i++) {
            if (tier4Line.tryExecuteFused(src, rawRing[i & (ringSize - 1)], cap, null, null, 0, 0, 0, 0, 0, 0)) {
                t4Ok++;
            }
        }
        long tier4Ns = System.nanoTime() - t2;

        assertEquals(measure, vOk);
        assertEquals(measure, t3Ok);
        assertEquals(measure, t4Ok);
        assertEquals(measure, cap.callCount);

        double vanillaNsOp = (double) vanillaNs / measure;
        double tier3NsOp = (double) tier3Ns / measure;
        double tier4NsOp = (double) tier4Ns / measure;
        System.out.printf(
                "  %-62s | Vanilla: %7.1f ns/op | Tier-3 ASM: %7.1f ns/op (%.2fx) | Tier-4 Fused: %6.1f ns/op (%.2fx vs Vanilla, %.2fx vs T3) | sink=%d%n",
                label,
                vanillaNsOp,
                tier3NsOp, vanillaNsOp / Math.max(1.0, tier3NsOp),
                tier4NsOp, vanillaNsOp / Math.max(1.0, tier4NsOp), tier3NsOp / Math.max(1.0, tier4NsOp),
                cap.benchSink
        );
    }

    // =========================================================================
    // 11. Universal Type-Erased Partial Evaluation + Bug Regression Suite
    // =========================================================================

    @Test
    void opaqueNullSentinelTerminalExecuteIfBoundaryCrossAndBlueprintBridgeSoundness() throws Exception {
        // A. OpaqueArgumentRule returning legitimate null (mirrors MC 1.21.11 ResourceOrIdArgument
        //    with empty registry lookup) MUST succeed in Packrat, materialize real null, and bridge cleanly!
        ArgumentType<Object> nullableArg = reader -> {
            int s = reader.getCursor();
            while (reader.canRead() && reader.peek() != ' ') reader.skip();
            if (reader.getCursor() == s) {
                throw CommandSyntaxException.BUILT_IN_EXCEPTIONS.dispatcherExpectedArgumentSeparator()
                        .createWithContext(reader);
            }
            return null; // Legitimate Brigadier null parsed result!
        };

        // B. Boundary-peeking argument: peeks 1 char past terminating ' ' when token starts with "peek"
        //    (tests IsolatedSpanTrackedInput soundness!)
        ArgumentType<String> peekingArg = reader -> {
            int s = reader.getCursor();
            while (reader.canRead() && reader.peek() != ' ') reader.skip();
            if (reader.getCursor() == s) {
                throw CommandSyntaxException.BUILT_IN_EXCEPTIONS.dispatcherExpectedArgumentSeparator()
                        .createWithContext(reader);
            }
            String word = reader.getString().substring(s, reader.getCursor());
            if (word.startsWith("peek") && reader.canRead(2) && reader.peek(1) == '!') {
                // Intentionally peeks past the single terminating space into next segment!
                return word + "_BANG";
            }
            return word;
        };

        CommandDispatcher<TestSource> d = new CommandDispatcher<>();
        AtomicReference<Object> capturedNullArg = new AtomicReference<>("UNSET");
        d.register(LiteralArgumentBuilder.<TestSource>literal("lootmod")
                .then(RequiredArgumentBuilder.<TestSource, Object>argument("ref", nullableArg)
                        .executes(c -> {
                            try {
                                capturedNullArg.set(c.getArgument("ref", Object.class));
                            } catch (NullPointerException expectedForNullParsedArg) {
                                // Brigadier's CommandContext.getArgument invokes result.getClass() when result == null!
                                capturedNullArg.set(null);
                            }
                            return 7;
                        })));
        d.register(LiteralArgumentBuilder.<TestSource>literal("peekcmd")
                .then(RequiredArgumentBuilder.<TestSource, String>argument("tok", peekingArg)
                        .then(LiteralArgumentBuilder.<TestSource>literal("!end").executes(c -> 1))
                        .then(LiteralArgumentBuilder.<TestSource>literal("end").executes(c -> 2))));

        // C. Terminal `execute if` WITHOUT `run` (redirect node that ALSO has a terminal command!)
        var execRoot = d.register(LiteralArgumentBuilder.<TestSource>literal("execute"));
        d.register(LiteralArgumentBuilder.<TestSource>literal("execute")
                .then(LiteralArgumentBuilder.<TestSource>literal("if")
                        .then(LiteralArgumentBuilder.<TestSource>literal("entity")
                                .then(RequiredArgumentBuilder.<TestSource, TestBrigadierFixture.TestSelector>argument(
                                                "target", new TestBrigadierFixture.TestEntityArg())
                                        .redirect(execRoot)
                                        .executes(c -> 1)))));

        // D. Partial-composite non-native leaf command (`summon` with Vec3 + 50-key SNBT)
        AtomicReference<Object> capturedCoords = new AtomicReference<>();
        AtomicReference<Object> capturedNbt = new AtomicReference<>();
        d.register(LiteralArgumentBuilder.<TestSource>literal("summon")
                .then(LiteralArgumentBuilder.<TestSource>literal("pig")
                        .then(RequiredArgumentBuilder.<TestSource, TestCoords>argument("pos", new TestCoordsArg())
                                .then(RequiredArgumentBuilder.<TestSource, Object>argument(
                                                "nbt", new TestBrigadierFixture.TestCompoundOnlyArg())
                                        .executes(c -> {
                                            capturedCoords.set(c.getArgument("pos", Object.class));
                                            capturedNbt.set(c.getArgument("nbt", Object.class));
                                            return 1;
                                        })))));

        TestBrigadierFixture helperFx = new TestBrigadierFixture();
        BrigadierIncrementalMacroEngine<TestSource> engine = BrigadierIncrementalMacroEngine.create(
                d, TestPackratArgumentBindings.createFixtureRegistry(helperFx), helperFx.unpacker);
        TestSource src = new TestSource("op", new ArrayList<>());

        // 1. Verify OpaqueArgumentRule legitimate null parses cleanly across Packrat + Tier-3 + Tier-4 Blueprint!
        var nullLine = engine.compileLine("lootmod $(r)");
        for (int i = 0; i < 4; i++) {
            LineEvalResult<TestSource> r = nullLine.instantiate(src, Map.of("r", "demo:loot_" + i));
            assertTrue(r.succeeded(), "Packrat MUST accept legitimate null from ArgumentType.parse");
            // Exact Brigadier parity: CommandContext.getArgument throws NPE on null result (NOT IllegalArgumentException!)
            assertThrows(NullPointerException.class,
                    () -> r.chain().getTopContext().getArgument("ref", Object.class),
                    "Materialized ParsedArgument MUST unwrap NULL_PARSED_VALUE back to real null");
        }
        ExtractedSpine<TestSource> nullEx = extractSampleSpine(engine, "lootmod $(r)", Map.of("r", "demo:loot_0"), src, 0);
        assertNotNull(nullEx);
        assertTrue(nullEx.guardPlan().supportsZeroStringifyFastPath());
        BrigadierToIrLifter.LiftedSpineIr nullLifted = new BrigadierToIrLifter().liftExtractedSpine(
                new ResourceId("test", "null_bp"), nullEx, 1, helperFx.unpacker, BrigadierToIrLifter.LiftOptions.DEFAULT);
        assertNotNull(nullLifted);
        IrOp.Intrinsic nullIntr = (IrOp.Intrinsic) nullLifted.irFunction().body().ops().getFirst();
        @SuppressWarnings("unchecked")
        ParameterizedChainBlueprint<TestSource> nullBp =
                (ParameterizedChainBlueprint<TestSource>) ((Expr.Const) nullIntr.args().getFirst()).value();
        var nullGuard = FusedMacroTestCompiler.<TestSource>compileGuard(
                FusedMacroGuardCompiler.LineSpec.identity(nullEx.template(), nullEx.guardPlan()),
                helperFx.unpacker, 16);
        Object[] nullHoles = new Object[1];
        assertTrue(nullGuard.guard().validateAndExtract(
                src, null, new Object[]{"demo:other"}, nullHoles, IncrementalParseState.createReusable()));
        ContextChain<TestSource> nullChain = nullBp.instantiate(src, nullHoles, helperFx.unpacker);
        assertNotNull(nullChain);
        assertEquals(7, nullChain.getTopContext().getCommand().run(nullChain.getTopContext()));
        assertNull(capturedNullArg.get(), "Blueprint MUST pass real null to Command.run");

        // 2. Verify boundary-peeking ArgumentType:
        //    - When followed by static text to EOF (`peekcmd $(t) !end`), staticSuffix = " !end" + EOF -> SOUND!
        //    - When followed by ANOTHER dynamic variable (`peekcmd $(t) $(suf)`), peeking past `' '` crosses
        //      into `$(suf)` and MUST trip crossedBoundary -> zero-side-effect deopt!
        ExtractedSpine<TestSource> peekStaticEx = extractSampleSpine(engine, "peekcmd $(t) !end", Map.of("t", "peek1"), src, 0);
        assertNotNull(peekStaticEx);
        assertTrue(peekStaticEx.guardPlan().supportsZeroStringifyFastPath());
        var peekStaticGuard = FusedMacroTestCompiler.<TestSource>compileGuard(
                FusedMacroGuardCompiler.LineSpec.identity(peekStaticEx.template(), peekStaticEx.guardPlan()),
                helperFx.unpacker, 16);
        Object[] peekStaticHoles = new Object[1];
        assertTrue(peekStaticGuard.guard().validateAndExtract(
                src, null, new Object[]{"peek1"}, peekStaticHoles, IncrementalParseState.createReusable()),
                "Static suffix '!end' to EOF is compile-time invariant -> peeking into staticSuffix is sound!");
        assertEquals("peek1_BANG", peekStaticHoles[0]);

        ExtractedSpine<TestSource> peekDynEx = extractSampleSpine(
                engine, "peekcmd $(t) $(suf)", Map.of("t", "safe", "suf", "!end"), src, 0);
        assertNotNull(peekDynEx);
        assertTrue(peekDynEx.guardPlan().supportsZeroStringifyFastPath());
        var peekDynGuard = FusedMacroTestCompiler.<TestSource>compileGuard(
                FusedMacroGuardCompiler.LineSpec.identity(peekDynEx.template(), peekDynEx.guardPlan()),
                helperFx.unpacker, 16);
        Object[] peekDynHoles = new Object[1];
        assertTrue(peekDynGuard.guard().validateAndExtract(
                src, null, new Object[]{"other", "!end"}, peekDynHoles, IncrementalParseState.createReusable()));
        assertEquals("other", peekDynHoles[0]);
        assertFalse(peekDynGuard.guard().validateAndExtract(
                src, null, new Object[]{"peekme", "!end"}, peekDynHoles, IncrementalParseState.createReusable()),
                "ArgumentType peeking past `' '` into another variable $(suf) MUST trip crossedBoundary and deopt!");

        // 3. Verify terminal `execute if entity $(e)` (redirect node WITH terminal command, NO `run`)
        //    executes cleanly via Frontier Packrat AND promotes to Tier-4 Mode-1!
        var termExecLine = engine.compileLine("execute if entity $(e)");
        String[] termSels = {"@s", "@a", "@p", "@e[tag=a]", "@e[tag=b]", "@e[tag=c]"};
        for (int i = 0; i < termSels.length; i++) {
            LineEvalResult<TestSource> r = termExecLine.instantiate(src, Map.of("e", termSels[i]));
            assertTrue(r.succeeded(), "Terminal execute if MUST succeed at iter " + i);
        }
        ExtractedSpine<TestSource> termEx = extractSampleSpine(
                engine, "execute if entity $(e)", Map.of("e", "@s"), src, 0);
        assertNotNull(termEx);
        assertTrue(termEx.guardPlan().supportsZeroStringifyFastPath(),
                "Single-var delimited entity selector MUST promote to Mode-1 isolated parse");

        // 4. Verify ParameterizedChainBlueprint materializes partial-composite Vec3 + SNBT directly!
        String summonTpl = "summon pig ~$(dx) ~1 ~$(dz) {a:1,b:2,hot:$(v)}";
        ExtractedSpine<TestSource> sumEx = extractSampleSpine(
                engine, summonTpl, Map.of("dx", "3.5", "dz", "-2", "v", "99"), src, 0);
        assertNotNull(sumEx);
        assertTrue(sumEx.guardPlan().supportsZeroStringifyFastPath(),
                "Partial Vec3 + partial SNBT inside non-native summon MUST be Mode-1!");
        BrigadierToIrLifter.LiftedSpineIr sumLifted = new BrigadierToIrLifter().liftExtractedSpine(
                new ResourceId("test", "summon_bp"), sumEx, 1, helperFx.unpacker, BrigadierToIrLifter.LiftOptions.DEFAULT);
        assertNotNull(sumLifted);
        assertFalse(sumLifted.fullyNative());
        IrOp.Intrinsic sumIntr = (IrOp.Intrinsic) sumLifted.irFunction().body().ops().getFirst();
        @SuppressWarnings("unchecked")
        ParameterizedChainBlueprint<TestSource> sumBp =
                (ParameterizedChainBlueprint<TestSource>) ((Expr.Const) sumIntr.args().getFirst()).value();
        var sumGuard = FusedMacroTestCompiler.<TestSource>compileGuard(
                FusedMacroGuardCompiler.LineSpec.identity(sumEx.template(), sumEx.guardPlan()),
                helperFx.unpacker, 16);
        Object[] sumHoles = new Object[sumEx.guardPlan().holes().size()];
        assertTrue(sumGuard.guard().validateAndExtract(
                src, null, new Object[]{12.25, -4.5, 777}, sumHoles, IncrementalParseState.createReusable()));
        ContextChain<TestSource> sumChain = sumBp.instantiate(src, sumHoles, helperFx.unpacker);
        assertNotNull(sumChain);
        assertEquals(1, sumChain.getTopContext().getCommand().run(sumChain.getTopContext()));
        TestCoords tc = (TestCoords) capturedCoords.get();
        assertEquals(12.25, tc.x(), 1e-9);
        assertEquals(1.0, tc.y(), 1e-9);
        assertEquals(-4.5, tc.z(), 1e-9);
        assertTrue(tc.relX() && tc.relY() && tc.relZ());
        NbtValue.NbtCompound cmp = (NbtValue.NbtCompound) capturedNbt.get();
        assertEquals(new NbtValue.NbtInt(777), cmp.entries().get("hot"));
        assertEquals(new NbtValue.NbtInt(1), cmp.entries().get("a"));

        // 5. Verify Mode-1 IsolatedVarTrackedInput accepts positiveLookahead(' ') on whole-var
        //    WrappedActionNode (e.g. `summon pig $(pos) {a:1}` with pos="~1 ~2 ~3") while still
        //    rejecting trailing-token injection (`"~1 ~2 ~3 extra"`)!
        ExtractedSpine<TestSource> wholePosEx = extractSampleSpine(
                engine, "summon pig $(pos) {a:1}", Map.of("pos", "~1 ~2 ~3"), src, 0);
        assertNotNull(wholePosEx);
        assertTrue(wholePosEx.guardPlan().supportsZeroStringifyFastPath(),
                "Single-var delimited whole Vec3 MUST be Mode-1 isolated parse");
        var wholePosGuard = FusedMacroTestCompiler.<TestSource>compileGuard(
                FusedMacroGuardCompiler.LineSpec.identity(wholePosEx.template(), wholePosEx.guardPlan()),
                helperFx.unpacker, 16);
        Object[] wholePosHoles = new Object[1];
        assertTrue(wholePosGuard.guard().validateAndExtract(
                src, null, new Object[]{"~4 ~5 ~6"}, wholePosHoles, IncrementalParseState.createReusable()),
                "positiveLookahead(' ') on virtual trailing space MUST pass without tripping crossedBoundary");
        TestCoords wtc = (TestCoords) wholePosHoles[0];
        assertEquals(4.0, wtc.x(), 1e-9);
        assertEquals(5.0, wtc.y(), 1e-9);
        assertEquals(6.0, wtc.z(), 1e-9);
        assertFalse(wholePosGuard.guard().validateAndExtract(
                src, null, new Object[]{"~4 ~5 ~6 extra"}, wholePosHoles, IncrementalParseState.createReusable()),
                "Trailing-token injection in whole-var Vec3 MUST fail cursor == spanLen and deopt!");
    }

    @Test
    void waveR1PerHoleLocalSpanPolymorphicNbtAndZeroDoubleParseBlueprint() throws Exception {
        TestBrigadierFixture fx = new TestBrigadierFixture();
        AtomicInteger entityParseCount = new AtomicInteger(0);
        ArgumentType<TestBrigadierFixture.TestSelector> countingEntityArg = reader -> {
            entityParseCount.incrementAndGet();
            return new TestBrigadierFixture.TestEntityArg().parse(reader);
        };
        AtomicInteger customPathParseCount = new AtomicInteger(0);
        ArgumentType<String> countingPathArg = reader -> {
            customPathParseCount.incrementAndGet();
            int s = reader.getCursor();
            while (reader.canRead() && reader.peek() != ' ') reader.skip();
            if (reader.getCursor() == s) {
                throw CommandSyntaxException.BUILT_IN_EXCEPTIONS.dispatcherExpectedArgumentSeparator()
                        .createWithContext(reader);
            }
            return reader.getString().substring(s, reader.getCursor());
        };

        CommandDispatcher<TestSource> d = new CommandDispatcher<>();
        AtomicReference<Object> capturedTarget = new AtomicReference<>();
        AtomicReference<Object> capturedPath = new AtomicReference<>();
        AtomicReference<Object> capturedNbt = new AtomicReference<>();
        AtomicReference<Object> capturedCoords = new AtomicReference<>();
        d.register(LiteralArgumentBuilder.<TestSource>literal("give_custom")
                .then(RequiredArgumentBuilder.<TestSource, TestBrigadierFixture.TestSelector>argument("target", countingEntityArg)
                        .then(RequiredArgumentBuilder.<TestSource, String>argument("path", countingPathArg)
                                .then(RequiredArgumentBuilder.<TestSource, TestCoords>argument("pos", new TestCoordsArg())
                                        .then(RequiredArgumentBuilder.<TestSource, NbtValue>argument("nbt", new TestBrigadierFixture.TestNbtArg())
                                                .executes(c -> {
                                                    capturedTarget.set(c.getArgument("target", Object.class));
                                                    capturedPath.set(c.getArgument("path", Object.class));
                                                    capturedCoords.set(c.getArgument("pos", Object.class));
                                                    capturedNbt.set(c.getArgument("nbt", Object.class));
                                                    return 1;
                                                }))))));

        // 1. Combined partial-var local spans + zero-double-parse Blueprint + MergedArgsMap + 1-entry cache!
        BrigadierIncrementalMacroEngine<TestSource> engine = BrigadierIncrementalMacroEngine.create(
                d, TestPackratArgumentBindings.createFixtureRegistry(fx), fx.unpacker);
        TestSource src = new TestSource("op", new ArrayList<>());

        String tpl = "give_custom @e[tag=$(t)] block.items.\"$(item)\" ~-$(half).5 ~ ~ {i:$(props)}";
        ExtractedSpine<TestSource> ex = extractSampleSpine(
                engine, tpl,
                Map.of("t", "boss", "item", "stone", "half", "3", "props", "{a:1}"),
                src, 0);
        assertNotNull(ex);
        assertTrue(ex.guardPlan().supportsZeroStringifyFastPath(),
                "ALL partial-var holes (entity selector, opaque path, ~-$(half).5 coord, {i:$(props)} SNBT) MUST run without full-line expansion!");

        BrigadierToIrLifter.LiftedSpineIr lifted = new BrigadierToIrLifter().liftExtractedSpine(
                new ResourceId("test", "r1_combo"), ex, 1, fx.unpacker, BrigadierToIrLifter.LiftOptions.DEFAULT);
        assertNotNull(lifted);
        SpineGuardSpec.LineGuardPlan optimizedPlan = lifted.optimizeGuardPlan(ex.guardPlan());
        assertEquals(SpineHoleSpec.HoleKind.PARSED_VALUE, optimizedPlan.holes().get(0).kind(),
                "Blueprint-only entity selector hole MUST be promoted to PARSED_VALUE to eliminate double-parse!");

        IrOp.Intrinsic intr = (IrOp.Intrinsic) lifted.irFunction().body().ops().getFirst();
        @SuppressWarnings("unchecked")
        ParameterizedChainBlueprint<TestSource> bp =
                (ParameterizedChainBlueprint<TestSource>) ((Expr.Const) intr.args().getFirst()).value();

        var guardArt = FusedMacroTestCompiler.<TestSource>compileGuard(
                FusedMacroGuardCompiler.LineSpec.identity(ex.template(), optimizedPlan),
                fx.unpacker, 16);
        assertTrue(guardArt.allLinesZeroStringify());

        // Reset counters and execute with CHANGED values: entityParseCount MUST increment by EXACTLY 1 (zero double-parse!)
        entityParseCount.set(0);
        customPathParseCount.set(0);
        Object[] holes = new Object[guardArt.totalHoles()];
        assertTrue(guardArt.guard().validateAndExtract(
                src, null,
                new Object[]{"hero", "diamond", 5, "{k:99}"},
                holes, IncrementalParseState.createReusable()));
        assertEquals(1, entityParseCount.get(), "Phase 1 parses entity selector ONCE");
        assertEquals(1, customPathParseCount.get(), "Phase 1 parses local-span path ONCE");

        ContextChain<TestSource> chain1 = bp.instantiate(src, holes, fx.unpacker);
        assertNotNull(chain1);
        assertEquals(1, entityParseCount.get(), "Blueprint MUST reuse Phase-1 parsed selector with ZERO double-parse!");
        assertEquals(1, chain1.getTopContext().getCommand().run(chain1.getTopContext()));
        assertEquals("block.items.\"diamond\"", capturedPath.get());
        TestCoords tc1 = assertInstanceOf(TestCoords.class, capturedCoords.get());
        assertEquals(-5.5, tc1.x(), 1e-9);
        assertTrue(tc1.relX());
        assertEquals(NbtValue.parseSnbt("{i:{k:99}}"), capturedNbt.get());

        // Polymorphic {i:$(props)}: switching from compound -> int -> list MUST NOT DEOPT!
        assertTrue(guardArt.guard().validateAndExtract(
                src, null,
                new Object[]{"hero", "diamond", 5, 42},
                holes, IncrementalParseState.createReusable()));
        assertEquals(1, entityParseCount.get(), "1-entry LocalHoleCache avoids re-parsing unchanged @e[tag=hero]!");
        assertEquals(1, customPathParseCount.get(), "1-entry LocalHoleCache avoids re-parsing unchanged block.items.\"diamond\"!");
        ContextChain<TestSource> chain2 = bp.instantiate(src, holes, fx.unpacker);
        assertNotNull(chain2);
        chain2.getTopContext().getCommand().run(chain2.getTopContext());
        assertEquals(NbtValue.parseSnbt("{i:42}"), capturedNbt.get());

        assertTrue(guardArt.guard().validateAndExtract(
                src, null,
                new Object[]{"hero", "diamond", 5, "[1,2,3]"},
                holes, IncrementalParseState.createReusable()));
        ContextChain<TestSource> chain3 = bp.instantiate(src, holes, fx.unpacker);
        assertNotNull(chain3);
        chain3.getTopContext().getCommand().run(chain3.getTopContext());
        assertEquals(NbtValue.parseSnbt("{i:[1,2,3]}"), capturedNbt.get());

        // Injection into ~-$(half).5 (`half = "1 2"`) MUST fail cursor == spanLength and deopt!
        assertFalse(guardArt.guard().validateAndExtract(
                src, null,
                new Object[]{"hero", "diamond", "1 2", 42},
                holes, IncrementalParseState.createReusable()));

        // 2. Partial-var SNBT string `set value "$(mod)"` including empty string `""`!
        BrigadierIncrementalMacroEngine<TestSource> fxEngine = BrigadierIncrementalMacroEngine.create(
                fx.dispatcher, TestPackratArgumentBindings.createFixtureRegistry(fx), fx.unpacker);
        String strNbtTpl = "data modify storage ns:db mod set value \"$(mod)\"";
        ExtractedSpine<TestSource> strEx = extractSampleSpine(
                fxEngine, strNbtTpl, Map.of("mod", "bookshelf"), src, 0);
        assertNotNull(strEx);
        assertTrue(strEx.guardPlan().supportsZeroStringifyFastPath(),
                "Partial SNBT string `\"$(mod)\"` MUST run without full-line expansion");
        var strGuard = FusedMacroTestCompiler.<TestSource>compileGuard(
                FusedMacroGuardCompiler.LineSpec.identity(strEx.template(), strEx.guardPlan()),
                fx.unpacker, 16);
        Object[] strHoles = new Object[strGuard.totalHoles()];
        assertTrue(strGuard.guard().validateAndExtract(
                src, null, new Object[]{"my_module"}, strHoles, IncrementalParseState.createReusable()));
        assertEquals(new NbtValue.NbtString("my_module"), strHoles[0]);
        assertTrue(strGuard.guard().validateAndExtract(
                src, null, new Object[]{""}, strHoles, IncrementalParseState.createReusable()));
        assertEquals(new NbtValue.NbtString(""), strHoles[0]);
        assertFalse(strGuard.guard().validateAndExtract(
                src, null, new Object[]{"a\" extra"}, strHoles, IncrementalParseState.createReusable()));

        // 3. Exact-var CompoundTagArgument receiving raw String `"{}"` (fixes summon ... $(_) false deopt!)
        String sumTpl = "data merge storage ns:db $(_)";
        ExtractedSpine<TestSource> sumEx = extractSampleSpine(
                fxEngine, sumTpl, Map.of("_", "{a:1}"), src, 0);
        assertNotNull(sumEx);
        assertTrue(sumEx.guardPlan().supportsZeroStringifyFastPath());
        var sumGuard = FusedMacroTestCompiler.<TestSource>compileGuard(
                FusedMacroGuardCompiler.LineSpec.identity(sumEx.template(), sumEx.guardPlan()),
                fx.unpacker, 16);
        Object[] sumHoles = new Object[sumGuard.totalHoles()];
        assertTrue(sumGuard.guard().validateAndExtract(
                src, null, new Object[]{"{}"}, sumHoles, IncrementalParseState.createReusable()),
                "Exact-var NBT_COMPOUND receiving raw String '{}' MUST succeed instead of deopting!");
        assertEquals(NbtValue.parseSnbt("{}"), sumHoles[0]);
    }

    @Test
    void posAnchorHandlesEmptyVariableBoundariesAndLookaheadSoundness() {
        StringTemplateParser.ParsedTemplate tpl = StringTemplateParser.parse("tp @s $(x) $(y) $(z)$(opt_rot)");
        TemplateEditBuilder.ExpansionResult exp = TemplateEditBuilder.expandInitial(
                tpl, Map.of("x", "1", "y", "2", "z", "3", "opt_rot", ""));
        assertNotNull(exp);
        int len = exp.expandedText().length();
        assertEquals(11, len);

        PosAnchor zStart = PosAnchor.anchorStart(10, 11, exp.segStarts(), exp.varStarts(), exp.varEnds(), len);
        PosAnchor zEnd = PosAnchor.anchorEnd(10, 11, exp.segStarts(), exp.varStarts(), exp.varEnds(), len);
        assertEquals(new PosAnchor(2, 1, false), zStart);
        assertEquals(new PosAnchor(3, 0, false), zEnd);

        PosAnchor zLook = PosAnchor.anchorLookahead(zEnd, 11, 12, exp.segStarts(), exp.varStarts(), exp.varEnds(), len);
        assertEquals(PosAnchor.EOF_PLUS_ONE, zLook);

        assertArrayEquals(new int[]{3}, PosAnchor.emptyVarsInRange(10, 12, exp.varStarts(), exp.varEnds()));
        assertArrayEquals(new int[0], PosAnchor.emptyVarsInRange(6, 8, exp.varStarts(), exp.varEnds()));

        TemplateEditBuilder.ExpansionResult exp2 = TemplateEditBuilder.expandInitial(
                tpl, Map.of("x", "100", "y", "2", "z", "3", "opt_rot", " 90 0"));
        assertNotNull(exp2);
        assertNull(PosAnchor.anchorStart(7, 9, exp2.segStarts(), exp2.varStarts(), exp2.varEnds(),
                exp2.expandedText().length()));
        PosAnchor zEnd2 = PosAnchor.anchorEnd(12, 13, exp2.segStarts(), exp2.varStarts(), exp2.varEnds(),
                exp2.expandedText().length());
        assertNull(PosAnchor.anchorLookahead(zEnd2, 13, 15, exp2.segStarts(), exp2.varStarts(), exp2.varEnds(),
                exp2.expandedText().length()));
    }

    @Test
    void firstCharSpaceAnalyzerClassifiesSelectorScalarsStringsAndCyclesSoundly() {
        TestBrigadierFixture fx = new TestBrigadierFixture();
        ArgumentGrammarRegistry reg = TestPackratArgumentBindings.createFixtureRegistry(fx);
        Dictionary<CommandTrackedInput<TestSource>> dict = new Dictionary<>();

        NamedRule<CommandTrackedInput<TestSource>, Object> entityRule =
                reg.resolve(dict, new TestBrigadierFixture.TestEntityArg(), fx.unpacker);
        assertEquals(FirstCharSpaceAnalyzer.ALWAYS_POSSIBLE, FirstCharSpaceAnalyzer.analyze(entityRule));

        NamedRule<CommandTrackedInput<TestSource>, Object> intRule =
                reg.resolve(dict, IntegerArgumentType.integer(), fx.unpacker);
        assertEquals(FirstCharSpaceAnalyzer.NEVER_CONTAINS_SPACE, FirstCharSpaceAnalyzer.analyze(intRule));

        NamedRule<CommandTrackedInput<TestSource>, Object> wordRule =
                reg.resolve(dict, StringArgumentType.word(), fx.unpacker);
        assertEquals(FirstCharSpaceAnalyzer.NEVER_CONTAINS_SPACE, FirstCharSpaceAnalyzer.analyze(wordRule));

        NamedRule<CommandTrackedInput<TestSource>, Object> quotableRule =
                reg.resolve(dict, StringArgumentType.string(), fx.unpacker);
        assertEquals(FirstCharSpaceAnalyzer.onlyIfFirstCharIn('"', '\''),
                FirstCharSpaceAnalyzer.analyze(quotableRule));

        NamedRule<CommandTrackedInput<TestSource>, Object> greedyRule =
                reg.resolve(dict, StringArgumentType.greedyString(), fx.unpacker);
        assertEquals(FirstCharSpaceAnalyzer.ALWAYS_POSSIBLE, FirstCharSpaceAnalyzer.analyze(greedyRule));

        SnbtPackratGrammar.SnbtRules<CommandTrackedInput<TestSource>> snbt = com.mcfjit.frontend.packrat.grammar.StandaloneSnbtHostOps.installSnbt(dict);
        assertArrayEquals(new char[]{'{'}, FirstCharSpaceAnalyzer.possibleFirstChars(snbt.compoundRule()));
        assertArrayEquals(new char[]{'['}, FirstCharSpaceAnalyzer.possibleFirstChars(snbt.listRule()));
        assertArrayEquals(new char[]{'['}, FirstCharSpaceAnalyzer.possibleFirstChars(snbt.typedArrayRule()));

        Dictionary<TrackingStringReader> cycDict = new Dictionary<>();
        Atom<String> guardedRec = Atom.of("guarded_rec");
        NamedRule<TrackingStringReader, String> guardedFwd = cycDict.forward(guardedRec);
        cycDict.put(guardedRec, Term.alternative(
                Term.sequence(StringTerms.character('('), Term.named(guardedFwd, guardedRec), StringTerms.character(')')),
                StringTerms.charsWhile(c -> c == 'a', 1, guardedRec)
        ), scope -> scope.getOrThrow(guardedRec));
        assertEquals(FirstCharSpaceAnalyzer.onlyIfFirstCharIn('('), FirstCharSpaceAnalyzer.analyze(guardedFwd));

        Atom<String> unguardedRec = Atom.of("unguarded_rec");
        NamedRule<TrackingStringReader, String> unguardedFwd = cycDict.forward(unguardedRec);
        cycDict.put(unguardedRec, Term.alternative(
                Term.named(unguardedFwd, unguardedRec),
                StringTerms.charsWhile(c -> c == 'a', 1, unguardedRec)
        ), scope -> scope.getOrThrow(unguardedRec));
        assertEquals(FirstCharSpaceAnalyzer.ALWAYS_POSSIBLE, FirstCharSpaceAnalyzer.analyze(unguardedFwd));
    }

    // =========================================================================
    // Wave R4: Whole-Function Atomic Tier4FusedMacroFunction
    // =========================================================================

    @Test
    void waveR4WholeFunctionAtomicMixedStaticAndDynamicPromotionRollbackMegamorphicAndPermIsolation()
            throws CommandSyntaxException {
        TestBrigadierFixture fx = new TestBrigadierFixture();
        PackratEngineConfig cfg = new PackratEngineConfig(16, 2, 4, 16, 8, 256, 128);
        BrigadierIncrementalMacroEngine<TestSource> engine = BrigadierIncrementalMacroEngine.create(
                fx.dispatcher, TestPackratArgumentBindings.createFixtureRegistry(fx), fx.unpacker, cfg);
        TestSource src = new TestSource("atomic", new ArrayList<>());

        // 1. Mixed 5-line static + dynamic macro function (2 PlainLines + 3 DynamicLines)
        ContextChain<TestSource> plain1 = fx.parsePlain("scoreboard players set #base obj 10");
        ContextChain<TestSource> plain3 = fx.parsePlain("scoreboard players add #base obj 5");
        List<Tier4FusedMacroFunction.FunctionLine<TestSource>> fnLines = List.of(
                new Tier4FusedMacroFunction.FunctionLine.PlainLine<>(plain1, null, "scoreboard players set #base obj 10", 1),
                new Tier4FusedMacroFunction.FunctionLine.DynamicLine<>(
                        StringTemplateParser.parse("scoreboard players $(op) #base obj $(a)"),
                        "scoreboard players $(op) #base obj $(a)", 2),
                new Tier4FusedMacroFunction.FunctionLine.PlainLine<>(plain3, null, "scoreboard players add #base obj 5", 3),
                new Tier4FusedMacroFunction.FunctionLine.DynamicLine<>(
                        StringTemplateParser.parse("scoreboard players add #base obj $(b)"),
                        "scoreboard players add #base obj $(b)", 4),
                new Tier4FusedMacroFunction.FunctionLine.DynamicLine<>(
                        StringTemplateParser.parse("scoreboard players add #base obj $(c)"),
                        "scoreboard players add #base obj $(c)", 5)
        );

        List<IrFunction> compiledIrs = new ArrayList<>();
        Tier4FusedMacroFunction<TestSource> fusedFn = new Tier4FusedMacroFunction<>(
                ResourceId.of("r4", "mixed_atomic"),
                engine,
                fnLines,
                List.of("op", "a", "b", "c"),
                BrigadierToIrLifter.LiftOptions.DEFAULT,
                capturingPhase2Compiler(compiledIrs)
        );

        // Warmup with promotionThreshold=2 via single-parse atomic fallback
        for (int i = 1; i <= 2; i++) {
            Map<String, Object> argMap = Map.of("op", "add", "a", i, "b", i * 10, "c", i * 100);
            Object[] raw = new Object[]{"add", i, i * 10, i * 100};
            var eval = fusedFn.instantiateAndLearnFallback(src, raw, argMap);
            assertTrue(eval.succeeded(), "Atomic warmup call " + i + " must succeed");
            assertEquals(5, eval.chains().size());
        }

        assertEquals(1, compiledIrs.size(), "Whole mixed 5-line function must compile into ONE IrFunction");
        assertEquals(1, fusedFn.stats().compiledShapes());
        assertEquals(1, fusedFn.stats().compiledZeroStringifyShapes(),
                "Whole mixed function must compile in Mode-1 zero-stringify fast path");
        assertEquals(5, compiledIrs.get(0).body().ops().size(),
                "Compiled IrFunction must contain all 5 lines (2 static + 3 dynamic) in exact source order");

        // Lock-free whole-function Tier-4 execution extracts all 3 dynamic holes in one shot!
        Phase2Capture cap = new Phase2Capture();
        assertTrue(fusedFn.tryExecuteFused(
                src, new Object[]{"add", 7, 8, 9},
                cap, null, null, 0, 64, 0, 0f, 0f, 0));
        assertEquals(1, cap.callCount);
        assertArrayEquals(new Object[]{7, 8, 9}, cap.lastHoles);
        assertEquals(1L, fusedFn.stats().tier4Hits());

        // 2. All-or-nothing atomic rollback: line 5 fails guard (injection/type mismatch) ->
        //    ZERO Phase-2 calls (lines 1-4 NEVER run!), AND atomic fallback reports failedLineIndex == 4!
        assertFalse(fusedFn.tryExecuteFused(
                src, new Object[]{"add", 7, 8, "9 run say pwned"},
                cap, null, null, 0, 64, 0, 0f, 0f, 0));
        assertEquals(1, cap.callCount, "Atomic guard failure on line 5 MUST prevent lines 1-4 from running!");
        assertTrue(fusedFn.stats().tier4Deopts() > 0);

        var badAtomic = fusedFn.instantiateAndLearnFallback(
                src,
                new Object[]{"add", 7, 8, "9 run say pwned"},
                Map.of("op", "add", "a", 7, "b", 8, "c", "9 run say pwned"));
        assertFalse(badAtomic.succeeded(), "Atomic fallback must fail when line 5 is invalid");
        assertEquals(4, badAtomic.failedLineIndex(), "Must pinpoint failing line index 4");
        assertTrue(badAtomic.chains().isEmpty(), "Failed atomic fallback must return ZERO executable chains");

        // 3. Megamorphic line isolation: dynamic command head exceeding maxShapesPerLine (4) halts discovery!
        CommandDispatcher<TestSource> megaDisp = new CommandDispatcher<>();
        for (int k = 0; k < 8; k++) {
            final int id = k;
            megaDisp.register(LiteralArgumentBuilder.<TestSource>literal("cmd" + k)
                    .then(RequiredArgumentBuilder.<TestSource, Integer>argument("v", IntegerArgumentType.integer())
                            .executes(c -> id)));
        }
        BrigadierIncrementalMacroEngine<TestSource> megaEngine = BrigadierIncrementalMacroEngine.create(
                megaDisp, ArgumentGrammarRegistry.createDefault(), fx.unpacker, cfg);
        Tier4FusedMacroFunction<TestSource> megaFn = new Tier4FusedMacroFunction<>(
                ResourceId.of("r4", "megamorphic"),
                megaEngine,
                List.of(new Tier4FusedMacroFunction.FunctionLine.DynamicLine<>(
                        StringTemplateParser.parse("$(cmd) $(v)"), "$(cmd) $(v)", 1)),
                List.of("cmd", "v"),
                BrigadierToIrLifter.LiftOptions.DEFAULT,
                capturingPhase2Compiler(new ArrayList<>())
        );
        for (int k = 0; k < 6; k++) {
            Object[] raw = new Object[]{"cmd" + k, k};
            assertTrue(megaFn.observeAndLearnFromRawArgs(src, raw) || !megaFn.needsDiscovery(src));
        }
        assertTrue(megaFn.stats().hasMegamorphicLine(),
                "Exceeding maxShapesPerLine distinct line shapes MUST mark function megamorphic");
        assertFalse(megaFn.needsDiscovery(src),
                "Megamorphic function MUST halt whole-function discovery cleanly");

        // 4. Multi-permission scope isolation: admin-compiled whole function NEVER fires for guest!
        record PermSrc(int level) {}
        CommandDispatcher<PermSrc> permDisp = new CommandDispatcher<>();
        permDisp.register(LiteralArgumentBuilder.<PermSrc>literal("scoreboard")
                .requires(p -> p.level() >= 2)
                .then(LiteralArgumentBuilder.<PermSrc>literal("players")
                        .then(LiteralArgumentBuilder.<PermSrc>literal("add")
                                .then(RequiredArgumentBuilder.<PermSrc, String>argument("targets", StringArgumentType.word())
                                        .then(RequiredArgumentBuilder.<PermSrc, String>argument("objective", StringArgumentType.word())
                                                .then(RequiredArgumentBuilder.<PermSrc, Integer>argument("score", IntegerArgumentType.integer())
                                                        .executes(c -> 1)))))));
        McArgUnpacker permUnpacker = new McArgUnpacker() {
            @Override public Object permissionCacheKey(Object s) { return s instanceof PermSrc ps ? ps.level() : null; }
            @Override public ArgSpanKind classifyArgumentType(ArgumentType<?> t) { return fx.unpacker.classifyArgumentType(t); }
            @Override public CoordExpr unpackCoordinates(Object v) { return fx.unpacker.unpackCoordinates(v); }
            @Override public com.mcfjit.ir.model.RotExpr unpackRotation(Object v) { return fx.unpacker.unpackRotation(v); }
            @Override public com.mcfjit.ir.model.SelectorPlan unpackEntitySelector(Object v) { return fx.unpacker.unpackEntitySelector(v); }
            @Override public com.mcfjit.ir.model.ScoreHolder unpackScoreHolders(Object v) { return fx.unpacker.unpackScoreHolders(v); }
            @Override public com.mcfjit.ir.model.ScoreRange unpackIntRange(Object v) { return fx.unpacker.unpackIntRange(v); }
            @Override public NbtValue unpackNbtTag(Object v) { return fx.unpacker.unpackNbtTag(v); }
            @Override public com.mcfjit.ir.model.CompiledPath unpackNbtPath(Object v) { return fx.unpacker.unpackNbtPath(v); }
            @Override public com.mcfjit.ir.model.BlockMatcher unpackBlockMatcher(Object v) { return fx.unpacker.unpackBlockMatcher(v); }
            @Override public ResourceId unpackResourceId(Object v) { return fx.unpacker.unpackResourceId(v); }
            @Override public int unpackSwizzle(Object v) { return fx.unpacker.unpackSwizzle(v); }
            @Override public com.mcfjit.ir.model.ScoreArithKind unpackScoreOp(Object v) { return fx.unpacker.unpackScoreOp(v); }
            @Override public PredicatePayload unpackPredicateToJson(Object v) { return fx.unpacker.unpackPredicateToJson(v); }
            @Override public Object makeVec3Coordinates(double x, boolean rx, double y, boolean ry, double z, boolean rz, boolean loc) {
                return fx.unpacker.makeVec3Coordinates(x, rx, y, ry, z, rz, loc);
            }
            @Override public Object makeVec2Coordinates(double x, boolean rx, double z, boolean rz) {
                return fx.unpacker.makeVec2Coordinates(x, rx, z, rz);
            }
            @Override public Object makeRotation(float yaw, boolean ry, float pitch, boolean rp) {
                return fx.unpacker.makeRotation(yaw, ry, pitch, rp);
            }
            @Override public Number unwrapNumericTag(Object v) { return fx.unpacker.unwrapNumericTag(v); }
            @Override public String unwrapStringTag(Object v) { return fx.unpacker.unwrapStringTag(v); }
            @Override public Object copyCompoundTag(Object v) { return fx.unpacker.copyCompoundTag(v); }
            @Override public String stringifyVanillaTag(Object v) { return fx.unpacker.stringifyVanillaTag(v); }
        };
        BrigadierIncrementalMacroEngine<PermSrc> permEngine = BrigadierIncrementalMacroEngine.create(
                permDisp, ArgumentGrammarRegistry.createDefault(), permUnpacker, cfg);
        Tier4FusedMacroFunction<PermSrc> permFn = new Tier4FusedMacroFunction<>(
                ResourceId.of("r4", "perm_isolated"),
                permEngine,
                List.of(new Tier4FusedMacroFunction.FunctionLine.DynamicLine<>(
                        StringTemplateParser.parse("scoreboard players add p1 obj $(v)"),
                        "scoreboard players add p1 obj $(v)", 1)),
                List.of("v"),
                BrigadierToIrLifter.LiftOptions.DEFAULT,
                capturingPhase2Compiler(new ArrayList<>())
        );
        PermSrc admin = new PermSrc(4);
        PermSrc guest = new PermSrc(0);
        assertTrue(permFn.observeAndLearnFromRawArgs(admin, new Object[]{1}));
        assertTrue(permFn.observeAndLearnFromRawArgs(admin, new Object[]{2}));
        assertEquals(1, permFn.stats().compiledShapes());

        Phase2Capture permCap = new Phase2Capture();
        assertTrue(permFn.tryExecuteFused(admin, new Object[]{10}, permCap, null, null, 0, 64, 0, 0f, 0f, 0));
        assertEquals(1, permCap.callCount);
        assertFalse(permFn.tryExecuteFused(guest, new Object[]{10}, permCap, null, null, 0, 64, 0, 0f, 0f, 0),
                "Guest (level 0) MUST NEVER hit admin's compiled Tier4FusedMacroFunction shape!");
        assertEquals(1, permCap.callCount);
    }

    // =========================================================================
    // 14. Phase 1: Mode-1 Localized Guards, Safe LocalHoleCache, PARSED_VALUE & LiftedArg
    // =========================================================================

    @Test
    void phase1Mode1EarlierUsableArgGuardAndDynamicIgnoredNodeGuardStayZeroStringifyAndDeoptSoundly() {
        TestBrigadierFixture fx = new TestBrigadierFixture();
        TestSource src = new TestSource("tester", new ArrayList<>());
        PackratEngineConfig cfg = PackratEngineConfig.DEFAULT;
        BrigadierIncrementalMacroEngine<TestSource> engine = BrigadierIncrementalMacroEngine.create(
                fx.dispatcher, ArgumentGrammarRegistry.createDefault(), fx.unpacker, cfg);

        // 1. Vanilla TeleportCommand ordering: `targets` (EntityArgument) registered BEFORE `location` (Vec3Argument),
        //    so `tp $(x) $(y) $(z)` hits `EarlierUsableArgGuard` for `targets`!
        //    Phase 1 MUST keep `tp $(x) $(y) $(z)` in Mode-1 (`supportsZeroStringifyFastPath() == true`) while STILL
        //    deopting soundly whenever `$(x)` is an entity selector (`@s`, `@p`) or shadows into `tp <targets> ...`!
        CommandDispatcher<TestSource> mcOrderTpDisp = new CommandDispatcher<>();
        mcOrderTpDisp.register(LiteralArgumentBuilder.<TestSource>literal("tp")
                .then(RequiredArgumentBuilder.<TestSource, TestBrigadierFixture.TestSelector>argument(
                                "targets", new TestBrigadierFixture.TestEntityArg())
                        .then(RequiredArgumentBuilder.<TestSource, TestCoords>argument("location", new TestCoordsArg())
                                .executes(c -> 1))
                        .then(RequiredArgumentBuilder.<TestSource, TestBrigadierFixture.TestSelector>argument(
                                        "destination", new TestBrigadierFixture.TestEntityArg())
                                .executes(c -> 1)))
                .then(RequiredArgumentBuilder.<TestSource, TestCoords>argument("location", new TestCoordsArg())
                        .executes(c -> 1)));
        BrigadierIncrementalMacroEngine<TestSource> tpEngine = BrigadierIncrementalMacroEngine.create(
                mcOrderTpDisp, TestPackratArgumentBindings.createFixtureRegistry(fx), fx.unpacker, cfg);

        ExtractedSpine<TestSource> tpCoordsEx = extractSampleSpine(
                tpEngine, "tp $(x) $(y) $(z)", Map.of("x", "10", "y", "64", "z", "-5"), src, 0);
        assertNotNull(tpCoordsEx);
        assertTrue(tpCoordsEx.guardPlan().supportsZeroStringifyFastPath(),
                "Phase 1: `tp $(x) $(y) $(z)` MUST stay in Mode-1 (zeroStringifySafe == true)!");
        assertTrue(tpCoordsEx.guardPlan().guards().stream()
                        .anyMatch(g -> g instanceof SpineGuardSpec.EarlierUsableArgGuard e && e.localSpan() != null),
                "Expected localized EarlierUsableArgGuard on `tp $(x) $(y) $(z)`");

        Phase2Capture cap = new Phase2Capture();
        Tier4FusedMacroLine<TestSource> tpLine = new Tier4FusedMacroLine<>(
                tpEngine, StringTemplateParser.parse("tp $(x) $(y) $(z)"), List.of("x", "y", "z"),
                BrigadierToIrLifter.LiftOptions.DEFAULT, capturingPhase2Compiler(null));
        for (int i = 0; i < 2; i++) {
            assertTrue(tpLine.evaluateAndLearnFallback(
                    src, new Object[]{10 + i, 64, -5}, Map.of("x", 10 + i, "y", 64, "z", -5)).succeeded());
        }
        assertEquals(1, tpLine.stats().compiledZeroStringifyShapes(),
                "`tp $(x) $(y) $(z)` MUST compile as a Mode-1 zero-stringify shape");

        // Valid coordinates execute via Mode-1 fast path
        assertTrue(tpLine.tryExecuteFused(src, new Object[]{10.5, 64.0, -5.25}, cap, null, null, 0, 0, 0, 0, 0, 0));
        assertArrayEquals(new Object[]{10.5, 64.0, -5.25}, cap.lastHoles);
        int callsAfterValid = cap.callCount;

        // Adversarial shadowing: `$(x)` is `@s` or `@p` -> MUST deopt soundly (ZERO Phase-2 execution)!
        assertFalse(tpLine.tryExecuteFused(src, new Object[]{"@s", 64, -5}, cap, null, null, 0, 0, 0, 0, 0, 0),
                "`tp @s 64 -5` MUST deopt soundly");
        assertFalse(tpLine.tryExecuteFused(src, new Object[]{"@p", 64, -5}, cap, null, null, 0, 0, 0, 0, 0, 0),
                "`tp @p 64 -5` MUST deopt soundly");
        assertFalse(tpLine.tryExecuteFused(src, new Object[]{"@s", "10", "20 30"}, cap, null, null, 0, 0, 0, 0, 0, 0),
                "`tp @s 10 20 30` (shadows into `tp <targets> <location>`) MUST deopt via EarlierUsableArgGuard!");
        assertFalse(tpLine.tryExecuteFused(src, new Object[]{"@p", "@s", ""}, cap, null, null, 0, 0, 0, 0, 0, 0),
                "`tp @p @s` (shadows into `tp <targets> <destination>`) MUST deopt via EarlierUsableArgGuard!");
        assertEquals(callsAfterValid, cap.callCount, "Deopted calls MUST NOT invoke Phase 2");

        // Direct guard-only test on `tp $(x) $(y) $(z)` verifying EarlierUsableArgGuard specifically rejects
        // an input that shadows into `tp <targets> <destination>` or `tp <targets> <location>`!
        SpineGuardSpec.EarlierUsableArgGuard eag = tpCoordsEx.guardPlan().guards().stream()
                .filter(SpineGuardSpec.EarlierUsableArgGuard.class::isInstance)
                .map(SpineGuardSpec.EarlierUsableArgGuard.class::cast)
                .findFirst().orElseThrow();
        assertNotNull(eag.localSpan());
        int[] idSlots3 = new int[]{0, 1, 2};
        // Valid coord `10 64 -5`: earlier `targets` (`EntityArgument`) parses "10", then trailing space + "64 -5"
        // is NOT a valid destination/vec3-3-coords so EarlierUsableArgGuard MUST pass (not shadowed)!
        assertTrue(FusedMacroRuntimeHelper.verifyEarlierUsableArgLocalSpan(
                new Object[]{"10", "64", "-5"}, idSlots3, eag.localSpan(), eag.guard(),
                src, null, tpEngine.maxRedirectDepth(), null, fx.unpacker),
                "Non-shadowing coords `10 64 -5` MUST pass localized EarlierUsableArgGuard");
        // Shadowing `tp @s 10 20 30`: earlier `targets` (`@s`) + nextRule (`location` = `10 20 30`) succeeds -> MUST deopt!
        assertFalse(FusedMacroRuntimeHelper.verifyEarlierUsableArgLocalSpan(
                new Object[]{"@s", "10", "20 30"}, idSlots3, eag.localSpan(), eag.guard(),
                src, null, tpEngine.maxRedirectDepth(), null, fx.unpacker),
                "Shadowing `@s 10 20 30` MUST fail localized EarlierUsableArgGuard!");
        // Shadowing `tp @p 10 20 30`: earlier `targets` (`@p`) + nextRule (`location` = `10 20 30`) -> MUST deopt!
        assertFalse(FusedMacroRuntimeHelper.verifyEarlierUsableArgLocalSpan(
                new Object[]{"@p", "10 20", "30"}, idSlots3, eag.localSpan(), eag.guard(),
                src, null, tpEngine.maxRedirectDepth(), null, fx.unpacker),
                "Shadowing `@p 10 20 30` MUST fail localized EarlierUsableArgGuard!");

        // 2. DynamicIgnoredNodeGuard with LocalSpanSpec stays Mode-1, passes valid input, and deopts on invalid/boundary cross!
        Dictionary<TrackedInput> dict = new Dictionary<>();
        NamedRule<TrackedInput, String> digitsRule = dict.put(Atom.of("test:digits_ign"), st -> {
            int start = st.input().cursor();
            while (st.input().canRead() && Character.isDigit(st.input().peek())) {
                st.input().skip();
            }
            if (st.input().cursor() == start) {
                return null;
            }
            return st.input().substring(start, st.input().cursor());
        });
        StringTemplateParser.ParsedTemplate ignTpl = StringTemplateParser.parse("cmd $(d) end");
        // Segment 0 is "cmd " (len 4), var 0 is $(d), segment 1 is " end" (len 4)
        PosAnchor ignStart = new PosAnchor(0, 4, false);
        PosAnchor ignEnd = new PosAnchor(1, 0, false);
        com.mcfjit.frontend.packrat.fusion.LocalSpanSpec ignSpan =
                com.mcfjit.frontend.packrat.fusion.LocalSpanSpec.tryCreate(ignTpl, ignStart, ignEnd);
        assertNotNull(ignSpan);
        SpineIr.HoleLeaf ignHole = new SpineIr.HoleLeaf(digitsRule, ignStart, ignEnd, ignEnd, PosAnchor.EMPTY_VARS);
        SpineGuardSpec.DynamicIgnoredNodeGuard dynIgnGuard =
                new SpineGuardSpec.DynamicIgnoredNodeGuard(ignHole, ignSpan);
        assertTrue(dynIgnGuard.supportsNoFullLineCheck());

        int[] idSlot1 = new int[]{0};
        assertTrue(FusedMacroRuntimeHelper.verifyDynamicIgnoredNodeLocalSpan(
                new Object[]{"12345"}, idSlot1, ignSpan, ignHole,
                src, null, engine.maxRedirectDepth(), null, fx.unpacker),
                "Valid digits span MUST pass localized DynamicIgnoredNodeGuard");
        assertFalse(FusedMacroRuntimeHelper.verifyDynamicIgnoredNodeLocalSpan(
                new Object[]{"abc"}, idSlot1, ignSpan, ignHole,
                src, null, engine.maxRedirectDepth(), null, fx.unpacker),
                "Non-digit span MUST fail localized DynamicIgnoredNodeGuard");
        assertFalse(FusedMacroRuntimeHelper.verifyDynamicIgnoredNodeLocalSpan(
                new Object[]{"12x34"}, idSlot1, ignSpan, ignHole,
                src, null, engine.maxRedirectDepth(), null, fx.unpacker),
                "Partial consumption MUST fail localized DynamicIgnoredNodeGuard");

        // Compile Mode-1 guard with DynamicIgnoredNodeGuard and verify ASM bytecode with CheckClassAdapter!
        SpineGuardSpec.LineGuardPlan ignPlan = new SpineGuardSpec.LineGuardPlan(
                List.of(dynIgnGuard), List.of(), new PosAnchor(1, 4, false), false, true);
        CompiledGuardArtifact<TestSource> ignGuardArt = FusedMacroTestCompiler.compileGuard(
                LineSpec.identity(ignTpl, ignPlan), fx.unpacker, engine.maxRedirectDepth());
        verifyBytecode(ignGuardArt.bytecode(), "Mode-1 Localized DynamicIgnoredNodeGuard FusedMacroGuard");
        assertTrue(ignGuardArt.allLinesZeroStringify());
        assertTrue(ignGuardArt.guard().validateAndExtract(src, null, new Object[]{"987"}, new Object[0], null));
        assertFalse(ignGuardArt.guard().validateAndExtract(src, null, new Object[]{"bad"}, new Object[0], null));
    }

    @Test
    void phase1SafeLocalHoleCacheCopiesMutableValuesTracksTelemetryAndPlumbsParsedValueAndLiftedArg() {
        TestBrigadierFixture fx = new TestBrigadierFixture();
        TestSource src = new TestSource("tester", new ArrayList<>());

        // Custom unpacker whose safeCachedArgValue defensively clones mutable TestCompoundTag while
        // returning immutable values (Strings, numbers) by exact identity (zero allocation)!
        McArgUnpacker safeCopyUnpacker = new McArgUnpacker() {
            @Override public ArgSpanKind classifyArgumentType(ArgumentType<?> t) { return fx.unpacker.classifyArgumentType(t); }
            @Override public CoordExpr unpackCoordinates(Object v) { return fx.unpacker.unpackCoordinates(v); }
            @Override public com.mcfjit.ir.model.RotExpr unpackRotation(Object v) { return fx.unpacker.unpackRotation(v); }
            @Override public com.mcfjit.ir.model.SelectorPlan unpackEntitySelector(Object v) { return fx.unpacker.unpackEntitySelector(v); }
            @Override public com.mcfjit.ir.model.ScoreHolder unpackScoreHolders(Object v) { return fx.unpacker.unpackScoreHolders(v); }
            @Override public com.mcfjit.ir.model.ScoreRange unpackIntRange(Object v) { return fx.unpacker.unpackIntRange(v); }
            @Override public NbtValue unpackNbtTag(Object v) { return fx.unpacker.unpackNbtTag(v); }
            @Override public com.mcfjit.ir.model.CompiledPath unpackNbtPath(Object v) { return fx.unpacker.unpackNbtPath(v); }
            @Override public com.mcfjit.ir.model.BlockMatcher unpackBlockMatcher(Object v) { return fx.unpacker.unpackBlockMatcher(v); }
            @Override public ResourceId unpackResourceId(Object v) { return fx.unpacker.unpackResourceId(v); }
            @Override public int unpackSwizzle(Object v) { return fx.unpacker.unpackSwizzle(v); }
            @Override public com.mcfjit.ir.model.ScoreArithKind unpackScoreOp(Object v) { return fx.unpacker.unpackScoreOp(v); }
            @Override public PredicatePayload unpackPredicateToJson(Object v) { return fx.unpacker.unpackPredicateToJson(v); }
            @Override public Object makeVec3Coordinates(double x, boolean rx, double y, boolean ry, double z, boolean rz, boolean loc) {
                return fx.unpacker.makeVec3Coordinates(x, rx, y, ry, z, rz, loc);
            }
            @Override public Object makeVec2Coordinates(double x, boolean rx, double z, boolean rz) {
                return fx.unpacker.makeVec2Coordinates(x, rx, z, rz);
            }
            @Override public Object makeRotation(float yaw, boolean ry, float pitch, boolean rp) {
                return fx.unpacker.makeRotation(yaw, ry, pitch, rp);
            }
            @Override public Number unwrapNumericTag(Object v) { return fx.unpacker.unwrapNumericTag(v); }
            @Override public String unwrapStringTag(Object v) { return fx.unpacker.unwrapStringTag(v); }
            @Override public Object copyCompoundTag(Object v) { return fx.unpacker.copyCompoundTag(v); }
            @Override public String stringifyVanillaTag(Object v) { return fx.unpacker.stringifyVanillaTag(v); }
            @Override
            public Object safeCachedArgValue(Object parsedValue) {
                if (parsedValue instanceof TestBrigadierFixture.TestCompoundTag cmp) {
                    return cmp.copy();
                }
                return parsedValue;
            }
        };

        // 1. Mutable Tag cached in LocalHoleCache MUST return defensive copies on BOTH miss AND hit!
        Dictionary<TrackedInput> dict = new Dictionary<>();
        AtomicInteger parseCount = new AtomicInteger();
        NamedRule<TrackedInput, TestBrigadierFixture.TestCompoundTag> mutableTagRule = dict.put(
                Atom.of("test:mutable_tag"), st -> {
                    int start = st.input().cursor();
                    while (st.input().canRead() && st.input().peek() != ' ') {
                        st.input().skip();
                    }
                    String tok = st.input().substring(start, st.input().cursor());
                    if (tok.isEmpty()) return null;
                    parseCount.incrementAndGet();
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("token", tok);
                    m.put("hp", 20);
                    return new TestBrigadierFixture.TestCompoundTag(m);
                });
        StringTemplateParser.ParsedTemplate tpl = StringTemplateParser.parse("custom $(tag) ok");
        // Segment 0 is "custom " (len 7), var 0 is $(tag), segment 1 is " ok" (len 3)
        PosAnchor tagStart = new PosAnchor(0, 7, false);
        PosAnchor tagEnd = new PosAnchor(1, 0, false);
        com.mcfjit.frontend.packrat.fusion.LocalSpanSpec spanSpec =
                com.mcfjit.frontend.packrat.fusion.LocalSpanSpec.tryCreate(tpl, tagStart, tagEnd);
        assertNotNull(spanSpec);
        SpineHoleSpec parsedValHole = new SpineHoleSpec(
                0, SpineHoleSpec.HoleKind.PARSED_VALUE,
                new SpineIr.HoleLeaf(mutableTagRule, tagStart, tagEnd, tagEnd, PosAnchor.EMPTY_VARS),
                0, "tag", '\0', 0L, 0L, 0.0, 0.0,
                false, false, false, false,
                tagStart, tagEnd, spanSpec);
        com.mcfjit.frontend.packrat.fusion.LocalSpanSpec.LocalHoleCache[] caches =
                new com.mcfjit.frontend.packrat.fusion.LocalSpanSpec.LocalHoleCache[1];
        int[] idSlot1 = new int[]{0};

        FusedMacroRuntimeHelper.resetLocalHoleCacheStats();
        Object missVal = FusedMacroRuntimeHelper.extractLocalSpanHole(
                new Object[]{"alpha"}, idSlot1, parsedValHole, src, null, 8, null, safeCopyUnpacker, caches, 0);
        assertInstanceOf(TestBrigadierFixture.TestCompoundTag.class, missVal);
        assertEquals(1, parseCount.get());
        assertEquals(1L, FusedMacroRuntimeHelper.localHoleCacheMisses());
        assertEquals(0L, FusedMacroRuntimeHelper.localHoleCacheHits());

        // Mutate call #1's returned object aggressively!
        TestBrigadierFixture.TestCompoundTag firstTag = (TestBrigadierFixture.TestCompoundTag) missVal;
        firstTag.entries.put("hp", -999);
        firstTag.entries.put("poisoned", Boolean.TRUE);

        // Call #2 hits LocalHoleCache with zero re-parse AND receives an uncorrupted defensive copy!
        Object hitVal = FusedMacroRuntimeHelper.extractLocalSpanHole(
                new Object[]{"alpha"}, idSlot1, parsedValHole, src, null, 8, null, safeCopyUnpacker, caches, 0);
        assertInstanceOf(TestBrigadierFixture.TestCompoundTag.class, hitVal);
        assertEquals(1, parseCount.get(), "Identical input MUST hit LocalHoleCache without re-parsing");
        assertEquals(1L, FusedMacroRuntimeHelper.localHoleCacheMisses());
        assertEquals(1L, FusedMacroRuntimeHelper.localHoleCacheHits());
        assertNotSame(firstTag, hitVal, "Mutable cached value MUST be defensively copied!");
        TestBrigadierFixture.TestCompoundTag secondTag = (TestBrigadierFixture.TestCompoundTag) hitVal;
        assertEquals(20, secondTag.entries.get("hp"), "Call #1 mutation MUST NEVER corrupt call #2 cache hit!");
        assertFalse(secondTag.entries.containsKey("poisoned"), "Call #1 injected key MUST NOT leak into cache!");

        // Immutable String cached in LocalHoleCache returns exact same reference (zero allocation)!
        NamedRule<TrackedInput, String> immutRule = dict.put(Atom.of("test:immut_str"), st -> {
            int start = st.input().cursor();
            while (st.input().canRead() && st.input().peek() != ' ') st.input().skip();
            String tok = st.input().substring(start, st.input().cursor());
            return tok.isEmpty() ? null : ("IMM:" + tok);
        });
        SpineHoleSpec immutHole = new SpineHoleSpec(
                0, SpineHoleSpec.HoleKind.PARSED_VALUE,
                new SpineIr.HoleLeaf(immutRule, tagStart, tagEnd, tagEnd, PosAnchor.EMPTY_VARS),
                0, "tag", '\0', 0L, 0L, 0.0, 0.0,
                false, false, false, false,
                tagStart, tagEnd, spanSpec);
        com.mcfjit.frontend.packrat.fusion.LocalSpanSpec.LocalHoleCache[] immutCaches =
                new com.mcfjit.frontend.packrat.fusion.LocalSpanSpec.LocalHoleCache[1];
        Object imm1 = FusedMacroRuntimeHelper.extractLocalSpanHole(
                new Object[]{"beta"}, idSlot1, immutHole, src, null, 8, null, safeCopyUnpacker, immutCaches, 0);
        Object imm2 = FusedMacroRuntimeHelper.extractLocalSpanHole(
                new Object[]{"beta"}, idSlot1, immutHole, src, null, 8, null, safeCopyUnpacker, immutCaches, 0);
        assertEquals("IMM:beta", imm1);
        assertSame(imm1, imm2, "Immutable cached values MUST return by identity with zero allocation!");

        // 2. Direct PARSED_VALUE hole plumbing -> Phase1Emitter stores ValueType.OBJECT + BrigadierToIrLifter.liftHoleAsObjectExpr
        CommandDispatcher<TestSource> modDisp = new CommandDispatcher<>();
        ArgumentType<String> opaqueArg = reader -> {
            int s = reader.getCursor();
            while (reader.canRead() && reader.peek() != ' ') reader.skip();
            if (reader.getCursor() == s) {
                throw CommandSyntaxException.BUILT_IN_EXCEPTIONS.dispatcherExpectedArgumentSeparator().createWithContext(reader);
            }
            return "OPAQUE:" + reader.getString().substring(s, reader.getCursor());
        };
        modDisp.register(LiteralArgumentBuilder.<TestSource>literal("modcmd")
                .then(RequiredArgumentBuilder.<TestSource, String>argument("handle", opaqueArg)
                        .then(RequiredArgumentBuilder.<TestSource, Integer>argument("n", IntegerArgumentType.integer())
                                .executes(c -> IntegerArgumentType.getInteger(c, "n")))));
        BrigadierIncrementalMacroEngine<TestSource> modEngine = BrigadierIncrementalMacroEngine.create(
                modDisp, ArgumentGrammarRegistry.createDefault(), safeCopyUnpacker, PackratEngineConfig.DEFAULT);
        ExtractedSpine<TestSource> modEx = extractSampleSpine(
                modEngine, "modcmd $(h) 10", Map.of("h", "@x"), src, 0);
        assertNotNull(modEx);
        assertTrue(modEx.guardPlan().supportsZeroStringifyFastPath());
        assertEquals(1, modEx.guardPlan().holes().size());
        assertEquals(SpineHoleSpec.HoleKind.PARSED_VALUE, modEx.guardPlan().holes().get(0).kind());

        FusedMacroGuardCompiler.Phase1Emitter p1 = FusedMacroGuardCompiler.preparePhase1Emitter(
                List.of(LineSpec.identity(modEx.template(), modEx.guardPlan())), safeCopyUnpacker, modEngine.maxRedirectDepth());
        assertEquals(com.mcfjit.ir.model.ValueType.OBJECT, p1.holeStorageType(0),
                "PARSED_VALUE hole MUST map to unboxed ValueType.OBJECT register!");

        Expr.MacroArg objHoleExpr = BrigadierToIrLifter.liftHoleAsObjectExpr(modEx.stages().get(0), "handle");
        assertNotNull(objHoleExpr, "liftHoleAsObjectExpr MUST map PARSED_VALUE hole to Expr.MacroArg(..., OBJECT)!");
        assertEquals("__hole_0", objHoleExpr.paramName());
        assertEquals(com.mcfjit.ir.model.ValueType.OBJECT, objHoleExpr.type());
        assertNull(BrigadierToIrLifter.liftHoleAsObjectExpr(modEx.stages().get(0), "n"),
                "Static arg 'n' is NOT a dynamic hole");

        // 3. Uniform BrigadierToIrLifter.LiftedArg helper factories & prependTo
        BrigadierToIrLifter.LiftedArg constArg = BrigadierToIrLifter.LiftedArg.ofConst(42, com.mcfjit.ir.model.ValueType.INT);
        assertTrue(constArg.isConst());
        assertTrue(constArg.prefixOps().isEmpty());
        assertEquals(new Expr.Const(42, com.mcfjit.ir.model.ValueType.INT), constArg.expr());

        BrigadierToIrLifter.LiftedArg holeArg = BrigadierToIrLifter.LiftedArg.ofHole(
                modEx.guardPlan().holes().get(0), com.mcfjit.ir.model.ValueType.OBJECT);
        assertFalse(holeArg.isConst());
        assertEquals(new Expr.MacroArg("__hole_0", com.mcfjit.ir.model.ValueType.OBJECT), holeArg.expr());

        IrOp dummyPrefix = new IrOp.WriteState(
                new StateLoc.Local(0, com.mcfjit.ir.model.ValueType.INT),
                new Expr.Const(7, com.mcfjit.ir.model.ValueType.INT), false, 1);
        BrigadierToIrLifter.LiftedArg withPref = BrigadierToIrLifter.LiftedArg.withPrefix(
                List.of(dummyPrefix), new Expr.Load(new StateLoc.Local(0, com.mcfjit.ir.model.ValueType.INT), com.mcfjit.ir.model.ValueType.INT));
        assertFalse(withPref.isConst());
        List<IrOp> outOps = new ArrayList<>();
        withPref.prependTo(outOps);
        assertEquals(List.of(dummyPrefix), outOps);
    }

    // =========================================================================
    // Phase 2 Domain 1: Scoreboard, Function, Tag, Random & Composable Partial Extraction
    // =========================================================================

    @Test
    void phase2Domain1DynamicScoreboardFunctionTagAndRandomLiftNativelyInMode1() {
        TestBrigadierFixture fx = new TestBrigadierFixture();
        BrigadierIncrementalMacroEngine<TestSource> engine = BrigadierIncrementalMacroEngine.create(
                fx.dispatcher, TestPackratArgumentBindings.createFixtureRegistry(fx), fx.unpacker);
        BrigadierToIrLifter lifter = new BrigadierToIrLifter();
        TestSource src = new TestSource("p2", new ArrayList<>());

        // 1. Dynamic scoreboard players set/add/get/operation ... $(obj) -> native SCORE_MUTATE_DYN / SCORE_GET_DYN / SCORE_OP_DYN
        for (String[] tc : new String[][]{
                {"scoreboard players set @s $(obj) $(v)", "score.mutate_dyn"},
                {"scoreboard players add @s $(obj) $(v)", "score.mutate_dyn"},
                {"scoreboard players get @s $(obj)", "score.get_dyn"},
                {"scoreboard players operation @s $(obj) += #rhs $(obj)", "score.op_dyn"}
        }) {
            Map<String, String> sample = tc[0].contains("$(v)")
                    ? Map.of("obj", "hp", "v", "10")
                    : Map.of("obj", "hp");
            ExtractedSpine<TestSource> ex = extractSampleSpine(engine, tc[0], sample, src, 0);
            assertNotNull(ex, "Expected extracted spine for: " + tc[0]);
            assertTrue(ex.guardPlan().supportsZeroStringifyFastPath(), "Expected Mode-1 for: " + tc[0]);

            BrigadierToIrLifter.LiftedSpineIr lifted = lifter.liftExtractedSpine(
                    ResourceId.of("p2", "sb"), ex, 1, fx.unpacker, BrigadierToIrLifter.LiftOptions.DEFAULT);
            assertNotNull(lifted, "Expected native lift for: " + tc[0]);
            assertTrue(lifted.fullyNative(), "MUST lift natively (NOT TEMPLATE_ACTION_CMD) for: " + tc[0]);
            assertTrue(containsOp(lifted.irFunction().body(),
                    op -> op instanceof IrOp.Intrinsic intr && tc[1].equals(intr.desc().name())),
                    "Expected " + tc[1] + " intrinsic for: " + tc[0]);
        }

        // 2. Dynamic `execute if score @s $(obj) matches $(lo)..100 run scoreboard players set #hit s 1`
        String matchTpl = "execute if score @s $(obj) matches $(lo)..100 run scoreboard players set #hit s 1";
        ExtractedSpine<TestSource> matchEx = extractSampleSpine(
                engine, matchTpl, Map.of("obj", "hp", "lo", "10"), src, 0);
        assertNotNull(matchEx);
        assertTrue(matchEx.guardPlan().supportsZeroStringifyFastPath(),
                "Partial range `$(lo)..100` + dynamic obj MUST stay Mode-1 zero-stringify!");
        BrigadierToIrLifter.LiftedSpineIr matchLifted = lifter.liftExtractedSpine(
                ResourceId.of("p2", "sb_match"), matchEx, 1, fx.unpacker, BrigadierToIrLifter.LiftOptions.DEFAULT);
        assertNotNull(matchLifted);
        assertTrue(matchLifted.fullyNative(), "Dynamic score matches with partial range MUST lift natively!");
        assertTrue(containsOp(matchLifted.irFunction().body(), op -> op instanceof IrOp.If iff
                && iff.cond() instanceof Expr.Query q && q.desc().equals(OpRegistry.QUERY_SCORE_MATCHES_DYN)),
                "Expected QUERY_SCORE_MATCHES_DYN with RANGE_MAKE_INT!");

        // Verify Phase-1 Mode-1 guard rejects lo > 100 atomically!
        CompiledGuardArtifact<TestSource> matchGuard = FusedMacroTestCompiler.compileGuard(
                LineSpec.identity(matchEx.template(), matchEx.guardPlan()), fx.unpacker, engine.maxRedirectDepth());
        verifyBytecode(matchGuard.bytecode(), "Phase2 Partial ScoreRange Guard");
        Object[] holesOut = new Object[matchGuard.totalHoles()];
        assertTrue(matchGuard.guard().validateAndExtract(src, null, new Object[]{"hp", 50}, holesOut, null));
        assertEquals("hp", holesOut[0]);
        assertEquals(50, holesOut[1]);
        assertFalse(matchGuard.guard().validateAndExtract(src, null, new Object[]{"hp", 101}, holesOut, null),
                "Phase-1 MUST atomically reject lo=101 > hi=100!");

        // Verify two-dynamic-bound RangeOrderGuard (`$(lo)..$(hi)`) rejects lo > hi atomically!
        String twoBoundTpl = "execute if score @s hp matches $(lo)..$(hi) run scoreboard players set #hit s 1";
        ExtractedSpine<TestSource> twoBoundEx = extractSampleSpine(
                engine, twoBoundTpl, Map.of("lo", "5", "hi", "20"), src, 0);
        assertNotNull(twoBoundEx);
        assertTrue(twoBoundEx.guardPlan().supportsZeroStringifyFastPath());
        CompiledGuardArtifact<TestSource> twoBoundGuard = FusedMacroTestCompiler.compileGuard(
                LineSpec.identity(twoBoundEx.template(), twoBoundEx.guardPlan()), fx.unpacker, engine.maxRedirectDepth());
        verifyBytecode(twoBoundGuard.bytecode(), "Phase2 Two-Dynamic ScoreRange RangeOrderGuard");
        Object[] tbOut = new Object[twoBoundGuard.totalHoles()];
        assertTrue(twoBoundGuard.guard().validateAndExtract(src, null, new Object[]{5, 20}, tbOut, null));
        assertTrue(twoBoundGuard.guard().validateAndExtract(src, null, new Object[]{20, 20}, tbOut, null));
        assertFalse(twoBoundGuard.guard().validateAndExtract(src, null, new Object[]{21, 20}, tbOut, null),
                "RangeOrderGuard MUST atomically reject lo=21 > hi=20!");

        // 3. Dynamic `$function ns:$(fn)` -> ID_COMPOSE + FN_RESOLVE + FN_INVOKE_RESOLVED in Mode-1!
        String dynFnTpl = "function myns:$(fn)";
        ExtractedSpine<TestSource> dynFnEx = extractSampleSpine(
                engine, dynFnTpl, Map.of("fn", "sub/run"), src, 0);
        assertNotNull(dynFnEx);
        assertTrue(dynFnEx.guardPlan().supportsZeroStringifyFastPath(),
                "Partial resource ID `myns:$(fn)` MUST stay Mode-1 zero-stringify!");
        assertEquals(1, dynFnEx.guardPlan().holes().size());
        assertEquals(SpineHoleSpec.HoleKind.RESOURCE_PATH, dynFnEx.guardPlan().holes().get(0).kind());
        BrigadierToIrLifter.LiftedSpineIr dynFnLifted = lifter.liftExtractedSpine(
                ResourceId.of("p2", "dyn_fn"), dynFnEx, 1, fx.unpacker, BrigadierToIrLifter.LiftOptions.DEFAULT);
        assertNotNull(dynFnLifted);
        assertTrue(dynFnLifted.fullyNative(), "Dynamic `$function myns:$(fn)` MUST lift natively!");
        assertTrue(containsOp(dynFnLifted.irFunction().body(),
                op -> op instanceof IrOp.Intrinsic intr && intr.desc().equals(OpRegistry.FN_INVOKE_RESOLVED)));
        CompiledGuardArtifact<TestSource> dynFnGuard = FusedMacroTestCompiler.compileGuard(
                LineSpec.identity(dynFnEx.template(), dynFnEx.guardPlan()), fx.unpacker, engine.maxRedirectDepth());
        verifyBytecode(dynFnGuard.bytecode(), "Phase2 Partial ResourceId Guard");
        Object[] fnOut = new Object[dynFnGuard.totalHoles()];
        assertTrue(dynFnGuard.guard().validateAndExtract(src, null, new Object[]{"valid/path_1"}, fnOut, null));
        assertEquals("valid/path_1", fnOut[0]);
        assertFalse(dynFnGuard.guard().validateAndExtract(src, null, new Object[]{"BadUpper"}, fnOut, null),
                "RESOURCE_PATH Mode-1 validator MUST reject uppercase letters!");
        assertFalse(dynFnGuard.guard().validateAndExtract(src, null, new Object[]{"a:b"}, fnOut, null),
                "RESOURCE_PATH Mode-1 validator MUST reject second colon!");

        // 4. Static target + dynamic inline compound `$function foo:bar {x: $(x), y: 42}` -> Callee.ParamMacro!
        String staticFnDynCmpTpl = "function foo:bar {x: $(x), y: 42}";
        ExtractedSpine<TestSource> sfEx = extractSampleSpine(
                engine, staticFnDynCmpTpl, Map.of("x", "7"), src, 0);
        assertNotNull(sfEx);
        assertTrue(sfEx.guardPlan().supportsZeroStringifyFastPath());
        BrigadierToIrLifter.LiftedSpineIr sfLifted = lifter.liftExtractedSpine(
                ResourceId.of("p2", "static_fn_dyn_cmp"), sfEx, 1, fx.unpacker, BrigadierToIrLifter.LiftOptions.DEFAULT);
        assertNotNull(sfLifted);
        assertTrue(sfLifted.fullyNative(), "`$function foo:bar {x: $(x), y: 42}` MUST lift natively!");
        assertTrue(containsOp(sfLifted.irFunction().body(),
                op -> op instanceof IrOp.Call call && call.target() instanceof com.mcfjit.ir.model.Callee.ParamMacro pm
                        && pm.target().equals(ResourceId.of("foo", "bar"))
                        && pm.boundArgNames().equals(List.of("x", "y"))
                        && call.args().size() == 2));

        // 5. Dynamic `tag @s add $(t)` -> native ENTITY_TAG_MODIFY_DYN in Mode-1!
        String tagTpl = "tag @s add $(t)";
        ExtractedSpine<TestSource> tagEx = extractSampleSpine(engine, tagTpl, Map.of("t", "active"), src, 0);
        assertNotNull(tagEx);
        assertTrue(tagEx.guardPlan().supportsZeroStringifyFastPath());
        BrigadierToIrLifter.LiftedSpineIr tagLifted = lifter.liftExtractedSpine(
                ResourceId.of("p2", "dyn_tag"), tagEx, 1, fx.unpacker, BrigadierToIrLifter.LiftOptions.DEFAULT);
        assertNotNull(tagLifted);
        assertTrue(tagLifted.fullyNative(), "`tag @s add $(t)` MUST lift natively!");
        assertTrue(containsOp(tagLifted.irFunction().body(),
                op -> op instanceof IrOp.Intrinsic intr && intr.desc().equals(OpRegistry.ENTITY_TAG_MODIFY_DYN)));

        // 6. Dynamic `random value $(lo)..100` -> native WORLD_RANDOM with unboxed INT bound in Mode-1!
        String rndTpl = "random value $(lo)..100";
        ExtractedSpine<TestSource> rndEx = extractSampleSpine(engine, rndTpl, Map.of("lo", "1"), src, 0);
        assertNotNull(rndEx);
        assertTrue(rndEx.guardPlan().supportsZeroStringifyFastPath());
        BrigadierToIrLifter.LiftedSpineIr rndLifted = lifter.liftExtractedSpine(
                ResourceId.of("p2", "dyn_rnd"), rndEx, 1, fx.unpacker, BrigadierToIrLifter.LiftOptions.DEFAULT);
        assertNotNull(rndLifted);
        assertTrue(rndLifted.fullyNative(), "`random value $(lo)..100` MUST lift natively!");
        assertTrue(containsOp(rndLifted.irFunction().body(),
                op -> op instanceof IrOp.Intrinsic intr && intr.desc().equals(OpRegistry.WORLD_RANDOM)
                        && intr.args().get(0) instanceof Expr.MacroArg
                        && intr.args().get(1) instanceof Expr.Const c && c.asInt() == 100));

        // 7. Static scoreboard MUST still emit static StateLoc.Score (preserving dummy-score Mem2Reg)!
        String staticSbTpl = "scoreboard players add #acc s $(v)";
        ExtractedSpine<TestSource> staticSbEx = extractSampleSpine(engine, staticSbTpl, Map.of("v", "5"), src, 0);
        assertNotNull(staticSbEx);
        BrigadierToIrLifter.LiftedSpineIr staticSbLifted = lifter.liftExtractedSpine(
                ResourceId.of("p2", "static_sb"), staticSbEx, 1, fx.unpacker, BrigadierToIrLifter.LiftOptions.DEFAULT);
        assertNotNull(staticSbLifted);
        assertTrue(staticSbLifted.fullyNative());
        assertTrue(containsOp(staticSbLifted.irFunction().body(),
                op -> op instanceof IrOp.WriteState ws && ws.target() instanceof StateLoc.Score),
                "Static holder + static objective MUST keep emitting static StateLoc.Score for Mem2Reg!");
    }

    // =========================================================================
    // Phase 3 Domain 2: NBT Navigation/Construction Micro-Ops, NbtPathPackratGrammar & SNBT Completion
    // =========================================================================

    @Test
    void phase3Domain2NbtMicroOpsPathSplicingAndSnbtCompletionLiftNativelyInMode1() {
        TestBrigadierFixture fx = new TestBrigadierFixture();
        BrigadierIncrementalMacroEngine<TestSource> engine = BrigadierIncrementalMacroEngine.create(
                fx.dispatcher, TestPackratArgumentBindings.createFixtureRegistry(fx), fx.unpacker);
        BrigadierToIrLifter lifter = new BrigadierToIrLifter();
        TestSource src = new TestSource("p3", new ArrayList<>());

        // 1. Simple dynamic key chain `data get storage ns:db players.$(uuid).hp` ->
        //    Mode-1 NBT_PATH_KEY + native nbt.storage_root -> nbt.get_key -> nbt.tag_to_scaled_int (NOT TEMPLATE_ACTION_CMD!)
        String getDynTpl = "data get storage ns:db players.$(uuid).hp";
        ExtractedSpine<TestSource> getEx = extractSampleSpine(engine, getDynTpl, Map.of("uuid", "alice"), src, 0);
        assertNotNull(getEx);
        assertTrue(getEx.guardPlan().supportsZeroStringifyFastPath(),
                "Simple dynamic NBT path `players.$(uuid).hp` MUST stay Mode-1 zero-stringify!");
        assertEquals(1, getEx.guardPlan().holes().size());
        assertEquals(SpineHoleSpec.HoleKind.NBT_PATH_KEY, getEx.guardPlan().holes().getFirst().kind());

        BrigadierToIrLifter.LiftedSpineIr getLifted = lifter.liftExtractedSpine(
                ResourceId.of("p3", "get_dyn"), getEx, 1, fx.unpacker, BrigadierToIrLifter.LiftOptions.DEFAULT);
        assertNotNull(getLifted);
        assertTrue(getLifted.fullyNative(), "`data get storage ns:db players.$(uuid).hp` MUST lift natively!");
        assertTrue(containsOp(getLifted.irFunction().body(),
                op -> op instanceof IrOp.Intrinsic intr && intr.desc().equals(OpRegistry.NBT_TAG_TO_SCALED_INT)),
                "Expected NBT_TAG_TO_SCALED_INT over chained NBT_STORAGE_ROOT / NBT_GET_KEY!");
        CompiledGuardArtifact<TestSource> getGuard = FusedMacroTestCompiler.compileGuard(
                LineSpec.identity(getEx.template(), getEx.guardPlan()), fx.unpacker, engine.maxRedirectDepth());
        verifyBytecode(getGuard.bytecode(), "Phase3 Dynamic NBT_PATH_KEY Guard");
        Object[] gOut = new Object[getGuard.totalHoles()];
        assertTrue(getGuard.guard().validateAndExtract(src, null, new Object[]{"bob_42"}, gOut, null));
        assertEquals("bob_42", gOut[0]);
        assertFalse(getGuard.guard().validateAndExtract(src, null, new Object[]{"bad.dot"}, gOut, null),
                "Unquoted NBT_PATH_KEY guard MUST reject dots/brackets/spaces!");
        assertFalse(getGuard.guard().validateAndExtract(src, null, new Object[]{"bad[0]"}, gOut, null));
        assertFalse(getGuard.guard().validateAndExtract(src, null, new Object[]{""}, gOut, null));

        // 2. Dynamic storage ID + dynamic array index: `execute if data storage ns:$(db) arr[$(i)] run scoreboard players set #ok s 1`
        String ifDataTpl = "execute if data storage ns:$(db) arr[$(i)] run scoreboard players set #ok s 1";
        ExtractedSpine<TestSource> ifEx = extractSampleSpine(engine, ifDataTpl, Map.of("db", "main", "i", "2"), src, 0);
        assertNotNull(ifEx);
        assertTrue(ifEx.guardPlan().supportsZeroStringifyFastPath(),
                "`execute if data storage ns:$(db) arr[$(i)]` MUST stay Mode-1 zero-stringify!");
        BrigadierToIrLifter.LiftedSpineIr ifLifted = lifter.liftExtractedSpine(
                ResourceId.of("p3", "if_data_dyn"), ifEx, 1, fx.unpacker, BrigadierToIrLifter.LiftOptions.DEFAULT);
        assertNotNull(ifLifted);
        assertTrue(ifLifted.fullyNative(), "`execute if data storage ns:$(db) arr[$(i)]` MUST lift natively!");
        assertTrue(containsOp(ifLifted.irFunction().body(),
                op -> op instanceof IrOp.If iff
                        && iff.cond() instanceof Expr.Query q
                        && q.desc().equals(OpRegistry.NBT_TAG_EXISTS)),
                "Expected NBT_TAG_EXISTS over NBT_GET_INDEX(NBT_GET_KEY(NBT_STORAGE_ROOT(ID_COMPOSE(...))))!");

        // 3. SNBT static-key MacroTemplateCompound + MacroTemplateList + quoted-string interpolation + frozen static sibling!
        String snbtCompTpl = "data modify storage ns:db root set value {vals: [$(a), 2], msg: \"hi $(name)!\", staticKey: 99}";
        ExtractedSpine<TestSource> snbtEx = extractSampleSpine(
                engine, snbtCompTpl, Map.of("a", "10", "name", "Steve"), src, 0);
        assertNotNull(snbtEx);
        assertTrue(snbtEx.guardPlan().supportsZeroStringifyFastPath(),
                "Static-key compound + list + quoted-string interpolation SNBT MUST stay Mode-1!");
        BrigadierToIrLifter.LiftedSpineIr snbtLifted = lifter.liftExtractedSpine(
                ResourceId.of("p3", "snbt_complete"), snbtEx, 1, fx.unpacker, BrigadierToIrLifter.LiftOptions.DEFAULT);
        assertNotNull(snbtLifted);
        assertTrue(snbtLifted.fullyNative(), "Static-key SNBT completion command MUST lift natively!");

        NbtValueExpr.MacroTemplateCompound foundCmp = null;
        for (IrOp op : collectOps(snbtLifted.irFunction().body(), IrOp.Intrinsic.class::isInstance)) {
            IrOp.Intrinsic intr = (IrOp.Intrinsic) op;
            for (Expr arg : intr.args()) {
                if (arg instanceof Expr.Const c && c.value() instanceof NbtValueExpr.MacroTemplateCompound mtc) {
                    foundCmp = mtc;
                }
            }
        }
        assertNotNull(foundCmp, "Expected MacroTemplateCompound in lifted STORAGE_ACCESS");
        assertEquals(new NbtValueExpr.Literal(new NbtValue.NbtInt(99)), foundCmp.entries().get("staticKey"),
                "Untouched sibling `staticKey: 99` MUST stay frozen as Literal!");
        assertInstanceOf(NbtValueExpr.MacroParam.class, foundCmp.entries().get("msg"),
                "Quoted string interpolation `\"hi $(name)!\"` MUST decompose to localized MacroParam!");
        assertInstanceOf(NbtValueExpr.MacroTemplateList.class, foundCmp.entries().get("vals"),
                "`[$(a), 2]` MUST decompose to MacroTemplateList!");
        var ml = (NbtValueExpr.MacroTemplateList) foundCmp.entries().get("vals");
        assertEquals(2, ml.elements().size());
        assertInstanceOf(NbtValueExpr.MacroParam.class, ml.elements().get(0));
        assertEquals(new NbtValueExpr.Literal(new NbtValue.NbtInt(2)), ml.elements().get(1));

        // Dynamic compound keys `{$(k): 1}` MUST NOT decompose to MacroTemplateCompound (falls back to raw template string!)
        String dynKeySnbtTpl = "data modify storage ns:db root set value {$(k): 1, staticKey: 99}";
        ExtractedSpine<TestSource> dynKeyEx = extractSampleSpine(engine, dynKeySnbtTpl, Map.of("k", "a"), src, 0);
        assertNotNull(dynKeyEx);
        BrigadierToIrLifter.LiftedSpineIr dynKeyLifted = lifter.liftExtractedSpine(
                ResourceId.of("p3", "snbt_dyn_key"), dynKeyEx, 1, fx.unpacker, BrigadierToIrLifter.LiftOptions.DEFAULT);
        assertNotNull(dynKeyLifted);
        boolean hasDynKeyMtc = false;
        for (IrOp op : collectOps(dynKeyLifted.irFunction().body(), IrOp.Intrinsic.class::isInstance)) {
            for (Expr arg : ((IrOp.Intrinsic) op).args()) {
                if (arg instanceof Expr.Const c && c.value() instanceof NbtValueExpr.MacroTemplateCompound) {
                    hasDynKeyMtc = true;
                }
            }
        }
        assertFalse(hasDynKeyMtc, "Dynamic compound key MUST NOT emit MacroTemplateCompound!");

        // 4. Complex `{filter}` dynamic paths & 4-node no-path `data get storage $(ns)` fall back cleanly to Blueprint
        //    (preserving Vanilla parity without private reflection or root.size() bug R3-P1-3!)
        for (String[] fbCase : new String[][]{
                {"data get storage ns:db players.$(uuid).stats{hp:100}", "uuid", "alice"},
                {"execute if data storage ns:db items[{id:\"$(id)\"}] run scoreboard players set #ok s 1", "id", "diamond"},
                {"data get storage ns:$(ns)", "ns", "db"}
        }) {
            ExtractedSpine<TestSource> fbEx = extractSampleSpine(engine, fbCase[0], Map.of(fbCase[1], fbCase[2]), src, 0);
            assertNotNull(fbEx, "Expected extracted spine for: " + fbCase[0]);
            BrigadierToIrLifter.LiftedSpineIr fbLifted = lifter.liftExtractedSpine(
                    ResourceId.of("p3", "fb"), fbEx, 1, fx.unpacker, BrigadierToIrLifter.LiftOptions.DEFAULT);
            assertNotNull(fbLifted);
            assertFalse(fbLifted.fullyNative(), "Must fall back cleanly to Blueprint for: " + fbCase[0]);
            assertFalse(containsOp(fbLifted.irFunction().body(),
                    op -> op instanceof IrOp.Intrinsic intr && intr.desc().equals(OpRegistry.NBT_TAG_TO_SCALED_INT)),
                    "Must NOT emit NBT_TAG_TO_SCALED_INT for: " + fbCase[0]);
        }

        // 5. Static storage path MUST keep emitting exact existing static STORAGE_ACCESS (zero static regression!)
        String staticGetTpl = "data get storage ns:db players.hp";
        var staticParse = fx.dispatcher.parse(staticGetTpl, src);
        var staticChain = ContextChain.tryFlatten(staticParse.getContext().build(staticGetTpl)).orElseThrow();
        Region staticRegion = lifter.liftPlainCommand(
                staticChain, null, staticGetTpl, 1, fx.unpacker,
                BrigadierToIrLifter.LiftOptions.DEFAULT);
        assertNotNull(staticRegion);
        assertTrue(containsOp(staticRegion,
                op -> op instanceof IrOp.Intrinsic intr && intr.desc().equals(OpRegistry.STORAGE_ACCESS)),
                "Static `data get storage ns:db players.hp` MUST keep emitting static STORAGE_ACCESS!");
    }

    // =========================================================================
    // Consolidation & Hardening Regressions (B1, B2, C2, C3, C4)
    // =========================================================================

    @Test
    void b1DynamicFunctionWithStorageEntityAndBlockLiftsNativelyInMode1() {
        TestBrigadierFixture fx = new TestBrigadierFixture();
        BrigadierIncrementalMacroEngine<TestSource> engine = BrigadierIncrementalMacroEngine.create(
                fx.dispatcher, TestPackratArgumentBindings.createFixtureRegistry(fx), fx.unpacker);
        BrigadierToIrLifter lifter = new BrigadierToIrLifter();
        TestSource src = new TestSource("b1", new ArrayList<>());

        for (String[] tc : new String[][]{
                {"function myns:$(frame) with storage s:args p", "frame", "f0", "0"},
                {"function myns:$(frame) with storage s:args", "frame", "f0", "0"},
                {"function myns:$(frame) with entity @s data", "frame", "f0", "1"},
                {"function myns:$(frame) with block 1 2 3 p", "frame", "f0", "2"}
        }) {
            ExtractedSpine<TestSource> ex = extractSampleSpine(engine, tc[0], Map.of(tc[1], tc[2]), src, 0);
            assertNotNull(ex, "Expected extracted spine for: " + tc[0]);
            assertTrue(ex.guardPlan().supportsZeroStringifyFastPath(), "Expected Mode-1 for: " + tc[0]);
            BrigadierToIrLifter.LiftedSpineIr lifted = lifter.liftExtractedSpine(
                    ResourceId.of("b1", "fn_with_data"), ex, 1, fx.unpacker, BrigadierToIrLifter.LiftOptions.DEFAULT);
            assertNotNull(lifted);
            assertTrue(lifted.fullyNative(), "Dynamic `$function ... with ...` MUST lift 100% natively (NOT TEMPLATE_ACTION_CMD): " + tc[0]);
            int expectedKind = Integer.parseInt(tc[3]);
            assertTrue(containsOp(lifted.irFunction().body(),
                    op -> op instanceof IrOp.Intrinsic intr
                            && intr.desc().equals(OpRegistry.FN_INVOKE_RESOLVED_WITH_DATA)
                            && intr.args().get(1) instanceof Expr.Const c && c.asInt() == expectedKind),
                    "Expected FN_INVOKE_RESOLVED_WITH_DATA(srcKind=" + expectedKind + ") for: " + tc[0]);
        }
    }

    @Test
    void b2EntityTargetUuidAndScoreHolderDirectUnboxAvoidsLocalHoleCacheMisses() {
        TestBrigadierFixture fx = new TestBrigadierFixture();
        BrigadierIncrementalMacroEngine<TestSource> engine = BrigadierIncrementalMacroEngine.create(
                fx.dispatcher, TestPackratArgumentBindings.createFixtureRegistry(fx), fx.unpacker);
        TestSource src = new TestSource("b2", new ArrayList<>());

        // 1. UUID bone target `tp $(bone) ~ ~1 ~` -> directFastPath=true, usesDirectScalarUnbox()=true, ZERO LocalHoleCache misses!
        String uuid1 = "123e4567-e89b-12d3-a456-426614174000";
        String uuid2 = "abcdef01-2345-6789-abcd-ef0123456789";
        ExtractedSpine<TestSource> uuidEx = extractSampleSpine(
                engine, "tp $(bone) ~ ~1 ~", Map.of("bone", uuid1), src, 0);
        assertNotNull(uuidEx);
        assertTrue(uuidEx.guardPlan().supportsZeroStringifyFastPath());
        assertEquals(1, uuidEx.guardPlan().holes().size());
        SpineHoleSpec boneHole = uuidEx.guardPlan().holes().getFirst();
        assertEquals(SpineHoleSpec.HoleKind.ENTITY_TARGET_TEXT, boneHole.kind());
        assertTrue(boneHole.directFastPath(), "UUID sample MUST enable directFastPath on ENTITY_TARGET_TEXT!");
        assertTrue(boneHole.usesDirectScalarUnbox(), "Direct-fast-path ENTITY_TARGET_TEXT MUST use unboxed direct extraction!");

        CompiledGuardArtifact<TestSource> boneGuard = FusedMacroTestCompiler.compileGuard(
                LineSpec.identity(uuidEx.template(), uuidEx.guardPlan()), fx.unpacker, engine.maxRedirectDepth());
        verifyBytecode(boneGuard.bytecode(), "B2 Direct UUID EntityTargetText Guard");

        FusedMacroRuntimeHelper.resetLocalHoleCacheStats();
        Object[] out = new Object[boneGuard.totalHoles()];
        assertTrue(boneGuard.guard().validateAndExtract(src, null, new Object[]{uuid1}, out, null));
        assertEquals(uuid1, out[0]);
        assertTrue(boneGuard.guard().validateAndExtract(src, null, new Object[]{uuid2}, out, null));
        assertEquals(uuid2, out[0]);
        assertTrue(boneGuard.guard().validateAndExtract(src, null, new Object[]{"Steve"}, out, null));
        assertEquals("Steve", out[0]);
        // Selector or invalid text deopts cleanly instead of bypassing validation
        assertFalse(boneGuard.guard().validateAndExtract(src, null, new Object[]{"@e[type=zombie]"}, out, null));
        assertFalse(boneGuard.guard().validateAndExtract(src, null, new Object[]{"bad space"}, out, null));
        assertFalse(boneGuard.guard().validateAndExtract(src, null, new Object[]{""}, out, null));
        assertEquals(0L, FusedMacroRuntimeHelper.localHoleCacheMisses(),
                "UUID / plain-name ENTITY_TARGET_TEXT direct unbox MUST incur ZERO LocalHoleCache misses!");
        assertEquals(0L, FusedMacroRuntimeHelper.localHoleCacheHits(),
                "UUID / plain-name ENTITY_TARGET_TEXT direct unbox MUST bypass LocalHoleCache completely!");

        // 2. `@e[...]` sample stays on LocalHoleCache (directFastPath=false) so selectors don't deopt-loop!
        ExtractedSpine<TestSource> selEx = extractSampleSpine(
                engine, "tp $(target) ~ ~1 ~", Map.of("target", "@e[type=zombie]"), src, 0);
        assertNotNull(selEx);
        assertEquals(SpineHoleSpec.HoleKind.ENTITY_TARGET_TEXT, selEx.guardPlan().holes().getFirst().kind());
        assertFalse(selEx.guardPlan().holes().getFirst().directFastPath(),
                "Selector sample `@e[...]` MUST stay on LocalHoleCache (directFastPath=false)!");

        // 3. Simple score holder `scoreboard players add $(h) s 1` -> directFastPath=true, ZERO LocalHoleCache misses!
        ExtractedSpine<TestSource> shEx = extractSampleSpine(
                engine, "scoreboard players add $(h) s 1", Map.of("h", "#acc"), src, 0);
        assertNotNull(shEx);
        assertTrue(shEx.guardPlan().supportsZeroStringifyFastPath());
        SpineHoleSpec shHole = shEx.guardPlan().holes().getFirst();
        assertEquals(SpineHoleSpec.HoleKind.SCORE_HOLDER_TEXT, shHole.kind());
        assertTrue(shHole.directFastPath());
        assertTrue(shHole.usesDirectScalarUnbox());

        CompiledGuardArtifact<TestSource> shGuard = FusedMacroTestCompiler.compileGuard(
                LineSpec.identity(shEx.template(), shEx.guardPlan()), fx.unpacker, engine.maxRedirectDepth());
        verifyBytecode(shGuard.bytecode(), "B2 Direct ScoreHolderText Guard");
        FusedMacroRuntimeHelper.resetLocalHoleCacheStats();
        Object[] shOut = new Object[shGuard.totalHoles()];
        assertTrue(shGuard.guard().validateAndExtract(src, null, new Object[]{"#acc_1"}, shOut, null));
        assertEquals("#acc_1", shOut[0]);
        assertTrue(shGuard.guard().validateAndExtract(src, null, new Object[]{"#acc_2"}, shOut, null));
        assertEquals("#acc_2", shOut[0]);
        assertFalse(shGuard.guard().validateAndExtract(src, null, new Object[]{"@a"}, shOut, null));
        assertFalse(shGuard.guard().validateAndExtract(src, null, new Object[]{"*"}, shOut, null));
        assertFalse(shGuard.guard().validateAndExtract(src, null, new Object[]{"bad space"}, shOut, null));
        assertEquals(0L, FusedMacroRuntimeHelper.localHoleCacheMisses(),
                "Simple SCORE_HOLDER_TEXT direct unbox MUST incur ZERO LocalHoleCache misses!");
    }

    @Test
    void c2VerifyEarlierUsableArgLocalSpanDoesNotShortCircuitNonEofWithoutSpace() {
        // C2 (R2-P0-6) regression: when span & suffix have no spaces and suffixEndsAtEof == false,
        // verifyEarlierUsableArgLocalSpan MUST run the earlier rule and fail closed if it reads past boundary
        // (previously `!atEof` inverted the check and falsely returned true!).
        Dictionary<TrackedInput> dict = new Dictionary<>();
        // Earlier rule consumes all readable chars and succeeds if it reaches end of input (so crossing boundary!)
        NamedRule<TrackedInput, Object> greedyEarlierRule = dict.put(Atom.of("test:greedy_earlier"), st -> {
            while (st.input().canRead()) {
                st.input().skip();
            }
            return "MATCHED";
        });
        // Template `cmd $(x)tail $(y)`: segment 0 = "cmd ", var 0 = $(x), segment 1 = "tail ", var 1 = $(y)
        // Span covering $(x) has staticSuffix = "tail" (no spaces!) and suffixEndsAtEof = false (followed by $(y))!
        StringTemplateParser.ParsedTemplate tpl = StringTemplateParser.parse("cmd $(x)tail$(y)");
        PosAnchor start = new PosAnchor(0, 4, false);
        PosAnchor end = new PosAnchor(1, 0, false);
        com.mcfjit.frontend.packrat.fusion.LocalSpanSpec spec =
                com.mcfjit.frontend.packrat.fusion.LocalSpanSpec.tryCreate(tpl, start, end);
        assertNotNull(spec);
        assertFalse(spec.suffixEndsAtEof(), "Suffix MUST NOT end at EOF because $(y) follows");
        assertEquals(-1, spec.staticSuffix().indexOf(' '), "Suffix 'tail' has no spaces");

        com.mojang.brigadier.tree.ArgumentCommandNode<TestSource, String> dummyArgNode =
                RequiredArgumentBuilder.<TestSource, String>argument("earlier", StringArgumentType.word()).build();
        SpineIr.EarlierArgGuard eg = new SpineIr.EarlierArgGuard(
                dummyArgNode, greedyEarlierRule, null, false,
                new com.mcfjit.frontend.packrat.jit.FirstCharSpaceAnalyzer.NeverContainsSpace(),
                false);
        boolean ok = FusedMacroRuntimeHelper.verifyEarlierUsableArgLocalSpan(
                new Object[]{"abc", "def"}, new int[]{0, 1}, spec, eg,
                new TestSource("c2", new ArrayList<>()), null, 8, null, new TestBrigadierFixture().unpacker);
        assertFalse(ok, "C2 regression: MUST fail closed (false) when earlier rule matches or crosses non-EOF boundary!");
    }

    @Test
    void c3CanonicalHoleAliasesRequireExactArgumentTypeIdentityAndSkipBlueprintPromotedHoles() {
        // C3 (R2-P0-7) regression: two distinct ArgumentType instances of the SAME class (with different parsing rules!)
        // MUST NEVER be canonicalized to the same hole even when backed by the same macro variable!
        final class PrefixedWordArg implements ArgumentType<String> {
            final String prefix;
            PrefixedWordArg(String prefix) { this.prefix = prefix; }

            @Override
            public String parse(com.mojang.brigadier.StringReader reader) throws CommandSyntaxException {
                int s = reader.getCursor();
                while (reader.canRead() && reader.peek() != ' ') reader.skip();
                if (reader.getCursor() == s) {
                    throw CommandSyntaxException.BUILT_IN_EXCEPTIONS.dispatcherExpectedArgumentSeparator().createWithContext(reader);
                }
                return prefix + ":" + reader.getString().substring(s, reader.getCursor());
            }
        }
        PrefixedWordArg argA = new PrefixedWordArg("A");
        PrefixedWordArg argB = new PrefixedWordArg("B");
        List<String> observed = new ArrayList<>();

        CommandDispatcher<TestSource> disp = new CommandDispatcher<>();
        disp.register(LiteralArgumentBuilder.<TestSource>literal("dual")
                .then(RequiredArgumentBuilder.<TestSource, String>argument("first", argA)
                        .then(RequiredArgumentBuilder.<TestSource, String>argument("second", argB)
                                .executes(ctx -> {
                                    observed.add(ctx.getArgument("first", String.class)
                                            + "|" + ctx.getArgument("second", String.class));
                                    return 1;
                                }))));

        TestBrigadierFixture fx = new TestBrigadierFixture();
        BrigadierIncrementalMacroEngine<TestSource> engine = BrigadierIncrementalMacroEngine.create(
                disp, ArgumentGrammarRegistry.createDefault(), fx.unpacker, PackratEngineConfig.DEFAULT);
        TestSource src = new TestSource("c3", new ArrayList<>());
        ExtractedSpine<TestSource> ex = extractSampleSpine(engine, "dual $(x) $(x)", Map.of("x", "val"), src, 0);
        assertNotNull(ex);
        assertEquals(2, ex.guardPlan().holes().size());

        BrigadierToIrLifter lifter = new BrigadierToIrLifter();
        BrigadierToIrLifter.LiftedSpineIr lifted = lifter.liftExtractedSpine(
                ResourceId.of("c3", "dual"), ex, 1, fx.unpacker, BrigadierToIrLifter.LiftOptions.DEFAULT);
        assertNotNull(lifted);
        // Extract the ParameterizedChainBlueprint from TEMPLATE_ACTION_CMD and verify BOTH holes retain distinct parsed values!
        ParameterizedChainBlueprint<TestSource> bp = null;
        for (IrOp op : collectOps(lifted.irFunction().body(), IrOp.Intrinsic.class::isInstance)) {
            IrOp.Intrinsic intr = (IrOp.Intrinsic) op;
            for (Expr arg : intr.args()) {
                if (arg instanceof Expr.Const c && c.value() instanceof ParameterizedChainBlueprint<?> rawBp) {
                    @SuppressWarnings("unchecked")
                    ParameterizedChainBlueprint<TestSource> castBp = (ParameterizedChainBlueprint<TestSource>) rawBp;
                    bp = castBp;
                }
            }
        }
        assertNotNull(bp, "Expected ParameterizedChainBlueprint for opaque `dual $(x) $(x)` command");
        // Verify hole 0 -> "A:hello" and hole 1 -> "B:hello" are NEVER aliased onto the same hole!
        var leaf = bp.instantiateLeafContext(src, new Object[]{"A:hello", "B:hello"}, null);
        assertNotNull(leaf);
        assertEquals("A:hello", leaf.getArgument("first", String.class));
        assertEquals("B:hello", leaf.getArgument("second", String.class));
    }

    @Test
    void c4LocalHoleCacheDeepCopiesMutableNbtValueAndRefusesCachingUnknownModdedObjects() {
        // C4 (R2-P0-10) regression:
        // (1) Mutable IR NbtValue.NbtCompound MUST be deep-copied even when McArgUnpacker uses default safeCachedArgValue!
        // (2) When safeCachedArgValue returns null (unknown/modded mutable object), LocalHoleCache MUST skip caching!
        TestBrigadierFixture fx = new TestBrigadierFixture();
        TestSource src = new TestSource("c4", new ArrayList<>());
        Dictionary<TrackedInput> dict = new Dictionary<>();
        StringTemplateParser.ParsedTemplate tpl = StringTemplateParser.parse("c4 $(v) ok");
        PosAnchor vStart = new PosAnchor(0, 3, false);
        PosAnchor vEnd = new PosAnchor(1, 0, false);
        com.mcfjit.frontend.packrat.fusion.LocalSpanSpec spanSpec =
                com.mcfjit.frontend.packrat.fusion.LocalSpanSpec.tryCreate(tpl, vStart, vEnd);
        assertNotNull(spanSpec);

        // (1) Mutable NbtValue.NbtCompound with default McArgUnpacker (does NOT manually copy NbtValue!)
        AtomicInteger nbtParses = new AtomicInteger();
        NamedRule<TrackedInput, NbtValue.NbtCompound> nbtRule = dict.put(Atom.of("c4:nbt_cmp"), st -> {
            int s = st.input().cursor();
            while (st.input().canRead() && st.input().peek() != ' ') st.input().skip();
            if (st.input().cursor() == s) return null;
            nbtParses.incrementAndGet();
            NbtValue.NbtCompound c = new NbtValue.NbtCompound();
            c.put("hp", new NbtValue.NbtInt(100));
            return c;
        });
        SpineHoleSpec nbtHole = new SpineHoleSpec(
                0, SpineHoleSpec.HoleKind.PARSED_VALUE,
                new SpineIr.HoleLeaf(nbtRule, vStart, vEnd, vEnd, PosAnchor.EMPTY_VARS),
                0, "v", '\0', 0L, 0L, 0.0, 0.0, false, false, false, false, vStart, vEnd, spanSpec);
        var nbtCaches = new com.mcfjit.frontend.packrat.fusion.LocalSpanSpec.LocalHoleCache[1];
        int[] idSlot1 = new int[]{0};

        Object firstNbt = FusedMacroRuntimeHelper.extractLocalSpanHole(
                new Object[]{"tok"}, idSlot1, nbtHole, src, null, 8, null, fx.unpacker, nbtCaches, 0);
        assertInstanceOf(NbtValue.NbtCompound.class, firstNbt);
        ((NbtValue.NbtCompound) firstNbt).put("hp", new NbtValue.NbtInt(-1));
        Object secondNbt = FusedMacroRuntimeHelper.extractLocalSpanHole(
                new Object[]{"tok"}, idSlot1, nbtHole, src, null, 8, null, fx.unpacker, nbtCaches, 0);
        assertEquals(1, nbtParses.get(), "NbtCompound MUST still hit LocalHoleCache (1 parse)!");
        assertNotSame(firstNbt, secondNbt);
        assertEquals(new NbtValue.NbtInt(100), ((NbtValue.NbtCompound) secondNbt).get("hp"),
                "Mutating returned NbtValue.NbtCompound MUST NEVER corrupt cached LocalHoleCache value!");

        // (2) Strict allowlist unpacker returning null for unknown modded object -> skips caching cleanly!
        McArgUnpacker strictAllowlistUnpacker = new McArgUnpacker() {
            @Override public ArgSpanKind classifyArgumentType(ArgumentType<?> t) { return fx.unpacker.classifyArgumentType(t); }
            @Override public CoordExpr unpackCoordinates(Object v) { return fx.unpacker.unpackCoordinates(v); }
            @Override public com.mcfjit.ir.model.RotExpr unpackRotation(Object v) { return fx.unpacker.unpackRotation(v); }
            @Override public com.mcfjit.ir.model.SelectorPlan unpackEntitySelector(Object v) { return fx.unpacker.unpackEntitySelector(v); }
            @Override public com.mcfjit.ir.model.ScoreHolder unpackScoreHolders(Object v) { return fx.unpacker.unpackScoreHolders(v); }
            @Override public com.mcfjit.ir.model.ScoreRange unpackIntRange(Object v) { return fx.unpacker.unpackIntRange(v); }
            @Override public NbtValue unpackNbtTag(Object v) { return fx.unpacker.unpackNbtTag(v); }
            @Override public com.mcfjit.ir.model.CompiledPath unpackNbtPath(Object v) { return fx.unpacker.unpackNbtPath(v); }
            @Override public com.mcfjit.ir.model.BlockMatcher unpackBlockMatcher(Object v) { return fx.unpacker.unpackBlockMatcher(v); }
            @Override public ResourceId unpackResourceId(Object v) { return fx.unpacker.unpackResourceId(v); }
            @Override public int unpackSwizzle(Object v) { return fx.unpacker.unpackSwizzle(v); }
            @Override public com.mcfjit.ir.model.ScoreArithKind unpackScoreOp(Object v) { return fx.unpacker.unpackScoreOp(v); }
            @Override public PredicatePayload unpackPredicateToJson(Object v) { return fx.unpacker.unpackPredicateToJson(v); }
            @Override public Object makeVec3Coordinates(double x, boolean rx, double y, boolean ry, double z, boolean rz, boolean loc) {
                return fx.unpacker.makeVec3Coordinates(x, rx, y, ry, z, rz, loc);
            }
            @Override public Object makeVec2Coordinates(double x, boolean rx, double z, boolean rz) {
                return fx.unpacker.makeVec2Coordinates(x, rx, z, rz);
            }
            @Override public Object makeRotation(float yaw, boolean ry, float pitch, boolean rp) {
                return fx.unpacker.makeRotation(yaw, ry, pitch, rp);
            }
            @Override public Number unwrapNumericTag(Object v) { return fx.unpacker.unwrapNumericTag(v); }
            @Override public String unwrapStringTag(Object v) { return fx.unpacker.unwrapStringTag(v); }
            @Override public Object copyCompoundTag(Object v) { return fx.unpacker.copyCompoundTag(v); }
            @Override public String stringifyVanillaTag(Object v) { return fx.unpacker.stringifyVanillaTag(v); }
            @Override public Object safeCachedArgValue(Object parsedValue) {
                return (parsedValue instanceof String) ? parsedValue : null; // reject unknown modded objects!
            }
        };
        AtomicInteger modParses = new AtomicInteger();
        NamedRule<TrackedInput, List<String>> modMutableRule = dict.put(Atom.of("c4:mod_list"), st -> {
            int s = st.input().cursor();
            while (st.input().canRead() && st.input().peek() != ' ') st.input().skip();
            if (st.input().cursor() == s) return null;
            modParses.incrementAndGet();
            List<String> list = new ArrayList<>();
            list.add("fresh");
            return list;
        });
        SpineHoleSpec modHole = new SpineHoleSpec(
                0, SpineHoleSpec.HoleKind.PARSED_VALUE,
                new SpineIr.HoleLeaf(modMutableRule, vStart, vEnd, vEnd, PosAnchor.EMPTY_VARS),
                0, "v", '\0', 0L, 0L, 0.0, 0.0, false, false, false, false, vStart, vEnd, spanSpec);
        var modCaches = new com.mcfjit.frontend.packrat.fusion.LocalSpanSpec.LocalHoleCache[1];

        @SuppressWarnings("unchecked")
        List<String> m1 = (List<String>) FusedMacroRuntimeHelper.extractLocalSpanHole(
                new Object[]{"same"}, idSlot1, modHole, src, null, 8, null, strictAllowlistUnpacker, modCaches, 0);
        m1.add("mutated");
        @SuppressWarnings("unchecked")
        List<String> m2 = (List<String>) FusedMacroRuntimeHelper.extractLocalSpanHole(
                new Object[]{"same"}, idSlot1, modHole, src, null, 8, null, strictAllowlistUnpacker, modCaches, 0);
        assertEquals(2, modParses.get(), "Unknown modded object returning null from safeCachedArgValue MUST skip caching!");
        assertNotSame(m1, m2);
        assertEquals(List.of("fresh"), m2);
    }

    @Test
    void phase1CrossLineHoleDedupEmitsSingleValidationCallAndPreservesMutableNbtIsolation() throws Exception {
        TestBrigadierFixture fx = new TestBrigadierFixture();
        BrigadierIncrementalMacroEngine<TestSource> engine = BrigadierIncrementalMacroEngine.create(
                fx.dispatcher, TestPackratArgumentBindings.createFixtureRegistry(fx), fx.unpacker);
        TestSource src = new TestSource("admin", new ArrayList<>());

        // A. 3-line scoreboard macro sharing $(holder) and $(obj) across all 3 lines
        List<String> sbParams = List.of("holder", "obj", "v1", "v2", "v3");
        String sbL1 = "scoreboard players set $(holder) $(obj) $(v1)";
        String sbL2 = "scoreboard players add $(holder) $(obj) $(v2)";
        String sbL3 = "scoreboard players remove $(holder) $(obj) $(v3)";
        ExtractedSpine<TestSource> sbEx1 = extractSampleSpine(engine, sbL1, Map.of("holder", "#p", "obj", "pts", "v1", "10"), src, 0);
        int off2 = sbEx1.guardPlan().holes().size();
        ExtractedSpine<TestSource> sbEx2 = extractSampleSpine(engine, sbL2, Map.of("holder", "#p", "obj", "pts", "v2", "5"), src, off2);
        int off3 = off2 + sbEx2.guardPlan().holes().size();
        ExtractedSpine<TestSource> sbEx3 = extractSampleSpine(engine, sbL3, Map.of("holder", "#p", "obj", "pts", "v3", "2"), src, off3);

        assertFalse(sbEx1.guardPlan().needsGuardState(), "Pure Mode-1 direct-unbox scoreboard line needs NO guardState");
        assertFalse(sbEx2.guardPlan().needsGuardState());
        assertFalse(sbEx3.guardPlan().needsGuardState());

        List<LineSpec> sbSpecs = List.of(
                LineSpec.mappedToParams(sbEx1.template(), sbEx1.guardPlan(), sbParams),
                LineSpec.mappedToParams(sbEx2.template(), sbEx2.guardPlan(), sbParams),
                LineSpec.mappedToParams(sbEx3.template(), sbEx3.guardPlan(), sbParams)
        );
        CompiledGuardArtifact<TestSource> sbGuard = FusedMacroTestCompiler.compileMultiLineGuard(
                sbSpecs, fx.unpacker, engine.maxRedirectDepth());
        verifyBytecode(sbGuard.bytecode(), "Dedup 3-Line Scoreboard Guard");

        Map<String, Integer> sbHelperCalls = countHelperInvocations(sbGuard.bytecode());
        assertEquals(1, sbHelperCalls.getOrDefault("extractScoreHolderTextUnboxed", 0),
                "Shared $(holder) across 3 lines MUST emit exactly 1 validation call, got: " + sbHelperCalls);
        assertEquals(1, sbHelperCalls.getOrDefault("extractWordHole", 0),
                "Shared $(obj) across 3 lines MUST emit exactly 1 validation call, got: " + sbHelperCalls);
        assertEquals(3, sbHelperCalls.getOrDefault("extractIntHole", 0),
                "3 distinct int args $(v1)/$(v2)/$(v3) must emit 3 int extractions, got: " + sbHelperCalls);

        Object[] sbOut = new Object[sbGuard.totalHoles()];
        assertTrue(sbGuard.guard().validateAndExtract(src, null, new Object[]{"#hero", "hp", 10, 5, 2}, sbOut, null),
                "Pure Mode-1 guard MUST execute cleanly with null IncrementalParseState!");
        assertEquals("#hero", sbOut[0]);
        assertEquals("hp", sbOut[1]);
        assertEquals(10, sbOut[2]);
        assertEquals("#hero", sbOut[3]);
        assertEquals("hp", sbOut[4]);
        assertEquals(5, sbOut[5]);
        assertEquals("#hero", sbOut[6]);
        assertEquals("hp", sbOut[7]);
        assertEquals(2, sbOut[8]);
        assertFalse(sbGuard.guard().validateAndExtract(src, null, new Object[]{"#hero", "bad obj", 10, 5, 2}, sbOut, null));

        // B. 3-line NBT path macro sharing $(uuid): players.$(uuid).hp / .mp / .atk
        List<String> pathParams = List.of("uuid");
        String pL1 = "data modify storage test:s players.$(uuid).hp set value 10";
        String pL2 = "data modify storage test:s players.$(uuid).mp set value 20";
        String pL3 = "data modify storage test:s players.$(uuid).atk set value 30";
        ExtractedSpine<TestSource> pEx1 = extractSampleSpine(engine, pL1, Map.of("uuid", "abc123"), src, 0);
        int pOff2 = pEx1.guardPlan().holes().size();
        ExtractedSpine<TestSource> pEx2 = extractSampleSpine(engine, pL2, Map.of("uuid", "abc123"), src, pOff2);
        int pOff3 = pOff2 + pEx2.guardPlan().holes().size();
        ExtractedSpine<TestSource> pEx3 = extractSampleSpine(engine, pL3, Map.of("uuid", "abc123"), src, pOff3);

        List<LineSpec> pathSpecs = List.of(
                LineSpec.mappedToParams(pEx1.template(), pEx1.guardPlan(), pathParams),
                LineSpec.mappedToParams(pEx2.template(), pEx2.guardPlan(), pathParams),
                LineSpec.mappedToParams(pEx3.template(), pEx3.guardPlan(), pathParams)
        );
        CompiledGuardArtifact<TestSource> pathGuard = FusedMacroTestCompiler.compileMultiLineGuard(
                pathSpecs, fx.unpacker, engine.maxRedirectDepth());
        verifyBytecode(pathGuard.bytecode(), "Dedup 3-Line NBT Path Key Guard");

        Map<String, Integer> pathHelperCalls = countHelperInvocations(pathGuard.bytecode());
        assertEquals(1, pathHelperCalls.getOrDefault("extractNbtPathKeyHole", 0),
                "Shared $(uuid) NBT path key across 3 lines MUST emit exactly 1 validation call, got: " + pathHelperCalls);

        Object[] pOut = new Object[pathGuard.totalHoles()];
        assertTrue(pathGuard.guard().validateAndExtract(src, null, new Object[]{"player_42"}, pOut, null));
        assertArrayEquals(new Object[]{"player_42", "player_42", "player_42"}, pOut);
        assertFalse(pathGuard.guard().validateAndExtract(src, null, new Object[]{"bad.key"}, pOut, null));

        // C. Soundness: mutable NBT_COMPOUND holes MUST NEVER be deduplicated across lines!
        List<String> nbtParams = List.of("tag");
        String nL1 = "data merge storage test:a $(tag)";
        String nL2 = "data merge storage test:b $(tag)";
        ExtractedSpine<TestSource> nEx1 = extractSampleSpine(engine, nL1, Map.of("tag", "{k:1}"), src, 0);
        int nOff2 = nEx1.guardPlan().holes().size();
        ExtractedSpine<TestSource> nEx2 = extractSampleSpine(engine, nL2, Map.of("tag", "{k:1}"), src, nOff2);
        assertTrue(nEx1.guardPlan().needsGuardState(), "NBT_COMPOUND hole with localSpan fallback requires guardState");
        List<LineSpec> nbtSpecs = List.of(
                LineSpec.mappedToParams(nEx1.template(), nEx1.guardPlan(), nbtParams),
                LineSpec.mappedToParams(nEx2.template(), nEx2.guardPlan(), nbtParams)
        );
        CompiledGuardArtifact<TestSource> nbtGuard = FusedMacroTestCompiler.compileMultiLineGuard(
                nbtSpecs, fx.unpacker, engine.maxRedirectDepth());
        verifyBytecode(nbtGuard.bytecode(), "Non-Dedup Mutable NBT Compound Guard");
        Map<String, Integer> nbtHelperCalls = countHelperInvocations(nbtGuard.bytecode());
        assertEquals(2, nbtHelperCalls.getOrDefault("extractNbtValueHole", 0),
                "Mutable NBT_COMPOUND holes MUST NOT be deduplicated across lines, got: " + nbtHelperCalls);

        // D. Async Tier4FusedMacroFunction: deduplicates pending shapes & discards stale builds on generation invalidation!
        List<Runnable> queuedTasks = new ArrayList<>();
        java.util.concurrent.atomic.AtomicBoolean genValid = new java.util.concurrent.atomic.AtomicBoolean(true);
        Tier4FusedMacroFunction<TestSource> asyncFn = new Tier4FusedMacroFunction<>(
                new ResourceId("test", "async_dedup"),
                engine,
                List.of(new Tier4FusedMacroFunction.FunctionLine.DynamicLine<>(
                        StringTemplateParser.parse("scoreboard players set @s pts $(val)"),
                        "scoreboard players set @s pts $(val)", 1)),
                List.of("val"),
                BrigadierToIrLifter.LiftOptions.DEFAULT,
                capturingPhase2Compiler(null),
                queuedTasks::add,
                genValid::get
        );
        // Promotion threshold is 2 -> call 2 queues 1 async task; calls 3..5 while pending MUST NOT re-submit!
        for (int i = 1; i <= 5; i++) {
            assertTrue(asyncFn.instantiateAndLearnFromRawArgs(src, new Object[]{i}).succeeded());
        }
        assertEquals(1, queuedTasks.size(), "Pending shape MUST NOT be re-submitted while async compile is in flight!");
        assertEquals(1, asyncFn.pendingAsyncCompiles());
        assertEquals(0, asyncFn.stats().compiledShapes());

        // Invalidate generation BEFORE task runs -> task discards cleanly without publishing!
        genValid.set(false);
        queuedTasks.remove(0).run();
        assertEquals(0, asyncFn.pendingAsyncCompiles(), "Pending count MUST return to 0 after stale discard");
        assertEquals(0, asyncFn.stats().compiledShapes(), "Stale async compile MUST NOT publish after generation invalidation!");

        // Now test valid async publish on fresh controller
        genValid.set(true);
        Tier4FusedMacroFunction<TestSource> asyncFn2 = new Tier4FusedMacroFunction<>(
                new ResourceId("test", "async_publish"),
                engine,
                List.of(new Tier4FusedMacroFunction.FunctionLine.DynamicLine<>(
                        StringTemplateParser.parse("scoreboard players set @s pts $(val)"),
                        "scoreboard players set @s pts $(val)", 1)),
                List.of("val"),
                BrigadierToIrLifter.LiftOptions.DEFAULT,
                capturingPhase2Compiler(null),
                queuedTasks::add,
                genValid::get
        );
        assertTrue(asyncFn2.instantiateAndLearnFromRawArgs(src, new Object[]{1}).succeeded());
        assertTrue(asyncFn2.instantiateAndLearnFromRawArgs(src, new Object[]{2}).succeeded());
        assertEquals(1, queuedTasks.size());
        assertEquals(1, asyncFn2.pendingAsyncCompiles());
        queuedTasks.remove(0).run();
        assertEquals(0, asyncFn2.pendingAsyncCompiles());
        assertEquals(1, asyncFn2.stats().compiledZeroStringifyShapes());
        Phase2Capture cap = new Phase2Capture();
        assertTrue(asyncFn2.tryExecuteFused(src, new Object[]{99}, cap, null, null, 0, 0, 0, 0, 0, 0));
        assertEquals(1, cap.callCount);
        assertEquals(99, cap.lastHoles[0]);
    }

    @Test
    void snbtQuotedStringAndSuffixedNumbersUseZeroCacheDirectUnboxAndCleanlyDeopt() throws Exception {
        TestBrigadierFixture fx = new TestBrigadierFixture();
        BrigadierIncrementalMacroEngine<TestSource> engine = BrigadierIncrementalMacroEngine.create(
                fx.dispatcher, TestPackratArgumentBindings.createFixtureRegistry(fx), fx.unpacker);
        TestSource src = new TestSource("admin", new ArrayList<>());

        // 1. All SNBT direct-unbox forms: quoted string, prefixed quoted string, unsuffixed number, and b/s/l/f/d suffixed numbers
        String tpl = "data merge storage test:st {root:{k:\"$(key)\",p:\"hi $(key)!\",v:$(val),d:$(dbl)d,f:$(flt)f,b:$(byt)b,s:$(sht)s,l:$(lng)L}}";
        List<String> params = List.of("key", "val", "dbl", "flt", "byt", "sht", "lng");
        ExtractedSpine<TestSource> ex = extractSampleSpine(engine, tpl, Map.of(
                "key", "k1", "val", "3", "dbl", "0.25", "flt", "1.5", "byt", "7", "sht", "300", "lng", "9999999999"
        ), src, 0);

        assertTrue(ex.guardPlan().supportsZeroStringifyFastPath(), "SNBT quoted + suffixed numbers MUST stay Mode-1!");
        List<SpineHoleSpec> holes = ex.guardPlan().holes();
        assertEquals(8, holes.size(), "holes=" + holes + " guards=" + ex.guardPlan().guards());
        assertFalse(ex.guardPlan().needsGuardState(),
                "Direct-unbox SNBT template MUST require ZERO guardState! guards=" + ex.guardPlan().guards() + " holes=" + holes);
        assertEquals(SpineHoleSpec.HoleKind.SNBT_QUOTED_STRING, holes.get(0).kind());
        assertTrue(holes.get(0).usesDirectAffixUnbox());
        assertFalse(holes.get(0).needsLocalCacheSlot());
        assertEquals(SpineHoleSpec.HoleKind.SNBT_QUOTED_STRING, holes.get(1).kind());
        assertTrue(holes.get(1).usesDirectAffixUnbox());
        assertEquals(SpineHoleSpec.HoleKind.NBT_NUMBER, holes.get(2).kind());
        assertEquals('\0', holes.get(2).staticPrefixChar());
        assertEquals(SpineHoleSpec.HoleKind.NBT_NUMBER, holes.get(3).kind());
        assertEquals('d', holes.get(3).staticPrefixChar());
        assertEquals('f', holes.get(4).staticPrefixChar());
        assertEquals('b', holes.get(5).staticPrefixChar());
        assertEquals('s', holes.get(6).staticPrefixChar());
        assertEquals('l', holes.get(7).staticPrefixChar());
        for (SpineHoleSpec h : holes) {
            assertFalse(h.needsLocalCacheSlot(), "Hole " + h + " must NOT use LocalHoleCache");
        }

        CompiledGuardArtifact<TestSource> guard = FusedMacroTestCompiler.compileGuard(
                LineSpec.mappedToParams(ex.template(), ex.guardPlan(), params), fx.unpacker, engine.maxRedirectDepth());
        verifyBytecode(guard.bytecode(), "Direct SNBT Quoted + Suffixed Number Guard");
        Map<String, Integer> calls = countHelperInvocations(guard.bytecode());
        assertEquals(0, calls.getOrDefault("extractLocalSpanHole", 0), "Must NEVER emit extractLocalSpanHole: " + calls);
        assertEquals(2, calls.getOrDefault("extractSnbtQuotedStringSpanUnboxed", 0), "Expected 2 quoted SNBT unbox calls: " + calls);
        assertEquals(1, calls.getOrDefault("extractNbtNumberHole", 0), "Expected 1 unsuffixed NBT_NUMBER call: " + calls);
        assertEquals(5, calls.getOrDefault("extractSuffixedNbtNumberHole", 0), "Expected 5 suffixed NBT_NUMBER calls: " + calls);

        FusedMacroRuntimeHelper.resetLocalHoleCacheStats();
        Object[] out = new Object[8];
        // Valid cycling values (including empty string, boundary byte/short/long, -0.0, string numbers)
        assertTrue(guard.guard().validateAndExtract(src, null,
                new Object[]{"k1", 3, 0.25, 1.5f, 127, -32768, Long.MAX_VALUE}, out, null));
        assertEquals(new NbtValue.NbtString("k1"), out[0]);
        assertEquals(new NbtValue.NbtString("hi k1!"), out[1]);
        assertEquals(new NbtValue.NbtInt(3), out[2]);
        assertEquals(new NbtValue.NbtDouble(0.25), out[3]);
        assertEquals(new NbtValue.NbtFloat(1.5f), out[4]);
        assertEquals(new NbtValue.NbtByte((byte) 127), out[5]);
        assertEquals(new NbtValue.NbtShort((short) -32768), out[6]);
        assertEquals(new NbtValue.NbtLong(Long.MAX_VALUE), out[7]);

        assertTrue(guard.guard().validateAndExtract(src, null,
                new Object[]{"", -5, -0.0, "-2.25", "-128", "32767", "-9223372036854775808"}, out, null));
        assertEquals(new NbtValue.NbtString(""), out[0]);
        assertEquals(new NbtValue.NbtString("hi !"), out[1]);
        assertEquals(Double.doubleToRawLongBits(0.0), Double.doubleToRawLongBits(((NbtValue.NbtDouble) out[3]).value()));
        assertEquals(new NbtValue.NbtFloat(-2.25f), out[4]);
        assertEquals(new NbtValue.NbtByte((byte) -128), out[5]);
        assertEquals(new NbtValue.NbtShort((short) 32767), out[6]);
        assertEquals(new NbtValue.NbtLong(Long.MIN_VALUE), out[7]);

        assertEquals(0L, FusedMacroRuntimeHelper.localHoleCacheMisses());
        assertEquals(0L, FusedMacroRuntimeHelper.localHoleCacheHits());

        // Adversarial / boundary inputs MUST fail closed (deopt -> false)
        assertFalse(guard.guard().validateAndExtract(src, null, new Object[]{"a\"b", 1, 0.5, 1f, 1, 1, 1L}, out, null));
        assertFalse(guard.guard().validateAndExtract(src, null, new Object[]{"a\\b", 1, 0.5, 1f, 1, 1, 1L}, out, null));
        assertFalse(guard.guard().validateAndExtract(src, null, new Object[]{"a\nb", 1, 0.5, 1f, 1, 1, 1L}, out, null));
        assertFalse(guard.guard().validateAndExtract(src, null, new Object[]{"k1", 1, Double.NaN, 1f, 1, 1, 1L}, out, null));
        assertFalse(guard.guard().validateAndExtract(src, null, new Object[]{"k1", 1, "01", 1f, 1, 1, 1L}, out, null));
        assertFalse(guard.guard().validateAndExtract(src, null, new Object[]{"k1", 1, "1.5f", 1f, 1, 1, 1L}, out, null));
        assertFalse(guard.guard().validateAndExtract(src, null, new Object[]{"k1", 1, "", 1f, 1, 1, 1L}, out, null));
        assertFalse(guard.guard().validateAndExtract(src, null, new Object[]{"k1", 1, 0.5, 1f, 128, 1, 1L}, out, null));
        assertFalse(guard.guard().validateAndExtract(src, null, new Object[]{"k1", 1, 0.5, 1f, 1.5, 1, 1L}, out, null));
        assertFalse(guard.guard().validateAndExtract(src, null, new Object[]{"k1", 1, 0.5, 1f, 1, 32768, 1L}, out, null));

        // 2. Non-delimited suffix (`$(v)data`) must NOT misclassify as suffixed NBT_NUMBER
        ExtractedSpine<TestSource> wordEx = extractSampleSpine(
                engine, "data merge storage test:st {k:$(v)data}", Map.of("v", "1"), src, 0);
        assertEquals(SpineHoleSpec.HoleKind.NBT_VALUE, wordEx.guardPlan().holes().getFirst().kind());
    }

    @Test
    void defaultRequirementPermissionGuardsPrunedWhileCustomRequirementsPreserved() throws Exception {
        assertSame(
                com.mojang.brigadier.builder.LiteralArgumentBuilder.literal("_").getRequirement(),
                com.mojang.brigadier.builder.RequiredArgumentBuilder.argument("_",
                        com.mojang.brigadier.arguments.IntegerArgumentType.integer()).getRequirement(),
                "Brigadier default s->true requirement must be a shared singleton across literal & argument builders"
        );

        TestBrigadierFixture fx = new TestBrigadierFixture();
        // Add a custom permission-guarded command to verify custom .requires(...) is NEVER pruned
        fx.dispatcher.register(com.mojang.brigadier.builder.LiteralArgumentBuilder.<TestSource>literal("restricted")
                .requires(s -> "admin".equals(s.name))
                .then(com.mojang.brigadier.builder.RequiredArgumentBuilder.<TestSource, Integer>argument("v",
                                com.mojang.brigadier.arguments.IntegerArgumentType.integer())
                        .executes(c -> com.mojang.brigadier.arguments.IntegerArgumentType.getInteger(c, "v"))));

        BrigadierIncrementalMacroEngine<TestSource> engine = BrigadierIncrementalMacroEngine.create(
                fx.dispatcher, TestPackratArgumentBindings.createFixtureRegistry(fx), fx.unpacker);
        TestSource admin = new TestSource("admin", new ArrayList<>());
        TestSource guest = new TestSource("guest", new ArrayList<>());

        // Unconstrained command: ALL nodes use default s->true -> 0 NodePermissionGuards & 0 canUse calls!
        ExtractedSpine<TestSource> openEx = extractSampleSpine(
                engine, "scoreboard players add #acc obj $(val)", Map.of("val", "5"), admin, 0);
        long openPermGuards = openEx.guardPlan().guards().stream()
                .filter(g -> g instanceof SpineGuardSpec.NodePermissionGuard).count();
        assertEquals(0L, openPermGuards, "Default s->true Brigadier nodes must be pruned from NodePermissionGuards");
        CompiledGuardArtifact<TestSource> openGuard = FusedMacroTestCompiler.compileGuard(
                LineSpec.mappedToParams(openEx.template(), openEx.guardPlan(), List.of("val")),
                fx.unpacker, engine.maxRedirectDepth());
        assertEquals(0, countHelperInvocations(openGuard.bytecode()).getOrDefault("canUse", 0));

        // Restricted command: root has custom .requires(...), child arg has default s->true -> exactly 1 NodePermissionGuard!
        ExtractedSpine<TestSource> resEx = extractSampleSpine(
                engine, "restricted $(val)", Map.of("val", "7"), admin, 0);
        long resPermGuards = resEx.guardPlan().guards().stream()
                .filter(g -> g instanceof SpineGuardSpec.NodePermissionGuard).count();
        assertEquals(1L, resPermGuards, "Custom .requires(...) node MUST retain its NodePermissionGuard!");
        CompiledGuardArtifact<TestSource> resGuard = FusedMacroTestCompiler.compileGuard(
                LineSpec.mappedToParams(resEx.template(), resEx.guardPlan(), List.of("val")),
                fx.unpacker, engine.maxRedirectDepth());
        Object[] out = new Object[1];
        assertTrue(resGuard.guard().validateAndExtract(admin, null, new Object[]{7}, out, null));
        assertFalse(resGuard.guard().validateAndExtract(guest, null, new Object[]{7}, out, null),
                "Custom .requires(...) guard MUST still reject unauthorized callers!");
    }

    @Test
    void preferredShapeTwoStrikeHysteresisPreventsPingPongAndSwitchesOnSustainedPhase() {
        TestBrigadierFixture fx = new TestBrigadierFixture();
        BrigadierIncrementalMacroEngine<TestSource> engine = BrigadierIncrementalMacroEngine.create(
                fx.dispatcher, TestPackratArgumentBindings.createFixtureRegistry(fx), fx.unpacker);
        TestSource src = new TestSource("admin", new ArrayList<>());

        String tpl = "scoreboard players $(op) #acc obj $(val)";
        Tier4FusedMacroFunction<TestSource> fn = new Tier4FusedMacroFunction<>(
                new ResourceId("test", "hysteresis_dyn"),
                engine,
                List.of(new Tier4FusedMacroFunction.FunctionLine.DynamicLine<>(
                        StringTemplateParser.parse(tpl), tpl, 1)),
                List.of("op", "val"),
                BrigadierToIrLifter.LiftOptions.DEFAULT,
                capturingPhase2Compiler(null)
        );
        // Learn both shapes: remove first, then add (so add starts as preferred)
        assertTrue(fn.instantiateAndLearnFromRawArgs(src, new Object[]{"remove", 1}).succeeded());
        assertTrue(fn.instantiateAndLearnFromRawArgs(src, new Object[]{"remove", 2}).succeeded());
        assertTrue(fn.instantiateAndLearnFromRawArgs(src, new Object[]{"add", 3}).succeeded());
        assertTrue(fn.instantiateAndLearnFromRawArgs(src, new Object[]{"add", 4}).succeeded());
        assertEquals(2, fn.stats().compiledZeroStringifyShapes());

        Phase2Capture cap = new Phase2Capture();
        // Interleaved 4x add + 1x remove for 10 cycles: 2-strike hysteresis keeps `add` preferred -> ONLY 10 deopts (not 20!)
        for (int c = 0; c < 10; c++) {
            for (int k = 0; k < 4; k++) {
                assertTrue(fn.tryExecuteFused(src, new Object[]{"add", k}, cap, null, null, 0, 0, 0, 0, 0, 0));
            }
            assertTrue(fn.tryExecuteFused(src, new Object[]{"remove", c}, cap, null, null, 0, 0, 0, 0, 0, 0));
        }
        assertEquals(50L, fn.stats().tier4Hits());
        assertEquals(10L, fn.stats().tier4Deopts(), "Interleaved 4:1 pattern must incur 1 deopt per minority call, not 2!");

        // Sustained phase switch (10 consecutive `remove`s): cycle 9 already ended on `remove` (strike 1),
        // so the 1st sustained `remove` hits strike 2 and promotes `remove` to preferred -> +1 deopt total (11)!
        for (int k = 0; k < 10; k++) {
            assertTrue(fn.tryExecuteFused(src, new Object[]{"remove", k}, cap, null, null, 0, 0, 0, 0, 0, 0));
        }
        assertEquals(60L, fn.stats().tier4Hits());
        assertEquals(11L, fn.stats().tier4Deopts(), "2 consecutive misses must promote new phase to preferred!");
    }

    @Test
    void legacyHomogeneousListHostSkipsPartialListDecompositionForPolymorphicElements() {
        TestBrigadierFixture fx = new TestBrigadierFixture();
        com.mcfjit.frontend.McArgUnpacker legacyUnpacker = (com.mcfjit.frontend.McArgUnpacker)
                java.lang.reflect.Proxy.newProxyInstance(
                        com.mcfjit.frontend.McArgUnpacker.class.getClassLoader(),
                        new Class<?>[]{com.mcfjit.frontend.McArgUnpacker.class},
                        (proxy, method, args) -> {
                            if ("allowsHeterogeneousSnbtLists".equals(method.getName())) {
                                return false;
                            }
                            return method.invoke(fx.unpacker, args);
                        });

        // Use STANDALONE_LEGACY (MC < 1.21.5 homogeneous lists!)
        BrigadierIncrementalMacroEngine<TestSource> engine = BrigadierIncrementalMacroEngine.create(
                fx.dispatcher,
                TestPackratArgumentBindings.createFixtureRegistry(fx, com.mcfjit.frontend.packrat.grammar.StandaloneSnbtHostOps.STANDALONE_LEGACY),
                legacyUnpacker);
        TestSource src = new TestSource("runner", new ArrayList<>());

        // 1. Unsuffixed `$(v)` inside `[1, $(v)]` can become Double (2.5) at runtime -> MUST NOT decompose into
        //    MacroTemplateList on MC < 1.21.5; Phase 1 must run snbt:value + hostOps.buildList and REJECT `[1, 2.5]`!
        String mixedTpl = "data merge storage test:st {out:[1, $(v)]}";
        ExtractedSpine<TestSource> exMixed = extractSampleSpine(engine, mixedTpl, Map.of("v", "2"), src, 0);
        assertNotNull(exMixed);
        assertEquals(1, exMixed.guardPlan().holes().size());
        assertEquals(SpineHoleSpec.HoleKind.NBT_VALUE, exMixed.guardPlan().holes().get(0).kind(),
                "On MC < 1.21.5, [1, $(v)] must keep polymorphic NBT_VALUE hole so Phase 1 enforces list homogeneity!");

        // Compile guard invoker and verify `[1, 2]` succeeds while `[1, 2.5]` fails in Phase 1 (zero Phase-2 side effects)!
        BrigadierToIrLifter.LiftedSpineIr liftedMixed = new BrigadierToIrLifter().liftExtractedSpine(
                new ResourceId("test", "legacy_list_atomic"), exMixed, 1, legacyUnpacker,
                BrigadierToIrLifter.LiftOptions.DEFAULT);
        assertNotNull(liftedMixed);
        CompiledInvokerArtifact<TestSource> art = FusedMacroTestCompiler.compileMultiLineInvoker(
                List.of(LineSpec.mappedToParams(exMixed.template(), exMixed.guardPlan(), List.of("v"))),
                CAPTURE_PHASE2_MH.bindTo(liftedMixed.irFunction()),
                legacyUnpacker,
                engine.maxRedirectDepth());
        IncrementalParseState<CommandTrackedInput<TestSource>> reusable = IncrementalParseState.createReusable();
        Phase2Capture cap = new Phase2Capture();
        assertTrue(art.invoker().tryExecute(src, null, new Object[]{2}, reusable, cap, null, null, 0, 0, 0, 0, 0, 0),
                "Homogeneous [1, 2] must pass Phase 1");
        assertFalse(art.invoker().tryExecute(src, null, new Object[]{2.5}, reusable, cap, null, null, 0, 0, 0, 0, 0, 0),
                "Heterogeneous [1, 2.5] MUST fail Phase 1 atomically on MC < 1.21.5!");

        // 2. Statically homogeneous suffixed list `[1.0d, $(v)d]` STILL decomposes safely to NBT_NUMBER on MC < 1.21.5!
        String homTpl = "data merge storage test:st {out:[1.0d, $(v)d]}";
        ExtractedSpine<TestSource> exHom = extractSampleSpine(engine, homTpl, Map.of("v", "2.5"), src, 0);
        assertNotNull(exHom);
        assertEquals(1, exHom.guardPlan().holes().size());
        assertEquals(SpineHoleSpec.HoleKind.NBT_NUMBER, exHom.guardPlan().holes().get(0).kind(),
                "Statically homogeneous [1.0d, $(v)d] must still decompose to suffixed NBT_NUMBER on MC < 1.21.5!");
    }

    private static Map<String, Integer> countHelperInvocations(byte[] bytecode) {
        Map<String, Integer> counts = new LinkedHashMap<>();
        String helperOwner = org.objectweb.asm.Type.getInternalName(FusedMacroRuntimeHelper.class);
        new org.objectweb.asm.ClassReader(bytecode).accept(new org.objectweb.asm.ClassVisitor(org.objectweb.asm.Opcodes.ASM9) {
            @Override
            public org.objectweb.asm.MethodVisitor visitMethod(int access, String name, String desc, String sig, String[] ex) {
                return new org.objectweb.asm.MethodVisitor(org.objectweb.asm.Opcodes.ASM9) {
                    @Override
                    public void visitMethodInsn(int opcode, String owner, String mName, String mDesc, boolean itf) {
                        if (helperOwner.equals(owner)) {
                            counts.merge(mName, 1, Integer::sum);
                        }
                    }
                };
            }
        }, 0);
        return counts;
    }

    private static boolean containsQuery(Expr expr, com.mcfjit.ir.model.OpDesc desc) {
        if (expr == null) return false;
        if (expr instanceof Expr.Query q) {
            if (q.desc().equals(desc)) return true;
            for (Expr a : q.args()) {
                if (containsQuery(a, desc)) return true;
            }
            return false;
        }
        if (expr instanceof Expr.Unary u) return containsQuery(u.operand(), desc);
        if (expr instanceof Expr.Binary b) return containsQuery(b.lhs(), desc) || containsQuery(b.rhs(), desc);
        if (expr instanceof Expr.InRange ir) return containsQuery(ir.value(), desc);
        return false;
    }
}
