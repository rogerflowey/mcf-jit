package com.mcfjit.fabric12111.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import com.mcfjit.fabric12111.FilteringValueOutput;
import net.minecraft.world.entity.npc.villager.AbstractVillager;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.storage.ValueOutput;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/**
 * Skips {@link AbstractVillager#getOffers()} (which lazily runs {@code updateTrades} if offers are null)
 * inside {@link AbstractVillager#addAdditionalSaveData(ValueOutput)} when {@link FilteringValueOutput}
 * does not want {@code "Offers"}.
 */
@Mixin(AbstractVillager.class)
public abstract class MixinAbstractVillagerFilterGuard {

    @WrapOperation(
            method = "addAdditionalSaveData(Lnet/minecraft/world/level/storage/ValueOutput;)V",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/world/level/Level;isClientSide()Z")
    )
    private boolean mcfjit$skipOffersIfUnwanted(
            Level instance,
            Operation<Boolean> original,
            @Local(argsOnly = true) ValueOutput output
    ) {
        if (FilteringValueOutput.shouldSkipKey(output, "Offers")) {
            return true;
        }
        return original.call(instance);
    }
}
