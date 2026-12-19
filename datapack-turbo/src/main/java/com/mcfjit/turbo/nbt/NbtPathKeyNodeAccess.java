package com.mcfjit.turbo.nbt;

/**
 * Duck interface applied to {@code NbtPathArgument$CompoundChildNode} and
 * {@code NbtPathArgument$MatchObjectNode} exposing their parsed field name directly (ADR-6).
 */
public interface NbtPathKeyNodeAccess {
    String dpturbo$nodeKey();
}
