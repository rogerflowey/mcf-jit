package com.mcfjit.turbo.advancement;

import com.mcfjit.turbo.TurboConfig;
import com.mcfjit.turbo.TurboStats;
import com.mcfjit.turbo.common.DenseIdList;
import com.mcfjit.turbo.common.HolderSetBucket;
import com.mcfjit.turbo.common.SharedHolderSetIndex;
import net.minecraft.advancements.CriterionTrigger;
import net.minecraft.advancements.criterion.ContextAwarePredicate;
import net.minecraft.advancements.criterion.ItemUsedOnLocationTrigger;
import net.minecraft.core.BlockPos;
import net.minecraft.core.HolderSet;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.PlayerAdvancements;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.storage.loot.LootContext;
import net.minecraft.world.level.storage.loot.LootParams;
import net.minecraft.world.level.storage.loot.parameters.LootContextParamSets;
import net.minecraft.world.level.storage.loot.parameters.LootContextParams;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.BitSet;
import java.util.List;
import java.util.Optional;

/**
 * Server-shared inverted index for {@link ItemUsedOnLocationTrigger} ({@code ITEM_USED_ON_BLOCK},
 * {@code PLACED_BLOCK}, {@code ALLAY_DROP_ITEM_ON_BLOCK}) (Battle D1 &amp; Battle D3).
 */
