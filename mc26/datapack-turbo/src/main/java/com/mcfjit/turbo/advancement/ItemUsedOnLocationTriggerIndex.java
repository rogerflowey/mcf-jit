package com.mcfjit.turbo.advancement;

import com.mcfjit.turbo.TurboConfig;
import com.mcfjit.turbo.TurboStats;
import com.mcfjit.turbo.common.DenseIdList;
import com.mcfjit.turbo.common.HolderSetBucket;
import com.mcfjit.turbo.common.SharedCriterionRegistry;
import com.mcfjit.turbo.common.SharedHolderSetIndex;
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
import java.util.BitSet;
import java.util.List;
import java.util.Optional;

/**
 * Server-shared inverted index for {@link ItemUsedOnLocationTrigger} ({@code ITEM_USED_ON_BLOCK},
 * {@code PLACED_BLOCK}, {@code ALLAY_DROP_ITEM_ON_BLOCK}) (Battle D1 &amp; Battle D3).
 */
public final class ItemUsedOnLocationTriggerIndex
        extends McTriggerIndex<ItemUsedOnLocationTrigger.TriggerInstance> {

    private static final byte KIND_BLOCK = 1;
    private static final byte KIND_TOOL = 2;
    private static final byte KIND_WILDCARD = 3;

    public ItemUsedOnLocationTriggerIndex(String name) {
        super(name);
    }

    @Override
    protected PlayerBucketBase<TriggerEntry<ItemUsedOnLocationTrigger.TriggerInstance>> createBucket(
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

        SharedState shared = bucket.shared;
        if (shared.hasPending()) {
            shared.tryResolvePendingTags();
        }
        ServerLevel level = player.level();
        BlockState state = level.getBlockState(pos);
        Block block = state.getBlock();
        Item toolItem = stack != null ? stack.typeHolder().value() : null;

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

        Object[] metas = shared.registry.rawMetadata();
        int candidateCount = 0;
        LootContext playerCtx = null;
        TriggerEvalCache prevCache = TriggerEvalCache.open(level, locContext);
        List<TriggerEntry<ItemUsedOnLocationTrigger.TriggerInstance>> matched = null;

        try {
            for (int pass = 0; pass < 5; pass++) {
                DenseIdList list = switch (pass) {
                    case 0 -> blockBucket;
                    case 1 -> blockPending;
                    case 2 -> toolBucket;
                    case 3 -> toolPending;
                    case 4 -> wild;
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
                    ItemUsedOnLocationTrigger.TriggerInstance inst = sc.listener.trigger();
                    if (!inst.matches(locContext)) {
                        continue;
                    }
                    if (sc.hasPlayerPredicate) {
                        if (playerCtx == null) {
                            playerCtx = EntityPredicate.createContext(player, player);
                        }
                        if (!TriggerCompat.matchesPlayerPredicate(inst, playerCtx)) {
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
            TriggerEvalCache.close(prevCache);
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
    List<TriggerEntry<ItemUsedOnLocationTrigger.TriggerInstance>> candidateListenersFor(
            PlayerAdvancements pa,
            Block block,
            @Nullable ItemInstance stack
    ) {
        PlayerBucket bucket = getBucket(pa);
        if (bucket == null || bucket.isEmpty()) return List.of();
        SharedState shared = bucket.shared;
        if (shared.hasPending()) {
            shared.tryResolvePendingTags();
        }
        Item toolItem = stack != null ? stack.typeHolder().value() : null;
        BitSet active = bucket.activeCriteria;
        Object[] listeners = shared.registry.rawListeners();
        List<TriggerEntry<ItemUsedOnLocationTrigger.TriggerInstance>> out = new ArrayList<>();
        collectActive(shared.byBlock.rawBucket(block), active, listeners, out);
        collectActive(shared.byBlock.rawPending(), active, listeners, out);
        collectActive(shared.byToolItem.rawBucket(toolItem), active, listeners, out);
        collectActive(shared.byToolItem.rawPending(), active, listeners, out);
        collectActive(shared.wildcardIds, active, listeners, out);
        return out;
    }

    private static boolean hasAnyActive(@Nullable DenseIdList list, BitSet active) {
        if (list == null || list.isEmpty()) return false;
        int[] ids = list.rawArray();
        int n = Math.min(list.size(), ids.length);
        for (int i = 0; i < n; i++) {
            if (active.get(ids[i])) return true;
        }
        return false;
    }

    @SuppressWarnings("unchecked")
    private static void collectActive(
            @Nullable DenseIdList list,
            BitSet active,
            Object[] listeners,
            List<TriggerEntry<ItemUsedOnLocationTrigger.TriggerInstance>> out
    ) {
        if (list == null || list.isEmpty()) return;
        int[] ids = list.rawArray();
        int n = Math.min(list.size(), ids.length);
        for (int i = 0; i < n; i++) {
            int id = ids[i];
            if (active.get(id) && id < listeners.length && listeners[id] != null) {
                out.add((TriggerEntry<ItemUsedOnLocationTrigger.TriggerInstance>) listeners[id]);
            }
        }
    }

    private static final class StaticCriterion {
        final TriggerEntry<ItemUsedOnLocationTrigger.TriggerInstance> listener;
        final boolean hasPlayerPredicate;
        final @Nullable HolderSet<Block> blocks;
        final @Nullable HolderSet<Item> toolItems;
        byte kind;

        StaticCriterion(TriggerEntry<ItemUsedOnLocationTrigger.TriggerInstance> listener) {
            this.listener = listener;
            this.hasPlayerPredicate = TriggerCompat.hasPlayerPredicate(listener.trigger());
            var loc = listener.trigger().location().orElse(null);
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

    private static final class SharedState implements ServerSharedState {
        final SharedCriterionRegistry<
                CriterionKey<ItemUsedOnLocationTrigger.TriggerInstance>,
                TriggerEntry<ItemUsedOnLocationTrigger.TriggerInstance>,
                StaticCriterion> registry = new SharedCriterionRegistry<>();
        final SharedHolderSetIndex<Block> byBlock = SharedHolderSetIndex.identityKeyed();
        final SharedHolderSetIndex<Item> byToolItem = SharedHolderSetIndex.identityKeyed();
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

        boolean hasPending() {
            return byBlock.hasPending() || byToolItem.hasPending();
        }

        synchronized int lookupId(CriterionKey<ItemUsedOnLocationTrigger.TriggerInstance> key) {
            return registry.lookupId(key);
        }

        synchronized int acquire(
                CriterionKey<ItemUsedOnLocationTrigger.TriggerInstance> key,
                TriggerEntry<ItemUsedOnLocationTrigger.TriggerInstance> listener
        ) {
            return registry.acquire(key, listener, StaticCriterion::new, this::indexStatic);
        }

        synchronized void release(int id) {
            registry.release(id, this::evictStatic, this::resetEmpty);
        }

        synchronized void tryResolvePendingTags() {
            if (byBlock.hasPending()) {
                byBlock.tryResolvePending(id -> {
                    StaticCriterion sc = registry.metadata(id);
                    if (sc != null) {
                        sc.kind = KIND_WILDCARD;
                        wildcardIds.addUnchecked(id);
                    }
                });
            }
            if (byToolItem.hasPending()) {
                byToolItem.tryResolvePending(id -> {
                    StaticCriterion sc = registry.metadata(id);
                    if (sc != null) {
                        sc.kind = KIND_WILDCARD;
                        wildcardIds.addUnchecked(id);
                    }
                });
            }
        }

        @Nullable
        StaticCriterion meta(int id) {
            return registry.metadata(id);
        }

        private void indexStatic(int id) {
            StaticCriterion sc = registry.metadata(id);
            if (sc == null) return;
            if (sc.kind == KIND_BLOCK && sc.blocks != null) {
                var res = byBlock.add(id, holderSetValues(sc.blocks));
                if (res == HolderSetBucket.AddResult.FALLBACK_WILDCARD) {
                    sc.kind = KIND_WILDCARD;
                    wildcardIds.addUnchecked(id);
                }
            } else if (sc.kind == KIND_TOOL && sc.toolItems != null) {
                var res = byToolItem.add(id, holderSetValues(sc.toolItems));
                if (res == HolderSetBucket.AddResult.FALLBACK_WILDCARD) {
                    sc.kind = KIND_WILDCARD;
                    wildcardIds.addUnchecked(id);
                }
            } else {
                sc.kind = KIND_WILDCARD;
                wildcardIds.addUnchecked(id);
            }
        }

        private void evictStatic(int id) {
            StaticCriterion sc = registry.metadata(id);
            if (sc == null) return;
            switch (sc.kind) {
                case KIND_BLOCK -> byBlock.remove(id);
                case KIND_TOOL -> byToolItem.remove(id);
                case KIND_WILDCARD -> wildcardIds.remove(id);
            }
        }

        private void resetEmpty() {
            byBlock.clear();
            byToolItem.clear();
            wildcardIds.clear();
        }
    }

    private static final class PlayerBucket
            extends PlayerBucketBase<TriggerEntry<ItemUsedOnLocationTrigger.TriggerInstance>> {

        private final SharedState shared;
        final BitSet activeCriteria = new BitSet();
        int totalCount;

        PlayerBucket(SharedState shared) {
            this.shared = shared;
        }

        @Override
        public boolean add(TriggerEntry<ItemUsedOnLocationTrigger.TriggerInstance> listener) {
            CriterionKey<ItemUsedOnLocationTrigger.TriggerInstance> key = new CriterionKey<>(listener);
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
        public boolean remove(TriggerEntry<ItemUsedOnLocationTrigger.TriggerInstance> listener) {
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
                if (shared.byBlock.isBound(id) || shared.byToolItem.isBound(id)) c++;
            }
            return c;
        }

        @Override
        public int wildcardCount() {
            int c = 0;
            for (int id = activeCriteria.nextSetBit(0); id >= 0; id = activeCriteria.nextSetBit(id + 1)) {
                StaticCriterion sc = shared.meta(id);
                if (sc != null && sc.kind == KIND_WILDCARD) c++;
            }
            return c;
        }

        @Override
        public int pendingTagCount() {
            int c = 0;
            for (int id = activeCriteria.nextSetBit(0); id >= 0; id = activeCriteria.nextSetBit(id + 1)) {
                if (shared.byBlock.isPending(id) || shared.byToolItem.isPending(id)) c++;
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
