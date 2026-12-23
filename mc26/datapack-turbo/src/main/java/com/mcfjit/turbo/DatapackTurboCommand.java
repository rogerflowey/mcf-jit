package com.mcfjit.turbo;

import com.mcfjit.turbo.advancement.AdvancementIndexRegistry;
import com.mcfjit.turbo.api.EntityIndexAccess;
import com.mcfjit.turbo.api.EntityIndexRegistry;
import com.mcfjit.turbo.common.IndexCoverageSnapshot;
import com.mcfjit.turbo.common.TurboConfigState;
import com.mcfjit.turbo.common.TurboStatsCollector;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.serialization.MapCodec;
//? if >=26.4 {
import net.minecraft.commands.arguments.IntegerArgument;
//? } else {
/*import com.mojang.brigadier.arguments.IntegerArgumentType;*/
//? }
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;
import net.minecraft.server.permissions.PermissionCheck;
import net.minecraft.server.permissions.PermissionSet;
import net.minecraft.server.permissions.Permissions;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;

import java.util.List;
import java.util.Map;

/**
 * Operator control, telemetry, and benchmark command:
 * <ul>
 *   <li>{@code /dpturbo status}</li>
 *   <li>{@code /dpturbo enable | disable}</li>
 *   <li>{@code /dpturbo entity on | off}</li>
 *   <li>{@code /dpturbo advancement on | off}</li>
 *   <li>{@code /dpturbo nbt on | off}</li>
 *   <li>{@code /dpturbo stats}</li>
 *   <li>{@code /dpturbo reset_stats}</li>
 *   <li>{@code /dpturbo bench_adv [iterations]}</li>
 * </ul>
 */
public final class DatapackTurboCommand {

    public static final String BENCH_ADV_ENABLE_PROP = "datapack_turbo.enableBenchAdv";

    private static final PermissionCheck BENCH_ADV_PERMISSION_CHECK = new PermissionCheck() {
        private final PermissionCheck ownerCheck = new PermissionCheck.Require(Permissions.COMMANDS_OWNER);

        @Override
        public boolean check(PermissionSet permissions) {
            return isBenchAdvEnabled() && ownerCheck.check(permissions);
        }

        @Override
        public MapCodec<? extends PermissionCheck> codec() {
            return ownerCheck.codec();
        }
    };

    private DatapackTurboCommand() {
    }

    static boolean isBenchAdvEnabled() {
        return Boolean.getBoolean(BENCH_ADV_ENABLE_PROP);
    }

