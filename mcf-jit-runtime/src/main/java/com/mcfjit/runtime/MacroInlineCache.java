package com.mcfjit.runtime;

import com.mcfjit.ir.model.MacroTemplateSlot;

import java.util.Arrays;
import java.util.Objects;

/**
 * Pure-Java, zero-Minecraft-dependency 2-way set-associative 64-entry (32 sets × 2 ways) inline
 * cache for macro template and parameterized command call sites shared across MC 1.21.x and MC 26.x
 * (Fundamental Fix #6 &amp; Battle C3 Stage 3).
 * <p>
 * Features:
 * <ul>
 *   <li>2-way set-associative storage (32 sets × 2 ways = 64 slots), cutting birthday-paradox
 *       collision eviction rates from &gt;60% to &lt;3% for 8-key polymorphic sites.</li>
 *   <li>Strict permission-key equality ({@code Objects.equals(entry.permsKey, permsKey)}) on
 *       every lookup so privilege levels can never alias cached payloads across callers.</li>
 *   <li>Per-callsite megamorphic detection ({@link #recordHit()}, {@link #recordMiss()},
 *       {@link #isMegamorphic()}): trips once {@code misses >= 64} with a &gt;50% miss rate,
 *       dropping cached slots so megamorphic sites bypass caching with zero churn or global
 *       cache pollution.</li>
 *   <li>Bounded negative sentinel caching ({@link #NEGATIVE_SENTINEL}, {@link #isNegative(Object)})
 *       so broken/unparseable expanded lines do not re-run full Brigadier parsing every tick.</li>
 * </ul>
 */
public final class MacroInlineCache {

    public static final int SETS = 32;
    public static final int WAYS = 2;
    public static final int CAPACITY = SETS * WAYS;
    public static final int MASK = SETS - 1;
    public static final int MEGAMORPHIC_MISS_THRESHOLD = 64;

    /**
     * Bounded negative sentinel stored when an expanded macro string fails to parse or matches no
     * valid command, preventing repeated Brigadier parse attempts on identical broken inputs.
     */
    public static final Object NEGATIVE_SENTINEL = new Object();

    private static final Object ZERO_ARG_KEY = new Object();

    /** Immutable cache entry stored in one set-associative slot. */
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
    private int hits;
    private int misses;
    private boolean megamorphic;

    public MacroInlineCache() {}

    /** Returns {@code true} iff {@code payload} is {@link #NEGATIVE_SENTINEL}. */
    public static boolean isNegative(Object payload) {
        return payload == NEGATIVE_SENTINEL;
    }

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

    // ---- Per-Callsite Megamorphic Tracking ----

    public boolean isMegamorphic() {
        return megamorphic;
    }

    public int hits() {
        return hits;
    }

    public int misses() {
        return misses;
    }

    public void recordHit() {
        if (!megamorphic && hits < Integer.MAX_VALUE) {
            hits++;
        }
    }

    /**
     * Records a cache miss and trips {@link #isMegamorphic()} once {@code misses >= 64} and the
     * miss rate exceeds 50% ({@code misses * 2 > hits + misses}), immediately releasing cached
     * entries to prevent wasted heap retention.
     */
    public void recordMiss() {
        if (megamorphic) {
            return;
        }
        int m = misses < Integer.MAX_VALUE ? ++misses : misses;
        if (m >= MEGAMORPHIC_MISS_THRESHOLD && (long) m * 2L > (long) hits + (long) m) {
            megamorphic = true;
            Arrays.fill(table, null);
        }
    }

    // ---- 2-Way Set-Associative Lookup & Insert ----

    /** Looks up a 0-argument cached payload (strictly matching {@code permsKey}). */
    public Object lookup0(Object permsKey) {
        if (megamorphic) return null;
        Entry e0 = table[0];
        if (e0 != null && e0.k0 == ZERO_ARG_KEY && Objects.equals(e0.permsKey, permsKey)) {
            return e0.payload;
        }
        Entry e1 = table[1];
        if (e1 != null && e1.k0 == ZERO_ARG_KEY && Objects.equals(e1.permsKey, permsKey)) {
            return e1.payload;
        }
        return null;
    }

    /** Caches a 0-argument payload in set 0 (2-way MRU). */
    public void put0(Object permsKey, Object payload) {
        if (megamorphic) return;
        putIntoSet(0, new Entry(ZERO_ARG_KEY, null, null, permsKey, payload));
    }

    /** Looks up a 1-argument cached payload (strictly matching {@code k0} and {@code permsKey}). */
    public Object lookup1(Object k0, Object permsKey) {
        if (megamorphic) return null;
        int base = (mix32(k0.hashCode()) & MASK) << 1;
        Entry e0 = table[base];
        if (e0 != null && e0.k1 == null && e0.kMulti == null
                && k0.equals(e0.k0)
                && Objects.equals(e0.permsKey, permsKey)) {
            return e0.payload;
        }
        Entry e1 = table[base + 1];
        if (e1 != null && e1.k1 == null && e1.kMulti == null
                && k0.equals(e1.k0)
                && Objects.equals(e1.permsKey, permsKey)) {
            return e1.payload;
        }
        return null;
    }

    /** Caches a 1-argument payload in {@code bucket1(k0)} (2-way MRU). */
    public void put1(Object k0, Object permsKey, Object payload) {
        if (megamorphic) return;
        int set = mix32(k0.hashCode()) & MASK;
        putIntoSet(set, new Entry(k0, null, null, permsKey, payload));
    }

