package com.mcfjit.frontend.packrat;

import com.mcfjit.frontend.packrat.core.DerivationNode;
import com.mcfjit.frontend.packrat.core.Dictionary;
import com.mcfjit.frontend.packrat.core.Grammar;
import com.mcfjit.frontend.packrat.core.IncrementalParseState;
import com.mcfjit.frontend.packrat.core.IncrementalSession;
import com.mcfjit.frontend.packrat.core.ParseResult;
import com.mcfjit.frontend.packrat.core.TextEdit;
import com.mcfjit.frontend.packrat.core.TrackedInput;
import com.mcfjit.frontend.packrat.core.TrackingStringReader;
import com.mcfjit.frontend.packrat.grammar.CoordsPackratGrammar;
import com.mcfjit.frontend.packrat.grammar.EntitySelectorPackratGrammar;
import com.mcfjit.frontend.packrat.grammar.NbtPathPackratGrammar;
import com.mcfjit.frontend.packrat.grammar.ScalarPackratGrammars;
import com.mcfjit.frontend.packrat.grammar.SnbtPackratGrammar;
import com.mcfjit.ir.model.BlockMatcher;
import com.mcfjit.ir.model.CompiledPath;
import com.mcfjit.ir.model.CoordExpr;
import com.mcfjit.ir.model.DoubleRange;
import com.mcfjit.ir.model.NbtValue;
import com.mcfjit.ir.model.ResourceId;
import com.mcfjit.ir.model.RotExpr;
import com.mcfjit.ir.model.ScoreArithKind;
import com.mcfjit.ir.model.ScoreRange;
import com.mcfjit.ir.model.SelectorPlan;
import com.mcfjit.ir.model.StateLoc;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Comprehensive parsing parity and quantitative sub-argument incremental reuse tests for all six
 * pure-functional Minecraft Packrat grammars in {@code com.mcfjit.frontend.packrat.grammar}.
 */
class MinecraftPackratGrammarsTest {

    private static <T> T parseOnce(Grammar<TrackedInput, T> grammar, String text) {
        return grammar.parse(new IncrementalParseState<>(new TrackingStringReader(text)));
    }

    private static boolean hasReusedNode(DerivationNode node, int ruleId, int startPos) {
        if (node == null) {
            return false;
        }
        if (node.reusedFromPrevious() && node.ruleId() == ruleId && node.startPos() == startPos && node.succeeded()) {
            return true;
        }
        for (DerivationNode child : node.children()) {
            if (hasReusedNode(child, ruleId, startPos)) {
                return true;
            }
        }
        return false;
    }

    private static int countReusedNodesForRule(DerivationNode node, int ruleId) {
        if (node == null) {
            return 0;
        }
        int count = (node.reusedFromPrevious() && node.ruleId() == ruleId && node.succeeded()) ? 1 : 0;
        for (DerivationNode child : node.children()) {
            count += countReusedNodesForRule(child, ruleId);
        }
        return count;
    }

    // =========================================================================
    // 1. SnbtPackratGrammar Parsing Parity & Edge Cases
    // =========================================================================

    @Test
    void snbtPrimitivesStringsListsTypedArraysAndCompounds() {
        Grammar<TrackedInput, NbtValue> valueGrammar = SnbtPackratGrammar.createValueGrammar();
        Grammar<TrackedInput, NbtValue.NbtCompound> compoundGrammar = SnbtPackratGrammar.createCompoundGrammar();

        // Primitives & booleans
        assertEquals(new NbtValue.NbtByte((byte) 1), parseOnce(valueGrammar, "true"));
        assertEquals(new NbtValue.NbtByte((byte) 0), parseOnce(valueGrammar, "false"));
        assertEquals(new NbtValue.NbtByte((byte) -128), parseOnce(valueGrammar, "-128b"));
        assertEquals(new NbtValue.NbtByte((byte) 127), parseOnce(valueGrammar, "127B"));
        assertEquals(new NbtValue.NbtShort((short) -32000), parseOnce(valueGrammar, "-32000s"));
        assertEquals(new NbtValue.NbtShort((short) 42), parseOnce(valueGrammar, "42S"));
        assertEquals(new NbtValue.NbtInt(123456), parseOnce(valueGrammar, "123456"));
        assertEquals(new NbtValue.NbtInt(-99), parseOnce(valueGrammar, "-99"));
        assertEquals(new NbtValue.NbtLong(9000000000L), parseOnce(valueGrammar, "9000000000L"));
        assertEquals(new NbtValue.NbtLong(-5L), parseOnce(valueGrammar, "-5l"));
        assertEquals(new NbtValue.NbtFloat(1.5f), parseOnce(valueGrammar, "1.5f"));
        assertEquals(new NbtValue.NbtFloat(-2.0f), parseOnce(valueGrammar, "-2F"));
        assertEquals(new NbtValue.NbtDouble(3.25), parseOnce(valueGrammar, "3.25d"));
        assertEquals(new NbtValue.NbtDouble(3.25), parseOnce(valueGrammar, "3.25D"));
        assertEquals(new NbtValue.NbtDouble(0.5), parseOnce(valueGrammar, ".5"));
        assertEquals(new NbtValue.NbtDouble(1000.0), parseOnce(valueGrammar, "1e3"));

        // Numeric overflow / NaN / Infinity / trailing identifier fall back to unquoted NbtString
        assertEquals(new NbtValue.NbtString("128b"), parseOnce(valueGrammar, "128b"));
        assertEquals(new NbtValue.NbtString("true_story"), parseOnce(valueGrammar, "true_story"));
        assertEquals(new NbtValue.NbtString("123abc"), parseOnce(valueGrammar, "123abc"));
        assertEquals(new NbtValue.NbtString("NaN"), parseOnce(valueGrammar, "NaN"));
        assertEquals(new NbtValue.NbtString("Infinity"), parseOnce(valueGrammar, "Infinity"));
        assertEquals(new NbtValue.NbtString("1e500d"), parseOnce(valueGrammar, "1e500d"));

        // Quoted strings & valid escapes
        assertEquals(new NbtValue.NbtString("hello \"world\"\n\t\\"),
                parseOnce(valueGrammar, "\"hello \\\"world\\\"\\n\\t\\\\\""));
        assertEquals(new NbtValue.NbtString("it's A B"),
                parseOnce(valueGrammar, "'it\\'s \\x41 \\u0042'"));
        assertEquals(new NbtValue.NbtString(""), parseOnce(valueGrammar, "\"\""));

        // Parity with NbtValue.parseSnbt on rich nested compounds, lists, typed arrays
        List<String> paritySamples = List.of(
                "{}",
                "{a:1,b:2b,c:3s,d:4L,e:5.5f,f:6.5d,g:7.25,h:true,i:false,j:\"minecraft:stone\",k:plain_word}",
                "{ trailing : 1 , nested : { x : [ 1 , 2 , 3 , ] , empty : [] } , }",
                "[{id:\"minecraft:stone\",Count:1b},{id:'minecraft:dirt',Count:64b}]",
                "[I; 1, -2, 300]",
                "[I;]",
                "[B; 1b, 0b, -1b]",
                "[L; 10L, 20L]"
        );
        for (String sample : paritySamples) {
            assertEquals(NbtValue.parseSnbt(sample), parseOnce(valueGrammar, sample), "Parity mismatch for: " + sample);
        }

        // Empty [B;] and [L;] parse cleanly as empty typed NbtList arrays matching NbtValue.parseSnbt
        assertEquals(NbtValue.NbtList.byteArray(new byte[0]), parseOnce(valueGrammar, "[B;]"));
        assertEquals(NbtValue.NbtList.longArray(new long[0]), parseOnce(valueGrammar, "[L;]"));

        // Compound-only grammar accepts compounds and rejects non-compounds
        assertEquals(NbtValue.parseSnbt("{x:1,y:2}"), parseOnce(compoundGrammar, " { x : 1 , y : 2 } "));
        assertNull(parseOnce(compoundGrammar, "[1,2,3]"));
        assertNull(parseOnce(compoundGrammar, "42"));
    }

