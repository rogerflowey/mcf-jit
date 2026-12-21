package com.mcfjit.turbo.advancement;

import com.mcfjit.turbo.TurboConfig;
import com.mcfjit.turbo.TurboStats;
import com.mcfjit.turbo.common.DenseIdList;
import com.mcfjit.turbo.common.HolderSetBucket;
import com.mcfjit.turbo.common.SharedCriterionRegistry;
import com.mcfjit.turbo.common.SharedHolderSetIndex;
import net.minecraft.advancements.CriterionTrigger;
import net.minecraft.advancements.criterion.ContextAwarePredicate;
import net.minecraft.advancements.criterion.EntityPredicate;
import net.minecraft.advancements.criterion.SimpleCriterionTrigger;
import net.minecraft.core.HolderSet;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.PlayerAdvancements;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.item.Item;
import net.minecraft.world.level.storage.loot.LootContext;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.BitSet;
import java.util.List;
import java.util.Optional;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * Server-shared inverted index for entity- and item-keyed event triggers:
 * {@code KilledTrigger}, {@code PlayerHurtEntityTrigger}, {@code EntityHurtPlayerTrigger},
 * and {@code PlayerInteractTrigger} (Battle D1 &amp; Battle D3).
 */
public final class EntityEventTriggerIndex<T extends SimpleCriterionTrigger.SimpleInstance>
        extends McTriggerIndex<T> {

    private static final byte KIND_ENTITY_TYPE = 1;
    private static final byte KIND_ITEM = 2;
    private static final byte KIND_WILDCARD = 3;

    public record ExtractedConstraint(
            @Nullable HolderSet<EntityType<?>> entityTypes,
            @Nullable HolderSet<Item> items
    ) {
        public static final ExtractedConstraint NONE = new ExtractedConstraint(null, null);
    }

    private final Function<T, ExtractedConstraint> extractor;

    public EntityEventTriggerIndex(String name, Function<T, ExtractedConstraint> extractor) {
        super(name);
        this.extractor = extractor;
    }

    @Override
    protected PlayerBucketBase<CriterionTrigger.Listener<T>> createBucket(PlayerAdvancements player) {
        return new PlayerBucket<>(resolveSharedState(player, () -> new SharedState<>(extractor)));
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
     * Zero-allocation fast pre-check for trigger mixins so zero-candidate events avoid allocating
     * {@code Supplier}/{@code Predicate} closures and {@code LootContext}.
     *
     * @return {@code -1} to fall back to Vanilla (disabled or unindexed Vanilla listeners present),
     *         {@code 0} if handled with 0 active candidates (stats already recorded; cancel Vanilla immediately),
     *         {@code > 0} if at least one active candidate exists (caller invokes {@link #dispatchChecked}).
     */
    public int checkDispatch(
            ServerPlayer player,
            @Nullable EntityType<?> entityType,
            @Nullable Item item
    ) {
        MinecraftServer server = serverOf(player);
        if (!TurboConfig.isAdvancementIndexEnabled(server)) {
            return -1;
        }
        PlayerAdvancements pa = player.getAdvancements();
        PlayerBucket<T> bucket = getBucket(pa);
        if (bucket == null || bucket.isEmpty()) {
            return hasUnindexedVanillaListeners(pa) ? -1 : 0;
        }

        SharedState<T> shared = bucket.shared;
        if (shared.hasPending()) {
            shared.tryResolvePendingTags();
        }

        BitSet active = bucket.activeCriteria;
        int count = countActive(shared.byEntityType.rawBucket(entityType), active)
                + countActive(shared.byEntityType.rawPending(), active)
                + countActive(shared.byItem.rawBucket(item), active)
                + countActive(shared.byItem.rawPending(), active)
                + countActive(shared.wildcardIds, active);

        if (count == 0) {
            TurboStats.recordTriggerDispatch(server, statsSlot(), triggerName(), bucket.totalCount, 0);
            return 0;
        }
        return count;
    }

    /**
     * Evaluates active candidates directly from the shared posting lists after {@link #checkDispatch}
     * returned {@code > 0}. Allocates zero candidate {@code ArrayList}s and zero wrapper arrays.
     */
    public void dispatchChecked(
            ServerPlayer player,
            @Nullable EntityType<?> entityType,
            @Nullable Item item,
            Predicate<T> matcher
    ) {
        MinecraftServer server = serverOf(player);
        PlayerAdvancements pa = player.getAdvancements();
        PlayerBucket<T> bucket = getBucket(pa);
        if (bucket == null || bucket.isEmpty()) {
            return;
        }

        SharedState<T> shared = bucket.shared;
        BitSet active = bucket.activeCriteria;
        Object[] metas = shared.registry.rawMetadata();
        DenseIdList etBucket = shared.byEntityType.rawBucket(entityType);
        DenseIdList etPending = shared.byEntityType.rawPending();
        DenseIdList itemBucket = shared.byItem.rawBucket(item);
        DenseIdList itemPending = shared.byItem.rawPending();
        DenseIdList wild = shared.wildcardIds;

        int candidateCount = 0;
        LootContext playerCtx = null;
        TriggerEvalCache prevCache = null;
        List<CriterionTrigger.Listener<T>> matched = null;

        try {
            for (int pass = 0; pass < 5; pass++) {
                DenseIdList list = switch (pass) {
                    case 0 -> etBucket;
                    case 1 -> etPending;
                    case 2 -> itemBucket;
                    case 3 -> itemPending;
                    case 4 -> wild;
                    default -> null;
                };
                if (list == null || list.isEmpty()) continue;
                int[] ids = list.rawArray();
                int n = Math.min(list.size(), ids.length);
                for (int i = 0; i < n; i++) {
                    int id = ids[i];
                    if (!active.get(id)) continue;
                    @SuppressWarnings("unchecked")
                    StaticCriterion<T> sc = (id < metas.length) ? (StaticCriterion<T>) metas[id] : null;
                    if (sc == null) continue;
                    candidateCount++;
                    T inst = sc.listener.trigger();
                    if (!matcher.test(inst)) {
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
    }

    /**
     * Dispatches the trigger using {@code entityType} and optional {@code item}.
     *
     * @param lazyMatcherFactory lazily supplies the instance predicate ONLY if at least one candidate exists
     *                           (avoiding unnecessary {@code LootContext} creation when 0 listeners match).
     */
    public boolean dispatch(
            ServerPlayer player,
            @Nullable EntityType<?> entityType,
            @Nullable Item item,
            Supplier<Predicate<T>> lazyMatcherFactory
    ) {
        int check = checkDispatch(player, entityType, item);
        if (check < 0) {
            return false;
        }
        if (check == 0) {
            return true;
        }
        dispatchChecked(player, entityType, item, lazyMatcherFactory.get());
        return true;
    }

    /**
     * Package-private lookup helper for unit tests verifying candidate bucketing directly.
     */
    List<CriterionTrigger.Listener<T>> candidateListenersFor(
            PlayerAdvancements pa,
            @Nullable EntityType<?> entityType,
            @Nullable Item item
    ) {
        PlayerBucket<T> bucket = getBucket(pa);
        if (bucket == null || bucket.isEmpty()) return List.of();
        SharedState<T> shared = bucket.shared;
        if (shared.hasPending()) {
            shared.tryResolvePendingTags();
        }
        BitSet active = bucket.activeCriteria;
        Object[] listeners = shared.registry.rawListeners();
        List<CriterionTrigger.Listener<T>> out = new ArrayList<>();
        collectActive(shared.byEntityType.rawBucket(entityType), active, listeners, out);
        collectActive(shared.byEntityType.rawPending(), active, listeners, out);
        collectActive(shared.byItem.rawBucket(item), active, listeners, out);
        collectActive(shared.byItem.rawPending(), active, listeners, out);
        collectActive(shared.wildcardIds, active, listeners, out);
        return out;
    }

    private static int countActive(@Nullable DenseIdList list, BitSet active) {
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
    private static <T extends SimpleCriterionTrigger.SimpleInstance> void collectActive(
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

    private static final class StaticCriterion<T extends SimpleCriterionTrigger.SimpleInstance> {
        final CriterionTrigger.Listener<T> listener;
        final boolean hasPlayerPredicate;
        final @Nullable HolderSet<EntityType<?>> entityTypes;
        final @Nullable HolderSet<Item> items;
        byte kind;

        StaticCriterion(CriterionTrigger.Listener<T> listener, ExtractedConstraint c) {
            this.listener = listener;
            this.hasPlayerPredicate = listener.trigger().player().isPresent();
            this.entityTypes = c.entityTypes();
            this.items = c.items();
            if (this.entityTypes != null) {
                this.kind = KIND_ENTITY_TYPE;
            } else if (this.items != null) {
                this.kind = KIND_ITEM;
            } else {
                this.kind = KIND_WILDCARD;
            }
        }
    }

    private static final class SharedState<T extends SimpleCriterionTrigger.SimpleInstance> implements ServerSharedState {
        final Function<T, ExtractedConstraint> extractor;
        final SharedCriterionRegistry<CriterionKey<T>, CriterionTrigger.Listener<T>, StaticCriterion<T>> registry =
                new SharedCriterionRegistry<>();
        final SharedHolderSetIndex<EntityType<?>> byEntityType = SharedHolderSetIndex.identityKeyed();
        final SharedHolderSetIndex<Item> byItem = SharedHolderSetIndex.identityKeyed();
        final DenseIdList wildcardIds = new DenseIdList();

        SharedState(Function<T, ExtractedConstraint> extractor) {
            this.extractor = extractor;
        }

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
            return byEntityType.hasPending() || byItem.hasPending();
        }

        synchronized int lookupId(CriterionKey<T> key) {
            return registry.lookupId(key);
        }

        synchronized int acquire(CriterionKey<T> key, CriterionTrigger.Listener<T> listener) {
            return registry.acquire(key, listener, this::analyzeStatic, this::indexStatic);
        }

        synchronized void release(int id) {
            registry.release(id, this::evictStatic, this::resetEmpty);
        }

        synchronized void tryResolvePendingTags() {
            if (byEntityType.hasPending()) {
                byEntityType.tryResolvePending(id -> {
                    StaticCriterion<T> sc = registry.metadata(id);
                    if (sc != null) {
                        sc.kind = KIND_WILDCARD;
                        wildcardIds.addUnchecked(id);
                    }
                });
            }
            if (byItem.hasPending()) {
                byItem.tryResolvePending(id -> {
                    StaticCriterion<T> sc = registry.metadata(id);
                    if (sc != null) {
                        sc.kind = KIND_WILDCARD;
                        wildcardIds.addUnchecked(id);
                    }
                });
            }
        }

        @Nullable
        StaticCriterion<T> meta(int id) {
            return registry.metadata(id);
        }

        private StaticCriterion<T> analyzeStatic(CriterionTrigger.Listener<T> listener) {
            return new StaticCriterion<>(listener, extractor.apply(listener.trigger()));
        }

        private void indexStatic(int id) {
            StaticCriterion<T> sc = registry.metadata(id);
            if (sc == null) return;
            if (sc.kind == KIND_ENTITY_TYPE && sc.entityTypes != null) {
                var res = byEntityType.add(id, holderSetValues(sc.entityTypes));
                if (res == HolderSetBucket.AddResult.FALLBACK_WILDCARD) {
                    sc.kind = KIND_WILDCARD;
                    wildcardIds.addUnchecked(id);
                }
            } else if (sc.kind == KIND_ITEM && sc.items != null) {
                var res = byItem.add(id, holderSetValues(sc.items));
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
            StaticCriterion<T> sc = registry.metadata(id);
            if (sc == null) return;
            switch (sc.kind) {
                case KIND_ENTITY_TYPE -> byEntityType.remove(id);
                case KIND_ITEM -> byItem.remove(id);
                case KIND_WILDCARD -> wildcardIds.remove(id);
            }
        }

        private void resetEmpty() {
            byEntityType.clear();
            byItem.clear();
            wildcardIds.clear();
        }
    }

    private static final class PlayerBucket<T extends SimpleCriterionTrigger.SimpleInstance>
            extends PlayerBucketBase<CriterionTrigger.Listener<T>> {

        private final SharedState<T> shared;
        final BitSet activeCriteria = new BitSet();
        int totalCount;

        PlayerBucket(SharedState<T> shared) {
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

        @Override public int totalCount() { return totalCount; }

        @Override
        public int indexedCount() {
            int c = 0;
            for (int id = activeCriteria.nextSetBit(0); id >= 0; id = activeCriteria.nextSetBit(id + 1)) {
                if (shared.byEntityType.isBound(id) || shared.byItem.isBound(id)) c++;
            }
            return c;
        }

        @Override
        public int wildcardCount() {
            int c = 0;
            for (int id = activeCriteria.nextSetBit(0); id >= 0; id = activeCriteria.nextSetBit(id + 1)) {
                StaticCriterion<T> sc = shared.meta(id);
                if (sc != null && sc.kind == KIND_WILDCARD) c++;
            }
            return c;
        }

        @Override
        public int pendingTagCount() {
            int c = 0;
            for (int id = activeCriteria.nextSetBit(0); id >= 0; id = activeCriteria.nextSetBit(id + 1)) {
                if (shared.byEntityType.isPending(id) || shared.byItem.isPending(id)) c++;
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
