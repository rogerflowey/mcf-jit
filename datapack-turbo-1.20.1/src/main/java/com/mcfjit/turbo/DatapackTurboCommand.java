package com.mcfjit.turbo;

import com.mcfjit.turbo.advancement.AdvancementIndexRegistry;
import com.mcfjit.turbo.advancement.IndexCoverageSnapshot;
import com.mcfjit.turbo.api.EntityIndexAccess;
import com.mcfjit.turbo.api.EntityIndexRegistry;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;

/**
 * Admin &amp; benchmark command {@code /dpturbo} for Datapack Turbo 1.20.1.
 */
public final class DatapackTurboCommand {

    private DatapackTurboCommand() {}

    public static void register(CommandDispatcher<CommandSourceStack> dispatcher) {
        dispatcher.register(Commands.literal("dpturbo")
                .requires(src -> src.hasPermission(2))
                .then(Commands.literal("status").executes(ctx -> {
                    CommandSourceStack src = ctx.getSource();
                    int totalEnt = 0, totalTags = 0;
                    for (ServerLevel lvl : src.getServer().getAllLevels()) {
                        EntityIndexAccess idx = EntityIndexRegistry.get(lvl);
                        if (idx != null) {
                            totalEnt += idx.totalTrackedEntities();
                            totalTags += idx.distinctTagCount();
                        }
                    }
                    int advTotal = 0, advIndexed = 0, advParked = 0;
                    for (IndexCoverageSnapshot s : AdvancementIndexRegistry.snapshots()) {
                        advTotal += s.totalListeners();
                        advIndexed += s.indexedListeners();
                        advParked += s.parkedListeners();
                    }
                    String msg = String.format(
                            "DatapackTurbo 1.20.1 | master=%s entityIndex=%s advIndex=%s nbtFilter=%s | trackedEntities=%d distinctTags=%d | triggers=%d listeners=%d indexed=%d parked=%d",
                            TurboConfig.isMasterEnabled(),
                            TurboConfig.isEntityIndexFlag(),
                            TurboConfig.isAdvancementIndexFlag(),
                            TurboConfig.isNbtFilterFlag(),
                            totalEnt, totalTags,
                            AdvancementIndexRegistry.indexedTriggerCount(),
                            advTotal, advIndexed, advParked);
                    src.sendSuccess(() -> Component.literal(msg), false);
                    return 1;
                }))
                .then(Commands.literal("stats").executes(ctx -> {
                    CommandSourceStack src = ctx.getSource();
                    long advTot = TurboStats.advListenersTotal();
                    long advEval = TurboStats.advListenersEvaluated();
                    double skipPct = advTot > 0 ? (100.0 * (advTot - advEval) / advTot) : 0.0;
                    String msg = String.format(
                            "DatapackTurbo stats | EntityIndex: hits=%d fallbacks=%d examined=%d avoided=%d | AdvIndex: dispatches=%d totalListeners=%d evaluated=%d skip=%.1f%% parked=%d gateSkips=%d fastRejects=%d locCacheHits=%d refCacheHits=%d grants=%d | NbtFilter: reads=%d predicates=%d fallbacks=%d",
                            TurboStats.entityIndexHits(),
                            TurboStats.entityIndexFallbacks(),
                            TurboStats.entityCandidatesExamined(),
                            TurboStats.entityEntitiesAvoided(),
                            TurboStats.advDispatches(),
                            advTot, advEval, skipPct,
                            TurboStats.advListenersParked(),
                            TurboStats.advGateSkips(),
                            TurboStats.advFastRejects(),
                            TurboStats.advLocationCacheHits(),
                            TurboStats.advConditionRefCacheHits(),
                            TurboStats.advGrants(),
                            TurboStats.nbtFilteredReads(),
                            TurboStats.nbtFilteredPredicates(),
                            TurboStats.nbtUnfilteredFallbacks());
                    src.sendSuccess(() -> Component.literal(msg), false);
                    return 1;
                }))
                .then(Commands.literal("reset_stats").executes(ctx -> {
                    TurboStats.reset();
                    ctx.getSource().sendSuccess(() -> Component.literal("DatapackTurbo stats reset."), false);
                    return 1;
                }))
                .then(Commands.literal("enable").executes(ctx -> {
                    TurboConfig.setMasterEnabled(true);
                    ctx.getSource().sendSuccess(() -> Component.literal("DatapackTurbo enabled."), false);
                    return 1;
                }))
                .then(Commands.literal("disable").executes(ctx -> {
                    TurboConfig.setMasterEnabled(false);
                    ctx.getSource().sendSuccess(() -> Component.literal("DatapackTurbo disabled."), false);
                    return 1;
                }))
                .then(Commands.literal("entity")
                        .then(Commands.literal("on").executes(ctx -> {
                            TurboConfig.setEntityIndexEnabled(true);
                            ctx.getSource().sendSuccess(() -> Component.literal("DatapackTurbo entity index ON."), false);
                            return 1;
                        }))
                        .then(Commands.literal("off").executes(ctx -> {
                            TurboConfig.setEntityIndexEnabled(false);
                            ctx.getSource().sendSuccess(() -> Component.literal("DatapackTurbo entity index OFF."), false);
                            return 1;
                        })))
                .then(Commands.literal("advancement")
                        .then(Commands.literal("on").executes(ctx -> {
                            TurboConfig.setAdvancementIndexEnabled(true);
                            ctx.getSource().sendSuccess(() -> Component.literal("DatapackTurbo advancement index ON."), false);
                            return 1;
                        }))
                        .then(Commands.literal("off").executes(ctx -> {
                            TurboConfig.setAdvancementIndexEnabled(false);
                            ctx.getSource().sendSuccess(() -> Component.literal("DatapackTurbo advancement index OFF."), false);
                            return 1;
                        })))
                .then(Commands.literal("nbt")
                        .then(Commands.literal("on").executes(ctx -> {
                            TurboConfig.setNbtFilterEnabled(true);
                            ctx.getSource().sendSuccess(() -> Component.literal("DatapackTurbo NBT filter ON."), false);
                            return 1;
                        }))
                        .then(Commands.literal("off").executes(ctx -> {
                            TurboConfig.setNbtFilterEnabled(false);
                            ctx.getSource().sendSuccess(() -> Component.literal("DatapackTurbo NBT filter OFF."), false);
                            return 1;
                        })))
                .then(Commands.literal("bench_adv")
                        .executes(ctx -> AdvancementBenchmarkRunner.run(ctx.getSource(), 2000))
                        .then(Commands.argument("iterations", IntegerArgumentType.integer(100, 100000))
                                .executes(ctx -> AdvancementBenchmarkRunner.run(
                                        ctx.getSource(), IntegerArgumentType.getInteger(ctx, "iterations")))))
        );
    }
}
