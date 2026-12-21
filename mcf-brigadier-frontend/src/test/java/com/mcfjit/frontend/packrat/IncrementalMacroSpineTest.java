package com.mcfjit.frontend.packrat;

import com.mcfjit.frontend.packrat.core.Atom;
import com.mcfjit.frontend.packrat.core.Dictionary;
import com.mcfjit.frontend.packrat.core.ExaminationTracker;
import com.mcfjit.frontend.packrat.core.Grammar;
import com.mcfjit.frontend.packrat.core.IncrementalParseState;
import com.mcfjit.frontend.packrat.core.MemoEntry;
import com.mcfjit.frontend.packrat.core.MemoTable;
import com.mcfjit.frontend.packrat.core.NamedRule;
import com.mcfjit.frontend.packrat.core.ParseResult;
import com.mcfjit.frontend.packrat.core.StringTerms;
import com.mcfjit.frontend.packrat.core.Term;
import com.mcfjit.frontend.packrat.core.TextEdit;
import com.mcfjit.frontend.packrat.core.TrackedInput;
import com.mcfjit.frontend.packrat.core.TrackingStringReader;
import com.mcfjit.frontend.packrat.macro.CompiledSpine;
import com.mcfjit.frontend.packrat.macro.CompiledSpineExecutor;
import com.mcfjit.frontend.packrat.macro.ContextScopedMacroLine;
import com.mcfjit.frontend.packrat.macro.ExecutionTier;
import com.mcfjit.frontend.packrat.macro.IncrementalMacroFunction;
import com.mcfjit.frontend.packrat.macro.IncrementalMacroLine;
import com.mcfjit.frontend.packrat.macro.MacroLineStats;
import com.mcfjit.frontend.packrat.macro.MacroParseOutcome;
import com.mcfjit.frontend.packrat.macro.PolymorphicSpineCache;
import com.mcfjit.frontend.packrat.macro.SpineCompiler;
import com.mcfjit.frontend.packrat.macro.TemplateEditBuilder;
import com.mcfjit.frontend.packrat.macro.TemplateInvariantFrontier;
import com.mcfjit.frontend.template.StringTemplateParser;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Random;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Comprehensive unit, soundness, adversarial injection, polymorphic spine, context-isolation,
 * atomic macro-function, and 1,500+ iteration randomized fuzz parity tests for
 * {@code com.mcfjit.frontend.packrat.macro}.
 */
class IncrementalMacroSpineTest {

    // =========================================================================
    // 1. TemplateEditBuilder Unit Tests
    // =========================================================================

    @Test
    void templateEditBuilderHandlesIdenticalSingleRepeatedAbuttingInsertDeleteEscapeAndMissing() {
        // 1a. Single edit + identical fast path
        StringTemplateParser.ParsedTemplate tSingle = StringTemplateParser.parse("say $(msg) now");
        TemplateEditBuilder bSingle = new TemplateEditBuilder(tSingle);

        TemplateEditBuilder.ExpansionResult r0 = bSingle.expandInitial(Map.of("msg", "hello"));
        assertNotNull(r0);
        assertEquals("say hello now", r0.expandedText());
        assertArrayEquals(new String[]{"hello"}, r0.resolvedValues());
        assertArrayEquals(new int[]{4}, r0.varStarts());
        assertArrayEquals(new int[]{9}, r0.varEnds());
        assertArrayEquals(new int[]{0, 9}, r0.segStarts());
        assertTrue(r0.editsFromPrevious().isEmpty());
        assertFalse(r0.identicalToPrevious());

        // Identical args fast-path
        TemplateEditBuilder.ExpansionResult rIdent = bSingle.expandIncremental(r0.resolvedValues(), Map.of("msg", "hello"));
        assertNotNull(rIdent);
        assertTrue(rIdent.identicalToPrevious());
        assertTrue(rIdent.editsFromPrevious().isEmpty());
        assertEquals("say hello now", rIdent.expandedText());

        // Single replacement edit
        TemplateEditBuilder.ExpansionResult r1 = bSingle.expandIncremental(r0.resolvedValues(), Map.of("msg", "hi"));
        assertNotNull(r1);
        assertFalse(r1.identicalToPrevious());
        assertEquals("say hi now", r1.expandedText());
        assertArrayEquals(new int[]{4}, r1.varStarts());
        assertArrayEquals(new int[]{6}, r1.varEnds());
        assertArrayEquals(new int[]{0, 6}, r1.segStarts());
        assertEquals(List.of(new TextEdit(4, 9, -3)), r1.editsFromPrevious());
        TextEdit.validate(r1.editsFromPrevious(), r0.expandedText().length());

        // Pure deletion ("hi" -> "")
        TemplateEditBuilder.ExpansionResult rDel = bSingle.expandIncremental(r1.resolvedValues(), Map.of("msg", ""));
        assertNotNull(rDel);
        assertEquals("say  now", rDel.expandedText());
        assertArrayEquals(new int[]{4}, rDel.varStarts());
        assertArrayEquals(new int[]{4}, rDel.varEnds());
        assertArrayEquals(new int[]{0, 4}, rDel.segStarts());
        assertEquals(List.of(TextEdit.delete(4, 6)), rDel.editsFromPrevious());
        TextEdit.validate(rDel.editsFromPrevious(), r1.expandedText().length());

        // Pure insertion ("" -> "abc")
        TemplateEditBuilder.ExpansionResult rIns = bSingle.expandIncremental(rDel.resolvedValues(), Map.of("msg", "abc"));
        assertNotNull(rIns);
        assertEquals("say abc now", rIns.expandedText());
        assertEquals(List.of(TextEdit.insert(4, "abc")), rIns.editsFromPrevious());
        TextEdit.validate(rIns.editsFromPrevious(), rDel.expandedText().length());

        // 1b. Repeated variable "$(v) $(v)" -> two separated edits & resolver called once per distinct var
        StringTemplateParser.ParsedTemplate tRep = StringTemplateParser.parse("$(v) $(v)");
        AtomicInteger resolverCalls = new AtomicInteger();
        TemplateEditBuilder.ExpansionResult rep0 = TemplateEditBuilder.expandInitial(tRep, k -> {
            resolverCalls.incrementAndGet();
            return "foo";
        });
        assertNotNull(rep0);
        assertEquals("foo foo", rep0.expandedText());
        assertEquals(1, resolverCalls.get(), "Distinct variable should resolve consistently once");
        assertArrayEquals(new int[]{0, 4}, rep0.varStarts());
        assertArrayEquals(new int[]{3, 7}, rep0.varEnds());
        assertArrayEquals(new int[]{0, 3, 7}, rep0.segStarts());

        TemplateEditBuilder.ExpansionResult rep1 = TemplateEditBuilder.expandIncremental(
                tRep, rep0.resolvedValues(), Map.of("v", "barbaz"));
        assertNotNull(rep1);
        assertEquals("barbaz barbaz", rep1.expandedText());
        assertEquals(List.of(new TextEdit(0, 3, 3), new TextEdit(4, 7, 3)), rep1.editsFromPrevious());
        TextEdit.validate(rep1.editsFromPrevious(), rep0.expandedText().length());

        // 1c. Abutting variables "$(a)$(b)" coalescing into a SINGLE TextEdit
        StringTemplateParser.ParsedTemplate tAbut = StringTemplateParser.parse("pre_$(a)$(b)_post");
        TemplateEditBuilder.ExpansionResult ab0 = TemplateEditBuilder.expandInitial(tAbut, Map.of("a", "12", "b", "345"));
        assertEquals("pre_12345_post", ab0.expandedText());
        TemplateEditBuilder.ExpansionResult ab1 = TemplateEditBuilder.expandIncremental(
                tAbut, ab0.resolvedValues(), Map.of("a", "X", "b", "YYYY"));
        assertEquals("pre_XYYYY_post", ab1.expandedText());
        assertEquals(List.of(new TextEdit(4, 9, 0)), ab1.editsFromPrevious(),
                "Abutting edits [4,6) and [6,9) must coalesce into a single TextEdit [4,9)");
        TextEdit.validate(ab1.editsFromPrevious(), ab0.expandedText().length());

        // Abutting pure insertions ("" + "" -> "abc" + "def") coalesce into single insert
        TemplateEditBuilder.ExpansionResult abEmpty = TemplateEditBuilder.expandIncremental(
                tAbut, ab1.resolvedValues(), Map.of("a", "", "b", ""));
        assertEquals("pre__post", abEmpty.expandedText());
        assertEquals(List.of(TextEdit.delete(4, 9)), abEmpty.editsFromPrevious());
        TemplateEditBuilder.ExpansionResult abIns = TemplateEditBuilder.expandIncremental(
                tAbut, abEmpty.resolvedValues(), Map.of("a", "abc", "b", "def"));
        assertEquals("pre_abcdef_post", abIns.expandedText());
        assertEquals(List.of(TextEdit.insert(4, 6)), abIns.editsFromPrevious());

        // Triple abutting with unchanged empty middle "$(a)$(mid)$(c)" still coalesces a & c!
        StringTemplateParser.ParsedTemplate tTriple = StringTemplateParser.parse("$(a)$(mid)$(c)");
        TemplateEditBuilder.ExpansionResult tr0 = TemplateEditBuilder.expandInitial(
                tTriple, Map.of("a", "x", "mid", "", "c", "y"));
        TemplateEditBuilder.ExpansionResult tr1 = TemplateEditBuilder.expandIncremental(
                tTriple, tr0.resolvedValues(), Map.of("a", "xx", "mid", "", "c", "yy"));
        assertEquals("xxyy", tr1.expandedText());
        assertEquals(List.of(new TextEdit(0, 2, 2)), tr1.editsFromPrevious());

        // 1d. "$$(" literal escape & zero double expansion
        StringTemplateParser.ParsedTemplate tEsc = StringTemplateParser.parseMacroLine("$say $$(x)");
        TemplateEditBuilder.ExpansionResult esc0 = TemplateEditBuilder.expandInitial(tEsc, Map.of("x", "$(other)"));
        assertNotNull(esc0);
        assertEquals("say $$(other)", esc0.expandedText(),
                "Literal '$' before $(x) stays literal and substituted '$(other)' is never re-expanded");

        StringTemplateParser.ParsedTemplate tNoDouble = StringTemplateParser.parse("say $(a) $(b)");
        TemplateEditBuilder.ExpansionResult nd0 = TemplateEditBuilder.expandInitial(
                tNoDouble, Map.of("a", "$(b)", "b", "WORLD"));
        assertEquals("say $(b) WORLD", nd0.expandedText(), "Must never double-expand $(b) inside $(a)");

        // 1e. Missing variable fail-closed
        assertNull(TemplateEditBuilder.expandInitial(tNoDouble, Map.of("a", "only_a")));
        assertNull(TemplateEditBuilder.expandIncremental(tNoDouble, nd0.resolvedValues(), Map.of("b", "only_b")));

        // 1f. Zero-variable static template
        StringTemplateParser.ParsedTemplate tStatic = StringTemplateParser.parse("say hello");
        TemplateEditBuilder.ExpansionResult st0 = TemplateEditBuilder.expandInitial(tStatic, Map.of());
        assertNotNull(st0);
        assertEquals("say hello", st0.expandedText());
        assertEquals(0, st0.varCount());
        assertEquals(1, st0.segmentCount());
        TemplateEditBuilder.ExpansionResult st1 = TemplateEditBuilder.expandIncremental(tStatic, st0.resolvedValues(), Map.of());
        assertTrue(st1.identicalToPrevious());
    }

