package com.mcfjit.frontend;

import com.google.gson.JsonElement;
import com.mcfjit.ir.model.AnchorKind;
import com.mcfjit.ir.model.BlockMatcher;
import com.mcfjit.ir.model.CompiledPath;
import com.mcfjit.ir.model.CoordExpr;
import com.mcfjit.ir.model.DoubleRange;
import com.mcfjit.ir.model.NbtValue;
import com.mcfjit.ir.model.ResourceId;
import com.mcfjit.ir.model.RotExpr;
import com.mcfjit.ir.model.ScoreArithKind;
import com.mcfjit.ir.model.ScoreHolder;
import com.mcfjit.ir.model.ScoreRange;
import com.mcfjit.ir.model.SelectorPlan;
import com.mojang.brigadier.arguments.ArgumentType;

import java.util.Objects;

/**
 * MC-version-independent Service Provider Interface (SPI) bridging Vanilla/Brigadier parsed
 * command arguments and NBT tags to `:mcf-ir` domain types without importing {@code net.minecraft.*}
 * (ADR-1 &amp; ADR-2).
 * <p>
 * Each Minecraft version adapter (e.g. MC 1.21.x, MC 26.x+) supplies a thin implementation of
 * this interface (~20 methods). All extractor methods return {@code null} (or {@code -1} for
 * {@code int} unpackers) when a value cannot be unpacked so callers always fail closed cleanly.
 */
public interface McArgUnpacker {

    /**
     * Unpacked predicate payload produced by {@link #unpackPredicateToJson(Object)}.
     *
     * @param namedId           predicate resource ID if referenced by name, or {@code null} for inline predicates
     * @param encodedJson       canonical Gson {@link JsonElement} encoded via Vanilla {@code DIRECT_CODEC + JsonOps},
     *                          or {@code null} if only a named ID was present
     * @param originalCondition the original live Vanilla {@code LootItemCondition} instance (preserved for
     *                          zero-reparse whole-tree fallback!), or {@code null} if unavailable
     */
    record PredicatePayload(
            ResourceId namedId,
            JsonElement encodedJson,
            Object originalCondition
    ) {
        public static PredicatePayload named(ResourceId id) {
            return new PredicatePayload(Objects.requireNonNull(id, "id"), null, null);
        }

        public static PredicatePayload inline(JsonElement encodedJson, Object originalCondition) {
            return new PredicatePayload(null, encodedJson, originalCondition);
        }

        public static PredicatePayload of(ResourceId namedId, JsonElement encodedJson, Object originalCondition) {
            return new PredicatePayload(namedId, encodedJson, originalCondition);
        }
    }

    /**
     * Unpacked resource identifier or {@code #tag} reference (used for function calls,
     * biomes, block tags, etc.).
     */
    record ResourceRef(ResourceId id, boolean isTag) {
        public ResourceRef {
            Objects.requireNonNull(id, "id");
        }

        public String toRawString() {
            return isTag ? ("#" + id) : id.toString();
        }
    }

    // ---- 1. ArgumentType Span Classification ----

    /**
     * Classifies a Brigadier / Minecraft {@link ArgumentType} into an {@link ArgSpanKind}
     * for the Packrat macro frontend. Built-in Brigadier scalar/string types are also
     * handled directly; unknown or modded types should return {@link ArgSpanKind#UNKNOWN}.
     */
    ArgSpanKind classifyArgumentType(ArgumentType<?> type);

    /**
     * Optional hook for MC versions (e.g. MC 26.4+ {@code SerializableArgument.BrigadierWrapper}
     * + {@code BrigadierWrapperArgument}) that wrap built-in Brigadier scalar/string
     * {@link ArgumentType}s ({@code IntegerArgumentType}, {@code DoubleArgumentType},
     * {@code StringArgumentType}, etc.) inside MC-specific wrapper types.
     * <p>
     * Returning the underlying Brigadier {@link ArgumentType} unlocks zero-reparse unboxed
     * Packrat Tier-4 extraction and native IR macro lifting while keeping the original
     * {@code ArgumentType} for fallback parsing.
     */
    default ArgumentType<?> unwrapBrigadierArgumentType(ArgumentType<?> type) {
        return type;
    }