    public static void register(CommandDispatcher<CommandSourceStack> dispatcher) {
        dispatcher.register(
                Commands.literal("dpturbo")
                        .requires(Commands.hasPermission(new PermissionCheck.Require(Permissions.COMMANDS_GAMEMASTER)))
                        .then(Commands.literal("status").executes(ctx -> status(ctx.getSource())))
                        .then(Commands.literal("enable").executes(ctx -> setAll(ctx.getSource(), true)))
                        .then(Commands.literal("disable").executes(ctx -> setAll(ctx.getSource(), false)))
                        .then(Commands.literal("entity")
                                .then(Commands.literal("on").executes(ctx -> setEntity(ctx.getSource(), true)))
                                .then(Commands.literal("off").executes(ctx -> setEntity(ctx.getSource(), false))))
                        .then(Commands.literal("advancement")
                                .then(Commands.literal("on").executes(ctx -> setAdvancement(ctx.getSource(), true)))
                                .then(Commands.literal("off").executes(ctx -> setAdvancement(ctx.getSource(), false))))
                        .then(Commands.literal("nbt")
                                .then(Commands.literal("on").executes(ctx -> setNbt(ctx.getSource(), true)))
                                .then(Commands.literal("off").executes(ctx -> setNbt(ctx.getSource(), false))))
                        .then(Commands.literal("stats").executes(ctx -> stats(ctx.getSource())))
                        .then(Commands.literal("reset_stats").executes(ctx -> resetStats(ctx.getSource())))
                        .then(Commands.literal("audit")
                                .executes(ctx -> audit(ctx.getSource(), true))
                                .then(Commands.literal("quick").executes(ctx -> audit(ctx.getSource(), false))))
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

    private static int status(CommandSourceStack src) {
        MinecraftServer server = src.getServer();
        TurboConfigState cfg = TurboServerAccess.of(server).config();
        StringBuilder sb = new StringBuilder();
        sb.append(String.format(
                "[dpturbo status] entityIndex=%s | advancementIndex=%s | nbtFilter=%s\n",
                cfg.isEntityIndexEnabled(),
                cfg.isAdvancementIndexEnabled(),
                cfg.isNbtFilterEnabled()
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
        TurboServerAccess.of(src.getServer()).config().setAllEnabled(enabled);
        src.sendSuccess(() -> Component.literal(
                "[dpturbo] All optimizations " + (enabled ? "ENABLED" : "DISABLED")
        ), true);
        return 1;
    }

    private static int setEntity(CommandSourceStack src, boolean enabled) {
        TurboConfigState cfg = TurboServerAccess.of(src.getServer()).config();
        if (enabled && !cfg.isEnabled()) cfg.setEnabled(true);
        cfg.setEntityIndexEnabled(enabled);
        src.sendSuccess(() -> Component.literal(
                "[dpturbo] Entity index " + (enabled ? "ENABLED" : "DISABLED")
        ), true);
        return 1;
    }

    private static int setAdvancement(CommandSourceStack src, boolean enabled) {
        TurboConfigState cfg = TurboServerAccess.of(src.getServer()).config();
        if (enabled && !cfg.isEnabled()) cfg.setEnabled(true);
        cfg.setAdvancementIndexEnabled(enabled);
        src.sendSuccess(() -> Component.literal(
                "[dpturbo] Advancement index " + (enabled ? "ENABLED" : "DISABLED")
        ), true);
        return 1;
    }

    private static int setNbt(CommandSourceStack src, boolean enabled) {
        TurboConfigState cfg = TurboServerAccess.of(src.getServer()).config();
        if (enabled && !cfg.isEnabled()) cfg.setEnabled(true);
        cfg.setNbtFilterEnabled(enabled);
        src.sendSuccess(() -> Component.literal(
                "[dpturbo] Entity NBT filter " + (enabled ? "ENABLED" : "DISABLED")
        ), true);
        return 1;
    }

    private static int stats(CommandSourceStack src) {
        TurboStatsCollector s = TurboServerAccess.of(src.getServer()).stats();
        long advTotal = s.advTotalListeners();
        long advCand = s.advCandidateListeners();
        double skipPct = advTotal > 0 ? 100.0 * (advTotal - advCand) / advTotal : 0.0;

        StringBuilder sb = new StringBuilder();
        sb.append(String.format(
                "[dpturbo stats]\n" +
                        "  entity: lookups=%d hits=%d emptyShortCircuits=%d spatialFallbacks=%d candidatesScanned=%d\n" +
                        "  nbt: filteredReads=%d filteredPredicates=%d unfilteredFallbacks=%d\n" +
                        "  advancement: calls=%d totalListeners=%d evaluated=%d skip=%.2f%% parkedSkips=%d gateSkips=%d cacheHits=%d",
                s.entityLookups(),
                s.entityIndexHits(),
                s.entityEmptyShortCircuits(),
                s.entitySpatialFallbacks(),
                s.entityCandidatesScanned(),
                s.nbtFilteredReads(),
                s.nbtFilteredPredicates(),
                s.nbtUnfilteredFallbacks(),
                s.advTriggerCalls(),
                advTotal,
                advCand,
                skipPct,
                s.advParkedSkips(),
                s.advGateSkips(),
                s.advEvalCacheHits()
        ));

        for (Map.Entry<String, long[]> e : s.perTriggerSnapshot().entrySet()) {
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
        TurboServerAccess.of(src.getServer()).stats().reset();
        src.sendSuccess(() -> Component.literal("[dpturbo] Stats reset."), false);
        return 1;
    }

    private static int audit(CommandSourceStack src, boolean includeAllEntityTypesNbt) {
        TurboAuditRunner.AuditReport report = TurboAuditRunner.run(src.getServer(), src, includeAllEntityTypesNbt);
        String msg = report.format();
        if (report.isClean()) {
            src.sendSuccess(() -> Component.literal(msg), false);
            return 1;
        } else {
            src.sendFailure(Component.literal(msg));
            return 0;
        }
    }

    private static int benchAdv(CommandSourceStack src, int iterations) {
        if (!isBenchAdvEnabled()) {
            src.sendFailure(Component.literal(
                    "[dpturbo] bench_adv is disabled. Start JVM with -D" + BENCH_ADV_ENABLE_PROP + "=true to enable."));
            return 0;
        }
        String result = AdvancementBenchmarkRunner.run(src.getServer(), iterations);
        src.sendSuccess(() -> Component.literal(result), false);
        return 1;
    }
}
