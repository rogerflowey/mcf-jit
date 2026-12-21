package com.mcfjit.fabric12111;

import com.mcfjit.frontend.McArgUnpacker;
import com.mcfjit.frontend.packrat.brigadier.ArgumentGrammarRegistry;
import com.mcfjit.frontend.packrat.brigadier.CommandTrackedInput;
import com.mcfjit.frontend.packrat.brigadier.ScopedBrigadierReader;
import com.mcfjit.frontend.packrat.core.Atom;
import com.mcfjit.frontend.packrat.core.Dictionary;
import com.mcfjit.frontend.packrat.core.NamedRule;
import com.mcfjit.frontend.packrat.core.Rule;
import com.mcfjit.frontend.packrat.core.StringTerms;
import com.mcfjit.frontend.packrat.core.Term;
import com.mcfjit.frontend.packrat.grammar.CoordsPackratGrammar;
import com.mcfjit.frontend.packrat.grammar.EntitySelectorPackratGrammar;
import com.mcfjit.frontend.packrat.grammar.NbtPathPackratGrammar;
import com.mcfjit.frontend.packrat.grammar.ScalarPackratGrammars;
import com.mcfjit.frontend.packrat.grammar.SnbtPackratGrammar;
import com.mcfjit.ir.model.DoubleRange;
import com.mcfjit.ir.model.NbtValue;
import com.mcfjit.ir.model.ScoreRange;
import com.mcfjit.ir.model.StateLoc;
import com.mojang.brigadier.StringReader;
import com.mojang.brigadier.arguments.ArgumentType;
import net.minecraft.advancements.criterion.MinMaxBounds;
import net.minecraft.commands.arguments.CompoundTagArgument;
import net.minecraft.commands.arguments.DimensionArgument;
import net.minecraft.commands.arguments.EntityArgument;
import net.minecraft.commands.arguments.NbtPathArgument;
import net.minecraft.commands.arguments.NbtTagArgument;
import net.minecraft.commands.arguments.RangeArgument;
import net.minecraft.commands.arguments.item.FunctionArgument;
import net.minecraft.commands.arguments.selector.EntitySelector;
import net.minecraft.commands.arguments.selector.EntitySelectorParser;
import net.minecraft.commands.arguments.selector.options.EntitySelectorOptions;
import net.minecraft.commands.arguments.coordinates.BlockPosArgument;
import net.minecraft.commands.arguments.coordinates.ColumnPosArgument;
import net.minecraft.commands.arguments.coordinates.RotationArgument;
import net.minecraft.commands.arguments.coordinates.SwizzleArgument;
import net.minecraft.commands.arguments.coordinates.Vec2Argument;
import net.minecraft.commands.arguments.coordinates.Vec3Argument;
import net.minecraft.core.Direction;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.Tag;

import java.util.EnumSet;
import java.util.function.Supplier;

/**
 * Declarative Packrat grammar bindings for live Minecraft 1.21.1–1.21.11 {@link ArgumentType}s.
 * <p>
 * Unlocks fine-grained per-entry / per-axis incremental memoization (e.g. 49/50 sibling reuse in
 * large SNBT compounds and 2/3 axis reuse in coordinates) AND Tier-4 partial-composite IR lifting
 * ({@code NbtValueExpr.MacroTemplateCompound}, {@code CoordExpr}, {@code RotExpr}).
 * <p>
 * Complex registry-dependent or modded {@link ArgumentType}s ({@code EntityArgument},
 * {@code BlockStateArgument}, {@code ItemArgument}, third-party mod types, etc.) intentionally fall
 * through to {@link com.mcfjit.frontend.packrat.brigadier.OpaqueArgumentRule} for 100% Vanilla and
 * mod parity while still participating in suffix reuse, 1-entry slice caching, and Tier-3/4 compilation.
 */
final class McPackratArgumentBindings {

