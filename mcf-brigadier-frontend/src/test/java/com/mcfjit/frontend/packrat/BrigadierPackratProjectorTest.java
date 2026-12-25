package com.mcfjit.frontend.packrat;

import com.mcfjit.frontend.ArgSpanKind;
import com.mcfjit.frontend.McArgUnpacker;
import com.mcfjit.frontend.TestBrigadierFixture;
import com.mcfjit.frontend.TestBrigadierFixture.TestSource;
import com.mcfjit.frontend.TestBrigadierFixture.TestUnknownModArg;
import com.mcfjit.frontend.TestBrigadierFixture.TestUnknownValue;
import com.mcfjit.frontend.packrat.brigadier.ArgumentGrammarRegistry;
import com.mcfjit.frontend.packrat.brigadier.BrigadierGrammarProjector;
import com.mcfjit.frontend.packrat.brigadier.CommandTrackedInput;
import com.mcfjit.frontend.packrat.brigadier.OpaqueArgumentRule;
import com.mcfjit.frontend.packrat.brigadier.ParsedChainResult;
import com.mcfjit.frontend.packrat.brigadier.ProjectedCommandGrammar;
import com.mcfjit.frontend.packrat.brigadier.ScopedBrigadierReader;
import com.mcfjit.frontend.packrat.core.Atom;
import com.mcfjit.frontend.packrat.core.DerivationNode;
import com.mcfjit.frontend.packrat.core.Dictionary;
import com.mcfjit.frontend.packrat.core.Grammar;
import com.mcfjit.frontend.packrat.core.IncrementalParseState;
import com.mcfjit.frontend.packrat.core.IncrementalSession;
import com.mcfjit.frontend.packrat.core.NamedRule;
import com.mcfjit.frontend.packrat.core.ParseResult;
import com.mcfjit.frontend.packrat.core.TextEdit;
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
import com.mojang.brigadier.ResultConsumer;
import com.mojang.brigadier.StringReader;
import com.mojang.brigadier.arguments.ArgumentType;
import com.mojang.brigadier.arguments.BoolArgumentType;
import com.mojang.brigadier.arguments.DoubleArgumentType;
import com.mojang.brigadier.arguments.FloatArgumentType;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.LongArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.builder.RequiredArgumentBuilder;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.context.ContextChain;
import com.mojang.brigadier.context.ParsedCommandNode;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import com.mojang.brigadier.tree.ArgumentCommandNode;
import com.mojang.brigadier.tree.CommandNode;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Comprehensive differential parity, literal precedence, permission isolation, redirect-depth,
 * custom/opaque argument, and incremental cross-edit reuse tests for
 * {@code com.mcfjit.frontend.packrat.brigadier}.
 */
class BrigadierPackratProjectorTest {

    // =========================================================================
    // 1. Differential Parity on All TestBrigadierFixture Commands
    // =========================================================================

    @Test
    void fullDifferentialParityAcrossAllTestBrigadierFixtureCommands() throws CommandSyntaxException {
        TestBrigadierFixture fx = new TestBrigadierFixture();
        ProjectedCommandGrammar<TestSource> projected =
                new BrigadierGrammarProjector<TestSource>().project(fx.dispatcher, ArgumentGrammarRegistry.createDefault(), fx.unpacker);

        List<String> validCommands = List.of(
                // scoreboard
                "scoreboard players set @s obj 42",
                "scoreboard players add @a score -10",
                "scoreboard players remove #fake obj 5",
                "scoreboard players get @p obj",
                "scoreboard players enable @s trig",
                "scoreboard players reset @s",
                "scoreboard players reset @s obj",
                "scoreboard players operation @s a += @p b",
                "scoreboard players operation @s a >< @p b",
                // tag & kill
                "tag @e[type=pig] add marked",
                "tag @s remove marked",
                "tag @s list",
                "kill",
                "kill @e[type=zombie]",
                // teleport overloading & tp alias redirect
                "teleport @s",
                "teleport 1 2 3",
                "teleport ~1 ~-2 ~3.5",
                "teleport ^ ^1 ^-2",
                "teleport @s 1 2 3",
                "teleport @s 1 2 3 90 0",
                "teleport @s 1 2 3 ~90 ~-45",
                "teleport @s 1 2 3 facing 10 20 30",
                "teleport @s 1 2 3 facing entity @p",
                "teleport @s 1 2 3 facing entity @p eyes",
                "teleport @s 1 2 3 facing entity @p feet",
                "teleport @s @p",
                "tp @s",
                "tp 1 2 3",
                "tp @s 1 2 3",
                "tp @s 1 2 3 90 0",
                "tp @s 1 2 3 facing entity @p eyes",
                // rotate
                "rotate @s 45 -10",
                "rotate @s facing 0 64 0",
                "rotate @s facing entity @p feet",
                // data
                "data get storage ns:store",
                "data get storage ns:store a.b[0]",
                "data get storage ns:store a.b 2.5",
                "data get entity @s Pos 1.0",
                "data get block 1 2 3 Items",
                "data remove storage ns:store foo",
                "data merge storage ns:store {a:1,b:\"hi\"}",
                "data modify storage ns:store a.b set value {x:10}",
                "data modify entity @s CustomName set from storage ns:store name",
                "data modify storage ns:store out set string storage ns:src path 1 4",
                "data modify storage ns:store out set string storage ns:src 0 3",
                // function, return, time, random, item
                "function ns:my_fn",
                "function ns:my_fn {x:1}",
                "function ns:my_fn with storage ns:args",
                "function ns:my_fn with storage ns:args sub.path",
                "return 7",
                "return fail",
                "return run scoreboard players set @s obj 99",
                "return run tp @s 1 2 3",
                "time query daytime",
                "time of minecraft:overworld query daytime",
                "random value 1..10",
                "random roll 0..5 ns:seq",
                "item replace entity @s weapon.mainhand with minecraft:stone",
                "item replace entity @s weapon.mainhand with minecraft:stone 16",
                // setblock, particle, say, summon, vec2, modcmd, mymod:zap
                "setblock 1 2 3 minecraft:stone",
                "setblock 1 2 3 minecraft:stone replace strict",
                "particle minecraft:flame 1 2 3 0 1 0 0.5 10",
                "say hello world",
                "say hello world ",
                "say  leading space preserved",
                "say  ",
                "summon minecraft:pig",
                "summon minecraft:pig ~ ~1 ~ {NoAI:1b}",
                "vec2_cmd ~10 -5.5",
                "modcmd custom_val 42",
                "mymod:zap @a",
                // scalar_test (all 6 built-in Brigadier argument types including quoted bool & escaped string)
                "scalar_test 0 -10 -50.0 0.0 true word_1 \"hello \\\"world\\\" \\\\ ok\"",
                "scalar_test 100 1000 50.0 10.0 \"false\" foo.bar+1-2 'single \\'quote\\''",
                "scalar_test 50 0 .5 -.0 'true' plain unquoted_val",
                // ambig (registration-order int vs word)
                "ambig 42",
                "ambig -7",
                "ambig hello",
                "ambig 12.5",
                // execute: forks, redirects, dual-mode if entity (standalone vs chained!), store, run
                "execute if entity @s",
                "execute unless entity @s",
                "execute if score @s a matches 1..5",
                "execute if entity @s run say dual mode chained",
                "execute as @e run say hello",
                "execute as @e at @s positioned ~ ~1 ~ rotated 90 0 align xyz anchored eyes in minecraft:the_nether on passengers run tp @s 1 2 3",
                "execute store result score @s out if score @s a matches 1 run scoreboard players set @s obj 42",
                "execute store success storage ns:id res int 1.0 if block 0 64 0 minecraft:stone run return 3",
                "execute if predicate ns:my_pred run kill @s",
                "execute if predicate {\"condition\":\"minecraft:weather_check\"} run say raining"
        );

        for (String cmd : validCommands) {
            assertFullParity(fx.dispatcher, projected, cmd, true, () -> new TestSource("runner", new ArrayList<>()));
        }
    }

