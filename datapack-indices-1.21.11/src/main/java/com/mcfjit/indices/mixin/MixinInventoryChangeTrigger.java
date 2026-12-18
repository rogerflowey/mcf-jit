package com.mcfjit.indices.mixin;

import com.mcfjit.indices.advancement.IndexedCriterionTrigger;
import com.mcfjit.indices.advancement.InventoryChangeTriggerIndex;
import net.minecraft.advancements.criterion.InventoryChangeTrigger;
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
    private void dpindex$fastTrigger(
            ServerPlayer player,
            Inventory inventory,
            ItemStack changedStack,
            CallbackInfo ci
    ) {
        if (this instanceof IndexedCriterionTrigger<?> indexed
                && indexed.dpindex$getTriggerIndex() instanceof InventoryChangeTriggerIndex idx
                && idx.dispatch(player, inventory, changedStack)) {
            ci.cancel();
        }
    }
}
