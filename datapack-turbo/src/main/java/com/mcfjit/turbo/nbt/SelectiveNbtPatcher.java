package com.mcfjit.turbo.nbt;

import com.mcfjit.turbo.TurboConfig;
import com.mcfjit.turbo.TurboServerAccess;
import com.mcfjit.turbo.mixin.AccessorMob;
//? if >=1.21.6 {
import com.mcfjit.turbo.mixin.InvokerBaseContainerBlockEntity;
import net.minecraft.core.NonNullList;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.storage.TagValueOutput;
import net.minecraft.world.level.storage.ValueInput;
//? }
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.RandomizableContainer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import org.jetbrains.annotations.Nullable;

import java.util.Set;
import java.util.UUID;
import java.util.function.Predicate;

/**
 * Package-private collaborator for {@link EntityNbtFilterBridge} handling selective
 * read-modify-write patching of {@link Entity} and {@link BlockEntity} NBT subtrees.
 */
final class SelectiveNbtPatcher {

    private SelectiveNbtPatcher() {}

    static CompoundTag saveEntityExcluding(Entity entity, int excludedMask) {
        int effectiveMask = (excludedMask != 0 && RegistryOpsCache.usesVanillaLoad(entity)) ? excludedMask : 0;
        //? if >=1.21.6 {
        TagValueOutput delegate = RegistryOpsCache.createTagValueOutput(entity.registryAccess());
        if (effectiveMask != 0) {
            entity.saveWithoutId(ExcludingValueOutput.of(delegate, effectiveMask));
        } else {
            entity.saveWithoutId(delegate);
        }
        return delegate.buildResult();
        //? } else {
        //if (effectiveMask != 0) {
        //    ExcludingCompoundTag ex = ExcludingCompoundTag.of(effectiveMask);
        //    entity.saveWithoutId(ex);
        //    return ex.toPlainCompoundTag();
        //}
        //return entity.saveWithoutId(new CompoundTag());
        //? }
    }

    static void loadEntityExcluding(Entity entity, CompoundTag tag, int excludedMask) {
        int effectiveMask = (excludedMask != 0 && RegistryOpsCache.usesVanillaLoad(entity)) ? excludedMask : 0;
        UUID savedUuid = entity.getUUID();
        //? if >=1.21.6 {
        ValueInput base = RegistryOpsCache.createTagValueInput(entity.registryAccess(), tag);
        ValueInput input = effectiveMask != 0
                ? PatchingValueInput.of(base, RegistryOpsCache.getOrCreateValueInputContext(entity.registryAccess()), effectiveMask)
                : base;
        entity.load(input);
        //? } else {
        //CompoundTag input = effectiveMask != 0 ? PatchingCompoundTag.of(tag, effectiveMask) : tag;
        //entity.load(input);
        //? }
        entity.setUUID(savedUuid);
    }

    static boolean modifyEntitySelectiveSingle(
            Entity entity,
            @Nullable String modifiedTopKey,
            boolean precheckNoOp,
            Predicate<CompoundTag> mutator
    ) {
        if (entity == null || entity instanceof Player) {
            return false;
        }
        MinecraftServer server = TurboServerAccess.serverOf(entity);
        int excludedMask = (modifiedTopKey != null && TurboConfig.isNbtFilterEnabled(server))
                ? SelectiveNbtKeys.computeExcludedEntityMaskSingle(entity, modifiedTopKey)
                : 0;
        if (precheckNoOp && modifiedTopKey != null && excludedMask != 0) {
            CompoundTag pre = EntityNbtFilterBridge.saveFilteredSingle(entity, modifiedTopKey);
            if (!mutator.test(pre)) {
                return false;
            }
            int saveMask = excludedMask | SelectiveNbtKeys.keyBit(modifiedTopKey);
            CompoundTag working = saveEntityExcluding(entity, saveMask);
            if (pre.contains(modifiedTopKey)) {
                working.put(modifiedTopKey, pre.get(modifiedTopKey));
            } else {
                working.remove(modifiedTopKey);
            }
            loadEntityExcluding(entity, working, excludedMask);
            return true;
        }
        CompoundTag working = saveEntityExcluding(entity, excludedMask);
        if (!mutator.test(working)) {
            return false;
        }
        loadEntityExcluding(entity, working, excludedMask);
        return true;
    }

    static int writeEntityDeathLootTable(Entity entity, @Nullable String newId) {
        if (!(entity instanceof Mob)
                || !RegistryOpsCache.usesVanillaLoad(entity)
                || !(((Object) entity) instanceof AccessorMob acc)) {
            return -1;
        }
        return TurboItemNbtCompat.writeMobDeathLootTable(acc, newId);
    }

