package com.mcfjit.turbo.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import com.mcfjit.turbo.nbt.FilteringValueOutput;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.stats.RecipeBookSettings;
import net.minecraft.stats.ServerRecipeBook;
import net.minecraft.world.level.storage.ValueOutput;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.List;

/**
 * Skips eager pre-computations in {@code ServerPlayer.addAdditionalSaveData(...)}
 * ({@code ServerRecipeBook.pack}, {@code RootVehicle}, and {@code ender_pearls})
 * when the filtered output does not want the corresponding key (ADR-6).
 * <p>
 * Returns a non-null immutable empty {@link ServerRecipeBook.Packed} instead of {@code null}
 * to preserve {@code @NotNull} contracts for downstream wrappers.
 */
@Mixin(ServerPlayer.class)
public abstract class MixinServerPlayerFilterGuard {

    @Unique
    private static volatile ServerRecipeBook.Packed dpturbo$emptyRecipeBook;

    @Unique
    private static ServerRecipeBook.Packed dpturbo$getEmptyRecipeBook() {
        ServerRecipeBook.Packed packed = dpturbo$emptyRecipeBook;
        if (packed == null) {
            packed = new ServerRecipeBook.Packed(new RecipeBookSettings(), List.of(), List.of());
            dpturbo$emptyRecipeBook = packed;
        }
        return packed;
    }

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
            return dpturbo$getEmptyRecipeBook();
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
