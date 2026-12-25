package com.mcfjit.turbo.nbt;

import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.Tag;
import org.jetbrains.annotations.Nullable;

import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * General, zero-special-case top-level filtering {@link CompoundTag} for Minecraft {@code < 1.21.6}
 * (where {@code Entity.saveWithoutId(CompoundTag)} writes directly into a {@link CompoundTag}).
 * <p>
 * Overrides every mutating {@code put*} method on {@link CompoundTag} (plus {@link #merge} and
 * {@link #remove}) so unwanted top-level keys are dropped in O(1) without allocating wrapper
 * primitive/array tags or growing the backing map, while wanted top-level keys retain their exact
 * Vanilla nested {@link Tag} representations bit-for-bit.
 * <p>
 * Pairs with minimal base-class eager-save guards ({@code MixinEntityFilterGuard},
 * {@code MixinLivingEntityFilterGuard}, {@code MixinPlayerFilterGuard}, and
 * {@code MixinServerPlayerFilterGuard}) via {@link #shouldSkipKey(CompoundTag, String)}.
 */
public final class FilteringCompoundTag extends CompoundTag {

    private final @Nullable String singleWantedKey;
    private final @Nullable Set<String> wantedKeys;
    private final boolean emptyFilter;

    private FilteringCompoundTag(
            @Nullable String singleWantedKey,
            @Nullable Set<String> wantedKeys,
            boolean emptyFilter
    ) {
        super();
        this.singleWantedKey = singleWantedKey;
        this.wantedKeys = wantedKeys;
        this.emptyFilter = emptyFilter;
    }

    /**
     * Creates a single-key filter that only retains top-level writes matching {@code wantedKey}.
     */
    public static FilteringCompoundTag forSingleKey(String wantedKey) {
        Objects.requireNonNull(wantedKey, "wantedKey");
        return new FilteringCompoundTag(wantedKey, null, false);
    }

    /**
     * Creates a multi-key filter that only retains top-level writes matching {@code wantedKeys}.
     * Specializes size-0 and size-1 sets to avoid {@link Set} lookups on hot paths.
     */
    public static FilteringCompoundTag forKeys(Set<String> wantedKeys) {
        Objects.requireNonNull(wantedKeys, "wantedKeys");
        int size = wantedKeys.size();
        if (size == 0) {
            return new FilteringCompoundTag(null, null, true);
        }
        if (size == 1) {
            String only = wantedKeys.iterator().next();
            Objects.requireNonNull(only, "wantedKey");
            return new FilteringCompoundTag(only, null, false);
        }
        return new FilteringCompoundTag(null, wantedKeys, false);
    }

    /**
     * Returns {@code true} if {@code key} is requested by this filter.
     */
    public boolean wants(String key) {
        if (emptyFilter) return false;
        if (singleWantedKey != null) return singleWantedKey.equals(key);
        return wantedKeys.contains(key);
    }

    /**
     * Alias for {@link #wants(String)}.
     */
    public boolean isWanted(String key) {
        return wants(key);
    }

    /**
     * Fast-path guard for eager pre-computation sites in {@code Entity.saveWithoutId(CompoundTag)}
     * and base-class {@code addAdditionalSaveData(CompoundTag)} overrides (e.g. {@code Passengers},
     * {@code Brain}, {@code attributes}, {@code active_effects}, {@code Inventory},
     * {@code EnderItems}, {@code recipeBook}, {@code RootVehicle}, {@code ender_pearls}).
     * <p>
     * Returns {@code true} iff {@code nbt} is a {@link FilteringCompoundTag} that does not want
     * {@code key}. For plain Vanilla {@link CompoundTag} instances, returns {@code false} in ~1 ns.
     */
    public static boolean shouldSkipKey(CompoundTag nbt, String key) {
        return (nbt instanceof FilteringCompoundTag f && !f.wants(key))
                || (nbt instanceof ExcludingCompoundTag e && e.isExcluded(key));
    }

    /**
     * Materializes a genuine {@link CompoundTag} (exact {@code CompoundTag.class}) containing
     * only the retained top-level entries.
     * <p>
     * Required because {@link net.minecraft.nbt.NbtUtils#compareNbt} checks
     * {@code expected.getClass().equals(actual.getClass())}, which would reject a
     * {@link FilteringCompoundTag} subclass when compared against a plain {@link CompoundTag}.
     */
    public CompoundTag toPlainCompoundTag() {
        CompoundTag plain = new CompoundTag();
        if (this.emptyFilter || super.isEmpty()) {
            return plain;
        }
        if (this.singleWantedKey != null) {
            Tag val = super.get(this.singleWantedKey);
            if (val != null) {
                plain.put(this.singleWantedKey, val);
            }
            return plain;
        }
        for (String key : super.getAllKeys()) {
            Tag val = super.get(key);
            if (val != null) {
                plain.put(key, val);
            }
        }
        return plain;
    }

    @Override
    @Nullable
    public Tag put(String key, Tag value) {
        if (!wants(key)) {
            return null;
        }
        return super.put(key, value);
    }

    @Override
    public void putByte(String key, byte value) {
        if (wants(key)) {
            super.putByte(key, value);
        }
    }

    @Override
    public void putShort(String key, short value) {
        if (wants(key)) {
            super.putShort(key, value);
        }
    }

    @Override
    public void putInt(String key, int value) {
        if (wants(key)) {
            super.putInt(key, value);
        }
    }

    @Override
    public void putLong(String key, long value) {
        if (wants(key)) {
            super.putLong(key, value);
        }
    }

    @Override
    public void putUUID(String key, UUID value) {
        if (wants(key)) {
            super.putUUID(key, value);
        }
    }

    @Override
    public void putFloat(String key, float value) {
        if (wants(key)) {
            super.putFloat(key, value);
        }
    }

    @Override
    public void putDouble(String key, double value) {
        if (wants(key)) {
            super.putDouble(key, value);
        }
    }

    @Override
    public void putString(String key, String value) {
        if (wants(key)) {
            super.putString(key, value);
        }
    }

    @Override
    public void putByteArray(String key, byte[] value) {
        if (wants(key)) {
            super.putByteArray(key, value);
        }
    }

    @Override
    public void putByteArray(String key, List<Byte> value) {
        if (wants(key)) {
            super.putByteArray(key, value);
        }
    }

    @Override
    public void putIntArray(String key, int[] value) {
        if (wants(key)) {
            super.putIntArray(key, value);
        }
    }

    @Override
    public void putIntArray(String key, List<Integer> value) {
        if (wants(key)) {
            super.putIntArray(key, value);
        }
    }

    @Override
    public void putLongArray(String key, long[] value) {
        if (wants(key)) {
            super.putLongArray(key, value);
        }
    }

    @Override
    public void putLongArray(String key, List<Long> value) {
        if (wants(key)) {
            super.putLongArray(key, value);
        }
    }

    @Override
    public void putBoolean(String key, boolean value) {
        if (wants(key)) {
            super.putBoolean(key, value);
        }
    }

    @Override
    public void remove(String key) {
        if (wants(key)) {
            super.remove(key);
        }
    }

    @Override
    public CompoundTag merge(CompoundTag other) {
        if (emptyFilter || other == null || other.isEmpty()) {
            return this;
        }
        for (String key : other.getAllKeys()) {
            if (!wants(key)) {
                continue;
            }
            Tag val = other.get(key);
            if (val == null) continue;
            if (val.getId() == Tag.TAG_COMPOUND) {
                if (this.contains(key, Tag.TAG_COMPOUND)) {
                    this.getCompound(key).merge((CompoundTag) val);
                } else {
                    super.put(key, val.copy());
                }
            } else {
                super.put(key, val.copy());
            }
        }
        return this;
    }
}
