package com.mcfjit.runtime;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.util.Objects;
import java.util.function.Function;

/**
 * Lock-free, zero-write-barrier read-hot bounded identity cache (dual-generation open-addressed
 * {@code System.identityHashCode} + {@code ==} table).
 * <p>
 * Designed as a general-purpose fast front-end for immutable IR/model objects mapped to runtime
 * artifacts (avoiding deep structural {@code hashCode()}/{@code equals()} traversal on repeated
 * constant references). {@link #get(Object)} performs strictly lock-free, allocation-free,
 * write-free reads with ZERO calls to {@code key.hashCode()} or {@code key.equals(Object)} and
 * ZERO G1 SATB/card-table write barriers.
 * <p>
 * Memory stays strictly bounded at {@code maxCapacity}: when the active generation reaches its
 * per-generation budget ({@code max(1, maxCapacity / 2)}), it atomically rotates into
 * {@code previous} and a fresh {@code current} table is allocated. Calling {@link #clear()}
 * releases both tables immediately for GC.
 */
public final class BoundedIdentityCache<K, V> {

    private static final VarHandle OBJ_ARRAY_VH = MethodHandles.arrayElementVarHandle(Object[].class);
    private static final Object REMOVED = new Object();
    private static final int MIN_TABLE_CAP = 16;

    private static final class Table {
        final Object[] keys;
        final Object[] vals;
        final int mask;
        final int growThreshold;
        int usedSlots;
        int liveCount;

        Table(int capacity) {
            this.keys = new Object[capacity];
            this.vals = new Object[capacity];
            this.mask = capacity - 1;
            this.growThreshold = capacity >>> 1;
        }
    }

    private final int maxCapacity;
    private final int genCapacity;
    private final int initialTableCap;
    private final int maxTableCap;
    private final Object writeLock = new Object();
    private volatile Table current;
    private volatile Table previous;
    private volatile long rotations;

    public BoundedIdentityCache(int maxCapacity) {
        if (maxCapacity <= 0) {
            throw new IllegalArgumentException("maxCapacity must be > 0, got " + maxCapacity);
        }
        this.maxCapacity = maxCapacity;
        this.genCapacity = Math.max(1, maxCapacity >>> 1);
        this.maxTableCap = ceilPow2(Math.max(MIN_TABLE_CAP, this.genCapacity * 2L));
        this.initialTableCap = Math.min(this.maxTableCap, 32);
        this.current = new Table(this.initialTableCap);
        this.previous = null;
    }

    public int maxCapacity() {
        return maxCapacity;
    }

    /**
     * Lock-free, write-free identity lookup. Never calls {@code key.hashCode()} or
     * {@code key.equals(Object)}.
     */
    public V get(K key) {
        if (key == null) {
            return null;
        }
        int hash = mix(System.identityHashCode(key));
        V v = lookup(current, key, hash);
        if (v != null) {
            return v;
        }
        Table prev = previous;
        return prev != null ? lookup(prev, key, hash) : null;
    }

    /**
     * Lock-free, write-free identity lookup on the active {@code current} generation; if found
     * only in {@code previous}, lazily promotes the entry into {@code current} so hot entries
     * survive subsequent generation rotations. Never calls {@code key.hashCode()} or
     * {@code key.equals(Object)}.
     */
    @SuppressWarnings("unchecked")
    public V getPromoting(K key) {
        if (key == null) {
            return null;
        }
        int hash = mix(System.identityHashCode(key));
        V v = lookup(current, key, hash);
        if (v != null) {
            return v;
        }
        Table prev = previous;
        if (prev == null) {
            return null;
        }
        v = lookup(prev, key, hash);
        if (v == null) {
            return null;
        }
        synchronized (writeLock) {
            Table cur = current;
            int idx = findSlot(cur, key, hash);
            if (idx >= 0) {
                Object curVal = cur.vals[idx];
                if (curVal != REMOVED) {
                    return (V) curVal;
                }
            }
            Table curPrev = previous;
            if (curPrev != prev) {
                return v;
            }
            int prevIdx = findSlot(curPrev, key, hash);
            if (prevIdx < 0) {
                return v;
            }
            Object livePrevVal = curPrev.vals[prevIdx];
            if (livePrevVal == REMOVED) {
                return v;
            }
            if (idx >= 0) {
                OBJ_ARRAY_VH.setRelease(cur.vals, idx, livePrevVal);
                cur.liveCount++;
            } else {
                cur = ensureCapacityForInsert(cur);
                insertNew(cur, key, livePrevVal, hash);
            }
            if (previous == curPrev) {
                OBJ_ARRAY_VH.setRelease(curPrev.vals, prevIdx, REMOVED);
                curPrev.liveCount--;
            }
            return (V) livePrevVal;
        }
    }

    @SuppressWarnings("unchecked")
    public V put(K key, V value) {
        Objects.requireNonNull(key, "key");
        Objects.requireNonNull(value, "value");
        int hash = mix(System.identityHashCode(key));
        synchronized (writeLock) {
            Table cur = current;
            int idx = findSlot(cur, key, hash);
            if (idx >= 0) {
                Object prevVal = cur.vals[idx];
                OBJ_ARRAY_VH.setRelease(cur.vals, idx, value);
                if (prevVal == REMOVED) {
                    cur.liveCount++;
                    return removeFromTable(previous, key, hash);
                }
                removeFromTable(previous, key, hash);
                return (V) prevVal;
            }
            cur = ensureCapacityForInsert(cur);
            insertNew(cur, key, value, hash);
            return removeFromTable(previous, key, hash);
        }
    }

