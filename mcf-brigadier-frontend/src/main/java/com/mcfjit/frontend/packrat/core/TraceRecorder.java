package com.mcfjit.frontend.packrat.core;

import java.util.ArrayList;
import java.util.List;

/**
 * Optional derivation tree recorder attached to {@link IncrementalParseState}.
 * Produces a {@link DerivationNode} tree covering every {@link NamedRule} invocation (both hits
 * and misses, both successes and failures).
 */
public final class TraceRecorder {

    private final List<List<DerivationNode>> childStack = new ArrayList<>();
    private DerivationNode root;

    void reset() {
        childStack.clear();
        root = null;
    }

    void enterRule() {
        childStack.add(new ArrayList<>());
    }

    void exitRule(MemoEntry entry) {
        exitRule(
                entry.ruleId(),
                entry.startPos(),
                entry.value(),
                entry.consumedLength(),
                entry.examinedLength()
        );
    }

    void exitRule(int ruleId, int startPos, Object value, int consumedLength, int examinedLength) {
        List<DerivationNode> children = childStack.removeLast();
        DerivationNode node = new DerivationNode(
                ruleId,
                startPos,
                consumedLength,
                examinedLength,
                value != null,
                value,
                false,
                children.isEmpty() ? List.of() : List.copyOf(children)
        );
        attachNode(node);
    }

    void abortRule() {
        if (!childStack.isEmpty()) {
            childStack.removeLast();
        }
    }

    void recordMemoHit(MemoEntry entry, boolean reusedFromPrevious) {
        recordMemoHit(
                entry.ruleId(),
                entry.startPos(),
                entry.value(),
                entry.consumedLength(),
                entry.examinedLength(),
                reusedFromPrevious
        );
    }

    void recordMemoHit(
            int ruleId,
            int startPos,
            Object value,
            int consumedLength,
            int examinedLength,
            boolean reusedFromPrevious
    ) {
        DerivationNode leaf = new DerivationNode(
                ruleId,
                startPos,
                consumedLength,
                examinedLength,
                value != null,
                value,
                reusedFromPrevious,
                List.of()
        );
        attachNode(leaf);
    }

    private void attachNode(DerivationNode node) {
        if (childStack.isEmpty()) {
            this.root = node;
        } else {
            childStack.getLast().add(node);
        }
    }

    /** Returns the recorded top-level derivation node, or {@code null} if no rule has been parsed. */
    public DerivationNode root() {
        return root;
    }
}
