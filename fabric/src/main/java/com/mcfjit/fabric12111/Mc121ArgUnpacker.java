package com.mcfjit.fabric12111;

import com.google.gson.JsonElement;
import com.mcfjit.fabric12111.mixin.AccessorBlockInput;
import com.mcfjit.fabric12111.mixin.AccessorLocalCoordinates;
import com.mcfjit.fabric12111.mixin.AccessorScoreHolderSelectorResult;
import com.mcfjit.fabric12111.mixin.AccessorWorldCoordinate;
import com.mcfjit.fabric12111.mixin.AccessorWorldCoordinates;
import com.mcfjit.frontend.ArgSpanKind;
import com.mcfjit.frontend.McArgUnpacker;
import com.mcfjit.frontend.packrat.brigadier.OpaqueArgumentRule;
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
import com.mcfjit.ir.model.StateLoc;
import com.mcfjit.runtime.BoundedIdentityCache;
import com.mojang.brigadier.arguments.ArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.context.ContextChain;
import com.mojang.brigadier.context.ParsedCommandNode;
import com.mojang.brigadier.context.StringRange;
import com.mojang.brigadier.tree.ArgumentCommandNode;
import com.mojang.datafixers.util.Either;
import com.mojang.serialization.DataResult;
import com.mojang.serialization.DynamicOps;
import com.mojang.serialization.JsonOps;
import net.minecraft.advancements.criterion.MinMaxBounds;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.arguments.*;
import net.minecraft.commands.arguments.blocks.BlockInput;
import net.minecraft.commands.arguments.blocks.BlockPredicateArgument;
import net.minecraft.commands.arguments.blocks.BlockStateArgument;
import net.minecraft.commands.arguments.coordinates.*;
import net.minecraft.commands.arguments.item.FunctionArgument;
import net.minecraft.commands.arguments.item.ItemArgument;
import net.minecraft.commands.arguments.item.ItemInput;
import net.minecraft.commands.arguments.item.ItemPredicateArgument;
import net.minecraft.commands.arguments.selector.EntitySelector;
import net.minecraft.commands.arguments.selector.EntitySelectorParser;
import net.minecraft.core.Direction;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderSet;
import net.minecraft.core.particles.ParticleOptions;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.*;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.numbers.NumberFormat;
import net.minecraft.resources.ResourceKey;
//? if >=1.21.11 {
import net.minecraft.server.permissions.LevelBasedPermissionSet;
import net.minecraft.server.permissions.PermissionSet;
import net.minecraft.server.permissions.PermissionSetSupplier;
import net.minecraft.server.permissions.PermissionSetUnion;
//? }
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
import java.text.DecimalFormat;
import java.text.DecimalFormatSymbols;
import java.util.*;
import java.util.function.Function;

/**
 * Thin MC 1.21.1–1.21.11 {@link McArgUnpacker} SPI implementation bridging live Brigadier
 * parsed arguments and Minecraft NBT tags to {@code :mcf-brigadier-frontend} &amp; {@code :mcf-ir}
 * without shadow parsing (ADR-1 &amp; ADR-8).
 */
public final class Mc121ArgUnpacker implements McArgUnpacker {

    private static final ThreadLocal<DecimalFormat> TL_DECIMAL_FORMAT = ThreadLocal.withInitial(() -> {
        DecimalFormat df = new DecimalFormat("#", DecimalFormatSymbols.getInstance(Locale.ROOT));
        df.setMaximumFractionDigits(15);
        return df;
    });

    /** Sentinel collection used to identify the wildcard {@code *} lambda in {@link ScoreHolderArgument}. */
    private static final List<net.minecraft.world.scores.ScoreHolder> WILDCARD_SENTINEL =
            List.of(net.minecraft.world.scores.ScoreHolder.forNameOnly("\0__mcfjit_wildcard__\0"));

    /** Shared word ArgumentType returned by {@link #unwrapBrigadierArgumentType} for {@link ObjectiveArgument}. */
    private static final StringArgumentType UNWRAPPED_WORD = StringArgumentType.word();

    // Non-Mixin JUnit fallback reflection handles ONLY.
    // Production Fabric runtime uses Fabric-remapped @Accessor Mixins (AccessorBlockInput,
    // AccessorScoreHolderSelectorResult, AccessorWorldCoordinates, AccessorWorldCoordinate,
    // AccessorLocalCoordinates) so Intermediary remapping NEVER fails.
    private static final Field F_SELECTOR_RESULT_SELECTOR = findField(ScoreHolderArgument.SelectorResult.class, "selector");
    private static final Field F_BLOCK_INPUT_TAG = findField(BlockInput.class, "tag");
    //? if <1.21.11 {
    //private static final Field F_WORLD_COORD_X = findField(WorldCoordinates.class, "x");
    //private static final Field F_WORLD_COORD_Y = findField(WorldCoordinates.class, "y");
    //private static final Field F_WORLD_COORD_Z = findField(WorldCoordinates.class, "z");
    //private static final Field F_WORLD_COORD_VAL = findField(WorldCoordinate.class, "value");
    //private static final Field F_LOCAL_COORD_LEFT = findField(LocalCoordinates.class, "left");
    //private static final Field F_LOCAL_COORD_UP = findField(LocalCoordinates.class, "up");
    //private static final Field F_LOCAL_COORD_FORWARDS = findField(LocalCoordinates.class, "forwards");
    //? }
    private static final Field F_ES_PLAYER_NAME = findField(EntitySelector.class, "playerName");
    private static final Field F_ES_ENTITY_UUID = findField(EntitySelector.class, "entityUUID");
    private static final Field F_ES_PREDS = findField(EntitySelector.class, "contextFreePredicates");
    private static final Field F_ES_RANGE = findField(EntitySelector.class, "range");
    private static final Field F_ES_AABB = findField(EntitySelector.class, "aabb");
    private static final Field F_ES_POSITION = findField(EntitySelector.class, "position");
    private static final Field F_ES_TYPE = findField(EntitySelector.class, "type");
    private static final Field F_ES_ORDER = findField(EntitySelector.class, "order");
    private static final Vec3 PROBE_POS_A = new Vec3(1.0, 2.0, 3.0);
    private static final Vec3 PROBE_POS_B = new Vec3(4.0, 5.0, 6.0);
    private static final int MAX_NBT_MACRO_DEPTH = 512;
    private static final BoundedIdentityCache<ArgumentType<?>, Boolean> CENTER_CORRECT_CACHE =
            new BoundedIdentityCache<>(256);
    private static final BoundedIdentityCache<ArgumentType<?>, Boolean> PLAYERS_ONLY_CACHE =
            new BoundedIdentityCache<>(256);

    private final DynamicOps<JsonElement> predicateJsonOps;
    @Nullable
    private final IdentityHashMap<Object, String> rawSliceIndex;

