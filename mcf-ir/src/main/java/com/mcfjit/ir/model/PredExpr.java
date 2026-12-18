package com.mcfjit.ir.model;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Inlineable datapack predicate IR (lifted from {@code data/<ns>/predicate/*.json}).
 */
public sealed interface PredExpr permits
        PredExpr.EntityProps,
        PredExpr.RandomChance,
        PredExpr.AllOf,
        PredExpr.AnyOf,
        PredExpr.Inverted,
        PredExpr.ValueCheck,
        PredExpr.OpaquePredicate {

    record EntityProps(
            String entityType,
            Set<String> requiredTags,
            Set<String> excludedTags,
            Map<String, ScoreRange> scores,
            Boolean onGround,
            Boolean sneaking
    ) implements PredExpr {
        public EntityProps {
            requiredTags = Set.copyOf(requiredTags == null ? Set.of() : requiredTags);
            excludedTags = Set.copyOf(excludedTags == null ? Set.of() : excludedTags);
            scores = Map.copyOf(scores == null ? Map.of() : scores);
        }
    }

    record RandomChance(double probability) implements PredExpr {}

    record AllOf(List<PredExpr> terms) implements PredExpr {
        public AllOf { terms = List.copyOf(Objects.requireNonNull(terms)); }
    }

    record AnyOf(List<PredExpr> terms) implements PredExpr {
        public AnyOf { terms = List.copyOf(Objects.requireNonNull(terms)); }
    }

    record Inverted(PredExpr term) implements PredExpr {
        public Inverted { Objects.requireNonNull(term); }
    }

    record ValueCheck(ScoreSlot slot, ScoreRange range) implements PredExpr {
        public ValueCheck {
            Objects.requireNonNull(slot);
            Objects.requireNonNull(range);
        }
    }

    record OpaquePredicate(ResourceId id, int constId) implements PredExpr {
        public OpaquePredicate { Objects.requireNonNull(id); }
    }
}
