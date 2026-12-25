package com.mcfjit.turbo.nbt;

import com.mcfjit.turbo.TurboConfig;
import com.mcfjit.turbo.TurboStats;
import com.mcfjit.turbo.mixin.AccessorBaseContainerBlockEntity;
//? if >=1.21.6 {
import com.mcfjit.turbo.mixin.InvokerBaseContainerBlockEntity;
import net.minecraft.world.level.storage.TagValueOutput;
//? }
import net.minecraft.advancements.criterion.NbtPredicate;
import net.minecraft.core.HolderLookup;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.LockCode;
import net.minecraft.world.RandomizableContainer;
import net.minecraft.world.level.LevelReader;
import net.minecraft.world.level.block.entity.AbstractFurnaceBlockEntity;
import net.minecraft.world.level.block.entity.BarrelBlockEntity;
import net.minecraft.world.level.block.entity.BaseContainerBlockEntity;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.BrewingStandBlockEntity;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.minecraft.world.level.block.entity.DispenserBlockEntity;
import net.minecraft.world.level.block.entity.HopperBlockEntity;
import net.minecraft.world.level.block.entity.ShulkerBoxBlockEntity;
import org.jetbrains.annotations.Nullable;

import java.util.Set;

/**
 * Package-private collaborator for {@link EntityNbtFilterBridge} handling direct
 * {@link BlockEntity} / {@link BaseContainerBlockEntity} NBT filtering and container field access.
 */
final class BlockEntityNbtFilter {

    private BlockEntityNbtFilter() {}

    @Nullable
    static LockCode getContainerLockKey(@Nullable BaseContainerBlockEntity be) {
        if (((Object) be) instanceof AccessorBaseContainerBlockEntity acc) {
            return acc.dpturbo$getLockKey();
        }
        return null;
    }

    static boolean isLockAbsent(@Nullable LockCode lock) {
        return lock != null && TurboItemNbtCompat.isLockAbsent(lock);
    }

    static boolean isContainerUnlocked(@Nullable BaseContainerBlockEntity be) {
        LockCode lock = getContainerLockKey(be);
        return lock != null && isLockAbsent(lock);
    }

    static boolean setContainerLockKey(BaseContainerBlockEntity be, LockCode lockKey) {
        if (((Object) be) instanceof AccessorBaseContainerBlockEntity acc) {
            acc.dpturbo$setLockKey(lockKey);
            return true;
        }
        return false;
    }

    static boolean setContainerCustomName(BaseContainerBlockEntity be, @Nullable Component name) {
        if (((Object) be) instanceof AccessorBaseContainerBlockEntity acc) {
            acc.dpturbo$setName(name);
            return true;
        }
        return false;
    }

    static boolean containerSavesEmptyItems(BlockEntity be) {
        return be instanceof ChestBlockEntity
                || be instanceof BarrelBlockEntity
                || be instanceof DispenserBlockEntity
                || be instanceof HopperBlockEntity
                || be instanceof AbstractFurnaceBlockEntity
                || be instanceof BrewingStandBlockEntity;
    }

    static CompoundTag saveBlockEntityFilteredSingle(
            BlockEntity be,
            @Nullable HolderLookup.Provider registries,
            @Nullable String wantedKey
    ) {
        if (wantedKey != null) {
            CompoundTag direct = trySaveBlockEntityDirectSingleKey(be, registries, wantedKey);
            if (direct != null) {
                return direct;
            }
        }
        //? if >=1.21.6 {
        TagValueOutput delegate = RegistryOpsCache.createTagValueOutput(registries);
        if (wantedKey != null) {
            FilteringValueOutput filtered = FilteringValueOutput.forSingleKey(delegate, wantedKey);
            be.saveWithFullMetadata(filtered);
        } else {
            be.saveWithFullMetadata(delegate);
        }
        return delegate.buildResult();
        //? } else {
        //return TurboItemNbtCompat.saveBlockEntityFullMetadataFallback(be, registries);
        //? }
    }

    static CompoundTag saveBlockEntityFilteredKeys(
            BlockEntity be,
            @Nullable HolderLookup.Provider registries,
            Set<String> wantedKeys
    ) {
        if (wantedKeys == null) {
            return saveBlockEntityFilteredSingle(be, registries, null);
        }
        int size = wantedKeys.size();
        if (size == 0) {
            return new CompoundTag();
        }
        if (size == 1) {
            return saveBlockEntityFilteredSingle(be, registries, wantedKeys.iterator().next());
        }
        //? if >=1.21.6 {
        TagValueOutput delegate = RegistryOpsCache.createTagValueOutput(registries);
        FilteringValueOutput filtered = FilteringValueOutput.forKeys(delegate, wantedKeys);
        be.saveWithFullMetadata(filtered);
        return delegate.buildResult();
        //? } else {
        //return TurboItemNbtCompat.saveBlockEntityFullMetadataFallback(be, registries);
        //? }
    }

