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
 * General, zero-special-case top-level filtering {@link ValueOutput} decorator over {@link TagValueOutput}
 * (ADR-6).
 * <p>
 * During {@code Entity.saveWithoutId(ValueOutput)} (and any {@code addAdditionalSaveData(ValueOutput)}
 * override across Vanilla or modded entities), every top-level key NOT in the wanted key set is
 * short-circuited in O(1) before any {@link Codec#encodeStart} invocation or nested NBT tag allocation.
 * Wanted nested structures ({@link #child}, {@link #childrenList}, {@link #list}) return the underlying
 * {@link TagValueOutput}'s native handles directly with zero additional wrapping overhead.
 * <p>
 * Explicitly overrides every method on {@link ValueOutput} (including Fabric API's default
 * {@code putLongArray} / {@code putByteArray} extensions) and prunes keyless {@link MapCodec} writes
 * via explicit {@link TagValueOutput#discard(String)} rather than assuming mutable {@code keySet()}.
 */
public final class FilteringValueOutput implements ValueOutput {

    private final TagValueOutput delegate;
    // Fast-path: when singleWantedKey != null, wantedKeys is null (direct String.equals, zero Set overhead)
    private final @Nullable String singleWantedKey;
    private final @Nullable Set<String> wantedKeys;
    private final boolean emptyFilter;

    private FilteringValueOutput(
            TagValueOutput delegate,
            @Nullable String singleWantedKey,
            @Nullable Set<String> wantedKeys,
            boolean emptyFilter
    ) {
        this.delegate = delegate;
        this.singleWantedKey = singleWantedKey;
        this.wantedKeys = wantedKeys;
        this.emptyFilter = emptyFilter;
    }

    /**
     * Creates a single-key filter that only forwards top-level writes matching {@code wantedKey}.
     */
    public static FilteringValueOutput forSingleKey(TagValueOutput delegate, String wantedKey) {
        Objects.requireNonNull(delegate, "delegate");
        Objects.requireNonNull(wantedKey, "wantedKey");
        return new FilteringValueOutput(delegate, wantedKey, null, false);
    }

    /**
     * Creates a multi-key filter that only forwards top-level writes matching {@code wantedKeys}.
     * Automatically specializes size-0 and size-1 sets to avoid hash lookups.
     */
    public static FilteringValueOutput forKeys(TagValueOutput delegate, Set<String> wantedKeys) {
        Objects.requireNonNull(delegate, "delegate");
        Objects.requireNonNull(wantedKeys, "wantedKeys");
        int size = wantedKeys.size();
        if (size == 0) {
            return new FilteringValueOutput(delegate, null, null, true);
        }
        if (size == 1) {
            String only = wantedKeys.iterator().next();
            Objects.requireNonNull(only, "wantedKey");
            return new FilteringValueOutput(delegate, only, null, false);
        }
        return new FilteringValueOutput(delegate, null, wantedKeys, false);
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
     * Fast-path guard for eager pre-computation sites in {@code Entity.saveWithoutId} /
     * {@code addAdditionalSaveData}.
     */
    public static boolean shouldSkipKey(ValueOutput output, String key) {
        return output == NoOpValueOutput.INSTANCE
                || (output instanceof FilteringValueOutput f && !f.wants(key))
                || (output instanceof ExcludingValueOutput e && e.isExcluded(key));
    }

    @Override
    public <T> void store(String key, Codec<T> codec, T value) {
        if (isWanted(key)) {
            delegate.store(key, codec, value);
        }
    }

    @Override
    public <T> void storeNullable(String key, Codec<T> codec, @Nullable T value) {
        if (value != null && isWanted(key)) {
            delegate.storeNullable(key, codec, value);
        }
    }

    /**
     * Conservatively handles keyless {@link MapCodec} writes so NO wanted top-level key can ever
     * be silently dropped, then prunes any unwanted top-level keys via explicit
     * {@link TagValueOutput#discard(String)} (never assuming {@code buildResult().keySet()} is mutable).
     */
    @Override
    public <T> void store(MapCodec<T> codec, T value) {
        if (emptyFilter) return;
        delegate.store(codec, value);
        Set<String> keys = delegate.buildResult().keySet();
        if (!keys.isEmpty()) {
            List<String> unwanted = null;
            for (String k : keys) {
                if (!isWanted(k)) {
                    if (unwanted == null) {
                        unwanted = new ArrayList<>(keys.size());
                    }
                    unwanted.add(k);
                }
            }
            if (unwanted != null) {
                for (int i = 0, n = unwanted.size(); i < n; i++) {
                    delegate.discard(unwanted.get(i));
                }
            }
        }
    }

    @Override
    public void putBoolean(String key, boolean value) {
        if (isWanted(key)) {
            delegate.putBoolean(key, value);
        }
    }

    @Override
    public void putByte(String key, byte value) {
        if (isWanted(key)) {
            delegate.putByte(key, value);
        }
    }

    @Override
    public void putShort(String key, short value) {
        if (isWanted(key)) {
            delegate.putShort(key, value);
        }
    }

    @Override
    public void putInt(String key, int value) {
        if (isWanted(key)) {
            delegate.putInt(key, value);
        }
    }

    @Override
    public void putLong(String key, long value) {
        if (isWanted(key)) {
            delegate.putLong(key, value);
        }
    }

    @Override
    public void putFloat(String key, float value) {
        if (isWanted(key)) {
            delegate.putFloat(key, value);
        }
    }

    @Override
    public void putDouble(String key, double value) {
        if (isWanted(key)) {
            delegate.putDouble(key, value);
        }
    }

    @Override
    public void putString(String key, String value) {
        if (isWanted(key)) {
            delegate.putString(key, value);
        }
    }

    @Override
    public void putIntArray(String key, int[] value) {
        if (isWanted(key)) {
            delegate.putIntArray(key, value);
        }
    }

    @Override
    public void putLongArray(String key, long[] value) {
        if (isWanted(key)) {
            delegate.putLongArray(key, value);
        }
    }

    @Override
    public void putByteArray(String key, byte[] value) {
        if (isWanted(key)) {
            delegate.putByteArray(key, value);
        }
    }

    @Override
    public ValueOutput child(String key) {
        return isWanted(key) ? delegate.child(key) : NoOpValueOutput.INSTANCE;
    }

    @Override
    public ValueOutputList childrenList(String key) {
        return isWanted(key) ? delegate.childrenList(key) : NoOpValueOutput.NoOpValueOutputList.INSTANCE;
    }

    @Override
    public <T> TypedOutputList<T> list(String key, Codec<T> codec) {
        return isWanted(key) ? delegate.list(key, codec) : NoOpValueOutput.NoOpTypedOutputList.instance();
    }

    @Override
    public void discard(String key) {
        if (isWanted(key)) {
            delegate.discard(key);
        }
    }

    @Override
    public boolean isEmpty() {
        return delegate.isEmpty();
    }

    public CompoundTag buildResult() {
        return delegate.buildResult();
    }
}
