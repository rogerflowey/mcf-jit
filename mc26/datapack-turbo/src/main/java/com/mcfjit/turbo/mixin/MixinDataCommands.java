package com.mcfjit.turbo.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import com.mcfjit.turbo.TurboConfig;
import com.mcfjit.turbo.TurboServerAccess;
import com.mcfjit.turbo.TurboStats;
import com.mcfjit.turbo.nbt.EntityNbtFilterBridge;
import net.minecraft.commands.arguments.NbtPathArgument;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.commands.data.DataAccessor;
import net.minecraft.server.commands.data.DataCommands;
import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/**
 * Accelerates read-only Vanilla entity NBT queries in {@link DataCommands}:
 * <ul>
 *   <li>{@link DataCommands#getSingleTag}</li>
 *   <li>{@code DataCommands.resolveSourcePath}</li>
 * </ul>
 */
@Mixin(DataCommands.class)
public abstract class MixinDataCommands {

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
}
