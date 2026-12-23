package com.mcfjit.turbo;

import com.mcfjit.turbo.advancement.AdvancementIndexBootstrap;
import com.mcfjit.turbo.advancement.AdvancementIndexRegistry;
import com.mcfjit.turbo.advancement.PredicateDeterminism;
import com.mcfjit.turbo.common.TurboServerContext;
import com.mcfjit.turbo.entity.IndexedServerLevel;
import com.mcfjit.turbo.nbt.EntityNbtFilterBridge;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.minecraft.server.level.ServerLevel;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Standalone, zero-JIT pure-mechanism optimization mod for Minecraft 1.21.x datapacks.
 * Provides live secondary entity indices ({@code tag}/{@code type}/{@code type=#tag}),
 * advancement trigger inverted indices with per-trigger read-only evaluation caching,
 * and selective entity NBT serialization.
 */
public final class DatapackTurboMod implements ModInitializer {

    public static final String MOD_ID = "datapack_turbo";
    public static final Logger LOGGER = LoggerFactory.getLogger(MOD_ID);

    @Override
    public void onInitialize() {
        AdvancementIndexBootstrap.installAll();
        CommandRegistrationCallback.EVENT.register((dispatcher, registryAccess, environment) ->
                DatapackTurboCommand.register(dispatcher)
        );
        ServerLifecycleEvents.SERVER_STARTING.register(server -> {
            TurboServerContext ctx = TurboServerAccess.of(server);
            TurboServerContext.bindActive(ctx);
            TurboConfig.syncFieldsFromActive();
        });
        ServerLifecycleEvents.END_DATA_PACK_RELOAD.register((server, resourceManager, success) -> {
            PredicateDeterminism.clearCaches();
            EntityNbtFilterBridge.clearCaches();
        });
        ServerLifecycleEvents.SERVER_STOPPED.register(server -> {
            AdvancementIndexRegistry.onServerStopped(server);
            EntityNbtFilterBridge.clearCaches();
            for (ServerLevel level : server.getAllLevels()) {
                if (level instanceof IndexedServerLevel indexed) {
                    indexed.dpturbo$getEntityIndex().clear();
                }
            }
            TurboServerContext ctx = TurboServerAccess.get(server);
            if (ctx != null) {
                ctx.close();
            }
            TurboConfig.syncFieldsFromActive();
        });
        LOGGER.info("[datapack-turbo] Initialized (entityIndex={}, advancementIndex={}, nbtFilter={}, zero-JIT mode)",
                TurboConfig.isEntityIndexEnabled(),
                TurboConfig.isAdvancementIndexEnabled(),
                TurboConfig.isNbtFilterEnabled());
    }
}
