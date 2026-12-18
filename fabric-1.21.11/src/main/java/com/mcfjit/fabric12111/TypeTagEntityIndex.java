package com.mcfjit.fabric12111;

import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;

import java.util.Collection;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Per-{@link net.minecraft.server.level.ServerLevel} live secondary index mapping
 * {@code entityTag -> Set<Entity>} and {@code EntityType -> Set<Entity>}.
 */
public final class TypeTagEntityIndex {

    private final Map<String, LinkedHashSet<Entity>> byTag = new ConcurrentHashMap<>();
    private final Map<EntityType<?>, LinkedHashSet<Entity>> byType = new IdentityHashMap<>();
    private final Set<Entity> tracked = Collections.newSetFromMap(new IdentityHashMap<>());
    private volatile boolean active = false;

    public boolean isActive() {
        return active;
    }

    public void onEntityAdded(Entity entity) {
        if (entity == null) return;
        active = true;
        if (!tracked.add(entity)) return;
        byType.computeIfAbsent(entity.getType(), k -> new LinkedHashSet<>()).add(entity);
        for (String tag : entity.getTags()) {
            byTag.computeIfAbsent(tag, k -> new LinkedHashSet<>()).add(entity);
        }
    }

    public void onEntityRemoved(Entity entity) {
        if (entity == null) return;
        if (!tracked.remove(entity)) return;
        LinkedHashSet<Entity> typeSet = byType.get(entity.getType());
        if (typeSet != null) {
            typeSet.remove(entity);
            if (typeSet.isEmpty()) byType.remove(entity.getType());
        }
        for (String tag : entity.getTags()) {
            LinkedHashSet<Entity> tagSet = byTag.get(tag);
            if (tagSet != null) {
                tagSet.remove(entity);
                if (tagSet.isEmpty()) byTag.remove(tag);
            }
        }
    }

    public void onTagAdded(Entity entity, String tag) {
        if (entity == null || tag == null || !tracked.contains(entity)) return;
        byTag.computeIfAbsent(tag, k -> new LinkedHashSet<>()).add(entity);
    }

    public void onTagRemoved(Entity entity, String tag) {
        if (entity == null || tag == null) return;
        LinkedHashSet<Entity> tagSet = byTag.get(tag);
        if (tagSet != null) {
            tagSet.remove(entity);
            if (tagSet.isEmpty()) byTag.remove(tag);
        }
    }

    public Collection<Entity> smallestCandidateBucket(EntityType<?> positiveType, Set<String> requiredTags) {
        if (!active) return null;
        Collection<Entity> best = null;
        int bestSize = Integer.MAX_VALUE;

        if (positiveType != null) {
            LinkedHashSet<Entity> s = byType.get(positiveType);
            if (s == null || s.isEmpty()) return Collections.emptyList();
            best = s;
            bestSize = s.size();
        }
        if (requiredTags != null && !requiredTags.isEmpty()) {
            for (String tag : requiredTags) {
                LinkedHashSet<Entity> s = byTag.get(tag);
                if (s == null || s.isEmpty()) return Collections.emptyList();
                if (s.size() < bestSize) {
                    best = s;
                    bestSize = s.size();
                }
            }
        }
        return best;
    }

    public int trackedCount() {
        return tracked.size();
    }

    public void clear() {
        byTag.clear();
        byType.clear();
        tracked.clear();
        active = false;
    }
}
