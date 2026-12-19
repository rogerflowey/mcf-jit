package com.mcfjit.frontend;

import com.mcfjit.frontend.TestBrigadierFixture.TestCompoundTag;
import com.mcfjit.frontend.TestBrigadierFixture.TestCoords;
import com.mcfjit.frontend.TestBrigadierFixture.TestNumTag;
import com.mcfjit.frontend.TestBrigadierFixture.TestSource;
import com.mcfjit.frontend.TestBrigadierFixture.TestStrTag;
import com.mcfjit.frontend.template.ArgBinder;
import com.mcfjit.frontend.template.PolymorphicMacroCache;
import com.mcfjit.frontend.template.StringTemplateParser;
import com.mcfjit.frontend.template.TemplateArgumentMap;
import com.mcfjit.frontend.template.TemplateCommandParser;
import com.mcfjit.frontend.template.TemplateContextChain;
import com.mojang.brigadier.ResultConsumer;
import com.mojang.brigadier.context.ContextChain;
import com.mojang.brigadier.context.ParsedArgument;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Real-Brigadier test suite covering {@link StringTemplateParser}, {@link TemplateCommandParser},
 * {@link TemplateArgumentMap}, {@link TemplateContextChain}, injection guards, and
 * {@link PolymorphicMacroCache}.
 */
final class TemplateCommandParserTest {

    private static final ResultConsumer<TestSource> NOOP_CONSUMER = (ctx, success, result) -> {};
    private TestBrigadierFixture fx;
    private TemplateCommandParser parser;
    private TestSource compileSource;

    @BeforeEach
    void setUp() {
        fx = new TestBrigadierFixture();
        parser = new TemplateCommandParser();
        compileSource = new TestSource("compile", new ArrayList<>());
    }

    // ---- 1. StringTemplateParser ----

    @Test
    void stringTemplateParserHandlesVariablesEscapesAndValidation() {
        var parsed = StringTemplateParser.parse("say hello $(user_1) score=$(val)");
        assertEquals(List.of("say hello ", " score=", ""), parsed.segments());
        assertEquals(List.of("user_1", "val"), parsed.variables());
        assertEquals("say hello Steve score=42", parsed.substitute(List.of("Steve", "42")));

        // Exact Vanilla `$$` behavior: `$` not followed by `(` stays literal `$`; `$$(` -> `$` + `$(var)`.
        var escaped = StringTemplateParser.parse("say $$(x) $$100 $end");
        assertEquals(List.of("say $", " $$100 $end"), escaped.segments());
        assertEquals(List.of("x"), escaped.variables());
        assertEquals("say $ok $$100 $end", escaped.substitute(Map.of("x", "ok")));

        // Raw `.mcfunction` macro line prefix: `$$(cmd)` strips leading `$` -> `$(cmd)`.
        var rawMacro = StringTemplateParser.parseMacroLine("$$(cmd) @s");
        assertEquals(List.of("cmd"), rawMacro.variables());
        assertEquals("say @s", rawMacro.substitute(Map.of("cmd", "say")));

        // Partial substitution for PolymorphicMacroCache.
        var partial = StringTemplateParser.parse("scoreboard players $(op) @s obj $(val)");
        assertEquals("scoreboard players add @s obj $(val)", partial.substitutePartial(Map.of("op", "add")));

        // Error cases.
        assertThrows(IllegalArgumentException.class, () -> StringTemplateParser.parse("say $(unclosed"));
        assertThrows(IllegalArgumentException.class, () -> StringTemplateParser.parse("say $()"));
        assertThrows(IllegalArgumentException.class, () -> StringTemplateParser.parse("say $(bad-name)"));
        assertThrows(IllegalArgumentException.class, () -> StringTemplateParser.parseStrictMacro("say static"));

        // Line continuation joining.
        var joined = StringTemplateParser.preprocessLines(List.of(
                "# comment",
                "",
                "$execute as @e \\",
                "run say $(x)"
        ));
        assertEquals(1, joined.size());
        assertEquals(3, joined.get(0).lineNumber());
        assertEquals("$execute as @e run say $(x)", joined.get(0).text());
    }

