package com.mcfjit.turbo.common;

import org.junit.jupiter.api.Test;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Pure Java 21 unit tests for {@code :datapack-turbo-common} (ADR-6 &amp; ADR-7).
 */
class TurboCommonTest {

    @Test
    void turboServerContextIsolatesConfigAndStatsAcrossServerSwitches() {
        TurboServerContext ctxA = new TurboServerContext();
        TurboServerContext ctxB = new TurboServerContext();

        try {
            TurboServerContext.bindActive(ctxA);
            assertSame(ctxA, TurboServerContext.active());

            ctxA.config().setEntityIndexEnabled(false);
            ctxA.config().setNbtFilterEnabled(false);
            ctxA.stats().recordEntityLookup();
            ctxA.stats().recordNbtFilteredRead();
            ctxA.stats().recordTriggerDispatch("location", 100, 5);

            assertFalse(TurboServerContext.active().config().isEntityIndexEnabled());
            assertTrue(TurboServerContext.active().config().isAdvancementIndexEnabled());
            assertFalse(TurboServerContext.active().config().isNbtFilterEnabled());
            assertEquals(1, TurboServerContext.active().stats().entityLookups());
            assertEquals(1, TurboServerContext.active().stats().nbtFilteredReads());
            assertEquals(1, TurboServerContext.active().stats().advTriggerCalls());

            // Simulate singleplayer world switch: close server A, start server B
            ctxA.close();
            assertTrue(ctxA.isClosed());
            assertEquals(0, ctxA.stats().entityLookups(), "Closing context must reset transient stats");
            assertNotSame(ctxA, TurboServerContext.active(), "Closing active context must unbind it");

            TurboServerContext.bindActive(ctxB);
            assertSame(ctxB, TurboServerContext.active());
            assertTrue(TurboServerContext.active().config().isAllEnabled(),
                    "New server context must start with clean defaults (no toggle leak from previous world)");
            assertEquals(0, TurboServerContext.active().stats().entityLookups());
            assertEquals(0, TurboServerContext.active().stats().nbtFilteredReads());
            assertTrue(TurboServerContext.active().stats().perTriggerSnapshot().isEmpty());
        } finally {
            TurboServerContext.resetActiveForTests();
        }
    }

    @Test
    void turboConfigStateMasterSwitchGatesAllPillars() {
        TurboConfigState cfg = new TurboConfigState();
        assertTrue(cfg.isEnabled());
        assertTrue(cfg.isAllEnabled());

        cfg.setEnabled(false);
        assertFalse(cfg.isEntityIndexEnabled());
        assertFalse(cfg.isAdvancementIndexEnabled());
        assertFalse(cfg.isNbtFilterEnabled());
        assertFalse(cfg.isAllEnabled());
        // Individual raw flags remain preserved while master switch is off
        assertTrue(cfg.isRawEntityIndexEnabled());

        cfg.setEnabled(true);
        assertTrue(cfg.isAllEnabled());

        cfg.setAllEnabled(false);
        assertFalse(cfg.isEnabled());
        assertFalse(cfg.isRawEntityIndexEnabled());
        cfg.resetDefaults();
        assertTrue(cfg.isAllEnabled());
    }

    @Test
    void predicateFastPathGateIsolatesExceptionsAndLinkageErrorsButRethrowsVmError() {
        AtomicInteger failures = new AtomicInteger();
        AtomicReference<Throwable> lastFailure = new AtomicReference<>();

        PredicateFastPathGate.Evaluator<String, String> throwingRuntime = (c, x) -> {
            throw new IllegalStateException("broken mod spi");
        };
        PredicateFastPathGate.Evaluator<String, String> throwingLinkage = (c, x) -> {
            throw new NoSuchMethodError("binary mismatch");
        };
        PredicateFastPathGate.Evaluator<String, String> succeeding = (c, x) -> Boolean.TRUE;

        @SuppressWarnings("unchecked")
        PredicateFastPathGate.Evaluator<String, String>[] chain = new PredicateFastPathGate.Evaluator[]{
                throwingRuntime, throwingLinkage, succeeding
        };

        // Fail-open skips broken evaluators and falls through to next healthy evaluator
        Boolean res = PredicateFastPathGate.tryEvaluateSafe(
                chain, "cond", "ctx", true, (e, t) -> {
                    failures.incrementAndGet();
                    lastFailure.set(t);
                }
        );
        assertEquals(Boolean.TRUE, res);
        assertEquals(2, failures.get());
        assertInstanceOf(NoSuchMethodError.class, lastFailure.get());

        // Disabled gate immediately returns null without invoking any evaluator
        failures.set(0);
        assertNull(PredicateFastPathGate.tryEvaluateSafe(chain, "cond", "ctx", false, (e, t) -> failures.incrementAndGet()));
        assertEquals(0, failures.get());

        // VirtualMachineError MUST propagate (never swallowed)
        @SuppressWarnings("unchecked")
        PredicateFastPathGate.Evaluator<String, String>[] oomChain = new PredicateFastPathGate.Evaluator[]{
                (c, x) -> { throw new StackOverflowError("fatal"); }
        };
        assertThrows(StackOverflowError.class, () ->
                PredicateFastPathGate.tryEvaluateSafe(oomChain, "cond", "ctx", true, (e, t) -> fail("must not swallow VME"))
        );
    }