public final class ItemUsedOnLocationTriggerIndex extends SharedBitSetTriggerIndex<
        ItemUsedOnLocationTrigger.TriggerInstance,
        ItemUsedOnLocationTriggerIndex.StaticCriterion,
        ItemUsedOnLocationTriggerIndex.SharedState> {

    private static final byte KIND_BLOCK = 1;
    private static final byte KIND_TOOL = 2;
    private static final byte KIND_WILDCARD = 3;

    private static final InstanceMatcher<ItemUsedOnLocationTrigger.TriggerInstance, LootContext, Void> MATCHER =
            (inst, locCtx, ignored) -> inst.matches(locCtx);

    public ItemUsedOnLocationTriggerIndex(String name) {
        super(name);
    }

    @Override
    protected SharedState createSharedState() {
        return new SharedState();
    }

    public boolean dispatch(ServerPlayer player, BlockPos pos, ItemStack stack) {
        MinecraftServer server = serverOf(player);
        if (!TurboConfig.isAdvancementIndexEnabled(server)) {
            return false;
        }
        PlayerAdvancements pa = player.getAdvancements();
        BitSetPlayerBucket<ItemUsedOnLocationTrigger.TriggerInstance, StaticCriterion, SharedState> bucket = getBucket(pa);
        if (bucket == null || bucket.isEmpty()) {
            return !hasUnindexedVanillaListeners(pa);
        }

        SharedState shared = bucket.shared;
        if (shared.hasPending()) {
            shared.tryResolvePendingTags();
        }
        //? if >=1.21.5 {
        ServerLevel level = player.level();
        //? } else {
        //ServerLevel level = player.serverLevel();
        //? }
        BlockState state = level.getBlockState(pos);
        Block block = state.getBlock();
        Item toolItem = stack != null ? stack.getItem() : null;

        DenseIdList blockBucket = shared.byBlock.rawBucket(block);
        DenseIdList blockPending = shared.byBlock.rawPending();
        DenseIdList toolBucket = shared.byToolItem.rawBucket(toolItem);
        DenseIdList toolPending = shared.byToolItem.rawPending();
        DenseIdList wild = shared.wildcardIds;

        BitSet active = bucket.activeCriteria;
        if (!hasAnyActive(blockBucket, active)
                && !hasAnyActive(blockPending, active)
                && !hasAnyActive(toolBucket, active)
                && !hasAnyActive(toolPending, active)
                && !hasAnyActive(wild, active)) {
            TurboStats.recordTriggerDispatch(server, statsSlot(), triggerName(), bucket.totalCount, 0);
            return true;
        }

        LootParams params = new LootParams.Builder(level)
                .withParameter(LootContextParams.ORIGIN, pos.getCenter())
                .withParameter(LootContextParams.THIS_ENTITY, player)
                .withParameter(LootContextParams.BLOCK_STATE, state)
                .withParameter(LootContextParams.TOOL, stack)
                .create(LootContextParamSets.ADVANCEMENT_LOCATION);
        LootContext locContext = new LootContext.Builder(params).create(Optional.empty());

        TriggerEvalCache prevCache = TriggerEvalCache.open(level, locContext);
        try {
            dispatchLists(
                    server, player, pa, bucket,
                    blockBucket, blockPending, toolBucket, toolPending, wild,
                    locContext, null,
                    MATCHER,
                    false);
        } finally {
            TriggerEvalCache.close(prevCache);
        }
        return true;
    }

    /**
     * Package-private lookup helper for unit tests verifying candidate bucketing directly.
     */
    List<CriterionTrigger.Listener<ItemUsedOnLocationTrigger.TriggerInstance>> candidateListenersFor(
            PlayerAdvancements pa,
            Block block,
            @Nullable ItemStack stack
    ) {
        BitSetPlayerBucket<ItemUsedOnLocationTrigger.TriggerInstance, StaticCriterion, SharedState> bucket = getBucket(pa);
        if (bucket == null || bucket.isEmpty()) return List.of();
        SharedState shared = bucket.shared;
        if (shared.hasPending()) {
            shared.tryResolvePendingTags();
        }
        Item toolItem = stack != null ? stack.getItem() : null;
        BitSet active = bucket.activeCriteria;
        Object[] listeners = shared.registry.rawListeners();
        List<CriterionTrigger.Listener<ItemUsedOnLocationTrigger.TriggerInstance>> out = new ArrayList<>();
        collectActive(shared.byBlock.rawBucket(block), active, listeners, out);
        collectActive(shared.byBlock.rawPending(), active, listeners, out);
        collectActive(shared.byToolItem.rawBucket(toolItem), active, listeners, out);
        collectActive(shared.byToolItem.rawPending(), active, listeners, out);
        collectActive(shared.wildcardIds, active, listeners, out);
        return out;
    }

    static final class StaticCriterion extends StaticCriterionBase<ItemUsedOnLocationTrigger.TriggerInstance> {
        final @Nullable HolderSet<Block> blocks;
        final @Nullable HolderSet<Item> toolItems;
        byte kind;

        StaticCriterion(CriterionTrigger.Listener<ItemUsedOnLocationTrigger.TriggerInstance> listener) {
            super(listener);
            ContextAwarePredicate loc = listener.trigger().location().orElse(null);
            HolderSet<Block> b = PredicateConstraintExtractor.extractRequiredBlocks(loc);
            if (b != null) {
                this.blocks = b;
                this.toolItems = null;
                this.kind = KIND_BLOCK;
            } else {
                HolderSet<Item> t = PredicateConstraintExtractor.extractRequiredToolItems(loc);
                this.blocks = null;
                this.toolItems = t;
                this.kind = (t != null) ? KIND_TOOL : KIND_WILDCARD;
            }
        }
    }

    static final class SharedState extends SharedStateBase<ItemUsedOnLocationTrigger.TriggerInstance, StaticCriterion> {
        final SharedHolderSetIndex<Block> byBlock = SharedHolderSetIndex.identityKeyed();
        final SharedHolderSetIndex<Item> byToolItem = SharedHolderSetIndex.identityKeyed();

        boolean hasPending() {
            return byBlock.hasPending() || byToolItem.hasPending();
        }

        synchronized void tryResolvePendingTags() {
            resolvePendingIndex(byBlock, sc -> sc.kind = KIND_WILDCARD);
            resolvePendingIndex(byToolItem, sc -> sc.kind = KIND_WILDCARD);
        }

        @Override
        protected StaticCriterion analyzeStatic(CriterionTrigger.Listener<ItemUsedOnLocationTrigger.TriggerInstance> listener) {
            return new StaticCriterion(listener);
        }

        @Override
        protected void indexStatic(int id, StaticCriterion sc) {
            if (sc.kind == KIND_BLOCK && sc.blocks != null) {
                if (byBlock.add(id, holderSetValues(sc.blocks)) == HolderSetBucket.AddResult.FALLBACK_WILDCARD) {
                    sc.kind = KIND_WILDCARD;
                    wildcardIds.addUnchecked(id);
                }
            } else if (sc.kind == KIND_TOOL && sc.toolItems != null) {
                if (byToolItem.add(id, holderSetValues(sc.toolItems)) == HolderSetBucket.AddResult.FALLBACK_WILDCARD) {
                    sc.kind = KIND_WILDCARD;
                    wildcardIds.addUnchecked(id);
                }
            } else {
                sc.kind = KIND_WILDCARD;
                wildcardIds.addUnchecked(id);
            }
        }

        @Override
        protected void evictStatic(int id, StaticCriterion sc) {
            switch (sc.kind) {
                case KIND_BLOCK -> byBlock.remove(id);
                case KIND_TOOL -> byToolItem.remove(id);
                case KIND_WILDCARD -> wildcardIds.remove(id);
            }
        }

        @Override
        protected void clearSubIndices() {
            byBlock.clear();
            byToolItem.clear();
        }

        @Override protected boolean isIndexed(int id) { return byBlock.isBound(id) || byToolItem.isBound(id); }
        @Override protected boolean isWildcard(StaticCriterion sc) { return sc.kind == KIND_WILDCARD; }
        @Override protected boolean isPending(int id) { return byBlock.isPending(id) || byToolItem.isPending(id); }
    }
}
