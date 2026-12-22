package com.mcfjit.runtime;

import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

class ScoreSlotTableTest {

    private static final class FakeBoard {
        final Map<String, FakeObjective> objectives = new HashMap<>();

        FakeObjective getObjective(String name) {
            return objectives.get(name);
        }
    }

    private record FakeHolder(String name) {}

    private record FakeObjective(String name, boolean readOnly) {}

    private static final class FakeScore {
        int value;

        FakeScore(int value) {
            this.value = value;
        }
    }

    @Test
    void putFindAndObjectiveFastPath() {
        AtomicLong epoch = new AtomicLong(1L);
        ScoreSlotTable<FakeBoard, FakeHolder, FakeObjective, FakeScore> table = new ScoreSlotTable<>(epoch);

        FakeBoard sb = new FakeBoard();
        FakeObjective obj = new FakeObjective("pts", false);
        sb.objectives.put("pts", obj);
        FakeHolder holder = new FakeHolder("#alice");
        FakeScore score = new FakeScore(42);

        table.ensureValid(sb, 10L);
        assertEquals(-1, table.findSlot("#alice", "pts"));

        AtomicInteger loaderCalls = new AtomicInteger();
        FakeObjective loaded1 = table.getObjectiveFast(sb, "pts", (b, n) -> {
            loaderCalls.incrementAndGet();
            return b.getObjective(n);
        });
        FakeObjective loaded2 = table.getObjectiveFast(sb, "pts", (b, n) -> {
            loaderCalls.incrementAndGet();
            return b.getObjective(n);
        });
        assertSame(obj, loaded1);
        assertSame(obj, loaded2);
        assertEquals(1, loaderCalls.get(), "Objective lookup must hit direct-mapped cache on second access");
        assertSame(obj, table.getCachedObjective("pts"));

        table.put("#alice", "pts", holder, obj, score, true, false);
        int idx = table.findSlot("#alice", "pts");
        assertTrue(idx >= 0);
        assertSame(score, table.scoreAt(idx));
        assertSame(holder, table.holderAt(idx));
        assertSame(obj, table.objectiveAt(idx));
        assertTrue(table.isTrackedAt(idx));
        assertFalse(table.isReadOnlyAt(idx));
        assertEquals("#alice", table.holderNameAt(idx));
        assertEquals("pts", table.objectiveNameAt(idx));

        // Update same key in-place
        FakeScore updated = new FakeScore(99);
        table.put("#alice", "pts", holder, obj, updated, false, true);
        int idx2 = table.findSlot("#alice", "pts");
        assertEquals(idx, idx2);
        assertSame(updated, table.scoreAt(idx2));
        assertFalse(table.isTrackedAt(idx2));
        assertTrue(table.isReadOnlyAt(idx2));
    }

    @Test
    void generationBumpIsO1AndPeriodicScrubClearsStaleRefs() {
        AtomicLong epoch = new AtomicLong(1L);
        ScoreSlotTable<FakeBoard, FakeHolder, FakeObjective, FakeScore> table = new ScoreSlotTable<>(epoch);

        FakeBoard sb = new FakeBoard();
        FakeObjective obj = new FakeObjective("pts", false);
        FakeHolder holder = new FakeHolder("#p");
        FakeScore score = new FakeScore(7);

        table.ensureValid(sb, 1L);
        table.put("#p", "pts", holder, obj, score, false, false);
        table.putObjective("pts", obj);
        int idx = table.findSlot("#p", "pts");
        assertTrue(idx >= 0);

        // Single generation bump invalidates logical lookup in O(1) without scrubbing arrays yet
        table.ensureValid(sb, 2L);
        assertEquals(-1, table.findSlot("#p", "pts"));
        assertNull(table.getCachedObjective("pts"));
        assertSame(score, table.scoreAt(idx), "O(1) generation bump must NOT zero 16K arrays on every single bump");
        assertEquals(1, table.genBumpsSinceScrub());

        // Bumping up to GEN_BUMPS_BEFORE_SCRUB triggers a full scrub of all strong refs
        for (int g = 3; g <= ScoreSlotTable.GEN_BUMPS_BEFORE_SCRUB + 1; g++) {
            table.ensureValid(sb, g);
        }
        assertNull(table.scoreAt(idx), "Periodic scrub must null stale Score refs after GEN_BUMPS_BEFORE_SCRUB bumps");
        assertNull(table.holderAt(idx));
        assertNull(table.objectiveAt(idx));
        assertEquals(0, table.genBumpsSinceScrub());
    }

