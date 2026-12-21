package com.mcfjit.ir.analysis;

import com.mcfjit.ir.model.IrPack;
import com.mcfjit.ir.model.ScoreHolder;
import com.mcfjit.ir.model.ScoreSlot;

import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Scoreboard effect domain, strictly separating {@code dummy} objectives (barrier-free promotable)
 * from engine-driven {@code criterion} objectives.
 */
public final class ScoreEffect {

    public record DummyKey(String holderTag, String objective) {
        public static final String SELF_MARKER = "@s";
        public static final String ANY_HOLDER = "*";

        public static DummyKey fromSlot(ScoreSlot slot) {
            if (slot.holder() instanceof ScoreHolder.Named n) {
                if (n.isWildcard()) {
                    return new DummyKey(ANY_HOLDER, slot.objective());
                }
                return new DummyKey("N:" + n.name(), slot.objective());
            }
            if (slot.holder() instanceof ScoreHolder.SelfEntity) {
                return new DummyKey(SELF_MARKER, slot.objective());
            }
            return new DummyKey(ANY_HOLDER, slot.objective());
        }

        public boolean aliases(DummyKey other) {
            if (!this.objective.equals(other.objective)) return false;
            if (this.holderTag.equals(ANY_HOLDER) || other.holderTag.equals(ANY_HOLDER)) return true;
            if (this.holderTag.equals(other.holderTag)) return true;
            if (this.holderTag.equals(SELF_MARKER) && other.holderTag.startsWith("N:")) {
                return ScoreHolder.mayAliasEntity(other.holderTag.substring(2));
            }
            if (other.holderTag.equals(SELF_MARKER) && this.holderTag.startsWith("N:")) {
                return ScoreHolder.mayAliasEntity(this.holderTag.substring(2));
            }
            return false;
        }

        /**
         * Returns true if two keys can alias across DIFFERENT entities {@code e1 != e2}
         * in a {@code ForkScope} loop fusion check.
         * {@code @s} on {@code e1} and {@code @s} on {@code e2} are disjoint,
         * but a player-nameable holder {@code Alice} may equal {@code e1} or {@code e2}.
         */
        public boolean aliasesCrossEntity(DummyKey other) {
            if (!this.objective.equals(other.objective)) return false;
            if (this.holderTag.equals(SELF_MARKER) && other.holderTag.equals(SELF_MARKER)) {
                return false;
            }
            if (this.holderTag.equals(ANY_HOLDER) || other.holderTag.equals(ANY_HOLDER)) return true;
            if (this.holderTag.equals(other.holderTag)) return true;
            if (this.holderTag.equals(SELF_MARKER) && other.holderTag.startsWith("N:")) {
                return ScoreHolder.mayAliasEntity(other.holderTag.substring(2));
            }
            if (other.holderTag.equals(SELF_MARKER) && this.holderTag.startsWith("N:")) {
                return ScoreHolder.mayAliasEntity(this.holderTag.substring(2));
            }
            return false;
        }
    }

    public static final ScoreEffect NONE = new ScoreEffect(
            Set.of(), Set.of(), false, false, Set.of(), Set.of(), false, false);

    public static final ScoreEffect READ_ALL = new ScoreEffect(
            Set.of(), Set.of(), true, false, Set.of(), Set.of(), true, false);

    public static final ScoreEffect ALL = new ScoreEffect(
            Set.of(), Set.of(), true, true, Set.of(), Set.of(), true, true);

    static final int OBJ_FLAG_ANY          = 1 << 0;
    static final int OBJ_FLAG_SELF         = 1 << 1;
    static final int OBJ_FLAG_ENTITY_NAMED = 1 << 2;
    static final int OBJ_FLAG_PRESENT      = 1 << 3;

    private final Set<DummyKey> dummyReads;
    private final Set<DummyKey> dummyWrites;
    private final boolean dummyReadAll;
    private final boolean dummyWriteAll;
    private final Set<String> criterionReads;
    private final Set<String> criterionWrites;
    private final boolean criterionReadAll;
    private final boolean criterionWriteAll;

