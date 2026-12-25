package com.mcfjit.turbo.advancement;

import com.mcfjit.turbo.TurboStats;
import com.mcfjit.turbo.common.DenseIdList;
import com.mcfjit.turbo.common.SharedCriterionRegistry;
import com.mcfjit.turbo.common.SharedHolderSetIndex;
import net.minecraft.advancements.CriterionTrigger;
import net.minecraft.advancements.criterion.ContextAwarePredicate;
import net.minecraft.advancements.criterion.EntityPredicate;
import net.minecraft.advancements.criterion.SimpleCriterionTrigger;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.PlayerAdvancements;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.storage.loot.LootContext;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.BitSet;
import java.util.List;
import java.util.Optional;
import java.util.function.Consumer;

/**
 * Shared base class for server-shared inverted advancement trigger indices backed by
 * {@link SharedCriterionRegistry} + per-player {@link BitSet} active masks (Battle D1 &amp; D3).
 * <p>
 * Eliminates duplicated {@code StaticCriterion}/{@code SharedState}/{@code PlayerBucket}
 * lifecycle, pending-tag fallback, active-candidate counting/collection, and zero-allocation
 * multi-pass dispatch across {@link ConsumeItemTriggerIndex}, {@link RecipeCraftedTriggerIndex},
 * {@link ItemUsedOnLocationTriggerIndex}, and {@link EntityEventTriggerIndex}.
 */
