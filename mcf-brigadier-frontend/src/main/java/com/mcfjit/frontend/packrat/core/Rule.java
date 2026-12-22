package com.mcfjit.frontend.packrat.core;

import java.util.Arrays;
import java.util.Objects;

/**
 * A memoizable grammar rule that parses from the current cursor of {@link ParseState} and returns
 * a non-null parsed value on success or {@code null} on failure.
 *
 * @param <S> input stream type
 * @param <T> parsed value type
 */
@FunctionalInterface
public interface Rule<S, T> {

    T parse(ParseState<S> state);

    static <S, T> Rule<S, T> fromTerm(Term<S> child, RuleAction<S, T> action) {
        return new WrappedTerm<>(Objects.requireNonNull(action, "action"), Objects.requireNonNull(child, "child"));
    }

    static <S, T> Rule<S, T> fromTerm(Term<S> child, SimpleRuleAction<S, T> action) {
        return new WrappedTerm<>(Objects.requireNonNull(action, "action"), Objects.requireNonNull(child, "child"));
    }

    static <S extends TrackedInput, T> Rule<S, T> fromTermWithSlice(Term<S> child, SliceRuleAction<S, T> action) {
        return new WrappedTerm<>(Objects.requireNonNull(action, "action"), Objects.requireNonNull(child, "child"));
    }

    /**
     * Wraps a procedural {@code delegate} rule with a sound-by-construction leading-character
     * precondition: {@link FirstCharRule#parse} itself rejects any input that does not begin with
     * one of {@code firstChars} before invoking {@code delegate}. Static analyzers such as
     * {@code FirstCharSpaceAnalyzer} can therefore read {@code firstChars} and
     * {@code mayContainSpace} universally without hardcoding rule names.
     */
    static <S extends TrackedInput, T> Rule<S, T> startingWith(
            char[] firstChars,
            boolean mayContainSpace,
            Rule<S, T> delegate
    ) {
        return new FirstCharRule<>(firstChars, mayContainSpace, Objects.requireNonNull(delegate, "delegate"));
    }

    @FunctionalInterface
    interface RuleAction<S, T> {
        T run(ParseState<S> state);
    }

    @FunctionalInterface
    interface SimpleRuleAction<S, T> extends RuleAction<S, T> {
        T run(Scope scope);

        @Override
        default T run(ParseState<S> state) {
            return run(state.scope());
        }
    }

    @FunctionalInterface
    interface SliceRuleAction<S extends TrackedInput, T> extends RuleAction<S, T> {
        T run(Scope scope, String rawSlice);

        @Override
        default T run(ParseState<S> state) {
            throw new UnsupportedOperationException("SliceRuleAction must be invoked with raw slice");
        }
    }

    record FirstCharRule<S extends TrackedInput, T>(
            char[] firstChars,
            boolean mayContainSpace,
            Rule<S, T> delegate
    ) implements Rule<S, T> {
        public FirstCharRule {
            Objects.requireNonNull(firstChars, "firstChars");
            Objects.requireNonNull(delegate, "delegate");
            if (firstChars.length == 0) {
                throw new IllegalArgumentException("firstChars must not be empty");
            }
            firstChars = firstChars.clone();
        }

        @Override
        public char[] firstChars() {
            return firstChars.clone();
        }

        @Override
        public T parse(ParseState<S> state) {
            S input = state.input();
            if (!input.canRead()) {
                return null;
            }
            char c = input.peek();
            boolean ok = false;
            for (int i = 0; i < firstChars.length; i++) {
                if (firstChars[i] == c) {
                    ok = true;
                    break;
                }
            }
            if (!ok) {
                return null;
            }
            return delegate.parse(state);
        }

        @Override
        public boolean equals(Object o) {
            return this == o || (o instanceof FirstCharRule<?, ?> other
                    && mayContainSpace == other.mayContainSpace
                    && Arrays.equals(firstChars, other.firstChars)
                    && delegate.equals(other.delegate));
        }

        @Override
        public int hashCode() {
            int h = Arrays.hashCode(firstChars);
            h = 31 * h + Boolean.hashCode(mayContainSpace);
            h = 31 * h + delegate.hashCode();
            return h;
        }
    }

    record WrappedTerm<S, T>(RuleAction<S, T> action, Term<S> child) implements Rule<S, T> {
        @Override
        @SuppressWarnings("unchecked")
        public T parse(ParseState<S> state) {
            int start = state.mark();
            Scope scope = state.scope();
            scope.pushFrame();
            try {
                if (child.parse(state, scope, Control.UNBOUND)) {
                    if (action instanceof SliceRuleAction<?, ?> sliceAction) {
                        String raw = ((TrackedInput) state.input()).substring(start, state.mark());
                        return ((SliceRuleAction<TrackedInput, T>) sliceAction).run(scope, raw);
                    }
                    return action.run(state);
                }
                return null;
            } finally {
                scope.popFrame();
            }
        }
    }
}
