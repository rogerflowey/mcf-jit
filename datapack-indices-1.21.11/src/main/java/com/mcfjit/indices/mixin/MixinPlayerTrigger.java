package com.mcfjit.indices.mixin;

import com.mcfjit.indices.advancement.IndexedCriterionTrigger;
import com.mcfjit.indices.advancement.PlayerTriggerIndex;
import net.minecraft.advancements.criterion.PlayerTrigger;
import net.minecraft.server.level.ServerPlayer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(PlayerTrigger.class)
public abstract class MixinPlayerTrigger {

    @Inject(method = "trigger(Lnet/minecraft/server/level/ServerPlayer;)V", at = @At("HEAD"), cancellable = true)
    private void dpindex$fastTrigger(ServerPlayer player, CallbackInfo ci) {
        if (this instanceof IndexedCriterionTrigger<?> indexed
                && indexed.dpindex$getTriggerIndex() instanceof PlayerTriggerIndex idx
                && idx.dispatch(player)) {
            ci.cancel();
        }
    }
}
