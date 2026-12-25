package com.mcfjit.jit.abi;

import java.util.Objects;

/**
 * Immutable compile-time {@code ConstPool} reference for a static scoreboard objective name.
 * Adapters (e.g. {@code ScoreRuntimeOps}) link this once at hidden-class load time into a
 * direct-linked {@code LinkedObjectiveSlot} caching {@code (ServerScoreboard, objGen, Objective, tracked, readOnly)},
 * eliminating per-call {@code ScoreSlotTable} Murmur3 hashing and string lookups for entity/selector score ops.
 */
public record ObjectiveRef(String objective) {
    public ObjectiveRef {
        Objects.requireNonNull(objective, "objective");
    }
}
