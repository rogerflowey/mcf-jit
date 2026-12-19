package com.mcfjit.turbo;

/**
 * Runtime feature flags for {@code datapack_turbo}.
 * Toggleable live via {@code /dpturbo enable|disable}, {@code /dpturbo entity on|off},
 * {@code /dpturbo advancement on|off}, and {@code /dpturbo nbt on|off}.
 */
public final class TurboConfig {

    public static volatile boolean entityIndexEnabled = true;
    public static volatile boolean advancementIndexEnabled = true;
    public static volatile boolean nbtFilterEnabled = true;

    private TurboConfig() {
    }

    public static boolean isEntityIndexEnabled() {
        return entityIndexEnabled;
    }

    public static boolean isAdvancementIndexEnabled() {
        return advancementIndexEnabled;
    }

    public static boolean isNbtFilterEnabled() {
        return nbtFilterEnabled;
    }

    public static boolean isAllEnabled() {
        return entityIndexEnabled && advancementIndexEnabled && nbtFilterEnabled;
    }

    public static void setAllEnabled(boolean enabled) {
        entityIndexEnabled = enabled;
        advancementIndexEnabled = enabled;
        nbtFilterEnabled = enabled;
    }
}
