package com.mcfjit.ir.lower;

import com.mcfjit.ir.model.ScoreSlot;

import java.util.Objects;

/**
 * Metadata for a {@code dummy} scoreboard slot promoted to a JVM local {@code int} register.
 */
public record PromotedSlot(
        int promotedIdx,
        ScoreSlot slot,
        String holderName,
        String objective,
        int holderConstId,
        int objectiveConstId
) {
    public PromotedSlot {
        Objects.requireNonNull(slot, "slot");
        Objects.requireNonNull(holderName, "holderName");
        Objects.requireNonNull(objective, "objective");
    }
}
