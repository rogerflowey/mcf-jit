package com.mcfjit.turbo.advancement;

import com.mcfjit.turbo.TurboConfig;
import com.mcfjit.turbo.TurboStats;
import com.mcfjit.turbo.mixin.AccessorAbstractCriterionTriggerInstance;
import com.mcfjit.turbo.mixin.AccessorInventoryChangeInstance;
import net.minecraft.advancements.CriterionTrigger;
import net.minecraft.advancements.critereon.ContextAwarePredicate;
import net.minecraft.advancements.critereon.EntityPredicate;
import net.minecraft.advancements.critereon.InventoryChangeTrigger;
import net.minecraft.advancements.critereon.ItemPredicate;
import net.minecraft.server.PlayerAdvancements;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.tags.TagKey;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.EnchantedBookItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.alchemy.Potion;
import net.minecraft.world.item.alchemy.PotionUtils;
import net.minecraft.world.item.enchantment.Enchantment;
import net.minecraft.world.item.enchantment.EnchantmentHelper;
import net.minecraft.world.level.storage.loot.LootContext;

import java.util.*;

/**
 * Inverted index for MC 1.20.1 {@link InventoryChangeTrigger}.
 * <p>
 * Indexes listeners by exact {@link Item}, {@link TagKey}{@code <Item>}, {@link Enchantment},
 * stored book {@link Enchantment}, and {@link Potion} (legacy 1.20.1 item NBT predicates).
 * <p>
 * <b>Bit-exact multi-item handling</b>: When an advancement listener requires {@code N > 1}
 * items simultaneously (e.g. "have diamond AND obsidian"), registering it puts it in a
 * one-shot {@code pendingMultiScan} set evaluated on the player's next inventory event (in
 * case the player already held all required items before the listener was registered), and
 * thereafter indexes it under EVERY item/tag/enchant/potion of ALL its predicates so any
 * incremental pickup of the final missing item wakes the listener in O(1)!
 */
public final class InventoryChangeTriggerIndex implements TriggerIndex<InventoryChangeTrigger.TriggerInstance> {

    private static final class Entry {
        final CriterionTrigger.Listener<InventoryChangeTrigger.TriggerInstance> listener;
        final List<PredicateConstraintExtractor.ItemConstraint> constraints;
        final boolean wildcard;
        final boolean multiPredicate;

        Entry(CriterionTrigger.Listener<InventoryChangeTrigger.TriggerInstance> listener,
              List<PredicateConstraintExtractor.ItemConstraint> constraints,
              boolean wildcard,
              boolean multiPredicate) {
            this.listener = listener;
            this.constraints = constraints;
            this.wildcard = wildcard;
            this.multiPredicate = multiPredicate;
        }
    }

    private static final class PlayerState {
        final Map<CriterionTrigger.Listener<InventoryChangeTrigger.TriggerInstance>, Entry> all = new HashMap<>();
        final Map<Item, List<Entry>> byItem = new IdentityHashMap<>();
        final Map<TagKey<Item>, List<Entry>> byTag = new HashMap<>();
        final Map<Enchantment, List<Entry>> byEnchant = new IdentityHashMap<>();
        final Map<Enchantment, List<Entry>> byStoredEnchant = new IdentityHashMap<>();
        final Map<Potion, List<Entry>> byPotion = new IdentityHashMap<>();
        final List<Entry> wildcards = new ArrayList<>();
        final Set<Entry> pendingMultiScan = Collections.newSetFromMap(new IdentityHashMap<>());
        int indexedCount = 0;

