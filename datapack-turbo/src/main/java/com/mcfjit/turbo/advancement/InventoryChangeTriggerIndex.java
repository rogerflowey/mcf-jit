package com.mcfjit.turbo.advancement;

import com.mcfjit.turbo.TurboConfig;
import com.mcfjit.turbo.TurboStats;
import com.mcfjit.turbo.common.AbstractTriggerIndex;
import com.mcfjit.turbo.common.HolderSetBucket;
import com.mcfjit.turbo.mixin.AccessorEnchantmentsPredicate;
import net.minecraft.advancements.CriterionTrigger;
import net.minecraft.advancements.criterion.ContextAwarePredicate;
import net.minecraft.advancements.criterion.EnchantmentPredicate;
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
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.PlayerAdvancements;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.enchantment.ItemEnchantments;
import net.minecraft.world.level.storage.loot.LootContext;
import net.minecraft.world.level.storage.loot.predicates.LootItemCondition;
import net.minecraft.world.level.storage.loot.predicates.LootItemEntityPropertyCondition;
import org.jetbrains.annotations.Nullable;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Inverted index for {@link InventoryChangeTrigger} (5,115 criteria in BACAP alone),
 * backed by {@link McTriggerIndex} and {@link HolderSetBucket} (ADR-6 &amp; ADR-7).
 * <p>
 * Pure static analysis during {@code addListener}: NEVER invokes {@code ItemPredicate.test(EMPTY)}
 * or {@code EnchantmentsPredicate.matches(EMPTY)} at registration time; unbound {@link HolderSet}s
 * conservatively fail closed to pending/wildcard buckets.
 */
public final class InventoryChangeTriggerIndex extends McTriggerIndex<InventoryChangeTrigger.TriggerInstance> {

    private static volatile @Nullable Field enchantmentsListField;

    public InventoryChangeTriggerIndex(String name) {
        super(name);
    }

    @Override
    protected PlayerBucketBase<CriterionTrigger.Listener<InventoryChangeTrigger.TriggerInstance>> createBucket(
            PlayerAdvancements player
    ) {
        return new PlayerBucket();
    }

