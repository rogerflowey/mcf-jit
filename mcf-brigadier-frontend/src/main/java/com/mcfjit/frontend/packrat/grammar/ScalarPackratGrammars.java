package com.mcfjit.frontend.packrat.grammar;

import com.mcfjit.frontend.packrat.core.Atom;
import com.mcfjit.frontend.packrat.core.Dictionary;
import com.mcfjit.frontend.packrat.core.Grammar;
import com.mcfjit.frontend.packrat.core.NamedRule;
import com.mcfjit.frontend.packrat.core.Rule;
import com.mcfjit.frontend.packrat.core.StringTerms;
import com.mcfjit.frontend.packrat.core.Term;
import com.mcfjit.frontend.packrat.core.TrackedInput;
import com.mcfjit.ir.model.ResourceId;
import com.mcfjit.ir.model.ScoreArithKind;
import com.mcfjit.ir.model.ScoreRange;
import com.mcfjit.ir.model.StateLoc;

import java.util.Objects;

/**
 * Pure-functional Packrat grammars for Minecraft scalar command argument types:
 * <ul>
 *   <li>{@link #resourceId(Dictionary, boolean)} — namespaced resource identifiers (optionally {@code #}-tagged)</li>
 *   <li>{@link #scoreRange(Dictionary)} — integer ranges ({@code int..int}, {@code int..}, {@code ..int}, {@code int})</li>
 *   <li>{@link #swizzle(Dictionary)} — axis alignment bitmasks (1–3 unique chars from {@code x}, {@code y}, {@code z})</li>
 *   <li>{@link #scoreOp(Dictionary)} — scoreboard operation symbols ({@code =}, {@code +=}, {@code -=}, {@code *=}, {@code /=}, {@code %=}, {@code <}, {@code >}, {@code ><})</li>
 * </ul>
 */
public final class ScalarPackratGrammars {

    public static final Atom<ParsedResourceId> RESOURCE_ID = Atom.of("scalar:resource_id");
    public static final Atom<ParsedResourceId> RESOURCE_OR_TAG = Atom.of("scalar:resource_or_tag");
    public static final Atom<ScoreRange> SCORE_RANGE = Atom.of("scalar:score_range");
    public static final Atom<Integer> SWIZZLE = Atom.of("scalar:swizzle");
    public static final Atom<ScoreArithKind> SCORE_OP = Atom.of("scalar:score_op");

    private static final Atom<ParsedResourceId> TOP_RESOURCE_ID = Atom.of("scalar:top_resource_id");
    private static final Atom<ScoreRange> TOP_SCORE_RANGE = Atom.of("scalar:top_score_range");
    private static final Atom<Integer> TOP_SWIZZLE = Atom.of("scalar:top_swizzle");
    private static final Atom<ScoreArithKind> TOP_SCORE_OP = Atom.of("scalar:top_score_op");

    private ScalarPackratGrammars() {
    }

    /**
     * Parsed Minecraft resource identifier together with its optional {@code #} tag marker.
     */
    public record ParsedResourceId(ResourceId id, boolean isTag) {
        public ParsedResourceId {
            Objects.requireNonNull(id, "id");
        }

        public String formatted() {
            return isTag ? "#" + id : id.toString();
        }
    }

    /**
     * Registers (idempotently) and returns a {@link NamedRule} parsing a Minecraft resource ID
     * ({@code #?([a-z0-9_.-]+:)?[a-z0-9_./-]+}).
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
        return dict.put(atom, resourceIdRule(allowTag));
    }

    /**
     * Registers (idempotently) and returns a {@link NamedRule} parsing a Minecraft integer range
     * ({@code int..int}, {@code int..}, {@code ..int}, or {@code int}).
     */
    public static <S extends TrackedInput> NamedRule<S, ScoreRange> scoreRange(Dictionary<S> dict) {
        Objects.requireNonNull(dict, "dict");
        if (GrammarSupport.isBound(dict, SCORE_RANGE)) {
            return dict.getOrThrow(SCORE_RANGE);
        }
        return dict.put(SCORE_RANGE, scoreRangeRule());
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

    // ---- Rule Implementations ----

    private static <S extends TrackedInput> Rule<S, ParsedResourceId> resourceIdRule(boolean allowTag) {
        return state -> {
            S input = state.input();
            int start = input.cursor();
            boolean isTag = false;
            if (input.canRead() && input.peek() == '#') {
                if (!allowTag) {
                    return null;
                }
                isTag = true;
                input.skip();
            }

            int seg1Start = input.cursor();
            boolean sawSlash = false;
            while (input.canRead()) {
                char c = input.peek();
                if (GrammarSupport.isResourceNamespaceChar(c)) {
                    input.skip();
                } else if (c == '/') {
                    sawSlash = true;
                    input.skip();
                } else {
                    break;
                }
            }
            int seg1End = input.cursor();
            if (seg1End == seg1Start) {
                input.setCursor(start);
                return null;
            }

            String namespace;
            String path;
            if (input.canRead() && input.peek() == ':') {
                if (sawSlash) {
                    // '/' is not allowed in namespace
                    input.setCursor(start);
                    return null;
                }
                namespace = input.substring(seg1Start, seg1End);
                input.skip(); // consume ':'
                int seg2Start = input.cursor();
                while (input.canRead() && GrammarSupport.isResourcePathChar(input.peek())) {
                    input.skip();
                }
                int seg2End = input.cursor();
                if (seg2End == seg2Start) {
                    input.setCursor(start);
                    return null;
                }
                path = input.substring(seg2Start, seg2End);
            } else {
                namespace = "minecraft";
                path = input.substring(seg1Start, seg1End);
            }

            // Reject invalid immediate continuations such as uppercase letters or a second ':'
            if (input.canRead()) {
                char next = input.peek();
                if (next == ':' || (next >= 'A' && next <= 'Z')) {
                    input.setCursor(start);
                    return null;
                }
            }

            return new ParsedResourceId(new ResourceId(namespace, path), isTag);
        };
    }

    private static <S extends TrackedInput> Rule<S, ScoreRange> scoreRangeRule() {
        return state -> {
            S input = state.input();
            int start = input.cursor();
            Integer min;
            Integer max;

            if (input.consumeLiteral("..")) {
                min = null;
                max = readSignedInt(input);
                if (max == null) {
                    input.setCursor(start);
                    return null;
                }
            } else {
                min = readSignedInt(input);
                if (min == null) {
                    input.setCursor(start);
                    return null;
                }
                if (input.consumeLiteral("..")) {
                    if (input.canRead() && (input.peek() == '-' || (input.peek() >= '0' && input.peek() <= '9'))) {
                        max = readSignedInt(input);
                        if (max == null) {
                            input.setCursor(start);
                            return null;
                        }
                    } else {
                        max = null;
                    }
                } else {
                    max = min;
                }
            }

            // Reject decimal points, extra dots, or alphanumeric suffixes (e.g. `1.5`, `1..5..9`, `1..abc`)
            if (input.canRead()) {
                char next = input.peek();
                if (GrammarSupport.isUnquotedChar(next)) {
                    input.setCursor(start);
                    return null;
                }
            }

            if (min != null && max != null && min > max) {
                input.setCursor(start);
                return null;
            }
            return new ScoreRange(min, max);
        };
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
