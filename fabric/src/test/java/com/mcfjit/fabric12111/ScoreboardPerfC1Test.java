package com.mcfjit.fabric12111;

import com.mcfjit.ir.model.CompareOp;
import com.mcfjit.ir.model.CompiledPath;
import com.mcfjit.ir.model.Expr;
import com.mcfjit.ir.model.ResourceId;
import com.mcfjit.ir.model.ScoreArithKind;
import com.mcfjit.ir.model.ScoreRange;
import com.mcfjit.ir.model.ScoreSlot;
import com.mcfjit.ir.model.SelectorPlan;
import com.mcfjit.ir.model.StateLoc;
import com.mcfjit.jit.abi.JitExecState;
import com.mcfjit.runtime.ScoreSlotTable;
import it.unimi.dsi.fastutil.objects.Reference2ObjectOpenHashMap;
import net.minecraft.SharedConstants;
import net.minecraft.nbt.CompoundTag;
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
import net.minecraft.world.level.storage.CommandStorage;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.scores.Objective;
import net.minecraft.world.scores.ReadOnlyScoreInfo;
import net.minecraft.world.scores.Score;
import net.minecraft.world.scores.ScoreAccess;
import net.minecraft.world.scores.ScoreHolder;
import net.minecraft.world.scores.Scoreboard;
import net.minecraft.world.scores.criteria.ObjectiveCriteria;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import sun.misc.Unsafe;

import java.lang.reflect.Field;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Predicate;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Battle C1 regression &amp; performance-contract tests for MC 1.21.x:
 * <ul>
 *   <li>Object-level invalidation ({@link TrackableScore}, {@link TrackablePlayerScores})</li>
 *   <li>Zero global generation wipe on mob deaths &amp; score resets</li>
 *   <li>Entity-first direct score cache &amp; {@code noScoreEpoch} negative cache</li>
 *   <li>Direct {@link Score} writes without {@code new ScoreAccess()} + {@code displayAutoUpdate} parity</li>
 *   <li>{@code scoreOpComplex} loop-invariant RHS hoisting &amp; single-source hoisting</li>
 *   <li>{@link SelectorRuntimeOps} multi-objective score-filter parity</li>
 * </ul>
 */
class ScoreboardPerfC1Test {

    private static Unsafe UNSAFE;
    private static int nextEntityId = 70_000;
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
        ServerRuntimeCaches.clearHeadlessCaches();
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

    private StubServer newStubServer() {
        StubServer s = alloc(StubServer.class);
        s.storage = new CountingCommandStorage();
        s.levels = new ArrayList<>();
        serversToClean.add(s);
        return s;
    }

    private StubLevel newStubLevel(StubServer server, ServerScoreboard sb) {
        StubLevel level = alloc(StubLevel.class);
        level.stubServer = server;
        level.stubScoreboard = sb;
        level.entities = new ArrayList<>();
        server.levels.add(level);
        return level;
    }

    private static MockCachedMarker newCachedEntity(String... tags) {
        MockCachedMarker e = alloc(MockCachedMarker.class);
        int id = nextEntityId++;
        UUID uuid = new UUID(0xC1L, id);
        setField(e, Entity.class, "id", id);
        setField(e, Entity.class, "uuid", uuid);
        setField(e, Entity.class, "stringUUID", uuid.toString());
        setField(e, Entity.class, "type", EntityType.MARKER);
        setField(e, Entity.class, "tags", new LinkedHashSet<>(Arrays.asList(tags)));
        setField(e, Entity.class, "position", Vec3.ZERO);
        setField(e, Entity.class, "bb", new AABB(0, 0, 0, 0, 0, 0));
        return e;
    }

    private static Entity newPlainEntity(String... tags) {
        Entity e = alloc(Marker.class);
        int id = nextEntityId++;
        UUID uuid = new UUID(0xC2L, id);
        setField(e, Entity.class, "id", id);
        setField(e, Entity.class, "uuid", uuid);
        setField(e, Entity.class, "stringUUID", uuid.toString());
        setField(e, Entity.class, "type", EntityType.MARKER);
        setField(e, Entity.class, "tags", new LinkedHashSet<>(Arrays.asList(tags)));
        setField(e, Entity.class, "position", Vec3.ZERO);
        setField(e, Entity.class, "bb", new AABB(0, 0, 0, 0, 0, 0));
        return e;
    }

    // ---- Tests ----