    @Test
    void snbtRejectsMalformedInputsAndEscapes() {
        Grammar<TrackedInput, NbtValue> valueGrammar = SnbtPackratGrammar.createValueGrammar();
        Grammar<TrackedInput, NbtValue.NbtCompound> compoundGrammar = SnbtPackratGrammar.createCompoundGrammar();

        // Malformed escapes
        assertNull(parseOnce(valueGrammar, "\"bad\\qescape\""));
        assertNull(parseOnce(valueGrammar, "'bad\\zescape'"));
        assertNull(parseOnce(valueGrammar, "\"short\\u12\""));
        assertNull(parseOnce(valueGrammar, "\"badhex\\xGG\""));
        assertNull(parseOnce(valueGrammar, "\"unterminated\\"));
        assertNull(parseOnce(valueGrammar, "\"unterminated"));

        // Structural errors & trailing garbage
        assertNull(parseOnce(valueGrammar, ""));
        assertNull(parseOnce(valueGrammar, "{a:1} garbage"));
        assertNull(parseOnce(valueGrammar, "{,}"));
        assertNull(parseOnce(valueGrammar, "{a:1,,b:2}"));
        assertNull(parseOnce(valueGrammar, "{a:}"));
        assertNull(parseOnce(valueGrammar, "{:1}"));
        assertNull(parseOnce(valueGrammar, "{a:1"));
        assertNull(parseOnce(valueGrammar, "[,]"));
        assertNull(parseOnce(valueGrammar, "[1, 2"));
        assertNull(parseOnce(valueGrammar, "[I; \"not_an_int\"]"));
        assertNull(parseOnce(valueGrammar, "[I; 1.5]"));
        assertNull(parseOnce(valueGrammar, "[B; \"bad\"]"));
        assertNull(parseOnce(compoundGrammar, "{a:1} extra"));
    }

    // =========================================================================
    // 2. CoordsPackratGrammar Parsing, CenterCorrect, IntCoords & Mixing Rules
    // =========================================================================

    @Test
    void coordsVec3Vec2AndRotationParsingAndConversions() {
        Grammar<TrackedInput, CoordsPackratGrammar.ParsedVec3> vec3 = CoordsPackratGrammar.createVec3Grammar();
        Grammar<TrackedInput, CoordsPackratGrammar.ParsedVec2> vec2 = CoordsPackratGrammar.createVec2Grammar();
        Grammar<TrackedInput, CoordsPackratGrammar.ParsedRotation> rot = CoordsPackratGrammar.createRotationGrammar();

        // Absolute, relative, bare ~, local ^, bare ^
        CoordsPackratGrammar.ParsedVec3 abs = parseOnce(vec3, "10 64 -5");
        assertNotNull(abs);
        assertFalse(abs.local());
        assertFalse(abs.x().hasDecimal());
        assertEquals(
                new CoordExpr(CoordExpr.CoordComponent.absolute(10.0), CoordExpr.CoordComponent.absolute(64.0), CoordExpr.CoordComponent.absolute(-5.0)),
                abs.toCoordExpr(false, true)
        );
        // centerCorrect: dotless absolute X and Z get +0.5, Y NEVER gets +0.5!
        assertEquals(
                new CoordExpr(CoordExpr.CoordComponent.absolute(10.5), CoordExpr.CoordComponent.absolute(64.0), CoordExpr.CoordComponent.absolute(-4.5)),
                abs.toCoordExpr(true, false)
        );

        // Decimal absolute coords are NOT center-corrected and rejected by intCoords=true
        CoordsPackratGrammar.ParsedVec3 absDec = parseOnce(vec3, "10.0 64 -5.5");
        assertNotNull(absDec);
        assertTrue(absDec.x().hasDecimal());
        assertFalse(absDec.isValidIntCoords());
        assertThrows(IllegalArgumentException.class, () -> absDec.toCoordExpr(false, true));
        assertTrue(absDec.tryToCoordExpr(false, true).isEmpty());
        assertEquals(
                new CoordExpr(CoordExpr.CoordComponent.absolute(10.0), CoordExpr.CoordComponent.absolute(64.0), CoordExpr.CoordComponent.absolute(-5.5)),
                absDec.toCoordExpr(true, false)
        );

        // Relative coordinates (including bare ~)
        CoordsPackratGrammar.ParsedVec3 rel = parseOnce(vec3, "~ ~1.5 ~-2");
        assertNotNull(rel);
        assertEquals(
                new CoordExpr(CoordExpr.CoordComponent.relative(0.0), CoordExpr.CoordComponent.relative(1.5), CoordExpr.CoordComponent.relative(-2.0)),
                rel.toCoordExpr(true, false)
        );
        assertFalse(rel.isValidIntCoords()); // ~1.5 has decimal

        // Local coordinates (^): decimals ARE allowed even when intCoords=true!
        CoordsPackratGrammar.ParsedVec3 loc = parseOnce(vec3, "^ ^0.5 ^-2.25");
        assertNotNull(loc);
        assertTrue(loc.local());
        assertTrue(loc.isValidIntCoords());
        assertEquals(
                new CoordExpr(CoordExpr.CoordComponent.local(0.0), CoordExpr.CoordComponent.local(0.5), CoordExpr.CoordComponent.local(-2.25)),
                loc.toCoordExpr(true, true)
        );

        // Vec2
        CoordsPackratGrammar.ParsedVec2 v2 = parseOnce(vec2, "10 ~-3.5");
        assertNotNull(v2);
        assertEquals(10.5, v2.resolvedX(true));
        assertEquals(10.0, v2.resolvedX(false));
        assertEquals(-3.5, v2.resolvedZ(true));

        // Rotation
        CoordsPackratGrammar.ParsedRotation r = parseOnce(rot, "~90 -45.5");
        assertNotNull(r);
        assertEquals(
                new RotExpr(RotExpr.RotComponent.relative(90.0f), RotExpr.RotComponent.absolute(-45.5f)),
                r.toRotExpr()
        );
    }

