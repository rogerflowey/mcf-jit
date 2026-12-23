package com.mcfjit.turbo;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.serialization.MapCodec;
//? if >=26.4 {
import net.minecraft.commands.arguments.IntegerArgument;
//? } else {
/*import com.mojang.brigadier.arguments.IntegerArgumentType;*/
//? }
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;
import net.minecraft.server.permissions.PermissionCheck;
import net.minecraft.server.permissions.PermissionSet;
import net.minecraft.server.permissions.Permissions;

/**
 * Dev/harness-only Fabric initializer (never packaged into production {@code datapack-turbo} JARs).
 * Registers the opt-in {@code /dpturbo bench_adv} advancement benchmark subcommand.
 */
public final class DatapackTurboHarnessMod implements ModInitializer {

    private static final PermissionCheck BENCH_ADV_PERMISSION_CHECK = new PermissionCheck() {
        private final PermissionCheck ownerCheck = new PermissionCheck.Require(Permissions.COMMANDS_OWNER);

        @Override
        public boolean check(PermissionSet permissions) {
            return DatapackTurboCommand.isBenchAdvEnabled() && ownerCheck.check(permissions);
        }

        @Override
        public MapCodec<? extends PermissionCheck> codec() {
            return ownerCheck.codec();
        }
    };

    @Override
    public void onInitialize() {
        CommandRegistrationCallback.EVENT.register((dispatcher, registryAccess, environment) ->
                registerBenchCommand(dispatcher));
    }

    public static void registerBenchCommand(CommandDispatcher<CommandSourceStack> dispatcher) {
        dispatcher.register(
                Commands.literal("dpturbo")
                        .requires(Commands.hasPermission(new PermissionCheck.Require(Permissions.COMMANDS_GAMEMASTER)))
                        .then(Commands.literal("bench_adv")
                                .requires(Commands.hasPermission(BENCH_ADV_PERMISSION_CHECK))
                                .executes(ctx -> benchAdv(ctx.getSource(), 1000))
                                //? if >=26.4 {
                                .then(Commands.argument("iterations", IntegerArgument.integer(100, 50_000))
                                        .executes(ctx -> benchAdv(
                                                ctx.getSource(),
                                                IntegerArgument.getInteger(ctx, "iterations")
                                        ))))
                                //? } else {
                                /*.then(Commands.argument("iterations", IntegerArgumentType.integer(100, 50_000))
                                        .executes(ctx -> benchAdv(
                                                ctx.getSource(),
                                                IntegerArgumentType.getInteger(ctx, "iterations")
                                        ))))*/
                                //? }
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
