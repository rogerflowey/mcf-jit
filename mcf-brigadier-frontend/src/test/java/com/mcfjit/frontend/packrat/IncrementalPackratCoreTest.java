package com.mcfjit.frontend.packrat;

import com.mcfjit.frontend.packrat.core.Atom;
import com.mcfjit.frontend.packrat.core.DerivationNode;
import com.mcfjit.frontend.packrat.core.Dictionary;
import com.mcfjit.frontend.packrat.core.Grammar;
import com.mcfjit.frontend.packrat.core.IncrementalParseState;
import com.mcfjit.frontend.packrat.core.IncrementalSession;
import com.mcfjit.frontend.packrat.core.MemoEntry;
import com.mcfjit.frontend.packrat.core.MemoTable;
import com.mcfjit.frontend.packrat.core.NamedRule;
import com.mcfjit.frontend.packrat.core.ParseResult;
import com.mcfjit.frontend.packrat.core.Scope;
import com.mcfjit.frontend.packrat.core.StringTerms;
import com.mcfjit.frontend.packrat.core.Term;
import com.mcfjit.frontend.packrat.core.TextEdit;
import com.mcfjit.frontend.packrat.core.TrackingStringReader;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Comprehensive unit, boundary, Brigadier-integration, derivation-trace, and randomized fuzz
 * parity tests for {@code com.mcfjit.frontend.packrat.core}.
 */
class IncrementalPackratCoreTest {

    // =========================================================================
    // 1. Scope & Dictionary & Basic Combinators
    // =========================================================================

    @Test
    void scopeFrameIsolationSplitClearMergeAndPop() {
        Scope scope = new Scope();
        Atom<String> a = Atom.of("a");
        Atom<String> b = Atom.of("b");
        Atom<String> c = Atom.of("c");

        assertTrue(scope.hasOnlySingleFrame());
        scope.put(a, "root-a");
        assertEquals("root-a", scope.get(a));
        assertEquals("root-a", scope.get(Atom.of("a"))); // value equality
        assertEquals("fallback", scope.getOrDefault(b, "fallback"));
        assertThrows(IllegalStateException.class, () -> scope.getOrThrow(b));

        // splitFrame sees parent bindings in same rule and shadows locally
        scope.splitFrame();
        assertFalse(scope.hasOnlySingleFrame());
        assertEquals("root-a", scope.get(a));
        scope.put(a, "branch1-a");
        scope.put(b, "branch1-b");
        assertEquals("branch1-a", scope.get(a));
        assertEquals("branch1-b", scope.get(b));

        // clearFrameValues resets branch1 without losing parent bindings
        scope.clearFrameValues();
        assertEquals("root-a", scope.get(a));
        assertNull(scope.get(b));

        // branch2 binds c and shadows a, then merges into root
        scope.put(a, "branch2-a");
        scope.put(c, "branch2-c");
        scope.mergeFrame();
        assertTrue(scope.hasOnlySingleFrame());
        assertEquals("branch2-a", scope.get(a));
        assertEquals("branch2-c", scope.getOrThrow(c));
        assertNull(scope.get(b));

        // pushFrame creates an isolated rule frame that blocks outer bindings
        scope.pushFrame();
        assertFalse(scope.hasOnlySingleFrame());
        assertNull(scope.get(a));
        assertNull(scope.get(c));
        scope.put(a, "inner-a");
        assertEquals("inner-a", scope.get(a));
        scope.popFrame();

        assertTrue(scope.hasOnlySingleFrame());
        assertEquals("branch2-a", scope.get(a));
        assertEquals("branch2-c", scope.get(c));

        // Nested splitFrame -> splitFrame -> mergeFrame -> popFrame must NOT mutate root frame!
        scope.splitFrame();
        scope.splitFrame();
        scope.put(a, "deep-shadow-a");
        scope.mergeFrame(); // merges into middle split frame, NOT root
        assertEquals("deep-shadow-a", scope.get(a));
        scope.popFrame(); // discards middle split frame -> root intact!
        assertTrue(scope.hasOnlySingleFrame());
        assertEquals("branch2-a", scope.get(a));

        // Explicit null binding shadows parent binding
        scope.splitFrame();
        scope.put(a, null);
        assertNull(scope.get(a));
        scope.popFrame();
        assertEquals("branch2-a", scope.get(a));
    }

    @Test
    void dictionaryDenseIdsForwardReferencesAndValidation() {
        Dictionary<TrackingStringReader> dict = new Dictionary<>();
        Atom<String> first = Atom.of("first");
        Atom<String> second = Atom.of("second");

        NamedRule<TrackingStringReader, String> fwd = dict.forward(first);
        assertEquals(0, fwd.ruleId());
        assertSame(fwd, dict.forward(Atom.of("first"))); // same Atom name -> same NamedRule & ruleId
        assertThrows(IllegalStateException.class, dict::checkAllBound);
        assertThrows(IllegalStateException.class, () -> dict.getOrThrow(first));

        dict.put(first, StringTerms.identifier());
        dict.put(second, StringTerms.quotedString());
        dict.checkAllBound();

        assertEquals(2, dict.ruleCount());
        assertSame(fwd, dict.ruleById(0));
        assertSame(dict.getOrThrow(second), dict.ruleById(1));
        assertThrows(IllegalStateException.class, () -> dict.put(first, StringTerms.identifier()));
    }

    @Test
    void combinatorsSequenceAlternativeCutOptionalRepeatedAndLookahead() {
        Dictionary<TrackingStringReader> dict = new Dictionary<>();
        Atom<String> kw = Atom.of("kw");
        Atom<String> id = Atom.of("id");
        Atom<String> alias = Atom.of("alias");
        Atom<String> stmt = Atom.of("stmt");
        Atom<List<Integer>> nums = Atom.of("nums");
        Atom<List<Integer>> csv = Atom.of("csv");
        Atom<Integer> num = Atom.of("num");

        NamedRule<TrackingStringReader, Integer> numRule = dict.put(num, StringTerms.integer());
        dict.put(id, StringTerms.identifier());

        // Cut inside alternative: "let <cut> <id>" must NOT fall back to plain <id> when <id> fails!
        NamedRule<TrackingStringReader, String> stmtRule = dict.put(
                stmt,
                Term.alternative(
                        Term.sequence(
                                StringTerms.word("let"),
                                Term.cut(),
                                StringTerms.requiredWhitespace(),
                                dict.namedWithAlias(id, alias),
                                Term.marker(kw, "LET")
                        ),
                        Term.sequence(
                                dict.namedWithAlias(id, alias),
                                Term.marker(kw, "EXPR")
                        )
                ),
                scope -> scope.getOrThrow(kw) + ":" + scope.getOrThrow(alias)
        );
        Grammar<TrackingStringReader, String> stmtGrammar = new Grammar<>(dict, stmtRule);

        assertEquals("LET:foo", stmtGrammar.parse(new IncrementalParseState<>(new TrackingStringReader("let foo"))));
        assertEquals("EXPR:bar", stmtGrammar.parse(new IncrementalParseState<>(new TrackingStringReader("bar"))));
        // Cut committed after "let" -> fails instead of falling back to EXPR:let!
        assertNull(stmtGrammar.parse(new IncrementalParseState<>(new TrackingStringReader("let 123"))));

        // Cut inside optional: optional(sequence("=", cut(), num)) fails when "=" matched but num fails
        Dictionary<TrackingStringReader> optDict = new Dictionary<>();
        Atom<String> optTop = Atom.of("optTop");
        NamedRule<TrackingStringReader, Integer> optNum = optDict.put(num, StringTerms.integer());
        NamedRule<TrackingStringReader, String> optRule = optDict.put(
                optTop,
                Term.sequence(
                        StringTerms.charsWhile(Character::isLetter, 1, id),
                        Term.optional(Term.sequence(
                                StringTerms.character('='),
                                Term.cut(),
                                Term.named(optNum)
                        ))
                ),
                scope -> scope.getOrThrow(id) + "=" + scope.getOrDefault(num, -1)
        );
        Grammar<TrackingStringReader, String> optGrammar = new Grammar<>(optDict, optRule);
        assertEquals("x=-1", optGrammar.parse(new IncrementalParseState<>(new TrackingStringReader("x"))));
        assertEquals("x=42", optGrammar.parse(new IncrementalParseState<>(new TrackingStringReader("x=42"))));
        assertNull(optGrammar.parse(new IncrementalParseState<>(new TrackingStringReader("x=bad"))));

        // Repeated & repeatedWithSeparator (trailing disallowed vs allowed)
        Dictionary<TrackingStringReader> repDict = new Dictionary<>();
        NamedRule<TrackingStringReader, Integer> rNum = repDict.put(num, StringTerms.integer());
        Atom<List<Integer>> strictCsv = Atom.of("strictCsv");
        Atom<List<Integer>> trailingCsv = Atom.of("trailingCsv");
        Atom<List<Integer>> spacedNums = Atom.of("spacedNums");

        NamedRule<TrackingStringReader, List<Integer>> strictRule = repDict.put(
                strictCsv,
                Term.sequence(
                        StringTerms.character('['),
                        Term.repeatedWithSeparator(rNum, csv, StringTerms.character(','), 1, false),
                        StringTerms.character(']')
                ),
                scope -> scope.getOrThrow(csv)
        );
        NamedRule<TrackingStringReader, List<Integer>> trailingRule = repDict.put(
                trailingCsv,
                Term.sequence(
                        StringTerms.character('['),
                        Term.repeatedWithSeparator(rNum, csv, StringTerms.character(','), 0, true),
                        StringTerms.character(']')
                ),
                scope -> scope.getOrThrow(csv)
        );
        NamedRule<TrackingStringReader, List<Integer>> spacedRule = repDict.put(
                spacedNums,
                Term.repeated(
                        repDict.put(Atom.of("wsNum"),
                                Term.sequence(StringTerms.whitespace(), Term.named(rNum)),
                                scope -> scope.getOrThrow(num)),
                        nums,
                        2
                ),
                scope -> scope.getOrThrow(nums)
        );

        Grammar<TrackingStringReader, List<Integer>> strictG = new Grammar<>(repDict, strictRule);
        Grammar<TrackingStringReader, List<Integer>> trailingG = new Grammar<>(repDict, trailingRule);
        Grammar<TrackingStringReader, List<Integer>> spacedG = new Grammar<>(repDict, spacedRule);

        assertEquals(List.of(1, 2, 3), strictG.parse(new IncrementalParseState<>(new TrackingStringReader("[1,2,3]"))));
        assertNull(strictG.parse(new IncrementalParseState<>(new TrackingStringReader("[]"))));
        assertNull(strictG.parse(new IncrementalParseState<>(new TrackingStringReader("[1,2,]"))));

        assertEquals(List.of(), trailingG.parse(new IncrementalParseState<>(new TrackingStringReader("[]"))));
        assertEquals(List.of(1, 2), trailingG.parse(new IncrementalParseState<>(new TrackingStringReader("[1,2,]"))));
        assertNull(trailingG.parse(new IncrementalParseState<>(new TrackingStringReader("[,]"))));

        assertEquals(List.of(10, 20, 30), spacedG.parse(new IncrementalParseState<>(new TrackingStringReader("10 20 30"))));
        assertNull(spacedG.parse(new IncrementalParseState<>(new TrackingStringReader("10"))));

        // Positive/negative lookahead, empty, fail, charRange
        Dictionary<TrackingStringReader> laDict = new Dictionary<>();
        Atom<String> laTop = Atom.of("laTop");
        NamedRule<TrackingStringReader, String> laRule = laDict.put(
                laTop,
                Term.sequence(
                        Term.positiveLookahead(StringTerms.charRange('a', 'z')),
                        Term.negativeLookahead(StringTerms.word("for")),
                        Term.empty(),
                        Term.alternative(Term.fail("always fail"), StringTerms.charsWhile(Character::isLetter, 1, id))
                ),
                scope -> scope.getOrThrow(id)
        );
        Grammar<TrackingStringReader, String> laG = new Grammar<>(laDict, laRule);
        assertEquals("format", laG.parse(new IncrementalParseState<>(new TrackingStringReader("format"))));
        assertNull(laG.parse(new IncrementalParseState<>(new TrackingStringReader("for"))));
        assertNull(laG.parse(new IncrementalParseState<>(new TrackingStringReader("Foo"))));
    }

