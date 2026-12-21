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
import com.mcfjit.frontend.packrat.grammar.BlockStatePackratGrammar;
import com.mcfjit.frontend.packrat.grammar.CoordsPackratGrammar;
import com.mcfjit.frontend.packrat.grammar.EntitySelectorPackratGrammar;
import com.mcfjit.frontend.packrat.grammar.NbtPathPackratGrammar;
import com.mcfjit.frontend.packrat.grammar.ScalarPackratGrammars;
import com.mcfjit.frontend.packrat.grammar.SnbtPackratGrammar;
import com.mcfjit.ir.model.BlockMatcher;
import com.mcfjit.ir.model.CompiledPath;
import com.mcfjit.ir.model.CoordExpr;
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

        // Empty [B;] and [L;] parse cleanly as empty NbtList
        assertEquals(new NbtValue.NbtList(), parseOnce(valueGrammar, "[B;]"));
        assertEquals(new NbtValue.NbtList(), parseOnce(valueGrammar, "[L;]"));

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
    // 3. EntitySelectorPackratGrammar Parsing & SelectorPlan Parity
    // =========================================================================

    @Test
    void entitySelectorFullSyntaxAndSelectorPlanParity() {
        Grammar<TrackedInput, EntitySelectorPackratGrammar.ParsedSelector> grammar =
                EntitySelectorPackratGrammar.createGrammar();

        // Base selectors & plain entity names / UUIDs
        assertEquals(SelectorPlan.SELF, parseOnce(grammar, "@s").toSelectorPlan());
        assertEquals(SelectorPlan.parse("@e"), parseOnce(grammar, "@e").toSelectorPlan());
        assertEquals(SelectorPlan.parse("@a"), parseOnce(grammar, "@a").toSelectorPlan());
        assertEquals(SelectorPlan.parse("@p"), parseOnce(grammar, "@p").toSelectorPlan());
        assertEquals(SelectorPlan.parse("@n"), parseOnce(grammar, "@n").toSelectorPlan());
        assertEquals(SelectorPlan.parse("@r"), parseOnce(grammar, "@r").toSelectorPlan());
        assertEquals(SelectorPlan.parse("Steve"), parseOnce(grammar, "Steve").toSelectorPlan());
        assertEquals(SelectorPlan.parse("550e8400-e29b-41d4-a716-446655440000"),
                parseOnce(grammar, "550e8400-e29b-41d4-a716-446655440000").toSelectorPlan());

        // Rich selector parity with SelectorPlan.parse
        String rich = "@e[type=armor_stand,distance=..10,scores={a=1..5,b=10},nbt={Custom:1b,Pos:[1d,2d,3d]},tag=boss]";
        EntitySelectorPackratGrammar.ParsedSelector parsedRich = parseOnce(grammar, rich);
        assertNotNull(parsedRich);
        assertEquals(SelectorPlan.parse(rich), parsedRich.toSelectorPlan());
        assertEquals(5, parsedRich.options().size());
        // Verify embedded SNBT compound AST is preserved directly
        EntitySelectorPackratGrammar.SelectorOption.NbtOption nbtOpt =
                assertInstanceOf(EntitySelectorPackratGrammar.SelectorOption.NbtOption.class, parsedRich.options().get(3));
        assertFalse(nbtOpt.negated());
        assertEquals(NbtValue.parseSnbt("{Custom:1b,Pos:[1d,2d,3d]}"), nbtOpt.nbt());

        // All selector options: negation, #tag, empty tag=, ranges, limit, sort, volume, rotation, level, gamemode, team, predicate, advancements
        String allOpts = "@e[type=!#minecraft:skeletons,tag=hero,tag=!dead,tag=,distance=1.5..20.5,limit=5,sort=nearest,"
                + "x=1.5,y=64,z=-3.2,dx=10,dy=5,dz=10,x_rotation=-90..90,y_rotation=135..-135,level=5..20,"
                + "gamemode=!spectator,team=!red,predicate=my_pack:in_combat,nbt=!{OnGround:1b},"
                + "name=\"Boss Name\",advancements={minecraft:story/mine_stone=true,minecraft:adventure/kill_a_mob={zombie=true}},]";
        EntitySelectorPackratGrammar.ParsedSelector parsedAll = parseOnce(grammar, allOpts);
        assertNotNull(parsedAll);
        SelectorPlan plan = parsedAll.toSelectorPlan();
        assertEquals(SelectorPlan.SelectorBase.ALL_ENTITIES, plan.base());
        assertEquals("#minecraft:skeletons", plan.entityType());
        assertTrue(plan.entityTypeNegated());
        assertEquals(Set.of("hero"), plan.requiredTags());
        assertEquals(Set.of("dead"), plan.excludedTags());
        assertEquals(1.5, plan.minDistance());
        assertEquals(20.5, plan.maxDistance());
        assertEquals(5, plan.limit());
        assertEquals(SelectorPlan.SelectorSort.NEAREST, plan.sort());
        assertEquals("Boss Name", plan.namedTarget());
        assertTrue(plan.hasNbtFilter());
        assertTrue(plan.hasPredicateFilter());
        assertTrue((plan.extraFilterFlags() & SelectorPlan.FILTER_POS_VOLUME) != 0);
        assertTrue((plan.extraFilterFlags() & SelectorPlan.FILTER_ROTATION) != 0);
        assertTrue((plan.extraFilterFlags() & SelectorPlan.FILTER_LEVEL) != 0);
        assertTrue((plan.extraFilterFlags() & SelectorPlan.FILTER_GAMEMODE) != 0);
        assertTrue((plan.extraFilterFlags() & SelectorPlan.FILTER_TEAM) != 0);
        assertTrue((plan.extraFilterFlags() & SelectorPlan.FILTER_ADVANCEMENTS) != 0);
        assertTrue((plan.extraFilterFlags() & SelectorPlan.FILTER_ANY_TAG) != 0);

        // Empty brackets are valid
        EntitySelectorPackratGrammar.ParsedSelector emptyBr = parseOnce(grammar, "@e[]");
        assertNotNull(emptyBr);
        assertTrue(emptyBr.options().isEmpty());
    }

    @Test
    void entitySelectorRejectsInvalidSyntax() {
        Grammar<TrackedInput, EntitySelectorPackratGrammar.ParsedSelector> grammar =
                EntitySelectorPackratGrammar.createGrammar();

        assertNull(parseOnce(grammar, ""));
        assertNull(parseOnce(grammar, "@"));
        assertNull(parseOnce(grammar, "@z"));
        assertNull(parseOnce(grammar, "@efoo"));
        assertNull(parseOnce(grammar, "@e["));
        assertNull(parseOnce(grammar, "@e[,]"));
        assertNull(parseOnce(grammar, "@e[unknown=1]"));
        assertNull(parseOnce(grammar, "@e[limit=0]"));
        assertNull(parseOnce(grammar, "@e[limit=-2]"));
        assertNull(parseOnce(grammar, "@e[distance=-5]"));
        assertNull(parseOnce(grammar, "@e[distance=10..5]"));
        assertNull(parseOnce(grammar, "@e[distance=..]"));
        assertNull(parseOnce(grammar, "@e[level=-1]"));
        assertNull(parseOnce(grammar, "@e[sort=invalid]"));
        assertNull(parseOnce(grammar, "@e[gamemode=god]"));
        assertNull(parseOnce(grammar, "@e[nbt={unclosed]"));
        assertNull(parseOnce(grammar, "@e[type=pig] trailing"));
    }

    // =========================================================================
    // 4. NbtPathPackratGrammar Parsing & Root Integer Rejection
    // =========================================================================

    @Test
    void nbtPathParsingParityAndRootIntegerRejection() {
        Grammar<TrackedInput, CompiledPath> grammar = NbtPathPackratGrammar.createGrammar();

        List<String> parityPaths = List.of(
                "foo",
                "foo.bar.baz",
                "Items[0]",
                "Items[-1]",
                "Items[]",
                "Items[{id:\"minecraft:stone\",Count:1b}].tag.arr[0].x",
                "foo{a:1,b:2}.bar",
                "{root:1b}.nested[0]",
                "{}",
                "\"quoted.key\".sub",
                "'single quoted'.sub",
                "a.\"b.c\".d[0][1]",
                "[0].x",
                "a.0",
                "0.a",
                "\"0\""
        );
        for (String path : parityPaths) {
            assertEquals(CompiledPath.parse(path), parseOnce(grammar, path), "Parity mismatch for path: " + path);
        }

        // Pure signed integers at root MUST be rejected (disambiguates `data modify ... string <start> <end>`)
        assertNull(parseOnce(grammar, "0"));
        assertNull(parseOnce(grammar, "42"));
        assertNull(parseOnce(grammar, "-1"));
        assertNull(parseOnce(grammar, "-12345"));
        assertNull(parseOnce(grammar, "+5"));

        // Malformed paths & trailing garbage
        assertNull(parseOnce(grammar, ""));
        assertNull(parseOnce(grammar, ".foo"));
        assertNull(parseOnce(grammar, "foo."));
        assertNull(parseOnce(grammar, "foo..bar"));
        assertNull(parseOnce(grammar, "Items[0]foo"));
        assertNull(parseOnce(grammar, "Items[abc]"));
        assertNull(parseOnce(grammar, "Items[0"));
        assertNull(parseOnce(grammar, "foo{unclosed"));
        assertNull(parseOnce(grammar, "foo bar"));
    }

    // =========================================================================
    // 5. BlockStatePackratGrammar Parsing
    // =========================================================================

    @Test
    void blockStateParsingAndTrailingNbt() {
        Grammar<TrackedInput, BlockMatcher> matcherGrammar = BlockStatePackratGrammar.createGrammar();
        Grammar<TrackedInput, BlockStatePackratGrammar.ParsedBlockState> fullGrammar =
                BlockStatePackratGrammar.createBlockStateGrammar();

        assertEquals(BlockMatcher.parse("stone"), parseOnce(matcherGrammar, "stone"));
        assertEquals(BlockMatcher.parse("minecraft:oak_stairs[half=bottom,shape=straight,waterlogged=false,facing=north]"),
                parseOnce(matcherGrammar, "minecraft:oak_stairs[half=bottom,shape=straight,waterlogged=false,facing=north]"));
        assertEquals(BlockMatcher.parse("#minecraft:logs[axis=y]"),
                parseOnce(matcherGrammar, "#minecraft:logs[axis=y]"));
        assertEquals(BlockMatcher.parse("minecraft:stone[]"),
                parseOnce(matcherGrammar, "minecraft:stone[]"));

        // Trailing block-entity SNBT compound
        String withNbt = "minecraft:chest[facing=north]{Items:[{Slot:0b,id:\"minecraft:diamond\",Count:1b}]}";
        BlockStatePackratGrammar.ParsedBlockState parsedFull = parseOnce(fullGrammar, withNbt);
        assertNotNull(parsedFull);
        assertEquals(new BlockMatcher(ResourceId.of("minecraft", "chest"), false, Map.of("facing", "north")),
                parsedFull.matcher());
        assertEquals(NbtValue.parseSnbt("{Items:[{Slot:0b,id:\"minecraft:diamond\",Count:1b}]}"), parsedFull.nbt());

        // Block with direct trailing SNBT and no state brackets
        BlockStatePackratGrammar.ParsedBlockState nbtOnly = parseOnce(fullGrammar, "minecraft:oak_sign{is_waxed:1b}");
        assertNotNull(nbtOnly);
        assertTrue(nbtOnly.matcher().stateProps().isEmpty());
        assertEquals(NbtValue.parseSnbt("{is_waxed:1b}"), nbtOnly.nbt());

        // Invalid block states
        assertNull(parseOnce(matcherGrammar, ""));
        assertNull(parseOnce(matcherGrammar, "UPPER:stone"));
        assertNull(parseOnce(matcherGrammar, "minecraft:stone[facing=]"));
        assertNull(parseOnce(matcherGrammar, "minecraft:stone[=north]"));
        assertNull(parseOnce(matcherGrammar, "minecraft:stone[facing=north,]"));
        assertNull(parseOnce(matcherGrammar, "minecraft:stone[facing=north"));
        assertNull(parseOnce(matcherGrammar, "minecraft:stone{unclosed"));
        assertNull(parseOnce(matcherGrammar, "minecraft:stone trailing"));
    }

    // =========================================================================
    // 6. ScalarPackratGrammars & Unified Dictionary Composition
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
    void allSixGrammarsComposeIdempotentlyInSingleSharedDictionary() {
        Dictionary<TrackingStringReader> dict = new Dictionary<>();
        var snbt1 = SnbtPackratGrammar.install(dict);
        var coords1 = CoordsPackratGrammar.install(dict);
        var sel1 = EntitySelectorPackratGrammar.install(dict);
        var path1 = NbtPathPackratGrammar.install(dict);
        var block1 = BlockStatePackratGrammar.install(dict);
        var res1 = ScalarPackratGrammars.resourceId(dict, false);
        var resTag1 = ScalarPackratGrammars.resourceId(dict, true);
        var range1 = ScalarPackratGrammars.scoreRange(dict);
        var swiz1 = ScalarPackratGrammars.swizzle(dict);
        var op1 = ScalarPackratGrammars.scoreOp(dict);

        // Second installation into the same Dictionary must be completely idempotent
        assertSame(snbt1.compoundRule(), SnbtPackratGrammar.install(dict).compoundRule());
        assertSame(coords1.vec3Rule(), CoordsPackratGrammar.install(dict).vec3Rule());
        assertSame(sel1.selectorRule(), EntitySelectorPackratGrammar.install(dict).selectorRule());
        assertSame(path1.pathRule(), NbtPathPackratGrammar.install(dict).pathRule());
        assertSame(block1.blockMatcherRule(), BlockStatePackratGrammar.install(dict).blockMatcherRule());
        assertSame(res1, ScalarPackratGrammars.resourceId(dict, false));
        assertSame(resTag1, ScalarPackratGrammars.resourceId(dict, true));
        assertSame(range1, ScalarPackratGrammars.scoreRange(dict));
        assertSame(swiz1, ScalarPackratGrammars.swizzle(dict));
        assertSame(op1, ScalarPackratGrammars.scoreOp(dict));

        dict.checkAllBound();
        assertTrue(dict.ruleCount() > 20);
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
    void incrementalReuseRichEntitySelectorEditsTagOption() {
        String initial = "@e[type=armor_stand,distance=..10,scores={a=1..5,b=10},nbt={Custom:1b,Pos:[1d,2d,3d]},tag=boss]";
        String edited  = "@e[type=armor_stand,distance=..10,scores={a=1..5,b=10},nbt={Custom:1b,Pos:[1d,2d,3d]},tag=minion]";

        int bossIdx = initial.indexOf("boss");
        TextEdit edit = TextEdit.replace(bossIdx, bossIdx + "boss".length(), "minion");

        Grammar<TrackedInput, EntitySelectorPackratGrammar.ParsedSelector> grammar =
                EntitySelectorPackratGrammar.createGrammar();
        int optionRuleId = grammar.rules().getOrThrow(EntitySelectorPackratGrammar.SELECTOR_OPTION).ruleId();

        IncrementalSession<TrackedInput, EntitySelectorPackratGrammar.ParsedSelector> session =
                new IncrementalSession<>(grammar, true);

        ParseResult<EntitySelectorPackratGrammar.ParsedSelector> r0 =
                session.parseInitial(new TrackingStringReader(initial));
        assertTrue(r0.succeeded());
        assertEquals(SelectorPlan.parse(initial), r0.value().toSelectorPlan());

        ParseResult<EntitySelectorPackratGrammar.ParsedSelector> r1 = session.parseIncremental(
                new TrackingStringReader(edited),
                List.of(edit)
        );
        assertTrue(r1.succeeded());
        assertEquals(parseOnce(grammar, edited), r1.value());
        assertEquals(SelectorPlan.parse(edited), r1.value().toSelectorPlan());

        // Verify nbt, scores, type, distance options were all reused from previous memo table
        assertTrue(hasReusedNode(r1.trace(), optionRuleId, initial.indexOf("type=")), "type option must be reused");
        assertTrue(hasReusedNode(r1.trace(), optionRuleId, initial.indexOf("distance=")), "distance option must be reused");
        assertTrue(hasReusedNode(r1.trace(), optionRuleId, initial.indexOf("scores=")), "scores option must be reused");
        assertTrue(hasReusedNode(r1.trace(), optionRuleId, initial.indexOf("nbt=")), "nbt option must be reused");
        assertTrue(r1.stats().crossEditReuseHits() > 5,
                "Expected crossEditReuseHits > 5, got " + r1.stats());

        // Second edit: edit ONLY `1b` -> `2b` inside nested nbt={Custom:1b,Pos:[1d,2d,3d]}
        // Verifies sibling SNBT entry `Pos:[1d,2d,3d]` AND sibling selector options (type, distance, scores, tag) reuse!
        String editedNbt = edited.replace("Custom:1b", "Custom:2b");
        int oneBIdx = edited.indexOf("1b");
        ParseResult<EntitySelectorPackratGrammar.ParsedSelector> r2 = session.parseIncremental(
                new TrackingStringReader(editedNbt),
                List.of(TextEdit.replace(oneBIdx, oneBIdx + 1, "2"))
        );
        assertTrue(r2.succeeded());
        assertEquals(parseOnce(grammar, editedNbt), r2.value());
        int compoundEntryRuleId = grammar.rules().getOrThrow(SnbtPackratGrammar.SNBT_COMPOUND_ENTRY).ruleId();
        assertTrue(hasReusedNode(r2.trace(), compoundEntryRuleId, editedNbt.indexOf("Pos:")),
                "Nested SNBT sibling entry Pos:[1d,2d,3d] must be reused");
        assertTrue(hasReusedNode(r2.trace(), optionRuleId, editedNbt.indexOf("tag=minion")),
                "Trailing selector option tag=minion must shift and reuse");
        assertTrue(r2.stats().crossEditReuseHits() >= 7,
                "Expected >= 7 crossEditReuseHits on nested SNBT edit, got " + r2.stats());
    }

    @Test
    void incrementalReuseLongNbtPathEditsIndexSegment() {
        String initial = "Items[{id:\"minecraft:stone\",Count:1b}].tag.arr[0].x";
        String edited  = "Items[{id:\"minecraft:stone\",Count:1b}].tag.arr[42].x";

        int zeroIdx = initial.indexOf("[0]") + 1;
        TextEdit edit = TextEdit.replace(zeroIdx, zeroIdx + 1, "42");

        Grammar<TrackedInput, CompiledPath> grammar = NbtPathPackratGrammar.createGrammar();
        int fieldSegRuleId = grammar.rules().getOrThrow(NbtPathPackratGrammar.FIELD_SEGMENT).ruleId();
        int tailSegRuleId = grammar.rules().getOrThrow(NbtPathPackratGrammar.TAIL_SEGMENT).ruleId();

        IncrementalSession<TrackedInput, CompiledPath> session = new IncrementalSession<>(grammar, true);

        ParseResult<CompiledPath> r0 = session.parseInitial(new TrackingStringReader(initial));
        assertTrue(r0.succeeded());
        assertEquals(CompiledPath.parse(initial), r0.value());

        ParseResult<CompiledPath> r1 = session.parseIncremental(
                new TrackingStringReader(edited),
                List.of(edit)
        );
        assertTrue(r1.succeeded());
        assertEquals(CompiledPath.parse(edited), r1.value());
        assertEquals(parseOnce(grammar, edited), r1.value());

        // Prefix Items, compound filter [{id:"minecraft:stone",Count:1b}], .tag, .arr, AND shifted suffix .x reused!
        assertTrue(hasReusedNode(r1.trace(), fieldSegRuleId, 0), "Root field 'Items' must be reused");
        assertTrue(hasReusedNode(r1.trace(), tailSegRuleId, edited.indexOf("[{id:")),
                "Prefix compound filter [{id:\"minecraft:stone\",Count:1b}] must be reused");
        assertTrue(hasReusedNode(r1.trace(), tailSegRuleId, edited.indexOf(".tag")), ".tag must be reused");
        assertTrue(hasReusedNode(r1.trace(), tailSegRuleId, edited.indexOf(".arr")), ".arr must be reused");
        assertTrue(hasReusedNode(r1.trace(), tailSegRuleId, edited.indexOf(".x")),
                "Shifted suffix .x must be reused");
        assertTrue(r1.stats().crossEditReuseHits() >= 5,
                "Expected >= 5 crossEditReuseHits on NbtPath edit, got " + r1.stats());

        // Also edit inside the compound filter ("stone" -> "dirt") and verify Count:1b + suffix reuse!
        String editedFilter = edited.replace("minecraft:stone", "minecraft:dirt");
        int stoneIdx = edited.indexOf("stone");
        ParseResult<CompiledPath> r2 = session.parseIncremental(
                new TrackingStringReader(editedFilter),
                List.of(TextEdit.replace(stoneIdx, stoneIdx + "stone".length(), "dirt"))
        );
        assertTrue(r2.succeeded());
        assertEquals(CompiledPath.parse(editedFilter), r2.value());
        int compoundEntryRuleId = grammar.rules().getOrThrow(SnbtPackratGrammar.SNBT_COMPOUND_ENTRY).ruleId();
        assertTrue(hasReusedNode(r2.trace(), compoundEntryRuleId, editedFilter.indexOf("Count:1b")),
                "Sibling SNBT entry Count:1b inside list filter must be reused");
        assertTrue(hasReusedNode(r2.trace(), tailSegRuleId, editedFilter.indexOf(".x")),
                "Shifted suffix .x must still be reused");
    }

    @Test
    void incrementalReuseBlockStateEditsSingleProperty() {
        String initial = "minecraft:oak_stairs[half=bottom,shape=straight,waterlogged=false,facing=north]";
        String edited  = "minecraft:oak_stairs[half=bottom,shape=straight,waterlogged=false,facing=south]";

        int northIdx = initial.indexOf("north");
        TextEdit edit = TextEdit.replace(northIdx, northIdx + "north".length(), "south");

        Grammar<TrackedInput, BlockMatcher> grammar = BlockStatePackratGrammar.createGrammar();
        int blockIdRuleId = grammar.rules().getOrThrow(BlockStatePackratGrammar.BLOCK_ID).ruleId();
        int statePropRuleId = grammar.rules().getOrThrow(BlockStatePackratGrammar.STATE_PROPERTY).ruleId();
        int propKeyRuleId = grammar.rules().getOrThrow(BlockStatePackratGrammar.PROPERTY_KEY).ruleId();

        IncrementalSession<TrackedInput, BlockMatcher> session = new IncrementalSession<>(grammar, true);

        ParseResult<BlockMatcher> r0 = session.parseInitial(new TrackingStringReader(initial));
        assertTrue(r0.succeeded());
        assertEquals(BlockMatcher.parse(initial), r0.value());

        ParseResult<BlockMatcher> r1 = session.parseIncremental(
                new TrackingStringReader(edited),
                List.of(edit)
        );
        assertTrue(r1.succeeded());
        assertEquals(BlockMatcher.parse(edited), r1.value());
        assertEquals(parseOnce(grammar, edited), r1.value());

        // Block ID, all 3 untouched properties, AND the 'facing' key itself are reused!
        assertTrue(hasReusedNode(r1.trace(), blockIdRuleId, 0), "blockId must be reused");
        assertTrue(hasReusedNode(r1.trace(), statePropRuleId, edited.indexOf("half=bottom")), "half=bottom must be reused");
        assertTrue(hasReusedNode(r1.trace(), statePropRuleId, edited.indexOf("shape=straight")), "shape=straight must be reused");
        assertTrue(hasReusedNode(r1.trace(), statePropRuleId, edited.indexOf("waterlogged=false")), "waterlogged=false must be reused");
        assertTrue(hasReusedNode(r1.trace(), propKeyRuleId, edited.indexOf("facing")), "facing property key must be reused");
        assertTrue(r1.stats().crossEditReuseHits() >= 5,
                "Expected >= 5 crossEditReuseHits on BlockState edit, got " + r1.stats());

        // BlockState with trailing SNBT: editing a property shifts & reuses the entire SNBT compound!
        String full0 = "minecraft:chest[facing=north,waterlogged=false]{Items:[{Slot:0b,id:\"minecraft:diamond\",Count:1b}],CustomName:'\"Loot\"'}";
        String full1 = "minecraft:chest[facing=south,waterlogged=false]{Items:[{Slot:0b,id:\"minecraft:diamond\",Count:1b}],CustomName:'\"Loot\"'}";
        Grammar<TrackedInput, BlockStatePackratGrammar.ParsedBlockState> fullGrammar =
                BlockStatePackratGrammar.createBlockStateGrammar();
        int snbtCompoundRuleId = fullGrammar.rules().getOrThrow(SnbtPackratGrammar.SNBT_COMPOUND).ruleId();
        IncrementalSession<TrackedInput, BlockStatePackratGrammar.ParsedBlockState> fullSession =
                new IncrementalSession<>(fullGrammar, true);

        ParseResult<BlockStatePackratGrammar.ParsedBlockState> f0 =
                fullSession.parseInitial(new TrackingStringReader(full0));
        assertTrue(f0.succeeded());
        int nIdx = full0.indexOf("north");
        ParseResult<BlockStatePackratGrammar.ParsedBlockState> f1 = fullSession.parseIncremental(
                new TrackingStringReader(full1),
                List.of(TextEdit.replace(nIdx, nIdx + 5, "south"))
        );
        assertTrue(f1.succeeded());
        assertEquals(parseOnce(fullGrammar, full1), f1.value());
        assertTrue(hasReusedNode(f1.trace(), snbtCompoundRuleId, full1.indexOf("{Items:")),
                "Trailing SNBT compound must be reused when only a blockstate property changes");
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
    void incrementalValidToInvalidToValidTransitionsAcrossNbtPathAndSnbt() {
        // NbtPath: valid "abc" -> invalid root int "123" -> valid "123.x"
        Grammar<TrackedInput, CompiledPath> pathGrammar = NbtPathPackratGrammar.createGrammar();
        IncrementalSession<TrackedInput, CompiledPath> pathSession = new IncrementalSession<>(pathGrammar);

        ParseResult<CompiledPath> p0 = pathSession.parseInitial(new TrackingStringReader("abc"));
        assertTrue(p0.succeeded());
        assertEquals(CompiledPath.parse("abc"), p0.value());

        ParseResult<CompiledPath> p1 = pathSession.parseIncremental(
                new TrackingStringReader("123"),
                List.of(TextEdit.replace(0, 3, "123"))
        );
        assertFalse(p1.succeeded(), "Root integer '123' must fail incrementally");

        ParseResult<CompiledPath> p2 = pathSession.parseIncremental(
                new TrackingStringReader("123.x"),
                List.of(TextEdit.insert(3, ".x"))
        );
        assertTrue(p2.succeeded());
        assertEquals(CompiledPath.parse("123.x"), p2.value());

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
}
