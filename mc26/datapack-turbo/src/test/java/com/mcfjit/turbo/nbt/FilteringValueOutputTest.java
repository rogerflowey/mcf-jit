package com.mcfjit.turbo.nbt;

import com.mcfjit.turbo.TurboConfig;
import com.mcfjit.turbo.TurboStats;
import com.mojang.datafixers.util.Pair;
import com.mojang.serialization.*;
import com.mojang.serialization.codecs.RecordCodecBuilder;
import net.minecraft.SharedConstants;
import net.minecraft.commands.arguments.NbtPathArgument;
import net.minecraft.nbt.*;
import net.minecraft.server.Bootstrap;
import net.minecraft.util.ProblemReporter;
import net.minecraft.world.level.storage.TagValueOutput;
import net.minecraft.world.level.storage.ValueOutput;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Comprehensive unit tests for {@link FilteringValueOutput}, {@link NoOpValueOutput},
 * and {@link EntityNbtFilterBridge}.
 */
class FilteringValueOutputTest {

    @BeforeAll
    static void initBootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    // -------------------------------------------------------------------------
    // Helpers: Counting Codec wrapper & simulated entity writer
    // -------------------------------------------------------------------------

    private static <A> Codec<A> countingCodec(Codec<A> delegate, AtomicInteger encodeCalls) {
        return new Codec<>() {
            @Override
            public <T> DataResult<T> encode(A input, DynamicOps<T> ops, T prefix) {
                encodeCalls.incrementAndGet();
                return delegate.encode(input, ops, prefix);
            }

            @Override
            public <T> DataResult<Pair<A, T>> decode(DynamicOps<T> ops, T input) {
                return delegate.decode(ops, input);
            }
        };
    }

    private record VillagerDataStub(String profession, String type, int level) {
        static final Codec<VillagerDataStub> CODEC = RecordCodecBuilder.create(inst -> inst.group(
                Codec.STRING.fieldOf("profession").forGetter(VillagerDataStub::profession),
                Codec.STRING.fieldOf("type").forGetter(VillagerDataStub::type),
                Codec.INT.fieldOf("level").forGetter(VillagerDataStub::level)
        ).apply(inst, VillagerDataStub::new));
    }

    private record OfferStub(String buy, String sell, int uses) {
        static final Codec<OfferStub> CODEC = RecordCodecBuilder.create(inst -> inst.group(
                Codec.STRING.fieldOf("buy").forGetter(OfferStub::buy),
                Codec.STRING.fieldOf("sell").forGetter(OfferStub::sell),
                Codec.INT.fieldOf("uses").forGetter(OfferStub::uses)
        ).apply(inst, OfferStub::new));
    }

    private record TripleRecord(String alpha, int beta, boolean gamma) {
        static final MapCodec<TripleRecord> MAP_CODEC = RecordCodecBuilder.mapCodec(inst -> inst.group(
                Codec.STRING.fieldOf("alpha").forGetter(TripleRecord::alpha),
                Codec.INT.fieldOf("beta").forGetter(TripleRecord::beta),
                Codec.BOOL.fieldOf("gamma").forGetter(TripleRecord::gamma)
        ).apply(inst, TripleRecord::new));
    }

    private static final class CodecCounters {
        final AtomicInteger pos = new AtomicInteger();
        final AtomicInteger villagerData = new AtomicInteger();
        final AtomicInteger offers = new AtomicInteger();
        final AtomicInteger gossips = new AtomicInteger();
        final AtomicInteger inventoryItem = new AtomicInteger();
        final AtomicInteger customName = new AtomicInteger();
        final AtomicInteger nestedChildCodec = new AtomicInteger();
        final AtomicInteger passengerCodec = new AtomicInteger();
    }

