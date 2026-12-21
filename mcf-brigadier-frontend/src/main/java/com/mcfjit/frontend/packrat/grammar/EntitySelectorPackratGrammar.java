package com.mcfjit.frontend.packrat.grammar;

import com.mcfjit.frontend.packrat.brigadier.CommandTrackedInput;
import com.mcfjit.frontend.packrat.core.Atom;
import com.mcfjit.frontend.packrat.core.Dictionary;
import com.mcfjit.frontend.packrat.core.Grammar;
import com.mcfjit.frontend.packrat.core.NamedRule;
import com.mcfjit.frontend.packrat.core.ParseState;
import com.mcfjit.frontend.packrat.core.Rule;
import com.mcfjit.frontend.packrat.core.StringTerms;
import com.mcfjit.frontend.packrat.core.Term;
import com.mcfjit.frontend.packrat.core.TrackedInput;
import com.mcfjit.ir.analysis.EffectSummary;
import com.mcfjit.ir.analysis.EntityEffect;
import com.mcfjit.ir.analysis.ScoreEffect;
import com.mcfjit.ir.analysis.StorageEffect;
import com.mcfjit.ir.model.DoubleRange;
import com.mcfjit.ir.model.EntityFieldId;
import com.mcfjit.ir.model.NbtValue;
import com.mcfjit.ir.model.ScoreRange;
import com.mcfjit.ir.model.SelectorPlan;
import com.mcfjit.ir.model.StateLoc;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.Predicate;

/**
 * Hybrid, pure-functional Packrat grammar for Minecraft entity selectors mirroring Mojang's
 * {@code EntitySelectorParser} with zero {@code net.minecraft.*} imports:
 * <ul>
 *   <li><b>Shell</b>: {@code @(p|r|a|e|s|n)} + optional {@code [} comma-separated {@link #SELECTOR_OPTION}s
 *       (with optional trailing comma and whitespace) {@code ]}, plus plain player name / UUID
 *       targets ({@link ParsedSelector.PlayerOrUuid}) for uniform {@code EntityArgument} handling.</li>
 *   <li><b>9 Hot Options parsed natively in Packrat</b>: {@code type}, {@code tag}, {@code distance},
 *       {@code limit}, {@code sort}, {@code name}, {@code nbt} (reusing {@link SnbtPackratGrammar}),
 *       {@code scores} (reusing {@link ScalarPackratGrammars#scoreRange}), and spatial
 *       {@code x}/{@code y}/{@code z}/{@code dx}/{@code dy}/{@code dz}. Every {@link #SELECTOR_OPTION}
 *       is an independently memoized {@link NamedRule}, so edits inside {@code @e[nbt={40 keys}, tag=$(t)]}
 *       reuse 100% of the untouched {@code nbt={40 keys}} clause in O(1)!</li>
 *   <li><b>Cold / Modded Options ({@link OpaqueSelectorOptionRule})</b>: any non-hot option
 *       ({@code advancements}, {@code predicate}, {@code gamemode}, {@code team}, {@code level},
 *       {@code x_rotation}, {@code y_rotation}, or ANY third-party modded {@code EntitySelectorOptions}
 *       option) delegates to a pluggable {@link SelectorOptionFallback} SPI.</li>
 * </ul>
 */
public final class EntitySelectorPackratGrammar {

    /**
     * Pluggable SPI delegating cold/modded selector option values (immediately after {@code key = })
     * to Mojang's {@code EntitySelectorOptions} (in {@code :fabric} / {@code mc26/:fabric}) or a
     * generic balanced-token reader in headless core tests.
     */
    @FunctionalInterface
    public interface SelectorOptionFallback<S extends TrackedInput> {
        /**
         * Parses one cold/modded option value starting at {@code input.cursor()}.
         * Must return a non-null result (e.g. raw slice or parsed marker) with {@code input}
         * positioned immediately after the value on success, or restore {@code input}'s cursor
         * and return {@code null} on failure.
         */
        Object parseOptionValue(S input, String optionName, Object source);
    }

    /** Set of hot option names handled natively by Packrat (never delegated to {@link OpaqueSelectorOptionRule}). */
    public static final Set<String> HOT_OPTION_NAMES = Set.of(
            "type", "tag", "distance", "limit", "sort", "name", "nbt", "scores",
            "x", "y", "z", "dx", "dy", "dz"
    );

    // ---- Grammar Atoms ----

    public static final Atom<ParsedSelector> ENTITY_SELECTOR = Atom.of("selector:entity_selector");
    public static final Atom<ParsedSelector.AtSelector> SELECTOR_AT = Atom.of("selector:at");
    public static final Atom<ParsedSelector.PlayerOrUuid> SELECTOR_PLAYER_OR_UUID = Atom.of("selector:player_or_uuid");
    public static final Atom<Character> SELECTOR_KIND = Atom.of("selector:kind");
    public static final Atom<List<SelectorOption>> SELECTOR_OPTIONS_BLOCK = Atom.of("selector:options_block");
    public static final Atom<List<SelectorOption>> SELECTOR_OPTIONS = Atom.of("selector:options");
    public static final Atom<SelectorOption> SELECTOR_OPTION = Atom.of("selector:option");

    public static final Atom<SelectorOption> OPT_TYPE = Atom.of("selector:opt_type");
    public static final Atom<SelectorOption> OPT_TAG = Atom.of("selector:opt_tag");
    public static final Atom<SelectorOption> OPT_DISTANCE = Atom.of("selector:opt_distance");
    public static final Atom<SelectorOption> OPT_LIMIT = Atom.of("selector:opt_limit");
    public static final Atom<SelectorOption> OPT_SORT = Atom.of("selector:opt_sort");
    public static final Atom<SelectorOption> OPT_NAME = Atom.of("selector:opt_name");
    public static final Atom<SelectorOption> OPT_NBT = Atom.of("selector:opt_nbt");
    public static final Atom<SelectorOption> OPT_SCORES = Atom.of("selector:opt_scores");
    public static final Atom<SelectorOption> OPT_COORD = Atom.of("selector:opt_coord");
    public static final Atom<SelectorOption> OPT_OPAQUE = Atom.of("selector:opt_opaque");

