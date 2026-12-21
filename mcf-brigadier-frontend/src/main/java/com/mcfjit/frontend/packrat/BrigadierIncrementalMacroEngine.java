package com.mcfjit.frontend.packrat;

import com.mcfjit.frontend.McArgUnpacker;
import com.mcfjit.frontend.packrat.brigadier.ArgumentGrammarRegistry;
import com.mcfjit.frontend.packrat.brigadier.BrigadierGrammarProjector;
import com.mcfjit.frontend.packrat.brigadier.CommandTrackedInput;
import com.mcfjit.frontend.packrat.brigadier.ParsedChainResult;
import com.mcfjit.frontend.packrat.brigadier.ProjectedCommandGrammar;
import com.mcfjit.frontend.packrat.core.ParseResult;
import com.mcfjit.frontend.packrat.core.ParseStats;
import com.mcfjit.frontend.packrat.jit.AsmSpineCompiler;
import com.mcfjit.frontend.packrat.macro.ContextScopedMacroLine;
import com.mcfjit.frontend.packrat.macro.ExecutionTier;
import com.mcfjit.frontend.packrat.macro.IncrementalMacroLine;
import com.mcfjit.frontend.packrat.macro.MacroLineStats;
import com.mcfjit.frontend.packrat.macro.MacroParseOutcome;
import com.mcfjit.frontend.packrat.macro.SpineCompiler;
import com.mcfjit.frontend.template.StringTemplateParser;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.context.ContextChain;
import com.mojang.brigadier.tree.CommandNode;
import com.mojang.brigadier.tree.RootCommandNode;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

/**
 * End-to-end Universal Incremental Packrat + Frontier Spine macro execution facade over any live
 * Brigadier {@link CommandDispatcher} (ZERO {@code net.minecraft.*} imports).
 * <p>
 * Combines:
 * <ol>
 *   <li>{@link BrigadierGrammarProjector}: projects any live Brigadier command tree (including
 *       recursive redirects, forks, aliases, literal precedence, and unknown modded
 *       {@code ArgumentType}s) into a Packrat grammar.</li>
 *   <li>{@link ContextScopedMacroLine} &amp; {@link IncrementalMacroLine}: 3-tier incremental
 *       evaluation (Exact Cache Hit, Tier 2 Frontier Spine Fast Path, Tier 1 Edit-Shifted Memo
 *       Reuse, Tier 0 Cold Initial Parse) partitioned by permission scope.</li>
 *   <li>{@link ParsedChainResult#materialize(Object, String)} with automatic permission re-verification
 *       and clean fresh-parse fallback whenever a coarse {@code permissionCacheKey} shares state
 *       across distinct permission levels.</li>
 *   <li>{@link CompiledMacroFunction}: Vanilla all-or-nothing atomic multi-line macro function
 *       instantiation.</li>
 * </ol>
 *
 * @param <S> Brigadier command source type
 */
public final class BrigadierIncrementalMacroEngine<S> {

    private static final Object NULL_SCOPE_SENTINEL = new Object();
    private static final MacroLineStats ZERO_LINE_STATS =
            new MacroLineStats(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0);

    private final ProjectedCommandGrammar<S> projectedGrammar;
    private final McArgUnpacker unpacker;
    private final PackratEngineConfig config;
    private final SpineCompiler<CommandTrackedInput<S>, ParsedChainResult<S>> spineCompiler;
    private final AtomicInteger globalCompiledSpines;

    private BrigadierIncrementalMacroEngine(
            ProjectedCommandGrammar<S> projectedGrammar,
            McArgUnpacker unpacker,
            PackratEngineConfig config,
            SpineCompiler<CommandTrackedInput<S>, ParsedChainResult<S>> spineCompiler,
            AtomicInteger globalCompiledSpines
    ) {
        this.projectedGrammar = Objects.requireNonNull(projectedGrammar, "projectedGrammar");
        this.unpacker = unpacker;
        this.config = Objects.requireNonNull(config, "config");
        this.spineCompiler = spineCompiler;
        this.globalCompiledSpines = globalCompiledSpines;
    }