    // ---- 2. Scalar Binders & Zero-HashMap TemplateArgumentMap Execution ----

    @Test
    void scalarMacrosBindDirectlyAndExecuteRealBrigadierCommand() throws CommandSyntaxException {
        Optional<TemplateContextChain<TestSource>> opt = parser.parse(
                fx.dispatcher,
                "scalar_test $(i) $(l) $(d) $(f) $(b) $(w) $(q)",
                compileSource,
                fx.unpacker
        );
        assertTrue(opt.isPresent());
        TemplateContextChain<TestSource> chain = opt.get();
        assertEquals(7, chain.executableStage().dynamicArgCount());
        assertInstanceOf(ArgBinder.IntBinder.class, chain.executableStage().dynamicBinder("i"));
        assertInstanceOf(ArgBinder.LongBinder.class, chain.executableStage().dynamicBinder("l"));
        assertInstanceOf(ArgBinder.DoubleBinder.class, chain.executableStage().dynamicBinder("d"));
        assertInstanceOf(ArgBinder.FloatBinder.class, chain.executableStage().dynamicBinder("f"));
        assertInstanceOf(ArgBinder.BoolBinder.class, chain.executableStage().dynamicBinder("b"));
        assertInstanceOf(ArgBinder.WordBinder.class, chain.executableStage().dynamicBinder("w"));
        assertInstanceOf(ArgBinder.QuotableStringBinder.class, chain.executableStage().dynamicBinder("q"));

        List<String> log = new ArrayList<>();
        TestSource src = new TestSource("runner", log);
        ContextChain<TestSource> live = chain.instantiate(src, Map.of(
                "i", new TestNumTag(42),
                "l", new TestNumTag(999L),
                "d", new TestNumTag(-12.5),
                "f", new TestNumTag(3.25f),
                "b", new TestStrTag("true"),
                "w", new TestStrTag("alpha_1"),
                "q", new TestStrTag("beta_2")
        ), fx.unpacker);
        assertNotNull(live);

        int res = live.executeAll(src, NOOP_CONSUMER);
        assertEquals(1, res);
        assertEquals(List.of("42,999,-12.5,3.25,true,alpha_1,beta_2"), log);

        // Out-of-bounds integer fails closed to null (triggers Vanilla fallback).
        assertNull(chain.instantiate(src, Map.of(
                "i", new TestNumTag(101), // max is 100!
                "l", new TestNumTag(1L),
                "d", new TestNumTag(0.0),
                "f", new TestNumTag(1.0f),
                "b", new TestStrTag("true"),
                "w", new TestStrTag("ok"),
                "q", new TestStrTag("ok")
        ), fx.unpacker));
    }

    @Test
    void templateArgumentMapLookupAndEntriesWithoutHashMap() {
        ParsedArgument<TestSource, String> staticArg = new ParsedArgument<>(0, 3, "obj");
        @SuppressWarnings("unchecked")
        TemplateArgumentMap<TestSource> template = TemplateArgumentMap.createTemplate(
                new String[]{"objective", "score"},
                new ParsedArgument[]{staticArg, null},
                new int[]{-1, 0}
        );

        ParsedArgument<TestSource, Integer> dyn1 = new ParsedArgument<>(4, 10, 77);
        @SuppressWarnings("unchecked")
        TemplateArgumentMap<TestSource> bound1 = template.withDynamicValues(new ParsedArgument[]{dyn1});
        assertEquals("obj", bound1.get("objective").getResult());
        assertEquals(77, bound1.get("score").getResult());
        assertNull(bound1.get("missing"));
        assertEquals(2, bound1.size());
        assertEquals(2, bound1.entrySet().size());

        // Second instantiation shares static arrays cleanly with different dynamic value.
        ParsedArgument<TestSource, Integer> dyn2 = new ParsedArgument<>(4, 10, 99);
        @SuppressWarnings("unchecked")
        TemplateArgumentMap<TestSource> bound2 = template.withDynamicValues(new ParsedArgument[]{dyn2});
        assertEquals(99, bound2.get("score").getResult());
        assertEquals(77, bound1.get("score").getResult());
    }

