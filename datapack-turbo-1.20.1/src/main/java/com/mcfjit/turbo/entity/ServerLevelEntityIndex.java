package com.mcfjit.turbo.entity;

import com.mcfjit.turbo.api.EntityIndexAccess;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import org.jetbrains.annotations.Nullable;

import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

/**
 * Per-{@link net.minecraft.server.level.ServerLevel} live secondary index mapping
 * {@code entityTag -> LinkedHashSet<Entity>} and {@code EntityType -> LinkedHashSet<Entity>}.
 * <p>
 * Preserves deterministic insertion order and tracks entity lifecycle transitions, tag mutations,
 * and NBT reloads ({@code Entity.load(CompoundTag)}) to guarantee zero stale index entries.
 */
public final class ServerLevelEntityIndex implements EntityIndexAccess {

    private final Map<String, LinkedHashSet<Entity>> byTag = new HashMap<>();
    private final Map<EntityType<?>, LinkedHashSet<Entity>> byType = new IdentityHashMap<>();
    private final Set<Entity> tracked = Collections.newSetFromMap(new IdentityHashMap<>());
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
        byType.computeIfAbsent(type, k -> new LinkedHashSet<>()).add(entity);
        Set<String> tags = entity.getTags();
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
            }
        }
        Set<String> tags = entity.getTags();
        if (!tags.isEmpty()) {
            for (String tag : tags) {
                removeFromTagBucket(tag, entity);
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

    public void onEntityTagsReloaded(@Nullable Entity entity, @Nullable Collection<String> previousTags) {
        if (entity == null || !tracked.contains(entity)) return;
        Set<String> currentTags = entity.getTags();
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
        if (byType.isEmpty()) return false;
        LinkedHashSet<Entity> dragons = byType.get(EntityType.ENDER_DRAGON);
        return dragons != null && !dragons.isEmpty();
    }

    @Override
    @Nullable
    public Collection<Entity> smallestCandidateBucket(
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
    public int totalTrackedEntities() {
        return tracked.size();
    }

    @Override
    public int distinctTagCount() {
        return byTag.size();
    }

    @Override
    public int distinctTypeCount() {
        return byType.size();
    }

    public void clear() {
        byTag.clear();
        byType.clear();
        tracked.clear();
        active = false;
    }
}
