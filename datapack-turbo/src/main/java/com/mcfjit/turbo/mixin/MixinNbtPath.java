package com.mcfjit.turbo.mixin;

import com.mcfjit.turbo.nbt.NbtPathAccess;
import it.unimi.dsi.fastutil.objects.Object2IntMap;
import net.minecraft.commands.arguments.NbtPathArgument;
import org.jetbrains.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Coerce;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.Set;

/**
 * Captures the already-parsed {@code nodes} array of {@link NbtPathArgument.NbtPath} and caches
 * extracted top-level key(s) directly on the {@code NbtPath} instance (ADR-6), eliminating
 * SNBT rescanning and repeated key extraction on every command invocation.
 */
@Mixin(NbtPathArgument.NbtPath.class)
public abstract class MixinNbtPath implements NbtPathAccess {

    @Unique
    @Nullable
    private Object[] dpturbo$nodes;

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

    @Inject(method = "<init>", at = @At("TAIL"))
    private void dpturbo$captureNodes(
            String original,
            @Coerce Object[] nodes,
            Object2IntMap<?> nodeToOriginalPosition,
            CallbackInfo ci
    ) {
        this.dpturbo$nodes = nodes;
    }

    @Override
    @Nullable
    public Object[] dpturbo$getNodes() {
        return this.dpturbo$nodes;
    }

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
