package com.mcfjit.turbo.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mcfjit.turbo.AdvancementBenchmarkRunner;
import com.mcfjit.turbo.advancement.AdvancementIndexRegistry;
import com.mcfjit.turbo.advancement.IndexedPlayerAdvancements;
import net.minecraft.advancements.AdvancementHolder;
import net.minecraft.advancements.AdvancementRewards;
import net.minecraft.server.PlayerAdvancements;
import net.minecraft.server.level.ServerPlayer;
import org.jetbrains.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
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
import java.util.Map;
//? }

import java.util.IdentityHashMap;
import java.util.Optional;
import java.util.function.Consumer;

/**
 * Owns per-player advancement trigger index buckets directly on {@link PlayerAdvancements}
 * (ADR-6 &amp; ADR-7) and synchronizes {@link AdvancementIndexRegistry} whenever:
 * <ul>
 *   <li>an advancement transitions to completed (BEFORE {@code AdvancementRewards.grant} runs,
 *       so synchronous reward-function triggers see woken listeners) or is revoked;</li>
 *   <li>listeners are added, removed, or cleared ({@code clearTriggers} on 26.3+,
 *       {@code stopListening} on 26.1.x).</li>
 * </ul>
 */
@Mixin(PlayerAdvancements.class)
public abstract class MixinPlayerAdvancements implements IndexedPlayerAdvancements {

    @Unique
    private final Object dpturbo$bucketLock = new Object();

    @Unique
    @Nullable
    private volatile IdentityHashMap<Object, Object> dpturbo$triggerBuckets;

    @Override
    @Nullable
    public Object dpturbo$getTriggerBucket(Object indexKey) {
        IdentityHashMap<Object, Object> map = this.dpturbo$triggerBuckets;
        return map == null ? null : map.get(indexKey);
    }

    @Override
    public void dpturbo$putTriggerBucket(Object indexKey, Object bucket) {
        synchronized (this.dpturbo$bucketLock) {
            IdentityHashMap<Object, Object> prev = this.dpturbo$triggerBuckets;
            IdentityHashMap<Object, Object> next = prev == null
                    ? new IdentityHashMap<>(8)
                    : new IdentityHashMap<>(prev);
            next.put(indexKey, bucket);
            this.dpturbo$triggerBuckets = next;
        }
    }

    @Override
    public void dpturbo$removeTriggerBucket(Object indexKey) {
        synchronized (this.dpturbo$bucketLock) {
            IdentityHashMap<Object, Object> prev = this.dpturbo$triggerBuckets;
            if (prev == null || !prev.containsKey(indexKey)) {
                return;
            }
            if (prev.size() == 1) {
                this.dpturbo$triggerBuckets = null;
            } else {
                IdentityHashMap<Object, Object> next = new IdentityHashMap<>(prev);
                next.remove(indexKey);
                this.dpturbo$triggerBuckets = next;
            }
        }
    }

    @Override
    public void dpturbo$clearAllTriggerBuckets() {
        synchronized (this.dpturbo$bucketLock) {
            this.dpturbo$triggerBuckets = null;
        }
    }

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
        dpturbo$clearAllTriggerBuckets();
    }
    //? } else {
    //@Inject(method = "stopListening", at = @At("HEAD"))
    //private void dpturbo$onStopListening(CallbackInfo ci) {
    //    AdvancementIndexRegistry.clearPlayerListeners((PlayerAdvancements) (Object) this);
    //    dpturbo$clearAllTriggerBuckets();
    //}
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

    @WrapOperation(
            method = "award(Lnet/minecraft/advancements/AdvancementHolder;Ljava/lang/String;)Z",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/advancements/AdvancementRewards;grant(Lnet/minecraft/server/level/ServerPlayer;)V"
            )
    )
    private void dpturbo$suppressBenchRewards(
            AdvancementRewards rewards,
            ServerPlayer player,
            Operation<Void> original
    ) {
        if (AdvancementBenchmarkRunner.isIsolatedBenchPlayer((PlayerAdvancements) (Object) this)) {
            return;
        }
        original.call(rewards, player);
    }

    @WrapOperation(
            method = "award(Lnet/minecraft/advancements/AdvancementHolder;Ljava/lang/String;)Z",
            at = @At(
                    value = "INVOKE",
                    target = "Ljava/util/Optional;ifPresent(Ljava/util/function/Consumer;)V"
            )
    )
    private <T> void dpturbo$suppressBenchBroadcast(
            Optional<T> displayOpt,
            Consumer<? super T> action,
            Operation<Void> original
    ) {
        if (AdvancementBenchmarkRunner.isIsolatedBenchPlayer((PlayerAdvancements) (Object) this)) {
            return;
        }
        original.call(displayOpt, action);
    }

    @Inject(method = "revoke", at = @At("RETURN"))
    private void dpturbo$onRevoke(AdvancementHolder advancement, String criterionKey, CallbackInfoReturnable<Boolean> cir) {
        if (cir.getReturnValueZ()) {
            AdvancementIndexRegistry.onAdvancementRevoked((PlayerAdvancements) (Object) this, advancement.id());
        }
    }
}
