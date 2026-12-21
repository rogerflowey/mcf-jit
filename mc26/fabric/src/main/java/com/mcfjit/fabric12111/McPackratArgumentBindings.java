package com.mcfjit.fabric12111;

//? if >=26.3 {
import net.minecraft.advancements.predicates.MinMaxBounds;
//? } else {
//import net.minecraft.advancements.criterion.MinMaxBounds;
//? }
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
import net.minecraft.commands.arguments.CompoundTagArgument;
import net.minecraft.commands.arguments.DimensionArgument;
import net.minecraft.commands.arguments.EntityArgument;
import net.minecraft.commands.arguments.IdentifierArgument;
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
//? if >=26.4 {
import net.minecraft.commands.ParseContext;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.permissions.PermissionSetSupplier;
import net.minecraft.server.permissions.Permissions;
//? }
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.Tag;
import net.minecraft.resources.Identifier;

import java.util.EnumSet;
import java.util.function.Supplier;

/**
 * Declarative Packrat grammar bindings for live Minecraft 26.1.2–26.4.1 {@link ArgumentType}s.
 * <p>
 * Unwraps MC 26.4+ wrapper argument types via {@link McArgUnpacker#unwrapBrigadierArgumentType}
 * (for built-in Brigadier scalar/string rules) and binds fine-grained Packrat grammars for SNBT,
 * coordinates, rotations, int ranges, swizzles, and identifiers while cleanly delegating complex
 * registry-bound and third-party modded argument types to
 * {@link com.mcfjit.frontend.packrat.brigadier.OpaqueArgumentRule}.
 */
final class McPackratArgumentBindings {

    private static final Atom<Object> MC_COMPOUND_TAG = Atom.of("mc26:compound_tag");
    private static final Atom<Object> MC_NBT_TAG = Atom.of("mc26:nbt_tag");
    private static final Atom<Object> MC_NBT_PATH = Atom.of("mc26:nbt_path");
    private static final Atom<Object> MC_VEC3_CENTER = Atom.of("mc26:vec3_center");
    private static final Atom<Object> MC_VEC3_RAW = Atom.of("mc26:vec3_raw");
    private static final Atom<Object> MC_BLOCK_POS = Atom.of("mc26:block_pos");
    private static final Atom<Object> MC_VEC2_CENTER = Atom.of("mc26:vec2_center");
    private static final Atom<Object> MC_VEC2_RAW = Atom.of("mc26:vec2_raw");
    private static final Atom<Object> MC_COLUMN_POS = Atom.of("mc26:column_pos");
    private static final Atom<Object> MC_ROTATION = Atom.of("mc26:rotation");
    private static final Atom<Object> MC_INT_RANGE = Atom.of("mc26:int_range");
    private static final Atom<Object> MC_DOUBLE_RANGE = Atom.of("mc26:double_range");
    private static final Atom<Object> MC_SWIZZLE = Atom.of("mc26:swizzle");
    private static final Atom<Object> MC_IDENTIFIER = Atom.of("mc26:identifier");
    private static final Atom<Object> MC_DIMENSION = Atom.of("mc26:dimension");
    private static final Atom<Object> MC_FUNCTION = Atom.of("mc26:function");
    private static final Atom<Object> MC_ENTITY_SINGLE = Atom.of("mc26:entity_single");
    private static final Atom<Object> MC_ENTITY_MULTI = Atom.of("mc26:entity_multi");
    private static final Atom<Object> MC_PLAYER_SINGLE = Atom.of("mc26:player_single");
    private static final Atom<Object> MC_PLAYER_MULTI = Atom.of("mc26:player_multi");

    private McPackratArgumentBindings() {
    }

    static ArgumentGrammarRegistry createRegistry() {
        return ArgumentGrammarRegistry.createDefault().register(new Mc26ArgumentRuleFactory());
    }

    private static final class Mc26ArgumentRuleFactory implements ArgumentGrammarRegistry.ArgumentRuleFactory {