    // ---- 3. 3-Token Vec3, 2-Token Rot/Vec2, & Single $(pos) ----

    @Test
    void vec3AndRotMacrosUseDirectZeroParseConstructors() throws CommandSyntaxException {
        Optional<TemplateContextChain<TestSource>> opt = parser.parse(
                fx.dispatcher,
                "teleport @s ~$(dx) ~ ~$(dz) $(yaw) ~$(dp)",
                compileSource,
                fx.unpacker
        );
        assertTrue(opt.isPresent());
        TemplateContextChain<TestSource> chain = opt.get();
        assertInstanceOf(ArgBinder.Vec3CoordsBinder.class, chain.executableStage().dynamicBinder("location"));
        assertInstanceOf(ArgBinder.Vec2OrRotBinder.class, chain.executableStage().dynamicBinder("rotation"));

        int coordsParsesBefore = fx.coordsArg.parseCalls.get();
        int rotParsesBefore = fx.rotArg.parseCalls.get();

        List<String> log = new ArrayList<>();
        TestSource src = new TestSource("p", log);
        ContextChain<TestSource> live = chain.instantiate(src, Map.of(
                "dx", new TestNumTag(1.5),
                "dz", new TestNumTag(-2.0),
                "yaw", new TestNumTag(90.0f),
                "dp", new TestNumTag(15.0f)
        ), fx.unpacker);
        assertNotNull(live);
        live.executeAll(src, NOOP_CONSUMER);

        // Verify ZERO calls to ArgumentType.parse and direct constructor calls used!
        assertEquals(coordsParsesBefore, fx.coordsArg.parseCalls.get(), "Vec3CoordsBinder must not re-parse numeric inputs");
        assertEquals(rotParsesBefore, fx.rotArg.parseCalls.get(), "Vec2OrRotBinder must not re-parse numeric inputs");
        assertEquals(1, fx.unpacker.makeVec3Calls.get());
        assertEquals(1, fx.unpacker.makeRotCalls.get());
        assertEquals(1, log.size());
        assertTrue(log.get(0).contains("1.5") && log.get(0).contains("-2.0") && log.get(0).contains("90.0"));

        // Vec2 (non-rotation) calls makeVec2Coordinates!
        var vec2Opt = parser.parse(fx.dispatcher, "vec2_cmd $(x) ~$(z)", compileSource, fx.unpacker);
        assertTrue(vec2Opt.isPresent());
        var vec2Live = vec2Opt.get().instantiate(src, Map.of("x", new TestNumTag(4.0), "z", new TestNumTag(5.0)), fx.unpacker);
        assertNotNull(vec2Live);
        vec2Live.executeAll(src, NOOP_CONSUMER);
        assertEquals(1, fx.unpacker.makeVec2Calls.get());
    }

    @Test
    void singlePosMacroTokenWorksInsideExecutePositioned() throws CommandSyntaxException {
        var opt = parser.parse(fx.dispatcher, "execute positioned $(pos) run say arrived", compileSource, fx.unpacker);
        assertTrue(opt.isPresent());
        List<String> log = new ArrayList<>();
        TestSource src = new TestSource("p", log);
        var live = opt.get().instantiate(src, Map.of("pos", new TestStrTag("10 64 -5")), fx.unpacker);
        assertNotNull(live);
        live.executeAll(src, NOOP_CONSUMER);
        assertEquals(List.of("say:p:arrived"), log);

        // Injection via trailing tokens in $(pos) MUST be caught and rejected!
        assertNull(opt.get().instantiate(src, Map.of("pos", new TestStrTag("10 64 -5 run say hacked")), fx.unpacker));
    }

    // ---- 4. Balanced-Delimiter Partial Tokens, CompoundTag Zero-Parse, & Redirects ----

