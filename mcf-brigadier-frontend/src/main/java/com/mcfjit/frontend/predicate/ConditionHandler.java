package com.mcfjit.frontend.predicate;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.mcfjit.ir.model.Expr;
import com.mcfjit.ir.model.ResourceId;
import com.mcfjit.ir.parser.PredicateLowerer;

import java.util.List;
import java.util.Set;

/**
 * Modular per-condition-ID handler registered in {@link JsonPredicateLowerer} (ADR-8).
 * <p>
 * Each handler is responsible for validating all top-level keys of {@code conditionObj}
 * (failing closed via {@link LoweringContext#fallbackCondition(JsonElement)} on any unknown key)
 * and returning an Orthogonal IR v2 boolean {@link Expr}.
 */
@FunctionalInterface
public interface ConditionHandler {

    /**
     * Lowers a single JSON predicate condition object into an IR v2 boolean {@link Expr}.
     *
     * @param conditionObj top-level JSON object for this condition
     * @param ctx          mutable lowering context providing recursive descent, metadata tracking,
     *                     and compile-time residual fallback decoding
     * @return lowered boolean {@link Expr} (never {@code null})
     */
    Expr lower(JsonObject conditionObj, LoweringContext ctx);

    /**
     * Lowering context passed to each {@link ConditionHandler}.
     */
    interface LoweringContext {

        PredicateLowerer.ContextMode mode();

        boolean isDummyObjective(String objective);

        /**
         * Returns {@code true} when lowering MC 26.3+ {@code "type"}-keyed predicates whose integer
         * range predicates and int providers use exact 32-bit integer arithmetic (no {@code float}
         * rounding).
         */
        default boolean exactIntSchema() {
            return false;
        }

        void markNativeLeaf();
        void markUsesRng();
        void markUsesOrigin();
        void markUsesThisEntity();
        void markUsesNonThisEntity();

        /** Recursively lowers a nested condition element (object, array shorthand, or string ref). */
        Expr lowerChild(JsonElement element);

        /** Lowers a named {@code minecraft:reference} target with cycle/depth/budget guards. */
        Expr lowerReference(String refName, JsonElement rawNode);

        /** Lowers an {@code all_of} ({@code isAnd=true}) or {@code any_of} ({@code isAnd=false}) term list. */
        Expr lowerTermList(List<JsonElement> terms, boolean isAnd, JsonElement wholeNode);

        /**
         * Fails closed for {@code node}:
         * <ul>
         *   <li>If {@code node} is the root element and an original live {@code LootItemCondition} was
         *       supplied, preserves that exact object in {@code FrontendOps.PRED_RESIDUAL_COND} (zero reparse).</li>
         *   <li>If {@code node} is a residual sub-predicate and a compile-time residual decoder was supplied,
         *       decodes it ONCE at compile time into {@code FrontendOps.PRED_RESIDUAL_COND}.</li>
         *   <li>Otherwise falls back cleanly to {@code OpRegistry.PREDICATE_EVAL_REF} or
         *       {@code OpRegistry.PREDICATE_EVAL_INLINE}.</li>
         * </ul>
         */
        Expr fallbackCondition(JsonElement node);

        /** Fails closed for a named predicate reference ID via {@code OpRegistry.PREDICATE_EVAL_REF}. */
        Expr fallbackNamedRef(ResourceId predId);

        /** Strict top-level key guard: returns {@code true} iff every key of {@code obj} is in {@code allowedKeys}. */
        static boolean hasOnlyAllowedKeys(JsonObject obj, Set<String> allowedKeys) {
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
