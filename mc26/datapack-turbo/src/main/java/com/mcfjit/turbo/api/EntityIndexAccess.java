package com.mcfjit.turbo.api;

import net.minecraft.tags.TagKey;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import org.jetbrains.annotations.Nullable;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Per-{@link net.minecraft.server.level.ServerLevel} live secondary entity index
 * mapping {@code entityTag -> Collection<Entity>} and {@code EntityType -> Collection<Entity>}.
 * <p>
 * Preserves deterministic insertion order and stays synchronized across entity spawn/load,
 * unload/discard, {@code addTag}/{@code removeTag}, and NBT reloads ({@code /data merge}).
 */
public interface EntityIndexAccess {

    /**
     * Returns {@code true} once this level's index has observed tracking callbacks.
     */
    boolean isActive();

    /**
     * Returns the smallest indexed candidate bucket for the given optional positive
     * {@code positiveType} and {@code requiredTags}, an empty collection if any required
     * positive constraint has zero matching entities, or {@code null} if the index is inactive
     * or neither constraint was supplied.
     */
    @Nullable
    Collection<Entity> smallestCandidateBucket(
            @Nullable EntityType<?> positiveType,
            @Nullable Set<String> requiredTags
    );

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
        Collection<Entity> c = entitiesByType(type);
        return c.isEmpty() ? null : c;
    }

    /**
     * Returns the live internal map of non-empty {@code EntityType -> Collection<Entity>} buckets,
     * or {@code null} if inactive or unsupported (zero allocations; caller must NOT mutate).
     * Enables O(distinct types) scanning for negated-type selectors such as {@code @e[type=!#tag]}.
     */
    @Nullable
    default Map<EntityType<?>, ? extends Collection<Entity>> rawTypeBuckets() {
        return null;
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

    /**
     * Returns all currently tracked entities in this level carrying {@code tag}.
     */
    Collection<Entity> entitiesByTag(String tag);

    /**
     * Returns all currently tracked entities in this level with exact type {@code type}.
     */
    Collection<Entity> entitiesByType(EntityType<?> type);

    /**
     * Returns the total number of currently tracked entities in this level.
     */
    int trackedCount();

    /**
     * Returns the number of distinct non-empty entity tags currently indexed.
     */
    int indexedTagCount();

    /**
     * Returns the number of distinct non-empty entity types currently indexed.
     */
    int indexedTypeCount();
}
