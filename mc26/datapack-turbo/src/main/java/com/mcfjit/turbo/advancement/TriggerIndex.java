package com.mcfjit.turbo.advancement;

import com.mcfjit.turbo.common.IndexCoverageSnapshot;
import net.minecraft.advancements.triggers.SimpleCriterionTrigger;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.PlayerAdvancements;
import org.jetbrains.annotations.Nullable;

import java.util.function.Predicate;

/**
 * Per-{@link SimpleCriterionTrigger} secondary inverted index synchronized with
 * listener registration, unregistration, and reload clearing.
 */
public interface TriggerIndex<T extends SimpleCriterionTrigger.SimpleInstance> {

    String triggerName();

    void addListener(PlayerAdvancements playerAdvancements, TriggerEntry<T> listener);

    void removeListener(PlayerAdvancements playerAdvancements, TriggerEntry<T> listener);

    void removeAllListeners(PlayerAdvancements playerAdvancements);

    default void clearMatching(Predicate<? super PlayerAdvancements> ownerPredicate) {
    }

    default void onServerStopped(@Nullable MinecraftServer server) {
    }

    default void clear() {
    }

    default void onAdvancementCompleted(PlayerAdvancements playerAdvancements, Identifier advancementId) {
    }

    default void onAdvancementRevoked(PlayerAdvancements playerAdvancements, Identifier advancementId) {
    }

    IndexCoverageSnapshot coverageSnapshot();
}
