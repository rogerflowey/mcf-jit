package com.mcfjit.fabric12111;

import com.google.gson.JsonElement;
import com.mcfjit.fabric12111.mixin.AccessorBlockInput;
import com.mcfjit.fabric12111.mixin.AccessorScoreHolderSelectorResult;
//? if >=26.4 {
import com.mcfjit.fabric12111.mixin.AccessorBrigadierWrapperArgument;
import com.mcfjit.fabric12111.mixin.AccessorValidationWrapper;
import net.minecraft.commands.ParseContext;
import net.minecraft.commands.arguments.BooleanArgument;
import net.minecraft.commands.arguments.BrigadierWrapperArgument;
import net.minecraft.commands.arguments.ContextFloatProviderArgument;
import net.minecraft.commands.arguments.ContextIntProviderArgument;
import net.minecraft.commands.arguments.DialogArgument;
import net.minecraft.commands.arguments.DoubleArgument;
import net.minecraft.commands.arguments.FeatureArgument;
import net.minecraft.commands.arguments.FloatArgument;
import net.minecraft.commands.arguments.IntegerArgument;
import net.minecraft.commands.arguments.LongArgument;
import net.minecraft.commands.arguments.LootModifierArgument;
import net.minecraft.commands.arguments.LootPredicateArgument;
import net.minecraft.commands.arguments.LootTableArgument;
import net.minecraft.commands.arguments.PatternStringArgument;
import net.minecraft.commands.arguments.SerializableArgument;
import net.minecraft.commands.arguments.StringArgument;
import net.minecraft.commands.arguments.ValidationWrapper;
import net.minecraft.core.HolderGetter;
import net.minecraft.util.context.ContextKeySet;
import net.minecraft.world.flag.FeatureFlagSet;
import net.minecraft.world.flag.FeatureFlags;
import net.minecraft.world.level.storage.loot.Validatable;
//? } else {
//import net.minecraft.commands.arguments.ResourceKeyArgument;
//import net.minecraft.commands.arguments.ResourceOrTagKeyArgument;
//? }
//? if >=26.3 {
import net.minecraft.advancements.predicates.MinMaxBounds;
import net.minecraft.commands.arguments.SlotSourceArgument;
import net.minecraft.commands.arguments.TeamColorArgument;
//? } else {
//import net.minecraft.advancements.criterion.MinMaxBounds;
//import net.minecraft.commands.arguments.ColorArgument;
//? }
import com.mcfjit.frontend.ArgSpanKind;
import com.mcfjit.frontend.McArgUnpacker;
import com.mcfjit.frontend.packrat.brigadier.OpaqueArgumentRule;
import com.mcfjit.ir.model.*;
import com.mcfjit.runtime.BoundedIdentityCache;
import com.mojang.brigadier.arguments.ArgumentType;
import com.mojang.serialization.DynamicOps;
import com.mojang.serialization.JsonOps;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.arguments.AngleArgument;
import net.minecraft.commands.arguments.ComponentArgument;
import net.minecraft.commands.arguments.CompoundTagArgument;
import net.minecraft.commands.arguments.DimensionArgument;
import net.minecraft.commands.arguments.EntityAnchorArgument;
import net.minecraft.commands.arguments.EntityArgument;
import net.minecraft.commands.arguments.GameModeArgument;
import net.minecraft.commands.arguments.GameProfileArgument;
import net.minecraft.commands.arguments.HeightmapTypeArgument;
import net.minecraft.commands.arguments.HexColorArgument;
import net.minecraft.commands.arguments.IdentifierArgument;
import net.minecraft.commands.arguments.MessageArgument;
import net.minecraft.commands.arguments.NbtPathArgument;
import net.minecraft.commands.arguments.NbtTagArgument;
import net.minecraft.commands.arguments.ObjectiveArgument;
import net.minecraft.commands.arguments.ObjectiveCriteriaArgument;
import net.minecraft.commands.arguments.OperationArgument;
import net.minecraft.commands.arguments.ParticleArgument;
import net.minecraft.commands.arguments.RangeArgument;
import net.minecraft.commands.arguments.ResourceArgument;
import net.minecraft.commands.arguments.ResourceOrIdArgument;
import net.minecraft.commands.arguments.ResourceOrTagArgument;
import net.minecraft.commands.arguments.ResourceSelectorArgument;
import net.minecraft.commands.arguments.ScoreHolderArgument;
import net.minecraft.commands.arguments.ScoreboardSlotArgument;
import net.minecraft.commands.arguments.SlotArgument;
import net.minecraft.commands.arguments.SlotsArgument;
import net.minecraft.commands.arguments.StringRepresentableArgument;
import net.minecraft.commands.arguments.StyleArgument;
import net.minecraft.commands.arguments.TeamArgument;
import net.minecraft.commands.arguments.TemplateMirrorArgument;
import net.minecraft.commands.arguments.TemplateRotationArgument;
import net.minecraft.commands.arguments.TimeArgument;
import net.minecraft.commands.arguments.UuidArgument;
import net.minecraft.commands.arguments.WaypointArgument;
import net.minecraft.commands.arguments.blocks.BlockInput;
import net.minecraft.commands.arguments.blocks.BlockPredicateArgument;
import net.minecraft.commands.arguments.blocks.BlockStateArgument;
import net.minecraft.commands.arguments.coordinates.BlockPosArgument;
import net.minecraft.commands.arguments.coordinates.ColumnPosArgument;
import net.minecraft.commands.arguments.coordinates.Coordinates;
import net.minecraft.commands.arguments.coordinates.LocalCoordinates;
import net.minecraft.commands.arguments.coordinates.RotationArgument;
import net.minecraft.commands.arguments.coordinates.SwizzleArgument;
import net.minecraft.commands.arguments.coordinates.Vec2Argument;
import net.minecraft.commands.arguments.coordinates.Vec3Argument;
import net.minecraft.commands.arguments.coordinates.WorldCoordinate;
import net.minecraft.commands.arguments.coordinates.WorldCoordinates;
import net.minecraft.commands.arguments.item.FunctionArgument;
import net.minecraft.commands.arguments.item.ItemArgument;
import net.minecraft.commands.arguments.item.ItemInput;
import net.minecraft.commands.arguments.item.ItemPredicateArgument;
import net.minecraft.commands.arguments.selector.EntitySelector;
import net.minecraft.commands.arguments.selector.EntitySelectorParser;
import net.minecraft.core.Direction;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.HolderSet;
import net.minecraft.core.particles.ParticleOptions;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.*;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.numbers.NumberFormat;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.RegistryOps;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.permissions.LevelBasedPermissionSet;
import net.minecraft.server.permissions.PermissionSet;
import net.minecraft.server.permissions.PermissionSetSupplier;
import net.minecraft.server.permissions.PermissionSetUnion;
import net.minecraft.tags.TagKey;
import net.minecraft.world.inventory.SlotRange;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.Property;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.storage.loot.predicates.LootItemCondition;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.scores.ScoreAccess;
import net.minecraft.world.scores.criteria.ObjectiveCriteria;
import org.jetbrains.annotations.Nullable;

import java.lang.reflect.Field;
import java.util.*;
import java.util.function.Function;

/**
 * Thin MC 26.x implementation of {@link McArgUnpacker} bridging Vanilla Brigadier parsed
 * command arguments and {@link LootItemCondition}s directly into `:mcf-ir` domain types
 * across MC 26.1.2, 26.3, and 26.4.1 (ADR-1 &amp; ADR-8).
 * <p>
 * Strictly fail-closed: unrecognized or modded argument types return {@link ArgSpanKind#UNKNOWN}
 * and unextractable values return {@code null} (or {@code -1}) so callers preserve full Vanilla behavior.
 */
