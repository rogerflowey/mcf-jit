package com.mcfjit.fabric12111;

import com.mojang.brigadier.StringReader;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import net.minecraft.advancements.criterion.NbtPredicate;
import net.minecraft.commands.arguments.NbtPathArgument;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtUtils;
import net.minecraft.util.ProblemReporter;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.storage.TagValueOutput;
import org.jetbrains.annotations.Nullable;

import java.util.Set;
import java.util.concurrent.atomic.LongAdder;

/**
 * General, zero-special-case Entity NBT filtering bridge backed by {@link FilteringValueOutput}.
 * <p>
 * Intentionally free of any {@code mcf-ir} / {@code mcf-jit} dependencies so it can be relocated
 * cleanly into a standalone Vanilla-mechanism module.
 * <p>
 * Preserves 100% bit-exact parity with Vanilla MC 1.21.11 {@link NbtPredicate#getEntityTagToCompare(Entity)}
 * and {@link net.minecraft.server.commands.data.EntityDataAccessor#getData()} (which delegates directly to
 * {@code NbtPredicate.getEntityTagToCompare(entity)}), including synthetic {@code SelectedItem} synthesis
 * for {@link Player} entities.
 */
public final class EntityNbtFilterBridge {

    private static final LongAdder FILTERED_ENTITY_NBT_READS = new LongAdder();
    private static final LongAdder FILTERED_ENTITY_NBT_PREDICATES = new LongAdder();
    private static final LongAdder UNFILTERED_ENTITY_NBT_FALLBACKS = new LongAdder();

    private EntityNbtFilterBridge() {}

    public static long getFilteredEntityNbtReads() {
        return FILTERED_ENTITY_NBT_READS.sum();
    }

    public static long getFilteredEntityNbtPredicates() {
        return FILTERED_ENTITY_NBT_PREDICATES.sum();
    }

    public static long getUnfilteredEntityNbtFallbacks() {
        return UNFILTERED_ENTITY_NBT_FALLBACKS.sum();
    }

    public static void resetStats() {
        FILTERED_ENTITY_NBT_READS.reset();
        FILTERED_ENTITY_NBT_PREDICATES.reset();
        UNFILTERED_ENTITY_NBT_FALLBACKS.reset();
    }

    // =========================================================================
    // 1. FILTERED ENTITY NBT EXTRACTION
    // =========================================================================

    /**
     * Saves only a single top-level key from {@code entity} into a {@link CompoundTag},
     * matching {@link NbtPredicate#getEntityTagToCompare(Entity)} bit-for-bit on that key.
     * <p>
     * If {@code wantedKey} is {@code "SelectedItem"}, {@code Entity.saveWithoutId} is skipped
     * completely (in MC 1.21.11, {@code SelectedItem} is synthesized solely for {@link Player}
     * by {@code NbtPredicate.getEntityTagToCompare}; no entity writes it inside {@code saveWithoutId}).
     */
    public static CompoundTag saveFilteredSingle(Entity entity, String wantedKey) {
        if (NbtPredicate.SELECTED_ITEM_TAG.equals(wantedKey)) {
            if (entity instanceof Player player) {
                ItemStack selected = player.getInventory().getSelectedItem();
                if (!selected.isEmpty()) {
                    TagValueOutput out = TagValueOutput.createWithContext(ProblemReporter.DISCARDING, entity.registryAccess());
                    out.store(NbtPredicate.SELECTED_ITEM_TAG, ItemStack.CODEC, selected);
                    return out.buildResult();
                }
            }
            return new CompoundTag();
        }
        TagValueOutput delegate = TagValueOutput.createWithContext(ProblemReporter.DISCARDING, entity.registryAccess());
        FilteringValueOutput filtered = FilteringValueOutput.forSingleKey(delegate, wantedKey);
        entity.saveWithoutId(filtered);
        return delegate.buildResult();
    }