    @Test
    void epochBumpScoreboardSwitchAndClearAllScrubEveryReference() {
        AtomicLong epoch = new AtomicLong(1L);
        ScoreSlotTable<FakeBoard, FakeHolder, FakeObjective, FakeScore> table = new ScoreSlotTable<>(epoch);

        FakeBoard sb1 = new FakeBoard();
        FakeBoard sb2 = new FakeBoard();
        FakeObjective obj = new FakeObjective("obj", false);
        FakeHolder holder = new FakeHolder("#h");
        FakeScore score = new FakeScore(1);

        table.ensureValid(sb1, 1L);
        table.put("#h", "obj", holder, obj, score, false, false);
        table.putObjective("obj", obj);
        assertTrue(table.hasAnyRetainedRef());

        // Epoch bump scrubs all 7 arrays immediately
        epoch.incrementAndGet();
        table.ensureValid(sb1, 1L);
        assertEquals(-1, table.findSlot("#h", "obj"));
        assertNull(table.getCachedObjective("obj"));
        table.clearAll();
        assertFalse(table.hasAnyRetainedRef(), "clearAll() must release EVERY strong reference including lastSb");

        // Scoreboard switch scrubs previous board's references immediately
        table.ensureValid(sb1, 5L);
        table.put("#h", "obj", holder, obj, score, false, false);
        int idx = table.findSlot("#h", "obj");
        table.ensureValid(sb2, 5L);
        assertEquals(-1, table.findSlot("#h", "obj"));
        assertNull(table.scoreAt(idx), "Switching scoreboard identity must scrub prior scoreboard refs");
        assertSame(sb2, table.lastScoreboard());

        // Min-value generation sentinel forces immediate scrub
        table.put("#h", "obj", holder, obj, score, false, false);
        table.ensureValid(sb2, Long.MIN_VALUE);
        assertNull(table.scoreAt(idx));
    }

    @Test
    void linearProbingResolvesHashCollisionsUpToProbeLimit() {
        ScoreSlotTable<FakeBoard, FakeHolder, FakeObjective, FakeScore> table = new ScoreSlotTable<>();
        FakeBoard sb = new FakeBoard();
        FakeObjective obj = new FakeObjective("c", false);
        table.ensureValid(sb, 1L);

        // Two distinct strings with identical hashCode ("Aa" and "BB" both hash to 2112)
        FakeHolder h1 = new FakeHolder("Aa");
        FakeHolder h2 = new FakeHolder("BB");
        FakeScore s1 = new FakeScore(10);
        FakeScore s2 = new FakeScore(20);

        table.put("Aa", "c", h1, obj, s1, false, false);
        table.put("BB", "c", h2, obj, s2, false, false);

        int idx1 = table.findSlot("Aa", "c");
        int idx2 = table.findSlot("BB", "c");
        assertTrue(idx1 >= 0);
        assertTrue(idx2 >= 0);
        assertNotEquals(idx1, idx2);
        assertSame(s1, table.scoreAt(idx1));
        assertSame(s2, table.scoreAt(idx2));
    }

