package com.mcfjit.turbo.entity;

import com.mcfjit.turbo.TurboConfig;
import com.mcfjit.turbo.TurboServerAccess;
import com.mcfjit.turbo.TurboStats;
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

        EntityType<?> positiveType = (typeTest instanceof EntityType<?> et) ? et : null;
        boolean hasPositiveTags = singlePositiveTag != null || (positiveTags != null && !positiveTags.isEmpty());
        boolean hasPositiveTypeTags = positiveTypeTags != null && !positiveTypeTags.isEmpty();
        if (!hasPositiveTags && positiveType == null && !hasPositiveTypeTags) {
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

        Collection<Entity> bucket;
        if (hasPositiveTypeTags && positiveType == null) {
            Set<String> tagsSet = (positiveTags != null && !positiveTags.isEmpty())
                    ? positiveTags
                    : (singlePositiveTag != null ? Set.of(singlePositiveTag) : null);
            bucket = index.smallestCandidateBucket(null, positiveTypeTags, tagsSet);
        } else if (positiveTags != null && !positiveTags.isEmpty()) {
            bucket = index.smallestCandidateBucket(positiveType, positiveTags);
        } else {
            bucket = index.smallestCandidateBucketSingleTag(positiveType, singlePositiveTag);
        }
        if (bucket == null) {
            return false;
        }

        TurboStats.recordEntityLookup(server);

        if (bucket.isEmpty()) {
            TurboStats.recordEntityEmptyShortCircuit(server);
            return true;
        }

        // Smart spatial vs secondary-index heuristic
        if (aabb != null) {
            int size = bucket.size();
            if (!hasPositiveTags && size > TYPE_ONLY_SPATIAL_THRESHOLD) {
                TurboStats.recordEntitySpatialFallback(server);
                return false;
            }
            if (hasPositiveTags && size > TAG_SPATIAL_FALLBACK_THRESHOLD && isTinySpatialBox(aabb)) {
                TurboStats.recordEntitySpatialFallback(server);
                return false;
            }
        }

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

    private static boolean isTinySpatialBox(AABB aabb) {
        return aabb.getXsize() <= TINY_BOX_MAX_SPAN
                && aabb.getYsize() <= TINY_BOX_MAX_SPAN
                && aabb.getZsize() <= TINY_BOX_MAX_SPAN;
    }
}
