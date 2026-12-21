package com.mcfjit.turbo.common;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.IntConsumer;

/**
 * Shared static inverted index mapping discrete keys {@code K} (such as {@code Item}, {@code Block},
 * {@code EntityType}, {@code Biome}, or {@code ResourceKey}) to primitive {@link DenseIdList}
 * posting lists of dense {@code criterionId}s, with lazy tag binding and pending-tag resolution.
 * <p>
 * Constructed ONCE per trigger per server across ALL online players: eliminates per-player tag
 * expansion and per-player {@code HashMap<K, LinkedHashSet<L>>} duplication ($O(P \cdot A \cdot K) \to O(A \cdot K)$).
 * <p>
 * Hot-path reads ({@link #rawBucket(Object)}, {@link #rawPending()}, {@link #isBound(int)},
 * {@link #isPending(int)}) are lock-free and JMM-safe using a lock-free-read identity table or
 * {@link ConcurrentHashMap}, {@link VarHandle} acquire/release on {@code states}, and copy-on-write
 * {@link DenseIdList} snapshots.
 *
 * @param <K> discrete lookup key type
 */
public final class SharedHolderSetIndex<K> {

    private static final VarHandle BYTE_ARRAY_VH = MethodHandles.arrayElementVarHandle(byte[].class);
    private static final VarHandle NODE_ARRAY_VH = MethodHandles.arrayElementVarHandle(IdentityNode[].class);

    private static final byte STATE_ABSENT = 0;
    private static final byte STATE_BOUND = 1;
    private static final byte STATE_PENDING = 2;

    /**
     * Zero-allocation lock-free-read identity map node (immutable once published).
     */
    private static final class IdentityNode {
        final Object key;
        final DenseIdList value;
        final IdentityNode next;

        IdentityNode(Object key, DenseIdList value, IdentityNode next) {
            this.key = key;
            this.value = value;
            this.next = next;
        }
    }

    /**
     * Lock-free-read identity-keyed table supporting add, remove, and clear without mutating
     * published nodes or resizing in place.
     */
    private static final class IdentityBucketTable<K> {
        private static final int INITIAL_CAP = 16;
        private volatile IdentityNode[] table = new IdentityNode[INITIAL_CAP];
        private volatile int size;

        DenseIdList get(K key) {
            if (key == null) return null;
            IdentityNode[] t = this.table;
            int idx = mix(System.identityHashCode(key)) & (t.length - 1);
            for (IdentityNode n = (IdentityNode) NODE_ARRAY_VH.getAcquire(t, idx); n != null; n = n.next) {
                if (n.key == key) {
                    return n.value;
                }
            }
            return null;
        }

        synchronized DenseIdList getOrCreate(K key) {
            IdentityNode[] t = this.table;
            int idx = mix(System.identityHashCode(key)) & (t.length - 1);
            IdentityNode head = t[idx];
            for (IdentityNode n = head; n != null; n = n.next) {
                if (n.key == key) {
                    return n.value;
                }
            }
            DenseIdList created = new DenseIdList();
            if ((this.size + 1) > ((t.length * 3) >>> 2)) {
                IdentityNode[] grown = resize(t);
                int gIdx = mix(System.identityHashCode(key)) & (grown.length - 1);
                grown[gIdx] = new IdentityNode(key, created, grown[gIdx]);
                this.table = grown;
                this.size++;
            } else {
                NODE_ARRAY_VH.setRelease(t, idx, new IdentityNode(key, created, head));
                this.size++;
            }
            return created;
        }

        synchronized void remove(K key) {
            IdentityNode[] t = this.table;
            int idx = mix(System.identityHashCode(key)) & (t.length - 1);
            IdentityNode head = t[idx];
            boolean found = false;
            for (IdentityNode n = head; n != null; n = n.next) {
                if (n.key == key) {
                    found = true;
                    break;
                }
            }
            if (!found) {
                return;
            }
            IdentityNode rebuilt = null;
            for (IdentityNode n = head; n != null; n = n.next) {
                if (n.key != key) {
                    rebuilt = new IdentityNode(n.key, n.value, rebuilt);
                }
            }
            NODE_ARRAY_VH.setRelease(t, idx, rebuilt);
            this.size--;
        }

        boolean isEmpty() {
            return this.size == 0;
        }

        synchronized void clear() {
            if (this.size > 0) {
                this.table = new IdentityNode[INITIAL_CAP];
                this.size = 0;
            }
        }

        private static IdentityNode[] resize(IdentityNode[] old) {
            int newCap = old.length << 1;
            int mask = newCap - 1;
            IdentityNode[] next = new IdentityNode[newCap];
            for (int i = 0; i < old.length; i++) {
                for (IdentityNode n = old[i]; n != null; n = n.next) {
                    int idx = mix(System.identityHashCode(n.key)) & mask;
                    next[idx] = new IdentityNode(n.key, n.value, next[idx]);
                }
            }
            return next;
        }

