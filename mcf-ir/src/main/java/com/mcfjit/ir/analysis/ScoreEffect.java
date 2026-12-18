package com.mcfjit.ir.analysis;

import com.mcfjit.ir.model.ScoreHolder;
import com.mcfjit.ir.model.ScoreSlot;

import java.util.Collections;
import java.util.LinkedHashSet;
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
            return this.holderTag.equals(other.holderTag);
        }

        /**
         * Returns true if two keys can alias across DIFFERENT entities {@code e1 != e2}
         * in a {@code ForkScope} loop fusion check.
         * {@code @s} on {@code e1} and {@code @s} on {@code e2} are disjoint!
         */
        public boolean aliasesCrossEntity(DummyKey other) {
            if (!this.objective.equals(other.objective)) return false;
            if (this.holderTag.equals(SELF_MARKER) && other.holderTag.equals(SELF_MARKER)) {
                return false;
            }
            if (this.holderTag.equals(ANY_HOLDER) || other.holderTag.equals(ANY_HOLDER)) return true;
            return this.holderTag.equals(other.holderTag);
        }
    }

    public static final ScoreEffect NONE = new ScoreEffect(
            Set.of(), Set.of(), false, false, Set.of(), Set.of(), false, false);

    public static final ScoreEffect ALL = new ScoreEffect(
            Set.of(), Set.of(), true, true, Set.of(), Set.of(), true, true);

    private final Set<DummyKey> dummyReads;
    private final Set<DummyKey> dummyWrites;
    private final boolean dummyReadAll;
    private final boolean dummyWriteAll;
    private final Set<String> criterionReads;
    private final Set<String> criterionWrites;
    private final boolean criterionReadAll;
    private final boolean criterionWriteAll;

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
        for (DummyKey k : dummyWrites) {
            if (k.objective().equals(objective)) return true;
        }
        return false;
    }

    public static ScoreEffect readSlot(ScoreSlot slot) {
        if (slot.isDummy()) {
            return new ScoreEffect(Set.of(DummyKey.fromSlot(slot)), Set.of(), false, false, Set.of(), Set.of(), false, false);
        }
        return new ScoreEffect(Set.of(), Set.of(), false, false, Set.of(slot.objective()), Set.of(), false, false);
    }

    public static ScoreEffect writeSlot(ScoreSlot slot) {
        if (slot.isDummy()) {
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
        if (anyDummyAlias(this.dummyWrites, other.dummyReads, crossEntity)
                || anyDummyAlias(this.dummyWrites, other.dummyWrites, crossEntity)
                || anyDummyAlias(other.dummyWrites, this.dummyReads, crossEntity)) {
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

    private static boolean anyDummyAlias(Set<DummyKey> a, Set<DummyKey> b, boolean crossEntity) {
        for (DummyKey ka : a) {
            for (DummyKey kb : b) {
                if (crossEntity ? ka.aliasesCrossEntity(kb) : ka.aliases(kb)) {
                    return true;
                }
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
