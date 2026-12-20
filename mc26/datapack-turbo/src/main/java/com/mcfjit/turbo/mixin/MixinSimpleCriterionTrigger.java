package com.mcfjit.turbo.mixin;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Share;
import com.llamalad7.mixinextras.sugar.ref.LocalBooleanRef;
import com.llamalad7.mixinextras.sugar.ref.LocalRef;
import com.mcfjit.turbo.TurboConfig;
import com.mcfjit.turbo.TurboServerAccess;
import com.mcfjit.turbo.advancement.IndexedCriterionTrigger;
import com.mcfjit.turbo.advancement.McTriggerIndex;
import com.mcfjit.turbo.advancement.TriggerEvalCache;
import com.mcfjit.turbo.advancement.TriggerIndex;
import net.minecraft.advancements.triggers.SimpleCriterionTrigger;
import net.minecraft.server.PlayerAdvancements;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.storage.loot.LootContext;
import org.jetbrains.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
//? if >=26.3 {
import com.llamalad7.mixinextras.sugar.Local;
import com.mcfjit.turbo.advancement.TriggerCompat;
import net.minecraft.core.Holder;
import net.minecraft.world.level.storage.loot.predicates.LootItemCondition;
import java.util.Map;
import java.util.Optional;
//? } else {
//import com.mcfjit.turbo.advancement.TriggerEntry;
//import net.minecraft.advancements.triggers.CriterionTrigger;
//import org.spongepowered.asm.mixin.Final;
//import org.spongepowered.asm.mixin.Shadow;
//import java.util.Map;
//import java.util.Set;
//? }

import java.util.function.Predicate;

/**
 * Attaches a {@link TriggerIndex} onto {@link SimpleCriterionTrigger} and wraps
 * {@link SimpleCriterionTrigger#trigger(ServerPlayer, Predicate)} with a Phase-1-scoped
 * {@link TriggerEvalCache} so ALL unindexed Vanilla triggers (~30 triggers) and third-party
 * modded {@link SimpleCriterionTrigger} subclasses automatically benefit from read-only
 * per-trigger evaluation caching (ADR-6).
 * <p>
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
        if (index instanceof McTriggerIndex<T> mcIndex) {
            mcIndex.attachTrigger(this);
        }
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
        if (playerAdvancements == null) {
            return 0;
        }
        //? if >=26.3 {
        Map<?, ?> map = playerAdvancements.getTriggerMapForType((SimpleCriterionTrigger<?>) (Object) this);
        return map == null ? 0 : map.size();
        //? } else {
        //Set<CriterionTrigger.Listener<T>> set = this.players.get(playerAdvancements);
        //return set == null ? 0 : set.size();
        //? }
    }

    /**
     * Exception-safe outer scope guaranteeing {@link TriggerEvalCache} is always restored to
     * {@code outer} even if Phase 1 throws or returns early with zero matches.
     */
    @WrapMethod(method = "trigger(Lnet/minecraft/server/level/ServerPlayer;Ljava/util/function/Predicate;)V")
    private void dpturbo$guardTriggerEvalCache(
            ServerPlayer player,
            Predicate<T> testTrigger,
            Operation<Void> original
    ) {
        if (!TurboConfig.isAdvancementIndexEnabled(TurboServerAccess.serverOf(player))) {
            original.call(player, testTrigger);
            return;
        }
        TriggerEvalCache outer = TriggerEvalCache.current();
        try {
            original.call(player, testTrigger);
        } finally {
            if (TriggerEvalCache.current() != outer) {
                TriggerEvalCache.close(outer);
            }
        }
    }

    @WrapOperation(
            method = "trigger(Lnet/minecraft/server/level/ServerPlayer;Ljava/util/function/Predicate;)V",
            at = @At(
                    value = "INVOKE",
                    //? if >=26.3 {
                    target = "Lnet/minecraft/advancements/predicates/entity/EntityPredicate;createContext(Lnet/minecraft/server/level/ServerPlayer;Lnet/minecraft/world/entity/Entity;)Lnet/minecraft/world/level/storage/loot/LootContext;"
                    //? } else {
                    //target = "Lnet/minecraft/advancements/criterion/EntityPredicate;createContext(Lnet/minecraft/server/level/ServerPlayer;Lnet/minecraft/world/entity/Entity;)Lnet/minecraft/world/level/storage/loot/LootContext;"
                    //? }
            )
    )
    private LootContext dpturbo$openTriggerEvalCache(
            ServerPlayer player,
            Entity entity,
            Operation<LootContext> original,
            @Share("dpturboCachePrev") LocalRef<TriggerEvalCache> prevRef,
            @Share("dpturboCacheOpened") LocalBooleanRef openedRef
    ) {
        LootContext ctx = original.call(player, entity);
        if (TurboConfig.isAdvancementIndexEnabled(TurboServerAccess.serverOf(player))) {
            prevRef.set(TriggerEvalCache.open(player.level(), ctx));
            openedRef.set(true);
        }
        return ctx;
    }

    //? if >=26.3 {
    @WrapOperation(
            method = "trigger(Lnet/minecraft/server/level/ServerPlayer;Ljava/util/function/Predicate;)V",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/world/level/storage/loot/predicates/LootItemCondition;test(Ljava/lang/Object;)Z"
            )
    )
    private boolean dpturbo$routeUnindexedPlayerPredicate(
            LootItemCondition instance,
            Object ctxObj,
            Operation<Boolean> original,
            @Local Optional<Holder<LootItemCondition>> playerOpt
    ) {
        if (playerOpt != null
                && playerOpt.isPresent()
                && ctxObj instanceof LootContext ctx
                && TurboConfig.isAdvancementIndexEnabled(TurboServerAccess.serverOf(ctx))) {
            return TriggerCompat.testConditionHolder(playerOpt.get(), ctx);
        }
        return original.call(instance, ctxObj);
    }
    //? }

    /**
     * Closes {@link TriggerEvalCache} strictly BEFORE Phase 2 ({@code award} / {@code run} reward
     * execution) begins so reward functions never observe a stale Phase-1 cache.
     */
    @Inject(
            method = "trigger(Lnet/minecraft/server/level/ServerPlayer;Ljava/util/function/Predicate;)V",
            at = @At(
                    value = "INVOKE",
                    target = "Ljava/util/List;iterator()Ljava/util/Iterator;"
            )
    )
    private void dpturbo$closeTriggerEvalCacheBeforePhase2(
            ServerPlayer player,
            Predicate<T> testTrigger,
            CallbackInfo ci,
            @Share("dpturboCachePrev") LocalRef<TriggerEvalCache> prevRef,
            @Share("dpturboCacheOpened") LocalBooleanRef openedRef
    ) {
        if (openedRef.get()) {
            openedRef.set(false);
            TriggerEvalCache.close(prevRef.get());
        }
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
