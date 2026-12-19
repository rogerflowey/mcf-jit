package com.mcfjit.turbo.mixin;

import com.mcfjit.turbo.advancement.EntityEventTriggerIndex;
import com.mcfjit.turbo.advancement.IndexedCriterionTrigger;
import net.minecraft.advancements.predicates.entity.EntityPredicate;
import net.minecraft.advancements.triggers.PlayerHurtEntityTrigger;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.storage.loot.LootContext;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(PlayerHurtEntityTrigger.class)
public abstract class MixinPlayerHurtEntityTrigger {

    @Inject(
            method = "trigger(Lnet/minecraft/server/level/ServerPlayer;Lnet/minecraft/world/entity/Entity;Lnet/minecraft/world/damagesource/DamageSource;FFZ)V",
            at = @At("HEAD"),
            cancellable = true
    )
    @SuppressWarnings("unchecked")
    private void dpturbo$fastTrigger(
            ServerPlayer player,
            Entity entity,
            DamageSource source,
            float dealt,
            float taken,
            boolean blocked,
            CallbackInfo ci
    ) {
        if (this instanceof IndexedCriterionTrigger<?> indexed
                && indexed.dpturbo$getTriggerIndex() instanceof EntityEventTriggerIndex<?> rawIdx) {
            EntityEventTriggerIndex<PlayerHurtEntityTrigger.TriggerInstance> idx =
                    (EntityEventTriggerIndex<PlayerHurtEntityTrigger.TriggerInstance>) rawIdx;
            if (idx.dispatch(
                    player,
                    entity != null ? entity.getType() : null,
                    null,
                    () -> {
                        LootContext entityCtx = EntityPredicate.createContext(player, entity);
                        return inst -> inst.matches(player, entityCtx, source, dealt, taken, blocked);
                    }
            )) {
                ci.cancel();
            }
        }
    }
}