    @Test
    void balancedDelimitersAndRedirectsParseAndExecuteCleanly() throws CommandSyntaxException {
        // 4a. Nested selector + redirect + greedy tail
        var selOpt = parser.parse(fx.dispatcher, "execute as @e[tag=$(t)] run say hello $(name)!", compileSource, fx.unpacker);
        assertTrue(selOpt.isPresent());
        List<String> log = new ArrayList<>();
        TestSource src = new TestSource("root", log);
        var live = selOpt.get().instantiate(src, Map.of(
                "t", new TestStrTag("boss"),
                "name", new TestStrTag("Alex")
        ), fx.unpacker);
        assertNotNull(live);
        live.executeAll(src, NOOP_CONSUMER);
        assertEquals(List.of("say:@e[tag=boss]#1:hello Alex!", "say:@e[tag=boss]#2:hello Alex!"), log);

        // 4b. NBT path arr[$(i)].x + SNBT compound {Health:$(hp)f}
        var dataOpt = parser.parse(fx.dispatcher, "data modify storage ns:s arr[$(i)].x set value {Health:$(hp)f}", compileSource, fx.unpacker);
        assertTrue(dataOpt.isPresent());
        log.clear();
        var dataLive = dataOpt.get().instantiate(src, Map.of("i", new TestNumTag(3), "hp", new TestNumTag(20)), fx.unpacker);
        assertNotNull(dataLive);
        dataLive.executeAll(src, NOOP_CONSUMER);
        assertEquals(1, log.size());
        assertTrue(log.get(0).startsWith("data:set:arr[3].x="));

        // 4c. Block state property stone[facing=$(f)]
        var blkOpt = parser.parse(fx.dispatcher, "setblock ~ ~ ~ minecraft:stone[facing=$(f)] replace", compileSource, fx.unpacker);
        assertTrue(blkOpt.isPresent());
        var blkLive = blkOpt.get().instantiate(src, Map.of("f", new TestStrTag("north")), fx.unpacker);
        assertNotNull(blkLive);

        // 4d. Pure $(nbt) on CompoundTag -> zero-parse CompoundTagBinder!
        var cmpOpt = parser.parse(fx.dispatcher, "data merge storage ns:s $(nbt)", compileSource, fx.unpacker);
        assertTrue(cmpOpt.isPresent());
        assertInstanceOf(ArgBinder.CompoundTagBinder.class, cmpOpt.get().executableStage().dynamicBinder("nbt"));
        int parsesBefore = fx.compoundArg.parseCalls.get();
        TestCompoundTag inputTag = new TestCompoundTag(Map.of("k", 7));
        log.clear();
        var cmpLive = cmpOpt.get().instantiate(src, Map.of("nbt", inputTag), fx.unpacker);
        assertNotNull(cmpLive);
        cmpLive.executeAll(src, NOOP_CONSUMER);
        assertEquals(parsesBefore, fx.compoundArg.parseCalls.get(), "CompoundTagBinder must copy directly without SNBT re-parse");
        assertEquals(1, fx.unpacker.copyCompoundCalls.get());
        assertEquals(List.of("data:merge:{k:7}"), log);
    }

    // ---- 5. Fail-Closed Invariants (Ambiguity, Unknown ArgType, Injection Guard) ----

