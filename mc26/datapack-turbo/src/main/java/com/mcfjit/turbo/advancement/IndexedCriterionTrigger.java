package com.mcfjit.turbo.advancement;

import net.minecraft.advancements.triggers.SimpleCriterionTrigger;
import net.minecraft.server.PlayerAdvancements;
import org.jetbrains.annotations.Nullable;

/**
 * Duck interface applied to {@link SimpleCriterionTrigger} by {@code MixinSimpleCriterionTrigger}.
 */
public interface IndexedCriterionTrigger<T extends SimpleCriterionTrigger.SimpleInstance> {

    @Nullable
    TriggerIndex<T> dpturbo$getTriggerIndex();

    void dpturbo$setTriggerIndex(TriggerIndex<T> index);

    int dpturbo$listenerCount(PlayerAdvancements playerAdvancements);
}
