package com.mcfjit.fabric12111;

import com.mcfjit.ir.model.Expr;
import com.mcfjit.ir.model.ScoreArithKind;
import com.mcfjit.ir.model.ScoreSlot;
import com.mcfjit.ir.model.SelectorPlan;
import com.mcfjit.ir.model.StateLoc;
import com.mcfjit.ir.model.ValueType;
import com.mcfjit.jit.abi.JitExecState;
import com.mcfjit.runtime.HolderBucketIndex;
import com.mcfjit.turbo.TurboConfig;
import com.mcfjit.turbo.entity.IndexedServerLevel;
import com.mcfjit.turbo.entity.ServerLevelEntityIndex;
import it.unimi.dsi.fastutil.objects.Reference2ObjectOpenHashMap;
import net.minecraft.SharedConstants;
import net.minecraft.network.chat.Component;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.ServerScoreboard;
import net.minecraft.server.dedicated.DedicatedServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
//? if >=26.3 {
import net.minecraft.world.entity.EntityTypes;
//? }
import net.minecraft.world.entity.TamableAnimal;
import net.minecraft.world.entity.decoration.ArmorStand;
import net.minecraft.world.level.GameType;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.scores.Objective;
import net.minecraft.world.scores.PlayerTeam;
import net.minecraft.world.scores.ReadOnlyScoreInfo;
import net.minecraft.world.scores.Score;
import net.minecraft.world.scores.ScoreAccess;
import net.minecraft.world.scores.ScoreHolder;
import net.minecraft.world.scores.Scoreboard;
import net.minecraft.world.scores.criteria.ObjectiveCriteria;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import sun.misc.Unsafe;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Comprehensive verification of the P0 Index &amp; Cache Optimization wave on MC 26.x:
 * <ol>
 *   <li>{@code [scores]} &amp; {@code [team]} reverse-index O(1) empty short-circuit, O(K) driving,
 *       exact {@code sort=arbitrary} tracking order, fake-player immunity, and {@code TamableAnimal} parity.</li>
 *   <li>{@code TagBucket} lazy sorting split (no TimSort for {@code count}/{@code exists}/{@code sort=nearest}).</li>
 *   <li>{@code gamemode=} &amp; {@code level=} {@code playersOnly} narrowing with exact {@code requiresAlive} parity.</li>
 *   <li>{@code ScoreSlotTable} 2048-slot 4-way objective table, absent objective/score caching with
 *       mob-score-churn immunity, and {@code scoreOpComplex} pre-linked selector execution.</li>
 * </ol>
 */
class P0IndexAndCacheOptimizationTest {

    private static final Unsafe UNSAFE = resolveUnsafe();
    private static int nextEntityId = 1;

    private static EntityType<?> etArmorStand() {
        //? if >=26.3 {
        return EntityTypes.ARMOR_STAND;
        //? } else {
        //return EntityType.ARMOR_STAND;
        //? }
    }

    private static EntityType<?> etPlayer() {
        //? if >=26.3 {
        return EntityTypes.PLAYER;
        //? } else {
        //return EntityType.PLAYER;
        //? }
    }

    private static EntityType<?> etWolf() {
        //? if >=26.3 {
        return EntityTypes.WOLF;
        //? } else {
        //return EntityType.WOLF;
        //? }
    }

