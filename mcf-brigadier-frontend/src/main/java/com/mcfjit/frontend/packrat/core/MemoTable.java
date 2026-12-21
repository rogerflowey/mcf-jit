package com.mcfjit.frontend.packrat.core;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;

/**
 * Zero-allocation epoch-stamped open-addressed Packrat memoization table backed by flat
 * power-of-2 parallel primitive arrays.
 * <p>
 * Key properties:
 * <ul>
 *   <li><b>O(1) zero-allocation reset</b>: {@link #reset(int, int)} bumps {@code currentEpoch} and
 *       clears only {@code slotValue[usedSlots[i]] = null} in O(occupied) without scanning capacity.</li>
 *   <li><b>Zero-allocation hot path</b>: {@link #findSlot(int, int)}, primitive {@code slot*}
 *       accessors, {@link #putRaw}, and {@link #shiftInto} allocate zero {@link MemoEntry} objects
 *       and zero bucket objects in steady state.</li>
 *   <li><b>O(occupied) edit shifting</b>: {@link #shiftInto} iterates only {@code usedSlots[0..usedCount-1]}
 *       instead of scanning {@code 0..inputLength}.</li>
 * </ul>
 * Cursor positions span {@code [0, inputLength]} inclusive (EOF is a valid cursor position for
 * rules such as {@code eof()}, {@code optional(...)}, or empty repetitions).
 */
public final class MemoTable {

    private static final int DEFAULT_INITIAL_CAPACITY = 128;
    private static final int MIN_CAPACITY = 16;
    private static final int MAX_CAPACITY = 1 << 30;
    private static final int LINEAR_EDIT_THRESHOLD = 8;
    private static final byte FLAG_PURE = 1;
    private static final byte FLAG_HAS_CHILDREN = 2;

    private int inputLength;
    private int generation;
    private int currentEpoch = 1;
    private int mask;

    private int[] slotEpoch;
    private long[] slotKey;
    private Object[] slotValue;
    private int[] slotConsumed;
    private int[] slotExamined;
    private byte[] slotPure;
    private int[] slotGeneration;

    private int[] usedSlots;
    private int usedCount;
    private int entryCount;

    public MemoTable(int inputLength) {
        this(inputLength, 0, DEFAULT_INITIAL_CAPACITY);
    }

    public MemoTable(int inputLength, int generation) {
        this(inputLength, generation, DEFAULT_INITIAL_CAPACITY);
    }

    public MemoTable(int inputLength, int generation, int initialCapacity) {
        if (inputLength < 0) {
            throw new IllegalArgumentException("inputLength must be >= 0, got " + inputLength);
        }
        this.inputLength = inputLength;
        this.generation = generation;
        int cap = nextPowerOfTwo(initialCapacity);
        this.mask = cap - 1;
        this.slotEpoch = new int[cap];
        this.slotKey = new long[cap];
        this.slotValue = new Object[cap];
        this.slotConsumed = new int[cap];
        this.slotExamined = new int[cap];
        this.slotPure = new byte[cap];
        this.slotGeneration = new int[cap];
        this.usedSlots = new int[cap];
        this.usedCount = 0;
        this.entryCount = 0;
    }

    /**
     * Resets this table in O(occupied) with zero allocations for a new parse pass of length
     * {@code newInputLength} and generation {@code newGeneration}. Clears only occupied value
     * references for GC hygiene and bumps the epoch stamp.
     */
    public void reset(int newInputLength, int newGeneration) {
        if (newInputLength < 0) {
            throw new IllegalArgumentException("inputLength must be >= 0, got " + newInputLength);
        }
        Object[] values = this.slotValue;
        int[] used = this.usedSlots;
        for (int i = 0, n = this.usedCount; i < n; i++) {
            values[used[i]] = null;
        }
        this.usedCount = 0;
        this.entryCount = 0;
        this.inputLength = newInputLength;
        this.generation = newGeneration;
        int nextEpoch = this.currentEpoch + 1;
        if (nextEpoch == 0) {
            Arrays.fill(this.slotEpoch, 0);
            nextEpoch = 1;
        }
        this.currentEpoch = nextEpoch;
    }