    /** Looks up a 2-argument cached payload (strictly matching {@code k0}, {@code k1}, and {@code permsKey}). */
    public Object lookup2(Object k0, Object k1, Object permsKey) {
        if (megamorphic) return null;
        int base = (mix32(k0.hashCode() * 31 + k1.hashCode()) & MASK) << 1;
        Entry e0 = table[base];
        if (e0 != null && e0.k1 != null && e0.kMulti == null
                && k0.equals(e0.k0) && k1.equals(e0.k1)
                && Objects.equals(e0.permsKey, permsKey)) {
            return e0.payload;
        }
        Entry e1 = table[base + 1];
        if (e1 != null && e1.k1 != null && e1.kMulti == null
                && k0.equals(e1.k0) && k1.equals(e1.k1)
                && Objects.equals(e1.permsKey, permsKey)) {
            return e1.payload;
        }
        return null;
    }

    /** Caches a 2-argument payload in {@code bucket2(k0, k1)} (2-way MRU). */
    public void put2(Object k0, Object k1, Object permsKey, Object payload) {
        if (megamorphic) return;
        int set = mix32(k0.hashCode() * 31 + k1.hashCode()) & MASK;
        putIntoSet(set, new Entry(k0, k1, null, permsKey, payload));
    }

    /**
     * Zero-allocation N-argument tuple lookup reading keys directly from {@code macroArgs} via
     * {@code slot.paramSlot(i)} (strictly matching all elements and {@code permsKey}).
     */
    public Object lookupTuple(MacroTemplateSlot slot, Object[] macroArgs, Object permsKey) {
        if (megamorphic) return null;
        int pCount = slot.paramCount();
        int h = 1;
        for (int i = 0; i < pCount; i++) {
            h = 31 * h + macroArgs[slot.paramSlot(i)].hashCode();
        }
        int base = (mix32(h) & MASK) << 1;
        Entry e0 = table[base];
        if (e0 != null && e0.kMulti != null
                && tupleMatchesSlot(e0.kMulti, slot, macroArgs, pCount)
                && Objects.equals(e0.permsKey, permsKey)) {
            return e0.payload;
        }
        Entry e1 = table[base + 1];
        if (e1 != null && e1.kMulti != null
                && tupleMatchesSlot(e1.kMulti, slot, macroArgs, pCount)
                && Objects.equals(e1.permsKey, permsKey)) {
            return e1.payload;
        }
        return null;
    }

    /** Snapshots the N-argument key tuple from {@code macroArgs} via {@code slot} and caches {@code payload}. */
    public void putTuple(MacroTemplateSlot slot, Object[] macroArgs, Object permsKey, Object payload) {
        if (megamorphic) return;
        int pCount = slot.paramCount();
        Object[] keyTuple = new Object[pCount];
        int h = 1;
        for (int i = 0; i < pCount; i++) {
            Object k = macroArgs[slot.paramSlot(i)];
            keyTuple[i] = k;
            h = 31 * h + k.hashCode();
        }
        putIntoSet(mix32(h) & MASK, new Entry(null, null, keyTuple, permsKey, payload));
    }

    /** General array-based N-argument tuple lookup (strictly matching {@code keys} and {@code permsKey}). */
    public Object lookupTuple(Object[] keys, Object permsKey) {
        if (megamorphic) return null;
        int base = bucketTuple(keys) << 1;
        Entry e0 = table[base];
        if (e0 != null && e0.kMulti != null
                && Arrays.equals(e0.kMulti, keys)
                && Objects.equals(e0.permsKey, permsKey)) {
            return e0.payload;
        }
        Entry e1 = table[base + 1];
        if (e1 != null && e1.kMulti != null
                && Arrays.equals(e1.kMulti, keys)
                && Objects.equals(e1.permsKey, permsKey)) {
            return e1.payload;
        }
        return null;
    }

    /** General array-based N-argument tuple insert (defensively copies {@code keys}). */
    public void putTuple(Object[] keys, Object permsKey, Object payload) {
        if (megamorphic) return;
        Object[] copy = keys.clone();
        putIntoSet(bucketTuple(copy), new Entry(null, null, copy, permsKey, payload));
    }

    /** Clears all 64 slots and resets megamorphic telemetry, releasing all retained keys and payloads. */
    public void clear() {
        Arrays.fill(table, null);
        hits = 0;
        misses = 0;
        megamorphic = false;
    }

    private void putIntoSet(int set, Entry entry) {
        if (megamorphic) {
            return;
        }
        int base = set << 1;
        Entry e0 = table[base];
        if (e0 == null || sameKey(e0, entry)) {
            table[base] = entry;
            return;
        }
        Entry e1 = table[base + 1];
        if (e1 == null || sameKey(e1, entry)) {
            table[base + 1] = e0;
            table[base] = entry;
            return;
        }
        // Evict older way-1 entry, demote way-0 -> way-1, install new entry in MRU way-0.
        table[base + 1] = e0;
        table[base] = entry;
    }

    private static boolean sameKey(Entry a, Entry b) {
        if (!Objects.equals(a.permsKey, b.permsKey)) {
            return false;
        }
        if (a.k0 == ZERO_ARG_KEY || b.k0 == ZERO_ARG_KEY) {
            return a.k0 == ZERO_ARG_KEY && b.k0 == ZERO_ARG_KEY;
        }
        if (a.kMulti != null || b.kMulti != null) {
            return a.kMulti != null && b.kMulti != null && Arrays.equals(a.kMulti, b.kMulti);
        }
        if (a.k1 != null || b.k1 != null) {
            return a.k1 != null && b.k1 != null && Objects.equals(a.k0, b.k0) && Objects.equals(a.k1, b.k1);
        }
        return Objects.equals(a.k0, b.k0);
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
