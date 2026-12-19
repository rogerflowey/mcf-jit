package com.mcfjit.turbo.mixin;

import net.minecraft.advancements.triggers.RecipeCraftedTrigger;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.item.crafting.Recipe;
import net.minecraft.world.item.ItemStack;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Invoker;

import java.util.List;

@Mixin(RecipeCraftedTrigger.TriggerInstance.class)
public interface InvokerRecipeCraftedInstance {
    @Invoker("matches")
    boolean dpturbo$matches(ResourceKey<Recipe<?>> recipeId, List<ItemStack> ingredients);
}
