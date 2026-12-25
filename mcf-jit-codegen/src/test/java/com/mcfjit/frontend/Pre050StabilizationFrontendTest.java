package com.mcfjit.frontend;

import com.google.gson.JsonParser;
import com.mcfjit.frontend.TestBrigadierFixture.TestCompoundTag;
import com.mcfjit.frontend.TestBrigadierFixture.TestCoordsArg;
import com.mcfjit.frontend.TestBrigadierFixture.TestNumTag;
import com.mcfjit.frontend.TestBrigadierFixture.TestSource;
import com.mcfjit.frontend.lift.BrigadierToIrLifter;
import com.mcfjit.frontend.lift.BrigadierToIrLifter.LiftOptions;
import com.mcfjit.frontend.lift.OperandEffectDeriver;
import com.mcfjit.frontend.packrat.BrigadierIncrementalMacroEngine;
import com.mcfjit.frontend.packrat.PackratEngineConfig;
import com.mcfjit.frontend.packrat.TestPackratArgumentBindings;
import com.mcfjit.frontend.packrat.brigadier.ArgumentGrammarRegistry;
import com.mcfjit.frontend.packrat.brigadier.ProjectedCommandGrammar;
import com.mcfjit.frontend.packrat.brigadier.CommandTrackedInput;
import com.mcfjit.frontend.packrat.brigadier.IsolatedSpanTrackedInput;
import com.mcfjit.frontend.packrat.brigadier.ParsedChainResult;
import com.mcfjit.frontend.packrat.brigadier.RelativeParsedArg;
import com.mcfjit.frontend.packrat.brigadier.RelativeParsedNode;
import com.mcfjit.frontend.packrat.brigadier.RelativeStage;
import com.mcfjit.frontend.packrat.brigadier.ScopedBrigadierReader;
import com.mcfjit.frontend.packrat.core.Grammar;
import com.mcfjit.frontend.packrat.core.IncrementalParseState;
import com.mcfjit.frontend.packrat.core.TrackedInput;
import com.mcfjit.frontend.packrat.core.TrackingStringReader;
import com.mcfjit.jit.macro.FusedMacroGuardCompiler;
import com.mcfjit.jit.macro.FusedMacroGuardCompiler.LineSpec;
import com.mcfjit.jit.macro.FusedMacroTestCompiler;
import com.mcfjit.jit.macro.FusedMacroTestCompiler.CompiledGuardArtifact;
import com.mcfjit.frontend.packrat.grammar.StandaloneSnbtHostOps;
import com.mcfjit.frontend.packrat.fusion.FusedMacroRuntimeHelper;
import com.mcfjit.jit.macro.IrPhase2Compiler;
import com.mcfjit.frontend.packrat.fusion.ParameterizedChainBlueprint;
import com.mcfjit.frontend.packrat.fusion.SpineHoleSpec;
import com.mcfjit.frontend.packrat.fusion.SpineStageExtractor.ExtractedSpine;
import com.mcfjit.jit.macro.Tier4FusedMacroFunction;
import com.mcfjit.jit.macro.Tier4FusedMacroFunction.FunctionLine;
import com.mcfjit.jit.macro.Tier4FusedMacroLine;
import com.mcfjit.frontend.packrat.grammar.CoordsPackratGrammar;
import com.mcfjit.frontend.packrat.grammar.NbtPathPackratGrammar;
import com.mcfjit.frontend.packrat.grammar.ScalarPackratGrammars;
import com.mcfjit.frontend.packrat.grammar.SnbtPackratGrammar;
import com.mcfjit.frontend.packrat.jit.SpineIr;
import com.mcfjit.frontend.packrat.jit.SpineIrBuilder;
import com.mcfjit.frontend.packrat.macro.TemplateEditBuilder;
import com.mcfjit.frontend.predicate.JsonPredicateLowerer;
import com.mcfjit.frontend.predicate.JsonPredicateLowerer.Options;
import com.mcfjit.frontend.predicate.JsonPredicateLowerer.ResolvedPredicate;
import com.mcfjit.frontend.template.StringTemplateParser;
import com.mcfjit.ir.model.BlockMatcher;
import com.mcfjit.ir.model.CompiledPath;
import com.mcfjit.ir.model.CoordExpr;
import com.mcfjit.ir.model.DoubleRange;
import com.mcfjit.ir.model.Expr;
import com.mcfjit.ir.model.IrFunction;
import com.mcfjit.ir.model.IrOp;
import com.mcfjit.ir.model.NbtValue;
import com.mcfjit.ir.model.OpDesc;
import com.mcfjit.ir.model.OpRegistry;
import com.mcfjit.ir.model.Region;
import com.mcfjit.ir.model.ResourceId;
import com.mcfjit.ir.model.RotExpr;
import com.mcfjit.ir.model.ScoreArithKind;
import com.mcfjit.ir.model.ScoreHolder;
import com.mcfjit.ir.model.ScoreRange;
import com.mcfjit.ir.model.SelectorPlan;
import com.mcfjit.ir.model.PredicateSpecs;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.ArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.builder.RequiredArgumentBuilder;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.context.ContextChain;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.time.Duration;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Targeted pre-0.5.0 stabilization regression suite for {@code mcf-brigadier-frontend}:
 * covers A-P0-1, A-P0-2, A-P0-3, A-P0-4, P1-A1, P1-A2, P1-A3, P1-A4, P1-B5, P1-C3,
 * P2-1, P2-2, and P2-3.
 * <p>
 * Strictly zero {@code net.minecraft.*} imports.
 */
final class Pre050StabilizationFrontendTest {

    private TestBrigadierFixture fx;
    private BrigadierToIrLifter lifter;
    private TestSource source;

    private static final MethodHandle CAPTURE_PHASE2_MH;

