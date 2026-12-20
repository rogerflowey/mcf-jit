package com.mcfjit.turbo.advancement;

import net.minecraft.advancements.CriterionTrigger;
import net.minecraft.advancements.criterion.SimpleCriterionTrigger;
import net.minecraft.server.PlayerAdvancements;
import org.jetbrains.annotations.Nullable;

import java.util.Map;
import java.util.Set;

/**
 * Duck interface applied to {@link SimpleCriterionTrigger} by {@code MixinSimpleCriterionTrigger}.
 */
public interface IndexedCriterionTrigger<T extends SimpleCriterionTrigger.SimpleInstance> {

    @Nullable
    TriggerIndex<T> dpturbo$getTriggerIndex();

    void dpturbo$setTriggerIndex(TriggerIndex<T> index);

    Map<PlayerAdvancements, Set<CriterionTrigger.Listener<T>>> dpturbo$getPlayersMap();

    default int dpturbo$listenerCount(PlayerAdvancements playerAdvancements) {
        Set<CriterionTrigger.Listener<T>> set = dpturbo$getPlayersMap().get(playerAdvancements);
        return set == null ? 0 : set.size();
    }
}
