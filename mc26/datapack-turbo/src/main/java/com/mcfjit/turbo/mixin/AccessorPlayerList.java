package com.mcfjit.turbo.mixin;

import net.minecraft.server.PlayerAdvancements;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.players.PlayerList;
import net.minecraft.stats.ServerStatsCounter;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

import java.util.List;
import java.util.Map;
import java.util.UUID;

@Mixin(PlayerList.class)
public interface AccessorPlayerList {
    @Accessor("players")
    List<ServerPlayer> dpturbo$getPlayers();

    @Accessor("playersByUUID")
    Map<UUID, ServerPlayer> dpturbo$getPlayersByUUID();

    @Accessor("advancements")
    Map<UUID, PlayerAdvancements> dpturbo$getAdvancements();

    @Accessor("stats")
    Map<UUID, ServerStatsCounter> dpturbo$getStats();
}
