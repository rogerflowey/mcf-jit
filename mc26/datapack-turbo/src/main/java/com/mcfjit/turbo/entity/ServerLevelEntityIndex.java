package com.mcfjit.turbo.entity;

import com.mcfjit.turbo.api.EntityIndexAccess;
import net.minecraft.core.Holder;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.tags.TagKey;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
//? if >=26.3 {
import net.minecraft.world.entity.EntityTypes;
//? }
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Per-{@link net.minecraft.server.level.ServerLevel} live secondary index mapping
 * {@code entityTag -> LinkedHashSet<Entity>} and {@code EntityType -> LinkedHashSet<Entity>}.
 * <p>
 * Preserves deterministic insertion order and tracks entity lifecycle transitions, tag mutations,
 * and NBT reloads ({@code Entity.load}) to guarantee zero stale index entries.
 */
public final class ServerLevelEntityIndex implements EntityIndexAccess {

    private static final TypeBucket[] EMPTY_TYPE_BUCKETS = new TypeBucket[0];

    private final Map<String, LinkedHashSet<Entity>> byTag = new HashMap<>();
    private final Map<EntityType<?>, LinkedHashSet<Entity>> byType = new IdentityHashMap<>();
    private final Set<Entity> tracked = Collections.newSetFromMap(new IdentityHashMap<>());
    @Nullable
    private TypeBucket[] typeBucketsCache = null;
    private volatile boolean active = false;

    @Override
    public boolean isActive() {
        return active;
    }

    public boolean isTracked(@Nullable Entity entity) {
        return entity != null && tracked.contains(entity);
    }

    public void onEntityAdded(@Nullable Entity entity) {
        if (entity == null) return;
        active = true;
        if (!tracked.add(entity)) return;
        EntityType<?> type = entity.getType();
        LinkedHashSet<Entity> typeSet = byType.get(type);
        if (typeSet == null) {
            typeSet = new LinkedHashSet<>();
            byType.put(type, typeSet);
            typeBucketsCache = null;
        }
        typeSet.add(entity);
        Set<String> tags = entity.entityTags();
        if (tags instanceof ObservingTagSet obs) {
            obs.attachIndex(this);
        }
        if (!tags.isEmpty()) {
            for (String tag : tags) {
                if (tag != null) {
                    byTag.computeIfAbsent(tag, k -> new LinkedHashSet<>()).add(entity);
                }
            }
        }
    }

    public void onEntityRemoved(@Nullable Entity entity) {
        if (entity == null) return;
        if (!tracked.remove(entity)) return;
        EntityType<?> type = entity.getType();
        LinkedHashSet<Entity> typeSet = byType.get(type);
        if (typeSet != null) {
            typeSet.remove(entity);
            if (typeSet.isEmpty()) {
                byType.remove(type);
                typeBucketsCache = null;
            }
        }
        Set<String> tags = entity.entityTags();
        List<String> bulkSnapshot = null;
        if (tags instanceof ObservingTagSet obs) {
            bulkSnapshot = obs.detachIndexAndTakeBulkSnapshot(this);
        }
        if (bulkSnapshot != null && !bulkSnapshot.isEmpty()) {
            for (int i = 0, n = bulkSnapshot.size(); i < n; i++) {
                String tag = bulkSnapshot.get(i);
                if (tag != null) {
                    removeFromTagBucket(tag, entity);
                }
            }
        }
        if (!tags.isEmpty()) {
            for (String tag : tags) {
                if (tag != null) {
                    removeFromTagBucket(tag, entity);
                }
            }
        }
    }

    public void onTagAdded(@Nullable Entity entity, @Nullable String tag) {
        if (entity == null || tag == null || !tracked.contains(entity)) return;
        byTag.computeIfAbsent(tag, k -> new LinkedHashSet<>()).add(entity);
    }

    public void onTagRemoved(@Nullable Entity entity, @Nullable String tag) {
        if (entity == null || tag == null) return;
        removeFromTagBucket(tag, entity);
    }

    /**
     * Reconciles tag buckets when {@link Entity#load} overwrites {@code entity.entityTags()} directly
     * (e.g., via {@code /data merge entity ... {Tags:[...]}} or NBT reload on an already-tracked entity).
     */
    public void onEntityTagsReloaded(@Nullable Entity entity, @Nullable Collection<String> previousTags) {
        if (entity == null || !tracked.contains(entity)) return;
        Set<String> currentTags = entity.entityTags();
        if (previousTags != null && !previousTags.isEmpty()) {
            for (String oldTag : previousTags) {
                if (!currentTags.contains(oldTag)) {
                    removeFromTagBucket(oldTag, entity);
                }
            }
        }
        if (!currentTags.isEmpty()) {
            for (String newTag : currentTags) {
                if (previousTags == null || !previousTags.contains(newTag)) {
                    byTag.computeIfAbsent(newTag, k -> new LinkedHashSet<>()).add(entity);
                }
            }
        }
    }

