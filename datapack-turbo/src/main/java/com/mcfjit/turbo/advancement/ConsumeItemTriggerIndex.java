package com.mcfjit.turbo.advancement;

import com.mcfjit.turbo.TurboConfig;
import com.mcfjit.turbo.TurboStats;
import net.minecraft.advancements.CriterionTrigger;
import net.minecraft.advancements.criterion.ConsumeItemTrigger;
import net.minecraft.advancements.criterion.ContextAwarePredicate;
import net.minecraft.advancements.criterion.EntityPredicate;
import net.minecraft.advancements.criterion.ItemPredicate;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderSet;
import net.minecraft.server.PlayerAdvancements;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.storage.loot.LootContext;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Inverted index for {@link ConsumeItemTrigger} keyed by consumed {@link Item}.
 */
public final class ConsumeItemTriggerIndex implements TriggerIndex<ConsumeItemTrigger.TriggerInstance> {

    private final String name;
    private final Map<PlayerAdvancements, PlayerBucket> perPlayer = new IdentityHashMap<>();

    public ConsumeItemTriggerIndex(String name) {
        this.name = name;
    }

    @Override
    public String triggerName() {
        return name;
    }

    @Override
    public void addListener(
            PlayerAdvancements pa,
            CriterionTrigger.Listener<ConsumeItemTrigger.TriggerInstance> listener
    ) {
        perPlayer.computeIfAbsent(pa, k -> new PlayerBucket()).add(listener);
    }

    @Override
    public void removeListener(
            PlayerAdvancements pa,
            CriterionTrigger.Listener<ConsumeItemTrigger.TriggerInstance> listener
    ) {
        PlayerBucket bucket = perPlayer.get(pa);
        if (bucket != null) {
            bucket.remove(listener);
            if (bucket.totalCount == 0) {
                perPlayer.remove(pa);
            }
        }
    }

    @Override
    public void removeAllListeners(PlayerAdvancements pa) {
        perPlayer.remove(pa);
    }

    public boolean dispatch(ServerPlayer player, ItemStack stack) {
        if (!TurboConfig.advancementIndexEnabled) {
            return false;
        }
        PlayerAdvancements pa = player.getAdvancements();
        PlayerBucket bucket = perPlayer.get(pa);
        if (bucket == null || bucket.totalCount == 0) {
            return true;
        }

        bucket.tryResolvePendingTags();
        Item item = stack != null ? stack.getItem() : null;
        List<CriterionTrigger.Listener<ConsumeItemTrigger.TriggerInstance>> candidates =
                bucket.collectCandidates(item);
        TurboStats.recordTriggerDispatch(name, bucket.totalCount, candidates.size());

        if (candidates.isEmpty()) {
            return true;
        }

        LootContext playerContext = null;
        TriggerEvalCache prevCache = null;
        List<CriterionTrigger.Listener<ConsumeItemTrigger.TriggerInstance>> matched = null;

        try {
            for (int i = 0, n = candidates.size(); i < n; i++) {
                var listener = candidates.get(i);
                ConsumeItemTrigger.TriggerInstance inst = listener.trigger();
                if (!inst.matches(stack)) {
                    continue;
                }
                Optional<ContextAwarePredicate> playerPred = inst.player();
                if (playerPred.isPresent()) {
                    if (playerContext == null) {
                        playerContext = EntityPredicate.createContext(player, player);
                        //? if >=1.21.5 {
                        prevCache = TriggerEvalCache.open(player.level(), playerContext);
                        //? } else {
                        //prevCache = TriggerEvalCache.open(player.serverLevel(), playerContext);
                        //? }
                    }
                    if (!playerPred.get().matches(playerContext)) {
                        continue;
                    }
                }
                if (matched == null) {
                    matched = new ArrayList<>(2);
                }
                matched.add(listener);
            }
        } finally {
            if (playerContext != null) {
                TriggerEvalCache.close(prevCache);
            }
        }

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
        PlayerBucket bucket = perPlayer.get(pa);
        if (bucket == null) return List.of();
        bucket.tryResolvePendingTags();
        Item item = stack != null ? stack.getItem() : null;
        return bucket.collectCandidates(item);
    }

    @Override
    public IndexCoverageSnapshot coverageSnapshot() {
        int total = 0;
        int indexed = 0;
        int wildcard = 0;
        int pending = 0;
        for (PlayerBucket b : perPlayer.values()) {
            total += b.totalCount;
            indexed += b.indexedCount;
            wildcard += b.wildcardListeners.size();
            pending += b.pendingItemTags.size();
        }
        return new IndexCoverageSnapshot(name, perPlayer.size(), total, indexed, 0, 0, wildcard, pending);
    }

