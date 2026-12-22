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
//? if >=26.3 {
import net.minecraft.world.entity.EntityTypes;
//? }
import net.minecraft.world.level.entity.EntityTypeTest;
import net.minecraft.world.phys.AABB;
import org.jetbrains.annotations.Nullable;

import java.util.Collection;
import java.util.Iterator;
import java.util.List;
import java.util.Set;
import java.util.function.Predicate;

/**
 * Pure-mechanism fast path for {@link net.minecraft.commands.arguments.selector.EntitySelector#addEntities}.
 * <p>
 * <b>Iteration-order contract ({@code ORDER_ARBITRARY})</b>:
 * When {@code EntitySelector} uses an explicit sort ({@code nearest}, {@code furthest}, {@code random}),
 * Vanilla passes {@code limit = Integer.MAX_VALUE} so every matching entity is collected before
 * {@code sortAndLimit} establishes the exact deterministic/random order. When {@code sort=arbitrary}
 * ({@link net.minecraft.commands.arguments.selector.EntitySelector#ORDER_ARBITRARY}), Vanilla
 * defines iteration order as implementation-defined (chunk-section storage order in Vanilla vs.
 * deterministic insertion order per tag/type bucket here), which preserves the {@code ORDER_ARBITRARY}
 * contract cleanly across {@code tag=}, {@code type=}, and {@code type=#tag} buckets.
 * <p>
 * Applies a smart spatial-vs-index heuristic:
 * <ul>
 *     <li>If positive {@code tag=}, {@code type=}, or {@code type=#tag} constraints exist and the
 *         smallest candidate bucket is empty, short-circuits in O(1).</li>
 *     <li>If an AABB is present and NO positive {@code tag=} exists (only {@code type=} or {@code type=#tag}),
 *         delegates to Vanilla spatial chunk-section lookup whenever the candidate bucket exceeds 32 entities.</li>
 *     <li>If an AABB is present with positive {@code tag=} constraints, uses the indexed bucket unless
 *         the bucket is huge ({@code > 256}) and the AABB is a tiny local box.</li>
 *     <li>If an AABB is present and {@code ENDER_DRAGON} is alive in the level while the selector
 *         could match {@code EnderDragonPart}s, conservatively defers to Vanilla so multipart
 *         sub-entity semantics remain 100% bit-exact.</li>
 * </ul>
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
        return tryAddEntities(result, level, aabb, predicate, typeTest, positiveTypeTags,
                singlePositiveTag, positiveTags, limit, true);
    }

    /**
     * Attempts to satisfy {@code EntitySelector.addEntities} using the live secondary index,
     * supporting positive {@code type=}, {@code type=#tag}, and {@code tag=} constraints.
     * Avoids eager {@code TagBucket.orderedEntities()} TimSort when {@code requireTrackingOrder}
     * is {@code false} (e.g. {@code sort=nearest/furthest/random}) or when spatial fallback wins.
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
            int limit,
            boolean requireTrackingOrder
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
                //? if >=26.3 {
                && (positiveType == null || positiveType == EntityTypes.ENDER_DRAGON)) {
                //? } else {
                //&& (positiveType == null || positiveType == EntityType.ENDER_DRAGON)) {
                //? }
            TurboStats.recordEntitySpatialFallback(server);
            return false;
        }

        // Zero-allocation type=#tag multi-bucket path: iterate disjoint per-type buckets directly
        // without allocating Set.of(singlePositiveTag), IdentityHashMap, or an ArrayList copy.
        if (hasPositiveTypeTags && positiveType == null) {
            // Inspect size WITHOUT sorting first so spatial fallback never wastes TimSort!
            Collection<Entity> rawTagBucket = index.smallestTagBucket(singlePositiveTag, positiveTags, false);
            if (rawTagBucket != null && rawTagBucket.isEmpty()) {
                TurboStats.recordEntityLookup(server);
                TurboStats.recordEntityEmptyShortCircuit(server);
                return true;
            }
            int tagSize = rawTagBucket != null ? rawTagBucket.size() : Integer.MAX_VALUE;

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

            boolean choseTagBucket = rawTagBucket != null && tagSize <= typeGroupTotal;
            Collection<Entity> chosenSingle = choseTagBucket
                    ? rawTagBucket
                    : (matchingBucketCount == 1 ? singleTypeBucket : null);

            if (chosenSingle != null) {
                if (wouldFallbackToSpatial(aabb, hasPositiveTags, chosenSingle.size(), limit)) {
                    TurboStats.recordEntityLookup(server);
                    TurboStats.recordEntitySpatialFallback(server);
                    return false;
                }
                Collection<Entity> finalBucket = (choseTagBucket && requireTrackingOrder)
                        ? index.smallestTagBucket(singlePositiveTag, positiveTags, true)
                        : chosenSingle;
                return scanSingleBucket(result, server, aabb, predicate, null, hasPositiveTags,
                        finalBucket != null ? finalBucket : chosenSingle, limit);
            }

            TurboStats.recordEntityLookup(server);
            if ((aabb != null && limit < Integer.MAX_VALUE)
                    || shouldFallbackToSpatial(aabb, hasPositiveTags, typeGroupTotal)) {
                TurboStats.recordEntitySpatialFallback(server);
                return false;
            }

            TurboStats.recordEntityIndexHit(server, typeGroupTotal);
            if (requireTrackingOrder) {
                mergeTypeBucketsInTrackingOrder(
                        index, allTypeBuckets, positiveTypeTags, matchingBucketCount, predicate, result, limit
                );
            } else {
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
            }
            return true;
        }

        // Inspect size WITHOUT sorting first so spatial fallback never wastes TimSort!
        Collection<Entity> rawBucket;
        if (positiveTags != null && !positiveTags.isEmpty()) {
            rawBucket = index.smallestCandidateBucket(positiveType, positiveTags, false);
        } else {
            rawBucket = index.smallestCandidateBucketSingleTag(positiveType, singlePositiveTag, false);
        }
        if (rawBucket == null) {
            return false;
        }
        if (rawBucket.isEmpty()) {
            TurboStats.recordEntityLookup(server);
            TurboStats.recordEntityEmptyShortCircuit(server);
            return true;
        }
        if (wouldFallbackToSpatial(aabb, hasPositiveTags, rawBucket.size(), limit)) {
            TurboStats.recordEntityLookup(server);
            TurboStats.recordEntitySpatialFallback(server);
            return false;
        }
        Collection<Entity> finalBucket = rawBucket;
        if (requireTrackingOrder && hasPositiveTags) {
            if (positiveTags != null && !positiveTags.isEmpty()) {
                finalBucket = index.smallestCandidateBucket(positiveType, positiveTags, true);
            } else {
                finalBucket = index.smallestCandidateBucketSingleTag(positiveType, singlePositiveTag, true);
            }
            if (finalBucket == null) finalBucket = rawBucket;
        }
        return scanSingleBucket(result, server, aabb, predicate, positiveType, hasPositiveTags, finalBucket, limit);
    }

    private static boolean wouldFallbackToSpatial(
            @Nullable AABB aabb,
            boolean hasPositiveTags,
            int size,
            int limit
    ) {
        return (aabb != null && limit < Integer.MAX_VALUE && size > 1)
                || shouldFallbackToSpatial(aabb, hasPositiveTags, size);
    }

    @SuppressWarnings("unchecked")
    private static void mergeTypeBucketsInTrackingOrder(
            ServerLevelEntityIndex index,
            EntityIndexAccess.TypeBucket[] allTypeBuckets,
            List<TagKey<EntityType<?>>> positiveTypeTags,
            int matchingBucketCount,
            Predicate<Entity> predicate,
            List<Entity> result,
            int limit
    ) {
        Iterator<Entity>[] iters = (Iterator<Entity>[]) new Iterator<?>[matchingBucketCount];
        Entity[] heads = new Entity[matchingBucketCount];
        long[] headSeqs = new long[matchingBucketCount];
        int active = 0;
        for (int i = 0; i < allTypeBuckets.length && active < matchingBucketCount; i++) {
            EntityIndexAccess.TypeBucket tb = allTypeBuckets[i];
            if (!ServerLevelEntityIndex.matchesAllTypeTags(tb.type(), positiveTypeTags)) {
                continue;
            }
            Iterator<Entity> it = tb.entities().iterator();
            if (it.hasNext()) {
                Entity first = it.next();
                iters[active] = it;
                heads[active] = first;
                headSeqs[active] = index.trackingOrder(first);
                active++;
            }
        }
        while (active > 0) {
            int bestIdx = 0;
            long bestSeq = headSeqs[0];
            for (int j = 1; j < active; j++) {
                long s = headSeqs[j];
                if (s < bestSeq) {
                    bestSeq = s;
                    bestIdx = j;
                }
            }
            Entity entity = heads[bestIdx];
            Iterator<Entity> it = iters[bestIdx];
            if (it.hasNext()) {
                Entity next = it.next();
                heads[bestIdx] = next;
                headSeqs[bestIdx] = index.trackingOrder(next);
            } else {
                int last = --active;
                if (bestIdx != last) {
                    iters[bestIdx] = iters[last];
                    heads[bestIdx] = heads[last];
                    headSeqs[bestIdx] = headSeqs[last];
                }
                iters[last] = null;
                heads[last] = null;
            }
            if (predicate.test(entity)) {
                result.add(entity);
                if (result.size() >= limit) {
                    return;
                }
            }
        }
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
        // When aabb != null and limit is bounded (sort=arbitrary with limit=N), Vanilla iterates
        // EntitySectionStorage spatial order; delegate to Vanilla whenever >1 candidates exist
        // so bounded sort=arbitrary returns the exact Vanilla entity set (P1-46).
        if ((aabb != null && limit < Integer.MAX_VALUE && size > 1)
                || shouldFallbackToSpatial(aabb, hasPositiveTags, size)) {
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
