package com.mcfjit.frontend.packrat.brigadier;

import com.mojang.brigadier.context.ParsedCommandNode;
import com.mojang.brigadier.context.StringRange;
import com.mojang.brigadier.tree.CommandNode;

import java.util.Objects;

/**
 * Immutable relative-offset representation of a matched Brigadier {@link CommandNode} stored
 * inside Packrat memo values so subtrees can be shifted across length-changing edits without
 * re-parsing.
 *
 * @param node     matched Brigadier command node
 * @param relStart start offset relative to the enclosing {@link RelativeStage}'s {@code startPos}
 * @param relEnd   exclusive end offset relative to the enclosing {@link RelativeStage}'s {@code startPos}
 * @param <S>      Brigadier command source type
 */
public record RelativeParsedNode<S>(CommandNode<S> node, int relStart, int relEnd) {

    public RelativeParsedNode {
        Objects.requireNonNull(node, "node");
        if (relStart < 0) {
            throw new IllegalArgumentException("relStart must be >= 0, got " + relStart);
        }
        if (relEnd < relStart) {
            throw new IllegalArgumentException("relEnd (" + relEnd + ") must be >= relStart (" + relStart + ")");
        }
    }

    public RelativeParsedNode<S> shifted(int delta) {
        if (delta == 0) {
            return this;
        }
        return new RelativeParsedNode<>(node, relStart + delta, relEnd + delta);
    }

    public ParsedCommandNode<S> materialize(int stageAbsStart) {
        return new ParsedCommandNode<>(node, StringRange.between(stageAbsStart + relStart, stageAbsStart + relEnd));
    }
}
