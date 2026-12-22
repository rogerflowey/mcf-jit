package com.mcfjit.fabric12111;

import net.minecraft.world.scores.PlayerTeam;
import org.jetbrains.annotations.Nullable;

/**
 * Duck interface injected onto {@link net.minecraft.world.entity.Entity} storing a direct cached
 * {@link TrackablePlayerScores} handle, the epoch-validated {@link #NO_SCORES} negative sentinel,
 * and a team-generation-validated cached {@link PlayerTeam} reference.
 */
public interface CachedScoreEntity {
    /** Sentinel stored in {@code mcfjit$cachedScores} when the entity is confirmed to have no scores. */
    Object NO_SCORES = new Object();

    Object mcfjit$getCachedScores();
    void mcfjit$setCachedScores(Object cachedScores);
    long mcfjit$getNoScoreEpoch();
    void mcfjit$setNoScoreEpoch(long epoch);

    @Nullable
    default PlayerTeam mcfjit$getCachedTeam() {
        return null;
    }

    default long mcfjit$getCachedTeamGen() {
        return 0L;
    }

    default void mcfjit$setCachedTeam(@Nullable PlayerTeam team, long gen) {}
}
