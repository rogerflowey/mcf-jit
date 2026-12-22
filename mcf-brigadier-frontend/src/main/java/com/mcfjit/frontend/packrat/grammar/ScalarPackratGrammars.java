package com.mcfjit.frontend.packrat.grammar;

import com.mcfjit.frontend.packrat.core.Atom;
import com.mcfjit.frontend.packrat.core.Dictionary;
import com.mcfjit.frontend.packrat.core.Grammar;
import com.mcfjit.frontend.packrat.core.NamedRule;
import com.mcfjit.frontend.packrat.core.Rule;
import com.mcfjit.frontend.packrat.core.StringTerms;
import com.mcfjit.frontend.packrat.core.Term;
import com.mcfjit.frontend.packrat.core.TrackedInput;
import com.mcfjit.ir.model.DoubleRange;
import com.mcfjit.ir.model.ResourceId;
import com.mcfjit.ir.model.ScoreArithKind;
import com.mcfjit.ir.model.ScoreRange;
import com.mcfjit.ir.model.StateLoc;

import java.util.Objects;

/**
 * Pure-functional composable Packrat grammars for Minecraft scalar command argument types:
 * <ul>
 *   <li>{@link #resourceId(Dictionary, boolean)} — composable namespaced resource identifiers
 *       ({@link #RES_NAMESPACE}, {@link #RES_PATH}, optional {@code #} tag marker) so partial
 *       variables like {@code myns:$(path)}, {@code $(ns):foo/bar}, and {@code #myns:$(tag)}
 *       freeze static sub-parts and expose ONLY the dynamic sub-part(s) as {@code HoleLeaf}s</li>
 *   <li>{@link #scoreRange(Dictionary)} — composable integer ranges ({@link #SCORE_RANGE_BOUND}
 *       with optional {@code ..}) so {@code $(lo)..100}, {@code 0..$(hi)}, {@code ..$(hi)},
 *       {@code $(lo)..}, and {@code $(lo)..$(hi)} freeze static bounds and unbox ONLY dynamic int bounds</li>
 *   <li>{@link #doubleRange(Dictionary)} — composable floating-point ranges ({@link #DOUBLE_RANGE_BOUND}
 *       with optional {@code ..}) matching Mojang's {@code MinMaxBounds.Doubles}</li>
 *   <li>{@link #swizzle(Dictionary)} — axis alignment bitmasks (1–3 unique chars from {@code x}, {@code y}, {@code z})</li>
 *   <li>{@link #scoreOp(Dictionary)} — scoreboard operation symbols ({@code =}, {@code +=}, {@code -=}, {@code *=}, {@code /=}, {@code %=}, {@code <}, {@code >}, {@code ><})</li>
 * </ul>
 */
public final class ScalarPackratGrammars {

    public static final Atom<ParsedResourceId> RESOURCE_ID = Atom.of("scalar:resource_id");
    public static final Atom<ParsedResourceId> RESOURCE_OR_TAG = Atom.of("scalar:resource_or_tag");
    public static final Atom<String> RES_NAMESPACE = Atom.of("scalar:res_namespace");
    public static final Atom<String> RES_PATH = Atom.of("scalar:res_path");
    public static final Atom<Boolean> RES_TAG_PREFIX = Atom.of("scalar:res_tag_prefix");
    private static final Atom<Boolean> RES_END_BOUNDARY = Atom.of("scalar:res_end_boundary");

    public static final Atom<ScoreRange> SCORE_RANGE = Atom.of("scalar:score_range");
    public static final Atom<Integer> SCORE_RANGE_BOUND = Atom.of("scalar:score_range_bound");
    public static final Atom<Integer> SCORE_RANGE_MIN = Atom.of("scalar:score_range_min");
    public static final Atom<Integer> SCORE_RANGE_MAX = Atom.of("scalar:score_range_max");

    public static final Atom<DoubleRange> DOUBLE_RANGE = Atom.of("scalar:double_range");
    public static final Atom<Double> DOUBLE_RANGE_BOUND = Atom.of("scalar:double_range_bound");
    public static final Atom<Double> DOUBLE_RANGE_MIN = Atom.of("scalar:double_range_min");
    public static final Atom<Double> DOUBLE_RANGE_MAX = Atom.of("scalar:double_range_max");

    public static final Atom<Boolean> RANGE_DOTS = Atom.of("scalar:range_dots");
    private static final Atom<Boolean> RANGE_END_BOUNDARY = Atom.of("scalar:range_end_boundary");

