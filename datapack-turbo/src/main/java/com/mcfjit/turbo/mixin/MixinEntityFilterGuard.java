package com.mcfjit.turbo.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
//? if >=1.21.6 {
import com.mcfjit.turbo.nbt.FilteringValueOutput;
import net.minecraft.world.level.storage.ValueOutput;
//? } else {
//import com.mcfjit.turbo.nbt.FilteringCompoundTag;
//import net.minecraft.nbt.CompoundTag;
//? }
import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/**
 * Skips recursive {@code passenger.saveAsPassenger(...)} iteration in {@code Entity.saveWithoutId(...)}
 * when the output does not want {@code "Passengers"}.
 */
@Mixin(Entity.class)
public abstract class MixinEntityFilterGuard {

    //? if >=1.21.6 {
    @WrapOperation(
            method = "saveWithoutId(Lnet/minecraft/world/level/storage/ValueOutput;)V",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/world/entity/Entity;isVehicle()Z")
    )
    private boolean dpturbo$skipPassengersIfUnwanted(
            Entity instance,
            Operation<Boolean> original,
            @Local(argsOnly = true) ValueOutput output
    ) {
        if (FilteringValueOutput.shouldSkipKey(output, "Passengers")) {
            return false;
        }
        return original.call(instance);
    }
    //? } else {
    //@WrapOperation(
    //        method = "saveWithoutId(Lnet/minecraft/nbt/CompoundTag;)Lnet/minecraft/nbt/CompoundTag;",
    //        at = @At(value = "INVOKE", target = "Lnet/minecraft/world/entity/Entity;isVehicle()Z")
    //)
    //private boolean dpturbo$skipPassengersIfUnwanted(
    //        Entity instance,
    //        Operation<Boolean> original,
    //        @Local(argsOnly = true) CompoundTag output
    //) {
    //    if (FilteringCompoundTag.shouldSkipKey(output, "Passengers")) {
    //        return false;
    //    }
    //    return original.call(instance);
    //}
    //? }
}
