package com.mcfjit.turbo.entity;

import com.mcfjit.turbo.api.EntityIndexAccess;
import net.minecraft.tags.TagKey;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
//? if >=26.3 {
import net.minecraft.world.entity.EntityTypes;
//? }
import org.jetbrains.annotations.Nullable;

import java.util.AbstractCollection;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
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
     * <p>
     * Strictly O(|previousTags| + |currentTags|) with zero temporary allocations: {@code currentTags}
     * is an O(1) {@link Set}, and {@link LinkedHashSet#add} is O(1) idempotent while preserving
     * existing insertion order for unchanged tags.
     */
    public void onEntityTagsReloaded(@Nullable Entity entity, @Nullable Collection<String> previousTags) {
        if (entity == null || !tracked.contains(entity)) return;
        Set<String> currentTags = entity.entityTags();
        if (previousTags != null && !previousTags.isEmpty()) {
            if (previousTags instanceof List<String> prevList) {
                for (int i = 0, n = prevList.size(); i < n; i++) {
                    String oldTag = prevList.get(i);
                    if (oldTag != null && !currentTags.contains(oldTag)) {
                        removeFromTagBucket(oldTag, entity);
                    }
                }
            } else {
                for (String oldTag : previousTags) {
                    if (oldTag != null && !currentTags.contains(oldTag)) {
                        removeFromTagBucket(oldTag, entity);
                    }
                }
            }
        }
        if (!currentTags.isEmpty()) {
            for (String newTag : currentTags) {
                if (newTag != null) {
                    LinkedHashSet<Entity> bucket = byTag.get(newTag);
                    if (bucket == null) {
                        bucket = new LinkedHashSet<>();
                        byTag.put(newTag, bucket);
                    }
                    bucket.add(entity);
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

    /**
     * Zero-allocation check testing whether {@code entityType} belongs to every tag in {@code typeTags}.
     */
    static boolean matchesAllTypeTags(EntityType<?> entityType, List<TagKey<EntityType<?>>> typeTags) {
        var holder = entityType.builtInRegistryHolder();
        if (holder == null) return false;
        for (int i = 0, n = typeTags.size(); i < n; i++) {
            if (!holder.is(typeTags.get(i))) {
                return false;
            }
        }
        return true;
    }

    /**
     * Zero-allocation fast overload returning the smallest tag bucket for either a single required tag
     * or a required tag set (without allocating {@code Set.of(singleRequiredTag)}).
     */
    @Nullable
    public Collection<Entity> smallestTagBucket(
            @Nullable String singleRequiredTag,
            @Nullable Set<String> requiredTags
    ) {
        if (!active) return null;
        if (requiredTags != null && !requiredTags.isEmpty()) {
            return smallestTagBucket(requiredTags);
        }
        if (singleRequiredTag == null) {
            return null;
        }
        LinkedHashSet<Entity> s = byTag.get(singleRequiredTag);
        return (s == null || s.isEmpty()) ? Collections.emptyList() : s;
    }

    @Override
    @Nullable
    public Collection<Entity> smallestCandidateBucket(
            @Nullable EntityType<?> positiveType,
            @Nullable List<TagKey<EntityType<?>>> positiveTypeTags,
            @Nullable Set<String> requiredTags
    ) {
        return smallestCandidateBucket(positiveType, positiveTypeTags, null, requiredTags);
    }

    /**
     * Extended zero-copy candidate lookup supporting {@code type=#tag} constraints alongside an optional
     * {@code singleRequiredTag} (avoiding {@code Set.of(...)} allocation) or {@code requiredTags} set.
     * <p>
     * Because every {@link Entity} has exactly one {@link EntityType}, the live {@code byType} buckets
     * in {@link #rawTypeBuckets()} are strictly disjoint: zero {@code IdentityHashMap} deduplication and
     * zero {@code ArrayList} entity copying are needed.
     */
    @Nullable
    @SuppressWarnings("unchecked")
    public Collection<Entity> smallestCandidateBucket(
            @Nullable EntityType<?> positiveType,
            @Nullable List<TagKey<EntityType<?>>> positiveTypeTags,
            @Nullable String singleRequiredTag,
            @Nullable Set<String> requiredTags
    ) {
        if (!active) return null;
        if (positiveType != null || positiveTypeTags == null || positiveTypeTags.isEmpty()) {
            if (requiredTags != null && !requiredTags.isEmpty()) {
                return smallestCandidateBucket(positiveType, requiredTags);
            }
            return smallestCandidateBucketSingleTag(positiveType, singleRequiredTag);
        }
        Collection<Entity> tagBest = smallestTagBucket(singleRequiredTag, requiredTags);
        if (tagBest != null && tagBest.isEmpty()) {
            return Collections.emptyList();
        }
        int tagBestSize = tagBest != null ? tagBest.size() : Integer.MAX_VALUE;

        TypeBucket[] allBuckets = rawTypeBuckets();
        if (allBuckets == null || allBuckets.length == 0) {
            return Collections.emptyList();
        }

        int groupTotal = 0;
        int matchingCount = 0;
        Collection<Entity> singleNonEmpty = null;
        for (int i = 0; i < allBuckets.length; i++) {
            TypeBucket tb = allBuckets[i];
            if (matchesAllTypeTags(tb.type(), positiveTypeTags)) {
                Collection<Entity> bucket = tb.entities();
                int sz = bucket.size();
                if (sz > 0) {
                    groupTotal += sz;
                    matchingCount++;
                    singleNonEmpty = bucket;
                }
            }
        }
        if (groupTotal == 0) {
            return Collections.emptyList();
        }
        if (tagBest != null && tagBestSize <= groupTotal) {
            return tagBest;
        }
        if (matchingCount == 1) {
            return singleNonEmpty;
        }

        Collection<Entity>[] matched = (Collection<Entity>[]) new Collection<?>[matchingCount];
        int outIdx = 0;
        for (int i = 0; i < allBuckets.length && outIdx < matchingCount; i++) {
            TypeBucket tb = allBuckets[i];
            if (matchesAllTypeTags(tb.type(), positiveTypeTags)) {
                Collection<Entity> bucket = tb.entities();
                if (!bucket.isEmpty()) {
                    matched[outIdx++] = bucket;
                }
            }
        }
        return new CompositeBucketView(matched, outIdx, groupTotal);
    }

    /**
     * Zero-copy composite {@link Collection} view over strictly disjoint per-{@link EntityType} buckets.
     */
    private static final class CompositeBucketView extends AbstractCollection<Entity> {
        private final Collection<Entity>[] buckets;
        private final int bucketCount;
        private final int totalSize;

        CompositeBucketView(Collection<Entity>[] buckets, int bucketCount, int totalSize) {
            this.buckets = buckets;
            this.bucketCount = bucketCount;
            this.totalSize = totalSize;
        }

        @Override
        public int size() {
            return totalSize;
        }

        @Override
        public boolean isEmpty() {
            return totalSize == 0;
        }

        @Override
        public boolean contains(Object o) {
            for (int i = 0; i < bucketCount; i++) {
                if (buckets[i].contains(o)) {
                    return true;
                }
            }
            return false;
        }

        @Override
        public Iterator<Entity> iterator() {
            return new Iterator<>() {
                private int bucketIdx = 0;
                private Iterator<Entity> current = bucketCount > 0
                        ? buckets[0].iterator()
                        : Collections.emptyIterator();

                @Override
                public boolean hasNext() {
                    while (!current.hasNext()) {
                        if (++bucketIdx >= bucketCount) {
                            return false;
                        }
                        current = buckets[bucketIdx].iterator();
                    }
                    return true;
                }

                @Override
                public Entity next() {
                    if (!hasNext()) {
                        throw new NoSuchElementException();
                    }
                    return current.next();
                }
            };
        }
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
