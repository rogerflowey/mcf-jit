package com.mcfjit.fabric12111;

import com.mojang.brigadier.CommandDispatcher;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;
import net.minecraft.server.permissions.PermissionCheck;
import net.minecraft.server.permissions.Permissions;

import java.util.List;

/**
 * Operator control &amp; telemetry command:
 * {@code /mcfjit status | enable | disable | stats}.
 */
public final class McfJitCommand {

    private McfJitCommand() {}

    public static void register(CommandDispatcher<CommandSourceStack> dispatcher) {
        dispatcher.register(
                Commands.literal("mcfjit")
                        .requires(Commands.hasPermission(new PermissionCheck.Require(Permissions.COMMANDS_GAMEMASTER)))
                        .then(Commands.literal("status").executes(ctx -> status(ctx.getSource())))
                        .then(Commands.literal("enable").executes(ctx -> setEnabled(ctx.getSource(), true)))
                        .then(Commands.literal("disable").executes(ctx -> setEnabled(ctx.getSource(), false)))
                        .then(Commands.literal("stats").executes(ctx -> stats(ctx.getSource())))
                        .then(Commands.literal("audit").executes(ctx -> audit(ctx.getSource())))
        );
    }

    private static int status(CommandSourceStack src) {
        ServerJitManager mgr = ServerJitManager.getOrCreate(src.getServer());
        String msg = String.format(
                "[mcf-jit] enabled=%s | verify=%s | loadedSources=%d | compiled=%d | pendingAsync=%d | failures=%d | verifyFailures=%d | reloads=%d | deopts=%d | " +
                        "entries=%d (jit=%d, tier0=%d) | opaqueFallbacks=%d | macroFastDispatches=%d | compileMs=%.2f",
                mgr.isEnabled(),
                ServerJitManager.isVerifyEnabled(),
                mgr.rawSourceCount(),
                mgr.compiledCount(),
                mgr.pendingAsyncCompiles(),
                mgr.compileFailures(),
                mgr.verifyFailureCount(),
                mgr.reloadCount(),
                mgr.assumptionInvalidationCount(),
                mgr.totalEntryInvocations(),
                mgr.jitEntryInvocations(),
                mgr.tier0VanillaInvocations(),
                mgr.opaqueFallbackCount(),
                mgr.macroTemplateFastDispatches(),
                mgr.totalCompileNanos() / 1_000_000.0
        );
        src.sendSuccess(() -> Component.literal(msg), false);
        return mgr.compiledCount();
    }

    private static int setEnabled(CommandSourceStack src, boolean enable) {
        ServerJitManager mgr = ServerJitManager.getOrCreate(src.getServer());
        // Server-scoped toggle (updates both TieredCallSiteRuntime and server's PredicateFastPathProvider)
        mgr.setEnabled(enable);
        src.sendSuccess(() -> Component.literal("[mcf-jit] JIT execution " + (enable ? "ENABLED" : "DISABLED")), true);
        return 1;
    }

    private static int stats(CommandSourceStack src) {
        ServerJitManager mgr = ServerJitManager.getOrCreate(src.getServer());
        List<ServerJitManager.CompiledSlotSummary> top = mgr.topCompiledSlots(15);
        String out = formatStatsReport(mgr, top);
        src.sendSuccess(() -> Component.literal(out), false);
        return top.size();
    }

    private static int audit(CommandSourceStack src) {
        McfJitAuditRunner.AuditReport report = McfJitAuditRunner.run(src.getServer(), src);
        String msg = report.format();
        if (report.isClean()) {
            src.sendSuccess(() -> Component.literal(msg), false);
            return 1;
        } else {
            src.sendFailure(Component.literal(msg));
            return 0;
        }
    }

    static String formatStatsReport(ServerJitManager mgr, List<ServerJitManager.CompiledSlotSummary> top) {
        StringBuilder sb = new StringBuilder();
        sb.append(String.format(
                java.util.Locale.ROOT,
                "[mcf-jit stats] compiled=%d/%d | pendingAsync=%d | deopts=%d | compileMs=%.2f | jitEntries=%d | opaque=%d | macroFast=%d",
                mgr.compiledCount(), mgr.rawSourceCount(),
                mgr.pendingAsyncCompiles(),
                mgr.assumptionInvalidationCount(),
                mgr.totalCompileNanos() / 1_000_000.0,
                mgr.jitEntryInvocations(),
                mgr.opaqueFallbackCount(),
                mgr.macroTemplateFastDispatches()
        ));
        sb.append('\n').append(mgr.formatTier4StatsSummary());
        for (ServerJitManager.CompiledSlotSummary s : top) {
            sb.append(String.format("\n  - %s (%s): calls=%d",
                    s.id(), s.isMacro() ? "MACRO" : "PLAIN", s.invocations()));
        }
        return sb.toString();
    }
}
