package com.mcfjit.turbo.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
//? if >=1.21.6 {
import com.mcfjit.turbo.nbt.FilteringValueOutput;
import net.minecraft.stats.RecipeBookSettings;
import net.minecraft.world.level.storage.ValueOutput;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import java.util.List;
//? } else if >=1.21.2 {
//import com.mcfjit.turbo.nbt.FilteringCompoundTag;
//import net.minecraft.nbt.CompoundTag;
//import org.spongepowered.asm.mixin.injection.Inject;
//import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
//? } else {
//import com.mcfjit.turbo.nbt.FilteringCompoundTag;
//import net.minecraft.nbt.CompoundTag;
//import net.minecraft.world.entity.Entity;
//? }
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.stats.ServerRecipeBook;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/**
 * Skips eager pre-computations in {@code ServerPlayer.addAdditionalSaveData(...)}
 * ({@code ServerRecipeBook.pack/toNbt}, {@code RootVehicle}, and {@code ender_pearls})
 * when the filtered output does not want the corresponding key (ADR-6).
 * <p>
 * Returns a non-null immutable empty {@link ServerRecipeBook.Packed} on MC &gt;=1.21.6
 * (never {@code null}) and a fresh non-shared empty {@link net.minecraft.nbt.CompoundTag}
 * on MC &lt;1.21.6 to preserve contracts for downstream wrappers.
 */
@Mixin(ServerPlayer.class)
public abstract class MixinServerPlayerFilterGuard {

    //? if >=1.21.6 {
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
    //? } else if >=1.21.2 {
    //@WrapOperation(
    //        method = "addAdditionalSaveData(Lnet/minecraft/nbt/CompoundTag;)V",
    //        at = @At(
    //                value = "INVOKE",
    //                target = "Lnet/minecraft/stats/ServerRecipeBook;toNbt()Lnet/minecraft/nbt/CompoundTag;"
    //        )
    //)
    //private CompoundTag dpturbo$skipRecipeBookToNbtIfUnwanted(
    //        ServerRecipeBook instance,
    //        Operation<CompoundTag> original,
    //        @Local(argsOnly = true) CompoundTag output
    //) {
    //    if (FilteringCompoundTag.shouldSkipKey(output, "recipeBook")) {
    //        return new CompoundTag();
    //    }
    //    return original.call(instance);
    //}
    //
    //@Inject(
    //        method = "saveParentVehicle(Lnet/minecraft/nbt/CompoundTag;)V",
    //        at = @At("HEAD"),
    //        cancellable = true
    //)
    //private void dpturbo$skipSaveParentVehicleIfUnwanted(CompoundTag output, CallbackInfo ci) {
    //    if (FilteringCompoundTag.shouldSkipKey(output, "RootVehicle")) {
    //        ci.cancel();
    //    }
    //}
    //
    //@Inject(
    //        method = "saveEnderPearls(Lnet/minecraft/nbt/CompoundTag;)V",
    //        at = @At("HEAD"),
    //        cancellable = true
    //)
    //private void dpturbo$skipSaveEnderPearlsIfUnwanted(CompoundTag output, CallbackInfo ci) {
    //    if (FilteringCompoundTag.shouldSkipKey(output, "ender_pearls")) {
    //        ci.cancel();
    //    }
    //}
    //? } else {
    //@WrapOperation(
    //        method = "addAdditionalSaveData(Lnet/minecraft/nbt/CompoundTag;)V",
    //        at = @At(
    //                value = "INVOKE",
    //                target = "Lnet/minecraft/stats/ServerRecipeBook;toNbt()Lnet/minecraft/nbt/CompoundTag;"
    //        )
    //)
    //private CompoundTag dpturbo$skipRecipeBookToNbtIfUnwanted(
    //        ServerRecipeBook instance,
    //        Operation<CompoundTag> original,
    //        @Local(argsOnly = true) CompoundTag output
    //) {
    //    if (FilteringCompoundTag.shouldSkipKey(output, "recipeBook")) {
    //        return new CompoundTag();
    //    }
    //    return original.call(instance);
    //}
    //
    //@WrapOperation(
    //        method = "addAdditionalSaveData(Lnet/minecraft/nbt/CompoundTag;)V",
    //        at = @At(
    //                value = "INVOKE",
    //                target = "Lnet/minecraft/server/level/ServerPlayer;getVehicle()Lnet/minecraft/world/entity/Entity;"
    //        )
    //)
    //private Entity dpturbo$skipRootVehicleIfUnwanted(
    //        ServerPlayer instance,
    //        Operation<Entity> original,
    //        @Local(argsOnly = true) CompoundTag output
    //) {
    //    if (FilteringCompoundTag.shouldSkipKey(output, "RootVehicle")) {
    //        return null;
    //    }
    //    return original.call(instance);
    //}
    //? }
}
