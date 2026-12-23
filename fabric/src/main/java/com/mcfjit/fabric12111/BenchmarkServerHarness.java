package com.mcfjit.fabric12111;

import com.mcfjit.turbo.AdvancementBenchmarkRunner;
import com.mcfjit.turbo.TurboConfig;
import com.mcfjit.turbo.TurboServerAccess;
import com.mcfjit.turbo.common.TurboConfigState;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.functions.CommandFunction;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.ServerScoreboard;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.scores.Objective;
import net.minecraft.world.scores.PlayerScoreEntry;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.lang.management.ThreadMXBean;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Automated Phase 3 Reproducible Real-Mixin Headless Evaluation Harness (MC 1.21.1–1.21.11).
 * <p>
 * Completely dormant in production (ZERO overhead or listeners unless
 * {@code -Dmcfjit.bench.run=true} is explicitly passed).
 * <p>
 * Runs a 3-way ablation ({@code vanilla} [JIT OFF + Turbo OFF], {@code turbo} [JIT OFF + Turbo ON],
 * {@code jit} [JIT ON + Turbo ON]) across all 10 orthogonal workloads in {@code evaluation/datapack/},
 * measuring:
 * <ul>
 *   <li>Per-tick steady-state wall time (ns) -> Mean / P50 / P95 / P99 / Max / 95% CI</li>
 *   <li>Cold-to-warm JIT warmup tick timings (ns) -> Warmup P99</li>
 *   <li>Per-tick server-thread heap allocation bytes ({@code com.sun.management.ThreadMXBean})</li>
 *   <li>GC pause count &amp; duration deltas</li>
 *   <li>100% bit-exact deterministic checksum parity gate across all modes</li>
 *   <li>Advancement trigger benchmark &amp; parity via {@link AdvancementBenchmarkRunner}</li>
 * </ul>
 * Writes structured JSON to {@code -Dmcfjit.bench.out} (default {@code eval-result.json}) and halts cleanly.
 */
final class BenchmarkServerHarness {

    static final String RUN_PROP = "mcfjit.bench.run";
    private static final Logger LOG = LoggerFactory.getLogger("mcf-jit-bench");
    private static final Pattern ADV_BENCH_LINE = Pattern.compile(
            "BENCH\\s+(\\S+)\\s+\\|\\s+vanilla=([0-9.]+)\\s+ms/1k\\s+\\|\\s+indexed=([0-9.]+)\\s+ms/1k\\s+\\|\\s+speedup=([0-9.]+)x\\s+\\|\\s+skip=([0-9.]+)%");

    private record WorkloadSpec(
            String id,
            String category,
            String description,
            String setupFn,
            String tickFn,
            String checksumHolder,
            boolean reloadBeforeJit
    ) {}

    private static final List<WorkloadSpec> ALL_WORKLOADS = List.of(
            new WorkloadSpec("compute_loop", "jit_core",
                    "2,000 scoreboard loop iterations/tick (tail-rec -> loop + slot promotion)",
                    "eval:w_compute_setup", "eval:w_compute_tick", "#ck_compute", false),
            new WorkloadSpec("switch_128", "jit_core",
                    "64x 128-way ScoreSwitch table dispatch/tick",
                    "eval:w_switch_setup", "eval:w_switch_tick", "#ck_switch", false),
            new WorkloadSpec("raycast_5d", "jit_core",
                    "32x 60-step 5D positioned raycast/tick (block checks + local coords)",
                    "eval:w_raycast_setup", "eval:w_raycast_tick", "#ck_raycast", false),
            new WorkloadSpec("macro_tier4", "jit_macro",
                    "200x polymorphic dynamic + SNBT macro calls/tick (Tier-4 Packrat)",
                    "eval:w_macro_setup", "eval:w_macro_tick", "#ck_macro", false),
            new WorkloadSpec("selector_50", "scaling_selector",
                    "Entity selector suite with N=50 live entities",
                    "eval:w_sel_setup_50", "eval:w_sel_tick", "#ck_sel", false),
            new WorkloadSpec("selector_200", "scaling_selector",
                    "Entity selector suite with N=200 live entities",
                    "eval:w_sel_setup_200", "eval:w_sel_tick", "#ck_sel", false),
            new WorkloadSpec("selector_500", "scaling_selector",
                    "Entity selector suite with N=500 live entities",
                    "eval:w_sel_setup_500", "eval:w_sel_tick", "#ck_sel", false),
            new WorkloadSpec("entity_nbt_read", "turbo_nbt",
                    "32 Villagers selective entity NBT reads + @e[nbt=] filters",
                    "eval:w_ent_nbt_setup", "eval:w_ent_nbt_tick", "#ck_ent_nbt", false),
            new WorkloadSpec("storage_nbt_pred", "jit_storage_pred",
                    "Storage NBT read/modify + compiled JSON predicate fast-path",
                    "eval:w_storage_pred_setup", "eval:w_storage_pred_tick", "#ck_storage_pred", false),
            new WorkloadSpec("cold_reload_idle", "lazy_tiering",
                    "Idle tick after /reload with 60 cold functions (lazy tiering check)",
                    "eval:w_cold_setup", "eval:w_cold_tick", "#ck_cold", true)
    );

