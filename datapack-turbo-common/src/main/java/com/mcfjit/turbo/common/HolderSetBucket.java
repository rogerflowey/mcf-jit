package com.mcfjit.turbo.common;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Consumer;

/**
 * Reusable lazy-binding inverted-index bucket mapping discrete keys {@code K} (such as Items,
 * Blocks, EntityTypes, Biomes, or Recipe keys) to ordered listener sets {@code L} (ADR-6).
 * <p>
 * Eliminates duplicated tag-resolution, deduplication, empty-bucket pruning, and pending-tag
 * queue boilerplate across all indexed advancement triggers.
 *
 * @param <K> discrete key type
 * @param <L> listener entry type
 */
public final class HolderSetBucket<K, L> {

    /**
     * Lazy source of keys for a listener (e.g., wrapping one or more MC {@code HolderSet}s).
     */
    public interface KeySource<K> {
        /**
         * Returns {@code true} when all underlying tag/holder references are bound and safe to inspect.
         */
        boolean isBound();

        /**
         * Extracts the concrete keys into {@code sink} once {@link #isBound()} is {@code true}.
         *
         * @return {@code true} if extraction succeeded and the listener should be indexed under
         *         the keys added to {@code sink}; {@code false} if the listener cannot be safely
         *         indexed and must fall back to the wildcard list.
         */
        boolean extractKeys(Consumer<K> sink);
    }

    /**
     * Outcome of adding a listener into this bucket.
     */
    public enum AddResult {
        /** Listener was already present in this bucket (no-op). */
        ALREADY_PRESENT,
        /** Listener was immediately bound and indexed into {@code byKey}. */
        BOUND,
        /** Listener's key source is not yet bound and was placed in the pending queue. */
        PENDING,
        /** Listener's key source rejected indexing; caller should place it in wildcard. */
        FALLBACK_WILDCARD
    }

    private static final class Entry<K> {
        boolean bound;
        KeySource<K> pendingSource;
        List<K> boundKeys;
    }

    private final boolean identityKeys;
    private final Map<K, LinkedHashSet<L>> byKey;
    private final LinkedHashSet<L> pending = new LinkedHashSet<>();
    private final Map<L, Entry<K>> entries = new HashMap<>();
    private int indexedCount;

    private HolderSetBucket(boolean identityKeys) {
        this.identityKeys = identityKeys;
        this.byKey = identityKeys ? new IdentityHashMap<>() : new HashMap<>();
    }

    /**
     * Creates a bucket keyed by object identity ({@link IdentityHashMap}) — ideal for
     * registry singletons like {@code Item}, {@code Block}, {@code EntityType}, {@code Biome}.
     */
    public static <K, L> HolderSetBucket<K, L> identityKeyed() {
        return new HolderSetBucket<>(true);
    }

    /**
     * Creates a bucket keyed by value equality ({@link HashMap}) — ideal for value keys
     * like {@code ResourceKey}.
     */
    public static <K, L> HolderSetBucket<K, L> equalityKeyed() {
        return new HolderSetBucket<>(false);
    }

    /**
     * Registers {@code listener} using lazy {@code source}.
     */
    public AddResult add(L listener, KeySource<K> source) {
        Objects.requireNonNull(listener, "listener");
        Objects.requireNonNull(source, "source");
        if (entries.containsKey(listener)) {
            return AddResult.ALREADY_PRESENT;
        }
        Entry<K> entry = new Entry<>();
        if (source.isBound()) {
            if (!bindIntoMap(listener, entry, source)) {
                return AddResult.FALLBACK_WILDCARD;
            }
            entries.put(listener, entry);
            return AddResult.BOUND;
        }
        entry.bound = false;
        entry.pendingSource = source;
        pending.add(listener);
        entries.put(listener, entry);
        return AddResult.PENDING;
    }

    /**
     * Directly indexes {@code listener} under a single already-known non-null key {@code key}.
     */
    public AddResult addDirectKey(L listener, K key) {
        Objects.requireNonNull(listener, "listener");
        Objects.requireNonNull(key, "key");
        if (entries.containsKey(listener)) {
            return AddResult.ALREADY_PRESENT;
        }
        Entry<K> entry = new Entry<>();
        entry.bound = true;
        entry.boundKeys = List.of(key);
        byKey.computeIfAbsent(key, k -> new LinkedHashSet<>()).add(listener);
        entries.put(listener, entry);
        indexedCount++;
        return AddResult.BOUND;
    }

