package com.mcfjit.turbo.advancement;

import com.mcfjit.turbo.TurboConfig;
import com.mcfjit.turbo.TurboStats;
import com.mcfjit.turbo.common.HolderSetBucket;
import com.mcfjit.turbo.common.SharedHolderSetIndex;
import net.minecraft.advancements.CriterionTrigger;
import net.minecraft.advancements.criterion.SimpleCriterionTrigger;
import net.minecraft.core.HolderSet;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.PlayerAdvancements;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.item.Item;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.BitSet;
import java.util.List;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * Server-shared inverted index for entity- and item-keyed event triggers:
 * {@code KilledTrigger}, {@code PlayerHurtEntityTrigger}, {@code EntityHurtPlayerTrigger},
 * and {@code PlayerInteractTrigger} (Battle D1 &amp; Battle D3).
 */
public final class EntityEventTriggerIndex<T extends SimpleCriterionTrigger.SimpleInstance>
        extends SharedBitSetTriggerIndex<
        T,
        EntityEventTriggerIndex.StaticCriterion<T>,
        EntityEventTriggerIndex.SharedState<T>> {

    private static final byte KIND_ENTITY_TYPE = 1;
    private static final byte KIND_ITEM = 2;
    private static final byte KIND_WILDCARD = 3;

    @SuppressWarnings("rawtypes")
    private static final InstanceMatcher PRED_MATCHER = (inst, pred, ignored) -> ((Predicate) pred).test(inst);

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
    protected SharedState<T> createSharedState() {
        return new SharedState<>(extractor);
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
        BitSetPlayerBucket<T, StaticCriterion<T>, SharedState<T>> bucket = getBucket(pa);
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
    @SuppressWarnings("unchecked")
    public void dispatchChecked(
            ServerPlayer player,
            @Nullable EntityType<?> entityType,
            @Nullable Item item,
            Predicate<T> matcher
    ) {
        MinecraftServer server = serverOf(player);
        PlayerAdvancements pa = player.getAdvancements();
        BitSetPlayerBucket<T, StaticCriterion<T>, SharedState<T>> bucket = getBucket(pa);
        if (bucket == null || bucket.isEmpty()) {
            return;
        }

        SharedState<T> shared = bucket.shared;
        dispatchLists(
                server, player, pa, bucket,
                shared.byEntityType.rawBucket(entityType),
                shared.byEntityType.rawPending(),
                shared.byItem.rawBucket(item),
                shared.byItem.rawPending(),
                shared.wildcardIds,
                matcher, null,
                (InstanceMatcher<T, Predicate<T>, Void>) PRED_MATCHER,
                true);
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
        BitSetPlayerBucket<T, StaticCriterion<T>, SharedState<T>> bucket = getBucket(pa);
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

    static final class StaticCriterion<T extends SimpleCriterionTrigger.SimpleInstance>
            extends StaticCriterionBase<T> {
        final @Nullable HolderSet<EntityType<?>> entityTypes;
        final @Nullable HolderSet<Item> items;
        byte kind;

        StaticCriterion(CriterionTrigger.Listener<T> listener, ExtractedConstraint c) {
            super(listener);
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

    static final class SharedState<T extends SimpleCriterionTrigger.SimpleInstance>
            extends SharedStateBase<T, StaticCriterion<T>> {
        final Function<T, ExtractedConstraint> extractor;
        final SharedHolderSetIndex<EntityType<?>> byEntityType = SharedHolderSetIndex.identityKeyed();
        final SharedHolderSetIndex<Item> byItem = SharedHolderSetIndex.identityKeyed();

        SharedState(Function<T, ExtractedConstraint> extractor) {
            this.extractor = extractor;
        }

        boolean hasPending() {
            return byEntityType.hasPending() || byItem.hasPending();
        }

        synchronized void tryResolvePendingTags() {
            resolvePendingIndex(byEntityType, sc -> sc.kind = KIND_WILDCARD);
            resolvePendingIndex(byItem, sc -> sc.kind = KIND_WILDCARD);
        }

        @Override
        protected StaticCriterion<T> analyzeStatic(CriterionTrigger.Listener<T> listener) {
            return new StaticCriterion<>(listener, extractor.apply(listener.trigger()));
        }

        @Override
        protected void indexStatic(int id, StaticCriterion<T> sc) {
            if (sc.kind == KIND_ENTITY_TYPE && sc.entityTypes != null) {
                if (byEntityType.add(id, holderSetValues(sc.entityTypes)) == HolderSetBucket.AddResult.FALLBACK_WILDCARD) {
                    sc.kind = KIND_WILDCARD;
                    wildcardIds.addUnchecked(id);
                }
            } else if (sc.kind == KIND_ITEM && sc.items != null) {
                if (byItem.add(id, holderSetValues(sc.items)) == HolderSetBucket.AddResult.FALLBACK_WILDCARD) {
                    sc.kind = KIND_WILDCARD;
                    wildcardIds.addUnchecked(id);
                }
            } else {
                sc.kind = KIND_WILDCARD;
                wildcardIds.addUnchecked(id);
            }
        }

        @Override
        protected void evictStatic(int id, StaticCriterion<T> sc) {
            switch (sc.kind) {
                case KIND_ENTITY_TYPE -> byEntityType.remove(id);
                case KIND_ITEM -> byItem.remove(id);
                case KIND_WILDCARD -> wildcardIds.remove(id);
            }
        }

        @Override
        protected void clearSubIndices() {
            byEntityType.clear();
            byItem.clear();
        }

        @Override protected boolean isIndexed(int id) { return byEntityType.isBound(id) || byItem.isBound(id); }
        @Override protected boolean isWildcard(StaticCriterion<T> sc) { return sc.kind == KIND_WILDCARD; }
        @Override protected boolean isPending(int id) { return byEntityType.isPending(id) || byItem.isPending(id); }
    }
}