    @Test
    void builtinScalarAndStringEdgeCasesMatchBrigadierExactly() throws CommandSyntaxException {
        TestBrigadierFixture fx = new TestBrigadierFixture();
        ProjectedCommandGrammar<TestSource> projected =
                new BrigadierGrammarProjector<TestSource>().project(fx.dispatcher, ArgumentGrammarRegistry.createDefault(), fx.unpacker);

        List<String> invalidScalarAndStringCommands = List.of(
                // int out of range [0, 100]
                "scalar_test -1 0 0 0 true a b",
                "scalar_test 101 0 0 0 true a b",
                "scalar_test 1.5 0 0 0 true a b",
                // long out of range [-10, 1000]
                "scalar_test 0 -11 0 0 true a b",
                "scalar_test 0 1001 0 0 true a b",
                // double out of range [-50.0, 50.0]
                "scalar_test 0 0 -50.1 0 true a b",
                "scalar_test 0 0 50.1 0 true a b",
                "scalar_test 0 0 1e5 0 true a b",
                // float out of range [0.0, 10.0]
                "scalar_test 0 0 0 -0.1 true a b",
                "scalar_test 0 0 0 10.1 true a b",
                // bool invalid (case-sensitive, non-bool, invalid escape)
                "scalar_test 0 0 0 0 True a b",
                "scalar_test 0 0 0 0 FALSE a b",
                "scalar_test 0 0 0 0 1 a b",
                "scalar_test 0 0 0 0 \"\" a b",
                "scalar_test 0 0 0 0 \"tr\\ue\" a b",
                // string invalid escapes (Brigadier ONLY allows \\ and matching quote, NOT \n or \t!)
                "scalar_test 0 0 0 0 true a \"bad\\nescape\"",
                "scalar_test 0 0 0 0 true a \"bad\\'quote\"",
                "scalar_test 0 0 0 0 true a 'bad\\\"quote'",
                "scalar_test 0 0 0 0 true a \"unterminated",
                "scalar_test 0 0 0 0 true a \"trailing_backslash\\",
                "scalar_test 0 0 0 0 true a \"ok\"attached",
                "scalar_test 0 0 0 0 true word!bad b"
        );

        for (String cmd : invalidScalarAndStringCommands) {
            assertFullParity(fx.dispatcher, projected, cmd, false, () -> new TestSource("runner", new ArrayList<>()));
        }
    }

    // =========================================================================
    // 2. Trailing Space / Double Space / Empty Input Rejection
    // =========================================================================

    @Test
    void trailingSpaceDoubleSpaceAndEmptyInputParity() throws CommandSyntaxException {
        TestBrigadierFixture fx = new TestBrigadierFixture();
        ProjectedCommandGrammar<TestSource> projected =
                new BrigadierGrammarProjector<TestSource>().project(fx.dispatcher, ArgumentGrammarRegistry.createDefault(), fx.unpacker);

        List<String> rejectedInputs = List.of(
                "",
                " ",
                "   ",
                " scoreboard players set @s obj 1",
                "kill ",
                "kill  ",
                "scoreboard players set @s obj 42 ",
                "scoreboard players  set @s obj 42",
                "scoreboard players set @s obj  42",
                "tp ",
                "tp  @s",
                "tp @s ",
                "tp @s  1 2 3",
                "teleport @s 1 2 3 ",
                "execute ",
                "execute as @s ",
                "execute as @s run ",
                "execute as @s  run say hi",
                "execute if entity @s ",
                "return ",
                "return run ",
                "say ",
                "ambig ",
                "ambig  ",
                "ambig  extra",
                "modcmd ",
                "modcmd custom_val ",
                "modcmd custom_val 42 ",
                "unknown_cmd arg"
        );

        for (String cmd : rejectedInputs) {
            assertFullParity(fx.dispatcher, projected, cmd, false, () -> new TestSource("runner", new ArrayList<>()));
        }

        // Exact Brigadier edge case: double space before StringArgumentType.word() followed by int
        // parses objective="" and score=42 in real Brigadier 1.3.10 — verify exact differential parity!
        assertFullParity(fx.dispatcher, projected, "scoreboard players set @s  42", true,
                () -> new TestSource("runner", new ArrayList<>()));
        // Double space after `say` parses message=" " in real Brigadier 1.3.10!
        assertFullParity(fx.dispatcher, projected, "say  ", true,
                () -> new TestSource("runner", new ArrayList<>()));
    }

    // =========================================================================
    // 3. Literal Precedence (`demo list` / `demo_greedy list extra` & canUse == false)
    // =========================================================================

