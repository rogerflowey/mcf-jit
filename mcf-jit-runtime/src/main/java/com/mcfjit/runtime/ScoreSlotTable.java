package com.mcfjit.runtime;

import java.util.Arrays;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiFunction;

/**
 * Pure-Java, zero-Minecraft-dependency O(1) direct-mapped score &amp; objective slot table
 * shared across MC 1.21.x and MC 26.x {@code ServerRuntimeCaches} (Fundamental Fix #6).
 * <p>
 * Maintains:
 * <ul>
 *   <li>A 16,384-slot linear-probed (max probe 4) generation-tagged table mapping
 *       {@code (holderName, objectiveName)} to typed {@code (H, O, S, tracked, readOnly)}.</li>
 *   <li>A 2048-slot 4-way linear-probed generation-tagged objective lookup table mapping
 *       {@code objectiveName} to {@code O}.</li>
 *   <li>O(1) scoreboard generation bumps without zeroing 330 KB of parallel arrays on every
 *       score reset / mob death, paired with periodic full scrubbing every
 *       {@value #GEN_BUMPS_BEFORE_SCRUB} bumps and immediate full scrubbing on epoch bump,
 *       scoreboard identity switch, or explicit {@link #clearAll()}.</li>
 * </ul>
 *
 * @param <SB> Scoreboard instance type (identity-compared)
 * @param <H>  ScoreHolder handle type
 * @param <O>  Objective handle type
 * @param <S>  Score handle type
 */
public final class ScoreSlotTable<SB, H, O, S> {

    public static final int CAPACITY = 16384;
    private static final int MASK = CAPACITY - 1;
    private static final int MAX_PROBE = 4;

    public static final int OBJECTIVE_CAPACITY = 2048;
    private static final int OBJ_MASK = OBJECTIVE_CAPACITY - 1;
    private static final int OBJ_MAX_PROBE = 4;
    public static final int GEN_BUMPS_BEFORE_SCRUB = 2048;

    /** Sentinel returned by {@link #findObjectiveSlotOrAbsent(String)} when objective is confirmed absent. */
    public static final int OBJ_ABSENT = -2;
    /** Sentinel returned by {@link #findSlotWithAbsent(String, String, long)} when score is confirmed absent. */
    public static final int SLOT_ABSENT = -2;

    private static final Object ABSENT_SCORE_SENTINEL = new Object();

    private static final byte OBJ_FLAG_META_VALID = 1;
    private static final byte OBJ_FLAG_TRACKED = 2;
    private static final byte OBJ_FLAG_READ_ONLY = 4;
    private static final byte OBJ_FLAG_ABSENT = 8;

    private final AtomicLong cacheEpoch;

    private long epoch = 0L;
    private SB lastSb;
    private long lastGen = Long.MIN_VALUE;
    private int genBumpsSinceScrub = 0;

    private final long[] slotGen = new long[CAPACITY];
    private final long[] absentSlotEpoch = new long[CAPACITY];
    private final int[] slotHash = new int[CAPACITY];
    private final String[] holderStrs = new String[CAPACITY];
    private final String[] objStrs = new String[CAPACITY];
    private final Object[] holders = new Object[CAPACITY];
    private final Object[] objectives = new Object[CAPACITY];
    private final Object[] scores = new Object[CAPACITY];
    private final boolean[] tracked = new boolean[CAPACITY];
    private final boolean[] readOnly = new boolean[CAPACITY];

    private final long[] objSlotGen = new long[OBJECTIVE_CAPACITY];
    private final int[] objSlotHash = new int[OBJECTIVE_CAPACITY];
    private final String[] objCacheNames = new String[OBJECTIVE_CAPACITY];
    private final Object[] objCacheVals = new Object[OBJECTIVE_CAPACITY];
    private final byte[] objCacheFlags = new byte[OBJECTIVE_CAPACITY];

    private String lastObjName;
    private int lastObjIdx = -1;
    private String lastPairHolder;
    private String lastPairObj;
    private int lastPairIdx = -1;

    public ScoreSlotTable() {
        this(new AtomicLong(1L));
    }

