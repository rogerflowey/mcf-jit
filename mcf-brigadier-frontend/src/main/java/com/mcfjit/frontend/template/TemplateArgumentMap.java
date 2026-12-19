package com.mcfjit.frontend.template;

import com.mojang.brigadier.context.ParsedArgument;

import java.util.AbstractMap;
import java.util.AbstractSet;
import java.util.Arrays;
import java.util.Iterator;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.Set;

/**
 * Lightweight zero-{@code HashMap} argument map for parametric Brigadier {@code CommandContext}
 * instantiation (ADR-2).
 * <p>
 * Backed by immutable shared {@code String[] keys}, {@code ParsedArgument[] staticValues},
 * {@code int[] keyToDynamicSlot}, plus a tiny per-call {@code ParsedArgument[] dynamicSlotValues}
 * array (or {@code null} when a stage has zero dynamic arguments, allowing reuse of the immutable
 * template instance with zero allocation).
 */
public final class TemplateArgumentMap<S> extends AbstractMap<String, ParsedArgument<S, ?>> {

    private static final String[] EMPTY_KEYS = new String[0];
    @SuppressWarnings("rawtypes")
    private static final ParsedArgument[] EMPTY_ARGS = new ParsedArgument[0];
    private static final int[] EMPTY_SLOTS = new int[0];

    @SuppressWarnings("unchecked")
    private static final TemplateArgumentMap<?> EMPTY_INSTANCE =
            new TemplateArgumentMap<>(EMPTY_KEYS, (ParsedArgument<Object, ?>[]) EMPTY_ARGS,
                    EMPTY_SLOTS, (ParsedArgument<Object, ?>[]) EMPTY_ARGS);

    private final String[] keys;
    private final ParsedArgument<S, ?>[] staticValues;
    private final int[] keyToDynamicSlot;
    private final ParsedArgument<S, ?>[] dynamicSlotValues;

    @SuppressWarnings("unchecked")
    public static <S> TemplateArgumentMap<S> empty() {
        return (TemplateArgumentMap<S>) EMPTY_INSTANCE;
    }

    /**
     * Creates a static/template map descriptor.
     *
     * @param keys             ordered argument names
     * @param staticValues     parsed static argument at index {@code i}, or {@code null} if dynamic
     * @param keyToDynamicSlot index into {@code dynamicSlotValues} for dynamic key {@code i}, or {@code -1} if static
     */
    @SuppressWarnings("unchecked")
    public static <S> TemplateArgumentMap<S> createTemplate(
            String[] keys,
            ParsedArgument<S, ?>[] staticValues,
            int[] keyToDynamicSlot
    ) {
        Objects.requireNonNull(keys, "keys");
        Objects.requireNonNull(staticValues, "staticValues");
        Objects.requireNonNull(keyToDynamicSlot, "keyToDynamicSlot");
        if (keys.length == 0) {
            return empty();
        }
        if (keys.length != staticValues.length || keys.length != keyToDynamicSlot.length) {
            throw new IllegalArgumentException("Array lengths must match");
        }
        return new TemplateArgumentMap<>(
                Arrays.copyOf(keys, keys.length),
                Arrays.copyOf(staticValues, staticValues.length),
                Arrays.copyOf(keyToDynamicSlot, keyToDynamicSlot.length),
                (ParsedArgument<S, ?>[]) EMPTY_ARGS
        );
    }

    private TemplateArgumentMap(
            String[] keys,
            ParsedArgument<S, ?>[] staticValues,
            int[] keyToDynamicSlot,
            ParsedArgument<S, ?>[] dynamicSlotValues
    ) {
        this.keys = keys;
        this.staticValues = staticValues;
        this.keyToDynamicSlot = keyToDynamicSlot;
        this.dynamicSlotValues = dynamicSlotValues;
    }

    /**
     * Returns a bound map sharing the immutable static arrays and referencing {@code boundDynamicValues}
     * with ZERO {@code HashMap} allocation.
     */
    public TemplateArgumentMap<S> withDynamicValues(ParsedArgument<S, ?>[] boundDynamicValues) {
        Objects.requireNonNull(boundDynamicValues, "boundDynamicValues");
        return new TemplateArgumentMap<>(keys, staticValues, keyToDynamicSlot, boundDynamicValues);
    }

    @Override
    public int size() {
        return keys.length;
    }

    @Override
    public boolean isEmpty() {
        return keys.length == 0;
    }

    @Override
    public boolean containsKey(Object key) {
        if (!(key instanceof String s)) return false;
        for (int i = 0; i < keys.length; i++) {
            if (keys[i].equals(s)) {
                return valueAt(i) != null;
            }
        }
        return false;
    }

    @Override
    public ParsedArgument<S, ?> get(Object key) {
        if (!(key instanceof String s)) return null;
        for (int i = 0; i < keys.length; i++) {
            if (keys[i].equals(s)) {
                return valueAt(i);
            }
        }
        return null;
    }

    private ParsedArgument<S, ?> valueAt(int idx) {
        int dynSlot = keyToDynamicSlot[idx];
        if (dynSlot >= 0) {
            return dynSlot < dynamicSlotValues.length ? dynamicSlotValues[dynSlot] : null;
        }
        return staticValues[idx];
    }

    @Override
    public Set<Entry<String, ParsedArgument<S, ?>>> entrySet() {
        return new AbstractSet<>() {
            @Override
            public int size() {
                return keys.length;
            }

            @Override
            public Iterator<Entry<String, ParsedArgument<S, ?>>> iterator() {
                return new Iterator<>() {
                    private int cursor = 0;

                    @Override
                    public boolean hasNext() {
                        return cursor < keys.length;
                    }

                    @Override
                    public Entry<String, ParsedArgument<S, ?>> next() {
                        if (cursor >= keys.length) throw new NoSuchElementException();
                        int idx = cursor++;
                        return new SimpleImmutableEntry<>(keys[idx], valueAt(idx));
                    }
                };
            }
        };
    }
}
