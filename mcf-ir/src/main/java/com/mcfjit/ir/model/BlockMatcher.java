package com.mcfjit.ir.model;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * Matches a block ID (or {@code #block_tag}) with optional blockstate properties.
 */
public record BlockMatcher(ResourceId blockId, boolean isTag, Map<String, String> stateProps) {

    public BlockMatcher {
        Objects.requireNonNull(blockId, "blockId");
        stateProps = Map.copyOf(stateProps == null ? Map.of() : stateProps);
    }

    public static BlockMatcher parse(String raw) {
        String s = raw.trim();
        boolean isTag = s.startsWith("#");
        if (isTag) s = s.substring(1);
        Map<String, String> props = new LinkedHashMap<>();
        int bracket = s.indexOf('[');
        if (bracket >= 0 && s.endsWith("]")) {
            String propStr = s.substring(bracket + 1, s.length() - 1).trim();
            s = s.substring(0, bracket);
            if (!propStr.isEmpty()) {
                for (String kv : propStr.split(",")) {
                    int eq = kv.indexOf('=');
                    if (eq > 0) {
                        props.put(kv.substring(0, eq).trim(), kv.substring(eq + 1).trim());
                    }
                }
            }
        }
        return new BlockMatcher(ResourceId.parse(s), isTag, props);
    }
}
