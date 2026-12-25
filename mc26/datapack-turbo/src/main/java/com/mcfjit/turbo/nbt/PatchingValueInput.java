package com.mcfjit.turbo.nbt;

import com.mojang.serialization.Codec;
import com.mojang.serialization.MapCodec;
//? if >=26.4 {
import net.minecraft.core.HolderGetter;
//? } else {
//import net.minecraft.core.HolderLookup;
//? }
import net.minecraft.world.level.storage.ValueInput;
import net.minecraft.world.level.storage.ValueInputContextHelper;

import java.util.Objects;
import java.util.Optional;

/**
 * Selective deserialization {@link ValueInput} decorator paired with {@link ExcludingValueOutput}
 * on MC 26.x.
 * <p>
 * Top-level reads targeting keys in {@code excludedMask} return {@link Optional#empty()} / empty
 * input lists in O(1) without invoking any {@link Codec#parse}, while paired Mixin load guards
 * preserve the entity's existing live Java objects for those unmodified heavy subtrees.
 * All non-excluded keys (including all unknown/modded keys) delegate verbatim to {@code delegate}.
 */
public final class PatchingValueInput implements ValueInput {

    private final ValueInput delegate;
    private final ValueInputContextHelper contextHelper;
    private final int excludedMask;

    private PatchingValueInput(ValueInput delegate, ValueInputContextHelper contextHelper, int excludedMask) {
        this.delegate = Objects.requireNonNull(delegate, "delegate");
        this.contextHelper = Objects.requireNonNull(contextHelper, "contextHelper");
        this.excludedMask = excludedMask;
    }

    public static PatchingValueInput of(ValueInput delegate, ValueInputContextHelper contextHelper, int excludedMask) {
        return new PatchingValueInput(delegate, contextHelper, excludedMask);
    }

    public boolean isExcluded(String key) {
        int bit = SelectiveNbtKeys.keyBit(key);
        return bit != 0 && (excludedMask & bit) != 0;
    }

    public boolean isExcludedBit(int bit) {
        return (excludedMask & bit) != 0;
    }

    /**
     * Fast-path guard for Mixin load hooks on {@code Entity.load}, {@code LivingEntity.readAdditionalSaveData},
     * {@code AbstractVillager.readAdditionalSaveData}, and {@code Villager.readAdditionalSaveData}.
     */
    public static boolean shouldSkipKey(ValueInput input, String key) {
        return input instanceof PatchingValueInput p && p.isExcluded(key);
    }

    public static boolean shouldSkipBit(ValueInput input, int bit) {
        return input instanceof PatchingValueInput p && (p.excludedMask & bit) != 0;
    }

    @Override
    public <T> Optional<T> read(String key, Codec<T> codec) {
        if (isExcluded(key)) return Optional.empty();
        return delegate.read(key, codec);
    }

    @Override
    public <T> Optional<T> read(MapCodec<T> codec) {
        return delegate.read(codec);
    }

    @Override
    public Optional<ValueInput> child(String key) {
        if (isExcluded(key)) return Optional.empty();
        return delegate.child(key);
    }

    @Override
    public ValueInput childOrEmpty(String key) {
        if (isExcluded(key)) return contextHelper.empty();
        return delegate.childOrEmpty(key);
    }

    @Override
    public Optional<ValueInputList> childrenList(String key) {
        if (isExcluded(key)) return Optional.empty();
        return delegate.childrenList(key);
    }

    @Override
    public ValueInputList childrenListOrEmpty(String key) {
        if (isExcluded(key)) return contextHelper.emptyList();
        return delegate.childrenListOrEmpty(key);
    }

    @Override
    public <T> Optional<TypedInputList<T>> list(String key, Codec<T> codec) {
        if (isExcluded(key)) return Optional.empty();
        return delegate.list(key, codec);
    }

    @Override
    public <T> TypedInputList<T> listOrEmpty(String key, Codec<T> codec) {
        if (isExcluded(key)) return contextHelper.emptyTypedList();
        return delegate.listOrEmpty(key, codec);
    }

    @Override
    public boolean getBooleanOr(String key, boolean defaultValue) {
        return delegate.getBooleanOr(key, defaultValue);
    }

    @Override
    public byte getByteOr(String key, byte defaultValue) {
        return delegate.getByteOr(key, defaultValue);
    }

    @Override
    public int getShortOr(String key, short defaultValue) {
        return delegate.getShortOr(key, defaultValue);
    }

    @Override
    public Optional<Integer> getInt(String key) {
        return delegate.getInt(key);
    }

    @Override
    public int getIntOr(String key, int defaultValue) {
        return delegate.getIntOr(key, defaultValue);
    }

    @Override
    public long getLongOr(String key, long defaultValue) {
        return delegate.getLongOr(key, defaultValue);
    }

    @Override
    public Optional<Long> getLong(String key) {
        return delegate.getLong(key);
    }

    @Override
    public float getFloatOr(String key, float defaultValue) {
        return delegate.getFloatOr(key, defaultValue);
    }

    @Override
    public double getDoubleOr(String key, double defaultValue) {
        return delegate.getDoubleOr(key, defaultValue);
    }

    @Override
    public Optional<String> getString(String key) {
        return delegate.getString(key);
    }

    @Override
    public String getStringOr(String key, String defaultValue) {
        return delegate.getStringOr(key, defaultValue);
    }

    @Override
    public Optional<int[]> getIntArray(String key) {
        return delegate.getIntArray(key);
    }

    @Override
    //? if >=26.4 {
    public HolderGetter.Provider lookup() {
    //? } else {
    //public HolderLookup.Provider lookup() {
    //? }
        return delegate.lookup();
    }
}
