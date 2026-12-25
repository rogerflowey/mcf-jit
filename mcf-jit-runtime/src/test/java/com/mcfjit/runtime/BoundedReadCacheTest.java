package com.mcfjit.runtime;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Concurrency and semantic regression tests for {@link BoundedReadCache} (Option B:
 * atomic {@code Snapshot} publication + seqlock-guarded lazy hot-key promotion).
 */
final class BoundedReadCacheTest {

    @Test
    void concurrentPutAndRotationNeverSelfDeletesOrReturnsFreshValueAsPrevious() throws Exception {
        // Reproduces Lead A: under dual-volatile current/previous, a thread inserting into `cur`
        // while another thread rotated `cur -> previous` deleted its own freshly inserted entry
        // and falsely returned its own new value as `old`.
        BoundedReadCache<String, Integer> cache = new BoundedReadCache<>(8); // genCapacity = 4
        int threads = 6;
        int itersPerThread = 2_000;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        AtomicReference<Throwable> failure = new AtomicReference<>();
        CountDownLatch start = new CountDownLatch(1);
        List<Future<?>> futures = new ArrayList<>();

        for (int t = 0; t < threads; t++) {
            final int tid = t;
            futures.add(pool.submit(() -> {
                try {
                    start.await();
                    for (int i = 0; i < itersPerThread; i++) {
                        // Every key is strictly unique across all threads and iterations!
                        String uniqueKey = "t" + tid + "_k" + i;
                        Integer val = tid * 100_000 + i;
                        Integer prev = cache.put(uniqueKey, val);
                        if (prev != null) {
                            failure.compareAndSet(null, new AssertionError(
                                    "Unique key " + uniqueKey + " returned non-null previous value: " + prev));
                            return;
                        }
                        int sz = cache.size();
                        if (sz > cache.maxCapacity()) {
                            failure.compareAndSet(null, new AssertionError(
                                    "size() exceeded maxCapacity: " + sz + " > " + cache.maxCapacity()));
                            return;
                        }
                    }
                } catch (Throwable ex) {
                    failure.compareAndSet(null, ex);
                }
            }));
        }

        start.countDown();
        for (Future<?> f : futures) {
            f.get(30, TimeUnit.SECONDS);
        }
        pool.shutdownNow();
        assertNull(failure.get(), () -> "Concurrent put+rotation invariant violated: " + failure.get());
        assertTrue(cache.rotations() > 0, "Test must exercise generation rotations");
        assertTrue(cache.size() <= cache.maxCapacity());
    }

    @Test
    void hotKeysSurviveInfiniteColdStreamWhenHotSetSmallerThanGenCapacity() {
        // maxCapacity = 16 -> genCapacity = 8; hot set = 4 keys (< genCapacity)
        BoundedReadCache<String, Integer> cache = new BoundedReadCache<>(16);
        int hotCount = 4;
        for (int h = 0; h < hotCount; h++) {
            cache.put("hot_" + h, h);
        }

        // Stream 500 cold unique keys while touching hot keys every 2 cold inserts
        for (int c = 0; c < 500; c++) {
            cache.put("cold_" + c, 10_000 + c);
            if ((c & 1) == 0) {
                for (int h = 0; h < hotCount; h++) {
                    assertEquals(h, cache.get("hot_" + h),
                            "Hot key hot_" + h + " must survive cold stream at step " + c);
                }
            }
            assertTrue(cache.size() <= cache.maxCapacity(),
                    "Cache size must remain strictly bounded at <= maxCapacity");
        }

        assertTrue(cache.rotations() >= 50, "Expected many rotations under cold stream");
        for (int h = 0; h < hotCount; h++) {
            assertEquals(h, cache.get("hot_" + h), "Hot key hot_" + h + " must still be present");
        }
    }