    private static final class ModeResult {
        final String mode;
        final long[] warmupTickNs;
        final long[] tickNs;
        final long[] allocBytes;
        int warmupCount = 0;
        int measureCount = 0;
        long gcCountStart = 0;
        long gcTimeMsStart = 0;
        long gcCountDelta = 0;
        long gcTimeMsDelta = 0;
        int checksum = 0;
        boolean checksumPresent = false;
        // Telemetry captured at end of mode
        int compiledCount = 0;
        long jitEntriesDelta = 0;
        long tier4HitsDelta = 0;
        int tier4Shapes = 0;
        long verifyFailures = 0;
        long compileFailures = 0;
        long jitEntriesStart = 0;
        long tier4HitsStart = 0;

        ModeResult(String mode, int warmupCap, int measureCap) {
            this.mode = mode;
            this.warmupTickNs = new long[warmupCap];
            this.tickNs = new long[measureCap];
            this.allocBytes = new long[measureCap];
        }
    }

    private enum Stage {
        WAIT_BOOT,
        START_WORKLOAD_MODE,
        WAIT_RELOAD,
        WARMUP_TICK,
        WAIT_ASYNC_COMPILE,
        POST_COMPILE_C2_WARMUP,
        GC_SETTLE,
        RESET_FOR_MEASURE,
        MEASURE_SETTLE_TICK,
        MEASURE_TICK,
        RUN_ADVANCEMENT_BENCH,
        DONE
    }

    private final List<WorkloadSpec> workloads;
    private final List<String> modes;
    private final int warmupTicks;
    private final int c2WarmupTicks;
    private final int measureTicks;
    private final int advIterations;
    private final Path outPath;

    private Stage stage = Stage.WAIT_BOOT;
    private int bootTicks = 0;
    private int workloadIdx = 0;
    private int modeIdx = 0;
    private int stepCounter = 0;
    private CompletableFuture<Void> pendingReload;
    @Nullable private CommandFunction<CommandSourceStack> cachedTickFn;
    @Nullable private CommandSourceStack cachedGameLoopSender;
    private ModeResult currentModeResult;
    private final Map<String, Map<String, ModeResult>> results = new LinkedHashMap<>();
    private final List<String> parityFailures = new ArrayList<>();
    private final List<String> errors = new ArrayList<>();
    private String advRawReport = "";
    private boolean advParityOk = true;
    private final Map<String, Map<String, Double>> advTriggers = new LinkedHashMap<>();