        @Override
        public <S> NamedRule<CommandTrackedInput<S>, Object> createRule(
                Dictionary<CommandTrackedInput<S>> dict,
                ArgumentType<?> argType,
                McArgUnpacker unpacker
        ) {
            Object effective = Mc26ArgUnpacker.unwrapArgumentType(argType);
            if (effective == null) {
                effective = argType;
            }

            if (effective instanceof CompoundTagArgument) {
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

            if (effective instanceof NbtTagArgument) {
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

            if (effective instanceof NbtPathArgument) {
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

            if (effective instanceof Vec3Argument) {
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

            if (effective instanceof BlockPosArgument) {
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

            if (effective instanceof Vec2Argument) {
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

            if (effective instanceof ColumnPosArgument) {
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

            if (effective instanceof RotationArgument) {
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

            if (effective instanceof RangeArgument.Ints) {
                return getOrPut(dict, MC_INT_RANGE, () -> {
                    NamedRule<CommandTrackedInput<S>, ScoreRange> rangeRule = ScalarPackratGrammars.scoreRange(dict);
                    return Rule.fromTerm(
                            Term.sequence(Term.named(rangeRule), argDelimiter()),
                            scope -> toMcIntBounds(scope.getOrThrow(ScalarPackratGrammars.SCORE_RANGE))
                    );
                });
            }

            if (effective instanceof RangeArgument.Floats) {
                return getOrPut(dict, MC_DOUBLE_RANGE, () -> {
                    NamedRule<CommandTrackedInput<S>, DoubleRange> rangeRule = ScalarPackratGrammars.doubleRange(dict);
                    return Rule.fromTerm(
                            Term.sequence(Term.named(rangeRule), argDelimiter()),
                            scope -> toMcDoubleBounds(scope.getOrThrow(ScalarPackratGrammars.DOUBLE_RANGE))
                    );
                });
            }

            if (effective instanceof FunctionArgument fa) {
                return getOrPut(dict, MC_FUNCTION, () -> {
                    NamedRule<CommandTrackedInput<S>, ScalarPackratGrammars.ParsedResourceId> resRule =
                            ScalarPackratGrammars.resourceId(dict, true);
                    return Rule.fromTerm(
                            Term.sequence(Term.named(resRule), argDelimiter()),
                            scope -> {
                                ScalarPackratGrammars.ParsedResourceId res =
                                        scope.getOrThrow(ScalarPackratGrammars.RESOURCE_OR_TAG);
                                return parseFunctionViaVanilla(fa, res.formatted());
                            }
                    );
                });
            }

            if (effective instanceof DimensionArgument) {
                return getOrPut(dict, MC_DIMENSION, () -> {
                    NamedRule<CommandTrackedInput<S>, ScalarPackratGrammars.ParsedResourceId> resRule =
                            ScalarPackratGrammars.resourceId(dict, false);
                    return Rule.fromTerm(
                            Term.sequence(Term.named(resRule), argDelimiter()),
                            scope -> {
                                ScalarPackratGrammars.ParsedResourceId res =
                                        scope.getOrThrow(ScalarPackratGrammars.RESOURCE_ID);
                                Identifier id = Identifier.tryBuild(res.id().namespace(), res.id().path());
                                if (id == null) return null;
                                //? if >=26.4 {
                                return ResourceKey.create(Registries.DIMENSION, id);
                                //? } else {
                                //return id;
                                //? }
                            }
                    );
                });
            }

            if (effective instanceof SwizzleArgument) {
                return getOrPut(dict, MC_SWIZZLE, () -> {
                    NamedRule<CommandTrackedInput<S>, Integer> swizRule = ScalarPackratGrammars.swizzle(dict);
                    return Rule.fromTerm(
                            Term.sequence(Term.named(swizRule), argDelimiter()),
                            scope -> toAxisEnumSet(scope.getOrThrow(ScalarPackratGrammars.SWIZZLE))
                    );
                });
            }

            if (effective instanceof IdentifierArgument) {
                return getOrPut(dict, MC_IDENTIFIER, () -> {
                    NamedRule<CommandTrackedInput<S>, ScalarPackratGrammars.ParsedResourceId> resRule =
                            ScalarPackratGrammars.resourceId(dict, false);
                    return Rule.fromTerm(
                            Term.sequence(Term.named(resRule), argDelimiter()),
                            scope -> {
                                ScalarPackratGrammars.ParsedResourceId res =
                                        scope.getOrThrow(ScalarPackratGrammars.RESOURCE_ID);
                                return Identifier.tryBuild(res.id().namespace(), res.id().path());
                            }
                    );
                });
            }

            if (effective instanceof EntityArgument ea) {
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
        //? if >=26.4 {
        if (src instanceof ParseContext pc) {
            return pc.allowsSelectors();
        }
        if (src instanceof PermissionSetSupplier pss) {
            return pss.permissions().hasPermission(Permissions.COMMANDS_ENTITY_SELECTORS);
        }
        return true;
        //? } else {
        //return EntitySelectorParser.allowSelectors(src);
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
            //? if >=26.4 {
            EntitySelector parsed = ea.parse(reader, Mc26ArgUnpacker.ALLOW_SELECTORS_PARSE_CTX);
            //? } else {
            //EntitySelector parsed = ea.parse(reader);
            //? }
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
            //? if >=26.4 {
            ea.parse(new StringReader("@a"), Mc26ArgUnpacker.ALLOW_SELECTORS_PARSE_CTX);
            //? } else {
            //ea.parse(new StringReader("@a"));
            //? }
            return false;
        } catch (Exception ignored) {
            return true;
        }
    }

    private static boolean probeEntityArgPlayersOnly(EntityArgument ea) {
        try {
            //? if >=26.4 {
            ea.parse(new StringReader("@e[limit=1]"), Mc26ArgUnpacker.ALLOW_SELECTORS_PARSE_CTX);
            //? } else {
            //ea.parse(new StringReader("@e[limit=1]"));
            //? }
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

    private static Object parseFunctionViaVanilla(FunctionArgument fa, String formatted) {
        try {
            StringReader reader = new StringReader(formatted);
            Object parsed = fa.parse(reader);
            return reader.canRead() ? null : parsed;
        } catch (Exception ignored) {
            return null;
        }
    }

    private static EnumSet<Direction.Axis> toAxisEnumSet(int mask) {
        EnumSet<Direction.Axis> set = EnumSet.noneOf(Direction.Axis.class);
        if ((mask & StateLoc.ALIGN_X) != 0) set.add(Direction.Axis.X);
        if ((mask & StateLoc.ALIGN_Y) != 0) set.add(Direction.Axis.Y);
        if ((mask & StateLoc.ALIGN_Z) != 0) set.add(Direction.Axis.Z);
        return set.isEmpty() ? null : set;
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
