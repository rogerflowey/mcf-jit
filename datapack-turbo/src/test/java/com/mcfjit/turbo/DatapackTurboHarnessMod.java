package com.mcfjit.turbo;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;

/**
 * Dev/harness-only Fabric initializer (never packaged into production {@code datapack-turbo} JARs).
 * Registers the opt-in {@code /dpturbo bench_adv} advancement benchmark subcommand.
 */
public final class DatapackTurboHarnessMod implements ModInitializer {

    @Override
    public void onInitialize() {
        CommandRegistrationCallback.EVENT.register((dispatcher, registryAccess, environment) ->
                registerBenchCommand(dispatcher));
    }

    public static void registerBenchCommand(CommandDispatcher<CommandSourceStack> dispatcher) {
        dispatcher.register(
                Commands.literal("dpturbo")
                        //? if >=1.21.11 {
                        .requires(Commands.hasPermission(Commands.LEVEL_GAMEMASTERS))
                        //? } else {
                        //.requires(src -> src.hasPermission(Commands.LEVEL_GAMEMASTERS))
                        //? }
                        .then(Commands.literal("bench_adv")
                                //? if >=1.21.11 {
                                .requires(src -> DatapackTurboCommand.isBenchAdvEnabled()
                                        && Commands.hasPermission(Commands.LEVEL_OWNERS).test(src))
                                //? } else {
                                //.requires(src -> DatapackTurboCommand.isBenchAdvEnabled()
                                //        && src.hasPermission(Commands.LEVEL_OWNERS))
                                //? }
                                .executes(ctx -> benchAdv(ctx.getSource(), 1000))
                                .then(Commands.argument("iterations", IntegerArgumentType.integer(100, 50_000))
                                        .executes(ctx -> benchAdv(
                                                ctx.getSource(),
                                                IntegerArgumentType.getInteger(ctx, "iterations")
                                        ))))
        );
    }

    private static int benchAdv(CommandSourceStack src, int iterations) {
        if (!DatapackTurboCommand.isBenchAdvEnabled()) {
            src.sendFailure(Component.literal(
                    "[dpturbo] bench_adv is disabled. Start JVM with -D"
                            + DatapackTurboCommand.BENCH_ADV_ENABLE_PROP + "=true to enable."));
            return 0;
        }
        String result = AdvancementBenchmarkRunner.run(src.getServer(), iterations);
        src.sendSuccess(() -> Component.literal(result), false);
        return 1;
    }
}