    @Test
    void invalidateSlotAtPreservesLinearProbeChainsAndPreventsDuplicates() {
        ScoreSlotTable<FakeBoard, FakeHolder, FakeObjective, FakeScore> table = new ScoreSlotTable<>();
        FakeBoard sb = new FakeBoard();
        FakeObjective obj = new FakeObjective("c", false);
        table.ensureValid(sb, 1L);

        // 4 distinct strings with identical hashCode ("AaAa", "AaBB", "BBAa", "BBBB")
        String k0 = "AaAa";
        String k1 = "AaBB";
        String k2 = "BBAa";
        String k3 = "BBBB";
        assertEquals(k0.hashCode(), k1.hashCode());
        assertEquals(k0.hashCode(), k2.hashCode());
        assertEquals(k0.hashCode(), k3.hashCode());

        FakeScore s0 = new FakeScore(1);
        FakeScore s1 = new FakeScore(2);
        FakeScore s2 = new FakeScore(3);
        FakeScore s3 = new FakeScore(4);

        table.put(k0, "c", new FakeHolder(k0), obj, s0, false, false);
        table.put(k1, "c", new FakeHolder(k1), obj, s1, false, false);
        table.put(k2, "c", new FakeHolder(k2), obj, s2, false, false);

        int idx0 = table.findSlot(k0, "c");
        int idx1 = table.findSlot(k1, "c");
        int idx2 = table.findSlot(k2, "c");
        assertTrue(idx0 >= 0 && idx1 >= 0 && idx2 >= 0);

        // Invalidating slot 0 MUST scrub its refs without breaking probe lookup of slot 1 and slot 2
        table.invalidateSlotAt(idx0);
        assertEquals(-1, table.findSlot(k0, "c"));
        assertNull(table.scoreAt(idx0));
        assertNull(table.holderAt(idx0));
        assertNull(table.objectiveAt(idx0));
        assertEquals(Long.MIN_VALUE, table.slotGenAt(idx0));

        assertEquals(idx1, table.findSlot(k1, "c"));
        assertEquals(idx2, table.findSlot(k2, "c"));
        assertSame(s1, table.scoreAt(idx1));
        assertSame(s2, table.scoreAt(idx2));

        // Updating k2 after idx0 was invalidated MUST update idx2 in-place (NOT create a duplicate at idx0!)
        FakeScore s2Updated = new FakeScore(33);
        table.put(k2, "c", new FakeHolder(k2), obj, s2Updated, true, false);
        assertEquals(idx2, table.findSlot(k2, "c"));
        assertSame(s2Updated, table.scoreAt(idx2));
        assertTrue(table.isTrackedAt(idx2));
        assertNull(table.scoreAt(idx0), "Updating existing later probe slot must NOT duplicate into freed slot 0");

        // Inserting a new colliding key k3 reuses freed slot idx0 while keeping k1 and k2 intact
        table.put(k3, "c", new FakeHolder(k3), obj, s3, false, true);
        assertEquals(idx0, table.findSlot(k3, "c"));
        assertEquals(idx1, table.findSlot(k1, "c"));
        assertEquals(idx2, table.findSlot(k2, "c"));
        assertSame(s3, table.scoreAt(idx0));
        assertSame(s1, table.scoreAt(idx1));
        assertSame(s2Updated, table.scoreAt(idx2));
    }

    @Test
    void objectiveMetadataCacheStoresTrackedAndReadOnlyAndRejectsMetadataLessEntries() {
        ScoreSlotTable<FakeBoard, FakeHolder, FakeObjective, FakeScore> table = new ScoreSlotTable<>();
        FakeBoard sb = new FakeBoard();
        FakeObjective trackedRw = new FakeObjective("tracked_rw", false);
        FakeObjective untrackedRo = new FakeObjective("untracked_ro", true);
        sb.objectives.put("tracked_rw", trackedRw);
        sb.objectives.put("untracked_ro", untrackedRo);

        table.ensureValid(sb, 5L);

        // Metadata-less putObjective / getObjectiveFast must NOT falsely hit findObjectiveMetaSlot
        assertSame(trackedRw, table.getObjectiveFast(sb, "tracked_rw", FakeBoard::getObjective));
        assertSame(trackedRw, table.getCachedObjective("tracked_rw"));
        assertEquals(-1, table.findObjectiveMetaSlot("tracked_rw"),
                "Metadata-less cache entry must not report stale tracked/readOnly flags");

        // Populating with explicit metadata enables single-lookup Objective + tracked + readOnly access
        int idxTracked = table.putObjective("tracked_rw", trackedRw, true, false);
        assertTrue(idxTracked >= 0);
        assertEquals(idxTracked, table.findObjectiveMetaSlot("tracked_rw"));
        assertSame(trackedRw, table.objectiveCacheAt(idxTracked));
        assertTrue(table.isObjectiveTrackedAt(idxTracked));
        assertFalse(table.isObjectiveReadOnlyAt(idxTracked));

        int idxRo = table.putObjective("untracked_ro", untrackedRo, false, true);
        assertTrue(idxRo >= 0);
        assertEquals(idxRo, table.findObjectiveMetaSlot("untracked_ro"));
        assertSame(untrackedRo, table.objectiveCacheAt(idxRo));
        assertFalse(table.isObjectiveTrackedAt(idxRo));
        assertTrue(table.isObjectiveReadOnlyAt(idxRo));

        // Null objective returns -1 cleanly
        assertEquals(-1, table.putObjective("missing", null, false, false));

        // Generation bump invalidates objective metadata slots in O(1)
        table.ensureValid(sb, 6L);
        assertEquals(-1, table.findObjectiveMetaSlot("tracked_rw"));
        assertEquals(-1, table.findObjectiveMetaSlot("untracked_ro"));

        // Re-populating after clearAll works cleanly
        table.clearAll();
        table.ensureValid(sb, 7L);
        assertEquals(-1, table.findObjectiveMetaSlot("tracked_rw"));
        int idxAgain = table.putObjective("tracked_rw", trackedRw, false, false);
        assertEquals(idxAgain, table.findObjectiveMetaSlot("tracked_rw"));
        assertFalse(table.isObjectiveTrackedAt(idxAgain));
    }

