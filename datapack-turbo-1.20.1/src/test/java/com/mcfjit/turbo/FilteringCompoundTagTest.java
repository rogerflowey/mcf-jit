package com.mcfjit.turbo;

import com.mcfjit.turbo.nbt.EntityNbtFilterBridge;
import com.mcfjit.turbo.nbt.FilteringCompoundTag;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.IntTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.StringTag;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class FilteringCompoundTagTest {

    @Test
    void singleKeyFilterRetainsOnlyTargetAndSkipsAllOtherPutOverloads() {
        FilteringCompoundTag tag = FilteringCompoundTag.forSingleKey("Health");

        assertFalse(FilteringCompoundTag.shouldSkipKey(tag, "Health"));
        assertTrue(FilteringCompoundTag.shouldSkipKey(tag, "Brain"));
        assertTrue(FilteringCompoundTag.shouldSkipKey(tag, "Inventory"));
        assertTrue(FilteringCompoundTag.shouldSkipKey(tag, "recipeBook"));
        assertFalse(FilteringCompoundTag.shouldSkipKey(new CompoundTag(), "Brain"));

        tag.putFloat("Health", 18.5f);
        tag.putByte("OnGround", (byte) 1);
        tag.putShort("Fire", (short) -1);
        tag.putInt("Xp", 42);
        tag.putLong("Time", 123456L);
        tag.putUUID("UUID", UUID.randomUUID());
        tag.putDouble("Fall", 0.5);
        tag.putString("Dimension", "minecraft:overworld");
        tag.putByteArray("Bytes", new byte[]{1, 2});
        tag.putByteArray("ByteList", List.of((byte) 3));
        tag.putIntArray("Ints", new int[]{4, 5});
        tag.putIntArray("IntList", List.of(6));
        tag.putLongArray("Longs", new long[]{7L});
        tag.putLongArray("LongList", List.of(8L));
        tag.putBoolean("Silent", true);
        ListTag lt = new ListTag();
        lt.add(StringTag.valueOf("a"));
        tag.put("Tags", lt);

        assertEquals(1, tag.size());
        assertTrue(tag.contains("Health"));
        assertEquals(18.5f, tag.getFloat("Health"));
        assertFalse(tag.contains("OnGround"));
        assertFalse(tag.contains("UUID"));
        assertFalse(tag.contains("Tags"));
    }

    @Test
    void multiKeyFilterRetainsExactWantedSubset() {
        FilteringCompoundTag tag = FilteringCompoundTag.forKeys(Set.of("Pos", "Tags", "CustomName"));
        tag.putInt("Xp", 10);
        tag.put("Pos", IntTag.valueOf(1));
        tag.putString("CustomName", "\"Hero\"");
        tag.putBoolean("NoGravity", true);

        assertEquals(2, tag.size());
        assertTrue(tag.contains("Pos"));
        assertTrue(tag.contains("CustomName"));
        assertFalse(tag.contains("Xp"));
        assertFalse(tag.contains("NoGravity"));
    }

    @Test
    void nbtPathTopKeyExtractionMatchesVanillaLexer() {
        assertEquals("Health", EntityNbtFilterBridge.extractTopLevelKey("Health"));
        assertEquals("Pos", EntityNbtFilterBridge.extractTopLevelKey("Pos[1]"));
        assertEquals("VillagerData", EntityNbtFilterBridge.extractTopLevelKey("VillagerData.level"));
        assertEquals("VillagerData", EntityNbtFilterBridge.extractTopLevelKey("VillagerData{level:2}.profession"));
        assertEquals("Inventory", EntityNbtFilterBridge.extractTopLevelKey("Inventory[0].tag.CustomModelData"));
        assertEquals("quoted.key", EntityNbtFilterBridge.extractTopLevelKey("\"quoted.key\".sub"));
        assertEquals("single.key", EntityNbtFilterBridge.extractTopLevelKey("'single.key'[0]"));
        assertNull(EntityNbtFilterBridge.extractTopLevelKey("{Health:20.0f}"));
        assertNull(EntityNbtFilterBridge.extractTopLevelKey("{Health:20.0f}.Pos"));
        assertNull(EntityNbtFilterBridge.extractTopLevelKey("[0]"));
        assertNull(EntityNbtFilterBridge.extractTopLevelKey(""));
        assertNull(EntityNbtFilterBridge.extractTopLevelKey((String) null));

        // Root compound filter key extraction for execute if/unless data entity
        assertEquals(Set.of("ActiveEffects"), EntityNbtFilterBridge.extractTopLevelKeysForMatch(
                "{ActiveEffects:[{Id:5b}]}"));
        assertEquals(Set.of("OnGround", "Health"), EntityNbtFilterBridge.extractTopLevelKeysForMatch(
                "{OnGround:1b,Health:20.0f}"));
        assertEquals(Set.of("Filter", "Xp"), EntityNbtFilterBridge.extractTopLevelKeysForMatch("{Filter:1}.Xp"));
        assertEquals(Set.of(), EntityNbtFilterBridge.extractTopLevelKeysForMatch("{}"));
    }

    @Test
    void plainUnwrappedTagMatchesVanillaNbtUtilsCompareNbt() {
        FilteringCompoundTag filtered = FilteringCompoundTag.forKeys(Set.of("NoGravity", "CustomName"));
        filtered.putBoolean("NoGravity", true);
        filtered.putString("CustomName", "{\"text\":\"BenchTarget\"}");
        filtered.putInt("PortalCooldown", 0);

        CompoundTag expected = new CompoundTag();
        expected.putBoolean("NoGravity", true);
        expected.putString("CustomName", "{\"text\":\"BenchTarget\"}");

        // Direct comparison against FilteringCompoundTag fails Vanilla's exact-class check;
        // unwrapping to a plain CompoundTag restores 100% NbtUtils.compareNbt parity!
        CompoundTag plain = filtered.toPlainCompoundTag();
        assertEquals(CompoundTag.class, plain.getClass());
        assertTrue(net.minecraft.nbt.NbtUtils.compareNbt(expected, plain, true));

        CompoundTag mismatch = new CompoundTag();
        mismatch.putString("CustomName", "{\"text\":\"Other\"}");
        assertFalse(net.minecraft.nbt.NbtUtils.compareNbt(mismatch, plain, true));
    }

    @Test
    void p1_02_extractTopLevelKeysForMatchBailsOutOnSnbtEscapes() {
        assertNull(com.mcfjit.turbo.nbt.EntityNbtFilterBridge.extractTopLevelKeysForMatch("{\"\\u0048ealth\":20.0f}"));
        assertNull(com.mcfjit.turbo.nbt.EntityNbtFilterBridge.extractTopLevelKeysForMatch("{\"foo\\nbar\":1}"));
        assertEquals(Set.of("foo\"bar", "Health"),
                com.mcfjit.turbo.nbt.EntityNbtFilterBridge.extractTopLevelKeysForMatch("{\"foo\\\"bar\":1, Health:20.0f}"));
    }
}
