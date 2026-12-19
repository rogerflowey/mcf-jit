package com.mcfjit.fabric12111;

import net.minecraft.resources.Identifier;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Lightweight, zero-parsing capture of raw {@code .mcfunction} source lines during
 * {@link net.minecraft.commands.functions.CommandFunction#fromLines}.
 */
public final class FunctionSourceCapture {

    private static final ConcurrentHashMap<Identifier, List<String>> CAPTURED = new ConcurrentHashMap<>();

    private FunctionSourceCapture() {}

    public static void record(Identifier id, List<String> lines) {
        if (id != null && lines != null) {
            CAPTURED.put(id, List.copyOf(lines));
        }
    }

    public static Map<Identifier, List<String>> snapshotAndPrune(java.util.Set<Identifier> activeIds) {
        Map<Identifier, List<String>> result = new ConcurrentHashMap<>(activeIds.size());
        for (Identifier id : activeIds) {
            List<String> lines = CAPTURED.get(id);
            if (lines != null) {
                result.put(id, lines);
            }
        }
        CAPTURED.keySet().retainAll(activeIds);
        return result;
    }

    public static void clear() {
        CAPTURED.clear();
    }
}