    /**
     * Exercises EVERY ValueOutput method (primitives, store, storeNullable, child, childrenList, list, discard)
     * mirroring MC 1.21.11 Entity + LivingEntity + Mob + AbstractVillager + Villager + Player saveWithoutId.
     */
    private static void writeSimulatedEntity(ValueOutput out, CodecCounters c) {
        out.store("Pos", countingCodec(Codec.DOUBLE.listOf(), c.pos), List.of(10.5, 64.0, -3.25));
        out.putBoolean("OnGround", true);
        out.putByte("FoodLevel", (byte) 12);
        out.putShort("Fire", (short) -20);
        out.putInt("Xp", 250);
        out.putLong("LastRestock", 123456789L);
        out.putFloat("Health", 20.0f);
        out.putDouble("fall_distance", 1.5);
        out.putString("Dimension", "minecraft:overworld");
        out.putIntArray("UUID", new int[]{1, 2, 3, 4});

        out.store("VillagerData", countingCodec(VillagerDataStub.CODEC, c.villagerData),
                new VillagerDataStub("minecraft:librarian", "minecraft:plains", 2));
        out.store("Offers", countingCodec(OfferStub.CODEC.listOf(), c.offers), List.of(
                new OfferStub("minecraft:emerald", "minecraft:enchanted_book", 3),
                new OfferStub("minecraft:paper", "minecraft:emerald", 0)
        ));
        out.store("Gossips", countingCodec(Codec.STRING.listOf(), c.gossips), List.of("major_positive", "trading"));
        out.storeNullable("CustomName", countingCodec(Codec.STRING, c.customName), "Master Librarian");
        out.storeNullable("AbsentNullable", countingCodec(Codec.STRING, c.customName), null);

        // TypedOutputList (like Player Inventory / EnderItems)
        ValueOutput.TypedOutputList<String> inv = out.list("Inventory", countingCodec(Codec.STRING, c.inventoryItem));
        inv.add("minecraft:bread");
        inv.add("minecraft:wheat");
        inv.add("minecraft:emerald");

        // Nested child compound
        ValueOutput brain = out.child("Brain");
        ValueOutput memories = brain.child("memories");
        memories.store("home", countingCodec(Codec.STRING, c.nestedChildCodec), "overworld:0,64,0");
        memories.putInt("ttl", 100);

        // childrenList with addChild + discardLast (like Entity.saveWithoutId Passengers)
        ValueOutput.ValueOutputList passengers = out.childrenList("Passengers");
        ValueOutput p1 = passengers.addChild();
        p1.putString("id", "minecraft:parrot");
        p1.store("CustomTag", countingCodec(Codec.STRING, c.passengerCodec), "squawk");
        ValueOutput p2 = passengers.addChild();
        p2.putString("id", "minecraft:discarded_passenger");
        passengers.discardLast();

        // Empty childrenList followed by discard (like Entity with non-savable passenger)
        ValueOutput.ValueOutputList emptyList = out.childrenList("EmptyPassengers");
        emptyList.addChild();
        emptyList.discardLast();
        if (emptyList.isEmpty()) {
            out.discard("EmptyPassengers");
        }
    }

    // -------------------------------------------------------------------------
    // 1. FilteringValueOutput core behavior & zero unwanted Codec invocations
    // -------------------------------------------------------------------------

    @Test
    void singleKeyFilterSkipsAllUnwantedCodecsAndMatchesUnfilteredBitForBit() {
        CodecCounters fullCounters = new CodecCounters();
        TagValueOutput fullOut = TagValueOutput.createWithoutContext(ProblemReporter.DISCARDING);
        writeSimulatedEntity(fullOut, fullCounters);
        CompoundTag fullTag = fullOut.buildResult();

        // Filter for ONLY "VillagerData"
        CodecCounters filteredCounters = new CodecCounters();
        TagValueOutput delegate = TagValueOutput.createWithoutContext(ProblemReporter.DISCARDING);
        FilteringValueOutput filtered = FilteringValueOutput.forSingleKey(delegate, "VillagerData");
        writeSimulatedEntity(filtered, filteredCounters);
        CompoundTag filteredTag = filtered.buildResult();

        // Verify unwanted Codec.encodeStart was NEVER invoked (0 invocations!)
        assertEquals(0, filteredCounters.pos.get(), "Pos codec must not run");
        assertEquals(0, filteredCounters.offers.get(), "Offers codec must not run");
        assertEquals(0, filteredCounters.gossips.get(), "Gossips codec must not run");
        assertEquals(0, filteredCounters.inventoryItem.get(), "Inventory list codec must not run");
        assertEquals(0, filteredCounters.customName.get(), "CustomName codec must not run");
        assertEquals(0, filteredCounters.nestedChildCodec.get(), "Nested child codec must not run");
        assertEquals(0, filteredCounters.passengerCodec.get(), "Passenger codec must not run");

        // Wanted codec invoked exactly once
        assertEquals(1, filteredCounters.villagerData.get());

        // Exact bit-for-bit equality on wanted key, and NO extra keys
        assertEquals(Set.of("VillagerData"), filteredTag.keySet());
        assertEquals(fullTag.get("VillagerData"), filteredTag.get("VillagerData"));
        assertFalse(filtered.isEmpty());
    }

