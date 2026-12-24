package com.mcfjit.runtime;

import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class CompactBoundedCacheTest {

    @Test
    void lazyRotationBoundingAndPromotion() {
        CompactBoundedCache<String, Integer> cache = new CompactBoundedCache<>(4);
        assertTrue(cache.isEmpty());
        assertEquals(0, cache.size());
        assertNull(cache.get("missing"));

        // Fill generation 1 (genCapacity = 2)
        assertNull(cache.put("a", 1));
        assertNull(cache.put("b", 2));
        assertEquals(2, cache.size());

        // Trigger rotation into previous; max bound stays 4
        assertNull(cache.put("c", 3));
        assertEquals(3, cache.size());

        // Promote "a" back into current (current.size() was 1 < 2)
        assertEquals(1, cache.get("a"));
        // Next rotation evicts previous ("b") while retaining promoted "a" and "c"
        assertNull(cache.put("d", 4));
        assertEquals(4, cache.get("d"));
        assertEquals(1, cache.get("a"));
        assertEquals(3, cache.get("c"));
        assertNull(cache.get("b"));
        assertTrue(cache.size() <= 4);

        cache.clear();
        assertTrue(cache.isEmpty());
        assertEquals(0, cache.size());
    }

    @Test
    void computeIfAbsentRunsOutsideLockAndRejectsStaleClear() {
        CompactBoundedCache<String, String> cache = new CompactBoundedCache<>(4);
        AtomicInteger calls = new AtomicInteger();

        // Reentrant computeIfAbsent proves mappingFunction runs outside monitor
        String v = cache.computeIfAbsent("outer", k -> {
            calls.incrementAndGet();
            return cache.computeIfAbsent("inner", k2 -> "ok") + "!";
        });
        assertEquals("ok!", v);
        assertEquals("ok", cache.get("inner"));
        assertEquals("ok!", cache.get("outer"));
        assertEquals(1, calls.get());

        // Clear during computeIfAbsent prevents stale resurrection
        String stale = cache.computeIfAbsent("k", k -> {
            cache.clear();
            return "stale";
        });
        assertEquals("stale", stale);
        assertNull(cache.get("k"));
    }
}
