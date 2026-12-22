package com.mcfjit.fabric12111;

import it.unimi.dsi.fastutil.objects.Reference2ObjectOpenHashMap;
import net.minecraft.world.scores.Objective;
import net.minecraft.world.scores.Score;
import net.minecraft.world.scores.Scoreboard;
import org.jetbrains.annotations.Nullable;

import java.util.UUID;

/**
 * Public duck interface injected onto package-private {@code net.minecraft.world.scores.PlayerScores}
 * for direct O(1) entity score access, reverse-index holder identity, and object-level detachment
 * invalidation (Battle C1).
 */
public interface TrackablePlayerScores {
    Reference2ObjectOpenHashMap<Objective, Score> mcfjit$getScores();
    boolean mcfjit$isDetached();
    void mcfjit$markDetached();
    Scoreboard mcfjit$getOwner();
    void mcfjit$setOwner(Scoreboard owner);

    @Nullable
    default String mcfjit$getHolderName() {
        return null;
    }

    @Nullable
    default UUID mcfjit$getParsedUuid() {
        return null;
    }

    default void mcfjit$setHolderIdentity(Scoreboard owner, @Nullable String holderName, @Nullable UUID parsedUuid) {
        mcfjit$setOwner(owner);
    }
}
