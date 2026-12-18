package com.mcfjit.ir.model;

import java.util.List;
import java.util.Objects;

/**
 * Boolean/count condition expressions used in {@code GuardScope} and {@code TailLoop}.
 */
public sealed interface CondExpr permits
        CondExpr.ScoreCompare,
        CondExpr.ScoreMatches,
        CondExpr.EntityExists,
        CondExpr.BlockMatches,
        CondExpr.StorageExists,
        CondExpr.EntityDataExists,
        CondExpr.PredicateRef,
        CondExpr.ItemsMatch,
        CondExpr.Loaded,
        CondExpr.InDimension,
        CondExpr.And,
        CondExpr.Or,
        CondExpr.Not,
        CondExpr.AlwaysTrue,
        CondExpr.AlwaysFalse {

    AlwaysTrue ALWAYS_TRUE = new AlwaysTrue();
    AlwaysFalse ALWAYS_FALSE = new AlwaysFalse();

    record ScoreCompare(ScoreSlot lhs, CompareOp op, ScoreSlot rhs) implements CondExpr {
        public ScoreCompare {
            Objects.requireNonNull(lhs, "lhs");
            Objects.requireNonNull(op, "op");
            Objects.requireNonNull(rhs, "rhs");
        }
    }

    record ScoreMatches(ScoreSlot slot, ScoreRange range) implements CondExpr {
        public ScoreMatches {
            Objects.requireNonNull(slot, "slot");
            Objects.requireNonNull(range, "range");
        }
    }

    record EntityExists(SelectorPlan selector) implements CondExpr {
        public EntityExists { Objects.requireNonNull(selector, "selector"); }
    }

    record BlockMatches(CoordExpr pos, BlockMatcher matcher) implements CondExpr {
        public BlockMatches {
            Objects.requireNonNull(pos, "pos");
            Objects.requireNonNull(matcher, "matcher");
        }
    }

    record StorageExists(ResourceId ns, CompiledPath path) implements CondExpr {
        public StorageExists {
            Objects.requireNonNull(ns, "ns");
            Objects.requireNonNull(path, "path");
        }
    }

    record EntityDataExists(EntityRef target, CompiledPath path) implements CondExpr {
        public EntityDataExists {
            Objects.requireNonNull(target, "target");
            Objects.requireNonNull(path, "path");
        }
    }

    record PredicateRef(ResourceId predicateId) implements CondExpr {
        public PredicateRef { Objects.requireNonNull(predicateId, "predicateId"); }
    }

    /**
     * {@code execute if/unless items <entity|block> <target> <slot> <itemPredicate>}.
     */
    record ItemsMatch(
            boolean isBlock,
            EntityRef entityTarget,
            CoordExpr blockPos,
            String slotSpec,
            String itemPredicate
    ) implements CondExpr {
        public ItemsMatch {
            Objects.requireNonNull(slotSpec, "slotSpec");
            Objects.requireNonNull(itemPredicate, "itemPredicate");
        }
    }

    /** {@code execute if/unless loaded <x> <y> <z>}. */
    record Loaded(CoordExpr pos) implements CondExpr {
        public Loaded { Objects.requireNonNull(pos, "pos"); }
    }

    /** {@code execute if/unless dimension <dim>}. */
    record InDimension(ResourceId dimension) implements CondExpr {
        public InDimension { Objects.requireNonNull(dimension, "dimension"); }
    }

    record And(List<CondExpr> terms) implements CondExpr {
        public And { terms = List.copyOf(Objects.requireNonNull(terms, "terms")); }
    }

    record Or(List<CondExpr> terms) implements CondExpr {
        public Or { terms = List.copyOf(Objects.requireNonNull(terms, "terms")); }
    }

    record Not(CondExpr inner) implements CondExpr {
        public Not { Objects.requireNonNull(inner, "inner"); }
    }

    record AlwaysTrue() implements CondExpr {}
    record AlwaysFalse() implements CondExpr {}

    static CondExpr and(CondExpr a, CondExpr b) {
        if (a instanceof AlwaysTrue) return b;
        if (b instanceof AlwaysTrue) return a;
        if (a instanceof AlwaysFalse || b instanceof AlwaysFalse) return ALWAYS_FALSE;
        java.util.ArrayList<CondExpr> list = new java.util.ArrayList<>();
        if (a instanceof And andA) list.addAll(andA.terms()); else list.add(a);
        if (b instanceof And andB) list.addAll(andB.terms()); else list.add(b);
        return new And(list);
    }

    static CondExpr negate(CondExpr c) {
        if (c instanceof AlwaysTrue) return ALWAYS_FALSE;
        if (c instanceof AlwaysFalse) return ALWAYS_TRUE;
        if (c instanceof Not n) return n.inner();
        return new Not(c);
    }
}