    /**
     * Whether the target Minecraft version allows heterogeneous SNBT lists (MC &gt;= 1.21.5).
     * On MC &lt; 1.21.5 (e.g. 1.21.1 / 1.21.4), Vanilla rejects heterogeneous lists atomically at
     * macro instantiation time, so Tier-4 partial list decomposition must preserve Phase-1 homogeneity.
     */
    default boolean allowsHeterogeneousSnbtLists() {
        return true;
    }

    // ---- 2. Typed Argument Extractors (Brigadier Parsed Object -> :mcf-ir Domain Types) ----

    /** Unpacks Vanilla {@code Coordinates} ({@code WorldCoordinates} / {@code LocalCoordinates}) into {@link CoordExpr}. */
    CoordExpr unpackCoordinates(Object argValue);

    /** Unpacks Vanilla rotation {@code Coordinates} into {@link RotExpr}. */
    RotExpr unpackRotation(Object argValue);

    /** Unpacks Vanilla {@code EntitySelector} into {@link SelectorPlan}. */
    SelectorPlan unpackEntitySelector(Object argValue);

    /**
     * Slice-aware overload passing the exact Brigadier {@code ParsedCommandNode} source slice when
     * available (e.g. Packrat Tier-4 lifting where {@code RawSelectorAccess} Mixin capture is off).
     */
    default SelectorPlan unpackEntitySelector(Object argValue, String rawSlice) {
        return unpackEntitySelector(argValue);
    }

    /** Unpacks Vanilla {@code ScoreHolderArgument.Result} (or single holder) into {@link ScoreHolder}. */
    ScoreHolder unpackScoreHolders(Object argValue);

    /** Slice-aware overload for {@link #unpackScoreHolders(Object)}. */
    default ScoreHolder unpackScoreHolders(Object argValue, String rawSlice) {
        return unpackScoreHolders(argValue);
    }

    /** Unpacks Vanilla {@code MinMaxBounds.Ints} into {@link ScoreRange}. */
    ScoreRange unpackIntRange(Object argValue);

    /** Unpacks Vanilla {@code MinMaxBounds.Doubles} into {@link DoubleRange}, or {@code null} if unsupported. */
    default DoubleRange unpackDoubleRange(Object argValue) {
        if (argValue instanceof DoubleRange dr) return dr;
        return null;
    }

    /** Unpacks Vanilla {@code Tag} / {@code CompoundTag} into {@link NbtValue}. */
    NbtValue unpackNbtTag(Object argValue);

    /** Unpacks Vanilla {@code NbtPathArgument.NbtPath} into {@link CompiledPath}. */
    CompiledPath unpackNbtPath(Object argValue);

    /** Unpacks Vanilla {@code BlockPredicateArgument.Result} or {@code BlockInput} into {@link BlockMatcher}. */
    BlockMatcher unpackBlockMatcher(Object argValue);

    /** Slice-aware overload for {@link #unpackBlockMatcher(Object)}. */
    default BlockMatcher unpackBlockMatcher(Object argValue, String rawSlice) {
        return unpackBlockMatcher(argValue);
    }

    /**
     * Returns {@code true} if {@code argValue} is a pre-parsed Vanilla {@code BlockPredicateArgument.Result}
     * suitable for direct evaluation via {@link com.mcfjit.ir.model.OpRegistry#BLOCK_PREDICATE_EVAL}
     * (e.g. when a block predicate includes block-entity NBT that {@link #unpackBlockMatcher} declines).
     */
    default boolean isBlockPredicate(Object argValue) {
        return false;
    }

    /**
     * Returns {@code true} if {@code type} is a Vanilla {@code BlockPredicateArgument} whose parsed
     * {@code PARSED_VALUE} holes can be evaluated directly via {@link com.mcfjit.ir.model.OpRegistry#BLOCK_PREDICATE_EVAL}.
     */
    default boolean isBlockPredicateArgumentType(ArgumentType<?> type) {
        return false;
    }

