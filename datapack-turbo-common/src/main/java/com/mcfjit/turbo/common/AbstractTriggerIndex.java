package com.mcfjit.turbo.common;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.function.Consumer;
import java.util.function.Predicate;

/**
 * Reusable base skeleton for per-player inverted advancement trigger indices (ADR-6 &amp; ADR-7).
 * <p>
 * Decouples per-player bucket ownership from static trigger singletons: subclasses supply a
 * {@link PlayerBucketStore} (in Minecraft runtime, storing buckets directly on the player's
 * {@code PlayerAdvancements} instance so unloading a player or server releases all memory
 * automatically with zero static strong references).
 * <p>
 * Provides:
 * <ul>
 *     <li>Per-player bucket lifecycle ({@link #addListener}, {@link #removeListener},
 *         {@link #removeAllListeners}, {@link #clear}).</li>
 *     <li>Reusable {@link PlayerBucketBase} with wildcard set &amp; counters.</li>
 *     <li>Weak player tracking for {@link #coverageSnapshot()} without pinning unloaded players.</li>
 *     <li>Deterministic two-phase dispatch helpers ({@link #collectMatches} &amp; {@link #runMatches})
 *         matching Vanilla Phase-1 (predicate evaluation) / Phase-2 (award execution) semantics.</li>
 * </ul>
 *
 * @param <T> trigger instance type
 * @param <P> per-player owner type (e.g. {@code PlayerAdvancements})
 * @param <L> listener entry type (e.g. {@code TriggerEntry<T>})
 */
public abstract class AbstractTriggerIndex<T, P, L> {

    /**
     * Pluggable per-player bucket storage strategy.
     * Implementations should anchor bucket state directly onto {@code P} (e.g. via a duck
     * interface on {@code PlayerAdvancements}) rather than retaining strong static references to {@code P}.
     */
    public interface PlayerBucketStore<P> {
        Object get(P player, Object indexKey);
        void put(P player, Object indexKey, Object bucket);
        void remove(P player, Object indexKey);
    }

    /**
     * Weak-keyed fallback {@link PlayerBucketStore} suitable for standalone unit tests or environments
     * where {@code P} does not expose an intrinsic bucket field.
     */
    public static final class WeakPlayerBucketStore<P> implements PlayerBucketStore<P> {
        private final Map<P, Map<Object, Object>> map = new WeakHashMap<>();

        @Override
        public Object get(P player, Object indexKey) {
            synchronized (map) {
                Map<Object, Object> inner = map.get(player);
                return inner == null ? null : inner.get(indexKey);
            }
        }

        @Override
        public void put(P player, Object indexKey, Object bucket) {
            synchronized (map) {
                map.computeIfAbsent(player, k -> new java.util.IdentityHashMap<>(4)).put(indexKey, bucket);
            }
        }

        @Override
        public void remove(P player, Object indexKey) {
            synchronized (map) {
                Map<Object, Object> inner = map.get(player);
                if (inner != null) {
                    inner.remove(indexKey);
                    if (inner.isEmpty()) {
                        map.remove(player);
                    }
                }
            }
        }
    }

    /**
     * Base per-player bucket exposing common listener counts, lazy wildcard set, and {@link #clear()}.
     * <p>
     * {@link #wildcardListeners} is allocated lazily on first wildcard insertion so trigger indices
     * that maintain shared or specialized wildcard storage incur zero per-player set allocation.
     */
    public abstract static class PlayerBucketBase<L> {
        private LinkedHashSet<L> wildcardListeners;

        protected final LinkedHashSet<L> wildcardListeners() {
            LinkedHashSet<L> set = this.wildcardListeners;
            if (set == null) {
                set = new LinkedHashSet<>(4);
                this.wildcardListeners = set;
            }
            return set;
        }

        protected final Set<L> wildcardListenersOrNull() {
            return this.wildcardListeners;
        }

        protected final boolean addWildcardListener(L listener) {
            return wildcardListeners().add(listener);
        }

        protected final boolean removeWildcardListener(L listener) {
            return this.wildcardListeners != null && this.wildcardListeners.remove(listener);
        }

        public abstract boolean add(L listener);