    public ScoreSlotTable(AtomicLong cacheEpoch) {
        this.cacheEpoch = Objects.requireNonNull(cacheEpoch, "cacheEpoch");
        Arrays.fill(slotGen, Long.MIN_VALUE);
        Arrays.fill(objSlotGen, Long.MIN_VALUE);
    }

    /**
     * Validates this table against scoreboard identity {@code sb}, scoreboard generation {@code gen},
     * and the owner's {@code cacheEpoch}.
     */
    public void ensureValid(SB sb, long gen) {
        ensureValid(sb, gen, cacheEpoch.get());
    }

    /**
     * Validates this table against scoreboard identity {@code sb}, scoreboard generation {@code gen},
     * and an explicit epoch value {@code currentEpoch}.
     */
    public void ensureValid(SB sb, long gen, long currentEpoch) {
        if (this.epoch != currentEpoch || this.lastSb != sb) {
            clearAll();
            this.epoch = currentEpoch;
            this.lastSb = sb;
            this.lastGen = gen;
            return;
        }
        if (this.lastGen != gen) {
            // O(1) generation bump: slots tagged with older generations miss immediately without
            // zeroing 330 KB of parallel arrays on every mob death / score reset. Periodic scrub
            // every GEN_BUMPS_BEFORE_SCRUB bumps (plus clearAll on objective removal/reload)
            // prevents dead references from lingering long-term.
            if (++this.genBumpsSinceScrub >= GEN_BUMPS_BEFORE_SCRUB || gen == Long.MIN_VALUE) {
                clearAll();
                this.epoch = currentEpoch;
                this.lastSb = sb;
            }
            this.lastGen = gen;
        }
    }

    /** Scrubs ALL 7 reference arrays and metadata so retired scoreboards/objectives/holders can be GC'd. */
    public void clearAll() {
        Arrays.fill(holderStrs, null);
        Arrays.fill(objStrs, null);
        Arrays.fill(holders, null);
        Arrays.fill(objectives, null);
        Arrays.fill(scores, null);
        Arrays.fill(objCacheNames, null);
        Arrays.fill(objCacheVals, null);
        Arrays.fill(objCacheFlags, (byte) 0);
        Arrays.fill(slotGen, Long.MIN_VALUE);
        Arrays.fill(absentSlotEpoch, 0L);
        Arrays.fill(objSlotGen, Long.MIN_VALUE);
        this.lastObjName = null;
        this.lastObjIdx = -1;
        this.lastPairHolder = null;
        this.lastPairObj = null;
        this.lastPairIdx = -1;
        this.genBumpsSinceScrub = 0;
        this.lastSb = null;
        this.lastGen = Long.MIN_VALUE;
        this.epoch = 0L;
    }

    /** Looks up a generation-valid cached objective without invoking any loader. */
    @SuppressWarnings("unchecked")
    public O getCachedObjective(String objName) {
        int base = mix(objName.hashCode());
        long curGen = this.lastGen;
        for (int p = 0; p < OBJ_MAX_PROBE; p++) {
            int idx = (base + p) & OBJ_MASK;
            if (objSlotGen[idx] != curGen) continue;
            String k = objCacheNames[idx];
            if (k != null && (k == objName || k.equals(objName))) {
                return (objCacheFlags[idx] & OBJ_FLAG_ABSENT) != 0 ? null : (O) objCacheVals[idx];
            }
        }
        return null;
    }

    /** Caches a non-null objective at the current generation, preserving valid metadata if identical. */
    public void putObjective(String objName, O obj) {
        if (obj != null) {
            int rawHash = objName.hashCode();
            int target = findObjectiveInsertSlot(objName, rawHash);
            String prevName = objCacheNames[target];
            boolean preserveMeta = objSlotGen[target] == this.lastGen
                    && objCacheVals[target] == obj
                    && prevName != null && (prevName == objName || prevName.equals(objName))
                    && (objCacheFlags[target] & OBJ_FLAG_META_VALID) != 0;
            objCacheNames[target] = objName;
            objCacheVals[target] = obj;
            objSlotHash[target] = rawHash;
            if (!preserveMeta) {
                objCacheFlags[target] = 0;
            }
            objSlotGen[target] = this.lastGen;
            this.lastObjName = objName;
            this.lastObjIdx = target;
        }
    }

