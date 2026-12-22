package com.mcfjit.frontend.packrat.brigadier;

import com.mcfjit.frontend.McArgUnpacker;
import com.mcfjit.ir.model.NbtValue;
import com.mojang.brigadier.context.ParsedArgument;

import java.util.EnumSet;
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
        return materialize(stageAbsStart, null);
    }

    public ParsedArgument<S, Object> materialize(int stageAbsStart, McArgUnpacker unpacker) {
        Object unwrapped = OpaqueArgumentRule.unwrapNullSentinel(value);
        Object safeVal = defensiveClone(unwrapped, unpacker);
        return new ParsedArgument<>(
                stageAbsStart + relStart,
                stageAbsStart + relEnd,
                safeVal
        );
    }

    private static Object defensiveClone(Object val, McArgUnpacker unpacker) {
        if (val == null) {
            return null;
        }
        if (unpacker != null) {
            Object safe = unpacker.safeCachedArgValue(val);
            if (safe != null) {
                return safe;
            }
        }
        if (val instanceof NbtValue nv) {
            return nv.deepCopy();
        }
        if (val instanceof EnumSet<?> es) {
            return es.clone();
        }
        return val;
    }
}
