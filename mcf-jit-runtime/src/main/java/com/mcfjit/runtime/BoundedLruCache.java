package com.mcfjit.runtime;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Function;

/**
 * Thread-safe, strictly bounded LRU cache with deterministic eviction and zero static mutable state (ADR-7).
 * <p>
 * Designed to replace unbounded {@code ConcurrentHashMap} caches across server-scoped and
 * generation-scoped runtime contexts (fake player names, dynamic macro templates, parsed selectors,
 * transient {@code LootItemCondition} SPI entries, etc.).
 */
public final class BoundedLruCache<K, V> {

    private final int maxCapacity;
    private final ReentrantLock lock = new ReentrantLock();
    private final LinkedHashMap<K, V> map;
    private final AtomicLong hits = new AtomicLong(0);
    private final AtomicLong misses = new AtomicLong(0);
    private final AtomicLong evictions = new AtomicLong(0);

    public BoundedLruCache(int maxCapacity) {
        if (maxCapacity <= 0) {
            throw new IllegalArgumentException("maxCapacity must be > 0, got " + maxCapacity);
        }
        this.maxCapacity = maxCapacity;
        int initialCap = Math.min(maxCapacity, 64);
        this.map = new LinkedHashMap<>(initialCap, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<K, V> eldest) {
                if (size() > maxCapacity) {
                    evictions.incrementAndGet();
                    return true;
                }
                return false;
            }
        };
    }

    public int maxCapacity() {
        return maxCapacity;
    }

    public V get(K key) {
        Objects.requireNonNull(key, "key");
        lock.lock();
        try {
            V v = map.get(key);
            if (v != null) hits.incrementAndGet();
            else misses.incrementAndGet();
            return v;
        } finally {
            lock.unlock();
        }
    }

    public V put(K key, V value) {
        Objects.requireNonNull(key, "key");
        Objects.requireNonNull(value, "value");
        lock.lock();
        try {
            return map.put(key, value);
        } finally {
            lock.unlock();
        }
    }

    /**
     * Looks up {@code key}; on miss, computes the value outside the lock if desired or safely inserts
     * non-null computed results under the lock without retaining unbounded entries.
     */
    public V computeIfAbsent(K key, Function<? super K, ? extends V> mappingFunction) {
        Objects.requireNonNull(key, "key");
        Objects.requireNonNull(mappingFunction, "mappingFunction");
        lock.lock();
        try {
            V existing = map.get(key);
            if (existing != null) {
                hits.incrementAndGet();
                return existing;
            }
        } finally {
            lock.unlock();
        }
        misses.incrementAndGet();
        V computed = mappingFunction.apply(key);
        if (computed == null) {
            return null;
        }
        lock.lock();
        try {
            V raced = map.get(key);
            if (raced != null) {
                return raced;
            }
            map.put(key, computed);
            return computed;
        } finally {
            lock.unlock();
        }
    }

    public V remove(K key) {
        Objects.requireNonNull(key, "key");
        lock.lock();
        try {
            return map.remove(key);
        } finally {
            lock.unlock();
        }
    }

    public void clear() {
        lock.lock();
        try {
            map.clear();
        } finally {
            lock.unlock();
        }
    }

    public int size() {
        lock.lock();
        try {
            return map.size();
        } finally {
            lock.unlock();
        }
    }

    public long hits() { return hits.get(); }
    public long misses() { return misses.get(); }
    public long evictions() { return evictions.get(); }

    public void resetStats() {
        hits.set(0);
        misses.set(0);
        evictions.set(0);
    }
}