    // =========================================================================
    // 2. TemplateInvariantFrontier Soundness & Massive Speedup Tests
    // =========================================================================

    @Test
    void templateInvariantFrontierExtractsNestedStaticSubtreesAndSlashesRuleExecutions() {
        CommandGrammarFixture fixture = buildCommandGrammar();

        // Build a large command with 50 static compound fields + static execute prefix + 2 dynamic holes
        StringBuilder sb = new StringBuilder();
        sb.append("execute as @e[tag=boss] positioned ~ ~1 ~ run data modify storage ns:db a.b[$(i)].c set value {");
        for (int k = 0; k < 50; k++) {
            sb.append("k").append(k).append(':').append(k).append(',');
        }
        sb.append("hp:$(hp)f}");

        StringTemplateParser.ParsedTemplate template = StringTemplateParser.parse(sb.toString());
        IncrementalMacroLine<TrackingStringReader, CmdAst> macroLine =
                new IncrementalMacroLine<>(fixture.grammar, template);

        // Tier 0: Initial full parse
        MacroParseOutcome<CmdAst> r0 = macroLine.evaluate(
                Map.of("i", "0", "hp", "100"), TrackingStringReader::new);
        assertTrue(r0.succeeded());
        assertEquals(ExecutionTier.INITIAL_FULL_PARSE, r0.tier());
        assertEquals(freshParse(fixture.grammar, r0.expandedText()), r0.value());

        int fullRuleExecs = r0.stats().ruleExecutions();
        TemplateInvariantFrontier frontier = macroLine.invariantFrontier();
        assertFalse(frontier.isEmpty());
        // Must contain frozen execute clauses in seg 0, path segment 'c' and 50 static compound entries in seg 1!
        assertTrue(frontier.size() >= 55, "Expected >= 55 top-most invariant frontier entries, got " + frontier.size());
        // Frontier pruning: must be dramatically smaller than full memo table (each entry pruned its children!)
        assertTrue(frontier.size() < fullRuleExecs / 3,
                "Expected frontier pruning (" + frontier.size() + ") << full rules (" + fullRuleExecs + ")");

        // Tier 2: Change BOTH variables (i and hp) -> Frontier-Seeded Fast Path!
        MacroParseOutcome<CmdAst> r1 = macroLine.evaluate(
                Map.of("i", "42", "hp", "9999"), TrackingStringReader::new);
        assertTrue(r1.succeeded());
        assertEquals(ExecutionTier.FRONTIER_SPINE_FAST_PATH, r1.tier());
        assertEquals(freshParse(fixture.grammar, r1.expandedText()), r1.value());

        int frontierRuleExecs = r1.stats().ruleExecutions();
        assertTrue(frontierRuleExecs * 10 <= fullRuleExecs,
                "Expected >=10x rule reduction on frontier fast path: frontier=" + frontierRuleExecs
                        + " vs full=" + fullRuleExecs);
        assertTrue(r1.stats().crossEditReuseHits() >= 55,
                "Expected >=55 cross-edit frontier hits, got " + r1.stats().crossEditReuseHits());
        assertEquals(frontier.size(), r1.stats().shiftedEntries(),
                "Tier 2 must seed ONLY the tiny frontier (O(frontier)), not the full memo table");

        // Run 20 more changing invocations to ensure spine promotion + steady-state untraced fast path
        for (int iter = 1; iter <= 20; iter++) {
            MacroParseOutcome<CmdAst> rn = macroLine.evaluate(
                    Map.of("i", Integer.toString(iter * 7), "hp", Integer.toString(50 + iter)),
                    TrackingStringReader::new
            );
            assertTrue(rn.succeeded());
            assertEquals(ExecutionTier.FRONTIER_SPINE_FAST_PATH, rn.tier());
            assertEquals(freshParse(fixture.grammar, rn.expandedText()), rn.value());
            assertEquals(frontierRuleExecs, rn.stats().ruleExecutions());
        }

        MacroLineStats stats = macroLine.stats();
        assertEquals(1, stats.fullInitialParses());
        assertEquals(21, stats.frontierSeededParses());
        assertEquals(1, stats.compiledShapeCount());
        assertTrue(stats.spineHits() >= 15, "Expected compiled spine hits >= 15, got " + stats.spineHits());
        assertTrue(stats.estimatedRuleExecutionsSaved() > 4000,
                "Expected >4000 rule executions saved, got " + stats.estimatedRuleExecutionsSaved());
    }

    @Test
    void tokenDirectlyTouchingVariableWithoutSeparatorIsNotInInvariantFrontier() {
        // Grammar: identList := ident (' ' ident)* eof
        Dictionary<TrackingStringReader> dict = new Dictionary<>();
        Atom<String> ident = Atom.of("ident");
        Atom<List<String>> list = Atom.of("list");
        Atom<List<String>> top = Atom.of("top");

        NamedRule<TrackingStringReader, String> identRule = dict.put(ident, StringTerms.identifier());
        NamedRule<TrackingStringReader, List<String>> topRule = dict.put(
                top,
                Term.sequence(
                        Term.repeatedWithSeparator(identRule, list, StringTerms.character(' '), 1, false),
                        StringTerms.eof()
                ),
                scope -> scope.getOrThrow(list)
        );
        Grammar<TrackingStringReader, List<String>> grammar = new Grammar<>(dict, topRule);

        // Template WITHOUT separator between "foo" and $(x)!
        StringTemplateParser.ParsedTemplate template = StringTemplateParser.parse("foo$(x) tail");
        IncrementalMacroLine<TrackingStringReader, List<String>> line = new IncrementalMacroLine<>(grammar, template);

        // Call 1: x = " mid" -> "foo mid tail"
        // "foo" at pos 0 peeks ' ' at index 3 == varStarts[0] (3) -> examinedLength = 4, x = 4 > 3!
        // Therefore "foo" MUST NOT be in the invariant frontier!
        // Meanwhile "tail" in seg[1] (" tail") starts at offset 1 of seg[1] and DOES belong in frontier!
        MacroParseOutcome<List<String>> r0 = line.evaluate(Map.of("x", " mid"), TrackingStringReader::new);
        assertTrue(r0.succeeded());
        assertEquals(List.of("foo", "mid", "tail"), r0.value());

        TemplateInvariantFrontier frontier = line.invariantFrontier();
        assertFalse(frontier.contains(0, 0, identRule.ruleId()),
                "'foo' touching $(x) without separator MUST NOT be in TemplateInvariantFrontier");
        assertTrue(frontier.contains(1, 1, identRule.ruleId()),
                "'tail' strictly inside static suffix seg[1] SHOULD be in TemplateInvariantFrontier");

        // Call 2: x = "bar" -> "foobar tail" (merges with "foo" into single token "foobar"!)
        MacroParseOutcome<List<String>> r1 = line.evaluate(Map.of("x", "bar"), TrackingStringReader::new);
        assertTrue(r1.succeeded());
        assertEquals(List.of("foobar", "tail"), r1.value());
        assertEquals(freshParse(grammar, r1.expandedText()), r1.value());

        // Call 3: x = "" -> "foo tail"
        MacroParseOutcome<List<String>> r2 = line.evaluate(Map.of("x", ""), TrackingStringReader::new);
        assertTrue(r2.succeeded());
        assertEquals(List.of("foo", "tail"), r2.value());
        assertEquals(freshParse(grammar, r2.expandedText()), r2.value());
    }

    @Test
    void quoteEscapeAndInjectionAttacksRemain100PercentSoundUnderFrontierSeeding() {
        CommandGrammarFixture fixture = buildCommandGrammar();
        StringTemplateParser.ParsedTemplate template = StringTemplateParser.parse(
                "data modify storage ns:db a.b[0].c set value {k0:1,k1:2,name:\"$(name)\",hp:100,k2:3}");
        IncrementalMacroLine<TrackingStringReader, CmdAst> line =
                new IncrementalMacroLine<>(fixture.grammar, template);

        // Warm up with benign input so static prefix (k0, k1, name key) AND static suffix (hp:100, k2:3) are frozen!
        MacroParseOutcome<CmdAst> r0 = line.evaluate(Map.of("name", "steve"), TrackingStringReader::new);
        assertTrue(r0.succeeded());
        assertEquals(freshParse(fixture.grammar, r0.expandedText()), r0.value());
        assertTrue(line.invariantFrontier().size() >= 5);

        // Adversarial quote-escape & structural injection payloads!
        String[] injections = {
                "a\",b:2,c:\"",                  // injects extra compound fields while closing/reopening quotes!
                "a\\",                          // trailing backslash escapes template's closing quote -> syntax error!
                "a\\\\",                        // escaped backslash keeps template's closing quote valid!
                "a\",hp:999,extra:\"z",         // overrides/duplicates field names
                "\"},{broken",                  // tries to terminate compound early -> syntax error
                "\"\"",                         // bare quotes inside quotes -> syntax error
                "hello\\nworld",                // valid escape sequence
                "",                             // empty string
                "x\",k2:777,tail:\"",           // injects duplicate key before frozen static suffix
                "steve"                         // back to benign
        };

        for (String payload : injections) {
            MacroParseOutcome<CmdAst> out = line.evaluate(Map.of("name", payload), TrackingStringReader::new);
            CmdAst fresh = freshParse(fixture.grammar, out.expandedText());
            assertEquals(fresh != null, out.succeeded(), "Success mismatch on injection payload: " + payload);
            assertEquals(fresh, out.value(), "AST mismatch on injection payload: " + payload);
        }
    }

    @Test
    void literalShadowingTogglesRemain100PercentSound() {
        // Grammar:
        //   cmd := "demo" ' ' ("list" -> LIST | ident -> IDENT(name)) (' ' ident)? eof
        Dictionary<TrackingStringReader> dict = new Dictionary<>();
        Atom<String> demoKw = Atom.of("demoKw");
        Atom<String> listKw = Atom.of("listKw");
        Atom<String> ident = Atom.of("ident");
        Atom<String> tail = Atom.of("tail");
        Atom<String> mode = Atom.of("mode");
        Atom<String> top = Atom.of("top");

        dict.put(demoKw, StringTerms.word("demo"), scope -> "demo");
        dict.put(listKw, StringTerms.word("list"), scope -> "list");
        dict.put(ident, StringTerms.identifier());

        NamedRule<TrackingStringReader, String> topRule = dict.put(
                top,
                Term.sequence(
                        dict.named(demoKw),
                        StringTerms.character(' '),
                        Term.alternative(
                                Term.sequence(dict.named(listKw), Term.marker(mode, "LIST")),
                                Term.sequence(dict.named(ident), Term.marker(mode, "IDENT"))
                        ),
                        Term.optional(Term.sequence(StringTerms.character(' '), dict.namedWithAlias(ident, tail))),
                        StringTerms.eof()
                ),
                scope -> {
                    String m = scope.getOrThrow(mode);
                    String v = m.equals("LIST") ? "LIST" : "IDENT:" + scope.getOrThrow(ident);
                    String t = scope.getOrDefault(tail, "");
                    return t.isEmpty() ? v : v + "+" + t;
                }
        );
        Grammar<TrackingStringReader, String> grammar = new Grammar<>(dict, topRule);

        // Case A: separated "demo $(x) suffix"
        IncrementalMacroLine<TrackingStringReader, String> lineA =
                new IncrementalMacroLine<>(grammar, StringTemplateParser.parse("demo $(x) suffix"));
        String[] seqA = {"other", "list", "other", "listing", "list", "list extra", "123bad", "list", "other"};
        for (String x : seqA) {
            MacroParseOutcome<String> out = lineA.evaluate(Map.of("x", x), TrackingStringReader::new);
            String fresh = freshParse(grammar, out.expandedText());
            assertEquals(fresh != null, out.succeeded(), "Mismatch for x=" + x);
            assertEquals(fresh, out.value(), "AST mismatch for x=" + x);
        }

        // Case B: NO separator "demo$(x)"
        IncrementalMacroLine<TrackingStringReader, String> lineB =
                new IncrementalMacroLine<>(grammar, StringTemplateParser.parse("demo$(x)"));
        String[] seqB = {" other", " list", "list", " other", " list tail", ""};
        for (String x : seqB) {
            MacroParseOutcome<String> out = lineB.evaluate(Map.of("x", x), TrackingStringReader::new);
            String fresh = freshParse(grammar, out.expandedText());
            assertEquals(fresh != null, out.succeeded(), "Mismatch for no-sep x=" + x);
            assertEquals(fresh, out.value(), "AST mismatch for no-sep x=" + x);
        }
    }