public final class Mc26ArgUnpacker implements McArgUnpacker {

    public static final Mc26ArgUnpacker DEFAULT = new Mc26ArgUnpacker(JsonOps.INSTANCE);

    private static final Collection<net.minecraft.world.scores.ScoreHolder> WILDCARD_SENTINEL =
            List.of(net.minecraft.world.scores.ScoreHolder.forNameOnly("*__mcfjit_wildcard__*"));
    private static final Vec3 PROBE_POS_A = new Vec3(1.0, 2.0, 3.0);
    private static final Vec3 PROBE_POS_B = new Vec3(4.0, 5.0, 6.0);

    //? if >=26.4 {
    /** Minimal {@link ParseContext} allowing selectors for {@link EntityArgument} parsing/probing. */
    static final ParseContext ALLOW_SELECTORS_PARSE_CTX = new ParseContext() {
        @Override
        public boolean allowsSelectors() {
            return true;
        }

        @Override
        public PermissionSet permissions() {
            return LevelBasedPermissionSet.GAMEMASTER;
        }

        @Override
        public HolderGetter.Provider holderGetters() {
            return null;
        }

        @Override
        public FeatureFlagSet enabledFeatures() {
            return FeatureFlags.VANILLA_SET;
        }

        @Override
        public <T extends Validatable> ValidationWrapper<T> getOrCreateValidationWrapper(
                Holder<T> holder, ContextKeySet keySet) {
            return null;
        }
    };
    //? }

    /**
     * Scoped fallback table mapping {@link EntitySelector} instances to their exact Brigadier
     * {@code ParsedCommandNode.getRange()} substring when {@link RawSelectorAccess} Mixin is
     * absent (e.g. headless unit tests or custom parsers). Cleared immediately in {@code finally}.
     */
    private static final ThreadLocal<IdentityHashMap<EntitySelector, String>> TL_CAPTURED_SELECTORS =
            new ThreadLocal<>();

    static void beginSelectorCaptureScope(IdentityHashMap<EntitySelector, String> map) {
        TL_CAPTURED_SELECTORS.set(map);
    }

    static void endSelectorCaptureScope() {
        TL_CAPTURED_SELECTORS.remove();
    }

    private static final int MAX_MACRO_NBT_DEPTH = 512;
    private static final BoundedIdentityCache<Object, Boolean> CENTER_CORRECT_CACHE =
            new BoundedIdentityCache<>(256);
    private static final BoundedIdentityCache<Object, Boolean> PLAYERS_ONLY_CACHE =
            new BoundedIdentityCache<>(256);

    private final DynamicOps<JsonElement> jsonOps;

    public Mc26ArgUnpacker(DynamicOps<JsonElement> jsonOps) {
        this.jsonOps = Objects.requireNonNull(jsonOps, "jsonOps");
    }

    public static Mc26ArgUnpacker forRegistries(@Nullable HolderLookup.Provider registries) {
        if (registries == null) return DEFAULT;
        return new Mc26ArgUnpacker(RegistryOps.create(JsonOps.INSTANCE, registries));
    }

    public static Mc26ArgUnpacker forLevel(@Nullable ServerLevel level) {
        if (level == null || level.registryAccess() == null) return DEFAULT;
        return forRegistries(level.registryAccess());
    }

    public DynamicOps<JsonElement> jsonOps() {
        return jsonOps;
    }

    // ---- 1. ArgumentType Span Classification ----

    static Object unwrapArgumentType(ArgumentType<?> type) {
        //? if >=26.4 {
        if (type instanceof SerializableArgument.BrigadierWrapper<?> wrapper) {
            return wrapper.argument();
        }
        //? }
        return type;
    }

    //? if >=26.4 {
    private static volatile Field BRIGADIER_WRAPPER_ORIGINAL_FIELD;
    private static volatile boolean BRIGADIER_WRAPPER_ORIGINAL_INIT;

    @Nullable
    private static ArgumentType<?> extractBrigadierWrapperOriginal(BrigadierWrapperArgument<?, ?> bwa) {
        if (bwa instanceof AccessorBrigadierWrapperArgument acc) {
            return acc.mcfjit$getOriginal();
        }
        if (!BRIGADIER_WRAPPER_ORIGINAL_INIT) {
            try {
                Field f = BrigadierWrapperArgument.class.getDeclaredField("original");
                f.setAccessible(true);
                BRIGADIER_WRAPPER_ORIGINAL_FIELD = f;
            } catch (Throwable t) {
                if (t instanceof VirtualMachineError vme) throw vme;
            }
            BRIGADIER_WRAPPER_ORIGINAL_INIT = true;
        }
        Field f = BRIGADIER_WRAPPER_ORIGINAL_FIELD;
        if (f != null) {
            try {
                return (ArgumentType<?>) f.get(bwa);
            } catch (Throwable t) {
                if (t instanceof VirtualMachineError vme) throw vme;
            }
        }
        return null;
    }
    //? }

    private static final ArgumentType<String> UNWRAPPED_WORD =
            com.mojang.brigadier.arguments.StringArgumentType.word();

    @Override
    public ArgumentType<?> unwrapBrigadierArgumentType(ArgumentType<?> type) {
        if (type == null) return null;
        //? if >=26.4 {
        Object unwrapped = unwrapArgumentType(type);
        if (unwrapped instanceof ObjectiveArgument) {
            return UNWRAPPED_WORD;
        }
        if (unwrapped instanceof BrigadierWrapperArgument<?, ?> bwa) {
            ArgumentType<?> orig = extractBrigadierWrapperOriginal(bwa);
            if (orig != null) {
                return orig instanceof ObjectiveArgument ? UNWRAPPED_WORD : orig;
            }
        }
        if (unwrapped instanceof ArgumentType<?> at) {
            return at;
        }
        //? } else {
        //if (type instanceof ObjectiveArgument) {
        //    return UNWRAPPED_WORD;
        //}
        //? }
        return type;
    }

