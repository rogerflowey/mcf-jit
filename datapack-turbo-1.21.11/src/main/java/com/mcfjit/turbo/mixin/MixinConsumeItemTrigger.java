package com.mcfjit.turbo.mixin;

import com.mcfjit.turbo.advancement.ConsumeItemTriggerIndex;
import com.mcfjit.turbo.advancement.IndexedCriterionTrigger;
import net.minecraft.advancements.criterion.ConsumeItemTrigger;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.ItemStack;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ConsumeItemTrigger.class)
public abstract class MixinConsumeItemTrigger {

    @Inject(
            method = "trigger(Lnet/minecraft/server/level/ServerPlayer;Lnet/minecraft/world/item/ItemStack;)V",
            at = @At("HEAD"),
            cancellable = true
    )
    private void dpturbo$fastTrigger(
            ServerPlayer player,
            ItemStack stack,
            CallbackInfo ci
    ) {
        if (this instanceof IndexedCriterionTrigger<?> indexed
                && indexed.dpturbo$getTriggerIndex() instanceof ConsumeItemTriggerIndex idx
                && idx.dispatch(player, stack)) {
            ci.cancel();
        }
    }
}
