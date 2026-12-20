package com.mcfjit.turbo.advancement;

import org.jetbrains.annotations.Nullable;

/**
 * Duck interface applied to {@link net.minecraft.server.PlayerAdvancements} so per-player
 * advancement trigger index buckets are owned directly by each player's {@code PlayerAdvancements}
 * instance rather than strong static maps on {@code CriteriaTriggers} singletons (ADR-6 &amp; ADR-7).
 */
public interface IndexedPlayerAdvancements {

    @Nullable
    Object dpturbo$getTriggerBucket(Object indexKey);

    void dpturbo$putTriggerBucket(Object indexKey, Object bucket);

    void dpturbo$removeTriggerBucket(Object indexKey);

    void dpturbo$clearAllTriggerBuckets();
}