    public int inputLength() {
        return inputLength;
    }

    public int generation() {
        return generation;
    }

    public int size() {
        return entryCount;
    }

    /** Returns the current open-addressing backing array capacity (always a power of two). */
    public int capacity() {
        return slotKey.length;
    }

    /**
     * Zero-allocation hot-path lookup. Returns the internal slot index ({@code >= 0}) on hit, or
     * {@code -1} on miss. Slot indices remain valid until the next {@link #putRaw}, {@link #put},
     * or {@link #reset}.
     */
    public int findSlot(int startPos, int ruleId) {
        if (startPos < 0 || startPos > inputLength) {
            return -1;
        }
        long k = ((long) startPos << 32) | (ruleId & 0xFFFFFFFFL);
        int m = this.mask;
        int idx = hashSlot(k, m);
        int epoch = this.currentEpoch;
        int[] epochs = this.slotEpoch;
        long[] keys = this.slotKey;
        while (true) {
            if (epochs[idx] != epoch) {
                return -1;
            }
            if (keys[idx] == k) {
                return idx;
            }
            idx = (idx + 1) & m;
        }
    }

    public Object slotValue(int slot) {
        return slotValue[slot];
    }

    public int slotConsumed(int slot) {
        return slotConsumed[slot];
    }

    public int slotExamined(int slot) {
        return slotExamined[slot];
    }

    public boolean slotPure(int slot) {
        return (slotPure[slot] & FLAG_PURE) != 0;
    }

    public boolean slotHasChildren(int slot) {
        return (slotPure[slot] & FLAG_HAS_CHILDREN) != 0;
    }

    public int slotGeneration(int slot) {
        return slotGeneration[slot];
    }

    public int slotStartPos(int slot) {
        return (int) (slotKey[slot] >>> 32);
    }

    public int slotRuleId(int slot) {
        return (int) slotKey[slot];
    }

    public boolean slotSucceeded(int slot) {
        return slotValue[slot] != null;
    }

    /**
     * Zero-allocation hot-path insert/overwrite directly into the parallel primitive arrays.
     */
    public void putRaw(
            int ruleId,
            int startPos,
            Object value,
            int consumedLength,
            int examinedLength,
            boolean pure,
            int entryGeneration
    ) {
        putRaw(ruleId, startPos, value, consumedLength, examinedLength, pure, false, entryGeneration);
    }

    /**
     * Zero-allocation hot-path insert/overwrite carrying both purity and composite-child metadata.
     */
    public void putRaw(
            int ruleId,
            int startPos,
            Object value,
            int consumedLength,
            int examinedLength,
            boolean pure,
            boolean hasChildren,
            int entryGeneration
    ) {
        if (startPos < 0 || startPos > inputLength) {
            throw new IndexOutOfBoundsException(
                    "MemoEntry startPos " + startPos + " out of range [0, " + inputLength + "]");
        }
        byte flags = (byte) ((pure ? FLAG_PURE : 0) | (hasChildren ? FLAG_HAS_CHILDREN : 0));
        long k = ((long) startPos << 32) | (ruleId & 0xFFFFFFFFL);
        int m = this.mask;
        int idx = hashSlot(k, m);
        int epoch = this.currentEpoch;
        int[] epochs = this.slotEpoch;
        long[] keys = this.slotKey;

        while (epochs[idx] == epoch) {
            if (keys[idx] == k) {
                // In-place overwrite: never append duplicate to usedSlots or bump entryCount.
                this.slotValue[idx] = value;
                this.slotConsumed[idx] = consumedLength;
                this.slotExamined[idx] = examinedLength;
                this.slotPure[idx] = flags;
                this.slotGeneration[idx] = entryGeneration;
                return;
            }
            idx = (idx + 1) & m;
        }

        if ((this.entryCount + 1) * 2 >= keys.length) {
            grow();
            m = this.mask;
            idx = hashSlot(k, m);
            epochs = this.slotEpoch;
            keys = this.slotKey;
            while (epochs[idx] == epoch) {
                idx = (idx + 1) & m;
            }
        }

        epochs[idx] = epoch;
        keys[idx] = k;
        this.slotValue[idx] = value;
        this.slotConsumed[idx] = consumedLength;
        this.slotExamined[idx] = examinedLength;
        this.slotPure[idx] = flags;
        this.slotGeneration[idx] = entryGeneration;
        if (this.usedCount == this.usedSlots.length) {
            this.usedSlots = Arrays.copyOf(this.usedSlots, this.usedSlots.length * 2);
        }
        this.usedSlots[this.usedCount++] = idx;
        this.entryCount++;
    }

