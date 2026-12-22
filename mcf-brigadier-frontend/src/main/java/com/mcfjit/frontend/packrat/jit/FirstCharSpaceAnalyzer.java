package com.mcfjit.frontend.packrat.jit;

import com.mcfjit.frontend.packrat.brigadier.ArgumentGrammarRegistry;
import com.mcfjit.frontend.packrat.brigadier.OpaqueArgumentRule;
import com.mcfjit.frontend.packrat.core.NamedRule;
import com.mcfjit.frontend.packrat.core.Rule;
import com.mcfjit.frontend.packrat.core.StringTerms;
import com.mcfjit.frontend.packrat.core.Term;
import com.mojang.brigadier.arguments.ArgumentType;
import com.mojang.brigadier.arguments.BoolArgumentType;
import com.mojang.brigadier.arguments.DoubleArgumentType;
import com.mojang.brigadier.arguments.FloatArgumentType;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.LongArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;

import java.util.Arrays;
import java.util.BitSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Universal, grammar-agnostic static analyzer over Packrat {@link Term} / {@link Rule} ASTs.
 * <p>
 * Computes two sound conservative over-approximations for any {@link NamedRule}:
 * <ol>
 *   <li>{@link SpaceMatchCapability}: whether the rule can ever consume a space {@code ' '}
 *       character, and if so which first character(s) are required to start such a match. Used as
 *       a 1-cycle fast-reject guard for terminal earlier {@code ArgumentCommandNode} branches when
 *       a space precedes EOF.</li>
 *   <li>{@link #possibleFirstChars(NamedRule)}: finite set of possible starting characters for
 *       non-nullable rules (e.g. {@code '{'} for compounds, {@code '['} for lists/arrays), used as
 *       a sound fast-skip guard for {@code NegativeRuleGuard}s.</li>
 * </ol>
 * Cycle-safe: recursive rule cycles conservatively fall back to {@link #ALWAYS_POSSIBLE}.
 */
public final class FirstCharSpaceAnalyzer {

    public static final AlwaysPossible ALWAYS_POSSIBLE = new AlwaysPossible();
    public static final NeverContainsSpace NEVER_CONTAINS_SPACE = new NeverContainsSpace();

    private static final char[] SPACE_CHAR = new char[]{' '};
    private static final char[] QUOTE_CHARS = new char[]{'"', '\''};
    private static final int MAX_FINITE_FIRST_CHARS = 16;

    private FirstCharSpaceAnalyzer() {
    }

    /** Sound over-approximation of when a rule can consume at least one {@code ' '} character. */
    public sealed interface SpaceMatchCapability
            permits AlwaysPossible, NeverContainsSpace, OnlyIfFirstCharIn {

        /**
         * Returns {@code true} iff a match starting at {@code firstChar} is mathematically
         * guaranteed to NEVER consume a {@code ' '} character.
         */
        boolean cannotConsumeSpaceWithFirstChar(char firstChar);
    }

    /** Conservative fallback: cannot rule out consuming {@code ' '} from any starting character. */
    public record AlwaysPossible() implements SpaceMatchCapability {
        @Override
        public boolean cannotConsumeSpaceWithFirstChar(char firstChar) {
            return false;
        }
    }

    /** Rule can NEVER consume {@code ' '} regardless of input. */
    public record NeverContainsSpace() implements SpaceMatchCapability {
        @Override
        public boolean cannotConsumeSpaceWithFirstChar(char firstChar) {
            return true;
        }
    }

    /**
     * Rule can consume {@code ' '} ONLY when the input at the rule's start begins with one of
     * {@code chars} (sorted, deduplicated, non-empty).
     */
    public record OnlyIfFirstCharIn(char[] chars) implements SpaceMatchCapability {
        public OnlyIfFirstCharIn {
            Objects.requireNonNull(chars, "chars");
            if (chars.length == 0) {
                throw new IllegalArgumentException("OnlyIfFirstCharIn requires at least 1 char");
            }
            chars = deduplicateAndSort(chars);
        }

        @Override
        public char[] chars() {
            return chars.clone();
        }

        /** Package-fast zero-copy read for bytecode/runtime helpers. */
        char[] rawChars() {
            return chars;
        }

        @Override
        public boolean cannotConsumeSpaceWithFirstChar(char firstChar) {
            char[] cs = this.chars;
            if (cs.length == 1) {
                return firstChar != cs[0];
            }
            for (int i = 0; i < cs.length; i++) {
                if (cs[i] == firstChar) {
                    return false;
                }
            }
            return true;
        }

        @Override
        public boolean equals(Object o) {
            return this == o || (o instanceof OnlyIfFirstCharIn other && Arrays.equals(this.chars, other.chars));
        }

        @Override
        public int hashCode() {
            return Arrays.hashCode(chars);
        }

        @Override
        public String toString() {
            return "OnlyIfFirstCharIn" + Arrays.toString(chars);
        }
    }

    public static SpaceMatchCapability onlyIfFirstCharIn(char... chars) {
        if (chars == null || chars.length == 0) {
            return NEVER_CONTAINS_SPACE;
        }
        return new OnlyIfFirstCharIn(chars);
    }

    /** Computes the sound conservative {@link SpaceMatchCapability} for {@code rule}. */
    public static SpaceMatchCapability analyze(NamedRule<?, ?> rule) {
        Objects.requireNonNull(rule, "rule");
        AnalysisContext ctx = new AnalysisContext();
        return ctx.analyzeNamedRule(rule).spaceCap;
    }

    /**
     * Returns the sorted, deduplicated finite set of characters that can start a successful match
     * of {@code rule}, or {@code null} if the rule is nullable, opaque, cyclic, or matches too
     * broad a starting character set.
     */
    public static char[] possibleFirstChars(NamedRule<?, ?> rule) {
        Objects.requireNonNull(rule, "rule");
        AnalysisContext ctx = new AnalysisContext();
        RuleSummary summary = ctx.analyzeNamedRule(rule);
        if (summary.nullable || summary.anyFirstChar || summary.firstChars.length == 0) {
            return null;
        }
        return summary.firstChars.clone();
    }

    // ---- Internal Abstract Interpretation ----

    private record RuleSummary(
            boolean nullable,
            boolean anyFirstChar,
            char[] firstChars,
            SpaceMatchCapability spaceCap
    ) {
        static final RuleSummary OPAQUE =
                new RuleSummary(true, true, new char[0], ALWAYS_POSSIBLE);
        static final RuleSummary EMPTY =
                new RuleSummary(true, false, new char[0], NEVER_CONTAINS_SPACE);
        static final RuleSummary NEVER_MATCH =
                new RuleSummary(false, false, new char[0], NEVER_CONTAINS_SPACE);
        static final RuleSummary NON_EMPTY_NO_SPACE =
                new RuleSummary(false, true, new char[0], NEVER_CONTAINS_SPACE);
        static final RuleSummary MAYBE_EMPTY_NO_SPACE =
                new RuleSummary(true, true, new char[0], NEVER_CONTAINS_SPACE);
    }

    private static final class AnalysisContext {
        private final BitSet visiting = new BitSet();
        private final Map<Integer, RuleSummary> memo = new HashMap<>();

        RuleSummary analyzeNamedRule(NamedRule<?, ?> namedRule) {
            int id = namedRule.ruleId();
            RuleSummary cached = memo.get(id);
            if (cached != null) {
                return cached;
            }
            if (visiting.get(id)) {
                // Recursive cycle: conservative fallback.
                return RuleSummary.OPAQUE;
            }
            visiting.set(id);
            RuleSummary result;
            try {
                result = analyzeRule(namedRule.value());
            } finally {
                visiting.clear(id);
            }
            memo.put(id, result);
            return result;
        }

        RuleSummary analyzeRule(Rule<?, ?> rule) {
            if (rule instanceof Rule.WrappedTerm<?, ?> wt) {
                return analyzeTerm(wt.child());
            }
            if (rule instanceof Rule.FirstCharRule<?, ?> fcr) {
                char[] cs = deduplicateAndSort(fcr.firstChars());
                boolean any = cs.length > MAX_FINITE_FIRST_CHARS;
                SpaceMatchCapability cap;
                if (!fcr.mayContainSpace()) {
                    cap = NEVER_CONTAINS_SPACE;
                } else if (any) {
                    cap = ALWAYS_POSSIBLE;
                } else {
                    cap = new OnlyIfFirstCharIn(cs);
                }
                return new RuleSummary(false, any, any ? new char[0] : cs, cap);
            }
            if (rule instanceof StringTerms.CharsWhileRule<?> cw) {
                boolean canSpace = cw.predicate().test(' ');
                if (!canSpace) {
                    return cw.minLength() == 0 ? RuleSummary.MAYBE_EMPTY_NO_SPACE : RuleSummary.NON_EMPTY_NO_SPACE;
                }
                return new RuleSummary(cw.minLength() == 0, true, new char[0], ALWAYS_POSSIBLE);
            }
            if (rule instanceof StringTerms.IdentifierRule<?> || rule instanceof StringTerms.IntegerRule<?>) {
                return RuleSummary.NON_EMPTY_NO_SPACE;
            }
            if (rule instanceof StringTerms.QuotedStringRule<?>) {
                return new RuleSummary(false, false, QUOTE_CHARS, new OnlyIfFirstCharIn(QUOTE_CHARS));
            }
            if (rule instanceof ArgumentGrammarRegistry.BuiltInScalarRule<?> builtIn) {
                return switch (builtIn.kind()) {
                    case INTEGER, LONG, DOUBLE, FLOAT, BOOL -> RuleSummary.NON_EMPTY_NO_SPACE;
                    case SINGLE_WORD -> RuleSummary.MAYBE_EMPTY_NO_SPACE;
                    case QUOTABLE_PHRASE ->
                            new RuleSummary(true, true, new char[0], new OnlyIfFirstCharIn(QUOTE_CHARS));
                    case GREEDY_PHRASE -> RuleSummary.OPAQUE;
                };
            }
            if (rule instanceof OpaqueArgumentRule<?> opaque) {
                return analyzeBrigadierArgumentType(opaque.argumentType());
            }
            return RuleSummary.OPAQUE;
        }

        private RuleSummary analyzeBrigadierArgumentType(ArgumentType<?> argType) {
            if (argType instanceof IntegerArgumentType
                    || argType instanceof LongArgumentType
                    || argType instanceof DoubleArgumentType
                    || argType instanceof FloatArgumentType
                    || argType instanceof BoolArgumentType) {
                return RuleSummary.NON_EMPTY_NO_SPACE;
            }
            if (argType instanceof StringArgumentType strType) {
                return switch (strType.getType()) {
                    case SINGLE_WORD -> RuleSummary.MAYBE_EMPTY_NO_SPACE;
                    case QUOTABLE_PHRASE ->
                            new RuleSummary(true, true, new char[0], new OnlyIfFirstCharIn(QUOTE_CHARS));
                    case GREEDY_PHRASE -> RuleSummary.OPAQUE;
                };
            }
            return RuleSummary.OPAQUE;
        }

        RuleSummary analyzeTerm(Term<?> term) {
            if (term instanceof Term.Empty<?>
                    || term instanceof Term.Cut<?>
                    || term instanceof Term.Marker<?, ?>
                    || term instanceof Term.PositiveLookahead<?>
                    || term instanceof Term.NegativeLookahead<?>
                    || term instanceof StringTerms.EofTerm<?>) {
                return RuleSummary.EMPTY;
            }
            if (term instanceof Term.Fail<?>) {
                return RuleSummary.NEVER_MATCH;
            }
            if (term instanceof StringTerms.CharacterTerm<?> ct) {
                char c = ct.expected();
                char[] cs = new char[]{c};
                SpaceMatchCapability cap = (c == ' ') ? new OnlyIfFirstCharIn(SPACE_CHAR) : NEVER_CONTAINS_SPACE;
                return new RuleSummary(false, false, cs, cap);
            }
            if (term instanceof StringTerms.LiteralTerm<?> lt) {
                String lit = lt.literal();
                if (lit.isEmpty()) {
                    return RuleSummary.EMPTY;
                }
                char first = lit.charAt(0);
                char[] cs = new char[]{first};
                SpaceMatchCapability cap = lit.indexOf(' ') >= 0
                        ? new OnlyIfFirstCharIn(cs)
                        : NEVER_CONTAINS_SPACE;
                return new RuleSummary(false, false, cs, cap);
            }
            if (term instanceof StringTerms.WordTerm<?> wt) {
                String word = wt.word();
                if (word.isEmpty()) {
                    return RuleSummary.EMPTY;
                }
                char first = word.charAt(0);
                char[] cs = new char[]{first};
                SpaceMatchCapability cap = word.indexOf(' ') >= 0
                        ? new OnlyIfFirstCharIn(cs)
                        : NEVER_CONTAINS_SPACE;
                return new RuleSummary(false, false, cs, cap);
            }
            if (term instanceof StringTerms.CharRangeTerm<?> cr) {
                char min = cr.minInclusive();
                char max = cr.maxInclusive();
                int count = max - min + 1;
                boolean any = count > MAX_FINITE_FIRST_CHARS;
                char[] cs;
                if (any) {
                    cs = new char[0];
                } else {
                    cs = new char[count];
                    for (int i = 0; i < count; i++) {
                        cs[i] = (char) (min + i);
                    }
                }
                SpaceMatchCapability cap = (min <= ' ' && ' ' <= max)
                        ? new OnlyIfFirstCharIn(SPACE_CHAR)
                        : NEVER_CONTAINS_SPACE;
                return new RuleSummary(false, any, cs, cap);
            }
            if (term instanceof StringTerms.CharsWhileTerm<?> cw) {
                boolean canSpace = cw.predicate().test(' ');
                if (!canSpace) {
                    return cw.minLength() == 0 ? RuleSummary.MAYBE_EMPTY_NO_SPACE : RuleSummary.NON_EMPTY_NO_SPACE;
                }
                return new RuleSummary(cw.minLength() == 0, true, new char[0], ALWAYS_POSSIBLE);
            }
            if (term instanceof StringTerms.SkipWhileTerm<?> sw) {
                boolean canSpace = sw.predicate().test(' ');
                if (!canSpace) {
                    return sw.minLength() == 0 ? RuleSummary.MAYBE_EMPTY_NO_SPACE : RuleSummary.NON_EMPTY_NO_SPACE;
                }
                return new RuleSummary(sw.minLength() == 0, true, new char[0], ALWAYS_POSSIBLE);
            }
            if (term instanceof StringTerms.WhitespaceTerm<?> ws) {
                return new RuleSummary(ws.minLength() == 0, true, new char[0], ALWAYS_POSSIBLE);
            }
            if (term instanceof Term.Reference<?, ?> ref) {
                return analyzeNamedRule(ref.rule());
            }
            if (term instanceof Term.Ignore<?> ign) {
                return analyzeNamedRule(ign.rule());
            }
            if (term instanceof Term.OptionalTerm<?> opt) {
                RuleSummary inner = analyzeTerm(opt.element());
                return new RuleSummary(true, inner.anyFirstChar, inner.firstChars, inner.spaceCap);
            }
            if (term instanceof Term.Repeated<?, ?> rep) {
                RuleSummary el = analyzeNamedRule(rep.element());
                boolean nullable = rep.minRepetitions() == 0 || el.nullable;
                SpaceMatchCapability cap;
                if (el.spaceCap instanceof NeverContainsSpace) {
                    cap = NEVER_CONTAINS_SPACE;
                } else if (rep.minRepetitions() >= 1 && !el.nullable && !el.anyFirstChar && el.firstChars.length > 0) {
                    cap = new OnlyIfFirstCharIn(el.firstChars);
                } else {
                    cap = ALWAYS_POSSIBLE;
                }
                return new RuleSummary(nullable, el.anyFirstChar, el.firstChars, cap);
            }
            if (term instanceof Term.RepeatedWithSeparator<?, ?> repSep) {
                RuleSummary el = analyzeNamedRule(repSep.element());
                RuleSummary sep = analyzeTerm(repSep.separator());
                boolean nullable = repSep.minRepetitions() == 0 || el.nullable;
                SpaceMatchCapability cap;
                if (el.spaceCap instanceof NeverContainsSpace && sep.spaceCap instanceof NeverContainsSpace) {
                    cap = NEVER_CONTAINS_SPACE;
                } else if (repSep.minRepetitions() >= 1 && !el.nullable && !el.anyFirstChar && el.firstChars.length > 0) {
                    cap = new OnlyIfFirstCharIn(el.firstChars);
                } else {
                    cap = ALWAYS_POSSIBLE;
                }
                return new RuleSummary(nullable, el.anyFirstChar, el.firstChars, cap);
            }
            if (term instanceof Term.Alternative<?> alt) {
                List<? extends Term<?>> elements = alt.elements();
                boolean nullable = false;
                boolean anyFirst = false;
                char[] firstAcc = new char[0];
                SpaceMatchCapability capAcc = NEVER_CONTAINS_SPACE;
                for (int i = 0, n = elements.size(); i < n; i++) {
                    RuleSummary br = analyzeTerm(elements.get(i));
                    nullable |= br.nullable;
                    if (br.anyFirstChar) {
                        anyFirst = true;
                    } else if (!anyFirst) {
                        firstAcc = unionChars(firstAcc, br.firstChars);
                        if (firstAcc.length > MAX_FINITE_FIRST_CHARS) {
                            anyFirst = true;
                        }
                    }
                    capAcc = unionSpaceCap(capAcc, br.spaceCap);
                }
                return new RuleSummary(nullable, anyFirst, anyFirst ? new char[0] : firstAcc, capAcc);
            }
            if (term instanceof Term.Sequence<?> seq) {
                List<? extends Term<?>> elements = seq.elements();
                boolean prefixNullable = true;
                boolean prefixAnyFirst = false;
                char[] prefixFirst = new char[0];
                SpaceMatchCapability capAcc = NEVER_CONTAINS_SPACE;

                for (int i = 0, n = elements.size(); i < n; i++) {
                    RuleSummary el = analyzeTerm(elements.get(i));

                    // If this element can consume ' ', determine which starting characters of the
                    // whole Sequence could reach this element and cause a space match.
                    if (!(el.spaceCap instanceof NeverContainsSpace)) {
                        if (i == 0) {
                            capAcc = unionSpaceCap(capAcc, el.spaceCap);
                        } else if (!prefixNullable) {
                            // Non-empty prefix guarantees the whole Sequence begins with a char from prefixFirst.
                            if (prefixAnyFirst) {
                                capAcc = ALWAYS_POSSIBLE;
                            } else if (prefixFirst.length > 0) {
                                capAcc = unionSpaceCap(capAcc, new OnlyIfFirstCharIn(prefixFirst));
                            }
                        } else {
                            // Nullable prefix: whole Sequence either starts with prefixFirst or with el.
                            if (prefixAnyFirst) {
                                capAcc = ALWAYS_POSSIBLE;
                            } else {
                                if (prefixFirst.length > 0) {
                                    capAcc = unionSpaceCap(capAcc, new OnlyIfFirstCharIn(prefixFirst));
                                }
                                capAcc = unionSpaceCap(capAcc, el.spaceCap);
                            }
                        }
                    }

                    // Update prefix first-char summary
                    if (prefixNullable) {
                        if (el.anyFirstChar) {
                            prefixAnyFirst = true;
                        } else if (!prefixAnyFirst) {
                            prefixFirst = unionChars(prefixFirst, el.firstChars);
                            if (prefixFirst.length > MAX_FINITE_FIRST_CHARS) {
                                prefixAnyFirst = true;
                            }
                        }
                        prefixNullable = el.nullable;
                    }
                }
                return new RuleSummary(
                        prefixNullable,
                        prefixAnyFirst,
                        prefixAnyFirst ? new char[0] : prefixFirst,
                        capAcc
                );
            }
            return RuleSummary.OPAQUE;
        }
    }

    private static SpaceMatchCapability unionSpaceCap(SpaceMatchCapability a, SpaceMatchCapability b) {
        if (a instanceof AlwaysPossible || b instanceof AlwaysPossible) {
            return ALWAYS_POSSIBLE;
        }
        if (a instanceof NeverContainsSpace) {
            return b;
        }
        if (b instanceof NeverContainsSpace) {
            return a;
        }
        char[] merged = unionChars(((OnlyIfFirstCharIn) a).rawChars(), ((OnlyIfFirstCharIn) b).rawChars());
        if (merged.length > MAX_FINITE_FIRST_CHARS) {
            return ALWAYS_POSSIBLE;
        }
        return new OnlyIfFirstCharIn(merged);
    }

    private static char[] unionChars(char[] a, char[] b) {
        if (a.length == 0) {
            return b;
        }
        if (b.length == 0) {
            return a;
        }
        char[] combined = new char[a.length + b.length];
        System.arraycopy(a, 0, combined, 0, a.length);
        System.arraycopy(b, 0, combined, a.length, b.length);
        return deduplicateAndSort(combined);
    }

    private static char[] deduplicateAndSort(char[] raw) {
        char[] copy = raw.clone();
        Arrays.sort(copy);
        int unique = 0;
        for (int i = 0; i < copy.length; i++) {
            if (i == 0 || copy[i] != copy[i - 1]) {
                copy[unique++] = copy[i];
            }
        }
        return unique == copy.length ? copy : Arrays.copyOf(copy, unique);
    }
}
