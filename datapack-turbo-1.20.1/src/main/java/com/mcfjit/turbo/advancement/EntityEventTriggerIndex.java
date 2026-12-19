package com.mcfjit.turbo.advancement;

import com.mcfjit.turbo.TurboConfig;
import com.mcfjit.turbo.TurboStats;
import com.mcfjit.turbo.mixin.AccessorAbstractCriterionTriggerInstance;
import net.minecraft.advancements.CriterionTrigger;
import net.minecraft.advancements.critereon.AbstractCriterionTriggerInstance;
import net.minecraft.advancements.critereon.ContextAwarePredicate;
import net.minecraft.advancements.critereon.EntityPredicate;
import net.minecraft.server.PlayerAdvancements;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.tags.TagKey;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.storage.loot.LootContext;
import org.jetbrains.annotations.Nullable;

import java.util.*;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * Inverted index for entity-event triggers ({@code KilledTrigger}, {@code PlayerHurtEntityTrigger},
 * {@code EntityHurtPlayerTrigger}, {@code PlayerInteractTrigger}) keyed by {@link EntityType},
 * {@link TagKey}{@code <EntityType<?>>}, and optional {@link Item} / {@link TagKey}{@code <Item>}.
 */
public final class EntityEventTriggerIndex<T extends AbstractCriterionTriggerInstance> implements TriggerIndex<T> {

    private static final class Entry<T extends AbstractCriterionTriggerInstance> {
        final CriterionTrigger.Listener<T> listener;
        final PredicateConstraintExtractor.EntityTypeConstraint entityConstraint;
        final PredicateConstraintExtractor.ItemConstraint itemConstraint;
        final boolean wildcard;

        Entry(CriterionTrigger.Listener<T> listener,
              PredicateConstraintExtractor.EntityTypeConstraint entityConstraint,
              PredicateConstraintExtractor.ItemConstraint itemConstraint,
              boolean wildcard) {
            this.listener = listener;
            this.entityConstraint = entityConstraint;
            this.itemConstraint = itemConstraint;
            this.wildcard = wildcard;
        }
    }

    private final class PlayerState {
        final Map<CriterionTrigger.Listener<T>, Entry<T>> all = new HashMap<>();
        final Map<EntityType<?>, List<Entry<T>>> byType = new IdentityHashMap<>();
        final Map<TagKey<EntityType<?>>, List<Entry<T>>> byTypeTag = new HashMap<>();
        final Map<Item, List<Entry<T>>> byItem = new IdentityHashMap<>();
        final Map<TagKey<Item>, List<Entry<T>>> byItemTag = new HashMap<>();
        final List<Entry<T>> wildcards = new ArrayList<>();
        int indexedCount = 0;

        void add(CriterionTrigger.Listener<T> listener) {
            if (all.containsKey(listener)) return;
            T inst = listener.getTriggerInstance();
            PredicateConstraintExtractor.EntityTypeConstraint ec = entityExtractor.apply(inst);
            PredicateConstraintExtractor.ItemConstraint ic =
                    itemExtractor != null ? itemExtractor.apply(inst) : PredicateConstraintExtractor.ItemConstraint.WILDCARD;

            boolean indexed = ec.isIndexed() || !ic.exactItems().isEmpty() || ic.itemTag() != null;
            Entry<T> e = new Entry<>(listener, ec, ic, !indexed);
            all.put(listener, e);
            if (!indexed) {
                wildcards.add(e);
                return;
            }
            indexedCount++;
            if (ec.exactType() != null) {
                byType.computeIfAbsent(ec.exactType(), k -> new ArrayList<>(2)).add(e);
            } else if (ec.typeTag() != null) {
                byTypeTag.computeIfAbsent(ec.typeTag(), k -> new ArrayList<>(2)).add(e);
            } else if (!ic.exactItems().isEmpty()) {
                for (Item item : ic.exactItems()) {
                    byItem.computeIfAbsent(item, k -> new ArrayList<>(2)).add(e);
                }
            } else if (ic.itemTag() != null) {
                byItemTag.computeIfAbsent(ic.itemTag(), k -> new ArrayList<>(2)).add(e);
            }
        }

        void remove(CriterionTrigger.Listener<T> listener) {
            Entry<T> e = all.remove(listener);
            if (e == null) return;
            if (e.wildcard) {
                wildcards.remove(e);
                return;
            }
            indexedCount--;
            if (e.entityConstraint.exactType() != null) {
                removeFromMap(byType, e.entityConstraint.exactType(), e);
            } else if (e.entityConstraint.typeTag() != null) {
                removeFromMap(byTypeTag, e.entityConstraint.typeTag(), e);
            } else if (!e.itemConstraint.exactItems().isEmpty()) {
                for (Item item : e.itemConstraint.exactItems()) removeFromMap(byItem, item, e);
            } else if (e.itemConstraint.itemTag() != null) {
                removeFromMap(byItemTag, e.itemConstraint.itemTag(), e);
            }
        }

        private <K> void removeFromMap(Map<K, List<Entry<T>>> map, K key, Entry<T> e) {
            List<Entry<T>> list = map.get(key);
            if (list != null) {
                list.remove(e);
                if (list.isEmpty()) map.remove(key);
            }
        }
    }