    @Test
    void multiKeyFilterPreservesPrimitivesNestedChildListAndChildrenListBitForBit() {
        TagValueOutput fullOut = TagValueOutput.createWithoutContext(ProblemReporter.DISCARDING);
        writeSimulatedEntity(fullOut, new CodecCounters());
        CompoundTag fullTag = fullOut.buildResult();

        Set<String> wanted = Set.of("Xp", "Inventory", "Brain", "Passengers", "UUID", "OnGround", "CustomName", "AbsentNullable");
        CodecCounters filteredCounters = new CodecCounters();
        TagValueOutput delegate = TagValueOutput.createWithoutContext(ProblemReporter.DISCARDING);
        FilteringValueOutput filtered = FilteringValueOutput.forKeys(delegate, wanted);
        writeSimulatedEntity(filtered, filteredCounters);
        CompoundTag filteredTag = filtered.buildResult();

        // Unwanted codecs must have 0 invocations
        assertEquals(0, filteredCounters.pos.get());
        assertEquals(0, filteredCounters.villagerData.get());
        assertEquals(0, filteredCounters.offers.get());
        assertEquals(0, filteredCounters.gossips.get());

        // Wanted codecs ran exact number of times
        assertEquals(3, filteredCounters.inventoryItem.get());
        assertEquals(1, filteredCounters.customName.get());
        assertEquals(1, filteredCounters.nestedChildCodec.get());
        assertEquals(1, filteredCounters.passengerCodec.get());

        // AbsentNullable was null so it must NOT be present in either full or filtered
        Set<String> expectedPresent = Set.of("Xp", "Inventory", "Brain", "Passengers", "UUID", "OnGround", "CustomName");
        assertEquals(expectedPresent, filteredTag.keySet());
        for (String key : expectedPresent) {
            assertEquals(fullTag.get(key), filteredTag.get(key), "Mismatch on key: " + key);
        }
    }

    @Test
    void singletonNoOpHandlesAreReusedAndNeverEncode() {
        TagValueOutput delegate = TagValueOutput.createWithoutContext(ProblemReporter.DISCARDING);
        FilteringValueOutput filtered = FilteringValueOutput.forSingleKey(delegate, "Xp");

        ValueOutput unwantedChild = filtered.child("Brain");
        assertSame(NoOpValueOutput.INSTANCE, unwantedChild);
        assertSame(NoOpValueOutput.INSTANCE, unwantedChild.child("memories"));
        assertTrue(unwantedChild.isEmpty());

        ValueOutput.ValueOutputList unwantedList = filtered.childrenList("Passengers");
        assertSame(NoOpValueOutput.NoOpValueOutputList.INSTANCE, unwantedList);
        assertSame(NoOpValueOutput.INSTANCE, unwantedList.addChild());
        unwantedList.discardLast();
        assertTrue(unwantedList.isEmpty());

        AtomicInteger codecCalls = new AtomicInteger();
        ValueOutput.TypedOutputList<String> unwantedTyped = filtered.list("Inventory", countingCodec(Codec.STRING, codecCalls));
        assertSame(NoOpValueOutput.NoOpTypedOutputList.INSTANCE, unwantedTyped);
        unwantedTyped.add("minecraft:diamond");
        assertTrue(unwantedTyped.isEmpty());
        assertEquals(0, codecCalls.get());
    }

    @Test
    void emptyFilterSkipsAllWritesIncludingMapCodec() {
        AtomicInteger fieldCodecCalls = new AtomicInteger();
        AtomicInteger mapCodecCalls = new AtomicInteger();

        MapCodec<TripleRecord> countingMapCodec = new MapCodec<>() {
            @Override
            public <T> Stream<T> keys(DynamicOps<T> ops) {
                return TripleRecord.MAP_CODEC.keys(ops);
            }

            @Override
            public <T> DataResult<TripleRecord> decode(DynamicOps<T> ops, MapLike<T> input) {
                return TripleRecord.MAP_CODEC.decode(ops, input);
            }

            @Override
            public <T> RecordBuilder<T> encode(TripleRecord input, DynamicOps<T> ops, RecordBuilder<T> prefix) {
                mapCodecCalls.incrementAndGet();
                return TripleRecord.MAP_CODEC.encode(input, ops, prefix);
            }
        };

        TagValueOutput delegate = TagValueOutput.createWithoutContext(ProblemReporter.DISCARDING);
        FilteringValueOutput filtered = FilteringValueOutput.forKeys(delegate, Set.of());

        filtered.putInt("Xp", 42);
        filtered.store("Name", countingCodec(Codec.STRING, fieldCodecCalls), "Bob");
        filtered.store(countingMapCodec, new TripleRecord("a", 1, true));
        filtered.child("Nested").putString("k", "v");

        assertTrue(filtered.isEmpty());
        assertTrue(filtered.buildResult().isEmpty());
        assertEquals(0, fieldCodecCalls.get());
        assertEquals(0, mapCodecCalls.get());
    }

