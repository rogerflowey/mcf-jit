package com.mcfjit.frontend.packrat.grammar;

import com.mcfjit.frontend.packrat.core.Atom;
import com.mcfjit.frontend.packrat.core.Control;
import com.mcfjit.frontend.packrat.core.Dictionary;
import com.mcfjit.frontend.packrat.core.ParseState;
import com.mcfjit.frontend.packrat.core.Rule;
import com.mcfjit.frontend.packrat.core.Scope;
import com.mcfjit.frontend.packrat.core.Term;
import com.mcfjit.frontend.packrat.core.TrackedInput;

import java.util.Objects;
import java.util.function.BiFunction;

/**
 * Package-private pure helpers shared by the declarative Minecraft Packrat grammars.
 * <p>
 * Every helper accesses input strictly through {@link TrackedInput} forward reads so incremental
 * {@code examinedLength} tracking stays exact and pure.
 */
final class GrammarSupport {

    private GrammarSupport() {
    }

    /** Returns {@code true} iff {@code atom} is already registered and bound in {@code dict}. */
    static <S, T> boolean isBound(Dictionary<S> dict, Atom<T> atom) {
        try {
            dict.getOrThrow(atom);
            return true;
        } catch (IllegalStateException ignored) {
            return false;
        }
    }

    /**
     * Wraps a {@link Term} into a {@link Rule} whose action also receives the exact raw text slice
     * consumed by the rule, without tainting or over-examining past the rule's consumed span.
     */
    static <S extends TrackedInput, T> Rule<S, T> withRawSlice(
            Term<S> child,
            BiFunction<Scope, String, T> action
    ) {
        Objects.requireNonNull(child, "child");
        Objects.requireNonNull(action, "action");
        return Rule.fromTermWithSlice(child, action::apply);
    }

    /**
     * Vanilla Brigadier / SNBT unquoted string character class: {@code [0-9A-Za-z_.+-]}.
     */
    static boolean isUnquotedChar(int c) {
        return (c >= '0' && c <= '9')
                || (c >= 'A' && c <= 'Z')
                || (c >= 'a' && c <= 'z')
                || c == '_'
                || c == '-'
                || c == '.'
                || c == '+';
    }

    /** Vanilla ResourceLocation namespace character class: {@code [a-z0-9_.-]}. */
    static boolean isResourceNamespaceChar(int c) {
        return (c >= 'a' && c <= 'z')
                || (c >= '0' && c <= '9')
                || c == '_'
                || c == '-'
                || c == '.';
    }

    /** Vanilla ResourceLocation path character class: {@code [a-z0-9_./-]}. */
    static boolean isResourcePathChar(int c) {
        return isResourceNamespaceChar(c) || c == '/';
    }

    /** Vanilla Brigadier {@code StringReader.isAllowedNumber}: {@code [0-9.-]}. */
    static boolean isBrigadierNumberChar(int c) {
        return (c >= '0' && c <= '9') || c == '.' || c == '-';
    }

    /** Parses a single hexadecimal digit or returns {@code -1}. */
    static int hexDigit(char c) {
        if (c >= '0' && c <= '9') return c - '0';
        if (c >= 'a' && c <= 'f') return c - 'a' + 10;
        if (c >= 'A' && c <= 'F') return c - 'A' + 10;
        return -1;
    }

    /**
     * Parses a finite Brigadier double ({@code [0-9.-]+}) starting at cursor. Returns {@code null}
     * on syntax error, {@code NaN}, or {@code Infinity}, restoring the cursor.
     */
    static ParsedDouble readBrigadierDouble(TrackedInput input) {
        int start = input.cursor();
        boolean hasDecimal = false;
        while (input.canRead()) {
            char c = input.peek();
            if (isBrigadierNumberChar(c)) {
                if (c == '.') {
                    hasDecimal = true;
                }
                input.skip();
            } else {
                break;
            }
        }
        int end = input.cursor();
        if (end == start) {
            return null;
        }
        String text = input.substring(start, end);
        try {
            double val = Double.parseDouble(text);
            if (!Double.isFinite(val)) {
                input.setCursor(start);
                return null;
            }
            return new ParsedDouble(val, hasDecimal);
        } catch (NumberFormatException e) {
            input.setCursor(start);
            return null;
        }
    }

    /**
     * Parses a finite double inside a range expression, stopping before {@code ..} so inputs like
     * {@code 1..5} or {@code 10..} do not swallow the first dot of the range separator.
     */
    static Double readRangeDouble(TrackedInput input) {
        int start = input.cursor();
        while (input.canRead()) {
            char c = input.peek();
            if (c == '.') {
                if (input.canRead(2) && input.peek(1) == '.') {
                    break;
                }
                input.skip();
            } else if ((c >= '0' && c <= '9') || c == '-') {
                input.skip();
            } else {
                break;
            }
        }
        int end = input.cursor();
        if (end == start) {
            return null;
        }
        String text = input.substring(start, end);
        try {
            double val = Double.parseDouble(text);
            if (!Double.isFinite(val)) {
                input.setCursor(start);
                return null;
            }
            return val;
        } catch (NumberFormatException e) {
            input.setCursor(start);
            return null;
        }
    }

    record ParsedDouble(double value, boolean hasDecimal) {
    }

    /**
     * Parses a finite double range ({@code min..max}, {@code min..}, {@code ..max}, or {@code exact}).
     * Rejects bare {@code ..}, non-finite numbers, and (when configured) negative or swapped bounds.
     */
    static DoubleRange parseDoubleRange(
            ParseState<? extends TrackedInput> state,
            boolean disallowNegative,
            boolean disallowSwapped
    ) {
        TrackedInput input = state.input();
        int start = input.cursor();

        Double min;
        Double max;
        if (input.consumeLiteral("..")) {
            min = null;
            max = readRangeDouble(input);
            if (max == null) {
                input.setCursor(start);
                return null;
            }
        } else {
            min = readRangeDouble(input);
            if (min == null) {
                input.setCursor(start);
                return null;
            }
            if (input.consumeLiteral("..")) {
                if (input.canRead() && (isBrigadierNumberChar(input.peek()) && !(input.peek() == '.' && input.canRead(2) && input.peek(1) == '.'))) {
                    max = readRangeDouble(input);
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

        // Reject immediate garbage like `1..5..9`, `1..abc`, `1.5foo`
        if (input.canRead()) {
            char next = input.peek();
            if (isUnquotedChar(next)) {
                input.setCursor(start);
                return null;
            }
        }

        if (disallowNegative && ((min != null && min < 0.0) || (max != null && max < 0.0))) {
            input.setCursor(start);
            return null;
        }
        if (disallowSwapped && min != null && max != null && min > max) {
            input.setCursor(start);
            return null;
        }
        return new DoubleRange(min, max);
    }

    record DoubleRange(Double min, Double max) {
    }
}
