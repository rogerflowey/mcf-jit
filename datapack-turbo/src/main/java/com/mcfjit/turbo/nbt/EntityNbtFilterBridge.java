package com.mcfjit.turbo.nbt;

import com.mcfjit.turbo.TurboConfig;
import com.mcfjit.turbo.TurboServerAccess;
import com.mcfjit.turbo.TurboStats;
import com.mojang.brigadier.StringReader;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import net.minecraft.advancements.criterion.NbtPredicate;
import net.minecraft.commands.arguments.NbtPathArgument;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtUtils;
import net.minecraft.nbt.TagParser;
import net.minecraft.server.MinecraftServer;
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

import java.lang.reflect.Field;
import java.util.LinkedHashSet;
import java.util.Set;

/**
 * General, zero-special-case Entity NBT filtering bridge backed by
 * {@code FilteringValueOutput} (MC &gt;=1.21.6) and {@code FilteringCompoundTag} (MC &lt;1.21.6) (ADR-6).
 * <p>
 * Completely standalone (zero {@code mcf-ir} / {@code mcf-jit} dependencies) and shared by both
 * Vanilla hooks in {@code datapack_turbo} and compiled runtime calls in {@code mcf_jit}.
 * All high-level entry points are gated by {@link TurboConfig#isNbtFilterEnabled()}.
 * <p>
 * Extracts top-level keys directly from Vanilla's already-parsed {@link NbtPathArgument.NbtPath}
 * node array ({@code nodes[0]} / {@code nodes[1]}) and caches results on the {@code NbtPath}
 * instance via {@link NbtPathAccess}, eliminating hand-rolled SNBT rescanning completely.
 */
public final class EntityNbtFilterBridge {

    private static volatile @Nullable Field nbtPathNodesField;
    private static volatile @Nullable Field compoundChildNameField;
    private static volatile @Nullable Field matchObjectNameField;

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

    /**
     * Preserves Vanilla's {@code AbstractVillager.addAdditionalSaveData} side effect (lazily
     * initializing merchant offers via {@link AbstractVillager#getOffers()}) whenever an empty-key
     * filter or {@code SelectedItem}-only filter short-circuits {@code Entity.saveWithoutId}.
     */
    private static void preserveEmptyFilterSideEffects(Entity entity) {
        if (entity instanceof AbstractVillager villager && !villager.level().isClientSide()) {
            villager.getOffers();
        }
    }

    // =========================================================================
    // 1. FILTERED ENTITY NBT EXTRACTION
    // =========================================================================

    /**
     * Saves only a single top-level key from {@code entity} into a {@link CompoundTag},
     * matching {@link NbtPredicate#getEntityTagToCompare(Entity)} bit-for-bit on that key.
     * <p>
     * If {@code wantedKey} is {@code "SelectedItem"}, {@code Entity.saveWithoutId} is skipped
     * completely ({@code SelectedItem} is synthesized solely for {@link Player} by
     * {@code NbtPredicate.getEntityTagToCompare}; no entity writes it inside {@code saveWithoutId}).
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
            preserveEmptyFilterSideEffects(entity);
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
        //    } else {
        //        preserveEmptyFilterSideEffects(entity);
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
            preserveEmptyFilterSideEffects(entity);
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
        TurboStats.recordNbtUnfilteredFallback(TurboServerAccess.serverOf(entity));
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
     * Saves either the single {@code topKey} (when non-null and {@link TurboConfig#isNbtFilterEnabled(MinecraftServer)})
     * or falls back cleanly to {@link #saveUnfiltered(Entity)}.
     */
    public static CompoundTag saveForTopKey(Entity entity, @Nullable String topKey) {
        MinecraftServer server = TurboServerAccess.serverOf(entity);
        if (topKey != null && TurboConfig.isNbtFilterEnabled(server)) {
            TurboStats.recordNbtFilteredRead(server);
            return saveFilteredSingle(entity, topKey);
        }
        return saveUnfiltered(entity);
    }

