package com.mcfjit.turbo.mixin;

import com.mcfjit.turbo.advancement.IndexedCriterionTrigger;
import com.mcfjit.turbo.advancement.TriggerIndex;
import net.minecraft.advancements.CriterionTrigger;
import net.minecraft.advancements.critereon.AbstractCriterionTriggerInstance;
import net.minecraft.advancements.critereon.SimpleCriterionTrigger;
import net.minecraft.server.PlayerAdvancements;
import org.jetbrains.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(SimpleCriterionTrigger.class)
public abstract class MixinSimpleCriterionTrigger<T extends AbstractCriterionTriggerInstance>
        implements IndexedCriterionTrigger<T> {

    @Unique
    @Nullable
    private TriggerIndex<T> dpturbo$triggerIndex;

    @Override
    @Nullable
    public TriggerIndex<T> dpturbo$getTriggerIndex() {
        return this.dpturbo$triggerIndex;
    }

    @Override
    public void dpturbo$setTriggerIndex(@Nullable TriggerIndex<T> index) {
        this.dpturbo$triggerIndex = index;
    }

    @Inject(method = "addPlayerListener", at = @At("TAIL"))
    private void dpturbo$onAddListener(
            PlayerAdvancements playerAdvancements,
            CriterionTrigger.Listener<T> listener,
            CallbackInfo ci
    ) {
        TriggerIndex<T> idx = this.dpturbo$triggerIndex;
        if (idx != null) {
            idx.onListenerAdded(playerAdvancements, listener);
        }
    }

    @Inject(method = "removePlayerListener", at = @At("TAIL"))
    private void dpturbo$onRemoveListener(
            PlayerAdvancements playerAdvancements,
            CriterionTrigger.Listener<T> listener,
            CallbackInfo ci
    ) {
        TriggerIndex<T> idx = this.dpturbo$triggerIndex;
        if (idx != null) {
            idx.onListenerRemoved(playerAdvancements, listener);
        }
    }

    @Inject(method = "removePlayerListeners", at = @At("TAIL"))
    private void dpturbo$onRemoveAllListeners(PlayerAdvancements playerAdvancements, CallbackInfo ci) {
        TriggerIndex<T> idx = this.dpturbo$triggerIndex;
        if (idx != null) {
            idx.onPlayerRemoved(playerAdvancements);
        }
    }
}
