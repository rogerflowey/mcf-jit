package com.mcfjit.fabric1201;

import com.mcfjit.turbo.api.PredicateFastPathSpi;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;

/**
 * Fabric 1.20.1 entrypoint for MCF-JIT.
 */
public final class McfJitMod implements ModInitializer {

    public static final String MOD_ID = "mcf_jit";

    @Override
    public void onInitialize() {
        PredicateFastPathSpi.register(McfJitPredicateFastPathProvider.INSTANCE);

        CommandRegistrationCallback.EVENT.register((dispatcher, registryAccess, environment) ->
                McfJitCommand.register(dispatcher));

        ServerLifecycleEvents.SERVER_STARTED.register(server -> {
            ServerJitManager mgr = ServerJitManager.getOrCreate(server);
            mgr.onServerStarted();
        });

        ServerLifecycleEvents.SERVER_STOPPED.register(server -> {
            ServerJitManager.remove(server);
            Mc1201RuntimeOps.clearCaches();
            FunctionSourceCapture.clear();
        });
    }
}
