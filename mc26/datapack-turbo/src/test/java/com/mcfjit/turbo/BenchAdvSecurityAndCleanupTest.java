package com.mcfjit.turbo;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.tree.CommandNode;
import net.minecraft.SharedConstants;
import net.minecraft.commands.CommandSource;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.network.chat.Component;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.PlayerAdvancements;
import net.minecraft.server.dedicated.DedicatedPlayerList;
import net.minecraft.server.dedicated.DedicatedServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.permissions.LevelBasedPermissionSet;
import net.minecraft.server.permissions.PermissionSet;
import net.minecraft.server.players.PlayerList;
import net.minecraft.stats.ServerStatsCounter;
import net.minecraft.world.level.storage.LevelResource;
import net.minecraft.world.phys.Vec2;
import net.minecraft.world.phys.Vec3;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import sun.misc.Unsafe;

import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Regression tests for P1-48 on MC 26.x:
 * <ul>
 *   <li>{@code /dpturbo bench_adv} requires BOTH permission level 4 (OWNER) AND explicit opt-in JVM property
 *       {@code -Ddatapack_turbo.enableBenchAdv=true}.</li>
 *   <li>{@link AdvancementBenchmarkRunner#cleanupBenchPlayer} removes fake benchmark players from
 *       {@link PlayerList} ({@code players}, {@code playersByUUID}, {@code advancements}, {@code stats})
 *       and deletes temporary advancement, stats, and playerdata files on disk.</li>
 * </ul>
 */
class BenchAdvSecurityAndCleanupTest {

    private static Unsafe UNSAFE;

    @BeforeAll
    static void init() throws Exception {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        Field f = Unsafe.class.getDeclaredField("theUnsafe");
        f.setAccessible(true);
        UNSAFE = (Unsafe) f.get(null);
    }

    @SuppressWarnings("unchecked")
    private static <T> T alloc(Class<T> cls) {
        try {
            return (T) UNSAFE.allocateInstance(cls);
        } catch (InstantiationException e) {
            throw new RuntimeException(e);
        }
    }

    private static void setField(Object target, Class<?> cls, String name, Object val) throws Exception {
        Field f = cls.getDeclaredField(name);
        f.setAccessible(true);
        f.set(target, val);
    }

    private static CommandSourceStack makeSource(PermissionSet perms) {
        //? if >=26.3 {
        return new CommandSourceStack(CommandSource.NULL, Vec3.ZERO, Vec2.ZERO, null, perms,
                (net.minecraft.server.MinecraftServer) null, (net.minecraft.world.entity.Entity) null);
        //? } else {
        //return new CommandSourceStack(CommandSource.NULL, Vec3.ZERO, Vec2.ZERO, null, perms,
        //        "test", Component.literal("test"), null, null);
        //? }
    }

    @Test
    void p1_48_benchAdvRequiresOwnerLevel4AndOptInJvmProperty() {
        CommandDispatcher<CommandSourceStack> dispatcher = new CommandDispatcher<>();
        DatapackTurboCommand.register(dispatcher);
        DatapackTurboHarnessMod.registerBenchCommand(dispatcher);

        CommandNode<CommandSourceStack> root = dispatcher.getRoot().getChild("dpturbo");
        assertNotNull(root);
        CommandNode<CommandSourceStack> benchNode = root.getChild("bench_adv");
        assertNotNull(benchNode);

        CommandSourceStack gm2 = makeSource(LevelBasedPermissionSet.GAMEMASTER);
        CommandSourceStack admin3 = makeSource(LevelBasedPermissionSet.ADMIN);
        CommandSourceStack owner4 = makeSource(LevelBasedPermissionSet.OWNER);

        String prev = System.getProperty(DatapackTurboCommand.BENCH_ADV_ENABLE_PROP);
        try {
            System.clearProperty(DatapackTurboCommand.BENCH_ADV_ENABLE_PROP);
            assertFalse(benchNode.canUse(gm2), "bench_adv must be disabled by default for level 2");
            assertFalse(benchNode.canUse(admin3), "bench_adv must be disabled by default for level 3");
            assertFalse(benchNode.canUse(owner4), "bench_adv must be disabled by default even for level 4 without JVM flag");

            System.setProperty(DatapackTurboCommand.BENCH_ADV_ENABLE_PROP, "true");
            assertFalse(benchNode.canUse(gm2), "bench_adv must NEVER be allowed for level 2 gamemasters");
            assertFalse(benchNode.canUse(admin3), "bench_adv must NEVER be allowed for level 3 admins");
            assertTrue(benchNode.canUse(owner4), "bench_adv must be allowed for level 4 owners when JVM flag is true");
        } finally {
            if (prev == null) {
                System.clearProperty(DatapackTurboCommand.BENCH_ADV_ENABLE_PROP);
            } else {
                System.setProperty(DatapackTurboCommand.BENCH_ADV_ENABLE_PROP, prev);
            }
        }
    }

    @Test
    void p1_48_cleanupBenchPlayerRemovesPlayerListEntriesAndTempFiles(@TempDir Path worldDir) throws Exception {
        UUID uuid = UUID.randomUUID();
        Path advDir = Files.createDirectories(worldDir.resolve("advancements"));
        Path statsDir = Files.createDirectories(worldDir.resolve("stats"));
        Path pdataDir = Files.createDirectories(worldDir.resolve("playerdata"));

        Path advFile = Files.writeString(advDir.resolve(uuid + ".json"), "{}");
        Path statsFile = Files.writeString(statsDir.resolve(uuid + ".json"), "{}");
        Path datFile = Files.writeString(pdataDir.resolve(uuid + ".dat"), "fake");
        Path datOldFile = Files.writeString(pdataDir.resolve(uuid + ".dat_old"), "fake");

        DedicatedPlayerList playerList = alloc(DedicatedPlayerList.class);
        List<ServerPlayer> players = new ArrayList<>();
        Map<UUID, ServerPlayer> byUuid = new HashMap<>();
        Map<UUID, PlayerAdvancements> advMap = new HashMap<>();
        Map<UUID, ServerStatsCounter> statsMap = new HashMap<>();

        ServerPlayer fakePlayer = alloc(ServerPlayer.class);
        PlayerAdvancements fakeAdv = alloc(PlayerAdvancements.class);
        ServerStatsCounter fakeStats = alloc(ServerStatsCounter.class);

        setField(fakePlayer, net.minecraft.world.entity.Entity.class, "uuid", uuid);
        setField(fakePlayer, ServerPlayer.class, "advancements", fakeAdv);
        setField(fakeAdv, PlayerAdvancements.class, "playerSavePath", advFile);

        players.add(fakePlayer);
        byUuid.put(uuid, fakePlayer);
        advMap.put(uuid, fakeAdv);
        statsMap.put(uuid, fakeStats);

        setField(playerList, PlayerList.class, "players", players);
        setField(playerList, PlayerList.class, "playersByUUID", byUuid);
        setField(playerList, PlayerList.class, "advancements", advMap);
        setField(playerList, PlayerList.class, "stats", statsMap);

        TestServer server = alloc(TestServer.class);
        server.testPlayerList = playerList;
        server.worldRoot = worldDir;

        AdvancementBenchmarkRunner.cleanupBenchPlayer(server, fakePlayer);

        assertTrue(players.isEmpty(), "Fake player must be removed from PlayerList.players");
        assertTrue(byUuid.isEmpty(), "Fake player must be removed from PlayerList.playersByUUID");
        assertTrue(advMap.isEmpty(), "Fake player must be removed from PlayerList.advancements");
        assertTrue(statsMap.isEmpty(), "Fake player must be removed from PlayerList.stats");
        assertFalse(Files.exists(advFile), "Temp advancement JSON must be deleted");
        assertFalse(Files.exists(statsFile), "Temp stats JSON must be deleted");
        assertFalse(Files.exists(datFile), "Temp playerdata .dat must be deleted");
        assertFalse(Files.exists(datOldFile), "Temp playerdata .dat_old must be deleted");
        assertFalse(AdvancementBenchmarkRunner.isIsolatedBenchPlayer(fakeAdv));
    }

    private static final class TestServer extends DedicatedServer {
        DedicatedPlayerList testPlayerList;
        Path worldRoot;

        TestServer() {
            //? if >=26.3 {
            super(null, null, null, null, null, null, null, null, null, null);
            //? } else {
            //super(null, null, null, null, null, null, null, null);
            //? }
        }

        @Override
        public DedicatedPlayerList getPlayerList() {
            return testPlayerList;
        }

        @Override
        public Path getWorldPath(LevelResource resource) {
            if (resource == LevelResource.PLAYER_ADVANCEMENTS_DIR) return worldRoot.resolve("advancements");
            if (resource == LevelResource.PLAYER_STATS_DIR) return worldRoot.resolve("stats");
            if (resource == LevelResource.PLAYER_DATA_DIR) return worldRoot.resolve("playerdata");
            return worldRoot;
        }
    }
}
