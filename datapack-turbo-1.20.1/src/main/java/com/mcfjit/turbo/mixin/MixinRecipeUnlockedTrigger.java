package com.mcfjit.turbo.mixin;

import com.mcfjit.turbo.advancement.IndexedCriterionTrigger;
import com.mcfjit.turbo.advancement.RecipeUnlockedTriggerIndex;
import net.minecraft.advancements.critereon.RecipeUnlockedTrigger;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.crafting.Recipe;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(RecipeUnlockedTrigger.class)
public abstract class MixinRecipeUnlockedTrigger {

    @Inject(
            method = "trigger(Lnet/minecraft/server/level/ServerPlayer;Lnet/minecraft/world/item/crafting/Recipe;)V",
            at = @At("HEAD"),
            cancellable = true
    )
    private void dpturbo$fastTrigger(ServerPlayer player, Recipe<?> recipe, CallbackInfo ci) {
        if (this instanceof IndexedCriterionTrigger<?> indexed
                && indexed.dpturbo$getTriggerIndex() instanceof RecipeUnlockedTriggerIndex idx) {
            if (idx.dispatch(player, recipe)) {
                ci.cancel();
            }
        }
    }
}