    public static final Atom<Boolean> OPT_NEGATED = Atom.of("selector:opt_negated");
    public static final Atom<String> SELECTOR_TAG_VALUE = Atom.of("selector:tag_value");
    public static final Atom<Integer> SELECTOR_POSITIVE_INT = Atom.of("selector:positive_int");
    public static final Atom<String> SELECTOR_SORT_KIND = Atom.of("selector:sort_kind");
    public static final Atom<ParsedName> SELECTOR_NAME_VALUE = Atom.of("selector:name_value");
    public static final Atom<String> SELECTOR_NAME_QUOTED = Atom.of("selector:name_quoted");
    public static final Atom<String> SELECTOR_NAME_UNQUOTED = Atom.of("selector:name_unquoted");
    public static final Atom<Double> SELECTOR_DOUBLE = Atom.of("selector:double");
    public static final Atom<String> SELECTOR_COORD_KEY = Atom.of("selector:coord_key");
    public static final Atom<ScoreEntry> OPT_SCORE_ENTRY = Atom.of("selector:score_entry");
    public static final Atom<List<ScoreEntry>> OPT_SCORE_ENTRIES = Atom.of("selector:score_entries");
    public static final Atom<String> SCORE_OBJECTIVE = Atom.of("selector:score_objective");

    private static final Atom<ParsedSelector> TOP_SELECTOR = Atom.of("selector:top");

    private static final char[] AT_FIRST = {'@'};
    private static final char[] BANG_FIRST = {'!'};
    private static final char[] POS_INT_FIRST = {'0', '1', '2', '3', '4', '5', '6', '7', '8', '9', '+'};
    private static final char[] DOUBLE_FIRST = {'-', '.', '0', '1', '2', '3', '4', '5', '6', '7', '8', '9'};

    private EntitySelectorPackratGrammar() {
    }

    // ---- Immutable AST Types ----

    /** Parsed {@code name=} value carrying whether it was quoted in source syntax. */
    public record ParsedName(String name, boolean quoted) {
        public ParsedName {
            Objects.requireNonNull(name, "name");
        }
    }

    /** One {@code objective = range} entry inside {@code scores={...}}. */
    public record ScoreEntry(String objective, ScoreRange range) {
        public ScoreEntry {
            Objects.requireNonNull(objective, "objective");
            Objects.requireNonNull(range, "range");
        }
    }

    /** Sealed AST of a parsed selector (either {@code @<kind>[...]} or plain player name / UUID). */
    public sealed interface ParsedSelector permits ParsedSelector.AtSelector, ParsedSelector.PlayerOrUuid {

        String format();

        SelectorPlan toSelectorPlan();

        StaticSelectorHints toStaticHints();

        record AtSelector(char kind, List<SelectorOption> options) implements ParsedSelector {
            public AtSelector {
                if (kind != 'p' && kind != 'r' && kind != 'a' && kind != 'e' && kind != 's' && kind != 'n') {
                    throw new IllegalArgumentException("Invalid selector kind @" + kind);
                }
                options = List.copyOf(Objects.requireNonNull(options, "options"));
            }

            @Override
            public String format() {
                if (options.isEmpty()) {
                    return "@" + kind;
                }
                StringBuilder sb = new StringBuilder(32).append('@').append(kind).append('[');
                for (int i = 0; i < options.size(); i++) {
                    if (i > 0) sb.append(',');
                    sb.append(options.get(i).format());
                }
                return sb.append(']').toString();
            }

            @Override
            public SelectorPlan toSelectorPlan() {
                return SelectorPlan.parse(format());
            }

            @Override
            public StaticSelectorHints toStaticHints() {
                String positiveType = null;
                List<String> posTags = new ArrayList<>();
                boolean hasLimit = false;
                Integer staticLimit = null;
                String sortKind = switch (kind) {
                    case 'p', 'n' -> "nearest";
                    case 'r' -> "random";
                    default -> null;
                };
                boolean hasNbt = false;
                boolean hasScores = false;
                boolean hasPredOrCold = false;
                boolean hasOriginOverride = false;
                boolean hasAnyFilter = false;
                boolean readsPos = (kind == 'p' || kind == 'n');
                boolean readsRot = false;
                boolean readsTags = false;

                for (SelectorOption opt : options) {
                    hasAnyFilter = true;
                    switch (opt) {
                        case SelectorOption.TypeOpt t -> {
                            if (!t.negated() && !t.type().isTag() && positiveType == null) {
                                positiveType = t.type().id().toString();
                            }
                        }
                        case SelectorOption.TagOpt t -> {
                            readsTags = true;
                            if (!t.negated() && !t.tag().isEmpty()) {
                                posTags.add(t.tag());
                            }
                        }
                        case SelectorOption.DistanceOpt ignored -> readsPos = true;
                        case SelectorOption.LimitOpt l -> {
                            hasLimit = true;
                            staticLimit = l.limit();
                        }
                        case SelectorOption.SortOpt s -> {
                            sortKind = s.sort();
                            if ("nearest".equals(sortKind) || "furthest".equals(sortKind)) {
                                readsPos = true;
                            }
                        }
                        case SelectorOption.NameOpt ignored -> {
                        }
                        case SelectorOption.NbtOpt ignored -> {
                            hasNbt = true;
                            readsTags = true;
                        }
                        case SelectorOption.ScoresOpt ignored -> hasScores = true;
                        case SelectorOption.CoordOpt c -> {
                            readsPos = true;
                            if ("x".equals(c.axis()) || "y".equals(c.axis()) || "z".equals(c.axis())) {
                                hasOriginOverride = true;
                            }
                        }
                        case SelectorOption.OpaqueOpt o -> {
                            hasPredOrCold = true;
                            if ("x_rotation".equals(o.name()) || "y_rotation".equals(o.name())) {
                                readsRot = true;
                            }
                        }
                    }
                }
                if (positiveType == null && (kind == 'a' || kind == 'p' || kind == 'r')) {
                    positiveType = "minecraft:player";
                }
                return new StaticSelectorHints(
                        kind,
                        positiveType,
                        posTags,
                        kind == 's' && !hasAnyFilter,
                        hasLimit,
                        staticLimit,
                        sortKind,
                        hasNbt,
                        hasScores,
                        hasPredOrCold,
                        false,
                        hasOriginOverride,
                        readsPos,
                        readsRot,
                        readsTags
                );
            }
        }

