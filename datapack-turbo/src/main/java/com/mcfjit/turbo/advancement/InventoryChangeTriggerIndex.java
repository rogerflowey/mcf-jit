package com.mcfjit.turbo.advancement;

import com.mcfjit.turbo.TurboConfig;
import com.mcfjit.turbo.TurboStats;
import net.minecraft.advancements.CriterionTrigger;
import net.minecraft.advancements.criterion.ContextAwarePredicate;
import net.minecraft.advancements.criterion.EntityEquipmentPredicate;
import net.minecraft.advancements.criterion.EntityPredicate;
import net.minecraft.advancements.criterion.InventoryChangeTrigger;
import net.minecraft.advancements.criterion.ItemPredicate;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderSet;
import net.minecraft.core.component.DataComponents;
//? if >=1.21.5 {
import net.minecraft.core.component.predicates.DataComponentPredicate;
import net.minecraft.core.component.predicates.DataComponentPredicates;
import net.minecraft.core.component.predicates.EnchantmentsPredicate;
import net.minecraft.core.component.predicates.TrimPredicate;
//? } else {
//import net.minecraft.advancements.criterion.ItemEnchantmentsPredicate;
//import net.minecraft.advancements.criterion.ItemSubPredicate;
//import net.minecraft.advancements.criterion.ItemSubPredicates;
//import net.minecraft.advancements.criterion.ItemTrimPredicate;
//? }
import net.minecraft.resources.Identifier;
import net.minecraft.server.PlayerAdvancements;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.enchantment.ItemEnchantments;
import net.minecraft.world.level.storage.loot.LootContext;
import net.minecraft.world.level.storage.loot.predicates.LootItemCondition;
import net.minecraft.world.level.storage.loot.predicates.LootItemEntityPropertyCondition;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.Collection;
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
 * Inverted index for {@link InventoryChangeTrigger} (5,115 criteria in BACAP alone!).
 * <p>
 * Bucketing rules (100% bit-exact with Vanilla {@code InventoryChangeTrigger.TriggerInstance.matches}):
 * <ul>
 *     <li>Non-ANY {@code slots}, empty {@code items}, or zero-allowing {@code count} bounds
 *         -> {@code wildcardListeners}.</li>
 *     <li>Single-item predicate ({@code items.size() == 1}):
 *         <ul>
 *             <li>Concrete {@code HolderSet<Item>} -> indexed under every {@link Item} in the set
 *                 (with lazy tag resolution if a {@code HolderSet.Named} is not yet bound).</li>
 *             <li>Wildcard item with required non-empty {@code ENCHANTMENTS}, {@code STORED_ENCHANTMENTS},
 *                 or {@code TRIM} component predicate -> dedicated component-gated bucket (skipped in O(1)
 *                 for ordinary unenchanted / untrimmed items!).</li>
 *             <li>Otherwise -> {@code wildcardListeners}.</li>
 *         </ul>
 *     </li>
 *     <li>Multi-item predicate ({@code items.size() > 1}):
 *         <ul>
 *             <li>If {@code player.isPresent()} or any predicate has a bounded {@code max} count,
 *                 zero-allowing {@code min}, or missing/empty {@code items()} -> {@code wildcardListeners}.</li>
 *             <li>Otherwise (no {@code player} predicate, every predicate has concrete non-empty {@code items()}
 *                 with {@code min >= 1} / unbounded {@code max}) -> enqueued in {@code pendingInitialMultiItemScan}
 *                 when added (login / {@code /reload} / {@code revoke}) or when a pending tag resolves,
 *                 evaluated &amp; drained ONCE on the next {@code INVENTORY_CHANGED} trigger, and thereafter
 *                 indexed in {@code byItem} under every item of every predicate.</li>
 *         </ul>
 *     </li>
 * </ul>
 */
public final class InventoryChangeTriggerIndex implements TriggerIndex<InventoryChangeTrigger.TriggerInstance> {

