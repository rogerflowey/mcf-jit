package com.mcfjit.turbo.advancement;

import com.mcfjit.turbo.TurboConfig;
import com.mcfjit.turbo.TurboStats;
import com.mcfjit.turbo.mixin.AccessorAbstractCriterionTriggerInstance;
import com.mcfjit.turbo.mixin.AccessorConsumeItemInstance;
import net.minecraft.advancements.CriterionTrigger;
import net.minecraft.advancements.critereon.ConsumeItemTrigger;
import net.minecraft.advancements.critereon.ContextAwarePredicate;
import net.minecraft.advancements.critereon.EntityPredicate;
import net.minecraft.advancements.critereon.ItemPredicate;
import net.minecraft.server.PlayerAdvancements;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.tags.TagKey;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.alchemy.Potion;
import net.minecraft.world.item.alchemy.PotionUtils;
import net.minecraft.world.level.storage.loot.LootContext;

import java.util.*;

/**
 * Inverted index for MC 1.20.1 {@link ConsumeItemTrigger} keyed by {@link Item},
 * {@link TagKey}{@code <Item>}, and {@link Potion}.
 */
public final class ConsumeItemTriggerIndex implements TriggerIndex<ConsumeItemTrigger.TriggerInstance> {

    private static final class Entry {
        final CriterionTrigger.Listener<ConsumeItemTrigger.TriggerInstance> listener;
        final PredicateConstraintExtractor.ItemConstraint constraint;
        final boolean wildcard;

        Entry(CriterionTrigger.Listener<ConsumeItemTrigger.TriggerInstance> listener,
              PredicateConstraintExtractor.ItemConstraint constraint,
              boolean wildcard) {
            this.listener = listener;
            this.constraint = constraint;
            this.wildcard = wildcard;
        }
    }

    private static final class PlayerState {
        final Map<CriterionTrigger.Listener<ConsumeItemTrigger.TriggerInstance>, Entry> all = new HashMap<>();
        final Map<Item, List<Entry>> byItem = new IdentityHashMap<>();
        final Map<TagKey<Item>, List<Entry>> byTag = new HashMap<>();
        final Map<Potion, List<Entry>> byPotion = new IdentityHashMap<>();
        final List<Entry> wildcards = new ArrayList<>();
        int indexedCount = 0;

        void add(CriterionTrigger.Listener<ConsumeItemTrigger.TriggerInstance> listener) {
            if (all.containsKey(listener)) return;
            ItemPredicate pred = ((AccessorConsumeItemInstance) (Object) listener.getTriggerInstance()).dpturbo$getItem();
            PredicateConstraintExtractor.ItemConstraint c = PredicateConstraintExtractor.extractItem(pred);
            boolean indexed = !c.exactItems().isEmpty() || c.itemTag() != null || c.requiredPotion() != null;

            Entry e = new Entry(listener, c, !indexed);
            all.put(listener, e);
            if (!indexed) {
                wildcards.add(e);
                return;
            }
            indexedCount++;
            if (!c.exactItems().isEmpty()) {
                for (Item item : c.exactItems()) byItem.computeIfAbsent(item, k -> new ArrayList<>(2)).add(e);
            } else if (c.itemTag() != null) {
                byTag.computeIfAbsent(c.itemTag(), k -> new ArrayList<>(2)).add(e);
            } else if (c.requiredPotion() != null) {
                byPotion.computeIfAbsent(c.requiredPotion(), k -> new ArrayList<>(2)).add(e);
            }
        }

        void remove(CriterionTrigger.Listener<ConsumeItemTrigger.TriggerInstance> listener) {
            Entry e = all.remove(listener);
            if (e == null) return;
            if (e.wildcard) {
                wildcards.remove(e);
                return;
            }
            indexedCount--;
            PredicateConstraintExtractor.ItemConstraint c = e.constraint;
            if (!c.exactItems().isEmpty()) {
                for (Item item : c.exactItems()) removeFromMap(byItem, item, e);
            } else if (c.itemTag() != null) {
                removeFromMap(byTag, c.itemTag(), e);
            } else if (c.requiredPotion() != null) {
                removeFromMap(byPotion, c.requiredPotion(), e);
            }
        }

        private static <K> void removeFromMap(Map<K, List<Entry>> map, K key, Entry e) {
            List<Entry> list = map.get(key);
            if (list != null) {
                list.remove(e);
                if (list.isEmpty()) map.remove(key);
            }
        }
    }

    private final Map<PlayerAdvancements, PlayerState> players = new IdentityHashMap<>();

    @Override
    public String name() {
        return "consume_item";
    }

    @Override
    public void onListenerAdded(PlayerAdvancements pa, CriterionTrigger.Listener<ConsumeItemTrigger.TriggerInstance> listener) {
        players.computeIfAbsent(pa, k -> new PlayerState()).add(listener);
    }

    @Override
    public void onListenerRemoved(PlayerAdvancements pa, CriterionTrigger.Listener<ConsumeItemTrigger.TriggerInstance> listener) {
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

    public boolean dispatch(ServerPlayer player, ItemStack stack) {
        if (!TurboConfig.isAdvancementIndexEnabled()) return false;
        PlayerAdvancements pa = player.getAdvancements();
        PlayerState st = players.get(pa);
        if (st == null || st.all.isEmpty()) return true;

        int total = st.all.size();
        Set<Entry> candidates = null;

        if (!st.wildcards.isEmpty()) {
            candidates = Collections.newSetFromMap(new IdentityHashMap<>(st.wildcards.size() + 4));
            candidates.addAll(st.wildcards);
        }
        if (stack != null && !stack.isEmpty()) {
            List<Entry> exact = st.byItem.get(stack.getItem());
            if (exact != null && !exact.isEmpty()) {
                if (candidates == null) candidates = Collections.newSetFromMap(new IdentityHashMap<>(exact.size() + 4));
                candidates.addAll(exact);
            }
            if (!st.byTag.isEmpty()) {
                for (Map.Entry<TagKey<Item>, List<Entry>> e : st.byTag.entrySet()) {
                    if (stack.is(e.getKey())) {
                        if (candidates == null) candidates = Collections.newSetFromMap(new IdentityHashMap<>(8));
                        candidates.addAll(e.getValue());
                    }
                }
            }
            if (!st.byPotion.isEmpty()) {
                Potion p = PotionUtils.getPotion(stack);
                List<Entry> pb = st.byPotion.get(p);
                if (pb != null && !pb.isEmpty()) {
                    if (candidates == null) candidates = Collections.newSetFromMap(new IdentityHashMap<>(8));
                    candidates.addAll(pb);
                }
            }
        }

        if (candidates == null || candidates.isEmpty()) {
            TurboStats.recordAdvDispatch(total, 0, 0);
            return true;
        }

        TriggerEvalCache cache = TriggerEvalCache.enter(player.serverLevel());
        List<CriterionTrigger.Listener<ConsumeItemTrigger.TriggerInstance>> matched = null;
        int evaluated = 0;
        try {
            LootContext playerCtx = null;
            for (Entry entry : candidates) {
                evaluated++;
                ConsumeItemTrigger.TriggerInstance inst = entry.listener.getTriggerInstance();
                if (inst.matches(stack)) {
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
        return new IndexCoverageSnapshot(name(), players.size(), total, indexed, wild, 0, 0);
    }
}
