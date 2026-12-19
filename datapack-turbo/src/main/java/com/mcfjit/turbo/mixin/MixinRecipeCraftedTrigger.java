package com.mcfjit.turbo.mixin;

import com.mcfjit.turbo.advancement.IndexedCriterionTrigger;
import com.mcfjit.turbo.advancement.RecipeCraftedTriggerIndex;
import net.minecraft.advancements.criterion.RecipeCraftedTrigger;
//? if >=1.21.2 {
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.item.crafting.Recipe;
//? } else {
//import net.minecraft.resources.Identifier;
//? }
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.ItemStack;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.List;

@Mixin(RecipeCraftedTrigger.class)
public abstract class MixinRecipeCraftedTrigger {

    //? if >=1.21.2 {
    @Inject(
            method = "trigger(Lnet/minecraft/server/level/ServerPlayer;Lnet/minecraft/resources/ResourceKey;Ljava/util/List;)V",
            at = @At("HEAD"),
            cancellable = true
    )
    private void dpturbo$fastTrigger(
            ServerPlayer player,
            ResourceKey<Recipe<?>> recipeId,
            List<ItemStack> ingredients,
            CallbackInfo ci
    ) {
        if (this instanceof IndexedCriterionTrigger<?> indexed
                && indexed.dpturbo$getTriggerIndex() instanceof RecipeCraftedTriggerIndex idx
                && idx.dispatch(player, recipeId, ingredients)) {
            ci.cancel();
        }
    }
    //? } else {
    //@Inject(
    //        method = "trigger(Lnet/minecraft/server/level/ServerPlayer;Lnet/minecraft/resources/Identifier;Ljava/util/List;)V",
    //        at = @At("HEAD"),
    //        cancellable = true
    //)
    //private void dpturbo$fastTrigger(
    //        ServerPlayer player,
    //        Identifier recipeId,
    //        List<ItemStack> ingredients,
    //        CallbackInfo ci
    //) {
    //    if (this instanceof IndexedCriterionTrigger<?> indexed
    //            && indexed.dpturbo$getTriggerIndex() instanceof RecipeCraftedTriggerIndex idx
    //            && idx.dispatch(player, recipeId, ingredients)) {
    //        ci.cancel();
    //    }
    //}
    //? }
}
