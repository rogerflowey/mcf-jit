package com.mcfjit.turbo.nbt;

import com.mcfjit.turbo.TurboConfig;
import com.mcfjit.turbo.TurboStats;
import com.mojang.brigadier.StringReader;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import net.minecraft.advancements.critereon.NbtPredicate;
import net.minecraft.commands.arguments.NbtPathArgument;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtUtils;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import org.jetbrains.annotations.Nullable;

import java.util.Set;

/**
 * General, zero-special-case Entity NBT filtering bridge for Minecraft 1.20.1
 * backed by {@link FilteringCompoundTag}.
 * <p>
 * Preserves 100% bit-exact parity with Vanilla MC 1.20.1 {@link NbtPredicate#getEntityTagToCompare(Entity)}
 * and {@link net.minecraft.server.commands.data.EntityDataAccessor#getData()}, including synthetic
 * {@code SelectedItem} serialization for {@link Player} entities.
 */
public final class EntityNbtFilterBridge {

    public static final String SELECTED_ITEM_TAG = "SelectedItem";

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

    public static CompoundTag saveFilteredSingle(Entity entity, String wantedKey) {
        if (SELECTED_ITEM_TAG.equals(wantedKey)) {
            CompoundTag out = new CompoundTag();
            if (entity instanceof Player player) {
                ItemStack selected = player.getInventory().getSelected();
                if (!selected.isEmpty()) {
                    out.put(SELECTED_ITEM_TAG, selected.save(new CompoundTag()));
                }
            }
            return out;
        }
        FilteringCompoundTag filtered = FilteringCompoundTag.forSingleKey(wantedKey);
        entity.saveWithoutId(filtered);
        return filtered.toPlainCompoundTag();
    }

    public static CompoundTag saveFiltered(Entity entity, Set<String> wantedTopLevelKeys) {
        int size = wantedTopLevelKeys.size();
        if (size == 0) {
            return new CompoundTag();
        }
        if (size == 1) {
            return saveFilteredSingle(entity, wantedTopLevelKeys.iterator().next());
        }
        FilteringCompoundTag filtered = FilteringCompoundTag.forKeys(wantedTopLevelKeys);
        entity.saveWithoutId(filtered);
        CompoundTag plain = filtered.toPlainCompoundTag();
        if (wantedTopLevelKeys.contains(SELECTED_ITEM_TAG) && entity instanceof Player player) {
            ItemStack selected = player.getInventory().getSelected();
            if (!selected.isEmpty()) {
                plain.put(SELECTED_ITEM_TAG, selected.save(new CompoundTag()));
            }
        }
        return plain;
    }

    public static CompoundTag saveUnfiltered(Entity entity) {
        TurboStats.recordNbtUnfilteredFallback();
        return NbtPredicate.getEntityTagToCompare(entity);
    }

    public static CompoundTag saveForTopKey(Entity entity, @Nullable String topKey) {
        if (topKey != null && TurboConfig.isNbtFilterEnabled()) {
            TurboStats.recordNbtFilteredRead();
            return saveFilteredSingle(entity, topKey);
        }
        return saveUnfiltered(entity);
    }

    public static CompoundTag saveForPath(Entity entity, @Nullable NbtPathArgument.NbtPath path) {
        return saveForTopKey(entity, extractTopLevelKey(path));
    }

    public static CompoundTag saveFilteredForRead(Entity entity, Set<String> wantedKeys) {
        if (!TurboConfig.isNbtFilterEnabled()) {
            return saveUnfiltered(entity);
        }
        TurboStats.recordNbtFilteredRead();
        return saveFiltered(entity, wantedKeys);
    }

    public static boolean matchesNbtPredicate(Entity entity, @Nullable CompoundTag expected) {
        if (expected == null) {
            return true;
        }
        if (!TurboConfig.isNbtFilterEnabled()) {
            return NbtUtils.compareNbt(expected, saveUnfiltered(entity), true);
        }
        int size = expected.size();
        if (size == 0) {
            TurboStats.recordNbtFilteredPredicate();
            return true;
        }
        if (size == 1) {
            return matchesNbtPredicateSingle(entity, expected, expected.getAllKeys().iterator().next());
        }
        return matchesNbtPredicateMulti(entity, expected, expected.getAllKeys());
    }

    public static boolean matchesNbtPredicateSingle(Entity entity, CompoundTag expected, String singleKey) {
        if (!TurboConfig.isNbtFilterEnabled()) {
            return NbtUtils.compareNbt(expected, saveUnfiltered(entity), true);
        }
        TurboStats.recordNbtFilteredPredicate();
        CompoundTag partial = saveFilteredSingle(entity, singleKey);
        return NbtUtils.compareNbt(expected, partial, true);
    }

    public static boolean matchesNbtPredicateMulti(Entity entity, CompoundTag expected, Set<String> wantedKeys) {
        if (!TurboConfig.isNbtFilterEnabled()) {
            return NbtUtils.compareNbt(expected, saveUnfiltered(entity), true);
        }
        TurboStats.recordNbtFilteredPredicate();
        CompoundTag partial = saveFiltered(entity, wantedKeys);
        return NbtUtils.compareNbt(expected, partial, true);
    }

    @Nullable
    public static String extractTopLevelKey(@Nullable NbtPathArgument.NbtPath path) {
        if (path == null) return null;
        return extractTopLevelKey(path.toString());
    }

    @Nullable
    public static String extractTopLevelKey(@Nullable String rawPath) {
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

    private static boolean isAllowedInUnquotedName(char c) {
        return c != ' ' && c != '"' && c != '\'' && c != '[' && c != ']' && c != '.' && c != '{' && c != '}';
    }
}
