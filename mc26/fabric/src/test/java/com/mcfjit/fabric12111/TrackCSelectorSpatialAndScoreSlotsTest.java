package com.mcfjit.fabric12111;

import com.mcfjit.ir.model.CompareOp;
import com.mcfjit.ir.model.ScoreRange;
import com.mcfjit.ir.model.SelectorPlan;
import com.mcfjit.jit.abi.JitExecState;
import com.mcfjit.jit.abi.NamedScoreRef;
import com.mcfjit.jit.abi.ObjectiveRef;
import com.mcfjit.jit.abi.RuntimeBridgeContract;
import com.mcfjit.runtime.HolderBucketIndex;
import com.mcfjit.turbo.api.DirectSpatialEntityAccess;
import com.mcfjit.turbo.entity.IndexedServerLevel;
import com.mcfjit.turbo.entity.ObservingTagSet;
import com.mcfjit.turbo.entity.ServerLevelEntityIndex;
import it.unimi.dsi.fastutil.objects.Reference2ObjectOpenHashMap;
import net.minecraft.SharedConstants;
import net.minecraft.core.SectionPos;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.numbers.NumberFormat;
import net.minecraft.network.syncher.EntityDataAccessor;
import net.minecraft.network.syncher.SynchedEntityData;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.ServerScoreboard;
import net.minecraft.server.dedicated.DedicatedServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.AbortableIterationConsumer;
import net.minecraft.world.entity.Display;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
//? if >=26.3 {
import net.minecraft.world.entity.EntityTypes;
//? }
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Marker;
import net.minecraft.world.entity.boss.enderdragon.EnderDragonPart;
import net.minecraft.world.entity.decoration.ArmorStand;
import net.minecraft.world.level.entity.EntityLookup;
import net.minecraft.world.level.entity.EntitySection;
import net.minecraft.world.level.entity.EntitySectionStorage;
import net.minecraft.world.level.entity.EntityTypeTest;
import net.minecraft.world.level.entity.LevelEntityGetter;
import net.minecraft.world.level.entity.LevelEntityGetterAdapter;
import net.minecraft.world.level.entity.PersistentEntitySectionManager;
import net.minecraft.world.level.entity.Visibility;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.scores.Objective;
import net.minecraft.world.scores.ReadOnlyScoreInfo;
import net.minecraft.world.scores.Score;
import net.minecraft.world.scores.ScoreAccess;
import net.minecraft.world.scores.ScoreHolder;
import net.minecraft.world.scores.Scoreboard;
import net.minecraft.world.scores.criteria.ObjectiveCriteria;
import org.jetbrains.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.spongepowered.asm.mixin.Mixin;
import sun.misc.Unsafe;

import java.io.InputStream;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.function.Predicate;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Comprehensive unit &amp; parity tests for Track C across all 4 parts on MC 26.x.
 */
class TrackCSelectorSpatialAndScoreSlotsTest {

    private static Unsafe UNSAFE;
    private static EntityDataAccessor<Float> DATA_HEALTH_ID;
    private static int nextEntityId = 90_000;
    private final List<MinecraftServer> serversToClean = new ArrayList<>();

    @BeforeAll
    @SuppressWarnings("unchecked")
    static void init() throws Exception {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        Field uf = Unsafe.class.getDeclaredField("theUnsafe");
        uf.setAccessible(true);
        UNSAFE = (Unsafe) uf.get(null);
        Field hf = LivingEntity.class.getDeclaredField("DATA_HEALTH_ID");
        hf.setAccessible(true);
        DATA_HEALTH_ID = (EntityDataAccessor<Float>) hf.get(null);
    }

    @AfterEach
    void cleanup() {
        for (MinecraftServer s : serversToClean) {
            ServerJitManager.shutdown(s);
        }
        serversToClean.clear();
        ServerJitManager.shutdown(null);
        ServerRuntimeCaches.clearHeadlessCaches();
    }

    private static EntityType<?> markerType() {
        //? if >=26.3 {
        return EntityTypes.MARKER;
        //? } else {
        //return EntityType.MARKER;
        //? }
    }

    private static EntityType<?> itemDisplayType() {
        //? if >=26.3 {
        return EntityTypes.ITEM_DISPLAY;
        //? } else {
        //return EntityType.ITEM_DISPLAY;
        //? }
    }

    private static EntityType<?> zombieType() {
        //? if >=26.3 {
        return EntityTypes.ZOMBIE;
        //? } else {
        //return EntityType.ZOMBIE;
        //? }
    }

    @SuppressWarnings("unchecked")
    private static <T> T alloc(Class<T> cls) {
        try {
            return (T) UNSAFE.allocateInstance(cls);
        } catch (InstantiationException e) {
            throw new RuntimeException(e);
        }
    }

    private static void setField(Object target, Class<?> declaring, String name, Object value) {
        try {
            Field f = declaring.getDeclaredField(name);
            f.setAccessible(true);
            f.set(target, value);
        } catch (ReflectiveOperationException e) {
            throw new RuntimeException("Failed setting " + declaring.getSimpleName() + "." + name, e);
        }
    }

