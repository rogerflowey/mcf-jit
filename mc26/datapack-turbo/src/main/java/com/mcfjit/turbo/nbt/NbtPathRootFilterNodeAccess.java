package com.mcfjit.turbo.nbt;

import java.util.Set;

/**
 * Duck interface applied to {@code NbtPathArgument$MatchRootObjectNode} exposing the immutable
 * set of top-level keys parsed from the root compound pattern (ADR-6).
 */
public interface NbtPathRootFilterNodeAccess {
    Set<String> dpturbo$rootFilterKeys();
}