    /** Creates an engine from a live {@link CommandDispatcher} with explicit {@link PackratEngineConfig}. */
    public static <S> BrigadierIncrementalMacroEngine<S> create(
            CommandDispatcher<S> dispatcher,
            ArgumentGrammarRegistry registry,
            McArgUnpacker unpacker,
            PackratEngineConfig config
    ) {
        Objects.requireNonNull(dispatcher, "dispatcher");
        return create(dispatcher.getRoot(), registry, unpacker, config);
    }

    /** Creates an engine from a {@link RootCommandNode} with explicit {@link PackratEngineConfig}. */
    public static <S> BrigadierIncrementalMacroEngine<S> create(
            RootCommandNode<S> root,
            ArgumentGrammarRegistry registry,
            McArgUnpacker unpacker,
            PackratEngineConfig config
    ) {
        Objects.requireNonNull(root, "root");
        PackratEngineConfig resolvedConfig = config != null ? config : PackratEngineConfig.DEFAULT;
        ArgumentGrammarRegistry resolvedRegistry =
                registry != null ? registry : ArgumentGrammarRegistry.createDefault();
        ProjectedCommandGrammar<S> projected =
                new BrigadierGrammarProjector<S>().project(root, resolvedRegistry, unpacker);
        AtomicInteger counter = new AtomicInteger(0);
        SpineCompiler<CommandTrackedInput<S>, ParsedChainResult<S>> compiler =
                resolvedConfig.enableAsmSpine()
                        ? new AsmSpineCompiler<>(
                                resolvedConfig.maxSpineNodes(),
                                resolvedConfig.maxGlobalCompiledSpines(),
                                counter
                        )
                        : null;
        return new BrigadierIncrementalMacroEngine<>(projected, unpacker, resolvedConfig, compiler, counter);
    }

    /** Creates an engine from a live {@link CommandDispatcher} with Tier 3 ASM Spine enabled by default. */
    public static <S> BrigadierIncrementalMacroEngine<S> create(
            CommandDispatcher<S> dispatcher,
            ArgumentGrammarRegistry registry,
            McArgUnpacker unpacker
    ) {
        return create(dispatcher, registry, unpacker, true);
    }

    /** Creates an engine from a live {@link CommandDispatcher} with configurable Tier 3 ASM Spine compilation. */
    public static <S> BrigadierIncrementalMacroEngine<S> create(
            CommandDispatcher<S> dispatcher,
            ArgumentGrammarRegistry registry,
            McArgUnpacker unpacker,
            boolean enableAsmSpine
    ) {
        Objects.requireNonNull(dispatcher, "dispatcher");
        return create(
                dispatcher.getRoot(),
                registry,
                unpacker,
                CommandTrackedInput.DEFAULT_MAX_REDIRECT_DEPTH,
                enableAsmSpine
        );
    }

    /** Creates an engine from a live {@link CommandDispatcher} with {@link ArgumentGrammarRegistry#createDefault()}. */
    public static <S> BrigadierIncrementalMacroEngine<S> create(
            CommandDispatcher<S> dispatcher,
            McArgUnpacker unpacker
    ) {
        return create(dispatcher, ArgumentGrammarRegistry.createDefault(), unpacker, true);
    }

    /** Creates an engine from a Brigadier {@link RootCommandNode} with explicit redirect depth cap. */
    public static <S> BrigadierIncrementalMacroEngine<S> create(
            RootCommandNode<S> root,
            ArgumentGrammarRegistry registry,
            McArgUnpacker unpacker,
            int maxRedirectDepth
    ) {
        return create(root, registry, unpacker, maxRedirectDepth, true);
    }

    /** Creates an engine from a Brigadier {@link RootCommandNode} with explicit redirect depth cap and ASM Spine toggle. */
    public static <S> BrigadierIncrementalMacroEngine<S> create(
            RootCommandNode<S> root,
            ArgumentGrammarRegistry registry,
            McArgUnpacker unpacker,
            int maxRedirectDepth,
            boolean enableAsmSpine
    ) {
        return create(
                root,
                registry,
                unpacker,
                PackratEngineConfig.DEFAULT
                        .withMaxRedirectDepth(maxRedirectDepth)
                        .withEnableAsmSpine(enableAsmSpine)
        );
    }

    public ProjectedCommandGrammar<S> projectedGrammar() {
        return projectedGrammar;
    }

    public McArgUnpacker unpacker() {
        return unpacker;
    }

    public PackratEngineConfig config() {
        return config;
    }

    public int maxRedirectDepth() {
        return config.maxRedirectDepth();
    }

