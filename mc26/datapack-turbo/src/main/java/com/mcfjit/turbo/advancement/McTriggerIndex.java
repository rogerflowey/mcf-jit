package com.mcfjit.turbo.advancement;

import com.mcfjit.turbo.TurboServerAccess;
import com.mcfjit.turbo.common.AbstractTriggerIndex;
import com.mcfjit.turbo.common.HolderSetBucket;
import com.mcfjit.turbo.common.TurboServerContext;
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

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.function.Consumer;
import java.util.function.Supplier;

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
    private final Object sharedStateLock = new Object();
    private volatile @Nullable ServerSharedState detachedSharedState;
    private final Map<MinecraftServer, ServerSharedState> unmixedServerStates = new WeakHashMap<>();
    private final Set<ServerSharedState> trackedServerStates = Collections.newSetFromMap(new WeakHashMap<>());

    /**
     * Per-server shared static trigger state managed by {@link McTriggerIndex} (P0-14).
     */
    protected interface ServerSharedState {
        int staticAnalysisCount();
        int sharedActiveEntryCount();
        void clear();
    }

    @SuppressWarnings("unchecked")
    protected final <S extends ServerSharedState> S resolveSharedState(
            @Nullable PlayerAdvancements pa,
            Supplier<S> factory
    ) {
        return resolveSharedStateForServer(AdvancementIndexRegistry.serverOf(pa), factory);
    }

    @SuppressWarnings("unchecked")
    protected final <S extends ServerSharedState> S resolveSharedStateForServer(
            @Nullable MinecraftServer server,
            Supplier<S> factory
    ) {
        if (server == null) {
            ServerSharedState d = this.detachedSharedState;
            if (d != null) {
                return (S) d;
            }
            synchronized (sharedStateLock) {
                d = this.detachedSharedState;
                if (d == null) {
                    d = Objects.requireNonNull(factory.get(), "sharedState");
                    this.detachedSharedState = d;
                }
                return (S) d;
            }
        }
        TurboServerContext ctx = TurboServerAccess.get(server);
        if (ctx != null) {
            S state = ctx.getTriggerState(this);
            if (state != null) {
                return state;
            }
            state = ctx.getOrCreateTriggerState(this, factory);
            synchronized (sharedStateLock) {
                trackedServerStates.add(state);
            }
            return state;
        }
        synchronized (sharedStateLock) {
            ServerSharedState existing = unmixedServerStates.get(server);
            if (existing != null) {
                return (S) existing;
            }
            S created = Objects.requireNonNull(factory.get(), "sharedState");
            unmixedServerStates.put(server, created);
            trackedServerStates.add(created);
            return created;
        }
    }

    @Nullable
    final ServerSharedState peekSharedStateForServer(@Nullable MinecraftServer server) {
        if (server == null) {
            return this.detachedSharedState;
        }
        TurboServerContext ctx = TurboServerAccess.get(server);
        if (ctx != null) {
            return ctx.getTriggerState(this);
        }
        synchronized (sharedStateLock) {
            return unmixedServerStates.get(server);
        }
    }

    @Override
    public void onServerStopped(@Nullable MinecraftServer server) {
        if (server == null) {
            clear();
            return;
        }
        ServerSharedState removed = null;
        TurboServerContext ctx = TurboServerAccess.get(server);
        if (ctx != null) {
            removed = ctx.removeTriggerState(this);
        }
        synchronized (sharedStateLock) {
            ServerSharedState unmixed = unmixedServerStates.remove(server);
            if (removed == null) {
                removed = unmixed;
            }
            if (removed != null) {
                trackedServerStates.remove(removed);
            }
        }
        if (removed != null) {
            removed.clear();
        }
    }

    protected final void clearAllSharedStates() {
        List<ServerSharedState> toClear;
        synchronized (sharedStateLock) {
            toClear = new ArrayList<>(trackedServerStates.size() + 1);
            if (detachedSharedState != null) {
                toClear.add(detachedSharedState);
            }
            toClear.addAll(trackedServerStates);
        }
        for (int i = 0, n = toClear.size(); i < n; i++) {
            ServerSharedState s = toClear.get(i);
            if (s != null) {
                s.clear();
            }
        }
    }

    final int totalStaticAnalysisCount() {
        int sum = 0;
        ServerSharedState d = this.detachedSharedState;
        if (d != null) {
            sum += d.staticAnalysisCount();
        }
        synchronized (sharedStateLock) {
            for (ServerSharedState s : trackedServerStates) {
                if (s != null) {
                    sum += s.staticAnalysisCount();
                }
            }
        }
        return sum;
    }

    final int totalSharedActiveEntryCount() {
        int sum = 0;
        ServerSharedState d = this.detachedSharedState;
        if (d != null) {
            sum += d.sharedActiveEntryCount();
        }
        synchronized (sharedStateLock) {
            for (ServerSharedState s : trackedServerStates) {
                if (s != null) {
                    sum += s.sharedActiveEntryCount();
                }
            }
        }
        return sum;
    }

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