    @Test
    void holderSetBucketLazyBindingDedupRemovalAndFallback() {
        HolderSetBucket<String, String> bucket = HolderSetBucket.equalityKeyed();
        AtomicBoolean boundFlag = new AtomicBoolean(false);

        HolderSetBucket.KeySource<String> lazySource = new HolderSetBucket.KeySource<>() {
            @Override
            public boolean isBound() {
                return boundFlag.get();
            }

            @Override
            public boolean extractKeys(java.util.function.Consumer<String> sink) {
                sink.accept("diamond");
                sink.accept("diamond"); // duplicate key must be deduplicated
                sink.accept("emerald");
                return true;
            }
        };

        assertEquals(HolderSetBucket.AddResult.PENDING, bucket.add("L_tag", lazySource));
        assertEquals(1, bucket.pendingCount());
        assertEquals(0, bucket.indexedCount());

        // While pending, every key query receives pending listener
        List<String> cands = new ArrayList<>();
        bucket.collectInto("dirt", cands);
        assertEquals(List.of("L_tag"), cands);

        // Bind tag and resolve
        boundFlag.set(true);
        AtomicInteger boundNotified = new AtomicInteger();
        bucket.tryResolvePending(l -> boundNotified.incrementAndGet(), l -> fail("unexpected fallback"));
        assertEquals(1, boundNotified.get());
        assertEquals(0, bucket.pendingCount());
        assertEquals(1, bucket.indexedCount());

        cands.clear();
        bucket.collectInto("dirt", cands);
        assertTrue(cands.isEmpty());

        cands.clear();
        bucket.collectInto("diamond", cands);
        assertEquals(List.of("L_tag"), cands);

        cands.clear();
        bucket.collectInto("emerald", cands);
        assertEquals(List.of("L_tag"), cands);

        // Pending source that resolves to unindexable falls back cleanly
        AtomicBoolean fallbackReady = new AtomicBoolean(false);
        assertEquals(HolderSetBucket.AddResult.PENDING, bucket.add("L_bad", new HolderSetBucket.KeySource<>() {
            @Override public boolean isBound() { return fallbackReady.get(); }
            @Override public boolean extractKeys(java.util.function.Consumer<String> sink) { return false; }
        }));
        fallbackReady.set(true);
        List<String> fallenBack = new ArrayList<>();
        bucket.tryResolvePending(null, fallenBack::add);
        assertEquals(List.of("L_bad"), fallenBack);
        assertFalse(bucket.contains("L_bad"));

        // Removal cleans up empty key buckets
        assertTrue(bucket.remove("L_tag"));
        assertTrue(bucket.isEmpty());
        assertFalse(bucket.hasIndexedKeys());
    }

    private static final class OwnerWithBucket {
        final Map<Object, Object> buckets = new IdentityHashMap<>();
    }

    private static final class SimpleStringTriggerIndex extends AbstractTriggerIndex<String, OwnerWithBucket, String> {
        SimpleStringTriggerIndex(String name, PlayerBucketStore<OwnerWithBucket> store) {
            super(name, store);
        }

        @Override
        protected PlayerBucketBase<String> createBucket(OwnerWithBucket player) {
            return new Bucket();
        }

        List<String> candidates(OwnerWithBucket owner, String key) {
            Bucket b = getBucket(owner);
            if (b == null) return List.of();
            List<String> out = new ArrayList<>();
            b.keys.collectInto(key, out);
            var wild = b.wildcardListenersOrNull();
            if (wild != null) out.addAll(wild);
            return out;
        }

        static final class Bucket extends PlayerBucketBase<String> {
            final HolderSetBucket<String, String> keys = HolderSetBucket.equalityKeyed();

            @Override
            public boolean add(String listener) {
                if (listener.startsWith("wild:")) {
                    return addWildcardListener(listener);
                }
                return keys.addDirectKey(listener, listener.split(":")[0]) == HolderSetBucket.AddResult.BOUND;
            }

            @Override
            public boolean remove(String listener) {
                return keys.remove(listener) || removeWildcardListener(listener);
            }

            @Override public int totalCount() { return keys.totalCount() + wildcardCount(); }
            @Override public int indexedCount() { return keys.indexedCount(); }

            @Override
            public void clear() {
                keys.clear();
                super.clear();
            }
        }
    }

