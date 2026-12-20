package com.mcfjit.turbo.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import com.mcfjit.turbo.nbt.FilteringValueOutput;
import net.minecraft.world.level.storage.ValueOutput;
import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;

import java.util.Set;

/**
 * Skips eager {@code Tags} serialization ({@code List.copyOf(this.tags)}) and recursive
 * {@code passenger.saveAsPassenger(...)} iteration in {@code Entity.saveWithoutId(...)}
 * when the output does not want {@code "Tags"} or {@code "Passengers"}.
 * <p>
 * Strictly guards {@code Set.isEmpty()} by field identity ({@code instance == this.tags})
 * so unrelated {@code Set.isEmpty()} calls (Vanilla or modded) can never be swallowed.
 */
@Mixin(Entity.class)
public abstract class MixinEntityFilterGuard {

    @Shadow
    @Final
    private Set<String> tags;

    @WrapOperation(
            method = "saveWithoutId(Lnet/minecraft/world/level/storage/ValueOutput;)V",
            at = @At(value = "INVOKE", target = "Ljava/util/Set;isEmpty()Z")
    )
    private boolean dpturbo$skipTagsIfUnwanted(
            Set<?> instance,
            Operation<Boolean> original,
            @Local(argsOnly = true) ValueOutput output
    ) {
        if (instance == this.tags && FilteringValueOutput.shouldSkipKey(output, "Tags")) {
            return true;
        }
        return original.call(instance);
    }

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
}