    private BenchmarkServerHarness() {
        this.warmupTicks = Math.max(5, Integer.getInteger("mcfjit.bench.warmup", 40));
        this.c2WarmupTicks = Math.max(4, Integer.getInteger("mcfjit.bench.c2Warmup", 12));
        this.measureTicks = Math.max(10, Integer.getInteger("mcfjit.bench.measure", 60));
        this.advIterations = Math.max(0, Integer.getInteger("mcfjit.bench.advIters", 1000));
        this.outPath = Path.of(System.getProperty("mcfjit.bench.out", "eval-result.json"));

        String wlFilter = System.getProperty("mcfjit.bench.workloads", "").trim();
        if (wlFilter.isEmpty()) {
            this.workloads = ALL_WORKLOADS;
        } else {
            Set<String> wanted = new LinkedHashSet<>();
            for (String p : wlFilter.split(",")) {
                String t = p.trim();
                if (!t.isEmpty()) wanted.add(t);
            }
            List<WorkloadSpec> filtered = new ArrayList<>();
            for (WorkloadSpec w : ALL_WORKLOADS) {
                if (wanted.contains(w.id())) filtered.add(w);
            }
            this.workloads = filtered.isEmpty() ? ALL_WORKLOADS : filtered;
        }

        String modesProp = System.getProperty("mcfjit.bench.modes", "vanilla,turbo,jit").trim();
        List<String> parsedModes = new ArrayList<>();
        for (String m : modesProp.split(",")) {
            String t = m.trim().toLowerCase(Locale.ROOT);
            if (t.equals("vanilla") || t.equals("turbo") || t.equals("jit")) {
                parsedModes.add(t);
            }
        }
        this.modes = parsedModes.isEmpty() ? List.of("vanilla", "turbo", "jit") : parsedModes;
    }

    static void installIfRequested() {
        if (!Boolean.getBoolean(RUN_PROP)) {
            return;
        }
        BenchmarkServerHarness harness = new BenchmarkServerHarness();
        ServerTickEvents.END_SERVER_TICK.register(harness::onEndTick);
        LOG.info("[BENCH] Installed Phase 3 evaluation harness (workloads={}, modes={}, warmup={}, measure={}, out={})",
                harness.workloads.size(), harness.modes, harness.warmupTicks, harness.measureTicks, harness.outPath);
    }

