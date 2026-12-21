package com.mcfjit.frontend.packrat.core;

import java.util.List;
import java.util.Objects;

/**
 * Lightweight recorded derivation node for a single {@link NamedRule} invocation during a traced
 * parse. Captures both succeeded and failed rule evaluations (including failed earlier alternatives)
 * and distinguishes cross-edit reused leaves ({@code reusedFromPrevious == true}) from freshly
 * executed subtrees.
 */
public record DerivationNode(
        int ruleId,
        int startPos,
        int consumedLength,
        int examinedLength,
        boolean succeeded,
        Object value,
        boolean reusedFromPrevious,
        List<DerivationNode> children
) {

    public DerivationNode {
        Objects.requireNonNull(children, "children");
    }

    public int endPos() {
        return startPos + consumedLength;
    }

    public int maxExaminedExclusive() {
        return startPos + examinedLength;
    }
}