    @Test
    void failClosedRejectsAmbiguousUnknownAndLiteralMacroPaths() {
        // Ambiguous sibling arguments: `ambig <int>` vs `ambig <word>` on `ambig $(x)` -> 2 paths -> empty!
        assertTrue(parser.parse(fx.dispatcher, "ambig $(x)", compileSource, fx.unpacker).isEmpty());

        // Ambiguous overload: `teleport <location>` vs `teleport <destination>` on `teleport $(x)` -> empty!
        assertTrue(parser.parse(fx.dispatcher, "teleport $(x)", compileSource, fx.unpacker).isEmpty());

        // Unknown Mod ArgumentType containing $(...) -> fail closed!
        assertTrue(parser.parse(fx.dispatcher, "modcmd $(x) 5", compileSource, fx.unpacker).isEmpty());

        // Unknown Mod ArgumentType when STATIC + later standard arg is dynamic -> SUCCEEDS!
        var staticModOpt = parser.parse(fx.dispatcher, "modcmd static_id $(val)", compileSource, fx.unpacker);
        assertTrue(staticModOpt.isPresent());

        // Static-only literal rule: $(op) cannot match LiteralCommandNode!
        assertTrue(parser.parse(fx.dispatcher, "scoreboard players $(op) @s obj $(val)", compileSource, fx.unpacker).isEmpty());
    }

    @Test
    void textualMacroInjectionGuardTriggersFallback() {
        TestSource src = new TestSource("p", new ArrayList<>());

        // IntBinder rejects whitespace/trailing command injection and NaN/Infinity.
        var intChain = parser.parse(fx.dispatcher, "scoreboard players set @s obj $(v)", compileSource, fx.unpacker).orElseThrow();
        assertNull(intChain.instantiate(src, Map.of("v", new TestStrTag("5 run kill @a")), fx.unpacker));
        assertNull(intChain.instantiate(src, Map.of("v", new TestNumTag(Double.NaN)), fx.unpacker));
        assertNull(intChain.instantiate(src, Map.of("v", new TestNumTag(Double.POSITIVE_INFINITY)), fx.unpacker));
        assertNull(intChain.instantiate(src, Map.of("v", new TestNumTag(1.5)), fx.unpacker));

        // Vec3CoordsBinder rejects multi-token StringTag injection!
        var tpChain = parser.parse(fx.dispatcher, "teleport @s $(x) $(y) $(z)", compileSource, fx.unpacker).orElseThrow();
        assertNull(tpChain.instantiate(src, Map.of(
                "x", new TestStrTag("1 2 3"),
                "y", new TestNumTag(90),
                "z", new TestNumTag(0)
        ), fx.unpacker));

        // SubTemplateArgBinder rejects selector bracket breakout injection!
        var selChain = parser.parse(fx.dispatcher, "execute as @e[tag=$(t)] run say hi", compileSource, fx.unpacker).orElseThrow();
        assertNull(selChain.instantiate(src, Map.of("t", new TestStrTag("a] run kill @a")), fx.unpacker));

        // CompoundTagBinder with injected StringTag rejects trailing tokens!
        var cmpChain = parser.parse(fx.dispatcher, "data merge storage ns:s $(nbt)", compileSource, fx.unpacker).orElseThrow();
        assertNull(cmpChain.instantiate(src, Map.of("nbt", new TestStrTag("{a:1} run say hi")), fx.unpacker));

        // WordBinder rejects space-separated tokens!
        var wordChain = parser.parse(fx.dispatcher, "tag @s add $(tag)", compileSource, fx.unpacker).orElseThrow();
        assertNull(wordChain.instantiate(src, Map.of("tag", new TestStrTag("a b")), fx.unpacker));
    }

    // ---- 6. PolymorphicMacroCache ----