        void add(CriterionTrigger.Listener<InventoryChangeTrigger.TriggerInstance> listener) {
            if (all.containsKey(listener)) return;
            InventoryChangeTrigger.TriggerInstance inst = listener.getTriggerInstance();
            AccessorInventoryChangeInstance acc = (AccessorInventoryChangeInstance) (Object) inst;
            ItemPredicate[] preds = acc.dpturbo$getPredicates();
            boolean hasSlotBounds = !acc.dpturbo$getSlotsOccupied().isAny()
                    || !acc.dpturbo$getSlotsFull().isAny()
                    || !acc.dpturbo$getSlotsEmpty().isAny();

            if (preds == null || preds.length == 0 || hasSlotBounds) {
                Entry e = new Entry(listener, List.of(), true, false);
                all.put(listener, e);
                wildcards.add(e);
                return;
            }

            List<PredicateConstraintExtractor.ItemConstraint> constraints = new ArrayList<>(preds.length);
            boolean anyWildcard = false;
            for (ItemPredicate p : preds) {
                PredicateConstraintExtractor.ItemConstraint c = PredicateConstraintExtractor.extractItem(p);
                if (!c.isIndexed()) {
                    anyWildcard = true;
                    break;
                }
                constraints.add(c);
            }

            boolean multi = preds.length > 1;
            Entry e = new Entry(listener, constraints, anyWildcard, multi);
            all.put(listener, e);

            if (anyWildcard) {
                wildcards.add(e);
            } else {
                indexedCount++;
                for (PredicateConstraintExtractor.ItemConstraint c : constraints) {
                    if (!c.exactItems().isEmpty()) {
                        for (Item item : c.exactItems()) {
                            byItem.computeIfAbsent(item, k -> new ArrayList<>(2)).add(e);
                        }
                    } else if (c.itemTag() != null) {
                        byTag.computeIfAbsent(c.itemTag(), k -> new ArrayList<>(2)).add(e);
                    } else if (!c.requiredEnchantments().isEmpty()) {
                        for (Enchantment ench : c.requiredEnchantments()) {
                            byEnchant.computeIfAbsent(ench, k -> new ArrayList<>(2)).add(e);
                        }
                    } else if (!c.requiredStoredEnchantments().isEmpty()) {
                        for (Enchantment ench : c.requiredStoredEnchantments()) {
                            byStoredEnchant.computeIfAbsent(ench, k -> new ArrayList<>(2)).add(e);
                        }
                    } else if (c.requiredPotion() != null) {
                        byPotion.computeIfAbsent(c.requiredPotion(), k -> new ArrayList<>(2)).add(e);
                    }
                }
                if (multi) {
                    pendingMultiScan.add(e);
                }
            }
        }

        void remove(CriterionTrigger.Listener<InventoryChangeTrigger.TriggerInstance> listener) {
            Entry e = all.remove(listener);
            if (e == null) return;
            pendingMultiScan.remove(e);
            if (e.wildcard) {
                wildcards.remove(e);
                return;
            }
            indexedCount--;
            for (PredicateConstraintExtractor.ItemConstraint c : e.constraints) {
                if (!c.exactItems().isEmpty()) {
                    for (Item item : c.exactItems()) removeFromListMap(byItem, item, e);
                } else if (c.itemTag() != null) {
                    removeFromListMap(byTag, c.itemTag(), e);
                } else if (!c.requiredEnchantments().isEmpty()) {
                    for (Enchantment ench : c.requiredEnchantments()) removeFromListMap(byEnchant, ench, e);
                } else if (!c.requiredStoredEnchantments().isEmpty()) {
                    for (Enchantment ench : c.requiredStoredEnchantments()) removeFromListMap(byStoredEnchant, ench, e);
                } else if (c.requiredPotion() != null) {
                    removeFromListMap(byPotion, c.requiredPotion(), e);
                }
            }
        }

        private static <K> void removeFromListMap(Map<K, List<Entry>> map, K key, Entry entry) {
            List<Entry> list = map.get(key);
            if (list != null) {
                list.remove(entry);
                if (list.isEmpty()) map.remove(key);
            }
        }
    }

    private final Map<PlayerAdvancements, PlayerState> players = new IdentityHashMap<>();

    @Override
    public String name() {
        return "inventory_changed";
    }

    @Override
    public void onListenerAdded(PlayerAdvancements pa, CriterionTrigger.Listener<InventoryChangeTrigger.TriggerInstance> listener) {
        players.computeIfAbsent(pa, k -> new PlayerState()).add(listener);
    }

