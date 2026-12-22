package com.mcfjit.frontend.packrat.brigadier;

import com.mcfjit.frontend.McArgUnpacker;
import com.mcfjit.frontend.packrat.core.Atom;
import com.mcfjit.frontend.packrat.core.Dictionary;
import com.mcfjit.frontend.packrat.core.Grammar;
import com.mcfjit.frontend.packrat.core.NamedRule;
import com.mcfjit.frontend.packrat.core.ParseState;
import com.mcfjit.frontend.packrat.core.Rule;
import com.mojang.brigadier.Command;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.tree.ArgumentCommandNode;
import com.mojang.brigadier.tree.CommandNode;
import com.mojang.brigadier.tree.LiteralCommandNode;
import com.mojang.brigadier.tree.RootCommandNode;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Universal Brigadier-to-Packrat projector compiling any live Brigadier {@link CommandDispatcher}
 * (including cycles such as {@code execute -> execute} and {@code run -> root}, aliases, forks,
 * redirects, and unknown modded {@code ArgumentType}s) into an incremental Packrat
 * {@link ProjectedCommandGrammar} with exact Brigadier 1.3.10 parsing semantics.
 * <p>
 * Key invariants:
 * <ul>
 *   <li><b>Exact literal precedence</b> ({@code CommandNode.getRelevantNodes}): if a node has any
 *       {@link LiteralCommandNode} children and the next space-delimited token matches one, the
 *       rule commits strictly to that literal and never falls through to sibling arguments (even
 *       when {@code !canUse(litNode)} or downstream continuation fails).</li>
 *   <li><b>Exact registration-order argument backtracking</b>: sibling {@link ArgumentCommandNode}s
 *       are tried in exact {@code LinkedHashMap} registration order, skipping unusable nodes.</li>
 *   <li><b>Independent memoization of redirect targets</b>: every redirect target (e.g.
 *       {@code root}, {@code execute}, {@code teleport}) is its own {@link NamedRule}, enabling O(1)
 *       reuse of entire post-redirect suffixes across length-changing edits to earlier stages.</li>
 *   <li><b>Permission &amp; redirect-depth memo soundness</b>: any permission denial or
 *       {@code maxRedirectDepth} cutoff taints the active rule via
 *       {@link ParseState#taintCurrentRule()}, preventing cross-edit memo poisoning.</li>
 * </ul>
 *
 * @param <S> Brigadier command source type
 */
public final class BrigadierGrammarProjector<S> {

    public BrigadierGrammarProjector() {
    }

    public ProjectedCommandGrammar<S> project(CommandDispatcher<S> dispatcher) {
        return project(dispatcher, ArgumentGrammarRegistry.createDefault(), null);
    }

    public ProjectedCommandGrammar<S> project(
            CommandDispatcher<S> dispatcher,
            ArgumentGrammarRegistry registry,
            McArgUnpacker unpacker
    ) {
        Objects.requireNonNull(dispatcher, "dispatcher");
        return project(dispatcher.getRoot(), registry, unpacker);
    }

    public ProjectedCommandGrammar<S> project(
            RootCommandNode<S> root,
            ArgumentGrammarRegistry registry,
            McArgUnpacker unpacker
    ) {
        Objects.requireNonNull(root, "root");
        ArgumentGrammarRegistry resolvedRegistry =
                registry != null ? registry : ArgumentGrammarRegistry.createDefault();

        Dictionary<CommandTrackedInput<S>> dict = new Dictionary<>();
        IdentityHashMap<CommandNode<S>, NamedRule<CommandTrackedInput<S>, ParsedChainResult<S>>> nodeRules =
                new IdentityHashMap<>();
        ArrayDeque<CommandNode<S>> worklist = new ArrayDeque<>();
        int[] nextNodeId = {0};

        NamedRule<CommandTrackedInput<S>, ParsedChainResult<S>> rootRule =
                forwardNodeRule(root, dict, nodeRules, worklist, nextNodeId);

        while (!worklist.isEmpty()) {
            CommandNode<S> parentNode = worklist.removeFirst();
            NamedRule<CommandTrackedInput<S>, ParsedChainResult<S>> parentRuleRef = nodeRules.get(parentNode);

            Map<String, LiteralBranchInfo<S>> literalBranches = new LinkedHashMap<>();
            List<ArgumentBranchInfo<S>> argBranches = new ArrayList<>();

            for (CommandNode<S> child : parentNode.getChildren()) {
                CommandNode<S> redirect = child.getRedirect();
                boolean isRedirect = redirect != null;
                NamedRule<CommandTrackedInput<S>, ParsedChainResult<S>> nextRule;
                if (isRedirect) {
                    nextRule = forwardNodeRule(redirect, dict, nodeRules, worklist, nextNodeId);
                } else if (!child.getChildren().isEmpty()) {
                    nextRule = forwardNodeRule(child, dict, nodeRules, worklist, nextNodeId);
                } else {
                    nextRule = null;
                }

                if (child instanceof LiteralCommandNode<S> litNode) {
                    literalBranches.put(litNode.getLiteral(), new LiteralBranchInfo<>(litNode, nextRule, isRedirect));
                } else if (child instanceof ArgumentCommandNode<S, ?> argNode) {
                    NamedRule<CommandTrackedInput<S>, Object> argRule =
                            resolvedRegistry.resolve(dict, argNode.getType(), unpacker);
                    argBranches.add(new ArgumentBranchInfo<>(argNode, argRule, nextRule, isRedirect));
                }
            }

            @SuppressWarnings("unchecked")
            ArgumentBranchInfo<S>[] argArray = argBranches.toArray(ArgumentBranchInfo[]::new);
            dict.put(
                    parentRuleRef.name(),
                    new NodeChildrenRule<>(
                            parentNode,
                            literalBranches.isEmpty() ? Map.of() : Map.copyOf(literalBranches),
                            argArray
                    )
            );
        }

        Grammar<CommandTrackedInput<S>, ParsedChainResult<S>> grammar = new Grammar<>(dict, rootRule);
        return new ProjectedCommandGrammar<>(root, grammar, nodeRules);
    }

    private static <S> NamedRule<CommandTrackedInput<S>, ParsedChainResult<S>> forwardNodeRule(
            CommandNode<S> node,
            Dictionary<CommandTrackedInput<S>> dict,
            IdentityHashMap<CommandNode<S>, NamedRule<CommandTrackedInput<S>, ParsedChainResult<S>>> nodeRules,
            ArrayDeque<CommandNode<S>> worklist,
            int[] nextNodeId
    ) {
        NamedRule<CommandTrackedInput<S>, ParsedChainResult<S>> existing = nodeRules.get(node);
        if (existing != null) {
            return existing;
        }
        String label = describeNode(node);
        Atom<ParsedChainResult<S>> atom = Atom.of("node#" + (nextNodeId[0]++) + ":" + label);
        NamedRule<CommandTrackedInput<S>, ParsedChainResult<S>> ref = dict.forward(atom);
        nodeRules.put(node, ref);
        worklist.addLast(node);
        return ref;
    }

    private static String describeNode(CommandNode<?> node) {
        if (node instanceof RootCommandNode<?>) {
            return "root";
        }
        if (node instanceof LiteralCommandNode<?> lit) {
            return "lit(" + lit.getLiteral() + ")";
        }
        if (node instanceof ArgumentCommandNode<?, ?> arg) {
            return "arg(" + arg.getName() + ")";
        }
        return node.getName();
    }

    /**
     * Read-only introspection metadata exposed by projected Brigadier {@link CommandNode} rules
     * so universal spine compilers (such as the ASM Spine Compiler) can compile Brigadier command
     * tree steps directly into flat JVM bytecode without per-command hardcoding.
     */
    public interface ProjectedNodeRule<S> extends Rule<CommandTrackedInput<S>, ParsedChainResult<S>> {
        CommandNode<S> parentNode();
        Map<String, LiteralBranchInfo<S>> literalBranches();
        List<ArgumentBranchInfo<S>> argBranches();
    }

    public record LiteralBranchInfo<S>(
            LiteralCommandNode<S> node,
            NamedRule<CommandTrackedInput<S>, ParsedChainResult<S>> nextRule,
            boolean isRedirect
    ) {
    }

    public record ArgumentBranchInfo<S>(
            ArgumentCommandNode<S, ?> node,
            NamedRule<CommandTrackedInput<S>, Object> argRule,
            NamedRule<CommandTrackedInput<S>, ParsedChainResult<S>> nextRule,
            boolean isRedirect
    ) {
    }

    private static final class NodeChildrenRule<S> implements ProjectedNodeRule<S> {
        private final CommandNode<S> parentNode;
        private final Map<String, LiteralBranchInfo<S>> literalBranches;
        private final ArgumentBranchInfo<S>[] argBranches;
        private final List<ArgumentBranchInfo<S>> argBranchesView;

        NodeChildrenRule(
                CommandNode<S> parentNode,
                Map<String, LiteralBranchInfo<S>> literalBranches,
                ArgumentBranchInfo<S>[] argBranches
        ) {
            this.parentNode = parentNode;
            this.literalBranches = literalBranches;
            this.argBranches = argBranches;
            this.argBranchesView = List.of(argBranches);
        }

        @Override
        public CommandNode<S> parentNode() {
            return parentNode;
        }

        @Override
        public Map<String, LiteralBranchInfo<S>> literalBranches() {
            return literalBranches;
        }

        @Override
        public List<ArgumentBranchInfo<S>> argBranches() {
            return argBranchesView;
        }

        @Override
        public ParsedChainResult<S> parse(ParseState<CommandTrackedInput<S>> state) {
            CommandTrackedInput<S> input = state.input();
            int startPos = input.cursor();

            // 1. Exact Brigadier CommandNode.getRelevantNodes literal precedence:
            if (!literalBranches.isEmpty()) {
                while (input.canRead() && input.peek() != ' ') {
                    input.skip();
                }
                int wordEnd = input.cursor();
                String word = input.substring(startPos, wordEnd);
                LiteralBranchInfo<S> matchedLit = literalBranches.get(word);
                if (matchedLit != null) {
                    // Commit strictly to matchedLit: NEVER fall through to sibling arguments!
                    if (!input.canUse(matchedLit.node())) {
                        state.taintCurrentRule();
                        input.setCursor(startPos);
                        return null;
                    }
                    int relEnd = wordEnd - startPos;
                    RelativeParsedNode<S> parsedNode = new RelativeParsedNode<>(matchedLit.node(), 0, relEnd);
                    ParsedChainResult<S> result = advanceAfterNode(
                            state,
                            parentNode,
                            matchedLit.node(),
                            parsedNode,
                            null,
                            relEnd,
                            matchedLit.nextRule(),
                            matchedLit.isRedirect()
                    );
                    if (result == null) {
                        input.setCursor(startPos);
                    }
                    return result;
                }
                input.setCursor(startPos);
            }

            // 2. Exact registration-order ArgumentCommandNode evaluation with backtracking:
            for (int i = 0, n = argBranches.length; i < n; i++) {
                ArgumentBranchInfo<S> branch = argBranches[i];
                if (!input.canUse(branch.node())) {
                    state.taintCurrentRule();
                    continue;
                }
                input.setCursor(startPos);
                Object parsedArgValue = state.parse(branch.argRule());
                if (parsedArgValue == null) {
                    continue;
                }
                int argEnd = input.cursor();
                boolean hasMore = input.canRead();
                if (hasMore && input.peek() != ' ') {
                    input.setCursor(startPos);
                    continue;
                }
                int relEnd = argEnd - startPos;
                RelativeParsedNode<S> parsedNode = new RelativeParsedNode<>(branch.node(), 0, relEnd);
                RelativeParsedArg<S> parsedArg =
                        new RelativeParsedArg<>(branch.node().getName(), 0, relEnd, parsedArgValue);
                ParsedChainResult<S> result = advanceAfterNode(
                        state,
                        parentNode,
                        branch.node(),
                        parsedNode,
                        parsedArg,
                        relEnd,
                        branch.nextRule(),
                        branch.isRedirect()
                );
                if (result != null) {
                    return result;
                }
                if (branch.isRedirect() && hasMore) {
                    // Matches Brigadier CommandDispatcher.parseNodes: taking a redirect commits
                    // immediately and does not backtrack into later sibling ArgumentCommandNodes.
                    input.setCursor(startPos);
                    return null;
                }
                input.setCursor(startPos);
            }

            input.setCursor(startPos);
            return null;
        }
    }

    private static <S> ParsedChainResult<S> advanceAfterNode(
            ParseState<CommandTrackedInput<S>> state,
            CommandNode<S> parentNode,
            CommandNode<S> matchedNode,
            RelativeParsedNode<S> parsedNode,
            RelativeParsedArg<S> parsedArgOrNull,
            int relEnd,
            NamedRule<CommandTrackedInput<S>, ParsedChainResult<S>> nextRule,
            boolean isRedirect
    ) {
        CommandTrackedInput<S> input = state.input();

        // Case 1: At EOF -> DO NOT follow redirect! Succeed iff matchedNode.getCommand() != null.
        if (!input.canRead()) {
            Command<S> cmd = matchedNode.getCommand();
            if (cmd == null) {
                return null;
            }
            RelativeStage<S> stage = new RelativeStage<>(
                    parentNode,
                    List.of(parsedNode),
                    parsedArgOrNull != null ? List.of(parsedArgOrNull) : List.of(),
                    relEnd,
                    cmd,
                    matchedNode.getRedirectModifier(),
                    matchedNode.isFork()
            );
            return ParsedChainResult.leaf(stage);
        }

        // Case 2: Non-EOF -> Brigadier requires a single space separator ' '.
        if (input.peek() != ' ') {
            return null;
        }

        if (isRedirect) {
            input.skip(); // consume ' '
            // Reject trailing space after redirect.
            if (!input.canRead()) {
                return null;
            }
            if (!input.enterRedirect()) {
                // Taint so a maxRedirectDepth cutoff never poisons memo entries.
                state.taintCurrentRule();
                return null;
            }
            ParsedChainResult<S> tail;
            boolean exceededDepth = false;
            try {
                tail = state.parse(nextRule);
                if (tail != null && input.currentRedirectDepth() + tail.redirectCount() > input.maxRedirectDepth()) {
                    exceededDepth = true;
                    tail = null;
                }
            } finally {
                input.exitRedirect();
            }
            if (exceededDepth) {
                state.taintCurrentRule();
                return null;
            }
            if (tail == null) {
                return null;
            }
            RelativeStage<S> stage = new RelativeStage<>(
                    parentNode,
                    List.of(parsedNode),
                    parsedArgOrNull != null ? List.of(parsedArgOrNull) : List.of(),
                    relEnd,
                    matchedNode.getCommand(),
                    matchedNode.getRedirectModifier(),
                    matchedNode.isFork()
            );
            return ParsedChainResult.redirected(stage, relEnd + 1, tail);
        }

        // Non-redirect continuation: require ' ' followed by at least 1 char (rejects trailing space!).
        if (nextRule == null || !input.canRead(2)) {
            return null;
        }
        input.skip(); // consume ' '
        ParsedChainResult<S> sub = state.parse(nextRule);
        if (sub == null) {
            return null;
        }
        return sub.prependToHead(parentNode, parsedNode, parsedArgOrNull, relEnd + 1);
    }
}
