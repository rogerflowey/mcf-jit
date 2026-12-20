package com.mcfjit.turbo.common;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.IntConsumer;

/**
 * Shared static inverted index mapping discrete keys {@code K} (such as {@code Item}, {@code Block},
 * {@code EntityType}, {@code Biome}, or {@code ResourceKey}) to primitive {@link DenseIdList}
 * posting lists of dense {@code criterionId}s, with lazy tag binding and pending-tag resolution.
 * <p>
 * Constructed ONCE per trigger across ALL online players: eliminates per-player tag expansion and
 * per-player {@code HashMap<K, LinkedHashSet<L>>} duplication ($O(P \cdot A \cdot K) \to O(A \cdot K)$).
 *
 * @param <K> discrete lookup key type
 */
public final class SharedHolderSetIndex<K> {

    private static final byte STATE_ABSENT = 0;
    private static final byte STATE_BOUND = 1;
    private static final byte STATE_PENDING = 2;

    private final boolean identityKeys;
    private final Map<K, DenseIdList> byKey;
    private final DenseIdList pending = new DenseIdList();

    private volatile byte[] states = new byte[16];
    private Object[] pendingSources = new Object[16];
    private Object[] boundKeys = new Object[16];

    private int indexedCount;
    private volatile int pendingCount;

    private SharedHolderSetIndex(boolean identityKeys) {
        this.identityKeys = identityKeys;
        this.byKey = identityKeys ? new IdentityHashMap<>() : new HashMap<>();
    }

    public static <K> SharedHolderSetIndex<K> identityKeyed() {
        return new SharedHolderSetIndex<>(true);
    }

    public static <K> SharedHolderSetIndex<K> equalityKeyed() {
        return new SharedHolderSetIndex<>(false);
    }

    private void ensureCapacity(int id) {
        if (id < states.length) {
            return;
        }
        int newCap = states.length;
        while (newCap <= id) {
            newCap <<= 1;
        }
        states = Arrays.copyOf(states, newCap);
        pendingSources = Arrays.copyOf(pendingSources, newCap);
        boundKeys = Arrays.copyOf(boundKeys, newCap);
    }

    public HolderSetBucket.AddResult add(int id, HolderSetBucket.KeySource<K> source) {
        Objects.requireNonNull(source, "source");
        if (id < 0) {
            throw new IllegalArgumentException("Negative criterion id: " + id);
        }
        ensureCapacity(id);
        if (states[id] != STATE_ABSENT) {
            return HolderSetBucket.AddResult.ALREADY_PRESENT;
        }
        if (source.isBound()) {
            if (!bindIntoMap(id, source)) {
                return HolderSetBucket.AddResult.FALLBACK_WILDCARD;
            }
            return HolderSetBucket.AddResult.BOUND;
        }
        states[id] = STATE_PENDING;
        pendingSources[id] = source;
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
        if (states[id] != STATE_ABSENT) {
            return HolderSetBucket.AddResult.ALREADY_PRESENT;
        }
        states[id] = STATE_BOUND;
        boundKeys[id] = List.of(key);
        byKey.computeIfAbsent(key, k -> new DenseIdList()).addUnchecked(id);
        indexedCount++;
        return HolderSetBucket.AddResult.BOUND;
    }

    private boolean bindIntoMap(int id, HolderSetBucket.KeySource<K> source) {
        List<K> resolved = new ArrayList<>(4);
        Set<K> dedup = identityKeys
                ? Collections.newSetFromMap(new IdentityHashMap<>(4))
                : new HashSet<>(4);
        boolean ok = source.extractKeys(key -> {
            if (key != null && dedup.add(key)) {
                resolved.add(key);
            }
        });
        if (!ok) {
            return false;
        }
        states[id] = STATE_BOUND;
        pendingSources[id] = null;
        boundKeys[id] = resolved;
        for (int i = 0, n = resolved.size(); i < n; i++) {
            byKey.computeIfAbsent(resolved.get(i), k -> new DenseIdList()).addUnchecked(id);
        }
        indexedCount++;
        return true;
    }

    @SuppressWarnings("unchecked")
    public void tryResolvePending(IntConsumer onBound, IntConsumer onFallback) {
        if (pending.isEmpty()) {
            return;
        }
        int i = 0;
        while (i < pending.size()) {
            int id = pending.get(i);
            HolderSetBucket.KeySource<K> src = (id < pendingSources.length)
                    ? (HolderSetBucket.KeySource<K>) pendingSources[id]
                    : null;
            if (src == null || states[id] != STATE_PENDING) {
                pending.remove(id);
                continue;
            }
            if (src.isBound()) {
                pending.remove(id);
                pendingSources[id] = null;
                if (bindIntoMap(id, src)) {
                    if (onBound != null) {
                        onBound.accept(id);
                    }
                } else {
                    states[id] = STATE_ABSENT;
                    if (onFallback != null) {
                        onFallback.accept(id);
                    }
                }
            } else {
                i++;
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
        byte st = states[id];
        if (st == STATE_ABSENT) {
            return false;
        }
        states[id] = STATE_ABSENT;
        if (st == STATE_BOUND) {
            indexedCount--;
            List<K> keys = (List<K>) boundKeys[id];
            boundKeys[id] = null;
            if (keys != null) {
                for (int i = 0, n = keys.size(); i < n; i++) {
                    K key = keys.get(i);
                    DenseIdList list = byKey.get(key);
                    if (list != null) {
                        list.remove(id);
                        if (list.isEmpty()) {
                            byKey.remove(key);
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
        byte[] s = this.states;
        return id >= 0 && id < s.length && s[id] != STATE_ABSENT;
    }

    public boolean isBound(int id) {
        byte[] s = this.states;
        return id >= 0 && id < s.length && s[id] == STATE_BOUND;
    }

    public boolean isPending(int id) {
        byte[] s = this.states;
        return id >= 0 && id < s.length && s[id] == STATE_PENDING;
    }

    public boolean hasPending() {
        return pendingCount > 0;
    }

    public DenseIdList rawBucket(K key) {
        return key == null ? null : byKey.get(key);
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
        return !byKey.isEmpty();
    }

    public boolean isEmpty() {
        return indexedCount == 0 && pendingCount == 0;
    }

    public void clear() {
        byKey.clear();
        pending.clear();
        Arrays.fill(states, STATE_ABSENT);
        Arrays.fill(pendingSources, null);
        Arrays.fill(boundKeys, null);
        indexedCount = 0;
        pendingCount = 0;
    }
}
