package com.mcfjit.fabric12111;

import com.mcfjit.ir.model.ResourceId;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.Level;
import org.jetbrains.annotations.Nullable;

/**
 * Cross-version MC 1.21.1–1.21.11 identifier utilities isolating the {@code ResourceLocation}
 * &rarr; {@code Identifier} rename and {@code ResourceKey.location()} &rarr; {@code identifier()}
 * change via scoped Stonecutter string replacements.
 */
final class McIds {

    private McIds() {}

    static net.minecraft.resources.Identifier fromNamespaceAndPath(String namespace, String path) {
        return net.minecraft.resources.Identifier.fromNamespaceAndPath(namespace, path);
    }

    static net.minecraft.resources.Identifier parse(String raw) {
        return net.minecraft.resources.Identifier.parse(raw);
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
        return net.minecraft.resources.Identifier.fromNamespaceAndPath(id.namespace(), id.path());
    }

    static net.minecraft.resources.Identifier keyId(ResourceKey<?> key) {
        //? if >=1.21.11 {
        return key.identifier();
        //? } else {
        //return key.location();
        //? }
    }

    static String dimensionId(@Nullable Level level) {
        if (level == null || level.dimension() == null) {
            return "minecraft:overworld";
        }
        return keyId(level.dimension()).toString();
    }
}
