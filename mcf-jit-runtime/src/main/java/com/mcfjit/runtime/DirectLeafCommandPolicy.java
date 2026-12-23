package com.mcfjit.runtime;

import java.util.Set;

/**
 * Shared Vanilla command-root classification policy for direct leaf dispatch, pooled
 * {@code MutableCssView} eligibility, and in-place block-section cache preservation
 * (shared across MC 1.21.x and 26.x {@code CommandDispatchRuntimeOps}).
 */
public final class DirectLeafCommandPolicy {

    public static final int LEAF_NONE = 0;
    public static final int LEAF_SAFE = 1;
    public static final int LEAF_WATERMARK = 2;

    /** Depth-indexed {@code MutableCssView} pool capacity for reentrant {@code LEAF_WATERMARK} commands. */
    public static final int MUTABLE_CSS_POOL_SIZE = 8;

    /**
     * Explicit allowlist of provably non-reentrant Vanilla leaf command roots safe for direct
     * {@code Command.run} execution without queueing onto {@code ExecutionContext}.
     */
    public static final Set<String> DIRECT_LEAF_SAFE_ROOTS = Set.of(
            "attribute", "bossbar", "clone", "data", "difficulty",
            "experience", "fill", "fillbiome", "forceload", "gamerule", "list",
            "me", "msg", "particle", "place", "playsound", "random", "rotate",
            "say", "schedule", "scoreboard", "seed", "setblock", "setworldspawn", "spawnpoint",
            "stopwatch", "stopsound", "tag", "team", "teammsg", "tell", "tellraw",
            "tick", "time", "title", "tm", "trigger", "w", "waypoint", "weather", "worldborder", "xp"
    );

    /**
     * Explicit allowlist of synchronous Vanilla root commands safe to execute with a pooled
     * {@code MutableCssView} (Stage 3A.3). Async/chat commands ({@code say}, {@code tellraw},
     * {@code msg}, {@code tell}, {@code w}, {@code me}, {@code teammsg}, {@code tm}) and ALL
     * unknown/modded root commands ALWAYS receive a clean immutable Vanilla snapshot.
     */
    public static final Set<String> MUTABLE_CSS_SAFE_ROOTS = Set.of(
            // Non-chat LEAF_SAFE Vanilla roots
            "attribute", "bossbar", "clone", "data", "defaultgamemode", "difficulty",
            "experience", "fill", "fillbiome", "forceload", "gamemode", "gamerule", "list",
            "particle", "place", "playsound", "random", "rotate",
            "schedule", "scoreboard", "seed", "setblock", "setworldspawn", "spawnpoint",
            "spectate", "stopwatch", "stopsound", "tag", "team",
            "tick", "time", "title", "trigger", "waypoint", "weather", "worldborder", "xp",
            // Synchronous Vanilla LEAF_WATERMARK roots (pooled by nesting depth)
            "advancement", "clear", "damage", "effect", "enchant", "give", "item",
            "kill", "loot", "recipe", "ride", "spreadplayers", "summon", "teleport", "tp"
    );

    /** Control-flow / meta roots that MUST ALWAYS execute via {@code ExecutionContext}. */
    public static final Set<String> DIRECT_LEAF_FORBIDDEN_ROOTS = Set.of(
            "execute", "return", "function", "debug"
    );

    private DirectLeafCommandPolicy() {}

    public static String firstCommandToken(String trimmedCmd) {
        if (trimmedCmd == null || trimmedCmd.isEmpty()) return "";
        int sp = trimmedCmd.indexOf(' ');
        return sp < 0 ? trimmedCmd : trimmedCmd.substring(0, sp);
    }

    public static String trimOptionalPrefix(String s) {
        return s.startsWith("/") ? s.substring(1) : s;
    }

    public static boolean isDirectLeafSafeRoot(String trimmedCmd) {
        return DIRECT_LEAF_SAFE_ROOTS.contains(firstCommandToken(trimmedCmd));
    }

    public static boolean isMutableCssSafeRoot(String root) {
        return MUTABLE_CSS_SAFE_ROOTS.contains(root);
    }

    /**
     * Pure in-place {@code LevelChunkSection.PalettedContainer} mutators that NEVER unload chunks
     * or swap {@code LevelChunkSection} references (Stage 3A.4).
     */
    public static boolean isInPlaceBlockMutatorRoot(String root) {
        return "setblock".equals(root) || "fill".equals(root) || "clone".equals(root);
    }

    public static boolean isSingleBareMacroVar(String trimmed) {
        return trimmed.startsWith("$(") && trimmed.endsWith(")") && trimmed.indexOf(')') == trimmed.length() - 1;
    }

    /**
     * Classifies a single-stage non-{@code CustomCommandExecutor} command string into
     * {@link #LEAF_NONE}, {@link #LEAF_SAFE}, or {@link #LEAF_WATERMARK}.
     */
    public static int classifyLeafRoot(String trimmedCmd) {
        String root = firstCommandToken(trimmedCmd);
        if (root.isEmpty() || DIRECT_LEAF_FORBIDDEN_ROOTS.contains(root)) {
            return LEAF_NONE;
        }
        return DIRECT_LEAF_SAFE_ROOTS.contains(root) ? LEAF_SAFE : LEAF_WATERMARK;
    }
}
