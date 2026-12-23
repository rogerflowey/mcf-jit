package com.mcfjit.fabric12111;

import com.mcfjit.turbo.AdvancementBenchmarkRunner;
import com.mcfjit.turbo.TurboAuditRunner;
import com.mcfjit.turbo.TurboConfig;
import com.mcfjit.turbo.TurboServerAccess;
import com.mcfjit.turbo.api.EntityIndexAccess;
import com.mcfjit.turbo.api.EntityIndexRegistry;
import com.mcfjit.turbo.common.TurboConfigState;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.ServerScoreboard;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.scores.Objective;
import net.minecraft.world.scores.PlayerScoreEntry;
import net.minecraft.world.scores.PlayerTeam;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.CompletableFuture;

/**
 * Automated real-Mixin headless dedicated server conformance E2E runner.
 * <p>
 * Dormant in production (installed ONLY when {@code -Dmcfjit.conformance.run=true} is passed).
 * Executes the cross-version {@code conf:*} Semantic Conformance Datapack under:
 * <ol>
 *   <li>Phase A: Pure Vanilla (MCF-JIT OFF + Datapack Turbo OFF) baseline snapshot</li>
 *   <li>Phase B: MCF-JIT + Datapack Turbo ON (with {@code -Dmcfjit.verify=true}) + 10x warmup + bit-exact snapshot diff</li>
 *   <li>Phase C: Full live runtime invariant audits ({@link TurboAuditRunner} incl. ALL registered
 *       {@code EntityType} selective-NBT parity, {@link McfJitAuditRunner}, and {@link AdvancementBenchmarkRunner})</li>
 *   <li>Phase D: 2 real {@code /reload} cycles + post-reload bit-exact parity + post-reload audits</li>
 * </ol>
 * Writes {@code conformance-result.json} to the server working directory and halts the server cleanly.
 */
final class ConformanceServerHarness {

    static final String RUN_PROP = "mcfjit.conformance.run";
    private static final Logger LOG = LoggerFactory.getLogger("mcf-jit-conformance");

    private static final List<String> IDENTITY_TAGS = List.of(
            "m_east", "m_west", "m_south", "as_north", "pig_se", "vil_nw", "zom_e", "disp_1");

    private enum Stage {
        WAIT_BOOT,
        PHASE_A_BASELINE,
        PHASE_B_WARMUP,
        PHASE_B_WAIT_ASYNC,
        PHASE_B_CHECK_AND_AUDIT,
        PHASE_D_RELOAD_1,
        PHASE_D_WAIT_RELOAD_1,
        PHASE_D_RELOAD_2,
        PHASE_D_WAIT_RELOAD_2,
        PHASE_D_WARMUP,
        PHASE_D_WAIT_ASYNC,
        PHASE_D_VERIFY_AND_FINISH,
        DONE
    }

    private Stage stage = Stage.WAIT_BOOT;
    private int ticks = 0;
    private int asyncWaitTicks = 0;
    private Map<String, String> baselineSnapshot;
    private CompletableFuture<Void> pendingReload;
    private final List<String> failures = new ArrayList<>();
    private final Map<String, Object> summary = new LinkedHashMap<>();

    private ConformanceServerHarness() {}

    static void installIfRequested() {
        if (!Boolean.getBoolean(RUN_PROP)) {
            return;
        }
        ConformanceServerHarness harness = new ConformanceServerHarness();
        ServerTickEvents.END_SERVER_TICK.register(harness::onEndTick);
        LOG.info("[CONFORMANCE] Installed headless real-Mixin conformance harness (verify={})",
                ServerJitManager.isVerifyEnabled());
    }

