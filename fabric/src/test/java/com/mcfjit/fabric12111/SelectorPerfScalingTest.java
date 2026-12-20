package com.mcfjit.fabric12111;

import com.mcfjit.ir.model.SelectorPlan;
import com.mcfjit.turbo.TurboConfig;
import com.mcfjit.turbo.TurboServerAccess;
import com.mcfjit.turbo.common.TurboServerContext;
import com.mcfjit.turbo.entity.IndexedServerLevel;
import com.mcfjit.turbo.entity.ServerLevelEntityIndex;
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
import net.minecraft.world.entity.Marker;
import net.minecraft.world.level.entity.EntityTypeTest;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.scores.Objective;
import net.minecraft.world.scores.criteria.ObjectiveCriteria;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import sun.misc.Unsafe;

import java.lang.reflect.Field;
import java.util.*;
import java.util.function.Predicate;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Battle A selector performance, spatial AABB pruning, streaming {@code limit==1},
 * bounded {@code ARBITRARY} early-exit, top-k/merge-sort tie-breaking, and hoisted
 * {@link Objective} resolution tests (MC 1.21.x).
 */
class SelectorPerfScalingTest {

    private static Unsafe UNSAFE;
    private static int nextEntityId = 50_000;
    private final List<MinecraftServer> serversToClean = new ArrayList<>();

    @BeforeAll
    static void init() throws Exception {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        Field f = Unsafe.class.getDeclaredField("theUnsafe");
        f.setAccessible(true);
        UNSAFE = (Unsafe) f.get(null);
    }

