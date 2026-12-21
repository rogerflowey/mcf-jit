package com.mcfjit.frontend.packrat.core;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Composable PEG parsing expression matching against a {@link ParseState}, binding captured values
 * into {@link Scope} and obeying cut semantics via {@link Control}.
 *
 * @param <S> input stream type
 */
@FunctionalInterface
public interface Term<S> {

    Empty<?> EMPTY_INSTANCE = new Empty<>();
    Cut<?> CUT_INSTANCE = new Cut<>();

    boolean parse(ParseState<S> state, Scope scope, Control control);

    @SuppressWarnings("unchecked")
    static <S> Term<S> empty() {
        return (Term<S>) EMPTY_INSTANCE;
    }

    static <S> Term<S> fail(String reason) {
        Objects.requireNonNull(reason, "reason");
        return new Fail<>(reason);
    }

    @SuppressWarnings("unchecked")
    static <S> Term<S> cut() {
        return (Term<S>) CUT_INSTANCE;
    }

    static <S, T> Term<S> marker(Atom<T> name, T value) {
        Objects.requireNonNull(name, "name");
        return new Marker<>(name, value);
    }

    static <S, T> Term<S> named(NamedRule<S, T> rule) {
        Objects.requireNonNull(rule, "rule");
        return new Reference<>(rule, rule.name());
    }

    static <S, T> Term<S> named(NamedRule<S, T> rule, Atom<T> targetName) {
        Objects.requireNonNull(rule, "rule");
        Objects.requireNonNull(targetName, "targetName");
        return new Reference<>(rule, targetName);
    }

    static <S> Term<S> ignore(NamedRule<S, ?> rule) {
        Objects.requireNonNull(rule, "rule");
        return new Ignore<>(rule);
    }

    @SafeVarargs
    static <S> Term<S> sequence(Term<S>... elements) {
        Objects.requireNonNull(elements, "elements");
        if (elements.length == 0) {
            return empty();
        }
        if (elements.length == 1) {
            return Objects.requireNonNull(elements[0], "elements[0]");
        }
        Term<S>[] copy = elements.clone();
        for (int i = 0; i < copy.length; i++) {
            Objects.requireNonNull(copy[i], "elements[" + i + "]");
        }
        return new Sequence<>(copy);
    }

    @SuppressWarnings("unchecked")
    static <S> Term<S> sequence(List<? extends Term<S>> elements) {
        Objects.requireNonNull(elements, "elements");
        if (elements.isEmpty()) {
            return empty();
        }
        if (elements.size() == 1) {
            return Objects.requireNonNull(elements.getFirst(), "elements[0]");
        }
        Term<S>[] array = elements.toArray(Term[]::new);
        for (int i = 0; i < array.length; i++) {
            Objects.requireNonNull(array[i], "elements[" + i + "]");
        }
        return new Sequence<>(array);
    }

    @SafeVarargs
    static <S> Term<S> alternative(Term<S>... elements) {
        Objects.requireNonNull(elements, "elements");
        if (elements.length == 0) {
            return fail("empty alternative");
        }
        Term<S>[] copy = elements.clone();
        for (int i = 0; i < copy.length; i++) {
            Objects.requireNonNull(copy[i], "elements[" + i + "]");
        }
        return new Alternative<>(copy);
    }

    @SuppressWarnings("unchecked")
    static <S> Term<S> alternative(List<? extends Term<S>> elements) {
        Objects.requireNonNull(elements, "elements");
        if (elements.isEmpty()) {
            return fail("empty alternative");
        }
        Term<S>[] array = elements.toArray(Term[]::new);
        for (int i = 0; i < array.length; i++) {
            Objects.requireNonNull(array[i], "elements[" + i + "]");
        }
        return new Alternative<>(array);
    }

    static <S> Term<S> optional(Term<S> element) {
        return new OptionalTerm<>(Objects.requireNonNull(element, "element"));
    }

    static <S, T> Term<S> repeated(NamedRule<S, T> element, Atom<List<T>> listName) {
        return repeated(element, listName, 0);
    }