    @Test
    void recursiveArithmeticGrammarWithIncrementalEdit() {
        // expr   -> term (('+' | '-') term)*
        // term   -> factor (('*' | '/') factor)*
        // factor -> '(' expr ')' | integer
        Dictionary<TrackingStringReader> dict = new Dictionary<>();
        Atom<Integer> expr = Atom.of("expr");
        Atom<Integer> term = Atom.of("term");
        Atom<Integer> factor = Atom.of("factor");
        Atom<Integer> left = Atom.of("left");
        Atom<Integer> right = Atom.of("right");
        Atom<String> op = Atom.of("op");
        Atom<List<OpRhs>> rest = Atom.of("rest");
        Atom<OpRhs> addTail = Atom.of("addTail");
        Atom<OpRhs> mulTail = Atom.of("mulTail");
        Atom<Integer> num = Atom.of("num");

        dict.put(num, StringTerms.integer());
        dict.put(factor,
                Term.alternative(
                        Term.sequence(
                                StringTerms.whitespace(),
                                StringTerms.character('('),
                                dict.named(expr),
                                StringTerms.whitespace(),
                                StringTerms.character(')')
                        ),
                        Term.sequence(
                                StringTerms.whitespace(),
                                dict.namedWithAlias(num, expr)
                        )
                ),
                scope -> scope.getOrThrow(expr));

        NamedRule<TrackingStringReader, OpRhs> mulTailRule = dict.put(mulTail,
                Term.sequence(
                        StringTerms.whitespace(),
                        Term.alternative(
                                Term.sequence(StringTerms.character('*'), Term.marker(op, "*")),
                                Term.sequence(StringTerms.character('/'), Term.marker(op, "/"))
                        ),
                        dict.namedWithAlias(factor, right)
                ),
                scope -> new OpRhs(scope.getOrThrow(op), scope.getOrThrow(right)));

        dict.put(term,
                Term.sequence(
                        dict.namedWithAlias(factor, left),
                        Term.repeated(mulTailRule, rest, 0)
                ),
                scope -> {
                    int acc = scope.getOrThrow(left);
                    for (OpRhs step : scope.getOrThrow(rest)) {
                        acc = step.op().equals("*") ? acc * step.rhs() : acc / step.rhs();
                    }
                    return acc;
                });

        NamedRule<TrackingStringReader, OpRhs> addTailRule = dict.put(addTail,
                Term.sequence(
                        StringTerms.whitespace(),
                        Term.alternative(
                                Term.sequence(StringTerms.character('+'), Term.marker(op, "+")),
                                Term.sequence(StringTerms.character('-'), Term.marker(op, "-"))
                        ),
                        dict.namedWithAlias(term, right)
                ),
                scope -> new OpRhs(scope.getOrThrow(op), scope.getOrThrow(right)));

        NamedRule<TrackingStringReader, Integer> exprRule = dict.put(expr,
                Term.sequence(
                        dict.namedWithAlias(term, left),
                        Term.repeated(addTailRule, rest, 0)
                ),
                scope -> {
                    int acc = scope.getOrThrow(left);
                    for (OpRhs step : scope.getOrThrow(rest)) {
                        acc = step.op().equals("+") ? acc + step.rhs() : acc - step.rhs();
                    }
                    return acc;
                });

        Atom<Integer> top = Atom.of("top");
        NamedRule<TrackingStringReader, Integer> topRule = dict.put(top,
                Term.sequence(dict.named(expr), StringTerms.whitespace(), StringTerms.eof()),
                scope -> scope.getOrThrow(expr));

        Grammar<TrackingStringReader, Integer> grammar = new Grammar<>(dict, topRule);
        IncrementalSession<TrackingStringReader, Integer> session = new IncrementalSession<>(grammar, true);

        String initial = "(1 + 2 * 3) + (10 * 4 - 5)";
        ParseResult<Integer> r0 = session.parseInitial(new TrackingStringReader(initial));
        assertTrue(r0.succeeded());
        assertEquals(7 + 35, r0.value());

        // Edit only "4" -> "5" inside right parenthesized subtree: left subtree "(1 + 2 * 3)" MUST be reused!
        int idx4 = initial.indexOf('4');
        String edited = initial.substring(0, idx4) + "5" + initial.substring(idx4 + 1);
        ParseResult<Integer> r1 = session.parseIncremental(
                new TrackingStringReader(edited),
                List.of(TextEdit.replace(idx4, idx4 + 1, "5"))
        );
        assertTrue(r1.succeeded());
        assertEquals(7 + 45, r1.value());
        assertTrue(r1.stats().crossEditReuseHits() > 0, "Expected left subtree reuse");
        assertNotNull(r1.trace());
        assertTrue(hasReusedNode(r1.trace(), dict.getOrThrow(term).ruleId(), 0),
                "Expected left term at pos 0 to be marked reusedFromPrevious in derivation trace");
    }

    private record OpRhs(String op, int rhs) {}

    // =========================================================================
    // 2. Exact examinedLength Boundary Soundness Tests
    // =========================================================================

    @Test
    void pureInsertionRightAfterIdentifierInvalidatesIdentifier() {
        Dictionary<TrackingStringReader> dict = new Dictionary<>();
        Atom<String> ident = Atom.of("ident");
        NamedRule<TrackingStringReader, String> identRule = dict.put(ident, StringTerms.identifier());
        Grammar<TrackingStringReader, String> grammar = new Grammar<>(dict, identRule);

        IncrementalSession<TrackingStringReader, String> session = new IncrementalSession<>(grammar);
        ParseResult<String> r0 = session.parseInitial(new TrackingStringReader("abc"));
        assertEquals("abc", r0.value());

        // Verify examinedLength includes EOF probe: startPos=0, consumed=3, examined=4
        MemoEntry entry = r0.memoTable().get(0, identRule.ruleId());
        assertNotNull(entry);
        assertEquals(3, entry.consumedLength());
        assertEquals(4, entry.examinedLength());

        // Pure insertion right at pos 3 ("abc" -> "abcdef"): MUST invalidate!
        ParseResult<String> r1 = session.parseIncremental(
                new TrackingStringReader("abcdef"),
                List.of(TextEdit.insert(3, "def"))
        );
        assertEquals("abcdef", r1.value());
        assertEquals(0, r1.stats().crossEditReuseHits());
        assertEquals(1, r1.stats().invalidatedEntries());
    }

