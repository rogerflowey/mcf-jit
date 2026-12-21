package com.mcfjit.turbo.advancement;

import com.mcfjit.turbo.TurboConfig;
import com.mcfjit.turbo.TurboStats;
import com.mcfjit.turbo.common.DenseIdList;
import com.mcfjit.turbo.common.HolderSetBucket;
import com.mcfjit.turbo.common.SharedCriterionRegistry;
import com.mcfjit.turbo.common.SharedHolderSetIndex;
import net.minecraft.advancements.CriterionTrigger;
import net.minecraft.advancements.criterion.ConsumeItemTrigger;
import net.minecraft.advancements.criterion.ContextAwarePredicate;
import net.minecraft.advancements.criterion.EntityPredicate;
import net.minecraft.advancements.criterion.ItemPredicate;
import net.minecraft.core.HolderSet;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.PlayerAdvancements;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.storage.loot.LootContext;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.BitSet;
import java.util.List;
import java.util.Optional;

/**
 * Server-shared inverted index for {@link ConsumeItemTrigger} keyed by consumed {@link Item}
 * (Battle D1 &amp; Battle D3).
 */
public final class ConsumeItemTriggerIndex extends McTriggerIndex<ConsumeItemTrigger.TriggerInstance> {

    public ConsumeItemTriggerIndex(String name) {
        super(name);
    }