        record PlayerOrUuid(String raw, boolean quoted, boolean isUuid) implements ParsedSelector {
            public PlayerOrUuid {
                Objects.requireNonNull(raw, "raw");
            }

            @Override
            public String format() {
                return raw;
            }

            @Override
            public SelectorPlan toSelectorPlan() {
                return SelectorPlan.parse(raw);
            }

            @Override
            public StaticSelectorHints toStaticHints() {
                return new StaticSelectorHints(
                        '\0',
                        isUuid ? null : "minecraft:player",
                        List.of(),
                        false,
                        true,
                        1,
                        null,
                        false,
                        false,
                        false,
                        false,
                        false,
                        false,
                        false,
                        false
                );
            }
        }
    }

    /** Sealed AST of selector options inside {@code @[...]}. */
    public sealed interface SelectorOption permits
            SelectorOption.TypeOpt,
            SelectorOption.TagOpt,
            SelectorOption.DistanceOpt,
            SelectorOption.LimitOpt,
            SelectorOption.SortOpt,
            SelectorOption.NameOpt,
            SelectorOption.NbtOpt,
            SelectorOption.ScoresOpt,
            SelectorOption.CoordOpt,
            SelectorOption.OpaqueOpt {

        String format();

        record TypeOpt(ScalarPackratGrammars.ParsedResourceId type, boolean negated) implements SelectorOption {
            public TypeOpt { Objects.requireNonNull(type, "type"); }
            @Override public String format() { return "type=" + (negated ? "!" : "") + type.formatted(); }
        }

        record TagOpt(String tag, boolean negated) implements SelectorOption {
            public TagOpt { Objects.requireNonNull(tag, "tag"); }
            @Override public String format() { return "tag=" + (negated ? "!" : "") + tag; }
        }

        record DistanceOpt(DoubleRange range) implements SelectorOption {
            public DistanceOpt { Objects.requireNonNull(range, "range"); }
            @Override public String format() {
                if (range.min() != null && range.max() != null && range.min().equals(range.max())) {
                    return "distance=" + range.min();
                }
                String lo = range.min() != null ? Double.toString(range.min()) : "";
                String hi = range.max() != null ? Double.toString(range.max()) : "";
                return "distance=" + lo + ".." + hi;
            }
        }

        record LimitOpt(int limit) implements SelectorOption {
            @Override public String format() { return "limit=" + limit; }
        }

        record SortOpt(String sort) implements SelectorOption {
            public SortOpt { Objects.requireNonNull(sort, "sort"); }
            @Override public String format() { return "sort=" + sort; }
        }

        record NameOpt(ParsedName name, boolean negated) implements SelectorOption {
            public NameOpt { Objects.requireNonNull(name, "name"); }
            @Override public String format() {
                String body = name.quoted() ? quoteString(name.name()) : name.name();
                return "name=" + (negated ? "!" : "") + body;
            }
        }

        record NbtOpt(NbtValue.NbtCompound compound, boolean negated) implements SelectorOption {
            public NbtOpt { Objects.requireNonNull(compound, "compound"); }
            @Override public String format() { return "nbt=" + (negated ? "!" : "") + compound.toSnbt(); }
        }

        record ScoresOpt(List<ScoreEntry> entries) implements SelectorOption {
            public ScoresOpt { entries = List.copyOf(Objects.requireNonNull(entries, "entries")); }
            @Override public String format() {
                StringBuilder sb = new StringBuilder("scores={");
                for (int i = 0; i < entries.size(); i++) {
                    if (i > 0) sb.append(',');
                    sb.append(entries.get(i).objective()).append('=').append(entries.get(i).range());
                }
                return sb.append('}').toString();
            }
        }

        record CoordOpt(String axis, double value) implements SelectorOption {
            public CoordOpt { Objects.requireNonNull(axis, "axis"); }
            @Override public String format() { return axis + "=" + value; }
        }

        record OpaqueOpt(String name, String rawValue, Object parsedMarker) implements SelectorOption {
            public OpaqueOpt {
                Objects.requireNonNull(name, "name");
                Objects.requireNonNull(rawValue, "rawValue");
            }
            @Override public String format() { return name + "=" + rawValue; }
        }
    }

