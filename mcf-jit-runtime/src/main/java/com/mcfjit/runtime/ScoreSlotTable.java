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
 *   <li>A 256-slot direct-mapped generation-tagged objective lookup table mapping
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

    public static final int OBJECTIVE_CAPACITY = 256;
    private static final int OBJ_MASK = OBJECTIVE_CAPACITY - 1;
    public static final int GEN_BUMPS_BEFORE_SCRUB = 2048;

    private final AtomicLong cacheEpoch;

    private long epoch = 0L;
    private SB lastSb;
    private long lastGen = Long.MIN_VALUE;
    private int genBumpsSinceScrub = 0;

    private final long[] slotGen = new long[CAPACITY];
    private final String[] holderStrs = new String[CAPACITY];
    private final String[] objStrs = new String[CAPACITY];
    private final Object[] holders = new Object[CAPACITY];
    private final Object[] objectives = new Object[CAPACITY];
    private final Object[] scores = new Object[CAPACITY];
    private final boolean[] tracked = new boolean[CAPACITY];
    private final boolean[] readOnly = new boolean[CAPACITY];

    private final long[] objSlotGen = new long[OBJECTIVE_CAPACITY];
    private final String[] objCacheNames = new String[OBJECTIVE_CAPACITY];
    private final Object[] objCacheVals = new Object[OBJECTIVE_CAPACITY];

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
        Arrays.fill(slotGen, Long.MIN_VALUE);
        Arrays.fill(objSlotGen, Long.MIN_VALUE);
        this.genBumpsSinceScrub = 0;
        this.lastSb = null;
        this.lastGen = Long.MIN_VALUE;
        this.epoch = 0L;
    }

    /** Looks up a generation-valid cached objective without invoking any loader. */
    @SuppressWarnings("unchecked")
    public O getCachedObjective(String objName) {
        int idx = mix(objName.hashCode()) & OBJ_MASK;
        if (objSlotGen[idx] == this.lastGen) {
            Object cached = objCacheVals[idx];
            if (cached != null) {
                String k = objCacheNames[idx];
                if (k == objName || k.equals(objName)) {
                    return (O) cached;
                }
            }
        }
        return null;
    }

    /** Caches a non-null objective at the current generation. */
    public void putObjective(String objName, O obj) {
        if (obj != null) {
            int idx = mix(objName.hashCode()) & OBJ_MASK;
            objCacheNames[idx] = objName;
            objCacheVals[idx] = obj;
            objSlotGen[idx] = this.lastGen;
        }
    }

    /**
     * Direct-mapped O(1) objective lookup using a non-capturing {@code loader}
     * (e.g. {@code ServerScoreboard::getObjective}) on cache miss.
     */
    @SuppressWarnings("unchecked")
    public O getObjectiveFast(SB sb, String objName, BiFunction<SB, String, O> loader) {
        int idx = mix(objName.hashCode()) & OBJ_MASK;
        long curGen = this.lastGen;
        if (objSlotGen[idx] == curGen) {
            Object cached = objCacheVals[idx];
            if (cached != null) {
                String k = objCacheNames[idx];
                if (k == objName || k.equals(objName)) {
                    return (O) cached;
                }
            }
        }
        O obj = loader.apply(sb, objName);
        if (obj != null) {
            objCacheNames[idx] = objName;
            objCacheVals[idx] = obj;
            objSlotGen[idx] = curGen;
        }
        return obj;
    }

    /** Returns the matching generation-valid slot index, or {@code -1} on miss. */
    public int findSlot(String holder, String obj) {
        int base = mix(holder.hashCode() * 31 + obj.hashCode());
        long curGen = this.lastGen;
        for (int p = 0; p < MAX_PROBE; p++) {
            int idx = (base + p) & MASK;
            if (slotGen[idx] != curGen || scores[idx] == null) {
                return -1;
            }
            String hs = holderStrs[idx];
            String os = objStrs[idx];
            if ((hs == holder || hs.equals(holder)) && (os == obj || os.equals(obj))) {
                return idx;
            }
        }
        return -1;
    }

    /** Inserts or updates a score slot tagged with the current generation. */
    public void put(
            String holderStr,
            String objStr,
            H holder,
            O obj,
            S score,
            boolean isTracked,
            boolean isReadOnly
    ) {
        int base = mix(holderStr.hashCode() * 31 + objStr.hashCode());
        int target = base & MASK;
        long curGen = this.lastGen;
        for (int p = 0; p < MAX_PROBE; p++) {
            int idx = (base + p) & MASK;
            if (slotGen[idx] != curGen || scores[idx] == null) {
                target = idx;
                break;
            }
            String hs = holderStrs[idx];
            String os = objStrs[idx];
            if ((hs == holderStr || hs.equals(holderStr)) && (os == objStr || os.equals(objStr))) {
                target = idx;
                break;
            }
        }
        holderStrs[target] = holderStr;
        objStrs[target] = objStr;
        holders[target] = holder;
        objectives[target] = obj;
        scores[target] = score;
        tracked[target] = isTracked;
        readOnly[target] = isReadOnly;
        slotGen[target] = curGen;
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
        return h;
    }
}
