package com.mcfjit.fabric12111;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.mcfjit.turbo.mixin.AccessorPlayerList;
import com.mcfjit.turbo.TurboAuditRunner;
import com.mcfjit.turbo.TurboConfig;
import com.mcfjit.turbo.TurboServerAccess;
import com.mcfjit.turbo.common.TurboConfigState;
import com.mojang.authlib.GameProfile;
//? if >=1.21.6 {
import io.netty.channel.ChannelFutureListener;
//? } else {
//import net.minecraft.network.PacketSendListener;
//? }
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.event.player.AttackEntityCallback;
import net.fabricmc.fabric.api.event.player.UseBlockCallback;
import net.fabricmc.fabric.api.event.player.UseItemCallback;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.Connection;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.PacketFlow;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ClientInformation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.CommonListenerCookie;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.server.players.PlayerList;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
//? if <1.21.2 {
//import net.minecraft.world.InteractionResultHolder;
//? }
import net.minecraft.world.entity.Entity;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.*;
import java.lang.reflect.Field;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * General-purpose Arbitrary Datapack Parity Verifier &amp; Unified Tick-Buffered Player Input
 * Recorder / Live Lockstep Shadow / Offline Replayer (MC 1.21.1–1.21.11).
 * <p>
 * Completely dormant in production (ZERO listeners registered unless one of
 * {@code -Dmcfjit.verify.run=true}, {@code -Dmcfjit.replay.record=...}, or
 * {@code -Dmcfjit.replay.play=...} is passed).
 * <p>
 * Unified Tick-Buffered JSONL protocol (works identically over a file OR a live TCP socket):
 * <ul>
 *   <li>Record: {@code -Dmcfjit.replay.record=/path/trace.jsonl} or {@code tcp://127.0.0.1:25599}</li>
 *   <li>Play / Live Shadow: {@code -Dmcfjit.replay.play=/path/trace.jsonl} or {@code tcp-listen://25599}</li>
 * </ul>
 */
final class DatapackVerifyAndReplayHarness {

    static final String VERIFY_RUN_PROP = "mcfjit.verify.run";
    static final String REPLAY_RECORD_PROP = "mcfjit.replay.record";
    static final String REPLAY_PLAY_PROP = "mcfjit.replay.play";

    private static final Logger LOG = LoggerFactory.getLogger("mcf-jit-verify");

    private final boolean verifyRun;
    private final String verifyMode; // vanilla | turbo | jit
    private final int verifyTicks;
    private final int warmupPasses;
    private final String setupCmds;
    private final String tickCmds;
    private final String endCmds;
    private final boolean runAudits;
    private final boolean keepGamerules;
    private final Path verifyOutPath;

    // Tick-buffered recorder state
    @Nullable private final String recordTarget;
    private final int digestEvery;
    private volatile PrintWriter recordWriter;
    private volatile Socket recordSocket;
    private final Map<String, PlayerSnapshot> lastRecordedPlayers = new HashMap<>();
    private final List<String> pendingRecordEvents = new CopyOnWriteArrayList<>();

    // Tick-buffered replayer / live lockstep shadow state
    @Nullable private final String playSource;
    private final boolean liveSocketPlay;
    private final ConcurrentHashMap<Integer, List<JsonObject>> bufferedEvents = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Integer, String> expectedDigests = new ConcurrentHashMap<>();
    private final AtomicInteger maxCompletedTick = new AtomicInteger(-1);
    private final AtomicBoolean streamClosed = new AtomicBoolean(false);
    private final Object barrierMonitor = new Object();
    private final Map<String, ServerPlayer> replayPlayers = new LinkedHashMap<>();
    private final List<String> lockstepDivergences = new ArrayList<>();
    private volatile ServerSocket playServerSocket;

    private int bootTicks = 0;
    private int simTick = -1; // -1 = booting/forceloading, >= 0 = active simulation tick
    private boolean finished = false;
    private boolean configured = false;

    private DatapackVerifyAndReplayHarness(
            boolean verifyRun,
            @Nullable String recordTarget,
            @Nullable String playSource
    ) {
        this.verifyRun = verifyRun;
        this.verifyMode = System.getProperty("mcfjit.verify.mode", "jit").trim().toLowerCase(Locale.ROOT);
        this.verifyTicks = Math.max(1, Integer.getInteger("mcfjit.verify.ticks", 60));
        this.warmupPasses = Math.max(0, Integer.getInteger("mcfjit.verify.warmupPasses", 0));
        this.setupCmds = loadCmdSpec("mcfjit.verify.setupCmds", "mcfjit.verify.setupCmdsFile");
        this.tickCmds = loadCmdSpec("mcfjit.verify.tickCmds", "mcfjit.verify.tickCmdsFile");
        this.endCmds = loadCmdSpec("mcfjit.verify.endCmds", "mcfjit.verify.endCmdsFile");
        this.runAudits = Boolean.parseBoolean(System.getProperty("mcfjit.verify.audit", "true"));
        this.keepGamerules = Boolean.getBoolean("mcfjit.verify.keepGamerules");
        this.verifyOutPath = Path.of(System.getProperty("mcfjit.verify.out", "verify-snapshot.json"));
        this.recordTarget = (recordTarget != null && !recordTarget.isBlank()) ? recordTarget.trim() : null;
        this.digestEvery = Math.max(0, Integer.getInteger("mcfjit.replay.digestEvery", 10));
        this.playSource = (playSource != null && !playSource.isBlank()) ? playSource.trim() : null;
        this.liveSocketPlay = this.playSource != null && this.playSource.startsWith("tcp-listen://");
    }

    static void installIfRequested() {
        boolean vRun = Boolean.getBoolean(VERIFY_RUN_PROP);
        String rec = System.getProperty(REPLAY_RECORD_PROP);
        String play = System.getProperty(REPLAY_PLAY_PROP);
        if (!vRun && (rec == null || rec.isBlank()) && (play == null || play.isBlank())) {
            return;
        }
        DatapackVerifyAndReplayHarness h = new DatapackVerifyAndReplayHarness(vRun, rec, play);
        h.register();
        LOG.info("[VERIFY-REPLAY] Installed (verifyRun={}, mode={}, ticks={}, record={}, play={})",
                vRun, h.verifyMode, h.verifyTicks, h.recordTarget, h.playSource);
    }

    private void register() {
        ServerLifecycleEvents.SERVER_STARTED.register(this::onServerStarted);
        ServerLifecycleEvents.SERVER_STOPPING.register(s -> closeStreams());
        ServerTickEvents.START_SERVER_TICK.register(this::onStartTick);
        ServerTickEvents.END_SERVER_TICK.register(this::onEndTick);

        if (recordTarget != null) {
            UseItemCallback.EVENT.register((player, world, hand) -> {
                if (!world.isClientSide() && simTick >= 0) {
                    pendingRecordEvents.add(buildJsonEvent(simTick, "use_item", player.getScoreboardName(),
                            "hand", hand.name()));
                }
                //? if >=1.21.2 {
                return InteractionResult.PASS;
                //? } else {
                //return InteractionResultHolder.pass(player.getItemInHand(hand));
                //? }
            });
            UseBlockCallback.EVENT.register((player, world, hand, hit) -> {
                if (!world.isClientSide() && simTick >= 0) {
                    BlockPos bp = hit.getBlockPos();
                    pendingRecordEvents.add(buildJsonEvent(simTick, "use_block", player.getScoreboardName(),
                            "hand", hand.name(),
                            "bx", bp.getX(), "by", bp.getY(), "bz", bp.getZ(),
                            "face", hit.getDirection().name()));
                }
                return InteractionResult.PASS;
            });
            AttackEntityCallback.EVENT.register((player, world, hand, entity, hit) -> {
                if (!world.isClientSide() && simTick >= 0) {
                    String typeId = BuiltInRegistries.ENTITY_TYPE.getKey(entity.getType()).toString();
                    pendingRecordEvents.add(buildJsonEvent(simTick, "attack_nearest", player.getScoreboardName(),
                            "entityType", typeId, "radius", 6.0));
                }
                return InteractionResult.PASS;
            });
        }
    }

    private void onServerStarted(MinecraftServer server) {
        applyMode(server);
        if (recordTarget != null) {
            initRecorder(recordTarget);
        }
        if (playSource != null) {
            initReplayer(playSource);
        }
    }

    private void applyMode(MinecraftServer server) {
        if (!verifyRun) return;
        ServerJitManager mgr = ServerJitManager.getOrCreate(server);
        TurboConfigState turboCfg = TurboServerAccess.of(server).config();
        switch (verifyMode) {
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
            default -> {
                turboCfg.setAllEnabled(true);
                TurboConfig.syncFieldsFromActive();
                mgr.setEnabled(true);
            }
        }
    }

    private void onStartTick(MinecraftServer server) {
        if (finished) return;
        if (!configured) {
            bootTicks++;
            if (bootTicks == 1 && verifyRun) {
                CommandSourceStack src = server.createCommandSourceStack().withSuppressedOutput();
                server.getCommands().performPrefixedCommand(src, "forceload add -16 -16 16 16");
                if (!keepGamerules) {
                    disableDriftGamerules(server, src);
                }
            }
            if (verifyRun && (bootTicks < 4 || (!allForceloadedChunksReady(server.overworld()) && bootTicks < 100))) {
                return;
            }
            configured = true;
            simTick = 0;
            CommandSourceStack src = server.createCommandSourceStack().withSuppressedOutput();
            runSemicolonCommands(server, src, setupCmds);
            if (warmupPasses > 0 && !tickCmds.isBlank()) {
                for (int i = 0; i < warmupPasses; i++) {
                    runSemicolonCommands(server, src, tickCmds);
                }
            }
        }

        // Tick-buffered lockstep input injection for current simTick
        if (playSource != null && simTick >= 0) {
            if (liveSocketPlay) {
                waitForLiveTickBarrier(simTick, Long.getLong("mcfjit.replay.barrierTimeoutMs", 15_000L));
            }
            List<JsonObject> evs = bufferedEvents.remove(simTick);
            if (evs != null) {
                for (JsonObject ev : evs) {
                    applyReplayEvent(server, ev);
                }
            }
        }
    }

    private void onEndTick(MinecraftServer server) {
        if (finished || !configured || simTick < 0) return;
        try {
            CommandSourceStack src = server.createCommandSourceStack().withSuppressedOutput();
            if (!tickCmds.isBlank()) {
                runSemicolonCommands(server, src, tickCmds);
            }

            // Record tick-stamped player deltas & end_tick barrier
            if (recordWriter != null) {
                recordTickEventsAndBarrier(server, simTick);
            }

            // Live lockstep rolling digest check if Master emitted one for this tick
            String expected = expectedDigests.remove(simTick);
            if (expected != null) {
                String actual = WorldSnapshotDumper.digest(WorldSnapshotDumper.capture(server));
                if (!expected.equals(actual)) {
                    String msg = "tick=" + simTick + " expectedDigest=" + expected + " actualDigest=" + actual;
                    lockstepDivergences.add(msg);
                    LOG.error("[REPLAY LOCKSTEP DIVERGENCE] {}", msg);
                }
            }

            simTick++;
            if (verifyRun && simTick >= verifyTicks) {
                finishAndDump(server, src);
            }
        } catch (Throwable t) {
            LOG.error("[VERIFY-REPLAY] Uncaught error on simTick={}", simTick, t);
            finished = true;
            closeStreams();
            if (verifyRun) server.halt(false);
        }
    }

    private void finishAndDump(MinecraftServer server, CommandSourceStack src) {
        finished = true;
        try {
            if (!endCmds.isBlank()) {
                runSemicolonCommands(server, src, endCmds);
            }
            // Wait briefly for any async Tier-1/Tier-4 compiles to settle before auditing telemetry
            ServerJitManager mgr = ServerJitManager.getOrCreate(server);
            long deadline = System.nanoTime() + 3_000_000_000L;
            while ((mgr.pendingAsyncCompiles() > 0 || mgr.tier4TelemetrySnapshot().pendingAsyncTier4() > 0)
                    && System.nanoTime() < deadline) {
                try {
                    Thread.sleep(10);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }

            Map<String, String> snapshot = WorldSnapshotDumper.capture(server);
            Map<String, Object> meta = new LinkedHashMap<>();
            meta.put("mode", verifyMode);
            meta.put("ticks", simTick);
            meta.put("verifyEnabled", ServerJitManager.isVerifyEnabled());
            meta.put("compiledCount", mgr.compiledCount());
            meta.put("jitEntries", mgr.jitEntryInvocations());
            meta.put("tier0VanillaEntries", mgr.tier0VanillaInvocations());
            meta.put("compileFailures", mgr.compileFailures());
            meta.put("verifyFailures", mgr.verifyFailureCount());
            meta.put("tier4Hits", mgr.tier4TelemetrySnapshot().totalTier4Hits());
            meta.put("tier4Shapes", mgr.tier4TelemetrySnapshot().fnCompiledShapes()
                    + mgr.tier4TelemetrySnapshot().lineCompiledShapes());
            meta.put("lockstepDivergences", lockstepDivergences);

            List<String> auditViolations = new ArrayList<>();
            if (runAudits && !"vanilla".equals(verifyMode)) {
                TurboAuditRunner.AuditReport ta = TurboAuditRunner.run(server, src, false);
                meta.put("turboAuditPass", ta.isClean());
                meta.put("turboAuditSummary", ta.format());
                if (!ta.isClean()) auditViolations.addAll(ta.violations());

                if ("jit".equals(verifyMode)) {
                    McfJitAuditRunner.AuditReport ja = McfJitAuditRunner.run(server, src);
                    meta.put("jitAuditPass", ja.isClean());
                    meta.put("jitAuditSummary", ja.format());
                    if (!ja.isClean()) auditViolations.addAll(ja.violations());
                }
            }
            meta.put("auditViolations", auditViolations);

            Path out = verifyOutPath.toAbsolutePath();
            if (out.getParent() != null) Files.createDirectories(out.getParent());
            Files.writeString(out, WorldSnapshotDumper.toJsonDocument(meta, snapshot), StandardCharsets.UTF_8);
            LOG.info("[VERIFY-REPLAY] Wrote snapshot ({} keys, mode={}, compiled={}, jitEntries={}, verifyFailures={}, auditViolations={}) -> {}",
                    snapshot.size(), verifyMode, mgr.compiledCount(), mgr.jitEntryInvocations(),
                    mgr.verifyFailureCount(), auditViolations.size(), out);
        } catch (Exception e) {
            LOG.error("[VERIFY-REPLAY] Failed to write snapshot", e);
        } finally {
            closeStreams();
            server.halt(false);
        }
    }

    private static boolean allForceloadedChunksReady(ServerLevel level) {
        for (int cx = -1; cx <= 1; cx++) {
            for (int cz = -1; cz <= 1; cz++) {
                if (!level.isPositionEntityTicking(new BlockPos(cx * 16 + 8, 64, cz * 16 + 8))) {
                    return false;
                }
            }
        }
        return true;
    }

    private static void disableDriftGamerules(MinecraftServer server, CommandSourceStack src) {
        // Use version-exact Vanilla gamerule names (MC 1.21.11 renamed to snake_case without aliases).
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

    private static String loadCmdSpec(String directProp, String fileProp) {
        String file = System.getProperty(fileProp);
        if (file != null && !file.isBlank()) {
            Path path = Path.of(file.trim());
            try {
                return Files.readString(path, StandardCharsets.UTF_8).replace('\n', ';').trim();
            } catch (IOException e) {
                throw new UncheckedIOException("Failed to read " + fileProp + "=" + path.toAbsolutePath(), e);
            }
        }
        return System.getProperty(directProp, "");
    }

    private static void runSemicolonCommands(MinecraftServer server, CommandSourceStack src, String raw) {
        if (raw == null || raw.isBlank()) return;
        for (String part : raw.split(";")) {
            String cmd = part.trim();
            if (!cmd.isEmpty()) {
                server.getCommands().performPrefixedCommand(src, cmd);
            }
        }
    }

    // =========================================================================
    // Unified Tick-Buffered Player Input Recorder
    // =========================================================================

    private void initRecorder(String target) {
        try {
            if (target.startsWith("tcp://")) {
                String hostPort = target.substring("tcp://".length());
                int colon = hostPort.lastIndexOf(':');
                String host = hostPort.substring(0, colon);
                int port = Integer.parseInt(hostPort.substring(colon + 1));
                recordSocket = new Socket(host, port);
                recordWriter = new PrintWriter(
                        new BufferedWriter(new OutputStreamWriter(recordSocket.getOutputStream(), StandardCharsets.UTF_8)),
                        true);
                LOG.info("[VERIFY-REPLAY] Live TCP recorder connected to {}:{}", host, port);
            } else {
                Path p = Path.of(target).toAbsolutePath();
                if (p.getParent() != null) Files.createDirectories(p.getParent());
                recordWriter = new PrintWriter(
                        Files.newBufferedWriter(p, StandardCharsets.UTF_8), true);
                LOG.info("[VERIFY-REPLAY] Recording tick-buffered trace to {}", p);
            }
        } catch (Exception e) {
            LOG.error("[VERIFY-REPLAY] Failed to open record target {}", target, e);
        }
    }

    private void recordTickEventsAndBarrier(MinecraftServer server, int tick) {
        PrintWriter out = recordWriter;
        if (out == null) return;
        for (ServerPlayer p : server.getPlayerList().getPlayers()) {
            String name = p.getScoreboardName();
            int slot;
            //? if >=1.21.5 {
            slot = p.getInventory().getSelectedSlot();
            //? } else {
            //slot = p.getInventory().selected;
            //? }
            PlayerSnapshot cur = new PlayerSnapshot(
                    p.getX(), p.getY(), p.getZ(), p.getYRot(), p.getXRot(),
                    p.isShiftKeyDown(), p.isSprinting(), slot);
            PlayerSnapshot prev = lastRecordedPlayers.put(name, cur);
            if (prev == null) {
                out.println(buildJsonEvent(tick, "join", name,
                        "x", cur.x, "y", cur.y, "z", cur.z, "yaw", cur.yaw, "pitch", cur.pitch));
            } else {
                if (cur.x != prev.x || cur.y != prev.y || cur.z != prev.z
                        || cur.yaw != prev.yaw || cur.pitch != prev.pitch
                        || cur.sneak != prev.sneak || cur.sprint != prev.sprint) {
                    out.println(buildJsonEvent(tick, "move", name,
                            "x", cur.x, "y", cur.y, "z", cur.z,
                            "yaw", cur.yaw, "pitch", cur.pitch,
                            "sneak", cur.sneak, "sprint", cur.sprint));
                }
                if (cur.slot != prev.slot) {
                    out.println(buildJsonEvent(tick, "slot", name, "slot", cur.slot));
                }
            }
        }
        if (!pendingRecordEvents.isEmpty()) {
            List<String> drained = new ArrayList<>(pendingRecordEvents);
            pendingRecordEvents.clear();
            for (String line : drained) {
                out.println(line);
            }
        }
        if (digestEvery > 0 && tick % digestEvery == 0) {
            String dig = WorldSnapshotDumper.digest(WorldSnapshotDumper.capture(server));
            out.println(buildJsonEvent(tick, "end_tick", null, "digest", dig));
        } else {
            out.println(buildJsonEvent(tick, "end_tick", null));
        }
        out.flush();
    }

    // =========================================================================
    // Unified Tick-Buffered Replayer & Live TCP Lockstep Shadow
    // =========================================================================

    private void initReplayer(String source) {
        if (source.startsWith("tcp-listen://")) {
            int port = Integer.parseInt(source.substring("tcp-listen://".length()).replaceAll(".+:", ""));
            Thread t = new Thread(() -> runSocketReader(port), "mcfjit-replay-shadow");
            t.setDaemon(true);
            t.start();
        } else {
            Path replayPath = Path.of(source);
            try {
                List<String> lines = Files.readAllLines(replayPath, StandardCharsets.UTF_8);
                for (String line : lines) {
                    ingestReplayLine(line);
                }
                maxCompletedTick.set(Integer.MAX_VALUE);
                LOG.info("[VERIFY-REPLAY] Loaded {} replay events from {}", lines.size(), replayPath.toAbsolutePath());
            } catch (IOException e) {
                LOG.error("[VERIFY-REPLAY] Failed to read replay file {}", replayPath.toAbsolutePath(), e);
                throw new UncheckedIOException("Failed to read replay file " + replayPath.toAbsolutePath(), e);
            } catch (Exception e) {
                LOG.error("[VERIFY-REPLAY] Failed to parse replay file {}", replayPath.toAbsolutePath(), e);
                throw new IllegalStateException("Failed to parse replay file " + replayPath.toAbsolutePath(), e);
            }
        }
    }

    private void runSocketReader(int port) {
        try (ServerSocket ss = new ServerSocket(port)) {
            this.playServerSocket = ss;
            LOG.info("[VERIFY-REPLAY] Live TCP lockstep shadow listening on port {}", port);
            try (Socket sock = ss.accept();
                 BufferedReader br = new BufferedReader(new InputStreamReader(sock.getInputStream(), StandardCharsets.UTF_8))) {
                LOG.info("[VERIFY-REPLAY] Master connected from {}", sock.getRemoteSocketAddress());
                String line;
                while ((line = br.readLine()) != null) {
                    ingestReplayLine(line);
                }
            }
        } catch (Exception e) {
            if (!finished) {
                LOG.warn("[VERIFY-REPLAY] Live shadow socket closed: {}", e.toString());
            }
        } finally {
            streamClosed.set(true);
            synchronized (barrierMonitor) {
                barrierMonitor.notifyAll();
            }
        }
    }

    private void ingestReplayLine(String line) {
        if (line == null || line.isBlank()) return;
        JsonElement el = JsonParser.parseString(line);
        if (!el.isJsonObject()) return;
        JsonObject obj = el.getAsJsonObject();
        int tick = obj.has("tick") ? obj.get("tick").getAsInt() : 0;
        String kind = obj.has("kind") ? obj.get("kind").getAsString() : "";
        if ("end_tick".equals(kind)) {
            if (obj.has("digest") && !obj.get("digest").isJsonNull()) {
                expectedDigests.put(tick, obj.get("digest").getAsString());
            }
            maxCompletedTick.accumulateAndGet(tick, Math::max);
            synchronized (barrierMonitor) {
                barrierMonitor.notifyAll();
            }
        } else {
            bufferedEvents.computeIfAbsent(tick, k -> new CopyOnWriteArrayList<>()).add(obj);
        }
    }

    private void waitForLiveTickBarrier(int targetTick, long timeoutMs) {
        long deadline = System.nanoTime() + timeoutMs * 1_000_000L;
        synchronized (barrierMonitor) {
            while (maxCompletedTick.get() < targetTick && !streamClosed.get()) {
                long remMs = (deadline - System.nanoTime()) / 1_000_000L;
                if (remMs <= 0L) {
                    LOG.warn("[VERIFY-REPLAY] Barrier timeout waiting for Master end_tick({})", targetTick);
                    return;
                }
                try {
                    barrierMonitor.wait(Math.min(remMs, 200L));
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }
    }

    private void applyReplayEvent(MinecraftServer server, JsonObject ev) {
        String kind = ev.get("kind").getAsString();
        String playerName = ev.has("player") && !ev.get("player").isJsonNull()
                ? ev.get("player").getAsString() : "replay_bot";
        if ("join".equals(kind)) {
            ServerPlayer p = getOrSpawnReplayPlayer(server, playerName);
            double x = ev.has("x") ? ev.get("x").getAsDouble() : 0.5;
            double y = ev.has("y") ? ev.get("y").getAsDouble() : 64.0;
            double z = ev.has("z") ? ev.get("z").getAsDouble() : 0.5;
            float yaw = ev.has("yaw") ? ev.get("yaw").getAsFloat() : 0.0f;
            float pitch = ev.has("pitch") ? ev.get("pitch").getAsFloat() : 0.0f;
            p.setPos(x, y, z);
            p.setYRot(yaw);
            p.setXRot(pitch);
            return;
        }
        ServerPlayer p = getOrSpawnReplayPlayer(server, playerName);
        switch (kind) {
            case "move" -> {
                if (ev.has("x") && ev.has("y") && ev.has("z")) {
                    p.setPos(ev.get("x").getAsDouble(), ev.get("y").getAsDouble(), ev.get("z").getAsDouble());
                }
                if (ev.has("yaw")) p.setYRot(ev.get("yaw").getAsFloat());
                if (ev.has("pitch")) p.setXRot(ev.get("pitch").getAsFloat());
                if (ev.has("sneak")) p.setShiftKeyDown(ev.get("sneak").getAsBoolean());
                if (ev.has("sprint")) p.setSprinting(ev.get("sprint").getAsBoolean());
            }
            case "slot" -> {
                int slot = Math.max(0, Math.min(8, ev.get("slot").getAsInt()));
                //? if >=1.21.5 {
                p.getInventory().setSelectedSlot(slot);
                //? } else {
                //p.getInventory().selected = slot;
                //? }
            }
            case "give" -> {
                String itemIdStr = ev.get("item").getAsString();
                int count = ev.has("count") ? ev.get("count").getAsInt() : 1;
                net.minecraft.resources.Identifier id = net.minecraft.resources.Identifier.tryParse(itemIdStr);
                if (id != null) {
                    Optional<Item> opt = BuiltInRegistries.ITEM.getOptional(id);
                    opt.ifPresent(item -> p.getInventory().add(new ItemStack(item, count)));
                }
            }
            case "use_item" -> {
                InteractionHand hand = "OFF_HAND".equals(ev.has("hand") ? ev.get("hand").getAsString() : "")
                        ? InteractionHand.OFF_HAND : InteractionHand.MAIN_HAND;
                p.gameMode.useItem(p, p.level(), p.getItemInHand(hand), hand);
            }
            case "use_block" -> {
                InteractionHand hand = "OFF_HAND".equals(ev.has("hand") ? ev.get("hand").getAsString() : "")
                        ? InteractionHand.OFF_HAND : InteractionHand.MAIN_HAND;
                BlockPos bp = new BlockPos(ev.get("bx").getAsInt(), ev.get("by").getAsInt(), ev.get("bz").getAsInt());
                Direction dir = Direction.UP;
                if (ev.has("face")) {
                    try {
                        dir = Direction.valueOf(ev.get("face").getAsString());
                    } catch (IllegalArgumentException ignored) {
                    }
                }
                BlockHitResult hit = new BlockHitResult(Vec3.atCenterOf(bp), dir, bp, false);
                p.gameMode.useItemOn(p, p.level(), p.getItemInHand(hand), hand, hit);
            }
            case "attack_nearest" -> {
                double r = ev.has("radius") ? ev.get("radius").getAsDouble() : 6.0;
                String wantedType = ev.has("entityType") ? ev.get("entityType").getAsString() : null;
                AABB box = p.getBoundingBox().inflate(r);
                Entity best = null;
                double bestDist = Double.MAX_VALUE;
                for (Entity cand : p.level().getEntities(p, box)) {
                    if (cand.isRemoved()) continue;
                    if (wantedType != null && !BuiltInRegistries.ENTITY_TYPE.getKey(cand.getType()).toString().equals(wantedType)) {
                        continue;
                    }
                    double d = cand.distanceToSqr(p);
                    if (d < bestDist) {
                        bestDist = d;
                        best = cand;
                    }
                }
                if (best != null) {
                    p.attack(best);
                }
            }
            case "drop" -> {
                boolean all = ev.has("all") && ev.get("all").getAsBoolean();
                p.drop(all);
            }
            case "cmd" -> {
                String cmd = ev.get("cmd").getAsString();
                server.getCommands().performPrefixedCommand(p.createCommandSourceStack().withSuppressedOutput(), cmd);
            }
            default -> LOG.debug("[VERIFY-REPLAY] Unknown replay event kind: {}", kind);
        }
    }

    @SuppressWarnings("unchecked")
    private ServerPlayer getOrSpawnReplayPlayer(MinecraftServer server, String name) {
        ServerPlayer existing = replayPlayers.get(name);
        if (existing != null) return existing;
        ServerLevel overworld = server.overworld();
        UUID detUuid = UUID.nameUUIDFromBytes(("mcfjit_replay:" + name).getBytes(StandardCharsets.UTF_8));
        GameProfile profile = new GameProfile(detUuid, name);
        ServerPlayer player = new ServerPlayer(server, overworld, profile, ClientInformation.createDefault());
        //? if >=1.20.5 {
        Connection conn = new Connection(PacketFlow.SERVERBOUND);
        CommonListenerCookie cookie = CommonListenerCookie.createInitial(profile, false);
        //? } else {
        //Connection conn = new Connection(PacketFlow.SERVERBOUND) {
        //    @Override
        //    public void setListener(net.minecraft.network.PacketListener listener) {
        //    }
        //};
        //CommonListenerCookie cookie = CommonListenerCookie.createInitial(profile);
        //? }
        player.connection = new ServerGamePacketListenerImpl(server, conn, player, cookie) {
            @Override public void send(Packet<?> packet) {}
            //? if >=1.21.6 {
            @Override public void send(Packet<?> packet, @Nullable ChannelFutureListener listener) {}
            //? } else {
            //@Override public void send(Packet<?> packet, @Nullable PacketSendListener listener) {}
            //? }
        };
        player.setPos(0.5, 64.0, 0.5);
        overworld.addNewPlayer(player);
        registerInPlayerList(server.getPlayerList(), player);
        replayPlayers.put(name, player);
        return player;
    }

    @SuppressWarnings("unchecked")
    private static void registerInPlayerList(PlayerList playerList, ServerPlayer player) {
        if (playerList instanceof AccessorPlayerList acc) {
            List<ServerPlayer> players = acc.dpturbo$getPlayers();
            if (players != null && !players.contains(player)) {
                players.add(player);
            }
            Map<UUID, ServerPlayer> byUuid = acc.dpturbo$getPlayersByUUID();
            if (byUuid != null) {
                byUuid.put(player.getUUID(), player);
            }
            return;
        }
        try {
            List<ServerPlayer> players = playerList.getPlayers();
            if (!players.contains(player)) {
                players.add(player);
            }
        } catch (UnsupportedOperationException ignored) {
            try {
                Field f = PlayerList.class.getDeclaredField("players");
                f.setAccessible(true);
                List<ServerPlayer> players = (List<ServerPlayer>) f.get(playerList);
                if (players != null && !players.contains(player)) players.add(player);
            } catch (ReflectiveOperationException ignored2) {
            }
        }
        try {
            Field fMap = PlayerList.class.getDeclaredField("playersByUUID");
            fMap.setAccessible(true);
            Map<UUID, ServerPlayer> map = (Map<UUID, ServerPlayer>) fMap.get(playerList);
            if (map != null) map.put(player.getUUID(), player);
        } catch (ReflectiveOperationException ignored) {
        }
    }

    private void closeStreams() {
        try {
            if (recordWriter != null) {
                recordWriter.flush();
                recordWriter.close();
                recordWriter = null;
            }
        } catch (Exception ignored) {
        }
        try {
            if (recordSocket != null) {
                recordSocket.close();
                recordSocket = null;
            }
        } catch (Exception ignored) {
        }
        try {
            if (playServerSocket != null) {
                playServerSocket.close();
                playServerSocket = null;
            }
        } catch (Exception ignored) {
        }
    }

    private static String buildJsonEvent(int tick, String kind, @Nullable String player, Object... kv) {
        StringBuilder sb = new StringBuilder(128);
        sb.append("{\"tick\":").append(tick).append(",\"kind\":").append(WorldSnapshotDumper.jsonQuote(kind));
        if (player != null) {
            sb.append(",\"player\":").append(WorldSnapshotDumper.jsonQuote(player));
        }
        for (int i = 0; i + 1 < kv.length; i += 2) {
            sb.append(',').append(WorldSnapshotDumper.jsonQuote(kv[i].toString()))
                    .append(':').append(WorldSnapshotDumper.jsonValue(kv[i + 1]));
        }
        sb.append('}');
        return sb.toString();
    }

    private record PlayerSnapshot(
            double x, double y, double z,
            float yaw, float pitch,
            boolean sneak, boolean sprint,
            int slot
    ) {
    }
}
