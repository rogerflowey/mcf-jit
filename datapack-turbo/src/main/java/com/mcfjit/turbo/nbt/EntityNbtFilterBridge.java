package com.mcfjit.turbo.nbt;

import com.mcfjit.turbo.TurboConfig;
import com.mcfjit.turbo.TurboStats;
import com.mojang.brigadier.StringReader;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import net.minecraft.advancements.criterion.NbtPredicate;
import net.minecraft.commands.arguments.NbtPathArgument;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtUtils;
//? if >=1.21.6 {
import net.minecraft.util.ProblemReporter;
import net.minecraft.world.level.storage.TagValueOutput;
//? } else {
//import net.minecraft.nbt.Tag;
//? }
import net.minecraft.world.entity.Entity;
//? if >=1.21.11 {
import net.minecraft.world.entity.npc.villager.AbstractVillager;
//? } else {
//import net.minecraft.world.entity.npc.AbstractVillager;
//? }
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import org.jetbrains.annotations.Nullable;

import java.util.Set;

/**
 * General, zero-special-case Entity NBT filtering bridge backed by {@link FilteringValueOutput}.
 * <p>
 * Completely standalone (zero {@code mcf-ir} / {@code mcf-jit} dependencies) and shared by both
 * Vanilla hooks in {@code datapack_turbo} and compiled runtime calls in {@code mcf_jit}.
 * All high-level entry points are gated by {@link TurboConfig#nbtFilterEnabled}.
 * <p>
 * Preserves 100% bit-exact parity with Vanilla MC 1.21.11 {@link NbtPredicate#getEntityTagToCompare(Entity)}
 * and {@link net.minecraft.server.commands.data.EntityDataAccessor#getData()} (which delegates directly to
 * {@code NbtPredicate.getEntityTagToCompare(entity)}), including synthetic {@code SelectedItem} synthesis
 * for {@link Player} entities.
 */
public final class EntityNbtFilterBridge {

    private EntityNbtFilterBridge() {}

    public static long getFilteredEntityNbtReads() {
        return TurboStats.nbtFilteredReads();
    }

    public static long getFilteredEntityNbtPredicates() {
        return TurboStats.nbtFilteredPredicates();
    }

    public static long getUnfilteredEntityNbtFallbacks() {
        return TurboStats.nbtUnfilteredFallbacks();
    }

    public static void resetStats() {
        TurboStats.resetNbt();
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
        //? if >=1.21.6 {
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
        //? } else {
        //if ("SelectedItem".equals(wantedKey)) {
        //    CompoundTag out = new CompoundTag();
        //    if (entity instanceof Player player) {
        //        ItemStack selected = player.getInventory().getSelected();
        //        if (!selected.isEmpty()) {
        //            Tag saved = selected.save(entity.registryAccess());
        //            out.put("SelectedItem", saved);
        //        }
        //    }
        //    return out;
        //}
        //FilteringCompoundTag filtered = FilteringCompoundTag.forSingleKey(wantedKey);
        //entity.saveWithoutId(filtered);
        //return filtered.toPlainCompoundTag();
        //? }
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
        //? if >=1.21.6 {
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
        //? } else {
        //FilteringCompoundTag filtered = FilteringCompoundTag.forKeys(wantedTopLevelKeys);
        //entity.saveWithoutId(filtered);
        //CompoundTag result = filtered.toPlainCompoundTag();
        //if (wantedTopLevelKeys.contains("SelectedItem") && entity instanceof Player player) {
        //    ItemStack selected = player.getInventory().getSelected();
        //    if (!selected.isEmpty()) {
        //        result.put("SelectedItem", selected.save(entity.registryAccess()));
        //    }
        //}
        //return result;
        //? }
    }

    /**
     * Unfiltered fallback matching {@link NbtPredicate#getEntityTagToCompare(Entity)} and
     * {@link net.minecraft.server.commands.data.EntityDataAccessor#getData()} bit-for-bit.
     */
    public static CompoundTag saveUnfiltered(Entity entity) {
        TurboStats.recordNbtUnfilteredFallback();
        //? if >=1.21.6 {
        TagValueOutput out = TagValueOutput.createWithContext(ProblemReporter.DISCARDING, entity.registryAccess());
        entity.saveWithoutId(out);
        if (entity instanceof Player player) {
            ItemStack selected = player.getInventory().getSelectedItem();
            if (!selected.isEmpty()) {
                out.store(NbtPredicate.SELECTED_ITEM_TAG, ItemStack.CODEC, selected);
            }
        }
        return out.buildResult();
        //? } else {
        //return NbtPredicate.getEntityTagToCompare(entity);
        //? }
    }

