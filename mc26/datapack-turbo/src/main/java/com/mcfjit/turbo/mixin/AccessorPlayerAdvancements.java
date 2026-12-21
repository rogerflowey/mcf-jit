package com.mcfjit.turbo.mixin;

import net.minecraft.advancements.AdvancementHolder;
import net.minecraft.advancements.AdvancementProgress;
import net.minecraft.server.PlayerAdvancements;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.players.PlayerList;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

import java.nio.file.Path;
import java.util.Map;

@Mixin(PlayerAdvancements.class)
public interface AccessorPlayerAdvancements {
    @Accessor("player")
    ServerPlayer dpturbo$getPlayer();

    @Accessor("playerList")
    PlayerList dpturbo$getPlayerList();

    @Accessor("progress")
    Map<AdvancementHolder, AdvancementProgress> dpturbo$getProgress();

    @Accessor("playerSavePath")
    Path dpturbo$getPlayerSavePath();
}
