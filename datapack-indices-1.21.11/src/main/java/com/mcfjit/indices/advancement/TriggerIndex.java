package com.mcfjit.indices.advancement;

import net.minecraft.advancements.CriterionTrigger;
import net.minecraft.advancements.criterion.SimpleCriterionTrigger;
import net.minecraft.resources.Identifier;
import net.minecraft.server.PlayerAdvancements;

/**
 * Per-{@link SimpleCriterionTrigger} secondary inverted index synchronized with
 * {@code addPlayerListener} / {@code removePlayerListener} / {@code removePlayerListeners}.
 */
public interface TriggerIndex<T extends SimpleCriterionTrigger.SimpleInstance> {

    String triggerName();

    void addListener(PlayerAdvancements playerAdvancements, CriterionTrigger.Listener<T> listener);

    void removeListener(PlayerAdvancements playerAdvancements, CriterionTrigger.Listener<T> listener);

    void removeAllListeners(PlayerAdvancements playerAdvancements);

    default void onAdvancementCompleted(PlayerAdvancements playerAdvancements, Identifier advancementId) {
    }

    default void onAdvancementRevoked(PlayerAdvancements playerAdvancements, Identifier advancementId) {
    }

    IndexCoverageSnapshot coverageSnapshot();
}