    private static final Atom<Object> MC_COMPOUND_TAG = Atom.of("mc:compound_tag");
    private static final Atom<Object> MC_NBT_TAG = Atom.of("mc:nbt_tag");
    private static final Atom<Object> MC_NBT_PATH = Atom.of("mc:nbt_path");
    private static final Atom<Object> MC_VEC3_CENTER = Atom.of("mc:vec3_center");
    private static final Atom<Object> MC_VEC3_RAW = Atom.of("mc:vec3_raw");
    private static final Atom<Object> MC_BLOCK_POS = Atom.of("mc:block_pos");
    private static final Atom<Object> MC_VEC2_CENTER = Atom.of("mc:vec2_center");
    private static final Atom<Object> MC_VEC2_RAW = Atom.of("mc:vec2_raw");
    private static final Atom<Object> MC_COLUMN_POS = Atom.of("mc:column_pos");
    private static final Atom<Object> MC_ROTATION = Atom.of("mc:rotation");
    private static final Atom<Object> MC_INT_RANGE = Atom.of("mc:int_range");
    private static final Atom<Object> MC_DOUBLE_RANGE = Atom.of("mc:double_range");
    private static final Atom<Object> MC_SWIZZLE = Atom.of("mc:swizzle");
    private static final Atom<Object> MC_IDENTIFIER = Atom.of("mc:identifier");
    private static final Atom<Object> MC_DIMENSION = Atom.of("mc:dimension");
    private static final Atom<Object> MC_FUNCTION = Atom.of("mc:function");
    private static final Atom<Object> MC_ENTITY_SINGLE = Atom.of("mc:entity_single");
    private static final Atom<Object> MC_ENTITY_MULTI = Atom.of("mc:entity_multi");
    private static final Atom<Object> MC_PLAYER_SINGLE = Atom.of("mc:player_single");
    private static final Atom<Object> MC_PLAYER_MULTI = Atom.of("mc:player_multi");

    private McPackratArgumentBindings() {
    }

    static ArgumentGrammarRegistry createRegistry() {
        return ArgumentGrammarRegistry.createDefault().register(new McArgumentRuleFactory());
    }

    private static final class McArgumentRuleFactory implements ArgumentGrammarRegistry.ArgumentRuleFactory {