    static {
        try {
            CAPTURE_PHASE2_MH = MethodHandles.lookup().findStatic(
                    Pre050StabilizationFrontendTest.class,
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
        } catch (ReflectiveOperationException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    private static final class Phase2Capture {
        final AtomicInteger callCount = new AtomicInteger();
        volatile Object[] lastHoles;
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
            cap.callCount.incrementAndGet();
            cap.lastHoles = holeArgs == null ? null : holeArgs.clone();
        }
    }

    private static IrPhase2Compiler capturingCompiler() {
        return com.mcfjit.jit.macro.FusedMacroTestCompiler.phase2Stub(irFn -> CAPTURE_PHASE2_MH.bindTo(irFn));
    }

    private enum SampleAxis { X, Y, Z }

    /** Delegating {@link McArgUnpacker} base for targeted overrides in unit tests. */
    private static class DelegatingUnpacker implements McArgUnpacker {
        protected final McArgUnpacker delegate;

        DelegatingUnpacker(McArgUnpacker delegate) {
            this.delegate = delegate;
        }

        @Override public ArgSpanKind classifyArgumentType(ArgumentType<?> type) { return delegate.classifyArgumentType(type); }
        @Override public ArgumentType<?> unwrapBrigadierArgumentType(ArgumentType<?> type) { return delegate.unwrapBrigadierArgumentType(type); }
        @Override public CoordExpr unpackCoordinates(Object argValue) { return delegate.unpackCoordinates(argValue); }
        @Override public RotExpr unpackRotation(Object argValue) { return delegate.unpackRotation(argValue); }
        @Override public SelectorPlan unpackEntitySelector(Object argValue) { return delegate.unpackEntitySelector(argValue); }
        @Override public SelectorPlan unpackEntitySelector(Object argValue, String rawSlice) { return delegate.unpackEntitySelector(argValue, rawSlice); }
        @Override public ScoreHolder unpackScoreHolders(Object argValue) { return delegate.unpackScoreHolders(argValue); }
        @Override public ScoreHolder unpackScoreHolders(Object argValue, String rawSlice) { return delegate.unpackScoreHolders(argValue, rawSlice); }
        @Override public ScoreRange unpackIntRange(Object argValue) { return delegate.unpackIntRange(argValue); }
        @Override public DoubleRange unpackDoubleRange(Object argValue) { return delegate.unpackDoubleRange(argValue); }
        @Override public NbtValue unpackNbtTag(Object argValue) { return delegate.unpackNbtTag(argValue); }
        @Override public CompiledPath unpackNbtPath(Object argValue) { return delegate.unpackNbtPath(argValue); }
        @Override public BlockMatcher unpackBlockMatcher(Object argValue) { return delegate.unpackBlockMatcher(argValue); }
        @Override public BlockMatcher unpackBlockMatcher(Object argValue, String rawSlice) { return delegate.unpackBlockMatcher(argValue, rawSlice); }
        @Override public ResourceId unpackResourceId(Object argValue) { return delegate.unpackResourceId(argValue); }
        @Override public ResourceRef unpackResourceOrTag(Object argValue) { return delegate.unpackResourceOrTag(argValue); }
        @Override public int unpackSwizzle(Object argValue) { return delegate.unpackSwizzle(argValue); }
        @Override public ScoreArithKind unpackScoreOp(Object argValue) { return delegate.unpackScoreOp(argValue); }
        @Override public PredicatePayload unpackPredicateToJson(Object argValue) { return delegate.unpackPredicateToJson(argValue); }
        @Override public Object makeVec3Coordinates(double x, boolean relX, double y, boolean relY, double z, boolean relZ, boolean local) {
            return delegate.makeVec3Coordinates(x, relX, y, relY, z, relZ, local);
        }
        @Override public Object makeVec2Coordinates(double x, boolean relX, double z, boolean relZ) {
            return delegate.makeVec2Coordinates(x, relX, z, relZ);
        }
        @Override public Object makeRotation(float yaw, boolean relYaw, float pitch, boolean relPitch) {
            return delegate.makeRotation(yaw, relYaw, pitch, relPitch);
        }
        @Override public Number unwrapNumericTag(Object nbtTag) { return delegate.unwrapNumericTag(nbtTag); }
        @Override public String unwrapStringTag(Object nbtTag) { return delegate.unwrapStringTag(nbtTag); }
        @Override public Object copyCompoundTag(Object nbtTag) { return delegate.copyCompoundTag(nbtTag); }
        @Override public Object copyNbtTag(Object nbtTag) { return delegate.copyNbtTag(nbtTag); }
        @Override public String stringifyVanillaTag(Object nbtTag) { return delegate.stringifyVanillaTag(nbtTag); }
        @Override public boolean isCoordinatesArgumentType(ArgumentType<?> type) { return delegate.isCoordinatesArgumentType(type); }
        @Override public boolean isRotationArgumentType(ArgumentType<?> type) { return delegate.isRotationArgumentType(type); }
        @Override public boolean requiresCenterCorrect(ArgumentType<?> type) { return delegate.requiresCenterCorrect(type); }
        @Override public boolean isIntCoordsArgumentType(ArgumentType<?> type) { return delegate.isIntCoordsArgumentType(type); }
        @Override public boolean isCompoundTagOnlyType(ArgumentType<?> type) { return delegate.isCompoundTagOnlyType(type); }
        @Override public boolean isPlayersOnlyEntityArgumentType(ArgumentType<?> type) { return delegate.isPlayersOnlyEntityArgumentType(type); }
        @Override public boolean isScoreHolderArgumentType(ArgumentType<?> type) { return delegate.isScoreHolderArgumentType(type); }
        @Override public Object permissionCacheKey(Object source) { return delegate.permissionCacheKey(source); }
        @Override public Object safeCachedArgValue(Object parsed) { return delegate.safeCachedArgValue(parsed); }
        @Override public boolean isValidMacroNbtTag(Object tag) { return delegate.isValidMacroNbtTag(tag); }
    }

    @BeforeEach
    void setUp() {
        fx = new TestBrigadierFixture();
        lifter = new BrigadierToIrLifter();
        source = new TestSource("tester", new ArrayList<>());
    }

    // =========================================================================
    // A-P0-1: AB-BA Deadlock Prevention in Tier4FusedMacroLine
    // =========================================================================

    @Test
    void a_p0_1_tier4FusedMacroLineConcurrentAsyncCompileAndFallbackNeverDeadlocks() {
        assertTimeoutPreemptively(Duration.ofSeconds(10), () -> {
            PackratEngineConfig cfg = new PackratEngineConfig(
                    CommandTrackedInput.DEFAULT_MAX_REDIRECT_DEPTH,
                    2, // promotionThreshold
                    1, // maxShapesPerLine -> hits cap immediately and triggers releaseScope in async finally!
                    16,
                    8,
                    SpineIrBuilder.DEFAULT_MAX_SPINE_NODES,
                    128
            );
            McArgUnpacker permUnpacker = new DelegatingUnpacker(fx.unpacker) {
                @Override
                public Object permissionCacheKey(Object src) {
                    return (src instanceof TestSource ts) ? ts.name : null;
                }
            };
            BrigadierIncrementalMacroEngine<TestSource> engine = BrigadierIncrementalMacroEngine.create(
                    fx.dispatcher.getRoot(),
                    TestPackratArgumentBindings.createFixtureRegistry(fx),
                    permUnpacker,
                    cfg
            );
            ExecutorService pool = Executors.newFixedThreadPool(2);
            try {
                // Repeat across multiple lines/scopes to stress interleaving between
                // fallbackLine.instantiateWithOptionalTrace(...) and async fallbackLine.releaseScope(source).
                for (int round = 0; round < 20; round++) {
                    CountDownLatch compileStarted = new CountDownLatch(1);
                    IrPhase2Compiler slowCompiler = com.mcfjit.jit.macro.FusedMacroTestCompiler.phase2Stub(irFn -> {
                        compileStarted.countDown();
                        try {
                            Thread.sleep(2);
                        } catch (InterruptedException ie) {
                            Thread.currentThread().interrupt();
                        }
                        return CAPTURE_PHASE2_MH.bindTo(irFn);
                    });
                    Tier4FusedMacroLine<TestSource> line = new Tier4FusedMacroLine<>(
                            engine,
                            StringTemplateParser.parse("scoreboard players set @s obj $(v)"),
                            List.of("v"),
                            LiftOptions.DEFAULT,
                            slowCompiler,
                            pool,
                            () -> true
                    );
                    TestSource s0 = new TestSource("scope_" + round, new ArrayList<>());
                    // Warm up until async compilation is scheduled, then hammer evaluateAndLearnFallback
                    // concurrently while async compile finishes and calls releaseScope(s0).
                    for (int i = 1; i <= 12; i++) {
                        String val = String.valueOf(i);
                        var res = line.evaluateAndLearnFallback(s0, new Object[]{val}, Map.of("v", val));
                        assertTrue(res.succeeded());
                    }
                    assertTrue(compileStarted.await(5, TimeUnit.SECONDS), "Async compile must start");
                    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                    while (line.pendingAsyncCompiles() > 0 && System.nanoTime() < deadline) {
                        var res = line.evaluateAndLearnFallback(s0, new Object[]{"99"}, Map.of("v", "99"));
                        assertTrue(res.succeeded());
                        Thread.yield();
                    }
                    assertEquals(0, line.pendingAsyncCompiles(), "Async compile must drain cleanly");
                    Phase2Capture cap = new Phase2Capture();
                    assertTrue(line.tryExecuteFused(s0, new Object[]{"42"}, cap, null, null, 0, 0, 0, 0, 0, 0));
                    assertEquals(1, cap.callCount.get());
                }
            } finally {
                pool.shutdownNow();
            }
        });
    }

    // =========================================================================
    // A-P0-2: Space-Delimiter & Gap-Width Guards Between Adjacent Steps
    // =========================================================================

    @Test
    void a_p0_2_spaceDelimiterAndGapWidthGuardsRejectVariableSuppliedSpacesAndEmptyGapInjections() {
        CommandDispatcher<TestSource> disp = new CommandDispatcher<>();
        disp.register(LiteralArgumentBuilder.<TestSource>literal("cmd")
                .then(RequiredArgumentBuilder.<TestSource, String>argument("a", StringArgumentType.string())
                        .then(LiteralArgumentBuilder.<TestSource>literal("bar").executes(c -> 1))));
        disp.register(LiteralArgumentBuilder.<TestSource>literal("say")
                .then(RequiredArgumentBuilder.<TestSource, String>argument("msg", StringArgumentType.greedyString())
                        .executes(c -> 1)));

        BrigadierIncrementalMacroEngine<TestSource> fxEngine = BrigadierIncrementalMacroEngine.create(
                fx.dispatcher, TestPackratArgumentBindings.createFixtureRegistry(fx), fx.unpacker);
        BrigadierIncrementalMacroEngine<TestSource> customEngine = BrigadierIncrementalMacroEngine.create(
                disp, ArgumentGrammarRegistry.createDefault(), fx.unpacker);

        // 1. Variable supplies space delimiter between two literals: `execute$(sp)run say hi` with sp=" "
        assertNull(buildSpinePlan(fxEngine, "execute$(sp)run say hi", Map.of("sp", " "), source),
                "Space supplied by $(sp) between adjacent literals MUST fail closed in SpineIrBuilder");

        // 2. Variable supplies space delimiter after quotable arg: `cmd $(a)$(sp)bar` with a="\"hello\"", sp=" "
        assertNull(buildSpinePlan(customEngine, "cmd $(a)$(sp)bar", Map.of("a", "\"hello\"", "sp", " "), source),
                "Space supplied by $(sp) between adjacent arg and literal MUST fail closed in SpineIrBuilder");

        // 3. Empty variable sitting right AFTER static space before FrozenConst: `execute $(e)run say hi`
        ExtractedSpine<TestSource> afterSpaceEx = TestPackratArgumentBindings.extractSampleSpine(
                fxEngine, "execute $(e)run say hi", Map.of("e", ""), source, 0);
        assertNotNull(afterSpaceEx);
        CompiledGuardArtifact<TestSource> afterSpaceGuard = FusedMacroTestCompiler.compileGuard(
                LineSpec.identity(afterSpaceEx.template(), afterSpaceEx.guardPlan()),
                fx.unpacker, fxEngine.maxRedirectDepth());
        IncrementalParseState<CommandTrackedInput<TestSource>> st = IncrementalParseState.createReusable();
        Object[] emptyHoles = new Object[afterSpaceEx.guardPlan().holes().size()];
        assertTrue(afterSpaceGuard.guard().validateAndExtract(source, null, new Object[]{""}, emptyHoles, st),
                "Empty $(e) must pass guard");
        assertFalse(afterSpaceGuard.guard().validateAndExtract(
                        source, null, new Object[]{"if score @s fail matches 1 "}, emptyHoles, st),
                "Injecting subcommand via $(e) between 'execute ' and 'run' MUST deopt!");

        // 4. Empty variable sitting right BEFORE static space: `execute$(e) run say hi`
        ExtractedSpine<TestSource> beforeSpaceEx = TestPackratArgumentBindings.extractSampleSpine(
                fxEngine, "execute$(e) run say hi", Map.of("e", ""), source, 0);
        assertNotNull(beforeSpaceEx);
        CompiledGuardArtifact<TestSource> beforeSpaceGuard = FusedMacroTestCompiler.compileGuard(
                LineSpec.identity(beforeSpaceEx.template(), beforeSpaceEx.guardPlan()),
                fx.unpacker, fxEngine.maxRedirectDepth());
        assertTrue(beforeSpaceGuard.guard().validateAndExtract(source, null, new Object[]{""}, emptyHoles, st));
        assertFalse(beforeSpaceGuard.guard().validateAndExtract(
                        source, null, new Object[]{" if score @s fail matches 1"}, emptyHoles, st),
                "Injecting subcommand via $(e) before ' run' MUST deopt!");

        // 5. Normal static space delimiter after exact var (`cmd $(a) bar`) still works and rejects non-delimited injections
        ExtractedSpine<TestSource> safeArgEx = TestPackratArgumentBindings.extractSampleSpine(
                customEngine, "cmd $(a) bar", Map.of("a", "\"hello\""), source, 0);
        assertNotNull(safeArgEx);
        CompiledGuardArtifact<TestSource> safeArgGuard = FusedMacroTestCompiler.compileGuard(
                LineSpec.identity(safeArgEx.template(), safeArgEx.guardPlan()),
                fx.unpacker, customEngine.maxRedirectDepth());
        Object[] aHoles = new Object[safeArgEx.guardPlan().holes().size()];
        // Mode-1 QUOTABLE_STRING fast path accepts clean unquoted words directly and cleanly deopts quoted/spaced inputs
        assertTrue(safeArgGuard.guard().validateAndExtract(source, null, new Object[]{"world"}, aHoles, st));
        assertEquals("world", aHoles[0]);
        assertFalse(safeArgGuard.guard().validateAndExtract(source, null, new Object[]{"\"world\""}, aHoles, st));
        assertFalse(safeArgGuard.guard().validateAndExtract(source, null, new Object[]{"hello extra"}, aHoles, st));

        // 6. Warming `say $(msg)` with non-empty msg and checking empty delimiter doesn't leak onto nextNode's arg
        ExtractedSpine<TestSource> sayEx = TestPackratArgumentBindings.extractSampleSpine(
                customEngine, "say $(msg)", Map.of("msg", "hi"), source, 0);
        assertNotNull(sayEx);
        CompiledGuardArtifact<TestSource> sayGuard = FusedMacroTestCompiler.compileGuard(
                LineSpec.identity(sayEx.template(), sayEx.guardPlan()),
                fx.unpacker, customEngine.maxRedirectDepth());
        Object[] msgHoles = new Object[1];
        assertTrue(sayGuard.guard().validateAndExtract(source, null, new Object[]{"hello world"}, msgHoles, st));
        assertEquals("hello world", msgHoles[0]);
    }

    // =========================================================================
    // A-P0-3: Empty Quoted NBT Path Key "" Rejected (While SNBT "" Stays Valid)
    // =========================================================================

    @Test
    void a_p0_3_emptyQuotedNbtPathKeysRejectedWhileSnbtEmptyStringsStayValid() {
        Grammar<TrackedInput, NbtPathPackratGrammar.ParsedNbtPath> pathG = StandaloneSnbtHostOps.createNbtPathGrammar();
        Grammar<TrackedInput, NbtValue> snbtG = StandaloneSnbtHostOps.createValueGrammar();

        // NBT path object node keys MUST reject empty quoted strings
        for (String badPath : List.of("\"\"", "''", "a.\"\"", "a.''", "a.\"\".b", "\"\".a")) {
            assertNull(parseOnce(pathG, badPath), "Empty quoted NBT path key MUST be rejected: " + badPath);
        }

        // Mode-1 helper MUST reject empty combined quoted key while allowing non-empty prefix/suffix
        assertNull(FusedMacroRuntimeHelper.extractQuotedNbtKeySpanUnboxed("", "", "", fx.unpacker));
        assertEquals("k", FusedMacroRuntimeHelper.extractQuotedNbtKeySpanUnboxed("k", "", "", fx.unpacker));
        assertEquals("pre_", FusedMacroRuntimeHelper.extractQuotedNbtKeySpanUnboxed("", "pre_", "", fx.unpacker));
        assertEquals("_suf", FusedMacroRuntimeHelper.extractQuotedNbtKeySpanUnboxed("", "", "_suf", fx.unpacker));

        // SNBT empty string values inside compound filters MUST STILL be accepted!
        assertEquals(new NbtValue.NbtString(""), parseOnce(snbtG, "\"\""));
        NbtValue snbtCmp = parseOnce(snbtG, "{k:\"\"}");
        assertInstanceOf(NbtValue.NbtCompound.class, snbtCmp);
        assertEquals(new NbtValue.NbtString(""), ((NbtValue.NbtCompound) snbtCmp).get("k"));

        var filterPath = parseOnce(pathG, "a{k:\"\"}");
        assertNotNull(filterPath, "Compound filter value {k:\"\"} inside NBT path MUST remain valid");
        var rootFilterPath = parseOnce(pathG, "{k:\"\"}");
        assertNotNull(rootFilterPath, "Root filter value {k:\"\"} inside NBT path MUST remain valid");
        var elemFilterPath = parseOnce(pathG, "a[{k:\"\"}]");
        assertNotNull(elemFilterPath, "Element filter value [{k:\"\"}] inside NBT path MUST remain valid");
    }

    // =========================================================================
    // A-P0-4: Mode-1 Numeric & Coord Unboxing Vanilla DecimalFormat Parity
    // =========================================================================

    @Test
    void a_p0_4_mode1NumericAndCoordUnboxingMatchesVanillaDecimalFormat() {
        // 1. extractNbtNumberHole: -0.0 -> NbtInt(0), large whole doubles -> null (deopt),
        //    near-integers -> rounded NbtInt, Float(0.1f) -> 15-digit DecimalFormat rounded NbtDouble
        assertEquals(new NbtValue.NbtInt(0), FusedMacroRuntimeHelper.extractNbtNumberHole(-0.0d, fx.unpacker));
        assertEquals(new NbtValue.NbtInt(0), FusedMacroRuntimeHelper.extractNbtNumberHole(-0.0f, fx.unpacker));
        assertEquals(new NbtValue.NbtInt(0), FusedMacroRuntimeHelper.extractNbtNumberHole(new TestNumTag(-0.0d), fx.unpacker));

        assertNull(FusedMacroRuntimeHelper.extractNbtNumberHole(2147483648.0d, fx.unpacker),
                "Out-of-int-range whole double MUST deopt");
        assertNull(FusedMacroRuntimeHelper.extractNbtNumberHole(-2147483649.0d, fx.unpacker),
                "Negative out-of-int-range whole double MUST deopt");
        assertNull(FusedMacroRuntimeHelper.extractNbtNumberHole(1e20d, fx.unpacker),
                "Large whole double 1e20 MUST deopt");

        assertEquals(new NbtValue.NbtInt(0), FusedMacroRuntimeHelper.extractNbtNumberHole(1e-16d, fx.unpacker));
        assertEquals(new NbtValue.NbtInt(0), FusedMacroRuntimeHelper.extractNbtNumberHole(-1e-16d, fx.unpacker));
        assertEquals(new NbtValue.NbtInt(1), FusedMacroRuntimeHelper.extractNbtNumberHole(0.9999999999999999d, fx.unpacker));

        NbtValue roundedFloat = FusedMacroRuntimeHelper.extractNbtNumberHole(Float.valueOf(0.1f), fx.unpacker);
        assertEquals(new NbtValue.NbtDouble(Double.parseDouble("0.100000001490116")), roundedFloat);

        // Exact short binary fractions keep exact fast-path value
        assertEquals(new NbtValue.NbtDouble(0.5), FusedMacroRuntimeHelper.extractNbtNumberHole(0.5d, fx.unpacker));
        assertEquals(new NbtValue.NbtDouble(-3.125), FusedMacroRuntimeHelper.extractNbtNumberHole(-3.125d, fx.unpacker));

        // 2. extractCoordAxisHoleUnboxed: -0.0, 1e-16, 0.9999999999999999 -> dotless in Vanilla -> +0.5 centerCorrect & valid intCoords!
        assertEquals(0.5, FusedMacroRuntimeHelper.extractCoordAxisHoleUnboxed(
                -0.0d, '\0', false, false, true, false, fx.unpacker), 1e-12);
        assertEquals(0.0, FusedMacroRuntimeHelper.extractCoordAxisHoleUnboxed(
                -0.0d, '\0', false, false, false, true, fx.unpacker), 1e-12);
        assertEquals(0.5, FusedMacroRuntimeHelper.extractCoordAxisHoleUnboxed(
                1e-16d, '\0', false, false, true, false, fx.unpacker), 1e-12);
        assertEquals(0.0, FusedMacroRuntimeHelper.extractCoordAxisHoleUnboxed(
                1e-16d, '\0', false, false, false, true, fx.unpacker), 1e-12);
        assertEquals(1.5, FusedMacroRuntimeHelper.extractCoordAxisHoleUnboxed(
                0.9999999999999999d, '\0', false, false, true, false, fx.unpacker), 1e-12);
        assertEquals(1.0, FusedMacroRuntimeHelper.extractCoordAxisHoleUnboxed(
                0.9999999999999999d, '\0', false, false, false, true, fx.unpacker), 1e-12);
        assertTrue(Double.isNaN(FusedMacroRuntimeHelper.extractCoordAxisHoleUnboxed(
                2147483648.0d, '\0', false, false, false, true, fx.unpacker)));
        assertEquals(Double.parseDouble("0.100000001490116"), FusedMacroRuntimeHelper.extractCoordAxisHoleUnboxed(
                Float.valueOf(0.1f), '\0', false, false, true, false, fx.unpacker), 1e-15);

        // 3. extractDoubleHoleUnboxed & extractFloatHoleUnboxed: 15-digit DecimalFormat rounding & overflow deopt
        assertEquals(0.0, FusedMacroRuntimeHelper.extractDoubleHoleUnboxed(1e-16d, -10.0, 10.0, fx.unpacker), 0.0);
        assertEquals(1.0, FusedMacroRuntimeHelper.extractDoubleHoleUnboxed(0.9999999999999999d, -10.0, 10.0, fx.unpacker), 0.0);
        assertEquals(Double.parseDouble("0.100000001490116"),
                FusedMacroRuntimeHelper.extractDoubleHoleUnboxed(Float.valueOf(0.1f), -10.0, 10.0, fx.unpacker), 1e-15);
        assertEquals(0.0f, FusedMacroRuntimeHelper.extractFloatHoleUnboxed(Float.valueOf(1e-20f), -10.0f, 10.0f, fx.unpacker), 0.0f);
        assertTrue(Float.isNaN(FusedMacroRuntimeHelper.extractFloatHoleUnboxed(Double.valueOf(1e300), -Float.MAX_VALUE, Float.MAX_VALUE, fx.unpacker)));

        // 4. extractIntHoleUnboxed: -0.0 and 1e-16 / 0.9999999999999999
        assertEquals(0, (int) FusedMacroRuntimeHelper.extractIntHoleUnboxed(-0.0d, Integer.MIN_VALUE, Integer.MAX_VALUE, fx.unpacker));
        assertEquals(0, (int) FusedMacroRuntimeHelper.extractIntHoleUnboxed(1e-16d, Integer.MIN_VALUE, Integer.MAX_VALUE, fx.unpacker));
        assertEquals(1, (int) FusedMacroRuntimeHelper.extractIntHoleUnboxed(0.9999999999999999d, Integer.MIN_VALUE, Integer.MAX_VALUE, fx.unpacker));
        assertEquals(-1L, FusedMacroRuntimeHelper.extractIntHoleUnboxed(2147483648.0d, Integer.MIN_VALUE, Integer.MAX_VALUE, fx.unpacker));
    }

    // =========================================================================
    // P1-A1: Relative & Local Decimal Coords Allowed for BlockPos / ColumnPos
    // =========================================================================

    @Test
    void p1_a1_relativeAndLocalDecimalCoordsAllowedForIntCoordArguments() {
        Grammar<TrackedInput, CoordsPackratGrammar.ParsedVec3> vec3 = CoordsPackratGrammar.createVec3Grammar();
        Grammar<TrackedInput, CoordsPackratGrammar.ParsedVec2> vec2 = CoordsPackratGrammar.createVec2Grammar();

        // Vec3: relative (~0.5) and local (^0.5) allow decimals; absolute (0.5) rejects decimals
        CoordsPackratGrammar.ParsedVec3 rel3 = parseOnce(vec3, "~0.5 ~1 ~-5.25");
        assertNotNull(rel3);
        assertTrue(rel3.isValidIntCoords());
        assertTrue(rel3.tryToCoordExpr(false, true).isPresent());

        CoordsPackratGrammar.ParsedVec3 loc3 = parseOnce(vec3, "^0.5 ^1 ^-5");
        assertNotNull(loc3);
        assertTrue(loc3.isValidIntCoords());

        CoordsPackratGrammar.ParsedVec3 abs3 = parseOnce(vec3, "0.5 1 -5");
        assertNotNull(abs3);
        assertFalse(abs3.isValidIntCoords());

        CoordsPackratGrammar.ParsedVec3 mixed3 = parseOnce(vec3, "~0.5 64 ~-2.5");
        assertNotNull(mixed3);
        assertTrue(mixed3.isValidIntCoords());

        // Vec2 (ColumnPosArgument): relative decimal allowed, absolute decimal rejected
        CoordsPackratGrammar.ParsedVec2 rel2 = parseOnce(vec2, "~0.5 ~-2.25");
        assertNotNull(rel2);
        assertTrue(rel2.isValidIntCoords());

        CoordsPackratGrammar.ParsedVec2 abs2 = parseOnce(vec2, "1.5 ~-2.25");
        assertNotNull(abs2);
        assertFalse(abs2.isValidIntCoords());

        // SpineStageExtractor + FusedMacroGuardCompiler for mixed relative/absolute BlockPosArgument
        TestCoordsArg intCoordsArg = new TestCoordsArg();
        CommandDispatcher<TestSource> disp = new CommandDispatcher<>();
        disp.register(LiteralArgumentBuilder.<TestSource>literal("setblock_int")
                .then(RequiredArgumentBuilder.<TestSource, TestBrigadierFixture.TestCoords>argument("pos", intCoordsArg)
                        .executes(c -> 1)));
        McArgUnpacker intUnpacker = new DelegatingUnpacker(fx.unpacker) {
            @Override
            public boolean isIntCoordsArgumentType(ArgumentType<?> type) {
                return type == intCoordsArg;
            }
        };
        BrigadierIncrementalMacroEngine<TestSource> engine = BrigadierIncrementalMacroEngine.create(
                disp, TestPackratArgumentBindings.createFixtureRegistry(fx), intUnpacker);

        ExtractedSpine<TestSource> ex = TestPackratArgumentBindings.extractSampleSpine(
                engine, "setblock_int ~$(x) $(y) ~$(z)", Map.of("x", "0.5", "y", "64", "z", "-2.5"), source, 0);
        assertNotNull(ex);
        List<SpineHoleSpec> holes = ex.guardPlan().holes();
        assertEquals(3, holes.size());
        assertFalse(holes.get(0).intCoords(), "Relative X axis must NOT enforce intCoords");
        assertTrue(holes.get(1).intCoords(), "Absolute Y axis MUST enforce intCoords");
        assertFalse(holes.get(2).intCoords(), "Relative Z axis must NOT enforce intCoords");

        CompiledGuardArtifact<TestSource> guard = FusedMacroTestCompiler.compileGuard(
                LineSpec.identity(ex.template(), ex.guardPlan()), intUnpacker, engine.maxRedirectDepth());
        Object[] out = new Object[3];
        IncrementalParseState<CommandTrackedInput<TestSource>> st = IncrementalParseState.createReusable();
        assertTrue(guard.guard().validateAndExtract(source, null, new Object[]{"1.5", "64", "-3.25"}, out, st));
        assertArrayEquals(new Object[]{1.5, 64.0, -3.25}, out);
        assertFalse(guard.guard().validateAndExtract(source, null, new Object[]{"1.5", "64.5", "-3.25"}, out, st),
                "Decimal on absolute Y axis of BlockPosArgument MUST still be rejected");
    }

    // =========================================================================
    // P1-A2: ScalarPackratGrammars.resourceId Support :path and ns:
    // =========================================================================

    @Test
    void p1_a2_resourceIdGrammarSupportsEmptyNamespaceAndEmptyPath() {
        Grammar<TrackedInput, ScalarPackratGrammars.ParsedResourceId> noTag =
                ScalarPackratGrammars.createResourceIdGrammar(false);
        Grammar<TrackedInput, ScalarPackratGrammars.ParsedResourceId> withTag =
                ScalarPackratGrammars.createResourceIdGrammar(true);

        var leadColon = parseOnce(noTag, ":the_nether");
        assertNotNull(leadColon);
        assertEquals("minecraft", leadColon.namespace());
        assertEquals("the_nether", leadColon.path());
        assertEquals(ResourceId.of("minecraft", "the_nether"), leadColon.id());
        assertFalse(leadColon.isTag());
        assertEquals("minecraft:the_nether", leadColon.formatted());

        var leadColonTag = parseOnce(withTag, "#:tick");
        assertNotNull(leadColonTag);
        assertEquals("minecraft", leadColonTag.namespace());
        assertEquals("tick", leadColonTag.path());
        assertTrue(leadColonTag.isTag());
        assertEquals("#minecraft:tick", leadColonTag.formatted());

        var trailColon = parseOnce(noTag, "ns:");
        assertNotNull(trailColon);
        assertEquals("ns", trailColon.namespace());
        assertEquals("", trailColon.path());
        assertEquals("ns:", trailColon.formatted());

        var trailColonTag = parseOnce(withTag, "#ns:");
        assertNotNull(trailColonTag);
        assertEquals("ns", trailColonTag.namespace());
        assertEquals("", trailColonTag.path());
        assertTrue(trailColonTag.isTag());
        assertEquals("#ns:", trailColonTag.formatted());

        var bareColon = parseOnce(noTag, ":");
        assertNotNull(bareColon);
        assertEquals("minecraft", bareColon.namespace());
        assertEquals("", bareColon.path());
        assertEquals("minecraft:", bareColon.formatted());

        var bareColonTag = parseOnce(withTag, "#:");
        assertNotNull(bareColonTag);
        assertEquals("minecraft", bareColonTag.namespace());
        assertEquals("", bareColonTag.path());
        assertTrue(bareColonTag.isTag());

        for (String bad : List.of("", "#", "a:b:c", "a::", ":a:b", "ns:Bad", "Bad:path", "a/b:c")) {
            assertNull(parseOnce(withTag, bad), "Invalid resource id MUST be rejected: '" + bad + "'");
        }
    }

    // =========================================================================
    // P1-A3: Mutable Cached Arg Defensively Cloned & Live Tag Validation
    // =========================================================================

    @Test
    void p1_a3_mutableCachedArgsAreDefensivelyClonedAndLiveTagsValidated() {
        // 1. extractNbtValueHole: NbtCompound deep copy + empty key rejection + depth > 512 rejection
        NbtValue.NbtCompound inputCmp = new NbtValue.NbtCompound();
        inputCmp.put("x", new NbtValue.NbtInt(1));
        Object extracted = FusedMacroRuntimeHelper.extractNbtValueHole(
                inputCmp, true, null, null, null, source, null, 16, null, fx.unpacker, null, 0);
        assertInstanceOf(NbtValue.NbtCompound.class, extracted);
        assertNotSame(inputCmp, extracted, "extractNbtValueHole MUST return a deep copy, not alias input");
        ((NbtValue.NbtCompound) extracted).put("mutated", new NbtValue.NbtInt(99));
        assertNull(inputCmp.get("mutated"), "Mutating returned NbtCompound must not mutate input");

        NbtValue.NbtCompound emptyKeyCmp = new NbtValue.NbtCompound();
        emptyKeyCmp.put("", new NbtValue.NbtInt(1));
        assertNull(FusedMacroRuntimeHelper.extractNbtValueHole(
                emptyKeyCmp, true, null, null, null, source, null, 16, null, fx.unpacker, null, 0),
                "NbtCompound with empty key MUST deopt");

        NbtValue.NbtCompound deep = new NbtValue.NbtCompound();
        NbtValue.NbtCompound cur = deep;
        for (int i = 0; i < 515; i++) {
            NbtValue.NbtCompound next = new NbtValue.NbtCompound();
            cur.put("k", next);
            cur = next;
        }
        assertNull(FusedMacroRuntimeHelper.extractNbtValueHole(
                deep, true, null, null, null, source, null, 16, null, fx.unpacker, null, 0),
                "NbtCompound deeper than 512 MUST deopt");

        // 2. Live Tag validation via McArgUnpacker.isValidMacroNbtTag
        AtomicBoolean tagValid = new AtomicBoolean(false);
        McArgUnpacker validatingUnpacker = new DelegatingUnpacker(fx.unpacker) {
            @Override
            public boolean isValidMacroNbtTag(Object tag) {
                return tagValid.get();
            }

            @Override
            public Object safeCachedArgValue(Object parsed) {
                if (parsed instanceof TestCompoundTag ct) {
                    return ct.copy();
                }
                return super.safeCachedArgValue(parsed);
            }
        };
        TestCompoundTag liveTag = new TestCompoundTag(Map.of("hp", 20));
        assertNull(FusedMacroRuntimeHelper.extractNbtValueHole(
                liveTag, true, null, null, null, source, null, 16, null, validatingUnpacker, null, 0),
                "Invalid live tag (isValidMacroNbtTag == false) MUST deopt");
        tagValid.set(true);
        Object copiedLive = FusedMacroRuntimeHelper.extractNbtValueHole(
                liveTag, true, null, null, null, source, null, 16, null, validatingUnpacker, null, 0);
        assertInstanceOf(TestCompoundTag.class, copiedLive);
        assertNotSame(liveTag, copiedLive);

        // 3. ParsedChainResult.materialize defensively clones NbtCompound & EnumSet
        NbtValue.NbtCompound cachedCmp = new NbtValue.NbtCompound();
        cachedCmp.put("a", new NbtValue.NbtInt(7));
        EnumSet<SampleAxis> cachedAxes = EnumSet.of(SampleAxis.X);
        RelativeStage<TestSource> stage = new RelativeStage<>(
                fx.dispatcher.getRoot(),
                List.of(new RelativeParsedNode<>(fx.dispatcher.getRoot(), 0, 3)),
                List.of(
                        new RelativeParsedArg<>("nbt", 0, 3, cachedCmp),
                        new RelativeParsedArg<>("axes", 0, 3, cachedAxes)
                ),
                3,
                c -> 1,
                null,
                false
        );
        ParsedChainResult<TestSource> chainResult = ParsedChainResult.leaf(stage);
        ContextChain<TestSource> m1 = chainResult.materialize(source, "cmd", validatingUnpacker);
        NbtValue.NbtCompound n1 = m1.getTopContext().getArgument("nbt", NbtValue.NbtCompound.class);
        @SuppressWarnings("unchecked")
        EnumSet<SampleAxis> e1 = m1.getTopContext().getArgument("axes", EnumSet.class);
        assertNotSame(cachedCmp, n1);
        assertNotSame(cachedAxes, e1);
        n1.put("poison", new NbtValue.NbtInt(1));
        e1.add(SampleAxis.Z);

        ContextChain<TestSource> m2 = chainResult.materialize(source, "cmd", validatingUnpacker);
        NbtValue.NbtCompound n2 = m2.getTopContext().getArgument("nbt", NbtValue.NbtCompound.class);
        @SuppressWarnings("unchecked")
        EnumSet<SampleAxis> e2 = m2.getTopContext().getArgument("axes", EnumSet.class);
        assertNull(n2.get("poison"), "Cached NbtCompound must remain pristine across materialize calls");
        assertEquals(EnumSet.of(SampleAxis.X), e2, "Cached EnumSet must remain pristine across materialize calls");

        // 4. ParameterizedChainBlueprint static mutable arg, LocalHoleCache, and TextReparseAssembler cache isolation
        CommandDispatcher<TestSource> modDisp = new CommandDispatcher<>();
        ArgumentType<TestCompoundTag> modTagArg = reader -> {
            int s = reader.getCursor();
            while (reader.canRead() && reader.peek() != ' ') reader.skip();
            return new TestCompoundTag(Map.of("k", reader.getString().substring(s, reader.getCursor())));
        };
        ArgumentType<TestCompoundTag> reparseTagArg = reader -> {
            int s = reader.getCursor();
            while (reader.canRead() && reader.peek() != ' ') reader.skip();
            return new TestCompoundTag(Map.of("r", reader.getString().substring(s, reader.getCursor())));
        };
        McArgUnpacker bpUnpacker = new DelegatingUnpacker(validatingUnpacker) {
            @Override
            public ArgSpanKind classifyArgumentType(ArgumentType<?> type) {
                if (type == reparseTagArg) {
                    return ArgSpanKind.ENTITY_SELECTOR; // binds via TextReparseHoleSlot -> TextReparseAssembler!
                }
                return super.classifyArgumentType(type);
            }
        };
        modDisp.register(LiteralArgumentBuilder.<TestSource>literal("modcmd")
                .then(RequiredArgumentBuilder.<TestSource, TestCompoundTag>argument("static_tag", modTagArg)
                        .then(RequiredArgumentBuilder.<TestSource, TestCompoundTag>argument("dyn_tag", modTagArg)
                                .then(RequiredArgumentBuilder.<TestSource, TestCompoundTag>argument("reparse_tag", reparseTagArg)
                                        .executes(c -> 1)))));
        BrigadierIncrementalMacroEngine<TestSource> modEngine = BrigadierIncrementalMacroEngine.create(
                modDisp, ArgumentGrammarRegistry.createDefault(), bpUnpacker);
        ExtractedSpine<TestSource> modSpine = TestPackratArgumentBindings.extractSampleSpine(
                modEngine, "modcmd fixed $(v) $(r)", Map.of("v", "alpha", "r", "beta"), source, 0);
        assertNotNull(modSpine);
        ParameterizedChainBlueprint<TestSource> bp = ParameterizedChainBlueprint.tryCreate(modSpine.stages());
        assertNotNull(bp);

        CompiledGuardArtifact<TestSource> modGuard = FusedMacroTestCompiler.compileGuard(
                LineSpec.identity(modSpine.template(), modSpine.guardPlan()), bpUnpacker, modEngine.maxRedirectDepth());
        IncrementalParseState<CommandTrackedInput<TestSource>> st = IncrementalParseState.createReusable();
        Object[] holes1 = new Object[modSpine.guardPlan().holes().size()];
        assertTrue(modGuard.guard().validateAndExtract(source, null, new Object[]{"alpha", "beta"}, holes1, st));

        CommandContext<TestSource> ctx1 = bp.instantiateLeafContext(source, holes1, bpUnpacker);
        assertNotNull(ctx1);
        TestCompoundTag st1 = ctx1.getArgument("static_tag", TestCompoundTag.class);
        TestCompoundTag dy1 = ctx1.getArgument("dyn_tag", TestCompoundTag.class);
        TestCompoundTag rp1 = ctx1.getArgument("reparse_tag", TestCompoundTag.class);
        st1.entries.put("corrupted", true);
        dy1.entries.put("corrupted", true);
        rp1.entries.put("corrupted", true);

        Object[] holes2 = new Object[modSpine.guardPlan().holes().size()];
        assertTrue(modGuard.guard().validateAndExtract(source, null, new Object[]{"alpha", "beta"}, holes2, st));
        CommandContext<TestSource> ctx2 = bp.instantiateLeafContext(source, holes2, bpUnpacker);
        assertNotNull(ctx2);
        TestCompoundTag st2 = ctx2.getArgument("static_tag", TestCompoundTag.class);
        TestCompoundTag dy2 = ctx2.getArgument("dyn_tag", TestCompoundTag.class);
        TestCompoundTag rp2 = ctx2.getArgument("reparse_tag", TestCompoundTag.class);
        assertFalse(st2.entries.containsKey("corrupted"), "Static mutable arg in StageBlueprint MUST be cloned");
        assertFalse(dy2.entries.containsKey("corrupted"), "Cached LocalHoleCache mutable arg MUST be cloned");
        assertFalse(rp2.entries.containsKey("corrupted"), "Cached TextReparseAssembler mutable arg MUST be cloned");
    }

    // =========================================================================
    // P1-A4: NbtPath Trailing Dot / Non-Space Whitespace & IsolatedSpan Boundary
    // =========================================================================

    @Test
    void p1_a4_nbtPathTrailingDotNonSpaceWhitespaceAndIsolatedSpanBoundaryChecks() {
        Grammar<TrackedInput, NbtPathPackratGrammar.ParsedNbtPath> pathG = StandaloneSnbtHostOps.createNbtPathGrammar();

        // Trailing dot at EOF
        var trailing = parseOnce(pathG, "a.");
        assertNotNull(trailing);
        assertEquals(List.of(new NbtPathPackratGrammar.PathSegment.FieldKey("a", false)), trailing.segments());

        var trailingIdx = parseOnce(pathG, "a[0].");
        assertNotNull(trailingIdx);
        assertEquals(2, trailingIdx.segments().size());

        // Double trailing dot still rejected
        assertNull(parseOnce(pathG, "a.."));

        // Non-space whitespace allowed inside unquoted keys (only ' ' terminates in Vanilla)
        var tabKey = parseOnce(pathG, "foo\tbar");
        assertNotNull(tabKey);
        assertEquals(List.of(new NbtPathPackratGrammar.PathSegment.FieldKey("foo\tbar", false)), tabKey.segments());

        // Trailing dot stops cleanly before ' ' delimiter in command context (non-EOF pathRule)
        var cmdDict = new com.mcfjit.frontend.packrat.core.Dictionary<TrackedInput>();
        var cmdRules = StandaloneSnbtHostOps.installNbtPath(cmdDict);
        var cmdPathG = new Grammar<>(cmdDict, cmdRules.pathRule());
        var cmdTrailState = new IncrementalParseState<TrackedInput>(new TrackingStringReader("a. next"), false);
        var cmdTrailRes = cmdPathG.parse(cmdTrailState);
        assertNotNull(cmdTrailRes);
        assertEquals(2, cmdTrailState.input().cursor());
        assertEquals(' ', cmdTrailState.input().peek());

        // IsolatedSpanTrackedInput boundary checks (strict getString + setCursor past virtualLen)
        IsolatedSpanTrackedInput<TestSource> nonEof = new IsolatedSpanTrackedInput<>("abc", " ", false, source, null, 16);
        assertFalse(nonEof.suffixEndsAtEof());
        ScopedBrigadierReader strictReader = new ScopedBrigadierReader(nonEof, true);
        assertFalse(nonEof.crossedBoundary());
        assertEquals("abc ", strictReader.getString());
        assertTrue(nonEof.crossedBoundary(), "strict ScopedBrigadierReader.getString() on non-EOF span MUST mark crossedBoundary");

        IsolatedSpanTrackedInput<TestSource> eofSpan = new IsolatedSpanTrackedInput<>("abc", "", true, source, null, 16);
        ScopedBrigadierReader strictEofReader = new ScopedBrigadierReader(eofSpan, true);
        assertEquals("abc", strictEofReader.getString());
        assertFalse(eofSpan.crossedBoundary(), "EOF span getString() does not cross boundary");

        IsolatedSpanTrackedInput<TestSource> seekSpan = new IsolatedSpanTrackedInput<>("abc", " ", false, source, null, 16);
        seekSpan.setCursor(5); // past virtualLen (4)
        assertTrue(seekSpan.crossedBoundary(), "setCursor past virtualLen on non-EOF span MUST mark crossedBoundary");
    }

    // =========================================================================
    // P1-B5: Predicate Frontend Parity
    // =========================================================================

    @Test
    void p1_b5_predicateFrontendParityLocationCanSeeSkyScoreboardRoundingAndCycles() {
        // (a) entity_properties.predicate.location uses caller CTX_DIM (no ENTITY_LEVEL)
        var entLoc = JsonPredicateLowerer.DEFAULT.lower(JsonParser.parseString("""
                {
                  "condition": "minecraft:entity_properties",
                  "entity": "this",
                  "predicate": {
                    "location": {
                      "dimension": "minecraft:overworld",
                      "block": {"blocks": "minecraft:stone"},
                      "can_see_sky": true
                    }
                  }
                }
                """));
        assertTrue(entLoc.fullyNative());
        assertFalse(exprContainsOp(entLoc.expr(), OpRegistry.ENTITY_LEVEL));
        assertTrue(exprContainsOp(entLoc.expr(), OpRegistry.BLOCK_MATCHES));
        assertTrue(exprContainsOp(entLoc.expr(), OpRegistry.PRED_CAN_SEE_SKY));

        // (b) location_check.can_see_sky has NO POS_LOADED_IN_BOUNDS / LEVEL_CHUNK_LOADED guard
        var skyCheck = JsonPredicateLowerer.DEFAULT.lower(JsonParser.parseString(
                "{\"condition\":\"minecraft:location_check\",\"predicate\":{\"can_see_sky\":false}}"));
        assertTrue(skyCheck.fullyNative());
        assertTrue(exprContainsOp(skyCheck.expr(), OpRegistry.PRED_CAN_SEE_SKY));
        assertFalse(exprContainsOp(skyCheck.expr(), OpRegistry.POS_LOADED_IN_BOUNDS));

        // (c) ScoreboardValue with scale == 1.0 (or omitted) MUST still emit PRED_ROUND_SCALED for float rounding parity!
        var scoreDefaultScale = JsonPredicateLowerer.DEFAULT.lower(JsonParser.parseString("""
                {
                  "condition": "minecraft:value_check",
                  "value": {
                    "type": "minecraft:score",
                    "target": "this",
                    "score": "big_obj"
                  },
                  "range": 16777217
                }
                """));
        assertTrue(scoreDefaultScale.fullyNative());
        assertTrue(exprContainsOp(scoreDefaultScale.expr(), OpRegistry.PRED_ROUND_SCALED),
                "ScoreboardValue with default scale=1.0f MUST emit PRED_ROUND_SCALED: " + scoreDefaultScale.expr());

        var scoreExplicitOne = JsonPredicateLowerer.DEFAULT.lower(JsonParser.parseString("""
                {
                  "condition": "minecraft:value_check",
                  "value": {
                    "type": "minecraft:score",
                    "target": "this",
                    "score": "big_obj",
                    "scale": 1.0
                  },
                  "range": {"min": 0, "max": 100}
                }
                """));
        assertTrue(scoreExplicitOne.fullyNative());
        assertTrue(exprContainsOp(scoreExplicitOne.expr(), OpRegistry.PRED_ROUND_SCALED),
                "ScoreboardValue with explicit scale=1.0f MUST emit PRED_ROUND_SCALED");

        // (d) Cyclic named minecraft:reference folds back-edge directly to Expr.FALSE (exact pushVisitedElement semantics)
        Map<ResourceId, ResolvedPredicate> cyclicMap = Map.of(
                ResourceId.of("ns", "self"),
                ResolvedPredicate.of(JsonParser.parseString("{\"condition\":\"minecraft:reference\",\"name\":\"ns:self\"}")),
                ResourceId.of("ns", "inv_self"),
                ResolvedPredicate.of(JsonParser.parseString(
                        "{\"condition\":\"minecraft:inverted\",\"term\":{\"condition\":\"minecraft:reference\",\"name\":\"ns:inv_self\"}}"))
        );
        Options cycOpts = new Options(cyclicMap::get, Map.of(), PredicateSpecs.ContextMode.COMMAND, null);
        var selfRes = JsonPredicateLowerer.DEFAULT.lowerNamed(ResourceId.of("ns", "self"), cycOpts);
        assertTrue(selfRes.fullyNative());
        assertEquals(Expr.FALSE, selfRes.expr());

        var invSelfRes = JsonPredicateLowerer.DEFAULT.lowerNamed(ResourceId.of("ns", "inv_self"), cycOpts);
        assertTrue(invSelfRes.fullyNative());
        assertEquals(Expr.TRUE, invSelfRes.expr(), "inverted(cyclic_ref) MUST fold cleanly to Expr.TRUE");
    }

    // =========================================================================
    // P1-C3: BrigadierToIrLifter `data get` Unscaled vs Explicit Scale 1.0
    // =========================================================================

    @Test
    void p1_c3_dataGetUsesNaNScaleWhenUnscaledAndExplicitScaleWhenSpecified() throws CommandSyntaxException {
        // Storage
        IrOp.Intrinsic stUnscaled = singleIntrinsic("data get storage ns:s a.b");
        assertEquals(OpRegistry.STORAGE_ACCESS, stUnscaled.desc());
        assertTrue(Double.isNaN(((Expr.Const) stUnscaled.args().get(4)).asDouble()),
                "Unscaled `data get storage` MUST pass Double.NaN");

        IrOp.Intrinsic stScaled = singleIntrinsic("data get storage ns:s a.b 1");
        assertEquals(OpRegistry.STORAGE_ACCESS, stScaled.desc());
        assertEquals(1.0, ((Expr.Const) stScaled.args().get(4)).asDouble(), 0.0);

        // Entity (general ENTITY_DATA_GET)
        IrOp.Intrinsic entUnscaled = singleIntrinsic("data get entity @s custom_data");
        assertEquals(OpRegistry.ENTITY_DATA_GET, entUnscaled.desc());
        assertEquals(Boolean.FALSE, ((Expr.Const) entUnscaled.args().get(2)).value());
        assertTrue(Double.isNaN(((Expr.Const) entUnscaled.args().get(3)).asDouble()),
                "Unscaled `data get entity` MUST pass Double.NaN");

        IrOp.Intrinsic entScaled = singleIntrinsic("data get entity @s custom_data 1");
        assertEquals(OpRegistry.ENTITY_DATA_GET, entScaled.desc());
        assertEquals(Boolean.TRUE, ((Expr.Const) entScaled.args().get(2)).value());
        assertEquals(1.0, ((Expr.Const) entScaled.args().get(3)).asDouble(), 0.0);

        // Entity fast field read (ENTITY_FIELD_READ) MUST keep 1.0 (NOT NaN!)
        IrOp.Intrinsic entField = singleIntrinsic("data get entity @s Health");
        assertEquals(OpRegistry.ENTITY_FIELD_READ, entField.desc());
        assertEquals(1.0, ((Expr.Const) entField.args().get(2)).asDouble(), 0.0);

        // Block
        IrOp.Intrinsic blkUnscaled = singleIntrinsic("data get block 0 64 0 Items");
        assertEquals(OpRegistry.BLOCK_DATA_GET, blkUnscaled.desc());
        assertEquals(Boolean.FALSE, ((Expr.Const) blkUnscaled.args().get(4)).value());
        assertTrue(Double.isNaN(((Expr.Const) blkUnscaled.args().get(5)).asDouble()),
                "Unscaled `data get block` MUST pass Double.NaN");

        IrOp.Intrinsic blkScaled = singleIntrinsic("data get block 0 64 0 Items 1");
        assertEquals(OpRegistry.BLOCK_DATA_GET, blkScaled.desc());
        assertEquals(Boolean.TRUE, ((Expr.Const) blkScaled.args().get(4)).value());
        assertEquals(1.0, ((Expr.Const) blkScaled.args().get(5)).asDouble(), 0.0);
    }

    // =========================================================================
    // P2-1: Discovery Budget Retires on Repeated Parse Failures
    // =========================================================================

    @Test
    void p2_1_discoveryBudgetRetiresCleanlyOnRepeatedParseFailures() {
        PackratEngineConfig cfg = new PackratEngineConfig(
                CommandTrackedInput.DEFAULT_MAX_REDIRECT_DEPTH, 2, 2, 16, 4,
                SpineIrBuilder.DEFAULT_MAX_SPINE_NODES, 64);
        BrigadierIncrementalMacroEngine<TestSource> engine = BrigadierIncrementalMacroEngine.create(
                fx.dispatcher.getRoot(), TestPackratArgumentBindings.createFixtureRegistry(fx), fx.unpacker, cfg);

        // 1. Tier4FusedMacroLine
        Tier4FusedMacroLine<TestSource> line = new Tier4FusedMacroLine<>(
                engine,
                StringTemplateParser.parse("scoreboard players set @s obj $(v)"),
                List.of("v"),
                LiftOptions.DEFAULT,
                capturingCompiler()
        );
        assertTrue(line.needsDiscovery(source));
        for (int i = 0; i < 64 && line.needsDiscovery(source); i++) {
            var res = line.evaluateAndLearnFallback(source, new Object[]{"not_an_int"}, Map.of("v", "not_an_int"));
            assertFalse(res.succeeded());
        }
        assertFalse(line.needsDiscovery(source),
                "Tier4FusedMacroLine MUST retire discoveryBudget after repeated parse failures");

        // 2. Tier4FusedMacroFunction
        Tier4FusedMacroFunction<TestSource> fn = new Tier4FusedMacroFunction<>(
                ResourceId.of("test", "failing_fn"),
                engine,
                List.of(new FunctionLine.DynamicLine<>(
                        StringTemplateParser.parse("scoreboard players set @s obj $(v)"),
                        "scoreboard players set @s obj $(v)",
                        1)),
                List.of("v"),
                LiftOptions.DEFAULT,
                capturingCompiler()
        );
        assertTrue(fn.needsDiscovery(source));
        for (int i = 0; i < 64 && fn.needsDiscovery(source); i++) {
            var res = fn.instantiateAndLearnFromRawArgs(source, new Object[]{"not_an_int"});
            assertFalse(res.succeeded());
        }
        assertFalse(fn.needsDiscovery(source),
                "Tier4FusedMacroFunction MUST retire discoveryBudget after repeated parse failures");
    }

    // =========================================================================
    // P2-2: OperandEffectDeriver Raw Slice Forwarding & Polymorphic Fingerprints
    // =========================================================================

    @Test
    void p2_2_operandEffectDeriverPassesRawSliceAndPolymorphicFingerprintsDiffer() throws CommandSyntaxException {
        // (a) OperandEffectDeriver passes raw slice from ParsedCommandNode.getRange()
        List<String> capturedEntitySlices = new ArrayList<>();
        List<String> capturedScoreSlices = new ArrayList<>();
        McArgUnpacker sliceCapturingUnpacker = new DelegatingUnpacker(fx.unpacker) {
            @Override
            public SelectorPlan unpackEntitySelector(Object argValue, String rawSlice) {
                capturedEntitySlices.add(rawSlice);
                return super.unpackEntitySelector(argValue, rawSlice);
            }

            @Override
            public ScoreHolder unpackScoreHolders(Object argValue, String rawSlice) {
                capturedScoreSlices.add(rawSlice);
                return super.unpackScoreHolders(argValue, rawSlice);
            }
        };

        String entCmd = "tag @e[type=armor_stand] add hero";
        ContextChain<TestSource> entChain = fx.parsePlain(entCmd);
        OperandEffectDeriver.deriveForPlain(List.of(entChain.getTopContext()), entCmd, sliceCapturingUnpacker, false);
        assertTrue(capturedEntitySlices.contains("@e[type=armor_stand]"),
                "OperandEffectDeriver MUST pass exact raw slice to unpackEntitySelector, got: " + capturedEntitySlices);

        String scoreCmd = "scoreboard players set #hero obj 5";
        ContextChain<TestSource> scoreChain = fx.parsePlain(scoreCmd);
        OperandEffectDeriver.deriveForPlain(List.of(scoreChain.getTopContext()), scoreCmd, sliceCapturingUnpacker, false);
        assertTrue(capturedScoreSlices.contains("#hero"),
                "OperandEffectDeriver MUST pass exact raw slice to unpackScoreHolders, got: " + capturedScoreSlices);

        // (b) Shape fingerprint distinguishes polymorphic SNBT_LEAF (numeric vs string) and Entity direct-fast vs selector
        BrigadierIncrementalMacroEngine<TestSource> engine = BrigadierIncrementalMacroEngine.create(
                fx.dispatcher, TestPackratArgumentBindings.createFixtureRegistry(fx), fx.unpacker);

        long fpSnbtNum = computeFingerprint(engine, "data modify storage ns:s a set value {k:$(v)}", Map.of("v", "42"));
        long fpSnbtStr = computeFingerprint(engine, "data modify storage ns:s a set value {k:$(v)}", Map.of("v", "\"hello\""));
        assertNotEquals(fpSnbtNum, fpSnbtStr,
                "Polymorphic SNBT_LEAF numeric vs string MUST produce distinct Tier-4 shape fingerprints");

        long fpEntDirect = computeFingerprint(engine, "tag $(e) add foo", Map.of("e", "Steve"));
        long fpEntSelector = computeFingerprint(engine, "tag $(e) add foo", Map.of("e", "@e[tag=boss]"));
        assertNotEquals(fpEntDirect, fpEntSelector,
                "Polymorphic EntityArgument direct-fast vs selector MUST produce distinct Tier-4 shape fingerprints");
    }

    // =========================================================================
    // P2-3: Global Spine Quota Release & >4 Param RawArgsMapView Lookup
    // =========================================================================

    @Test
    void p2_3_globalSpineQuotaReleasedOnUnpublishedCompileAndMultiParamRawArgsWorks() {
        PackratEngineConfig cfg = new PackratEngineConfig(
                CommandTrackedInput.DEFAULT_MAX_REDIRECT_DEPTH, 2, 4, 16, 4,
                SpineIrBuilder.DEFAULT_MAX_SPINE_NODES, 2);
        BrigadierIncrementalMacroEngine<TestSource> engine = BrigadierIncrementalMacroEngine.create(
                fx.dispatcher.getRoot(), TestPackratArgumentBindings.createFixtureRegistry(fx), fx.unpacker, cfg);

        // 1. Null-returning compiler MUST release global spine slot
        Tier4FusedMacroLine<TestSource> nullLine = new Tier4FusedMacroLine<>(
                engine,
                StringTemplateParser.parse("scoreboard players set @s obj $(v)"),
                List.of("v"),
                LiftOptions.DEFAULT,
                FusedMacroTestCompiler.phase2Stub(irFn -> null)
        );
        for (int i = 0; i < 4; i++) {
            nullLine.evaluateAndLearnFallback(source, new Object[]{String.valueOf(i)}, Map.of("v", String.valueOf(i)));
        }
        assertEquals(0, engine.globalCompiledSpineCount(),
                "Null Phase-2 compile MUST release reserved global spine slot");

        // 2. generationValid flipping false mid-compile MUST release global spine slot on discard!
        AtomicBoolean genAlive = new AtomicBoolean(true);
        Tier4FusedMacroLine<TestSource> staleLine = new Tier4FusedMacroLine<>(
                engine,
                StringTemplateParser.parse("scoreboard players set @s obj $(v)"),
                List.of("v"),
                LiftOptions.DEFAULT,
                FusedMacroTestCompiler.phase2Stub(irFn -> {
                    genAlive.set(false); // simulate /reload completing while compile was in flight!
                    return CAPTURE_PHASE2_MH.bindTo(irFn);
                }),
                Runnable::run,
                genAlive::get
        );
        for (int i = 0; i < 4; i++) {
            staleLine.evaluateAndLearnFallback(source, new Object[]{String.valueOf(i)}, Map.of("v", String.valueOf(i)));
        }
        assertEquals(0, engine.globalCompiledSpineCount(),
                "Stale generationValid compile MUST release reserved global spine slot");

        // 3. Throwing Phase-2 compiler MUST release global spine slot (both async and sync paths!)
        Tier4FusedMacroLine<TestSource> asyncThrowingLine = new Tier4FusedMacroLine<>(
                engine,
                StringTemplateParser.parse("scoreboard players set @s obj $(v)"),
                List.of("v"),
                LiftOptions.DEFAULT,
                FusedMacroTestCompiler.phase2Stub(irFn -> { throw new RuntimeException("boom"); }),
                Runnable::run,
                () -> true
        );
        for (int i = 0; i < 4; i++) {
            asyncThrowingLine.evaluateAndLearnFallback(source, new Object[]{String.valueOf(i)}, Map.of("v", String.valueOf(i)));
        }
        assertEquals(0, engine.globalCompiledSpineCount(),
                "Async exception in Phase-2 compile MUST release reserved global spine slot");

        Tier4FusedMacroLine<TestSource> syncThrowingLine = new Tier4FusedMacroLine<>(
                engine,
                StringTemplateParser.parse("scoreboard players set @s obj $(v)"),
                List.of("v"),
                LiftOptions.DEFAULT,
                FusedMacroTestCompiler.phase2Stub(irFn -> { throw new RuntimeException("sync-boom"); })
        );
        syncThrowingLine.evaluateAndLearnFallback(source, new Object[]{"1"}, Map.of("v", "1"));
        assertThrows(RuntimeException.class, () ->
                syncThrowingLine.evaluateAndLearnFallback(source, new Object[]{"2"}, Map.of("v", "2")));
        assertEquals(0, engine.globalCompiledSpineCount(),
                "Sync exception in Phase-2 compile MUST release reserved global spine slot");

        // 4. Tier4FusedMacroFunction with 6 caller params (> 4 triggers O(1) callerParamIndex map in RawArgsMapView)
        List<String> sixParams = List.of("a", "b", "c", "d", "e", "f");
        Tier4FusedMacroFunction<TestSource> sixParamFn = new Tier4FusedMacroFunction<>(
                ResourceId.of("test", "six_params"),
                engine,
                List.of(
                        new FunctionLine.DynamicLine<>(
                                StringTemplateParser.parse("scoreboard players set @s o1 $(a)"),
                                "scoreboard players set @s o1 $(a)", 1),
                        new FunctionLine.DynamicLine<>(
                                StringTemplateParser.parse("scoreboard players set @s o6 $(f)"),
                                "scoreboard players set @s o6 $(f)", 2)
                ),
                sixParams,
                LiftOptions.DEFAULT,
                capturingCompiler()
        );
        for (int i = 1; i <= 3; i++) {
            Object[] raw = new Object[]{String.valueOf(i), "2", "3", "4", "5", String.valueOf(i + 10)};
            var res = sixParamFn.instantiateAndLearnFromRawArgs(source, raw);
            assertTrue(res.succeeded());
        }
        assertEquals(1, sixParamFn.stats().compiledShapes());
        Phase2Capture cap = new Phase2Capture();
        assertTrue(sixParamFn.tryExecuteFused(
                source, new Object[]{"7", "2", "3", "4", "5", "77"},
                cap, null, null, 0, 0, 0, 0, 0, 0));
        assertEquals(1, cap.callCount.get());
        assertEquals(1, engine.globalCompiledSpineCount());
    }

    // =========================================================================
    // Helpers
    // =========================================================================

    private static <T> T parseOnce(Grammar<TrackedInput, T> grammar, String input) {
        IncrementalParseState<TrackedInput> state = new IncrementalParseState<>(new TrackingStringReader(input), false);
        T val = grammar.parse(state);
        if (val == null || state.input().canRead()) {
            return null;
        }
        return val;
    }

    private static <S> SpineIr.SpinePlan buildSpinePlan(
            BrigadierIncrementalMacroEngine<S> engine,
            String templateBody,
            Map<String, String> sampleValues,
            S sampleSource
    ) {
        StringTemplateParser.ParsedTemplate tpl = StringTemplateParser.parse(templateBody);
        TemplateEditBuilder.ExpansionResult exp = TemplateEditBuilder.expandInitial(tpl, sampleValues);
        assertNotNull(exp);
        ProjectedCommandGrammar<S> pg = engine.projectedGrammar();
        Object permKey = engine.unpacker() != null && sampleSource != null
                ? engine.unpacker().permissionCacheKey(sampleSource)
                : null;
        CommandTrackedInput<S> input = new CommandTrackedInput<>(
                exp.expandedText(), sampleSource, permKey, engine.maxRedirectDepth());
        IncrementalParseState<CommandTrackedInput<S>> state = new IncrementalParseState<>(input, true);
        ParsedChainResult<S> parsed = pg.grammar().parse(state);
        assertNotNull(parsed, "Sample parse must succeed before testing SpineIrBuilder: " + exp.expandedText());
        return SpineIrBuilder.build(
                pg.grammar(), state.trace(), state.memoTable(), exp, engine.config().maxSpineNodes());
    }

    private long computeFingerprint(
            BrigadierIncrementalMacroEngine<TestSource> engine,
            String templateBody,
            Map<String, String> sampleValues
    ) {
        StringTemplateParser.ParsedTemplate tpl = StringTemplateParser.parse(templateBody);
        TemplateEditBuilder.ExpansionResult exp = TemplateEditBuilder.expandInitial(tpl, sampleValues);
        assertNotNull(exp);
        ProjectedCommandGrammar<TestSource> pg = engine.projectedGrammar();
        CommandTrackedInput<TestSource> input = new CommandTrackedInput<>(
                exp.expandedText(), source, null, engine.maxRedirectDepth());
        IncrementalParseState<CommandTrackedInput<TestSource>> state = new IncrementalParseState<>(input, true);
        ParsedChainResult<TestSource> parsed = pg.grammar().parse(state);
        assertNotNull(parsed, "Sample parse failed for: " + exp.expandedText());
        return Tier4FusedMacroLine.computeTier4ShapeFingerprint(
                state.trace(), state.memoTable(), exp, parsed, engine.unpacker());
    }

    private IrOp.Intrinsic singleIntrinsic(String cmd) throws CommandSyntaxException {
        Region r = lifter.liftPlainCommand(fx.parsePlain(cmd), null, cmd, 1, fx.unpacker, LiftOptions.DEFAULT);
        assertEquals(1, r.size(), "Expected single lifted op for: " + cmd);
        return assertInstanceOf(IrOp.Intrinsic.class, r.ops().get(0));
    }

    private static boolean exprContainsOp(Expr expr, OpDesc target) {
        if (expr == null) return false;
        if (expr instanceof Expr.Query q) {
            if (target.equals(q.desc())) return true;
            for (Expr a : q.args()) {
                if (exprContainsOp(a, target)) return true;
            }
            return false;
        }
        if (expr instanceof Expr.Unary u) return exprContainsOp(u.operand(), target);
        if (expr instanceof Expr.Binary b) return exprContainsOp(b.lhs(), target) || exprContainsOp(b.rhs(), target);
        if (expr instanceof Expr.InRange ir) return exprContainsOp(ir.value(), target);
        return false;
    }
}
