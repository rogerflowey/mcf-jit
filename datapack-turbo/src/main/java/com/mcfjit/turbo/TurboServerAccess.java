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
     * Returns the {@link TurboServerContext} owned directly by {@code server}, or {@code null}
     * if {@code server} is {@code null} or does not implement {@link TurboServerAccess}.
     */
    @Nullable
    static TurboServerContext get(@Nullable MinecraftServer server) {
        if (server instanceof TurboServerAccess access) {
            return access.dpturbo$getServerContext();
        }
        return null;
    }

    /**
     * Resolves the {@link TurboServerContext} owned by {@code server}, or falls back to
     * {@link TurboServerContext#active()} when {@code server} is {@code null} or unmixed.
     */
    static TurboServerContext of(@Nullable MinecraftServer server) {
        return TurboServerContext.forContext(get(server));
    }

    /**
     * Resolves the owning {@link MinecraftServer} for {@code level}, or {@code null}.
     */
    @Nullable
    static MinecraftServer serverOf(@Nullable ServerLevel level) {
        return level != null ? level.getServer() : null;
    }

    /**
     * Resolves the owning {@link MinecraftServer} for {@code entity}, or {@code null}.
     */
    @Nullable
    static MinecraftServer serverOf(@Nullable Entity entity) {
        if (entity == null) return null;
        Level lvl = entity.level();
        return (lvl instanceof ServerLevel sl) ? sl.getServer() : null;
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
