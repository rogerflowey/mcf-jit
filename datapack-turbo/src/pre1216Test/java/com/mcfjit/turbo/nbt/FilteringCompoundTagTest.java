package com.mcfjit.turbo.nbt;

import com.mcfjit.turbo.TurboConfig;
import com.mcfjit.turbo.TurboStats;
import com.mojang.brigadier.StringReader;
import net.minecraft.commands.arguments.NbtPathArgument;
import net.minecraft.nbt.*;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Comprehensive unit tests for MC {@code < 1.21.6} {@link FilteringCompoundTag},
 * {@link EntityNbtFilterBridge} top-level key filtering &amp; {@code NbtPath} node-inspection parity.
 */
class FilteringCompoundTagTest {

    private static final UUID TEST_UUID = UUID.fromString("12345678-1234-5678-9abc-def012345678");

    private static final class GuardCounters {
        final AtomicInteger passengers = new AtomicInteger();
        final AtomicInteger brain = new AtomicInteger();
        final AtomicInteger attributes = new AtomicInteger();
        final AtomicInteger activeEffects = new AtomicInteger();
        final AtomicInteger inventory = new AtomicInteger();
        final AtomicInteger enderItems = new AtomicInteger();
        final AtomicInteger recipeBook = new AtomicInteger();
        final AtomicInteger rootVehicle = new AtomicInteger();
    }

    private static void writeSimulatedEntity(CompoundTag nbt, GuardCounters c) {
        ListTag pos = new ListTag();
        pos.add(DoubleTag.valueOf(10.5));
        pos.add(DoubleTag.valueOf(64.0));
        pos.add(DoubleTag.valueOf(-3.25));
        nbt.put("Pos", pos);

        nbt.putBoolean("OnGround", true);
        nbt.putByte("FoodLevel", (byte) 12);
        nbt.putShort("Fire", (short) -20);
        nbt.putInt("Xp", 250);
        nbt.putLong("LastRestock", 123456789L);
        nbt.putFloat("Health", 20.0f);
        nbt.putDouble("CustomDouble", 1.5);
        nbt.putString("Dimension", "minecraft:overworld");
        nbt.putUUID("UUID", TEST_UUID);
        nbt.putByteArray("ByteBlob", new byte[]{1, 2, 3});
        nbt.putByteArray("ByteListBlob", List.of((byte) 4, (byte) 5));
        nbt.putIntArray("IntBlob", new int[]{10, 20, 30});
        nbt.putIntArray("IntListBlob", List.of(40, 50));
        nbt.putLongArray("LongBlob", new long[]{100L, 200L});
        nbt.putLongArray("LongListBlob", List.of(300L, 400L));

        CompoundTag villagerData = new CompoundTag();
        villagerData.putString("profession", "minecraft:librarian");
        villagerData.putString("type", "minecraft:plains");
        villagerData.putInt("level", 2);
        nbt.put("VillagerData", villagerData);

        if (!FilteringCompoundTag.shouldSkipKey(nbt, "Brain")) {
            c.brain.incrementAndGet();
            CompoundTag brain = new CompoundTag();
            CompoundTag memories = new CompoundTag();
            memories.putString("home", "overworld:0,64,0");
            brain.put("memories", memories);
            nbt.put("Brain", brain);
        }
        if (!FilteringCompoundTag.shouldSkipKey(nbt, "attributes")) {
            c.attributes.incrementAndGet();
            ListTag attrs = new ListTag();
            CompoundTag a = new CompoundTag();
            a.putString("id", "minecraft:generic.max_health");
            a.putDouble("base", 20.0);
            attrs.add(a);
            nbt.put("attributes", attrs);
        }
        if (!FilteringCompoundTag.shouldSkipKey(nbt, "active_effects")) {
            c.activeEffects.incrementAndGet();
            ListTag effs = new ListTag();
            CompoundTag e = new CompoundTag();
            e.putString("id", "minecraft:speed");
            effs.add(e);
            nbt.put("active_effects", effs);
        }
        if (!FilteringCompoundTag.shouldSkipKey(nbt, "Inventory")) {
            c.inventory.incrementAndGet();
            ListTag inv = new ListTag();
            CompoundTag slot = new CompoundTag();
            slot.putString("id", "minecraft:diamond");
            slot.putByte("Count", (byte) 64);
            inv.add(slot);
            nbt.put("Inventory", inv);
        }
        if (!FilteringCompoundTag.shouldSkipKey(nbt, "EnderItems")) {
            c.enderItems.incrementAndGet();
            ListTag ender = new ListTag();
            CompoundTag slot = new CompoundTag();
            slot.putString("id", "minecraft:ender_pearl");
            ender.add(slot);
            nbt.put("EnderItems", ender);
        }
        if (!FilteringCompoundTag.shouldSkipKey(nbt, "recipeBook")) {
            c.recipeBook.incrementAndGet();
            CompoundTag rb = new CompoundTag();
            rb.putBoolean("isGuiOpen", false);
            nbt.put("recipeBook", rb);
        }
        if (!FilteringCompoundTag.shouldSkipKey(nbt, "RootVehicle")) {
            c.rootVehicle.incrementAndGet();
            CompoundTag rv = new CompoundTag();
            rv.putUUID("Attach", TEST_UUID);
            nbt.put("RootVehicle", rv);
        }
        if (!FilteringCompoundTag.shouldSkipKey(nbt, "Passengers")) {
            c.passengers.incrementAndGet();
            ListTag pax = new ListTag();
            CompoundTag p = new CompoundTag();
            p.putString("id", "minecraft:pig");
            pax.add(p);
            nbt.put("Passengers", pax);
        }

        CompoundTag mergedPatch = new CompoundTag();
        mergedPatch.putInt("MergedWanted", 77);
        mergedPatch.putString("MergedUnwanted", "drop_me");
        nbt.merge(mergedPatch);
    }

