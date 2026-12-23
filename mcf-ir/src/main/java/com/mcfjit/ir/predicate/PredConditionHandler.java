package com.mcfjit.ir.predicate;

import com.mcfjit.ir.model.Expr;
import com.mcfjit.ir.model.PredicateSpecs;
import com.mcfjit.ir.model.ResourceId;

import java.util.List;
import java.util.Set;

/**
 * Pure-Java per-condition-ID handler registered in {@link PredicateTreeLowerer}.
 */
@FunctionalInterface
public interface PredConditionHandler {

    Expr lower(PredJsonNode conditionObj, LoweringContext ctx);

    interface LoweringContext {

        PredicateSpecs.ContextMode mode();

        boolean isDummyObjective(String objective);

        default boolean exactIntSchema() {
            return false;
        }

        void markNativeLeaf();
        void markUsesRng();
        void markUsesOrigin();
        void markUsesThisEntity();
        void markUsesNonThisEntity();

        Expr lowerChild(PredJsonNode element);

        Expr lowerReference(String refName, PredJsonNode rawNode);

        Expr lowerTermList(List<PredJsonNode> terms, boolean isAnd, PredJsonNode wholeNode);

        Expr fallbackCondition(PredJsonNode node);

        Expr fallbackNamedRef(ResourceId predId);

        static boolean hasOnlyAllowedKeys(PredJsonNode obj, Set<String> allowedKeys) {
            for (String k : obj.keySet()) {
                if (!allowedKeys.contains(k)) {
                    return false;
                }
            }
            return true;
        }

        static String normalizeId(String raw) {
            int colon = raw.indexOf(':');
            return colon >= 0 ? raw : ("minecraft:" + raw);
        }

        static String normalizeIdOrTag(String raw) {
            if (raw.startsWith("#")) {
                return "#" + normalizeId(raw.substring(1));
            }
            return normalizeId(raw);
        }
    }
}