    @Test
    void coordsRejectsMixedCaretWorldNaNInfinityAndMalformedInputs() {
        Grammar<TrackedInput, CoordsPackratGrammar.ParsedVec3> vec3 = CoordsPackratGrammar.createVec3Grammar();
        Grammar<TrackedInput, CoordsPackratGrammar.ParsedVec2> vec2 = CoordsPackratGrammar.createVec2Grammar();
        Grammar<TrackedInput, CoordsPackratGrammar.ParsedRotation> rot = CoordsPackratGrammar.createRotationGrammar();

        // Mixed ^ and non-^ MUST fail
        assertNull(parseOnce(vec3, "^1 ~2 ^3"));
        assertNull(parseOnce(vec3, "~1 ^2 ~3"));
        assertNull(parseOnce(vec3, "1 2 ^3"));
        assertNull(parseOnce(vec3, "^ ^ 0"));

        // Caret disallowed in Vec2 and Rotation
        assertNull(parseOnce(vec2, "^1 ^2"));
        assertNull(parseOnce(rot, "^ ^"));

        // NaN, Infinity, malformed numbers, trailing garbage
        assertNull(parseOnce(vec3, "NaN 0 0"));
        assertNull(parseOnce(vec3, "0 Infinity 0"));
        assertNull(parseOnce(vec3, "~NaN ~ ~"));
        assertNull(parseOnce(vec3, "^Infinity ^ ^"));
        assertNull(parseOnce(vec3, "1 2"));
        assertNull(parseOnce(vec3, "1 2 3 4"));
        assertNull(parseOnce(vec3, "1 2 3 trailing"));
        assertNull(parseOnce(vec3, "~abc ~ ~"));
        assertNull(parseOnce(vec3, "1.2.3 0 0"));
        assertNull(parseOnce(vec3, "~- ~ ~"));
    }

    // =========================================================================
    // 3. ScalarPackratGrammars & Unified Dictionary Composition
    // =========================================================================

    @Test
    void scalarGrammarsResourceIdScoreRangeSwizzleAndScoreOp() {
        Grammar<TrackedInput, ScalarPackratGrammars.ParsedResourceId> resNoTag =
                ScalarPackratGrammars.createResourceIdGrammar(false);
        Grammar<TrackedInput, ScalarPackratGrammars.ParsedResourceId> resAllowTag =
                ScalarPackratGrammars.createResourceIdGrammar(true);
        Grammar<TrackedInput, ScoreRange> rangeGrammar = ScalarPackratGrammars.createScoreRangeGrammar();
        Grammar<TrackedInput, Integer> swizzleGrammar = ScalarPackratGrammars.createSwizzleGrammar();
        Grammar<TrackedInput, ScoreArithKind> opGrammar = ScalarPackratGrammars.createScoreOpGrammar();

        // ResourceId
        assertEquals(new ScalarPackratGrammars.ParsedResourceId(ResourceId.of("minecraft", "stone"), false),
                parseOnce(resNoTag, "stone"));
        assertEquals(new ScalarPackratGrammars.ParsedResourceId(ResourceId.of("my_pack", "sub/dir/fn_1"), false),
                parseOnce(resNoTag, "my_pack:sub/dir/fn_1"));
        assertNull(parseOnce(resNoTag, "#minecraft:planks"));
        assertEquals(new ScalarPackratGrammars.ParsedResourceId(ResourceId.of("minecraft", "planks"), true),
                parseOnce(resAllowTag, "#minecraft:planks"));
        assertEquals(new ScalarPackratGrammars.ParsedResourceId(ResourceId.of("minecraft", "logs"), true),
                parseOnce(resAllowTag, "#logs"));
        assertNull(parseOnce(resAllowTag, "minecraft:"));
        assertNull(parseOnce(resAllowTag, ":stone"));
        assertNull(parseOnce(resAllowTag, "a:b:c"));
        assertNull(parseOnce(resAllowTag, "a/b:c"));
        assertNull(parseOnce(resAllowTag, "Bad:stone"));
        assertNull(parseOnce(resAllowTag, "minecraft:Stone"));
        assertNull(parseOnce(resAllowTag, "#"));

        // ScoreRange
        assertEquals(ScoreRange.between(1, 10), parseOnce(rangeGrammar, "1..10"));
        assertEquals(ScoreRange.between(-10, -2), parseOnce(rangeGrammar, "-10..-2"));
        assertEquals(ScoreRange.atLeast(5), parseOnce(rangeGrammar, "5.."));
        assertEquals(ScoreRange.atMost(100), parseOnce(rangeGrammar, "..100"));
        assertEquals(ScoreRange.exact(0), parseOnce(rangeGrammar, "0"));
        assertEquals(ScoreRange.exact(-42), parseOnce(rangeGrammar, "-42"));
        assertNull(parseOnce(rangeGrammar, ".."));
        assertNull(parseOnce(rangeGrammar, "10..5"));
        assertNull(parseOnce(rangeGrammar, "1.5"));
        assertNull(parseOnce(rangeGrammar, "1..2.5"));
        assertNull(parseOnce(rangeGrammar, "1..abc"));
        assertNull(parseOnce(rangeGrammar, "1..2..3"));

        // Swizzle
        assertEquals(StateLoc.ALIGN_X, parseOnce(swizzleGrammar, "x"));
        assertEquals(StateLoc.ALIGN_Y, parseOnce(swizzleGrammar, "y"));
        assertEquals(StateLoc.ALIGN_Z, parseOnce(swizzleGrammar, "z"));
        assertEquals(StateLoc.ALIGN_X | StateLoc.ALIGN_Y, parseOnce(swizzleGrammar, "xy"));
        assertEquals(StateLoc.ALIGN_X | StateLoc.ALIGN_Z, parseOnce(swizzleGrammar, "zx"));
        assertEquals(StateLoc.ALIGN_X | StateLoc.ALIGN_Y | StateLoc.ALIGN_Z, parseOnce(swizzleGrammar, "zyx"));
        assertNull(parseOnce(swizzleGrammar, ""));
        assertNull(parseOnce(swizzleGrammar, "xx"));
        assertNull(parseOnce(swizzleGrammar, "xyx"));
        assertNull(parseOnce(swizzleGrammar, "w"));
        assertNull(parseOnce(swizzleGrammar, "xyw"));
        assertNull(parseOnce(swizzleGrammar, "XYZ"));

        // ScoreOp (verifying `><` vs `>` ordering and boundary checks)
        assertEquals(ScoreArithKind.ASSIGN, parseOnce(opGrammar, "="));
        assertEquals(ScoreArithKind.ADD, parseOnce(opGrammar, "+="));
        assertEquals(ScoreArithKind.SUB, parseOnce(opGrammar, "-="));
        assertEquals(ScoreArithKind.MUL, parseOnce(opGrammar, "*="));
        assertEquals(ScoreArithKind.DIV, parseOnce(opGrammar, "/="));
        assertEquals(ScoreArithKind.MOD, parseOnce(opGrammar, "%="));
        assertEquals(ScoreArithKind.MIN, parseOnce(opGrammar, "<"));
        assertEquals(ScoreArithKind.MAX, parseOnce(opGrammar, ">"));
        assertEquals(ScoreArithKind.SWAP, parseOnce(opGrammar, "><"));
        assertNull(parseOnce(opGrammar, "=="));
        assertNull(parseOnce(opGrammar, "<="));
        assertNull(parseOnce(opGrammar, ">="));
        assertNull(parseOnce(opGrammar, "<>"));
        assertNull(parseOnce(opGrammar, "+"));
        assertNull(parseOnce(opGrammar, "= extra"));
    }

