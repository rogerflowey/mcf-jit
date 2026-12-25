package com.mcfjit.turbo.nbt;

/**
 * Intrinsic mutation counter attached directly to {@code PatchedDataComponentMap} (MC &gt;=1.20.5)
 * via {@code MixinPatchedDataComponentMap}. Incremented on every component mutation (1 integer add,
 * zero external map) so {@link EncodedItemStackCache} can validate cached {@code ItemStack} NBT
 * encodings in O(1).
 */
public interface VersionedComponentMap {

    /** Returns the monotonic mutation version of this component map. */
    int dpturbo$getVersion();

    /** Explicitly bumps the mutation version (defensive invalidation hook). */
    void dpturbo$bumpVersion();
}