    private void onEndTick(MinecraftServer server) {
        if (stage == Stage.DONE) return;
        ticks++;
        try {
            switch (stage) {
                case WAIT_BOOT -> {
                    if (ticks == 1) {
                        CommandSourceStack src = server.createCommandSourceStack().withSuppressedOutput();
                        server.getCommands().performPrefixedCommand(src, "forceload add -16 -16 16 16");
                    } else if (ticks >= 5 && (areForceloadedChunksEntityTicking(server.overworld()) || ticks >= 200)) {
                        stage = Stage.PHASE_A_BASELINE;
                    }
                }
                case PHASE_A_BASELINE -> {
                    verifyMixinsActive(server);
                    CommandSourceStack src = server.createCommandSourceStack().withSuppressedOutput();
                    ServerJitManager mgr = ServerJitManager.getOrCreate(server);
                    TurboConfigState turboCfg = TurboServerAccess.of(server).config();

                    // Phase A: Pure Vanilla (JIT OFF + Turbo OFF)
                    mgr.setEnabled(false);
                    turboCfg.setAllEnabled(false);
                    TurboConfig.syncFieldsFromActive();

                    runConformancePass(server, src);
                    baselineSnapshot = captureWorldSnapshot(server);
                    summary.put("baselineKeys", baselineSnapshot.size());
                    if (baselineSnapshot.isEmpty() || !baselineSnapshot.containsKey("score:conf_s:#div")) {
                        failures.add("Conformance datapack failed to run in Phase A (missing score:conf_s:#div)");
                    }
                    LOG.info("[CONFORMANCE] Phase A (Vanilla OFF) captured {} deterministic state keys",
                            baselineSnapshot.size());
                    stage = Stage.PHASE_B_WARMUP;
                }
                case PHASE_B_WARMUP -> {
                    CommandSourceStack src = server.createCommandSourceStack().withSuppressedOutput();
                    ServerJitManager mgr = ServerJitManager.getOrCreate(server);
                    TurboConfigState turboCfg = TurboServerAccess.of(server).config();

                    // Phase B: MCF-JIT + Datapack Turbo ON
                    turboCfg.setAllEnabled(true);
                    TurboConfig.syncFieldsFromActive();
                    mgr.setEnabled(true);

                    for (int i = 0; i < 10; i++) {
                        runConformancePass(server, src);
                    }
                    asyncWaitTicks = 0;
                    stage = Stage.PHASE_B_WAIT_ASYNC;
                }
                case PHASE_B_WAIT_ASYNC -> {
                    ServerJitManager mgr = ServerJitManager.getOrCreate(server);
                    asyncWaitTicks++;
                    if ((mgr.pendingAsyncCompiles() == 0 && mgr.tier4TelemetrySnapshot().pendingAsyncTier4() == 0)
                            || asyncWaitTicks >= 60) {
                        stage = Stage.PHASE_B_CHECK_AND_AUDIT;
                    }
                }
                case PHASE_B_CHECK_AND_AUDIT -> {
                    CommandSourceStack src = server.createCommandSourceStack().withSuppressedOutput();
                    ServerJitManager mgr = ServerJitManager.getOrCreate(server);

                    // Execute final clean pass now that all async Tier-1 & Tier-4 compiles are installed
                    runConformancePass(server, src);
                    Map<String, String> jitSnapshot = captureWorldSnapshot(server);
                    compareSnapshots("PhaseB_JIT_vs_Vanilla", baselineSnapshot, jitSnapshot);

                    int compiled = mgr.compiledCount();
                    long jitEntries = mgr.jitEntryInvocations();
                    long verifyFails = mgr.verifyFailureCount();
                    long compileFails = mgr.compileFailures();
                    summary.put("phaseB_compiled", compiled);
                    summary.put("phaseB_jitEntries", jitEntries);
                    summary.put("phaseB_verifyFailures", verifyFails);
                    summary.put("phaseB_compileFailures", compileFails);
                    summary.put("phaseB_tier4Hits", mgr.tier4TelemetrySnapshot().totalTier4Hits());
                    LOG.info("[CONFORMANCE] {}", mgr.formatTier4StatsSummary());
                    if (compiled <= 0) failures.add("Phase B: expected compiledCount > 0, got " + compiled);
                    if (jitEntries <= 0) failures.add("Phase B: expected jitEntryInvocations > 0, got " + jitEntries);
                    if (verifyFails != 0) failures.add("Phase B: verifyFailureCount=" + verifyFails);
                    if (compileFails != 0) failures.add("Phase B: compileFailures=" + compileFails);

                    // Phase C: Live Runtime Invariant & Exhaustive EntityType NBT Audits
                    TurboAuditRunner.AuditReport turboAudit = TurboAuditRunner.run(server, src, true);
                    LOG.info("[CONFORMANCE] {}", turboAudit.format());
                    summary.put("turboAudit_worlds", turboAudit.worldsAudited());
                    summary.put("turboAudit_entities", turboAudit.entitiesAudited());
                    summary.put("turboAudit_nbtEntityTypes", turboAudit.entityTypesNbtAudited());
                    summary.put("turboAudit_nbtChecks", turboAudit.nbtChecksPerformed());
                    summary.put("turboAudit_selectors", turboAudit.selectorsAudited());
                    if (turboAudit.worldsAudited() <= 0 || turboAudit.entitiesAudited() < 8) {
                        failures.add("TurboAudit: expected active EntityIndex with >= 8 entities, got worlds="
                                + turboAudit.worldsAudited() + " entities=" + turboAudit.entitiesAudited());
                    }
                    if (!turboAudit.isClean()) {
                        for (String v : turboAudit.violations()) failures.add("TurboAudit: " + v);
                    }

                    McfJitAuditRunner.AuditReport jitAudit = McfJitAuditRunner.run(server, src);
                    LOG.info("[CONFORMANCE] {}", jitAudit.format());
                    summary.put("jitAudit_objectives", jitAudit.objectivesAudited());
                    summary.put("jitAudit_teams", jitAudit.teamsAudited());
                    summary.put("jitAudit_selectors", jitAudit.selectorsAudited());
                    if (!jitAudit.isClean()) {
                        for (String v : jitAudit.violations()) failures.add("McfJitAudit: " + v);
                    }

                    // Advancement Trigger Parity Check (index OFF vs ON)
                    String advReport = AdvancementBenchmarkRunner.run(server, 200);
                    boolean advPass = advReport.contains("PARITY: PASS");
                    summary.put("advParityPass", advPass);
                    LOG.info("[CONFORMANCE] Advancement parity check: {}", advPass ? "PASS" : "FAIL");
                    if (!advPass) {
                        failures.add("Advancement parity FAILED: " + advReport.lines().findFirst().orElse(""));
                    }

                    stage = Stage.PHASE_D_RELOAD_1;
                }
                case PHASE_D_RELOAD_1 -> {
                    LOG.info("[CONFORMANCE] Phase D: Triggering real /reload #1");
                    pendingReload = server.reloadResources(server.getPackRepository().getSelectedIds());
                    stage = Stage.PHASE_D_WAIT_RELOAD_1;
                }
                case PHASE_D_WAIT_RELOAD_1 -> {
                    if (pendingReload == null || pendingReload.isDone()) {
                        if (pendingReload != null && pendingReload.isCompletedExceptionally()) {
                            failures.add("Phase D: reload #1 completed exceptionally");
                        }
                        stage = Stage.PHASE_D_RELOAD_2;
                    }
                }
                case PHASE_D_RELOAD_2 -> {
                    LOG.info("[CONFORMANCE] Phase D: Triggering real /reload #2");
                    pendingReload = server.reloadResources(server.getPackRepository().getSelectedIds());
                    stage = Stage.PHASE_D_WAIT_RELOAD_2;
                }
                case PHASE_D_WAIT_RELOAD_2 -> {
                    if (pendingReload == null || pendingReload.isDone()) {
                        if (pendingReload != null && pendingReload.isCompletedExceptionally()) {
                            failures.add("Phase D: reload #2 completed exceptionally");
                        }
                        stage = Stage.PHASE_D_WARMUP;
                    }
                }
                case PHASE_D_WARMUP -> {
                    CommandSourceStack src = server.createCommandSourceStack().withSuppressedOutput();
                    for (int i = 0; i < 6; i++) {
                        runConformancePass(server, src);
                    }
                    asyncWaitTicks = 0;
                    stage = Stage.PHASE_D_WAIT_ASYNC;
                }
                case PHASE_D_WAIT_ASYNC -> {
                    ServerJitManager mgr = ServerJitManager.getOrCreate(server);
                    asyncWaitTicks++;
                    if ((mgr.pendingAsyncCompiles() == 0 && mgr.tier4TelemetrySnapshot().pendingAsyncTier4() == 0)
                            || asyncWaitTicks >= 60) {
                        stage = Stage.PHASE_D_VERIFY_AND_FINISH;
                    }
                }
                case PHASE_D_VERIFY_AND_FINISH -> {
                    CommandSourceStack src = server.createCommandSourceStack().withSuppressedOutput();
                    runConformancePass(server, src);
                    Map<String, String> postReloadSnapshot = captureWorldSnapshot(server);
                    compareSnapshots("PhaseD_PostReload_vs_Vanilla", baselineSnapshot, postReloadSnapshot);

                    TurboAuditRunner.AuditReport postTurbo = TurboAuditRunner.run(server, src, false);
                    McfJitAuditRunner.AuditReport postJit = McfJitAuditRunner.run(server, src);
                    if (!postTurbo.isClean()) {
                        for (String v : postTurbo.violations()) failures.add("PostReload TurboAudit: " + v);
                    }
                    if (!postJit.isClean()) {
                        for (String v : postJit.violations()) failures.add("PostReload McfJitAudit: " + v);
                    }
                    ServerJitManager mgr = ServerJitManager.getOrCreate(server);
                    summary.put("postReload_reloads", mgr.reloadCount());
                    summary.put("postReload_compiled", mgr.compiledCount());
                    summary.put("postReload_verifyFailures", mgr.verifyFailureCount());
                    if (mgr.reloadCount() < 2) {
                        failures.add("Expected reloadCount >= 2 after 2 reloads, got " + mgr.reloadCount());
                    }
                    if (mgr.compiledCount() <= 0) {
                        failures.add("Expected post-reload compiledCount > 0, got " + mgr.compiledCount());
                    }
                    finishAndHalt(server);
                }
                case DONE -> {}
            }
        } catch (Throwable t) {
            failures.add("Unhandled conformance exception in stage " + stage + ": " + t);
            LOG.error("[CONFORMANCE] Exception in stage {}", stage, t);
            finishAndHalt(server);
        }
    }