    public MemoEntry get(int startPos, int ruleId) {
        int slot = findSlot(startPos, ruleId);
        if (slot < 0) {
            return null;
        }
        return new MemoEntry(
                ruleId,
                startPos,
                slotValue[slot],
                slotConsumed[slot],
                slotExamined[slot],
                (slotPure[slot] & FLAG_PURE) != 0,
                slotGeneration[slot]
        );
    }

    /** Returns an immutable snapshot of all cached entries stored at {@code startPos}. */
    public List<MemoEntry> entriesAt(int startPos) {
        if (startPos < 0 || startPos > inputLength || usedCount == 0) {
            return List.of();
        }
        List<MemoEntry> out = null;
        int[] used = this.usedSlots;
        long[] keys = this.slotKey;
        for (int i = 0, n = this.usedCount; i < n; i++) {
            int slot = used[i];
            if ((int) (keys[slot] >>> 32) == startPos) {
                if (out == null) {
                    out = new ArrayList<>(4);
                }
                out.add(new MemoEntry(
                        (int) keys[slot],
                        startPos,
                        slotValue[slot],
                        slotConsumed[slot],
                        slotExamined[slot],
                        (slotPure[slot] & FLAG_PURE) != 0,
                        slotGeneration[slot]
                ));
            }
        }
        return out == null ? List.of() : List.copyOf(out);
    }

    public void put(MemoEntry entry) {
        Objects.requireNonNull(entry, "entry");
        putRaw(
                entry.ruleId(),
                entry.startPos(),
                entry.value(),
                entry.consumedLength(),
                entry.examinedLength(),
                entry.pure(),
                entry.generation()
        );
    }