    private static void initHealthData(LivingEntity entity, float health) {
        SynchedEntityData data = alloc(SynchedEntityData.class);
        SynchedEntityData.DataItem<?>[] arr = new SynchedEntityData.DataItem<?>[DATA_HEALTH_ID.id() + 1];
        arr[DATA_HEALTH_ID.id()] = new SynchedEntityData.DataItem<>(DATA_HEALTH_ID, health);
        setField(data, SynchedEntityData.class, "itemsById", arr);
        setField(entity, Entity.class, "entityData", data);
    }

    private static final class CustomIsAliveMarker extends Marker {
        boolean customAlive = true;
        CustomIsAliveMarker() { super(null, null); }
        @Override public boolean isAlive() { return customAlive; }
    }

    private static final class CustomHealthStand extends ArmorStand {
        float customHp = 10.0F;
        CustomHealthStand() { super(null, null); }
        @Override public float getHealth() { return customHp; }
    }

    private static final class TestTrackableObjective extends Objective implements TrackableObjective {
        private long nonUuidInsertEpoch = 1L;

        TestTrackableObjective(Scoreboard board, String name, ObjectiveCriteria criteria) {
            super(board, name, criteria, Component.literal(name), ObjectiveCriteria.RenderType.INTEGER, false, null);
        }

        @Override public long mcfjit$getNonUuidInsertEpoch() { return nonUuidInsertEpoch; }
        @Override public void mcfjit$bumpNonUuidInsertEpoch() { nonUuidInsertEpoch++; }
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
        @Override public void mcfjit$setOwner(Scoreboard o) { owner = o; }
        @Override public String mcfjit$getHolderName() { return holderName; }
        @Override public UUID mcfjit$getParsedUuid() { return parsedUuid; }
        @Override public void mcfjit$setHolderIdentity(Scoreboard o, String h, UUID u) {
            owner = o; holderName = h; parsedUuid = u;
        }
    }

