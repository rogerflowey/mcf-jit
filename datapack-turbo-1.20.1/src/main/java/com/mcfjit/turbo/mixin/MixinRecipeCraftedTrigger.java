package com.mcfjit.turbo.mixin;

import com.mcfjit.turbo.advancement.IndexedCriterionTrigger;
import com.mcfjit.turbo.advancement.RecipeCraftedTriggerIndex;
import net.minecraft.advancements.critereon.RecipeCraftedTrigger;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.ItemStack;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.List;

@Mixin(RecipeCraftedTrigger.class)
public abstract class MixinRecipeCraftedTrigger {

    @Inject(
            method = "trigger(Lnet/minecraft/server/level/ServerPlayer;Lnet/minecraft/resources/ResourceLocation;Ljava/util/List;)V",
            at = @At("HEAD"),
            cancellable = true
    )
    private void dpturbo$fastTrigger(
            ServerPlayer player,
            ResourceLocation recipeId,
            List<ItemStack> ingredients,
            CallbackInfo ci
    ) {
        if (this instanceof IndexedCriterionTrigger<?> indexed
                && indexed.dpturbo$getTriggerIndex() instanceof RecipeCraftedTriggerIndex idx) {
            if (idx.dispatch(player, recipeId, ingredients)) {
                ci.cancel();
            }
        }
    }
}
