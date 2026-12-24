package com.mcfjit.turbo.entity;

import com.mcfjit.turbo.api.EntityIndexAccess;
import it.unimi.dsi.fastutil.objects.Reference2LongOpenHashMap;
import net.minecraft.tags.TagKey;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
//? if >=26.3 {
import net.minecraft.world.entity.EntityTypes;
//? }
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.scores.PlayerTeam;
import net.minecraft.world.scores.ScoreHolder;
import org.jetbrains.annotations.Nullable;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.AbstractCollection;
import java.util.Arrays;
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
    private static final Entity[] EMPTY_ENTITIES = new Entity[0];
    static final int MAX_BITSET_TAGS = 4096;

    private static final @Nullable String GET_TEAM_METHOD_NAME = resolveUniqueZeroArgMethod(Entity.class, PlayerTeam.class);
    private static final @Nullable String GET_SCOREBOARD_NAME_METHOD_NAME = resolveUniqueZeroArgMethod(ScoreHolder.class, String.class);

    private static final ClassValue<Boolean> OVERRIDES_GET_TEAM = new ClassValue<>() {
        @Override
        protected Boolean computeValue(Class<?> type) {
            if (GET_TEAM_METHOD_NAME == null) {
                return Boolean.TRUE; // Fail-closed if reflection ever couldn't resolve
            }
            try {
                return type.getMethod(GET_TEAM_METHOD_NAME).getDeclaringClass() != Entity.class;
            } catch (NoSuchMethodException e) {
                return Boolean.TRUE;
            }
        }
    };

    private static final ClassValue<Boolean> OVERRIDES_NON_PLAYER_SCOREBOARD_NAME = new ClassValue<>() {
        @Override
        protected Boolean computeValue(Class<?> type) {
            if (Player.class.isAssignableFrom(type)) {
                return Boolean.FALSE; // Players are handled directly via ServerLevel.players()
            }
            if (GET_SCOREBOARD_NAME_METHOD_NAME == null) {
                return Boolean.TRUE;
            }
            try {
                return type.getMethod(GET_SCOREBOARD_NAME_METHOD_NAME).getDeclaringClass() != Entity.class;
            } catch (NoSuchMethodException e) {
                return Boolean.TRUE;
            }
        }
    };

    @Nullable
    private static String resolveUniqueZeroArgMethod(Class<?> owner, Class<?> returnType) {
        String matched = null;
        int count = 0;
        for (Method m : owner.getDeclaredMethods()) {
            int mods = m.getModifiers();
            if (!Modifier.isPublic(mods) || Modifier.isStatic(mods) || m.isSynthetic() || m.isBridge()) {
                continue;
            }
            if (m.getParameterCount() == 0 && m.getReturnType() == returnType) {
                matched = m.getName();
                count++;
            }
        }
        return count == 1 ? matched : null;
    }

    /**
     * Returns {@code true} iff {@code entityClass} overrides {@link Entity#getTeam()}
     * (e.g. {@code TamableAnimal} or third-party modded entities).
     */
    public static boolean overridesGetTeam(Class<?> entityClass) {
        return OVERRIDES_GET_TEAM.get(entityClass);
    }

    /**
     * Returns {@code true} iff non-{@link Player} {@code entityClass} overrides
     * {@link Entity#getScoreboardName()}.
     */
    public static boolean overridesNonPlayerScoreboardName(Class<?> entityClass) {
        return OVERRIDES_NON_PLAYER_SCOREBOARD_NAME.get(entityClass);
    }

    /**
     * Per-tag entity bucket tracking whether its {@link LinkedHashSet} is already in exact Vanilla
     * {@code onTrackingStart} order (zero-cost fast path) or needs one-time lazy re-sorting after
     * an older entity received this tag dynamically (P1-46).
     */
    private static final class TagBucket {
        final LinkedHashSet<Entity> entities = new LinkedHashSet<>();
        long maxSeq = -1L;
        boolean inTrackingOrder = true;
        @Nullable
        Entity[] cachedArray;

        void add(Entity entity, long seq) {
            if (entities.add(entity)) {
                cachedArray = null;
                if (seq < maxSeq) {
                    inTrackingOrder = false;
                } else {
                    maxSeq = seq;
                }
            }
        }

        void remove(Entity entity, Reference2LongOpenHashMap<Entity> trackingOrder) {
            if (entities.remove(entity)) {
                cachedArray = null;
                int sz = entities.size();
                if (sz == 0) {
                    maxSeq = -1L;
                    inTrackingOrder = true;
                } else if (sz == 1) {
                    Entity sole = entities.iterator().next();
                    maxSeq = trackingOrder.getLong(sole);
                    inTrackingOrder = true;
                }
            }
        }

        int size() {
            return entities.size();
        }

        boolean isEmpty() {
            return entities.isEmpty();
        }

        LinkedHashSet<Entity> rawEntities() {
            return entities;
        }

        Entity[] rawEntitiesArray() {
            Entity[] arr = this.cachedArray;
            if (arr != null) return arr;
            arr = entities.isEmpty() ? EMPTY_ENTITIES : entities.toArray(EMPTY_ENTITIES);
            this.cachedArray = arr;
            return arr;
        }

        Entity[] orderedEntitiesArray(Reference2LongOpenHashMap<Entity> trackingOrder) {
            if (!inTrackingOrder && entities.size() > 1) {
                Entity[] arr = entities.toArray(EMPTY_ENTITIES);
                Arrays.sort(arr, (a, b) -> Long.compare(trackingOrder.getLong(a), trackingOrder.getLong(b)));
                entities.clear();
                for (int i = 0; i < arr.length; i++) {
                    entities.add(arr[i]);
                }
                maxSeq = trackingOrder.getLong(arr[arr.length - 1]);
                inTrackingOrder = true;
                cachedArray = arr;
                return arr;
            }
            return rawEntitiesArray();
        }

        LinkedHashSet<Entity> orderedEntities(Reference2LongOpenHashMap<Entity> trackingOrder) {
            if (!inTrackingOrder && entities.size() > 1) {
                Entity[] arr = entities.toArray(EMPTY_ENTITIES);
                Arrays.sort(arr, (a, b) -> Long.compare(trackingOrder.getLong(a), trackingOrder.getLong(b)));
                entities.clear();
                for (int i = 0; i < arr.length; i++) {
                    entities.add(arr[i]);
                }
                maxSeq = trackingOrder.getLong(arr[arr.length - 1]);
                inTrackingOrder = true;
                cachedArray = arr;
            }
            return entities;
        }
    }

    private final Map<String, TagBucket> byTag = new HashMap<>();
    private final Map<String, Integer> tagIds = new HashMap<>();
    private int nextTagId = 0;
    private int tagRegistryGen = 1;
    private final Map<EntityType<?>, LinkedHashSet<Entity>> byType = new IdentityHashMap<>();
    private final Reference2LongOpenHashMap<Entity> trackingOrder = new Reference2LongOpenHashMap<>();
    private final LinkedHashSet<Entity> customTeamEntities = new LinkedHashSet<>();
    private final LinkedHashSet<Entity> customScoreboardNameEntities = new LinkedHashSet<>();
    private long nextTrackingSeq = 0L;
    @Nullable
    private TypeBucket[] typeBucketsCache = null;
    private volatile boolean active = false;

    public ServerLevelEntityIndex() {
        this.trackingOrder.defaultReturnValue(-1L);
    }

    @Override
    public boolean isActive() {
        return active;
    }

    public boolean isTracked(@Nullable Entity entity) {
        return entity != null && trackingOrder.containsKey(entity);
    }

    /**
     * Returns the strictly monotonic {@code onTrackingStart} sequence ordinal for {@code entity}
     * (matching Vanilla {@code EntityLookup} insertion order), or {@code -1L} if untracked.
     */
    @Override
    public long trackingOrder(@Nullable Entity entity) {
        return entity == null ? -1L : trackingOrder.getLong(entity);
    }

    @Override
    public Collection<Entity> customTeamEntities() {
        return customTeamEntities;
    }

    @Override
    public Collection<Entity> customScoreboardNameEntities() {
        return customScoreboardNameEntities;
    }

    public void onEntityAdded(@Nullable Entity entity) {
        if (entity == null) return;
        active = true;
        if (trackingOrder.containsKey(entity)) return;
        long seq = nextTrackingSeq++;
        trackingOrder.put(entity, seq);
        Class<?> cls = entity.getClass();
        if (OVERRIDES_GET_TEAM.get(cls)) {
            customTeamEntities.add(entity);
        }
        if (OVERRIDES_NON_PLAYER_SCOREBOARD_NAME.get(cls)) {
            customScoreboardNameEntities.add(entity);
        }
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
                    addToTagBucket(tag, entity, seq);
                }
            }
        }
    }

    public void onEntityRemoved(@Nullable Entity entity) {
        if (entity == null) return;
        if (trackingOrder.removeLong(entity) == -1L) return;
        if (!customTeamEntities.isEmpty()) {
            customTeamEntities.remove(entity);
        }
        if (!customScoreboardNameEntities.isEmpty()) {
            customScoreboardNameEntities.remove(entity);
        }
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
        if (entity == null || tag == null) return;
        long seq = trackingOrder.getLong(entity);
        if (seq == -1L) return;
        addToTagBucket(tag, entity, seq);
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
        if (entity == null) return;
        long seq = trackingOrder.getLong(entity);
        if (seq == -1L) return;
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
                    addToTagBucket(newTag, entity, seq);
                }
            }
        }
    }

    @Override
    public int tagRegistryGeneration() {
        return tagRegistryGen;
    }

    @Override
    public int getTagId(@Nullable String tag) {
        if (tag == null) return -1;
        Integer id = tagIds.get(tag);
        return id == null ? -1 : id;
    }

    @Override
    public boolean hasTagIdCapReached() {
        return nextTagId >= MAX_BITSET_TAGS;
    }

    int getOrAssignTagId(String tag) {
        Integer existing = tagIds.get(tag);
        if (existing != null) return existing;
        if (nextTagId >= MAX_BITSET_TAGS) return -1;
        int id = nextTagId++;
        tagIds.put(tag, id);
        tagRegistryGen++;
        return id;
    }

    private void addToTagBucket(String tag, Entity entity, long seq) {
        TagBucket bucket = byTag.get(tag);
        if (bucket == null) {
            bucket = new TagBucket();
            byTag.put(tag, bucket);
        }
        bucket.add(entity, seq);
        if (entity.entityTags() instanceof ObservingTagSet obs) {
            int id = getOrAssignTagId(tag);
            if (id >= 0) {
                obs.setTagBit(id);
            }
        }
    }

    private void removeFromTagBucket(String tag, Entity entity) {
        TagBucket tagBucket = byTag.get(tag);
        if (tagBucket != null) {
            tagBucket.remove(entity, trackingOrder);
            if (tagBucket.isEmpty()) {
                byTag.remove(tag);
            }
        }
        if (entity.entityTags() instanceof ObservingTagSet obs) {
            int id = getTagId(tag);
            if (id >= 0) {
                obs.clearTagBit(id);
            }
        }
    }

    @Override
    @Nullable
    public Entity[] smallestCandidateBucketArray(
            @Nullable EntityType<?> positiveType,
            @Nullable Set<String> requiredTags,
            boolean requireTrackingOrder
    ) {
        if (!active) return null;
        TagBucket bestTag = null;
        int bestSize = Integer.MAX_VALUE;
        if (positiveType != null) {
            LinkedHashSet<Entity> s = byType.get(positiveType);
            if (s == null || s.isEmpty()) {
                return EMPTY_ENTITIES;
            }
            bestSize = s.size();
        }
        if (requiredTags != null && !requiredTags.isEmpty()) {
            for (String tag : requiredTags) {
                TagBucket tb = byTag.get(tag);
                if (tb == null || tb.isEmpty()) {
                    return EMPTY_ENTITIES;
                }
                if (tb.size() < bestSize) {
                    bestTag = tb;
                    bestSize = tb.size();
                }
            }
        }
        if (bestTag != null) {
            return requireTrackingOrder ? bestTag.orderedEntitiesArray(trackingOrder) : bestTag.rawEntitiesArray();
        }
        return null;
    }

    @Override
    @Nullable
    public Entity[] smallestTagBucketArray(
            @Nullable Set<String> requiredTags,
            boolean requireTrackingOrder
    ) {
        if (!active || requiredTags == null || requiredTags.isEmpty()) return null;
        TagBucket best = null;
        int bestSize = Integer.MAX_VALUE;
        for (String tag : requiredTags) {
            TagBucket tb = byTag.get(tag);
            if (tb == null || tb.isEmpty()) {
                return EMPTY_ENTITIES;
            }
            if (tb.size() < bestSize) {
                best = tb;
                bestSize = tb.size();
            }
        }
        if (best == null) return null;
        return requireTrackingOrder ? best.orderedEntitiesArray(trackingOrder) : best.rawEntitiesArray();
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
        return smallestCandidateBucketSingleTag(positiveType, singleRequiredTag, true);
    }

    @Nullable
    public Collection<Entity> smallestCandidateBucketSingleTag(
            @Nullable EntityType<?> positiveType,
            @Nullable String singleRequiredTag,
            boolean requireTrackingOrder
    ) {
        if (!active) return null;
        if (singleRequiredTag == null) {
            if (positiveType == null) return null;
            LinkedHashSet<Entity> s = byType.get(positiveType);
            return (s == null || s.isEmpty()) ? Collections.emptyList() : s;
        }
        TagBucket tagBucket = byTag.get(singleRequiredTag);
        if (tagBucket == null || tagBucket.isEmpty()) {
            return Collections.emptyList();
        }
        if (positiveType == null) {
            return requireTrackingOrder ? tagBucket.orderedEntities(trackingOrder) : tagBucket.rawEntities();
        }
        LinkedHashSet<Entity> typeSet = byType.get(positiveType);
        if (typeSet == null || typeSet.isEmpty()) {
            return Collections.emptyList();
        }
        return typeSet.size() <= tagBucket.size()
                ? typeSet
                : (requireTrackingOrder ? tagBucket.orderedEntities(trackingOrder) : tagBucket.rawEntities());
    }

    @Override
    @Nullable
    public Collection<Entity> smallestCandidateBucket(
            @Nullable EntityType<?> positiveType,
            @Nullable Set<String> requiredTags
    ) {
        return smallestCandidateBucket(positiveType, requiredTags, true);
    }

    @Override
    @Nullable
    public Collection<Entity> smallestCandidateBucket(
            @Nullable EntityType<?> positiveType,
            @Nullable Set<String> requiredTags,
            boolean requireTrackingOrder
    ) {
        if (!active) return null;
        LinkedHashSet<Entity> bestType = null;
        TagBucket bestTag = null;
        int bestSize = Integer.MAX_VALUE;

        if (positiveType != null) {
            LinkedHashSet<Entity> s = byType.get(positiveType);
            if (s == null || s.isEmpty()) {
                return Collections.emptyList();
            }
            bestType = s;
            bestSize = s.size();
        }
        if (requiredTags != null && !requiredTags.isEmpty()) {
            for (String tag : requiredTags) {
                TagBucket tb = byTag.get(tag);
                if (tb == null || tb.isEmpty()) {
                    return Collections.emptyList();
                }
                if (tb.size() < bestSize) {
                    bestTag = tb;
                    bestType = null;
                    bestSize = tb.size();
                }
            }
        }
        if (bestTag != null) {
            return requireTrackingOrder ? bestTag.orderedEntities(trackingOrder) : bestTag.rawEntities();
        }
        return bestType;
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
        return smallestTagBucket(singleRequiredTag, requiredTags, true);
    }

    @Nullable
    public Collection<Entity> smallestTagBucket(
            @Nullable String singleRequiredTag,
            @Nullable Set<String> requiredTags,
            boolean requireTrackingOrder
    ) {
        if (!active) return null;
        if (requiredTags != null && !requiredTags.isEmpty()) {
            return smallestTagBucket(requiredTags, requireTrackingOrder);
        }
        if (singleRequiredTag == null) {
            return null;
        }
        TagBucket tb = byTag.get(singleRequiredTag);
        if (tb == null || tb.isEmpty()) {
            return Collections.emptyList();
        }
        return requireTrackingOrder ? tb.orderedEntities(trackingOrder) : tb.rawEntities();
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
        return new CompositeBucketView(matched, outIdx, groupTotal, trackingOrder);
    }

    /**
     * Zero-copy composite {@link Collection} view over strictly disjoint per-{@link EntityType} buckets,
     * k-way merged in exact Vanilla {@code onTrackingStart} order (P1-46).
     */
    private static final class CompositeBucketView extends AbstractCollection<Entity> {
        private final Collection<Entity>[] buckets;
        private final int bucketCount;
        private final int totalSize;
        private final Reference2LongOpenHashMap<Entity> trackingOrder;

        CompositeBucketView(
                Collection<Entity>[] buckets,
                int bucketCount,
                int totalSize,
                Reference2LongOpenHashMap<Entity> trackingOrder
        ) {
            this.buckets = buckets;
            this.bucketCount = bucketCount;
            this.totalSize = totalSize;
            this.trackingOrder = trackingOrder;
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
        @SuppressWarnings("unchecked")
        public Iterator<Entity> iterator() {
            return new Iterator<>() {
                private final Iterator<Entity>[] iters = (Iterator<Entity>[]) new Iterator<?>[bucketCount];
                private final Entity[] heads = new Entity[bucketCount];
                private final long[] headSeqs = new long[bucketCount];
                private int activeCount;

                {
                    int a = 0;
                    for (int i = 0; i < bucketCount; i++) {
                        Iterator<Entity> it = buckets[i].iterator();
                        if (it.hasNext()) {
                            Entity e = it.next();
                            iters[a] = it;
                            heads[a] = e;
                            headSeqs[a] = trackingOrder.getLong(e);
                            a++;
                        }
                    }
                    activeCount = a;
                }

                @Override
                public boolean hasNext() {
                    return activeCount > 0;
                }

                @Override
                public Entity next() {
                    if (activeCount <= 0) {
                        throw new NoSuchElementException();
                    }
                    int bestIdx = 0;
                    long bestSeq = headSeqs[0];
                    for (int j = 1; j < activeCount; j++) {
                        long s = headSeqs[j];
                        if (s < bestSeq) {
                            bestSeq = s;
                            bestIdx = j;
                        }
                    }
                    Entity out = heads[bestIdx];
                    Iterator<Entity> it = iters[bestIdx];
                    if (it.hasNext()) {
                        Entity nxt = it.next();
                        heads[bestIdx] = nxt;
                        headSeqs[bestIdx] = trackingOrder.getLong(nxt);
                    } else {
                        int last = --activeCount;
                        if (bestIdx != last) {
                            iters[bestIdx] = iters[last];
                            heads[bestIdx] = heads[last];
                            headSeqs[bestIdx] = headSeqs[last];
                        }
                        iters[last] = null;
                        heads[last] = null;
                    }
                    return out;
                }
            };
        }
    }

    @Override
    @Nullable
    public Collection<Entity> smallestTagBucket(@Nullable Set<String> requiredTags) {
        return smallestTagBucket(requiredTags, true);
    }

    @Override
    @Nullable
    public Collection<Entity> smallestTagBucket(@Nullable Set<String> requiredTags, boolean requireTrackingOrder) {
        if (!active || requiredTags == null || requiredTags.isEmpty()) return null;
        TagBucket best = null;
        int bestSize = Integer.MAX_VALUE;
        for (String tag : requiredTags) {
            TagBucket tb = byTag.get(tag);
            if (tb == null || tb.isEmpty()) {
                return Collections.emptyList();
            }
            if (tb.size() < bestSize) {
                best = tb;
                bestSize = tb.size();
            }
        }
        if (best == null) return null;
        return requireTrackingOrder ? best.orderedEntities(trackingOrder) : best.rawEntities();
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
        TagBucket tb = byTag.get(tag);
        return (tb == null || tb.isEmpty()) ? Collections.emptyList() : Collections.unmodifiableSet(tb.orderedEntities(trackingOrder));
    }

    @Override
    public Collection<Entity> entitiesByType(EntityType<?> type) {
        if (type == null) return Collections.emptyList();
        LinkedHashSet<Entity> s = byType.get(type);
        return s == null ? Collections.emptyList() : Collections.unmodifiableSet(s);
    }

    @Override
    public int trackedCount() {
        return trackingOrder.size();
    }

    @Override
    public Set<String> indexedTagNames() {
        return Collections.unmodifiableSet(byTag.keySet());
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
        for (Entity entity : trackingOrder.keySet()) {
            if (entity.entityTags() instanceof ObservingTagSet obs) {
                obs.detachIndex(this);
            }
        }
        byTag.clear();
        tagIds.clear();
        nextTagId = 0;
        tagRegistryGen++;
        byType.clear();
        trackingOrder.clear();
        customTeamEntities.clear();
        customScoreboardNameEntities.clear();
        nextTrackingSeq = 0L;
        typeBucketsCache = null;
        active = false;
    }
}
