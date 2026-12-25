package com.mcfjit.turbo.nbt;

import com.mcfjit.turbo.mixin.AccessorMob;
import net.minecraft.core.HolderLookup;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtOps;
import net.minecraft.nbt.Tag;
import net.minecraft.resources.RegistryOps;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.LockCode;
import net.minecraft.world.RandomizableContainer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.entity.BlockEntity;
import org.jetbrains.annotations.Nullable;

/**
 * MC 1.20.4 (&lt;1.20.5) version adapter for {@link EntityNbtFilterBridge}: tag-based
 * {@link ItemStack#save(CompoundTag)}, {@link LockCode}, {@link BlockEntity}, and
 * {@link ResourceLocation} loot-table helpers. Pure 1.20.4 Java with zero preprocessor clutter.
 */
public final class TurboItemNbtCompat {

    private TurboItemNbtCompat() {}

    public static RegistryOps<Tag> createRegistryOps(HolderLookup.Provider registries) {
        return RegistryOps.create(NbtOps.INSTANCE, registries);
    }

    public static boolean hasOnlyVanillaPatchComponents(@Nullable ItemStack stack) {
        return false;
    }

    public static void invalidateItemStackCache(@Nullable ItemStack stack) {
        // No DataComponents cache on MC 1.20.4
    }

    @Nullable
    public static CompoundTag encodeItemStackCached(
            @Nullable ItemStack stack,
            @Nullable HolderLookup.Provider registries
    ) {
        if (stack == null || stack.isEmpty() || stack == ItemStack.EMPTY) {
            return null;
        }
        return stack.save(new CompoundTag());
    }

    public static ItemStack getSelectedItem(Inventory inv) {
        return inv.getSelected();
    }

    public static void writeSelectedItem(Inventory inv, Entity entity, CompoundTag out, String key) {
        ItemStack selected = inv.getSelected();
        if (!selected.isEmpty()) {
            out.put(key, selected.save(new CompoundTag()));
        }
    }

    public static boolean isLockAbsent(LockCode lock) {
        return lock == LockCode.NO_LOCK;
    }

    @Nullable
    public static CompoundTag encodeBlockEntityLock(LockCode lock, @Nullable HolderLookup.Provider registries) {
        CompoundTag out = new CompoundTag();
        lock.addToTag(out);
        return out;
    }

    public static CompoundTag saveBlockEntityFullMetadataFallback(
            BlockEntity be,
            @Nullable HolderLookup.Provider registries
    ) {
        return be.saveWithFullMetadata();
    }

    public static void loadBlockEntityFullMetadataFallback(
            BlockEntity be,
            CompoundTag full,
            @Nullable HolderLookup.Provider registries
    ) {
        be.load(full);
    }

    @Nullable
    public static String getContainerLootTableId(RandomizableContainer rc) {
        ResourceLocation loot = rc.getLootTable();
        return loot != null ? loot.toString() : null;
    }

    public static int writeMobDeathLootTable(AccessorMob acc, @Nullable String newId) {
        ResourceLocation cur = acc.dpturbo$getLootTable();
        if (newId == null) {
            if (cur == null) {
                return 0;
            }
            acc.dpturbo$setLootTable(null);
            return 1;
        }
        if (newId.isEmpty()) {
            return -1;
        }
        ResourceLocation target = ResourceLocation.tryParse(newId);
        if (target == null) {
            return -1;
        }
        if (target.equals(cur) && cur.toString().equals(newId)) {
            return 0;
        }
        acc.dpturbo$setLootTable(target);
        return 1;
    }

    public static int matchItemStackDirect(ItemStack stack, @Nullable Tag expectedTag) {
        return -1;
    }
}
