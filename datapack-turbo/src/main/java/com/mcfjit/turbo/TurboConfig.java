package com.mcfjit.turbo;

import com.mcfjit.turbo.common.TurboConfigState;
import com.mcfjit.turbo.common.TurboServerContext;

/**
 * Facade over the active server's {@link TurboConfigState} (ADR-7).
 * <p>
 * Authoritative feature flags live on the active {@link TurboServerContext} bound to the running
 * {@link net.minecraft.server.MinecraftServer} so singleplayer world switches never leak toggles.
 * Legacy public volatile fields ({@link #entityIndexEnabled}, {@link #advancementIndexEnabled},
 * {@link #nbtFilterEnabled}) are retained for source and ABI compatibility with external callers
 * and synchronized automatically against the active {@link TurboConfigState}.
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

    private static volatile TurboConfigState lastSyncedState = TurboServerContext.active().config();
    private static volatile boolean lastSyncedEntity = true;
    private static volatile boolean lastSyncedAdvancement = true;
    private static volatile boolean lastSyncedNbt = true;

    private TurboConfig() {
    }

    public static TurboConfigState activeState() {
        return TurboServerContext.active().config();
    }

    /**
     * Refreshes the legacy compatibility fields from the currently active {@link TurboConfigState}.
     */
    public static void syncFieldsFromActive() {
        refreshCompatFields(activeState());
    }

    private static void refreshCompatFields(TurboConfigState cfg) {
        boolean ent = cfg.isEntityIndexEnabled();
        boolean adv = cfg.isAdvancementIndexEnabled();
        boolean nbt = cfg.isNbtFilterEnabled();
        entityIndexEnabled = ent;
        advancementIndexEnabled = adv;
        nbtFilterEnabled = nbt;
        lastSyncedEntity = ent;
        lastSyncedAdvancement = adv;
        lastSyncedNbt = nbt;
        lastSyncedState = cfg;
    }

    private static TurboConfigState reconcileCompatFields() {
        TurboConfigState cfg = activeState();
        if (cfg != lastSyncedState) {
            refreshCompatFields(cfg);
            return cfg;
        }
        boolean curEnt = entityIndexEnabled;
        if (curEnt != lastSyncedEntity) {
            if (curEnt && !cfg.isEnabled()) {
                cfg.setEnabled(true);
            }
            cfg.setEntityIndexEnabled(curEnt);
            lastSyncedEntity = cfg.isEntityIndexEnabled();
            entityIndexEnabled = lastSyncedEntity;
        }
        boolean curAdv = advancementIndexEnabled;
        if (curAdv != lastSyncedAdvancement) {
            if (curAdv && !cfg.isEnabled()) {
                cfg.setEnabled(true);
            }
            cfg.setAdvancementIndexEnabled(curAdv);
            lastSyncedAdvancement = cfg.isAdvancementIndexEnabled();
            advancementIndexEnabled = lastSyncedAdvancement;
        }
        boolean curNbt = nbtFilterEnabled;
        if (curNbt != lastSyncedNbt) {
            if (curNbt && !cfg.isEnabled()) {
                cfg.setEnabled(true);
            }
            cfg.setNbtFilterEnabled(curNbt);
            lastSyncedNbt = cfg.isNbtFilterEnabled();
            nbtFilterEnabled = lastSyncedNbt;
        }
        return cfg;
    }

    public static boolean isEnabled() {
        return reconcileCompatFields().isEnabled();
    }

    public static void setEnabled(boolean enabled) {
        TurboConfigState cfg = activeState();
        cfg.setEnabled(enabled);
        refreshCompatFields(cfg);
    }

    public static boolean isEntityIndexEnabled() {
        TurboConfigState cfg = reconcileCompatFields();
        boolean val = cfg.isEntityIndexEnabled();
        if (val != lastSyncedEntity) {
            entityIndexEnabled = val;
            lastSyncedEntity = val;
        }
        return val;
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
        TurboConfigState cfg = reconcileCompatFields();
        boolean val = cfg.isAdvancementIndexEnabled();
        if (val != lastSyncedAdvancement) {
            advancementIndexEnabled = val;
            lastSyncedAdvancement = val;
        }
        return val;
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
        TurboConfigState cfg = reconcileCompatFields();
        boolean val = cfg.isNbtFilterEnabled();
        if (val != lastSyncedNbt) {
            nbtFilterEnabled = val;
            lastSyncedNbt = val;
        }
        return val;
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
        return reconcileCompatFields().isAllEnabled();
    }

    public static void setAllEnabled(boolean enabled) {
        TurboConfigState cfg = activeState();
        cfg.setAllEnabled(enabled);
        refreshCompatFields(cfg);
    }
}
