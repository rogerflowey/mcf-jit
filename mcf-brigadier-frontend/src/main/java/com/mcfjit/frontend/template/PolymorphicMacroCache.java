package com.mcfjit.frontend.template;

import com.mcfjit.frontend.McArgUnpacker;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.context.ContextChain;
import com.mojang.brigadier.tree.RootCommandNode;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLongFieldUpdater;

/**
 * Stage 1 bounded per-callsite polymorphic inline cache (IC) for structural/keyword macros such as
 * {@code $scoreboard players $(op) @s obj $(val)} or {@code $$(cmd) @s ...} (ADR-1, ADR-7, Battle C3).
 * <p>
 * Substitutes ONLY the structural variable(s) (preserving all value variables like {@code $(val)}),
 * parses the specialized template with {@link TemplateCommandParser}, and caches the resulting
 * {@link TemplateContextChain} in a strictly bounded LRU table (default capacity {@code 32}).
 * <p>
 * Battle C3 lock-free fast path: when {@code structuralVariables.size() == 1} (the dominant case),
 * cache hits probe an immutable volatile snapshot array ({@link #fastSnapshot}) with ZERO
 * {@code ArrayList}, ZERO {@code LinkedHashMap}, ZERO {@code List.copyOf}, ZERO {@code CacheKey},
 * and ZERO {@code synchronized} contention!
 * <p>
 * Negative results (unspecializable structural keys) are also cached within the same bounded table
 * so repeated calls with unsupported structural variants do not re-run backtracking.
 */
public final class PolymorphicMacroCache<S> {

    public static final int DEFAULT_MAX_ENTRIES = 32;
    private static final int MAX_STRUCTURAL_VALUE_LEN = 128;

    private static final AtomicLongFieldUpdater<PolymorphicMacroCache> FAST_HITS_UPDATER =
            AtomicLongFieldUpdater.newUpdater(PolymorphicMacroCache.class, "fastHits");
    private static final Object NULL_SOURCE_PERM_KEY = new Object();

    private final RootCommandNode<S> root;
    private final StringTemplateParser.ParsedTemplate baseTemplate;
    private final List<String> structuralVariables;
    /** Non-null when {@code structuralVariables.size() == 1}, enabling lock-free zero-alloc hit probes. */
    private final String singleStructuralVar;
    /** True if any literal segment preceding a structural variable ends with {@code '$'}. */
    private final boolean hasPrecedingDollar;
    /** Expected number of macro variable occurrences remaining after substituting all structural variables. */
    private final int expectedRemainingVarOccurrences;
    private final TemplateCommandParser parser;
    private final int maxEntries;

    // Strictly bounded LRU cache guarded by monitor lock (maxEntries <= 32 -> tiny, zero unbounded growth).
    // Keyed by (permissionKey, structuralValues) to prevent cross-permission cache poisoning!
    private final LinkedHashMap<CacheKey, CacheEntry<S>> cache;
    /** Immutable lock-free snapshot (newest-first) for the common 1-structural-variable case. */
    private volatile SingleEntry<S>[] fastSnapshot;
    private volatile long fastHits = 0L;
    private long hits = 0L;
    private long misses = 0L;

    private record CacheKey(Object permissionKey, List<String> structuralValues) {}
    private record CacheEntry<S>(TemplateContextChain<S> chain) {}

    private static final class SingleEntry<S> {
        final Object permKey;
        final String value;
        final TemplateContextChain<S> chain; // null => cached negative entry

        SingleEntry(Object permKey, String value, TemplateContextChain<S> chain) {
            this.permKey = permKey;
            this.value = value;
            this.chain = chain;
        }
    }

    @SuppressWarnings("rawtypes")
    private static final SingleEntry[] EMPTY_SINGLE_SNAPSHOT = new SingleEntry[0];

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

