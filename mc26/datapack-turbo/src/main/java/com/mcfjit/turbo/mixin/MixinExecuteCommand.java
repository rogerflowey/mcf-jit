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
import net.minecraft.server.commands.ExecuteCommand;
import net.minecraft.server.commands.data.DataAccessor;
import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

import java.util.Set;

/**
 * Accelerates Vanilla {@code execute if/unless data entity <target> <path>} by extracting the
 * cached required top-level key(s) ONCE from {@code NbtPath} and serializing only those keys
 * via {@link EntityNbtFilterBridge#saveForMatchKeys}.
 */
@Mixin(ExecuteCommand.class)
public abstract class MixinExecuteCommand {

    @WrapOperation(
            method = "checkMatchingData(Lnet/minecraft/server/commands/data/DataAccessor;Lnet/minecraft/commands/arguments/NbtPathArgument$NbtPath;)I",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/server/commands/data/DataAccessor;getData()Lnet/minecraft/nbt/CompoundTag;"
            )
    )
    private static CompoundTag dpturbo$filterCheckMatchingData(
            DataAccessor instance,
            Operation<CompoundTag> original,
            @Local(argsOnly = true) NbtPathArgument.NbtPath path
    ) {
        if (instance instanceof AccessorEntityDataAccessor entityAcc) {
            Entity entity = entityAcc.dpturbo$getEntity();
            MinecraftServer server = TurboServerAccess.serverOf(entity);
            if (TurboConfig.isNbtFilterEnabled(server)) {
                Set<String> keys = EntityNbtFilterBridge.extractTopLevelKeysForMatch(path);
                if (keys != null) {
                    return EntityNbtFilterBridge.saveForMatchKeys(entity, keys);
                }
                TurboStats.recordNbtUnfilteredFallback(server);
            }
        }
        return original.call(instance);
    }
}
