package com.mcfjit.turbo.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import com.mcfjit.turbo.nbt.SelectiveNbtKeys;
//? if >=1.21.6 {
import com.mcfjit.turbo.nbt.PatchingValueInput;
import net.minecraft.world.item.trading.MerchantOffers;
import net.minecraft.world.level.storage.ValueInput;
import org.objectweb.asm.Opcodes;
//? } else if >=1.20.5 {
//import com.mcfjit.turbo.nbt.PatchingCompoundTag;
//import net.minecraft.core.HolderLookup;
//import net.minecraft.nbt.CompoundTag;
//? } else {
//import com.mcfjit.turbo.nbt.PatchingCompoundTag;
//import net.minecraft.nbt.CompoundTag;
//? }
//? if >=1.21.11 {
import net.minecraft.world.entity.npc.villager.AbstractVillager;
//? } else {
//import net.minecraft.world.entity.npc.AbstractVillager;
//? }
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/**
 * Selective deserialization load guards for {@link AbstractVillager#readAdditionalSaveData}:
 * preserves existing {@code offers} and villager {@code Inventory} in-place when excluded
 * by {@code PatchingValueInput} / {@code PatchingCompoundTag}.
 */
@Mixin(AbstractVillager.class)
public abstract class MixinAbstractVillagerLoadGuard {

    //? if >=1.21.6 {
    @WrapOperation(
            method = "readAdditionalSaveData(Lnet/minecraft/world/level/storage/ValueInput;)V",
            at = @At(
                    value = "FIELD",
                    //? if >=1.21.11 {
                    target = "Lnet/minecraft/world/entity/npc/villager/AbstractVillager;offers:Lnet/minecraft/world/item/trading/MerchantOffers;",
                    //? } else {
                    //target = "Lnet/minecraft/world/entity/npc/AbstractVillager;offers:Lnet/minecraft/world/item/trading/MerchantOffers;",
                    //? }
                    opcode = Opcodes.PUTFIELD
            )
    )
    private void dpturbo$preserveOffersOnPatchLoad(
            AbstractVillager instance,
            MerchantOffers value,
            Operation<Void> original,
            @Local(argsOnly = true) ValueInput input
    ) {
        if (PatchingValueInput.shouldSkipBit(input, SelectiveNbtKeys.BIT_OFFERS)) {
            return;
        }
        original.call(instance, value);
    }

    @WrapOperation(
            method = "readAdditionalSaveData(Lnet/minecraft/world/level/storage/ValueInput;)V",
            at = @At(
                    value = "INVOKE",
                    //? if >=1.21.11 {
                    target = "Lnet/minecraft/world/entity/npc/villager/AbstractVillager;readInventoryFromTag(Lnet/minecraft/world/level/storage/ValueInput;)V"
                    //? } else {
                    //target = "Lnet/minecraft/world/entity/npc/AbstractVillager;readInventoryFromTag(Lnet/minecraft/world/level/storage/ValueInput;)V"
                    //? }
            )
    )
    private void dpturbo$skipInventoryLoadOnPatchLoad(
            AbstractVillager instance,
            ValueInput invInput,
            Operation<Void> original,
            @Local(argsOnly = true) ValueInput input
    ) {
        if (PatchingValueInput.shouldSkipBit(input, SelectiveNbtKeys.BIT_INVENTORY)) {
            return;
        }
        original.call(instance, invInput);
    }
    //? } else if >=1.20.5 {
    //@WrapOperation(
    //        method = "readAdditionalSaveData(Lnet/minecraft/nbt/CompoundTag;)V",
    //        at = @At(
    //                value = "INVOKE",
    //                target = "Lnet/minecraft/world/entity/npc/AbstractVillager;readInventoryFromTag(Lnet/minecraft/nbt/CompoundTag;Lnet/minecraft/core/HolderLookup$Provider;)V"
    //        )
    //)
    //private void dpturbo$skipInventoryLoadOnPatchLoad(
    //        AbstractVillager instance,
    //        CompoundTag invNbt,
    //        HolderLookup.Provider registries,
    //        Operation<Void> original,
    //        @Local(argsOnly = true) CompoundTag nbt
    //) {
    //    if (PatchingCompoundTag.shouldSkipBit(nbt, SelectiveNbtKeys.BIT_INVENTORY)) {
    //        return;
    //    }
    //    original.call(instance, invNbt, registries);
    //}
    //? } else {
    //@WrapOperation(
    //        method = "readAdditionalSaveData(Lnet/minecraft/nbt/CompoundTag;)V",
    //        at = @At(
    //                value = "INVOKE",
    //                target = "Lnet/minecraft/world/entity/npc/AbstractVillager;readInventoryFromTag(Lnet/minecraft/nbt/CompoundTag;)V"
    //        )
    //)
    //private void dpturbo$skipInventoryLoadOnPatchLoad(
    //        AbstractVillager instance,
    //        CompoundTag invNbt,
    //        Operation<Void> original,
    //        @Local(argsOnly = true) CompoundTag nbt
    //) {
    //    if (PatchingCompoundTag.shouldSkipBit(nbt, SelectiveNbtKeys.BIT_INVENTORY)) {
    //        return;
    //    }
    //    original.call(instance, invNbt);
    //}
    //? }
}
