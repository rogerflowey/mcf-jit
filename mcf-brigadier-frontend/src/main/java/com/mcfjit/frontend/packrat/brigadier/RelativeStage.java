package com.mcfjit.frontend.packrat.brigadier;

import com.mojang.brigadier.Command;
import com.mojang.brigadier.RedirectModifier;
import com.mojang.brigadier.tree.CommandNode;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Immutable relative-offset representation of a single Brigadier {@code CommandContext} stage
 * (either a redirected modifier stage or the terminal executable stage).
 * <p>
 * All node and argument spans are stored relative to this stage's own {@code startPos}, allowing
 * Packrat memo entries to shift across arbitrary length-changing edits with zero re-parsing.
 *
 * @param rootNode       stage root node ({@code dispatcher.getRoot()} or the redirect target node)
 * @param nodes          matched command nodes in parse order with relative spans
 * @param args           matched parsed arguments in parse order with relative spans
 * @param relativeLength total span length of this stage (excluding trailing separator space)
 * @param command        terminal command of the last matched node in this stage (may be {@code null})
 * @param modifier       redirect modifier of the last matched node in this stage (may be {@code null})
 * @param forks          whether the last matched node in this stage forks execution
 * @param <S>            Brigadier command source type
 */
public record RelativeStage<S>(
        CommandNode<S> rootNode,
        List<RelativeParsedNode<S>> nodes,
        List<RelativeParsedArg<S>> args,
        int relativeLength,
        Command<S> command,
        RedirectModifier<S> modifier,
        boolean forks
) {

    public RelativeStage {
        Objects.requireNonNull(rootNode, "rootNode");
        nodes = List.copyOf(Objects.requireNonNull(nodes, "nodes"));
        args = List.copyOf(Objects.requireNonNull(args, "args"));
        if (relativeLength < 0) {
            throw new IllegalArgumentException("relativeLength must be >= 0, got " + relativeLength);
        }
    }

    /**
     * Prepends a matched parent-level node (and optional argument) to this stage continuation,
     * shifting existing relative offsets by {@code childOffset}.
     */
    public RelativeStage<S> prependNode(
            CommandNode<S> newRootNode,
            RelativeParsedNode<S> prefixNode,
            RelativeParsedArg<S> prefixArgOrNull,
            int childOffset
    ) {
        Objects.requireNonNull(newRootNode, "newRootNode");
        Objects.requireNonNull(prefixNode, "prefixNode");
        if (childOffset < 0) {
            throw new IllegalArgumentException("childOffset must be >= 0, got " + childOffset);
        }

        List<RelativeParsedNode<S>> combinedNodes = new ArrayList<>(nodes.size() + 1);
        combinedNodes.add(prefixNode);
        for (int i = 0, n = nodes.size(); i < n; i++) {
            combinedNodes.add(nodes.get(i).shifted(childOffset));
        }

        List<RelativeParsedArg<S>> combinedArgs;
        if (prefixArgOrNull == null && args.isEmpty()) {
            combinedArgs = List.of();
        } else {
            combinedArgs = new ArrayList<>(args.size() + (prefixArgOrNull != null ? 1 : 0));
            if (prefixArgOrNull != null) {
                combinedArgs.add(prefixArgOrNull);
            }
            for (int i = 0, n = args.size(); i < n; i++) {
                combinedArgs.add(args.get(i).shifted(childOffset));
            }
        }

        return new RelativeStage<>(
                newRootNode,
                combinedNodes,
                combinedArgs,
                childOffset + relativeLength,
                command,
                modifier,
                forks
        );
    }

    /**
     * Verifies {@link CommandNode#canUse(Object)} for every node matched in this stage.
     * Returns {@code true} when {@code source == null} (source-less mode).
     */
    public boolean canUseAllNodes(S source) {
        if (source == null) {
            return true;
        }
        for (int i = 0, n = nodes.size(); i < n; i++) {
            if (!nodes.get(i).node().canUse(source)) {
                return false;
            }
        }
        return true;
    }
}
