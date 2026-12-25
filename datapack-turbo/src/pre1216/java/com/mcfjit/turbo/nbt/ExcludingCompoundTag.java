package com.mcfjit.turbo.nbt;

import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.Tag;
import org.jetbrains.annotations.Nullable;

import java.util.List;
import java.util.UUID;

/**
 * Pre-1.21.6 counterpart of {@code ExcludingValueOutput}: a {@link CompoundTag} subclass that
 * drops top-level writes matching {@code excludedMask} ({@link SelectiveNbtKeys}) while retaining
 * all cheap scalar fields, all modified keys, and 100% of unknown/modded entity keys.
 */
public final class ExcludingCompoundTag extends CompoundTag {

    private final int excludedMask;

    private ExcludingCompoundTag(int excludedMask) {
        super();
        this.excludedMask = excludedMask;
    }

    public static ExcludingCompoundTag of(int excludedMask) {
        return new ExcludingCompoundTag(excludedMask);
    }

    public boolean isExcluded(String key) {
        int bit = SelectiveNbtKeys.keyBit(key);
        return bit != 0 && (excludedMask & bit) != 0;
    }

    public int excludedMask() {
        return excludedMask;
    }

    /** Materializes a plain {@link CompoundTag} for Vanilla {@code NbtPath} mutation &amp; parity. */
    public CompoundTag toPlainCompoundTag() {
        CompoundTag plain = new CompoundTag();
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
        return isExcluded(key) ? null : super.put(key, value);
    }

    @Override
    public void putByte(String key, byte value) {
        if (!isExcluded(key)) super.putByte(key, value);
    }

    @Override
    public void putShort(String key, short value) {
        if (!isExcluded(key)) super.putShort(key, value);
    }

    @Override
    public void putInt(String key, int value) {
        if (!isExcluded(key)) super.putInt(key, value);
    }

    @Override
    public void putLong(String key, long value) {
        if (!isExcluded(key)) super.putLong(key, value);
    }

    @Override
    public void putUUID(String key, UUID value) {
        if (!isExcluded(key)) super.putUUID(key, value);
    }

    @Override
    public void putFloat(String key, float value) {
        if (!isExcluded(key)) super.putFloat(key, value);
    }

    @Override
    public void putDouble(String key, double value) {
        if (!isExcluded(key)) super.putDouble(key, value);
    }

    @Override
    public void putString(String key, String value) {
        if (!isExcluded(key)) super.putString(key, value);
    }

    @Override
    public void putByteArray(String key, byte[] value) {
        if (!isExcluded(key)) super.putByteArray(key, value);
    }

    @Override
    public void putByteArray(String key, List<Byte> value) {
        if (!isExcluded(key)) super.putByteArray(key, value);
    }

    @Override
    public void putIntArray(String key, int[] value) {
        if (!isExcluded(key)) super.putIntArray(key, value);
    }

    @Override
    public void putIntArray(String key, List<Integer> value) {
        if (!isExcluded(key)) super.putIntArray(key, value);
    }

    @Override
    public void putLongArray(String key, long[] value) {
        if (!isExcluded(key)) super.putLongArray(key, value);
    }

    @Override
    public void putLongArray(String key, List<Long> value) {
        if (!isExcluded(key)) super.putLongArray(key, value);
    }

    @Override
    public void putBoolean(String key, boolean value) {
        if (!isExcluded(key)) super.putBoolean(key, value);
    }

    @Override
    public void remove(String key) {
        if (!isExcluded(key)) super.remove(key);
    }

    @Override
    public CompoundTag merge(CompoundTag other) {
        if (other == null || other.isEmpty()) {
            return this;
        }
        for (String key : other.getAllKeys()) {
            if (isExcluded(key)) {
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