    public boolean isAsmSpineEnabled() {
        return spineCompiler != null;
    }

    public int globalCompiledSpineCount() {
        return globalCompiledSpines.get();
    }

    /** Atomically reserves a slot in this engine's global compiled-HiddenClass budget (used by Tier 3 &amp; Tier 4). */
    public boolean tryReserveGlobalCompiledSpineSlot() {
        int cap = config.maxGlobalCompiledSpines();
        if (cap <= 0) {
            globalCompiledSpines.incrementAndGet();
            return true;
        }
        while (true) {
            int cur = globalCompiledSpines.get();
            if (cur >= cap) {
                return false;
            }
            if (globalCompiledSpines.compareAndSet(cur, cur + 1)) {
                return true;
            }
        }
    }

    /**
     * Compiles a macro template body (without leading {@code $}) using
     * {@link StringTemplateParser#parse(String)}.
     */
    public CompiledMacroLine<S> compileLine(String templateBody) {
        Objects.requireNonNull(templateBody, "templateBody");
        return new CompiledMacroLine<>(this, StringTemplateParser.parse(templateBody));
    }

    /**
     * Compiles a raw {@code .mcfunction} macro line, stripping an optional single leading {@code $}
     * prefix after trimming (so {@code "$say $(x)"} becomes {@code "say $(x)"} and
     * {@code "$$(cmd)"} becomes {@code "$(cmd)"}).
     */
    public CompiledMacroLine<S> compileRawMacroLine(String rawLine) {
        Objects.requireNonNull(rawLine, "rawLine");
        String trimmed = rawLine.trim();
        String body = trimmed.startsWith("$") ? trimmed.substring(1) : trimmed;
        return new CompiledMacroLine<>(this, StringTemplateParser.parse(body));
    }

    /**
     * Preprocesses and compiles a multi-line {@code .mcfunction} (handling blank lines,
     * {@code #} comments, {@code \} line continuations, and {@code $} macro lines) into a
     * {@link CompiledMacroFunction} with Vanilla all-or-nothing atomic instantiation semantics.
     */
    public CompiledMacroFunction<S> compileFunction(List<String> rawLines) {
        Objects.requireNonNull(rawLines, "rawLines");
        List<StringTemplateParser.LogicalLine> logicalLines = StringTemplateParser.preprocessLines(rawLines);
        List<CompiledMacroFunction.FunctionEntry<S>> entries = new ArrayList<>(logicalLines.size());

        for (StringTemplateParser.LogicalLine logical : logicalLines) {
            String text = logical.text();
            if (text.startsWith("$")) {
                StringTemplateParser.ParsedTemplate parsedTemplate = StringTemplateParser.parseMacroLine(text);
                CompiledMacroLine<S> compiledLine = new CompiledMacroLine<>(this, parsedTemplate);
                entries.add(new CompiledMacroFunction.DynamicEntry<>(logical.lineNumber(), compiledLine));
            } else {
                entries.add(new CompiledMacroFunction.StaticEntry<>(
                        logical.lineNumber(),
                        new StaticCachedLine<>(this, text)
                ));
            }
        }
        return new CompiledMacroFunction<>(entries);
    }

    Object permissionKeyOf(S source) {
        return (unpacker != null && source != null) ? unpacker.permissionCacheKey(source) : null;
    }

    String stringifyArg(Object raw) {
        if (raw == null) {
            return null;
        }
        return unpacker != null ? unpacker.stringifyVanillaTag(raw) : String.valueOf(raw);
    }

    /**
     * Outcome of evaluating and materializing a single {@link CompiledMacroLine}.
     *
     * @param chain           materialized executable Brigadier {@link ContextChain}, or {@code null} on failure
     * @param expandedText    substituted command text, or {@code null} when {@code missingVariable == true}
     * @param tier            incremental execution tier used
     * @param stats           per-pass Packrat statistics
     * @param missingVariable {@code true} if evaluation failed because a required variable was missing
     * @param <S>             Brigadier command source type
     */
    public record LineEvalResult<S>(
            ContextChain<S> chain,
            String expandedText,
            ExecutionTier tier,
            ParseStats stats,
            boolean missingVariable
    ) {
        public LineEvalResult {
            Objects.requireNonNull(tier, "tier");
            Objects.requireNonNull(stats, "stats");
        }

        public boolean succeeded() {
            return chain != null;
        }
    }