    @Test
    void singleElementSetSpecializesIdenticallyToForSingleKey() {
        TagValueOutput d1 = TagValueOutput.createWithoutContext(ProblemReporter.DISCARDING);
        TagValueOutput d2 = TagValueOutput.createWithoutContext(ProblemReporter.DISCARDING);
        CodecCounters c1 = new CodecCounters();
        CodecCounters c2 = new CodecCounters();

        writeSimulatedEntity(FilteringValueOutput.forSingleKey(d1, "Xp"), c1);
        writeSimulatedEntity(FilteringValueOutput.forKeys(d2, Set.of("Xp")), c2);

        assertEquals(d1.buildResult(), d2.buildResult());
        assertEquals(0, c1.offers.get());
        assertEquals(0, c2.offers.get());
    }

    @Test
    void discardRemovesWantedKeyAndIgnoresUnwantedKey() {
        TagValueOutput delegate = TagValueOutput.createWithoutContext(ProblemReporter.DISCARDING);
        FilteringValueOutput filtered = FilteringValueOutput.forKeys(delegate, Set.of("Xp", "Passengers"));

        filtered.putInt("Xp", 77);
        ValueOutput.ValueOutputList passengers = filtered.childrenList("Passengers");
        passengers.addChild();
        passengers.discardLast();
        assertTrue(passengers.isEmpty());
        filtered.discard("Passengers");
        filtered.discard("UnwantedKey");

        assertEquals(Set.of("Xp"), filtered.buildResult().keySet());
        assertEquals(77, filtered.buildResult().getIntOr("Xp", -1));
    }

    // -------------------------------------------------------------------------
    // 2. Keyless MapCodec handling (RecordCodecBuilder, Unbounded, Dispatch-like)
    // -------------------------------------------------------------------------

    @Test
    void mapCodecRecordPreservesWantedKeyAndStripsUnwantedKeys() {
        TripleRecord rec = new TripleRecord("hello", 99, true);

        TagValueOutput full = TagValueOutput.createWithoutContext(ProblemReporter.DISCARDING);
        full.store(TripleRecord.MAP_CODEC, rec);

        TagValueOutput delegate = TagValueOutput.createWithoutContext(ProblemReporter.DISCARDING);
        FilteringValueOutput filtered = FilteringValueOutput.forSingleKey(delegate, "beta");
        filtered.store(TripleRecord.MAP_CODEC, rec);

        CompoundTag res = filtered.buildResult();
        assertEquals(Set.of("beta"), res.keySet());
        assertEquals(full.buildResult().get("beta"), res.get("beta"));
        assertEquals(99, res.getIntOr("beta", -1));
    }

    @Test
    void mapCodecWithDisjointKeysDoesNotLeakIntoResultOrClobberWantedKeys() {
        TagValueOutput delegate = TagValueOutput.createWithoutContext(ProblemReporter.DISCARDING);
        FilteringValueOutput filtered = FilteringValueOutput.forSingleKey(delegate, "Xp");
        filtered.putInt("Xp", 500);
        filtered.store(TripleRecord.MAP_CODEC, new TripleRecord("a", 1, false));

        assertEquals(Set.of("Xp"), filtered.buildResult().keySet());
        assertEquals(500, filtered.buildResult().getIntOr("Xp", -1));
    }

    @Test
    void mapCodecWithDynamicOrMisleadingKeysNeverSilentlyDropsWantedKey() {
        // Simulates DFU KeyDispatchCodec / MapCodec.Dependent / assumeMapUnsafe whose keys()
        // returns ["type", "value"] even though encoding emits a dynamic flattened top-level key!
        MapCodec<Map<String, Integer>> deceptiveDynamicMapCodec = new MapCodec<>() {
            @Override
            public <T> Stream<T> keys(DynamicOps<T> ops) {
                return Stream.of(ops.createString("type"), ops.createString("value"));
            }

            @Override
            public <T> DataResult<Map<String, Integer>> decode(DynamicOps<T> ops, MapLike<T> input) {
                return DataResult.error(() -> "unused");
            }

            @Override
            public <T> RecordBuilder<T> encode(Map<String, Integer> input, DynamicOps<T> ops, RecordBuilder<T> prefix) {
                prefix.add("type", ops.createString("dynamic_modded"));
                for (var entry : input.entrySet()) {
                    prefix.add(entry.getKey(), ops.createInt(entry.getValue()));
                }
                return prefix;
            }
        };

        TagValueOutput delegate = TagValueOutput.createWithoutContext(ProblemReporter.DISCARDING);
        FilteringValueOutput filtered = FilteringValueOutput.forSingleKey(delegate, "secret_wanted");
        filtered.store(deceptiveDynamicMapCodec, Map.of("secret_wanted", 42, "junk_key", 99));

        CompoundTag res = filtered.buildResult();
        assertEquals(Set.of("secret_wanted"), res.keySet());
        assertEquals(42, res.getIntOr("secret_wanted", -1));

        // Also test MapCodec.assumeMapUnsafe(Codec.unboundedMap(...)) whose keys() is empty
        MapCodec<Map<String, Integer>> unbounded = MapCodec.assumeMapUnsafe(Codec.unboundedMap(Codec.STRING, Codec.INT));
        TagValueOutput d2 = TagValueOutput.createWithoutContext(ProblemReporter.DISCARDING);
        FilteringValueOutput f2 = FilteringValueOutput.forKeys(d2, Set.of("k2", "k3"));
        f2.store(unbounded, Map.of("k1", 1, "k2", 2, "k3", 3));

        assertEquals(Set.of("k2", "k3"), f2.buildResult().keySet());
        assertEquals(2, f2.buildResult().getIntOr("k2", -1));
        assertEquals(3, f2.buildResult().getIntOr("k3", -1));
    }

