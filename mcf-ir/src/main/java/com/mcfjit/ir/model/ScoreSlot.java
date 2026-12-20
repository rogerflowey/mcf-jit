package com.mcfjit.ir.model;

import java.util.Objects;

/**
 * Identifies a scoreboard slot {@code (holder, objective)} along with whether the objective
 * is a {@code dummy} objective (promotable to a JVM local {@code int} between opaque barriers)
 * or a non-dummy {@code criterion} objective (never promoted).
 */
public record ScoreSlot(ScoreHolder holder, String objective, boolean isDummy, String objectiveParamName) {

    public ScoreSlot(ScoreHolder holder, String objective, boolean isDummy) {
        this(holder, objective, isDummy, null);
    }

    public ScoreSlot {
        Objects.requireNonNull(holder, "holder");
        Objects.requireNonNull(objective, "objective");
        if (objectiveParamName != null) {
            isDummy = false; // Dynamic objective can NEVER be promoted as a dummy local!
        }
    }

    public static ScoreSlot dummyNamed(String name, String objective) {
        return new ScoreSlot(new ScoreHolder.Named(name), objective, true, null);
    }

    public static ScoreSlot criterionNamed(String name, String objective) {
        return new ScoreSlot(new ScoreHolder.Named(name), objective, false, null);
    }

    public static ScoreSlot dummySelf(String objective) {
        return new ScoreSlot(ScoreHolder.SELF, objective, true, null);
    }

    /** Scoreboard slot whose objective name comes from a macro parameter {@code $(objectiveParamName)}. */
    public static ScoreSlot dynamicObjective(ScoreHolder holder, String objectiveParamName) {
        Objects.requireNonNull(objectiveParamName, "objectiveParamName");
        return new ScoreSlot(holder, "$(" + objectiveParamName + ")", false, objectiveParamName);
    }

    public boolean hasDynamicObjective() {
        return objectiveParamName != null;
    }

    public boolean isPromotableNamedDummy() {
        return isDummy && !hasDynamicObjective() && holder instanceof ScoreHolder.Named n && !n.isWildcard();
    }

    /**
     * Returns {@code true} iff this slot's objective is {@code dummy} under {@code pack}.
     * <p>
     * When {@code pack != null}, an explicit {@link ObjectiveKind} entry or an authoritative
     * scoreboard snapshot ({@link IrPack#AUTHORITATIVE_SNAPSHOT_KEY}) in {@code pack} overrides
     * the cached {@link #isDummy} bit (so raw IR lifted with neutral {@code Map.of()} never
     * leaks stale dummy assumptions across scoreboard mutations). When {@code pack} has neither
     * an explicit entry for {@link #objective} nor an authoritative snapshot, falls back to
     * {@link #isDummy}.
     */
    public boolean isDummy(IrPack pack) {
        if (hasDynamicObjective()) return false;
        if (pack == null) return isDummy;
        ObjectiveKind kind = pack.objectiveKinds().get(objective);
        if (kind != null) {
            return kind == ObjectiveKind.DUMMY;
        }
        if (pack.objectiveKinds().containsKey(IrPack.AUTHORITATIVE_SNAPSHOT_KEY)) {
            return false;
        }
        return isDummy;
    }

    /**
     * Returns {@code true} iff this slot is a named non-wildcard {@code dummy} score eligible
     * for register promotion, DSE, and LICM under {@code pack}.
     */
    public boolean isPromotableNamedDummy(IrPack pack) {
        return isDummy(pack) && holder instanceof ScoreHolder.Named n && !n.isWildcard();
    }

    public ScoreSlot withDummy(boolean dummy) {
        if (hasDynamicObjective()) return this;
        return this.isDummy == dummy ? this : new ScoreSlot(holder, objective, dummy, null);
    }
}