    /**
     * Compiled single-line incremental macro backed by a permission-scoped
     * {@link ContextScopedMacroLine}.
     */
    public static final class CompiledMacroLine<S> {

        private final BrigadierIncrementalMacroEngine<S> engine;
        private final StringTemplateParser.ParsedTemplate template;
        private final ContextScopedMacroLine<CommandTrackedInput<S>, ParsedChainResult<S>, S> scopedLine;
        private final Set<Object> seenScopeKeys = new LinkedHashSet<>();

        private PermissionTrackingInput<S> lastCreatedInput;
        private boolean nullScopeLastSawDenial;

        CompiledMacroLine(
                BrigadierIncrementalMacroEngine<S> engine,
                StringTemplateParser.ParsedTemplate template
        ) {
            this.engine = Objects.requireNonNull(engine, "engine");
            this.template = Objects.requireNonNull(template, "template");
            PackratEngineConfig cfg = engine.config;
            Function<S, Object> keyExtractor = engine.unpacker != null
                    ? engine.unpacker::permissionCacheKey
                    : ignored -> null;
            this.scopedLine = new ContextScopedMacroLine<>(
                    engine.projectedGrammar.grammar(),
                    template,
                    keyExtractor,
                    this::createTrackedInput,
                    cfg.maxScopesPerLine(),
                    cfg.maxFrontierEntries(),
                    cfg.maxShapesPerLine(),
                    cfg.promotionThreshold(),
                    null,
                    engine.spineCompiler
            );
        }

        private CommandTrackedInput<S> createTrackedInput(String text, S source) {
            Object permKey = engine.permissionKeyOf(source);
            PermissionTrackingInput<S> input =
                    new PermissionTrackingInput<>(text, source, permKey, engine.maxRedirectDepth());
            this.lastCreatedInput = input;
            return input;
        }

        /**
         * Resolves macro variables via {@link McArgUnpacker#stringifyVanillaTag(Object)}, evaluates
         * the line through the 3-tier incremental Packrat engine, and materializes a live
         * Brigadier {@link ContextChain}.
         */
        public LineEvalResult<S> instantiate(S source, Map<String, Object> macroArgs) {
            Function<String, String> resolver = varName -> {
                if (macroArgs == null) {
                    return null;
                }
                Object raw = macroArgs.get(varName);
                return raw != null ? engine.stringifyArg(raw) : null;
            };
            return evaluateWithResolver(source, resolver);
        }

        /** Convenience overload for already-stringified macro variable maps. */
        public LineEvalResult<S> instantiateStrings(S source, Map<String, String> stringArgs) {
            Function<String, String> resolver = varName -> stringArgs != null ? stringArgs.get(varName) : null;
            return evaluateWithResolver(source, resolver);
        }

        private synchronized LineEvalResult<S> evaluateWithResolver(S source, Function<String, String> resolver) {
            Object permKey = engine.permissionKeyOf(source);
            seenScopeKeys.add(permKey != null ? permKey : NULL_SCOPE_SENTINEL);

            lastCreatedInput = null;
            MacroParseOutcome<ParsedChainResult<S>> outcome = scopedLine.evaluate(resolver, source);

            if (permKey == null && lastCreatedInput != null) {
                nullScopeLastSawDenial = lastCreatedInput.sawPermissionDenial();
            }

            if (outcome.missingVariable()) {
                return new LineEvalResult<>(null, null, outcome.tier(), outcome.stats(), true);
            }

            // Coarse permissionCacheKey == null soundness guard: if the previous parse under the
            // shared null key saw a permission denial and this call took EXACT_CACHE_HIT, re-parse
            // fresh with `source` so a higher-privilege source is never poisoned by a prior denial.
            if (permKey == null
                    && source != null
                    && outcome.tier() == ExecutionTier.EXACT_CACHE_HIT
                    && nullScopeLastSawDenial) {
                return reparseFresh(source, null, outcome.expandedText(), outcome.tier());
            }

            if (outcome.succeeded()) {
                ContextChain<S> chain = outcome.value().materialize(source, outcome.expandedText());
                if (chain != null) {
                    return new LineEvalResult<>(chain, outcome.expandedText(), outcome.tier(), outcome.stats(), false);
                }
                // `materialize` returned null because `canUse(source)` failed on a cached node
                // (e.g., coarse permissionCacheKey shared across distinct permission levels).
                // Re-parse fresh with `source` to guarantee 100% Vanilla soundness!
                if (source != null) {
                    return reparseFresh(source, permKey, outcome.expandedText(), outcome.tier());
                }
                return new LineEvalResult<>(null, outcome.expandedText(), outcome.tier(), outcome.stats(), false);
            }

            return new LineEvalResult<>(null, outcome.expandedText(), outcome.tier(), outcome.stats(), false);
        }

