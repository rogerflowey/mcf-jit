package com.mcfjit.turbo.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import com.mcfjit.turbo.nbt.FilteringCompoundTag;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/**
 * Skips recursive passenger serialization in {@link Entity#saveWithoutId(CompoundTag)}
 * when {@link FilteringCompoundTag} does not want {@code "Passengers"}.
 */
@Mixin(Entity.class)
public abstract class MixinEntityFilterGuard {

    @WrapOperation(
            method = "saveWithoutId(Lnet/minecraft/nbt/CompoundTag;)Lnet/minecraft/nbt/CompoundTag;",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/world/entity/Entity;isVehicle()Z")
    )
    private boolean dpturbo$skipPassengersIfUnwanted(
            Entity instance,
            Operation<Boolean> original,
            @Local(argsOnly = true) CompoundTag tag
    ) {
        if (FilteringCompoundTag.shouldSkipKey(tag, "Passengers")) {
            return false;
        }
        return original.call(instance);
    }
}
