package com.mcfjit.turbo.api;

import net.minecraft.tags.TagKey;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import org.jetbrains.annotations.Nullable;

import java.util.Collection;
import java.util.List;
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

    /**
     * Extended candidate lookup supporting positive {@code type=#tag} entity type tags alongside
     * optional {@code positiveType} and {@code requiredTags}. Returns an empty collection when
     * any positive constraint has zero live entities, or {@code null} if inactive/unconstrained.
     */
    @Nullable
    default Collection<Entity> smallestCandidateBucket(
            @Nullable EntityType<?> positiveType,
            @Nullable List<TagKey<EntityType<?>>> positiveTypeTags,
            @Nullable Set<String> requiredTags
    ) {
        return smallestCandidateBucket(positiveType, requiredTags);
    }

    /**
     * Returns the smallest live tag bucket for {@code requiredTags}, an empty collection if any
     * required tag has zero live entities, or {@code null} if inactive or {@code requiredTags} is empty.
     */
    @Nullable
    default Collection<Entity> smallestTagBucket(@Nullable Set<String> requiredTags) {
        return smallestCandidateBucket(null, requiredTags);
    }

    /**
     * Returns the live internal bucket for {@code type}, or {@code null} if no live entities of
     * that type are tracked (zero allocations; caller must NOT mutate the returned collection).
     */
    @Nullable
    default Collection<Entity> rawTypeBucket(@Nullable EntityType<?> type) {
        if (type == null || !isActive()) return null;
        Collection<Entity> c = smallestCandidateBucket(type, (Set<String>) null);
        return (c == null || c.isEmpty()) ? null : c;
    }

    /**
     * Returns the total number of live tracked entities across the given distinct {@code types}
     * in O(types.length) with zero allocations.
     */
    default int countTypeGroupEntities(EntityType<?>[] types) {
        if (!isActive() || types == null || types.length == 0) return 0;
        int total = 0;
        for (int i = 0; i < types.length; i++) {
            Collection<Entity> b = rawTypeBucket(types[i]);
            if (b != null) total += b.size();
        }
        return total;
    }
}
