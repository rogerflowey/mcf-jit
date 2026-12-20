package com.mcfjit.ir.model;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.UnaryOperator;

/**
 * Per-function immutable constant pool table.
 * <p>
 * All MC-independent descriptors (selectors, compiled NBT paths, opaque action records,
 * block matchers, predicates, strings, CallSites) are stored here and indexed by {@code int constId}.
 * At JIT load time, the backing array is passed as {@code classData} to
 * {@code MethodHandles.Lookup.defineHiddenClassWithClassData} and accessed via
 * {@code ConstantDynamic} ({@code MethodHandles.classDataAt}).
 */
public final class ConstPool {

    public static final ConstPool EMPTY = new ConstPool(new Object[0]);

    private final Object[] entries;

    private ConstPool(Object[] entries) {
        this.entries = entries;
    }

    public Object get(int constId) {
        return entries[constId];
    }

    @SuppressWarnings("unchecked")
    public <T> T get(int constId, Class<T> type) {
        return type.cast(entries[constId]);
    }

    public int size() {
        return entries.length;
    }

    public Object[] toArray() {
        return Arrays.copyOf(entries, entries.length);
    }

    public List<Object> asClassDataList() {
        return Collections.unmodifiableList(Arrays.asList(Arrays.copyOf(entries, entries.length)));
    }

    /**
     * Returns a new {@link ConstPool} produced by applying {@code mapper} to each non-null entry
     * (or {@code this} if no entry changed). Used at JIT link time to pre-bind generation-scoped
     * runtime objects (e.g. compiled selectors) directly into hidden-class {@code classData}.
     */
    public ConstPool map(UnaryOperator<Object> mapper) {
        Objects.requireNonNull(mapper, "mapper");
        if (entries.length == 0) return this;
        Object[] mapped = new Object[entries.length];
        boolean changed = false;
        for (int i = 0; i < entries.length; i++) {
            Object orig = entries[i];
            Object next = orig == null ? null : mapper.apply(orig);
            mapped[i] = next;
            if (next != orig) {
                changed = true;
            }
        }
        return changed ? new ConstPool(mapped) : this;
    }

    public Builder toBuilder() {
        Builder b = new Builder();
        for (Object e : entries) {
            b.addRaw(e);
        }
        return b;
    }

    public static Builder builder() {
        return new Builder();
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof ConstPool other)) return false;
        return Arrays.equals(this.entries, other.entries);
    }

    @Override
    public int hashCode() {
        return Arrays.hashCode(entries);
    }

    private record TypedKey(Class<?> type, Object value) {}

    public static final class Builder {
        private final List<Object> items = new ArrayList<>();
        private final Map<TypedKey, Integer> dedup = new HashMap<>();

        /**
         * Adds a constant, deduplicating equal values of the same exact runtime class.
         */
        public int add(Object value) {
            Objects.requireNonNull(value, "ConstPool value must not be null");
            TypedKey key = new TypedKey(value.getClass(), value);
            Integer existing = dedup.get(key);
            if (existing != null) {
                return existing;
            }
            int id = items.size();
            items.add(value);
            dedup.put(key, id);
            return id;
        }

        /**
         * Adds a unique entry without deduplicating (e.g. distinct MutableCallSite slots).
         */
        public int addUnique(Object value) {
            Objects.requireNonNull(value, "ConstPool value must not be null");
            int id = items.size();
            items.add(value);
            return id;
        }

        private void addRaw(Object value) {
            int id = items.size();
            items.add(value);
            if (value != null) {
                dedup.putIfAbsent(new TypedKey(value.getClass(), value), id);
            }
        }

        public int size() {
            return items.size();
        }

        public ConstPool build() {
            return new ConstPool(items.toArray(new Object[0]));
        }
    }
}
