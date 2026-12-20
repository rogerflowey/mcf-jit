package com.mcfjit.turbo.common;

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
     * {@code onNewCriterion}, and returns the new ID.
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
        listeners[id] = listener;
        metadata[id] = meta;
        // Re-publish volatile array references after populating slot so lock-free readers observe values
        this.listeners = this.listeners;
        this.metadata = this.metadata;
        refCounts[id] = 1;
        keyToId.put(key, id);
        activeEntryCount++;

        if (onNewCriterion != null) {
            onNewCriterion.accept(id);
        }
        return id;
    }

    /**
     * Releases one player reference to {@code id}. If {@code refCount} reaches {@code 0},
     * invokes {@code onEvicted} and frees the slot; if all entries are now gone, compacts
     * {@code nextId} back to {@code 0} and invokes {@code onAllEmpty}.
     */
    public void release(int id, IntConsumer onEvicted, Runnable onAllEmpty) {
        if (id < 0 || id >= refCounts.length || refCounts[id] <= 0) {
            return;
        }
        if (--refCounts[id] > 0) {
            return;
        }
        if (onEvicted != null) {
            onEvicted.accept(id);
        }
        Object key = keys[id];
        if (key != null) {
            keyToId.remove(key);
        }
        keys[id] = null;
        listeners[id] = null;
        metadata[id] = null;
        activeEntryCount--;

        if (activeEntryCount == 0) {
            nextId = 0;
            freeCount = 0;
            if (onAllEmpty != null) {
                onAllEmpty.run();
            }
        } else {
            if (freeCount == freeIds.length) {
                freeIds = Arrays.copyOf(freeIds, freeIds.length << 1);
            }
            freeIds[freeCount++] = id;
        }
    }

    @SuppressWarnings("unchecked")
    public L listener(int id) {
        Object[] arr = this.listeners;
        return (id >= 0 && id < arr.length) ? (L) arr[id] : null;
    }

    @SuppressWarnings("unchecked")
    public M metadata(int id) {
        Object[] arr = this.metadata;
        return (id >= 0 && id < arr.length) ? (M) arr[id] : null;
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
        keyToId.clear();
        Arrays.fill(keys, 0, Math.min(nextId, keys.length), null);
        Arrays.fill(listeners, 0, Math.min(nextId, listeners.length), null);
        Arrays.fill(metadata, 0, Math.min(nextId, metadata.length), null);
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