    @Test
    void polymorphicUnionAccumulationAcrossMultipleShapesIsSoundAndBounded() {
        PolymorphicGrammarFixture poly = buildPolymorphicGrammar();

        // 1. "$tp @s $(dest)" toggling between Entity and Vec3
        IncrementalMacroLine<TrackingStringReader, String> tpLine =
                new IncrementalMacroLine<>(poly.grammar, StringTemplateParser.parse("tp @s $(dest)"));

        String[] tpInputs = {
                "@e[tag=boss]", "10 64 -5",
                "@e[tag=mob]", "20 70 15",
                "@p", "~ ~1 ~",
                "@e[tag=guard]", "0 0 0",
                "@s", "100 64 -200",
                "invalid_dest", "@e[tag=boss]", "10 64 -5"
        };
        for (String dest : tpInputs) {
            MacroParseOutcome<String> out = tpLine.evaluate(Map.of("dest", dest), TrackingStringReader::new);
            String fresh = freshParse(poly.grammar, out.expandedText());
            assertEquals(fresh != null, out.succeeded(), "tp mismatch for dest=" + dest);
            assertEquals(fresh, out.value(), "tp value mismatch for dest=" + dest);
        }
        assertTrue(tpLine.spineCache().compiledShapeCount() >= 2,
                "Expected >= 2 compiled shapes (Entity & Vec3), got " + tpLine.spineCache().compiledShapeCount());
        assertTrue(tpLine.stats().spineHits() >= 4);

        // 2. "$scoreboard players $(op) @s obj $(val)" toggling set/add/remove with distinct static suffix rules
        IncrementalMacroLine<TrackingStringReader, String> sbLine = new IncrementalMacroLine<>(
                poly.grammar,
                StringTemplateParser.parse("scoreboard players $(op) @s obj $(val)")
        );
        String[][] sbCalls = {
                {"set", "10"},
                {"add", "5"},
                {"remove", "3"},
                {"set", "20"},
                {"add", "15"},
                {"remove", "8"},
                {"set", "100"},
                {"add", "200"},
                {"remove", "300"},
                {"bogus", "1"},
                {"set", "42"}
        };
        int frontierAfterSet = 0;
        for (int i = 0; i < sbCalls.length; i++) {
            String op = sbCalls[i][0];
            String val = sbCalls[i][1];
            MacroParseOutcome<String> out = sbLine.evaluate(
                    Map.of("op", op, "val", val), TrackingStringReader::new);
            String fresh = freshParse(poly.grammar, out.expandedText());
            assertEquals(fresh != null, out.succeeded(), "sb mismatch for op=" + op);
            assertEquals(fresh, out.value(), "sb value mismatch for op=" + op);
            if (i == 0) {
                frontierAfterSet = sbLine.invariantFrontier().size();
            }
        }
        // Union frontier accumulated invariant suffix rules across set/add/remove shapes!
        assertTrue(sbLine.invariantFrontier().size() >= frontierAfterSet,
                "Union frontier should accumulate monotonically across shapes");
        assertTrue(sbLine.spineCache().compiledShapeCount() >= 3,
                "Expected >= 3 compiled shapes (set/add/remove), got " + sbLine.spineCache().compiledShapeCount());

        // 3. Verify strict frontier cap bound
        IncrementalMacroLine<TrackingStringReader, String> cappedLine = new IncrementalMacroLine<>(
                poly.grammar,
                StringTemplateParser.parse("scoreboard players $(op) @s obj $(val)"),
                2,
                2
        );
        for (String[] call : sbCalls) {
            MacroParseOutcome<String> out = cappedLine.evaluate(
                    Map.of("op", call[0], "val", call[1]), TrackingStringReader::new);
            assertEquals(freshParse(poly.grammar, out.expandedText()), out.value());
        }
        assertTrue(cappedLine.invariantFrontier().size() <= 2, "Frontier size must obey maxFrontierEntries cap");
        assertTrue(cappedLine.spineCache().compiledShapeCount() <= 2, "Compiled shapes must obey maxShapes cap");
    }

    @Test
    void impureAndZeroWidthBoundaryEntriesAreExcludedFromFrontier() {
        Dictionary<TrackingStringReader> dict = new Dictionary<>();
        Atom<String> prefix = Atom.of("prefix");
        Atom<String> emptyTag = Atom.of("emptyTag");
        Atom<String> impureRuleAtom = Atom.of("impure");
        Atom<String> top = Atom.of("top");

        NamedRule<TrackingStringReader, String> prefixRule = dict.put(prefix, StringTerms.identifier());
        NamedRule<TrackingStringReader, String> emptyRule = dict.put(emptyTag, Term.empty(), scope -> "E");
        NamedRule<TrackingStringReader, String> impureRule = dict.put(impureRuleAtom, state -> {
            TrackingStringReader r = state.input();
            boolean hasMagic = r.getString().contains("MAGIC"); // Taints as impure!
            String word = StringTerms.<TrackingStringReader>identifier().parse(state);
            return word == null ? null : (hasMagic ? "MAGIC:" : "PLAIN:") + word;
        });
        NamedRule<TrackingStringReader, String> topRule = dict.put(
                top,
                Term.sequence(
                        dict.named(prefix),
                        StringTerms.character(' '),
                        dict.named(emptyTag),
                        dict.named(impureRuleAtom),
                        StringTerms.eof()
                ),
                scope -> scope.getOrThrow(prefix) + "|" + scope.getOrThrow(emptyTag) + "|" + scope.getOrThrow(impureRuleAtom)
        );
        Grammar<TrackingStringReader, String> grammar = new Grammar<>(dict, topRule);

        // "hello $(x)" -> emptyRule runs right at varStarts[0] (examinedLength == 0 on boundary!)
        // and impureRule uses reader.getString() (pure == false!)
        IncrementalMacroLine<TrackingStringReader, String> line =
                new IncrementalMacroLine<>(grammar, StringTemplateParser.parse("hello $(x)"));

        MacroParseOutcome<String> r0 = line.evaluate(Map.of("x", "world"), TrackingStringReader::new);
        assertEquals("hello|E|PLAIN:world", r0.value());
        assertFalse(line.invariantFrontier().contains(0, 6, emptyRule.ruleId()),
                "Zero-width rule on variable boundary must NOT enter frontier");
        assertFalse(line.invariantFrontier().contains(1, 0, emptyRule.ruleId()));

        // Now test impure rule strictly inside static seg[1], depending on variable in seg[0]!
        IncrementalMacroLine<TrackingStringReader, String> line2 =
                new IncrementalMacroLine<>(grammar, StringTemplateParser.parse("$(x) tail"));
        MacroParseOutcome<String> t0 = line2.evaluate(Map.of("x", "PLAIN"), TrackingStringReader::new);
        assertEquals("PLAIN|E|PLAIN:tail", t0.value());
        assertFalse(line2.invariantFrontier().contains(1, 1, impureRule.ruleId()),
                "Impure rule in static segment MUST NOT enter frontier");

        MacroParseOutcome<String> t1 = line2.evaluate(Map.of("x", "MAGIC"), TrackingStringReader::new);
        assertEquals("MAGIC|E|MAGIC:tail", t1.value(),
                "Impure rule must re-evaluate and observe MAGIC in variable slot");
    }

    // =========================================================================
    // 3. Hybrid Tier 1 / Tier 2, Exact Cache, Reconstructor, Context Scope & Genericity
    // =========================================================================

    @Test
    void hybridTierSelectionReusesUnchangedVariablesInTier1AndSwitchesToTier2WhenAllChange() {
        CommandGrammarFixture fixture = buildCommandGrammar();
        StringTemplateParser.ParsedTemplate template = StringTemplateParser.parse(
                "execute as $(cond) positioned ~ ~1 ~ run data modify storage ns:db a.b[$(i)].c set value {k0:0,k1:1,hp:10f}");
        IncrementalMacroLine<TrackingStringReader, CmdAst> line =
                new IncrementalMacroLine<>(fixture.grammar, template);

        // Call 0: Tier 0 initial
        MacroParseOutcome<CmdAst> c0 = line.evaluate(
                Map.of("cond", "@e[tag=boss]", "i", "0"), TrackingStringReader::new);
        assertEquals(ExecutionTier.INITIAL_FULL_PARSE, c0.tier());
        assertEquals(freshParse(fixture.grammar, c0.expandedText()), c0.value());

        // Call 1: Identical -> EXACT_CACHE_HIT (0 rule executions!)
        MacroParseOutcome<CmdAst> c1 = line.evaluate(
                Map.of("cond", "@e[tag=boss]", "i", "0"), TrackingStringReader::new);
        assertEquals(ExecutionTier.EXACT_CACHE_HIT, c1.tier());
        assertEquals(0, c1.stats().ruleExecutions());
        assertEquals(c0.value(), c1.value());

        // Call 2: ONLY $(i) changed while $(cond) stayed constant -> Tier 1 INCREMENTAL_EDIT_SHIFT!
        MacroParseOutcome<CmdAst> c2 = line.evaluate(
                Map.of("cond", "@e[tag=boss]", "i", "1"), TrackingStringReader::new);
        assertEquals(ExecutionTier.INCREMENTAL_EDIT_SHIFT, c2.tier());
        assertEquals(freshParse(fixture.grammar, c2.expandedText()), c2.value());
        int tier1ExecsWithUnchangedCond = c2.stats().ruleExecutions();

        // Call 3: BOTH $(cond) AND $(i) changed -> Tier 2 FRONTIER_SPINE_FAST_PATH!
        MacroParseOutcome<CmdAst> c3 = line.evaluate(
                Map.of("cond", "@e[tag=minion]", "i", "2"), TrackingStringReader::new);
        assertEquals(ExecutionTier.FRONTIER_SPINE_FAST_PATH, c3.tier());
        assertEquals(freshParse(fixture.grammar, c3.expandedText()), c3.value());
        int tier2ExecsBothChanged = c3.stats().ruleExecutions();

        // Tier 1 reused $(cond)'s selector subtree, so it executed strictly fewer rules than when both changed!
        assertTrue(tier1ExecsWithUnchangedCond < tier2ExecsBothChanged,
                "Tier 1 with unchanged $(cond) (" + tier1ExecsWithUnchangedCond
                        + ") should execute fewer rules than Tier 2 with both changed (" + tier2ExecsBothChanged + ")");

        // Call 4: After Tier 2, keeping new $(cond) constant and changing $(i) seamlessly returns to Tier 1!
        MacroParseOutcome<CmdAst> c4 = line.evaluate(
                Map.of("cond", "@e[tag=minion]", "i", "3"), TrackingStringReader::new);
        assertEquals(ExecutionTier.INCREMENTAL_EDIT_SHIFT, c4.tier());
        assertEquals(freshParse(fixture.grammar, c4.expandedText()), c4.value());
        assertEquals(tier1ExecsWithUnchangedCond, c4.stats().ruleExecutions());
    }

