package com.mcfjit.fabric12111;

import com.mcfjit.turbo.api.PredicateFastPathSpi;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerChunkEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;

public final class McfJitMod implements ModInitializer {

    @Override
    public void onInitialize() {
        CommandRegistrationCallback.EVENT.register((dispatcher, registryAccess, environment) ->
                McfJitCommand.register(dispatcher));
        ServerLifecycleEvents.SERVER_STOPPED.register(ServerJitManager::shutdown);
        ServerChunkEvents.CHUNK_UNLOAD.register((world, chunk) -> BlockRuntimeOps.onChunkUnload());
        // ADR-7 & ADR-8: register stateless server-routing SPI dispatcher (zero cross-server state!)
        PredicateFastPathSpi.register(McfJitPredicateFastPathProvider.SPI_DISPATCHER);
        ConformanceServerHarness.installIfRequested();
        DatapackVerifyAndReplayHarness.installIfRequested();
        BenchmarkServerHarness.installIfRequested();
        ServerJitManager.LOGGER.info("MCF-JIT (Orthogonal IR v2) Fabric mod initialized (lazy tiering threshold={}, server-scoped predicate SPI active)",
                ServerJitManager.T1_THRESHOLD);
    }
}
