package com.mcfjit.fabric12111;

import java.util.Map;

/**
 * Duck interface injected onto {@link net.minecraft.world.scores.Scoreboard} exposing direct
 * {@link TrackablePlayerScores} lookup and the monotonic {@code newHolderEpoch} counter bumped
 * strictly when a brand-new holder entry is inserted into {@code playerScores} (Battle C1).
 */
public interface TrackableScoreboard {
    Map<String, ?> mcfjit$getPlayerScoresMap();
    TrackablePlayerScores mcfjit$lookupPlayerScores(String holderName);
    long mcfjit$getNewHolderEpoch();
    void mcfjit$bumpNewHolderEpoch();
}