    @Test
    void abstractTriggerIndexSupportsOwnerScopedStorageTwoPhaseOrderAndGcEligibility() {
        AbstractTriggerIndex.PlayerBucketStore<OwnerWithBucket> ownerStore =
                new AbstractTriggerIndex.PlayerBucketStore<>() {
                    @Override public Object get(OwnerWithBucket p, Object k) { return p.buckets.get(k); }
                    @Override public void put(OwnerWithBucket p, Object k, Object b) { p.buckets.put(k, b); }
                    @Override public void remove(OwnerWithBucket p, Object k) { p.buckets.remove(k); }
                };

        SimpleStringTriggerIndex idx = new SimpleStringTriggerIndex("test_trigger", ownerStore);
        OwnerWithBucket owner = new OwnerWithBucket();
        idx.addListener(owner, "apple:1");
        idx.addListener(owner, "apple:2");
        idx.addListener(owner, "wild:all");

        assertTrue(owner.buckets.containsKey(idx), "Bucket must be stored directly on the owner");
        IndexCoverageSnapshot snap = idx.coverageSnapshot();
        assertEquals(1, snap.playerCount());
        assertEquals(3, snap.totalListeners());
        assertEquals(2, snap.indexedListeners());
        assertEquals(1, snap.wildcardListeners());

        // Phase-1 / Phase-2 deterministic execution
        List<String> cands = idx.candidates(owner, "apple");
        List<String> phase1Seen = new ArrayList<>();
        List<String> phase2Executed = new ArrayList<>();
        List<String> matched = AbstractTriggerIndex.collectMatches(cands, l -> {
            phase1Seen.add(l);
            return !l.endsWith(":2");
        });
        int ran = AbstractTriggerIndex.runMatches(matched, phase2Executed::add);
        assertEquals(2, ran);
        assertEquals(List.of("apple:1", "apple:2", "wild:all"), phase1Seen);
        assertEquals(List.of("apple:1", "wild:all"), phase2Executed);

        // Verify GC eligibility when owner is dropped (index holds ONLY weak references!)
        WeakReference<OwnerWithBucket> weakOwner = new WeakReference<>(owner);
        owner = null;
        for (int i = 0; i < 20 && weakOwner.get() != null; i++) {
            System.gc();
            try { Thread.sleep(10); } catch (InterruptedException ignored) {}
        }
        assertNull(weakOwner.get(), "AbstractTriggerIndex must NOT pin owner with strong references");
        assertEquals(0, idx.coverageSnapshot().totalListeners());
    }

    private static final class ServerScopedOwner {
        final String serverId;
        final String playerName;
        final Map<Object, Object> buckets = new IdentityHashMap<>();

        ServerScopedOwner(String serverId, String playerName) {
            this.serverId = serverId;
            this.playerName = playerName;
        }
    }

    private static final class RecordingServerTriggerIndex extends AbstractTriggerIndex<String, ServerScopedOwner, String> {
        final List<ServerScopedOwner> clearedOwners = new ArrayList<>();

        RecordingServerTriggerIndex(String name) {
            super(name);
        }

        RecordingServerTriggerIndex(String name, PlayerBucketStore<ServerScopedOwner> store) {
            super(name, store);
        }

        @Override
        protected PlayerBucketBase<String> createBucket(ServerScopedOwner player) {
            return new SimpleStringTriggerIndex.Bucket();
        }

        @Override
        protected void onOwnerCleared(ServerScopedOwner player) {
            clearedOwners.add(player);
        }

        boolean hasBucket(ServerScopedOwner owner) {
            return getBucket(owner) != null;
        }

        List<String> candidates(ServerScopedOwner owner, String key) {
            SimpleStringTriggerIndex.Bucket b = getBucket(owner);
            if (b == null) return List.of();
            List<String> out = new ArrayList<>();
            b.keys.collectInto(key, out);
            var wild = b.wildcardListenersOrNull();
            if (wild != null) out.addAll(wild);
            return out;
        }
    }

    @Test
    void abstractTriggerIndexClearMatchingRemovesOnlyStoppedServerOwnersAcrossBothStoreModes() {
        // Test BOTH WeakPlayerBucketStore (fallback buckets) AND owner-intrinsic PlayerBucketStore!
        AbstractTriggerIndex.PlayerBucketStore<ServerScopedOwner> intrinsicStore =
                new AbstractTriggerIndex.PlayerBucketStore<>() {
                    @Override public Object get(ServerScopedOwner p, Object k) { return p.buckets.get(k); }
                    @Override public void put(ServerScopedOwner p, Object k, Object b) { p.buckets.put(k, b); }
                    @Override public void remove(ServerScopedOwner p, Object k) { p.buckets.remove(k); }
                };

        for (boolean useWeakFallback : new boolean[]{true, false}) {
            RecordingServerTriggerIndex idx = useWeakFallback
                    ? new RecordingServerTriggerIndex("shared_trigger_weak")
                    : new RecordingServerTriggerIndex("shared_trigger_intrinsic", intrinsicStore);

            ServerScopedOwner serverAPlayer1 = new ServerScopedOwner("serverA", "Alice");
            ServerScopedOwner serverAPlayer2 = new ServerScopedOwner("serverA", "Alex");
            ServerScopedOwner serverBPlayer1 = new ServerScopedOwner("serverB", "Bob");
            ServerScopedOwner serverBPlayer2 = new ServerScopedOwner("serverB", "Bella");

            idx.addListener(serverAPlayer1, "diamond:a1");
            idx.addListener(serverAPlayer2, "wild:a2");
            idx.addListener(serverBPlayer1, "diamond:b1");
            idx.addListener(serverBPlayer1, "wild:b1");
            idx.addListener(serverBPlayer2, "emerald:b2");

            assertEquals(4, idx.coverageSnapshot().playerCount());
            assertEquals(5, idx.coverageSnapshot().totalListeners());
            assertThrows(NullPointerException.class, () -> idx.clearMatching(null));

            // Simulate Server A stopping: remove ONLY Server A owners!
            idx.clearMatching(owner -> "serverA".equals(owner.serverId));

            // Server A owners MUST be completely cleared & reported via onOwnerCleared
            assertEquals(2, idx.clearedOwners.size());
            assertTrue(idx.clearedOwners.contains(serverAPlayer1));
            assertTrue(idx.clearedOwners.contains(serverAPlayer2));
            assertFalse(idx.hasBucket(serverAPlayer1));
            assertFalse(idx.hasBucket(serverAPlayer2));
            assertTrue(idx.candidates(serverAPlayer1, "diamond").isEmpty());
            assertTrue(idx.candidates(serverAPlayer2, "diamond").isEmpty());
            if (!useWeakFallback) {
                assertTrue(serverAPlayer1.buckets.isEmpty());
                assertTrue(serverAPlayer2.buckets.isEmpty());
                assertTrue(serverBPlayer1.buckets.containsKey(idx));
                assertTrue(serverBPlayer2.buckets.containsKey(idx));
            }

            // Server B owners MUST remain 100% intact and functional!
            assertTrue(idx.hasBucket(serverBPlayer1));
            assertTrue(idx.hasBucket(serverBPlayer2));
            assertEquals(List.of("diamond:b1", "wild:b1"), idx.candidates(serverBPlayer1, "diamond"));
            assertEquals(List.of("emerald:b2"), idx.candidates(serverBPlayer2, "emerald"));

            IndexCoverageSnapshot afterServerAStop = idx.coverageSnapshot();
            assertEquals(2, afterServerAStop.playerCount());
            assertEquals(3, afterServerAStop.totalListeners());
            assertEquals(2, afterServerAStop.indexedListeners());
            assertEquals(1, afterServerAStop.wildcardListeners());

            // Server B continues accepting updates cleanly
            idx.addListener(serverBPlayer2, "diamond:b2_new");
            assertEquals(List.of("diamond:b2_new"), idx.candidates(serverBPlayer2, "diamond"));

            // Global clear() (e.g. server == null) clears all remaining owners cleanly
            idx.clear();
            assertFalse(idx.hasBucket(serverBPlayer1));
            assertFalse(idx.hasBucket(serverBPlayer2));
            assertEquals(0, idx.coverageSnapshot().playerCount());
            assertEquals(0, idx.coverageSnapshot().totalListeners());
            assertEquals(4, idx.clearedOwners.size());
        }
    }

