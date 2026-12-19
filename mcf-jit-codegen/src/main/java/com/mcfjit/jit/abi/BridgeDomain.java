package com.mcfjit.jit.abi;

/**
 * Domain partition for version-specific static runtime bridge classes (ADR-4).
 * <p>
 * Allows MC version adapters (e.g. {@code :mc26}) to split the legacy monolithic
 * {@code Mc*RuntimeOps} class into cohesive domain-specific bridge classes while
 * legacy single-owner specs default every domain to {@link RuntimeAbiSpec#runtimeOpsOwner()}.
 */
public enum BridgeDomain {
    /** Scoreboard reads, writes, triggers, resets, and complex multi-target score ops. */
    SCORE,
    /** Entity selector resolution, relation traversal, and entity counting/presence checks. */
    SELECTOR,
    /** Entity properties, field reads/writes, tags, teleports, rotations, facing, summon, kill, items. */
    ENTITY,
    /** Block/chunk/biome/heightmap queries, dimension coordinate scaling, world random &amp; time queries. */
    BLOCK,
    /** Command storage, entity/block NBT path access, and {@code execute store} sink commits. */
    NBT,
    /** Macro argument binding, opaque/annotated/visual/vanilla/template actions, and stack-depth heap-queue trampoline. */
    COMMAND,
    /** Native predicate helpers, inline/named predicate evaluation, and compile-time decoded residual predicates. */
    PREDICATE
}
