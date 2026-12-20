package com.mcfjit.fabric12111;

/**
 * Duck interface injected onto {@link net.minecraft.world.scores.Score} for O(1) object-level
 * removal invalidation without global scoreboard generation wipes (Battle C1).
 */
public interface TrackableScore {
    boolean mcfjit$isRemoved();
    void mcfjit$markRemoved();
}