        @Override
        public <S> NamedRule<CommandTrackedInput<S>, Object> createRule(
                Dictionary<CommandTrackedInput<S>> dict,
                ArgumentType<?> argType,
                McArgUnpacker unpacker
        ) {
            if (argType instanceof CompoundTagArgument) {
                return getOrPut(dict, MC_COMPOUND_TAG, () -> {
                    SnbtPackratGrammar.SnbtRules<CommandTrackedInput<S>> snbt = SnbtPackratGrammar.install(dict);
                    return Rule.fromTerm(
                            Term.sequence(Term.named(snbt.compoundRule()), argDelimiter()),
                            scope -> {
                                NbtValue.NbtCompound cmp = scope.getOrThrow(SnbtPackratGrammar.SNBT_COMPOUND);
                                Tag tag = NbtRuntimeOps.irNbtToMcTag(cmp);
                                return (tag instanceof CompoundTag) ? tag : null;
                            }
                    );
                });
            }

            if (argType instanceof NbtTagArgument) {
                return getOrPut(dict, MC_NBT_TAG, () -> {
                    SnbtPackratGrammar.SnbtRules<CommandTrackedInput<S>> snbt = SnbtPackratGrammar.install(dict);
                    return Rule.fromTerm(
                            Term.sequence(Term.named(snbt.valueRule()), argDelimiter()),
                            scope -> {
                                NbtValue val = scope.getOrThrow(SnbtPackratGrammar.SNBT_VALUE);
                                return NbtRuntimeOps.irNbtToMcTag(val);
                            }
                    );
                });
            }

            if (argType instanceof NbtPathArgument) {
                return getOrPut(dict, MC_NBT_PATH, () -> {
                    NbtPathPackratGrammar.NbtPathRules<CommandTrackedInput<S>> nbtPath =
                            NbtPathPackratGrammar.install(dict);
                    return Rule.fromTermWithSlice(
                            Term.sequence(Term.named(nbtPath.pathRule()), argDelimiter()),
                            (scope, raw) -> {
                                NbtPathPackratGrammar.ParsedNbtPath parsed =
                                        scope.getOrThrow(NbtPathPackratGrammar.NBT_PATH);
                                return NbtRuntimeOps.parsedPathToMcNbtPath(parsed, raw);
                            }
                    );
                });
            }

            if (argType instanceof Vec3Argument) {
                boolean centerCorrect = unpacker != null && unpacker.requiresCenterCorrect(argType);
                Atom<Object> atom = centerCorrect ? MC_VEC3_CENTER : MC_VEC3_RAW;
                return getOrPut(dict, atom, () -> {
                    CoordsPackratGrammar.CoordsRules<CommandTrackedInput<S>> coords = CoordsPackratGrammar.install(dict);
                    return Rule.fromTerm(
                            Term.sequence(Term.named(coords.vec3Rule()), argDelimiter()),
                            scope -> {
                                CoordsPackratGrammar.ParsedVec3 v = scope.getOrThrow(CoordsPackratGrammar.VEC3);
                                if (v.local()) {
                                    return unpacker.makeVec3Coordinates(
                                            v.x().value(), false, v.y().value(), false, v.z().value(), false, true);
                                }
                                double rx = (!v.x().relative() && centerCorrect && !v.x().hasDecimal())
                                        ? v.x().value() + 0.5 : v.x().value();
                                double rz = (!v.z().relative() && centerCorrect && !v.z().hasDecimal())
                                        ? v.z().value() + 0.5 : v.z().value();
                                return unpacker.makeVec3Coordinates(
                                        rx, v.x().relative(),
                                        v.y().value(), v.y().relative(),
                                        rz, v.z().relative(),
                                        false
                                );
                            }
                    );
                });
            }

            if (argType instanceof BlockPosArgument) {
                return getOrPut(dict, MC_BLOCK_POS, () -> {
                    CoordsPackratGrammar.CoordsRules<CommandTrackedInput<S>> coords = CoordsPackratGrammar.install(dict);
                    return Rule.fromTerm(
                            Term.sequence(Term.named(coords.vec3Rule()), argDelimiter()),
                            scope -> {
                                CoordsPackratGrammar.ParsedVec3 v = scope.getOrThrow(CoordsPackratGrammar.VEC3);
                                if (!v.isValidIntCoords()) {
                                    return null;
                                }
                                return unpacker.makeVec3Coordinates(
                                        v.x().value(), v.x().relative(),
                                        v.y().value(), v.y().relative(),
                                        v.z().value(), v.z().relative(),
                                        v.local()
                                );
                            }
                    );
                });
            }

            if (argType instanceof Vec2Argument) {
                boolean centerCorrect = unpacker != null && unpacker.requiresCenterCorrect(argType);
                Atom<Object> atom = centerCorrect ? MC_VEC2_CENTER : MC_VEC2_RAW;
                return getOrPut(dict, atom, () -> {
                    CoordsPackratGrammar.CoordsRules<CommandTrackedInput<S>> coords = CoordsPackratGrammar.install(dict);
                    return Rule.fromTerm(
                            Term.sequence(Term.named(coords.vec2Rule()), argDelimiter()),
                            scope -> {
                                CoordsPackratGrammar.ParsedVec2 v = scope.getOrThrow(CoordsPackratGrammar.VEC2);
                                return unpacker.makeVec2Coordinates(
                                        v.resolvedX(centerCorrect), v.x().relative(),
                                        v.resolvedZ(centerCorrect), v.z().relative()
                                );
                            }
                    );
                });
            }

            if (argType instanceof ColumnPosArgument) {
                return getOrPut(dict, MC_COLUMN_POS, () -> {
                    CoordsPackratGrammar.CoordsRules<CommandTrackedInput<S>> coords = CoordsPackratGrammar.install(dict);
                    return Rule.fromTerm(
                            Term.sequence(Term.named(coords.vec2Rule()), argDelimiter()),
                            scope -> {
                                CoordsPackratGrammar.ParsedVec2 v = scope.getOrThrow(CoordsPackratGrammar.VEC2);
                                if (!v.x().isIntegerCoord() || !v.z().isIntegerCoord()) {
                                    return null;
                                }
                                return unpacker.makeVec2Coordinates(
                                        v.x().value(), v.x().relative(),
                                        v.z().value(), v.z().relative()
                                );
                            }
                    );
                });
            }

            if (argType instanceof RotationArgument) {
                return getOrPut(dict, MC_ROTATION, () -> {
                    CoordsPackratGrammar.CoordsRules<CommandTrackedInput<S>> coords = CoordsPackratGrammar.install(dict);
                    return Rule.fromTerm(
                            Term.sequence(Term.named(coords.rotationRule()), argDelimiter()),
                            scope -> {
                                CoordsPackratGrammar.ParsedRotation r = scope.getOrThrow(CoordsPackratGrammar.ROTATION);
                                return unpacker.makeRotation(
                                        (float) r.yaw().value(), r.yaw().relative(),
                                        (float) r.pitch().value(), r.pitch().relative()
                                );
                            }
                    );
                });
            }

            if (argType instanceof RangeArgument.Ints) {
                return getOrPut(dict, MC_INT_RANGE, () -> {
                    NamedRule<CommandTrackedInput<S>, ScoreRange> rangeRule = ScalarPackratGrammars.scoreRange(dict);
                    return Rule.fromTerm(
                            Term.sequence(Term.named(rangeRule), argDelimiter()),
                            scope -> toMcIntBounds(scope.getOrThrow(ScalarPackratGrammars.SCORE_RANGE))
                    );
                });
            }

            if (argType instanceof RangeArgument.Floats) {
                return getOrPut(dict, MC_DOUBLE_RANGE, () -> {
                    NamedRule<CommandTrackedInput<S>, DoubleRange> rangeRule = ScalarPackratGrammars.doubleRange(dict);
                    return Rule.fromTerm(
                            Term.sequence(Term.named(rangeRule), argDelimiter()),
                            scope -> toMcDoubleBounds(scope.getOrThrow(ScalarPackratGrammars.DOUBLE_RANGE))
                    );
                });
            }

            if (argType instanceof FunctionArgument fa) {
                return getOrPut(dict, MC_FUNCTION, () -> {
                    NamedRule<CommandTrackedInput<S>, ScalarPackratGrammars.ParsedResourceId> resRule =
                            ScalarPackratGrammars.resourceId(dict, true);
                    return Rule.fromTerm(
                            Term.sequence(Term.named(resRule), argDelimiter()),
                            scope -> {
                                ScalarPackratGrammars.ParsedResourceId res =
                                        scope.getOrThrow(ScalarPackratGrammars.RESOURCE_OR_TAG);
                                return parseViaVanilla(fa, res.formatted());
                            }
                    );
                });
            }

            if (argType instanceof DimensionArgument) {
                return getOrPut(dict, MC_DIMENSION, () -> {
                    NamedRule<CommandTrackedInput<S>, ScalarPackratGrammars.ParsedResourceId> resRule =
                            ScalarPackratGrammars.resourceId(dict, false);
                    return Rule.fromTerm(
                            Term.sequence(Term.named(resRule), argDelimiter()),
                            scope -> {
                                ScalarPackratGrammars.ParsedResourceId res =
                                        scope.getOrThrow(ScalarPackratGrammars.RESOURCE_ID);
                                return McIds.tryBuild(res.id().namespace(), res.id().path());
                            }
                    );
                });
            }

            if (argType instanceof SwizzleArgument) {
                return getOrPut(dict, MC_SWIZZLE, () -> {
                    NamedRule<CommandTrackedInput<S>, Integer> swizRule = ScalarPackratGrammars.swizzle(dict);
                    return Rule.fromTerm(
                            Term.sequence(Term.named(swizRule), argDelimiter()),
                            scope -> toAxisEnumSet(scope.getOrThrow(ScalarPackratGrammars.SWIZZLE))
                    );
                });
            }

            if (argType instanceof net.minecraft.commands.arguments.IdentifierArgument) {
                return getOrPut(dict, MC_IDENTIFIER, () -> {
                    NamedRule<CommandTrackedInput<S>, ScalarPackratGrammars.ParsedResourceId> resRule =
                            ScalarPackratGrammars.resourceId(dict, false);
                    return Rule.fromTerm(
                            Term.sequence(Term.named(resRule), argDelimiter()),
                            scope -> {
                                ScalarPackratGrammars.ParsedResourceId res =
                                        scope.getOrThrow(ScalarPackratGrammars.RESOURCE_ID);
                                return McIds.tryBuild(res.id().namespace(), res.id().path());
                            }
                    );
                });
            }

            if (argType instanceof EntityArgument ea) {
                boolean single = unpacker != null
                        ? unpacker.isSingleEntityArgumentType(argType)
                        : probeEntityArgSingle(ea);
                boolean playersOnly = unpacker != null
                        ? unpacker.isPlayersOnlyEntityArgumentType(argType)
                        : probeEntityArgPlayersOnly(ea);
                Atom<Object> atom = single
                        ? (playersOnly ? MC_PLAYER_SINGLE : MC_ENTITY_SINGLE)
                        : (playersOnly ? MC_PLAYER_MULTI : MC_ENTITY_MULTI);
                return getOrPut(dict, atom, () -> {
                    EntitySelectorPackratGrammar.EntitySelectorRules<CommandTrackedInput<S>> selRules =
                            EntitySelectorPackratGrammar.install(
                                    dict,
                                    McPackratArgumentBindings::parseMcSelectorOption,
                                    McPackratArgumentBindings::sourceAllowsSelectors);
                    return Rule.fromTermWithSlice(
                            Term.sequence(Term.named(selRules.selectorRule()), argDelimiter()),
                            (scope, raw) -> {
                                if (scope.get(EntitySelectorPackratGrammar.ENTITY_SELECTOR) == null) {
                                    return null;
                                }
                                return parseEntitySelectorViaVanilla(ea, raw);
                            }
                    );
                });
            }

            return null;
        }
    }