    public static final Atom<Integer> SWIZZLE = Atom.of("scalar:swizzle");
    public static final Atom<ScoreArithKind> SCORE_OP = Atom.of("scalar:score_op");

    private static final Atom<ParsedResourceId> TOP_RESOURCE_ID = Atom.of("scalar:top_resource_id");
    private static final Atom<ScoreRange> TOP_SCORE_RANGE = Atom.of("scalar:top_score_range");
    private static final Atom<DoubleRange> TOP_DOUBLE_RANGE = Atom.of("scalar:top_double_range");
    private static final Atom<Integer> TOP_SWIZZLE = Atom.of("scalar:top_swizzle");
    private static final Atom<ScoreArithKind> TOP_SCORE_OP = Atom.of("scalar:top_score_op");

    private static final char[] HASH_FIRST = {'#'};
    private static final char[] DOT_FIRST = {'.'};
    private static final char[] INT_BOUND_FIRST = {'-', '0', '1', '2', '3', '4', '5', '6', '7', '8', '9'};
    private static final char[] DOUBLE_BOUND_FIRST = {'-', '.', '0', '1', '2', '3', '4', '5', '6', '7', '8', '9'};

    private ScalarPackratGrammars() {
    }

    /**
     * Parsed Minecraft resource identifier together with its optional {@code #} tag marker.
     * Supports Vanilla's empty-namespace ({@code :path -> minecraft:path}) and empty-path
     * ({@code ns:}) forms cleanly even when {@link ResourceId} requires a non-empty path.
     */
    public static final class ParsedResourceId {
        private final String namespace;
        private final String path;
        private final ResourceId id;
        private final boolean isTag;

        public ParsedResourceId(ResourceId id, boolean isTag) {
            Objects.requireNonNull(id, "id");
            this.namespace = id.namespace();
            this.path = id.path();
            this.id = id;
            this.isTag = isTag;
        }

        public ParsedResourceId(String namespace, String path, boolean isTag) {
            Objects.requireNonNull(namespace, "namespace");
            Objects.requireNonNull(path, "path");
            if (namespace.isEmpty()) {
                throw new IllegalArgumentException("namespace must not be empty");
            }
            this.namespace = namespace;
            this.path = path;
            this.isTag = isTag;
            ResourceId built;
            if (!path.isEmpty()) {
                built = new ResourceId(namespace, path);
            } else {
                try {
                    built = new ResourceId(namespace, path);
                } catch (IllegalArgumentException ignored) {
                    built = null;
                }
            }
            this.id = built;
        }

        public String namespace() { return namespace; }
        public String path() { return path; }
        public ResourceId id() { return id; }
        public boolean isTag() { return isTag; }