    /**
     * Saves the minimal top-level entity NBT needed to evaluate a Vanilla {@link NbtPathArgument.NbtPath}.
     * Never filters root-level {@code MatchRootObjectNode} paths (e.g. {@code {Health:20.0f}}),
     * preserving exact {@code DataCommands.getData} {@code CompoundTag.size()} semantics.
     */
    public static CompoundTag saveForPath(Entity entity, @Nullable NbtPathArgument.NbtPath path) {
        return saveForTopKey(entity, extractTopLevelKey(path));
    }

    /**
     * Saves the minimal top-level entity NBT for already-extracted match keys
     * (used by {@code MixinExecuteCommand} to avoid re-inspecting {@code NbtPath}).
     */
    public static CompoundTag saveForMatchKeys(Entity entity, Set<String> keys) {
        MinecraftServer server = TurboServerAccess.serverOf(entity);
        if (!TurboConfig.isNbtFilterEnabled(server)) {
            return saveUnfiltered(entity);
        }
        TurboStats.recordNbtFilteredRead(server);
        if (keys.isEmpty()) {
            preserveEmptyFilterSideEffects(entity);
            return new CompoundTag();
        }
        if (keys.size() == 1) {
            return saveFilteredSingle(entity, keys.iterator().next());
        }
        return saveFiltered(entity, keys);
    }

    /**
     * Saves the minimal top-level entity NBT needed to evaluate a Vanilla {@link NbtPathArgument.NbtPath}
     * for {@code execute if/unless data entity} existence/matching checks.
     */
    public static CompoundTag saveForMatchPath(Entity entity, @Nullable NbtPathArgument.NbtPath path) {
        if (!TurboConfig.isNbtFilterEnabled(TurboServerAccess.serverOf(entity))) {
            return saveUnfiltered(entity);
        }
        Set<String> keys = extractTopLevelKeysForMatch(path);
        if (keys == null) {
            return saveUnfiltered(entity);
        }
        return saveForMatchKeys(entity, keys);
    }

    /**
     * Saves a filtered subset of top-level keys for entity read operations (e.g. macro parameter binding)
     * when {@link TurboConfig#isNbtFilterEnabled(MinecraftServer)} is enabled, or falls back to {@link #saveUnfiltered(Entity)}.
     */
    public static CompoundTag saveFilteredForRead(Entity entity, Set<String> wantedKeys) {
        MinecraftServer server = TurboServerAccess.serverOf(entity);
        if (!TurboConfig.isNbtFilterEnabled(server)) {
            return saveUnfiltered(entity);
        }
        TurboStats.recordNbtFilteredRead(server);
        return saveFiltered(entity, wantedKeys);
    }

    // =========================================================================
    // 2. NBT PREDICATE MATCHING (@e[nbt={...}] / @e[nbt=!{...}] / NbtPredicate)
    // =========================================================================

    /**
     * Handles an empty {@code {}} NBT predicate match while preserving any version-specific
     * side effects and recording telemetry.
     */
    public static boolean matchesEmptyNbtPredicate(Entity entity) {
        TurboStats.recordNbtFilteredPredicate(TurboServerAccess.serverOf(entity));
        preserveEmptyFilterSideEffects(entity);
        return true;
    }