    @Test
    void sizeDoesNotDoubleCountPromotedKeysAcrossGenerations() {
        BoundedReadCache<String, Integer> cache = new BoundedReadCache<>(8); // genCapacity = 4
        cache.put("a", 1);
        cache.put("b", 2);
        cache.put("c", 3);
        cache.put("d", 4);
        assertEquals(4, cache.size());

        // Trigger rotation: cur={e}, prev={a, b, c, d}
        cache.put("e", 5);
        assertEquals(1L, cache.rotations());
        assertEquals(5, cache.size());

        // Promote a, b, c from prev into cur (all present in BOTH cur and prev internally!)
        assertEquals(1, cache.get("a"));
        assertEquals(2, cache.get("b"));
        assertEquals(3, cache.get("c"));
        // Distinct key count MUST remain exactly 5 (never 8!)
        assertEquals(5, cache.size(), "Promoted keys present in both current and previous MUST NOT double-count");
        assertEquals(1L, cache.rotations(), "get() promotion MUST NEVER trigger rotation");
    }

    @Test
    void removePreventsZombieResurrectionUnderConcurrentReads() throws Exception {
        BoundedReadCache<String, Integer> cache = new BoundedReadCache<>(8); // genCapacity = 4
        int threads = 4;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        AtomicBoolean stop = new AtomicBoolean(false);
        AtomicReference<Throwable> failure = new AtomicReference<>();

        // Readers continuously look up "victim" (triggering lazy promotion when in previous)
        List<Future<?>> readers = new ArrayList<>();
        for (int t = 0; t < threads; t++) {
            readers.add(pool.submit(() -> {
                while (!stop.get()) {
                    Integer v = cache.get("victim");
                    if (v != null && v != 42) {
                        failure.compareAndSet(null, new AssertionError("Unexpected value: " + v));
                        return;
                    }
                }
            }));
        }

        try {
            for (int round = 0; round < 500; round++) {
                cache.clear();
                // Place "victim" in gen 0, then rotate it into `previous`
                cache.put("victim", 42);
                cache.put("p1", 1);
                cache.put("p2", 2);
                cache.put("p3", 3);
                cache.put("rot", 4); // cur={rot}, prev={victim, p1, p2, p3}

                // Wait briefly so readers hit `victim` in `previous` concurrently with `remove`
                Thread.yield();
                cache.remove("victim");

                // Once remove() has returned and readers finish any in-flight promotion rollback,
                // "victim" MUST NOT remain resurrected in the cache!
                // Wait for any concurrently-executing reader to complete its rollback step:
                // check after a tiny spin that `victim` is absent and stays absent.
                long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(200);
                while (cache.get("victim") != null && System.nanoTime() < deadline) {
                    Thread.yield();
                }
                assertNull(cache.get("victim"), "Removed key resurrected as zombie on round " + round);
                // Re-verify it stays null on subsequent reads
                assertNull(cache.get("victim"), "Removed key reappeared on second read on round " + round);
            }
        } finally {
            stop.set(true);
            for (Future<?> f : readers) {
                f.get(10, TimeUnit.SECONDS);
            }
            pool.shutdownNow();
        }
        assertNull(failure.get(), () -> "Reader failure: " + failure.get());
    }

