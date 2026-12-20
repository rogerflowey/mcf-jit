package com.mcfjit.turbo.mixin;

import com.mcfjit.turbo.advancement.EntityEventTriggerIndex;
import com.mcfjit.turbo.advancement.IndexedCriterionTrigger;
import net.minecraft.advancements.predicates.entity.EntityPredicate;
import net.minecraft.advancements.triggers.PlayerInteractTrigger;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.item.Item;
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
    private void dpturbo$fastTrigger(
            ServerPlayer player,
            ItemStack item,
            Entity entity,
            CallbackInfo ci
    ) {
        if (this instanceof IndexedCriterionTrigger<?> indexed
                && indexed.dpturbo$getTriggerIndex() instanceof EntityEventTriggerIndex<?> rawIdx) {
            EntityEventTriggerIndex<PlayerInteractTrigger.TriggerInstance> idx =
                    (EntityEventTriggerIndex<PlayerInteractTrigger.TriggerInstance>) rawIdx;
            EntityType<?> entityType = entity != null ? entity.getType() : null;
            Item itemKey = item != null ? item.getItem() : null;
            int check = idx.checkDispatch(player, entityType, itemKey);
            if (check == 0) {
                ci.cancel();
            } else if (check > 0) {
                LootContext entityCtx = EntityPredicate.createContext(player, entity);
                idx.dispatchChecked(player, entityType, itemKey,
                        inst -> inst.matches(item, entityCtx));
                ci.cancel();
            }
        }
    }
}