    // Lazily populated per-objective aliasing summary maps for O(1) per-key / O(min(|A|, |B|)) conflict queries.
    private volatile Map<String, Integer> dummyReadObjFlags;
    private volatile Map<String, Integer> dummyWriteObjFlags;

    public ScoreEffect(
            Set<DummyKey> dummyReads,
            Set<DummyKey> dummyWrites,
            boolean dummyReadAll,
            boolean dummyWriteAll,
            Set<String> criterionReads,
            Set<String> criterionWrites,
            boolean criterionReadAll,
            boolean criterionWriteAll
    ) {
        this.dummyReads = Set.copyOf(dummyReads);
        this.dummyWrites = Set.copyOf(dummyWrites);
        this.dummyReadAll = dummyReadAll;
        this.dummyWriteAll = dummyWriteAll;
        this.criterionReads = Set.copyOf(criterionReads);
        this.criterionWrites = Set.copyOf(criterionWrites);
        this.criterionReadAll = criterionReadAll;
        this.criterionWriteAll = criterionWriteAll;
    }

    public Set<DummyKey> dummyReads() { return dummyReads; }
    public Set<DummyKey> dummyWrites() { return dummyWrites; }
    public boolean dummyReadAll() { return dummyReadAll; }
    public boolean dummyWriteAll() { return dummyWriteAll; }
    public Set<String> criterionReads() { return criterionReads; }
    public Set<String> criterionWrites() { return criterionWrites; }
    public boolean criterionReadAll() { return criterionReadAll; }
    public boolean criterionWriteAll() { return criterionWriteAll; }

    public boolean writesAnyScore() {
        return dummyWriteAll || !dummyWrites.isEmpty() || criterionWriteAll || !criterionWrites.isEmpty();
    }

    public boolean readsAnyScore() {
        return dummyReadAll || !dummyReads.isEmpty() || criterionReadAll || !criterionReads.isEmpty();
    }

    public boolean writesObjective(String objective) {
        if (dummyWriteAll || criterionWriteAll) return true;
        if (criterionWrites.contains(objective)) return true;
        if (dummyWrites.isEmpty()) return false;
        if (dummyWrites.size() <= 4) {
            for (DummyKey k : dummyWrites) {
                if (k.objective().equals(objective)) return true;
            }
            return false;
        }
        return dummyWriteObjFlags().containsKey(objective);
    }

    /**
     * Returns {@code true} iff {@link #dummyReadAll()} is set or any key in {@link #dummyReads()}
     * aliases {@code key}. Runs in O(1) amortized time via cached per-objective flag summaries.
     */
    public boolean aliasesDummyRead(DummyKey key) {
        if (dummyReadAll) return true;
        if (dummyReads.isEmpty()) return false;
        if (dummyReads.size() <= 4) {
            for (DummyKey r : dummyReads) {
                if (r.aliases(key)) return true;
            }
            return false;
        }
        return indexedSetAliasesKey(dummyReads, dummyReadObjFlags(), key, false);
    }

    /**
     * Returns {@code true} iff {@link #dummyWriteAll()} is set or any key in {@link #dummyWrites()}
     * aliases {@code key}. Runs in O(1) amortized time via cached per-objective flag summaries.
     */
    public boolean aliasesDummyWrite(DummyKey key) {
        if (dummyWriteAll) return true;
        if (dummyWrites.isEmpty()) return false;
        if (dummyWrites.size() <= 4) {
            for (DummyKey w : dummyWrites) {
                if (w.aliases(key)) return true;
            }
            return false;
        }
        return indexedSetAliasesKey(dummyWrites, dummyWriteObjFlags(), key, false);
    }

    private Map<String, Integer> dummyReadObjFlags() {
        Map<String, Integer> m = dummyReadObjFlags;
        if (m == null) {
            m = buildObjFlags(dummyReads);
            dummyReadObjFlags = m;
        }
        return m;
    }

    private Map<String, Integer> dummyWriteObjFlags() {
        Map<String, Integer> m = dummyWriteObjFlags;
        if (m == null) {
            m = buildObjFlags(dummyWrites);
            dummyWriteObjFlags = m;
        }
        return m;
    }

