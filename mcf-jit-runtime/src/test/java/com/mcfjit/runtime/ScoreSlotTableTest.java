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
}
