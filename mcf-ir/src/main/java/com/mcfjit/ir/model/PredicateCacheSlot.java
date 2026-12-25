package com.mcfjit.ir.model;

import java.util.Objects;

/**
 * Immutable callsite predicate carrier (inline JSON/SNBT leaf or named predicate {@link ResourceId}).
 */
public final class PredicateCacheSlot {
    private final String predicateKey;
    private final ResourceId resourceId;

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