    @Test
    void objectLevelInvalidationAndZeroGlobalWipeOnMobDeathAndReset() {
        StubServer server = newStubServer();
        MockC1Scoreboard sb = new MockC1Scoreboard(server);
        StubLevel level = newStubLevel(server, sb);
        Objective pts = sb.addObjective("pts", ObjectiveCriteria.DUMMY, Component.literal("pts"),
                ObjectiveCriteria.RenderType.INTEGER, false, null);
        Objective hp = sb.addObjective("hp", ObjectiveCriteria.DUMMY, Component.literal("hp"),
                ObjectiveCriteria.RenderType.INTEGER, false, null);

        assertTrue(ScoreRuntimeOps.setNamedScoreChecked(level, "#a", "pts", 10));
        assertTrue(ScoreRuntimeOps.setNamedScoreChecked(level, "#b", "pts", 20));
        assertTrue(ScoreRuntimeOps.setNamedScoreChecked(level, "#c", "pts", 30));
        assertTrue(ScoreRuntimeOps.setNamedScoreChecked(level, "#c", "hp", 40));

        // Capture live Score & PlayerScores references
        MockTrackableScore scoreA = sb.rawScore("#a", pts);
        MockTrackableScore scoreB = sb.rawScore("#b", pts);
        MockTrackablePlayerScores psC = sb.rawPlayerScores("#c");
        MockTrackableScore scoreCPts = sb.rawScore("#c", pts);
        MockTrackableScore scoreCHp = sb.rawScore("#c", hp);
        assertNotNull(scoreA);
        assertNotNull(scoreB);
        assertNotNull(psC);
        assertFalse(scoreA.mcfjit$isRemoved());
        assertFalse(psC.mcfjit$isDetached());

        // Warm ScoreSlotTable for #a, #b, #c
        assertEquals(10, ScoreRuntimeOps.getNamedScore(level, "#a", "pts"));
        assertEquals(20, ScoreRuntimeOps.getNamedScore(level, "#b", "pts"));
        assertEquals(30, ScoreRuntimeOps.getNamedScore(level, "#c", "pts"));

        MockCachedMarker scoredMob = newCachedEntity();
        MockCachedMarker scorelessMob = newCachedEntity();
        assertTrue(ScoreRuntimeOps.setEntityScoreChecked(level, scoredMob, "pts", 99));
        MockTrackablePlayerScores mobPs = sb.rawPlayerScores(scoredMob.getScoreboardName());
        MockTrackableScore mobScore = sb.rawScore(scoredMob.getScoreboardName(), pts);

        long genBefore = sb.mcfjit$getObjectiveGeneration();

        // Simulate mob deaths (both scored and scoreless) AND single/all resets on fake players
        sb.simulateMobDeath(scoredMob);
        sb.simulateMobDeath(scorelessMob);
        sb.resetSinglePlayerScore(ScoreHolder.forNameOnly("#a"), pts);
        sb.resetAllPlayerScores(ScoreHolder.forNameOnly("#c"));

        // CRITICAL C1 GUARANTEE: objectiveGeneration MUST NOT bump on mob deaths or resets!
        assertEquals(genBefore, sb.mcfjit$getObjectiveGeneration(),
                "Mob deaths and score resets must NEVER bump objectiveGeneration");

        // Object-level invalidation flags must be set accurately
        assertTrue(mobPs.mcfjit$isDetached());
        assertTrue(mobScore.mcfjit$isRemoved());
        assertTrue(scoreA.mcfjit$isRemoved());
        assertFalse(scoreB.mcfjit$isRemoved());
        assertTrue(psC.mcfjit$isDetached());
        assertTrue(scoreCPts.mcfjit$isRemoved());
        assertTrue(scoreCHp.mcfjit$isRemoved());

        // Unrelated fake player #b MUST still hit ScoreSlotTable with ZERO HashMap lookups!
        sb.resetCounters();
        assertEquals(20, ScoreRuntimeOps.getNamedScore(level, "#b", "pts"));
        assertTrue(ScoreRuntimeOps.hasNamedScore(level, "#b", "pts"));
        assertEquals((1L << 32) | 20L, ScoreRuntimeOps.getNamedScorePacked(level, "#b", "pts"));
        assertTrue(ScoreRuntimeOps.setNamedScoreChecked(level, "#b", "pts", 25));
        assertEquals(25, ScoreRuntimeOps.getNamedScore(level, "#b", "pts"));
        assertEquals(0, sb.getPlayerScoreInfoCalls, "Unrelated #b must remain hot in ScoreSlotTable");
        assertEquals(0, sb.lookupPlayerScoresCalls, "Unrelated #b must remain hot in ScoreSlotTable");
        assertEquals(0, sb.getOrCreatePlayerScoreCalls, "Updating cached #b must not allocate ScoreAccess");

        // Removed #a and #c must detect mcfjit$isRemoved(), invalidate only their slots, and report absent
        ScoreSlotTable<ServerScoreboard, ScoreHolder, Objective, Score> cache =
                ServerRuntimeCaches.forLevel(level).scoreCache();
        assertEquals(0, ScoreRuntimeOps.getNamedScore(level, "#a", "pts"));
        assertEquals(-1, cache.findSlot("#a", "pts"), "Stale removed slot #a must be invalidated & scrubbed");
        assertFalse(ScoreRuntimeOps.hasNamedScore(level, "#a", "pts"));
        assertEquals(0L, ScoreRuntimeOps.getNamedScorePacked(level, "#c", "pts"));
        assertEquals(-1, cache.findSlot("#c", "pts"), "Stale removed slot #c must be invalidated & scrubbed");
        assertFalse(ScoreRuntimeOps.hasNamedScore(level, "#c", "hp"));

        // Re-setting #a creates a brand-new live Score that caches cleanly again
        assertTrue(ScoreRuntimeOps.setNamedScoreChecked(level, "#a", "pts", 77));
        MockTrackableScore scoreANew = sb.rawScore("#a", pts);
        assertNotSame(scoreA, scoreANew);
        assertFalse(scoreANew.mcfjit$isRemoved());
        sb.resetCounters();
        assertEquals(77, ScoreRuntimeOps.getNamedScore(level, "#a", "pts"));
        assertEquals(0, sb.getPlayerScoreInfoCalls);
    }

    @Test
    void entityDirectFastPathScoredHitScorelessNegativeHitAndZeroAllocWrites() {
        StubServer server = newStubServer();
        MockC1Scoreboard sb = new MockC1Scoreboard(server);
        StubLevel level = newStubLevel(server, sb);
        Objective pts = sb.addObjective("pts", ObjectiveCriteria.DUMMY, Component.literal("pts"),
                ObjectiveCriteria.RenderType.INTEGER, false, null);

        // Pre-populate an unrelated holder
        assertTrue(ScoreRuntimeOps.setNamedScoreChecked(level, "#existing", "pts", 1));

        MockCachedMarker e = newCachedEntity();
        sb.resetCounters();

        // 1. First read on scoreless entity misses once and installs NO_SCORES sentinel + newHolderEpoch
        assertFalse(ScoreRuntimeOps.hasEntityScore(level, e, "pts"));
        assertEquals(1, sb.lookupPlayerScoresCalls);
        assertSame(CachedScoreEntity.NO_SCORES, e.mcfjit$getCachedScores());
        assertEquals(sb.mcfjit$getNewHolderEpoch(), e.mcfjit$getNoScoreEpoch());

        // 2. Repeated reads on scoreless entity hit negative cache with ZERO HashMap lookups
        for (int i = 0; i < 50; i++) {
            assertFalse(ScoreRuntimeOps.hasEntityScore(level, e, "pts"));
            assertEquals(0, ScoreRuntimeOps.getEntityScore(level, e, "pts"));
        }
        assertEquals(1, sb.lookupPlayerScoresCalls, "Scoreless entity negative hits must do 0 HashMap lookups");

        // 3. Updating an existing holder (#existing) must NOT bump newHolderEpoch
        long epochBeforeUpdate = sb.mcfjit$getNewHolderEpoch();
        assertTrue(ScoreRuntimeOps.setNamedScoreChecked(level, "#existing", "pts", 2));
        assertEquals(epochBeforeUpdate, sb.mcfjit$getNewHolderEpoch());
        assertFalse(ScoreRuntimeOps.hasEntityScore(level, e, "pts"));
        assertEquals(1, sb.lookupPlayerScoresCalls, "Existing holder value update must not invalidate NO_SCORES");

        // 4. External score creation via ScoreHolder.forNameOnly(entityUUID) bumps newHolderEpoch!
        sb.getOrCreatePlayerScore(ScoreHolder.forNameOnly(e.getStringUUID()), pts).set(55);
        assertTrue(sb.mcfjit$getNewHolderEpoch() > epochBeforeUpdate);
        assertTrue(ScoreRuntimeOps.hasEntityScore(level, e, "pts"));
        assertEquals(55, ScoreRuntimeOps.getEntityScore(level, e, "pts"));
        assertInstanceOf(TrackablePlayerScores.class, e.mcfjit$getCachedScores());

        // 5. Repeat reads and writes on scored entity do ZERO HashMap lookups and ZERO ScoreAccess allocations!
        sb.resetCounters();
        for (int i = 0; i < 50; i++) {
            assertTrue(ScoreRuntimeOps.setEntityScoreChecked(level, e, "pts", 100 + i));
            assertEquals(100 + i, ScoreRuntimeOps.getEntityScore(level, e, "pts"));
            assertTrue(ScoreRuntimeOps.hasEntityScore(level, e, "pts"));
        }
        assertEquals(0, sb.lookupPlayerScoresCalls, "Scored entity fast path must do 0 HashMap lookups");
        assertEquals(0, sb.getOrCreatePlayerScoreCalls, "Direct entity write must not allocate ScoreAccess");
        assertEquals(50, sb.markDirtyCalls, "Untracked objective writes must markDirty on value change");
        assertEquals(0, sb.notifyScoreChangedCalls);

        // Writing the SAME value must NOT even call markDirty or notifyScoreChanged
        sb.resetCounters();
        assertTrue(ScoreRuntimeOps.setEntityScoreChecked(level, e, "pts", 149));
        assertEquals(0, sb.markDirtyCalls);
        assertEquals(0, sb.notifyScoreChangedCalls);

        // 6. Marking objective as tracked bumps objectiveGeneration -> next write notifies clients!
        sb.setTracked(pts, true);
        sb.resetCounters();
        assertTrue(ScoreRuntimeOps.setEntityScoreChecked(level, e, "pts", 200));
        assertEquals(0, sb.getOrCreatePlayerScoreCalls);
        assertEquals(1, sb.notifyScoreChangedCalls, "Tracked objective must notifyScoreChanged after startTracking");
        assertEquals(0, sb.markDirtyCalls);
    }

