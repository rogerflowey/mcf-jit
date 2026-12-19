package com.mcfjit.turbo.advancement;

import com.mcfjit.turbo.common.AbstractTriggerIndex;
import com.mcfjit.turbo.common.HolderSetBucket;
import net.minecraft.advancements.triggers.SimpleCriterionTrigger;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderSet;
import net.minecraft.server.PlayerAdvancements;
//? if >=26.3 {
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.item.crafting.Recipe;
import java.util.Optional;
//? }

import java.util.List;
import java.util.function.Consumer;

/**
 * Minecraft-side adapter over {@link AbstractTriggerIndex} storing per-player buckets directly
 * on {@link PlayerAdvancements} via {@link IndexedPlayerAdvancements} (with a strictly weak
 * fallback store for unmixed unit-test stubs) and providing bound-safe {@link HolderSetBucket.KeySource}
 * helpers (ADR-6 &amp; ADR-7).
 */
public abstract class McTriggerIndex<T extends SimpleCriterionTrigger.SimpleInstance>
        extends AbstractTriggerIndex<T, PlayerAdvancements, TriggerEntry<T>>
        implements TriggerIndex<T> {

    private static final WeakPlayerBucketStore<PlayerAdvancements> UNMIXED_TEST_FALLBACK =
            new WeakPlayerBucketStore<>();

    /**
     * Intrinsic per-player store: reads/writes buckets directly on {@link PlayerAdvancements}
     * via {@link IndexedPlayerAdvancements} in live MC runtimes, and falls back to a strictly
     * weak map when unit tests allocate {@link PlayerAdvancements} stubs without Mixins.
     */
    public static final PlayerBucketStore<PlayerAdvancements> PLAYER_STORE = new PlayerBucketStore<>() {
        @Override
        public Object get(PlayerAdvancements player, Object indexKey) {
            if (player instanceof IndexedPlayerAdvancements indexed) {
                return indexed.dpturbo$getTriggerBucket(indexKey);
            }
            return UNMIXED_TEST_FALLBACK.get(player, indexKey);
        }

        @Override
        public void put(PlayerAdvancements player, Object indexKey, Object bucket) {
            if (player instanceof IndexedPlayerAdvancements indexed) {
                indexed.dpturbo$putTriggerBucket(indexKey, bucket);
            } else {
                UNMIXED_TEST_FALLBACK.put(player, indexKey, bucket);
            }
        }

        @Override
        public void remove(PlayerAdvancements player, Object indexKey) {
            if (player instanceof IndexedPlayerAdvancements indexed) {
                indexed.dpturbo$removeTriggerBucket(indexKey);
            } else {
                UNMIXED_TEST_FALLBACK.remove(player, indexKey);
            }
        }
    };

    protected McTriggerIndex(String triggerName) {
        super(triggerName, PLAYER_STORE);
    }

    /**
     * Creates a bound-safe {@link HolderSetBucket.KeySource} for a single {@link HolderSet}
     * whose elements are dereferenced via {@link Holder#value()}.
     * Defensively verifies {@link Holder#isBound()} on every element so unbound holders fail closed.
     */
    public static <K> HolderSetBucket.KeySource<K> holderSetValues(HolderSet<K> hs) {
        return new HolderSetBucket.KeySource<>() {
            @Override
            public boolean isBound() {
                return PredicateConstraintExtractor.isHolderSetFullyBound(hs);
            }

            @Override
            public boolean extractKeys(Consumer<K> sink) {
                if (!hs.isBound()) {
                    return false;
                }
                for (Holder<K> holder : hs) {
                    if (!holder.isBound()) {
                        return false;
                    }
                    sink.accept(holder.value());
                }
                return true;
            }
        };
    }

    /**
     * Creates a bound-safe {@link HolderSetBucket.KeySource} spanning multiple {@link HolderSet}s
     * (e.g., multi-item AND {@code InventoryChangeTrigger} criteria).
     */
    public static <K> HolderSetBucket.KeySource<K> multiHolderSetValues(
            List<HolderSet<K>> sets,
            boolean rejectEmptySet
    ) {
        return new HolderSetBucket.KeySource<>() {
            @Override
            public boolean isBound() {
                for (int i = 0, n = sets.size(); i < n; i++) {
                    if (!PredicateConstraintExtractor.isHolderSetFullyBound(sets.get(i))) {
                        return false;
                    }
                }
                return true;
            }

            @Override
            public boolean extractKeys(Consumer<K> sink) {
                for (int i = 0, n = sets.size(); i < n; i++) {
                    HolderSet<K> hs = sets.get(i);
                    if (!hs.isBound()) {
                        return false;
                    }
                    if (rejectEmptySet && hs.size() == 0) {
                        return false;
                    }
                    for (Holder<K> holder : hs) {
                        if (!holder.isBound()) {
                            return false;
                        }
                        sink.accept(holder.value());
                    }
                }
                return true;
            }
        };
    }

    //? if >=26.3 {
    /**
     * Creates a bound-safe {@link HolderSetBucket.KeySource} extracting {@link ResourceKey}s
     * from a recipe {@link HolderSet} (without requiring {@link Holder#value()} binding).
     */
    public static HolderSetBucket.KeySource<ResourceKey<Recipe<?>>> recipeHolderSetKeys(
            HolderSet<Recipe<?>> hs
    ) {
        return new HolderSetBucket.KeySource<>() {
            @Override
            public boolean isBound() {
                return PredicateConstraintExtractor.isHolderSetBound(hs);
            }

            @Override
            public boolean extractKeys(Consumer<ResourceKey<Recipe<?>>> sink) {
                if (!hs.isBound()) {
                    return false;
                }
                for (Holder<Recipe<?>> holder : hs) {
                    Optional<ResourceKey<Recipe<?>>> keyOpt = holder.unwrapKey();
                    if (keyOpt.isEmpty()) {
                        return false;
                    }
                    sink.accept(keyOpt.get());
                }
                return true;
            }
        };
    }
    //? }
}
