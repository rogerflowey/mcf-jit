package com.mcfjit.turbo.nbt;

import net.minecraft.nbt.CompoundTag;
import org.jetbrains.annotations.Nullable;

/**
 * Intrinsic per-{@code ItemStack} transient NBT encoding cache (MC &gt;=1.20.5) attached directly
 * via {@code MixinItemStack}. Eliminates any external global {@code HashMap} and stores ONLY a
 * monotonic integer {@code regEpoch} (zero strong {@code RegistryOps}/{@code HolderLookup.Provider}
 * pinning across {@code /reload}) — cached tags are garbage-collected automatically with their
 * owning {@code ItemStack} and invalidated in O(1) whenever {@code count},
 * {@link VersionedComponentMap#dpturbo$getVersion()}, or {@code regEpoch} changes.
 */
public interface EncodedItemStackCache {

    /**
     * Returns {@code true} iff this stack's underlying component map implements
     * {@link VersionedComponentMap} (so component mutations are guaranteed to bump version).
     */
    boolean dpturbo$isComponentVersioned();

    /** Returns the current mutation version of this stack's component map. */
    int dpturbo$getComponentVersion();

    /**
     * Returns the cached immutable-by-convention {@link CompoundTag} if {@code count},
     * {@code compVer}, and {@code regEpoch} all match (with {@code regEpoch != 0}), or
     * {@code null} on cache miss. Callers MUST return {@code .copy()} before exposing or
     * mutating the tag.
     */
    @Nullable
    CompoundTag dpturbo$getCachedEncodedTag(int count, int compVer, int regEpoch);

    /** Stores a newly encoded {@link CompoundTag} alongside its validation tuple. */
    void dpturbo$setCachedEncodedTag(CompoundTag tag, int count, int compVer, int regEpoch);

    /** Explicitly invalidates any cached encoded tag on this stack. */
    void dpturbo$invalidateEncodedTag();
}