    @Test
    void entityInvalidationOnResetsRemoveObjectiveExternalResetAndSetUuid() {
        StubServer server = newStubServer();
        MockC1Scoreboard sb = new MockC1Scoreboard(server);
        StubLevel level = newStubLevel(server, sb);
        Objective objA = sb.addObjective("objA", ObjectiveCriteria.DUMMY, Component.literal("A"),
                ObjectiveCriteria.RenderType.INTEGER, false, null);
        Objective objB = sb.addObjective("objB", ObjectiveCriteria.DUMMY, Component.literal("B"),
                ObjectiveCriteria.RenderType.INTEGER, false, null);

        MockCachedMarker e = newCachedEntity();
        assertTrue(ScoreRuntimeOps.setEntityScoreChecked(level, e, "objA", 10));
        assertTrue(ScoreRuntimeOps.setEntityScoreChecked(level, e, "objB", 20));
        TrackablePlayerScores ps = (TrackablePlayerScores) e.mcfjit$getCachedScores();
        assertNotNull(ps);
        MockTrackableScore scoreA = sb.rawScore(e.getScoreboardName(), objA);
        MockTrackableScore scoreB = sb.rawScore(e.getScoreboardName(), objB);

        // 1. Reset non-last score (objA): PlayerScores stays attached, only scoreA is marked removed
        sb.resetSinglePlayerScore(e, objA);
        assertFalse(ps.mcfjit$isDetached());
        assertTrue(scoreA.mcfjit$isRemoved());
        assertFalse(scoreB.mcfjit$isRemoved());
        assertFalse(ScoreRuntimeOps.hasEntityScore(level, e, "objA"));
        assertEquals(20, ScoreRuntimeOps.getEntityScore(level, e, "objB"));

        // 2. Reset last remaining score (objB): PlayerScores MUST be detached & scoreB removed
        sb.resetSinglePlayerScore(e, objB);
        assertTrue(ps.mcfjit$isDetached());
        assertTrue(scoreB.mcfjit$isRemoved());
        assertFalse(ScoreRuntimeOps.hasEntityScore(level, e, "objB"));
        assertSame(CachedScoreEntity.NO_SCORES, e.mcfjit$getCachedScores());

        // 3. Re-score, then reset externally via ScoreHolder.forNameOnly(uuid)
        assertTrue(ScoreRuntimeOps.setEntityScoreChecked(level, e, "objA", 33));
        assertEquals(33, ScoreRuntimeOps.getEntityScore(level, e, "objA"));
        TrackablePlayerScores ps2 = (TrackablePlayerScores) e.mcfjit$getCachedScores();
        assertNotSame(ps, ps2);
        sb.resetAllPlayerScores(ScoreHolder.forNameOnly(e.getStringUUID()));
        assertTrue(ps2.mcfjit$isDetached());
        assertFalse(ScoreRuntimeOps.hasEntityScore(level, e, "objA"));
        assertEquals(0, ScoreRuntimeOps.getEntityScore(level, e, "objA"));

        // 4. Re-score, then removeObjective + recreate objective with identical name
        assertTrue(ScoreRuntimeOps.setEntityScoreChecked(level, e, "objA", 44));
        MockTrackableScore oldScoreA = sb.rawScore(e.getScoreboardName(), objA);
        long genBeforeRemove = sb.mcfjit$getObjectiveGeneration();
        sb.removeObjective(objA);
        assertTrue(oldScoreA.mcfjit$isRemoved());
        assertTrue(sb.mcfjit$getObjectiveGeneration() > genBeforeRemove);
        assertFalse(ScoreRuntimeOps.hasEntityScore(level, e, "objA"));
        assertEquals(0, ScoreRuntimeOps.getEntityScore(level, e, "objA"));

        sb.addObjective("objA", ObjectiveCriteria.DUMMY, Component.literal("A2"),
                ObjectiveCriteria.RenderType.INTEGER, false, null);
        assertFalse(ScoreRuntimeOps.hasEntityScore(level, e, "objA"),
                "Recreated objective with same name must not see old scores");

        // 5. setUUID clears cachedScores immediately so entity resolves scores for its new UUID
        MockCachedMarker e1 = newCachedEntity();
        MockCachedMarker e2 = newCachedEntity();
        assertTrue(ScoreRuntimeOps.setEntityScoreChecked(level, e1, "objB", 77));
        assertTrue(ScoreRuntimeOps.setEntityScoreChecked(level, e2, "objB", 88));
        assertEquals(77, ScoreRuntimeOps.getEntityScore(level, e1, "objB"));
        assertNotNull(e1.mcfjit$getCachedScores());

        e1.setUUID(e2.getUUID());
        assertNull(e1.mcfjit$getCachedScores(), "setUUID must clear mcfjit$cachedScores");
        assertEquals(88, ScoreRuntimeOps.getEntityScore(level, e1, "objB"));
    }