    private void onEndTick(MinecraftServer server) {
        if (stage == Stage.DONE) return;
        try {
            switch (stage) {
                case WAIT_BOOT -> {
                    bootTicks++;
                    if (bootTicks == 1) {
                        CommandSourceStack src = server.createCommandSourceStack().withSuppressedOutput();
                        server.getCommands().performPrefixedCommand(src, "forceload add -16 -16 16 16");
                        disableDriftGamerules(server, src);
                    } else if (bootTicks >= 6) {
                        enableAllocTracking();
                        stage = Stage.START_WORKLOAD_MODE;
                    }
                }
                case START_WORKLOAD_MODE -> {
                    if (workloadIdx >= workloads.size()) {
                        stage = Stage.RUN_ADVANCEMENT_BENCH;
                        return;
                    }
                    WorkloadSpec wl = workloads.get(workloadIdx);
                    String mode = modes.get(modeIdx);
                    LOG.info("[BENCH] Starting workload='{}' mode='{}' ({}/{}, mode {}/{})",
                            wl.id(), mode, workloadIdx + 1, workloads.size(), modeIdx + 1, modes.size());

                    currentModeResult = new ModeResult(mode, warmupTicks, measureTicks);
                    results.computeIfAbsent(wl.id(), k -> new LinkedHashMap<>()).put(mode, currentModeResult);

                    configureMode(server, mode);
                    if (wl.reloadBeforeJit() && mode.equals("jit")) {
                        LOG.info("[BENCH] Triggering clean /reload before '{}'[jit] to measure lazy tiering", wl.id());
                        pendingReload = server.reloadResources(server.getPackRepository().getSelectedIds());
                        stepCounter = 0;
                        stage = Stage.WAIT_RELOAD;
                    } else {
                        setupWorkload(server, wl);
                        resolveTickFunction(server, wl);
                        stepCounter = 0;
                        stage = Stage.WARMUP_TICK;
                    }
                }
                case WAIT_RELOAD -> {
                    stepCounter++;
                    if ((pendingReload != null && pendingReload.isDone()) || stepCounter >= 120) {
                        WorkloadSpec wl = workloads.get(workloadIdx);
                        configureMode(server, modes.get(modeIdx));
                        setupWorkload(server, wl);
                        resolveTickFunction(server, wl);
                        stepCounter = 0;
                        stage = Stage.WARMUP_TICK;
                    }
                }
                case WARMUP_TICK -> {
                    long t0 = System.nanoTime();
                    executeTickFunction(server);
                    long elapsed = System.nanoTime() - t0;
                    if (currentModeResult.warmupCount < currentModeResult.warmupTickNs.length) {
                        currentModeResult.warmupTickNs[currentModeResult.warmupCount++] = elapsed;
                    }
                    stepCounter++;
                    if (stepCounter >= warmupTicks) {
                        stepCounter = 0;
                        stage = modes.get(modeIdx).equals("jit") ? Stage.WAIT_ASYNC_COMPILE : Stage.GC_SETTLE;
                    }
                }
                case WAIT_ASYNC_COMPILE -> {
                    ServerJitManager mgr = ServerJitManager.getOrCreate(server);
                    stepCounter++;
                    if ((mgr.pendingAsyncCompiles() == 0 && mgr.tier4TelemetrySnapshot().pendingAsyncTier4() == 0)
                            || stepCounter >= 80) {
                        stepCounter = 0;
                        stage = Stage.POST_COMPILE_C2_WARMUP;
                    }
                }
                case POST_COMPILE_C2_WARMUP -> {
                    executeTickFunction(server);
                    stepCounter++;
                    if (stepCounter >= c2WarmupTicks) {
                        stepCounter = 0;
                        stage = Stage.GC_SETTLE;
                    }
                }
                case GC_SETTLE -> {
                    if (stepCounter == 0) {
                        System.gc();
                    }
                    stepCounter++;
                    if (stepCounter >= 4) {
                        stage = Stage.RESET_FOR_MEASURE;
                    }
                }
                case RESET_FOR_MEASURE -> {
                    // Reset world state identically before timed ticks while keeping JIT compiled code warm!
                    WorkloadSpec wl = workloads.get(workloadIdx);
                    setupWorkload(server, wl);
                    resolveTickFunction(server, wl);
                    stepCounter = 0;
                    stage = Stage.MEASURE_SETTLE_TICK;
                }
                case MEASURE_SETTLE_TICK -> {
                    // 1 idle settle tick after entity spawning so chunk/index tracking settles identically across modes
                    long[] gc = readGcStats();
                    currentModeResult.gcCountStart = gc[0];
                    currentModeResult.gcTimeMsStart = gc[1];
                    ServerJitManager mgr = ServerJitManager.getOrCreate(server);
                    currentModeResult.jitEntriesStart = mgr.jitEntryInvocations();
                    currentModeResult.tier4HitsStart = mgr.tier4TelemetrySnapshot().totalTier4Hits();
                    stepCounter = 0;
                    stage = Stage.MEASURE_TICK;
                }
                case MEASURE_TICK -> {
                    WorkloadSpec wl = workloads.get(workloadIdx);
                    long allocBefore = currentThreadAllocatedBytes();
                    long t0 = System.nanoTime();
                    executeTickFunction(server);
                    long elapsed = System.nanoTime() - t0;
                    long allocAfter = currentThreadAllocatedBytes();
                    long allocDelta = (allocBefore >= 0 && allocAfter >= allocBefore) ? (allocAfter - allocBefore) : -1L;

                    int idx = currentModeResult.measureCount++;
                    currentModeResult.tickNs[idx] = elapsed;
                    currentModeResult.allocBytes[idx] = allocDelta;

                    if (currentModeResult.measureCount >= measureTicks) {
                        finishModeMeasurement(server, wl);
                        advanceWorkloadMode();
                    }
                }
                case RUN_ADVANCEMENT_BENCH -> {
                    runAdvancementBench(server);
                    verifyParityAndWriteReport(server);
                }
                case DONE -> {}
            }
        } catch (Throwable t) {
            errors.add("Unhandled bench exception in stage " + stage + ": " + t);
            LOG.error("[BENCH] Unhandled exception in stage {}", stage, t);
            verifyParityAndWriteReport(server);
        }
    }

    private void configureMode(MinecraftServer server, String mode) {
        ServerJitManager mgr = ServerJitManager.getOrCreate(server);
        TurboConfigState turboCfg = TurboServerAccess.of(server).config();
        switch (mode) {
            case "vanilla" -> {
                mgr.setEnabled(false);
                turboCfg.setAllEnabled(false);
                TurboConfig.syncFieldsFromActive();
            }
            case "turbo" -> {
                mgr.setEnabled(false);
                turboCfg.setAllEnabled(true);
                TurboConfig.syncFieldsFromActive();
            }
            case "jit" -> {
                turboCfg.setAllEnabled(true);
                TurboConfig.syncFieldsFromActive();
                mgr.setEnabled(true);
            }
            default -> throw new IllegalArgumentException("Unknown mode: " + mode);
        }
    }