    /**
     * Zero-allocation edit shift directly from {@code this} into reusable {@code target}.
     * Iterates strictly over {@code usedSlots[0..usedCount-1]} (O(occupied), never scanning
     * {@code 0..inputLength}) and inserts surviving pure entries via {@link #putRaw}.
     *
     * @return packed {@code ((long) shifted << 32) | (invalidated & 0xFFFFFFFFL)}
     */
    public long shiftInto(List<TextEdit> edits, int newInputLength, MemoTable target) {
        Objects.requireNonNull(target, "target");
        if (target == this) {
            throw new IllegalArgumentException("target MemoTable must be distinct from source MemoTable");
        }
        TextEdit.validate(edits, this.inputLength);
        if (newInputLength < 0) {
            throw new IllegalArgumentException("newInputLength must be >= 0, got " + newInputLength);
        }
        int editCount = edits.size();
        long totalDelta = 0;
        for (int i = 0; i < editCount; i++) {
            totalDelta += edits.get(i).delta();
        }
        if (this.inputLength + totalDelta != newInputLength) {
            throw new IllegalArgumentException(
                    "Edit delta mismatch: oldInputLength=" + this.inputLength
                            + " + totalDelta=" + totalDelta
                            + " != newInputLength=" + newInputLength);
        }

        target.reset(newInputLength, this.generation + 1);

        int n = this.usedCount;
        if (n == 0) {
            return 0L;
        }

        int[] used = this.usedSlots;
        long[] keys = this.slotKey;
        Object[] vals = this.slotValue;
        int[] consumed = this.slotConsumed;
        int[] examined = this.slotExamined;
        byte[] pures = this.slotPure;
        int[] gens = this.slotGeneration;

        int shifted = 0;
        int invalidated = 0;

        if (editCount == 0) {
            for (int i = 0; i < n; i++) {
                int slot = used[i];
                if ((pures[slot] & FLAG_PURE) == 0) {
                    invalidated++;
                    continue;
                }
                long k = keys[slot];
                target.putRaw(
                        (int) k,
                        (int) (k >>> 32),
                        vals[slot],
                        consumed[slot],
                        examined[slot],
                        true,
                        (pures[slot] & FLAG_HAS_CHILDREN) != 0,
                        gens[slot]
                );
                shifted++;
            }
            return packShiftCounts(shifted, invalidated);
        }

        if (editCount == 1) {
            TextEdit e0 = edits.get(0);
            int e0Start = e0.oldStart();
            int e0End = e0.oldEnd();
            int e0Delta = e0.delta();
            boolean e0NoOp = e0.isNoOp();

            for (int i = 0; i < n; i++) {
                int slot = used[i];
                if ((pures[slot] & FLAG_PURE) == 0) {
                    invalidated++;
                    continue;
                }
                long k = keys[slot];
                int pos = (int) (k >>> 32);
                int ex = examined[slot];
                int shiftedPos;
                if (e0NoOp) {
                    shiftedPos = pos;
                } else if (ex == 0) {
                    if (pos < e0Start) {
                        shiftedPos = pos;
                    } else if (pos > e0End) {
                        shiftedPos = pos + e0Delta;
                    } else {
                        invalidated++;
                        continue;
                    }
                } else {
                    if (pos >= e0End) {
                        shiftedPos = pos + e0Delta;
                    } else if ((long) pos + ex <= e0Start) {
                        shiftedPos = pos;
                    } else {
                        invalidated++;
                        continue;
                    }
                }
                target.putRaw((int) k, shiftedPos, vals[slot], consumed[slot], ex, true,
                        (pures[slot] & FLAG_HAS_CHILDREN) != 0, gens[slot]);
                shifted++;
            }
            return packShiftCounts(shifted, invalidated);
        }

        if (editCount <= LINEAR_EDIT_THRESHOLD) {
            for (int i = 0; i < n; i++) {
                int slot = used[i];
                if ((pures[slot] & FLAG_PURE) == 0) {
                    invalidated++;
                    continue;
                }
                long k = keys[slot];
                int pos = (int) (k >>> 32);
                int ex = examined[slot];
                int shift = 0;
                boolean ok = true;

                if (ex == 0) {
                    for (int j = 0; j < editCount; j++) {
                        TextEdit e = edits.get(j);
                        int eStart = e.oldStart();
                        int eEnd = e.oldEnd();
                        if (pos < eStart) {
                            break;
                        }
                        if (eEnd <= pos) {
                            shift += e.delta();
                        }
                        if (!e.isNoOp() && pos <= eEnd) {
                            ok = false;
                            break;
                        }
                    }
                } else {
                    long x = (long) pos + ex;
                    for (int j = 0; j < editCount; j++) {
                        TextEdit e = edits.get(j);
                        int eEnd = e.oldEnd();
                        if (eEnd <= pos) {
                            shift += e.delta();
                            continue;
                        }
                        if (!e.isNoOp()) {
                            if (x <= e.oldStart()) {
                                break;
                            }
                            ok = false;
                            break;
                        }
                    }
                }

                if (!ok) {
                    invalidated++;
                    continue;
                }
                target.putRaw((int) k, pos + shift, vals[slot], consumed[slot], ex, true,
                        (pures[slot] & FLAG_HAS_CHILDREN) != 0, gens[slot]);
                shifted++;
            }
            return packShiftCounts(shifted, invalidated);
        }

        // Large edit batch (> 8 edits): O(log E) binary search per occupied slot.
        int[] prefixDelta = new int[editCount + 1];
        for (int j = 0; j < editCount; j++) {
            prefixDelta[j + 1] = prefixDelta[j] + edits.get(j).delta();
        }
        for (int i = 0; i < n; i++) {
            int slot = used[i];
            if ((pures[slot] & FLAG_PURE) == 0) {
                invalidated++;
                continue;
            }
            long k = keys[slot];
            int pos = (int) (k >>> 32);
            int ex = examined[slot];
            if (!survivesBinarySearch(pos, ex, edits, editCount)) {
                invalidated++;
                continue;
            }
            int shiftedPos = pos + prefixDelta[upperBoundOldEnd(pos, edits, editCount)];
            target.putRaw((int) k, shiftedPos, vals[slot], consumed[slot], ex, true,
                    (pures[slot] & FLAG_HAS_CHILDREN) != 0, gens[slot]);
            shifted++;
        }
        return packShiftCounts(shifted, invalidated);
    }

