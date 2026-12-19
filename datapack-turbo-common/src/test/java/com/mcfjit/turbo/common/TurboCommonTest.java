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
            out.addAll(b.wildcardListeners);
            return out;
        }

        static final class Bucket extends PlayerBucketBase<String> {
            final HolderSetBucket<String, String> keys = HolderSetBucket.equalityKeyed();

            @Override
            public boolean add(String listener) {
                if (listener.startsWith("wild:")) {
                    return wildcardListeners.add(listener);
                }
                return keys.addDirectKey(listener, listener.split(":")[0]) == HolderSetBucket.AddResult.BOUND;
            }

            @Override
            public boolean remove(String listener) {
                return keys.remove(listener) || wildcardListeners.remove(listener);
            }

            @Override public int totalCount() { return keys.totalCount() + wildcardListeners.size(); }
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
}
