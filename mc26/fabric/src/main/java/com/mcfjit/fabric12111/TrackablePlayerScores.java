package com.mcfjit.fabric12111;

import it.unimi.dsi.fastutil.objects.Reference2ObjectOpenHashMap;
import net.minecraft.world.scores.Objective;
import net.minecraft.world.scores.Score;
import net.minecraft.world.scores.Scoreboard;

/**
 * Public duck interface injected onto package-private {@code net.minecraft.world.scores.PlayerScores}
 * for direct O(1) entity score access and object-level detachment invalidation (Battle C1).
 */
public interface TrackablePlayerScores {
    Reference2ObjectOpenHashMap<Objective, Score> mcfjit$getScores();
    boolean mcfjit$isDetached();
    void mcfjit$markDetached();
    Scoreboard mcfjit$getOwner();
    void mcfjit$setOwner(Scoreboard owner);
}