    @Test
    void singleKeyFilterSkipsUnwantedGuardsAndMatchesUnfilteredBitForBit() {
        CompoundTag full = new CompoundTag();
        GuardCounters fullC = new GuardCounters();
        writeSimulatedEntity(full, fullC);
        assertEquals(1, fullC.brain.get());
        assertEquals(1, fullC.attributes.get());
        assertEquals(1, fullC.inventory.get());
        assertEquals(1, fullC.passengers.get());

        for (String key : full.getAllKeys()) {
            GuardCounters filtC = new GuardCounters();
            FilteringCompoundTag filtered = FilteringCompoundTag.forSingleKey(key);
            writeSimulatedEntity(filtered, filtC);

            assertEquals(Set.of(key), filtered.getAllKeys(), "Only wanted key should be present for " + key);
            assertEquals(full.get(key), filtered.get(key), "Bit-exact tag mismatch for key " + key);

            if (!"Brain".equals(key)) assertEquals(0, filtC.brain.get());
            if (!"attributes".equals(key)) assertEquals(0, filtC.attributes.get());
            if (!"active_effects".equals(key)) assertEquals(0, filtC.activeEffects.get());
            if (!"Inventory".equals(key)) assertEquals(0, filtC.inventory.get());
            if (!"EnderItems".equals(key)) assertEquals(0, filtC.enderItems.get());
            if (!"recipeBook".equals(key)) assertEquals(0, filtC.recipeBook.get());
            if (!"RootVehicle".equals(key)) assertEquals(0, filtC.rootVehicle.get());
            if (!"Passengers".equals(key)) assertEquals(0, filtC.passengers.get());
        }
    }

    @Test
    void multiKeyFilterRetainsExactSubsetAndSpecializesEmptyAndSingletonSets() {
        CompoundTag full = new CompoundTag();
        writeSimulatedEntity(full, new GuardCounters());

        Set<String> wanted = Set.of("Xp", "VillagerData", "UUID", "IntBlob", "MergedWanted");
        GuardCounters c = new GuardCounters();
        FilteringCompoundTag filtered = FilteringCompoundTag.forKeys(wanted);
        writeSimulatedEntity(filtered, c);

        assertEquals(wanted, filtered.getAllKeys());
        for (String k : wanted) {
            assertEquals(full.get(k), filtered.get(k), "Mismatch for multi-key " + k);
        }
        assertEquals(0, c.brain.get());
        assertEquals(0, c.inventory.get());
        assertEquals(0, c.recipeBook.get());
        assertEquals(0, c.passengers.get());

        FilteringCompoundTag empty = FilteringCompoundTag.forKeys(Set.of());
        GuardCounters emptyC = new GuardCounters();
        writeSimulatedEntity(empty, emptyC);
        assertTrue(empty.isEmpty());
        assertEquals(0, emptyC.brain.get());
        assertEquals(0, emptyC.inventory.get());

        FilteringCompoundTag singleSet = FilteringCompoundTag.forKeys(Set.of("VillagerData"));
        writeSimulatedEntity(singleSet, new GuardCounters());
        assertEquals(Set.of("VillagerData"), singleSet.getAllKeys());
        assertEquals(full.get("VillagerData"), singleSet.get("VillagerData"));
    }

