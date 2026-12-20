package com.mcfjit.turbo.entity;

import com.mcfjit.turbo.TurboConfig;
import com.mcfjit.turbo.TurboServerAccess;
import com.mcfjit.turbo.TurboStats;
import com.mcfjit.turbo.api.EntityIndexAccess;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.TagKey;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.level.entity.EntityTypeTest;
import net.minecraft.world.phys.AABB;
import org.jetbrains.annotations.Nullable;

import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.function.Predicate;

/**
 * Pure-mechanism fast path for {@link net.minecraft.commands.arguments.selector.EntitySelector#addEntities}.
 * <p>
 * Applies a smart spatial-vs-index heuristic across positive {@code tag=}, {@code type=},
 * and {@code type=#tag} constraints while preserving exact Vanilla semantics (including
 * {@code EnderDragonPart} spatial lookups).
 */
public final class EntitySelectorFastPath {

    private static final int TYPE_ONLY_SPATIAL_THRESHOLD = 32;
    private static final int TAG_SPATIAL_FALLBACK_THRESHOLD = 256;
    private static final double TINY_BOX_MAX_SPAN = 32.0;

    private EntitySelectorFastPath() {
    }

    /**
     * Backward-compatible overload without {@code type=#tag} constraints.
     */
    public static boolean tryAddEntities(
            List<Entity> result,
            ServerLevel level,
            @Nullable AABB aabb,
            Predicate<Entity> predicate,
            EntityTypeTest<Entity, ?> typeTest,
            @Nullable String singlePositiveTag,
            @Nullable Set<String> positiveTags,
            int limit
    ) {
        return tryAddEntities(result, level, aabb, predicate, typeTest, null, singlePositiveTag, positiveTags, limit);
    }

    /**
     * Attempts to satisfy {@code EntitySelector.addEntities} using the live secondary index,
     * supporting positive {@code type=}, {@code type=#tag}, and {@code tag=} constraints.
     *
     * @return {@code true} if handled (caller must cancel Vanilla method),
     *         {@code false} if caller should fall through to Vanilla.
     */
    public static boolean tryAddEntities(
            List<Entity> result,
            ServerLevel level,
            @Nullable AABB aabb,
            Predicate<Entity> predicate,
            EntityTypeTest<Entity, ?> typeTest,
            @Nullable List<TagKey<EntityType<?>>> positiveTypeTags,
            @Nullable String singlePositiveTag,
            @Nullable Set<String> positiveTags,
            int limit
    ) {
        // Unconstrained selectors (@e, @e[distance=..10], @n, etc.) have no positive type/tag/typeTag
        // bucket — exit immediately before touching TurboConfig or the level index.
        EntityType<?> positiveType = (typeTest instanceof EntityType<?> et) ? et : null;
        boolean hasPositiveTags = singlePositiveTag != null || (positiveTags != null && !positiveTags.isEmpty());
        boolean hasPositiveTypeTags = positiveTypeTags != null && !positiveTypeTags.isEmpty();
        if (!hasPositiveTags && positiveType == null && !hasPositiveTypeTags) {
            return false;
        }

        MinecraftServer server = TurboServerAccess.serverOf(level);
        if (!TurboConfig.isEntityIndexEnabled(server)) {
            return false;
        }
        if (!(level instanceof IndexedServerLevel indexedLevel)) {
            return false;
        }
        ServerLevelEntityIndex index = indexedLevel.dpturbo$getEntityIndex();
        if (!index.isActive()) {
            return false;
        }

        if (result.size() >= limit) {
            return true;
        }

        // Preserve exact EnderDragonPart sub-entity lookup when spatial AABB is used and a dragon exists.
        if (aabb != null && index.hasEnderDragons()
                && (positiveType == null || positiveType == EntityType.ENDER_DRAGON)) {
            TurboStats.recordEntitySpatialFallback(server);
            return false;
        }

        // Zero-allocation type=#tag multi-bucket path: iterate disjoint per-type buckets directly
        // without allocating Set.of(singlePositiveTag), IdentityHashMap, or an ArrayList copy.
        if (hasPositiveTypeTags && positiveType == null) {
            Collection<Entity> tagBucket = index.smallestTagBucket(singlePositiveTag, positiveTags);
            if (tagBucket != null && tagBucket.isEmpty()) {
                TurboStats.recordEntityLookup(server);
                TurboStats.recordEntityEmptyShortCircuit(server);
                return true;
            }
            int tagSize = tagBucket != null ? tagBucket.size() : Integer.MAX_VALUE;

            EntityIndexAccess.TypeBucket[] allTypeBuckets = index.rawTypeBuckets();
            if (allTypeBuckets == null || allTypeBuckets.length == 0) {
                TurboStats.recordEntityLookup(server);
                TurboStats.recordEntityEmptyShortCircuit(server);
                return true;
            }

            int typeGroupTotal = 0;
            int matchingBucketCount = 0;
            Collection<Entity> singleTypeBucket = null;
            for (int i = 0; i < allTypeBuckets.length; i++) {
                EntityIndexAccess.TypeBucket tb = allTypeBuckets[i];
                if (ServerLevelEntityIndex.matchesAllTypeTags(tb.type(), positiveTypeTags)) {
                    int sz = tb.entities().size();
                    if (sz > 0) {
                        typeGroupTotal += sz;
                        matchingBucketCount++;
                        singleTypeBucket = tb.entities();
                    }
                }
            }
            if (typeGroupTotal == 0) {
                TurboStats.recordEntityLookup(server);
                TurboStats.recordEntityEmptyShortCircuit(server);
                return true;
            }

            Collection<Entity> chosenSingle = (tagBucket != null && tagSize <= typeGroupTotal)
                    ? tagBucket
                    : (matchingBucketCount == 1 ? singleTypeBucket : null);

            if (chosenSingle != null) {
                return scanSingleBucket(result, server, aabb, predicate, null, hasPositiveTags, chosenSingle, limit);
            }

            TurboStats.recordEntityLookup(server);
            if (shouldFallbackToSpatial(aabb, hasPositiveTags, typeGroupTotal)) {
                TurboStats.recordEntitySpatialFallback(server);
                return false;
            }

            TurboStats.recordEntityIndexHit(server, typeGroupTotal);
            for (int i = 0; i < allTypeBuckets.length; i++) {
                EntityIndexAccess.TypeBucket tb = allTypeBuckets[i];
                if (!ServerLevelEntityIndex.matchesAllTypeTags(tb.type(), positiveTypeTags)) {
                    continue;
                }
                for (Entity entity : tb.entities()) {
                    if (predicate.test(entity)) {
                        result.add(entity);
                        if (result.size() >= limit) {
                            return true;
                        }
                    }
                }
            }
            return true;
        }

        Collection<Entity> bucket;
        if (positiveTags != null && !positiveTags.isEmpty()) {
            bucket = index.smallestCandidateBucket(positiveType, positiveTags);
        } else {
            bucket = index.smallestCandidateBucketSingleTag(positiveType, singlePositiveTag);
        }
        if (bucket == null) {
            return false;
        }
        return scanSingleBucket(result, server, aabb, predicate, positiveType, hasPositiveTags, bucket, limit);
    }