    /**
     * Validates and unpacks a slot-range argument (Vanilla {@code SlotRange} on 1.21.x–26.1.2,
     * or {@code SlotSourceArgument.Result/SlotResult} on 26.3+). Returns {@code null} for inline
     * SNBT {@code SlotSource} values that have no classic slot-range name so callers fail closed.
     */
    default String unpackSlotRange(Object argValue, String rawSlice) {
        return (rawSlice == null || rawSlice.isEmpty()) ? null : rawSlice;
    }

    /** Unpacks Vanilla {@code ResourceLocation} / {@code Identifier} / {@code ResourceKey} into {@link ResourceId}. */
    ResourceId unpackResourceId(Object argValue);

    /**
     * Unpacks Vanilla swizzle ({@code EnumSet<Direction.Axis>}) into a {@code StateLoc.ALIGN_*}
     * bitmask, or returns {@code -1} if invalid/unrecognized.
     */
    int unpackSwizzle(Object argValue);

    /** Unpacks Vanilla {@code OperationArgument.Operation} into {@link ScoreArithKind}. */
    ScoreArithKind unpackScoreOp(Object argValue);

    /**
     * Unpacks Vanilla {@code ResourceOrIdArgument.Result} / {@code Holder<LootItemCondition>} /
     * {@code LootItemCondition} into a {@link PredicatePayload} carrying canonical Gson
     * {@link JsonElement} (via {@code DIRECT_CODEC + JsonOps}) AND the original live condition object.
     */
    PredicatePayload unpackPredicateToJson(Object argValue);

    // ---- 3. Direct Runtime Constructors & Tag Accessors (Zero-Parse Parametric Binding) ----

    /** Directly constructs a Vanilla 3D {@code Coordinates} object without stringification or re-parsing. */
    Object makeVec3Coordinates(double x, boolean relX, double y, boolean relY, double z, boolean relZ, boolean local);

    /** Directly constructs a Vanilla 2D {@code Coordinates} object (Vec2 / ColumnPos) without re-parsing. */
    Object makeVec2Coordinates(double x, boolean relX, double z, boolean relZ);

    /** Directly constructs a Vanilla rotation {@code Coordinates} object without re-parsing. */
    Object makeRotation(float yaw, boolean relYaw, float pitch, boolean relPitch);

    /** Extracts a Java {@link Number} if {@code nbtTag} is a Vanilla {@code NumericTag} (or {@link Number}), else {@code null}. */
    Number unwrapNumericTag(Object nbtTag);

    /** Extracts a {@link String} if {@code nbtTag} is a Vanilla {@code StringTag} (or {@link String}), else {@code null}. */
    String unwrapStringTag(Object nbtTag);

    /** Returns a defensive copy if {@code nbtTag} is a Vanilla {@code CompoundTag}, else {@code null}. */
    Object copyCompoundTag(Object nbtTag);

    /**
     * Formats a Vanilla {@code Tag} to its exact Vanilla {@code MacroFunction.StringTemplate}
     * string representation (e.g. {@code StringTag -> raw value}, {@code Float/DoubleTag -> DecimalFormat},
     * integer tags -> digits, compound/list -> SNBT).
     */
    String stringifyVanillaTag(Object nbtTag);

    // ---- 4. Optional Default Helpers for Version-Specific Refinements ----

    /**
     * Compile-time residual predicate decoder: decodes a canonical residual Gson {@link JsonElement}
     * ONCE via Vanilla {@code LootItemCondition.DIRECT_CODEC.parse(JsonOps.INSTANCE, residualJson)}
     * into a live Vanilla {@code LootItemCondition} object (ADR-8). Returns {@code null} if unavailable.
     */
    default Object decodeResidualPredicate(JsonElement residualJson) {
        return null;
    }

