package com.mcfjit.fabric1201;

import com.mojang.brigadier.CommandDispatcher;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;

/**
 * Admin command {@code /mcfjit status|stats|enable|disable} for MC 1.20.1.
 */
public final class McfJitCommand {

    private McfJitCommand() {}

    public static void register(CommandDispatcher<CommandSourceStack> dispatcher) {
        dispatcher.register(Commands.literal("mcfjit")
                .requires(src -> src.hasPermission(2))
                .then(Commands.literal("status").executes(ctx -> {
                    ServerJitManager mgr = ServerJitManager.getOrCreate(ctx.getSource().getServer());
                    ctx.getSource().sendSuccess(() -> Component.literal(mgr.statusSummary()), false);
                    return 1;
                }))
                .then(Commands.literal("stats").executes(ctx -> {
                    ServerJitManager mgr = ServerJitManager.getOrCreate(ctx.getSource().getServer());
                    ctx.getSource().sendSuccess(() -> Component.literal(mgr.statsSummary()), false);
                    return 1;
                }))
                .then(Commands.literal("enable").executes(ctx -> {
                    ServerJitManager mgr = ServerJitManager.getOrCreate(ctx.getSource().getServer());
                    mgr.setEnabled(true);
                    ctx.getSource().sendSuccess(() -> Component.literal("MCF-JIT enabled."), false);
                    return 1;
                }))
                .then(Commands.literal("disable").executes(ctx -> {
                    ServerJitManager mgr = ServerJitManager.getOrCreate(ctx.getSource().getServer());
                    mgr.setEnabled(false);
                    ctx.getSource().sendSuccess(() -> Component.literal("MCF-JIT disabled (Vanilla fallback)."), false);
                    return 1;
                }))
        );
    }
}
