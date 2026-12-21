package com.mcfjit.frontend.packrat;

import com.mcfjit.frontend.McArgUnpacker;
import com.mcfjit.frontend.TestBrigadierFixture;
import com.mcfjit.frontend.TestBrigadierFixture.TestBlockArg;
import com.mcfjit.frontend.TestBrigadierFixture.TestCompoundOnlyArg;
import com.mcfjit.frontend.TestBrigadierFixture.TestCoords;
import com.mcfjit.frontend.TestBrigadierFixture.TestCoordsArg;
import com.mcfjit.frontend.TestBrigadierFixture.TestEntityArg;
import com.mcfjit.frontend.TestBrigadierFixture.TestIntRangeArg;
import com.mcfjit.frontend.TestBrigadierFixture.TestNbtArg;
import com.mcfjit.frontend.TestBrigadierFixture.TestNbtPath;
import com.mcfjit.frontend.TestBrigadierFixture.TestNbtPathArg;
import com.mcfjit.frontend.TestBrigadierFixture.TestResRef;
import com.mcfjit.frontend.TestBrigadierFixture.TestResourceArg;
import com.mcfjit.frontend.TestBrigadierFixture.TestRot;
import com.mcfjit.frontend.TestBrigadierFixture.TestRotArg;
import com.mcfjit.frontend.TestBrigadierFixture.TestScoreHolder;
import com.mcfjit.frontend.TestBrigadierFixture.TestScoreHolderArg;
import com.mcfjit.frontend.TestBrigadierFixture.TestScoreOp;
import com.mcfjit.frontend.TestBrigadierFixture.TestScoreOpArg;
import com.mcfjit.frontend.TestBrigadierFixture.TestSelector;
import com.mcfjit.frontend.TestBrigadierFixture.TestSwizzle;
import com.mcfjit.frontend.TestBrigadierFixture.TestSwizzleArg;
import com.mcfjit.frontend.TestBrigadierFixture.TestVec2;
import com.mcfjit.frontend.TestBrigadierFixture.TestVec2Arg;
import com.mcfjit.frontend.packrat.brigadier.ArgumentGrammarRegistry;
import com.mcfjit.frontend.packrat.brigadier.CommandTrackedInput;
import com.mcfjit.frontend.packrat.core.Atom;
import com.mcfjit.frontend.packrat.core.Dictionary;
import com.mcfjit.frontend.packrat.core.NamedRule;
import com.mcfjit.frontend.packrat.core.Rule;
import com.mcfjit.frontend.packrat.core.StringTerms;
import com.mcfjit.frontend.packrat.core.Term;
import com.mcfjit.frontend.packrat.grammar.BlockStatePackratGrammar;
import com.mcfjit.frontend.packrat.grammar.CoordsPackratGrammar;
import com.mcfjit.frontend.packrat.grammar.EntitySelectorPackratGrammar;
import com.mcfjit.frontend.packrat.grammar.NbtPathPackratGrammar;
import com.mcfjit.frontend.packrat.grammar.ScalarPackratGrammars;
import com.mcfjit.frontend.packrat.grammar.SnbtPackratGrammar;
import com.mcfjit.ir.model.CompiledPath;
import com.mcfjit.ir.model.NbtValue;
import com.mcfjit.ir.model.ScoreArithKind;
import com.mcfjit.ir.model.ScoreHolder;
import com.mcfjit.ir.model.ScoreRange;
import com.mcfjit.ir.model.SelectorPlan;
import com.mojang.brigadier.arguments.ArgumentType;

import java.util.Objects;
import java.util.function.Supplier;

/**
 * Test helper binding all declarative Minecraft Packrat grammars from
 * {@code com.mcfjit.frontend.packrat.grammar.*} onto {@link ArgumentGrammarRegistry} for
 * {@link TestBrigadierFixture}'s mock Vanilla {@link ArgumentType}s.
 * <p>
 * Deliberately leaves {@link TestBrigadierFixture.TestUnknownModArg} and
 * {@link TestBrigadierFixture.TestPredicateArg} unregistered so they fall through automatically
 * to {@link com.mcfjit.frontend.packrat.brigadier.OpaqueArgumentRule}, proving black-box modded
 * argument compatibility.
 */
public final class TestPackratArgumentBindings {

