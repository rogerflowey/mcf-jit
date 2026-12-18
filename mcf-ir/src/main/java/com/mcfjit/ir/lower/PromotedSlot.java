package com.mcfjit.ir.lower;

import com.mcfjit.ir.model.ScoreSlot;

import java.util.Objects;

/**
 * Descriptor of a {@code dummy} named scoreboard slot promoted to a JVM local {@code int}
 * register with bit {@code (1L << promotedIdx)} in {@code presentMask} and {@code dirtyMask}.
 */
public record PromotedSlot(
        int promotedIdx,
        ScoreSlot slot,
        String holderName,
        String objective
) {
    public PromotedSlot {
        Objects.requireNonNull(slot, "slot");
        Objects.requireNonNull(holderName, "holderName");
        Objects.requireNonNull(objective, "objective");
    }
}