    static int dummyKeyFlag(DummyKey key) {
        String tag = key.holderTag();
        if (DummyKey.ANY_HOLDER.equals(tag)) return OBJ_FLAG_PRESENT | OBJ_FLAG_ANY;
        if (DummyKey.SELF_MARKER.equals(tag)) return OBJ_FLAG_PRESENT | OBJ_FLAG_SELF;
        if (tag.startsWith("N:") && ScoreHolder.mayAliasEntity(tag.substring(2))) {
            return OBJ_FLAG_PRESENT | OBJ_FLAG_ENTITY_NAMED;
        }
        return OBJ_FLAG_PRESENT;
    }

    static Map<String, Integer> buildObjFlags(Set<DummyKey> keys) {
        if (keys.isEmpty()) return Map.of();
        Map<String, Integer> map = new HashMap<>(Math.max(4, keys.size()));
        for (DummyKey k : keys) {
            int f = dummyKeyFlag(k);
            map.merge(k.objective(), f, (a, b) -> a | b);
        }
        return map;
    }

    static boolean indexedSetAliasesKey(
            Set<DummyKey> set,
            Map<String, Integer> objFlags,
            DummyKey key,
            boolean crossEntity
    ) {
        if (set == null || set.isEmpty() || objFlags == null) return false;
        Integer fObj = objFlags.get(key.objective());
        if (fObj == null) return false;
        int flags = fObj;
        String tag = key.holderTag();
        if ((flags & OBJ_FLAG_ANY) != 0 || DummyKey.ANY_HOLDER.equals(tag)) return true;
        if (DummyKey.SELF_MARKER.equals(tag)) {
            if (!crossEntity && (flags & OBJ_FLAG_SELF) != 0) return true;
            return (flags & OBJ_FLAG_ENTITY_NAMED) != 0;
        }
        if (set.contains(key)) return true;
        return (flags & OBJ_FLAG_SELF) != 0
                && tag.startsWith("N:")
                && ScoreHolder.mayAliasEntity(tag.substring(2));
    }

    public static ScoreEffect readSlot(ScoreSlot slot) {
        return readSlot(slot, null);
    }

    public static ScoreEffect readSlot(ScoreSlot slot, IrPack pack) {
        if (slot.hasDynamicObjective()) {
            return READ_ALL;
        }
        if (slot.isDummy(pack)) {
            return new ScoreEffect(Set.of(DummyKey.fromSlot(slot)), Set.of(), false, false, Set.of(), Set.of(), false, false);
        }
        return new ScoreEffect(Set.of(), Set.of(), false, false, Set.of(slot.objective()), Set.of(), false, false);
    }

    public static ScoreEffect writeSlot(ScoreSlot slot) {
        return writeSlot(slot, null);
    }

    public static ScoreEffect writeSlot(ScoreSlot slot, IrPack pack) {
        if (slot.hasDynamicObjective()) {
            return ALL;
        }
        if (slot.isDummy(pack)) {
            return new ScoreEffect(Set.of(), Set.of(DummyKey.fromSlot(slot)), false, false, Set.of(), Set.of(), false, false);
        }
        return new ScoreEffect(Set.of(), Set.of(), false, false, Set.of(), Set.of(slot.objective()), false, false);
    }

    public static ScoreEffect readObjectiveWildcard(String objective) {
        return new ScoreEffect(
                Set.of(new DummyKey(DummyKey.ANY_HOLDER, objective)), Set.of(),
                false, false, Set.of(objective), Set.of(), false, false);
    }

    public ScoreEffect merge(ScoreEffect other) {
        if (this == NONE) return other;
        if (other == NONE) return this;
        if (this == ALL || other == ALL) return ALL;
        Set<DummyKey> dr = new LinkedHashSet<>(this.dummyReads);
        dr.addAll(other.dummyReads);
        Set<DummyKey> dw = new LinkedHashSet<>(this.dummyWrites);
        dw.addAll(other.dummyWrites);
        Set<String> cr = new LinkedHashSet<>(this.criterionReads);
        cr.addAll(other.criterionReads);
        Set<String> cw = new LinkedHashSet<>(this.criterionWrites);
        cw.addAll(other.criterionWrites);
        return new ScoreEffect(
                dr, dw,
                this.dummyReadAll || other.dummyReadAll,
                this.dummyWriteAll || other.dummyWriteAll,
                cr, cw,
                this.criterionReadAll || other.criterionReadAll,
                this.criterionWriteAll || other.criterionWriteAll
        );
    }