    @Test
    void turboServerContextSupportsServerScopedLookupWithoutHittingStaticActiveContext() {
        TurboServerContext ctxA = new TurboServerContext();
        TurboServerContext ctxB = new TurboServerContext();

        try {
            // Bind ctxB as the static active fallback context
            TurboServerContext.bindActive(ctxB);
            assertFalse(ctxA.isActive());
            assertTrue(ctxB.isActive());

            // Configure distinct per-server toggles & stats
            ctxA.config().setEntityIndexEnabled(false);
            ctxA.config().setAdvancementIndexEnabled(true);
            ctxA.stats().recordEntityLookup();

            ctxB.config().setEntityIndexEnabled(true);
            ctxB.config().setAdvancementIndexEnabled(false);
            ctxB.stats().recordNbtFilteredRead();
            ctxB.stats().recordNbtFilteredRead();

            // Explicit context lookup resolves directly without consulting static activeContext
            assertSame(ctxA, TurboServerContext.forContext(ctxA));
            assertSame(ctxB, TurboServerContext.forContext(ctxB));
            assertSame(ctxA.config(), TurboServerContext.configOf(ctxA));
            assertSame(ctxB.config(), TurboServerContext.configOf(ctxB));
            assertSame(ctxA.stats(), TurboServerContext.statsOf(ctxA));
            assertSame(ctxB.stats(), TurboServerContext.statsOf(ctxB));

            assertFalse(TurboServerContext.configOf(ctxA).isEntityIndexEnabled());
            assertTrue(TurboServerContext.configOf(ctxA).isAdvancementIndexEnabled());
            assertEquals(1, TurboServerContext.statsOf(ctxA).entityLookups());
            assertEquals(0, TurboServerContext.statsOf(ctxA).nbtFilteredReads());

            assertTrue(TurboServerContext.configOf(ctxB).isEntityIndexEnabled());
            assertFalse(TurboServerContext.configOf(ctxB).isAdvancementIndexEnabled());
            assertEquals(0, TurboServerContext.statsOf(ctxB).entityLookups());
            assertEquals(2, TurboServerContext.statsOf(ctxB).nbtFilteredReads());

            // Null context falls back to active() (ctxB) ONLY when no server instance is available
            assertSame(ctxB, TurboServerContext.forContext(null));
            assertSame(ctxB.config(), TurboServerContext.configOf(null));
            assertSame(ctxB.stats(), TurboServerContext.statsOf(null));

            // Closing non-active ctxA MUST NOT disturb active ctxB
            ctxA.close();
            assertTrue(ctxA.isClosed());
            assertFalse(ctxB.isClosed());
            assertTrue(ctxB.isActive());
            assertSame(ctxB, TurboServerContext.active());
            assertEquals(2, ctxB.stats().nbtFilteredReads());

            // Closing active ctxB unbinds it cleanly
            ctxB.close();
            assertFalse(ctxB.isActive());
            assertNotSame(ctxB, TurboServerContext.active());
        } finally {
            TurboServerContext.resetActiveForTests();
        }
    }

