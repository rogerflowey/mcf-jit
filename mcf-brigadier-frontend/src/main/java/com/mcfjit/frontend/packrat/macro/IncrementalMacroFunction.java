package com.mcfjit.frontend.packrat.macro;

import com.mcfjit.frontend.packrat.core.Grammar;
import com.mcfjit.frontend.packrat.core.IncrementalParseState;
import com.mcfjit.frontend.packrat.core.TrackedInput;
import com.mcfjit.frontend.template.StringTemplateParser;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;

/**
 * Multi-line incremental macro function pairing pre-parsed static command lines (parsed once at
 * compile time, 0 work per invocation) with dynamic {@link IncrementalMacroLine} instances.
 * <p>
 * Implements Minecraft Vanilla's exact <b>All-or-Nothing Atomic Instantiation</b> semantics:
 * {@link #instantiateAll(Function, Function)} evaluates every dynamic line first and returns
 * {@link Optional#empty()} if ANY line fails syntax or misses a required variable — guaranteeing
 * zero partial execution.
 *
 * @param <S> tracked input stream type
 * @param <T> root AST / command value type
 */
public final class IncrementalMacroFunction<S extends TrackedInput, T> {

    /** Sealed entry representing either a pre-parsed static line or a dynamic incremental macro line. */
    public sealed interface LineEntry<S extends TrackedInput, T> permits StaticLine, DynamicLine {
        int lineNumber();
    }

    public record StaticLine<S extends TrackedInput, T>(
            int lineNumber,
            String rawText,
            T parsedValue
    ) implements LineEntry<S, T> {
        public StaticLine {
            Objects.requireNonNull(rawText, "rawText");
            Objects.requireNonNull(parsedValue, "parsedValue");
        }
    }

    public record DynamicLine<S extends TrackedInput, T>(
            int lineNumber,
            IncrementalMacroLine<S, T> macroLine
    ) implements LineEntry<S, T> {
        public DynamicLine {
            Objects.requireNonNull(macroLine, "macroLine");
        }
    }

    /** Detailed diagnostic outcome of an atomic {@link #instantiateAllDetailed} call. */
    public record InstantiationOutcome<T>(
            Optional<List<T>> results,
            int failedLineNumber,
            MacroParseOutcome<T> failedOutcome,
            int totalRuleExecutions,
            int totalCrossEditReuseHits
    ) {
        public InstantiationOutcome {
            Objects.requireNonNull(results, "results");
        }

        public boolean succeeded() {
            return results.isPresent();
        }
    }

    private final List<LineEntry<S, T>> entries;
    private final List<IncrementalMacroLine<S, T>> dynamicLines;
    private final List<String> requiredVariables;
    private final int staticLineCount;

    private IncrementalMacroFunction(List<LineEntry<S, T>> entries) {
        this.entries = List.copyOf(Objects.requireNonNull(entries, "entries"));
        List<IncrementalMacroLine<S, T>> dyn = new ArrayList<>();
        Set<String> vars = new LinkedHashSet<>();
        int statics = 0;
        for (LineEntry<S, T> entry : this.entries) {
            if (entry instanceof StaticLine<S, T>) {
                statics++;
            } else if (entry instanceof DynamicLine<S, T> dl) {
                dyn.add(dl.macroLine());
                vars.addAll(dl.macroLine().template().variables());
            }
        }
        this.dynamicLines = List.copyOf(dyn);
        this.requiredVariables = List.copyOf(vars);
        this.staticLineCount = statics;
    }

    /**
     * Preprocesses and compiles raw {@code .mcfunction} lines (supporting comments, blank lines,
     * and {@code \} line continuations via {@link StringTemplateParser#preprocessLines}).
     * Static lines are parsed immediately once; {@code $}-prefixed macro lines become
     * {@link IncrementalMacroLine} instances.
     *
     * @throws IllegalArgumentException if any static line fails to parse or any macro line has invalid syntax
     */
    public static <S extends TrackedInput, T> IncrementalMacroFunction<S, T> compile(
            Grammar<S, T> grammar,
            List<String> rawLines,
            Function<String, S> staticInputFactory
    ) {
        return compile(
                grammar,
                rawLines,
                staticInputFactory,
                PolymorphicSpineCache.DEFAULT_MAX_FRONTIER_ENTRIES,
                PolymorphicSpineCache.DEFAULT_MAX_SHAPES
        );
    }

