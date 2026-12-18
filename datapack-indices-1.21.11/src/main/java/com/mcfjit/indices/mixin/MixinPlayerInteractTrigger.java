package com.mcfjit.indices.mixin;

import com.mcfjit.indices.advancement.EntityEventTriggerIndex;
import com.mcfjit.indices.advancement.IndexedCriterionTrigger;
import net.minecraft.advancements.criterion.EntityPredicate;
import net.minecraft.advancements.criterion.PlayerInteractTrigger;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.storage.loot.LootContext;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(PlayerInteractTrigger.class)
public abstract class MixinPlayerInteractTrigger {

    @Inject(
            method = "trigger(Lnet/minecraft/server/level/ServerPlayer;Lnet/minecraft/world/item/ItemStack;Lnet/minecraft/world/entity/Entity;)V",
            at = @At("HEAD"),
            cancellable = true
    )
    @SuppressWarnings("unchecked")
    private void dpindex$fastTrigger(
            ServerPlayer player,
            ItemStack item,
            Entity entity,
            CallbackInfo ci
    ) {
        if (this instanceof IndexedCriterionTrigger<?> indexed
                && indexed.dpindex$getTriggerIndex() instanceof EntityEventTriggerIndex<?> rawIdx) {
            EntityEventTriggerIndex<PlayerInteractTrigger.TriggerInstance> idx =
                    (EntityEventTriggerIndex<PlayerInteractTrigger.TriggerInstance>) rawIdx;
            if (idx.dispatch(
                    player,
                    entity != null ? entity.getType() : null,
                    (item != null && !item.isEmpty()) ? item.getItem() : null,
                    () -> {
                        LootContext entityCtx = EntityPredicate.createContext(player, entity);
                        return inst -> inst.matches(item, entityCtx);
                    }
            )) {
                ci.cancel();
            }
        }
    }
}
