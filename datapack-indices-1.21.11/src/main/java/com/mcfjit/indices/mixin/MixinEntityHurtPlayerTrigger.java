package com.mcfjit.indices.mixin;

import com.mcfjit.indices.advancement.EntityEventTriggerIndex;
import com.mcfjit.indices.advancement.IndexedCriterionTrigger;
import net.minecraft.advancements.criterion.EntityHurtPlayerTrigger;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(EntityHurtPlayerTrigger.class)
public abstract class MixinEntityHurtPlayerTrigger {

    @Inject(
            method = "trigger(Lnet/minecraft/server/level/ServerPlayer;Lnet/minecraft/world/damagesource/DamageSource;FFZ)V",
            at = @At("HEAD"),
            cancellable = true
    )
    @SuppressWarnings("unchecked")
    private void dpindex$fastTrigger(
            ServerPlayer player,
            DamageSource source,
            float dealt,
            float taken,
            boolean blocked,
            CallbackInfo ci
    ) {
        if (this instanceof IndexedCriterionTrigger<?> indexed
                && indexed.dpindex$getTriggerIndex() instanceof EntityEventTriggerIndex<?> rawIdx) {
            EntityEventTriggerIndex<EntityHurtPlayerTrigger.TriggerInstance> idx =
                    (EntityEventTriggerIndex<EntityHurtPlayerTrigger.TriggerInstance>) rawIdx;
            Entity srcEntity = (source != null) ? source.getEntity() : null;
            if (idx.dispatch(
                    player,
                    srcEntity != null ? srcEntity.getType() : null,
                    null,
                    () -> inst -> inst.matches(player, source, dealt, taken, blocked)
            )) {
                ci.cancel();
            }
        }
    }
}
