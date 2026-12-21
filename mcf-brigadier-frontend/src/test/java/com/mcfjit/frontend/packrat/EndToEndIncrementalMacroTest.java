package com.mcfjit.frontend.packrat;

import com.mcfjit.frontend.ArgSpanKind;
import com.mcfjit.frontend.McArgUnpacker;
import com.mcfjit.frontend.TestBrigadierFixture;
import com.mcfjit.frontend.TestBrigadierFixture.TestCompoundTag;
import com.mcfjit.frontend.TestBrigadierFixture.TestNumTag;
import com.mcfjit.frontend.TestBrigadierFixture.TestSource;
import com.mcfjit.frontend.TestBrigadierFixture.TestStrTag;
import com.mcfjit.frontend.packrat.BrigadierIncrementalMacroEngine.CompiledMacroFunction;
import com.mcfjit.frontend.packrat.BrigadierIncrementalMacroEngine.CompiledMacroLine;
import com.mcfjit.frontend.packrat.BrigadierIncrementalMacroEngine.LineEvalResult;
import com.mcfjit.frontend.packrat.brigadier.ArgumentGrammarRegistry;
import com.mcfjit.frontend.packrat.brigadier.CommandTrackedInput;
import com.mcfjit.frontend.packrat.brigadier.ParsedChainResult;
import com.mcfjit.frontend.packrat.brigadier.ProjectedCommandGrammar;
import com.mcfjit.frontend.packrat.core.ParseResult;
import com.mcfjit.frontend.packrat.macro.ExecutionTier;
import com.mcfjit.frontend.packrat.macro.MacroLineStats;
import com.mcfjit.frontend.template.StringTemplateParser;
import com.mcfjit.ir.model.BlockMatcher;
import com.mcfjit.ir.model.CompiledPath;
import com.mcfjit.ir.model.CoordExpr;
import com.mcfjit.ir.model.NbtValue;
import com.mcfjit.ir.model.ResourceId;
import com.mcfjit.ir.model.RotExpr;
import com.mcfjit.ir.model.ScoreArithKind;
import com.mcfjit.ir.model.ScoreHolder;
import com.mcfjit.ir.model.ScoreRange;
import com.mcfjit.ir.model.SelectorPlan;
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

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Random;
import java.util.function.Function;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.*;

/**
 * End-to-end Vanilla differential parity, sub-argument incremental reuse, adversarial injection,
 * permission isolation, black-box modded argument, atomic multi-line function, 600-call randomized
 * fuzzing, and 4-workload microbenchmark verification suite for
 * {@link BrigadierIncrementalMacroEngine}.
 */
class EndToEndIncrementalMacroTest {

    // =========================================================================
    // Strict Vanilla Differential Oracle Helpers
    // =========================================================================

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
        assertNotNull(eval.expandedText());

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
        assertNotNull(expanded, "Expanded text must be non-null when comparing against Vanilla");

        S vanillaParseSrc = freshSourceFactory.get();
        ContextChain<S> vanillaChain = vanillaParse(dispatcher, expanded, vanillaParseSrc);

        // (1) Identical succeeded / failed status
        assertEquals(
                vanillaChain != null,
                eval.succeeded(),
                "Vanilla vs Packrat succeeded status mismatch for expanded command: [" + expanded + "]"
        );

