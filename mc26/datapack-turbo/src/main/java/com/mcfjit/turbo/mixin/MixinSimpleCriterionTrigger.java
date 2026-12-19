package com.mcfjit.turbo.mixin;

import com.mcfjit.turbo.advancement.IndexedCriterionTrigger;
import com.mcfjit.turbo.advancement.TriggerIndex;
import net.minecraft.advancements.triggers.SimpleCriterionTrigger;
import net.minecraft.server.PlayerAdvancements;
import org.jetbrains.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
//? if >=26.3 {
import java.util.Map;
//? } else {
//import com.mcfjit.turbo.advancement.TriggerEntry;
//import net.minecraft.advancements.triggers.CriterionTrigger;
//import org.spongepowered.asm.mixin.Final;
//import org.spongepowered.asm.mixin.Shadow;
//import org.spongepowered.asm.mixin.injection.At;
//import org.spongepowered.asm.mixin.injection.Inject;
//import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
//import java.util.Map;
//import java.util.Set;
//? }

/**
 * Attaches a {@link TriggerIndex} onto {@link SimpleCriterionTrigger}.
 * On MC 26.1.x, also synchronizes {@code addPlayerListener} / {@code removePlayerListener} /
 * {@code removePlayerListeners}; on MC 26.3+, listener lifecycle moved to {@code PlayerAdvancements}
 * and is hooked in {@code MixinPlayerAdvancements}.
 */
@Mixin(SimpleCriterionTrigger.class)
public abstract class MixinSimpleCriterionTrigger<T extends SimpleCriterionTrigger.SimpleInstance>
        implements IndexedCriterionTrigger<T> {

    //? if <26.3 {
    //@Shadow
    //@Final
    //private Map<PlayerAdvancements, Set<CriterionTrigger.Listener<T>>> players;
    //? }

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
        //? if <26.3 {
        //if (index != null && !this.players.isEmpty()) {
        //    for (Map.Entry<PlayerAdvancements, Set<CriterionTrigger.Listener<T>>> e : this.players.entrySet()) {
        //        for (CriterionTrigger.Listener<T> listener : e.getValue()) {
        //            index.addListener(e.getKey(), new TriggerEntry<>(listener));
        //        }
        //    }
        //}
        //? }
    }

    @Override
    public int dpturbo$listenerCount(PlayerAdvancements playerAdvancements) {
        //? if >=26.3 {
        Map<?, ?> map = playerAdvancements.getTriggerMapForType((SimpleCriterionTrigger<?>) (Object) this);
        return map == null ? 0 : map.size();
        //? } else {
        //Set<CriterionTrigger.Listener<T>> set = this.players.get(playerAdvancements);
        //return set == null ? 0 : set.size();
        //? }
    }

    //? if <26.3 {
    //@Inject(method = "addPlayerListener", at = @At("TAIL"))
    //private void dpturbo$onAddPlayerListener(
    //        PlayerAdvancements playerAdvancements,
    //        CriterionTrigger.Listener<T> listener,
    //        CallbackInfo ci
    //) {
    //    if (this.dpturbo$triggerIndex != null) {
    //        this.dpturbo$triggerIndex.addListener(playerAdvancements, new TriggerEntry<>(listener));
    //    }
    //}
    //
    //@Inject(method = "removePlayerListener", at = @At("TAIL"))
    //private void dpturbo$onRemovePlayerListener(
    //        PlayerAdvancements playerAdvancements,
    //        CriterionTrigger.Listener<T> listener,
    //        CallbackInfo ci
    //) {
    //    if (this.dpturbo$triggerIndex != null) {
    //        this.dpturbo$triggerIndex.removeListener(playerAdvancements, new TriggerEntry<>(listener));
    //    }
    //}
    //
    //@Inject(method = "removePlayerListeners", at = @At("TAIL"))
    //private void dpturbo$onRemovePlayerListeners(PlayerAdvancements playerAdvancements, CallbackInfo ci) {
    //    if (this.dpturbo$triggerIndex != null) {
    //        this.dpturbo$triggerIndex.removeAllListeners(playerAdvancements);
    //    }
    //}
    //? }
}