        private LineEvalResult<S> reparseFresh(
                S source,
                Object permKey,
                String expandedText,
                ExecutionTier tier
        ) {
            CommandTrackedInput<S> freshInput =
                    new CommandTrackedInput<>(expandedText, source, permKey, engine.maxRedirectDepth());
            ParseResult<ParsedChainResult<S>> fresh = engine.projectedGrammar.parse(freshInput);
            ContextChain<S> chain = fresh.succeeded()
                    ? fresh.value().materialize(source, expandedText)
                    : null;
            return new LineEvalResult<>(chain, expandedText, tier, fresh.stats(), false);
        }

        /** Returns statistics for the permission scope of {@code source}. */
        public MacroLineStats statsFor(S source) {
            Object permKey = engine.permissionKeyOf(source);
            IncrementalMacroLine<CommandTrackedInput<S>, ParsedChainResult<S>> line =
                    scopedLine.lineForKey(permKey);
            return line != null ? line.stats() : ZERO_LINE_STATS;
        }

        /** Returns aggregated statistics summed across all currently active permission scopes. */
        public synchronized MacroLineStats aggregatedStats() {
            long exactCacheHits = 0;
            long asmSpineHits = 0;
            long frontierSeededParses = 0;
            long incrementalShiftParses = 0;
            long fullInitialParses = 0;
            long missingVariableFailures = 0;
            long spineHits = 0;
            long spineDeopts = 0;
            int compiledShapeCount = 0;
            int invariantFrontierSize = 0;
            long totalRuleExecutions = 0;
            long totalCrossEditReuseHits = 0;
            int baselineInitialRuleExecutions = 0;

            Iterator<Object> it = seenScopeKeys.iterator();
            while (it.hasNext()) {
                Object sentinelKey = it.next();
                Object lookupKey = sentinelKey == NULL_SCOPE_SENTINEL ? null : sentinelKey;
                IncrementalMacroLine<CommandTrackedInput<S>, ParsedChainResult<S>> line =
                        scopedLine.lineForKey(lookupKey);
                if (line == null) {
                    it.remove();
                    continue;
                }
                MacroLineStats s = line.stats();
                exactCacheHits += s.exactCacheHits();
                asmSpineHits += s.asmSpineHits();
                frontierSeededParses += s.frontierSeededParses();
                incrementalShiftParses += s.incrementalShiftParses();
                fullInitialParses += s.fullInitialParses();
                missingVariableFailures += s.missingVariableFailures();
                spineHits += s.spineHits();
                spineDeopts += s.spineDeopts();
                compiledShapeCount += s.compiledShapeCount();
                invariantFrontierSize += s.invariantFrontierSize();
                totalRuleExecutions += s.totalRuleExecutions();
                totalCrossEditReuseHits += s.totalCrossEditReuseHits();
                baselineInitialRuleExecutions =
                        Math.max(baselineInitialRuleExecutions, s.baselineInitialRuleExecutions());
            }

            return new MacroLineStats(
                    exactCacheHits,
                    asmSpineHits,
                    frontierSeededParses,
                    incrementalShiftParses,
                    fullInitialParses,
                    missingVariableFailures,
                    spineHits,
                    spineDeopts,
                    compiledShapeCount,
                    invariantFrontierSize,
                    totalRuleExecutions,
                    totalCrossEditReuseHits,
                    baselineInitialRuleExecutions
            );
        }

        public StringTemplateParser.ParsedTemplate template() {
            return template;
        }

        public ContextScopedMacroLine<CommandTrackedInput<S>, ParsedChainResult<S>, S> scopedLine() {
            return scopedLine;
        }

        public int activeScopeCount() {
            return scopedLine.activeScopeCount();
        }

        public synchronized void clear() {
            scopedLine.clear();
            seenScopeKeys.clear();
            lastCreatedInput = null;
            nullScopeLastSawDenial = false;
        }
    }

