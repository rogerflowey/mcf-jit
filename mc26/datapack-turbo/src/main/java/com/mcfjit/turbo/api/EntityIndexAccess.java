package com.mcfjit.turbo.api;

import net.minecraft.tags.TagKey;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import org.jetbrains.annotations.Nullable;

import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.function.Predicate;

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
     * Overload controlling whether a selected tag bucket must be lazily re-sorted into exact
     * Vanilla {@code onTrackingStart} order ({@code requireTrackingOrder = true}) or returned
     * raw without sorting ({@code requireTrackingOrder = false}, for size checks, {@code count},
     * {@code exists}, or {@code sort=nearest/furthest/random}).
     */
    @Nullable
    default Collection<Entity> smallestCandidateBucket(
            @Nullable EntityType<?> positiveType,
            @Nullable Set<String> requiredTags,
            boolean requireTrackingOrder
    ) {
        return smallestCandidateBucket(positiveType, requiredTags);
    }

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
     * Overload of {@link #smallestTagBucket(Set)} allowing callers to skip lazy tracking-order
     * re-sorting when exact {@code sort=arbitrary} order is not required.
     */
    @Nullable
    default Collection<Entity> smallestTagBucket(
            @Nullable Set<String> requiredTags,
            boolean requireTrackingOrder
    ) {
        return smallestTagBucket(requiredTags);
    }

    /**
     * Returns the monotonic {@code onTrackingStart} sequence ordinal for {@code entity}
     * (matching Vanilla {@code EntityLookup} iteration order), or {@code -1L} if unavailable/untracked.
     */
    default long trackingOrder(@Nullable Entity entity) {
        return -1L;
    }

    /**
     * Returns live tracked entities whose runtime class overrides {@link Entity#getTeam()}
     * (e.g. {@code TamableAnimal} or modded subclasses). Usually empty or tiny.
     */
    default Collection<Entity> customTeamEntities() {
        return Collections.emptyList();
    }

    /**
     * Returns live tracked non-{@code Player} entities whose runtime class overrides
     * {@link Entity#getScoreboardName()} (always empty in Vanilla; guards third-party mods).
     */
    default Collection<Entity> customScoreboardNameEntities() {
        return Collections.emptyList();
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
     * Read-only pair pairing an indexed {@link EntityType} with its live entity bucket for
     * zero-allocation, monomorphic iteration without capturing lambdas.
     */
    record TypeBucket(EntityType<?> type, Collection<Entity> entities) {}

    /**
     * Returns a cached snapshot array of all non-empty indexed type buckets, or {@code null} if
     * the index is inactive or unsupported. Callers MUST NOT mutate the returned array or buckets.
     */
    @Nullable
    default TypeBucket[] rawTypeBuckets() {
        return null;
    }

    /**
     * Visits live entities in all indexed type buckets not rejected by {@code typeExcluded},
     * stopping early if {@code visitor} returns {@code false}.
     * <p>
     * When {@code requireSingleBucket} is {@code true} and two or more non-excluded type buckets
     * are present, returns {@code false} without visiting any entities so callers can fall back
     * to world-order iteration (preserving Vanilla {@code sort=arbitrary} cross-type ordering).
     *
     * @return {@code true} if handled by the index, {@code false} to fall back.
     */
    default boolean forEachEntityExcludingTypes(
            Predicate<EntityType<?>> typeExcluded,
            boolean requireSingleBucket,
            Predicate<Entity> visitor
    ) {
        return false;
    }

    /**
     * Counts live entities matching {@code matcher} across all indexed type buckets not rejected
     * by {@code typeExcluded}, stopping early once {@code limit} matches are reached.
     *
     * @return {@code 0..limit} if handled by the index, or {@code -1} if inactive/unsupported.
     */
    default int countEntitiesExcludingTypes(
            Predicate<EntityType<?>> typeExcluded,
            Predicate<Entity> matcher,
            int limit
    ) {
        return -1;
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
     * Returns all currently indexed non-empty tag names in this level (read-only view).
     */
    default Set<String> indexedTagNames() {
        return Collections.emptySet();
    }

    /**
     * Returns the number of distinct non-empty entity tags currently indexed.
     */
    int indexedTagCount();

    /**
     * Returns a cached contiguous {@link Entity} array snapshot of the smallest live candidate bucket
     * for {@code positiveType} / {@code requiredTags}, {@code EMPTY} if any positive constraint is empty,
     * or {@code null} if inactive or unsupported. Callers MUST NOT mutate the returned array.
     */
    @Nullable
    default Entity[] smallestCandidateBucketArray(
            @Nullable EntityType<?> positiveType,
            @Nullable Set<String> requiredTags,
            boolean requireTrackingOrder
    ) {
        return null;
    }

    /**
     * Returns a cached contiguous {@link Entity} array snapshot of the smallest live tag bucket
     * for {@code requiredTags}, or {@code null} if inactive/unconstrained/unsupported.
     */
    @Nullable
    default Entity[] smallestTagBucketArray(
            @Nullable Set<String> requiredTags,
            boolean requireTrackingOrder
    ) {
        return null;
    }

    /**
     * Monotonic generation bumped whenever a new tag ID is assigned or the index is cleared.
     */
    default int tagRegistryGeneration() {
        return 0;
    }

    /**
     * Returns the dense bitset tag ID for {@code tag} in this level, or {@code -1} if unassigned.
     */
    default int getTagId(@Nullable String tag) {
        return -1;
    }

    /**
     * Returns {@code true} if the dense bitset tag-ID table reached capacity (so unassigned tags
     * may still exist on entities and must fall back to {@link Set#contains(Object)}).
     */
    default boolean hasTagIdCapReached() {
        return true;
    }

    /**
     * Returns the number of distinct non-empty entity types currently indexed.
     */
    int indexedTypeCount();
}
