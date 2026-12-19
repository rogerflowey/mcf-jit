package com.mcfjit.turbo.advancement;

import net.minecraft.advancements.critereon.AbstractCriterionTriggerInstance;
import org.jetbrains.annotations.Nullable;

/**
 * Duck interface injected onto {@link net.minecraft.advancements.critereon.SimpleCriterionTrigger}.
 */
public interface IndexedCriterionTrigger<T extends AbstractCriterionTriggerInstance> {

    @Nullable
    TriggerIndex<T> dpturbo$getTriggerIndex();

    void dpturbo$setTriggerIndex(@Nullable TriggerIndex<T> index);
}
