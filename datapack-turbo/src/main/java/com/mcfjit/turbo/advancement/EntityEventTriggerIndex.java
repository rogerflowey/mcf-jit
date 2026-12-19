package com.mcfjit.turbo.advancement;

import com.mcfjit.turbo.TurboConfig;
import com.mcfjit.turbo.TurboStats;
import net.minecraft.advancements.CriterionTrigger;
import net.minecraft.advancements.criterion.ContextAwarePredicate;
import net.minecraft.advancements.criterion.EntityPredicate;
import net.minecraft.advancements.criterion.SimpleCriterionTrigger;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderSet;
import net.minecraft.server.PlayerAdvancements;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.item.Item;
import net.minecraft.world.level.storage.loot.LootContext;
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
import java.util.function.Function;
import java.util.function.Predicate;

/**
 * Shared inverted index for entity- and item-keyed event triggers:
 * {@code KilledTrigger}, {@code PlayerHurtEntityTrigger}, {@code EntityHurtPlayerTrigger},
 * and {@code PlayerInteractTrigger}.
 * <p>
 * Each listener is placed in at most one disjoint bucket ({@code byEntityType}, {@code byItem},
 * pending tag queue, or {@code wildcardListeners}) so there are zero duplicate evaluations.
 */
public final class EntityEventTriggerIndex<T extends SimpleCriterionTrigger.SimpleInstance> implements TriggerIndex<T> {

    public record ExtractedConstraint(
            @Nullable HolderSet<EntityType<?>> entityTypes,
            @Nullable HolderSet<Item> items
    ) {
        public static final ExtractedConstraint NONE = new ExtractedConstraint(null, null);
    }

    private final String name;
    private final Function<T, ExtractedConstraint> extractor;
    private final Map<PlayerAdvancements, PlayerBucket<T>> perPlayer = new IdentityHashMap<>();

    public EntityEventTriggerIndex(String name, Function<T, ExtractedConstraint> extractor) {
        this.name = name;
        this.extractor = extractor;
    }

    @Override
    public String triggerName() {
        return name;
    }

    @Override
    public void addListener(PlayerAdvancements pa, CriterionTrigger.Listener<T> listener) {
        perPlayer.computeIfAbsent(pa, k -> new PlayerBucket<>()).add(listener, extractor.apply(listener.trigger()));
    }

