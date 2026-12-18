package com.mcfjit.indices;

import com.mcfjit.indices.advancement.AdvancementIndexBootstrap;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Standalone, zero-JIT pure-mechanism optimization mod for Minecraft 1.21.11 datapacks.
 * Provides live secondary entity indices ({@code tag}/{@code type}) and advancement trigger
 * inverted indices with per-trigger read-only evaluation caching.
 */
public final class DatapackIndicesMod implements ModInitializer {

    public static final String MOD_ID = "datapack_indices";
    public static final Logger LOGGER = LoggerFactory.getLogger(MOD_ID);

    @Override
    public void onInitialize() {
        AdvancementIndexBootstrap.installAll();
        CommandRegistrationCallback.EVENT.register((dispatcher, registryAccess, environment) ->
                DatapackIndicesCommand.register(dispatcher)
        );
        LOGGER.info("[datapack-indices] Initialized (entityIndex={}, advancementIndex={}, zero-JIT mode)",
                IndicesConfig.entityIndexEnabled, IndicesConfig.advancementIndexEnabled);
    }
}