    public static <S extends TrackedInput, T> IncrementalMacroFunction<S, T> compile(
            Grammar<S, T> grammar,
            List<String> rawLines,
            Function<String, S> staticInputFactory,
            int maxFrontierEntries,
            int maxShapes
    ) {
        Objects.requireNonNull(grammar, "grammar");
        Objects.requireNonNull(rawLines, "rawLines");
        Objects.requireNonNull(staticInputFactory, "staticInputFactory");

        List<StringTemplateParser.LogicalLine> logicalLines = StringTemplateParser.preprocessLines(rawLines);
        List<LineEntry<S, T>> compiled = new ArrayList<>(logicalLines.size());

        for (StringTemplateParser.LogicalLine logical : logicalLines) {
            String text = logical.text();
            if (text.startsWith("$")) {
                StringTemplateParser.ParsedTemplate parsedTemplate = StringTemplateParser.parseMacroLine(text);
                IncrementalMacroLine<S, T> macroLine = new IncrementalMacroLine<>(
                        grammar,
                        parsedTemplate,
                        maxFrontierEntries,
                        maxShapes
                );
                compiled.add(new DynamicLine<>(logical.lineNumber(), macroLine));
            } else {
                S input = Objects.requireNonNull(staticInputFactory.apply(text), "staticInputFactory returned null");
                T parsed = grammar.parse(new IncrementalParseState<>(input, false));
                if (parsed == null) {
                    throw new IllegalArgumentException(
                            "Static line " + logical.lineNumber() + " failed to parse: " + text);
                }
                compiled.add(new StaticLine<>(logical.lineNumber(), text, parsed));
            }
        }

        return new IncrementalMacroFunction<>(compiled);
    }

    /**
     * Fail-closed variant of {@link #compile} returning {@link Optional#empty()} if any static
     * line fails to parse or any macro template is malformed.
     */
    public static <S extends TrackedInput, T> Optional<IncrementalMacroFunction<S, T>> tryCompile(
            Grammar<S, T> grammar,
            List<String> rawLines,
            Function<String, S> staticInputFactory
    ) {
        try {
            return Optional.of(compile(grammar, rawLines, staticInputFactory));
        } catch (IllegalArgumentException e) {
            return Optional.empty();
        }
    }

    /** Constructs an {@link IncrementalMacroFunction} from explicitly assembled line entries. */
    public static <S extends TrackedInput, T> IncrementalMacroFunction<S, T> fromEntries(
            List<LineEntry<S, T>> entries
    ) {
        return new IncrementalMacroFunction<>(entries);
    }

    /**
     * Vanilla atomic all-or-nothing macro instantiation: evaluates every dynamic line and returns
     * the complete ordered list of parsed results ONLY when ALL lines succeed; returns
     * {@link Optional#empty()} if ANY line fails syntax or lacks a required macro variable.
     */
    public Optional<List<T>> instantiateAll(
            Function<String, String> valueResolver,
            Function<String, S> inputFactory
    ) {
        return instantiateAllDetailed(valueResolver, inputFactory).results();
    }

    public Optional<List<T>> instantiateAll(
            Map<String, String> values,
            Function<String, S> inputFactory
    ) {
        Objects.requireNonNull(values, "values");
        return instantiateAll(values::get, inputFactory);
    }

    /**
     * Atomic all-or-nothing macro instantiation returning full diagnostics including the failing
     * 1-based line number and aggregate rule execution / reuse counts.
     */
    public InstantiationOutcome<T> instantiateAllDetailed(
            Function<String, String> valueResolver,
            Function<String, S> inputFactory
    ) {
        Objects.requireNonNull(valueResolver, "valueResolver");
        Objects.requireNonNull(inputFactory, "inputFactory");

        List<T> orderedResults = new ArrayList<>(entries.size());
        int totalExecs = 0;
        int totalReuse = 0;

        for (int i = 0, n = entries.size(); i < n; i++) {
            LineEntry<S, T> entry = entries.get(i);
            if (entry instanceof StaticLine<S, T> staticLine) {
                orderedResults.add(staticLine.parsedValue());
            } else if (entry instanceof DynamicLine<S, T> dynamicLine) {
                MacroParseOutcome<T> outcome = dynamicLine.macroLine().evaluate(valueResolver, inputFactory);
                totalExecs += outcome.stats().ruleExecutions();
                totalReuse += outcome.stats().crossEditReuseHits();
                if (!outcome.succeeded()) {
                    return new InstantiationOutcome<>(
                            Optional.empty(),
                            dynamicLine.lineNumber(),
                            outcome,
                            totalExecs,
                            totalReuse
                    );
                }
                orderedResults.add(outcome.value());
            }
        }

        return new InstantiationOutcome<>(
                Optional.of(List.copyOf(orderedResults)),
                -1,
                null,
                totalExecs,
                totalReuse
        );
    }

    public List<LineEntry<S, T>> entries() {
        return entries;
    }

    public List<IncrementalMacroLine<S, T>> dynamicLines() {
        return dynamicLines;
    }

    public List<String> requiredVariables() {
        return requiredVariables;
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

    public void resetDynamicState() {
        for (IncrementalMacroLine<S, T> line : dynamicLines) {
            line.reset();
        }
    }
}