    private static final Atom<Object> FIXTURE_NBT_VALUE = Atom.of("fixture:nbt_value");
    private static final Atom<Object> FIXTURE_NBT_COMPOUND = Atom.of("fixture:nbt_compound");
    private static final Atom<Object> FIXTURE_ENTITY = Atom.of("fixture:entity_selector");
    private static final Atom<Object> FIXTURE_COORDS = Atom.of("fixture:vec3");
    private static final Atom<Object> FIXTURE_ROT = Atom.of("fixture:rot");
    private static final Atom<Object> FIXTURE_VEC2 = Atom.of("fixture:vec2");
    private static final Atom<Object> FIXTURE_NBT_PATH = Atom.of("fixture:nbt_path");
    private static final Atom<Object> FIXTURE_BLOCK = Atom.of("fixture:block_state");
    private static final Atom<Object> FIXTURE_SCORE_HOLDER = Atom.of("fixture:score_holder");
    private static final Atom<Object> FIXTURE_INT_RANGE = Atom.of("fixture:int_range");
    private static final Atom<Object> FIXTURE_RESOURCE = Atom.of("fixture:resource_id");
    private static final Atom<Object> FIXTURE_SWIZZLE = Atom.of("fixture:swizzle");
    private static final Atom<Object> FIXTURE_SCORE_OP = Atom.of("fixture:score_op");

    private TestPackratArgumentBindings() {
    }

    /**
     * Creates an {@link ArgumentGrammarRegistry} pre-configured with built-in Brigadier rules and
     * fine-grained declarative Packrat rules for {@link TestBrigadierFixture}'s custom argument types.
     */
    public static ArgumentGrammarRegistry createFixtureRegistry(TestBrigadierFixture fx) {
        Objects.requireNonNull(fx, "fx");
        return ArgumentGrammarRegistry.createDefault().register(new FixtureArgumentRuleFactory());
    }

    private static final class FixtureArgumentRuleFactory implements ArgumentGrammarRegistry.ArgumentRuleFactory {