    // -------------------------------------------------------------------------
    // 3. Top-level root key extraction from NBT paths (String, CompiledPath, NbtPath)
    // -------------------------------------------------------------------------

    @Test
    void extractTopLevelKeyHandlesDiverseNbtPaths() throws Exception {
        // Simple & nested unquoted paths
        assertPathKey("Xp", "Xp");
        assertPathKey("VillagerData.level", "VillagerData");
        assertPathKey("VillagerData{level:2}.profession", "VillagerData");
        assertPathKey("Inventory[0].components.\"minecraft:custom_data\"", "Inventory");
        assertPathKey("Inventory[{id:\"minecraft:emerald\"}].count", "Inventory");
        assertPathKey("Pos[1]", "Pos");
        assertPathKey("Offers.Recipes[].uses", "Offers");

        // Double-quoted & single-quoted root keys
        assertPathKey("\"minecraft:custom\"", "minecraft:custom");
        assertPathKey("\"quoted.key\".sub", "quoted.key");
        assertPathKey("\"quoted.key\"[0]", "quoted.key");
        assertPathKey("\"quoted.key\"{a:1}.b", "quoted.key");
        assertPathKey("'single.quoted'.sub", "single.quoted");
        assertPathKey("\"escaped\\\"quote\".nested[0]", "escaped\"quote");
        assertPathKey("\"spaced key\".value", "spaced key");

        // Root compound filters & non-mappable / empty / malformed paths -> null (clean unfiltered fallback)
        assertNull(EntityNbtFilterBridge.extractTopLevelKey("{Filter:1}"));
        assertNull(EntityNbtFilterBridge.extractTopLevelKey("{Filter:1}.Xp"));
        assertNull(EntityNbtFilterBridge.extractTopLevelKey(NbtPathArgument.NbtPath.of("{Filter:1}")));
        assertNull(EntityNbtFilterBridge.extractTopLevelKey(NbtPathArgument.NbtPath.of("{Filter:1}.Xp")));
        assertNull(EntityNbtFilterBridge.extractTopLevelKey(""));
        assertNull(EntityNbtFilterBridge.extractTopLevelKey("   "));
        assertNull(EntityNbtFilterBridge.extractTopLevelKey((String) null));
        assertNull(EntityNbtFilterBridge.extractTopLevelKey((NbtPathArgument.NbtPath) null));
        assertNull(EntityNbtFilterBridge.extractTopLevelKey("[0]"));
        assertNull(EntityNbtFilterBridge.extractTopLevelKey(".Xp"));
        assertNull(EntityNbtFilterBridge.extractTopLevelKey("\"\""));
        assertNull(EntityNbtFilterBridge.extractTopLevelKey("\"unterminated"));
        assertNull(EntityNbtFilterBridge.extractTopLevelKey("\"a\"trailing"));
    }

    private static void assertPathKey(String rawPath, String expectedKey) throws Exception {
        assertEquals(expectedKey, EntityNbtFilterBridge.extractTopLevelKey(rawPath),
                "Raw string extraction failed for: " + rawPath);
        NbtPathArgument.NbtPath mcPath = NbtPathArgument.NbtPath.of(rawPath);
        assertEquals(expectedKey, EntityNbtFilterBridge.extractTopLevelKey(mcPath),
                "NbtPath extraction failed for: " + rawPath);
    }

