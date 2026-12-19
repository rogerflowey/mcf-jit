package com.mcfjit.turbo.mixin;

import com.mcfjit.turbo.advancement.IndexedCriterionTrigger;
import com.mcfjit.turbo.advancement.InventoryChangeTriggerIndex;
import net.minecraft.advancements.critereon.InventoryChangeTrigger;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.ItemStack;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(InventoryChangeTrigger.class)
public abstract class MixinInventoryChangeTrigger {

    @Inject(
            method = "trigger(Lnet/minecraft/server/level/ServerPlayer;Lnet/minecraft/world/entity/player/Inventory;Lnet/minecraft/world/item/ItemStack;)V",
            at = @At("HEAD"),
            cancellable = true
    )
    private void dpturbo$fastTrigger(ServerPlayer player, Inventory inventory, ItemStack stack, CallbackInfo ci) {
        if (this instanceof IndexedCriterionTrigger<?> indexed
                && indexed.dpturbo$getTriggerIndex() instanceof InventoryChangeTriggerIndex idx) {
            if (idx.dispatch(player, inventory, stack)) {
                ci.cancel();
            }
        }
    }
}
