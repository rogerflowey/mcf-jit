package com.mcfjit.frontend.packrat.brigadier;

import com.mojang.brigadier.context.ParsedArgument;

import java.util.Objects;

/**
 * Immutable relative-offset representation of a parsed Brigadier argument value stored inside
 * Packrat memo values for zero-reparse cross-edit reuse.
 *
 * @param name     argument node name
 * @param relStart start offset relative to the enclosing {@link RelativeStage}'s {@code startPos}
 * @param relEnd   exclusive end offset relative to the enclosing {@link RelativeStage}'s {@code startPos}
 * @param value    parsed Brigadier argument object
 * @param <S>      Brigadier command source type
 */
public record RelativeParsedArg<S>(String name, int relStart, int relEnd, Object value) {

    public RelativeParsedArg {
        Objects.requireNonNull(name, "name");
        if (relStart < 0) {
            throw new IllegalArgumentException("relStart must be >= 0, got " + relStart);
        }
        if (relEnd < relStart) {
            throw new IllegalArgumentException("relEnd (" + relEnd + ") must be >= relStart (" + relStart + ")");
        }
    }

    public RelativeParsedArg<S> shifted(int delta) {
        if (delta == 0) {
            return this;
        }
        return new RelativeParsedArg<>(name, relStart + delta, relEnd + delta, value);
    }

    public ParsedArgument<S, Object> materialize(int stageAbsStart) {
        return new ParsedArgument<>(
                stageAbsStart + relStart,
                stageAbsStart + relEnd,
                OpaqueArgumentRule.unwrapNullSentinel(value)
        );
    }
}