    @Test
    void exactLiteralPrecedenceIncludingUnusableLiteralNode() throws CommandSyntaxException {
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
                            c.getSource().log.add("literal:list");
                            return 10;
                        }))
                .then(RequiredArgumentBuilder.<PermSource, String>argument("word", StringArgumentType.word())
                        .executes(c -> {
                            c.getSource().log.add("arg:" + StringArgumentType.getString(c, "word"));
                            return 20;
                        })));

        disp.register(LiteralArgumentBuilder.<PermSource>literal("demo_greedy")
                .then(LiteralArgumentBuilder.<PermSource>literal("list")
                        .executes(c -> {
                            c.getSource().log.add("greedy_lit:list");
                            return 30;
                        }))
                .then(RequiredArgumentBuilder.<PermSource, String>argument("msg", StringArgumentType.greedyString())
                        .executes(c -> {
                            c.getSource().log.add("greedy_arg:" + StringArgumentType.getString(c, "msg"));
                            return 40;
                        })));

        ProjectedCommandGrammar<PermSource> projected = new BrigadierGrammarProjector<PermSource>().project(disp);

        // Level 2: `demo list` commits to literal("list"); `demo other` uses <word>
        assertFullParity(disp, projected, "demo list", true, () -> new PermSource(2, new ArrayList<>()));
        assertFullParity(disp, projected, "demo other", true, () -> new PermSource(2, new ArrayList<>()));

        // Level 0: `demo list` MUST FAIL (NEVER fall through to sibling <word> when literal("list").canUse == false!)
        assertFullParity(disp, projected, "demo list", false, () -> new PermSource(0, new ArrayList<>()));
        // Level 0: `demo other` still works via <word>
        assertFullParity(disp, projected, "demo other", true, () -> new PermSource(0, new ArrayList<>()));

        // `demo_greedy list`: matches literal("list")
        assertFullParity(disp, projected, "demo_greedy list", true, () -> new PermSource(2, new ArrayList<>()));
        // `demo_greedy list extra`: commits strictly to literal("list") and FAILS (NEVER falls through to greedyString!)
        assertFullParity(disp, projected, "demo_greedy list extra", false, () -> new PermSource(2, new ArrayList<>()));
        // `demo_greedy other extra`: doesn't match literal("list"), uses greedyString -> SUCCEEDS!
        assertFullParity(disp, projected, "demo_greedy other extra", true, () -> new PermSource(2, new ArrayList<>()));

        // Incremental edit flipping `demo_greedy list extra` -> `demo_greedy other extra`
        IncrementalSession<CommandTrackedInput<PermSource>, ParsedChainResult<PermSource>> session = new IncrementalSession<>(projected.grammar(), false);
        PermSource src2 = new PermSource(2, new ArrayList<>());
        String s0 = "demo_greedy list extra";
        ParseResult<ParsedChainResult<PermSource>> r0 = session.parseInitial(new CommandTrackedInput<>(s0, src2, 2));
        assertFalse(r0.succeeded());

        String s1 = "demo_greedy other extra";
        ParseResult<ParsedChainResult<PermSource>> r1 = session.parseIncremental(
                new CommandTrackedInput<>(s1, src2, 2),
                List.of(TextEdit.replace(12, 16, "other"))
        );
        assertTrue(r1.succeeded());
        ContextChain<PermSource> chain = r1.value().materialize(src2, s1);
        assertNotNull(chain);
        assertEquals(40, chain.executeAll(src2, (c, ok, res) -> {}));
        assertEquals(List.of("greedy_arg:other extra"), src2.log);
    }

    // =========================================================================
    // 4. Permission Isolation (`PermSource` level 2 vs level 0, `secret`, `sudo ping`)
    // =========================================================================

    @Test
    void permissionIsolationForSecretAndSudoPingIncludingSharedSession() throws CommandSyntaxException {
        final class PermSource {
            final int permLevel;
            final List<String> log;

            PermSource(int permLevel, List<String> log) {
                this.permLevel = permLevel;
                this.log = log;
            }
        }

        CommandDispatcher<PermSource> disp = new CommandDispatcher<>();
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

        ProjectedCommandGrammar<PermSource> projected = new BrigadierGrammarProjector<PermSource>().project(disp);

        // Differential parity across level 2 vs level 0
        assertFullParity(disp, projected, "secret 7", true, () -> new PermSource(2, new ArrayList<>()));
        assertFullParity(disp, projected, "secret 7", false, () -> new PermSource(0, new ArrayList<>()));
        assertFullParity(disp, projected, "sudo ping 3", true, () -> new PermSource(2, new ArrayList<>()));
        assertFullParity(disp, projected, "sudo ping 3", false, () -> new PermSource(0, new ArrayList<>()));
        assertFullParity(disp, projected, "ping 3", true, () -> new PermSource(0, new ArrayList<>()));

        // Direct materialize(level0, ...) on a ParsedChainResult parsed by level2 MUST return null!
        PermSource op = new PermSource(2, new ArrayList<>());
        PermSource player = new PermSource(0, new ArrayList<>());

        ParseResult<ParsedChainResult<PermSource>> opSecret = projected.parse("secret 7", op);
        assertTrue(opSecret.succeeded());
        assertNotNull(opSecret.value().materialize(op, "secret 7"));
        assertNull(opSecret.value().materialize(player, "secret 7"),
                "materialize() MUST re-verify node.canUse(source) and reject level 0!");

        ParseResult<ParsedChainResult<PermSource>> opSudo = projected.parse("sudo ping 3", op);
        assertTrue(opSudo.succeeded());
        assertNotNull(opSudo.value().materialize(op, "sudo ping 3"));
        assertNull(opSudo.value().materialize(player, "sudo ping 3"),
                "materialize() MUST re-verify node.canUse(source) on modifier stage nodes too!");

        // Even if level 0 and level 2 mistakenly share ONE IncrementalSession:
        // a denied parse for level 0 MUST be tainted (pure == false) and NEVER poison level 2!
        IncrementalSession<CommandTrackedInput<PermSource>, ParsedChainResult<PermSource>> shared = new IncrementalSession<>(projected.grammar(), false);
        ParseResult<ParsedChainResult<PermSource>> deniedFirst =
                shared.parseInitial(new CommandTrackedInput<>("secret 7", player, 0));
        assertFalse(deniedFirst.succeeded());
        assertFalse(deniedFirst.memoTable().get(0, projected.topRule().ruleId()).pure(),
                "Permission-denied rule must be tainted (pure == false)");

        ParseResult<ParsedChainResult<PermSource>> opAfterDenied =
                shared.parseIncremental(new CommandTrackedInput<>("secret 7", op, 2), List.of());
        assertTrue(opAfterDenied.succeeded(), "Denied level-0 entry must NEVER poison level-2 parse");
        ContextChain<PermSource> opChain = opAfterDenied.value().materialize(op, "secret 7");
        assertNotNull(opChain);
        assertEquals(7, opChain.executeAll(op, (c, ok, res) -> {}));
        assertEquals(List.of("secret:7"), op.log);

        // And even if level 0 re-runs against that same session after level 2 succeeded, materialize rejects level 0!
        ParseResult<ParsedChainResult<PermSource>> playerAfterOp =
                shared.parseIncremental(new CommandTrackedInput<>("secret 7", player, 0), List.of());
        if (playerAfterOp.succeeded()) {
            assertNull(playerAfterOp.value().materialize(player, "secret 7"));
        }
    }

    // =========================================================================
    // 5. maxRedirectDepth Cap Enforcement (Initial & Incremental)
    // =========================================================================

    @Test
    void maxRedirectDepthCapEnforcedOnInitialAndIncrementalEdits() {
        TestBrigadierFixture fx = new TestBrigadierFixture();
        ProjectedCommandGrammar<TestSource> projected =
                new BrigadierGrammarProjector<TestSource>().project(fx.dispatcher, ArgumentGrammarRegistry.createDefault(), fx.unpacker);
        TestSource src = new TestSource("runner", new ArrayList<>());

        // `execute as @s run say hi` has 2 redirect hops: `as @s -> execute` (1), `run -> root` (2)
        String twoHops = "execute as @s run say hi";
        CommandTrackedInput<TestSource> limit1 = new CommandTrackedInput<>(twoHops, src, null, 1);
        assertFalse(projected.parse(limit1).succeeded(), "2 redirects must fail when maxRedirectDepth == 1");
        assertEquals(0, limit1.currentRedirectDepth(), "currentRedirectDepth must unwind cleanly on failure");

        CommandTrackedInput<TestSource> limit2 = new CommandTrackedInput<>(twoHops, src, null, 2);
        ParseResult<ParsedChainResult<TestSource>> okAt2 = projected.parse(limit2);
        assertTrue(okAt2.succeeded(), "2 redirects must succeed when maxRedirectDepth == 2");
        assertEquals(2, okAt2.value().redirectCount());
        assertEquals(3, okAt2.value().stageCount());
        assertEquals(0, limit2.currentRedirectDepth(), "currentRedirectDepth must unwind cleanly on success");

        // `say hi` has 0 redirects -> succeeds even with maxRedirectDepth == 0
        assertTrue(projected.parse(new CommandTrackedInput<>("say hi", src, null, 0)).succeeded());
        assertFalse(projected.parse(new CommandTrackedInput<>("tp @s", src, null, 0)).succeeded());
        assertTrue(projected.parse(new CommandTrackedInput<>("tp @s", src, null, 1)).succeeded());

        // Incremental soundness under tight maxRedirectDepth == 2:
        // 1) Parse `execute as @s run say hi` (2 hops) -> SUCCEEDS, caches `run say hi` (1 hop).
        // 2) Insert `as @a ` -> `execute as @a as @s run say hi` (3 hops) -> MUST FAIL even though `run say hi` is cached!
        // 3) Delete `as @a ` -> `execute as @s run say hi` (2 hops) -> MUST SUCCEED again (no tainted poison)!
        IncrementalSession<CommandTrackedInput<TestSource>, ParsedChainResult<TestSource>> session = new IncrementalSession<>(projected.grammar(), false);
        ParseResult<ParsedChainResult<TestSource>> r0 =
                session.parseInitial(new CommandTrackedInput<>(twoHops, src, null, 2));
        assertTrue(r0.succeeded());

        String threeHops = "execute as @a as @s run say hi";
        ParseResult<ParsedChainResult<TestSource>> r1 = session.parseIncremental(
                new CommandTrackedInput<>(threeHops, src, null, 2),
                List.of(TextEdit.insert(8, "as @a "))
        );
        assertFalse(r1.succeeded(),
                "3 redirects must fail under maxRedirectDepth == 2 even when post-redirect suffix is memoized");

        ParseResult<ParsedChainResult<TestSource>> r2 = session.parseIncremental(
                new CommandTrackedInput<>(twoHops, src, null, 2),
                List.of(TextEdit.delete(8, 14))
        );
        assertTrue(r2.succeeded(), "Deleting excess redirect must succeed without poisoned failure memo");
    }

    // =========================================================================
    // 6. Incremental Reuse Across Length-Changing Edits & Opaque Args
    // =========================================================================

    @Test
    void incrementalLengthChangingEditReusesEntirePostRedirectSuffixInO1WithExactRebasedRanges() throws CommandSyntaxException {
        TestBrigadierFixture fx = new TestBrigadierFixture();
        ProjectedCommandGrammar<TestSource> projected =
                new BrigadierGrammarProjector<TestSource>().project(fx.dispatcher, ArgumentGrammarRegistry.createDefault(), fx.unpacker);

        CommandNode<TestSource> execRoot = fx.dispatcher.getRoot().getChild("execute");
        assertNotNull(execRoot);
        NamedRule<CommandTrackedInput<TestSource>, ParsedChainResult<TestSource>> execRule =
                projected.ruleForNode(execRoot);
        assertNotNull(execRule);

        IncrementalSession<CommandTrackedInput<TestSource>, ParsedChainResult<TestSource>> session =
                new IncrementalSession<>(projected.grammar(), true);

        String initial = "execute if score @s a matches 1 run scoreboard players set @s obj 42";
        int idx1 = initial.indexOf(" 1 ") + 1; // pos 30
        int runStartInitial = initial.indexOf("run "); // pos 32

        TestSource src0 = new TestSource("runner", new ArrayList<>());
        ParseResult<ParsedChainResult<TestSource>> r0 =
                session.parseInitial(new CommandTrackedInput<>(initial, src0));
        assertTrue(r0.succeeded());
        assertEquals(3, r0.value().stageCount());
        ParsedChainResult<TestSource> initialRunSuffix = r0.value().tail();
        assertNotNull(initialRunSuffix);

        // Edit "1" -> "999" (length change delta = +2!)
        String edited = "execute if score @s a matches 999 run scoreboard players set @s obj 42";
        int runStartEdited = edited.indexOf("run "); // pos 34
        assertEquals(runStartInitial + 2, runStartEdited);

        TestSource src1 = new TestSource("runner", new ArrayList<>());
        ParseResult<ParsedChainResult<TestSource>> r1 = session.parseIncremental(
                new CommandTrackedInput<>(edited, src1),
                List.of(TextEdit.replace(idx1, idx1 + 1, "999"))
        );
        assertTrue(r1.succeeded());
        assertTrue(r1.stats().crossEditReuseHits() > 0, "Expected cross-edit reuse hits");

        // 1. O(1) suffix sharing: the ENTIRE `run scoreboard players set @s obj 42` suffix MUST be
        //    reused directly as a single cross-edit memo hit AND share the exact same immutable tail object!
        assertSame(initialRunSuffix, r1.value().tail(),
                "Post-redirect suffix `run scoreboard players set @s obj 42` must be shared identically without re-parsing");
        assertNotNull(r1.trace());
        assertTrue(hasReusedNode(r1.trace(), execRule.ruleId(), runStartEdited),
                "Derivation trace must show execRoot rule reused at shifted offset " + runStartEdited);
        // Verify rule executions dropped dramatically (only prefix nodes before `run` re-executed!)
        assertTrue(r1.stats().ruleExecutions() < r0.stats().ruleExecutions(),
                "Incremental re-parse must execute strictly fewer rules than initial parse: "
                        + r1.stats().ruleExecutions() + " vs " + r0.stats().ruleExecutions());

        // 2. Materialized ContextChain must have 100% exact rebased StringRanges matching real Brigadier!
        ContextChain<TestSource> materialized = r1.value().materialize(src1, edited);
        assertNotNull(materialized);
        assertChainsIdenticalAndExecuteSame(fx.dispatcher, edited, materialized, src1);
    }

    @Test
    void opaqueModArgReusedWithZeroAdditionalParseCallsAcrossEdit() throws CommandSyntaxException {
        // 1. Direct parse-call-counted TestUnknownModArg verifying 0 additional parse calls!
        AtomicInteger modArgParseCalls = new AtomicInteger();
        TestUnknownModArg delegateModArg = new TestUnknownModArg();
        ArgumentType<TestUnknownValue> countingModArg = new ArgumentType<>() {
            @Override
            public TestUnknownValue parse(StringReader reader) throws CommandSyntaxException {
                modArgParseCalls.incrementAndGet();
                return delegateModArg.parse(reader);
            }
        };

        CommandDispatcher<TestSource> disp = new CommandDispatcher<>();
        disp.register(LiteralArgumentBuilder.<TestSource>literal("modcmd")
                .then(RequiredArgumentBuilder.<TestSource, TestUnknownValue>argument("custom", countingModArg)
                        .then(RequiredArgumentBuilder.<TestSource, Integer>argument("val", IntegerArgumentType.integer())
                                .executes(ctx -> {
                                    int val = IntegerArgumentType.getInteger(ctx, "val");
                                    String txt = ctx.getArgument("custom", TestUnknownValue.class).text();
                                    ctx.getSource().log.add("modcmd:" + txt + ":" + val);
                                    return val;
                                }))));

        ProjectedCommandGrammar<TestSource> projected = new BrigadierGrammarProjector<TestSource>().project(disp);
        IncrementalSession<CommandTrackedInput<TestSource>, ParsedChainResult<TestSource>> session =
                new IncrementalSession<>(projected.grammar(), true);

        String s0 = "modcmd custom_val 42";
        TestSource src0 = new TestSource("runner", new ArrayList<>());
        ParseResult<ParsedChainResult<TestSource>> r0 = session.parseInitial(new CommandTrackedInput<>(s0, src0));
        assertTrue(r0.succeeded());
        assertEquals(1, modArgParseCalls.get(), "Initial parse must invoke opaque mod arg exactly once");

        // Edit "42" -> "99" at [18, 20)
        String s1 = "modcmd custom_val 99";
        TestSource src1 = new TestSource("runner", new ArrayList<>());
        ParseResult<ParsedChainResult<TestSource>> r1 = session.parseIncremental(
                new CommandTrackedInput<>(s1, src1),
                List.of(TextEdit.replace(18, 20, "99"))
        );
        assertTrue(r1.succeeded());
        assertEquals(1, modArgParseCalls.get(),
                "Editing `42` -> `99` MUST reuse opaque TestUnknownModArg with 0 additional parse calls!");
        assertTrue(r1.stats().crossEditReuseHits() >= 1);

        ContextChain<TestSource> chain1 = r1.value().materialize(src1, s1);
        assertNotNull(chain1);
        assertChainsIdenticalAndExecuteSame(disp, s1, chain1, src1);

        // 2. Also verify on TestBrigadierFixture's built-in `modcmd` and `teleport` (counting fx.coordsArg)!
        TestBrigadierFixture fx = new TestBrigadierFixture();
        ProjectedCommandGrammar<TestSource> fxProjected =
                new BrigadierGrammarProjector<TestSource>().project(fx.dispatcher, ArgumentGrammarRegistry.createDefault(), fx.unpacker);
        IncrementalSession<CommandTrackedInput<TestSource>, ParsedChainResult<TestSource>> fxSession =
                new IncrementalSession<>(fxProjected.grammar(), true);

        ParseResult<ParsedChainResult<TestSource>> fm0 =
                fxSession.parseInitial(new CommandTrackedInput<>("modcmd custom_val 42", src0));
        assertTrue(fm0.succeeded());
        ParseResult<ParsedChainResult<TestSource>> fm1 = fxSession.parseIncremental(
                new CommandTrackedInput<>("modcmd custom_val 99", src1),
                List.of(TextEdit.replace(18, 20, "99"))
        );
        assertTrue(fm1.succeeded());
        assertTrue(fm1.stats().crossEditReuseHits() >= 1,
                "Expected cross-edit memo reuse on TestBrigadierFixture's TestUnknownModArg");
        assertChainsIdenticalAndExecuteSame(fx.dispatcher, "modcmd custom_val 99",
                fm1.value().materialize(src1, "modcmd custom_val 99"), new TestSource("runner", new ArrayList<>()));

        // Verify fx.coordsArg is ALSO reused with 0 additional parse calls when editing rotation after coords!
        IncrementalSession<CommandTrackedInput<TestSource>, ParsedChainResult<TestSource>> tpSession =
                new IncrementalSession<>(fxProjected.grammar(), true);
        fx.coordsArg.parseCalls.set(0);
        String tp0 = "teleport @s 1 2 3 90 0";
        ParseResult<ParsedChainResult<TestSource>> tr0 = tpSession.parseInitial(new CommandTrackedInput<>(tp0, src0));
        assertTrue(tr0.succeeded());
        int callsAfterInitial = fx.coordsArg.parseCalls.get();
        assertTrue(callsAfterInitial >= 1);

        String tp1 = "teleport @s 1 2 3 180 -45";
        ParseResult<ParsedChainResult<TestSource>> tr1 = tpSession.parseIncremental(
                new CommandTrackedInput<>(tp1, src1),
                List.of(TextEdit.replace(18, 22, "180 -45"))
        );
        assertTrue(tr1.succeeded());
        // Note: `teleport @s` first tries `location` (coordsArg) at pos 9 (`@s` fails), which is ALSO cached!
        // And `targets -> location` at pos 12 (`1 2 3`) is ALSO cached! Total additional coordsArg parse calls == 0!
        assertEquals(callsAfterInitial, fx.coordsArg.parseCalls.get(),
                "Both failed `location` probe at @s and succeeded `1 2 3` must be reused with 0 additional coordsArg parse calls");
        assertChainsIdenticalAndExecuteSame(fx.dispatcher, tp1,
                tr1.value().materialize(src1, tp1), new TestSource("runner", new ArrayList<>()));
    }

    // =========================================================================
    // 7. ScopedBrigadierReader Modes, McArgUnpacker Unwrapping & Custom Factory
    // =========================================================================

    @Test
    void scopedBrigadierReaderStrictVsLenientGetStringAndGetReadTainting() {
        ArgumentType<String> idiomArg = reader -> {
            int start = reader.getCursor();
            while (reader.canRead() && reader.peek() != ' ') {
                reader.skip();
            }
            return reader.getString().substring(start, reader.getCursor());
        };
        ArgumentType<String> getReadArg = reader -> {
            while (reader.canRead() && reader.peek() != ' ') {
                reader.skip();
            }
            return reader.getRead();
        };

        // Lenient mode (default): reader.getString().substring(start, cursor) stays PURE!
        Dictionary<CommandTrackedInput<Void>> lenientDict = new Dictionary<>();
        NamedRule<CommandTrackedInput<Void>, Object> lenientRule =
                lenientDict.put(Atom.of("lenient"), new OpaqueArgumentRule<>(idiomArg, false));
        Grammar<CommandTrackedInput<Void>, Object> lenientGrammar = new Grammar<>(lenientDict, lenientRule);

        CommandTrackedInput<Void> in1 = new CommandTrackedInput<>("prefix token rest", null);
        in1.setCursor(7);
        IncrementalParseState<CommandTrackedInput<Void>> st1 = new IncrementalParseState<>(in1);
        assertEquals("token", lenientGrammar.parse(st1));
        assertTrue(st1.memoTable().get(7, lenientRule.ruleId()).pure(),
                "Default ScopedBrigadierReader must keep Brigadier getString().substring() idiom pure");
        assertEquals(6, st1.memoTable().get(7, lenientRule.ruleId()).examinedLength(),
                "examinedLength must cover 'token' + terminating space");

        // Strict mode: getString() taints the rule as IMPURE!
        Dictionary<CommandTrackedInput<Void>> strictDict = new Dictionary<>();
        NamedRule<CommandTrackedInput<Void>, Object> strictRule =
                strictDict.put(Atom.of("strict"), new OpaqueArgumentRule<>(idiomArg, true));
        Grammar<CommandTrackedInput<Void>, Object> strictGrammar = new Grammar<>(strictDict, strictRule);

        CommandTrackedInput<Void> in2 = new CommandTrackedInput<>("prefix token rest", null);
        in2.setCursor(7);
        IncrementalParseState<CommandTrackedInput<Void>> st2 = new IncrementalParseState<>(in2);
        assertEquals("token", strictGrammar.parse(st2));
        assertFalse(st2.memoTable().get(7, strictRule.ruleId()).pure(),
                "Strict ScopedBrigadierReader must taint rule on getString()");

        // getRead() at startPos == 0 stays PURE; getRead() at startPos > 0 taints!
        Dictionary<CommandTrackedInput<Void>> readDict = new Dictionary<>();
        NamedRule<CommandTrackedInput<Void>, Object> readRule =
                readDict.put(Atom.of("getRead"), new OpaqueArgumentRule<>(getReadArg, false));
        Grammar<CommandTrackedInput<Void>, Object> readGrammar = new Grammar<>(readDict, readRule);

        CommandTrackedInput<Void> atZero = new CommandTrackedInput<>("hello world", null);
        IncrementalParseState<CommandTrackedInput<Void>> stZero = new IncrementalParseState<>(atZero);
        assertEquals("hello", readGrammar.parse(stZero));
        assertTrue(stZero.memoTable().get(0, readRule.ruleId()).pure(),
                "getRead() when startPos == 0 must NOT falsely taint");

        CommandTrackedInput<Void> atOffset = new CommandTrackedInput<>("hello world", null);
        atOffset.setCursor(6);
        IncrementalParseState<CommandTrackedInput<Void>> stOff = new IncrementalParseState<>(atOffset);
        assertEquals("hello world", readGrammar.parse(stOff));
        assertFalse(stOff.memoTable().get(6, readRule.ruleId()).pure(),
                "getRead() when startPos > 0 reads from 0 and MUST taint");

        // Verify ScopedBrigadierReader exposes startPos and strict flag
        CommandTrackedInput<Void> sample = new CommandTrackedInput<>("abc def", null);
        sample.setCursor(4);
        ScopedBrigadierReader scoped = new ScopedBrigadierReader(sample);
        assertEquals(4, scoped.startPos());
        assertFalse(scoped.isStrictGetStringTaint());
        assertSame(sample, scoped.trackedInput());
    }

    @Test
    void unpackerUnwrapsBrigadierWrapperAndCustomFactoryTakesPriority() throws CommandSyntaxException {
        AtomicInteger wrapperParseCalls = new AtomicInteger();
        IntegerArgumentType innerInt = IntegerArgumentType.integer(1, 50);
        ArgumentType<Integer> wrappedInt = reader -> {
            wrapperParseCalls.incrementAndGet();
            return innerInt.parse(reader);
        };

        CommandDispatcher<TestSource> disp = new CommandDispatcher<>();
        disp.register(LiteralArgumentBuilder.<TestSource>literal("wrapped")
                .then(RequiredArgumentBuilder.<TestSource, Integer>argument("n", wrappedInt)
                        .executes(c -> {
                            int n = IntegerArgumentType.getInteger(c, "n");
                            c.getSource().log.add("wrapped:" + n);
                            return n;
                        })));
        disp.register(LiteralArgumentBuilder.<TestSource>literal("custom")
                .then(RequiredArgumentBuilder.<TestSource, TestUnknownValue>argument("tag", new TestUnknownModArg())
                        .executes(c -> {
                            String v = c.getArgument("tag", TestUnknownValue.class).text();
                            c.getSource().log.add("custom:" + v);
                            return 1;
                        })));

        TestBrigadierFixture fx = new TestBrigadierFixture();
        McArgUnpacker unwrappingUnpacker = new McArgUnpacker() {
            @Override
            public ArgumentType<?> unwrapBrigadierArgumentType(ArgumentType<?> type) {
                return type == wrappedInt ? innerInt : type;
            }
            @Override public ArgSpanKind classifyArgumentType(ArgumentType<?> t) { return fx.unpacker.classifyArgumentType(t); }
            @Override public CoordExpr unpackCoordinates(Object v) { return fx.unpacker.unpackCoordinates(v); }
            @Override public RotExpr unpackRotation(Object v) { return fx.unpacker.unpackRotation(v); }
            @Override public SelectorPlan unpackEntitySelector(Object v) { return fx.unpacker.unpackEntitySelector(v); }
            @Override public ScoreHolder unpackScoreHolders(Object v) { return fx.unpacker.unpackScoreHolders(v); }
            @Override public ScoreRange unpackIntRange(Object v) { return fx.unpacker.unpackIntRange(v); }
            @Override public NbtValue unpackNbtTag(Object v) { return fx.unpacker.unpackNbtTag(v); }
            @Override public CompiledPath unpackNbtPath(Object v) { return fx.unpacker.unpackNbtPath(v); }
            @Override public BlockMatcher unpackBlockMatcher(Object v) { return fx.unpacker.unpackBlockMatcher(v); }
            @Override public ResourceId unpackResourceId(Object v) { return fx.unpacker.unpackResourceId(v); }
            @Override public int unpackSwizzle(Object v) { return fx.unpacker.unpackSwizzle(v); }
            @Override public ScoreArithKind unpackScoreOp(Object v) { return fx.unpacker.unpackScoreOp(v); }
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

        AtomicInteger customFactoryRuleHits = new AtomicInteger();
        ArgumentGrammarRegistry registry = ArgumentGrammarRegistry.createDefault()
                .register(new ArgumentGrammarRegistry.ArgumentRuleFactory() {
                    @Override
                    public <S> NamedRule<CommandTrackedInput<S>, Object> createRule(
                            Dictionary<CommandTrackedInput<S>> dict,
                            ArgumentType<?> argType,
                            McArgUnpacker unpacker
                    ) {
                        if (argType instanceof TestUnknownModArg) {
                            return dict.put(Atom.of("custom:mod_arg"), state -> {
                                customFactoryRuleHits.incrementAndGet();
                                CommandTrackedInput<S> in = state.input();
                                int start = in.cursor();
                                while (in.canRead() && in.peek() != ' ') {
                                    in.skip();
                                }
                                if (in.cursor() == start) {
                                    return null;
                                }
                                return new TestUnknownValue(in.substring(start, in.cursor()));
                            });
                        }
                        return null;
                    }
                });

        ProjectedCommandGrammar<TestSource> projected =
                new BrigadierGrammarProjector<TestSource>().project(disp, registry, unwrappingUnpacker);

        // `wrapped 25` must use the unwrapped built-in Packrat IntegerArgumentType rule (0 calls to wrappedInt.parse!)
        TestSource src = new TestSource("runner", new ArrayList<>());
        ContextChain<TestSource> wrappedChain = projected.parseAndMaterialize("wrapped 25", src);
        assertNotNull(wrappedChain);
        assertEquals(0, wrapperParseCalls.get(),
                "Unwrapped Brigadier IntegerArgumentType must execute native Packrat rule without invoking wrapper.parse");
        assertEquals(25, wrappedChain.executeAll(src, (c, ok, r) -> {}));
        assertNull(projected.parseAndMaterialize("wrapped 51", src), "Bounds check max=50 must hold");
        assertNull(projected.parseAndMaterialize("wrapped 0", src), "Bounds check min=1 must hold");

        // `custom hello` must dispatch through our registered custom ArgumentRuleFactory
        ContextChain<TestSource> customChain = projected.parseAndMaterialize("custom hello", src);
        assertNotNull(customChain);
        assertEquals(1, customFactoryRuleHits.get());
        customChain.executeAll(src, (c, ok, r) -> {});
        assertEquals(List.of("wrapped:25", "custom:hello"), src.log);
    }

    // =========================================================================
    // 8. Multi-Edit Sequences, Source-Less Mode, Redirect Commit & Fuzz Parity
    // =========================================================================

    @Test
    void incrementalMultiEditSequenceMatchesRealBrigadierAtEveryStep() throws CommandSyntaxException {
        TestBrigadierFixture fx = new TestBrigadierFixture();
        ProjectedCommandGrammar<TestSource> projected =
                new BrigadierGrammarProjector<TestSource>().project(fx.dispatcher, ArgumentGrammarRegistry.createDefault(), fx.unpacker);

        IncrementalSession<CommandTrackedInput<TestSource>, ParsedChainResult<TestSource>> session =
                new IncrementalSession<>(projected.grammar(), true);

        String s0 = "execute as @e positioned 1 2 3 if entity @s run scoreboard players set @s obj 42";
        ParseResult<ParsedChainResult<TestSource>> r0 =
                session.parseInitial(new CommandTrackedInput<>(s0, new TestSource("runner", new ArrayList<>())));
        assertTrue(r0.succeeded());
        ParsedChainResult<TestSource> origRunTail = r0.value().tail().tail().tail(); // `run scoreboard ...`
        assertChainsIdenticalAndExecuteSame(fx.dispatcher, s0,
                r0.value().materialize(new TestSource("runner", new ArrayList<>()), s0),
                new TestSource("runner", new ArrayList<>()));

        // Edit 1: change `1 2 3` -> `~10 ~20 ~-30` (length +7): `if entity @s run scoreboard ...` reused!
        int pos123 = s0.indexOf("1 2 3");
        String s1 = s0.substring(0, pos123) + "~10 ~20 ~-30" + s0.substring(pos123 + 5);
        ParseResult<ParsedChainResult<TestSource>> r1 = session.parseIncremental(
                new CommandTrackedInput<>(s1, new TestSource("runner", new ArrayList<>())),
                List.of(TextEdit.replace(pos123, pos123 + 5, "~10 ~20 ~-30"))
        );
        assertTrue(r1.succeeded());
        assertSame(origRunTail, r1.value().tail().tail().tail(), "run suffix must stay structurally shared");
        assertTrue(r1.stats().crossEditReuseHits() > 0);
        assertChainsIdenticalAndExecuteSame(fx.dispatcher, s1,
                r1.value().materialize(new TestSource("runner", new ArrayList<>()), s1),
                new TestSource("runner", new ArrayList<>()));

        // Edit 2: break syntax by appending a trailing space -> MUST FAIL
        String s2 = s1 + " ";
        ParseResult<ParsedChainResult<TestSource>> r2 = session.parseIncremental(
                new CommandTrackedInput<>(s2, new TestSource("runner", new ArrayList<>())),
                List.of(TextEdit.insert(s1.length(), " "))
        );
        assertFalse(r2.succeeded());

        // Edit 3: delete the trailing space and replace `42` -> `-999` -> MUST SUCCEED with exact parity
        int pos42 = s2.indexOf("42");
        String s3 = s2.substring(0, pos42) + "-999";
        ParseResult<ParsedChainResult<TestSource>> r3 = session.parseIncremental(
                new CommandTrackedInput<>(s3, new TestSource("runner", new ArrayList<>())),
                List.of(TextEdit.replace(pos42, s2.length(), "-999"))
        );
        assertTrue(r3.succeeded());
        assertChainsIdenticalAndExecuteSame(fx.dispatcher, s3,
                r3.value().materialize(new TestSource("runner", new ArrayList<>()), s3),
                new TestSource("runner", new ArrayList<>()));

        // Edit 4: flip `ambig 42` -> `ambig hello` -> `ambig 100`
        IncrementalSession<CommandTrackedInput<TestSource>, ParsedChainResult<TestSource>> ambigSession =
                new IncrementalSession<>(projected.grammar(), false);
        String a0 = "ambig 42";
        ParseResult<ParsedChainResult<TestSource>> ar0 =
                ambigSession.parseInitial(new CommandTrackedInput<>(a0, new TestSource("runner", new ArrayList<>())));
        assertTrue(ar0.succeeded());
        assertChainsIdenticalAndExecuteSame(fx.dispatcher, a0,
                ar0.value().materialize(new TestSource("runner", new ArrayList<>()), a0),
                new TestSource("runner", new ArrayList<>()));

        String a1 = "ambig hello";
        ParseResult<ParsedChainResult<TestSource>> ar1 = ambigSession.parseIncremental(
                new CommandTrackedInput<>(a1, new TestSource("runner", new ArrayList<>())),
                List.of(TextEdit.replace(6, 8, "hello"))
        );
        assertTrue(ar1.succeeded());
        assertChainsIdenticalAndExecuteSame(fx.dispatcher, a1,
                ar1.value().materialize(new TestSource("runner", new ArrayList<>()), a1),
                new TestSource("runner", new ArrayList<>()));

        String a2 = "ambig 100";
        ParseResult<ParsedChainResult<TestSource>> ar2 = ambigSession.parseIncremental(
                new CommandTrackedInput<>(a2, new TestSource("runner", new ArrayList<>())),
                List.of(TextEdit.replace(6, 11, "100"))
        );
        assertTrue(ar2.succeeded());
        assertChainsIdenticalAndExecuteSame(fx.dispatcher, a2,
                ar2.value().materialize(new TestSource("runner", new ArrayList<>()), a2),
                new TestSource("runner", new ArrayList<>()));
    }

    @Test
    void sourceLessModeAndRedirectArgumentCommitMatchBrigadier() throws CommandSyntaxException {
        TestBrigadierFixture fx = new TestBrigadierFixture();
        ProjectedCommandGrammar<TestSource> projected =
                new BrigadierGrammarProjector<TestSource>().project(fx.dispatcher, ArgumentGrammarRegistry.createDefault(), fx.unpacker);

        // Source-less parse (`source == null`) succeeds and materializes cleanly with a concrete source later!
        String cmd = "execute if entity @s run scoreboard players set @s obj 12";
        ParseResult<ParsedChainResult<TestSource>> sourceLess = projected.parse(cmd, null);
        assertTrue(sourceLess.succeeded());
        TestSource concreteSrc = new TestSource("late_src", new ArrayList<>());
        ContextChain<TestSource> materialized = sourceLess.value().materialize(concreteSrc, cmd);
        assertNotNull(materialized);
        assertChainsIdenticalAndExecuteSame(fx.dispatcher, cmd, materialized, concreteSrc);

        // Redirect-argument commit parity: when arg1 has a redirect and parses its token followed by ' ',
        // Brigadier commits to arg1's redirect target and NEVER backtracks to sibling arg2!
        CommandDispatcher<TestSource> disp = new CommandDispatcher<>();
        CommandNode<TestSource> subTarget = disp.register(LiteralArgumentBuilder.<TestSource>literal("sub")
                .then(LiteralArgumentBuilder.<TestSource>literal("yes")
                        .executes(c -> {
                            c.getSource().log.add("redir:yes");
                            return 1;
                        })));
        disp.register(LiteralArgumentBuilder.<TestSource>literal("forkarg")
                .then(RequiredArgumentBuilder.<TestSource, Integer>argument("n", IntegerArgumentType.integer())
                        .redirect(subTarget))
                .then(RequiredArgumentBuilder.<TestSource, String>argument("w", StringArgumentType.word())
                        .then(LiteralArgumentBuilder.<TestSource>literal("fallback")
                                .executes(c -> {
                                    c.getSource().log.add("fallback:" + StringArgumentType.getString(c, "w"));
                                    return 2;
                                }))));

        ProjectedCommandGrammar<TestSource> forkProj = new BrigadierGrammarProjector<TestSource>().project(disp);
        assertFullParity(disp, forkProj, "forkarg 42 yes", true, () -> new TestSource("runner", new ArrayList<>()));
        assertFullParity(disp, forkProj, "forkarg 42 fallback", false, () -> new TestSource("runner", new ArrayList<>()));
        assertFullParity(disp, forkProj, "forkarg abc fallback", true, () -> new TestSource("runner", new ArrayList<>()));
    }

    @Test
    void randomizedIncrementalEditFuzzMatchesBrigadier100Percent() throws CommandSyntaxException {
        TestBrigadierFixture fx = new TestBrigadierFixture();
        ProjectedCommandGrammar<TestSource> projected =
                new BrigadierGrammarProjector<TestSource>().project(fx.dispatcher, ArgumentGrammarRegistry.createDefault(), fx.unpacker);

        String[] seeds = {
                "execute if score @s a matches 1..5 run scoreboard players set @s obj 42",
                "teleport @s 1 2 3 90 0",
                "tp @s 1 2 3 facing entity @p eyes",
                "scalar_test 10 20 3.5 4.5 true abc \"hi\"",
                "data modify storage ns:id a.b set value {k:1}",
                "say hello world"
        };
        String[] snippets = {
                "", " ", "  ", "0", "999", "-5", "1..10", "@s", "@p", "abc", "\"true\"",
                "if entity @s ", "run ", "facing ", "!"
        };

        java.util.Random rng = new java.util.Random(0x5EED_C0DE_2026L);
        for (String seed : seeds) {
            IncrementalSession<CommandTrackedInput<TestSource>, ParsedChainResult<TestSource>> session =
                    new IncrementalSession<>(projected.grammar(), false);
            String current = seed;
            TestSource initSrc = new TestSource("fuzz", new ArrayList<>());
            ParseResult<ParsedChainResult<TestSource>> initRes =
                    session.parseInitial(new CommandTrackedInput<>(current, initSrc));
            verifyAgainstBrigadier(fx.dispatcher, current, initRes);

            for (int step = 0; step < 25; step++) {
                int len = current.length();
                int start = len == 0 ? 0 : rng.nextInt(len + 1);
                int end = start + (start < len ? rng.nextInt(Math.min(6, len - start) + 1) : 0);
                String repl = snippets[rng.nextInt(snippets.length)];
                String next = current.substring(0, start) + repl + current.substring(end);
                TextEdit edit = TextEdit.replace(start, end, repl);

                ParseResult<ParsedChainResult<TestSource>> incRes = session.parseIncremental(
                        new CommandTrackedInput<>(next, new TestSource("fuzz", new ArrayList<>())),
                        List.of(edit)
                );
                verifyAgainstBrigadier(fx.dispatcher, next, incRes);
                current = next;
            }
        }
    }

    private static void verifyAgainstBrigadier(
            CommandDispatcher<TestSource> dispatcher,
            String command,
            ParseResult<ParsedChainResult<TestSource>> packratRes
    ) throws CommandSyntaxException {
        TestSource brigSrc = new TestSource("fuzz", new ArrayList<>());
        TestSource packSrc = new TestSource("fuzz", new ArrayList<>());

        ParseResults<TestSource> brigParsed = dispatcher.parse(command, brigSrc);
        ContextChain<TestSource> brigChain = null;
        if (brigParsed.getExceptions().isEmpty() && !brigParsed.getReader().canRead()) {
            brigChain = ContextChain.tryFlatten(brigParsed.getContext().build(command)).orElse(null);
        }
        ContextChain<TestSource> packChain = packratRes.succeeded()
                ? packratRes.value().materialize(packSrc, command)
                : null;

        assertEquals(brigChain != null, packChain != null,
                "Fuzz parity mismatch on `" + command + "`");
        if (brigChain != null) {
            assertContextChainsEqual(command, brigChain, packChain);
        }
    }

    // =========================================================================
    // Differential Parity & Trace Helpers
    // =========================================================================

    private static <S> void assertFullParity(
            CommandDispatcher<S> dispatcher,
            ProjectedCommandGrammar<S> projected,
            String command,
            boolean expectedSuccess,
            Supplier<S> sourceFactory
    ) throws CommandSyntaxException {
        S brigSrc = sourceFactory.get();
        S packratSrc = sourceFactory.get();

        // 1. Real Brigadier parse + ContextChain.tryFlatten
        ParseResults<S> brigParsed = dispatcher.parse(command, brigSrc);
        ContextChain<S> brigChain = null;
        if (brigParsed.getExceptions().isEmpty() && !brigParsed.getReader().canRead()) {
            Optional<ContextChain<S>> flat = ContextChain.tryFlatten(brigParsed.getContext().build(command));
            brigChain = flat.orElse(null);
        }

        // 2. Projected Packrat parse + materialize
        ParseResult<ParsedChainResult<S>> packratParsed = projected.parse(command, packratSrc);
        ContextChain<S> packratChain = packratParsed.succeeded()
                ? packratParsed.value().materialize(packratSrc, command)
                : null;

        assertEquals(expectedSuccess, brigChain != null,
                "Brigadier expectation mismatch on command: `" + command + "`");
        assertEquals(brigChain != null, packratChain != null,
                "Packrat vs Brigadier success mismatch on command: `" + command + "`");

        if (brigChain == null) {
            return;
        }

        assertContextChainsEqual(command, brigChain, packratChain);

        // Execute both chains and compare return values, ResultConsumer events, and source logs!
        List<String> brigEvents = new ArrayList<>();
        List<String> packratEvents = new ArrayList<>();
        ResultConsumer<S> brigConsumer = (ctx, ok, res) -> brigEvents.add(ok + ":" + res);
        ResultConsumer<S> packratConsumer = (ctx, ok, res) -> packratEvents.add(ok + ":" + res);

        int brigResult = brigChain.executeAll(brigSrc, brigConsumer);
        int packratResult = packratChain.executeAll(packratSrc, packratConsumer);

        assertEquals(brigResult, packratResult, "executeAll return value mismatch on: `" + command + "`");
        assertEquals(brigEvents, packratEvents, "ResultConsumer events mismatch on: `" + command + "`");
        if (brigSrc instanceof TestSource bs && packratSrc instanceof TestSource ps) {
            assertEquals(bs.log, ps.log, "Execution log mismatch on: `" + command + "`");
        }
    }

    private static <S> void assertChainsIdenticalAndExecuteSame(
            CommandDispatcher<S> dispatcher,
            String command,
            ContextChain<S> packratChain,
            S packratSrc
    ) throws CommandSyntaxException {
        S brigSrc = createFreshSource(packratSrc);
        ParseResults<S> brigParsed = dispatcher.parse(command, brigSrc);
        assertTrue(brigParsed.getExceptions().isEmpty() && !brigParsed.getReader().canRead(),
                "Expected Brigadier to accept: `" + command + "`");
        ContextChain<S> brigChain = ContextChain.tryFlatten(brigParsed.getContext().build(command))
                .orElseThrow(() -> new AssertionError("Brigadier chain not executable: `" + command + "`"));

        assertContextChainsEqual(command, brigChain, packratChain);

        int brigRet = brigChain.executeAll(brigSrc, (c, ok, r) -> {});
        int packratRet = packratChain.executeAll(packratSrc, (c, ok, r) -> {});
        assertEquals(brigRet, packratRet, "executeAll mismatch on: `" + command + "`");
        if (brigSrc instanceof TestSource bs && packratSrc instanceof TestSource ps) {
            assertEquals(bs.log, ps.log, "Execution log mismatch on: `" + command + "`");
        }
    }

    @SuppressWarnings("unchecked")
    private static <S> S createFreshSource(S template) {
        if (template instanceof TestSource ts) {
            return (S) new TestSource(ts.name, new ArrayList<>());
        }
        return template;
    }

    private static <S> void assertContextChainsEqual(
            String command,
            ContextChain<S> expected,
            ContextChain<S> actual
    ) {
        ContextChain<S> ec = expected;
        ContextChain<S> ac = actual;
        int stageIdx = 0;
        while (ec != null && ac != null) {
            assertEquals(ec.getStage(), ac.getStage(),
                    "Stage kind mismatch at stage " + stageIdx + " for `" + command + "`");
            assertCommandContextsEqual(command, stageIdx, ec.getTopContext(), ac.getTopContext());
            ec = ec.nextStage();
            ac = ac.nextStage();
            stageIdx++;
        }
        assertNull(ec, "Expected chain has more stages than actual for `" + command + "`");
        assertNull(ac, "Actual chain has more stages than expected for `" + command + "`");

        // Also walk the CommandContext.getChild() chain directly from top context!
        CommandContext<S> eCtx = expected.getTopContext();
        CommandContext<S> aCtx = actual.getTopContext();
        int childIdx = 0;
        while (eCtx != null && aCtx != null) {
            assertCommandContextsEqual(command, childIdx, eCtx, aCtx);
            eCtx = eCtx.getChild();
            aCtx = aCtx.getChild();
            childIdx++;
        }
        assertNull(eCtx, "Expected child link longer than actual for `" + command + "`");
        assertNull(aCtx, "Actual child link longer than expected for `" + command + "`");
    }

    private static <S> void assertCommandContextsEqual(
            String command,
            int stageIdx,
            CommandContext<S> expected,
            CommandContext<S> actual
    ) {
        String ctx = "stage " + stageIdx + " of `" + command + "`";
        assertSame(expected.getRootNode(), actual.getRootNode(), "rootNode mismatch at " + ctx);
        assertEquals(expected.getRange(), actual.getRange(), "range mismatch at " + ctx);
        assertEquals(expected.getInput(), actual.getInput(), "input mismatch at " + ctx);
        assertSame(expected.getCommand(), actual.getCommand(), "command mismatch at " + ctx);
        assertSame(expected.getRedirectModifier(), actual.getRedirectModifier(), "modifier mismatch at " + ctx);
        assertEquals(expected.isForked(), actual.isForked(), "forks mismatch at " + ctx);

        List<ParsedCommandNode<S>> eNodes = expected.getNodes();
        List<ParsedCommandNode<S>> aNodes = actual.getNodes();
        assertEquals(eNodes.size(), aNodes.size(), "node count mismatch at " + ctx);
        for (int i = 0; i < eNodes.size(); i++) {
            ParsedCommandNode<S> en = eNodes.get(i);
            ParsedCommandNode<S> an = aNodes.get(i);
            assertSame(en.getNode(), an.getNode(), "node[" + i + "] identity mismatch at " + ctx);
            assertEquals(en.getRange(), an.getRange(), "node[" + i + "] range mismatch at " + ctx);
            if (en.getNode() instanceof ArgumentCommandNode<?, ?> argNode) {
                Object ev = expected.getArgument(argNode.getName(), Object.class);
                Object av = actual.getArgument(argNode.getName(), Object.class);
                assertEquals(ev, av, "arg `" + argNode.getName() + "` value mismatch at " + ctx);
            }
        }
    }

    private static boolean hasReusedNode(DerivationNode node, int ruleId, int startPos) {
        if (node == null) {
            return false;
        }
        if (node.ruleId() == ruleId && node.startPos() == startPos && node.reusedFromPrevious()) {
            return true;
        }
        for (DerivationNode child : node.children()) {
            if (hasReusedNode(child, ruleId, startPos)) {
                return true;
            }
        }
        return false;
    }
}
