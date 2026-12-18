package com.mcfjit.indices;

/**
 * Runtime feature flags for {@code datapack_indices}.
 * Toggleable live via {@code /dpindex enable|disable}, {@code /dpindex entity on|off},
 * and {@code /dpindex advancement on|off}.
 */
public final class IndicesConfig {

    public static volatile boolean entityIndexEnabled = true;
    public static volatile boolean advancementIndexEnabled = true;

    private IndicesConfig() {
    }

    public static boolean isAllEnabled() {
        return entityIndexEnabled && advancementIndexEnabled;
    }

    public static void setAllEnabled(boolean enabled) {
        entityIndexEnabled = enabled;
        advancementIndexEnabled = enabled;
    }
}
