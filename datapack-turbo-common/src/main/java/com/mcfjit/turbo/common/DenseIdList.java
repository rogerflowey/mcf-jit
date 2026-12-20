package com.mcfjit.turbo.common;

import java.util.Arrays;

/**
 * Compact primitive {@code int[]} posting list of dense criterion IDs preserving deterministic
 * insertion order with ZERO boxing and ZERO iterator allocation on hot-path dispatch.
 * <p>
 * Array reference and logical size are {@code volatile} so hot-path readers can iterate
 * {@code rawArray()} up to {@code size()} without taking locks.
 */
public final class DenseIdList {

    private static final int[] EMPTY = new int[0];

    private volatile int[] data = EMPTY;
    private volatile int size;

    public int size() {
        return size;
    }

    public boolean isEmpty() {
        return size == 0;
    }

    public int get(int index) {
        return data[index];
    }

    /**
     * Returns the underlying backing array for zero-allocation indexed loops.
     * Callers MUST NOT mutate the returned array and MUST bound iteration by {@code Math.min(size, arr.length)}.
     */
    public int[] rawArray() {
        return data;
    }

    public boolean contains(int id) {
        int[] arr = this.data;
        int n = Math.min(this.size, arr.length);
        for (int i = 0; i < n; i++) {
            if (arr[i] == id) {
                return true;
            }
        }
        return false;
    }

    public boolean add(int id) {
        int[] arr = this.data;
        int n = this.size;
        for (int i = 0; i < n; i++) {
            if (arr[i] == id) {
                return false;
            }
        }
        addUnchecked(id);
        return true;
    }

    public void addUnchecked(int id) {
        int[] arr = this.data;
        int n = this.size;
        if (n == arr.length) {
            int newCap = arr.length == 0 ? 4 : arr.length << 1;
            arr = Arrays.copyOf(arr, newCap);
            arr[n] = id;
            this.data = arr;
            this.size = n + 1;
        } else {
            arr[n] = id;
            this.size = n + 1;
        }
    }

    public boolean remove(int id) {
        int[] arr = this.data;
        int n = this.size;
        for (int i = 0; i < n; i++) {
            if (arr[i] == id) {
                int moved = n - i - 1;
                if (moved > 0) {
                    System.arraycopy(arr, i + 1, arr, i, moved);
                }
                this.size = n - 1;
                return true;
            }
        }
        return false;
    }

    public void clear() {
        this.size = 0;
    }
}