    @Nullable
    static CompoundTag trySaveBlockEntityDirectSingleKey(
            BlockEntity be,
            @Nullable HolderLookup.Provider registries,
            String singleKey
    ) {
        if (!RegistryOpsCache.isVanillaMinecraftClass(be.getClass())) {
            return null;
        }
        if (LockCode.TAG_LOCK.equals(singleKey) && be instanceof BaseContainerBlockEntity bcb) {
            LockCode lock = getContainerLockKey(bcb);
            if (lock != null) {
                if (isLockAbsent(lock)) {
                    return new CompoundTag();
                }
                return TurboItemNbtCompat.encodeBlockEntityLock(lock, registries);
            }
            return null;
        }
        if ("CustomName".equals(singleKey) && be instanceof BaseContainerBlockEntity bcb) {
            if (bcb.getCustomName() == null) {
                return new CompoundTag();
            }
            return null;
        }
        if ("LootTable".equals(singleKey) && be instanceof RandomizableContainer rc) {
            String lootId = TurboItemNbtCompat.getContainerLootTableId(rc);
            CompoundTag out = new CompoundTag();
            if (lootId != null) {
                out.putString("LootTable", lootId);
            }
            return out;
        }
        if ("LootTableSeed".equals(singleKey) && be instanceof RandomizableContainer rc) {
            CompoundTag out = new CompoundTag();
            if (rc.getLootTable() != null && rc.getLootTableSeed() != 0L) {
                out.putLong("LootTableSeed", rc.getLootTableSeed());
            }
            return out;
        }
        if ("Items".equals(singleKey) && be instanceof BaseContainerBlockEntity bcb
                && (containerSavesEmptyItems(be) || be instanceof ShulkerBoxBlockEntity)) {
            if (be instanceof RandomizableContainer rc && rc.getLootTable() != null) {
                return new CompoundTag();
            }
            if (bcb.isEmpty()) {
                CompoundTag out = new CompoundTag();
                if (containerSavesEmptyItems(be)) {
                    out.put("Items", new ListTag());
                }
                return out;
            }
            //? if >=1.21.6 {
            if (registries != null && ((Object) bcb) instanceof InvokerBaseContainerBlockEntity inv) {
                ListTag list = EntityNbtDirectSerializer.encodeNonNullListSlotsCached(inv.dpturbo$getItems(), registries);
                if (list != null) {
                    CompoundTag out = new CompoundTag();
                    if (!list.isEmpty() || containerSavesEmptyItems(be)) {
                        out.put("Items", list);
                    }
                    return out;
                }
            }
            //? }
        }
        return null;
    }

    @Nullable
    static CompoundTag saveBlockEntityFilteredForNbtPredicate(
            @Nullable LevelReader level,
            @Nullable BlockEntity be,
            @Nullable HolderLookup.Provider registries,
            @Nullable NbtPredicate predicate
    ) {
        if (be == null || predicate == null) {
            return null;
        }
        MinecraftServer server = (level instanceof ServerLevel sl)
                ? sl.getServer()
                : (be.getLevel() instanceof ServerLevel sl ? sl.getServer() : null);
        if (!TurboConfig.isNbtFilterEnabled(server)) {
            return null;
        }
        CompoundTag expected = predicate.tag();
        if (expected == null) {
            return null;
        }
        int size = expected.size();
        if (size == 0) {
            TurboStats.recordNbtFilteredPredicate(server);
            return new CompoundTag();
        }
        if (size == 1) {
            //? if >=1.21.5 {
            String singleKey = expected.keySet().iterator().next();
            //? } else {
            //String singleKey = expected.getAllKeys().iterator().next();
            //? }
            CompoundTag direct = trySaveBlockEntityDirectSingleKey(be, registries, singleKey);
            if (direct != null) {
                TurboStats.recordNbtFilteredPredicate(server);
                return direct;
            }
            //? if >=1.21.6 {
            if (registries == null) {
                return null;
            }
            TurboStats.recordNbtFilteredPredicate(server);
            return saveBlockEntityFilteredSingle(be, registries, singleKey);
            //? } else {
            //return null;
            //? }
        }
        //? if >=1.21.6 {
        if (registries == null) {
            return null;
        }
        TurboStats.recordNbtFilteredPredicate(server);
        TagValueOutput delegate = RegistryOpsCache.createTagValueOutput(registries);
        FilteringValueOutput filtered = FilteringValueOutput.forKeys(delegate, expected.keySet());
        be.saveWithFullMetadata(filtered);
        return delegate.buildResult();
        //? } else {
        //return null;
        //? }
    }
}