    @Test
    void turboStatsCollectorPlainLongAndOrdinalFastPathAccuracyAndReset() {
        TurboStatsCollector stats = new TurboStatsCollector();
        int locSlot = TurboStatsCollector.registerTriggerSlot("location_ordinal_test");
        int invSlot = TurboStatsCollector.registerTriggerSlot("inventory_ordinal_test");
        assertTrue(locSlot >= 0);
        assertTrue(invSlot >= 0);
        assertNotEquals(locSlot, invSlot);
        // Re-registering returns identical ordinal
        assertEquals(locSlot, TurboStatsCollector.registerTriggerSlot("location_ordinal_test"));

        stats.recordEntityLookup();
        stats.recordEntityIndexHit(7);
        stats.recordEntityEmptyShortCircuit();
        stats.recordEntitySpatialFallback();
        stats.recordParkedSkips(42);
        stats.recordGateSkips(13);
        stats.recordEvalCacheHit();
        stats.recordEvalCacheHit();
        stats.recordNbtFilteredRead();
        stats.recordNbtFilteredPredicate();
        stats.recordNbtUnfilteredFallback();

        // Mix ordinal fast path AND legacy string-keyed path on the same trigger name
        stats.recordTriggerDispatch(locSlot, 1000, 12);
        stats.recordTriggerDispatch(locSlot, "location_ordinal_test", 1000, 8);
        stats.recordTriggerDispatch("location_ordinal_test", 500, 5);
        stats.recordTriggerDispatch(invSlot, 200, 3);

        assertEquals(1, stats.entityLookups());
        assertEquals(1, stats.entityIndexHits());
        assertEquals(7, stats.entityCandidatesScanned());
        assertEquals(1, stats.entityEmptyShortCircuits());
        assertEquals(1, stats.entitySpatialFallbacks());
        assertEquals(4, stats.advTriggerCalls());
        assertEquals(2700, stats.advTotalListeners());
        assertEquals(28, stats.advCandidateListeners());
        assertEquals(42, stats.advParkedSkips());
        assertEquals(13, stats.advGateSkips());
        assertEquals(2, stats.advEvalCacheHits());
        assertEquals(1, stats.nbtFilteredReads());
        assertEquals(1, stats.nbtFilteredPredicates());
        assertEquals(1, stats.nbtUnfilteredFallbacks());

        Map<String, long[]> snap = stats.perTriggerSnapshot();
        assertArrayEquals(new long[]{3, 2500, 25}, snap.get("location_ordinal_test"));
        assertArrayEquals(new long[]{1, 200, 3}, snap.get("inventory_ordinal_test"));
        // Verify sorted map order
        List<String> keys = new ArrayList<>(snap.keySet());
        assertEquals(List.of("inventory_ordinal_test", "location_ordinal_test"), keys);

        stats.resetNbt();
        assertEquals(0, stats.nbtFilteredReads());
        assertEquals(0, stats.nbtFilteredPredicates());
        assertEquals(0, stats.nbtUnfilteredFallbacks());
        assertEquals(4, stats.advTriggerCalls(), "resetNbt must not touch advancement counters");

        stats.reset();
        assertEquals(0, stats.entityLookups());
        assertEquals(0, stats.advTriggerCalls());
        assertEquals(0, stats.advTotalListeners());
        assertEquals(0, stats.advCandidateListeners());
        assertEquals(0, stats.advParkedSkips());
        assertEquals(0, stats.advGateSkips());
        assertEquals(0, stats.advEvalCacheHits());
        assertTrue(stats.perTriggerSnapshot().isEmpty(), "reset() must empty perTriggerSnapshot");
    }

    @Test
    void identityLookupCacheUsesPointerIdentityAndBoundsMemory() {
        IdentityLookupCache<String, String> cache = new IdentityLookupCache<>(16, 32);
        String k1 = new String("same");
        String k2 = new String("same");
        assertEquals(k1, k2);
        assertNotSame(k1, k2);

        cache.put(k1, "v1");
        assertEquals("v1", cache.get(k1));
        assertNull(cache.get(k2), "IdentityLookupCache must compare keys by ==, not equals()");

        cache.put(k2, "v2");
        assertEquals("v1", cache.get(k1));
        assertEquals("v2", cache.get(k2));

        // Fill past maxEntries to verify bounded reset without crash
        for (int i = 0; i < 64; i++) {
            cache.put(new String("k" + i), "v" + i);
        }
        assertTrue(cache.size() <= 32, "Cache must stay bounded at maxEntries");

        cache.clear();
        assertEquals(0, cache.size());
        assertNull(cache.get(k1));
    }

    @Test
    void denseIdListAndSharedHolderSetIndexSupportLazyBindingAndOrder() {
        DenseIdList list = new DenseIdList();
        assertTrue(list.add(10));
        assertFalse(list.add(10));
        assertTrue(list.add(20));
        assertTrue(list.add(30));
        assertEquals(3, list.size());
        assertTrue(list.remove(20));
        assertFalse(list.remove(99));
        assertEquals(2, list.size());
        assertEquals(10, list.get(0));
        assertEquals(30, list.get(1));

        SharedHolderSetIndex<String> idx = SharedHolderSetIndex.equalityKeyed();
        AtomicBoolean bound = new AtomicBoolean(false);
        HolderSetBucket.KeySource<String> lazy = new HolderSetBucket.KeySource<>() {
            @Override public boolean isBound() { return bound.get(); }
            @Override public boolean extractKeys(java.util.function.Consumer<String> sink) {
                sink.accept("diamond");
                sink.accept("diamond");
                sink.accept("emerald");
                return true;
            }
        };

        assertEquals(HolderSetBucket.AddResult.PENDING, idx.add(5, lazy));
        assertTrue(idx.hasPending());
        assertTrue(idx.isPending(5));
        assertFalse(idx.isBound(5));

        bound.set(true);
        AtomicInteger boundCount = new AtomicInteger();
        idx.tryResolvePending(id -> {
            assertEquals(5, id);
            boundCount.incrementAndGet();
        }, id -> fail("unexpected fallback"));
        assertEquals(1, boundCount.get());
        assertFalse(idx.hasPending());
        assertTrue(idx.isBound(5));
        assertEquals(1, idx.rawBucket("diamond").size());
        assertEquals(5, idx.rawBucket("diamond").get(0));
        assertEquals(1, idx.rawBucket("emerald").size());

        assertTrue(idx.remove(5));
        assertNull(idx.rawBucket("diamond"));
        assertNull(idx.rawBucket("emerald"));
        assertTrue(idx.isEmpty());
    }

