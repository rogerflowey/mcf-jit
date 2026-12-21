package com.mcfjit.frontend.packrat.core;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Registry of grammar rules mapping {@link Atom} keys to {@link NamedRule} entries with dense
 * integer {@code ruleId}s ({@code 0 .. ruleCount - 1}) for O(1) hash-free memo table lookups.
 * <p>
 * Supports forward declarations via {@link #forward(Atom)} and {@link #named(Atom)} to construct
 * recursive or mutually recursive grammars.
 *
 * @param <S> input stream type
 */
public final class Dictionary<S> {

    private final Map<Atom<?>, Entry<S, ?>> entriesByAtom = new HashMap<>();
    private final List<Entry<S, ?>> entriesById = new ArrayList<>();

    public <T> NamedRule<S, T> put(Atom<T> name, Rule<S, T> rule) {
        Objects.requireNonNull(name, "name");
        Objects.requireNonNull(rule, "rule");
        Entry<S, T> entry = getOrCreateEntry(name);
        if (entry.value != null) {
            throw new IllegalStateException("Rule already bound for atom: " + name);
        }
        entry.value = rule;
        return entry;
    }

    public <T> NamedRule<S, T> put(Atom<T> name, Term<S> term, Rule.SimpleRuleAction<S, T> action) {
        return put(name, Rule.fromTerm(term, action));
    }

    public <T> NamedRule<S, T> putComplex(Atom<T> name, Term<S> term, Rule.RuleAction<S, T> action) {
        return put(name, Rule.fromTerm(term, action));
    }

    /** Returns an existing or newly allocated forward-reference {@link NamedRule} for {@code name}. */
    public <T> NamedRule<S, T> forward(Atom<T> name) {
        Objects.requireNonNull(name, "name");
        return getOrCreateEntry(name);
    }

    /** Returns a {@link Term} that invokes the rule named {@code name} and binds its value under {@code name}. */
    public <T> Term<S> named(Atom<T> name) {
        return Term.named(forward(name));
    }

    /**
     * Returns a {@link Term} that invokes the rule named {@code ruleName} and binds its value into
     * {@link Scope} under {@code aliasName}.
     */
    public <T> Term<S> namedWithAlias(Atom<T> ruleName, Atom<T> aliasName) {
        return Term.named(forward(ruleName), aliasName);
    }

    /** Returns the bound {@link NamedRule} for {@code name}, or {@code null} if unregistered or unbound. */
    @SuppressWarnings("unchecked")
    public <T> NamedRule<S, T> getOrNull(Atom<T> name) {
        Objects.requireNonNull(name, "name");
        Entry<S, T> entry = (Entry<S, T>) entriesByAtom.get(name);
        return (entry != null && entry.value != null) ? entry : null;
    }

    /** Returns the bound {@link NamedRule} for {@code name}, throwing if unregistered or unbound. */
    @SuppressWarnings("unchecked")
    public <T> NamedRule<S, T> getOrThrow(Atom<T> name) {
        Objects.requireNonNull(name, "name");
        Entry<S, T> entry = (Entry<S, T>) entriesByAtom.get(name);
        if (entry == null) {
            throw new IllegalStateException("No rule registered for atom: " + name);
        }
        if (entry.value == null) {
            throw new IllegalStateException("Rule forward-declared but not bound for atom: " + name);
        }
        return entry;
    }

    /** Verifies that every registered (including forward-referenced) rule has been bound. */
    public void checkAllBound() {
        List<Atom<?>> unbound = null;
        for (Entry<S, ?> entry : entriesById) {
            if (entry.value == null) {
                if (unbound == null) {
                    unbound = new ArrayList<>();
                }
                unbound.add(entry.name);
            }
        }
        if (unbound != null) {
            throw new IllegalStateException("Unbound grammar rules: " + unbound);
        }
    }

    public int ruleCount() {
        return entriesById.size();
    }

    public NamedRule<S, ?> ruleById(int ruleId) {
        return entriesById.get(ruleId);
    }

    @SuppressWarnings("unchecked")
    private <T> Entry<S, T> getOrCreateEntry(Atom<T> name) {
        Entry<S, T> existing = (Entry<S, T>) entriesByAtom.get(name);
        if (existing != null) {
            return existing;
        }
        Entry<S, T> created = new Entry<>(name, entriesById.size());
        entriesByAtom.put(name, created);
        entriesById.add(created);
        return created;
    }

    private static final class Entry<S, T> implements NamedRule<S, T> {
        private final Atom<T> name;
        private final int ruleId;
        private Rule<S, T> value;

        Entry(Atom<T> name, int ruleId) {
            this.name = name;
            this.ruleId = ruleId;
        }

        @Override
        public Atom<T> name() {
            return name;
        }

        @Override
        public int ruleId() {
            return ruleId;
        }

        @Override
        public Rule<S, T> value() {
            Rule<S, T> bound = this.value;
            if (bound == null) {
                throw new IllegalStateException("Rule not bound: " + name);
            }
            return bound;
        }

        @Override
        public String toString() {
            return "NamedRule[" + ruleId + ":" + name + "]";
        }
    }
}
