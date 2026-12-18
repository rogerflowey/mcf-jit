package com.mcfjit.indices.mixin;

import net.minecraft.advancements.AdvancementHolder;
import net.minecraft.advancements.AdvancementProgress;
import net.minecraft.server.PlayerAdvancements;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.players.PlayerList;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

import java.util.Map;

@Mixin(PlayerAdvancements.class)
public interface AccessorPlayerAdvancements {
    @Accessor("player")
    ServerPlayer dpindex$getPlayer();

    @Accessor("playerList")
    PlayerList dpindex$getPlayerList();

    @Accessor("progress")
    Map<AdvancementHolder, AdvancementProgress> dpindex$getProgress();
}
