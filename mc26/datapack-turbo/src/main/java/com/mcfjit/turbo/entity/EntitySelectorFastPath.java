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
     * is {@code false} (e.g. {@code sort=random}) or when spatial fallback wins.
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
            TurboStats.recordEntityLookup(server);
            TurboStats.recordEntitySpatialFallback(server);
            return false;
        }

        // Zero-allocation type=#tag multi-bucket path: iterate disjoint per-type buckets directly
        // without allocating Set.of(singlePositiveTag), IdentityHashMap, or an ArrayList copy.
        if (hasPositiveTypeTags && positiveType == null) {
            // Inspect size WITHOUT sorting first so spatial fallback or a smaller type-group never wastes TimSort!
            Collection<Entity> rawTagBucket = hasPositiveTags
                    ? index.smallestTagBucket(singlePositiveTag, positiveTags, false)
                    : null;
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
                if (aabb != null && wouldFallbackToSpatial(aabb, hasPositiveTags, chosenSingle.size(), limit)) {
                    TurboStats.recordEntityLookup(server);
                    TurboStats.recordEntitySpatialFallback(server);
                    return false;
                }
                Collection<Entity> finalBucket = (choseTagBucket && requireTrackingOrder)
                        ? index.smallestTagBucket(singlePositiveTag, positiveTags, true)
                        : chosenSingle;
                return scanSingleBucket(result, server, predicate, null, hasPositiveTags,
                        finalBucket != null ? finalBucket : chosenSingle, limit);
            }

            TurboStats.recordEntityLookup(server);
            if (aabb != null
                    && (limit < Integer.MAX_VALUE || shouldFallbackToSpatial(aabb, hasPositiveTags, typeGroupTotal))) {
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

        // When aabb == null, spatial fallback is impossible — pass requireTrackingOrder directly
        // to eliminate a redundant second byTag/byType map lookup. When aabb != null, probe size
        // without sorting first so spatial fallback never wastes TimSort.
        boolean eagerOrder = aabb == null && requireTrackingOrder;
        Collection<Entity> rawBucket;
        if (positiveTags != null && !positiveTags.isEmpty()) {
            rawBucket = index.smallestCandidateBucket(positiveType, positiveTags, eagerOrder);
        } else {
            rawBucket = index.smallestCandidateBucketSingleTag(positiveType, singlePositiveTag, eagerOrder);
        }
        if (rawBucket == null) {
            return false;
        }
        if (rawBucket.isEmpty()) {
            TurboStats.recordEntityLookup(server);
            TurboStats.recordEntityEmptyShortCircuit(server);
            return true;
        }
        if (aabb != null && wouldFallbackToSpatial(aabb, hasPositiveTags, rawBucket.size(), limit)) {
            TurboStats.recordEntityLookup(server);
            TurboStats.recordEntitySpatialFallback(server);
            return false;
        }
        Collection<Entity> finalBucket = rawBucket;
        if (!eagerOrder && requireTrackingOrder && hasPositiveTags) {
            if (positiveTags != null && !positiveTags.isEmpty()) {
                finalBucket = index.smallestCandidateBucket(positiveType, positiveTags, true);
            } else {
                finalBucket = index.smallestCandidateBucketSingleTag(positiveType, singlePositiveTag, true);
            }
            if (finalBucket == null) finalBucket = rawBucket;
        }
        return scanSingleBucket(result, server, predicate, positiveType, hasPositiveTags, finalBucket, limit);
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

    /**
     * Scans a pre-validated, non-empty single candidate bucket whose caller has already
     * checked emptiness and {@link #wouldFallbackToSpatial}.
     */
    private static boolean scanSingleBucket(
            List<Entity> result,
            @Nullable MinecraftServer server,
            Predicate<Entity> predicate,
            @Nullable EntityType<?> positiveType,
            boolean hasPositiveTags,
            Collection<Entity> bucket,
            int limit
    ) {
        TurboStats.recordEntityLookup(server);
        TurboStats.recordEntityIndexHit(server, bucket.size());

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