    public Mc121ArgUnpacker() {
        this(JsonOps.INSTANCE, null);
    }

    public Mc121ArgUnpacker(@Nullable DynamicOps<JsonElement> predicateJsonOps) {
        this(predicateJsonOps, null);
    }

    private Mc121ArgUnpacker(
            @Nullable DynamicOps<JsonElement> predicateJsonOps,
            @Nullable IdentityHashMap<Object, String> rawSliceIndex
    ) {
        this.predicateJsonOps = predicateJsonOps != null ? predicateJsonOps : JsonOps.INSTANCE;
        this.rawSliceIndex = rawSliceIndex;
    }

    /**
     * Returns a scoped view of this unpacker carrying a non-static per-lift raw source slice index
     * extracted from Brigadier {@link ParsedCommandNode} ranges (enables zero-reflection unpacking
     * of opaque Vanilla lambdas such as {@code ScoreHolderArgument} and {@code FunctionArgument}
     * both under Fabric and in standalone JUnit tests).
     */
    public Mc121ArgUnpacker withSliceIndex(IdentityHashMap<Object, String> sliceIndex) {
        return new Mc121ArgUnpacker(this.predicateJsonOps, sliceIndex);
    }

    /** Populates {@code out} with {@code argValue -> rawSlice} from every stage of a plain {@link ContextChain}. */
    public static <S> void indexPlainChainSlices(ContextChain<S> chain, IdentityHashMap<Object, String> out) {
        ContextChain<S> cur = chain;
        while (cur != null) {
            CommandContext<S> ctx = cur.getTopContext();
            String input = ctx.getInput();
            if (input != null) {
                for (ParsedCommandNode<S> pn : ctx.getNodes()) {
                    if (pn.getNode() instanceof ArgumentCommandNode<S, ?> argNode) {
                        Object val = safeGetArg(ctx, argNode.getName());
                        if (val != null) {
                            String slice = sliceRange(input, pn.getRange());
                            if (slice != null) {
                                out.put(val, slice);
                            }
                        }
                    }
                }
            }
            cur = cur.nextStage();
        }
    }

    private static String sliceRange(String input, StringRange range) {
        if (input == null || range == null) return null;
        int s = range.getStart();
        int e = range.getEnd();
        if (s < 0 || e > input.length() || s > e) return null;
        return input.substring(s, e);
    }

    private static <S> Object safeGetArg(CommandContext<S> ctx, String name) {
        try {
            return ctx.getArgument(name, Object.class);
        } catch (IllegalArgumentException ignored) {
            return null;
        }
    }

    @Nullable
    private String rawSliceOf(Object argValue) {
        return rawSliceIndex != null ? rawSliceIndex.get(argValue) : null;
    }

    // ---- 1. ArgumentType Span Classification ----

    @Override
    public ArgSpanKind classifyArgumentType(ArgumentType<?> type) {
        if (type == null) return ArgSpanKind.UNKNOWN;
        if (type instanceof Vec3Argument || type instanceof BlockPosArgument) {
            return ArgSpanKind.VEC3_OR_BLOCKPOS;
        }
        if (type instanceof Vec2Argument || type instanceof ColumnPosArgument || type instanceof RotationArgument) {
            return ArgSpanKind.VEC2_OR_ROT;
        }
        if (type instanceof EntityArgument || type instanceof GameProfileArgument || type instanceof ScoreHolderArgument) {
            return ArgSpanKind.ENTITY_SELECTOR;
        }
        if (type instanceof CompoundTagArgument || type instanceof NbtTagArgument) {
            return ArgSpanKind.COMPOUND_OR_NBT;
        }
        if (type instanceof NbtPathArgument) {
            return ArgSpanKind.NBT_PATH;
        }
        if (type instanceof BlockStateArgument || type instanceof BlockPredicateArgument
                || type instanceof ItemArgument || type instanceof ItemPredicateArgument
                || type instanceof ParticleArgument) {
            return ArgSpanKind.BLOCK_OR_ITEM;
        }
        if (type instanceof MessageArgument) {
            return ArgSpanKind.GREEDY_TAIL;
        }
        if (type instanceof ObjectiveArgument
                || type instanceof ObjectiveCriteriaArgument
                || type instanceof OperationArgument
                || type instanceof RangeArgument.Ints
                || type instanceof RangeArgument.Floats
                || type instanceof DimensionArgument
                || type instanceof EntityAnchorArgument
                || type instanceof HeightmapTypeArgument
                || type instanceof SwizzleArgument
                || type instanceof net.minecraft.commands.arguments.IdentifierArgument
                || type instanceof FunctionArgument
                || type instanceof ResourceArgument<?>
                || type instanceof ResourceKeyArgument<?>
                || type instanceof ResourceOrTagArgument<?>
                || type instanceof ResourceOrTagKeyArgument<?>
                || type instanceof ColorArgument
                || type instanceof GameModeArgument
                || type instanceof ScoreboardSlotArgument
                || type instanceof SlotArgument
                || type instanceof SlotsArgument
                || type instanceof TeamArgument
                || type instanceof TimeArgument
                || type instanceof UuidArgument
                || type instanceof AngleArgument
                || type instanceof TemplateMirrorArgument
                || type instanceof TemplateRotationArgument
                || type instanceof StringRepresentableArgument<?>) {
            return ArgSpanKind.SCALAR_SINGLE_WORD;
        }
        //? if >=1.21.6 {
        if (type instanceof WaypointArgument) {
            return ArgSpanKind.ENTITY_SELECTOR;
        }
        if (type instanceof HexColorArgument) {
            return ArgSpanKind.SCALAR_SINGLE_WORD;
        }
        //? }
        //? if >=1.21.5 {
        if (type instanceof ResourceSelectorArgument<?>) {
            return ArgSpanKind.SCALAR_SINGLE_WORD;
        }
        //? }
        // ComponentArgument, StyleArgument, ResourceOrIdArgument, and unknown/modded types fail closed!
        return ArgSpanKind.UNKNOWN;
    }

    @Override
    public ArgumentType<?> unwrapBrigadierArgumentType(ArgumentType<?> type) {
        // ObjectiveArgument.parse(StringReader) is literally reader.readUnquotedString(),
        // identical to StringArgumentType.word(). Unwrapping it preserves Packrat's custom MC_OBJECTIVE
        // rule while allowing SpineStageExtractor to bind HoleKind.SINGLE_WORD (ValueType.STRING) so
        // dynamic objective holes stay in zero-alloc unboxed register mode (P1-B1 parity).
        if (type instanceof ObjectiveArgument) {
            return UNWRAPPED_WORD;
        }
        return type;
    }

    @Override
    public boolean isCoordinatesArgumentType(ArgumentType<?> type) {
        return type instanceof Vec3Argument || type instanceof BlockPosArgument;
    }

