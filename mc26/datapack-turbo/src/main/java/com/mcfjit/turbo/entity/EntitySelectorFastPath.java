package com.mcfjit.turbo.entity;

import com.mcfjit.turbo.TurboConfig;
import com.mcfjit.turbo.TurboStats;
import net.minecraft.server.level.ServerLevel;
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
 * Applies a smart spatial-vs-index heuristic:
 * <ul>
 *     <li>If positive {@code tag=} constraints exist and the smallest bucket is empty, short-circuits in O(1).</li>
 *     <li>If an AABB is present and NO positive {@code tag=} exists (only {@code type=}), delegates to
 *         Vanilla spatial chunk-section lookup whenever the {@code byType} bucket exceeds 32 entities.</li>
 *     <li>If an AABB is present with positive {@code tag=} constraints, uses the indexed bucket unless
 *         the bucket is huge ({@code > 256}) and the AABB is a tiny local box.</li>
 *     <li>If an AABB is present and {@link EntityType#ENDER_DRAGON} is alive in the level while the
 *         selector could match {@code EnderDragonPart}s, conservatively defers to Vanilla so multipart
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
     * Attempts to satisfy {@code EntitySelector.addEntities} using the live secondary index.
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
            @Nullable String singlePositiveTag,
            @Nullable Set<String> positiveTags,
            int limit
    ) {
        if (!TurboConfig.entityIndexEnabled) {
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
        if (!hasPositiveTags && positiveType == null) {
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
            TurboStats.recordEntitySpatialFallback();
            return false;
        }

        Collection<Entity> bucket = (positiveTags != null && !positiveTags.isEmpty())
                ? index.smallestCandidateBucket(positiveType, positiveTags)
                : index.smallestCandidateBucketSingleTag(positiveType, singlePositiveTag);
        if (bucket == null) {
            return false;
        }

        TurboStats.recordEntityLookup();

        if (bucket.isEmpty()) {
            TurboStats.recordEntityEmptyShortCircuit();
            return true;
        }

        // Smart spatial vs secondary-index heuristic
        if (aabb != null) {
            int size = bucket.size();
            if (!hasPositiveTags && size > TYPE_ONLY_SPATIAL_THRESHOLD) {
                TurboStats.recordEntitySpatialFallback();
                return false;
            }
            if (hasPositiveTags && size > TAG_SPATIAL_FALLBACK_THRESHOLD && isTinySpatialBox(aabb)) {
                TurboStats.recordEntitySpatialFallback();
                return false;
            }
        }

        TurboStats.recordEntityIndexHit(bucket.size());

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
