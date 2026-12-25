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
    static String resolveUniqueZeroArgMethod(Class<?> owner, Class<?> returnType) {
        String matched = null;
        int count = 0;
        for (Method m : owner.getDeclaredMethods()) {
            int mods = m.getModifiers();
            if (!Modifier.isPublic(mods) || Modifier.isStatic(mods) || m.isSynthetic() || m.isBridge()) {
                continue;
            }
            // Skip Mixin-injected helper methods (e.g. mcfjit$getCachedTeam, dpturbo$...);
            // Vanilla Mojmap and Intermediary method names never contain '$'.
            if (m.getName().indexOf('$') >= 0) {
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

    private static void sortEntitiesByTrackingOrder(
            Entity[] arr,
            Reference2LongOpenHashMap<Entity> trackingOrder
    ) {
        int n = arr.length;
        if (n <= 1) return;
        long[] seqs = new long[n];
        long prev = trackingOrder.getLong(arr[0]);
        seqs[0] = prev;
        boolean sorted = true;
        for (int i = 1; i < n; i++) {
            long s = trackingOrder.getLong(arr[i]);
            seqs[i] = s;
            if (s < prev) sorted = false;
            prev = s;
        }
        if (sorted) return;
        if (n <= 32) {
            for (int i = 1; i < n; i++) {
                Entity ke = arr[i];
                long ks = seqs[i];
                int j = i - 1;
                while (j >= 0 && ks < seqs[j]) {
                    arr[j + 1] = arr[j];
                    seqs[j + 1] = seqs[j];
                    j--;
                }
                arr[j + 1] = ke;
                seqs[j + 1] = ks;
            }
            return;
        }
        Entity[] srcE = arr.clone();
        long[] srcS = seqs.clone();
        mergeSortEntitiesBySeq(srcE, srcS, arr, seqs, 0, n);
    }

    private static void mergeSortEntitiesBySeq(
            Entity[] srcE, long[] srcS,
            Entity[] dstE, long[] dstS,
            int low, int high
    ) {
        int len = high - low;
        if (len <= 16) {
            for (int i = low + 1; i < high; i++) {
                Entity ke = dstE[i];
                long ks = dstS[i];
                int j = i - 1;
                while (j >= low && ks < dstS[j]) {
                    dstE[j + 1] = dstE[j];
                    dstS[j + 1] = dstS[j];
                    j--;
                }
                dstE[j + 1] = ke;
                dstS[j + 1] = ks;
            }
            return;
        }
        int mid = (low + high) >>> 1;
        mergeSortEntitiesBySeq(dstE, dstS, srcE, srcS, low, mid);
        mergeSortEntitiesBySeq(dstE, dstS, srcE, srcS, mid, high);
        if (srcS[mid - 1] <= srcS[mid]) {
            System.arraycopy(srcE, low, dstE, low, len);
            System.arraycopy(srcS, low, dstS, low, len);
            return;
        }
        int p = low, q = mid;
        for (int i = low; i < high; i++) {
            if (q >= high || (p < mid && srcS[p] <= srcS[q])) {
                dstE[i] = srcE[p];
                dstS[i] = srcS[p++];
            } else {
                dstE[i] = srcE[q];
                dstS[i] = srcS[q++];
            }
        }
    }

    /**
     * Per-{@link EntityType} entity bucket with lazy flat {@link Entity}[] array cache
     * (always in exact {@code onTrackingStart} order because entities are inserted monotonically).
     * Callers MUST NOT mutate the array returned by {@link #array()}.
     */
    public static final class TypeEntry {
        final LinkedHashSet<Entity> entities = new LinkedHashSet<>();
        @Nullable
        Entity[] cachedArray;
        private boolean detached;

        TypeEntry() {}

        void add(Entity entity) {
            if (entities.add(entity)) {
                cachedArray = null;
            }
        }

        boolean remove(Entity entity) {
            if (entities.remove(entity)) {
                cachedArray = null;
                return true;
            }
            return false;
        }

        void detach() {
            this.detached = true;
            this.cachedArray = null;
        }

        public boolean isDetached() {
            return detached;
        }

        public int size() {
            return entities.size();
        }

        public boolean isEmpty() {
            return entities.isEmpty();
        }

        public Entity[] array() {
            Entity[] arr = this.cachedArray;
            if (arr != null) return arr;
            arr = entities.isEmpty() ? EMPTY_ENTITIES : entities.toArray(EMPTY_ENTITIES);
            this.cachedArray = arr;
            return arr;
        }
    }

    /**
     * Per-tag entity bucket tracking whether its {@link LinkedHashSet} / cached array is already in
     * exact Vanilla {@code onTrackingStart} order (zero-cost fast path) or needs lazy sorting after
     * an older entity received this tag dynamically (P1-46).
     * Callers MUST NOT mutate arrays returned by {@link #rawEntitiesArray()} or {@link #orderedEntitiesArray}.
     */
    public static final class TagBucket {
        final LinkedHashSet<Entity> entities = new LinkedHashSet<>();
        long maxSeq = -1L;
        boolean inTrackingOrder = true;
        boolean arrayInTrackingOrder = true;
        @Nullable
        Entity[] cachedArray;
        private boolean detached;

        TagBucket() {}

        void add(Entity entity, long seq) {
            if (entities.add(entity)) {
                cachedArray = null;
                arrayInTrackingOrder = false;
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
                arrayInTrackingOrder = false;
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

        void detach() {
            this.detached = true;
            this.cachedArray = null;
        }

        public boolean isDetached() {
            return detached;
        }

        public int size() {
            return entities.size();
        }

        public boolean isEmpty() {
            return entities.isEmpty();
        }

        LinkedHashSet<Entity> rawEntities() {
            return entities;
        }

        public Entity[] rawEntitiesArray() {
            Entity[] arr = this.cachedArray;
            if (arr != null) return arr;
            arr = entities.isEmpty() ? EMPTY_ENTITIES : entities.toArray(EMPTY_ENTITIES);
            this.cachedArray = arr;
            this.arrayInTrackingOrder = inTrackingOrder;
            return arr;
        }

        public Entity[] orderedEntitiesArray(ServerLevelEntityIndex index) {
            return orderedEntitiesArray(index.trackingOrder);
        }

        Entity[] orderedEntitiesArray(Reference2LongOpenHashMap<Entity> trackingOrder) {
            Entity[] arr = this.cachedArray;
            if (arr != null && (this.arrayInTrackingOrder || arr.length <= 1)) {
                return arr;
            }
            if (inTrackingOrder || entities.size() <= 1) {
                return rawEntitiesArray();
            }
            arr = (arr == null) ? entities.toArray(EMPTY_ENTITIES) : arr.clone();
            sortEntitiesByTrackingOrder(arr, trackingOrder);
            this.cachedArray = arr;
            this.arrayInTrackingOrder = true;
            return arr;
        }

        LinkedHashSet<Entity> orderedEntities(Reference2LongOpenHashMap<Entity> trackingOrder) {
            if (!inTrackingOrder && entities.size() > 1) {
                Entity[] arr = orderedEntitiesArray(trackingOrder);
                entities.clear();
                for (int i = 0; i < arr.length; i++) {
                    entities.add(arr[i]);
                }
                maxSeq = trackingOrder.getLong(arr[arr.length - 1]);
                inTrackingOrder = true;
            }
            return entities;
        }
    }

    private final Map<String, TagBucket> byTag = new HashMap<>();
    private final Map<String, Integer> tagIds = new HashMap<>();
    private int nextTagId = 0;
    private int tagRegistryGen = 1;
    private int bucketInsertEpoch = 1;
    private final Map<EntityType<?>, TypeEntry> byType = new IdentityHashMap<>();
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
        TypeEntry typeEntry = byType.get(type);
        if (typeEntry == null) {
            typeEntry = new TypeEntry();
            byType.put(type, typeEntry);
            bucketInsertEpoch++;
            typeBucketsCache = null;
        }
        typeEntry.add(entity);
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
        TypeEntry typeEntry = byType.get(type);
        if (typeEntry != null) {
            typeEntry.remove(entity);
            if (typeEntry.isEmpty()) {
                typeEntry.detach();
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
            bucketInsertEpoch++;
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
                tagBucket.detach();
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

    /**
     * Monotonic epoch bumped ONLY when a brand-new {@link TypeEntry} or {@link TagBucket} is
     * inserted (0 &rarr; 1 transition) or {@link #clear()} runs, enabling O(1) validation of
     * negative-cached bucket handles on {@code CompiledSelector}.
     */
    public int bucketInsertEpoch() {
        return bucketInsertEpoch;
    }

    /**
     * Returns the live {@link TypeEntry} handle for {@code type} (or {@code null} if inactive or absent).
     * Valid until {@link TypeEntry#isDetached()} becomes {@code true}.
     */
    @Nullable
    public TypeEntry getTypeEntryHandle(@Nullable EntityType<?> type) {
        if (!active || type == null) return null;
        TypeEntry te = byType.get(type);
        return (te == null || te.isEmpty()) ? null : te;
    }

    /**
     * Returns the live {@link TagBucket} handle for {@code tag} (or {@code null} if inactive or absent).
     * Valid until {@link TagBucket#isDetached()} becomes {@code true}.
     */
    @Nullable
    public TagBucket getTagBucketHandle(@Nullable String tag) {
        if (!active || tag == null) return null;
        TagBucket tb = byTag.get(tag);
        return (tb == null || tb.isEmpty()) ? null : tb;
    }

    @Override
    @Nullable
    public Entity[] smallestCandidateBucketArray(
            @Nullable EntityType<?> positiveType,
            @Nullable Set<String> requiredTags,
            boolean requireTrackingOrder
    ) {
        if (!active) return null;
        TypeEntry bestType = null;
        TagBucket bestTag = null;
        int bestSize = Integer.MAX_VALUE;
        if (positiveType != null) {
            TypeEntry te = byType.get(positiveType);
            if (te == null || te.isEmpty()) {
                return EMPTY_ENTITIES;
            }
            bestType = te;
            bestSize = te.size();
        }
        if (requiredTags != null && !requiredTags.isEmpty()) {
            for (String tag : requiredTags) {
                TagBucket tb = byTag.get(tag);
                if (tb == null || tb.isEmpty()) {
                    return EMPTY_ENTITIES;
                }
                if (tb.size() < bestSize) {
                    bestTag = tb;
                    bestType = null;
                    bestSize = tb.size();
                }
            }
        }
        if (bestTag != null) {
            return requireTrackingOrder ? bestTag.orderedEntitiesArray(trackingOrder) : bestTag.rawEntitiesArray();
        }
        return bestType != null ? bestType.array() : null;
    }

    /**
     * Direct flat-array access for a single {@link EntityType} bucket (always in exact tracking order).
     * Returns {@code null} if inactive or {@code type == null}, or {@link #EMPTY_ENTITIES} if empty.
     */
    @Nullable
    public Entity[] rawTypeBucketArray(@Nullable EntityType<?> type) {
        if (!active || type == null) return null;
        TypeEntry te = byType.get(type);
        return (te == null || te.isEmpty()) ? EMPTY_ENTITIES : te.array();
    }

    /**
     * Direct flat-array access for a single tag bucket.
     * Returns {@code null} if inactive or {@code tag == null}, or {@link #EMPTY_ENTITIES} if empty.
     */
    @Nullable
    public Entity[] tagBucketArray(@Nullable String tag, boolean requireTrackingOrder) {
        if (!active || tag == null) return null;
        TagBucket tb = byTag.get(tag);
        if (tb == null || tb.isEmpty()) return EMPTY_ENTITIES;
        return requireTrackingOrder ? tb.orderedEntitiesArray(trackingOrder) : tb.rawEntitiesArray();
    }

    public int typeBucketSize(@Nullable EntityType<?> type) {
        if (!active || type == null) return -1;
        TypeEntry te = byType.get(type);
        return te == null ? 0 : te.size();
    }

    public int tagBucketSize(@Nullable String tag) {
        if (!active || tag == null) return -1;
        TagBucket tb = byTag.get(tag);
        return tb == null ? 0 : tb.size();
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
        TypeEntry dragons = byType.get(EntityTypes.ENDER_DRAGON);
        //? } else {
        //TypeEntry dragons = byType.get(EntityType.ENDER_DRAGON);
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
            TypeEntry te = byType.get(positiveType);
            return (te == null || te.isEmpty()) ? Collections.emptyList() : te.entities;
        }
        TagBucket tagBucket = byTag.get(singleRequiredTag);
        if (tagBucket == null || tagBucket.isEmpty()) {
            return Collections.emptyList();
        }
        if (positiveType == null) {
            return requireTrackingOrder ? tagBucket.orderedEntities(trackingOrder) : tagBucket.rawEntities();
        }
        TypeEntry typeEntry = byType.get(positiveType);
        if (typeEntry == null || typeEntry.isEmpty()) {
            return Collections.emptyList();
        }
        return typeEntry.size() <= tagBucket.size()
                ? typeEntry.entities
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
            TypeEntry te = byType.get(positiveType);
            if (te == null || te.isEmpty()) {
                return Collections.emptyList();
            }
            bestType = te.entities;
            bestSize = te.size();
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
        TypeEntry te = byType.get(type);
        return (te == null || te.isEmpty()) ? null : te.entities;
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
            arr[i++] = new TypeBucket(entry.getKey(), entry.getValue().entities);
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
            TypeEntry singleBucket = null;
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
            if (nonExcluded == 1 && singleBucket != null) {
                Entity[] arr = singleBucket.array();
                for (int i = 0; i < arr.length; i++) {
                    if (!visitor.test(arr[i])) break;
                }
            }
            return true;
        }
        for (var entry : byType.entrySet()) {
            if (typeExcluded.test(entry.getKey())) continue;
            Entity[] arr = entry.getValue().array();
            for (int i = 0; i < arr.length; i++) {
                if (!visitor.test(arr[i])) return true;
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
            Entity[] arr = entry.getValue().array();
            for (int i = 0; i < arr.length; i++) {
                if (matcher.test(arr[i]) && ++found >= limit) {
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
            TypeEntry te = byType.get(types[i]);
            if (te != null) total += te.size();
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
        TypeEntry te = byType.get(type);
        return te == null ? Collections.emptyList() : Collections.unmodifiableSet(te.entities);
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
        for (TagBucket tb : byTag.values()) {
            tb.detach();
        }
        for (TypeEntry te : byType.values()) {
            te.detach();
        }
        byTag.clear();
        tagIds.clear();
        nextTagId = 0;
        tagRegistryGen++;
        bucketInsertEpoch++;
        byType.clear();
        trackingOrder.clear();
        customTeamEntities.clear();
        customScoreboardNameEntities.clear();
        nextTrackingSeq = 0L;
        typeBucketsCache = null;
        active = false;
    }
}