    @Override
    public ArgSpanKind classifyArgumentType(ArgumentType<?> type) {
        if (type == null) return ArgSpanKind.UNKNOWN;
        Object unwrapped = unwrapArgumentType(type);

        //? if >=26.4 {
        if (unwrapped instanceof StringArgument.Greedy) return ArgSpanKind.GREEDY_TAIL;
        if (unwrapped instanceof StringArgument.Word
                || unwrapped instanceof StringArgument.Quoted
                || unwrapped instanceof BooleanArgument
                || unwrapped instanceof IntegerArgument
                || unwrapped instanceof LongArgument
                || unwrapped instanceof FloatArgument
                || unwrapped instanceof DoubleArgument
                || unwrapped instanceof PatternStringArgument
                || unwrapped instanceof TeamColorArgument
                || unwrapped instanceof FeatureArgument) {
            return ArgSpanKind.SCALAR_SINGLE_WORD;
        }
        if (unwrapped instanceof LootPredicateArgument
                || unwrapped instanceof LootTableArgument
                || unwrapped instanceof LootModifierArgument
                || unwrapped instanceof DialogArgument
                || unwrapped instanceof ContextIntProviderArgument
                || unwrapped instanceof ContextFloatProviderArgument) {
            return ArgSpanKind.BLOCK_OR_ITEM;
        }
        //? } else if >=26.3 {
        //if (unwrapped instanceof TeamColorArgument
        //        || unwrapped instanceof ResourceKeyArgument
        //        || unwrapped instanceof ResourceOrTagKeyArgument) {
        //    return ArgSpanKind.SCALAR_SINGLE_WORD;
        //}
        //? } else {
        //if (unwrapped instanceof ColorArgument
        //        || unwrapped instanceof ResourceKeyArgument
        //        || unwrapped instanceof ResourceOrTagKeyArgument) {
        //    return ArgSpanKind.SCALAR_SINGLE_WORD;
        //}
        //? }

        if (unwrapped instanceof Vec3Argument || unwrapped instanceof BlockPosArgument) {
            return ArgSpanKind.VEC3_OR_BLOCKPOS;
        }
        if (unwrapped instanceof Vec2Argument || unwrapped instanceof ColumnPosArgument || unwrapped instanceof RotationArgument) {
            return ArgSpanKind.VEC2_OR_ROT;
        }
        if (unwrapped instanceof EntityArgument
                || unwrapped instanceof GameProfileArgument
                || unwrapped instanceof ScoreHolderArgument
                || unwrapped instanceof WaypointArgument) {
            return ArgSpanKind.ENTITY_SELECTOR;
        }
        if (unwrapped instanceof CompoundTagArgument || unwrapped instanceof NbtTagArgument) {
            return ArgSpanKind.COMPOUND_OR_NBT;
        }
        if (unwrapped instanceof NbtPathArgument) {
            return ArgSpanKind.NBT_PATH;
        }
        if (unwrapped instanceof BlockStateArgument
                || unwrapped instanceof BlockPredicateArgument
                || unwrapped instanceof ItemArgument
                || unwrapped instanceof ItemPredicateArgument
                //? if >=26.3 {
                || unwrapped instanceof SlotSourceArgument
                //? }
                || unwrapped instanceof ParticleArgument
                || unwrapped instanceof ComponentArgument
                || unwrapped instanceof StyleArgument
                || unwrapped instanceof ResourceOrIdArgument) {
            return ArgSpanKind.BLOCK_OR_ITEM;
        }
        if (unwrapped instanceof MessageArgument) {
            return ArgSpanKind.GREEDY_TAIL;
        }
        if (unwrapped instanceof IdentifierArgument
                || unwrapped instanceof ObjectiveArgument
                || unwrapped instanceof ObjectiveCriteriaArgument
                || unwrapped instanceof DimensionArgument
                || unwrapped instanceof OperationArgument
                || unwrapped instanceof RangeArgument.Ints
                || unwrapped instanceof RangeArgument.Floats
                || unwrapped instanceof SwizzleArgument
                || unwrapped instanceof EntityAnchorArgument
                || unwrapped instanceof HeightmapTypeArgument
                || unwrapped instanceof FunctionArgument
                || unwrapped instanceof ResourceArgument
                || unwrapped instanceof ResourceOrTagArgument
                || unwrapped instanceof ResourceSelectorArgument
                || unwrapped instanceof SlotArgument
                || unwrapped instanceof SlotsArgument
                || unwrapped instanceof TeamArgument
                || unwrapped instanceof GameModeArgument
                || unwrapped instanceof TimeArgument
                || unwrapped instanceof AngleArgument
                || unwrapped instanceof UuidArgument
                || unwrapped instanceof HexColorArgument
                || unwrapped instanceof ScoreboardSlotArgument
                || unwrapped instanceof TemplateMirrorArgument
                || unwrapped instanceof TemplateRotationArgument
                || unwrapped instanceof StringRepresentableArgument<?>) {
            return ArgSpanKind.SCALAR_SINGLE_WORD;
        }
        return ArgSpanKind.UNKNOWN;
    }

    @Override
    public boolean isCoordinatesArgumentType(ArgumentType<?> type) {
        if (type == null) return false;
        Object unwrapped = unwrapArgumentType(type);
        return unwrapped instanceof Vec3Argument || unwrapped instanceof BlockPosArgument;
    }

    @Override
    public boolean isRotationArgumentType(ArgumentType<?> type) {
        return type != null && unwrapArgumentType(type) instanceof RotationArgument;
    }

    @Override
    public boolean isCompoundTagOnlyType(ArgumentType<?> type) {
        return type != null && unwrapArgumentType(type) instanceof CompoundTagArgument;
    }

    @Override
    public boolean requiresCenterCorrect(ArgumentType<?> type) {
        if (type == null) return false;
        Object unwrapped = unwrapArgumentType(type);
        if (!(unwrapped instanceof Vec3Argument) && !(unwrapped instanceof Vec2Argument)) {
            return false;
        }
        Boolean cached = CENTER_CORRECT_CACHE.get(unwrapped);
        if (cached != null) return cached;
        boolean result;
        if (unwrapped instanceof Vec3Argument v3) {
            try {
                CoordExpr probe = unpackCoordinates(v3.parse(new com.mojang.brigadier.StringReader("0 0 0")));
                result = probe != null && probe.x().value() == 0.5;
            } catch (Exception ignored) {
                result = true;
            }
        } else {
            Vec2Argument v2 = (Vec2Argument) unwrapped;
            try {
                CoordExpr probe = unpackCoordinates(v2.parse(new com.mojang.brigadier.StringReader("0 0")));
                result = probe != null && probe.x().value() == 0.5;
            } catch (Exception ignored) {
                result = true;
            }
        }
        CENTER_CORRECT_CACHE.put(unwrapped, result);
        return result;
    }

    @Override
    public boolean isIntCoordsArgumentType(ArgumentType<?> type) {
        if (type == null) return false;
        Object unwrapped = unwrapArgumentType(type);
        return unwrapped instanceof ColumnPosArgument || unwrapped instanceof BlockPosArgument;
    }

    @Override
    public boolean isPlayersOnlyEntityArgumentType(ArgumentType<?> type) {
        if (type == null) return false;
        Object unwrapped = unwrapArgumentType(type);
        if (unwrapped instanceof GameProfileArgument) return true;
        if (!(unwrapped instanceof EntityArgument ea)) return false;
        Boolean cached = PLAYERS_ONLY_CACHE.get(ea);
        if (cached != null) return cached;
        boolean result;
        try {
            //? if >=26.4 {
            ea.parse(new com.mojang.brigadier.StringReader("@e[limit=1]"), ALLOW_SELECTORS_PARSE_CTX);
            //? } else {
            //ea.parse(new com.mojang.brigadier.StringReader("@e[limit=1]"));
            //? }
            result = false;
        } catch (Exception ignored) {
            result = true;
        }
        PLAYERS_ONLY_CACHE.put(ea, result);
        return result;
    }

    @Override
    public boolean isScoreHolderArgumentType(ArgumentType<?> type) {
        return type != null && unwrapArgumentType(type) instanceof ScoreHolderArgument;
    }

    // ---- 2. Typed Argument Extractors ----

    @Override
    public CoordExpr unpackCoordinates(Object argValue) {
        if (argValue instanceof CoordExpr ce) return ce;
        if (argValue instanceof WorldCoordinates wc) {
            return new CoordExpr(
                    toCoordComponent(wc.x()),
                    toCoordComponent(wc.y()),
                    toCoordComponent(wc.z())
            );
        }
        if (argValue instanceof LocalCoordinates lc) {
            //? if >=26.4 {
            if (lc instanceof LocalCoordinates.XYZ xyz) {
                return new CoordExpr(
                        CoordExpr.CoordComponent.local(xyz.left()),
                        CoordExpr.CoordComponent.local(xyz.up()),
                        CoordExpr.CoordComponent.local(xyz.forwards())
                );
            }
            return null;
            //? } else {
            //return new CoordExpr(
            //        CoordExpr.CoordComponent.local(lc.left()),
            //        CoordExpr.CoordComponent.local(lc.up()),
            //        CoordExpr.CoordComponent.local(lc.forwards())
            //);
            //? }
        }
        return null;
    }