    /**
     * Matches {@code entity} against {@code expected} with 100% bit-exact parity to
     * {@link NbtPredicate#matches(Entity)} while only serializing top-level keys present in {@code expected}.
     */
    public static boolean matchesNbtPredicate(Entity entity, CompoundTag expected) {
        if (!TurboConfig.isNbtFilterEnabled(TurboServerAccess.serverOf(entity))) {
            return NbtUtils.compareNbt(expected, saveUnfiltered(entity), true);
        }
        int size = expected.size();
        if (size == 0) {
            return matchesEmptyNbtPredicate(entity);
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
        MinecraftServer server = TurboServerAccess.serverOf(entity);
        if (!TurboConfig.isNbtFilterEnabled(server)) {
            return NbtUtils.compareNbt(expected, saveUnfiltered(entity), true);
        }
        TurboStats.recordNbtFilteredPredicate(server);
        CompoundTag partial = saveFilteredSingle(entity, singleKey);
        return NbtUtils.compareNbt(expected, partial, true);
    }

    /**
     * Hot multi-key predicate matching overload using a pre-captured immutable wanted key set.
     */
    public static boolean matchesNbtPredicateMulti(Entity entity, CompoundTag expected, Set<String> wantedKeys) {
        MinecraftServer server = TurboServerAccess.serverOf(entity);
        if (!TurboConfig.isNbtFilterEnabled(server)) {
            return NbtUtils.compareNbt(expected, saveUnfiltered(entity), true);
        }
        TurboStats.recordNbtFilteredPredicate(server);
        CompoundTag partial = saveFiltered(entity, wantedKeys);
        return NbtUtils.compareNbt(expected, partial, true);
    }

    // =========================================================================
    // 3. TOP-LEVEL ROOT KEY EXTRACTION DIRECTLY FROM NbtPath.nodes[0] (CACHED!)
    // =========================================================================

    /**
     * Extracts the required top-level root compound key directly from Vanilla's parsed
     * {@link NbtPathArgument.NbtPath} {@code nodes[0]} and memoizes the result on the
     * {@code NbtPath} instance via {@link NbtPathAccess}.
     * <p>
     * Returns {@code null} if {@code nodes[0]} is a root filter ({@code MatchRootObjectNode}),
     * list selector, or cannot be mapped to a single non-empty top-level key.
     */
    public static @Nullable String extractTopLevelKey(@Nullable NbtPathArgument.NbtPath path) {
        if (path == null) return null;
        if (path instanceof NbtPathAccess acc) {
            if (acc.dpturbo$isTopKeyCached()) {
                return acc.dpturbo$getCachedTopKey();
            }
            String key = computeTopLevelKey(acc.dpturbo$getNodes());
            acc.dpturbo$cacheTopKey(key);
            return key;
        }
        return computeTopLevelKey(getNodesReflective(path));
    }

    /**
     * Extracts the top-level root compound key from a raw Minecraft NBT path string by parsing
     * it through Vanilla's {@link NbtPathArgument} and inspecting {@code nodes[0]}.
     */
    public static @Nullable String extractTopLevelKey(@Nullable String rawPath) {
        NbtPathArgument.NbtPath parsed = parseFullPath(rawPath);
        return parsed == null ? null : extractTopLevelKey(parsed);
    }

    /**
     * Extracts the set of required top-level root compound keys for existence/matching checks
     * ({@code execute if/unless data entity <target> <path>}) directly from Vanilla's parsed
     * {@link NbtPathArgument.NbtPath} {@code nodes[0]} (and {@code nodes[1]} after a leading
     * {@code MatchRootObjectNode}), caching the result on the {@code NbtPath} instance.
     */
    public static @Nullable Set<String> extractTopLevelKeysForMatch(@Nullable NbtPathArgument.NbtPath path) {
        if (path == null) return null;
        if (path instanceof NbtPathAccess acc) {
            if (acc.dpturbo$isMatchKeysCached()) {
                return acc.dpturbo$getCachedMatchKeys();
            }
            Set<String> keys = computeMatchKeys(path, acc.dpturbo$getNodes());
            acc.dpturbo$cacheMatchKeys(keys);
            return keys;
        }
        return computeMatchKeys(path, getNodesReflective(path));
    }

    /**
     * Extracts the required top-level root compound keys from a raw Minecraft NBT path string
     * for existence/matching checks using Vanilla's {@link NbtPathArgument} parser.
     */
    public static @Nullable Set<String> extractTopLevelKeysForMatch(@Nullable String rawPath) {
        NbtPathArgument.NbtPath parsed = parseFullPath(rawPath);
        return parsed == null ? null : extractTopLevelKeysForMatch(parsed);
    }

    @Nullable
    private static NbtPathArgument.NbtPath parseFullPath(@Nullable String rawPath) {
        if (rawPath == null || rawPath.isEmpty()) {
            return null;
        }
        StringReader reader = new StringReader(rawPath);
        try {
            NbtPathArgument.NbtPath parsed = NbtPathArgument.nbtPath().parse(reader);
            if (reader.canRead()) {
                return null;
            }
            return parsed;
        } catch (CommandSyntaxException e) {
            return null;
        }
    }

    @Nullable
    private static String computeTopLevelKey(@Nullable Object[] nodes) {
        if (nodes == null || nodes.length == 0) {
            return null;
        }
        return extractKeyFromNode(nodes[0]);
    }

    @Nullable
    private static Set<String> computeMatchKeys(NbtPathArgument.NbtPath path, @Nullable Object[] nodes) {
        if (nodes == null || nodes.length == 0) {
            return null;
        }
        String single = extractKeyFromNode(nodes[0]);
        if (single != null) {
            return Set.of(single);
        }
        Set<String> rootKeys = extractRootFilterKeysFromNode(nodes[0], path);
        if (rootKeys == null) {
            return null;
        }
        if (nodes.length == 1) {
            return rootKeys;
        }
        String nextKey = extractKeyFromNode(nodes[1]);
        if (nextKey == null) {
            return null;
        }
        if (rootKeys.isEmpty()) {
            return Set.of(nextKey);
        }
        if (rootKeys.contains(nextKey)) {
            return rootKeys;
        }
        LinkedHashSet<String> merged = new LinkedHashSet<>(rootKeys.size() + 1);
        merged.addAll(rootKeys);
        merged.add(nextKey);
        return Set.copyOf(merged);
    }

    @Nullable
    private static String extractKeyFromNode(@Nullable Object node) {
        if (node == null) {
            return null;
        }
        if (node instanceof NbtPathKeyNodeAccess keyNode) {
            String key = keyNode.dpturbo$nodeKey();
            return (key == null || key.isEmpty()) ? null : key;
        }
        String className = node.getClass().getName();
        try {
            if (className.endsWith("$CompoundChildNode")) {
                Field f = compoundChildNameField;
                if (f == null) {
                    f = node.getClass().getDeclaredField("name");
                    f.setAccessible(true);
                    compoundChildNameField = f;
                }
                String key = (String) f.get(node);
                return (key == null || key.isEmpty()) ? null : key;
            }
            if (className.endsWith("$MatchObjectNode")) {
                Field f = matchObjectNameField;
                if (f == null) {
                    f = node.getClass().getDeclaredField("name");
                    f.setAccessible(true);
                    matchObjectNameField = f;
                }
                String key = (String) f.get(node);
                return (key == null || key.isEmpty()) ? null : key;
            }
        } catch (ReflectiveOperationException ignored) {
        }
        return null;
    }

    @Nullable
    private static Set<String> extractRootFilterKeysFromNode(@Nullable Object node, NbtPathArgument.NbtPath path) {
        if (node == null) {
            return null;
        }
        if (node instanceof NbtPathRootFilterNodeAccess rootNode) {
            return rootNode.dpturbo$rootFilterKeys();
        }
        if (node.getClass().getName().endsWith("$MatchRootObjectNode")) {
            // Unmixed fallback (e.g. standalone JUnit): reuse Vanilla TagParser directly
            try {
                //? if >=1.21.5 {
                CompoundTag tag = TagParser.parseCompoundAsArgument(new StringReader(path.asString()));
                return tag.isEmpty() ? Set.of() : Set.copyOf(tag.keySet());
                //? } else {
                //CompoundTag tag = new TagParser(new StringReader(path.asString())).readStruct();
                //return tag.isEmpty() ? Set.of() : Set.copyOf(tag.getAllKeys());
                //? }
            } catch (CommandSyntaxException ignored) {
                return null;
            }
        }
        return null;
    }

    @Nullable
    private static Object[] getNodesReflective(NbtPathArgument.NbtPath path) {
        try {
            Field f = nbtPathNodesField;
            if (f == null) {
                f = NbtPathArgument.NbtPath.class.getDeclaredField("nodes");
                f.setAccessible(true);
                nbtPathNodesField = f;
            }
            return (Object[]) f.get(path);
        } catch (ReflectiveOperationException ignored) {
            return null;
        }
    }
}
