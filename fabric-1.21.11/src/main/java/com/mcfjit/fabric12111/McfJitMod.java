package com.mcfjit.fabric12111;

import com.mcfjit.turbo.api.PredicateFastPathSpi;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;

public final class McfJitMod implements ModInitializer {

    @Override
    public void onInitialize() {
        CommandRegistrationCallback.EVENT.register((dispatcher, registryAccess, environment) ->
                McfJitCommand.register(dispatcher));
        ServerLifecycleEvents.SERVER_STOPPED.register(ServerJitManager::shutdown);
        // === PREDICATE IR V2 ===
        PredicateFastPathSpi.register(McfJitPredicateFastPathProvider.INSTANCE);
        ServerJitManager.LOGGER.info("MCF-JIT (Orthogonal IR v2) Fabric 1.21.11 mod initialized (lazy tiering threshold={}, predicate SPI active)",
                ServerJitManager.T1_THRESHOLD);
    }
}
