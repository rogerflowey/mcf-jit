package com.mcfjit.ir.model;

import java.util.Objects;

/**
 * Canonical Minecraft-style namespaced identifier (e.g. {@code demo:raycast}),
 * completely decoupled from {@code net.minecraft.*}.
 */
public record ResourceId(String namespace, String path) implements Comparable<ResourceId> {

    public ResourceId {
        Objects.requireNonNull(namespace, "namespace");
        Objects.requireNonNull(path, "path");
        if (namespace.isEmpty()) {
            throw new IllegalArgumentException("namespace must not be empty");
        }
        if (path.isEmpty()) {
            throw new IllegalArgumentException("path must not be empty");
        }
    }

    public static ResourceId parse(String raw) {
        Objects.requireNonNull(raw, "raw");
        String trimmed = raw.trim();
        if (trimmed.startsWith("#")) {
            trimmed = trimmed.substring(1);
        }
        int colon = trimmed.indexOf(':');
        if (colon < 0) {
            return new ResourceId("minecraft", trimmed);
        }
        return new ResourceId(trimmed.substring(0, colon), trimmed.substring(colon + 1));
    }

    public static ResourceId of(String namespace, String path) {
        return new ResourceId(namespace, path);
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof ResourceId other)) return false;
        return this.path.equals(other.path) && this.namespace.equals(other.namespace);
    }

    @Override
    public int hashCode() {
        return 31 * this.namespace.hashCode() + this.path.hashCode();
    }

    @Override
    public String toString() {
        return namespace + ":" + path;
    }

    @Override
    public int compareTo(ResourceId o) {
        int c = this.namespace.compareTo(o.namespace);
        return c != 0 ? c : this.path.compareTo(o.path);
    }
}