        if (vanillaChain != null) {
            S vanillaExecSrc = freshSourceFactory.get();
            S packratExecSrc = freshSourceFactory.get();

            int vanillaRet;
            CommandSyntaxException vanillaEx = null;
            try {
                vanillaRet = vanillaChain.executeAll(vanillaExecSrc, (c, ok, res) -> {});
            } catch (CommandSyntaxException ex) {
                vanillaRet = Integer.MIN_VALUE;
                vanillaEx = ex;
            }

            int packratRet;
            CommandSyntaxException packratEx = null;
            try {
                packratRet = eval.chain().executeAll(packratExecSrc, (c, ok, res) -> {});
            } catch (CommandSyntaxException ex) {
                packratRet = Integer.MIN_VALUE;
                packratEx = ex;
            }

            // (2) Identical executeAll() return value (and exception status)
            assertEquals(vanillaEx != null, packratEx != null,
                    "Execution exception mismatch for: [" + expanded + "]");
            assertEquals(vanillaRet, packratRet,
                    "executeAll() return value mismatch for: [" + expanded + "]");

            // (3) Identical src.log execution trace
            assertEquals(logExtractor.apply(vanillaExecSrc), logExtractor.apply(packratExecSrc),
                    "Execution trace log mismatch for: [" + expanded + "]");
        }
    }

    private static BrigadierIncrementalMacroEngine<TestSource> createBoundEngine(TestBrigadierFixture fx) {
        return BrigadierIncrementalMacroEngine.create(
                fx.dispatcher,
                TestPackratArgumentBindings.createFixtureRegistry(fx),
                fx.unpacker
        );
    }

    private static String buildFiftyKeySnbtTemplate() {
        StringBuilder sb = new StringBuilder("$data merge storage ns:db {");
        for (int k = 0; k < 50; k++) {
            if (k > 0) sb.append(',');
            if (k == 25) {
                sb.append("hp:$(hp)f,");
            }
            sb.append('k').append(k).append(':').append(k);
        }
        sb.append('}');
        return sb.toString();
    }

    // =========================================================================
    // 1. Sub-Argument Incremental Macros (SNBT, Selector, NBT Path, BlockState)
    // =========================================================================

    @Test
    void subArgumentIncrementalSnbt50KeysSlashesRuleExecutionsWithExactVanillaParity() {
        TestBrigadierFixture fx = new TestBrigadierFixture();
        BrigadierIncrementalMacroEngine<TestSource> engine = createBoundEngine(fx);
        assertSame(fx.unpacker, engine.unpacker());
        assertEquals(CommandTrackedInput.DEFAULT_MAX_REDIRECT_DEPTH, engine.maxRedirectDepth());
        assertNotNull(engine.projectedGrammar());

        CompiledMacroLine<TestSource> line = engine.compileRawMacroLine(buildFiftyKeySnbtTemplate());

        // Tier 0: Cold initial parse
        LineEvalResult<TestSource> r0 = assertVanillaParity(fx, line, Map.of("hp", new TestNumTag(100.5f)));
        assertTrue(r0.succeeded());
        assertEquals(ExecutionTier.INITIAL_FULL_PARSE, r0.tier());
        int initialRuleExecs = r0.stats().ruleExecutions();

        // Exact cache hit
        LineEvalResult<TestSource> rExact = assertVanillaParity(fx, line, Map.of("hp", new TestNumTag(100.5f)));
        assertTrue(rExact.succeeded());
        assertEquals(ExecutionTier.EXACT_CACHE_HIT, rExact.tier());
        assertEquals(0, rExact.stats().ruleExecutions());

        // Tier 2 -> Tier 3 ASM Spine across changing hp values
        String[] hpValues = {"250.25", "0.0", "9999.75", "-12.5", "42"};
        for (int i = 0; i < hpValues.length; i++) {
            String hp = hpValues[i];
            LineEvalResult<TestSource> r = assertVanillaParity(fx, line, Map.of("hp", hp));
            assertTrue(r.succeeded());
            if (i == 0) {
                assertEquals(ExecutionTier.FRONTIER_SPINE_FAST_PATH, r.tier());
                int frontierRuleExecs = r.stats().ruleExecutions();
                assertTrue(frontierRuleExecs * 5 < initialRuleExecs,
                        "Expected >5x rule reduction on 50-key SNBT edit: frontier="
                                + frontierRuleExecs + " vs initial=" + initialRuleExecs);
                assertTrue(r.stats().crossEditReuseHits() >= 49,
                        "Expected >=49 cross-edit reuse hits for untouched keys, got " + r.stats());
            } else {
                assertEquals(ExecutionTier.ASM_COMPILED_SPINE, r.tier());
                assertEquals(0, r.stats().ruleExecutions());
            }
        }

        // Verify statsFor & aggregatedStats
        TestSource probe = new TestSource("probe", new ArrayList<>());
        MacroLineStats stats = line.statsFor(probe);
        assertEquals(1, stats.fullInitialParses());
        assertEquals(1, stats.exactCacheHits());
        assertEquals(1, stats.frontierSeededParses());
        assertEquals(hpValues.length - 1, stats.asmSpineHits());
        assertEquals(stats, line.aggregatedStats());
    }

    @Test
    void subArgumentIncrementalRichSelectorNbtPathAndBlockState() {
        TestBrigadierFixture fx = new TestBrigadierFixture();
        BrigadierIncrementalMacroEngine<TestSource> engine = createBoundEngine(fx);

        // 1b. Rich EntitySelector
        CompiledMacroLine<TestSource> selectorLine = engine.compileRawMacroLine(
                "$execute as @e[type=armor_stand,distance=..10,scores={a=1..5,b=10},nbt={Custom:1b,Pos:[1d,2d,3d]},tag=$(t)] run say hi"
        );
        LineEvalResult<TestSource> s0 = assertVanillaParity(fx, selectorLine, Map.of("t", new TestStrTag("boss")));
        assertTrue(s0.succeeded());
        assertEquals(ExecutionTier.INITIAL_FULL_PARSE, s0.tier());
        int selInitialExecs = s0.stats().ruleExecutions();

        List<String> tags = List.of("minion", "elite_guard", "phase_2", "boss_alpha");
        for (int i = 0; i < tags.size(); i++) {
            LineEvalResult<TestSource> sr = assertVanillaParity(fx, selectorLine, Map.of("t", tags.get(i)));
            assertTrue(sr.succeeded());
            if (i == 0) {
                assertEquals(ExecutionTier.FRONTIER_SPINE_FAST_PATH, sr.tier());
                assertTrue(sr.stats().crossEditReuseHits() >= 1,
                        "Expected >=1 cross-edit reuse hit (frozen `run say hi` tail) on rich selector, got " + sr.stats());
                assertTrue(sr.stats().ruleExecutions() < selInitialExecs,
                        "Expected rule reduction on rich selector: "
                                + sr.stats().ruleExecutions() + " vs " + selInitialExecs);
            } else {
                assertEquals(ExecutionTier.ASM_COMPILED_SPINE, sr.tier());
                assertEquals(0, sr.stats().ruleExecutions());
            }
        }

        // 1c. Long NBT path (with 2 variables exercising Tier 1 partial reuse and Tier 3 ASM spine)
        CompiledMacroLine<TestSource> pathLine = engine.compileRawMacroLine(
                "$data modify storage ns:db Items[{id:\"minecraft:stone\",Count:1b}].tag.arr[$(i)].x set value $(v)"
        );
        LineEvalResult<TestSource> p0 = assertVanillaParity(fx, pathLine, Map.of("i", 0, "v", "{a:1,b:2}"));
        assertTrue(p0.succeeded());
        int pathInitialExecs = p0.stats().ruleExecutions();

        // Change ONLY $(i) -> Tier 1 reuses both static segments AND unchanged $(v) SNBT compound!
        LineEvalResult<TestSource> p1 = assertVanillaParity(fx, pathLine, Map.of("i", 7, "v", "{a:1,b:2}"));
        assertTrue(p1.succeeded());
        assertEquals(ExecutionTier.INCREMENTAL_EDIT_SHIFT, p1.tier());
        assertTrue(p1.stats().crossEditReuseHits() >= 1,
                "Expected >=1 reuse hit on Tier 1 NBT path edit (unchanged $(v) compound), got " + p1.stats());
        assertTrue(p1.stats().ruleExecutions() < pathInitialExecs);

        // Change BOTH $(i) and $(v) -> promoted Tier 3 ASM spine (or Tier 2 frontier if shape differs)
        LineEvalResult<TestSource> p2 = assertVanillaParity(fx, pathLine,
                Map.of("i", 42, "v", new TestCompoundTag(Map.of("x", 10, "y", 20))));
        assertTrue(p2.succeeded());
        assertTrue(p2.tier() == ExecutionTier.ASM_COMPILED_SPINE || p2.tier() == ExecutionTier.FRONTIER_SPINE_FAST_PATH);
        assertTrue(p2.stats().ruleExecutions() < pathInitialExecs);

        // 1d. BlockState (opaque blockstate with frozen `~ ~ ~` coords)
        CompiledMacroLine<TestSource> blockLine = engine.compileRawMacroLine(
                "$setblock ~ ~ ~ minecraft:oak_stairs[half=bottom,shape=straight,waterlogged=false,facing=$(dir)]"
        );
        LineEvalResult<TestSource> b0 = assertVanillaParity(fx, blockLine, Map.of("dir", "north"));
        assertTrue(b0.succeeded());
        int blockInitialExecs = b0.stats().ruleExecutions();

        List<String> dirs = List.of("south", "east", "west");
        for (int i = 0; i < dirs.size(); i++) {
            LineEvalResult<TestSource> br = assertVanillaParity(fx, blockLine, Map.of("dir", dirs.get(i)));
            assertTrue(br.succeeded());
            if (i == 0) {
                assertEquals(ExecutionTier.FRONTIER_SPINE_FAST_PATH, br.tier());
                assertTrue(br.stats().crossEditReuseHits() >= 1,
                        "Expected >=1 reuse hit (frozen coords) on BlockState edit, got " + br.stats());
                assertTrue(br.stats().ruleExecutions() < blockInitialExecs);
            } else {
                assertEquals(ExecutionTier.ASM_COMPILED_SPINE, br.tier());
                assertEquals(0, br.stats().ruleExecutions());
            }
        }
    }

    // =========================================================================
    // 2. Dynamic `execute` Prefix + Static Suffix O(1) Reuse
    // =========================================================================

    @Test
    void dynamicExecutePrefixReusesStaticSuffixWith100PercentVanillaParity() {
        TestBrigadierFixture fx = new TestBrigadierFixture();
        BrigadierIncrementalMacroEngine<TestSource> engine = createBoundEngine(fx);

        CompiledMacroLine<TestSource> line = engine.compileRawMacroLine(
                "$execute $(cond) run scoreboard players set @s obj 42"
        );

        // Warm up with a valid condition so static suffix `run scoreboard players set @s obj 42` enters frontier
        LineEvalResult<TestSource> r0 = assertVanillaParity(fx, line, Map.of("cond", "if entity @s"));
        assertTrue(r0.succeeded());

        List<String> conditions = List.of(
                "",
                "if entity @s",
                "as @e[tag=boss] at @s if score @s a matches 1",
                "if entity @s run say hijacked",
                "positioned ~ ~1 ~ if block 0 64 0 minecraft:stone",
                "as @s",
                "if entity @s run say hijacked",
                "",
                "if entity @s"
        );

        for (String cond : conditions) {
            LineEvalResult<TestSource> res = assertVanillaParity(fx, line, Map.of("cond", cond));
            if (cond.isEmpty()) {
                // "execute  run ..." has double space -> fails identically to Vanilla!
                assertFalse(res.succeeded());
            } else {
                assertTrue(res.succeeded(), "Expected valid execute command for cond=" + cond);
                if (!cond.contains("run ")) {
                    assertTrue(res.tier() == ExecutionTier.ASM_COMPILED_SPINE
                                    || res.stats().crossEditReuseHits() >= 1,
                            "Expected O(1) reuse or ASM_COMPILED_SPINE of static suffix `run scoreboard players set @s obj 42` for cond=" + cond);
                }
            }
        }
    }

    // =========================================================================
    // 3. Ambiguous, Polymorphic, Optional-Suffix, Cross-Token, Mid-Keyword & Eval
    // =========================================================================

    @Test
    void polymorphicCrossTokenOptionalSuffixMidKeywordAndEvalMacrosMatchVanilla() {
        TestBrigadierFixture fx = new TestBrigadierFixture();
        BrigadierIncrementalMacroEngine<TestSource> engine = createBoundEngine(fx);

        // 3a. Polymorphic $tp @s $(dest)
        CompiledMacroLine<TestSource> tpDest = engine.compileRawMacroLine("$tp @s $(dest)");
        for (String dest : List.of("@s", "10 64 -5", "~1 ~2 ~3", "@e[tag=boss]", "^ ^1 ^-2", "10 64 -5", "@s", "bad!dest")) {
            assertVanillaParity(fx, tpDest, Map.of("dest", dest));
        }

        // 3b. Cross-token boundary shift $tp @s $(xy) $(z)
        CompiledMacroLine<TestSource> tpCross = engine.compileRawMacroLine("$tp @s $(xy) $(z)");
        assertTrue(assertVanillaParity(fx, tpCross, Map.of("xy", "1 2", "z", "3")).succeeded());
        assertTrue(assertVanillaParity(fx, tpCross, Map.of("xy", "10", "z", "20 30")).succeeded());
        assertTrue(assertVanillaParity(fx, tpCross, Map.of("xy", "~1 ~2", "z", "~3")).succeeded());
        assertTrue(assertVanillaParity(fx, tpCross, Map.of("xy", "~10", "z", "~20 ~30")).succeeded());
        assertFalse(assertVanillaParity(fx, tpCross, Map.of("xy", "1", "z", "2")).succeeded());
        assertTrue(assertVanillaParity(fx, tpCross, Map.of("xy", "1 2", "z", "3")).succeeded());

        // 3c. Optional suffix $tp @s $(x) $(y) $(z)$(opt_rot)
        CompiledMacroLine<TestSource> tpOpt = engine.compileRawMacroLine("$tp @s $(x) $(y) $(z)$(opt_rot)");
        for (String opt : List.of("", " 90 0", " facing 0 0 0", " facing entity @p eyes", " ~45 ~-10", "", " 90 0", " bad_suffix")) {
            assertVanillaParity(fx, tpOpt, Map.of("x", "1", "y", "64", "z", "-5", "opt_rot", opt));
        }

        // 3d. Dynamic literal branch $scoreboard players $(op) @s obj $(val)
        CompiledMacroLine<TestSource> sbOp = engine.compileRawMacroLine("$scoreboard players $(op) @s obj $(val)");
        for (String op : List.of("set", "add", "remove", "bogus", "set", "add", "remove")) {
            LineEvalResult<TestSource> r = assertVanillaParity(fx, sbOp, Map.of("op", op, "val", 17));
            assertEquals(!op.equals("bogus"), r.succeeded());
        }

        // 3e. Mid-keyword macro $scoreboard players $(prefix)et @s obj $(val)
        CompiledMacroLine<TestSource> midKw = engine.compileRawMacroLine("$scoreboard players $(prefix)et @s obj $(val)");
        assertTrue(assertVanillaParity(fx, midKw, Map.of("prefix", "s", "val", 42)).succeeded());
        assertFalse(assertVanillaParity(fx, midKw, Map.of("prefix", "g", "val", 42)).succeeded());
        assertFalse(assertVanillaParity(fx, midKw, Map.of("prefix", "res", "val", 42)).succeeded());
        assertTrue(assertVanillaParity(fx, midKw, Map.of("prefix", "s", "val", 99)).succeeded());

        // 3f. Full eval macro: compileRawMacroLine("$$(full_cmd)") and compileLine("$(full_cmd)")
        CompiledMacroLine<TestSource> evalRaw = engine.compileRawMacroLine("$$(full_cmd)");
        CompiledMacroLine<TestSource> evalBody = engine.compileLine("$(full_cmd)");
        for (String fullCmd : List.of(
                "say hello",
                "kill @s",
                "tp @s 1 2 3",
                "not_a_cmd",
                "execute as @e[tag=boss] run scoreboard players set @s obj 7",
                "",
                "say hello again"
        )) {
            assertVanillaParity(fx, evalRaw, Map.of("full_cmd", fullCmd));
            assertVanillaParity(fx, evalBody, Map.of("full_cmd", fullCmd));
        }

        // Also check leading space after `$` (`$ $(full_cmd)`) matches Vanilla (leading space rejected!)
        CompiledMacroLine<TestSource> evalLeadingSpace = engine.compileRawMacroLine("$ $(full_cmd)");
        LineEvalResult<TestSource> ls = assertVanillaParity(fx, evalLeadingSpace, Map.of("full_cmd", "say hello"));
        assertFalse(ls.succeeded(), "Leading space command ' say hello' must fail identically to Vanilla");
    }

    // =========================================================================
    // 4. Adversarial Injection, Literal Shadowing, Double-Expansion & Permissions
    // =========================================================================

    @Test
    void adversarialInjectionsAndDoubleExpansionMatchVanilla100Percent() {
        TestBrigadierFixture fx = new TestBrigadierFixture();
        BrigadierIncrementalMacroEngine<TestSource> engine = createBoundEngine(fx);

        // 4a. Quote breakout inside SNBT
        CompiledMacroLine<TestSource> snbtQuote = engine.compileRawMacroLine(
                "$data merge storage ns:db {k0:1,name:\"$(name)\",k1:2}"
        );
        for (String name : List.of(
                "Alice",
                "Alice\",NoAI:1b,X:\"",
                "a\\",
                "a\\\\",
                "\"},{broken",
                "Bob\",k1:999,extra:\"",
                "Alice"
        )) {
            assertVanillaParity(fx, snbtQuote, Map.of("name", name));
        }

        // 4b. Selector breakout
        CompiledMacroLine<TestSource> selBreakout = engine.compileRawMacroLine(
                "$execute as @e[type=armor_stand,tag=$(t)] run say hi"
        );
        for (String t : List.of("boss", "a] run kill @a", "a] run say hijacked", "minion", "a]")) {
            assertVanillaParity(fx, selBreakout, Map.of("t", t));
        }

        // 4c. Command injection on numeric arg
        CompiledMacroLine<TestSource> cmdInject = engine.compileRawMacroLine(
                "$scoreboard players set @s obj $(v)"
        );
        for (String v : List.of("10", "5 run kill @a", "42", "5 extra", "999999999999999", "-7")) {
            assertVanillaParity(fx, cmdInject, Map.of("v", v));
        }

        // 4d. Double macro expansion (MUST NEVER re-expand substituted $(nested)!)
        CompiledMacroLine<TestSource> sayMacro = engine.compileRawMacroLine("$say $(cmd)");
        LineEvalResult<TestSource> dbl1 = assertVanillaParity(
                fx, sayMacro, Map.of("cmd", "$(nested)", "nested", "SHOULD_NOT_EXPAND")
        );
        assertTrue(dbl1.succeeded());
        assertEquals("say $(nested)", dbl1.expandedText());

        CompiledMacroLine<TestSource> sayEscaped = engine.compileRawMacroLine("$say $$(cmd)");
        LineEvalResult<TestSource> dbl2 = assertVanillaParity(
                fx, sayEscaped, Map.of("cmd", "$(nested)", "nested", "SHOULD_NOT_EXPAND")
        );
        assertTrue(dbl2.succeeded());
        assertEquals("say $$(nested)", dbl2.expandedText());

        CompiledMacroLine<TestSource> scalarQuoted = engine.compileRawMacroLine(
                "$scalar_test 1 2 3.0 4.0 true ok \"$(cmd)\""
        );
        LineEvalResult<TestSource> dbl3 = assertVanillaParity(
                fx, scalarQuoted, Map.of("cmd", "$(nested)", "nested", "SHOULD_NOT_EXPAND")
        );
        assertTrue(dbl3.succeeded());
        assertEquals("scalar_test 1 2 3.0 4.0 true ok \"$(nested)\"", dbl3.expandedText());

        // Missing variable fails closed with missingVariable == true
        LineEvalResult<TestSource> missing = sayMacro.instantiate(new TestSource("runner", new ArrayList<>()), Map.of());
        assertFalse(missing.succeeded());
        assertTrue(missing.missingVariable());
        assertNull(missing.chain());
        assertNull(missing.expandedText());
    }

    @Test
    void literalShadowingAndPermissionIsolationEvenWithCoarseNullPermissionKey() {
        final class PermSource {
            final int permLevel;
            final List<String> log;

            PermSource(int permLevel, List<String> log) {
                this.permLevel = permLevel;
                this.log = log;
            }
        }

        CommandDispatcher<PermSource> disp = new CommandDispatcher<>();
        disp.register(LiteralArgumentBuilder.<PermSource>literal("demo")
                .then(LiteralArgumentBuilder.<PermSource>literal("list")
                        .requires(s -> s.permLevel >= 2)
                        .executes(c -> {
                            c.getSource().log.add("demo:literal:list");
                            return 10;
                        }))
                .then(RequiredArgumentBuilder.<PermSource, String>argument("word", StringArgumentType.word())
                        .executes(c -> {
                            c.getSource().log.add("demo:word:" + StringArgumentType.getString(c, "word"));
                            return 20;
                        })));

        disp.register(LiteralArgumentBuilder.<PermSource>literal("demo_greedy")
                .then(LiteralArgumentBuilder.<PermSource>literal("list")
                        .executes(c -> {
                            c.getSource().log.add("greedy:lit:list");
                            return 30;
                        }))
                .then(RequiredArgumentBuilder.<PermSource, String>argument("msg", StringArgumentType.greedyString())
                        .executes(c -> {
                            c.getSource().log.add("greedy:arg:" + StringArgumentType.getString(c, "msg"));
                            return 40;
                        })));

        disp.register(LiteralArgumentBuilder.<PermSource>literal("secret")
                .requires(s -> s.permLevel >= 2)
                .then(RequiredArgumentBuilder.<PermSource, Integer>argument("v", IntegerArgumentType.integer())
                        .executes(c -> {
                            int v = IntegerArgumentType.getInteger(c, "v");
                            c.getSource().log.add("secret:" + v);
                            return v;
                        })));

        disp.register(LiteralArgumentBuilder.<PermSource>literal("sudo")
                .requires(s -> s.permLevel >= 2)
                .redirect(disp.getRoot(), CommandContext::getSource));

        disp.register(LiteralArgumentBuilder.<PermSource>literal("ping")
                .then(RequiredArgumentBuilder.<PermSource, Integer>argument("n", IntegerArgumentType.integer())
                        .executes(c -> {
                            int n = IntegerArgumentType.getInteger(c, "n");
                            c.getSource().log.add("ping:" + n);
                            return n;
                        })));

        // Sibling arg branch where higher-privilege branch precedes lower-privilege branch
        disp.register(LiteralArgumentBuilder.<PermSource>literal("ambig_perm")
                .then(RequiredArgumentBuilder.<PermSource, Integer>argument("op_int", IntegerArgumentType.integer())
                        .requires(s -> s.permLevel >= 2)
                        .executes(c -> {
                            int n = IntegerArgumentType.getInteger(c, "op_int");
                            c.getSource().log.add("ambig:op_int:" + n);
                            return 100 + n;
                        }))
                .then(RequiredArgumentBuilder.<PermSource, String>argument("guest_word", StringArgumentType.word())
                        .executes(c -> {
                            String w = StringArgumentType.getString(c, "guest_word");
                            c.getSource().log.add("ambig:guest_word:" + w);
                            return 200;
                        })));

        disp.register(LiteralArgumentBuilder.<PermSource>literal("wrap")
                .then(RequiredArgumentBuilder.<PermSource, String>argument("tag", StringArgumentType.word())
                        .then(LiteralArgumentBuilder.<PermSource>literal("run")
                                .redirect(disp.getRoot(), CommandContext::getSource))));

        // Test BOTH (A) coarse default permissionCacheKey == null AND (B) fine-grained permLevel key!
        TestBrigadierFixture fx = new TestBrigadierFixture();
        McArgUnpacker coarseUnpacker = fx.unpacker; // default permissionCacheKey(source) returns null!
        McArgUnpacker fineUnpacker = new DelegatingUnpackerWithPermKey(fx.unpacker,
                src -> src instanceof PermSource ps ? ps.permLevel : null);

        for (McArgUnpacker unpacker : List.of(coarseUnpacker, fineUnpacker)) {
            BrigadierIncrementalMacroEngine<PermSource> engine =
                    BrigadierIncrementalMacroEngine.create(disp, unpacker);

            CompiledMacroLine<PermSource> demoLine = engine.compileRawMacroLine("$demo $(x)");
            CompiledMacroLine<PermSource> demoGreedy = engine.compileRawMacroLine("$demo_greedy $(x)");
            CompiledMacroLine<PermSource> secretLine = engine.compileRawMacroLine("$secret $(v)");
            CompiledMacroLine<PermSource> sudoLine = engine.compileRawMacroLine("$sudo ping $(n)");
            CompiledMacroLine<PermSource> ambigPerm = engine.compileRawMacroLine("$ambig_perm $(v)");
            CompiledMacroLine<PermSource> wrapSecret = engine.compileRawMacroLine("$wrap $(tag) run secret 7");

            // Literal shadowing: demo_greedy
            for (String x : List.of("list", "list extra", "other extra", "list", "listing", "")) {
                LineEvalResult<PermSource> res = demoGreedy.instantiate(new PermSource(2, new ArrayList<>()), Map.of("x", x));
                assertVanillaParityForOutcome(disp, res, () -> new PermSource(2, new ArrayList<>()), s -> s.log);
            }

            // Interleave level 2 (op) and level 0 (guest) in BOTH orders (op->guest AND guest->op)
            // with BOTH identical and changing args!
            int[] levels = {2, 0, 0, 2, 2, 0, 2, 0};
            String[] demoArgs = {"list", "list", "other", "other", "list", "list", "other", "list"};
            for (int i = 0; i < levels.length; i++) {
                int lvl = levels[i];
                LineEvalResult<PermSource> res = demoLine.instantiate(
                        new PermSource(lvl, new ArrayList<>()), Map.of("x", demoArgs[i]));
                assertVanillaParityForOutcome(disp, res, () -> new PermSource(lvl, new ArrayList<>()), s -> s.log);
            }

            // secret $(v): op first then guest same arg; guest first then op same arg; changing args!
            int[][] secretSeq = {{2, 7}, {0, 7}, {0, 8}, {2, 8}, {2, 8}, {0, 8}, {0, 9}, {2, 9}};
            for (int[] pair : secretSeq) {
                int lvl = pair[0];
                int v = pair[1];
                LineEvalResult<PermSource> res = secretLine.instantiate(
                        new PermSource(lvl, new ArrayList<>()), Map.of("v", v));
                assertVanillaParityForOutcome(disp, res, () -> new PermSource(lvl, new ArrayList<>()), s -> s.log);
                assertEquals(lvl >= 2, res.succeeded());
            }

            // sudo ping $(n): modifier stage requires level 2
            int[][] sudoSeq = {{0, 3}, {2, 3}, {0, 3}, {2, 5}, {0, 5}, {2, 5}};
            for (int[] pair : sudoSeq) {
                int lvl = pair[0];
                int n = pair[1];
                LineEvalResult<PermSource> res = sudoLine.instantiate(
                        new PermSource(lvl, new ArrayList<>()), Map.of("n", n));
                assertVanillaParityForOutcome(disp, res, () -> new PermSource(lvl, new ArrayList<>()), s -> s.log);
                assertEquals(lvl >= 2, res.succeeded());
            }

            // ambig_perm $(v): guest first (tainted fallback to word), then op same arg (MUST get op_int!)
            int[][] ambigSeq = {{0, 42}, {2, 42}, {0, 42}, {2, 99}, {0, 99}, {0, 100}, {2, 100}};
            for (int[] pair : ambigSeq) {
                int lvl = pair[0];
                int v = pair[1];
                LineEvalResult<PermSource> res = ambigPerm.instantiate(
                        new PermSource(lvl, new ArrayList<>()), Map.of("v", v));
                assertVanillaParityForOutcome(disp, res, () -> new PermSource(lvl, new ArrayList<>()), s -> s.log);
                assertTrue(res.succeeded());
            }

            // wrap $(tag) run secret 7: static suffix `run secret 7` cached in frontier by op -> MUST still fail for guest!
            Object[][] wrapSeq = {{2, "a"}, {0, "b"}, {2, "c"}, {0, "c"}, {0, "d"}, {2, "d"}};
            for (Object[] pair : wrapSeq) {
                int lvl = (Integer) pair[0];
                String tag = (String) pair[1];
                LineEvalResult<PermSource> res = wrapSecret.instantiate(
                        new PermSource(lvl, new ArrayList<>()), Map.of("tag", tag));
                assertVanillaParityForOutcome(disp, res, () -> new PermSource(lvl, new ArrayList<>()), s -> s.log);
                assertEquals(lvl >= 2, res.succeeded());
            }

            if (unpacker == fineUnpacker) {
                assertEquals(2, secretLine.activeScopeCount());
            } else {
                assertEquals(1, secretLine.activeScopeCount());
            }
        }
    }

    // =========================================================================
    // 5. Black-Box Mod ArgumentType (TestUnknownModArg) — 0 Extra Parse Calls!
    // =========================================================================

    @Test
    void blackBoxModArgumentReusedWithZeroAdditionalParseCallsWhenOnlySiblingChanges() {
        TestBrigadierFixture fx = new TestBrigadierFixture();
        BrigadierIncrementalMacroEngine<TestSource> engine = createBoundEngine(fx);

        CompiledMacroLine<TestSource> modLine = engine.compileRawMacroLine("$modcmd $(custom) $(val)");
        fx.unknownModArg.parseCalls.set(0);

        // Call 0: initial parse invokes TestUnknownModArg exactly once
        TestSource src = new TestSource("runner", new ArrayList<>());
        int before0 = fx.unknownModArg.parseCalls.get();
        LineEvalResult<TestSource> r0 = modLine.instantiate(src, Map.of("custom", "flux_capacitor", "val", 10));
        int after0 = fx.unknownModArg.parseCalls.get();
        assertTrue(r0.succeeded());
        assertEquals(1, after0 - before0, "Initial parse must call TestUnknownModArg once");
        assertVanillaParityForOutcome(fx.dispatcher, r0, () -> new TestSource("runner", new ArrayList<>()), s -> s.log);

        // Calls 1..4: change ONLY $(val) while $(custom) stays constant -> 0 additional parseCalls!
        int[] vals = {20, -5, 999, 0};
        for (int i = 0; i < vals.length; i++) {
            int val = vals[i];
            int before = fx.unknownModArg.parseCalls.get();
            LineEvalResult<TestSource> r = modLine.instantiate(src, Map.of("custom", "flux_capacitor", "val", val));
            int after = fx.unknownModArg.parseCalls.get();
            assertTrue(r.succeeded());
            assertEquals(i == 0 ? ExecutionTier.INCREMENTAL_EDIT_SHIFT : ExecutionTier.ASM_COMPILED_SPINE, r.tier());
            assertEquals(0, after - before,
                    "Changing ONLY $(val) MUST invoke TestUnknownModArg 0 additional times (val=" + val + ")");
            assertVanillaParityForOutcome(fx.dispatcher, r, () -> new TestSource("runner", new ArrayList<>()), s -> s.log);
        }

        // Changing $(custom) invokes TestUnknownModArg once and stays 100% Vanilla-equivalent
        int beforeChange = fx.unknownModArg.parseCalls.get();
        LineEvalResult<TestSource> rChanged = modLine.instantiate(src, Map.of("custom", "quantum_core", "val", 42));
        int afterChange = fx.unknownModArg.parseCalls.get();
        assertTrue(rChanged.succeeded());
        assertEquals(1, afterChange - beforeChange, "Changing $(custom) must re-parse TestUnknownModArg once");
        assertVanillaParityForOutcome(fx.dispatcher, rChanged, () -> new TestSource("runner", new ArrayList<>()), s -> s.log);

        // Also verify unregistered TestPredicateArg works end-to-end via OpaqueArgumentRule!
        CompiledMacroLine<TestSource> predLine = engine.compileRawMacroLine(
                "$execute if predicate {\"condition\":\"minecraft:weather_check\"} run scoreboard players set @s obj $(v)"
        );
        LineEvalResult<TestSource> pr0 = assertVanillaParity(fx, predLine, Map.of("v", 1));
        assertTrue(pr0.succeeded());
        LineEvalResult<TestSource> pr1 = assertVanillaParity(fx, predLine, Map.of("v", 2));
        assertTrue(pr1.succeeded());
        assertTrue(pr1.stats().crossEditReuseHits() >= 1);
    }

    // =========================================================================
    // 6. Atomic Multi-Line CompiledMacroFunction (All-or-Nothing Semantics)
    // =========================================================================

    @Test
    void compiledMacroFunctionEnforcesExactVanillaAtomicAllOrNothingSemantics() throws CommandSyntaxException {
        TestBrigadierFixture fx = new TestBrigadierFixture();
        BrigadierIncrementalMacroEngine<TestSource> engine = createBoundEngine(fx);

        List<String> rawLines = List.of(
                "# Realistic multi-line macro function with comments, blanks & continuations",
                "",
                "scoreboard players set @s step 0",
                "tag @s add started",
                "$data merge storage ns:db {k0:0,k1:1,\\",
                "  hp:$(hp)f,k2:2}",
                "$execute as @e[type=armor_stand,tag=$(t)] run say found",
                "$execute $(cond) run scoreboard players add @s score $(delta)",
                "$modcmd $(custom) $(delta)",
                "$setblock ~ ~ ~ minecraft:oak_stairs[half=bottom,facing=$(dir)]",
                "tag @s add done"
        );

        CompiledMacroFunction<TestSource> fn = engine.compileFunction(rawLines);
        assertEquals(8, fn.totalLineCount());
        assertEquals(3, fn.staticLineCount());
        assertEquals(5, fn.dynamicLineCount());

        // 6a. All 8 lines valid -> execute all and compare bit-for-bit against Vanilla
        Map<String, Object> validArgs1 = Map.of(
                "hp", 100.5f,
                "t", "boss",
                "cond", "if entity @s",
                "delta", 5,
                "custom", "mod_alpha",
                "dir", "north"
        );
        TestSource execSrc1 = new TestSource("runner", new ArrayList<>());
        Optional<List<ContextChain<TestSource>>> chains1 = fn.instantiateAll(execSrc1, validArgs1);
        assertTrue(chains1.isPresent());
        assertEquals(8, chains1.get().size());
        for (ContextChain<TestSource> chain : chains1.get()) {
            chain.executeAll(execSrc1, (c, ok, res) -> {});
        }
        List<String> vanillaLog1 = executeFunctionVanilla(fx, rawLines, validArgs1);
        assertEquals(vanillaLog1, execSrc1.log);

        // 6b. Second valid invocation with different args -> static lines parsed 0 times, exact Vanilla parity
        Map<String, Object> validArgs2 = Map.of(
                "hp", 250.0f,
                "t", "minion",
                "cond", "as @e[tag=guard] at @s",
                "delta", 12,
                "custom", "mod_alpha",
                "dir", "west"
        );
        TestSource execSrc2 = new TestSource("runner", new ArrayList<>());
        CompiledMacroFunction.FunctionEvalOutcome<TestSource> detailed2 =
                fn.instantiateAllDetailed(execSrc2, validArgs2);
        assertTrue(detailed2.succeeded());
        assertTrue(detailed2.totalCrossEditReuseHits() > 0);
        for (ContextChain<TestSource> chain : detailed2.chains().orElseThrow()) {
            chain.executeAll(execSrc2, (c, ok, res) -> {});
        }
        assertEquals(executeFunctionVanilla(fx, rawLines, validArgs2), execSrc2.log);

        // 6c. Syntax error on line 7 (the $setblock line, line 10 in 1-based rawLines!) -> Optional.empty(), 0 executed!
        Map<String, Object> badLine7Args = Map.of(
                "hp", 50.0f,
                "t", "boss",
                "cond", "if entity @s",
                "delta", 5,
                "custom", "mod_alpha",
                "dir", "north] extra_invalid"
        );
        TestSource failSrc = new TestSource("runner", new ArrayList<>());
        CompiledMacroFunction.FunctionEvalOutcome<TestSource> failSyntax =
                fn.instantiateAllDetailed(failSrc, badLine7Args);
        assertFalse(failSyntax.succeeded());
        assertTrue(failSyntax.chains().isEmpty());
        assertEquals(10, failSyntax.failedLineNumber(), "Must report the exact failing 1-based line number");
        assertTrue(failSrc.log.isEmpty(), "ZERO lines may execute when atomic instantiation fails");

        // 6d. Missing variable required by line 7 -> Optional.empty(), 0 executed!
        Map<String, Object> missingVarArgs = Map.of(
                "hp", 50.0f,
                "t", "boss",
                "cond", "if entity @s",
                "delta", 5,
                "custom", "mod_alpha"
                // "dir" omitted!
        );
        Optional<List<ContextChain<TestSource>>> failMissing = fn.instantiateAll(failSrc, missingVarArgs);
        assertTrue(failMissing.isEmpty(), "Missing variable on line 7 must fail atomically with Optional.empty()");
        assertTrue(failSrc.log.isEmpty());
    }

    @Test
    void engineFactoriesRedirectCapAndPermissionGatedAtomicMacroFunction() throws CommandSyntaxException {
        // Test create(RootCommandNode, ArgumentGrammarRegistry, McArgUnpacker, maxRedirectDepth)
        TestBrigadierFixture fx = new TestBrigadierFixture();
        BrigadierIncrementalMacroEngine<TestSource> cappedEngine = BrigadierIncrementalMacroEngine.create(
                fx.dispatcher.getRoot(),
                TestPackratArgumentBindings.createFixtureRegistry(fx),
                fx.unpacker,
                1
        );
        assertEquals(1, cappedEngine.maxRedirectDepth());
        CompiledMacroLine<TestSource> deepExec = cappedEngine.compileRawMacroLine("$execute $(cond) run say hi");
        TestSource s = new TestSource("runner", new ArrayList<>());
        // 2 redirect hops (`as @s -> execute`, `run -> root`) exceeds maxRedirectDepth == 1
        assertFalse(deepExec.instantiate(s, Map.of("cond", "as @s")).succeeded());
        // 1 redirect hop (`run -> root`) via `$return run say $(msg)` succeeds under maxRedirectDepth == 1
        CompiledMacroLine<TestSource> oneHop = cappedEngine.compileRawMacroLine("$return run say $(msg)");
        assertTrue(oneHop.instantiate(s, Map.of("msg", "ok")).succeeded());

        // Test permission-gated atomic CompiledMacroFunction under coarse permissionCacheKey == null
        final class PermSource {
            final int level;
            final List<String> log;
            PermSource(int level, List<String> log) {
                this.level = level;
                this.log = log;
            }
        }
        CommandDispatcher<PermSource> disp = new CommandDispatcher<>();
        disp.register(LiteralArgumentBuilder.<PermSource>literal("ping")
                .then(RequiredArgumentBuilder.<PermSource, Integer>argument("n", IntegerArgumentType.integer())
                        .executes(c -> {
                            int n = IntegerArgumentType.getInteger(c, "n");
                            c.getSource().log.add("ping:" + n);
                            return n;
                        })));
        disp.register(LiteralArgumentBuilder.<PermSource>literal("secret")
                .requires(src -> src.level >= 2)
                .then(RequiredArgumentBuilder.<PermSource, Integer>argument("v", IntegerArgumentType.integer())
                        .executes(c -> {
                            int v = IntegerArgumentType.getInteger(c, "v");
                            c.getSource().log.add("secret:" + v);
                            return v;
                        })));

        // Using null unpacker (coarse permissionKey == null!)
        BrigadierIncrementalMacroEngine<PermSource> permEngine =
                BrigadierIncrementalMacroEngine.create(disp, null);
        CompiledMacroFunction<PermSource> fn = permEngine.compileFunction(List.of(
                "ping 1",
                "secret 10",
                "$secret $(v)"
        ));

        // Op succeeds -> all 3 lines execute!
        PermSource op = new PermSource(2, new ArrayList<>());
        Optional<List<ContextChain<PermSource>>> opChains = fn.instantiateAll(op, Map.of("v", 42));
        assertTrue(opChains.isPresent());
        assertEquals(3, opChains.get().size());
        for (ContextChain<PermSource> c : opChains.get()) {
            c.executeAll(op, (ctx, ok, res) -> {});
        }
        assertEquals(List.of("ping:1", "secret:10", "secret:42"), op.log);

        // Guest MUST get Optional.empty() (static line `secret 10` cached by op must still reject guest!)
        PermSource guest = new PermSource(0, new ArrayList<>());
        assertTrue(fn.instantiateAll(guest, Map.of("v", 42)).isEmpty());
        assertTrue(guest.log.isEmpty());

        // Op again after guest denial -> still succeeds!
        PermSource op2 = new PermSource(2, new ArrayList<>());
        Optional<List<ContextChain<PermSource>>> opChains2 = fn.instantiateAll(op2, Map.of("v", 42));
        assertTrue(opChains2.isPresent());
        for (ContextChain<PermSource> c : opChains2.get()) {
            c.executeAll(op2, (ctx, ok, res) -> {});
        }
        assertEquals(List.of("ping:1", "secret:10", "secret:42"), op2.log);
    }

    private static List<String> executeFunctionVanilla(
            TestBrigadierFixture fx,
            List<String> rawLines,
            Map<String, Object> args
    ) throws CommandSyntaxException {
        List<StringTemplateParser.LogicalLine> logical = StringTemplateParser.preprocessLines(rawLines);
        TestSource src = new TestSource("runner", new ArrayList<>());
        List<ContextChain<TestSource>> chains = new ArrayList<>();
        for (var line : logical) {
            String expanded;
            if (line.text().startsWith("$")) {
                var tpl = StringTemplateParser.parseMacroLine(line.text());
                Map<String, String> strArgs = new LinkedHashMap<>();
                for (var e : args.entrySet()) {
                    strArgs.put(e.getKey(), fx.unpacker.stringifyVanillaTag(e.getValue()));
                }
                expanded = tpl.substitute(strArgs);
            } else {
                expanded = line.text();
            }
            ContextChain<TestSource> chain = vanillaParse(fx.dispatcher, expanded, src);
            assertNotNull(chain, "Vanilla failed to parse expected-valid line: " + expanded);
            chains.add(chain);
        }
        for (ContextChain<TestSource> c : chains) {
            c.executeAll(src, (ctx, ok, res) -> {});
        }
        return src.log;
    }

    // =========================================================================
    // 7. 600 Randomized End-to-End Differential Oracle Fuzz Calls (> 500!)
    // =========================================================================

    @Test
    void randomizedEndToEndDifferentialOracleFuzz600Calls100PercentVanillaParity() {
        TestBrigadierFixture fx = new TestBrigadierFixture();
        BrigadierIncrementalMacroEngine<TestSource> engine = createBoundEngine(fx);

        // 6 realistic Brigadier macro templates
        CompiledMacroLine<TestSource> t1Snbt = engine.compileRawMacroLine(
                "$data merge storage ns:db {k0:0,k1:1,name:\"$(name)\",hp:$(hp)f,k2:2}"
        );
        CompiledMacroLine<TestSource> t2Selector = engine.compileRawMacroLine(
                "$execute as @e[type=armor_stand,distance=..10,scores={a=1..5},nbt={Custom:1b},tag=$(t)] run say $(msg)"
        );
        CompiledMacroLine<TestSource> t3Execute = engine.compileRawMacroLine(
                "$execute $(cond) run scoreboard players set @s obj $(val)"
        );
        CompiledMacroLine<TestSource> t4Tp = engine.compileRawMacroLine(
                "$tp @s $(dest)"
        );
        CompiledMacroLine<TestSource> t5Path = engine.compileRawMacroLine(
                "$data modify storage ns:db Items[{id:\"minecraft:stone\",Count:1b}].tag.arr[$(i)].x set value $(v)"
        );
        CompiledMacroLine<TestSource> t6Block = engine.compileRawMacroLine(
                "$setblock $(pos) minecraft:oak_stairs[half=bottom,facing=$(dir)]"
        );

        Object[] namePool = {
                "Alice", "Bob", "", new TestStrTag("Steve"),
                "Alice\",NoAI:1b,X:\"", "a\\", "a\\\\", "\"},{broken",
                "foo\\\"bar", "long_name_" + "x".repeat(60)
        };
        Object[] hpPool = {
                "100", "25.5", "-3.25", "0", new TestNumTag(42.5f),
                "", "abc", "10} bad", "10,extra:1", "99999"
        };
        String[] tagPool = {
                "boss", "minion", "a_1", "", "!dead",
                "a,limit=1", "a,sort=nearest", "a,type=pig",
                "a] run kill @a", "a] run say hijacked", "a[broken", "a] garbage"
        };
        String[] msgPool = {
                "hi", "hello world", "a b c", "$(nested)", "trailing ", "123"
        };
        String[] condPool = {
                "if entity @s", "as @s", "as @e[tag=boss] at @s",
                "positioned ~ ~1 ~ if score @s a matches 1..5",
                "unless block 0 64 0 minecraft:stone",
                "if entity @s run say hijacked",
                "", "bogus_clause", "as @e[broken"
        };
        Object[] intValPool = {
                "0", "1", "42", "-99", new TestNumTag(7),
                "5 run kill @a", "abc", "", "1 2", "9999999999999"
        };
        String[] destPool = {
                "@s", "@p", "@e[tag=boss]", "Steve",
                "10 64 -5", "~1 ~2 ~3", "~ ~ ~", "^ ^1 ^-2",
                "1 2 3 90 0", "1 2 3 facing 0 0 0",
                "1 2", "1 ^2 3", "", "bad!name", "@e[broken"
        };
        String[] idxPool = {
                "0", "1", "-1", "42", "", "{a:1}", "abc", "0]", "0] extra"
        };
        Object[] nbtValPool = {
                "1", "true", "false", "3.5f", "\"hello\"", "{x:1,y:2b}", "[1,2,3]",
                new TestCompoundTag(Map.of("k", 9)),
                "{broken", "", "1 extra"
        };
        String[] posPool = {
                "~ ~ ~", "10 64 -5", "~1 ~-2 ~3", "^ ^ ^2",
                "1 2", "1 ^2 3", "bad 0 0"
        };
        String[] dirPool = {
                "north", "south", "east", "west",
                "north] replace", "north] destroy", "north] keep",
                "north] replace strict", "north] bogus", "north[broken"
        };

        Random rng = new Random(0x2026_F022_CAFE_1234L);
        int totalCalls = 0;

        // Track previous values occasionally so Tier 1 (single-slot) and Tier 3 (exact hit) also trigger!
        Object prevName = namePool[0];
        Object prevHp = hpPool[0];
        String prevTag = tagPool[0];
        String prevMsg = msgPool[0];
        String prevCond = condPool[0];
        Object prevVal = intValPool[0];
        String prevIdx = idxPool[0];
        Object prevNbt = nbtValPool[0];
        String prevPos = posPool[0];
        String prevDir = dirPool[0];

        for (int iter = 0; iter < 100; iter++) {
            // 1. SNBT template
            Object name = rng.nextInt(5) == 0 ? prevName : namePool[rng.nextInt(namePool.length)];
            Object hp = rng.nextInt(5) == 0 ? prevHp : hpPool[rng.nextInt(hpPool.length)];
            prevName = name;
            prevHp = hp;
            assertVanillaParity(fx, t1Snbt, Map.of("name", name, "hp", hp));
            totalCalls++;

            // 2. Rich selector template
            String tag = rng.nextInt(5) == 0 ? prevTag : tagPool[rng.nextInt(tagPool.length)];
            String msg = rng.nextInt(5) == 0 ? prevMsg : msgPool[rng.nextInt(msgPool.length)];
            prevTag = tag;
            prevMsg = msg;
            assertVanillaParity(fx, t2Selector, Map.of("t", tag, "msg", msg));
            totalCalls++;

            // 3. Dynamic execute template
            String cond = rng.nextInt(5) == 0 ? prevCond : condPool[rng.nextInt(condPool.length)];
            Object val = rng.nextInt(5) == 0 ? prevVal : intValPool[rng.nextInt(intValPool.length)];
            prevCond = cond;
            prevVal = val;
            assertVanillaParity(fx, t3Execute, Map.of("cond", cond, "val", val));
            totalCalls++;

            // 4. Polymorphic tp template
            String dest = destPool[rng.nextInt(destPool.length)];
            assertVanillaParity(fx, t4Tp, Map.of("dest", dest));
            totalCalls++;

            // 5. Long NBT path template
            String idx = rng.nextInt(5) == 0 ? prevIdx : idxPool[rng.nextInt(idxPool.length)];
            Object nbtV = rng.nextInt(5) == 0 ? prevNbt : nbtValPool[rng.nextInt(nbtValPool.length)];
            prevIdx = idx;
            prevNbt = nbtV;
            assertVanillaParity(fx, t5Path, Map.of("i", idx, "v", nbtV));
            totalCalls++;

            // 6. BlockState template
            String pos = rng.nextInt(5) == 0 ? prevPos : posPool[rng.nextInt(posPool.length)];
            String dir = rng.nextInt(5) == 0 ? prevDir : dirPool[rng.nextInt(dirPool.length)];
            prevPos = pos;
            prevDir = dir;
            assertVanillaParity(fx, t6Block, Map.of("pos", pos, "dir", dir));
            totalCalls++;
        }

        assertEquals(600, totalCalls);
    }

    // =========================================================================
    // 8. 4-Tier Microbenchmark Comparison (Vanilla vs FullPR vs Tier 2 vs Tier 3 ASM Spine)
    // =========================================================================

    @Test
    void microbenchmarkComparisonPrintsSummaryTableAndVerifiesRuleReduction() {
        TestBrigadierFixture fx = new TestBrigadierFixture();
        BrigadierIncrementalMacroEngine<TestSource> tier2Engine = BrigadierIncrementalMacroEngine.create(
                fx.dispatcher, TestPackratArgumentBindings.createFixtureRegistry(fx), fx.unpacker, false);
        BrigadierIncrementalMacroEngine<TestSource> tier3Engine = BrigadierIncrementalMacroEngine.create(
                fx.dispatcher, TestPackratArgumentBindings.createFixtureRegistry(fx), fx.unpacker, true);
        ProjectedCommandGrammar<TestSource> projected = tier3Engine.projectedGrammar();

        final int warmupIters = 20_000;
        final int timedIters = 10_000;

        record WorkloadSpec(
                String name,
                String rawMacro,
                Function<Integer, Map<String, Object>> argsForIter,
                double minRuleReductionRatio
        ) {}

        String[] execConds = {
                "as @s",
                "if entity @s",
                "as @e[tag=boss] at @s",
                "positioned ~ ~1 ~ if score @s a matches 1"
        };

        List<WorkloadSpec> workloads = List.of(
                new WorkloadSpec(
                        "1. 50-key SNBT edit",
                        buildFiftyKeySnbtTemplate(),
                        i -> Map.of("hp", Integer.toString(10 + (i % 900))),
                        5.0
                ),
                new WorkloadSpec(
                        "2. Deep execute + heavy suffix",
                        "$execute $(cond) run data modify storage ns:db Items[{id:\"minecraft:stone\",Count:1b}].tag.arr[0].x set value {a:1,b:2,c:3,d:4}",
                        i -> Map.of("cond", execConds[i % execConds.length]),
                        2.0
                ),
                new WorkloadSpec(
                        "3. Rich EntitySelector tag edit",
                        "$execute as @e[type=armor_stand,distance=..10,scores={a=1..5,b=10},nbt={Custom:1b,Pos:[1d,2d,3d]},tag=$(t)] run say hi",
                        i -> Map.of("t", "boss_" + (i % 100)),
                        2.0
                ),
                new WorkloadSpec(
                        "4. Simple coords macro",
                        "$tp @s $(x) $(y) $(z)",
                        i -> Map.of(
                                "x", Integer.toString(i % 100),
                                "y", Integer.toString(64 + (i % 30)),
                                "z", Integer.toString(-(i % 100))
                        ),
                        1.0
                )
        );

        StringBuilder table = new StringBuilder();
        table.append("\n=== 4-Tier Incremental Packrat + Universal ASM Spine Microbenchmark (")
                .append(warmupIters).append(" warmup, ").append(timedIters).append(" timed iters) ===\n");
        table.append(String.format(
                Locale.ROOT,
                "| %-32s | %10s | %11s | %17s | %17s | %18s | %8s |%n",
                "Workload", "Vanilla ns", "FullPR ns", "Tier2 ZeroAlloc ns", "Tier3 ASM Spine ns", "Speedup vs Vanilla", "ASM Hits"
        ));
        table.append("|----------------------------------|------------|-------------|--------------------|--------------------|--------------------|----------|\n");

        long sink = 0;

        for (WorkloadSpec w : workloads) {
            CompiledMacroLine<TestSource> tier2Line = tier2Engine.compileRawMacroLine(w.rawMacro());
            CompiledMacroLine<TestSource> tier3Line = tier3Engine.compileRawMacroLine(w.rawMacro());
            StringTemplateParser.ParsedTemplate tpl = tier3Line.template();
            TestSource benchSrc = new TestSource("bench", new ArrayList<>());

            int poolSize = 256;
            @SuppressWarnings("unchecked")
            Map<String, Object>[] argMaps = new Map[poolSize];
            @SuppressWarnings("unchecked")
            Map<String, String>[] strMaps = new Map[poolSize];
            for (int i = 0; i < poolSize; i++) {
                Map<String, Object> m = w.argsForIter().apply(i);
                argMaps[i] = m;
                Map<String, String> sm = new LinkedHashMap<>();
                for (var e : m.entrySet()) {
                    sm.put(e.getKey(), fx.unpacker.stringifyVanillaTag(e.getValue()));
                }
                strMaps[i] = sm;
            }

            // Verify 100% Vanilla parity on sample inputs for both Tier 2 and Tier 3 before timing
            for (int i = 0; i < 8; i++) {
                assertTrue(assertVanillaParity(fx, tier2Line, argMaps[i]).succeeded());
                assertTrue(assertVanillaParity(fx, tier3Line, argMaps[i]).succeeded());
            }

            // --- Warmup all 4 tiers ---
            for (int i = 0; i < warmupIters; i++) {
                int idx = i & (poolSize - 1);
                String exp = tpl.substitute(strMaps[idx]);
                ContextChain<TestSource> vc = vanillaParse(fx.dispatcher, exp, benchSrc);
                if (vc != null) sink += vc.getTopContext().getRange().getEnd();

                ParseResult<ParsedChainResult<TestSource>> fr =
                        projected.parse(new CommandTrackedInput<>(exp, benchSrc));
                ContextChain<TestSource> fc = fr.succeeded() ? fr.value().materialize(benchSrc, exp) : null;
                if (fc != null) sink += fc.getTopContext().getRange().getEnd();

                LineEvalResult<TestSource> t2r = tier2Line.instantiate(benchSrc, argMaps[idx]);
                if (t2r.succeeded()) sink += t2r.chain().getTopContext().getRange().getEnd();

                LineEvalResult<TestSource> t3r = tier3Line.instantiate(benchSrc, argMaps[idx]);
                if (t3r.succeeded()) sink += t3r.chain().getTopContext().getRange().getEnd();
            }

            // --- (a) Timed Vanilla baseline ---
            int vanillaOk = 0;
            long t0 = System.nanoTime();
            for (int i = 0; i < timedIters; i++) {
                int idx = i & (poolSize - 1);
                String exp = tpl.substitute(strMaps[idx]);
                ContextChain<TestSource> vc = vanillaParse(fx.dispatcher, exp, benchSrc);
                if (vc != null) {
                    vanillaOk++;
                    sink += vc.getTopContext().getRange().getEnd();
                }
            }
            long vanillaNs = System.nanoTime() - t0;
            assertEquals(timedIters, vanillaOk);

            // --- (b) Timed Full Packrat from scratch ---
            int fullOk = 0;
            long fullRuleExecsTotal = 0;
            long t1 = System.nanoTime();
            for (int i = 0; i < timedIters; i++) {
                int idx = i & (poolSize - 1);
                String exp = tpl.substitute(strMaps[idx]);
                ParseResult<ParsedChainResult<TestSource>> fr =
                        projected.parse(new CommandTrackedInput<>(exp, benchSrc));
                fullRuleExecsTotal += fr.stats().ruleExecutions();
                ContextChain<TestSource> fc = fr.succeeded() ? fr.value().materialize(benchSrc, exp) : null;
                if (fc != null) {
                    fullOk++;
                    sink += fc.getTopContext().getRange().getEnd();
                }
            }
            long fullNs = System.nanoTime() - t1;
            assertEquals(timedIters, fullOk);

            // --- (c) Timed Tier 2 Zero-Alloc Frontier Packrat ---
            int tier2Ok = 0;
            long tier2RuleExecsTotal = 0;
            long t2 = System.nanoTime();
            for (int i = 0; i < timedIters; i++) {
                int idx = i & (poolSize - 1);
                LineEvalResult<TestSource> t2r = tier2Line.instantiate(benchSrc, argMaps[idx]);
                tier2RuleExecsTotal += t2r.stats().ruleExecutions();
                if (t2r.succeeded()) {
                    tier2Ok++;
                    sink += t2r.chain().getTopContext().getRange().getEnd();
                }
            }
            long tier2Ns = System.nanoTime() - t2;
            assertEquals(timedIters, tier2Ok);

            // --- (d) Timed Tier 3 Universal ASM Compiled Spine ---
            int tier3Ok = 0;
            int tier3AsmHits = 0;
            long t3 = System.nanoTime();
            for (int i = 0; i < timedIters; i++) {
                int idx = i & (poolSize - 1);
                LineEvalResult<TestSource> t3r = tier3Line.instantiate(benchSrc, argMaps[idx]);
                if (t3r.tier() == ExecutionTier.ASM_COMPILED_SPINE) {
                    tier3AsmHits++;
                }
                if (t3r.succeeded()) {
                    tier3Ok++;
                    sink += t3r.chain().getTopContext().getRange().getEnd();
                }
            }
            long tier3Ns = System.nanoTime() - t3;
            assertEquals(timedIters, tier3Ok);

            double vanillaNsPerOp = (double) vanillaNs / timedIters;
            double fullNsPerOp = (double) fullNs / timedIters;
            double tier2NsPerOp = (double) tier2Ns / timedIters;
            double tier3NsPerOp = (double) tier3Ns / timedIters;
            double speedupVsVanilla = vanillaNsPerOp / Math.max(1.0, tier3NsPerOp);

            double fullRulesPerOp = (double) fullRuleExecsTotal / timedIters;
            double tier2RulesPerOp = (double) tier2RuleExecsTotal / timedIters;
            double ruleReduction = fullRulesPerOp / Math.max(1.0, tier2RulesPerOp);

            table.append(String.format(
                    Locale.ROOT,
                    "| %-32s | %8.1fns | %9.1fns | %16.1fns | %16.1fns | %17.2fx | %8d |%n",
                    w.name(), vanillaNsPerOp, fullNsPerOp, tier2NsPerOp, tier3NsPerOp, speedupVsVanilla, tier3AsmHits
            ));

            assertEquals(timedIters, tier3AsmHits,
                    "Expected 100% Tier 3 ASM_COMPILED_SPINE hits on steady-state " + w.name());
            assertTrue(ruleReduction >= w.minRuleReductionRatio(),
                    "Expected Tier 2 rule execution reduction >= " + w.minRuleReductionRatio()
                            + "x on " + w.name() + ", got " + ruleReduction
                            + "x (full=" + fullRulesPerOp + ", tier2=" + tier2RulesPerOp + ")");
        }

        assertNotEquals(Long.MIN_VALUE, sink);
        System.out.println(table);
    }

    // =========================================================================
    // Test Helper: Delegating McArgUnpacker with Custom permissionCacheKey
    // =========================================================================

    private static final class DelegatingUnpackerWithPermKey implements McArgUnpacker {
        private final McArgUnpacker delegate;
        private final Function<Object, Object> permKeyFn;

        DelegatingUnpackerWithPermKey(McArgUnpacker delegate, Function<Object, Object> permKeyFn) {
            this.delegate = delegate;
            this.permKeyFn = permKeyFn;
        }

        @Override public Object permissionCacheKey(Object source) { return permKeyFn.apply(source); }
        @Override public ArgSpanKind classifyArgumentType(ArgumentType<?> type) { return delegate.classifyArgumentType(type); }
        @Override public CoordExpr unpackCoordinates(Object argValue) { return delegate.unpackCoordinates(argValue); }
        @Override public RotExpr unpackRotation(Object argValue) { return delegate.unpackRotation(argValue); }
        @Override public SelectorPlan unpackEntitySelector(Object argValue) { return delegate.unpackEntitySelector(argValue); }
        @Override public ScoreHolder unpackScoreHolders(Object argValue) { return delegate.unpackScoreHolders(argValue); }
        @Override public ScoreRange unpackIntRange(Object argValue) { return delegate.unpackIntRange(argValue); }
        @Override public NbtValue unpackNbtTag(Object argValue) { return delegate.unpackNbtTag(argValue); }
        @Override public CompiledPath unpackNbtPath(Object argValue) { return delegate.unpackNbtPath(argValue); }
        @Override public BlockMatcher unpackBlockMatcher(Object argValue) { return delegate.unpackBlockMatcher(argValue); }
        @Override public ResourceId unpackResourceId(Object argValue) { return delegate.unpackResourceId(argValue); }
        @Override public int unpackSwizzle(Object argValue) { return delegate.unpackSwizzle(argValue); }
        @Override public ScoreArithKind unpackScoreOp(Object argValue) { return delegate.unpackScoreOp(argValue); }
        @Override public PredicatePayload unpackPredicateToJson(Object argValue) { return delegate.unpackPredicateToJson(argValue); }
        @Override public Object makeVec3Coordinates(double x, boolean rx, double y, boolean ry, double z, boolean rz, boolean loc) {
            return delegate.makeVec3Coordinates(x, rx, y, ry, z, rz, loc);
        }
        @Override public Object makeVec2Coordinates(double x, boolean rx, double z, boolean rz) {
            return delegate.makeVec2Coordinates(x, rx, z, rz);
        }
        @Override public Object makeRotation(float yaw, boolean ry, float pitch, boolean rp) {
            return delegate.makeRotation(yaw, ry, pitch, rp);
        }
        @Override public Number unwrapNumericTag(Object nbtTag) { return delegate.unwrapNumericTag(nbtTag); }
        @Override public String unwrapStringTag(Object nbtTag) { return delegate.unwrapStringTag(nbtTag); }
        @Override public Object copyCompoundTag(Object nbtTag) { return delegate.copyCompoundTag(nbtTag); }
        @Override public String stringifyVanillaTag(Object nbtTag) { return delegate.stringifyVanillaTag(nbtTag); }
    }
}
