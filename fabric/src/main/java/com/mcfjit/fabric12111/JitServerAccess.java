package com.mcfjit.fabric12111;

import org.jetbrains.annotations.Nullable;

/**
 * Duck interface injected onto {@link net.minecraft.server.MinecraftServer} anchoring the
 * server-scoped {@link ServerJitManager} directly to the server lifecycle (ADR-7).
 */
public interface JitServerAccess {
    @Nullable
    ServerJitManager mcfjit$getJitManager();

    void mcfjit$setJitManager(@Nullable ServerJitManager manager);
}
