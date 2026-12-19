package com.mcfjit.fabric1201;

import net.minecraft.resources.ResourceLocation;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Thread-safe capture buffer recording raw {@code .mcfunction} lines as Minecraft 1.20.1
 * parses functions inside {@code CommandFunction.fromLines}.
 */
public final class FunctionSourceCapture {

    private static final ConcurrentHashMap<ResourceLocation, List<String>> CAPTURED = new ConcurrentHashMap<>();

    private FunctionSourceCapture() {}

    public static void record(ResourceLocation id, List<String> lines) {
        if (id != null && lines != null) {
            CAPTURED.put(id, List.copyOf(lines));
        }
    }

    public static Map<ResourceLocation, List<String>> snapshotAndDrain() {
        Map<ResourceLocation, List<String>> out = new HashMap<>(CAPTURED);
        CAPTURED.clear();
        return out;
    }

    public static Map<ResourceLocation, List<String>> snapshot() {
        return new HashMap<>(CAPTURED);
    }

    public static void clear() {
        CAPTURED.clear();
    }
}
