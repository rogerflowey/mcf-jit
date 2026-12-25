package com.mcfjit.turbo.common;

import java.util.function.Consumer;

/**
 * Shared key-source SPI and add-outcome enum for lazy-binding inverted-index structures
 * ({@link SharedHolderSetIndex}).
 */
public final class HolderSetBucket {

    private HolderSetBucket() {
    }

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
     * Outcome of adding a criterion into an inverted index.
     */
    public enum AddResult {
        /** Entry was already present (no-op). */
        ALREADY_PRESENT,
        /** Entry was immediately bound and indexed into {@code byKey}. */
        BOUND,
        /** Entry's key source is not yet bound and was placed in the pending queue. */
        PENDING,
        /** Entry's key source rejected indexing; caller should place it in wildcard. */
        FALLBACK_WILDCARD
    }
}
