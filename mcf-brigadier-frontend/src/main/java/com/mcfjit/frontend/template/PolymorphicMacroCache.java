package com.mcfjit.frontend.template;

import com.mcfjit.frontend.McArgUnpacker;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.context.ContextChain;
import com.mojang.brigadier.tree.RootCommandNode;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * Bounded per-callsite polymorphic inline cache (IC) for structural/keyword macros such as
 * {@code $scoreboard players $(op) @s obj $(val)} or {@code $$(cmd) @s ...} (ADR-1 &amp; ADR-7).
 * <p>
 * Substitutes ONLY the structural variable(s) (preserving all value variables like {@code $(val)}),
 * parses the specialized template with {@link TemplateCommandParser}, and caches the resulting
 * {@link TemplateContextChain} in a strictly bounded LRU table (default capacity {@code 8}).
 * <p>
 * Negative results (unspecializable structural keys) are also cached within the same bounded table
 * so repeated calls with unsupported structural variants do not re-run backtracking.
 */
public final class PolymorphicMacroCache<S> {

    public static final int DEFAULT_MAX_ENTRIES = 8;
    private static final int MAX_STRUCTURAL_VALUE_LEN = 128;

    private final RootCommandNode<S> root;
    private final StringTemplateParser.ParsedTemplate baseTemplate;
    private final List<String> structuralVariables;
    private final TemplateCommandParser parser;
    private final int maxEntries;

    // Strictly bounded LRU cache guarded by monitor lock (maxEntries <= 8 -> tiny, zero unbounded growth).
    // Keyed by (permissionKey, structuralValues) to prevent cross-permission cache poisoning!
    private final LinkedHashMap<CacheKey, CacheEntry<S>> cache;
    private long hits = 0L;
    private long misses = 0L;

    private record CacheKey(Object permissionKey, List<String> structuralValues) {}
    private record CacheEntry<S>(TemplateContextChain<S> chain) {}

    public PolymorphicMacroCache(
            CommandDispatcher<S> dispatcher,
            String rawTemplate,
            List<String> structuralVariables,
            TemplateCommandParser parser,
            int maxEntries
    ) {
        this(Objects.requireNonNull(dispatcher, "dispatcher").getRoot(),
                rawTemplate, structuralVariables, parser, maxEntries);
    }

