package com.mcfjit.turbo.nbt;

import com.mojang.brigadier.StringReader;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import net.minecraft.commands.arguments.NbtPathArgument;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.TagParser;
import org.jetbrains.annotations.Nullable;

import java.lang.reflect.Field;
import java.util.LinkedHashSet;
import java.util.Set;

/**
 * Package-private collaborator for {@link EntityNbtFilterBridge} extracting and caching
 * required top-level root NBT compound keys directly from Vanilla {@link NbtPathArgument.NbtPath}.
 */
final class NbtPathKeyExtractor {

    private static volatile @Nullable Field nbtPathNodesField;
    private static volatile @Nullable Field compoundChildNameField;
    private static volatile @Nullable Field matchObjectNameField;

    private NbtPathKeyExtractor() {}

    @Nullable
    static String extractTopLevelKey(@Nullable NbtPathArgument.NbtPath path) {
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

    @Nullable
    static String extractTopLevelKey(@Nullable String rawPath) {
        NbtPathArgument.NbtPath parsed = parseFullPath(rawPath);
        return parsed == null ? null : extractTopLevelKey(parsed);
    }

    @Nullable
    static Set<String> extractTopLevelKeysForMatch(@Nullable NbtPathArgument.NbtPath path) {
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

    @Nullable
    static Set<String> extractTopLevelKeysForMatch(@Nullable String rawPath) {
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
