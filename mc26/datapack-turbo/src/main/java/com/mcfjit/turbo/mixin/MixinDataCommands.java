package com.mcfjit.turbo.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import com.llamalad7.mixinextras.sugar.Share;
import com.llamalad7.mixinextras.sugar.ref.LocalRef;
import com.mcfjit.turbo.TurboConfig;
import com.mcfjit.turbo.TurboServerAccess;
import com.mcfjit.turbo.TurboStats;
import com.mcfjit.turbo.nbt.EntityNbtFilterBridge;
import com.mcfjit.turbo.nbt.SelectiveNbtKeys;
import net.minecraft.commands.arguments.NbtPathArgument;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.commands.data.DataAccessor;
import net.minecraft.server.commands.data.DataCommands;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.Player;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;

import java.util.Set;

/**
 * Accelerates both read-only and selective read-modify-write Vanilla entity NBT queries in {@link DataCommands}:
 * <ul>
 *   <li>{@link DataCommands#getSingleTag}</li>
 *   <li>{@code DataCommands.resolveSourcePath}</li>
 *   <li>{@code DataCommands.manipulateData}, {@code removeData}, and {@code mergeData}
 *       via {@code ExcludingValueOutput} + {@code PatchingValueInput} selective serialization &amp;
 *       deserialization, using per-invocation MixinExtras {@link Share} stack locals (exception-safe,
 *       re-entrancy-safe, zero ThreadLocal leaks).</li>
 * </ul>
 */
@Mixin(DataCommands.class)
public abstract class MixinDataCommands {

    @Unique
    private static final class PendingSelectiveWrite {
        final Entity entity;
        final CompoundTag tag;
        final int excludedMask;
        final boolean matchAnyTag;

        PendingSelectiveWrite(Entity entity, CompoundTag tag, int excludedMask, boolean matchAnyTag) {
            this.entity = entity;
            this.tag = tag;
            this.excludedMask = excludedMask;
            this.matchAnyTag = matchAnyTag;
        }

        int matchMask(Entity entity, CompoundTag data) {
            if (this.excludedMask != 0 && this.entity == entity && (this.matchAnyTag || this.tag == data)) {
                return this.excludedMask;
            }
            return 0;
        }
    }

