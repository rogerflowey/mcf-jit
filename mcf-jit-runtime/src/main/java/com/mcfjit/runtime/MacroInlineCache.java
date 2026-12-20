package com.mcfjit.runtime;

import com.mcfjit.ir.model.MacroTemplateSlot;

import java.util.Arrays;
import java.util.Objects;

/**
 * Pure-Java, zero-Minecraft-dependency 32-entry direct-mapped inline cache for macro template
 * and parameterized command call sites shared across MC 1.21.x and MC 26.x (Fundamental Fix #6).
 * <p>
 * Enforces strict permission-key equality ({@code Objects.equals(entry.permsKey, permsKey)}) on
 * every lookup so privilege levels can never alias cached payloads across callers.
 */
public final class MacroInlineCache {

    public static final int CAPACITY = 32;
    public static final int MASK = CAPACITY - 1;

    private static final Object ZERO_ARG_KEY = new Object();

    /** Immutable cache entry stored in one direct-mapped slot. */
    public static final class Entry {
        final Object k0;
        final Object k1;
        final Object[] kMulti;
        final Object permsKey;
        final Object payload;

        Entry(Object k0, Object k1, Object[] kMulti, Object permsKey, Object payload) {
            this.k0 = k0;
            this.k1 = k1;
            this.kMulti = kMulti;
            this.permsKey = permsKey;
            this.payload = payload;
        }

        public Object k0() { return k0; }
        public Object k1() { return k1; }
        public Object[] kMulti() { return kMulti; }
        public Object permsKey() { return permsKey; }
        public Object payload() { return payload; }
    }

    private final Entry[] table = new Entry[CAPACITY];

    public MacroInlineCache() {}

    /** Returns {@code true} iff {@code v} is an immutable value safe to use as an inline-cache key. */
    public static boolean isImmutableMacroCacheKey(Object v) {
        return v instanceof String || v instanceof Number || v instanceof Boolean;
    }

    /** Returns {@code true} iff every parameter slot referenced by {@code slot} holds an immutable key. */
    public static boolean allTupleArgsImmutable(MacroTemplateSlot slot, Object[] macroArgs) {
        if (slot == null || macroArgs == null) return false;
        int pCount = slot.paramCount();
        for (int i = 0; i < pCount; i++) {
            int s = slot.paramSlot(i);
            if (s < 0 || s >= macroArgs.length || !isImmutableMacroCacheKey(macroArgs[s])) {
                return false;
            }
        }
        return true;
    }

    public static int mix32(int h) {
        h ^= (h >>> 16);
        h *= 0x85ebca6b;
        h ^= (h >>> 13);
        return h;
    }

    public static int bucket1(Object k0) {
        return mix32(k0.hashCode()) & MASK;
    }

    public static int bucket2(Object k0, Object k1) {
        return mix32(k0.hashCode() * 31 + k1.hashCode()) & MASK;
    }

    public static int bucketTuple(Object[] keys) {
        int h = 1;
        for (int i = 0; i < keys.length; i++) {
            h = 31 * h + keys[i].hashCode();
        }
        return mix32(h) & MASK;
    }

    /** Looks up a 0-argument cached payload (strictly matching {@code permsKey}). */
    public Object lookup0(Object permsKey) {
        Entry entry = table[0];
        if (entry != null && entry.k0 == ZERO_ARG_KEY && Objects.equals(entry.permsKey, permsKey)) {
            return entry.payload;
        }
        return null;
    }

    /** Caches a 0-argument payload at slot 0. */
    public void put0(Object permsKey, Object payload) {
        table[0] = new Entry(ZERO_ARG_KEY, null, null, permsKey, payload);
    }

    /** Looks up a 1-argument cached payload (strictly matching {@code k0} and {@code permsKey}). */
    public Object lookup1(Object k0, Object permsKey) {
        int bucket = mix32(k0.hashCode()) & MASK;
        Entry entry = table[bucket];
        if (entry != null && entry.k1 == null && entry.kMulti == null
                && k0.equals(entry.k0)
                && Objects.equals(entry.permsKey, permsKey)) {
            return entry.payload;
        }
        return null;
    }

