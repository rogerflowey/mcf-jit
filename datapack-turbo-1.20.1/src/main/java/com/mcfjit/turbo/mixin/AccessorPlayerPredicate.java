package com.mcfjit.turbo.mixin;

import net.minecraft.advancements.critereon.PlayerPredicate;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.GameType;
import org.jetbrains.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

import java.util.Map;

@Mixin(PlayerPredicate.class)
public interface AccessorPlayerPredicate {
    @Accessor("gameType")
    @Nullable GameType dpturbo$getGameType();

    @Accessor("advancements")
    Map<ResourceLocation, ?> dpturbo$getAdvancements();
}
