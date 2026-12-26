package com.mcfjit.turbo.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
//? if >=1.21.6 {
import com.mcfjit.turbo.nbt.FilteringValueOutput;
import com.mcfjit.turbo.nbt.PatchingValueInput;
import com.mcfjit.turbo.nbt.SelectiveNbtKeys;
import net.minecraft.network.chat.Component;
import net.minecraft.world.item.component.CustomData;
import net.minecraft.world.level.storage.ValueInput;
import net.minecraft.world.level.storage.ValueOutput;
import org.objectweb.asm.Opcodes;
//? } else if >=1.21.2 {
//import com.mcfjit.turbo.nbt.FilteringCompoundTag;
//import com.mcfjit.turbo.nbt.PatchingCompoundTag;
//import com.mcfjit.turbo.nbt.SelectiveNbtKeys;
//import net.minecraft.nbt.CompoundTag;
//import net.minecraft.network.chat.Component;
//import net.minecraft.network.syncher.EntityDataAccessor;
//import net.minecraft.network.syncher.SynchedEntityData;
//import java.util.Optional;
//? } else {
//import com.mcfjit.turbo.nbt.FilteringCompoundTag;
//import net.minecraft.nbt.CompoundTag;
//? }
import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;

import java.util.Set;

/**
 * Skips eager {@code Tags} serialization ({@code List.copyOf(this.tags)} / {@code ListTag}
 * allocation) and recursive {@code passenger.saveAsPassenger(...)} iteration in
 * {@code Entity.saveWithoutId(...)} when the output does not want {@code "Tags"} or
 * {@code "Passengers"}.
 * <p>
 * Strictly guards {@code Set.isEmpty()} by field identity ({@code instance == this.tags})
 * so unrelated {@code Set.isEmpty()} calls (Vanilla or modded) can never be swallowed.
 */
@Mixin(Entity.class)
public abstract class MixinEntityFilterGuard {

    @Shadow
    @Final
    private Set<String> tags;

    //? if <1.21.6 && >=1.21.2 {
    //@Shadow
    //@Final
    //private static EntityDataAccessor<Optional<Component>> DATA_CUSTOM_NAME;
    //? }

    //? if >=1.21.6 {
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

    @WrapOperation(
            method = "load(Lnet/minecraft/world/level/storage/ValueInput;)V",
            at = @At(value = "INVOKE", target = "Ljava/util/Set;clear()V")
    )
    private void dpturbo$preserveTagsOnPatchLoad(
            Set<?> instance,
            Operation<Void> original,
            @Local(argsOnly = true) ValueInput input
    ) {
        if (instance == this.tags && PatchingValueInput.shouldSkipBit(input, SelectiveNbtKeys.BIT_TAGS)) {
            return;
        }
        original.call(instance);
    }

    @WrapOperation(
            method = "load(Lnet/minecraft/world/level/storage/ValueInput;)V",
            at = @At(
                    value = "FIELD",
                    target = "Lnet/minecraft/world/entity/Entity;customData:Lnet/minecraft/world/item/component/CustomData;",
                    opcode = Opcodes.PUTFIELD
            )
    )
    private void dpturbo$preserveCustomDataOnPatchLoad(
            Entity instance,
            CustomData value,
            Operation<Void> original,
            @Local(argsOnly = true) ValueInput input
    ) {
        if (PatchingValueInput.shouldSkipBit(input, SelectiveNbtKeys.BIT_DATA)) {
            return;
        }
        original.call(instance, value);
    }

    @WrapOperation(
            method = "load(Lnet/minecraft/world/level/storage/ValueInput;)V",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/world/entity/Entity;setCustomName(Lnet/minecraft/network/chat/Component;)V"
            )
    )
    private void dpturbo$preserveCustomNameOnPatchLoad(
            Entity instance,
            Component value,
            Operation<Void> original,
            @Local(argsOnly = true) ValueInput input
    ) {
        if (PatchingValueInput.shouldSkipBit(input, SelectiveNbtKeys.BIT_CUSTOM_NAME)) {
            return;
        }
        original.call(instance, value);
    }
    //? } else {
    //@WrapOperation(
    //        method = "saveWithoutId(Lnet/minecraft/nbt/CompoundTag;)Lnet/minecraft/nbt/CompoundTag;",
    //        at = @At(value = "INVOKE", target = "Ljava/util/Set;isEmpty()Z")
    //)
    //private boolean dpturbo$skipTagsIfUnwanted(
    //        Set<?> instance,
    //        Operation<Boolean> original,
    //        @Local(argsOnly = true) CompoundTag output
    //) {
    //    if (instance == this.tags && FilteringCompoundTag.shouldSkipKey(output, "Tags")) {
    //        return true;
    //    }
    //    return original.call(instance);
    //}
    //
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

    //? if <1.21.6 && >=1.21.2 {
    //@WrapOperation(
    //        method = "load(Lnet/minecraft/nbt/CompoundTag;)V",
    //        at = @At(
    //                value = "INVOKE",
    //                target = "Lnet/minecraft/network/syncher/SynchedEntityData;set(Lnet/minecraft/network/syncher/EntityDataAccessor;Ljava/lang/Object;)V"
    //        )
    //)
    //private void dpturbo$preserveCustomNameOnPatchLoad(
    //        SynchedEntityData instance,
    //        EntityDataAccessor<?> key,
    //        Object value,
    //        Operation<Void> original,
    //        @Local(argsOnly = true) CompoundTag nbt
    //) {
    //    if (key == DATA_CUSTOM_NAME && PatchingCompoundTag.shouldSkipBit(nbt, SelectiveNbtKeys.BIT_CUSTOM_NAME)) {
    //        return;
    //    }
    //    original.call(instance, key, value);
    //}
    //? }
}