    private static final class CountingScoreboard extends ServerScoreboard
            implements CachedServerScoreboard, ShadowSpillScoreboardAccess {
        final Map<String, Objective> objectivesByName = new HashMap<>();
        final Map<String, TestTrackablePlayerScores> playerScores = new HashMap<>();
        final Reference2ObjectOpenHashMap<Objective, HolderBucketIndex> byObj = new Reference2ObjectOpenHashMap<>();
        long objGen = 1L;
        long newHolderEpoch = ScoreRuntimeOps.nextInitialHolderEpoch();
        long nonUuidInsertEpoch = ScoreRuntimeOps.nextInitialHolderEpoch();
        long teamGen = ScoreRuntimeOps.nextInitialHolderEpoch();
        int getObjectiveCalls;
        int getPlayerScoreInfoCalls;
        @Nullable JitExecState activeSpillState;

        CountingScoreboard() { super(null); }

        TestTrackableObjective createObj(String name, ObjectiveCriteria criteria) {
            TestTrackableObjective obj = new TestTrackableObjective(this, name, criteria);
            objectivesByName.put(name, obj);
            objGen++;
            return obj;
        }

        void deleteObj(Objective obj) {
            objectivesByName.remove(obj.getName());
            for (TestTrackablePlayerScores ps : playerScores.values()) {
                Score removed = ps.scores.remove(obj);
                if (removed instanceof TrackableScore ts) ts.mcfjit$markRemoved();
            }
            byObj.remove(obj);
            objGen++;
        }

        @Override
        public @Nullable Objective getObjective(@Nullable String name) {
            getObjectiveCalls++;
            return name == null ? null : objectivesByName.get(name);
        }

        @Override
        public @Nullable ReadOnlyScoreInfo getPlayerScoreInfo(ScoreHolder holder, Objective objective) {
            getPlayerScoreInfoCalls++;
            TestTrackablePlayerScores ps = playerScores.get(holder.getScoreboardName());
            return ps == null ? null : ps.scores.get(objective);
        }

        @Override
        public ScoreAccess getOrCreatePlayerScore(ScoreHolder holder, Objective objective, boolean forceWritable) {
            if (objective.getCriteria().isReadOnly() && !forceWritable) {
                throw new IllegalStateException("Cannot modify read-only score");
            }
            String name = holder.getScoreboardName();
            TestTrackablePlayerScores ps = playerScores.get(name);
            if (ps == null) {
                ps = new TestTrackablePlayerScores(this, name);
                playerScores.put(name, ps);
                newHolderEpoch++;
            }
            Score sc = ps.scores.get(objective);
            if (sc == null) {
                TestTrackableScore ts = new TestTrackableScore();
                if (objective.getCriteria() == ObjectiveCriteria.TRIGGER) {
                    ts.setLocked(true);
                }
                ps.scores.put(objective, ts);
                sc = ts;
                mcfjit$onScoreAdded(name, ps.parsedUuid, objective);
            }
            final Score target = sc;
            return new ScoreAccess() {
                @Override public int get() { return target.value(); }
                @Override public void set(int v) { target.value(v); }
                @Override public boolean locked() { return target.isLocked(); }
                @Override public void unlock() { target.setLocked(false); }
                @Override public void lock() { target.setLocked(true); }
                @Override public @Nullable Component display() { return target.display(); }
                @Override public void display(@Nullable Component c) { target.display(c); }
                @Override public void numberFormatOverride(@Nullable NumberFormat nf) { target.numberFormat(nf); }
            };
        }

        @Override
        public void resetSinglePlayerScore(ScoreHolder holder, Objective objective) {
            TestTrackablePlayerScores ps = playerScores.get(holder.getScoreboardName());
            if (ps != null) {
                Score removed = ps.scores.remove(objective);
                if (removed instanceof TrackableScore ts) ts.mcfjit$markRemoved();
                mcfjit$onScoreRemoved(holder.getScoreboardName(), ps.parsedUuid, objective);
                if (ps.scores.isEmpty()) {
                    ps.mcfjit$markDetached();
                    playerScores.remove(holder.getScoreboardName());
                }
            }
        }

        @Override public @Nullable JitExecState mcfjit$getActiveSpillState() { return activeSpillState; }
        @Override public void mcfjit$setActiveSpillState(@Nullable JitExecState s) { activeSpillState = s; }
        @Override public long mcfjit$getGeneration() { return objGen; }
        @Override public boolean mcfjit$isTracked(Objective objective) { return false; }
        @Override public void mcfjit$markDirty() {}
        @Override public void mcfjit$notifyScoreChanged(ScoreHolder h, Objective o, Score s) {}
        @Override public Map<String, ?> mcfjit$getPlayerScoresMap() { return playerScores; }
        @Override public TrackablePlayerScores mcfjit$lookupPlayerScores(String h) { return playerScores.get(h); }
        @Override public long mcfjit$getNewHolderEpoch() { return newHolderEpoch; }
        @Override public void mcfjit$bumpNewHolderEpoch() { newHolderEpoch++; }
        @Override public long mcfjit$getNonUuidScoreInsertEpoch() { return nonUuidInsertEpoch; }
        @Override public void mcfjit$bumpNonUuidScoreInsertEpoch() { nonUuidInsertEpoch++; }
        @Override public long mcfjit$getTeamGeneration() { return teamGen; }
        @Override public void mcfjit$bumpTeamGeneration() { teamGen++; }
        @Override public void mcfjit$onScoreAdded(String holderName, UUID parsedUuid, Objective objective) {
            HolderBucketIndex b = byObj.computeIfAbsent(objective, k -> new HolderBucketIndex());
            if (b.add(holderName, parsedUuid) && parsedUuid == null) {
                nonUuidInsertEpoch++;
                if (objective instanceof TrackableObjective to) {
                    to.mcfjit$bumpNonUuidInsertEpoch();
                }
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
        @Override public HolderBucketIndex mcfjit$getTeamMemberIndex(net.minecraft.world.scores.PlayerTeam team) {
            return HolderBucketIndex.EMPTY;
        }
    }

    private static final class StubTurboServer extends DedicatedServer {
        List<ServerLevel> levels;
        ServerScoreboard scoreboard;

        StubTurboServer() {
            //? if >=26.3 {
            super(null, null, null, null, null, null, null, null, null, null);
            //? } else {
            //super(null, null, null, null, null, null, null, null);
            //? }
        }

        @Override public Iterable<ServerLevel> getAllLevels() { return levels; }
        @Override public ServerScoreboard getScoreboard() { return scoreboard; }
    }

    private static final class RealSectionTestLevel extends ServerLevel implements IndexedServerLevel {
        StubTurboServer stubServer;
        ServerScoreboard scoreboard;
        ServerLevelEntityIndex entityIndex;
        EntitySectionStorage<Entity> sectionStorage;
        EntityLookup<Entity> visibleEntities;
        LevelEntityGetter<Entity> vanillaGetter;
        LevelEntityGetter<Entity> exposedGetter;
        PersistentEntitySectionManager<Entity> entityMgr;
        List<Entity> allEntities;
        int vanillaGetEntitiesCalls;

        RealSectionTestLevel() {
            //? if >=26.4 {
            super(null, null, null, null, null, null, null, false);
            //? } else {
            //super(null, null, null, null, null, null, false, 0L, null, false);
            //? }
        }

        @Override public MinecraftServer getServer() { return stubServer; }
        @Override public ServerScoreboard getScoreboard() { return scoreboard; }
        @Override public List<ServerPlayer> players() { return List.of(); }
        @Override public Iterable<Entity> getAllEntities() { return allEntities; }
        @Override public Collection<EnderDragonPart> dragonParts() { return List.of(); }
        @Override public ServerLevelEntityIndex dpturbo$getEntityIndex() { return entityIndex; }
        @Override public PersistentEntitySectionManager<Entity> dpturbo$getEntityManager() { return entityMgr; }
        @Override public LevelEntityGetter<Entity> dpturbo$getLevelEntityGetter() { return exposedGetter; }

        @Override
        public <T extends Entity> void getEntities(
                EntityTypeTest<Entity, T> typeTest,
                AABB aabb,
                Predicate<? super T> pred,
                List<? super T> out,
                int limit
        ) {
            vanillaGetEntitiesCalls++;
            vanillaGetter.get(typeTest, aabb, entity -> {
                if (pred.test(entity)) {
                    out.add(entity);
                    if (out.size() >= limit) {
                        //? if >=26.3 {
                        return net.minecraft.util.Continuation.ABORT;
                        //? } else {
                        //return AbortableIterationConsumer.Continuation.ABORT;
                        //? }
                    }
                }
                //? if >=26.3 {
                return net.minecraft.util.Continuation.CONTINUE;
                //? } else {
                //return AbortableIterationConsumer.Continuation.CONTINUE;
                //? }
            });
        }
    }

    private StubTurboServer newServer(CountingScoreboard sb) {
        StubTurboServer s = alloc(StubTurboServer.class);
        s.levels = new ArrayList<>();
        s.scoreboard = sb;
        serversToClean.add(s);
        return s;
    }

    @SuppressWarnings("unchecked")
    private RealSectionTestLevel newRealSectionLevel(StubTurboServer server, CountingScoreboard sb, boolean wireDirect) {
        RealSectionTestLevel level = alloc(RealSectionTestLevel.class);
        level.stubServer = server;
        level.scoreboard = sb;
        level.entityIndex = new ServerLevelEntityIndex();
        level.allEntities = new ArrayList<>();
        level.sectionStorage = new EntitySectionStorage<>(Entity.class, k -> Visibility.TICKING);
        level.visibleEntities = new EntityLookup<>();
        level.vanillaGetter = new LevelEntityGetterAdapter<>(level.visibleEntities, level.sectionStorage);
        PersistentEntitySectionManager<Entity> mgr = alloc(PersistentEntitySectionManager.class);
        setField(mgr, PersistentEntitySectionManager.class, "visibleEntityStorage", level.visibleEntities);
        setField(mgr, PersistentEntitySectionManager.class, "sectionStorage", level.sectionStorage);
        setField(mgr, PersistentEntitySectionManager.class, "entityGetter", level.vanillaGetter);
        level.entityMgr = wireDirect ? mgr : null;
        level.exposedGetter = wireDirect ? level.vanillaGetter : null;
        server.levels.add(level);
        return level;
    }

    private static Entity spawnMarker(
            RealSectionTestLevel level,
            double x, double y, double z,
            boolean useObservingTags,
            boolean addToIndex,
            Visibility sectionVis,
            String... tags
    ) {
        Marker m = alloc(Marker.class);
        int id = nextEntityId++;
        UUID uuid = new UUID(0x7C01L, id);
        setField(m, Entity.class, "id", id);
        setField(m, Entity.class, "uuid", uuid);
        setField(m, Entity.class, "stringUUID", uuid.toString());
        setField(m, Entity.class, "type", markerType());
        setField(m, Entity.class, "level", level);
        setField(m, Entity.class, "position", new Vec3(x, y, z));
        setField(m, Entity.class, "bb", new AABB(x, y, z, x, y, z));
        if (useObservingTags) {
            ObservingTagSet obs = new ObservingTagSet(m, new LinkedHashSet<>(Arrays.asList(tags)));
            setField(m, Entity.class, "tags", obs);
        } else {
            setField(m, Entity.class, "tags", new LinkedHashSet<>(Arrays.asList(tags)));
        }
        long secKey = SectionPos.asLong(
                SectionPos.posToSectionCoord(x),
                SectionPos.posToSectionCoord(y),
                SectionPos.posToSectionCoord(z));
        EntitySection<Entity> sec = level.sectionStorage.getOrCreateSection(secKey);
        sec.updateChunkStatus(sectionVis);
        sec.add(m);
        if (sectionVis.isAccessible()) {
            level.visibleEntities.add(m);
            level.allEntities.add(m);
            if (addToIndex) {
                level.entityIndex.onEntityAdded(m);
            }
        }
        return m;
    }

    @Test
    void part1_fastIsAliveMatchesVanillaAcrossNonLivingLivingRemovedAndCustomOverrides() {
        assertNotNull(SelectorRuntimeOps.IS_ALIVE_METHOD_NAME);
        assertNotNull(SelectorRuntimeOps.GET_HEALTH_METHOD_NAME);

        assertEquals(SelectorRuntimeOps.ALIVE_KIND_ENTITY, SelectorRuntimeOps.classifyAliveKind(Marker.class));
        assertEquals(SelectorRuntimeOps.ALIVE_KIND_ENTITY, SelectorRuntimeOps.classifyAliveKind(Display.ItemDisplay.class));
        assertEquals(SelectorRuntimeOps.ALIVE_KIND_LIVING, SelectorRuntimeOps.classifyAliveKind(ArmorStand.class));
        assertEquals(SelectorRuntimeOps.ALIVE_KIND_LIVING, SelectorRuntimeOps.classifyAliveKind(LivingEntity.class));
        assertEquals(SelectorRuntimeOps.ALIVE_KIND_CUSTOM, SelectorRuntimeOps.classifyAliveKind(CustomIsAliveMarker.class));
        assertEquals(SelectorRuntimeOps.ALIVE_KIND_CUSTOM, SelectorRuntimeOps.classifyAliveKind(CustomHealthStand.class));
        assertEquals(Marker.class, SelectorRuntimeOps.resolveKnownNonLivingClass(markerType()));
        assertEquals(Display.ItemDisplay.class, SelectorRuntimeOps.resolveKnownNonLivingClass(itemDisplayType()));
        assertNull(SelectorRuntimeOps.resolveKnownNonLivingClass(zombieType()));

        Marker m = alloc(Marker.class);
        assertTrue(m.isAlive());
        assertTrue(SelectorRuntimeOps.fastIsAlive(m));
        assertTrue(SelectorRuntimeOps.fastIsAlive(m, Marker.class));
        setField(m, Entity.class, "removalReason", Entity.RemovalReason.DISCARDED);
        assertFalse(m.isAlive());
        assertFalse(SelectorRuntimeOps.fastIsAlive(m));
        assertFalse(SelectorRuntimeOps.fastIsAlive(m, Marker.class));

        ArmorStand stand = alloc(ArmorStand.class);
        initHealthData(stand, 20.0F);
        assertTrue(stand.isAlive());
        assertTrue(SelectorRuntimeOps.fastIsAlive(stand));
        initHealthData(stand, 0.0F);
        assertFalse(stand.isAlive());
        assertFalse(SelectorRuntimeOps.fastIsAlive(stand));
        initHealthData(stand, 20.0F);
        setField(stand, Entity.class, "removalReason", Entity.RemovalReason.DISCARDED);
        assertFalse(SelectorRuntimeOps.fastIsAlive(stand));

        CustomIsAliveMarker custom = alloc(CustomIsAliveMarker.class);
        custom.customAlive = false;
        assertFalse(SelectorRuntimeOps.fastIsAlive(custom));
        assertFalse(SelectorRuntimeOps.fastIsAlive(custom, Marker.class));
        setField(custom, Entity.class, "removalReason", Entity.RemovalReason.DISCARDED);
        custom.customAlive = true;
        assertTrue(SelectorRuntimeOps.fastIsAlive(custom));
        assertTrue(SelectorRuntimeOps.fastIsAlive(custom, Marker.class));

        CustomHealthStand customStand = alloc(CustomHealthStand.class);
        customStand.customHp = 5.0F;
        assertTrue(SelectorRuntimeOps.fastIsAlive(customStand));
        customStand.customHp = 0.0F;
        assertFalse(SelectorRuntimeOps.fastIsAlive(customStand));
    }

    @Test
    void part2_directSpatialSectionIterationMatchesVanillaAndFallsBackUnderMoonrise() {
        CountingScoreboard sb = new CountingScoreboard();
        StubTurboServer server = newServer(sb);
        RealSectionTestLevel level = newRealSectionLevel(server, sb, true);

        level.sectionStorage.getOrCreateSection(SectionPos.asLong(0, 0, 0)).updateChunkStatus(Visibility.TICKING);
        Entity eNegAll = spawnMarker(level, -5, -3, -4, true, false, Visibility.TICKING, "ChestMarker");
        Entity ePosAll = spawnMarker(level, 5, 3, 4, true, false, Visibility.TRACKED, "ChestMarker");
        Entity eNegZ = spawnMarker(level, 2, 1, -8, true, false, Visibility.TICKING, "ChestMarker");
        Entity eNegY = spawnMarker(level, 2, -9, 1, false, false, Visibility.TICKING, "ChestMarker");
        Entity eExactEdge = spawnMarker(level, 10, 0, 0, true, false, Visibility.TICKING, "ChestMarker");
        Entity eExcludedTag = spawnMarker(level, 1, 0, 0, true, false, Visibility.TICKING, "ChestMarker", "Select");
        Entity eRemoved = spawnMarker(level, 0.5, 0, 0, true, false, Visibility.TICKING, "ChestMarker");
        setField(eRemoved, Entity.class, "removalReason", Entity.RemovalReason.DISCARDED);
        Entity eOutside = spawnMarker(level, 10.5, 0, 0, true, false, Visibility.TICKING, "ChestMarker");
        Entity eHidden = spawnMarker(level, 0, 0, 0, true, false, Visibility.HIDDEN, "ChestMarker");
        assertNotNull(eHidden);
        assertFalse(level.entityIndex.isActive());

        String[] selectors = {
                "@e[distance=..10,type=marker,tag=ChestMarker,tag=!Select]",
                "@e[distance=..10,type=marker,tag=ChestMarker,tag=!Select,sort=nearest,limit=3]",
                "@e[distance=..10,type=marker,tag=ChestMarker,tag=!Select,sort=furthest,limit=3]",
                "@e[distance=..10,type=marker,tag=ChestMarker,tag=!Select,sort=arbitrary,limit=2]",
                "@e[dx=10,dy=6,dz=10,x=-5,y=-3,z=-5,type=marker,tag=ChestMarker,tag=!Select]",
                "@e[distance=..10,type=marker,tag=ChestMarker,tag=!Select,sort=nearest,limit=1]",
                "@e[distance=..10,type=marker,tag=ChestMarker,tag=!Select,sort=furthest,limit=1]"
        };

        for (String selStr : selectors) {
            SelectorPlan plan = SelectorPlan.parse(selStr);
            SelectorRuntimeOps.CompiledSelector cs = SelectorRuntimeOps.compileSelector(level, plan);

            level.exposedGetter = level.vanillaGetter;
            level.vanillaGetEntitiesCalls = 0;
            assertTrue(DirectSpatialEntityAccess.isDirectAccessAvailable(level));
            List<Entity> directList = SelectorRuntimeOps.selectEntitiesCompiled(level, null, 0, 0, 0, cs, true);
            int directCount = SelectorRuntimeOps.countEntities(level, null, 0, 0, 0, cs);
            boolean directAny = SelectorRuntimeOps.hasAnyEntity(level, null, 0, 0, 0, cs);
            Entity directSingle = SelectorRuntimeOps.selectSingleEntity(level, null, 0, 0, 0, cs);
            assertEquals(0, level.vanillaGetEntitiesCalls, "Direct spatial path must bypass getEntities for " + selStr);

            level.exposedGetter = new LevelEntityGetterAdapter<>(new EntityLookup<>(), level.sectionStorage);
            level.vanillaGetEntitiesCalls = 0;
            assertFalse(DirectSpatialEntityAccess.isDirectAccessAvailable(level));
            List<Entity> vanillaList = SelectorRuntimeOps.selectEntitiesCompiled(level, null, 0, 0, 0, cs, true);
            int vanillaCount = SelectorRuntimeOps.countEntities(level, null, 0, 0, 0, cs);
            boolean vanillaAny = SelectorRuntimeOps.hasAnyEntity(level, null, 0, 0, 0, cs);
            Entity vanillaSingle = SelectorRuntimeOps.selectSingleEntity(level, null, 0, 0, 0, cs);
            assertTrue(level.vanillaGetEntitiesCalls >= 4);

            assertEquals(vanillaList, directList, "List mismatch for " + selStr);
            assertEquals(vanillaCount, directCount, "Count mismatch for " + selStr);
            assertEquals(vanillaAny, directAny, "hasAny mismatch for " + selStr);
            assertSame(vanillaSingle, directSingle, "Single mismatch for " + selStr);
            assertFalse(directList.contains(eHidden));
            assertFalse(directList.contains(eRemoved));
            assertFalse(directList.contains(eExcludedTag));
            assertFalse(directList.contains(eOutside));
        }
        assertTrue(eNegAll != null && ePosAll != null && eNegZ != null && eNegY != null && eExactEdge != null);
    }

    @Test
    void part3_levelBindingInvalidationAndTopKNearestFurthestWithTrackingOrderTieBreak() {
        CountingScoreboard sb = new CountingScoreboard();
        StubTurboServer server = newServer(sb);
        RealSectionTestLevel level = newRealSectionLevel(server, sb, true);

        List<Entity> allMarkers = new ArrayList<>();
        List<Entity> expectedPool = new ArrayList<>();
        for (int i = 0; i < 180; i++) {
            double dist = (i % 15) * 6.0;
            boolean selectExcluded = (i % 7 == 0);
            String[] initTags = selectExcluded ? new String[]{"Select"} : new String[0];
            Entity m = spawnMarker(level, dist, 64, 0, true, true, Visibility.TICKING, initTags);
            allMarkers.add(m);
            if (!selectExcluded && dist <= 80.0) {
                expectedPool.add(m);
            }
        }
        for (int i = allMarkers.size() - 1; i >= 0; i--) {
            Entity m = allMarkers.get(i);
            m.entityTags().add("ChestMarker");
            level.entityIndex.onTagAdded(m, "ChestMarker");
        }

        List<Entity> fullNearest = new ArrayList<>(expectedPool);
        fullNearest.sort(Comparator.comparingDouble((Entity e) -> e.distanceToSqr(0, 64, 0))
                .thenComparingLong(e -> level.entityIndex.trackingOrder(e)));
        List<Entity> fullFurthest = new ArrayList<>(expectedPool);
        fullFurthest.sort(Comparator.comparingDouble((Entity e) -> -e.distanceToSqr(0, 64, 0))
                .thenComparingLong(e -> level.entityIndex.trackingOrder(e)));

        for (int limit : new int[]{2, 5, 20, 64}) {
            SelectorPlan nearPlan = SelectorPlan.parse(
                    "@e[distance=..80,type=marker,tag=ChestMarker,tag=!Select,limit=" + limit + ",sort=nearest]");
            SelectorRuntimeOps.CompiledSelector csNear = SelectorRuntimeOps.compileSelector(level, nearPlan);
            assertTrue(csNear.simpleSpatialTagOnly);
            assertEquals(Marker.class, csNear.knownNonLivingClass);
            assertEquals(fullNearest.subList(0, Math.min(limit, fullNearest.size())),
                    SelectorRuntimeOps.selectEntitiesCompiled(level, null, 0, 64, 0, csNear, true));

            SelectorPlan farPlan = SelectorPlan.parse(
                    "@e[distance=..80,type=marker,tag=ChestMarker,tag=!Select,limit=" + limit + ",sort=furthest]");
            assertEquals(fullFurthest.subList(0, Math.min(limit, fullFurthest.size())),
                    SelectorRuntimeOps.selectEntitiesTyped(level, null, 0, 64, 0, farPlan, true));
        }

        SelectorRuntimeOps.CompiledSelector cs = SelectorRuntimeOps.compileSelector(
                level, SelectorPlan.parse("@e[type=marker,tag=ChestMarker,tag=!Select,limit=20,sort=nearest]"));
        SelectorRuntimeOps.CompiledSelector.LevelBinding lb1 = cs.resolveLevelBinding(level, level.entityIndex);
        assertSame(lb1, cs.resolveLevelBinding(level, level.entityIndex));

        Entity probe = allMarkers.get(0);
        probe.entityTags().add("unrelated_temp");
        level.entityIndex.onTagAdded(probe, "unrelated_temp");
        probe.entityTags().remove("unrelated_temp");
        level.entityIndex.onTagRemoved(probe, "unrelated_temp");
        SelectorRuntimeOps.CompiledSelector.LevelBinding lbAfterReg = cs.resolveLevelBinding(level, level.entityIndex);
        probe.entityTags().add("unrelated_temp");
        level.entityIndex.onTagAdded(probe, "unrelated_temp");
        probe.entityTags().remove("unrelated_temp");
        level.entityIndex.onTagRemoved(probe, "unrelated_temp");
        assertSame(lbAfterReg, cs.resolveLevelBinding(level, level.entityIndex));

        level.entityIndex.clear();
        assertTrue(lbAfterReg.positiveTypeEntry.isDetached());
        assertTrue(lbAfterReg.requiredTagBuckets[0].isDetached());
        assertNotSame(lbAfterReg, cs.resolveLevelBinding(level, level.entityIndex));

        RealSectionTestLevel level2 = newRealSectionLevel(server, sb, true);
        Entity l0a = spawnMarker(level, 5, 64, 0, true, true, Visibility.TICKING, "MultiTie");
        Entity l0b = spawnMarker(level, 5, 64, 0, true, true, Visibility.TICKING, "MultiTie");
        Entity l1a = spawnMarker(level2, 5, 64, 0, true, true, Visibility.TICKING, "MultiTie");
        assertEquals(List.of(l0a, l0b), SelectorRuntimeOps.selectEntitiesTyped(
                level, null, 0, 64, 0, SelectorPlan.parse("@e[tag=MultiTie,sort=nearest,limit=2]"), true));
        assertNotNull(l1a);
    }

    @Test
    void part4_1_perObjectiveNonUuidInsertEpochIsolatesNegativeNamedScoreCaches() throws Exception {
        String json;
        try (InputStream in = getClass().getClassLoader().getResourceAsStream("mcf_jit.mixins.json")) {
            assertNotNull(in);
            json = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
        assertTrue(json.contains("\"MixinObjective\""));
        Class<?> mixinObjCls = Class.forName("com.mcfjit.fabric12111.mixin.MixinObjective");
        try (InputStream cf = mixinObjCls.getResourceAsStream("MixinObjective.class")) {
            assertNotNull(cf);
            String raw = new String(cf.readAllBytes(), StandardCharsets.ISO_8859_1);
            assertTrue(raw.contains("Lorg/spongepowered/asm/mixin/Mixin;"));
        }

        CountingScoreboard sb = new CountingScoreboard();
        StubTurboServer server = newServer(sb);
        RealSectionTestLevel level = newRealSectionLevel(server, sb, false);
        TestTrackableObjective objA = sb.createObj("objA", ObjectiveCriteria.DUMMY);
        TestTrackableObjective objB = sb.createObj("objB", ObjectiveCriteria.DUMMY);

        Object linkedMissingA = ScoreRuntimeOps.linkConstPoolEntry(new NamedScoreRef("#missing", "objA"));
        assertInstanceOf(ScoreRuntimeOps.LinkedNamedScoreSlot.class, linkedMissingA);

        sb.getPlayerScoreInfoCalls = 0;
        assertFalse(ScoreRuntimeOps.hasNamedScoreSlot(level, linkedMissingA));
        assertEquals(0L, ScoreRuntimeOps.getNamedScorePackedSlot(level, linkedMissingA));
        int callsAfterPrime = sb.getPlayerScoreInfoCalls;

        long objAEpochBefore = objA.mcfjit$getNonUuidInsertEpoch();
        long globalBefore = sb.mcfjit$getNonUuidScoreInsertEpoch();
        sb.getOrCreatePlayerScore(ScoreHolder.forNameOnly("#other1"), objB).set(10);
        sb.getOrCreatePlayerScore(ScoreHolder.forNameOnly("#other2"), objB).set(20);
        assertTrue(sb.mcfjit$getNonUuidScoreInsertEpoch() > globalBefore);
        assertEquals(objAEpochBefore, objA.mcfjit$getNonUuidInsertEpoch());

        for (int i = 0; i < 10; i++) {
            assertFalse(ScoreRuntimeOps.hasNamedScoreSlot(level, linkedMissingA));
            assertEquals(0L, ScoreRuntimeOps.getNamedScorePackedSlot(level, linkedMissingA));
        }
        assertEquals(callsAfterPrime, sb.getPlayerScoreInfoCalls);

        sb.getOrCreatePlayerScore(ScoreHolder.forNameOnly("#missing"), objA).set(77);
        assertTrue(objA.mcfjit$getNonUuidInsertEpoch() > objAEpochBefore);
        assertTrue(ScoreRuntimeOps.hasNamedScoreSlot(level, linkedMissingA));
        assertEquals(77, ScoreRuntimeOps.getNamedScoreSlot(level, linkedMissingA));
    }

    @Test
    void part4_2_linkedObjectiveSlotLifecycleReadOnlyTriggerAndContractVerification() {
        assertDoesNotThrow(() -> RuntimeBridgeContract.verifyImplementation(
                ServerJitManager.ABI, ServerJitManager.DOMAIN_CLASSES));

        CountingScoreboard sb = new CountingScoreboard();
        StubTurboServer server = newServer(sb);
        RealSectionTestLevel level = newRealSectionLevel(server, sb, false);
        Entity self = spawnMarker(level, 0, 64, 0, true, true, Visibility.TICKING, "hero");

        Object ptsSlot = ScoreRuntimeOps.linkConstPoolEntry(new ObjectiveRef("pts"));
        Object otherSlot = ScoreRuntimeOps.linkConstPoolEntry(new ObjectiveRef("other"));
        Object roSlot = ScoreRuntimeOps.linkConstPoolEntry(new ObjectiveRef("ro_hp"));
        Object trigSlot = ScoreRuntimeOps.linkConstPoolEntry(new ObjectiveRef("trig"));
        assertInstanceOf(ScoreRuntimeOps.LinkedObjectiveSlot.class, ptsSlot);

        sb.getObjectiveCalls = 0;
        assertFalse(ScoreRuntimeOps.hasEntityScoreSlot(level, self, ptsSlot));
        assertEquals(0, ScoreRuntimeOps.getEntityScoreSlot(level, self, ptsSlot));
        assertFalse(ScoreRuntimeOps.setEntityScoreCheckedSlot(level, self, ptsSlot, 10));
        assertEquals(0L, ScoreRuntimeOps.addEntityScoreCheckedSlot(level, self, ptsSlot, 5));
        assertFalse(ScoreRuntimeOps.isObjectiveWritableSlot(level, ptsSlot));
        assertEquals(1, sb.getObjectiveCalls);

        TestTrackableObjective ptsObj = sb.createObj("pts", ObjectiveCriteria.DUMMY);
        sb.createObj("other", ObjectiveCriteria.DUMMY);
        sb.getObjectiveCalls = 0;
        assertTrue(ScoreRuntimeOps.isObjectiveWritableSlot(level, ptsSlot));
        assertEquals(1, sb.getObjectiveCalls);

        ScoreRuntimeOps.setEntityScoreSlot(level, self, ptsSlot, 10);
        assertTrue(ScoreRuntimeOps.hasEntityScoreSlot(level, self, ptsSlot));
        assertEquals(10, ScoreRuntimeOps.getEntityScoreSlot(level, self, ptsSlot));
        ScoreRuntimeOps.addEntityScoreSlot(level, self, ptsSlot, 5);
        assertEquals(15, ScoreRuntimeOps.getEntityScoreSlot(level, self, ptsSlot));
        long packedZero = ScoreRuntimeOps.addEntityScoreCheckedSlot(level, self, ptsSlot, -15);
        assertEquals(1L, packedZero >>> 32);
        assertEquals(0, (int) packedZero);
        long packedNeg = ScoreRuntimeOps.addEntityScoreCheckedSlot(level, self, ptsSlot, -1);
        assertEquals(1L, packedNeg >>> 32);
        assertEquals(-1, (int) packedNeg);

        SelectorPlan heroSel = SelectorPlan.parse("@e[tag=hero,limit=1]");
        assertTrue(ScoreRuntimeOps.hasSelectedScoreSlot(level, null, 0, 64, 0, heroSel, ptsSlot));
        assertEquals(-1, ScoreRuntimeOps.getSelectedScoreSlot(level, null, 0, 64, 0, heroSel, ptsSlot));
        ScoreRuntimeOps.setEntityScoreSlot(level, self, otherSlot, 5);
        assertEquals(1, ScoreRuntimeOps.checkScoreMatchesSlot(level, self, 0, 64, 0,
                com.mcfjit.ir.model.ScoreHolder.SELF, ptsSlot, ScoreRange.between(-5, 0)));
        assertEquals(1, ScoreRuntimeOps.checkScoreCompareSlot(level, self, 0, 64, 0,
                com.mcfjit.ir.model.ScoreHolder.SELF, ptsSlot, CompareOp.LT.ordinal(),
                com.mcfjit.ir.model.ScoreHolder.SELF, otherSlot));

        assertEquals(1, ScoreRuntimeOps.resetEntityScoreSlot(level, self, ptsSlot));
        assertFalse(ScoreRuntimeOps.hasEntityScoreSlot(level, self, ptsSlot));
        ScoreRuntimeOps.ensureEntityScorePresentSlot(level, self, ptsSlot);
        assertTrue(ScoreRuntimeOps.hasEntityScoreSlot(level, self, ptsSlot));
        assertEquals(0, ScoreRuntimeOps.getEntityScoreSlot(level, self, ptsSlot));
        assertEquals(2, sb.getObjectiveCalls);

        sb.deleteObj(ptsObj);
        assertFalse(ScoreRuntimeOps.hasEntityScoreSlot(level, self, ptsSlot));
        TestTrackableObjective ptsObj2 = sb.createObj("pts", ObjectiveCriteria.DUMMY);
        assertTrue(ScoreRuntimeOps.setEntityScoreCheckedSlot(level, self, ptsSlot, 99));
        assertEquals(99, sb.getPlayerScoreInfo(self, ptsObj2).value());

        TestTrackableObjective roObj = sb.createObj("ro_hp", ObjectiveCriteria.HEALTH);
        sb.getOrCreatePlayerScore(self, roObj, true).set(12);
        assertFalse(ScoreRuntimeOps.isObjectiveWritableSlot(level, roSlot));
        assertFalse(ScoreRuntimeOps.setEntityScoreCheckedSlot(level, self, roSlot, 50));
        assertEquals(0L, ScoreRuntimeOps.addEntityScoreCheckedSlot(level, self, roSlot, 5));
        assertEquals(12, ScoreRuntimeOps.getEntityScoreSlot(level, self, roSlot));

        TestTrackableObjective trigObj = sb.createObj("trig", ObjectiveCriteria.TRIGGER);
        assertEquals(1, ScoreRuntimeOps.enableEntityTriggerSlot(level, self, trigSlot));
        assertFalse(sb.getOrCreatePlayerScore(self, trigObj).locked());
        assertEquals(0, ScoreRuntimeOps.enableEntityTriggerSlot(level, self, trigSlot));
    }
}