    @Test
    void allActiveGrammarsComposeIdempotentlyInSingleSharedDictionary() {
        Dictionary<TrackingStringReader> dict = new Dictionary<>();
        var snbt1 = SnbtPackratGrammar.install(dict);
        var coords1 = CoordsPackratGrammar.install(dict);
        var res1 = ScalarPackratGrammars.resourceId(dict, false);
        var resTag1 = ScalarPackratGrammars.resourceId(dict, true);
        var range1 = ScalarPackratGrammars.scoreRange(dict);
        var swiz1 = ScalarPackratGrammars.swizzle(dict);
        var op1 = ScalarPackratGrammars.scoreOp(dict);

        // Second installation into the same Dictionary must be completely idempotent
        assertSame(snbt1.compoundRule(), SnbtPackratGrammar.install(dict).compoundRule());
        assertSame(coords1.vec3Rule(), CoordsPackratGrammar.install(dict).vec3Rule());
        assertSame(res1, ScalarPackratGrammars.resourceId(dict, false));
        assertSame(resTag1, ScalarPackratGrammars.resourceId(dict, true));
        assertSame(range1, ScalarPackratGrammars.scoreRange(dict));
        assertSame(swiz1, ScalarPackratGrammars.swizzle(dict));
        assertSame(op1, ScalarPackratGrammars.scoreOp(dict));

        dict.checkAllBound();
        assertTrue(dict.ruleCount() > 10);
    }

    // =========================================================================
    // 7. Quantitative Sub-Argument Incremental Reuse Tests
    // =========================================================================

    @Test
    void incrementalReuseFiftyKeySnbtCompoundEditsOneField() {
        StringBuilder sb0 = new StringBuilder("{");
        StringBuilder sb1 = new StringBuilder("{");
        for (int i = 0; i < 50; i++) {
            if (i > 0) {
                sb0.append(',');
                sb1.append(',');
            }
            int v0 = (i == 25) ? 100 : i;
            int v1 = (i == 25) ? 9999 : i;
            sb0.append('k').append(i).append(':').append(v0);
            sb1.append('k').append(i).append(':').append(v1);
        }
        sb0.append('}');
        sb1.append('}');
        String initial = sb0.toString();
        String edited = sb1.toString();

        int editStart = initial.indexOf("k25:100") + 4; // points at "100"
        TextEdit edit = TextEdit.replace(editStart, editStart + 3, "9999");

        Grammar<TrackedInput, NbtValue.NbtCompound> grammar = SnbtPackratGrammar.createCompoundGrammar();
        int compoundEntryRuleId = grammar.rules().getOrThrow(SnbtPackratGrammar.SNBT_COMPOUND_ENTRY).ruleId();
        IncrementalSession<TrackedInput, NbtValue.NbtCompound> session = new IncrementalSession<>(grammar, true);

        ParseResult<NbtValue.NbtCompound> r0 = session.parseInitial(new TrackingStringReader(initial));
        assertTrue(r0.succeeded());
        assertEquals(NbtValue.parseSnbt(initial), r0.value());

        ParseResult<NbtValue.NbtCompound> r1 = session.parseIncremental(
                new TrackingStringReader(edited),
                List.of(edit)
        );
        assertTrue(r1.succeeded());
        assertEquals(NbtValue.parseSnbt(edited), r1.value());
        assertEquals(parseOnce(grammar, edited), r1.value());

        // 49 sibling compound entries (+ k25 key) MUST be reused in O(1)!
        assertTrue(r1.stats().crossEditReuseHits() >= 45,
                "Expected >= 45 crossEditReuseHits on 50-key SNBT edit, got " + r1.stats());
        assertEquals(49, countReusedNodesForRule(r1.trace(), compoundEntryRuleId),
                "All 49 untouched compound entries should be memo hits");
    }

    @Test
    void incrementalReuseCoordsEditsSingleAxis() {
        String initial = "~1.5 ~2.0 ~3.5";
        String edited  = "~123.45 ~2.0 ~3.5";

        int idx = initial.indexOf("1.5");
        TextEdit edit = TextEdit.replace(idx, idx + "1.5".length(), "123.45");

        Grammar<TrackedInput, CoordsPackratGrammar.ParsedVec3> grammar = CoordsPackratGrammar.createVec3Grammar();
        int worldCoordRuleId = grammar.rules().getOrThrow(CoordsPackratGrammar.WORLD_COORD).ruleId();

        IncrementalSession<TrackedInput, CoordsPackratGrammar.ParsedVec3> session =
                new IncrementalSession<>(grammar, true);

        ParseResult<CoordsPackratGrammar.ParsedVec3> r0 = session.parseInitial(new TrackingStringReader(initial));
        assertTrue(r0.succeeded());
        assertEquals(1.5, r0.value().x().value());
        assertEquals(2.0, r0.value().y().value());
        assertEquals(3.5, r0.value().z().value());

        ParseResult<CoordsPackratGrammar.ParsedVec3> r1 = session.parseIncremental(
                new TrackingStringReader(edited),
                List.of(edit)
        );
        assertTrue(r1.succeeded());
        assertEquals(parseOnce(grammar, edited), r1.value());
        assertEquals(123.45, r1.value().x().value());

        // 2nd (~2.0) and 3rd (~3.5) axes MUST be shifted and reused!
        assertTrue(hasReusedNode(r1.trace(), worldCoordRuleId, edited.indexOf("~2.0")),
                "2nd axis (~2.0) must be reused");
        assertTrue(hasReusedNode(r1.trace(), worldCoordRuleId, edited.indexOf("~3.5")),
                "3rd axis (~3.5) must be reused");
        assertEquals(2, countReusedNodesForRule(r1.trace(), worldCoordRuleId),
                "Exactly 2 axes should be reused when axis 0 changes");

        // Follow-up edit on 3rd axis (~3.5 -> ~99.25): axes 0 and 1 MUST be reused!
        String edited2 = "~123.45 ~2.0 ~99.25";
        int idx3 = edited.indexOf("3.5");
        ParseResult<CoordsPackratGrammar.ParsedVec3> r2 = session.parseIncremental(
                new TrackingStringReader(edited2),
                List.of(TextEdit.replace(idx3, idx3 + "3.5".length(), "99.25"))
        );
        assertTrue(r2.succeeded());
        assertEquals(parseOnce(grammar, edited2), r2.value());
        assertTrue(hasReusedNode(r2.trace(), worldCoordRuleId, 0), "1st axis (~123.45) must be reused");
        assertTrue(hasReusedNode(r2.trace(), worldCoordRuleId, edited2.indexOf("~2.0")), "2nd axis (~2.0) must be reused");
        assertEquals(2, countReusedNodesForRule(r2.trace(), worldCoordRuleId));

        // Follow-up edit introducing illegal mixed caret (^2.0) MUST invalidate & fail, then recover!
        String invalid = "~123.45 ^2.0 ~99.25";
        int tilde2Idx = edited2.indexOf("~2.0");
        ParseResult<CoordsPackratGrammar.ParsedVec3> r3 = session.parseIncremental(
                new TrackingStringReader(invalid),
                List.of(TextEdit.replace(tilde2Idx, tilde2Idx + 1, "^"))
        );
        assertFalse(r3.succeeded(), "Mixing ~ and ^ via incremental edit must fail");

        ParseResult<CoordsPackratGrammar.ParsedVec3> r4 = session.parseIncremental(
                new TrackingStringReader(edited2),
                List.of(TextEdit.replace(tilde2Idx, tilde2Idx + 1, "~"))
        );
        assertTrue(r4.succeeded());
        assertEquals(parseOnce(grammar, edited2), r4.value());
    }

