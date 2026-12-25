package com.mcfjit.fabric12111;

/**
 * Duck interface injected onto {@link net.minecraft.world.scores.Objective} tracking a
 * per-objective monotonic epoch bumped ONLY when a brand-new non-UUID score entry is inserted
 * into THIS objective.
 * <p>
 * Isolates negative-cached {@link ScoreRuntimeOps.LinkedNamedScoreSlot} bindings across
 * unrelated objectives so inserting a fake-player score on objective B never invalidates
 * negative caches on objective A.
 */
public interface TrackableObjective {
    long mcfjit$getNonUuidInsertEpoch();
    void mcfjit$bumpNonUuidInsertEpoch();
}