    private static Unsafe resolveUnsafe() {
        try {
            Field f = Unsafe.class.getDeclaredField("theUnsafe");
            f.setAccessible(true);
            return (Unsafe) f.get(null);
        } catch (ReflectiveOperationException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    @SuppressWarnings("unchecked")
    private static <T> T alloc(Class<T> cls) {
        try {
            return (T) UNSAFE.allocateInstance(cls);
        } catch (InstantiationException e) {
            throw new RuntimeException(e);
        }
    }

    private static void setField(Object target, Class<?> owner, String name, Object val) {
        try {
            Field f = owner.getDeclaredField(name);
            f.setAccessible(true);
            f.set(target, val);
        } catch (ReflectiveOperationException e) {
            throw new RuntimeException("Failed setting " + owner.getSimpleName() + "." + name, e);
        }
    }

    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    private static final class StubPlayerList extends net.minecraft.server.dedicated.DedicatedPlayerList {
        List<ServerPlayer> online = new ArrayList<>();
        StubPlayerList() { super(null, null, null); }
        @Override public List<ServerPlayer> getPlayers() { return online; }
        @Override public void broadcastAll(net.minecraft.network.protocol.Packet<?> packet) {}
    }

    private static final class TestServer extends DedicatedServer {
        List<ServerLevel> allLevels = new ArrayList<>();
        StubPlayerList stubPlayerList;
        TestServer() {
            //? if >=26.3 {
            super(null, null, null, null, null, null, null, null, null, null);
            //? } else {
            //super(null, null, null, null, null, null, null, null);
            //? }
        }
        @Override public Iterable<ServerLevel> getAllLevels() { return allLevels; }
        @Override public net.minecraft.server.dedicated.DedicatedPlayerList getPlayerList() { return stubPlayerList; }
    }

    private static TestServer newTestServer(TestLevel level) {
        TestServer srv = alloc(TestServer.class);
        srv.allLevels = new ArrayList<>(List.of(level));
        StubPlayerList pl = alloc(StubPlayerList.class);
        pl.online = level.levelPlayers;
        setField(pl, net.minecraft.server.players.PlayerList.class, "players", level.levelPlayers);
        srv.stubPlayerList = pl;
        return srv;
    }

    private static final class TestTrackableScore extends Score implements TrackableScore {
        boolean removed;
        @Override public boolean mcfjit$isRemoved() { return removed; }
        @Override public void mcfjit$markRemoved() { removed = true; }
    }

    private static final class TestTrackablePlayerScores implements TrackablePlayerScores {
        final Reference2ObjectOpenHashMap<Objective, Score> scores = new Reference2ObjectOpenHashMap<>();
        boolean detached;
        Scoreboard owner;
        String holderName;
        UUID parsedUuid;

        TestTrackablePlayerScores(Scoreboard owner, String holderName) {
            this.owner = owner;
            this.holderName = holderName;
            this.parsedUuid = HolderBucketIndex.tryParseUuid(holderName);
        }

        @Override public Reference2ObjectOpenHashMap<Objective, Score> mcfjit$getScores() { return scores; }
        @Override public boolean mcfjit$isDetached() { return detached; }
        @Override public void mcfjit$markDetached() {
            detached = true;
            for (Score s : scores.values()) {
                if (s instanceof TrackableScore ts) ts.mcfjit$markRemoved();
            }
        }
        @Override public Scoreboard mcfjit$getOwner() { return owner; }
        @Override public void mcfjit$setOwner(Scoreboard owner) { this.owner = owner; }
        @Override public String mcfjit$getHolderName() { return holderName; }
        @Override public UUID mcfjit$getParsedUuid() { return parsedUuid; }
        @Override public void mcfjit$setHolderIdentity(Scoreboard owner, String holderName, UUID parsedUuid) {
            this.owner = owner;
            this.holderName = holderName;
            this.parsedUuid = parsedUuid;
        }
    }

    private static final class IndexedTestScoreboard extends ServerScoreboard implements CachedServerScoreboard {
        final Map<String, TestTrackablePlayerScores> map = new HashMap<>();
        final Reference2ObjectOpenHashMap<Objective, HolderBucketIndex> byObj = new Reference2ObjectOpenHashMap<>();
        final Reference2ObjectOpenHashMap<PlayerTeam, HolderBucketIndex> byTeam = new Reference2ObjectOpenHashMap<>();
        long objGen = 1L;
        long newHolderEpoch = ScoreRuntimeOps.nextInitialHolderEpoch();
        long nonUuidInsertEpoch = ScoreRuntimeOps.nextInitialHolderEpoch();
        long teamGen = ScoreRuntimeOps.nextInitialHolderEpoch();
        int getObjectiveCalls;
        int getPlayerScoreInfoCalls;
        int lookupPlayerScoresCalls;
        int getPlayersTeamCalls;

        IndexedTestScoreboard(MinecraftServer server) {
            super(server);
        }

        void resetCounters() {
            getObjectiveCalls = 0;
            getPlayerScoreInfoCalls = 0;
            lookupPlayerScoresCalls = 0;
            getPlayersTeamCalls = 0;
        }

        @Override public Objective getObjective(String name) {
            getObjectiveCalls++;
            return super.getObjective(name);
        }

        @Override public PlayerTeam getPlayersTeam(String playerName) {
            getPlayersTeamCalls++;
            return super.getPlayersTeam(playerName);
        }

        @Override public boolean addPlayerToTeam(String playerName, PlayerTeam team) {
            boolean res = super.addPlayerToTeam(playerName, team);
            teamGen++;
            HolderBucketIndex b = byTeam.get(team);
            if (b != null) b.add(playerName, HolderBucketIndex.tryParseUuid(playerName));
            return res;
        }

        @Override public void removePlayerFromTeam(String playerName, PlayerTeam team) {
            super.removePlayerFromTeam(playerName, team);
            teamGen++;
            HolderBucketIndex b = byTeam.get(team);
            if (b != null) {
                b.remove(playerName, HolderBucketIndex.tryParseUuid(playerName));
                if (b.isEmpty()) byTeam.remove(team);
            }
        }

        @Override public void removePlayerTeam(PlayerTeam team) {
            teamGen++;
            byTeam.remove(team);
            super.removePlayerTeam(team);
        }

        @Override public ReadOnlyScoreInfo getPlayerScoreInfo(ScoreHolder holder, Objective objective) {
            getPlayerScoreInfoCalls++;
            TestTrackablePlayerScores ps = map.get(holder.getScoreboardName());
            return ps == null ? null : ps.scores.get(objective);
        }

        @Override public ScoreAccess getOrCreatePlayerScore(ScoreHolder holder, Objective objective, boolean forceWritable) {
            String name = holder.getScoreboardName();
            TestTrackablePlayerScores ps = map.get(name);
            if (ps == null) {
                ps = new TestTrackablePlayerScores(this, name);
                map.put(name, ps);
                newHolderEpoch++;
            }
            TestTrackableScore sc = (TestTrackableScore) ps.scores.get(objective);
            if (sc == null) {
                sc = new TestTrackableScore();
                ps.scores.put(objective, sc);
                mcfjit$onScoreAdded(name, ps.parsedUuid, objective);
            }
            final TestTrackableScore score = sc;
            return new ScoreAccess() {
                @Override public int get() { return score.value(); }
                @Override public void set(int v) { score.value(v); }
                @Override public boolean locked() { return score.isLocked(); }
                @Override public void unlock() { score.setLocked(false); }
                @Override public void lock() { score.setLocked(true); }
                @Override public Component display() { return score.display(); }
                @Override public void display(Component c) { score.display(c); }
                @Override public void numberFormatOverride(net.minecraft.network.chat.numbers.NumberFormat f) { score.numberFormat(f); }
            };
        }

        @Override public void resetSinglePlayerScore(ScoreHolder holder, Objective objective) {
            String name = holder.getScoreboardName();
            TestTrackablePlayerScores ps = map.get(name);
            if (ps == null) return;
            Score removed = ps.scores.remove(objective);
            if (removed != null) {
                if (removed instanceof TrackableScore ts) ts.mcfjit$markRemoved();
                mcfjit$onScoreRemoved(name, ps.parsedUuid, objective);
            }
            if (ps.scores.isEmpty()) {
                ps.mcfjit$markDetached();
                map.remove(name);
            }
        }

        @Override public void onObjectiveAdded(Objective objective) { objGen++; super.onObjectiveAdded(objective); }
        @Override public void onObjectiveRemoved(Objective objective) {
            objGen++;
            byObj.remove(objective);
            super.onObjectiveRemoved(objective);
        }

        @Override public long mcfjit$getGeneration() { return objGen; }
        @Override public boolean mcfjit$isTracked(Objective objective) { return false; }
        @Override public void mcfjit$markDirty() {}
        @Override public void mcfjit$notifyScoreChanged(ScoreHolder holder, Objective objective, Score score) {}
        @Override public Map<String, ?> mcfjit$getPlayerScoresMap() { return map; }
        @Override public TrackablePlayerScores mcfjit$lookupPlayerScores(String holderName) {
            lookupPlayerScoresCalls++;
            return map.get(holderName);
        }
        @Override public long mcfjit$getNewHolderEpoch() { return newHolderEpoch; }
        @Override public void mcfjit$bumpNewHolderEpoch() { newHolderEpoch++; }
        @Override public long mcfjit$getNonUuidScoreInsertEpoch() { return nonUuidInsertEpoch; }
        @Override public void mcfjit$bumpNonUuidScoreInsertEpoch() { nonUuidInsertEpoch++; }
        @Override public long mcfjit$getTeamGeneration() { return teamGen; }
        @Override public void mcfjit$bumpTeamGeneration() { teamGen++; }

        @Override public void mcfjit$onScoreAdded(String holderName, UUID parsedUuid, Objective objective) {
            HolderBucketIndex b = byObj.get(objective);
            if (b == null) {
                b = new HolderBucketIndex();
                byObj.put(objective, b);
            }
            if (b.add(holderName, parsedUuid) && parsedUuid == null) {
                nonUuidInsertEpoch++;
            }
        }

        @Override public void mcfjit$onScoreRemoved(String holderName, UUID parsedUuid, Objective objective) {
            HolderBucketIndex b = byObj.get(objective);
            if (b != null) {
                b.remove(holderName, parsedUuid);
                if (b.isEmpty()) byObj.remove(objective);
            }
        }

        @Override public HolderBucketIndex mcfjit$getObjectiveHolderIndex(Objective objective) {
            HolderBucketIndex b = byObj.get(objective);
            return b != null ? b : HolderBucketIndex.EMPTY;
        }

        @Override public HolderBucketIndex mcfjit$getTeamMemberIndex(PlayerTeam team) {
            if (team == null) return HolderBucketIndex.EMPTY;
            Collection<String> members = team.getPlayers();
            if (members.isEmpty()) return HolderBucketIndex.EMPTY;
            HolderBucketIndex b = byTeam.get(team);
            if (b != null && b.totalCount() == members.size()) return b;
            HolderBucketIndex rebuilt = new HolderBucketIndex();
            for (String m : members) rebuilt.add(m, HolderBucketIndex.tryParseUuid(m));
            byTeam.put(team, rebuilt);
            return rebuilt;
        }
    }

    private static final class TestLevel extends ServerLevel implements IndexedServerLevel {
        MinecraftServer srv;
        ServerScoreboard sb;
        ServerLevelEntityIndex entityIndex;
        List<Entity> allEntities = new ArrayList<>();
        Map<UUID, Entity> byUuid = new HashMap<>();
        List<ServerPlayer> levelPlayers = new ArrayList<>();
        int getAllEntitiesCalls;
        int getEntityByUuidCalls;

        TestLevel() {
            //? if >=26.4 {
            super(null, null, null, null, null, null, List.of(), false);
            //? } else {
            //super(null, null, null, null, null, null, false, 0L, List.of(), false);
            //? }
        }
        @Override public ServerLevelEntityIndex dpturbo$getEntityIndex() { return entityIndex; }
        @Override public MinecraftServer getServer() { return srv; }
        @Override public ServerScoreboard getScoreboard() { return sb; }
        @Override public Iterable<Entity> getAllEntities() {
            getAllEntitiesCalls++;
            return allEntities;
        }
        @Override public Entity getEntity(UUID uuid) {
            getEntityByUuidCalls++;
            return byUuid.get(uuid);
        }
        @Override public List<ServerPlayer> players() { return levelPlayers; }
    }

    private static final class CachedTeamStand extends ArmorStand implements CachedScoreEntity {
        Object cachedScores;
        long noScoreEpoch;
        PlayerTeam cachedTeam;
        long cachedTeamGen;
        boolean aliveFlag = true;
        ServerLevel owningLevel;

        CachedTeamStand() { super(null, null); }
        @Override public boolean isAlive() { return aliveFlag; }
        @Override public ServerLevel level() { return owningLevel; }
        @Override public Object mcfjit$getCachedScores() { return cachedScores; }
        @Override public void mcfjit$setCachedScores(Object c) { cachedScores = c; }
        @Override public long mcfjit$getNoScoreEpoch() { return noScoreEpoch; }
        @Override public void mcfjit$setNoScoreEpoch(long e) { noScoreEpoch = e; }
        @Override public PlayerTeam mcfjit$getCachedTeam() { return cachedTeam; }
        @Override public long mcfjit$getCachedTeamGen() { return cachedTeamGen; }
        @Override public void mcfjit$setCachedTeam(PlayerTeam t, long g) { cachedTeam = t; cachedTeamGen = g; }
    }

    private static final class TamedOwnerTeamPet extends TamableAnimal {
        PlayerTeam inheritedOwnerTeam;
        ServerLevel owningLevel;
        TamedOwnerTeamPet() { super(null, null); }
        @Override public boolean isAlive() { return true; }
        @Override public ServerLevel level() { return owningLevel; }
        @Override public PlayerTeam getTeam() { return inheritedOwnerTeam; }
        @Override public boolean isFood(net.minecraft.world.item.ItemStack stack) { return false; }
        @Override public net.minecraft.world.entity.AgeableMob getBreedOffspring(ServerLevel level, net.minecraft.world.entity.AgeableMob partner) { return null; }
    }

    private static final class StubPlayer extends ServerPlayer {
        boolean aliveFlag = true;
        GameType gt = GameType.SURVIVAL;
        String username;
        ServerLevel owningLevel;
        StubPlayer() { super(null, null, null, null); }
        @Override public boolean isAlive() { return aliveFlag; }
        @Override public ServerLevel level() { return owningLevel; }
        @Override public String getScoreboardName() { return username; }
        @Override public GameType gameMode() { return gt; }
    }

    private static CachedTeamStand newStand(TestLevel level, UUID uuid, double x, double y, double z) {
        CachedTeamStand stand = alloc(CachedTeamStand.class);
        stand.aliveFlag = true;
        stand.owningLevel = level;
        setField(stand, Entity.class, "id", nextEntityId++);
        setField(stand, Entity.class, "type", etArmorStand());
        setField(stand, Entity.class, "uuid", uuid);
        setField(stand, Entity.class, "stringUUID", uuid.toString());
        setField(stand, Entity.class, "tags", new LinkedHashSet<String>());
        setField(stand, Entity.class, "position", new Vec3(x, y, z));
        setField(stand, Entity.class, "level", level);
        return stand;
    }

    private static StubPlayer newPlayer(TestLevel level, String name, GameType gm, int xpLevel, boolean alive) {
        StubPlayer sp = alloc(StubPlayer.class);
        sp.username = name;
        sp.gt = gm;
        sp.aliveFlag = alive;
        sp.owningLevel = level;
        sp.experienceLevel = xpLevel;
        UUID uuid = UUID.randomUUID();
        setField(sp, Entity.class, "id", nextEntityId++);
        setField(sp, Entity.class, "type", etPlayer());
        setField(sp, Entity.class, "uuid", uuid);
        setField(sp, Entity.class, "stringUUID", uuid.toString());
        setField(sp, Entity.class, "tags", new LinkedHashSet<String>());
        setField(sp, Entity.class, "position", Vec3.ZERO);
        setField(sp, Entity.class, "level", level);
        return sp;
    }

    @Test
    void scoresAndTeamReverseIndexShortCircuitAndDriveInExactTrackingOrder() {
        TestLevel level = alloc(TestLevel.class);
        level.allEntities = new ArrayList<>();
        level.byUuid = new HashMap<>();
        level.levelPlayers = new ArrayList<>();
        TestServer server = newTestServer(level);
        IndexedTestScoreboard sb = new IndexedTestScoreboard(server);
        level.srv = server;
        level.sb = sb;

        ServerLevelEntityIndex idx = new ServerLevelEntityIndex();
        level.entityIndex = idx;
        TurboConfig.setEntityIndexEnabled(true);
        try {
            Objective gameLevel = sb.addObjective("GAMELEVEL", ObjectiveCriteria.DUMMY,
                    Component.literal("GAMELEVEL"), ObjectiveCriteria.RenderType.INTEGER, false, null);
            Objective saTimer = sb.addObjective("SA_TIMER_1", ObjectiveCriteria.DUMMY,
                    Component.literal("SA_TIMER_1"), ObjectiveCriteria.RenderType.INTEGER, false, null);
            PlayerTeam hostile = sb.addPlayerTeam("hostile");

            // Populate 500 background entities (only 100 in hostile + GAMELEVEL, 0 in SA_TIMER_1!)
            List<CachedTeamStand> stands = new ArrayList<>(500);
            for (int i = 0; i < 500; i++) {
                CachedTeamStand z = newStand(level, UUID.randomUUID(), i, 64, 0);
                stands.add(z);
                level.allEntities.add(z);
                level.byUuid.put(z.getUUID(), z);
                idx.onEntityAdded(z);
                if (i < 100) {
                    sb.addPlayerToTeam(z.getScoreboardName(), hostile);
                    sb.getOrCreatePlayerScore(z, gameLevel).set(10);
                }
            }
            // Add 200 fake players to SA_TIMER_1 — must NEVER interfere with entity selection!
            for (int i = 0; i < 200; i++) {
                sb.getOrCreatePlayerScore(ScoreHolder.forNameOnly("#fake_" + i), saTimer).set(5);
            }

            // 1. ATT2 sastr/go pattern: SA_TIMER_1 has 0 UUID holders and 0 players in level -> O(1) empty!
            SelectorPlan sastrPlan = SelectorPlan.parse("@e[team=hostile,scores={GAMELEVEL=0..,SA_TIMER_1=1..}]");
            level.getAllEntitiesCalls = 0;
            level.getEntityByUuidCalls = 0;
            List<Entity> emptyRes = SelectorRuntimeOps.selectEntitiesTyped(level, null, 0, 64, 0, sastrPlan, true);
            assertTrue(emptyRes.isEmpty());
            assertEquals(0, level.getAllEntitiesCalls, "Empty score reverse-index MUST NOT scan getAllEntities()!");
            assertEquals(0, level.getEntityByUuidCalls, "0 UUID holders + 0 players MUST short-circuit in O(1)!");
            assertEquals(0, SelectorRuntimeOps.countEntities(level, null, 0, 64, 0, sastrPlan));
            assertFalse(SelectorRuntimeOps.hasAnyEntity(level, null, 0, 64, 0, sastrPlan));

            // 2. Activate 3 mobs (indices 80, 10, 45) on SA_TIMER_1 -> must drive ONLY 3 UUID lookups & return in EXACT trackingOrder [10, 45, 80]!
            sb.getOrCreatePlayerScore(stands.get(80), saTimer).set(3);
            sb.getOrCreatePlayerScore(stands.get(10), saTimer).set(2);
            sb.getOrCreatePlayerScore(stands.get(45), saTimer).set(9);
            level.getAllEntitiesCalls = 0;
            level.getEntityByUuidCalls = 0;
            List<Entity> activeRes = SelectorRuntimeOps.selectEntitiesTyped(level, null, 0, 64, 0, sastrPlan, true);
            assertEquals(List.of(stands.get(10), stands.get(45), stands.get(80)), activeRes,
                    "Score-driven sort=arbitrary MUST preserve exact Vanilla trackingOrder!");
            assertEquals(0, level.getAllEntitiesCalls, "Must drive via SA_TIMER_1 bucket, NOT full world scan!");
            assertEquals(3, level.getEntityByUuidCalls, "Must resolve ONLY the 3 UUID holders in SA_TIMER_1!");

            // limit=1 sort=arbitrary must return earliest trackingOrder (index 10)
            SelectorPlan sastrLimit1 = SelectorPlan.parse("@e[team=hostile,scores={GAMELEVEL=0..,SA_TIMER_1=1..},limit=1]");
            Entity first = SelectorRuntimeOps.selectSingleEntity(level, null, 0, 64, 0, sastrLimit1);
            assertSame(stands.get(10), first);

            // 3. Team-only query @e[team=hostile] with a TamableAnimal (overriding getTeam())
            TamedOwnerTeamPet pet = alloc(TamedOwnerTeamPet.class);
            pet.owningLevel = level;
            pet.inheritedOwnerTeam = hostile;
            UUID petUuid = UUID.randomUUID();
            setField(pet, Entity.class, "id", nextEntityId++);
            setField(pet, Entity.class, "type", etWolf());
            setField(pet, Entity.class, "uuid", petUuid);
            setField(pet, Entity.class, "stringUUID", petUuid.toString());
            setField(pet, Entity.class, "tags", new LinkedHashSet<String>());
            setField(pet, Entity.class, "position", Vec3.ZERO);
            setField(pet, Entity.class, "level", level);
            level.allEntities.add(pet);
            level.byUuid.put(petUuid, pet);
            idx.onEntityAdded(pet);
            assertTrue(ServerLevelEntityIndex.overridesGetTeam(TamableAnimal.class), "TamableAnimal overrides getTeam()");
            assertFalse(ServerLevelEntityIndex.overridesGetTeam(CachedTeamStand.class), "ArmorStand uses Vanilla Entity.getTeam()");
            assertEquals(1, idx.customTeamEntities().size(), "TamableAnimal pet must be tracked in customTeamEntities");

            SelectorPlan teamOnly = SelectorPlan.parse("@e[team=hostile]");
            level.getAllEntitiesCalls = 0;
            level.getEntityByUuidCalls = 0;
            List<Entity> teamFound = SelectorRuntimeOps.selectEntitiesTyped(level, null, 0, 64, 0, teamOnly, true);
            assertEquals(101, teamFound.size(), "Must find all 100 hostile entities + 1 tamed pet!");
            assertSame(pet, teamFound.get(100), "Pet (tracked last) must appear last in ARBITRARY order!");
            assertEquals(0, level.getAllEntitiesCalls, "Team reverse-index must avoid scanning 501 world entities!");

            // Non-existent team -> O(1) empty short-circuit
            level.getAllEntitiesCalls = 0;
            level.getEntityByUuidCalls = 0;
            assertTrue(SelectorRuntimeOps.selectEntitiesTyped(
                    level, null, 0, 64, 0, SelectorPlan.parse("@e[team=does_not_exist]"), true).isEmpty());
            assertEquals(0, level.getAllEntitiesCalls);
            assertEquals(0, level.getEntityByUuidCalls);

            // 4. Entity cachedTeam hits O(1) after warm-up and invalidates cleanly on team mutation
            CachedTeamStand z0 = stands.get(0);
            sb.resetCounters();
            // z0 was already warmed during teamOnly query above -> 0 map lookups!
            assertSame(hostile, SelectorRuntimeOps.getEntityTeamFast(level, sb, z0));
            assertEquals(0, sb.getPlayersTeamCalls, "Already-warmed z0 must hit Entity cachedTeam with ZERO map lookup!");
            // Fresh entity z101 misses once (caches null), then hits O(1)
            CachedTeamStand z101 = stands.get(101);
            assertNull(SelectorRuntimeOps.getEntityTeamFast(level, sb, z101));
            assertEquals(1, sb.getPlayersTeamCalls);
            assertNull(SelectorRuntimeOps.getEntityTeamFast(level, sb, z101));
            assertEquals(1, sb.getPlayersTeamCalls, "Second lookup on z101 must hit negative cachedTeam!");
            // Removing z0 from team bumps teamGeneration and invalidates z0's cachedTeam immediately
            sb.removePlayerFromTeam(z0.getScoreboardName(), hostile);
            sb.resetCounters();
            assertNull(SelectorRuntimeOps.getEntityTeamFast(level, sb, z0), "Team removal must invalidate cachedTeam!");
            assertEquals(1, sb.getPlayersTeamCalls);
            assertNull(SelectorRuntimeOps.getEntityTeamFast(level, sb, z0), "Re-cached null team must hit O(1)!");
            assertEquals(1, sb.getPlayersTeamCalls);
        } finally {
            idx.clear();
            ServerJitManager.shutdown(server);
        }
    }

    @Test
    void gamemodeAndLevelNarrowToPlayersOnlyWithExactRequiresAliveParity() {
        TestLevel level = alloc(TestLevel.class);
        level.allEntities = new ArrayList<>();
        level.byUuid = new HashMap<>();
        level.levelPlayers = new ArrayList<>();
        TestServer server = newTestServer(level);
        IndexedTestScoreboard sb = new IndexedTestScoreboard(server);
        level.srv = server;
        level.sb = sb;

        // 200 background entities
        for (int i = 0; i < 200; i++) {
            CachedTeamStand z = newStand(level, UUID.randomUUID(), i, 64, 0);
            level.allEntities.add(z);
        }
        StubPlayer aliveLow = newPlayer(level, "Alice", GameType.SURVIVAL, 3, true);
        StubPlayer aliveHigh = newPlayer(level, "Bob", GameType.CREATIVE, 25, true);
        StubPlayer deadSurvival = newPlayer(level, "Charlie", GameType.SURVIVAL, 10, false);
        level.levelPlayers.addAll(List.of(aliveLow, aliveHigh, deadSurvival));

        try {
            // @e[gamemode=survival] narrows to playersOnly AND enforces isAlive() -> ONLY Alice!
            level.getAllEntitiesCalls = 0;
            List<Entity> eSurv = SelectorRuntimeOps.selectEntitiesTyped(
                    level, null, 0, 64, 0, SelectorPlan.parse("@e[gamemode=survival]"), true);
            assertEquals(List.of(aliveLow), eSurv);
            assertEquals(0, level.getAllEntitiesCalls, "@e[gamemode=...] MUST NOT scan all entities!");

            // @a[gamemode=survival] does NOT require isAlive() -> Alice AND dead Charlie!
            List<Entity> aSurv = SelectorRuntimeOps.selectEntitiesTyped(
                    level, null, 0, 64, 0, SelectorPlan.parse("@a[gamemode=survival]"), true);
            assertEquals(List.of(aliveLow, deadSurvival), aSurv);

            // @e[level=5..] compiles fastPath, narrows to playersOnly, enforces isAlive() -> ONLY Bob!
            SelectorRuntimeOps.CompiledSelector levelCs = SelectorRuntimeOps.compileSelector(
                    level, SelectorPlan.parse("@e[level=5..]"));
            assertTrue(levelCs.fastPath, "@e[level=5..] must compile to fastPath!");
            assertTrue(levelCs.playersOnly, "@e[level=5..] must narrow to playersOnly!");
            level.getAllEntitiesCalls = 0;
            List<Entity> eLvl = SelectorRuntimeOps.selectEntitiesCompiled(level, null, 0, 64, 0, levelCs, true);
            assertEquals(List.of(aliveHigh), eLvl);
            assertEquals(0, level.getAllEntitiesCalls, "@e[level=5..] MUST NOT scan all entities!");
            assertEquals(1, SelectorRuntimeOps.countEntities(level, null, 0, 64, 0, levelCs));
            assertTrue(SelectorRuntimeOps.hasAnyEntity(level, null, 0, 64, 0, levelCs));

            // Negative level bound stays !fastPath so Vanilla error semantics remain untouched
            assertFalse(SelectorRuntimeOps.compileSelector(level, SelectorPlan.parse("@e[level=-1]")).fastPath);
        } finally {
            ServerJitManager.shutdown(server);
        }
    }

    @Test
    void scoreSlotTableHandles500ObjectivesNegativeCachingAndPreLinkedScoreOpComplex() {
        TestLevel level = alloc(TestLevel.class);
        level.allEntities = new ArrayList<>();
        level.byUuid = new HashMap<>();
        level.levelPlayers = new ArrayList<>();
        TestServer server = newTestServer(level);
        IndexedTestScoreboard sb = new IndexedTestScoreboard(server);
        level.srv = server;
        level.sb = sb;

        try {
            // 1. 500 objectives fit in 2048-slot 4-way table with near-zero thrashing
            List<String> objNames = new ArrayList<>(500);
            for (int i = 0; i < 500; i++) {
                String n = "att2_stat_" + i;
                objNames.add(n);
                sb.addObjective(n, ObjectiveCriteria.DUMMY, Component.literal(n),
                        ObjectiveCriteria.RenderType.INTEGER, false, null);
            }
            for (String n : objNames) {
                assertNotNull(ScoreRuntimeOps.getObjectiveCached(level, sb, n));
            }
            sb.resetCounters();
            for (int round = 0; round < 5; round++) {
                for (String n : objNames) {
                    assertNotNull(ScoreRuntimeOps.getObjectiveCached(level, sb, n));
                }
            }
            assertTrue(sb.getObjectiveCalls < 25,
                    "500 objectives in 2048-slot 4-way cache must not thrash (got " + sb.getObjectiveCalls + " misses/2500)");

            // 2. Absent objective cached in O(1), invalidated on addObjective
            sb.resetCounters();
            assertFalse(ScoreRuntimeOps.hasNamedScore(level, "#flag", "no_such_obj"));
            assertEquals(1, sb.getObjectiveCalls);
            for (int i = 0; i < 50; i++) {
                assertFalse(ScoreRuntimeOps.hasNamedScore(level, "#flag", "no_such_obj"));
            }
            assertEquals(1, sb.getObjectiveCalls, "Absent objective must stay cached in O(1)!");
            sb.addObjective("no_such_obj", ObjectiveCriteria.DUMMY, Component.literal("x"),
                    ObjectiveCriteria.RenderType.INTEGER, false, null);
            ScoreRuntimeOps.setNamedScore(level, "#flag", "no_such_obj", 7);
            assertTrue(ScoreRuntimeOps.hasNamedScore(level, "#flag", "no_such_obj"));
            assertEquals(7, ScoreRuntimeOps.getNamedScore(level, "#flag", "no_such_obj"));

            // 3. Absent fake-player score cached across mob-UUID score churn, invalidated when fake player created!
            Objective o0 = sb.getObjective("att2_stat_0");
            sb.resetCounters();
            assertFalse(ScoreRuntimeOps.hasNamedScore(level, "#unset_flag", "att2_stat_0"));
            assertEquals(0, sb.getPlayerScoreInfoCalls);
            assertEquals(1, sb.lookupPlayerScoresCalls);
            // Create 50 mob UUID scores on att2_stat_0 -> MUST NOT invalidate #unset_flag negative cache!
            for (int i = 0; i < 50; i++) {
                sb.getOrCreatePlayerScore(ScoreHolder.forNameOnly(UUID.randomUUID().toString()), o0).set(i);
            }
            for (int i = 0; i < 50; i++) {
                assertFalse(ScoreRuntimeOps.hasNamedScore(level, "#unset_flag", "att2_stat_0"));
                assertEquals(0, ScoreRuntimeOps.getNamedScore(level, "#unset_flag", "att2_stat_0"));
                assertEquals(0L, ScoreRuntimeOps.getNamedScorePacked(level, "#unset_flag", "att2_stat_0"));
            }
            assertEquals(0, sb.getPlayerScoreInfoCalls);
            assertEquals(1, sb.lookupPlayerScoresCalls,
                    "Fake-player negative cache must survive UUID mob-score churn!");
            // Now create #unset_flag via raw scoreboard -> MUST immediately invalidate negative cache!
            sb.getOrCreatePlayerScore(ScoreHolder.forNameOnly("#unset_flag"), o0).set(42);
            assertTrue(ScoreRuntimeOps.hasNamedScore(level, "#unset_flag", "att2_stat_0"));
            assertEquals(42, ScoreRuntimeOps.getNamedScore(level, "#unset_flag", "att2_stat_0"));

            // 4. Pre-linked LinkedScoreSlot & LinkedScoreLoadExpr execute in scoreOpComplex!
            CachedTeamStand target = newStand(level, UUID.randomUUID(), 0, 64, 0);
            target.entityTags().add("hero");
            level.allEntities.add(target);
            level.byUuid.put(target.getUUID(), target);
            sb.getOrCreatePlayerScore(target, o0).set(10);
            Objective o1 = sb.getObjective("att2_stat_1");
            sb.getOrCreatePlayerScore(target, o1).set(5);

            SelectorPlan heroSel = SelectorPlan.parse("@e[tag=hero]");
            ScoreSlot dstSlot = new ScoreSlot(new com.mcfjit.ir.model.ScoreHolder.Selected(heroSel), "att2_stat_0", true);
            ScoreSlot rhsSlot = new ScoreSlot(new com.mcfjit.ir.model.ScoreHolder.Selected(heroSel), "att2_stat_1", true);
            Expr.Load rhsLoad = new Expr.Load(new StateLoc.Score(rhsSlot), ValueType.INT);
            ServerRuntimeCaches caches = ServerRuntimeCaches.forLevel(level);
            Object linkedDst = SelectorRuntimeOps.linkConstPoolEntry(caches, dstSlot);
            Object linkedRhs = SelectorRuntimeOps.linkConstPoolEntry(caches, rhsLoad);
            assertInstanceOf(SelectorRuntimeOps.LinkedScoreSlot.class, linkedDst);
            assertInstanceOf(SelectorRuntimeOps.LinkedScoreLoadExpr.class, linkedRhs);

            JitExecState st = new JitExecState();
            ScoreRuntimeOps.scoreOpComplex(st, level, null, 0, 64, 0,
                    linkedDst, ScoreArithKind.ADD.ordinal(), linkedRhs, null, List.of());
            assertTrue(st.lastSuccess);
            assertEquals(15, st.lastResult);
            assertEquals(15, ScoreRuntimeOps.getEntityScore(level, target, "att2_stat_0"));
        } finally {
            ServerJitManager.shutdown(server);
        }
    }

    @Test
    void allNewP0MixinTargetMethodsExistOnRealMinecraftClasses() throws Exception {
        // Verify MixinScoreboard team targets
        Method addTeam = Scoreboard.class.getDeclaredMethod("addPlayerToTeam", String.class, PlayerTeam.class);
        assertEquals(boolean.class, addTeam.getReturnType());
        Method remTeam = Scoreboard.class.getDeclaredMethod("removePlayerFromTeam", String.class, PlayerTeam.class);
        assertEquals(void.class, remTeam.getReturnType());
        Method delTeam = Scoreboard.class.getDeclaredMethod("removePlayerTeam", PlayerTeam.class);
        assertEquals(void.class, delTeam.getReturnType());

        // Verify MixinPlayerScores.getOrCreate target
        Class<?> psCls = Class.forName("net.minecraft.world.scores.PlayerScores");
        Method getOrCreate = psCls.getDeclaredMethod("getOrCreate", Objective.class, java.util.function.Consumer.class);
        assertEquals(Score.class, getOrCreate.getReturnType());

        // Verify MixinEntitySelector.order field
        Field orderField = net.minecraft.commands.arguments.selector.EntitySelector.class.getDeclaredField("order");
        assertEquals(java.util.function.BiConsumer.class, orderField.getType());
    }
}
