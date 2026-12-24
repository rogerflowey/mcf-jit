package com.mcfjit.fabric12111;

import com.mcfjit.ir.model.ResourceId;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.Level;
import org.jetbrains.annotations.Nullable;

import java.util.concurrent.ConcurrentHashMap;

/**
 * Cross-version MC 1.21.1–1.21.11 identifier utilities isolating the {@code ResourceLocation}
 * &rarr; {@code Identifier} rename and {@code ResourceKey.location()} &rarr; {@code identifier()}
 * change via scoped Stonecutter string replacements.
 */
final class McIds {

    private McIds() {}

    static net.minecraft.resources.Identifier fromNamespaceAndPath(String namespace, String path) {
        //? if >=1.21 {
        return net.minecraft.resources.Identifier.fromNamespaceAndPath(namespace, path);
        //? } else {
        //return new net.minecraft.resources.Identifier(namespace, path);
        //? }
    }

    static net.minecraft.resources.Identifier parse(String raw) {
        //? if >=1.21 {
        return net.minecraft.resources.Identifier.parse(raw);
        //? } else {
        //return new net.minecraft.resources.Identifier(raw);
        //? }
    }

    @Nullable
    static net.minecraft.resources.Identifier tryParse(@Nullable String raw) {
        if (raw == null || raw.isEmpty()) return null;
        return net.minecraft.resources.Identifier.tryParse(raw);
    }

    @Nullable
    static net.minecraft.resources.Identifier tryBuild(String namespace, String path) {
        return net.minecraft.resources.Identifier.tryBuild(namespace, path);
    }

    static ResourceId toResourceId(net.minecraft.resources.Identifier id) {
        return ResourceId.of(id.getNamespace(), id.getPath());
    }

    static net.minecraft.resources.Identifier toMcId(ResourceId id) {
        return fromNamespaceAndPath(id.namespace(), id.path());
    }

    static net.minecraft.resources.Identifier keyId(ResourceKey<?> key) {
        //? if >=1.21.11 {
        return key.identifier();
        //? } else {
        //return key.location();
        //? }
    }

    private static final int MAX_CUSTOM_DIM_CACHE = 256;
    private static final ConcurrentHashMap<ResourceKey<Level>, String> CUSTOM_DIM_IDS = new ConcurrentHashMap<>();

    /**
     * Zero-allocation canonical dimension ID lookup: identity-matches {@link Level#OVERWORLD},
     * {@link Level#NETHER}, and {@link Level#END} in O(1) without allocating, and caches custom
     * dimension keys in a bounded {@link ConcurrentHashMap}.
     */
    static String dimensionId(@Nullable Level level) {
        if (level == null) {
            return "minecraft:overworld";
        }
        return dimensionId(level.dimension());
    }

    static String dimensionId(@Nullable ResourceKey<Level> key) {
        if (key == null || key == Level.OVERWORLD) {
            return "minecraft:overworld";
        }
        if (key == Level.NETHER) {
            return "minecraft:the_nether";
        }
        if (key == Level.END) {
            return "minecraft:the_end";
        }
        String cached = CUSTOM_DIM_IDS.get(key);
        if (cached != null) {
            return cached;
        }
        String computed = keyId(key).toString();
        if (CUSTOM_DIM_IDS.size() < MAX_CUSTOM_DIM_CACHE) {
            String prev = CUSTOM_DIM_IDS.putIfAbsent(key, computed);
            if (prev != null) return prev;
        }
        return computed;
    }
}
