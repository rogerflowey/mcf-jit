package com.mcfjit.turbo.advancement;

import com.mcfjit.turbo.TurboConfig;
import com.mcfjit.turbo.TurboStats;
import com.mcfjit.turbo.common.AbstractTriggerIndex;
import com.mcfjit.turbo.common.HolderSetBucket;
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
import java.util.List;
import java.util.Optional;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * Shared inverted index for entity- and item-keyed event triggers:
 * {@code KilledTrigger}, {@code PlayerHurtEntityTrigger}, {@code EntityHurtPlayerTrigger},
 * and {@code PlayerInteractTrigger}, backed by {@link McTriggerIndex} and {@link HolderSetBucket}
 * (ADR-6 &amp; ADR-7).
 */
public final class EntityEventTriggerIndex<T extends SimpleCriterionTrigger.SimpleInstance>
        extends McTriggerIndex<T> {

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
        return new PlayerBucket<>(extractor);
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
        MinecraftServer server = serverOf(player);
        if (!TurboConfig.isAdvancementIndexEnabled(server)) {
            return false;
        }
        PlayerAdvancements pa = player.getAdvancements();
        PlayerBucket<T> bucket = getBucket(pa);
        if (bucket == null || bucket.isEmpty()) {
            return !hasUnindexedVanillaListeners(pa);
        }

        bucket.tryResolvePendingTags();
        List<CriterionTrigger.Listener<T>> candidates = bucket.collectCandidates(entityType, item);
        TurboStats.recordTriggerDispatch(server, triggerName(), bucket.totalCount(), candidates.size());

        if (candidates.isEmpty()) {
            return true;
        }

        Predicate<T> matcher = lazyMatcherFactory.get();
        LootContext[] playerCtxHolder = new LootContext[1];
        TriggerEvalCache[] prevCacheHolder = new TriggerEvalCache[1];
        List<CriterionTrigger.Listener<T>> matched;

        try {
            matched = AbstractTriggerIndex.collectMatches(candidates, listener -> {
                T inst = listener.trigger();
                if (!matcher.test(inst)) {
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
    List<CriterionTrigger.Listener<T>> candidateListenersFor(
            PlayerAdvancements pa,
            @Nullable EntityType<?> entityType,
            @Nullable Item item
    ) {
        PlayerBucket<T> bucket = getBucket(pa);
        if (bucket == null) return List.of();
        bucket.tryResolvePendingTags();
        return bucket.collectCandidates(entityType, item);
    }

    private static final class PlayerBucket<T extends SimpleCriterionTrigger.SimpleInstance>
            extends PlayerBucketBase<CriterionTrigger.Listener<T>> {

        private final Function<T, ExtractedConstraint> extractor;
        final HolderSetBucket<EntityType<?>, CriterionTrigger.Listener<T>> byEntityType =
                HolderSetBucket.identityKeyed();
        final HolderSetBucket<Item, CriterionTrigger.Listener<T>> byItem =
                HolderSetBucket.identityKeyed();

        PlayerBucket(Function<T, ExtractedConstraint> extractor) {
            this.extractor = extractor;
        }

        @Override
        public boolean add(CriterionTrigger.Listener<T> listener) {
            if (byEntityType.contains(listener) || byItem.contains(listener) || wildcardListeners.contains(listener)) {
                return false;
            }
            ExtractedConstraint c = extractor.apply(listener.trigger());
            if (c.entityTypes() != null) {
                var res = byEntityType.add(listener, holderSetValues(c.entityTypes()));
                if (res == HolderSetBucket.AddResult.FALLBACK_WILDCARD) {
                    wildcardListeners.add(listener);
                }
                return res != HolderSetBucket.AddResult.ALREADY_PRESENT;
            }
            if (c.items() != null) {
                var res = byItem.add(listener, holderSetValues(c.items()));
                if (res == HolderSetBucket.AddResult.FALLBACK_WILDCARD) {
                    wildcardListeners.add(listener);
                }
                return res != HolderSetBucket.AddResult.ALREADY_PRESENT;
            }
            return wildcardListeners.add(listener);
        }

        void tryResolvePendingTags() {
            byEntityType.tryResolvePending(wildcardListeners::add);
            byItem.tryResolvePending(wildcardListeners::add);
        }

        @Override
        public boolean remove(CriterionTrigger.Listener<T> listener) {
            return byEntityType.remove(listener) || byItem.remove(listener) || wildcardListeners.remove(listener);
        }

        List<CriterionTrigger.Listener<T>> collectCandidates(@Nullable EntityType<?> entityType, @Nullable Item item) {
            int cap = byEntityType.candidateCount(entityType)
                    + byItem.candidateCount(item)
                    + wildcardListeners.size();
            if (cap == 0) return List.of();
            List<CriterionTrigger.Listener<T>> out = new ArrayList<>(cap);
            byEntityType.collectInto(entityType, out);
            byItem.collectInto(item, out);
            if (!wildcardListeners.isEmpty()) out.addAll(wildcardListeners);
            return out;
        }

        @Override public int totalCount() { return byEntityType.totalCount() + byItem.totalCount() + wildcardListeners.size(); }
        @Override public int indexedCount() { return byEntityType.indexedCount() + byItem.indexedCount(); }
        @Override public int pendingTagCount() { return byEntityType.pendingCount() + byItem.pendingCount(); }

        @Override
        public void clear() {
            byEntityType.clear();
            byItem.clear();
            super.clear();
        }
    }
}
