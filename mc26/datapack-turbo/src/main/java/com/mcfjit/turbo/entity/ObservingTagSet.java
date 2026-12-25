package com.mcfjit.turbo.entity;

import net.minecraft.world.entity.Entity;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.function.Predicate;

/**
 * Intrinsic notifying {@link HashSet} implementation replacing {@link Entity#tags} at construction
 * time (ADR-6).
 * <p>
 * Directly extends {@link HashSet} so read-hot queries ({@code contains}, {@code size},
 * {@code isEmpty}) execute directly on {@link HashSet} with ZERO wrapper/interface delegation
 * overhead, while EVERY mutation — whether via {@link Entity#addTag}, {@link Entity#removeTag},
 * {@link Entity#load}, or a third-party mod mutating {@code entity.entityTags()} directly
 * ({@code add}, {@code remove}, {@code clear}, {@code removeAll}, {@code retainAll},
 * {@code removeIf}, or {@code iterator().remove()}) — stays 100% synchronized with the owning
 * {@link ServerLevelEntityIndex}.
 * <p>
 * Supports reentrant {@link #beginBulkLoad()} / {@link #endBulkLoad()} batching for
 * {@link Entity#load} so unchanged {@code Tags} incur zero index churn.
 */
public final class ObservingTagSet extends HashSet<String> {

    private static final List<String> EMPTY_SNAPSHOT = Collections.emptyList();

    private final Entity owner;
    @Nullable
    private ServerLevelEntityIndex trackedIndex;

    /**
     * Dense tag-ID bitset (IDs 0..63 in {@code tagBits0}, 64..127 in {@code tagBits1},
     * 128..191 in {@code tagBits2}, 192..255 in {@code tagBits3}, 256+ in {@code extraTagBits}).
     */
    public long tagBits0;
    public long tagBits1;
    public long tagBits2;
    public long tagBits3;
    @Nullable
    private long[] extraTagBits;

    private int bulkDepth;
    @Nullable
    private List<String> bulkSnapshot;

    public ObservingTagSet(Entity owner, @Nullable Set<String> initialTags) {
        super(initialTags == null || initialTags.isEmpty()
                ? 4
                : Math.max(4, (int) (initialTags.size() / 0.75f) + 1));
        this.owner = Objects.requireNonNull(owner, "owner");
        if (initialTags != null && !initialTags.isEmpty()) {
            for (String tag : initialTags) {
                super.add(tag);
            }
        }
    }

    /**
     * Attaches this tag set to the {@link ServerLevelEntityIndex} that currently tracks {@link #owner}.
     * If a bulk load is already in progress, captures the current tags as the bulk snapshot so
     * subsequent mutations before {@link #endBulkLoad()} or mid-load removal reconcile cleanly.
     */
    void attachIndex(ServerLevelEntityIndex index) {
        this.trackedIndex = index;
        resetTagBits();
        if (this.bulkDepth > 0) {
            this.bulkSnapshot = super.isEmpty() ? EMPTY_SNAPSHOT : new ArrayList<>(this);
        }
    }

    /**
     * Detaches this tag set from {@code index} if it is still the attached owner, clearing any
     * in-flight bulk-load snapshot for that index.
     */
    void detachIndex(ServerLevelEntityIndex index) {
        if (this.trackedIndex == index) {
            this.trackedIndex = null;
            this.bulkSnapshot = null;
            resetTagBits();
        }
    }

    /**
     * Detaches this tag set from {@code index} if it is still the attached owner and returns any
     * in-flight {@link #beginBulkLoad()} snapshot so {@link ServerLevelEntityIndex#onEntityRemoved}
     * can evict tags that were removed from this set while {@code bulkDepth > 0}.
     */
    @Nullable
    List<String> detachIndexAndTakeBulkSnapshot(ServerLevelEntityIndex index) {
        if (this.trackedIndex == index) {
            this.trackedIndex = null;
            resetTagBits();
            List<String> snapshot = this.bulkDepth > 0 ? this.bulkSnapshot : null;
            this.bulkSnapshot = null;
            return snapshot;
        }
        return null;
    }

    public boolean isFastBitsetReady(ServerLevelEntityIndex expectedIndex) {
        return this.trackedIndex == expectedIndex && this.bulkDepth == 0;
    }

    public boolean matchesTagMasks(long req0, long req1, long exc0, long exc1) {
        return ((this.tagBits0 & req0) == req0)
                && ((this.tagBits1 & req1) == req1)
                && (((this.tagBits0 & exc0) | (this.tagBits1 & exc1)) == 0L);
    }

    public boolean matchesTagMasks(
            long req0, long req1, long req2, long req3,
            long exc0, long exc1, long exc2, long exc3
    ) {
        return ((this.tagBits0 & req0) == req0)
                && ((this.tagBits1 & req1) == req1)
                && ((this.tagBits2 & req2) == req2)
                && ((this.tagBits3 & req3) == req3)
                && (((this.tagBits0 & exc0) | (this.tagBits1 & exc1)
                    | (this.tagBits2 & exc2) | (this.tagBits3 & exc3)) == 0L);
    }