    /**
     * Compile-time static selector hints derived from any partially-static {@code DynamicSelectorSlot}
     * (or static {@link ParsedSelector}), powering BOTH:
     * <ul>
     *   <li>Sound <b>IR Filter Pushdown</b> eligibility ({@link #filterPushdownEligible()})</li>
     *   <li>Refined {@link EffectSummary} derivation in {@code OperandEffectDeriver}
     *       ({@link #toRefinedReadEffect()})</li>
     * </ul>
     */
    public record StaticSelectorHints(
            char selectorKind,
            String staticPositiveType,
            List<String> staticTags,
            boolean isSelfOnly,
            boolean hasLimit,
            Integer staticLimit,
            String sortKind,
            boolean hasNbt,
            boolean hasScores,
            boolean hasPredicateOrColdOption,
            boolean hasDynamicOnlyPureFilters,
            boolean hasStaticOriginOverride,
            boolean readsPosition,
            boolean readsRotation,
            boolean readsTags
    ) {
        public StaticSelectorHints {
            staticTags = List.copyOf(Objects.requireNonNull(staticTags, "staticTags"));
        }

        /**
         * Sound IR Filter Pushdown eligibility: true iff pushing dynamic post-filters inside a
         * {@code ForEachEntity(staticBasePlan)} loop CANNOT change selected entity set, count,
         * iteration order, or RNG consumption!
         */
        public boolean filterPushdownEligible() {
            return !hasLimit
                    && !"random".equals(sortKind)
                    && !hasPredicateOrColdOption
                    && selectorKind != 'p'
                    && selectorKind != 'r'
                    && selectorKind != 'n'
                    && selectorKind != '\0';
        }

        /** True iff this selector is statically guaranteed to resolve to at most 1 entity. */
        public boolean isGuaranteedSingle() {
            return selectorKind == 's'
                    || selectorKind == 'p'
                    || selectorKind == 'r'
                    || selectorKind == 'n'
                    || selectorKind == '\0'
                    || (staticLimit != null && staticLimit == 1);
        }

        /** Canonical 64-bit entity type mask ({@code -1L} if type is dynamic/wildcard). */
        public long entityTypeMask() {
            if (staticPositiveType != null && !staticPositiveType.startsWith("#")) {
                return SelectorPlan.typeBit(staticPositiveType);
            }
            if (selectorKind == 'a' || selectorKind == 'p') {
                return SelectorPlan.typeBit("minecraft:player");
            }
            return -1L;
        }

        /** True iff this selector is statically guaranteed NOT to match a {@code minecraft:player}. */
        public boolean isGuaranteedNonPlayer() {
            return staticPositiveType != null
                    && !staticPositiveType.startsWith("#")
                    && !"minecraft:player".equals(SelectorPlan.normalizeEntityType(staticPositiveType));
        }

        /**
         * Derives a tight, sound read {@link EffectSummary} using static hints instead of
         * unconditionally falling back to {@code DYNAMIC_SELECTOR_READ_EFFECT}!
         */
        public EffectSummary toRefinedReadEffect() {
            int ctxRead = 0;
            if (selectorKind == 's') {
                ctxRead |= StateLoc.CTX_EXECUTOR_MASK;
            }
            if (readsPosition || "nearest".equals(sortKind) || "furthest".equals(sortKind)
                    || selectorKind == 'p' || selectorKind == 'n') {
                ctxRead |= StateLoc.CTX_POS_MASK | StateLoc.CTX_DIM_MASK;
            } else if (!isSelfOnly) {
                ctxRead |= StateLoc.CTX_DIM_MASK;
            }
            if (readsRotation || hasPredicateOrColdOption) {
                ctxRead |= StateLoc.CTX_ROT_MASK | StateLoc.CTX_ANCHOR_MASK | StateLoc.CTX_EXECUTOR_MASK;
            }

            long typeMask = entityTypeMask();
            long fields = readsPosition ? EntityFieldId.ALL_POS_MASK : 0L;
            if (readsRotation) fields |= EntityFieldId.ALL_ROT_MASK;
            if (hasNbt || hasPredicateOrColdOption) fields = -1L;

            Set<String> tagSet = staticTags.isEmpty() ? Set.of() : new LinkedHashSet<>(staticTags);
            boolean readsAllTags = readsTags || hasNbt || hasPredicateOrColdOption;
            boolean nonSelf = !isSelfOnly;
            EntityEffect ee = EntityEffect.readSelector(typeMask, tagSet, readsAllTags, fields, nonSelf);

            ScoreEffect se = (hasScores || hasPredicateOrColdOption) ? ScoreEffect.READ_ALL : ScoreEffect.NONE;
            StorageEffect ste = hasPredicateOrColdOption ? StorageEffect.READ_ALL : StorageEffect.NONE;
            boolean readsBlocks = hasPredicateOrColdOption;
            boolean readsWorldGlobals = hasPredicateOrColdOption;
            boolean usesRng = hasPredicateOrColdOption || "random".equals(sortKind) || selectorKind == 'r';
            boolean readsBossbar = hasPredicateOrColdOption;

            return new EffectSummary(
                    ctxRead, 0, se, ste, ee,
                    readsBlocks, false, false, false,
                    readsWorldGlobals, false, usesRng,
                    readsBossbar, false, false);
        }
    }

    /** Handles to all installed entity-selector rules in a {@link Dictionary}. */
    public record EntitySelectorRules<S extends TrackedInput>(
            NamedRule<S, ParsedSelector> selectorRule,
            NamedRule<S, ParsedSelector.AtSelector> atSelectorRule,
            NamedRule<S, ParsedSelector.PlayerOrUuid> playerOrUuidRule,
            NamedRule<S, Character> selectorKindRule,
            NamedRule<S, List<SelectorOption>> optionsBlockRule,
            NamedRule<S, SelectorOption> optionRule,
            NamedRule<S, SelectorOption> opaqueOptionRule
    ) {
    }

    /**
     * Rule parsing cold and third-party modded selector options (everything outside
     * {@link #HOT_OPTION_NAMES}) by delegating to {@link SelectorOptionFallback} with exact
     * {@code TrackedInput} cursor/examination tracking.
     */
    public static final class OpaqueSelectorOptionRule<S extends TrackedInput> implements Rule<S, SelectorOption> {

        private final SelectorOptionFallback<S> fallback;

        public OpaqueSelectorOptionRule(SelectorOptionFallback<S> fallback) {
            this.fallback = Objects.requireNonNull(fallback, "fallback");
        }

        public SelectorOptionFallback<S> fallback() {
            return fallback;
        }

        @Override
        public SelectorOption parse(ParseState<S> state) {
            S input = state.input();
            int start = input.cursor();
            int keyStart = start;
            while (input.canRead() && GrammarSupport.isUnquotedChar(input.peek())) {
                input.skip();
            }
            int keyEnd = input.cursor();
            if (keyEnd == keyStart) {
                return null;
            }
            String optionName = input.substring(keyStart, keyEnd);
            // Hot options are NEVER delegated here (prevents malformed hot values from silently passing)
            if (HOT_OPTION_NAMES.contains(optionName)) {
                input.setCursor(start);
                return null;
            }
            skipWs(input);
            if (!input.canRead() || input.peek() != '=') {
                input.setCursor(start);
                return null;
            }
            input.skip();
            skipWs(input);
            int valStart = input.cursor();
            Object source = (input instanceof CommandTrackedInput<?> cti) ? cti.source() : null;
            Object parsed = fallback.parseOptionValue(input, optionName, source);
            if (parsed == null) {
                input.setCursor(start);
                return null;
            }
            int valEnd = input.cursor();
            String rawVal = input.substring(valStart, valEnd);
            return new SelectorOption.OpaqueOpt(optionName, rawVal, parsed);
        }
    }

