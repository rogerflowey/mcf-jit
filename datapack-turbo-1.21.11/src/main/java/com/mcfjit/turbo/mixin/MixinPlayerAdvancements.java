package com.mcfjit.turbo.mixin;

import com.mcfjit.turbo.advancement.AdvancementIndexRegistry;
import net.minecraft.advancements.AdvancementHolder;
import net.minecraft.server.PlayerAdvancements;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Notifies {@link AdvancementIndexRegistry} whenever an advancement transitions to completed
 * (waking parked {@code PlayerPredicate.advancements} listeners in O(1) BEFORE
 * {@code AdvancementRewards.grant} runs, so synchronous reward-function triggers see woken
 * listeners) or is revoked.
 */
@Mixin(PlayerAdvancements.class)
public abstract class MixinPlayerAdvancements {

    @Inject(
            method = "award(Lnet/minecraft/advancements/AdvancementHolder;Ljava/lang/String;)Z",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/advancements/AdvancementRewards;grant(Lnet/minecraft/server/level/ServerPlayer;)V"
            )
    )
    private void dpturbo$onAwardCompletedBeforeRewards(
            AdvancementHolder advancement,
            String criterionKey,
            CallbackInfoReturnable<Boolean> cir
    ) {
        AdvancementIndexRegistry.onAdvancementCompleted((PlayerAdvancements) (Object) this, advancement.id());
    }

    @Inject(method = "revoke", at = @At("RETURN"))
    private void dpturbo$onRevoke(AdvancementHolder advancement, String criterionKey, CallbackInfoReturnable<Boolean> cir) {
        if (cir.getReturnValueZ()) {
            AdvancementIndexRegistry.onAdvancementRevoked((PlayerAdvancements) (Object) this, advancement.id());
        }
    }
}
