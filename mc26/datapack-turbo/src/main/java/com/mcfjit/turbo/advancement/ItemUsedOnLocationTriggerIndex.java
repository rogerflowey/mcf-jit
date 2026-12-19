package com.mcfjit.turbo.advancement;

import com.mcfjit.turbo.TurboConfig;
import com.mcfjit.turbo.TurboStats;
import net.minecraft.advancements.predicates.entity.EntityPredicate;
import net.minecraft.advancements.triggers.ItemUsedOnLocationTrigger;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderSet;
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
 * Inverted index for {@link ItemUsedOnLocationTrigger} ({@code ITEM_USED_ON_BLOCK},
 * {@code PLACED_BLOCK}, {@code ALLAY_DROP_ITEM_ON_BLOCK}).
 * <p>
 * Indexes listeners by required {@link Block} (from {@code block_state_property} or zero-offset
 * {@code location_check.block}) or fallback {@link Item} (from {@code match_tool}), avoiding
 * {@code LootParams}/{@code LootContext} allocation completely when no candidates match.
 */
public final class ItemUsedOnLocationTriggerIndex
        implements TriggerIndex<ItemUsedOnLocationTrigger.TriggerInstance> {

    private final String name;
    private final Map<PlayerAdvancements, PlayerBucket> perPlayer = new IdentityHashMap<>();

    public ItemUsedOnLocationTriggerIndex(String name) {
        this.name = name;
    }

    @Override
    public String triggerName() {
        return name;
    }

    @Override
    public void addListener(
            PlayerAdvancements pa,
            TriggerEntry<ItemUsedOnLocationTrigger.TriggerInstance> listener
    ) {
        perPlayer.computeIfAbsent(pa, k -> new PlayerBucket()).add(listener);
    }

    @Override
    public void removeListener(
            PlayerAdvancements pa,
            TriggerEntry<ItemUsedOnLocationTrigger.TriggerInstance> listener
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

    public boolean dispatch(ServerPlayer player, BlockPos pos, ItemInstance stack) {
        if (!TurboConfig.advancementIndexEnabled) {
            return false;
        }
        PlayerAdvancements pa = player.getAdvancements();
        PlayerBucket bucket = perPlayer.get(pa);
        if (bucket == null || bucket.totalCount == 0) {
            return true;
        }

        bucket.tryResolvePendingTags();
        ServerLevel level = player.level();
        BlockState state = level.getBlockState(pos);
        Block block = state.getBlock();
        Item toolItem = stack != null ? stack.typeHolder().value() : null;

        List<TriggerEntry<ItemUsedOnLocationTrigger.TriggerInstance>> candidates =
                bucket.collectCandidates(block, toolItem);
        TurboStats.recordTriggerDispatch(name, bucket.totalCount, candidates.size());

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

        LootContext playerContext = null;
        TriggerEvalCache prevCache = TriggerEvalCache.open(level, locContext);
        List<TriggerEntry<ItemUsedOnLocationTrigger.TriggerInstance>> matched = null;

        try {
            for (int i = 0, n = candidates.size(); i < n; i++) {
                TriggerEntry<ItemUsedOnLocationTrigger.TriggerInstance> listener = candidates.get(i);
                ItemUsedOnLocationTrigger.TriggerInstance inst = listener.trigger();
                if (!inst.matches(locContext)) {
                    continue;
                }
                if (TriggerCompat.hasPlayerPredicate(inst)) {
                    if (playerContext == null) {
                        playerContext = EntityPredicate.createContext(player, player);
                    }
                    if (!TriggerCompat.matchesPlayerPredicate(inst, playerContext)) {
                        continue;
                    }
                }
                if (matched == null) {
                    matched = new ArrayList<>(2);
                }
                matched.add(listener);
            }
        } finally {
            TriggerEvalCache.close(prevCache);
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
    List<TriggerEntry<ItemUsedOnLocationTrigger.TriggerInstance>> candidateListenersFor(
            PlayerAdvancements pa,
            Block block,
            @Nullable ItemInstance stack
    ) {
        PlayerBucket bucket = perPlayer.get(pa);
        if (bucket == null) return List.of();
        bucket.tryResolvePendingTags();
        Item toolItem = stack != null ? stack.typeHolder().value() : null;
        return bucket.collectCandidates(block, toolItem);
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
            pending += b.pendingBlockTags.size() + b.pendingItemTags.size();
        }
        return new IndexCoverageSnapshot(name, perPlayer.size(), total, indexed, 0, 0, wildcard, pending);
    }

    private enum Kind { BY_BLOCK, BY_TOOL_ITEM, PENDING_BLOCK_TAG, PENDING_ITEM_TAG, WILDCARD }

    private static final class EntryRec {
        Kind kind;
        @Nullable HolderSet<Block> blockSet;
        @Nullable HolderSet<Item> itemSet;
        @Nullable List<Block> boundBlocks;
        @Nullable List<Item> boundItems;
    }

    private static final class PlayerBucket {
        final Map<Block, LinkedHashSet<TriggerEntry<ItemUsedOnLocationTrigger.TriggerInstance>>> byBlock =
                new IdentityHashMap<>();
        final Map<Item, LinkedHashSet<TriggerEntry<ItemUsedOnLocationTrigger.TriggerInstance>>> byToolItem =
                new IdentityHashMap<>();
        final LinkedHashSet<TriggerEntry<ItemUsedOnLocationTrigger.TriggerInstance>> pendingBlockTags =
                new LinkedHashSet<>();
        final LinkedHashSet<TriggerEntry<ItemUsedOnLocationTrigger.TriggerInstance>> pendingItemTags =
                new LinkedHashSet<>();
        final LinkedHashSet<TriggerEntry<ItemUsedOnLocationTrigger.TriggerInstance>> wildcardListeners =
                new LinkedHashSet<>();
        final Map<TriggerEntry<ItemUsedOnLocationTrigger.TriggerInstance>, EntryRec> records =
                new HashMap<>();

        int totalCount;
        int indexedCount;

        void add(TriggerEntry<ItemUsedOnLocationTrigger.TriggerInstance> listener) {
            if (records.containsKey(listener)) return;
            EntryRec rec = new EntryRec();
            totalCount++;

            var loc = listener.trigger().location().orElse(null);
            HolderSet<Block> blocks = PredicateConstraintExtractor.extractRequiredBlocks(loc);
            if (blocks != null) {
                rec.blockSet = blocks;
                if (PredicateConstraintExtractor.isHolderSetBound(blocks)) {
                    bindBlocks(listener, rec, blocks);
                } else {
                    rec.kind = Kind.PENDING_BLOCK_TAG;
                    pendingBlockTags.add(listener);
                }
                records.put(listener, rec);
                return;
            }
            HolderSet<Item> toolItems = PredicateConstraintExtractor.extractRequiredToolItems(loc);
            if (toolItems != null) {
                rec.itemSet = toolItems;
                if (PredicateConstraintExtractor.isHolderSetBound(toolItems)) {
                    bindItems(listener, rec, toolItems);
                } else {
                    rec.kind = Kind.PENDING_ITEM_TAG;
                    pendingItemTags.add(listener);
                }
                records.put(listener, rec);
                return;
            }
            rec.kind = Kind.WILDCARD;
            wildcardListeners.add(listener);
            records.put(listener, rec);
        }

        private void bindBlocks(
                TriggerEntry<ItemUsedOnLocationTrigger.TriggerInstance> listener,
                EntryRec rec,
                HolderSet<Block> hs
        ) {
            rec.kind = Kind.BY_BLOCK;
            List<Block> list = new ArrayList<>(4);
            Set<Block> dedup = Collections.newSetFromMap(new IdentityHashMap<>());
            for (Holder<Block> h : hs) {
                Block b = h.value();
                if (dedup.add(b)) {
                    list.add(b);
                    byBlock.computeIfAbsent(b, k -> new LinkedHashSet<>()).add(listener);
                }
            }
            rec.boundBlocks = list;
            indexedCount++;
        }

        private void bindItems(
                TriggerEntry<ItemUsedOnLocationTrigger.TriggerInstance> listener,
                EntryRec rec,
                HolderSet<Item> hs
        ) {
            rec.kind = Kind.BY_TOOL_ITEM;
            List<Item> list = new ArrayList<>(4);
            Set<Item> dedup = Collections.newSetFromMap(new IdentityHashMap<>());
            for (Holder<Item> h : hs) {
                Item it = h.value();
                if (dedup.add(it)) {
                    list.add(it);
                    byToolItem.computeIfAbsent(it, k -> new LinkedHashSet<>()).add(listener);
                }
            }
            rec.boundItems = list;
            indexedCount++;
        }

        void tryResolvePendingTags() {
            if (!pendingBlockTags.isEmpty()) {
                Iterator<TriggerEntry<ItemUsedOnLocationTrigger.TriggerInstance>> it = pendingBlockTags.iterator();
                while (it.hasNext()) {
                    var l = it.next();
                    EntryRec rec = records.get(l);
                    if (rec == null || rec.blockSet == null) {
                        it.remove();
                    } else if (PredicateConstraintExtractor.isHolderSetBound(rec.blockSet)) {
                        it.remove();
                        bindBlocks(l, rec, rec.blockSet);
                    }
                }
            }
            if (!pendingItemTags.isEmpty()) {
                Iterator<TriggerEntry<ItemUsedOnLocationTrigger.TriggerInstance>> it = pendingItemTags.iterator();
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
        }

        void remove(TriggerEntry<ItemUsedOnLocationTrigger.TriggerInstance> listener) {
            EntryRec rec = records.remove(listener);
            if (rec == null) return;
            totalCount--;
            switch (rec.kind) {
                case BY_BLOCK -> {
                    indexedCount--;
                    if (rec.boundBlocks != null) {
                        for (Block b : rec.boundBlocks) {
                            var set = byBlock.get(b);
                            if (set != null) {
                                set.remove(listener);
                                if (set.isEmpty()) byBlock.remove(b);
                            }
                        }
                    }
                }
                case BY_TOOL_ITEM -> {
                    indexedCount--;
                    if (rec.boundItems != null) {
                        for (Item it : rec.boundItems) {
                            var set = byToolItem.get(it);
                            if (set != null) {
                                set.remove(listener);
                                if (set.isEmpty()) byToolItem.remove(it);
                            }
                        }
                    }
                }
                case PENDING_BLOCK_TAG -> pendingBlockTags.remove(listener);
                case PENDING_ITEM_TAG -> pendingItemTags.remove(listener);
                case WILDCARD -> wildcardListeners.remove(listener);
            }
        }

        List<TriggerEntry<ItemUsedOnLocationTrigger.TriggerInstance>> collectCandidates(
                Block block,
                @Nullable Item toolItem
        ) {
            var blockSet = byBlock.get(block);
            var itemSet = (toolItem != null) ? byToolItem.get(toolItem) : null;
            int cap = (blockSet != null ? blockSet.size() : 0)
                    + (itemSet != null ? itemSet.size() : 0)
                    + pendingBlockTags.size()
                    + pendingItemTags.size()
                    + wildcardListeners.size();
            if (cap == 0) return List.of();
            List<TriggerEntry<ItemUsedOnLocationTrigger.TriggerInstance>> out = new ArrayList<>(cap);
            if (blockSet != null) out.addAll(blockSet);
            if (itemSet != null) out.addAll(itemSet);
            if (!pendingBlockTags.isEmpty()) out.addAll(pendingBlockTags);
            if (!pendingItemTags.isEmpty()) out.addAll(pendingItemTags);
            if (!wildcardListeners.isEmpty()) out.addAll(wildcardListeners);
            return out;
        }
    }
}