    private final String triggerName;
    private final Function<T, PredicateConstraintExtractor.EntityTypeConstraint> entityExtractor;
    @Nullable
    private final Function<T, PredicateConstraintExtractor.ItemConstraint> itemExtractor;
    private final Map<PlayerAdvancements, PlayerState> players = new IdentityHashMap<>();

    public EntityEventTriggerIndex(
            String triggerName,
            Function<T, PredicateConstraintExtractor.EntityTypeConstraint> entityExtractor,
            @Nullable Function<T, PredicateConstraintExtractor.ItemConstraint> itemExtractor
    ) {
        this.triggerName = triggerName;
        this.entityExtractor = entityExtractor;
        this.itemExtractor = itemExtractor;
    }

    @Override
    public String name() {
        return triggerName;
    }

    @Override
    public void onListenerAdded(PlayerAdvancements pa, CriterionTrigger.Listener<T> listener) {
        players.computeIfAbsent(pa, k -> new PlayerState()).add(listener);
    }

    @Override
    public void onListenerRemoved(PlayerAdvancements pa, CriterionTrigger.Listener<T> listener) {
        PlayerState st = players.get(pa);
        if (st != null) {
            st.remove(listener);
            if (st.all.isEmpty()) players.remove(pa);
        }
    }

    @Override
    public void onPlayerRemoved(PlayerAdvancements pa) {
        players.remove(pa);
    }

    @Override
    public void clear() {
        players.clear();
    }

    public boolean dispatch(
            ServerPlayer player,
            @Nullable EntityType<?> entityType,
            @Nullable ItemStack itemStack,
            Supplier<Predicate<T>> matcherSupplier
    ) {
        if (!TurboConfig.isAdvancementIndexEnabled()) return false;
        PlayerAdvancements pa = player.getAdvancements();
        PlayerState st = players.get(pa);
        if (st == null || st.all.isEmpty()) return true;

        int total = st.all.size();
        Set<Entry<T>> candidates = null;

        if (!st.wildcards.isEmpty()) {
            candidates = Collections.newSetFromMap(new IdentityHashMap<>(st.wildcards.size() + 4));
            candidates.addAll(st.wildcards);
        }
        if (entityType != null) {
            List<Entry<T>> exact = st.byType.get(entityType);
            if (exact != null && !exact.isEmpty()) {
                if (candidates == null) candidates = Collections.newSetFromMap(new IdentityHashMap<>(exact.size() + 4));
                candidates.addAll(exact);
            }
            if (!st.byTypeTag.isEmpty()) {
                for (Map.Entry<TagKey<EntityType<?>>, List<Entry<T>>> e : st.byTypeTag.entrySet()) {
                    if (entityType.is(e.getKey())) {
                        if (candidates == null) candidates = Collections.newSetFromMap(new IdentityHashMap<>(8));
                        candidates.addAll(e.getValue());
                    }
                }
            }
        }
        if (itemStack != null && !itemStack.isEmpty()) {
            List<Entry<T>> itemBucket = st.byItem.get(itemStack.getItem());
            if (itemBucket != null && !itemBucket.isEmpty()) {
                if (candidates == null) candidates = Collections.newSetFromMap(new IdentityHashMap<>(itemBucket.size() + 4));
                candidates.addAll(itemBucket);
            }
            if (!st.byItemTag.isEmpty()) {
                for (Map.Entry<TagKey<Item>, List<Entry<T>>> e : st.byItemTag.entrySet()) {
                    if (itemStack.is(e.getKey())) {
                        if (candidates == null) candidates = Collections.newSetFromMap(new IdentityHashMap<>(8));
                        candidates.addAll(e.getValue());
                    }
                }
            }
        }

        if (candidates == null || candidates.isEmpty()) {
            TurboStats.recordAdvDispatch(total, 0, 0);
            return true;
        }

        Predicate<T> matcher = matcherSupplier.get();
        TriggerEvalCache cache = TriggerEvalCache.enter(player.serverLevel());
        List<CriterionTrigger.Listener<T>> matched = null;
        int evaluated = 0;
        try {
            LootContext playerCtx = null;
            for (Entry<T> entry : candidates) {
                evaluated++;
                T inst = entry.listener.getTriggerInstance();
                if (matcher.test(inst)) {
                    ContextAwarePredicate playerPred = ((AccessorAbstractCriterionTriggerInstance) (Object) inst)
                            .dpturbo$getPlayerPredicate();
                    if (playerPred == ContextAwarePredicate.ANY) {
                        if (matched == null) matched = new ArrayList<>(4);
                        matched.add(entry.listener);
                    } else {
                        if (playerCtx == null) playerCtx = EntityPredicate.createContext(player, player);
                        if (playerPred.matches(playerCtx)) {
                            if (matched == null) matched = new ArrayList<>(4);
                            matched.add(entry.listener);
                        }
                    }
                }
            }
        } finally {
            cache.exit();
        }

        int grants = 0;
        if (matched != null) {
            grants = matched.size();
            for (int i = 0; i < grants; i++) matched.get(i).run(pa);
        }
        TurboStats.recordAdvDispatch(total, evaluated, grants);
        return true;
    }

    @Override
    public IndexCoverageSnapshot snapshot() {
        int total = 0, indexed = 0, wild = 0;
        for (PlayerState st : players.values()) {
            total += st.all.size();
            indexed += st.indexedCount;
            wild += st.wildcards.size();
        }
        return new IndexCoverageSnapshot(triggerName, players.size(), total, indexed, wild, 0, 0);
    }
}