    private List<K> extractResolvedKeys(KeySource<K> source) {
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

    private boolean bindIntoMap(L listener, Entry<K> entry, KeySource<K> source) {
        List<K> resolved = extractResolvedKeys(source);
        if (resolved == null) {
            return false;
        }
        commitBoundKeys(listener, entry, resolved);
        return true;
    }

    private void commitBoundKeys(L listener, Entry<K> entry, List<K> resolved) {
        entry.bound = true;
        entry.pendingSource = null;
        entry.boundKeys = resolved;
        for (int i = 0, n = resolved.size(); i < n; i++) {
            byKey.computeIfAbsent(resolved.get(i), k -> new LinkedHashSet<>()).add(listener);
        }
        indexedCount++;
    }

    /**
     * Attempts to resolve any pending unbound entries whose {@link KeySource#isBound()} is now {@code true}.
     * <p>
     * Exception- and re-entrancy-safe: iterates a snapshot of pending listeners, resolves keys before
     * mutating internal state, and invokes callbacks only after internal invariants are updated.
     *
     * @param onBound    optional callback invoked for each listener newly bound into {@code byKey}
     * @param onFallback optional callback invoked for each listener whose source resolved to unindexable
     *                   (already removed from this bucket; caller should add it to wildcard)
     */
    public void tryResolvePending(Consumer<L> onBound, Consumer<L> onFallback) {
        if (pending.isEmpty()) {
            return;
        }
        List<L> snapshot = new ArrayList<>(pending);
        for (int i = 0, n = snapshot.size(); i < n; i++) {
            L listener = snapshot.get(i);
            Entry<K> entry = entries.get(listener);
            if (entry == null || entry.bound) {
                pending.remove(listener);
                continue;
            }
            KeySource<K> src = entry.pendingSource;
            if (src == null) {
                pending.remove(listener);
                entries.remove(listener);
                continue;
            }
            if (!src.isBound()) {
                continue;
            }
            // Extract keys BEFORE mutating pending/entries so exceptions leave state intact
            List<K> resolved = extractResolvedKeys(src);
            // Re-check in case extractKeys re-entrantly mutated this bucket
            Entry<K> currentEntry = entries.get(listener);
            if (currentEntry != entry || currentEntry.bound) {
                continue;
            }
            pending.remove(listener);
            if (resolved != null) {
                commitBoundKeys(listener, currentEntry, resolved);
                if (onBound != null) {
                    onBound.accept(listener);
                }
            } else {
                entries.remove(listener);
                if (onFallback != null) {
                    onFallback.accept(listener);
                }
            }
        }
    }

    /**
     * Convenience overload when only wildcard fallback needs notification.
     */
    public void tryResolvePending(Consumer<L> onFallback) {
        tryResolvePending(null, onFallback);
    }

    /**
     * Removes {@code listener} from this bucket (whether bound or pending), pruning any empty key sets.
     *
     * @return {@code true} if {@code listener} was present and removed
     */
    public boolean remove(L listener) {
        Entry<K> entry = entries.remove(listener);
        if (entry == null) {
            return false;
        }
        if (entry.bound) {
            indexedCount--;
            List<K> keys = entry.boundKeys;
            if (keys != null) {
                for (int i = 0, n = keys.size(); i < n; i++) {
                    K key = keys.get(i);
                    LinkedHashSet<L> set = byKey.get(key);
                    if (set != null) {
                        set.remove(listener);
                        if (set.isEmpty()) {
                            byKey.remove(key);
                        }
                    }
                }
            }
        } else {
            pending.remove(listener);
        }
        return true;
    }

    public boolean contains(L listener) {
        return entries.containsKey(listener);
    }

    public boolean isPending(L listener) {
        return pending.contains(listener);
    }

    /**
     * Returns the raw live set of bound listeners for {@code key}, or {@code null} if none.
     * Caller must NOT mutate the returned set.
     */
    public LinkedHashSet<L> rawBucket(K key) {
        return key == null ? null : byKey.get(key);
    }

    /**
     * Returns the live pending unbound set. Caller must NOT mutate the returned set.
     */
    public LinkedHashSet<L> rawPending() {
        return pending;
    }

    /**
     * Returns the total number of candidates matching {@code key} (bound bucket + pending).
     */
    public int candidateCount(K key) {
        LinkedHashSet<L> set = (key != null) ? byKey.get(key) : null;
        return (set != null ? set.size() : 0) + pending.size();
    }

    /**
     * Appends all bound listeners matching {@code key} plus all pending listeners into {@code out}.
     */
    public void collectInto(K key, List<L> out) {
        LinkedHashSet<L> set = (key != null) ? byKey.get(key) : null;
        if (set != null && !set.isEmpty()) {
            out.addAll(set);
        }
        if (!pending.isEmpty()) {
            out.addAll(pending);
        }
    }

    public int indexedCount() {
        return indexedCount;
    }

    public int pendingCount() {
        return pending.size();
    }

    public int totalCount() {
        return entries.size();
    }

    public boolean isEmpty() {
        return entries.isEmpty();
    }

    public boolean hasIndexedKeys() {
        return !byKey.isEmpty();
    }

    public void clear() {
        byKey.clear();
        pending.clear();
        entries.clear();
        indexedCount = 0;
    }
}