    @Override
    public void onAdvancementRevoked(PlayerAdvancements pa, net.minecraft.resources.Identifier advancementId) {
        PlayerBucket bucket = getBucket(pa);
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
        MinecraftServer server = serverOf(player);
        if (!TurboConfig.isAdvancementIndexEnabled(server)) {
            return false;
        }
        PlayerAdvancements pa = player.getAdvancements();
        PlayerBucket bucket = getBucket(pa);
        if (bucket == null || bucket.isEmpty()) {
            return !hasUnindexedVanillaListeners(pa);
        }

        bucket.tryResolvePendingTags();

        int equippedMask = bucket.equipmentGatedListeners.isEmpty() ? 0 : computeNonEmptyEquipmentMask(player);
        List<CriterionTrigger.Listener<InventoryChangeTrigger.TriggerInstance>> candidates =
                bucket.collectCandidates(changedStack, equippedMask);

        TurboStats.recordTriggerDispatch(server, triggerName(), bucket.totalCount(), candidates.size());

        if (candidates.isEmpty()) {
            return true;
        }

        // Only compute full/empty/occupied inventory scan if at least one candidate has non-ANY slots
        int full = 0;
        int empty = 0;
        int occupied = 0;
        if (!bucket.nonAnySlotsListeners.isEmpty()) {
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

        final int fFull = full;
        final int fEmpty = empty;
        final int fOccupied = occupied;
        LootContext[] playerCtxHolder = new LootContext[1];
        TriggerEvalCache[] prevCacheHolder = new TriggerEvalCache[1];
        List<CriterionTrigger.Listener<InventoryChangeTrigger.TriggerInstance>> matched;

        try {
            matched = AbstractTriggerIndex.collectMatches(candidates, listener -> {
                InventoryChangeTrigger.TriggerInstance inst = listener.trigger();
                if (!inst.matches(inventory, changedStack, fFull, fEmpty, fOccupied)) {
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
    List<CriterionTrigger.Listener<InventoryChangeTrigger.TriggerInstance>> candidateListenersFor(
            PlayerAdvancements pa,
            ItemStack changedStack
    ) {
        PlayerBucket bucket = getBucket(pa);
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

    /**
     * Pure static extraction of equipment slots that MUST be non-empty for {@code inst} to match.
     * Never calls {@code ItemPredicate.test(ItemStack.EMPTY)} — fails closed to {@code 0} on
     * unbound {@link HolderSet}s or unknown predicates.
     */
    static int extractRequiredEquipmentMask(InventoryChangeTrigger.TriggerInstance inst) {
        if (inst.player().isEmpty()) return 0;
        int mask = 0;
        for (LootItemCondition cond : PredicateDeterminism.flattenConjuncts(inst.player().get())) {
            if (cond instanceof LootItemEntityPropertyCondition epc
                    && epc.entityTarget() == LootContext.EntityTarget.THIS
                    && epc.predicate().isPresent()
                    && epc.predicate().get().equipment().isPresent()) {
                EntityEquipmentPredicate eq = epc.predicate().get().equipment().get();
                if (eq.head().isPresent() && staticallyRejectsEmptyStack(eq.head().get())) mask |= 1;
                if (eq.chest().isPresent() && staticallyRejectsEmptyStack(eq.chest().get())) mask |= 2;
                if (eq.legs().isPresent() && staticallyRejectsEmptyStack(eq.legs().get())) mask |= 4;
                if (eq.feet().isPresent() && staticallyRejectsEmptyStack(eq.feet().get())) mask |= 8;
                if (eq.mainhand().isPresent() && staticallyRejectsEmptyStack(eq.mainhand().get())) mask |= 16;
                if (eq.offhand().isPresent() && staticallyRejectsEmptyStack(eq.offhand().get())) mask |= 32;
            }
        }
        return mask;
    }

    /**
     * Pure static check proving that {@code pred} can NEVER match {@link ItemStack#EMPTY}.
     * Checks {@link HolderSet} boundness statically before inspecting any element; returns
     * {@code false} conservatively whenever any referenced {@link HolderSet} is unbound.
     */
    static boolean staticallyRejectsEmptyStack(ItemPredicate pred) {
        // 1. ItemStack.EMPTY has count == 0
        if (!pred.count().isAny() && !pred.count().matches(0)) {
            return true;
        }
        // 2. ItemStack.EMPTY has item == Items.AIR; check statically if items() is bound and excludes AIR
        if (pred.items().isPresent()) {
            HolderSet<Item> hs = pred.items().get();
            if (!PredicateConstraintExtractor.isHolderSetFullyBound(hs)) {
                return false;
            }
            boolean allowsAir = false;
            for (Holder<Item> h : hs) {
                if (h.value() == Items.AIR) {
                    allowsAir = true;
                    break;
                }
            }
            if (!allowsAir) {
                return true;
            }
        }
        // 3. Static component gates (trim / non-empty bound enchantments)
        return classifyComponentGate(pred) != ComponentGate.NONE;
    }

    /**
     * Pure static check proving that {@code pred} requires at least one enchantment (and therefore
     * rejects {@link ItemEnchantments#EMPTY}), while statically checking that every referenced
     * {@link HolderSet} is fully bound first. Fails closed ({@code false}) if unbound.
     */
    //? if >=1.21.5 {
    static boolean staticallyRequiresNonEmptyEnchantments(EnchantmentsPredicate pred) {
    //? } else {
    //static boolean staticallyRequiresNonEmptyEnchantments(ItemEnchantmentsPredicate pred) {
    //? }
        List<EnchantmentPredicate> list = getEnchantmentPredicates(pred);
        if (list == null || list.isEmpty()) {
            return false;
        }
        for (int i = 0, n = list.size(); i < n; i++) {
            EnchantmentPredicate ep = list.get(i);
            if (ep.enchantments().isPresent()
                    && !PredicateConstraintExtractor.isHolderSetFullyBound(ep.enchantments().get())) {
                return false;
            }
        }
        return true;
    }

    @SuppressWarnings("unchecked")
    @Nullable
    //? if >=1.21.5 {
    private static List<EnchantmentPredicate> getEnchantmentPredicates(EnchantmentsPredicate pred) {
    //? } else {
    //private static List<EnchantmentPredicate> getEnchantmentPredicates(ItemEnchantmentsPredicate pred) {
    //? }
        if ((Object) pred instanceof AccessorEnchantmentsPredicate acc) {
            return acc.dpturbo$getEnchantments();
        }
        try {
            Field f = enchantmentsListField;
            if (f == null) {
                //? if >=1.21.5 {
                f = EnchantmentsPredicate.class.getDeclaredField("enchantments");
                //? } else {
                //f = ItemEnchantmentsPredicate.class.getDeclaredField("enchantments");
                //? }
                f.setAccessible(true);
                enchantmentsListField = f;
            }
            return (List<EnchantmentPredicate>) f.get(pred);
        } catch (ReflectiveOperationException e) {
            return null;
        }
    }

    enum ComponentGate {
        NONE,
        REQUIRES_ENCHANTMENTS,
        REQUIRES_STORED_ENCHANTMENTS,
        REQUIRES_TRIM
    }

    static ComponentGate classifyComponentGate(ItemPredicate pred) {
        //? if >=1.21.5 {
        Map<DataComponentPredicate.Type<?>, DataComponentPredicate> partial = pred.components().partial();
        if (partial.isEmpty()) {
            return ComponentGate.NONE;
        }
        DataComponentPredicate trimPred = partial.get(DataComponentPredicates.ARMOR_TRIM);
        if (trimPred instanceof TrimPredicate) {
            return ComponentGate.REQUIRES_TRIM;
        }
        DataComponentPredicate enchPred = partial.get(DataComponentPredicates.ENCHANTMENTS);
        if (enchPred instanceof EnchantmentsPredicate.Enchantments ep
                && staticallyRequiresNonEmptyEnchantments(ep)) {
            return ComponentGate.REQUIRES_ENCHANTMENTS;
        }
        DataComponentPredicate storedPred = partial.get(DataComponentPredicates.STORED_ENCHANTMENTS);
        if (storedPred instanceof EnchantmentsPredicate.StoredEnchantments sp
                && staticallyRequiresNonEmptyEnchantments(sp)) {
            return ComponentGate.REQUIRES_STORED_ENCHANTMENTS;
        }
        return ComponentGate.NONE;
        //? } else {
        //Map<ItemSubPredicate.Type<?>, ItemSubPredicate> subPreds = pred.subPredicates();
        //if (subPreds.isEmpty()) {
        //    return ComponentGate.NONE;
        //}
        //ItemSubPredicate trimPred = subPreds.get(ItemSubPredicates.ARMOR_TRIM);
        //if (trimPred instanceof ItemTrimPredicate) {
        //    return ComponentGate.REQUIRES_TRIM;
        //}
        //ItemSubPredicate enchPred = subPreds.get(ItemSubPredicates.ENCHANTMENTS);
        //if (enchPred instanceof ItemEnchantmentsPredicate.Enchantments ep
        //        && staticallyRequiresNonEmptyEnchantments(ep)) {
        //    return ComponentGate.REQUIRES_ENCHANTMENTS;
        //}
        //ItemSubPredicate storedPred = subPreds.get(ItemSubPredicates.STORED_ENCHANTMENTS);
        //if (storedPred instanceof ItemEnchantmentsPredicate.StoredEnchantments sp
        //        && staticallyRequiresNonEmptyEnchantments(sp)) {
        //    return ComponentGate.REQUIRES_STORED_ENCHANTMENTS;
        //}
        //return ComponentGate.NONE;
        //? }
    }

    private static boolean isSlotsAny(InventoryChangeTrigger.TriggerInstance.Slots slots) {
        return slots.occupied().isAny() && slots.full().isAny() && slots.empty().isAny();
    }

    private static final class PlayerBucket
            extends PlayerBucketBase<CriterionTrigger.Listener<InventoryChangeTrigger.TriggerInstance>> {

        final HolderSetBucket<Item, CriterionTrigger.Listener<InventoryChangeTrigger.TriggerInstance>> byItem =
                HolderSetBucket.identityKeyed();
        final LinkedHashSet<CriterionTrigger.Listener<InventoryChangeTrigger.TriggerInstance>> requiresEnchantments =
                new LinkedHashSet<>();
        final LinkedHashSet<CriterionTrigger.Listener<InventoryChangeTrigger.TriggerInstance>> requiresStoredEnchantments =
                new LinkedHashSet<>();
        final LinkedHashSet<CriterionTrigger.Listener<InventoryChangeTrigger.TriggerInstance>> requiresTrim =
                new LinkedHashSet<>();
        final Map<CriterionTrigger.Listener<InventoryChangeTrigger.TriggerInstance>, Integer> equipmentGatedListeners =
                new LinkedHashMap<>();
        final LinkedHashSet<CriterionTrigger.Listener<InventoryChangeTrigger.TriggerInstance>> multiItemListeners =
                new LinkedHashSet<>();
        final LinkedHashSet<CriterionTrigger.Listener<InventoryChangeTrigger.TriggerInstance>> pendingInitialMultiItemScan =
                new LinkedHashSet<>();
        final Set<CriterionTrigger.Listener<InventoryChangeTrigger.TriggerInstance>> nonAnySlotsListeners =
                new HashSet<>();
        final Set<CriterionTrigger.Listener<InventoryChangeTrigger.TriggerInstance>> allListeners =
                new HashSet<>();

        @Override
        public boolean add(CriterionTrigger.Listener<InventoryChangeTrigger.TriggerInstance> listener) {
            if (!allListeners.add(listener)) {
                return false;
            }
            InventoryChangeTrigger.TriggerInstance inst = listener.trigger();
            boolean nonAnySlots = !isSlotsAny(inst.slots());
            if (nonAnySlots) {
                nonAnySlotsListeners.add(listener);
            }

            List<ItemPredicate> items = inst.items();
            if (nonAnySlots || items.isEmpty()) {
                if (!nonAnySlots && items.isEmpty()) {
                    int eqMask = extractRequiredEquipmentMask(inst);
                    if (eqMask != 0) {
                        equipmentGatedListeners.put(listener, eqMask);
                        return true;
                    }
                }
                wildcardListeners.add(listener);
                return true;
            }

            if (items.size() == 1) {
                ItemPredicate pred = items.get(0);
                if (!pred.count().isAny() && pred.count().matches(0)) {
                    wildcardListeners.add(listener);
                    return true;
                }
                Optional<HolderSet<Item>> setOpt = pred.items();
                if (setOpt.isPresent()) {
                    var res = byItem.add(listener, holderSetValues(setOpt.get()));
                    if (res == HolderSetBucket.AddResult.FALLBACK_WILDCARD) {
                        wildcardListeners.add(listener);
                    }
                    return true;
                }
                ComponentGate gate = classifyComponentGate(pred);
                switch (gate) {
                    case REQUIRES_ENCHANTMENTS -> requiresEnchantments.add(listener);
                    case REQUIRES_STORED_ENCHANTMENTS -> requiresStoredEnchantments.add(listener);
                    case REQUIRES_TRIM -> requiresTrim.add(listener);
                    case NONE -> wildcardListeners.add(listener);
                }
                return true;
            }

            // Multi-item AND (items.size() > 1)
            if (inst.player().isPresent()) {
                wildcardListeners.add(listener);
                return true;
            }
            List<HolderSet<Item>> allSets = new ArrayList<>(items.size());
            for (ItemPredicate pred : items) {
                var count = pred.count();
                boolean validCount = count.max().isEmpty()
                        && (count.min().isEmpty() || count.min().get() >= 1);
                if (!validCount || pred.items().isEmpty()) {
                    wildcardListeners.add(listener);
                    return true;
                }
                HolderSet<Item> hs = pred.items().get();
                if (PredicateConstraintExtractor.isHolderSetBound(hs) && hs.size() == 0) {
                    wildcardListeners.add(listener);
                    return true;
                }
                allSets.add(hs);
            }
            var res = byItem.add(listener, multiHolderSetValues(allSets, true));
            if (res == HolderSetBucket.AddResult.FALLBACK_WILDCARD) {
                wildcardListeners.add(listener);
            } else {
                multiItemListeners.add(listener);
                pendingInitialMultiItemScan.add(listener);
            }
            return true;
        }

        void tryResolvePendingTags() {
            byItem.tryResolvePending(
                    boundListener -> {
                        if (multiItemListeners.contains(boundListener)) {
                            pendingInitialMultiItemScan.add(boundListener);
                        }
                    },
                    fallbackListener -> {
                        multiItemListeners.remove(fallbackListener);
                        pendingInitialMultiItemScan.remove(fallbackListener);
                        wildcardListeners.add(fallbackListener);
                    }
            );
        }

        @Override
        public boolean remove(CriterionTrigger.Listener<InventoryChangeTrigger.TriggerInstance> listener) {
            if (!allListeners.remove(listener)) {
                return false;
            }
            nonAnySlotsListeners.remove(listener);
            multiItemListeners.remove(listener);
            pendingInitialMultiItemScan.remove(listener);
            byItem.remove(listener);
            requiresEnchantments.remove(listener);
            requiresStoredEnchantments.remove(listener);
            requiresTrim.remove(listener);
            equipmentGatedListeners.remove(listener);
            wildcardListeners.remove(listener);
            return true;
        }

        List<CriterionTrigger.Listener<InventoryChangeTrigger.TriggerInstance>> collectCandidates(
                ItemStack changedStack,
                int equippedMask
        ) {
            LinkedHashSet<CriterionTrigger.Listener<InventoryChangeTrigger.TriggerInstance>> pendingSet =
                    byItem.rawPending();
            boolean emptyStack = changedStack.isEmpty();

            if (emptyStack) {
                if (!pendingInitialMultiItemScan.isEmpty()) {
                    pendingInitialMultiItemScan.clear();
                }
                int cap = wildcardListeners.size()
                        + pendingSet.size()
                        + multiItemListeners.size()
                        + (equippedMask != 0 ? equipmentGatedListeners.size() : 0);
                if (cap == 0) return List.of();
                List<CriterionTrigger.Listener<InventoryChangeTrigger.TriggerInstance>> out = new ArrayList<>(cap);
                out.addAll(wildcardListeners);
                out.addAll(pendingSet);
                if (equippedMask != 0 && !equipmentGatedListeners.isEmpty()) {
                    for (var e : equipmentGatedListeners.entrySet()) {
                        int req = e.getValue();
                        if ((equippedMask & req) == req) {
                            out.add(e.getKey());
                        }
                    }
                }
                if (!multiItemListeners.isEmpty()) {
                    if (pendingSet.isEmpty()) {
                        out.addAll(multiItemListeners);
                    } else {
                        for (var l : multiItemListeners) {
                            if (!pendingSet.contains(l)) out.add(l);
                        }
                    }
                }
                return out;
            }

            LinkedHashSet<CriterionTrigger.Listener<InventoryChangeTrigger.TriggerInstance>> itemSet =
                    byItem.rawBucket(changedStack.getItem());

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
                    + pendingSet.size()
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
            if (!pendingSet.isEmpty()) out.addAll(pendingSet);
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
                    if ((itemSet == null || !itemSet.contains(l)) && !pendingSet.contains(l)) {
                        out.add(l);
                    }
                }
                pendingInitialMultiItemScan.clear();
            }
            return out;
        }

        @Override public int totalCount() { return allListeners.size(); }
        @Override public int indexedCount() { return byItem.indexedCount(); }
        @Override public int gatedCount() {
            return requiresEnchantments.size()
                    + requiresStoredEnchantments.size()
                    + requiresTrim.size()
                    + equipmentGatedListeners.size();
        }
        @Override public int pendingTagCount() { return byItem.pendingCount(); }

        @Override
        public void clear() {
            byItem.clear();
            requiresEnchantments.clear();
            requiresStoredEnchantments.clear();
            requiresTrim.clear();
            equipmentGatedListeners.clear();
            multiItemListeners.clear();
            pendingInitialMultiItemScan.clear();
            nonAnySlotsListeners.clear();
            allListeners.clear();
            super.clear();
        }
    }
}
