package com.mcfjit.turbo.advancement;

import com.mcfjit.turbo.TurboConfig;
import com.mcfjit.turbo.TurboStats;
import com.mcfjit.turbo.common.DenseIdList;
import com.mcfjit.turbo.common.HolderSetBucket;
import com.mcfjit.turbo.common.SharedCriterionRegistry;
import com.mcfjit.turbo.common.SharedHolderSetIndex;
//? if >=1.20.5 {
import com.mcfjit.turbo.mixin.AccessorEnchantmentsPredicate;
//? }
import net.minecraft.advancements.CriterionTrigger;
import net.minecraft.advancements.criterion.ContextAwarePredicate;
import net.minecraft.advancements.criterion.EnchantmentPredicate;
import net.minecraft.advancements.criterion.EntityEquipmentPredicate;
import net.minecraft.advancements.criterion.EntityPredicate;
import net.minecraft.advancements.criterion.InventoryChangeTrigger;
import net.minecraft.advancements.criterion.ItemPredicate;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderSet;
//? if >=1.20.5 {
import net.minecraft.core.component.DataComponents;
//? }
//? if >=1.21.5 {
import net.minecraft.core.component.predicates.DataComponentPredicate;
import net.minecraft.core.component.predicates.DataComponentPredicates;
import net.minecraft.core.component.predicates.EnchantmentsPredicate;
import net.minecraft.core.component.predicates.TrimPredicate;
//? } else if >=1.20.5 {
//import net.minecraft.advancements.criterion.ItemEnchantmentsPredicate;
//import net.minecraft.advancements.criterion.ItemSubPredicate;
//import net.minecraft.advancements.criterion.ItemSubPredicates;
//import net.minecraft.advancements.criterion.ItemTrimPredicate;
//? } else {
//import net.minecraft.world.item.EnchantedBookItem;
//? }
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.PlayerAdvancements;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
//? if >=1.20.5 {
import net.minecraft.world.item.enchantment.ItemEnchantments;
//? }
import net.minecraft.world.level.storage.loot.LootContext;
import net.minecraft.world.level.storage.loot.predicates.LootItemCondition;
import net.minecraft.world.level.storage.loot.predicates.LootItemEntityPropertyCondition;
import org.jetbrains.annotations.Nullable;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Server-shared inverted index for {@link InventoryChangeTrigger} (5,115 criteria in BACAP alone),
 * combining Battle D3 (shared static analysis &amp; {@link SharedHolderSetIndex} + lightweight
 * per-player {@link BitSet}) with Battle D1 (zero-alloc in-place bucket evaluation, primitive
 * equipment bitmasks, lazy slot scan, and zero-CAS ordinal stats).
 * <p>
 * Pure static analysis during {@code addListener}: NEVER invokes {@code ItemPredicate.test(EMPTY)}
 * or {@code EnchantmentsPredicate.matches(EMPTY)} at registration time; unbound {@link HolderSet}s
 * conservatively fail closed to pending/wildcard buckets.
 */
public final class InventoryChangeTriggerIndex extends McTriggerIndex<InventoryChangeTrigger.TriggerInstance> {

    private static final byte KIND_BY_ITEM = 1;
    private static final byte KIND_ENCHANTMENTS = 2;
    private static final byte KIND_STORED_ENCHANTMENTS = 3;
    private static final byte KIND_TRIM = 4;
    private static final byte KIND_EQUIPMENT = 5;
    private static final byte KIND_WILDCARD = 6;
    private static final byte KIND_MULTI_ITEM = 7;

    private static volatile @Nullable Field enchantmentsListField;

    public InventoryChangeTriggerIndex(String name) {
        super(name);
    }

