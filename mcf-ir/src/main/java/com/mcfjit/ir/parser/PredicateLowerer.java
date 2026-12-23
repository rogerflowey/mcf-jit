package com.mcfjit.ir.parser;

import com.mcfjit.ir.model.*;
import com.mcfjit.ir.model.PredicateSpecs.*;
import com.mcfjit.ir.predicate.PredJsonNode;
import com.mcfjit.ir.predicate.PredicateTreeLowerer;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;

/**
 * Thin facade over the unified {@link PredicateTreeLowerer} (single source of truth in
 * {@code com.mcfjit.ir.predicate}) for pure-Java {@code String} JSON and inline SNBT predicates
 * parsed via {@link JsonSnbtCodec}.
 */
public final class PredicateLowerer {

    public static final int MAX_REF_DEPTH = PredicateSpecs.MAX_REF_DEPTH;
    public static final int MAX_EXPANDED_NODES = PredicateSpecs.MAX_EXPANDED_NODES;
    public static final int MAX_NESTING_DEPTH = PredicateSpecs.MAX_NESTING_DEPTH;

    public static final int FLAG_ON_GROUND   = PredicateSpecs.FLAG_ON_GROUND;
    public static final int FLAG_ON_FIRE     = PredicateSpecs.FLAG_ON_FIRE;
    public static final int FLAG_SNEAKING    = PredicateSpecs.FLAG_SNEAKING;
    public static final int FLAG_SPRINTING   = PredicateSpecs.FLAG_SPRINTING;
    public static final int FLAG_SWIMMING    = PredicateSpecs.FLAG_SWIMMING;
    public static final int FLAG_FLYING      = PredicateSpecs.FLAG_FLYING;
    public static final int FLAG_BABY        = PredicateSpecs.FLAG_BABY;
    public static final int FLAG_IN_WATER    = PredicateSpecs.FLAG_IN_WATER;
    public static final int FLAG_FALL_FLYING = PredicateSpecs.FLAG_FALL_FLYING;

    public static final int GAMEMODE_SURVIVAL  = PredicateSpecs.GAMEMODE_SURVIVAL;
    public static final int GAMEMODE_CREATIVE  = PredicateSpecs.GAMEMODE_CREATIVE;
    public static final int GAMEMODE_ADVENTURE = PredicateSpecs.GAMEMODE_ADVENTURE;
    public static final int GAMEMODE_SPECTATOR = PredicateSpecs.GAMEMODE_SPECTATOR;
    public static final int GAMEMODE_ALL       = PredicateSpecs.GAMEMODE_ALL;

    public static final int INPUT_FORWARD  = PredicateSpecs.INPUT_FORWARD;
    public static final int INPUT_BACKWARD = PredicateSpecs.INPUT_BACKWARD;
    public static final int INPUT_LEFT     = PredicateSpecs.INPUT_LEFT;
    public static final int INPUT_RIGHT    = PredicateSpecs.INPUT_RIGHT;
    public static final int INPUT_JUMP     = PredicateSpecs.INPUT_JUMP;
    public static final int INPUT_SNEAK    = PredicateSpecs.INPUT_SNEAK;
    public static final int INPUT_SPRINT   = PredicateSpecs.INPUT_SPRINT;

    private PredicateLowerer() {}

    public static LowerResult lowerNamed(
            ResourceId predId,
            Function<String, String> jsonResolver,
            Map<String, ObjectiveKind> objectiveKinds,
            ContextMode mode
    ) {
        Objects.requireNonNull(predId, "predId");
        Function<ResourceId, PredicateTreeLowerer.ResolvedTree> resolver = (jsonResolver == null) ? null : id -> {
            String raw = jsonResolver.apply(id.toString());
            if (raw == null || raw.isBlank()) return null;
            try {
                return PredicateTreeLowerer.ResolvedTree.of(PredJsonNode.ofJavaTree(JsonSnbtCodec.parseJsonOrSnbt(raw)));
            } catch (RuntimeException ex) {
                return null;
            }
        };
        PredicateTreeLowerer.Options opts = new PredicateTreeLowerer.Options(
                resolver, objectiveKinds, mode, null, null, null);
        return PredicateTreeLowerer.DEFAULT.lowerNamed(predId, opts);
    }

    public static LowerResult lowerInline(
            String rawJsonOrSnbt,
            Function<String, String> jsonResolver,
            Map<String, ObjectiveKind> objectiveKinds,
            ContextMode mode
    ) {
        Objects.requireNonNull(rawJsonOrSnbt, "rawJsonOrSnbt");
        Object parsed;
        try {
            parsed = JsonSnbtCodec.parseJsonOrSnbt(rawJsonOrSnbt);
        } catch (RuntimeException ex) {
            return new LowerResult(
                    new Expr.Query(OpRegistry.PREDICATE_EVAL_INLINE, List.of(Expr.Const.ofString(rawJsonOrSnbt))),
                    0, 1, false, true, true, false);
        }
        Function<ResourceId, PredicateTreeLowerer.ResolvedTree> resolver = (jsonResolver == null) ? null : id -> {
            String raw = jsonResolver.apply(id.toString());
            if (raw == null || raw.isBlank()) return null;
            try {
                return PredicateTreeLowerer.ResolvedTree.of(PredJsonNode.ofJavaTree(JsonSnbtCodec.parseJsonOrSnbt(raw)));
            } catch (RuntimeException ex) {
                return null;
            }
        };
        PredicateTreeLowerer.Options opts = new PredicateTreeLowerer.Options(
                resolver, objectiveKinds, mode, null, null, rawJsonOrSnbt);
        return PredicateTreeLowerer.DEFAULT.lower(PredJsonNode.ofJavaTree(parsed), null, null, opts);
    }

    public static LowerResult lowerInline(String rawJsonOrSnbt) {
        return lowerInline(rawJsonOrSnbt, null, Map.of(), ContextMode.COMMAND);
    }

    public static LowerResult lowerNamed(ResourceId predId, Map<String, String> predicateJsons) {
        return lowerNamed(predId, predicateJsons == null ? null : predicateJsons::get, Map.of(), ContextMode.COMMAND);
    }

    public static int gameModeBit(String mode) {
        return PredicateSpecs.gameModeBit(mode);
    }

    public static int inputBitForName(String name) {
        return PredicateSpecs.inputBitForName(name);
    }

    public static int flagBitForName(String name) {
        return PredicateSpecs.flagBitForName(name);
    }

    public static Object parseJsonOrSnbt(String input) {
        return JsonSnbtCodec.parseJsonOrSnbt(input);
    }

    public static String toJsonString(Object node) {
        return JsonSnbtCodec.toJsonString(node);
    }
}
