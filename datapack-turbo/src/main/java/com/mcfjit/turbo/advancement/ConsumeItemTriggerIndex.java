package com.mcfjit.turbo.advancement;

import com.mcfjit.turbo.TurboConfig;
import com.mcfjit.turbo.common.HolderSetBucket;
import com.mcfjit.turbo.common.SharedHolderSetIndex;
import net.minecraft.advancements.CriterionTrigger;
import net.minecraft.advancements.criterion.ConsumeItemTrigger;
import net.minecraft.advancements.criterion.ItemPredicate;
import net.minecraft.core.HolderSet;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.PlayerAdvancements;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.BitSet;
import java.util.List;
import java.util.Optional;

/**
 * Server-shared inverted index for {@link ConsumeItemTrigger} keyed by consumed {@link Item}
 * (Battle D1 &amp; Battle D3).
 */
public final class ConsumeItemTriggerIndex extends SharedBitSetTriggerIndex<
        ConsumeItemTrigger.TriggerInstance,
        ConsumeItemTriggerIndex.StaticCriterion,
        ConsumeItemTriggerIndex.SharedState> {

    private static final InstanceMatcher<ConsumeItemTrigger.TriggerInstance, ItemStack, Void> MATCHER =
            (inst, stack, ignored) -> inst.matches(stack);

    public ConsumeItemTriggerIndex(String name) {
        super(name);
    }

    @Override
    protected SharedState createSharedState() {
        return new SharedState();
    }

    public boolean dispatch(ServerPlayer player, ItemStack stack) {
        MinecraftServer server = serverOf(player);
        if (!TurboConfig.isAdvancementIndexEnabled(server)) {
            return false;
        }
        PlayerAdvancements pa = player.getAdvancements();
        BitSetPlayerBucket<ConsumeItemTrigger.TriggerInstance, StaticCriterion, SharedState> bucket = getBucket(pa);
        if (bucket == null || bucket.isEmpty()) {
            return !hasUnindexedVanillaListeners(pa);
        }

        SharedState shared = bucket.shared;
        if (shared.byItem.hasPending()) {
            shared.tryResolvePendingTags();
        }
        Item item = stack != null ? stack.getItem() : null;
        dispatchLists(
                server, player, pa, bucket,
                shared.byItem.rawBucket(item),
                shared.byItem.rawPending(),
                shared.wildcardIds,
                null, null,
                stack, null,
                MATCHER,
                true);
        return true;
    }

    /**
     * Package-private lookup helper for unit tests verifying candidate bucketing directly.
     */
    List<CriterionTrigger.Listener<ConsumeItemTrigger.TriggerInstance>> candidateListenersFor(
            PlayerAdvancements pa,
            @Nullable ItemStack stack
    ) {
        BitSetPlayerBucket<ConsumeItemTrigger.TriggerInstance, StaticCriterion, SharedState> bucket = getBucket(pa);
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

    static final class StaticCriterion extends StaticCriterionBase<ConsumeItemTrigger.TriggerInstance> {
        final @Nullable HolderSet<Item> items;
        boolean inByItem;

        StaticCriterion(CriterionTrigger.Listener<ConsumeItemTrigger.TriggerInstance> listener) {
            super(listener);
            Optional<ItemPredicate> itemPred = listener.trigger().item();
            this.items = itemPred.isPresent()
                    ? PredicateConstraintExtractor.extractItemHolderSet(itemPred.get())
                    : null;
            this.inByItem = this.items != null;
        }
    }

    static final class SharedState extends SharedStateBase<ConsumeItemTrigger.TriggerInstance, StaticCriterion> {
        final SharedHolderSetIndex<Item> byItem = SharedHolderSetIndex.identityKeyed();

        synchronized void tryResolvePendingTags() {
            resolvePendingIndex(byItem, sc -> sc.inByItem = false);
        }

        @Override
        protected StaticCriterion analyzeStatic(CriterionTrigger.Listener<ConsumeItemTrigger.TriggerInstance> listener) {
            return new StaticCriterion(listener);
        }

        @Override
        protected void indexStatic(int id, StaticCriterion sc) {
            if (sc.items != null) {
                if (byItem.add(id, holderSetValues(sc.items)) == HolderSetBucket.AddResult.FALLBACK_WILDCARD) {
                    sc.inByItem = false;
                    wildcardIds.addUnchecked(id);
                }
            } else {
                sc.inByItem = false;
                wildcardIds.addUnchecked(id);
            }
        }

        @Override
        protected void evictStatic(int id, StaticCriterion sc) {
            if (sc.inByItem) {
                byItem.remove(id);
            } else {
                wildcardIds.remove(id);
            }
        }

        @Override protected void clearSubIndices() { byItem.clear(); }
        @Override protected boolean isIndexed(int id) { return byItem.isBound(id); }
        @Override protected boolean isWildcard(StaticCriterion sc) { return !sc.inByItem; }
        @Override protected boolean isPending(int id) { return byItem.isPending(id); }
    }
}
