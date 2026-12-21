package com.mcfjit.frontend.packrat.core;

import com.mojang.brigadier.arguments.ArgumentType;
import com.mojang.brigadier.exceptions.CommandSyntaxException;

import java.util.Objects;
import java.util.function.IntPredicate;

/**
 * Reusable leaf {@link Term} and {@link Rule} factories for {@link TrackedInput} streams.
 * <p>
 * Every helper routes all probes through {@link TrackedInput} so {@code examinedLength} reflects
 * exact character dependencies (including lookahead terminators and EOF checks). Key terminal
 * {@link Term} nodes are exposed as inspectable records so compiled-spine backends can inline them
 * directly into flat bytecode.
 */
public final class StringTerms {

    private static final IntPredicate DEFAULT_WORD_CHAR =
            c -> (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || c == '_';

    private static final WhitespaceTerm<?> OPTIONAL_WHITESPACE = new WhitespaceTerm<>(0);
    private static final WhitespaceTerm<?> REQUIRED_WHITESPACE = new WhitespaceTerm<>(1);
    private static final EofTerm<?> EOF_INSTANCE = new EofTerm<>();
    private static final QuotedStringRule<?> QUOTED_STRING_RULE = new QuotedStringRule<>();
    private static final IdentifierRule<?> IDENTIFIER_RULE = new IdentifierRule<>();
    private static final IntegerRule<?> INTEGER_RULE = new IntegerRule<>();

    private StringTerms() {
    }

    /** Matches an exact literal string starting at the cursor. */
    public static <S extends TrackedInput> Term<S> literal(String literal) {
        return new LiteralTerm<>(Objects.requireNonNull(literal, "literal"));
    }

    /**
     * Matches {@code word} followed by either EOF or a non-word delimiter character (default word
     * chars: {@code [A-Za-z0-9_]}). Does not consume the delimiter, while still recording its
     * examination in {@code examinedLength}.
     */
    public static <S extends TrackedInput> Term<S> word(String word) {
        return word(word, DEFAULT_WORD_CHAR);
    }

    /**
     * Matches {@code word} followed by either EOF or a character failing {@code wordCharPredicate}.
     */
    public static <S extends TrackedInput> Term<S> word(String word, IntPredicate wordCharPredicate) {
        Objects.requireNonNull(word, "word");
        Objects.requireNonNull(wordCharPredicate, "wordCharPredicate");
        return new WordTerm<>(word, wordCharPredicate);
    }

    /** Matches a single exact character. */
    public static <S extends TrackedInput> Term<S> character(char expected) {
        return new CharacterTerm<>(expected);
    }

    /** Matches a single character in {@code [minInclusive, maxInclusive]}. */
    public static <S extends TrackedInput> Term<S> charRange(char minInclusive, char maxInclusive) {
        if (minInclusive > maxInclusive) {
            throw new IllegalArgumentException("minInclusive > maxInclusive: " + minInclusive + " > " + maxInclusive);
        }
        return new CharRangeTerm<>(minInclusive, maxInclusive);
    }

    /** Rule consuming characters matching {@code predicate} (at least {@code minLength}) and returning the matched slice. */
    public static <S extends TrackedInput> Rule<S, String> charsWhile(IntPredicate predicate, int minLength) {
        return new CharsWhileRule<>(predicate, minLength);
    }

    /** Term consuming characters matching {@code predicate} (at least {@code minLength}) and binding the slice into {@link Scope}. */
    public static <S extends TrackedInput> Term<S> charsWhile(
            IntPredicate predicate,
            int minLength,
            Atom<String> target
    ) {
        Objects.requireNonNull(predicate, "predicate");
        Objects.requireNonNull(target, "target");
        if (minLength < 0) {
            throw new IllegalArgumentException("minLength must be >= 0, got " + minLength);
        }
        return new CharsWhileTerm<>(predicate, minLength, target);
    }

    /** Term skipping characters matching {@code predicate} (at least {@code minLength}) without allocating a substring. */
    public static <S extends TrackedInput> Term<S> skipWhile(IntPredicate predicate, int minLength) {
        Objects.requireNonNull(predicate, "predicate");
        if (minLength < 0) {
            throw new IllegalArgumentException("minLength must be >= 0, got " + minLength);
        }
        return new SkipWhileTerm<>(predicate, minLength);
    }

    /** Optional whitespace skipper ({@code Character::isWhitespace}, min 0). */
    @SuppressWarnings("unchecked")
    public static <S extends TrackedInput> Term<S> whitespace() {
        return (Term<S>) OPTIONAL_WHITESPACE;
    }

    /** Required whitespace skipper ({@code Character::isWhitespace}, min 1). */
    @SuppressWarnings("unchecked")
    public static <S extends TrackedInput> Term<S> requiredWhitespace() {
        return (Term<S>) REQUIRED_WHITESPACE;
    }

    /**
     * Rule parsing a single- or double-quoted string with backslash escapes ({@code \\}, {@code \"},
     * {@code \'}, {@code \n}, {@code \r}, {@code \t}).
     */
    @SuppressWarnings("unchecked")
    public static <S extends TrackedInput> Rule<S, String> quotedString() {
        return (Rule<S, String>) QUOTED_STRING_RULE;
    }

    /** Matches end-of-input (probes EOF via {@link TrackedInput#canRead()}). */
    @SuppressWarnings("unchecked")
    public static <S extends TrackedInput> Term<S> eof() {
        return (Term<S>) EOF_INSTANCE;
    }

    /** Rule parsing a standard identifier {@code [A-Za-z_][A-Za-z0-9_]*}. */
    @SuppressWarnings("unchecked")
    public static <S extends TrackedInput> Rule<S, String> identifier() {
        return (Rule<S, String>) IDENTIFIER_RULE;
    }

    /** Pure rule parsing a signed 32-bit decimal integer {@code -?[0-9]+}. */
    @SuppressWarnings("unchecked")
    public static <S extends TrackedInput> Rule<S, Integer> integer() {
        return (Rule<S, Integer>) INTEGER_RULE;
    }

    /**
     * Adapts any Mojang Brigadier {@link ArgumentType} into a Packrat {@link Rule} over
     * {@link TrackingStringReader}. Syntax exceptions return {@code null} and restore cursor.
     */
    public static <T> Rule<TrackingStringReader, T> brigadier(ArgumentType<T> argumentType) {
        Objects.requireNonNull(argumentType, "argumentType");
        return state -> {
            TrackingStringReader reader = state.input();
            int start = reader.cursor();
            try {
                return argumentType.parse(reader);
            } catch (CommandSyntaxException e) {
                reader.setCursor(start);
                return null;
            }
        };
    }

    // =========================================================================
    // Inspectable Terminal Term Records (for ASM Spine Compiler Inlining)
    // =========================================================================

    public record LiteralTerm<S extends TrackedInput>(String literal) implements Term<S> {
        public LiteralTerm {
            Objects.requireNonNull(literal, "literal");
        }

        @Override
        public boolean parse(ParseState<S> state, Scope scope, Control control) {
            return state.input().consumeLiteral(literal);
        }
    }

    public record WordTerm<S extends TrackedInput>(String word, IntPredicate wordCharPredicate) implements Term<S> {
        public WordTerm {
            Objects.requireNonNull(word, "word");
            Objects.requireNonNull(wordCharPredicate, "wordCharPredicate");
        }

        public boolean usesDefaultWordChars() {
            return wordCharPredicate == DEFAULT_WORD_CHAR;
        }

        @Override
        public boolean parse(ParseState<S> state, Scope scope, Control control) {
            S input = state.input();
            int start = input.cursor();
            if (!input.consumeLiteral(word)) {
                return false;
            }
            if (input.canRead() && wordCharPredicate.test(input.peek())) {
                input.setCursor(start);
                return false;
            }
            return true;
        }
    }

    public record CharacterTerm<S extends TrackedInput>(char expected) implements Term<S> {
        @Override
        public boolean parse(ParseState<S> state, Scope scope, Control control) {
            return state.input().consumeChar(expected);
        }
    }

    public record CharRangeTerm<S extends TrackedInput>(char minInclusive, char maxInclusive) implements Term<S> {
        public CharRangeTerm {
            if (minInclusive > maxInclusive) {
                throw new IllegalArgumentException(
                        "minInclusive > maxInclusive: " + minInclusive + " > " + maxInclusive);
            }
        }

        @Override
        public boolean parse(ParseState<S> state, Scope scope, Control control) {
            S input = state.input();
            if (!input.canRead()) {
                return false;
            }
            char c = input.peek();
            if (c >= minInclusive && c <= maxInclusive) {
                input.skip();
                return true;
            }
            return false;
        }
    }

    public record SkipWhileTerm<S extends TrackedInput>(IntPredicate predicate, int minLength) implements Term<S> {
        public SkipWhileTerm {
            Objects.requireNonNull(predicate, "predicate");
            if (minLength < 0) {
                throw new IllegalArgumentException("minLength must be >= 0, got " + minLength);
            }
        }

        @Override
        public boolean parse(ParseState<S> state, Scope scope, Control control) {
            S input = state.input();
            int start = input.cursor();
            while (input.canRead() && predicate.test(input.peek())) {
                input.skip();
            }
            if (input.cursor() - start < minLength) {
                input.setCursor(start);
                return false;
            }
            return true;
        }
    }

    public record CharsWhileTerm<S extends TrackedInput>(
            IntPredicate predicate,
            int minLength,
            Atom<String> target
    ) implements Term<S> {
        public CharsWhileTerm {
            Objects.requireNonNull(predicate, "predicate");
            Objects.requireNonNull(target, "target");
            if (minLength < 0) {
                throw new IllegalArgumentException("minLength must be >= 0, got " + minLength);
            }
        }

        @Override
        public boolean parse(ParseState<S> state, Scope scope, Control control) {
            S input = state.input();
            int start = input.cursor();
            while (input.canRead() && predicate.test(input.peek())) {
                input.skip();
            }
            int end = input.cursor();
            if (end - start < minLength) {
                input.setCursor(start);
                return false;
            }
            scope.put(target, input.substring(start, end));
            return true;
        }
    }

    public record WhitespaceTerm<S extends TrackedInput>(int minLength) implements Term<S> {
        public WhitespaceTerm {
            if (minLength < 0) {
                throw new IllegalArgumentException("minLength must be >= 0, got " + minLength);
            }
        }

        @Override
        public boolean parse(ParseState<S> state, Scope scope, Control control) {
            S input = state.input();
            int start = input.cursor();
            while (input.canRead() && Character.isWhitespace(input.peek())) {
                input.skip();
            }
            if (input.cursor() - start < minLength) {
                input.setCursor(start);
                return false;
            }
            return true;
        }
    }

    public record EofTerm<S extends TrackedInput>() implements Term<S> {
        @Override
        public boolean parse(ParseState<S> state, Scope scope, Control control) {
            return !state.input().canRead();
        }
    }

    // =========================================================================
    // Inspectable Leaf Rule Records (for Grammar-Agnostic Static Analysis)
    // =========================================================================

    public record CharsWhileRule<S extends TrackedInput>(IntPredicate predicate, int minLength)
            implements Rule<S, String> {
        public CharsWhileRule {
            Objects.requireNonNull(predicate, "predicate");
            if (minLength < 0) {
                throw new IllegalArgumentException("minLength must be >= 0, got " + minLength);
            }
        }

        @Override
        public String parse(ParseState<S> state) {
            S input = state.input();
            int start = input.cursor();
            while (input.canRead() && predicate.test(input.peek())) {
                input.skip();
            }
            int end = input.cursor();
            if (end - start < minLength) {
                input.setCursor(start);
                return null;
            }
            return input.substring(start, end);
        }
    }

    public record QuotedStringRule<S extends TrackedInput>() implements Rule<S, String> {
        @Override
        public String parse(ParseState<S> state) {
            S input = state.input();
            if (!input.canRead()) {
                return null;
            }
            char quote = input.peek();
            if (quote != '"' && quote != '\'') {
                return null;
            }
            int start = input.cursor();
            input.skip();
            StringBuilder sb = new StringBuilder();
            boolean escaped = false;
            while (input.canRead()) {
                char c = input.read();
                if (escaped) {
                    if (c == quote || c == '\\') {
                        sb.append(c);
                    } else if (c == 'n') {
                        sb.append('\n');
                    } else if (c == 't') {
                        sb.append('\t');
                    } else if (c == 'r') {
                        sb.append('\r');
                    } else {
                        input.setCursor(start);
                        return null;
                    }
                    escaped = false;
                } else if (c == '\\') {
                    escaped = true;
                } else if (c == quote) {
                    return sb.toString();
                } else {
                    sb.append(c);
                }
            }
            input.setCursor(start);
            return null;
        }
    }

    public record IdentifierRule<S extends TrackedInput>() implements Rule<S, String> {
        @Override
        public String parse(ParseState<S> state) {
            S input = state.input();
            if (!input.canRead()) {
                return null;
            }
            char first = input.peek();
            if (!((first >= 'a' && first <= 'z') || (first >= 'A' && first <= 'Z') || first == '_')) {
                return null;
            }
            int start = input.cursor();
            input.skip();
            while (input.canRead() && DEFAULT_WORD_CHAR.test(input.peek())) {
                input.skip();
            }
            return input.substring(start, input.cursor());
        }
    }

    public record IntegerRule<S extends TrackedInput>() implements Rule<S, Integer> {
        @Override
        public Integer parse(ParseState<S> state) {
            S input = state.input();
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
    }
}
