package com.mcfjit.frontend.packrat;

import com.mcfjit.frontend.TestBrigadierFixture;
import com.mcfjit.frontend.lift.BrigadierToIrLifter;
import com.mcfjit.frontend.packrat.core.DerivationNode;
import com.mcfjit.frontend.packrat.core.Dictionary;
import com.mcfjit.frontend.packrat.core.Grammar;
import com.mcfjit.frontend.packrat.core.IncrementalParseState;
import com.mcfjit.frontend.packrat.core.IncrementalSession;
import com.mcfjit.frontend.packrat.core.ParseResult;
import com.mcfjit.frontend.packrat.core.TextEdit;
import com.mcfjit.frontend.packrat.core.TrackedInput;
import com.mcfjit.frontend.packrat.core.TrackingStringReader;
import com.mcfjit.frontend.packrat.fusion.FusedMacroInvoker;
import com.mcfjit.jit.macro.IrPhase2Compiler;
import com.mcfjit.frontend.packrat.fusion.SpineHoleSpec;
import com.mcfjit.frontend.packrat.fusion.SpineStageExtractor;
import com.mcfjit.jit.macro.Tier4FusedMacroLine;
import com.mcfjit.frontend.packrat.grammar.CoordsPackratGrammar;
import com.mcfjit.frontend.packrat.grammar.NbtPathPackratGrammar;
import com.mcfjit.frontend.packrat.grammar.ScalarPackratGrammars;
import com.mcfjit.frontend.packrat.grammar.SnbtHostOps;
import com.mcfjit.frontend.packrat.grammar.SnbtPackratGrammar;
import com.mcfjit.frontend.packrat.grammar.StandaloneSnbtHostOps;
import com.mcfjit.jit.macro.FusedMacroTestCompiler;
import com.mcfjit.frontend.template.StringTemplateParser;
import com.mcfjit.ir.model.BlockMatcher;
import com.mcfjit.ir.model.CompiledPath;
import com.mcfjit.ir.model.CoordExpr;
import com.mcfjit.ir.model.DoubleRange;
import com.mcfjit.ir.model.Expr;
import com.mcfjit.ir.model.IrOp;
import com.mcfjit.ir.model.NbtValue;
import com.mcfjit.ir.model.NbtValueExpr;
import com.mcfjit.ir.model.Region;
import com.mcfjit.ir.model.ResourceId;
import com.mcfjit.ir.model.RotExpr;
import com.mcfjit.ir.model.ScoreArithKind;
import com.mcfjit.ir.model.ScoreRange;
import com.mcfjit.ir.model.StateLoc;
import org.junit.jupiter.api.Test;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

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
        Grammar<TrackedInput, NbtValue> valueGrammar = StandaloneSnbtHostOps.createValueGrammar();
        Grammar<TrackedInput, NbtValue.NbtCompound> compoundGrammar = StandaloneSnbtHostOps.createCompoundGrammar();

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
        Grammar<TrackedInput, NbtValue> valueGrammar = StandaloneSnbtHostOps.createValueGrammar();
        Grammar<TrackedInput, NbtValue.NbtCompound> compoundGrammar = StandaloneSnbtHostOps.createCompoundGrammar();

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
        assertTrue(rel.isValidIntCoords()); // Vanilla WorldCoordinate.parseInt allows decimals on relative (~1.5) axes!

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
        // Vanilla Identifier.bySeparator accepts `ns:` (empty path) and `:path` (default minecraft namespace)
        assertEquals(new ScalarPackratGrammars.ParsedResourceId("minecraft", "", false),
                parseOnce(resAllowTag, "minecraft:"));
        assertEquals(new ScalarPackratGrammars.ParsedResourceId("minecraft", "stone", false),
                parseOnce(resAllowTag, ":stone"));
        assertNull(parseOnce(resAllowTag, ""));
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
        var snbt1 = StandaloneSnbtHostOps.installSnbt(dict);
        var coords1 = CoordsPackratGrammar.install(dict);
        var res1 = ScalarPackratGrammars.resourceId(dict, false);
        var resTag1 = ScalarPackratGrammars.resourceId(dict, true);
        var range1 = ScalarPackratGrammars.scoreRange(dict);
        var swiz1 = ScalarPackratGrammars.swizzle(dict);
        var op1 = ScalarPackratGrammars.scoreOp(dict);

        // Second installation into the same Dictionary must be completely idempotent
        assertSame(snbt1.compoundRule(), StandaloneSnbtHostOps.installSnbt(dict).compoundRule());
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

        Grammar<TrackedInput, NbtValue.NbtCompound> grammar = StandaloneSnbtHostOps.createCompoundGrammar();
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
        Grammar<TrackedInput, NbtValue> snbtGrammar = StandaloneSnbtHostOps.createValueGrammar();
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

        // Vanilla Identifier.bySeparator accepts `a:` (empty path) and `:b` (default minecraft namespace)
        assertEquals(new ScalarPackratGrammars.ParsedResourceId("a", "", false), parseOnce(idG, "a:"));
        assertEquals(new ScalarPackratGrammars.ParsedResourceId("minecraft", "b", false), parseOnce(idG, ":b"));

        // Exact Vanilla rejections
        assertNull(parseOnce(idG, ""));
        assertNull(parseOnce(idG, "#myns:tag"));
        assertNull(parseOnce(idG, "a/b:c"));
        assertNull(parseOnce(idG, "a:b:c"));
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
                StandaloneSnbtHostOps.createNbtPathGrammar();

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

        // Trailing dot `a.` and non-space whitespace `a\tb` are accepted in Vanilla NbtPathArgument
        var pTrailingDot = parseOnce(pathG, "a.");
        assertNotNull(pTrailingDot);
        assertEquals(List.of(new NbtPathPackratGrammar.PathSegment.FieldKey("a", false)), pTrailingDot.segments());
        var pTabKey = parseOnce(pathG, "a\tb");
        assertNotNull(pTabKey);
        assertEquals(List.of(new NbtPathPackratGrammar.PathSegment.FieldKey("a\tb", false)), pTabKey.segments());

        // 4. Reject invalid paths (including empty quoted keys `""` and `''`)
        for (String bad : List.of("", "\"\"", "''", "a.\"\"", ".", ".a", "a..", "a..b", "a[", "a[abc]", "{a:1}{b:2}", "a[0]b", "a{x:1}b")) {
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
        Grammar<TrackedInput, NbtValue> valG = StandaloneSnbtHostOps.createValueGrammar();
        Grammar<TrackedInput, NbtValue.NbtCompound> cmpG = StandaloneSnbtHostOps.createCompoundGrammar();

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
    // Hardening Regressions: NbtPath strict escapes / comma / a.[0] & SNBT Dialects
    // =========================================================================

    @Test
    void nbtPathStrictQuotedEscapesCommaInUnquotedKeysAndDotBracket() {
        Grammar<TrackedInput, NbtPathPackratGrammar.ParsedNbtPath> pathG =
                StandaloneSnbtHostOps.createNbtPathGrammar();

        // Brigadier-strict quoted string: ONLY \\ and the opening quote are valid escapes (R2-P1-4)
        var validQuoted = parseOnce(pathG, "\"a\\\"b\\\\c\".'x\\'y\\\\z'");
        assertNotNull(validQuoted);
        assertEquals(List.of(
                new NbtPathPackratGrammar.PathSegment.FieldKey("a\"b\\c", true),
                new NbtPathPackratGrammar.PathSegment.FieldKey("x'y\\z", true)
        ), validQuoted.segments());
        assertNull(parseOnce(pathG, "\"a\\nb\""), "Invalid escape \\n MUST be rejected in NbtPath quoted keys!");
        assertNull(parseOnce(pathG, "\"a\\'b\""), "Escaping non-opening quote \\' inside \"...\" MUST be rejected!");
        assertNull(parseOnce(pathG, "'a\\\"b'"), "Escaping non-opening quote \\\" inside '...' MUST be rejected!");

        // Comma allowed in unquoted NBT path key (matching Mojang NbtPathArgument.isAllowedInUnquotedName, R2-P1-5)
        var commaKey = parseOnce(pathG, "a,b.c");
        assertNotNull(commaKey);
        assertEquals(List.of(
                new NbtPathPackratGrammar.PathSegment.FieldKey("a,b", false),
                new NbtPathPackratGrammar.PathSegment.FieldKey("c", false)
        ), commaKey.segments());

        // Dot before bracket `a.[0]` and `a.[]` accepted cleanly (matching Mojang NbtPathArgument, R2-P1-5)
        var dotBracket = parseOnce(pathG, "a.[0].b.[]");
        assertNotNull(dotBracket);
        assertEquals(List.of(
                new NbtPathPackratGrammar.PathSegment.FieldKey("a", false),
                new NbtPathPackratGrammar.PathSegment.IndexedElement(0),
                new NbtPathPackratGrammar.PathSegment.FieldKey("b", false),
                new NbtPathPackratGrammar.PathSegment.AllElements()
        ), dotBracket.segments());
    }

    @Test
    void snbtDialectsSupportSnbt2ViaHostOpsAndEnforceLegacyRules() {
        // SNBT_2 (MC >= 1.21.5 / 26.x via StandaloneSnbtHostOps.STANDALONE_SNBT2):
        // Parses modern SNBT directly (hex, binary, underscores, unsigned byte, uuid/bool builtins,
        // heterogeneous lists, unicode escapes) while STILL rejecting invalid numeric-prefixed unquoted strings!
        Grammar<TrackedInput, NbtValue> snbt2Val = StandaloneSnbtHostOps.createValueGrammar(StandaloneSnbtHostOps.Dialect.SNBT_2);
        Grammar<TrackedInput, NbtValue.NbtCompound> snbt2Cmp = StandaloneSnbtHostOps.createCompoundGrammar(StandaloneSnbtHostOps.Dialect.SNBT_2);

        assertEquals(new NbtValue.NbtInt(255), parseOnce(snbt2Val, "0xFF"));
        assertEquals(new NbtValue.NbtInt(10), parseOnce(snbt2Val, "0b1010"));
        assertEquals(new NbtValue.NbtInt(1000), parseOnce(snbt2Val, "1_000"));
        assertEquals(new NbtValue.NbtByte((byte) 200), parseOnce(snbt2Val, "200ub"));
        assertEquals(new NbtValue.NbtInt(-16), parseOnce(snbt2Val, "-0x10si"));
        assertEquals(NbtValue.NbtByte.of(true), parseOnce(snbt2Val, "bool(1)"));
        assertEquals(NbtValue.NbtByte.of(false), parseOnce(snbt2Val, "bool(0)"));
        UUID expectedUuid = UUID.fromString("12345678-1234-1234-1234-1234567890ab");
        assertEquals(
                new NbtValue.NbtIntArray(new int[]{
                        (int) (expectedUuid.getMostSignificantBits() >>> 32),
                        (int) expectedUuid.getMostSignificantBits(),
                        (int) (expectedUuid.getLeastSignificantBits() >>> 32),
                        (int) expectedUuid.getLeastSignificantBits()
                }),
                parseOnce(snbt2Val, "uuid(\"12345678-1234-1234-1234-1234567890ab\")")
        );
        assertEquals(
                new NbtValue.NbtList(List.of(
                        new NbtValue.NbtInt(1),
                        new NbtValue.NbtString("a"),
                        new NbtValue.NbtFloat(2.5f))),
                parseOnce(snbt2Val, "[1, \"a\", 2.5f]")
        );
        assertEquals(new NbtValue.NbtString("AB A"),
                parseOnce(snbt2Val, "\"\\x41\\u0042 \\N{LATIN CAPITAL LETTER A}\""));
        assertEquals(new NbtValue.NbtInt(255), parseOnce(snbt2Cmp, "{v:0xFF}").get("v"));

        // Invalid numeric-prefixed unquoted strings and unsigned negatives MUST still be rejected!
        for (String bad : List.of("+foo", ".5foo", "123abc", "128b", "-0x10", "01", "unknown_op(1)")) {
            assertNull(parseOnce(snbt2Val, bad),
                    "SNBT_2 MUST reject invalid numeric/builtin token: '" + bad + "'");
            assertNull(parseOnce(snbt2Cmp, "{v:" + bad + "}"),
                    "SNBT_2 compound MUST reject invalid value '{v:" + bad + "}'");
        }
        assertEquals(new NbtValue.NbtInt(42), parseOnce(snbt2Val, "42"));
        assertEquals(new NbtValue.NbtString("hello_world"), parseOnce(snbt2Val, "hello_world"));
        assertEquals(new NbtValue.NbtString("0xFF"), parseOnce(snbt2Val, "\"0xFF\""));

        // LEGACY_1_21_1 (MC < 1.21.5 TagParser): strict Brigadier escapes, homogeneous lists, strict typed arrays
        Grammar<TrackedInput, NbtValue> legacyVal = StandaloneSnbtHostOps.createValueGrammar(StandaloneSnbtHostOps.Dialect.LEGACY_1_21_1);
        assertNull(parseOnce(legacyVal, "\"line1\\nline2\""), "LEGACY_1_21_1 MUST reject \\n escape!");
        assertNull(parseOnce(legacyVal, "\"\\u0041\""), "LEGACY_1_21_1 MUST reject \\u escape!");
        assertEquals(new NbtValue.NbtString("a\"b\\c"), parseOnce(legacyVal, "\"a\\\"b\\\\c\""));
        assertNull(parseOnce(legacyVal, "[B; 1]"), "LEGACY_1_21_1 MUST require byte suffix inside [B; ...]");
        assertNotNull(parseOnce(legacyVal, "[B; 1b, true]"));
        assertNull(parseOnce(legacyVal, "[L; 1]"), "LEGACY_1_21_1 MUST require long suffix inside [L; ...]");
        assertNotNull(parseOnce(legacyVal, "[L; 1L]"));
        assertNull(parseOnce(legacyVal, "[1, \"a\"]"), "LEGACY_1_21_1 MUST reject heterogeneous lists!");
        assertNull(parseOnce(legacyVal, "uuid(\"12345678-1234-1234-1234-1234567890ab\")"),
                "LEGACY_1_21_1 MUST reject builtin operations!");
        assertEquals(new NbtValue.NbtString("0xFF"), parseOnce(legacyVal, "0xFF"));
        assertEquals(new NbtValue.NbtString("200ub"), parseOnce(legacyVal, "200ub"));
        // Empty compound key rejected on both dialects
        assertNull(parseOnce(snbt2Cmp, "{\"\":1}"));
        assertNull(parseOnce(StandaloneSnbtHostOps.createCompoundGrammar(StandaloneSnbtHostOps.Dialect.LEGACY_1_21_1), "{\"\":1}"));
    }

    // =========================================================================
    // Stage 1b-2: Pure Structural Splitter + SnbtHostOps Compile-Time Freezing
    // =========================================================================

    private static final class CountingSnbtHostOps implements SnbtHostOps {
        private final SnbtHostOps delegate;
        final AtomicInteger leafCalls = new AtomicInteger();
        final AtomicInteger quotedCalls = new AtomicInteger();
        final AtomicInteger arrayElemCalls = new AtomicInteger();
        final AtomicInteger listBuildCalls = new AtomicInteger();
        final AtomicInteger arrayBuildCalls = new AtomicInteger();
        private final boolean allowTrailingCommas;

        CountingSnbtHostOps(SnbtHostOps delegate) {
            this(delegate, delegate.allowsTrailingCommas());
        }

        CountingSnbtHostOps(SnbtHostOps delegate, boolean allowTrailingCommas) {
            this.delegate = delegate;
            this.allowTrailingCommas = allowTrailingCommas;
        }

        int totalLeafAndStringCalls() {
            return leafCalls.get() + quotedCalls.get() + arrayElemCalls.get();
        }

        void resetCounts() {
            leafCalls.set(0);
            quotedCalls.set(0);
            arrayElemCalls.set(0);
            listBuildCalls.set(0);
            arrayBuildCalls.set(0);
        }

        @Override
        public NbtValue parseLeaf(String rawSlice) {
            leafCalls.incrementAndGet();
            return delegate.parseLeaf(rawSlice);
        }

        @Override
        public NbtValue parseQuotedString(String rawQuotedSlice) {
            quotedCalls.incrementAndGet();
            return delegate.parseQuotedString(rawQuotedSlice);
        }

        @Override
        public NbtValue parseTypedArrayElement(char arrayType, String rawSlice) {
            arrayElemCalls.incrementAndGet();
            return delegate.parseTypedArrayElement(arrayType, rawSlice);
        }

        @Override
        public NbtValue buildList(List<NbtValue> elements) {
            listBuildCalls.incrementAndGet();
            return delegate.buildList(elements);
        }

        @Override
        public NbtValue buildTypedArray(char arrayType, List<NbtValue> elements) {
            arrayBuildCalls.incrementAndGet();
            return delegate.buildTypedArray(arrayType, elements);
        }

        @Override
        public boolean supportsBuiltinOps() {
            return delegate.supportsBuiltinOps();
        }

        @Override
        public boolean allowsTrailingCommas() {
            return allowTrailingCommas;
        }

        @Override
        public boolean allowsEmptyCompoundKey() {
            return delegate.allowsEmptyCompoundKey();
        }

        @Override
        public boolean allowsTypedArrayHeaderWhitespace() {
            return delegate.allowsTypedArrayHeaderWhitespace();
        }
    }

    @Test
    void hostOpsFreezesLeavesOncePerStaticSiblingPreserves49Of50ReuseAndZeroTier4SteadyStateCalls() {
        // 1. Quantitative 49/50 sibling memoization: editing 1 of 50 entries invokes hostOps.parseLeaf ONLY ONCE!
        CountingSnbtHostOps countingOps = new CountingSnbtHostOps(StandaloneSnbtHostOps.STANDALONE_SNBT2);
        Grammar<TrackedInput, NbtValue.NbtCompound> cmpGrammar = SnbtPackratGrammar.createCompoundGrammar(countingOps);
        int entryRuleId = cmpGrammar.rules().getOrThrow(SnbtPackratGrammar.SNBT_COMPOUND_ENTRY).ruleId();

        StringBuilder sb0 = new StringBuilder("{");
        StringBuilder sb1 = new StringBuilder("{");
        for (int i = 0; i < 50; i++) {
            if (i > 0) {
                sb0.append(',');
                sb1.append(',');
            }
            String v0 = (i == 0) ? "0xFF"
                    : (i == 1) ? "uuid(\"12345678-1234-1234-1234-1234567890ab\")"
                    : (i == 25) ? "100"
                    : Integer.toString(i);
            String v1 = (i == 25) ? "0xBEEF" : v0;
            sb0.append('k').append(i).append(':').append(v0);
            sb1.append('k').append(i).append(':').append(v1);
        }
        sb0.append('}');
        sb1.append('}');
        String initial = sb0.toString();
        String edited = sb1.toString();

        IncrementalSession<TrackedInput, NbtValue.NbtCompound> session = new IncrementalSession<>(cmpGrammar, true);
        ParseResult<NbtValue.NbtCompound> r0 = session.parseInitial(new TrackingStringReader(initial));
        assertTrue(r0.succeeded());
        assertEquals(new NbtValue.NbtInt(255), r0.value().get("k0"));
        assertInstanceOf(NbtValue.NbtIntArray.class, r0.value().get("k1"));
        assertEquals(50, countingOps.leafCalls.get(),
                "Initial 50-key parse MUST call hostOps.parseLeaf exactly once per static leaf");

        countingOps.resetCounts();
        int editStart = initial.indexOf("k25:100") + 4;
        ParseResult<NbtValue.NbtCompound> r1 = session.parseIncremental(
                new TrackingStringReader(edited),
                List.of(TextEdit.replace(editStart, editStart + 3, "0xBEEF"))
        );
        assertTrue(r1.succeeded());
        assertEquals(new NbtValue.NbtInt(0xBEEF), r1.value().get("k25"));
        assertEquals(new NbtValue.NbtInt(255), r1.value().get("k0"));
        assertEquals(49, countReusedNodesForRule(r1.trace(), entryRuleId),
                "49/50 untouched compound entries MUST be memo-reused!");
        assertEquals(1, countingOps.leafCalls.get(),
                "Incremental edit of 1 leaf MUST invoke hostOps.parseLeaf ONLY ONCE (0 times for 49 reused siblings)!");

        // 2. End-to-end Tier-4 compilation with modern SNBT static leaves + dynamic hole:
        //    `hostOps` runs during compile/learn ONLY, and ZERO times on Tier-4 steady-state execution!
        CountingSnbtHostOps tier4HostOps = new CountingSnbtHostOps(StandaloneSnbtHostOps.STANDALONE_SNBT2);
        TestBrigadierFixture fx = new TestBrigadierFixture();
        BrigadierIncrementalMacroEngine<TestBrigadierFixture.TestSource> engine =
                BrigadierIncrementalMacroEngine.create(
                        fx.dispatcher,
                        TestPackratArgumentBindings.createFixtureRegistry(fx, tier4HostOps),
                        fx.unpacker
                );
        TestBrigadierFixture.TestSource src = new TestBrigadierFixture.TestSource("runner", new ArrayList<>());
        String tpl = "data modify storage ns:db root set value "
                + "{k0: 0xFF, k1: uuid(\"12345678-1234-1234-1234-1234567890ab\"), "
                + "k2: \"fixed\\u0041\", arr: [B; 1, 200ub], hetero: [1, \"a\"], dyn: $(v)}";

        SpineStageExtractor.ExtractedSpine<TestBrigadierFixture.TestSource> extracted =
                TestPackratArgumentBindings.extractSampleSpine(engine, tpl, Map.of("v", "42"), src, 0);
        assertNotNull(extracted);
        assertTrue(extracted.guardPlan().supportsZeroStringifyFastPath());
        assertEquals(1, extracted.guardPlan().holes().size());
        assertEquals(SpineHoleSpec.HoleKind.NBT_NUMBER, extracted.guardPlan().holes().getFirst().kind());

        BrigadierToIrLifter.LiftedSpineIr lifted = new BrigadierToIrLifter().liftExtractedSpine(
                ResourceId.of("test", "hostops_t4"), extracted, 1, fx.unpacker,
                BrigadierToIrLifter.LiftOptions.DEFAULT);
        assertNotNull(lifted);
        assertTrue(lifted.fullyNative());

        NbtValueExpr.MacroTemplateCompound mtc = findMacroTemplateCompound(lifted.irFunction().body());
        assertNotNull(mtc, "Expected MacroTemplateCompound with frozen host-parsed leaves!");
        assertEquals(new NbtValueExpr.Literal(new NbtValue.NbtInt(255)), mtc.entries().get("k0"));
        assertInstanceOf(NbtValueExpr.Literal.class, mtc.entries().get("k1"));
        assertInstanceOf(NbtValue.NbtIntArray.class, ((NbtValueExpr.Literal) mtc.entries().get("k1")).value());
        assertEquals(new NbtValueExpr.Literal(new NbtValue.NbtString("fixedA")), mtc.entries().get("k2"));
        assertEquals(new NbtValueExpr.Literal(NbtValue.NbtList.byteArray(new byte[]{1, (byte) 200})),
                mtc.entries().get("arr"));
        assertEquals(
                new NbtValueExpr.Literal(new NbtValue.NbtList(List.of(
                        new NbtValue.NbtInt(1), new NbtValue.NbtString("a")))),
                mtc.entries().get("hetero"));
        assertInstanceOf(NbtValueExpr.MacroParam.class, mtc.entries().get("dyn"));

        AtomicInteger phase2Calls = new AtomicInteger();
        Object[][] lastCapturedHoles = new Object[1][];
        MethodHandle captureMh;
        try {
            captureMh = MethodHandles.lookup().findStatic(
                    MinecraftPackratGrammarsTest.class,
                    "capturePhase2Call",
                    FusedMacroInvoker.PHASE2_METHOD_TYPE.insertParameterTypes(0, AtomicInteger.class, Object[][].class)
            ).bindTo(phase2Calls).bindTo(lastCapturedHoles);
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
        IrPhase2Compiler captureCompiler = FusedMacroTestCompiler.phase2Stub(irFn -> captureMh);

        Tier4FusedMacroLine<TestBrigadierFixture.TestSource> tier4 = new Tier4FusedMacroLine<>(
                engine,
                StringTemplateParser.parse(tpl),
                List.of("v"),
                BrigadierToIrLifter.LiftOptions.DEFAULT,
                captureCompiler
        );
        for (int i = 1; i <= 2; i++) {
            assertTrue(tier4.evaluateAndLearnFallback(src, new Object[]{i}, Map.of("v", i)).succeeded());
        }
        assertEquals(1, tier4.stats().compiledZeroStringifyShapes());
        assertTrue(tier4HostOps.totalLeafAndStringCalls() > 0, "Compile/learn phase must delegate to SnbtHostOps");

        // Steady-state Tier-4 execution: ZERO hostOps calls across 100 distinct inputs!
        tier4HostOps.resetCounts();
        for (int i = 0; i < 100; i++) {
            assertTrue(tier4.tryExecuteFused(src, new Object[]{i}, null, null, null, 0, 0, 0, 0, 0, 0));
            assertArrayEquals(new Object[]{new NbtValue.NbtInt(i)}, lastCapturedHoles[0]);
        }
        assertEquals(100, phase2Calls.get());
        assertEquals(0, tier4HostOps.totalLeafAndStringCalls(),
                "Tier-4 steady-state execution MUST invoke SnbtHostOps ZERO times!");
        assertEquals(0, tier4HostOps.listBuildCalls.get());
        assertEquals(0, tier4HostOps.arrayBuildCalls.get());

        // 3. Quoted-string interpolation `"hello $(name)"` + nested list/compound + NbtPath passthrough + trailing comma flag
        String interpTpl = "data modify storage ns:db root set value {msg: \"hello $(name)!\", xs: [0x10, $(x)], nested: {flag: bool(1)}}";
        var interpEx = TestPackratArgumentBindings.extractSampleSpine(
                engine, interpTpl, Map.of("name", "Alex", "x", "7"), src, 0);
        assertNotNull(interpEx);
        assertTrue(interpEx.guardPlan().supportsZeroStringifyFastPath());
        var interpLifted = new BrigadierToIrLifter().liftExtractedSpine(
                ResourceId.of("test", "hostops_interp"), interpEx, 1, fx.unpacker,
                BrigadierToIrLifter.LiftOptions.DEFAULT);
        assertNotNull(interpLifted);
        NbtValueExpr.MacroTemplateCompound interpMtc = findMacroTemplateCompound(interpLifted.irFunction().body());
        assertNotNull(interpMtc);
        assertInstanceOf(NbtValueExpr.MacroParam.class, interpMtc.entries().get("msg"));
        assertInstanceOf(NbtValueExpr.MacroTemplateList.class, interpMtc.entries().get("xs"));
        var xsList = (NbtValueExpr.MacroTemplateList) interpMtc.entries().get("xs");
        assertEquals(new NbtValueExpr.Literal(new NbtValue.NbtInt(16)), xsList.elements().get(0));
        assertInstanceOf(NbtValueExpr.MacroParam.class, xsList.elements().get(1));

        // NbtPathPackratGrammar passes custom SnbtHostOps into `{filter}` compounds!
        CountingSnbtHostOps pathHostOps = new CountingSnbtHostOps(StandaloneSnbtHostOps.STANDALONE_SNBT2);
        Grammar<TrackedInput, NbtPathPackratGrammar.ParsedNbtPath> pathG =
                NbtPathPackratGrammar.createGrammar(pathHostOps);
        var parsedPath = parseOnce(pathG, "items[{id: \"stone\", count: 0x10, active: bool(1)}].name");
        assertNotNull(parsedPath);
        var matchEl = assertInstanceOf(NbtPathPackratGrammar.PathSegment.MatchElement.class, parsedPath.segments().get(1));
        assertEquals(new NbtValue.NbtString("stone"), matchEl.filter().get("id"));
        assertEquals(new NbtValue.NbtInt(16), matchEl.filter().get("count"));
        assertEquals(NbtValue.NbtByte.of(true), matchEl.filter().get("active"));
        assertEquals(2, pathHostOps.leafCalls.get());
        assertEquals(1, pathHostOps.quotedCalls.get());

        // `allowsTrailingCommas() == false` host cleanly rejects trailing commas in compounds, lists, typed arrays
        CountingSnbtHostOps noTrailing = new CountingSnbtHostOps(StandaloneSnbtHostOps.STANDALONE_SNBT2, false);
        Grammar<TrackedInput, NbtValue> noTrailingG = SnbtPackratGrammar.createValueGrammar(noTrailing);
        assertNotNull(parseOnce(noTrailingG, "{a:1,b:2}"));
        assertNull(parseOnce(noTrailingG, "{a:1,}"), "Host with allowsTrailingCommas=false MUST reject {a:1,}");
        assertNull(parseOnce(noTrailingG, "[1,]"), "Host with allowsTrailingCommas=false MUST reject [1,]");
        assertNull(parseOnce(noTrailingG, "[I; 1,]"), "Host with allowsTrailingCommas=false MUST reject [I; 1,]");
    }

    private static void capturePhase2Call(
            AtomicInteger callCount,
            Object[][] lastHolesOut,
            Object execState,
            Object level,
            Object executor,
            double x, double y, double z,
            float yaw, float pitch,
            int ctxFlags,
            Object[] holeArgs
    ) {
        callCount.incrementAndGet();
        lastHolesOut[0] = holeArgs == null ? null : holeArgs.clone();
    }

    private static NbtValueExpr.MacroTemplateCompound findMacroTemplateCompound(Region region) {
        for (IrOp op : region.ops()) {
            if (op instanceof IrOp.Intrinsic intr) {
                for (Expr arg : intr.args()) {
                    if (arg instanceof Expr.Const c && c.value() instanceof NbtValueExpr.MacroTemplateCompound mtc) {
                        return mtc;
                    }
                }
            }
            if (op instanceof IrOp.If iff) {
                NbtValueExpr.MacroTemplateCompound t = findMacroTemplateCompound(iff.thenBody());
                if (t != null) return t;
                if (iff.elseBody() != null) {
                    NbtValueExpr.MacroTemplateCompound e = findMacroTemplateCompound(iff.elseBody());
                    if (e != null) return e;
                }
            }
        }
        return null;
    }
}
