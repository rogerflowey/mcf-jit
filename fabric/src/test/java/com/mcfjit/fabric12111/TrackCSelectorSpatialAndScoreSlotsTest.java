package com.mcfjit.fabric12111;

import com.mcfjit.ir.model.CompareOp;
import com.mcfjit.ir.model.ScoreRange;
import com.mcfjit.ir.model.SelectorPlan;
import com.mcfjit.jit.abi.JitExecState;
import com.mcfjit.jit.abi.NamedScoreRef;
import com.mcfjit.jit.abi.ObjectiveRef;
import com.mcfjit.jit.abi.RuntimeBridgeContract;
import com.mcfjit.runtime.HolderBucketIndex;
import com.mcfjit.turbo.TurboConfig;
import com.mcfjit.turbo.TurboServerAccess;
import com.mcfjit.turbo.api.DirectSpatialEntityAccess;
import com.mcfjit.turbo.common.TurboServerContext;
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
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Marker;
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
 * Comprehensive unit &amp; parity tests for Track C across all 4 parts:
 * <ol>
 *   <li>Part 1: Mod-safe megamorphic-free {@link SelectorRuntimeOps#fastIsAlive}</li>
 *   <li>Part 2: Direct flat {@link EntitySectionStorage} spatial iteration + Moonrise fallback parity</li>
 *   <li>Part 3: {@code CompiledSelector.LevelBinding}, simple tight loops, and Top-K bounded
 *       {@code sort=nearest}/{@code sort=furthest} with exact {@code trackingOrder} tie-breaking</li>
 *   <li>Part 4: Per-{@link Objective} {@code nonUuidInsertEpoch} isolation + {@link ObjectiveRef} /
 *       {@code LinkedObjectiveSlot} lifecycle &amp; parity</li>
 * </ol>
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
        TurboServerContext.resetActiveForTests();
        TurboConfig.syncFieldsFromActive();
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
        //? if >=1.20.5 {
        SynchedEntityData data = alloc(SynchedEntityData.class);
        SynchedEntityData.DataItem<?>[] arr = new SynchedEntityData.DataItem<?>[DATA_HEALTH_ID.id() + 1];
        arr[DATA_HEALTH_ID.id()] = new SynchedEntityData.DataItem<>(DATA_HEALTH_ID, health);
        setField(data, SynchedEntityData.class, "itemsById", arr);
        setField(entity, Entity.class, "entityData", data);
        //? } else {
        //SynchedEntityData data = new SynchedEntityData(entity);
        //data.define(DATA_HEALTH_ID, health);
        //setField(entity, Entity.class, "entityData", data);
        //? }
    }

    // =========================================================================
    // Test Doubles
    // =========================================================================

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

    private static final class StubTurboServer extends DedicatedServer implements TurboServerAccess {
        TurboServerContext turboCtx;
        List<ServerLevel> levels;
        ServerScoreboard scoreboard;

        StubTurboServer() {
            //? if >=1.21.9 {
            super(null, null, null, null, null, null, null);
            //? } else {
            //super(null, null, null, null, null, null, null, null);
            //? }
        }

        @Override public Iterable<ServerLevel> getAllLevels() { return levels; }
        @Override public ServerScoreboard getScoreboard() { return scoreboard; }
        @Override public TurboServerContext dpturbo$getServerContext() { return turboCtx; }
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
            //? if >=1.21.9 {
            super(null, null, null, null, null, null, false, 0L, List.of(), false, null);
            //? } else {
            //super(null, null, null, null, null, null, null, false, 0L, List.of(), false, null);
            //? }
        }

        @Override public MinecraftServer getServer() { return stubServer; }
        @Override public ServerScoreboard getScoreboard() { return scoreboard; }
        @Override public List<ServerPlayer> players() { return List.of(); }
        @Override public Iterable<Entity> getAllEntities() { return allEntities; }
        @Override public ServerLevelEntityIndex dpturbo$getEntityIndex() { return entityIndex; }
        @Override public PersistentEntitySectionManager<Entity> dpturbo$getEntityManager() { return entityMgr; }
        @Override public LevelEntityGetter<Entity> dpturbo$getLevelEntityGetter() { return exposedGetter; }

        //? if >=1.21.11 {
        @Override
        public Collection<net.minecraft.world.entity.boss.enderdragon.EnderDragonPart> dragonParts() {
            return List.of();
        }
        //? } else if >=1.21.2 {
        //@Override
        //public Collection<net.minecraft.world.entity.boss.EnderDragonPart> dragonParts() {
        //    return List.of();
        //}
        //? }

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
                        return AbortableIterationConsumer.Continuation.ABORT;
                    }
                }
                return AbortableIterationConsumer.Continuation.CONTINUE;
            });
        }
    }

    private StubTurboServer newServer(CountingScoreboard sb) {
        StubTurboServer s = alloc(StubTurboServer.class);
        s.turboCtx = new TurboServerContext();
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
        setField(m, Entity.class, "type", EntityType.MARKER);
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

    // =========================================================================
    // Part 1: Mod-safe fastIsAlive parity
    // =========================================================================

    @Test
    void part1_fastIsAliveMatchesVanillaAcrossNonLivingLivingRemovedAndCustomOverrides() {
        assertNotNull(SelectorRuntimeOps.IS_ALIVE_METHOD_NAME, "Entity.isAlive method name must resolve");
        assertNotNull(SelectorRuntimeOps.GET_HEALTH_METHOD_NAME, "LivingEntity.getHealth method name must resolve");

        assertEquals(SelectorRuntimeOps.ALIVE_KIND_ENTITY, SelectorRuntimeOps.classifyAliveKind(Marker.class));
        assertEquals(SelectorRuntimeOps.ALIVE_KIND_ENTITY, SelectorRuntimeOps.classifyAliveKind(Display.ItemDisplay.class));
        assertEquals(SelectorRuntimeOps.ALIVE_KIND_LIVING, SelectorRuntimeOps.classifyAliveKind(ArmorStand.class));
        assertEquals(SelectorRuntimeOps.ALIVE_KIND_LIVING, SelectorRuntimeOps.classifyAliveKind(LivingEntity.class));
        assertEquals(SelectorRuntimeOps.ALIVE_KIND_CUSTOM, SelectorRuntimeOps.classifyAliveKind(CustomIsAliveMarker.class));
        assertEquals(SelectorRuntimeOps.ALIVE_KIND_CUSTOM, SelectorRuntimeOps.classifyAliveKind(CustomHealthStand.class));
        assertEquals(Marker.class, SelectorRuntimeOps.resolveKnownNonLivingClass(EntityType.MARKER));
        assertEquals(Display.ItemDisplay.class, SelectorRuntimeOps.resolveKnownNonLivingClass(EntityType.ITEM_DISPLAY));
        assertNull(SelectorRuntimeOps.resolveKnownNonLivingClass(EntityType.ZOMBIE));

        // 1. Standard non-living Marker & ItemDisplay: alive vs removed
        Marker m = alloc(Marker.class);
        assertTrue(m.isAlive());
        assertTrue(SelectorRuntimeOps.fastIsAlive(m));
        assertTrue(SelectorRuntimeOps.fastIsAlive(m, Marker.class));
        setField(m, Entity.class, "removalReason", Entity.RemovalReason.DISCARDED);
        assertFalse(m.isAlive());
        assertFalse(SelectorRuntimeOps.fastIsAlive(m));
        assertFalse(SelectorRuntimeOps.fastIsAlive(m, Marker.class));

        Display.ItemDisplay disp = alloc(Display.ItemDisplay.class);
        assertTrue(SelectorRuntimeOps.fastIsAlive(disp, Display.ItemDisplay.class));
        setField(disp, Entity.class, "removalReason", Entity.RemovalReason.KILLED);
        assertFalse(SelectorRuntimeOps.fastIsAlive(disp, Display.ItemDisplay.class));

        // 2. Standard LivingEntity (ArmorStand): health > 0, health == 0, removed with health > 0
        ArmorStand stand = alloc(ArmorStand.class);
        initHealthData(stand, 20.0F);
        assertTrue(stand.isAlive());
        assertTrue(SelectorRuntimeOps.fastIsAlive(stand));
        assertTrue(SelectorRuntimeOps.fastIsAlive(stand, Marker.class)); // mismatched nonLivingCls falls back cleanly

        initHealthData(stand, 0.0F);
        assertFalse(stand.isAlive());
        assertFalse(SelectorRuntimeOps.fastIsAlive(stand));

        initHealthData(stand, 20.0F);
        setField(stand, Entity.class, "removalReason", Entity.RemovalReason.DISCARDED);
        assertFalse(stand.isAlive());
        assertFalse(SelectorRuntimeOps.fastIsAlive(stand));

        // 3. Modded Entity subclass overriding isAlive() (even returning true when removed!)
        CustomIsAliveMarker custom = alloc(CustomIsAliveMarker.class);
        custom.customAlive = false;
        assertFalse(SelectorRuntimeOps.fastIsAlive(custom));
        assertFalse(SelectorRuntimeOps.fastIsAlive(custom, Marker.class),
                "Exact class check MUST NOT treat subclass overriding isAlive() as standard Marker");
        setField(custom, Entity.class, "removalReason", Entity.RemovalReason.DISCARDED);
        custom.customAlive = true;
        assertTrue(SelectorRuntimeOps.fastIsAlive(custom));
        assertTrue(SelectorRuntimeOps.fastIsAlive(custom, Marker.class));

        // 4. Modded LivingEntity subclass overriding getHealth()
        CustomHealthStand customStand = alloc(CustomHealthStand.class);
        customStand.customHp = 5.0F;
        assertTrue(SelectorRuntimeOps.fastIsAlive(customStand));
        customStand.customHp = 0.0F;
        assertFalse(SelectorRuntimeOps.fastIsAlive(customStand));
    }

    // =========================================================================
    // Part 2: Direct EntitySectionStorage spatial parity & Moonrise fallback
    // =========================================================================

    @Test
    void part2_directSpatialSectionIterationMatchesVanillaAndFallsBackUnderMoonrise() {
        CountingScoreboard sb = new CountingScoreboard();
        StubTurboServer server = newServer(sb);
        RealSectionTestLevel level = newRealSectionLevel(server, sb, true);

        // Create entities spanning negative & positive X, Y, Z section coordinates (crosses 0 on every axis!)
        // plus empty accessible section, HIDDEN section, dead/removed entity, and exact boundary entities.
        level.sectionStorage.getOrCreateSection(SectionPos.asLong(0, 0, 0)).updateChunkStatus(Visibility.TICKING); // empty
        Entity eNegAll = spawnMarker(level, -5, -3, -4, true, false, Visibility.TICKING, "ChestMarker");
        Entity ePosAll = spawnMarker(level, 5, 3, 4, true, false, Visibility.TRACKED, "ChestMarker");
        Entity eNegZ = spawnMarker(level, 2, 1, -8, true, false, Visibility.TICKING, "ChestMarker");
        Entity eNegY = spawnMarker(level, 2, -9, 1, false, false, Visibility.TICKING, "ChestMarker"); // non-ObservingTagSet
        Entity eExactEdge = spawnMarker(level, 10, 0, 0, true, false, Visibility.TICKING, "ChestMarker");
        Entity eExcludedTag = spawnMarker(level, 1, 0, 0, true, false, Visibility.TICKING, "ChestMarker", "Select");
        Entity eRemoved = spawnMarker(level, 0.5, 0, 0, true, false, Visibility.TICKING, "ChestMarker");
        setField(eRemoved, Entity.class, "removalReason", Entity.RemovalReason.DISCARDED);
        Entity eOutside = spawnMarker(level, 10.5, 0, 0, true, false, Visibility.TICKING, "ChestMarker");
        Entity eHidden = spawnMarker(level, 0, 0, 0, true, false, Visibility.HIDDEN, "ChestMarker");
        // Verify hidden section entity exists in storage but is NOT accessible
        assertFalse(eHidden == null);

        // Make sure all these are NOT indexed so selector MUST take the spatial path!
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

            // A. Direct EntitySectionStorage path (0 calls to level.getEntities!)
            level.exposedGetter = level.vanillaGetter;
            level.vanillaGetEntitiesCalls = 0;
            assertTrue(DirectSpatialEntityAccess.isDirectAccessAvailable(level));
            List<Entity> directList = SelectorRuntimeOps.selectEntitiesCompiled(level, null, 0, 0, 0, cs, true);
            int directCount = SelectorRuntimeOps.countEntities(level, null, 0, 0, 0, cs);
            boolean directAny = SelectorRuntimeOps.hasAnyEntity(level, null, 0, 0, 0, cs);
            Entity directSingle = SelectorRuntimeOps.selectSingleEntity(level, null, 0, 0, 0, cs);
            assertEquals(0, level.vanillaGetEntitiesCalls,
                    "Direct spatial path must NOT call ServerLevel.getEntities for " + selStr);

            // B. Moonrise-simulated fallback (replaced getter -> forces Vanilla getEntities!)
            level.exposedGetter = new LevelEntityGetterAdapter<>(new EntityLookup<>(), level.sectionStorage);
            level.vanillaGetEntitiesCalls = 0;
            assertFalse(DirectSpatialEntityAccess.isDirectAccessAvailable(level));
            List<Entity> vanillaList = SelectorRuntimeOps.selectEntitiesCompiled(level, null, 0, 0, 0, cs, true);
            int vanillaCount = SelectorRuntimeOps.countEntities(level, null, 0, 0, 0, cs);
            boolean vanillaAny = SelectorRuntimeOps.hasAnyEntity(level, null, 0, 0, 0, cs);
            Entity vanillaSingle = SelectorRuntimeOps.selectSingleEntity(level, null, 0, 0, 0, cs);
            assertTrue(level.vanillaGetEntitiesCalls >= 4,
                    "Moonrise fallback must delegate to ServerLevel.getEntities for " + selStr);

            assertEquals(vanillaList, directList, "Direct vs Vanilla list mismatch for " + selStr);
            assertEquals(vanillaCount, directCount, "Direct vs Vanilla count mismatch for " + selStr);
            assertEquals(vanillaAny, directAny, "Direct vs Vanilla hasAny mismatch for " + selStr);
            assertSame(vanillaSingle, directSingle, "Direct vs Vanilla single mismatch for " + selStr);
            assertFalse(directList.contains(eHidden), "HIDDEN section entity must never be matched");
            assertFalse(directList.contains(eRemoved), "Removed entity must never be matched");
            assertFalse(directList.contains(eExcludedTag), "Excluded tag entity must never be matched");
            assertFalse(directList.contains(eOutside), "Out-of-range entity must never be matched");
        }
        assertTrue(eNegAll != null && ePosAll != null && eNegZ != null && eNegY != null && eExactEdge != null);
    }

    // =========================================================================
    // Part 3: LevelBinding, simple tight loop & Top-K nearest/furthest parity
    // =========================================================================

    @Test
    void part3_levelBindingInvalidationAndTopKNearestFurthestWithTrackingOrderTieBreak() {
        CountingScoreboard sb = new CountingScoreboard();
        StubTurboServer server = newServer(sb);
        RealSectionTestLevel level = newRealSectionLevel(server, sb, true);

        // 1. Spawn 180 markers matching ATT2's hot selector shape:
        //    @e[distance=..80,type=marker,tag=ChestMarker,tag=!Select,limit=20,sort=nearest]
        //    with deliberate equal-distance ties AND reverse dynamic tag additions!
        List<Entity> allMarkers = new ArrayList<>();
        List<Entity> expectedPool = new ArrayList<>();
        for (int i = 0; i < 180; i++) {
            double dist = (i % 15) * 6.0; // distances 0, 6, 12, ..., 84 (84 is outside ..80!)
            boolean selectExcluded = (i % 7 == 0);
            // Spawn without ChestMarker first so we can add it in REVERSE order to force unordered TagBucket!
            String[] initTags = selectExcluded ? new String[]{"Select"} : new String[0];
            Entity m = spawnMarker(level, dist, 64, 0, true, true, Visibility.TICKING, initTags);
            allMarkers.add(m);
            if (!selectExcluded && dist <= 80.0) {
                expectedPool.add(m);
            }
        }
        // Add ChestMarker in REVERSE trackingOrder so TagBucket order is opposite to trackingOrder!
        for (int i = allMarkers.size() - 1; i >= 0; i--) {
            Entity m = allMarkers.get(i);
            m.getTags().add("ChestMarker");
            level.entityIndex.onTagAdded(m, "ChestMarker");
        }

        // Verify exact Top-K parity across limit = 2, 5, 20, 64 for BOTH nearest AND furthest!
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
            assertTrue(csNear.simpleSpatialTagOnly, "ATT2 chest selector must qualify for simpleSpatialTagOnly");
            assertEquals(Marker.class, csNear.knownNonLivingClass);

            List<Entity> gotNear = SelectorRuntimeOps.selectEntitiesCompiled(level, null, 0, 64, 0, csNear, true);
            assertEquals(fullNearest.subList(0, Math.min(limit, fullNearest.size())), gotNear,
                    "Top-K NEAREST limit=" + limit + " MUST match full sort + trackingOrder tie-breaking");

            SelectorPlan farPlan = SelectorPlan.parse(
                    "@e[distance=..80,type=marker,tag=ChestMarker,tag=!Select,limit=" + limit + ",sort=furthest]");
            List<Entity> gotFar = SelectorRuntimeOps.selectEntitiesTyped(level, null, 0, 64, 0, farPlan, true);
            assertEquals(fullFurthest.subList(0, Math.min(limit, fullFurthest.size())), gotFar,
                    "Top-K FURTHEST limit=" + limit + " MUST respect maxDistSq AND trackingOrder tie-breaking");
        }

        // 2. Verify LevelBinding caching & invalidation across unrelated tag churn vs target bucket detach
        SelectorRuntimeOps.CompiledSelector cs = SelectorRuntimeOps.compileSelector(
                level, SelectorPlan.parse("@e[type=marker,tag=ChestMarker,tag=!Select,limit=20,sort=nearest]"));
        SelectorRuntimeOps.CompiledSelector.LevelBinding lb1 = cs.resolveLevelBinding(level, level.entityIndex);
        SelectorRuntimeOps.CompiledSelector.LevelBinding lb2 = cs.resolveLevelBinding(level, level.entityIndex);
        assertSame(lb1, lb2, "Warm LevelBinding lookup must reuse cached instance");

        // Unrelated transient tag churn on an existing marker (0->1->0) does not detach ChestMarker
        Entity probe = allMarkers.get(0);
        probe.getTags().add("unrelated_temp");
        level.entityIndex.onTagAdded(probe, "unrelated_temp");
        probe.getTags().remove("unrelated_temp");
        level.entityIndex.onTagRemoved(probe, "unrelated_temp");
        // (Note: tagRegistryGeneration bumped on brand-new tag name, so one rebuild happens; repeat with same tag reuses!)
        SelectorRuntimeOps.CompiledSelector.LevelBinding lbAfterReg = cs.resolveLevelBinding(level, level.entityIndex);
        probe.getTags().add("unrelated_temp");
        level.entityIndex.onTagAdded(probe, "unrelated_temp");
        probe.getTags().remove("unrelated_temp");
        level.entityIndex.onTagRemoved(probe, "unrelated_temp");
        assertSame(lbAfterReg, cs.resolveLevelBinding(level, level.entityIndex),
                "Unrelated tag churn with already-registered tag MUST NOT invalidate live LevelBinding");

        // Clearing index detaches handles -> MUST immediately invalidate LevelBinding and return empty!
        level.entityIndex.clear();
        assertTrue(lbAfterReg.positiveTypeEntry.isDetached());
        assertTrue(lbAfterReg.requiredTagBuckets[0].isDetached());
        SelectorRuntimeOps.CompiledSelector.LevelBinding lbAfterClear = cs.resolveLevelBinding(level, level.entityIndex);
        assertNotSame(lbAfterReg, lbAfterClear);
        assertNull(lbAfterClear.positiveTypeEntry);

        // 3. Multi-level Top-K cross-dimension tie-breaking (level 0 beats level 1 at equal distance!)
        RealSectionTestLevel level2 = newRealSectionLevel(server, sb, true);
        Entity l0a = spawnMarker(level, 5, 64, 0, true, true, Visibility.TICKING, "MultiTie");
        Entity l0b = spawnMarker(level, 5, 64, 0, true, true, Visibility.TICKING, "MultiTie");
        Entity l1a = spawnMarker(level2, 5, 64, 0, true, true, Visibility.TICKING, "MultiTie");
        SelectorPlan multiPlan = SelectorPlan.parse("@e[tag=MultiTie,sort=nearest,limit=2]");
        assertEquals(List.of(l0a, l0b),
                SelectorRuntimeOps.selectEntitiesTyped(level, null, 0, 64, 0, multiPlan, true),
                "Multi-level Top-K MUST break equal-distance ties in level order then trackingOrder");
        assertNotNull(l1a);
    }

    // =========================================================================
    // Part 4.1: Per-Objective nonUuidInsertEpoch isolation
    // =========================================================================

    @Test
    void part4_1_perObjectiveNonUuidInsertEpochIsolatesNegativeNamedScoreCaches() throws Exception {
        // Verify MixinObjective is present & registered in mcf_jit.mixins.json
        String json;
        try (InputStream in = getClass().getClassLoader().getResourceAsStream("mcf_jit.mixins.json")) {
            assertNotNull(in);
            json = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
        assertTrue(json.contains("\"MixinObjective\""), "MixinObjective must be registered in mcf_jit.mixins.json");
        Class<?> mixinObjCls = Class.forName("com.mcfjit.fabric12111.mixin.MixinObjective");
        try (InputStream cf = mixinObjCls.getResourceAsStream("MixinObjective.class")) {
            assertNotNull(cf);
            String raw = new String(cf.readAllBytes(), StandardCharsets.ISO_8859_1);
            assertTrue(raw.contains("Lorg/spongepowered/asm/mixin/Mixin;"), "MixinObjective bytecode must carry @Mixin");
        }

        CountingScoreboard sb = new CountingScoreboard();
        StubTurboServer server = newServer(sb);
        RealSectionTestLevel level = newRealSectionLevel(server, sb, false);
        TestTrackableObjective objA = sb.createObj("objA", ObjectiveCriteria.DUMMY);
        TestTrackableObjective objB = sb.createObj("objB", ObjectiveCriteria.DUMMY);

        Object linkedMissingA = ScoreRuntimeOps.linkConstPoolEntry(new NamedScoreRef("#missing", "objA"));
        assertInstanceOf(ScoreRuntimeOps.LinkedNamedScoreSlot.class, linkedMissingA);

        // Initial negative lookup caches absent state bound to objA's epoch
        sb.getPlayerScoreInfoCalls = 0;
        assertFalse(ScoreRuntimeOps.hasNamedScoreSlot(level, linkedMissingA));
        assertEquals(0L, ScoreRuntimeOps.getNamedScorePackedSlot(level, linkedMissingA));
        int callsAfterPrime = sb.getPlayerScoreInfoCalls;

        // Repeated probes hit negative cache with 0 extra lookups
        for (int i = 0; i < 10; i++) {
            assertFalse(ScoreRuntimeOps.hasNamedScoreSlot(level, linkedMissingA));
            assertEquals(0L, ScoreRuntimeOps.getNamedScorePackedSlot(level, linkedMissingA));
        }
        assertEquals(callsAfterPrime, sb.getPlayerScoreInfoCalls);

        // Insert unrelated fake-player scores into objB (bumps global nonUuidInsertEpoch, NOT objA's epoch!)
        long objAEpochBefore = objA.mcfjit$getNonUuidInsertEpoch();
        long globalBefore = sb.mcfjit$getNonUuidScoreInsertEpoch();
        sb.getOrCreatePlayerScore(ScoreHolder.forNameOnly("#other1"), objB).set(10);
        sb.getOrCreatePlayerScore(ScoreHolder.forNameOnly("#other2"), objB).set(20);
        assertTrue(sb.mcfjit$getNonUuidScoreInsertEpoch() > globalBefore, "Global epoch bumped for objB");
        assertEquals(objAEpochBefore, objA.mcfjit$getNonUuidInsertEpoch(), "objA epoch MUST NOT bump on objB insert");

        // Negative cache on objA MUST STILL HIT with ZERO extra scoreboard probes!
        for (int i = 0; i < 10; i++) {
            assertFalse(ScoreRuntimeOps.hasNamedScoreSlot(level, linkedMissingA));
            assertEquals(0L, ScoreRuntimeOps.getNamedScorePackedSlot(level, linkedMissingA));
        }
        assertEquals(callsAfterPrime, sb.getPlayerScoreInfoCalls,
                "Unrelated objective B insert MUST NOT invalidate negative cache on objective A!");

        // Now insert #missing into objA -> objA epoch bumps -> negative cache MUST immediately invalidate!
        sb.getOrCreatePlayerScore(ScoreHolder.forNameOnly("#missing"), objA).set(77);
        assertTrue(objA.mcfjit$getNonUuidInsertEpoch() > objAEpochBefore);
        assertTrue(ScoreRuntimeOps.hasNamedScoreSlot(level, linkedMissingA));
        assertEquals(77, ScoreRuntimeOps.getNamedScoreSlot(level, linkedMissingA));
        long packed = ScoreRuntimeOps.getNamedScorePackedSlot(level, linkedMissingA);
        assertEquals(1L, packed >>> 32);
        assertEquals(77, (int) packed);
    }

    // =========================================================================
    // Part 4.2: LinkedObjectiveSlot (ObjectiveRef) lifecycle & parity
    // =========================================================================

    @Test
    void part4_2_linkedObjectiveSlotLifecycleReadOnlyTriggerAndContractVerification() {
        // 1. RuntimeBridgeContract must verify all 14 new *_Slot methods on ScoreRuntimeOps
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

        // 2. Absent objective: cached absent, 0 extra getObjective calls on repeated hits
        sb.getObjectiveCalls = 0;
        assertFalse(ScoreRuntimeOps.hasEntityScoreSlot(level, self, ptsSlot));
        assertEquals(0, ScoreRuntimeOps.getEntityScoreSlot(level, self, ptsSlot));
        assertFalse(ScoreRuntimeOps.setEntityScoreCheckedSlot(level, self, ptsSlot, 10));
        assertEquals(0L, ScoreRuntimeOps.addEntityScoreCheckedSlot(level, self, ptsSlot, 5));
        assertFalse(ScoreRuntimeOps.isObjectiveWritableSlot(level, ptsSlot));
        assertEquals(1, sb.getObjectiveCalls, "Absent LinkedObjectiveSlot must cache miss within same objGen");

        // 3. Create objective -> objGen bumps -> rebinds cleanly and hits cache with 0 extra getObjective calls
        TestTrackableObjective ptsObj = sb.createObj("pts", ObjectiveCriteria.DUMMY);
        TestTrackableObjective otherObj = sb.createObj("other", ObjectiveCriteria.DUMMY);
        sb.getObjectiveCalls = 0;
        assertTrue(ScoreRuntimeOps.isObjectiveWritableSlot(level, ptsSlot));
        assertEquals(1, sb.getObjectiveCalls);

        ScoreRuntimeOps.setEntityScoreSlot(level, self, ptsSlot, 10);
        assertTrue(ScoreRuntimeOps.hasEntityScoreSlot(level, self, ptsSlot));
        assertEquals(10, ScoreRuntimeOps.getEntityScoreSlot(level, self, ptsSlot));

        // Add & checked-add (including reaching 0 and -1!)
        ScoreRuntimeOps.addEntityScoreSlot(level, self, ptsSlot, 5);
        assertEquals(15, ScoreRuntimeOps.getEntityScoreSlot(level, self, ptsSlot));
        long packedZero = ScoreRuntimeOps.addEntityScoreCheckedSlot(level, self, ptsSlot, -15);
        assertEquals(1L, packedZero >>> 32);
        assertEquals(0, (int) packedZero, "Checked add reaching 0 must pack present=1, value=0");
        long packedNeg = ScoreRuntimeOps.addEntityScoreCheckedSlot(level, self, ptsSlot, -1);
        assertEquals(1L, packedNeg >>> 32);
        assertEquals(-1, (int) packedNeg);

        // Selected score & matches/compare checks via LinkedObjectiveSlot
        SelectorPlan heroSel = SelectorPlan.parse("@e[tag=hero,limit=1]");
        assertTrue(ScoreRuntimeOps.hasSelectedScoreSlot(level, null, 0, 64, 0, heroSel, ptsSlot));
        assertEquals(-1, ScoreRuntimeOps.getSelectedScoreSlot(level, null, 0, 64, 0, heroSel, ptsSlot));
        ScoreRuntimeOps.setEntityScoreSlot(level, self, otherSlot, 5);
        assertEquals(1, ScoreRuntimeOps.checkScoreMatchesSlot(level, self, 0, 64, 0,
                com.mcfjit.ir.model.ScoreHolder.SELF, ptsSlot, ScoreRange.between(-5, 0)));
        assertEquals(1, ScoreRuntimeOps.checkScoreCompareSlot(level, self, 0, 64, 0,
                com.mcfjit.ir.model.ScoreHolder.SELF, ptsSlot, CompareOp.LT.ordinal(),
                com.mcfjit.ir.model.ScoreHolder.SELF, otherSlot));

        // Reset & ensurePresent
        assertEquals(1, ScoreRuntimeOps.resetEntityScoreSlot(level, self, ptsSlot));
        assertFalse(ScoreRuntimeOps.hasEntityScoreSlot(level, self, ptsSlot));
        ScoreRuntimeOps.ensureEntityScorePresentSlot(level, self, ptsSlot);
        assertTrue(ScoreRuntimeOps.hasEntityScoreSlot(level, self, ptsSlot));
        assertEquals(0, ScoreRuntimeOps.getEntityScoreSlot(level, self, ptsSlot));

        // Zero extra getObjective lookups for ptsSlot across all those warm operations!
        // (1 for ptsSlot + 1 for otherSlot = 2 total)
        assertEquals(2, sb.getObjectiveCalls,
                "Warm LinkedObjectiveSlot ops must perform ZERO extra sb.getObjective calls");

        // 4. Remove & recreate objective -> must rebind to the NEW Objective instance!
        sb.deleteObj(ptsObj);
        assertFalse(ScoreRuntimeOps.hasEntityScoreSlot(level, self, ptsSlot));
        assertFalse(ScoreRuntimeOps.isObjectiveWritableSlot(level, ptsSlot));
        TestTrackableObjective ptsObj2 = sb.createObj("pts", ObjectiveCriteria.DUMMY);
        assertNotSame(ptsObj, ptsObj2);
        assertTrue(ScoreRuntimeOps.setEntityScoreCheckedSlot(level, self, ptsSlot, 99));
        assertEquals(99, sb.getPlayerScoreInfo(self, ptsObj2).value());

        // 5. Read-only objective rejects writes cleanly without mutating
        TestTrackableObjective roObj = sb.createObj("ro_hp", ObjectiveCriteria.HEALTH);
        sb.getOrCreatePlayerScore(self, roObj, true).set(12);
        assertFalse(ScoreRuntimeOps.isObjectiveWritableSlot(level, roSlot));
        assertFalse(ScoreRuntimeOps.setEntityScoreCheckedSlot(level, self, roSlot, 50));
        assertEquals(0L, ScoreRuntimeOps.addEntityScoreCheckedSlot(level, self, roSlot, 5));
        assertEquals(12, ScoreRuntimeOps.getEntityScoreSlot(level, self, roSlot));

        // 6. Trigger objective unlocks cleanly via enableEntityTriggerSlot
        TestTrackableObjective trigObj = sb.createObj("trig", ObjectiveCriteria.TRIGGER);
        assertEquals(1, ScoreRuntimeOps.enableEntityTriggerSlot(level, self, trigSlot));
        assertFalse(sb.getOrCreatePlayerScore(self, trigObj).locked());
        assertEquals(0, ScoreRuntimeOps.enableEntityTriggerSlot(level, self, trigSlot),
                "Second enable on already-unlocked trigger returns 0");
        assertNotNull(otherObj);
    }
}
