package com.mcfjit.turbo.mixin;

import net.minecraft.advancements.Advancement;
import net.minecraft.advancements.AdvancementProgress;
import net.minecraft.server.PlayerAdvancements;
import net.minecraft.server.level.ServerPlayer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

import java.util.Map;

@Mixin(PlayerAdvancements.class)
public interface AccessorPlayerAdvancements {
    @Accessor("progress")
    Map<Advancement, AdvancementProgress> dpturbo$getProgress();

    @Accessor("player")
    ServerPlayer dpturbo$getPlayer();
}