    private static <S> boolean sourceAllowsSelectors(CommandTrackedInput<S> input) {
        Object src = input.source();
        if (src == null) return true;
        //? if >=1.21.11 {
        return EntitySelectorParser.allowSelectors(src);
        //? } else {
        //return !(src instanceof net.minecraft.commands.SharedSuggestionProvider ssp) || ssp.hasPermission(2);
        //? }
    }

    private static <S> Object parseMcSelectorOption(
            CommandTrackedInput<S> input,
            String optionName,
            Object source
    ) {
        int start = input.cursor();
        ScopedBrigadierReader scoped = new ScopedBrigadierReader(input);
        try {
            EntitySelectorParser parser = new EntitySelectorParser(scoped, true);
            EntitySelectorOptions.Modifier modifier = EntitySelectorOptions.get(parser, optionName, start);
            modifier.handle(parser);
            input.setCursor(scoped.getCursor());
            return input.substring(start, input.cursor());
        } catch (Exception ignored) {
            input.setCursor(start);
            return null;
        }
    }

    private static EntitySelector parseEntitySelectorViaVanilla(EntityArgument ea, String raw) {
        try {
            StringReader reader = new StringReader(raw);
            EntitySelector parsed = ea.parse(reader);
            if (reader.canRead() || parsed == null) {
                return null;
            }
            if (parsed instanceof RawSelectorAccess rsa && rsa.mcfjit$getRawSelector() == null) {
                rsa.mcfjit$setRawSelector(raw);
            }
            return parsed;
        } catch (Exception ignored) {
            return null;
        }
    }

