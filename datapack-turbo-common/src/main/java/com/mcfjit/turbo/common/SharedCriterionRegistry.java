package com.mcfjit.turbo.common;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Objects;
import java.util.function.Function;
import java.util.function.IntConsumer;

/**
 * Server-shared static criterion deduplication and dense-ID registry (Battle D3).
 * <p>
 * Deduplicates static advancement criterion analysis across ALL online players:
 * the first player to register a canonical key {@code K} compiles its immutable static metadata
 * {@code M} and assigns a compact dense integer {@code criterionId} ({@code 0, 1, 2, ...}).
 * Subsequent players joining with the same criterion increment {@code refCount} in {@code O(1)}
 * without re-running predicate AST analysis or rebuilding inverted buckets.
 * <p>
 * When the last player referencing a {@code criterionId} unsubscribes (e.g., criterion completed
 * by all players, {@code /reload}, or server shutdown), {@code refCount} drops to {@code 0}, the
 * static entry is evicted and its ID recycled; when {@code activeEntryCount} drops to {@code 0},
 * dense IDs compact back to {@code 0}.
 *
 * @param <K> canonical criterion key type
 * @param <L> immutable shareable listener type
 * @param <M> compiled static metadata type
 */
public final class SharedCriterionRegistry<K, L, M> {

    private static final VarHandle OBJ_ARRAY_VH = MethodHandles.arrayElementVarHandle(Object[].class);

    private final HashMap<K, Integer> keyToId = new HashMap<>();

    private Object[] keys = new Object[16];
    private volatile Object[] listeners = new Object[16];
    private volatile Object[] metadata = new Object[16];
    private int[] refCounts = new int[16];

    private int[] freeIds = new int[16];
    private int freeCount;
    private int nextId;
    private int activeEntryCount;
    private int staticAnalysisCount;
    private int clearEpoch;

    public int lookupId(K key) {
        if (key == null) return -1;
        Integer id = keyToId.get(key);
        return id == null ? -1 : id;
    }

    /**
     * Acquires a reference to the shared static criterion identified by {@code key}.
     * <p>
     * If {@code key} is already registered, increments its reference count and returns its dense ID
     * WITHOUT invoking {@code analyzer} or {@code onNewCriterion}. Otherwise allocates a dense ID,
     * runs {@code analyzer} exactly once, registers {@code listener} + metadata, invokes
     * {@code onNewCriterion}, and returns the new ID. If {@code onNewCriterion} throws, rolls back
     * the newly allocated slot cleanly before rethrowing.
     */
    public int acquire(K key, L listener, Function<L, M> analyzer, IntConsumer onNewCriterion) {
        Objects.requireNonNull(key, "key");
        Objects.requireNonNull(listener, "listener");
        Objects.requireNonNull(analyzer, "analyzer");

        Integer existing = keyToId.get(key);
        if (existing != null) {
            int id = existing;
            refCounts[id]++;
            return id;
        }

        M meta = analyzer.apply(listener);
        staticAnalysisCount++;

        int id = (freeCount > 0) ? freeIds[--freeCount] : nextId++;
        ensureCapacity(id);

        keys[id] = key;
        OBJ_ARRAY_VH.setRelease(this.listeners, id, listener);
        OBJ_ARRAY_VH.setRelease(this.metadata, id, meta);
        refCounts[id] = 1;
        keyToId.put(key, id);
        activeEntryCount++;

        if (onNewCriterion != null) {
            int epoch = this.clearEpoch;
            try {
                onNewCriterion.accept(id);
            } catch (Throwable t) {
                if (this.clearEpoch == epoch && id < refCounts.length && keys[id] == key) {
                    keyToId.remove(key, id);
                    keys[id] = null;
                    refCounts[id] = 0;
                    OBJ_ARRAY_VH.setRelease(this.listeners, id, null);
                    OBJ_ARRAY_VH.setRelease(this.metadata, id, null);
                    activeEntryCount--;
                    if (activeEntryCount == 0) {
                        nextId = 0;
                        freeCount = 0;
                    } else {
                        pushFreeId(id);
                    }
                }
                throw t;
            }
        }
        return id;
    }

