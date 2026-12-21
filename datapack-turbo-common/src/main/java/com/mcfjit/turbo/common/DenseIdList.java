package com.mcfjit.turbo.common;

import java.util.Arrays;

/**
 * Compact primitive {@code int[]} posting list of dense criterion IDs preserving deterministic
 * insertion order with ZERO boxing and ZERO iterator allocation on hot-path dispatch.
 * <p>
 * Publishes an immutable, exact-sized {@code volatile int[]} snapshot on every write
 * (copy-on-write) so lock-free readers calling {@link #rawArray()} observe a consistent snapshot
 * that is never shifted or mutated in place.
 */
public final class DenseIdList {

    private static final int[] EMPTY = new int[0];

    private volatile int[] data = EMPTY;

    public int size() {
        return this.data.length;
    }

    public boolean isEmpty() {
        return this.data.length == 0;
    }

    public int get(int index) {
        int[] arr = this.data;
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
        return this.data;
    }

    public boolean contains(int id) {
        int[] arr = this.data;
        for (int i = 0, n = arr.length; i < n; i++) {
            if (arr[i] == id) {
                return true;
            }
        }
        return false;
    }

    public synchronized boolean add(int id) {
        int[] arr = this.data;
        int n = arr.length;
        for (int i = 0; i < n; i++) {
            if (arr[i] == id) {
                return false;
            }
        }
        int[] next = Arrays.copyOf(arr, n + 1);
        next[n] = id;
        this.data = next;
        return true;
    }

    public synchronized void addUnchecked(int id) {
        int[] arr = this.data;
        int n = arr.length;
        int[] next = Arrays.copyOf(arr, n + 1);
        next[n] = id;
        this.data = next;
    }

    public synchronized boolean remove(int id) {
        int[] arr = this.data;
        int n = arr.length;
        for (int i = 0; i < n; i++) {
            if (arr[i] == id) {
                if (n == 1) {
                    this.data = EMPTY;
                } else {
                    int[] next = new int[n - 1];
                    if (i > 0) {
                        System.arraycopy(arr, 0, next, 0, i);
                    }
                    int tail = n - i - 1;
                    if (tail > 0) {
                        System.arraycopy(arr, i + 1, next, i, tail);
                    }
                    this.data = next;
                }
                return true;
            }
        }
        return false;
    }

    public synchronized void clear() {
        this.data = EMPTY;
    }
}