    @Test
    void replacementAfterTerminatingSpaceReusesPrefixIdentifier() {
        Dictionary<TrackingStringReader> dict = new Dictionary<>();
        Atom<String> first = Atom.of("first");
        Atom<String> second = Atom.of("second");
        Atom<String> word = Atom.of("word");
        Atom<List<String>> pair = Atom.of("pair");

        AtomicInteger wordExecs = new AtomicInteger();
        NamedRule<TrackingStringReader, String> wordRule = dict.put(word, state -> {
            wordExecs.incrementAndGet();
            return StringTerms.<TrackingStringReader>charsWhile(c -> !Character.isWhitespace(c), 1).parse(state);
        });
        NamedRule<TrackingStringReader, List<String>> pairRule = dict.put(
                pair,
                Term.sequence(
                        dict.namedWithAlias(word, first),
                        StringTerms.character(' '),
                        dict.namedWithAlias(word, second),
                        StringTerms.eof()
                ),
                scope -> List.of(scope.getOrThrow(first), scope.getOrThrow(second))
        );
        Grammar<TrackingStringReader, List<String>> grammar = new Grammar<>(dict, pairRule);

        IncrementalSession<TrackingStringReader, List<String>> session = new IncrementalSession<>(grammar, true);
        ParseResult<List<String>> r0 = session.parseInitial(new TrackingStringReader("abc xyz"));
        assertEquals(List.of("abc", "xyz"), r0.value());
        assertEquals(2, wordExecs.get());

        // "abc" has startPos=0, examinedLength=4 (peeked ' ' at index 3).
        // Replacing "xyz" at [4, 7) with "123" has oldStart=4 >= 4 -> MUST reuse "abc"!
        wordExecs.set(0);
        ParseResult<List<String>> r1 = session.parseIncremental(
                new TrackingStringReader("abc 123"),
                List.of(TextEdit.replace(4, 7, "123"))
        );
        assertEquals(List.of("abc", "123"), r1.value());
        assertEquals(1, wordExecs.get(), "Only second word should re-execute; 'abc' must be reused");
        assertTrue(r1.stats().crossEditReuseHits() >= 1);
        assertTrue(hasReusedNode(r1.trace(), wordRule.ruleId(), 0));
    }

    @Test
    void pureInsertionBeforeSuffixReusesShiftedSuffix() {
        Dictionary<TrackingStringReader> dict = new Dictionary<>();
        Atom<String> word = Atom.of("word");
        Atom<List<String>> words = Atom.of("words");
        Atom<List<String>> top = Atom.of("top");

        AtomicInteger wordExecs = new AtomicInteger();
        NamedRule<TrackingStringReader, String> wordRule = dict.put(word, state -> {
            wordExecs.incrementAndGet();
            return StringTerms.<TrackingStringReader>identifier().parse(state);
        });
        NamedRule<TrackingStringReader, List<String>> topRule = dict.put(
                top,
                Term.sequence(
                        Term.repeatedWithSeparator(wordRule, words, StringTerms.character(' '), 1, false),
                        StringTerms.eof()
                ),
                scope -> scope.getOrThrow(words)
        );
        Grammar<TrackingStringReader, List<String>> grammar = new Grammar<>(dict, topRule);

        IncrementalSession<TrackingStringReader, List<String>> session = new IncrementalSession<>(grammar, true);
        ParseResult<List<String>> r0 = session.parseInitial(new TrackingStringReader("abc xyz"));
        assertEquals(List.of("abc", "xyz"), r0.value());
        assertEquals(2, wordExecs.get());

        // Pure insertion of "foo " at index 4 ("abc xyz" -> "abc foo xyz"):
        // - "abc" at [0, 4) has x=4 <= 4 -> survives at pos 0!
        // - "xyz" at [4, 8) has startPos=4 >= 4 -> survives and shifts to pos 8!
        wordExecs.set(0);
        ParseResult<List<String>> r1 = session.parseIncremental(
                new TrackingStringReader("abc foo xyz"),
                List.of(TextEdit.insert(4, "foo "))
        );
        assertEquals(List.of("abc", "foo", "xyz"), r1.value());
        assertEquals(1, wordExecs.get(), "Both 'abc' and shifted 'xyz' must be reused; only 'foo' executes");
        assertEquals(2, r1.stats().crossEditReuseHits());
        assertTrue(hasReusedNode(r1.trace(), wordRule.ruleId(), 0));
        assertTrue(hasReusedNode(r1.trace(), wordRule.ruleId(), 8));
    }

    @Test
    void negativeLookaheadDependencyInvalidatesOnEditInsideLookahead() {
        Dictionary<TrackingStringReader> dict = new Dictionary<>();
        Atom<String> id = Atom.of("id");
        Atom<String> nonKw = Atom.of("nonKw");
        Atom<String> tail = Atom.of("tail");
        Atom<String> top = Atom.of("top");

        NamedRule<TrackingStringReader, String> idRule = dict.put(id, StringTerms.identifier());
        NamedRule<TrackingStringReader, String> nonKwRule = dict.put(
                nonKw,
                Term.sequence(
                        Term.negativeLookahead(StringTerms.word("return")),
                        Term.named(idRule)
                ),
                scope -> scope.getOrThrow(id)
        );
        NamedRule<TrackingStringReader, String> topRule = dict.put(
                top,
                Term.sequence(
                        dict.named(nonKw),
                        Term.optional(Term.sequence(StringTerms.character(' '), dict.namedWithAlias(id, tail))),
                        StringTerms.eof()
                ),
                scope -> scope.getOrThrow(nonKw) + ":" + scope.getOrDefault(tail, "")
        );
        Grammar<TrackingStringReader, String> grammar = new Grammar<>(dict, topRule);
        IncrementalSession<TrackingStringReader, String> session = new IncrementalSession<>(grammar);

        // "retur" -> succeeds (negative lookahead examined up to EOF at pos 5 -> examinedLength=6)
        ParseResult<String> r0 = session.parseInitial(new TrackingStringReader("retur"));
        assertEquals("retur:", r0.value());

        // Append "n" at pos 5 -> "return": MUST invalidate and FAIL!
        ParseResult<String> r1 = session.parseIncremental(
                new TrackingStringReader("return"),
                List.of(TextEdit.insert(5, "n"))
        );
        assertFalse(r1.succeeded(), "Appending 'n' completes forbidden keyword 'return'");

        // Delete "n" at [5, 6) -> "retur": MUST invalidate cached failure and SUCCEED!
        ParseResult<String> r2 = session.parseIncremental(
                new TrackingStringReader("retur"),
                List.of(TextEdit.delete(5, 6))
        );
        assertEquals("retur:", r2.value());

        // Now test prefix reuse when editing outside lookahead range: "retfoo bar" -> "retfoo baz"
        ParseResult<String> r3 = session.parseInitial(new TrackingStringReader("retfoo bar"));
        assertEquals("retfoo:bar", r3.value());
        // Edit "bar" -> "baz" at [7, 10): nonKw examined [0, 7) (space at 6), so x=7 <= 7 -> REUSED!
        ParseResult<String> r4 = session.parseIncremental(
                new TrackingStringReader("retfoo baz"),
                List.of(TextEdit.replace(7, 10, "baz"))
        );
        assertEquals("retfoo:baz", r4.value());
        assertTrue(r4.stats().crossEditReuseHits() >= 1);

        // Edit 'f'..'o' at [3, 6) to "urn" ("return baz"): inside lookahead -> MUST FAIL!
        ParseResult<String> r5 = session.parseIncremental(
                new TrackingStringReader("return baz"),
                List.of(TextEdit.replace(3, 6, "urn"))
        );
        assertFalse(r5.succeeded());
    }

    @Test
    void nestedRuleMemoHitPropagatesExaminedLengthAcrossMultipleConsecutiveEdits() {
        // Surgical 2-edit propagation test:
        //   tag   = "A" | "B"
        //   inner = "foobar" | "foo"   (on "foobaz": consumed=3, examined=6!)
        //   outer = tag inner          (stops at pos 4; ONLY knows about pos 6 via inner's examinedLength!)
        //
        // Initial: "Afoobaz" -> outer = "A:foo" (examined=7)
        // Edit 1:  "Bfoobaz" (replace 'A' at [0,1)) -> outer misses, tag re-parses, inner HITS from memo!
        //          outer MUST propagate inner's examinedLength (1 + 6 = 7) even though inner was a memo hit!
        // Edit 2:  "Bfoobar" (replace 'z' at [6,7) with 'r') -> outer MUST be invalidated (x=7 > 6)
        //          and re-parse "B:foobar"!
        Dictionary<TrackingStringReader> dict = new Dictionary<>();
        Atom<String> tag = Atom.of("tag");
        Atom<String> inner = Atom.of("inner");
        Atom<String> outer = Atom.of("outer");

        dict.put(tag,
                Term.alternative(
                        Term.sequence(StringTerms.literal("A"), Term.marker(tag, "A")),
                        Term.sequence(StringTerms.literal("B"), Term.marker(tag, "B"))
                ),
                scope -> scope.getOrThrow(tag));

        NamedRule<TrackingStringReader, String> innerRule = dict.put(inner,
                Term.alternative(
                        Term.sequence(StringTerms.literal("foobar"), Term.marker(inner, "foobar")),
                        Term.sequence(StringTerms.literal("foo"), Term.marker(inner, "foo"))
                ),
                scope -> scope.getOrThrow(inner));

        NamedRule<TrackingStringReader, String> outerRule = dict.put(outer,
                Term.sequence(dict.named(tag), dict.named(inner)),
                scope -> scope.getOrThrow(tag) + ":" + scope.getOrThrow(inner));

        Grammar<TrackingStringReader, String> grammar = new Grammar<>(dict, outerRule);
        IncrementalSession<TrackingStringReader, String> session = new IncrementalSession<>(grammar);

        // Initial parse
        ParseResult<String> r0 = session.parseInitial(new TrackingStringReader("Afoobaz"));
        assertEquals("A:foo", r0.value());
        assertEquals(6, r0.memoTable().get(1, innerRule.ruleId()).examinedLength());
        assertEquals(7, r0.memoTable().get(0, outerRule.ruleId()).examinedLength());

        // Edit 1: replace 'A' -> 'B' at [0, 1)
        ParseResult<String> r1 = session.parseIncremental(
                new TrackingStringReader("Bfoobaz"),
                List.of(TextEdit.replace(0, 1, "B"))
        );
        assertEquals("B:foo", r1.value());
        assertEquals(1, r1.stats().crossEditReuseHits(), "inner@1 must be a cross-edit memo hit");
        // Crucial assertion: outer@0 must STILL have examinedLength == 7 propagated from inner@1's memo hit!
        assertEquals(7, r1.memoTable().get(0, outerRule.ruleId()).examinedLength());

        // Edit 2: replace 'z' -> 'r' at [6, 7)
        ParseResult<String> r2 = session.parseIncremental(
                new TrackingStringReader("Bfoobar"),
                List.of(TextEdit.replace(6, 7, "r"))
        );
        assertEquals("B:foobar", r2.value(), "outer@0 must invalidate because propagated examinedLength covered pos 6");
    }