    /**
     * Zero-allocation edit shift accepting primitive parallel edit arrays directly (avoiding
     * {@link TextEdit} record allocation on hot Tier 1 incremental macro paths).
     *
     * @return packed {@code ((long) shifted << 32) | (invalidated & 0xFFFFFFFFL)}
     */
    public long shiftInto(
            int[] editOldStarts,
            int[] editOldEnds,
            int[] editDeltas,
            int editCount,
            int newInputLength,
            MemoTable target
    ) {
        Objects.requireNonNull(editOldStarts, "editOldStarts");
        Objects.requireNonNull(editOldEnds, "editOldEnds");
        Objects.requireNonNull(editDeltas, "editDeltas");
        Objects.requireNonNull(target, "target");
        if (target == this) {
            throw new IllegalArgumentException("target MemoTable must be distinct from source MemoTable");
        }
        if (editCount < 0 || editCount > editOldStarts.length
                || editCount > editOldEnds.length || editCount > editDeltas.length) {
            throw new IllegalArgumentException("Invalid editCount: " + editCount);
        }
        if (newInputLength < 0) {
            throw new IllegalArgumentException("newInputLength must be >= 0, got " + newInputLength);
        }

        long totalDelta = 0;
        int prevEnd = 0;
        for (int i = 0; i < editCount; i++) {
            int s = editOldStarts[i];
            int e = editOldEnds[i];
            int d = editDeltas[i];
            if (s < 0 || e < s || e > this.inputLength || (long) (e - s) + d < 0) {
                throw new IllegalArgumentException("Invalid primitive edit at index " + i);
            }
            if (i > 0 && s < prevEnd) {
                throw new IllegalArgumentException("Edits must be sorted and non-overlapping at index " + i);
            }
            prevEnd = e;
            totalDelta += d;
        }
        if (this.inputLength + totalDelta != newInputLength) {
            throw new IllegalArgumentException(
                    "Edit delta mismatch: oldInputLength=" + this.inputLength
                            + " + totalDelta=" + totalDelta
                            + " != newInputLength=" + newInputLength);
        }

        target.reset(newInputLength, this.generation + 1);

        int n = this.usedCount;
        if (n == 0) {
            return 0L;
        }

        int[] used = this.usedSlots;
        long[] keys = this.slotKey;
        Object[] vals = this.slotValue;
        int[] consumed = this.slotConsumed;
        int[] examined = this.slotExamined;
        byte[] pures = this.slotPure;
        int[] gens = this.slotGeneration;

        int shifted = 0;
        int invalidated = 0;

        if (editCount == 0) {
            for (int i = 0; i < n; i++) {
                int slot = used[i];
                if ((pures[slot] & FLAG_PURE) == 0) {
                    invalidated++;
                    continue;
                }
                long k = keys[slot];
                target.putRaw((int) k, (int) (k >>> 32), vals[slot], consumed[slot], examined[slot], true,
                        (pures[slot] & FLAG_HAS_CHILDREN) != 0, gens[slot]);
                shifted++;
            }
            return packShiftCounts(shifted, invalidated);
        }

        if (editCount == 1) {
            int e0Start = editOldStarts[0];
            int e0End = editOldEnds[0];
            int e0Delta = editDeltas[0];
            boolean e0NoOp = (e0Start == e0End && e0Delta == 0);

            for (int i = 0; i < n; i++) {
                int slot = used[i];
                if ((pures[slot] & FLAG_PURE) == 0) {
                    invalidated++;
                    continue;
                }
                long k = keys[slot];
                int pos = (int) (k >>> 32);
                int ex = examined[slot];
                int shiftedPos;
                if (e0NoOp) {
                    shiftedPos = pos;
                } else if (ex == 0) {
                    if (pos < e0Start) {
                        shiftedPos = pos;
                    } else if (pos > e0End) {
                        shiftedPos = pos + e0Delta;
                    } else {
                        invalidated++;
                        continue;
                    }
                } else {
                    if (pos >= e0End) {
                        shiftedPos = pos + e0Delta;
                    } else if ((long) pos + ex <= e0Start) {
                        shiftedPos = pos;
                    } else {
                        invalidated++;
                        continue;
                    }
                }
                target.putRaw((int) k, shiftedPos, vals[slot], consumed[slot], ex, true,
                        (pures[slot] & FLAG_HAS_CHILDREN) != 0, gens[slot]);
                shifted++;
            }
            return packShiftCounts(shifted, invalidated);
        }

        if (editCount <= LINEAR_EDIT_THRESHOLD) {
            for (int i = 0; i < n; i++) {
                int slot = used[i];
                if ((pures[slot] & FLAG_PURE) == 0) {
                    invalidated++;
                    continue;
                }
                long k = keys[slot];
                int pos = (int) (k >>> 32);
                int ex = examined[slot];
                int shift = 0;
                boolean ok = true;

                if (ex == 0) {
                    for (int j = 0; j < editCount; j++) {
                        int eStart = editOldStarts[j];
                        int eEnd = editOldEnds[j];
                        int eDelta = editDeltas[j];
                        if (pos < eStart) {
                            break;
                        }
                        if (eEnd <= pos) {
                            shift += eDelta;
                        }
                        if (!(eStart == eEnd && eDelta == 0) && pos <= eEnd) {
                            ok = false;
                            break;
                        }
                    }
                } else {
                    long x = (long) pos + ex;
                    for (int j = 0; j < editCount; j++) {
                        int eEnd = editOldEnds[j];
                        if (eEnd <= pos) {
                            shift += editDeltas[j];
                            continue;
                        }
                        int eStart = editOldStarts[j];
                        if (!(eStart == eEnd && editDeltas[j] == 0)) {
                            if (x <= eStart) {
                                break;
                            }
                            ok = false;
                            break;
                        }
                    }
                }

                if (!ok) {
                    invalidated++;
                    continue;
                }
                target.putRaw((int) k, pos + shift, vals[slot], consumed[slot], ex, true,
                        (pures[slot] & FLAG_HAS_CHILDREN) != 0, gens[slot]);
                shifted++;
            }
            return packShiftCounts(shifted, invalidated);
        }

        int[] prefixDelta = new int[editCount + 1];
        for (int j = 0; j < editCount; j++) {
            prefixDelta[j + 1] = prefixDelta[j] + editDeltas[j];
        }
        for (int i = 0; i < n; i++) {
            int slot = used[i];
            if ((pures[slot] & FLAG_PURE) == 0) {
                invalidated++;
                continue;
            }
            long k = keys[slot];
            int pos = (int) (k >>> 32);
            int ex = examined[slot];
            if (!survivesBinarySearchArrays(pos, ex, editOldStarts, editOldEnds, editDeltas, editCount)) {
                invalidated++;
                continue;
            }
            int shiftedPos = pos + prefixDelta[upperBoundOldEndArrays(pos, editOldEnds, editCount)];
            target.putRaw((int) k, shiftedPos, vals[slot], consumed[slot], ex, true,
                    (pures[slot] & FLAG_HAS_CHILDREN) != 0, gens[slot]);
            shifted++;
        }
        return packShiftCounts(shifted, invalidated);
    }

