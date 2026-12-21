package com.mcfjit.turbo.advancement;

import com.mcfjit.turbo.common.IndexCoverageSnapshot;
import net.minecraft.advancements.CriterionTrigger;
import net.minecraft.advancements.criterion.SimpleCriterionTrigger;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.PlayerAdvancements;
import org.jetbrains.annotations.Nullable;

import java.util.function.Predicate;

/**
 * Per-{@link SimpleCriterionTrigger} secondary inverted index synchronized with
 * {@code addPlayerListener} / {@code removePlayerListener} / {@code removePlayerListeners}.
 */
public interface TriggerIndex<T extends SimpleCriterionTrigger.SimpleInstance> {

    String triggerName();

    void addListener(PlayerAdvancements playerAdvancements, CriterionTrigger.Listener<T> listener);

    void removeListener(PlayerAdvancements playerAdvancements, CriterionTrigger.Listener<T> listener);

    void removeAllListeners(PlayerAdvancements playerAdvancements);

    default void clearMatching(Predicate<? super PlayerAdvancements> ownerPredicate) {
    }

    default void onServerStopped(@Nullable MinecraftServer server) {
    }

    default void clear() {
    }

    default void onAdvancementCompleted(
            PlayerAdvancements playerAdvancements,
            net.minecraft.resources.Identifier advancementId
    ) {
    }

    default void onAdvancementRevoked(
            PlayerAdvancements playerAdvancements,
            net.minecraft.resources.Identifier advancementId
    ) {
    }

    IndexCoverageSnapshot coverageSnapshot();
}