    /**
     * Unpacks a resource ID or {@code #tag} argument (e.g. {@code FunctionArgument.Result},
     * {@code ResourceOrTagKeyArgument.Result}, or raw string).
     */
    default ResourceRef unpackResourceOrTag(Object argValue) {
        if (argValue == null) return null;
        if (argValue instanceof ResourceRef rr) return rr;
        if (argValue instanceof ResourceId id) return new ResourceRef(id, false);
        if (argValue instanceof String s && !s.isBlank()) {
            String trimmed = s.trim();
            boolean isTag = trimmed.startsWith("#");
            return new ResourceRef(ResourceId.parse(trimmed), isTag);
        }
        ResourceId id = unpackResourceId(argValue);
        return id != null ? new ResourceRef(id, false) : null;
    }

    /** Slice-aware overload for {@link #unpackResourceOrTag(Object)}. */
    default ResourceRef unpackResourceOrTag(Object argValue, String rawSlice) {
        return unpackResourceOrTag(argValue);
    }

    /** Unpacks Vanilla {@code EntityAnchorArgument.Anchor} (or string/enum) into {@link AnchorKind}. */
    default AnchorKind unpackAnchor(Object argValue) {
        if (argValue == null) return null;
        if (argValue instanceof AnchorKind ak) return ak;
        String name = (argValue instanceof Enum<?> e) ? e.name() : String.valueOf(argValue);
        if ("eyes".equalsIgnoreCase(name)) return AnchorKind.EYES;
        if ("feet".equalsIgnoreCase(name)) return AnchorKind.FEET;
        return null;
    }

    /**
     * Unpacks Vanilla {@code Heightmap.Types} into the canonical IR ordinal
     * ({@code 0=world_surface, 1=motion_blocking, 2=motion_blocking_no_leaves, 3=ocean_floor}),
     * or returns {@code -1} if unrecognized.
     */
    default int unpackHeightmapOrdinal(Object argValue) {
        if (argValue == null) return -1;
        if (argValue instanceof Integer i) return (i >= 0 && i <= 3) ? i : -1;
        String name = (argValue instanceof Enum<?> e) ? e.name() : String.valueOf(argValue);
        return switch (name.toLowerCase(java.util.Locale.ROOT)) {
            case "world_surface" -> 0;
            case "motion_blocking" -> 1;
            case "motion_blocking_no_leaves" -> 2;
            case "ocean_floor" -> 3;
            default -> -1;
        };
    }

    /**
     * Returns {@code true} if {@code type} is a 3D coordinates {@link ArgumentType}
     * ({@code Vec3Argument} or {@code BlockPosArgument}) whose {@code PARSED_VALUE} holes produce
     * Vanilla {@code Coordinates} objects evaluable via {@link com.mcfjit.ir.model.OpRegistry#EVAL_PARSED_POS}.
     */
    default boolean isCoordinatesArgumentType(ArgumentType<?> type) {
        return false;
    }

    /**
     * Returns {@code true} if a {@link ArgSpanKind#VEC2_OR_ROT} argument type specifically
     * represents a rotation ({@code RotationArgument}, calling {@link #makeRotation}) rather than
     * a 2D position ({@code Vec2Argument} / {@code ColumnPosArgument}, calling {@link #makeVec2Coordinates}).
     */
    default boolean isRotationArgumentType(ArgumentType<?> type) {
        return false;
    }

    /**
     * Returns {@code true} if a coordinate {@link ArgumentType} applies Vanilla block-centering
     * ({@code +0.5} on dotless absolute X/Z coordinates, e.g. {@code Vec3Argument(true)} / {@code Vec2Argument(true)}).
     */
    default boolean requiresCenterCorrect(ArgumentType<?> type) {
        return false;
    }

    /**
     * Returns {@code true} if a coordinate {@link ArgumentType} requires integer coordinates and
     * rejects non-integer floats/doubles (e.g. {@code BlockPosArgument} / {@code ColumnPosArgument}).
     */
    default boolean isIntCoordsArgumentType(ArgumentType<?> type) {
        return false;
    }

    /**
     * Returns {@code true} if a {@link ArgSpanKind#COMPOUND_OR_NBT} argument type requires
     * a {@code CompoundTag} specifically (e.g. {@code CompoundTagArgument}) rather than any {@code Tag}.
     */
    default boolean isCompoundTagOnlyType(ArgumentType<?> type) {
        return false;
    }

