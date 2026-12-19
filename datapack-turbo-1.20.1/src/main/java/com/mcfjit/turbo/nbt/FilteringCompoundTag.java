package com.mcfjit.turbo.nbt;

import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.Tag;
import org.jetbrains.annotations.Nullable;

import java.util.HashMap;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * Filtering {@link CompoundTag} subclass for Minecraft 1.20.1 selective entity NBT serialization.
 * <p>
 * In MC 1.20.1, {@link net.minecraft.world.entity.Entity#saveWithoutId(CompoundTag)} writes
 * directly into a {@link CompoundTag} (there is no {@code ValueOutput} abstraction yet), and
 * {@code CompoundTag.putByte/putInt/putString/...} write directly into {@code this.tags} rather
 * than delegating to {@link #put(String, Tag)}. Therefore this subclass overrides EVERY
 * {@code put*} overload to discard unwanted top-level keys with ZERO tag boxing/allocation,
 * while passing wanted keys through with 100% bit-exact Vanilla semantics.
 * <p>
 * Combined with non-intrusive base-class eager-save guards ({@code Entity} Passengers,
 * {@code LivingEntity} Attributes/ActiveEffects/Brain, {@code Player} Inventory/EnderItems,
 * {@code ServerPlayer} RootVehicle/recipeBook) via {@link #shouldSkipKey(CompoundTag, String)},
 * single-key entity reads and {@code @e[nbt={...}]} predicates avoid 90%+ of serialization work
 * for BOTH Vanilla and modded entity subclasses.
 */
public final class FilteringCompoundTag extends CompoundTag {

    @Nullable
    private final String singleKey;
    @Nullable
    private final Set<String> multiKeys;

    private FilteringCompoundTag(@Nullable String singleKey, @Nullable Set<String> multiKeys) {
        super(new HashMap<>(4));
        this.singleKey = singleKey;
        this.multiKeys = multiKeys;
    }

    public static FilteringCompoundTag forSingleKey(String wantedKey) {
        return new FilteringCompoundTag(wantedKey, null);
    }

    public static FilteringCompoundTag forKeys(Set<String> wantedKeys) {
        if (wantedKeys.size() == 1) {
            return new FilteringCompoundTag(wantedKeys.iterator().next(), null);
        }
        return new FilteringCompoundTag(null, wantedKeys);
    }

    public boolean wantsKey(String key) {
        if (this.singleKey != null) {
            return this.singleKey.equals(key);
        }
        return this.multiKeys != null && this.multiKeys.contains(key);
    }

    /**
     * Guard helper used by base-class entity save Mixins to skip expensive eager pre-computations
     * (e.g. {@code Brain.serializeStart}, {@code AttributeMap.save}, {@code Inventory.save},
     * {@code ServerRecipeBook.toNbt}, recursive passenger serialization) whenever the target
     * {@link CompoundTag} is a {@link FilteringCompoundTag} that does not want {@code key}.
     */
    public static boolean shouldSkipKey(@Nullable CompoundTag tag, String key) {
        return (tag instanceof FilteringCompoundTag f) && !f.wantsKey(key);
    }

    /**
     * Unwraps the retained filtered subset (typically 1&ndash;2 entries, zero deep copies) into a
     * genuine {@link CompoundTag} instance. Required because MC 1.20.1
     * {@link net.minecraft.nbt.NbtUtils#compareNbt} checks {@code expected.getClass().equals(actual.getClass())},
     * which returns {@code false} when comparing a {@link CompoundTag} against a subclass.
     */
    public CompoundTag toPlainCompoundTag() {
        CompoundTag plain = new CompoundTag();
        for (String key : this.getAllKeys()) {
            Tag val = this.get(key);
            if (val != null) {
                plain.put(key, val);
            }
        }
        return plain;
    }

    // ---- Override EVERY put* method on MC 1.20.1 CompoundTag ----

    @Override
    @Nullable
    public Tag put(String key, Tag value) {
        if (!wantsKey(key)) return null;
        return super.put(key, value);
    }

    @Override
    public void putByte(String key, byte value) {
        if (wantsKey(key)) super.putByte(key, value);
    }

    @Override
    public void putShort(String key, short value) {
        if (wantsKey(key)) super.putShort(key, value);
    }

    @Override
    public void putInt(String key, int value) {
        if (wantsKey(key)) super.putInt(key, value);
    }

    @Override
    public void putLong(String key, long value) {
        if (wantsKey(key)) super.putLong(key, value);
    }

    @Override
    public void putUUID(String key, UUID value) {
        if (wantsKey(key)) super.putUUID(key, value);
    }

    @Override
    public void putFloat(String key, float value) {
        if (wantsKey(key)) super.putFloat(key, value);
    }

    @Override
    public void putDouble(String key, double value) {
        if (wantsKey(key)) super.putDouble(key, value);
    }

    @Override
    public void putString(String key, String value) {
        if (wantsKey(key)) super.putString(key, value);
    }

    @Override
    public void putByteArray(String key, byte[] value) {
        if (wantsKey(key)) super.putByteArray(key, value);
    }

    @Override
    public void putByteArray(String key, List<Byte> value) {
        if (wantsKey(key)) super.putByteArray(key, value);
    }

    @Override
    public void putIntArray(String key, int[] value) {
        if (wantsKey(key)) super.putIntArray(key, value);
    }

    @Override
    public void putIntArray(String key, List<Integer> value) {
        if (wantsKey(key)) super.putIntArray(key, value);
    }

    @Override
    public void putLongArray(String key, long[] value) {
        if (wantsKey(key)) super.putLongArray(key, value);
    }

    @Override
    public void putLongArray(String key, List<Long> value) {
        if (wantsKey(key)) super.putLongArray(key, value);
    }

    @Override
    public void putBoolean(String key, boolean value) {
        if (wantsKey(key)) super.putBoolean(key, value);
    }
}