    private void resolveTickFunction(MinecraftServer server, WorkloadSpec wl) {
        this.cachedGameLoopSender = server.getFunctions().getGameLoopSender();
        this.cachedTickFn = server.getFunctions()
                .get(net.minecraft.resources.Identifier.parse(wl.tickFn()))
                .orElseThrow(() -> new IllegalStateException("Missing eval function: " + wl.tickFn()));
    }

    private void executeTickFunction(MinecraftServer server) {
        server.getFunctions().execute(Objects.requireNonNull(cachedTickFn), Objects.requireNonNull(cachedGameLoopSender));
    }

    private static void setupWorkload(MinecraftServer server, WorkloadSpec wl) {
        discardEvalEntities(server);
        CommandSourceStack src = server.createCommandSourceStack().withSuppressedOutput();
        server.getCommands().performPrefixedCommand(src, "function eval:cleanup");
        discardEvalEntities(server);
        server.getCommands().performPrefixedCommand(src, "function " + wl.setupFn());
    }

    private static void discardEvalEntities(MinecraftServer server) {
        List<Entity> toDiscard = new ArrayList<>();
        for (Entity e : server.overworld().getAllEntities()) {
            if (e.getTags().contains("eval_ent")) {
                toDiscard.add(e);
            }
        }
        for (Entity e : toDiscard) {
            e.discard();
        }
    }

    private void finishModeMeasurement(MinecraftServer server, WorkloadSpec wl) {
        long[] gc = readGcStats();
        currentModeResult.gcCountDelta = Math.max(0L, gc[0] - currentModeResult.gcCountStart);
        currentModeResult.gcTimeMsDelta = Math.max(0L, gc[1] - currentModeResult.gcTimeMsStart);

        Integer ck = readScore(server, "eval_ck", wl.checksumHolder());
        if (ck != null) {
            currentModeResult.checksumPresent = true;
            currentModeResult.checksum = ck;
        } else {
            currentModeResult.checksumPresent = false;
            errors.add("Missing checksum eval_ck:" + wl.checksumHolder()
                    + " for workload=" + wl.id() + " mode=" + currentModeResult.mode);
        }

        ServerJitManager mgr = ServerJitManager.getOrCreate(server);
        currentModeResult.compiledCount = mgr.compiledCount();
        currentModeResult.jitEntriesDelta = mgr.jitEntryInvocations() - currentModeResult.jitEntriesStart;
        var t4 = mgr.tier4TelemetrySnapshot();
        currentModeResult.tier4HitsDelta = t4.totalTier4Hits() - currentModeResult.tier4HitsStart;
        currentModeResult.tier4Shapes = t4.totalCompiledShapes();
        currentModeResult.verifyFailures = mgr.verifyFailureCount();
        currentModeResult.compileFailures = mgr.compileFailures();

        double meanMs = meanMs(currentModeResult.tickNs, currentModeResult.measureCount);
        double allocKb = meanAllocKb(currentModeResult.allocBytes, currentModeResult.measureCount);
        LOG.info("[BENCH] Finished '{}'[{}] -> mean={} ms/t | alloc={} KB/t | ck={} | compiled={} | jitEntries={} | t4Hits={}",
                wl.id(), currentModeResult.mode,
                String.format(Locale.ROOT, "%.3f", meanMs),
                String.format(Locale.ROOT, "%.1f", allocKb),
                currentModeResult.checksumPresent ? currentModeResult.checksum : "MISSING",
                currentModeResult.compiledCount,
                currentModeResult.jitEntriesDelta,
                currentModeResult.tier4HitsDelta);
    }

    private void advanceWorkloadMode() {
        modeIdx++;
        if (modeIdx >= modes.size()) {
            modeIdx = 0;
            workloadIdx++;
        }
        stage = (workloadIdx >= workloads.size()) ? Stage.RUN_ADVANCEMENT_BENCH : Stage.START_WORKLOAD_MODE;
    }

