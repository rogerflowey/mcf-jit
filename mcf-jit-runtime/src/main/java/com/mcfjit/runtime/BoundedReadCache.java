package com.mcfjit.runtime;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;

/**
 * Lock-free, zero-write-barrier read-hot bounded cache (dual-generation {@link ConcurrentHashMap}
 * with atomic {@link Snapshot} publication and seqlock-guarded lazy hot-key promotion).
 * <p>
 * Unlike {@link BoundedLruCache} (which acquires a {@code ReentrantLock} and mutates four Old-Gen
 * {@code LinkedHashMap} pointers on every {@code get()}), {@link #get(Object)} on the active
 * generation performs strictly lock-free, write-free reads with ZERO G1 SATB or card-table write barriers.
 * <p>
 * Hits in the {@code previous} generation lazily promote into {@code current} ONLY when
 * {@code current.size() < genCapacity} (never triggering rotation on {@code get()}), guarded by a
 * monotonic seqlock ({@code removeSeq}) and snapshot identity check so concurrent {@link #remove},
 * {@link #put}, or {@link #clear} can never suffer zombie resurrection.
 * <p>
 * Memory stays strictly bounded at {@code maxCapacity}: mutations synchronize on {@code rotationLock},
 * ensuring atomic generation rotation, zero self-deletion races, and linearizable {@link #clear()}
 * rejection of stale in-flight {@link #computeIfAbsent} computations.
 */
public final class BoundedReadCache<K, V> {

    private record Snapshot<K, V>(
            ConcurrentHashMap<K, V> current,
            ConcurrentHashMap<K, V> previous,
            long epoch
    ) {}

    private final int maxCapacity;
    private final int genCapacity;
    private final Object rotationLock = new Object();
    private volatile Snapshot<K, V> state;
    private volatile long prevRemoveSeq;
    private volatile long clearSeq;
    private volatile long rotations;

    public BoundedReadCache(int maxCapacity) {
        if (maxCapacity <= 0) {
            throw new IllegalArgumentException("maxCapacity must be > 0, got " + maxCapacity);
        }
        this.maxCapacity = maxCapacity;
        this.genCapacity = Math.max(1, maxCapacity >>> 1);
        this.state = new Snapshot<>(new ConcurrentHashMap<>(Math.min(this.genCapacity, 64)), null, 0L);
    }

    public int maxCapacity() {
        return maxCapacity;
    }

    /**
     * Lock-free active-generation lookup: performs ZERO synchronization and ZERO writes
     * (ZERO G1 write barriers). Previous-generation hits lazily promote into {@code current}
     * at most once per generation when {@code current.size() < genCapacity}, synchronized
     * against {@code remove}/{@code clear}/{@code put} so a removed key can never reappear.
     */
    public V get(K key) {
        for (int attempt = 0; attempt < 8; attempt++) {
            long seq0 = this.prevRemoveSeq;
            Snapshot<K, V> snap = this.state;
            V v = snap.current.get(key);
            if (v != null) {
                return v;
            }
            ConcurrentHashMap<K, V> prev = snap.previous;
            if (prev != null) {
                v = prev.get(key);
                if (v != null) {
                    if (snap.current.size() < genCapacity && this.state == snap) {
                        synchronized (rotationLock) {
                            Snapshot<K, V> locked = this.state;
                            if (locked == snap && locked.previous == prev && locked.current.size() < genCapacity) {
                                V stillPresent = prev.get(key);
                                if (stillPresent != null) {
                                    locked.current.putIfAbsent(key, stillPresent);
                                }
                            }
                        }
                    }
                    return v;
                }
            }
            if (this.prevRemoveSeq == seq0 && this.state == snap) {
                return null;
            }
        }
        synchronized (rotationLock) {
            Snapshot<K, V> snap = this.state;
            V v = snap.current.get(key);
            if (v != null) {
                return v;
            }
            return snap.previous != null ? snap.previous.get(key) : null;
        }
    }

    public V put(K key, V value) {
        Objects.requireNonNull(key, "key");
        Objects.requireNonNull(value, "value");
        synchronized (rotationLock) {
            Snapshot<K, V> snap = this.state;
            ConcurrentHashMap<K, V> cur = snap.current;
            ConcurrentHashMap<K, V> prev = snap.previous;
            if (cur.size() >= genCapacity && !cur.containsKey(key)) {
                ConcurrentHashMap<K, V> next = new ConcurrentHashMap<>(Math.min(genCapacity, 64));
                next.put(key, value);
                ConcurrentHashMap<K, V> newPrev = (maxCapacity == 1) ? null : cur;
                this.state = new Snapshot<>(next, newPrev, snap.epoch + 1L);
                rotations++;
                if (prev != null) {
                    this.prevRemoveSeq = this.prevRemoveSeq + 1L;
                    return prev.remove(key);
                }
                return null;
            }
            V old = cur.put(key, value);
            V prevOld = null;
            if (prev != null && prev.containsKey(key)) {
                this.prevRemoveSeq = this.prevRemoveSeq + 1L;
                prevOld = prev.remove(key);
            }
            return old != null ? old : prevOld;
        }
    }