    @Test
    void sharedCriterionRegistryDeduplicatesAcross200PlayersAndCompactsOnReload() {
        SharedCriterionRegistry<String, String, String> reg = new SharedCriterionRegistry<>();
        AtomicInteger analyses = new AtomicInteger();
        AtomicInteger indexedEvents = new AtomicInteger();
        AtomicInteger evictedEvents = new AtomicInteger();
        AtomicInteger allEmptyEvents = new AtomicInteger();

        int numCriteria = 50;
        int numPlayers = 200;
        int[][] playerIds = new int[numPlayers][numCriteria];

        for (int p = 0; p < numPlayers; p++) {
            for (int c = 0; c < numCriteria; c++) {
                String key = "adv:crit_" + c;
                playerIds[p][c] = reg.acquire(
                        key,
                        "listener_" + c,
                        l -> {
                            analyses.incrementAndGet();
                            return "meta_" + l;
                        },
                        id -> indexedEvents.incrementAndGet()
                );
            }
        }

        // Static analysis MUST have executed EXACTLY ONCE per unique criterion (50), NOT 200 * 50 = 10,000!
        assertEquals(numCriteria, analyses.get());
        assertEquals(numCriteria, reg.staticAnalysisCount());
        assertEquals(numCriteria, indexedEvents.get());
        assertEquals(numCriteria, reg.activeEntryCount());
        assertEquals(numCriteria, reg.highWaterMark());

        // All 200 players share the exact same dense criterionId per criterion
        for (int c = 0; c < numCriteria; c++) {
            int expectedId = playerIds[0][c];
            assertEquals(numPlayers, reg.refCount(expectedId));
            for (int p = 1; p < numPlayers; p++) {
                assertEquals(expectedId, playerIds[p][c]);
            }
        }

        // Release first 199 players -> zero static evictions yet
        for (int p = 0; p < numPlayers - 1; p++) {
            for (int c = 0; c < numCriteria; c++) {
                reg.release(playerIds[p][c], id -> evictedEvents.incrementAndGet(), allEmptyEvents::incrementAndGet);
            }
        }
        assertEquals(0, evictedEvents.get());
        assertEquals(numCriteria, reg.activeEntryCount());

        // Release final player (simulating /reload stopListening) -> all evicted and compacted to 0!
        for (int c = 0; c < numCriteria; c++) {
            reg.release(playerIds[numPlayers - 1][c], id -> evictedEvents.incrementAndGet(), allEmptyEvents::incrementAndGet);
        }
        assertEquals(numCriteria, evictedEvents.get());
        assertEquals(1, allEmptyEvents.get());
        assertEquals(0, reg.activeEntryCount());
        assertEquals(0, reg.highWaterMark(), "Dense IDs must compact back to 0 when all players detach");
    }

    @Test
    void m20_denseIdListGetEnforcesBoundsAndPublishesImmutableSnapshots() {
        DenseIdList list = new DenseIdList();
        assertThrows(IndexOutOfBoundsException.class, () -> list.get(0));
        assertThrows(IndexOutOfBoundsException.class, () -> list.get(-1));

        list.add(10);
        list.add(20);
        list.add(30);
        int[] snapBeforeRemove = list.rawArray();
        assertEquals(3, snapBeforeRemove.length);

        assertTrue(list.remove(20));
        // M20: index == size (2) MUST throw instead of returning stale 30
        assertEquals(2, list.size());
        assertEquals(10, list.get(0));
        assertEquals(30, list.get(1));
        assertThrows(IndexOutOfBoundsException.class, () -> list.get(2));
        assertThrows(IndexOutOfBoundsException.class, () -> list.get(-1));

        // P0-14: previously captured snapshot MUST remain untouched (no in-place shifting)
        assertArrayEquals(new int[]{10, 20, 30}, snapBeforeRemove);

        list.clear();
        assertEquals(0, list.size());
        assertThrows(IndexOutOfBoundsException.class, () -> list.get(0));
        assertArrayEquals(new int[]{10, 20, 30}, snapBeforeRemove);
    }