    @Test
    void directEntityWritePreservesDisplayAutoUpdateSemantics() {
        StubServer server = newStubServer();
        MockC1Scoreboard sb = new MockC1Scoreboard(server);
        StubLevel level = newStubLevel(server, sb);
        Objective autoObj = sb.addObjective("auto_obj", ObjectiveCriteria.DUMMY, Component.literal("Auto"),
                ObjectiveCriteria.RenderType.INTEGER, true, null);
        assertTrue(autoObj.displayAutoUpdate());

        MockCachedMarker e = newCachedEntity();
        e.customDisplay = Component.literal("Name1");
        assertTrue(ScoreRuntimeOps.setEntityScoreChecked(level, e, "auto_obj", 5));
        Score raw = sb.rawScore(e.getScoreboardName(), autoObj);
        assertNotNull(raw);
        assertEquals(Component.literal("Name1"), raw.display());

        // Changing display name and writing SAME numeric score must still update display & markDirty without ScoreAccess
        e.customDisplay = Component.literal("Name2");
        sb.resetCounters();
        assertTrue(ScoreRuntimeOps.setEntityScoreChecked(level, e, "auto_obj", 5));
        assertEquals(Component.literal("Name2"), raw.display());
        assertEquals(0, sb.getOrCreatePlayerScoreCalls);
        assertEquals(1, sb.markDirtyCalls);
    }

    @Test
    void checkScoreMatchesAndCompareRouteBothNamedAndEntityFastPaths() {
        StubServer server = newStubServer();
        MockC1Scoreboard sb = new MockC1Scoreboard(server);
        StubLevel level = newStubLevel(server, sb);
        Objective obj = sb.addObjective("pts", ObjectiveCriteria.DUMMY, Component.literal("pts"),
                ObjectiveCriteria.RenderType.INTEGER, false, null);

        MockCachedMarker ent = newCachedEntity();
        assertTrue(ScoreRuntimeOps.setNamedScoreChecked(level, "#p1", "pts", 15));
        assertTrue(ScoreRuntimeOps.setEntityScoreChecked(level, ent, "pts", 20));

        var namedP1 = new com.mcfjit.ir.model.ScoreHolder.Named("#p1");
        var namedAbsent = new com.mcfjit.ir.model.ScoreHolder.Named("#nobody");
        var wildcard = new com.mcfjit.ir.model.ScoreHolder.Named("*");
        var self = new com.mcfjit.ir.model.ScoreHolder.SelfEntity();

        // Warm caches then verify 0 HashMap lookups on repeat checkScoreMatches & checkScoreCompare
        assertEquals(1, ScoreRuntimeOps.checkScoreMatches(level, ent, 0, 0, 0, namedP1, "pts", ScoreRange.between(10, 20)));
        assertEquals(1, ScoreRuntimeOps.checkScoreMatches(level, ent, 0, 0, 0, self, "pts", ScoreRange.exact(20)));
        sb.resetCounters();
        assertEquals(1, ScoreRuntimeOps.checkScoreMatches(level, ent, 0, 0, 0, namedP1, "pts", ScoreRange.exact(15)));
        assertEquals(0, ScoreRuntimeOps.checkScoreMatches(level, ent, 0, 0, 0, namedP1, "pts", ScoreRange.exact(99)));
        assertEquals(1, ScoreRuntimeOps.checkScoreCompare(level, ent, 0, 0, 0, namedP1, "pts", CompareOp.LT.ordinal(), self, "pts"));
        assertEquals(0, ScoreRuntimeOps.checkScoreCompare(level, ent, 0, 0, 0, namedP1, "pts", CompareOp.GT.ordinal(), self, "pts"));
        assertEquals(0, sb.getPlayerScoreInfoCalls);
        assertEquals(0, sb.lookupPlayerScoresCalls);

        // Edge cases: missing objective (-1), wildcard (-1), absent score (0), absent LHS + missing RHS obj (-1!)
        assertEquals(-1, ScoreRuntimeOps.checkScoreMatches(level, ent, 0, 0, 0, wildcard, "pts", ScoreRange.exact(1)));
        assertEquals(-1, ScoreRuntimeOps.checkScoreMatches(level, ent, 0, 0, 0, namedP1, "missing_obj", ScoreRange.exact(1)));
        assertEquals(0, ScoreRuntimeOps.checkScoreMatches(level, ent, 0, 0, 0, namedAbsent, "pts", ScoreRange.exact(0)));
        assertEquals(-1, ScoreRuntimeOps.checkScoreCompare(
                level, ent, 0, 0, 0, namedAbsent, "pts", CompareOp.EQ.ordinal(), self, "missing_obj"),
                "Missing RHS objective must still return -1 even when LHS score is absent");

        // After resetting #p1, checkScoreMatches invalidates slot and returns 0
        sb.resetSinglePlayerScore(ScoreHolder.forNameOnly("#p1"), obj);
        assertEquals(0, ScoreRuntimeOps.checkScoreMatches(level, ent, 0, 0, 0, namedP1, "pts", ScoreRange.exact(15)));
    }

    @Test
    void scoreOpComplexHoistsLoopInvariantRhsAndUsesDirectFastPath() {
        StubServer server = newStubServer();
        MockC1Scoreboard sb = new MockC1Scoreboard(server);
        StubLevel level = newStubLevel(server, sb);
        sb.addObjective("score", ObjectiveCriteria.DUMMY, Component.literal("score"),
                ObjectiveCriteria.RenderType.INTEGER, false, null);
        sb.addObjective("step", ObjectiveCriteria.DUMMY, Component.literal("step"),
                ObjectiveCriteria.RenderType.INTEGER, false, null);
        sb.addObjective("ro", ObjectiveCriteria.HEALTH, Component.literal("ro"),
                ObjectiveCriteria.RenderType.HEARTS, false, null);

        List<MockCachedMarker> workers = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            MockCachedMarker m = newCachedEntity("worker");
            workers.add(m);
            level.entities.add(m);
            assertTrue(ScoreRuntimeOps.setEntityScoreChecked(level, m, "score", 10));
        }

        // Put rhs value 7 in CommandStorage and verify scoreOpComplex hoists evaluation ONCE across 20 entities
        CompoundTag storageTag = new CompoundTag();
        storageTag.putInt("delta", 7);
        server.storage.put("test:vars", storageTag);

        SelectorPlan workerSel = SelectorPlan.parse("@e[tag=worker]");
        ScoreSlot workerSlot = new ScoreSlot(new com.mcfjit.ir.model.ScoreHolder.Selected(workerSel), "score", true);
        Expr storageRhs = new Expr.Load(new StateLoc.Storage(ResourceId.parse("test:vars"), CompiledPath.parse("delta")));

        JitExecState state = new JitExecState();
        server.storage.getCalls.set(0);
        sb.resetCounters();
        ScoreRuntimeOps.scoreOpComplex(
                state, level, null, 0, 0, 0,
                workerSlot, ScoreArithKind.ADD.ordinal(), storageRhs, null, List.of());