        public String formatted() {
            return isTag ? ("#" + namespace + ":" + path) : (namespace + ":" + path);
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof ParsedResourceId other)) return false;
            return isTag == other.isTag
                    && namespace.equals(other.namespace)
                    && path.equals(other.path);
        }

        @Override
        public int hashCode() {
            return Objects.hash(namespace, path, isTag);
        }

        @Override
        public String toString() {
            return "ParsedResourceId[id=" + namespace + ":" + path + ", isTag=" + isTag + "]";
        }
    }

    /**
     * Registers (idempotently) and returns a composable {@link NamedRule} parsing a Minecraft
     * resource ID matching Vanilla {@code Identifier.read} / {@code Identifier.bySeparator}
     * (supporting {@code path}, {@code ns:path}, {@code :path}, and {@code ns:}, with optional
     * leading {@code #} when {@code allowTag} is true; rejecting empty tokens and bare {@code #}).
     */
    public static <S extends TrackedInput> NamedRule<S, ParsedResourceId> resourceId(
            Dictionary<S> dict,
            boolean allowTag
    ) {
        Objects.requireNonNull(dict, "dict");
        Atom<ParsedResourceId> atom = allowTag ? RESOURCE_OR_TAG : RESOURCE_ID;
        if (GrammarSupport.isBound(dict, atom)) {
            return dict.getOrThrow(atom);
        }

        NamedRule<S, String> nsRule = resNamespaceRule(dict);
        NamedRule<S, String> pathRule = resPathRule(dict);
        NamedRule<S, Boolean> endRule = resEndBoundaryRule(dict);

        Term<S> idBody = Term.alternative(
                Term.sequence(
                        Term.named(nsRule, RES_NAMESPACE),
                        StringTerms.character(':'),
                        Term.cut(),
                        Term.optional(Term.named(pathRule, RES_PATH)),
                        Term.ignore(endRule)
                ),
                Term.sequence(
                        StringTerms.character(':'),
                        Term.cut(),
                        Term.optional(Term.named(pathRule, RES_PATH)),
                        Term.ignore(endRule)
                ),
                Term.named(pathRule, RES_PATH)
        );

        Term<S> fullTerm;
        if (allowTag) {
            NamedRule<S, Boolean> tagPrefixRule = resTagPrefixRule(dict);
            fullTerm = Term.sequence(
                    Term.optional(Term.named(tagPrefixRule, RES_TAG_PREFIX)),
                    idBody
            );
        } else {
            fullTerm = idBody;
        }

        return dict.put(atom, fullTerm, scope -> {
            String ns = scope.getOrDefault(RES_NAMESPACE, "minecraft");
            String path = scope.getOrDefault(RES_PATH, "");
            boolean isTag = allowTag && Boolean.TRUE.equals(scope.get(RES_TAG_PREFIX));
            return new ParsedResourceId(ns, path, isTag);
        });
    }

    /**
     * Registers (idempotently) and returns a composable {@link NamedRule} parsing a Minecraft
     * integer range ({@code int..int}, {@code int..}, {@code ..int}, or {@code int}).
     */
    public static <S extends TrackedInput> NamedRule<S, ScoreRange> scoreRange(Dictionary<S> dict) {
        Objects.requireNonNull(dict, "dict");
        if (GrammarSupport.isBound(dict, SCORE_RANGE)) {
            return dict.getOrThrow(SCORE_RANGE);
        }

        NamedRule<S, Boolean> dotsRule = rangeDotsRule(dict);
        NamedRule<S, Integer> boundRule = scoreRangeBoundRule(dict);
        NamedRule<S, Boolean> endRule = rangeEndBoundaryRule(dict);

        Term<S> term = Term.sequence(
                Term.alternative(
                        // Case 1: `..max`
                        Term.sequence(
                                Term.named(dotsRule, RANGE_DOTS),
                                Term.cut(),
                                Term.named(boundRule, SCORE_RANGE_MAX)
                        ),
                        // Case 2: `min` | `min..` | `min..max`
                        Term.sequence(
                                Term.named(boundRule, SCORE_RANGE_MIN),
                                Term.optional(Term.sequence(
                                        Term.named(dotsRule, RANGE_DOTS),
                                        Term.optional(Term.named(boundRule, SCORE_RANGE_MAX))
                                ))
                        )
                ),
                Term.named(endRule, RANGE_END_BOUNDARY)
        );

        return dict.put(SCORE_RANGE, term, scope -> {
            Integer min = scope.get(SCORE_RANGE_MIN);
            Integer max = scope.get(SCORE_RANGE_MAX);
            boolean hasDots = Boolean.TRUE.equals(scope.get(RANGE_DOTS));
            if (!hasDots) {
                return min == null ? null : new ScoreRange(min, min);
            }
            if (min == null && max == null) {
                return null;
            }
            if (min != null && max != null && min > max) {
                return null;
            }
            return new ScoreRange(min, max);
        });
    }

    /**
     * Registers (idempotently) and returns a composable {@link NamedRule} parsing a Minecraft
     * floating-point range ({@code double..double}, {@code double..}, {@code ..double}, or {@code double}),
     * matching Mojang's {@code MinMaxBounds.Doubles} parsing and rejection semantics.
     */
    public static <S extends TrackedInput> NamedRule<S, DoubleRange> doubleRange(Dictionary<S> dict) {
        Objects.requireNonNull(dict, "dict");
        if (GrammarSupport.isBound(dict, DOUBLE_RANGE)) {
            return dict.getOrThrow(DOUBLE_RANGE);
        }

        NamedRule<S, Boolean> dotsRule = rangeDotsRule(dict);
        NamedRule<S, Double> boundRule = doubleRangeBoundRule(dict);
        NamedRule<S, Boolean> endRule = rangeEndBoundaryRule(dict);

        Term<S> term = Term.sequence(
                Term.alternative(
                        // Case 1: `..max`
                        Term.sequence(
                                Term.named(dotsRule, RANGE_DOTS),
                                Term.cut(),
                                Term.named(boundRule, DOUBLE_RANGE_MAX)
                        ),
                        // Case 2: `min` | `min..` | `min..max`
                        Term.sequence(
                                Term.named(boundRule, DOUBLE_RANGE_MIN),
                                Term.optional(Term.sequence(
                                        Term.named(dotsRule, RANGE_DOTS),
                                        Term.optional(Term.named(boundRule, DOUBLE_RANGE_MAX))
                                ))
                        )
                ),
                Term.named(endRule, RANGE_END_BOUNDARY)
        );

        return dict.put(DOUBLE_RANGE, term, scope -> {
            Double min = scope.get(DOUBLE_RANGE_MIN);
            Double max = scope.get(DOUBLE_RANGE_MAX);
            boolean hasDots = Boolean.TRUE.equals(scope.get(RANGE_DOTS));
            if (!hasDots) {
                return min == null ? null : new DoubleRange(min, min);
            }
            if (min == null && max == null) {
                return null;
            }
            if (min != null && max != null && min > max) {
                return null;
            }
            return new DoubleRange(min, max);
        });
    }

    /**
     * Registers (idempotently) and returns a {@link NamedRule} parsing a Minecraft axis swizzle
     * (1–3 unique characters from {@code 'x'}, {@code 'y'}, {@code 'z'}) into a {@link StateLoc}
     * alignment bitmask ({@code ALIGN_X | ALIGN_Y | ALIGN_Z}).
     */
    public static <S extends TrackedInput> NamedRule<S, Integer> swizzle(Dictionary<S> dict) {
        Objects.requireNonNull(dict, "dict");
        if (GrammarSupport.isBound(dict, SWIZZLE)) {
            return dict.getOrThrow(SWIZZLE);
        }
        return dict.put(SWIZZLE, swizzleRule());
    }

    /**
     * Registers (idempotently) and returns a {@link NamedRule} parsing a scoreboard operation token
     * ({@code =}, {@code +=}, {@code -=}, {@code *=}, {@code /=}, {@code %=}, {@code <}, {@code >}, {@code ><}).
     */
    public static <S extends TrackedInput> NamedRule<S, ScoreArithKind> scoreOp(Dictionary<S> dict) {
        Objects.requireNonNull(dict, "dict");
        if (GrammarSupport.isBound(dict, SCORE_OP)) {
            return dict.getOrThrow(SCORE_OP);
        }
        Term<S> opBoundary = Term.alternative(
                StringTerms.eof(),
                Term.positiveLookahead(StringTerms.requiredWhitespace())
        );
        return dict.put(
                SCORE_OP,
                Term.sequence(
                        Term.alternative(
                                // Multi-character operators MUST precede single-character prefixes (`><` before `>`).
                                Term.sequence(StringTerms.literal("><"), Term.marker(SCORE_OP, ScoreArithKind.SWAP)),
                                Term.sequence(StringTerms.literal("+="), Term.marker(SCORE_OP, ScoreArithKind.ADD)),
                                Term.sequence(StringTerms.literal("-="), Term.marker(SCORE_OP, ScoreArithKind.SUB)),
                                Term.sequence(StringTerms.literal("*="), Term.marker(SCORE_OP, ScoreArithKind.MUL)),
                                Term.sequence(StringTerms.literal("/="), Term.marker(SCORE_OP, ScoreArithKind.DIV)),
                                Term.sequence(StringTerms.literal("%="), Term.marker(SCORE_OP, ScoreArithKind.MOD)),
                                Term.sequence(StringTerms.character('='), Term.marker(SCORE_OP, ScoreArithKind.ASSIGN)),
                                Term.sequence(StringTerms.character('<'), Term.marker(SCORE_OP, ScoreArithKind.MIN)),
                                Term.sequence(StringTerms.character('>'), Term.marker(SCORE_OP, ScoreArithKind.MAX))
                        ),
                        opBoundary
                ),
                scope -> scope.getOrThrow(SCORE_OP)
        );
    }

    public static <S extends TrackedInput> Grammar<S, ParsedResourceId> createResourceIdGrammar(boolean allowTag) {
        Dictionary<S> dict = new Dictionary<>();
        NamedRule<S, ParsedResourceId> rule = resourceId(dict, allowTag);
        NamedRule<S, ParsedResourceId> top = dict.put(
                TOP_RESOURCE_ID,
                Term.sequence(Term.named(rule, TOP_RESOURCE_ID), StringTerms.eof()),
                scope -> scope.getOrThrow(TOP_RESOURCE_ID)
        );
        return new Grammar<>(dict, top);
    }

    public static <S extends TrackedInput> Grammar<S, ScoreRange> createScoreRangeGrammar() {
        Dictionary<S> dict = new Dictionary<>();
        NamedRule<S, ScoreRange> rule = scoreRange(dict);
        NamedRule<S, ScoreRange> top = dict.put(
                TOP_SCORE_RANGE,
                Term.sequence(Term.named(rule, TOP_SCORE_RANGE), StringTerms.eof()),
                scope -> scope.getOrThrow(TOP_SCORE_RANGE)
        );
        return new Grammar<>(dict, top);
    }

    public static <S extends TrackedInput> Grammar<S, DoubleRange> createDoubleRangeGrammar() {
        Dictionary<S> dict = new Dictionary<>();
        NamedRule<S, DoubleRange> rule = doubleRange(dict);
        NamedRule<S, DoubleRange> top = dict.put(
                TOP_DOUBLE_RANGE,
                Term.sequence(Term.named(rule, TOP_DOUBLE_RANGE), StringTerms.eof()),
                scope -> scope.getOrThrow(TOP_DOUBLE_RANGE)
        );
        return new Grammar<>(dict, top);
    }

    public static <S extends TrackedInput> Grammar<S, Integer> createSwizzleGrammar() {
        Dictionary<S> dict = new Dictionary<>();
        NamedRule<S, Integer> rule = swizzle(dict);
        NamedRule<S, Integer> top = dict.put(
                TOP_SWIZZLE,
                Term.sequence(Term.named(rule, TOP_SWIZZLE), StringTerms.eof()),
                scope -> scope.getOrThrow(TOP_SWIZZLE)
        );
        return new Grammar<>(dict, top);
    }

    public static <S extends TrackedInput> Grammar<S, ScoreArithKind> createScoreOpGrammar() {
        Dictionary<S> dict = new Dictionary<>();
        NamedRule<S, ScoreArithKind> rule = scoreOp(dict);
        NamedRule<S, ScoreArithKind> top = dict.put(
                TOP_SCORE_OP,
                Term.sequence(Term.named(rule, TOP_SCORE_OP), StringTerms.eof()),
                scope -> scope.getOrThrow(TOP_SCORE_OP)
        );
        return new Grammar<>(dict, top);
    }

    // ---- Composable Sub-Rule Implementations ----

    private static <S extends TrackedInput> NamedRule<S, Boolean> resTagPrefixRule(Dictionary<S> dict) {
        if (GrammarSupport.isBound(dict, RES_TAG_PREFIX)) {
            return dict.getOrThrow(RES_TAG_PREFIX);
        }
        return dict.put(RES_TAG_PREFIX, Rule.startingWith(HASH_FIRST, false, state -> {
            S input = state.input();
            if (input.canRead() && input.peek() == '#') {
                input.skip();
                return Boolean.TRUE;
            }
            return null;
        }));
    }

    /**
     * Parses a valid namespace segment ({@code [a-z0-9_.-]+}) strictly followed by a lookahead
     * {@code ':'} (without consuming {@code ':'}). Rejects {@code '/'}, uppercase letters, and empty spans.
     */
    private static <S extends TrackedInput> NamedRule<S, String> resNamespaceRule(Dictionary<S> dict) {
        if (GrammarSupport.isBound(dict, RES_NAMESPACE)) {
            return dict.getOrThrow(RES_NAMESPACE);
        }
        return dict.put(RES_NAMESPACE, state -> {
            S input = state.input();
            int start = input.cursor();
            while (input.canRead() && GrammarSupport.isResourceNamespaceChar(input.peek())) {
                input.skip();
            }
            int end = input.cursor();
            if (end == start || !input.canRead() || input.peek() != ':') {
                input.setCursor(start);
                return null;
            }
            return input.substring(start, end);
        });
    }

    /**
     * Parses a valid path segment ({@code [a-z0-9_./-]+}) and rejects invalid immediate
     * continuations (a second {@code ':'} or uppercase {@code 'A'..'Z'}).
     */
    private static <S extends TrackedInput> NamedRule<S, String> resPathRule(Dictionary<S> dict) {
        if (GrammarSupport.isBound(dict, RES_PATH)) {
            return dict.getOrThrow(RES_PATH);
        }
        return dict.put(RES_PATH, state -> {
            S input = state.input();
            int start = input.cursor();
            while (input.canRead() && GrammarSupport.isResourcePathChar(input.peek())) {
                input.skip();
            }
            int end = input.cursor();
            if (end == start) {
                input.setCursor(start);
                return null;
            }
            // Reject invalid immediate continuations such as uppercase letters or a second ':'
            if (input.canRead()) {
                char next = input.peek();
                if (next == ':' || (next >= 'A' && next <= 'Z')) {
                    input.setCursor(start);
                    return null;
                }
            }
            return input.substring(start, end);
        });
    }

    private static <S extends TrackedInput> NamedRule<S, Boolean> resEndBoundaryRule(Dictionary<S> dict) {
        if (GrammarSupport.isBound(dict, RES_END_BOUNDARY)) {
            return dict.getOrThrow(RES_END_BOUNDARY);
        }
        return dict.put(RES_END_BOUNDARY, state -> {
            S input = state.input();
            if (input.canRead()) {
                char next = input.peek();
                if (GrammarSupport.isResourcePathChar(next) || next == ':' || (next >= 'A' && next <= 'Z')) {
                    return null;
                }
            }
            return Boolean.TRUE;
        });
    }

    private static <S extends TrackedInput> NamedRule<S, Boolean> rangeDotsRule(Dictionary<S> dict) {
        if (GrammarSupport.isBound(dict, RANGE_DOTS)) {
            return dict.getOrThrow(RANGE_DOTS);
        }
        return dict.put(RANGE_DOTS, Rule.startingWith(DOT_FIRST, false, state -> {
            S input = state.input();
            return input.consumeLiteral("..") ? Boolean.TRUE : null;
        }));
    }

    private static <S extends TrackedInput> NamedRule<S, Integer> scoreRangeBoundRule(Dictionary<S> dict) {
        if (GrammarSupport.isBound(dict, SCORE_RANGE_BOUND)) {
            return dict.getOrThrow(SCORE_RANGE_BOUND);
        }
        return dict.put(SCORE_RANGE_BOUND, Rule.startingWith(INT_BOUND_FIRST, false, state -> readSignedInt(state.input())));
    }

    private static <S extends TrackedInput> NamedRule<S, Double> doubleRangeBoundRule(Dictionary<S> dict) {
        if (GrammarSupport.isBound(dict, DOUBLE_RANGE_BOUND)) {
            return dict.getOrThrow(DOUBLE_RANGE_BOUND);
        }
        return dict.put(DOUBLE_RANGE_BOUND, Rule.startingWith(DOUBLE_BOUND_FIRST, false, state ->
                GrammarSupport.readRangeDouble(state.input())));
    }

    private static <S extends TrackedInput> NamedRule<S, Boolean> rangeEndBoundaryRule(Dictionary<S> dict) {
        if (GrammarSupport.isBound(dict, RANGE_END_BOUNDARY)) {
            return dict.getOrThrow(RANGE_END_BOUNDARY);
        }
        return dict.put(RANGE_END_BOUNDARY, state -> {
            S input = state.input();
            // Reject decimal points, extra dots, or alphanumeric suffixes (e.g. `1.5`, `1..5..9`, `1..abc`)
            if (input.canRead() && GrammarSupport.isUnquotedChar(input.peek())) {
                return null;
            }
            return Boolean.TRUE;
        });
    }

    private static Integer readSignedInt(TrackedInput input) {
        int start = input.cursor();
        if (input.canRead() && input.peek() == '-') {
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
        try {
            return Integer.parseInt(input.substring(start, input.cursor()));
        } catch (NumberFormatException e) {
            input.setCursor(start);
            return null;
        }
    }

    private static <S extends TrackedInput> Rule<S, Integer> swizzleRule() {
        return state -> {
            S input = state.input();
            int start = input.cursor();
            int mask = 0;
            while (input.canRead()) {
                char c = input.peek();
                int bit;
                if (c == 'x') {
                    bit = StateLoc.ALIGN_X;
                } else if (c == 'y') {
                    bit = StateLoc.ALIGN_Y;
                } else if (c == 'z') {
                    bit = StateLoc.ALIGN_Z;
                } else {
                    if (Character.isLetterOrDigit(c) || c == '_') {
                        input.setCursor(start);
                        return null;
                    }
                    break;
                }
                if ((mask & bit) != 0) {
                    input.setCursor(start);
                    return null;
                }
                mask |= bit;
                input.skip();
            }
            if (mask == 0) {
                input.setCursor(start);
                return null;
            }
            return mask;
        };
    }
}