    @Test
    void optionalResultReconstructorFastPathAndCleanDeoptFallback() {
        Dictionary<TrackingStringReader> dict = new Dictionary<>();
        Atom<Integer> num = Atom.of("num");
        Atom<String> top = Atom.of("top");
        dict.put(num, StringTerms.integer());
        NamedRule<TrackingStringReader, String> topRule = dict.put(
                top,
                Term.sequence(StringTerms.word("set"), StringTerms.character(' '), dict.named(num), StringTerms.eof()),
                scope -> "SET:" + scope.getOrThrow(num)
        );
        Grammar<TrackingStringReader, String> grammar = new Grammar<>(dict, topRule);

        // Custom reconstructor handles non-negative single-digit ints directly, deopts on everything else
        CompiledSpine.ResultReconstructor<TrackingStringReader, String> reconstructor = (spine, exp, g, in) -> {
            String raw = exp.resolvedValues()[0];
            if (raw.length() == 1 && raw.charAt(0) >= '0' && raw.charAt(0) <= '9') {
                return "SET:" + Integer.parseInt(raw);
            }
            return null; // deopt!
        };

        IncrementalMacroLine<TrackingStringReader, String> line = new IncrementalMacroLine<>(
                grammar, StringTemplateParser.parse("set $(n)"), 64, 4, reconstructor);

        // Warm up 2 calls so spine promotes
        assertEquals("SET:1", line.evaluate(Map.of("n", "1"), TrackingStringReader::new).value());
        assertEquals("SET:2", line.evaluate(Map.of("n", "2"), TrackingStringReader::new).value());
        assertEquals(1, line.spineCache().compiledShapeCount());

        // Direct reconstructor hit (0 Packrat rule executions!)
        MacroParseOutcome<String> fast = line.evaluate(Map.of("n", "7"), TrackingStringReader::new);
        assertTrue(fast.succeeded());
        assertEquals("SET:7", fast.value());
        assertEquals(ExecutionTier.FRONTIER_SPINE_FAST_PATH, fast.tier());
        assertEquals(0, fast.stats().ruleExecutions());

        // Deopt on multi-digit -> falls back seamlessly to frontier-seeded Packrat!
        MacroParseOutcome<String> deopt = line.evaluate(Map.of("n", "42"), TrackingStringReader::new);
        assertTrue(deopt.succeeded());
        assertEquals("SET:42", deopt.value());
        assertTrue(deopt.stats().ruleExecutions() > 0);
        assertEquals(1, line.stats().spineDeopts());

        // Deopt on syntax error -> cleanly fails!
        MacroParseOutcome<String> bad = line.evaluate(Map.of("n", "oops"), TrackingStringReader::new);
        assertFalse(bad.succeeded());
        assertNull(bad.value());
        assertEquals(2, line.stats().spineDeopts());
    }

    @Test
    void contextScopedMacroLineIsolatesPermissionsAndEnforcesBoundedLru() {
        record PermContext(int level) {}
        final class PermReader extends TrackingStringReader {
            final int permLevel;
            PermReader(String text, int permLevel) {
                super(text);
                this.permLevel = permLevel;
            }
        }

        Dictionary<PermReader> dict = new Dictionary<>();
        Atom<String> target = Atom.of("target");
        Atom<String> opGate = Atom.of("opGate");
        Atom<String> top = Atom.of("top");

        dict.put(target, StringTerms.identifier());
        dict.put(opGate, state -> {
            if (state.input().permLevel < 2) {
                return null;
            }
            return state.input().consumeLiteral("op ") ? "op" : null;
        });
        NamedRule<PermReader, String> topRule = dict.put(
                top,
                Term.sequence(dict.named(opGate), dict.named(target), StringTerms.eof()),
                scope -> "OP:" + scope.getOrThrow(target)
        );
        Grammar<PermReader, String> grammar = new Grammar<>(dict, topRule);

        ContextScopedMacroLine<PermReader, String, PermContext> scoped = new ContextScopedMacroLine<>(
                grammar,
                StringTemplateParser.parse("op $(player)"),
                PermContext::level,
                (text, ctx) -> new PermReader(text, ctx.level()),
                4,
                64,
                4,
                null
        );

        PermContext admin = new PermContext(2);
        PermContext guest = new PermContext(0);

        // Interleave admin & guest with IDENTICAL AND CHANGING variables -> ZERO cross-poisoning!
        assertEquals("OP:alice", scoped.evaluate(Map.of("player", "alice"), admin).value());
        assertFalse(scoped.evaluate(Map.of("player", "alice"), guest).succeeded(),
                "Guest must NOT receive admin's cached parse");
        assertEquals("OP:bob", scoped.evaluate(Map.of("player", "bob"), admin).value());
        assertFalse(scoped.evaluate(Map.of("player", "bob"), guest).succeeded(),
                "Guest must NOT reuse admin's opGate frontier entry");
        assertEquals("OP:bob", scoped.evaluate(Map.of("player", "bob"), admin).value());
        assertEquals(ExecutionTier.EXACT_CACHE_HIT, scoped.evaluate(Map.of("player", "bob"), admin).tier());

        // Bounded LRU eviction: insert 10 distinct permission keys with maxScopes = 4
        for (int lvl = 0; lvl < 10; lvl++) {
            scoped.evaluate(Map.of("player", "p" + lvl), new PermContext(lvl));
        }
        assertEquals(4, scoped.activeScopeCount(), "Active scope count must never exceed maxScopes");
    }

    @Test
    void worksWithCustomNonBrigadierTrackedInput() {
        // Proves 100% genericity over ANY S extends TrackedInput (zero dependency on TrackingStringReader!)
        Dictionary<SimpleTrackedInput> dict = new Dictionary<>();
        Atom<String> key = Atom.of("key");
        Atom<Integer> val = Atom.of("val");
        Atom<String> top = Atom.of("top");

        dict.put(key, StringTerms.identifier());
        dict.put(val, StringTerms.integer());
        NamedRule<SimpleTrackedInput, String> topRule = dict.put(
                top,
                Term.sequence(dict.named(key), StringTerms.character('='), dict.named(val), StringTerms.eof()),
                scope -> scope.getOrThrow(key) + ":" + scope.getOrThrow(val)
        );
        Grammar<SimpleTrackedInput, String> grammar = new Grammar<>(dict, topRule);

        IncrementalMacroLine<SimpleTrackedInput, String> line =
                new IncrementalMacroLine<>(grammar, StringTemplateParser.parse("score=$(n)"));

        MacroParseOutcome<String> r0 = line.evaluate(Map.of("n", "10"), SimpleTrackedInput::new);
        assertEquals("score:10", r0.value());
        MacroParseOutcome<String> r1 = line.evaluate(Map.of("n", "25"), SimpleTrackedInput::new);
        assertEquals("score:25", r1.value());
        assertEquals(ExecutionTier.FRONTIER_SPINE_FAST_PATH, r1.tier());
        assertTrue(r1.stats().crossEditReuseHits() >= 1);
    }

    // =========================================================================
    // 4. 1,500+ Randomized Adversarial Fuzz Iterations Across 6 Patterns
    // =========================================================================