    @SuppressWarnings("unchecked")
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
        this.singleStructuralVar = this.structuralVariables.size() == 1 ? this.structuralVariables.get(0) : null;
        boolean precedingDollar = false;
        int remainingVars = 0;
        List<String> baseVars = this.baseTemplate.variables();
        List<String> baseSegs = this.baseTemplate.segments();
        for (int i = 0; i < baseVars.size(); i++) {
            String varName = baseVars.get(i);
            if (this.structuralVariables.contains(varName)) {
                String segBefore = baseSegs.get(i);
                if (!segBefore.isEmpty() && segBefore.charAt(segBefore.length() - 1) == '$') {
                    precedingDollar = true;
                }
            } else {
                remainingVars++;
            }
        }
        this.hasPrecedingDollar = precedingDollar;
        this.expectedRemainingVarOccurrences = remainingVars;
        this.parser = Objects.requireNonNull(parser, "parser");
        if (maxEntries < 1) {
            throw new IllegalArgumentException("maxEntries must be >= 1");
        }
        this.maxEntries = maxEntries;
        this.cache = new LinkedHashMap<>(Math.min(maxEntries, 32), 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<CacheKey, CacheEntry<S>> eldest) {
                return size() > PolymorphicMacroCache.this.maxEntries;
            }
        };
        this.fastSnapshot = (SingleEntry<S>[]) EMPTY_SINGLE_SNAPSHOT;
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
    public boolean isSingleStructuralVariable() { return singleStructuralVar != null; }
    public String rawTemplate() { return baseTemplate.rawTemplate(); }
    public int maxEntries() { return maxEntries; }

    public synchronized int size() { return cache.size(); }
    public synchronized long hits() { return hits + fastHits; }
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
     * Zero-{@code Optional}, zero-{@code Map}, lock-free indexed lookup/specialization keyed strictly
     * by structural variables (and permission key). Returns {@code null} when unspecializable.
     */
    public TemplateContextChain<S> lookupOrSpecializeChainIndexed(
            Object[] macroArgs,
            int[] structuralParamSlots,
            S compileSource,
            McArgUnpacker unpacker,
            Object permissionKey
    ) {
        Objects.requireNonNull(unpacker, "unpacker");
        if (macroArgs == null || structuralParamSlots == null
                || structuralParamSlots.length != structuralVariables.size()) {
            return null;
        }
        if (singleStructuralVar != null) {
            int slot = structuralParamSlots[0];
            if (slot < 0 || slot >= macroArgs.length) return null;
            Object raw = macroArgs[slot];
            if (raw == null) return null;
            return lookupOrSpecializeSingle(raw, compileSource, unpacker, permissionKey);
        }

        int n = structuralVariables.size();
        List<String> values = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            int slot = structuralParamSlots[i];
            if (slot < 0 || slot >= macroArgs.length) return null;
            Object raw = macroArgs[slot];
            if (raw == null) return null;
            String val = unpacker.stringifyVanillaTag(raw);
            if (!isSafeStructuralValue(val)) {
                return null;
            }
            values.add(val);
        }
        return lookupOrSpecializeMulti(values, compileSource, unpacker, permissionKey);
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
        return Optional.ofNullable(lookupOrSpecializeChainIndexed(
                macroArgs, structuralParamSlots, compileSource, unpacker, permissionKey));
    }

    /**
     * Lock-free zero-allocation single-structural-variable hit path + synchronized miss specialization.
     */
    private TemplateContextChain<S> lookupOrSpecializeSingle(
            Object raw,
            S compileSource,
            McArgUnpacker unpacker,
            Object permissionKey
    ) {
        String val = (raw instanceof String s) ? s : unpacker.stringifyVanillaTag(raw);
        if (!isSafeStructuralValue(val) || (hasPrecedingDollar && val.charAt(0) == '(')) {
            return null;
        }
        Object effPermKey = resolvePermKey(permissionKey, compileSource, unpacker);

        // Lock-free probe over volatile immutable snapshot (ZERO ArrayList/LinkedHashMap/CacheKey/synchronized!)
        SingleEntry<S>[] snap = this.fastSnapshot;
        for (int i = 0, len = snap.length; i < len; i++) {
            SingleEntry<S> e = snap[i];
            if (val.equals(e.value) && Objects.equals(effPermKey, e.permKey)) {
                FAST_HITS_UPDATER.getAndIncrement(this);
                return e.chain;
            }
        }

        CacheKey cacheKey = new CacheKey(effPermKey, List.of(val));
        synchronized (this) {
            CacheEntry<S> existing = cache.get(cacheKey);
            if (existing != null) {
                hits++;
                rebuildFastSnapshotLocked();
                return existing.chain();
            }
            misses++;
        }

        String specializedTemplate = baseTemplate.substitutePartial(Map.of(singleStructuralVar, val));
        if (!hasExpectedTemplateVariables(specializedTemplate)) {
            return null;
        }
        Optional<TemplateContextChain<S>> parsed = parser.parse(root, specializedTemplate, compileSource, unpacker);
        TemplateContextChain<S> result = parsed.orElse(null);
        CacheEntry<S> entry = new CacheEntry<>(result);

        synchronized (this) {
            cache.putIfAbsent(cacheKey, entry);
            rebuildFastSnapshotLocked();
        }
        return result;
    }

    @SuppressWarnings("unchecked")
    private void rebuildFastSnapshotLocked() {
        int n = cache.size();
        if (n == 0) {
            this.fastSnapshot = (SingleEntry<S>[]) EMPTY_SINGLE_SNAPSHOT;
            return;
        }
        // LinkedHashMap iteration order is oldest -> newest; store newest -> oldest so hot entries hit at index 0!
        SingleEntry<S>[] next = new SingleEntry[n];
        int idx = n - 1;
        for (Map.Entry<CacheKey, CacheEntry<S>> e : cache.entrySet()) {
            CacheKey k = e.getKey();
            next[idx--] = new SingleEntry<>(k.permissionKey(), k.structuralValues().get(0), e.getValue().chain());
        }
        this.fastSnapshot = next;
    }

    private TemplateContextChain<S> lookupOrSpecializeMulti(
            List<String> values,
            S compileSource,
            McArgUnpacker unpacker,
            Object permissionKey
    ) {
        Object effPermKey = resolvePermKey(permissionKey, compileSource, unpacker);
        CacheKey cacheKey = new CacheKey(effPermKey, List.copyOf(values));

        synchronized (this) {
            CacheEntry<S> existing = cache.get(cacheKey);
            if (existing != null) {
                hits++;
                return existing.chain();
            }
            misses++;
        }

        int n = structuralVariables.size();
        Map<String, String> subst = new LinkedHashMap<>(n);
        for (int i = 0; i < n; i++) {
            subst.put(structuralVariables.get(i), values.get(i));
        }
        String specializedTemplate = baseTemplate.substitutePartial(subst);
        if (!hasExpectedTemplateVariables(specializedTemplate)) {
            return null;
        }
        Optional<TemplateContextChain<S>> parsed = parser.parse(root, specializedTemplate, compileSource, unpacker);
        TemplateContextChain<S> result = parsed.orElse(null);
        CacheEntry<S> entry = new CacheEntry<>(result);

        synchronized (this) {
            cache.putIfAbsent(cacheKey, entry);
        }
        return result;
    }

    private Object resolvePermKey(Object permissionKey, S compileSource, McArgUnpacker unpacker) {
        Object effPermKey = permissionKey != null
                ? permissionKey
                : unpacker.permissionCacheKey(compileSource);
        return effPermKey != null ? effPermKey : defaultPermissionKey(compileSource);
    }

    /**
     * Zero-{@code Optional} lookup/specialization from a named {@link Map}. Returns {@code null}
     * if unspecializable or missing structural variables.
     */
    public TemplateContextChain<S> lookupOrSpecializeChain(
            Map<String, Object> macroArgs,
            S compileSource,
            McArgUnpacker unpacker,
            Object permissionKey
    ) {
        Objects.requireNonNull(unpacker, "unpacker");
        if (macroArgs == null) return null;
        if (singleStructuralVar != null) {
            Object raw = macroArgs.get(singleStructuralVar);
            if (raw == null) return null;
            return lookupOrSpecializeSingle(raw, compileSource, unpacker, permissionKey);
        }
        int n = structuralVariables.size();
        List<String> values = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            Object raw = macroArgs.get(structuralVariables.get(i));
            if (raw == null) return null;
            String val = unpacker.stringifyVanillaTag(raw);
            if (!isSafeStructuralValue(val)) {
                return null;
            }
            values.add(val);
        }
        return lookupOrSpecializeMulti(values, compileSource, unpacker, permissionKey);
    }

    /**
     * Zero-{@code Map} array overload accepting positional {@code macroArgs} and {@code fnParams}.
     */
    public TemplateContextChain<S> lookupOrSpecializeChain(
            Object[] macroArgs,
            List<String> fnParams,
            S compileSource,
            McArgUnpacker unpacker,
            Object permissionKey
    ) {
        Objects.requireNonNull(unpacker, "unpacker");
        if (macroArgs == null || fnParams == null) return null;
        if (singleStructuralVar != null) {
            int slot = fnParams.indexOf(singleStructuralVar);
            if (slot < 0 || slot >= macroArgs.length) return null;
            Object raw = macroArgs[slot];
            if (raw == null) return null;
            return lookupOrSpecializeSingle(raw, compileSource, unpacker, permissionKey);
        }
        int n = structuralVariables.size();
        List<String> values = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            int slot = fnParams.indexOf(structuralVariables.get(i));
            if (slot < 0 || slot >= macroArgs.length) return null;
            Object raw = macroArgs[slot];
            if (raw == null) return null;
            String val = unpacker.stringifyVanillaTag(raw);
            if (!isSafeStructuralValue(val)) {
                return null;
            }
            values.add(val);
        }
        return lookupOrSpecializeMulti(values, compileSource, unpacker, permissionKey);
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
        return Optional.ofNullable(lookupOrSpecializeChain(macroArgs, compileSource, unpacker, permissionKey));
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
        TemplateContextChain<S> specialized = lookupOrSpecializeChain(macroArgs, source, unpacker, permissionKey);
        return specialized != null ? specialized.instantiate(source, macroArgs, unpacker) : null;
    }

    /**
     * Zero-{@code Map} array overload combining {@link #lookupOrSpecializeChain(Object[], List, Object, McArgUnpacker, Object)}
     * + {@link TemplateContextChain.BoundTemplate#instantiateIndexed}.
     */
    public ContextChain<S> instantiate(
            S source,
            Object[] macroArgs,
            List<String> fnParams,
            McArgUnpacker unpacker,
            Object permissionKey
    ) {
        TemplateContextChain<S> specialized = lookupOrSpecializeChain(macroArgs, fnParams, source, unpacker, permissionKey);
        if (specialized == null) return null;
        return specialized.bindToParams(fnParams).instantiateIndexed(source, macroArgs, unpacker);
    }

    private boolean hasExpectedTemplateVariables(String specializedTemplate) {
        try {
            StringTemplateParser.ParsedTemplate reparsed = StringTemplateParser.parse(specializedTemplate);
            return reparsed.variables().size() == expectedRemainingVarOccurrences;
        } catch (IllegalArgumentException ex) {
            // Unterminated "$(" or invalid variable name introduced at boundary -> fail closed
            return false;
        }
    }

    /**
     * Weak identity key used ONLY when {@link McArgUnpacker#permissionCacheKey(Object)} returns
     * {@code null}: isolates distinct source instances of the same class (preventing cross-permission
     * cache collisions) without retaining strong references to command sources.
     */
    private static final class WeakIdentityKey extends WeakReference<Object> {
        private final int hash;

        WeakIdentityKey(Object referent) {
            super(referent);
            this.hash = System.identityHashCode(referent);
        }

        @Override
        public int hashCode() {
            return hash;
        }

        @Override
        public boolean equals(Object obj) {
            if (this == obj) return true;
            if (!(obj instanceof WeakIdentityKey other)) return false;
            Object mine = this.get();
            return mine != null && mine == other.get();
        }
    }

    private static Object defaultPermissionKey(Object source) {
        return source != null ? new WeakIdentityKey(source) : NULL_SOURCE_PERM_KEY;
    }

    private static boolean isSafeStructuralValue(String val) {
        if (val == null || val.isEmpty() || val.length() > MAX_STRUCTURAL_VALUE_LEN) {
            return false;
        }
        if (val.contains("$(") || val.charAt(val.length() - 1) == '$') {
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