    /**
     * Caches a non-null objective together with its {@code tracked} and {@code readOnly} flags
     * in the 4-way linear-probed objective table, returning its slot index (or {@code -1} if null).
     */
    public int putObjective(String objName, O obj, boolean isTracked, boolean isReadOnly) {
        if (obj == null) return -1;
        int rawHash = objName.hashCode();
        int target = findObjectiveInsertSlot(objName, rawHash);
        objCacheNames[target] = objName;
        objCacheVals[target] = obj;
        objSlotHash[target] = rawHash;
        byte flags = OBJ_FLAG_META_VALID;
        if (isTracked) flags |= OBJ_FLAG_TRACKED;
        if (isReadOnly) flags |= OBJ_FLAG_READ_ONLY;
        objCacheFlags[target] = flags;
        objSlotGen[target] = this.lastGen;
        this.lastObjName = objName;
        this.lastObjIdx = target;
        return target;
    }

    /**
     * Caches a confirmed-absent objective name at the current {@code objectiveGeneration}.
     * Automatically invalidated on any objective add/remove/load generation bump.
     */
    public void putAbsentObjective(String objName) {
        if (objName == null) return;
        int rawHash = objName.hashCode();
        int target = findObjectiveInsertSlot(objName, rawHash);
        objCacheNames[target] = objName;
        objCacheVals[target] = null;
        objSlotHash[target] = rawHash;
        objCacheFlags[target] = OBJ_FLAG_ABSENT;
        objSlotGen[target] = this.lastGen;
        this.lastObjName = objName;
        this.lastObjIdx = target;
    }

    private int findObjectiveInsertSlot(String objName) {
        return findObjectiveInsertSlot(objName, objName.hashCode());
    }

    private int findObjectiveInsertSlot(String objName, int rawHash) {
        int base = mix(rawHash);
        long curGen = this.lastGen;
        int firstEmpty = -1;
        for (int p = 0; p < OBJ_MAX_PROBE; p++) {
            int idx = (base + p) & OBJ_MASK;
            if (objSlotGen[idx] != curGen || objCacheNames[idx] == null) {
                if (firstEmpty < 0) firstEmpty = idx;
                continue;
            }
            String k = objCacheNames[idx];
            if (k == objName || (objSlotHash[idx] == rawHash && k.equals(objName))) {
                return idx;
            }
        }
        return firstEmpty >= 0 ? firstEmpty : (base & OBJ_MASK);
    }

    /**
     * Looks up a generation-valid cached objective WITH valid {@code tracked}/{@code readOnly}
     * metadata, returning its slot index or {@code -1} on miss (or absent).
     */
    public int findObjectiveMetaSlot(String objName) {
        int r = findObjectiveSlotOrAbsent(objName);
        return r >= 0 ? r : -1;
    }

    /**
     * Looks up a generation-valid cached objective WITH valid metadata:
     * returns {@code >= 0} on hit, {@link #OBJ_ABSENT} ({@code -2}) if confirmed absent at the
     * current {@code objectiveGeneration}, or {@code -1} on cache miss.
     */
    public int findObjectiveSlotOrAbsent(String objName) {
        long curGen = this.lastGen;
        int mru = this.lastObjIdx;
        if (mru >= 0 && this.lastObjName == objName && objSlotGen[mru] == curGen) {
            byte flags = objCacheFlags[mru];
            if ((flags & OBJ_FLAG_ABSENT) != 0) return OBJ_ABSENT;
            if ((flags & OBJ_FLAG_META_VALID) != 0 && objCacheVals[mru] != null) return mru;
        }
        int rawHash = objName.hashCode();
        int base = mix(rawHash);
        for (int p = 0; p < OBJ_MAX_PROBE; p++) {
            int idx = (base + p) & OBJ_MASK;
            if (objSlotGen[idx] != curGen) continue;
            String k = objCacheNames[idx];
            if (k != null && (k == objName || (objSlotHash[idx] == rawHash && k.equals(objName)))) {
                byte flags = objCacheFlags[idx];
                if ((flags & OBJ_FLAG_ABSENT) != 0) {
                    this.lastObjName = objName;
                    this.lastObjIdx = idx;
                    return OBJ_ABSENT;
                }
                if ((flags & OBJ_FLAG_META_VALID) != 0 && objCacheVals[idx] != null) {
                    this.lastObjName = objName;
                    this.lastObjIdx = idx;
                    return idx;
                }
                return -1;
            }
        }
        return -1;
    }

