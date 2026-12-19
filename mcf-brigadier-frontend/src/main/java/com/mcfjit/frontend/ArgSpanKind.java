package com.mcfjit.frontend;

/**
 * Coarse argument span grammar classification used by {@code TemplateCommandParser}
 * to collapse 100+ Minecraft commands down to ~15 argument parsing rules (ADR-1).
 * <p>
 * Version adapters map each version-specific {@code net.minecraft.commands.arguments.*}
 * {@code ArgumentType} class to one of these span kinds via
 * {@link McArgUnpacker#classifyArgumentType(com.mojang.brigadier.arguments.ArgumentType)}.
 */
public enum ArgSpanKind {
    /**
     * Single whitespace-delimited token (numbers, identifiers, objective names,
     * score holders, ranges, swizzles, operators, slot names, enums, etc.).
     */
    SCALAR_SINGLE_WORD,

    /**
     * 2-token coordinates or rotation ({@code <x> <z>} or {@code <yaw> <pitch>},
     * optionally relative {@code ~}), or a single pure macro variable {@code $(rot)}.
     */
    VEC2_OR_ROT,

    /**
     * 3-token world/local coordinates or block position ({@code <x> <y> <z>},
     * {@code ~dx ~dy ~dz}, {@code ^lx ^ly ^lz}), or a single pure macro variable {@code $(pos)}.
     */
    VEC3_OR_BLOCKPOS,

    /**
     * Minecraft entity selector ({@code @s}, {@code @e[tag=$(t),nbt={...}]}, player name, UUID)
     * with balanced {@code []}/{@code {}}/quote delimiters.
     */
    ENTITY_SELECTOR,

    /**
     * SNBT compound or arbitrary NBT tag ({@code {Health:$(hp)f}}, {@code [1,2]}, or pure {@code $(nbt)})
     * with balanced {@code {}}/ {@code []}/quote delimiters.
     */
    COMPOUND_OR_NBT,

    /**
     * Minecraft NBT path ({@code arr[$(i)].x}, {@code Items[{id:"$(id)"}].count})
     * with balanced {@code []}/{@code {}}/quote delimiters.
     */
    NBT_PATH,

    /**
     * Block state / block predicate / item stack / item predicate
     * ({@code minecraft:stone[facing=$(f)]}, {@code diamond_sword[custom_name=...]}),
     * with balanced {@code []}/{@code {}}/quote delimiters.
     */
    BLOCK_OR_ITEM,

    /**
     * Greedy argument consuming all remaining input to end-of-line (e.g. {@code MessageArgument},
     * {@code StringArgumentType.greedyString()}).
     */
    GREEDY_TAIL,

    /**
     * Unrecognized or modded {@code ArgumentType}.
     * Static occurrences still parse via {@code ArgumentType.parse}, while any occurrence
     * containing {@code $(...)} fails closed to full Vanilla {@code StringTemplate} expansion.
     */
    UNKNOWN
}