    /**
     * Headless default {@link SelectorOptionFallback} reading a balanced selector option value
     * up to top-level {@code ','} or {@code ']'} (supporting nested {@code {...}}, {@code [...]},
     * and quoted strings with escapes). Used in Minecraft-free unit tests.
     */
    public static <S extends TrackedInput> SelectorOptionFallback<S> defaultBalancedOptionFallback() {
        return (input, optionName, source) -> readBalancedOptionValue(input);
    }

    /** Installs all entity-selector Packrat rules using the default headless balanced-token fallback. */
    public static <S extends TrackedInput> EntitySelectorRules<S> install(Dictionary<S> dict) {
        return install(dict, defaultBalancedOptionFallback(), s -> true);
    }

    /** Installs all entity-selector Packrat rules using a custom {@link SelectorOptionFallback}. */
    public static <S extends TrackedInput> EntitySelectorRules<S> install(
            Dictionary<S> dict,
            SelectorOptionFallback<S> optionFallback
    ) {
        return install(dict, optionFallback, s -> true);
    }

    /**
     * Installs (idempotently) all entity-selector Packrat rules into {@code dict}, reusing
     * {@link SnbtPackratGrammar#install(Dictionary)} for {@code nbt} and quoted {@code name},
     * and {@link ScalarPackratGrammars} for {@code type}, {@code distance}, and {@code scores}.
     *
     * @param optionFallback cold/modded option value reader ({@code EntitySelectorOptions.get} in MC)
     * @param allowSelectors permission predicate checked on {@code @} selectors (default {@code s -> true})
     */
    public static <S extends TrackedInput> EntitySelectorRules<S> install(
            Dictionary<S> dict,
            SelectorOptionFallback<S> optionFallback,
            Predicate<S> allowSelectors
    ) {
        Objects.requireNonNull(dict, "dict");
        Objects.requireNonNull(optionFallback, "optionFallback");
        Objects.requireNonNull(allowSelectors, "allowSelectors");

        if (GrammarSupport.isBound(dict, ENTITY_SELECTOR)) {
            return new EntitySelectorRules<>(
                    dict.getOrThrow(ENTITY_SELECTOR),
                    dict.getOrThrow(SELECTOR_AT),
                    dict.getOrThrow(SELECTOR_PLAYER_OR_UUID),
                    dict.getOrThrow(SELECTOR_KIND),
                    dict.getOrThrow(SELECTOR_OPTIONS_BLOCK),
                    dict.getOrThrow(SELECTOR_OPTION),
                    dict.getOrThrow(OPT_OPAQUE)
            );
        }

        SnbtPackratGrammar.SnbtRules<S> snbt = SnbtPackratGrammar.install(dict);
        NamedRule<S, ScalarPackratGrammars.ParsedResourceId> typeResRule = ScalarPackratGrammars.resourceId(dict, true);
        NamedRule<S, DoubleRange> distRangeRule = ScalarPackratGrammars.doubleRange(dict);
        NamedRule<S, ScoreRange> scoreRangeRule = ScalarPackratGrammars.scoreRange(dict);

        Term<S> ws = StringTerms.whitespace();
        Term<S> commaSep = Term.sequence(ws, StringTerms.character(','), ws);
        Term<S> eqSep = Term.sequence(ws, StringTerms.character('='), Term.cut(), ws);

        NamedRule<S, Boolean> negatedRule = dict.put(
                OPT_NEGATED,
                Rule.startingWith(BANG_FIRST, false, state -> {
                    S input = state.input();
                    if (input.canRead() && input.peek() == '!') {
                        input.skip();
                        return Boolean.TRUE;
                    }
                    return null;
                })
        );

        NamedRule<S, String> tagValueRule = dict.put(
                SELECTOR_TAG_VALUE,
                state -> readUnquotedOptionWordAllowEmpty(state.input())
        );

        NamedRule<S, Integer> posIntRule = dict.put(
                SELECTOR_POSITIVE_INT,
                Rule.startingWith(POS_INT_FIRST, false, state -> readPositiveInt(state.input()))
        );

        NamedRule<S, String> sortKindRule = dict.put(
                SELECTOR_SORT_KIND,
                state -> readSortKind(state.input())
        );

        NamedRule<S, String> nameUnquotedRule = dict.put(
                SELECTOR_NAME_UNQUOTED,
                state -> readUnquotedOptionWordAllowEmpty(state.input())
        );

        NamedRule<S, ParsedName> nameValueRule = dict.put(
                SELECTOR_NAME_VALUE,
                Term.alternative(
                        Term.named(snbt.quotedStringRule(), SELECTOR_NAME_QUOTED),
                        Term.named(nameUnquotedRule, SELECTOR_NAME_UNQUOTED)
                ),
                scope -> {
                    String q = scope.get(SELECTOR_NAME_QUOTED);
                    if (q != null) return new ParsedName(q, true);
                    String u = scope.get(SELECTOR_NAME_UNQUOTED);
                    return u != null ? new ParsedName(u, false) : null;
                }
        );

        NamedRule<S, Double> coordDoubleRule = dict.put(
                SELECTOR_DOUBLE,
                Rule.startingWith(DOUBLE_FIRST, false, state -> readFiniteSelectorDouble(state.input()))
        );

        NamedRule<S, String> scoreObjRule = dict.put(
                SCORE_OBJECTIVE,
                StringTerms.charsWhile(GrammarSupport::isUnquotedChar, 1)
        );

        NamedRule<S, ScoreEntry> scoreEntryRule = dict.put(
                OPT_SCORE_ENTRY,
                Term.sequence(
                        Term.named(scoreObjRule, SCORE_OBJECTIVE),
                        ws,
                        StringTerms.character('='),
                        Term.cut(),
                        ws,
                        Term.named(scoreRangeRule, ScalarPackratGrammars.SCORE_RANGE)
                ),
                scope -> {
                    String obj = scope.get(SCORE_OBJECTIVE);
                    ScoreRange rng = scope.get(ScalarPackratGrammars.SCORE_RANGE);
                    return (obj != null && rng != null) ? new ScoreEntry(obj, rng) : null;
                }
        );

        // ---- 9 Hot Options (Each independently memoized) ----

        NamedRule<S, SelectorOption> optTypeRule = dict.put(
                OPT_TYPE,
                Term.sequence(
                        StringTerms.literal("type"),
                        eqSep,
                        Term.optional(Term.sequence(Term.named(negatedRule, OPT_NEGATED), ws)),
                        Term.named(typeResRule, ScalarPackratGrammars.RESOURCE_OR_TAG)
                ),
                scope -> {
                    ScalarPackratGrammars.ParsedResourceId res = scope.get(ScalarPackratGrammars.RESOURCE_OR_TAG);
                    if (res == null) return null;
                    boolean neg = Boolean.TRUE.equals(scope.get(OPT_NEGATED));
                    return new SelectorOption.TypeOpt(res, neg);
                }
        );

        NamedRule<S, SelectorOption> optTagRule = dict.put(
                OPT_TAG,
                Term.sequence(
                        StringTerms.literal("tag"),
                        eqSep,
                        Term.optional(Term.sequence(Term.named(negatedRule, OPT_NEGATED), ws)),
                        Term.named(tagValueRule, SELECTOR_TAG_VALUE)
                ),
                scope -> {
                    String tag = scope.get(SELECTOR_TAG_VALUE);
                    if (tag == null) return null;
                    boolean neg = Boolean.TRUE.equals(scope.get(OPT_NEGATED));
                    return new SelectorOption.TagOpt(tag, neg);
                }
        );

        NamedRule<S, SelectorOption> optDistanceRule = dict.put(
                OPT_DISTANCE,
                Term.sequence(
                        StringTerms.literal("distance"),
                        eqSep,
                        Term.named(distRangeRule, ScalarPackratGrammars.DOUBLE_RANGE)
                ),
                scope -> {
                    DoubleRange dr = scope.get(ScalarPackratGrammars.DOUBLE_RANGE);
                    if (dr == null) return null;
                    if ((dr.min() != null && dr.min() < 0.0) || (dr.max() != null && dr.max() < 0.0)) {
                        return null;
                    }
                    return new SelectorOption.DistanceOpt(dr);
                }
        );

        NamedRule<S, SelectorOption> optLimitRule = dict.put(
                OPT_LIMIT,
                Term.sequence(
                        StringTerms.literal("limit"),
                        eqSep,
                        Term.named(posIntRule, SELECTOR_POSITIVE_INT)
                ),
                scope -> {
                    Integer lim = scope.get(SELECTOR_POSITIVE_INT);
                    return (lim != null && lim >= 1) ? new SelectorOption.LimitOpt(lim) : null;
                }
        );

        NamedRule<S, SelectorOption> optSortRule = dict.put(
                OPT_SORT,
                Term.sequence(
                        StringTerms.literal("sort"),
                        eqSep,
                        Term.named(sortKindRule, SELECTOR_SORT_KIND)
                ),
                scope -> {
                    String sk = scope.get(SELECTOR_SORT_KIND);
                    return sk != null ? new SelectorOption.SortOpt(sk) : null;
                }
        );

        NamedRule<S, SelectorOption> optNameRule = dict.put(
                OPT_NAME,
                Term.sequence(
                        StringTerms.literal("name"),
                        eqSep,
                        Term.optional(Term.sequence(Term.named(negatedRule, OPT_NEGATED), ws)),
                        Term.named(nameValueRule, SELECTOR_NAME_VALUE)
                ),
                scope -> {
                    ParsedName pn = scope.get(SELECTOR_NAME_VALUE);
                    if (pn == null) return null;
                    boolean neg = Boolean.TRUE.equals(scope.get(OPT_NEGATED));
                    return new SelectorOption.NameOpt(pn, neg);
                }
        );

        NamedRule<S, SelectorOption> optNbtRule = dict.put(
                OPT_NBT,
                Term.sequence(
                        StringTerms.literal("nbt"),
                        eqSep,
                        Term.optional(Term.sequence(Term.named(negatedRule, OPT_NEGATED), ws)),
                        Term.named(snbt.compoundRule(), SnbtPackratGrammar.SNBT_COMPOUND)
                ),
                scope -> {
                    NbtValue.NbtCompound cmp = scope.get(SnbtPackratGrammar.SNBT_COMPOUND);
                    if (cmp == null) return null;
                    boolean neg = Boolean.TRUE.equals(scope.get(OPT_NEGATED));
                    return new SelectorOption.NbtOpt(cmp, neg);
                }
        );

        NamedRule<S, SelectorOption> optScoresRule = dict.put(
                OPT_SCORES,
                Term.sequence(
                        StringTerms.literal("scores"),
                        eqSep,
                        StringTerms.character('{'),
                        ws,
                        Term.repeatedWithSeparator(scoreEntryRule, OPT_SCORE_ENTRIES, commaSep, 0, true),
                        ws,
                        StringTerms.character('}')
                ),
                scope -> new SelectorOption.ScoresOpt(scope.getOrThrow(OPT_SCORE_ENTRIES))
        );

        NamedRule<S, SelectorOption> optCoordRule = dict.put(
                OPT_COORD,
                Term.sequence(
                        Term.alternative(
                                Term.sequence(StringTerms.literal("dx"), Term.marker(SELECTOR_COORD_KEY, "dx")),
                                Term.sequence(StringTerms.literal("dy"), Term.marker(SELECTOR_COORD_KEY, "dy")),
                                Term.sequence(StringTerms.literal("dz"), Term.marker(SELECTOR_COORD_KEY, "dz")),
                                Term.sequence(StringTerms.character('x'), Term.marker(SELECTOR_COORD_KEY, "x")),
                                Term.sequence(StringTerms.character('y'), Term.marker(SELECTOR_COORD_KEY, "y")),
                                Term.sequence(StringTerms.character('z'), Term.marker(SELECTOR_COORD_KEY, "z"))
                        ),
                        eqSep,
                        Term.named(coordDoubleRule, SELECTOR_DOUBLE)
                ),
                scope -> {
                    String axis = scope.get(SELECTOR_COORD_KEY);
                    Double val = scope.get(SELECTOR_DOUBLE);
                    return (axis != null && val != null) ? new SelectorOption.CoordOpt(axis, val) : null;
                }
        );

        NamedRule<S, SelectorOption> optOpaqueRule = dict.put(
                OPT_OPAQUE,
                new OpaqueSelectorOptionRule<>(optionFallback)
        );

        NamedRule<S, SelectorOption> optionRule = dict.put(
                SELECTOR_OPTION,
                Term.alternative(
                        Term.named(optTypeRule, SELECTOR_OPTION),
                        Term.named(optTagRule, SELECTOR_OPTION),
                        Term.named(optDistanceRule, SELECTOR_OPTION),
                        Term.named(optLimitRule, SELECTOR_OPTION),
                        Term.named(optSortRule, SELECTOR_OPTION),
                        Term.named(optNameRule, SELECTOR_OPTION),
                        Term.named(optNbtRule, SELECTOR_OPTION),
                        Term.named(optScoresRule, SELECTOR_OPTION),
                        Term.named(optCoordRule, SELECTOR_OPTION),
                        Term.named(optOpaqueRule, SELECTOR_OPTION)
                ),
                scope -> scope.get(SELECTOR_OPTION)
        );

        // ---- Selector Shell ----

        NamedRule<S, Character> kindRule = dict.put(
                SELECTOR_KIND,
                Rule.startingWith(AT_FIRST, false, state -> {
                    S input = state.input();
                    if (!allowSelectors.test(input)) {
                        return null;
                    }
                    int start = input.cursor();
                    if (!input.canRead(2) || input.peek() != '@') {
                        return null;
                    }
                    char kind = input.peek(1);
                    if (kind != 'p' && kind != 'r' && kind != 'a' && kind != 'e' && kind != 's' && kind != 'n') {
                        return null;
                    }
                    input.skip();
                    input.skip();
                    // Next char must be '[', EOF, or whitespace (reject `@entity`, `@e_foo`, etc.)
                    if (input.canRead()) {
                        char next = input.peek();
                        if (next != '[' && next != ' ') {
                            input.setCursor(start);
                            return null;
                        }
                    }
                    return kind;
                })
        );

        NamedRule<S, List<SelectorOption>> optionsBlockRule = dict.put(
                SELECTOR_OPTIONS_BLOCK,
                Term.sequence(
                        StringTerms.character('['),
                        Term.cut(),
                        ws,
                        Term.repeatedWithSeparator(optionRule, SELECTOR_OPTIONS, commaSep, 0, true),
                        ws,
                        StringTerms.character(']')
                ),
                scope -> scope.getOrThrow(SELECTOR_OPTIONS)
        );

        NamedRule<S, ParsedSelector.AtSelector> atSelectorRule = dict.put(
                SELECTOR_AT,
                Term.sequence(
                        Term.named(kindRule, SELECTOR_KIND),
                        Term.optional(Term.named(optionsBlockRule, SELECTOR_OPTIONS_BLOCK))
                ),
                scope -> {
                    Character k = scope.get(SELECTOR_KIND);
                    if (k == null) return null;
                    List<SelectorOption> opts = scope.get(SELECTOR_OPTIONS_BLOCK);
                    return new ParsedSelector.AtSelector(k, opts != null ? opts : List.of());
                }
        );

        // Plain player name / UUID branch (procedural Rule -> FirstCharSpaceAnalyzer conservatively returns ALWAYS_POSSIBLE)
        NamedRule<S, ParsedSelector.PlayerOrUuid> playerOrUuidRule = dict.put(
                SELECTOR_PLAYER_OR_UUID,
                state -> readPlayerNameOrUuid(state.input())
        );

        NamedRule<S, ParsedSelector> selectorRule = dict.put(
                ENTITY_SELECTOR,
                Term.alternative(
                        Term.named(atSelectorRule, SELECTOR_AT),
                        Term.named(playerOrUuidRule, SELECTOR_PLAYER_OR_UUID)
                ),
                scope -> {
                    ParsedSelector.AtSelector at = scope.get(SELECTOR_AT);
                    if (at != null) return at;
                    return scope.get(SELECTOR_PLAYER_OR_UUID);
                }
        );

        return new EntitySelectorRules<>(
                selectorRule,
                atSelectorRule,
                playerOrUuidRule,
                kindRule,
                optionsBlockRule,
                optionRule,
                optOpaqueRule
        );
    }