    private void runAdvancementBench(MinecraftServer server) {
        if (advIterations <= 0) return;
        try {
            discardEvalEntities(server);
            CommandSourceStack src = server.createCommandSourceStack().withSuppressedOutput();
            server.getCommands().performPrefixedCommand(src, "function eval:cleanup");
            advRawReport = AdvancementBenchmarkRunner.run(server, advIterations);
            LOG.info("[BENCH] Advancement benchmark:\n{}", advRawReport);
            advParityOk = advRawReport.contains("PARITY: PASS");
            if (!advParityOk) {
                parityFailures.add("AdvancementBenchmarkRunner parity FAILED!");
            }
            for (String line : advRawReport.split("\n")) {
                Matcher m = ADV_BENCH_LINE.matcher(line.trim());
                if (m.find()) {
                    Map<String, Double> metrics = new LinkedHashMap<>();
                    metrics.put("vanillaMsPer1k", Double.parseDouble(m.group(2)));
                    metrics.put("indexedMsPer1k", Double.parseDouble(m.group(3)));
                    metrics.put("speedup", Double.parseDouble(m.group(4)));
                    metrics.put("skipPct", Double.parseDouble(m.group(5)));
                    advTriggers.put(m.group(1), metrics);
                }
            }
        } catch (Throwable t) {
            errors.add("AdvancementBenchmarkRunner failed: " + t);
            LOG.error("[BENCH] AdvancementBenchmarkRunner failed", t);
        }
    }

    private void verifyParityAndWriteReport(MinecraftServer server) {
        stage = Stage.DONE;
        for (WorkloadSpec wl : workloads) {
            Map<String, ModeResult> byMode = results.get(wl.id());
            if (byMode == null || byMode.isEmpty()) continue;
            ModeResult base = byMode.get("vanilla");
            if (base == null) base = byMode.values().iterator().next();
            for (ModeResult mr : byMode.values()) {
                if (!mr.checksumPresent || !base.checksumPresent || mr.checksum != base.checksum) {
                    parityFailures.add(String.format(Locale.ROOT,
                            "Checksum mismatch on '%s': %s=%s vs %s=%s",
                            wl.id(),
                            base.mode, base.checksumPresent ? base.checksum : "MISSING",
                            mr.mode, mr.checksumPresent ? mr.checksum : "MISSING"));
                }
                if (mr.verifyFailures != 0) {
                    parityFailures.add("verifyFailures=" + mr.verifyFailures + " in " + wl.id() + "[" + mr.mode + "]");
                }
                if (mr.compileFailures != 0) {
                    errors.add("compileFailures=" + mr.compileFailures + " in " + wl.id() + "[" + mr.mode + "]");
                }
            }
        }

        boolean pass = parityFailures.isEmpty() && errors.isEmpty();
        String json = buildJson(server, pass);
        try {
            Path abs = outPath.toAbsolutePath();
            if (abs.getParent() != null) Files.createDirectories(abs.getParent());
            Files.writeString(abs, json, StandardCharsets.UTF_8);
            LOG.info("[BENCH] Wrote Phase 3 evaluation JSON to {} (status={})", abs, pass ? "PASS" : "FAIL");
        } catch (Exception e) {
            LOG.error("[BENCH] Failed to write evaluation JSON", e);
        } finally {
            server.halt(false);
        }
    }