    @Test
    void emptyRuleAtInsertionOrDeletionBoundaryNeverCollides() {
        Dictionary<TrackingStringReader> dict = new Dictionary<>();
        Atom<String> emptyRuleAtom = Atom.of("emptyRule");
        NamedRule<TrackingStringReader, String> emptyRule = dict.put(
                emptyRuleAtom,
                Term.empty(),
                scope -> "EMPTY"
        );
        // Verify TextEdit.survives for examinedLength == 0
        assertFalse(TextEdit.survives(4, 0, List.of(TextEdit.insert(4, "abc"))));
        assertFalse(TextEdit.survives(2, 0, List.of(TextEdit.delete(2, 4))));
        assertFalse(TextEdit.survives(4, 0, List.of(TextEdit.delete(2, 4))));
        assertTrue(TextEdit.survives(1, 0, List.of(TextEdit.delete(2, 4))));
        assertTrue(TextEdit.survives(5, 0, List.of(TextEdit.delete(2, 4))));

        // Ensure MemoTable shift produces no collision when two positions collapse via deletion
        MemoTable table = new MemoTable(6, 0);
        table.put(new MemoEntry(emptyRule.ruleId(), 2, "EMPTY", 0, 0, true, 0));
        table.put(new MemoEntry(emptyRule.ruleId(), 4, "CD", 2, 2, true, 0));
        MemoTable.ShiftResult shifted = table.shiftForEdits(List.of(TextEdit.delete(2, 4)), 4);
        assertEquals(1, shifted.shiftedEntries());
        assertEquals(1, shifted.invalidatedEntries());
        assertEquals("CD", shifted.table().get(2, emptyRule.ruleId()).value());
    }

    // =========================================================================
    // 3. Brigadier Integration & getString() Conservative Tainting
    // =========================================================================

    @Test
    void brigadierArgumentTypesTrackExactBoundsAndTaintOnGetString() {
        Dictionary<TrackingStringReader> dict = new Dictionary<>();
        Atom<Integer> count = Atom.of("count");
        Atom<String> name = Atom.of("name");
        Atom<String> rest = Atom.of("rest");
        Atom<String> cmd = Atom.of("cmd");

        NamedRule<TrackingStringReader, Integer> countRule =
                dict.put(count, StringTerms.brigadier(IntegerArgumentType.integer(0, 500)));
        NamedRule<TrackingStringReader, String> nameRule =
                dict.put(name, StringTerms.brigadier(StringArgumentType.string()));
        NamedRule<TrackingStringReader, String> restRule =
                dict.put(rest, StringTerms.brigadier(StringArgumentType.greedyString()));
        NamedRule<TrackingStringReader, String> cmdRule = dict.put(
                cmd,
                Term.sequence(
                        dict.named(count),
                        StringTerms.character(' '),
                        dict.named(name),
                        StringTerms.character(' '),
                        dict.named(rest)
                ),
                scope -> scope.getOrThrow(count) + "|" + scope.getOrThrow(name) + "|" + scope.getOrThrow(rest)
        );
        Grammar<TrackingStringReader, String> grammar = new Grammar<>(dict, cmdRule);
        IncrementalSession<TrackingStringReader, String> session = new IncrementalSession<>(grammar, true);

        // Initial: "42 \"steve\" hello world"
        String s0 = "42 \"steve\" hello world";
        ParseResult<String> r0 = session.parseInitial(new TrackingStringReader(s0));
        assertEquals("42|steve|hello world", r0.value());
        assertTrue(r0.memoTable().get(0, countRule.ruleId()).pure());
        assertTrue(r0.memoTable().get(3, nameRule.ruleId()).pure());
        assertTrue(r0.memoTable().get(11, restRule.ruleId()).pure());

        // Edit only count "42" -> "120" at [0, 2): BOTH name ("steve") AND greedy rest ("hello world") MUST shift & reuse!
        String s1 = "120 \"steve\" hello world";
        ParseResult<String> r1 = session.parseIncremental(
                new TrackingStringReader(s1),
                List.of(TextEdit.replace(0, 2, "120"))
        );
        assertEquals("120|steve|hello world", r1.value());
        assertEquals(2, r1.stats().crossEditReuseHits());
        assertTrue(hasReusedNode(r1.trace(), nameRule.ruleId(), 4));
        assertTrue(hasReusedNode(r1.trace(), restRule.ruleId(), 12));

        // Append "!" to EOF -> greedyString examined to EOF+1 so it MUST invalidate while count & name reuse!
        String s2 = "120 \"steve\" hello world!";
        ParseResult<String> r2 = session.parseIncremental(
                new TrackingStringReader(s2),
                List.of(TextEdit.insert(s1.length(), "!"))
        );
        assertEquals("120|steve|hello world!", r2.value());
        assertEquals(2, r2.stats().crossEditReuseHits());
        assertTrue(hasReusedNode(r2.trace(), countRule.ruleId(), 0));
        assertTrue(hasReusedNode(r2.trace(), nameRule.ruleId(), 4));

        // Change count "120" -> "999" (exceeds IntegerArgumentType max 500) -> MUST fail!
        String s3 = "999 \"steve\" hello world!";
        ParseResult<String> r3 = session.parseIncremental(
                new TrackingStringReader(s3),
                List.of(TextEdit.replace(0, 3, "999"))
        );
        assertFalse(r3.succeeded());

        // Test conservative full-input tainting via reader.getString()!
        Dictionary<TrackingStringReader> taintDict = new Dictionary<>();
        Atom<String> prefix = Atom.of("prefix");
        Atom<String> impureWord = Atom.of("impureWord");
        Atom<String> taintTop = Atom.of("taintTop");

        taintDict.put(prefix,
                Term.alternative(
                        Term.sequence(StringTerms.character('!'), Term.marker(prefix, "!")),
                        Term.sequence(StringTerms.character('?'), Term.marker(prefix, "?"))
                ),
                scope -> scope.getOrThrow(prefix));

        NamedRule<TrackingStringReader, String> impureRule = taintDict.put(impureWord, state -> {
            TrackingStringReader reader = state.input();
            boolean hasBang = reader.getString().startsWith("!"); // Taints this rule as impure!
            String word = reader.readUnquotedString();
            if (word.isEmpty()) {
                return null;
            }
            return (hasBang ? "BANG:" : "PLAIN:") + word;
        });

        NamedRule<TrackingStringReader, String> taintTopRule = taintDict.put(
                taintTop,
                Term.sequence(taintDict.named(prefix), StringTerms.character(' '), taintDict.named(impureWord)),
                scope -> scope.getOrThrow(impureWord)
        );
        Grammar<TrackingStringReader, String> taintGrammar = new Grammar<>(taintDict, taintTopRule);
        IncrementalSession<TrackingStringReader, String> taintSession = new IncrementalSession<>(taintGrammar);

        ParseResult<String> t0 = taintSession.parseInitial(new TrackingStringReader("! hello"));
        assertEquals("BANG:hello", t0.value());
        assertFalse(t0.memoTable().get(2, impureRule.ruleId()).pure(), "getString() must mark rule impure");
        assertFalse(t0.memoTable().get(0, taintTopRule.ruleId()).pure(), "impurity must propagate to parent rule");

        // Edit pos 0 ('!' -> '?'), strictly BEFORE impureWord's startPos=2:
        // Because impureWord is impure, it MUST NOT be reused across edits!
        ParseResult<String> t1 = taintSession.parseIncremental(
                new TrackingStringReader("? hello"),
                List.of(TextEdit.replace(0, 1, "?"))
        );
        assertEquals("PLAIN:hello", t1.value());
        assertEquals(0, t1.stats().crossEditReuseHits());
    }

