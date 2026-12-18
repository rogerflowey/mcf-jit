package com.mcfjit.indices.mixin;

import com.mcfjit.indices.advancement.IndexedCriterionTrigger;
import com.mcfjit.indices.advancement.ItemUsedOnLocationTriggerIndex;
import net.minecraft.advancements.criterion.ItemUsedOnLocationTrigger;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.ItemStack;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ItemUsedOnLocationTrigger.class)
public abstract class MixinItemUsedOnLocationTrigger {

    @Inject(
            method = "trigger(Lnet/minecraft/server/level/ServerPlayer;Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/item/ItemStack;)V",
            at = @At("HEAD"),
            cancellable = true
    )
    private void dpindex$fastTrigger(
            ServerPlayer player,
            BlockPos pos,
            ItemStack stack,
            CallbackInfo ci
    ) {
        if (this instanceof IndexedCriterionTrigger<?> indexed
                && indexed.dpindex$getTriggerIndex() instanceof ItemUsedOnLocationTriggerIndex idx
                && idx.dispatch(player, pos, stack)) {
            ci.cancel();
        }
    }
}
