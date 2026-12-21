package com.mcfjit.frontend.packrat.macro;

import com.mcfjit.frontend.McArgUnpacker;
import com.mcfjit.frontend.packrat.core.Grammar;
import com.mcfjit.frontend.packrat.core.TrackedInput;
import com.mcfjit.frontend.template.StringTemplateParser;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.function.BiFunction;
import java.util.function.Function;

/**
 * Context-partitioned wrapper around {@link IncrementalMacroLine} using a bounded access-ordered
 * LRU cache (default max {@value #DEFAULT_MAX_SCOPES} scopes).
 *
 * @param <S> tracked input stream type
 * @param <T> root AST / value type
 * @param <C> external parse context type (e.g. command source / permission scope)
 */
public final class ContextScopedMacroLine<S extends TrackedInput, T, C> {

    public static final int DEFAULT_MAX_SCOPES = 8;

    private static final Object NULL_CONTEXT_KEY = new Object();

    private final Grammar<S, T> grammar;
    private final StringTemplateParser.ParsedTemplate template;
    private final Function<C, Object> contextKeyExtractor;
    private final BiFunction<String, C, S> inputFactory;
    private final int maxScopes;
    private final int maxFrontierEntries;
    private final int maxShapes;
    private final int promotionThreshold;
    private final LinkedHashMap<Object, IncrementalMacroLine<S, T>> scopes;

    public ContextScopedMacroLine(
            Grammar<S, T> grammar,
            StringTemplateParser.ParsedTemplate template,
            Function<C, Object> contextKeyExtractor,
            BiFunction<String, C, S> inputFactory
    ) {
        this(
                grammar,
                template,
                contextKeyExtractor,
                inputFactory,
                DEFAULT_MAX_SCOPES,
                PolymorphicSpineCache.DEFAULT_MAX_FRONTIER_ENTRIES,
                PolymorphicSpineCache.DEFAULT_MAX_SHAPES,
                PolymorphicSpineCache.DEFAULT_PROMOTION_THRESHOLD
        );
    }

    public ContextScopedMacroLine(
            Grammar<S, T> grammar,
            StringTemplateParser.ParsedTemplate template,
            Function<C, Object> contextKeyExtractor,
            BiFunction<String, C, S> inputFactory,
            int maxScopes,
            int maxFrontierEntries,
            int maxShapes
    ) {
        this(
                grammar,
                template,
                contextKeyExtractor,
                inputFactory,
                maxScopes,
                maxFrontierEntries,
                maxShapes,
                PolymorphicSpineCache.DEFAULT_PROMOTION_THRESHOLD
        );
    }

    public ContextScopedMacroLine(
            Grammar<S, T> grammar,
            StringTemplateParser.ParsedTemplate template,
            Function<C, Object> contextKeyExtractor,
            BiFunction<String, C, S> inputFactory,
            int maxScopes,
            int maxFrontierEntries,
            int maxShapes,
            int promotionThreshold
    ) {
        this.grammar = Objects.requireNonNull(grammar, "grammar");
        this.template = Objects.requireNonNull(template, "template");
        this.contextKeyExtractor = Objects.requireNonNull(contextKeyExtractor, "contextKeyExtractor");
        this.inputFactory = Objects.requireNonNull(inputFactory, "inputFactory");
        if (maxScopes <= 0) {
            throw new IllegalArgumentException("maxScopes must be >= 1, got " + maxScopes);
        }
        this.maxScopes = maxScopes;
        this.maxFrontierEntries = maxFrontierEntries;
        this.maxShapes = maxShapes;
        this.promotionThreshold = promotionThreshold;
        this.scopes = new LinkedHashMap<>(Math.min(16, maxScopes * 2), 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<Object, IncrementalMacroLine<S, T>> eldest) {
                return size() > ContextScopedMacroLine.this.maxScopes;
            }
        };
    }

    /** Convenience factory partitioning by {@link McArgUnpacker#permissionCacheKey(Object)}. */
    public static <S extends TrackedInput, T, C> ContextScopedMacroLine<S, T, C> forPermissionScope(
            Grammar<S, T> grammar,
            StringTemplateParser.ParsedTemplate template,
            McArgUnpacker unpacker,
            BiFunction<String, C, S> inputFactory
    ) {
        Objects.requireNonNull(unpacker, "unpacker");
        return new ContextScopedMacroLine<>(grammar, template, unpacker::permissionCacheKey, inputFactory);
    }

    public MacroParseOutcome<T> evaluate(Map<String, String> values, C context) {
        Objects.requireNonNull(values, "values");
        return evaluate(values::get, context);
    }

    public MacroParseOutcome<T> evaluate(Function<String, String> valueResolver, C context) {
        return evaluateWithOptionalTrace(valueResolver, context, false, null);
    }

    public synchronized MacroParseOutcome<T> evaluateWithOptionalTrace(
            Function<String, String> valueResolver,
            C context,
            boolean forceTrace,
            IncrementalMacroLine.TraceSink<T> traceSink
    ) {
        Objects.requireNonNull(valueResolver, "valueResolver");
        Object rawKey = contextKeyExtractor.apply(context);
        Object cacheKey = rawKey != null ? rawKey : NULL_CONTEXT_KEY;

        IncrementalMacroLine<S, T> line = scopes.get(cacheKey);
        if (line == null) {
            line = new IncrementalMacroLine<>(
                    grammar,
                    template,
                    maxFrontierEntries,
                    maxShapes,
                    promotionThreshold
            );
            scopes.put(cacheKey, line);
        }
        return line.evaluateWithOptionalTrace(
                valueResolver,
                text -> inputFactory.apply(text, context),
                forceTrace,
                traceSink
        );
    }

    public synchronized int activeScopeCount() { return scopes.size(); }
    public int maxScopes() { return maxScopes; }

    public synchronized IncrementalMacroLine<S, T> lineForKey(Object contextKey) {
        Object cacheKey = contextKey != null ? contextKey : NULL_CONTEXT_KEY;
        return scopes.get(cacheKey);
    }

    public StringTemplateParser.ParsedTemplate template() { return template; }

    /** Releases any retained incremental Packrat state / {@code MemoTable} for {@code context}'s scope. */
    public synchronized void releaseScope(C context) {
        Object rawKey = contextKeyExtractor.apply(context);
        Object cacheKey = rawKey != null ? rawKey : NULL_CONTEXT_KEY;
        scopes.remove(cacheKey);
    }

    public synchronized void clear() {
        scopes.clear();
    }
}