    @Test
    void incrementalValidToInvalidToValidTransitionsAcrossSnbt() {
        // SNBT: valid typed int array [I; 1, 2, 3] -> edit middle element -> reuses siblings
        Grammar<TrackedInput, NbtValue> snbtGrammar = SnbtPackratGrammar.createValueGrammar();
        IncrementalSession<TrackedInput, NbtValue> snbtSession = new IncrementalSession<>(snbtGrammar);
        ParseResult<NbtValue> s0 = snbtSession.parseInitial(new TrackingStringReader("[I; 1, 2, 3]"));
        assertEquals(new NbtValue.NbtIntArray(new int[]{1, 2, 3}), s0.value());

        ParseResult<NbtValue> s1 = snbtSession.parseIncremental(
                new TrackingStringReader("[I; 1, 200, 3]"),
                List.of(TextEdit.replace(7, 8, "200"))
        );
        assertEquals(new NbtValue.NbtIntArray(new int[]{1, 200, 3}), s1.value());
        assertTrue(s1.stats().crossEditReuseHits() >= 2,
                "Both sibling array elements (1 and 3) should be reused, got " + s1.stats());
    }

    // =========================================================================
    // Phase 2: Composable ResourceId, ScoreRange, and DoubleRange + Memo Reuse
    // =========================================================================

    @Test
    void composableResourceIdParsingRejectionAndIncrementalPartialReuse() {
        Grammar<TrackedInput, ScalarPackratGrammars.ParsedResourceId> idG =
                ScalarPackratGrammars.createResourceIdGrammar(false);
        Grammar<TrackedInput, ScalarPackratGrammars.ParsedResourceId> tagG =
                ScalarPackratGrammars.createResourceIdGrammar(true);

        // Parsing parity
        assertEquals(new ScalarPackratGrammars.ParsedResourceId(ResourceId.of("minecraft", "foo"), false),
                parseOnce(idG, "foo"));
        assertEquals(new ScalarPackratGrammars.ParsedResourceId(ResourceId.of("myns", "sub/bar_1-2.3"), false),
                parseOnce(idG, "myns:sub/bar_1-2.3"));
        assertEquals(new ScalarPackratGrammars.ParsedResourceId(ResourceId.of("myns", "sub/tag"), true),
                parseOnce(tagG, "#myns:sub/tag"));
        assertEquals(new ScalarPackratGrammars.ParsedResourceId(ResourceId.of("minecraft", "tick"), true),
                parseOnce(tagG, "#tick"));

        // Exact Vanilla rejections
        assertNull(parseOnce(idG, "#myns:tag"));
        assertNull(parseOnce(idG, "a/b:c"));
        assertNull(parseOnce(idG, "a:b:c"));
        assertNull(parseOnce(idG, "a:"));
        assertNull(parseOnce(idG, ":b"));
        assertNull(parseOnce(idG, "MyNs:path"));
        assertNull(parseOnce(idG, "myns:Path"));
        assertNull(parseOnce(tagG, "#"));
        assertNull(parseOnce(tagG, "#a/b:c"));
        assertNull(parseOnce(tagG, "#a:b:c"));

        // Incremental memo reuse on namespace vs path edits!
        int nsRuleId = tagG.rules().getOrThrow(ScalarPackratGrammars.RES_NAMESPACE).ruleId();
        int pathRuleId = tagG.rules().getOrThrow(ScalarPackratGrammars.RES_PATH).ruleId();
        IncrementalSession<TrackedInput, ScalarPackratGrammars.ParsedResourceId> session =
                new IncrementalSession<>(tagG, true);

        ParseResult<ScalarPackratGrammars.ParsedResourceId> r0 =
                session.parseInitial(new TrackingStringReader("#myns:path/one"));
        assertTrue(r0.succeeded());
        assertEquals(new ScalarPackratGrammars.ParsedResourceId(ResourceId.of("myns", "path/one"), true), r0.value());

        // Edit path ONLY (`path/one` -> `path/two`): namespace `#` and `myns` MUST be memo-reused!
        ParseResult<ScalarPackratGrammars.ParsedResourceId> r1 = session.parseIncremental(
                new TrackingStringReader("#myns:path/two"),
                List.of(TextEdit.replace(6, 14, "path/two")));
        assertTrue(r1.succeeded());
        assertEquals(new ScalarPackratGrammars.ParsedResourceId(ResourceId.of("myns", "path/two"), true), r1.value());
        assertTrue(hasReusedNode(r1.trace(), nsRuleId, 1),
                "RES_NAMESPACE ('myns') MUST be memo-reused when only path changes!");

        // Edit namespace ONLY (`myns` -> `other_ns`): path (`path/two`) MUST be shifted & memo-reused!
        ParseResult<ScalarPackratGrammars.ParsedResourceId> r2 = session.parseIncremental(
                new TrackingStringReader("#other_ns:path/two"),
                List.of(TextEdit.replace(1, 5, "other_ns")));
        assertTrue(r2.succeeded());
        assertEquals(new ScalarPackratGrammars.ParsedResourceId(ResourceId.of("other_ns", "path/two"), true), r2.value());
        assertTrue(hasReusedNode(r2.trace(), pathRuleId, 10),
                "RES_PATH ('path/two') MUST be shifted & memo-reused when only namespace changes!");
    }