    /** Creates a standalone full-input grammar for an entity selector using the default fallback. */
    public static <S extends TrackedInput> Grammar<S, ParsedSelector> createGrammar() {
        return createGrammar(defaultBalancedOptionFallback());
    }

    /** Creates a standalone full-input grammar for an entity selector using a custom fallback. */
    public static <S extends TrackedInput> Grammar<S, ParsedSelector> createGrammar(
            SelectorOptionFallback<S> optionFallback
    ) {
        Dictionary<S> dict = new Dictionary<>();
        EntitySelectorRules<S> rules = install(dict, optionFallback);
        NamedRule<S, ParsedSelector> top = dict.put(
                TOP_SELECTOR,
                Term.sequence(
                        Term.named(rules.selectorRule(), TOP_SELECTOR),
                        StringTerms.eof()
                ),
                scope -> scope.getOrThrow(TOP_SELECTOR)
        );
        return new Grammar<>(dict, top);
    }

    // ---- Pure Lexer / Validator Helpers ----

    private static void skipWs(TrackedInput input) {
        while (input.canRead() && Character.isWhitespace(input.peek())) {
            input.skip();
        }
    }

    /** Reads {@code [0-9A-Za-z_.+-]*} (possibly empty, matching Vanilla {@code StringReader.readUnquotedString()}). */
    private static String readUnquotedOptionWordAllowEmpty(TrackedInput input) {
        int start = input.cursor();
        while (input.canRead() && GrammarSupport.isUnquotedChar(input.peek())) {
            input.skip();
        }
        return input.substring(start, input.cursor());
    }

