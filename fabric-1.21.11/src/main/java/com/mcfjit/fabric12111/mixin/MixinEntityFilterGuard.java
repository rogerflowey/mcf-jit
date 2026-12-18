package com.mcfjit.fabric12111.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import com.mcfjit.fabric12111.FilteringValueOutput;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.storage.ValueOutput;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/**
 * Skips recursive {@code passenger.saveAsPassenger(...)} iteration in {@link Entity#saveWithoutId(ValueOutput)}
 * when {@link FilteringValueOutput} does not want {@code "Passengers"}.
 */
@Mixin(Entity.class)
public abstract class MixinEntityFilterGuard {

    @WrapOperation(
            method = "saveWithoutId(Lnet/minecraft/world/level/storage/ValueOutput;)V",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/world/entity/Entity;isVehicle()Z")
    )
    private boolean mcfjit$skipPassengersIfUnwanted(
            Entity instance,
            Operation<Boolean> original,
            @Local(argsOnly = true) ValueOutput output
    ) {
        if (FilteringValueOutput.shouldSkipKey(output, "Passengers")) {
            return false;
        }
        return original.call(instance);
    }
}