    private static CoordExpr.CoordComponent toCoordComponent(WorldCoordinate wc) {
        return wc.relative()
                ? CoordExpr.CoordComponent.relative(wc.value())
                : CoordExpr.CoordComponent.absolute(wc.value());
    }

    @Override
    public RotExpr unpackRotation(Object argValue) {
        if (argValue instanceof RotExpr re) return re;
        if (argValue instanceof WorldCoordinates wc) {
            // Vanilla RotationArgument.parse stores (x = pitch, y = yaw, z = UNUSED)!
            WorldCoordinate yaw = wc.y();
            WorldCoordinate pitch = wc.x();
            return new RotExpr(
                    new RotExpr.RotComponent((float) yaw.value(), yaw.relative(), null),
                    new RotExpr.RotComponent((float) pitch.value(), pitch.relative(), null)
            );
        }
        return null;
    }

    @Override
    public SelectorPlan unpackEntitySelector(Object argValue) {
        return unpackEntitySelector(argValue, null);
    }

    @Override
    public SelectorPlan unpackEntitySelector(Object argValue, @Nullable String rawSlice) {
        if (argValue instanceof SelectorPlan sp) return sp;
        if (!(argValue instanceof EntitySelector es)) return null;

        if (es instanceof RawSelectorAccess rsa) {
            String raw = rsa.mcfjit$getRawSelector();
            if (raw != null && !raw.isEmpty()) {
                try {
                    return SelectorPlan.parse(raw);
                } catch (RuntimeException ignored) {
                    return null;
                }
            }
        }
        if (rawSlice != null && !rawSlice.isEmpty()) {
            try {
                return SelectorPlan.parse(rawSlice);
            } catch (RuntimeException ignored) {
                return null;
            }
        }
        IdentityHashMap<EntitySelector, String> scoped = TL_CAPTURED_SELECTORS.get();
        if (scoped != null) {
            String raw = scoped.get(es);
            if (raw != null && !raw.isEmpty()) {
                try {
                    return SelectorPlan.parse(raw);
                } catch (RuntimeException ignored) {
                    return null;
                }
            }
        }
        return unpackEntitySelectorReflectiveFallback(es);
    }

    @SuppressWarnings("unchecked")
    private static SelectorPlan unpackEntitySelectorReflectiveFallback(EntitySelector es) {
        if (ES_PLAYER_NAME == null || ES_UUID == null || ES_PREDICATES == null
                || ES_RANGE == null || ES_AABB == null || ES_POSITION == null
                || ES_TYPE == null || ES_ORDER == null) {
            return null;
        }
        try {
            String playerName = (String) ES_PLAYER_NAME.get(es);
            if (playerName != null && !playerName.isEmpty()) {
                return safeParseSelectorPlan(playerName);
            }
            UUID uuid = (UUID) ES_UUID.get(es);
            if (uuid != null) {
                return safeParseSelectorPlan(uuid.toString());
            }
            List<?> preds = (List<?>) ES_PREDICATES.get(es);
            Object aabb = ES_AABB.get(es);
            MinMaxBounds.Doubles range = (MinMaxBounds.Doubles) ES_RANGE.get(es);
            Object typeTest = ES_TYPE.get(es);
            boolean hasRange = range != null && !range.isAny();
            boolean hasPreds = preds != null && !preds.isEmpty();
            if (hasPreds || aabb != null) {
                return null; // Opaque predicates or bounding box without raw text -> fail closed!
            }
            Function<Vec3, Vec3> posFn = (Function<Vec3, Vec3>) ES_POSITION.get(es);
            if (posFn == null
                    || !PROBE_POS_A.equals(posFn.apply(PROBE_POS_A))
                    || !PROBE_POS_B.equals(posFn.apply(PROBE_POS_B))) {
                return null; // Custom x/y/z coordinate filter cannot be reconstructed without raw text -> fail closed!
            }
            // Without aabb or custom x/y/z position, worldLimited is true if and only if a distance range is set.
            if (es.isWorldLimited() != hasRange) {
                return null;
            }
            if (es.isSelfSelector()) {
                if (!hasRange && !es.isWorldLimited() && es.getMaxResults() == 1
                        && (typeTest == null || typeTest.getClass().getEnclosingClass() == EntitySelector.class)) {
                    return SelectorPlan.SELF;
                }
                return null;
            }
            String typeClause = null;
            if (!es.includesEntities()) {
                //? if >=26.3 {
                if (typeTest != net.minecraft.world.entity.EntityTypes.PLAYER) {
                    return null;
                }
                //? } else {
                //if (typeTest != net.minecraft.world.entity.EntityType.PLAYER) {
                //    return null;
                //}
                //? }
            } else if (typeTest instanceof net.minecraft.world.entity.EntityType<?> et) {
                Identifier id = BuiltInRegistries.ENTITY_TYPE.getKey(et);
                typeClause = "type=" + id;
            } else if (typeTest != null && typeTest.getClass().getEnclosingClass() != EntitySelector.class) {
                return null;
            }
            int limit = es.getMaxResults();
            if (limit <= 0) {
                return null;
            }
            Object order = ES_ORDER.get(es);
            String base;
            String sortClause = null;
            if (!es.includesEntities()) {
                if (limit == 1 && order == EntitySelectorParser.ORDER_NEAREST) {
                    base = "@p";
                } else if (limit == 1 && order == EntitySelectorParser.ORDER_RANDOM) {
                    base = "@r";
                } else if (order == EntitySelector.ORDER_ARBITRARY) {
                    base = "@a";
                } else if (order == EntitySelectorParser.ORDER_NEAREST) {
                    base = "@a";
                    sortClause = "sort=nearest";
                } else if (order == EntitySelectorParser.ORDER_FURTHEST) {
                    base = "@a";
                    sortClause = "sort=furthest";
                } else if (order == EntitySelectorParser.ORDER_RANDOM) {
                    base = "@a";
                    sortClause = "sort=random";
                } else {
                    return null;
                }
            } else {
                if (limit == 1 && order == EntitySelectorParser.ORDER_NEAREST) {
                    base = "@n";
                } else if (order == EntitySelector.ORDER_ARBITRARY) {
                    base = "@e";
                } else if (order == EntitySelectorParser.ORDER_NEAREST) {
                    base = "@e";
                    sortClause = "sort=nearest";
                } else if (order == EntitySelectorParser.ORDER_FURTHEST) {
                    base = "@e";
                    sortClause = "sort=furthest";
                } else if (order == EntitySelectorParser.ORDER_RANDOM) {
                    base = "@e";
                    sortClause = "sort=random";
                } else {
                    return null;
                }
            }
            List<String> args = new ArrayList<>(4);
            if (typeClause != null) args.add(typeClause);
            if (sortClause != null) args.add(sortClause);
            if (hasRange) {
                var bounds = range.bounds();
                String lo = bounds.min().map(Object::toString).orElse("");
                String hi = bounds.max().map(Object::toString).orElse("");
                args.add("distance=" + lo + ".." + hi);
            }
            boolean implicitLimitOne = base.equals("@p") || base.equals("@r") || base.equals("@n");
            if (limit < EntitySelector.INFINITE && !(implicitLimitOne && limit == 1)) {
                args.add("limit=" + limit);
            }
            String raw = args.isEmpty() ? base : (base + "[" + String.join(",", args) + "]");
            return safeParseSelectorPlan(raw);
        } catch (Throwable t) {
            if (t instanceof VirtualMachineError vme) throw vme;
            return null;
        }
    }