    private static Integer readPositiveInt(TrackedInput input) {
        int start = input.cursor();
        if (input.canRead() && input.peek() == '+') {
            input.skip();
        }
        int digitsStart = input.cursor();
        while (input.canRead()) {
            char c = input.peek();
            if (c >= '0' && c <= '9') {
                input.skip();
            } else {
                break;
            }
        }
        if (input.cursor() == digitsStart) {
            input.setCursor(start);
            return null;
        }
        if (input.canRead() && GrammarSupport.isUnquotedChar(input.peek())) {
            input.setCursor(start);
            return null;
        }
        try {
            int val = Integer.parseInt(input.substring(start, input.cursor()));
            if (val < 1) {
                input.setCursor(start);
                return null;
            }
            return val;
        } catch (NumberFormatException e) {
            input.setCursor(start);
            return null;
        }
    }

    private static String readSortKind(TrackedInput input) {
        int start = input.cursor();
        while (input.canRead() && GrammarSupport.isUnquotedChar(input.peek())) {
            input.skip();
        }
        int end = input.cursor();
        if (end == start) {
            return null;
        }
        String word = input.substring(start, end);
        if ("nearest".equals(word) || "furthest".equals(word)
                || "random".equals(word) || "arbitrary".equals(word)) {
            return word;
        }
        input.setCursor(start);
        return null;
    }

