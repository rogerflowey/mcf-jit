package com.mcfjit.frontend.packrat.core;

import java.util.Arrays;
import java.util.Objects;

/**
 * Flat-array scoped binding stack matching Mojang's Packrat {@code Scope} semantics.
 * <p>
 * Two kinds of frames are supported:
 * <ul>
 *   <li>{@link #pushFrame()} creates an <em>isolated</em> rule frame: lookups inside it never see
 *       bindings from caller rules (required for memoization soundness).</li>
 *   <li>{@link #splitFrame()} creates a <em>nested sub-frame</em> within the current rule for
 *       backtracking combinators ({@code sequence}, {@code alternative}, {@code optional}): lookups
 *       can see outer bindings in the same rule, mutations stay local until {@link #mergeFrame()},
 *       and failed branches can reset with {@link #clearFrameValues()} or {@link #popFrame()}.</li>
 * </ul>
 */
public final class Scope {

    private static final int INITIAL_ENTRY_CAPACITY = 64;
    private static final int INITIAL_FRAME_CAPACITY = 32;

    private Object[] keys = new Object[INITIAL_ENTRY_CAPACITY];
    private Object[] values = new Object[INITIAL_ENTRY_CAPACITY];
    private int size = 0;

    private int[] frameBase = new int[INITIAL_FRAME_CAPACITY];
    private boolean[] frameIsolated = new boolean[INITIAL_FRAME_CAPACITY];
    private int frameDepth = 1;

    public Scope() {
        frameBase[0] = 0;
        frameIsolated[0] = true;
    }

    /** Pushes an isolated rule frame (blocks visibility of parent frames). */
    public void pushFrame() {
        ensureFrameCapacity(frameDepth + 1);
        frameBase[frameDepth] = size;
        frameIsolated[frameDepth] = true;
        frameDepth++;
    }

    /** Pushes a transparent sub-frame within the current rule frame for backtracking. */
    public void splitFrame() {
        ensureFrameCapacity(frameDepth + 1);
        frameBase[frameDepth] = size;
        frameIsolated[frameDepth] = false;
        frameDepth++;
    }

    /** Clears all key/value bindings added in the current top frame while keeping the frame open. */
    public void clearFrameValues() {
        int base = frameBase[frameDepth - 1];
        if (size > base) {
            Arrays.fill(keys, base, size, null);
            Arrays.fill(values, base, size, null);
            size = base;
        }
    }

    /** Discards the current top frame and all bindings added within it. */
    public void popFrame() {
        if (frameDepth <= 1) {
            throw new IllegalStateException("Cannot pop root Scope frame");
        }
        clearFrameValues();
        frameDepth--;
    }

    /**
     * Merges bindings from the current top frame into its immediate parent frame and closes the top
     * frame. Matching keys in the parent frame are overwritten without mutating frames below the
     * parent's frame boundary.
     */
    public void mergeFrame() {
        if (frameDepth <= 1) {
            throw new IllegalStateException("Cannot merge root Scope frame");
        }
        int childBase = frameBase[frameDepth - 1];
        int parentBase = frameBase[frameDepth - 2];
        frameDepth--;

        int writePos = childBase;
        for (int i = childBase; i < size; i++) {
            Object key = keys[i];
            Object val = values[i];
            int existing = findInRange(key, parentBase, writePos);
            if (existing >= 0) {
                values[existing] = val;
            } else {
                if (writePos != i) {
                    keys[writePos] = key;
                    values[writePos] = val;
                }
                writePos++;
            }
        }
        if (writePos < size) {
            Arrays.fill(keys, writePos, size, null);
            Arrays.fill(values, writePos, size, null);
            size = writePos;
        }
    }

    /** Binds {@code key} to {@code value} in the current top frame. */
    public <T> void put(Atom<T> key, T value) {
        Objects.requireNonNull(key, "key");
        int base = frameBase[frameDepth - 1];
        int existing = findInRange(key, base, size);
        if (existing >= 0) {
            values[existing] = value;
            return;
        }
        ensureEntryCapacity(size + 1);
        keys[size] = key;
        values[size] = value;
        size++;
    }

    /** Looks up {@code key} in the active rule scope (crossing split frames, stopping at isolated frames). */
    @SuppressWarnings("unchecked")
    public <T> T get(Atom<T> key) {
        Objects.requireNonNull(key, "key");
        int minIndex = currentRuleFloor();
        for (int i = size - 1; i >= minIndex; i--) {
            Object k = keys[i];
            if (k == key || k.equals(key)) {
                return (T) values[i];
            }
        }
        return null;
    }

    /** Looks up {@code key} and throws {@link IllegalStateException} if absent or null. */
    public <T> T getOrThrow(Atom<T> key) {
        T value = get(key);
        if (value == null) {
            throw new IllegalStateException("Missing required Scope value for " + key);
        }
        return value;
    }

    /** Looks up {@code key}, returning {@code defaultValue} if absent or null. */
    public <T> T getOrDefault(Atom<T> key, T defaultValue) {
        T value = get(key);
        return value != null ? value : defaultValue;
    }

    /** Returns {@code true} iff only the single root frame is currently open. */
    public boolean hasOnlySingleFrame() {
        return frameDepth == 1;
    }

    /** Resets the scope back to an empty single root frame. */
    public void reset() {
        if (size > 0) {
            Arrays.fill(keys, 0, size, null);
            Arrays.fill(values, 0, size, null);
            size = 0;
        }
        frameDepth = 1;
        frameBase[0] = 0;
        frameIsolated[0] = true;
    }

    private int currentRuleFloor() {
        int d = frameDepth - 1;
        while (d > 0 && !frameIsolated[d]) {
            d--;
        }
        return frameBase[d];
    }

    private int findInRange(Object key, int fromInclusive, int toExclusive) {
        for (int i = fromInclusive; i < toExclusive; i++) {
            Object k = keys[i];
            if (k == key || k.equals(key)) {
                return i;
            }
        }
        return -1;
    }

    private void ensureEntryCapacity(int required) {
        if (required > keys.length) {
            int newCap = Math.max(required, keys.length * 2);
            keys = Arrays.copyOf(keys, newCap);
            values = Arrays.copyOf(values, newCap);
        }
    }

    private void ensureFrameCapacity(int required) {
        if (required > frameBase.length) {
            int newCap = Math.max(required, frameBase.length * 2);
            frameBase = Arrays.copyOf(frameBase, newCap);
            frameIsolated = Arrays.copyOf(frameIsolated, newCap);
        }
    }
}