    /**
     * Produces the next generation's pre-populated {@link MemoTable} containing every surviving
     * pure {@link MemoEntry} shifted to its new cursor position under {@code edits}.
     */
    public ShiftResult shiftForEdits(List<TextEdit> edits, int newInputLength) {
        Objects.requireNonNull(edits, "edits");
        if (newInputLength < 0) {
            TextEdit.validate(edits, this.inputLength);
            throw new IllegalArgumentException("newInputLength must be >= 0, got " + newInputLength);
        }
        MemoTable next = new MemoTable(newInputLength, this.generation + 1, Math.max(64, this.usedCount * 2));
        long packed = shiftInto(edits, newInputLength, next);
        return new ShiftResult(next, (int) (packed >>> 32), (int) packed);
    }

    private void grow() {
        int oldCap = slotKey.length;
        int newCap = oldCap << 1;
        if (newCap <= 0 || newCap > MAX_CAPACITY) {
            throw new IllegalStateException("MemoTable capacity overflow: " + oldCap);
        }
        int newMask = newCap - 1;
        int[] newEpoch = new int[newCap];
        long[] newKey = new long[newCap];
        Object[] newValue = new Object[newCap];
        int[] newConsumed = new int[newCap];
        int[] newExamined = new int[newCap];
        byte[] newPure = new byte[newCap];
        int[] newGen = new int[newCap];
        int[] newUsed = new int[newCap];

        int epoch = this.currentEpoch;
        int[] oldUsed = this.usedSlots;
        long[] oldKeys = this.slotKey;
        Object[] oldVals = this.slotValue;
        int[] oldConsumed = this.slotConsumed;
        int[] oldExamined = this.slotExamined;
        byte[] oldPure = this.slotPure;
        int[] oldGen = this.slotGeneration;

        for (int i = 0, count = this.usedCount; i < count; i++) {
            int oldSlot = oldUsed[i];
            long k = oldKeys[oldSlot];
            int idx = hashSlot(k, newMask);
            while (newEpoch[idx] == epoch) {
                idx = (idx + 1) & newMask;
            }
            newEpoch[idx] = epoch;
            newKey[idx] = k;
            newValue[idx] = oldVals[oldSlot];
            newConsumed[idx] = oldConsumed[oldSlot];
            newExamined[idx] = oldExamined[oldSlot];
            newPure[idx] = oldPure[oldSlot];
            newGen[idx] = oldGen[oldSlot];
            newUsed[i] = idx;
        }

        this.mask = newMask;
        this.slotEpoch = newEpoch;
        this.slotKey = newKey;
        this.slotValue = newValue;
        this.slotConsumed = newConsumed;
        this.slotExamined = newExamined;
        this.slotPure = newPure;
        this.slotGeneration = newGen;
        this.usedSlots = newUsed;
    }