    private String buildJson(MinecraftServer server, boolean pass) {
        StringBuilder sb = new StringBuilder(32768);
        sb.append("{\n");
        sb.append("  \"schemaVersion\": 1,\n");
        sb.append("  \"mcVersion\": ").append(q(server.getServerVersion())).append(",\n");
        sb.append("  \"javaVersion\": ").append(q(System.getProperty("java.version", "unknown"))).append(",\n");
        sb.append("  \"jvmName\": ").append(q(System.getProperty("java.vm.name", "unknown"))).append(",\n");
        sb.append("  \"os\": ").append(q(System.getProperty("os.name", "") + " " + System.getProperty("os.arch", ""))).append(",\n");
        sb.append("  \"cpuCores\": ").append(Runtime.getRuntime().availableProcessors()).append(",\n");
        sb.append("  \"maxHeapMb\": ").append(Runtime.getRuntime().maxMemory() / (1024L * 1024L)).append(",\n");
        sb.append("  \"warmupTicks\": ").append(warmupTicks).append(",\n");
        sb.append("  \"c2WarmupTicks\": ").append(c2WarmupTicks).append(",\n");
        sb.append("  \"measureTicks\": ").append(measureTicks).append(",\n");
        sb.append("  \"verifyEnabled\": ").append(ServerJitManager.isVerifyEnabled()).append(",\n");
        sb.append("  \"status\": ").append(q(pass ? "PASS" : "FAIL")).append(",\n");
        sb.append("  \"parityFailures\": ").append(jsonStringList(parityFailures)).append(",\n");
        sb.append("  \"errors\": ").append(jsonStringList(errors)).append(",\n");

        sb.append("  \"workloads\": [\n");
        for (int wi = 0; wi < workloads.size(); wi++) {
            WorkloadSpec wl = workloads.get(wi);
            Map<String, ModeResult> byMode = results.getOrDefault(wl.id(), Map.of());
            boolean wlParityOk = true;
            ModeResult base = byMode.getOrDefault("vanilla", byMode.isEmpty() ? null : byMode.values().iterator().next());
            if (base != null) {
                for (ModeResult mr : byMode.values()) {
                    if (!mr.checksumPresent || !base.checksumPresent || mr.checksum != base.checksum) {
                        wlParityOk = false;
                    }
                }
            } else {
                wlParityOk = false;
            }
            sb.append("    {\n");
            sb.append("      \"id\": ").append(q(wl.id())).append(",\n");
            sb.append("      \"category\": ").append(q(wl.category())).append(",\n");
            sb.append("      \"description\": ").append(q(wl.description())).append(",\n");
            sb.append("      \"checksumKey\": ").append(q(wl.checksumHolder())).append(",\n");
            sb.append("      \"parityOk\": ").append(wlParityOk).append(",\n");
            sb.append("      \"modes\": {\n");
            int mi = 0;
            for (var entry : byMode.entrySet()) {
                ModeResult mr = entry.getValue();
                sb.append("        ").append(q(entry.getKey())).append(": {\n");
                sb.append("          \"checksum\": ").append(mr.checksum).append(",\n");
                sb.append("          \"checksumPresent\": ").append(mr.checksumPresent).append(",\n");
                sb.append("          \"gcCountDelta\": ").append(mr.gcCountDelta).append(",\n");
                sb.append("          \"gcTimeMsDelta\": ").append(mr.gcTimeMsDelta).append(",\n");
                sb.append("          \"compiledCount\": ").append(mr.compiledCount).append(",\n");
                sb.append("          \"jitEntriesDelta\": ").append(mr.jitEntriesDelta).append(",\n");
                sb.append("          \"tier4HitsDelta\": ").append(mr.tier4HitsDelta).append(",\n");
                sb.append("          \"tier4Shapes\": ").append(mr.tier4Shapes).append(",\n");
                sb.append("          \"verifyFailures\": ").append(mr.verifyFailures).append(",\n");
                sb.append("          \"compileFailures\": ").append(mr.compileFailures).append(",\n");
                sb.append("          \"warmupTickNs\": ").append(jsonLongArray(mr.warmupTickNs, mr.warmupCount)).append(",\n");
                sb.append("          \"tickNs\": ").append(jsonLongArray(mr.tickNs, mr.measureCount)).append(",\n");
                sb.append("          \"allocBytes\": ").append(jsonLongArray(mr.allocBytes, mr.measureCount)).append("\n");
                sb.append("        }").append(++mi < byMode.size() ? "," : "").append("\n");
            }
            sb.append("      }\n");
            sb.append("    }").append(wi + 1 < workloads.size() ? "," : "").append("\n");
        }
        sb.append("  ],\n");

        sb.append("  \"advancementBench\": {\n");
        sb.append("    \"iterations\": ").append(advIterations).append(",\n");
        sb.append("    \"parityOk\": ").append(advParityOk).append(",\n");
        sb.append("    \"triggers\": {\n");
        int ti = 0;
        for (var e : advTriggers.entrySet()) {
            sb.append("      ").append(q(e.getKey())).append(": {");
            int ki = 0;
            for (var kv : e.getValue().entrySet()) {
                if (ki++ > 0) sb.append(", ");
                sb.append(q(kv.getKey())).append(": ").append(String.format(Locale.ROOT, "%.4f", kv.getValue()));
            }
            sb.append("}").append(++ti < advTriggers.size() ? "," : "").append("\n");
        }
        sb.append("    }\n");
        sb.append("  }\n");
        sb.append("}\n");
        return sb.toString();
    }