    @Test
    void p0_14_denseIdListAndSharedHolderSetIndexAreLockFreeReaderSafeUnderConcurrentWrites() throws Exception {
        DenseIdList list = new DenseIdList();
        list.add(100); // always-live sentinel ID
        SharedHolderSetIndex<Object> idIdx = SharedHolderSetIndex.identityKeyed();
        SharedHolderSetIndex<String> eqIdx = SharedHolderSetIndex.equalityKeyed();

        Object hotIdentityKey = new Object();
        String hotEqualityKey = "hot_key";
        idIdx.addDirectKey(100, hotIdentityKey);
        eqIdx.addDirectKey(100, hotEqualityKey);

        AtomicBoolean stop = new AtomicBoolean(false);
        AtomicReference<Throwable> readerError = new AtomicReference<>();

        Thread reader = new Thread(() -> {
            try {
                while (!stop.get()) {
                    int[] arr = list.rawArray();
                    boolean sawSentinel = false;
                    for (int i = 0; i < arr.length; i++) {
                        if (arr[i] == 100) {
                            assertFalse(sawSentinel, "Duplicate sentinel observed in snapshot");
                            sawSentinel = true;
                        }
                    }
                    assertTrue(sawSentinel, "Live sentinel ID 100 was skipped during concurrent remove/add");

                    DenseIdList idBucket = idIdx.rawBucket(hotIdentityKey);
                    assertNotNull(idBucket);
                    assertTrue(idBucket.contains(100));
                    assertTrue(idIdx.isBound(100));

                    DenseIdList eqBucket = eqIdx.rawBucket(hotEqualityKey);
                    assertNotNull(eqBucket);
                    assertTrue(eqBucket.contains(100));
                    assertTrue(eqIdx.isBound(100));
                }
            } catch (Throwable t) {
                readerError.set(t);
            }
        });
        reader.start();

        try {
            Object[] tempKeys = new Object[32];
            for (int i = 0; i < tempKeys.length; i++) tempKeys[i] = new Object();
            for (int round = 0; round < 500; round++) {
                int id = 1 + (round % 31);
                list.add(id);
                idIdx.addDirectKey(id, (round % 2 == 0) ? hotIdentityKey : tempKeys[id]);
                eqIdx.addDirectKey(id, (round % 2 == 0) ? hotEqualityKey : ("k_" + id));
                if (round > 8) {
                    int rem = 1 + ((round - 8) % 31);
                    list.remove(rem);
                    idIdx.remove(rem);
                    eqIdx.remove(rem);
                }
            }
        } finally {
            stop.set(true);
            reader.join(5000);
        }
        assertNull(readerError.get(), "Concurrent lock-free reader failed: " + readerError.get());
    }

    @Test
    void p1_29_tryResolvePendingIsExceptionAndReentrancySafeInHolderSetBucketAndSharedHolderSetIndex() {
        // 1. SharedHolderSetIndex exception safety: throwing extractKeys leaves entry pending & consistent
        SharedHolderSetIndex<String> shared = SharedHolderSetIndex.equalityKeyed();
        AtomicBoolean bound = new AtomicBoolean(false);
        AtomicBoolean shouldThrow = new AtomicBoolean(true);
        HolderSetBucket.KeySource<String> flaky = new HolderSetBucket.KeySource<>() {
            @Override public boolean isBound() { return bound.get(); }
            @Override public boolean extractKeys(java.util.function.Consumer<String> sink) {
                if (shouldThrow.get()) {
                    throw new IllegalStateException("transient tag error");
                }
                sink.accept("diamond");
                return true;
            }
        };
        assertEquals(HolderSetBucket.AddResult.PENDING, shared.add(0, flaky));
        bound.set(true);
        assertThrows(IllegalStateException.class, () -> shared.tryResolvePending(id -> {}, id -> {}));
        assertTrue(shared.isPending(0), "Throwing extractKeys must leave ID cleanly pending");
        assertTrue(shared.hasPending());
        assertEquals(1, shared.pendingCount());

        // Retry after transient failure succeeds cleanly
        shouldThrow.set(false);
        // Also test re-entrancy: onBound adds a new direct key and removes another pending entry
        shared.add(1, new HolderSetBucket.KeySource<>() {
            @Override public boolean isBound() { return false; }
            @Override public boolean extractKeys(java.util.function.Consumer<String> sink) { return true; }
        });
        AtomicInteger boundCalls = new AtomicInteger();
        shared.tryResolvePending(id -> {
            boundCalls.incrementAndGet();
            shared.remove(1);
            shared.addDirectKey(2, "emerald");
        }, id -> fail("unexpected fallback"));
        assertEquals(1, boundCalls.get());
        assertTrue(shared.isBound(0));
        assertFalse(shared.contains(1));
        assertTrue(shared.isBound(2));
        assertFalse(shared.hasPending());
        assertEquals(0, shared.pendingCount());

        // 2. HolderSetBucket exception & re-entrancy safety
        HolderSetBucket<String, String> bucket = HolderSetBucket.equalityKeyed();
        AtomicBoolean bBound = new AtomicBoolean(false);
        AtomicBoolean bThrow = new AtomicBoolean(true);
        assertEquals(HolderSetBucket.AddResult.PENDING, bucket.add("L0", new HolderSetBucket.KeySource<>() {
            @Override public boolean isBound() { return bBound.get(); }
            @Override public boolean extractKeys(java.util.function.Consumer<String> sink) {
                if (bThrow.get()) throw new IllegalStateException("boom");
                sink.accept("gold");
                return true;
            }
        }));
        assertEquals(HolderSetBucket.AddResult.PENDING, bucket.add("L1", new HolderSetBucket.KeySource<>() {
            @Override public boolean isBound() { return false; }
            @Override public boolean extractKeys(java.util.function.Consumer<String> sink) { return true; }
        }));
        bBound.set(true);
        assertThrows(IllegalStateException.class, () -> bucket.tryResolvePending(l -> {}, l -> {}));
        assertTrue(bucket.isPending("L0"), "Throwing extractKeys must not orphan listener out of pending");
        assertEquals(2, bucket.pendingCount());
        assertEquals(2, bucket.totalCount());

        bThrow.set(false);
        assertDoesNotThrow(() -> bucket.tryResolvePending(l -> {
            // Re-entrant mutation of pending during callback must NOT throw ConcurrentModificationException
            bucket.remove("L1");
            bucket.addDirectKey("L2", "iron");
        }, l -> fail("unexpected fallback")));
        assertEquals(0, bucket.pendingCount());
        assertEquals(2, bucket.indexedCount());
        assertEquals(2, bucket.totalCount());
    }

