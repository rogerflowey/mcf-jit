package com.mcfjit.fabric12111.mixin;

import com.mcfjit.fabric12111.JitServerAccess;
import com.mcfjit.fabric12111.ServerJitManager;
import net.minecraft.server.MinecraftServer;
import org.jetbrains.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;

/**
 * Anchors a per-server {@link ServerJitManager} directly onto each {@link MinecraftServer}
 * instance, eliminating static singleton leaks across singleplayer worlds (ADR-7).
 */
@Mixin(MinecraftServer.class)
public abstract class MixinMinecraftServer implements JitServerAccess {

    @Unique
    @Nullable
    private volatile ServerJitManager mcfjit$jitManager;

    @Override
    @Nullable
    public ServerJitManager mcfjit$getJitManager() {
        return this.mcfjit$jitManager;
    }

    @Override
    public void mcfjit$setJitManager(@Nullable ServerJitManager manager) {
        this.mcfjit$jitManager = manager;
    }
}