        private static int mix(int h) {
            return h ^ (h >>> 16);
        }
    }

    private final boolean identityKeys;
    private final IdentityBucketTable<K> identityByKey;
    private final ConcurrentHashMap<K, DenseIdList> equalityByKey;
    private final DenseIdList pending = new DenseIdList();

    private volatile byte[] states = new byte[16];
    private Object[] pendingSources = new Object[16];
    private Object[] boundKeys = new Object[16];

    private volatile int indexedCount;
    private volatile int pendingCount;

    private SharedHolderSetIndex(boolean identityKeys) {
        this.identityKeys = identityKeys;
        if (identityKeys) {
            this.identityByKey = new IdentityBucketTable<>();
            this.equalityByKey = null;
        } else {
            this.identityByKey = null;
            this.equalityByKey = new ConcurrentHashMap<>();
        }
    }

    public static <K> SharedHolderSetIndex<K> identityKeyed() {
        return new SharedHolderSetIndex<>(true);
    }

    public static <K> SharedHolderSetIndex<K> equalityKeyed() {
        return new SharedHolderSetIndex<>(false);
    }

    private DenseIdList getOrCreateBucket(K key) {
        if (identityKeys) {
            return identityByKey.getOrCreate(key);
        }
        return equalityByKey.computeIfAbsent(key, k -> new DenseIdList());
    }

    private void removeEmptyBucket(K key, DenseIdList list) {
        if (identityKeys) {
            if (list.isEmpty()) {
                identityByKey.remove(key);
            }
        } else {
            if (list.isEmpty()) {
                equalityByKey.remove(key, list);
            }
        }
    }

    private void ensureCapacity(int id) {
        if (id < states.length) {
            return;
        }
        int newCap = states.length;
        while (newCap <= id) {
            newCap <<= 1;
        }
        pendingSources = Arrays.copyOf(pendingSources, newCap);
        boundKeys = Arrays.copyOf(boundKeys, newCap);
        states = Arrays.copyOf(states, newCap);
    }

    private byte getStateAcquire(int id) {
        byte[] s = this.states;
        return (id >= 0 && id < s.length) ? (byte) BYTE_ARRAY_VH.getAcquire(s, id) : STATE_ABSENT;
    }

    private void setStateRelease(int id, byte value) {
        BYTE_ARRAY_VH.setRelease(this.states, id, value);
    }

    public HolderSetBucket.AddResult add(int id, HolderSetBucket.KeySource<K> source) {
        Objects.requireNonNull(source, "source");
        if (id < 0) {
            throw new IllegalArgumentException("Negative criterion id: " + id);
        }
        ensureCapacity(id);
        if (getStateAcquire(id) != STATE_ABSENT) {
            return HolderSetBucket.AddResult.ALREADY_PRESENT;
        }
        if (source.isBound()) {
            List<K> resolved = extractResolvedKeys(source);
            if (resolved == null) {
                return HolderSetBucket.AddResult.FALLBACK_WILDCARD;
            }
            commitBoundKeys(id, resolved);
            return HolderSetBucket.AddResult.BOUND;
        }
        pendingSources[id] = source;
        setStateRelease(id, STATE_PENDING);
        pending.addUnchecked(id);
        pendingCount = pending.size();
        return HolderSetBucket.AddResult.PENDING;
    }

    public HolderSetBucket.AddResult addDirectKey(int id, K key) {
        Objects.requireNonNull(key, "key");
        if (id < 0) {
            throw new IllegalArgumentException("Negative criterion id: " + id);
        }
        ensureCapacity(id);
        if (getStateAcquire(id) != STATE_ABSENT) {
            return HolderSetBucket.AddResult.ALREADY_PRESENT;
        }
        boundKeys[id] = List.of(key);
        getOrCreateBucket(key).addUnchecked(id);
        indexedCount++;
        setStateRelease(id, STATE_BOUND);
        return HolderSetBucket.AddResult.BOUND;
    }

    private List<K> extractResolvedKeys(HolderSetBucket.KeySource<K> source) {
        List<K> resolved = new ArrayList<>(4);
        Set<K> dedup = identityKeys
                ? Collections.newSetFromMap(new IdentityHashMap<>(4))
                : new HashSet<>(4);
        boolean ok = source.extractKeys(key -> {
            if (key != null && dedup.add(key)) {
                resolved.add(key);
            }
        });
        return ok ? resolved : null;
    }