    static <S, T> Term<S> repeated(NamedRule<S, T> element, Atom<List<T>> listName, int minRepetitions) {
        Objects.requireNonNull(element, "element");
        Objects.requireNonNull(listName, "listName");
        if (minRepetitions < 0) {
            throw new IllegalArgumentException("minRepetitions must be >= 0, got " + minRepetitions);
        }
        return new Repeated<>(element, listName, minRepetitions);
    }

    static <S, T> Term<S> repeatedWithSeparator(
            NamedRule<S, T> element,
            Atom<List<T>> listName,
            Term<S> separator
    ) {
        return repeatedWithSeparator(element, listName, separator, 0, false);
    }

    static <S, T> Term<S> repeatedWithSeparator(
            NamedRule<S, T> element,
            Atom<List<T>> listName,
            Term<S> separator,
            int minRepetitions,
            boolean allowTrailingSeparator
    ) {
        Objects.requireNonNull(element, "element");
        Objects.requireNonNull(listName, "listName");
        Objects.requireNonNull(separator, "separator");
        if (minRepetitions < 0) {
            throw new IllegalArgumentException("minRepetitions must be >= 0, got " + minRepetitions);
        }
        return new RepeatedWithSeparator<>(element, listName, separator, minRepetitions, allowTrailingSeparator);
    }

    static <S> Term<S> positiveLookahead(Term<S> element) {
        return new PositiveLookahead<>(Objects.requireNonNull(element, "element"));
    }

    static <S> Term<S> negativeLookahead(Term<S> element) {
        return new NegativeLookahead<>(Objects.requireNonNull(element, "element"));
    }

    record Empty<S>() implements Term<S> {
        @Override
        public boolean parse(ParseState<S> state, Scope scope, Control control) {
            return true;
        }
    }

    record Cut<S>() implements Term<S> {
        @Override
        public boolean parse(ParseState<S> state, Scope scope, Control control) {
            control.cut();
            return true;
        }
    }

    record Ignore<S>(NamedRule<S, ?> rule) implements Term<S> {
        public Ignore {
            Objects.requireNonNull(rule, "rule");
        }

        @Override
        public boolean parse(ParseState<S> state, Scope scope, Control control) {
            return state.parse(rule) != null;
        }
    }

    record Fail<S>(String reason) implements Term<S> {
        @Override
        public boolean parse(ParseState<S> state, Scope scope, Control control) {
            return false;
        }
    }

    record Marker<S, T>(Atom<T> name, T value) implements Term<S> {
        @Override
        public boolean parse(ParseState<S> state, Scope scope, Control control) {
            scope.put(name, value);
            return true;
        }
    }

    record Reference<S, T>(NamedRule<S, T> rule, Atom<T> targetName) implements Term<S> {
        @Override
        public boolean parse(ParseState<S> state, Scope scope, Control control) {
            T parsed = state.parse(rule);
            if (parsed == null) {
                return false;
            }
            scope.put(targetName, parsed);
            return true;
        }
    }

    final class Sequence<S> implements Term<S> {
        private final Term<S>[] elements;
        private final List<Term<S>> elementsView;

        Sequence(Term<S>[] elements) {
            this.elements = elements;
            this.elementsView = List.of(elements);
        }

        /** Read-only view of sequence elements for grammar introspection / spine compilers. */
        public List<Term<S>> elements() {
            return elementsView;
        }

        @Override
        public boolean parse(ParseState<S> state, Scope scope, Control control) {
            int mark = state.mark();
            scope.splitFrame();
            for (Term<S> element : elements) {
                if (!element.parse(state, scope, control)) {
                    state.restore(mark);
                    scope.popFrame();
                    return false;
                }
            }
            scope.mergeFrame();
            return true;
        }
    }

    final class Alternative<S> implements Term<S> {
        private final Term<S>[] elements;
        private final List<Term<S>> elementsView;

        Alternative(Term<S>[] elements) {
            this.elements = elements;
            this.elementsView = List.of(elements);
        }

        /** Read-only view of ordered choice alternatives for grammar introspection / spine compilers. */
        public List<Term<S>> elements() {
            return elementsView;
        }