        public abstract boolean remove(L listener);

        public abstract int totalCount();

        public abstract int indexedCount();

        public int parkedCount() {
            return 0;
        }

        public int gatedCount() {
            return 0;
        }

        public int wildcardCount() {
            return wildcardListeners == null ? 0 : wildcardListeners.size();
        }

        public int pendingTagCount() {
            return 0;
        }

        public boolean isEmpty() {
            return totalCount() == 0;
        }

        public void clear() {
            if (wildcardListeners != null) {
                wildcardListeners.clear();
            }
        }
    }

    private final String triggerName;
    private final int statsSlot;
    private final PlayerBucketStore<P> store;
    /**
     * Strictly weak player set used solely for {@link #coverageSnapshot()} and {@link #clear()}.
     * Never pins an unloaded player or its bucket in memory.
     */
    private final Set<P> trackedPlayers = Collections.newSetFromMap(new WeakHashMap<>());

    protected AbstractTriggerIndex(String triggerName, PlayerBucketStore<P> store) {
        this.triggerName = Objects.requireNonNull(triggerName, "triggerName");
        this.statsSlot = TurboStatsCollector.registerTriggerSlot(this.triggerName);
        this.store = Objects.requireNonNull(store, "store");
    }

    protected AbstractTriggerIndex(String triggerName) {
        this(triggerName, new WeakPlayerBucketStore<>());
    }

    public final String triggerName() {
        return triggerName;
    }

    /**
     * Pre-registered dense ordinal slot in {@link TurboStatsCollector} for zero-map dispatch stats.
     */
    public final int statsSlot() {
        return statsSlot;
    }

    /**
     * Iterates all currently tracked non-empty player buckets (rare slow-path helper for
     * shared pending-tag binding notifications).
     */
    @SuppressWarnings("unchecked")
    protected final <B extends PlayerBucketBase<L>> void forEachTrackedBucket(Consumer<B> action) {
        List<P> snapshot;
        synchronized (trackedPlayers) {
            if (trackedPlayers.isEmpty()) return;
            snapshot = new ArrayList<>(trackedPlayers);
        }
        for (int i = 0, n = snapshot.size(); i < n; i++) {
            P player = snapshot.get(i);
            if (player == null) continue;
            B bucket = (B) getBucket(player);
            if (bucket != null && !bucket.isEmpty()) {
                action.accept(bucket);
            }
        }
    }

    /**
     * Factory creating a fresh per-player bucket for {@code player}.
     */
    protected abstract PlayerBucketBase<L> createBucket(P player);

    @SuppressWarnings("unchecked")
    protected final <B extends PlayerBucketBase<L>> B getBucket(P player) {
        if (player == null) return null;
        return (B) store.get(player, this);
    }

    @SuppressWarnings("unchecked")
    protected final <B extends PlayerBucketBase<L>> B getOrCreateBucket(P player) {
        B existing = (B) store.get(player, this);
        if (existing != null) {
            return existing;
        }
        B created = (B) createBucket(player);
        synchronized (trackedPlayers) {
            B raced = (B) store.get(player, this);
            if (raced != null) {
                return raced;
            }
            store.put(player, this, created);
            trackedPlayers.add(player);
            return created;
        }
    }

    public void addListener(P player, L listener) {
        if (player == null || listener == null) return;
        PlayerBucketBase<L> bucket = getOrCreateBucket(player);
        bucket.add(listener);
    }

    public void removeListener(P player, L listener) {
        if (player == null || listener == null) return;
        PlayerBucketBase<L> bucket = getBucket(player);
        if (bucket != null) {
            bucket.remove(listener);
            if (bucket.isEmpty()) {
                synchronized (trackedPlayers) {
                    if (store.get(player, this) == bucket && bucket.isEmpty()) {
                        store.remove(player, this);
                        trackedPlayers.remove(player);
                    }
                }
            }
        }
    }

    public void removeAllListeners(P player) {
        if (player == null) return;
        clearOwnerBucket(player);
    }

