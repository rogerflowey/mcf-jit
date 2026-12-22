package com.mcfjit.turbo;

import com.mcfjit.turbo.common.TurboServerContext;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.storage.loot.LootContext;
import org.jetbrains.annotations.Nullable;

/**
 * Duck interface applied to {@link MinecraftServer} anchoring a server-scoped
 * {@link TurboServerContext} onto each server lifecycle (ADR-7).
 */
public interface TurboServerAccess {

    TurboServerContext dpturbo$getServerContext();

    /**
     * Resolves the server-scoped {@link TurboServerContext} owned by {@code server}, or returns
     * {@code null} when {@code server} is {@code null}. Uses a strictly weak fallback map for
     * unmixed headless-test {@link MinecraftServer} stubs so distinct servers remain isolated.
     */
    @Nullable
    static TurboServerContext get(@Nullable MinecraftServer server) {
        if (server == null) {
            return null;
        }
        if (server instanceof TurboServerAccess access) {
            return access.dpturbo$getServerContext();
        }
        return TurboConfig.unmixedContextFor(server);
    }

    /**
     * Resolves the {@link TurboServerContext} owned by {@code server}, falling back to
     * {@link TurboServerContext#active()} ONLY when {@code server} is {@code null}.
     */
    static TurboServerContext of(@Nullable MinecraftServer server) {
        return TurboServerContext.forContext(get(server));
    }

    /**
     * Resolves the owning {@link MinecraftServer} for {@code level}, or {@code null}.
     */
    @Nullable
    static MinecraftServer serverOf(@Nullable ServerLevel level) {
        if (level == null) {
            return null;
        }
        try {
            return level.getServer();
        } catch (NullPointerException ignored) {
            return null;
        }
    }

    /**
     * Resolves the owning {@link MinecraftServer} for {@code entity}, or {@code null}.
     */
    @Nullable
    static MinecraftServer serverOf(@Nullable Entity entity) {
        if (entity == null) {
            return null;
        }
        try {
            Level lvl = entity.level();
            return (lvl instanceof ServerLevel sl) ? sl.getServer() : null;
        } catch (NullPointerException ignored) {
            return null;
        }
    }

    /**
     * Resolves the owning {@link MinecraftServer} for {@code context}, or {@code null}.
     */
    @Nullable
    static MinecraftServer serverOf(@Nullable LootContext context) {
        if (context == null) return null;
        try {
            ServerLevel lvl = context.getLevel();
            return lvl != null ? lvl.getServer() : null;
        } catch (NullPointerException ignored) {
            return null;
        }
    }
}