    @Test
    void derivationTraceRecordsFailedEarlierAlternatives() {
        Dictionary<TrackingStringReader> dict = new Dictionary<>();
        Atom<String> branchA = Atom.of("branchA");
        Atom<String> branchB = Atom.of("branchB");
        Atom<String> top = Atom.of("top");

        NamedRule<TrackingStringReader, String> aRule = dict.put(branchA,
                StringTerms.literal("alpha"), scope -> "A");
        NamedRule<TrackingStringReader, String> bRule = dict.put(branchB,
                StringTerms.literal("alps"), scope -> "B");
        NamedRule<TrackingStringReader, String> topRule = dict.put(top,
                Term.alternative(dict.namedWithAlias(branchA, top), dict.namedWithAlias(branchB, top)),
                scope -> scope.getOrThrow(top));

        Grammar<TrackingStringReader, String> grammar = new Grammar<>(dict, topRule);
        IncrementalSession<TrackingStringReader, String> session = new IncrementalSession<>(grammar, true);
        ParseResult<String> r = session.parseInitial(new TrackingStringReader("alps"));

        assertEquals("B", r.value());
        DerivationNode root = r.trace();
        assertNotNull(root);
        assertEquals(2, root.children().size());
        DerivationNode failedFirst = root.children().get(0);
        DerivationNode succeededSecond = root.children().get(1);
        assertEquals(aRule.ruleId(), failedFirst.ruleId());
        assertFalse(failedFirst.succeeded());
        assertEquals(4, failedFirst.examinedLength()); // matched "alp", mismatched 's' vs 'h' at index 3 -> 4
        assertEquals(bRule.ruleId(), succeededSecond.ruleId());
        assertTrue(succeededSecond.succeeded());
        assertEquals("B", succeededSecond.value());
    }

    @Test
    void backwardPeekAndSameParseImpureMemoHitPropagateTaint() {
        Dictionary<TrackingStringReader> dict = new Dictionary<>();
        Atom<String> leaf = Atom.of("leaf");
        Atom<String> wrapperA = Atom.of("wrapperA");
        Atom<String> wrapperB = Atom.of("wrapperB");
        Atom<String> top = Atom.of("top");

        // leaf peeks behind startPos (cursor - 1) -> must auto-taint as impure!
        NamedRule<TrackingStringReader, String> leafRule = dict.put(leaf, state -> {
            TrackingStringReader r = state.input();
            char prev = r.peek(-1);
            String w = StringTerms.<TrackingStringReader>identifier().parse(state);
            return w == null ? null : prev + w;
        });

        // wrapperA invokes leaf then fails; wrapperB invokes leaf at the SAME position (same-parse memo hit!)
        dict.put(wrapperA,
                Term.sequence(dict.named(leaf), StringTerms.literal("NEVER")),
                scope -> scope.getOrThrow(leaf));
        NamedRule<TrackingStringReader, String> wrapperBRule = dict.put(wrapperB,
                dict.named(leaf),
                scope -> scope.getOrThrow(leaf));
        NamedRule<TrackingStringReader, String> topRule = dict.put(top,
                Term.sequence(
                        StringTerms.charRange('A', 'Z'),
                        Term.alternative(
                                dict.namedWithAlias(wrapperA, top),
                                dict.namedWithAlias(wrapperB, top)
                        )
                ),
                scope -> scope.getOrThrow(top));

        Grammar<TrackingStringReader, String> grammar = new Grammar<>(dict, topRule);
        IncrementalSession<TrackingStringReader, String> session = new IncrementalSession<>(grammar);

        ParseResult<String> r0 = session.parseInitial(new TrackingStringReader("Afoo"));
        assertEquals("Afoo", r0.value());
        assertEquals(1, r0.stats().sameParseMemoHits(), "wrapperB must hit leaf from same-parse memo");
        assertFalse(r0.memoTable().get(1, leafRule.ruleId()).pure(), "peek(-1) must taint leaf");
        assertFalse(r0.memoTable().get(1, wrapperBRule.ruleId()).pure(),
                "Same-parse memo hit of impure leaf must propagate taint to wrapperB");

        // Edit pos 0 ('A' -> 'Z'): wrapperB at pos 1 must NOT be reused!
        ParseResult<String> r1 = session.parseIncremental(
                new TrackingStringReader("Zfoo"),
                List.of(TextEdit.replace(0, 1, "Z"))
        );
        assertEquals("Zfoo", r1.value());
        assertEquals(0, r1.stats().crossEditReuseHits());
    }

    @Test
    void textEditValidationAndShiftConsistency() {
        assertThrows(IllegalArgumentException.class, () -> new TextEdit(-1, 0, 0));
        assertThrows(IllegalArgumentException.class, () -> new TextEdit(3, 2, 0));
        assertThrows(IllegalArgumentException.class, () -> new TextEdit(2, 3, -2));

        // Overlapping / unsorted edits rejected
        assertThrows(IllegalArgumentException.class,
                () -> TextEdit.validate(List.of(TextEdit.replace(2, 5, "x"), TextEdit.replace(4, 6, "y"))));
        assertThrows(IllegalArgumentException.class,
                () -> TextEdit.validate(List.of(TextEdit.replace(5, 6, "x"), TextEdit.replace(1, 2, "y"))));
        assertThrows(IllegalArgumentException.class,
                () -> TextEdit.validate(List.of(TextEdit.replace(4, 8, "x")), 6));

        // Adjacent deletion + insertion + replacement
        List<TextEdit> edits = List.of(
                TextEdit.delete(2, 4),      // [2, 4) delta=-2
                TextEdit.insert(4, "XXX"),  // [4, 4) delta=+3
                TextEdit.replace(6, 7, "YY") // [6, 7) delta=+1
        );
        TextEdit.validate(edits, 8);

        MemoTable table = new MemoTable(8, 0);
        for (int pos = 0; pos <= 8; pos++) {
            for (int exam = 0; exam <= 4; exam++) {
                table.put(new MemoEntry(exam, pos, "v_" + pos + "_" + exam, Math.min(exam, 1), exam, true, 0));
            }
        }
        MemoTable.ShiftResult shifted = table.shiftForEdits(edits, 10);
        // Verify exact match against TextEdit.survives + TextEdit.shiftPosition for every (pos, exam)
        int expectedShifted = 0;
        for (int pos = 0; pos <= 8; pos++) {
            for (int exam = 0; exam <= 4; exam++) {
                boolean shouldSurvive = TextEdit.survives(pos, exam, edits);
                if (shouldSurvive) {
                    expectedShifted++;
                    int newPos = TextEdit.shiftPosition(pos, edits);
                    MemoEntry found = shifted.table().get(newPos, exam);
                    assertNotNull(found, "Expected surviving entry at oldPos=" + pos + " exam=" + exam + " -> newPos=" + newPos);
                    assertEquals("v_" + pos + "_" + exam, found.value());
                }
            }
        }
        assertEquals(expectedShifted, shifted.shiftedEntries());
        assertEquals(table.size() - expectedShifted, shifted.invalidatedEntries());

        // Mismatched newInputLength rejected
        assertThrows(IllegalArgumentException.class, () -> table.shiftForEdits(edits, 99));
    }

    // =========================================================================
    // 4. Randomized Fuzz Parity Test (1,500+ Incremental Parses!)
    // =========================================================================

    sealed interface SnbtVal permits SnbtCompound, SnbtList, SnbtString, SnbtBool, SnbtTypedNum, SnbtInt, SnbtIdent {}
    record SnbtCompound(Map<String, SnbtVal> entries) implements SnbtVal {}
    record SnbtList(List<SnbtVal> items) implements SnbtVal {}
    record SnbtString(String value) implements SnbtVal {}
    record SnbtBool(boolean value) implements SnbtVal {}
    record SnbtTypedNum(int value, char suffix) implements SnbtVal {}
    record SnbtInt(int value) implements SnbtVal {}
    record SnbtIdent(String name) implements SnbtVal {}
    record SnbtEntry(String key, SnbtVal value) {}