    static boolean modifyEntitySelective(
            Entity entity,
            @Nullable Set<String> modifiedTopKeys,
            Predicate<CompoundTag> mutator
    ) {
        if (entity == null || entity instanceof Player) {
            return false;
        }
        MinecraftServer server = TurboServerAccess.serverOf(entity);
        int excludedMask = (modifiedTopKeys != null && TurboConfig.isNbtFilterEnabled(server))
                ? SelectiveNbtKeys.computeExcludedEntityMask(entity, modifiedTopKeys)
                : 0;
        CompoundTag working = saveEntityExcluding(entity, excludedMask);
        if (!mutator.test(working)) {
            return false;
        }
        loadEntityExcluding(entity, working, excludedMask);
        return true;
    }

    static boolean modifyBlockEntitySelectiveSingle(
            ServerLevel level,
            BlockPos pos,
            BlockEntity be,
            @Nullable String modifiedTopKey,
            boolean precheckNoOp,
            Predicate<CompoundTag> mutator
    ) {
        if (be == null || level == null) {
            return false;
        }
        //? if >=1.21.6 {
        boolean filterEnabled = TurboConfig.isNbtFilterEnabled(level.getServer());
        boolean canSkipItems = modifiedTopKey != null
                && !"Items".equals(modifiedTopKey)
                && !"LootTable".equals(modifiedTopKey)
                && !"LootTableSeed".equals(modifiedTopKey)
                && !"components".equals(modifiedTopKey)
                && ((Object) be) instanceof InvokerBaseContainerBlockEntity
                && RegistryOpsCache.isVanillaMinecraftClass(be.getClass())
                && (!(be instanceof RandomizableContainer rc) || rc.getLootTable() == null)
                && filterEnabled;
        if (precheckNoOp && modifiedTopKey != null && filterEnabled) {
            CompoundTag pre = BlockEntityNbtFilter.saveBlockEntityFilteredSingle(be, level.registryAccess(), modifiedTopKey);
            if (!mutator.test(pre)) {
                return false;
            }
            NonNullList<ItemStack> savedItems = null;
            InvokerBaseContainerBlockEntity inv = null;
            if (canSkipItems) {
                inv = (InvokerBaseContainerBlockEntity) (Object) be;
                savedItems = inv.dpturbo$getItems();
            }
            TagValueOutput out = RegistryOpsCache.createTagValueOutput(level.registryAccess());
            boolean excludeItemsOnSave = canSkipItems
                    || ("Items".equals(modifiedTopKey) && ((Object) be) instanceof InvokerBaseContainerBlockEntity);
            if (excludeItemsOnSave) {
                be.saveWithFullMetadata(ExcludingValueOutput.of(out, SelectiveNbtKeys.BIT_ITEMS));
            } else {
                be.saveWithFullMetadata(out);
            }
            CompoundTag working = out.buildResult();
            if (pre.contains(modifiedTopKey)) {
                working.put(modifiedTopKey, pre.get(modifiedTopKey));
            } else {
                working.remove(modifiedTopKey);
            }
            ValueInput in = RegistryOpsCache.createTagValueInput(level.registryAccess(), working);
            be.loadWithComponents(in);
            if (canSkipItems) {
                inv.dpturbo$setItems(savedItems);
            }
            be.setChanged();
            BlockState bs = level.getBlockState(pos);
            level.sendBlockUpdated(be.getBlockPos(), bs, bs, 3);
            return true;
        }
        if (canSkipItems) {
            InvokerBaseContainerBlockEntity inv = (InvokerBaseContainerBlockEntity) (Object) be;
            NonNullList<ItemStack> savedItems = inv.dpturbo$getItems();
            TagValueOutput out = RegistryOpsCache.createTagValueOutput(level.registryAccess());
            be.saveWithFullMetadata(ExcludingValueOutput.of(out, SelectiveNbtKeys.BIT_ITEMS));
            CompoundTag partial = out.buildResult();
            if (!mutator.test(partial)) {
                return false;
            }
            ValueInput in = RegistryOpsCache.createTagValueInput(level.registryAccess(), partial);
            be.loadWithComponents(in);
            inv.dpturbo$setItems(savedItems);
            be.setChanged();
            BlockState bs = level.getBlockState(pos);
            level.sendBlockUpdated(be.getBlockPos(), bs, bs, 3);
            return true;
        }
        TagValueOutput out = RegistryOpsCache.createTagValueOutput(level.registryAccess());
        be.saveWithFullMetadata(out);
        CompoundTag full = out.buildResult();
        if (!mutator.test(full)) {
            return false;
        }
        ValueInput in = RegistryOpsCache.createTagValueInput(level.registryAccess(), full);
        be.loadWithComponents(in);
        be.setChanged();
        BlockState bs = level.getBlockState(pos);
        level.sendBlockUpdated(be.getBlockPos(), bs, bs, 3);
        return true;
        //? } else {
        //CompoundTag full = TurboItemNbtCompat.saveBlockEntityFullMetadataFallback(be, level.registryAccess());
        //if (!mutator.test(full)) {
        //    return false;
        //}
        //TurboItemNbtCompat.loadBlockEntityFullMetadataFallback(be, full, level.registryAccess());
        //be.setChanged();
        //BlockState bs = level.getBlockState(pos);
        //level.sendBlockUpdated(be.getBlockPos(), bs, bs, 3);
        //return true;
        //? }
    }
}