    /** Caches a 1-argument payload at {@code bucket1(k0)}. */
    public void put1(Object k0, Object permsKey, Object payload) {
        int bucket = mix32(k0.hashCode()) & MASK;
        table[bucket] = new Entry(k0, null, null, permsKey, payload);
    }

    /** Looks up a 2-argument cached payload (strictly matching {@code k0}, {@code k1}, and {@code permsKey}). */
    public Object lookup2(Object k0, Object k1, Object permsKey) {
        int bucket = mix32(k0.hashCode() * 31 + k1.hashCode()) & MASK;
        Entry entry = table[bucket];
        if (entry != null && entry.k1 != null && entry.kMulti == null
                && k0.equals(entry.k0) && k1.equals(entry.k1)
                && Objects.equals(entry.permsKey, permsKey)) {
            return entry.payload;
        }
        return null;
    }

    /** Caches a 2-argument payload at {@code bucket2(k0, k1)}. */
    public void put2(Object k0, Object k1, Object permsKey, Object payload) {
        int bucket = mix32(k0.hashCode() * 31 + k1.hashCode()) & MASK;
        table[bucket] = new Entry(k0, k1, null, permsKey, payload);
    }

    /**
     * Zero-allocation N-argument tuple lookup reading keys directly from {@code macroArgs} via
     * {@code slot.paramSlot(i)} (strictly matching all elements and {@code permsKey}).
     */
    public Object lookupTuple(MacroTemplateSlot slot, Object[] macroArgs, Object permsKey) {
        int pCount = slot.paramCount();
        int h = 1;
        for (int i = 0; i < pCount; i++) {
            h = 31 * h + macroArgs[slot.paramSlot(i)].hashCode();
        }
        int bucket = mix32(h) & MASK;
        Entry entry = table[bucket];
        if (entry != null && entry.kMulti != null
                && tupleMatchesSlot(entry.kMulti, slot, macroArgs, pCount)
                && Objects.equals(entry.permsKey, permsKey)) {
            return entry.payload;
        }
        return null;
    }

    /** Snapshots the N-argument key tuple from {@code macroArgs} via {@code slot} and caches {@code payload}. */
    public void putTuple(MacroTemplateSlot slot, Object[] macroArgs, Object permsKey, Object payload) {
        int pCount = slot.paramCount();
        Object[] keyTuple = new Object[pCount];
        int h = 1;
        for (int i = 0; i < pCount; i++) {
            Object k = macroArgs[slot.paramSlot(i)];
            keyTuple[i] = k;
            h = 31 * h + k.hashCode();
        }
        table[mix32(h) & MASK] = new Entry(null, null, keyTuple, permsKey, payload);
    }

    /** General array-based N-argument tuple lookup (strictly matching {@code keys} and {@code permsKey}). */
    public Object lookupTuple(Object[] keys, Object permsKey) {
        int bucket = bucketTuple(keys);
        Entry entry = table[bucket];
        if (entry != null && entry.kMulti != null
                && Arrays.equals(entry.kMulti, keys)
                && Objects.equals(entry.permsKey, permsKey)) {
            return entry.payload;
        }
        return null;
    }

    /** General array-based N-argument tuple insert (defensively copies {@code keys}). */
    public void putTuple(Object[] keys, Object permsKey, Object payload) {
        Object[] copy = keys.clone();
        table[bucketTuple(copy)] = new Entry(null, null, copy, permsKey, payload);
    }

    /** Clears all 32 slots, releasing all retained keys and payloads. */
    public void clear() {
        Arrays.fill(table, null);
    }

    private static boolean tupleMatchesSlot(Object[] cached, MacroTemplateSlot slot, Object[] macroArgs, int pCount) {
        if (cached.length != pCount) return false;
        for (int i = 0; i < pCount; i++) {
            if (!cached[i].equals(macroArgs[slot.paramSlot(i)])) {
                return false;
            }
        }
        return true;
    }
}
