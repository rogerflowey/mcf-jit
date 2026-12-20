package com.mcfjit.turbo.advancement;

import com.mcfjit.turbo.TurboConfig;
import com.mcfjit.turbo.TurboStats;
import com.mcfjit.turbo.common.AbstractTriggerIndex;
import com.mcfjit.turbo.common.HolderSetBucket;
import net.minecraft.advancements.predicates.entity.EntityPredicate;
import net.minecraft.advancements.triggers.ItemUsedOnLocationTrigger;
import net.minecraft.core.BlockPos;
import net.minecraft.core.HolderSet;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.PlayerAdvancements;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemInstance;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.storage.loot.LootContext;
import net.minecraft.world.level.storage.loot.LootParams;
import net.minecraft.world.level.storage.loot.parameters.LootContextParamSets;
import net.minecraft.world.level.storage.loot.parameters.LootContextParams;
//? if >=26.3 {
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.phys.Vec3;
//? }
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
    protected PlayerBucketBase<TriggerEntry<ItemUsedOnLocationTrigger.TriggerInstance>> createBucket(
            PlayerAdvancements player
    ) {
        return new PlayerBucket();
    }

    public boolean dispatch(ServerPlayer player, BlockPos pos, ItemInstance stack) {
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
        ServerLevel level = player.level();
        BlockState state = level.getBlockState(pos);
        Block block = state.getBlock();
        Item toolItem = stack != null ? stack.typeHolder().value() : null;

        List<TriggerEntry<ItemUsedOnLocationTrigger.TriggerInstance>> candidates =
                bucket.collectCandidates(block, toolItem);
        TurboStats.recordTriggerDispatch(server, triggerName(), bucket.totalCount(), candidates.size());

        if (candidates.isEmpty()) {
            return true;
        }

        //? if >=26.3 {
        BlockEntity blockEntity = level.getBlockEntity(pos);
        LootParams params = new LootParams.Builder(level)
                .withParameter(LootContextParams.ORIGIN, Vec3.atCenterOf(pos))
                .withParameter(LootContextParams.THIS_ENTITY, player)
                .withParameter(LootContextParams.BLOCK_STATE, state)
                .withOptionalParameter(LootContextParams.BLOCK_ENTITY, blockEntity)
                .withParameter(LootContextParams.TOOL, stack)
                .create(LootContextParamSets.ADVANCEMENT_LOCATION);
        //? } else {
        //LootParams params = new LootParams.Builder(level)
        //        .withParameter(LootContextParams.ORIGIN, pos.getCenter())
        //        .withParameter(LootContextParams.THIS_ENTITY, player)
        //        .withParameter(LootContextParams.BLOCK_STATE, state)
        //        .withParameter(LootContextParams.TOOL, stack)
        //        .create(LootContextParamSets.ADVANCEMENT_LOCATION);
        //? }
        LootContext locContext = new LootContext.Builder(params).create(Optional.empty());

        LootContext[] playerCtxHolder = new LootContext[1];
        TriggerEvalCache prevCache = TriggerEvalCache.open(level, locContext);
        List<TriggerEntry<ItemUsedOnLocationTrigger.TriggerInstance>> matched;

        try {
            matched = AbstractTriggerIndex.collectMatches(candidates, listener -> {
                ItemUsedOnLocationTrigger.TriggerInstance inst = listener.trigger();
                if (!inst.matches(locContext)) {
                    return false;
                }
                if (TriggerCompat.hasPlayerPredicate(inst)) {
                    if (playerCtxHolder[0] == null) {
                        playerCtxHolder[0] = EntityPredicate.createContext(player, player);
                    }
                    return TriggerCompat.matchesPlayerPredicate(inst, playerCtxHolder[0]);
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
    List<TriggerEntry<ItemUsedOnLocationTrigger.TriggerInstance>> candidateListenersFor(
            PlayerAdvancements pa,
            Block block,
            @Nullable ItemInstance stack
    ) {
        PlayerBucket bucket = getBucket(pa);
        if (bucket == null) return List.of();
        bucket.tryResolvePendingTags();
        Item toolItem = stack != null ? stack.typeHolder().value() : null;
        return bucket.collectCandidates(block, toolItem);
    }

    private static final class PlayerBucket
            extends PlayerBucketBase<TriggerEntry<ItemUsedOnLocationTrigger.TriggerInstance>> {

        final HolderSetBucket<Block, TriggerEntry<ItemUsedOnLocationTrigger.TriggerInstance>> byBlock =
                HolderSetBucket.identityKeyed();
        final HolderSetBucket<Item, TriggerEntry<ItemUsedOnLocationTrigger.TriggerInstance>> byToolItem =
                HolderSetBucket.identityKeyed();

        @Override
        public boolean add(TriggerEntry<ItemUsedOnLocationTrigger.TriggerInstance> listener) {
            if (byBlock.contains(listener) || byToolItem.contains(listener) || wildcardListeners.contains(listener)) {
                return false;
            }
            var loc = listener.trigger().location().orElse(null);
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
        public boolean remove(TriggerEntry<ItemUsedOnLocationTrigger.TriggerInstance> listener) {
            return byBlock.remove(listener) || byToolItem.remove(listener) || wildcardListeners.remove(listener);
        }

        List<TriggerEntry<ItemUsedOnLocationTrigger.TriggerInstance>> collectCandidates(
                Block block,
                @Nullable Item toolItem
        ) {
            int cap = byBlock.candidateCount(block)
                    + byToolItem.candidateCount(toolItem)
                    + wildcardListeners.size();
            if (cap == 0) return List.of();
            List<TriggerEntry<ItemUsedOnLocationTrigger.TriggerInstance>> out = new ArrayList<>(cap);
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
