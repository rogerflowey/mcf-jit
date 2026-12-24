package com.mcfjit.ir.model;

import java.util.List;
import java.util.Map;

/**
 * Pure-Java, MC-version-independent ABI specs, bitmasks, and result types for Orthogonal IR v2
 * predicate lowering (shared across {@code :mcf-ir}, {@code :mcf-brigadier-frontend},
 * {@code :mcf-jit-codegen}, and Minecraft runtime adapters).
 */
public final class PredicateSpecs {

    /** Maximum recursive {@code minecraft:reference} nesting depth before falling back to runtime ref eval. */
    public static final int MAX_REF_DEPTH = 16;

    /** Maximum AST nodes expanded per root predicate to bound bytecode size on diamond reference DAGs. */
    public static final int MAX_EXPANDED_NODES = 512;

    /** Maximum recursive condition nesting depth to guarantee stack safety on deeply nested trees. */
    public static final int MAX_NESTING_DEPTH = 64;

    // ---- Packed bitmasks for PRED_ENTITY_FLAGS ----
    public static final int FLAG_ON_GROUND   = 1 << 0;
    public static final int FLAG_ON_FIRE     = 1 << 1;
    public static final int FLAG_SNEAKING    = 1 << 2;
    public static final int FLAG_SPRINTING   = 1 << 3;
    public static final int FLAG_SWIMMING    = 1 << 4;
    public static final int FLAG_FLYING      = 1 << 5;
    public static final int FLAG_BABY        = 1 << 6;
    public static final int FLAG_IN_WATER    = 1 << 7;
    public static final int FLAG_FALL_FLYING = 1 << 8;

    // ---- Packed bitmasks for PRED_PLAYER_GAMEMODE ----
    public static final int GAMEMODE_SURVIVAL  = 1 << 0;
    public static final int GAMEMODE_CREATIVE  = 1 << 1;
    public static final int GAMEMODE_ADVENTURE = 1 << 2;
    public static final int GAMEMODE_SPECTATOR = 1 << 3;
    public static final int GAMEMODE_ALL       = 0xF;

    // ---- Packed bitmasks for PRED_PLAYER_INPUT (MC 1.21.2+ InputPredicate) ----
    public static final int INPUT_FORWARD  = 1 << 0;
    public static final int INPUT_BACKWARD = 1 << 1;
    public static final int INPUT_LEFT     = 1 << 2;
    public static final int INPUT_RIGHT    = 1 << 3;
    public static final int INPUT_JUMP     = 1 << 4;
    public static final int INPUT_SNEAK    = 1 << 5;
    public static final int INPUT_SPRINT   = 1 << 6;

    private PredicateSpecs() {}

    /** Execution context in which the lowered predicate will run. */
    public enum ContextMode {
        /**
         * {@code execute if/unless predicate} or {@code @e[predicate=...]}:
         * {@code ORIGIN} is always present; only {@code "this"} entity target exists so non-{@code "this"}
         * targets ({@code "attacker"}, {@code "direct_attacker"}, {@code "attacking_player"}, ...)
         * statically fold to {@link Expr#FALSE}.
         */
        COMMAND,
        /**
         * Standalone {@code LootContext} (e.g. {@code PredicateFastPathSpi} for advancements / loot tables):
         * non-{@code "this"} targets and missing {@code ORIGIN} are preserved conservatively via fallback metadata.
         */
        LOOT_CONTEXT
    }

    /** Result of lowering a predicate JSON/SNBT document into an IR v2 boolean {@link Expr}. */
    public record LowerResult(
            Expr expr,
            int nativeLeafCount,
            int fallbackLeafCount,
            boolean usesRng,
            boolean usesOrigin,
            boolean usesThisEntity,
            boolean usesNonThisEntity
    ) {
        public boolean fullyNative() {
            return fallbackLeafCount == 0;
        }
    }

    /** Pure-Java descriptor for multi-block / state-filtered {@code LocationPredicate.block} checks. */
    public record BlockSetSpec(
            List<String> blockIds,
            List<String> blockTags,
            Map<String, String> exactStateProps
    ) {
        public BlockSetSpec {
            blockIds = List.copyOf(blockIds == null ? List.of() : blockIds);
            blockTags = List.copyOf(blockTags == null ? List.of() : blockTags);
            exactStateProps = Map.copyOf(exactStateProps == null ? Map.of() : exactStateProps);
        }
    }

    /** Pure-Java descriptor for {@code LocationPredicate.fluid} ({@code FluidPredicate}) checks. */
    public record FluidSetSpec(
            List<String> fluidIds,
            List<String> fluidTags,
            Map<String, String> exactStateProps
    ) {
        public FluidSetSpec {
            fluidIds = List.copyOf(fluidIds == null ? List.of() : fluidIds);
            fluidTags = List.copyOf(fluidTags == null ? List.of() : fluidTags);
            exactStateProps = Map.copyOf(exactStateProps == null ? Map.of() : exactStateProps);
        }
    }

