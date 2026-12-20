package com.mcfjit.turbo.advancement;

import com.mcfjit.turbo.TurboConfig;
import com.mcfjit.turbo.TurboStats;
import com.mcfjit.turbo.common.AbstractTriggerIndex;
import com.mcfjit.turbo.common.HolderSetBucket;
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
import java.util.List;
import java.util.Optional;

/**
 * Inverted index for {@link ConsumeItemTrigger} keyed by consumed {@link Item},
 * backed by {@link McTriggerIndex} and {@link HolderSetBucket} (ADR-6 &amp; ADR-7).
 */
public final class ConsumeItemTriggerIndex extends McTriggerIndex<ConsumeItemTrigger.TriggerInstance> {

    public ConsumeItemTriggerIndex(String name) {
        super(name);
    }

    @Override
    protected PlayerBucketBase<CriterionTrigger.Listener<ConsumeItemTrigger.TriggerInstance>> createBucket(
            PlayerAdvancements player
    ) {
        return new PlayerBucket();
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

        bucket.tryResolvePendingTags();
        Item item = stack != null ? stack.getItem() : null;
        List<CriterionTrigger.Listener<ConsumeItemTrigger.TriggerInstance>> candidates = bucket.collectCandidates(item);
        TurboStats.recordTriggerDispatch(server, triggerName(), bucket.totalCount(), candidates.size());

        if (candidates.isEmpty()) {
            return true;
        }

        LootContext[] playerCtxHolder = new LootContext[1];
        TriggerEvalCache[] prevCacheHolder = new TriggerEvalCache[1];
        List<CriterionTrigger.Listener<ConsumeItemTrigger.TriggerInstance>> matched;

        try {
            matched = AbstractTriggerIndex.collectMatches(candidates, listener -> {
                ConsumeItemTrigger.TriggerInstance inst = listener.trigger();
                if (!inst.matches(stack)) {
                    return false;
                }
                Optional<ContextAwarePredicate> playerPred = inst.player();
                if (playerPred.isPresent()) {
                    if (playerCtxHolder[0] == null) {
                        playerCtxHolder[0] = EntityPredicate.createContext(player, player);
                        //? if >=1.21.5 {
                        prevCacheHolder[0] = TriggerEvalCache.open(player.level(), playerCtxHolder[0]);
                        //? } else {
                        //prevCacheHolder[0] = TriggerEvalCache.open(player.serverLevel(), playerCtxHolder[0]);
                        //? }
                    }
                    return playerPred.get().matches(playerCtxHolder[0]);
                }
                return true;
            });
        } finally {
            if (playerCtxHolder[0] != null) {
                TriggerEvalCache.close(prevCacheHolder[0]);
            }
        }

        AbstractTriggerIndex.runMatches(matched, l -> l.run(pa));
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
        if (bucket == null) return List.of();
        bucket.tryResolvePendingTags();
        Item item = stack != null ? stack.getItem() : null;
        return bucket.collectCandidates(item);
    }

    private static final class PlayerBucket
            extends PlayerBucketBase<CriterionTrigger.Listener<ConsumeItemTrigger.TriggerInstance>> {
        final HolderSetBucket<Item, CriterionTrigger.Listener<ConsumeItemTrigger.TriggerInstance>> byItem =
                HolderSetBucket.identityKeyed();

        @Override
        public boolean add(CriterionTrigger.Listener<ConsumeItemTrigger.TriggerInstance> listener) {
            if (byItem.contains(listener) || wildcardListeners.contains(listener)) {
                return false;
            }
            Optional<ItemPredicate> itemPred = listener.trigger().item();
            if (itemPred.isPresent() && itemPred.get().items().isPresent()) {
                HolderSet<Item> hs = itemPred.get().items().get();
                var res = byItem.add(listener, holderSetValues(hs));
                if (res == HolderSetBucket.AddResult.FALLBACK_WILDCARD) {
                    wildcardListeners.add(listener);
                }
                return res != HolderSetBucket.AddResult.ALREADY_PRESENT;
            }
            return wildcardListeners.add(listener);
        }

        void tryResolvePendingTags() {
            byItem.tryResolvePending(wildcardListeners::add);
        }

        @Override
        public boolean remove(CriterionTrigger.Listener<ConsumeItemTrigger.TriggerInstance> listener) {
            return byItem.remove(listener) || wildcardListeners.remove(listener);
        }

        List<CriterionTrigger.Listener<ConsumeItemTrigger.TriggerInstance>> collectCandidates(@Nullable Item item) {
            int cap = byItem.candidateCount(item) + wildcardListeners.size();
            if (cap == 0) return List.of();
            List<CriterionTrigger.Listener<ConsumeItemTrigger.TriggerInstance>> out = new ArrayList<>(cap);
            byItem.collectInto(item, out);
            if (!wildcardListeners.isEmpty()) out.addAll(wildcardListeners);
            return out;
        }

        @Override public int totalCount() { return byItem.totalCount() + wildcardListeners.size(); }
        @Override public int indexedCount() { return byItem.indexedCount(); }
        @Override public int pendingTagCount() { return byItem.pendingCount(); }

        @Override
        public void clear() {
            byItem.clear();
            super.clear();
        }
    }
}