    /**
     * Clears and detaches per-player buckets ONLY for tracked owners matching {@code ownerPredicate},
     * leaving all non-matching owners (e.g. players belonging to other servers running in the same JVM)
     * completely intact.
     *
     * @param ownerPredicate predicate identifying owners to clear; must not be {@code null}
     */
    public final void clearMatching(Predicate<? super P> ownerPredicate) {
        Objects.requireNonNull(ownerPredicate, "ownerPredicate");
        List<P> snapshot;
        synchronized (trackedPlayers) {
            snapshot = new ArrayList<>(trackedPlayers);
        }
        List<P> matched = null;
        for (int i = 0, n = snapshot.size(); i < n; i++) {
            P player = snapshot.get(i);
            if (player != null && ownerPredicate.test(player)) {
                if (matched == null) {
                    matched = new ArrayList<>();
                }
                matched.add(player);
            }
        }
        if (matched == null) {
            return;
        }
        for (int i = 0, n = matched.size(); i < n; i++) {
            clearOwnerBucket(matched.get(i));
        }
    }

    /**
     * Clears all per-player buckets currently associated with this trigger index (full global reset).
     */
    public void clear() {
        List<P> snapshot;
        synchronized (trackedPlayers) {
            snapshot = new ArrayList<>(trackedPlayers);
            trackedPlayers.clear();
        }
        for (int i = 0, n = snapshot.size(); i < n; i++) {
            P player = snapshot.get(i);
            if (player != null) {
                PlayerBucketBase<L> bucket = getBucket(player);
                try {
                    if (bucket != null) {
                        bucket.clear();
                    }
                } finally {
                    store.remove(player, this);
                }
                onOwnerCleared(player);
            }
        }
    }

    private void clearOwnerBucket(P player) {
        PlayerBucketBase<L> bucket = getBucket(player);
        try {
            if (bucket != null) {
                bucket.clear();
            }
        } finally {
            synchronized (trackedPlayers) {
                store.remove(player, this);
                trackedPlayers.remove(player);
            }
        }
        onOwnerCleared(player);
    }

    /**
     * Optional subclass hook invoked after an owner's bucket has been cleared and detached via
     * {@link #removeAllListeners(Object)}, {@link #clearMatching(Predicate)}, or {@link #clear()}.
     */
    protected void onOwnerCleared(P player) {
    }

    public IndexCoverageSnapshot coverageSnapshot() {
        List<P> snapshot;
        synchronized (trackedPlayers) {
            snapshot = new ArrayList<>(trackedPlayers);
        }
        int players = 0;
        int total = 0;
        int indexed = 0;
        int parked = 0;
        int gated = 0;
        int wildcard = 0;
        int pending = 0;
        for (int i = 0, n = snapshot.size(); i < n; i++) {
            P player = snapshot.get(i);
            if (player == null) continue;
            PlayerBucketBase<L> b = getBucket(player);
            if (b == null || b.isEmpty()) continue;
            players++;
            total += b.totalCount();
            indexed += b.indexedCount();
            parked += b.parkedCount();
            gated += b.gatedCount();
            wildcard += b.wildcardCount();
            pending += b.pendingTagCount();
        }
        return new IndexCoverageSnapshot(triggerName, players, total, indexed, parked, gated, wildcard, pending);
    }

    /**
     * Deterministic Phase-1 match collector. Allocates zero objects when no candidate matches.
     */
    public static <L> List<L> collectMatches(List<L> candidates, Predicate<L> matcher) {
        if (candidates == null || candidates.isEmpty()) {
            return null;
        }
        List<L> matched = null;
        for (int i = 0, n = candidates.size(); i < n; i++) {
            L candidate = candidates.get(i);
            if (matcher.test(candidate)) {
                if (matched == null) {
                    matched = new ArrayList<>(2);
                }
                matched.add(candidate);
            }
        }
        return matched;
    }

    /**
     * Deterministic Phase-2 match runner. Executes matched listeners in exact Phase-1 order.
     */
    public static <L> int runMatches(List<L> matched, Consumer<L> runner) {
        if (matched == null || matched.isEmpty()) {
            return 0;
        }
        int n = matched.size();
        for (int i = 0; i < n; i++) {
            runner.accept(matched.get(i));
        }
        return n;
    }
}
