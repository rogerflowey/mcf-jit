package com.mcfjit.fabric12111;

/**
 * Duck interface injected onto {@link net.minecraft.world.entity.Entity} storing a direct cached
 * {@link TrackablePlayerScores} handle or the epoch-validated {@link #NO_SCORES} negative sentinel
 * (Battle C1).
 */
public interface CachedScoreEntity {
    /** Sentinel stored in {@code mcfjit$cachedScores} when the entity is confirmed to have no scores. */
    Object NO_SCORES = new Object();

    Object mcfjit$getCachedScores();
    void mcfjit$setCachedScores(Object cachedScores);
    long mcfjit$getNoScoreEpoch();
    void mcfjit$setNoScoreEpoch(long epoch);
}