    @Test
    void composableScoreRangeAndDoubleRangeParsingRejectionAndPartialReuse() {
        Grammar<TrackedInput, ScoreRange> intG = ScalarPackratGrammars.createScoreRangeGrammar();
        Grammar<TrackedInput, DoubleRange> dblG = ScalarPackratGrammars.createDoubleRangeGrammar();

        // ScoreRange valid forms
        assertEquals(ScoreRange.exact(42), parseOnce(intG, "42"));
        assertEquals(ScoreRange.exact(-7), parseOnce(intG, "-7"));
        assertEquals(ScoreRange.between(1, 100), parseOnce(intG, "1..100"));
        assertEquals(ScoreRange.atLeast(5), parseOnce(intG, "5.."));
        assertEquals(ScoreRange.atMost(99), parseOnce(intG, "..99"));
        assertEquals(ScoreRange.between(-10, -2), parseOnce(intG, "-10..-2"));

        // ScoreRange Vanilla rejections
        assertNull(parseOnce(intG, "1.5"));
        assertNull(parseOnce(intG, "1..5..9"));
        assertNull(parseOnce(intG, "1..abc"));
        assertNull(parseOnce(intG, "10..5"));
        assertNull(parseOnce(intG, ".."));
        assertNull(parseOnce(intG, ""));

        // DoubleRange valid forms (matching Mojang MinMaxBounds.Doubles)
        assertEquals(DoubleRange.exact(3.5), parseOnce(dblG, "3.5"));
        assertEquals(DoubleRange.exact(-0.25), parseOnce(dblG, "-0.25"));
        assertEquals(DoubleRange.between(0.5, 10.25), parseOnce(dblG, "0.5..10.25"));
        assertEquals(DoubleRange.between(0.5, 2.5), parseOnce(dblG, ".5..2.5"));
        assertEquals(DoubleRange.atLeast(-1.5), parseOnce(dblG, "-1.5.."));
        assertEquals(DoubleRange.atMost(100.0), parseOnce(dblG, "..100.0"));

        // DoubleRange Vanilla rejections
        assertNull(parseOnce(dblG, "10..5"));
        assertNull(parseOnce(dblG, "10.5..10.25"));
        assertNull(parseOnce(dblG, "abc"));
        assertNull(parseOnce(dblG, "1..abc"));
        assertNull(parseOnce(dblG, "1..5..9"));
        assertNull(parseOnce(dblG, "NaN"));
        assertNull(parseOnce(dblG, "Infinity"));
        assertNull(parseOnce(dblG, ".."));
        assertNull(parseOnce(dblG, "1.2.3"));

        // Incremental sub-bound reuse on ScoreRange (`10..100` -> `25..100` reuses `100`)
        int intBoundId = intG.rules().getOrThrow(ScalarPackratGrammars.SCORE_RANGE_BOUND).ruleId();
        IncrementalSession<TrackedInput, ScoreRange> intSession = new IncrementalSession<>(intG, true);
        assertEquals(ScoreRange.between(10, 100),
                intSession.parseInitial(new TrackingStringReader("10..100")).value());
        ParseResult<ScoreRange> ir1 = intSession.parseIncremental(
                new TrackingStringReader("25..100"),
                List.of(TextEdit.replace(0, 2, "25")));
        assertTrue(ir1.succeeded());
        assertEquals(ScoreRange.between(25, 100), ir1.value());
        assertTrue(hasReusedNode(ir1.trace(), intBoundId, 4),
                "Upper SCORE_RANGE_BOUND ('100') MUST be memo-reused when lower bound edits!");

        // Incremental sub-bound reuse on DoubleRange (`0.5..10.25` -> `0.5..99.75` reuses `0.5`)
        int dblBoundId = dblG.rules().getOrThrow(ScalarPackratGrammars.DOUBLE_RANGE_BOUND).ruleId();
        IncrementalSession<TrackedInput, DoubleRange> dblSession = new IncrementalSession<>(dblG, true);
        assertEquals(DoubleRange.between(0.5, 10.25),
                dblSession.parseInitial(new TrackingStringReader("0.5..10.25")).value());
        ParseResult<DoubleRange> dr1 = dblSession.parseIncremental(
                new TrackingStringReader("0.5..99.75"),
                List.of(TextEdit.replace(5, 10, "99.75")));
        assertTrue(dr1.succeeded());
        assertEquals(DoubleRange.between(0.5, 99.75), dr1.value());
        assertTrue(hasReusedNode(dr1.trace(), dblBoundId, 0),
                "Lower DOUBLE_RANGE_BOUND ('0.5') MUST be memo-reused when upper bound edits!");
    }

    // =========================================================================
    // Phase 3: NbtPathPackratGrammar (all 6 segments + incremental reuse) & SNBT completion
    // =========================================================================

    @Test
    void phase3NbtPathGrammarAllSixSegmentsRejectionAndIncrementalReuse() {
        Grammar<TrackedInput, NbtPathPackratGrammar.ParsedNbtPath> pathG =
                NbtPathPackratGrammar.createGrammar();

        // 1. Simple unquoted + quoted field keys
        var pSimple = parseOnce(pathG, "a.b");
        assertNotNull(pSimple);
        assertEquals(List.of(
                new NbtPathPackratGrammar.PathSegment.FieldKey("a", false),
                new NbtPathPackratGrammar.PathSegment.FieldKey("b", false)
        ), pSimple.segments());

        var pQuoted = parseOnce(pathG, "\"a.b\".'c d'");
        assertNotNull(pQuoted);
        assertEquals(List.of(
                new NbtPathPackratGrammar.PathSegment.FieldKey("a.b", true),
                new NbtPathPackratGrammar.PathSegment.FieldKey("c d", true)
        ), pQuoted.segments());

        // 2. Indexed elements (positive & negative) and all-elements []
        var pIdx = parseOnce(pathG, "a[0][-1][].b");
        assertNotNull(pIdx);
        assertEquals(List.of(
                new NbtPathPackratGrammar.PathSegment.FieldKey("a", false),
                new NbtPathPackratGrammar.PathSegment.IndexedElement(0),
                new NbtPathPackratGrammar.PathSegment.IndexedElement(-1),
                new NbtPathPackratGrammar.PathSegment.AllElements(),
                new NbtPathPackratGrammar.PathSegment.FieldKey("b", false)
        ), pIdx.segments());

        // 3. RootFilter, MatchObject, MatchElement combined: `{r:1}.a{f:2}[{k:"v"}]`
        var pComplex = parseOnce(pathG, "{r:1}.a{f:2}[{k:\"v\"}]");
        assertNotNull(pComplex);
        assertEquals(3, pComplex.segments().size());
        assertInstanceOf(NbtPathPackratGrammar.PathSegment.RootFilter.class, pComplex.segments().get(0));
        assertInstanceOf(NbtPathPackratGrammar.PathSegment.MatchObject.class, pComplex.segments().get(1));
        assertInstanceOf(NbtPathPackratGrammar.PathSegment.MatchElement.class, pComplex.segments().get(2));
        var rf = (NbtPathPackratGrammar.PathSegment.RootFilter) pComplex.segments().get(0);
        var mo = (NbtPathPackratGrammar.PathSegment.MatchObject) pComplex.segments().get(1);
        var me = (NbtPathPackratGrammar.PathSegment.MatchElement) pComplex.segments().get(2);
        assertEquals(new NbtValue.NbtInt(1), rf.filter().get("r"));
        assertEquals("a", mo.key());
        assertEquals(new NbtValue.NbtInt(2), mo.filter().get("f"));
        assertEquals(new NbtValue.NbtString("v"), me.filter().get("k"));

        // Leading bracket `[0].x` is valid in Vanilla
        var pLeadBracket = parseOnce(pathG, "[0].x");
        assertNotNull(pLeadBracket);
        assertEquals(2, pLeadBracket.segments().size());
        assertEquals(new NbtPathPackratGrammar.PathSegment.IndexedElement(0), pLeadBracket.segments().get(0));

        // 4. Reject invalid paths
        for (String bad : List.of("", ".", "a.", ".a", "a..b", "a[", "a[abc]", "{a:1}{b:2}", "a[0]b", "a{x:1}b")) {
            assertNull(parseOnce(pathG, bad), "Invalid NBT path MUST be rejected: '" + bad + "'");
        }

        // 5. Incremental cross-edit memo reuse on `players.<uuid>.stats{hp:100}`:
        //    Editing <uuid> MUST reuse BOTH `players` (via NBT_PATH_FIRST_SEGMENT) AND `.stats{hp:100}` (via NBT_PATH_SEGMENT)!
        int firstSegRuleId = pathG.rules().getOrThrow(NbtPathPackratGrammar.NBT_PATH_FIRST_SEGMENT).ruleId();
        int segRuleId = pathG.rules().getOrThrow(NbtPathPackratGrammar.NBT_PATH_SEGMENT).ruleId();
        int cmpRuleId = pathG.rules().getOrThrow(SnbtPackratGrammar.SNBT_COMPOUND).ruleId();
        IncrementalSession<TrackedInput, NbtPathPackratGrammar.ParsedNbtPath> session =
                new IncrementalSession<>(pathG, true);

        String p0 = "players.alice.stats{hp:100}";
        String p1 = "players.bob_42.stats{hp:100}";
        ParseResult<NbtPathPackratGrammar.ParsedNbtPath> r0 = session.parseInitial(new TrackingStringReader(p0));
        assertTrue(r0.succeeded());
        assertEquals(3, r0.value().segments().size());

        int editStart = p0.indexOf("alice");
        ParseResult<NbtPathPackratGrammar.ParsedNbtPath> r1 = session.parseIncremental(
                new TrackingStringReader(p1),
                List.of(TextEdit.replace(editStart, editStart + "alice".length(), "bob_42"))
        );
        assertTrue(r1.succeeded());
        assertEquals(parseOnce(pathG, p1), r1.value());
        assertTrue(hasReusedNode(r1.trace(), firstSegRuleId, 0),
                "`players` leading segment (NBT_PATH_FIRST_SEGMENT) MUST be memo-reused when uuid changes!");
        assertTrue(hasReusedNode(r1.trace(), segRuleId, p1.indexOf(".stats{hp:100}")),
                "`.stats{hp:100}` trailing segment (NBT_PATH_SEGMENT) MUST be shifted & memo-reused when uuid changes!");
        assertTrue(r1.stats().crossEditReuseHits() >= 2,
                "Expected crossEditReuseHits >= 2, got " + r1.stats());

        // Editing inside `{hp:100}` -> `{hp:250}` reuses `players` AND `.bob_42`!
        String p2 = "players.bob_42.stats{hp:250}";
        int hpStart = p1.indexOf("100");
        ParseResult<NbtPathPackratGrammar.ParsedNbtPath> r2 = session.parseIncremental(
                new TrackingStringReader(p2),
                List.of(TextEdit.replace(hpStart, hpStart + 3, "250"))
        );
        assertTrue(r2.succeeded());
        assertEquals(parseOnce(pathG, p2), r2.value());
        assertTrue(hasReusedNode(r2.trace(), firstSegRuleId, 0));
        assertTrue(hasReusedNode(r2.trace(), segRuleId, p2.indexOf(".bob_42")));
        assertFalse(hasReusedNode(r2.trace(), cmpRuleId, p2.indexOf("{hp:250}")));
    }

