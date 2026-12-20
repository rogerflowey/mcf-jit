package com.mcfjit.turbo.mixin;

import com.mcfjit.turbo.advancement.EntityEventTriggerIndex;
import com.mcfjit.turbo.advancement.IndexedCriterionTrigger;
import net.minecraft.advancements.criterion.EntityHurtPlayerTrigger;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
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
    private void dpturbo$fastTrigger(
            ServerPlayer player,
            DamageSource source,
            float dealt,
            float taken,
            boolean blocked,
            CallbackInfo ci
    ) {
        if (this instanceof IndexedCriterionTrigger<?> indexed
                && indexed.dpturbo$getTriggerIndex() instanceof EntityEventTriggerIndex<?> rawIdx) {
            EntityEventTriggerIndex<EntityHurtPlayerTrigger.TriggerInstance> idx =
                    (EntityEventTriggerIndex<EntityHurtPlayerTrigger.TriggerInstance>) rawIdx;
            Entity srcEntity = (source != null) ? source.getEntity() : null;
            EntityType<?> entityType = srcEntity != null ? srcEntity.getType() : null;
            int check = idx.checkDispatch(player, entityType, null);
            if (check == 0) {
                ci.cancel();
            } else if (check > 0) {
                idx.dispatchChecked(player, entityType, null,
                        inst -> inst.matches(player, source, dealt, taken, blocked));
                ci.cancel();
            }
        }
    }
}