    /**
     * Releases one player reference to {@code id}. If {@code refCount} reaches {@code 0},
     * invokes {@code onEvicted} and frees the slot; if all entries are now gone, compacts
     * {@code nextId} back to {@code 0} and invokes {@code onAllEmpty}.
     * <p>
     * Exception- and re-entrancy-safe: unlinks {@code key} before {@code onEvicted} so re-entrant
     * {@link #acquire} cannot revive a dying slot, always clears and recycles the slot in
     * {@code finally} even if {@code onEvicted} throws, and guards against re-entrant {@link #clear()}.
     */
    public void release(int id, IntConsumer onEvicted, Runnable onAllEmpty) {
        if (id < 0 || id >= refCounts.length || refCounts[id] <= 0) {
            return;
        }
        if (--refCounts[id] > 0) {
            return;
        }
        Object key = keys[id];
        keys[id] = null;
        if (key != null) {
            keyToId.remove(key, id);
        }

        int epoch = this.clearEpoch;
        Throwable evictFailure = null;
        boolean runAllEmpty = false;
        try {
            if (onEvicted != null) {
                onEvicted.accept(id);
            }
        } catch (Throwable t) {
            evictFailure = t;
        } finally {
            if (this.clearEpoch == epoch) {
                if (id < this.listeners.length) {
                    OBJ_ARRAY_VH.setRelease(this.listeners, id, null);
                }
                if (id < this.metadata.length) {
                    OBJ_ARRAY_VH.setRelease(this.metadata, id, null);
                }
                activeEntryCount--;
                if (activeEntryCount == 0) {
                    nextId = 0;
                    freeCount = 0;
                    runAllEmpty = true;
                } else {
                    pushFreeId(id);
                }
            }
        }

        if (runAllEmpty && onAllEmpty != null) {
            if (evictFailure != null) {
                try {
                    onAllEmpty.run();
                } catch (Throwable sup) {
                    evictFailure.addSuppressed(sup);
                }
            } else {
                onAllEmpty.run();
            }
        }

        if (evictFailure != null) {
            if (evictFailure instanceof RuntimeException re) {
                throw re;
            }
            if (evictFailure instanceof Error err) {
                throw err;
            }
            throw new RuntimeException(evictFailure);
        }
    }

    private void pushFreeId(int id) {
        if (freeCount == freeIds.length) {
            freeIds = Arrays.copyOf(freeIds, freeIds.length << 1);
        }
        freeIds[freeCount++] = id;
    }

    @SuppressWarnings("unchecked")
    public L listener(int id) {
        Object[] arr = this.listeners;
        return (id >= 0 && id < arr.length) ? (L) OBJ_ARRAY_VH.getAcquire(arr, id) : null;
    }

    @SuppressWarnings("unchecked")
    public M metadata(int id) {
        Object[] arr = this.metadata;
        return (id >= 0 && id < arr.length) ? (M) OBJ_ARRAY_VH.getAcquire(arr, id) : null;
    }

    public Object[] rawListeners() {
        return this.listeners;
    }

    public Object[] rawMetadata() {
        return this.metadata;
    }

    public int refCount(int id) {
        return (id >= 0 && id < refCounts.length) ? refCounts[id] : 0;
    }

    public int activeEntryCount() {
        return activeEntryCount;
    }

    public int highWaterMark() {
        return nextId;
    }

    public int staticAnalysisCount() {
        return staticAnalysisCount;
    }

    public void resetAnalysisCountForTest() {
        staticAnalysisCount = 0;
    }

    public void clear() {
        clearEpoch++;
        keyToId.clear();
        int lim = Math.min(nextId, keys.length);
        Arrays.fill(keys, 0, lim, null);
        Object[] lArr = this.listeners;
        Object[] mArr = this.metadata;
        for (int i = 0; i < Math.min(nextId, lArr.length); i++) {
            OBJ_ARRAY_VH.setRelease(lArr, i, null);
        }
        for (int i = 0; i < Math.min(nextId, mArr.length); i++) {
            OBJ_ARRAY_VH.setRelease(mArr, i, null);
        }
        Arrays.fill(refCounts, 0, Math.min(nextId, refCounts.length), 0);
        nextId = 0;
        freeCount = 0;
        activeEntryCount = 0;
    }

    private void ensureCapacity(int id) {
        if (id < keys.length) {
            return;
        }
        int newCap = keys.length;
        while (newCap <= id) {
            newCap <<= 1;
        }
        keys = Arrays.copyOf(keys, newCap);
        listeners = Arrays.copyOf(listeners, newCap);
        metadata = Arrays.copyOf(metadata, newCap);
        refCounts = Arrays.copyOf(refCounts, newCap);
    }
}
