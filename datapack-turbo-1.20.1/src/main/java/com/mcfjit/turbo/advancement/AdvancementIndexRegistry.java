package com.mcfjit.turbo.advancement;

import net.minecraft.advancements.critereon.AbstractCriterionTriggerInstance;
import net.minecraft.advancements.critereon.SimpleCriterionTrigger;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.PlayerAdvancements;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Central registry of all active MC 1.20.1 advancement trigger indices.
 */
public final class AdvancementIndexRegistry {

    private static final CopyOnWriteArrayList<TriggerIndex<?>> INDICES = new CopyOnWriteArrayList<>();

    private AdvancementIndexRegistry() {}

    @SuppressWarnings("unchecked")
    public static <T extends AbstractCriterionTriggerInstance> void attach(
            SimpleCriterionTrigger<T> trigger,
            TriggerIndex<T> index
    ) {
        if (trigger instanceof IndexedCriterionTrigger<?> raw) {
            IndexedCriterionTrigger<T> indexed = (IndexedCriterionTrigger<T>) raw;
            if (indexed.dpturbo$getTriggerIndex() != null) {
                return;
            }
            indexed.dpturbo$setTriggerIndex(index);
            INDICES.add(index);
        }
    }

    public static int indexedTriggerCount() {
        return INDICES.size();
    }

    public static List<TriggerIndex<?>> allIndices() {
        return Collections.unmodifiableList(INDICES);
    }

    public static List<IndexCoverageSnapshot> snapshots() {
        List<IndexCoverageSnapshot> out = new ArrayList<>(INDICES.size());
        for (TriggerIndex<?> idx : INDICES) {
            out.add(idx.snapshot());
        }
        return out;
    }

    public static void notifyAdvancementStateChanged(
            PlayerAdvancements playerAdvancements,
            ResourceLocation advancementId,
            boolean done
    ) {
        for (int i = 0; i < INDICES.size(); i++) {
            INDICES.get(i).onAdvancementStateChanged(playerAdvancements, advancementId, done);
        }
    }

    public static void onDataPackReload() {
        for (int i = 0; i < INDICES.size(); i++) {
            INDICES.get(i).onDataPackReload();
        }
    }

    public static void clearAll() {
        for (int i = 0; i < INDICES.size(); i++) {
            INDICES.get(i).clear();
        }
    }
}