    private static boolean scanSingleBucket(
            List<Entity> result,
            @Nullable MinecraftServer server,
            @Nullable AABB aabb,
            Predicate<Entity> predicate,
            @Nullable EntityType<?> positiveType,
            boolean hasPositiveTags,
            Collection<Entity> bucket,
            int limit
    ) {
        TurboStats.recordEntityLookup(server);

        if (bucket.isEmpty()) {
            TurboStats.recordEntityEmptyShortCircuit(server);
            return true;
        }

        int size = bucket.size();
        if (shouldFallbackToSpatial(aabb, hasPositiveTags, size)) {
            TurboStats.recordEntitySpatialFallback(server);
            return false;
        }

        TurboStats.recordEntityIndexHit(server, size);

        boolean needTypeCheck = positiveType != null && hasPositiveTags;
        for (Entity entity : bucket) {
            if (needTypeCheck && entity.getType() != positiveType) {
                continue;
            }
            if (predicate.test(entity)) {
                result.add(entity);
                if (result.size() >= limit) {
                    break;
                }
            }
        }
        return true;
    }

    private static boolean shouldFallbackToSpatial(@Nullable AABB aabb, boolean hasPositiveTags, int candidateSize) {
        if (aabb == null) {
            return false;
        }
        if (!hasPositiveTags && candidateSize > TYPE_ONLY_SPATIAL_THRESHOLD) {
            return true;
        }
        return hasPositiveTags && candidateSize > TAG_SPATIAL_FALLBACK_THRESHOLD && isTinySpatialBox(aabb);
    }

    private static boolean isTinySpatialBox(AABB aabb) {
        return aabb.getXsize() <= TINY_BOX_MAX_SPAN
                && aabb.getYsize() <= TINY_BOX_MAX_SPAN
                && aabb.getZsize() <= TINY_BOX_MAX_SPAN;
    }
}