    @Override
    protected PlayerBucketBase<CriterionTrigger.Listener<InventoryChangeTrigger.TriggerInstance>> createBucket(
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

    private void tryResolveSharedPendingTags(SharedState shared) {
        if (!shared.hasPending()) {
            return;
        }
        shared.tryResolvePending(
                fallbackMultiId -> forEachTrackedBucket((PlayerBucket b) -> {
                    if (b.shared == shared && b.activeCriteria.get(fallbackMultiId)) {
                        if (b.activeMultiItemCount > 0) {
                            b.activeMultiItemCount--;
                        }
                    }
                })
        );
    }

    /**
     * Dispatches {@link InventoryChangeTrigger#trigger(ServerPlayer, Inventory, ItemStack)}
     * using the server-shared inverted index and per-player {@link BitSet} with zero heap
     * allocations on the common miss path.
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

        SharedState shared = bucket.shared;
        tryResolveSharedPendingTags(shared);

        boolean emptyStack = changedStack.isEmpty();
        int equippedMask = bucket.activeEquipmentGatedCount > 0 ? computeNonEmptyEquipmentMask(player) : 0;

        DenseIdList itemSet = emptyStack ? null : shared.byItem.rawBucket(changedStack.getItem());
        DenseIdList pendingSet = shared.byItem.rawPending();
        //? if >=1.20.5 {
        boolean checkEnch = !emptyStack && !shared.requiresEnchantments.isEmpty()
                && !changedStack.getOrDefault(DataComponents.ENCHANTMENTS, ItemEnchantments.EMPTY).isEmpty();
        boolean checkStoredEnch = !emptyStack && !shared.requiresStoredEnchantments.isEmpty()
                && !changedStack.getOrDefault(DataComponents.STORED_ENCHANTMENTS, ItemEnchantments.EMPTY).isEmpty();
        boolean checkTrim = !emptyStack && !shared.requiresTrim.isEmpty()
                && changedStack.get(DataComponents.TRIM) != null;
        //? } else {
        //boolean checkEnch = !emptyStack && !shared.requiresEnchantments.isEmpty()
        //        && !changedStack.getEnchantmentTags().isEmpty();
        //boolean checkStoredEnch = !emptyStack && !shared.requiresStoredEnchantments.isEmpty()
        //        && !EnchantedBookItem.getEnchantments(changedStack).isEmpty();
        //boolean checkTrim = false;
        //? }

        BitSet active = bucket.activeCriteria;
        Object[] metas = shared.registry.rawMetadata();
        int candidateCount = 0;
        boolean slotsComputed = false;
        int full = 0;
        int empty = 0;
        int occupied = 0;
        LootContext playerCtx = null;
        TriggerEvalCache prevCache = null;
        List<CriterionTrigger.Listener<InventoryChangeTrigger.TriggerInstance>> matched = null;

        try {
            for (int pass = 0; pass < 7; pass++) {
                DenseIdList list;
                boolean filterEquip = false;
                switch (pass) {
                    case 0 -> list = itemSet;
                    case 1 -> list = checkEnch ? shared.requiresEnchantments : null;
                    case 2 -> list = checkStoredEnch ? shared.requiresStoredEnchantments : null;
                    case 3 -> list = checkTrim ? shared.requiresTrim : null;
                    case 4 -> list = shared.wildcardIds;
                    case 5 -> list = pendingSet;
                    case 6 -> {
                        list = (equippedMask != 0 && bucket.activeEquipmentGatedCount > 0)
                                ? shared.equipmentGatedIds
                                : null;
                        filterEquip = true;
                    }
                    default -> list = null;
                }
                if (list == null || list.isEmpty()) continue;

                int[] ids = list.rawArray();
                for (int i = 0, n = ids.length; i < n; i++) {
                    int id = ids[i];
                    if (!active.get(id)) continue;
                    StaticCriterion sc = (id < metas.length) ? (StaticCriterion) metas[id] : null;
                    if (sc == null) continue;
                    if (filterEquip) {
                        int req = sc.requiredEquipmentMask;
                        if ((equippedMask & req) != req) continue;
                    }
                    candidateCount++;

                    if (sc.nonAnySlots && !slotsComputed && inventory != null) {
                        int size = inventory.getContainerSize();
                        for (int s = 0; s < size; s++) {
                            ItemStack slotStack = inventory.getItem(s);
                            if (slotStack.isEmpty()) {
                                empty++;
                            } else {
                                occupied++;
                                if (slotStack.getCount() >= slotStack.getMaxStackSize()) {
                                    full++;
                                }
                            }
                        }
                        slotsComputed = true;
                    }

                    InventoryChangeTrigger.TriggerInstance inst = sc.listener.trigger();
                    if (!inst.matches(inventory, changedStack, full, empty, occupied)) {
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

            // P1-47: Multi-item AND criteria (items.size() > 1) scan all inventory slots in Vanilla
            // regardless of changedStack (e.g. armor equipped by dispenser or /item replace while a
            // container is open, followed by moving an unrelated item). Anchor each multi-item
            // criterion under its smallest required item set and probe live inventory slots in O(41).
            if (bucket.activeMultiItemCount > 0) {
                if (shared.multiItemByAnchorItem.hasPending()) {
                    int[] pendingIds = shared.multiItemByAnchorItem.rawPending().rawArray();
                    for (int i = 0, n = pendingIds.length; i < n; i++) {
                        int id = pendingIds[i];
                        if (!active.get(id)) continue;
                        StaticCriterion sc = (id < metas.length) ? (StaticCriterion) metas[id] : null;
                        if (sc == null || !sc.isMultiItem) continue;
                        candidateCount++;
                        InventoryChangeTrigger.TriggerInstance inst = sc.listener.trigger();
                        if (inventory == null || !inst.matches(inventory, changedStack, full, empty, occupied)) {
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

                if (inventory != null && shared.multiItemByAnchorItem.hasIndexedKeys()) {
                    Item firstHitItem = null;
                    int[] firstHitIds = null;
                    BitSet seenMultiIds = null;
                    int invSize = inventory.getContainerSize();
                    for (int s = 0; s < invSize; s++) {
                        ItemStack slotStack = inventory.getItem(s);
                        if (slotStack.isEmpty()) continue;
                        Item slotItem = slotStack.getItem();
                        if (slotItem == firstHitItem) continue;
                        DenseIdList anchorBucket = shared.multiItemByAnchorItem.rawBucket(slotItem);
                        if (anchorBucket == null) continue;
                        int[] anchorIds = anchorBucket.rawArray();
                        if (anchorIds.length == 0) continue;

                        boolean useDedup;
                        if (firstHitItem == null) {
                            firstHitItem = slotItem;
                            firstHitIds = anchorIds;
                            useDedup = false;
                        } else {
                            if (seenMultiIds == null) {
                                seenMultiIds = new BitSet();
                                for (int k = 0; k < firstHitIds.length; k++) {
                                    seenMultiIds.set(firstHitIds[k]);
                                }
                            }
                            useDedup = true;
                        }

                        for (int i = 0, n = anchorIds.length; i < n; i++) {
                            int id = anchorIds[i];
                            if (!active.get(id)) continue;
                            if (useDedup) {
                                if (seenMultiIds.get(id)) continue;
                                seenMultiIds.set(id);
                            }
                            StaticCriterion sc = (id < metas.length) ? (StaticCriterion) metas[id] : null;
                            if (sc == null || !sc.isMultiItem) continue;
                            candidateCount++;
                            InventoryChangeTrigger.TriggerInstance inst = sc.listener.trigger();
                            if (!inst.matches(inventory, changedStack, full, empty, occupied)) {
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
        return true;
    }

    /**
     * Package-private lookup helper for unit tests verifying candidate bucketing directly.
     */
    List<CriterionTrigger.Listener<InventoryChangeTrigger.TriggerInstance>> candidateListenersFor(
            PlayerAdvancements pa,
            ItemStack changedStack
    ) {
        return candidateListenersFor(pa, null, changedStack);
    }

    /**
     * Package-private lookup helper including live {@link Inventory} contents for anchor-indexed
     * multi-item candidate verification.
     */
    List<CriterionTrigger.Listener<InventoryChangeTrigger.TriggerInstance>> candidateListenersFor(
            PlayerAdvancements pa,
            @Nullable Inventory inventory,
            ItemStack changedStack
    ) {
        PlayerBucket bucket = getBucket(pa);
        if (bucket == null || bucket.isEmpty()) return List.of();
        tryResolveSharedPendingTags(bucket.shared);
        return collectCandidatesForTest(bucket, inventory, changedStack, 0x3F);
    }

    private List<CriterionTrigger.Listener<InventoryChangeTrigger.TriggerInstance>> collectCandidatesForTest(
            PlayerBucket bucket,
            @Nullable Inventory inventory,
            ItemStack changedStack,
            int equippedMask
    ) {
        SharedState shared = bucket.shared;
        BitSet active = bucket.activeCriteria;
        Object[] metas = shared.registry.rawMetadata();
        DenseIdList pendingSet = shared.byItem.rawPending();
        boolean emptyStack = changedStack.isEmpty();

        List<CriterionTrigger.Listener<InventoryChangeTrigger.TriggerInstance>> out = new ArrayList<>();
        if (!emptyStack) {
            DenseIdList itemSet = shared.byItem.rawBucket(changedStack.getItem());
            //? if >=1.20.5 {
            boolean checkEnch = !shared.requiresEnchantments.isEmpty()
                    && !changedStack.getOrDefault(DataComponents.ENCHANTMENTS, ItemEnchantments.EMPTY).isEmpty();
            boolean checkStoredEnch = !shared.requiresStoredEnchantments.isEmpty()
                    && !changedStack.getOrDefault(DataComponents.STORED_ENCHANTMENTS, ItemEnchantments.EMPTY).isEmpty();
            boolean checkTrim = !shared.requiresTrim.isEmpty()
                    && changedStack.get(DataComponents.TRIM) != null;
            //? } else {
            //boolean checkEnch = !shared.requiresEnchantments.isEmpty()
            //        && !changedStack.getEnchantmentTags().isEmpty();
            //boolean checkStoredEnch = !shared.requiresStoredEnchantments.isEmpty()
            //        && !EnchantedBookItem.getEnchantments(changedStack).isEmpty();
            //boolean checkTrim = false;
            //? }
            if (itemSet != null) appendActive(shared, itemSet, active, metas, false, 0, false, out);
            if (checkEnch) appendActive(shared, shared.requiresEnchantments, active, metas, false, 0, false, out);
            if (checkStoredEnch) appendActive(shared, shared.requiresStoredEnchantments, active, metas, false, 0, false, out);
            if (checkTrim) appendActive(shared, shared.requiresTrim, active, metas, false, 0, false, out);
        }
        appendActive(shared, shared.wildcardIds, active, metas, false, 0, false, out);
        appendActive(shared, pendingSet, active, metas, false, 0, false, out);
        if (equippedMask != 0 && bucket.activeEquipmentGatedCount > 0) {
            appendActive(shared, shared.equipmentGatedIds, active, metas, true, equippedMask, false, out);
        }
        if (bucket.activeMultiItemCount > 0) {
            if (shared.multiItemByAnchorItem.hasPending()) {
                appendActive(shared, shared.multiItemByAnchorItem.rawPending(), active, metas, false, 0, false, out);
            }
            if (inventory != null) {
                if (shared.multiItemByAnchorItem.hasIndexedKeys()) {
                    Item firstHitItem = null;
                    int[] firstHitIds = null;
                    BitSet seenMultiIds = null;
                    int invSize = inventory.getContainerSize();
                    for (int s = 0; s < invSize; s++) {
                        ItemStack slotStack = inventory.getItem(s);
                        if (slotStack.isEmpty()) continue;
                        Item slotItem = slotStack.getItem();
                        if (slotItem == firstHitItem) continue;
                        DenseIdList anchorBucket = shared.multiItemByAnchorItem.rawBucket(slotItem);
                        if (anchorBucket == null) continue;
                        int[] anchorIds = anchorBucket.rawArray();
                        if (anchorIds.length == 0) continue;
                        boolean useDedup;
                        if (firstHitItem == null) {
                            firstHitItem = slotItem;
                            firstHitIds = anchorIds;
                            useDedup = false;
                        } else {
                            if (seenMultiIds == null) {
                                seenMultiIds = new BitSet();
                                for (int k = 0; k < firstHitIds.length; k++) {
                                    seenMultiIds.set(firstHitIds[k]);
                                }
                            }
                            useDedup = true;
                        }
                        for (int i = 0; i < anchorIds.length; i++) {
                            int id = anchorIds[i];
                            if (!active.get(id)) continue;
                            if (useDedup) {
                                if (seenMultiIds.get(id)) continue;
                                seenMultiIds.set(id);
                            }
                            StaticCriterion sc = (id < metas.length) ? (StaticCriterion) metas[id] : null;
                            if (sc != null && sc.isMultiItem) {
                                out.add(sc.listener);
                            }
                        }
                    }
                }
            } else {
                appendActive(shared, shared.multiItemIds, active, metas, false, 0, true, out);
            }
        }
        return out;
    }

    private static void appendActive(
            SharedState shared,
            DenseIdList list,
            BitSet active,
            Object[] metas,
            boolean filterEquip,
            int equippedMask,
            boolean skipPendingMulti,
            List<CriterionTrigger.Listener<InventoryChangeTrigger.TriggerInstance>> out
    ) {
        if (list.isEmpty()) return;
        int[] ids = list.rawArray();
        for (int i = 0, n = ids.length; i < n; i++) {
            int id = ids[i];
            if (!active.get(id)) continue;
            if (skipPendingMulti && shared.multiItemByAnchorItem.isPending(id)) continue;
            StaticCriterion sc = (id < metas.length) ? (StaticCriterion) metas[id] : null;
            if (sc == null) continue;
            if (filterEquip) {
                int req = sc.requiredEquipmentMask;
                if ((equippedMask & req) != req) continue;
            }
            out.add(sc.listener);
        }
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
        if (!pred.count().isAny() && !pred.count().matches(0)) {
            return true;
        }
        HolderSet<Item> hs = PredicateConstraintExtractor.extractItemHolderSet(pred);
        if (hs != null) {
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
        return classifyComponentGate(pred) != ComponentGate.NONE;
    }

    //? if >=1.21.5 {
    /**
     * Pure static check proving that {@code pred} requires at least one enchantment (and therefore
     * rejects {@link ItemEnchantments#EMPTY}), while statically checking that every referenced
     * {@link HolderSet} is fully bound first. Fails closed ({@code false}) if unbound.
     */
    static boolean staticallyRequiresNonEmptyEnchantments(EnchantmentsPredicate pred) {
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
    private static List<EnchantmentPredicate> getEnchantmentPredicates(EnchantmentsPredicate pred) {
        if ((Object) pred instanceof AccessorEnchantmentsPredicate acc) {
            return acc.dpturbo$getEnchantments();
        }
        try {
            Field f = enchantmentsListField;
            if (f == null) {
                f = EnchantmentsPredicate.class.getDeclaredField("enchantments");
                f.setAccessible(true);
                enchantmentsListField = f;
            }
            return (List<EnchantmentPredicate>) f.get(pred);
        } catch (ReflectiveOperationException e) {
            return null;
        }
    }
    //? } else if >=1.20.5 {
    //static boolean staticallyRequiresNonEmptyEnchantments(ItemEnchantmentsPredicate pred) {
    //    List<EnchantmentPredicate> list = getEnchantmentPredicates(pred);
    //    if (list == null || list.isEmpty()) {
    //        return false;
    //    }
    //    for (int i = 0, n = list.size(); i < n; i++) {
    //        EnchantmentPredicate ep = list.get(i);
    //        if (ep.enchantments().isPresent()
    //                && !PredicateConstraintExtractor.isHolderSetFullyBound(ep.enchantments().get())) {
    //            return false;
    //        }
    //    }
    //    return true;
    //}
    //
    //@SuppressWarnings("unchecked")
    //@Nullable
    //private static List<EnchantmentPredicate> getEnchantmentPredicates(ItemEnchantmentsPredicate pred) {
    //    if ((Object) pred instanceof AccessorEnchantmentsPredicate acc) {
    //        return acc.dpturbo$getEnchantments();
    //    }
    //    try {
    //        Field f = enchantmentsListField;
    //        if (f == null) {
    //            f = ItemEnchantmentsPredicate.class.getDeclaredField("enchantments");
    //            f.setAccessible(true);
    //            enchantmentsListField = f;
    //        }
    //        return (List<EnchantmentPredicate>) f.get(pred);
    //    } catch (ReflectiveOperationException e) {
    //        return null;
    //    }
    //}
    //? }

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
        //? } else if >=1.20.5 {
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
        //? } else {
        //if (!pred.enchantments().isEmpty()) {
        //    boolean allBound = true;
        //    for (EnchantmentPredicate ep : pred.enchantments()) {
        //        if (ep.enchantment().isPresent() && !ep.enchantment().get().isBound()) {
        //            allBound = false;
        //            break;
        //        }
        //    }
        //    if (allBound) {
        //        return ComponentGate.REQUIRES_ENCHANTMENTS;
        //    }
        //}
        //if (!pred.storedEnchantments().isEmpty()) {
        //    boolean allBound = true;
        //    for (EnchantmentPredicate ep : pred.storedEnchantments()) {
        //        if (ep.enchantment().isPresent() && !ep.enchantment().get().isBound()) {
        //            allBound = false;
        //            break;
        //        }
        //    }
        //    if (allBound) {
        //        return ComponentGate.REQUIRES_STORED_ENCHANTMENTS;
        //    }
        //}
        //return ComponentGate.NONE;
        //? }
    }

    private static boolean isSlotsAny(InventoryChangeTrigger.TriggerInstance.Slots slots) {
        return slots.occupied().isAny() && slots.full().isAny() && slots.empty().isAny();
    }

    private static final class StaticCriterion {
        final CriterionTrigger.Listener<InventoryChangeTrigger.TriggerInstance> listener;
        final boolean nonAnySlots;
        final boolean hasPlayerPredicate;
        final int requiredEquipmentMask;
        @Nullable
        final HolderSetBucket.KeySource<Item> itemKeySource;
        byte kind;
        boolean isMultiItem;

        StaticCriterion(
                CriterionTrigger.Listener<InventoryChangeTrigger.TriggerInstance> listener,
                boolean nonAnySlots,
                int requiredEquipmentMask,
                @Nullable HolderSetBucket.KeySource<Item> itemKeySource,
                byte kind,
                boolean isMultiItem
        ) {
            this.listener = listener;
            this.nonAnySlots = nonAnySlots;
            this.hasPlayerPredicate = listener.trigger().player().isPresent();
            this.requiredEquipmentMask = requiredEquipmentMask;
            this.itemKeySource = itemKeySource;
            this.kind = kind;
            this.isMultiItem = isMultiItem;
        }
    }

    private static final class SharedState implements ServerSharedState {
        final SharedCriterionRegistry<
                CriterionKey<InventoryChangeTrigger.TriggerInstance>,
                CriterionTrigger.Listener<InventoryChangeTrigger.TriggerInstance>,
                StaticCriterion> registry = new SharedCriterionRegistry<>();

        final SharedHolderSetIndex<Item> byItem = SharedHolderSetIndex.identityKeyed();
        final SharedHolderSetIndex<Item> multiItemByAnchorItem = SharedHolderSetIndex.identityKeyed();
        final DenseIdList requiresEnchantments = new DenseIdList();
        final DenseIdList requiresStoredEnchantments = new DenseIdList();
        final DenseIdList requiresTrim = new DenseIdList();
        final DenseIdList equipmentGatedIds = new DenseIdList();
        final DenseIdList multiItemIds = new DenseIdList();
        final DenseIdList wildcardIds = new DenseIdList();

        boolean hasPending() {
            return byItem.hasPending() || multiItemByAnchorItem.hasPending();
        }

        @Override
        public int staticAnalysisCount() {
            return registry.staticAnalysisCount();
        }

        @Override
        public int sharedActiveEntryCount() {
            return registry.activeEntryCount();
        }

        synchronized int lookupId(CriterionKey<InventoryChangeTrigger.TriggerInstance> key) {
            return registry.lookupId(key);
        }

        synchronized int acquire(
                CriterionKey<InventoryChangeTrigger.TriggerInstance> key,
                CriterionTrigger.Listener<InventoryChangeTrigger.TriggerInstance> listener
        ) {
            return registry.acquire(key, listener, SharedState::analyzeStatic, this::indexStatic);
        }

        synchronized void release(int id) {
            registry.release(id, this::evictStatic, this::resetEmpty);
        }

        synchronized void tryResolvePending(java.util.function.IntConsumer onMultiFallback) {
            if (byItem.hasPending()) {
                byItem.tryResolvePending(fallbackId -> {
                    StaticCriterion sc = registry.metadata(fallbackId);
                    if (sc != null) {
                        sc.kind = KIND_WILDCARD;
                        wildcardIds.addUnchecked(fallbackId);
                    }
                });
            }
            if (multiItemByAnchorItem.hasPending()) {
                multiItemByAnchorItem.tryResolvePending(fallbackId -> {
                    StaticCriterion sc = registry.metadata(fallbackId);
                    if (sc != null) {
                        boolean wasMulti = sc.isMultiItem;
                        if (wasMulti) {
                            sc.isMultiItem = false;
                            multiItemIds.remove(fallbackId);
                        }
                        sc.kind = KIND_WILDCARD;
                        wildcardIds.addUnchecked(fallbackId);
                        if (wasMulti && onMultiFallback != null) {
                            onMultiFallback.accept(fallbackId);
                        }
                    }
                });
            }
        }

        @Override
        public synchronized void clear() {
            registry.clear();
            resetEmpty();
        }

        @Nullable
        StaticCriterion meta(int id) {
            return registry.metadata(id);
        }

        private static StaticCriterion analyzeStatic(
                CriterionTrigger.Listener<InventoryChangeTrigger.TriggerInstance> listener
        ) {
            InventoryChangeTrigger.TriggerInstance inst = listener.trigger();
            boolean nonAnySlots = !isSlotsAny(inst.slots());
            List<ItemPredicate> items = inst.items();

            if (nonAnySlots || items.isEmpty()) {
                if (!nonAnySlots && items.isEmpty()) {
                    int eqMask = extractRequiredEquipmentMask(inst);
                    if (eqMask != 0) {
                        return new StaticCriterion(listener, false, eqMask, null, KIND_EQUIPMENT, false);
                    }
                }
                return new StaticCriterion(listener, nonAnySlots, 0, null, KIND_WILDCARD, false);
            }

            if (items.size() == 1) {
                ItemPredicate pred = items.get(0);
                if (!pred.count().isAny() && pred.count().matches(0)) {
                    return new StaticCriterion(listener, false, 0, null, KIND_WILDCARD, false);
                }
                HolderSet<Item> hs = PredicateConstraintExtractor.extractItemHolderSet(pred);
                if (hs != null) {
                    return new StaticCriterion(
                            listener, false, 0, holderSetValues(hs), KIND_BY_ITEM, false
                    );
                }
                ComponentGate gate = classifyComponentGate(pred);
                byte kind = switch (gate) {
                    case REQUIRES_ENCHANTMENTS -> KIND_ENCHANTMENTS;
                    case REQUIRES_STORED_ENCHANTMENTS -> KIND_STORED_ENCHANTMENTS;
                    case REQUIRES_TRIM -> KIND_TRIM;
                    case NONE -> KIND_WILDCARD;
                };
                return new StaticCriterion(listener, false, 0, null, kind, false);
            }

            // Multi-item AND (items.size() > 1): select the smallest required item set as the
            // inventory anchor so every matching inventory is guaranteed to contain at least one
            // anchor item in its 41 slots regardless of changedStack (P1-47).
            if (inst.player().isPresent()) {
                return new StaticCriterion(listener, false, 0, null, KIND_WILDCARD, false);
            }
            HolderSet<Item> anchor = null;
            int anchorBoundSize = Integer.MAX_VALUE;
            for (ItemPredicate pred : items) {
                var count = pred.count();
                boolean validCount = count.max().isEmpty()
                        && (count.min().isEmpty() || count.min().get() >= 1);
                HolderSet<Item> hs = PredicateConstraintExtractor.extractItemHolderSet(pred);
                if (!validCount || hs == null) {
                    return new StaticCriterion(listener, false, 0, null, KIND_WILDCARD, false);
                }
                if (PredicateConstraintExtractor.isHolderSetBound(hs)) {
                    int sz = hs.size();
                    if (sz == 0) {
                        return new StaticCriterion(listener, false, 0, null, KIND_WILDCARD, false);
                    }
                    if (sz < anchorBoundSize) {
                        anchor = hs;
                        anchorBoundSize = sz;
                    }
                } else if (anchor == null) {
                    anchor = hs;
                }
            }
            if (anchor == null) {
                return new StaticCriterion(listener, false, 0, null, KIND_WILDCARD, false);
            }
            return new StaticCriterion(
                    listener, false, 0, holderSetValues(anchor), KIND_MULTI_ITEM, true
            );
        }

        private void indexStatic(int id) {
            StaticCriterion sc = registry.metadata(id);
            if (sc == null) return;
            switch (sc.kind) {
                case KIND_BY_ITEM -> {
                    var res = byItem.add(id, sc.itemKeySource);
                    if (res == HolderSetBucket.AddResult.FALLBACK_WILDCARD) {
                        sc.kind = KIND_WILDCARD;
                        wildcardIds.addUnchecked(id);
                    }
                }
                case KIND_MULTI_ITEM -> {
                    var res = multiItemByAnchorItem.add(id, sc.itemKeySource);
                    if (res == HolderSetBucket.AddResult.FALLBACK_WILDCARD) {
                        sc.isMultiItem = false;
                        sc.kind = KIND_WILDCARD;
                        wildcardIds.addUnchecked(id);
                    } else {
                        multiItemIds.addUnchecked(id);
                    }
                }
                case KIND_ENCHANTMENTS -> requiresEnchantments.addUnchecked(id);
                case KIND_STORED_ENCHANTMENTS -> requiresStoredEnchantments.addUnchecked(id);
                case KIND_TRIM -> requiresTrim.addUnchecked(id);
                case KIND_EQUIPMENT -> equipmentGatedIds.addUnchecked(id);
                case KIND_WILDCARD -> wildcardIds.addUnchecked(id);
            }
        }

        private void evictStatic(int id) {
            StaticCriterion sc = registry.metadata(id);
            if (sc == null) return;
            if (sc.isMultiItem) {
                multiItemIds.remove(id);
            }
            switch (sc.kind) {
                case KIND_BY_ITEM -> byItem.remove(id);
                case KIND_MULTI_ITEM -> multiItemByAnchorItem.remove(id);
                case KIND_ENCHANTMENTS -> requiresEnchantments.remove(id);
                case KIND_STORED_ENCHANTMENTS -> requiresStoredEnchantments.remove(id);
                case KIND_TRIM -> requiresTrim.remove(id);
                case KIND_EQUIPMENT -> equipmentGatedIds.remove(id);
                case KIND_WILDCARD -> wildcardIds.remove(id);
            }
        }

        private void resetEmpty() {
            byItem.clear();
            multiItemByAnchorItem.clear();
            requiresEnchantments.clear();
            requiresStoredEnchantments.clear();
            requiresTrim.clear();
            equipmentGatedIds.clear();
            multiItemIds.clear();
            wildcardIds.clear();
        }
    }

    private static final class PlayerBucket
            extends PlayerBucketBase<CriterionTrigger.Listener<InventoryChangeTrigger.TriggerInstance>> {

        private final SharedState shared;
        final BitSet activeCriteria = new BitSet();
        int totalCount;
        int activeEquipmentGatedCount;
        int activeMultiItemCount;

        PlayerBucket(SharedState shared) {
            this.shared = shared;
        }

        @Override
        public boolean add(CriterionTrigger.Listener<InventoryChangeTrigger.TriggerInstance> listener) {
            CriterionKey<InventoryChangeTrigger.TriggerInstance> key = new CriterionKey<>(listener);
            int existingId = shared.lookupId(key);
            if (existingId >= 0 && activeCriteria.get(existingId)) {
                return false;
            }
            int id = shared.acquire(key, listener);
            activeCriteria.set(id);
            totalCount++;
            StaticCriterion sc = shared.meta(id);
            if (sc != null) {
                if (sc.kind == KIND_EQUIPMENT) {
                    activeEquipmentGatedCount++;
                }
                if (sc.isMultiItem) {
                    activeMultiItemCount++;
                }
            }
            return true;
        }

        @Override
        public boolean remove(CriterionTrigger.Listener<InventoryChangeTrigger.TriggerInstance> listener) {
            int id = shared.lookupId(new CriterionKey<>(listener));
            if (id < 0 || !activeCriteria.get(id)) {
                return false;
            }
            StaticCriterion sc = shared.meta(id);
            activeCriteria.clear(id);
            totalCount--;
            if (sc != null) {
                if (sc.kind == KIND_EQUIPMENT) {
                    activeEquipmentGatedCount--;
                }
                if (sc.isMultiItem) {
                    activeMultiItemCount--;
                }
            }
            shared.release(id);
            return true;
        }

        @Override public int totalCount() { return totalCount; }

        @Override
        public int indexedCount() {
            int c = 0;
            for (int id = activeCriteria.nextSetBit(0); id >= 0; id = activeCriteria.nextSetBit(id + 1)) {
                if (shared.byItem.isBound(id) || shared.multiItemByAnchorItem.isBound(id)) c++;
            }
            return c;
        }

        @Override
        public int gatedCount() {
            int c = 0;
            for (int id = activeCriteria.nextSetBit(0); id >= 0; id = activeCriteria.nextSetBit(id + 1)) {
                StaticCriterion sc = shared.meta(id);
                if (sc != null && (sc.kind == KIND_ENCHANTMENTS
                        || sc.kind == KIND_STORED_ENCHANTMENTS
                        || sc.kind == KIND_TRIM
                        || sc.kind == KIND_EQUIPMENT)) {
                    c++;
                }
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
                if (shared.byItem.isPending(id) || shared.multiItemByAnchorItem.isPending(id)) c++;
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
            activeEquipmentGatedCount = 0;
            activeMultiItemCount = 0;
            super.clear();
        }
    }
}
