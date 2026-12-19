package com.mcfjit.turbo;

import com.mcfjit.turbo.advancement.AdvancementIndexBootstrap;
import com.mcfjit.turbo.advancement.AdvancementIndexRegistry;
import com.mcfjit.turbo.advancement.PredicateDeterminism;
import com.mcfjit.turbo.api.PredicateFastPathSpi;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Standalone Fabric 1.20.1 mod entrypoint for Datapack Turbo.
 * <p>
 * Has ZERO dependency on {@code mcf-ir} or {@code mcf-jit-codegen}: it accelerates any
 * Minecraft 1.20.1 server running Vanilla datapacks out of the box, and also exposes
 * {@link com.mcfjit.turbo.api.EntityIndexRegistry} and
 * {@link com.mcfjit.turbo.nbt.EntityNbtFilterBridge} for companion mods such as {@code mcf-jit}.
 */
public final class DatapackTurboMod implements ModInitializer {

    public static final String MOD_ID = "datapack_turbo";
    public static final Logger LOGGER = LoggerFactory.getLogger("DatapackTurbo");

    @Override
    public void onInitialize() {
        AdvancementIndexBootstrap.ensureRegistered();

        CommandRegistrationCallback.EVENT.register((dispatcher, registryAccess, environment) ->
                DatapackTurboCommand.register(dispatcher));

        ServerLifecycleEvents.SERVER_STARTED.register(server -> {
            AdvancementIndexBootstrap.ensureRegistered();
            PredicateDeterminism.clearCaches();
            PredicateFastPathSpi.notifyReload(server);
            LOGGER.info("Datapack Turbo 1.20.1 active (entityIndex={}, advIndex={}, nbtFilter={}, indexedTriggers={})",
                    TurboConfig.isEntityIndexEnabled(),
                    TurboConfig.isAdvancementIndexEnabled(),
                    TurboConfig.isNbtFilterEnabled(),
                    AdvancementIndexRegistry.indexedTriggerCount());
        });

        ServerLifecycleEvents.END_DATA_PACK_RELOAD.register((server, resourceManager, success) -> {
            if (success) {
                PredicateDeterminism.clearCaches();
                AdvancementIndexRegistry.onDataPackReload();
                PredicateFastPathSpi.notifyReload(server);
            }
        });

        ServerLifecycleEvents.SERVER_STOPPED.register(server -> {
            PredicateDeterminism.clearCaches();
            AdvancementIndexRegistry.clearAll();
            PredicateFastPathSpi.notifyReload(server);
        });
    }
}
