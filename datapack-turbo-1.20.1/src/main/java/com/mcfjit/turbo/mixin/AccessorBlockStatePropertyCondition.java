package com.mcfjit.turbo.mixin;

import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.storage.loot.predicates.LootItemBlockStatePropertyCondition;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(LootItemBlockStatePropertyCondition.class)
public interface AccessorBlockStatePropertyCondition {
    @Accessor("block")
    Block dpturbo$getBlock();
}
