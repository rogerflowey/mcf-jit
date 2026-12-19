package com.mcfjit.turbo.entity;

import net.minecraft.world.entity.Entity;
import org.jetbrains.annotations.Nullable;

import java.util.AbstractSet;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.Spliterator;
import java.util.function.Predicate;

/**
 * Intrinsic notifying {@link Set} implementation replacing {@link Entity#tags} at construction
 * time (ADR-6).
 * <p>
 * Guarantees that EVERY mutation — whether via {@link Entity#addTag}, {@link Entity#removeTag},
 * {@link Entity#load}, or a third-party mod mutating {@code entity.entityTags()} directly
 * ({@code add}, {@code remove}, {@code clear}, {@code removeAll}, {@code retainAll},
 * {@code removeIf}, or {@code iterator().remove()}) — stays 100% synchronized with the owning
 * {@link ServerLevelEntityIndex}.
 * <p>
 * Supports reentrant {@link #beginBulkLoad()} / {@link #endBulkLoad()} batching for
 * {@link Entity#load} so unchanged {@code Tags} incur zero index churn.
 */
public final class ObservingTagSet extends AbstractSet<String> {

    private static final List<String> EMPTY_SNAPSHOT = Collections.emptyList();

    private final Entity owner;
    private final Set<String> delegate;
    @Nullable
    private ServerLevelEntityIndex trackedIndex;

    private int bulkDepth;
    @Nullable
    private List<String> bulkSnapshot;

    public ObservingTagSet(Entity owner, @Nullable Set<String> initialTags) {
        this.owner = Objects.requireNonNull(owner, "owner");
        if (initialTags instanceof HashSet<String> && !(initialTags instanceof ObservingTagSet)) {
            this.delegate = initialTags;
        } else {
            this.delegate = (initialTags == null || initialTags.isEmpty())
                    ? new HashSet<>()
                    : new HashSet<>(initialTags);
        }
    }

    /**
     * Attaches this tag set to the {@link ServerLevelEntityIndex} that currently tracks {@link #owner}.
     */
    void attachIndex(ServerLevelEntityIndex index) {
        this.trackedIndex = index;
    }

    /**
     * Detaches this tag set from {@code index} if it is still the attached owner.
     */
    void detachIndex(ServerLevelEntityIndex index) {
        if (this.trackedIndex == index) {
            this.trackedIndex = null;
        }
    }

    @Nullable
    ServerLevelEntityIndex attachedIndex() {
        return this.trackedIndex;
    }

    /**
     * Begins bulk-load mode (reentrant). While active, individual mutations update the backing set
     * without per-element index notifications; {@link #endBulkLoad()} reconciles the exact diff once
     * the outermost bulk load exits.
     */
    public void beginBulkLoad() {
        if (bulkDepth == 0) {
            if (trackedIndex != null) {
                bulkSnapshot = delegate.isEmpty() ? EMPTY_SNAPSHOT : new ArrayList<>(delegate);
            } else {
                bulkSnapshot = null;
            }
        }
        bulkDepth++;
    }

    /**
     * Ends bulk-load mode and reconciles any net tag changes with the owning
     * {@link ServerLevelEntityIndex}. Must be called in a {@code finally} block paired with
     * {@link #beginBulkLoad()}.
     */
    public void endBulkLoad() {
        if (bulkDepth <= 0) {
            return;
        }
        bulkDepth--;
        if (bulkDepth > 0) {
            return;
        }
        List<String> prev = this.bulkSnapshot;
        this.bulkSnapshot = null;
        ServerLevelEntityIndex idx = this.trackedIndex;
        if (prev == null || idx == null) {
            return;
        }
        if (tagsUnchanged(prev, delegate)) {
            return;
        }
        idx.onEntityTagsReloaded(owner, prev);
    }

    private static boolean tagsUnchanged(List<String> prev, Set<String> curr) {
        int prevSize = prev.size();
        if (prevSize != curr.size()) {
            return false;
        }
        for (int i = 0; i < prevSize; i++) {
            if (!curr.contains(prev.get(i))) {
                return false;
            }
        }
        return true;
    }

    private void notifyAdded(@Nullable String tag) {
        if (bulkDepth == 0 && tag != null) {
            ServerLevelEntityIndex idx = this.trackedIndex;
            if (idx != null) {
                idx.onTagAdded(owner, tag);
            }
        }
    }