    @Test
    void randomizedAdversarialFuzzParityAcrossSixTemplatesExceeds1500Iterations() {
        CommandGrammarFixture cmdFix = buildCommandGrammar();
        PolymorphicGrammarFixture polyFix = buildPolymorphicGrammar();

        // Pattern 1: Nested command + 20 static compound entries + 2 variables
        StringBuilder p1 = new StringBuilder(
                "execute as @e[tag=boss] positioned ~ ~1 ~ run data modify storage ns:db a.b[$(i)].c set value {");
        for (int k = 0; k < 20; k++) {
            p1.append("k").append(k).append(':').append(k).append(',');
        }
        p1.append("hp:$(hp)f}");
        IncrementalMacroLine<TrackingStringReader, CmdAst> line1 =
                new IncrementalMacroLine<>(cmdFix.grammar, StringTemplateParser.parse(p1.toString()));

        // Pattern 2: Quoted string compound injection template
        IncrementalMacroLine<TrackingStringReader, CmdAst> line2 = new IncrementalMacroLine<>(
                cmdFix.grammar,
                StringTemplateParser.parse(
                        "data modify storage ns:db a.b[0].c set value {k0:1,name:\"$(name)\",hp:$(hp)f,k9:9}")
        );

        // Pattern 3: Literal shadowing + static suffix
        IncrementalMacroLine<TrackingStringReader, String> line3 =
                new IncrementalMacroLine<>(polyFix.grammar, StringTemplateParser.parse("demo $(x) tail"));

        // Pattern 4: Polymorphic dispatch (Entity vs Vec3 vs invalid)
        IncrementalMacroLine<TrackingStringReader, String> line4 =
                new IncrementalMacroLine<>(polyFix.grammar, StringTemplateParser.parse("tp @s $(dest)"));

        // Pattern 5: No-separator touching & abutting variables
        IncrementalMacroLine<TrackingStringReader, String> line5 =
                new IncrementalMacroLine<>(polyFix.grammar, StringTemplateParser.parse("demo foo$(a)$(b)bar"));

        // Pattern 6: Repeated variable + partial-edit (sometimes keep one var constant -> exercises Tier 1 + Tier 2 mix!)
        IncrementalMacroLine<TrackingStringReader, String> line6 =
                new IncrementalMacroLine<>(polyFix.grammar, StringTemplateParser.parse("pair $(x) mid $(y) $(x)"));

        String[] intPool = {
                "0", "1", "42", "-5", "99999", "", "abc", "1 2", "1]", "0].x", "999999999999999",
                "123", "7", "88", "0}bad"
        };
        String[] stringPool = {
                "steve", "", "a\",b:2,c:\"", "a\\", "a\\\\", "x\",hp:5f,z:\"", "\"},{bad",
                "hello\\nworld", "normal_name", "k0", "list", " ".repeat(5), "Z".repeat(220),
                "a\\\"b", "\"", "foo,bar:1"
        };
        String[] shadowPool = {
                "list", "other", "listing", "demo", "", "a b", "list extra", "123", "x", "set", "add",
                "very_long_identifier_".repeat(10), "list ", " list"
        };
        String[] destPool = {
                "@e[tag=boss]", "@e[tag=a]", "@p", "@s", "10 64 -5", "0 0 0", "~ ~1 ~", "~10 ~-2 ~3",
                "", "bad", "@e[broken", "1 2", "1 2 3 4", "@e[tag=" + "x".repeat(120) + "]"
        };
        String[] abutPool = {
                "", "a", " ", " list", "bar", "123", "_", "  ", "foo", "x y", "z".repeat(80), "}"
        };

        Random rng = new Random(0x5EED_CAFE_BEEFL);
        int totalIterations = 0;

        // Track full vs frontier rule executions on Pattern 1 valid runs
        long pattern1FullEquivalent = 0;
        long pattern1ActualExecs = 0;

        String prevX6 = "alpha";
        String prevY6 = "beta";

        for (int iter = 0; iter < 300; iter++) {
            // Pattern 1 (300 iterations)
            String vI = intPool[rng.nextInt(intPool.length)];
            String vHp = intPool[rng.nextInt(intPool.length)];
            if (iter == 0) {
                vI = "0";
                vHp = "100";
            }
            Map<String, String> m1 = Map.of("i", vI, "hp", vHp);
            MacroParseOutcome<CmdAst> o1 = line1.evaluate(m1, TrackingStringReader::new);
            ParseResult<CmdAst> fresh1 = freshParseWithStats(cmdFix.grammar, o1.expandedText());
            assertEquals(fresh1.succeeded(), o1.succeeded(), "P1 iter=" + iter + " text=" + o1.expandedText());
            assertEquals(fresh1.value(), o1.value(), "P1 AST iter=" + iter);
            if (iter > 0 && o1.succeeded()) {
                pattern1FullEquivalent += fresh1.stats().ruleExecutions();
                pattern1ActualExecs += o1.stats().ruleExecutions();
            }
            totalIterations++;

            // Pattern 2 (300 iterations)
            String vName = stringPool[rng.nextInt(stringPool.length)];
            String vHp2 = intPool[rng.nextInt(intPool.length)];
            MacroParseOutcome<CmdAst> o2 = line2.evaluate(
                    Map.of("name", vName, "hp", vHp2), TrackingStringReader::new);
            CmdAst fresh2 = freshParse(cmdFix.grammar, o2.expandedText());
            assertEquals(fresh2 != null, o2.succeeded(), "P2 iter=" + iter + " name=" + vName);
            assertEquals(fresh2, o2.value(), "P2 AST iter=" + iter);
            totalIterations++;

            // Pattern 3 (300 iterations)
            String vX3 = shadowPool[rng.nextInt(shadowPool.length)];
            MacroParseOutcome<String> o3 = line3.evaluate(Map.of("x", vX3), TrackingStringReader::new);
            String fresh3 = freshParse(polyFix.grammar, o3.expandedText());
            assertEquals(fresh3 != null, o3.succeeded(), "P3 iter=" + iter + " x=" + vX3);
            assertEquals(fresh3, o3.value(), "P3 AST iter=" + iter);
            totalIterations++;

            // Pattern 4 (300 iterations, occasionally missing variable)
            if (iter % 37 == 19) {
                MacroParseOutcome<String> missing = line4.evaluate(Map.of(), TrackingStringReader::new);
                assertFalse(missing.succeeded());
                assertTrue(missing.missingVariable());
            } else {
                String vDest = destPool[rng.nextInt(destPool.length)];
                MacroParseOutcome<String> o4 = line4.evaluate(Map.of("dest", vDest), TrackingStringReader::new);
                String fresh4 = freshParse(polyFix.grammar, o4.expandedText());
                assertEquals(fresh4 != null, o4.succeeded(), "P4 iter=" + iter + " dest=" + vDest);
                assertEquals(fresh4, o4.value(), "P4 AST iter=" + iter);
            }
            totalIterations++;

            // Pattern 5 (300 iterations)
            String vA5 = abutPool[rng.nextInt(abutPool.length)];
            String vB5 = abutPool[rng.nextInt(abutPool.length)];
            MacroParseOutcome<String> o5 = line5.evaluate(
                    Map.of("a", vA5, "b", vB5), TrackingStringReader::new);
            String fresh5 = freshParse(polyFix.grammar, o5.expandedText());
            assertEquals(fresh5 != null, o5.succeeded(), "P5 iter=" + iter + " a=" + vA5 + " b=" + vB5);
            assertEquals(fresh5, o5.value(), "P5 AST iter=" + iter);
            totalIterations++;

            // Pattern 6 (300 iterations: 1/3 keep x, 1/3 keep y, 1/3 change both)
            int mode = rng.nextInt(3);
            if (mode == 0 || mode == 2) {
                prevX6 = shadowPool[rng.nextInt(shadowPool.length)];
            }
            if (mode == 1 || mode == 2) {
                prevY6 = shadowPool[rng.nextInt(shadowPool.length)];
            }
            MacroParseOutcome<String> o6 = line6.evaluate(
                    Map.of("x", prevX6, "y", prevY6), TrackingStringReader::new);
            String fresh6 = freshParse(polyFix.grammar, o6.expandedText());
            assertEquals(fresh6 != null, o6.succeeded(), "P6 iter=" + iter + " x=" + prevX6 + " y=" + prevY6);
            assertEquals(fresh6, o6.value(), "P6 AST iter=" + iter);
            totalIterations++;
        }

        assertEquals(1800, totalIterations);
        assertTrue(pattern1FullEquivalent > 0);
        assertTrue(pattern1ActualExecs * 4 < pattern1FullEquivalent,
                "Expected >4x aggregate rule execution savings on Pattern 1 valid fuzz runs: actual="
                        + pattern1ActualExecs + " vs full=" + pattern1FullEquivalent);
        assertTrue(line6.stats().incrementalShiftParses() > 0, "Expected Tier 1 shift parses on partial edits");
        assertTrue(line6.stats().frontierSeededParses() > 0, "Expected Tier 2 frontier parses when all vars change");
    }

    // =========================================================================
    // 5. IncrementalMacroFunction Atomic All-or-Nothing Tests
    // =========================================================================

    @Test
    void incrementalMacroFunctionEnforcesAtomicAllOrNothingAndPreParsesStaticLines() {
        PolymorphicGrammarFixture poly = buildPolymorphicGrammar();

        AtomicInteger staticParseCount = new AtomicInteger();
        // Wrap input factory for compile-time static line parsing
        List<String> rawFunction = List.of(
                "# Comment line should be ignored",
                "",
                "tp @s 0 64 0",                                     // line 3: static #1
                "$scoreboard players $(op) @s obj $(val)",          // line 4: dynamic #1
                "demo static_ok",                                   // line 5: static #2
                "$tp @s \\",                                        // line 6-7: line continuation dynamic #2
                "$(dest)",
                "$pair $(tag) mid $(tag) $(tag)"                    // line 8: dynamic #3
        );

        IncrementalMacroFunction<TrackingStringReader, String> fn = IncrementalMacroFunction.compile(
                poly.grammar,
                rawFunction,
                text -> {
                    staticParseCount.incrementAndGet();
                    return new TrackingStringReader(text);
                }
        );

        assertEquals(2, fn.staticLineCount());
        assertEquals(3, fn.dynamicLineCount());
        assertEquals(5, fn.totalLineCount());
        assertEquals(2, staticParseCount.get(), "Static lines must be parsed exactly once at compile time");
        assertEquals(List.of("op", "val", "dest", "tag"), fn.requiredVariables());

        // Atomic failure: line 6 (4th logical entry) fails syntax on bad $(dest) -> Optional.empty()!
        Map<String, String> badArgs = Map.of(
                "op", "set",
                "val", "10",
                "dest", "INVALID_COORDS",
                "tag", "hero"
        );
        IncrementalMacroFunction.InstantiationOutcome<String> failed =
                fn.instantiateAllDetailed(badArgs::get, TrackingStringReader::new);
        assertFalse(failed.succeeded());
        assertTrue(failed.results().isEmpty(), "Must return Optional.empty() on any failing line (zero partial list)");
        assertEquals(6, failed.failedLineNumber(), "Must report exact 1-based failing line number");
        assertTrue(fn.instantiateAll(badArgs, TrackingStringReader::new).isEmpty());

        // Missing variable -> Optional.empty()!
        Map<String, String> missingArgs = Map.of("op", "set", "val", "10", "dest", "@p");
        assertTrue(fn.instantiateAll(missingArgs, TrackingStringReader::new).isEmpty());

        // Valid invocation -> returns ALL 5 commands in exact order, with static lines doing 0 work!
        staticParseCount.set(0);
        Map<String, String> valid1 = Map.of(
                "op", "add",
                "val", "25",
                "dest", "10 64 -5",
                "tag", "boss"
        );
        Optional<List<String>> ok1 = fn.instantiateAll(valid1, TrackingStringReader::new);
        assertTrue(ok1.isPresent());
        assertEquals(0, staticParseCount.get(), "Static lines must perform 0 parse work per invocation");
        assertEquals(List.of(
                "TP:VEC3(0,64,0)",
                "SB:add:obj:25",
                "DEMO:IDENT(static_ok)",
                "TP:VEC3(10,64,-5)",
                "PAIR:boss|boss|boss"
        ), ok1.get());

        // Second valid invocation with different values -> Frontier reuse kicks in across dynamic lines!
        Map<String, String> valid2 = Map.of(
                "op", "remove",
                "val", "7",
                "dest", "@e[tag=guard]",
                "tag", "knight"
        );
        IncrementalMacroFunction.InstantiationOutcome<String> ok2 =
                fn.instantiateAllDetailed(valid2::get, TrackingStringReader::new);
        assertTrue(ok2.succeeded());
        assertEquals(List.of(
                "TP:VEC3(0,64,0)",
                "SB:remove:obj:7",
                "DEMO:IDENT(static_ok)",
                "TP:ENTITY(@e[tag=guard])",
                "PAIR:knight|knight|knight"
        ), ok2.results().orElseThrow());
        assertTrue(ok2.totalCrossEditReuseHits() > 0, "Dynamic lines should reuse template-invariant frontiers");

        // tryCompile fails closed on bad static line
        assertTrue(IncrementalMacroFunction.tryCompile(
                poly.grammar, List.of("totally_invalid_static"), TrackingStringReader::new).isEmpty());
    }

    // =========================================================================
    // 6. Zero-Alloc Frontier Seeding, ScratchExpansion & Tier 3 SpineCompiler SPI
    // =========================================================================