    /**
     * Saves either the single {@code topKey} (when non-null and {@link TurboConfig#nbtFilterEnabled})
     * or falls back cleanly to {@link #saveUnfiltered(Entity)}.
     * Records filtered read / unfiltered fallback counters accordingly.
     */
    public static CompoundTag saveForTopKey(Entity entity, @Nullable String topKey) {
        if (topKey != null && TurboConfig.nbtFilterEnabled) {
            TurboStats.recordNbtFilteredRead();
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
     * Saves the minimal top-level entity NBT needed to evaluate a Vanilla {@link NbtPathArgument.NbtPath}
     * for {@code execute if/unless data entity} existence/matching checks.
     * <p>
     * Unlike {@link #saveForPath}, this ALSO filters root compound filters ({@code {k1:..., k2:...}})
     * because {@code execute if/unless data} only tests whether the filter matches (never observing
     * root {@code CompoundTag.size()}).
     */
    public static CompoundTag saveForMatchPath(Entity entity, @Nullable NbtPathArgument.NbtPath path) {
        if (!TurboConfig.nbtFilterEnabled) {
            return saveUnfiltered(entity);
        }
        Set<String> keys = extractTopLevelKeysForMatch(path);
        if (keys == null) {
            return saveUnfiltered(entity);
        }
        TurboStats.recordNbtFilteredRead();
        if (keys.isEmpty()) {
            if (entity instanceof AbstractVillager) {
                return saveFiltered(entity, Set.of());
            }
            return new CompoundTag();
        }
        if (keys.size() == 1) {
            return saveFilteredSingle(entity, keys.iterator().next());
        }
        return saveFiltered(entity, keys);
    }

    /**
     * Saves a filtered subset of top-level keys for entity read operations (e.g. macro parameter binding)
     * when {@link TurboConfig#nbtFilterEnabled} is enabled, or falls back to {@link #saveUnfiltered(Entity)}.
     */
    public static CompoundTag saveFilteredForRead(Entity entity, Set<String> wantedKeys) {
        if (!TurboConfig.nbtFilterEnabled) {
            return saveUnfiltered(entity);
        }
        TurboStats.recordNbtFilteredRead();
        return saveFiltered(entity, wantedKeys);
    }

    // =========================================================================
    // 2. NBT PREDICATE MATCHING (@e[nbt={...}] / @e[nbt=!{...}] / NbtPredicate)
    // =========================================================================

    /**
     * Matches {@code entity} against {@code expected} with 100% bit-exact parity to
     * {@link NbtPredicate#matches(Entity)} while only serializing top-level keys present in {@code expected}.
     */
    public static boolean matchesNbtPredicate(Entity entity, CompoundTag expected) {
        if (!TurboConfig.nbtFilterEnabled) {
            return NbtUtils.compareNbt(expected, saveUnfiltered(entity), true);
        }
        int size = expected.size();
        if (size == 0) {
            TurboStats.recordNbtFilteredPredicate();
            if (entity instanceof AbstractVillager) {
                saveFiltered(entity, Set.of());
            }
            return true;
        }
        if (size == 1) {
            //? if >=1.21.5 {
            return matchesNbtPredicateSingle(entity, expected, expected.keySet().iterator().next());
            //? } else {
            //return matchesNbtPredicateSingle(entity, expected, expected.getAllKeys().iterator().next());
            //? }
        }
        //? if >=1.21.5 {
        return matchesNbtPredicateMulti(entity, expected, expected.keySet());
        //? } else {
        //return matchesNbtPredicateMulti(entity, expected, expected.getAllKeys());
        //? }
    }

    /**
     * Hot single-key predicate matching overload avoiding repeated key-set iteration.
     */
    public static boolean matchesNbtPredicateSingle(Entity entity, CompoundTag expected, String singleKey) {
        if (!TurboConfig.nbtFilterEnabled) {
            return NbtUtils.compareNbt(expected, saveUnfiltered(entity), true);
        }
        TurboStats.recordNbtFilteredPredicate();
        CompoundTag partial = saveFilteredSingle(entity, singleKey);
        return NbtUtils.compareNbt(expected, partial, true);
    }

    /**
     * Hot multi-key predicate matching overload using a pre-captured immutable wanted key set.
     */
    public static boolean matchesNbtPredicateMulti(Entity entity, CompoundTag expected, Set<String> wantedKeys) {
        if (!TurboConfig.nbtFilterEnabled) {
            return NbtUtils.compareNbt(expected, saveUnfiltered(entity), true);
        }
        TurboStats.recordNbtFilteredPredicate();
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
     * Extracts the set of required top-level root compound keys for existence/matching checks
     * ({@code execute if/unless data entity <target> <path>}), including root compound filters
     * such as {@code {active_effects:[{id:"minecraft:strength"}]}} or {@code {OnGround:1b}.Xp}.
     * Returns {@code null} if the path cannot be safely restricted to a static top-level key set.
     */
    public static @Nullable Set<String> extractTopLevelKeysForMatch(@Nullable NbtPathArgument.NbtPath path) {
        if (path == null) return null;
        return extractTopLevelKeysForMatch(path.asString());
    }

    /**
     * Extracts the required top-level root compound keys from a raw Minecraft NBT path string
     * for existence/matching checks, including leading root compound filters ({@code {k1:..., k2:...}}).
     */
    public static @Nullable Set<String> extractTopLevelKeysForMatch(@Nullable String rawPath) {
        if (rawPath == null || rawPath.isEmpty()) return null;
        String single = extractTopLevelKey(rawPath);
        if (single != null) {
            return Set.of(single);
        }
        if (rawPath.charAt(0) != '{') {
            return null;
        }
        int len = rawPath.length();
        int i = 1;
        java.util.LinkedHashSet<String> keys = new java.util.LinkedHashSet<>(4);
        while (true) {
            while (i < len && Character.isWhitespace(rawPath.charAt(i))) i++;
            if (i >= len) return null;
            if (rawPath.charAt(i) == '}') {
                i++;
                break;
            }
            // Read compound entry key
            String key;
            char kc = rawPath.charAt(i);
            if (kc == '"' || kc == '\'') {
                StringBuilder sb = new StringBuilder();
                i++;
                boolean closed = false;
                while (i < len) {
                    char ch = rawPath.charAt(i++);
                    if (ch == '\\' && i < len) {
                        char esc = rawPath.charAt(i++);
                        if (esc == '\\' || esc == '"' || esc == '\'') {
                            sb.append(esc);
                        } else {
                            // MC 1.21.5+ SNBT unicode/hex/control escape: bail out to unfiltered fallback
                            return null;
                        }
                    } else if (ch == kc) {
                        closed = true;
                        break;
                    } else {
                        sb.append(ch);
                    }
                }
                if (!closed) return null;
                key = sb.toString();
            } else {
                int start = i;
                while (i < len) {
                    char ch = rawPath.charAt(i);
                    if (ch == ':' || ch == '}' || ch == ',' || Character.isWhitespace(ch)) break;
                    i++;
                }
                key = rawPath.substring(start, i);
                if (key.isEmpty()) return null;
            }
            while (i < len && Character.isWhitespace(rawPath.charAt(i))) i++;
            if (i >= len || rawPath.charAt(i) != ':') return null;
            i++; // consume ':'
            keys.add(key);

            // Skip entry value until top-level ',' or '}'
            int depth = 0;
            boolean inQuote = false;
            char qChar = 0;
            boolean sawVal = false;
            while (i < len) {
                char ch = rawPath.charAt(i);
                if (inQuote) {
                    if (ch == '\\' && i + 1 < len) {
                        i += 2;
                        continue;
                    }
                    if (ch == qChar) inQuote = false;
                    i++;
                    continue;
                }
                if (ch == '"' || ch == '\'') {
                    inQuote = true;
                    qChar = ch;
                    sawVal = true;
                    i++;
                } else if (ch == '{' || ch == '[' || ch == '(') {
                    depth++;
                    sawVal = true;
                    i++;
                } else if (ch == '}' || ch == ']' || ch == ')') {
                    if (depth == 0) {
                        if (ch == '}') break;
                        return null;
                    }
                    depth--;
                    i++;
                } else if (ch == ',' && depth == 0) {
                    break;
                } else {
                    if (!Character.isWhitespace(ch)) sawVal = true;
                    i++;
                }
            }
            if (!sawVal || inQuote || depth != 0 || i >= len) return null;
            if (rawPath.charAt(i) == ',') {
                i++;
            } else if (rawPath.charAt(i) == '}') {
                i++;
                break;
            } else {
                return null;
            }
        }
        if (i == len) {
            return keys.isEmpty() ? Set.of() : Set.copyOf(keys);
        }
        if (rawPath.charAt(i) == '.') {
            String nextKey = extractTopLevelKey(rawPath.substring(i + 1));
            if (nextKey == null) return null;
            keys.add(nextKey);
            return Set.copyOf(keys);
        }
        return null;
    }

    /**
     * Mirrors {@code NbtPathArgument.isAllowedInUnquotedName(char)} in MC 1.21.11.
     */
    private static boolean isAllowedInUnquotedName(char c) {
        return c != ' ' && c != '"' && c != '\'' && c != '[' && c != ']' && c != '.' && c != '{' && c != '}';
    }
}