    /**
     * Compiled multi-line macro function separating cached static plain lines from dynamic
     * {@link CompiledMacroLine} instances and enforcing exact Vanilla all-or-nothing atomic
     * instantiation semantics.
     */
    public static final class CompiledMacroFunction<S> {

        sealed interface FunctionEntry<S> permits StaticEntry, DynamicEntry {
            int lineNumber();
        }

        record StaticEntry<S>(int lineNumber, StaticCachedLine<S> staticLine) implements FunctionEntry<S> {}

        record DynamicEntry<S>(int lineNumber, CompiledMacroLine<S> macroLine) implements FunctionEntry<S> {}

        /** Detailed diagnostic outcome of an atomic function instantiation. */
        public record FunctionEvalOutcome<S>(
                Optional<List<ContextChain<S>>> chains,
                int failedLineNumber,
                int totalRuleExecutions,
                int totalCrossEditReuseHits
        ) {
            public FunctionEvalOutcome {
                Objects.requireNonNull(chains, "chains");
            }

            public boolean succeeded() {
                return chains.isPresent();
            }
        }

        private final List<FunctionEntry<S>> entries;
        private final List<CompiledMacroLine<S>> dynamicLines;
        private final List<String> requiredVariables;
        private final int staticLineCount;

        CompiledMacroFunction(List<FunctionEntry<S>> entries) {
            this.entries = List.copyOf(Objects.requireNonNull(entries, "entries"));
            List<CompiledMacroLine<S>> dyn = new ArrayList<>();
            Set<String> vars = new LinkedHashSet<>();
            int statics = 0;
            for (FunctionEntry<S> entry : this.entries) {
                if (entry instanceof StaticEntry<S>) {
                    statics++;
                } else if (entry instanceof DynamicEntry<S> d) {
                    dyn.add(d.macroLine());
                    vars.addAll(d.macroLine().template().variables());
                }
            }
            this.dynamicLines = List.copyOf(dyn);
            this.requiredVariables = List.copyOf(vars);
            this.staticLineCount = statics;
        }

        /**
         * Exact Vanilla all-or-nothing atomic instantiation: verifies and materializes EVERY
         * static and dynamic line before returning; if ANY line fails syntax, misses a variable,
         * or fails {@code canUse(source)}, returns {@link Optional#empty()} cleanly (ZERO partial
         * execution).
         */
        public Optional<List<ContextChain<S>>> instantiateAll(S source, Map<String, Object> macroArgs) {
            return instantiateAllDetailed(source, macroArgs).chains();
        }

        /** Atomic instantiation returning full diagnostics (failing line number &amp; rule stats). */
        public FunctionEvalOutcome<S> instantiateAllDetailed(S source, Map<String, Object> macroArgs) {
            List<ContextChain<S>> chains = new ArrayList<>(entries.size());
            int totalExecs = 0;
            int totalReuse = 0;

            for (int i = 0, n = entries.size(); i < n; i++) {
                FunctionEntry<S> entry = entries.get(i);
                if (entry instanceof StaticEntry<S> se) {
                    StaticParseResult<S> res = se.staticLine().instantiate(source);
                    totalExecs += res.ruleExecutions();
                    if (res.chain() == null) {
                        return new FunctionEvalOutcome<>(Optional.empty(), se.lineNumber(), totalExecs, totalReuse);
                    }
                    chains.add(res.chain());
                } else if (entry instanceof DynamicEntry<S> de) {
                    LineEvalResult<S> res = de.macroLine().instantiate(source, macroArgs);
                    totalExecs += res.stats().ruleExecutions();
                    totalReuse += res.stats().crossEditReuseHits();
                    if (!res.succeeded()) {
                        return new FunctionEvalOutcome<>(Optional.empty(), de.lineNumber(), totalExecs, totalReuse);
                    }
                    chains.add(res.chain());
                }
            }

            return new FunctionEvalOutcome<>(Optional.of(List.copyOf(chains)), -1, totalExecs, totalReuse);
        }

        public int staticLineCount() {
            return staticLineCount;
        }

        public int dynamicLineCount() {
            return dynamicLines.size();
        }

        public int totalLineCount() {
            return entries.size();
        }

        public List<CompiledMacroLine<S>> dynamicLines() {
            return dynamicLines;
        }

