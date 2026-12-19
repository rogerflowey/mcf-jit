package com.mcfjit.turbo.api;

import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import org.jetbrains.annotations.Nullable;

import java.util.Collection;
import java.util.Set;

/**
 * Public read-only contract for per-{@link net.minecraft.server.level.ServerLevel} live
 * entity secondary indices ({@code tag -> entities} and {@code EntityType -> entities}).
 * <p>
 * Safe for external consumers (such as {@code mcf-jit}) to query directly without touching
 * internal Mixin classes.
 */
public interface EntityIndexAccess {

    boolean isActive();

    int totalTrackedEntities();

    int distinctTagCount();

    int distinctTypeCount();

    @Nullable
    Collection<Entity> smallestCandidateBucket(@Nullable EntityType<?> type, @Nullable Set<String> requiredTags);

    @Nullable
    Collection<Entity> smallestCandidateBucket(@Nullable EntityType<?> type, @Nullable String singleRequiredTag);
}