        assertTrue(state.lastSuccess);
        assertEquals(20 * 17, state.lastResult);
        assertEquals(1, server.storage.getCalls.get(),
                "Loop-invariant storage RHS MUST be evaluated exactly once across all 20 dst entities");
        assertEquals(0, sb.getOrCreatePlayerScoreCalls,
                "Already-scored entities in scoreOpComplex must update directly without ScoreAccess");
        assertEquals(0, sb.lookupPlayerScoresCalls);
        for (MockCachedMarker m : workers) {
            assertEquals(17, ScoreRuntimeOps.getEntityScore(level, m, "score"));
        }

        // Const DIV by 0 must fail cleanly without modifying scores
        ScoreRuntimeOps.scoreOpComplex(
                state, level, null, 0, 0, 0,
                workerSlot, ScoreArithKind.DIV.ordinal(), Expr.Const.ofInt(0), null, List.of());
        assertFalse(state.lastSuccess);
        assertEquals(0, state.lastResult);
        assertEquals(17, ScoreRuntimeOps.getEntityScore(level, workers.get(0), "score"));

        // Read-only objective rejects write ops but allows RESET
        ScoreSlot roSlot = new ScoreSlot(new com.mcfjit.ir.model.ScoreHolder.Selected(workerSel), "ro", false);
        ScoreRuntimeOps.scoreOpComplex(
                state, level, null, 0, 0, 0,
                roSlot, ScoreArithKind.SET.ordinal(), Expr.Const.ofInt(5), null, List.of());
        assertFalse(state.lastSuccess);

