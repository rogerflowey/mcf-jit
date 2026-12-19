package com.mcfjit.turbo;

import com.mcfjit.turbo.common.TurboServerContext;
import net.minecraft.server.MinecraftServer;
import org.jetbrains.annotations.Nullable;

/**
 * Duck interface applied to {@link MinecraftServer} anchoring a server-scoped
 * {@link TurboServerContext} onto each server lifecycle (ADR-7).
 */
public interface TurboServerAccess {

    TurboServerContext dpturbo$getServerContext();

    /**
     * Resolves the {@link TurboServerContext} owned by {@code server}, or falls back to
     * {@link TurboServerContext#active()} when {@code server} is {@code null} or unmixed.
     */
    static TurboServerContext of(@Nullable MinecraftServer server) {
        if (server instanceof TurboServerAccess access) {
            return access.dpturbo$getServerContext();
        }
        return TurboServerContext.active();
    }
}