    private void verifyMixinsActive(MinecraftServer server) {
        if (!(server instanceof JitServerAccess)) {
            failures.add("MixinMinecraftServer (JitServerAccess) NOT applied!");
        }
        if (!(server instanceof TurboServerAccess)) {
            failures.add("Turbo MixinMinecraftServer (TurboServerAccess) NOT applied!");
        }
        ServerScoreboard sb = server.getScoreboard();
        if (!(sb instanceof TrackableScoreboard)) {
            failures.add("MixinScoreboard (TrackableScoreboard) NOT applied!");
        }
        if (!(sb instanceof ShadowSpillScoreboardAccess)) {
            failures.add("MixinScoreboard (ShadowSpillScoreboardAccess) NOT applied!");
        }
        EntityIndexAccess idx = EntityIndexRegistry.get(server.overworld());
        if (idx == null) {
            failures.add("MixinServerLevel (EntityIndexRegistry) NOT attached on overworld!");
        }
    }

    private static void runConformancePass(MinecraftServer server, CommandSourceStack src) {
        // Discard previous test entities cleanly without waiting 20 ticks for living-entity death animations
        List<Entity> toDiscard = new ArrayList<>();
        for (Entity e : server.overworld().getAllEntities()) {
            if (e.getTags().contains("conf_ent")) {
                toDiscard.add(e);
            }
        }
        for (Entity e : toDiscard) {
            e.discard();
        }
        server.getCommands().performPrefixedCommand(src, "function conf:cleanup");
        server.getCommands().performPrefixedCommand(src, "function conf:setup");
        server.getCommands().performPrefixedCommand(src, "function conf:run_all");
    }