    @Override
    public void onListenerRemoved(PlayerAdvancements pa, CriterionTrigger.Listener<InventoryChangeTrigger.TriggerInstance> listener) {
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

    /**
     * Dispatches {@link InventoryChangeTrigger#trigger(ServerPlayer, Inventory, ItemStack)} in O(1)
     * amortized time with 100% Vanilla MC 1.20.1 parity.
     */
    public boolean dispatch(ServerPlayer player, Inventory inventory, ItemStack changedStack) {
        if (!TurboConfig.isAdvancementIndexEnabled()) return false;
        PlayerAdvancements pa = player.getAdvancements();
        PlayerState st = players.get(pa);
        if (st == null || st.all.isEmpty()) {
            return true; // 0 listeners -> skip full 41-slot inventory count loop completely!
        }

        int totalListeners = st.all.size();
        Set<Entry> candidates = null;

        // 1. One-shot initial scan for newly registered multi-item listeners
        if (!st.pendingMultiScan.isEmpty()) {
            candidates = Collections.newSetFromMap(new IdentityHashMap<>(st.pendingMultiScan.size() + 8));
            candidates.addAll(st.pendingMultiScan);
            st.pendingMultiScan.clear();
        }

        // 2. Wildcards (slot-bounds or unconstrained ItemPredicate)
        if (!st.wildcards.isEmpty()) {
            if (candidates == null) candidates = Collections.newSetFromMap(new IdentityHashMap<>(st.wildcards.size() + 8));
            candidates.addAll(st.wildcards);
        }

        // 3. Event-driven indexed lookups on changedStack
        if (changedStack != null && !changedStack.isEmpty()) {
            Item item = changedStack.getItem();
            List<Entry> exactList = st.byItem.get(item);
            if (exactList != null && !exactList.isEmpty()) {
                if (candidates == null) candidates = Collections.newSetFromMap(new IdentityHashMap<>(exactList.size() + 4));
                candidates.addAll(exactList);
            }
            if (!st.byTag.isEmpty()) {
                for (Map.Entry<TagKey<Item>, List<Entry>> e : st.byTag.entrySet()) {
                    if (changedStack.is(e.getKey())) {
                        if (candidates == null) candidates = Collections.newSetFromMap(new IdentityHashMap<>(8));
                        candidates.addAll(e.getValue());
                    }
                }
            }
            if (!st.byEnchant.isEmpty() && changedStack.isEnchanted()) {
                Map<Enchantment, Integer> enchants = EnchantmentHelper.getEnchantments(changedStack);
                for (Enchantment ench : enchants.keySet()) {
                    List<Entry> el = st.byEnchant.get(ench);
                    if (el != null && !el.isEmpty()) {
                        if (candidates == null) candidates = Collections.newSetFromMap(new IdentityHashMap<>(8));
                        candidates.addAll(el);
                    }
                }
            }
            if (!st.byStoredEnchant.isEmpty() && !EnchantedBookItem.getEnchantments(changedStack).isEmpty()) {
                Map<Enchantment, Integer> stored = EnchantmentHelper.deserializeEnchantments(
                        EnchantedBookItem.getEnchantments(changedStack));
                for (Enchantment ench : stored.keySet()) {
                    List<Entry> el = st.byStoredEnchant.get(ench);
                    if (el != null && !el.isEmpty()) {
                        if (candidates == null) candidates = Collections.newSetFromMap(new IdentityHashMap<>(8));
                        candidates.addAll(el);
                    }
                }
            }
            if (!st.byPotion.isEmpty()) {
                Potion pot = PotionUtils.getPotion(changedStack);
                List<Entry> pl = st.byPotion.get(pot);
                if (pl != null && !pl.isEmpty()) {
                    if (candidates == null) candidates = Collections.newSetFromMap(new IdentityHashMap<>(8));
                    candidates.addAll(pl);
                }
            }
        }

        if (candidates == null || candidates.isEmpty()) {
            TurboStats.recordAdvDispatch(totalListeners, 0, 0);
            return true;
        }

        // Compute slot counts lazily ONLY when at least one candidate exists!
        int full = 0;
        int empty = 0;
        int occupied = 0;
        int containerSize = inventory.getContainerSize();
        for (int i = 0; i < containerSize; i++) {
            ItemStack s = inventory.getItem(i);
            if (s.isEmpty()) {
                empty++;
            } else {
                occupied++;
                if (s.getCount() >= s.getMaxStackSize()) {
                    full++;
                }
            }
        }

        TriggerEvalCache cache = TriggerEvalCache.enter(player.serverLevel());
        List<CriterionTrigger.Listener<InventoryChangeTrigger.TriggerInstance>> matched = null;
        int evaluated = 0;
        try {
            LootContext playerCtx = null;
            for (Entry entry : candidates) {
                evaluated++;
                InventoryChangeTrigger.TriggerInstance inst = entry.listener.getTriggerInstance();
                if (inst.matches(inventory, changedStack, full, empty, occupied)) {
                    ContextAwarePredicate playerPred = ((AccessorAbstractCriterionTriggerInstance) (Object) inst)
                            .dpturbo$getPlayerPredicate();
                    if (playerPred == ContextAwarePredicate.ANY) {
                        if (matched == null) matched = new ArrayList<>(4);
                        matched.add(entry.listener);
                    } else {
                        if (playerCtx == null) {
                            playerCtx = EntityPredicate.createContext(player, player);
                        }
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
            for (int i = 0; i < grants; i++) {
                matched.get(i).run(pa);
            }
        }
        TurboStats.recordAdvDispatch(totalListeners, evaluated, grants);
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
