package com.mcfjit.turbo.mixin;

import net.minecraft.advancements.critereon.RecipeCraftedTrigger;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.item.ItemStack;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;
import org.spongepowered.asm.mixin.gen.Invoker;

import java.util.List;

@Mixin(RecipeCraftedTrigger.TriggerInstance.class)
public interface AccessorRecipeCraftedInstance {
    @Accessor("recipeId")
    ResourceLocation dpturbo$getRecipeId();

    @Invoker("matches")
    boolean dpturbo$invokeMatches(ResourceLocation recipeId, List<ItemStack> ingredients);
}