    /**
     * Saves only the specified top-level keys from {@code entity} into a {@link CompoundTag},
     * matching {@link NbtPredicate#getEntityTagToCompare(Entity)} bit-for-bit on those keys.
     */
    public static CompoundTag saveFiltered(Entity entity, Set<String> wantedTopLevelKeys) {
        int size = wantedTopLevelKeys.size();
        if (size == 0) {
            return new CompoundTag();
        }
        if (size == 1) {
            return saveFilteredSingle(entity, wantedTopLevelKeys.iterator().next());
        }
        TagValueOutput delegate = TagValueOutput.createWithContext(ProblemReporter.DISCARDING, entity.registryAccess());
        FilteringValueOutput filtered = FilteringValueOutput.forKeys(delegate, wantedTopLevelKeys);
        entity.saveWithoutId(filtered);
        if (wantedTopLevelKeys.contains(NbtPredicate.SELECTED_ITEM_TAG) && entity instanceof Player player) {
            ItemStack selected = player.getInventory().getSelectedItem();
            if (!selected.isEmpty()) {
                delegate.store(NbtPredicate.SELECTED_ITEM_TAG, ItemStack.CODEC, selected);
            }
        }
        return delegate.buildResult();
    }

    /**
     * Unfiltered fallback matching {@link NbtPredicate#getEntityTagToCompare(Entity)} and
     * {@link net.minecraft.server.commands.data.EntityDataAccessor#getData()} bit-for-bit
     * (using {@link ProblemReporter#DISCARDING}).
     */
    public static CompoundTag saveUnfiltered(Entity entity) {
        UNFILTERED_ENTITY_NBT_FALLBACKS.increment();
        TagValueOutput out = TagValueOutput.createWithContext(ProblemReporter.DISCARDING, entity.registryAccess());
        entity.saveWithoutId(out);
        if (entity instanceof Player player) {
            ItemStack selected = player.getInventory().getSelectedItem();
            if (!selected.isEmpty()) {
                out.store(NbtPredicate.SELECTED_ITEM_TAG, ItemStack.CODEC, selected);
            }
        }
        return out.buildResult();
    }

    /**
     * Saves either the single {@code topKey} (when non-null) or falls back cleanly to {@link #saveUnfiltered(Entity)}.
     * Records filtered read / unfiltered fallback counters accordingly.
     */
    public static CompoundTag saveForTopKey(Entity entity, @Nullable String topKey) {
        if (topKey != null) {
            FILTERED_ENTITY_NBT_READS.increment();
            return saveFilteredSingle(entity, topKey);
        }
        return saveUnfiltered(entity);
    }

    /**
     * Saves the minimal top-level entity NBT needed to evaluate a Vanilla {@link NbtPathArgument.NbtPath}.
     * <p>
     * Never filters root-level {@code MatchRootObjectNode} paths (e.g. {@code {Health:20.0f}}),
     * preserving exact {@code DataCommands.getData} {@code CompoundTag.size()} semantics.
     */
    public static CompoundTag saveForPath(Entity entity, @Nullable NbtPathArgument.NbtPath path) {
        return saveForTopKey(entity, extractTopLevelKey(path));
    }

    /**
     * Saves a filtered subset of top-level keys for entity read operations (e.g. macro parameter binding)
     * and records the filtered read counter.
     */
    public static CompoundTag saveFilteredForRead(Entity entity, Set<String> wantedKeys) {
        FILTERED_ENTITY_NBT_READS.increment();
        return saveFiltered(entity, wantedKeys);
    }

    // =========================================================================
    // 2. NBT PREDICATE MATCHING (@e[nbt={...}] / @e[nbt=!{...}])
    // =========================================================================

    /**
     * Matches {@code entity} against {@code expected} with 100% bit-exact parity to
     * {@link NbtPredicate#matches(Entity)} while only serializing top-level keys present in {@code expected}.
     */
    public static boolean matchesNbtPredicate(Entity entity, CompoundTag expected) {
        int size = expected.size();
        if (size == 0) {
            return true;
        }
        if (size == 1) {
            return matchesNbtPredicateSingle(entity, expected, expected.keySet().iterator().next());
        }
        return matchesNbtPredicateMulti(entity, expected, expected.keySet());
    }