    @Test
    void shouldSkipKeyHelperMatchesVanillaAndFilteringOutputs() {
        TagValueOutput plain = TagValueOutput.createWithoutContext(ProblemReporter.DISCARDING);
        assertFalse(FilteringValueOutput.shouldSkipKey(plain, "Brain"));
        assertFalse(FilteringValueOutput.shouldSkipKey(plain, "Passengers"));

        assertTrue(FilteringValueOutput.shouldSkipKey(NoOpValueOutput.INSTANCE, "Brain"));
        assertTrue(FilteringValueOutput.shouldSkipKey(NoOpValueOutput.INSTANCE, "Xp"));

        FilteringValueOutput single = FilteringValueOutput.forSingleKey(plain, "Xp");
        assertTrue(single.wants("Xp"));
        assertFalse(single.wants("Brain"));
        assertFalse(FilteringValueOutput.shouldSkipKey(single, "Xp"));
        assertTrue(FilteringValueOutput.shouldSkipKey(single, "Brain"));
        assertTrue(FilteringValueOutput.shouldSkipKey(single, "Offers"));

        FilteringValueOutput multi = FilteringValueOutput.forKeys(plain, Set.of("Brain", "recipeBook"));
        assertFalse(FilteringValueOutput.shouldSkipKey(multi, "Brain"));
        assertFalse(FilteringValueOutput.shouldSkipKey(multi, "recipeBook"));
        assertTrue(FilteringValueOutput.shouldSkipKey(multi, "attributes"));
        assertTrue(FilteringValueOutput.shouldSkipKey(multi, "Passengers"));

        FilteringValueOutput empty = FilteringValueOutput.forKeys(plain, Set.of());
        assertTrue(FilteringValueOutput.shouldSkipKey(empty, "Xp"));
        assertTrue(FilteringValueOutput.shouldSkipKey(empty, "Brain"));
    }

    // -------------------------------------------------------------------------
    // 4. NbtUtils.compareNbt parity on nested filtered tags (positive & negated)
    // -------------------------------------------------------------------------

    @Test
    void nbtUtilsCompareNbtParityBetweenFilteredAndFullEntityTags() throws Exception {
        // Produce full entity tag via unfiltered TagValueOutput
        TagValueOutput fullOut = TagValueOutput.createWithoutContext(ProblemReporter.DISCARDING);
        writeSimulatedEntity(fullOut, new CodecCounters());
        // Simulate Player synthetic SelectedItem added by NbtPredicate.getEntityTagToCompare
        CompoundTag fullTag = fullOut.buildResult();
        CompoundTag selectedItem = TagParser.parseCompoundFully(
                "{id:\"minecraft:diamond_sword\",count:1,components:{\"minecraft:damage\":5}}");
        fullTag.put("SelectedItem", selectedItem);

        String[] testSnbtFilters = {
                "{}",
                "{VillagerData:{level:2}}",
                "{VillagerData:{level:3}}",
                "{VillagerData:{level:2,profession:\"minecraft:librarian\"}}",
                "{VillagerData:{level:2,profession:\"minecraft:farmer\"}}",
                "{VillagerData:{level:2},Xp:250}",
                "{VillagerData:{level:2},Xp:999}",
                "{VillagerData:{level:2},MissingKey:1b}",
                "{Offers:[{buy:\"minecraft:emerald\",uses:3}]}",
                "{Offers:[{buy:\"minecraft:diamond\"}]}",
                "{Inventory:[\"minecraft:bread\"]}",
                "{Inventory:[\"minecraft:bread\",\"minecraft:emerald\"]}",
                "{Inventory:[\"minecraft:netherite_ingot\"]}",
                "{Inventory:[]}",
                "{Brain:{memories:{ttl:100}}}",
                "{Brain:{memories:{ttl:999}}}",
                "{Passengers:[{id:\"minecraft:parrot\"}]}",
                "{Passengers:[{id:\"minecraft:discarded_passenger\"}]}",
                "{OnGround:1b}",
                "{OnGround:0b}",
                "{UUID:[I;1,2,3,4]}",
                "{UUID:[I;1,2,3,5]}",
                "{SelectedItem:{id:\"minecraft:diamond_sword\"}}",
                "{SelectedItem:{id:\"minecraft:diamond_sword\",components:{\"minecraft:damage\":5}}}",
                "{SelectedItem:{id:\"minecraft:diamond_sword\",components:{\"minecraft:damage\":6}}}",
                "{SelectedItem:{id:\"minecraft:stick\"}}",
                "{CustomName:\"Master Librarian\"}",
                "{AbsentNullable:\"anything\"}"
        };

        for (String snbt : testSnbtFilters) {
            CompoundTag expected = TagParser.parseCompoundFully(snbt);
            boolean vanillaMatch = NbtUtils.compareNbt(expected, fullTag, true);

            // Simulate EntityNbtFilterBridge: filter to ONLY expected.keySet()
            boolean filteredMatch;
            if (expected.isEmpty()) {
                filteredMatch = true;
            } else {
                Set<String> wantedKeys = expected.keySet();
                TagValueOutput delegate = TagValueOutput.createWithoutContext(ProblemReporter.DISCARDING);
                if (!wantedKeys.equals(Set.of("SelectedItem"))) {
                    FilteringValueOutput fvo = FilteringValueOutput.forKeys(delegate, wantedKeys);
                    writeSimulatedEntity(fvo, new CodecCounters());
                }
                CompoundTag partial = delegate.buildResult();
                if (wantedKeys.contains("SelectedItem")) {
                    partial.put("SelectedItem", selectedItem.copy());
                }
                filteredMatch = NbtUtils.compareNbt(expected, partial, true);
            }

            // Positive parity
            assertEquals(vanillaMatch, filteredMatch, "Positive NbtPredicate parity failed for: " + snbt);
            // Negated (!{...}) parity
            assertEquals(!vanillaMatch, !filteredMatch, "Negated NbtPredicate parity failed for: " + snbt);
        }
    }