    @Override
    protected PlayerBucketBase<CriterionTrigger.Listener<ConsumeItemTrigger.TriggerInstance>> createBucket(
            PlayerAdvancements player
    ) {
        return new PlayerBucket(resolveSharedState(player, SharedState::new));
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

    public boolean dispatch(ServerPlayer player, ItemStack stack) {
        MinecraftServer server = serverOf(player);
        if (!TurboConfig.isAdvancementIndexEnabled(server)) {
            return false;
        }
        PlayerAdvancements pa = player.getAdvancements();
        PlayerBucket bucket = getBucket(pa);
        if (bucket == null || bucket.isEmpty()) {
            return !hasUnindexedVanillaListeners(pa);
        }

        SharedState shared = bucket.shared;
        if (shared.byItem.hasPending()) {
            shared.tryResolvePendingTags();
        }
        Item item = stack != null ? stack.getItem() : null;
        DenseIdList itemBucket = shared.byItem.rawBucket(item);
        DenseIdList pending = shared.byItem.rawPending();
        DenseIdList wild = shared.wildcardIds;

        BitSet active = bucket.activeCriteria;
        Object[] metas = shared.registry.rawMetadata();
        int candidateCount = 0;
        LootContext playerCtx = null;
        TriggerEvalCache prevCache = null;
        List<CriterionTrigger.Listener<ConsumeItemTrigger.TriggerInstance>> matched = null;

        try {
            for (int pass = 0; pass < 3; pass++) {
                DenseIdList list = switch (pass) {
                    case 0 -> itemBucket;
                    case 1 -> pending;
                    case 2 -> wild;
                    default -> null;
                };
                if (list == null || list.isEmpty()) continue;
                int[] ids = list.rawArray();
                int n = Math.min(list.size(), ids.length);
                for (int i = 0; i < n; i++) {
                    int id = ids[i];
                    if (!active.get(id)) continue;
                    StaticCriterion sc = (id < metas.length) ? (StaticCriterion) metas[id] : null;
                    if (sc == null) continue;
                    candidateCount++;
                    ConsumeItemTrigger.TriggerInstance inst = sc.listener.trigger();
                    if (!inst.matches(stack)) {
                        continue;
                    }
                    if (sc.hasPlayerPredicate) {
                        if (playerCtx == null) {
                            playerCtx = EntityPredicate.createContext(player, player);
                            //? if >=1.21.5 {
                            prevCache = TriggerEvalCache.open(player.level(), playerCtx);
                            //? } else {
                            //prevCache = TriggerEvalCache.open(player.serverLevel(), playerCtx);
                            //? }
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
            if (playerCtx != null) {
                TriggerEvalCache.close(prevCache);
            }
        }

        TurboStats.recordTriggerDispatch(server, statsSlot(), triggerName(), bucket.totalCount, candidateCount);
        if (matched != null) {
            for (int i = 0, n = matched.size(); i < n; i++) {
                matched.get(i).run(pa);
            }
        }
        return true;
    }

    /**
     * Package-private lookup helper for unit tests verifying candidate bucketing directly.
     */
    List<CriterionTrigger.Listener<ConsumeItemTrigger.TriggerInstance>> candidateListenersFor(
            PlayerAdvancements pa,
            @Nullable ItemStack stack
    ) {
        PlayerBucket bucket = getBucket(pa);
        if (bucket == null || bucket.isEmpty()) return List.of();
        SharedState shared = bucket.shared;
        if (shared.byItem.hasPending()) {
            shared.tryResolvePendingTags();
        }
        Item item = stack != null ? stack.getItem() : null;
        BitSet active = bucket.activeCriteria;
        Object[] listeners = shared.registry.rawListeners();
        List<CriterionTrigger.Listener<ConsumeItemTrigger.TriggerInstance>> out = new ArrayList<>();
        collectActive(shared.byItem.rawBucket(item), active, listeners, out);
        collectActive(shared.byItem.rawPending(), active, listeners, out);
        collectActive(shared.wildcardIds, active, listeners, out);
        return out;
    }

    @SuppressWarnings("unchecked")
    private static void collectActive(
            @Nullable DenseIdList list,
            BitSet active,
            Object[] listeners,
            List<CriterionTrigger.Listener<ConsumeItemTrigger.TriggerInstance>> out
    ) {
        if (list == null || list.isEmpty()) return;
        int[] ids = list.rawArray();
        int n = Math.min(list.size(), ids.length);
        for (int i = 0; i < n; i++) {
            int id = ids[i];
            if (active.get(id) && id < listeners.length && listeners[id] != null) {
                out.add((CriterionTrigger.Listener<ConsumeItemTrigger.TriggerInstance>) listeners[id]);
            }
        }
    }

    private static final class StaticCriterion {
        final CriterionTrigger.Listener<ConsumeItemTrigger.TriggerInstance> listener;
        final boolean hasPlayerPredicate;
        final @Nullable HolderSet<Item> items;
        boolean inByItem;

        StaticCriterion(CriterionTrigger.Listener<ConsumeItemTrigger.TriggerInstance> listener) {
            this.listener = listener;
            this.hasPlayerPredicate = listener.trigger().player().isPresent();
            Optional<ItemPredicate> itemPred = listener.trigger().item();
            this.items = (itemPred.isPresent() && itemPred.get().items().isPresent())
                    ? itemPred.get().items().get()
                    : null;
            this.inByItem = this.items != null;
        }
    }

    private static final class SharedState implements ServerSharedState {
        final SharedCriterionRegistry<
                CriterionKey<ConsumeItemTrigger.TriggerInstance>,
                CriterionTrigger.Listener<ConsumeItemTrigger.TriggerInstance>,
                StaticCriterion> registry = new SharedCriterionRegistry<>();
        final SharedHolderSetIndex<Item> byItem = SharedHolderSetIndex.identityKeyed();
        final DenseIdList wildcardIds = new DenseIdList();

        @Override
        public int staticAnalysisCount() {
            return registry.staticAnalysisCount();
        }

        @Override
        public int sharedActiveEntryCount() {
            return registry.activeEntryCount();
        }

        @Override
        public synchronized void clear() {
            registry.clear();
            resetEmpty();
        }

        synchronized int lookupId(CriterionKey<ConsumeItemTrigger.TriggerInstance> key) {
            return registry.lookupId(key);
        }

        synchronized int acquire(
                CriterionKey<ConsumeItemTrigger.TriggerInstance> key,
                CriterionTrigger.Listener<ConsumeItemTrigger.TriggerInstance> listener
        ) {
            return registry.acquire(key, listener, StaticCriterion::new, this::indexStatic);
        }

        synchronized void release(int id) {
            registry.release(id, this::evictStatic, this::resetEmpty);
        }

        synchronized void tryResolvePendingTags() {
            if (!byItem.hasPending()) return;
            byItem.tryResolvePending(id -> {
                StaticCriterion sc = registry.metadata(id);
                if (sc != null) {
                    sc.inByItem = false;
                    wildcardIds.addUnchecked(id);
                }
            });
        }

        @Nullable
        StaticCriterion meta(int id) {
            return registry.metadata(id);
        }

        private void indexStatic(int id) {
            StaticCriterion sc = registry.metadata(id);
            if (sc == null) return;
            if (sc.items != null) {
                var res = byItem.add(id, holderSetValues(sc.items));
                if (res == HolderSetBucket.AddResult.FALLBACK_WILDCARD) {
                    sc.inByItem = false;
                    wildcardIds.addUnchecked(id);
                }
            } else {
                sc.inByItem = false;
                wildcardIds.addUnchecked(id);
            }
        }

        private void evictStatic(int id) {
            StaticCriterion sc = registry.metadata(id);
            if (sc == null) return;
            if (sc.inByItem) {
                byItem.remove(id);
            } else {
                wildcardIds.remove(id);
            }
        }

        private void resetEmpty() {
            byItem.clear();
            wildcardIds.clear();
        }
    }

    private static final class PlayerBucket
            extends PlayerBucketBase<CriterionTrigger.Listener<ConsumeItemTrigger.TriggerInstance>> {

        private final SharedState shared;
        final BitSet activeCriteria = new BitSet();
        int totalCount;

        PlayerBucket(SharedState shared) {
            this.shared = shared;
        }

        @Override
        public boolean add(CriterionTrigger.Listener<ConsumeItemTrigger.TriggerInstance> listener) {
            CriterionKey<ConsumeItemTrigger.TriggerInstance> key = new CriterionKey<>(listener);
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
        public boolean remove(CriterionTrigger.Listener<ConsumeItemTrigger.TriggerInstance> listener) {
            int id = shared.lookupId(new CriterionKey<>(listener));
            if (id < 0 || !activeCriteria.get(id)) {
                return false;
            }
            activeCriteria.clear(id);
            totalCount--;
            shared.release(id);
            return true;
        }

        @Override public int totalCount() { return totalCount; }

        @Override
        public int indexedCount() {
            int c = 0;
            for (int id = activeCriteria.nextSetBit(0); id >= 0; id = activeCriteria.nextSetBit(id + 1)) {
                if (shared.byItem.isBound(id)) c++;
            }
            return c;
        }

        @Override
        public int wildcardCount() {
            int c = 0;
            for (int id = activeCriteria.nextSetBit(0); id >= 0; id = activeCriteria.nextSetBit(id + 1)) {
                StaticCriterion sc = shared.meta(id);
                if (sc != null && !sc.inByItem) c++;
            }
            return c;
        }

        @Override
        public int pendingTagCount() {
            int c = 0;
            for (int id = activeCriteria.nextSetBit(0); id >= 0; id = activeCriteria.nextSetBit(id + 1)) {
                if (shared.byItem.isPending(id)) c++;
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
