package com.mcfjit.turbo.mixin;

import com.mcfjit.turbo.advancement.AdvancementIndexRegistry;
import net.minecraft.advancements.Advancement;
import net.minecraft.advancements.AdvancementProgress;
import net.minecraft.server.PlayerAdvancements;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(PlayerAdvancements.class)
public abstract class MixinPlayerAdvancements {

    @Shadow
    public abstract AdvancementProgress getOrStartProgress(Advancement advancement);

    @Inject(method = "award", at = @At("RETURN"))
    private void dpturbo$onAward(Advancement advancement, String criterionKey, CallbackInfoReturnable<Boolean> cir) {
        if (cir.getReturnValueZ()) {
            AdvancementProgress prog = this.getOrStartProgress(advancement);
            if (prog.isDone()) {
                AdvancementIndexRegistry.notifyAdvancementStateChanged(
                        (PlayerAdvancements) (Object) this, advancement.getId(), true);
            }
        }
    }

    @Inject(method = "revoke", at = @At("RETURN"))
    private void dpturbo$onRevoke(Advancement advancement, String criterionKey, CallbackInfoReturnable<Boolean> cir) {
        if (cir.getReturnValueZ()) {
            AdvancementProgress prog = this.getOrStartProgress(advancement);
            if (!prog.isDone()) {
                AdvancementIndexRegistry.notifyAdvancementStateChanged(
                        (PlayerAdvancements) (Object) this, advancement.getId(), false);
            }
        }
    }
}
