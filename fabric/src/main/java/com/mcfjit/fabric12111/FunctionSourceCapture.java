package com.mcfjit.fabric12111;

import com.mcfjit.runtime.BoundedReadCache;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Bounded fallback capture of raw {@code .mcfunction} source lines during
 * {@link net.minecraft.commands.functions.CommandFunction#fromLines}.
 * <p>
 * Vanilla {@code PlainTextFunction} and {@code MacroFunction} lift directly from pre-parsed
 * Brigadier entries without consulting this capture (ADR-1); this bounded cache is consulted
 * ONLY for custom third-party {@code CommandFunction} implementations.
 */
public final class FunctionSourceCapture {

    private static final int MAX_CAPTURED_FUNCTIONS = 16_384;
    private static final BoundedReadCache<net.minecraft.resources.Identifier, List<String>> CAPTURED =
            new BoundedReadCache<>(MAX_CAPTURED_FUNCTIONS);

    private FunctionSourceCapture() {}

    public static void record(net.minecraft.resources.Identifier id, List<String> lines) {
        if (id != null && lines != null) {
            CAPTURED.put(id, List.copyOf(lines));
        }
    }

    public static Map<net.minecraft.resources.Identifier, List<String>> snapshotAndPrune(
            Set<net.minecraft.resources.Identifier> activeIds
    ) {
        if (CAPTURED.isEmpty() || activeIds == null || activeIds.isEmpty()) {
            CAPTURED.clear();
            return Map.of();
        }
        Map<net.minecraft.resources.Identifier, List<String>> result = new HashMap<>(Math.min(activeIds.size(), CAPTURED.size() + 16));
        for (net.minecraft.resources.Identifier id : activeIds) {
            List<String> lines = CAPTURED.get(id);
            if (lines != null) {
                result.put(id, lines);
            }
        }
        // Clear staging buffer after snapshotting into the server's immutable ServerGeneration (ADR-7)
        CAPTURED.clear();
        return Map.copyOf(result);
    }

    public static void clear() {
        CAPTURED.clear();
    }
}
