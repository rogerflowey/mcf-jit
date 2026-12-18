package com.mcfjit.ir.analysis;

import com.mcfjit.ir.model.CompiledPath;
import com.mcfjit.ir.model.ResourceId;

import java.util.LinkedHashSet;
import java.util.Objects;
import java.util.Set;

/**
 * Command-storage effect domain keyed by {@code (namespace, topKey)}.
 */
public final class StorageEffect {

    public record StorageKey(ResourceId namespace, String topKey) {
        public StorageKey {
            Objects.requireNonNull(namespace, "namespace");
            Objects.requireNonNull(topKey, "topKey");
        }

        public boolean aliases(StorageKey other) {
            if (!this.namespace.equals(other.namespace)) return false;
            return this.topKey.equals("*") || other.topKey.equals("*") || this.topKey.equals(other.topKey);
        }
    }

    public static final StorageEffect NONE = new StorageEffect(Set.of(), Set.of(), false, false);
    public static final StorageEffect READ_ALL = new StorageEffect(Set.of(), Set.of(), true, false);
    public static final StorageEffect ALL = new StorageEffect(Set.of(), Set.of(), true, true);

    private final Set<StorageKey> reads;
    private final Set<StorageKey> writes;
    private final boolean readAll;
    private final boolean writeAll;

    public StorageEffect(Set<StorageKey> reads, Set<StorageKey> writes, boolean readAll, boolean writeAll) {
        this.reads = Set.copyOf(reads);
        this.writes = Set.copyOf(writes);
        this.readAll = readAll;
        this.writeAll = writeAll;
    }

    public Set<StorageKey> reads() { return reads; }
    public Set<StorageKey> writes() { return writes; }
    public boolean readAll() { return readAll; }
    public boolean writeAll() { return writeAll; }

    public static StorageEffect read(ResourceId ns, CompiledPath path) {
        return new StorageEffect(Set.of(new StorageKey(ns, path.topKey())), Set.of(), false, false);
    }

    public static StorageEffect write(ResourceId ns, CompiledPath path) {
        return new StorageEffect(Set.of(), Set.of(new StorageKey(ns, path.topKey())), false, false);
    }

    public StorageEffect merge(StorageEffect other) {
        if (this == NONE) return other;
        if (other == NONE) return this;
        if (this == ALL || other == ALL) return ALL;
        Set<StorageKey> r = new LinkedHashSet<>(this.reads);
        r.addAll(other.reads);
        Set<StorageKey> w = new LinkedHashSet<>(this.writes);
        w.addAll(other.writes);
        return new StorageEffect(r, w, this.readAll || other.readAll, this.writeAll || other.writeAll);
    }

    public boolean conflictsWith(StorageEffect other) {
        if (this == NONE || other == NONE) return false;
        if ((this.writeAll && (other.readAll || other.writeAll || !other.reads.isEmpty() || !other.writes.isEmpty()))
                || (other.writeAll && (this.readAll || this.writeAll || !this.reads.isEmpty() || !this.writes.isEmpty()))) {
            return true;
        }
        return anyAlias(this.writes, other.reads)
                || anyAlias(this.writes, other.writes)
                || anyAlias(other.writes, this.reads);
    }

    private static boolean anyAlias(Set<StorageKey> a, Set<StorageKey> b) {
        for (StorageKey ka : a) {
            for (StorageKey kb : b) {
                if (ka.aliases(kb)) return true;
            }
        }
        return false;
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof StorageEffect that)) return false;
        return readAll == that.readAll && writeAll == that.writeAll
                && Objects.equals(reads, that.reads) && Objects.equals(writes, that.writes);
    }

    @Override
    public int hashCode() {
        return Objects.hash(reads, writes, readAll, writeAll);
    }
}
