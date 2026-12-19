package com.mcfjit.turbo.mixin;

import com.mcfjit.turbo.advancement.AdvancementIndexRegistry;
import net.minecraft.advancements.AdvancementHolder;
import net.minecraft.server.PlayerAdvancements;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
//? if >=26.3 {
import com.mcfjit.turbo.advancement.IndexedCriterionTrigger;
import com.mcfjit.turbo.advancement.TriggerEntry;
import com.mcfjit.turbo.advancement.TriggerIndex;
import net.minecraft.advancements.CriterionTriggerInstance;
import net.minecraft.advancements.triggers.Criterion;
import net.minecraft.advancements.triggers.CriterionTrigger;
import net.minecraft.advancements.triggers.SimpleCriterionTrigger;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import java.util.Map;
//? }

/**
 * Synchronizes {@link AdvancementIndexRegistry} whenever:
 * <ul>
 *   <li>an advancement transitions to completed (BEFORE {@code AdvancementRewards.grant} runs,
 *       so synchronous reward-function triggers see woken listeners) or is revoked;</li>
 *   <li>(MC 26.3+) listeners are added, removed, or cleared in {@code PlayerAdvancements.activeTriggers}.</li>
 * </ul>
 */
@Mixin(PlayerAdvancements.class)
public abstract class MixinPlayerAdvancements {

    //? if >=26.3 {
    @Shadow
    public abstract <T extends CriterionTriggerInstance> Map<PlayerAdvancements.TriggerInstanceKey, T> getTriggerMapForType(
            CriterionTrigger<T> trigger
    );

    @Inject(method = "addListener", at = @At("TAIL"))
    @SuppressWarnings("unchecked")
    private <T extends CriterionTriggerInstance> void dpturbo$onAddListener(
            Criterion<T> criterion,
            PlayerAdvancements.TriggerInstanceKey key,
            CallbackInfo ci
    ) {
        if (criterion.trigger() instanceof IndexedCriterionTrigger<?> indexed) {
            TriggerIndex<?> rawIdx = indexed.dpturbo$getTriggerIndex();
            if (rawIdx != null && criterion.triggerInstance() instanceof SimpleCriterionTrigger.SimpleInstance simple) {
                TriggerIndex<SimpleCriterionTrigger.SimpleInstance> idx =
                        (TriggerIndex<SimpleCriterionTrigger.SimpleInstance>) rawIdx;
                idx.addListener((PlayerAdvancements) (Object) this, new TriggerEntry<>(simple, key));
            }
        }
    }

    @Inject(method = "removeListener", at = @At("HEAD"))
    @SuppressWarnings("unchecked")
    private <T extends CriterionTriggerInstance> void dpturbo$onRemoveListener(
            CriterionTrigger<T> trigger,
            PlayerAdvancements.TriggerInstanceKey key,
            CallbackInfo ci
    ) {
        if (trigger instanceof IndexedCriterionTrigger<?> indexed) {
            TriggerIndex<?> rawIdx = indexed.dpturbo$getTriggerIndex();
            if (rawIdx != null) {
                Map<PlayerAdvancements.TriggerInstanceKey, T> map = this.getTriggerMapForType(trigger);
                if (map != null) {
                    T prev = map.get(key);
                    if (prev instanceof SimpleCriterionTrigger.SimpleInstance simple) {
                        TriggerIndex<SimpleCriterionTrigger.SimpleInstance> idx =
                                (TriggerIndex<SimpleCriterionTrigger.SimpleInstance>) rawIdx;
                        idx.removeListener((PlayerAdvancements) (Object) this, new TriggerEntry<>(simple, key));
                    }
                }
            }
        }
    }

    @Inject(method = "clearTriggers", at = @At("HEAD"))
    private void dpturbo$onClearTriggers(CallbackInfo ci) {
        AdvancementIndexRegistry.clearPlayerListeners((PlayerAdvancements) (Object) this);
    }
    //? }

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