    private void removeFromTagBucket(String tag, Entity entity) {
        LinkedHashSet<Entity> tagSet = byTag.get(tag);
        if (tagSet != null) {
            tagSet.remove(entity);
            if (tagSet.isEmpty()) {
                byTag.remove(tag);
            }
        }
    }

    public boolean hasEnderDragons() {
        //? if >=26.3 {
        LinkedHashSet<Entity> dragons = byType.get(EntityTypes.ENDER_DRAGON);
        //? } else {
        //LinkedHashSet<Entity> dragons = byType.get(EntityType.ENDER_DRAGON);
        //? }
        return dragons != null && !dragons.isEmpty();
    }

    /**
     * Zero-allocation fast overload for the common single-tag (or type-only) selector case.
     */
    @Nullable
    public Collection<Entity> smallestCandidateBucketSingleTag(
            @Nullable EntityType<?> positiveType,
            @Nullable String singleRequiredTag
    ) {
        if (!active) return null;
        if (singleRequiredTag == null) {
            if (positiveType == null) return null;
            LinkedHashSet<Entity> s = byType.get(positiveType);
            return (s == null || s.isEmpty()) ? Collections.emptyList() : s;
        }
        LinkedHashSet<Entity> tagSet = byTag.get(singleRequiredTag);
        if (tagSet == null || tagSet.isEmpty()) {
            return Collections.emptyList();
        }
        if (positiveType == null) {
            return tagSet;
        }
        LinkedHashSet<Entity> typeSet = byType.get(positiveType);
        if (typeSet == null || typeSet.isEmpty()) {
            return Collections.emptyList();
        }
        return typeSet.size() <= tagSet.size() ? typeSet : tagSet;
    }

    @Override
    @Nullable
    public Collection<Entity> smallestCandidateBucket(
            @Nullable EntityType<?> positiveType,
            @Nullable Set<String> requiredTags
    ) {
        if (!active) return null;
        Collection<Entity> best = null;
        int bestSize = Integer.MAX_VALUE;

        if (positiveType != null) {
            LinkedHashSet<Entity> s = byType.get(positiveType);
            if (s == null || s.isEmpty()) {
                return Collections.emptyList();
            }
            best = s;
            bestSize = s.size();
        }
        if (requiredTags != null && !requiredTags.isEmpty()) {
            for (String tag : requiredTags) {
                LinkedHashSet<Entity> s = byTag.get(tag);
                if (s == null || s.isEmpty()) {
                    return Collections.emptyList();
                }
                if (s.size() < bestSize) {
                    best = s;
                    bestSize = s.size();
                }
            }
        }
        return best;
    }

    @Override
    @Nullable
    public Collection<Entity> smallestCandidateBucket(
            @Nullable EntityType<?> positiveType,
            @Nullable List<TagKey<EntityType<?>>> positiveTypeTags,
            @Nullable Set<String> requiredTags
    ) {
        if (!active) return null;
        if (positiveType != null || positiveTypeTags == null || positiveTypeTags.isEmpty()) {
            return smallestCandidateBucket(positiveType, requiredTags);
        }
        Collection<Entity> tagBest = smallestTagBucket(requiredTags);
        if (tagBest != null && tagBest.isEmpty()) {
            return Collections.emptyList();
        }
        int tagBestSize = tagBest != null ? tagBest.size() : Integer.MAX_VALUE;

        TagKey<EntityType<?>> bestTag = null;
        int bestGroupTotal = Integer.MAX_VALUE;
        LinkedHashSet<Entity> bestSingleNonEmpty = null;
        int bestNonEmptyCount = 0;

        for (int i = 0, n = positiveTypeTags.size(); i < n; i++) {
            TagKey<EntityType<?>> typeTag = positiveTypeTags.get(i);
            int groupTotal = 0;
            LinkedHashSet<Entity> singleNonEmpty = null;
            int nonEmptyCount = 0;
            Set<EntityType<?>> seen = Collections.newSetFromMap(new IdentityHashMap<>(8));
            for (Holder<EntityType<?>> holder : BuiltInRegistries.ENTITY_TYPE.getTagOrEmpty(typeTag)) {
                if (!holder.isBound()) continue;
                EntityType<?> et = holder.value();
                if (!seen.add(et)) continue;
                LinkedHashSet<Entity> bucket = byType.get(et);
                if (bucket != null && !bucket.isEmpty()) {
                    groupTotal += bucket.size();
                    nonEmptyCount++;
                    singleNonEmpty = bucket;
                }
            }
            if (groupTotal == 0) {
                return Collections.emptyList();
            }
            if (groupTotal < bestGroupTotal) {
                bestGroupTotal = groupTotal;
                bestTag = typeTag;
                bestSingleNonEmpty = singleNonEmpty;
                bestNonEmptyCount = nonEmptyCount;
            }
        }
        if (bestTag == null) {
            return tagBest;
        }
        if (tagBest != null && tagBestSize <= bestGroupTotal) {
            return tagBest;
        }
        if (bestNonEmptyCount == 1) {
            return bestSingleNonEmpty;
        }
        ArrayList<Entity> merged = new ArrayList<>(bestGroupTotal);
        Set<EntityType<?>> seen = Collections.newSetFromMap(new IdentityHashMap<>(8));
        for (Holder<EntityType<?>> holder : BuiltInRegistries.ENTITY_TYPE.getTagOrEmpty(bestTag)) {
            if (!holder.isBound()) continue;
            EntityType<?> et = holder.value();
            if (!seen.add(et)) continue;
            LinkedHashSet<Entity> bucket = byType.get(et);
            if (bucket != null && !bucket.isEmpty()) {
                merged.addAll(bucket);
            }
        }
        return merged;
    }

