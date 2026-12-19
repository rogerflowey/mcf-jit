package com.mcfjit.turbo.mixin;

import net.minecraft.advancements.criterion.RecipeCraftedTrigger;
//? if >=1.21.2 {
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.item.crafting.Recipe;
//? } else {
//import net.minecraft.resources.Identifier;
//? }
import net.minecraft.world.item.ItemStack;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Invoker;

import java.util.List;

@Mixin(RecipeCraftedTrigger.TriggerInstance.class)
public interface InvokerRecipeCraftedInstance {
    //? if >=1.21.2 {
    @Invoker("matches")
    boolean dpturbo$matches(ResourceKey<Recipe<?>> recipeId, List<ItemStack> ingredients);
    //? } else {
    //@Invoker("matches")
    //boolean dpturbo$matches(Identifier recipeId, List<ItemStack> ingredients);
    //? }
}
