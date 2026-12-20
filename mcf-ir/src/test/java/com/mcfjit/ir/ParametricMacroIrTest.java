package com.mcfjit.ir;

import com.mcfjit.ir.analysis.EffectAnalyzer;
import com.mcfjit.ir.analysis.EffectSummary;
import com.mcfjit.ir.analysis.ScoreEffect;
import com.mcfjit.ir.model.*;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Layer-1 &amp; Layer-2 IR model tests for parametric {@link CompiledPath},
 * {@link ResourceIdTemplate}, dynamic {@link ScoreSlot}, and {@link Callee.DynamicTarget}.
 */
class ParametricMacroIrTest {

    @Test
    void compiledPathDynamicFieldKeyAndIndexAndInjectionGuards() {
        CompiledPath p = CompiledPath.tryParseTemplate("data.$(key).items[$(idx)]");
        assertNotNull(p);
        assertTrue(p.hasDynamicSegments());
        assertEquals("data", p.topKey());
        assertEquals(List.of("key", "idx"), p.referencedMacroVars());
        assertEquals(4, p.segments().size());

        // Dynamic segment at index 0 must report wildcard topKey "*"
        CompiledPath dynRoot = CompiledPath.tryParseTemplate("$(root).hp");
        assertNotNull(dynRoot);
        assertTrue(dynRoot.hasDynamicSegments());
        assertEquals("*", dynRoot.topKey());

        // Valid unquoted resolution
        List<String> params = List.of("key", "idx");
        CompiledPath.PathSegment.DynamicFieldKey dfk =
                assertInstanceOf(CompiledPath.PathSegment.DynamicFieldKey.class, p.segments().get(1));
        CompiledPath.PathSegment.DynamicIndex di =
                assertInstanceOf(CompiledPath.PathSegment.DynamicIndex.class, p.segments().get(3));

        assertEquals("player_42", dfk.resolveStrict(new Object[]{"player_42", 3}, params, String::valueOf));
        assertEquals(3, di.resolveStrict(new Object[]{"player_42", 3}, params, String::valueOf));
        assertEquals(-1, di.resolveStrict(new Object[]{"player_42", "-1"}, params, String::valueOf));

        // Unquoted field key injection guards: EVERY path meta-character must fail closed (return null)!
        for (String malicious : List.of(
                "a.b", "a[0]", "a]b", "a{x:1}", "a}b", "a\"b", "a'b",
                "a b", "a\tb", "a\nb", "a\0b", "")) {
            assertNull(dfk.resolveStrict(new Object[]{malicious, 0}, params, String::valueOf),
                    "Unquoted DynamicFieldKey must reject meta-char value: " + malicious);
        }

        // DynamicIndex injection guards: non-integers and bracket breakouts must fail closed!
        for (String badIdx : List.of("0].evil", "1 2", "abc", "", "1.5", "0\n1", "+1")) {
            assertNull(di.resolveStrict(new Object[]{"ok", badIdx}, params, String::valueOf),
                    "DynamicIndex must reject non-integer value: " + badIdx);
        }

        // Quoted DynamicFieldKey allows dots/brackets/spaces as literal key chars, but rejects quote/escape/newline
        CompiledPath quoted = CompiledPath.tryParseTemplate("map.\"$(k)\"");
        assertNotNull(quoted);
        CompiledPath.PathSegment.DynamicFieldKey qfk =
                assertInstanceOf(CompiledPath.PathSegment.DynamicFieldKey.class, quoted.segments().get(1));
        assertTrue(qfk.quoted());
        assertEquals("foo.bar[0] baz", qfk.resolveStrict(new Object[]{"foo.bar[0] baz"}, List.of("k"), String::valueOf));
        for (String badQuoted : List.of("a\"b", "a\\b", "a\nb", "a\rb", "a\0b")) {
            assertNull(qfk.resolveStrict(new Object[]{badQuoted}, List.of("k"), String::valueOf),
                    "Double-quoted DynamicFieldKey must reject: " + badQuoted);
        }

        // Fallback expansion reproduces exact Vanilla macro textual substitution
        assertEquals("data.a.b.items[0]",
                p.expandRawPathForFallback(new Object[]{"a.b", 0}, params, String::valueOf));
    }