        // Branch A: scoreboard players operation @e[tag=worker] score += #inc step (single-source hoisted!)
        assertTrue(ScoreRuntimeOps.setNamedScoreChecked(level, "#inc", "step", 3));
        Expr stepLoad = new Expr.Load(new StateLoc.Score(
                new ScoreSlot(new com.mcfjit.ir.model.ScoreHolder.Named("#inc"), "step", true)));
        sb.resetCounters();
        ScoreRuntimeOps.scoreOpComplex(
                state, level, null, 0, 0, 0,
                workerSlot, ScoreArithKind.ADD.ordinal(), stepLoad, null, List.of());
        assertTrue(state.lastSuccess);
        assertEquals(20 * 20, state.lastResult);
        assertEquals(0, sb.getOrCreatePlayerScoreCalls,
                "Branch A operation with existing dst & src scores must allocate 0 ScoreAccess");
        assertEquals(0, sb.lookupPlayerScoresCalls);
        for (MockCachedMarker m : workers) {
            assertEquals(20, ScoreRuntimeOps.getEntityScore(level, m, "score"));
        }
    }

    @Test
    void selectorRuntimeOpsMultiObjectiveScoreFilterParityAndFastNegativeReject() {
        StubServer server = newStubServer();
        MockC1Scoreboard sb = new MockC1Scoreboard(server);
        StubLevel level = newStubLevel(server, sb);
        Objective objA = sb.addObjective("a", ObjectiveCriteria.DUMMY, Component.literal("a"),
                ObjectiveCriteria.RenderType.INTEGER, false, null);
        Objective objB = sb.addObjective("b", ObjectiveCriteria.DUMMY, Component.literal("b"),
                ObjectiveCriteria.RenderType.INTEGER, false, null);
        Objective objC = sb.addObjective("c", ObjectiveCriteria.DUMMY, Component.literal("c"),
                ObjectiveCriteria.RenderType.INTEGER, false, null);

        // 50 scoreless entities + 10 scored entities with varied scores across 3 objectives
        List<MockCachedMarker> scoreless = new ArrayList<>();
        for (int i = 0; i < 50; i++) {
            MockCachedMarker m = newCachedEntity();
            scoreless.add(m);
            level.entities.add(m);
        }
        List<MockCachedMarker> expected = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            MockCachedMarker m = newCachedEntity();
            level.entities.add(m);
            ScoreRuntimeOps.setEntityScoreChecked(level, m, "a", 10 + i);      // matches 10..15 for i in 0..5
            ScoreRuntimeOps.setEntityScoreChecked(level, m, "b", i);           // matches ..4 for i in 0..4
            if (i % 2 == 0) {
                ScoreRuntimeOps.setEntityScoreChecked(level, m, "c", 1);       // matches 1.. for even i -> 0, 2, 4
            }
            if (i <= 4 && i % 2 == 0) {
                expected.add(m);
            }
        }

        SelectorPlan plan = SelectorPlan.parse("@e[scores={a=10..15,b=..4,c=1..}]");
        List<Entity> first = SelectorRuntimeOps.selectEntitiesTyped(level, null, 0, 0, 0, plan, false);
        assertEquals(expected, first);

        // Repeat selector scans MUST do ZERO HashMap lookups across all 60 entities!
        sb.resetCounters();
        for (int run = 0; run < 5; run++) {
            List<Entity> found = SelectorRuntimeOps.selectEntitiesTyped(level, null, 0, 0, 0, plan, false);
            assertEquals(expected, found);
            assertTrue(SelectorRuntimeOps.hasAnyEntity(level, null, 0, 0, 0, plan));
            assertEquals(expected.size(), SelectorRuntimeOps.countEntities(level, null, 0, 0, 0, plan));
        }
        assertEquals(0, sb.lookupPlayerScoresCalls,
                "Repeated multi-objective selector scans must hit entity direct & negative caches with 0 HashMap lookups");
        assertEquals(0, sb.getPlayerScoreInfoCalls);

        // External score addition to a previously scoreless entity makes it match immediately!
        MockCachedMarker promoted = scoreless.get(0);
        sb.getOrCreatePlayerScore(ScoreHolder.forNameOnly(promoted.getStringUUID()), objA).set(12);
        sb.getOrCreatePlayerScore(ScoreHolder.forNameOnly(promoted.getStringUUID()), objB).set(2);
        sb.getOrCreatePlayerScore(ScoreHolder.forNameOnly(promoted.getStringUUID()), objC).set(5);
        List<Entity> afterPromote = SelectorRuntimeOps.selectEntitiesTyped(level, null, 0, 0, 0, plan, false);
        assertEquals(expected.size() + 1, afterPromote.size());
        assertTrue(afterPromote.contains(promoted));

        // External reset removes it immediately!
        sb.resetSinglePlayerScore(ScoreHolder.forNameOnly(promoted.getStringUUID()), objC);
        List<Entity> afterReset = SelectorRuntimeOps.selectEntitiesTyped(level, null, 0, 0, 0, plan, false);
        assertEquals(expected, afterReset);
    }

    @Test
    void nonMixinVanillaScoreboardFallbackRemainsSound() {
        StubServer server = newStubServer();
        ServerScoreboard plainSb = new ServerScoreboard(server) {
            @Override public void onPlayerRemoved(ScoreHolder holder) {}
            @Override public void onPlayerScoreRemoved(ScoreHolder holder, Objective obj) {}
        };
        StubLevel level = newStubLevel(server, plainSb);
        plainSb.addObjective("p", ObjectiveCriteria.DUMMY, Component.literal("p"),
                ObjectiveCriteria.RenderType.INTEGER, false, null);

        Entity plainEnt = newPlainEntity("plain");
        level.entities.add(plainEnt);

        assertTrue(ScoreRuntimeOps.setNamedScoreChecked(level, "#n", "p", 11));
        assertEquals(11, ScoreRuntimeOps.getNamedScore(level, "#n", "p"));
        assertTrue(ScoreRuntimeOps.setEntityScoreChecked(level, plainEnt, "p", 22));
        assertEquals(22, ScoreRuntimeOps.getEntityScore(level, plainEnt, "p"));
        assertEquals(1, ScoreRuntimeOps.checkScoreMatches(
                level, plainEnt, 0, 0, 0, new com.mcfjit.ir.model.ScoreHolder.SelfEntity(), "p", ScoreRange.exact(22)));
        List<Entity> matched = SelectorRuntimeOps.selectEntitiesTyped(
                level, null, 0, 0, 0, SelectorPlan.parse("@e[tag=plain,scores={p=20..25}]"), false);
        assertEquals(List.of(plainEnt), matched);
    }

    // ---- Faithful C1 Duck-Interface Test Doubles ----

    private static final class MockTrackableScore extends Score implements TrackableScore {
        private boolean removed;

        @Override public boolean mcfjit$isRemoved() { return removed; }
        @Override public void mcfjit$markRemoved() { removed = true; }
    }

    private static final class MockTrackablePlayerScores implements TrackablePlayerScores {
        final Reference2ObjectOpenHashMap<Objective, Score> scores = new Reference2ObjectOpenHashMap<>(16, 0.5f);
        boolean detached;
        Scoreboard owner;

        MockTrackablePlayerScores(Scoreboard owner) {
            this.owner = owner;
        }

        @Override public Reference2ObjectOpenHashMap<Objective, Score> mcfjit$getScores() { return scores; }
        @Override public boolean mcfjit$isDetached() { return detached; }
        @Override public Scoreboard mcfjit$getOwner() { return owner; }
        @Override public void mcfjit$setOwner(Scoreboard owner) { this.owner = owner; }

        @Override
        public void mcfjit$markDetached() {
            this.detached = true;
            for (Score s : this.scores.values()) {
                if (s instanceof TrackableScore ts) {
                    ts.mcfjit$markRemoved();
                }
            }
        }
    }

    private static final class MockCachedMarker extends Marker implements CachedScoreEntity {
        private Object cachedScores;
        private long noScoreEpoch;
        Component customDisplay;

        MockCachedMarker() {
            super(EntityType.MARKER, null);
        }

        @Override public Object mcfjit$getCachedScores() { return cachedScores; }
        @Override public void mcfjit$setCachedScores(Object cachedScores) { this.cachedScores = cachedScores; }
        @Override public long mcfjit$getNoScoreEpoch() { return noScoreEpoch; }
        @Override public void mcfjit$setNoScoreEpoch(long epoch) { this.noScoreEpoch = epoch; }

        @Override
        public void setUUID(UUID uuid) {
            this.cachedScores = null;
            super.setUUID(uuid);
        }

        @Override
        public Component getDisplayName() {
            return customDisplay != null ? customDisplay : Component.literal(getStringUUID());
        }
    }

    /**
     * Faithful test double of {@link ServerScoreboard} with MixinScore / MixinPlayerScores /
     * MixinScoreboard / MixinServerScoreboard semantics plus invocation counters.
     */
    private static final class MockC1Scoreboard extends ServerScoreboard implements CachedServerScoreboard {
        private final Map<String, MockTrackablePlayerScores> map = new HashMap<>();
        private final Set<Objective> tracked = new HashSet<>();
        private long objectiveGeneration = 1L;
        private long newHolderEpoch = ScoreRuntimeOps.nextInitialHolderEpoch();

        int lookupPlayerScoresCalls;
        int getOrCreatePlayerScoreCalls;
        int getPlayerScoreInfoCalls;
        int markDirtyCalls;
        int notifyScoreChangedCalls;

        MockC1Scoreboard(MinecraftServer server) {
            super(server);
        }

        void resetCounters() {
            lookupPlayerScoresCalls = 0;
            getOrCreatePlayerScoreCalls = 0;
            getPlayerScoreInfoCalls = 0;
            markDirtyCalls = 0;
            notifyScoreChangedCalls = 0;
        }

        void setTracked(Objective obj, boolean isTracked) {
            if (isTracked) tracked.add(obj);
            else tracked.remove(obj);
            objectiveGeneration++;
        }

        void simulateMobDeath(Entity e) {
            resetAllPlayerScores(e);
        }

        MockTrackablePlayerScores rawPlayerScores(String holder) {
            return map.get(holder);
        }

        MockTrackableScore rawScore(String holder, Objective obj) {
            MockTrackablePlayerScores ps = map.get(holder);
            return ps == null ? null : (MockTrackableScore) ps.scores.get(obj);
        }

        @Override public long mcfjit$getGeneration() { return objectiveGeneration; }
        @Override public long mcfjit$getObjectiveGeneration() { return objectiveGeneration; }
        @Override public boolean mcfjit$isTracked(Objective objective) { return tracked.contains(objective); }
        @Override public void mcfjit$markDirty() { markDirtyCalls++; }
        @Override public void mcfjit$notifyScoreChanged(ScoreHolder h, Objective o, Score s) { notifyScoreChangedCalls++; }
        @Override public Map<String, ?> mcfjit$getPlayerScoresMap() { return map; }
        @Override public long mcfjit$getNewHolderEpoch() { return newHolderEpoch; }
        @Override public void mcfjit$bumpNewHolderEpoch() { newHolderEpoch++; }

        @Override
        public TrackablePlayerScores mcfjit$lookupPlayerScores(String holderName) {
            lookupPlayerScoresCalls++;
            return holderName == null ? null : map.get(holderName);
        }

        @Override
        public ReadOnlyScoreInfo getPlayerScoreInfo(ScoreHolder holder, Objective objective) {
            getPlayerScoreInfoCalls++;
            MockTrackablePlayerScores ps = map.get(holder.getScoreboardName());
            return ps == null ? null : ps.scores.get(objective);
        }

        @Override
        public ScoreAccess getOrCreatePlayerScore(ScoreHolder holder, Objective objective, boolean forceWritable) {
            getOrCreatePlayerScoreCalls++;
            boolean canModify = forceWritable || !objective.getCriteria().isReadOnly();
            String name = holder.getScoreboardName();
            MockTrackablePlayerScores ps = map.get(name);
            if (ps == null) {
                ps = new MockTrackablePlayerScores(this);
                map.put(name, ps);
                newHolderEpoch++;
            }
            MockTrackableScore existing = (MockTrackableScore) ps.scores.get(objective);
            final boolean[] created = {false};
            final MockTrackableScore score;
            if (existing == null) {
                score = new MockTrackableScore();
                ps.scores.put(objective, score);
                created[0] = true;
            } else {
                score = existing;
            }
            return new ScoreAccess() {
                @Override public int get() { return score.value(); }
                @Override public void set(int val) {
                    if (!canModify) throw new IllegalStateException("Cannot modify read-only score");
                    boolean dirty = created[0];
                    if (objective.displayAutoUpdate()) {
                        Component dn = holder.getDisplayName();
                        if (dn != null && !dn.equals(score.display())) {
                            score.display(dn);
                            dirty = true;
                        }
                    }
                    if (val != score.value()) {
                        score.value(val);
                        dirty = true;
                    }
                    if (dirty) {
                        if (tracked.contains(objective)) notifyScoreChangedCalls++;
                        else markDirtyCalls++;
                    }
                }
                @Override public boolean locked() { return score.isLocked(); }
                @Override public void unlock() { score.setLocked(false); }
                @Override public void lock() { score.setLocked(true); }
                @Override public Component display() { return score.display(); }
                @Override public void display(Component c) { score.display(c); }
                @Override public void numberFormatOverride(net.minecraft.network.chat.numbers.NumberFormat nf) {
                    score.numberFormat(nf);
                }
            };
        }

        @Override
        public void resetAllPlayerScores(ScoreHolder holder) {
            MockTrackablePlayerScores removed = map.remove(holder.getScoreboardName());
            if (removed != null) {
                removed.mcfjit$markDetached();
            }
        }

        @Override
        public void resetSinglePlayerScore(ScoreHolder holder, Objective objective) {
            String name = holder.getScoreboardName();
            MockTrackablePlayerScores ps = map.get(name);
            if (ps != null) {
                Score removed = ps.scores.remove(objective);
                if (removed instanceof TrackableScore ts) {
                    ts.mcfjit$markRemoved();
                }
                if (ps.scores.isEmpty()) {
                    ps.mcfjit$markDetached();
                    map.remove(name);
                }
            }
        }

        @Override
        public void removeObjective(Objective objective) {
            for (MockTrackablePlayerScores ps : map.values()) {
                Score removed = ps.scores.remove(objective);
                if (removed instanceof TrackableScore ts) {
                    ts.mcfjit$markRemoved();
                }
            }
            super.removeObjective(objective);
        }

        @Override
        public void onObjectiveAdded(Objective objective) {
            objectiveGeneration++;
        }

        @Override
        public void onObjectiveRemoved(Objective objective) {
            tracked.remove(objective);
            objectiveGeneration++;
        }

        @Override public void onPlayerRemoved(ScoreHolder holder) {}
        @Override public void onPlayerScoreRemoved(ScoreHolder holder, Objective obj) {}
    }

    private static final class CountingCommandStorage extends CommandStorage {
        final Map<String, CompoundTag> data = new HashMap<>();
        final AtomicInteger getCalls = new AtomicInteger();

        CountingCommandStorage() {
            super(null);
        }

        void put(String id, CompoundTag tag) {
            data.put(id, tag);
        }

        @Override
        public CompoundTag get(net.minecraft.resources.Identifier id) {
            getCalls.incrementAndGet();
            return data.getOrDefault(id.toString(), new CompoundTag());
        }
    }

    private static final class StubServer extends DedicatedServer {
        CountingCommandStorage storage;
        List<ServerLevel> levels;

        StubServer() {
            //? if >=1.21.9 {
            super(null, null, null, null, null, null, null);
            //? } else {
            //super(null, null, null, null, null, null, null, null);
            //? }
        }

        @Override
        public CommandStorage getCommandStorage() {
            return storage;
        }

        @Override
        public Iterable<ServerLevel> getAllLevels() {
            return levels != null ? levels : List.of();
        }
    }

    private static final class StubLevel extends ServerLevel {
        MinecraftServer stubServer;
        ServerScoreboard stubScoreboard;
        List<Entity> entities;

        StubLevel() {
            //? if >=1.21.9 {
            super(null, null, null, null, null, null, false, 0L, List.of(), false, null);
            //? } else {
            //super(null, null, null, null, null, null, null, false, 0L, List.of(), false, null);
            //? }
        }

        @Override public MinecraftServer getServer() { return stubServer; }
        @Override public ServerScoreboard getScoreboard() { return stubScoreboard; }
        @Override public List<ServerPlayer> players() { return List.of(); }
        @Override public Iterable<Entity> getAllEntities() { return entities != null ? entities : List.of(); }

        @Override
        public <T extends Entity> void getEntities(
                EntityTypeTest<Entity, T> typeTest,
                AABB aabb,
                Predicate<? super T> pred,
                List<? super T> out,
                int limit
        ) {
            if (entities == null) return;
            for (Entity e : entities) {
                T cast = typeTest.tryCast(e);
                if (cast != null && e.getBoundingBox().intersects(aabb) && pred.test(cast)) {
                    out.add(cast);
                    if (out.size() >= limit) return;
                }
            }
        }
    }

    @Test
    void deCache_linkedNamedScoreSlotAndConstPoolLinking() {
        StubServer server = newStubServer();
        MockC1Scoreboard sb = new MockC1Scoreboard(server);
        StubLevel level = newStubLevel(server, sb);
        ServerJitManager mgr = ServerJitManager.getOrCreate(server);
        try {
            // 1. LinkedNamedScoreSlot handles absent objective -> present -> update -> removal -> re-add -> fake-player negative cache
            Object linked = ScoreRuntimeOps.linkConstPoolEntry(new com.mcfjit.jit.abi.NamedScoreRef("#hero", "pts"));
            assertTrue(linked instanceof ScoreRuntimeOps.LinkedNamedScoreSlot);
            assertFalse(ScoreRuntimeOps.hasNamedScoreSlot(level, linked));
            assertEquals(0, ScoreRuntimeOps.getNamedScoreSlot(level, linked));
            assertEquals(0L, ScoreRuntimeOps.getNamedScorePackedSlot(level, linked));
            assertFalse(ScoreRuntimeOps.setNamedScoreCheckedSlot(level, linked, 42));
            assertEquals(0, ScoreRuntimeOps.resetNamedScoreSlot(level, linked));

            Objective pts = sb.addObjective("pts", ObjectiveCriteria.DUMMY, Component.literal("pts"),
                    ObjectiveCriteria.RenderType.INTEGER, false, null);
            assertFalse(ScoreRuntimeOps.hasNamedScoreSlot(level, linked));
            assertEquals(0, ScoreRuntimeOps.getNamedScoreSlot(level, linked));

            // Writing directly through slot populates binding and tracks mutations without ScoreSlotTable
            assertTrue(ScoreRuntimeOps.setNamedScoreCheckedSlot(level, linked, 17));
            assertTrue(ScoreRuntimeOps.hasNamedScoreSlot(level, linked));
            assertEquals(17, ScoreRuntimeOps.getNamedScoreSlot(level, linked));
            assertEquals((1L << 32) | 17L, ScoreRuntimeOps.getNamedScorePackedSlot(level, linked));

            assertTrue(ScoreRuntimeOps.setNamedScoreCheckedSlot(level, linked, 99));
            assertEquals(99, ScoreRuntimeOps.getNamedScoreSlot(level, linked));

            // Reset invalidates via nonUuidInsertEpoch negative cache; re-setting via sb invalidates negative cache
            assertEquals(1, ScoreRuntimeOps.resetNamedScoreSlot(level, linked));
            assertFalse(ScoreRuntimeOps.hasNamedScoreSlot(level, linked));
            assertEquals(0L, ScoreRuntimeOps.getNamedScorePackedSlot(level, linked));

            // Single-score removal marks TrackableScore removed -> slot detects immediately
            assertTrue(ScoreRuntimeOps.setNamedScoreCheckedSlot(level, linked, 55));
            assertEquals(55, ScoreRuntimeOps.getNamedScoreSlot(level, linked));
            sb.resetSinglePlayerScore(ScoreHolder.forNameOnly("#hero"), pts);
            assertFalse(ScoreRuntimeOps.hasNamedScoreSlot(level, linked));
            assertEquals(0, ScoreRuntimeOps.getNamedScoreSlot(level, linked));

            // ensureNamedScorePresentSlot materializes 0
            ScoreRuntimeOps.ensureNamedScorePresentSlot(level, linked);
            assertTrue(ScoreRuntimeOps.hasNamedScoreSlot(level, linked));
            assertEquals(0, ScoreRuntimeOps.getNamedScoreSlot(level, linked));

            // Objective removal bumps objGen -> slot falls back to objAbsent cleanly
            sb.removeObjective(pts);
            assertFalse(ScoreRuntimeOps.hasNamedScoreSlot(level, linked));
            assertEquals(0, ScoreRuntimeOps.getNamedScoreSlot(level, linked));

            // Read-only objective (HEALTH) refuses writes
            Objective ro = sb.addObjective("ro_health", ObjectiveCriteria.HEALTH, Component.literal("ro"),
                    ObjectiveCriteria.RenderType.INTEGER, false, null);
            Object roLinked = ScoreRuntimeOps.linkConstPoolEntry(new com.mcfjit.jit.abi.NamedScoreRef("#hero", "ro_health"));
            assertFalse(ScoreRuntimeOps.setNamedScoreCheckedSlot(level, roLinked, 5));
            ScoreRuntimeOps.ensureNamedScorePresentSlot(level, roLinked);
            assertTrue(ScoreRuntimeOps.hasNamedScoreSlot(level, roLinked));
            assertEquals(0, ScoreRuntimeOps.getNamedScoreSlot(level, roLinked));
            sb.removeObjective(ro);

            // 2. ShadowSpillMeta.copyForLinking attaches direct-linked flush slot handles
            var ps = new com.mcfjit.ir.lower.PromotedSlot(
                    0, new ScoreSlot(new com.mcfjit.ir.model.ScoreHolder.Named("#s"), "pts", true), "#s", "pts");
            var rawMeta = com.mcfjit.jit.abi.ShadowSpillMeta.create(List.of(ps), 1L, 1L);
            var linkedMeta = (com.mcfjit.jit.abi.ShadowSpillMeta) ScoreRuntimeOps.linkConstPoolEntry(rawMeta);
            assertNotSame(rawMeta, linkedMeta);
            assertNotNull(rawMeta.linkedFlushSlots);
            assertEquals(1, rawMeta.linkedFlushSlots.length);
            assertTrue(rawMeta.linkedFlushSlots[0] instanceof com.mcfjit.jit.abi.NamedScoreRef);
            assertNotNull(linkedMeta.linkedFlushSlots);
            assertEquals(1, linkedMeta.linkedFlushSlots.length);
            assertTrue(linkedMeta.linkedFlushSlots[0] instanceof ScoreRuntimeOps.LinkedNamedScoreSlot);

            // 3. PredicateRuntimeBridge & BlockRuntimeOps embed constant specs directly in classData
            ServerRuntimeCaches caches = mgr.caches();
            Object biomeLinked = PredicateRuntimeBridge.linkConstPoolEntry(
                    caches, new com.mcfjit.ir.model.PredicateSpecs.BiomeSetSpec(List.of("minecraft:plains")));
            assertTrue(biomeLinked instanceof PredicateRuntimeBridge.ResolvedBiomeSet);
            Object effLinked = PredicateRuntimeBridge.linkConstPoolEntry(
                    caches, new com.mcfjit.ir.model.PredicateSpecs.EffectListSpec(List.of("minecraft:speed")));
            assertTrue(effLinked instanceof Optional<?>);
            Object blockLinked = PredicateRuntimeBridge.linkConstPoolEntry(
                    caches, new com.mcfjit.ir.model.PredicateSpecs.BlockSetSpec(List.of("minecraft:stone"), List.of(), Map.of()));
            assertTrue(blockLinked instanceof PredicateRuntimeBridge.ResolvedBlockSet);
            Object namedPredSlot = PredicateRuntimeBridge.linkConstPoolEntry(
                    caches, new com.mcfjit.ir.model.PredicateCacheSlot(ResourceId.parse("ns:p")));
            assertTrue(namedPredSlot instanceof PredicateRuntimeBridge.LinkedNamedPredicateSlot);
            Object inlinePredSlot = PredicateRuntimeBridge.linkConstPoolEntry(
                    caches, new com.mcfjit.ir.model.PredicateCacheSlot("{\"condition\":\"minecraft:weather_check\",\"raining\":true}"));
            assertTrue(inlinePredSlot instanceof PredicateRuntimeBridge.LinkedInlinePredicateSlot);
            Object matcherLinked = BlockRuntimeOps.linkConstPoolEntry(
                    caches, com.mcfjit.ir.model.BlockMatcher.parse("minecraft:stone"));
            assertTrue(matcherLinked instanceof BlockRuntimeOps.ResolvedBlockMatcher);
            Object nbtPredLinked = PredicateRuntimeBridge.linkConstPoolEntry(
                    caches, new com.mcfjit.ir.model.PredicateSpecs.EntityNbtSpec("{Tags:[\"boss\"]}"));
            assertTrue(nbtPredLinked instanceof java.util.function.Predicate<?>);
            assertFalse(PredicateRuntimeBridge.predEntityNbt(null, nbtPredLinked));
        } finally {
            ServerJitManager.shutdown(server);
        }
    }
}