    private static Grammar<TrackingStringReader, SnbtVal> buildSnbtLikeGrammar() {
        Dictionary<TrackingStringReader> d = new Dictionary<>();

        Atom<SnbtVal> doc = Atom.of("doc");
        Atom<SnbtVal> value = Atom.of("value");
        Atom<SnbtVal> compound = Atom.of("compound");
        Atom<SnbtEntry> entry = Atom.of("entry");
        Atom<List<SnbtEntry>> entries = Atom.of("entries");
        Atom<String> key = Atom.of("key");
        Atom<SnbtVal> list = Atom.of("list");
        Atom<List<SnbtVal>> items = Atom.of("items");
        Atom<String> qstr = Atom.of("qstr");
        Atom<SnbtVal> boolLit = Atom.of("boolLit");
        Atom<SnbtVal> typedNum = Atom.of("typedNum");
        Atom<Integer> intRule = Atom.of("intRule");
        Atom<String> ident = Atom.of("ident");
        Atom<SnbtVal> nonNullIdent = Atom.of("nonNullIdent");
        Atom<Character> suffix = Atom.of("suffix");

        NamedRule<TrackingStringReader, String> qstrRule = d.put(qstr, StringTerms.quotedString());
        NamedRule<TrackingStringReader, Integer> intNamed = d.put(intRule, StringTerms.integer());
        NamedRule<TrackingStringReader, String> identRule = d.put(ident, StringTerms.identifier());

        d.put(boolLit,
                Term.alternative(
                        Term.sequence(StringTerms.word("true"), Term.marker(boolLit, new SnbtBool(true))),
                        Term.sequence(StringTerms.word("false"), Term.marker(boolLit, new SnbtBool(false)))
                ),
                scope -> scope.getOrThrow(boolLit));

        d.put(typedNum,
                Term.sequence(
                        Term.named(intNamed),
                        Term.alternative(
                                Term.sequence(StringTerms.character('b'), Term.marker(suffix, 'b')),
                                Term.sequence(StringTerms.character('s'), Term.marker(suffix, 's')),
                                Term.sequence(StringTerms.character('L'), Term.marker(suffix, 'L')),
                                Term.sequence(StringTerms.character('f'), Term.marker(suffix, 'f')),
                                Term.sequence(StringTerms.character('d'), Term.marker(suffix, 'd'))
                        ),
                        // Ensure suffix isn't followed by another word char (lookahead boundary!)
                        Term.negativeLookahead(StringTerms.charRange('a', 'z'))
                ),
                scope -> new SnbtTypedNum(scope.getOrThrow(intRule), scope.getOrThrow(suffix)));

        // Non-"null" identifier using negative lookahead
        d.put(nonNullIdent,
                Term.sequence(
                        Term.negativeLookahead(StringTerms.word("null")),
                        Term.named(identRule)
                ),
                scope -> new SnbtIdent(scope.getOrThrow(ident)));

        NamedRule<TrackingStringReader, String> keyRule = d.put(key,
                Term.alternative(
                        Term.named(qstrRule, key),
                        Term.named(identRule, key)
                ),
                scope -> scope.getOrThrow(key));

        NamedRule<TrackingStringReader, SnbtEntry> entryRule = d.put(entry,
                Term.sequence(
                        StringTerms.whitespace(),
                        Term.named(keyRule),
                        StringTerms.whitespace(),
                        StringTerms.character(':'),
                        StringTerms.whitespace(),
                        d.named(value),
                        StringTerms.whitespace()
                ),
                scope -> new SnbtEntry(scope.getOrThrow(key), scope.getOrThrow(value)));

        Term<TrackingStringReader> commaSep = Term.sequence(
                StringTerms.whitespace(),
                StringTerms.character(','),
                StringTerms.whitespace()
        );

        d.put(compound,
                Term.sequence(
                        StringTerms.character('{'),
                        StringTerms.whitespace(),
                        Term.repeatedWithSeparator(entryRule, entries, commaSep, 0, true),
                        StringTerms.whitespace(),
                        StringTerms.character('}')
                ),
                scope -> {
                    Map<String, SnbtVal> map = new LinkedHashMap<>();
                    for (SnbtEntry e : scope.getOrThrow(entries)) {
                        map.put(e.key(), e.value());
                    }
                    return new SnbtCompound(map);
                });

        NamedRule<TrackingStringReader, SnbtVal> valueFwd = d.forward(value);
        d.put(list,
                Term.sequence(
                        StringTerms.character('['),
                        StringTerms.whitespace(),
                        Term.repeatedWithSeparator(valueFwd, items, commaSep, 0, false),
                        StringTerms.whitespace(),
                        StringTerms.character(']')
                ),
                scope -> new SnbtList(scope.getOrThrow(items)));

        // Ordered choice with overlapping prefixes:
        // typedNum before intRule, boolLit before nonNullIdent!
        d.put(value,
                Term.alternative(
                        d.namedWithAlias(compound, value),
                        d.namedWithAlias(list, value),
                        Term.sequence(Term.named(qstrRule), Term.empty()),
                        d.namedWithAlias(boolLit, value),
                        d.namedWithAlias(typedNum, value),
                        Term.named(intNamed),
                        d.namedWithAlias(nonNullIdent, value)
                ),
                scope -> {
                    SnbtVal v = scope.get(value);
                    if (v != null) {
                        return v;
                    }
                    String s = scope.get(qstr);
                    if (s != null) {
                        return new SnbtString(s);
                    }
                    return new SnbtInt(scope.getOrThrow(intRule));
                });

        NamedRule<TrackingStringReader, SnbtVal> docRule = d.put(doc,
                Term.sequence(StringTerms.whitespace(), d.named(value), StringTerms.whitespace(), StringTerms.eof()),
                scope -> scope.getOrThrow(value));

        return new Grammar<>(d, docRule);
    }

    @Test
    void randomizedFuzzParityOver1500IncrementalEdits() {
        Grammar<TrackingStringReader, SnbtVal> grammar = buildSnbtLikeGrammar();
        Random rng = new Random(0x5EED_CAFE_1234L);

        int sessions = 350;
        int stepsPerSession = 5; // 1,750 incremental parses total!
        long totalCrossEditReuseHits = 0;
        int totalSucceeded = 0;
        int totalFailed = 0;

        for (int s = 0; s < sessions; s++) {
            String current = generateRandomSnbt(rng, 0);
            IncrementalSession<TrackingStringReader, SnbtVal> session = new IncrementalSession<>(grammar);
            ParseResult<SnbtVal> initial = session.parseInitial(new TrackingStringReader(current));
            assertTrue(initial.succeeded(), "Generated SNBT should parse initially: " + current);

            for (int step = 0; step < stepsPerSession; step++) {
                int numEdits = 1 + rng.nextInt(5); // 1..5 simultaneous random edits
                EditBatch batch = generateRandomEdits(rng, current, numEdits);
                String next = batch.newText();
                List<TextEdit> edits = batch.edits();

                // Verify MemoTable.shiftForEdits agrees with TextEdit.survives / shiftPosition
                ParseResult<SnbtVal> inc = session.parseIncremental(new TrackingStringReader(next), edits);
                ParseResult<SnbtVal> fresh = new IncrementalSession<>(grammar).parseInitial(new TrackingStringReader(next));

                assertEquals(fresh.succeeded(), inc.succeeded(),
                        "Success mismatch at session=" + s + " step=" + step
                                + "\nold=" + current + "\nnew=" + next + "\nedits=" + edits);
                assertEquals(fresh.value(), inc.value(),
                        "Value mismatch at session=" + s + " step=" + step
                                + "\nold=" + current + "\nnew=" + next + "\nedits=" + edits);
                assertEquals(fresh.consumedLength(), inc.consumedLength(),
                        "ConsumedLength mismatch at session=" + s + " step=" + step
                                + "\nold=" + current + "\nnew=" + next + "\nedits=" + edits);

                totalCrossEditReuseHits += inc.stats().crossEditReuseHits();
                if (inc.succeeded()) {
                    totalSucceeded++;
                } else {
                    totalFailed++;
                }
                current = next;
            }
        }

        assertTrue(totalSucceeded > 100, "Expected plenty of valid incremental parses, got " + totalSucceeded);
        assertTrue(totalFailed > 100, "Expected plenty of syntax-broken incremental parses, got " + totalFailed);
        assertTrue(totalCrossEditReuseHits > 2000,
                "Expected substantial cross-edit memo reuse across 1,750 fuzz iterations, got " + totalCrossEditReuseHits);
    }

    private record EditBatch(String newText, List<TextEdit> edits) {}

    private static EditBatch generateRandomEdits(Random rng, String text, int count) {
        int len = text.length();
        // Pick sorted cut points to construct non-overlapping intervals [start, end)
        int[] points = new int[count * 2];
        for (int i = 0; i < points.length; i++) {
            points[i] = len == 0 ? 0 : rng.nextInt(len + 1);
        }
        java.util.Arrays.sort(points);

        String[] tokens = {
                "", " ", "0", "42", "-7", "1b", "9L", "true", "false", "null", "foo", "bar_1",
                "\"str\"", "'q'", "\\\"", "{", "}", "[", "]", ",", ":", "{k:1}", "[1,2]", "x"
        };

        List<TextEdit> edits = new ArrayList<>();
        List<String> replacements = new ArrayList<>();
        int lastEnd = 0;
        for (int i = 0; i < count; i++) {
            int start = Math.max(lastEnd, points[i * 2]);
            int end = Math.max(start, points[i * 2 + 1]);
            // Keep edits moderately localized (~0..8 chars) so surviving regions stay plentiful
            if (end - start > 8 && rng.nextInt(4) != 0) {
                end = start + rng.nextInt(9);
            }
            if (end > len) {
                end = len;
            }
            int mode = rng.nextInt(3);
            String repl;
            if (mode == 0) {
                // pure insertion
                end = start;
                repl = tokens[1 + rng.nextInt(tokens.length - 1)];
            } else if (mode == 1) {
                // pure deletion
                repl = "";
            } else {
                // replacement
                repl = tokens[rng.nextInt(tokens.length)];
            }
            edits.add(TextEdit.replace(start, end, repl));
            replacements.add(repl);
            lastEnd = end;
        }

        // Apply edits left-to-right to construct exact newText
        StringBuilder sb = new StringBuilder();
        int cursor = 0;
        for (int i = 0; i < edits.size(); i++) {
            TextEdit e = edits.get(i);
            sb.append(text, cursor, e.oldStart());
            sb.append(replacements.get(i));
            cursor = e.oldEnd();
        }
        sb.append(text, cursor, len);
        return new EditBatch(sb.toString(), edits);
    }

    private static String generateRandomSnbt(Random rng, int depth) {
        int kind = depth >= 2 ? 2 + rng.nextInt(5) : rng.nextInt(7);
        return switch (kind) {
            case 0 -> {
                int n = 1 + rng.nextInt(4);
                StringBuilder sb = new StringBuilder("{");
                for (int i = 0; i < n; i++) {
                    if (i > 0) sb.append(", ");
                    String k = rng.nextBoolean() ? "k" + i + "_" + rng.nextInt(10) : "\"key" + i + "\"";
                    sb.append(k).append(": ").append(generateRandomSnbt(rng, depth + 1));
                }
                if (rng.nextInt(4) == 0) sb.append(",");
                sb.append("}");
                yield sb.toString();
            }
            case 1 -> {
                int n = rng.nextInt(5);
                StringBuilder sb = new StringBuilder("[");
                for (int i = 0; i < n; i++) {
                    if (i > 0) sb.append(", ");
                    sb.append(generateRandomSnbt(rng, depth + 1));
                }
                sb.append("]");
                yield sb.toString();
            }
            case 2 -> rng.nextBoolean() ? "\"v" + rng.nextInt(100) + "\\n\"" : "'s" + rng.nextInt(100) + "'";
            case 3 -> rng.nextBoolean() ? "true" : "false";
            case 4 -> {
                char[] suffixes = {'b', 's', 'L', 'f', 'd'};
                yield (rng.nextInt(200) - 50) + String.valueOf(suffixes[rng.nextInt(suffixes.length)]);
            }
            case 5 -> Integer.toString(rng.nextInt(500) - 100);
            default -> "id_" + rng.nextInt(50);
        };
    }