    @Nullable
    private static Integer readScore(MinecraftServer server, String objectiveName, String holder) {
        ServerScoreboard sb = server.getScoreboard();
        Objective obj = sb.getObjective(objectiveName);
        if (obj == null) return null;
        for (PlayerScoreEntry entry : sb.listPlayerScores(obj)) {
            if (holder.equals(entry.owner())) {
                return entry.value();
            }
        }
        return null;
    }

    private static void disableDriftGamerules(MinecraftServer server, CommandSourceStack src) {
        String[] rules = {
                //? if >=1.21.11 {
                "gamerule advance_time false",
                "gamerule advance_weather false",
                "gamerule spawn_mobs false",
                "gamerule random_tick_speed 0",
                "gamerule fire_spread_radius_around_player 0",
                //? } else {
                //"gamerule doDaylightCycle false",
                //"gamerule doWeatherCycle false",
                //"gamerule doMobSpawning false",
                //"gamerule randomTickSpeed 0",
                //"gamerule doFireTick false",
                //? }
                "time set 6000",
                "weather clear 999999"
        };
        for (String cmd : rules) {
            try {
                server.getCommands().performPrefixedCommand(src, cmd);
            } catch (Throwable ignored) {
            }
        }
    }

    private static void enableAllocTracking() {
        ThreadMXBean bean = ManagementFactory.getThreadMXBean();
        if (bean instanceof com.sun.management.ThreadMXBean sun && sun.isThreadAllocatedMemorySupported()) {
            if (!sun.isThreadAllocatedMemoryEnabled()) {
                sun.setThreadAllocatedMemoryEnabled(true);
            }
        }
    }

    private static long currentThreadAllocatedBytes() {
        ThreadMXBean bean = ManagementFactory.getThreadMXBean();
        if (bean instanceof com.sun.management.ThreadMXBean sun && sun.isThreadAllocatedMemorySupported()) {
            return sun.getThreadAllocatedBytes(Thread.currentThread().threadId());
        }
        return -1L;
    }

    private static long[] readGcStats() {
        long count = 0;
        long timeMs = 0;
        for (GarbageCollectorMXBean gc : ManagementFactory.getGarbageCollectorMXBeans()) {
            long c = gc.getCollectionCount();
            long t = gc.getCollectionTime();
            if (c > 0) count += c;
            if (t > 0) timeMs += t;
        }
        return new long[]{count, timeMs};
    }

    private static double meanMs(long[] arr, int n) {
        if (n <= 0) return 0.0;
        double sum = 0.0;
        for (int i = 0; i < n; i++) sum += arr[i];
        return (sum / n) / 1_000_000.0;
    }

    private static double meanAllocKb(long[] arr, int n) {
        if (n <= 0) return -1.0;
        double sum = 0.0;
        int valid = 0;
        for (int i = 0; i < n; i++) {
            if (arr[i] >= 0) {
                sum += arr[i];
                valid++;
            }
        }
        return valid == 0 ? -1.0 : (sum / valid) / 1024.0;
    }

    private static String jsonLongArray(long[] arr, int n) {
        StringBuilder sb = new StringBuilder(n * 10 + 4);
        sb.append('[');
        for (int i = 0; i < n; i++) {
            if (i > 0) sb.append(',');
            sb.append(arr[i]);
        }
        sb.append(']');
        return sb.toString();
    }

    private static String jsonStringList(List<String> list) {
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < list.size(); i++) {
            if (i > 0) sb.append(", ");
            sb.append(q(list.get(i)));
        }
        sb.append(']');
        return sb.toString();
    }

    private static String q(String s) {
        if (s == null) return "null";
        StringBuilder sb = new StringBuilder(s.length() + 2);
        sb.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (c < 0x20) sb.append(String.format(Locale.ROOT, "\\u%04x", (int) c));
                    else sb.append(c);
                }
            }
        }
        sb.append('"');
        return sb.toString();
    }
}