    @Test
    void nbtPathGetParityBetweenFilteredAndFullEntityTags() throws Exception {
        TagValueOutput fullOut = TagValueOutput.createWithoutContext(ProblemReporter.DISCARDING);
        writeSimulatedEntity(fullOut, new CodecCounters());
        fullOut.putString("quoted.key", "secret");
        CompoundTag fullTag = fullOut.buildResult();

        String[] paths = {
                "Xp",
                "VillagerData.level",
                "VillagerData{level:2}.profession",
                "VillagerData{level:99}.profession",
                "Offers[0].uses",
                "Offers[{buy:\"minecraft:paper\"}].sell",
                "Inventory[1]",
                "Brain.memories.ttl",
                "Passengers[0].CustomTag",
                "\"quoted.key\"",
                "NonExistent.sub"
        };

        for (String rawPath : paths) {
            NbtPathArgument.NbtPath nbtPath = NbtPathArgument.NbtPath.of(rawPath);
            String topKey = EntityNbtFilterBridge.extractTopLevelKey(nbtPath);
            assertNotNull(topKey, "Expected top-level key for: " + rawPath);

            TagValueOutput delegate = TagValueOutput.createWithoutContext(ProblemReporter.DISCARDING);
            FilteringValueOutput fvo = FilteringValueOutput.forSingleKey(delegate, topKey);
            writeSimulatedEntity(fvo, new CodecCounters());
            fvo.putString("quoted.key", "secret");
            CompoundTag partial = delegate.buildResult();

            List<Tag> fullResult = tryGetPath(nbtPath, fullTag);
            List<Tag> partialResult = tryGetPath(nbtPath, partial);
            assertEquals(fullResult, partialResult, "NbtPath.get mismatch for path: " + rawPath);
        }
    }

    private static List<Tag> tryGetPath(NbtPathArgument.NbtPath path, CompoundTag tag) {
        try {
            return path.get(tag);
        } catch (Exception e) {
            return null;
        }
    }

    @Test
    void turboConfigAndStatsTrackNbtFilterToggleAndCounters() {
        boolean prev = TurboConfig.isNbtFilterEnabled();
        try {
            TurboConfig.setAllEnabled(false);
            assertFalse(TurboConfig.isAllEnabled());
            assertFalse(TurboConfig.isEntityIndexEnabled());
            assertFalse(TurboConfig.isAdvancementIndexEnabled());
            assertFalse(TurboConfig.isNbtFilterEnabled());

            TurboConfig.setAllEnabled(true);
            assertTrue(TurboConfig.isAllEnabled());
            assertTrue(TurboConfig.isNbtFilterEnabled());

            TurboStats.reset();
            TurboStats.recordNbtFilteredRead();
            TurboStats.recordNbtFilteredPredicate();
            TurboStats.recordNbtUnfilteredFallback();
            assertEquals(1, EntityNbtFilterBridge.getFilteredEntityNbtReads());
            assertEquals(1, EntityNbtFilterBridge.getFilteredEntityNbtPredicates());
            assertEquals(1, EntityNbtFilterBridge.getUnfilteredEntityNbtFallbacks());

            EntityNbtFilterBridge.resetStats();
            assertEquals(0, TurboStats.nbtFilteredReads());
            assertEquals(0, TurboStats.nbtFilteredPredicates());
            assertEquals(0, TurboStats.nbtUnfilteredFallbacks());
        } finally {
            TurboConfig.setNbtFilterEnabled(prev);
            TurboConfig.setEntityIndexEnabled(true);
            TurboConfig.setAdvancementIndexEnabled(true);
        }
    }

