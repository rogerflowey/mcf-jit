package com.mcfjit.turbo.advancement;

import com.mcfjit.turbo.TurboServerAccess;
import com.mcfjit.turbo.common.AbstractTriggerIndex;
import com.mcfjit.turbo.common.HolderSetBucket;
import net.minecraft.advancements.AdvancementHolder;
import net.minecraft.advancements.triggers.SimpleCriterionTrigger;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderSet;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.PlayerAdvancements;
import net.minecraft.server.level.ServerPlayer;
import org.jetbrains.annotations.Nullable;
//? if >=26.3 {
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.item.crafting.Recipe;
import java.util.Optional;
//? }

import java.util.List;
import java.util.Objects;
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

    private volatile @Nullable IndexedCriterionTrigger<T> attachedTrigger;

    /**
     * Canonical static criterion deduplication key shared across all players on the same server
     * and reload epoch (Battle D3).
     * <p>
     * Compares {@link AdvancementHolder} by object identity ({@code ==}) so two coexisting servers
     * or pre/post-{@code /reload} epochs with distinct {@code AdvancementRewards} never alias, while
     * all players sharing a server's loaded {@code AdvancementHolder} deduplicate to a single
     * static criterion ID. Compares {@code criterion} and {@code trigger} by value equality so
     * value-equal listener removal works seamlessly.
     */
    public static final class CriterionKey<T extends SimpleCriterionTrigger.SimpleInstance> {
        private final AdvancementHolder advancement;
        private final String criterion;
        private final T trigger;
        private final int hash;

        public CriterionKey(TriggerEntry<T> entry) {
            this.advancement = entry.advancement();
            this.criterion = entry.criterion();
            this.trigger = entry.trigger();
            int h = System.identityHashCode(this.advancement);
            h = 31 * h + Objects.hashCode(this.criterion);
            h = 31 * h + Objects.hashCode(this.trigger);
            this.hash = h;
        }

        @Override
        public int hashCode() {
            return hash;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof CriterionKey<?> other)) return false;
            return this.advancement == other.advancement
                    && Objects.equals(this.criterion, other.criterion)
                    && Objects.equals(this.trigger, other.trigger);
        }
    }

    protected McTriggerIndex(String triggerName) {
        super(triggerName, PLAYER_STORE);
    }

    /**
     * Associates this index with its owning {@link IndexedCriterionTrigger} so dispatch can
     * verify that an absent/empty bucket does not hide unindexed live Vanilla listeners.
     */
    public void attachTrigger(@Nullable IndexedCriterionTrigger<T> trigger) {
        this.attachedTrigger = trigger;
    }

    /**
     * Returns {@code true} iff the attached Vanilla {@code SimpleCriterionTrigger} currently
     * retains active listeners for {@code pa} while this index has no populated bucket for it.
     */
    protected final boolean hasUnindexedVanillaListeners(@Nullable PlayerAdvancements pa) {
        IndexedCriterionTrigger<T> trigger = this.attachedTrigger;
        return pa != null && trigger != null && trigger.dpturbo$listenerCount(pa) > 0;
    }

    @Nullable
    protected static MinecraftServer serverOf(@Nullable ServerPlayer player) {
        if (player == null) return null;
        MinecraftServer server = TurboServerAccess.serverOf(player);
        return server != null ? server : AdvancementIndexRegistry.serverOf(player.getAdvancements());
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
