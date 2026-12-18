package com.mcfjit.indices.api;

import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import org.jetbrains.annotations.Nullable;

import java.util.Collection;
import java.util.Set;

/**
 * Per-{@link net.minecraft.server.level.ServerLevel} live secondary entity index
 * mapping {@code entityTag -> Collection<Entity>} and {@code EntityType -> Collection<Entity>}.
 * <p>
 * Preserves deterministic insertion order and stays synchronized across entity spawn/load,
 * unload/discard, {@code addTag}/{@code removeTag}, and NBT reloads ({@code /data merge}).
 */
public interface EntityIndexAccess {

    /**
     * Returns {@code true} once this level's index has observed tracking callbacks.
     */
    boolean isActive();

    /**
     * Returns the smallest indexed candidate bucket for the given optional positive
     * {@code positiveType} and {@code requiredTags}, an empty collection if any required
     * positive constraint has zero matching entities, or {@code null} if the index is inactive
     * or neither constraint was supplied.
     */
    @Nullable
    Collection<Entity> smallestCandidateBucket(
            @Nullable EntityType<?> positiveType,
            @Nullable Set<String> requiredTags
    );

    /**
     * Returns all currently tracked entities in this level carrying {@code tag}.
     */
    Collection<Entity> entitiesByTag(String tag);

    /**
     * Returns all currently tracked entities in this level with exact type {@code type}.
     */
    Collection<Entity> entitiesByType(EntityType<?> type);

    /**
     * Returns the total number of currently tracked entities in this level.
     */
    int trackedCount();

    /**
     * Returns the number of distinct non-empty entity tags currently indexed.
     */
    int indexedTagCount();

    /**
     * Returns the number of distinct non-empty entity types currently indexed.
     */
    int indexedTypeCount();
}