    @Test
    void nbtUtilsCompareNbtAndNbtPathParityBetweenFilteredAndFull() throws Exception {
        CompoundTag full = new CompoundTag();
        writeSimulatedEntity(full, new GuardCounters());

        CompoundTag expectedMatch = TagParser.parseTag("{VillagerData:{level:2},Xp:250}");
        CompoundTag expectedMiss = TagParser.parseTag("{VillagerData:{level:3},Xp:250}");

        FilteringCompoundTag filtered = FilteringCompoundTag.forKeys(expectedMatch.getAllKeys());
        writeSimulatedEntity(filtered, new GuardCounters());
        CompoundTag plainFiltered = filtered.toPlainCompoundTag();
        assertEquals(CompoundTag.class, plainFiltered.getClass());

        assertEquals(
                NbtUtils.compareNbt(expectedMatch, full, true),
                NbtUtils.compareNbt(expectedMatch, plainFiltered, true)
        );
        assertTrue(NbtUtils.compareNbt(expectedMatch, plainFiltered, true));

        assertEquals(
                NbtUtils.compareNbt(expectedMiss, full, true),
                NbtUtils.compareNbt(expectedMiss, plainFiltered, true)
        );
        assertFalse(NbtUtils.compareNbt(expectedMiss, plainFiltered, true));

        for (String pathStr : List.of("Xp", "VillagerData.level", "Pos[1]", "Inventory[0].id", "Brain.memories.home")) {
            NbtPathArgument.NbtPath path = parseNbtPath(pathStr);
            String topKey = EntityNbtFilterBridge.extractTopLevelKey(path);
            assertNotNull(topKey, "Expected topKey for " + pathStr);

            FilteringCompoundTag partial = FilteringCompoundTag.forSingleKey(topKey);
            writeSimulatedEntity(partial, new GuardCounters());
            CompoundTag plainPartial = partial.toPlainCompoundTag();

            assertEquals(path.get(full), path.get(plainPartial), "NbtPath.get mismatch for " + pathStr);
            assertEquals(path.countMatching(full), path.countMatching(plainPartial), "countMatching mismatch for " + pathStr);
        }

        assertNull(EntityNbtFilterBridge.extractTopLevelKey("{Health:20.0f}"));
        assertNull(EntityNbtFilterBridge.extractTopLevelKey("{Health:20.0f}.Xp"));
        assertNull(EntityNbtFilterBridge.extractTopLevelKey(""));
    }

