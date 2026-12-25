package com.mcfjit.turbo.nbt;

import com.mojang.serialization.Codec;
import com.mojang.serialization.MapCodec;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.world.level.storage.TagValueOutput;
import net.minecraft.world.level.storage.ValueOutput;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * Dual of {@link FilteringValueOutput} for selective NBT writes on MC {@code >= 1.21.6}:
 * drops top-level writes matching an {@code excludedMask} of unmodified heavy subtrees
 * ({@link SelectiveNbtKeys}) while forwarding every other key — including all cheap scalar
 * fields, all modified keys, and 100% of unknown/modded keys — directly to {@link TagValueOutput}.
 */
public final class ExcludingValueOutput implements ValueOutput {

    private final TagValueOutput delegate;
    private final int excludedMask;

    private ExcludingValueOutput(TagValueOutput delegate, int excludedMask) {
        this.delegate = Objects.requireNonNull(delegate, "delegate");
        this.excludedMask = excludedMask;
    }

    public static ExcludingValueOutput of(TagValueOutput delegate, int excludedMask) {
        return new ExcludingValueOutput(delegate, excludedMask);
    }

    public boolean isExcluded(String key) {
        int bit = SelectiveNbtKeys.keyBit(key);
        return bit != 0 && (excludedMask & bit) != 0;
    }

    public int excludedMask() {
        return excludedMask;
    }

    @Override
    public <T> void store(String key, Codec<T> codec, T value) {
        if (!isExcluded(key)) {
            delegate.store(key, codec, value);
        }
    }

    @Override
    public <T> void storeNullable(String key, Codec<T> codec, @Nullable T value) {
        if (value != null && !isExcluded(key)) {
            delegate.storeNullable(key, codec, value);
        }
    }

    @Override
    public <T> void store(MapCodec<T> codec, T value) {
        delegate.store(codec, value);
        Set<String> keys = delegate.buildResult().keySet();
        if (!keys.isEmpty()) {
            List<String> toDiscard = null;
            for (String k : keys) {
                if (isExcluded(k)) {
                    if (toDiscard == null) {
                        toDiscard = new ArrayList<>(4);
                    }
                    toDiscard.add(k);
                }
            }
            if (toDiscard != null) {
                for (int i = 0, n = toDiscard.size(); i < n; i++) {
                    delegate.discard(toDiscard.get(i));
                }
            }
        }
    }

    @Override
    public void putBoolean(String key, boolean value) {
        if (!isExcluded(key)) delegate.putBoolean(key, value);
    }

    @Override
    public void putByte(String key, byte value) {
        if (!isExcluded(key)) delegate.putByte(key, value);
    }

    @Override
    public void putShort(String key, short value) {
        if (!isExcluded(key)) delegate.putShort(key, value);
    }

    @Override
    public void putInt(String key, int value) {
        if (!isExcluded(key)) delegate.putInt(key, value);
    }

    @Override
    public void putLong(String key, long value) {
        if (!isExcluded(key)) delegate.putLong(key, value);
    }

    @Override
    public void putFloat(String key, float value) {
        if (!isExcluded(key)) delegate.putFloat(key, value);
    }

    @Override
    public void putDouble(String key, double value) {
        if (!isExcluded(key)) delegate.putDouble(key, value);
    }

    @Override
    public void putString(String key, String value) {
        if (!isExcluded(key)) delegate.putString(key, value);
    }

    @Override
    public void putIntArray(String key, int[] value) {
        if (!isExcluded(key)) delegate.putIntArray(key, value);
    }

    @Override
    public void putLongArray(String key, long[] value) {
        if (!isExcluded(key)) delegate.putLongArray(key, value);
    }

    @Override
    public void putByteArray(String key, byte[] value) {
        if (!isExcluded(key)) delegate.putByteArray(key, value);
    }

    @Override
    public ValueOutput child(String key) {
        return isExcluded(key) ? NoOpValueOutput.INSTANCE : delegate.child(key);
    }

    @Override
    public ValueOutputList childrenList(String key) {
        return isExcluded(key) ? NoOpValueOutput.NoOpValueOutputList.INSTANCE : delegate.childrenList(key);
    }

    @Override
    public <T> TypedOutputList<T> list(String key, Codec<T> codec) {
        return isExcluded(key) ? NoOpValueOutput.NoOpTypedOutputList.instance() : delegate.list(key, codec);
    }

    @Override
    public void discard(String key) {
        if (!isExcluded(key)) delegate.discard(key);
    }

    @Override
    public boolean isEmpty() {
        return delegate.isEmpty();
    }

    public CompoundTag buildResult() {
        return delegate.buildResult();
    }
}