    @Test
    void zeroAllocationFrontierSeedIntoAndScratchExpansionMaintainExactParity() {
        // 1. ScratchExpansion parity against immutable TemplateEditBuilder API
        StringTemplateParser.ParsedTemplate tpl = StringTemplateParser.parse("pre_$(a)$(b)_$(a)_post");
        TemplateEditBuilder builder = new TemplateEditBuilder(tpl);
        TemplateEditBuilder.ScratchExpansion scratch = builder.newScratch();

        Map<String, String> m0 = Map.of("a", "12", "b", "345");
        TemplateEditBuilder.ExpansionResult imm0 = builder.expandInitial(m0);
        assertTrue(builder.expandInitialInto(scratch, m0::get));
        assertEquals(imm0.expandedText(), scratch.expandedText());
        assertArrayEquals(imm0.resolvedValues(), scratch.resolvedValues());
        assertArrayEquals(imm0.varStarts(), scratch.varStarts());
        assertArrayEquals(imm0.varEnds(), scratch.varEnds());
        assertArrayEquals(imm0.segStarts(), scratch.segStarts());
        assertEquals(imm0.editsFromPrevious(), scratch.editsFromPrevious());

        String[] prevVals = imm0.resolvedValues();
        String prevText = imm0.expandedText();
        List<Map<String, String>> steps = List.of(
                Map.of("a", "12", "b", "345"),      // identical
                Map.of("a", "X", "b", "YYYY"),      // abutting + repeated var
                Map.of("a", "", "b", ""),           // pure deletions coalesced
                Map.of("a", "abc", "b", "def"),     // pure insertions coalesced
                Map.of("a", "abc", "b", "ghi")      // partial single-slot edit
        );
        for (Map<String, String> step : steps) {
            TemplateEditBuilder.ExpansionResult imm = builder.expandIncremental(prevVals, step);
            assertTrue(builder.expandIncrementalInto(scratch, prevVals, prevText, step::get));
            assertEquals(imm.identicalToPrevious(), scratch.identicalToPrevious());
            assertEquals(imm.expandedText(), scratch.expandedText());
            assertArrayEquals(imm.resolvedValues(), scratch.resolvedValues());
            if (!imm.identicalToPrevious()) {
                assertArrayEquals(imm.varStarts(), scratch.varStarts());
                assertArrayEquals(imm.varEnds(), scratch.varEnds());
                assertArrayEquals(imm.segStarts(), scratch.segStarts());
                assertEquals(imm.editsFromPrevious(), scratch.editsFromPrevious());
            }
            prevVals = imm.resolvedValues();
            prevText = imm.expandedText();
        }
        // Missing variable fails closed with false
        assertFalse(builder.expandIncrementalInto(scratch, prevVals, prevText, Map.of("a", "only")::get));

        // 2. TemplateInvariantFrontier.seedInto reuses a single MemoTable with fixed capacity across 500 parses
        CommandGrammarFixture cmdFix = buildCommandGrammar();
        StringTemplateParser.ParsedTemplate cmdTpl = StringTemplateParser.parse(
                "execute as @e[tag=boss] positioned ~ ~1 ~ run data modify storage ns:db a.b[$(i)].c set value {k0:0,k1:1,k2:2,hp:$(hp)f}");
        IncrementalMacroLine<TrackingStringReader, CmdAst> warmLine =
                new IncrementalMacroLine<>(cmdFix.grammar, cmdTpl);
        warmLine.evaluate(Map.of("i", "0", "hp", "10"), TrackingStringReader::new);
        TemplateInvariantFrontier frontier = warmLine.invariantFrontier();
        assertFalse(frontier.isEmpty());

        MemoTable reusableMemo = new MemoTable(0, 0, 256);
        IncrementalParseState<TrackingStringReader> reusableState = IncrementalParseState.createReusable();
        TemplateEditBuilder cmdBuilder = new TemplateEditBuilder(cmdTpl);
        TemplateEditBuilder.ScratchExpansion cmdScratch = cmdBuilder.newScratch();

        // Warm once to settle capacity
        assertTrue(cmdBuilder.expandInitialInto(cmdScratch, Map.of("i", "1", "hp", "20")::get));
        frontier.seedInto(reusableMemo, cmdScratch.segStarts(), cmdScratch.expandedText().length(), 1);
        reusableState.reset(new TrackingStringReader(cmdScratch.expandedText()), reusableMemo, reusableMemo.size(), 0, false);
        assertNotNull(cmdFix.grammar.parse(reusableState));
        int settledCapacity = reusableMemo.capacity();

        for (int iter = 2; iter < 502; iter++) {
            Map<String, String> args = Map.of("i", Integer.toString(iter), "hp", Integer.toString(iter * 3));
            assertTrue(cmdBuilder.expandInitialInto(cmdScratch, args::get));
            frontier.seedInto(reusableMemo, cmdScratch.segStarts(), cmdScratch.expandedText().length(), iter);
            reusableState.reset(new TrackingStringReader(cmdScratch.expandedText()), reusableMemo, reusableMemo.size(), 0, false);
            CmdAst parsed = cmdFix.grammar.parse(reusableState);
            assertEquals(freshParse(cmdFix.grammar, cmdScratch.expandedText()), parsed);
            assertEquals(settledCapacity, reusableMemo.capacity(), "MemoTable capacity changed at iter=" + iter);
        }
    }

    @Test
    void spineCompilerSpiPromotesToAsmCompiledSpineDeoptsCleanlyAndPreserves100PercentParity() {
        PolymorphicGrammarFixture poly = buildPolymorphicGrammar();
        Dictionary<TrackingStringReader> dict = poly.grammar.rules();
        NamedRule<TrackingStringReader, String> identRule = dict.getOrThrow(Atom.of("ident"));
        NamedRule<TrackingStringReader, String> listKwRule = dict.getOrThrow(Atom.of("listKw"));
        NamedRule<TrackingStringReader, String> selectorRule = dict.getOrThrow(Atom.of("selector"));
        NamedRule<TrackingStringReader, String> vec3Rule = dict.getOrThrow(Atom.of("vec3"));

        // --- Case 1: Single-shape promotion, literal-shadowing guard deopt, injection deopt, exact cache hit ---
        AtomicInteger demoCompileCalls = new AtomicInteger();
        SpineCompiler<TrackingStringReader, String> demoCompiler = (grammar, trace, memoTable, expansion) -> {
            demoCompileCalls.incrementAndGet();
            // Compile only the DEMO:IDENT shape (when trace produced DEMO:IDENT(...)+tail)
            if (trace != null && trace.value() instanceof String s && s.startsWith("DEMO:IDENT(")) {
                return (input, segStarts, varStarts, varEnds, scratchState) -> {
                    int vs = varStarts[0];
                    int ve = varEnds[0];
                    // Negative guard: ensure earlier PEG alternative `listKw` still FAILS at vs!
                    if (!scratchState.verifyRuleFailsAt(listKwRule, vs)) {
                        return null;
                    }
                    // Unmemoized leaf parse with exact boundary & examined-space guard!
                    String id = scratchState.invokeLeafRuleUnmemoized(identRule, vs, ve, ve + 1);
                    if (id == null) {
                        return null;
                    }
                    return "DEMO:IDENT(" + id + ")+tail";
                };
            }
            return null; // ineligible shape
        };

        IncrementalMacroLine<TrackingStringReader, String> demoLine = new IncrementalMacroLine<>(
                poly.grammar,
                StringTemplateParser.parse("demo $(x) tail"),
                demoCompiler
        );

        // Call 0 (Tier 0) & Call 1 (Tier 2): promotes DEMO:IDENT shape and compiles ONCE!
        MacroParseOutcome<String> d0 = demoLine.evaluate(Map.of("x", "alpha"), TrackingStringReader::new);
        assertEquals(ExecutionTier.INITIAL_FULL_PARSE, d0.tier());
        assertEquals("DEMO:IDENT(alpha)+tail", d0.value());
        assertEquals(0, demoCompileCalls.get());

        MacroParseOutcome<String> d1 = demoLine.evaluate(Map.of("x", "beta"), TrackingStringReader::new);
        assertEquals(ExecutionTier.FRONTIER_SPINE_FAST_PATH, d1.tier());
        assertEquals("DEMO:IDENT(beta)+tail", d1.value());
        assertEquals(1, demoCompileCalls.get(), "Promoted shape should compile exactly once");
        assertEquals(1, demoLine.spineCache().asmCompiledShapeCount());

        // Calls 2..11: steady-state Tier 3 ASM_COMPILED_SPINE with 0 rule executions!
        for (int i = 0; i < 10; i++) {
            String x = "hero_" + i;
            MacroParseOutcome<String> dn = demoLine.evaluate(Map.of("x", x), TrackingStringReader::new);
            assertTrue(dn.succeeded());
            assertEquals(ExecutionTier.ASM_COMPILED_SPINE, dn.tier());
            assertEquals(0, dn.stats().ruleExecutions());
            assertEquals(freshParse(poly.grammar, dn.expandedText()), dn.value());
        }
        assertEquals(10, demoLine.stats().asmSpineHits());

        // Guard failure 1 (literal shadowing: "list"): MUST deopt cleanly to Tier 2 and return DEMO:LIST+tail!
        MacroParseOutcome<String> dList = demoLine.evaluate(Map.of("x", "list"), TrackingStringReader::new);
        assertTrue(dList.succeeded());
        assertEquals(ExecutionTier.FRONTIER_SPINE_FAST_PATH, dList.tier());
        assertEquals("DEMO:LIST+tail", dList.value());
        assertEquals(freshParse(poly.grammar, dList.expandedText()), dList.value());
        assertTrue(demoLine.stats().spineDeopts() >= 1);

        // Guard failure 2 (injection with space: "evil extra"): MUST deopt cleanly to Tier 2 and fail syntax!
        MacroParseOutcome<String> dBad = demoLine.evaluate(Map.of("x", "evil extra"), TrackingStringReader::new);
        assertFalse(dBad.succeeded());
        assertNull(dBad.value());
        assertEquals(ExecutionTier.FRONTIER_SPINE_FAST_PATH, dBad.tier());
        assertEquals(freshParse(poly.grammar, dBad.expandedText()), dBad.value());

        // Guard failure 3 (empty string): MUST deopt cleanly and fail syntax!
        MacroParseOutcome<String> dEmpty = demoLine.evaluate(Map.of("x", ""), TrackingStringReader::new);
        assertFalse(dEmpty.succeeded());
        assertEquals(freshParse(poly.grammar, dEmpty.expandedText()), dEmpty.value());

        // Back to valid IDENT -> seamlessly resumes Tier 3 ASM_COMPILED_SPINE!
        MacroParseOutcome<String> dBack = demoLine.evaluate(Map.of("x", "omega"), TrackingStringReader::new);
        assertTrue(dBack.succeeded());
        assertEquals(ExecutionTier.ASM_COMPILED_SPINE, dBack.tier());
        assertEquals("DEMO:IDENT(omega)+tail", dBack.value());

        // Identical repeat -> Tier EXACT_CACHE_HIT takes precedence over Tier 3!
        MacroParseOutcome<String> dExact = demoLine.evaluate(Map.of("x", "omega"), TrackingStringReader::new);
        assertEquals(ExecutionTier.EXACT_CACHE_HIT, dExact.tier());
        assertEquals("DEMO:IDENT(omega)+tail", dExact.value());

        // Verify ineligible shape ("list") only attempts compilation AT MOST ONCE even when promoted!
        demoLine.evaluate(Map.of("x", "list"), TrackingStringReader::new); // 2nd observation -> promotes LIST shape (ineligible -> returns null)
        int compileCountAfterList = demoCompileCalls.get();
        demoLine.evaluate(Map.of("x", "other_id"), TrackingStringReader::new);
        demoLine.evaluate(Map.of("x", "list"), TrackingStringReader::new);
        assertEquals(compileCountAfterList, demoCompileCalls.get(),
                "Ineligible shape must never trigger repeated SpineCompiler.compile() calls");

        // --- Case 2: Polymorphic 2-shape Tier 3 compilation (`tp @s $(dest)` Entity + Vec3) ---
        AtomicInteger tpCompileCalls = new AtomicInteger();
        SpineCompiler<TrackingStringReader, String> tpCompiler = (grammar, trace, memoTable, expansion) -> {
            tpCompileCalls.incrementAndGet();
            if (trace == null || !(trace.value() instanceof String val)) {
                return null;
            }
            if (val.startsWith("TP:ENTITY(")) {
                return (input, segStarts, varStarts, varEnds, scratchState) -> {
                    int vs = varStarts[0];
                    int ve = varEnds[0];
                    String sel = scratchState.invokeLeafRuleUnmemoized(selectorRule, vs, ve, ve + 1);
                    return sel != null ? "TP:ENTITY(" + sel + ")" : null;
                };
            }
            if (val.startsWith("TP:VEC3(")) {
                return (input, segStarts, varStarts, varEnds, scratchState) -> {
                    int vs = varStarts[0];
                    int ve = varEnds[0];
                    // Negative guard: selector alternative must still fail before Vec3!
                    if (!scratchState.verifyRuleFailsAt(selectorRule, vs)) {
                        return null;
                    }
                    String v3 = scratchState.invokeLeafRuleUnmemoized(vec3Rule, vs, ve, ve + 1);
                    return v3 != null ? "TP:VEC3(" + v3 + ")" : null;
                };
            }
            return null;
        };

        IncrementalMacroLine<TrackingStringReader, String> tpLine = new IncrementalMacroLine<>(
                poly.grammar,
                StringTemplateParser.parse("tp @s $(dest)"),
                tpCompiler
        );

        // Warm both shapes (2 observations each)
        assertEquals("TP:ENTITY(@e[tag=a])", tpLine.evaluate(Map.of("dest", "@e[tag=a]"), TrackingStringReader::new).value());
        assertEquals("TP:ENTITY(@e[tag=b])", tpLine.evaluate(Map.of("dest", "@e[tag=b]"), TrackingStringReader::new).value());
        assertEquals(1, tpLine.spineCache().asmCompiledShapeCount());

        // Now feed Vec3 inputs -> deopts from Entity ASM, discovers & compiles Vec3 ASM too!
        assertEquals("TP:VEC3(1,2,3)", tpLine.evaluate(Map.of("dest", "1 2 3"), TrackingStringReader::new).value());
        assertEquals("TP:VEC3(4,5,6)", tpLine.evaluate(Map.of("dest", "4 5 6"), TrackingStringReader::new).value());
        assertEquals(2, tpLine.spineCache().asmCompiledShapeCount());
        assertEquals(2, tpCompileCalls.get());

        // Alternating between BOTH shapes now hits Tier 3 ASM_COMPILED_SPINE for BOTH!
        String[] alternating = {"@e[tag=c]", "10 64 -5", "@p", "~ ~1 ~", "@e[tag=boss]", "0 0 0"};
        for (String dest : alternating) {
            MacroParseOutcome<String> out = tpLine.evaluate(Map.of("dest", dest), TrackingStringReader::new);
            assertTrue(out.succeeded());
            assertEquals(ExecutionTier.ASM_COMPILED_SPINE, out.tier(), "Expected ASM_COMPILED_SPINE for " + dest);
            assertEquals(freshParse(poly.grammar, out.expandedText()), out.value());
        }

        // Syntax error deopts cleanly from both ASM shapes and matches fresh parse!
        MacroParseOutcome<String> tpBad = tpLine.evaluate(Map.of("dest", "invalid_xyz"), TrackingStringReader::new);
        assertFalse(tpBad.succeeded());
        assertEquals(freshParse(poly.grammar, tpBad.expandedText()), tpBad.value());

        // --- Case 3: ContextScopedMacroLine propagates SpineCompiler cleanly ---
        ContextScopedMacroLine<TrackingStringReader, String, String> scopedWithCompiler =
                new ContextScopedMacroLine<>(
                        poly.grammar,
                        StringTemplateParser.parse("tp @s $(dest)"),
                        ctx -> ctx,
                        (text, ctx) -> new TrackingStringReader(text),
                        4,
                        64,
                        4,
                        null,
                        tpCompiler
                );
        scopedWithCompiler.evaluate(Map.of("dest", "@e[tag=s1]"), "scopeA");
        scopedWithCompiler.evaluate(Map.of("dest", "@e[tag=s2]"), "scopeA");
        MacroParseOutcome<String> scopedHit = scopedWithCompiler.evaluate(Map.of("dest", "@e[tag=s3]"), "scopeA");
        assertEquals(ExecutionTier.ASM_COMPILED_SPINE, scopedHit.tier());
        assertEquals("TP:ENTITY(@e[tag=s3])", scopedHit.value());
    }