    @Test
    void nbtPathDirectNodeInspectionHandlesSnbtEscapesAndRootFiltersViaVanillaParser() throws Exception {
        // Direct NbtPath.nodes[0] + Vanilla TagParser decodes SNBT escapes cleanly (zero hand-rolled scanner!)
        assertEquals(Set.of("Health"),
                EntityNbtFilterBridge.extractTopLevelKeysForMatch("{\"\\u0048ealth\":20.0f}"));
        assertEquals(Set.of("Health"),
                EntityNbtFilterBridge.extractTopLevelKeysForMatch("{\"\\x48ealth\":20.0f}"));
        assertEquals(Set.of("foo\nbar"),
                EntityNbtFilterBridge.extractTopLevelKeysForMatch("{\"foo\\nbar\":1}"));
        assertEquals(Set.of("foo\"bar", "Health"),
                EntityNbtFilterBridge.extractTopLevelKeysForMatch("{\"foo\\\"bar\":1, Health:20.0f}"));
        assertEquals(Set.of("Filter", "Xp"),
                EntityNbtFilterBridge.extractTopLevelKeysForMatch(NbtPathArgument.NbtPath.of("{Filter:1}.Xp")));
        assertEquals(Set.of(),
                EntityNbtFilterBridge.extractTopLevelKeysForMatch(NbtPathArgument.NbtPath.of("{}")));
        assertNull(EntityNbtFilterBridge.extractTopLevelKeysForMatch(NbtPathArgument.NbtPath.of("{Filter:1}[0]")));
        assertEquals(Set.of("VillagerData"),
                EntityNbtFilterBridge.extractTopLevelKeysForMatch(NbtPathArgument.NbtPath.of("VillagerData{level:2}.profession")));

        // Verify MixinNbtPath, MixinLivingEntityFilterGuard, and MixinServerPlayerFilterGuard invariants
        assertTrue(NbtPathAccess.class.isAssignableFrom(com.mcfjit.turbo.mixin.MixinNbtPath.class));
        assertNotNull(com.mcfjit.turbo.mixin.MixinLivingEntityFilterGuard.class.getDeclaredField("activeEffects"));
        var emptyBookMethod = com.mcfjit.turbo.mixin.MixinServerPlayerFilterGuard.class
                .getDeclaredMethod("dpturbo$getEmptyRecipeBook");
        emptyBookMethod.setAccessible(true);
        var packed = (net.minecraft.stats.ServerRecipeBook.Packed) emptyBookMethod.invoke(null);
        assertNotNull(packed, "ServerPlayerFilterGuard must use non-null immutable empty Packed");
        assertTrue(packed.known().isEmpty());
        assertTrue(packed.highlight().isEmpty());
        assertThrows(UnsupportedOperationException.class, () -> packed.known().add(null));
    }

    @Test
    void valueOutputReflectionGuardEnsuresNoUnhandledDefaultMethods() throws Exception {
        // Guard against future MC or Fabric API versions adding default methods to ValueOutput
        // (or superinterfaces like FabricValueOutput) without explicit FilteringValueOutput/NoOpValueOutput overrides!
        java.lang.reflect.Method[] interfaceMethods = ValueOutput.class.getMethods();
        assertTrue(interfaceMethods.length >= 17, "Expected ValueOutput to expose >= 17 methods");
        for (java.lang.reflect.Method m : interfaceMethods) {
            if (java.lang.reflect.Modifier.isStatic(m.getModifiers())) {
                continue;
            }
            java.lang.reflect.Method fvoMethod = FilteringValueOutput.class.getMethod(m.getName(), m.getParameterTypes());
            assertEquals(
                    FilteringValueOutput.class,
                    fvoMethod.getDeclaringClass(),
                    "FilteringValueOutput must explicitly override ValueOutput method: " + m
            );
            java.lang.reflect.Method noopMethod = NoOpValueOutput.class.getMethod(m.getName(), m.getParameterTypes());
            assertEquals(
                    NoOpValueOutput.class,
                    noopMethod.getDeclaringClass(),
                    "NoOpValueOutput must explicitly override ValueOutput method: " + m
            );
        }

        // Also exercise FabricValueOutput default array methods directly
        TagValueOutput delegate = TagValueOutput.createWithoutContext(ProblemReporter.DISCARDING);
        FilteringValueOutput fvo = FilteringValueOutput.forKeys(delegate, Set.of("wantedLongs", "wantedBytes"));
        fvo.putLongArray("wantedLongs", new long[]{1L, 2L});
        fvo.putLongArray("droppedLongs", new long[]{9L});
        fvo.putByteArray("wantedBytes", new byte[]{3, 4});
        fvo.putByteArray("droppedBytes", new byte[]{9});
        CompoundTag out = fvo.buildResult();
        assertEquals(Set.of("wantedLongs", "wantedBytes"), out.keySet());
        assertArrayEquals(new long[]{1L, 2L}, out.getLongArray("wantedLongs").orElseThrow());
        assertArrayEquals(new byte[]{3, 4}, out.getByteArray("wantedBytes").orElseThrow());

        NoOpValueOutput.INSTANCE.putLongArray("ignored", new long[]{1L});
        NoOpValueOutput.INSTANCE.putByteArray("ignored", new byte[]{1});
        assertTrue(NoOpValueOutput.INSTANCE.isEmpty());
    }
}
