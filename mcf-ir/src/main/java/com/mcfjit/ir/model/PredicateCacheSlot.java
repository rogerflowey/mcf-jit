package com.mcfjit.ir.model;

import java.util.Objects;

/**
 * Immutable callsite predicate carrier (inline JSON/SNBT leaf or named predicate {@link ResourceId})
 * with an inline epoch-validated runtime cache slot for zero-map-lookup, lock-free predicate dispatch.
 */
public final class PredicateCacheSlot {
    private final String predicateKey;
    private final ResourceId resourceId;

    /** Epoch-validated runtime cached condition or NOT_FOUND sentinel (excluded from equals/hashCode). */
    public transient volatile Object runtimeCache;
    public transient volatile long runtimeCacheEpoch;

    public PredicateCacheSlot(String predicateKey) {
        this.predicateKey = Objects.requireNonNull(predicateKey, "predicateKey");
        this.resourceId = null;
    }

    public PredicateCacheSlot(ResourceId resourceId) {
        this.resourceId = Objects.requireNonNull(resourceId, "resourceId");
        this.predicateKey = resourceId.toString();
    }

    public String predicateKey() {
        return predicateKey;
    }

    public ResourceId resourceId() {
        return resourceId;
    }

    @Override
    public boolean equals(Object o) {
        return this == o || (o instanceof PredicateCacheSlot that
                && predicateKey.equals(that.predicateKey)
                && Objects.equals(resourceId, that.resourceId));
    }

    @Override
    public int hashCode() {
        return 31 * predicateKey.hashCode() + Objects.hashCode(resourceId);
    }

    @Override
    public String toString() {
        return predicateKey;
    }
}
