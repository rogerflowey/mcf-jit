package com.mcfjit.turbo;

import com.mcfjit.turbo.common.TurboConfigState;
import com.mcfjit.turbo.common.TurboServerContext;

/**
 * Facade over the active server's {@link TurboConfigState} (ADR-7).
 * <p>
 * Holds ZERO mutable static state of its own: all feature flags live on the active
 * {@link TurboServerContext} bound to the running {@link net.minecraft.server.MinecraftServer}.
 * Toggleable live via {@code /dpturbo enable|disable}, {@code /dpturbo entity on|off},
 * {@code /dpturbo advancement on|off}, and {@code /dpturbo nbt on|off}.
 */
public final class TurboConfig {

    private TurboConfig() {
    }

    public static TurboConfigState activeState() {
        return TurboServerContext.active().config();
    }

    public static boolean isEnabled() {
        return activeState().isEnabled();
    }

    public static void setEnabled(boolean enabled) {
        activeState().setEnabled(enabled);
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
    }

    public static boolean isAllEnabled() {
        return activeState().isAllEnabled();
    }

    public static void setAllEnabled(boolean enabled) {
        activeState().setAllEnabled(enabled);
    }
}