    @WrapOperation(
            method = "getSingleTag(Lnet/minecraft/commands/arguments/NbtPathArgument$NbtPath;Lnet/minecraft/server/commands/data/DataAccessor;)Lnet/minecraft/nbt/Tag;",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/server/commands/data/DataAccessor;getData()Lnet/minecraft/nbt/CompoundTag;"
            )
    )
    private static CompoundTag dpturbo$filterGetSingleTag(
            DataAccessor instance,
            Operation<CompoundTag> original,
            @Local(argsOnly = true) NbtPathArgument.NbtPath path
    ) {
        if (instance instanceof AccessorEntityDataAccessor entityAcc) {
            Entity entity = entityAcc.dpturbo$getEntity();
            MinecraftServer server = TurboServerAccess.serverOf(entity);
            if (TurboConfig.isNbtFilterEnabled(server)) {
                String topKey = EntityNbtFilterBridge.extractTopLevelKey(path);
                if (topKey != null) {
                    return EntityNbtFilterBridge.saveForTopKey(entity, topKey);
                }
                TurboStats.recordNbtUnfilteredFallback(server);
            }
        }
        return original.call(instance);
    }

    @WrapOperation(
            //? if >=26.3 {
            method = "resolveSourcePath(Lcom/mojang/brigadier/context/CommandContext;Lnet/minecraft/server/commands/ArgProvider;)Ljava/util/List;",
            //? } else {
            //method = "resolveSourcePath(Lcom/mojang/brigadier/context/CommandContext;Lnet/minecraft/server/commands/data/DataCommands$DataProvider;)Ljava/util/List;",
            //? }
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/server/commands/data/DataAccessor;getData()Lnet/minecraft/nbt/CompoundTag;"
            )
    )
    private static CompoundTag dpturbo$filterResolveSourcePath(
            DataAccessor instance,
            Operation<CompoundTag> original,
            @Local NbtPathArgument.NbtPath path
    ) {
        if (instance instanceof AccessorEntityDataAccessor entityAcc) {
            Entity entity = entityAcc.dpturbo$getEntity();
            MinecraftServer server = TurboServerAccess.serverOf(entity);
            if (TurboConfig.isNbtFilterEnabled(server)) {
                String topKey = EntityNbtFilterBridge.extractTopLevelKey(path);
                if (topKey != null) {
                    return EntityNbtFilterBridge.saveForTopKey(entity, topKey);
                }
                TurboStats.recordNbtUnfilteredFallback(server);
            }
        }
        return original.call(instance);
    }

    @WrapOperation(
            //? if >=26.3 {
            method = "manipulateData(Lcom/mojang/brigadier/context/CommandContext;Lnet/minecraft/server/commands/ArgProvider;Lnet/minecraft/server/commands/data/DataCommands$DataManipulator;Ljava/util/List;)I",
            //? } else {
            //method = "manipulateData(Lcom/mojang/brigadier/context/CommandContext;Lnet/minecraft/server/commands/data/DataCommands$DataProvider;Lnet/minecraft/server/commands/data/DataCommands$DataManipulator;Ljava/util/List;)I",
            //? }
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/server/commands/data/DataAccessor;getData()Lnet/minecraft/nbt/CompoundTag;"
            )
    )
    private static CompoundTag dpturbo$selectiveSaveManipulateData(
            DataAccessor instance,
            Operation<CompoundTag> original,
            @Local NbtPathArgument.NbtPath targetPath,
            @Share("pendingWrite") LocalRef<PendingSelectiveWrite> pendingRef
    ) {
        pendingRef.set(null);
        if (instance instanceof AccessorEntityDataAccessor entityAcc) {
            Entity entity = entityAcc.dpturbo$getEntity();
            if (!(entity instanceof Player) && TurboConfig.isNbtFilterEnabled(TurboServerAccess.serverOf(entity))) {
                String topKey = EntityNbtFilterBridge.extractTopLevelKey(targetPath);
                int excludedMask = SelectiveNbtKeys.computeExcludedEntityMaskSingle(entity, topKey);
                if (excludedMask != 0) {
                    CompoundTag partial = EntityNbtFilterBridge.saveEntityExcluding(entity, excludedMask);
                    pendingRef.set(new PendingSelectiveWrite(entity, partial, excludedMask, false));
                    return partial;
                }
            }
        }
        return original.call(instance);
    }

    @WrapOperation(
            //? if >=26.3 {
            method = "manipulateData(Lcom/mojang/brigadier/context/CommandContext;Lnet/minecraft/server/commands/ArgProvider;Lnet/minecraft/server/commands/data/DataCommands$DataManipulator;Ljava/util/List;)I",
            //? } else {
            //method = "manipulateData(Lcom/mojang/brigadier/context/CommandContext;Lnet/minecraft/server/commands/data/DataCommands$DataProvider;Lnet/minecraft/server/commands/data/DataCommands$DataManipulator;Ljava/util/List;)I",
            //? }
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/server/commands/data/DataAccessor;setData(Lnet/minecraft/nbt/CompoundTag;)V"
            )
    )
    private static void dpturbo$selectiveLoadManipulateData(
            DataAccessor instance,
            CompoundTag data,
            Operation<Void> original,
            @Share("pendingWrite") LocalRef<PendingSelectiveWrite> pendingRef
    ) {
        PendingSelectiveWrite pending = pendingRef.get();
        pendingRef.set(null);
        if (pending != null && instance instanceof AccessorEntityDataAccessor entityAcc) {
            Entity entity = entityAcc.dpturbo$getEntity();
            int excludedMask = pending.matchMask(entity, data);
            if (excludedMask != 0 && !(entity instanceof Player)) {
                EntityNbtFilterBridge.loadEntityExcluding(entity, data, excludedMask);
                return;
            }
        }
        original.call(instance, data);
    }

    @WrapOperation(
            method = "removeData(Lnet/minecraft/commands/CommandSourceStack;Lnet/minecraft/server/commands/data/DataAccessor;Lnet/minecraft/commands/arguments/NbtPathArgument$NbtPath;)I",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/server/commands/data/DataAccessor;getData()Lnet/minecraft/nbt/CompoundTag;"
            )
    )
    private static CompoundTag dpturbo$selectiveSaveRemoveData(
            DataAccessor instance,
            Operation<CompoundTag> original,
            @Local(argsOnly = true) NbtPathArgument.NbtPath path,
            @Share("pendingWrite") LocalRef<PendingSelectiveWrite> pendingRef
    ) {
        pendingRef.set(null);
        if (instance instanceof AccessorEntityDataAccessor entityAcc) {
            Entity entity = entityAcc.dpturbo$getEntity();
            if (!(entity instanceof Player) && TurboConfig.isNbtFilterEnabled(TurboServerAccess.serverOf(entity))) {
                String topKey = EntityNbtFilterBridge.extractTopLevelKey(path);
                int excludedMask = SelectiveNbtKeys.computeExcludedEntityMaskSingle(entity, topKey);
                if (excludedMask != 0) {
                    CompoundTag partial = EntityNbtFilterBridge.saveEntityExcluding(entity, excludedMask);
                    pendingRef.set(new PendingSelectiveWrite(entity, partial, excludedMask, false));
                    return partial;
                }
            }
        }
        return original.call(instance);
    }

    @WrapOperation(
            method = "removeData(Lnet/minecraft/commands/CommandSourceStack;Lnet/minecraft/server/commands/data/DataAccessor;Lnet/minecraft/commands/arguments/NbtPathArgument$NbtPath;)I",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/server/commands/data/DataAccessor;setData(Lnet/minecraft/nbt/CompoundTag;)V"
            )
    )
    private static void dpturbo$selectiveLoadRemoveData(
            DataAccessor instance,
            CompoundTag data,
            Operation<Void> original,
            @Share("pendingWrite") LocalRef<PendingSelectiveWrite> pendingRef
    ) {
        PendingSelectiveWrite pending = pendingRef.get();
        pendingRef.set(null);
        if (pending != null && instance instanceof AccessorEntityDataAccessor entityAcc) {
            Entity entity = entityAcc.dpturbo$getEntity();
            int excludedMask = pending.matchMask(entity, data);
            if (excludedMask != 0 && !(entity instanceof Player)) {
                EntityNbtFilterBridge.loadEntityExcluding(entity, data, excludedMask);
                return;
            }
        }
        original.call(instance, data);
    }

    @WrapOperation(
            method = "mergeData(Lnet/minecraft/commands/CommandSourceStack;Lnet/minecraft/server/commands/data/DataAccessor;Lnet/minecraft/nbt/CompoundTag;)I",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/server/commands/data/DataAccessor;getData()Lnet/minecraft/nbt/CompoundTag;"
            )
    )
    private static CompoundTag dpturbo$selectiveSaveMergeData(
            DataAccessor instance,
            Operation<CompoundTag> original,
            @Local(argsOnly = true) CompoundTag patch,
            @Share("pendingWrite") LocalRef<PendingSelectiveWrite> pendingRef
    ) {
        pendingRef.set(null);
        if (instance instanceof AccessorEntityDataAccessor entityAcc && patch != null && !patch.isEmpty()) {
            Entity entity = entityAcc.dpturbo$getEntity();
            if (!(entity instanceof Player) && TurboConfig.isNbtFilterEnabled(TurboServerAccess.serverOf(entity))) {
                Set<String> keys = patch.keySet();
                int excludedMask = SelectiveNbtKeys.computeExcludedEntityMask(entity, keys);
                if (excludedMask != 0) {
                    CompoundTag partial = EntityNbtFilterBridge.saveEntityExcluding(entity, excludedMask);
                    pendingRef.set(new PendingSelectiveWrite(entity, partial, excludedMask, true));
                    return partial;
                }
            }
        }
        return original.call(instance);
    }

    @WrapOperation(
            method = "mergeData(Lnet/minecraft/commands/CommandSourceStack;Lnet/minecraft/server/commands/data/DataAccessor;Lnet/minecraft/nbt/CompoundTag;)I",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/server/commands/data/DataAccessor;setData(Lnet/minecraft/nbt/CompoundTag;)V"
            )
    )
    private static void dpturbo$selectiveLoadMergeData(
            DataAccessor instance,
            CompoundTag data,
            Operation<Void> original,
            @Share("pendingWrite") LocalRef<PendingSelectiveWrite> pendingRef
    ) {
        PendingSelectiveWrite pending = pendingRef.get();
        pendingRef.set(null);
        if (pending != null && instance instanceof AccessorEntityDataAccessor entityAcc) {
            Entity entity = entityAcc.dpturbo$getEntity();
            int excludedMask = pending.matchMask(entity, data);
            if (excludedMask != 0 && !(entity instanceof Player)) {
                EntityNbtFilterBridge.loadEntityExcluding(entity, data, excludedMask);
                return;
            }
        }
        original.call(instance, data);
    }
}