    /**
     * Returns {@code true} if an {@link ArgSpanKind#ENTITY_SELECTOR} argument type restricts targets
     * to players only (e.g. {@code EntityArgument.player()} / {@code EntityArgument.players()} / {@code GameProfileArgument}).
     */
    default boolean isPlayersOnlyEntityArgumentType(ArgumentType<?> type) {
        return false;
    }

    /**
     * Returns {@code true} if {@code type} is a Vanilla {@code ScoreHolderArgument} (as opposed to
     * {@code EntityArgument} / {@code GameProfileArgument}).
     */
    default boolean isScoreHolderArgumentType(ArgumentType<?> type) {
        return false;
    }

    /**
     * Returns a defensive copy of any Vanilla {@code Tag} (for general {@code NbtTagArgument} direct binding),
     * defaulting to {@link #copyCompoundTag(Object)}.
     */
    default Object copyNbtTag(Object nbtTag) {
        return copyCompoundTag(nbtTag);
    }

    /**
     * Converts an IR {@link NbtValue} back into the live Minecraft {@code Tag} object (used by
     * {@link com.mcfjit.frontend.packrat.fusion.ParameterizedChainBlueprint} to materialize partially-static
     * SNBT compounds/lists directly into Brigadier contexts without SNBT text re-parsing).
     * Defaults to identity for Minecraft-free unit tests.
     */
    default Object packNbtValue(NbtValue value) {
        return value;
    }

    /**
     * Returns a stable cache key capturing the command permission scope of {@code source}
     * (e.g. Minecraft's {@code CommandSourceStack} permission level) for Tier-4 Packrat caches,
     * or {@code null} if unavailable.
     */
    default Object permissionCacheKey(Object source) {
        return null;
    }

    /**
     * Returns a caller-safe instance of a parsed Brigadier argument value for Packrat per-hole
     * caching on {@code LocalSpanSpec.LocalHoleCache}.
     * <ul>
     *   <li>Immutable parsed values (e.g. {@code EntitySelector}, {@code NbtPath}, {@code BlockInput},
     *       {@code ItemInput}, {@code String}, {@code Number}) are returned as-is with zero copy.</li>
     *   <li>Mutable values (e.g. Minecraft {@code Tag} / {@code CompoundTag}) MUST return a fresh
     *       defensive {@code copy()} so downstream command mutations can never corrupt cached entries.</li>
     *   <li>Returning {@code null} marks the parsed object as non-cacheable (caller returns the
     *       freshly parsed instance without caching it).</li>
     * </ul>
     */
    default Object safeCachedArgValue(Object parsed) {
        if (parsed instanceof NbtValue nv) {
            return nv.deepCopy();
        }
        if (parsed instanceof java.util.EnumSet<?> es) {
            return es.clone();
        }
        return parsed;
    }

    /**
     * Validates whether a live Minecraft {@code Tag} (or {@link NbtValue}) can be safely bound
     * directly in Mode-1 macro unboxing matching Vanilla's {@code TagParser} constraints (e.g.
     * nesting depth {@code <= 512}, valid compound keys, valid tag structure). Returning
     * {@code false} causes Mode-1 direct tag binding to deopt cleanly to Vanilla parsing.
     */
    default boolean isValidMacroNbtTag(Object tag) {
        return true;
    }

    /**
     * Returns {@code true} if {@code value} is a mutable parsed Brigadier argument object (such as
     * a live Minecraft {@code Tag}, {@link NbtValue} container, or {@link java.util.EnumSet}) that
     * MUST be defensively cloned before sharing across invocations.
     */
    default boolean isMutableArgValue(Object value) {
        if (value == null) {
            return false;
        }
        if (value instanceof NbtValue.NbtCompound
                || value instanceof NbtValue.NbtList
                || value instanceof NbtValue.NbtIntArray
                || value instanceof NbtValue.NbtDoubleArray
                || value instanceof java.util.EnumSet<?>) {
            return true;
        }
        Object safe = safeCachedArgValue(value);
        return safe == null || safe != value;
    }
}