        @Override
        public <S> NamedRule<CommandTrackedInput<S>, Object> createRule(
                Dictionary<CommandTrackedInput<S>> dict,
                ArgumentType<?> argType,
                McArgUnpacker unpacker
        ) {
            if (argType instanceof TestNbtArg) {
                return getOrPut(dict, FIXTURE_NBT_VALUE, () -> {
                    SnbtPackratGrammar.SnbtRules<CommandTrackedInput<S>> snbt = SnbtPackratGrammar.install(dict);
                    return Rule.fromTermWithSlice(
                            Term.sequence(Term.named(snbt.valueRule()), argDelimiter()),
                            (scope, raw) -> raw.contains("$(") ? null : scope.getOrThrow(SnbtPackratGrammar.SNBT_VALUE)
                    );
                });
            }

            if (argType instanceof TestCompoundOnlyArg) {
                return getOrPut(dict, FIXTURE_NBT_COMPOUND, () -> {
                    SnbtPackratGrammar.SnbtRules<CommandTrackedInput<S>> snbt = SnbtPackratGrammar.install(dict);
                    return Rule.fromTermWithSlice(
                            Term.sequence(Term.named(snbt.compoundRule()), argDelimiter()),
                            (scope, raw) -> raw.contains("$(") ? null : scope.getOrThrow(SnbtPackratGrammar.SNBT_COMPOUND)
                    );
                });
            }

            if (argType instanceof TestEntityArg) {
                return getOrPut(dict, FIXTURE_ENTITY, () -> {
                    EntitySelectorPackratGrammar.SelectorRules<CommandTrackedInput<S>> sel =
                            EntitySelectorPackratGrammar.install(dict);
                    return Rule.fromTerm(
                            Term.sequence(Term.named(sel.selectorRule()), argDelimiter()),
                            scope -> {
                                EntitySelectorPackratGrammar.ParsedSelector parsed =
                                        scope.getOrThrow(EntitySelectorPackratGrammar.SELECTOR);
                                if (parsed.rawText().contains("$(")) {
                                    return null;
                                }
                                if (parsed.base() == SelectorPlan.SelectorBase.NAMED_ENTITY
                                        && !isValidFixtureEntityName(parsed.namedTarget())) {
                                    return null;
                                }
                                return new TestSelector(parsed.toSelectorPlan());
                            }
                    );
                });
            }

            if (argType instanceof TestCoordsArg) {
                return getOrPut(dict, FIXTURE_COORDS, () -> {
                    CoordsPackratGrammar.CoordsRules<CommandTrackedInput<S>> coords = CoordsPackratGrammar.install(dict);
                    return Rule.fromTerm(
                            Term.sequence(Term.named(coords.vec3Rule()), argDelimiter()),
                            scope -> {
                                CoordsPackratGrammar.ParsedVec3 v = scope.getOrThrow(CoordsPackratGrammar.VEC3);
                                return new TestCoords(
                                        v.x().value(), v.x().relative(),
                                        v.y().value(), v.y().relative(),
                                        v.z().value(), v.z().relative(),
                                        v.local()
                                );
                            }
                    );
                });
            }

            if (argType instanceof TestRotArg) {
                return getOrPut(dict, FIXTURE_ROT, () -> {
                    CoordsPackratGrammar.CoordsRules<CommandTrackedInput<S>> coords = CoordsPackratGrammar.install(dict);
                    return Rule.fromTerm(
                            Term.sequence(Term.named(coords.rotationRule()), argDelimiter()),
                            scope -> {
                                CoordsPackratGrammar.ParsedRotation r = scope.getOrThrow(CoordsPackratGrammar.ROTATION);
                                return new TestRot(
                                        (float) r.yaw().value(), r.yaw().relative(),
                                        (float) r.pitch().value(), r.pitch().relative()
                                );
                            }
                    );
                });
            }

            if (argType instanceof TestVec2Arg) {
                return getOrPut(dict, FIXTURE_VEC2, () -> {
                    CoordsPackratGrammar.CoordsRules<CommandTrackedInput<S>> coords = CoordsPackratGrammar.install(dict);
                    return Rule.fromTerm(
                            Term.sequence(Term.named(coords.vec2Rule()), argDelimiter()),
                            scope -> {
                                CoordsPackratGrammar.ParsedVec2 v = scope.getOrThrow(CoordsPackratGrammar.VEC2);
                                return new TestVec2(
                                        v.x().value(), v.x().relative(),
                                        v.z().value(), v.z().relative()
                                );
                            }
                    );
                });
            }

            if (argType instanceof TestNbtPathArg) {
                return getOrPut(dict, FIXTURE_NBT_PATH, () -> {
                    NbtPathPackratGrammar.NbtPathRules<CommandTrackedInput<S>> pathRules =
                            NbtPathPackratGrammar.install(dict);
                    return Rule.fromTerm(
                            Term.sequence(Term.named(pathRules.pathRule()), argDelimiter()),
                            scope -> {
                                CompiledPath path = scope.getOrThrow(NbtPathPackratGrammar.NBT_PATH);
                                if (path.rawPath().contains("$(")) {
                                    return null;
                                }
                                return new TestNbtPath(path);
                            }
                    );
                });
            }

            if (argType instanceof TestBlockArg) {
                return getOrPut(dict, FIXTURE_BLOCK, () -> {
                    BlockStatePackratGrammar.BlockStateRules<CommandTrackedInput<S>> blockRules =
                            BlockStatePackratGrammar.install(dict);
                    return Rule.fromTerm(
                            Term.sequence(Term.named(blockRules.blockStateRule()), argDelimiter()),
                            scope -> {
                                BlockStatePackratGrammar.ParsedBlockState bs =
                                        scope.getOrThrow(BlockStatePackratGrammar.BLOCK_STATE);
                                if (bs.nbt() != null) {
                                    return null;
                                }
                                return bs.matcher();
                            }
                    );
                });
            }

            if (argType instanceof TestScoreHolderArg) {
                return getOrPut(dict, FIXTURE_SCORE_HOLDER, () -> {
                    EntitySelectorPackratGrammar.install(dict);
                    NamedRule<CommandTrackedInput<S>, EntitySelectorPackratGrammar.ParsedSelector> atSelectorRule =
                            dict.getOrThrow(EntitySelectorPackratGrammar.AT_SELECTOR);
                    return state -> {
                        CommandTrackedInput<S> input = state.input();
                        if (!input.canRead()) {
                            return null;
                        }
                        int start = input.cursor();
                        if (input.peek() == '@') {
                            EntitySelectorPackratGrammar.ParsedSelector ps = state.parse(atSelectorRule);
                            if (ps == null || !atArgDelimiter(input) || ps.rawText().contains("$(")) {
                                input.setCursor(start);
                                return null;
                            }
                            ScoreHolder holder = (ps.base() == SelectorPlan.SelectorBase.SELF
                                    && ps.options().isEmpty()
                                    && ps.rawText().equals("@s"))
                                    ? ScoreHolder.SELF
                                    : new ScoreHolder.Selected(ps.toSelectorPlan());
                            return new TestScoreHolder(holder);
                        }
                        String tok = readBalancedNonSpaceTracked(input);
                        if (tok == null || tok.isEmpty() || tok.contains("$(")) {
                            input.setCursor(start);
                            return null;
                        }
                        return new TestScoreHolder(new ScoreHolder.Named(tok));
                    };
                });
            }

            if (argType instanceof TestIntRangeArg) {
                return getOrPut(dict, FIXTURE_INT_RANGE, () -> {
                    NamedRule<CommandTrackedInput<S>, ScoreRange> rangeRule = ScalarPackratGrammars.scoreRange(dict);
                    return Rule.fromTerm(
                            Term.sequence(Term.named(rangeRule), argDelimiter()),
                            scope -> scope.getOrThrow(ScalarPackratGrammars.SCORE_RANGE)
                    );
                });
            }

            if (argType instanceof TestResourceArg) {
                return getOrPut(dict, FIXTURE_RESOURCE, () -> {
                    NamedRule<CommandTrackedInput<S>, ScalarPackratGrammars.ParsedResourceId> resRule =
                            ScalarPackratGrammars.resourceId(dict, true);
                    return Rule.fromTerm(
                            Term.sequence(Term.named(resRule), argDelimiter()),
                            scope -> {
                                ScalarPackratGrammars.ParsedResourceId res =
                                        scope.getOrThrow(ScalarPackratGrammars.RESOURCE_OR_TAG);
                                return new TestResRef(res.id(), res.isTag());
                            }
                    );
                });
            }

            if (argType instanceof TestSwizzleArg) {
                return getOrPut(dict, FIXTURE_SWIZZLE, () -> {
                    NamedRule<CommandTrackedInput<S>, Integer> swizRule = ScalarPackratGrammars.swizzle(dict);
                    return Rule.fromTerm(
                            Term.sequence(Term.named(swizRule), argDelimiter()),
                            scope -> new TestSwizzle(scope.getOrThrow(ScalarPackratGrammars.SWIZZLE))
                    );
                });
            }

            if (argType instanceof TestScoreOpArg) {
                return getOrPut(dict, FIXTURE_SCORE_OP, () -> {
                    NamedRule<CommandTrackedInput<S>, ScoreArithKind> opRule = ScalarPackratGrammars.scoreOp(dict);
                    return Rule.fromTerm(
                            Term.sequence(Term.named(opRule), argDelimiter()),
                            scope -> new TestScoreOp(scope.getOrThrow(ScalarPackratGrammars.SCORE_OP))
                    );
                });
            }

            // Deliberately leave TestUnknownModArg, TestPredicateArg, and built-in Brigadier types
            // unhandled here so built-ins resolve natively and modded types use OpaqueArgumentRule.
            return null;
        }
    }