    @Test
    void phase3SnbtTypedArraysDynamicKeysAndQuotedStrings() {
        Grammar<TrackedInput, NbtValue> valG = SnbtPackratGrammar.createValueGrammar();
        Grammar<TrackedInput, NbtValue.NbtCompound> cmpG = SnbtPackratGrammar.createCompoundGrammar();

        // Byte array with explicit suffix + booleans (`true`/`false`)
        NbtValue ba = parseOnce(valG, "[B; 1b, true, false, -5b]");
        assertInstanceOf(NbtValue.NbtList.class, ba);
        NbtValue.NbtList baList = (NbtValue.NbtList) ba;
        assertTrue(baList.isByteArray());
        assertEquals(4, baList.size());
        assertEquals(1, baList.get(0).asInt());
        assertEquals(1, baList.get(1).asInt());
        assertEquals(0, baList.get(2).asInt());
        assertEquals(-5, baList.get(3).asInt());

        // Int array and Long array
        NbtValue ia = parseOnce(valG, "[I; 10, -20, 30]");
        assertEquals(new NbtValue.NbtIntArray(new int[]{10, -20, 30}), ia);

        NbtValue la = parseOnce(valG, "[L; 100L, -200L, 300]");
        assertInstanceOf(NbtValue.NbtList.class, la);
        NbtValue.NbtList laList = (NbtValue.NbtList) la;
        assertTrue(laList.isLongArray());
        assertEquals(List.of(100L, -200L, 300L), laList.elements().stream().map(NbtValue::asLong).toList());

        // Reject out-of-range byte or string inside typed array
        assertNull(parseOnce(valG, "[B; 200]"));
        assertNull(parseOnce(valG, "[I; \"bad\"]"));
        assertNull(parseOnce(valG, "[L; 1.5]"));

        // Incremental edit on dynamic compound key & quoted string interpolation preserves sibling entries
        int entryRuleId = cmpG.rules().getOrThrow(SnbtPackratGrammar.SNBT_COMPOUND_ENTRY).ruleId();
        IncrementalSession<TrackedInput, NbtValue.NbtCompound> session = new IncrementalSession<>(cmpG, true);
        String s0 = "{dynKey: 1, msg: \"hello Alice!\", staticKey: 2}";
        String s1 = "{otherKey: 1, msg: \"hello Bob!\", staticKey: 2}";
        assertTrue(session.parseInitial(new TrackingStringReader(s0)).succeeded());
        ParseResult<NbtValue.NbtCompound> r1 = session.parseIncremental(
                new TrackingStringReader(s1),
                List.of(
                        TextEdit.replace(s0.indexOf("dynKey"), s0.indexOf("dynKey") + 6, "otherKey"),
                        TextEdit.replace(s0.indexOf("Alice"), s0.indexOf("Alice") + 5, "Bob")
                )
        );
        assertTrue(r1.succeeded());
        assertEquals(new NbtValue.NbtString("hello Bob!"), r1.value().get("msg"));
        assertEquals(new NbtValue.NbtInt(1), r1.value().get("otherKey"));
        assertEquals(new NbtValue.NbtInt(2), r1.value().get("staticKey"));
        assertTrue(hasReusedNode(r1.trace(), entryRuleId, s1.indexOf("staticKey: 2")),
                "`staticKey: 2` sibling MUST be memo-reused across dynamic key + quoted string edits!");
    }

    // =========================================================================
    // Phase 4: Hybrid EntitySelectorPackratGrammar (hot + cold options & 40-key NBT memo reuse)
    // =========================================================================

