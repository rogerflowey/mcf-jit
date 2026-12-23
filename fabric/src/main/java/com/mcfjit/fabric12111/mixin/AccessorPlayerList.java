package com.mcfjit.fabric12111.mixin;

import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.players.PlayerList;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Remapped production-safe accessor for {@link PlayerList} used by offline/lockstep replay
 * harnesses to register synthetic {@link ServerPlayer} instances cleanly without Mojang-name
 * reflection.
 */
@Mixin(PlayerList.class)
public interface AccessorPlayerList {

    @Accessor("players")
    List<ServerPlayer> mcfjit$getPlayers();

    @Accessor("playersByUUID")
    Map<UUID, ServerPlayer> mcfjit$getPlayersByUUID();
}