    private static int hashSlot(long k, int mask) {
        long h = k ^ (k >>> 33);
        h *= 0xff51afd7ed558ccdL;
        h ^= (h >>> 33);
        return (int) h & mask;
    }

    private static int nextPowerOfTwo(int n) {
        int v = Math.max(MIN_CAPACITY, n);
        if (v >= MAX_CAPACITY) {
            return MAX_CAPACITY;
        }
        v--;
        v |= v >>> 1;
        v |= v >>> 2;
        v |= v >>> 4;
        v |= v >>> 8;
        v |= v >>> 16;
        return v + 1;
    }

    private static long packShiftCounts(int shifted, int invalidated) {
        return ((long) shifted << 32) | (invalidated & 0xFFFFFFFFL);
    }

    /** First index i in [0, editCount] with edits.get(i).oldEnd() >= pos. */
    private static int lowerBoundOldEnd(int pos, List<TextEdit> edits, int editCount) {
        int lo = 0;
        int hi = editCount;
        while (lo < hi) {
            int mid = (lo + hi) >>> 1;
            if (edits.get(mid).oldEnd() < pos) {
                lo = mid + 1;
            } else {
                hi = mid;
            }
        }
        return lo;
    }

    /** First index i in [0, editCount] with edits.get(i).oldEnd() > pos. */
    private static int upperBoundOldEnd(int pos, List<TextEdit> edits, int editCount) {
        int lo = 0;
        int hi = editCount;
        while (lo < hi) {
            int mid = (lo + hi) >>> 1;
            if (edits.get(mid).oldEnd() <= pos) {
                lo = mid + 1;
            } else {
                hi = mid;
            }
        }
        return lo;
    }

