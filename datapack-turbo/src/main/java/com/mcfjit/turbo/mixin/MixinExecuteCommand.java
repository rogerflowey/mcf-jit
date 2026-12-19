package com.mcfjit.turbo.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import com.mcfjit.turbo.TurboConfig;
import com.mcfjit.turbo.TurboStats;
import com.mcfjit.turbo.nbt.EntityNbtFilterBridge;
import net.minecraft.commands.arguments.NbtPathArgument;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.commands.ExecuteCommand;
import net.minecraft.server.commands.data.DataAccessor;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/**
 * Accelerates Vanilla {@code execute if/unless data entity <target> <path>} by serializing only
 * the single required top-level key when {@link EntityNbtFilterBridge#extractTopLevelKey} succeeds.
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
        if (TurboConfig.isNbtFilterEnabled() && instance instanceof AccessorEntityDataAccessor entityAcc) {
            java.util.Set<String> keys = EntityNbtFilterBridge.extractTopLevelKeysForMatch(path);
            if (keys != null) {
                return EntityNbtFilterBridge.saveForMatchPath(entityAcc.dpturbo$getEntity(), path);
            }
            TurboStats.recordNbtUnfilteredFallback();
        }
        return original.call(instance);
    }
}