        @Override
        public boolean parse(ParseState<S> state, Scope scope, Control control) {
            Control childControl = state.acquireControl();
            try {
                int mark = state.mark();
                scope.splitFrame();
                for (Term<S> element : elements) {
                    if (element.parse(state, scope, childControl)) {
                        scope.mergeFrame();
                        return true;
                    }
                    scope.clearFrameValues();
                    state.restore(mark);
                    if (childControl.hasCut()) {
                        break;
                    }
                }
                scope.popFrame();
                return false;
            } finally {
                state.releaseControl();
            }
        }
    }

    record OptionalTerm<S>(Term<S> element) implements Term<S> {
        @Override
        public boolean parse(ParseState<S> state, Scope scope, Control control) {
            Control childControl = state.acquireControl();
            try {
                int mark = state.mark();
                scope.splitFrame();
                if (element.parse(state, scope, childControl)) {
                    scope.mergeFrame();
                    return true;
                }
                scope.popFrame();
                state.restore(mark);
                return !childControl.hasCut();
            } finally {
                state.releaseControl();
            }
        }
    }

    record Repeated<S, T>(NamedRule<S, T> element, Atom<List<T>> listName, int minRepetitions) implements Term<S> {
        @Override
        public boolean parse(ParseState<S> state, Scope scope, Control control) {
            int startMark = state.mark();
            List<T> results = new ArrayList<>();
            while (true) {
                int iterMark = state.mark();
                T value = state.parse(element);
                if (value == null) {
                    break;
                }
                results.add(value);
                if (state.mark() == iterMark) {
                    // Guard against infinite loops on zero-width rules
                    break;
                }
            }
            if (results.size() < minRepetitions) {
                state.restore(startMark);
                return false;
            }
            scope.put(listName, results.isEmpty() ? List.of() : List.copyOf(results));
            return true;
        }
    }

    record RepeatedWithSeparator<S, T>(
            NamedRule<S, T> element,
            Atom<List<T>> listName,
            Term<S> separator,
            int minRepetitions,
            boolean allowTrailingSeparator
    ) implements Term<S> {
        @Override
        public boolean parse(ParseState<S> state, Scope scope, Control control) {
            int startMark = state.mark();
            T first = state.parse(element);
            if (first == null) {
                if (minRepetitions > 0) {
                    state.restore(startMark);
                    return false;
                }
                scope.put(listName, List.of());
                return true;
            }

            List<T> results = new ArrayList<>();
            results.add(first);

            while (true) {
                int afterElemMark = state.mark();
                scope.splitFrame();
                Control sepControl = state.acquireControl();
                boolean sepMatched;
                boolean sepCut;
                try {
                    sepMatched = separator.parse(state, scope, sepControl);
                    sepCut = sepControl.hasCut();
                } finally {
                    state.releaseControl();
                    scope.popFrame();
                }

                if (!sepMatched) {
                    state.restore(afterElemMark);
                    if (sepCut) {
                        state.restore(startMark);
                        return false;
                    }
                    break;
                }

                int afterSepMark = state.mark();
                T next = state.parse(element);
                if (next == null) {
                    if (allowTrailingSeparator) {
                        state.restore(afterSepMark);
                        break;
                    }
                    if (sepCut) {
                        state.restore(startMark);
                        return false;
                    }
                    state.restore(afterElemMark);
                    break;
                }

                results.add(next);
                if (state.mark() == afterElemMark) {
                    // Guard against infinite loops on zero-width element+separator
                    break;
                }
            }

            if (results.size() < minRepetitions) {
                state.restore(startMark);
                return false;
            }
            scope.put(listName, List.copyOf(results));
            return true;
        }
    }

    record PositiveLookahead<S>(Term<S> element) implements Term<S> {
        @Override
        public boolean parse(ParseState<S> state, Scope scope, Control control) {
            int mark = state.mark();
            scope.splitFrame();
            Control childControl = state.acquireControl();
            try {
                return element.parse(state, scope, childControl);
            } finally {
                state.releaseControl();
                state.restore(mark);
                scope.popFrame();
            }
        }
    }

    record NegativeLookahead<S>(Term<S> element) implements Term<S> {
        @Override
        public boolean parse(ParseState<S> state, Scope scope, Control control) {
            int mark = state.mark();
            scope.splitFrame();
            Control childControl = state.acquireControl();
            try {
                return !element.parse(state, scope, childControl);
            } finally {
                state.releaseControl();
                state.restore(mark);
                scope.popFrame();
            }
        }
    }
}
