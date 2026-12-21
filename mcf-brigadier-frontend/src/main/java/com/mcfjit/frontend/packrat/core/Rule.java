package com.mcfjit.frontend.packrat.core;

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