    /**
     * Lock-free identity hit path; computes {@code mappingFunction} outside any lock on miss
     * and bounds insertion by rotating generations when {@code current} reaches its budget.
     */
    @SuppressWarnings("unchecked")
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
        int hash = mix(System.identityHashCode(key));
        synchronized (writeLock) {
            Table cur = current;
            int idx = findSlot(cur, key, hash);
            if (idx >= 0) {
                Object curVal = cur.vals[idx];
                if (curVal != REMOVED) {
                    return (V) curVal;
                }
                OBJ_ARRAY_VH.setRelease(cur.vals, idx, computed);
                cur.liveCount++;
                removeFromTable(previous, key, hash);
                return computed;
            }
            cur = ensureCapacityForInsert(cur);
            insertNew(cur, key, computed, hash);
            removeFromTable(previous, key, hash);
            return computed;
        }
    }

    @SuppressWarnings("unchecked")
    public V remove(K key) {
        Objects.requireNonNull(key, "key");
        int hash = mix(System.identityHashCode(key));
        synchronized (writeLock) {
            V removed = removeFromTable(current, key, hash);
            V prevRemoved = removeFromTable(previous, key, hash);
            return removed != null ? removed : prevRemoved;
        }
    }

    public void clear() {
        synchronized (writeLock) {
            current = new Table(initialTableCap);
            previous = null;
        }
    }

    public int size() {
        synchronized (writeLock) {
            int s = current.liveCount;
            Table prev = previous;
            return prev != null ? s + prev.liveCount : s;
        }
    }

    public boolean isEmpty() {
        return size() == 0;
    }

    public long rotations() {
        return rotations;
    }

    @SuppressWarnings("unchecked")
    private static <V> V lookup(Table table, Object key, int hash) {
        Object[] keys = table.keys;
        int mask = table.mask;
        int idx = hash & mask;
        while (true) {
            Object k = OBJ_ARRAY_VH.getAcquire(keys, idx);
            if (k == key) {
                Object v = OBJ_ARRAY_VH.getAcquire(table.vals, idx);
                return v == REMOVED ? null : (V) v;
            }
            if (k == null) {
                return null;
            }
            idx = (idx + 1) & mask;
        }
    }

    private static int findSlot(Table table, Object key, int hash) {
        Object[] keys = table.keys;
        int mask = table.mask;
        int idx = hash & mask;
        while (true) {
            Object k = keys[idx];
            if (k == key) {
                return idx;
            }
            if (k == null) {
                return -1;
            }
            idx = (idx + 1) & mask;
        }
    }

    private Table ensureCapacityForInsert(Table cur) {
        if (cur.liveCount >= genCapacity) {
            Table next = new Table(initialTableCap);
            previous = (maxCapacity == 1) ? null : cur;
            current = next;
            rotations++;
            return next;
        }
        if (cur.usedSlots >= cur.growThreshold) {
            int nextCap = cur.keys.length < maxTableCap
                    ? Math.min(maxTableCap, cur.keys.length << 1)
                    : maxTableCap;
            Table rehashed = rehashLive(cur, nextCap);
            current = rehashed;
            return rehashed;
        }
        return cur;
    }

    private static Table rehashLive(Table old, int newCap) {
        Table fresh = new Table(newCap);
        Object[] oldKeys = old.keys;
        Object[] oldVals = old.vals;
        int mask = fresh.mask;
        for (int i = 0; i < oldKeys.length; i++) {
            Object k = oldKeys[i];
            if (k != null) {
                Object v = oldVals[i];
                if (v != REMOVED) {
                    int idx = mix(System.identityHashCode(k)) & mask;
                    while (fresh.keys[idx] != null) {
                        idx = (idx + 1) & mask;
                    }
                    fresh.keys[idx] = k;
                    fresh.vals[idx] = v;
                    fresh.usedSlots++;
                    fresh.liveCount++;
                }
            }
        }
        return fresh;
    }

    private static void insertNew(Table table, Object key, Object value, int hash) {
        Object[] keys = table.keys;
        int mask = table.mask;
        int idx = hash & mask;
        while (keys[idx] != null) {
            idx = (idx + 1) & mask;
        }
        // Publish value BEFORE key with release semantics so lock-free getAcquire(keys, idx)
        // is guaranteed to observe the initialized value on all architectures.
        OBJ_ARRAY_VH.setRelease(table.vals, idx, value);
        OBJ_ARRAY_VH.setRelease(table.keys, idx, key);
        table.usedSlots++;
        table.liveCount++;
    }

    @SuppressWarnings("unchecked")
    private static <V> V removeFromTable(Table table, Object key, int hash) {
        if (table == null) {
            return null;
        }
        int idx = findSlot(table, key, hash);
        if (idx < 0) {
            return null;
        }
        Object prevVal = table.vals[idx];
        if (prevVal == REMOVED) {
            return null;
        }
        OBJ_ARRAY_VH.setRelease(table.vals, idx, REMOVED);
        table.liveCount--;
        return (V) prevVal;
    }

    private static int mix(int h) {
        int x = h * 0x9E3779B9;
        return x ^ (x >>> 16);
    }

    private static int ceilPow2(long value) {
        if (value <= MIN_TABLE_CAP) {
            return MIN_TABLE_CAP;
        }
        if (value >= (1L << 30)) {
            return 1 << 30;
        }
        return Integer.highestOneBit((int) (value - 1)) << 1;
    }
}
