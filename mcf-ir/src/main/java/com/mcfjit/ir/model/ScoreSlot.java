package com.mcfjit.ir.model;

import java.util.Objects;

/**
 * Identifies a scoreboard slot {@code (holder, objective)} along with whether the objective
 * is a {@code dummy} objective (promotable to a JVM local {@code int} between opaque barriers)
 * or a non-dummy {@code criterion} objective (never promoted).
 */
public record ScoreSlot(ScoreHolder holder, String objective, boolean isDummy) {

    public ScoreSlot {
        Objects.requireNonNull(holder, "holder");
        Objects.requireNonNull(objective, "objective");
    }

    public static ScoreSlot dummyNamed(String name, String objective) {
        return new ScoreSlot(new ScoreHolder.Named(name), objective, true);
    }

    public static ScoreSlot criterionNamed(String name, String objective) {
        return new ScoreSlot(new ScoreHolder.Named(name), objective, false);
    }

    public static ScoreSlot dummySelf(String objective) {
        return new ScoreSlot(ScoreHolder.SELF, objective, true);
    }

    public boolean isPromotableNamedDummy() {
        return isDummy && holder instanceof ScoreHolder.Named n && !n.isWildcard();
    }

    public ScoreSlot withDummy(boolean dummy) {
        return this.isDummy == dummy ? this : new ScoreSlot(holder, objective, dummy);
    }
}