    @Nullable
    private static SelectorPlan safeParseSelectorPlan(String raw) {
        try {
            return SelectorPlan.parse(raw);
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    @Override
    public ScoreHolder unpackScoreHolders(Object argValue) {
        return unpackScoreHolders(argValue, null);
    }

    @Override
    public ScoreHolder unpackScoreHolders(Object argValue, @Nullable String rawSlice) {
        if (argValue instanceof ScoreHolder sh) return sh;
        if (argValue instanceof ScoreHolderArgument.SelectorResult sr) {
            SelectorPlan plan = (rawSlice != null && !rawSlice.isEmpty()) ? safeParseSelectorPlan(rawSlice) : null;
            if (plan == null) {
                EntitySelector es = extractSelectorFromScoreHolderResult(sr);
                if (es == null) return null;
                plan = unpackEntitySelector(es, rawSlice);
            }
            if (plan == null) return null;
            if (plan.isSelfOnly()) {
                return new ScoreHolder.SelfEntity();
            }
            return new ScoreHolder.Selected(plan);
        }
        if (rawSlice != null && !rawSlice.isEmpty()) {
            if (rawSlice.startsWith("@")) {
                SelectorPlan plan = safeParseSelectorPlan(rawSlice);
                if (plan == null) return null;
                return plan.isSelfOnly() ? new ScoreHolder.SelfEntity() : new ScoreHolder.Selected(plan);
            }
            return new ScoreHolder.Named(rawSlice);
        }
        if (argValue instanceof ScoreHolderArgument.Result res) {
            // Check captured fields first (zero-exception extraction for #name, UUID, and player names!)
            String captured = extractCapturedScoreHolderName(res);
            if (captured != null) {
                return new ScoreHolder.Named(captured);
            }
            // No captured List<ScoreHolder> -> probe for wildcard "*"
            try {
                //? if >=26.4 {
                Collection<? extends net.minecraft.world.scores.ScoreHolder> probed =
                        res.getNames(null, null, srv -> WILDCARD_SENTINEL);
                //? } else {
                //Collection<net.minecraft.world.scores.ScoreHolder> probed =
                //        res.getNames(null, () -> WILDCARD_SENTINEL);
                //? }
                if (probed == WILDCARD_SENTINEL) {
                    return new ScoreHolder.Named("*");
                }
                if (probed != null && probed.size() == 1) {
                    String name = probed.iterator().next().getScoreboardName();
                    if (name != null && !name.isEmpty()) {
                        return new ScoreHolder.Named(name);
                    }
                }
            } catch (Throwable t) {
                if (t instanceof VirtualMachineError vme) throw vme;
            }
        }
        return null;
    }

    @SuppressWarnings("unchecked")
    private static String extractCapturedScoreHolderName(ScoreHolderArgument.Result res) {
        try {
            for (Field f : res.getClass().getDeclaredFields()) {
                f.setAccessible(true);
                Object v = f.get(res);
                if (v instanceof List<?> list && list.size() == 1
                        && list.get(0) instanceof net.minecraft.world.scores.ScoreHolder sh) {
                    String name = sh.getScoreboardName();
                    if (name != null && !name.isEmpty()) {
                        return name;
                    }
                }
            }
        } catch (Throwable t) {
            if (t instanceof VirtualMachineError vme) throw vme;
        }
        return null;
    }

    static EntitySelector extractSelectorFromScoreHolderResult(ScoreHolderArgument.SelectorResult sr) {
        if (sr instanceof AccessorScoreHolderSelectorResult acc) {
            return acc.mcfjit$getSelector();
        }
        try {
            return (EntitySelector) SH_SELECTOR_FIELD.get(sr);
        } catch (Throwable t) {
            if (t instanceof VirtualMachineError vme) throw vme;
            return null;
        }
    }

    @Override
    public ScoreRange unpackIntRange(Object argValue) {
        if (argValue instanceof ScoreRange sr) return sr;
        if (argValue instanceof MinMaxBounds.Ints ints) {
            var bounds = ints.bounds();
            return new ScoreRange(bounds.min().orElse(null), bounds.max().orElse(null));
        }
        return null;
    }

    @Override
    public DoubleRange unpackDoubleRange(Object argValue) {
        if (argValue instanceof DoubleRange dr) return dr;
        if (argValue instanceof MinMaxBounds.Doubles dbls) {
            var bounds = dbls.bounds();
            return new DoubleRange(bounds.min().orElse(null), bounds.max().orElse(null));
        }
        return null;
    }

    @Override
    public NbtValue unpackNbtTag(Object argValue) {
        if (argValue instanceof NbtValue nv) return nv;
        if (argValue instanceof Tag tag) {
            return NbtRuntimeOps.mcTagToIrNbt(tag);
        }
        return null;
    }

    @Override
    public CompiledPath unpackNbtPath(Object argValue) {
        if (argValue instanceof CompiledPath cp) return cp;
        if (argValue instanceof NbtPathArgument.NbtPath np) {
            String raw = np.asString();
            if (raw == null || raw.isEmpty()) return CompiledPath.ROOT;
            try {
                return NbtRuntimeOps.parseCompiledPathCached(raw);
            } catch (RuntimeException ignored) {
                return null;
            }
        }
        return null;
    }

    @Override
    public BlockMatcher unpackBlockMatcher(Object argValue) {
        return unpackBlockMatcher(argValue, null);
    }

    @Override
    public BlockMatcher unpackBlockMatcher(Object argValue, @Nullable String rawSlice) {
        if (argValue instanceof BlockMatcher bm) return bm;
        if (argValue instanceof BlockInput bi) {
            CompoundTag tag = extractBlockInputTag(bi);
            if (tag != null) return null; // Fail-closed: BlockMatcher does not represent block-entity NBT!
            return buildBlockMatcherFromState(bi.getState(), bi.getDefinedProperties());
        }
        if (argValue instanceof BlockPredicateArgument.Result res) {
            // Always unpack via unpackBlockPredicateResult first so block-entity NBT predicates
            // fail closed cleanly across MC 26.1.2/26.3/26.4.1 (requiresNbt() was removed in 26.4).
            return unpackBlockPredicateResult(res);
        }
        return null;
    }

    @Override
    public boolean isBlockPredicate(Object argValue) {
        return argValue instanceof BlockPredicateArgument.Result;
    }

    @Override
    public boolean isBlockPredicateArgumentType(ArgumentType<?> type) {
        return type != null && unwrapArgumentType(type) instanceof BlockPredicateArgument;
    }

    @Override
    public String unpackSlotRange(Object argValue, String rawSlice) {
        if (rawSlice == null || rawSlice.isEmpty()) return null;
        //? if >=26.4 {
        if (argValue instanceof SlotSourceArgument.SlotResult sr) {
            return sr.originalSlotRange().isPresent() ? sr.name().orElse(rawSlice) : null;
        }
        //? } else if >=26.3 {
        //if (argValue instanceof SlotSourceArgument.Result sr) {
        //    return sr.name().orElse(null);
        //}
        //? }
        return rawSlice;
    }

    private static CompoundTag extractBlockInputTag(BlockInput bi) {
        if (bi instanceof AccessorBlockInput acc) {
            return acc.mcfjit$getTag();
        }
        try {
            return (CompoundTag) BLOCK_INPUT_TAG_FIELD.get(bi);
        } catch (Throwable t) {
            if (t instanceof VirtualMachineError vme) throw vme;
            return new CompoundTag(); // Conservative fail-closed
        }
    }

    @SuppressWarnings("unchecked")
    static BlockMatcher unpackBlockPredicateResult(BlockPredicateArgument.Result res) {
        try {
            Class<?> cls = res.getClass();
            String name = cls.getName();
            if (name.endsWith("$BlockPredicate")) {
                Field nbtF = cls.getDeclaredField("nbt");
                nbtF.setAccessible(true);
                if (nbtF.get(res) != null) return null; // Fail-closed on NBT filter!
                Field stateF = cls.getDeclaredField("state");
                Field propsF = cls.getDeclaredField("properties");
                stateF.setAccessible(true);
                propsF.setAccessible(true);
                BlockState bs = (BlockState) stateF.get(res);
                Set<Property<?>> props = (Set<Property<?>>) propsF.get(res);
                return buildBlockMatcherFromState(bs, props);
            }
            if (name.endsWith("$TagPredicate")) {
                Field nbtF = cls.getDeclaredField("nbt");
                nbtF.setAccessible(true);
                if (nbtF.get(res) != null) return null; // Fail-closed on NBT filter!
                Field tagF = cls.getDeclaredField("tag");
                Field propsF = cls.getDeclaredField("vagueProperties");
                tagF.setAccessible(true);
                propsF.setAccessible(true);
                HolderSet<Block> tagSet = (HolderSet<Block>) tagF.get(res);
                Optional<TagKey<Block>> keyOpt = tagSet.unwrapKey();
                if (keyOpt.isEmpty()) return null;
                Map<String, String> vague = (Map<String, String>) propsF.get(res);
                Identifier tagLoc = keyOpt.get().location();
                return new BlockMatcher(ResourceId.of(tagLoc.getNamespace(), tagLoc.getPath()), true,
                        vague != null ? vague : Map.of());
            }
        } catch (Throwable t) {
            if (t instanceof VirtualMachineError vme) throw vme;
        }
        return null;
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static BlockMatcher buildBlockMatcherFromState(BlockState state, Set<Property<?>> definedProps) {
        if (state == null) return null;
        Identifier id = BuiltInRegistries.BLOCK.getKey(state.getBlock());
        if (id == null) return null;
        Map<String, String> props = new LinkedHashMap<>();
        if (definedProps != null) {
            for (Property prop : definedProps) {
                Comparable val = state.getValue(prop);
                props.put(prop.getName(), prop.getName(val));
            }
        }
        return new BlockMatcher(ResourceId.of(id.getNamespace(), id.getPath()), false, props);
    }

    @Nullable
    private static ResourceId tryToResourceId(@Nullable Identifier id) {
        if (id == null || id.getNamespace().isEmpty() || id.getPath().isEmpty()) {
            return null;
        }
        return ResourceId.of(id.getNamespace(), id.getPath());
    }

    @Override
    public ResourceId unpackResourceId(Object argValue) {
        if (argValue == null) return null;
        if (argValue instanceof ResourceId rid) return rid;
        if (argValue instanceof Identifier id) {
            return tryToResourceId(id);
        }
        if (argValue instanceof ResourceKey<?> rk) {
            return tryToResourceId(rk.identifier());
        }
        if (argValue instanceof Holder.Reference<?> hr) {
            return tryToResourceId(hr.key().identifier());
        }
        if (argValue instanceof Holder<?> h) {
            return h.unwrapKey()
                    .map(rk -> tryToResourceId(rk.identifier()))
                    .orElse(null);
        }
        if (argValue instanceof String s && !s.isBlank() && !s.startsWith("#")) {
            return tryToResourceId(Identifier.tryParse(s.trim()));
        }
        return null;
    }

    @Override
    public ResourceRef unpackResourceOrTag(Object argValue) {
        return unpackResourceOrTag(argValue, null);
    }

    @Override
    public ResourceRef unpackResourceOrTag(Object argValue, @Nullable String rawSlice) {
        if (argValue == null) return null;
        if (argValue instanceof ResourceRef rr) return rr;
        if (argValue instanceof FunctionArgument.Result fnRes) {
            if (rawSlice != null && !rawSlice.isEmpty()) {
                boolean isTag = rawSlice.startsWith("#");
                ResourceId rid = tryToResourceId(Identifier.tryParse(isTag ? rawSlice.substring(1) : rawSlice));
                if (rid != null) {
                    return new ResourceRef(rid, isTag);
                }
            }
            return unpackFunctionArgumentResult(fnRes);
        }
        if (argValue instanceof ResourceOrTagArgument.Result<?> r) {
            return parsePrintableResourceRef(r.asPrintable());
        }
        //? if <26.4 {
        //if (argValue instanceof ResourceOrTagKeyArgument.Result<?> r) {
        //    return parsePrintableResourceRef(r.asPrintable());
        //}
        //? }
        if (argValue instanceof TagKey<?> tk) {
            ResourceId rid = tryToResourceId(tk.location());
            return rid != null ? new ResourceRef(rid, true) : null;
        }
        return McArgUnpacker.super.unpackResourceOrTag(argValue);
    }

    private static ResourceRef parsePrintableResourceRef(String printable) {
        if (printable == null || printable.isBlank()) return null;
        String trimmed = printable.trim();
        boolean isTag = trimmed.startsWith("#");
        try {
            return new ResourceRef(ResourceId.parse(trimmed), isTag);
        } catch (RuntimeException ex) {
            return null;
        }
    }

    private static ResourceRef unpackFunctionArgumentResult(FunctionArgument.Result res) {
        try {
            Class<?> cls = res.getClass();
            String clsName = cls.getName();
            boolean isTag;
            if (clsName.endsWith("$1")) {
                isTag = true;
            } else if (clsName.endsWith("$2")) {
                isTag = false;
            } else {
                return null;
            }
            for (Field f : cls.getDeclaredFields()) {
                if (Identifier.class.isAssignableFrom(f.getType())) {
                    f.setAccessible(true);
                    Identifier id = (Identifier) f.get(res);
                    if (id != null && !id.getPath().isEmpty()) {
                        return new ResourceRef(ResourceId.of(id.getNamespace(), id.getPath()), isTag);
                    }
                }
            }
        } catch (Throwable t) {
            if (t instanceof VirtualMachineError vme) throw vme;
        }
        return null;
    }

    @Override
    public int unpackSwizzle(Object argValue) {
        if (argValue instanceof Integer i) return i;
        if (argValue instanceof Collection<?> col) {
            int mask = 0;
            for (Object item : col) {
                if (item instanceof Direction.Axis axis) {
                    mask |= switch (axis) {
                        case X -> StateLoc.ALIGN_X;
                        case Y -> StateLoc.ALIGN_Y;
                        case Z -> StateLoc.ALIGN_Z;
                    };
                } else {
                    return -1;
                }
            }
            return mask == 0 ? -1 : mask;
        }
        return -1;
    }

    @Override
    public ScoreArithKind unpackScoreOp(Object argValue) {
        if (argValue instanceof ScoreArithKind k) return k;
        if (!(argValue instanceof OperationArgument.Operation op)) return null;
        try {
            ProbeScore a1 = new ProbeScore(10);
            ProbeScore b1 = new ProbeScore(3);
            op.apply(a1, b1);

            ProbeScore a2 = new ProbeScore(3);
            ProbeScore b2 = new ProbeScore(10);
            op.apply(a2, b2);

            if (a1.val == 13 && b1.val == 3 && a2.val == 13 && b2.val == 10) return ScoreArithKind.ADD;
            if (a1.val == 7 && b1.val == 3 && a2.val == -7 && b2.val == 10) return ScoreArithKind.SUB;
            if (a1.val == 30 && b1.val == 3 && a2.val == 30 && b2.val == 10) return ScoreArithKind.MUL;
            if (a1.val == 3 && b1.val == 3 && a2.val == 0 && b2.val == 10) return ScoreArithKind.DIV;
            if (a1.val == 1 && b1.val == 3 && a2.val == 3 && b2.val == 10) return ScoreArithKind.MOD;
            if (a1.val == 3 && b1.val == 3 && a2.val == 10 && b2.val == 10) return ScoreArithKind.ASSIGN;
            if (a1.val == 3 && b1.val == 3 && a2.val == 3 && b2.val == 10) return ScoreArithKind.MIN;
            if (a1.val == 10 && b1.val == 3 && a2.val == 10 && b2.val == 10) return ScoreArithKind.MAX;
            if (a1.val == 3 && b1.val == 10 && a2.val == 10 && b2.val == 3) return ScoreArithKind.SWAP;
            return null;
        } catch (Throwable t) {
            if (t instanceof VirtualMachineError vme) throw vme;
            return null;
        }
    }

    @Override
    public PredicatePayload unpackPredicateToJson(Object argValue) {
        if (argValue == null) return null;
        if (argValue instanceof PredicatePayload pp) return pp;
        Object unwrapped = argValue;
        //? if >=26.4 {
        if (unwrapped instanceof ValidationWrapper<?> vw) {
            unwrapped = extractValidationWrapperHolder(vw);
            if (unwrapped == null) return null;
        }
        //? }
        if (unwrapped instanceof Holder<?> holder) {
            ResourceId namedId = holder.unwrapKey()
                    .map(rk -> tryToResourceId(rk.identifier()))
                    .orElse(null);
            if (holder.isBound() && holder.value() instanceof LootItemCondition cond) {
                JsonElement json = encodeConditionToJsonElement(cond);
                return PredicatePayload.of(namedId, json, cond);
            }
            return namedId != null ? PredicatePayload.named(namedId) : null;
        }
        if (unwrapped instanceof LootItemCondition cond) {
            JsonElement json = encodeConditionToJsonElement(cond);
            return PredicatePayload.inline(json, cond);
        }
        if (unwrapped instanceof ResourceKey<?> rk) {
            ResourceId rid = tryToResourceId(rk.identifier());
            return rid != null ? PredicatePayload.named(rid) : null;
        }
        if (unwrapped instanceof Identifier id) {
            ResourceId rid = tryToResourceId(id);
            return rid != null ? PredicatePayload.named(rid) : null;
        }
        return null;
    }

    @Override
    public AnchorKind unpackAnchor(Object argValue) {
        if (argValue instanceof EntityAnchorArgument.Anchor a) {
            return a == EntityAnchorArgument.Anchor.EYES ? AnchorKind.EYES : AnchorKind.FEET;
        }
        return McArgUnpacker.super.unpackAnchor(argValue);
    }

    @Override
    public int unpackHeightmapOrdinal(Object argValue) {
        if (argValue instanceof Heightmap.Types t) {
            return switch (t) {
                case WORLD_SURFACE -> 0;
                case MOTION_BLOCKING -> 1;
                case MOTION_BLOCKING_NO_LEAVES -> 2;
                case OCEAN_FLOOR -> 3;
                default -> -1;
            };
        }
        return McArgUnpacker.super.unpackHeightmapOrdinal(argValue);
    }

    @Override
    @Nullable
    public Object decodeResidualPredicate(JsonElement residualJson) {
        if (residualJson == null || residualJson.isJsonNull()) return null;
        try {
            return LootItemCondition.DIRECT_CODEC.parse(jsonOps, residualJson).result().orElse(null);
        } catch (RuntimeException ex) {
            return null;
        }
    }

    @Nullable
    public JsonElement encodeConditionToJsonElement(LootItemCondition condition) {
        try {
            return LootItemCondition.DIRECT_CODEC.encodeStart(jsonOps, condition).result().orElse(null);
        } catch (RuntimeException ex) {
            return null;
        }
    }

    //? if >=26.4 {
    @Nullable
    private static Holder<?> extractValidationWrapperHolder(ValidationWrapper<?> vw) {
        if (vw instanceof AccessorValidationWrapper acc) {
            return acc.mcfjit$getResult();
        }
        try {
            return (Holder<?>) VALIDATION_WRAPPER_RESULT_FIELD.get(vw);
        } catch (Throwable t) {
            if (t instanceof VirtualMachineError vme) throw vme;
            return null;
        }
    }
    //? }

    // ---- 3. Direct Runtime Constructors & Tag Accessors ----

    @Override
    public Object makeVec3Coordinates(double x, boolean relX, double y, boolean relY, double z, boolean relZ, boolean local) {
        if (local) {
            //? if >=26.4 {
            return new LocalCoordinates.XYZ(x, y, z);
            //? } else {
            //return new LocalCoordinates(x, y, z);
            //? }
        }
        return new WorldCoordinates(
                new WorldCoordinate(relX, x),
                new WorldCoordinate(relY, y),
                new WorldCoordinate(relZ, z)
        );
    }

    @Override
    public Object makeVec2Coordinates(double x, boolean relX, double z, boolean relZ) {
        //? if >=26.4 {
        return new WorldCoordinates(
                new WorldCoordinate(relX, x),
                WorldCoordinates.UNUSED,
                new WorldCoordinate(relZ, z)
        );
        //? } else {
        //return new WorldCoordinates(
        //        new WorldCoordinate(relX, x),
        //        new WorldCoordinate(true, 0.0),
        //        new WorldCoordinate(relZ, z)
        //);
        //? }
    }

    @Override
    public Object makeRotation(float yaw, boolean relYaw, float pitch, boolean relPitch) {
        // Vanilla RotationArgument stores (x = pitch, y = yaw, z = UNUSED)!
        //? if >=26.4 {
        return new WorldCoordinates(
                new WorldCoordinate(relPitch, pitch),
                new WorldCoordinate(relYaw, yaw),
                WorldCoordinates.UNUSED
        );
        //? } else {
        //return new WorldCoordinates(
        //        new WorldCoordinate(relPitch, pitch),
        //        new WorldCoordinate(relYaw, yaw),
        //        new WorldCoordinate(true, 0.0)
        //);
        //? }
    }

    @Override
    public Number unwrapNumericTag(Object nbtTag) {
        if (nbtTag instanceof Number n) return n;
        if (nbtTag instanceof ByteTag b) return b.byteValue();
        if (nbtTag instanceof ShortTag s) return s.shortValue();
        if (nbtTag instanceof IntTag i) return i.intValue();
        if (nbtTag instanceof LongTag l) return l.longValue();
        if (nbtTag instanceof FloatTag f) return f.floatValue();
        if (nbtTag instanceof DoubleTag d) return d.doubleValue();
        if (nbtTag instanceof NumericTag nt) return nt.doubleValue();
        return null;
    }

    @Override
    public String unwrapStringTag(Object nbtTag) {
        if (nbtTag instanceof String s) return s;
        if (nbtTag instanceof StringTag st) return st.value();
        return null;
    }

    @Override
    public Object copyCompoundTag(Object nbtTag) {
        return (nbtTag instanceof CompoundTag cmp) ? cmp.copy() : null;
    }

    @Override
    public Object copyNbtTag(Object nbtTag) {
        return (nbtTag instanceof Tag tag) ? tag.copy() : null;
    }

    @Override
    public boolean isValidMacroNbtTag(Object tag) {
        if (tag == null) return false;
        if (tag instanceof Tag mcTag) {
            return isValidMcTagTree(mcTag, 0);
        }
        if (tag instanceof NbtValue nv) {
            return isValidIrNbtTree(nv, 0);
        }
        return true;
    }

    private static boolean isValidMcTagTree(Tag tag, int depth) {
        if (tag instanceof CompoundTag cmp) {
            int nextDepth = depth + 1;
            if (nextDepth > MAX_MACRO_NBT_DEPTH) return false;
            for (String key : cmp.keySet()) {
                if (key == null || key.isEmpty()) return false;
                Tag child = cmp.get(key);
                if (child != null && !isValidMcTagTree(child, nextDepth)) {
                    return false;
                }
            }
            return true;
        }
        if (tag instanceof ListTag list) {
            int nextDepth = depth + 1;
            if (nextDepth > MAX_MACRO_NBT_DEPTH) return false;
            for (int i = 0, n = list.size(); i < n; i++) {
                Tag child = list.get(i);
                if (child != null && !isValidMcTagTree(child, nextDepth)) {
                    return false;
                }
            }
            return true;
        }
        return true;
    }

    private static boolean isValidIrNbtTree(NbtValue val, int depth) {
        if (val instanceof NbtValue.NbtCompound cmp) {
            int nextDepth = depth + 1;
            if (nextDepth > MAX_MACRO_NBT_DEPTH) return false;
            for (Map.Entry<String, NbtValue> entry : cmp.entries().entrySet()) {
                String key = entry.getKey();
                if (key == null || key.isEmpty()) return false;
                NbtValue child = entry.getValue();
                if (child != null && !isValidIrNbtTree(child, nextDepth)) {
                    return false;
                }
            }
            return true;
        }
        if (val instanceof NbtValue.NbtList list) {
            int nextDepth = depth + 1;
            if (nextDepth > MAX_MACRO_NBT_DEPTH) return false;
            List<NbtValue> elems = list.elements();
            for (int i = 0, n = elems.size(); i < n; i++) {
                NbtValue child = elems.get(i);
                if (child != null && !isValidIrNbtTree(child, nextDepth)) {
                    return false;
                }
            }
            return true;
        }
        return true;
    }

    private static boolean isKnownImmutableArgValue(Object parsed) {
        return parsed == OpaqueArgumentRule.NULL_PARSED_VALUE
                || parsed instanceof String
                || parsed instanceof Number
                || parsed instanceof Boolean
                || parsed instanceof Enum<?>
                || parsed instanceof UUID
                || parsed instanceof Identifier
                || parsed instanceof ResourceKey<?>
                || parsed instanceof Holder<?>
                || parsed instanceof TagKey<?>
                || parsed instanceof ResourceId
                || parsed instanceof ScoreRange
                || parsed instanceof DoubleRange
                || parsed instanceof SelectorPlan
                || parsed instanceof CoordExpr
                || parsed instanceof RotExpr
                || parsed instanceof CompiledPath
                || parsed instanceof EntitySelector
                || parsed instanceof NbtPathArgument.NbtPath
                || parsed instanceof MinMaxBounds<?>
                || parsed instanceof Coordinates
                || parsed instanceof FunctionArgument.Result
                || parsed instanceof ScoreHolderArgument.Result
                || parsed instanceof GameProfileArgument.Result
                || parsed instanceof BlockInput
                || parsed instanceof BlockPredicateArgument.Result
                || parsed instanceof ItemInput
                || parsed instanceof ItemPredicateArgument.Result
                || parsed instanceof ResourceOrTagArgument.Result<?>
                //? if <26.4 {
                //|| parsed instanceof ResourceOrTagKeyArgument.Result<?>
                //? }
                || parsed instanceof ParticleOptions
                || parsed instanceof SlotRange
                || parsed instanceof ObjectiveCriteria
                || parsed instanceof Component
                || parsed instanceof OperationArgument.Operation
                || parsed instanceof MessageArgument.Message;
    }

    @Override
    public boolean isMutableArgValue(Object value) {
        if (value == null) return false;
        if (value instanceof Tag
                || value instanceof NbtValue.NbtCompound
                || value instanceof NbtValue.NbtList
                || value instanceof NbtValue.NbtIntArray
                || value instanceof NbtValue.NbtDoubleArray
                || value instanceof EnumSet<?>) {
            return true;
        }
        if (value instanceof NbtValue) {
            return false;
        }
        return !isKnownImmutableArgValue(value);
    }

    @Override
    public Object safeCachedArgValue(Object parsed) {
        if (parsed == null) return null;
        if (parsed instanceof Tag t) return t.copy();
        if (parsed instanceof NbtValue nv) return nv.deepCopy();
        if (parsed instanceof EnumSet<?> es) return es.clone();
        if (isKnownImmutableArgValue(parsed)) {
            return parsed;
        }
        // Fail closed for unknown/modded argument types so mutable objects are never shared by reference!
        return null;
    }

    @Override
    public String stringifyVanillaTag(Object nbtTag) {
        return NbtRuntimeOps.stringifyMacroArg(nbtTag);
    }

    @Override
    public Object permissionCacheKey(Object source) {
        PermissionSet perms;
        if (source instanceof CommandSourceStack css) {
            perms = css.permissions();
        } else if (source instanceof PermissionSetSupplier supplier) {
            perms = supplier.permissions();
        } else if (source instanceof PermissionSet ps) {
            perms = ps;
        } else {
            return null;
        }
        if (perms == null) {
            return PermissionSet.NO_PERMISSIONS;
        }
        return normalizePermissionKey(perms);
    }

    private static Object normalizePermissionKey(PermissionSet perms) {
        if (perms == PermissionSet.NO_PERMISSIONS || perms == PermissionSet.ALL_PERMISSIONS) {
            return perms;
        }
        if (perms instanceof LevelBasedPermissionSet lbs
                && perms == LevelBasedPermissionSet.forLevel(lbs.level())) {
            return lbs.level();
        }
        if (perms instanceof PermissionSetUnion union) {
            Set<Object> members = new HashSet<>();
            for (PermissionSet part : union.getPermissions()) {
                if (part != null) {
                    members.add(normalizePermissionKey(part));
                }
            }
            return Set.copyOf(members);
        }
        return perms;
    }

    @Override
    public Object packNbtValue(NbtValue value) {
        return value != null ? NbtRuntimeOps.irNbtToMcTag(value) : null;
    }

    // ---- Lightweight ProbeScore & Cached Reflection Handles for Non-Mixin Unit Tests ----

    private static final class ProbeScore implements ScoreAccess {
        int val;
        ProbeScore(int v) { this.val = v; }
        @Override public int get() { return val; }
        @Override public void set(int v) { this.val = v; }
        @Override public boolean locked() { return false; }
        @Override public void unlock() {}
        @Override public void lock() {}
        @Override public Component display() { return null; }
        @Override public void display(Component display) {}
        @Override public void numberFormatOverride(NumberFormat format) {}
    }

    private static Field declaredField(Class<?> cls, String name) {
        try {
            Field f = cls.getDeclaredField(name);
            f.setAccessible(true);
            return f;
        } catch (ReflectiveOperationException e) {
            return null;
        }
    }

    private static final Field ES_PREDICATES = declaredField(EntitySelector.class, "contextFreePredicates");
    private static final Field ES_RANGE = declaredField(EntitySelector.class, "range");
    private static final Field ES_AABB = declaredField(EntitySelector.class, "aabb");
    private static final Field ES_POSITION = declaredField(EntitySelector.class, "position");
    private static final Field ES_PLAYER_NAME = declaredField(EntitySelector.class, "playerName");
    private static final Field ES_UUID = declaredField(EntitySelector.class, "entityUUID");
    private static final Field ES_ORDER = declaredField(EntitySelector.class, "order");
    private static final Field ES_TYPE = declaredField(EntitySelector.class, "type");
    private static final Field SH_SELECTOR_FIELD = declaredField(ScoreHolderArgument.SelectorResult.class, "selector");
    private static final Field BLOCK_INPUT_TAG_FIELD = declaredField(BlockInput.class, "tag");
    //? if >=26.4 {
    private static final Field VALIDATION_WRAPPER_RESULT_FIELD = declaredField(ValidationWrapper.class, "result");
    //? }
}
