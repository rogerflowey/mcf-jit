package com.mcfjit.turbo.mixin;

import com.mcfjit.turbo.advancement.IndexedCriterionTrigger;
import com.mcfjit.turbo.advancement.TriggerIndex;
import net.minecraft.advancements.CriterionTrigger;
import net.minecraft.advancements.criterion.SimpleCriterionTrigger;
import net.minecraft.server.PlayerAdvancements;
import org.jetbrains.annotations.Nullable;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.Map;
import java.util.Set;

/**
 * Keeps any attached {@link TriggerIndex} synchronized with Vanilla's listener map across
 * {@code addPlayerListener}, {@code removePlayerListener}, and {@code removePlayerListeners}.
 */
@Mixin(SimpleCriterionTrigger.class)
public abstract class MixinSimpleCriterionTrigger<T extends SimpleCriterionTrigger.SimpleInstance>
        implements IndexedCriterionTrigger<T> {

    @Shadow
    @Final
    private Map<PlayerAdvancements, Set<CriterionTrigger.Listener<T>>> players;

    @Unique
    @Nullable
    private TriggerIndex<T> dpturbo$triggerIndex;

    @Override
    @Nullable
    public TriggerIndex<T> dpturbo$getTriggerIndex() {
        return this.dpturbo$triggerIndex;
    }

    @Override
    public void dpturbo$setTriggerIndex(TriggerIndex<T> index) {
        this.dpturbo$triggerIndex = index;
        if (index != null && !this.players.isEmpty()) {
            for (Map.Entry<PlayerAdvancements, Set<CriterionTrigger.Listener<T>>> e : this.players.entrySet()) {
                for (CriterionTrigger.Listener<T> listener : e.getValue()) {
                    index.addListener(e.getKey(), listener);
                }
            }
        }
    }

    @Override
    public Map<PlayerAdvancements, Set<CriterionTrigger.Listener<T>>> dpturbo$getPlayersMap() {
        return this.players;
    }

    @Inject(method = "addPlayerListener", at = @At("TAIL"))
    private void dpturbo$onAddPlayerListener(
            PlayerAdvancements playerAdvancements,
            CriterionTrigger.Listener<T> listener,
            CallbackInfo ci
    ) {
        if (this.dpturbo$triggerIndex != null) {
            this.dpturbo$triggerIndex.addListener(playerAdvancements, listener);
        }
    }

    @Inject(method = "removePlayerListener", at = @At("TAIL"))
    private void dpturbo$onRemovePlayerListener(
            PlayerAdvancements playerAdvancements,
            CriterionTrigger.Listener<T> listener,
            CallbackInfo ci
    ) {
        if (this.dpturbo$triggerIndex != null) {
            this.dpturbo$triggerIndex.removeListener(playerAdvancements, listener);
        }
    }

    @Inject(method = "removePlayerListeners", at = @At("TAIL"))
    private void dpturbo$onRemovePlayerListeners(PlayerAdvancements playerAdvancements, CallbackInfo ci) {
        if (this.dpturbo$triggerIndex != null) {
            this.dpturbo$triggerIndex.removeAllListeners(playerAdvancements);
        }
    }
}