public abstract class SharedBitSetTriggerIndex<
        T extends SimpleCriterionTrigger.SimpleInstance,
        M extends SharedBitSetTriggerIndex.StaticCriterionBase<T>,
        S extends SharedBitSetTriggerIndex.SharedStateBase<T, M>>
        extends McTriggerIndex<T> {

    /** Stateless instance matcher invoked inside {@link #dispatchLists} without closure allocation. */
    @FunctionalInterface
    protected interface InstanceMatcher<T, A, B> {
        boolean matches(T inst, A arg1, B arg2);
    }

    protected SharedBitSetTriggerIndex(String name) {
        super(name);
    }

    protected abstract S createSharedState();

    @Override
    protected PlayerBucketBase<CriterionTrigger.Listener<T>> createBucket(PlayerAdvancements player) {
        return new BitSetPlayerBucket<>(resolveSharedState(player, this::createSharedState));
    }

    @Override
    public void clear() {
        super.clear();
        clearAllSharedStates();
    }

    int staticAnalysisCount() {
        return totalStaticAnalysisCount();
    }

    int sharedActiveEntryCount() {
        return totalSharedActiveEntryCount();
    }

    /**
     * Zero-allocation multi-pass evaluation across up to 5 posting lists (null entries skipped),
     * handling active bitmask filtering, lazy {@code EntityPredicate.createContext}, optional
     * {@link TriggerEvalCache} scoping, stats recording, and matched listener invocation.
     */
    protected final <A, B> void dispatchLists(
            @Nullable MinecraftServer server,
            ServerPlayer player,
            PlayerAdvancements pa,
            BitSetPlayerBucket<T, M, S> bucket,
            @Nullable DenseIdList l0,
            @Nullable DenseIdList l1,
            @Nullable DenseIdList l2,
            @Nullable DenseIdList l3,
            @Nullable DenseIdList l4,
            A arg1,
            B arg2,
            InstanceMatcher<T, A, B> matcher,
            boolean openEvalCacheForPlayerCtx
    ) {
        BitSet active = bucket.activeCriteria;
        Object[] metas = bucket.shared.registry.rawMetadata();
        int candidateCount = 0;
        LootContext playerCtx = null;
        TriggerEvalCache prevCache = null;
        List<CriterionTrigger.Listener<T>> matched = null;

        try {
            for (int pass = 0; pass < 5; pass++) {
                DenseIdList list = switch (pass) {
                    case 0 -> l0;
                    case 1 -> l1;
                    case 2 -> l2;
                    case 3 -> l3;
                    case 4 -> l4;
                    default -> null;
                };
                if (list == null || list.isEmpty()) continue;
                int[] ids = list.rawArray();
                int n = Math.min(list.size(), ids.length);
                for (int i = 0; i < n; i++) {
                    int id = ids[i];
                    if (!active.get(id)) continue;
                    @SuppressWarnings("unchecked")
                    M sc = (id < metas.length) ? (M) metas[id] : null;
                    if (sc == null) continue;
                    candidateCount++;
                    T inst = sc.listener.trigger();
                    if (!matcher.matches(inst, arg1, arg2)) {
                        continue;
                    }
                    if (sc.hasPlayerPredicate) {
                        if (playerCtx == null) {
                            playerCtx = EntityPredicate.createContext(player, player);
                            if (openEvalCacheForPlayerCtx) {
                                //? if >=1.21.5 {
                                prevCache = TriggerEvalCache.open(player.level(), playerCtx);
                                //? } else {
                                //prevCache = TriggerEvalCache.open(player.serverLevel(), playerCtx);
                                //? }
                            }
                        }
                        Optional<ContextAwarePredicate> playerPred = inst.player();
                        if (playerPred.isPresent() && !playerPred.get().matches(playerCtx)) {
                            continue;
                        }
                    }
                    if (matched == null) {
                        matched = new ArrayList<>(2);
                    }
                    matched.add(sc.listener);
                }
            }
        } finally {
            if (openEvalCacheForPlayerCtx && playerCtx != null) {
                TriggerEvalCache.close(prevCache);
            }
        }

        TurboStats.recordTriggerDispatch(server, statsSlot(), triggerName(), bucket.totalCount, candidateCount);
        if (matched != null) {
            for (int i = 0, n = matched.size(); i < n; i++) {
                matched.get(i).run(pa);
            }
        }
    }

    protected static boolean hasAnyActive(@Nullable DenseIdList list, BitSet active) {
        if (list == null || list.isEmpty()) return false;
        int[] ids = list.rawArray();
        int n = Math.min(list.size(), ids.length);
        for (int i = 0; i < n; i++) {
            if (active.get(ids[i])) return true;
        }
        return false;
    }

    protected static int countActive(@Nullable DenseIdList list, BitSet active) {
        if (list == null || list.isEmpty()) return 0;
        int[] ids = list.rawArray();
        int n = Math.min(list.size(), ids.length);
        int c = 0;
        for (int i = 0; i < n; i++) {
            if (active.get(ids[i])) c++;
        }
        return c;
    }

    @SuppressWarnings("unchecked")
    protected static <T extends SimpleCriterionTrigger.SimpleInstance> void collectActive(
            @Nullable DenseIdList list,
            BitSet active,
            Object[] listeners,
            List<CriterionTrigger.Listener<T>> out
    ) {
        if (list == null || list.isEmpty()) return;
        int[] ids = list.rawArray();
        int n = Math.min(list.size(), ids.length);
        for (int i = 0; i < n; i++) {
            int id = ids[i];
            if (active.get(id) && id < listeners.length && listeners[id] != null) {
                out.add((CriterionTrigger.Listener<T>) listeners[id]);
            }
        }
    }

    protected static class StaticCriterionBase<T extends SimpleCriterionTrigger.SimpleInstance> {
        final CriterionTrigger.Listener<T> listener;
        final boolean hasPlayerPredicate;

        protected StaticCriterionBase(CriterionTrigger.Listener<T> listener) {
            this.listener = listener;
            this.hasPlayerPredicate = listener.trigger().player().isPresent();
        }
    }

    protected abstract static class SharedStateBase<
            T extends SimpleCriterionTrigger.SimpleInstance,
            M extends StaticCriterionBase<T>>
            implements ServerSharedState {

        final SharedCriterionRegistry<CriterionKey<T>, CriterionTrigger.Listener<T>, M> registry =
                new SharedCriterionRegistry<>();
        final DenseIdList wildcardIds = new DenseIdList();

        @Override
        public final int staticAnalysisCount() {
            return registry.staticAnalysisCount();
        }

        @Override
        public final int sharedActiveEntryCount() {
            return registry.activeEntryCount();
        }

        @Override
        public final synchronized void clear() {
            registry.clear();
            resetEmpty();
        }

        final synchronized int lookupId(CriterionKey<T> key) {
            return registry.lookupId(key);
        }

        final synchronized int acquire(CriterionKey<T> key, CriterionTrigger.Listener<T> listener) {
            return registry.acquire(key, listener, this::analyzeStatic, this::indexStaticById);
        }

        final synchronized void release(int id) {
            registry.release(id, this::evictStaticById, this::resetEmpty);
        }

        @Nullable
        final M meta(int id) {
            return registry.metadata(id);
        }

        protected final void resolvePendingIndex(SharedHolderSetIndex<?> index, Consumer<M> onFallbackToWildcard) {
            if (!index.hasPending()) return;
            index.tryResolvePending(id -> {
                M sc = registry.metadata(id);
                if (sc != null) {
                    onFallbackToWildcard.accept(sc);
                    wildcardIds.addUnchecked(id);
                }
            });
        }

        private void indexStaticById(int id) {
            M sc = registry.metadata(id);
            if (sc != null) {
                indexStatic(id, sc);
            }
        }

        private void evictStaticById(int id) {
            M sc = registry.metadata(id);
            if (sc != null) {
                evictStatic(id, sc);
            }
        }

        private void resetEmpty() {
            clearSubIndices();
            wildcardIds.clear();
        }

        protected abstract M analyzeStatic(CriterionTrigger.Listener<T> listener);
        protected abstract void indexStatic(int id, M sc);
        protected abstract void evictStatic(int id, M sc);
        protected abstract void clearSubIndices();
        protected abstract boolean isIndexed(int id);
        protected abstract boolean isWildcard(M sc);
        protected abstract boolean isPending(int id);
    }

    protected static final class BitSetPlayerBucket<
            T extends SimpleCriterionTrigger.SimpleInstance,
            M extends StaticCriterionBase<T>,
            S extends SharedStateBase<T, M>>
            extends PlayerBucketBase<CriterionTrigger.Listener<T>> {

        final S shared;
        final BitSet activeCriteria = new BitSet();
        int totalCount;

        BitSetPlayerBucket(S shared) {
            this.shared = shared;
        }

        @Override
        public boolean add(CriterionTrigger.Listener<T> listener) {
            CriterionKey<T> key = new CriterionKey<>(listener);
            int existingId = shared.lookupId(key);
            if (existingId >= 0 && activeCriteria.get(existingId)) {
                return false;
            }
            int id = shared.acquire(key, listener);
            activeCriteria.set(id);
            totalCount++;
            return true;
        }

        @Override
        public boolean remove(CriterionTrigger.Listener<T> listener) {
            int id = shared.lookupId(new CriterionKey<>(listener));
            if (id < 0 || !activeCriteria.get(id)) {
                return false;
            }
            activeCriteria.clear(id);
            totalCount--;
            shared.release(id);
            return true;
        }

        @Override
        public int totalCount() {
            return totalCount;
        }

        @Override
        public int indexedCount() {
            int c = 0;
            for (int id = activeCriteria.nextSetBit(0); id >= 0; id = activeCriteria.nextSetBit(id + 1)) {
                if (shared.isIndexed(id)) c++;
            }
            return c;
        }

        @Override
        public int wildcardCount() {
            int c = 0;
            for (int id = activeCriteria.nextSetBit(0); id >= 0; id = activeCriteria.nextSetBit(id + 1)) {
                M sc = shared.meta(id);
                if (sc != null && shared.isWildcard(sc)) c++;
            }
            return c;
        }

        @Override
        public int pendingTagCount() {
            int c = 0;
            for (int id = activeCriteria.nextSetBit(0); id >= 0; id = activeCriteria.nextSetBit(id + 1)) {
                if (shared.isPending(id)) c++;
            }
            return c;
        }

        @Override
        public void clear() {
            for (int id = activeCriteria.nextSetBit(0); id >= 0; id = activeCriteria.nextSetBit(id + 1)) {
                shared.release(id);
            }
            activeCriteria.clear();
            totalCount = 0;
            super.clear();
        }
    }
}