    @Test
    void nbtPathKeyExtractionAndMatchKeysParity() throws Exception {
        // Single-key extraction parity (raw String & NbtPath)
        assertPathKey("Xp", "Xp");
        assertPathKey("VillagerData.level", "VillagerData");
        assertPathKey("VillagerData{level:2}.profession", "VillagerData");
        assertPathKey("Inventory[0].components.\"minecraft:custom_data\"", "Inventory");
        assertPathKey("\"minecraft:custom\"", "minecraft:custom");
        assertPathKey("\"quoted.key\".sub", "quoted.key");
        assertPathKey("'single.quoted'.sub", "single.quoted");
        assertPathKey("\"escaped\\\"quote\".nested[0]", "escaped\"quote");

        assertNull(EntityNbtFilterBridge.extractTopLevelKey((String) null));
        assertNull(EntityNbtFilterBridge.extractTopLevelKey((NbtPathArgument.NbtPath) null));
        assertNull(EntityNbtFilterBridge.extractTopLevelKey("[0]"));
        assertNull(EntityNbtFilterBridge.extractTopLevelKey(".Xp"));
        assertNull(EntityNbtFilterBridge.extractTopLevelKey("\"\""));
        assertNull(EntityNbtFilterBridge.extractTopLevelKey("\"unterminated"));

        // Match-key extraction parity via NbtPath.nodes[0]/nodes[1] + Vanilla TagParser
        assertEquals(Set.of("active_effects"),
                EntityNbtFilterBridge.extractTopLevelKeysForMatch("{active_effects:[{id:\"minecraft:strength\"}]}"));
        assertEquals(Set.of("OnGround", "Health"),
                EntityNbtFilterBridge.extractTopLevelKeysForMatch("{OnGround:1b,Health:20.0f}"));
        assertEquals(Set.of("foo\"bar", "Health"),
                EntityNbtFilterBridge.extractTopLevelKeysForMatch("{\"foo\\\"bar\":1, Health:20.0f}"));
        assertEquals(Set.of("Filter", "Xp"),
                EntityNbtFilterBridge.extractTopLevelKeysForMatch(parseNbtPath("{Filter:1}.Xp")));
        assertEquals(Set.of(),
                EntityNbtFilterBridge.extractTopLevelKeysForMatch(parseNbtPath("{}")));
        assertNull(EntityNbtFilterBridge.extractTopLevelKeysForMatch(parseNbtPath("{Filter:1}[0]")));
        assertEquals(Set.of("VillagerData"),
                EntityNbtFilterBridge.extractTopLevelKeysForMatch(parseNbtPath("VillagerData{level:2}.profession")));

        // Verify ADR-6 mixin invariants on pre-1.21.6
        assertTrue(NbtPathAccess.class.isAssignableFrom(com.mcfjit.turbo.mixin.MixinNbtPath.class));
        assertNotNull(com.mcfjit.turbo.mixin.MixinLivingEntityFilterGuard.class.getDeclaredField("activeEffects"));
        assertThrows(NoSuchFieldException.class,
                () -> com.mcfjit.turbo.mixin.MixinServerPlayerFilterGuard.class.getDeclaredField("DPTURBO$EMPTY_COMPOUND"),
                "Pre-1.21.6 MixinServerPlayerFilterGuard must not share a static mutable CompoundTag");
        assertThrows(NoSuchFieldException.class,
                () -> com.mcfjit.turbo.mixin.MixinPlayerFilterGuard.class.getDeclaredField("DPTURBO$EMPTY_LIST"),
                "Pre-1.21.6 MixinPlayerFilterGuard must not share a static mutable ListTag");
    }

    private static NbtPathArgument.NbtPath parseNbtPath(String rawPath) throws Exception {
        return NbtPathArgument.nbtPath().parse(new StringReader(rawPath));
    }

    private static void assertPathKey(String rawPath, String expectedKey) throws Exception {
        assertEquals(expectedKey, EntityNbtFilterBridge.extractTopLevelKey(rawPath),
                "Raw string extraction failed for: " + rawPath);
        NbtPathArgument.NbtPath mcPath = parseNbtPath(rawPath);
        assertEquals(expectedKey, EntityNbtFilterBridge.extractTopLevelKey(mcPath),
                "NbtPath extraction failed for: " + rawPath);
    }

    @Test
    void shouldSkipKeyAndRemoveRespectFilterState() {
        CompoundTag vanilla = new CompoundTag();
        assertFalse(FilteringCompoundTag.shouldSkipKey(vanilla, "Brain"));
        assertFalse(FilteringCompoundTag.shouldSkipKey(vanilla, "Inventory"));

        FilteringCompoundTag filt = FilteringCompoundTag.forSingleKey("Xp");
        assertFalse(FilteringCompoundTag.shouldSkipKey(filt, "Xp"));
        assertTrue(FilteringCompoundTag.shouldSkipKey(filt, "Brain"));
        assertTrue(FilteringCompoundTag.shouldSkipKey(filt, "Inventory"));

        filt.putInt("Xp", 42);
        filt.putInt("Other", 99);
        assertEquals(1, filt.size());
        filt.remove("Other");
        assertEquals(1, filt.size());
        filt.remove("Xp");
        assertTrue(filt.isEmpty());

        TurboConfig.setAllEnabled(true);
        TurboStats.reset();
        assertTrue(TurboConfig.isNbtFilterEnabled());
    }
}