    public boolean conflictsWith(ScoreEffect other) {
        return conflicts(other, false);
    }

    public boolean conflictsCrossEntity(ScoreEffect other) {
        return conflicts(other, true);
    }

    private boolean conflicts(ScoreEffect other, boolean crossEntity) {
        if (this == NONE || other == NONE) return false;
        // Dummy domain
        if ((this.dummyWriteAll && (other.dummyReadAll || other.dummyWriteAll || !other.dummyReads.isEmpty() || !other.dummyWrites.isEmpty()))
                || (other.dummyWriteAll && (this.dummyReadAll || this.dummyWriteAll || !this.dummyReads.isEmpty() || !this.dummyWrites.isEmpty()))) {
            return true;
        }
        if (anyDummyAlias(this.dummyWrites, this, true, other.dummyReads, other, false, crossEntity)
                || anyDummyAlias(this.dummyWrites, this, true, other.dummyWrites, other, true, crossEntity)
                || anyDummyAlias(other.dummyWrites, other, true, this.dummyReads, this, false, crossEntity)) {
            return true;
        }
        // Criterion domain
        if ((this.criterionWriteAll && (other.criterionReadAll || other.criterionWriteAll || !other.criterionReads.isEmpty() || !other.criterionWrites.isEmpty()))
                || (other.criterionWriteAll && (this.criterionReadAll || this.criterionWriteAll || !this.criterionReads.isEmpty() || !this.criterionWrites.isEmpty()))) {
            return true;
        }
        return !Collections.disjoint(this.criterionWrites, other.criterionReads)
                || !Collections.disjoint(this.criterionWrites, other.criterionWrites)
                || !Collections.disjoint(other.criterionWrites, this.criterionReads);
    }

    private static boolean anyDummyAlias(
            Set<DummyKey> a, ScoreEffect ownerA, boolean aIsWrite,
            Set<DummyKey> b, ScoreEffect ownerB, boolean bIsWrite,
            boolean crossEntity
    ) {
        int sizeA = a.size();
        int sizeB = b.size();
        if (sizeA == 0 || sizeB == 0) return false;
        // Fast path for tiny sets: avoid map creation overhead
        if ((long) sizeA * sizeB <= 16L) {
            for (DummyKey ka : a) {
                for (DummyKey kb : b) {
                    if (crossEntity ? ka.aliasesCrossEntity(kb) : ka.aliases(kb)) {
                        return true;
                    }
                }
            }
            return false;
        }
        // O(min(|A|, |B|)): iterate smaller set, probe cached per-objective flag index on larger set!
        // Both aliases() and aliasesCrossEntity() are symmetric.
        Set<DummyKey> small;
        Set<DummyKey> large;
        Map<String, Integer> largeObjFlags;
        if (sizeA <= sizeB) {
            small = a;
            large = b;
            largeObjFlags = bIsWrite ? ownerB.dummyWriteObjFlags() : ownerB.dummyReadObjFlags();
        } else {
            small = b;
            large = a;
            largeObjFlags = aIsWrite ? ownerA.dummyWriteObjFlags() : ownerA.dummyReadObjFlags();
        }
        for (DummyKey ks : small) {
            if (indexedSetAliasesKey(large, largeObjFlags, ks, crossEntity)) {
                return true;
            }
        }
        return false;
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof ScoreEffect that)) return false;
        return dummyReadAll == that.dummyReadAll && dummyWriteAll == that.dummyWriteAll
                && criterionReadAll == that.criterionReadAll && criterionWriteAll == that.criterionWriteAll
                && Objects.equals(dummyReads, that.dummyReads)
                && Objects.equals(dummyWrites, that.dummyWrites)
                && Objects.equals(criterionReads, that.criterionReads)
                && Objects.equals(criterionWrites, that.criterionWrites);
    }

    @Override
    public int hashCode() {
        return Objects.hash(dummyReads, dummyWrites, dummyReadAll, dummyWriteAll,
                criterionReads, criterionWrites, criterionReadAll, criterionWriteAll);
    }
}
