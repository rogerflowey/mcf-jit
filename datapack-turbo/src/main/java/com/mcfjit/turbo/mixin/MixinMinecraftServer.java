package com.mcfjit.turbo.mixin;

import com.mcfjit.turbo.TurboServerAccess;
import com.mcfjit.turbo.common.TurboServerContext;
import net.minecraft.server.MinecraftServer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;

/**
 * Anchors a per-server {@link TurboServerContext} onto every {@link MinecraftServer} instance (ADR-7).
 */
@Mixin(MinecraftServer.class)
public abstract class MixinMinecraftServer implements TurboServerAccess {

    @Unique
    private final TurboServerContext dpturbo$serverContext = new TurboServerContext();

    @Override
    public TurboServerContext dpturbo$getServerContext() {
        return this.dpturbo$serverContext;
    }
}