    // =========================================================================
    // Test Grammar Fixtures & Helpers
    // =========================================================================

    private static <S extends TrackedInput, T> T freshParse(Grammar<S, T> grammar, String text) {
        return freshParseWithStats(grammar, text).value();
    }

    @SuppressWarnings("unchecked")
    private static <S extends TrackedInput, T> ParseResult<T> freshParseWithStats(Grammar<S, T> grammar, String text) {
        if (text == null) {
            return new ParseResult<>(null, 0, MacroParseOutcome.ZERO_STATS, new MemoTable(0), null);
        }
        S input = (S) new TrackingStringReader(text);
        IncrementalParseState<S> state = new IncrementalParseState<>(input, false);
        T value = grammar.parse(state);
        return new ParseResult<>(value, value != null ? state.mark() : 0, state.stats(), state.memoTable(), null);
    }

    // --- Nested Command + Compound Grammar (for frontier pruning & injection tests) ---

    private record CmdAst(List<String> executeClauses, String storage, List<String> pathSteps, Map<String, String> compound) {}
    private record KvEntry(String key, String value) {}

    private record CommandGrammarFixture(Grammar<TrackingStringReader, CmdAst> grammar) {}

    private static CommandGrammarFixture buildCommandGrammar() {
        Dictionary<TrackingStringReader> dict = new Dictionary<>();
        Atom<String> ident = Atom.of("ident");
        Atom<Integer> integer = Atom.of("integer");
        Atom<String> quoted = Atom.of("quoted");
        Atom<String> selector = Atom.of("selector");
        Atom<String> coordToken = Atom.of("coordToken");
        Atom<String> execClause = Atom.of("execClause");
        Atom<List<String>> execClauses = Atom.of("execClauses");
        Atom<String> resourceId = Atom.of("resourceId");
        Atom<String> nsAtom = Atom.of("ns");
        Atom<String> pathAtom = Atom.of("pathName");
        Atom<String> pathStep = Atom.of("pathStep");
        Atom<List<String>> pathSteps = Atom.of("pathSteps");
        Atom<String> nbtVal = Atom.of("nbtVal");
        Atom<KvEntry> kvEntry = Atom.of("kvEntry");
        Atom<List<KvEntry>> kvList = Atom.of("kvList");
        Atom<Map<String, String>> compound = Atom.of("compound");
        Atom<String> c1 = Atom.of("c1");
        Atom<String> c2 = Atom.of("c2");
        Atom<String> c3 = Atom.of("c3");
        Atom<String> tagKey = Atom.of("tagKey");
        Atom<String> tagVal = Atom.of("tagVal");
        Atom<CmdAst> cmd = Atom.of("cmd");

        dict.put(ident, StringTerms.identifier());
        dict.put(integer, StringTerms.integer());
        dict.put(quoted, StringTerms.quotedString());

        // selector: "@e[tag=<ident>]" | "@p" | "@s"
        dict.put(selector,
                Term.alternative(
                        Term.sequence(
                                StringTerms.literal("@e["),
                                dict.namedWithAlias(ident, tagKey),
                                StringTerms.character('='),
                                dict.namedWithAlias(ident, tagVal),
                                StringTerms.character(']')
                        ),
                        Term.sequence(StringTerms.literal("@p"), Term.marker(tagKey, "p"), Term.marker(tagVal, "")),
                        Term.sequence(StringTerms.literal("@s"), Term.marker(tagKey, "s"), Term.marker(tagVal, ""))
                ),
                scope -> {
                    String k = scope.getOrThrow(tagKey);
                    String v = scope.getOrThrow(tagVal);
                    return v.isEmpty() ? "@" + k : "@e[" + k + "=" + v + "]";
                });

        // coordToken: '~' integer? | integer
        dict.put(coordToken,
                Term.alternative(
                        Term.sequence(
                                StringTerms.character('~'),
                                Term.optional(dict.named(integer)),
                                Term.marker(c1, "~")
                        ),
                        Term.sequence(
                                dict.named(integer),
                                Term.marker(c1, "")
                        )
                ),
                scope -> {
                    String tilde = scope.getOrThrow(c1);
                    Integer n = scope.get(integer);
                    return tilde + (n != null ? n.toString() : "");
                });

        // execClause: ("as " selector | "positioned " coord coord coord) ' '
        NamedRule<TrackingStringReader, String> execClauseRule = dict.put(execClause,
                Term.alternative(
                        Term.sequence(
                                StringTerms.word("as"),
                                StringTerms.character(' '),
                                dict.named(selector),
                                StringTerms.character(' ')
                        ),
                        Term.sequence(
                                StringTerms.word("positioned"),
                                StringTerms.character(' '),
                                dict.namedWithAlias(coordToken, c1),
                                StringTerms.character(' '),
                                dict.namedWithAlias(coordToken, c2),
                                StringTerms.character(' '),
                                dict.namedWithAlias(coordToken, c3),
                                StringTerms.character(' ')
                        )
                ),
                scope -> {
                    String sel = scope.get(selector);
                    if (sel != null) {
                        return "as:" + sel;
                    }
                    return "pos:" + scope.getOrThrow(c1) + "," + scope.getOrThrow(c2) + "," + scope.getOrThrow(c3);
                });

        dict.put(resourceId,
                Term.sequence(dict.namedWithAlias(ident, nsAtom), StringTerms.character(':'), dict.namedWithAlias(ident, pathAtom)),
                scope -> scope.getOrThrow(nsAtom) + ":" + scope.getOrThrow(pathAtom));

        NamedRule<TrackingStringReader, String> pathStepRule = dict.put(pathStep,
                Term.alternative(
                        Term.sequence(StringTerms.character('['), dict.named(integer), StringTerms.character(']')),
                        Term.sequence(Term.optional(StringTerms.character('.')), dict.named(ident))
                ),
                scope -> {
                    Integer idx = scope.get(integer);
                    return idx != null ? "[" + idx + "]" : "." + scope.getOrThrow(ident);
                });

        // nbtVal: quoted | integer 'f'?
        dict.put(nbtVal,
                Term.alternative(
                        Term.sequence(dict.named(quoted), Term.marker(c1, "S")),
                        Term.sequence(dict.named(integer), StringTerms.character('f'), Term.marker(c1, "F")),
                        Term.sequence(dict.named(integer), Term.marker(c1, "I"))
                ),
                scope -> switch (scope.getOrThrow(c1)) {
                    case "S" -> "S:" + scope.getOrThrow(quoted);
                    case "F" -> "F:" + scope.getOrThrow(integer);
                    default -> "I:" + scope.getOrThrow(integer);
                });

        NamedRule<TrackingStringReader, KvEntry> kvEntryRule = dict.put(kvEntry,
                Term.sequence(dict.named(ident), StringTerms.character(':'), dict.named(nbtVal)),
                scope -> new KvEntry(scope.getOrThrow(ident), scope.getOrThrow(nbtVal)));

        dict.put(compound,
                Term.sequence(
                        StringTerms.character('{'),
                        Term.repeatedWithSeparator(kvEntryRule, kvList, StringTerms.character(','), 0, false),
                        StringTerms.character('}')
                ),
                scope -> {
                    Map<String, String> map = new LinkedHashMap<>();
                    for (KvEntry e : scope.getOrThrow(kvList)) {
                        map.put(e.key(), e.value());
                    }
                    return Map.copyOf(map);
                });

        NamedRule<TrackingStringReader, CmdAst> cmdRule = dict.put(
                cmd,
                Term.sequence(
                        Term.optional(Term.sequence(
                                StringTerms.word("execute"),
                                StringTerms.character(' '),
                                Term.repeated(execClauseRule, execClauses, 1),
                                StringTerms.word("run"),
                                StringTerms.character(' ')
                        )),
                        StringTerms.word("data"),
                        StringTerms.character(' '),
                        StringTerms.word("modify"),
                        StringTerms.character(' '),
                        StringTerms.word("storage"),
                        StringTerms.character(' '),
                        dict.named(resourceId),
                        StringTerms.character(' '),
                        Term.repeated(pathStepRule, pathSteps, 1),
                        StringTerms.character(' '),
                        StringTerms.word("set"),
                        StringTerms.character(' '),
                        StringTerms.word("value"),
                        StringTerms.character(' '),
                        dict.named(compound),
                        StringTerms.eof()
                ),
                scope -> new CmdAst(
                        scope.getOrDefault(execClauses, List.of()),
                        scope.getOrThrow(resourceId),
                        scope.getOrThrow(pathSteps),
                        scope.getOrThrow(compound)
                )
        );

        return new CommandGrammarFixture(new Grammar<>(dict, cmdRule));
    }