    @Test
    void p1_29_sharedCriterionRegistryIsExceptionAndReentrancySafeOnAcquireAndRelease() {
        SharedCriterionRegistry<String, String, String> reg = new SharedCriterionRegistry<>();

        // 1. Exception in onNewCriterion rolls back slot completely
        assertThrows(IllegalStateException.class, () ->
                reg.acquire("k_fail", "L_fail", l -> "meta", id -> {
                    throw new IllegalStateException("index failed");
                })
        );
        assertEquals(-1, reg.lookupId("k_fail"));
        assertEquals(0, reg.activeEntryCount());
        assertEquals(0, reg.highWaterMark());

        // 2. Exception in onEvicted still unlinks key, clears listener/meta, decrements activeEntryCount, runs onAllEmpty
        int id0 = reg.acquire("k0", "L0", l -> "M0", null);
        AtomicInteger allEmptyCount = new AtomicInteger();
        assertThrows(IllegalStateException.class, () ->
                reg.release(id0, id -> {
                    assertEquals("M0", reg.metadata(id));
                    throw new IllegalStateException("evict failed");
                }, allEmptyCount::incrementAndGet)
        );
        assertEquals(-1, reg.lookupId("k0"));
        assertNull(reg.listener(id0));
        assertNull(reg.metadata(id0));
        assertEquals(0, reg.activeEntryCount());
        assertEquals(0, reg.highWaterMark());
        assertEquals(1, allEmptyCount.get());

        // 3. Re-entrant acquire(sameKey) inside onEvicted allocates distinct slot without corruption
        int firstId = reg.acquire("k_reent", "L1", l -> "M1", null);
        AtomicInteger reentrantId = new AtomicInteger(-1);
        reg.release(firstId, id -> {
            int nid = reg.acquire("k_reent", "L2", l -> "M2", null);
            reentrantId.set(nid);
        }, () -> fail("onAllEmpty must not fire when onEvicted re-entrantly acquired an entry"));
        assertNotEquals(firstId, reentrantId.get());
        assertEquals(reentrantId.get(), reg.lookupId("k_reent"));
        assertEquals("L2", reg.listener(reentrantId.get()));
        assertEquals("M2", reg.metadata(reentrantId.get()));
        assertEquals(1, reg.activeEntryCount());

        // 4. Re-entrant clear() inside onEvicted must not underflow activeEntryCount
        reg.release(reentrantId.get(), id -> reg.clear(), () -> fail("onAllEmpty must not fire after re-entrant clear"));
        assertEquals(0, reg.activeEntryCount());
    }

    @Test
    void p1_29_turboStatsCollectorGuardsOutOfRangeTriggerSlotsAndTurboServerContextClearsTriggerStates() {
        TurboStatsCollector stats = new TurboStatsCollector();
        // Out-of-range triggerSlot >= 512 MUST NOT throw AIOOBE during record or snapshot!
        assertDoesNotThrow(() -> stats.recordTriggerDispatch(512, 10, 2));
        assertDoesNotThrow(() -> stats.recordTriggerDispatch(1000, "overflow_slot_trigger", 20, 3));
        assertDoesNotThrow(() -> stats.recordTriggerDispatch(-5, "neg_slot_trigger", 30, 4));

        Map<String, long[]> snap = assertDoesNotThrow(stats::perTriggerSnapshot);
        assertArrayEquals(new long[]{1, 20, 3}, snap.get("overflow_slot_trigger"));
        assertArrayEquals(new long[]{1, 30, 4}, snap.get("neg_slot_trigger"));
        assertEquals(3, stats.advTriggerCalls());
        assertEquals(60, stats.advTotalListeners());
        assertEquals(9, stats.advCandidateListeners());

        // TurboServerContext per-server trigger state isolation & cleanup on close()
        TurboServerContext ctxA = new TurboServerContext();
        TurboServerContext ctxB = new TurboServerContext();
        Object indexKey = new Object();
        Object stateA = ctxA.getOrCreateTriggerState(indexKey, Object::new);
        Object stateB = ctxB.getOrCreateTriggerState(indexKey, Object::new);
        assertNotSame(stateA, stateB);
        assertSame(stateA, ctxA.getTriggerState(indexKey));
        assertSame(stateB, ctxB.getTriggerState(indexKey));

        ctxA.close();
        assertNull(ctxA.getTriggerState(indexKey), "Closing context must release trigger shared states");
        assertSame(stateB, ctxB.getTriggerState(indexKey), "Closing ctxA must not affect ctxB");
        ctxB.close();
    }
}
