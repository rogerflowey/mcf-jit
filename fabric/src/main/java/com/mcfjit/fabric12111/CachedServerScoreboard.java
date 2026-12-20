package com.mcfjit.fabric12111;

import net.minecraft.world.scores.Objective;
import net.minecraft.world.scores.Score;
import net.minecraft.world.scores.ScoreHolder;

/**
 * Duck interface injected onto {@link net.minecraft.server.ServerScoreboard} for O(1) objective-generation-validated
 * direct {@link Score} handle caching, entity-first {@link TrackablePlayerScores} lookup, and exact
 * Vanilla dirty-marking &amp; client tracking notifications (Battle C1).
 */
public interface CachedServerScoreboard extends TrackableScoreboard {
    long mcfjit$getGeneration();
    default long mcfjit$getObjectiveGeneration() {
        return mcfjit$getGeneration();
    }
    boolean mcfjit$isTracked(Objective objective);
    void mcfjit$markDirty();
    void mcfjit$notifyScoreChanged(ScoreHolder holder, Objective objective, Score score);
}