    @AfterEach
    void cleanup() {
        for (MinecraftServer s : serversToClean) {
            ServerJitManager.shutdown(s);
        }
        serversToClean.clear();
        ServerJitManager.shutdown(null);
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
            throw new RuntimeException(e);
        }
    }

    private StubTurboServer newStubServer() {
        StubTurboServer s = alloc(StubTurboServer.class);
        s.turboCtx = new TurboServerContext();
        s.stubLevels = new ArrayList<>();
        serversToClean.add(s);
        return s;
    }

    private static Entity stubEntityAt(EntityType<?> type, double x, double y, double z, boolean zeroWidthBox, String... tags) {
        Entity e = alloc(Marker.class);
        int id = nextEntityId++;
        UUID uuid = new UUID(0L, id);
        setField(e, Entity.class, "id", id);
        setField(e, Entity.class, "uuid", uuid);
        setField(e, Entity.class, "stringUUID", uuid.toString());
        setField(e, Entity.class, "type", type);
        setField(e, Entity.class, "tags", new LinkedHashSet<>(Arrays.asList(tags)));
        setField(e, Entity.class, "position", new Vec3(x, y, z));
        AABB bb = zeroWidthBox
                ? new AABB(x, y, z, x, y, z)
                : new AABB(x - 0.3, y, z - 0.3, x + 0.3, y + 1.95, z + 0.3);
        setField(e, Entity.class, "bb", bb);
        return e;
    }

    private SpatialStubLevel newSpatialLevel(StubTurboServer server, boolean activateIndex) {
        SpatialStubLevel level = alloc(SpatialStubLevel.class);
        level.stubServer = server;
        level.entities = new ArrayList<>();
        level.entityIndex = new ServerLevelEntityIndex();
        level.indexActive = activateIndex;
        if (server.stubLevels != null) {
            server.stubLevels.add(level);
        }
        return level;
    }

    private static void addEntity(SpatialStubLevel level, Entity e) {
        level.entities.add(e);
        if (level.indexActive) {
            level.entityIndex.onEntityAdded(e);
        }
    }

    @Test
    void spatialAabbSynthesisHandlesNegativeDeltaBoxAndExactDistanceBoundariesIncludingZeroWidthMarkers() {
        StubTurboServer server = newStubServer();
        SpatialStubLevel level = newSpatialLevel(server, false);

        // Negative dx/dy/dz: @e[dx=-4,dy=-2,dz=-3] around origin (10, 64, 20) -> [6, 62, 17] to [11, 65, 21]
        var negDelta = SelectorRuntimeOps.compileSelector(level, SelectorPlan.parse("@e[dx=-4,dy=-2,dz=-3]"));
        AABB negBox = SelectorRuntimeOps.buildSpatialQueryAabb(10, 64, 20, negDelta);
        assertNotNull(negBox);
        assertEquals(6.0, negBox.minX, 1e-9);
        assertEquals(62.0, negBox.minY, 1e-9);
        assertEquals(17.0, negBox.minZ, 1e-9);
        assertEquals(11.0, negBox.maxX, 1e-9);
        assertEquals(65.0, negBox.maxY, 1e-9);
        assertEquals(21.0, negBox.maxZ, 1e-9);

        // Zero-width Marker entities right at exact distance boundaries (R=0 and R=10) + tall mob at y=+10
        Entity originMarker = stubEntityAt(EntityType.MARKER, 0, 0, 0, true);
        Entity posXMarker = stubEntityAt(EntityType.MARKER, 10, 0, 0, true);
        Entity negXMarker = stubEntityAt(EntityType.MARKER, -10, 0, 0, true);
        Entity posYZombie = stubEntityAt(EntityType.ZOMBIE, 0, 10, 0, false);
        Entity negYMarker = stubEntityAt(EntityType.MARKER, 0, -10, 0, true);
        Entity outsideMarker = stubEntityAt(EntityType.MARKER, 10.01, 0, 0, true);
        addEntity(level, originMarker);
        addEntity(level, posXMarker);
        addEntity(level, negXMarker);
        addEntity(level, posYZombie);
        addEntity(level, negYMarker);
        addEntity(level, outsideMarker);

        // @e[distance=..0] must match zero-width Marker at exact origin via spatial AABB
        List<Entity> atZero = SelectorRuntimeOps.selectEntitiesTyped(
                level, null, 0, 0, 0, SelectorPlan.parse("@e[distance=..0]"), false);
        assertEquals(List.of(originMarker), atZero);
        assertTrue(level.spatialQueryCalls > 0, "Expected spatial AABB query for @e[distance=..0]");
        assertEquals(0, level.fullScanCalls, "Expected zero full-world scans for @e[distance=..0]");

        // @e[distance=..10] must match ALL 5 exact-boundary entities (zero-width & tall) and exclude outsideMarker
        level.resetCounters();
        List<Entity> within10 = SelectorRuntimeOps.selectEntitiesTyped(
                level, null, 0, 0, 0, SelectorPlan.parse("@e[distance=..10]"), false);
        assertEquals(5, within10.size());
        assertTrue(within10.containsAll(List.of(originMarker, posXMarker, negXMarker, posYZombie, negYMarker)));
        assertFalse(within10.contains(outsideMarker));
        assertTrue(level.spatialQueryCalls > 0);
        assertEquals(0, level.fullScanCalls);

        // Impossible distance & limit=0 short-circuit with zero queries
        level.resetCounters();
        assertTrue(SelectorRuntimeOps.selectEntitiesTyped(
                level, null, 0, 0, 0, SelectorPlan.parse("@e[distance=10..5]"), false).isEmpty());
        assertFalse(SelectorRuntimeOps.hasAnyEntity(level, null, 0, 0, 0, SelectorPlan.parse("@e[distance=10..5]")));
        assertEquals(0, SelectorRuntimeOps.countEntities(level, null, 0, 0, 0, SelectorPlan.parse("@e[distance=10..5]")));
        assertEquals(0, level.spatialQueryCalls);
        assertEquals(0, level.fullScanCalls);
    }

    @Test
    void costPlannerSelectsSpatialForCompactBoxesIndexForRareTagsAndCapsHugeBoxes() {
        StubTurboServer server = newStubServer();
        SpatialStubLevel level = newSpatialLevel(server, true);

        // Populate 200 zombies spread across distant coordinates + 2 nearby + 3 rare boss markers
        Entity nearZ1 = stubEntityAt(EntityType.ZOMBIE, 2, 0, 0, false);
        Entity nearZ2 = stubEntityAt(EntityType.ZOMBIE, -3, 0, 0, false);
        addEntity(level, nearZ1);
        addEntity(level, nearZ2);
        for (int i = 0; i < 198; i++) {
            addEntity(level, stubEntityAt(EntityType.ZOMBIE, 500 + i * 20, 0, 0, false));
        }
        Entity nearBoss = stubEntityAt(EntityType.MARKER, 5, 0, 0, true, "boss");
        Entity farBoss1 = stubEntityAt(EntityType.MARKER, 200, 0, 0, true, "boss");
        Entity farBoss2 = stubEntityAt(EntityType.MARKER, 300, 0, 0, true, "boss");
        addEntity(level, nearBoss);
        addEntity(level, farBoss1);
        addEntity(level, farBoss2);

        // 1. Unconstrained @e[distance=..10] -> spatial AABB (0 full scans)
        level.resetCounters();
        List<Entity> localAll = SelectorRuntimeOps.selectEntitiesTyped(
                level, null, 0, 0, 0, SelectorPlan.parse("@e[distance=..10]"), false);
        assertEquals(3, localAll.size());
        assertEquals(1, level.spatialQueryCalls);
        assertEquals(0, level.fullScanCalls);

        // 2. Large type bucket (200 zombies) + compact distance=..10 -> prefers spatial AABB over 200-entity bucket
        level.resetCounters();
        List<Entity> localZombies = SelectorRuntimeOps.selectEntitiesTyped(
                level, null, 0, 0, 0, SelectorPlan.parse("@e[type=zombie,distance=..10]"), false);
        assertEquals(2, localZombies.size());
        assertEquals(1, level.spatialQueryCalls, "Compact AABB with 200-entity type bucket MUST prefer spatial query");
        assertEquals(0, level.fullScanCalls);

        // 3. Tiny rare tag bucket (3 bosses) + distance=..32 -> prefers index bucket (0 spatial queries, 0 full scans)
        level.resetCounters();
        List<Entity> localBoss = SelectorRuntimeOps.selectEntitiesTyped(
                level, null, 0, 0, 0, SelectorPlan.parse("@e[tag=boss,distance=..32]"), false);
        assertEquals(List.of(nearBoss), localBoss);
        assertEquals(0, level.spatialQueryCalls, "Rare 3-entity tag bucket MUST prefer index over spatial AABB");
        assertEquals(0, level.fullScanCalls);

        // 4. Astronomically huge dx/dy/dz or distance=..500 -> caps spatial AABB and avoids section explosion
        level.resetCounters();
        int hugeCount = SelectorRuntimeOps.countEntities(
                level, null, 0, 0, 0, SelectorPlan.parse("@e[dx=10000,dy=100,dz=10000]"));
        assertTrue(hugeCount >= 1);
        assertEquals(0, level.spatialQueryCalls, "Huge dx=10000 box MUST cap spatial AABB");
        assertEquals(1, level.fullScanCalls);

        level.resetCounters();
        int farCount = SelectorRuntimeOps.countEntities(
                level, null, 0, 0, 0, SelectorPlan.parse("@e[distance=..500]"));
        assertTrue(farCount >= 5);
        assertEquals(0, level.spatialQueryCalls, "distance=..500 (>256) MUST cap spatial AABB");
        assertEquals(1, level.fullScanCalls);
    }

    @Test
    void unsafeStubLevelWithoutEntityManagerFallsBackCleanlyWithoutNpe() {
        LegacyUnsafeStubLevel legacy = alloc(LegacyUnsafeStubLevel.class);
        Entity e1 = stubEntityAt(EntityType.MARKER, 3, 0, 0, true, "ok");
        Entity e2 = stubEntityAt(EntityType.MARKER, 50, 0, 0, true, "ok");
        legacy.entities = List.of(e1, e2);

        List<Entity> found = SelectorRuntimeOps.selectEntitiesTyped(
                legacy, null, 0, 0, 0, SelectorPlan.parse("@e[distance=..10]"), false);
        assertEquals(List.of(e1), found);
        assertEquals(1, SelectorRuntimeOps.countEntities(legacy, null, 0, 0, 0, SelectorPlan.parse("@e[distance=..10]")));
        assertSame(e1, SelectorRuntimeOps.selectSingleEntity(legacy, null, 0, 0, 0, SelectorPlan.parse("@e[distance=..10,limit=1]")));
    }

    @Test
    void boundedArbitraryEarlyExitAndZeroArrayListSingleStreamingAndSortTieBreaking() {
        StubTurboServer server = newStubServer();
        SpatialStubLevel level = newSpatialLevel(server, false);

        List<Entity> all = new ArrayList<>();
        // Add 120 entities with deliberate distance ties to test top-k, merge sort, and single-entity streaming
        for (int i = 0; i < 120; i++) {
            double dist = (i % 20) * 2.0; // 6 entities share each distance 0, 2, 4, ..., 38
            Entity e = stubEntityAt(EntityType.MARKER, dist, 0, 0, true, "pool");
            all.add(e);
            addEntity(level, e);
        }

        // 1. Bounded ARBITRARY early exit: limit=3 MUST inspect only 3 matching entities out of 120!
        level.resetCounters();
        List<Entity> arb3 = SelectorRuntimeOps.selectEntitiesTyped(
                level, null, 0, 0, 0, SelectorPlan.parse("@e[sort=arbitrary,limit=3]"), false);
        assertEquals(3, arb3.size());
        assertEquals(3, level.entitiesInspectedInFullScan,
                "ARBITRARY limit=3 MUST stop scanning immediately on the 3rd match");

        // 2. Single-entity streaming (limit=1) returns immutable List.of(e) (NOT ArrayList!) and stops early
        level.resetCounters();
        List<Entity> arb1 = SelectorRuntimeOps.selectEntitiesTyped(
                level, null, 0, 0, 0, SelectorPlan.parse("@e[sort=arbitrary,limit=1]"), false);
        assertEquals(1, arb1.size());
        assertFalse(arb1 instanceof ArrayList<?>, "Single-match selection MUST return List.of(e), not ArrayList");
        assertSame(all.get(0), arb1.get(0));
        assertEquals(1, level.entitiesInspectedInFullScan);

        // 3. NEAREST limit=1 stops immediately upon encountering exact d==0.0 (first tie wins!)
        level.resetCounters();
        Entity nearest1 = SelectorRuntimeOps.selectSingleEntity(
                level, null, 0, 0, 0, SelectorPlan.parse("@e[sort=nearest,limit=1]"));
        assertSame(all.get(0), nearest1);
        assertEquals(1, level.entitiesInspectedInFullScan,
                "NEAREST single streaming MUST short-circuit on exact distance 0.0");

        // 4. FURTHEST limit=1 preserves exact first-seen tie-breaking (index 19 has dist=38, first among ties)
        Entity furthest1 = SelectorRuntimeOps.selectSingleEntity(
                level, null, 0, 0, 0, SelectorPlan.parse("@e[sort=furthest,limit=1]"));
        assertSame(all.get(19), furthest1);

        // 5. Top-k NEAREST (limit=5 <= 32 && 5 < 120/4) matches reference stable sort bit-for-bit!
        List<Entity> expectedNearest = new ArrayList<>(all);
        expectedNearest.sort(Comparator.comparingDouble(e -> e.distanceToSqr(0, 0, 0)));

        List<Entity> top5Nearest = SelectorRuntimeOps.selectEntitiesTyped(
                level, null, 0, 0, 0, SelectorPlan.parse("@e[sort=nearest,limit=5]"), false);
        assertEquals(expectedNearest.subList(0, 5), top5Nearest,
                "Bounded top-k NEAREST MUST preserve exact stable sort order and tie-breaking");

        // 6. Top-k FURTHEST (limit=7) matches reference stable sort bit-for-bit!
        List<Entity> expectedFurthest = new ArrayList<>(all);
        expectedFurthest.sort(Comparator.comparingDouble((Entity e) -> e.distanceToSqr(0, 0, 0)).reversed());

        List<Entity> top7Furthest = SelectorRuntimeOps.selectEntitiesTyped(
                level, null, 0, 0, 0, SelectorPlan.parse("@e[sort=furthest,limit=7]"), false);
        assertEquals(expectedFurthest.subList(0, 7), top7Furthest,
                "Bounded top-k FURTHEST MUST preserve exact stable sort order and tie-breaking");

        // 7. Merge sort NEAREST (limit=50 >= 120/4) & FURTHEST (limit=120) match reference stable sort bit-for-bit!
        List<Entity> merge50Nearest = SelectorRuntimeOps.selectEntitiesTyped(
                level, null, 0, 0, 0, SelectorPlan.parse("@e[sort=nearest,limit=50]"), false);
        assertEquals(expectedNearest.subList(0, 50), merge50Nearest,
                "Parallel merge sort NEAREST MUST preserve exact stable sort order");

        List<Entity> mergeAllFurthest = SelectorRuntimeOps.selectEntitiesTyped(
                level, null, 0, 0, 0, SelectorPlan.parse("@e[sort=furthest]"), false);
        assertEquals(expectedFurthest, mergeAllFurthest,
                "Parallel merge sort FURTHEST MUST preserve exact stable sort order");

        // 8. RANDOM single-pass reservoir & partial Fisher-Yates produce valid distinct elements
        Entity rand1 = SelectorRuntimeOps.selectSingleEntity(
                level, null, 0, 0, 0, SelectorPlan.parse("@e[sort=random,limit=1]"));
        assertNotNull(rand1);
        assertTrue(all.contains(rand1));

        List<Entity> rand10 = SelectorRuntimeOps.selectEntitiesTyped(
                level, null, 0, 0, 0, SelectorPlan.parse("@e[sort=random,limit=10]"), false);
        assertEquals(10, rand10.size());
        assertEquals(10, new HashSet<>(rand10).size(), "Partial Fisher-Yates MUST return distinct entities");

        // 9. Small-N insertion sort path (size <= 16) with ties preserves exact stable order
        StubTurboServer smallServer = newStubServer();
        SpatialStubLevel smallLevel = newSpatialLevel(smallServer, false);
        List<Entity> smallAll = new ArrayList<>();
        for (int i = 0; i < 12; i++) {
            Entity e = stubEntityAt(EntityType.MARKER, (i % 4) * 3.0, 0, 0, true);
            smallAll.add(e);
            addEntity(smallLevel, e);
        }
        List<Entity> smallExpNear = new ArrayList<>(smallAll);
        smallExpNear.sort(Comparator.comparingDouble(e -> e.distanceToSqr(0, 0, 0)));
        assertEquals(smallExpNear.subList(0, 8), SelectorRuntimeOps.selectEntitiesTyped(
                smallLevel, null, 0, 0, 0, SelectorPlan.parse("@e[sort=nearest,limit=8]"), false));
        List<Entity> smallExpFar = new ArrayList<>(smallAll);
        smallExpFar.sort(Comparator.comparingDouble((Entity e) -> e.distanceToSqr(0, 0, 0)).reversed());
        assertEquals(smallExpFar.subList(0, 8), SelectorRuntimeOps.selectEntitiesTyped(
                smallLevel, null, 0, 0, 0, SelectorPlan.parse("@e[sort=furthest,limit=8]"), false));
    }

    @Test
    void hasAnyEntityAndCountEntitiesWithPredicateFilterUseDirectSpatialCountingWithoutBailout() {
        StubTurboServer server = newStubServer();
        SpatialStubLevel level = newSpatialLevel(server, false);
        addEntity(level, stubEntityAt(EntityType.MARKER, 2, 0, 0, true));
        addEntity(level, stubEntityAt(EntityType.MARKER, 500, 0, 0, true));

        SelectorPlan predSel = SelectorPlan.parse("@e[predicate=battle_a:test_pred,distance=..10]");
        var compiled = SelectorRuntimeOps.compileSelector(level, predSel);
        assertTrue(compiled.fastPath);
        assertEquals(1, compiled.predicateFilters.size());

        level.resetCounters();
        assertFalse(SelectorRuntimeOps.hasAnyEntity(level, null, 0, 0, 0, predSel));
        assertEquals(1, level.spatialQueryCalls, "hasAnyEntity with predicate MUST use spatial counting directly");
        assertEquals(0, level.fullScanCalls);
        assertEquals(1, level.entitiesInspectedInSpatial, "Spatial AABB MUST prune distant entity before predicate eval");

        level.resetCounters();
        assertEquals(0, SelectorRuntimeOps.countEntities(level, null, 0, 0, 0, predSel));
        assertEquals(1, level.spatialQueryCalls, "countEntities with predicate MUST use spatial counting directly");
        assertEquals(0, level.fullScanCalls);
        assertEquals(1, level.entitiesInspectedInSpatial);
    }

    @Test
    void hoistedScoreObjectiveShortCircuitsMissingObjectivesWithZeroEntityScans() {
        StubTurboServer server = newStubServer();
        SpatialStubLevel level = newSpatialLevel(server, false);
        ServerScoreboard sb = new ServerScoreboard(null);
        Objective hpObj = sb.addObjective("hp", ObjectiveCriteria.DUMMY, Component.literal("hp"),
                ObjectiveCriteria.RenderType.INTEGER, false, null);
        level.scoreboard = sb;

        Entity low = stubEntityAt(EntityType.MARKER, 0, 0, 0, true);
        Entity mid = stubEntityAt(EntityType.MARKER, 1, 0, 0, true);
        Entity high = stubEntityAt(EntityType.MARKER, 2, 0, 0, true);
        sb.getOrCreatePlayerScore(low, hpObj).set(5);
        sb.getOrCreatePlayerScore(mid, hpObj).set(15);
        sb.getOrCreatePlayerScore(high, hpObj).set(25);
        addEntity(level, low);
        addEntity(level, mid);
        addEntity(level, high);

        // Missing objective: MUST hoist before scanning -> ZERO entities inspected!
        level.resetCounters();
        SelectorPlan missingScore = SelectorPlan.parse("@e[scores={does_not_exist=1..}]");
        assertTrue(SelectorRuntimeOps.selectEntitiesTyped(level, null, 0, 0, 0, missingScore, false).isEmpty());
        assertNull(SelectorRuntimeOps.selectSingleEntity(level, null, 0, 0, 0, missingScore));
        assertFalse(SelectorRuntimeOps.hasAnyEntity(level, null, 0, 0, 0, missingScore));
        assertEquals(0, SelectorRuntimeOps.countEntities(level, null, 0, 0, 0, missingScore));
        assertEquals(0, level.fullScanCalls, "Missing hoisted score objective MUST short-circuit before scanning entities");
        assertEquals(0, level.spatialQueryCalls);

        // Existing objective: accurately matches only mid (hp=15 in 10..20)
        SelectorPlan hpRange = SelectorPlan.parse("@e[scores={hp=10..20}]");
        assertEquals(List.of(mid), SelectorRuntimeOps.selectEntitiesTyped(level, null, 0, 0, 0, hpRange, false));
        assertSame(mid, SelectorRuntimeOps.selectSingleEntity(level, null, 0, 0, 0, hpRange));
        assertTrue(SelectorRuntimeOps.hasAnyEntity(level, null, 0, 0, 0, hpRange));
        assertEquals(1, SelectorRuntimeOps.countEntities(level, null, 0, 0, 0, hpRange));
    }

    static final class StubTurboServer extends DedicatedServer implements TurboServerAccess {
        TurboServerContext turboCtx;
        List<ServerLevel> stubLevels;

        StubTurboServer() {
            //? if >=1.21.9 {
            super(null, null, null, null, null, null, null);
            //? } else {
            //super(null, null, null, null, null, null, null, null);
            //? }
        }

        @Override
        public Iterable<ServerLevel> getAllLevels() {
            return stubLevels != null ? stubLevels : List.of();
        }

        @Override
        public TurboServerContext dpturbo$getServerContext() {
            return turboCtx;
        }
    }

    static final class SpatialStubLevel extends ServerLevel implements IndexedServerLevel {
        MinecraftServer stubServer;
        ServerScoreboard scoreboard;
        List<Entity> entities;
        ServerLevelEntityIndex entityIndex;
        boolean indexActive;
        int spatialQueryCalls;
        int fullScanCalls;
        int entitiesInspectedInSpatial;
        int entitiesInspectedInFullScan;
        AABB lastSpatialAabb;

        SpatialStubLevel() {
            //? if >=1.21.9 {
            super(null, null, null, null, null, null, false, 0L, List.of(), false, null);
            //? } else {
            //super(null, null, null, null, null, null, null, false, 0L, List.of(), false, null);
            //? }
        }

        void resetCounters() {
            spatialQueryCalls = 0;
            fullScanCalls = 0;
            entitiesInspectedInSpatial = 0;
            entitiesInspectedInFullScan = 0;
            lastSpatialAabb = null;
        }

        @Override public MinecraftServer getServer() { return stubServer; }
        @Override public ServerScoreboard getScoreboard() { return scoreboard; }
        @Override public List<ServerPlayer> players() { return List.of(); }
        @Override public ServerLevelEntityIndex dpturbo$getEntityIndex() { return entityIndex; }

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
        public Iterable<Entity> getAllEntities() {
            fullScanCalls++;
            List<Entity> list = entities != null ? entities : List.of();
            return () -> new Iterator<>() {
                int idx = 0;
                @Override public boolean hasNext() { return idx < list.size(); }
                @Override public Entity next() {
                    entitiesInspectedInFullScan++;
                    return list.get(idx++);
                }
            };
        }

        @Override
        public <T extends Entity> void getEntities(
                EntityTypeTest<Entity, T> typeTest,
                AABB aabb,
                Predicate<? super T> pred,
                List<? super T> out,
                int limit
        ) {
            spatialQueryCalls++;
            lastSpatialAabb = aabb;
            if (entities == null) return;
            for (int i = 0; i < entities.size(); i++) {
                Entity e = entities.get(i);
                T cast = typeTest.tryCast(e);
                if (cast != null && e.getBoundingBox().intersects(aabb)) {
                    entitiesInspectedInSpatial++;
                    if (pred.test(cast)) {
                        out.add(cast);
                        if (out.size() >= limit) return;
                    }
                }
            }
        }
    }

    static final class LegacyUnsafeStubLevel extends ServerLevel {
        List<Entity> entities;

        LegacyUnsafeStubLevel() {
            //? if >=1.21.9 {
            super(null, null, null, null, null, null, false, 0L, List.of(), false, null);
            //? } else {
            //super(null, null, null, null, null, null, null, false, 0L, List.of(), false, null);
            //? }
        }

        @Override public Iterable<Entity> getAllEntities() { return entities != null ? entities : List.of(); }
        @Override public List<ServerPlayer> players() { return List.of(); }
        @Override public MinecraftServer getServer() { return null; }
    }
}
