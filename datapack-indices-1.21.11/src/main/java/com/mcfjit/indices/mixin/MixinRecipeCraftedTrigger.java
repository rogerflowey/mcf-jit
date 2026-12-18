package com.mcfjit.indices.mixin;

import com.mcfjit.indices.advancement.IndexedCriterionTrigger;
import com.mcfjit.indices.advancement.RecipeCraftedTriggerIndex;
import net.minecraft.advancements.criterion.RecipeCraftedTrigger;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.crafting.Recipe;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.List;

@Mixin(RecipeCraftedTrigger.class)
public abstract class MixinRecipeCraftedTrigger {

    @Inject(
            method = "trigger(Lnet/minecraft/server/level/ServerPlayer;Lnet/minecraft/resources/ResourceKey;Ljava/util/List;)V",
            at = @At("HEAD"),
            cancellable = true
    )
    private void dpindex$fastTrigger(
            ServerPlayer player,
            ResourceKey<Recipe<?>> recipeId,
            List<ItemStack> ingredients,
            CallbackInfo ci
    ) {
        if (this instanceof IndexedCriterionTrigger<?> indexed
                && indexed.dpindex$getTriggerIndex() instanceof RecipeCraftedTriggerIndex idx
                && idx.dispatch(player, recipeId, ingredients)) {
            ci.cancel();
        }
    }
}