    private static <S> NamedRule<CommandTrackedInput<S>, Object> getOrPut(
            Dictionary<CommandTrackedInput<S>> dict,
            Atom<Object> atom,
            Supplier<Rule<CommandTrackedInput<S>, Object>> supplier
    ) {
        try {
            return dict.getOrThrow(atom);
        } catch (IllegalStateException ignored) {
            return dict.put(atom, supplier.get());
        }
    }

    private static <S> Term<CommandTrackedInput<S>> argDelimiter() {
        return Term.alternative(
                StringTerms.eof(),
                Term.positiveLookahead(StringTerms.character(' '))
        );
    }

    private static boolean atArgDelimiter(CommandTrackedInput<?> input) {
        return !input.canRead() || input.peek() == ' ';
    }

    private static boolean isValidFixtureEntityName(String s) {
        if (s == null || s.isEmpty()) {
            return false;
        }
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (!((c >= 'a' && c <= 'z')
                    || (c >= 'A' && c <= 'Z')
                    || (c >= '0' && c <= '9')
                    || c == '_'
                    || c == '-')) {
                return false;
            }
        }
        return true;
    }

    private static String readBalancedNonSpaceTracked(CommandTrackedInput<?> input) {
        int start = input.cursor();
        int brace = 0;
        int bracket = 0;
        boolean inQ = false;
        char q = 0;
        while (input.canRead()) {
            char c = input.peek();
            if (inQ) {
                input.skip();
                if (c == '\\' && input.canRead()) {
                    input.skip();
                    continue;
                }
                if (c == q) {
                    inQ = false;
                }
                continue;
            }
            if (c == ' ' && brace == 0 && bracket == 0) {
                break;
            }
            if (c == '"' || c == '\'') {
                inQ = true;
                q = c;
            } else if (c == '{') {
                brace++;
            } else if (c == '}') {
                if (brace == 0) {
                    return null;
                }
                brace--;
            } else if (c == '[') {
                bracket++;
            } else if (c == ']') {
                if (bracket == 0) {
                    return null;
                }
                bracket--;
            }
            input.skip();
        }
        if (inQ || brace != 0 || bracket != 0) {
            return null;
        }
        return input.substring(start, input.cursor());
    }
}
