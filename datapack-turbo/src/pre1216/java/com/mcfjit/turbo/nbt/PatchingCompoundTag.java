package com.mcfjit.turbo.nbt;

import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.Tag;

/**
 * Pre-1.21.6 counterpart of {@code PatchingValueInput}: carries the {@code excludedMask}
 * on a {@link CompoundTag} passed to {@code Entity.load(CompoundTag)} so Mixin load guards
 * preserve unmodified heavy subtrees ({@code Inventory}, {@code Gossips}, {@code Brain} refresh)
 * while omitting excluded keys from {@code contains}/{@code get} lookups.
 */
public final class PatchingCompoundTag extends CompoundTag {

    private final int excludedMask;

    private PatchingCompoundTag(CompoundTag source, int excludedMask) {
        super();
        this.excludedMask = excludedMask;
        for (String key : source.getAllKeys()) {
            int bit = SelectiveNbtKeys.keyBit(key);
            if (bit != 0 && (excludedMask & bit) != 0) {
                continue;
            }
            Tag val = source.get(key);
            if (val != null) {
                super.put(key, val);
            }
        }
    }

    public static PatchingCompoundTag of(CompoundTag source, int excludedMask) {
        return new PatchingCompoundTag(source, excludedMask);
    }

    public boolean isExcluded(String key) {
        int bit = SelectiveNbtKeys.keyBit(key);
        return bit != 0 && (excludedMask & bit) != 0;
    }

    public static boolean shouldSkipKey(CompoundTag nbt, String key) {
        return nbt instanceof PatchingCompoundTag p && p.isExcluded(key);
    }

    public static boolean shouldSkipBit(CompoundTag nbt, int bit) {
        return nbt instanceof PatchingCompoundTag p && (p.excludedMask & bit) != 0;
    }
}
