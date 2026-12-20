package com.mcfjit.turbo.advancement;

import com.mcfjit.turbo.TurboConfig;
import com.mcfjit.turbo.TurboStats;
import com.mcfjit.turbo.common.AbstractTriggerIndex;
import com.mcfjit.turbo.common.HolderSetBucket;
import net.minecraft.advancements.CriterionTrigger;
import net.minecraft.advancements.criterion.ContextAwarePredicate;
import net.minecraft.advancements.criterion.EntityPredicate;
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
import java.util.List;
import java.util.Optional;

/**
 * Inverted index for {@link ItemUsedOnLocationTrigger} ({@code ITEM_USED_ON_BLOCK},
 * {@code PLACED_BLOCK}, {@code ALLAY_DROP_ITEM_ON_BLOCK}), backed by {@link McTriggerIndex}
 * and {@link HolderSetBucket} (ADR-6 &amp; ADR-7).
 */
public final class ItemUsedOnLocationTriggerIndex
        extends McTriggerIndex<ItemUsedOnLocationTrigger.TriggerInstance> {

    public ItemUsedOnLocationTriggerIndex(String name) {
        super(name);
    }

    @Override
    protected PlayerBucketBase<CriterionTrigger.Listener<ItemUsedOnLocationTrigger.TriggerInstance>> createBucket(
            PlayerAdvancements player
    ) {
        return new PlayerBucket();
    }

    public boolean dispatch(ServerPlayer player, BlockPos pos, ItemStack stack) {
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
        //? if >=1.21.5 {
        ServerLevel level = player.level();
        //? } else {
        //ServerLevel level = player.serverLevel();
        //? }
        BlockState state = level.getBlockState(pos);
        Block block = state.getBlock();
        Item toolItem = stack != null ? stack.getItem() : null;

        List<CriterionTrigger.Listener<ItemUsedOnLocationTrigger.TriggerInstance>> candidates =
                bucket.collectCandidates(block, toolItem);
        TurboStats.recordTriggerDispatch(server, triggerName(), bucket.totalCount(), candidates.size());

        if (candidates.isEmpty()) {
            return true;
        }

        LootParams params = new LootParams.Builder(level)
                .withParameter(LootContextParams.ORIGIN, pos.getCenter())
                .withParameter(LootContextParams.THIS_ENTITY, player)
                .withParameter(LootContextParams.BLOCK_STATE, state)
                .withParameter(LootContextParams.TOOL, stack)
                .create(LootContextParamSets.ADVANCEMENT_LOCATION);
        LootContext locContext = new LootContext.Builder(params).create(Optional.empty());

        LootContext[] playerCtxHolder = new LootContext[1];
        TriggerEvalCache prevCache = TriggerEvalCache.open(level, locContext);
        List<CriterionTrigger.Listener<ItemUsedOnLocationTrigger.TriggerInstance>> matched;

        try {
            matched = AbstractTriggerIndex.collectMatches(candidates, listener -> {
                ItemUsedOnLocationTrigger.TriggerInstance inst = listener.trigger();
                if (!inst.matches(locContext)) {
                    return false;
                }
                Optional<ContextAwarePredicate> playerPred = inst.player();
                if (playerPred.isPresent()) {
                    if (playerCtxHolder[0] == null) {
                        playerCtxHolder[0] = EntityPredicate.createContext(player, player);
                    }
                    return playerPred.get().matches(playerCtxHolder[0]);
                }
                return true;
            });
        } finally {
            TriggerEvalCache.close(prevCache);
        }

        AbstractTriggerIndex.runMatches(matched, l -> l.run(pa));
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
        PlayerBucket bucket = getBucket(pa);
        if (bucket == null) return List.of();
        bucket.tryResolvePendingTags();
        Item toolItem = stack != null ? stack.getItem() : null;
        return bucket.collectCandidates(block, toolItem);
    }

    private static final class PlayerBucket
            extends PlayerBucketBase<CriterionTrigger.Listener<ItemUsedOnLocationTrigger.TriggerInstance>> {

        final HolderSetBucket<Block, CriterionTrigger.Listener<ItemUsedOnLocationTrigger.TriggerInstance>> byBlock =
                HolderSetBucket.identityKeyed();
        final HolderSetBucket<Item, CriterionTrigger.Listener<ItemUsedOnLocationTrigger.TriggerInstance>> byToolItem =
                HolderSetBucket.identityKeyed();

        @Override
        public boolean add(CriterionTrigger.Listener<ItemUsedOnLocationTrigger.TriggerInstance> listener) {
            if (byBlock.contains(listener) || byToolItem.contains(listener) || wildcardListeners.contains(listener)) {
                return false;
            }
            ContextAwarePredicate loc = listener.trigger().location().orElse(null);
            HolderSet<Block> blocks = PredicateConstraintExtractor.extractRequiredBlocks(loc);
            if (blocks != null) {
                var res = byBlock.add(listener, holderSetValues(blocks));
                if (res == HolderSetBucket.AddResult.FALLBACK_WILDCARD) {
                    wildcardListeners.add(listener);
                }
                return res != HolderSetBucket.AddResult.ALREADY_PRESENT;
            }
            HolderSet<Item> toolItems = PredicateConstraintExtractor.extractRequiredToolItems(loc);
            if (toolItems != null) {
                var res = byToolItem.add(listener, holderSetValues(toolItems));
                if (res == HolderSetBucket.AddResult.FALLBACK_WILDCARD) {
                    wildcardListeners.add(listener);
                }
                return res != HolderSetBucket.AddResult.ALREADY_PRESENT;
            }
            return wildcardListeners.add(listener);
        }

        void tryResolvePendingTags() {
            byBlock.tryResolvePending(wildcardListeners::add);
            byToolItem.tryResolvePending(wildcardListeners::add);
        }

        @Override
        public boolean remove(CriterionTrigger.Listener<ItemUsedOnLocationTrigger.TriggerInstance> listener) {
            return byBlock.remove(listener) || byToolItem.remove(listener) || wildcardListeners.remove(listener);
        }

        List<CriterionTrigger.Listener<ItemUsedOnLocationTrigger.TriggerInstance>> collectCandidates(
                Block block,
                @Nullable Item toolItem
        ) {
            int cap = byBlock.candidateCount(block)
                    + byToolItem.candidateCount(toolItem)
                    + wildcardListeners.size();
            if (cap == 0) return List.of();
            List<CriterionTrigger.Listener<ItemUsedOnLocationTrigger.TriggerInstance>> out = new ArrayList<>(cap);
            byBlock.collectInto(block, out);
            byToolItem.collectInto(toolItem, out);
            if (!wildcardListeners.isEmpty()) out.addAll(wildcardListeners);
            return out;
        }

        @Override public int totalCount() { return byBlock.totalCount() + byToolItem.totalCount() + wildcardListeners.size(); }
        @Override public int indexedCount() { return byBlock.indexedCount() + byToolItem.indexedCount(); }
        @Override public int pendingTagCount() { return byBlock.pendingCount() + byToolItem.pendingCount(); }

        @Override
        public void clear() {
            byBlock.clear();
            byToolItem.clear();
            super.clear();
        }
    }
}