    /**
     * Hot single-key predicate matching overload avoiding repeated key-set iteration.
     */
    public static boolean matchesNbtPredicateSingle(Entity entity, CompoundTag expected, String singleKey) {
        FILTERED_ENTITY_NBT_PREDICATES.increment();
        CompoundTag partial = saveFilteredSingle(entity, singleKey);
        return NbtUtils.compareNbt(expected, partial, true);
    }

    /**
     * Hot multi-key predicate matching overload using a pre-captured immutable wanted key set.
     */
    public static boolean matchesNbtPredicateMulti(Entity entity, CompoundTag expected, Set<String> wantedKeys) {
        FILTERED_ENTITY_NBT_PREDICATES.increment();
        CompoundTag partial = saveFiltered(entity, wantedKeys);
        return NbtUtils.compareNbt(expected, partial, true);
    }

    // =========================================================================
    // 3. TOP-LEVEL ROOT KEY EXTRACTION FROM NBT PATHS
    // =========================================================================

    /**
     * Extracts the required top-level root compound key from a Vanilla {@link NbtPathArgument.NbtPath},
     * or returns {@code null} if the path starts with a root filter ({@code {...}}), list selector,
     * or cannot be statically mapped to a single top-level key.
     */
    public static @Nullable String extractTopLevelKey(@Nullable NbtPathArgument.NbtPath path) {
        if (path == null) return null;
        return extractTopLevelKey(path.asString());
    }

    /**
     * Extracts the top-level root compound key from a raw Minecraft NBT path string,
     * matching MC 1.21.11 {@link NbtPathArgument}'s node lexer rules:
     * <ul>
     *   <li>{@code Xp} &rarr; {@code "Xp"}</li>
     *   <li>{@code VillagerData.level} &rarr; {@code "VillagerData"}</li>
     *   <li>{@code VillagerData{level:2}.profession} &rarr; {@code "VillagerData"}</li>
     *   <li>{@code Inventory[0].components."minecraft:custom_data"} &rarr; {@code "Inventory"}</li>
     *   <li>{@code Pos[1]} &rarr; {@code "Pos"}</li>
     *   <li>{@code "minecraft:custom"} &rarr; {@code "minecraft:custom"}</li>
     *   <li>{@code "quoted.key".sub} &rarr; {@code "quoted.key"}</li>
     *   <li>{@code 'quoted.key'.sub} &rarr; {@code "quoted.key"}</li>
     *   <li>{@code {Filter:1}} / {@code {Filter:1}.Xp} / {@code [0]} / {@code ""} &rarr; {@code null}</li>
     * </ul>
     */
    public static @Nullable String extractTopLevelKey(@Nullable String rawPath) {
        if (rawPath == null || rawPath.isEmpty()) return null;
        char first = rawPath.charAt(0);
        if (first == '{' || first == '[' || first == '.' || first == ' ' || first == '}' || first == ']') {
            return null;
        }
        if (first == '"' || first == '\'') {
            StringReader reader = new StringReader(rawPath);
            try {
                String key = reader.readString();
                if (key.isEmpty()) return null;
                if (reader.canRead()) {
                    char next = reader.peek();
                    if (next != '.' && next != '[' && next != '{') {
                        return null;
                    }
                }
                return key;
            } catch (CommandSyntaxException e) {
                return null;
            }
        }
        int len = rawPath.length();
        int i = 0;
        while (i < len && isAllowedInUnquotedName(rawPath.charAt(i))) {
            i++;
        }
        if (i == 0) return null;
        if (i < len) {
            char next = rawPath.charAt(i);
            if (next != '.' && next != '[' && next != '{') {
                return null;
            }
        }
        return rawPath.substring(0, i);
    }

    /**
     * Mirrors {@code NbtPathArgument.isAllowedInUnquotedName(char)} in MC 1.21.11.
     */
    private static boolean isAllowedInUnquotedName(char c) {
        return c != ' ' && c != '"' && c != '\'' && c != '[' && c != ']' && c != '.' && c != '{' && c != '}';
    }
}