    @Test
    void fourWayObjectiveCacheAbsentObjectivesAndAbsentScoreSlots() {
        ScoreSlotTable<FakeBoard, FakeHolder, FakeObjective, FakeScore> table = new ScoreSlotTable<>();
        FakeBoard sb = new FakeBoard();
        table.ensureValid(sb, 10L);

        // 400 objectives in 2048-slot 4-way probed table must avoid direct-mapped thrashing
        int hits = 0;
        for (int i = 0; i < 400; i++) {
            String name = "obj_stat_" + i;
            FakeObjective obj = new FakeObjective(name, false);
            table.putObjective(name, obj, false, false);
        }
        for (int i = 0; i < 400; i++) {
            if (table.findObjectiveSlotOrAbsent("obj_stat_" + i) >= 0) hits++;
        }
        assertTrue(hits >= 390, "4-way 2048-slot objective table should retain >=390/400 objectives (got " + hits + ")");

        // Absent objective caching + generation-bump invalidation
        assertEquals(-1, table.findObjectiveSlotOrAbsent("missing_obj"));
        table.putAbsentObjective("missing_obj");
        assertEquals(ScoreSlotTable.OBJ_ABSENT, table.findObjectiveSlotOrAbsent("missing_obj"));
        assertEquals(-1, table.findObjectiveMetaSlot("missing_obj"));
        table.ensureValid(sb, 11L);
        assertEquals(-1, table.findObjectiveSlotOrAbsent("missing_obj"),
                "Generation bump must invalidate cached absent objectives");

        // Absent fake-player score caching + nonUuidInsertEpoch invalidation + overwrite on put()
        table.putAbsent("#ghost", "obj_stat_0", 100L);
        assertEquals(ScoreSlotTable.SLOT_ABSENT, table.findSlotWithAbsent("#ghost", "obj_stat_0", 100L));
        assertEquals(-1, table.findSlot("#ghost", "obj_stat_0"),
                "Legacy findSlot must never report absent sentinel as present");
        assertEquals(-1, table.findSlotWithAbsent("#ghost", "obj_stat_0", 101L),
                "Bumping nonUuidInsertEpoch must invalidate absent score slot immediately");

        // Putting a real score overwrites the absent sentinel cleanly without creating duplicates
        FakeObjective o0 = new FakeObjective("obj_stat_0", false);
        FakeScore sc = new FakeScore(99);
        table.put("#ghost", "obj_stat_0", new FakeHolder("#ghost"), o0, sc, false, false);
        int idx = table.findSlotWithAbsent("#ghost", "obj_stat_0", 100L);
        assertTrue(idx >= 0);
        assertSame(sc, table.scoreAt(idx));
        assertEquals(idx, table.findSlot("#ghost", "obj_stat_0"));

        // clearAll scrubs everything including absent slots
        table.clearAll();
        assertFalse(table.hasAnyRetainedRef());
    }
}
