package com.mcfjit.frontend.packrat.grammar;

import com.mcfjit.frontend.packrat.core.Atom;
import com.mcfjit.frontend.packrat.core.Dictionary;
import com.mcfjit.frontend.packrat.core.Grammar;
import com.mcfjit.frontend.packrat.core.NamedRule;
import com.mcfjit.frontend.packrat.core.StringTerms;
import com.mcfjit.frontend.packrat.core.Term;
import com.mcfjit.frontend.packrat.core.TrackedInput;
import com.mcfjit.ir.model.BlockMatcher;
import com.mcfjit.ir.model.NbtValue;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Pure-functional, fine-grained Packrat grammar for Minecraft block states and block predicates
 * ({@code #?namespace:block[prop1=val1,prop2=val2]{nbt...}}), producing {@link BlockMatcher} (and
 * {@link ParsedBlockState} when optional trailing block-entity SNBT is desired).
 * <p>
 * The block ID, each {@code key=value} state property, each property key/value, and the optional
 * trailing SNBT compound (reusing {@link SnbtPackratGrammar#SNBT_COMPOUND}) are independently
 * memoized {@link NamedRule}s.
 */
public final class BlockStatePackratGrammar {

    public static final Atom<BlockMatcher> BLOCK_MATCHER = Atom.of("block:matcher");
    public static final Atom<ParsedBlockState> BLOCK_STATE = Atom.of("block:state");
    public static final Atom<ScalarPackratGrammars.ParsedResourceId> BLOCK_ID = Atom.of("block:id");
    public static final Atom<Map.Entry<String, String>> STATE_PROPERTY = Atom.of("block:state_property");
    public static final Atom<String> PROPERTY_KEY = Atom.of("block:property_key");
    public static final Atom<String> PROPERTY_VALUE = Atom.of("block:property_value");

    private static final Atom<List<Map.Entry<String, String>>> STATE_PROPERTIES = Atom.of("block:state_properties");
    private static final Atom<BlockMatcher> TOP_BLOCK_MATCHER = Atom.of("block:top_matcher");
    private static final Atom<ParsedBlockState> TOP_BLOCK_STATE = Atom.of("block:top_state");

    private BlockStatePackratGrammar() {
    }

    /**
     * Full parsed block state combining {@link BlockMatcher} with optional trailing block-entity
     * SNBT ({@code null} when no trailing {@code {...}} compound is present).
     */
    public record ParsedBlockState(BlockMatcher matcher, NbtValue.NbtCompound nbt) {
        public ParsedBlockState {
            Objects.requireNonNull(matcher, "matcher");
        }
    }

    /** Handles to the installed block state rules in a {@link Dictionary}. */
    public record BlockStateRules<S extends TrackedInput>(
            NamedRule<S, BlockMatcher> blockMatcherRule,
            NamedRule<S, ParsedBlockState> blockStateRule,
            NamedRule<S, ScalarPackratGrammars.ParsedResourceId> blockIdRule,
            NamedRule<S, Map.Entry<String, String>> statePropertyRule,
            NamedRule<S, String> propertyKeyRule,
            NamedRule<S, String> propertyValueRule
    ) {
    }

    /** Installs (idempotently) block state rules and required SNBT/scalar rules into {@code dict}. */
    public static <S extends TrackedInput> BlockStateRules<S> install(Dictionary<S> dict) {
        Objects.requireNonNull(dict, "dict");
        return install(dict, SnbtPackratGrammar.install(dict));
    }

    /** Installs (idempotently) block state rules into {@code dict}, reusing {@code snbt}. */
    public static <S extends TrackedInput> BlockStateRules<S> install(
            Dictionary<S> dict,
            SnbtPackratGrammar.SnbtRules<S> snbt
    ) {
        Objects.requireNonNull(dict, "dict");
        Objects.requireNonNull(snbt, "snbt");
        if (GrammarSupport.isBound(dict, BLOCK_MATCHER)) {
            return new BlockStateRules<>(
                    dict.getOrThrow(BLOCK_MATCHER),
                    dict.getOrThrow(BLOCK_STATE),
                    dict.getOrThrow(BLOCK_ID),
                    dict.getOrThrow(STATE_PROPERTY),
                    dict.getOrThrow(PROPERTY_KEY),
                    dict.getOrThrow(PROPERTY_VALUE)
            );
        }

        NamedRule<S, ScalarPackratGrammars.ParsedResourceId> resOrTagRule =
                ScalarPackratGrammars.resourceId(dict, true);

        Term<S> ws = StringTerms.whitespace();
        Term<S> commaSep = Term.sequence(ws, StringTerms.character(','), ws);

        NamedRule<S, ScalarPackratGrammars.ParsedResourceId> blockIdRule = dict.put(
                BLOCK_ID,
                Term.named(resOrTagRule, BLOCK_ID),
                scope -> scope.getOrThrow(BLOCK_ID)
        );

        NamedRule<S, String> propertyKeyRule = dict.put(
                PROPERTY_KEY,
                StringTerms.charsWhile(GrammarSupport::isUnquotedChar, 1)
        );

        NamedRule<S, String> propertyValueRule = dict.put(
                PROPERTY_VALUE,
                StringTerms.charsWhile(GrammarSupport::isUnquotedChar, 1)
        );

        NamedRule<S, Map.Entry<String, String>> statePropertyRule = dict.put(
                STATE_PROPERTY,
                Term.sequence(
                        Term.named(propertyKeyRule),
                        ws,
                        StringTerms.character('='),
                        ws,
                        Term.named(propertyValueRule)
                ),
                scope -> Map.entry(scope.getOrThrow(PROPERTY_KEY), scope.getOrThrow(PROPERTY_VALUE))
        );

        NamedRule<S, ParsedBlockState> blockStateRule = dict.put(
                BLOCK_STATE,
                Term.sequence(
                        Term.named(blockIdRule),
                        Term.optional(Term.sequence(
                                StringTerms.character('['),
                                Term.cut(),
                                ws,
                                Term.repeatedWithSeparator(statePropertyRule, STATE_PROPERTIES, commaSep, 0, false),
                                ws,
                                StringTerms.character(']')
                        )),
                        Term.optional(Term.sequence(
                                Term.positiveLookahead(StringTerms.character('{')),
                                Term.cut(),
                                Term.named(snbt.compoundRule(), SnbtPackratGrammar.SNBT_COMPOUND)
                        ))
                ),
                scope -> {
                    ScalarPackratGrammars.ParsedResourceId id = scope.getOrThrow(BLOCK_ID);
                    List<Map.Entry<String, String>> props = scope.get(STATE_PROPERTIES);
                    Map<String, String> propMap = new LinkedHashMap<>();
                    if (props != null) {
                        for (Map.Entry<String, String> e : props) {
                            propMap.put(e.getKey(), e.getValue());
                        }
                    }
                    BlockMatcher matcher = new BlockMatcher(id.id(), id.isTag(), propMap);
                    NbtValue.NbtCompound nbt = scope.get(SnbtPackratGrammar.SNBT_COMPOUND);
                    return new ParsedBlockState(matcher, nbt);
                }
        );

        NamedRule<S, BlockMatcher> blockMatcherRule = dict.put(
                BLOCK_MATCHER,
                Term.named(blockStateRule),
                scope -> scope.getOrThrow(BLOCK_STATE).matcher()
        );

        return new BlockStateRules<>(
                blockMatcherRule,
                blockStateRule,
                blockIdRule,
                statePropertyRule,
                propertyKeyRule,
                propertyValueRule
        );
    }

    /** Creates a standalone full-input grammar producing {@link BlockMatcher}. */
    public static <S extends TrackedInput> Grammar<S, BlockMatcher> createGrammar() {
        Dictionary<S> dict = new Dictionary<>();
        BlockStateRules<S> rules = install(dict);
        NamedRule<S, BlockMatcher> top = dict.put(
                TOP_BLOCK_MATCHER,
                Term.sequence(Term.named(rules.blockMatcherRule(), TOP_BLOCK_MATCHER), StringTerms.eof()),
                scope -> scope.getOrThrow(TOP_BLOCK_MATCHER)
        );
        return new Grammar<>(dict, top);
    }

    /** Creates a standalone full-input grammar producing {@link ParsedBlockState} (with optional NBT). */
    public static <S extends TrackedInput> Grammar<S, ParsedBlockState> createBlockStateGrammar() {
        Dictionary<S> dict = new Dictionary<>();
        BlockStateRules<S> rules = install(dict);
        NamedRule<S, ParsedBlockState> top = dict.put(
                TOP_BLOCK_STATE,
                Term.sequence(Term.named(rules.blockStateRule(), TOP_BLOCK_STATE), StringTerms.eof()),
                scope -> scope.getOrThrow(TOP_BLOCK_STATE)
        );
        return new Grammar<>(dict, top);
    }
}