    private static Map<String, String> captureWorldSnapshot(MinecraftServer server) {
        Map<String, String> snap = new TreeMap<>();
        ServerLevel overworld = server.overworld();

        // Map spawned entity UUIDs to deterministic identity tag labels so snapshots compare across runs!
        Map<String, String> uuidToIdentity = new HashMap<>();
        for (Entity e : overworld.getAllEntities()) {
            if (!e.getTags().contains("conf_ent")) continue;
            String label = identityLabelOf(e);
            uuidToIdentity.put(e.getStringUUID(), label);

            List<String> sortedTags = new ArrayList<>(e.getTags());
            Collections.sort(sortedTags);
            PlayerTeam team = e.getTeam();
            String entVal = String.format(Locale.ROOT,
                    "type=%s pos=(%.3f,%.3f,%.3f) rot=(%.2f,%.2f) noGrav=%s silent=%s team=%s tags=%s",
                    BuiltInRegistries.ENTITY_TYPE.getKey(e.getType()),
                    e.getX(), e.getY(), e.getZ(),
                    e.getYRot(), e.getXRot(),
                    e.isNoGravity(), e.isSilent(),
                    team != null ? team.getName() : "none",
                    sortedTags);
            snap.put("entity:" + label, entVal);
        }

        // Capture all conf_* scoreboard objectives
        ServerScoreboard sb = server.getScoreboard();
        for (Objective obj : sb.getObjectives()) {
            if (!obj.getName().startsWith("conf_")) continue;
            for (PlayerScoreEntry entry : sb.listPlayerScores(obj)) {
                String owner = uuidToIdentity.getOrDefault(entry.owner(), entry.owner());
                snap.put("score:" + obj.getName() + ":" + owner, Integer.toString(entry.value()));
            }
        }

        // Capture conf:st command storage
        CompoundTag st = server.getCommandStorage().get(net.minecraft.resources.Identifier.parse("conf:st"));
        snap.put("storage:conf:st", st != null ? st.toString() : "{}");

        return snap;
    }

