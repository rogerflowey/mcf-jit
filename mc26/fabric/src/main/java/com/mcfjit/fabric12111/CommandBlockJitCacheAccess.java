package com.mcfjit.fabric12111;

import org.jetbrains.annotations.Nullable;

/**
 * Intrinsic per-{@link net.minecraft.world.level.BaseCommandBlock} inline cache contract
 * implemented via {@code MixinBaseCommandBlock} (zero global {@code HashMap} lookup per tick!).
 */
public interface CommandBlockJitCacheAccess {

    @Nullable
    CommandBlockJitExecutor.CompiledCommandEntry mcfjit$getCachedEntry();

    @Nullable
    String mcfjit$getCachedRawCommand();

    long mcfjit$getCachedGenId();

    @Nullable
    Object mcfjit$getCachedPermKey();

    void mcfjit$setCached(
            @Nullable CommandBlockJitExecutor.CompiledCommandEntry entry,
            @Nullable String rawCommand,
            long genId,
            @Nullable Object permKey
    );

    void mcfjit$invalidateCache();
}
