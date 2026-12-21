package com.mcfjit.frontend.packrat;

import com.mcfjit.frontend.TestBrigadierFixture;
import com.mcfjit.frontend.TestBrigadierFixture.TestCompoundTag;
import com.mcfjit.frontend.TestBrigadierFixture.TestNumTag;
import com.mcfjit.frontend.TestBrigadierFixture.TestSource;
import com.mcfjit.frontend.TestBrigadierFixture.TestStrTag;
import com.mcfjit.frontend.packrat.BrigadierIncrementalMacroEngine.CompiledMacroLine;
import com.mcfjit.frontend.packrat.BrigadierIncrementalMacroEngine.LineEvalResult;
import com.mcfjit.frontend.packrat.brigadier.ArgumentGrammarRegistry;
import com.mcfjit.frontend.packrat.brigadier.CommandTrackedInput;
import com.mcfjit.frontend.packrat.brigadier.ParsedChainResult;
import com.mcfjit.frontend.packrat.brigadier.ProjectedCommandGrammar;
import com.mcfjit.frontend.packrat.core.Atom;
import com.mcfjit.frontend.packrat.core.Dictionary;
import com.mcfjit.frontend.packrat.core.Grammar;
import com.mcfjit.frontend.packrat.core.IncrementalParseState;
import com.mcfjit.frontend.packrat.core.NamedRule;
import com.mcfjit.frontend.packrat.core.StringTerms;
import com.mcfjit.frontend.packrat.core.Term;
import com.mcfjit.frontend.packrat.core.TrackedInput;
import com.mcfjit.frontend.packrat.core.TrackingStringReader;
import com.mcfjit.frontend.packrat.grammar.EntitySelectorPackratGrammar;
import com.mcfjit.frontend.packrat.grammar.SnbtPackratGrammar;
import com.mcfjit.frontend.packrat.jit.AsmSpineCompiler;
import com.mcfjit.frontend.packrat.jit.FirstCharSpaceAnalyzer;
import com.mcfjit.frontend.packrat.jit.PosAnchor;
import com.mcfjit.frontend.packrat.jit.SpineIr;
import com.mcfjit.frontend.packrat.jit.SpineIr.BrigadierArgStep;
import com.mcfjit.frontend.packrat.jit.SpineIr.BrigadierLiteralStep;
import com.mcfjit.frontend.packrat.jit.SpineIr.FixedListBinding;
import com.mcfjit.frontend.packrat.jit.SpineIr.FrozenConst;
import com.mcfjit.frontend.packrat.jit.SpineIr.ScopeBinding;
import com.mcfjit.frontend.packrat.jit.SpineIr.SingleBinding;
import com.mcfjit.frontend.packrat.jit.SpineIr.SpineNode;
import com.mcfjit.frontend.packrat.jit.SpineIr.WrappedActionNode;
import com.mcfjit.frontend.packrat.macro.ExecutionTier;
import com.mcfjit.frontend.packrat.macro.IncrementalMacroLine;
import com.mcfjit.frontend.packrat.macro.MacroParseOutcome;
import com.mcfjit.frontend.packrat.macro.TemplateEditBuilder;
import com.mcfjit.frontend.template.StringTemplateParser;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.ParseResults;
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
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Comprehensive verification suite for the Universal ASM Spine Compiler
 * ({@code com.mcfjit.frontend.packrat.jit}):
 * <ul>
 *   <li>OW2 ASM {@link CheckClassAdapter#verify} on generated Java 21 HiddenClass bytecode across
 *       every spine IR pattern (SNBT, Selector, NbtPath, BlockState, Coords, Execute Redirect,
 *       Polymorphic Keywords, Literal Shadowing, Optional Empty Suffix, Modded Opaque Args,
 *       and non-Brigadier user grammars).</li>
 *   <li>{@link PosAnchor} &amp; {@link FirstCharSpaceAnalyzer} unit &amp; soundness proofs.</li>
 *   <li>Adversarial injection, whitespace injection, quote breakout, selector breakout,
 *       cross-token boundary shift, black-box mod zero-call reuse, and coarse-permission isolation.</li>
 *   <li>1,200 randomized adversarial end-to-end differential oracle fuzz calls against Vanilla
 *       {@link CommandDispatcher#parse} + {@link ContextChain#executeAll}.</li>
 * </ul>
 */
class AsmSpineCompilerTest {

    // =========================================================================
    // Verification & Oracle Helpers
    // =========================================================================

    private static void verifyBytecode(byte[] bytecode, String label) {
        assertNotNull(bytecode, "Bytecode must be non-null for " + label);
        assertTrue(bytecode.length > 0, "Bytecode must be non-empty for " + label);
        StringWriter sw = new StringWriter();
        PrintWriter pw = new PrintWriter(sw);
        CheckClassAdapter.verify(new ClassReader(bytecode), AsmSpineCompiler.class.getClassLoader(), false, pw);
        pw.flush();
        String output = sw.toString().trim();
        assertTrue(output.isEmpty(), "CheckClassAdapter verification failed for " + label + ":\n" + output);
    }

    private static <S extends TrackedInput, T> AsmSpineCompiler.CompiledArtifact<S, T> compileAndVerifyArtifact(
            Grammar<S, T> grammar,
            String templateBody,
            Map<String, String> values,
            Function<String, S> inputFactory,
            String label
    ) {
        StringTemplateParser.ParsedTemplate tpl = StringTemplateParser.parse(templateBody);
        TemplateEditBuilder.ExpansionResult exp = TemplateEditBuilder.expandInitial(tpl, values);
        assertNotNull(exp, "Expansion failed for " + label);
        S input = inputFactory.apply(exp.expandedText());
        IncrementalParseState<S> state = new IncrementalParseState<>(input, true);
        T parsed = grammar.parse(state);
        assertNotNull(parsed, "Initial parse failed for " + label + ": " + exp.expandedText());

        AsmSpineCompiler<S, T> compiler = new AsmSpineCompiler<>();
        AsmSpineCompiler.CompiledArtifact<S, T> artifact =
                compiler.compileWithArtifact(grammar, state.trace(), state.memoTable(), exp);
        assertNotNull(artifact, "Expected ASM compilation to succeed for " + label);
        verifyBytecode(artifact.bytecode(), label);
        assertTrue(artifact.executor().getClass().isHidden(),
                "Generated executor class MUST be a Java 21 HiddenClass for " + label);
        return artifact;
    }

    private static boolean containsNode(SpineNode node, Predicate<SpineNode> pred) {
        if (node == null) {
            return false;
        }
        if (pred.test(node)) {
            return true;
        }
        return switch (node) {
            case FrozenConst ignored -> false;
            case SpineIr.HoleLeaf ignored -> false;
            case WrappedActionNode wa -> {
                for (SpineNode ign : wa.ignoredChildren()) {
                    if (containsNode(ign, pred)) yield true;
                }
                for (ScopeBinding b : wa.bindings()) {
                    if (b instanceof SingleBinding sb && containsNode(sb.valueNode(), pred)) {
                        yield true;
                    }
                    if (b instanceof FixedListBinding flb) {
                        for (SpineNode dn : flb.dynamicElementNodes()) {
                            if (containsNode(dn, pred)) yield true;
                        }
                    }
                }
                yield false;
            }
            case BrigadierLiteralStep bl -> containsNode(bl.nextNode(), pred);
            case BrigadierArgStep ba -> containsNode(ba.argValueNode(), pred) || containsNode(ba.nextNode(), pred);
        };
    }

    private static boolean containsBinding(SpineNode node, Predicate<ScopeBinding> pred) {
        if (node == null) {
            return false;
        }
        return switch (node) {
            case FrozenConst ignored -> false;
            case SpineIr.HoleLeaf ignored -> false;
            case WrappedActionNode wa -> {
                for (ScopeBinding b : wa.bindings()) {
                    if (pred.test(b)) yield true;
                    if (b instanceof SingleBinding sb && containsBinding(sb.valueNode(), pred)) {
                        yield true;
                    }
                    if (b instanceof FixedListBinding flb) {
                        for (SpineNode dn : flb.dynamicElementNodes()) {
                            if (containsBinding(dn, pred)) yield true;
                        }
                    }
                }
                yield false;
            }
            case BrigadierLiteralStep bl -> containsBinding(bl.nextNode(), pred);
            case BrigadierArgStep ba ->
                    containsBinding(ba.argValueNode(), pred) || containsBinding(ba.nextNode(), pred);
        };
    }

    private static <S> ContextChain<S> vanillaParse(CommandDispatcher<S> dispatcher, String expanded, S source) {
        ParseResults<S> pr = dispatcher.parse(expanded, source);
        if (pr.getReader().canRead() || !pr.getExceptions().isEmpty()) {
            return null;
        }
        return ContextChain.tryFlatten(pr.getContext().build(expanded)).orElse(null);
    }

    private static LineEvalResult<TestSource> assertVanillaParity(
            TestBrigadierFixture fx,
            CompiledMacroLine<TestSource> line,
            Map<String, Object> macroArgs
    ) {
        TestSource parseSrc = new TestSource("runner", new ArrayList<>());
        LineEvalResult<TestSource> eval = line.instantiate(parseSrc, macroArgs);
        assertFalse(eval.missingVariable(), "Unexpected missing variable for args: " + macroArgs);
        assertVanillaParityForOutcome(
                fx.dispatcher,
                eval,
                () -> new TestSource("runner", new ArrayList<>()),
                s -> s.log
        );
        return eval;
    }

    private static <S> void assertVanillaParityForOutcome(
            CommandDispatcher<S> dispatcher,
            LineEvalResult<S> eval,
            Supplier<S> freshSourceFactory,
            Function<S, List<String>> logExtractor
    ) {
        String expanded = eval.expandedText();
        assertNotNull(expanded);

        ContextChain<S> vanillaChain = vanillaParse(dispatcher, expanded, freshSourceFactory.get());
        assertEquals(
                vanillaChain != null,
                eval.succeeded(),
                "Vanilla vs ASM-Spine succeeded mismatch for: [" + expanded + "] (tier=" + eval.tier() + ")"
        );

        if (vanillaChain != null) {
            S vanillaExecSrc = freshSourceFactory.get();
            S packratExecSrc = freshSourceFactory.get();

            int vRet;
            boolean vThrew = false;
            try {
                vRet = vanillaChain.executeAll(vanillaExecSrc, (c, ok, res) -> {});
            } catch (CommandSyntaxException ex) {
                vRet = Integer.MIN_VALUE;
                vThrew = true;
            }

            int pRet;
            boolean pThrew = false;
            try {
                pRet = eval.chain().executeAll(packratExecSrc, (c, ok, res) -> {});
            } catch (CommandSyntaxException ex) {
                pRet = Integer.MIN_VALUE;
                pThrew = true;
            }

            assertEquals(vThrew, pThrew, "Exception parity mismatch for: [" + expanded + "]");
            assertEquals(vRet, pRet, "Return value parity mismatch for: [" + expanded + "]");
            assertEquals(logExtractor.apply(vanillaExecSrc), logExtractor.apply(packratExecSrc),
                    "Execution log mismatch for: [" + expanded + "]");
        }
    }

    private static String buildFiftyKeySnbtBody() {
        StringBuilder sb = new StringBuilder("data merge storage ns:db {");
        for (int k = 0; k < 50; k++) {
            if (k > 0) sb.append(',');
            if (k == 25) sb.append("hp:$(hp)f,");
            sb.append('k').append(k).append(':').append(k);
        }
        sb.append('}');
        return sb.toString();
    }

    // =========================================================================
    // 1. PosAnchor & FirstCharSpaceAnalyzer Unit Tests
    // =========================================================================

    @Test
    void posAnchorHandlesEmptyVariableBoundariesAndLookaheadSoundness() {
        // Template: "tp @s $(x) $(y) $(z)$(opt_rot)"
        // With x="1", y="2", z="3", opt_rot="" -> "tp @s 1 2 3" (len 11)
        // segStarts: [0, 7, 9, 11, 11], varStarts: [6, 8, 10, 11], varEnds: [7, 9, 11, 11]
        StringTemplateParser.ParsedTemplate tpl = StringTemplateParser.parse("tp @s $(x) $(y) $(z)$(opt_rot)");
        TemplateEditBuilder.ExpansionResult exp = TemplateEditBuilder.expandInitial(
                tpl, Map.of("x", "1", "y", "2", "z", "3", "opt_rot", ""));
        assertNotNull(exp);
        int len = exp.expandedText().length();
        assertEquals(11, len);

        // Anchor for $(z) = [10, 11) with EOF+1 lookahead (examinedEnd = 12)
        PosAnchor zStart = PosAnchor.anchorStart(10, 11, exp.segStarts(), exp.varStarts(), exp.varEnds(), len);
        PosAnchor zEnd = PosAnchor.anchorEnd(10, 11, exp.segStarts(), exp.varStarts(), exp.varEnds(), len);
        assertEquals(new PosAnchor(2, 1, false), zStart);
        assertEquals(new PosAnchor(3, 0, false), zEnd);

        PosAnchor zLook = PosAnchor.anchorLookahead(zEnd, 11, 12, exp.segStarts(), exp.varStarts(), exp.varEnds(), len);
        assertEquals(PosAnchor.EOF_PLUS_ONE, zLook);

        // Empty variable index 3 (opt_rot at pos 11) MUST be recorded in mustBeEmptyVars for [10, 12)!
        assertArrayEquals(new int[]{3}, PosAnchor.emptyVarsInRange(10, 12, exp.varStarts(), exp.varEnds()));
        // $(x) = [6, 7) with lookahead 8 does NOT include empty var 3
        assertArrayEquals(new int[0], PosAnchor.emptyVarsInRange(6, 8, exp.varStarts(), exp.varEnds()));

        // Mid-variable position strictly inside a non-empty var MUST return null
        TemplateEditBuilder.ExpansionResult exp2 = TemplateEditBuilder.expandInitial(
                tpl, Map.of("x", "100", "y", "2", "z", "3", "opt_rot", " 90 0"));
        assertNotNull(exp2);
        assertNull(PosAnchor.anchorStart(7, 9, exp2.segStarts(), exp2.varStarts(), exp2.varEnds(),
                exp2.expandedText().length()));
        // Lookahead crossing into non-empty var[3] (" 90 0") MUST return null!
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

        // EntitySelector -> ONLY_IF_FIRST_CHAR_IN(['@'])!
        NamedRule<CommandTrackedInput<TestSource>, Object> entityRule =
                reg.resolve(dict, new TestBrigadierFixture.TestEntityArg(), fx.unpacker);
        FirstCharSpaceAnalyzer.SpaceMatchCapability entityCap = FirstCharSpaceAnalyzer.analyze(entityRule);
        assertEquals(FirstCharSpaceAnalyzer.onlyIfFirstCharIn('@'), entityCap);
        assertTrue(entityCap.cannotConsumeSpaceWithFirstChar('1'));
        assertTrue(entityCap.cannotConsumeSpaceWithFirstChar('~'));
        assertFalse(entityCap.cannotConsumeSpaceWithFirstChar('@'));

        // IntegerArgumentType & Word -> NEVER_CONTAINS_SPACE!
        NamedRule<CommandTrackedInput<TestSource>, Object> intRule =
                reg.resolve(dict, IntegerArgumentType.integer(), fx.unpacker);
        assertEquals(FirstCharSpaceAnalyzer.NEVER_CONTAINS_SPACE, FirstCharSpaceAnalyzer.analyze(intRule));

        NamedRule<CommandTrackedInput<TestSource>, Object> wordRule =
                reg.resolve(dict, StringArgumentType.word(), fx.unpacker);
        assertEquals(FirstCharSpaceAnalyzer.NEVER_CONTAINS_SPACE, FirstCharSpaceAnalyzer.analyze(wordRule));

        // Quotable string -> ONLY_IF_FIRST_CHAR_IN(['"', '\''])
        NamedRule<CommandTrackedInput<TestSource>, Object> quotableRule =
                reg.resolve(dict, StringArgumentType.string(), fx.unpacker);
        assertEquals(FirstCharSpaceAnalyzer.onlyIfFirstCharIn('"', '\''),
                FirstCharSpaceAnalyzer.analyze(quotableRule));

        // Greedy string -> ALWAYS_POSSIBLE
        NamedRule<CommandTrackedInput<TestSource>, Object> greedyRule =
                reg.resolve(dict, StringArgumentType.greedyString(), fx.unpacker);
        assertEquals(FirstCharSpaceAnalyzer.ALWAYS_POSSIBLE, FirstCharSpaceAnalyzer.analyze(greedyRule));

        // SNBT Compound / List / TypedArray possibleFirstChars
        SnbtPackratGrammar.SnbtRules<CommandTrackedInput<TestSource>> snbt = SnbtPackratGrammar.install(dict);
        assertArrayEquals(new char[]{'{'}, FirstCharSpaceAnalyzer.possibleFirstChars(snbt.compoundRule()));
        assertArrayEquals(new char[]{'['}, FirstCharSpaceAnalyzer.possibleFirstChars(snbt.listRule()));
        assertArrayEquals(new char[]{'['}, FirstCharSpaceAnalyzer.possibleFirstChars(snbt.typedArrayRule()));

        // Direct cycle safety: recursive rules must never StackOverflow and remain sound
        Dictionary<TrackingStringReader> cycDict = new Dictionary<>();
        Atom<String> guardedRec = Atom.of("guarded_rec");
        NamedRule<TrackingStringReader, String> guardedFwd = cycDict.forward(guardedRec);
        cycDict.put(guardedRec, Term.alternative(
                Term.sequence(StringTerms.character('('), Term.named(guardedFwd, guardedRec), StringTerms.character(')')),
                StringTerms.charsWhile(c -> c == 'a', 1, guardedRec)
        ), scope -> scope.getOrThrow(guardedRec));
        // Guarded cycle starts with '(' on the cyclic branch, so OnlyIfFirstCharIn['('] is sound!
        assertEquals(FirstCharSpaceAnalyzer.onlyIfFirstCharIn('('), FirstCharSpaceAnalyzer.analyze(guardedFwd));

        Atom<String> unguardedRec = Atom.of("unguarded_rec");
        NamedRule<TrackingStringReader, String> unguardedFwd = cycDict.forward(unguardedRec);
        cycDict.put(unguardedRec, Term.alternative(
                Term.named(unguardedFwd, unguardedRec),
                StringTerms.charsWhile(c -> c == 'a', 1, unguardedRec)
        ), scope -> scope.getOrThrow(unguardedRec));
        // Unguarded cycle conservatively falls back to ALWAYS_POSSIBLE!
        assertEquals(FirstCharSpaceAnalyzer.ALWAYS_POSSIBLE, FirstCharSpaceAnalyzer.analyze(unguardedFwd));
    }

    // =========================================================================
    // 2. CheckClassAdapter.verify Across EVERY Spine Pattern & IR Shape
    // =========================================================================

    @Test
    void checkClassAdapterVerifiesBytecodeForEverySpinePattern() {
        TestBrigadierFixture fx = new TestBrigadierFixture();
        BrigadierIncrementalMacroEngine<TestSource> engine = BrigadierIncrementalMacroEngine.create(
                fx.dispatcher, TestPackratArgumentBindings.createFixtureRegistry(fx), fx.unpacker, true);
        ProjectedCommandGrammar<TestSource> pg = engine.projectedGrammar();
        Function<String, CommandTrackedInput<TestSource>> inputFn =
                txt -> new CommandTrackedInput<>(txt, new TestSource("runner", new ArrayList<>()));

        // 2a. 50-key SNBT (WrappedActionNode + FixedListBinding + BrigadierArgStep)
        var snbtArt = compileAndVerifyArtifact(
                pg.grammar(), buildFiftyKeySnbtBody(), Map.of("hp", "100.5"), inputFn, "50-key SNBT");
        assertTrue(containsNode(snbtArt.plan().root(), BrigadierArgStep.class::isInstance));
        assertTrue(containsNode(snbtArt.plan().root(), WrappedActionNode.class::isInstance));
        assertTrue(containsBinding(snbtArt.plan().root(), b ->
                b instanceof FixedListBinding flb
                        && flb.frozenTemplateArray().length == 51
                        && flb.dynamicSlotIndices().length == 1));
        assertTrue(snbtArt.plan().frozenCount() >= 50,
                "Expected >= 50 frozen entries in 50-key SNBT plan, got " + snbtArt.plan().frozenCount());

        // 2b. Rich EntitySelector (WrappedActionNode + FixedListBinding with frozen nested SnbtCompound)
        var selArt = compileAndVerifyArtifact(
                pg.grammar(),
                "execute as @e[type=armor_stand,distance=..10,scores={a=1..5,b=10},nbt={Custom:1b,Pos:[1d,2d,3d]},tag=$(t)] run say hi",
                Map.of("t", "boss"),
                inputFn,
                "Rich EntitySelector"
        );
        assertTrue(containsBinding(selArt.plan().root(), b ->
                b instanceof FixedListBinding flb && flb.frozenTemplateArray().length == 5
                        && flb.dynamicSlotIndices().length == 1));
        assertTrue(containsNode(selArt.plan().root(), FrozenConst.class::isInstance));

        // 2c. Long NBT Path (WrappedActionNode + FixedListBinding)
        var pathArt = compileAndVerifyArtifact(
                pg.grammar(),
                "data modify storage ns:db Items[{id:\"minecraft:stone\",Count:1b}].tag.arr[$(i)].x set value $(v)",
                Map.of("i", "0", "v", "{a:1,b:2}"),
                inputFn,
                "Long NbtPath"
        );
        assertTrue(containsBinding(pathArt.plan().root(), FixedListBinding.class::isInstance));

        // 2d. BlockState (WrappedActionNode + FixedListBinding)
        var blockArt = compileAndVerifyArtifact(
                pg.grammar(),
                "setblock ~ ~ ~ minecraft:oak_stairs[half=bottom,shape=straight,waterlogged=false,facing=$(dir)]",
                Map.of("dir", "north"),
                inputFn,
                "BlockState"
        );
        assertTrue(containsBinding(blockArt.plan().root(), b ->
                b instanceof FixedListBinding flb && flb.frozenTemplateArray().length == 4
                        && flb.dynamicSlotIndices().length == 1));

        // 2e. Simple coords `tp @s $(x) $(y) $(z)` (static `@s ` eliminates EarlierArgGuard via TemplateInvariantFrontier!)
        var coordsArt = compileAndVerifyArtifact(
                pg.grammar(),
                "tp @s $(x) $(y) $(z)",
                Map.of("x", "10", "y", "64", "z", "-5"),
                inputFn,
                "Simple coords tp"
        );
        assertTrue(containsNode(coordsArt.plan().root(), BrigadierLiteralStep.class::isInstance));
        assertTrue(containsNode(coordsArt.plan().root(), n ->
                n instanceof BrigadierArgStep ba && ba.earlierUsableGuards().isEmpty()));
        assertTrue(containsNode(coordsArt.plan().root(), WrappedActionNode.class::isInstance));

        // 2e-dyn. Dynamic-target coords `tp $(target) $(x) $(y) $(z)` (exercises EarlierArgGuard + SpaceMatchCapability!)
        var dynCoordsArt = compileAndVerifyArtifact(
                pg.grammar(),
                "tp $(target) $(x) $(y) $(z)",
                Map.of("target", "@s", "x", "10", "y", "64", "z", "-5"),
                inputFn,
                "Dynamic-target coords tp"
        );
        assertTrue(containsNode(dynCoordsArt.plan().root(), BrigadierLiteralStep.class::isInstance));
        assertTrue(containsNode(dynCoordsArt.plan().root(), n ->
                n instanceof BrigadierArgStep ba && !ba.earlierUsableGuards().isEmpty()
                        && ba.earlierUsableGuards().stream().anyMatch(g ->
                                g.spaceCap().equals(FirstCharSpaceAnalyzer.onlyIfFirstCharIn('@'))
                                        && g.onlyNeedsCheckIfReachesEof())));
        assertTrue(containsNode(dynCoordsArt.plan().root(), WrappedActionNode.class::isInstance));

        // 2f. Deep `execute $(cond) run <heavy_suffix>` across all 4 condition shapes!
        String execTpl = "execute $(cond) run data modify storage ns:db Items[{id:\"minecraft:stone\",Count:1b}].tag.arr[0].x set value {a:1,b:2,c:3,d:4}";
        for (String cond : List.of(
                "as @s",
                "if entity @s",
                "as @e[tag=boss] at @s",
                "positioned ~ ~1 ~ if score @s a matches 1"
        )) {
            var execArt = compileAndVerifyArtifact(
                    pg.grammar(), execTpl, Map.of("cond", cond), inputFn, "Execute cond=" + cond);
            assertTrue(containsNode(execArt.plan().root(), bl ->
                    bl instanceof BrigadierLiteralStep l && l.isRedirect() || bl instanceof BrigadierArgStep a && a.isRedirect()));
            assertTrue(containsNode(execArt.plan().root(), fc ->
                    fc instanceof FrozenConst f && f.value() instanceof ParsedChainResult<?>),
                    "Expected frozen post-redirect suffix for cond=" + cond);
        }

        // 2g. Structural keyword macro `scoreboard players $(op) @s obj $(val)` (3 shapes: set/add/remove)
        for (String op : List.of("set", "add", "remove")) {
            var sbArt = compileAndVerifyArtifact(
                    pg.grammar(),
                    "scoreboard players $(op) @s obj $(val)",
                    Map.of("op", op, "val", "42"),
                    inputFn,
                    "Scoreboard op=" + op
            );
            assertTrue(containsNode(sbArt.plan().root(), n ->
                    n instanceof BrigadierLiteralStep bl && bl.expectedLiteral().equals(op) && bl.literalTouchesVar()));
        }

        // 2h. Optional empty suffix `tp @s $(x) $(y) $(z)$(opt_rot)` (mustBeEmptyVars guard!)
        var optEmptyArt = compileAndVerifyArtifact(
                pg.grammar(),
                "tp @s $(x) $(y) $(z)$(opt_rot)",
                Map.of("x", "1", "y", "64", "z", "-5", "opt_rot", ""),
                inputFn,
                "Optional empty suffix"
        );
        assertTrue(containsNode(optEmptyArt.plan().root(), n ->
                (n instanceof SpineIr.HoleLeaf hl && hl.mustBeEmptyVars().length > 0)
                        || (n instanceof BrigadierArgStep ba && ba.mustBeEmptyVars().length > 0)));

        // 2i. Black-box modded ArgumentType `modcmd $(custom) $(val)`
        compileAndVerifyArtifact(
                pg.grammar(),
                "modcmd $(custom) $(val)",
                Map.of("custom", "flux_capacitor", "val", "42"),
                inputFn,
                "Modded OpaqueArgumentRule"
        );

        // 2j. Non-Brigadier standalone grammar (100% grammar-agnostic!)
        Grammar<TrackingStringReader, com.mcfjit.ir.model.NbtValue.NbtCompound> standaloneSnbt =
                SnbtPackratGrammar.createCompoundGrammar();
        var standaloneArt = compileAndVerifyArtifact(
                standaloneSnbt,
                "{a:1,b:2,hp:$(hp)f,c:3}",
                Map.of("hp", "50.5"),
                TrackingStringReader::new,
                "Standalone non-Brigadier SNBT"
        );
        assertTrue(containsBinding(standaloneArt.plan().root(), FixedListBinding.class::isInstance));
    }

    // =========================================================================
    // 3. Steady-State ASM_COMPILED_SPINE Hits, Polymorphism, Deopts & Injections
    // =========================================================================

    @Test
    void polymorphicKeywordsLiteralShadowingOptionalSuffixAndAdversarialInjectionsHitAsmAndDeoptSoundly() {
        TestBrigadierFixture fx = new TestBrigadierFixture();
        BrigadierIncrementalMacroEngine<TestSource> engine = BrigadierIncrementalMacroEngine.create(
                fx.dispatcher, TestPackratArgumentBindings.createFixtureRegistry(fx), fx.unpacker, true);
        assertTrue(engine.isAsmSpineEnabled());

        // 3a. Polymorphic 3-shape ASM compilation: scoreboard players $(op) @s obj $(val)
        CompiledMacroLine<TestSource> sbLine = engine.compileRawMacroLine("$scoreboard players $(op) @s obj $(val)");
        for (int round = 0; round < 5; round++) {
            for (String op : List.of("set", "add", "remove")) {
                assertTrue(assertVanillaParity(fx, sbLine, Map.of("op", op, "val", round * 10 + 1)).succeeded());
            }
        }
        assertTrue(sbLine.aggregatedStats().asmSpineHits() >= 6,
                "Expected >= 6 ASM_COMPILED_SPINE hits across polymorphic set/add/remove, got "
                        + sbLine.aggregatedStats());
        assertEquals(3, sbLine.aggregatedStats().compiledShapeCount());

        // 3b. Optional empty suffix `tp @s $(x) $(y) $(z)$(opt_rot)` toggling "" <-> " 90 0" <-> ".5"
        CompiledMacroLine<TestSource> tpOpt = engine.compileRawMacroLine("$tp @s $(x) $(y) $(z)$(opt_rot)");
        // Warm up empty-suffix shape so ASM compiles with mustBeEmptyVars=[3]
        assertTrue(assertVanillaParity(fx, tpOpt, Map.of("x", "1", "y", "64", "z", "-5", "opt_rot", "")).succeeded());
        assertTrue(assertVanillaParity(fx, tpOpt, Map.of("x", "2", "y", "65", "z", "-6", "opt_rot", "")).succeeded());
        LineEvalResult<TestSource> optHit =
                assertVanillaParity(fx, tpOpt, Map.of("x", "3", "y", "66", "z", "-7", "opt_rot", ""));
        assertEquals(ExecutionTier.ASM_COMPILED_SPINE, optHit.tier());
        // Now toggle opt_rot to " 90 0", ".5", " facing 0 0 0", then back to ""!
        for (String opt : List.of(" 90 0", ".5", " 45 -10", " facing 0 0 0", "", " 90 0", ".25", "")) {
            assertVanillaParity(fx, tpOpt, Map.of("x", "10", "y", "70", "z", "20", "opt_rot", opt));
        }
        assertTrue(tpOpt.aggregatedStats().asmSpineHits() >= 2);

        // 3c. 50-key SNBT quote/field/whitespace injection after ASM promotion
        CompiledMacroLine<TestSource> snbt50 = engine.compileRawMacroLine("$" + buildFiftyKeySnbtBody());
        assertTrue(assertVanillaParity(fx, snbt50, Map.of("hp", "10")).succeeded());
        assertTrue(assertVanillaParity(fx, snbt50, Map.of("hp", "20")).succeeded());
        LineEvalResult<TestSource> snbtAsmHit = assertVanillaParity(fx, snbt50, Map.of("hp", "30"));
        assertEquals(ExecutionTier.ASM_COMPILED_SPINE, snbtAsmHit.tier());
        // Adversarial injections on ASM-compiled 50-key SNBT!
        for (String hp : List.of("1,hacked:2", " 250.25", "100 ", "10} bad", "\"str\"", "", "42.5")) {
            assertVanillaParity(fx, snbt50, Map.of("hp", hp));
        }

        // 3d. Quoted SNBT quote breakout after ASM promotion
        CompiledMacroLine<TestSource> snbtQuote = engine.compileRawMacroLine(
                "$data merge storage ns:db {k0:1,name:\"$(name)\",k1:2}");
        for (String name : List.of(
                "Alice", "Bob", "Charlie",
                "Alice\",NoAI:1b,X:\"",
                "a\\", "a\\\\", "\"},{broken", "Dave"
        )) {
            assertVanillaParity(fx, snbtQuote, Map.of("name", name));
        }
        assertTrue(snbtQuote.aggregatedStats().asmSpineHits() >= 1);

        // 3e. Selector breakout after ASM promotion
        CompiledMacroLine<TestSource> selLine = engine.compileRawMacroLine(
                "$execute as @e[type=armor_stand,distance=..10,nbt={Custom:1b},tag=$(t)] run say hi");
        for (String t : List.of("boss", "minion", "guard", "a] run kill @a", "a,limit=1", "", "elite")) {
            assertVanillaParity(fx, selLine, Map.of("t", t));
        }
        assertTrue(selLine.aggregatedStats().asmSpineHits() >= 2);

        // 3f. Command injection on numeric arg after ASM promotion
        CompiledMacroLine<TestSource> numLine = engine.compileRawMacroLine(
                "$scoreboard players set @s obj $(v)");
        for (String v : List.of("1", "2", "3", "5 run kill @a", "5 extra", "", "-42")) {
            assertVanillaParity(fx, numLine, Map.of("v", v));
        }
        assertTrue(numLine.aggregatedStats().asmSpineHits() >= 2);

        // 3g. Cross-token `tp @s $(xy) $(z)` after ASM promotion
        CompiledMacroLine<TestSource> tpCross = engine.compileRawMacroLine("$tp @s $(xy) $(z)");
        for (String[] pair : new String[][]{
                {"1 2", "3"}, {"4 5", "6"}, {"7 8", "9"},
                {"10", "20 30"}, {"~1 ~2", "~3"}, {"^1 ^2", "^3"}, {"1", "2"}, {"11 12", "13"}
        }) {
            assertVanillaParity(fx, tpCross, Map.of("xy", pair[0], "z", pair[1]));
        }
        assertTrue(tpCross.aggregatedStats().asmSpineHits() >= 2);

        // 3h. BlockState leading/trailing whitespace & bracket injection after ASM promotion
        CompiledMacroLine<TestSource> blockLine = engine.compileRawMacroLine(
                "$setblock ~ ~ ~ minecraft:oak_stairs[half=bottom,shape=straight,facing=$(dir)]");
        for (String dir : List.of("north", "south", "east", " north", "west ", "north] replace", "west")) {
            assertVanillaParity(fx, blockLine, Map.of("dir", dir));
        }
        assertTrue(blockLine.aggregatedStats().asmSpineHits() >= 2);
    }

    // =========================================================================
    // 4. Black-Box Mod ArgumentType: 0 parseCalls on ASM_COMPILED_SPINE Hits!
    // =========================================================================

    @Test
    void blackBoxModArgumentHasZeroAdditionalParseCallsOnAsmCompiledSpineHits() {
        TestBrigadierFixture fx = new TestBrigadierFixture();
        BrigadierIncrementalMacroEngine<TestSource> engine = BrigadierIncrementalMacroEngine.create(
                fx.dispatcher, TestPackratArgumentBindings.createFixtureRegistry(fx), fx.unpacker, true);

        CompiledMacroLine<TestSource> modLine = engine.compileRawMacroLine("$modcmd $(custom) $(val)");
        fx.unknownModArg.parseCalls.set(0);

        // Call 0: INITIAL_FULL_PARSE (1 call to TestUnknownModArg)
        TestSource src = new TestSource("runner", new ArrayList<>());
        LineEvalResult<TestSource> r0 = modLine.instantiate(src, Map.of("custom", "flux_capacitor", "val", 10));
        assertTrue(r0.succeeded());
        assertEquals(ExecutionTier.INITIAL_FULL_PARSE, r0.tier());
        assertEquals(1, fx.unknownModArg.parseCalls.get());

        // Call 1: INCREMENTAL_EDIT_SHIFT (0 new calls, promotes + compiles ASM!)
        LineEvalResult<TestSource> r1 = modLine.instantiate(src, Map.of("custom", "flux_capacitor", "val", 20));
        assertTrue(r1.succeeded());
        assertEquals(ExecutionTier.INCREMENTAL_EDIT_SHIFT, r1.tier());
        assertEquals(1, fx.unknownModArg.parseCalls.get());

        // Calls 2..5: ASM_COMPILED_SPINE hits with unchanged $(custom) -> ZERO additional parseCalls!
        for (int val : new int[]{30, -5, 999, 0}) {
            int before = fx.unknownModArg.parseCalls.get();
            LineEvalResult<TestSource> r = modLine.instantiate(src, Map.of("custom", "flux_capacitor", "val", val));
            int after = fx.unknownModArg.parseCalls.get();
            assertTrue(r.succeeded());
            assertEquals(ExecutionTier.ASM_COMPILED_SPINE, r.tier());
            assertEquals(0, after - before,
                    "ASM_COMPILED_SPINE hit with unchanged $(custom) MUST incur 0 TestUnknownModArg.parseCalls!");
            assertVanillaParityForOutcome(fx.dispatcher, r, () -> new TestSource("runner", new ArrayList<>()), s -> s.log);
        }

        // Changing $(custom) on ASM_COMPILED_SPINE invokes TestUnknownModArg ONCE and updates cache!
        int beforeChange = fx.unknownModArg.parseCalls.get();
        LineEvalResult<TestSource> rNew = modLine.instantiate(src, Map.of("custom", "quantum_core", "val", 42));
        int afterChange = fx.unknownModArg.parseCalls.get();
        assertTrue(rNew.succeeded());
        assertEquals(ExecutionTier.ASM_COMPILED_SPINE, rNew.tier());
        assertEquals(1, afterChange - beforeChange);
        assertVanillaParityForOutcome(fx.dispatcher, rNew, () -> new TestSource("runner", new ArrayList<>()), s -> s.log);

        // Next call keeping "quantum_core" constant -> 0 additional parseCalls again!
        int beforeReuse = fx.unknownModArg.parseCalls.get();
        LineEvalResult<TestSource> rReuse = modLine.instantiate(src, Map.of("custom", "quantum_core", "val", 99));
        int afterReuse = fx.unknownModArg.parseCalls.get();
        assertTrue(rReuse.succeeded());
        assertEquals(ExecutionTier.ASM_COMPILED_SPINE, rReuse.tier());
        assertEquals(0, afterReuse - beforeReuse);
        assertVanillaParityForOutcome(fx.dispatcher, rReuse, () -> new TestSource("runner", new ArrayList<>()), s -> s.log);
    }

    // =========================================================================
    // 5. Literal Shadowing & Coarse Permission Isolation Under ASM_COMPILED_SPINE
    // =========================================================================

    @Test
    void literalShadowingAndCoarsePermissionIsolationRemain100PercentSoundUnderAsmSpine() {
        final class PermSource {
            final int level;
            final List<String> log;
            PermSource(int level, List<String> log) {
                this.level = level;
                this.log = log;
            }
        }

        CommandDispatcher<PermSource> disp = new CommandDispatcher<>();
        disp.register(LiteralArgumentBuilder.<PermSource>literal("demo")
                .then(LiteralArgumentBuilder.<PermSource>literal("list")
                        .requires(s -> s.level >= 2)
                        .executes(c -> {
                            c.getSource().log.add("demo:literal:list");
                            return 10;
                        }))
                .then(RequiredArgumentBuilder.<PermSource, String>argument("word", StringArgumentType.word())
                        .executes(c -> {
                            c.getSource().log.add("demo:word:" + StringArgumentType.getString(c, "word"));
                            return 20;
                        })));
        disp.register(LiteralArgumentBuilder.<PermSource>literal("secret")
                .requires(s -> s.level >= 2)
                .then(RequiredArgumentBuilder.<PermSource, Integer>argument("v", IntegerArgumentType.integer())
                        .executes(c -> {
                            int v = IntegerArgumentType.getInteger(c, "v");
                            c.getSource().log.add("secret:" + v);
                            return v;
                        })));
        disp.register(LiteralArgumentBuilder.<PermSource>literal("wrap")
                .then(RequiredArgumentBuilder.<PermSource, String>argument("tag", StringArgumentType.word())
                        .then(LiteralArgumentBuilder.<PermSource>literal("run")
                                .redirect(disp.getRoot(), CommandContext::getSource))));

        // Coarse unpacker == null -> permissionCacheKey == null (all sources share one scope!)
        BrigadierIncrementalMacroEngine<PermSource> engine =
                BrigadierIncrementalMacroEngine.create(disp, null);

        // 5a. Literal shadowing: warm up word branch to ASM_COMPILED_SPINE, then pass "list"!
        CompiledMacroLine<PermSource> demoLine = engine.compileRawMacroLine("$demo $(x)");
        assertTrue(demoLine.instantiate(new PermSource(2, new ArrayList<>()), Map.of("x", "alpha")).succeeded());
        assertTrue(demoLine.instantiate(new PermSource(2, new ArrayList<>()), Map.of("x", "beta")).succeeded());
        LineEvalResult<PermSource> wordAsm =
                demoLine.instantiate(new PermSource(2, new ArrayList<>()), Map.of("x", "gamma"));
        assertEquals(ExecutionTier.ASM_COMPILED_SPINE, wordAsm.tier());
        assertVanillaParityForOutcome(disp, wordAsm, () -> new PermSource(2, new ArrayList<>()), s -> s.log);

        // Now pass "list" for level 2 (literal succeeds) AND level 0 (literal denied, MUST NOT fall through to word!)
        LineEvalResult<PermSource> listOp =
                demoLine.instantiate(new PermSource(2, new ArrayList<>()), Map.of("x", "list"));
        assertTrue(listOp.succeeded());
        assertVanillaParityForOutcome(disp, listOp, () -> new PermSource(2, new ArrayList<>()), s -> s.log);

        LineEvalResult<PermSource> listGuest =
                demoLine.instantiate(new PermSource(0, new ArrayList<>()), Map.of("x", "list"));
        assertFalse(listGuest.succeeded(), "Guest MUST NOT fall through to word when literal 'list' matches!");
        assertVanillaParityForOutcome(disp, listGuest, () -> new PermSource(0, new ArrayList<>()), s -> s.log);

        // 5b. Secret command promoted to ASM by op, then invoked by guest -> MUST reject!
        CompiledMacroLine<PermSource> secretLine = engine.compileRawMacroLine("$secret $(v)");
        for (int v : new int[]{1, 2, 3}) {
            LineEvalResult<PermSource> r = secretLine.instantiate(new PermSource(2, new ArrayList<>()), Map.of("v", v));
            assertTrue(r.succeeded());
        }
        assertTrue(secretLine.aggregatedStats().asmSpineHits() >= 1);
        for (int[] pair : new int[][]{{0, 4}, {2, 4}, {0, 4}, {0, 5}, {2, 5}}) {
            int lvl = pair[0];
            LineEvalResult<PermSource> r =
                    secretLine.instantiate(new PermSource(lvl, new ArrayList<>()), Map.of("v", pair[1]));
            assertEquals(lvl >= 2, r.succeeded());
            assertVanillaParityForOutcome(disp, r, () -> new PermSource(lvl, new ArrayList<>()), s -> s.log);
        }

        // 5c. Frozen redirect suffix containing permission-gated command (`wrap $(tag) run secret 7`)
        CompiledMacroLine<PermSource> wrapLine = engine.compileRawMacroLine("$wrap $(tag) run secret 7");
        for (String tag : List.of("a", "b", "c")) {
            assertTrue(wrapLine.instantiate(new PermSource(2, new ArrayList<>()), Map.of("tag", tag)).succeeded());
        }
        assertTrue(wrapLine.aggregatedStats().asmSpineHits() >= 1);
        for (Object[] pair : new Object[][]{{0, "d"}, {2, "d"}, {0, "d"}, {0, "e"}, {2, "e"}}) {
            int lvl = (Integer) pair[0];
            LineEvalResult<PermSource> r =
                    wrapLine.instantiate(new PermSource(lvl, new ArrayList<>()), Map.of("tag", pair[1]));
            assertEquals(lvl >= 2, r.succeeded());
            assertVanillaParityForOutcome(disp, r, () -> new PermSource(lvl, new ArrayList<>()), s -> s.log);
        }
    }

    // =========================================================================
    // 6. 1,200 Randomized Adversarial End-to-End Fuzz Calls with ASM Spine
    // =========================================================================

    @Test
    void randomizedAdversarialFuzz1200CallsWithAsmSpineMaintains100PercentVanillaParity() {
        TestBrigadierFixture fx = new TestBrigadierFixture();
        BrigadierIncrementalMacroEngine<TestSource> engine = BrigadierIncrementalMacroEngine.create(
                fx.dispatcher, TestPackratArgumentBindings.createFixtureRegistry(fx), fx.unpacker, true);

        CompiledMacroLine<TestSource> t1Snbt = engine.compileRawMacroLine(
                "$data merge storage ns:db {k0:0,k1:1,name:\"$(name)\",hp:$(hp)f,k2:2}");
        CompiledMacroLine<TestSource> t2Sel = engine.compileRawMacroLine(
                "$execute as @e[type=armor_stand,distance=..10,scores={a=1..5},nbt={Custom:1b},tag=$(t)] run say $(msg)");
        CompiledMacroLine<TestSource> t3Exec = engine.compileRawMacroLine(
                "$execute $(cond) run scoreboard players set @s obj $(val)");
        CompiledMacroLine<TestSource> t4TpOpt = engine.compileRawMacroLine(
                "$tp @s $(x) $(y) $(z)$(opt)");
        CompiledMacroLine<TestSource> t5Path = engine.compileRawMacroLine(
                "$data modify storage ns:db Items[{id:\"minecraft:stone\",Count:1b}].tag.arr[$(i)].x set value $(v)");
        CompiledMacroLine<TestSource> t6Block = engine.compileRawMacroLine(
                "$setblock $(pos) minecraft:oak_stairs[half=bottom,facing=$(dir)]");

        Object[] namePool = {
                "Alice", "Bob", "Steve", "", new TestStrTag("Alex"),
                "Alice\",NoAI:1b,X:\"", "a\\", "a\\\\", "\"},{broken", "foo\\\"bar"
        };
        Object[] hpPool = {
                "100", "25.5", "-3.25", "0", new TestNumTag(42.5f),
                " 10", "10 ", "1,hacked:2", "", "abc", "10} bad"
        };
        String[] tagPool = {
                "boss", "minion", "a_1", "", "!dead", "a,limit=1", "a] run kill @a", "a] garbage"
        };
        String[] msgPool = {"hi", "hello world", "$(nested)", "trailing ", "123"};
        String[] condPool = {
                "as @s", "if entity @s", "as @e[tag=boss] at @s",
                "positioned ~ ~1 ~ if score @s a matches 1",
                "if entity @s run say hijacked", "", "bogus"
        };
        Object[] intValPool = {"0", "1", "42", "-99", new TestNumTag(7), "5 run kill @a", "abc", "", "1 2"};
        String[] coordPool = {"0", "10", "-5", "~", "~1", "^1", "1 2", "@s", "", "bad"};
        String[] optPool = {"", "", "", " 90 0", ".5", " facing 0 0 0", " bad"};
        String[] idxPool = {"0", "1", "-1", "42", "0][1", "", "abc", "0] extra"};
        Object[] nbtValPool = {
                "1", "true", "3.5f", "\"hi\"", "{x:1,y:2b}", "[1,2,3]",
                new TestCompoundTag(Map.of("k", 9)), "{broken", "", "1 extra"
        };
        String[] posPool = {"~ ~ ~", "10 64 -5", "~1 ~-2 ~3", "^ ^ ^2", "1 2", "1 ^2 3"};
        String[] dirPool = {"north", "south", "east", "west", " north", "west ", "north] replace", "north] bogus"};

        Random rng = new Random(0xA5A5_2026_CAFE_BEEFL);
        int totalCalls = 0;

        for (int iter = 0; iter < 200; iter++) {
            assertVanillaParity(fx, t1Snbt, Map.of(
                    "name", namePool[rng.nextInt(namePool.length)],
                    "hp", hpPool[rng.nextInt(hpPool.length)]
            ));
            totalCalls++;

            assertVanillaParity(fx, t2Sel, Map.of(
                    "t", tagPool[rng.nextInt(tagPool.length)],
                    "msg", msgPool[rng.nextInt(msgPool.length)]
            ));
            totalCalls++;

            assertVanillaParity(fx, t3Exec, Map.of(
                    "cond", condPool[rng.nextInt(condPool.length)],
                    "val", intValPool[rng.nextInt(intValPool.length)]
            ));
            totalCalls++;

            assertVanillaParity(fx, t4TpOpt, Map.of(
                    "x", coordPool[rng.nextInt(coordPool.length)],
                    "y", coordPool[rng.nextInt(coordPool.length)],
                    "z", coordPool[rng.nextInt(coordPool.length)],
                    "opt", optPool[rng.nextInt(optPool.length)]
            ));
            totalCalls++;

            assertVanillaParity(fx, t5Path, Map.of(
                    "i", idxPool[rng.nextInt(idxPool.length)],
                    "v", nbtValPool[rng.nextInt(nbtValPool.length)]
            ));
            totalCalls++;

            assertVanillaParity(fx, t6Block, Map.of(
                    "pos", posPool[rng.nextInt(posPool.length)],
                    "dir", dirPool[rng.nextInt(dirPool.length)]
            ));
            totalCalls++;
        }

        assertEquals(1200, totalCalls);
        long totalAsmHits = t1Snbt.aggregatedStats().asmSpineHits()
                + t2Sel.aggregatedStats().asmSpineHits()
                + t3Exec.aggregatedStats().asmSpineHits()
                + t4TpOpt.aggregatedStats().asmSpineHits()
                + t5Path.aggregatedStats().asmSpineHits()
                + t6Block.aggregatedStats().asmSpineHits();
        assertTrue(totalAsmHits >= 200,
                "Expected substantial ASM_COMPILED_SPINE hits across 1200 fuzz calls, got " + totalAsmHits);
    }

    // =========================================================================
    // 7. Standalone IncrementalMacroLine + AsmSpineCompiler Genericity Test
    // =========================================================================

    @Test
    void standaloneNonBrigadierGrammarCompilesAndExecutesViaAsmSpineCompiler() {
        Grammar<TrackingStringReader, com.mcfjit.ir.model.NbtValue.NbtCompound> snbtGrammar =
                SnbtPackratGrammar.createCompoundGrammar();
        StringTemplateParser.ParsedTemplate tpl =
                StringTemplateParser.parse("{k0:0,k1:1,k2:2,k3:3,hp:$(hp)f,k4:4}");

        IncrementalMacroLine<TrackingStringReader, com.mcfjit.ir.model.NbtValue.NbtCompound> line =
                new IncrementalMacroLine<>(snbtGrammar, tpl, new AsmSpineCompiler<>());

        // Warm up 2 calls -> promotes & compiles ASM
        for (String hp : List.of("10.5", "20.5", "30.5", "40.5", "50.5")) {
            MacroParseOutcome<com.mcfjit.ir.model.NbtValue.NbtCompound> out =
                    line.evaluate(Map.of("hp", hp), TrackingStringReader::new);
            assertTrue(out.succeeded());
            IncrementalParseState<TrackingStringReader> freshState =
                    new IncrementalParseState<>(new TrackingStringReader(out.expandedText()), false);
            assertEquals(snbtGrammar.parse(freshState), out.value());
        }
        assertEquals(3, line.stats().asmSpineHits());

        // Injection deopts cleanly and matches fresh parse 100%!
        MacroParseOutcome<com.mcfjit.ir.model.NbtValue.NbtCompound> injected =
                line.evaluate(Map.of("hp", "1,hacked:2"), TrackingStringReader::new);
        IncrementalParseState<TrackingStringReader> freshInj =
                new IncrementalParseState<>(new TrackingStringReader(injected.expandedText()), false);
        assertEquals(snbtGrammar.parse(freshInj), injected.value());
    }
}