    @Override
    public void removeListener(PlayerAdvancements pa, CriterionTrigger.Listener<T> listener) {
        PlayerBucket<T> bucket = perPlayer.get(pa);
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

    /**
     * Dispatches the trigger using {@code entityType} and optional {@code item}.
     *
     * @param lazyMatcherFactory lazily supplies the instance predicate ONLY if at least one candidate exists
     *                           (avoiding unnecessary {@code LootContext} creation when 0 listeners match!).
     */
    public boolean dispatch(
            ServerPlayer player,
            @Nullable EntityType<?> entityType,
            @Nullable Item item,
            java.util.function.Supplier<Predicate<T>> lazyMatcherFactory
    ) {
        if (!TurboConfig.advancementIndexEnabled) {
            return false;
        }
        PlayerAdvancements pa = player.getAdvancements();
        PlayerBucket<T> bucket = perPlayer.get(pa);
        if (bucket == null || bucket.totalCount == 0) {
            return true;
        }

        bucket.tryResolvePendingTags();
        List<CriterionTrigger.Listener<T>> candidates = bucket.collectCandidates(entityType, item);
        TurboStats.recordTriggerDispatch(name, bucket.totalCount, candidates.size());

        if (candidates.isEmpty()) {
            return true;
        }

        Predicate<T> matcher = lazyMatcherFactory.get();
        LootContext playerContext = null;
        TriggerEvalCache prevCache = null;
        List<CriterionTrigger.Listener<T>> matched = null;

        try {
            for (int i = 0, n = candidates.size(); i < n; i++) {
                CriterionTrigger.Listener<T> listener = candidates.get(i);
                T inst = listener.trigger();
                if (!matcher.test(inst)) {
                    continue;
                }
                Optional<ContextAwarePredicate> playerPred = inst.player();
                if (playerPred.isPresent()) {
                    if (playerContext == null) {
                        playerContext = EntityPredicate.createContext(player, player);
                        //? if >=1.21.5 {
                        prevCache = TriggerEvalCache.open(player.level(), playerContext);
                        //? } else {
                        //prevCache = TriggerEvalCache.open(player.serverLevel(), playerContext);
                        //? }
                    }
                    if (!playerPred.get().matches(playerContext)) {
                        continue;
                    }
                }
                if (matched == null) {
                    matched = new ArrayList<>(2);
                }
                matched.add(listener);
            }
        } finally {
            if (playerContext != null) {
                TriggerEvalCache.close(prevCache);
            }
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
    List<CriterionTrigger.Listener<T>> candidateListenersFor(
            PlayerAdvancements pa,
            @Nullable EntityType<?> entityType,
            @Nullable Item item
    ) {
        PlayerBucket<T> bucket = perPlayer.get(pa);
        if (bucket == null) return List.of();
        bucket.tryResolvePendingTags();
        return bucket.collectCandidates(entityType, item);
    }

    @Override
    public IndexCoverageSnapshot coverageSnapshot() {
        int total = 0;
        int indexed = 0;
        int wildcard = 0;
        int pending = 0;
        for (PlayerBucket<T> b : perPlayer.values()) {
            total += b.totalCount;
            indexed += b.indexedCount;
            wildcard += b.wildcardListeners.size();
            pending += b.pendingEntityTags.size() + b.pendingItemTags.size();
        }
        return new IndexCoverageSnapshot(name, perPlayer.size(), total, indexed, 0, 0, wildcard, pending);
    }

    private enum Kind { BY_ENTITY_TYPE, BY_ITEM, PENDING_ENTITY_TAG, PENDING_ITEM_TAG, WILDCARD }

    private static final class RecordEntry {
        Kind kind;
        @Nullable HolderSet<EntityType<?>> entitySet;
        @Nullable HolderSet<Item> itemSet;
        @Nullable List<EntityType<?>> boundTypes;
        @Nullable List<Item> boundItems;
    }

    private static final class PlayerBucket<T extends SimpleCriterionTrigger.SimpleInstance> {
        final Map<EntityType<?>, LinkedHashSet<CriterionTrigger.Listener<T>>> byEntityType = new IdentityHashMap<>();
        final Map<Item, LinkedHashSet<CriterionTrigger.Listener<T>>> byItem = new IdentityHashMap<>();
        final LinkedHashSet<CriterionTrigger.Listener<T>> pendingEntityTags = new LinkedHashSet<>();
        final LinkedHashSet<CriterionTrigger.Listener<T>> pendingItemTags = new LinkedHashSet<>();
        final LinkedHashSet<CriterionTrigger.Listener<T>> wildcardListeners = new LinkedHashSet<>();
        final Map<CriterionTrigger.Listener<T>, RecordEntry> records = new HashMap<>();

        int totalCount;
        int indexedCount;

        void add(CriterionTrigger.Listener<T> listener, ExtractedConstraint c) {
            if (records.containsKey(listener)) return;
            RecordEntry rec = new RecordEntry();
            totalCount++;

            if (c.entityTypes() != null) {
                rec.entitySet = c.entityTypes();
                if (PredicateConstraintExtractor.isHolderSetBound(rec.entitySet)) {
                    bindTypes(listener, rec, rec.entitySet);
                } else {
                    rec.kind = Kind.PENDING_ENTITY_TAG;
                    pendingEntityTags.add(listener);
                }
            } else if (c.items() != null) {
                rec.itemSet = c.items();
                if (PredicateConstraintExtractor.isHolderSetBound(rec.itemSet)) {
                    bindItems(listener, rec, rec.itemSet);
                } else {
                    rec.kind = Kind.PENDING_ITEM_TAG;
                    pendingItemTags.add(listener);
                }
            } else {
                rec.kind = Kind.WILDCARD;
                wildcardListeners.add(listener);
            }
            records.put(listener, rec);
        }

        private void bindTypes(CriterionTrigger.Listener<T> listener, RecordEntry rec, HolderSet<EntityType<?>> hs) {
            rec.kind = Kind.BY_ENTITY_TYPE;
            List<EntityType<?>> list = new ArrayList<>(4);
            Set<EntityType<?>> dedup = Collections.newSetFromMap(new IdentityHashMap<>());
            for (Holder<EntityType<?>> h : hs) {
                EntityType<?> et = h.value();
                if (dedup.add(et)) {
                    list.add(et);
                    byEntityType.computeIfAbsent(et, k -> new LinkedHashSet<>()).add(listener);
                }
            }
            rec.boundTypes = list;
            indexedCount++;
        }

        private void bindItems(CriterionTrigger.Listener<T> listener, RecordEntry rec, HolderSet<Item> hs) {
            rec.kind = Kind.BY_ITEM;
            List<Item> list = new ArrayList<>(4);
            Set<Item> dedup = Collections.newSetFromMap(new IdentityHashMap<>());
            for (Holder<Item> h : hs) {
                Item it = h.value();
                if (dedup.add(it)) {
                    list.add(it);
                    byItem.computeIfAbsent(it, k -> new LinkedHashSet<>()).add(listener);
                }
            }
            rec.boundItems = list;
            indexedCount++;
        }

        void tryResolvePendingTags() {
            if (!pendingEntityTags.isEmpty()) {
                Iterator<CriterionTrigger.Listener<T>> it = pendingEntityTags.iterator();
                while (it.hasNext()) {
                    CriterionTrigger.Listener<T> l = it.next();
                    RecordEntry rec = records.get(l);
                    if (rec == null || rec.entitySet == null) {
                        it.remove();
                    } else if (PredicateConstraintExtractor.isHolderSetBound(rec.entitySet)) {
                        it.remove();
                        bindTypes(l, rec, rec.entitySet);
                    }
                }
            }
            if (!pendingItemTags.isEmpty()) {
                Iterator<CriterionTrigger.Listener<T>> it = pendingItemTags.iterator();
                while (it.hasNext()) {
                    CriterionTrigger.Listener<T> l = it.next();
                    RecordEntry rec = records.get(l);
                    if (rec == null || rec.itemSet == null) {
                        it.remove();
                    } else if (PredicateConstraintExtractor.isHolderSetBound(rec.itemSet)) {
                        it.remove();
                        bindItems(l, rec, rec.itemSet);
                    }
                }
            }
        }

        void remove(CriterionTrigger.Listener<T> listener) {
            RecordEntry rec = records.remove(listener);
            if (rec == null) return;
            totalCount--;
            switch (rec.kind) {
                case BY_ENTITY_TYPE -> {
                    indexedCount--;
                    if (rec.boundTypes != null) {
                        for (EntityType<?> et : rec.boundTypes) {
                            LinkedHashSet<CriterionTrigger.Listener<T>> set = byEntityType.get(et);
                            if (set != null) {
                                set.remove(listener);
                                if (set.isEmpty()) byEntityType.remove(et);
                            }
                        }
                    }
                }
                case BY_ITEM -> {
                    indexedCount--;
                    if (rec.boundItems != null) {
                        for (Item it : rec.boundItems) {
                            LinkedHashSet<CriterionTrigger.Listener<T>> set = byItem.get(it);
                            if (set != null) {
                                set.remove(listener);
                                if (set.isEmpty()) byItem.remove(it);
                            }
                        }
                    }
                }
                case PENDING_ENTITY_TAG -> pendingEntityTags.remove(listener);
                case PENDING_ITEM_TAG -> pendingItemTags.remove(listener);
                case WILDCARD -> wildcardListeners.remove(listener);
            }
        }

        List<CriterionTrigger.Listener<T>> collectCandidates(@Nullable EntityType<?> entityType, @Nullable Item item) {
            LinkedHashSet<CriterionTrigger.Listener<T>> typeSet = (entityType != null) ? byEntityType.get(entityType) : null;
            LinkedHashSet<CriterionTrigger.Listener<T>> itemSet = (item != null) ? byItem.get(item) : null;
            int cap = (typeSet != null ? typeSet.size() : 0)
                    + (itemSet != null ? itemSet.size() : 0)
                    + pendingEntityTags.size()
                    + pendingItemTags.size()
                    + wildcardListeners.size();
            if (cap == 0) return List.of();
            List<CriterionTrigger.Listener<T>> out = new ArrayList<>(cap);
            if (typeSet != null) out.addAll(typeSet);
            if (itemSet != null) out.addAll(itemSet);
            if (!pendingEntityTags.isEmpty()) out.addAll(pendingEntityTags);
            if (!pendingItemTags.isEmpty()) out.addAll(pendingItemTags);
            if (!wildcardListeners.isEmpty()) out.addAll(wildcardListeners);
            return out;
        }
    }
}
