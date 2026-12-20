package com.mcfjit.runtime;

import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;

/**
 * Lock-free, zero-write-barrier read-hot bounded cache (dual-generation {@link ConcurrentHashMap}).
 * <p>
 * Unlike {@link BoundedLruCache} (which acquires a {@code ReentrantLock} and mutates four Old-Gen
 * {@code LinkedHashMap} pointers on every {@code get()}), {@link #get(Object)} performs strictly
 * lock-free, write-free reads with ZERO G1 SATB or card-table write barriers.
 * <p>
 * Memory stays strictly bounded at {@code maxCapacity}: when the active generation reaches its
 * per-generation budget ({@code max(1, maxCapacity / 2)}), it atomically rotates into
 * {@code previous} and a fresh {@code current} table is allocated. Calling {@link #clear()}
 * releases both tables immediately for GC.
 */
public final class BoundedReadCache<K, V> {

    private final int maxCapacity;
    private final int genCapacity;
    private final Object rotationLock = new Object();
    private volatile ConcurrentHashMap<K, V> current;
    private volatile ConcurrentHashMap<K, V> previous;
    private volatile long rotations;

    public BoundedReadCache(int maxCapacity) {
        if (maxCapacity <= 0) {
            throw new IllegalArgumentException("maxCapacity must be > 0, got " + maxCapacity);
        }
        this.maxCapacity = maxCapacity;
        this.genCapacity = Math.max(1, maxCapacity >>> 1);
        this.current = new ConcurrentHashMap<>(Math.min(this.genCapacity, 64));
        this.previous = null;
    }

    public int maxCapacity() {
        return maxCapacity;
    }

    /**
     * Lock-free, write-free lookup. Performs ZERO synchronization and ZERO field mutations.
     */
    public V get(K key) {
        V v = current.get(key);
        if (v != null) {
            return v;
        }
        ConcurrentHashMap<K, V> prev = previous;
        return prev != null ? prev.get(key) : null;
    }

    public V put(K key, V value) {
        Objects.requireNonNull(key, "key");
        Objects.requireNonNull(value, "value");
        ConcurrentHashMap<K, V> cur = current;
        if (cur.size() >= genCapacity && !cur.containsKey(key)) {
            cur = rotateIfNeeded();
        }
        V old = cur.put(key, value);
        ConcurrentHashMap<K, V> prev = previous;
        if (prev != null) {
            V prevOld = prev.remove(key);
            if (old == null) {
                old = prevOld;
            }
        }
        return old;
    }

    /**
     * Lock-free hit path; computes {@code mappingFunction} outside any lock on miss and bounds
     * insertion by rotating generations when {@code current} reaches its per-generation budget.
     */
    public V computeIfAbsent(K key, Function<? super K, ? extends V> mappingFunction) {
        Objects.requireNonNull(key, "key");
        Objects.requireNonNull(mappingFunction, "mappingFunction");
        V existing = get(key);
        if (existing != null) {
            return existing;
        }
        V computed = mappingFunction.apply(key);
        if (computed == null) {
            return null;
        }
        ConcurrentHashMap<K, V> cur = current;
        if (cur.size() >= genCapacity && !cur.containsKey(key)) {
            cur = rotateIfNeeded();
        }
        V raced = cur.putIfAbsent(key, computed);
        if (raced != null) {
            return raced;
        }
        ConcurrentHashMap<K, V> prev = previous;
        if (prev != null) {
            prev.remove(key);
        }
        return computed;
    }

    public V remove(K key) {
        Objects.requireNonNull(key, "key");
        V removed = current.remove(key);
        ConcurrentHashMap<K, V> prev = previous;
        if (prev != null) {
            V prevRemoved = prev.remove(key);
            if (removed == null) {
                removed = prevRemoved;
            }
        }
        return removed;
    }

    public void clear() {
        synchronized (rotationLock) {
            current = new ConcurrentHashMap<>(Math.min(genCapacity, 64));
            previous = null;
        }
    }

    public int size() {
        int s = current.size();
        ConcurrentHashMap<K, V> prev = previous;
        return prev != null ? s + prev.size() : s;
    }

    public boolean isEmpty() {
        if (!current.isEmpty()) {
            return false;
        }
        ConcurrentHashMap<K, V> prev = previous;
        return prev == null || prev.isEmpty();
    }

    public long rotations() {
        return rotations;
    }

    private ConcurrentHashMap<K, V> rotateIfNeeded() {
        synchronized (rotationLock) {
            ConcurrentHashMap<K, V> cur = current;
            if (cur.size() < genCapacity) {
                return cur;
            }
            ConcurrentHashMap<K, V> next = new ConcurrentHashMap<>(Math.min(genCapacity, 64));
            previous = (maxCapacity == 1) ? null : cur;
            current = next;
            rotations++;
            return next;
        }
    }
}