    private static boolean probeEntityArgSingle(EntityArgument ea) {
        try {
            ea.parse(new StringReader("@a"));
            return false;
        } catch (Exception ignored) {
            return true;
        }
    }

    private static boolean probeEntityArgPlayersOnly(EntityArgument ea) {
        try {
            ea.parse(new StringReader("@e[limit=1]"));
            return false;
        } catch (Exception ignored) {
            return true;
        }
    }

    private static MinMaxBounds.Ints toMcIntBounds(ScoreRange range) {
        Integer min = range.min();
        Integer max = range.max();
        if (min != null && max != null) {
            return min.equals(max) ? MinMaxBounds.Ints.exactly(min) : MinMaxBounds.Ints.between(min, max);
        }
        if (min != null) {
            return MinMaxBounds.Ints.atLeast(min);
        }
        if (max != null) {
            return MinMaxBounds.Ints.atMost(max);
        }
        return MinMaxBounds.Ints.ANY;
    }

    private static MinMaxBounds.Doubles toMcDoubleBounds(DoubleRange range) {
        Double min = range.min();
        Double max = range.max();
        if (min != null && max != null) {
            return min.equals(max) ? MinMaxBounds.Doubles.exactly(min) : MinMaxBounds.Doubles.between(min, max);
        }
        if (min != null) {
            return MinMaxBounds.Doubles.atLeast(min);
        }
        if (max != null) {
            return MinMaxBounds.Doubles.atMost(max);
        }
        return MinMaxBounds.Doubles.ANY;
    }

    private static EnumSet<Direction.Axis> toAxisEnumSet(int mask) {
        EnumSet<Direction.Axis> set = EnumSet.noneOf(Direction.Axis.class);
        if ((mask & StateLoc.ALIGN_X) != 0) set.add(Direction.Axis.X);
        if ((mask & StateLoc.ALIGN_Y) != 0) set.add(Direction.Axis.Y);
        if ((mask & StateLoc.ALIGN_Z) != 0) set.add(Direction.Axis.Z);
        return set.isEmpty() ? null : set;
    }

    private static Object parseViaVanilla(ArgumentType<?> argType, String raw) {
        try {
            StringReader reader = new StringReader(raw);
            Object parsed = argType.parse(reader);
            return reader.canRead() ? null : parsed;
        } catch (Exception ignored) {
            return null;
        }
    }

    private static <S> Term<CommandTrackedInput<S>> argDelimiter() {
        return Term.alternative(
                StringTerms.eof(),
                Term.positiveLookahead(StringTerms.character(' '))
        );
    }

    private static <S> NamedRule<CommandTrackedInput<S>, Object> getOrPut(
            Dictionary<CommandTrackedInput<S>> dict,
            Atom<Object> atom,
            Supplier<Rule<CommandTrackedInput<S>, Object>> factory
    ) {
        NamedRule<CommandTrackedInput<S>, Object> existing = dict.getOrNull(atom);
        if (existing != null) {
            return existing;
        }
        return dict.put(atom, factory.get());
    }
}
