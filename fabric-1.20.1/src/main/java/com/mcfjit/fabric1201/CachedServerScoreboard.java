package com.mcfjit.fabric1201;

import net.minecraft.world.scores.Objective;
import net.minecraft.world.scores.Score;

/**
 * Duck interface injected onto MC 1.20.1 {@link net.minecraft.server.ServerScoreboard}
 * for O(1) generation-validated direct {@link Score} handle caching.
 */
public interface CachedServerScoreboard {
    long mcfjit$getGeneration();
    void mcfjit$bumpGeneration();
    boolean mcfjit$isTracked(Objective objective);
    void mcfjit$markDirty();
    void mcfjit$notifyScoreChanged(Score score);
}