    @SuppressWarnings("unchecked")
    public O objectiveCacheAt(int objIdx) {
        return (O) objCacheVals[objIdx];
    }

    public boolean isObjectiveTrackedAt(int objIdx) {
        return (objCacheFlags[objIdx] & OBJ_FLAG_TRACKED) != 0;
    }

    public boolean isObjectiveReadOnlyAt(int objIdx) {
        return (objCacheFlags[objIdx] & OBJ_FLAG_READ_ONLY) != 0;
    }

    /**
     * 4-way linear-probed O(1) objective lookup using a non-capturing {@code loader}
     * (e.g. {@code ServerScoreboard::getObjective}) on cache miss.
     */
    @SuppressWarnings("unchecked")
    public O getObjectiveFast(SB sb, String objName, BiFunction<SB, String, O> loader) {
        int base = mix(objName.hashCode());
        long curGen = this.lastGen;
        for (int p = 0; p < OBJ_MAX_PROBE; p++) {
            int idx = (base + p) & OBJ_MASK;
            if (objSlotGen[idx] != curGen) continue;
            String k = objCacheNames[idx];
            if (k != null && (k == objName || k.equals(objName))) {
                if ((objCacheFlags[idx] & OBJ_FLAG_ABSENT) != 0) {
                    return null;
                }
                Object cached = objCacheVals[idx];
                if (cached != null) {
                    return (O) cached;
                }
                break;
            }
        }
        O obj = loader.apply(sb, objName);
        if (obj != null) {
            putObjective(objName, obj);
        } else {
            putAbsentObjective(objName);
        }
        return obj;
    }

    /**
     * Returns the matching generation-valid slot index for a present score, or {@code -1} on miss.
     * Scans all {@value #MAX_PROBE} probe positions so single-slot invalidations via
     * {@link #invalidateSlotAt(int)} never break linear probe chains.
     */
    public int findSlot(String holder, String obj) {
        long curGen = this.lastGen;
        int mru = this.lastPairIdx;
        if (mru >= 0 && this.lastPairHolder == holder && this.lastPairObj == obj && slotGen[mru] == curGen) {
            Object sc = scores[mru];
            if (sc != null && sc != ABSENT_SCORE_SENTINEL) {
                return mru;
            }
        }
        int rawHash = holder.hashCode() * 31 + obj.hashCode();
        int base = mix(rawHash);
        for (int p = 0; p < MAX_PROBE; p++) {
            int idx = (base + p) & MASK;
            Object sc = scores[idx];
            if (slotGen[idx] != curGen || sc == null || sc == ABSENT_SCORE_SENTINEL) {
                continue;
            }
            String hs = holderStrs[idx];
            String os = objStrs[idx];
            if ((hs == holder && os == obj)
                    || (slotHash[idx] == rawHash && (hs == holder || hs.equals(holder)) && (os == obj || os.equals(obj)))) {
                this.lastPairHolder = holder;
                this.lastPairObj = obj;
                this.lastPairIdx = idx;
                return idx;
            }
        }
        return -1;
    }

