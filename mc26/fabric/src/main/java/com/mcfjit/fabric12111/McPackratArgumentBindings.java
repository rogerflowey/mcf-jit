package com.mcfjit.fabric12111;

//? if >=26.3 {
import net.minecraft.advancements.predicates.MinMaxBounds;
//? } else {
//import net.minecraft.advancements.criterion.MinMaxBounds;
//? }
import com.mcfjit.frontend.McArgUnpacker;
import com.mcfjit.frontend.packrat.brigadier.ArgumentGrammarRegistry;
import com.mcfjit.frontend.packrat.brigadier.CommandTrackedInput;
import com.mcfjit.frontend.packrat.brigadier.OpaqueArgumentRule;
import com.mcfjit.frontend.packrat.core.Atom;
import com.mcfjit.frontend.packrat.core.Dictionary;
import com.mcfjit.frontend.packrat.core.NamedRule;
import com.mcfjit.frontend.packrat.core.Rule;
import com.mcfjit.frontend.packrat.core.StringTerms;
import com.mcfjit.frontend.packrat.core.Term;
import com.mcfjit.frontend.packrat.grammar.CoordsPackratGrammar;
import com.mcfjit.frontend.packrat.grammar.NbtPathPackratGrammar;
import com.mcfjit.frontend.packrat.grammar.ScalarPackratGrammars;
import com.mcfjit.frontend.packrat.grammar.SnbtHostOps;
import com.mcfjit.frontend.packrat.grammar.SnbtPackratGrammar;
import com.mcfjit.ir.model.DoubleRange;
import com.mcfjit.ir.model.NbtValue;
import com.mcfjit.ir.model.ScoreRange;
import com.mcfjit.ir.model.StateLoc;
import com.mojang.brigadier.StringReader;
import com.mojang.brigadier.arguments.ArgumentType;
import net.minecraft.commands.arguments.CompoundTagArgument;
import net.minecraft.commands.arguments.DimensionArgument;
import net.minecraft.commands.arguments.IdentifierArgument;
import net.minecraft.commands.arguments.NbtPathArgument;
import net.minecraft.commands.arguments.NbtTagArgument;
import net.minecraft.commands.arguments.RangeArgument;
import net.minecraft.commands.arguments.item.FunctionArgument;
import net.minecraft.commands.arguments.coordinates.BlockPosArgument;
import net.minecraft.commands.arguments.coordinates.ColumnPosArgument;
import net.minecraft.commands.arguments.coordinates.RotationArgument;
import net.minecraft.commands.arguments.coordinates.SwizzleArgument;
import net.minecraft.commands.arguments.coordinates.Vec2Argument;
import net.minecraft.commands.arguments.coordinates.Vec3Argument;
import net.minecraft.core.Direction;
//? if >=26.4 {
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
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
    private static final Atom<Object> MC_COMPOUND_TAG_VANILLA = Atom.of("mc26:compound_tag_vanilla");
    private static final Atom<Object> MC_NBT_TAG = Atom.of("mc26:nbt_tag");
    private static final Atom<Object> MC_NBT_TAG_VANILLA = Atom.of("mc26:nbt_tag_vanilla");
    private static final Atom<Object> MC_NBT_PATH = Atom.of("mc26:nbt_path");
    private static final Atom<Object> MC_NBT_PATH_VANILLA = Atom.of("mc26:nbt_path_vanilla");
    private static final Atom<Object> MC_VEC3_CENTER = Atom.of("mc26:vec3_center");
    private static final Atom<Object> MC_VEC3_RAW = Atom.of("mc26:vec3_raw");
    private static final Atom<Object> MC_BLOCK_POS = Atom.of("mc26:block_pos");
    private static final Atom<Object> MC_VEC2_CENTER = Atom.of("mc26:vec2_center");
    private static final Atom<Object> MC_VEC2_RAW = Atom.of("mc26:vec2_raw");
    private static final Atom<Object> MC_COLUMN_POS = Atom.of("mc26:column_pos");
    //? if >=26.4 {
    private static final Atom<Object> MC_VEC2_CENTER_VANILLA = Atom.of("mc26:vec2_center_vanilla");
    private static final Atom<Object> MC_VEC2_RAW_VANILLA = Atom.of("mc26:vec2_raw_vanilla");
    private static final Atom<Object> MC_COLUMN_POS_VANILLA = Atom.of("mc26:column_pos_vanilla");
    //? }
    private static final Atom<Object> MC_ROTATION = Atom.of("mc26:rotation");
    private static final Atom<Object> MC_INT_RANGE = Atom.of("mc26:int_range");
    private static final Atom<Object> MC_DOUBLE_RANGE = Atom.of("mc26:double_range");
    private static final Atom<Object> MC_SWIZZLE = Atom.of("mc26:swizzle");
    private static final Atom<Object> MC_IDENTIFIER = Atom.of("mc26:identifier");
    private static final Atom<Object> MC_DIMENSION = Atom.of("mc26:dimension");
    private static final Atom<Object> MC_FUNCTION = Atom.of("mc26:function");
    private static final Atom<Object> MC_OBJECTIVE = Atom.of("mc26:objective");

    private McPackratArgumentBindings() {
    }

    static ArgumentGrammarRegistry createRegistry() {
        return createRegistry(McSnbtHostOps.INSTANCE, ServerRuntimeCaches.HEADLESS_FALLBACK);
    }

    static ArgumentGrammarRegistry createRegistry(ServerRuntimeCaches caches) {
        return createRegistry(McSnbtHostOps.INSTANCE, caches);
    }

    static ArgumentGrammarRegistry createRegistry(SnbtHostOps snbtHostOps) {
        return createRegistry(snbtHostOps, ServerRuntimeCaches.HEADLESS_FALLBACK);
    }

    static ArgumentGrammarRegistry createRegistry(SnbtHostOps snbtHostOps, ServerRuntimeCaches caches) {
        return ArgumentGrammarRegistry.createDefault().register(new Mc26ArgumentRuleFactory(snbtHostOps, caches));
    }

    private static final class Mc26ArgumentRuleFactory implements ArgumentGrammarRegistry.ArgumentRuleFactory {

        private final SnbtHostOps snbtHostOps;
        private final ServerRuntimeCaches caches;

        Mc26ArgumentRuleFactory(SnbtHostOps snbtHostOps, ServerRuntimeCaches caches) {
            this.snbtHostOps = snbtHostOps != null ? snbtHostOps : McSnbtHostOps.INSTANCE;
            this.caches = caches != null ? caches : ServerRuntimeCaches.HEADLESS_FALLBACK;
        }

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
                    NamedRule<CommandTrackedInput<S>, Object> vanillaFallback = getOrPut(
                            dict, MC_COMPOUND_TAG_VANILLA, () -> new OpaqueArgumentRule<>(argType));
                    SnbtPackratGrammar.SnbtRules<CommandTrackedInput<S>> snbt =
                            SnbtPackratGrammar.install(dict, snbtHostOps);
                    return Rule.fromTerm(
                            Term.alternative(
                                    Term.sequence(Term.named(snbt.compoundRule()), argDelimiter()),
                                    Term.named(vanillaFallback)
                            ),
                            scope -> {
                                NbtValue.NbtCompound cmp = scope.get(SnbtPackratGrammar.SNBT_COMPOUND);
                                if (cmp != null) {
                                    Tag tag = NbtRuntimeOps.irNbtToMcTag(cmp);
                                    return (tag instanceof CompoundTag) ? tag : null;
                                }
                                Object fallback = scope.get(MC_COMPOUND_TAG_VANILLA);
                                return (fallback instanceof CompoundTag) ? fallback : null;
                            }
                    );
                });
            }

            if (effective instanceof NbtTagArgument) {
                return getOrPut(dict, MC_NBT_TAG, () -> {
                    NamedRule<CommandTrackedInput<S>, Object> vanillaFallback = getOrPut(
                            dict, MC_NBT_TAG_VANILLA, () -> new OpaqueArgumentRule<>(argType));
                    SnbtPackratGrammar.SnbtRules<CommandTrackedInput<S>> snbt =
                            SnbtPackratGrammar.install(dict, snbtHostOps);
                    return Rule.fromTerm(
                            Term.alternative(
                                    Term.sequence(Term.named(snbt.valueRule()), argDelimiter()),
                                    Term.named(vanillaFallback)
                            ),
                            scope -> {
                                NbtValue val = scope.get(SnbtPackratGrammar.SNBT_VALUE);
                                if (val != null) {
                                    return NbtRuntimeOps.irNbtToMcTag(val);
                                }
                                Object fallback = scope.get(MC_NBT_TAG_VANILLA);
                                return (fallback instanceof Tag) ? fallback : null;
                            }
                    );
                });
            }

            if (effective instanceof NbtPathArgument) {
                return getOrPut(dict, MC_NBT_PATH, () -> {
                    NamedRule<CommandTrackedInput<S>, Object> vanillaFallback = getOrPut(
                            dict, MC_NBT_PATH_VANILLA, () -> new OpaqueArgumentRule<>(argType));
                    NbtPathPackratGrammar.NbtPathRules<CommandTrackedInput<S>> nbtPath =
                            NbtPathPackratGrammar.install(dict, snbtHostOps);
                    return Rule.fromTermWithSlice(
                            Term.alternative(
                                    Term.sequence(Term.named(nbtPath.pathRule()), argDelimiter()),
                                    Term.named(vanillaFallback)
                            ),
                            (scope, raw) -> {
                                NbtPathPackratGrammar.ParsedNbtPath parsed =
                                        scope.get(NbtPathPackratGrammar.NBT_PATH);
                                if (parsed != null) {
                                    return NbtRuntimeOps.parsedPathToMcNbtPath(parsed, raw, caches);
                                }
                                Object fallback = scope.get(MC_NBT_PATH_VANILLA);
                                return (fallback instanceof NbtPathArgument.NbtPath) ? fallback : null;
                            }
                    );
                });
            }

            if (effective instanceof net.minecraft.commands.arguments.ObjectiveArgument) {
                return getOrPut(dict, MC_OBJECTIVE, () -> state -> {
                    CommandTrackedInput<S> input = state.input();
                    int start = input.cursor();
                    while (input.canRead() && com.mojang.brigadier.StringReader.isAllowedInUnquotedString(input.peek())) {
                        input.skip();
                    }
                    if (input.canRead() && input.peek() != ' ') {
                        input.setCursor(start);
                        return null;
                    }
                    return input.substring(start, input.cursor());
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
                    //? if >=26.4 {
                    Atom<Object> fallbackAtom = centerCorrect ? MC_VEC2_CENTER_VANILLA : MC_VEC2_RAW_VANILLA;
                    NamedRule<CommandTrackedInput<S>, Object> vanillaFallback = getOrPut(
                            dict, fallbackAtom, () -> new OpaqueArgumentRule<>(argType));
                    return Rule.fromTerm(
                            Term.alternative(
                                    Term.sequence(Term.named(coords.vec2Rule()), argDelimiter()),
                                    Term.named(vanillaFallback)
                            ),
                            scope -> {
                                CoordsPackratGrammar.ParsedVec2 v = scope.get(CoordsPackratGrammar.VEC2);
                                if (v != null) {
                                    return unpacker.makeVec2Coordinates(
                                            v.resolvedX(centerCorrect), v.x().relative(),
                                            v.resolvedZ(centerCorrect), v.z().relative()
                                    );
                                }
                                return scope.get(fallbackAtom);
                            }
                    );
                    //? } else {
                    //return Rule.fromTerm(
                    //        Term.sequence(Term.named(coords.vec2Rule()), argDelimiter()),
                    //        scope -> {
                    //            CoordsPackratGrammar.ParsedVec2 v = scope.getOrThrow(CoordsPackratGrammar.VEC2);
                    //            return unpacker.makeVec2Coordinates(
                    //                    v.resolvedX(centerCorrect), v.x().relative(),
                    //                    v.resolvedZ(centerCorrect), v.z().relative()
                    //            );
                    //        }
                    //);
                    //? }
                });
            }

            if (effective instanceof ColumnPosArgument) {
                return getOrPut(dict, MC_COLUMN_POS, () -> {
                    CoordsPackratGrammar.CoordsRules<CommandTrackedInput<S>> coords = CoordsPackratGrammar.install(dict);
                    //? if >=26.4 {
                    NamedRule<CommandTrackedInput<S>, Object> vanillaFallback = getOrPut(
                            dict, MC_COLUMN_POS_VANILLA, () -> new OpaqueArgumentRule<>(argType));
                    return Rule.fromTerm(
                            Term.alternative(
                                    Term.sequence(Term.named(coords.vec2Rule()), argDelimiter()),
                                    Term.named(vanillaFallback)
                            ),
                            scope -> {
                                CoordsPackratGrammar.ParsedVec2 v = scope.get(CoordsPackratGrammar.VEC2);
                                if (v != null) {
                                    if (!v.isValidIntCoords()) {
                                        return null;
                                    }
                                    return unpacker.makeVec2Coordinates(
                                            v.x().value(), v.x().relative(),
                                            v.z().value(), v.z().relative()
                                    );
                                }
                                return scope.get(MC_COLUMN_POS_VANILLA);
                            }
                    );
                    //? } else {
                    //return Rule.fromTerm(
                    //        Term.sequence(Term.named(coords.vec2Rule()), argDelimiter()),
                    //        scope -> {
                    //            CoordsPackratGrammar.ParsedVec2 v = scope.getOrThrow(CoordsPackratGrammar.VEC2);
                    //            if (!v.isValidIntCoords()) {
                    //                return null;
                    //            }
                    //            return unpacker.makeVec2Coordinates(
                    //                    v.x().value(), v.x().relative(),
                    //                    v.z().value(), v.z().relative()
                    //            );
                    //        }
                    //);
                    //? }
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
                                String ns = res.namespace().isEmpty() ? "minecraft" : res.namespace();
                                String formatted = res.isTag() ? ("#" + ns + ":" + res.path()) : (ns + ":" + res.path());
                                return parseFunctionViaVanilla(fa, formatted);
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
                                String ns = res.namespace().isEmpty() ? "minecraft" : res.namespace();
                                Identifier id = Identifier.tryBuild(ns, res.path());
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
                                String ns = res.namespace().isEmpty() ? "minecraft" : res.namespace();
                                return Identifier.tryBuild(ns, res.path());
                            }
                    );
                });
            }

            return null;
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
