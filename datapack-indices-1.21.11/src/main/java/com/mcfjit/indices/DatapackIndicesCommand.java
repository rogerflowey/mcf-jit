package com.mcfjit.indices;

import com.mcfjit.indices.advancement.AdvancementIndexRegistry;
import com.mcfjit.indices.advancement.IndexCoverageSnapshot;
import com.mcfjit.indices.api.EntityIndexAccess;
import com.mcfjit.indices.api.EntityIndexRegistry;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;

import java.util.List;
import java.util.Map;

/**
 * Operator control, telemetry, and benchmark command:
 * <ul>
 *   <li>{@code /dpindex status}</li>
 *   <li>{@code /dpindex enable | disable}</li>
 *   <li>{@code /dpindex entity on | off}</li>
 *   <li>{@code /dpindex advancement on | off}</li>
 *   <li>{@code /dpindex stats}</li>
 *   <li>{@code /dpindex reset_stats}</li>
 *   <li>{@code /dpindex bench_adv <iterations>}</li>
 * </ul>
 */
public final class DatapackIndicesCommand {

    private DatapackIndicesCommand() {
    }

    public static void register(CommandDispatcher<CommandSourceStack> dispatcher) {
        dispatcher.register(
                Commands.literal("dpindex")
                        .requires(Commands.hasPermission(Commands.LEVEL_GAMEMASTERS))
                        .then(Commands.literal("status").executes(ctx -> status(ctx.getSource())))
                        .then(Commands.literal("enable").executes(ctx -> setAll(ctx.getSource(), true)))
                        .then(Commands.literal("disable").executes(ctx -> setAll(ctx.getSource(), false)))
                        .then(Commands.literal("entity")
                                .then(Commands.literal("on").executes(ctx -> setEntity(ctx.getSource(), true)))
                                .then(Commands.literal("off").executes(ctx -> setEntity(ctx.getSource(), false))))
                        .then(Commands.literal("advancement")
                                .then(Commands.literal("on").executes(ctx -> setAdvancement(ctx.getSource(), true)))
                                .then(Commands.literal("off").executes(ctx -> setAdvancement(ctx.getSource(), false))))
                        .then(Commands.literal("stats").executes(ctx -> stats(ctx.getSource())))
                        .then(Commands.literal("reset_stats").executes(ctx -> resetStats(ctx.getSource())))
                        .then(Commands.literal("bench_adv")
                                .executes(ctx -> benchAdv(ctx.getSource(), 1000))
                                .then(Commands.argument("iterations", IntegerArgumentType.integer(100, 50_000))
                                        .executes(ctx -> benchAdv(
                                                ctx.getSource(),
                                                IntegerArgumentType.getInteger(ctx, "iterations")
                                        ))))
        );
    }

    private static int status(CommandSourceStack src) {
        MinecraftServer server = src.getServer();
        StringBuilder sb = new StringBuilder();
        sb.append(String.format(
                "[dpindex status] entityIndex=%s | advancementIndex=%s\n",
                IndicesConfig.entityIndexEnabled,
                IndicesConfig.advancementIndexEnabled
        ));

        int activeWorlds = 0;
        int totalEntities = 0;
        for (ServerLevel level : server.getAllLevels()) {
            EntityIndexAccess idx = EntityIndexRegistry.get(level);
            if (idx != null) {
                if (idx.isActive()) activeWorlds++;
                totalEntities += idx.trackedCount();
                sb.append(String.format(
                        "  world %-24s active=%s tracked=%d types=%d tags=%d\n",
                        level.dimension().identifier(),
                        idx.isActive(),
                        idx.trackedCount(),
                        idx.indexedTypeCount(),
                        idx.indexedTagCount()
                ));
            }
        }
        sb.append(String.format("  worlds_active=%d | total_tracked_entities=%d\n", activeWorlds, totalEntities));

        List<IndexCoverageSnapshot> covs = AdvancementIndexRegistry.coverageSnapshots();
        int sumTotal = 0;
        int sumWild = 0;
        int sumParked = 0;
        int sumGated = 0;
        int sumIndexed = 0;
        for (IndexCoverageSnapshot s : covs) {
            sumTotal += s.totalListeners();
            sumWild += s.wildcardListeners();
            sumParked += s.parkedListeners();
            sumGated += s.gatedListeners();
            sumIndexed += s.indexedListeners();
            if (s.totalListeners() > 0) {
                sb.append(String.format(
                        "  trigger %-26s total=%d indexed=%d parked=%d gated=%d wildcard=%d pending=%d (%.1f%%)\n",
                        s.triggerName(),
                        s.totalListeners(),
                        s.indexedListeners(),
                        s.parkedListeners(),
                        s.gatedListeners(),
                        s.wildcardListeners(),
                        s.pendingTagListeners(),
                        s.indexedRatioPercent()
                ));
            }
        }
        double totalPct = sumTotal > 0 ? 100.0 * (sumTotal - sumWild) / sumTotal : 100.0;
        sb.append(String.format(
                "  adv_triggers_summary: total=%d indexed=%d parked=%d gated=%d wildcard=%d (coverage=%.1f%%)",
                sumTotal, sumIndexed, sumParked, sumGated, sumWild, totalPct
        ));

        String out = sb.toString();
        src.sendSuccess(() -> Component.literal(out), false);
        return totalEntities + sumTotal;
    }

