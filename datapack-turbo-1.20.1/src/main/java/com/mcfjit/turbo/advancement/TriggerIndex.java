package com.mcfjit.turbo.advancement;

import net.minecraft.advancements.CriterionTrigger;
import net.minecraft.advancements.critereon.AbstractCriterionTriggerInstance;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.PlayerAdvancements;

/**
 * Per-trigger inverted listener index contract mirrored with Vanilla {@code SimpleCriterionTrigger}.
 */
public interface TriggerIndex<T extends AbstractCriterionTriggerInstance> {

    String name();

    void onListenerAdded(PlayerAdvancements playerAdvancements, CriterionTrigger.Listener<T> listener);

    void onListenerRemoved(PlayerAdvancements playerAdvancements, CriterionTrigger.Listener<T> listener);

    void onPlayerRemoved(PlayerAdvancements playerAdvancements);

    default void onAdvancementStateChanged(PlayerAdvancements playerAdvancements, ResourceLocation advancementId, boolean done) {}

    default void onDataPackReload() {}

    void clear();

    IndexCoverageSnapshot snapshot();
}