    private final String name;
    private final Map<PlayerAdvancements, PlayerBucket> perPlayer = new IdentityHashMap<>();

    public InventoryChangeTriggerIndex(String name) {
        this.name = name;
    }

    @Override
    public String triggerName() {
        return name;
    }

    @Override
    public void addListener(
            PlayerAdvancements pa,
            CriterionTrigger.Listener<InventoryChangeTrigger.TriggerInstance> listener
    ) {
        PlayerBucket bucket = perPlayer.computeIfAbsent(pa, k -> new PlayerBucket());
        bucket.add(listener);
    }

    @Override
    public void removeListener(
            PlayerAdvancements pa,
            CriterionTrigger.Listener<InventoryChangeTrigger.TriggerInstance> listener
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

    @Override
    public void onAdvancementRevoked(PlayerAdvancements pa, Identifier advancementId) {
        PlayerBucket bucket = perPlayer.get(pa);
        if (bucket != null && !bucket.multiItemListeners.isEmpty()) {
            bucket.pendingInitialMultiItemScan.addAll(bucket.multiItemListeners);
        }
    }

    /**
     * Dispatches {@link InventoryChangeTrigger#trigger(ServerPlayer, Inventory, ItemStack)}
     * using the inverted index.
     *
     * @return {@code true} if handled (cancel Vanilla), {@code false} to fall back to Vanilla.
     */
    public boolean dispatch(
            ServerPlayer player,
            Inventory inventory,
            ItemStack changedStack
    ) {
        if (!TurboConfig.advancementIndexEnabled) {
            return false;
        }
        PlayerAdvancements pa = player.getAdvancements();
        PlayerBucket bucket = perPlayer.get(pa);
        if (bucket == null || bucket.totalCount == 0) {
            return true; // No listeners registered for this player at all!
        }

        bucket.tryResolvePendingTags();

        int equippedMask = bucket.equipmentGatedListeners.isEmpty() ? 0 : computeNonEmptyEquipmentMask(player);
        List<CriterionTrigger.Listener<InventoryChangeTrigger.TriggerInstance>> candidates =
                bucket.collectCandidates(changedStack, equippedMask);

        TurboStats.recordTriggerDispatch(name, bucket.totalCount, candidates.size());

        if (candidates.isEmpty()) {
            return true;
        }

        // Only compute full/empty/occupied inventory scan if at least one candidate has non-ANY slots!
        int full = 0;
        int empty = 0;
        int occupied = 0;
        if (bucket.nonAnySlotsCount > 0) {
            boolean needSlots = false;
            for (int i = 0, n = candidates.size(); i < n; i++) {
                if (!isSlotsAny(candidates.get(i).trigger().slots())) {
                    needSlots = true;
                    break;
                }
            }
            if (needSlots) {
                int size = inventory.getContainerSize();
                for (int i = 0; i < size; i++) {
                    ItemStack slotStack = inventory.getItem(i);
                    if (slotStack.isEmpty()) {
                        empty++;
                    } else {
                        occupied++;
                        if (slotStack.getCount() >= slotStack.getMaxStackSize()) {
                            full++;
                        }
                    }
                }
            }
        }

        LootContext playerContext = null;
        TriggerEvalCache prevCache = null;
        List<CriterionTrigger.Listener<InventoryChangeTrigger.TriggerInstance>> matched = null;

        try {
            for (int i = 0, n = candidates.size(); i < n; i++) {
                CriterionTrigger.Listener<InventoryChangeTrigger.TriggerInstance> listener = candidates.get(i);
                InventoryChangeTrigger.TriggerInstance inst = listener.trigger();
                if (!inst.matches(inventory, changedStack, full, empty, occupied)) {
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
    List<CriterionTrigger.Listener<InventoryChangeTrigger.TriggerInstance>> candidateListenersFor(
            PlayerAdvancements pa,
            ItemStack changedStack
    ) {
        PlayerBucket bucket = perPlayer.get(pa);
        if (bucket == null) return List.of();
        bucket.tryResolvePendingTags();
        return bucket.collectCandidates(changedStack, 0x3F);
    }

    private static int computeNonEmptyEquipmentMask(ServerPlayer player) {
        int mask = 0;
        if (!player.getItemBySlot(EquipmentSlot.HEAD).isEmpty()) mask |= 1;
        if (!player.getItemBySlot(EquipmentSlot.CHEST).isEmpty()) mask |= 2;
        if (!player.getItemBySlot(EquipmentSlot.LEGS).isEmpty()) mask |= 4;
        if (!player.getItemBySlot(EquipmentSlot.FEET).isEmpty()) mask |= 8;
        if (!player.getItemBySlot(EquipmentSlot.MAINHAND).isEmpty()) mask |= 16;
        if (!player.getItemBySlot(EquipmentSlot.OFFHAND).isEmpty()) mask |= 32;
        return mask;
    }

    private static int extractRequiredEquipmentMask(Optional<ContextAwarePredicate> playerPred) {
        if (playerPred.isEmpty()) return 0;
        int mask = 0;
        for (LootItemCondition cond : PredicateDeterminism.flattenConjuncts(playerPred.get())) {
            if (cond instanceof LootItemEntityPropertyCondition epc
                    && epc.entityTarget() == LootContext.EntityTarget.THIS
                    && epc.predicate().isPresent()
                    && epc.predicate().get().equipment().isPresent()) {
                EntityEquipmentPredicate eq = epc.predicate().get().equipment().get();
                if (eq.head().isPresent() && !eq.head().get().test(ItemStack.EMPTY)) mask |= 1;
                if (eq.chest().isPresent() && !eq.chest().get().test(ItemStack.EMPTY)) mask |= 2;
                if (eq.legs().isPresent() && !eq.legs().get().test(ItemStack.EMPTY)) mask |= 4;
                if (eq.feet().isPresent() && !eq.feet().get().test(ItemStack.EMPTY)) mask |= 8;
                if (eq.mainhand().isPresent() && !eq.mainhand().get().test(ItemStack.EMPTY)) mask |= 16;
                if (eq.offhand().isPresent() && !eq.offhand().get().test(ItemStack.EMPTY)) mask |= 32;
            }
        }
        return mask;
    }

    @Override
    public IndexCoverageSnapshot coverageSnapshot() {
        int total = 0;
        int indexed = 0;
        int gated = 0;
        int wildcard = 0;
        int pending = 0;
        for (PlayerBucket b : perPlayer.values()) {
            total += b.totalCount;
            indexed += b.itemIndexedCount;
            gated += b.requiresEnchantments.size()
                    + b.requiresStoredEnchantments.size()
                    + b.requiresTrim.size()
                    + b.equipmentGatedListeners.size();
            wildcard += b.wildcardListeners.size();
            pending += b.pendingTagListeners.size();
        }
        return new IndexCoverageSnapshot(name, perPlayer.size(), total, indexed, 0, gated, wildcard, pending);
    }

    private static boolean isSlotsAny(InventoryChangeTrigger.TriggerInstance.Slots slots) {
        return slots.occupied().isAny() && slots.full().isAny() && slots.empty().isAny();
    }

    private enum BucketKind {
        BY_ITEM,
        PENDING_TAG,
        REQUIRES_ENCHANTMENTS,
        REQUIRES_STORED_ENCHANTMENTS,
        REQUIRES_TRIM,
        EQUIPMENT_GATED,
        WILDCARD
    }

    private static final class EntryRecord {
        BucketKind kind;
        boolean multiItem;
        boolean nonAnySlots;
        int requiredEquipmentMask;
        @Nullable
        List<Item> boundItems;
        @Nullable
        List<HolderSet<Item>> holderSets;
    }

    private static final class PlayerBucket {
        final Map<Item, LinkedHashSet<CriterionTrigger.Listener<InventoryChangeTrigger.TriggerInstance>>> byItem =
                new IdentityHashMap<>();
        final LinkedHashSet<CriterionTrigger.Listener<InventoryChangeTrigger.TriggerInstance>> requiresEnchantments =
                new LinkedHashSet<>();
        final LinkedHashSet<CriterionTrigger.Listener<InventoryChangeTrigger.TriggerInstance>> requiresStoredEnchantments =
                new LinkedHashSet<>();
        final LinkedHashSet<CriterionTrigger.Listener<InventoryChangeTrigger.TriggerInstance>> requiresTrim =
                new LinkedHashSet<>();
        final Map<CriterionTrigger.Listener<InventoryChangeTrigger.TriggerInstance>, Integer> equipmentGatedListeners =
                new java.util.LinkedHashMap<>();
        final LinkedHashSet<CriterionTrigger.Listener<InventoryChangeTrigger.TriggerInstance>> wildcardListeners =
                new LinkedHashSet<>();
        final LinkedHashSet<CriterionTrigger.Listener<InventoryChangeTrigger.TriggerInstance>> pendingTagListeners =
                new LinkedHashSet<>();
        final LinkedHashSet<CriterionTrigger.Listener<InventoryChangeTrigger.TriggerInstance>> multiItemListeners =
                new LinkedHashSet<>();
        final LinkedHashSet<CriterionTrigger.Listener<InventoryChangeTrigger.TriggerInstance>> pendingInitialMultiItemScan =
                new LinkedHashSet<>();

        final Map<CriterionTrigger.Listener<InventoryChangeTrigger.TriggerInstance>, EntryRecord> records =
                new HashMap<>();

        int totalCount;
        int itemIndexedCount;
        int nonAnySlotsCount;

        void add(CriterionTrigger.Listener<InventoryChangeTrigger.TriggerInstance> listener) {
            if (records.containsKey(listener)) {
                return;
            }
            InventoryChangeTrigger.TriggerInstance inst = listener.trigger();
            EntryRecord rec = new EntryRecord();
            rec.nonAnySlots = !isSlotsAny(inst.slots());
            if (rec.nonAnySlots) {
                nonAnySlotsCount++;
            }
            totalCount++;

            List<ItemPredicate> items = inst.items();
            if (rec.nonAnySlots || items.isEmpty()) {
                if (!rec.nonAnySlots && items.isEmpty()) {
                    int eqMask = extractRequiredEquipmentMask(inst.player());
                    if (eqMask != 0) {
                        rec.kind = BucketKind.EQUIPMENT_GATED;
                        rec.requiredEquipmentMask = eqMask;
                        equipmentGatedListeners.put(listener, eqMask);
                        records.put(listener, rec);
                        return;
                    }
                }
                rec.kind = BucketKind.WILDCARD;
                wildcardListeners.add(listener);
                records.put(listener, rec);
                return;
            }

            if (items.size() == 1) {
                ItemPredicate pred = items.get(0);
                if (!pred.count().isAny() && pred.count().matches(0)) {
                    rec.kind = BucketKind.WILDCARD;
                    wildcardListeners.add(listener);
                    records.put(listener, rec);
                    return;
                }
                Optional<HolderSet<Item>> setOpt = pred.items();
                if (setOpt.isPresent()) {
                    HolderSet<Item> set = setOpt.get();
                    rec.holderSets = List.of(set);
                    if (PredicateConstraintExtractor.isHolderSetBound(set)) {
                        bindItems(listener, rec, List.of(set));
                    } else {
                        rec.kind = BucketKind.PENDING_TAG;
                        pendingTagListeners.add(listener);
                    }
                    records.put(listener, rec);
                    return;
                }
                // Wildcard item (items().isEmpty()) — check conservative DataComponent gates!
                BucketKind compGate = classifyComponentGate(pred);
                rec.kind = compGate;
                switch (compGate) {
                    case REQUIRES_ENCHANTMENTS -> requiresEnchantments.add(listener);
                    case REQUIRES_STORED_ENCHANTMENTS -> requiresStoredEnchantments.add(listener);
                    case REQUIRES_TRIM -> requiresTrim.add(listener);
                    default -> wildcardListeners.add(listener);
                }
                records.put(listener, rec);
                return;
            }

            // Multi-item AND (items.size() > 1)
            if (inst.player().isPresent()) {
                // Conservative: player predicate might transition from false -> true on an unrelated item
                rec.kind = BucketKind.WILDCARD;
                wildcardListeners.add(listener);
                records.put(listener, rec);
                return;
            }
            List<HolderSet<Item>> allSets = new ArrayList<>(items.size());
            boolean allBound = true;
            for (ItemPredicate pred : items) {
                var count = pred.count();
                boolean validCount = count.max().isEmpty()
                        && (count.min().isEmpty() || count.min().get() >= 1);
                if (!validCount || pred.items().isEmpty()) {
                    rec.kind = BucketKind.WILDCARD;
                    wildcardListeners.add(listener);
                    records.put(listener, rec);
                    return;
                }
                HolderSet<Item> hs = pred.items().get();
                boolean hsBound = PredicateConstraintExtractor.isHolderSetBound(hs);
                if (hsBound && hs.size() == 0) {
                    rec.kind = BucketKind.WILDCARD;
                    wildcardListeners.add(listener);
                    records.put(listener, rec);
                    return;
                }
                allSets.add(hs);
                if (!hsBound) {
                    allBound = false;
                }
            }
            rec.multiItem = true;
            rec.holderSets = allSets;
            multiItemListeners.add(listener);
            pendingInitialMultiItemScan.add(listener);
            if (allBound) {
                bindItems(listener, rec, allSets);
            } else {
                rec.kind = BucketKind.PENDING_TAG;
                pendingTagListeners.add(listener);
            }
            records.put(listener, rec);
        }

        private void bindItems(
                CriterionTrigger.Listener<InventoryChangeTrigger.TriggerInstance> listener,
                EntryRecord rec,
                List<HolderSet<Item>> sets
        ) {
            rec.kind = BucketKind.BY_ITEM;
            List<Item> resolved = new ArrayList<>(4);
            Set<Item> dedup = Collections.newSetFromMap(new IdentityHashMap<>());
            for (HolderSet<Item> hs : sets) {
                for (Holder<Item> holder : hs) {
                    Item item = holder.value();
                    if (dedup.add(item)) {
                        resolved.add(item);
                        byItem.computeIfAbsent(item, k -> new LinkedHashSet<>()).add(listener);
                    }
                }
            }
            rec.boundItems = resolved;
            itemIndexedCount++;
        }

        void tryResolvePendingTags() {
            if (pendingTagListeners.isEmpty()) return;
            Iterator<CriterionTrigger.Listener<InventoryChangeTrigger.TriggerInstance>> it = pendingTagListeners.iterator();
            while (it.hasNext()) {
                CriterionTrigger.Listener<InventoryChangeTrigger.TriggerInstance> listener = it.next();
                EntryRecord rec = records.get(listener);
                if (rec == null || rec.holderSets == null) {
                    it.remove();
                    continue;
                }
                boolean allBound = true;
                for (HolderSet<Item> hs : rec.holderSets) {
                    if (!PredicateConstraintExtractor.isHolderSetBound(hs)) {
                        allBound = false;
                        break;
                    }
                }
                if (allBound) {
                    it.remove();
                    if (rec.multiItem) {
                        boolean anyEmpty = false;
                        for (HolderSet<Item> hs : rec.holderSets) {
                            if (hs.size() == 0) {
                                anyEmpty = true;
                                break;
                            }
                        }
                        if (anyEmpty) {
                            rec.multiItem = false;
                            multiItemListeners.remove(listener);
                            pendingInitialMultiItemScan.remove(listener);
                            rec.kind = BucketKind.WILDCARD;
                            wildcardListeners.add(listener);
                            continue;
                        }
                        pendingInitialMultiItemScan.add(listener);
                    }
                    bindItems(listener, rec, rec.holderSets);
                }
            }
        }

        void remove(CriterionTrigger.Listener<InventoryChangeTrigger.TriggerInstance> listener) {
            EntryRecord rec = records.remove(listener);
            if (rec == null) return;
            totalCount--;
            if (rec.nonAnySlots) {
                nonAnySlotsCount--;
            }
            if (rec.multiItem) {
                multiItemListeners.remove(listener);
                pendingInitialMultiItemScan.remove(listener);
            }
            switch (rec.kind) {
                case BY_ITEM -> {
                    itemIndexedCount--;
                    if (rec.boundItems != null) {
                        for (Item item : rec.boundItems) {
                            LinkedHashSet<CriterionTrigger.Listener<InventoryChangeTrigger.TriggerInstance>> set = byItem.get(item);
                            if (set != null) {
                                set.remove(listener);
                                if (set.isEmpty()) {
                                    byItem.remove(item);
                                }
                            }
                        }
                    }
                }
                case PENDING_TAG -> pendingTagListeners.remove(listener);
                case REQUIRES_ENCHANTMENTS -> requiresEnchantments.remove(listener);
                case REQUIRES_STORED_ENCHANTMENTS -> requiresStoredEnchantments.remove(listener);
                case REQUIRES_TRIM -> requiresTrim.remove(listener);
                case EQUIPMENT_GATED -> equipmentGatedListeners.remove(listener);
                case WILDCARD -> wildcardListeners.remove(listener);
            }
        }

        List<CriterionTrigger.Listener<InventoryChangeTrigger.TriggerInstance>> collectCandidates(
                ItemStack changedStack,
                int equippedMask
        ) {
            boolean emptyStack = changedStack.isEmpty();

            if (emptyStack) {
                if (!pendingInitialMultiItemScan.isEmpty()) {
                    pendingInitialMultiItemScan.clear();
                }
                int cap = wildcardListeners.size()
                        + pendingTagListeners.size()
                        + multiItemListeners.size()
                        + (equippedMask != 0 ? equipmentGatedListeners.size() : 0);
                if (cap == 0) return List.of();
                List<CriterionTrigger.Listener<InventoryChangeTrigger.TriggerInstance>> out = new ArrayList<>(cap);
                out.addAll(wildcardListeners);
                out.addAll(pendingTagListeners);
                if (equippedMask != 0 && !equipmentGatedListeners.isEmpty()) {
                    for (var e : equipmentGatedListeners.entrySet()) {
                        int req = e.getValue();
                        if ((equippedMask & req) == req) {
                            out.add(e.getKey());
                        }
                    }
                }
                if (!multiItemListeners.isEmpty()) {
                    if (pendingTagListeners.isEmpty()) {
                        out.addAll(multiItemListeners);
                    } else {
                        for (var l : multiItemListeners) {
                            if (!pendingTagListeners.contains(l)) out.add(l);
                        }
                    }
                }
                return out;
            }

            LinkedHashSet<CriterionTrigger.Listener<InventoryChangeTrigger.TriggerInstance>> itemSet =
                    byItem.get(changedStack.getItem());

            boolean checkEnch = !requiresEnchantments.isEmpty()
                    && !changedStack.getOrDefault(DataComponents.ENCHANTMENTS, ItemEnchantments.EMPTY).isEmpty();
            boolean checkStoredEnch = !requiresStoredEnchantments.isEmpty()
                    && !changedStack.getOrDefault(DataComponents.STORED_ENCHANTMENTS, ItemEnchantments.EMPTY).isEmpty();
            boolean checkTrim = !requiresTrim.isEmpty()
                    && changedStack.get(DataComponents.TRIM) != null;

            int cap = (itemSet != null ? itemSet.size() : 0)
                    + (checkEnch ? requiresEnchantments.size() : 0)
                    + (checkStoredEnch ? requiresStoredEnchantments.size() : 0)
                    + (checkTrim ? requiresTrim.size() : 0)
                    + wildcardListeners.size()
                    + pendingTagListeners.size()
                    + (equippedMask != 0 ? equipmentGatedListeners.size() : 0)
                    + pendingInitialMultiItemScan.size();

            if (cap == 0) {
                return List.of();
            }

            List<CriterionTrigger.Listener<InventoryChangeTrigger.TriggerInstance>> out = new ArrayList<>(cap);
            if (itemSet != null) out.addAll(itemSet);
            if (checkEnch) out.addAll(requiresEnchantments);
            if (checkStoredEnch) out.addAll(requiresStoredEnchantments);
            if (checkTrim) out.addAll(requiresTrim);
            if (!wildcardListeners.isEmpty()) out.addAll(wildcardListeners);
            if (!pendingTagListeners.isEmpty()) out.addAll(pendingTagListeners);
            if (equippedMask != 0 && !equipmentGatedListeners.isEmpty()) {
                for (var e : equipmentGatedListeners.entrySet()) {
                    int req = e.getValue();
                    if ((equippedMask & req) == req) {
                        out.add(e.getKey());
                    }
                }
            }
            if (!pendingInitialMultiItemScan.isEmpty()) {
                for (var l : pendingInitialMultiItemScan) {
                    if ((itemSet == null || !itemSet.contains(l)) && !pendingTagListeners.contains(l)) {
                        out.add(l);
                    }
                }
                pendingInitialMultiItemScan.clear();
            }
            return out;
        }

        private static BucketKind classifyComponentGate(ItemPredicate pred) {
            //? if >=1.21.5 {
            Map<DataComponentPredicate.Type<?>, DataComponentPredicate> partial = pred.components().partial();
            if (partial.isEmpty()) {
                return BucketKind.WILDCARD;
            }
            DataComponentPredicate trimPred = partial.get(DataComponentPredicates.ARMOR_TRIM);
            if (trimPred instanceof TrimPredicate) {
                return BucketKind.REQUIRES_TRIM;
            }
            DataComponentPredicate enchPred = partial.get(DataComponentPredicates.ENCHANTMENTS);
            if (enchPred instanceof EnchantmentsPredicate.Enchantments ep
                    && !ep.matches(ItemEnchantments.EMPTY)) {
                return BucketKind.REQUIRES_ENCHANTMENTS;
            }
            DataComponentPredicate storedPred = partial.get(DataComponentPredicates.STORED_ENCHANTMENTS);
            if (storedPred instanceof EnchantmentsPredicate.StoredEnchantments sp
                    && !sp.matches(ItemEnchantments.EMPTY)) {
                return BucketKind.REQUIRES_STORED_ENCHANTMENTS;
            }
            return BucketKind.WILDCARD;
            //? } else {
            //Map<ItemSubPredicate.Type<?>, ItemSubPredicate> subPreds = pred.subPredicates();
            //if (subPreds.isEmpty()) {
            //    return BucketKind.WILDCARD;
            //}
            //ItemSubPredicate trimPred = subPreds.get(ItemSubPredicates.ARMOR_TRIM);
            //if (trimPred instanceof ItemTrimPredicate) {
            //    return BucketKind.REQUIRES_TRIM;
            //}
            //ItemSubPredicate enchPred = subPreds.get(ItemSubPredicates.ENCHANTMENTS);
            //if (enchPred instanceof ItemEnchantmentsPredicate.Enchantments ep
            //        && !ep.matches(ItemStack.EMPTY, ItemEnchantments.EMPTY)) {
            //    return BucketKind.REQUIRES_ENCHANTMENTS;
            //}
            //ItemSubPredicate storedPred = subPreds.get(ItemSubPredicates.STORED_ENCHANTMENTS);
            //if (storedPred instanceof ItemEnchantmentsPredicate.StoredEnchantments sp
            //        && !sp.matches(ItemStack.EMPTY, ItemEnchantments.EMPTY)) {
            //    return BucketKind.REQUIRES_STORED_ENCHANTMENTS;
            //}
            //return BucketKind.WILDCARD;
            //? }
        }
    }
}