    private static Double readFiniteSelectorDouble(TrackedInput input) {
        int start = input.cursor();
        GrammarSupport.ParsedDouble pd = GrammarSupport.readBrigadierDouble(input);
        if (pd == null) {
            return null;
        }
        if (input.canRead() && GrammarSupport.isUnquotedChar(input.peek())) {
            input.setCursor(start);
            return null;
        }
        return pd.value();
    }

    private static ParsedSelector.PlayerOrUuid readPlayerNameOrUuid(TrackedInput input) {
        if (!input.canRead() || input.peek() == '@') {
            return null;
        }
        int start = input.cursor();
        char first = input.peek();
        boolean quoted = (first == '"' || first == '\'');
        String value;
        if (quoted) {
            input.skip();
            StringBuilder sb = new StringBuilder();
            boolean closed = false;
            while (input.canRead()) {
                char c = input.read();
                if (c == '\\') {
                    if (!input.canRead()) {
                        input.setCursor(start);
                        return null;
                    }
                    char esc = input.read();
                    if (esc == '\\' || esc == first) {
                        sb.append(esc);
                    } else {
                        input.setCursor(start);
                        return null;
                    }
                } else if (c == first) {
                    closed = true;
                    break;
                } else {
                    sb.append(c);
                }
            }
            if (!closed) {
                input.setCursor(start);
                return null;
            }
            value = sb.toString();
        } else {
            while (input.canRead() && GrammarSupport.isUnquotedChar(input.peek())) {
                input.skip();
            }
            value = input.substring(start, input.cursor());
        }
        if (value.isEmpty()) {
            input.setCursor(start);
            return null;
        }
        // Reject unconsumed non-delimiter trailing chars (e.g. `foo:bar`, `10,20`)
        if (input.canRead() && input.peek() != ' ') {
            input.setCursor(start);
            return null;
        }
        // Mirror Vanilla EntitySelectorParser.parseNameOrUUID: UUID OR length 1..16!
        boolean isUuid = false;
        if (value.indexOf('-') > 0) {
            try {
                UUID.fromString(value);
                isUuid = true;
            } catch (IllegalArgumentException ignored) {
            }
        }
        if (!isUuid && value.length() > 16) {
            input.setCursor(start);
            return null;
        }
        return new ParsedSelector.PlayerOrUuid(value, quoted, isUuid);
    }

    /**
     * Generic balanced-token option value reader used by {@link #defaultBalancedOptionFallback()}:
     * scans up to top-level {@code ','} or {@code ']'} respecting nested {@code {...}},
     * {@code [...]}, and quoted strings; rejects unbalanced delimiters or unquoted embedded spaces.
     */
    private static String readBalancedOptionValue(TrackedInput input) {
        int start = input.cursor();
        int braceDepth = 0;
        int bracketDepth = 0;
        char quote = 0;
        boolean escaped = false;
        while (input.canRead()) {
            char c = input.peek();
            if (quote != 0) {
                input.skip();
                if (escaped) {
                    escaped = false;
                } else if (c == '\\') {
                    escaped = true;
                } else if (c == quote) {
                    quote = 0;
                }
                continue;
            }
            if (c == '"' || c == '\'') {
                quote = c;
                input.skip();
                continue;
            }
            if (c == '{') {
                braceDepth++;
                input.skip();
                continue;
            }
            if (c == '}') {
                if (braceDepth == 0) {
                    input.setCursor(start);
                    return null;
                }
                braceDepth--;
                input.skip();
                continue;
            }
            if (c == '[') {
                bracketDepth++;
                input.skip();
                continue;
            }
            if (c == ']') {
                if (braceDepth == 0 && bracketDepth == 0) {
                    break;
                }
                if (bracketDepth == 0) {
                    input.setCursor(start);
                    return null;
                }
                bracketDepth--;
                input.skip();
                continue;
            }
            if (c == ',' && braceDepth == 0 && bracketDepth == 0) {
                break;
            }
            if (Character.isWhitespace(c) && braceDepth == 0 && bracketDepth == 0) {
                // Stop before trailing whitespace preceding ',' or ']'
                break;
            }
            input.skip();
        }
        if (quote != 0 || braceDepth != 0 || bracketDepth != 0) {
            input.setCursor(start);
            return null;
        }
        return input.substring(start, input.cursor());
    }

    private static String quoteString(String s) {
        StringBuilder sb = new StringBuilder(s.length() + 2).append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\\' || c == '"') sb.append('\\');
            sb.append(c);
        }
        return sb.append('"').toString();
    }
}