    private static String identityLabelOf(Entity e) {
        for (String tag : IDENTITY_TAGS) {
            if (e.getTags().contains(tag)) return tag;
        }
        return "unknown_" + BuiltInRegistries.ENTITY_TYPE.getKey(e.getType());
    }

    private void compareSnapshots(String phase, Map<String, String> expected, Map<String, String> actual) {
        Set<String> allKeys = new TreeSet<>();
        allKeys.addAll(expected.keySet());
        allKeys.addAll(actual.keySet());
        int diffs = 0;
        for (String k : allKeys) {
            String ev = expected.get(k);
            String av = actual.get(k);
            if (!Objects.equals(ev, av)) {
                diffs++;
                if (diffs <= 20) {
                    failures.add(phase + " mismatch on [" + k + "]: vanilla=" + ev + " actual=" + av);
                }
            }
        }
        if (diffs > 20) {
            failures.add(phase + " had " + diffs + " total state mismatches");
        }
    }

    private void finishAndHalt(MinecraftServer server) {
        stage = Stage.DONE;
        boolean passed = failures.isEmpty();
        summary.put("status", passed ? "PASS" : "FAIL");
        summary.put("failureCount", failures.size());
        summary.put("verifyEnabled", ServerJitManager.isVerifyEnabled());

        StringBuilder json = new StringBuilder("{\n");
        for (var e : summary.entrySet()) {
            json.append("  ").append(WorldSnapshotDumper.jsonQuote(e.getKey())).append(": ");
            if (e.getValue() instanceof Number || e.getValue() instanceof Boolean) {
                json.append(e.getValue());
            } else {
                json.append(WorldSnapshotDumper.jsonQuote(String.valueOf(e.getValue())));
            }
            json.append(",\n");
        }
        json.append("  \"failures\": [");
        for (int i = 0; i < failures.size(); i++) {
            if (i > 0) json.append(", ");
            json.append(WorldSnapshotDumper.jsonQuote(failures.get(i)));
        }
        json.append("]\n}\n");

        try {
            Path out = Path.of("conformance-result.json");
            Files.writeString(out, json.toString(), StandardCharsets.UTF_8);
            LOG.info("[CONFORMANCE] Wrote {}", out.toAbsolutePath());
        } catch (Exception ex) {
            LOG.error("[CONFORMANCE] Failed writing conformance-result.json", ex);
        }

        if (passed) {
            LOG.info("[CONFORMANCE] PASS — 100% real-Mixin Vanilla parity, audits, NBT matrix & /reload verified!");
        } else {
            LOG.error("[CONFORMANCE] FAIL — {} failure(s):", failures.size());
            for (String f : failures) {
                LOG.error("[CONFORMANCE]   * {}", f);
            }
        }
        server.halt(false);
    }

    private static boolean areForceloadedChunksEntityTicking(ServerLevel overworld) {
        if (overworld == null) return false;
        for (int cx = -1; cx <= 1; cx++) {
            for (int cz = -1; cz <= 1; cz++) {
                if (!overworld.isPositionEntityTicking(new net.minecraft.core.BlockPos(cx * 16, 64, cz * 16))) {
                    return false;
                }
            }
        }
        return true;
    }
}
