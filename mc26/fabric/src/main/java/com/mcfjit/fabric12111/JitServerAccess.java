package com.mcfjit.fabric12111;

import net.minecraft.server.MinecraftServer;
import org.jetbrains.annotations.Nullable;

/**
 * Duck interface applied to {@link MinecraftServer} anchoring a server-scoped
 * {@link ServerJitManager} directly onto each server instance (ADR-7).
 */
public interface JitServerAccess {

    @Nullable
    ServerJitManager mcfjit$getJitManager();

    void mcfjit$setJitManager(@Nullable ServerJitManager manager);

    @Nullable
    static ServerJitManager get(@Nullable MinecraftServer server) {
        return (server instanceof JitServerAccess access) ? access.mcfjit$getJitManager() : null;
    }
}