    @Test
    void clearRejectsInFlightComputeIfAbsentPublication() throws Exception {
        BoundedReadCache<String, String> cache = new BoundedReadCache<>(8);
        CountDownLatch enteredCompute = new CountDownLatch(1);
        CountDownLatch allowFinish = new CountDownLatch(1);
        ExecutorService pool = Executors.newSingleThreadExecutor();

        try {
            Future<String> fut = pool.submit(() -> cache.computeIfAbsent("k", key -> {
                enteredCompute.countDown();
                try {
                    assertTrue(allowFinish.await(5, TimeUnit.SECONDS));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return "stale_pre_clear_value";
            }));

            assertTrue(enteredCompute.await(5, TimeUnit.SECONDS));
            // Clear cache while computeIfAbsent is running mappingFunction outside rotationLock
            cache.clear();
            allowFinish.countDown();

            assertEquals("stale_pre_clear_value", fut.get(5, TimeUnit.SECONDS));
            assertNull(cache.get("k"), "Stale pre-clear computeIfAbsent result MUST NOT be inserted after clear()");
            assertTrue(cache.isEmpty(), "Cache MUST remain empty after clear() rejects stale computation");
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void computeIfAbsentDoesNotClobberConcurrentPutAcrossRotation() throws Exception {
        BoundedReadCache<String, String> cache = new BoundedReadCache<>(4); // genCapacity = 2
        CountDownLatch enteredCompute = new CountDownLatch(1);
        CountDownLatch allowFinish = new CountDownLatch(1);
        ExecutorService pool = Executors.newSingleThreadExecutor();

        try {
            Future<String> fut = pool.submit(() -> cache.computeIfAbsent("k", key -> {
                enteredCompute.countDown();
                try {
                    assertTrue(allowFinish.await(5, TimeUnit.SECONDS));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return "stale_computed";
            }));

            assertTrue(enteredCompute.await(5, TimeUnit.SECONDS));
            // Concurrent put writes newer value AND rotates it into previous generation!
            cache.put("k", "fresh_put");
            cache.put("x1", "1");
            cache.put("x2", "2"); // rotates {k: fresh_put, x1: 1} into previous!
            allowFinish.countDown();

            assertEquals("fresh_put", fut.get(5, TimeUnit.SECONDS),
                    "computeIfAbsent MUST observe concurrent put in previous generation instead of clobbering it");
            assertEquals("fresh_put", cache.get("k"));
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void maxCapacityOneAndNullValidationEdgeCases() {
        assertThrows(IllegalArgumentException.class, () -> new BoundedReadCache<>(0));
        assertThrows(IllegalArgumentException.class, () -> new BoundedReadCache<>(-5));

        BoundedReadCache<String, Integer> tiny = new BoundedReadCache<>(1);
        assertNull(tiny.put("a", 1));
        assertEquals(1, tiny.get("a"));
        assertEquals(1, tiny.size());

        assertNull(tiny.put("b", 2));
        assertNull(tiny.get("a"));
        assertEquals(2, tiny.get("b"));
        assertEquals(1, tiny.size());

        AtomicInteger calls = new AtomicInteger();
        assertNull(tiny.computeIfAbsent("c", k -> {
            calls.incrementAndGet();
            return null;
        }));
        assertEquals(1, calls.get());
        assertEquals(2, tiny.get("b"));
    }

    @Test
    void evictionCallbackRunsOnRotationOverwriteRemoveAndClear() {
        List<String> evicted = new ArrayList<>();
        BoundedReadCache<String, String> cache = new BoundedReadCache<>(4, evicted::add); // genCapacity = 2

        cache.put("a", "vA1");
        cache.put("a", "vA2"); // overwrite same key -> evicts vA1
        assertEquals(List.of("vA1"), evicted);
        evicted.clear();

        cache.put("b", "vB"); // gen0 full: {a: vA2, b: vB}
        cache.put("c", "vC"); // rotates gen0 -> prev; cur = {c: vC}
        assertTrue(evicted.isEmpty(), "First rotation keeps previous generation alive");

        cache.put("d", "vD"); // cur = {c, d}, prev = {a, b}
        cache.put("e", "vE"); // rotates again -> drops prev {a, b}!
        assertEquals(2, evicted.size());
        assertTrue(evicted.contains("vA2"));
        assertTrue(evicted.contains("vB"));
        evicted.clear();

        cache.remove("c");
        assertEquals(List.of("vC"), evicted);
        evicted.clear();

        cache.clear(); // clears remaining {d, e}
        assertEquals(2, evicted.size());
        assertTrue(evicted.contains("vD"));
        assertTrue(evicted.contains("vE"));
    }
}
