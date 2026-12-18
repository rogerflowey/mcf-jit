package com.mcfjit.indices.mixin;

import net.minecraft.advancements.criterion.RecipeCraftedTrigger;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.crafting.Recipe;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Invoker;

import java.util.List;

@Mixin(RecipeCraftedTrigger.TriggerInstance.class)
public interface InvokerRecipeCraftedInstance {
    @Invoker("matches")
    boolean dpindex$matches(ResourceKey<Recipe<?>> recipeId, List<ItemStack> ingredients);
}
