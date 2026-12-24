package com.mcfjit.runtime;

import java.util.HashMap;
import java.util.Objects;
import java.util.function.Function;

/**
 * Lightweight lazy dual-generation bounded cache for server-tick-thread-dominated tables.
 * <p>
 * Compared to {@link BoundedReadCache} (which eagerly allocates two {@link java.util.concurrent.ConcurrentHashMap}s,
 * a {@code Snapshot} record, and multiple volatile sequence counters per cache), this cache allocates
 * <b>zero</b> backing maps until the first write, uses compact {@link HashMap}s, and stays strictly
 * thread-safe via uncontended monitor synchronization (~1.5 ns on the server tick thread) while running
 * {@link #computeIfAbsent} mapping functions outside the lock to prevent reentrancy deadlocks.
 */
public final class CompactBoundedCache<K, V> {

    private final int maxCapacity;
    private final int genCapacity;
    private HashMap<K, V> current;
    private HashMap<K, V> previous;
    private long clearSeq;

    public CompactBoundedCache(int maxCapacity) {
        if (maxCapacity <= 0) {
            throw new IllegalArgumentException("maxCapacity must be > 0, got " + maxCapacity);
        }
        this.maxCapacity = maxCapacity;
        this.genCapacity = Math.max(1, maxCapacity >>> 1);
    }

    public int maxCapacity() {
        return maxCapacity;
    }

    public synchronized V get(K key) {
        if (key == null || current == null) {
            return null;
        }
        V v = current.get(key);
        if (v != null) {
            return v;
        }
        if (previous != null) {
            v = previous.get(key);
            if (v != null) {
                if (current.size() < genCapacity) {
                    current.putIfAbsent(key, v);
                    previous.remove(key);
                }
                return v;
            }
        }
        return null;
    }

    public synchronized V put(K key, V value) {
        Objects.requireNonNull(key, "key");
        Objects.requireNonNull(value, "value");
        if (current == null) {
            current = new HashMap<>(Math.min(genCapacity, 16));
        } else if (current.size() >= genCapacity && !current.containsKey(key)) {
            previous = (maxCapacity == 1) ? null : current;
            current = new HashMap<>(Math.min(genCapacity, 16));
        }
        V old = current.put(key, value);
        V prevOld = previous != null ? previous.remove(key) : null;
        return old != null ? old : prevOld;
    }

    public V computeIfAbsent(K key, Function<? super K, ? extends V> mappingFunction) {
        Objects.requireNonNull(key, "key");
        Objects.requireNonNull(mappingFunction, "mappingFunction");
        long startClearSeq;
        synchronized (this) {
            V existing = get(key);
            if (existing != null) {
                return existing;
            }
            startClearSeq = this.clearSeq;
        }
        V computed = mappingFunction.apply(key);
        if (computed == null) {
            return null;
        }
        synchronized (this) {
            if (this.clearSeq != startClearSeq) {
                return computed;
            }
            if (current == null) {
                current = new HashMap<>(Math.min(genCapacity, 16));
                current.put(key, computed);
                return computed;
            }
            V curVal = current.get(key);
            if (curVal != null) {
                return curVal;
            }
            if (previous != null) {
                V prevVal = previous.get(key);
                if (prevVal != null) {
                    if (current.size() < genCapacity) {
                        current.putIfAbsent(key, prevVal);
                        previous.remove(key);
                    }
                    return prevVal;
                }
            }
            if (current.size() >= genCapacity) {
                previous = (maxCapacity == 1) ? null : current;
                current = new HashMap<>(Math.min(genCapacity, 16));
            }
            current.put(key, computed);
            return computed;
        }
    }

    public synchronized V remove(K key) {
        Objects.requireNonNull(key, "key");
        V curRemoved = current != null ? current.remove(key) : null;
        V prevRemoved = previous != null ? previous.remove(key) : null;
        return curRemoved != null ? curRemoved : prevRemoved;
    }

    public synchronized void clear() {
        clearSeq++;
        current = null;
        previous = null;
    }

    public synchronized int size() {
        int count = current != null ? current.size() : 0;
        if (previous != null && !previous.isEmpty()) {
            for (K k : previous.keySet()) {
                if (current == null || !current.containsKey(k)) {
                    count++;
                }
            }
        }
        return count;
    }

    public synchronized boolean isEmpty() {
        return (current == null || current.isEmpty())
                && (previous == null || previous.isEmpty());
    }
}
