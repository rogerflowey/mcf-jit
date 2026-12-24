package com.mcfjit.jit.abi;

import java.util.Objects;

/**
 * Immutable compile-time {@code ConstPool} reference for a static named scoreboard slot
 * {@code (holder, objective)}. Adapters (e.g. {@code ScoreRuntimeOps}) link this once at
 * hidden-class load time into a direct-linked slot object caching {@code (Scoreboard, Objective, Score)}
 * pointers, bypassing {@code ScoreSlotTable} Murmur3 hashing and string lookups on the hot path.
 */
public record NamedScoreRef(String holder, String objective) {
    public NamedScoreRef {
        Objects.requireNonNull(holder, "holder");
        Objects.requireNonNull(objective, "objective");
    }
}