    private enum Kind { BY_ITEM, PENDING_TAG, WILDCARD }

    private static final class EntryRec {
        Kind kind;
        @Nullable HolderSet<Item> itemSet;
        @Nullable List<Item> boundItems;
    }

    private static final class PlayerBucket {
        final Map<Item, LinkedHashSet<CriterionTrigger.Listener<ConsumeItemTrigger.TriggerInstance>>> byItem =
                new IdentityHashMap<>();
        final LinkedHashSet<CriterionTrigger.Listener<ConsumeItemTrigger.TriggerInstance>> pendingItemTags =
                new LinkedHashSet<>();
        final LinkedHashSet<CriterionTrigger.Listener<ConsumeItemTrigger.TriggerInstance>> wildcardListeners =
                new LinkedHashSet<>();
        final Map<CriterionTrigger.Listener<ConsumeItemTrigger.TriggerInstance>, EntryRec> records =
                new HashMap<>();

        int totalCount;
        int indexedCount;

        void add(CriterionTrigger.Listener<ConsumeItemTrigger.TriggerInstance> listener) {
            if (records.containsKey(listener)) return;
            EntryRec rec = new EntryRec();
            totalCount++;

            Optional<ItemPredicate> itemPred = listener.trigger().item();
            if (itemPred.isPresent() && itemPred.get().items().isPresent()) {
                HolderSet<Item> hs = itemPred.get().items().get();
                rec.itemSet = hs;
                if (PredicateConstraintExtractor.isHolderSetBound(hs)) {
                    bindItems(listener, rec, hs);
                } else {
                    rec.kind = Kind.PENDING_TAG;
                    pendingItemTags.add(listener);
                }
            } else {
                rec.kind = Kind.WILDCARD;
                wildcardListeners.add(listener);
            }
            records.put(listener, rec);
        }

        private void bindItems(
                CriterionTrigger.Listener<ConsumeItemTrigger.TriggerInstance> listener,
                EntryRec rec,
                HolderSet<Item> hs
        ) {
            rec.kind = Kind.BY_ITEM;
            List<Item> list = new ArrayList<>(4);
            Set<Item> dedup = Collections.newSetFromMap(new IdentityHashMap<>());
            for (Holder<Item> h : hs) {
                Item it = h.value();
                if (dedup.add(it)) {
                    list.add(it);
                    byItem.computeIfAbsent(it, k -> new LinkedHashSet<>()).add(listener);
                }
            }
            rec.boundItems = list;
            indexedCount++;
        }

        void tryResolvePendingTags() {
            if (pendingItemTags.isEmpty()) return;
            Iterator<CriterionTrigger.Listener<ConsumeItemTrigger.TriggerInstance>> it = pendingItemTags.iterator();
            while (it.hasNext()) {
                var l = it.next();
                EntryRec rec = records.get(l);
                if (rec == null || rec.itemSet == null) {
                    it.remove();
                } else if (PredicateConstraintExtractor.isHolderSetBound(rec.itemSet)) {
                    it.remove();
                    bindItems(l, rec, rec.itemSet);
                }
            }
        }

        void remove(CriterionTrigger.Listener<ConsumeItemTrigger.TriggerInstance> listener) {
            EntryRec rec = records.remove(listener);
            if (rec == null) return;
            totalCount--;
            switch (rec.kind) {
                case BY_ITEM -> {
                    indexedCount--;
                    if (rec.boundItems != null) {
                        for (Item it : rec.boundItems) {
                            var set = byItem.get(it);
                            if (set != null) {
                                set.remove(listener);
                                if (set.isEmpty()) byItem.remove(it);
                            }
                        }
                    }
                }
                case PENDING_TAG -> pendingItemTags.remove(listener);
                case WILDCARD -> wildcardListeners.remove(listener);
            }
        }

        List<CriterionTrigger.Listener<ConsumeItemTrigger.TriggerInstance>> collectCandidates(@Nullable Item item) {
            var itemSet = (item != null) ? byItem.get(item) : null;
            int cap = (itemSet != null ? itemSet.size() : 0) + pendingItemTags.size() + wildcardListeners.size();
            if (cap == 0) return List.of();
            List<CriterionTrigger.Listener<ConsumeItemTrigger.TriggerInstance>> out = new ArrayList<>(cap);
            if (itemSet != null) out.addAll(itemSet);
            if (!pendingItemTags.isEmpty()) out.addAll(pendingItemTags);
            if (!wildcardListeners.isEmpty()) out.addAll(wildcardListeners);
            return out;
        }
    }
}
