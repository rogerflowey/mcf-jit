package com.mcfjit.frontend;

import com.mcfjit.frontend.TestBrigadierFixture.TestCompoundTag;
import com.mcfjit.frontend.TestBrigadierFixture.TestCoords;
import com.mcfjit.frontend.TestBrigadierFixture.TestEntityArg;
import com.mcfjit.frontend.TestBrigadierFixture.TestMcArgUnpacker;
import com.mcfjit.frontend.TestBrigadierFixture.TestNumTag;
import com.mcfjit.frontend.TestBrigadierFixture.TestSelector;
import com.mcfjit.frontend.TestBrigadierFixture.TestSource;
import com.mcfjit.frontend.TestBrigadierFixture.TestStrTag;
import com.mcfjit.frontend.template.ArgBinder;
import com.mcfjit.frontend.template.PolymorphicMacroCache;
import com.mcfjit.frontend.template.TemplateCommandParser;
import com.mcfjit.frontend.template.TemplateContextChain;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.ResultConsumer;
import com.mojang.brigadier.StringReader;
import com.mojang.brigadier.arguments.ArgumentType;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.builder.RequiredArgumentBuilder;
import com.mojang.brigadier.context.ContextChain;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit tests for Battle C3 Universal 3-Stage Factored Macro Pipeline:
 * <ol>
 *   <li>Stage 1: Single-structural-variable lock-free {@link PolymorphicMacroCache} with
 *       {@code DEFAULT_MAX_ENTRIES == 32} and zero-Map array overloads.</li>
 *   <li>Stage 2: Per-binder adaptive cache on {@link ArgBinder.SubTemplateArgBinder} —
 *       {@code $tp @e[tag=$(t),limit=1] ~$(dx) ~$(dy) ~$(dz)} parses selector ONCE across 100
 *       distinct {@code (dx, dy, dz)} triples!</li>
 *   <li>Stage 2: Monomorphic -&gt; 2-way Polymorphic -&gt; Megamorphic bypass after 64 misses.</li>
 *   <li>Stage 2: Permission-key isolation and mutable {@code Tag} defensive copy safety via
 *       {@link McArgUnpacker#safeCachedArgValue(Object)}.</li>
 * </ol>
 */
final class FactoredMacroPipelineTest {

    private static final ResultConsumer<TestSource> NOOP_CONSUMER = (ctx, success, result) -> {};

    /** Counting wrapper around {@link TestEntityArg} to prove exact selector parse counts. */
    private static final class CountingEntityArg implements ArgumentType<TestSelector> {
        final TestEntityArg delegate = new TestEntityArg();
        final AtomicInteger parseCalls = new AtomicInteger();

        @Override
        public TestSelector parse(StringReader reader) throws CommandSyntaxException {
            parseCalls.incrementAndGet();
            return delegate.parse(reader);
        }
    }

    /** Counting mutable-compound argument type simulating partial SNBT `{k:$(v)}` parsed by SubTemplateArgBinder. */
    private static final class CountingMutableSnbtArg implements ArgumentType<TestCompoundTag> {
        final AtomicInteger parseCalls = new AtomicInteger();

        @Override
        public TestCompoundTag parse(StringReader reader) throws CommandSyntaxException {
            parseCalls.incrementAndGet();
            String raw = reader.getRemaining();
            reader.setCursor(reader.getTotalLength());
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("raw", raw);
            return new TestCompoundTag(m);
        }
    }

    @Test
    void stage1SingleVarPolymorphicCacheSupports32EntriesLockFreeAndArrayOverload() throws CommandSyntaxException {
        assertEquals(32, PolymorphicMacroCache.DEFAULT_MAX_ENTRIES);

        CommandDispatcher<TestSource> disp = new CommandDispatcher<>();
        for (int i = 0; i < 36; i++) {
            final int id = i;
            disp.register(LiteralArgumentBuilder.<TestSource>literal("cmd")
                    .then(LiteralArgumentBuilder.<TestSource>literal("op" + i)
                            .then(RequiredArgumentBuilder.<TestSource, Integer>argument("val", IntegerArgumentType.integer())
                                    .executes(ctx -> {
                                        int v = IntegerArgumentType.getInteger(ctx, "val");
                                        ctx.getSource().log.add("op" + id + "=" + v);
                                        return v;
                                    }))));
        }

        TestMcArgUnpacker unpacker = new TestMcArgUnpacker();
        TemplateCommandParser parser = new TemplateCommandParser();
        TestSource src = new TestSource("runner", new ArrayList<>());

        PolymorphicMacroCache<TestSource> poly = PolymorphicMacroCache
                .createAuto(disp, "cmd $(op) $(val)", src, unpacker, parser, PolymorphicMacroCache.DEFAULT_MAX_ENTRIES)
                .orElseThrow();
        assertTrue(poly.isSingleStructuralVariable());
        assertEquals(List.of("op"), poly.structuralVariables());
        assertEquals(32, poly.maxEntries());

        List<String> fnParams = List.of("op", "val");

        // Populate all 32 entries via array-based zero-Map overload
        for (int i = 0; i < 32; i++) {
            Object[] args = new Object[]{"op" + i, i * 10};
            ContextChain<TestSource> chain = poly.instantiate(src, args, fnParams, unpacker, "GM");
            assertNotNull(chain);
            assertEquals(i * 10, chain.executeAll(src, NOOP_CONSUMER));
        }
        assertEquals(32, poly.size());
        assertEquals(0, poly.hits());
        assertEquals(32, poly.misses());

        // Re-query all 32 entries with DIFFERENT `val` -> 100% lock-free snapshot hits, ZERO new misses!
        for (int i = 0; i < 32; i++) {
            Object[] args = new Object[]{"op" + i, i * 100 + 7};
            ContextChain<TestSource> chain = poly.instantiate(src, args, fnParams, unpacker, "GM");
            assertNotNull(chain);
            assertEquals(i * 100 + 7, chain.executeAll(src, NOOP_CONSUMER));
        }
        assertEquals(32, poly.size());
        assertEquals(32, poly.hits());
        assertEquals(32, poly.misses());

        // 33rd entry evicts oldest, keeping size strictly bounded at 32
        ContextChain<TestSource> c33 = poly.instantiate(src, new Object[]{"op32", 999}, fnParams, unpacker, "GM");
        assertNotNull(c33);
        assertEquals(999, c33.executeAll(src, NOOP_CONSUMER));
        assertEquals(32, poly.size());
        assertEquals(33, poly.misses());

        // Different permission key MUST NOT hit GM entry
        ContextChain<TestSource> cUser = poly.instantiate(src, new Object[]{"op32", 123}, fnParams, unpacker, "USER");
        assertNotNull(cUser);
        assertEquals(123, cUser.executeAll(src, NOOP_CONSUMER));
        assertEquals(34, poly.misses());
    }

    private static class DelegatingUnpacker implements McArgUnpacker {
        final TestMcArgUnpacker delegate = new TestMcArgUnpacker();

        @Override public ArgSpanKind classifyArgumentType(ArgumentType<?> type) { return delegate.classifyArgumentType(type); }
        @Override public com.mcfjit.ir.model.CoordExpr unpackCoordinates(Object argValue) { return delegate.unpackCoordinates(argValue); }
        @Override public com.mcfjit.ir.model.RotExpr unpackRotation(Object argValue) { return delegate.unpackRotation(argValue); }
        @Override public com.mcfjit.ir.model.SelectorPlan unpackEntitySelector(Object argValue) { return delegate.unpackEntitySelector(argValue); }
        @Override public com.mcfjit.ir.model.ScoreHolder unpackScoreHolders(Object argValue) { return delegate.unpackScoreHolders(argValue); }
        @Override public com.mcfjit.ir.model.ScoreRange unpackIntRange(Object argValue) { return delegate.unpackIntRange(argValue); }
        @Override public com.mcfjit.ir.model.NbtValue unpackNbtTag(Object argValue) { return delegate.unpackNbtTag(argValue); }
        @Override public com.mcfjit.ir.model.CompiledPath unpackNbtPath(Object argValue) { return delegate.unpackNbtPath(argValue); }
        @Override public com.mcfjit.ir.model.BlockMatcher unpackBlockMatcher(Object argValue) { return delegate.unpackBlockMatcher(argValue); }
        @Override public com.mcfjit.ir.model.ResourceId unpackResourceId(Object argValue) { return delegate.unpackResourceId(argValue); }
        @Override public int unpackSwizzle(Object argValue) { return delegate.unpackSwizzle(argValue); }
        @Override public com.mcfjit.ir.model.ScoreArithKind unpackScoreOp(Object argValue) { return delegate.unpackScoreOp(argValue); }
        @Override public PredicatePayload unpackPredicateToJson(Object argValue) { return delegate.unpackPredicateToJson(argValue); }
        @Override public Object makeVec3Coordinates(double x, boolean rx, double y, boolean ry, double z, boolean rz, boolean local) {
            return delegate.makeVec3Coordinates(x, rx, y, ry, z, rz, local);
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

    @Test
    void stage2FactoredPerBinderCacheParsesSelectorOnceAcross100DistinctCoordTriples() throws CommandSyntaxException {
        CountingEntityArg countingSel = new CountingEntityArg();
        TestBrigadierFixture.TestCoordsArg countingCoords = new TestBrigadierFixture.TestCoordsArg();

        CommandDispatcher<TestSource> disp = new CommandDispatcher<>();
        disp.register(LiteralArgumentBuilder.<TestSource>literal("tp")
                .then(RequiredArgumentBuilder.<TestSource, TestSelector>argument("targets", countingSel)
                        .then(RequiredArgumentBuilder.<TestSource, TestCoords>argument("location", countingCoords)
                                .executes(ctx -> {
                                    TestSelector s = ctx.getArgument("targets", TestSelector.class);
                                    TestCoords c = ctx.getArgument("location", TestCoords.class);
                                    ctx.getSource().log.add(s.plan().rawSelector() + "@" + c.x() + "," + c.y() + "," + c.z());
                                    return 1;
                                }))));

        DelegatingUnpacker unpacker = new DelegatingUnpacker() {
            @Override
            public ArgSpanKind classifyArgumentType(ArgumentType<?> type) {
                if (type == countingSel) return ArgSpanKind.ENTITY_SELECTOR;
                if (type == countingCoords) return ArgSpanKind.VEC3_OR_BLOCKPOS;
                return super.classifyArgumentType(type);
            }
        };

        TemplateCommandParser parser = new TemplateCommandParser();
        List<String> log = new ArrayList<>();
        TestSource src = new TestSource("runner", log);

        // Parse `$tp @e[tag=$(t),limit=1] ~$(dx) ~$(dy) ~$(dz)`
        TemplateContextChain<TestSource> tc = parser.parse(
                disp, "tp @e[tag=$(t),limit=1] ~$(dx) ~$(dy) ~$(dz)", src, unpacker
        ).orElseThrow();

        assertTrue(tc.hasSubTemplateBinders());
        assertFalse(tc.isPureZeroParse());

        ArgBinder<TestSource> selBinder = tc.executableStage().dynamicBinder("targets");
        ArgBinder<TestSource> locBinder = tc.executableStage().dynamicBinder("location");
        assertInstanceOf(ArgBinder.SubTemplateArgBinder.class, selBinder);
        assertInstanceOf(ArgBinder.Vec3CoordsBinder.class, locBinder);

        ArgBinder.SubTemplateArgBinder<TestSource> subSel = (ArgBinder.SubTemplateArgBinder<TestSource>) selBinder;
        int selParsesBefore = countingSel.parseCalls.get();
        int coordParsesBefore = countingCoords.parseCalls.get();

        // Execute 100 times with the SAME tag "boss" and 100 DISTINCT (dx, dy, dz) triples!
        for (int i = 0; i < 100; i++) {
            ContextChain<TestSource> live = tc.instantiate(src, Map.of(
                    "t", new TestStrTag("boss"),
                    "dx", new TestNumTag(i * 0.5),
                    "dy", new TestNumTag(i * 1.0),
                    "dz", new TestNumTag(-i * 0.25)
            ), unpacker);
            assertNotNull(live);
            assertEquals(1, live.executeAll(src, NOOP_CONSUMER));
        }

        // Selector parsed EXACTLY ONCE (1 miss + 99 monomorphic hits), coords parsed ZERO times!
        assertEquals(1, countingSel.parseCalls.get() - selParsesBefore,
                "Selector SubTemplateArgBinder must parse ONCE across 100 distinct (dx,dy,dz) triples");
        assertEquals(0, countingCoords.parseCalls.get() - coordParsesBefore,
                "Class 1 Vec3CoordsBinder must never re-parse numeric coordinates");
        assertEquals(100, unpacker.delegate.makeVec3Calls.get());
        assertEquals(ArgBinder.SubTemplateArgBinder.STATE_MONO, subSel.cacheState());
        assertEquals(99, subSel.cacheHits());
        assertEquals(1, subSel.cacheMisses());
        assertEquals("@e[tag=boss,limit=1]@49.5,99.0,-24.75", log.get(99));

        // Verify pure zero-parse helper on a pure Class 1 command
        TemplateContextChain<TestSource> pureTc = parser.parse(
                disp, "tp @s ~$(dx) ~$(dy) ~$(dz)", src, unpacker
        ).orElseThrow();
        assertFalse(pureTc.hasSubTemplateBinders());
        assertTrue(pureTc.isPureZeroParse());
    }

    @Test
    void stage2PerBinderCachePromotesMonoToPolyThenMegamorphicBypassAndRespectsPermissions() throws CommandSyntaxException {
        CountingEntityArg countingSel = new CountingEntityArg();
        CommandDispatcher<TestSource> disp = new CommandDispatcher<>();
        disp.register(LiteralArgumentBuilder.<TestSource>literal("ping")
                .then(RequiredArgumentBuilder.<TestSource, TestSelector>argument("targets", countingSel)
                        .executes(ctx -> 1)));

        DelegatingUnpacker permAwareUnpacker = new DelegatingUnpacker() {
            @Override
            public ArgSpanKind classifyArgumentType(ArgumentType<?> type) {
                return type == countingSel ? ArgSpanKind.ENTITY_SELECTOR : super.classifyArgumentType(type);
            }

            @Override
            public Object permissionCacheKey(Object source) {
                return source instanceof TestSource ts ? ts.name : null;
            }
        };

        TemplateCommandParser parser = new TemplateCommandParser();
        TestSource opSrc = new TestSource("OP", new ArrayList<>());
        TestSource userSrc = new TestSource("USER", new ArrayList<>());

        TemplateContextChain<TestSource> tc = parser.parse(
                disp, "ping @e[tag=$(t)]", opSrc, permAwareUnpacker
        ).orElseThrow();
        ArgBinder.SubTemplateArgBinder<TestSource> binder =
                (ArgBinder.SubTemplateArgBinder<TestSource>) tc.executableStage().dynamicBinder("targets");

        int parsesBase = countingSel.parseCalls.get();

        // 1. Monomorphic hit for OP
        assertNotNull(tc.instantiate(opSrc, Map.of("t", "alpha"), permAwareUnpacker));
        assertNotNull(tc.instantiate(opSrc, Map.of("t", "alpha"), permAwareUnpacker));
        assertEquals(1, countingSel.parseCalls.get() - parsesBase);
        assertEquals(ArgBinder.SubTemplateArgBinder.STATE_MONO, binder.cacheState());

        // 2. Permission isolation: USER with SAME "alpha" MUST miss and promote to POLY!
        assertNotNull(tc.instantiate(userSrc, Map.of("t", "alpha"), permAwareUnpacker));
        assertEquals(2, countingSel.parseCalls.get() - parsesBase);
        assertEquals(ArgBinder.SubTemplateArgBinder.STATE_POLY, binder.cacheState());

        // Both OP:"alpha" and USER:"alpha" now hit cleanly!
        assertNotNull(tc.instantiate(opSrc, Map.of("t", "alpha"), permAwareUnpacker));
        assertNotNull(tc.instantiate(userSrc, Map.of("t", "alpha"), permAwareUnpacker));
        assertEquals(2, countingSel.parseCalls.get() - parsesBase);

        // 3. Polymorphic 8 distinct tags repeated 5x -> only 8 new parses!
        for (int round = 0; round < 5; round++) {
            for (int k = 0; k < 8; k++) {
                assertNotNull(tc.instantiate(opSrc, Map.of("t", "poly_" + k), permAwareUnpacker));
            }
        }
        assertEquals(ArgBinder.SubTemplateArgBinder.STATE_POLY, binder.cacheState());
        assertFalse(binder.isMegamorphic());

        // 4. Megamorphic stream: 200 unique tags -> trips megamorphic bypass and still succeeds!
        for (int i = 0; i < 200; i++) {
            ContextChain<TestSource> live = tc.instantiate(opSrc, Map.of("t", "mega_" + i), permAwareUnpacker);
            assertNotNull(live);
            assertEquals(1, live.executeAll(opSrc, NOOP_CONSUMER));
        }
        assertTrue(binder.isMegamorphic(), "High-cardinality stream must trip per-binder megamorphic bypass");
        assertEquals(ArgBinder.SubTemplateArgBinder.STATE_MEGAMORPHIC, binder.cacheState());

        // Post-megamorphic calls bypass cache and parse directly without throwing
        int parsesBeforeDirect = countingSel.parseCalls.get();
        assertNotNull(tc.instantiate(opSrc, Map.of("t", "mega_after"), permAwareUnpacker));
        assertNotNull(tc.instantiate(opSrc, Map.of("t", "mega_after"), permAwareUnpacker));
        assertEquals(2, countingSel.parseCalls.get() - parsesBeforeDirect,
                "Megamorphic binder must bypass cache directly");
    }

    @Test
    void stage2MutableTagCopySafetyPreventsSharedCacheCorruption() throws CommandSyntaxException {
        CountingMutableSnbtArg snbtArg = new CountingMutableSnbtArg();
        CommandDispatcher<TestSource> disp = new CommandDispatcher<>();
        List<TestCompoundTag> received = new ArrayList<>();
        disp.register(LiteralArgumentBuilder.<TestSource>literal("merge_partial")
                .then(RequiredArgumentBuilder.<TestSource, TestCompoundTag>argument("nbt", snbtArg)
                        .executes(ctx -> {
                            TestCompoundTag tag = ctx.getArgument("nbt", TestCompoundTag.class);
                            received.add(tag);
                            // Simulate a command mutating the returned Tag in place!
                            tag.entries.put("corrupted", "YES");
                            return 1;
                        })));

        DelegatingUnpacker safeCopyUnpacker = new DelegatingUnpacker() {
            @Override
            public ArgSpanKind classifyArgumentType(ArgumentType<?> type) {
                return type == snbtArg ? ArgSpanKind.COMPOUND_OR_NBT : super.classifyArgumentType(type);
            }

            @Override
            public Object safeCachedArgValue(Object parsed) {
                if (parsed instanceof TestCompoundTag ct) {
                    return ct.copy();
                }
                return parsed;
            }
        };

        TemplateCommandParser parser = new TemplateCommandParser();
        TestSource src = new TestSource("runner", new ArrayList<>());
        TemplateContextChain<TestSource> tc = parser.parse(
                disp, "merge_partial {a:$(v)}", src, safeCopyUnpacker
        ).orElseThrow();
        assertInstanceOf(ArgBinder.SubTemplateArgBinder.class, tc.executableStage().dynamicBinder("nbt"));

        int parsesBefore = snbtArg.parseCalls.get();

        // Call 1 (miss): mutates returned TestCompoundTag in place
        ContextChain<TestSource> c1 = tc.instantiate(src, Map.of("v", 42), safeCopyUnpacker);
        assertNotNull(c1);
        c1.executeAll(src, NOOP_CONSUMER);

        // Call 2 (cache HIT!): must receive a FRESH copy WITHOUT "corrupted" key!
        ContextChain<TestSource> c2 = tc.instantiate(src, Map.of("v", 42), safeCopyUnpacker);
        assertNotNull(c2);
        c2.executeAll(src, NOOP_CONSUMER);

        assertEquals(1, snbtArg.parseCalls.get() - parsesBefore, "Cached partial SNBT should parse once");
        assertEquals(2, received.size());
        assertNotSame(received.get(0), received.get(1), "Each caller must get an independent defensive copy");
        // Verify before call 2's mutation by instantiating a 3rd time without running the mutating command
        ContextChain<TestSource> c3 = tc.instantiate(src, Map.of("v", 42), safeCopyUnpacker);
        TestCompoundTag clean = c3.getTopContext().getArgument("nbt", TestCompoundTag.class);
        assertFalse(clean.entries.containsKey("corrupted"),
                "Cached Tag must NEVER be corrupted by prior caller mutation!");
        assertEquals("{a:42}", clean.entries.get("raw"));
    }

    @Test
    void stage2BoundTemplateIndexedBindHitsPerBinderCacheAndLockFreePolyIndexed() throws CommandSyntaxException {
        CountingEntityArg countingSel = new CountingEntityArg();
        TestBrigadierFixture.TestCoordsArg countingCoords = new TestBrigadierFixture.TestCoordsArg();

        CommandDispatcher<TestSource> disp = new CommandDispatcher<>();
        disp.register(LiteralArgumentBuilder.<TestSource>literal("tp")
                .then(RequiredArgumentBuilder.<TestSource, TestSelector>argument("targets", countingSel)
                        .then(RequiredArgumentBuilder.<TestSource, TestCoords>argument("location", countingCoords)
                                .executes(ctx -> {
                                    TestSelector s = ctx.getArgument("targets", TestSelector.class);
                                    TestCoords c = ctx.getArgument("location", TestCoords.class);
                                    ctx.getSource().log.add(s.plan().rawSelector() + "@" + c.x() + "," + c.y() + "," + c.z());
                                    return 1;
                                }))));
        disp.register(LiteralArgumentBuilder.<TestSource>literal("mode")
                .then(LiteralArgumentBuilder.<TestSource>literal("fast")
                        .then(RequiredArgumentBuilder.<TestSource, Integer>argument("v", IntegerArgumentType.integer())
                                .executes(ctx -> IntegerArgumentType.getInteger(ctx, "v"))))
                .then(LiteralArgumentBuilder.<TestSource>literal("slow")
                        .then(RequiredArgumentBuilder.<TestSource, Integer>argument("v", IntegerArgumentType.integer())
                                .executes(ctx -> IntegerArgumentType.getInteger(ctx, "v") * 2))));

        DelegatingUnpacker unpacker = new DelegatingUnpacker() {
            @Override
            public ArgSpanKind classifyArgumentType(ArgumentType<?> type) {
                if (type == countingSel) return ArgSpanKind.ENTITY_SELECTOR;
                if (type == countingCoords) return ArgSpanKind.VEC3_OR_BLOCKPOS;
                return super.classifyArgumentType(type);
            }
        };

        TemplateCommandParser parser = new TemplateCommandParser();
        List<String> log = new ArrayList<>();
        TestSource src = new TestSource("runner", log);

        // 1. Layer-3 BoundTemplate.instantiateLeafContext hits Stage 2 SubTemplateArgBinder cache!
        TemplateContextChain<TestSource> tc = parser.parse(
                disp, "tp @e[tag=$(t),limit=1] ~$(dx) ~$(dy) ~$(dz)", src, unpacker
        ).orElseThrow();
        List<String> fnParams = List.of("t", "dx", "dy", "dz");
        TemplateContextChain.BoundTemplate<TestSource> bound = tc.bindToParams(fnParams);

        int parsesBefore = countingSel.parseCalls.get();
        for (int i = 0; i < 100; i++) {
            var leafCtx = bound.instantiateLeafContext(
                    src, new Object[]{new TestStrTag("boss"), i * 0.5, i * 1.0, -i * 0.25}, unpacker);
            assertNotNull(leafCtx);
            assertEquals(1, tc.executableStage().command().run(leafCtx));
        }
        assertEquals(1, countingSel.parseCalls.get() - parsesBefore,
                "BoundTemplate.instantiateLeafContext MUST parse selector ONCE across 100 coord triples");
        assertEquals("@e[tag=boss,limit=1]@49.5,99.0,-24.75", log.get(99));

        // 2. Stage 1 PolymorphicMacroCache.lookupOrSpecializeChainIndexed lock-free hit path!
        PolymorphicMacroCache<TestSource> poly = PolymorphicMacroCache.createAuto(
                disp, "mode $(m) $(v)", src, unpacker
        ).orElseThrow();
        assertTrue(poly.isSingleStructuralVariable());
        List<String> mParams = List.of("m", "v");
        int[] slots = poly.resolveStructuralParamSlots(mParams);
        for (int i = 0; i < 40; i++) {
            TemplateContextChain<TestSource> spec = poly.lookupOrSpecializeChainIndexed(
                    new Object[]{i % 2 == 0 ? "fast" : "slow", i}, slots, src, unpacker, "GM");
            assertNotNull(spec);
        }
        assertEquals(2, poly.misses());
        assertEquals(38, poly.hits());
    }
}