    @Test
    void compiledPathCompositeDynamicFieldKey() {
        CompiledPath p = CompiledPath.tryParseTemplate("cache.slot_$(ns)_$(id)");
        assertNotNull(p);
        assertTrue(p.hasDynamicSegments());
        assertEquals(List.of("ns", "id"), p.referencedMacroVars());
        CompiledPath.PathSegment.DynamicFieldKey dfk =
                assertInstanceOf(CompiledPath.PathSegment.DynamicFieldKey.class, p.segments().get(1));
        assertEquals("slot_alpha_99",
                dfk.resolveStrict(new Object[]{"alpha", 99}, List.of("ns", "id"), String::valueOf));
        // Injection inside either variable must fail closed
        assertNull(dfk.resolveStrict(new Object[]{"a.b", 99}, List.of("ns", "id"), String::valueOf));
        assertNull(dfk.resolveStrict(new Object[]{"alpha", "9.9"}, List.of("ns", "id"), String::valueOf));
    }

    @Test
    void resourceIdTemplateStrictValidationAndInjectionGuards() {
        ResourceIdTemplate fnTpl = ResourceIdTemplate.tryParse("mypack:frames/$(frame)");
        assertNotNull(fnTpl);
        assertFalse(fnTpl.isTag());
        assertEquals(List.of("frame"), fnTpl.varNames());

        int[] slots = fnTpl.resolveParamSlots(List.of("other", "frame"));
        assertArrayEquals(new int[]{1}, slots);

        ResourceIdTemplate.ResolvedTarget ok = fnTpl.resolveStrictTarget(
                new Object[]{"unused", "frame_105"}, slots, List.of("other", "frame"), String::valueOf);
        assertNotNull(ok);
        assertFalse(ok.isTag());
        assertEquals("mypack:frames/frame_105", ok.resourceId());

        // Dynamic tag template
        ResourceIdTemplate tagTpl = ResourceIdTemplate.tryParse("#mypack:$(tag)");
        assertNotNull(tagTpl);
        assertTrue(tagTpl.isTag());
        ResourceIdTemplate.ResolvedTarget tagOk = tagTpl.resolveStrictTarget(
                new Object[]{"tick_group"}, new int[]{0}, List.of("tag"), String::valueOf);
        assertNotNull(tagOk);
        assertTrue(tagOk.isTag());
        assertEquals("mypack:tick_group", tagOk.resourceId());

        // Empty path after colon ("mypack:") must fail closed
        ResourceIdTemplate barePathTpl = ResourceIdTemplate.tryParse("mypack:$(frame)");
        assertNotNull(barePathTpl);
        assertNull(barePathTpl.resolveStrictTarget(
                new Object[]{""}, new int[]{0}, List.of("frame"), String::valueOf));

        // Injection guards: spaces, extra arguments, newlines, uppercase, control chars, double # must fail closed!
        for (String evil : List.of(
                "f1 with storage demo:s x",
                "f1\nsay pwn",
                "f1\r\nsay pwn",
                "f1 {x:1}",
                "UpperCase",
                "a:b",
                "#nested",
                "f1\0")) {
            assertNull(fnTpl.resolveStrictTarget(
                    new Object[]{"unused", evil}, slots, List.of("other", "frame"), String::valueOf),
                    "ResourceIdTemplate must reject injected target: " + evil);
        }
    }

    @Test
    void dynamicObjectiveScoreSlotNeverPromotesAsDummyAndAliasesAllObjectives() {
        ScoreSlot dyn = ScoreSlot.dynamicObjective(new ScoreHolder.MacroHolder("h"), "obj");
        assertTrue(dyn.hasDynamicObjective());
        assertFalse(dyn.isDummy(), "Dynamic objective ScoreSlot must never be treated as promotable dummy local");

        EffectAnalyzer analyzer = new EffectAnalyzer(new IrPack(java.util.Map.of(), java.util.Map.of(), java.util.Map.of(), java.util.Map.of()));
        IrOp.WriteState writeOp = new IrOp.WriteState(
                new StateLoc.Score(dyn), new Expr.Const(10, ValueType.INT), true, 1);
        EffectSummary writeEff = analyzer.analyzeOp(writeOp);
        assertEquals(ScoreEffect.ALL, writeEff.scores(),
                "Dynamic objective write must conservatively alias all objectives");

        IrOp.Return readOp = new IrOp.Return(
                new Expr.Load(new StateLoc.Score(dyn), ValueType.INT), false, false, 2);
        EffectSummary readEff = analyzer.analyzeOp(readOp);
        assertEquals(ScoreEffect.READ_ALL, readEff.scores(),
                "Dynamic objective read must conservatively read all objectives");
    }
}