    @Override
    public boolean isRotationArgumentType(ArgumentType<?> type) {
        return type instanceof RotationArgument;
    }

    @Override
    public boolean isCompoundTagOnlyType(ArgumentType<?> type) {
        return type instanceof CompoundTagArgument;
    }

    @Override
    public boolean requiresCenterCorrect(ArgumentType<?> type) {
        if (!(type instanceof Vec3Argument || type instanceof Vec2Argument)) {
            return false;
        }
        Boolean cached = CENTER_CORRECT_CACHE.get(type);
        if (cached != null) {
            return cached;
        }
        boolean result = computeRequiresCenterCorrect(type);
        CENTER_CORRECT_CACHE.put(type, result);
        return result;
    }

    private boolean computeRequiresCenterCorrect(ArgumentType<?> type) {
        if (type instanceof Vec3Argument v3) {
            try {
                CoordExpr probe = unpackCoordinates(v3.parse(new com.mojang.brigadier.StringReader("0 0 0")));
                return probe != null && probe.x().value() == 0.5;
            } catch (Exception ignored) {
                return true;
            }
        }
        if (type instanceof Vec2Argument v2) {
            try {
                CoordExpr probe = unpackCoordinates(v2.parse(new com.mojang.brigadier.StringReader("0 0")));
                return probe != null && probe.x().value() == 0.5;
            } catch (Exception ignored) {
                return true;
            }
        }
        return false;
    }

    @Override
    public boolean isIntCoordsArgumentType(ArgumentType<?> type) {
        return type instanceof ColumnPosArgument || type instanceof BlockPosArgument;
    }

    @Override
    public boolean isPlayersOnlyEntityArgumentType(ArgumentType<?> type) {
        if (type instanceof GameProfileArgument) return true;
        if (!(type instanceof EntityArgument ea)) return false;
        Boolean cached = PLAYERS_ONLY_CACHE.get(ea);
        if (cached != null) {
            return cached;
        }
        boolean result;
        try {
            ea.parse(new com.mojang.brigadier.StringReader("@e[limit=1]"));
            result = false;
        } catch (Exception ignored) {
            result = true;
        }
        PLAYERS_ONLY_CACHE.put(ea, result);
        return result;
    }

    @Override
    public boolean isScoreHolderArgumentType(ArgumentType<?> type) {
        return type instanceof ScoreHolderArgument;
    }

    // ---- 2. Typed Argument Extractors ----

    @Override
    public CoordExpr unpackCoordinates(Object argValue) {
        if (argValue instanceof CoordExpr ce) return ce;
        if (argValue instanceof LocalCoordinates lc) {
            if ((Object) lc instanceof AccessorLocalCoordinates acc) {
                return new CoordExpr(
                        CoordExpr.CoordComponent.local(acc.mcfjit$getLeft()),
                        CoordExpr.CoordComponent.local(acc.mcfjit$getUp()),
                        CoordExpr.CoordComponent.local(acc.mcfjit$getForwards())
                );
            }
            //? if >=1.21.11 {
            return new CoordExpr(
                    CoordExpr.CoordComponent.local(lc.left()),
                    CoordExpr.CoordComponent.local(lc.up()),
                    CoordExpr.CoordComponent.local(lc.forwards())
            );
            //? } else {
            //Double left = readDoubleField(lc, F_LOCAL_COORD_LEFT);
            //Double up = readDoubleField(lc, F_LOCAL_COORD_UP);
            //Double fwd = readDoubleField(lc, F_LOCAL_COORD_FORWARDS);
            //if (left == null || up == null || fwd == null) return null;
            //return new CoordExpr(
            //        CoordExpr.CoordComponent.local(left),
            //        CoordExpr.CoordComponent.local(up),
            //        CoordExpr.CoordComponent.local(fwd)
            //);
            //? }
        }
        if (argValue instanceof WorldCoordinates wc) {
            WorldCoordinate cx = getWorldCoordAxis(wc, 0);
            WorldCoordinate cy = getWorldCoordAxis(wc, 1);
            WorldCoordinate cz = getWorldCoordAxis(wc, 2);
            if (cx == null || cy == null || cz == null) return null;
            return new CoordExpr(toCoordComp(cx), toCoordComp(cy), toCoordComp(cz));
        }
        return null;
    }

    @Override
    public RotExpr unpackRotation(Object argValue) {
        if (argValue instanceof RotExpr re) return re;
        if (argValue instanceof WorldCoordinates wc) {
            // Exact Vanilla RotationArgument.parse mapping:
            //   WorldCoordinates.x = pitch (2nd token), WorldCoordinates.y = yaw (1st token)!
            WorldCoordinate pitchCoord = getWorldCoordAxis(wc, 0);
            WorldCoordinate yawCoord = getWorldCoordAxis(wc, 1);
            if (pitchCoord == null || yawCoord == null) return null;
            return new RotExpr(
                    new RotExpr.RotComponent((float) getWorldCoordVal(yawCoord), isWorldCoordRelative(yawCoord), null),
                    new RotExpr.RotComponent((float) getWorldCoordVal(pitchCoord), isWorldCoordRelative(pitchCoord), null)
            );
        }
        return null;
    }

    private static CoordExpr.CoordComponent toCoordComp(WorldCoordinate c) {
        double v = getWorldCoordVal(c);
        return isWorldCoordRelative(c) ? CoordExpr.CoordComponent.relative(v) : CoordExpr.CoordComponent.absolute(v);
    }

    @Nullable
    static WorldCoordinate getWorldCoordAxis(WorldCoordinates wc, int axis) {
        if ((Object) wc instanceof AccessorWorldCoordinates acc) {
            return switch (axis) {
                case 0 -> acc.mcfjit$getX();
                case 1 -> acc.mcfjit$getY();
                case 2 -> acc.mcfjit$getZ();
                default -> null;
            };
        }
        //? if >=1.21.11 {
        return switch (axis) {
            case 0 -> wc.x();
            case 1 -> wc.y();
            case 2 -> wc.z();
            default -> null;
        };
        //? } else {
        //Field f = switch (axis) {
        //    case 0 -> F_WORLD_COORD_X;
        //    case 1 -> F_WORLD_COORD_Y;
        //    case 2 -> F_WORLD_COORD_Z;
        //    default -> null;
        //};
        //return (WorldCoordinate) readField(wc, f);
        //? }
    }

    private static boolean isWorldCoordRelative(WorldCoordinate c) {
        if ((Object) c instanceof AccessorWorldCoordinate acc) {
            return acc.mcfjit$isRelative();
        }
        return c.isRelative();
    }

    private static double getWorldCoordVal(WorldCoordinate c) {
        if ((Object) c instanceof AccessorWorldCoordinate acc) {
            return acc.mcfjit$getValue();
        }
        //? if >=1.21.11 {
        return c.value();
        //? } else {
        //Double v = readDoubleField(c, F_WORLD_COORD_VAL);
        //return v != null ? v : c.get(0.0);
        //? }
    }

