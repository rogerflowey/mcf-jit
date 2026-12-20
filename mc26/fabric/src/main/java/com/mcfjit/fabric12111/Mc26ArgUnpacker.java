package com.mcfjit.fabric12111;

import com.google.gson.JsonElement;
import com.mcfjit.fabric12111.mixin.AccessorBlockInput;
import com.mcfjit.fabric12111.mixin.AccessorScoreHolderSelectorResult;
//? if >=26.4 {
import com.mcfjit.fabric12111.mixin.AccessorBrigadierWrapperArgument;
import com.mcfjit.fabric12111.mixin.AccessorValidationWrapper;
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
import com.mcfjit.ir.model.*;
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
import net.minecraft.commands.arguments.coordinates.LocalCoordinates;
import net.minecraft.commands.arguments.coordinates.RotationArgument;
import net.minecraft.commands.arguments.coordinates.SwizzleArgument;
import net.minecraft.commands.arguments.coordinates.Vec2Argument;
import net.minecraft.commands.arguments.coordinates.Vec3Argument;
import net.minecraft.commands.arguments.coordinates.WorldCoordinate;
import net.minecraft.commands.arguments.coordinates.WorldCoordinates;
import net.minecraft.commands.arguments.item.FunctionArgument;
import net.minecraft.commands.arguments.item.ItemArgument;
import net.minecraft.commands.arguments.item.ItemPredicateArgument;
import net.minecraft.commands.arguments.selector.EntitySelector;
import net.minecraft.commands.arguments.selector.EntitySelectorParser;
import net.minecraft.core.Direction;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.HolderSet;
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
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.Property;
import net.minecraft.world.level.storage.loot.predicates.LootItemCondition;
import net.minecraft.world.scores.ScoreAccess;
import org.jetbrains.annotations.Nullable;