        public List<String> requiredVariables() {
            return requiredVariables;
        }

        public void clearCaches() {
            for (FunctionEntry<S> entry : entries) {
                if (entry instanceof StaticEntry<S> se) {
                    se.staticLine().clear();
                } else if (entry instanceof DynamicEntry<S> de) {
                    de.macroLine().clear();
                }
            }
        }
    }

    private record StaticParseResult<S>(ContextChain<S> chain, int ruleExecutions) {}

    private record CachedStaticEntry<S>(ParsedChainResult<S> parsed, boolean sawDenial) {}

    /**
     * Permission-scoped LRU cache for a single static (non-macro) command line inside a
     * {@link CompiledMacroFunction}. Parsed at most once per permission scope, with full
     * coarse-key soundness verification via {@link ParsedChainResult#materialize(Object, String)}.
     */
    private static final class StaticCachedLine<S> {

        private static final int MAX_SCOPES = ContextScopedMacroLine.DEFAULT_MAX_SCOPES;

        private final BrigadierIncrementalMacroEngine<S> engine;
        private final String rawCommand;
        private final LinkedHashMap<Object, CachedStaticEntry<S>> cache;

        StaticCachedLine(BrigadierIncrementalMacroEngine<S> engine, String rawCommand) {
            this.engine = engine;
            this.rawCommand = rawCommand;
            this.cache = new LinkedHashMap<>(Math.min(16, MAX_SCOPES * 2), 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<Object, CachedStaticEntry<S>> eldest) {
                    return size() > MAX_SCOPES;
                }
            };
        }

        synchronized StaticParseResult<S> instantiate(S source) {
            Object permKey = engine.permissionKeyOf(source);
            Object cacheKey = permKey != null ? permKey : NULL_SCOPE_SENTINEL;
            CachedStaticEntry<S> cached = cache.get(cacheKey);
            if (cached != null) {
                if (permKey == null && source != null && cached.sawDenial()) {
                    return parseFresh(source, null);
                }
                if (cached.parsed() == null) {
                    return new StaticParseResult<>(null, 0);
                }
                ContextChain<S> chain = cached.parsed().materialize(source, rawCommand);
                if (chain != null) {
                    return new StaticParseResult<>(chain, 0);
                }
                if (source != null) {
                    return parseFresh(source, permKey);
                }
                return new StaticParseResult<>(null, 0);
            }

            PermissionTrackingInput<S> input =
                    new PermissionTrackingInput<>(rawCommand, source, permKey, engine.maxRedirectDepth());
            ParseResult<ParsedChainResult<S>> result = engine.projectedGrammar.parse(input);
            ParsedChainResult<S> parsed = result.succeeded() ? result.value() : null;
            cache.put(cacheKey, new CachedStaticEntry<>(parsed, input.sawPermissionDenial()));
            ContextChain<S> chain = parsed != null ? parsed.materialize(source, rawCommand) : null;
            return new StaticParseResult<>(chain, result.stats().ruleExecutions());
        }

        private StaticParseResult<S> parseFresh(S source, Object permKey) {
            CommandTrackedInput<S> input =
                    new CommandTrackedInput<>(rawCommand, source, permKey, engine.maxRedirectDepth());
            ParseResult<ParsedChainResult<S>> result = engine.projectedGrammar.parse(input);
            ContextChain<S> chain = result.succeeded()
                    ? result.value().materialize(source, rawCommand)
                    : null;
            return new StaticParseResult<>(chain, result.stats().ruleExecutions());
        }

        synchronized void clear() {
            cache.clear();
        }
    }

    /**
     * Lightweight {@link CommandTrackedInput} subclass recording whether any
     * {@link CommandNode#canUse(Object)} check returned {@code false} during the parse.
     */
    private static final class PermissionTrackingInput<S> extends CommandTrackedInput<S> {

        private boolean sawPermissionDenial;

        PermissionTrackingInput(String text, S source, Object permissionKey, int maxRedirectDepth) {
            super(text, source, permissionKey, maxRedirectDepth);
        }

        @Override
        public boolean canUse(CommandNode<S> node) {
            boolean allowed = super.canUse(node);
            if (!allowed) {
                sawPermissionDenial = true;
            }
            return allowed;
        }

        boolean sawPermissionDenial() {
            return sawPermissionDenial;
        }
    }
}