    /**
     * Looks up a present or epoch-validated absent fake-player score slot:
     * returns {@code >= 0} on a present score hit, {@link #SLOT_ABSENT} ({@code -2}) if confirmed
     * absent at {@code nonUuidInsertEpoch}, or {@code -1} on cache miss.
     */
    public int findSlotWithAbsent(String holder, String obj, long nonUuidInsertEpoch) {
        long curGen = this.lastGen;
        int mru = this.lastPairIdx;
        if (mru >= 0 && this.lastPairHolder == holder && this.lastPairObj == obj && slotGen[mru] == curGen) {
            Object sc = scores[mru];
            if (sc != null) {
                if (sc == ABSENT_SCORE_SENTINEL) {
                    return absentSlotEpoch[mru] == nonUuidInsertEpoch ? SLOT_ABSENT : -1;
                }
                return mru;
            }
        }
        int rawHash = holder.hashCode() * 31 + obj.hashCode();
        int base = mix(rawHash);
        for (int p = 0; p < MAX_PROBE; p++) {
            int idx = (base + p) & MASK;
            Object sc = scores[idx];
            if (slotGen[idx] != curGen || sc == null) {
                continue;
            }
            String hs = holderStrs[idx];
            String os = objStrs[idx];
            if ((hs == holder && os == obj)
                    || (slotHash[idx] == rawHash && (hs == holder || hs.equals(holder)) && (os == obj || os.equals(obj)))) {
                this.lastPairHolder = holder;
                this.lastPairObj = obj;
                this.lastPairIdx = idx;
                if (sc == ABSENT_SCORE_SENTINEL) {
                    return absentSlotEpoch[idx] == nonUuidInsertEpoch ? SLOT_ABSENT : -1;
                }
                return idx;
            }
        }
        return -1;
    }

    /**
     * Records an epoch-validated negative (absent) fake-player score entry so repeated
     * {@code hasNamedScore}/{@code getNamedScore} misses stay O(1) without penetrating into
     * {@code Scoreboard.playerScores}.
     */
    public void putAbsent(String holderStr, String objStr, long nonUuidInsertEpoch) {
        int rawHash = holderStr.hashCode() * 31 + objStr.hashCode();
        int base = mix(rawHash);
        int firstEmpty = -1;
        int firstAbsent = -1;
        int target = -1;
        long curGen = this.lastGen;
        for (int p = 0; p < MAX_PROBE; p++) {
            int idx = (base + p) & MASK;
            Object sc = scores[idx];
            if (slotGen[idx] != curGen || sc == null) {
                if (firstEmpty < 0) firstEmpty = idx;
                continue;
            }
            String hs = holderStrs[idx];
            String os = objStrs[idx];
            if ((hs == holderStr && os == objStr)
                    || (slotHash[idx] == rawHash && (hs == holderStr || hs.equals(holderStr)) && (os == objStr || os.equals(objStr)))) {
                target = idx;
                break;
            }
            if (sc == ABSENT_SCORE_SENTINEL) {
                if (absentSlotEpoch[idx] != nonUuidInsertEpoch) {
                    if (firstEmpty < 0) firstEmpty = idx;
                } else if (firstAbsent < 0) {
                    firstAbsent = idx;
                }
            }
        }
        if (target < 0) {
            target = firstEmpty >= 0 ? firstEmpty : (firstAbsent >= 0 ? firstAbsent : (base & MASK));
        }
        slotHash[target] = rawHash;
        holderStrs[target] = holderStr;
        objStrs[target] = objStr;
        holders[target] = null;
        objectives[target] = null;
        scores[target] = ABSENT_SCORE_SENTINEL;
        tracked[target] = false;
        readOnly[target] = false;
        slotGen[target] = curGen;
        absentSlotEpoch[target] = nonUuidInsertEpoch;
        this.lastPairHolder = holderStr;
        this.lastPairObj = objStr;
        this.lastPairIdx = target;
    }

    /**
     * Invalidates and scrubs a single score slot without wiping unrelated entries or breaking
     * linear probe chains (used when an individual {@code Score} is removed).
     */
    public void invalidateSlotAt(int idx) {
        slotGen[idx] = Long.MIN_VALUE;
        absentSlotEpoch[idx] = 0L;
        slotHash[idx] = 0;
        holderStrs[idx] = null;
        objStrs[idx] = null;
        holders[idx] = null;
        objectives[idx] = null;
        scores[idx] = null;
        tracked[idx] = false;
        readOnly[idx] = false;
        if (this.lastPairIdx == idx) {
            this.lastPairHolder = null;
            this.lastPairObj = null;
            this.lastPairIdx = -1;
        }
    }