    @Test
    void polymorphicMacroCacheSpecializesAndBoundsStructuralMacros() throws CommandSyntaxException {
        Optional<PolymorphicMacroCache<TestSource>> cacheOpt = PolymorphicMacroCache.createAuto(
                fx.dispatcher,
                "scoreboard players $(op) @s obj $(val)",
                compileSource,
                fx.unpacker,
                parser,
                2 // tiny cap to test bounded LRU eviction!
        );
        assertTrue(cacheOpt.isPresent());
        PolymorphicMacroCache<TestSource> cache = cacheOpt.get();
        assertEquals(List.of("op"), cache.structuralVariables());

        List<String> log = new ArrayList<>();
        TestSource src = new TestSource("p", log);

        // First call with op="set", val=10 -> miss + compile + execute
        ContextChain<TestSource> c1 = cache.instantiate(src, Map.of("op", new TestStrTag("set"), "val", new TestNumTag(10)), fx.unpacker);
        assertNotNull(c1);
        c1.executeAll(src, NOOP_CONSUMER);
        assertEquals(0, cache.hits());
        assertEquals(1, cache.misses());

        // Second call with SAME op="set", DIFFERENT val=25 -> cache HIT!
        ContextChain<TestSource> c2 = cache.instantiate(src, Map.of("op", new TestStrTag("set"), "val", new TestNumTag(25)), fx.unpacker);
        assertNotNull(c2);
        c2.executeAll(src, NOOP_CONSUMER);
        assertEquals(1, cache.hits());
        assertEquals(1, cache.misses());

        // Third call with op="add", val=5 -> miss, size=2
        ContextChain<TestSource> c3 = cache.instantiate(src, Map.of("op", new TestStrTag("add"), "val", new TestNumTag(5)), fx.unpacker);
        assertNotNull(c3);
        c3.executeAll(src, NOOP_CONSUMER);
        assertEquals(2, cache.size());

        // Fourth call with op="remove", val=3 -> evicts LRU ("set"), strictly bounded at maxEntries=2!
        ContextChain<TestSource> c4 = cache.instantiate(src, Map.of("op", new TestStrTag("remove"), "val", new TestNumTag(3)), fx.unpacker);
        assertNotNull(c4);
        c4.executeAll(src, NOOP_CONSUMER);
        assertEquals(2, cache.size());

        assertEquals(List.of("sb:set:SelfEntity[]:obj=10", "sb:set:SelfEntity[]:obj=25", "sb:add:5", "sb:remove:3"), log);

        // Invalid structural keyword caches negative entry safely and returns null.
        assertNull(cache.instantiate(src, Map.of("op", new TestStrTag("bogus"), "val", new TestNumTag(1)), fx.unpacker));
        assertEquals(2, cache.size());
    }

    @Test
    void redirectDepthCapQuotedStringInjectionAndTpAliasRedirect() throws CommandSyntaxException {
        // 1. Redirect depth cap terminates cleanly on deep execute chains
        TemplateCommandParser tightParser = new TemplateCommandParser(2, 16);
        assertTrue(tightParser.parse(fx.dispatcher,
                "execute as @s at @s positioned ~ ~1 ~ run say $(x)", compileSource, fx.unpacker).isEmpty());

        // 2. Quoted string template `"hello $(name)"` succeeds cleanly & catches quote-breakout injection
        var qOpt = parser.parse(fx.dispatcher,
                "scalar_test 1 2 3.0 4.0 true ok \"hello $(name)\"", compileSource, fx.unpacker);
        assertTrue(qOpt.isPresent());
        List<String> log = new ArrayList<>();
        TestSource src = new TestSource("p", log);
        var qLive = qOpt.get().instantiate(src, Map.of("name", new TestStrTag("World")), fx.unpacker);
        assertNotNull(qLive);
        qLive.executeAll(src, NOOP_CONSUMER);
        assertEquals(List.of("1,2,3.0,4.0,true,ok,hello World"), log);

        // Quote breakout injection MUST return null!
        assertNull(qOpt.get().instantiate(src, Map.of("name", new TestStrTag("World\" injected")), fx.unpacker));

        // 3. `tp` alias redirect (`tp` -> `teleport`) works end-to-end!
        var tpAliasOpt = parser.parse(fx.dispatcher, "tp @s ~$(dx) ~ ~$(dz)", compileSource, fx.unpacker);
        assertTrue(tpAliasOpt.isPresent());
        log.clear();
        var tpLive = tpAliasOpt.get().instantiate(src, Map.of("dx", new TestNumTag(2.0), "dz", new TestNumTag(-3.0)), fx.unpacker);
        assertNotNull(tpLive);
        tpLive.executeAll(src, NOOP_CONSUMER);
        assertEquals(1, log.size());
        assertTrue(log.get(0).contains("2.0") && log.get(0).contains("-3.0"));
    }
}
