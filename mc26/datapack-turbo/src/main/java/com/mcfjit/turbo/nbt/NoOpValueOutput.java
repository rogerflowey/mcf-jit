package com.mcfjit.turbo.nbt;

import com.mojang.serialization.Codec;
import com.mojang.serialization.MapCodec;
import net.minecraft.world.level.storage.ValueOutput;
import org.jetbrains.annotations.Nullable;

/**
 * Zero-allocation no-op {@link ValueOutput} singletons used by {@link FilteringValueOutput}
 * to sink unwanted nested compounds and lists without invoking any {@link Codec} encoders
 * or allocating any NBT tags.
 * <p>
 * Explicitly overrides every method on {@link ValueOutput} (including Fabric API's default
 * {@code putLongArray} / {@code putByteArray} extensions).
 */
public final class NoOpValueOutput implements ValueOutput {

    public static final NoOpValueOutput INSTANCE = new NoOpValueOutput();

    private NoOpValueOutput() {}

    @Override
    public <T> void store(String key, Codec<T> codec, T value) {
        // Intentional no-op: skips Codec.encodeStart and NBT allocation
    }

    @Override
    public <T> void storeNullable(String key, Codec<T> codec, @Nullable T value) {
        // Intentional no-op
    }

    @Override
    public <T> void store(MapCodec<T> codec, T value) {
        // Intentional no-op
    }

    @Override
    public void putBoolean(String key, boolean value) {}

    @Override
    public void putByte(String key, byte value) {}

    @Override
    public void putShort(String key, short value) {}

    @Override
    public void putInt(String key, int value) {}

    @Override
    public void putLong(String key, long value) {}

    @Override
    public void putFloat(String key, float value) {}

    @Override
    public void putDouble(String key, double value) {}

    @Override
    public void putString(String key, String value) {}

    @Override
    public void putIntArray(String key, int[] value) {}

    @Override
    public void putLongArray(String key, long[] value) {}

    @Override
    public void putByteArray(String key, byte[] value) {}

    @Override
    public ValueOutput child(String key) {
        return INSTANCE;
    }

    @Override
    public ValueOutputList childrenList(String key) {
        return NoOpValueOutputList.INSTANCE;
    }

    @Override
    public <T> TypedOutputList<T> list(String key, Codec<T> codec) {
        return NoOpTypedOutputList.instance();
    }

    @Override
    public void discard(String key) {}

    @Override
    public boolean isEmpty() {
        return true;
    }

    /**
     * Zero-allocation no-op {@link ValueOutput.ValueOutputList} singleton.
     */
    public static final class NoOpValueOutputList implements ValueOutputList {

        public static final NoOpValueOutputList INSTANCE = new NoOpValueOutputList();

        private NoOpValueOutputList() {}

        @Override
        public ValueOutput addChild() {
            return NoOpValueOutput.INSTANCE;
        }

        @Override
        public void discardLast() {}

        @Override
        public boolean isEmpty() {
            return true;
        }
    }

    /**
     * Zero-allocation no-op {@link ValueOutput.TypedOutputList} singleton.
     */
    public static final class NoOpTypedOutputList<T> implements TypedOutputList<T> {

        public static final NoOpTypedOutputList<?> INSTANCE = new NoOpTypedOutputList<>();

        private NoOpTypedOutputList() {}

        @SuppressWarnings("unchecked")
        public static <T> TypedOutputList<T> instance() {
            return (TypedOutputList<T>) INSTANCE;
        }

        @Override
        public void add(T value) {
            // Intentional no-op: skips Codec.encodeStart and ListTag mutation
        }

        @Override
        public boolean isEmpty() {
            return true;
        }
    }
}