    @Override
    @Nullable
    public Collection<Entity> smallestTagBucket(@Nullable Set<String> requiredTags) {
        if (!active || requiredTags == null || requiredTags.isEmpty()) return null;
        Collection<Entity> best = null;
        int bestSize = Integer.MAX_VALUE;
        for (String tag : requiredTags) {
            LinkedHashSet<Entity> s = byTag.get(tag);
            if (s == null || s.isEmpty()) {
                return Collections.emptyList();
            }
            if (s.size() < bestSize) {
                best = s;
                bestSize = s.size();
            }
        }
        return best;
    }

    @Override
    @Nullable
    public Collection<Entity> rawTypeBucket(@Nullable EntityType<?> type) {
        if (!active || type == null) return null;
        LinkedHashSet<Entity> s = byType.get(type);
        return (s == null || s.isEmpty()) ? null : s;
    }

    @Override
    @Nullable
    public TypeBucket[] rawTypeBuckets() {
        if (!active) return null;
        TypeBucket[] cached = this.typeBucketsCache;
        if (cached != null) return cached;
        if (byType.isEmpty()) {
            this.typeBucketsCache = EMPTY_TYPE_BUCKETS;
            return EMPTY_TYPE_BUCKETS;
        }
        TypeBucket[] arr = new TypeBucket[byType.size()];
        int i = 0;
        for (var entry : byType.entrySet()) {
            arr[i++] = new TypeBucket(entry.getKey(), entry.getValue());
        }
        this.typeBucketsCache = arr;
        return arr;
    }

    @Override
    public boolean forEachEntityExcludingTypes(
            java.util.function.Predicate<EntityType<?>> typeExcluded,
            boolean requireSingleBucket,
            java.util.function.Predicate<Entity> visitor
    ) {
        if (!active) return false;
        if (requireSingleBucket) {
            LinkedHashSet<Entity> singleBucket = null;
            int nonExcluded = 0;
            for (var entry : byType.entrySet()) {
                if (!typeExcluded.test(entry.getKey())) {
                    nonExcluded++;
                    if (nonExcluded == 1) {
                        singleBucket = entry.getValue();
                    } else {
                        return false;
                    }
                }
            }
            if (nonExcluded == 1) {
                for (Entity e : singleBucket) {
                    if (!visitor.test(e)) break;
                }
            }
            return true;
        }
        for (var entry : byType.entrySet()) {
            if (typeExcluded.test(entry.getKey())) continue;
            for (Entity e : entry.getValue()) {
                if (!visitor.test(e)) return true;
            }
        }
        return true;
    }

    @Override
    public int countEntitiesExcludingTypes(
            java.util.function.Predicate<EntityType<?>> typeExcluded,
            java.util.function.Predicate<Entity> matcher,
            int limit
    ) {
        if (!active) return -1;
        if (limit <= 0) return 0;
        int found = 0;
        for (var entry : byType.entrySet()) {
            if (typeExcluded.test(entry.getKey())) continue;
            for (Entity e : entry.getValue()) {
                if (matcher.test(e) && ++found >= limit) {
                    return found;
                }
            }
        }
        return found;
    }

    @Override
    public int countTypeGroupEntities(EntityType<?>[] types) {
        if (!active || types == null || types.length == 0) return 0;
        int total = 0;
        for (int i = 0; i < types.length; i++) {
            LinkedHashSet<Entity> s = byType.get(types[i]);
            if (s != null) total += s.size();
        }
        return total;
    }

    @Override
    public Collection<Entity> entitiesByTag(String tag) {
        if (tag == null) return Collections.emptyList();
        LinkedHashSet<Entity> s = byTag.get(tag);
        return s == null ? Collections.emptyList() : Collections.unmodifiableSet(s);
    }

    @Override
    public Collection<Entity> entitiesByType(EntityType<?> type) {
        if (type == null) return Collections.emptyList();
        LinkedHashSet<Entity> s = byType.get(type);
        return s == null ? Collections.emptyList() : Collections.unmodifiableSet(s);
    }

    @Override
    public int trackedCount() {
        return tracked.size();
    }

    @Override
    public int indexedTagCount() {
        return byTag.size();
    }

    @Override
    public int indexedTypeCount() {
        return byType.size();
    }

    public void clear() {
        for (Entity entity : tracked) {
            if (entity.entityTags() instanceof ObservingTagSet obs) {
                obs.detachIndex(this);
            }
        }
        byTag.clear();
        byType.clear();
        tracked.clear();
        typeBucketsCache = null;
        active = false;
    }
}
