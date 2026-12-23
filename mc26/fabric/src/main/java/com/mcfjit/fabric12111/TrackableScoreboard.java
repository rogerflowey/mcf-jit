package com.mcfjit.fabric12111;

import com.mcfjit.runtime.HolderBucketIndex;
import net.minecraft.world.scores.Objective;
import net.minecraft.world.scores.PlayerTeam;
import org.jetbrains.annotations.Nullable;

import java.util.Map;
import java.util.UUID;

/**
 * Duck interface injected onto {@link net.minecraft.world.scores.Scoreboard} exposing direct
 * {@link TrackablePlayerScores} lookup, monotonic holder/team/score-insertion epochs, and live
 * per-{@link Objective} / per-{@link PlayerTeam} reverse holder indexes for O(1) selector driving.
 */
public interface TrackableScoreboard {
    Map<String, ?> mcfjit$getPlayerScoresMap();
    TrackablePlayerScores mcfjit$lookupPlayerScores(String holderName);
    long mcfjit$getNewHolderEpoch();
    void mcfjit$bumpNewHolderEpoch();

    /**
     * Monotonic epoch bumped ONLY when a non-UUID holder (fake player or real player) receives a
     * brand-new score entry or the scoreboard reloads — immune to mob spawn/death score churn.
     * Returns {@code 0L} when untracked (disables negative caching safely on plain test doubles).
     */
    default long mcfjit$getNonUuidScoreInsertEpoch() {
        return 0L;
    }

    default void mcfjit$bumpNonUuidScoreInsertEpoch() {}

    /**
     * Monotonic generation bumped whenever any team membership changes or a team is removed.
     * Returns {@code 0L} when untracked (disables entity-level cachedTeam safely on test doubles).
     */
    default long mcfjit$getTeamGeneration() {
        return 0L;
    }

    default void mcfjit$bumpTeamGeneration() {}

    default void mcfjit$onScoreAdded(@Nullable String holderName, @Nullable UUID parsedUuid, @Nullable Objective objective) {}

    default void mcfjit$onScoreRemoved(@Nullable String holderName, @Nullable UUID parsedUuid, @Nullable Objective objective) {}

    /**
     * Returns the live reverse-index bucket of holders with a score on {@code objective},
     * {@link HolderBucketIndex#EMPTY} when confirmed empty, or {@code null} if reverse indexing
     * is not active on this scoreboard instance.
     */
    @Nullable
    default HolderBucketIndex mcfjit$getObjectiveHolderIndex(@Nullable Objective objective) {
        return null;
    }

    /**
     * Returns the live reverse-index bucket of members currently in {@code team},
     * {@link HolderBucketIndex#EMPTY} when confirmed empty, or {@code null} if team indexing
     * is not active on this scoreboard instance.
     */
    @Nullable
    default HolderBucketIndex mcfjit$getTeamMemberIndex(@Nullable PlayerTeam team) {
        return null;
    }
}
