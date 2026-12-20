package com.mcfjit.turbo.mixin;

import com.mcfjit.turbo.nbt.NbtPathAccess;
import net.minecraft.commands.arguments.NbtPathArgument;
import org.jetbrains.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;

import java.util.Set;

/**
 * Mixin applying {@link NbtPathAccess} to {@link NbtPathArgument.NbtPath} so extracted
 * top-level key(s) are memoized directly on each {@code NbtPath} instance (ADR-6).
 */
@Mixin(NbtPathArgument.NbtPath.class)
public abstract class MixinNbtPath implements NbtPathAccess {

    @Unique
    private boolean dpturbo$topKeyCached;

    @Unique
    @Nullable
    private String dpturbo$cachedTopKey;

    @Unique
    private boolean dpturbo$matchKeysCached;

    @Unique
    @Nullable
    private Set<String> dpturbo$cachedMatchKeys;

    @Override
    public boolean dpturbo$isTopKeyCached() {
        return this.dpturbo$topKeyCached;
    }

    @Override
    @Nullable
    public String dpturbo$getCachedTopKey() {
        return this.dpturbo$cachedTopKey;
    }

    @Override
    public void dpturbo$cacheTopKey(@Nullable String key) {
        this.dpturbo$cachedTopKey = key;
        this.dpturbo$topKeyCached = true;
    }

    @Override
    public boolean dpturbo$isMatchKeysCached() {
        return this.dpturbo$matchKeysCached;
    }

    @Override
    @Nullable
    public Set<String> dpturbo$getCachedMatchKeys() {
        return this.dpturbo$cachedMatchKeys;
    }

    @Override
    public void dpturbo$cacheMatchKeys(@Nullable Set<String> keys) {
        this.dpturbo$cachedMatchKeys = keys;
        this.dpturbo$matchKeysCached = true;
    }
}