    private static int setAll(CommandSourceStack src, boolean enabled) {
        IndicesConfig.setAllEnabled(enabled);
        src.sendSuccess(() -> Component.literal(
                "[dpindex] All indices " + (enabled ? "ENABLED" : "DISABLED")
        ), true);
        return 1;
    }

    private static int setEntity(CommandSourceStack src, boolean enabled) {
        IndicesConfig.entityIndexEnabled = enabled;
        src.sendSuccess(() -> Component.literal(
                "[dpindex] Entity index " + (enabled ? "ENABLED" : "DISABLED")
        ), true);
        return 1;
    }

    private static int setAdvancement(CommandSourceStack src, boolean enabled) {
        IndicesConfig.advancementIndexEnabled = enabled;
        src.sendSuccess(() -> Component.literal(
                "[dpindex] Advancement index " + (enabled ? "ENABLED" : "DISABLED")
        ), true);
        return 1;
    }

    private static int stats(CommandSourceStack src) {
        long advTotal = IndicesStats.advTotalListeners();
        long advCand = IndicesStats.advCandidateListeners();
        double skipPct = advTotal > 0 ? 100.0 * (advTotal - advCand) / advTotal : 0.0;

        StringBuilder sb = new StringBuilder();
        sb.append(String.format(
                "[dpindex stats]\n" +
                        "  entity: lookups=%d hits=%d emptyShortCircuits=%d spatialFallbacks=%d candidatesScanned=%d\n" +
                        "  advancement: calls=%d totalListeners=%d evaluated=%d skip=%.2f%% parkedSkips=%d gateSkips=%d cacheHits=%d",
                IndicesStats.entityLookups(),
                IndicesStats.entityIndexHits(),
                IndicesStats.entityEmptyShortCircuits(),
                IndicesStats.entitySpatialFallbacks(),
                IndicesStats.entityCandidatesScanned(),
                IndicesStats.advTriggerCalls(),
                advTotal,
                advCand,
                skipPct,
                IndicesStats.advParkedSkips(),
                IndicesStats.advGateSkips(),
                IndicesStats.advEvalCacheHits()
        ));

        for (Map.Entry<String, long[]> e : IndicesStats.perTriggerSnapshot().entrySet()) {
            long[] v = e.getValue();
            double tSkip = v[1] > 0 ? 100.0 * (v[1] - v[2]) / v[1] : 0.0;
            sb.append(String.format(
                    "\n  - %-26s calls=%d total=%d eval=%d skip=%.2f%%",
                    e.getKey(), v[0], v[1], v[2], tSkip
            ));
        }

        String out = sb.toString();
        src.sendSuccess(() -> Component.literal(out), false);
        return 1;
    }

    private static int resetStats(CommandSourceStack src) {
        IndicesStats.reset();
        src.sendSuccess(() -> Component.literal("[dpindex] Stats reset."), false);
        return 1;
    }

    private static int benchAdv(CommandSourceStack src, int iterations) {
        String result = AdvancementBenchmarkRunner.run(src.getServer(), iterations);
        src.sendSuccess(() -> Component.literal(result), false);
        return 1;
    }
}
