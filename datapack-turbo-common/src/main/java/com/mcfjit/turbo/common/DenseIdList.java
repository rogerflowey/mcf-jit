package com.mcfjit.turbo.common;

import java.util.Arrays;

/**
 * Compact primitive {@code int[]} posting list of dense criterion IDs preserving deterministic
 * insertion order with ZERO boxing and ZERO iterator allocation on hot-path dispatch.
 * <p>
 * Uses an amortized geometrically growing backing array on writes (eliminating O(N^2) copy churn
 * during bulk criterion registration) and lazily publishes an immutable, exact-sized
 * {@code volatile int[]} snapshot for lock-free readers calling {@link #rawArray()}.
 */
public final class DenseIdList {

    private static final int[] EMPTY = new int[0];

    private int[] backing = EMPTY;
    private volatile int logicalSize = 0;
    private volatile int[] snapshot = EMPTY;

    public int size() {
        return this.logicalSize;
    }

    public boolean isEmpty() {
        return this.logicalSize == 0;
    }

    public int get(int index) {
        int[] arr = rawArray();
        if (index < 0 || index >= arr.length) {
            throw new IndexOutOfBoundsException("Index " + index + " out of bounds for length " + arr.length);
        }
        return arr[index];
    }

    /**
     * Returns an immutable exact-sized snapshot array for zero-allocation indexed loops.
     * Callers MUST NOT mutate the returned array; its {@code length} is the exact logical size.
     */
    public int[] rawArray() {
        int[] snap = this.snapshot;
        if (snap != null) {
            return snap;
        }
        return materializeSnapshot();
    }

    private synchronized int[] materializeSnapshot() {
        int[] snap = this.snapshot;
        if (snap != null) {
            return snap;
        }
        int n = this.logicalSize;
        snap = (n == 0) ? EMPTY : Arrays.copyOf(this.backing, n);
        this.snapshot = snap;
        return snap;
    }

    public boolean contains(int id) {
        int[] arr = rawArray();
        for (int i = 0, n = arr.length; i < n; i++) {
            if (arr[i] == id) {
                return true;
            }
        }
        return false;
    }

    public synchronized boolean add(int id) {
        int[] arr = this.backing;
        int n = this.logicalSize;
        for (int i = 0; i < n; i++) {
            if (arr[i] == id) {
                return false;
            }
        }
        appendLocked(id);
        return true;
    }

    public synchronized void addUnchecked(int id) {
        appendLocked(id);
    }

    private void appendLocked(int id) {
        int n = this.logicalSize;
        int[] arr = this.backing;
        if (n == arr.length) {
            int newCap = (n == 0) ? 4 : Math.max(n + 1, n + (n >>> 1));
            arr = Arrays.copyOf(arr, newCap);
            this.backing = arr;
        }
        arr[n] = id;
        this.logicalSize = n + 1;
        this.snapshot = null;
    }

    public synchronized boolean remove(int id) {
        int[] arr = this.backing;
        int n = this.logicalSize;
        for (int i = 0; i < n; i++) {
            if (arr[i] == id) {
                int newSize = n - 1;
                if (newSize == 0) {
                    this.backing = EMPTY;
                    this.logicalSize = 0;
                    this.snapshot = EMPTY;
                } else {
                    int tail = newSize - i;
                    if (tail > 0) {
                        System.arraycopy(arr, i + 1, arr, i, tail);
                    }
                    if (arr.length >= 16 && newSize <= (arr.length >>> 2)) {
                        this.backing = Arrays.copyOf(arr, Math.max(4, newSize << 1));
                    }
                    this.logicalSize = newSize;
                    this.snapshot = null;
                }
                return true;
            }
        }
        return false;
    }

    public synchronized void clear() {
        this.backing = EMPTY;
        this.logicalSize = 0;
        this.snapshot = EMPTY;
    }
}
