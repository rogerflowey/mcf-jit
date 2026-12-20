package com.mcfjit.fabric12111;

import com.mcfjit.runtime.BoundedReadCache;
import net.minecraft.resources.Identifier;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Bounded fallback capture of raw {@code .mcfunction} source lines during
 * {@link net.minecraft.commands.functions.CommandFunction#fromLines}.
 * <p>
 * Standard Vanilla {@code PlainTextFunction}s and {@code MacroFunction}s are lifted directly from
 * their pre-parsed Brigadier entries via {@link Mc26FunctionLifter}; this bounded capture serves
 * solely as a safe fallback for custom non-Vanilla {@code CommandFunction} implementations (ADR-1 &amp; ADR-7).
 */
public final class FunctionSourceCapture {

    private static final int MAX_CAPTURED_FUNCTIONS = 16384;
    private static final BoundedReadCache<Identifier, List<String>> CAPTURED =
            new BoundedReadCache<>(MAX_CAPTURED_FUNCTIONS);

    private FunctionSourceCapture() {}

    public static void record(Identifier id, List<String> lines) {
        if (id != null && lines != null) {
            CAPTURED.put(id, List.copyOf(lines));
        }
    }

    public static Map<Identifier, List<String>> snapshotAndPrune(Set<Identifier> activeIds) {
        if (CAPTURED.isEmpty() || activeIds == null || activeIds.isEmpty()) {
            CAPTURED.clear();
            return Map.of();
        }
        Map<Identifier, List<String>> result = new HashMap<>(Math.min(activeIds.size(), CAPTURED.size() + 16));
        for (Identifier id : activeIds) {
            List<String> lines = CAPTURED.get(id);
            if (lines != null) {
                result.put(id, lines);
            }
        }
        // Clear transient capture buffer after snapshotting into the ServerGeneration (ADR-7)
        CAPTURED.clear();
        return result;
    }

    public static void clear() {
        CAPTURED.clear();
    }
}