    public boolean matchesExcludedTagMasks(long exc0, long exc1, long exc2, long exc3) {
        return (((this.tagBits0 & exc0) | (this.tagBits1 & exc1)
                | (this.tagBits2 & exc2) | (this.tagBits3 & exc3)) == 0L);
    }

    public boolean hasTagBit(int id) {
        if (id < 0) return false;
        if (id < 128) {
            if (id < 64) {
                return (this.tagBits0 & (1L << id)) != 0L;
            }
            return (this.tagBits1 & (1L << (id - 64))) != 0L;
        }
        if (id < 256) {
            if (id < 192) {
                return (this.tagBits2 & (1L << (id - 128))) != 0L;
            }
            return (this.tagBits3 & (1L << (id - 192))) != 0L;
        }
        long[] extra = this.extraTagBits;
        int wi = (id - 256) >>> 6;
        return extra != null && wi < extra.length && (extra[wi] & (1L << (id & 63))) != 0L;
    }

    void setTagBit(int id) {
        if (id < 0) return;
        if (id < 128) {
            if (id < 64) {
                this.tagBits0 |= (1L << id);
            } else {
                this.tagBits1 |= (1L << (id - 64));
            }
        } else if (id < 256) {
            if (id < 192) {
                this.tagBits2 |= (1L << (id - 128));
            } else {
                this.tagBits3 |= (1L << (id - 192));
            }
        } else {
            int wi = (id - 256) >>> 6;
            long[] extra = this.extraTagBits;
            if (extra == null) {
                extra = new long[Math.max(4, wi + 1)];
                this.extraTagBits = extra;
            } else if (wi >= extra.length) {
                extra = java.util.Arrays.copyOf(extra, Math.max(extra.length * 2, wi + 1));
                this.extraTagBits = extra;
            }
            extra[wi] |= (1L << (id & 63));
        }
    }

    void clearTagBit(int id) {
        if (id < 0) return;
        if (id < 128) {
            if (id < 64) {
                this.tagBits0 &= ~(1L << id);
            } else {
                this.tagBits1 &= ~(1L << (id - 64));
            }
        } else if (id < 256) {
            if (id < 192) {
                this.tagBits2 &= ~(1L << (id - 128));
            } else {
                this.tagBits3 &= ~(1L << (id - 192));
            }
        } else {
            int wi = (id - 256) >>> 6;
            long[] extra = this.extraTagBits;
            if (extra != null && wi < extra.length) {
                extra[wi] &= ~(1L << (id & 63));
            }
        }
    }

    void resetTagBits() {
        this.tagBits0 = 0L;
        this.tagBits1 = 0L;
        this.tagBits2 = 0L;
        this.tagBits3 = 0L;
        this.extraTagBits = null;
    }

    boolean hasExtraTagBitsAllocated() {
        return this.extraTagBits != null;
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
                bulkSnapshot = super.isEmpty() ? EMPTY_SNAPSHOT : new ArrayList<>(this);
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
        if (tagsUnchanged(prev, this)) {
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
    public boolean add(String tag) {
        if (super.add(tag)) {
            notifyAdded(tag);
            return true;
        }
        return false;
    }

    @Override
    public boolean addAll(Collection<? extends String> c) {
        if (bulkDepth > 0 || trackedIndex == null) {
            boolean modified = false;
            for (String tag : c) {
                if (super.add(tag)) {
                    modified = true;
                }
            }
            return modified;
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
        if (super.remove(o)) {
            if (o instanceof String tag) {
                notifyRemoved(tag);
            }
            return true;
        }
        return false;
    }

    @Override
    public void clear() {
        if (super.isEmpty()) {
            return;
        }
        if (bulkDepth > 0 || trackedIndex == null) {
            super.clear();
            return;
        }
        String[] removed = super.toArray(new String[0]);
        super.clear();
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
        if (super.isEmpty() || c.isEmpty()) {
            return false;
        }
        if (bulkDepth > 0 || trackedIndex == null) {
            boolean modified = false;
            if (super.size() > c.size()) {
                for (Object o : c) {
                    modified |= super.remove(o);
                }
            } else {
                Iterator<String> it = super.iterator();
                while (it.hasNext()) {
                    if (c.contains(it.next())) {
                        it.remove();
                        modified = true;
                    }
                }
            }
            return modified;
        }
        boolean modified = false;
        if (super.size() > c.size()) {
            for (Object o : c) {
                if (remove(o)) {
                    modified = true;
                }
            }
        } else {
            Iterator<String> it = super.iterator();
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
        if (super.isEmpty()) {
            return false;
        }
        if (bulkDepth > 0 || trackedIndex == null) {
            boolean modified = false;
            Iterator<String> it = super.iterator();
            while (it.hasNext()) {
                if (!c.contains(it.next())) {
                    it.remove();
                    modified = true;
                }
            }
            return modified;
        }
        boolean modified = false;
        Iterator<String> it = super.iterator();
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
        if (super.isEmpty()) {
            return false;
        }
        if (bulkDepth > 0 || trackedIndex == null) {
            return super.removeIf(filter);
        }
        boolean modified = false;
        Iterator<String> it = super.iterator();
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
        Iterator<String> backing = super.iterator();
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