    /** Inserts or updates a score slot tagged with the current generation without creating duplicates. */
    public void put(
            String holderStr,
            String objStr,
            H holder,
            O obj,
            S score,
            boolean isTracked,
            boolean isReadOnly
    ) {
        int rawHash = holderStr.hashCode() * 31 + objStr.hashCode();
        int base = mix(rawHash);
        int firstEmpty = -1;
        int firstAbsent = -1;
        int target = -1;
        long curGen = this.lastGen;
        for (int p = 0; p < MAX_PROBE; p++) {
            int idx = (base + p) & MASK;
            Object sc = scores[idx];
            if (slotGen[idx] != curGen || sc == null) {
                if (firstEmpty < 0) firstEmpty = idx;
                continue;
            }
            String hs = holderStrs[idx];
            String os = objStrs[idx];
            if ((hs == holderStr && os == objStr)
                    || (slotHash[idx] == rawHash && (hs == holderStr || hs.equals(holderStr)) && (os == objStr || os.equals(objStr)))) {
                target = idx;
                break;
            }
            if (sc == ABSENT_SCORE_SENTINEL) {
                if (firstAbsent < 0 || absentSlotEpoch[idx] < absentSlotEpoch[firstAbsent]) {
                    firstAbsent = idx;
                }
            }
        }
        if (target < 0) {
            target = firstEmpty >= 0 ? firstEmpty : (firstAbsent >= 0 ? firstAbsent : (base & MASK));
        }
        slotHash[target] = rawHash;
        holderStrs[target] = holderStr;
        objStrs[target] = objStr;
        holders[target] = holder;
        objectives[target] = obj;
        scores[target] = score;
        tracked[target] = isTracked;
        readOnly[target] = isReadOnly;
        slotGen[target] = curGen;
        absentSlotEpoch[target] = 0L;
        this.lastPairHolder = holderStr;
        this.lastPairObj = objStr;
        this.lastPairIdx = target;
    }

    @SuppressWarnings("unchecked")
    public S scoreAt(int idx) {
        return (S) scores[idx];
    }

    @SuppressWarnings("unchecked")
    public H holderAt(int idx) {
        return (H) holders[idx];
    }

    @SuppressWarnings("unchecked")
    public O objectiveAt(int idx) {
        return (O) objectives[idx];
    }

    public boolean isTrackedAt(int idx) {
        return tracked[idx];
    }

    public boolean isReadOnlyAt(int idx) {
        return readOnly[idx];
    }

    public String holderNameAt(int idx) {
        return holderStrs[idx];
    }

    public String objectiveNameAt(int idx) {
        return objStrs[idx];
    }

    public long slotGenAt(int idx) {
        return slotGen[idx];
    }

    public long lastGeneration() {
        return lastGen;
    }

    public int genBumpsSinceScrub() {
        return genBumpsSinceScrub;
    }

    public SB lastScoreboard() {
        return lastSb;
    }

    public long epoch() {
        return epoch;
    }

    /** Inspection helper for GC/leak tests: returns {@code true} if ANY strong reference is retained. */
    public boolean hasAnyRetainedRef() {
        if (lastSb != null) return true;
        for (int i = 0; i < CAPACITY; i++) {
            if (holderStrs[i] != null || objStrs[i] != null
                    || holders[i] != null || objectives[i] != null || scores[i] != null) {
                return true;
            }
        }
        for (int i = 0; i < OBJECTIVE_CAPACITY; i++) {
            if (objCacheNames[i] != null || objCacheVals[i] != null) {
                return true;
            }
        }
        return false;
    }

    private static int mix(int h) {
        h ^= (h >>> 16);
        h *= 0x85ebca6b;
        h ^= (h >>> 13);
        h *= 0xc2b2ae35;
        h ^= (h >>> 16);
        return h;
    }
}
