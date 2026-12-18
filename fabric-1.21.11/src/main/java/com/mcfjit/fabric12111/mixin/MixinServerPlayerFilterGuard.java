package com.mcfjit.fabric12111.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import com.mcfjit.fabric12111.FilteringValueOutput;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.stats.ServerRecipeBook;
import net.minecraft.world.level.storage.ValueOutput;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Skips eager pre-computations in {@link ServerPlayer#addAdditionalSaveData(ValueOutput)}
 * ({@code ServerRecipeBook.pack()}, {@code saveParentVehicle}, and {@code saveEnderPearls})
 * when {@link FilteringValueOutput} does not want {@code "recipeBook"}, {@code "RootVehicle"},
 * or {@code "ender_pearls"}.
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
    private ServerRecipeBook.Packed mcfjit$skipRecipeBookPackIfUnwanted(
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
    private void mcfjit$skipSaveParentVehicleIfUnwanted(ValueOutput output, CallbackInfo ci) {
        if (FilteringValueOutput.shouldSkipKey(output, "RootVehicle")) {
            ci.cancel();
        }
    }

    @Inject(
            method = "saveEnderPearls(Lnet/minecraft/world/level/storage/ValueOutput;)V",
            at = @At("HEAD"),
            cancellable = true
    )
    private void mcfjit$skipSaveEnderPearlsIfUnwanted(ValueOutput output, CallbackInfo ci) {
        if (FilteringValueOutput.shouldSkipKey(output, "ender_pearls")) {
            ci.cancel();
        }
    }
}
