package com.mcfjit.turbo;

import com.mcfjit.turbo.common.TurboConfigState;
import com.mcfjit.turbo.common.TurboServerContext;

/**
 * Facade over the active server's {@link TurboConfigState} (ADR-7).
 * <p>
 * Authoritative feature flags live on the active {@link TurboServerContext} bound to the running
 * {@link net.minecraft.server.MinecraftServer} so singleplayer world switches never leak toggles.
 * Hot-path getters perform a direct single-volatile {@link #activeState()} read without polling
 * legacy compatibility fields; deprecated public fields ({@link #entityIndexEnabled},
 * {@link #advancementIndexEnabled}, {@link #nbtFilterEnabled}) are retained for source/ABI
 * compatibility and synchronized strictly on mutation, server bind, and server unbind.
 * Toggleable live via {@code /dpturbo enable|disable}, {@code /dpturbo entity on|off},
 * {@code /dpturbo advancement on|off}, and {@code /dpturbo nbt on|off}.
 */
public final class TurboConfig {

    /**
     * @deprecated Use {@link #isEntityIndexEnabled()} and {@link #setEntityIndexEnabled(boolean)}.
     */
    @Deprecated
    public static volatile boolean entityIndexEnabled = true;

    /**
     * @deprecated Use {@link #isAdvancementIndexEnabled()} and {@link #setAdvancementIndexEnabled(boolean)}.
     */
    @Deprecated
    public static volatile boolean advancementIndexEnabled = true;

    /**
     * @deprecated Use {@link #isNbtFilterEnabled()} and {@link #setNbtFilterEnabled(boolean)}.
     */
    @Deprecated
    public static volatile boolean nbtFilterEnabled = true;

    private TurboConfig() {
    }

    public static TurboConfigState activeState() {
        return TurboServerContext.active().config();
    }

    /**
     * Refreshes the legacy compatibility fields from the currently active {@link TurboConfigState}.
     * Called on server bind, server unbind, and command mutations.
     */
    public static void syncFieldsFromActive() {
        refreshCompatFields(activeState());
    }

    private static void refreshCompatFields(TurboConfigState cfg) {
        entityIndexEnabled = cfg.isEntityIndexEnabled();
        advancementIndexEnabled = cfg.isAdvancementIndexEnabled();
        nbtFilterEnabled = cfg.isNbtFilterEnabled();
    }

    public static boolean isEnabled() {
        return activeState().isEnabled();
    }

    public static void setEnabled(boolean enabled) {
        TurboConfigState cfg = activeState();
        cfg.setEnabled(enabled);
        refreshCompatFields(cfg);
    }

    public static boolean isEntityIndexEnabled() {
        return activeState().isEntityIndexEnabled();
    }

    public static void setEntityIndexEnabled(boolean enabled) {
        TurboConfigState cfg = activeState();
        if (enabled && !cfg.isEnabled()) {
            cfg.setEnabled(true);
        }
        cfg.setEntityIndexEnabled(enabled);
        refreshCompatFields(cfg);
    }

    public static boolean isAdvancementIndexEnabled() {
        return activeState().isAdvancementIndexEnabled();
    }

    public static void setAdvancementIndexEnabled(boolean enabled) {
        TurboConfigState cfg = activeState();
        if (enabled && !cfg.isEnabled()) {
            cfg.setEnabled(true);
        }
        cfg.setAdvancementIndexEnabled(enabled);
        refreshCompatFields(cfg);
    }

    public static boolean isNbtFilterEnabled() {
        return activeState().isNbtFilterEnabled();
    }

    public static void setNbtFilterEnabled(boolean enabled) {
        TurboConfigState cfg = activeState();
        if (enabled && !cfg.isEnabled()) {
            cfg.setEnabled(true);
        }
        cfg.setNbtFilterEnabled(enabled);
        refreshCompatFields(cfg);
    }

    public static boolean isAllEnabled() {
        return activeState().isAllEnabled();
    }

    public static void setAllEnabled(boolean enabled) {
        TurboConfigState cfg = activeState();
        cfg.setAllEnabled(enabled);
        refreshCompatFields(cfg);
    }
}
