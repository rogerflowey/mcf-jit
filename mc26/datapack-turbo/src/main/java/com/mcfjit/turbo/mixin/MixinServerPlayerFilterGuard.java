package com.mcfjit.turbo.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import com.mcfjit.turbo.nbt.FilteringValueOutput;
import net.minecraft.world.level.storage.ValueOutput;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.stats.ServerRecipeBook;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/**
 * Skips eager pre-computations in {@code ServerPlayer.addAdditionalSaveData(...)}
 * ({@code ServerRecipeBook.pack/toNbt}, {@code RootVehicle}, and {@code ender_pearls})
 * when the filtered output does not want the corresponding key.
 */
@Mixin(ServerPlayer.class)
public abstract class MixinServerPlayerFilterGuard {


    @WrapOperation(
            method = "addAdditionalSaveData(Lnet/minecraft/world/level/storage/ValueOutput;)V",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/stats/ServerRecipeBook;pack()Lnet/minecraft/stats/ServerRecipeBook$Packed;"
            )
    )
    private ServerRecipeBook.Packed dpturbo$skipRecipeBookPackIfUnwanted(
            ServerRecipeBook instance,
            Operation<ServerRecipeBook.Packed> original,
            @Local(argsOnly = true) ValueOutput output
    ) {
        if (FilteringValueOutput.shouldSkipKey(output, "recipeBook")) {
            return null;
        }
        return original.call(instance);
    }

    @Inject(
            method = "saveParentVehicle(Lnet/minecraft/world/level/storage/ValueOutput;)V",
            at = @At("HEAD"),
            cancellable = true
    )
    private void dpturbo$skipSaveParentVehicleIfUnwanted(ValueOutput output, CallbackInfo ci) {
        if (FilteringValueOutput.shouldSkipKey(output, "RootVehicle")) {
            ci.cancel();
        }
    }

    @Inject(
            method = "saveEnderPearls(Lnet/minecraft/world/level/storage/ValueOutput;)V",
            at = @At("HEAD"),
            cancellable = true
    )
    private void dpturbo$skipSaveEnderPearlsIfUnwanted(ValueOutput output, CallbackInfo ci) {
        if (FilteringValueOutput.shouldSkipKey(output, "ender_pearls")) {
            ci.cancel();
        }
    }
}