    @Override
    public SelectorPlan unpackEntitySelector(Object argValue) {
        return unpackEntitySelector(argValue, null);
    }

    @Override
    public SelectorPlan unpackEntitySelector(Object argValue, @Nullable String rawSlice) {
        if (argValue instanceof SelectorPlan sp) return sp;
        if (!(argValue instanceof EntitySelector es)) return null;

        // 1. Mixin-captured exact raw selector text (primary path in Fabric runtime)
        if (es instanceof RawSelectorAccess rsa) {
            String raw = rsa.mcfjit$getRawSelector();
            if (raw != null && !raw.isEmpty()) {
                return safeParseSelectorPlan(raw);
            }
        }
        // 2. Caller-provided exact Brigadier ParsedCommandNode slice (e.g. Packrat Tier-4 lifting)
        if (rawSlice != null && !rawSlice.isEmpty()) {
            return safeParseSelectorPlan(rawSlice);
        }
        // 3. Scoped Brigadier ParsedCommandNode slice index (zero-reflection fallback for JUnit / lifting)
        String slice = rawSliceOf(es);
        if (slice != null && !slice.isEmpty()) {
            return safeParseSelectorPlan(slice);
        }
        // 4. Direct field reconstruction for simple selectors without opaque predicates
        return reconstructSimpleSelector(es);
    }

    @Nullable
    private static SelectorPlan safeParseSelectorPlan(String raw) {
        try {
            return SelectorPlan.parse(raw);
        } catch (RuntimeException ex) {
            return null;
        }
    }

