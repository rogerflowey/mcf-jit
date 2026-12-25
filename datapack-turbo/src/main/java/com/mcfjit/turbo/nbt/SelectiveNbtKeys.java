package com.mcfjit.turbo.nbt;

import net.minecraft.world.entity.Entity;
//? if >=1.21.11 {
import net.minecraft.world.entity.npc.villager.AbstractVillager;
//? } else {
//import net.minecraft.world.entity.npc.AbstractVillager;
//? }
import org.jetbrains.annotations.Nullable;

import java.util.Set;

/**
 * Compact bitmask registry of heavy entity &amp; block-entity NBT subtrees guarded by
 * {@code ExcludingValueOutput}/{@code PatchingValueInput} (MC &gt;=1.21.6) and
 * {@code ExcludingCompoundTag}/{@code PatchingCompoundTag} (MC &lt;1.21.6).
 * <p>
 * During selective NBT writes, unmodified heavy subtrees are excluded from BOTH serialization
 * and deserialization while all cheap scalar fields, all modified keys, and 100% of unknown /
 * modded entity keys are saved and reloaded identically to Vanilla.
 */
public final class SelectiveNbtKeys {

    public static final int BIT_BRAIN          = 1 << 0;
    public static final int BIT_ATTRIBUTES     = 1 << 1;
    public static final int BIT_ACTIVE_EFFECTS = 1 << 2;
    public static final int BIT_EQUIPMENT      = 1 << 3;
    public static final int BIT_OFFERS         = 1 << 4;
    public static final int BIT_GOSSIPS        = 1 << 5;
    public static final int BIT_INVENTORY      = 1 << 6;
    public static final int BIT_TAGS           = 1 << 7;
    public static final int BIT_DATA           = 1 << 8;
    public static final int BIT_CUSTOM_NAME    = 1 << 9;
    public static final int BIT_PASSENGERS     = 1 << 10;
    public static final int BIT_ITEMS          = 1 << 11;

    //? if >=1.21.6 {
    private static final int BASE_HEAVY_ENTITY_MASK =
            BIT_BRAIN | BIT_ATTRIBUTES | BIT_ACTIVE_EFFECTS | BIT_EQUIPMENT
                    | BIT_OFFERS | BIT_GOSSIPS | BIT_TAGS | BIT_DATA
                    | BIT_CUSTOM_NAME | BIT_PASSENGERS;
    //? } else {
    //private static final int BASE_HEAVY_ENTITY_MASK =
    //        BIT_BRAIN | BIT_ATTRIBUTES | BIT_ACTIVE_EFFECTS
    //                | BIT_OFFERS | BIT_GOSSIPS | BIT_TAGS
    //                | BIT_CUSTOM_NAME | BIT_PASSENGERS;
    //? }

    private SelectiveNbtKeys() {}

    /**
     * Maps a top-level NBT key name to its heavy-subtree bit, or {@code 0} if not a guarded heavy key.
     */
    public static int keyBit(@Nullable String key) {
        if (key == null) return 0;
        return switch (key) {
            case "Brain" -> BIT_BRAIN;
            case "attributes", "Attributes" -> BIT_ATTRIBUTES;
            case "active_effects" -> BIT_ACTIVE_EFFECTS;
            case "equipment" -> BIT_EQUIPMENT;
            case "Offers" -> BIT_OFFERS;
            case "Gossips" -> BIT_GOSSIPS;
            case "Inventory" -> BIT_INVENTORY;
            case "Tags" -> BIT_TAGS;
            case "data" -> BIT_DATA;
            case "CustomName" -> BIT_CUSTOM_NAME;
            case "Passengers" -> BIT_PASSENGERS;
            case "Items" -> BIT_ITEMS;
            default -> 0;
        };
    }

    /**
     * Returns the bitmask of heavy keys that must NOT be excluded when {@code modifiedKey} is written,
     * including cross-field load dependencies (e.g. modifying {@code VillagerData} or {@code Age}
     * requires {@code Villager.refreshBrain} so {@code Brain} must not be excluded).
     */
    private static int unexcludableBitsForModifiedKey(@Nullable String modifiedKey) {
        if (modifiedKey == null) return -1;
        int direct = keyBit(modifiedKey);
        return switch (modifiedKey) {
            case "VillagerData", "VillagerDataFinalized", "Age" -> direct | BIT_BRAIN;
            default -> direct;
        };
    }

    /**
     * Computes the safe heavy-key exclusion bitmask for modifying a single top-level key on {@code entity}.
     * Returns {@code 0} if {@code modifiedKey == null} (unknown/root write) or if {@code entity} overrides
     * {@code Entity.saveWithoutId} or {@code Entity.load}.
     */
    public static int computeExcludedEntityMaskSingle(Entity entity, @Nullable String modifiedKey) {
        if (modifiedKey == null
                || !EntityNbtFilterBridge.usesVanillaSaveWithoutId(entity)
                || !EntityNbtFilterBridge.usesVanillaLoad(entity)) {
            return 0;
        }
        int mask = BASE_HEAVY_ENTITY_MASK;
        if (entity instanceof AbstractVillager) {
            mask |= BIT_INVENTORY;
        }
        return mask & ~unexcludableBitsForModifiedKey(modifiedKey);
    }

    /**
     * Computes the safe heavy-key exclusion bitmask for modifying a set of top-level keys on {@code entity}.
     * Returns {@code 0} if {@code modifiedKeys == null} (unknown/root write) or if {@code entity} overrides
     * {@code Entity.saveWithoutId} or {@code Entity.load}.
     */
    public static int computeExcludedEntityMask(Entity entity, @Nullable Set<String> modifiedKeys) {
        if (modifiedKeys == null
                || !EntityNbtFilterBridge.usesVanillaSaveWithoutId(entity)
                || !EntityNbtFilterBridge.usesVanillaLoad(entity)) {
            return 0;
        }
        int mask = BASE_HEAVY_ENTITY_MASK;
        if (entity instanceof AbstractVillager) {
            mask |= BIT_INVENTORY;
        }
        for (String k : modifiedKeys) {
            mask &= ~unexcludableBitsForModifiedKey(k);
            if (mask == 0) return 0;
        }
        return mask;
    }
}
