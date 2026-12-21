package com.mcfjit.frontend.packrat.core;

import java.util.Objects;

/**
 * Typed identifier for a grammar rule or a {@link Scope} binding.
 *
 * @param <T> the value type produced by the rule or stored under this key in {@link Scope}
 */
public record Atom<T>(String name) {
    public Atom {
        Objects.requireNonNull(name, "name");
    }

    public static <T> Atom<T> of(String name) {
        return new Atom<>(name);
    }

    @Override
    public String toString() {
        return "<" + name + ">";
    }
}