    public PolymorphicMacroCache(
            RootCommandNode<S> root,
            String rawTemplate,
            List<String> structuralVariables,
            TemplateCommandParser parser,
            int maxEntries
    ) {
        this.root = Objects.requireNonNull(root, "root");
        this.baseTemplate = StringTemplateParser.parse(Objects.requireNonNull(rawTemplate, "rawTemplate"));
        this.structuralVariables = List.copyOf(Objects.requireNonNull(structuralVariables, "structuralVariables"));
        if (this.structuralVariables.isEmpty()) {
            throw new IllegalArgumentException("structuralVariables must not be empty");
        }
        this.parser = Objects.requireNonNull(parser, "parser");
        if (maxEntries < 1) {
            throw new IllegalArgumentException("maxEntries must be >= 1");
        }
        this.maxEntries = maxEntries;
        this.cache = new LinkedHashMap<>(Math.min(maxEntries, 16), 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<CacheKey, CacheEntry<S>> eldest) {
                return size() > PolymorphicMacroCache.this.maxEntries;
            }
        };
    }

    /**
     * Automatically discovers structural variable(s) for {@code rawTemplate} against {@code dispatcher}
     * and creates a bounded cache with {@link #DEFAULT_MAX_ENTRIES}. Returns {@link Optional#empty()}
     * if no structural variable can be identified.
     */
    public static <S> Optional<PolymorphicMacroCache<S>> createAuto(
            CommandDispatcher<S> dispatcher,
            String rawTemplate,
            S compileSource,
            McArgUnpacker unpacker
    ) {
        return createAuto(dispatcher, rawTemplate, compileSource, unpacker, new TemplateCommandParser(), DEFAULT_MAX_ENTRIES);
    }

    public static <S> Optional<PolymorphicMacroCache<S>> createAuto(
            CommandDispatcher<S> dispatcher,
            String rawTemplate,
            S compileSource,
            McArgUnpacker unpacker,
            TemplateCommandParser parser,
            int maxEntries
    ) {
        List<String> structural = parser.findStructuralVariables(dispatcher, rawTemplate, compileSource, unpacker);
        if (structural.isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(new PolymorphicMacroCache<>(dispatcher, rawTemplate, structural, parser, maxEntries));
    }

    public List<String> structuralVariables() { return structuralVariables; }
    public String rawTemplate() { return baseTemplate.rawTemplate(); }
    public int maxEntries() { return maxEntries; }

    public synchronized int size() { return cache.size(); }
    public synchronized long hits() { return hits; }
    public synchronized long misses() { return misses; }

    /** Pre-resolves structural variable slot indices against {@code fnParamNames} once. */
    public int[] resolveStructuralParamSlots(List<String> fnParamNames) {
        int n = structuralVariables.size();
        int[] slots = new int[n];
        for (int i = 0; i < n; i++) {
            slots[i] = fnParamNames != null ? fnParamNames.indexOf(structuralVariables.get(i)) : -1;
        }
        return slots;
    }

    /**
     * Zero-{@code MacroArgMapView} indexed lookup/specialization keyed strictly by structural variables
     * only (never by high-cardinality data variables).
     */
    public Optional<TemplateContextChain<S>> lookupOrSpecializeIndexed(
            Object[] macroArgs,
            int[] structuralParamSlots,
            S compileSource,
            McArgUnpacker unpacker,
            Object permissionKey
    ) {
        Objects.requireNonNull(unpacker, "unpacker");
        if (macroArgs == null || structuralParamSlots == null
                || structuralParamSlots.length != structuralVariables.size()) {
            return Optional.empty();
        }
        int n = structuralVariables.size();
        List<String> values = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            int slot = structuralParamSlots[i];
            if (slot < 0 || slot >= macroArgs.length) return Optional.empty();
            Object raw = macroArgs[slot];
            if (raw == null) return Optional.empty();
            String val = unpacker.stringifyVanillaTag(raw);
            if (!isSafeStructuralValue(val)) {
                return Optional.empty();
            }
            values.add(val);
        }
        Object effPermKey = permissionKey != null
                ? permissionKey
                : unpacker.permissionCacheKey(compileSource);
        if (effPermKey == null) {
            effPermKey = defaultPermissionKey(compileSource);
        }
        CacheKey cacheKey = new CacheKey(effPermKey, List.copyOf(values));

        synchronized (this) {
            CacheEntry<S> existing = cache.get(cacheKey);
            if (existing != null) {
                hits++;
                return Optional.ofNullable(existing.chain());
            }
            misses++;
        }

        Map<String, String> subst = new LinkedHashMap<>(n);
        for (int i = 0; i < n; i++) {
            subst.put(structuralVariables.get(i), values.get(i));
        }
        String specializedTemplate = baseTemplate.substitutePartial(subst);
        Optional<TemplateContextChain<S>> parsed = parser.parse(root, specializedTemplate, compileSource, unpacker);
        CacheEntry<S> entry = new CacheEntry<>(parsed.orElse(null));

        synchronized (this) {
            cache.putIfAbsent(cacheKey, entry);
        }
        return parsed;
    }

    /**
     * Looks up or specializes the {@link TemplateContextChain} for the current structural variable
     * values in {@code macroArgs}. Returns {@link Optional#empty()} if any structural variable is
     * missing, fails safety checks, or does not specialize to a unique Brigadier command path.
     */
    public Optional<TemplateContextChain<S>> lookupOrSpecialize(
            Map<String, Object> macroArgs,
            S compileSource,
            McArgUnpacker unpacker
    ) {
        return lookupOrSpecialize(macroArgs, compileSource, unpacker, null);
    }

    /**
     * Looks up or specializes the {@link TemplateContextChain} keyed by {@code (permissionKey, structuralValues)}
     * to prevent cross-permission cache poisoning across command sources with different privileges.
     */
    public Optional<TemplateContextChain<S>> lookupOrSpecialize(
            Map<String, Object> macroArgs,
            S compileSource,
            McArgUnpacker unpacker,
            Object permissionKey
    ) {
        Objects.requireNonNull(unpacker, "unpacker");
        if (macroArgs == null) return Optional.empty();

        List<String> values = new ArrayList<>(structuralVariables.size());
        Map<String, String> subst = new LinkedHashMap<>(structuralVariables.size());
        for (String varName : structuralVariables) {
            Object raw = macroArgs.get(varName);
            if (raw == null) return Optional.empty();
            String val = unpacker.stringifyVanillaTag(raw);
            if (!isSafeStructuralValue(val)) {
                return Optional.empty();
            }
            values.add(val);
            subst.put(varName, val);
        }
        Object effPermKey = permissionKey != null
                ? permissionKey
                : (unpacker != null ? unpacker.permissionCacheKey(compileSource) : null);
        if (effPermKey == null) {
            effPermKey = defaultPermissionKey(compileSource);
        }
        CacheKey cacheKey = new CacheKey(effPermKey, List.copyOf(values));

        synchronized (this) {
            CacheEntry<S> existing = cache.get(cacheKey);
            if (existing != null) {
                hits++;
                return Optional.ofNullable(existing.chain());
            }
            misses++;
        }

        // Specialize outside the cache lock (TemplateCommandParser is read-only over Brigadier root).
        String specializedTemplate = baseTemplate.substitutePartial(subst);
        Optional<TemplateContextChain<S>> parsed = parser.parse(root, specializedTemplate, compileSource, unpacker);
        CacheEntry<S> entry = new CacheEntry<>(parsed.orElse(null));

        synchronized (this) {
            cache.putIfAbsent(cacheKey, entry);
        }
        return parsed;
    }

    /**
     * Convenience helper combining {@link #lookupOrSpecialize} + {@link TemplateContextChain#instantiate}.
     * Returns {@code null} on any fallback condition so the caller delegates to Vanilla {@code StringTemplate}.
     */
    public ContextChain<S> instantiate(S source, Map<String, Object> macroArgs, McArgUnpacker unpacker) {
        return instantiate(source, macroArgs, unpacker, null);
    }

    /**
     * Permission-scoped convenience helper combining {@link #lookupOrSpecialize(Map, Object, McArgUnpacker, Object)}
     * + {@link TemplateContextChain#instantiate}.
     */
    public ContextChain<S> instantiate(
            S source,
            Map<String, Object> macroArgs,
            McArgUnpacker unpacker,
            Object permissionKey
    ) {
        Optional<TemplateContextChain<S>> specialized = lookupOrSpecialize(macroArgs, source, unpacker, permissionKey);
        return specialized.map(chain -> chain.instantiate(source, macroArgs, unpacker)).orElse(null);
    }

    private static Object defaultPermissionKey(Object source) {
        return source != null ? source.getClass() : Integer.valueOf(2);
    }

    private static boolean isSafeStructuralValue(String val) {
        if (val == null || val.isEmpty() || val.length() > MAX_STRUCTURAL_VALUE_LEN) {
            return false;
        }
        if (val.contains("$(")) {
            return false;
        }
        for (int i = 0; i < val.length(); i++) {
            char c = val.charAt(i);
            if (c == '\n' || c == '\r' || c == '\0') {
                return false;
            }
        }
        return true;
    }
}
