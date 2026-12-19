package com.mcfjit.turbo;

import com.mcfjit.turbo.advancement.AdvancementIndexBootstrap;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Standalone, zero-JIT pure-mechanism optimization mod for Minecraft 1.21.11 datapacks.
 * Provides live secondary entity indices ({@code tag}/{@code type}), advancement trigger
 * inverted indices with per-trigger read-only evaluation caching, and selective entity NBT
 * serialization via {@link com.mcfjit.turbo.nbt.FilteringValueOutput}.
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
        LOGGER.info("[datapack-turbo] Initialized (entityIndex={}, advancementIndex={}, nbtFilter={}, zero-JIT mode)",
                TurboConfig.entityIndexEnabled, TurboConfig.advancementIndexEnabled, TurboConfig.nbtFilterEnabled);
    }
}
