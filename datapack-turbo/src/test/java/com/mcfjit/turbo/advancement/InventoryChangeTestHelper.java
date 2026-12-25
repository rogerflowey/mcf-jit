package com.mcfjit.turbo.advancement;

import com.mcfjit.turbo.common.DenseIdList;
import net.minecraft.advancements.CriterionTrigger;
//? if >=1.21.11 {
import net.minecraft.advancements.criterion.InventoryChangeTrigger;
//? } else {
//import net.minecraft.advancements.critereon.InventoryChangeTrigger;
//? }
//? if >=1.20.5 {
import net.minecraft.core.component.DataComponents;
import net.minecraft.world.item.enchantment.ItemEnchantments;
//? } else {
//import net.minecraft.world.item.EnchantedBookItem;
//? }
import net.minecraft.server.PlayerAdvancements;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.BitSet;
import java.util.List;

/** Test-only candidate collection helper extracted out of production {@link InventoryChangeTriggerIndex}. */
final class InventoryChangeTestHelper {

    private InventoryChangeTestHelper() {
    }

    static List<CriterionTrigger.Listener<InventoryChangeTrigger.TriggerInstance>> candidateListenersFor(
            InventoryChangeTriggerIndex index,
            PlayerAdvancements pa,
            ItemStack changedStack
    ) {
        return candidateListenersFor(index, pa, null, changedStack);
    }

    static List<CriterionTrigger.Listener<InventoryChangeTrigger.TriggerInstance>> candidateListenersFor(
            InventoryChangeTriggerIndex index,
            PlayerAdvancements pa,
            @Nullable Inventory inventory,
            ItemStack changedStack
    ) {
        InventoryChangeTriggerIndex.PlayerBucket bucket = index.resolveBucketForTest(pa);
        if (bucket == null) return List.of();
        return collectCandidatesForTest(bucket, inventory, changedStack, 0x3F);
    }

    private static List<CriterionTrigger.Listener<InventoryChangeTrigger.TriggerInstance>> collectCandidatesForTest(
            InventoryChangeTriggerIndex.PlayerBucket bucket,
            @Nullable Inventory inventory,
            ItemStack changedStack,
            int equippedMask
    ) {
        InventoryChangeTriggerIndex.SharedState shared = bucket.shared;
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
                            InventoryChangeTriggerIndex.StaticCriterion sc =
                                    (id < metas.length) ? (InventoryChangeTriggerIndex.StaticCriterion) metas[id] : null;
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
            InventoryChangeTriggerIndex.SharedState shared,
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
            InventoryChangeTriggerIndex.StaticCriterion sc =
                    (id < metas.length) ? (InventoryChangeTriggerIndex.StaticCriterion) metas[id] : null;
            if (sc == null) continue;
            if (filterEquip) {
                int req = sc.requiredEquipmentMask;
                if ((equippedMask & req) != req) continue;
            }
            out.add(sc.listener);
        }
    }
}