    @Nullable
    @SuppressWarnings("unchecked")
    private static SelectorPlan reconstructSimpleSelector(EntitySelector es) {
        // Fail closed if reflective fields are unavailable (e.g. Intermediary without RawSelectorAccess/slice)
        if (F_ES_PLAYER_NAME == null || F_ES_ENTITY_UUID == null || F_ES_PREDS == null
                || F_ES_RANGE == null || F_ES_AABB == null || F_ES_POSITION == null
                || F_ES_TYPE == null || F_ES_ORDER == null) {
            return null;
        }
        String playerName = (String) readField(es, F_ES_PLAYER_NAME);
        if (playerName != null) {
            return safeParseSelectorPlan(playerName);
        }
        UUID uuid = (UUID) readField(es, F_ES_ENTITY_UUID);
        if (uuid != null) {
            return safeParseSelectorPlan(uuid.toString());
        }
        List<?> preds = (List<?>) readField(es, F_ES_PREDS);
        Object aabb = readField(es, F_ES_AABB);
        MinMaxBounds.Doubles range = (MinMaxBounds.Doubles) readField(es, F_ES_RANGE);
        Object typeTest = readField(es, F_ES_TYPE);
        boolean hasRange = range != null && !range.isAny();
        boolean hasPreds = preds != null && !preds.isEmpty();
        if (hasPreds || aabb != null) {
            return null; // Opaque predicates or bounding box without raw text -> fail closed!
        }
        Function<Vec3, Vec3> posFn = (Function<Vec3, Vec3>) readField(es, F_ES_POSITION);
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
        // Check entity type constraint faithfully
        String typeClause = null;
        if (!es.includesEntities()) {
            if (typeTest != net.minecraft.world.entity.EntityType.PLAYER) {
                return null;
            }
        } else if (typeTest instanceof net.minecraft.world.entity.EntityType<?> et) {
            var id = BuiltInRegistries.ENTITY_TYPE.getKey(et);
            typeClause = "type=" + id;
        } else if (typeTest != null && typeTest.getClass().getEnclosingClass() != EntitySelector.class) {
            return null;
        }
        int limit = es.getMaxResults();
        if (limit <= 0) {
            return null;
        }
        Object order = readField(es, F_ES_ORDER);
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
            String lo = range.min().map(Object::toString).orElse("");
            String hi = range.max().map(Object::toString).orElse("");
            args.add("distance=" + lo + ".." + hi);
        }
        boolean implicitLimitOne = base.equals("@p") || base.equals("@r") || base.equals("@n");
        if (limit < EntitySelector.INFINITE && !(implicitLimitOne && limit == 1)) {
            args.add("limit=" + limit);
        }
        String raw = args.isEmpty() ? base : (base + "[" + String.join(",", args) + "]");
        return safeParseSelectorPlan(raw);
    }

    @Override
    public ScoreHolder unpackScoreHolders(Object argValue) {
        return unpackScoreHolders(argValue, null);
    }

    @Override
    public ScoreHolder unpackScoreHolders(Object argValue, @Nullable String rawSlice) {
        if (argValue instanceof ScoreHolder sh) return sh;
        if (argValue instanceof ScoreHolderArgument.SelectorResult sr) {
            String slice = (rawSlice != null && !rawSlice.isEmpty()) ? rawSlice : rawSliceOf(sr);
            SelectorPlan plan = (slice != null && !slice.isEmpty()) ? safeParseSelectorPlan(slice) : null;
            if (plan == null) {
                EntitySelector sel = null;
                if (sr instanceof AccessorScoreHolderSelectorResult acc) {
                    sel = acc.mcfjit$getSelector();
                } else if (F_SELECTOR_RESULT_SELECTOR != null) {
                    sel = (EntitySelector) readField(sr, F_SELECTOR_RESULT_SELECTOR);
                }
                if (sel != null) {
                    plan = unpackEntitySelector(sel, rawSlice);
                }
            }
            if (plan == null) return null;
            return plan.isSelfOnly() ? ScoreHolder.SELF : new ScoreHolder.Selected(plan);
        }
        String slice = (rawSlice != null && !rawSlice.isEmpty()) ? rawSlice : rawSliceOf(argValue);
        if (slice != null && !slice.isEmpty()) {
            if (slice.startsWith("@")) {
                SelectorPlan plan = safeParseSelectorPlan(slice);
                if (plan == null) return null;
                return plan.isSelfOnly() ? ScoreHolder.SELF : new ScoreHolder.Selected(plan);
            }
            return new ScoreHolder.Named(slice);
        }
        if (argValue instanceof ScoreHolderArgument.Result res) {
            // Probe non-selector Vanilla lambdas safely without needing a MinecraftServer:
            // - `*` returns WILDCARD_SENTINEL from the supplier
            // - `#fake` returns List.of(ScoreHolder.forNameOnly("#fake")) without touching source
            // - player/UUID lambdas capture List<ScoreHolder> as synthetic field arg$2
            try {
                Collection<net.minecraft.world.scores.ScoreHolder> probed = res.getNames(null, () -> WILDCARD_SENTINEL);
                if (probed == WILDCARD_SENTINEL) {
                    return new ScoreHolder.Named("*");
                }
                if (probed != null && probed.size() == 1) {
                    net.minecraft.world.scores.ScoreHolder h = probed.iterator().next();
                    if (h != null && h.getScoreboardName() != null) {
                        return new ScoreHolder.Named(h.getScoreboardName());
                    }
                }
            } catch (NullPointerException expectedForPlayerOrUuidLambda) {
                // Inspect captured List<ScoreHolder> on player/UUID ScoreHolderArgument lambda
                for (Field f : res.getClass().getDeclaredFields()) {
                    try {
                        f.setAccessible(true);
                        Object v = f.get(res);
                        if (v instanceof List<?> list && list.size() == 1
                                && list.get(0) instanceof net.minecraft.world.scores.ScoreHolder sh) {
                            return new ScoreHolder.Named(sh.getScoreboardName());
                        }
                    } catch (ReflectiveOperationException ignored) {
                    }
                }
            } catch (Exception ignored) {
                return null;
            }
        }
        if (argValue instanceof net.minecraft.world.scores.ScoreHolder mcHolder) {
            return new ScoreHolder.Named(mcHolder.getScoreboardName());
        }
        if (argValue instanceof String s && !s.isEmpty()) {
            return new ScoreHolder.Named(s);
        }
        return null;
    }

    @Override
    public ScoreRange unpackIntRange(Object argValue) {
        if (argValue instanceof ScoreRange sr) return sr;
        if (argValue instanceof MinMaxBounds.Ints ints) {
            Integer min = ints.min().orElse(null);
            Integer max = ints.max().orElse(null);
            return new ScoreRange(min, max);
        }
        return null;
    }

    @Override
    public DoubleRange unpackDoubleRange(Object argValue) {
        if (argValue instanceof DoubleRange dr) return dr;
        if (argValue instanceof MinMaxBounds.Doubles dbls) {
            Double min = dbls.min().orElse(null);
            Double max = dbls.max().orElse(null);
            return new DoubleRange(min, max);
        }
        return null;
    }

    @Override
    public NbtValue unpackNbtTag(Object argValue) {
        if (argValue instanceof NbtValue nv) return nv;
        if (argValue instanceof Tag tag) {
            return mcTagToIrNbt(tag);
        }
        return null;
    }

    @Nullable
    static NbtValue mcTagToIrNbt(Tag tag) {
        if (tag == null) return null;
        if (tag instanceof ByteTag bt) return new NbtValue.NbtByte(NbtRuntimeOps.tagByte(bt));
        if (tag instanceof ShortTag st) return new NbtValue.NbtShort(NbtRuntimeOps.tagShort(st));
        if (tag instanceof IntTag it) return new NbtValue.NbtInt(NbtRuntimeOps.tagInt(it));
        if (tag instanceof LongTag lt) return new NbtValue.NbtLong(NbtRuntimeOps.tagLong(lt));
        if (tag instanceof FloatTag ft) return new NbtValue.NbtFloat(NbtRuntimeOps.tagFloat(ft));
        if (tag instanceof DoubleTag dt) return new NbtValue.NbtDouble(NbtRuntimeOps.tagDouble(dt));
        if (tag instanceof StringTag st) return new NbtValue.NbtString(NbtRuntimeOps.tagString(st));
        if (tag instanceof ByteArrayTag ba) return NbtValue.NbtList.byteArray(ba.getAsByteArray());
        if (tag instanceof IntArrayTag ia) return new NbtValue.NbtIntArray(ia.getAsIntArray().clone());
        if (tag instanceof LongArrayTag la) return NbtValue.NbtList.longArray(la.getAsLongArray());
        if (tag instanceof CompoundTag cmp) {
            Map<String, NbtValue> entries = new LinkedHashMap<>(cmp.size());
            for (String k : NbtRuntimeOps.compoundKeys(cmp)) {
                NbtValue child = mcTagToIrNbt(cmp.get(k));
                if (child == null) return null;
                entries.put(k, child);
            }
            return new NbtValue.NbtCompound(entries);
        }
        if (tag instanceof ListTag lt) {
            List<NbtValue> elems = new ArrayList<>(lt.size());
            for (int i = 0; i < lt.size(); i++) {
                NbtValue child = mcTagToIrNbt(lt.get(i));
                if (child == null) return null;
                elems.add(child);
            }
            return new NbtValue.NbtList(elems);
        }
        // EndTag or unknown tag -> fail closed!
        return null;
    }

    @Override
    public CompiledPath unpackNbtPath(Object argValue) {
        if (argValue instanceof CompiledPath cp) return cp;
        if (argValue instanceof NbtPathArgument.NbtPath path) {
            try {
                return CompiledPath.parse(path.asString());
            } catch (RuntimeException ex) {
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
    @SuppressWarnings("unchecked")
    public BlockMatcher unpackBlockMatcher(Object argValue, @Nullable String rawSlice) {
        if (argValue instanceof BlockMatcher bm) return bm;
        if (argValue instanceof BlockPredicateArgument.Result res) {
            if (res.requiresNbt()) {
                return null; // Block-entity NBT predicates fail closed to Vanilla UnboundEntryAction!
            }
            String slice = (rawSlice != null && !rawSlice.isEmpty()) ? rawSlice : rawSliceOf(res);
            if (slice != null && !slice.isEmpty()) {
                try {
                    return BlockMatcher.parse(slice);
                } catch (RuntimeException ignored) {
                    return null;
                }
            }
            // Direct field inspection fallback (BlockPredicate / TagPredicate) when called outside slice index
            return unpackBlockPredicateReflective(res);
        }
        if (argValue instanceof BlockInput bi) {
            return unpackBlockInput(bi, F_BLOCK_INPUT_TAG);
        }
        return null;
    }

    @Override
    public boolean isBlockPredicate(Object argValue) {
        return argValue instanceof BlockPredicateArgument.Result;
    }

    @Override
    public boolean isBlockPredicateArgumentType(ArgumentType<?> type) {
        return type instanceof BlockPredicateArgument;
    }

    @Nullable
    static BlockMatcher unpackBlockInput(BlockInput bi, @Nullable Field fallbackTagField) {
        if (bi instanceof AccessorBlockInput acc) {
            if (acc.mcfjit$getTag() != null) return null;
            return blockStateToMatcher(acc.mcfjit$getState(), acc.mcfjit$getProperties());
        }
        // Non-Mixin JUnit fallback ONLY: fail CLOSED if NBT tag field cannot be verified!
        if (fallbackTagField == null) return null;
        try {
            if (fallbackTagField.get(bi) != null) return null;
        } catch (ReflectiveOperationException ignored) {
            return null;
        }
        return blockStateToMatcher(bi.getState(), bi.getDefinedProperties());
    }

    @Nullable
    @SuppressWarnings("unchecked")
    static BlockMatcher unpackBlockPredicateReflective(BlockPredicateArgument.Result res) {
        Class<?> cls = res.getClass();
        BlockState foundState = null;
        Set<Property<?>> foundProps = null;
        HolderSet<Block> foundTag = null;
        Map<String, String> foundVague = null;
        try {
            for (Field f : cls.getDeclaredFields()) {
                Class<?> ft = f.getType();
                if (BlockState.class.isAssignableFrom(ft)) {
                    f.setAccessible(true);
                    foundState = (BlockState) f.get(res);
                } else if (Set.class.isAssignableFrom(ft)) {
                    f.setAccessible(true);
                    foundProps = (Set<Property<?>>) f.get(res);
                } else if (HolderSet.class.isAssignableFrom(ft)) {
                    f.setAccessible(true);
                    foundTag = (HolderSet<Block>) f.get(res);
                } else if (Map.class.isAssignableFrom(ft)) {
                    f.setAccessible(true);
                    foundVague = (Map<String, String>) f.get(res);
                }
            }
            if (foundState != null) {
                return blockStateToMatcher(foundState, foundProps);
            }
            if (foundTag != null) {
                Optional<TagKey<Block>> tk = foundTag.unwrapKey();
                if (tk.isEmpty()) return null;
                ResourceId rid = McIds.toResourceId(tk.get().location());
                return new BlockMatcher(rid, true, foundVague == null ? Map.of() : Map.copyOf(foundVague));
            }
        } catch (ReflectiveOperationException ignored) {
        }
        return null;
    }

    private static BlockMatcher blockStateToMatcher(BlockState state, Set<Property<?>> definedProps) {
        var key = BuiltInRegistries.BLOCK.getKey(state.getBlock());
        ResourceId rid = McIds.toResourceId(key);
        if (definedProps == null || definedProps.isEmpty()) {
            return new BlockMatcher(rid, false, Map.of());
        }
        Map<String, String> propMap = new LinkedHashMap<>(definedProps.size());
        for (Property<?> p : definedProps) {
            propMap.put(p.getName(), propertyValueName(state, p));
        }
        return new BlockMatcher(rid, false, propMap);
    }

    private static <T extends Comparable<T>> String propertyValueName(BlockState state, Property<T> prop) {
        return prop.getName(state.getValue(prop));
    }

    @Override
    public boolean allowsHeterogeneousSnbtLists() {
        //? if >=1.21.5 {
        return true;
        //? } else {
        //return false;
        //? }
    }

    @Nullable
    private static ResourceId tryToResourceId(@Nullable net.minecraft.resources.Identifier id) {
        if (id == null || id.getNamespace().isEmpty() || id.getPath().isEmpty()) {
            return null;
        }
        return McIds.toResourceId(id);
    }

    @Override
    public ResourceId unpackResourceId(Object argValue) {
        if (argValue == null) return null;
        if (argValue instanceof ResourceId rid) return rid;
        if (argValue instanceof net.minecraft.resources.Identifier id) {
            return tryToResourceId(id);
        }
        if (argValue instanceof ResourceKey<?> rk) {
            return tryToResourceId(McIds.keyId(rk));
        }
        if (argValue instanceof Holder.Reference<?> ref) {
            return tryToResourceId(McIds.keyId(ref.key()));
        }
        if (argValue instanceof Holder<?> h) {
            return h.unwrapKey().map(rk -> tryToResourceId(McIds.keyId(rk))).orElse(null);
        }
        if (argValue instanceof String s && !s.isBlank() && !s.startsWith("#")) {
            var parsed = McIds.tryParse(s.trim());
            return tryToResourceId(parsed);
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
        if (argValue instanceof ResourceOrTagKeyArgument.Result<?> rtk) {
            Either<? extends ResourceKey<?>, ? extends TagKey<?>> either = rtk.unwrap();
            return either.map(
                    rk -> {
                        ResourceId rid = tryToResourceId(McIds.keyId(rk));
                        return rid != null ? new ResourceRef(rid, false) : null;
                    },
                    tk -> {
                        ResourceId rid = tryToResourceId(tk.location());
                        return rid != null ? new ResourceRef(rid, true) : null;
                    }
            );
        }
        if (argValue instanceof ResourceOrTagArgument.Result<?> rt) {
            Either<? extends Holder.Reference<?>, ? extends HolderSet.Named<?>> either = rt.unwrap();
            return either.map(
                    ref -> {
                        ResourceId rid = tryToResourceId(McIds.keyId(ref.key()));
                        return rid != null ? new ResourceRef(rid, false) : null;
                    },
                    named -> {
                        ResourceId rid = tryToResourceId(named.key().location());
                        return rid != null ? new ResourceRef(rid, true) : null;
                    }
            );
        }
        if (argValue instanceof FunctionArgument.Result fnRes) {
            String slice = (rawSlice != null && !rawSlice.isEmpty()) ? rawSlice : rawSliceOf(fnRes);
            if (slice != null && !slice.isEmpty()) {
                boolean isTag = slice.startsWith("#");
                ResourceId rid = tryToResourceId(McIds.tryParse(isTag ? slice.substring(1) : slice));
                return rid != null ? new ResourceRef(rid, isTag) : null;
            }
            // Fallback inspection of Vanilla FunctionArgument$1 (tag) / FunctionArgument$2 (function)
            return unpackFunctionArgReflective(fnRes);
        }
        return McArgUnpacker.super.unpackResourceOrTag(argValue);
    }

    @Nullable
    private static ResourceRef unpackFunctionArgReflective(FunctionArgument.Result fnRes) {
        Class<?> cls = fnRes.getClass();
        if (cls.getEnclosingClass() != FunctionArgument.class) {
            return null;
        }
        String name = cls.getName();
        boolean isTag;
        if (name.endsWith("$1")) {
            isTag = true;
        } else if (name.endsWith("$2")) {
            isTag = false;
        } else {
            return null;
        }
        for (Field f : cls.getDeclaredFields()) {
            if (f.getType() == net.minecraft.resources.Identifier.class) {
                try {
                    f.setAccessible(true);
                    net.minecraft.resources.Identifier id = (net.minecraft.resources.Identifier) f.get(fnRes);
                    if (id != null && !id.getPath().isEmpty()) {
                        return new ResourceRef(McIds.toResourceId(id), isTag);
                    }
                } catch (ReflectiveOperationException ignored) {
                }
            }
        }
        return null;
    }

    @Override
    public int unpackSwizzle(Object argValue) {
        if (argValue instanceof EnumSet<?> set) {
            int mask = 0;
            for (Object elem : set) {
                if (elem instanceof Direction.Axis axis) {
                    mask |= switch (axis) {
                        case X -> StateLoc.ALIGN_X;
                        case Y -> StateLoc.ALIGN_Y;
                        case Z -> StateLoc.ALIGN_Z;
                    };
                }
            }
            return mask > 0 ? mask : -1;
        }
        return -1;
    }

    @Override
    public ScoreArithKind unpackScoreOp(Object argValue) {
        if (argValue instanceof ScoreArithKind k) return k;
        if (!(argValue instanceof OperationArgument.Operation op)) return null;
        // Zero-reflection, cross-version exact identification of all 9 Vanilla scoreboard operations
        // via two lightweight in-memory ScoreAccess probes: (17, 5) and (if needed) (5, 17).
        ProbeScore a = new ProbeScore(17);
        ProbeScore b = new ProbeScore(5);
        try {
            op.apply(a, b);
        } catch (Exception ex) {
            return null;
        }
        if (a.value == 5 && b.value == 17) return ScoreArithKind.SWAP;
        if (b.value != 5) return null;
        return switch (a.value) {
            case 22 -> ScoreArithKind.ADD;
            case 12 -> ScoreArithKind.SUB;
            case 85 -> ScoreArithKind.MUL;
            case 3 -> ScoreArithKind.DIV;
            case 2 -> ScoreArithKind.MOD;
            case 17 -> {
                ProbeScore a2 = new ProbeScore(5);
                ProbeScore b2 = new ProbeScore(17);
                try {
                    op.apply(a2, b2);
                } catch (Exception ex) {
                    yield null;
                }
                yield (a2.value == 17 && b2.value == 17) ? ScoreArithKind.MAX : null;
            }
            case 5 -> {
                ProbeScore a2 = new ProbeScore(5);
                ProbeScore b2 = new ProbeScore(17);
                try {
                    op.apply(a2, b2);
                } catch (Exception ex) {
                    yield null;
                }
                if (b2.value != 17) yield null;
                if (a2.value == 17) yield ScoreArithKind.ASSIGN;
                if (a2.value == 5) yield ScoreArithKind.MIN;
                yield null;
            }
            default -> null;
        };
    }

    @Override
    public PredicatePayload unpackPredicateToJson(Object argValue) {
        if (argValue == null) return null;
        if (argValue instanceof PredicatePayload pp) return pp;
        if (argValue instanceof Holder<?> h) {
            ResourceId namedId = h.unwrapKey().map(rk -> tryToResourceId(McIds.keyId(rk))).orElse(null);
            if (h.isBound() && h.value() instanceof LootItemCondition cond) {
                JsonElement json = encodeCondition(cond);
                return PredicatePayload.of(namedId, json, cond);
            }
            return namedId != null ? PredicatePayload.named(namedId) : null;
        }
        if (argValue instanceof LootItemCondition cond) {
            JsonElement json = encodeCondition(cond);
            return PredicatePayload.inline(json, cond);
        }
        if (argValue instanceof ResourceKey<?> rk) {
            ResourceId rid = tryToResourceId(McIds.keyId(rk));
            return rid != null ? PredicatePayload.named(rid) : null;
        }
        if (argValue instanceof net.minecraft.resources.Identifier id) {
            ResourceId rid = tryToResourceId(id);
            return rid != null ? PredicatePayload.named(rid) : null;
        }
        return null;
    }

    @Override
    @Nullable
    public Object decodeResidualPredicate(JsonElement residualJson) {
        if (residualJson == null || residualJson.isJsonNull()) return null;
        try {
            return LootItemCondition.DIRECT_CODEC.parse(predicateJsonOps, residualJson).result().orElse(null);
        } catch (RuntimeException ex) {
            return null;
        }
    }

    @Nullable
    private JsonElement encodeCondition(LootItemCondition cond) {
        try {
            DataResult<JsonElement> res = LootItemCondition.DIRECT_CODEC.encodeStart(predicateJsonOps, cond);
            return res.result().orElse(null);
        } catch (RuntimeException ex) {
            return null;
        }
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

    // ---- 3. Direct Runtime Constructors & Tag Accessors ----

    @Override
    public Object makeVec3Coordinates(double x, boolean relX, double y, boolean relY, double z, boolean relZ, boolean local) {
        if (local) {
            return new LocalCoordinates(x, y, z);
        }
        return new WorldCoordinates(
                new WorldCoordinate(relX, x),
                new WorldCoordinate(relY, y),
                new WorldCoordinate(relZ, z)
        );
    }

    @Override
    public Object makeVec2Coordinates(double x, boolean relX, double z, boolean relZ) {
        return new WorldCoordinates(
                new WorldCoordinate(relX, x),
                new WorldCoordinate(true, 0.0),
                new WorldCoordinate(relZ, z)
        );
    }

    @Override
    public Object makeRotation(float yaw, boolean relYaw, float pitch, boolean relPitch) {
        // Exact Vanilla RotationArgument.parse layout: (pitch, yaw, ~0)!
        return new WorldCoordinates(
                new WorldCoordinate(relPitch, pitch),
                new WorldCoordinate(relYaw, yaw),
                new WorldCoordinate(true, 0.0)
        );
    }

    @Override
    public Number unwrapNumericTag(Object nbtTag) {
        if (nbtTag instanceof Number n) return n;
        if (nbtTag instanceof ByteTag bt) return NbtRuntimeOps.tagByte(bt);
        if (nbtTag instanceof ShortTag st) return NbtRuntimeOps.tagShort(st);
        if (nbtTag instanceof IntTag it) return NbtRuntimeOps.tagInt(it);
        if (nbtTag instanceof LongTag lt) return NbtRuntimeOps.tagLong(lt);
        if (nbtTag instanceof FloatTag ft) return NbtRuntimeOps.tagFloat(ft);
        if (nbtTag instanceof DoubleTag dt) return NbtRuntimeOps.tagDouble(dt);
        return null;
    }

    @Override
    public String unwrapStringTag(Object nbtTag) {
        if (nbtTag instanceof String s) return s;
        if (nbtTag instanceof StringTag st) return NbtRuntimeOps.tagString(st);
        return null;
    }

    @Override
    public Object copyCompoundTag(Object nbtTag) {
        if (nbtTag instanceof CompoundTag cmp) {
            return cmp.copy();
        }
        return null;
    }

    @Override
    public Object copyNbtTag(Object nbtTag) {
        if (nbtTag instanceof Tag t) {
            return t.copy();
        }
        return null;
    }

    @Override
    public boolean isValidMacroNbtTag(Object tag) {
        if (tag == null) return false;
        if (tag instanceof Tag t) {
            return isValidMcTag(t, 0);
        }
        if (tag instanceof NbtValue nv) {
            return isValidIrNbt(nv, 0);
        }
        return true;
    }

    private static boolean isValidMcTag(Tag tag, int depth) {
        if (depth > MAX_NBT_MACRO_DEPTH) {
            return false;
        }
        if (tag instanceof CompoundTag cmp) {
            for (String key : NbtRuntimeOps.compoundKeys(cmp)) {
                if (key == null || key.isEmpty()) {
                    return false;
                }
                Tag child = cmp.get(key);
                if (child != null && !isValidMcTag(child, depth + 1)) {
                    return false;
                }
            }
            return true;
        }
        if (tag instanceof ListTag list) {
            for (int i = 0, n = list.size(); i < n; i++) {
                Tag child = list.get(i);
                if (child != null && !isValidMcTag(child, depth + 1)) {
                    return false;
                }
            }
            return true;
        }
        return true;
    }

    private static boolean isValidIrNbt(NbtValue val, int depth) {
        if (depth > MAX_NBT_MACRO_DEPTH) {
            return false;
        }
        if (val instanceof NbtValue.NbtCompound cmp) {
            for (var entry : cmp.entries().entrySet()) {
                String key = entry.getKey();
                if (key == null || key.isEmpty()) {
                    return false;
                }
                NbtValue child = entry.getValue();
                if (child != null && !isValidIrNbt(child, depth + 1)) {
                    return false;
                }
            }
            return true;
        }
        if (val instanceof NbtValue.NbtList list) {
            List<NbtValue> elems = list.elements();
            for (int i = 0, n = elems.size(); i < n; i++) {
                NbtValue child = elems.get(i);
                if (child != null && !isValidIrNbt(child, depth + 1)) {
                    return false;
                }
            }
            return true;
        }
        return true;
    }

    @Override
    public boolean isMutableArgValue(Object value) {
        if (value == null) return false;
        if (value instanceof Tag) return true;
        if (value instanceof NbtValue.NbtCompound
                || value instanceof NbtValue.NbtList
                || value instanceof NbtValue.NbtIntArray
                || value instanceof NbtValue.NbtDoubleArray
                || value instanceof EnumSet<?>) {
            return true;
        }
        return !isKnownImmutableArgValue(value);
    }

    private static boolean isKnownImmutableArgValue(Object parsed) {
        return parsed == OpaqueArgumentRule.NULL_PARSED_VALUE
                || parsed instanceof String
                || parsed instanceof Number
                || parsed instanceof Boolean
                || parsed instanceof Enum<?>
                || parsed instanceof UUID
                || parsed instanceof net.minecraft.resources.Identifier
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
                || parsed instanceof ResourceOrTagKeyArgument.Result<?>
                || parsed instanceof ParticleOptions
                || parsed instanceof SlotRange
                || parsed instanceof ObjectiveCriteria
                || parsed instanceof Component
                || parsed instanceof OperationArgument.Operation
                || parsed instanceof MessageArgument.Message
                || parsed instanceof NbtValue.NbtByte
                || parsed instanceof NbtValue.NbtShort
                || parsed instanceof NbtValue.NbtInt
                || parsed instanceof NbtValue.NbtLong
                || parsed instanceof NbtValue.NbtFloat
                || parsed instanceof NbtValue.NbtDouble
                || parsed instanceof NbtValue.NbtString;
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
    public String stringifyVanillaTag(Object val) {
        if (val == null) return "";
        if (val instanceof String s) return s;
        if (val instanceof Integer i) return Integer.toString(i);
        if (val instanceof Long l) return Long.toString(l);
        if (val instanceof Double d) return TL_DECIMAL_FORMAT.get().format(d);
        if (val instanceof Float f) return TL_DECIMAL_FORMAT.get().format(f);
        if (val instanceof Byte b) return Byte.toString(b);
        if (val instanceof Short s) return Short.toString(s);
        if (val instanceof StringTag st) return NbtRuntimeOps.tagString(st);
        if (val instanceof FloatTag ft) return TL_DECIMAL_FORMAT.get().format(NbtRuntimeOps.tagFloat(ft));
        if (val instanceof DoubleTag dt) return TL_DECIMAL_FORMAT.get().format(NbtRuntimeOps.tagDouble(dt));
        if (val instanceof ByteTag bt) return Byte.toString(NbtRuntimeOps.tagByte(bt));
        if (val instanceof ShortTag st) return Short.toString(NbtRuntimeOps.tagShort(st));
        if (val instanceof IntTag it) return Integer.toString(NbtRuntimeOps.tagInt(it));
        if (val instanceof LongTag lt) return Long.toString(NbtRuntimeOps.tagLong(lt));
        if (val instanceof NbtValue nv) return nv.asString();
        return String.valueOf(val);
    }

    @Override
    public @Nullable Object permissionCacheKey(Object source) {
        //? if >=1.21.11 {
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
        //? } else {
        //if (!(source instanceof CommandSourceStack css)) {
        //    return null;
        //}
        //int mask = (css.hasPermission(0) ? 1 : 0)
        //        | (css.hasPermission(1) ? 2 : 0)
        //        | (css.hasPermission(2) ? 4 : 0)
        //        | (css.hasPermission(3) ? 8 : 0)
        //        | (css.hasPermission(4) ? 16 : 0);
        //return Integer.valueOf(mask);
        //? }
    }

    @Override
    public Object packNbtValue(NbtValue value) {
        return value != null ? NbtRuntimeOps.irNbtToMcTag(value) : null;
    }

    //? if >=1.21.11 {
    private static Object normalizePermissionKey(PermissionSet perms) {
        if (perms == PermissionSet.NO_PERMISSIONS || perms == PermissionSet.ALL_PERMISSIONS) {
            return perms;
        }
        if (perms instanceof LevelBasedPermissionSet lb
                && perms == LevelBasedPermissionSet.forLevel(lb.level())) {
            return lb.level();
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
    //? }

    // ---- Internal Helpers ----

    private static final class ProbeScore implements ScoreAccess {
        int value;

        ProbeScore(int initial) {
            this.value = initial;
        }

        @Override public int get() { return value; }
        @Override public void set(int value) { this.value = value; }
        @Override public boolean locked() { return false; }
        @Override public void unlock() {}
        @Override public void lock() {}
        @Override public @Nullable Component display() { return null; }
        @Override public void display(@Nullable Component display) {}
        @Override public void numberFormatOverride(@Nullable NumberFormat format) {}
    }

    @Nullable
    private static Field findField(Class<?> cls, String name) {
        try {
            Field f = cls.getDeclaredField(name);
            f.setAccessible(true);
            return f;
        } catch (ReflectiveOperationException ignored) {
            return null;
        }
    }

    @Nullable
    private static Object readField(Object obj, @Nullable Field f) {
        if (obj == null || f == null) return null;
        try {
            return f.get(obj);
        } catch (ReflectiveOperationException ignored) {
            return null;
        }
    }

    @Nullable
    private static Double readDoubleField(Object obj, @Nullable Field f) {
        if (obj == null || f == null) return null;
        try {
            return f.getDouble(obj);
        } catch (ReflectiveOperationException ignored) {
            return null;
        }
    }
}
