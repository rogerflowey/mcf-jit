package com.mcfjit.turbo.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import com.mcfjit.turbo.nbt.PatchingValueInput;
import com.mcfjit.turbo.nbt.SelectiveNbtKeys;
import net.minecraft.world.entity.npc.villager.AbstractVillager;
import net.minecraft.world.item.trading.MerchantOffers;
import net.minecraft.world.level.storage.ValueInput;
import org.objectweb.asm.Opcodes;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/**
 * Selective deserialization load guards for {@link AbstractVillager#readAdditionalSaveData}:
 * preserves existing {@code offers} and villager {@code Inventory} in-place when excluded
 * by {@link PatchingValueInput}.
 */
@Mixin(AbstractVillager.class)
public abstract class MixinAbstractVillagerLoadGuard {

    @WrapOperation(
            method = "readAdditionalSaveData(Lnet/minecraft/world/level/storage/ValueInput;)V",
            at = @At(
                    value = "FIELD",
                    target = "Lnet/minecraft/world/entity/npc/villager/AbstractVillager;offers:Lnet/minecraft/world/item/trading/MerchantOffers;",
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
                    target = "Lnet/minecraft/world/entity/npc/villager/AbstractVillager;readInventoryFromTag(Lnet/minecraft/world/level/storage/ValueInput;)V"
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
}