    private void commitBoundKeys(int id, List<K> resolved) {
        pendingSources[id] = null;
        boundKeys[id] = resolved;
        for (int i = 0, n = resolved.size(); i < n; i++) {
            getOrCreateBucket(resolved.get(i)).addUnchecked(id);
        }
        indexedCount++;
        setStateRelease(id, STATE_BOUND);
    }

    /**
     * Exception- and re-entrancy-safe resolution of pending unbound sources.
     * Iterates an immutable snapshot of pending IDs, extracts keys BEFORE mutating internal
     * state (so exceptions leave the entry cleanly pending), and updates {@code pendingCount}
     * before invoking callbacks.
     */
    @SuppressWarnings("unchecked")
    public void tryResolvePending(IntConsumer onBound, IntConsumer onFallback) {
        int[] snapshot = pending.rawArray();
        if (snapshot.length == 0) {
            pendingCount = 0;
            return;
        }
        for (int idx = 0, n = snapshot.length; idx < n; idx++) {
            int id = snapshot[idx];
            if (id < 0 || id >= states.length || getStateAcquire(id) != STATE_PENDING) {
                pending.remove(id);
                pendingCount = pending.size();
                continue;
            }
            HolderSetBucket.KeySource<K> src = (id < pendingSources.length)
                    ? (HolderSetBucket.KeySource<K>) pendingSources[id]
                    : null;
            if (src == null) {
                pending.remove(id);
                setStateRelease(id, STATE_ABSENT);
                pendingCount = pending.size();
                continue;
            }
            if (!src.isBound()) {
                continue;
            }
            // Extract keys BEFORE mutating pending/states so exceptions leave invariants intact
            List<K> resolved = extractResolvedKeys(src);
            // Re-check in case extractKeys re-entrantly removed or cleared this ID
            if (id >= states.length || getStateAcquire(id) != STATE_PENDING || pendingSources[id] != src) {
                pendingCount = pending.size();
                continue;
            }
            pending.remove(id);
            pendingSources[id] = null;
            pendingCount = pending.size();
            if (resolved != null) {
                commitBoundKeys(id, resolved);
                if (onBound != null) {
                    onBound.accept(id);
                }
            } else {
                setStateRelease(id, STATE_ABSENT);
                if (onFallback != null) {
                    onFallback.accept(id);
                }
            }
        }
        pendingCount = pending.size();
    }

    public void tryResolvePending(IntConsumer onFallback) {
        tryResolvePending(null, onFallback);
    }

    @SuppressWarnings("unchecked")
    public boolean remove(int id) {
        if (id < 0 || id >= states.length) {
            return false;
        }
        byte st = getStateAcquire(id);
        if (st == STATE_ABSENT) {
            return false;
        }
        setStateRelease(id, STATE_ABSENT);
        if (st == STATE_BOUND) {
            indexedCount--;
            List<K> keys = (List<K>) boundKeys[id];
            boundKeys[id] = null;
            if (keys != null) {
                for (int i = 0, n = keys.size(); i < n; i++) {
                    K key = keys.get(i);
                    DenseIdList list = rawBucket(key);
                    if (list != null) {
                        list.remove(id);
                        if (list.isEmpty()) {
                            removeEmptyBucket(key, list);
                        }
                    }
                }
            }
        } else {
            pendingSources[id] = null;
            pending.remove(id);
            pendingCount = pending.size();
        }
        return true;
    }

    public boolean contains(int id) {
        return getStateAcquire(id) != STATE_ABSENT;
    }

    public boolean isBound(int id) {
        return getStateAcquire(id) == STATE_BOUND;
    }

    public boolean isPending(int id) {
        return getStateAcquire(id) == STATE_PENDING;
    }

    public boolean hasPending() {
        return pendingCount > 0;
    }

    public DenseIdList rawBucket(K key) {
        if (key == null) return null;
        return identityKeys ? identityByKey.get(key) : equalityByKey.get(key);
    }

    public DenseIdList rawPending() {
        return pending;
    }

    public int indexedCount() {
        return indexedCount;
    }

    public int pendingCount() {
        return pendingCount;
    }

    public boolean hasIndexedKeys() {
        return identityKeys ? !identityByKey.isEmpty() : !equalityByKey.isEmpty();
    }

    public boolean isEmpty() {
        return indexedCount == 0 && pendingCount == 0;
    }

    public void clear() {
        if (identityKeys) {
            identityByKey.clear();
        } else {
            equalityByKey.clear();
        }
        pending.clear();
        byte[] s = this.states;
        for (int i = 0; i < s.length; i++) {
            BYTE_ARRAY_VH.setRelease(s, i, STATE_ABSENT);
        }
        Arrays.fill(pendingSources, null);
        Arrays.fill(boundKeys, null);
        indexedCount = 0;
        pendingCount = 0;
    }
}
