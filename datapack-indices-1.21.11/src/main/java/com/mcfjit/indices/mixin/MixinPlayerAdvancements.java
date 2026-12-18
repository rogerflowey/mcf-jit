package com.mcfjit.indices.mixin;

import com.mcfjit.indices.advancement.AdvancementIndexRegistry;
import net.minecraft.advancements.AdvancementHolder;
import net.minecraft.advancements.AdvancementProgress;
import net.minecraft.server.PlayerAdvancements;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.Map;

/**
 * Notifies {@link AdvancementIndexRegistry} whenever an advancement transitions to completed
 * (waking parked {@code PlayerPredicate.advancements} listeners in O(1)) or is revoked.
 */
@Mixin(PlayerAdvancements.class)
public abstract class MixinPlayerAdvancements {

    @Shadow
    @Final
    private Map<AdvancementHolder, AdvancementProgress> progress;

    @Inject(method = "award", at = @At("RETURN"))
    private void dpindex$onAward(AdvancementHolder advancement, String criterionKey, CallbackInfoReturnable<Boolean> cir) {
        if (cir.getReturnValueZ()) {
            AdvancementProgress prog = this.progress.get(advancement);
            if (prog != null && prog.isDone()) {
                AdvancementIndexRegistry.onAdvancementCompleted((PlayerAdvancements) (Object) this, advancement.id());
            }
        }
    }

    @Inject(method = "revoke", at = @At("RETURN"))
    private void dpindex$onRevoke(AdvancementHolder advancement, String criterionKey, CallbackInfoReturnable<Boolean> cir) {
        if (cir.getReturnValueZ()) {
            AdvancementIndexRegistry.onAdvancementRevoked((PlayerAdvancements) (Object) this, advancement.id());
        }
    }
}
