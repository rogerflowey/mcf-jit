package com.mcfjit.frontend.packrat.grammar;

import com.mcfjit.frontend.packrat.core.Atom;
import com.mcfjit.frontend.packrat.core.Dictionary;
import com.mcfjit.frontend.packrat.core.Grammar;
import com.mcfjit.frontend.packrat.core.NamedRule;
import com.mcfjit.frontend.packrat.core.Rule;
import com.mcfjit.frontend.packrat.core.StringTerms;
import com.mcfjit.frontend.packrat.core.Term;
import com.mcfjit.frontend.packrat.core.TrackedInput;
import com.mcfjit.ir.model.NbtValue;
import com.mcfjit.ir.model.ResourceId;
import com.mcfjit.ir.model.ScoreRange;
import com.mcfjit.ir.model.SelectorPlan;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Pure-functional, fine-grained Packrat grammar for Minecraft entity selectors
 * ({@code @s}, {@code @e[...]}, {@code @a[...]}, {@code @p[...]}, {@code @n[...]}, {@code @r[...]},
 * or plain player/entity names and UUIDs).
 * <p>
 * Every selector option ({@code key=value}), option key, score entry inside {@code scores={...}},
 * advancement entry inside {@code advancements={...}}, and nested SNBT compound inside
 * {@code nbt=[!]{...}} (reusing {@link SnbtPackratGrammar#SNBT_COMPOUND}) is an independently
 * memoized {@link NamedRule}. Editing a single option (e.g. {@code tag=$(t)}) reuses all sibling
 * options and their nested ASTs in O(1).
 */
public final class EntitySelectorPackratGrammar {

    public static final Atom<ParsedSelector> SELECTOR = Atom.of("selector:selector");
    public static final Atom<ParsedSelector> AT_SELECTOR = Atom.of("selector:at_selector");
    public static final Atom<ParsedSelector> NAMED_ENTITY = Atom.of("selector:named_entity");
    public static final Atom<SelectorPlan.SelectorBase> SELECTOR_BASE = Atom.of("selector:base");
    public static final Atom<SelectorOption> SELECTOR_OPTION = Atom.of("selector:option");
    public static final Atom<String> OPTION_KEY = Atom.of("selector:option_key");
    public static final Atom<ScoreEntry> SCORE_ENTRY = Atom.of("selector:score_entry");
    public static final Atom<String> SCORE_OBJECTIVE = Atom.of("selector:score_objective");
    public static final Atom<AdvancementEntry> ADVANCEMENT_ENTRY = Atom.of("selector:advancement_entry");
    public static final Atom<Map.Entry<String, Boolean>> ADVANCEMENT_CRITERION = Atom.of("selector:advancement_criterion");

    private static final Atom<SelectorOption.TypeOption> OPT_TYPE = Atom.of("selector:val_type");
    private static final Atom<SelectorOption.TagOption> OPT_TAG = Atom.of("selector:val_tag");
    private static final Atom<SelectorOption.DistanceOption> OPT_DISTANCE = Atom.of("selector:val_distance");
    private static final Atom<SelectorOption.LimitOption> OPT_LIMIT = Atom.of("selector:val_limit");
    private static final Atom<SelectorOption.SortOption> OPT_SORT = Atom.of("selector:val_sort");
    private static final Atom<SelectorOption.ScoresOption> OPT_SCORES = Atom.of("selector:val_scores");
    private static final Atom<SelectorOption.NbtOption> OPT_NBT = Atom.of("selector:val_nbt");
    private static final Atom<SelectorOption.NameOption> OPT_NAME = Atom.of("selector:val_name");
    private static final Atom<Double> OPT_COORD_VAL = Atom.of("selector:val_coord");
    private static final Atom<GrammarSupport.DoubleRange> OPT_ROT_VAL = Atom.of("selector:val_rot");
    private static final Atom<SelectorOption.LevelOption> OPT_LEVEL = Atom.of("selector:val_level");
    private static final Atom<SelectorOption.GamemodeOption> OPT_GAMEMODE = Atom.of("selector:val_gamemode");
    private static final Atom<SelectorOption.TeamOption> OPT_TEAM = Atom.of("selector:val_team");
    private static final Atom<SelectorOption.PredicateOption> OPT_PREDICATE = Atom.of("selector:val_predicate");
    private static final Atom<SelectorOption.AdvancementsOption> OPT_ADVANCEMENTS = Atom.of("selector:val_advancements");

    private static final Atom<List<SelectorOption>> OPTION_LIST = Atom.of("selector:option_list");
    private static final Atom<List<ScoreEntry>> SCORE_ENTRIES = Atom.of("selector:score_entries");
    private static final Atom<List<AdvancementEntry>> ADVANCEMENT_ENTRIES = Atom.of("selector:advancement_entries");
    private static final Atom<List<Map.Entry<String, Boolean>>> CRITERION_ENTRIES = Atom.of("selector:criterion_entries");
    private static final Atom<Boolean> NEGATED = Atom.of("selector:negated");
    private static final Atom<Boolean> BOOL_VAL = Atom.of("selector:bool_val");
    private static final Atom<String> STR_VAL = Atom.of("selector:str_val");
    private static final Atom<SelectorPlan.SelectorSort> SORT_VAL = Atom.of("selector:sort_val");
    private static final Atom<AdvancementPredicate> ADV_PRED = Atom.of("selector:adv_pred");
    private static final Atom<ParsedSelector> TOP_SELECTOR = Atom.of("selector:top");
    private static final Atom<SelectorPlan> TOP_SELECTOR_PLAN = Atom.of("selector:top_plan");

    private EntitySelectorPackratGrammar() {
    }

    /** A single score range constraint inside {@code scores={obj=range,...}}. */
    public record ScoreEntry(String objective, ScoreRange range) {
        public ScoreEntry {
            Objects.requireNonNull(objective, "objective");
            Objects.requireNonNull(range, "range");
        }
    }

    /** Advancement predicate inside {@code advancements={id=true|false|{crit=bool,...}}}. */
    public sealed interface AdvancementPredicate permits
            AdvancementPredicate.Done,
            AdvancementPredicate.Criteria {
        record Done(boolean expected) implements AdvancementPredicate {
        }

        record Criteria(Map<String, Boolean> criteria) implements AdvancementPredicate {
            public Criteria {
                criteria = Map.copyOf(Objects.requireNonNull(criteria, "criteria"));
            }
        }
    }

    /** Single advancement filter inside {@code advancements={...}}. */
    public record AdvancementEntry(ResourceId advancement, AdvancementPredicate predicate) {
        public AdvancementEntry {
            Objects.requireNonNull(advancement, "advancement");
            Objects.requireNonNull(predicate, "predicate");
        }
    }

    /** Structured representation of each parsed {@code key=value} selector argument. */
    public sealed interface SelectorOption permits
            SelectorOption.TypeOption,
            SelectorOption.TagOption,
            SelectorOption.DistanceOption,
            SelectorOption.LimitOption,
            SelectorOption.SortOption,
            SelectorOption.ScoresOption,
            SelectorOption.NbtOption,
            SelectorOption.NameOption,
            SelectorOption.CoordOption,
            SelectorOption.RotationOption,
            SelectorOption.LevelOption,
            SelectorOption.GamemodeOption,
            SelectorOption.TeamOption,
            SelectorOption.PredicateOption,
            SelectorOption.AdvancementsOption {

        record TypeOption(ResourceId type, boolean isTag, boolean negated) implements SelectorOption {
            public TypeOption {
                Objects.requireNonNull(type, "type");
            }
        }

        record TagOption(String tag, boolean negated) implements SelectorOption {
            public TagOption {
                Objects.requireNonNull(tag, "tag");
            }
        }

        record DistanceOption(Double min, Double max) implements SelectorOption {
        }

        record LimitOption(int limit) implements SelectorOption {
        }

        record SortOption(SelectorPlan.SelectorSort sort) implements SelectorOption {
            public SortOption {
                Objects.requireNonNull(sort, "sort");
            }
        }

        record ScoresOption(List<ScoreEntry> entries) implements SelectorOption {
            public ScoresOption {
                entries = List.copyOf(Objects.requireNonNull(entries, "entries"));
            }
        }

        record NbtOption(NbtValue.NbtCompound nbt, boolean negated) implements SelectorOption {
            public NbtOption {
                Objects.requireNonNull(nbt, "nbt");
            }
        }

        record NameOption(String name, boolean negated) implements SelectorOption {
            public NameOption {
                Objects.requireNonNull(name, "name");
            }
        }

        record CoordOption(String axis, double value) implements SelectorOption {
            public CoordOption {
                Objects.requireNonNull(axis, "axis");
            }
        }

        record RotationOption(String axis, Double min, Double max) implements SelectorOption {
            public RotationOption {
                Objects.requireNonNull(axis, "axis");
            }
        }

        record LevelOption(ScoreRange range) implements SelectorOption {
            public LevelOption {
                Objects.requireNonNull(range, "range");
            }
        }

        record GamemodeOption(String gamemode, boolean negated) implements SelectorOption {
            public GamemodeOption {
                Objects.requireNonNull(gamemode, "gamemode");
            }
        }

        record TeamOption(String team, boolean negated) implements SelectorOption {
            public TeamOption {
                Objects.requireNonNull(team, "team");
            }
        }

        record PredicateOption(ResourceId predicate, boolean negated) implements SelectorOption {
            public PredicateOption {
                Objects.requireNonNull(predicate, "predicate");
            }
        }

        record AdvancementsOption(List<AdvancementEntry> entries) implements SelectorOption {
            public AdvancementsOption {
                entries = List.copyOf(Objects.requireNonNull(entries, "entries"));
            }
        }
    }

    /**
     * Full structured AST of a parsed Minecraft entity selector, directly convertible to
     * {@link SelectorPlan}.
     */
    public record ParsedSelector(
            SelectorPlan.SelectorBase base,
            String namedTarget,
            List<SelectorOption> options,
            String rawText
    ) {
        public ParsedSelector {
            Objects.requireNonNull(base, "base");
            options = List.copyOf(Objects.requireNonNull(options, "options"));
            Objects.requireNonNull(rawText, "rawText");
        }

        /** Converts this parsed selector into the IR {@link SelectorPlan}. */
        public SelectorPlan toSelectorPlan() {
            if (base == SelectorPlan.SelectorBase.NAMED_ENTITY) {
                return new SelectorPlan(
                        SelectorPlan.SelectorBase.NAMED_ENTITY,
                        null,
                        false,
                        Set.of(),
                        Set.of(),
                        null,
                        null,
                        1,
                        SelectorPlan.SelectorSort.ARBITRARY,
                        Map.of(),
                        namedTarget,
                        rawText,
                        0
                );
            }
            if (base == SelectorPlan.SelectorBase.SELF && options.isEmpty() && rawText.equals("@s")) {
                return SelectorPlan.SELF;
            }

            SelectorPlan.SelectorSort sort = switch (base) {
                case NEAREST_PLAYER, NEAREST_ENTITY -> SelectorPlan.SelectorSort.NEAREST;
                case RANDOM_PLAYER -> SelectorPlan.SelectorSort.RANDOM;
                default -> SelectorPlan.SelectorSort.ARBITRARY;
            };
            Integer limit = switch (base) {
                case SELF, NEAREST_PLAYER, NEAREST_ENTITY, RANDOM_PLAYER -> 1;
                default -> null;
            };

            String entityType = null;
            boolean entityTypeNegated = false;
            boolean sawType = false;
            Set<String> reqTags = new LinkedHashSet<>();
            Set<String> excTags = new LinkedHashSet<>();
            Double minDist = null;
            Double maxDist = null;
            Map<String, ScoreRange> scores = new LinkedHashMap<>();
            String named = null;
            int extraFlags = 0;

            for (SelectorOption opt : options) {
                switch (opt) {
                    case SelectorOption.TypeOption t -> {
                        if (sawType) {
                            extraFlags |= SelectorPlan.FILTER_OPAQUE;
                        }
                        sawType = true;
                        entityTypeNegated = t.negated();
                        entityType = t.isTag() ? "#" + t.type() : t.type().toString();
                    }
                    case SelectorOption.TagOption t -> {
                        if (t.tag().isEmpty()) {
                            extraFlags |= SelectorPlan.FILTER_ANY_TAG;
                        } else if (t.negated()) {
                            excTags.add(t.tag());
                        } else {
                            reqTags.add(t.tag());
                        }
                    }
                    case SelectorOption.DistanceOption d -> {
                        minDist = d.min();
                        maxDist = d.max();
                    }
                    case SelectorOption.LimitOption l -> limit = l.limit();
                    case SelectorOption.SortOption s -> sort = s.sort();
                    case SelectorOption.ScoresOption sc -> {
                        for (ScoreEntry se : sc.entries()) {
                            scores.put(se.objective(), se.range());
                        }
                    }
                    case SelectorOption.NameOption n -> named = n.negated() ? "!" + n.name() : n.name();
                    case SelectorOption.CoordOption ignored -> extraFlags |= SelectorPlan.FILTER_POS_VOLUME;
                    case SelectorOption.RotationOption ignored -> extraFlags |= SelectorPlan.FILTER_ROTATION;
                    case SelectorOption.GamemodeOption ignored -> extraFlags |= SelectorPlan.FILTER_GAMEMODE;
                    case SelectorOption.TeamOption ignored -> extraFlags |= SelectorPlan.FILTER_TEAM;
                    case SelectorOption.LevelOption ignored -> extraFlags |= SelectorPlan.FILTER_LEVEL;
                    case SelectorOption.NbtOption ignored -> extraFlags |= SelectorPlan.FILTER_NBT;
                    case SelectorOption.PredicateOption ignored -> extraFlags |= SelectorPlan.FILTER_PREDICATE;
                    case SelectorOption.AdvancementsOption ignored -> extraFlags |= SelectorPlan.FILTER_ADVANCEMENTS;
                }
            }

            return new SelectorPlan(
                    base,
                    entityType,
                    entityTypeNegated,
                    reqTags,
                    excTags,
                    minDist,
                    maxDist,
                    limit,
                    sort,
                    scores,
                    named,
                    rawText,
                    extraFlags
            );
        }
    }

    /** Handles to the installed entity selector rules in a {@link Dictionary}. */
    public record SelectorRules<S extends TrackedInput>(
            NamedRule<S, ParsedSelector> selectorRule,
            NamedRule<S, SelectorPlan.SelectorBase> selectorBaseRule,
            NamedRule<S, SelectorOption> optionRule,
            NamedRule<S, String> optionKeyRule,
            NamedRule<S, ScoreEntry> scoreEntryRule,
            NamedRule<S, NbtValue.NbtCompound> nbtCompoundRule
    ) {
    }

    /** Installs (idempotently) entity selector rules and required SNBT/scalar sub-rules into {@code dict}. */
    public static <S extends TrackedInput> SelectorRules<S> install(Dictionary<S> dict) {
        Objects.requireNonNull(dict, "dict");
        return install(dict, SnbtPackratGrammar.install(dict));
    }

    /** Installs (idempotently) entity selector rules into {@code dict}, reusing {@code snbt}. */
    public static <S extends TrackedInput> SelectorRules<S> install(
            Dictionary<S> dict,
            SnbtPackratGrammar.SnbtRules<S> snbt
    ) {
        Objects.requireNonNull(dict, "dict");
        Objects.requireNonNull(snbt, "snbt");
        if (GrammarSupport.isBound(dict, SELECTOR)) {
            return new SelectorRules<>(
                    dict.getOrThrow(SELECTOR),
                    dict.getOrThrow(SELECTOR_BASE),
                    dict.getOrThrow(SELECTOR_OPTION),
                    dict.getOrThrow(OPTION_KEY),
                    dict.getOrThrow(SCORE_ENTRY),
                    snbt.compoundRule()
            );
        }

        NamedRule<S, ScalarPackratGrammars.ParsedResourceId> resourceOrTagRule =
                ScalarPackratGrammars.resourceId(dict, true);
        NamedRule<S, ScalarPackratGrammars.ParsedResourceId> resourceIdRule =
                ScalarPackratGrammars.resourceId(dict, false);
        NamedRule<S, ScoreRange> scoreRangeRule = ScalarPackratGrammars.scoreRange(dict);

        Term<S> ws = StringTerms.whitespace();
        Term<S> commaSep = Term.sequence(ws, StringTerms.character(','), ws);
        Term<S> optBang = Term.optional(Term.sequence(StringTerms.character('!'), ws, Term.marker(NEGATED, Boolean.TRUE)));

        NamedRule<S, SelectorPlan.SelectorBase> selectorBaseRule = dict.put(
                SELECTOR_BASE,
                Term.sequence(
                        StringTerms.character('@'),
                        Term.alternative(
                                Term.sequence(StringTerms.character('s'), Term.marker(SELECTOR_BASE, SelectorPlan.SelectorBase.SELF)),
                                Term.sequence(StringTerms.character('e'), Term.marker(SELECTOR_BASE, SelectorPlan.SelectorBase.ALL_ENTITIES)),
                                Term.sequence(StringTerms.character('a'), Term.marker(SELECTOR_BASE, SelectorPlan.SelectorBase.ALL_PLAYERS)),
                                Term.sequence(StringTerms.character('p'), Term.marker(SELECTOR_BASE, SelectorPlan.SelectorBase.NEAREST_PLAYER)),
                                Term.sequence(StringTerms.character('n'), Term.marker(SELECTOR_BASE, SelectorPlan.SelectorBase.NEAREST_ENTITY)),
                                Term.sequence(StringTerms.character('r'), Term.marker(SELECTOR_BASE, SelectorPlan.SelectorBase.RANDOM_PLAYER))
                        )
                ),
                scope -> scope.getOrThrow(SELECTOR_BASE)
        );

        NamedRule<S, String> optionKeyRule = dict.put(
                OPTION_KEY,
                StringTerms.charsWhile(c -> (c >= 'a' && c <= 'z') || c == '_', 1)
        );

        // ---- Per-option value rules ----

        NamedRule<S, SelectorOption.TypeOption> typeValRule = dict.put(
                OPT_TYPE,
                Term.sequence(optBang, Term.named(resourceOrTagRule, ScalarPackratGrammars.RESOURCE_OR_TAG)),
                scope -> {
                    ScalarPackratGrammars.ParsedResourceId res = scope.getOrThrow(ScalarPackratGrammars.RESOURCE_OR_TAG);
                    return new SelectorOption.TypeOption(res.id(), res.isTag(), scope.getOrDefault(NEGATED, Boolean.FALSE));
                }
        );

        NamedRule<S, SelectorOption.TagOption> tagValRule = dict.put(
                OPT_TAG,
                Term.sequence(optBang, StringTerms.charsWhile(GrammarSupport::isUnquotedChar, 0, STR_VAL)),
                scope -> new SelectorOption.TagOption(
                        scope.getOrDefault(STR_VAL, ""),
                        scope.getOrDefault(NEGATED, Boolean.FALSE)
                )
        );

        NamedRule<S, SelectorOption.DistanceOption> distanceValRule = dict.put(
                OPT_DISTANCE,
                state -> {
                    GrammarSupport.DoubleRange range = GrammarSupport.parseDoubleRange(state, true, true);
                    return range != null ? new SelectorOption.DistanceOption(range.min(), range.max()) : null;
                }
        );

        NamedRule<S, SelectorOption.LimitOption> limitValRule = dict.put(
                OPT_LIMIT,
                state -> {
                    Integer v = StringTerms.<S>integer().parse(state);
                    if (v == null || v < 1) {
                        return null;
                    }
                    if (state.input().canRead() && GrammarSupport.isUnquotedChar(state.input().peek())) {
                        return null;
                    }
                    return new SelectorOption.LimitOption(v);
                }
        );

        NamedRule<S, SelectorOption.SortOption> sortValRule = dict.put(
                OPT_SORT,
                Term.alternative(
                        Term.sequence(StringTerms.word("nearest", GrammarSupport::isUnquotedChar), Term.marker(SORT_VAL, SelectorPlan.SelectorSort.NEAREST)),
                        Term.sequence(StringTerms.word("furthest", GrammarSupport::isUnquotedChar), Term.marker(SORT_VAL, SelectorPlan.SelectorSort.FURTHEST)),
                        Term.sequence(StringTerms.word("random", GrammarSupport::isUnquotedChar), Term.marker(SORT_VAL, SelectorPlan.SelectorSort.RANDOM)),
                        Term.sequence(StringTerms.word("arbitrary", GrammarSupport::isUnquotedChar), Term.marker(SORT_VAL, SelectorPlan.SelectorSort.ARBITRARY))
                ),
                scope -> new SelectorOption.SortOption(scope.getOrThrow(SORT_VAL))
        );

        NamedRule<S, String> scoreObjectiveRule = dict.put(
                SCORE_OBJECTIVE,
                StringTerms.charsWhile(GrammarSupport::isUnquotedChar, 1)
        );

        NamedRule<S, ScoreEntry> scoreEntryRule = dict.put(
                SCORE_ENTRY,
                Term.sequence(
                        Term.named(scoreObjectiveRule),
                        ws,
                        StringTerms.character('='),
                        ws,
                        Term.named(scoreRangeRule)
                ),
                scope -> new ScoreEntry(
                        scope.getOrThrow(SCORE_OBJECTIVE),
                        scope.getOrThrow(ScalarPackratGrammars.SCORE_RANGE)
                )
        );

        NamedRule<S, SelectorOption.ScoresOption> scoresValRule = dict.put(
                OPT_SCORES,
                Term.sequence(
                        StringTerms.character('{'),
                        ws,
                        Term.repeatedWithSeparator(scoreEntryRule, SCORE_ENTRIES, commaSep, 0, true),
                        ws,
                        StringTerms.character('}')
                ),
                scope -> new SelectorOption.ScoresOption(scope.getOrThrow(SCORE_ENTRIES))
        );

        NamedRule<S, SelectorOption.NbtOption> nbtValRule = dict.put(
                OPT_NBT,
                Term.sequence(optBang, Term.named(snbt.compoundRule(), SnbtPackratGrammar.SNBT_COMPOUND)),
                scope -> new SelectorOption.NbtOption(
                        scope.getOrThrow(SnbtPackratGrammar.SNBT_COMPOUND),
                        scope.getOrDefault(NEGATED, Boolean.FALSE)
                )
        );

        NamedRule<S, SelectorOption.NameOption> nameValRule = dict.put(
                OPT_NAME,
                Term.sequence(
                        optBang,
                        Term.alternative(
                                Term.named(snbt.quotedStringRule(), STR_VAL),
                                StringTerms.charsWhile(GrammarSupport::isUnquotedChar, 1, STR_VAL)
                        )
                ),
                scope -> new SelectorOption.NameOption(
                        scope.getOrThrow(STR_VAL),
                        scope.getOrDefault(NEGATED, Boolean.FALSE)
                )
        );

        NamedRule<S, Double> coordValRule = dict.put(
                OPT_COORD_VAL,
                state -> {
                    S input = state.input();
                    int start = input.cursor();
                    GrammarSupport.ParsedDouble num = GrammarSupport.readBrigadierDouble(input);
                    if (num == null) {
                        return null;
                    }
                    if (input.canRead() && GrammarSupport.isUnquotedChar(input.peek())) {
                        input.setCursor(start);
                        return null;
                    }
                    return num.value();
                }
        );

        // Vanilla rotation ranges allow wrap-around (min > max) and negative values
        NamedRule<S, GrammarSupport.DoubleRange> rotValRule = dict.put(
                OPT_ROT_VAL,
                state -> GrammarSupport.parseDoubleRange(state, false, false)
        );

        NamedRule<S, SelectorOption.LevelOption> levelValRule = dict.put(
                OPT_LEVEL,
                Term.named(scoreRangeRule),
                scope -> {
                    ScoreRange range = scope.getOrThrow(ScalarPackratGrammars.SCORE_RANGE);
                    if ((range.min() != null && range.min() < 0) || (range.max() != null && range.max() < 0)) {
                        return null;
                    }
                    return new SelectorOption.LevelOption(range);
                }
        );

        NamedRule<S, SelectorOption.GamemodeOption> gamemodeValRule = dict.put(
                OPT_GAMEMODE,
                Term.sequence(
                        optBang,
                        Term.alternative(
                                Term.sequence(StringTerms.word("survival", GrammarSupport::isUnquotedChar), Term.marker(STR_VAL, "survival")),
                                Term.sequence(StringTerms.word("creative", GrammarSupport::isUnquotedChar), Term.marker(STR_VAL, "creative")),
                                Term.sequence(StringTerms.word("adventure", GrammarSupport::isUnquotedChar), Term.marker(STR_VAL, "adventure")),
                                Term.sequence(StringTerms.word("spectator", GrammarSupport::isUnquotedChar), Term.marker(STR_VAL, "spectator"))
                        )
                ),
                scope -> new SelectorOption.GamemodeOption(
                        scope.getOrThrow(STR_VAL),
                        scope.getOrDefault(NEGATED, Boolean.FALSE)
                )
        );

        NamedRule<S, SelectorOption.TeamOption> teamValRule = dict.put(
                OPT_TEAM,
                Term.sequence(optBang, StringTerms.charsWhile(GrammarSupport::isUnquotedChar, 0, STR_VAL)),
                scope -> new SelectorOption.TeamOption(
                        scope.getOrDefault(STR_VAL, ""),
                        scope.getOrDefault(NEGATED, Boolean.FALSE)
                )
        );

        NamedRule<S, SelectorOption.PredicateOption> predicateValRule = dict.put(
                OPT_PREDICATE,
                Term.sequence(optBang, Term.named(resourceIdRule, ScalarPackratGrammars.RESOURCE_ID)),
                scope -> new SelectorOption.PredicateOption(
                        scope.getOrThrow(ScalarPackratGrammars.RESOURCE_ID).id(),
                        scope.getOrDefault(NEGATED, Boolean.FALSE)
                )
        );

        Term<S> boolLiteral = Term.alternative(
                Term.sequence(StringTerms.word("true", GrammarSupport::isUnquotedChar), Term.marker(BOOL_VAL, Boolean.TRUE)),
                Term.sequence(StringTerms.word("false", GrammarSupport::isUnquotedChar), Term.marker(BOOL_VAL, Boolean.FALSE))
        );

        NamedRule<S, Map.Entry<String, Boolean>> advCriterionRule = dict.put(
                ADVANCEMENT_CRITERION,
                Term.sequence(
                        StringTerms.charsWhile(GrammarSupport::isUnquotedChar, 1, STR_VAL),
                        ws,
                        StringTerms.character('='),
                        ws,
                        boolLiteral
                ),
                scope -> Map.entry(scope.getOrThrow(STR_VAL), scope.getOrThrow(BOOL_VAL))
        );

        NamedRule<S, AdvancementEntry> advEntryRule = dict.put(
                ADVANCEMENT_ENTRY,
                Term.sequence(
                        Term.named(resourceIdRule, ScalarPackratGrammars.RESOURCE_ID),
                        ws,
                        StringTerms.character('='),
                        ws,
                        Term.alternative(
                                boolLiteral,
                                Term.sequence(
                                        StringTerms.character('{'),
                                        ws,
                                        Term.repeatedWithSeparator(advCriterionRule, CRITERION_ENTRIES, commaSep, 0, true),
                                        ws,
                                        StringTerms.character('}')
                                )
                        )
                ),
                scope -> {
                    ResourceId advId = scope.getOrThrow(ScalarPackratGrammars.RESOURCE_ID).id();
                    Boolean done = scope.get(BOOL_VAL);
                    AdvancementPredicate pred;
                    if (done != null) {
                        pred = new AdvancementPredicate.Done(done);
                    } else {
                        Map<String, Boolean> map = new LinkedHashMap<>();
                        for (Map.Entry<String, Boolean> e : scope.getOrThrow(CRITERION_ENTRIES)) {
                            map.put(e.getKey(), e.getValue());
                        }
                        pred = new AdvancementPredicate.Criteria(map);
                    }
                    return new AdvancementEntry(advId, pred);
                }
        );

        NamedRule<S, SelectorOption.AdvancementsOption> advancementsValRule = dict.put(
                OPT_ADVANCEMENTS,
                Term.sequence(
                        StringTerms.character('{'),
                        ws,
                        Term.repeatedWithSeparator(advEntryRule, ADVANCEMENT_ENTRIES, commaSep, 0, true),
                        ws,
                        StringTerms.character('}')
                ),
                scope -> new SelectorOption.AdvancementsOption(scope.getOrThrow(ADVANCEMENT_ENTRIES))
        );

        // ---- Independently memoized selector option rule with O(1) key dispatch ----

        NamedRule<S, SelectorOption> optionRule = dict.put(
                SELECTOR_OPTION,
                state -> {
                    int start = state.mark();
                    String key = state.parse(optionKeyRule);
                    if (key == null) {
                        return null;
                    }
                    S input = state.input();
                    while (input.canRead() && Character.isWhitespace(input.peek())) {
                        input.skip();
                    }
                    if (!input.consumeChar('=')) {
                        state.restore(start);
                        return null;
                    }
                    while (input.canRead() && Character.isWhitespace(input.peek())) {
                        input.skip();
                    }
                    SelectorOption result = switch (key) {
                        case "type" -> state.parse(typeValRule);
                        case "tag" -> state.parse(tagValRule);
                        case "distance" -> state.parse(distanceValRule);
                        case "limit" -> state.parse(limitValRule);
                        case "sort" -> state.parse(sortValRule);
                        case "scores" -> state.parse(scoresValRule);
                        case "nbt" -> state.parse(nbtValRule);
                        case "name" -> state.parse(nameValRule);
                        case "x", "y", "z", "dx", "dy", "dz" -> {
                            Double val = state.parse(coordValRule);
                            yield val != null ? new SelectorOption.CoordOption(key, val) : null;
                        }
                        case "x_rotation", "y_rotation" -> {
                            GrammarSupport.DoubleRange r = state.parse(rotValRule);
                            yield r != null ? new SelectorOption.RotationOption(key, r.min(), r.max()) : null;
                        }
                        case "level" -> state.parse(levelValRule);
                        case "gamemode" -> state.parse(gamemodeValRule);
                        case "team" -> state.parse(teamValRule);
                        case "predicate" -> state.parse(predicateValRule);
                        case "advancements" -> state.parse(advancementsValRule);
                        default -> null;
                    };
                    if (result == null) {
                        state.restore(start);
                        return null;
                    }
                    return result;
                }
        );

        // ---- Top-level @-selector and plain player/UUID rules ----

        Term<S> notNameChar = Term.negativeLookahead((state, scope, control) ->
                state.input().canRead() && isEntityNameChar(state.input().peek()));

        NamedRule<S, ParsedSelector> atSelectorRule = dict.put(
                AT_SELECTOR,
                GrammarSupport.withRawSlice(
                        Term.sequence(
                                Term.named(selectorBaseRule),
                                Term.alternative(
                                        Term.sequence(
                                                StringTerms.character('['),
                                                Term.cut(),
                                                ws,
                                                Term.repeatedWithSeparator(optionRule, OPTION_LIST, commaSep, 0, true),
                                                ws,
                                                StringTerms.character(']')
                                        ),
                                        Term.sequence(
                                                notNameChar,
                                                Term.marker(OPTION_LIST, List.of())
                                        )
                                )
                        ),
                        (scope, raw) -> new ParsedSelector(
                                scope.getOrThrow(SELECTOR_BASE),
                                null,
                                scope.getOrThrow(OPTION_LIST),
                                raw
                        )
                )
        );

        NamedRule<S, ParsedSelector> namedEntityRule = dict.put(
                NAMED_ENTITY,
                StringTerms.charsWhile(EntitySelectorPackratGrammar::isEntityNameChar, 1, STR_VAL),
                scope -> {
                    String name = scope.getOrThrow(STR_VAL);
                    return new ParsedSelector(SelectorPlan.SelectorBase.NAMED_ENTITY, name, List.of(), name);
                }
        );

        NamedRule<S, ParsedSelector> selectorRule = dict.put(
                SELECTOR,
                Term.alternative(
                        Term.named(atSelectorRule, SELECTOR),
                        Term.named(namedEntityRule, SELECTOR)
                ),
                scope -> scope.getOrThrow(SELECTOR)
        );

        return new SelectorRules<>(
                selectorRule,
                selectorBaseRule,
                optionRule,
                optionKeyRule,
                scoreEntryRule,
                snbt.compoundRule()
        );
    }

    /** Creates a standalone full-input grammar producing {@link ParsedSelector}. */
    public static <S extends TrackedInput> Grammar<S, ParsedSelector> createGrammar() {
        Dictionary<S> dict = new Dictionary<>();
        SelectorRules<S> rules = install(dict);
        NamedRule<S, ParsedSelector> top = dict.put(
                TOP_SELECTOR,
                Term.sequence(Term.named(rules.selectorRule(), TOP_SELECTOR), StringTerms.eof()),
                scope -> scope.getOrThrow(TOP_SELECTOR)
        );
        return new Grammar<>(dict, top);
    }

    /** Creates a standalone full-input grammar directly producing {@link SelectorPlan}. */
    public static <S extends TrackedInput> Grammar<S, SelectorPlan> createSelectorPlanGrammar() {
        Dictionary<S> dict = new Dictionary<>();
        SelectorRules<S> rules = install(dict);
        NamedRule<S, SelectorPlan> top = dict.put(
                TOP_SELECTOR_PLAN,
                Term.sequence(Term.named(rules.selectorRule(), TOP_SELECTOR), StringTerms.eof()),
                scope -> scope.getOrThrow(TOP_SELECTOR).toSelectorPlan()
        );
        return new Grammar<>(dict, top);
    }

    private static boolean isEntityNameChar(int c) {
        return (c >= 'a' && c <= 'z')
                || (c >= 'A' && c <= 'Z')
                || (c >= '0' && c <= '9')
                || c == '_'
                || c == '.'
                || c == '-';
    }
}