    // =========================================================================
    // 5. Zero-Allocation MemoTable, Unmemoized Helpers & Term Introspection Tests
    // =========================================================================

    @Test
    void memoTableEpochResetPutRawOverwriteShiftIntoAndCapacityStabilityAcross1000Parses() {
        // 1. Direct MemoTable primitive API: insert, overwrite (no dupes), negative, impure, reset, grow
        MemoTable mt = new MemoTable(20, 0, 16);
        assertEquals(16, mt.capacity());
        assertEquals(-1, mt.findSlot(0, 1));
        assertEquals(-1, mt.findSlot(-1, 1));
        assertEquals(-1, mt.findSlot(21, 1));

        mt.putRaw(1, 0, "first", 3, 4, true, 0);
        assertEquals(1, mt.size());
        int slot1 = mt.findSlot(0, 1);
        assertTrue(slot1 >= 0);
        assertEquals("first", mt.slotValue(slot1));
        assertEquals(3, mt.slotConsumed(slot1));
        assertEquals(4, mt.slotExamined(slot1));
        assertTrue(mt.slotPure(slot1));
        assertEquals(0, mt.slotGeneration(slot1));
        assertEquals(0, mt.slotStartPos(slot1));
        assertEquals(1, mt.slotRuleId(slot1));
        assertTrue(mt.slotSucceeded(slot1));

        // Overwrite same (startPos, ruleId) in-place: size and entriesAt must NOT duplicate!
        mt.putRaw(1, 0, "updated", 5, 6, false, 2);
        assertEquals(1, mt.size());
        assertEquals(1, mt.entriesAt(0).size());
        int slot1Updated = mt.findSlot(0, 1);
        assertEquals(slot1, slot1Updated);
        assertEquals("updated", mt.slotValue(slot1Updated));
        assertEquals(5, mt.slotConsumed(slot1Updated));
        assertEquals(6, mt.slotExamined(slot1Updated));
        assertFalse(mt.slotPure(slot1Updated));
        assertEquals(2, mt.slotGeneration(slot1Updated));

        // Negative memo entry (value == null)
        mt.putRaw(2, 5, null, 0, 2, true, 1);
        assertEquals(2, mt.size());
        int negSlot = mt.findSlot(5, 2);
        assertTrue(negSlot >= 0);
        assertNull(mt.slotValue(negSlot));
        assertFalse(mt.slotSucceeded(negSlot));
        assertEquals(2, mt.slotExamined(negSlot));

        // Trigger multiple power-of-2 growths cleanly
        for (int r = 10; r < 150; r++) {
            mt.putRaw(r, r % 21, "v" + r, 1, 2, true, 0);
        }
        assertEquals(142, mt.size());
        int grownCap = mt.capacity();
        assertTrue(grownCap >= 512 && Integer.bitCount(grownCap) == 1);
        for (int r = 10; r < 150; r++) {
            int s = mt.findSlot(r % 21, r);
            assertTrue(s >= 0);
            assertEquals("v" + r, mt.slotValue(s));
        }

        // O(1) epoch reset keeps exact same capacity and clears all prior entries
        mt.reset(15, 7);
        assertEquals(0, mt.size());
        assertEquals(15, mt.inputLength());
        assertEquals(7, mt.generation());
        assertEquals(grownCap, mt.capacity());
        assertEquals(-1, mt.findSlot(0, 1));
        assertEquals(-1, mt.findSlot(5, 2));
        assertEquals(-1, mt.findSlot(10, 10));
        assertTrue(mt.entriesAt(0).isEmpty());

        // 2. shiftInto parity across 0, 1, 5 (linear), and 12 (binary search > 8) edits (List & array overloads)
        MemoTable src = new MemoTable(40, 3, 128);
        MemoTable dstList = new MemoTable(0, 0, 128);
        MemoTable dstArr = new MemoTable(0, 0, 128);
        for (int pos = 0; pos <= 40; pos++) {
            for (int exam = 0; exam <= 3; exam++) {
                src.putRaw(exam, pos, "v_" + pos + "_" + exam, Math.min(exam, 1), exam, true, 3);
            }
            src.putRaw(99, pos, "impure_" + pos, 1, 1, false, 3);
        }

        List<List<TextEdit>> editBatches = List.of(
                List.of(),
                List.of(TextEdit.replace(10, 14, "ABCDEF")),
                List.of(
                        TextEdit.delete(2, 4),
                        TextEdit.insert(4, "XX"),
                        TextEdit.replace(12, 15, "Y"),
                        TextEdit.insert(25, "ZZZZ"),
                        TextEdit.delete(35, 38)
                ),
                List.of(
                        TextEdit.replace(1, 2, "aa"),
                        TextEdit.delete(4, 5),
                        TextEdit.insert(7, "bbb"),
                        TextEdit.replace(9, 10, ""),
                        TextEdit.replace(12, 14, "c"),
                        TextEdit.insert(16, "dd"),
                        TextEdit.delete(19, 21),
                        TextEdit.replace(23, 24, "eee"),
                        TextEdit.insert(27, "f"),
                        TextEdit.delete(30, 32),
                        TextEdit.replace(34, 36, "gggg"),
                        TextEdit.insert(39, "h")
                )
        );
        for (List<TextEdit> edits : editBatches) {
            int delta = edits.stream().mapToInt(TextEdit::delta).sum();
            int newLen = 40 + delta;
            long packedList = src.shiftInto(edits, newLen, dstList);

            int[] starts = new int[edits.size()];
            int[] ends = new int[edits.size()];
            int[] deltas = new int[edits.size()];
            for (int i = 0; i < edits.size(); i++) {
                starts[i] = edits.get(i).oldStart();
                ends[i] = edits.get(i).oldEnd();
                deltas[i] = edits.get(i).delta();
            }
            long packedArr = src.shiftInto(starts, ends, deltas, edits.size(), newLen, dstArr);
            assertEquals(packedList, packedArr);

            int expectedShifted = 0;
            for (int pos = 0; pos <= 40; pos++) {
                for (int exam = 0; exam <= 3; exam++) {
                    if (TextEdit.survives(pos, exam, edits)) {
                        expectedShifted++;
                        int newPos = TextEdit.shiftPosition(pos, edits);
                        int sl = dstList.findSlot(newPos, exam);
                        int sa = dstArr.findSlot(newPos, exam);
                        assertTrue(sl >= 0 && sa >= 0);
                        assertEquals("v_" + pos + "_" + exam, dstList.slotValue(sl));
                        assertEquals("v_" + pos + "_" + exam, dstArr.slotValue(sa));
                    }
                }
                // Impure entry must NEVER survive
                assertEquals(-1, dstList.findSlot(TextEdit.shiftPosition(pos, edits), 99));
            }
            assertEquals(expectedShifted, (int) (packedList >>> 32));
            assertEquals(src.size() - expectedShifted, (int) packedList);
        }

        // 3. Ping-pong MemoTable + reusable IncrementalParseState across 1,000 incremental parses:
        //    ZERO MemoTable reallocation and CONSTANT capacity() in steady state!
        Grammar<TrackingStringReader, SnbtVal> grammar = buildSnbtLikeGrammar();
        MemoTable tableA = new MemoTable(0, 0, 256);
        MemoTable tableB = new MemoTable(0, 0, 256);
        IncrementalParseState<TrackingStringReader> reusable = IncrementalParseState.createReusable();

        String prefix = "{a: 1, b: [10, 20, 30], c: {x: true, y: \"hello\"}, hp: ";
        String suffix = ", tail: {m: 1b, n: [1, 2, 3, 4], flag: false}}";
        String prevVal = "100";
        String current = prefix + prevVal + suffix;

        // Cold initial parse into tableA
        tableA.reset(current.length(), 0);
        reusable.reset(new TrackingStringReader(current), tableA, 0, 0, false);
        SnbtVal initVal = grammar.parse(reusable);
        assertNotNull(initVal);

        // Warm up 2 ping-pong steps so both tables settle to steady-state capacity
        MemoTable active = tableA;
        MemoTable scratch = tableB;
        for (int w = 0; w < 2; w++) {
            String nextVal = Integer.toString(200 + w);
            String nextText = prefix + nextVal + suffix;
            List<TextEdit> edits = List.of(TextEdit.replace(prefix.length(), prefix.length() + prevVal.length(), nextVal));
            long packed = active.shiftInto(edits, nextText.length(), scratch);
            reusable.reset(new TrackingStringReader(nextText), scratch, (int) (packed >>> 32), (int) packed, false);
            assertNotNull(grammar.parse(reusable));
            MemoTable tmp = active;
            active = scratch;
            scratch = tmp;
            prevVal = nextVal;
        }

        int fixedCapA = tableA.capacity();
        int fixedCapB = tableB.capacity();
        long totalReuseHits = 0;

        for (int iter = 0; iter < 1_000; iter++) {
            String nextVal = (iter % 17 == 0) ? "broken{" : Integer.toString((iter * 37) % 10000 - 500);
            String nextText = prefix + nextVal + suffix;
            List<TextEdit> edits = List.of(TextEdit.replace(prefix.length(), prefix.length() + prevVal.length(), nextVal));

            long packed = active.shiftInto(edits, nextText.length(), scratch);
            reusable.reset(new TrackingStringReader(nextText), scratch, (int) (packed >>> 32), (int) packed, false);
            SnbtVal incVal = grammar.parse(reusable);

            // Compare 100% parity against fresh from-scratch parse
            SnbtVal freshVal = grammar.parse(new IncrementalParseState<>(new TrackingStringReader(nextText), false));
            assertEquals(freshVal, incVal, "Parity mismatch at iter=" + iter + " nextVal=" + nextVal);
            totalReuseHits += reusable.stats().crossEditReuseHits();

            // Capacity must NEVER grow/reallocate across all 1,000 steady-state parses!
            assertEquals(fixedCapA, tableA.capacity(), "tableA reallocated at iter=" + iter);
            assertEquals(fixedCapB, tableB.capacity(), "tableB reallocated at iter=" + iter);

            MemoTable tmp = active;
            active = scratch;
            scratch = tmp;
            prevVal = nextVal;
        }
        assertTrue(totalReuseHits > 5_000, "Expected heavy cross-edit reuse across 1,000 parses, got " + totalReuseHits);

        // 4. IncrementalSession ping-pong reuse check
        IncrementalSession<TrackingStringReader, SnbtVal> session = new IncrementalSession<>(grammar);
        ParseResult<SnbtVal> s0 = session.parseInitial(new TrackingStringReader(prefix + "1" + suffix));
        ParseResult<SnbtVal> s1 = session.parseIncremental(
                new TrackingStringReader(prefix + "22" + suffix),
                List.of(TextEdit.replace(prefix.length(), prefix.length() + 1, "22"))
        );
        ParseResult<SnbtVal> s2 = session.parseIncremental(
                new TrackingStringReader(prefix + "333" + suffix),
                List.of(TextEdit.replace(prefix.length(), prefix.length() + 2, "333"))
        );
        assertSame(s0.memoTable(), s2.memoTable(), "IncrementalSession should ping-pong reuse its MemoTables");
        assertNotSame(s0.memoTable(), s1.memoTable());
        assertEquals(
                grammar.parse(new IncrementalParseState<>(new TrackingStringReader(prefix + "333" + suffix))),
                s2.value()
        );
    }

