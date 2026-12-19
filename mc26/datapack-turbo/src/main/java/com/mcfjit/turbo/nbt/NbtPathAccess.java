package com.mcfjit.turbo.nbt;

import org.jetbrains.annotations.Nullable;

import java.util.Set;

/**
 * Duck interface applied to {@link net.minecraft.commands.arguments.NbtPathArgument.NbtPath}
 * providing O(1) direct access to parsed {@code nodes} and memoized top-level root key(s)
 * on the {@code NbtPath} instance itself (ADR-6).
 */
public interface NbtPathAccess {

    @Nullable
    Object[] dpturbo$getNodes();

    boolean dpturbo$isTopKeyCached();

    @Nullable
    String dpturbo$getCachedTopKey();

    void dpturbo$cacheTopKey(@Nullable String key);

    boolean dpturbo$isMatchKeysCached();

    @Nullable
    Set<String> dpturbo$getCachedMatchKeys();

    void dpturbo$cacheMatchKeys(@Nullable Set<String> keys);
}
