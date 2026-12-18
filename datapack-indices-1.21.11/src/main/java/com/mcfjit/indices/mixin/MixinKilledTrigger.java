package com.mcfjit.indices.mixin;

import com.mcfjit.indices.advancement.EntityEventTriggerIndex;
import com.mcfjit.indices.advancement.IndexedCriterionTrigger;
import net.minecraft.advancements.criterion.EntityPredicate;
import net.minecraft.advancements.criterion.KilledTrigger;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.storage.loot.LootContext;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(KilledTrigger.class)
public abstract class MixinKilledTrigger {

    @Inject(
            method = "trigger(Lnet/minecraft/server/level/ServerPlayer;Lnet/minecraft/world/entity/Entity;Lnet/minecraft/world/damagesource/DamageSource;)V",
            at = @At("HEAD"),
            cancellable = true
    )
    @SuppressWarnings("unchecked")
    private void dpindex$fastTrigger(
            ServerPlayer player,
            Entity entity,
            DamageSource killingBlow,
            CallbackInfo ci
    ) {
        if (this instanceof IndexedCriterionTrigger<?> indexed
                && indexed.dpindex$getTriggerIndex() instanceof EntityEventTriggerIndex<?> rawIdx) {
            EntityEventTriggerIndex<KilledTrigger.TriggerInstance> idx =
                    (EntityEventTriggerIndex<KilledTrigger.TriggerInstance>) rawIdx;
            if (idx.dispatch(
                    player,
                    entity != null ? entity.getType() : null,
                    null,
                    () -> {
                        LootContext entityCtx = EntityPredicate.createContext(player, entity);
                        return inst -> inst.matches(player, entityCtx, killingBlow);
                    }
            )) {
                ci.cancel();
            }
        }
    }
}