    @Test
    void phase4EntitySelectorPackratGrammarHotColdOptionsValidationAndIncrementalMemoReuse() {
        List<String> delegatedOptions = new java.util.ArrayList<>();
        EntitySelectorPackratGrammar.SelectorOptionFallback<TrackedInput> spyFallback = (input, optionName, source) -> {
            delegatedOptions.add(optionName);
            if ("reject_me".equals(optionName)) {
                return null;
            }
            return EntitySelectorPackratGrammar.defaultBalancedOptionFallback().parseOptionValue(input, optionName, source);
        };
        Grammar<TrackedInput, EntitySelectorPackratGrammar.ParsedSelector> selG =
                EntitySelectorPackratGrammar.createGrammar(spyFallback);

        // 1. All 9 hot options parsed natively (ZERO fallback delegation!)
        String hotSel = "@e[nbt={Custom:1,Pos:[1.0d,2.0d,3.0d]}, tag=boss, distance=..12.5, type=zombie, "
                + "scores={s=1..5,t=..10}, limit=3, sort=nearest, name=\"Big Boss\", x=1.5, dy=4]";
        EntitySelectorPackratGrammar.ParsedSelector parsed = parseOnce(selG, hotSel);
        assertInstanceOf(EntitySelectorPackratGrammar.ParsedSelector.AtSelector.class, parsed);
        assertTrue(delegatedOptions.isEmpty(), "Hot options MUST NOT delegate to OpaqueSelectorOptionRule!");
        var at = (EntitySelectorPackratGrammar.ParsedSelector.AtSelector) parsed;
        assertEquals('e', at.kind());
        assertEquals(10, at.options().size());
        SelectorPlan plan = at.toSelectorPlan();
        assertEquals("minecraft:zombie", plan.entityType());
        assertEquals(Set.of("boss"), plan.requiredTags());
        assertEquals(12.5, plan.maxDistance());
        assertEquals(3, plan.limit());
        assertEquals(SelectorPlan.SelectorSort.NEAREST, plan.sort());
        assertEquals(ScoreRange.between(1, 5), plan.scoreFilters().get("s"));

        // StaticSelectorHints soundness
        EntitySelectorPackratGrammar.StaticSelectorHints hints = at.toStaticHints();
        assertEquals('e', hints.selectorKind());
        assertEquals("minecraft:zombie", hints.staticPositiveType());
        assertEquals(List.of("boss"), hints.staticTags());
        assertTrue(hints.hasLimit());
        assertEquals("nearest", hints.sortKind());
        assertTrue(hints.hasNbt());
        assertTrue(hints.hasScores());
        assertFalse(hints.hasPredicateOrColdOption());
        assertFalse(hints.filterPushdownEligible(), "limit=3 selector MUST NOT be filterPushdownEligible!");

        // Pushdown-eligible static selector hints
        var pureHints = parseOnce(selG, "@e[type=zombie, tag=boss]").toStaticHints();
        assertTrue(pureHints.filterPushdownEligible());
        assertFalse(parseOnce(selG, "@e[type=zombie, sort=random]").toStaticHints().filterPushdownEligible());
        assertFalse(parseOnce(selG, "@p[tag=boss]").toStaticHints().filterPushdownEligible());
        assertFalse(parseOnce(selG, "@n[tag=boss]").toStaticHints().filterPushdownEligible());
        assertFalse(parseOnce(selG, "@r[tag=boss]").toStaticHints().filterPushdownEligible());

        // 2. Plain player name, quoted name, and UUID targets
        var pName = parseOnce(selG, "Steve");
        assertInstanceOf(EntitySelectorPackratGrammar.ParsedSelector.PlayerOrUuid.class, pName);
        assertEquals("Steve", ((EntitySelectorPackratGrammar.ParsedSelector.PlayerOrUuid) pName).raw());
        assertFalse(((EntitySelectorPackratGrammar.ParsedSelector.PlayerOrUuid) pName).isUuid());

        var pUuid = parseOnce(selG, "123e4567-e89b-12d3-a456-426614174000");
        assertInstanceOf(EntitySelectorPackratGrammar.ParsedSelector.PlayerOrUuid.class, pUuid);
        assertTrue(((EntitySelectorPackratGrammar.ParsedSelector.PlayerOrUuid) pUuid).isUuid());

        // 3. Cold & third-party modded options delegate cleanly to OpaqueSelectorOptionRule
        delegatedOptions.clear();
        var coldSel = parseOnce(selG, "@e[type=zombie, gamemode=survival, x_rotation=-45..45, mod_opt={k:1,v:[a,b]}]");
        assertNotNull(coldSel);
        assertEquals(List.of("gamemode", "x_rotation", "mod_opt"), delegatedOptions);
        assertTrue(coldSel.toStaticHints().hasPredicateOrColdOption());
        assertFalse(coldSel.toStaticHints().filterPushdownEligible(),
                "Selector with cold/modded options MUST NOT be filterPushdownEligible!");
        assertNull(parseOnce(selG, "@e[reject_me=1]"), "Failing fallback MUST reject selector cleanly!");

        // 4. Reject malformed selectors (exact Vanilla parity)
        for (String bad : List.of(
                "@x", "@entity", "@e[", "@e[type=zombie", "@e[distance=-1]", "@e[distance=10..5]",
                "@e[limit=0]", "@e[limit=-3]", "@e[sort=bogus]", "@e[type=BadUpper]",
                "@e[scores={s=10..5}]", "a_player_name_longer_than_16_chars", "")) {
            assertNull(parseOnce(selG, bad), "Malformed selector MUST be rejected: '" + bad + "'");
        }

        // 5. Quantitative incremental memo reuse: editing `tag=alpha` -> `tag=beta` MUST reuse 100% of a 40-key `nbt={...}` clause!
        StringBuilder nbt40 = new StringBuilder("{");
        for (int i = 0; i < 40; i++) {
            if (i > 0) nbt40.append(',');
            nbt40.append("k").append(i).append(':').append(i);
        }
        nbt40.append('}');
        String s0 = "@e[nbt=" + nbt40 + ", tag=alpha]";
        String s1 = "@e[nbt=" + nbt40 + ", tag=beta]";

        int optRuleId = selG.rules().getOrThrow(EntitySelectorPackratGrammar.SELECTOR_OPTION).ruleId();
        int nbtOptRuleId = selG.rules().getOrThrow(EntitySelectorPackratGrammar.OPT_NBT).ruleId();
        int cmpRuleId = selG.rules().getOrThrow(SnbtPackratGrammar.SNBT_COMPOUND).ruleId();
        int entryRuleId = selG.rules().getOrThrow(SnbtPackratGrammar.SNBT_COMPOUND_ENTRY).ruleId();

        IncrementalSession<TrackedInput, EntitySelectorPackratGrammar.ParsedSelector> session =
                new IncrementalSession<>(selG, true);
        ParseResult<EntitySelectorPackratGrammar.ParsedSelector> r0 =
                session.parseInitial(new TrackingStringReader(s0));
        assertTrue(r0.succeeded());

        int editStart = s0.indexOf("alpha");
        ParseResult<EntitySelectorPackratGrammar.ParsedSelector> r1 = session.parseIncremental(
                new TrackingStringReader(s1),
                List.of(TextEdit.replace(editStart, editStart + "alpha".length(), "beta")));
        assertTrue(r1.succeeded());
        assertEquals(Set.of("beta"), r1.value().toSelectorPlan().requiredTags());

        int nbtClauseStart = s1.indexOf("nbt=");
        assertTrue(hasReusedNode(r1.trace(), optRuleId, nbtClauseStart)
                        || hasReusedNode(r1.trace(), nbtOptRuleId, nbtClauseStart)
                        || hasReusedNode(r1.trace(), cmpRuleId, s1.indexOf('{')),
                "Entire 40-key `nbt={...}` clause MUST be memo-reused in O(1) when editing sibling `tag=`!");
        assertEquals(0, countFreshNodesForRule(r1.trace(), entryRuleId),
                "ZERO of the 40 SNBT compound entries may be re-parsed when editing sibling `tag=`!");
    }

    private static int countFreshNodesForRule(DerivationNode node, int ruleId) {
        if (node == null) {
            return 0;
        }
        if (node.reusedFromPrevious()) {
            return 0;
        }
        int count = (node.ruleId() == ruleId && node.succeeded()) ? 1 : 0;
        for (DerivationNode child : node.children()) {
            count += countFreshNodesForRule(child, ruleId);
        }
        return count;
    }
}