    // --- Polymorphic Multi-Command Grammar (tp Entity/Vec3, scoreboard set/add/remove, demo, pair) ---

    private record PolymorphicGrammarFixture(Grammar<TrackingStringReader, String> grammar) {}

    private static PolymorphicGrammarFixture buildPolymorphicGrammar() {
        Dictionary<TrackingStringReader> dict = new Dictionary<>();
        Atom<String> ident = Atom.of("ident");
        Atom<Integer> integer = Atom.of("integer");
        Atom<String> selector = Atom.of("selector");
        Atom<String> coord = Atom.of("coord");
        Atom<String> vec3 = Atom.of("vec3");
        Atom<String> tpPrefix = Atom.of("tpPrefix");
        Atom<String> sbPrefix = Atom.of("sbPrefix");
        Atom<String> setTarget = Atom.of("setTarget");
        Atom<String> addTarget = Atom.of("addTarget");
        Atom<String> remTarget = Atom.of("remTarget");
        Atom<String> demoKw = Atom.of("demoKw");
        Atom<String> listKw = Atom.of("listKw");
        Atom<String> tailWord = Atom.of("tailWord");
        Atom<String> a1 = Atom.of("a1");
        Atom<String> a2 = Atom.of("a2");
        Atom<String> a3 = Atom.of("a3");
        Atom<String> result = Atom.of("result");
        Atom<String> top = Atom.of("top");

        dict.put(ident, StringTerms.identifier());
        dict.put(integer, StringTerms.integer());
        dict.put(demoKw, StringTerms.word("demo"), scope -> "demo");
        dict.put(listKw, StringTerms.word("list"), scope -> "list");
        dict.put(tailWord, StringTerms.identifier());

        dict.put(selector,
                Term.alternative(
                        Term.sequence(
                                StringTerms.literal("@e[tag="),
                                dict.namedWithAlias(ident, a1),
                                StringTerms.character(']')
                        ),
                        Term.sequence(StringTerms.literal("@p"), Term.marker(a1, "@p")),
                        Term.sequence(StringTerms.literal("@s"), Term.marker(a1, "@s"))
                ),
                scope -> {
                    String s = scope.getOrThrow(a1);
                    return s.startsWith("@") ? s : "@e[tag=" + s + "]";
                });

        dict.put(coord,
                Term.alternative(
                        Term.sequence(StringTerms.character('~'), Term.optional(dict.named(integer)), Term.marker(a1, "~")),
                        Term.sequence(dict.named(integer), Term.marker(a1, ""))
                ),
                scope -> {
                    Integer n = scope.get(integer);
                    return scope.getOrThrow(a1) + (n != null ? n.toString() : "");
                });

        dict.put(vec3,
                Term.sequence(
                        dict.namedWithAlias(coord, a1),
                        StringTerms.character(' '),
                        dict.namedWithAlias(coord, a2),
                        StringTerms.character(' '),
                        dict.namedWithAlias(coord, a3)
                ),
                scope -> scope.getOrThrow(a1) + "," + scope.getOrThrow(a2) + "," + scope.getOrThrow(a3));

        dict.put(tpPrefix,
                Term.sequence(StringTerms.word("tp"), StringTerms.character(' '), dict.named(selector), StringTerms.character(' ')),
                scope -> scope.getOrThrow(selector));

        dict.put(sbPrefix,
                Term.sequence(StringTerms.word("scoreboard"), StringTerms.character(' '), StringTerms.word("players"), StringTerms.character(' ')),
                scope -> "sb");

        // Distinct static suffix rules per scoreboard sub-command to verify polymorphic union accumulation!
        dict.put(setTarget,
                Term.sequence(dict.named(selector), StringTerms.character(' '), dict.named(ident), StringTerms.character(' ')),
                scope -> scope.getOrThrow(ident));
        dict.put(addTarget,
                Term.sequence(dict.named(selector), StringTerms.character(' '), dict.named(ident), StringTerms.character(' ')),
                scope -> scope.getOrThrow(ident));
        dict.put(remTarget,
                Term.sequence(dict.named(selector), StringTerms.character(' '), dict.named(ident), StringTerms.character(' ')),
                scope -> scope.getOrThrow(ident));

        NamedRule<TrackingStringReader, String> topRule = dict.put(
                top,
                Term.alternative(
                        // tp @s <Entity | Vec3>
                        Term.sequence(
                                dict.named(tpPrefix),
                                Term.alternative(
                                        Term.sequence(dict.namedWithAlias(selector, a1), Term.marker(result, "TP_E")),
                                        Term.sequence(dict.namedWithAlias(vec3, a1), Term.marker(result, "TP_V"))
                                ),
                                StringTerms.eof()
                        ),
                        // scoreboard players <set|add|remove> @s <obj> <int>
                        Term.sequence(
                                dict.named(sbPrefix),
                                Term.alternative(
                                        Term.sequence(StringTerms.word("set"), StringTerms.character(' '),
                                                dict.namedWithAlias(setTarget, a2), Term.marker(a1, "set")),
                                        Term.sequence(StringTerms.word("add"), StringTerms.character(' '),
                                                dict.namedWithAlias(addTarget, a2), Term.marker(a1, "add")),
                                        Term.sequence(StringTerms.word("remove"), StringTerms.character(' '),
                                                dict.namedWithAlias(remTarget, a2), Term.marker(a1, "remove"))
                                ),
                                dict.named(integer),
                                StringTerms.eof(),
                                Term.marker(result, "SB")
                        ),
                        // demo <list | ident> [tail]
                        Term.sequence(
                                dict.named(demoKw),
                                StringTerms.character(' '),
                                Term.alternative(
                                        Term.sequence(dict.named(listKw), Term.marker(a1, "LIST")),
                                        Term.sequence(dict.namedWithAlias(ident, a1))
                                ),
                                Term.optional(Term.sequence(StringTerms.character(' '), dict.namedWithAlias(tailWord, a2))),
                                StringTerms.eof(),
                                Term.marker(result, "DEMO")
                        ),
                        // pair <x> mid <y> <z>
                        Term.sequence(
                                StringTerms.word("pair"),
                                StringTerms.character(' '),
                                dict.namedWithAlias(ident, a1),
                                StringTerms.character(' '),
                                StringTerms.word("mid"),
                                StringTerms.character(' '),
                                dict.namedWithAlias(ident, a2),
                                StringTerms.character(' '),
                                dict.namedWithAlias(ident, a3),
                                StringTerms.eof(),
                                Term.marker(result, "PAIR")
                        )
                ),
                scope -> switch (scope.getOrThrow(result)) {
                    case "TP_E" -> "TP:ENTITY(" + scope.getOrThrow(a1) + ")";
                    case "TP_V" -> "TP:VEC3(" + scope.getOrThrow(a1) + ")";
                    case "SB" -> "SB:" + scope.getOrThrow(a1) + ":" + scope.getOrThrow(a2) + ":" + scope.getOrThrow(integer);
                    case "DEMO" -> {
                        String head = scope.getOrThrow(a1);
                        String base = head.equals("LIST") ? "DEMO:LIST" : "DEMO:IDENT(" + head + ")";
                        String tail = scope.get(a2);
                        yield tail != null ? base + "+" + tail : base;
                    }
                    case "PAIR" -> "PAIR:" + scope.getOrThrow(a1) + "|" + scope.getOrThrow(a2) + "|" + scope.getOrThrow(a3);
                    default -> throw new IllegalStateException();
                }
        );

        return new PolymorphicGrammarFixture(new Grammar<>(dict, topRule));
    }

    // --- Minimal standalone TrackedInput (proves zero dependency on TrackingStringReader) ---

    private static final class SimpleTrackedInput implements TrackedInput {
        private final String text;
        private int cursor = 0;
        private ExaminationTracker tracker = ExaminationTracker.NO_OP;

        SimpleTrackedInput(String text) {
            this.text = Objects.requireNonNull(text, "text");
        }

        @Override
        public void attachTracker(ExaminationTracker tracker) {
            this.tracker = tracker != null ? tracker : ExaminationTracker.NO_OP;
        }

        @Override
        public int cursor() {
            return cursor;
        }

        @Override
        public void setCursor(int cursor) {
            this.cursor = cursor;
        }

        @Override
        public int length() {
            tracker.noteExamined(text.length() + 1);
            return text.length();
        }

        @Override
        public int rawLength() {
            return text.length();
        }

        @Override
        public String rawText() {
            return text;
        }

        @Override
        public boolean canRead() {
            return canRead(1);
        }

        @Override
        public boolean canRead(int len) {
            if (cursor + len <= text.length()) {
                tracker.noteExaminedRange(cursor, cursor + len);
                return true;
            }
            tracker.noteExaminedRange(cursor, text.length() + 1);
            return false;
        }

        @Override
        public char peek() {
            tracker.noteExaminedRange(cursor, cursor + 1);
            return text.charAt(cursor);
        }

        @Override
        public char peek(int offset) {
            int idx = cursor + offset;
            tracker.noteExaminedRange(idx, idx + 1);
            return text.charAt(idx);
        }

        @Override
        public char read() {
            char c = peek();
            cursor++;
            return c;
        }

        @Override
        public void skip() {
            tracker.noteExaminedRange(cursor, cursor + 1);
            cursor++;
        }

        @Override
        public void skip(int count) {
            if (count > 0) {
                tracker.noteExaminedRange(cursor, Math.min(text.length() + 1, cursor + count));
                cursor += count;
            }
        }

        @Override
        public char charAt(int index) {
            tracker.noteExaminedRange(index, index + 1);
            return text.charAt(index);
        }

        @Override
        public String substring(int startInclusive, int endExclusive) {
            tracker.noteExaminedRange(startInclusive, endExclusive);
            return text.substring(startInclusive, endExclusive);
        }

        @Override
        public boolean matchesChar(char expected) {
            if (cursor >= text.length()) {
                tracker.noteExaminedRange(cursor, text.length() + 1);
                return false;
            }
            tracker.noteExaminedRange(cursor, cursor + 1);
            return text.charAt(cursor) == expected;
        }

        @Override
        public boolean consumeChar(char expected) {
            if (matchesChar(expected)) {
                cursor++;
                return true;
            }
            return false;
        }

        @Override
        public boolean matchesLiteral(String literal) {
            for (int i = 0; i < literal.length(); i++) {
                int idx = cursor + i;
                if (idx >= text.length()) {
                    tracker.noteExaminedRange(cursor, text.length() + 1);
                    return false;
                }
                if (text.charAt(idx) != literal.charAt(i)) {
                    tracker.noteExaminedRange(cursor, idx + 1);
                    return false;
                }
            }
            if (!literal.isEmpty()) {
                tracker.noteExaminedRange(cursor, cursor + literal.length());
            }
            return true;
        }

        @Override
        public boolean consumeLiteral(String literal) {
            if (matchesLiteral(literal)) {
                cursor += literal.length();
                return true;
            }
            return false;
        }
    }
}