    private static boolean survivesBinarySearch(int pos, int examinedLength, List<TextEdit> edits, int editCount) {
        int startIdx = lowerBoundOldEnd(pos, edits, editCount);
        if (examinedLength == 0) {
            for (int i = startIdx; i < editCount; i++) {
                TextEdit e = edits.get(i);
                if (e.isNoOp()) {
                    continue;
                }
                if (pos < e.oldStart()) {
                    return true;
                }
                if (pos <= e.oldEnd()) {
                    return false;
                }
            }
            return true;
        }
        long x = (long) pos + examinedLength;
        for (int i = startIdx; i < editCount; i++) {
            TextEdit e = edits.get(i);
            if (e.isNoOp() || e.oldEnd() == pos) {
                continue;
            }
            if (x <= e.oldStart()) {
                return true;
            }
            return false;
        }
        return true;
    }

    private static int lowerBoundOldEndArrays(int pos, int[] oldEnds, int editCount) {
        int lo = 0;
        int hi = editCount;
        while (lo < hi) {
            int mid = (lo + hi) >>> 1;
            if (oldEnds[mid] < pos) {
                lo = mid + 1;
            } else {
                hi = mid;
            }
        }
        return lo;
    }

    private static int upperBoundOldEndArrays(int pos, int[] oldEnds, int editCount) {
        int lo = 0;
        int hi = editCount;
        while (lo < hi) {
            int mid = (lo + hi) >>> 1;
            if (oldEnds[mid] <= pos) {
                lo = mid + 1;
            } else {
                hi = mid;
            }
        }
        return lo;
    }

    private static boolean survivesBinarySearchArrays(
            int pos,
            int examinedLength,
            int[] oldStarts,
            int[] oldEnds,
            int[] deltas,
            int editCount
    ) {
        int startIdx = lowerBoundOldEndArrays(pos, oldEnds, editCount);
        if (examinedLength == 0) {
            for (int i = startIdx; i < editCount; i++) {
                int s = oldStarts[i];
                int e = oldEnds[i];
                if (s == e && deltas[i] == 0) {
                    continue;
                }
                if (pos < s) {
                    return true;
                }
                if (pos <= e) {
                    return false;
                }
            }
            return true;
        }
        long x = (long) pos + examinedLength;
        for (int i = startIdx; i < editCount; i++) {
            int s = oldStarts[i];
            int e = oldEnds[i];
            if ((s == e && deltas[i] == 0) || e == pos) {
                continue;
            }
            if (x <= s) {
                return true;
            }
            return false;
        }
        return true;
    }

    public record ShiftResult(MemoTable table, int shiftedEntries, int invalidatedEntries) {
    }
}