import java.lang.reflect.Field;
import java.util.*;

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

    private static Object unwrapArgumentType(ArgumentType<?> type) {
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

    @Override
    public ArgumentType<?> unwrapBrigadierArgumentType(ArgumentType<?> type) {
        if (type == null) return null;
        //? if >=26.4 {
        Object unwrapped = unwrapArgumentType(type);
        if (unwrapped instanceof BrigadierWrapperArgument<?, ?> bwa) {
            ArgumentType<?> orig = extractBrigadierWrapperOriginal(bwa);
            if (orig != null) {
                return orig;
            }
        }
        if (unwrapped instanceof ArgumentType<?> at) {
            return at;
        }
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
                || unwrapped instanceof ScoreHolderArgument) {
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
                || unwrapped instanceof WaypointArgument
                || unwrapped instanceof StringRepresentableArgument<?>) {
            return ArgSpanKind.SCALAR_SINGLE_WORD;
        }
        return ArgSpanKind.UNKNOWN;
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
        if (unwrapped instanceof Vec3Argument v3) {
            try {
                CoordExpr probe = unpackCoordinates(v3.parse(new com.mojang.brigadier.StringReader("0 0 0")));
                return probe != null && probe.x().value() == 0.5;
            } catch (Exception ignored) {
                return true;
            }
        }
        if (unwrapped instanceof Vec2Argument v2) {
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
        if (type == null) return false;
        Object unwrapped = unwrapArgumentType(type);
        return unwrapped instanceof ColumnPosArgument || unwrapped instanceof BlockPosArgument;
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
        try {
            List<?> preds = (List<?>) ES_PREDICATES.get(es);
            MinMaxBounds.Doubles range = (MinMaxBounds.Doubles) ES_RANGE.get(es);
            Object aabb = ES_AABB.get(es);
            String playerName = (String) ES_PLAYER_NAME.get(es);
            UUID uuid = (UUID) ES_UUID.get(es);
            Object order = ES_ORDER.get(es);
            Object typeTest = ES_TYPE.get(es);

            if (!es.usesSelector()) {
                if (playerName != null && !playerName.isEmpty()) {
                    return SelectorPlan.parse(playerName);
                }
                if (uuid != null) {
                    return SelectorPlan.parse(uuid.toString());
                }
                return null;
            }
            if (preds != null && !preds.isEmpty()) {
                return null; // Opaque predicate lambdas without captured raw selector -> fail closed
            }
            if (aabb != null) {
                return null; // Volume bounds without captured raw selector -> fail closed
            }
            if (range != null && !range.isAny()) {
                return null;
            }
            if (typeTest != null && typeTest instanceof net.minecraft.world.entity.EntityType<?>) {
                return null;
            }

            if (es.isSelfSelector()) {
                return SelectorPlan.SELF;
            }
            boolean includesEntities = es.includesEntities();
            int maxRes = es.getMaxResults();
            if (!includesEntities) {
                if (maxRes == EntitySelector.INFINITE && order == EntitySelector.ORDER_ARBITRARY) {
                    return SelectorPlan.parse("@a");
                }
                if (maxRes == 1 && order == EntitySelectorParser.ORDER_NEAREST) {
                    return SelectorPlan.parse("@p");
                }
                if (maxRes == 1 && order == EntitySelectorParser.ORDER_RANDOM) {
                    return SelectorPlan.parse("@r");
                }
                return null;
            }
            if (maxRes == EntitySelector.INFINITE && order == EntitySelector.ORDER_ARBITRARY) {
                return SelectorPlan.parse("@e");
            }
            if (maxRes == 1 && order == EntitySelectorParser.ORDER_NEAREST) {
                return SelectorPlan.parse("@n");
            }
            return null;
        } catch (Throwable t) {
            if (t instanceof VirtualMachineError vme) throw vme;
            return null;
        }
    }

    @Override
    public ScoreHolder unpackScoreHolders(Object argValue) {
        if (argValue instanceof ScoreHolder sh) return sh;
        if (argValue instanceof ScoreHolderArgument.SelectorResult sr) {
            EntitySelector es = extractSelectorFromScoreHolderResult(sr);
            if (es == null) return null;
            SelectorPlan plan = unpackEntitySelector(es);
            if (plan == null) return null;
            if (plan.isSelfOnly()) {
                return new ScoreHolder.SelfEntity();
            }
            return new ScoreHolder.Selected(plan);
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
        if (argValue instanceof BlockMatcher bm) return bm;
        if (argValue instanceof BlockInput bi) {
            CompoundTag tag = extractBlockInputTag(bi);
            if (tag != null) return null; // Fail-closed: BlockMatcher does not represent block-entity NBT!
            return buildBlockMatcherFromState(bi.getState(), bi.getDefinedProperties());
        }
        if (argValue instanceof BlockPredicateArgument.Result res) {
            return unpackBlockPredicateResult(res);
        }
        return null;
    }

    @Override
    public boolean isBlockPredicate(Object argValue) {
        return argValue instanceof BlockPredicateArgument.Result;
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

    @Override
    public ResourceId unpackResourceId(Object argValue) {
        if (argValue instanceof ResourceId rid) return rid;
        if (argValue instanceof Identifier id) {
            return ResourceId.of(id.getNamespace(), id.getPath());
        }
        if (argValue instanceof ResourceKey<?> rk) {
            Identifier id = rk.identifier();
            return ResourceId.of(id.getNamespace(), id.getPath());
        }
        if (argValue instanceof Holder.Reference<?> hr) {
            Identifier id = hr.key().identifier();
            return ResourceId.of(id.getNamespace(), id.getPath());
        }
        return null;
    }

    @Override
    public ResourceRef unpackResourceOrTag(Object argValue) {
        if (argValue == null) return null;
        if (argValue instanceof ResourceRef rr) return rr;
        if (argValue instanceof FunctionArgument.Result fnRes) {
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
            Identifier id = tk.location();
            return new ResourceRef(ResourceId.of(id.getNamespace(), id.getPath()), true);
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
                    if (id != null) {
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
        Object unwrapped = argValue;
        //? if >=26.4 {
        if (unwrapped instanceof ValidationWrapper<?> vw) {
            unwrapped = extractValidationWrapperHolder(vw);
            if (unwrapped == null) return null;
        }
        //? }
        if (unwrapped instanceof Holder<?> holder) {
            ResourceId namedId = holder.unwrapKey()
                    .map(rk -> ResourceId.of(rk.identifier().getNamespace(), rk.identifier().getPath()))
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
        return null;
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
        return new WorldCoordinates(
                new WorldCoordinate(relX, x),
                new WorldCoordinate(true, 0.0),
                new WorldCoordinate(relZ, z)
        );
    }

    @Override
    public Object makeRotation(float yaw, boolean relYaw, float pitch, boolean relPitch) {
        // Vanilla RotationArgument stores (x = pitch, y = yaw, z = UNUSED)!
        return new WorldCoordinates(
                new WorldCoordinate(relPitch, pitch),
                new WorldCoordinate(relYaw, yaw),
                new WorldCoordinate(true, 0.0)
        );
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
            return null;
        }
        return normalizePermissionKey(perms);
    }

    private static Object normalizePermissionKey(PermissionSet perms) {
        if (perms == PermissionSet.NO_PERMISSIONS || perms == PermissionSet.ALL_PERMISSIONS) {
            return perms;
        }
        if (perms instanceof LevelBasedPermissionSet lbs
                && perms.getClass() == LevelBasedPermissionSet.ALL.getClass()) {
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