    private void notifyRemoved(@Nullable String tag) {
        if (bulkDepth == 0 && tag != null) {
            ServerLevelEntityIndex idx = this.trackedIndex;
            if (idx != null) {
                idx.onTagRemoved(owner, tag);
            }
        }
    }

    @Override
    public int size() {
        return delegate.size();
    }

    @Override
    public boolean isEmpty() {
        return delegate.isEmpty();
    }

    @Override
    public boolean contains(Object o) {
        return delegate.contains(o);
    }

    @Override
    public boolean containsAll(Collection<?> c) {
        return delegate.containsAll(c);
    }

    @Override
    public Object[] toArray() {
        return delegate.toArray();
    }

    @Override
    public <T> T[] toArray(T[] a) {
        return delegate.toArray(a);
    }

    @Override
    public Spliterator<String> spliterator() {
        return delegate.spliterator();
    }

    @Override
    public boolean add(String tag) {
        if (delegate.add(tag)) {
            notifyAdded(tag);
            return true;
        }
        return false;
    }

    @Override
    public boolean addAll(Collection<? extends String> c) {
        if (bulkDepth > 0 || trackedIndex == null) {
            return delegate.addAll(c);
        }
        boolean modified = false;
        for (String tag : c) {
            if (add(tag)) {
                modified = true;
            }
        }
        return modified;
    }

    @Override
    public boolean remove(Object o) {
        if (delegate.remove(o)) {
            if (o instanceof String tag) {
                notifyRemoved(tag);
            }
            return true;
        }
        return false;
    }

    @Override
    public void clear() {
        if (delegate.isEmpty()) {
            return;
        }
        if (bulkDepth > 0 || trackedIndex == null) {
            delegate.clear();
            return;
        }
        String[] removed = delegate.toArray(new String[0]);
        delegate.clear();
        ServerLevelEntityIndex idx = this.trackedIndex;
        if (idx != null) {
            for (String tag : removed) {
                if (tag != null) {
                    idx.onTagRemoved(owner, tag);
                }
            }
        }
    }

    @Override
    public boolean removeAll(Collection<?> c) {
        Objects.requireNonNull(c);
        if (delegate.isEmpty() || c.isEmpty()) {
            return false;
        }
        if (bulkDepth > 0 || trackedIndex == null) {
            return delegate.removeAll(c);
        }
        boolean modified = false;
        if (delegate.size() > c.size()) {
            for (Object o : c) {
                if (remove(o)) {
                    modified = true;
                }
            }
        } else {
            Iterator<String> it = delegate.iterator();
            while (it.hasNext()) {
                String tag = it.next();
                if (c.contains(tag)) {
                    it.remove();
                    notifyRemoved(tag);
                    modified = true;
                }
            }
        }
        return modified;
    }

    @Override
    public boolean retainAll(Collection<?> c) {
        Objects.requireNonNull(c);
        if (delegate.isEmpty()) {
            return false;
        }
        if (bulkDepth > 0 || trackedIndex == null) {
            return delegate.retainAll(c);
        }
        boolean modified = false;
        Iterator<String> it = delegate.iterator();
        while (it.hasNext()) {
            String tag = it.next();
            if (!c.contains(tag)) {
                it.remove();
                notifyRemoved(tag);
                modified = true;
            }
        }
        return modified;
    }

    @Override
    public boolean removeIf(Predicate<? super String> filter) {
        Objects.requireNonNull(filter);
        if (delegate.isEmpty()) {
            return false;
        }
        if (bulkDepth > 0 || trackedIndex == null) {
            return delegate.removeIf(filter);
        }
        boolean modified = false;
        Iterator<String> it = delegate.iterator();
        while (it.hasNext()) {
            String tag = it.next();
            if (filter.test(tag)) {
                it.remove();
                notifyRemoved(tag);
                modified = true;
            }
        }
        return modified;
    }

    @Override
    public Iterator<String> iterator() {
        Iterator<String> backing = delegate.iterator();
        return new Iterator<>() {
            @Nullable
            private String lastReturned;
            private boolean hasLast;

            @Override
            public boolean hasNext() {
                return backing.hasNext();
            }

            @Override
            public String next() {
                String next = backing.next();
                lastReturned = next;
                hasLast = true;
                return next;
            }

            @Override
            public void remove() {
                backing.remove();
                if (hasLast) {
                    String removed = lastReturned;
                    lastReturned = null;
                    hasLast = false;
                    notifyRemoved(removed);
                }
            }
        };
    }
}