    @Test
    void unmemoizedParseStateLeafRuleAndNegativeGuardEnforcement() {
        Dictionary<TrackingStringReader> dict = new Dictionary<>();
        Atom<String> ident = Atom.of("ident");
        Atom<String> listKw = Atom.of("listKw");
        Atom<String> innerLookahead = Atom.of("innerLookahead");
        Atom<String> outerWrapper = Atom.of("outerWrapper");
        Atom<String> impureIdent = Atom.of("impureIdent");

        NamedRule<TrackingStringReader, String> identRule = dict.put(ident, StringTerms.identifier());
        NamedRule<TrackingStringReader, String> listKwRule = dict.put(listKw, StringTerms.word("list"), s -> "list");
        // Matches "foo" ONLY if not followed by "bar" (examines up to index + 6 on "foobaz"!)
        NamedRule<TrackingStringReader, String> innerRule = dict.put(
                innerLookahead,
                Term.sequence(
                        StringTerms.literal("foo"),
                        Term.negativeLookahead(StringTerms.literal("bar"))
                ),
                s -> "foo"
        );
        NamedRule<TrackingStringReader, String> outerRule = dict.put(
                outerWrapper,
                dict.named(innerLookahead),
                s -> s.getOrThrow(innerLookahead)
        );
        NamedRule<TrackingStringReader, String> impureRule = dict.put(impureIdent, state -> {
            state.input().getString(); // taints current rule!
            return StringTerms.<TrackingStringReader>identifier().parse(state);
        });

        IncrementalParseState<TrackingStringReader> state = IncrementalParseState.createReusable();

        // 1. Exact boundary + maxExamined enforcement on identRule over "abc xyz"
        TrackingStringReader r1 = new TrackingStringReader("abc xyz");
        state.resetUnmemoized(r1);
        assertNull(state.memoTable());
        // "abc" consumes [0, 3) and peeks ' ' at index 3 -> examinedEnd == 4.
        assertEquals("abc", state.invokeLeafRuleUnmemoized(identRule, 0, 3, 4));
        assertEquals(3, r1.cursor());
        // Tight maxAllowedExaminedExclusive == 3 MUST reject (because index 3 was examined)!
        assertNull(state.invokeLeafRuleUnmemoized(identRule, 0, 3, 3));
        assertEquals(0, r1.cursor());
        // Mismatched expectedEnd (2 or 4 instead of 3) MUST reject!
        assertNull(state.invokeLeafRuleUnmemoized(identRule, 0, 2, 10));
        assertNull(state.invokeLeafRuleUnmemoized(identRule, 0, 4, 10));
        // Out-of-bounds startPos/expectedEnd MUST reject cleanly
        assertNull(state.invokeLeafRuleUnmemoized(identRule, -1, 3, 10));
        assertNull(state.invokeLeafRuleUnmemoized(identRule, 0, 99, 100));

        // 2. Nested sub-rule maxExamined propagation in unmemoized mode!
        // On "foobaz", outerRule -> innerRule consumes [0, 3) but negative lookahead examined 'b','a','z' -> examinedEnd == 6!
        TrackingStringReader r2 = new TrackingStringReader("foobaz");
        state.resetUnmemoized(r2);
        assertNull(state.invokeLeafRuleUnmemoized(outerRule, 0, 3, 5),
                "Must reject when nested sub-rule examined index 5 (examinedEnd=6 > 5)");
        assertEquals("foo", state.invokeLeafRuleUnmemoized(outerRule, 0, 3, 6));
        assertEquals(3, r2.cursor());

        // 3. Tainted/impure rule MUST be rejected even if cursor and maxExamined otherwise match!
        TrackingStringReader r3 = new TrackingStringReader("hello world");
        state.resetUnmemoized(r3);
        assertNull(state.invokeLeafRuleUnmemoized(impureRule, 0, 5, 100),
                "Tainted rule calling getString() must be rejected by invokeLeafRuleUnmemoized");
        assertEquals(0, r3.cursor());

        // 4. verifyRuleFailsAt restores cursor and distinguishes failure vs match
        TrackingStringReader r4 = new TrackingStringReader("demo list other");
        state.resetUnmemoized(r4);
        r4.setCursor(11);
        assertFalse(state.verifyRuleFailsAt(listKwRule, 5), "'list' matches at index 5 -> must return false");
        assertEquals(11, r4.cursor(), "verifyRuleFailsAt must preserve cursor on match");
        assertTrue(state.verifyRuleFailsAt(listKwRule, 10), "'other' does not match 'list' -> must return true");
        assertEquals(11, r4.cursor(), "verifyRuleFailsAt must preserve cursor on failure");

        // 5. Neither helper pollutes a MemoTable if called on a memo-bound state
        MemoTable guardMemo = new MemoTable(r4.rawLength(), 0);
        state.reset(r4, guardMemo, 0, 0, false);
        assertTrue(state.verifyRuleFailsAt(listKwRule, 10));
        assertEquals("other", state.invokeLeafRuleUnmemoized(identRule, 10, 15, 16));
        assertEquals(0, guardMemo.size(), "Unmemoized helpers must never write to MemoTable");
    }

    @Test
    void termAndStringTermsExposeInspectableAstNodes() {
        Dictionary<TrackingStringReader> dict = new Dictionary<>();
        NamedRule<TrackingStringReader, String> idRule = dict.put(Atom.of("id"), StringTerms.identifier());

        Term<TrackingStringReader> seq = Term.sequence(
                Term.empty(),
                Term.cut(),
                Term.ignore(idRule),
                StringTerms.literal("abc"),
                StringTerms.word("kw"),
                StringTerms.character(':'),
                StringTerms.charRange('a', 'z'),
                StringTerms.whitespace(),
                StringTerms.requiredWhitespace(),
                StringTerms.eof()
        );
        Term.Sequence<TrackingStringReader> sequence = assertInstanceOf(Term.Sequence.class, seq);
        assertEquals(10, sequence.elements().size());
        assertInstanceOf(Term.Empty.class, sequence.elements().get(0));
        assertInstanceOf(Term.Cut.class, sequence.elements().get(1));
        assertSame(idRule, assertInstanceOf(Term.Ignore.class, sequence.elements().get(2)).rule());
        assertEquals("abc", assertInstanceOf(StringTerms.LiteralTerm.class, sequence.elements().get(3)).literal());
        StringTerms.WordTerm<?> word = assertInstanceOf(StringTerms.WordTerm.class, sequence.elements().get(4));
        assertEquals("kw", word.word());
        assertTrue(word.usesDefaultWordChars());
        assertEquals(':', assertInstanceOf(StringTerms.CharacterTerm.class, sequence.elements().get(5)).expected());
        StringTerms.CharRangeTerm<?> range = assertInstanceOf(StringTerms.CharRangeTerm.class, sequence.elements().get(6));
        assertEquals('a', range.minInclusive());
        assertEquals('z', range.maxInclusive());
        assertEquals(0, assertInstanceOf(StringTerms.WhitespaceTerm.class, sequence.elements().get(7)).minLength());
        assertEquals(1, assertInstanceOf(StringTerms.WhitespaceTerm.class, sequence.elements().get(8)).minLength());
        assertInstanceOf(StringTerms.EofTerm.class, sequence.elements().get(9));

        Term.Alternative<TrackingStringReader> alt = assertInstanceOf(
                Term.Alternative.class,
                Term.alternative(StringTerms.literal("x"), StringTerms.literal("y"))
        );
        assertEquals(2, alt.elements().size());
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
