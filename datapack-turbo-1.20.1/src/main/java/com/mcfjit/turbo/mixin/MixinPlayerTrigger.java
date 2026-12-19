package com.mcfjit.turbo.mixin;

import com.mcfjit.turbo.advancement.IndexedCriterionTrigger;
import com.mcfjit.turbo.advancement.PlayerTriggerIndex;
import net.minecraft.advancements.critereon.PlayerTrigger;
import net.minecraft.server.level.ServerPlayer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(PlayerTrigger.class)
public abstract class MixinPlayerTrigger {

    @Inject(
            method = "trigger(Lnet/minecraft/server/level/ServerPlayer;)V",
            at = @At("HEAD"),
            cancellable = true
    )
    private void dpturbo$fastTrigger(ServerPlayer player, CallbackInfo ci) {
        if (this instanceof IndexedCriterionTrigger<?> indexed
                && indexed.dpturbo$getTriggerIndex() instanceof PlayerTriggerIndex idx) {
            if (idx.dispatch(player)) {
                ci.cancel();
            }
        }
    }
}