    /**
     * Lock-free hit path; computes {@code mappingFunction} outside any lock on miss and validates
     * {@code clearSeq} under {@code rotationLock} before publishing so stale pre-clear computations
     * never pollute a freshly cleared cache.
     */
    public V computeIfAbsent(K key, Function<? super K, ? extends V> mappingFunction) {
        Objects.requireNonNull(key, "key");
        Objects.requireNonNull(mappingFunction, "mappingFunction");
        V existing = get(key);
        if (existing != null) {
            return existing;
        }
        long startClearSeq = this.clearSeq;
        V computed = mappingFunction.apply(key);
        if (computed == null) {
            return null;
        }
        synchronized (rotationLock) {
            if (this.clearSeq != startClearSeq) {
                return computed;
            }
            Snapshot<K, V> snap = this.state;
            ConcurrentHashMap<K, V> cur = snap.current;
            V curVal = cur.get(key);
            if (curVal != null) {
                return curVal;
            }
            ConcurrentHashMap<K, V> prev = snap.previous;
            if (prev != null) {
                V prevVal = prev.get(key);
                if (prevVal != null) {
                    if (cur.size() < genCapacity) {
                        cur.putIfAbsent(key, prevVal);
                        this.prevRemoveSeq = this.prevRemoveSeq + 1L;
                        prev.remove(key);
                    }
                    return prevVal;
                }
            }
            if (cur.size() >= genCapacity) {
                ConcurrentHashMap<K, V> next = new ConcurrentHashMap<>(Math.min(genCapacity, 64));
                next.put(key, computed);
                ConcurrentHashMap<K, V> newPrev = (maxCapacity == 1) ? null : cur;
                this.state = new Snapshot<>(next, newPrev, snap.epoch + 1L);
                rotations++;
                return computed;
            }
            V raced = cur.putIfAbsent(key, computed);
            return raced != null ? raced : computed;
        }
    }

    public V remove(K key) {
        Objects.requireNonNull(key, "key");
        synchronized (rotationLock) {
            Snapshot<K, V> snap = this.state;
            V prevRemoved = snap.previous != null ? snap.previous.remove(key) : null;
            V curRemoved = snap.current.remove(key);
            return curRemoved != null ? curRemoved : prevRemoved;
        }
    }

    public void clear() {
        synchronized (rotationLock) {
            clearSeq++;
            Snapshot<K, V> snap = this.state;
            this.state = new Snapshot<>(
                    new ConcurrentHashMap<>(Math.min(genCapacity, 64)),
                    null,
                    snap.epoch + 1L);
        }
    }

    public int size() {
        Snapshot<K, V> snap = this.state;
        ConcurrentHashMap<K, V> cur = snap.current;
        ConcurrentHashMap<K, V> prev = snap.previous;
        int count = cur.size();
        if (prev != null && !prev.isEmpty()) {
            for (K k : prev.keySet()) {
                if (!cur.containsKey(k)) {
                    count++;
                }
            }
        }
        return count;
    }

    public boolean isEmpty() {
        Snapshot<K, V> snap = this.state;
        if (!snap.current.isEmpty()) {
            return false;
        }
        ConcurrentHashMap<K, V> prev = snap.previous;
        return prev == null || prev.isEmpty();
    }

    public long rotations() {
        return rotations;
    }

    /**
     * Returns a weakly-consistent snapshot of all currently cached values across active and
     * previous generations (deduplicated by key, preferring {@code current}). Intended for
     * cold telemetry/diagnostics paths such as {@code /mcfjit stats}.
     */
    public List<V> snapshotValues() {
        Snapshot<K, V> snap = this.state;
        ConcurrentHashMap<K, V> cur = snap.current;
        ConcurrentHashMap<K, V> prev = snap.previous;
        List<V> out = new ArrayList<>(cur.size() + (prev != null ? prev.size() : 0));
        out.addAll(cur.values());
        if (prev != null && !prev.isEmpty()) {
            for (Map.Entry<K, V> entry : prev.entrySet()) {
                if (!cur.containsKey(entry.getKey())) {
                    V v = entry.getValue();
                    if (v != null) {
                        out.add(v);
                    }
                }
            }
        }
        return out;
    }
}