    /** Pure-Java descriptor for {@code EntityTypePredicate} (single type, {@code #tag}, or type list). */
    public record EntityTypeSpec(
            List<String> entityTypes,
            List<String> entityTypeTags
    ) {
        public EntityTypeSpec {
            entityTypes = List.copyOf(entityTypes == null ? List.of() : entityTypes);
            entityTypeTags = List.copyOf(entityTypeTags == null ? List.of() : entityTypeTags);
        }
    }

    /** Pure-Java descriptor for {@code LocationPredicate.biomes} (enables unambiguous link-time embedding). */
    public record BiomeSetSpec(List<String> biomes) {
        public BiomeSetSpec {
            biomes = List.copyOf(biomes == null ? List.of() : biomes);
        }
    }

    /** Pure-Java descriptor for simple {@code entity_properties.effects} presence checks (enables link-time embedding). */
    public record EffectListSpec(List<String> effectIds) {
        public EffectListSpec {
            effectIds = List.copyOf(effectIds == null ? List.of() : effectIds);
        }
    }

    /** Pure-Java descriptor for {@code entity_properties.nbt} SNBT checks (enables link-time predicate compilation into {@code classData}). */
    public record EntityNbtSpec(String snbt) {
        public EntityNbtSpec {
            snbt = snbt == null ? "" : snbt;
        }
    }

    /**
     * Pure-Java descriptor for {@code DistancePredicate} using primitive {@code double} fields
     * ({@link Double#NaN} represents an unbounded side) with exact Vanilla MC float-cast matching.
     */
    public record DistanceSpec(
            double minX, double maxX,
            double minY, double maxY,
            double minZ, double maxZ,
            double minHorizSq, double maxHorizSq,
            double minAbsSq, double maxAbsSq
    ) {
        /** Exact parity with Vanilla {@code DistancePredicate.matches(double, double, double, double, double, double)}. */
        public boolean matches(double ox, double oy, double oz, double ex, double ey, double ez) {
            float dx = (float) (ox - ex);
            float dy = (float) (oy - ey);
            float dz = (float) (oz - ez);
            double ax = Math.abs(dx);
            if (!Double.isNaN(minX) && ax < minX) return false;
            if (!Double.isNaN(maxX) && ax > maxX) return false;
            double ay = Math.abs(dy);
            if (!Double.isNaN(minY) && ay < minY) return false;
            if (!Double.isNaN(maxY) && ay > maxY) return false;
            double az = Math.abs(dz);
            if (!Double.isNaN(minZ) && az < minZ) return false;
            if (!Double.isNaN(maxZ) && az > maxZ) return false;
            if (!Double.isNaN(minHorizSq) || !Double.isNaN(maxHorizSq)) {
                double hSq = (double) (dx * dx + dz * dz);
                if (!Double.isNaN(minHorizSq) && hSq < minHorizSq) return false;
                if (!Double.isNaN(maxHorizSq) && hSq > maxHorizSq) return false;
            }
            if (!Double.isNaN(minAbsSq) || !Double.isNaN(maxAbsSq)) {
                double aSq = (double) (dx * dx + dy * dy + dz * dz);
                if (!Double.isNaN(minAbsSq) && aSq < minAbsSq) return false;
                if (!Double.isNaN(maxAbsSq) && aSq > maxAbsSq) return false;
            }
            return true;
        }
    }

    public static int gameModeBit(String mode) {
        return switch (mode) {
            case "survival" -> GAMEMODE_SURVIVAL;
            case "creative" -> GAMEMODE_CREATIVE;
            case "adventure" -> GAMEMODE_ADVENTURE;
            case "spectator" -> GAMEMODE_SPECTATOR;
            default -> 0;
        };
    }

    public static int inputBitForName(String name) {
        return switch (name) {
            case "forward" -> INPUT_FORWARD;
            case "backward" -> INPUT_BACKWARD;
            case "left" -> INPUT_LEFT;
            case "right" -> INPUT_RIGHT;
            case "jump" -> INPUT_JUMP;
            case "sneak" -> INPUT_SNEAK;
            case "sprint" -> INPUT_SPRINT;
            default -> 0;
        };
    }

    public static int flagBitForName(String name) {
        return switch (name) {
            case "is_on_ground" -> FLAG_ON_GROUND;
            case "is_on_fire" -> FLAG_ON_FIRE;
            case "is_sneaking" -> FLAG_SNEAKING;
            case "is_sprinting" -> FLAG_SPRINTING;
            case "is_swimming" -> FLAG_SWIMMING;
            case "is_flying" -> FLAG_FLYING;
            case "is_baby" -> FLAG_BABY;
            case "is_in_water" -> FLAG_IN_WATER;
            case "is_fall_flying" -> FLAG_FALL_FLYING;
            default -> 0;
        };
    }
}
