package com.mcfjit.turbo;

/**
 * Runtime feature flags for Datapack Turbo (Minecraft 1.20.1).
 * Toggled cleanly at runtime via {@code /dpturbo} for instant A/B benchmarking
 * and 100% bit-exact Vanilla parity verification.
 */
public final class TurboConfig {

    private static volatile boolean masterEnabled = true;
    private static volatile boolean entityIndexEnabled = true;
    private static volatile boolean advancementIndexEnabled = true;
    private static volatile boolean nbtFilterEnabled = true;

    private TurboConfig() {}

    public static boolean isMasterEnabled() {
        return masterEnabled;
    }

    public static void setMasterEnabled(boolean enabled) {
        masterEnabled = enabled;
    }

    public static boolean isEntityIndexEnabled() {
        return masterEnabled && entityIndexEnabled;
    }

    public static boolean isEntityIndexFlag() {
        return entityIndexEnabled;
    }

    public static void setEntityIndexEnabled(boolean enabled) {
        entityIndexEnabled = enabled;
    }

    public static boolean isAdvancementIndexEnabled() {
        return masterEnabled && advancementIndexEnabled;
    }

    public static boolean isAdvancementIndexFlag() {
        return advancementIndexEnabled;
    }

    public static void setAdvancementIndexEnabled(boolean enabled) {
        advancementIndexEnabled = enabled;
    }

    public static boolean isNbtFilterEnabled() {
        return masterEnabled && nbtFilterEnabled;
    }

    public static boolean isNbtFilterFlag() {
        return nbtFilterEnabled;
    }

    public static void setNbtFilterEnabled(boolean enabled) {
        nbtFilterEnabled = enabled;
    }
}
