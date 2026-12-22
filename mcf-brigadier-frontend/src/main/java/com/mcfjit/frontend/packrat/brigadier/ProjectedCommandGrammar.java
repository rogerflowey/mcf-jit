package com.mcfjit.frontend.packrat.brigadier;

import com.mcfjit.frontend.packrat.core.Dictionary;
import com.mcfjit.frontend.packrat.core.Grammar;
import com.mcfjit.frontend.packrat.core.IncrementalParseState;
import com.mcfjit.frontend.packrat.core.IncrementalSession;
import com.mcfjit.frontend.packrat.core.NamedRule;
import com.mcfjit.frontend.packrat.core.ParseResult;
import com.mojang.brigadier.context.ContextChain;
import com.mojang.brigadier.tree.CommandNode;
import com.mojang.brigadier.tree.RootCommandNode;

import java.util.IdentityHashMap;
import java.util.Objects;

/**
 * Immutable, thread-safe Packrat grammar projected from a live Brigadier command graph by
 * {@link BrigadierGrammarProjector}.
 * <p>
 * Wraps the compiled {@link Grammar} alongside a node-identity lookup map so callers and tests can
 * inspect projected {@link NamedRule}s (e.g. redirect targets) or spawn stateful
 * {@link IncrementalSession}s.
 *
 * @param <S> Brigadier command source type
 */
public final class ProjectedCommandGrammar<S> {

    private final RootCommandNode<S> rootNode;
    private final Grammar<CommandTrackedInput<S>, ParsedChainResult<S>> grammar;
    private final IdentityHashMap<CommandNode<S>, NamedRule<CommandTrackedInput<S>, ParsedChainResult<S>>> nodeRules;

    ProjectedCommandGrammar(
            RootCommandNode<S> rootNode,
            Grammar<CommandTrackedInput<S>, ParsedChainResult<S>> grammar,
            IdentityHashMap<CommandNode<S>, NamedRule<CommandTrackedInput<S>, ParsedChainResult<S>>> nodeRules
    ) {
        this.rootNode = Objects.requireNonNull(rootNode, "rootNode");
        this.grammar = Objects.requireNonNull(grammar, "grammar");
        this.nodeRules = new IdentityHashMap<>(Objects.requireNonNull(nodeRules, "nodeRules"));
    }

    public RootCommandNode<S> rootNode() {
        return rootNode;
    }

    public Grammar<CommandTrackedInput<S>, ParsedChainResult<S>> grammar() {
        return grammar;
    }

    public Dictionary<CommandTrackedInput<S>> dictionary() {
        return grammar.rules();
    }

    public NamedRule<CommandTrackedInput<S>, ParsedChainResult<S>> topRule() {
        return grammar.top();
    }

    /**
     * Returns the projected Packrat {@link NamedRule} for {@code node} (matched by object identity),
     * or {@code null} if {@code node} was not reachable from {@link #rootNode()}.
     */
    public NamedRule<CommandTrackedInput<S>, ParsedChainResult<S>> ruleForNode(CommandNode<S> node) {
        return nodeRules.get(node);
    }

    public int projectedNodeCount() {
        return nodeRules.size();
    }

    public IncrementalSession<CommandTrackedInput<S>, ParsedChainResult<S>> newSession() {
        return new IncrementalSession<>(grammar, false);
    }

    public IncrementalSession<CommandTrackedInput<S>, ParsedChainResult<S>> newSession(boolean enableTracing) {
        return new IncrementalSession<>(grammar, enableTracing);
    }

    /** Executes a one-shot Packrat parse of {@code command} with {@code source}. */
    public ParseResult<ParsedChainResult<S>> parse(String command, S source) {
        return parse(new CommandTrackedInput<>(command, source));
    }

    /** Executes a one-shot Packrat parse against a pre-configured {@link CommandTrackedInput}. */
    public ParseResult<ParsedChainResult<S>> parse(CommandTrackedInput<S> input) {
        Objects.requireNonNull(input, "input");
        IncrementalParseState<CommandTrackedInput<S>> state = new IncrementalParseState<>(input, false);
        int initialCursor = state.mark();
        ParsedChainResult<S> value = grammar.parse(state);
        int consumed = value != null ? (state.mark() - initialCursor) : 0;
        return new ParseResult<>(value, consumed, state.stats(), state.memoTable(), state.trace());
    }

    /** Parses {@code command} and materializes it into a live Brigadier {@link ContextChain}, or {@code null}. */
    public ContextChain<S> parseAndMaterialize(String command, S source) {
        return parseAndMaterialize(new CommandTrackedInput<>(command, source));
    }

    /** Parses {@code input} and materializes it into a live Brigadier {@link ContextChain}, or {@code null}. */
    public ContextChain<S> parseAndMaterialize(CommandTrackedInput<S> input) {
        Objects.requireNonNull(input, "input");
        int initialCursor = input.cursor();
        ParseResult<ParsedChainResult<S>> result = parse(input);
        if (!result.succeeded()) {
            return null;
        }
        return result.value().materialize(input.source(), input.rawText(), initialCursor);
    }
}
